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
import org.traccar.api.security.RdmShareService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.api.security.UserPrincipal;
import org.traccar.model.Event;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.storage.StorageException;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * O que o usuário de um compartilhamento ({@code rdm.share.ownerId}) não pode fazer, aplicado no
 * servidor, independentemente da tela e da regra de gestor do upstream.
 *
 * <p><b>Adição da RDM, arquivo novo.</b> Registrado pela varredura do pacote, como o
 * {@link AccessBlockFilter}; roda depois dele (quem está bloqueado recebe o 403 do bloqueio).
 * Plano: {@code Docs/Plano-Compartilhamentos.md}, seções 4, 5.2, 5.4 e 5.5.
 *
 * <p>Na requisição:
 * <ul>
 * <li>403 em "entrar como" ({@code GET /api/session/{id}}), escrita em {@code /api/users},
 * {@code /api/permissions}, {@code /api/share} e {@code /api/rdm/shares};
 * <li>link: 403 em {@code /api/commands/*} que não seja leitura (comando em link é proibido);
 * <li>link: {@code POST /api/session/token} devolve o PRÓPRIO token do link em vez de emitir outro.
 * O painel pede um token para o WebSocket; um token novo teria id próprio e sobreviveria a "gerar
 * link novo" (que revoga só o id atual). Com o mesmo token, revogar derruba tudo;
 * <li>grava o último acesso e reconcilia as permissões ({@link RdmShareService}).
 * </ul>
 * Na resposta, para quem tem corte de histórico: tira de {@code GET /api/positions?id=} as posições
 * anteriores ao corte e responde 404 em {@code GET /api/events/{id}} de evento anterior. O corte das
 * rotas de período fica no {@link RdmShareHistoryFilter}, que precisa reescrever a URL antes do
 * casamento de rota.
 */
@Provider
@Priority(Priorities.USER + 200)
public class RdmShareGuardFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(RdmShareGuardFilter.class);

    public static final String ERROR = "SHARE_FORBIDDEN";

    @Inject
    private RdmShareService shareService;

    private User shareUser(ContainerRequestContext requestContext) {
        if (!(requestContext.getSecurityContext().getUserPrincipal() instanceof UserPrincipal principal)) {
            return null;
        }
        try {
            User user = shareService.getRequestUser(principal.getUserId());
            return ShareAttributes.isShare(user) ? user : null;
        } catch (StorageException e) {
            LOGGER.warn("Share user lookup failed", e);
            return null;
        }
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String method = requestContext.getMethod();
        if (method.equals("OPTIONS")) {
            return;
        }
        User user = shareUser(requestContext);
        if (user == null) {
            return;
        }
        String path = normalize(requestContext.getUriInfo().getPath());
        boolean link = ShareAttributes.isLink(user);

        if (isForbidden(method, path, link)) {
            requestContext.abortWith(forbiddenResponse());
            return;
        }
        if (link && method.equals("POST") && path.equals("session/token")) {
            UserPrincipal principal = (UserPrincipal) requestContext.getSecurityContext().getUserPrincipal();
            requestContext.abortWith(linkTokenResponse(user, principal.getTokenId()));
            return;
        }

        shareService.touchLastAccess(user.getId());
        shareService.reconcileThrottled(user);
    }

    static Response forbiddenResponse() {
        return errorResponse(Response.Status.FORBIDDEN, ERROR);
    }

    /**
     * Erro dos filtros RDM com corpo próprio, {@code {"error":"<código>"}}. Nunca responder erro sem
     * entidade: o Jersey chama {@code sendError} para status &ge; 400 sem corpo, e o Jetty devolve a
     * página HTML de erro padrão, que repete a URI da requisição, inclusive o {@code ?token=} do link.
     */
    static Response errorResponse(Response.Status status, String error) {
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(errorBody(error)).build();
    }

    /** O mesmo, com o nome do status como código ({@code UNAUTHORIZED}, {@code NOT_FOUND}…). */
    static Response errorResponse(Response.Status status) {
        return errorResponse(status, status.name());
    }

    public static Map<String, Object> errorBody(String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return body;
    }

    /** Só devolve o token do link para quem entrou COM ele (o id confere); o resto recebe 403. */
    static Response linkTokenResponse(User user, Long sessionTokenId) {
        Object stored = user.getAttributes().get(ShareAttributes.KEY_TOKEN_ID);
        String token = user.getString(ShareAttributes.KEY_TOKEN);
        if (token != null && sessionTokenId != null && stored instanceof Number number
                && number.longValue() == sessionTokenId) {
            return Response.ok(token, MediaType.TEXT_PLAIN_TYPE).build();
        }
        return forbiddenResponse();
    }

    /** Caminho relativo a {@code /api/}, sem barras nas pontas. */
    static boolean isForbidden(String method, String path, boolean link) {
        boolean read = method.equals("GET") || method.equals("HEAD");
        if (path.startsWith("session/") && isNumeric(path.substring("session/".length()))) {
            return true; // "entrar como": o derivado nunca vira outro usuário
        }
        if (matches(path, "users")) {
            return !read;
        }
        if (matches(path, "permissions") || matches(path, "share") || matches(path, "rdm/shares")) {
            return true;
        }
        return link && matches(path, "commands") && !read;
    }

    private static boolean matches(String path, String root) {
        return path.equals(root) || path.startsWith(root + "/");
    }

    private static boolean isNumeric(String value) {
        return !value.isEmpty() && value.chars().allMatch(Character::isDigit);
    }

    static String normalize(String path) {
        return path == null ? "" : path.replaceAll("^/+|/+$", "");
    }

    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        int status = responseContext.getStatus();
        if (status != Response.Status.OK.getStatusCode()) {
            return;
        }
        String path = normalize(requestContext.getUriInfo().getPath());
        Object entity = responseContext.getEntity();

        // login por token ou senha: o principal ainda não existia na requisição
        if (path.equals("session") && entity instanceof User user && ShareAttributes.isShare(user)) {
            shareService.touchLastAccess(user.getId());
            return;
        }

        if (!requestContext.getMethod().equals("GET")) {
            return;
        }
        User user = shareUser(requestContext);
        Date historyFrom = user != null ? ShareAttributes.getHistoryFrom(user) : null;
        if (historyFrom == null) {
            return;
        }
        if (path.equals("positions") && requestContext.getUriInfo().getQueryParameters().containsKey("id")) {
            Stream<?> positions = entity instanceof Stream<?> stream ? stream
                    : entity instanceof Collection<?> collection ? collection.stream() : null;
            if (positions != null) {
                responseContext.setEntity(
                        positions.filter(item -> !(item instanceof Position p) || allowed(p, historyFrom)),
                        responseContext.getEntityAnnotations(), responseContext.getMediaType());
            }
        } else if (path.startsWith("events/") && entity instanceof Event event
                && event.getEventTime() != null && event.getEventTime().before(historyFrom)) {
            responseContext.setStatus(Response.Status.NOT_FOUND.getStatusCode());
            responseContext.setEntity(errorBody(Response.Status.NOT_FOUND.name()),
                    responseContext.getEntityAnnotations(), MediaType.APPLICATION_JSON_TYPE);
        }
    }

    private static boolean allowed(Position position, Date historyFrom) {
        Date time = position.getFixTime() != null ? position.getFixTime() : position.getDeviceTime();
        return time == null || !time.before(historyFrom);
    }

}
