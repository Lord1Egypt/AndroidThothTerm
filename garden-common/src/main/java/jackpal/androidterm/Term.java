/*
 * Copyright (C) 2007 The Android Open Source Project
 * Copyright (C) 2017-2025 Roumen Petrov.  All rights reserved.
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

package jackpal.androidterm;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.GestureDetector.SimpleOnGestureListener;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.preference.PreferenceManager;

import com.thothterm.AppCompatActivity;
import com.thothterm.Application;
import com.thothterm.R;
import com.thothterm.Settings;
import com.thothterm.TermActionBar;
import com.thothterm.TerminalZoom;
import com.thothterm.TermPreferencesActivity;
import com.thothterm.WindowListActivity;
import com.thothterm.audio.AudioBridge;
import com.thothterm.compat.SoftInputCompat;
import com.thothterm.lan.LanController;
import com.thothterm.lan.LanModeActivity;
import com.thothterm.linux.OptionalSetup;
import com.thothterm.linux.RootfsManager;
import com.thothterm.logging.LogCategory;
import com.thothterm.logging.ThothLog;
import com.thothterm.services.ServiceManager;
import com.thothterm.upload.LocalUpload;
import com.thothterm.upload.SessionDirectory;
import com.thothterm.upload.UploadUi;
import com.thothterm.utils.CpuWakeLock;
import com.thothterm.utils.ScreenAwake;
import com.thothterm.utils.SimpleClipboardManager;
import com.thothterm.utils.WifiLock;
import com.thothterm.utils.WrapOpenURL;
import com.thothterm.widget.ScreenMessage;
import com.thothterm.widget.ExtraKeysView;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import jackpal.androidterm.emulatorview.EmulatorView;
import jackpal.androidterm.emulatorview.TermSession;
import jackpal.androidterm.emulatorview.UpdateCallback;
import jackpal.androidterm.emulatorview.compat.KeycodeConstants;
import jackpal.androidterm.util.SessionList;
import jackpal.androidterm.util.TermSettings;


/**
 * A terminal emulator activity.
 */
