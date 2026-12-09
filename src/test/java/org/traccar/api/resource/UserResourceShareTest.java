package org.traccar.api.resource;

import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.ShareAttributes;
import org.traccar.api.security.UserPrincipal;
import org.traccar.model.Device;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.storage.MemoryStorage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;

import jakarta.ws.rs.core.SecurityContext;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** GET /api/users esconde os usuários de compartilhamento (plano §5.6). */
public class UserResourceShareTest {

    private final MemoryStorage storage = new MemoryStorage();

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
        setField(resource, "accessBlockService",
                new AccessBlockService(storage, () -> new PermissionsService(storage)));
        return resource;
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

}
