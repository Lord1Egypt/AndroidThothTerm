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

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.StatFs;
import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.widget.Toolbar;

import com.thothterm.AppCompatActivity;
import com.thothterm.R;
import com.thothterm.widget.ScreenMessage;

/**
 * The Storage screen, opened from the drawer: whether the Linux environment
 * may use shared storage, the button to allow or withdraw it, and every
 * mounted volume with its path in the terminal.
 */
public class StorageActivity extends AppCompatActivity implements StorageAccess.Listener {
    private StorageAccess storage;
    private final ActivityResultLauncher<String[]> requestPermissions =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    result -> {
                        if (!storage.hasAccess()) {
                            ScreenMessage.show(getApplicationContext(), R.string.storage_denied_toast);
                        }
                        storage.refresh();
                    });

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_storage);
        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) actionBar.setDisplayHomeAsUpEnabled(true);

        storage = StorageAccess.get();
        findViewById(R.id.storage_access).setOnClickListener(v -> changeAccess());
        findViewById(R.id.storage_refresh).setOnClickListener(v -> storage.refresh());
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        storage.addListener(this);
        StorageAccess.Report last = storage.lastReport();
        if (last != null) render(last);
        // Back from Android's settings page: the answer is only known now.
        storage.refresh();
    }

    @Override
    protected void onPause() {
        storage.removeListener(this);
        super.onPause();
    }

    @Override
    public void onStorageChanged(StorageAccess.Report report) {
        render(report);
    }

    private void changeAccess() {
        if (StorageAccess.usesRuntimePermission()) {
            requestPermissions.launch(StorageAccess.runtimePermissions());
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (Intent intent : storage.accessSettingsIntents()) {
                try {
                    startActivity(intent);
                    return;
                } catch (ActivityNotFoundException ignored) {
                    // Try the next, more general page.
                }
            }
        }
        ScreenMessage.show(getApplicationContext(), R.string.storage_settings_missing);
    }

    private void render(StorageAccess.Report report) {
        TextView status = findViewById(R.id.storage_status);
        status.setText(getString(R.string.storage_access_label) + ": "
                + getString(report.hasAccess ? R.string.storage_access_allowed
                : R.string.storage_access_denied));

        boolean runtime = StorageAccess.usesRuntimePermission();
        ((TextView) findViewById(R.id.storage_explain)).setText(runtime
                ? R.string.storage_explain_allow_legacy : R.string.storage_explain_allow);
        Button access = findViewById(R.id.storage_access);
        // A runtime permission cannot be withdrawn by the app; Android's settings can.
        access.setVisibility(report.hasAccess && runtime ? View.GONE : View.VISIBLE);
        access.setText(report.hasAccess ? R.string.storage_manage : R.string.storage_allow);

        StringBuilder problems = new StringBuilder();
        if (!report.linuxReady) {
            problems.append(getString(R.string.storage_linux_not_ready));
        } else if (report.failed) {
            problems.append(getString(R.string.storage_update_failed));
        }
        TextView problem = findViewById(R.id.storage_problem);
        problem.setText(problems);
        problem.setVisibility(problems.length() == 0 ? View.GONE : View.VISIBLE);

        LinearLayout list = findViewById(R.id.storage_volumes);
        list.removeAllViews();
        if (!report.hasAccess) {
            list.addView(line(getString(R.string.storage_no_access_volumes), false));
            return;
        }
        if (report.volumes.isEmpty() && report.unreachable.isEmpty()) {
            list.addView(line(getString(R.string.storage_no_volumes), false));
            return;
        }
        for (GuestStorage.Volume volume : report.volumes) {
            String guest = report.links == null ? null : report.links.guestPath(volume);
            list.addView(line(title(volume) + (guest == null ? "" : "   " + guest), true));
            list.addView(line(details(volume), false));
            if (report.links != null && guest == null) {
                list.addView(line(getString(R.string.storage_name_taken, title(volume),
                        volume.kind.family), false));
            }
        }
        for (GuestStorage.Volume volume : report.unreachable) {
            list.addView(line(title(volume), true));
            list.addView(line(getString(R.string.storage_unreachable), false));
        }
    }

    private String title(GuestStorage.Volume volume) {
        int kind;
        switch (volume.kind) {
            case INTERNAL: kind = R.string.storage_kind_internal; break;
            case SDCARD: kind = R.string.storage_kind_sdcard; break;
            case USB: kind = R.string.storage_kind_usb; break;
            default: kind = R.string.storage_kind_external;
        }
        String name = getString(kind);
        if (!volume.description.isEmpty() && volume.kind != GuestStorage.Kind.INTERNAL
                && !volume.description.equalsIgnoreCase(name)) {
            name += " (" + volume.description + ")";
        }
        return name;
    }

    private String details(GuestStorage.Volume volume) {
        String mode = getString(volume.readOnly ? R.string.storage_read_only : R.string.storage_read_write);
        String text = volume.path + ", " + mode;
        try {
            StatFs stat = new StatFs(volume.path);
            text += ", " + getString(R.string.storage_space,
                    Formatter.formatFileSize(this, stat.getAvailableBytes()),
                    Formatter.formatFileSize(this, stat.getTotalBytes()));
        } catch (IllegalArgumentException e) {
            // Removed between the refresh and now; the next refresh drops it.
        }
        return text;
    }

    private TextView line(String text, boolean heading) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextAppearance(heading ? android.R.style.TextAppearance_Medium
                : android.R.style.TextAppearance_Small);
        view.setTextIsSelectable(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = heading ? dp(12) : 0;
        view.setLayoutParams(params);
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
