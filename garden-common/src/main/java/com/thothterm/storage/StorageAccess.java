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

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import com.thothterm.linux.RootfsManager;
import com.thothterm.logging.LogCategory;
import com.thothterm.logging.ThothLog;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Android shared storage for the guest. With the user's permission ("All
 * files access" on Android 11 and later, the storage permission before) the
 * app's processes, PRoot and everything in the guest included, can open files
 * on the internal shared storage and on every volume Android has mounted, a
 * microSD card or a USB drive. Every window binds {@code /storage}; this class
 * keeps the {@code /mnt} links in step with what is mounted. It reacts to
 * Android's volume events and never polls.
 */
public final class StorageAccess {
    private static volatile StorageAccess sInstance;

    public interface Listener {
        /** Called on the main thread after every refresh. */
        void onStorageChanged(Report report);
    }

    /** The state after a refresh. */
    public static final class Report {
        public final boolean hasAccess;
        /** True when the Linux environment is installed and its /mnt can be updated. */
        public final boolean linuxReady;
        public final List<GuestStorage.Volume> volumes;
        /**
         * Volumes Android reports mounted but outside /storage, where only
         * system apps may open them (Samsung does this with NTFS drives).
         */
        public final List<GuestStorage.Volume> unreachable;
        /** Null when the links could not be updated (no rootfs, or an error). */
        public final StorageLinks.Result links;
        public final boolean failed;

        Report(boolean hasAccess, boolean linuxReady, List<GuestStorage.Volume> volumes,
               List<GuestStorage.Volume> unreachable, StorageLinks.Result links, boolean failed) {
            this.hasAccess = hasAccess;
            this.linuxReady = linuxReady;
            this.volumes = Collections.unmodifiableList(volumes);
            this.unreachable = Collections.unmodifiableList(unreachable);
            this.links = links;
            this.failed = failed;
        }
    }

    private final Context app;
    private final StorageManager storageManager;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile Report last;

    private StorageAccess(Context context) {
        app = context.getApplicationContext();
        storageManager = app.getSystemService(StorageManager.class);
        registerVolumeEvents();
    }

    public static void init(Context context) {
        if (sInstance == null) {
            synchronized (StorageAccess.class) {
                if (sInstance == null) sInstance = new StorageAccess(context);
            }
        }
    }

    public static StorageAccess get() {
        StorageAccess access = sInstance;
        if (access == null) throw new IllegalStateException("StorageAccess not initialized");
        return access;
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** The last report, or null before the first refresh finished. */
    public Report lastReport() {
        return last;
    }

    /** Re-reads the volumes and the permission and updates the links, off the main thread. */
    public void refresh() {
        worker.execute(() -> {
            Report report = refreshNow();
            last = report;
            main.post(() -> {
                for (Listener listener : listeners) listener.onStorageChanged(report);
            });
        });
    }

    public boolean hasAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** True when access is a runtime permission (Android 8 to 10) rather than a settings page. */
    public static boolean usesRuntimePermission() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R;
    }

    public static String[] runtimePermissions() {
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE};
    }

    /**
     * Android's page where the user allows or withdraws "All files access" for
     * this app, falling back to the list of all such apps and then to the app's
     * details page on devices that lack the first.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    public List<Intent> accessSettingsIntents() {
        Uri pkg = Uri.parse("package:" + app.getPackageName());
        List<Intent> intents = new ArrayList<>();
        intents.add(new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg));
        intents.add(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        intents.add(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg));
        return intents;
    }

    private Report refreshNow() {
        boolean access = hasAccess();
        List<GuestStorage.Volume> volumes = new ArrayList<>();
        List<GuestStorage.Volume> unreachable = new ArrayList<>();
        if (access) mountedVolumes(volumes, unreachable);
        RootfsManager rootfs = RootfsManager.get();
        if (!rootfs.isReady()) return new Report(access, false, volumes, unreachable, null, false);
        try {
            Path mnt = Paths.get(rootfs.prootRootfsPath(), "mnt");
            if (!Files.exists(mnt, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(mnt);
            StorageLinks.Result result = new StorageLinks(mnt).reconcile(volumes);
            ThothLog.i(LogCategory.STORAGE, "Storage links updated access=" + access
                    + " volumes=" + volumes.size() + " links=" + result.links.keySet()
                    + (result.blocked.isEmpty() ? "" : " skipped=" + result.blocked)
                    + (unreachable.isEmpty() ? "" : " unreachable=" + unreachable.size()));
            return new Report(access, true, volumes, unreachable, result, false);
        } catch (IOException | RuntimeException e) {
            ThothLog.e(LogCategory.STORAGE, "Storage links could not be updated", e);
            return new Report(access, true, volumes, unreachable, null, true);
        }
    }

    private void mountedVolumes(List<GuestStorage.Volume> result,
                                List<GuestStorage.Volume> unreachable) {
        if (storageManager == null) return;
        String mountInfo = readMountInfo();
        for (StorageVolume volume : storageManager.getStorageVolumes()) {
            String state = volume.getState();
            boolean readOnly = Environment.MEDIA_MOUNTED_READ_ONLY.equals(state);
            if (!readOnly && !Environment.MEDIA_MOUNTED.equals(state)) continue;
            File dir = directoryOf(volume);
            if (dir == null) continue;
            String description = volume.getDescription(app);
            GuestStorage.Kind kind;
            if (volume.isPrimary()) {
                kind = GuestStorage.Kind.INTERNAL;
            } else if (volume.isRemovable()) {
                kind = GuestStorage.kindFromMountInfo(mountInfo, volume.getUuid());
                if (kind == null) kind = GuestStorage.kindFromDescription(description);
                // Before Android 11 an app may only write to its own folder on a removable volume.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) readOnly = true;
            } else {
                kind = GuestStorage.Kind.EXTERNAL;
            }
            GuestStorage.Volume found = new GuestStorage.Volume(kind, dir.getPath(), readOnly, description);
            // Only what the /storage bind makes visible in the guest gets a link.
            (dir.getPath().startsWith(GuestStorage.HOST_ROOT) ? result : unreachable).add(found);
        }
    }

    private static File directoryOf(StorageVolume volume) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return volume.getDirectory();
        if (volume.isPrimary()) return Environment.getExternalStorageDirectory();
        String uuid = volume.getUuid();
        return uuid == null ? null : new File(GuestStorage.HOST_ROOT + uuid);
    }

    private static String readMountInfo() {
        try {
            return new String(Files.readAllBytes(Paths.get("/proc/self/mountinfo")),
                    StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private void registerVolumeEvents() {
        if (storageManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                storageManager.registerStorageVolumeCallback(worker,
                        new StorageManager.StorageVolumeCallback() {
                            @Override
                            public void onStateChanged(@NonNull StorageVolume volume) {
                                refresh();
                            }
                        });
            } else {
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_MEDIA_MOUNTED);
                filter.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
                filter.addAction(Intent.ACTION_MEDIA_EJECT);
                filter.addAction(Intent.ACTION_MEDIA_REMOVED);
                filter.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
                filter.addDataScheme("file");
                app.registerReceiver(new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        refresh();
                    }
                }, filter);
            }
        } catch (RuntimeException e) {
            ThothLog.w(LogCategory.STORAGE, "Storage volume events unavailable");
        }
    }
}
