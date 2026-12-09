package org.traccar.api.resource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.LoginResult;
import org.traccar.api.security.LoginService;
import org.traccar.api.security.SecurityRequestFilter;
import org.traccar.api.security.UserPrincipal;
import org.traccar.api.security.UserSecurityContext;
import org.traccar.api.signature.TokenManager;
import org.traccar.api.signature.TokenPurpose;
import org.traccar.config.Config;
import org.traccar.database.StatisticsManager;
import org.traccar.model.User;
import org.traccar.storage.Storage;
import org.traccar.storage.StorageException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;
import jakarta.ws.rs.core.UriInfo;
import java.util.Date;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Token de usuário apagado (link revogado, dono apagado em cascata) e "entrar como" de id inexistente:
 * 401/404 limpos em vez do NPE do {@code SessionHelper.userLogin} (400 com stack trace), sempre com
 * corpo JSON curto: resposta de erro sem entidade vira a página HTML do Jetty, que repete o token.
 */
public class RdmSessionUserFilterTest {

    private static final String TOKEN = "orphan";

    private static ContainerRequestContext context(String method, String path, String token, Long principalId) {
        var context = mock(ContainerRequestContext.class);
        var uriInfo = mock(UriInfo.class);
        var query = new MultivaluedHashMap<String, String>();
        if (token != null) {
            query.add("token", token);
        }
        when(context.getMethod()).thenReturn(method);
        when(context.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        SecurityContext securityContext = principalId != null
                ? new UserSecurityContext(new UserPrincipal(principalId, null, null)) : mock(SecurityContext.class);
        when(context.getSecurityContext()).thenReturn(securityContext);
        return context;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static RdmSessionUserFilter filter(
            LoginService loginService, Storage storage, AccessBlockService accessBlockService) throws Exception {
        var filter = new RdmSessionUserFilter();
        set(filter, "loginService", loginService);
        set(filter, "storage", storage);
        set(filter, "accessBlockService", accessBlockService);
        return filter;
    }

    private static User user(long id) {
        User user = new User();
        user.setId(id);
        return user;
    }

    private static Response aborted(ContainerRequestContext context) {
        var captor = ArgumentCaptor.forClass(Response.class);
        verify(context, atMost(1)).abortWith(captor.capture());
        return captor.getAllValues().isEmpty() ? null : captor.getValue();
    }

    /** Corpo próprio (sem entidade o Jetty põe a página de erro com a URI e o token). */
    private static void assertErrorBody(Response response, String error) {
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        assertEquals(Map.of("error", error), response.getEntity());
    }

    @Test
    public void testUpstreamOrphanTokenHasNoUser() throws Exception {
        // o contrato do upstream do qual o filtro depende: token íntegro de usuário apagado não lança,
        // devolve resultado sem usuário (é o null que o SessionResource passa ao userLogin)
        var tokenManager = mock(TokenManager.class);
        var tokenData = mock(TokenManager.TokenData.class);
        when(tokenData.getUserId()).thenReturn(77L);
        when(tokenData.getId()).thenReturn(9L);
        when(tokenManager.verifyToken(TOKEN, TokenPurpose.ACCESS)).thenReturn(tokenData);
        var storage = mock(Storage.class);
        when(storage.getObject(eq(User.class), any())).thenReturn(null);
        var loginService = new LoginService(new Config(), storage, tokenManager, null, () -> null);
        LoginResult loginResult = loginService.login(TOKEN);
        assertNotNull(loginResult);
        assertNull(loginResult.getUser());

        var context = context("GET", "session", TOKEN, null);
        filter(loginService, storage, mock(AccessBlockService.class)).filter(context);
        Response response = aborted(context);
        assertEquals(401, response.getStatus());
        assertErrorBody(response, "UNAUTHORIZED"); // sem stack trace nem página do Jetty
    }

    @Test
    public void testOtherTokenOutcomes() throws Exception {
        var loginService = mock(LoginService.class);
        when(loginService.login(TOKEN)).thenReturn(new LoginResult(user(5), new Date(), 9L));
        when(loginService.login("bad")).thenThrow(new SecurityException("Token has been revoked"));
        var filter = filter(loginService, mock(Storage.class), mock(AccessBlockService.class));

        var context = context("GET", "session", TOKEN, null);
        filter.filter(context);
        assertNull(aborted(context)); // token bom: o recurso faz o login

        // revogado/expirado/desabilitado e token truncado: 401 curto (o upstream dava 401/400 com stack trace)
        when(loginService.login("cut")).thenThrow(new NegativeArraySizeException("-104"));
        for (String token : new String[] {"bad", "cut"}) {
            context = context("GET", "session", token, null);
            filter.filter(context);
            Response response = aborted(context);
            assertEquals(401, response.getStatus(), token);
            assertErrorBody(response, "UNAUTHORIZED");
        }

        // erro de banco não é credencial ruim
        when(loginService.login("db")).thenThrow(new StorageException("down"));
        context = context("GET", "session", "db", null);
        filter.filter(context);
        assertNull(aborted(context));

        context = context("GET", "session", null, null);
        filter.filter(context);
        assertNull(aborted(context));
        verify(loginService, never()).login(anyString(), anyString());
    }

    @Test
    public void testOtherRoutesUntouched() throws Exception {
        var loginService = mock(LoginService.class);
        when(loginService.login(anyString())).thenReturn(new LoginResult(null, new Date(), 9L));
        var filter = filter(loginService, mock(Storage.class), mock(AccessBlockService.class));
        for (var route : new String[][] {{"POST", "session"}, {"GET", "devices"}, {"GET", "session/token"}}) {
            var context = context(route[0], route[1], TOKEN, null);
            filter.filter(context);
            assertNull(aborted(context), route[0] + " " + route[1]);
        }
    }

    @Test
    public void testImpersonationOfMissingUser() throws Exception {
        var storage = mock(Storage.class);
        when(storage.getObject(eq(User.class), any())).thenReturn(null);
        var accessBlockService = mock(AccessBlockService.class);
        when(accessBlockService.isAdministrator(1L)).thenReturn(true);
        var filter = filter(mock(LoginService.class), storage, accessBlockService);

        var context = context("GET", "session/99", null, 1L);
        filter.filter(context);
        Response response = aborted(context);
        assertEquals(404, response.getStatus());
        assertErrorBody(response, "NOT_FOUND");

        // não administrador: o upstream recusa no checkUser; 404 aqui revelaria quais ids existem
        context = context("GET", "session/99", null, 2L);
        filter.filter(context);
        assertNull(aborted(context));
    }

    @Test
    public void testImpersonationOfExistingUserUntouched() throws Exception {
        var storage = mock(Storage.class);
        when(storage.getObject(eq(User.class), any())).thenReturn(user(5));
        var accessBlockService = mock(AccessBlockService.class);
        when(accessBlockService.isAdministrator(1L)).thenReturn(true);
        var context = context("GET", "session/5", null, 1L);
        filter(mock(LoginService.class), storage, accessBlockService).filter(context);
        assertNull(aborted(context));
    }

    @Test
    public void testBearerOrphanTokenIsUnauthorized() throws Exception {
        // Authorization: Bearer já trata usuário ausente no upstream (401, sem NPE)
        var loginService = mock(LoginService.class);
        when(loginService.login("Bearer", TOKEN)).thenReturn(new LoginResult(null, new Date(), 9L));
        var resourceInfo = mock(ResourceInfo.class);
        when(resourceInfo.getResourceMethod()).thenReturn(Object.class.getMethod("toString"));
        var request = mock(HttpServletRequest.class);
        var filter = new SecurityRequestFilter();
        set(filter, "loginService", loginService);
        set(filter, "statisticsManager", mock(StatisticsManager.class));
        set(filter, "resourceInfo", resourceInfo);
        set(filter, "request", request);
        var context = mock(ContainerRequestContext.class);
        when(context.getMethod()).thenReturn("GET");
        when(context.getHeaderString("Authorization")).thenReturn("Bearer " + TOKEN);
        var exception = assertThrows(WebApplicationException.class, () -> filter.filter(context));
        assertEquals(401, exception.getResponse().getStatus());
    }

}
