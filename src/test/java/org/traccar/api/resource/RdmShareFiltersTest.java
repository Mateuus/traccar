package org.traccar.api.resource;

import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessAttributes;
import org.traccar.api.security.RdmShareService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.api.security.UserPrincipal;
import org.traccar.api.security.UserSecurityContext;
import org.traccar.model.Event;
import org.traccar.model.User;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.ws.rs.core.UriInfo;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Trava do derivado (RdmShareGuardFilter) e corte de histórico (RdmShareHistoryFilter). */
public class RdmShareFiltersTest {

    @Test
    public void testForbiddenRoutes() {
        // "entrar como" nunca, nem para login
        assertTrue(RdmShareGuardFilter.isForbidden("GET", "session/2", false));
        assertFalse(RdmShareGuardFilter.isForbidden("GET", "session", false));
        assertFalse(RdmShareGuardFilter.isForbidden("POST", "session/token", false));
        // usuários: só leitura
        assertTrue(RdmShareGuardFilter.isForbidden("PUT", "users/5", false));
        assertTrue(RdmShareGuardFilter.isForbidden("DELETE", "users/2", false));
        assertTrue(RdmShareGuardFilter.isForbidden("POST", "users", false));
        assertFalse(RdmShareGuardFilter.isForbidden("GET", "users/5", false));
        // vínculos e compartilhamentos
        assertTrue(RdmShareGuardFilter.isForbidden("POST", "permissions", false));
        assertTrue(RdmShareGuardFilter.isForbidden("POST", "permissions/bulk", false));
        assertTrue(RdmShareGuardFilter.isForbidden("DELETE", "permissions", false));
        assertTrue(RdmShareGuardFilter.isForbidden("POST", "share/device", false));
        assertTrue(RdmShareGuardFilter.isForbidden("GET", "rdm/shares", false));
        // comando: link nunca; login segue as flags do usuário
        assertTrue(RdmShareGuardFilter.isForbidden("POST", "commands/send", true));
        assertFalse(RdmShareGuardFilter.isForbidden("GET", "commands/types", true));
        assertFalse(RdmShareGuardFilter.isForbidden("POST", "commands/send", false));
        // o resto passa
        assertFalse(RdmShareGuardFilter.isForbidden("GET", "devices", true));
        assertFalse(RdmShareGuardFilter.isForbidden("GET", "reports/route", true));
    }

    @Test
    public void testLinkTokenOnlyForSameToken() {
        User user = new User();
        user.set(ShareAttributes.KEY_TOKEN, "abc");
        user.set(ShareAttributes.KEY_TOKEN_ID, 42L);
        assertEquals(200, RdmShareGuardFilter.linkTokenResponse(user, 42L).getStatus());
        assertEquals("abc", RdmShareGuardFilter.linkTokenResponse(user, 42L).getEntity());
        assertEquals(403, RdmShareGuardFilter.linkTokenResponse(user, 7L).getStatus());
        assertEquals(403, RdmShareGuardFilter.linkTokenResponse(user, null).getStatus());
    }

    @Test
    public void testErrorResponsesHaveBody() {
        // sem entidade, o Jersey chama sendError e o Jetty responde HTML repetindo a URI (?token=)
        for (Response.Status status : List.of(
                Response.Status.UNAUTHORIZED, Response.Status.NOT_FOUND, Response.Status.SERVICE_UNAVAILABLE)) {
            Response response = RdmShareGuardFilter.errorResponse(status);
            assertEquals(status.getStatusCode(), response.getStatus());
            assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
            assertEquals(Map.of("error", status.name()), response.getEntity());
        }
        // contrato do painel: 403 SHARE_FORBIDDEN, mesmo JSON de antes
        Response forbidden = RdmShareGuardFilter.forbiddenResponse();
        assertEquals(403, forbidden.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, forbidden.getMediaType());
        assertEquals(Map.of("error", "SHARE_FORBIDDEN"), forbidden.getEntity());
    }

    @Test
    public void testEventBeforeCutIsNotFoundWithBody() throws Exception {
        User user = new User();
        user.setId(5);
        user.set(ShareAttributes.KEY_OWNER, 2L);
        user.set(ShareAttributes.KEY_HISTORY_FROM, "2026-12-01T00:00:00Z");
        var shareService = mock(RdmShareService.class);
        when(shareService.getRequestUser(5L)).thenReturn(user);
        var filter = new RdmShareGuardFilter();
        var field = RdmShareGuardFilter.class.getDeclaredField("shareService");
        field.setAccessible(true);
        field.set(filter, shareService);

        var request = mock(ContainerRequestContext.class);
        var uriInfo = mock(UriInfo.class);
        when(request.getMethod()).thenReturn("GET");
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(uriInfo.getPath()).thenReturn("events/9");
        when(request.getSecurityContext()).thenReturn(new UserSecurityContext(new UserPrincipal(5L, null, null)));
        Event event = new Event();
        event.setEventTime(new Date(ShareAttributes.parseDate("2026-11-30T00:00:00Z").getTime()));
        var response = mock(ContainerResponseContext.class);
        when(response.getStatus()).thenReturn(200);
        when(response.getEntity()).thenReturn(event);

        filter.filter(request, response);
        verify(response).setStatus(404);
        // corpo próprio: com entidade nula o Jetty responderia a página HTML de erro
        verify(response).setEntity(eq(Map.of("error", "NOT_FOUND")), any(), eq(MediaType.APPLICATION_JSON_TYPE));
    }

