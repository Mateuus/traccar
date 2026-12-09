package org.traccar.api.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.RdmShareService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.api.security.UserPrincipal;
import org.traccar.api.signature.TokenManager;
import org.traccar.broadcast.BroadcastService;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.helper.LogAction;
import org.traccar.model.Device;
import org.traccar.model.Group;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.MemoryStorage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.SecurityContext;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * /api/rdm/shares (plano de compartilhamentos, §5.8) sobre o MemoryStorage, com PermissionsService,
 * RdmShareService e AccessBlockService de verdade.
 */
public class RdmShareResourceTest {

    private MemoryStorage storage;
    private RdmShareService shareService;
    private AccessBlockService accessBlockService;
    private TokenManager tokenManager;
    private Config config;
    private User owner;
    private User other;
    private Device device1;
    private Device device2;
    private Device otherDevice;

    private User addUser(String email, boolean administrator) throws Exception {
        User user = new User();
        user.setEmail(email);
        user.setName(email);
        user.setAdministrator(administrator);
        user.setId(storage.addObject(user, new Request(new Columns.Exclude("id"))));
        return user;
    }

    private Device addDevice(String uniqueId, User user) throws Exception {
        Device device = new Device();
        device.setName(uniqueId);
        device.setUniqueId(uniqueId);
        device.setId(storage.addObject(device, new Request(new Columns.Exclude("id"))));
        if (user != null) {
            storage.addPermission(new Permission(User.class, user.getId(), Device.class, device.getId()));
        }
        return device;
    }

    @BeforeEach
    public void setUp() throws Exception {
        storage = new MemoryStorage();
        accessBlockService = new AccessBlockService(storage, () -> new PermissionsService(storage));

        tokenManager = mock(TokenManager.class);
        AtomicLong tokenIds = new AtomicLong(100);
        when(tokenManager.generateToken(anyLong(), any(Date.class), any())).thenAnswer(
                invocation -> "token-" + tokenIds.incrementAndGet());
        when(tokenManager.decodeToken(anyString())).thenAnswer(invocation -> {
            TokenManager.TokenData data = mock(TokenManager.TokenData.class);
            String token = invocation.getArgument(0);
            when(data.getId()).thenReturn(Long.parseLong(token.substring("token-".length())));
            return data;
        });

        shareService = new RdmShareService(
                storage, mock(BroadcastService.class), () -> new PermissionsService(storage), tokenManager,
                mock(CacheManager.class), accessBlockService, mock(LogAction.class));

        config = mock(Config.class);
        when(config.getBoolean(Keys.WEB_SHARE_DEVICE_COMMANDS)).thenReturn(true);
        when(config.getBoolean(Keys.WEB_SHARE_DEVICE_REPORTS)).thenReturn(true);

        owner = addUser("owner@test.com", false);
        other = addUser("other@test.com", false);
        device1 = addDevice("111", owner);
        device2 = addDevice("222", owner);
        otherDevice = addDevice("333", other);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        for (Class<?> clazz = target.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
            for (var field : clazz.getDeclaredFields()) {
                if (field.getName().equals(name) && field.getType().isInstance(value)) {
                    field.setAccessible(true);
                    field.set(target, value);
                }
            }
        }
    }

    private RdmShareResource resource(User actor) throws Exception {
        var resource = new RdmShareResource();
        var securityContext = mock(SecurityContext.class);
        when(securityContext.getUserPrincipal()).thenReturn(new UserPrincipal(actor.getId(), null, null));
        setField(resource, "securityContext", securityContext);
        setField(resource, "storage", storage);
        setField(resource, "permissionsService", new PermissionsService(storage));
        setField(resource, "config", config);
        setField(resource, "tokenManager", tokenManager);
        setField(resource, "cacheManager", mock(CacheManager.class));
        setField(resource, "broadcastService", mock(BroadcastService.class));
        setField(resource, "shareService", shareService);
        setField(resource, "accessBlockService", accessBlockService);
        setField(resource, "actionLogger", mock(LogAction.class));
        setField(resource, "request", mock(HttpServletRequest.class));
        return resource;
    }

    private static RdmShareResource.ShareRequest body(String name, String mode, String scope, Long... deviceIds) {
        var body = new RdmShareResource.ShareRequest();
        body.setName(name);
        body.setMode(mode);
        body.setScope(scope);
        body.setDeviceIds(List.of(deviceIds));
        return body;
    }

