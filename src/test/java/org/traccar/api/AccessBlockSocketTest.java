package org.traccar.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.model.Position;
import org.traccar.session.ConnectionManager;
import org.traccar.storage.Storage;

import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AccessBlockSocketTest {

    private static final long USER_ID = 7;

    private static AccessBlockService.Decision blocked(String reasons) {
        return new AccessBlockService.Decision(true, reasons, false, Set.of(USER_ID), 0);
    }

    @Test
    public void testBlockedOnOpen() throws Exception {
        var service = mock(AccessBlockService.class);
        when(service.checkSafe(USER_ID)).thenReturn(blocked("overdue"));
        var connectionManager = mock(ConnectionManager.class);
        var storage = mock(Storage.class);
        var session = mock(Session.class);
        when(session.isOpen()).thenReturn(true);

        var socket = new AccessBlockSocket(
                service, new ObjectMapper(), connectionManager, storage, USER_ID, null, null, null);
        socket.onWebSocketOpen(session);

        verify(session).sendText(eq("{\"error\":\"ACCESS_BLOCKED\",\"reason\":\"overdue\"}"), any(Callback.class));
        verify(session).close(eq(AccessBlockSocket.CLOSE_CODE), eq("ACCESS_BLOCKED"), any(Callback.class));
        verify(connectionManager, never()).addListener(anyLong(), any());
        verify(storage, never()).getObjects(any(), any());
    }

    @Test
    public void testBlockedWhileOpen() throws Exception {
        var service = mock(AccessBlockService.class);
        var connectionManager = mock(ConnectionManager.class);
        var storage = mock(Storage.class);
        var session = mock(Session.class);
        when(session.isOpen()).thenReturn(true);

        var socket = new AccessBlockSocket(
                service, new ObjectMapper(), connectionManager, storage, USER_ID, null, null, null);
        socket.onWebSocketOpen(session);
        verify(service).addListener(socket);
        verify(connectionManager).addListener(USER_ID, socket);

        socket.onUpdatePosition(new Position());
        verify(session, times(2)).sendText(anyString(), any(Callback.class)); // abertura + posição

        socket.onBlocked(blocked("contract_pending"));
        verify(session).close(eq(AccessBlockSocket.CLOSE_CODE), eq("ACCESS_BLOCKED"), any());
        verify(session, times(3)).sendText(anyString(), any(Callback.class)); // + aviso de bloqueio

        socket.onUpdatePosition(new Position());
        socket.onKeepalive();
        verify(session, times(3)).sendText(anyString(), any(Callback.class)); // nada novo

        socket.onWebSocketClose(AccessBlockSocket.CLOSE_CODE, "", mock(Callback.class));
        verify(service).removeListener(socket);
        verify(connectionManager).removeListener(USER_ID, socket);
    }

    @Test
    public void testImpersonatingAdminNotBlocked() throws Exception {
        var service = mock(AccessBlockService.class);
        when(service.isAdministrator(1L)).thenReturn(true);
        when(service.checkSafe(USER_ID)).thenReturn(blocked("overdue"));
        var connectionManager = mock(ConnectionManager.class);
        var session = mock(Session.class);
        when(session.isOpen()).thenReturn(true);

        var socket = new AccessBlockSocket(
                service, new ObjectMapper(), connectionManager, mock(Storage.class), USER_ID, null, null, 1L);
        socket.onWebSocketOpen(session);

        verify(session, never()).close(anyInt(), anyString(), any());
        verify(connectionManager).addListener(USER_ID, socket);
    }

}
