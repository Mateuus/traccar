package org.traccar.database;

import org.junit.jupiter.api.Test;
import org.traccar.api.security.AccessBlockService;
import org.traccar.config.Config;
import org.traccar.model.Device;
import org.traccar.model.Event;
import org.traccar.model.Notification;
import org.traccar.model.Position;
import org.traccar.model.User;
import org.traccar.notification.NotificatorManager;
import org.traccar.notificators.Notificator;
import org.traccar.session.cache.CacheManager;
import org.traccar.storage.MemoryStorage;

import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Cliente com acesso bloqueado não recebe notificação; os demais do mesmo veículo recebem. */
public class NotificationManagerAccessBlockTest {

    @Test
    public void testBlockedUserSkipped() throws Exception {
        var storage = new MemoryStorage();

        User blocked = new User();
        blocked.setId(10);
        blocked.set("rdm.access.blocked", "true");
        User allowed = new User();
        allowed.setId(11);

        Notification notification = new Notification();
        notification.setId(1);
        notification.setType(Event.TYPE_IGNITION_ON);
        notification.setNotificators("web");

        Device device = new Device();
        device.setId(5);
        device.setUniqueId("123");

        var cacheManager = mock(CacheManager.class);
        when(cacheManager.withDevice(anyLong(), any())).thenAnswer(
                invocation -> ((Callable<?>) invocation.getArgument(1)).call());
        when(cacheManager.getDeviceNotifications(5)).thenReturn(Set.of(notification));
        when(cacheManager.getObject(Device.class, 5)).thenReturn(device);
        when(cacheManager.getNotificationUsers(1, 5)).thenReturn(new LinkedHashSet<>(List.of(blocked, allowed)));

        var notificator = mock(Notificator.class);
        when(notificator.sendAsync(any(Notification.class), any(), any(), any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        var notificatorManager = mock(NotificatorManager.class);
        when(notificatorManager.getNotificator("web")).thenReturn(notificator);

        var manager = new NotificationManager(new Config(), storage, cacheManager, null, notificatorManager, null);
        var field = NotificationManager.class.getDeclaredField("accessBlockService");
        field.setAccessible(true);
        field.set(manager, new AccessBlockService(storage, () -> null));

        Event event = new Event(Event.TYPE_IGNITION_ON, 5);
        event.setEventTime(new Date());
        manager.updateEvents(Map.of(event, new Position()));

        verify(notificator).sendAsync(eq(notification), eq(allowed), any(), any());
        verify(notificator, never()).sendAsync(eq(notification), eq(blocked), any(), any());
    }

}