    private RdmShareResource.ShareInfo create(User actor, RdmShareResource.ShareRequest body) throws Exception {
        return (RdmShareResource.ShareInfo) resource(actor).add(body, 0).getEntity();
    }

    private User stored(long id) throws Exception {
        return storage.getObject(User.class, new Request(new Columns.All(), new Condition.Equals("id", id)));
    }

    private Set<Long> devicesOf(long userId) throws Exception {
        return Set.copyOf(storage.getObjects(Device.class, new Request(
                new Columns.Include("id"), new Condition.Permission(User.class, userId, Device.class)))
                .stream().map(Device::getId).toList());
    }

    private static int status(WebApplicationException e) {
        return e.getResponse().getStatus();
    }

    @Test
    public void testCreateLink() throws Exception {
        var body = body("João", "link", "devices", device1.getId(), device2.getId());
        body.setAllowCommands(true); // link nunca manda comando, mesmo pedindo
        var info = create(owner, body);

        User share = stored(info.id());
        assertTrue(share.getTemporary());
        assertTrue(share.getReadonly());
        assertTrue(share.getDeviceReadonly());
        assertEquals(0, share.getUserLimit());
        assertEquals(0, share.getDeviceLimit());
        assertTrue(share.getLimitCommands());
        assertFalse(info.allowCommands());
        assertNull(share.getExpirationTime());
        assertEquals(owner.getId(), ShareAttributes.getOwnerId(share));
        assertEquals("link", info.mode());
        assertNotNull(info.token());
        assertEquals(info.token(), share.getString(ShareAttributes.KEY_TOKEN));
        assertNotNull(info.historyFrom()); // padrão: a partir do compartilhamento
        assertEquals(Set.of(device1.getId(), device2.getId()), devicesOf(share.getId()));
        assertTrue(share.getEmail().startsWith("user:" + owner.getId() + ":share:"));
    }

    @Test
    public void testCreateLogin() throws Exception {
        var body = body("Motoboys", "login", "fleet");
        body.setEmail("Motoboys@Test.com");
        body.setPassword("12345678");
        body.setAllowCommands(true);
        body.setHistoryFrom("all");
        var info = create(owner, body);

        User share = stored(info.id());
        assertFalse(share.getTemporary());
        assertEquals("motoboys@test.com", share.getEmail());
        assertTrue(share.isPasswordValid("12345678"));
        assertTrue(info.allowCommands());
        assertNull(info.historyFrom());
        assertNull(info.token());
        assertEquals(Set.of(device1.getId(), device2.getId()), devicesOf(share.getId()));
    }

    @Test
    public void testLoginCommandsNeedOwnerRight() throws Exception {
        owner.setLimitCommands(true);
        var body = body("Equipe", "login", "fleet");
        body.setEmail("equipe@test.com");
        body.setPassword("12345678");
        body.setAllowCommands(true);
        var e = assertThrows(WebApplicationException.class, () -> create(owner, body));
        assertEquals(403, status(e));
    }

    @Test
    public void testValidation() throws Exception {
        assertEquals(403, status(assertThrows(WebApplicationException.class,
                () -> create(owner, body("x", "link", "devices", otherDevice.getId())))));
        assertEquals(400, status(assertThrows(WebApplicationException.class,
                () -> create(owner, body("x", "link", "devices")))));
        assertEquals(400, status(assertThrows(WebApplicationException.class,
                () -> create(owner, body(" ", "link", "devices", device1.getId())))));

        var shortPassword = body("x", "login", "fleet");
        shortPassword.setEmail("a@test.com");
        shortPassword.setPassword("123");
        assertEquals(400, status(assertThrows(WebApplicationException.class, () -> create(owner, shortPassword))));

        var duplicate = body("x", "login", "fleet");
        duplicate.setEmail("other@test.com");
        duplicate.setPassword("12345678");
        assertEquals(409, status(assertThrows(WebApplicationException.class, () -> create(owner, duplicate))));

        var past = body("x", "link", "devices", device1.getId());
        past.setExpiration(new Date(System.currentTimeMillis() - 1000));
        assertEquals(400, status(assertThrows(WebApplicationException.class, () -> create(owner, past))));
    }

    @Test
    public void testExpirationCappedByOwner() throws Exception {
        Date ownerExpiration = new Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(5));
        owner.setExpirationTime(ownerExpiration);
        var body = body("x", "link", "devices", device1.getId());
        body.setExpiration(new Date(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(30)));
        assertEquals(ownerExpiration, create(owner, body).expiration());

