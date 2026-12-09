package org.traccar.api.resource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.UserPrincipal;
import org.traccar.helper.SessionHelper;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AccessBlockFilterTest {

    private static final long USER_ID = 42;

    @Test
    public void testAllowedRoutes() {
        assertTrue(AccessBlockFilter.isAllowed("GET", "session", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("DELETE", "session", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("POST", "session", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("GET", "/session/", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("GET", "server", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("GET", "users/42", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("POST", "password/reset", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("POST", "password/update", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("GET", "push/publicKey", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("POST", "push/unsubscribe", USER_ID));
        assertTrue(AccessBlockFilter.isAllowed("GET", "session/openid/auth", USER_ID));
    }

    @Test
    public void testDeniedRoutes() {
        assertFalse(AccessBlockFilter.isAllowed("GET", "devices", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "positions", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "reports/route", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("POST", "commands/send", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "geofences", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("POST", "share/device", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("PUT", "server", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("PUT", "users/42", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "users/43", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "users", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "users/420", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "session/43", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("POST", "session/token", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "passwords", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "pushx", USER_ID));
        assertFalse(AccessBlockFilter.isAllowed("GET", "notifications/types", USER_ID)); // sonda do painel
    }

    private ContainerRequestContext request(String method, String path, Object principal) {
        var context = mock(ContainerRequestContext.class);
        var securityContext = mock(SecurityContext.class);
        var uriInfo = mock(UriInfo.class);
        when(context.getMethod()).thenReturn(method);
        when(context.getSecurityContext()).thenReturn(securityContext);
        when(securityContext.getUserPrincipal()).thenReturn((UserPrincipal) principal);
        when(context.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        return context;
    }

    private AccessBlockFilter filter(AccessBlockService service) throws Exception {
        return filter(service, mock(HttpServletRequest.class));
    }

    private AccessBlockFilter filter(AccessBlockService service, HttpServletRequest request) throws Exception {
        var filter = new AccessBlockFilter();
        var field = AccessBlockFilter.class.getDeclaredField("accessBlockService");
        field.setAccessible(true);
        field.set(filter, service);
        field = AccessBlockFilter.class.getDeclaredField("request");
        field.setAccessible(true);
        field.set(filter, request);
        return filter;
    }

    private static AccessBlockService blockedService() throws Exception {
        var service = mock(AccessBlockService.class);
        when(service.checkRequestUser(USER_ID)).thenReturn(
                new AccessBlockService.Decision(true, "overdue", false, Set.of(USER_ID), 0));
        when(service.isAdministrator(1L)).thenReturn(true);
        return service;
    }

    private static HttpServletRequest impersonatedRequest(HttpSession session) {
        var request = mock(HttpServletRequest.class);
        when(request.getSession(false)).thenReturn(session);
        when(session.getAttribute(SessionHelper.USER_ID_KEY)).thenReturn(USER_ID);
        when(session.getAttribute(AccessBlockService.SESSION_IMPERSONATOR)).thenReturn(1L);
        return request;
    }

    @Test
    public void testImpersonatingAdminPasses() throws Exception {
        var context = request("GET", "devices", new UserPrincipal(USER_ID, null, null));
        filter(blockedService(), impersonatedRequest(mock(HttpSession.class))).filter(context);
        verify(context, never()).abortWith(any());
    }

    @Test
    public void testImpersonationIgnoredWithAuthorizationHeader() throws Exception {
        var context = request("GET", "devices", new UserPrincipal(USER_ID, null, null));
        when(context.getHeaderString("Authorization")).thenReturn("Bearer x");
        filter(blockedService(), impersonatedRequest(mock(HttpSession.class))).filter(context);
        verify(context).abortWith(any());
    }

    @Test
    public void testImpersonationRememberedAndCleared() throws Exception {
        var service = blockedService();
        var session = mock(HttpSession.class);
        var request = mock(HttpServletRequest.class);
        when(request.getSession(false)).thenReturn(session);
        var filter = filter(service, request);

        var login = request("GET", "session/" + USER_ID, new UserPrincipal(1L, null, null));
        filter.filter(login);
        verify(login).setProperty(AccessBlockService.SESSION_IMPERSONATOR, 1L);
        when(login.getProperty(AccessBlockService.SESSION_IMPERSONATOR)).thenReturn(1L);
        var response = mock(ContainerResponseContext.class);
        when(response.getStatus()).thenReturn(200);
        filter.filter(login, response);
        verify(session).setAttribute(AccessBlockService.SESSION_IMPERSONATOR, 1L);

        filter.filter(request("DELETE", "session", new UserPrincipal(USER_ID, null, null)));
        verify(session).removeAttribute(AccessBlockService.SESSION_IMPERSONATOR);
    }

    @Test
    public void testNonAdminDoesNotBecomeImpersonator() throws Exception {
        var session = mock(HttpSession.class);
        var request = mock(HttpServletRequest.class);
        when(request.getSession(false)).thenReturn(session);
        var login = request("GET", "session/99", new UserPrincipal(USER_ID, null, null));
        filter(blockedService(), request).filter(login);
        verify(login, never()).setProperty(any(), any());
    }

    @Test
    public void testChangesSessionUser() {
        assertTrue(AccessBlockFilter.changesSessionUser("POST", "session", false));
        assertTrue(AccessBlockFilter.changesSessionUser("DELETE", "session", false));
        assertTrue(AccessBlockFilter.changesSessionUser("GET", "session", true));
        assertTrue(AccessBlockFilter.changesSessionUser("GET", "session/openid/callback", false));
        assertFalse(AccessBlockFilter.changesSessionUser("GET", "session", false));
        assertFalse(AccessBlockFilter.changesSessionUser("GET", "devices", false));
    }

    @Test
    public void testBlockedUserGets403Json() throws Exception {
        var service = mock(AccessBlockService.class);
        when(service.checkRequestUser(USER_ID)).thenReturn(
                new AccessBlockService.Decision(true, "overdue,contract_pending", false, Set.of(USER_ID), 0));
        var context = request("GET", "devices", new UserPrincipal(USER_ID, null, null));

        filter(service).filter(context);

        var captor = ArgumentCaptor.forClass(Response.class);
        verify(context).abortWith(captor.capture());
        Response response = captor.getValue();
        assertEquals(403, response.getStatus());
        assertEquals("application/json", response.getMediaType().toString());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getEntity();
        assertEquals("ACCESS_BLOCKED", body.get("error"));
        assertEquals("overdue,contract_pending", body.get("reason"));
        assertEquals(false, body.get("inherited"));
    }

    @Test
    public void testBlockedUserAllowedRoute() throws Exception {
        var service = mock(AccessBlockService.class);
        var context = request("GET", "session", new UserPrincipal(USER_ID, null, null));

        filter(service).filter(context);

        verify(service, never()).checkRequestUser(anyLong());
        verify(context, never()).abortWith(any());
    }

    @Test
    public void testAllowedUserPasses() throws Exception {
        var service = mock(AccessBlockService.class); // check devolve null: admin ou liberado
        var context = request("GET", "devices", new UserPrincipal(USER_ID, null, null));

        filter(service).filter(context);

        verify(service).checkRequestUser(USER_ID);
        verify(context, never()).abortWith(any());
    }

    @Test
    public void testAnonymousIgnored() throws Exception {
        var service = mock(AccessBlockService.class);
        var context = request("POST", "users", null);

        filter(service).filter(context);

        verify(service, never()).checkRequestUser(anyLong());
        verify(context, never()).abortWith(any());
    }

}
