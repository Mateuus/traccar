package org.traccar.api.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.traccar.helper.SessionHelper;
import org.traccar.model.ManagedUser;
import org.traccar.model.Permission;
import org.traccar.model.User;
import org.traccar.storage.MemoryStorage;
import org.traccar.storage.query.Columns;
import org.traccar.storage.query.Request;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class AccessBlockServiceTest {

    private MemoryStorage storage;
    private AccessBlockService service;
    private long time;

    @BeforeEach
    public void setUp() {
        storage = new MemoryStorage();
        service = new AccessBlockService(storage, () -> new PermissionsService(storage));
        time = 1_000_000;
        service.setClock(() -> time);
    }

    private User addUser(String email, boolean administrator) throws Exception {
        User user = new User();
        user.setEmail(email);
        user.setName(email);
        user.setAdministrator(administrator);
        user.setId(storage.addObject(user, new Request(new Columns.Exclude("id"))));
        return user;
    }

    private void block(User user, String reasons) {
        user.set(AccessAttributes.KEY_BLOCKED, "true");
        user.set(AccessAttributes.KEY_REASONS, reasons);
    }

    private void manage(User manager, User managed) throws Exception {
        manager.setUserLimit(-1);
        storage.addPermission(new Permission(User.class, manager.getId(), ManagedUser.class, managed.getId()));
    }

    @Test
    public void testNotBlocked() throws Exception {
        User user = addUser("client@test.com", false);
        assertNull(service.check(user));
        user.set(AccessAttributes.KEY_BLOCKED, "false");
        assertNull(service.check(user));
    }

    @Test
    public void testOwnBlock() throws Exception {
        User user = addUser("client@test.com", false);
        block(user, "overdue,contract_pending");
        var decision = service.check(user);
        assertNotNull(decision);
        assertTrue(decision.blocked());
        assertFalse(decision.inherited());
        assertEquals("overdue,contract_pending", decision.reasons());
    }

    @Test
    public void testAdministratorNeverBlocked() throws Exception {
        User admin = addUser("admin@test.com", true);
        block(admin, "manual");
        assertNull(service.check(admin));
    }

    @Test
    public void testCascadeToManagedUser() throws Exception {
        User manager = addUser("manager@test.com", false);
        User managed = addUser("sub@test.com", false);
        User managedOfManaged = addUser("subsub@test.com", false);
        manage(manager, managed);
        manage(managed, managedOfManaged);
        block(manager, "overdue");

        var decision = service.check(managed);
        assertNotNull(decision);
        assertTrue(decision.inherited());
        assertEquals(AccessBlockService.REASON_PARENT, decision.reasons()); // motivo real não vaza

        decision = service.check(managedOfManaged);
        assertNotNull(decision);
        assertTrue(decision.inherited());
    }

    @Test
    public void testAdministratorManagerDoesNotCascade() throws Exception {
        User admin = addUser("admin@test.com", true);
        User managed = addUser("sub@test.com", false);
        manage(admin, managed);
        block(admin, "manual");
        assertNull(service.check(managed));
    }

    @Test
    public void testShareLinkOfBlockedOwner() throws Exception {
        User owner = addUser("owner@test.com", false);
        User share = addUser("owner@test.com:123456789012345", false);
        share.setTemporary(true);
        block(owner, "contract_pending");

        var decision = service.check(share);
        assertNotNull(decision);
        assertTrue(decision.inherited());
        assertEquals(AccessBlockService.REASON_PARENT, decision.reasons());
    }

    @Test
    public void testShareLinkOfBlockedOwnerNewKey() throws Exception {
        User owner = addUser("owner@test.com", false);
        User other = addUser("other@test.com", false);
        User share = addUser("user:" + owner.getId() + ":device:42:para o guincho", false);
        share.setTemporary(true);
        User plain = addUser("user:" + owner.getId() + ":device:42", false);
        plain.setTemporary(true);
        User otherShare = addUser("user:" + other.getId() + ":device:42", false);
        otherShare.setTemporary(true);
        block(owner, "overdue");

        var decision = service.check(share);
        assertNotNull(decision);
        assertTrue(decision.inherited());
        assertEquals(AccessBlockService.REASON_PARENT, decision.reasons());
        assertNotNull(service.check(plain));
        assertNull(service.check(otherShare));
    }

    @Test
    public void testShareKeyIgnoredForNonTemporaryOrMalformed() throws Exception {
        User owner = addUser("owner@test.com", false);
        User notTemporary = addUser("user:" + owner.getId() + ":device:42", false);
        User malformed = addUser("user:abc:device:42", false);
        malformed.setTemporary(true);
        block(owner, "overdue");

        assertNull(service.check(notTemporary));
        assertNull(service.check(malformed));
    }

    @Test
    public void testUserUpdatedInvalidatesCascadeAndNotifiesSocket() throws Exception {
        User manager = addUser("manager@test.com", false);
        User managed = addUser("sub@test.com", false);
        manage(manager, managed);

        assertNull(service.check(managed)); // decisão "liberado" vai para o cache

        List<AccessBlockService.Decision> received = new ArrayList<>();
        AccessBlockService.Listener listener = new AccessBlockService.Listener() {
            @Override
            public long getUserId() {
                return managed.getId();
            }

            @Override
            public void onBlocked(AccessBlockService.Decision decision) {
                received.add(decision);
            }
        };
        service.addListener(listener);

        block(manager, "overdue");
        assertNull(service.check(managed)); // ainda o cache: ninguém avisou
        service.userUpdated(manager.getId());

        assertEquals(1, received.size());
        assertTrue(received.get(0).inherited());
        assertNotNull(service.check(managed));

        service.removeListener(listener);
        service.userUpdated(manager.getId());
        assertEquals(1, received.size());
    }

    @Test
    public void testCacheExpires() throws Exception {
        User manager = addUser("manager@test.com", false);
        User managed = addUser("sub@test.com", false);
        manage(manager, managed);

        assertNull(service.check(managed));
        block(manager, "overdue");
        assertNull(service.check(managed));
        time += AccessBlockService.CACHE_TIMEOUT + 1;
        assertNotNull(service.check(managed));
    }

    @Test
    public void testOwnUnblockIsImmediate() throws Exception {
        User user = addUser("client@test.com", false);
        block(user, "overdue");
        service.evaluate(user);
        user.set(AccessAttributes.KEY_BLOCKED, "false");
        assertNull(service.check(user));
    }

    @Test
    public void testImpersonator() throws Exception {
        User admin = addUser("admin@test.com", true);
        User client = addUser("client@test.com", false);

        var request = mock(HttpServletRequest.class);
        var session = mock(HttpSession.class);
        assertNull(AccessBlockService.getImpersonator(request, client.getId())); // sem sessão
        when(request.getSession(false)).thenReturn(session);
        when(session.getAttribute(SessionHelper.USER_ID_KEY)).thenReturn(client.getId());
        assertNull(AccessBlockService.getImpersonator(request, client.getId()));
        when(session.getAttribute(AccessBlockService.SESSION_IMPERSONATOR)).thenReturn(admin.getId());
        assertEquals(admin.getId(), AccessBlockService.getImpersonator(request, client.getId()));
        assertNull(AccessBlockService.getImpersonator(request, client.getId() + 1)); // sessão é de outro

        assertTrue(service.isAdministrator(admin.getId()));
        assertFalse(service.isAdministrator(client.getId()));
        assertFalse(service.isAdministrator(null));
    }

    @Test
    public void testCheckRequestUser() throws Exception {
        User user = addUser("client@test.com", false);
        block(user, "manual");
        assertNotNull(service.checkRequestUser(user.getId()));
        assertNull(service.checkRequestUser(ServiceAccountUser.ID));
    }

}
