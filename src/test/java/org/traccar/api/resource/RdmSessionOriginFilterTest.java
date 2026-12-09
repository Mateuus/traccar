package org.traccar.api.resource;

import org.junit.jupiter.api.Test;
import org.traccar.helper.LogAction;
import org.traccar.helper.SessionHelper;
import org.traccar.model.User;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Sessão criada por GET (entrada por token, "entrar como") atrás do proxy do Next: o {@code Host} que
 * chega ao Traccar é o do próprio Traccar, o {@code Origin} dos POST é o do painel.
 */
public class RdmSessionOriginFilterTest {

    private static final String PANEL = "https://app.example.com";
    private static final String PROXIED_HOST = "192.168.5.14:8082";

    /** Cookie de sessão do navegador: uma sessão só, guardada entre requisições. */
    private static final class Browser {
        private final Map<String, Object> attributes = new HashMap<>();
        private boolean exists;
        private final HttpSession session = mock(HttpSession.class);

        Browser() {
            when(session.getAttribute(anyString())).thenAnswer(i -> attributes.get(i.<String>getArgument(0)));
            doAnswer(i -> attributes.put(i.getArgument(0), i.getArgument(1)))
                    .when(session).setAttribute(anyString(), any());
            doAnswer(i -> attributes.remove(i.<String>getArgument(0))).when(session).removeAttribute(anyString());
            doAnswer(i -> {
                attributes.clear(); // o Jetty cria outra; para o teste basta zerar
                return null;
            }).when(session).invalidate();
        }

        HttpServletRequest request(Map<String, String> headers) {
            var request = mock(HttpServletRequest.class);
            Map<String, String> byName = new TreeMap<>(String.CASE_INSENSITIVE_ORDER); // como o servlet
            byName.putAll(headers);
            when(request.getHeader(anyString())).thenAnswer(i -> byName.get(i.<String>getArgument(0)));
            when(request.getSession()).thenAnswer(i -> {
                exists = true;
                return session;
            });
            when(request.getSession(false)).thenAnswer(i -> exists ? session : null);
            return request;
        }
    }

