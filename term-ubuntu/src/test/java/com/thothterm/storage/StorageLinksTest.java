package com.thothterm.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class StorageLinksTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final GuestStorage.Volume INTERNAL =
            new GuestStorage.Volume(GuestStorage.Kind.INTERNAL, "/storage/emulated/0", false, "");
    private static final GuestStorage.Volume USB =
            new GuestStorage.Volume(GuestStorage.Kind.USB, "/storage/AAAA-0001", false, "USB drive");
    private static final GuestStorage.Volume SD =
            new GuestStorage.Volume(GuestStorage.Kind.SDCARD, "/storage/00FE-1A21", true, "SD card");

    private Path mnt() throws IOException {
        return tmp.newFolder("rootfs", "mnt").toPath();
    }

    private static String target(Path link) throws IOException {
        return Files.readSymbolicLink(link).toString();
    }

    @Test
    public void createsAndRemovesLinks() throws IOException {
        Path mnt = mnt();
        StorageLinks links = new StorageLinks(mnt);
        StorageLinks.Result result = links.reconcile(Arrays.asList(INTERNAL, USB, SD));
        assertEquals("/storage/emulated/0", target(mnt.resolve("internal")));
        assertEquals("/storage/AAAA-0001", target(mnt.resolve("usb")));
        assertEquals("/storage/00FE-1A21", target(mnt.resolve("sdcard")));
        assertEquals("/mnt/usb", result.guestPath(USB));
        assertTrue(result.unlinked.isEmpty());

        result = links.reconcile(Arrays.asList(INTERNAL, SD));
        assertFalse(Files.exists(mnt.resolve("usb"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertEquals(2, result.links.size());

        links.reconcile(Collections.<GuestStorage.Volume>emptyList());
        try (java.util.stream.Stream<Path> entries = Files.list(mnt)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    public void neverTouchesTheUsersFiles() throws IOException {
        Path mnt = mnt();
        Path userDir = Files.createDirectory(mnt.resolve("usb"));
        Files.write(userDir.resolve("keep.txt"), "mine".getBytes(StandardCharsets.UTF_8));
        Path userLink = Files.createSymbolicLink(mnt.resolve("internal"), Paths.get("/home/thoth"));
        Path userFile = Files.write(mnt.resolve("sdcard"), "x".getBytes(StandardCharsets.UTF_8));
        Path other = Files.createSymbolicLink(mnt.resolve("cdrom"), Paths.get("/storage/emulated/0"));

        StorageLinks.Result result = new StorageLinks(mnt).reconcile(Arrays.asList(INTERNAL, USB, SD));
        assertEquals("mine", new String(Files.readAllBytes(userDir.resolve("keep.txt")), StandardCharsets.UTF_8));
        assertEquals("/home/thoth", target(userLink));
        assertTrue(Files.isRegularFile(userFile, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertEquals("/storage/emulated/0", target(other));
        assertEquals("/storage/AAAA-0001", target(mnt.resolve("usb2")));
        assertEquals("/storage/00FE-1A21", target(mnt.resolve("sdcard2")));
        // "internal" has no second name.
        assertEquals(Collections.singletonList(INTERNAL), result.unlinked);
        assertTrue(result.blocked.containsAll(Arrays.asList("usb", "internal", "sdcard")));

        new StorageLinks(mnt).reconcile(Collections.<GuestStorage.Volume>emptyList());
        assertTrue(Files.isDirectory(userDir));
        assertEquals("/home/thoth", target(userLink));
        assertTrue(Files.exists(userFile));
        assertEquals("/storage/emulated/0", target(other));
    }

    @Test
    public void reclaimsAnEmptyDirectoryButNotAFullOne() throws IOException {
        Path mnt = mnt();
        // "mkdir -p /mnt/usb" typed before the drive was attached.
        Files.createDirectory(mnt.resolve("usb"));
        Path full = Files.createDirectories(mnt.resolve("sdcard").resolve("backups"));
        StorageLinks.Result result = new StorageLinks(mnt).reconcile(Arrays.asList(USB, SD));
        assertEquals("/storage/AAAA-0001", target(mnt.resolve("usb")));
        assertEquals("/mnt/sdcard2", result.guestPath(SD));
        assertTrue(Files.isDirectory(full));
        // An empty directory nobody needs stays where it is.
        Path spare = Files.createDirectory(mnt.resolve("usb2"));
        new StorageLinks(mnt).reconcile(Collections.singletonList(USB));
        assertTrue(Files.isDirectory(spare, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    public void replacesItsOwnStaleLink() throws IOException {
        Path mnt = mnt();
        // Left behind by a crash: points at a volume that is gone.
        Files.createSymbolicLink(mnt.resolve("usb"), Paths.get("/storage/DEAD-BEEF"));
        new StorageLinks(mnt).reconcile(Collections.singletonList(USB));
        assertEquals("/storage/AAAA-0001", target(mnt.resolve("usb")));
    }

    @Test
    public void refusesAMntThatIsASymlink() throws IOException {
        Path rootfs = tmp.newFolder("rootfs2").toPath();
        Path elsewhere = tmp.newFolder("host").toPath();
        Path mnt = Files.createSymbolicLink(rootfs.resolve("mnt"), elsewhere);
        try {
            new StorageLinks(mnt).reconcile(Collections.singletonList(USB));
            fail("must refuse");
        } catch (IOException expected) {
            // Writing through it would put links on a host path.
        }
        try (java.util.stream.Stream<Path> entries = Files.list(elsewhere)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    public void unicodeAndSpacesInDescriptionsDoNotMatter() throws IOException {
        Path mnt = mnt();
        List<GuestStorage.Volume> volumes = Collections.singletonList(
                new GuestStorage.Volume(GuestStorage.Kind.USB, "/storage/1234-ABCD", false, "Clé USB «données» ü"));
        StorageLinks.Result result = new StorageLinks(mnt).reconcile(volumes);
        assertEquals("/mnt/usb", result.guestPath(volumes.get(0)));
    }
}
