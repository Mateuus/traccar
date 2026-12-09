package org.traccar.api.resource;

import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.RdmShareService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.api.security.UserPrincipal;
import org.traccar.api.signature.TokenManager;
import org.traccar.broadcast.BroadcastService;
import org.traccar.database.MediaManager;
import org.traccar.helper.LogAction;
import org.traccar.model.Device;
import org.traccar.model.ManagedUser;
import org.traccar.model.ObjectOperation;
import org.traccar.model.Permission;
import org.traccar.model.RevokedToken;
import org.traccar.model.User;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.MemoryStorage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import jakarta.ws.rs.core.SecurityContext;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GET /api/users esconde os usuários de compartilhamento (plano §5.6); DELETE /api/users/{id} leva junto
 * os compartilhamentos do dono.
 */
public class UserResourceShareTest {

    private final MemoryStorage storage = new MemoryStorage();
    private final CacheManager cacheManager = mock(CacheManager.class);
    private final LogAction actionLogger = mock(LogAction.class);
    private final AccessBlockService accessBlockService =
            new AccessBlockService(storage, () -> new PermissionsService(storage));
    private final RdmShareService shareService = new RdmShareService(
            storage, mock(BroadcastService.class), () -> new PermissionsService(storage), mock(TokenManager.class),
            cacheManager, accessBlockService, actionLogger);