    @Test
    public void testHistoryPaths() {
        for (String path : List.of(
                "positions", "positions/kml", "positions/kmz", "positions/csv", "positions/gpx",
                "reports/combined", "reports/route", "reports/route/xlsx", "reports/route/mail",
                "reports/events", "reports/events/xlsx", "reports/geofences", "reports/summary",
                "reports/summary/xlsx", "reports/trips", "reports/trips/xlsx", "reports/stops",
                "reports/stops/mail", "statistics", "statistics/devices")) {
            assertTrue(RdmShareHistoryFilter.isHistoryPath(path), path);
        }
        assertFalse(RdmShareHistoryFilter.isHistoryPath("devices"));
        assertFalse(RdmShareHistoryFilter.isHistoryPath("events/1"));
    }

    private static MultivaluedMap<String, String> query(String from, String to) {
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        if (from != null) {
            parameters.add("from", from);
        }
        if (to != null) {
            parameters.add("to", to);
        }
        return parameters;
    }

    private static URI uri(String from, String to) {
        return UriBuilder.fromUri("http://host/api/reports/route?deviceId=1")
                .queryParam("from", from).queryParam("to", to).build();
    }

    private static String param(URI uri, String name) {
        for (String pair : uri.getRawQuery().split("&")) {
            if (pair.startsWith(name + "=")) {
                return URLDecoder.decode(pair.substring(name.length() + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    @Test
    public void testClamp() {
        Date cut = ShareAttributes.parseDate("2026-12-08T21:00:00Z");

        // from antes do corte vira o corte; to fica
        URI clamped = RdmShareHistoryFilter.clamp(
                uri("2026-12-01T00:00:00Z", "2026-12-10T00:00:00Z"),
                query("2026-12-01T00:00:00Z", "2026-12-10T00:00:00Z"), cut);
        assertEquals("2026-12-08T21:00:00Z", param(clamped, "from"));
        assertEquals("2026-12-10T00:00:00Z", param(clamped, "to"));
        assertEquals("1", param(clamped, "deviceId"));

        // período inteiro antes do corte: vira o instante do corte (resposta vazia)
        clamped = RdmShareHistoryFilter.clamp(
                uri("2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z"),
                query("2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z"), cut);
        assertEquals("2026-12-08T21:00:00Z", param(clamped, "from"));
        assertEquals("2026-12-08T21:00:00Z", param(clamped, "to"));

        // depois do corte: nada muda
        assertNull(RdmShareHistoryFilter.clamp(
                uri("2026-12-09T00:00:00Z", "2026-12-10T00:00:00Z"),
                query("2026-12-09T00:00:00Z", "2026-12-10T00:00:00Z"), cut));

        // from com fuso também é comparado no instante certo
        assertNull(RdmShareHistoryFilter.clamp(
                uri("2026-12-08T19:00:00-03:00", "2026-12-10T00:00:00Z"),
                query("2026-12-08T19:00:00-03:00", "2026-12-10T00:00:00Z"), cut));

        // from ilegível vira o corte
        clamped = RdmShareHistoryFilter.clamp(
                uri("ontem", "2026-12-10T00:00:00Z"), query("ontem", "2026-12-10T00:00:00Z"), cut);
        assertEquals("2026-12-08T21:00:00Z", param(clamped, "from"));
    }

    @Test
    public void testShareAttributesProtected() {
        assertTrue(AccessAttributes.isProtected(ShareAttributes.KEY_OWNER));
        assertTrue(AccessAttributes.isProtected(ShareAttributes.KEY_LIMIT));
        assertTrue(AccessAttributes.isProtected(ShareAttributes.KEY_TOKEN));
        assertFalse(AccessAttributes.isProtected("rdm.sharer"));

        User before = new User();
        before.set(ShareAttributes.KEY_LIMIT, 5);
        User after = new User();
        after.set(ShareAttributes.KEY_LIMIT, 99);
        after.set(ShareAttributes.KEY_OWNER, 1L);
        AccessAttributes.preserve(before, after);
        assertEquals(5, after.getAttributes().get(ShareAttributes.KEY_LIMIT));
        assertFalse(after.hasAttribute(ShareAttributes.KEY_OWNER));
    }

    @Test
    public void testOwnerId() {
        User user = new User();
        assertEquals(0, ShareAttributes.getOwnerId(user));
        user.getAttributes().put(ShareAttributes.KEY_OWNER, 12);
        assertEquals(12, ShareAttributes.getOwnerId(user));
        user.getAttributes().put(ShareAttributes.KEY_OWNER, "13");
        assertEquals(13, ShareAttributes.getOwnerId(user));
        user.getAttributes().put(ShareAttributes.KEY_OWNER, "x");
        assertFalse(ShareAttributes.isShare(user));
    }

}
