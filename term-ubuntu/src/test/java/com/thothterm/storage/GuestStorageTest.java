package com.thothterm.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class GuestStorageTest {
    private static final GuestStorage.Volume INTERNAL = volume(GuestStorage.Kind.INTERNAL, "/storage/emulated/0");
    private static final GuestStorage.Volume SD = volume(GuestStorage.Kind.SDCARD, "/storage/00FE-1A21");
    private static final GuestStorage.Volume USB_A = volume(GuestStorage.Kind.USB, "/storage/AAAA-0001");
    private static final GuestStorage.Volume USB_B = volume(GuestStorage.Kind.USB, "/storage/0000-0002");

    private static GuestStorage.Volume volume(GuestStorage.Kind kind, String path) {
        return new GuestStorage.Volume(kind, path, false, "");
    }

    private static Map<String, String> assign(Map<String, String> current, List<GuestStorage.Volume> mounted,
                                              String... blocked) {
        return GuestStorage.assignNames(current, mounted, new HashSet<>(Arrays.asList(blocked)));
    }

    @Test
    public void namesEachKindFromOne() {
        Map<String, String> names = assign(Collections.emptyMap(), Arrays.asList(INTERNAL, SD, USB_A));
        assertEquals("/storage/emulated/0", names.get("internal"));
        assertEquals("/storage/00FE-1A21", names.get("sdcard"));
        assertEquals("/storage/AAAA-0001", names.get("usb"));
        assertEquals(3, names.size());
    }

    @Test
    public void newVolumesAreNumberedInPathOrder() {
        Map<String, String> names = assign(Collections.emptyMap(), Arrays.asList(USB_A, USB_B));
        assertEquals("/storage/0000-0002", names.get("usb"));
        assertEquals("/storage/AAAA-0001", names.get("usb2"));
    }

    @Test
    public void aSecondDriveNeverRenamesTheFirst() {
        Map<String, String> current = new LinkedHashMap<>();
        current.put("usb", USB_A.path);
        Map<String, String> names = assign(current, Arrays.asList(USB_A, USB_B));
        assertEquals(USB_A.path, names.get("usb"));
        assertEquals(USB_B.path, names.get("usb2"));
    }

    @Test
    public void aRemovedDriveFreesItsName() {
        Map<String, String> current = new LinkedHashMap<>();
        current.put("usb", USB_A.path);
        current.put("usb2", USB_B.path);
        Map<String, String> names = assign(current, Collections.singletonList(USB_B));
        assertEquals(Collections.singletonMap("usb2", USB_B.path), names);
        // The next drive takes the lowest free name.
        names = assign(names, Arrays.asList(USB_B, USB_A));
        assertEquals(USB_A.path, names.get("usb"));
        assertEquals(USB_B.path, names.get("usb2"));
    }

    @Test
    public void blockedNamesAreSkipped() {
        Map<String, String> names = assign(Collections.emptyMap(), Arrays.asList(INTERNAL, USB_A), "usb", "internal");
        assertEquals(Collections.singletonMap("usb2", USB_A.path), names);
    }

    @Test
    public void aLinkOfTheWrongKindIsNotKept() {
        Map<String, String> current = Collections.singletonMap("usb", SD.path);
        Map<String, String> names = assign(current, Collections.singletonList(SD));
        assertEquals(Collections.singletonMap("sdcard", SD.path), names);
    }

    @Test
    public void nothingMountedMeansNoLinks() {
        Map<String, String> current = Collections.singletonMap("usb", USB_A.path);
        assertTrue(assign(current, Collections.<GuestStorage.Volume>emptyList()).isEmpty());
    }

    @Test
    public void managedNamesAndTargets() {
        for (String name : new String[]{"internal", "sdcard", "sdcard2", "usb", "usb9", "usb10", "usb99", "external3"}) {
            assertTrue(name, GuestStorage.isManagedName(name));
        }
        for (String name : new String[]{"usb1", "usb0", "usb100", "internal2x", "USB", "cdrom", "usb02", ".usb", "usb/"}) {
            assertFalse(name, GuestStorage.isManagedName(name));
        }
        assertTrue(GuestStorage.isManagedTarget("/storage/emulated/0"));
        assertFalse(GuestStorage.isManagedTarget("/home/thoth"));
        assertFalse(GuestStorage.isManagedTarget("storage/x"));
        assertFalse(GuestStorage.isManagedTarget("/storage/../data"));
        assertFalse(GuestStorage.isManagedTarget("/storage/x/.."));
        assertFalse(GuestStorage.isManagedTarget(null));
    }

    private static final String MOUNTINFO =
            "137 44 0:23 /user/0 /storage rw,nosuid shared:7 - tmpfs tmpfs rw\n"
            + "12070 50 179:1 / /mnt/media_rw/00FE-1A21 rw,nosuid shared:59 - exfat /dev/block/vold/public:179,1 rw\n"
            + "12190 137 0:219 / /storage/00FE-1A21 rw,nosuid shared:60 - fuse /dev/fuse rw\n"
            + "13001 50 8:1 / /mnt/media_rw/AAAA-0001 rw,nosuid shared:61 - vfat /dev/block/vold/public:8,1 rw\n";

    @Test
    public void mountInfoTellsSdFromUsb() {
        assertEquals(GuestStorage.Kind.SDCARD, GuestStorage.kindFromMountInfo(MOUNTINFO, "00FE-1A21"));
        assertEquals(GuestStorage.Kind.USB, GuestStorage.kindFromMountInfo(MOUNTINFO, "AAAA-0001"));
        assertNull(GuestStorage.kindFromMountInfo(MOUNTINFO, "FFFF-0000"));
        assertNull(GuestStorage.kindFromMountInfo(null, "00FE-1A21"));
        assertNull(GuestStorage.kindFromMountInfo(MOUNTINFO, null));
        // A prefix of another volume's mount point must not match.
        assertNull(GuestStorage.kindFromMountInfo(MOUNTINFO, "00FE"));
    }

    @Test
    public void descriptionFallback() {
        assertEquals(GuestStorage.Kind.USB, GuestStorage.kindFromDescription("SanDisk USB drive"));
        assertEquals(GuestStorage.Kind.SDCARD, GuestStorage.kindFromDescription("SD card"));
        assertEquals(GuestStorage.Kind.EXTERNAL, GuestStorage.kindFromDescription("Speicher"));
        assertEquals(GuestStorage.Kind.EXTERNAL, GuestStorage.kindFromDescription(null));
    }
}