    private User addUser(String name, boolean administrator, long shareOwnerId) throws Exception {
        User user = new User();
        user.setEmail(name + "@test.com");
        user.setName(name);
        user.setAdministrator(administrator);
        if (shareOwnerId > 0) {
            user.set(ShareAttributes.KEY_OWNER, shareOwnerId);
        }
        user.setId(storage.addObject(user, new Request(new Columns.Exclude("id"))));
        return user;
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

    private UserResource resource(long actorId) throws Exception {
        var resource = new UserResource();
        var securityContext = mock(SecurityContext.class);
        when(securityContext.getUserPrincipal()).thenReturn(new UserPrincipal(actorId, null, null));
        setField(resource, "securityContext", securityContext);
        setField(resource, "storage", storage);
        setField(resource, "permissionsService", new PermissionsService(storage));
        setField(resource, "accessBlockService", accessBlockService);
        setField(resource, "shareService", shareService);
        setField(resource, "cacheManager", cacheManager);
        setField(resource, "broadcastService", mock(BroadcastService.class));
        setField(resource, "actionLogger", actionLogger);
        setField(resource, "mediaManager", mock(MediaManager.class));
        setField(resource, "request", mock(HttpServletRequest.class));
        return resource;
    }

    /** Compartilhamento novo ({@code rdm.share.ownerId}); {@code tokenId > 0} = link com token emitido. */
    private User addShare(String name, User owner, long tokenId) throws Exception {
        User share = new User();
        share.setEmail(tokenId > 0 ? "user:" + owner.getId() + ":share:" + name : name + "@test.com");
        share.setName(name);
        share.setTemporary(tokenId > 0);
        share.set(ShareAttributes.KEY_OWNER, owner.getId());
        share.set(ShareAttributes.KEY_MODE, tokenId > 0 ? ShareAttributes.MODE_LINK : ShareAttributes.MODE_LOGIN);
        if (tokenId > 0) {
            share.set(ShareAttributes.KEY_TOKEN_ID, tokenId);
        }
        share.setId(storage.addObject(share, new Request(new Columns.Exclude("id"))));
        return share;
    }

    /** Link do {@code ShareResource}: usuário temporário achado pelo e-mail-chave, sem atributo. */
    private User addLegacyShare(String email) throws Exception {
        User share = new User();
        share.setEmail(email);
        share.setName("legacy");
        share.setTemporary(true);
        share.setId(storage.addObject(share, new Request(new Columns.Exclude("id"))));
        return share;
    }

    private User stored(long id) throws Exception {
        return storage.getObject(User.class, new Request(new Columns.All(), new Condition.Equals("id", id)));
    }

    private RevokedToken revoked(long tokenId) throws Exception {
        return storage.getObject(RevokedToken.class, new Request(
                new Columns.All(), new Condition.Equals("id", tokenId)));
    }

    private List<String> names(UserResource resource, long deviceId, boolean includeShares) throws Exception {
        return resource.get(0, deviceId, false, 0, 0, null, includeShares).map(User::getName).sorted().toList();
    }

    @Test
    public void testSharesHidden() throws Exception {
        User admin = addUser("admin", true, 0);
        User owner = addUser("owner", false, 0);
        addUser("link", false, owner.getId());
        addUser("login", false, owner.getId());

        Device device = new Device();
        device.setUniqueId("1");
        device.setId(storage.addObject(device, new Request(new Columns.Exclude("id"))));
        for (User user : storage.getObjects(User.class, new Request(new Columns.All()))) {
            storage.addPermission(new Permission(User.class, user.getId(), Device.class, device.getId()));
        }

        assertEquals(List.of("admin", "owner"), names(resource(admin.getId()), 0, false));
        assertEquals(List.of("admin", "link", "login", "owner"), names(resource(admin.getId()), 0, true));
        assertEquals(List.of("admin", "owner"), names(resource(admin.getId()), device.getId(), false));
        assertEquals(List.of("admin", "link", "login", "owner"),
                names(resource(admin.getId()), device.getId(), true));
    }

    @Test
    public void testAdministratorRemovesOwnerWithShares() throws Exception {
        User admin = addUser("admin", true, 0);
        User manager = addUser("manager", false, 0);
        User owner = addUser("owner", false, 0);
        // dono gerido por outro: quem apaga é o administrador, não o gestor
        storage.addPermission(new Permission(User.class, manager.getId(), ManagedUser.class, owner.getId()));
        User other = addUser("other", false, 0);

        User link = addShare("link", owner, 501);
        User login = addShare("login", owner, 0);
        User legacy = addLegacyShare("user:" + owner.getId() + ":device:1");
        User legacyOld = addLegacyShare("owner@test.com:1");
        User otherLink = addShare("otherLink", other, 502);
        User otherLegacy = addLegacyShare("user:" + other.getId() + ":device:2");

        resource(admin.getId()).remove(owner.getId());

        assertNull(stored(owner.getId()));
        for (User share : List.of(link, login, legacy, legacyOld)) {
            assertNull(stored(share.getId()), share.getName());
            verify(cacheManager).invalidateObject(true, User.class, share.getId(), ObjectOperation.DELETE);
            verify(actionLogger).remove(any(), eq(admin.getId()), eq(User.class), eq(share.getId()));
        }
        assertNotNull(revoked(501));

        assertNotNull(stored(otherLink.getId()));
        assertNotNull(stored(otherLegacy.getId()));
        assertNull(revoked(502));
        assertNotNull(stored(manager.getId()));
    }

    @Test
    public void testManagerRemovesManagedOwnerWithShares() throws Exception {
        User manager = addUser("manager", false, 0);
        manager.setUserLimit(-1);
        storage.updateObject(manager, new Request(
                new Columns.Include("userLimit"), new Condition.Equals("id", manager.getId())));
        User owner = addUser("owner", false, 0);
        storage.addPermission(new Permission(User.class, manager.getId(), ManagedUser.class, owner.getId()));
        User link = addShare("link", owner, 601);
        User login = addShare("login", owner, 0);

        resource(manager.getId()).remove(owner.getId());

        assertNull(stored(owner.getId()));
        assertNull(stored(link.getId()));
        assertNull(stored(login.getId()));
        assertNotNull(revoked(601));
    }

    @Test
    public void testOwnerRemovesOwnAccountWithShares() throws Exception {
        User owner = addUser("owner", false, 0);
        User login = addShare("login", owner, 0);

        var resource = resource(owner.getId());
        var request = mock(HttpServletRequest.class);
        when(request.getSession()).thenReturn(mock(HttpSession.class));
        setField(resource, "request", request);
        resource.remove(owner.getId());

        assertNull(stored(login.getId()));
    }

    @Test
    public void testNoPermissionKeepsShares() throws Exception {
        User owner = addUser("owner", false, 0);
        User stranger = addUser("stranger", false, 0);
        User link = addShare("link", owner, 701);

        assertThrows(SecurityException.class, () -> resource(stranger.getId()).remove(owner.getId()));

        assertNotNull(stored(owner.getId()));
        assertNotNull(stored(link.getId()));
        assertNull(revoked(701));
        verify(cacheManager, never()).invalidateObject(eq(true), eq(User.class), anyLong(), any());
    }

    @Test
    public void testAdministratorCleansOrphanShares() throws Exception {
        User admin = addUser("admin", true, 0);
        User owner = addUser("owner", false, 0);
        User login = addShare("login", owner, 0);
        // dono apagado antes desta correção: o derivado ficou órfão
        storage.removeObject(User.class, new Request(new Condition.Equals("id", owner.getId())));

        resource(admin.getId()).remove(owner.getId());

        assertNull(stored(login.getId()));
    }

}