    private static ContainerRequestContext context(String method, String path, boolean token) {
        var context = mock(ContainerRequestContext.class);
        var uriInfo = mock(UriInfo.class);
        var query = new MultivaluedHashMap<String, String>();
        if (token) {
            query.add("token", "abc");
        }
        Map<String, Object> properties = new HashMap<>();
        when(context.getMethod()).thenReturn(method);
        when(context.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(context.getProperty(anyString())).thenAnswer(i -> properties.get(i.<String>getArgument(0)));
        doAnswer(i -> properties.put(i.getArgument(0), i.getArgument(1)))
                .when(context).setProperty(anyString(), any());
        return context;
    }

    private static ContainerResponseContext response(int status) {
        var response = mock(ContainerResponseContext.class);
        when(response.getStatus()).thenReturn(status);
        return response;
    }

    private static RdmSessionOriginFilter filter(HttpServletRequest request) throws Exception {
        var filter = new RdmSessionOriginFilter();
        var field = RdmSessionOriginFilter.class.getDeclaredField("request");
        field.setAccessible(true);
        field.set(filter, request);
        return filter;
    }

    private static User user(long id) {
        User user = new User();
        user.setId(id);
        return user;
    }

    /** Uma requisição pelo Jersey: filtro de entrada, recurso (o login do upstream), filtro de saída. */
    private static void login(
            Browser browser, Map<String, String> headers, String method, String path, boolean token, long userId)
            throws Exception {
        var request = browser.request(headers);
        var context = context(method, path, token);
        var filter = filter(request);
        filter.filter(context);
        SessionHelper.userLogin(mock(LogAction.class), request, user(userId), null, token ? 9L : null);
        filter.filter(context, response(200));
    }

    private static boolean post(Browser browser, String origin) {
        return SessionHelper.isSessionOriginValid(browser.request(Map.of("Origin", origin, "Host", PROXIED_HOST)));
    }

    @Test
    public void testUpstreamRejectsTokenSessionBehindProxy() {
        // sem o filtro: é o 401 do POST /api/session/token do convidado de link
        var browser = new Browser();
        var request = browser.request(Map.of("Host", PROXIED_HOST, "Referer", PANEL + "/?token=abc"));
        SessionHelper.userLogin(mock(LogAction.class), request, user(5), null, 9L);
        assertFalse(post(browser, PANEL));
    }

    @Test
    public void testTokenLoginBehindProxyKeepsPanelOrigin() throws Exception {
        var browser = new Browser();
        login(browser, Map.of(
                "Host", PROXIED_HOST, "X-Forwarded-Host", "app.example.com", "Referer", PANEL + "/?token=abc"),
                "GET", "session", true, 5);
        assertEquals(PANEL, browser.attributes.get(SessionHelper.ORIGIN_KEY));
        assertTrue(post(browser, PANEL));
        assertFalse(post(browser, "https://evil.example.com"));
        assertFalse(post(browser, "https://192.168.5.14:8082")); // sessão com origem: só a gravada
        // GET da mesma origem não manda Origin: continua passando
        assertTrue(SessionHelper.isSessionOriginValid(browser.request(Map.of("Host", PROXIED_HOST))));
    }

    @Test
    public void testTokenLoginWithoutRefererKeepsUpstreamRule() throws Exception {
        var browser = new Browser();
        login(browser, Map.of("Host", PROXIED_HOST), "GET", "session", true, 5);
        assertNull(browser.attributes.get(SessionHelper.ORIGIN_KEY));
        assertFalse(post(browser, PANEL));
        assertTrue(post(browser, "http://192.168.5.14:8082")); // traccar-web servido pelo próprio Jetty
    }

    @Test
    public void testOriginHeaderWins() throws Exception {
        var browser = new Browser();
        login(browser, Map.of("Host", PROXIED_HOST, "Origin", PANEL, "Referer", "https://other.example.com/"),
                "GET", "session", true, 5);
        assertEquals(PANEL, browser.attributes.get(SessionHelper.ORIGIN_KEY));
    }

    @Test
    public void testImpersonationInheritsPreviousOrigin() throws Exception {
        var browser = new Browser();
        login(browser, Map.of("Host", PROXIED_HOST, "Origin", PANEL), "POST", "session", false, 1);
        assertEquals(PANEL, browser.attributes.get(SessionHelper.ORIGIN_KEY));
        // "entrar como": GET sem Origin e, aqui, sem Referer
        login(browser, Map.of("Host", PROXIED_HOST), "GET", "session/5", false, 5);
        assertEquals(5L, browser.attributes.get(SessionHelper.USER_ID_KEY));
        assertEquals(PANEL, browser.attributes.get(SessionHelper.ORIGIN_KEY));
        assertTrue(post(browser, PANEL));
        assertFalse(post(browser, "https://evil.example.com"));
    }

    @Test
    public void testImpersonationFallsBackToReferer() throws Exception {
        var browser = new Browser();
        login(browser, Map.of("Host", PROXIED_HOST, "Referer", PANEL + "/settings/users"),
                "GET", "session/5", false, 5);
        assertEquals(PANEL, browser.attributes.get(SessionHelper.ORIGIN_KEY));
    }

    @Test
    public void testOtherRoutesUntouched() throws Exception {
        // GET /api/session sem token (só consulta), OpenID e respostas de erro não gravam nada
        for (var route : new Object[][] {
                {"GET", "session", false, 200}, {"GET", "session/openid/callback", false, 200},
                {"GET", "session", true, 401}, {"GET", "session/5", false, 403}}) {
            var browser = new Browser();
            var request = browser.request(Map.of("Host", PROXIED_HOST, "Referer", PANEL + "/"));
            SessionHelper.userLogin(mock(LogAction.class), request, user(5), null, null);
            var context = context((String) route[0], (String) route[1], (Boolean) route[2]);
            var filter = filter(request);
            filter.filter(context);
            filter.filter(context, response((Integer) route[3]));
            assertNull(browser.attributes.get(SessionHelper.ORIGIN_KEY), route[1] + " " + route[3]);
        }
    }

    @Test
    public void testOriginOf() {
        assertEquals("https://app.example.com", RdmSessionOriginFilter.originOf("https://App.Example.com/x?token=1"));
        assertEquals("https://app.example.com", RdmSessionOriginFilter.originOf("https://app.example.com:443/"));
        assertEquals("http://app.example.com", RdmSessionOriginFilter.originOf("http://app.example.com:80"));
        assertEquals("http://192.168.5.14:3002", RdmSessionOriginFilter.originOf("http://192.168.5.14:3002/map"));
        assertEquals("https://app.example.com:8443", RdmSessionOriginFilter.originOf("https://app.example.com:8443/"));
        assertEquals("http://[::1]:3000", RdmSessionOriginFilter.originOf("http://[::1]:3000/"));
        assertNull(RdmSessionOriginFilter.originOf(null));
        assertNull(RdmSessionOriginFilter.originOf(""));
        assertNull(RdmSessionOriginFilter.originOf("null"));
        assertNull(RdmSessionOriginFilter.originOf("/relative/path"));
        assertNull(RdmSessionOriginFilter.originOf("javascript:alert(1)"));
        assertNull(RdmSessionOriginFilter.originOf("ftp://app.example.com/"));
        assertNull(RdmSessionOriginFilter.originOf("http://exa mple.com/"));
    }

    @Test
    public void testImpersonationRoute() {
        assertTrue(RdmSessionOriginFilter.isImpersonation("GET", "session/12"));
        assertFalse(RdmSessionOriginFilter.isImpersonation("GET", "session"));
        assertFalse(RdmSessionOriginFilter.isImpersonation("GET", "session/token"));
        assertFalse(RdmSessionOriginFilter.isImpersonation("POST", "session/12"));
        assertFalse(RdmSessionOriginFilter.isImpersonation("GET", "session/openid/auth"));
    }

}
