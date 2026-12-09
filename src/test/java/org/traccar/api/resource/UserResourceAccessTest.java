package org.traccar.api.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.api.security.PermissionsService;
import org.traccar.api.security.UserPrincipal;
import org.traccar.helper.LogAction;
import org.traccar.model.ManagedUser;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.session.ConnectionManager;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.MemoryStorage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Condition;
import org.traccar.storage.query.Request;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.SecurityContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * O PUT /api/users/{id} de quem não é administrador não regrava rdm.access.* nem tarkan.msg.*.
 * Recurso de verdade, com PermissionsService de verdade sobre o MemoryStorage.
 */
public class UserResourceAccessTest {

    private MemoryStorage storage;
    private AccessBlockService accessBlockService;

    @BeforeEach
    public void setUp() {
        storage = new MemoryStorage();
        accessBlockService = new AccessBlockService(storage, () -> new PermissionsService(storage));
    }

    private User addUser(String email, boolean administrator, int userLimit) throws Exception {
        User user = new User();
        user.setEmail(email);
        user.setName(email);
        user.setAdministrator(administrator);
        user.setUserLimit(userLimit);
        user.set("rdm.access.blocked", "true");
        user.set("rdm.access.reasons", "overdue");
        user.set("tarkan.msg.acesso", "false");
        user.set("speedUnit", "kmh");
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
        setField(resource, "cacheManager", mock(CacheManager.class));
        setField(resource, "connectionManager", mock(ConnectionManager.class));
        setField(resource, "actionLogger", mock(LogAction.class));
        setField(resource, "request", mock(HttpServletRequest.class));
        setField(resource, "accessBlockService", accessBlockService);
        return resource;
    }

    /** O que o cliente manda: o próprio usuário, tentando se desbloquear. */
    private static User tamperedCopy(User original) {
        User copy = new User();
        copy.setId(original.getId());
        copy.setEmail(original.getEmail());
        copy.setName(original.getName());
        copy.setUserLimit(original.getUserLimit());
        copy.set("rdm.access.blocked", "false");
        copy.set("rdm.access.title", "inventado");
        copy.set("speedUnit", "mph");
        return copy;
    }

    private User stored(long id) throws Exception {
        return storage.getObject(User.class, new Request(new Columns.All(), new Condition.Equals("id", id)));
    }

    @Test
    public void testSelfCannotUnblock() throws Exception {
        User client = addUser("client@test.com", false, 0);

        resource(client.getId()).update(tamperedCopy(client));

        User result = stored(client.getId());
        assertEquals("true", result.getString("rdm.access.blocked"));
        assertEquals("overdue", result.getString("rdm.access.reasons"));
        assertEquals("false", result.getString("tarkan.msg.acesso"));
        assertNull(result.getString("rdm.access.title"));
        assertEquals("mph", result.getString("speedUnit")); // o resto continua editável
    }

    @Test
    public void testManagerCannotUnblockSubaccount() throws Exception {
        User manager = addUser("manager@test.com", false, 5);
        manager.getAttributes().clear();
        User managed = addUser("sub@test.com", false, 0);
        storage.addPermission(new Permission(User.class, manager.getId(), ManagedUser.class, managed.getId()));

        resource(manager.getId()).update(tamperedCopy(managed));

        User result = stored(managed.getId());
        assertEquals("true", result.getString("rdm.access.blocked"));
        assertEquals("false", result.getString("tarkan.msg.acesso"));
        assertEquals("mph", result.getString("speedUnit"));
    }

    @Test
    public void testAdministratorWrites() throws Exception {
        User admin = addUser("admin@test.com", true, 0);
        User client = addUser("client@test.com", false, 0);

        resource(admin.getId()).update(tamperedCopy(client));

        User result = stored(client.getId());
        assertEquals("false", result.getString("rdm.access.blocked"));
        assertEquals("inventado", result.getString("rdm.access.title"));
        assertNull(result.getString("tarkan.msg.acesso"));
    }

    @Test
    public void testManagerCannotCreateWithAccessKeys() throws Exception {
        User manager = addUser("manager@test.com", false, 5);
        manager.getAttributes().clear();

        User created = new User();
        created.setEmail("new@test.com");
        created.setName("new");
        created.set("rdm.access.blocked", "false");
        created.set("tarkan.msg.acesso", "true");
        created.set("speedUnit", "kmh");

        resource(manager.getId()).add(created);

        assertNull(created.getString("rdm.access.blocked"));
        assertNull(created.getString("tarkan.msg.acesso"));
        assertEquals("kmh", created.getString("speedUnit"));
    }

}
