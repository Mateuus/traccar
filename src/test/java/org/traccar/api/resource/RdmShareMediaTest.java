package org.traccar.api.resource;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.traccar.api.security.ShareAttributes;
import org.traccar.config.Config;
import org.traccar.config.Keys;
import org.traccar.database.MediaManager;
import org.traccar.model.User;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Corte de histórico em {@code /api/media/{uniqueId}/{arquivo}} (MediaFilter → RdmShareHistoryFilter). */
public class RdmShareMediaTest {

    /** 2026-12-09 10:00:00 no fuso da JVM, o mesmo que o MediaManager usa para dar nome ao arquivo. */
    private static final Date CUT = Date.from(
            LocalDateTime.of(2026, 12, 9, 10, 0, 0).atZone(ZoneId.systemDefault()).toInstant());

    private static User share(Date historyFrom) {
        User user = new User();
        user.setId(10);
        user.set(ShareAttributes.KEY_OWNER, 2L);
        if (historyFrom != null) {
            user.set(ShareAttributes.KEY_HISTORY_FROM, ShareAttributes.formatDate(historyFrom));
        }
        return user;
    }

    @Test
    public void testWithoutCutEverythingPasses() {
        User owner = new User();
        owner.setId(2);
        owner.set(ShareAttributes.KEY_HISTORY_FROM, ShareAttributes.formatDate(CUT)); // só vale em derivado
        assertTrue(RdmShareHistoryFilter.isMediaVisible(owner, "/123/20200101000000.jpg"));
        assertTrue(RdmShareHistoryFilter.isMediaVisible(share(null), "/123/20200101000000.jpg"));
        assertTrue(RdmShareHistoryFilter.isMediaVisible(share(null), "/123/whatever.bin"));
    }

    @Test
    public void testCutByFileName() {
        User user = share(new Date(CUT.getTime() + 400)); // corte no meio do segundo
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/20261209095959.jpg"));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/20250101120000.h265"));
        assertTrue(RdmShareHistoryFilter.isMediaVisible(user, "/123/20261209100000.jpg")); // mesmo segundo
        assertTrue(RdmShareHistoryFilter.isMediaVisible(user, "/123/20261209100001.mp4"));
        assertTrue(RdmShareHistoryFilter.isMediaVisible(user, "/123/20270101000000.jpg"));
    }

    @Test
    public void testDeviceImageAlwaysPasses() {
        User user = share(CUT);
        assertTrue(RdmShareHistoryFilter.isMediaVisible(user, "/123/device.jpg"));
        assertTrue(RdmShareHistoryFilter.isMediaVisible(user, "/123/icon.png"));
    }

    @Test
    public void testUnknownNameDenied() {
        User user = share(CUT);
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/foto.jpg"));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/sub/20270101000000.jpg"));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/20271301000000.jpg")); // mês 13
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/2027010100000.jpg"));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123/"));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, "/123"));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(user, null));
        assertNull(RdmShareHistoryFilter.mediaTime("device.jpg"));
    }

    @Test
    public void testMatchesMediaManagerNaming(@TempDir Path directory) {
        // se o upstream mudar o nome que o MediaManager dá ao arquivo, este teste quebra
        var config = new Config();
        config.setString(Keys.MEDIA_PATH, directory.toString());
        var mediaManager = new MediaManager(config);
        long before = System.currentTimeMillis() / 1000 * 1000;
        String name = mediaManager.writeFile("123", Unpooled.wrappedBuffer(new byte[] {1, 2, 3}), "jpg");
        long after = System.currentTimeMillis();
        assertNotNull(name);
        assertTrue(directory.resolve("123").resolve(name).toFile().isFile());

        Date written = RdmShareHistoryFilter.mediaTime(name);
        assertNotNull(written, name);
        assertTrue(written.getTime() >= before && written.getTime() <= after, name);
        assertEquals(0, written.getTime() % 1000);

        assertTrue(RdmShareHistoryFilter.isMediaVisible(share(new Date(before - 60_000)), "/123/" + name));
        assertFalse(RdmShareHistoryFilter.isMediaVisible(share(new Date(after + 60_000)), "/123/" + name));
    }

}
