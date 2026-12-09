package org.traccar.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.database.StatisticsManager;
import org.traccar.model.Device;
import org.traccar.model.User;
import org.traccar.storage.Storage;
import org.traccar.storage.query.Request;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.util.Date;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Erros dos ganchos RDM no {@link MediaFilter}: 403 de bloqueio e 404 do corte de histórico saem em JSON,
 * sem {@code sendError} (que no Jetty vira a página HTML padrão). Os erros do upstream não mudam.
 */
public class MediaFilterRdmTest {

    private static final long USER_ID = 10;

    private final Storage storage = mock(Storage.class);
    private final LoginService loginService = mock(LoginService.class);
    private final PermissionsService permissionsService = mock(PermissionsService.class);
    private final AccessBlockService accessBlockService = mock(AccessBlockService.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final HttpServletResponse response = mock(HttpServletResponse.class);
    private final FilterChain chain = mock(FilterChain.class);
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private MediaFilter filter(User user, String path) throws Exception {
        Device device = new Device();
        device.setId(5);
        device.setUniqueId("123");
        when(storage.getObject(eq(Device.class), any(Request.class))).thenReturn(device);
        when(loginService.login(any(HttpServletRequest.class))).thenReturn(new LoginResult(user, null, null));
        when(request.getPathInfo()).thenReturn(path);
        when(response.getOutputStream()).thenReturn(new ServletOutputStream() {
            @Override
            public void write(int b) {
                output.write(b);
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setWriteListener(WriteListener writeListener) {
            }
        });
        MediaFilter filter = new MediaFilter(
                storage, mock(StatisticsManager.class), loginService, () -> permissionsService);
        Field field = MediaFilter.class.getDeclaredField("accessBlockService");
        field.setAccessible(true);
        field.set(filter, accessBlockService);
        return filter;
    }

    private static User user() {
        User user = new User();
        user.setId(USER_ID);
        return user;
    }

    private Map<?, ?> body() throws Exception {
        return new ObjectMapper().readValue(output.toByteArray(), Map.class);
    }

    private void verifyNoSendError() throws Exception {
        verify(response, never()).sendError(anyInt());
        verify(response, never()).sendError(anyInt(), anyString());
    }

    @Test
    public void testBlockedIsJson() throws Exception {
        User user = user();
        when(accessBlockService.checkSafe(user)).thenReturn(
                new AccessBlockService.Decision(true, "Fatura vencida", true, Set.of(2L), 0));
        filter(user, "/123/20261209100000.jpg").doFilter(request, response, chain);

        verifyNoSendError();
        verify(response).setStatus(HttpServletResponse.SC_FORBIDDEN);
        verify(response).setContentType("application/json");
        verify(chain, never()).doFilter(any(), any());
        assertEquals(Map.of("error", "ACCESS_BLOCKED", "reason", "Fatura vencida", "inherited", true), body());
        verify(response).setContentLength(output.size());
    }

    @Test
    public void testHistoryCutIsJson() throws Exception {
        User user = user();
        user.set(ShareAttributes.KEY_OWNER, 2L);
        user.set(ShareAttributes.KEY_HISTORY_FROM, ShareAttributes.formatDate(new Date()));
        filter(user, "/123/20200101000000.jpg").doFilter(request, response, chain);

        verifyNoSendError();
        verify(response).setStatus(HttpServletResponse.SC_NOT_FOUND);
        verify(response).setContentType("application/json");
        verify(chain, never()).doFilter(any(), any());
        assertEquals(Map.of("error", "NOT_FOUND"), body());
    }

    @Test
    public void testAllowedPassesThrough() throws Exception {
        User user = user();
        user.set(ShareAttributes.KEY_OWNER, 2L);
        user.set(ShareAttributes.KEY_HISTORY_FROM, ShareAttributes.formatDate(new Date(0)));
        filter(user, "/123/20261209100000.jpg").doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
        verify(response, never()).setStatus(anyInt());
        verifyNoSendError();
        assertEquals(0, output.size());
    }

    @Test
    public void testUpstreamErrorsUnchanged() throws Exception {
        // sem login: 401 do upstream, ainda por sendError
        MediaFilter filter = filter(null, "/123/20261209100000.jpg");
        filter.doFilter(request, response, chain);
        verify(response).sendError(HttpServletResponse.SC_UNAUTHORIZED);

        // dispositivo inexistente: 403 do upstream, ainda por sendError
        when(storage.getObject(eq(Device.class), any(Request.class))).thenReturn(null);
        when(loginService.login(any(HttpServletRequest.class))).thenReturn(new LoginResult(user(), null, null));
        filter.doFilter(request, response, chain);
        verify(response).sendError(HttpServletResponse.SC_FORBIDDEN);
        verify(chain, never()).doFilter(any(), any());
        assertEquals(0, output.size());
    }

}
