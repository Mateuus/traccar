/*
 * Copyright 2026 RDM Rastreamento
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.traccar.api.resource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.model.User;
import org.traccar.storage.StorageException;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.ext.Provider;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.Date;

/**
 * Corte de histórico do compartilhamento ({@code rdm.share.historyFrom}): quem recebeu o acesso não
 * vê nada anterior à data de corte (protege o locatário anterior do veículo).
 *
 * <p><b>Adição da RDM, arquivo novo.</b> Plano: {@code Docs/Plano-Compartilhamentos.md}, seção 5.4.
 *
 * <p>Em toda rota de período ({@code GET /api/positions} e as exportações kml/kmz/csv/gpx,
 * {@code GET /api/reports/*} inclusive {@code xlsx} e {@code mail}, {@code GET /api/statistics*}):
 * {@code from = max(from, corte)}; se {@code to} é anterior ao corte, o período vira o instante do
 * corte (resposta vazia, no formato da própria rota). As rotas por id ({@code /api/positions?id=},
 * {@code /api/events/{id}}) são tratadas na resposta pelo {@link RdmShareGuardFilter}. Posição atual
 * e WebSocket não mudam (são do presente).
 *
 * <p>Por que {@code @PreMatching}: o Jersey só deixa trocar a URL (e com ela os parâmetros que o
 * recurso recebe) antes do casamento de rota, e nessa hora o {@code SecurityRequestFilter} ainda não
 * rodou. Então o usuário é identificado aqui pelo mesmo {@link LoginService}, com as mesmas
 * credenciais da requisição; isso só restringe, nunca autentica (quem decide o acesso continua sendo
 * o filtro do upstream). Erro de banco na identificação responde 503: liberar sem corte vazaria.
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION)
public class RdmShareHistoryFilter implements ContainerRequestFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RdmShareHistoryFilter.class);

    @Inject
    private LoginService loginService;

    @Context
    private HttpServletRequest request;

    @Override
    public void filter(ContainerRequestContext requestContext) {
        if (!requestContext.getMethod().equals("GET")) {
            return;
        }
        String path = RdmShareGuardFilter.normalize(requestContext.getUriInfo().getPath());
        MultivaluedMap<String, String> parameters = requestContext.getUriInfo().getQueryParameters();
        if (!isHistoryPath(path) || !parameters.containsKey("from") && !parameters.containsKey("to")) {
            return;
        }
        Date historyFrom;
        try {
            historyFrom = ShareAttributes.getHistoryFrom(identify(requestContext));
        } catch (SecurityException | GeneralSecurityException | IOException e) {
            return; // credencial inválida: o SecurityRequestFilter recusa do jeito dele
        } catch (StorageException e) {
            LOGGER.warn("Share history check failed", e);
            requestContext.abortWith(Response.status(Response.Status.SERVICE_UNAVAILABLE).build());
            return;
        }
        if (historyFrom != null) {
            URI clamped = clamp(requestContext.getUriInfo().getRequestUri(), parameters, historyFrom);
            if (clamped != null) {
                requestContext.setRequestUri(clamped);
            }
        }
    }

    private User identify(ContainerRequestContext requestContext)
            throws StorageException, GeneralSecurityException, IOException {
        String authHeader = requestContext.getHeaderString("Authorization");
        LoginResult loginResult;
        if (authHeader != null) {
            String[] auth = authHeader.split(" ");
            if (auth.length < 2) {
                return null;
            }
            loginResult = loginService.login(auth[0], auth[1]);
        } else {
            loginResult = loginService.login(request);
        }
        return loginResult != null ? loginResult.getUser() : null;
    }

    static boolean isHistoryPath(String path) {
        return path.equals("positions") || path.startsWith("positions/")
                || path.equals("reports") || path.startsWith("reports/")
                || path.equals("statistics") || path.startsWith("statistics/");
    }

    /** URL com o período cortado, ou {@code null} se nada muda. */
    static URI clamp(URI uri, MultivaluedMap<String, String> parameters, Date historyFrom) {
        Date from = ShareAttributes.parseDate(parameters.getFirst("from"));
        Date to = ShareAttributes.parseDate(parameters.getFirst("to"));
        String cut = ShareAttributes.formatDate(historyFrom);
        UriBuilder builder = UriBuilder.fromUri(uri);
        boolean changed = false;
        if (to != null && to.before(historyFrom)) {
            builder.replaceQueryParam("from", cut).replaceQueryParam("to", cut);
            changed = true;
        } else if (parameters.containsKey("from") && (from == null || from.before(historyFrom))) {
            // "from" ilegível também vira o corte: o recurso nunca recebe uma data que não conferimos
            builder.replaceQueryParam("from", cut);
            changed = true;
        }
        return changed ? builder.build() : null;
    }

}
