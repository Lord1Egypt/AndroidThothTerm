/*
 * Copyright (C) 2026 ThothTerm.  All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.thothterm.storage;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The storage links in the guest's {@code /mnt}, as seen from the host. Only
 * symbolic links with a managed name ({@link GuestStorage#isManagedName}) that
 * point below {@code /storage/} are ever changed or removed; a file, a
 * directory or another link of the same name belongs to the user and is left
 * alone, and its name is skipped. The one exception is an empty directory,
 * typically left by a {@code mkdir -p /mnt/usb/...} typed before the drive was
 * attached: it holds nothing, so it is removed when a volume needs the name.
 */
public final class StorageLinks {
    private final Path mntDir;

    public StorageLinks(Path mntDir) {
        this.mntDir = mntDir;
    }

    /** What the links are after {@link #reconcile}. */
    public static final class Result {
        /** Name to target, sorted by name. */
        public final Map<String, String> links;
        /** Managed names in use by something that is not our link. */
        public final Set<String> blocked;
        /** Volumes that got no link (their only name is blocked). */
        public final List<GuestStorage.Volume> unlinked;

        Result(Map<String, String> links, Set<String> blocked, List<GuestStorage.Volume> unlinked) {
            this.links = Collections.unmodifiableMap(links);
            this.blocked = Collections.unmodifiableSet(blocked);
            this.unlinked = Collections.unmodifiableList(unlinked);
        }

        /** The guest path of a volume, e.g. /mnt/usb, or null when it has none. */
        public String guestPath(GuestStorage.Volume volume) {
            for (Map.Entry<String, String> link : links.entrySet()) {
                if (link.getValue().equals(volume.path)) return "/mnt/" + link.getKey();
            }
            return null;
        }
    }

    /**
     * Makes the links match the mounted volumes: links of volumes that are
     * gone are removed, new volumes get a link. With an empty list every link
     * this app made is removed.
     *
     * @throws IOException when {@code /mnt} is missing or is not a real
     *                     directory (a guest symlink there would point the
     *                     writes at a host path)
     */
    public synchronized Result reconcile(List<GuestStorage.Volume> mounted) throws IOException {
        if (!Files.isDirectory(mntDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(mntDir + " is not a directory");
        }
        Map<String, String> current = new LinkedHashMap<>();
        Set<String> blocked = new HashSet<>();
        Set<String> emptyDirs = new HashSet<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(mntDir)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (!GuestStorage.isManagedName(name)) continue;
                String target = managedTarget(entry);
                if (target != null) current.put(name, target);
                else if (isEmptyDirectory(entry)) emptyDirs.add(name);
                else blocked.add(name);
            }
        }

        Map<String, String> wanted = GuestStorage.assignNames(current, mounted, blocked);
        for (Map.Entry<String, String> link : current.entrySet()) {
            if (!link.getValue().equals(wanted.get(link.getKey()))) {
                Files.deleteIfExists(mntDir.resolve(link.getKey()));
            }
        }
        for (Map.Entry<String, String> link : wanted.entrySet()) {
            if (link.getValue().equals(current.get(link.getKey()))) continue;
            Path path = mntDir.resolve(link.getKey());
            try {
                // Removes only a directory that is still empty, never its contents.
                if (emptyDirs.contains(link.getKey())) Files.delete(path);
                // Fails if anything appeared under that name meanwhile; never replaces it.
                Files.createSymbolicLink(path, mntDir.getFileSystem().getPath(link.getValue()));
            } catch (FileAlreadyExistsException | DirectoryNotEmptyException e) {
                blocked.add(link.getKey());
            }
        }

        Map<String, String> links = new TreeMap<>();
        for (Map.Entry<String, String> link : wanted.entrySet()) {
            if (!blocked.contains(link.getKey())) links.put(link.getKey(), link.getValue());
        }
        List<GuestStorage.Volume> unlinked = new ArrayList<>();
        for (GuestStorage.Volume volume : mounted) {
            if (!links.containsValue(volume.path)) unlinked.add(volume);
        }
        return new Result(links, blocked, unlinked);
    }

    private static boolean isEmptyDirectory(Path entry) throws IOException {
        if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) return false;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(entry)) {
            return !children.iterator().hasNext();
        }
    }

    /** The link's target when the entry is one of our links, otherwise null. */
    private static String managedTarget(Path entry) throws IOException {
        if (!Files.isSymbolicLink(entry)) return null;
        String target = Files.readSymbolicLink(entry).toString();
        return GuestStorage.isManagedTarget(target) ? target : null;
    }
}
