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
package org.traccar.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.traccar.api.security.AccessBlockService;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.LogRecord;
import org.traccar.model.Position;
import org.traccar.session.ConnectionManager;
import org.traccar.storage.Storage;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@link AsyncSocket} que respeita o bloqueio de acesso (ver {@link AccessBlockService}).
 *
 * <p><b>Adição da RDM, arquivo novo.</b> O único gancho no upstream é o {@code AsyncSocketServlet}
 * criar esta classe no lugar da original.
 *
 * <p>O upgrade é aceito e, se o usuário está bloqueado, o servidor manda uma única mensagem
 * {@code {"error":"ACCESS_BLOCKED","reason":"<motivos>"}} e fecha com o código {@value #CLOSE_CODE}
 * e o motivo {@code ACCESS_BLOCKED}, sem mandar nenhuma posição. Recusar o handshake com 403 não
 * serviria ao painel: o {@code WebSocket} do navegador não expõe o status do handshake (só um 1006
 * genérico), mas expõe a mensagem, o código e o motivo do fechamento.
 *
 * <p>Se o bloqueio chega com a conexão aberta ({@link AccessBlockService#userUpdated(long)}), o
 * envio para na hora e a conexão é fechada do mesmo jeito.
 */
public class AccessBlockSocket extends AsyncSocket implements AccessBlockService.Listener {

    /** Faixa 4000-4999 é de uso da aplicação; 4403 lembra o 403 do HTTP. */
    public static final int CLOSE_CODE = 4403;

    private static final Logger LOGGER = LoggerFactory.getLogger(AccessBlockSocket.class);

    private final AccessBlockService accessBlockService;
    private final ObjectMapper objectMapper;
    private final long userId;
    private final Long impersonatorId;

    private volatile Session session;
    private volatile boolean blocked;

    public AccessBlockSocket(
            AccessBlockService accessBlockService, ObjectMapper objectMapper,
            ConnectionManager connectionManager, Storage storage, long userId, Date expiration, Long tokenId,
            Long impersonatorId) {
        super(objectMapper, connectionManager, storage, userId, expiration, tokenId);
        this.accessBlockService = accessBlockService;
        this.objectMapper = objectMapper;
        this.userId = userId;
        this.impersonatorId = impersonatorId;
    }

    @Override
    public long getUserId() {
        return userId;
    }

    @Override
    public void onWebSocketOpen(Session session) {
        this.session = session;
        // Administrador que entrou como o cliente ("entrar como") não fica preso.
        if (!accessBlockService.isAdministrator(impersonatorId)) {
            // Registra antes de avaliar: um bloqueio gravado entre as duas coisas não se perde.
            accessBlockService.addListener(this);
            AccessBlockService.Decision decision = accessBlockService.checkSafe(userId);
            if (decision != null) {
                onBlocked(decision);
                return;
            }
        }
        if (!blocked) {
            super.onWebSocketOpen(session);
        }
    }

    @Override
    public void onWebSocketClose(int statusCode, String reason, Callback callback) {
        accessBlockService.removeListener(this);
        super.onWebSocketClose(statusCode, reason, callback);
    }

    /**
     * Manda {@code {"error":"ACCESS_BLOCKED","reason":...}} e fecha com o código {@value #CLOSE_CODE}
     * e o motivo {@code ACCESS_BLOCKED}. O painel pode olhar qualquer um dos dois.
     */
    @Override
    public void onBlocked(AccessBlockService.Decision decision) {
        blocked = true;
        Session current = session;
        if (current != null && current.isOpen()) {
            try {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("error", AccessBlockService.ERROR);
                body.put("reason", decision.reasons());
                current.sendText(objectMapper.writeValueAsString(body), Callback.NOOP);
            } catch (JsonProcessingException e) {
                LOGGER.warn("Socket JSON formatting error", e);
            }
            current.close(CLOSE_CODE, AccessBlockService.ERROR, Callback.NOOP);
        }
    }

    @Override
    public void onKeepalive() {
        if (!blocked) {
            super.onKeepalive();
        }
    }

    @Override
    public void onUpdateDevice(Device device) {
        if (!blocked) {
            super.onUpdateDevice(device);
        }
    }

    @Override
    public void onUpdatePosition(Position position) {
        if (!blocked) {
            super.onUpdatePosition(position);
        }
    }

    @Override
    public void onUpdateEvent(Event event) {
        if (!blocked) {
            super.onUpdateEvent(event);
        }
    }

    @Override
    public void onUpdateLog(LogRecord record) {
        if (!blocked) {
            super.onUpdateLog(record);
        }
    }

}
