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
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.api.security.UserPrincipal;
import org.traccar.model.User;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.io.IOException;
import java.security.GeneralSecurityException;

/**
 * Entrada por token ({@code GET /api/session?token=}) que não autentica: 401 limpo, sem o
 * {@code NullPointerException} do usuário apagado nem stack trace no corpo.
 *
 * <p><b>Adição da RDM, arquivo novo.</b> Registrado pela varredura do pacote, como o
 * {@link AccessBlockFilter}; não toca arquivo do upstream.
 *
 * <p>No upstream, {@code LoginService.login(token)} devolve um {@code LoginResult} com usuário
 * {@code null} quando o token é válido mas o usuário foi apagado, e o
 * {@code SessionResource.get(token)} passa esse {@code null} ao {@code SessionHelper.userLogin}: NPE,
 * que o {@code ResourceErrorHandler} transforma em 400 com o stack trace no corpo. Na RDM isso é o
 * caminho normal de um link de compartilhamento revogado ({@code DELETE /api/rdm/shares/{id}} e
 * {@code DELETE /api/share/{id}} apagam o usuário do link) ou cujo dono foi apagado.
 *
 * <p>Aqui o mesmo {@code LoginService} decide antes do recurso, só nessa rota. Token que não
 * autentica (usuário apagado, revogado, expirado, usuário desabilitado, token truncado/ilegível)
 * vira 401 com corpo curto {@code {"error":"UNAUTHORIZED"}}: o recurso já respondia 401 aos
 * inválidos, mas pelo {@code ResourceErrorHandler}, que com {@code web.showStackTraces} (padrão
 * {@code true}) põe o stack trace no corpo, e o token truncado (link cortado no WhatsApp) dava 400
 * com {@code NegativeArraySizeException}. Token bom segue para o recurso; erro de banco também (não
 * é credencial ruim, não vira 401).
 *
 * <p>O corpo é obrigatório: sem entidade, o Jersey chama {@code sendError} e o Jetty responde a
 * página HTML de erro, que repete a URI com o {@code ?token=} do link (ver
 * {@link RdmShareGuardFilter#errorResponse(Response.Status, String)}).
 *
 * <p>O mesmo NPE existe no "entrar como" ({@code GET /api/session/{id}}) de um id que não existe: o
 * {@code checkUser} libera o administrador sem olhar a linha e o {@code userLogin} recebe
 * {@code null}. Para administrador, vira 404 ({@code {"error":"NOT_FOUND"}}). Para os demais nada
 * muda (o upstream recusa no {@code checkUser}; responder 404 só para id inexistente revelaria quais
 * ids existem).
 *
 * <p>Os outros caminhos de token já tratam usuário ausente: {@code Authorization: Bearer}
 * ({@code SecurityRequestFilter}, 401), WebSocket {@code ?token=} ({@code AsyncSocketServlet}, recusa
 * o upgrade) e a mídia (só sessão; usuário ausente = 401).
 */
@Provider
@Priority(Priorities.USER)
public class RdmSessionUserFilter implements ContainerRequestFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RdmSessionUserFilter.class);

    @Inject
    private LoginService loginService;

    @Inject
    private Storage storage;

    @Inject
    private AccessBlockService accessBlockService;

    @Override
    public void filter(ContainerRequestContext requestContext) {
        if (!requestContext.getMethod().equals("GET")) {
            return;
        }
        String path = RdmShareGuardFilter.normalize(requestContext.getUriInfo().getPath());
        if (path.equals("session")) {
            String token = requestContext.getUriInfo().getQueryParameters().getFirst("token");
            if (token != null && !authenticates(token)) {
                requestContext.abortWith(RdmShareGuardFilter.errorResponse(Response.Status.UNAUTHORIZED));
            }
        } else if (RdmSessionOriginFilter.isImpersonation("GET", path)
                && requestContext.getSecurityContext().getUserPrincipal() instanceof UserPrincipal principal) {
            long targetId;
            try {
                targetId = Long.parseLong(path.substring("session/".length()));
            } catch (NumberFormatException e) {
                return; // o recurso responde do jeito dele
            }
            if (isMissingUser(targetId) && accessBlockService.isAdministrator(principal.getUserId())) {
                requestContext.abortWith(RdmShareGuardFilter.errorResponse(Response.Status.NOT_FOUND));
            }
        }
    }

    /** {@code false} se o token não leva a um usuário; erro de banco conta como {@code true} (decide o upstream). */
    boolean authenticates(String token) {
        try {
            LoginResult loginResult = loginService.login(token);
            return loginResult != null && loginResult.getUser() != null;
        } catch (StorageException e) {
            LOGGER.warn("Token login check failed", e);
            return true;
        } catch (GeneralSecurityException | IOException | RuntimeException e) {
            return false; // inválido, expirado, revogado, desabilitado (SecurityException) ou ilegível
        }
    }

    private boolean isMissingUser(long userId) {
        try {
            return storage.getObject(User.class, new Request(
                    new Columns.Include("id"), new Condition.Equals("id", userId))) == null;
        } catch (StorageException e) {
            LOGGER.warn("User lookup failed", e);
            return false;
        }
    }

}