        var noExpiration = body("y", "link", "devices", device1.getId());
        noExpiration.setExpiration(null);
        assertEquals(ownerExpiration, create(owner, noExpiration).expiration());
    }

    @Test
    public void testLimit() throws Exception {
        create(owner, body("1", "link", "devices", device1.getId()));
        create(owner, body("2", "link", "devices", device1.getId()));
        var e = assertThrows(WebApplicationException.class,
                () -> create(owner, body("3", "link", "devices", device1.getId())));
        assertEquals(422, status(e)); // 2 veículos = 2 compartilhamentos

        owner.set(ShareAttributes.KEY_LIMIT, 3);
        create(owner, body("3", "link", "devices", device1.getId()));
    }

    @Test
    public void testExpiredDoesNotCount() throws Exception {
        var first = create(owner, body("1", "link", "devices", device1.getId()));
        create(owner, body("2", "link", "devices", device1.getId()));
        stored(first.id()).setExpirationTime(new Date(System.currentTimeMillis() - 1000));
        create(owner, body("3", "link", "devices", device1.getId()));

        // reativar o expirado esbarra no limite
        var reactivate = new RdmShareResource.ShareRequest();
        reactivate.setExpiration(null);
        var e = assertThrows(WebApplicationException.class, () -> resource(owner).update(first.id(), reactivate, 0));
        assertEquals(422, status(e));
    }

    @Test
    public void testUpdate() throws Exception {
        var info = create(owner, body("João", "link", "devices", device1.getId()));

        var change = new RdmShareResource.ShareRequest();
        change.setName("João 2");
        change.setDeviceIds(List.of(device2.getId()));
        change.setHistoryFrom("all");
        change.setAllowReports(false);
        change.setAllowCommands(true);
        var updated = resource(owner).update(info.id(), change, 0);

        assertEquals("João 2", updated.name());
        assertEquals(List.of(device2.getId()), updated.deviceIds());
        assertNull(updated.historyFrom());
        assertFalse(updated.allowReports());
        assertFalse(updated.allowCommands());
        assertEquals(info.token(), updated.token()); // editar não troca o link
        assertEquals(Set.of(device2.getId()), devicesOf(info.id()));

        var mode = new RdmShareResource.ShareRequest();
        mode.setMode("login");
        assertEquals(400, status(assertThrows(WebApplicationException.class,
                () -> resource(owner).update(info.id(), mode, 0))));
    }

    @Test
    public void testUpdateLoginPassword() throws Exception {
        var body = body("Equipe", "login", "devices", device1.getId());
        body.setEmail("equipe@test.com");
        body.setPassword("12345678");
        var info = create(owner, body);

        var change = new RdmShareResource.ShareRequest();
        change.setPassword("outrasenha");
        resource(owner).update(info.id(), change, 0);
        assertTrue(stored(info.id()).isPasswordValid("outrasenha"));
    }

    @Test
    public void testRegenerateToken() throws Exception {
        var info = create(owner, body("João", "link", "devices", device1.getId()));
        var regenerated = resource(owner).regenerateToken(info.id(), 0);
        assertNotEquals(info.token(), regenerated.token());
        assertEquals(regenerated.token(), stored(info.id()).getString(ShareAttributes.KEY_TOKEN));
    }

    @Test
    public void testRevoke() throws Exception {
        var info = create(owner, body("João", "link", "devices", device1.getId()));
        resource(owner).remove(info.id(), 0);
        assertNull(stored(info.id()));
        assertTrue(resource(owner).get(0).isEmpty());
    }

    @Test
    public void testOtherUserCannotSeeOrTouch() throws Exception {
        var info = create(owner, body("João", "link", "devices", device1.getId()));

        assertTrue(resource(other).get(0).isEmpty());
        assertEquals(404, status(assertThrows(WebApplicationException.class,
                () -> resource(other).remove(info.id(), 0))));
        assertEquals(404, status(assertThrows(WebApplicationException.class,
                () -> resource(other).update(info.id(), new RdmShareResource.ShareRequest(), 0))));
        assertEquals(403, status(assertThrows(WebApplicationException.class,
                () -> resource(other).get(owner.getId()))));
        assertNotNull(stored(info.id()));
    }

    @Test
    public void testAdministratorActsForClient() throws Exception {
        User admin = addUser("admin@test.com", true);
        var info = (RdmShareResource.ShareInfo) resource(admin).add(
                body("Suporte", "link", "devices", device1.getId()), owner.getId()).getEntity();
        assertEquals(owner.getId(), ShareAttributes.getOwnerId(stored(info.id())));
        assertEquals(1, resource(owner).get(0).size());
        assertEquals(1, resource(admin).get(owner.getId()).size());
    }

    @Test
    public void testShareUserCannotShare() throws Exception {
        var body = body("Equipe", "login", "fleet");
        body.setEmail("equipe@test.com");
        body.setPassword("12345678");
        User share = stored(create(owner, body).id());
        assertEquals(403, status(assertThrows(WebApplicationException.class,
                () -> create(share, body("x", "link", "devices", device1.getId())))));
    }

    @Test
    public void testFleetSeesNewDevice() throws Exception {
        User share = stored(create(owner, body("Frota", "link", "fleet")).id());
        assertEquals(Set.of(device1.getId(), device2.getId()), devicesOf(share.getId()));

        // veículo novo do dono (POST /api/permissions dispara invalidatePermission)
        Device device3 = addDevice("444", owner);
        shareService.invalidatePermission(false, User.class, owner.getId(), Device.class, device3.getId(), true);
        assertEquals(Set.of(device1.getId(), device2.getId(), device3.getId()), devicesOf(share.getId()));

        // veículo que sai do dono sai do compartilhamento
        storage.removePermission(new Permission(User.class, owner.getId(), Device.class, device1.getId()));
        shareService.invalidatePermission(false, User.class, owner.getId(), Device.class, device1.getId(), false);
        assertEquals(Set.of(device2.getId(), device3.getId()), devicesOf(share.getId()));

        // grupo do dono é espelhado: veículo que entra no grupo aparece sem nenhuma ação
        Group group = new Group();
        group.setName("g");
        group.setId(storage.addObject(group, new Request(new Columns.Exclude("id"))));
        storage.addPermission(new Permission(User.class, owner.getId(), Group.class, group.getId()));
        shareService.invalidatePermission(false, User.class, owner.getId(), Group.class, group.getId(), true);
        Device grouped = addDevice("555", null);
        grouped.setGroupId(group.getId());
        assertTrue(devicesOf(share.getId()).contains(grouped.getId()));
    }

    @Test
    public void testDevicesScopeLosesTransferredDevice() throws Exception {
        User share = stored(create(owner, body("João", "link", "devices", device1.getId(), device2.getId())).id());
        storage.removePermission(new Permission(User.class, owner.getId(), Device.class, device1.getId()));
        shareService.invalidatePermission(false, User.class, owner.getId(), Device.class, device1.getId(), false);
        assertEquals(Set.of(device2.getId()), devicesOf(share.getId()));

        // vínculo novo do dono não entra num compartilhamento de veículos escolhidos
        Device device3 = addDevice("444", owner);
        shareService.invalidatePermission(false, User.class, owner.getId(), Device.class, device3.getId(), true);
        assertEquals(Set.of(device2.getId()), devicesOf(share.getId()));
    }

    @Test
    public void testOwnerBlockedCascades() throws Exception {
        var body = body("Equipe", "login", "fleet");
        body.setEmail("equipe@test.com");
        body.setPassword("12345678");
        User login = stored(create(owner, body).id());
        User link = stored(create(owner, body("João", "link", "devices", device1.getId())).id());

        assertNull(accessBlockService.check(login));
        owner.set("rdm.access.blocked", "true");
        accessBlockService.userUpdated(owner.getId());

        assertEquals(AccessBlockService.REASON_PARENT, accessBlockService.check(login).reasons());
        assertEquals(AccessBlockService.REASON_PARENT, accessBlockService.check(link).reasons());
    }

    @Test
    public void testLegacySharesListedAndRevocable() throws Exception {
        User legacy = new User();
        legacy.setName("velho");
        legacy.setEmail("user:" + owner.getId() + ":device:" + device1.getId());
        legacy.setTemporary(true);
        legacy.setId(storage.addObject(legacy, new Request(new Columns.Exclude("id"))));
        storage.addPermission(new Permission(User.class, legacy.getId(), Device.class, device1.getId()));

        var list = resource(owner).get(0);
        assertEquals(1, list.size());
        assertTrue(list.get(0).legacy());
        assertEquals(List.of(device1.getId()), list.get(0).deviceIds());
        assertEquals(404, status(assertThrows(WebApplicationException.class,
                () -> resource(owner).update(legacy.getId(), new RdmShareResource.ShareRequest(), 0))));
        assertTrue(resource(other).get(0).isEmpty());

        resource(owner).remove(legacy.getId(), 0);
        assertNull(stored(legacy.getId()));
    }

}
