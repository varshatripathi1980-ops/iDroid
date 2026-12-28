// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.List;

/**
 * The app's settings: what the launcher's shortcut opens (a long press on the app's icon,
 * res/xml/shortcuts.xml). Checking for a new version (UpdateCheck), reporting a problem on
 * GitHub, about the app, and the licenses. A task of its
 * own (AndroidManifest.xml), so that opening it leaves iOS's where it is.
 */
public final class SettingsActivity extends Activity {
    private enum Page { MAIN, DEVICE, DISPLAY, CONTROLS, APPS, HARDWARE, LANGUAGE, SUPPORT, ABOUT, LICENSES, TEXT, MAC_DESKTOP }

    private Ui ui;
    private int WHITE, GREY, GREEN, RED;  // the palette (Ui), under the names the code reads
    static final String SITE = "https://idroid.run";
    static final String SOURCE = "https://github.com/" + UpdateCheck.REPO;

    private static final String EXTRA_PAGE = "page";
    private static final String EXTRA_FOCUS = "focus";
    private static final String EXTRA_TEXT_ASSET = "text";

    private Page page = Page.MAIN;
    private String homeQuery = "";
    private String focusSetting;
    private TextView homeEmpty;
    private LinearLayout homeResults;
    private EditText homeSearchInput;
    private final java.util.List<SearchEntry> searchIndex = new java.util.ArrayList<>();
    private final java.util.Map<Integer, String> searchTranslationCache = new java.util.HashMap<>();
    private java.util.List<android.content.res.Resources> searchLocaleResources;
    private int appliedThemeMode = ThemePrefs.SYSTEM;
    private boolean appliedMonet;
    private String appliedModel;
    private String textAsset;  // the TEXT page's: an asset of the APK (the licenses)
    private String hint;       // a choice just made, said under the card it belongs to
    private boolean showDesktopSetup;
    private boolean resumedOnce;
    private boolean micEnabled, cellularGranted, callBridgeGranted, defaultDialerActive, shownBattery;
    private boolean restartingMac;
    private String bootstrapLiveModel;
    private boolean bootstrapLiveChecked;
    private boolean bootstrapLiveReachable;
    private DaemonClient.BootstrapInfo bootstrapLiveInfo;
    private static volatile boolean bootstrapBusy;
    private Dialogs.Modal activeBootstrapDialog;
    private static volatile boolean repairingPermissions;
    private Dialogs.Modal activeRepairDialog;
    private int bootstrapProbeSeq;
    private android.animation.ValueAnimator revealAnim;
    private View revealTarget;
    private android.graphics.drawable.Drawable revealRestoreBg;
    private android.widget.Switch rebuildIcons;
    private Boolean padZoomShown;  // the routing the iPad switch shows, so a resume can re-read it
    private String lastMacDisplayDesc = "";
    private ImageView back;
    private TextView title;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView updateDetail, logsDetail, desktopDetail, macTouchDetail;
    private final BootDiagnostics diagnostics = new BootDiagnostics();
    private Dialogs.Modal crashes;
    private static final int REQUEST_LAN = 37;
    private static final String LAN = android.Manifest.permission.ACCESS_LOCAL_NETWORK;
    private TextView lanDetail, locationDetail, batteryDetail;
    private DisplayManager displayManager;
    private android.content.SharedPreferences panelPrefs;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener panelPrefListener =
            (prefs, key) -> {
                if (rebuildIcons != null && (IconCache.REBUILD + Device.current(this).model).equals(key)
                        && rebuildIcons.isChecked() != prefs.getBoolean(key, false)) render();
                if (MacTouchMode.changed(key)) refreshMacTouchIfVisible();
                // The iPad's Panel zoom can change from the panel's own zoom button: keep the
                // switch and its explanation in step while Settings is open.
                if (PanelView.PAD_ZOOM.equals(key) && page == Page.CONTROLS) render();  // the switch follows the panel's zoom button
            };
    private final DisplayManager.DisplayListener desktopDisplayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { refreshDesktopIfVisible(); }
        @Override public void onDisplayRemoved(int displayId) { refreshDesktopIfVisible(); }
        @Override public void onDisplayChanged(int displayId) { refreshDesktopIfVisible(); }
    };

    private void refreshDesktopIfVisible() {
        if (isFinishing() || isDestroyed() || Device.current(this) != Device.MAC) return;
        if (page == Page.MAIN) {
            if (desktopDetail != null) desktopDetail.setText(desktopSummary());
            return;
        }
        if (page == Page.MAC_DESKTOP) {
            String desc = describeDisplay(ExternalDisplay.pickDisplay(this));
            if (!desc.equals(lastMacDisplayDesc)) render();
        }
    }

    private void refreshMacTouchIfVisible() {
        if (isFinishing() || isDestroyed() || Device.current(this) != Device.MAC) return;
        if (page == Page.CONTROLS && macTouchDetail != null) {
            macTouchDetail.setText(MacTouchMode.get(getSharedPreferences("panel", MODE_PRIVATE)).label);
        }
    }

    private KeyboardCapture.Status shownCapture;  // what the keyboard's rows say, once shown
    private final Runnable privilegeChanged = () -> runOnUiThread(() -> {
        if (!isFinishing() && !isDestroyed() && (page == Page.MAIN || page == Page.CONTROLS)) render();
    });
    private final HostPrivilege.Listener privilegeListener = tier -> privilegeChanged.run();

    @Override protected void onStart() {
        super.onStart();
        diagnostics.resume();
        HostPrivilege.addListener(privilegeListener);
        KeyboardCapture.addStatusListener(privilegeChanged);
        // Answered while this was stopped (su's prompt over the Mac): nobody told it.
        if (shownCapture != null && shownCapture != KeyboardCapture.status(this)) privilegeChanged.run();
        if (Device.current(this) == Device.MAC) {
            if (displayManager == null) displayManager = getSystemService(DisplayManager.class);
            if (displayManager != null) {
                displayManager.registerDisplayListener(desktopDisplayListener, new Handler(Looper.getMainLooper()));
            }
        }
        if (panelPrefs == null) panelPrefs = getSharedPreferences("panel", MODE_PRIVATE);
        panelPrefs.registerOnSharedPreferenceChangeListener(panelPrefListener);
        if (Device.current(this) == Device.MAC) refreshMacTouchIfVisible();
    }

    @Override protected void onResume() {
        super.onResume();
        // Each instance owns its window: a brightness changed on a subpage must follow us
        // back, not snap Home to the override it was created with.
        WindowBrightness.apply(this);
        if (!isFinishing() && (AppLanguage.needsRefresh(this)
                || appliedThemeMode != ThemePrefs.mode(this)
                || appliedMonet != ThemePrefs.monet(this))) {
            recreate();
            return;
        }
        if (!isFinishing() && appliedModel != null
                && !appliedModel.equals(Device.current(this).model)) {
            if (logsPendingZip != null && !Device.current(this).model.equals(logsFinishModel)) {
                logsPendingZip = null;
                logsFinished = false;
                logsFinishModel = null;
                logsFinishOk = false;
                logsFinishError = null;
            }
            if (!available(page)) finish();
            else recreate();
            return;
        }
        if (rebuildIcons != null && rebuildIcons.isChecked() != panelPrefs.getBoolean(
                IconCache.REBUILD + Device.current(this).model, false)) render();
        if (resumedOnce && page == Page.DEVICE) {
            Device currentDevice = Device.current(this);
            if ((currentDevice.ios() || currentDevice == Device.TV) && currentDevice.installed(this)) {
                bootstrapLiveChecked = false;
                render();
            }
        }
        if (resumedOnce && page == Page.HARDWARE && Device.current(this) == Device.PHONE
                && (micEnabled != MicLink.enabled(this) || cellularGranted != CellularLink.granted(this)
                || callBridgeGranted != CallLink.granted(this)
                || defaultDialerActive != CallLink.isDefaultDialer(this))) render();
        // The preference listener is unregistered on stop: a routing changed from the panel
        // while this task was away is not replayed, so re-read it here.
        if (resumedOnce && page == Page.CONTROLS && Device.current(this) == Device.PAD
                && padZoomShown != null
                && padZoomShown != getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PanelView.PAD_ZOOM, true))
            render();
        if (resumedOnce && Device.current(this) == Device.MAC) {
            if (page == Page.MAIN || page == Page.CONTROLS) {
                if (desktopDetail != null) desktopDetail.setText(desktopSummary());
                refreshMacTouchIfVisible();
            } else if (page == Page.MAC_DESKTOP && !isFinishing() && !isDestroyed()) render();
        }
        if (lanDetail != null) lanDetail.setText(lanSummary());
        if (locationDetail != null) locationDetail.setText(locationSummary());
        boolean batteryNow = Setup.batteryUnrestricted(this);
        if (batteryDetail != null) batteryDetail.setText(batteryDetailText());
        if (resumedOnce && page == Page.MAIN && batteryNow != shownBattery) render();
        // An async operation started by another instance may have finished while this one
        // was covered (or may finish while this one is active). Adopt state and deliver any
        // one-time result once on this resumed page.
        resumedInstance = new java.lang.ref.WeakReference<>(this);
        if (page == Page.ABOUT) {
            if (updateDetail != null && (checking || updateFinished)) applyUpdateResult(updateDetail);
            deliverPendingUpdateOffer(this);
        }
        if (page == Page.SUPPORT) {
            if (logsDetail != null && (collecting || logsFinished)) applyLogsResult(logsDetail);
            deliverPendingLogShare(this);
        }
        // Home survives a subpage visit, so its index can go stale: a setting changed on the
        // subpage may have hidden (or revealed) a control the index still offers. Rebuild it
        // and re-apply the query when returning, instead of serving the old results.
        if (resumedOnce && page == Page.MAIN) {
            buildSearchIndex();
            filterHome(homeQuery);
        }
        resumedOnce = true;
    }

    @Override protected void onPause() {
        if (resumedInstance.get() == this) {
            resumedInstance = new java.lang.ref.WeakReference<>(null);
        }
        super.onPause();
    }

    @Override protected void onStop() {
        HostPrivilege.removeListener(privilegeListener);
        KeyboardCapture.removeStatusListener(privilegeChanged);
        diagnostics.pause();
        if (displayManager != null) displayManager.unregisterDisplayListener(desktopDisplayListener);
        if (panelPrefs != null) panelPrefs.unregisterOnSharedPreferenceChangeListener(panelPrefListener);
        if (crashes != null) crashes.dismiss();
        if (activeBootstrapDialog != null) {
            activeBootstrapDialog.dismiss();
            activeBootstrapDialog = null;
        }
        if (activeRepairDialog != null) {
            activeRepairDialog.dismiss();
            activeRepairDialog = null;
        }
        super.onStop();
    }
    private static boolean checking, collecting, shuttingDown;
    private static java.lang.ref.WeakReference<SettingsActivity> resumedInstance =
            new java.lang.ref.WeakReference<>(null);
    // The channel and outcome of the latest update check, kept beside the guard so a newly
    // opened About page reflects in-flight progress, receives completion live, and never
    // shows results from a different beta channel.
    private static int updateSeq;
    private static boolean checkingBeta;
    private static boolean updateFinished;
    private static boolean updateFinishBeta;
    private static String updateFinishError;
    private static UpdateCheck.Release updateFinishRelease;
    private static boolean updateOfferPending;
    // The originating device model and outcome of the last finished log collection, kept
    // for the same reason so a pending share or status never crosses to another device.
    private static int logsSeq;
    private static String collectingModel;
    private static boolean logsFinished;
    private static String logsFinishModel;
    private static boolean logsFinishOk;
    private static String logsFinishError;
    private static java.io.File logsPendingZip;

    private static SettingsActivity activeInstance() {
        SettingsActivity a = resumedInstance.get();
        return (a != null && !a.isFinishing() && !a.isDestroyed()) ? a : null;
    }

    private static void clearUpdateResult() {
        updateSeq++;
        checking = false;
        updateFinished = false;
        updateFinishError = null;
        updateFinishRelease = null;
        updateOfferPending = false;
    }

    private static void deliverPendingUpdateOffer(SettingsActivity target) {
        if (!updateOfferPending || updateFinishRelease == null) return;
        if (updateFinishBeta != UpdateCheck.beta(target)) {
            clearUpdateResult();
            return;
        }
        UpdateCheck.Release release = updateFinishRelease;
        updateOfferPending = false;
        UpdateCheck.offer(target, release, false);
    }

    private static void clearLogsResult() {
        logsSeq++;
        collecting = false;
        collectingModel = null;
        logsFinished = false;
        logsFinishModel = null;
        logsFinishOk = false;
        logsFinishError = null;
        logsPendingZip = null;
    }

    private static void deliverPendingLogShare(SettingsActivity target) {
        if (logsPendingZip == null) return;
        if (!Device.current(target).model.equals(logsFinishModel)) {
            clearLogsResult();
            return;
        }
        java.io.File zip = logsPendingZip;
        logsPendingZip = null;
        LogShare.share(target, zip);
    }

    @Override
    protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        InstallActivity.picked(this, request, result, data);
        AndroidFolder.picked(this, request, result, data);
        if (request == CallLink.REQUEST_DEFAULT_DIALER) render();
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        appliedThemeMode = ThemePrefs.mode(base);
        appliedMonet = ThemePrefs.monet(base);
        // Keep both user choices: uiMode comes from ThemePrefs, the locale from AppLanguage.
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle saved) {
        if (ThemePrefs.monet(this)) setTheme(R.style.Theme_Idroid_Monet);
        super.onCreate(saved);
        appliedModel = Device.current(this).model;
        WindowBrightness.apply(this);
        ui = new Ui(this);
        WHITE = ui.textPrimary;
        GREY = ui.textSecondary;
        GREEN = ui.ok;
        RED = ui.error;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(64));
        bar.setPadding(dp(8), dp(8), dp(16), dp(8));
        back = new ImageView(this);
        back.setImageResource(R.drawable.ic_ui_back);
        back.setColorFilter(WHITE);
        back.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        back.setContentDescription(getString(R.string.back));
        back.setOnClickListener(v -> goBack());
        android.graphics.drawable.RippleDrawable backRipple = new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf((WHITE & 0x00FFFFFF) | 0x22000000), null,
                new android.graphics.drawable.ColorDrawable(WHITE));
        back.setBackground(backRipple);
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        title = new TextView(this);
        title.setTextSize(22);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setPadding(dp(8), 0, 0, 0);
        bar.addView(title);
        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);

        if (saved != null) {
            page = parsePage(saved.getString("page", Page.MAIN.name()));
            if (!available(page)) page = Page.MAIN;
            textAsset = saved.getString("text");
            showDesktopSetup = saved.getBoolean("desktop_setup", false);
            homeQuery = saved.getString("home_query", "");
        } else {
            Intent intent = getIntent();
            if (intent != null && intent.hasExtra(EXTRA_PAGE)) {
                page = parsePage(intent.getStringExtra(EXTRA_PAGE));
                if (!available(page)) page = Page.MAIN;
                textAsset = intent.getStringExtra(EXTRA_TEXT_ASSET);
                focusSetting = intent.getStringExtra(EXTRA_FOCUS);
                intent.removeExtra(EXTRA_FOCUS);
            }
        }
        render();
        if (focusSetting != null) {
            String wanted = focusSetting;
            focusSetting = null;
            scroll.postDelayed(() -> revealSetting(wanted), 180);
        }
    }

    private static Page parsePage(String name) {
        if (name == null) return Page.MAIN;
        try {
            return Page.valueOf(name);
        } catch (IllegalArgumentException e) {
            return Page.MAIN;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("text", textAsset);
        out.putBoolean("desktop_setup", showDesktopSetup);
        if (page == Page.MAIN) out.putString("home_query", homeQuery);
    }

    private void goBack() {
        finish();
    }

    private void go(Page p) {
        go(p, null);
    }

    private void go(Page p, String focusTitle) {
        if (p == Page.MAIN) {
            finish();
            return;
        }
        Intent intent = new Intent(this, SettingsActivity.class);
        intent.putExtra(EXTRA_PAGE, p.name());
        if (focusTitle != null) intent.putExtra(EXTRA_FOCUS, focusTitle);
        if (p == Page.TEXT && textAsset != null) intent.putExtra(EXTRA_TEXT_ASSET, textAsset);
        startActivity(intent);
    }

    private void clearRevealHighlight() {
        if (revealAnim != null) {
            revealAnim.cancel();
            revealAnim = null;
        }
        if (revealTarget != null) {
            revealTarget.setBackground(revealRestoreBg);
            revealTarget = null;
            revealRestoreBg = null;
        }
    }

    /** Bring a search target into view and breathe-highlight it three times. */
    private void revealSetting(String title) {
        View target = findSettingRow(body, "setting:" + title);
        if (target == null) return;
        int top = 0;
        View v = target;
        while (v != null && v != body) {
            top += v.getTop();
            Object parent = v.getParent();
            v = parent instanceof View ? (View) parent : null;
        }
        scroll.smoothScrollTo(0, Math.max(0, top - dp(16)));
        clearRevealHighlight();
        revealTarget = target;
        revealRestoreBg = target.getBackground();
        final int accent = ui.accent;
        final GradientDrawable pulse = new GradientDrawable();
        pulse.setCornerRadius(dp(8));
        pulse.setColor(accent & 0x00FFFFFF);
        target.setBackground(pulse);
        revealAnim = android.animation.ValueAnimator.ofFloat(0f, 1f, 0f, 1f, 0f, 1f, 0f);
        revealAnim.setDuration(1500);
        revealAnim.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        revealAnim.addUpdateListener(a -> {
            int alpha = Math.round((float) a.getAnimatedValue() * 58f);
            pulse.setColor((accent & 0x00FFFFFF) | (alpha << 24));
        });
        revealAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationCancel(android.animation.Animator a) {
                if (revealTarget == target) {
                    target.setBackground(revealRestoreBg);
                    revealTarget = null;
                    revealRestoreBg = null;
                }
            }
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (revealTarget == target) {
                    target.setBackground(revealRestoreBg);
                    revealTarget = null;
                    revealRestoreBg = null;
                }
                revealAnim = null;
            }
        });
        revealAnim.start();
    }

    private View findSettingRow(ViewGroup parent, String tag) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (tag.equals(child.getTag())) return child;
            if (child instanceof ViewGroup) {
                View found = findSettingRow((ViewGroup) child, tag);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void render() {
        if (isFinishing() || isDestroyed()) return;  // a preference change can outlive the page
        clearRevealHighlight();
        body.removeAllViews();
        body.animate().cancel();
        body.setAlpha(1f);
        body.setScaleX(1f);
        body.setScaleY(1f);
        body.setTranslationX(0f);
        body.setTranslationY(0f);
        title.setTextSize(page == Page.MAIN ? 28 : 22);
        title.setTypeface(page == Page.MAIN ? Typeface.DEFAULT_BOLD
                : Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(8), 0, 0, 0);
        if (back != null) back.setVisibility(page == Page.MAIN ? View.GONE : View.VISIBLE);
        locationDetail = lanDetail = batteryDetail = null;
        updateDetail = logsDetail = desktopDetail = macTouchDetail = null;
        homeSearchInput = null;
        rebuildIcons = null;
        padZoomShown = null;
        switch (page) {
            case MAIN: main(); break;
            case DEVICE: device(); break;
            case DISPLAY: display(); break;
            case CONTROLS: controls(); break;
            case APPS: apps(); break;
            case HARDWARE: hardware(); break;
            case LANGUAGE: language(); break;
            case SUPPORT: support(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
            case MAC_DESKTOP: macDesktop(); break;
        }
    }

    // ---- the pages ----

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_LAN && results.length > 0) {
            getSharedPreferences("panel", MODE_PRIVATE).edit().putBoolean("lanAsked", true).apply();
            if (lanDetail != null) lanDetail.setText(lanSummary());
        } else if (request == MicLink.REQUEST) {
            boolean granted = results.length > 0 &&
                    results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            MicLink.toggle(this, granted);
            render();
            if (!granted) permissionDenied(permissions, R.string.mic_input, R.string.mic_denied);
        } else if (request == CellularLink.REQUEST) {
            if (CellularLink.granted(this)) CellularLink.toggle(this, true);
            else permissionDenied(permissions, R.string.cellular_status, R.string.cellular_status_denied);
            render();
        } else if (request == CallLink.REQUEST) {
            if (CallLink.granted(this)) CallLink.toggle(this, true);
            else permissionDenied(permissions, R.string.call_bridge, R.string.call_bridge_denied);
            render();
        }
    }

    /** Android asks no more for a permission denied for good: only its settings can still allow it. */
    private void permissionDenied(String[] permissions, int title, int message) {
        if (permissions.length == 0 || isFinishing() || isDestroyed()
                || shouldShowRequestPermissionRationale(permissions[0])) return;
        Dialogs.builder(this).setTitle(title).setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_title, (dialog, which) -> appPermissions())
                .show();
    }

    /** Whether a page has anything to show for the device that runs: asked before a row leads to it, and of a page restored. */
    private boolean available(Page p) {
        Device current = Device.current(this);
        switch (p) {
            case CONTROLS: return current.ios() || current == Device.MAC;
            case APPS: return current.supportsIpa() || current == Device.MAC;
            case HARDWARE: return true;
            case MAC_DESKTOP: return current == Device.MAC;
            default: return true;
        }
    }

    /** The categories, a page each: a control has one home, on the page of what it is for. */
    private void main() {
        title.setText(R.string.settings_title);
        addHomeSearch();
        buildSearchIndex();
        Device current = Device.current(this);
        // v0.1 minimalist category rows: monochrome icons on a flat card; red only for shutdown.
        final int neutral = ui.textSecondary, destructive = ui.error;
        shownBattery = Setup.batteryUnrestricted(this);
        if (BatteryPrompt.showSettingsBanner(shownBattery)) {
            LinearLayout banner = group(null);
            ui.leadingRow(banner, R.drawable.ic_ui_warning, ui.warn,
                    getString(R.string.battery_warn_title),
                    current.words(getString(R.string.battery_settings_banner_detail)).toString(),
                    null, v -> Setup.requestBatteryUnrestricted(this));
        }
        LinearLayout g = group(null);
        ui.leadingRow(g, R.drawable.ic_ui_home_device, neutral,
                getString(R.string.settings_device),
                current.name + " · " + current.system + " " + current.version, null,
                v -> go(Page.DEVICE));
        if (current == Device.MAC)
            desktopDetail = ui.leadingRow(g, R.drawable.ic_ui_home_desktop, neutral,
                    getString(R.string.mac_desktop_title), desktopSummary(), null,
                    v -> go(Page.MAC_DESKTOP));
        ui.leadingRow(g, R.drawable.ic_ui_home_display, neutral,
                getString(R.string.settings_cat_display), null, null, v -> go(Page.DISPLAY));
        if (available(Page.CONTROLS))
            ui.leadingRow(g, R.drawable.ic_ui_home_controls, neutral,
                    getString(R.string.settings_cat_controls), null, null, v -> go(Page.CONTROLS));
        if (available(Page.APPS))
            ui.leadingRow(g, R.drawable.ic_ui_home_apps, neutral,
                    getString(R.string.settings_cat_apps), null, null, v -> go(Page.APPS));
        if (available(Page.HARDWARE))
            ui.leadingRow(g, R.drawable.ic_ui_home_hardware, neutral,
                    getString(R.string.settings_cat_hardware), null, null, v -> go(Page.HARDWARE));
        ui.leadingRow(g, R.drawable.ic_ui_home_language, neutral,
                getString(R.string.settings_language), AppLanguage.summary(this), null,
                v -> go(Page.LANGUAGE));
        g = group(null);
        ui.leadingRow(g, R.drawable.ic_ui_home_diagnostics, neutral,
                getString(R.string.settings_cat_support), null, null, v -> go(Page.SUPPORT));
        ui.leadingRow(g, R.drawable.ic_ui_home_update, neutral,
                getString(R.string.settings_cat_about), getString(R.string.settings_version, version()), null,
                v -> go(Page.ABOUT));
        if (!deleting && Kernel.trash(this).exists())
            finishDeleting(null);  // what a deletion the app was ended in left
        g = group(null);
        ui.leadingRow(g, R.drawable.ic_ui_home_vm, destructive,
                getString(R.string.settings_shutdown_all),
                getString(R.string.settings_shutdown_all_detail), null,
                v -> confirmShutdownAll());

        homeResults = group(null);
        homeResults.setVisibility(View.GONE);
        homeEmpty = ui.label(body, getString(R.string.settings_search_empty), 15, ui.textSecondary);
        homeEmpty.setPadding(dp(20), dp(28), dp(20), 0);
        homeEmpty.setVisibility(View.GONE);
        filterHome(homeQuery);
    }

    private void addHomeSearch() {
        LinearLayout box = new LinearLayout(this);
        box.setTag("home_search");
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(14), dp(6), dp(14), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(24));
        bg.setColor(ui.card);
        box.setBackground(bg);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_ui_search);
        icon.setColorFilter(ui.textSecondary);
        LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(19), dp(19));
        iconParams.rightMargin = dp(10);
        box.addView(icon, iconParams);

        EditText query = new EditText(this);
        homeSearchInput = query;
        query.setBackground(null);
        query.setHint(R.string.settings_search_hint);
        query.setHintTextColor(ui.textSecondary);
        query.setTextColor(ui.textPrimary);
        query.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        query.setSingleLine(true);
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        query.setText(homeQuery);
        query.setSelection(homeQuery.length());
        query.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                homeQuery = s.toString();
                filterHome(homeQuery);
            }
        });
        box.addView(query, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        box.setMinimumHeight(dp(48));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(4);
        params.bottomMargin = dp(10);
        body.addView(box, params);
    }

    /** Filter the home categories in place; rebuilding the search field would dismiss the IME. */
    private void filterHome(String rawQuery) {
        if (homeEmpty == null || homeResults == null) return;
        String q = foldSearch(rawQuery.trim());
        boolean searching = !q.isEmpty();
        int resultCount = searching ? updateSearchResults(q) : 0;
        homeResults.setVisibility(searching ? View.VISIBLE : View.GONE);

        for (int i = 0; i < body.getChildCount(); i++) {
            View child = body.getChildAt(i);
            if (child == homeResults || child == homeEmpty || "home_search".equals(child.getTag())) continue;
            if (!(child instanceof LinearLayout)) continue;
            child.setVisibility(searching ? View.GONE : View.VISIBLE);
            if (!searching) {
                LinearLayout card = (LinearLayout) child;
                for (int j = 0; j < card.getChildCount(); j++) card.getChildAt(j).setVisibility(View.VISIBLE);
            }
        }
        homeEmpty.setVisibility(searching && resultCount == 0 ? View.VISIBLE : View.GONE);
    }

    private int updateSearchResults(String q) {
        homeResults.removeAllViews();
        int shown = 0;
        for (SearchEntry entry : searchIndex) {
            if (!entry.searchText.contains(q)) continue;
            if (shown >= 80) break;
            ui.leadingRow(homeResults, entry.icon, entry.color,
                    entry.title, entry.category, null,
                    v -> openSearchResult(entry.page, entry.targetTitle));
            shown++;
        }
        return shown;
    }

    /**
     * Open a search result. A result that lives on Home itself (the shutdown row) is revealed
     * in place: the query is cleared so the home rows come back, then the row is scrolled to.
     * Routing it through go(Page.MAIN) would finish() this activity and exit Settings, which
     * is only right for a real Back press.
     */
    private void openSearchResult(Page targetPage, String targetTitle) {
        if (targetPage != Page.MAIN) {
            go(targetPage, targetTitle);
            return;
        }
        if (homeSearchInput != null) {
            homeSearchInput.setText("");
        } else {
            homeQuery = "";
            filterHome("");
        }
        if (targetTitle != null) {
            final String wanted = targetTitle;
            scroll.post(() -> revealSetting(wanted));
        }
    }

    /** Case- and accent-insensitive folding so a query reaches translations without exact accents. */
    private static String foldSearch(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "");
        n = n.replace('\u0131', 'i').replace('\u0130', 'i');
        return n.toLowerCase(java.util.Locale.ROOT);
    }

    /** Every language the app ships resources for, so search works outside the displayed locale. */
    private java.util.List<android.content.res.Resources> searchLocaleResources() {
        if (searchLocaleResources == null) {
            searchLocaleResources = new java.util.ArrayList<>();
            String[] tags = {"ar", "bn", "cs", "de", "en", "es", "fil", "fr", "hi", "in", "ja", "ko", "ms", "nl", "pl", "ro", "ru", "th", "tr", "uk", "vi", "zh", "zh-Hant"};
            android.content.res.Configuration base =
                    new android.content.res.Configuration(getResources().getConfiguration());
            for (String tag : tags) {
                android.content.res.Configuration cfg = new android.content.res.Configuration(base);
                java.util.Locale locale = java.util.Locale.forLanguageTag(tag);
                cfg.setLocales(new android.os.LocaleList(locale));
                cfg.setLayoutDirection(locale);
                searchLocaleResources.add(createConfigurationContext(cfg).getResources());
            }
        }
        return searchLocaleResources;
    }

    /** A resource's text in the current language plus every shipped translation, folded for search. */
    private String searchTranslations(int res) {
        if (res == 0) return "";
        String cached = searchTranslationCache.get(res);
        if (cached != null) return cached;
        StringBuilder all = new StringBuilder(getString(res));
        for (android.content.res.Resources r : searchLocaleResources()) {
            try {
                String s = r.getString(res);
                if (s != null && !s.isEmpty()) all.append(' ').append(s);
            } catch (Exception ignored) { }
        }
        String out = foldSearch(all.toString());
        searchTranslationCache.put(res, out);
        return out;
    }

    private String searchTranslations(int... resources) {
        StringBuilder all = new StringBuilder();
        for (int res : resources) all.append(' ').append(searchTranslations(res));
        return all.toString();
    }

    private int pageCategoryRes(Page target) {
        int res;
        switch (target) {
            case DEVICE: res = R.string.settings_device; break;
            case DISPLAY: res = R.string.settings_cat_display; break;
            case CONTROLS: res = R.string.settings_cat_controls; break;
            case APPS: res = R.string.settings_cat_apps; break;
            case HARDWARE: res = R.string.settings_cat_hardware; break;
            case LANGUAGE: res = R.string.settings_language; break;
            case SUPPORT: res = R.string.settings_cat_support; break;
            case ABOUT:
            case LICENSES: res = R.string.settings_cat_about; break;
            case MAC_DESKTOP: res = R.string.settings_cat_display; break;
            default: res = R.string.settings_title; break;
        }
        return res;
    }

    private String pageCategory(Page target) {
        return getString(pageCategoryRes(target));
    }

    private void indexSetting(int titleRes, String keywords, Page target, int icon, int color) {
        int summaryRes = searchSummaryRes(titleRes);
        String allKeywords = keywords
                + " " + searchTranslations(titleRes)
                + " " + searchTranslations(pageCategoryRes(target));
        if (summaryRes != 0) allKeywords += " " + searchTranslations(summaryRes);
        searchIndex.add(new SearchEntry(getString(titleRes), pageCategory(target),
                searchSummary(titleRes), allKeywords, target, icon, color));
    }

    /** A row title that is not a resource string (third-party component names, product names). */
    private void indexRaw(String title, String keywords, Page target, int icon, int color) {
        String allKeywords = keywords + " " + searchTranslations(pageCategoryRes(target)) + " " + title;
        searchIndex.add(new SearchEntry(title, pageCategory(target), "",
                allKeywords, target, icon, color, title));
    }

    /** A selectable option that lives inside a row's picker; selecting it reveals the owning row. */
    private void indexOption(String title, Page target, String targetTitle, String keywords,
                             int icon, int color) {
        String allKeywords = keywords + " " + searchTranslations(pageCategoryRes(target))
                + " " + searchTranslations(targetRes(targetTitle));
        searchIndex.add(new SearchEntry(title, targetTitle, "",
                allKeywords, target, icon, color, targetTitle));
    }

    /** Resolve a currently displayed row title back to its resource, for option-index translations. */
    private int targetRes(String title) {
        int[] candidates = {
                R.string.settings_theme, R.string.settings_refresh, R.string.settings_gpu_driver,
                R.string.settings_turnip_mode, R.string.settings_dynamic_island,
                R.string.settings_language_app, R.string.settings_language_guest
        };
        for (int res : candidates) {
            if (getString(res).equals(title)) return res;
        }
        return 0;
    }

    /** Localized row summaries are searchable even when their translations add no English keywords. */
    private int searchSummaryRes(int titleRes) {
        int summaryRes = 0;
        if (titleRes == R.string.phone_immersive) summaryRes = R.string.phone_immersive_detail;
        else if (titleRes == R.string.phone_pixel_perfect) summaryRes = R.string.phone_pixel_perfect_detail;
        else if (titleRes == R.string.settings_dynamic_island) summaryRes = R.string.settings_dynamic_island_detail;
        else if (titleRes == R.string.settings_lock_screen) summaryRes = R.string.settings_lock_screen_detail;
        else if (titleRes == R.string.safe_start) summaryRes = R.string.safe_detail;
        else if (titleRes == R.string.settings_delete_system) summaryRes = R.string.settings_delete_system_detail;
        else if (titleRes == R.string.settings_serial) summaryRes = R.string.settings_serial_detail;
        else if (titleRes == R.string.settings_bootstrap_install)
            summaryRes = Device.current(this) == Device.TV
                    ? R.string.settings_bootstrap_install_detail_tv
                    : R.string.settings_bootstrap_install_detail;
        else if (titleRes == R.string.settings_bootstrap_uninstall)
            summaryRes = R.string.settings_bootstrap_uninstall_detail;
        else if (titleRes == R.string.settings_tweaks) summaryRes = R.string.settings_tweaks_detail;
        else if (titleRes == R.string.settings_mac_keyboard_button)
            summaryRes = R.string.settings_mac_keyboard_button_detail;
        else if (titleRes == R.string.settings_mac_top_handle)
            summaryRes = R.string.settings_mac_top_handle_detail;
        else if (titleRes == R.string.settings_mac_capture_keys)
            summaryRes = R.string.settings_mac_capture_keys_on;
        else if (titleRes == R.string.folder_title) summaryRes = R.string.folder_detail;
        else if (titleRes == R.string.share_install)
            summaryRes = Device.current(this) == Device.PAD
                    ? R.string.share_detail_pad : R.string.share_detail;
        else if (titleRes == R.string.ipa_history) summaryRes = R.string.ipa_history_detail;
        else if (titleRes == R.string.nav_title) summaryRes = R.string.nav_detail;
        else if (titleRes == R.string.nav_button) summaryRes = R.string.nav_button_detail;
        else if (titleRes == R.string.clip_title) summaryRes = R.string.clip_detail;
        else if (titleRes == R.string.net_check) summaryRes = R.string.net_check_detail;
        else if (titleRes == R.string.settings_camera) summaryRes = R.string.settings_camera_detail;
        else if (titleRes == R.string.camera_wide) summaryRes = R.string.camera_wide_detail;
        else if (titleRes == R.string.settings_beta) summaryRes = R.string.settings_beta_detail;
        else if (titleRes == R.string.settings_performance) summaryRes = R.string.settings_performance_detail;
        else if (titleRes == R.string.settings_feedback) summaryRes = R.string.settings_feedback_detail;
        else if (titleRes == R.string.settings_logs) summaryRes = R.string.settings_logs_detail;
        else if (titleRes == R.string.logs_text) summaryRes = R.string.logs_text_detail;
        else if (titleRes == R.string.exit_title) summaryRes = R.string.exit_detail;
        else if (titleRes == R.string.crashes_title) summaryRes = R.string.crashes_detail;
        else if (titleRes == R.string.settings_shutdown_all)
            summaryRes = R.string.settings_shutdown_all_detail;
        else if (titleRes == R.string.stop_on_remove) summaryRes = R.string.stop_on_remove_detail;
        else if (titleRes == R.string.battery_item) summaryRes = batterySummary();
        return summaryRes;
    }

    private String searchSummary(int titleRes) {
        int summaryRes = searchSummaryRes(titleRes);
        return summaryRes == 0 ? "" : getString(summaryRes);
    }

    /** The child rows are indexed separately so search can reach a switch, not only its category. */
    private void buildSearchIndex() {
        searchIndex.clear();
        Device current = Device.current(this);
        boolean ios = current.ios();
        boolean phone = current == Device.PHONE;
        int grey = ui.textSecondary, red = ui.error;
        int indigo = grey, purple = grey, green = grey,
                blue = grey, cyan = grey, orange = grey;

        // DEVICE
        indexSetting(R.string.settings_device,
                "system device switch ios ipados macos watchos tvos homeview 系统 设备 切换", Page.DEVICE,
                R.drawable.ic_ui_home_device, grey);
        indexSetting(R.string.settings_advanced,
                "advanced serial download connection 高级 序列号 下载 连接", Page.DEVICE,
                R.drawable.ic_ui_home_device, grey);
        for (Device d : Device.listed()) {
            searchIndex.add(new SearchEntry(d.name, pageCategory(Page.DEVICE),
                    d.system + " " + d.version, "device system 系统 设备 切换 " + d.name + " " + d.system,
                    Page.DEVICE, R.drawable.ic_ui_home_device, grey));
        }
        if (phone && current.installed(this)) {
            indexSetting(R.string.safe_start,
                    "safe boot launch crash 安全启动 启动失败 崩溃", Page.DEVICE,
                    R.drawable.ic_ui_home_device, grey);
        }
        indexSetting(R.string.settings_serial,
                "serial number device id 序列号 设备标识", Page.DEVICE,
                R.drawable.ic_ui_home_device, grey);
        indexSetting(R.string.settings_download_connections,
                "download connection firmware parallel 下载 连接数 固件 并行", Page.DEVICE,
                R.drawable.ic_ui_home_device, grey);
        boolean bootstrapVisible = (current.ios() || current == Device.TV) && current.installed(this);
        if (bootstrapVisible) {
            java.io.File root = new java.io.File(Kernel.home(this), "root");
            DaemonClient.BootstrapInfo local = DaemonClient.readLocalBootstrap(root);
            if (local != null && local.isCompleted()) {
                indexSetting(R.string.settings_bootstrap_uninstall,
                        "irisin roothide rootless bootstrap jailbreak owngoal dpkg apt uninstall 越狱 引导 卸载 包管理", Page.DEVICE,
                        R.drawable.ic_ui_home_device, grey);
                indexSetting(R.string.settings_tweaks,
                        "tweaks injection substrate roothide rootless 插件 注入 越狱", Page.DEVICE,
                        R.drawable.ic_ui_home_device, grey);
            } else {
                indexSetting(R.string.settings_bootstrap_install,
                        "irisin roothide rootless bootstrap jailbreak owngoal dpkg apt install 越狱 引导 安装 包管理", Page.DEVICE,
                        R.drawable.ic_ui_home_device, grey);
            }
        }
        boolean anyInstalled = false;
        for (Device d : Device.listed()) anyInstalled |= d.installed(this);
        if (anyInstalled) {
            indexSetting(R.string.settings_delete_system,
                    "delete remove storage data 删系统 删除 存储 数据", Page.DEVICE,
                    R.drawable.ic_ui_home_device, grey);
        }
        if (current == Device.WATCH) {
            indexSetting(R.string.settings_watch_charger,
                    "nightstand charger watch 手表 充电 床头", Page.DEVICE,
                    R.drawable.ic_ui_home_device, grey);
        }
        if (current == Device.MAC) {
            MacDesktop.Config macCfg = MacDesktopPrefs.load(this);
            boolean macSetupVisible = !macCfg.setupDone || showDesktopSetup;
            indexSetting(R.string.mac_desktop_title,
                    "external display monitor desktop scrcpy 外接显示器 桌面 电脑", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_enable,
                    "desktop external display enable mirror 电脑 外接显示器 启用 镜像", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_resolution,
                    "resolution display size stage manager mirror 分辨率 分辨率 镜像 显示器", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_mode,
                    "mode virtual display mirror extended 模式 虚拟显示器 镜像 扩展", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_swap_alt_cmd,
                    "alt command modifier swap keyboard 交换 修饰键 键盘", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_natural_scroll,
                    "natural scrolling mouse trackpad 自然滚动 滚动 触控板", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_hide_overlay,
                    "hide overlay indicators 隐藏 浮层 指示器", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            if (macCfg.mode.usesScrcpy()
                    && MacDesktop.Mode.supportsAudioForward(Build.VERSION.SDK_INT)) {
                indexSetting(R.string.mac_desktop_forward_audio,
                        "audio sound forward host 音频 声音 转发", Page.MAC_DESKTOP,
                        R.drawable.ic_ui_home_desktop, blue);
            }
            if (macCfg.mode.usesMirror()) {
                indexSetting(R.string.mac_desktop_turn_screen_off,
                        "screen off display sleep 关闭屏幕 息屏", Page.MAC_DESKTOP,
                        R.drawable.ic_ui_home_desktop, blue);
            }
            if (!macSetupVisible) {
                indexSetting(R.string.mac_desktop_setup_reopen,
                        "setup guide scrcpy computer host 设置 引导 电脑 安装", Page.MAC_DESKTOP,
                        R.drawable.ic_ui_home_desktop, blue);
            }
            indexSetting(R.string.mac_desktop_status_heading,
                    "status check environment 状态 检查 环境", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_check_android,
                    "android version sdk system 安卓 版本 系统", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_check_dev,
                    "developer options usb debugging 开发者选项 调试", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_check_adb,
                    "usb debugging adb 调试 开发者", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_check_display,
                    "external display monitor 外接显示器 显示器 屏幕", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            if (macSetupVisible) {
                indexSetting(R.string.mac_desktop_setup_heading,
                        "scrcpy install setup guide computer 安装 设置 引导 电脑", Page.MAC_DESKTOP,
                        R.drawable.ic_ui_home_desktop, blue);
            }
            indexSetting(R.string.mac_desktop_launch_heading,
                    "launch command start scrcpy 启动 命令 开始", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
            indexSetting(R.string.mac_desktop_options_heading,
                    "display input options 显示 输入 选项 设置", Page.MAC_DESKTOP,
                    R.drawable.ic_ui_home_desktop, blue);
        }

        // DISPLAY
        indexSetting(R.string.settings_theme,
                "theme dark light system appearance 主题 深色 浅色 跟随系统 外观 "
                        + searchTranslations(R.string.theme_system, R.string.theme_light,
                                R.string.theme_dark), Page.DISPLAY,
                R.drawable.ic_ui_home_display, indigo);
        String themeTitle = getString(R.string.settings_theme);
        for (int themeRes : new int[] {R.string.theme_system, R.string.theme_light, R.string.theme_dark}) {
            indexOption(getString(themeRes), Page.DISPLAY, themeTitle,
                    "theme appearance " + searchTranslations(themeRes),
                    R.drawable.ic_ui_home_display, indigo);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            indexSetting(R.string.settings_color_style,
                    "dynamic color monet wallpaper palette 动态取色 壁纸 取色 "
                            + searchTranslations(R.string.settings_color_style_detail),
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
        }
        indexSetting(R.string.settings_appearance,
                "appearance theme look style 外观 主题 样式", Page.DISPLAY,
                R.drawable.ic_ui_home_display, indigo);
        indexSetting(R.string.panel_brightness,
                "brightness screen 亮度 屏幕", Page.DISPLAY,
                R.drawable.ic_ui_home_display, indigo);
        indexSetting(R.string.panel_brightness_follow,
                "brightness auto screen 亮度 自动亮度 跟随系统 屏幕", Page.DISPLAY,
                R.drawable.ic_ui_home_display, indigo);
        if (phone) {
            indexSetting(R.string.phone_display,
                    "phone screen display resolution 屏幕 显示 分辨率", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
            indexSetting(R.string.phone_zoom,
                    "zoom points display size resolution 缩放 显示大小 分辨率", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
            indexSetting(R.string.phone_quality,
                    "quality render scale resolution 画质 渲染 分辨率", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
            indexSetting(R.string.phone_immersive,
                    "tall screen immersive tall screen aspect black bars vertical room "
                            + searchTranslations(R.string.phone_immersive_detail),
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
            indexSetting(R.string.phone_pixel_perfect,
                    "pixel perfect alignment 像素 精确 对齐", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
            indexSetting(R.string.settings_dynamic_island,
                    "dynamic island notch cutout live activity 灵动岛 刘海 遮挡 实时活动 "
                            + searchTranslations(R.string.settings_dynamic_island_off,
                                    R.string.settings_dynamic_island_activities, R.string.settings_dynamic_island_always),
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
            String islandTitle = getString(R.string.settings_dynamic_island);
            for (int islandRes : new int[] {R.string.settings_dynamic_island_off,
                    R.string.settings_dynamic_island_activities, R.string.settings_dynamic_island_always}) {
                indexOption(getString(islandRes), Page.DISPLAY, islandTitle,
                        "dynamic island notch " + searchTranslations(islandRes),
                        R.drawable.ic_ui_home_display, indigo);
            }
            indexSetting(R.string.settings_lock_screen,
                    "lock screen cover sheet passcode wake sleep side button return entry "
                            + "锁屏 锁定 密码 唤醒 返回 进入 鎖定畫面 密碼",
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
            indexSetting(R.string.panel_guest,
                    "guest brightness dim 客户 访客 调光", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
        }
        if (current == Device.MAC) {
            indexSetting(R.string.settings_mac_orientation,
                    "display orientation portrait landscape vertical horizontal " +
                            searchTranslations(R.string.settings_mac_orientation_portrait,
                                    R.string.settings_mac_orientation_landscape),
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
            String orientationTitle = getString(R.string.settings_mac_orientation);
            for (Device.MacOrientation orientation : Device.MacOrientation.values()) {
                indexOption(getString(orientation.label), Page.DISPLAY, orientationTitle,
                        "display orientation " + searchTranslations(orientation.label),
                        R.drawable.ic_ui_home_display, indigo);
            }
            indexSetting(R.string.settings_mac_resolution,
                    "display resolution scale dpi 1920 1600 1440 1280 gpu 分辨率 缩放 显示",
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
        }
        indexSetting(R.string.settings_refresh,
                "refresh hz 120hz 90hz 60hz 30hz pro motion 刷新率 高刷 卡顿 自动 限帧 "
                        + searchTranslations(R.string.settings_refresh_auto,
                                R.string.settings_refresh_60, R.string.settings_refresh_30),
                Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
        String refreshTitle = getString(R.string.settings_refresh);
        for (Gpu.RefreshMode mode : Gpu.RefreshMode.values()) {
            indexOption(getString(mode.label), Page.DISPLAY, refreshTitle,
                    "refresh display screen hz " + searchTranslations(mode.label)
                            + " " + searchTranslations(mode.detail),
                    R.drawable.ic_ui_home_display, indigo);
        }
        if (Gpu.cpuChosen(this)) {
            indexSetting(R.string.settings_cpu_rendering,
                    "cpu software rendering gpu 渲染 软件 显卡", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
        }
        indexSetting(R.string.settings_performance,
                "performance overlay fps frame rate 性能 浮层 帧率", Page.DISPLAY,
                R.drawable.ic_ui_home_display, indigo);
        if (Gpu.carriesBundledDriver(this)) {
            List<Gpu.DriverMode> modes = Gpu.driverModes(this);
            boolean panvk = modes.contains(Gpu.DriverMode.PANVK);
            StringBuilder words = new StringBuilder("gpu driver vulkan 显卡 驱动 系统 自动");
            if (modes.contains(Gpu.DriverMode.TURNIP))
                words.append(" turnip adreno mesa 骁龙 ").append(searchTranslations(R.string.settings_gpu_driver_turnip));
            if (panvk)
                words.append(" panvk mali mesa ").append(searchTranslations(R.string.settings_gpu_driver_panvk));
            words.append(' ').append(searchTranslations(R.string.settings_gpu_driver_auto,
                    R.string.settings_gpu_driver_system));
            indexSetting(R.string.settings_gpu_driver, words.toString(),
                    Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
            String driverTitle = getString(R.string.settings_gpu_driver);
            for (Gpu.DriverMode mode : modes) {
                String wordsForMode = "gpu driver vulkan "
                        + (mode == Gpu.DriverMode.TURNIP ? "turnip adreno mesa 骁龙 "
                                : mode == Gpu.DriverMode.PANVK ? "panvk mali mesa " : "")
                        + searchTranslations(mode.label);
                indexOption(getString(mode.label), Page.DISPLAY, driverTitle,
                        wordsForMode, R.drawable.ic_ui_home_display, indigo);
            }
            if (Gpu.carriesTurnip(this)) {
                indexSetting(R.string.settings_turnip_mode,
                        "turnip vulkan gpu renderer ubwc sysmem 显卡 渲染 安全模式 "
                                + searchTranslations(R.string.settings_turnip_safe,
                                        R.string.settings_turnip_ubwc_hint, R.string.settings_turnip_ubwc,
                                        R.string.settings_turnip_sysmem),
                        Page.DISPLAY, R.drawable.ic_ui_home_display, indigo);
                String turnipTitle = getString(R.string.settings_turnip_mode);
                for (Gpu.TurnipMode mode : Gpu.TurnipMode.values()) {
                    indexOption(getString(mode.label), Page.DISPLAY, turnipTitle,
                            "turnip gpu renderer ubwc sysmem " + searchTranslations(mode.label),
                            R.drawable.ic_ui_home_display, indigo);
                }
            }
            indexSetting(R.string.settings_advanced_graphics,
                    "advanced graphics gpu vulkan 高级 图形 显卡 渲染", Page.DISPLAY,
                    R.drawable.ic_ui_home_display, indigo);
        }

        // CONTROLS
        if (available(Page.CONTROLS)) {
            if (phone) {
                indexSetting(R.string.nav_title,
                        "quick actions floating navigation 快捷操作 悬浮导航", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.nav_button,
                        "quick button floating ball 快捷按钮 悬浮球", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                if (Device.WATCH.installed(this))
                    indexSetting(R.string.companion_alarms,
                            "watchOS Apple Watch alarms 手表 闹钟", Page.CONTROLS,
                            R.drawable.ic_ui_home_controls, purple);
                if (MainActivity.hasPip(this)) {
                    if (Device.WATCH.installed(this))
                        indexSetting(R.string.companion_auto_float,
                                "watchOS automatic floating Apple Watch 自动 手表 浮窗", Page.CONTROLS,
                                R.drawable.ic_ui_home_controls, purple);
                    indexSetting(R.string.settings_pip,
                            "picture in picture floating window 画中画 小窗 悬浮窗", Page.CONTROLS,
                            R.drawable.ic_ui_home_controls, purple);
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    indexSetting(R.string.settings_nav_bar,
                            "navigation bar gesture 导航栏 手势 返回", Page.CONTROLS,
                            R.drawable.ic_ui_home_controls, purple);
                    indexSetting(R.string.settings_status_room,
                            "status bar room gesture top 状态栏 顶部 留白 手势", Page.CONTROLS,
                            R.drawable.ic_ui_home_controls, purple);
                    if (!getSharedPreferences("panel", MODE_PRIVATE).getBoolean(MainActivity.NAV_BAR, false)) {
                        indexSetting(R.string.settings_bottom_room,
                                "bottom gesture room home bar 底部 手势 留白", Page.CONTROLS,
                                R.drawable.ic_ui_home_controls, purple);
                    }
                }
                indexSetting(R.string.settings_right_edge_home,
                        "right edge back gesture home 右边缘 返回 手势 主屏幕", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.settings_pin_screen,
                        "pin screen lock task block gestures 固定屏幕 屏蔽手势", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.stop_on_remove,
                        "recent tasks swipe close 最近任务 划掉 关闭", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
            }
            if (current == Device.PAD) {
                indexSetting(R.string.settings_pad_zoom,
                        "pad zoom magnify 平板 缩放", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
            }
            if (current == Device.MAC) {
                indexSetting(R.string.settings_mac_touch,
                        "trackpad touch mouse input mac 触控板 触屏 鼠标", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.settings_mac_keyboard_button,
                        "keyboard ime input modifier 键盘 输入法 按键", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.settings_mac_top_handle,
                        "top handle dock keyboard 顶部 下拉条 快捷栏 键盘", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.settings_mac_capture_keys,
                        "keyboard shortcut command win meta capture system keys 快捷键 系统键 键盘 捕获", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
                indexSetting(R.string.settings_privilege,
                        "privilege shizuku root adb 权限 提权", Page.CONTROLS,
                        R.drawable.ic_ui_home_controls, purple);
            }
        }

        // APPS
        if (current == Device.MAC) {
            indexSetting(R.string.mac_dmg,
                    "mac dmg disk image extract apps hfs apfs 安装 应用 解包 提取 磁盘映像", Page.APPS,
                    R.drawable.ic_ui_home_apps, green);
            indexSetting(R.string.files_mac_downloads,
                    "mac downloads files finder 文件 下载 访达 传输", Page.APPS,
                    R.drawable.ic_ui_home_apps, green);
        } else if (available(Page.APPS)) {
            indexSetting(R.string.ipa_pick,
                    "ipa tipa install package 安装 应用 包", Page.APPS,
                    R.drawable.ic_ui_home_apps, green);
            indexSetting(R.string.ipa_history,
                    "install history 安装记录 历史", Page.APPS,
                    R.drawable.ic_ui_home_apps, green);
            if (ios) {
                indexSetting(R.string.share_install,
                        "helper share extension 助手 分享 安装", Page.APPS,
                        R.drawable.ic_ui_home_apps, green);
                if (phone) {
                    indexSetting(R.string.clip_title,
                            "clipboard copy paste sync 剪贴板 复制 粘贴 同步", Page.APPS,
                            R.drawable.ic_ui_home_apps, green);
                }
                indexSetting(R.string.folder_title,
                        "android folder files shared directory 文件 目录 共享", Page.APPS,
                        R.drawable.ic_ui_home_apps, green);
            }
        }

        // HARDWARE
        if (available(Page.HARDWARE)) {
            if (phone) {
                indexSetting(R.string.settings_camera,
                        "camera gpu permission 相机 摄像头 权限", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
                android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
                if (prefs.getBoolean(CameraLink.HAS_WIDE, false)) {
                    indexSetting(R.string.camera_wide,
                            "wide angle lens ultrawide 广角 超广角 镜头", Page.HARDWARE,
                            R.drawable.ic_ui_home_hardware, blue);
                }
                indexSetting(R.string.mic_input,
                        "microphone audio input 麦克风 录音 语音", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
                indexSetting(R.string.settings_audio_effects,
                        "audio effects sound equalizer 音效 声音 均衡器", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
            }
            if (ios) {
                indexSetting(R.string.settings_background_audio,
                        "background audio music playback media controls lock screen 后台 听歌 音乐 播放 锁屏", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
                indexSetting(R.string.settings_privilege,
                        "privilege shizuku root adb 权限 提权", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
            }
            if (ios || current == Device.MAC) {
                indexSetting(R.string.location_access,
                        "location gps permission 位置 定位 权限", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
            }
            if (CellularLink.supported(this)) {
                indexSetting(R.string.cellular_status,
                        "cellular signal sim carrier phone permission 蜂窝 信号 双卡 运营商 电话 权限", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
            }
            if (CallLink.supported(this)) {
                indexSetting(R.string.call_bridge,
                        "call dialer phone telecom callkit mute speaker 电话 拨号 通话 扬声器 静音", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
            }
            if (Build.VERSION.SDK_INT >= 37) {
                indexSetting(R.string.net_lan,
                        "local network permission lan 局域网 本地网络 权限", Page.HARDWARE,
                        R.drawable.ic_ui_home_hardware, blue);
            }
            indexSetting(R.string.battery_item,
                    "battery optimization background unrestricted whitelist doze kill 电池 优化 后台 运行 白名单 无限制 杀后台",
                    Page.HARDWARE, R.drawable.ic_ui_home_hardware, blue);
        }

        // LANGUAGE
        indexSetting(R.string.settings_language_app,
                "language locale app 语言 应用 中文 简体 繁体 英文 日本語 한국어 "
                        + "English Türkçe 日本語 简体中文 繁體中文 Bahasa Indonesia 한국어 Русский "
                        + searchTranslations(R.string.settings_language_system), Page.LANGUAGE,
                R.drawable.ic_ui_home_language, cyan);
        String appLangTitle = getString(R.string.settings_language_app);
        for (String label : AppLanguage.labels(this)) {
            indexOption(label, Page.LANGUAGE, appLangTitle,
                    "language locale app " + label,
                    R.drawable.ic_ui_home_language, cyan);
        }
        if (ios) {
            indexSetting(R.string.settings_language_guest,
                    "language locale guest ios 语言 客体 系统 中文 简体 繁体 英文 日本語 한국어 "
                            + "English Türkçe 日本語 简体中文 繁體中文 Bahasa Indonesia 한국어 Русский "
                            + searchTranslations(R.string.settings_language_guest_system), Page.LANGUAGE,
                    R.drawable.ic_ui_home_language, cyan);
            String guestLangTitle = getString(R.string.settings_language_guest);
            for (String label : AppLanguage.guestLabels(this)) {
                indexOption(label, Page.LANGUAGE, guestLangTitle,
                        "language locale guest ios " + label,
                        R.drawable.ic_ui_home_language, cyan);
            }
        }

        // SUPPORT
        indexSetting(R.string.settings_developer_diagnostics,
                "developer diagnostics developer options logs 开发者诊断 诊断 日志", Page.SUPPORT,
                R.drawable.ic_ui_home_diagnostics, cyan);
        indexSetting(R.string.settings_feedback,
                "feedback github issue report 反馈 问题 报告", Page.SUPPORT,
                R.drawable.ic_ui_home_diagnostics, cyan);
        indexSetting(R.string.settings_logs,
                "logs share diagnostic kernel 日志 诊断 导出", Page.SUPPORT,
                R.drawable.ic_ui_home_diagnostics, cyan);
        indexSetting(R.string.logs_text,
                "text logs preview 文本 日志 预览", Page.SUPPORT,
                R.drawable.ic_ui_home_diagnostics, cyan);
        if (ios) {
            indexSetting(R.string.rebuild_icons,
                    "rebuild repair icons cache wrong placeholders 重建 修复 图标 缓存", Page.SUPPORT,
                    R.drawable.ic_ui_home_diagnostics, cyan);
            indexSetting(R.string.net_check,
                    "network check connectivity 网络 检查 联网", Page.SUPPORT,
                    R.drawable.ic_ui_home_diagnostics, cyan);
            if (current.installed(this)) {
                indexSetting(R.string.repair_perms,
                        "repair permissions fix owner keychain trustd signin xattr 修复 权限 钥匙串 登录", Page.SUPPORT,
                        R.drawable.ic_ui_home_diagnostics, cyan);
            }
        }
        indexSetting(R.string.diag_title,
                "diagnostics boot stats 诊断 启动 统计", Page.SUPPORT,
                R.drawable.ic_ui_home_diagnostics, cyan);
        indexSetting(R.string.exit_title,
                "exit report crash 退出 崩溃 报告", Page.SUPPORT,
                R.drawable.ic_ui_home_diagnostics, cyan);
        if (ios) {
            indexSetting(R.string.crashes_title,
                    "launchd crash jetsam 崩溃 闪退", Page.SUPPORT,
                    R.drawable.ic_ui_home_diagnostics, cyan);
        }

        // ABOUT
        indexSetting(R.string.settings_update,
                "update version release download ota 检查更新 版本 升级 下载", Page.ABOUT,
                R.drawable.ic_ui_home_update, orange);
        indexSetting(R.string.settings_beta,
                "beta test pre release 测试版 预览版", Page.ABOUT,
                R.drawable.ic_ui_home_update, orange);
        indexSetting(R.string.about_site,
                "website site web 网站 官网", Page.ABOUT,
                R.drawable.ic_ui_home_update, orange);
        indexSetting(R.string.about_source,
                "source code github 源代码 源码 仓库", Page.ABOUT,
                R.drawable.ic_ui_home_update, orange);
        indexSetting(R.string.about_releases,
                "releases versions download 所有版本 发布 下载", Page.ABOUT,
                R.drawable.ic_ui_home_update, orange);
        indexSetting(R.string.settings_licenses,
                "licenses open source 许可证 开源", Page.LICENSES,
                R.drawable.ic_ui_info, grey);
        indexSetting(R.string.licenses_gpl,
                "gpl license source 许可证 开源 协议", Page.LICENSES,
                R.drawable.ic_ui_info, grey);
        indexSetting(R.string.licenses_notices,
                "notices third party components 声明 第三方 组件", Page.LICENSES,
                R.drawable.ic_ui_info, grey);
        indexSetting(R.string.licenses_robot,
                "robot icon cc by 机器人 图标 许可", Page.LICENSES,
                R.drawable.ic_ui_info, grey);
        indexSetting(R.string.licenses_components,
                "third party components libraries 第三方 组件 库 开源", Page.LICENSES,
                R.drawable.ic_ui_info, grey);
        String[] components = {"reims-vgpu", "metal2vulkan", "go-apfs", "lzfse-cgo (LZFSE)",
                "liblzraven-rs (LZRaven)", "go-plist", "golang-lru", "Go"};
        for (String component : components) {
            indexRaw(component,
                    "license component open source apache mit bsd gpl 许可证 开源 组件 协议 " + component,
                    Page.LICENSES, R.drawable.ic_ui_info, grey);
        }

        // POWER
        indexSetting(R.string.settings_shutdown_all,
                "shutdown kill stop all 关机 停止 结束进程 关闭所有实例", Page.MAIN,
                R.drawable.ic_ui_home_vm, red);
    }

    private static final class SearchEntry {
        final String title;
        final String category;
        final String summary;
        final String keywords;
        final String searchText;
        final String targetTitle;
        final Page page;
        final int icon;
        final int color;

        SearchEntry(String title, String category, String summary, String keywords,
                    Page page, int icon, int color) {
            this(title, category, summary, keywords, page, icon, color, title);
        }

        SearchEntry(String title, String category, String summary, String keywords,
                    Page page, int icon, int color, String targetTitle) {
            this.title = title;
            this.category = category;
            this.summary = summary;
            this.keywords = keywords;
            this.searchText = foldSearch(title + ' ' + category + ' ' + summary + ' ' + keywords);
            this.targetTitle = targetTitle;
            this.page = page;
            this.icon = icon;
            this.color = color;
        }
    }

    private void device() {
        title.setText(R.string.settings_device);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        for (Device d : Device.listed()) {
            boolean now = d == current;
            String detail = d.system + " " + d.version + (now ? " · " + getString(R.string.settings_device_current) : "");
            row(g, d.name, detail, v -> { if (!now) switchTo(d); });
        }
        if ((current == Device.PHONE && current.installed(this)) || current == Device.WATCH) g = group(null);
        if (current == Device.PHONE && current.installed(this))
            row(g, getString(R.string.safe_start), getString(R.string.safe_detail), v -> safeStart());
        if (current == Device.WATCH) {
            // On a wrist by default: a watch on its charger shows Nightstand mode when left alone.
            boolean on = BatteryLink.watchOnCharger(this);
            ui.switchRow(g, getString(R.string.settings_watch_charger),
                    getString(on ? R.string.settings_watch_charger_on : R.string.settings_watch_charger_off), on,
                    (button, checked) -> {
                        BatteryLink.setWatchOnCharger(this, checked);
                        button.post(this::render);
                    });
        }
        g = group(getString(R.string.settings_advanced));
        String customSerial = Kernel.serial(this);
        String serialDetail = customSerial != null
                ? customSerial
                : getString(R.string.settings_serial_default, Kernel.defaultSerial(this));
        row(g, getString(R.string.settings_serial), serialDetail, v -> editSerial());
        ui.row(g, getString(R.string.settings_download_connections),
                FirmwareConnectionChooser.label(this, FirmwareConnectionChooser.get(this)),
                R.string.settings_download_connections_help,
                v -> FirmwareConnectionChooser.show(this, ui, this::render));
        if ((current.ios() || current == Device.TV) && current.installed(this)) {
            renderBootstrapSection(current);
        }
        boolean installed = false;
        for (Device d : Device.listed()) installed |= d.installed(this);
        if (installed)
            row(group(null), getString(R.string.settings_delete_system), getString(R.string.settings_delete_system_detail),
                    v -> deleteSystem());
    }

    private void renderBootstrapSection(Device current) {
        java.io.File root = new java.io.File(Kernel.home(this), "root");
        DaemonClient.BootstrapInfo local = DaemonClient.readLocalBootstrap(root);
        boolean haveLive = bootstrapLiveChecked && current.model.equals(bootstrapLiveModel);
        DaemonClient.BootstrapInfo effective = haveLive && bootstrapLiveReachable ? bootstrapLiveInfo : local;
        boolean completed = effective != null && effective.installed && effective.isCompleted();
        boolean hasAnyRoot = effective != null && effective.installed && !effective.roots.isEmpty();
        boolean legacy = !completed && !hasAnyRoot && DaemonClient.hasLegacyBootstrap(root);

        if (!haveLive) {
            probeBootstrapAsync(current, root, local);
        }

        LinearLayout jbGroup = group(getString(R.string.settings_bootstrap_section));
        if (completed) {
            String detail = layoutDisplayName(effective.layout) + "\n" + effective.jbroot;
            ui.row(jbGroup, getString(R.string.settings_bootstrap_status), detail, null);

            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            String tweaksKey = DaemonClient.TWEAKS_ENABLED + current.model;
            boolean tweaksOn = prefs.getBoolean(tweaksKey, false);
            ui.switchRow(jbGroup, getString(R.string.settings_tweaks),
                    getString(R.string.settings_tweaks_detail), tweaksOn,
                    (button, checked) -> {
                        if (!checked) {
                            prefs.edit().putBoolean(tweaksKey, false).apply();
                            return;
                        }
                        button.setChecked(false);
                        Dialogs.builder(this)
                                .setTitle(R.string.settings_tweaks_confirm)
                                .setMessage(current.words(getString(R.string.settings_tweaks_warning)))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.settings_tweaks_enable, (dialog, which) -> {
                                    prefs.edit().putBoolean(tweaksKey, true).apply();
                                    render();
                                }).show();
                    });
            row(jbGroup, getString(R.string.settings_bootstrap_uninstall),
                    getString(R.string.settings_bootstrap_uninstall_detail),
                    v -> confirmUninstallBootstrap(current, root));
            ui.footer(jbGroup, current.words(getString(R.string.display_next_boot)));
        } else {
            if (legacy) {
                row(jbGroup, getString(R.string.settings_bootstrap_legacy_title),
                        getString(R.string.settings_bootstrap_legacy_detail),
                        v -> confirmDeleteLegacyBootstrap(current, root));
            }
            String installDetail = getString(current == Device.TV
                    ? R.string.settings_bootstrap_install_detail_tv
                    : R.string.settings_bootstrap_install_detail);
            row(jbGroup, getString(R.string.settings_bootstrap_install), installDetail,
                    v -> {
                        if (DaemonClient.hasLegacyBootstrap(root)) {
                            confirmDeleteLegacyBootstrap(current, root);
                        } else {
                            showInstallBootstrapDialog(current, root);
                        }
                    });
            if (hasAnyRoot) {
                row(jbGroup, getString(R.string.settings_bootstrap_uninstall),
                        getString(R.string.settings_bootstrap_uninstall_detail),
                        v -> confirmUninstallBootstrap(current, root));
            }
        }
    }

    private void probeBootstrapAsync(Device current, java.io.File root, DaemonClient.BootstrapInfo shownLocal) {
        final int seq = ++bootstrapProbeSeq;
        final String model = current.model;
        new Thread(() -> {
            boolean reachable = false;
            DaemonClient.BootstrapInfo live = null;
            if (DaemonClient.socketFile(root).exists()) {
                try {
                    live = DaemonClient.forRoot(root).installedBootstrap(DaemonClient.PROBE_TIMEOUT_MS);
                    reachable = true;
                } catch (IOException ignored) {
                    reachable = false;
                }
            }
            final boolean finalReachable = reachable;
            final DaemonClient.BootstrapInfo finalLive = live;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || seq != bootstrapProbeSeq) return;
                if (!model.equals(Device.current(this).model)) return;
                bootstrapLiveModel = model;
                bootstrapLiveChecked = true;
                bootstrapLiveReachable = finalReachable;
                bootstrapLiveInfo = finalLive;
                if (page == Page.DEVICE && finalReachable && !bootstrapInfoEquals(shownLocal, finalLive)) {
                    render();
                }
            });
        }, "bootstrap-probe").start();
    }

    private static boolean bootstrapInfoEquals(DaemonClient.BootstrapInfo a, DaemonClient.BootstrapInfo b) {
        boolean aDone = a != null && a.installed && a.isCompleted();
        boolean bDone = b != null && b.installed && b.isCompleted();
        if (aDone != bDone) return false;
        if (!aDone) {
            boolean aHas = a != null && a.installed && !a.roots.isEmpty();
            boolean bHas = b != null && b.installed && !b.roots.isEmpty();
            return aHas == bHas;
        }
        return TextUtils.equals(a.layout, b.layout) && TextUtils.equals(a.jbroot, b.jbroot);
    }

    private String layoutDisplayName(String layout) {
        if (DaemonClient.LAYOUT_ROOTLESS.equals(layout)) {
            return getString(R.string.settings_bootstrap_layout_rootless);
        }
        return getString(R.string.settings_bootstrap_layout_roothide);
    }

    private ColorStateList controlTint() {
        return new ColorStateList(
                new int[][] {
                        new int[] {android.R.attr.state_checked},
                        new int[] {}
                },
                new int[] {ui.accent, ui.textSecondary});
    }

    private void showInstallBootstrapDialog(Device current, java.io.File root) {
        if (bootstrapBusy) return;
        boolean tvos = current == Device.TV;
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        ColorStateList tint = controlTint();
        android.widget.RadioGroup group = new android.widget.RadioGroup(this);
        group.setOrientation(android.widget.RadioGroup.VERTICAL);

        final int idRootHide = View.generateViewId();
        final int idRootless = View.generateViewId();

        android.widget.RadioButton rootHideBtn = new android.widget.RadioButton(this);
        rootHideBtn.setId(idRootHide);
        rootHideBtn.setText(tvos
                ? R.string.settings_bootstrap_layout_roothide
                : R.string.settings_bootstrap_layout_roothide_recommended);
        rootHideBtn.setTextColor(ui.textPrimary);
        rootHideBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        rootHideBtn.setButtonTintList(tint);
        rootHideBtn.setPadding(dp(8), dp(8), dp(4), dp(8));
        group.addView(rootHideBtn);

        if (!tvos) {
            android.widget.RadioButton rootlessBtn = new android.widget.RadioButton(this);
            rootlessBtn.setId(idRootless);
            rootlessBtn.setText(R.string.settings_bootstrap_layout_rootless_deprecated);
            rootlessBtn.setTextColor(ui.textPrimary);
            rootlessBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            rootlessBtn.setButtonTintList(tint);
            rootlessBtn.setPadding(dp(8), dp(8), dp(4), dp(8));
            group.addView(rootlessBtn);
        }
        group.check(idRootHide);
        content.addView(group);

        if (!tvos) {
            TextView rootlessWarning = ui.label(content,
                    getString(R.string.settings_bootstrap_rootless_warning), 12.5f, ui.warn);
            LinearLayout.LayoutParams warnLp = (LinearLayout.LayoutParams) rootlessWarning.getLayoutParams();
            warnLp.topMargin = dp(4);
            warnLp.leftMargin = dp(8);
            warnLp.rightMargin = dp(4);
            rootlessWarning.setLayoutParams(warnLp);
            rootlessWarning.setVisibility(View.GONE);
            group.setOnCheckedChangeListener((g, checkedId) ->
                    rootlessWarning.setVisibility(checkedId == idRootless ? View.VISIBLE : View.GONE));
        }

        final android.widget.CheckBox ownGoalBox;
        if (!tvos) {
            ownGoalBox = new android.widget.CheckBox(this);
            ownGoalBox.setText(R.string.settings_bootstrap_also_owngoal);
            ownGoalBox.setTextColor(ui.textPrimary);
            ownGoalBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
            ownGoalBox.setButtonTintList(tint);
            ownGoalBox.setChecked(true);
            ownGoalBox.setPadding(dp(8), dp(8), dp(4), dp(8));
            LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cbLp.topMargin = dp(10);
            content.addView(ownGoalBox, cbLp);
        } else {
            ownGoalBox = null;
        }

        Dialogs.builder(this)
                .setTitle(R.string.settings_bootstrap_install_title)
                .setMessage(tvos
                        ? R.string.settings_bootstrap_install_message_tv
                        : R.string.settings_bootstrap_install_message)
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_bootstrap_install_action, (dialog, which) -> {
                    String layout = (!tvos && group.getCheckedRadioButtonId() == idRootless)
                            ? DaemonClient.LAYOUT_ROOTLESS
                            : DaemonClient.LAYOUT_ROOTHIDE;
                    boolean alsoOwnGoal = ownGoalBox != null && ownGoalBox.isChecked();
                    launchBootstrapInstall(current, root, layout, alsoOwnGoal);
                })
                .show();
    }

    private void launchBootstrapInstall(Device current, java.io.File root, String layout, boolean alsoOwnGoal) {
        if (bootstrapBusy) return;
        bootstrapBusy = true;

        LinearLayout progressView = new LinearLayout(this);
        progressView.setOrientation(LinearLayout.VERTICAL);
        TextView statusLabel = ui.label(progressView,
                getString(R.string.settings_bootstrap_phase_preparing), 14, ui.textPrimary);
        android.widget.ProgressBar bar = ui.progress(progressView, dp(12));
        bar.setIndeterminate(true);
        TextView detailLabel = ui.label(progressView, "", 12, ui.textSecondary);
        detailLabel.setMaxLines(2);
        detailLabel.setEllipsize(TextUtils.TruncateAt.END);
        detailLabel.setVisibility(View.GONE);
        LinearLayout.LayoutParams detailLp = (LinearLayout.LayoutParams) detailLabel.getLayoutParams();
        detailLp.topMargin = dp(8);
        detailLabel.setLayoutParams(detailLp);

        Dialogs.Modal progress = Dialogs.builder(this)
                .setTitle(R.string.settings_bootstrap_install_title)
                .setView(progressView)
                .setCancelable(false)
                .show();
        activeBootstrapDialog = progress;

        new Thread(() -> {
            DaemonClient client = DaemonClient.forRoot(root);
            try {
                client.bootstrapStatus(DaemonClient.PROBE_TIMEOUT_MS);
            } catch (IOException unreachable) {
                runOnUiThread(() -> {
                    bootstrapBusy = false;
                    if (isFinishing() || isDestroyed()) return;
                    progress.dismiss();
                    showGuestNotRunningDialog(current);
                });
                return;
            }

            java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            Thread poller = new Thread(() -> {
                while (!done.get() && !Thread.currentThread().isInterrupted()) {
                    try {
                        DaemonClient.BootstrapStatus status = client.bootstrapStatus(DaemonClient.PROBE_TIMEOUT_MS);
                        runOnUiThread(() -> {
                            if (!isFinishing() && !isDestroyed() && progress.isShowing()) {
                                updateBootstrapProgressUi(status, statusLabel, detailLabel, bar);
                            }
                        });
                    } catch (IOException ignored) {
                    }
                    try {
                        Thread.sleep(300L);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }, "bootstrap-status-poll");
            poller.setDaemon(true);
            poller.start();

            DaemonClient.InstallResult result = null;
            IOException failure = null;
            try {
                result = client.installBootstrap(layout, alsoOwnGoal, null, status -> runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && progress.isShowing()) {
                        updateBootstrapProgressUi(status, statusLabel, detailLabel, bar);
                    }
                }));
            } catch (IOException e) {
                failure = e;
            } finally {
                done.set(true);
                poller.interrupt();
            }

            final DaemonClient.InstallResult finalResult = result;
            final IOException finalFailure = failure;
            runOnUiThread(() -> {
                bootstrapBusy = false;
                bootstrapLiveChecked = false;
                if (isFinishing() || isDestroyed()) return;
                progress.dismiss();
                render();
                if (finalResult != null) {
                    showBootstrapInstallSuccess(finalResult);
                } else if (finalFailure instanceof DaemonClient.RpcException
                        && ((DaemonClient.RpcException) finalFailure).isAlreadyInstalled()) {
                    Dialogs.builder(this)
                            .setTitle(R.string.settings_bootstrap_install_title)
                            .setMessage(R.string.settings_bootstrap_already_installed)
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                } else {
                    String reason = finalFailure != null && finalFailure.getMessage() != null
                            ? finalFailure.getMessage() : String.valueOf(finalFailure);
                    Dialogs.builder(this)
                            .setTitle(R.string.settings_bootstrap_install_failed_title)
                            .setMessage(getString(R.string.settings_bootstrap_install_failed, reason))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                }
            });
        }, "bootstrap-install").start();
    }

    private void updateBootstrapProgressUi(DaemonClient.BootstrapStatus status,
                                           TextView statusLabel, TextView detailLabel,
                                           android.widget.ProgressBar bar) {
        if (status == null) return;
        String detail = status.detail;
        switch (status.phase) {
            case "preparing":
                bar.setIndeterminate(true);
                statusLabel.setText(R.string.settings_bootstrap_phase_preparing);
                break;
            case "downloading":
                if (status.totalBytes > 0) {
                    bar.setIndeterminate(false);
                    int permille = (int) Math.max(0L, Math.min(1000L,
                            (status.downloadedBytes * 1000L) / status.totalBytes));
                    bar.setProgress(permille);
                    int pct = permille / 10;
                    String currentBytes = android.text.format.Formatter.formatShortFileSize(this, status.downloadedBytes);
                    String totalBytes = android.text.format.Formatter.formatShortFileSize(this, status.totalBytes);
                    statusLabel.setText(getString(R.string.settings_bootstrap_phase_downloading_progress,
                            currentBytes, totalBytes) + " (" + pct + "%)");
                } else {
                    bar.setIndeterminate(true);
                    statusLabel.setText(R.string.settings_bootstrap_phase_downloading);
                }
                break;
            case "extracting":
                bar.setIndeterminate(false);
                bar.setProgress(700);
                statusLabel.setText(R.string.settings_bootstrap_phase_extracting);
                break;
            case "installing":
                bar.setIndeterminate(false);
                bar.setProgress(850);
                statusLabel.setText(R.string.settings_bootstrap_phase_installing);
                break;
            case "firmware":
                bar.setIndeterminate(false);
                bar.setProgress(950);
                statusLabel.setText(R.string.settings_bootstrap_phase_firmware);
                break;
            case "packages":
                if (status.progressPermille >= 0) {
                    bar.setIndeterminate(false);
                    int permille = Math.max(0, Math.min(1000, status.progressPermille));
                    bar.setProgress(permille);
                    int pct = permille / 10;
                    statusLabel.setText(getString(R.string.settings_bootstrap_phase_packages) + " (" + pct + "%)");
                } else {
                    bar.setIndeterminate(true);
                    statusLabel.setText(R.string.settings_bootstrap_phase_packages);
                }
                break;
            default:
                break;
        }
        if (detail != null && !detail.isEmpty()) {
            detailLabel.setText(detail);
            detailLabel.setVisibility(View.VISIBLE);
        } else {
            detailLabel.setVisibility(View.GONE);
        }
    }

    private void showBootstrapInstallSuccess(DaemonClient.InstallResult result) {
        String rootPath = result.jbroot != null ? result.jbroot : "";
        StringBuilder message = new StringBuilder();
        if (result.version != null && !result.version.isEmpty()) {
            message.append(getString(R.string.settings_bootstrap_installed_summary, result.version, rootPath));
        } else {
            message.append(getString(R.string.settings_bootstrap_installed_summary_no_version, rootPath));
        }
        if (result.serviceStartWarning != null) {
            message.append("\n\n").append(getString(R.string.settings_bootstrap_service_warning));
        }
        if (result.packagesAttempted) {
            if (result.packagesError != null) {
                message.append("\n\n").append(getString(
                        R.string.settings_bootstrap_packages_failed, result.packagesError));
            } else if (result.packagesSkipped != null) {
                message.append("\n\n").append(getString(
                        R.string.settings_bootstrap_packages_skipped, result.packagesSkipped));
            } else if (!result.installedPackages.isEmpty()) {
                message.append("\n\n").append(getString(
                        R.string.settings_bootstrap_packages_installed,
                        TextUtils.join(", ", result.installedPackages)));
            }
        }
        Dialogs.builder(this)
                .setTitle(R.string.settings_bootstrap_installed_title)
                .setMessage(message.toString())
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void confirmUninstallBootstrap(Device current, java.io.File root) {
        if (bootstrapBusy) return;
        bootstrapBusy = true;
        new Thread(() -> {
            DaemonClient.BootstrapInfo live = null;
            IOException err = null;
            try {
                live = DaemonClient.forRoot(root).installedBootstrap(DaemonClient.DEFAULT_TIMEOUT_MS);
            } catch (IOException e) {
                err = e;
            }
            final DaemonClient.BootstrapInfo finalLive = live;
            final IOException finalErr = err;
            runOnUiThread(() -> {
                bootstrapBusy = false;
                if (isFinishing() || isDestroyed()) return;
                if (finalErr != null) {
                    showGuestNotRunningDialog(current);
                    return;
                }
                if (finalLive == null || !finalLive.installed || finalLive.roots.isEmpty()) {
                    bootstrapLiveChecked = false;
                    render();
                    Dialogs.builder(this)
                            .setTitle(R.string.settings_bootstrap_uninstall_title)
                            .setMessage(R.string.settings_bootstrap_uninstall_none)
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    return;
                }
                String rootsText = TextUtils.join("\n", finalLive.roots);
                Dialogs.Modal dialog = Dialogs.builder(this)
                        .setTitle(R.string.settings_bootstrap_uninstall_title)
                        .setMessage(getString(R.string.settings_bootstrap_uninstall_confirm, rootsText))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setNeutralButton(R.string.settings_bootstrap_uninstall_only, (d, which) ->
                                performBootstrapUninstall(current, root, finalLive.roots, false))
                        .setPositiveButton(R.string.settings_bootstrap_uninstall_restart, (d, which) ->
                                performBootstrapUninstall(current, root, finalLive.roots, true))
                        .show();
                Dialogs.danger(dialog);
            });
        }, "bootstrap-inspect").start();
    }

    private void performBootstrapUninstall(Device current, java.io.File root,
                                           List<String> roots, boolean reboot) {
        if (bootstrapBusy) return;
        bootstrapBusy = true;
        Dialogs.Modal progress = Dialogs.builder(this)
                .setTitle(R.string.settings_bootstrap_uninstall_title)
                .setMessage(R.string.settings_bootstrap_uninstalling)
                .setCancelable(false)
                .show();
        activeBootstrapDialog = progress;
        new Thread(() -> {
            IOException failure = null;
            try {
                DaemonClient.forRoot(root).uninstallBootstrap(roots, reboot);
            } catch (IOException e) {
                failure = e;
            }
            final IOException finalFailure = failure;
            runOnUiThread(() -> {
                bootstrapBusy = false;
                bootstrapLiveChecked = false;
                if (isFinishing() || isDestroyed()) return;
                progress.dismiss();
                if (finalFailure == null) {
                    getSharedPreferences("panel", MODE_PRIVATE).edit()
                            .putBoolean(DaemonClient.TWEAKS_ENABLED + current.model, false).apply();
                    render();
                    Dialogs.builder(this)
                            .setTitle(R.string.settings_bootstrap_uninstall_title)
                            .setMessage(reboot
                                    ? R.string.settings_bootstrap_uninstalled_restarting
                                    : R.string.settings_bootstrap_uninstalled)
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                } else {
                    render();
                    String reason = finalFailure.getMessage() != null
                            ? finalFailure.getMessage() : String.valueOf(finalFailure);
                    Dialogs.builder(this)
                            .setTitle(R.string.settings_bootstrap_uninstall_title)
                            .setMessage(getString(R.string.settings_bootstrap_uninstall_failed, reason))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                }
            });
        }, "bootstrap-uninstall").start();
    }

    private void confirmDeleteLegacyBootstrap(Device current, java.io.File root) {
        if (bootstrapBusy) return;
        Dialogs.Modal dialog = Dialogs.builder(this)
                .setTitle(R.string.settings_bootstrap_legacy_title)
                .setMessage(R.string.settings_bootstrap_legacy_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_bootstrap_legacy_delete, (d, which) -> {
                    bootstrapBusy = true;
                    Dialogs.Modal progress = Dialogs.builder(this)
                            .setTitle(R.string.settings_bootstrap_legacy_title)
                            .setMessage(R.string.settings_bootstrap_legacy_deleting)
                            .setCancelable(false)
                            .show();
                    activeBootstrapDialog = progress;
                    new Thread(() -> {
                        boolean deleted = DaemonClient.deleteLegacyBootstrap(root);
                        runOnUiThread(() -> {
                            bootstrapBusy = false;
                            bootstrapLiveChecked = false;
                            if (isFinishing() || isDestroyed()) return;
                            progress.dismiss();
                            if (deleted) {
                                getSharedPreferences("panel", MODE_PRIVATE).edit()
                                        .putBoolean(DaemonClient.TWEAKS_ENABLED + current.model, false).apply();
                                render();
                            } else {
                                Dialogs.builder(this)
                                        .setTitle(R.string.settings_bootstrap_legacy_title)
                                        .setMessage(R.string.settings_bootstrap_legacy_failed)
                                        .setPositiveButton(android.R.string.ok, null)
                                        .show();
                            }
                        });
                    }, "bootstrap-legacy-clean").start();
                })
                .show();
        Dialogs.danger(dialog);
    }

    private void showGuestNotRunningDialog(Device current) {
        Dialogs.builder(this)
                .setTitle(R.string.settings_bootstrap_not_running_title)
                .setMessage(current.words(getString(R.string.settings_bootstrap_not_running_message)))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void display() {
        title.setText(R.string.settings_cat_display);
        // Appearance belongs to this page, as in iOS/HyperOS: the rest of the page changes
        // iDroid's rendering, while these three choices only repaint the Android UI.
        LinearLayout appearance = group(getString(R.string.settings_appearance));
        themePicker(appearance);
        if (Build.VERSION.SDK_INT >= 31) {
            ui.switchRow(appearance, getString(R.string.settings_color_style),
                    getString(R.string.settings_color_style_detail),
                    ThemePrefs.monet(this),
                    (button, checked) -> {
                        if (ThemePrefs.monet(this) == checked) return;
                        ThemePrefs.setMonet(this, checked);
                        recreate();
                    });
        }
        Device current = Device.current(this);
        TextView phoneZoomDetail = null;
        PhoneDisplay phoneDisplay = null;
        LinearLayout g;
        if (Device.current(this) == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences(PhoneDisplay.PREFS, MODE_PRIVATE);
            PhoneDisplay display = Device.phoneDisplay(this, prefs.getInt(PhoneDisplay.WIDTH, 390),
                    prefs.getInt(PhoneDisplay.SCALE, 3));
            phoneDisplay = display;
            LinearLayout screen = group(getString(R.string.phone_display));
            phoneZoomDetail = row(screen, getString(R.string.phone_zoom), pointsLabel(display.requestedWidth, display),
                    v -> chooseDisplay(prefs, display, true));
            row(screen, getString(R.string.phone_quality), qualityLabel(display),
                    v -> chooseDisplay(prefs, display, false));
            ui.switchRow(screen, getString(R.string.phone_immersive),
                    getString(R.string.phone_immersive_detail),
                    prefs.getBoolean(PhoneDisplay.IMMERSIVE, false),
                    (button, checked) -> {
                        prefs.edit().putBoolean(PhoneDisplay.IMMERSIVE, checked).apply();
                        hint = getString(R.string.phone_next_boot);
                        render();
                    });
            // The default is worth knowing only while these still are; a choice just made says what it takes.
            ui.footer(screen, hint != null ? hint : getString(R.string.display_next_boot));
            ui.switchRow(group(null), getString(R.string.phone_pixel_perfect),
                    getString(R.string.phone_pixel_perfect_detail),
                    prefs.getBoolean(PhoneDisplay.PIXEL_PERFECT, false),
                    (button, checked) -> prefs.edit().putBoolean(PhoneDisplay.PIXEL_PERFECT, checked).apply());
            android.content.SharedPreferences panelPrefs = getSharedPreferences("panel", MODE_PRIVATE);
            String islandLabel = getString(R.string.settings_dynamic_island);
            String[] islands = {getString(R.string.settings_dynamic_island_off),
                    getString(R.string.settings_dynamic_island_activities),
                    getString(R.string.settings_dynamic_island_always)};
            String[] islandModes = {"off", "activities", "always"};
            int islandNow = Math.max(0, java.util.Arrays.asList(islandModes)
                    .indexOf(panelPrefs.getString(Kernel.DYNAMIC_ISLAND, "off")));
            LinearLayout islandGroup = group(null);
            row(islandGroup, islandLabel, islands[islandNow], v -> {
                ui.choose(islandLabel, islands, islandNow, which -> {
                    if (which == islandNow) return;
                    panelPrefs.edit().putString(Kernel.DYNAMIC_ISLAND, islandModes[which]).apply();
                    render();
                });
            });
            ui.footer(islandGroup, getString(R.string.settings_dynamic_island_detail));
            ui.switchRow(group(null), getString(R.string.settings_lock_screen),
                    getString(R.string.settings_lock_screen_detail),
                    panelPrefs.getBoolean(LockScreen.LOCK_PREF, false),
                    (button, checked) -> panelPrefs.edit()
                            .putBoolean(LockScreen.LOCK_PREF, checked).apply());
        }
        g = group(getString(R.string.panel_brightness));
        android.widget.SeekBar brightness = new android.widget.SeekBar(this);
        android.widget.Switch follow = WindowBrightness.controls(this, null, brightness);
        follow.setText(null);
        LinearLayout brightnessBlock = new LinearLayout(this);
        brightnessBlock.setOrientation(LinearLayout.VERTICAL);
        brightnessBlock.addView(ui.createRow(getString(R.string.panel_brightness_follow), null, follow, dp(10), dp(16), null));
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bar.leftMargin = bar.rightMargin = dp(16);
        bar.bottomMargin = dp(12);
        brightnessBlock.addView(brightness, bar);
        ui.addGroupItem(g, brightnessBlock);
        if (current == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.panel_guest), getString(R.string.panel_guest_detail),
                    prefs.getBoolean(WindowBrightness.GUEST, false),
                    (button, checked) -> {
                        prefs.edit().putBoolean(WindowBrightness.GUEST, checked).apply();
                        MainActivity.refreshBrightnessFromPrefs();
                    });
        }
        Gpu.RefreshMode refresh = Gpu.RefreshMode.current(this);
        LinearLayout rate = group(null);
        if (current == Device.MAC) {
            boolean desktopOverride = MacDesktopPrefs.load(this).enabled;
            Device.MacOrientation macOrientation = Device.MacOrientation.current(this);
            boolean portrait = macOrientation == Device.MacOrientation.PORTRAIT;
            TextView orientDetailView = ui.row(rate, getString(R.string.settings_mac_orientation),
                    desktopOverride ? getString(R.string.settings_mac_resolution_desktop_override)
                            : getString(macOrientation.label),
                    desktopOverride ? null : v -> chooseMacOrientation(macOrientation));
            if (desktopOverride && orientDetailView != null) {
                LinearLayout rowView = (LinearLayout) orientDetailView.getParent().getParent();
                rowView.setAlpha(0.55f);
                if (rowView.getChildCount() > 1) rowView.getChildAt(1).setVisibility(View.GONE);
            }
            Device.MacResolutionCap cap = Device.MacResolutionCap.current(this);
            int[] dm = Device.macLocalDisplayMetrics(this);
            int[] geom = MacDesktop.resolveLocalGeometry(cap.maxWidth, dm[0], dm[1], dm[2], portrait);
            String dims = geom[0] + "\u00d7" + geom[1];
            String detail = desktopOverride
                    ? getString(R.string.settings_mac_resolution_desktop_override)
                    : cap == Device.MacResolutionCap.AUTO
                            ? getString(R.string.settings_mac_resolution_auto_detail, dims) : dims;
            TextView detailView = ui.row(rate, getString(R.string.settings_mac_resolution), detail,
                    R.string.settings_mac_resolution_help,
                    desktopOverride ? null : v -> chooseMacResolution(cap, dm, portrait));
            if (desktopOverride && detailView != null) {
                LinearLayout rowView = (LinearLayout) detailView.getParent().getParent();
                rowView.setAlpha(0.55f);
                if (rowView.getChildCount() > 1) rowView.getChildAt(1).setVisibility(View.GONE);
            }
        }
        ui.row(rate, getString(R.string.settings_refresh), getString(refresh.detail),
                R.string.settings_refresh_help, v -> chooseRefreshMode(refresh));
        ui.footer(rate, Device.current(this).words(getString(R.string.display_next_boot)));
        if (Gpu.cpuChosen(this)) {
            // Chosen in the guide, where the GPU could not draw for iOS: turned off from here.
            final TextView zoomDetail = phoneZoomDetail;
            final PhoneDisplay zoomDisplay = phoneDisplay;
            LinearLayout cpu = group(null);
            ui.switchRow(cpu, getString(R.string.settings_cpu_rendering),
                    Device.current(this).words(getString(R.string.settings_cpu_rendering_detail)).toString(), true,
                    (button, checked) -> {
                        Gpu.chooseCpu(this, checked);
                        if (zoomDetail != null && zoomDisplay != null) {
                            zoomDetail.setText(pointsLabel(zoomDisplay.requestedWidth, zoomDisplay));
                        }
                    });
            // What it takes on an iPhone: 2x (Kernel.boot) and Reduce Transparency
            // (Locales.reduceTransparency); the quality row above stays the GPU's.
            ui.footer(cpu, Device.current(this) == Device.PHONE ? getString(R.string.settings_cpu_rendering_lighter)
                    : Device.current(this).words(getString(R.string.display_next_boot)));
        }
        g = group(null);
        ui.switchRow(g, getString(R.string.settings_performance),
                getString(R.string.settings_performance_detail), PerformanceOverlay.enabled(this),
                (button, checked) -> PerformanceOverlay.setEnabled(this, checked));
        if (Gpu.carriesBundledDriver(this)) {
            List<Gpu.DriverMode> modes = Gpu.driverModes(this);
            Gpu.DriverMode driver = Gpu.DriverMode.current(this);
            if (!modes.contains(driver)) driver = Gpu.DriverMode.AUTO;
            Gpu.TurnipMode mode = Gpu.TurnipMode.current(this);
            LinearLayout gpu = group(getString(R.string.settings_advanced_graphics));
            final Gpu.DriverMode shown = driver;
            row(gpu, getString(R.string.settings_gpu_driver), getString(shown.label),
                    v -> chooseDriverMode(shown));
            if (Gpu.carriesTurnip(this))
                ui.row(gpu, getString(R.string.settings_turnip_mode),
                        getString(R.string.settings_turnip_detail, getString(mode.label)),
                        R.string.settings_turnip_help, v -> chooseTurnipMode(mode));
            ui.footer(gpu, Device.current(this).words(getString(R.string.display_next_boot)));
        }
    }

    private void controls() {
        title.setText(R.string.settings_cat_controls);
        Device current = Device.current(this);
        LinearLayout g = current == Device.MAC ? null : group(null);
        if (current == Device.PHONE) {
            row(g, getString(R.string.nav_title), getString(R.string.nav_detail), v -> {
                startActivity(new android.content.Intent(this, MainActivity.class)
                        .setAction(GuestQuickActions.ACTION)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            });
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.nav_button), getString(R.string.nav_button_detail),
                    prefs.getBoolean(QuickButton.ENABLED, false),
                    (button, checked) -> prefs.edit().putBoolean(QuickButton.ENABLED, checked).apply());
        }
        if (current == Device.PHONE && Device.WATCH.installed(this)) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.companion_alarms),
                    getString(R.string.companion_alarms_detail),
                    prefs.getBoolean(NativeAlarms.ENABLED, false),
                    (button, checked) -> prefs.edit().putBoolean(NativeAlarms.ENABLED, checked).apply());
        }
        if (current == Device.PHONE && MainActivity.hasPip(this)) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            if (Device.WATCH.installed(this)) {
                ui.switchRow(g, getString(R.string.companion_auto_float),
                        getString(R.string.companion_auto_float_detail),
                        prefs.getBoolean(WatchActivity.AUTO_FLOAT, false),
                        (button, checked) -> prefs.edit().putBoolean(WatchActivity.AUTO_FLOAT, checked).apply());
            }
            boolean on = prefs.getBoolean(MainActivity.PIP, false);
            ui.switchRow(g, getString(R.string.settings_pip),
                    getString(on ? R.string.settings_pip_on : R.string.settings_pip_off, current.words(current.kind)), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.PIP, checked).apply();
                        button.post(this::render);  // (not inside the switch's own callback)
                    });
        }
        if (current == Device.PHONE && android.os.Build.VERSION.SDK_INT >= 30) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(MainActivity.NAV_BAR, false);
            ui.switchRow(g, getString(R.string.settings_nav_bar),
                    getString(on ? R.string.settings_nav_bar_on : R.string.settings_nav_bar_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.NAV_BAR, checked).apply();
                        button.post(this::render);
                    });
            boolean room = prefs.getBoolean(MainActivity.STATUS_ROOM, false);
            ui.switchRow(g, getString(R.string.settings_status_room),
                    getString(room ? R.string.settings_status_room_on : R.string.settings_status_room_off), room,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.STATUS_ROOM, checked).apply();
                        button.post(this::render);
                    });
            if (!on) {
                boolean bottomRoom = prefs.getBoolean(MainActivity.BOTTOM_ROOM, false);
                ui.switchRow(g, getString(R.string.settings_bottom_room),
                        getString(bottomRoom ? R.string.settings_bottom_room_on : R.string.settings_bottom_room_off),
                        bottomRoom, (button, checked) -> {
                            prefs.edit().putBoolean(MainActivity.BOTTOM_ROOM, checked).apply();
                            button.post(this::render);
                        });
            }
        }
        if (current == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean rightHome = prefs.getBoolean(MainActivity.RIGHT_EDGE_HOME, true);
            ui.switchRow(g, getString(R.string.settings_right_edge_home),
                    getString(rightHome ? R.string.settings_right_edge_home_on : R.string.settings_right_edge_home_off),
                    rightHome, (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.RIGHT_EDGE_HOME, checked).apply();
                        button.post(this::render);
                    });
            boolean pinScreen = prefs.getBoolean(MainActivity.PIN_SCREEN, false);
            ui.switchRow(g, getString(R.string.settings_pin_screen),
                    getString(pinScreen ? R.string.settings_pin_screen_on : R.string.settings_pin_screen_off),
                    pinScreen, (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.PIN_SCREEN, checked).apply();
                        button.post(this::render);
                    });
        }
        if (current == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.stop_on_remove), getString(R.string.stop_on_remove_detail),
                    prefs.getBoolean(BackgroundService.STOP_ON_REMOVE, false),
                    (button, checked) -> prefs.edit().putBoolean(BackgroundService.STOP_ON_REMOVE, checked).apply());
        }
        if (current == Device.PAD) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(PanelView.PAD_ZOOM, true);
            padZoomShown = on;
            ui.switchRow(g, getString(R.string.settings_pad_zoom),
                    getString(on ? R.string.settings_pad_zoom_on : R.string.settings_pad_zoom_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(PanelView.PAD_ZOOM, checked).apply();
                        button.post(this::render);  // refresh the explanation (not inside the switch's own callback)
                    });
        }
        if (current == Device.MAC) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            LinearLayout input = group(null);
            macTouchDetail = row(input, getString(R.string.settings_mac_touch),
                    getString(MacTouchMode.get(prefs).label), v -> MacTouchMode.choose(ui, prefs));
            boolean kbButton = prefs.getBoolean(MacControls.PREF_KEYBOARD_BUTTON, true);
            ui.switchRow(input, getString(R.string.settings_mac_keyboard_button),
                    getString(R.string.settings_mac_keyboard_button_detail), kbButton,
                    (button, checked) -> prefs.edit().putBoolean(MacControls.PREF_KEYBOARD_BUTTON, checked).apply());
            boolean topHandle = prefs.getBoolean(MacControls.PREF_TOP_HANDLE, true);
            ui.switchRow(input, getString(R.string.settings_mac_top_handle),
                    getString(R.string.settings_mac_top_handle_detail), topHandle,
                    (button, checked) -> prefs.edit().putBoolean(MacControls.PREF_TOP_HANDLE, checked).apply());
            boolean capture = KeyboardCapture.enabled(this);
            shownCapture = KeyboardCapture.status(this);
            ui.switchRow(input, getString(R.string.settings_mac_capture_keys),
                    getString(!capture ? R.string.settings_mac_capture_keys_off
                            : KeyboardCapture.ready(this) ? R.string.settings_mac_capture_keys_on
                            : R.string.settings_mac_capture_keys_needs_bridge), capture,
                    (button, checked) -> {
                        KeyboardCapture.setEnabled(this, checked);
                        button.post(this::render);
                    });
            // On a Mac the bridge is the keyboard's: its home is here, beside what it enables.
            ui.row(input, getString(R.string.settings_privilege), keyboardPrivilegeStatusText(),
                    R.string.settings_privilege_help, v -> choosePrivilegeMode());
            ui.footer(input, getString(R.string.settings_mac_mouse_detail) + "\n" +
                    getString(R.string.settings_mac_touch_external));
        }
    }

    private void apps() {
        title.setText(R.string.settings_cat_apps);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        if (current == Device.MAC) {
            row(g, getString(R.string.mac_dmg), getString(R.string.mac_dmg_detail),
                    v -> MacApps.choose(this));
            row(g, getString(R.string.files_mac_downloads), getString(R.string.mac_downloads_detail),
                    v -> MacApps.downloads(this));
            return;
        }
        row(g, getString(R.string.ipa_pick), getString(R.string.ipa_pick_detail, current.system),
                v -> InstallActivity.pick(this));
        row(g, getString(R.string.ipa_history), getString(R.string.ipa_history_detail),
                v -> { Installer.recover(this); InstallHistory.show(this); });
        if (current.ios()) {
            row(g, getString(R.string.share_install), getString(current == Device.PAD ? R.string.share_detail_pad : R.string.share_detail),
                    v -> Installer.manageHelper(this, current));
            if (current == Device.PHONE)
                row(g, getString(R.string.clip_title), getString(R.string.clip_detail), v -> GuestClipboard.menu(this));
            row(g, getString(R.string.folder_title), getString(R.string.folder_detail),
                    v -> AndroidFolder.choose(this, current));
        }
    }

    private void hardware() {
        title.setText(R.string.settings_cat_hardware);
        Device current = Device.current(this);
        android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
        LinearLayout g = current.ios() ? group(null) : null;
        if (current == Device.PHONE) {
            ui.switchRow(g, getString(R.string.settings_camera), getString(R.string.settings_camera_detail),
                    prefs.getBoolean(CameraLink.ENABLED, true),
                    (button, checked) -> prefs.edit().putBoolean(CameraLink.ENABLED, checked).apply());
            if (prefs.getBoolean(CameraLink.HAS_WIDE, false))
                ui.switchRow(g, getString(R.string.camera_wide), getString(R.string.camera_wide_detail),
                        prefs.getBoolean(CameraLink.PREFER_WIDE, false),
                        (button, checked) -> prefs.edit().putBoolean(CameraLink.PREFER_WIDE, checked).apply());
            boolean optedIn = MicLink.optedIn(this);
            micEnabled = MicLink.enabled(this);
            ui.switchRow(g, getString(R.string.mic_input),
                    getString(!optedIn ? R.string.mic_disabled :
                            micEnabled ? R.string.mic_enabled : R.string.mic_revoked), optedIn,
                    (button, checked) -> {
                        MicLink.toggle(this, checked);
                        button.post(this::render);
                    });
            boolean on = prefs.getBoolean(MainActivity.AUDIO_EFFECTS, false);
            ui.switchRow(g, getString(R.string.settings_audio_effects),
                    getString(on ? R.string.settings_audio_effects_on
                            : R.string.settings_audio_effects_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.AUDIO_EFFECTS, checked).apply();
                        BackgroundService.audioSettingsChanged();
                        button.post(this::render);
                    });
        }
        if (current.ios()) {
            ui.switchRow(g, getString(R.string.settings_background_audio),
                    getString(R.string.settings_background_audio_detail),
                    prefs.getBoolean(BackgroundService.BACKGROUND_AUDIO, false),
                    (button, checked) -> {
                        prefs.edit().putBoolean(BackgroundService.BACKGROUND_AUDIO, checked).apply();
                        BackgroundService.audioSettingsChanged();
                    });
            LinearLayout priv = group(null);
            ui.row(priv, getString(R.string.settings_privilege), privilegeStatusText(),
                    R.string.settings_privilege_help, v -> choosePrivilegeMode());
        }
        g = group(null);
        if (current.ios() || current == Device.MAC)
            locationDetail = row(g, getString(R.string.location_access), getString(locationSummary()),
                    v -> appPermissions());
        cellularGranted = CellularLink.granted(this);
        if (CellularLink.supported(this)) {
            boolean optedIn = CellularLink.optedIn(this);
            ui.switchRow(g, getString(R.string.cellular_status),
                    getString(optedIn && !cellularGranted ? R.string.cellular_status_revoked
                            : R.string.cellular_status_detail), optedIn,
                    (button, checked) -> {
                        CellularLink.toggle(this, checked);
                        button.post(this::render);
                    });
        }
        callBridgeGranted = CallLink.granted(this);
        defaultDialerActive = CallLink.isDefaultDialer(this);
        if (CallLink.supported(this)) {
            boolean optedIn = CallLink.optedIn(this);
            ui.switchRow(g, getString(R.string.call_bridge),
                    getString(optedIn && !callBridgeGranted ? R.string.call_bridge_revoked
                            : R.string.call_bridge_detail), optedIn,
                    (button, checked) -> {
                        CallLink.toggle(this, checked);
                        button.post(this::render);
                    });
            row(g, getString(R.string.call_default_dialer),
                    getString(defaultDialerActive ? R.string.call_default_dialer_on
                            : R.string.call_default_dialer_off),
                    v -> CallLink.requestDefaultDialer(this));
        }
        if (Build.VERSION.SDK_INT >= 37) {
            lanDetail = row(g, getString(R.string.net_lan), getString(lanSummary()), v -> manageLan());
        }
        shownBattery = Setup.batteryUnrestricted(this);
        batteryDetail = ui.row(g, getString(R.string.battery_item), batteryDetailText(),
                R.string.battery_help, v -> Setup.requestBatteryUnrestricted(this));
    }

    private int batterySummary() {
        return Setup.batteryUnrestricted(this) ? R.string.battery_off : R.string.battery_on;
    }

    private String batteryDetailText() {
        return Device.current(this).words(getString(batterySummary())).toString();
    }

    private void language() {
        title.setText(R.string.settings_language);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_language_app), AppLanguage.summary(this), v -> chooseLanguage());
        if (current.ios())
            row(g, getString(R.string.settings_language_guest), AppLanguage.guestSummary(this), v -> chooseGuestLanguage());
        ui.footer(g, getString(current.ios() ? R.string.settings_language_guest_note : R.string.settings_language_note));
    }

    private void support() {
        title.setText(R.string.settings_cat_support);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_feedback), getString(R.string.settings_feedback_detail), v -> feedback());
        logsDetail = ui.row(g, getString(R.string.settings_logs), getString(R.string.settings_logs_detail),
                R.string.settings_logs_help, v -> shareLogs());
        row(g, getString(R.string.logs_text), getString(R.string.logs_text_detail), v -> previewLogs());
        if (collecting || logsFinished) applyLogsResult(logsDetail);
        g = group(getString(R.string.settings_developer_diagnostics));
        if (current.ios()) {
            row(g, getString(R.string.net_check), getString(R.string.net_check_detail),
                    v -> NetworkCheck.show(this, current));
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            String key = IconCache.REBUILD + current.model;
            rebuildIcons = ui.switchRow(g, getString(R.string.rebuild_icons), getString(R.string.rebuild_icons_detail),
                    prefs.getBoolean(key, false),
                    (button, checked) -> prefs.edit().putBoolean(key, checked).apply());
            if (current.installed(this)) {
                row(g, getString(R.string.repair_perms), getString(R.string.repair_perms_detail),
                        v -> confirmRepairPermissions(current));
            }
        }
        row(g, getString(R.string.diag_title), null, v -> diagnostics.show(this));
        row(g, getString(R.string.exit_title), getString(R.string.exit_detail), v -> ExitReport.preview(this));
        if (Device.current(this).ios())
            row(g, getString(R.string.crashes_title), getString(R.string.crashes_detail), v -> showCrashes());
    }

    private void chooseLanguage() {
        String[] labels = AppLanguage.labels(this);
        ui.choose(getString(R.string.settings_language), labels, AppLanguage.selected(this), which -> {
            AppLanguage.save(this, AppLanguage.TAGS[which]);
            IosFiles.rootsChanged(this);
            recreate();
        });
    }

    private void chooseGuestLanguage() {
        String[] labels = AppLanguage.guestLabels(this);
        ui.choose(getString(R.string.settings_language_guest), labels, AppLanguage.guestSelected(this), which -> {
            AppLanguage.saveGuest(this, AppLanguage.TAGS[which]);
            render();
        });
    }

    private String privilegeModeLabel(HostPrivilege.Mode mode) {
        switch (mode) {
            case OFF: return getString(R.string.settings_priv_mode_off);
            case SHIZUKU: return getString(R.string.settings_priv_mode_shizuku);
            case ROOT: return getString(R.string.settings_priv_mode_root);
            default: return getString(R.string.settings_priv_mode_auto);
        }
    }

    // On a Mac the bridge serves the keyboard alone: its state is the keyboard's backend.
    private String keyboardPrivilegeStatusText() {
        switch (KeyboardCapture.status(this)) {
            case OFF: return getString(R.string.settings_priv_status_off);
            case ROOT: return getString(R.string.settings_priv_status_root);
            case SHIZUKU:
                return getString(HostPrivilege.shizukuUid() == 0 ? R.string.settings_priv_status_shizuku_root
                        : R.string.settings_priv_status_shizuku_adb);
            default:
                return getString(R.string.settings_priv_status_waiting,
                        privilegeModeLabel(HostPrivilege.getMode(this)));
        }
    }

    private String privilegeStatusText() {
        HostPrivilege.Mode mode = HostPrivilege.getMode(this);
        if (mode == HostPrivilege.Mode.OFF) return getString(R.string.settings_priv_status_off);
        switch (HostPrivilege.activeTier()) {
            case DIRECT_ROOT:
                return getString(R.string.settings_priv_status_root);
            case SHIZUKU_ROOT:
                return getString(R.string.settings_priv_status_shizuku_root);
            case SHIZUKU_ADB:
                return getString(R.string.settings_priv_status_shizuku_adb);
            default:
                return getString(R.string.settings_priv_status_waiting, privilegeModeLabel(mode));
        }
    }

    private void choosePrivilegeMode() {
        HostPrivilege.Mode[] modes = {
                HostPrivilege.Mode.OFF,
                HostPrivilege.Mode.AUTO,
                HostPrivilege.Mode.SHIZUKU,
                HostPrivilege.Mode.ROOT
        };
        String[] labels = new String[modes.length];
        HostPrivilege.Mode cur = HostPrivilege.getMode(this);
        int selected = 1;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = privilegeModeLabel(modes[i]);
            if (modes[i] == cur) selected = i;
        }
        ui.choose(getString(R.string.settings_privilege), labels, selected, which -> {
            KeyboardCapture.bridgeChosen(this);
            HostPrivilege.setMode(this, modes[which], true);
            render();
        });
    }

    /** Inline three-way theme control: System, Light, Dark. */
    private void themePicker(LinearLayout card) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(14));
        box.setTag("setting:" + getString(R.string.settings_theme));
        TextView themeHeader = ui.label(box, getString(R.string.settings_theme), 16, ui.textPrimary);
        themeHeader.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));

        String[] labels = {
                getString(R.string.theme_system),
                getString(R.string.theme_light),
                getString(R.string.theme_dark)
        };
        final int current = ThemePrefs.mode(this);

        android.widget.FrameLayout segments = new android.widget.FrameLayout(this);
        segments.setClipToOutline(true);
        GradientDrawable track = new GradientDrawable();
        track.setColor(ui.bg);
        track.setCornerRadius(dp(20));
        segments.setBackground(track);

        View thumb = new View(this);
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(dp(17));
        pill.setColor(ui.accent);
        thumb.setBackground(pill);
        android.widget.FrameLayout.LayoutParams thumbParams =
                new android.widget.FrameLayout.LayoutParams(dp(100), dp(34), Gravity.START | Gravity.CENTER_VERTICAL);
        segments.addView(thumb, thumbParams);

        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        labelRow.setElevation(dp(1));
        TextView[] items = new TextView[labels.length];
        int rippleColor = (ui.textPrimary & 0x00FFFFFF) | 0x1F000000;

        for (int i = 0; i < labels.length; i++) {
            final int mode = i;
            TextView item = new TextView(this);
            item.setText(labels[i]);
            item.setGravity(Gravity.CENTER);
            item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            item.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            item.setContentDescription(labels[i]);
            item.setTextColor(i == current ? ui.onAccent : ui.textSecondary);
            android.graphics.drawable.RippleDrawable ripple = new android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf(rippleColor), null,
                    new android.graphics.drawable.ColorDrawable(Color.WHITE));
            item.setBackground(ripple);
            item.setPadding(dp(6), dp(8), dp(6), dp(8));
            item.setMinimumHeight(dp(34));
            item.setOnClickListener(v -> {
                if (ThemePrefs.mode(this) == mode || !thumb.isEnabled()) return;
                thumb.setEnabled(false);
                animateThemeThumb(thumb, items[mode]);
                animateThemeText(items, mode);
                ThemePrefs.setMode(this, mode);
                // Let the thumb finish sliding before the activity is rebuilt with the new
                // resources; the stored mode is applied by attachBaseContext on recreate.
                segments.postDelayed(this::recreate, 170);
            });
            items[i] = item;

            LinearLayout.LayoutParams itemParams =
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            itemParams.gravity = Gravity.CENTER_VERTICAL;
            itemParams.leftMargin = i == 0 ? 0 : dp(2);
            itemParams.rightMargin = i == labels.length - 1 ? 0 : dp(2);
            labelRow.addView(item, itemParams);
        }
        segments.addView(labelRow, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL));

        segments.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                if (current < 0 || current >= items.length) {
                    segments.removeOnLayoutChangeListener(this);
                    return;
                }
                View selected = items[current];
                if (selected.getWidth() > 0 && selected.getHeight() > 0) {
                    segments.removeOnLayoutChangeListener(this);
                    int innerHeight = labelRow.getHeight()
                            - labelRow.getPaddingTop() - labelRow.getPaddingBottom();
                    android.view.ViewGroup.LayoutParams lp = thumb.getLayoutParams();
                    lp.width = selected.getWidth();
                    lp.height = Math.max(selected.getHeight(), innerHeight);
                    pill.setCornerRadius(lp.height / 2f);
                    track.setCornerRadius(segments.getHeight() / 2f);
                    thumb.setLayoutParams(lp);
                    thumb.setX(selected.getLeft());
                }
            }
        });

        segments.setMinimumHeight(dp(40));
        LinearLayout.LayoutParams trackParams =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        trackParams.topMargin = dp(12);
        box.addView(segments, trackParams);
        ui.addGroupItem(card, box);
    }

    private void animateThemeThumb(View thumb, View target) {
        thumb.animate().cancel();
        thumb.animate()
                .x(target.getLeft())
                .setDuration(160)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.2f))
                .start();
        android.view.ViewGroup.LayoutParams lp = thumb.getLayoutParams();
        View row = target.getParent() instanceof View ? (View) target.getParent() : null;
        int fullHeight = row != null
                ? row.getHeight() - row.getPaddingTop() - row.getPaddingBottom()
                : target.getHeight();
        int targetHeight = Math.max(target.getHeight(), fullHeight);
        if (lp.width != target.getWidth() || lp.height != targetHeight) {
            lp.width = target.getWidth();
            lp.height = targetHeight;
            thumb.setLayoutParams(lp);
        }
    }

    private void animateThemeText(TextView[] items, int selected) {
        for (int i = 0; i < items.length; i++) {
            final TextView item = items[i];
            int target = i == selected ? ui.onAccent : ui.textSecondary;
            android.animation.ValueAnimator color = android.animation.ValueAnimator.ofArgb(
                    item.getCurrentTextColor(), target);
            color.setDuration(130);
            color.addUpdateListener(animator ->
                    item.setTextColor((Integer) animator.getAnimatedValue()));
            color.start();
        }
    }

    private void chooseMacOrientation(Device.MacOrientation current) {
        Device.MacOrientation[] orientations = Device.MacOrientation.values();
        String[] labels = new String[orientations.length];
        for (int i = 0; i < orientations.length; i++) labels[i] = getString(orientations[i].label);
        ui.choose(getString(R.string.settings_mac_orientation), labels, current.ordinal(), which -> {
            orientations[which].save(this);
            render();
        });
    }

    private void chooseMacResolution(Device.MacResolutionCap current, int[] dm, boolean portrait) {
        Device.MacResolutionCap[] all = Device.MacResolutionCap.values();
        int[] allCaps = new int[all.length];
        for (int i = 0; i < all.length; i++) allCaps[i] = all[i].maxWidth;
        int[] choiceCaps = MacDesktop.localResolutionChoiceCaps(allCaps, dm[0], dm[1], dm[2]);
        String[] labels = new String[choiceCaps.length];
        for (int i = 0; i < choiceCaps.length; i++) {
            int[] g = MacDesktop.resolveLocalGeometry(choiceCaps[i], dm[0], dm[1], dm[2], portrait);
            String dims = g[0] + "\u00d7" + g[1];
            labels[i] = choiceCaps[i] == 0
                    ? getString(R.string.settings_mac_resolution_auto_detail, dims) : dims;
        }
        int checked = MacDesktop.selectedLocalResolutionIndex(choiceCaps, current.maxWidth, dm[0], dm[1], dm[2]);
        ui.choose(getString(R.string.settings_mac_resolution), labels, checked, which -> {
            Device.MacResolutionCap.fromMaxWidth(choiceCaps[which]).save(this);
            render();
        });
    }

    private void chooseRefreshMode(Gpu.RefreshMode current) {
        Gpu.RefreshMode[] modes = Gpu.RefreshMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = getString(modes[i].label);
        ui.choose(getString(R.string.settings_refresh), labels, current.ordinal(), which -> {
            modes[which].save(this);
            render();
        });
    }

    private void chooseDriverMode(Gpu.DriverMode current) {
        List<Gpu.DriverMode> modes = Gpu.driverModes(this);
        String[] labels = new String[modes.size()];
        for (int i = 0; i < modes.size(); i++) labels[i] = getString(modes.get(i).label);
        int selected = Math.max(0, modes.indexOf(current));
        ui.choose(getString(R.string.settings_gpu_driver), labels, selected, which -> {
            modes.get(which).save(this);
            render();
        });
    }

    private void chooseTurnipMode(Gpu.TurnipMode current) {
        Gpu.TurnipMode[] modes = Gpu.TurnipMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = getString(modes[i].label);
        ui.choose(getString(R.string.settings_turnip_mode), labels, current.ordinal(), which -> {
            modes[which].save(this);
            render();
        });
    }

    /** Edits the serial number reported to the guest OS (Settings > General > About). */
    private void editSerial() {
        String system = Device.current(this).system;
        String defaultSerial = Kernel.defaultSerial(this);
        String current = Kernel.serial(this);
        String detail = getString(R.string.settings_serial_detail, system, defaultSerial);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, 0, 0, 0);
        TextView helper = new TextView(this);
        helper.setText(detail);
        helper.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        helper.setTextColor(GREY);
        helper.setGravity(Gravity.CENTER);
        helper.setLineSpacing(dp(2), 1.15f);
        content.addView(helper, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout inputRow = new LinearLayout(this);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.EditText edit = new android.widget.EditText(this);
        edit.setSingleLine(true);
        edit.setTypeface(Typeface.MONOSPACE);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        edit.setLetterSpacing(0.06f);
        edit.setGravity(Gravity.CENTER_VERTICAL);
        edit.setTextColor(WHITE);
        edit.setHintTextColor(GREY);
        edit.setHint(defaultSerial);
        final int accent = ui.accent;
        final GradientDrawable fieldBg = new GradientDrawable();
        fieldBg.setColor(ThemePrefs.inputFill(this));
        fieldBg.setCornerRadius(dp(8));
        fieldBg.setStroke(Math.max(1, dp(1)), ui.line);
        edit.setBackground(fieldBg);
        edit.setOnFocusChangeListener((v, focused) -> fieldBg.setStroke(
                Math.max(1, dp(1)), focused ? accent : ui.line));
        edit.setPadding(dp(14), dp(8), dp(14), dp(8));
        edit.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setFilters(new android.text.InputFilter[] {
                new android.text.InputFilter.LengthFilter(Kernel.MAX_SERIAL_LENGTH)
        });
        if (current != null) {
            edit.setText(current);
            edit.setSelection(current.length());
        }
        edit.setMinimumHeight(dp(50));
        inputRow.addView(edit, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Button random = new Button(this);
        random.setAllCaps(false);
        random.setText(R.string.settings_serial_random);
        random.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        random.setTypeface(Typeface.DEFAULT_BOLD);
        random.setTextColor(accent);
        random.setMinWidth(0);
        random.setMinimumWidth(0);
        random.setMinHeight(dp(50));
        random.setMinimumHeight(dp(50));
        random.setPadding(dp(12), dp(8), dp(12), dp(8));
        random.setGravity(Gravity.CENTER);
        random.setStateListAnimator(null);
        GradientDrawable randomBg = new GradientDrawable();
        randomBg.setColor(ui.card);
        randomBg.setCornerRadius(dp(8));
        random.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf((accent & 0x00FFFFFF) | 0x33000000), randomBg, null));
        random.setOnClickListener(v -> {
            String generated = Kernel.randomSerial();
            edit.setError(null);
            edit.setText(generated);
            edit.setSelection(generated.length());
        });
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(10);
        inputRow.addView(random, rlp);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(16);
        content.addView(inputRow, ilp);

        Dialogs.Modal dialog = Dialogs.builder(this)
                .setTitle(R.string.settings_serial)
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
                String raw = edit.getText().toString().trim();
                if (!raw.isEmpty() && !Kernel.isValidSerial(raw)) {
                    edit.setError(getString(R.string.settings_serial_invalid));
                    return;
                }
                String before = Kernel.effectiveSerial(this);
                try {
                    Kernel.setSerial(this, raw);
                } catch (IOException | IllegalArgumentException e) {
                    android.widget.Toast.makeText(this,
                            getString(R.string.settings_serial_failed, String.valueOf(e.getMessage())),
                            android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                String after = Kernel.effectiveSerial(this);
                dialog.dismiss();
                render();
                if (before.equals(after)) return;
                if (Kernel.hasFirmware(this) && !DownloadService.running() && !Installer.busy()) {
                    offerSerialRestart(system);
                } else {
                    android.widget.Toast.makeText(this, getString(R.string.settings_serial_saved, system),
                            android.widget.Toast.LENGTH_LONG).show();
                }
            });
        });
        dialog.show();
    }

    private void offerSerialRestart(String system) {
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(getString(R.string.settings_serial_restart, system))
                .setMessage(getString(R.string.settings_serial_restart_detail, system))
                .setNegativeButton(R.string.update_later, null)
                .setPositiveButton(R.string.settings_serial_restart_now, (dialog, which) -> {
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        Kernel.restart(app);
                        runOnUiThread(() -> {
                            startActivity(new android.content.Intent(app, MainActivity.class)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        });
                    }, "restart guest").start();
                })
                .show());
    }

    /**
     * Stops every running iDroid system and closes the app so Android can reclaim all of its
     * memory. Not while a firmware is downloaded or installed, as for a switch.
     */
    private void confirmShutdownAll() {
        if (shuttingDown) return;
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(R.string.settings_shutdown_all_confirm)
                .setMessage(R.string.settings_shutdown_all_confirm_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_shutdown_all_action, (dialog, which) -> shutdownAll())
                .show());
    }

    private void shutdownAll() {
        if (shuttingDown) return;
        shuttingDown = true;
        LocationLink.stop(this);
        new Thread(() -> {
            Kernel.shutdownAll(this);
            runOnUiThread(() -> {
                MainActivity.closeTask();
                if (!isFinishing() && !isDestroyed()) finishAndRemoveTask();
                // finishAndRemoveTask removes the tasks, but Android may keep the process
                // cached; end it after the activities are gone so no iDroid memory stays.
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
            });
        }, "shutdown-all").start();
    }

    /**
     * Makes the app the other device: the one that runs is powered off, and the app opens
     * again as the other, at the guide's firmware step if that one has none yet. Not while a
     * firmware is downloaded or installed: that is the current device's.
     */
    private void switchTo(Device d) {
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Dialogs.builder(this)
                .setTitle(getString(R.string.settings_device_switch, d.name))
                .setMessage(Kernel.companionRunning(this) ? getString(R.string.companion_switch)
                        : getString(R.string.settings_device_switch_detail, Device.current(this).name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        Kernel.switchTo(app, d);
                        runOnUiThread(() -> {
                            startActivity(new android.content.Intent(app, MainActivity.class)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        });
                    }, "switch device").start();
                })
                .show();
    }

    /** Whether a system is being deleted (deleteSystem), on the main thread. */
    private static boolean deleting;

    /**
     * A device's system deleted, to free its storage (tiann/iDroid#1291): one of those
     * installed, after asking, since its apps and data go with it. Not while a firmware is
     * downloaded or installed, as for a switch.
     */
    private void deleteSystem() {
        if (deleting) return;  // it says when it is done
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Installer.busy()) {  // Deletion would wait for the installer worker.
            android.widget.Toast.makeText(this, Installer.busyMessage(), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        java.util.List<Device> installed = new java.util.ArrayList<>();
        for (Device d : Device.listed()) if (d.installed(this)) installed.add(d);
        String[] names = new String[installed.size()];
        for (int i = 0; i < names.length; i++) {
            Device d = installed.get(i);
            names[i] = d.name + " · " + d.system + " " + d.version;
        }
        Dialogs.builder(this)
                .setTitle(R.string.settings_delete_system_choose)
                .setItems(names, (dialog, which) -> confirmDelete(installed.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmDelete(Device d) {
        boolean now = d == Device.current(this);
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(getString(R.string.settings_delete_system_confirm, d.system, d.name))
                .setMessage(getString(R.string.settings_delete_system_confirm_detail, d.name)
                        + (now ? "\n\n" + getString(R.string.settings_delete_system_running, d.name) : ""))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_delete_system_delete, (dialog, which) -> {
                    if (DownloadService.running() || deleting) return;
                    if (Installer.busy()) {  // Work started while the dialog was open.
                        android.widget.Toast.makeText(this, Installer.busyMessage(), android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    deleting = true;
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        // Between the IPA worker's tasks: none is unpacking into this root as it
                        // goes, and the ones after leave it alone.
                        boolean moved;
                        try {
                            moved = Installer.between(() -> Kernel.deleteSystem(app, d));
                        } catch (Exception e) {
                            android.util.Log.e("iDroid", "cannot delete the system of " + d.name, e);
                            moved = false;
                        }
                        final boolean all = moved;
                        runOnUiThread(() -> {
                            if (now) {
                                // The app opens again at the guide's firmware step: this device went
                                // through the steps before it already. A root that could not be moved
                                // is still there to boot, as after a switch.
                                android.content.Intent open = d.installed(app)
                                        ? new android.content.Intent(app, MainActivity.class)
                                        : new android.content.Intent(app, SetupActivity.class).putExtra(SetupActivity.FIRMWARE_STEP, true);
                                startActivity(open.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                        | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                                finish();
                            } else if (!isFinishing() && !isDestroyed()) {
                                render();
                            }
                            deleting = false;
                            finishDeleting(all ? null : app.getString(R.string.settings_delete_system_failed));
                        });
                    }, "delete system").start();
                })
                .show());
    }

    /**
     * Frees what Kernel.deleteSystem moved aside, in the background (some gigabytes of
     * files take a while), and says how much when it is done; `failed`, if not null, is said instead.
     */
    private void finishDeleting(String failed) {
        deleting = true;
        final android.content.Context app = getApplicationContext();
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            long before = Setup.freeStorage(app);
            boolean gone = Kernel.finishDeleting(app);
            long freed = Math.max(0, Setup.freeStorage(app) - before);
            main.post(() -> {
                deleting = false;
                String said = failed != null ? failed
                        : gone ? app.getString(R.string.settings_delete_system_done, Setup.bytes(freed))
                        : app.getString(R.string.settings_delete_system_failed);
                android.widget.Toast.makeText(app, said, android.widget.Toast.LENGTH_LONG).show();
            });
        }, "delete system files").start();
    }

    /** A width in points, or Auto (fit to this screen's real resolution without supersampling). */
    private String pointsLabel(int requested, PhoneDisplay current) {
        if (requested == PhoneDisplay.IPHONE_14) return getString(R.string.phone_points_iphone14);
        if (requested == PhoneDisplay.AUTO) {
            if (Gpu.cpuChosen(this)) {
                PhoneDisplay cpuFit = Device.phoneDisplay(this, PhoneDisplay.AUTO, 2);
                return getString(R.string.phone_points_auto_cpu, cpuFit.points, cpuFit.mode());
            }
            PhoneDisplay fit = Device.phoneDisplay(this, PhoneDisplay.AUTO, current.quality);
            int res;
            switch (fit.autoFit()) {
                case NATIVE: res = R.string.phone_points_auto_native; break;
                case FITS: res = R.string.phone_points_auto; break;
                case MIN_WIDTH: res = R.string.phone_points_auto_min; break;
                default: res = R.string.phone_points_auto_fallback; break;
            }
            return getString(res, fit.points, fit.mode(), fit.scale);
        }
        return getString(Device.phoneDisplay(this, requested, 3).nativeFit()
                ? R.string.phone_points_native : R.string.phone_points, requested);
    }

    /** A backing scale and its pixels; at 2× iOS has no status-bar layout, so the clock is not shown. */
    private String qualityLabel(PhoneDisplay mode) {
        if (mode.quality == PhoneDisplay.AUTO) return getString(R.string.phone_quality_auto);
        String label = mode.scale + "× · " + mode.mode();
        return mode.scale == 2 ? label + " · " + getString(R.string.phone_quality_no_clock) : label;
    }

    private void chooseDisplay(android.content.SharedPreferences prefs, PhoneDisplay current, boolean zoom) {
        int[] choices;
        if (zoom) {
            choices = new int[PhoneDisplay.WIDTHS.length + 2];
            choices[0] = PhoneDisplay.AUTO;
            choices[1] = PhoneDisplay.IPHONE_14;
            System.arraycopy(PhoneDisplay.WIDTHS, 0, choices, 2, PhoneDisplay.WIDTHS.length);
        } else {
            choices = new int[]{2, 3, PhoneDisplay.AUTO};
        }
        String[] labels = new String[choices.length];
        int checked = 0;
        for (int i = 0; i < choices.length; i++) {
            int n = choices[i];
            if (n == (zoom ? current.requestedWidth : current.quality)) checked = i;
            labels[i] = zoom ? pointsLabel(n, current)
                    : qualityLabel(Device.phoneDisplay(this, current.requestedWidth, n));
        }
        ui.choose(getString(zoom ? R.string.phone_zoom : R.string.phone_quality), labels, checked, which -> {
            prefs.edit().putInt(zoom ? PhoneDisplay.WIDTH : PhoneDisplay.SCALE, choices[which]).apply();
            hint = getString(R.string.phone_next_boot);
            render();
        });
    }

    // ---- Desktop on a computer ----

    private int[] currentTargetDisplayMetrics() {
        return Device.macTargetDisplayMetrics(this);
    }

    @SuppressWarnings("deprecation")
    private static String describeDisplay(Display d) {
        if (d == null) return "";
        DisplayMetrics dm = new DisplayMetrics();
        d.getRealMetrics(dm);
        String res = dm.widthPixels > 0 && dm.heightPixels > 0
                ? dm.widthPixels + "x" + dm.heightPixels
                : "";
        String name = d.getName();
        if (name != null) name = name.trim();
        if (name != null && !name.isEmpty() && !res.isEmpty()) return name + " (" + res + ")";
        if (!res.isEmpty()) return res;
        return name != null && !name.isEmpty() ? name : "External";
    }

    private String desktopSummary() {
        Display ext = ExternalDisplay.pickDisplay(this);
        if (ext != null) return getString(R.string.mac_desktop_summary_connected, describeDisplay(ext));
        MacDesktop.Config cfg = MacDesktopPrefs.load(this);
        if (!cfg.enabled) return getString(R.string.mac_desktop_summary_off);
        int[] dm = currentTargetDisplayMetrics();
        return getString(R.string.mac_desktop_summary_on, MacDesktop.resolutionSummary(cfg, dm[0], dm[1], dm[2]));
    }

    private void macDesktop() {
        title.setText(R.string.mac_desktop_title);
        MacDesktop.Config cfg = MacDesktopPrefs.load(this);
        java.util.Set<MacDesktop.VideoCodec> availableCodecs = cfg.mode.usesScrcpy()
                ? MacDesktopPrefs.availableVideoCodecs() : java.util.Collections.emptySet();
        int[] dm = currentTargetDisplayMetrics();
        Display ext = ExternalDisplay.pickDisplay(this);
        lastMacDisplayDesc = describeDisplay(ext);
        boolean devOn = Setup.developerOptions(this);
        boolean adbOn = MacDesktopPrefs.isUsbDebuggingEnabled(this);

        // 1. Live environment checklist
        LinearLayout envCard = group(getString(R.string.mac_desktop_status_heading));
        LinearLayout envBody = new LinearLayout(this);
        envBody.setOrientation(LinearLayout.VERTICAL);
        envBody.setPadding(dp(16), 0, dp(16), dp(16));
        envCard.addView(envBody);

        String androidFinding;
        int androidColor;
        if (Build.VERSION.SDK_INT >= 35) {
            androidFinding = getString(R.string.mac_desktop_check_android_uhid, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = GREEN;
        } else if (Build.VERSION.SDK_INT >= 30) {
            androidFinding = getString(R.string.mac_desktop_check_android_mirror, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = ui.warn;
        } else if (MacDesktop.Mode.supportsVirtualDisplay(Build.VERSION.SDK_INT)) {
            androidFinding = getString(R.string.mac_desktop_check_android_sdk, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = ui.warn;
        } else {
            androidFinding = getString(R.string.mac_desktop_check_android_mirror_sdk, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = ui.warn;
        }
        ui.check(envBody, getString(R.string.mac_desktop_check_android), androidFinding, androidColor);
        ui.check(envBody, getString(R.string.mac_desktop_check_dev),
                getString(devOn ? R.string.mac_desktop_check_dev_on : R.string.mac_desktop_check_dev_off),
                devOn ? GREEN : ui.warn);
        if (!devOn) {
            cardButton(envBody, getString(R.string.phantom_open_about),
                    v -> openSettingsAction(Settings.ACTION_DEVICE_INFO_SETTINGS));
        }
        ui.check(envBody, getString(R.string.mac_desktop_check_adb),
                getString(adbOn ? R.string.mac_desktop_check_adb_on : R.string.mac_desktop_check_adb_off),
                adbOn ? GREEN : ui.warn);
        if (devOn && !adbOn) {
            cardButton(envBody, getString(R.string.phantom_open_devoptions),
                    v -> openSettingsAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        }
        if (ext != null) {
            ui.check(envBody, getString(R.string.mac_desktop_check_display),
                    getString(R.string.mac_desktop_check_display_found, describeDisplay(ext)), GREEN);
        } else {
            neutralCheckRow(envBody, getString(R.string.mac_desktop_check_display),
                    getString(R.string.mac_desktop_check_display_none));
        }

        // 2. Computer setup guide (scrcpy)
        if (!cfg.setupDone || showDesktopSetup) {
            LinearLayout setupCard = group(getString(R.string.mac_desktop_setup_heading));
            LinearLayout setupBody = new LinearLayout(this);
            setupBody.setOrientation(LinearLayout.VERTICAL);
            setupBody.setPadding(dp(16), dp(12), dp(16), dp(16));
            setupCard.addView(setupBody);

            ui.label(setupBody, getString(R.string.mac_desktop_setup_body), 14, WHITE);
            codeBlockWithOs(setupBody, getString(R.string.mac_desktop_setup_install_label),
                    cfg.hostOs, cfg.hostOs.installCommand(), cfg);
            if (cfg.hostOs == MacDesktop.HostOs.LINUX) {
                TextView linuxNote = ui.label(setupBody, getString(R.string.mac_desktop_setup_linux_note), 13, GREY);
                linuxNote.setPadding(0, dp(8), 0, 0);
            }
            Button releasesBtn = cardButton(setupBody, getString(R.string.mac_desktop_setup_releases),
                    v -> UpdateCheck.open(this, MacDesktop.SCRCPY_RELEASES_URL));
            LinearLayout.LayoutParams relLp = (LinearLayout.LayoutParams) releasesBtn.getLayoutParams();
            relLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            relLp.topMargin = dp(12);
            relLp.rightMargin = 0;
            releasesBtn.setLayoutParams(relLp);

            Button doneBtn = ui.button(setupBody, getString(R.string.mac_desktop_setup_done), v -> {
                cfg.setupDone = true;
                showDesktopSetup = false;
                MacDesktopPrefs.save(this, cfg);
                render();
            });
            ui.primary(doneBtn);
            LinearLayout.LayoutParams doneLp = (LinearLayout.LayoutParams) doneBtn.getLayoutParams();
            doneLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            doneLp.topMargin = dp(8);
            doneLp.rightMargin = 0;
            doneBtn.setLayoutParams(doneLp);
        } else {
            LinearLayout setupRow = group(null);
            row(setupRow, getString(R.string.mac_desktop_setup_reopen),
                    getString(R.string.mac_desktop_setup_reopen_detail), v -> {
                        showDesktopSetup = true;
                        render();
                    });
        }

        // 3. Launch command & Start button
        LinearLayout launchCard = group(getString(R.string.mac_desktop_launch_heading));
        LinearLayout launchBody = new LinearLayout(this);
        launchBody.setOrientation(LinearLayout.VERTICAL);
        launchBody.setPadding(dp(16), dp(12), dp(16), dp(16));
        launchCard.addView(launchBody);

        if (cfg.mode.usesScrcpy()) {
            String cmd = MacDesktop.buildCommand(cfg, dm[0], dm[1], dm[2], Build.VERSION.SDK_INT, availableCodecs);
            codeBlockWithOs(launchBody, getString(R.string.mac_desktop_launch_cmd_label),
                    cfg.hostOs, cmd, cfg);
            TextView tip = ui.label(launchBody,
                    getString(cfg.hostOs == MacDesktop.HostOs.MACOS
                            ? R.string.mac_desktop_launch_tip_macos : R.string.mac_desktop_launch_tip_pc),
                    13, GREY);
            tip.setPadding(0, dp(10), 0, 0);
        } else {
            ui.label(launchBody, getString(R.string.mac_desktop_launch_external_note), 14, GREY);
        }
        Button startBtn = ui.button(launchBody,
                getString(restartingMac ? R.string.mac_desktop_restarting : R.string.mac_desktop_start),
                v -> startMacDesktop(cfg));
        startBtn.setEnabled(!restartingMac);
        ui.primary(startBtn);
        LinearLayout.LayoutParams startLp = (LinearLayout.LayoutParams) startBtn.getLayoutParams();
        startLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
        startLp.topMargin = dp(14);
        startLp.rightMargin = 0;
        startBtn.setLayoutParams(startLp);

        // 4. Display & input options
        LinearLayout opts = group(getString(R.string.mac_desktop_options_heading));
        ui.switchRow(opts, getString(R.string.mac_desktop_enable),
                getString(cfg.enabled ? R.string.mac_desktop_enable_on : R.string.mac_desktop_enable_off),
                cfg.enabled, (button, checked) -> {
                    cfg.enabled = checked;
                    MacDesktopPrefs.save(this, cfg);
                    button.post(this::render);
                });
        row(opts, getString(R.string.mac_desktop_resolution),
                presetDetail(cfg, dm[0], dm[1], dm[2]), v -> chooseDesktopPreset(cfg));
        row(opts, getString(R.string.mac_desktop_mode),
                modeLabel(cfg.mode), v -> chooseDesktopMode(cfg));
        if (cfg.mode.usesScrcpy()) {
            row(opts, getString(R.string.mac_desktop_video_codec),
                    videoCodecLabel(cfg.videoCodec, availableCodecs),
                    v -> chooseDesktopVideoCodec(cfg, availableCodecs));
            row(opts, getString(R.string.mac_desktop_video_bitrate),
                    videoBitRateLabel(cfg.videoBitRate), v -> chooseDesktopVideoBitRate(cfg));
            ui.switchRow(opts, getString(R.string.mac_desktop_full_range_color),
                    getString(cfg.fullRangeColor ? R.string.mac_desktop_full_range_color_on
                            : R.string.mac_desktop_full_range_color_off),
                    cfg.fullRangeColor, (button, checked) -> {
                        cfg.fullRangeColor = checked;
                        MacDesktopPrefs.save(this, cfg);
                        button.post(this::render);
                    });
        }
        boolean swapAltCmd = MacDesktopPrefs.swapAltCmd(this);
        ui.switchRow(opts, getString(R.string.mac_desktop_swap_alt_cmd),
                getString(swapAltCmd ? R.string.mac_desktop_swap_alt_cmd_on : R.string.mac_desktop_swap_alt_cmd_off),
                swapAltCmd, (button, checked) -> {
                    MacDesktopPrefs.setSwapAltCmd(this, checked);
                    button.post(this::render);
                });
        ui.switchRow(opts, getString(R.string.mac_desktop_natural_scroll),
                getString(cfg.naturalScroll ? R.string.mac_desktop_natural_scroll_on : R.string.mac_desktop_natural_scroll_off),
                cfg.naturalScroll, (button, checked) -> {
                    cfg.naturalScroll = checked;
                    MacDesktopPrefs.save(this, cfg);
                    button.post(this::render);
                });
        ui.switchRow(opts, getString(R.string.mac_desktop_hide_overlay),
                getString(cfg.hideOverlay ? R.string.mac_desktop_hide_overlay_on : R.string.mac_desktop_hide_overlay_off),
                cfg.hideOverlay, (button, checked) -> {
                    cfg.hideOverlay = checked;
                    MacDesktopPrefs.save(this, cfg);
                    button.post(this::render);
                });
        if (cfg.mode.usesScrcpy() && MacDesktop.Mode.supportsAudioForward(Build.VERSION.SDK_INT)) {
            ui.switchRow(opts, getString(R.string.mac_desktop_forward_audio),
                    getString(cfg.forwardAudio ? R.string.mac_desktop_forward_audio_on : R.string.mac_desktop_forward_audio_off),
                    cfg.forwardAudio, (button, checked) -> {
                        cfg.forwardAudio = checked;
                        MacDesktopPrefs.save(this, cfg);
                        button.post(this::render);
                    });
        }
        if (cfg.mode.usesMirror()) {
            ui.switchRow(opts, getString(R.string.mac_desktop_turn_screen_off),
                    getString(cfg.turnScreenOff ? R.string.mac_desktop_turn_screen_off_on : R.string.mac_desktop_turn_screen_off_off),
                    cfg.turnScreenOff, (button, checked) -> {
                        cfg.turnScreenOff = checked;
                        MacDesktopPrefs.save(this, cfg);
                        button.post(this::render);
                    });
        }
        ui.footer(opts, getString(R.string.mac_desktop_footer));
    }

    /** Secondary button placed inside a card (#1C1C1E): use black background so it stands out. */
    private Button cardButton(LinearLayout parent, String label, View.OnClickListener click) {
        Button b = ui.button(parent, label, click);
        b.setBackgroundTintList(ColorStateList.valueOf(ui.bg));
        return b;
    }

    /** Neutral bullet row matching ui.check() alignment without showing a warning '!' mark. */
    private void neutralCheckRow(LinearLayout parent, String heading, String detail) {
        LinearLayout row = new LinearLayout(this);
        row.setTag("setting:" + heading);
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_ui_dot);
        mark.setColorFilter(GREY);
        mark.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        LinearLayout.LayoutParams markParams =
                new LinearLayout.LayoutParams(dp(26), dp(26));
        markParams.rightMargin = dp(10);
        row.addView(mark, markParams);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView l = new TextView(this);
        l.setText(heading);
        l.setTextColor(WHITE);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        l.setTypeface(Typeface.DEFAULT_BOLD);
        words.addView(l);
        TextView f = new TextView(this);
        f.setText(detail);
        f.setTextColor(GREY);
        f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        words.addView(f);
        row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        parent.addView(row, ui.wrap(dp(16)));
    }

    /**
     * Renders a dark code block with an OS switcher (macOS | Windows | Linux) pinned to its
     * top-right corner, plus Copy and Share actions below.
     */
    private void codeBlockWithOs(LinearLayout parent, String headerLabel, MacDesktop.HostOs selected,
                                 String command, MacDesktop.Config cfg) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(ui.bg);
        boxBg.setCornerRadius(dp(10));
        boxBg.setStroke(dp(1), ui.line);
        box.setBackground(boxBg);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        parent.addView(box, ui.wrap(dp(10)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView headTitle = ui.label(header, headerLabel, 12, GREY);
        headTitle.setSingleLine(true);
        headTitle.setEllipsize(TextUtils.TruncateAt.END);
        headTitle.setPadding(0, 0, dp(8), 0);
        headTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout osTabs = new LinearLayout(this);
        osTabs.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable tabsBg = new GradientDrawable();
        tabsBg.setColor(ui.card);
        tabsBg.setCornerRadius(dp(8));
        osTabs.setBackground(tabsBg);
        osTabs.setPadding(dp(2), dp(2), dp(2), dp(2));

        for (MacDesktop.HostOs os : MacDesktop.HostOs.values()) {
            boolean active = os == selected;
            TextView pill = new TextView(this);
            pill.setText(os.label);
            pill.setSingleLine(true);
            pill.setTextSize(11);
            pill.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            pill.setTextColor(active ? ui.onAccent : GREY);
            pill.setPadding(dp(7), dp(4), dp(7), dp(4));
            if (active) {
                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setColor(ui.accent);
                pillBg.setCornerRadius(dp(6));
                pill.setBackground(pillBg);
            }
            pill.setOnClickListener(v -> {
                if (cfg.hostOs != os) {
                    cfg.hostOs = os;
                    MacDesktopPrefs.save(this, cfg);
                    render();
                }
            });
            osTabs.addView(pill);
        }
        header.addView(osTabs);
        box.addView(header, ui.wrap(0));

        TextView codeView = ui.label(box, command, 12, WHITE);
        codeView.setTypeface(Typeface.MONOSPACE);
        codeView.setTextIsSelectable(true);
        codeView.setPadding(0, dp(10), 0, dp(6));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button copyBtn = ui.button(actions, getString(R.string.mac_desktop_copy), null);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("scrcpy", command));
            copyBtn.setText(R.string.mac_desktop_copied);
        });
        ui.button(actions, getString(R.string.mac_desktop_share), v -> {
            try {
                Intent share = new Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, command);
                startActivity(Intent.createChooser(share, getString(R.string.mac_desktop_share_title)));
            } catch (ActivityNotFoundException ignored) { }
        });
        box.addView(actions);
    }

    private String presetDetail(MacDesktop.Config cfg, int dispW, int dispH, int dispDpi) {
        if (cfg.preset == MacDesktop.Preset.AUTO) {
            return getString(R.string.mac_desktop_resolution_auto_detail,
                    MacDesktop.resolutionSummary(cfg, dispW, dispH, dispDpi));
        }
        if (cfg.preset == MacDesktop.Preset.CUSTOM) {
            return getString(R.string.mac_desktop_resolution_custom_detail,
                    MacDesktop.resolutionSummary(cfg, dispW, dispH, dispDpi));
        }
        return cfg.preset.label;
    }

    private String modeLabel(MacDesktop.Mode mode) {
        switch (mode) {
            case VIRTUAL_UHID: return getString(R.string.mac_desktop_mode_virtual_uhid);
            case MIRROR_UHID: return getString(R.string.mac_desktop_mode_mirror_uhid);
            case VIRTUAL_SDK: return getString(R.string.mac_desktop_mode_virtual_sdk);
            case MIRROR_SDK: return getString(R.string.mac_desktop_mode_mirror_sdk);
            case EXTERNAL_DISPLAY: return getString(R.string.mac_desktop_mode_external);
            default: return mode.name();
        }
    }

    private String modeDetail(MacDesktop.Mode mode) {
        switch (mode) {
            case VIRTUAL_UHID: return getString(R.string.mac_desktop_mode_virtual_uhid_desc);
            case MIRROR_UHID: return getString(R.string.mac_desktop_mode_mirror_uhid_desc);
            case VIRTUAL_SDK: return getString(R.string.mac_desktop_mode_virtual_sdk_desc);
            case MIRROR_SDK: return getString(R.string.mac_desktop_mode_mirror_sdk_desc);
            case EXTERNAL_DISPLAY: return getString(R.string.mac_desktop_mode_external_desc);
            default: return "";
        }
    }

    private String videoCodecLabel(MacDesktop.VideoCodec codec, java.util.Set<MacDesktop.VideoCodec> availableCodecs) {
        MacDesktop.VideoCodec c = MacDesktop.VideoCodec.resolve(codec, availableCodecs);
        switch (c) {
            case H265: return getString(R.string.mac_desktop_video_codec_h265);
            case H264: return getString(R.string.mac_desktop_video_codec_h264);
            case AV1: return getString(R.string.mac_desktop_video_codec_av1);
            default: return c.name();
        }
    }

    private String videoCodecDetail(MacDesktop.VideoCodec codec, java.util.Set<MacDesktop.VideoCodec> availableCodecs) {
        MacDesktop.VideoCodec c = MacDesktop.VideoCodec.resolve(codec, availableCodecs);
        switch (c) {
            case H265: return getString(R.string.mac_desktop_video_codec_h265_desc);
            case H264: return getString(R.string.mac_desktop_video_codec_h264_desc);
            case AV1: return getString(R.string.mac_desktop_video_codec_av1_desc);
            default: return "";
        }
    }

    private String videoBitRateLabel(MacDesktop.VideoBitRate bitRate) {
        MacDesktop.VideoBitRate r = bitRate != null ? bitRate : MacDesktop.VideoBitRate.defaultBitRate();
        switch (r) {
            case M24: return getString(R.string.mac_desktop_video_bitrate_24);
            case M40: return getString(R.string.mac_desktop_video_bitrate_40);
            case M60: return getString(R.string.mac_desktop_video_bitrate_60);
            case M80: return getString(R.string.mac_desktop_video_bitrate_80);
            default: return r.flagValue;
        }
    }

    private String videoBitRateDetail(MacDesktop.VideoBitRate bitRate) {
        MacDesktop.VideoBitRate r = bitRate != null ? bitRate : MacDesktop.VideoBitRate.defaultBitRate();
        switch (r) {
            case M24: return getString(R.string.mac_desktop_video_bitrate_24_desc);
            case M40: return getString(R.string.mac_desktop_video_bitrate_40_desc);
            case M60: return getString(R.string.mac_desktop_video_bitrate_60_desc);
            case M80: return getString(R.string.mac_desktop_video_bitrate_80_desc);
            default: return "";
        }
    }

    private void chooseDesktopPreset(MacDesktop.Config cfg) {
        MacDesktop.Preset[] presets = MacDesktop.Preset.values();
        String[] labels = new String[presets.length];
        int[] dm = currentTargetDisplayMetrics();
        for (int i = 0; i < presets.length; i++) {
            if (presets[i] == MacDesktop.Preset.AUTO) {
                MacDesktop.Config autoCfg = new MacDesktop.Config();
                autoCfg.preset = MacDesktop.Preset.AUTO;
                labels[i] = getString(R.string.mac_desktop_resolution_auto_detail,
                        MacDesktop.resolutionSummary(autoCfg, dm[0], dm[1], dm[2]));
            } else if (presets[i] == MacDesktop.Preset.CUSTOM) {
                labels[i] = getString(R.string.mac_desktop_resolution_custom_detail,
                        cfg.customWidth + "\u00d7" + cfg.customHeight);
            } else {
                labels[i] = presets[i].label;
            }
        }
        ui.choose(getString(R.string.mac_desktop_resolution), labels, cfg.preset.ordinal(), which -> {
            MacDesktop.Preset picked = presets[which];
            if (picked == MacDesktop.Preset.CUSTOM) {
                promptCustomResolution(cfg);
            } else {
                cfg.preset = picked;
                MacDesktopPrefs.save(this, cfg);
                render();
            }
        });
    }

    private void promptCustomResolution(MacDesktop.Config cfg) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), dp(4));

        TextView note = new TextView(this);
        note.setText(R.string.mac_desktop_custom_hint);
        note.setTextColor(GREY);
        note.setTextSize(13);
        form.addView(note);

        int fieldPad = dp(14);
        EditText widthInput = new EditText(this);
        widthInput.setHint(R.string.mac_desktop_custom_width);
        widthInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        widthInput.setTextColor(WHITE);
        widthInput.setHintTextColor(GREY);
        widthInput.setText(String.valueOf(cfg.customWidth));
        widthInput.setBackgroundResource(R.drawable.dialog_input_bg);
        widthInput.setPadding(fieldPad, dp(12), fieldPad, dp(12));
        form.addView(widthInput, ui.wrap(dp(12)));

        EditText heightInput = new EditText(this);
        heightInput.setHint(R.string.mac_desktop_custom_height);
        heightInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        heightInput.setTextColor(WHITE);
        heightInput.setHintTextColor(GREY);
        heightInput.setText(String.valueOf(cfg.customHeight));
        heightInput.setBackgroundResource(R.drawable.dialog_input_bg);
        heightInput.setPadding(fieldPad, dp(12), fieldPad, dp(12));
        form.addView(heightInput, ui.wrap(dp(8)));

        Dialogs.builder(this)
                .setTitle(R.string.mac_desktop_custom_title)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    int parsedW = cfg.customWidth;
                    int parsedH = cfg.customHeight;
                    try { parsedW = Integer.parseInt(widthInput.getText().toString().trim()); }
                    catch (NumberFormatException ignored) { }
                    try { parsedH = Integer.parseInt(heightInput.getText().toString().trim()); }
                    catch (NumberFormatException ignored) { }
                    cfg.preset = MacDesktop.Preset.CUSTOM;
                    cfg.customWidth = MacDesktop.clampWidth(Math.max(parsedW, parsedH));
                    cfg.customHeight = MacDesktop.clampHeight(Math.min(parsedW, parsedH));
                    MacDesktopPrefs.save(this, cfg);
                    render();
                })
                .show();
    }

    private void chooseDesktopMode(MacDesktop.Config cfg) {
        MacDesktop.Mode[] modes = MacDesktop.Mode.supportedModesForApi(Build.VERSION.SDK_INT);
        String[] labels = new String[modes.length];
        int checked = 0;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i] == cfg.mode) checked = i;
            labels[i] = modeLabel(modes[i]) + " — " + modeDetail(modes[i]);
        }
        ui.choose(getString(R.string.mac_desktop_mode), labels, checked, which -> {
            cfg.mode = modes[which];
            MacDesktopPrefs.save(this, cfg);
            render();
        });
    }

    private void chooseDesktopVideoCodec(MacDesktop.Config cfg, java.util.Set<MacDesktop.VideoCodec> availableCodecs) {
        MacDesktop.VideoCodec[] codecs = MacDesktop.VideoCodec.supportedCodecs(availableCodecs);
        MacDesktop.VideoCodec current = MacDesktop.VideoCodec.resolve(cfg.videoCodec, availableCodecs);
        String[] labels = new String[codecs.length];
        int checked = 0;
        for (int i = 0; i < codecs.length; i++) {
            if (codecs[i] == current) checked = i;
            labels[i] = videoCodecLabel(codecs[i], availableCodecs) + " — "
                    + videoCodecDetail(codecs[i], availableCodecs);
        }
        ui.choose(getString(R.string.mac_desktop_video_codec), labels, checked, which -> {
            cfg.videoCodec = codecs[which];
            MacDesktopPrefs.save(this, cfg);
            render();
        });
    }

    private void chooseDesktopVideoBitRate(MacDesktop.Config cfg) {
        MacDesktop.VideoBitRate[] rates = MacDesktop.VideoBitRate.values();
        String[] labels = new String[rates.length];
        int checked = 0;
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == cfg.videoBitRate) checked = i;
            labels[i] = videoBitRateLabel(rates[i]) + " — " + videoBitRateDetail(rates[i]);
        }
        ui.choose(getString(R.string.mac_desktop_video_bitrate), labels, checked, which -> {
            cfg.videoBitRate = rates[which];
            MacDesktopPrefs.save(this, cfg);
            render();
        });
    }

    private void startMacDesktop(MacDesktop.Config cfg) {
        if (restartingMac) return;
        cfg.enabled = true;
        MacDesktopPrefs.save(this, cfg);
        final android.content.Context app = getApplicationContext();
        final String desiredSpec = Kernel.effectiveMacPanelSpec(app);
        new Thread(() -> {
            final String runningSpec = Kernel.probeRunningMacPanelSpec(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!BootStats.macDesktopRestartNeeded(runningSpec, desiredSpec)) {
                    openMainActivity();
                    return;
                }
                String body = runningSpec.isEmpty()
                        ? getString(R.string.mac_desktop_restart_body_unknown, desiredSpec)
                        : getString(R.string.mac_desktop_restart_body, runningSpec);
                Dialogs.danger(Dialogs.builder(this)
                        .setTitle(getString(R.string.mac_desktop_restart_title, desiredSpec))
                        .setMessage(body)
                        .setNegativeButton(R.string.mac_desktop_open_without_restart, (d, w) -> openMainActivity())
                        .setPositiveButton(R.string.mac_desktop_restart_now, (d, w) -> {
                            if (restartingMac) return;
                            restartingMac = true;
                            render();
                            new Thread(() -> {
                                Kernel.restartMac(app);
                                runOnUiThread(() -> {
                                    restartingMac = false;
                                    if (!isFinishing() && !isDestroyed()) reopenMainActivityAfterRestart();
                                });
                            }, "restart-mac").start();
                        })
                        .show());
            });
        }, "probe-mac").start();
    }

    private boolean startingSafe;

    private void safeStart() {
        if (startingSafe || deleting) return;
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Installer.busy()) {
            android.widget.Toast.makeText(this, Installer.busyMessage(), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Setup.needed(this)) {
            startActivity(new Intent(this, SetupActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
            return;
        }
        Dialogs.builder(this).setTitle(R.string.safe_start).setMessage(R.string.safe_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    if (startingSafe || deleting) return;
                    startingSafe = true;
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        String failure = null;
                        try {
                            if (Kernel.safeBoot(app) != Kernel.State.RUNNING)
                                failure = getString(R.string.safe_failed);
                        } catch (java.io.IOException | RuntimeException e) {
                            failure = getString(R.string.safe_failed) + " " + e.getMessage();
                        }
                        String error = failure;
                        runOnUiThread(() -> {
                            startingSafe = false;
                            if (isDestroyed() || isFinishing()) return;
                            if (error == null) reopenMainActivityAfterRestart();
                            else android.widget.Toast.makeText(this, error, android.widget.Toast.LENGTH_LONG).show();
                        });
                    }, "safe boot").start();
                }).show();
    }

    private void confirmRepairPermissions(Device current) {
        if (repairingPermissions || startingSafe || deleting || bootstrapBusy) return;
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Installer.busy()) {
            android.widget.Toast.makeText(this, Installer.busyMessage(), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Dialogs.builder(this)
                .setTitle(R.string.repair_perms)
                .setMessage(current.words(getString(R.string.repair_perms_confirm_message)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.repair_perms_action, (dialog, which) -> runRepairPermissions(current))
                .show();
    }

    private void runRepairPermissions(Device current) {
        if (repairingPermissions || startingSafe || deleting || bootstrapBusy) return;
        repairingPermissions = true;
        final android.content.Context app = getApplicationContext();
        final java.io.File home = current.home(app);
        final java.io.File root = new java.io.File(home, "root");
        final java.io.File fwprep = new java.io.File(app.getApplicationInfo().nativeLibraryDir, "libfwprep.so");

        Dialogs.Modal progress = Dialogs.builder(this)
                .setTitle(R.string.repair_perms)
                .setMessage(R.string.repair_perms_running)
                .setCancelable(false)
                .show();
        activeRepairDialog = progress;

        new Thread(() -> {
            int repaired = -1;
            int skipped = 0;
            String error = null;
            try {
                if (!fwprep.exists()) throw new IOException("libfwprep.so missing");
                if (!root.isDirectory()) throw new IOException("root directory missing");
                if (DownloadService.running()) throw new IOException(getString(R.string.settings_device_busy));
                final int[] parsed = {-1, 0};
                final String[] procErr = {null};
                // Run on the IPA installer worker between its tasks, then take the Kernel and
                // WatchActivity locks inside so neither Android unpacking nor an in-flight
                // guest app installation can be interrupted by offline permission repair.
                Installer.between(() -> Kernel.runOfflineMaintenance(app, current, () -> {
                    java.io.File logFile = new java.io.File(home, "fwprep-perms.log");
                    Process p = new ProcessBuilder(Pin.wrap(fwprep.getPath(), "repair-perms", "-root", root.getPath()))
                            .redirectError(logFile)
                            .start();
                    String lastError = null;
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (line.startsWith("repaired ")) {
                                String[] parts = line.trim().split("\\s+");
                                try {
                                    if (parts.length >= 2) parsed[0] = Integer.parseInt(parts[1]);
                                    if (parts.length >= 4 && "skipped".equals(parts[2])) {
                                        parsed[1] = Integer.parseInt(parts[3]);
                                    }
                                } catch (NumberFormatException ignored) { }
                            } else if (line.startsWith("error ")) {
                                lastError = line.substring("error ".length()).trim();
                            }
                        }
                    }
                    int exit = p.waitFor();
                    if (exit != 0) {
                        procErr[0] = lastError != null ? lastError : ("fwprep exited with " + exit);
                    }
                    return null;
                }));
                if (procErr[0] != null) {
                    error = procErr[0];
                } else {
                    repaired = Math.max(0, parsed[0]);
                    skipped = Math.max(0, parsed[1]);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                error = e.getMessage();
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                error = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            } catch (Exception e) {
                error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            final int finalRepaired = repaired;
            final int finalSkipped = skipped;
            final String finalError = error;
            runOnUiThread(() -> {
                repairingPermissions = false;
                if (activeRepairDialog == progress) activeRepairDialog = null;
                if (progress.isShowing()) progress.dismiss();
                if (isDestroyed() || isFinishing()) return;
                if (finalError != null) {
                    Dialogs.builder(this)
                            .setTitle(R.string.repair_perms)
                            .setMessage(getString(R.string.repair_perms_failed, finalError))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    return;
                }
                String msg;
                if (finalRepaired > 0 && finalSkipped > 0) {
                    msg = getString(R.string.repair_perms_done_updated_skipped, finalRepaired, finalSkipped);
                } else if (finalRepaired > 0) {
                    msg = getString(R.string.repair_perms_done_updated, finalRepaired);
                } else if (finalSkipped > 0) {
                    msg = getString(R.string.repair_perms_done_skipped, finalSkipped);
                } else {
                    msg = getString(R.string.repair_perms_done_clean);
                }
                Dialogs.builder(this)
                        .setTitle(R.string.repair_perms)
                        .setMessage(msg)
                        .setNegativeButton(R.string.repair_perms_later, null)
                        .setPositiveButton(R.string.repair_perms_restart, (d, w) -> {
                            startActivity(new Intent(this, MainActivity.class)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        })
                        .show();
            });
        }, "repair-perms").start();
    }

    private void openMainActivity() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void reopenMainActivityAfterRestart() {
        startActivity(new Intent(this, MainActivity.class)
                .setAction(MainActivity.ACTION_MAC_RESTARTED)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    }

    private boolean lanAllowed() {
        return checkSelfPermission(LAN) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private int lanSummary() {
        return lanAllowed() ? R.string.net_lan_on : R.string.net_lan_off;
    }

    private void manageLan() {
        if (!lanAllowed() && (shouldShowRequestPermissionRationale(LAN)
                || !getSharedPreferences("panel", MODE_PRIVATE).getBoolean("lanAsked", false))) {
            requestPermissions(new String[]{LAN}, REQUEST_LAN);
            return;
        }
        appPermissions();
    }

    private int locationSummary() {
        return LocationLink.granted(this) ? R.string.location_allowed : R.string.location_denied;
    }

    // Users can revoke access here, or enable it after Android stops prompting.
    private void appPermissions() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException e) {
            openSettingsAction(Settings.ACTION_SETTINGS);
        }
    }

    private void openSettingsAction(String action) {
        try {
            startActivity(new Intent(action));
        } catch (ActivityNotFoundException e) {
            android.widget.Toast.makeText(this, action, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void about() {
        title.setText(R.string.settings_cat_about);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        head.setPadding(0, dp(16), 0, dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        head.addView(icon, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView name = label(head, "iDroid", 24, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, dp(10), 0, 0);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        label(head, getString(R.string.settings_version, version()), 14, GREY).setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(head);

        LinearLayout g = group(null);
        updateDetail = row(g, getString(R.string.settings_update), getString(R.string.settings_version, version()), v -> checkUpdate());
        if (checking || updateFinished) applyUpdateResult(updateDetail);
        ui.switchRow(g, getString(R.string.settings_beta), getString(R.string.settings_beta_detail), UpdateCheck.beta(this),
                (button, checked) -> {
                    UpdateCheck.setBeta(this, checked);
                    if (checked) {
                        button.post(this::checkUpdate);  // what turning it on is for
                    } else {
                        clearUpdateResult();
                        if (updateDetail != null) {
                            updateDetail.setText(getString(R.string.settings_version, version()));
                            updateDetail.setTextColor(GREY);
                        }
                    }
                });
        ui.footer(g, getString(R.string.settings_beta_note));
        paragraph(getString(R.string.about_body));
        g = group(null);
        row(g, getString(R.string.about_site), "idroid.run", v -> UpdateCheck.open(this, SITE));
        row(g, getString(R.string.about_source), "github.com/" + UpdateCheck.REPO, v -> UpdateCheck.open(this, SOURCE));
        row(g, getString(R.string.about_releases), null, v -> UpdateCheck.open(this, SOURCE + "/releases"));
        row(g, getString(R.string.settings_licenses), null, v -> go(Page.LICENSES));
        paragraph(getString(R.string.about_firmware));
        paragraph(getString(R.string.about_trademark));
    }

    private void licenses() {
        title.setText(R.string.settings_licenses);
        paragraph(getString(R.string.licenses_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.licenses_gpl), "GPL-3.0-or-later", v -> showText("LICENSE"));
        if (hasAsset("NOTICES.txt"))
            row(g, getString(R.string.licenses_notices), null, v -> showText("NOTICES.txt"));

        g = group(getString(R.string.licenses_components));
        row(g, "reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/reims-vgpu"));
        row(g, "metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/metal2vulkan"));
        row(g, "go-apfs", "Apache-2.0", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-apfs"));
        row(g, "lzfse-cgo (LZFSE)", "MIT, BSD-3-Clause", v -> UpdateCheck.open(this, "https://github.com/blacktop/lzfse-cgo"));
        row(g, "liblzraven-rs (LZRaven)", "GPL-2.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/GravityLinux/liblzraven-rs"));
        row(g, "go-plist", "BSD", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-plist"));
        row(g, "golang-lru", "MPL-2.0", v -> UpdateCheck.open(this, "https://github.com/hashicorp/golang-lru"));
        row(g, "Go", "BSD-3-Clause", v -> UpdateCheck.open(this, "https://go.dev/LICENSE"));
        row(g, getString(R.string.licenses_robot), "CC BY 3.0",
                v -> UpdateCheck.open(this, "https://developer.android.com/distribute/marketing-tools/brand-guidelines"));
    }

    private void showText(String asset) {
        textAsset = asset;
        go(Page.TEXT);
    }

    private void text() {
        title.setText("LICENSE".equals(textAsset) ? R.string.licenses_gpl : R.string.licenses_notices);
        TextView t = label(body, reflow(readAsset(textAsset)), 13, WHITE);
        t.setTextIsSelectable(true);
    }

    /**
     * A license file's lines, broken for a terminal's 80 columns, made into paragraphs that the
     * screen breaks: a line goes on the one before it unless it is blank, or indented (a
     * paragraph's or a section's start), or the one before is blank or a part's heading
     * ("== name", scripts/build-apk.sh).
     */
    static String reflow(String text) {
        StringBuilder out = new StringBuilder();
        String before = "";
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
            boolean joins = !before.trim().isEmpty() && !line.trim().isEmpty() && !line.startsWith(" ")
                    && !line.startsWith("\t") && !line.startsWith("==") && !before.startsWith("==");
            if (joins) out.append(' ').append(line.trim());
            else out.append(out.length() > 0 ? "\n" : "").append(line.trim());
            before = line;
        }
        return out.toString();
    }

    // ---- what the rows do ----

    private void checkUpdate() {
        final boolean beta = UpdateCheck.beta(this);
        if (checking && checkingBeta == beta) return;
        final int seq = ++updateSeq;
        checking = true;
        checkingBeta = beta;
        updateFinished = false;
        updateFinishError = null;
        updateFinishRelease = null;
        updateOfferPending = false;
        if (updateDetail != null) {
            updateDetail.setText(R.string.update_checking);
            updateDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        UpdateCheck.check(this, (newer, error) -> {
            if (seq != updateSeq) return;
            checking = false;
            if (beta != UpdateCheck.beta(app)) {
                clearUpdateResult();
                SettingsActivity target = activeInstance();
                if (target != null && target.page == Page.ABOUT && target.updateDetail != null) {
                    target.updateDetail.setText(target.getString(R.string.settings_version, target.version()));
                    target.updateDetail.setTextColor(target.GREY);
                }
                return;
            }
            updateFinished = true;
            updateFinishBeta = beta;
            updateFinishError = error;
            updateFinishRelease = newer;
            updateOfferPending = (newer != null);
            SettingsActivity target = activeInstance();
            if (target != null && target.page == Page.ABOUT) {
                if (target.updateDetail != null) target.applyUpdateResult(target.updateDetail);
                deliverPendingUpdateOffer(target);
            }
        });
    }

    /** Show the shared checking/result state on a row, whichever instance started the check. */
    private void applyUpdateResult(TextView detail) {
        boolean beta = UpdateCheck.beta(this);
        if (checking) {
            if (checkingBeta != beta) {
                detail.setText(getString(R.string.settings_version, version()));
                detail.setTextColor(GREY);
                return;
            }
            detail.setText(R.string.update_checking);
            detail.setTextColor(GREY);
            return;
        }
        if (!updateFinished || updateFinishBeta != beta) {
            clearUpdateResult();
            detail.setText(getString(R.string.settings_version, version()));
            detail.setTextColor(GREY);
            return;
        }
        if (updateFinishError != null) {
            detail.setText(getString(R.string.update_failed, updateFinishError));
            detail.setTextColor(RED);
        } else if (updateFinishRelease == null) {
            detail.setText(getString(R.string.update_latest, version()));
            detail.setTextColor(GREEN);
        } else {
            detail.setText(getString(R.string.update_available, updateFinishRelease.version));
            detail.setTextColor(GREEN);
        }
    }

    /** Read only when opened. No archive, saved history or share intent. */
    private void showCrashes() {
        Device device = Device.current(this);
        if (!device.ios() || crashes != null) return;
        Dialogs.Modal dialog = Dialogs.builder(this).setTitle(R.string.crashes_title)
                .setMessage(R.string.crashes_reading).setPositiveButton(android.R.string.ok, null).show();
        crashes = dialog;
        dialog.setOnDismissListener(d -> crashes = null);
        new Thread(() -> {
            java.util.List<AppCrashes.Entry> entries;
            try {
                entries = AppCrashes.read(new java.io.File(device.home(this), "ikernel.log"));
            } catch (IOException | SecurityException | UnsupportedOperationException e) {
                entries = null;
            }
            final java.util.List<AppCrashes.Entry> found = entries;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !dialog.isShowing()) return;
                if (device != Device.current(this)) { dialog.dismiss(); return; }
                if (found == null) { dialog.setMessage(getString(R.string.crashes_failed)); return; }
                StringBuilder message = new StringBuilder(getString(R.string.crashes_scope,
                        AppCrashes.GROUPS, AppCrashes.LIMIT / 1024));
                if (found.isEmpty()) message.append("\n\n").append(getString(R.string.crashes_empty));
                for (AppCrashes.Entry e : found) {
                    message.append("\n\n").append(getString(e.extension ? R.string.crashes_extension
                            : R.string.crashes_app, e.process, e.signal, e.count));
                }
                dialog.setMessage(message);
            });
        }, "app-crashes").start();
    }

    private void previewLogs() {
        if (collecting) return;
        collecting = true;
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String text = LogShare.excerpt(app);
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                android.widget.EditText editor = new android.widget.EditText(this);
                editor.setMaxLines(10);
                editor.setTextSize(13);
                editor.setSaveEnabled(false);
                editor.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                        | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                editor.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(40000)});
                editor.setText(text);
                Dialogs.builder(this).setTitle(R.string.logs_text).setMessage(R.string.logs_text_detail)
                        .setView(editor).setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.exit_share, (d, w) ->
                                LogShare.shareSummary(this, editor.getText().toString())).show();
            });
        }, "log-preview").start();
    }

    /** The logs in an archive (LogShare), made on a thread of its own, then the share sheet. */
    private void shareLogs() {
        final String model = Device.current(this).model;
        if (collecting && (collectingModel == null || model.equals(collectingModel))) return;
        final int seq = ++logsSeq;
        collecting = true;
        collectingModel = model;
        logsFinished = false;
        logsFinishModel = null;
        logsFinishOk = false;
        logsFinishError = null;
        logsPendingZip = null;
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File z = zip;
            final String err = error;
            runOnUiThread(() -> {
                if (seq != logsSeq) return;
                collecting = false;
                collectingModel = null;
                if (!model.equals(Device.current(app).model)) {
                    clearLogsResult();
                    SettingsActivity target = activeInstance();
                    if (target != null && target.page == Page.SUPPORT && target.logsDetail != null) {
                        target.logsDetail.setText(R.string.settings_logs_detail);
                        target.logsDetail.setTextColor(target.GREY);
                    }
                    return;
                }
                logsFinished = true;
                logsFinishModel = model;
                logsFinishOk = z != null;
                logsFinishError = err;
                logsPendingZip = z;
                SettingsActivity target = activeInstance();
                if (target != null && target.page == Page.SUPPORT) {
                    if (target.logsDetail != null) target.applyLogsResult(target.logsDetail);
                    deliverPendingLogShare(target);
                }
            });
        }, "logs").start();
    }

    /** Show the shared collecting/result state on a row, whichever instance started it. */
    private void applyLogsResult(TextView detail) {
        String model = Device.current(this).model;
        if (collecting) {
            if (collectingModel != null && !model.equals(collectingModel)) {
                detail.setText(R.string.settings_logs_detail);
                detail.setTextColor(GREY);
                return;
            }
            detail.setText(R.string.logs_collecting);
            detail.setTextColor(GREY);
            return;
        }
        if (!logsFinished || !model.equals(logsFinishModel)) {
            clearLogsResult();
            detail.setText(R.string.settings_logs_detail);
            detail.setTextColor(GREY);
            return;
        }
        detail.setText(logsFinishOk ? getString(R.string.settings_logs_detail)
                : getString(R.string.logs_failed, logsFinishError));
        detail.setTextColor(logsFinishOk ? GREY : RED);
    }

    private void feedback() {
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
        String phone = Build.MANUFACTURER + " " + Build.MODEL + ", " + soc
                + ", Android " + Build.VERSION.RELEASE;
        String version = version();
        // Show exactly what goes in the URL before leaving the app. Keep the chooser
        // for questions, ideas and reports without device details.
        String[] choices = {getString(R.string.feedback_prefill) + "\n" + version + " · " + phone,
                getString(R.string.feedback_chooser)};
        Dialogs.builder(this).setTitle(R.string.settings_feedback)
                .setItems(choices, (dialog, which) -> {
                    // Use the field ids in bug.yml. A body parameter bypasses the required form.
                    String url = which == 0 ? android.net.Uri.parse(SOURCE + "/issues/new").buildUpon()
                            .appendQueryParameter("template", "bug.yml")
                            .appendQueryParameter("version", version)
                            .appendQueryParameter("device", phone).build().toString()
                            : SOURCE + "/issues/new/choose";
                    UpdateCheck.open(this, url);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    /** This device and app, as a Markdown list: the logs' device.txt. */
    static String device(android.content.Context c) {
        StringBuilder s = new StringBuilder();
        s.append("- iDroid: ").append(UpdateCheck.currentVersion(c)).append('\n');
        try (BufferedReader in = new BufferedReader(new InputStreamReader(c.getAssets().open("revision.txt"), "UTF-8"))) {
            String revision = in.readLine();
            if (!TextUtils.isEmpty(revision)) s.append("- APK source revision: ").append(revision).append('\n');
        } catch (IOException ignored) {
            // Source archives can be built without Git history.
        }
        s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else s.append("- Hardware: ").append(Build.HARDWARE).append('\n');
        s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("- ROM: ").append(Build.DISPLAY).append('\n');
        s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n');
        s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n');
        Setup.CpuCheck cpu = Setup.checkCpu();
        String missing = cpu.missingRequired;
        s.append("- CPU: ").append(missing == null ? "ok" : missing.isEmpty() ? "not arm64" : "missing " + missing)
                .append(cpu.emulated == null ? "" : ", in software: " + cpu.emulated).append('\n');
        s.append("- Setup: ").append(Setup.needed(c) ? "not done" : "done")
                .append(", firmware ").append(Kernel.hasFirmware(c) ? "installed" : "not installed").append('\n');
        if (Build.VERSION.SDK_INT >= 31)
            s.append("- Child process limit: ").append(Setup.phantomSummary(c)).append('\n');
        return s.toString();
    }

    private String version() {
        return UpdateCheck.currentVersion(this);
    }

    // ---- the pieces ----

    private int dp(float v) {
        return ui.dp(v);
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        return ui.label(parent, s, sp, color);
    }

    private void paragraph(CharSequence s) {
        ui.paragraph(body, s);
    }

    /** A card of rows, with a heading above it if one is given. */
    private LinearLayout group(String heading) {
        return ui.card(body, heading);
    }

    /** A row of a card: its label, a line under it if given (returned, to change), and a chevron. */
    private TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        return ui.row(group, label, detail, click);
    }

    private boolean hasAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return getString(R.string.licenses_missing, name);
        }
    }
}
