package org.traccar.api.security;

import org.junit.jupiter.api.Test;
import org.traccar.model.User;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class AccessAttributesTest {

    @Test
    public void testProtectedKeys() {
        assertTrue(AccessAttributes.isProtected("rdm.access.blocked"));
        assertTrue(AccessAttributes.isProtected("rdm.access.actionUrl"));
        assertTrue(AccessAttributes.isProtected("tarkan.msg.acesso"));
        assertFalse(AccessAttributes.isProtected("rdm.avatar"));
        assertFalse(AccessAttributes.isProtected("rdm.accessible"));
        assertFalse(AccessAttributes.isProtected("speedUnit"));
        assertFalse(AccessAttributes.isProtected(null));
    }

    @Test
    public void testPreserveOnUpdate() {
        User before = new User();
        before.set("rdm.access.blocked", "true");
        before.set("rdm.access.reasons", "overdue");
        before.set("tarkan.msg.acesso", "false");
        before.set("speedUnit", "kmh");

        User after = new User();
        after.set("rdm.access.blocked", "false"); // tentativa de se desbloquear
        after.set("rdm.access.title", "inventado"); // chave nova
        after.set("speedUnit", "mph");
        // rdm.access.reasons e tarkan.msg.acesso omitidos (tentativa de remover)

        AccessAttributes.preserve(before, after);

        assertEquals("true", after.getString("rdm.access.blocked"));
        assertEquals("overdue", after.getString("rdm.access.reasons"));
        assertEquals("false", after.getString("tarkan.msg.acesso"));
        assertNull(after.getString("rdm.access.title"));
        assertEquals("mph", after.getString("speedUnit"));
    }

    @Test
    public void testStripOnCreate() {
        User user = new User();
        user.set("rdm.access.blocked", "false");
        user.set("tarkan.msg.acesso", "true");
        user.set("speedUnit", "kmh");

        AccessAttributes.preserve(null, user);

        assertNull(user.getString("rdm.access.blocked"));
        assertNull(user.getString("tarkan.msg.acesso"));
        assertEquals("kmh", user.getString("speedUnit"));
    }

    @Test
    public void testIsBlocked() {
        User user = new User();
        assertFalse(AccessAttributes.isBlocked(user));
        user.set("rdm.access.blocked", true);
        assertTrue(AccessAttributes.isBlocked(user));
        user.set("rdm.access.blocked", "TRUE");
        assertTrue(AccessAttributes.isBlocked(user));
        user.set("rdm.access.blocked", "false");
        assertFalse(AccessAttributes.isBlocked(user));
    }

}
