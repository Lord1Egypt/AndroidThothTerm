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

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names the Android storage volumes inside the guest. Every window binds the
 * host's {@code /storage} at the same path, and the guest's {@code /mnt} holds
 * one symbolic link per mounted volume: {@code internal}, {@code sdcard},
 * {@code usb}, and {@code sdcard2}, {@code usb2}... when there are more. Free of
 * Android APIs so the naming is unit-testable.
 */
public final class GuestStorage {
    /** Only targets below here are links this app made; anything else is the user's. */
    public static final String HOST_ROOT = "/storage/";

    public enum Kind {
        INTERNAL("internal"), SDCARD("sdcard"), USB("usb"), EXTERNAL("external");

        public final String family;

        Kind(String family) {
            this.family = family;
        }
    }

    /** internal, sdcard, sdcard2 ... sdcard99, and the same for usb and external. */
    static final Pattern MANAGED_NAME =
            Pattern.compile("(internal|sdcard|usb|external)([2-9]|[1-9][0-9])?");

    private GuestStorage() {
    }

    public static final class Volume {
        public final Kind kind;
        /** The volume's directory, the same path on the host and in the guest. */
        public final String path;
        public final boolean readOnly;
        /** Android's own description, e.g. "SanDisk SD card"; may be empty. */
        public final String description;

        public Volume(Kind kind, String path, boolean readOnly, String description) {
            this.kind = kind;
            this.path = path;
            this.readOnly = readOnly;
            this.description = description == null ? "" : description;
        }
    }

    static boolean isManagedName(String name) {
        return MANAGED_NAME.matcher(name).matches();
    }

    static boolean isManagedTarget(String target) {
        return target != null && target.startsWith(HOST_ROOT) && !target.contains("/../")
                && !target.endsWith("/..");
    }

    /**
     * The kind of a removable volume from {@code /proc/self/mountinfo}: vold
     * mounts the block device at {@code /mnt/media_rw/<uuid>}, and device
     * major 179 is the MMC driver, so a microSD card; any other block device
     * Android mounts as a removable volume is USB mass storage.
     *
     * @return the kind, or null when the volume's mount is not listed
     */
    public static Kind kindFromMountInfo(String mountInfo, String uuid) {
        if (mountInfo == null || uuid == null) return null;
        String mountPoint = "/mnt/media_rw/" + uuid;
        for (String line : mountInfo.split("\n")) {
            String[] fields = line.split(" ");
            if (fields.length < 5 || !fields[4].equals(mountPoint)) continue;
            int colon = fields[2].indexOf(':');
            if (colon <= 0) return null;
            return "179".equals(fields[2].substring(0, colon)) ? Kind.SDCARD : Kind.USB;
        }
        return null;
    }

    /** Fallback when mountinfo does not list the volume: Android's own description. */
    public static Kind kindFromDescription(String description) {
        String text = description == null ? "" : description.toLowerCase(java.util.Locale.ROOT);
        if (text.contains("usb")) return Kind.USB;
        if (text.contains("sd")) return Kind.SDCARD;
        return Kind.EXTERNAL;
    }

    private static String familyOf(String name) {
        Matcher m = MANAGED_NAME.matcher(name);
        return m.matches() ? m.group(1) : null;
    }

    /**
     * Gives each mounted volume a name. A volume keeps the name its link
     * already has, so plugging in a second drive never renames the first one
     * under a running copy; a new volume takes the lowest free name of its
     * kind. The internal volume is only ever called {@code internal}.
     *
     * @param current the links that exist now, name to target
     * @param mounted the volumes Android reports as mounted
     * @param blocked names taken by something that is not our link
     * @return the links that should exist, name to target
     */
    public static Map<String, String> assignNames(Map<String, String> current,
                                                  List<Volume> mounted, Set<String> blocked) {
        Map<String, String> result = new LinkedHashMap<>();
        List<Volume> unnamed = new ArrayList<>();
        for (Volume volume : mounted) {
            String kept = null;
            for (Map.Entry<String, String> link : current.entrySet()) {
                if (link.getValue().equals(volume.path)
                        && volume.kind.family.equals(familyOf(link.getKey()))
                        && !result.containsKey(link.getKey())) {
                    kept = link.getKey();
                    break;
                }
            }
            if (kept != null) {
                result.put(kept, volume.path);
            } else {
                unnamed.add(volume);
            }
        }
        // Stable order for new volumes, whatever order Android lists them in.
        Collections.sort(unnamed, new Comparator<Volume>() {
            @Override
            public int compare(Volume a, Volume b) {
                return a.path.compareTo(b.path);
            }
        });
        for (Volume volume : unnamed) {
            String name = freeName(volume.kind, result, blocked);
            if (name != null) result.put(name, volume.path);
        }
        return result;
    }

    private static String freeName(Kind kind, Map<String, String> taken, Set<String> blocked) {
        int last = kind == Kind.INTERNAL ? 1 : 99;
        for (int i = 1; i <= last; i++) {
            String name = i == 1 ? kind.family : kind.family + i;
            if (!taken.containsKey(name) && !blocked.contains(name)) return name;
        }
        return null;
    }
}
