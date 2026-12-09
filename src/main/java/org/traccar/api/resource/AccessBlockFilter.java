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
import org.traccar.api.security.UserPrincipal;
import org.traccar.storage.StorageException;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Corta a API REST do cliente bloqueado (ver {@link AccessBlockService}).
 *
 * <p><b>Adição da RDM, arquivo novo de propósito.</b> Mora no pacote dos recursos porque o
 * Jersey registra por varredura desse pacote ({@code ApiResourceConfig}): o {@code @Provider}
 * liga o filtro sem editar nenhum arquivo do upstream — o mesmo truque do {@code MetricsResource}.
 * A varredura vale também para o MCP, que monta a mesma configuração.
 *
 * <p>Roda depois do {@code SecurityRequestFilter} (que não declara prioridade, logo vale
 * {@code Priorities.USER}; número maior roda depois), então só vê
 * requisição já autenticada. Sem usuário (rotas {@code @PermitAll} anônimas) não faz nada.
 *
 * <p>Responde com {@code abortWith}, não com exceção: toda exceção de recurso passa pelo
 * {@code ResourceErrorHandler}, que troca o corpo pela mensagem (e, se não for
 * {@code WebApplicationException}, o status por 400). Assim o 403 e o JSON chegam intactos.
 */
@Provider
@Priority(Priorities.USER + 100)
public class AccessBlockFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOGGER = LoggerFactory.getLogger(AccessBlockFilter.class);

    @Inject
    private AccessBlockService accessBlockService;

    @Context
    private HttpServletRequest request;

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String method = requestContext.getMethod();
        if (method.equals("OPTIONS")) {
            return;
        }
        String path = normalize(requestContext.getUriInfo().getPath());
        if (changesSessionUser(method, path, requestContext.getUriInfo().getQueryParameters().containsKey("token"))) {
            clearImpersonator(); // novo login na mesma sessão HTTP não herda o passe do admin
        }
        if (!(requestContext.getSecurityContext().getUserPrincipal() instanceof UserPrincipal principal)) {
            return;
        }
        long userId = principal.getUserId();
        if (method.equals("GET") && path.startsWith("session/") && isNumeric(path.substring("session/".length()))
                && accessBlockService.isAdministrator(userId)) {
            requestContext.setProperty(AccessBlockService.SESSION_IMPERSONATOR, userId);
        }
        if (isAllowed(method, path, userId)) {
            return;
        }
        AccessBlockService.Decision decision;
        try {
            decision = accessBlockService.checkRequestUser(userId);
        } catch (StorageException e) {
            LOGGER.warn("Access block check failed", e);
            return;
        }
        if (decision != null && !impersonatedByAdmin(requestContext, userId)) {
            requestContext.abortWith(blockedResponse(decision));
        }
    }

    /**
     * "Entrar como" ({@code GET /api/session/{id}}): o upstream troca o usuário da sessão e esquece
     * quem era o administrador. Guardamos o id dele na sessão para o suporte conseguir ver a conta
     * de um cliente bloqueado. Tem de ser na resposta: o login invalida a sessão antiga
     * ({@code SessionHelper.userLogin}), e é na nova que o atributo precisa estar.
     */
    @Override
    public void filter(ContainerRequestContext requestContext, ContainerResponseContext responseContext) {
        Object impersonator = requestContext.getProperty(AccessBlockService.SESSION_IMPERSONATOR);
        if (impersonator != null && responseContext.getStatus() == Response.Status.OK.getStatusCode()) {
            try {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.setAttribute(AccessBlockService.SESSION_IMPERSONATOR, impersonator);
                }
            } catch (RuntimeException e) {
                LOGGER.debug("No servlet request", e); // MCP chama o Jersey sem requisição HTTP
            }
        }
    }

    private void clearImpersonator() {
        try {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.removeAttribute(AccessBlockService.SESSION_IMPERSONATOR);
            }
        } catch (RuntimeException e) {
            LOGGER.debug("No servlet request", e);
        }
    }

    /** Só sessão por cookie: com {@code Authorization} quem entra é o dono da credencial. */
    private boolean impersonatedByAdmin(ContainerRequestContext requestContext, long userId) {
        if (requestContext.getHeaderString("Authorization") != null) {
            return false;
        }
        try {
            return accessBlockService.isAdministrator(AccessBlockService.getImpersonator(request, userId));
        } catch (RuntimeException e) {
            LOGGER.debug("No servlet request", e);
            return false;
        }
    }

    static boolean changesSessionUser(String method, String path, boolean hasToken) {
        return path.equals("session") && (!method.equals("GET") || hasToken)
                || path.startsWith("session/openid/");
    }

    private static boolean isNumeric(String value) {
        return !value.isEmpty() && value.chars().allMatch(Character::isDigit);
    }

    private static String normalize(String path) {
        return path == null ? "" : path.replaceAll("^/+|/+$", "");
    }

    public static Response blockedResponse(AccessBlockService.Decision decision) {
        return Response.status(Response.Status.FORBIDDEN)
                .type(MediaType.APPLICATION_JSON_TYPE).entity(blockedBody(decision)).build();
    }

    /** Corpo do 403 de bloqueio; o mesmo na API e na mídia ({@code RdmServletError}). */
    public static Map<String, Object> blockedBody(AccessBlockService.Decision decision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", AccessBlockService.ERROR);
        body.put("reason", decision.reasons());
        body.put("inherited", decision.inherited());
        return body;
    }

    /**
     * O que o cliente bloqueado ainda pode fazer: ver e encerrar a sessão (inclusive entrar, para
     * a tela de bloqueio ler os atributos), ler o servidor e o próprio usuário, trocar a senha e
     * cancelar o push. Caminho relativo a {@code /api/}.
     */
    static boolean isAllowed(String method, String path, long userId) {
        String normalized = normalize(path);
        return switch (normalized) {
            case "session", "health" -> true;
            case "server" -> method.equals("GET");
            default -> normalized.equals("password") || normalized.startsWith("password/")
                    || normalized.equals("push") || normalized.startsWith("push/")
                    || normalized.startsWith("session/openid/")
                    || method.equals("GET") && normalized.equals("users/" + userId);
        };
    }

}