public class Term extends AppCompatActivity
        implements UpdateCallback, SharedPreferences.OnSharedPreferenceChangeListener {

    protected static final String WINDOW_ACTION_NEW = "internal.NEW_WINDOW";
    protected static final String WINDOW_ACTION_SWITCH = "internal.SWITCH_WINDOW";

    private final ServiceManager service_manager = new ServiceManager();

    private final ActivityResultLauncher<Intent> request_choose_window =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> onRequestChooseWindow(result.getResultCode(), result.getData())
            );

    private final ActivityResultLauncher<String[]> request_upload_files =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(),
                    uris -> onUploadPicked(false, uris));

    private final ActivityResultLauncher<Uri> request_upload_folder =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(),
                    tree -> onUploadPicked(true, tree == null ? null : Collections.singletonList(tree)));

    private static final String STATE_UPLOAD_SESSION = "com.thothterm.upload_session";
    /** The shell of the window that was in front when an upload was chosen; -1 if none. */
    private int mUploadSessionPid = -1;
    private ScreenAwake mScreenAwake;
    private UploadUi mUploadUi;

    /**
     * The ViewFlipper which holds the collection of EmulatorView widgets.
     */
    private TermViewFlipper mViewFlipper;
    private SessionList mTermSessions;
    private TermSettings mSettings;
    private boolean mAlreadyStarted = false;
    private boolean mStopServiceOnFinish = false;
    private int onResumeSelectWindow = -1;
    private TermService mTermService;
    private TermActionBar mActionBar;
    private ExtraKeysView mExtraKeys;
    private TermSession mExtraKeysSession;
    private int mLastDisplayedSession = -1;
    private int mActionBarMode;
    private boolean mHaveFullHwKeyboard = false;
    /**
     * Should we use keyboard shortcuts?
     */
    private boolean mUseKeyboardShortcuts;
    /**
     * Intercepts keys before the view/terminal gets it.
     */
    private final View.OnKeyListener mKeyListener = new View.OnKeyListener() {
        public boolean onKey(View v, int keyCode, KeyEvent event) {
            return backkeyInterceptor(keyCode, event) || keyboardShortcuts(keyCode, event);
        }

        /**
         * Keyboard shortcuts (tab management, paste)
         */
        private boolean keyboardShortcuts(int keyCode, KeyEvent event) {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (!mUseKeyboardShortcuts) {
                return false;
            }
            boolean isCtrlPressed = (event.getMetaState() & KeycodeConstants.META_CTRL_ON) != 0;
            boolean isShiftPressed = (event.getMetaState() & KeycodeConstants.META_SHIFT_ON) != 0;

            if (keyCode == KeycodeConstants.KEYCODE_TAB && isCtrlPressed) {
                if (isShiftPressed) {
                    mViewFlipper.showPrevious();
                } else {
                    mViewFlipper.showNext();
                }

                return true;
            } else if (keyCode == KeycodeConstants.KEYCODE_N && isCtrlPressed && isShiftPressed) {
                doCreateNewWindow();

                return true;
            } else if (keyCode == KeycodeConstants.KEYCODE_V && isCtrlPressed && isShiftPressed) {
                doPaste();

                return true;
            } else {
                return false;
            }
        }

        /**
         * Make sure the back button always leaves the application.
         */
        private boolean backkeyInterceptor(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_BACK && mActionBarMode == TermSettings.ACTION_BAR_MODE_HIDES && mActionBar.isShowing()) {
                /* We need to intercept the key event before the view sees it,
                   otherwise the view will handle it before we get it */
                handleBackAction();
                return true;
            } else {
                return false;
            }
        }
    };

    private void onServiceConnection(TermService service) {
        if (service != null) {
            ThothLog.d(LogCategory.SESSION, "Activity connected to terminal service");
            mTermService = service;
            populateSessions();
        } else {
            ThothLog.d(LogCategory.SESSION, "Activity disconnected from terminal service");
            mTermService = null;
        }
    }

    private Handler mHandler;

    protected static TermSession createTermSession(Context context) throws IOException {
        TermSettings settings = new TermSettings(context);

        GenericTermSession session = new com.thothterm.linux.GardenTermSession(settings);
        // XXX We should really be able to fetch this from within TermSession
        session.setProcessExitMessage(context.getString(R.string.process_exit_message));

        return session;
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        Application.settings.parsePreference(this, sharedPreferences, key);

        if (ScreenAwake.PREF_WHILE_CHARGING.equals(key) && mScreenAwake != null) {
            mScreenAwake.onPreferencesChanged();
        }
        if (CpuWakeLock.PREF_KEY.equals(key) || AudioBridge.PREF_KEY.equals(key)) {
            // Changed from the notification or from Settings: the menu follows.
            invalidateOptionsMenu();
        }

        mSettings.readPrefs(this, sharedPreferences);
        if (mExtraKeys != null) {
            mExtraKeys.applyPreferences(sharedPreferences);
        }
    }

    @Override
    public void onCreate(Bundle icicle) {
        super.onCreate(icicle);
        getOnBackPressedDispatcher().addCallback(this, mBackCallback);

        ThothLog.d(LogCategory.UI, "Term activity created");
        mHandler = new Handler(getMainLooper());

        if (icicle == null)
            onNewIntent(getIntent());

        mSettings = new TermSettings(this);

        mActionBarMode = mSettings.actionBarMode();

        PreferenceManager.getDefaultSharedPreferences(this)
                .registerOnSharedPreferenceChangeListener(this);

        mActionBar = TermActionBar.setTermContentView(this,
                mActionBarMode == TermSettings.ACTION_BAR_MODE_HIDES);
        mActionBar.setOnTitleClickListener(
                view -> request_choose_window.launch(new Intent(this, WindowListActivity.class)));
        mActionBar.setOnNavigationItemSelectedListener(this::onNavigationItemSelected);

        mViewFlipper = findViewById(R.id.view_flipper);
        mExtraKeys = findViewById(R.id.extra_keys);
        mExtraKeys.setTerminalProvider(this::getCurrentEmulatorView);
        mExtraKeys.applyPreferences(
                PreferenceManager.getDefaultSharedPreferences(this));

        service_manager.onCreate(this);

        mScreenAwake = new ScreenAwake(this, icicle);
        mUploadUi = new UploadUi(this);
        if (icicle != null) mUploadSessionPid = icicle.getInt(STATE_UPLOAD_SESSION, -1);
        // Removes what an upload left behind if the app died during it.
        final android.content.Context app = getApplicationContext();
        new Thread(() -> LocalUpload.journal(app), "Upload journal").start();
        WifiLock.create(this);

        mHaveFullHwKeyboard = checkHaveFullHwKeyboard(getResources().getConfiguration());

        updatePrefs();
        // The Garden rootfs is app-private; there is no shared-storage bridge.
        mAlreadyStarted = true;
    }

    @Override
    protected void onStart() {
        super.onStart();

        service_manager.setOnServiceConnectionListener(Term.this::onServiceConnection);
        service_manager.onStart(this);
        mScreenAwake.start();
    }

    private synchronized void populateSessions() {
        if (mTermService == null) return;

        if (mTermService.getSessionCount() == 0) {
            try {
                mTermService.addSession(createTermSession());
            } catch (IOException e) {
                ScreenMessage.show(getApplicationContext(),
                        "Failed to start terminal session");
                finish();
                return;
            }
        }

        mTermSessions = mTermService.getSessions();
        mTermSessions.addCallback(this);
        mTermSessions.addTitleChangedListener(this);

        populateViewFlipper();
        populateWindowList();
    }

    private void populateViewFlipper() {
        for (TermSession session : mTermSessions) {
            EmulatorView view = createEmulatorView(session);
            mViewFlipper.addView(view);
        }

        updatePrefs();

        if (onResumeSelectWindow >= 0) {
            onResumeSelectWindow = Math.min(onResumeSelectWindow, mViewFlipper.getChildCount() - 1);
            mViewFlipper.setDisplayedChild(onResumeSelectWindow);
            onResumeSelectWindow = -1;
        }
        mViewFlipper.onResume();
    }

    private void populateWindowList() {
        mViewFlipper.addCallback(this);
        synchronizeActionBar();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();

        PreferenceManager.getDefaultSharedPreferences(this)
                .unregisterOnSharedPreferenceChangeListener(this);

        if (mStopServiceOnFinish)
            service_manager.onDestroy(this);
        mTermService = null;
        WifiLock.release();
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        mScreenAwake.save(outState);
        outState.putInt(STATE_UPLOAD_SESSION, mUploadSessionPid);
    }

    private TermSession createTermSession() throws IOException {
        return createTermSession(this);
    }

    /** Font size captured when the current pinch began; -1 while not pinching. */
    private int zoom_base_size = -1;

    private void onTerminalZoom(float scaleFactor) {
        if (zoom_base_size < 0) zoom_base_size = mSettings.getFontSize();
        applyFontSize(TerminalZoom.scaled(zoom_base_size, scaleFactor));
    }

    /** Ends the pinch so the next one measures from the size now on screen. */
    private void endTerminalZoom() {
        zoom_base_size = -1;
    }

    protected void zoomIn() {
        applyFontSize(TerminalZoom.zoomIn(mSettings.getFontSize()));
        announceFontSize();
    }

    protected void zoomOut() {
        applyFontSize(TerminalZoom.zoomOut(mSettings.getFontSize()));
        announceFontSize();
    }

    protected void zoomReset() {
        applyFontSize(TerminalZoom.DEFAULT_SIZE);
        announceFontSize();
    }

    /**
     * Confirms the resulting size for the menu actions. The pinch gesture does
     * not announce, as it would post a message per motion event.
     */
    private void announceFontSize() {
        ScreenMessage.show(getApplicationContext(),
                getString(R.string.zoom_toast, mSettings.getFontSize()));
    }

    /**
     * Stores the new size in the existing global font-size preference and pushes
     * it through {@link #updatePrefs()}, which re-lays out every session and so
     * resizes each PTY. Writing a string keeps the value readable both by
     * TermSettings and by the Settings list that shares this key.
     */
    private void applyFontSize(int size) {
        int wanted = TerminalZoom.clamp(size);
        if (wanted == mSettings.getFontSize()) return;

        PreferenceManager.getDefaultSharedPreferences(this)
                .edit()
                .putString("fontsize", Integer.toString(wanted))
                .apply();
        mSettings.readPrefs(this,
                PreferenceManager.getDefaultSharedPreferences(this));
        updatePrefs();
    }

    private TermView createEmulatorView(TermSession session) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        TermView emulatorView = new TermView(this, session, metrics);
        // The terminal keeps focus for typing. Without this, Android draws its
        // default focus highlight -- a translucent white wash over the whole
        // terminal -- whenever key input leaves touch mode (a hardware keyboard,
        // DeX, or adb input), greying out the terminal's own background.
        emulatorView.setDefaultFocusHighlightEnabled(false);

        emulatorView.setExtGestureListener(new EmulatorViewGestureListener(emulatorView));
        emulatorView.setZoomListener(new EmulatorView.ZoomListener() {
            @Override
            public void onZoom(float scaleFactor) {
                onTerminalZoom(scaleFactor);
            }

            @Override
            public void onZoomEnd() {
                endTerminalZoom();
            }
        });
        emulatorView.setOnKeyListener(mKeyListener);
        emulatorView.setOnToggleSelectingTextListener(
                () -> mActionBar.lockDrawer(emulatorView.getSelectingText()));
        emulatorView.setOnSelectionActionListener(
                new EmulatorView.OnSelectionActionListener() {
                    @Override
                    public boolean canPaste() {
                        return Term.this.canPaste();
                    }

                    @Override
                    public void onPaste() {
                        Term.this.doPaste();
                    }
                });
        emulatorView.setOnExtraModifierStateChangedListener(mExtraKeys);

        return emulatorView;
    }

    protected TermSession getCurrentTermSession() {
        if (mTermService == null) return null;

        return mTermService.getSession(mViewFlipper.getDisplayedChild());
    }

    protected EmulatorView getCurrentEmulatorView() {
        return (EmulatorView) mViewFlipper.getCurrentView();
    }

    protected void updatePrefs() {
        mUseKeyboardShortcuts = mSettings.getUseKeyboardShortcutsFlag();

        mViewFlipper.updatePrefs(mSettings);

        DisplayMetrics metrics = getResources().getDisplayMetrics();
        for (View v : mViewFlipper) {
            ((EmulatorView) v).setDensity(metrics);
            ((TermView) v).updatePrefs(mSettings);
        }

        if (mTermSessions != null) {
            for (TermSession session : mTermSessions) {
                ((GenericTermSession) session).updatePrefs(mSettings);
            }
        }

        {
            int flag = FullScreenCompat.update(this);
            if (flag < 0) {
                // Cannot switch to/from fullscreen after starting activity.
                restart(R.string.restart_statusbar_change);
                return;
            }
            mViewFlipper.setFullScreen(flag > 0);
        }

        if (mActionBarMode != mSettings.actionBarMode()) {
            if (mAlreadyStarted) {
                // Can't switch to new layout after
                // starting the activity.
                restart(R.string.restart_actionbar_change);
                return;
            } else {
                if (mActionBarMode == TermSettings.ACTION_BAR_MODE_HIDES) {
                    mActionBar.hide();
                }
            }
        }
    }

    private final LanController.Listener mLanListener = this::showLanState;

    private void showContainersEntry() {
        if (mActionBar == null) return;
        com.thothterm.dock.ThothDock dock = com.thothterm.dock.ThothDock.getIfInitialized();
        // The screen itself exists only in builds that bundle ThothDock's UI.
        mActionBar.setContainersVisible(dock != null && dock.isBundled() && dock.hasContainersUi());
    }

    private void showLanState() {
        if (mActionBar == null) return;
        mActionBar.setLanState(getString(LanController.get().isOn()
                ? R.string.lan_state_active : R.string.lan_state_off));
    }

    /**
     * Optional provisioning (sudo) runs after the terminal opened and never
     * blocks it; a failure is said once and leaves a retry in the menu.
     */
    private final OptionalSetup.Listener mOptionalSetupListener = status -> runOnUiThread(() -> {
        if (status == OptionalSetup.Status.FAILED) {
            ScreenMessage.show(getApplicationContext(), R.string.optional_setup_failed);
        }
        invalidateOptionsMenu();
    });

    /** The optional repository's own setup: a toast per outcome, the menu follows its status. */
    private final OptionalSetup.Listener mExtraRepoListener = status -> runOnUiThread(() -> {
        if (status == OptionalSetup.Status.DONE) {
            ScreenMessage.show(getApplicationContext(), R.string.extra_repo_done);
        } else if (status == OptionalSetup.Status.FAILED) {
            ScreenMessage.show(getApplicationContext(), R.string.extra_repo_failed);
        }
        invalidateOptionsMenu();
    });

    @Override
    protected void onResume() {
        super.onResume();
        ThothLog.d(LogCategory.UI, "Term activity resumed");
        RootfsManager.get().optionalSetup().addListener(mOptionalSetupListener);
        RootfsManager.get().extraRepoSetup().addListener(mExtraRepoListener);
        invalidateOptionsMenu();
        LanController.get().addListener(mLanListener);
        showLanState();
        showContainersEntry();
        mUploadUi.attach();
        // The storage permission may have changed in Android's settings meanwhile.
        com.thothterm.storage.StorageAccess.get().refresh();
    }

    @Override
    public void onPause() {
        super.onPause();
        RootfsManager.get().optionalSetup().removeListener(mOptionalSetupListener);
        RootfsManager.get().extraRepoSetup().removeListener(mExtraRepoListener);
        LanController.get().removeListener(mLanListener);
        mUploadUi.detach();

        /* Explicitly close the input method
           Otherwise, the soft keyboard could cover up whatever activity takes
           our place */
        final IBinder token = mViewFlipper.getWindowToken();
        new Thread() {
            @Override
            public void run() {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                imm.hideSoftInputFromWindow(token, 0);
            }
        }.start();
    }

    @Override
    protected void onStop() {
        ThothLog.d(LogCategory.UI, "Term activity stopped");
        mViewFlipper.onPause();
        if (mTermSessions != null) {
            mTermSessions.removeCallback(this);
            mTermSessions.removeTitleChangedListener(this);
        }

        mViewFlipper.removeCallback(this);
        mViewFlipper.removeAllViews();

        service_manager.onStop(this);
        mScreenAwake.stop();

        super.onStop();
    }

    private boolean checkHaveFullHwKeyboard(Configuration c) {
        return (c.keyboard == Configuration.KEYBOARD_QWERTY) &&
                (c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO);
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        mHaveFullHwKeyboard = checkHaveFullHwKeyboard(newConfig);

        EmulatorView v = (EmulatorView) mViewFlipper.getCurrentView();
        if (v != null) {
            v.updateSize(false);
        }

        // Refresh the session label, e.g. after a rotation.
        synchronizeActionBar();
    }
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.menu_new_window) {
            doCreateNewWindow();
        } else if (id == R.id.menu_close_window) {
            confirmCloseWindow();
        } else if (id == R.id.menu_zoom_in) {
            zoomIn();
        } else if (id == R.id.menu_zoom_out) {
            zoomOut();
        } else if (id == R.id.menu_zoom_reset) {
            zoomReset();
        } else if (id == R.id.menu_clear_scrollback) {
            doClearScrollback();
            ScreenMessage.show(getApplicationContext(),
                    R.string.clear_scrollback_toast_notification);
        } else if (id == R.id.menu_reset) {
            doResetTerminal();
            ScreenMessage.show(getApplicationContext(),
                    R.string.reset_toast_notification);
        } else if (id == R.id.menu_exit) {
            doExit();
        } else if (id == R.id.menu_upload_files) {
            doUpload(false);
        } else if (id == R.id.menu_upload_folder) {
            doUpload(true);
        } else if (id == R.id.menu_toggle_soft_keyboard) {
            doToggleSoftKeyboard();
        } else if (id == R.id.menu_toggle_keep_screen_on) {
            doToggleKeepScreenOn();
        } else if (id == R.id.menu_toggle_wifilock) {
            doToggleWifiLock();
        } else if (id == R.id.menu_toggle_keep_cpu_awake) {
            doChooseKeepCpuAwake();
        } else if (id == R.id.menu_toggle_audio_bridge) {
            doToggleAudioBridge();
        } else if (id == R.id.menu_retry_optional_setup) {
            RootfsManager.get().retryOptionalSetup();
            ScreenMessage.show(getApplicationContext(), R.string.optional_setup_retrying);
        } else if (id == R.id.menu_enable_extra_repo) {
            confirmExtraRepo();
        }
        // Hide the action bar if appropriate
        if (mActionBarMode == TermSettings.ACTION_BAR_MODE_HIDES) {
            mActionBar.hide();
        }
        return super.onOptionsItemSelected(item);
    }

    public boolean onNavigationItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        /* NOTE: Resource IDs will be non-final in Android Gradle Plugin version 5.0,
           avoid using them in switch case statements */
        if (id == R.id.nav_lan_mode)
            startActivity(new Intent(this, LanModeActivity.class));
        else if (id == R.id.nav_storage)
            startActivity(new Intent(this, com.thothterm.storage.StorageActivity.class));
        else if (id == R.id.nav_window_list)
            request_choose_window.launch(new Intent(this, WindowListActivity.class));
        else if (id == R.id.nav_preferences)
            doPreferences();
        else if (id == R.id.nav_containers)
            openManagementScreen(com.thothterm.dock.ThothDock.TAB_CONTAINERS);
        else if (id == R.id.nav_web_panel)
            openManagementScreen(com.thothterm.dock.ThothDock.TAB_PANEL);
        else if (id == R.id.nav_whats_new)
            doShowWhatsNew();
        else if (id == R.id.nav_action_help)
            doShowAbout();
        else
            return false;
        return true;
    }

    /** Containers and Web Panel are tabs of one screen; reuse it rather than stack another. */
    private void openManagementScreen(String tab) {
        startActivity(new Intent().setClassName(getPackageName(), com.thothterm.dock.ThothDock.CONTAINERS_ACTIVITY)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(com.thothterm.dock.ThothDock.EXTRA_TAB, tab));
    }

    private void doCreateNewWindow() {
        if (mTermService == null) {
            ThothLog.w(LogCategory.UI, "New window requested before service was ready");
            return;
        }

        try {
            TermSession session = createTermSession();

            mTermService.addSession(session);

            TermView view = createEmulatorView(session);
            view.updatePrefs(mSettings);

            mViewFlipper.addView(view);
            mViewFlipper.setDisplayedChild(mViewFlipper.getChildCount() - 1);
        } catch (IOException e) {
            ScreenMessage.show(getApplicationContext(),
                    "Failed to create a session");
        }
    }

    /**
     * The explicit consent for the optional third-party repository: what is
     * fetched and from where, how it is checked, and that skipping it costs
     * nothing. Nothing is downloaded before the positive button.
     */
    private void confirmExtraRepo() {
        final RootfsManager rootfs = RootfsManager.get();
        if (!rootfs.extraRepoOffered()) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle(getString(R.string.extra_repo_title, rootfs.extraRepoLabel()));
        b.setMessage(getString(R.string.extra_repo_body, rootfs.extraRepoLabel(),
                rootfs.extraRepoSiteHost(), rootfs.extraRepoKeyringKb(), rootfs.extraRepoKeyCount()));
        b.setPositiveButton(R.string.extra_repo_enable, (dialog, id) -> {
            dialog.dismiss();
            if (rootfs.enableExtraRepo()) {
                ScreenMessage.show(getApplicationContext(), R.string.extra_repo_running);
            }
        });
        b.setNegativeButton(R.string.extra_repo_not_now, null);
        b.show();
    }

    private void confirmCloseWindow() {
        final AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setIcon(android.R.drawable.ic_dialog_alert);
        b.setMessage(R.string.confirm_window_close_message);
        b.setPositiveButton(android.R.string.ok, (dialog, id) -> {
            dialog.dismiss();
            mHandler.post(this::doCloseWindow);
        });
        b.setNegativeButton(android.R.string.cancel, null);
        b.show();
    }

    private void doCloseWindow() {
        if (mTermService == null) return;

        EmulatorView view = getCurrentEmulatorView();
        if (view == null) return;

        view.onPause();
        mViewFlipper.removeView(view);
        TermSession session = view.getTermSession();
        if (session != null) session.finish();

        if (mTermService.getSessionCount() > 0)
            mViewFlipper.showNext();
    }

    private void onRequestChooseWindow(int resultCode, @Nullable Intent data) {
        if (resultCode == RESULT_OK && data != null) {
            int position = data.getIntExtra(Application.ARGUMENT_WINDOW_ID, -2);
            if (position >= 0) {
                // Switch windows after session list is in sync, not here
                onResumeSelectWindow = position;
            } else if (position == -1) {
                // NOTE do not create new windows (view) here as launch of a
                // activity cleans indirectly view flipper - see method onStop.
                // Create only new session and then on service connection view
                // flipper and etc. will be updated...
                //doCreateNewWindow();
                if (mTermService != null) {
                    try {
                        TermSession session = createTermSession();
                        mTermService.addSession(session);
                        onResumeSelectWindow = mTermService.getSessionCount() - 1;
                    } catch (IOException e) {
                        ScreenMessage.show(this.getApplicationContext(),
                                "Failed to create a session");
                        onResumeSelectWindow = -1;
                    }
                } else
                    onResumeSelectWindow = -1;
            }
        } else {
            // Close the activity if user closed all sessions
            // TODO the left path will be invoked when nothing happened, but this Activity was destroyed!
            if (mTermService == null || mTermService.getSessionCount() == 0) {
                mStopServiceOnFinish = true;
                finish();
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); // make static code analysis tool happy
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            // Don't repeat action if intent comes from history
            return;
        }

        ComponentName component = intent.getComponent();
        if (component == null ||
                !Application.ID.equals(component.getPackageName())) {
            /* not from application */
            return;
        }

        // The Containers screen asks for a command to be typed into the current
        // window (docker exec -it NAME sh). Only this app can send it: the
        // activity is not exported and the component is checked above.
        String typed = intent.getStringExtra(com.thothterm.dock.ThothDock.EXTRA_TERMINAL_INPUT);
        if (typed != null) {
            TermSession current = getCurrentTermSession();
            if (current != null && typed.length() <= 256) current.write(typed);
            return;
        }

        String action = intent.getAction();
        if (TextUtils.isEmpty(action)) {
            // TODO: always define action?
            return;
        }

        // huge number simply opens new window
        // TODO: add a way to restrict max number of windows per caller (possibly via reusing BoundSession)
        switch (action) {
            case WINDOW_ACTION_NEW:
                onResumeSelectWindow = Integer.MAX_VALUE;
                break;
            case WINDOW_ACTION_SWITCH:
                int target = intent.getIntExtra(Application.ARGUMENT_TARGET_WINDOW, -1);
                if (target >= 0) {
                    onResumeSelectWindow = target;
                }
                break;
        }
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        menu.findItem(R.id.menu_retry_optional_setup).setVisible(
                RootfsManager.get().optionalSetup().status() == OptionalSetup.Status.FAILED);
        MenuItem repoItem = menu.findItem(R.id.menu_enable_extra_repo);
        RootfsManager rootfs = RootfsManager.get();
        OptionalSetup.Status repoStatus = rootfs.extraRepoSetup().status();
        boolean repoBusy = repoStatus == OptionalSetup.Status.PENDING
                || repoStatus == OptionalSetup.Status.RUNNING;
        repoItem.setVisible(rootfs.extraRepoOffered() && !repoBusy
                && (!rootfs.extraRepoEnabled() || repoStatus == OptionalSetup.Status.FAILED));
        if (repoItem.isVisible()) {
            repoItem.setTitle(getString(R.string.extra_repo_menu, rootfs.extraRepoLabel()));
        }
        menu.findItem(R.id.menu_toggle_keep_screen_on)
                .setTitle(ScreenAwake.menuTitle(mScreenAwake.menu()));
        MenuItem wifiLockItem = menu.findItem(R.id.menu_toggle_wifilock);
        if (WifiLock.isHeld()) {
            wifiLockItem.setTitle(R.string.disable_wifilock);
        } else {
            wifiLockItem.setTitle(R.string.enable_wifilock);
        }
        // The mode is the record; the service's lock follows it within the same call.
        menu.findItem(R.id.menu_toggle_keep_cpu_awake).setTitle(getString(R.string.keep_cpu_awake_menu,
                getString(CpuWakeLock.modeLabel(CpuWakeLock.mode(this)))));
        menu.findItem(R.id.menu_toggle_audio_bridge).setChecked(AudioBridge.isWanted(this));
        return super.onPrepareOptionsMenu(menu);
    }

    /**
     * Back, however it arrives -- the back key before Android 13, a
     * predictive-back gesture or the back key from Android 13 on (AndroidX
     * hands those to the platform OnBackInvokedDispatcher) -- reaches
     * {@link #handleBackAction} through this activity's
     * OnBackPressedDispatcher. Registered with this activity's lifecycle in
     * onCreate: active while started, removed when destroyed. onKeyUp no
     * longer intercepts KEYCODE_BACK: from Android 16 a back gesture
     * dispatches no key event at all.
     */
    private final OnBackPressedCallback mBackCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            handleBackAction();
        }
    };

    /** Does what {@link BackAction#decide} says; true when back did something. */
    private boolean handleBackAction() {
        EmulatorView currentView = getCurrentEmulatorView();
        BackAction.Result result = BackAction.decide(
                currentView != null && currentView.getSelectingText(),
                mActionBarMode, mActionBar.isShowing(), mSettings.getBackKeyAction());
        switch (result) {
            case FINISH_TEXT_SELECTION:
                currentView.finishSelectingText();
                return true;
            case HIDE_ACTION_BAR:
                mActionBar.hide();
                return true;
            case STOP_SERVICE_AND_FINISH:
                mStopServiceOnFinish = true;
                finish();
                return true;
            case FINISH:
                finish();
                return true;
            case CLOSE_WINDOW:
                doCloseWindow();
                return true;
            default:
                return false;
        }
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MENU:
                if (!mActionBar.isShowing()) {
                    mActionBar.show();
                    return true;
                } else {
                    return super.onKeyUp(keyCode, event);
                }
            default:
                return super.onKeyUp(keyCode, event);
        }
    }

    // Called when the list of sessions changes
    public void onUpdate() {
        if (mTermService == null) return;

        if (mTermService.getSessionCount() == 0) {
            mStopServiceOnFinish = true;
            finish();
            return;
        }

        SessionList sessions = mTermService.getSessions();
        if (sessions.size() < mViewFlipper.getChildCount()) {
            for (int i = 0; i < mViewFlipper.getChildCount(); ++i) {
                EmulatorView v = (EmulatorView) mViewFlipper.getChildAt(i);
                if (!sessions.contains(v.getTermSession())) {
                    v.onPause();
                    mViewFlipper.removeView(v);
                    --i;
                }
            }
        }

        synchronizeActionBar();
    }

    protected boolean canPaste() {
        return canPaste(new SimpleClipboardManager(this));
    }

    private boolean canPaste(SimpleClipboardManager clip) {
        return clip.hasText();
    }

    private void doPreferences() {
        startActivity(new Intent(this, TermPreferencesActivity.class));
    }

    private void doResetTerminal() {
        TermSession session = getCurrentTermSession();
        if (session == null) return;

        session.reset();
    }

    /** How long the shells get to honour SIGHUP before Exit stops waiting. */
    private static final long EXIT_GRACE_MS = 400;

    private void doExit() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.exit_title)
                .setMessage(R.string.exit_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.exit, (dialog, which) -> performExit())
                .show();
    }

    /**
     * Shut the application down as far as an ordinary app is allowed to.
     * <p>
     * Android reserves Settings' "Force stop" for the system, so this does the
     * strongest correct equivalent: hang up every session, let the PRoot trees
     * unwind, then kill whatever is left of the process groups we started --
     * by the pids the service tracks, never by matching process names. The
     * activity task goes with it, and we end our own process last so that the
     * service, its notification and its threads go down with us.
     * <p>
     * Nothing on disk is touched: the rootfs, /home/thoth and the preferences
     * are all still there for the next launch.
     */
    private void performExit() {
        ThothLog.i(LogCategory.APP, "Exit requested; shutting down all sessions");

        WifiLock.release();
        LocalUpload.cancelCurrent();

        // Browser terminals too: shutdownAll() turns LAN Mode off, and their
        // proot groups get the same final sweep as the phone's windows.
        final int[] windows = mTermService != null ? mTermService.sessionProcessIds() : new int[0];
        final int[] browsers = LanController.get().terminalPids();
        final int[] pids = new int[windows.length + browsers.length];
        System.arraycopy(windows, 0, pids, 0, windows.length);
        System.arraycopy(browsers, 0, pids, windows.length, browsers.length);
        if (mTermService != null) {
            mTermService.shutdownAll();
        } else {
            LanController.get().stop();
        }

        // Let onStop()/onDestroy() unbind and stop the service on the way out.
        mStopServiceOnFinish = true;
        finishAffinity();
        // finishAndRemoveTask() only drops the task when it is called on the
        // task root, and ours is the setup activity, so ask for the app's
        // tasks by hand instead -- otherwise a dead card is left in Recents.
        ActivityManager activityManager = getSystemService(ActivityManager.class);
        if (activityManager != null) {
            for (ActivityManager.AppTask task : activityManager.getAppTasks()) {
                task.finishAndRemoveTask();
            }
        }

        mHandler.postDelayed(() -> {
            for (int pid : pids) {
                com.thothterm.Process.killChilds(pid);
            }
            android.os.Process.killProcess(android.os.Process.myPid());
        }, EXIT_GRACE_MS);
    }

    /** Drop the current window's scrollback without disturbing its shell. */
    private void doClearScrollback() {
        TermSession session = getCurrentTermSession();
        if (session == null) return;

        session.clearScrollback();
    }

    private void doShowWhatsNew() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.whats_new_title)
                .setMessage(R.string.whats_new)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void doShowAbout() {
        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle(R.string.about_title);
        String notice = getString(R.string.about_notice);
        b.setMessage(getString(R.string.application_positioning)
                + "\n\n" + getString(R.string.about_version, Application.VER)
                + (notice.isEmpty() ? "" : "\n\n" + notice));
        b.setPositiveButton(R.string.about_site,
                (dialog, id) -> WrapOpenURL.launch(Term.this, R.string.help_url));
        b.setNegativeButton(android.R.string.cancel, null);
        b.show();
    }

    protected void doCopyAll() {
        TermSession session = getCurrentTermSession();
        if (session == null) return;

        SimpleClipboardManager clip = new SimpleClipboardManager(this);
        clip.setText(session.getTranscriptText().trim());
    }

    protected void doPaste() {
        TermSession session = getCurrentTermSession();
        if (session == null) return;

        SimpleClipboardManager clip = new SimpleClipboardManager(this);
        if (!canPaste(clip)) return;

        CharSequence paste = clip.getText();
        if (TextUtils.isEmpty(paste)) return;

        session.write(paste.toString());
    }

    private void doToggleSoftKeyboard() {
        SoftInputCompat.toggle(getCurrentEmulatorView());
    }

    private void doToggleSoftKeyboard(View view) {
        SoftInputCompat.toggle(view);
    }

    private void doToggleKeepScreenOn() {
        if (mScreenAwake.menu() == ScreenAwake.Menu.AWAKE_WHILE_CHARGING) {
            // Only charging keeps it on; the setting is where that changes.
            startActivity(new Intent(this, TermPreferencesActivity.class)
                    .putExtra(TermPreferencesActivity.EXTRA_SHOW_PREFERENCE,
                            ScreenAwake.PREF_WHILE_CHARGING));
            return;
        }
        mScreenAwake.toggleManual();
        invalidateOptionsMenu();
    }

    /**
     * Upload files or a folder into the current directory of the window in
     * front now. The target is read from that window's session once the
     * documents are picked, and shown before anything is copied.
     */
    private void doUpload(boolean folder) {
        TermSession session = getCurrentTermSession();
        if (!(session instanceof ShellTermSession)) return;
        LocalUpload running = LocalUpload.current();
        if (running != null && !running.isSettled()) {
            ScreenMessage.show(getApplicationContext(), R.string.upload_busy);
            return;
        }
        mUploadSessionPid = ((ShellTermSession) session).getProcessId();
        try {
            if (folder) request_upload_folder.launch(null);
            else request_upload_files.launch(new String[]{"*/*"});
        } catch (android.content.ActivityNotFoundException e) {
            ScreenMessage.show(getApplicationContext(), R.string.upload_error_io);
        }
    }

    private void onUploadPicked(boolean folder, List<Uri> picked) {
        int pid = mUploadSessionPid;
        mUploadSessionPid = -1;
        if (picked == null || picked.isEmpty() || pid <= 0) return;
        LocalUpload upload = LocalUpload.prepare(this, folder, picked,
                SessionDirectory.guestView(RootfsManager.get().prootRootfsPath()), pid, false);
        if (upload == null) {
            ScreenMessage.show(getApplicationContext(), R.string.upload_busy);
            return;
        }
        mUploadUi.attach();
    }

    private void doToggleWifiLock() {
        WifiLock.toggle(this);
        invalidateOptionsMenu();
    }

    /**
     * "Keep CPU awake": choose the mode -- off, while sound plays, always --
     * in a single-choice dialog with the current one checked; the service,
     * which owns the {@link CpuWakeLock}, follows it (directly when bound,
     * through its preference listener otherwise). Separate from "Keep screen
     * awake", which is {@link ScreenAwake} and never a wake lock.
     */
    private void doChooseKeepCpuAwake() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.keep_cpu_awake)
                .setSingleChoiceItems(R.array.entries_keep_cpu_awake_mode_preference,
                        CpuWakeLock.modeIndex(CpuWakeLock.mode(this)), (dialog, which) -> {
                            dialog.dismiss();
                            if (which < 0 || which >= CpuWakeLock.MODES.length) return;
                            String mode = CpuWakeLock.MODES[which];
                            CpuWakeLock.setMode(this, mode);
                            if (mTermService != null) mTermService.applyKeepAwake();
                            invalidateOptionsMenu();
                            ScreenMessage.show(getApplicationContext(), CpuWakeLock.modeToast(mode));
                        })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * "Linux audio": flip the preference; the service, which owns the
     * {@link AudioBridge}, follows it (directly when bound, through its
     * preference listener otherwise).
     */
    private void doToggleAudioBridge() {
        boolean on = AudioBridge.toggleWanted(this);
        if (mTermService != null) mTermService.applyAudioBridge();
        invalidateOptionsMenu();
        ScreenMessage.show(getApplicationContext(),
                on ? R.string.audio_bridge_toast_on : R.string.audio_bridge_toast_off);
    }

    private void doToggleUI(MotionEvent e, EmulatorView view) {
        int y = (int) e.getY();
        int height = view.getVisibleHeight();

        switch (mActionBarMode) {
            case TermSettings.ACTION_BAR_MODE_ALWAYS_VISIBLE:
                if (!mHaveFullHwKeyboard) {
                    doToggleSoftKeyboard(view);
                }
                break;
            case TermSettings.ACTION_BAR_MODE_HIDES:
                if (mHaveFullHwKeyboard || y < height / 2) {
                    mActionBar.doToggleActionBar();
                } else {
                    doToggleSoftKeyboard(view);
                }
                break;
        }
        view.requestFocus();
    }

    private void synchronizeActionBar() {
        if (mActionBar == null || mViewFlipper == null) return;

        int position = mViewFlipper.getDisplayedChild();
        if (position != mLastDisplayedSession) {
            mLastDisplayedSession = position;
            ThothLog.d(LogCategory.SESSION, "Session switched index=" + position);
        }
        TermSession session = getCurrentTermSession();
        CharSequence title = (session != null) ? session.getTitle() : null;
        if (TextUtils.isEmpty(title))
            title = getString(R.string.window_title, position + 1);
        mActionBar.setSessionTitle(title);
        synchronizeExtraKeys(session);
    }

    private void synchronizeExtraKeys(TermSession session) {
        if (mExtraKeys == null || session == mExtraKeysSession) return;
        for (View view : mViewFlipper) {
            ((EmulatorView) view).clearExtraModifiers();
        }
        mExtraKeysSession = session;
        mExtraKeys.resetModifiers();
    }

    private static class FullScreenCompat {
        private static int update(Term activity) {
            return Compat1.update(activity);
        }

        private static class Compat1 {
            private final static int FULLSCREEN = WindowManager.LayoutParams.FLAG_FULLSCREEN;

            private static int update(Term activity) {
                Window win = activity.getWindow();
                WindowManager.LayoutParams params = win.getAttributes();
                int desired = activity.mSettings.showStatusBar() ? 0 : FULLSCREEN;
                if (desired != (params.flags & FULLSCREEN)) {
                    if (activity.mAlreadyStarted) return -1;
                    win.setFlags(desired, FULLSCREEN);
                }
                return (params.flags & FULLSCREEN) != 0 ? 1 : 0;
            }
        }
    }

    private class EmulatorViewGestureListener extends SimpleOnGestureListener {
        private final EmulatorView view;

        public EmulatorViewGestureListener(EmulatorView view) {
            this.view = view;
        }

        @Override
        public boolean onSingleTapUp(@NonNull MotionEvent e) {
            // Let the EmulatorView handle taps if mouse tracking is active
            if (view.isMouseTrackingActive()) return false;

            //Check for link at tap location
            String link = view.getURLat(e.getX(), e.getY());
            if (link != null) {
                WrapOpenURL.launch(Term.this, link);
                return true;
            }

            doToggleUI(e, view);
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, @NonNull MotionEvent e2, float velocityX, float velocityY) {
            float absVelocityX = Math.abs(velocityX);
            float absVelocityY = Math.abs(velocityY);
            if (absVelocityX > Math.max(1000.0f, 2.0 * absVelocityY)) {
                // Assume user wanted side to side movement
                if (velocityX > 0) {
                    // Left to right swipe -- previous window
                    mViewFlipper.showPrevious();
                } else {
                    // Right to left swipe -- next window
                    mViewFlipper.showNext();
                }
                return true;
            } else {
                return false;
            }
        }
    }
}
