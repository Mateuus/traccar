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
import org.traccar.helper.SessionHelper;

import jakarta.annotation.Priority;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Grava a origem do navegador na sessão criada por GET, para o painel atrás de proxy.
 *
 * <p><b>Adição da RDM, arquivo novo.</b> Registrado pela varredura do pacote, como o
 * {@link AccessBlockFilter}; não toca arquivo do upstream.
 *
 * <p>Regra do upstream ({@code SessionHelper}): o login guarda o cabeçalho {@code Origin} na sessão;
 * depois, requisição que traz {@code Origin} só passa se for igual ao guardado ou, se a sessão não
 * guardou origem, se o host do {@code Origin} for o do cabeçalho {@code Host}. O login por senha é
 * POST, então o navegador manda {@code Origin} e fica tudo certo. Já a entrada por token
 * ({@code GET /api/session?token=}) e o "entrar como" ({@code GET /api/session/{id}}) são GET da
 * mesma origem, que o navegador manda <i>sem</i> {@code Origin}: a sessão nasce sem origem e cai na
 * comparação com o {@code Host}. Atrás do proxy do Next (rewrite de {@code /api/*}, que troca o
 * {@code Host} pelo do Traccar) o {@code Host} nunca é o do navegador, e todo POST seguinte leva 401
 * (o primeiro é o {@code POST /api/session/token} do WebSocket).
 *
 * <p>Aqui, na resposta 200 dessas duas rotas, se a sessão nova ficou sem origem: no "entrar como",
 * herda a da sessão anterior (que acabou de passar pela checagem); senão usa a origem do
 * {@code Referer} (só esquema, host e porta), que num GET da mesma origem é a página do painel. Sem
 * {@code Referer}, nada muda e vale a regra do upstream. {@code X-Forwarded-Host} não é usado: o
 * upstream não confia nele em lugar nenhum. O login por OpenID fica de fora de propósito — o
 * {@code Referer} da volta é o do provedor de identidade.
 *
 * <p>Não afrouxa a proteção: a sessão passa a exigir {@code Origin} igual ao guardado, que é mais
 * estrito que a comparação por host. Um site de terceiro que force a entrada por token (login CSRF,
 * já possível no upstream) só consegue amarrar a sessão a si mesmo, numa conta cujo token ele já tem.
 */
@Provider
@Priority(Priorities.USER + 300)
public class RdmSessionOriginFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RdmSessionOriginFilter.class);

    static final String PREVIOUS_ORIGIN = "rdm.previousSessionOrigin";

    @Context
    private HttpServletRequest request;

    @Override
    public void filter(ContainerRequestContext requestContext) {
        if (!isImpersonation(requestContext.getMethod(), path(requestContext))) {
            return;
        }
        HttpSession session = session();
        if (session != null && session.getAttribute(SessionHelper.ORIGIN_KEY) instanceof String origin) {
            requestContext.setProperty(PREVIOUS_ORIGIN, origin); // o login vai invalidar esta sessão
        }
    }

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        if (responseContext.getStatus() != Response.Status.OK.getStatusCode()) {
            return;
        }
        String method = requestContext.getMethod();
        String path = path(requestContext);
        boolean impersonation = isImpersonation(method, path);
        boolean tokenLogin = method.equals("GET") && path.equals("session")
                && requestContext.getUriInfo().getQueryParameters().containsKey("token");
        if (!impersonation && !tokenLogin) {
            return;
        }
        HttpSession session = session();
        if (session == null || session.getAttribute(SessionHelper.USER_ID_KEY) == null
                || session.getAttribute(SessionHelper.ORIGIN_KEY) != null) {
            return;
        }
        String origin = impersonation && requestContext.getProperty(PREVIOUS_ORIGIN) instanceof String previous
                ? previous : originOf(request.getHeader("Referer"));
        if (origin != null) {
            session.setAttribute(SessionHelper.ORIGIN_KEY, origin);
        }
    }

    static boolean isImpersonation(String method, String path) {
        if (!method.equals("GET") || !path.startsWith("session/")) {
            return false;
        }
        String id = path.substring("session/".length());
        return !id.isEmpty() && id.chars().allMatch(Character::isDigit);
    }

    /**
     * Origem no formato do cabeçalho {@code Origin} ({@code esquema://host[:porta]}, minúsculo, sem a
     * porta padrão), ou {@code null} se o valor não for uma URL http(s) absoluta.
     */
    static String originOf(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return null;
            }
            scheme = scheme.toLowerCase(Locale.ROOT);
            int defaultPort = switch (scheme) {
                case "http" -> 80;
                case "https" -> 443;
                default -> 0;
            };
            if (defaultPort == 0) {
                return null;
            }
            int port = uri.getPort() == defaultPort ? -1 : uri.getPort();
            return scheme + "://" + host.toLowerCase(Locale.ROOT) + (port != -1 ? ":" + port : "");
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static String path(ContainerRequestContext requestContext) {
        return RdmShareGuardFilter.normalize(requestContext.getUriInfo().getPath());
    }

    private HttpSession session() {
        try {
            return request.getSession(false);
        } catch (RuntimeException e) {
            LOGGER.debug("No servlet request", e); // MCP chama o Jersey sem requisição HTTP
            return null;
        }
    }

}
