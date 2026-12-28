// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone (or the Apple Watch: Device) that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public class MainActivity extends Activity {
    static final String ACTION_MAC_RESTARTED = "dev.idroid.panel.MAC_RESTARTED";
    /** Wait before re-hiding unexpectedly visible bars so transient swipe peeks are not fought. */
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 500;

    private final android.os.Handler volumeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Gamepad gamepad = new Gamepad(volumeHandler);
    private PanelLink link;
    private MicLink mic;
    private final BluetoothPower bluetooth = new BluetoothPower(this);
    private MotionLink motionLink;
    private AudioLink sound;
    private CameraLink camera;
    private HapticLink haptics;         // iOS's haptics, for this device's motor
    private VolumeLink volume;          // iOS's volume, for the phone's media volume
    private android.media.AudioManager audio;
    private int maxVolume;
    private float guestVolume = -1;  // iOS's, the last said
    // What the phone last told iOS. Kept on disk: an app that starts again has no link that
    // went, and the phone's volume may have moved while it was not applying iOS's.
    private volatile float sentVolume = -1;
    private volatile long guestAt;   // when iOS's last came
    private volatile int volumeAtHide = -1;  // the phone's media step when iDroid went behind
    private volatile boolean linkDecided;  // this link's answer to whose volume is newer is in
    private volatile boolean muteReplay;  // the answer's: the level from before it is not applied
    private PanelView panel;
    private int appliedThemeMode = ThemePrefs.SYSTEM;
    private GuestQuickActions quickActions;
    private PerformanceOverlay performance;
    private HomeReady homeReady;
    private OrientationLockSync orientationLock;
    private int appliedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private DisplayManager displayManager;
    private android.os.PowerManager powerManager;
    private Object thermalListener;
    private boolean powerSave;
    private int thermalStatus;
    private boolean hasSyncedRefresh;
    private int lastRefreshDisplayId;
    private float lastRefreshModeHz;
    private float lastRefreshLiveHz;
    private boolean lastRefreshCapped;
    private int lastDisplayRotationState = -1;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { }
        @Override public void onDisplayRemoved(int displayId) { }
        @Override public void onDisplayChanged(int displayId) {
            if (panel == null) return;
            android.view.Display d = currentDisplay();
            if (d != null && d.getDisplayId() != displayId) return;
            syncDisplayRefreshRate(d);
            if (!mac && !watch) {
                int state = displayRotationState(d);
                if (state == -1 || state != lastDisplayRotationState) {
                    lastDisplayRotationState = state;
                    panel.syncRotation();
                }
            }
        }
    };

    private static int displayRotationState(android.view.Display d) {
        if (d == null) return -1;
        int rot = d.getRotation() & 3;
        android.view.Display.Mode mode = d.getMode();
        int natLand = (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0)
                ? (mode.getPhysicalWidth() > mode.getPhysicalHeight() ? 1 : 0)
                : 2;
        return (rot << 2) | natLand;
    }

    @android.annotation.TargetApi(36)
    private void registerDisplayListenerApi36() {
        // API 36 moved refresh-rate updates out of EVENT_TYPE_DISPLAY_CHANGED into their own flag.
        displayManager.registerDisplayListener(
                getMainExecutor(),
                DisplayManager.EVENT_TYPE_DISPLAY_CHANGED | DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE,
                displayListener);
    }

    @android.annotation.TargetApi(29)
    private void registerThermalListener() {
        if (powerManager == null) return;
        android.os.PowerManager.OnThermalStatusChangedListener l =
                new android.os.PowerManager.OnThermalStatusChangedListener() {
                    @Override
                    public void onThermalStatusChanged(int status) {
                        if (thermalListener != this) return;
                        thermalStatus = status;
                        syncDisplayRefreshRate();
                    }
                };
        powerManager.addThermalStatusListener(getMainExecutor(), l);
        thermalListener = l;
    }

    @android.annotation.TargetApi(29)
    private void unregisterThermalListener() {
        if (powerManager != null && thermalListener != null) {
            powerManager.removeThermalStatusListener(
                    (android.os.PowerManager.OnThermalStatusChangedListener) thermalListener);
        }
        thermalListener = null;
    }

    @android.annotation.TargetApi(29)
    private int currentThermalStatus() {
        return powerManager != null ? powerManager.getCurrentThermalStatus() : 0;
    }

    @android.annotation.TargetApi(29)
    private boolean isThermallyThrottled() {
        return thermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE;
    }

    private void refreshPowerState() {
        powerSave = powerManager != null && powerManager.isPowerSaveMode();
        thermalStatus = Build.VERSION.SDK_INT >= 29 ? currentThermalStatus() : 0;
    }

    private boolean isDisplayRateCapped() {
        return powerSave || (Build.VERSION.SDK_INT >= 29 && isThermallyThrottled());
    }

    @SuppressWarnings("deprecation")
    private android.view.Display currentDisplay() {
        if (external != null) {
            android.view.Display ext = external.activeDisplay();
            if (ext != null) return ext;
        }
        android.view.Display d = panel != null ? panel.getDisplay() : null;
        if (d != null) return d;
        if (Build.VERSION.SDK_INT >= 30) d = getDisplay();
        if (d != null) return d;
        WindowManager wm = getWindowManager();
        return wm != null ? wm.getDefaultDisplay() : null;
    }

    private void syncDisplayRefreshRate() {
        syncDisplayRefreshRate(currentDisplay());
    }

    private void syncDisplayRefreshRate(android.view.Display d) {
        if (d == null) return;
        // Pass both active mode and live render rate so native code can accept skin-temperature or
        // vendor thermal caps while ignoring idle LTPO dips when frames are not flowing.
        android.view.Display.Mode mode = d.getMode();
        float modeHz = mode != null ? mode.getRefreshRate() : 0f;
        float liveHz = d.getRefreshRate();
        if (!(modeHz > 0f || liveHz > 0f)) return;
        int displayId = d.getDisplayId();
        boolean capped = isDisplayRateCapped();
        boolean unchanged = hasSyncedRefresh
                && displayId == lastRefreshDisplayId
                && Float.floatToIntBits(modeHz) == Float.floatToIntBits(lastRefreshModeHz)
                && Float.floatToIntBits(liveHz) == Float.floatToIntBits(lastRefreshLiveHz)
                && capped == lastRefreshCapped;
        // Re-check native frame flow when uncapped and liveHz is a valid rate below modeHz,
        // since silent vendor caps can start while idle and only latch once frames flow.
        if (unchanged && (capped || !(modeHz > 0f && liveHz >= 30f && liveHz < modeHz))) return;
        hasSyncedRefresh = true;
        lastRefreshDisplayId = displayId;
        lastRefreshModeHz = modeHz;
        lastRefreshLiveHz = liveHz;
        lastRefreshCapped = capped;
        DisplayLink.displayRefreshRate(displayId, modeHz, liveHz, capped);
    }

    private volatile Kernel.DisplayFailure displayedFailure;
    private boolean recreatingAfterRestart;
    private Kernel.EndListener end;  // Kernel.onEnd while this activity is the one
    private BootHelp bootHelp;
    private boolean tv;
    private boolean watch;
    private WatchTimerWake timerWake;
    private boolean mac;
    private android.widget.FrameLayout macRoot;
    private int lastDensityDpi;
    private MacControls macControls;
    private KeyboardCapture keyCapture;  // macOS: the whole keyboard while in front
    private TvControls tvControls;
    private ExternalDisplay external;
    private final ReturnKey returnKey = new ReturnKey();
    private final java.lang.ref.WeakReference<MainActivity> self = new java.lang.ref.WeakReference<>(this);
    private static java.lang.ref.WeakReference<MainActivity> visible;

    /** The panel that is on screen or was last; null without one. */
    static MainActivity shown() {
        return visible == null ? null : visible.get();
    }

    /** Whether it is the screen in use now, from where Android lets it open another. */
    boolean onScreen() {
        return resumed;
    }

    static void pressPipCrown() {
        MainActivity a = visible == null ? null : visible.get();
        if (!(a instanceof WatchActivity) || !a.isInPictureInPictureMode() || a.link == null) return;
        a.link.key(PanelLink.USAGE_HOME, true);
        a.link.key(PanelLink.USAGE_HOME, false);
    }

    /** Closes this task when Settings shuts down all instances. */
    static void closeTask() {
        MainActivity a = visible == null ? null : visible.get();
        if (a == null) return;
        a.runOnUiThread(() -> {
            if (!a.isFinishing() && !a.isDestroyed()) a.finishAndRemoveTask();
        });
    }

    /** The watch's case around its panel, with the Digital Crown and the side button (WatchCase). */
    private WatchCase watchCase;

    private android.view.View withWatchCase(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        all.addView(panel);
        all.addView(watchCase = new WatchCase(this, panel, () -> link));
        return this instanceof WatchActivity ? ((WatchActivity) this).withControls(all, performance) : all;
    }

    /** macOS desktop overlay around the panel: floating IME keyboard + Mac modifier bar. */
    private android.view.View withMacControls(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        macRoot = all;
        all.addView(panel);
        external = new ExternalDisplay(this, panel, new ExternalDisplay.Host() {
            @Override
            public void onExternalDisplayChanged(boolean available, boolean active, String label) {
                if (macControls != null) macControls.setExternalDisplay(available, active, label);
                syncDisplayRefreshRate();
            }

            @Override
            public boolean onKey(KeyEvent event) {
                return macControls != null && macControls.handleKeyEvent(event);
            }

            @Override
            public boolean onPointer(android.view.MotionEvent event, int width, int height, boolean touch) {
                return (!touch || PanelView.isMouseEvent(event)) && panel.handleMouseEvent(event, width, height, true);
            }

            @Override public void onBack() { }

            @Override
            public void onFocus(boolean focused) {
                syncKeyCapture();
                if (!focused) {
                    scheduleKeyRelease();
                    if (!panelHasFocus() && panel != null) panel.cancelTouches();
                }
            }
        });
        macControls = newMacControls();
        all.addView(macControls);
        keyCapture = new KeyboardCapture(this, (code, down) -> {
            if (macControls != null) macControls.handleRawKey(code, down);
        });
        return all;
    }

    /** The TV's panel, which can go to an external display and leave its remote here. */
    private android.view.View withTvControls(PanelView panel, android.view.View content) {
        external = new ExternalDisplay(this, panel, new ExternalDisplay.Host() {
            @Override
            public void onExternalDisplayChanged(boolean available, boolean active, String label) {
                tvControls.setExternalDisplay(available, active, label);
                // The remote is held as a remote is, upright: with the window kept landscape, a back
                // swipe from the hand's side is then Android's Home gesture, along the window's bottom.
                int orientation = active ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER
                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
                if (getRequestedOrientation() != orientation) setRequestedOrientation(orientation);
                syncDisplayRefreshRate();
            }

            // Keys, controllers and touches mean on that screen what they mean on this one.
            @Override
            public boolean onKey(KeyEvent event) {
                return MainActivity.this.dispatchKeyEvent(event);
            }

            @Override
            public boolean onPointer(android.view.MotionEvent event, int width, int height, boolean touch) {
                if (event.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD) && gamepad.touch(event)) return true;
                return touch ? panel.onTouchEvent(event) : gamepad.motion(event);
            }

            @Override
            public void onBack() {
                backUnseen();
            }

            @Override
            public void onFocus(boolean focused) {
                inputFocus(resumed && panelHasFocus());
                if (!panelHasFocus() && panel != null) panel.cancelTouches();
            }
        });
        tvControls = new TvControls(this, content, external::toggle, key -> {
            if (panel.showsIos()) panel.tvPress(key);
        });
        return tvControls;
    }

    /** Whether the window that has the panel's input, here or on the external display, is focused. */
    private boolean panelHasFocus() {
        return hasWindowFocus() || (external != null && external.hasWindowFocus());
    }

    private MacControls newMacControls() {
        MacControls controls = new MacControls(this, () -> link, () -> GuestClipboard.macMenu(this));
        if (external != null) controls.setOnExternalToggle(external::toggle);
        controls.setOnBarChange(() -> syncPerformanceOverlay(isInPictureInPictureMode()));
        return controls;
    }

    private void syncGuestDisplay() {
        if (tv && external != null) external.onActivityDisplayChanged();
        if (!mac) return;
        int displayId = ExternalDisplay.activityDisplayId(this);
        ExternalDisplay.setLaunchDisplayId(displayId);
        // A saved preference applies to the next boot. Never rotate a live guest
        // to that preference, and let the boot/reattach worker resolve the actual
        // dimensions (including Desktop/external and --panel overrides).
        int requested = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        if (displayId == android.view.Display.DEFAULT_DISPLAY) {
            Boolean portrait = BootStats.macPanelPortrait(Kernel.cachedMacPanelSpec());
            requested = portrait == null ? getRequestedOrientation()
                    : portrait ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                    : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        }
        if (getRequestedOrientation() != requested) setRequestedOrientation(requested);
        if (external != null) external.onActivityDisplayChanged();
    }

    private void rebuildMacControls() {
        boolean wasKeyboard = macControls.isKeyboardOpen();
        boolean wasBar = macControls.isBarOpen();
        macControls.setOnBarChange(null);
        if (wasBar) macControls.closeBar();
        macControls.releaseAllKeys();
        macRoot.removeView(macControls);
        macControls = newMacControls();
        macRoot.addView(macControls);
        if (wasKeyboard) macControls.setKeyboardOpen(true);
        else if (wasBar) macControls.setBarOpen(true);
        if (external != null) external.refreshState();
    }

    private final Runnable releaseKeysIfUnfocused = () -> {
        if (macControls == null) return;
        if (!hasWindowFocus() && (external == null || !external.hasWindowFocus())) {
            macControls.releaseAllKeys();
        }
    };

    private void scheduleKeyRelease() {
        View decor = getWindow().peekDecorView();
        if (decor != null) {
            decor.removeCallbacks(releaseKeysIfUnfocused);
            decor.post(releaseKeysIfUnfocused);
        } else {
            releaseKeysIfUnfocused.run();
        }
    }

    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    @Override
    protected void attachBaseContext(android.content.Context base) {
        appliedThemeMode = ThemePrefs.mode(base);
        // Theme first sets uiMode, then the language wrapper copies that configuration and
        // applies the selected locale, so both choices survive on the same Context.
        super.attachBaseContext(AppLanguage.wrap(ThemePrefs.wrap(base)));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pinAttemptedThisVisit = savedInstanceState != null && savedInstanceState.getBoolean("pin_attempted");
        if (WatchActivity.companion && (!WatchActivity.available(this) || Setup.needed(this))) {
            finish();
            return;
        }
        visible = self;
        if (!Device.current(this).wifiBridge()) WifiLink.stop();
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            WifiLink.stop();
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        displayManager = getSystemService(DisplayManager.class);
        powerManager = getSystemService(android.os.PowerManager.class);
        BatteryLink.start(this);  // the phone's battery, for the iOS running here
        TorchLink.start(this);    // the phone's camera LED, for the iOS running here
        if (CallLink.optedIn(this)) CallLink.start(this);
        // Power Off in iOS: the system is off, and so is this window (the next start boots it).
        // Restart: it boots again, and the activity is made again for the new system's links.
        // An end nobody asked for: the panel says so, and the next start boots.
        end = new Kernel.EndListener() {
            @Override
            public void onEnd(boolean restart) {
                if (!restart) {
                    runOnUiThread(MainActivity.this::finishAndRemoveTask);
                    return;
                }
                if (mac) ExternalDisplay.setLaunchDisplayId(ExternalDisplay.activityDisplayId(MainActivity.this));
                android.content.Context app = getApplicationContext();
                if (Kernel.boot(app) != Kernel.State.RUNNING) BackgroundService.stop();
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        recreatingAfterRestart = true;
                        recreate();
                    }
                });
            }

            @Override
            public void onFailure(boolean ran, boolean phantom, String why) {
                if (panel == null) return;  // still in onCreate: the start that follows boots
                displayedFailure = Kernel.displayFailure();
                panel.showFailure(Device.current(MainActivity.this)
                                .words(getString(ran ? R.string.status_stopped : R.string.status_failed)).toString(),
                        phantom ? getString(R.string.status_failed_phantom)
                                : why != null ? why : getString(R.string.status_failed_detail));
            }
        };
        Kernel.onEnd = end;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars and around a camera cutout, as the
        // phone's own panel goes around its.
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        audio = getSystemService(android.media.AudioManager.class);
        maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        sentVolume = getSharedPreferences("volume", MODE_PRIVATE).getFloat("sent", -1);
        Device device = Device.current(this);
        tv = device == Device.TV;
        watch = device == Device.WATCH;
        mac = device == Device.MAC;
        phone = device == Device.PHONE;
        lastDensityDpi = getResources().getConfiguration().densityDpi;
        if (mac) {
            syncGuestDisplay();
        } else if (device == Device.HOMEVIEW) {
            // Rotate the host window with Android, respecting the user's rotation lock.
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
        } else if (tv) {
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else if (watch) {
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        } else {
            orientationLock = new OrientationLockSync(this, device, this::syncRequestedOrientation,
                    () -> panel != null && panel.orientationSettled(),
                    () -> { if (panel != null) panel.resyncOrientation(); });
        }
        panel = new PanelView(this);
        if (phone) getSharedPreferences("panel", MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(lockPrefChanged);
        if (orientationLock != null) {
            panel.onOrientationResynced(orientationLock::onOrientationSettled);
            applyRequestedOrientation(orientationLock.initialRequestedOrientation());
        }
        link = new PanelLink(panel, this, gamepad);
        panel.setLink(link);
        if (device.ios()) LocationLink.ask(this);  // where it is, for iOS's Location Services (asked once)
        else if (device == Device.MAC) LocationLink.askWifi(this);  // real SSID in macOS Wi-Fi
        if (device.ios()) {
            homeReady = new HomeReady(this, panel, new GuestShare(this, device.home(this)), () -> {
                if (orientationLock != null) orientationLock.onHomeReady();
                int boot = Kernel.generation();
                runOnUiThread(() -> {
                    bluetooth.reconcile();
                    if (device == Device.PHONE) {
                        watchReadyBoot = boot;
                        floatWatchIfReady();
                    }
                });
            });
        }
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        performance = new PerformanceOverlay(this, panel);
        android.view.View content;
        if (watch) content = withWatchCase(panel);
        else if (mac) {
            content = withMacControls(panel);
            macControls.reloadPrefs();
            macControls.updateHardwareKeyboard(getResources().getConfiguration());
        } else {
            // Physical keys must reach dispatchKeyEvent before an Android IME.
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            if (device == Device.PAD || device == Device.HOMEVIEW) content = panel.withZoomButton();
            else content = Build.VERSION.SDK_INT >= 30 ? aboveNavigationBar(panel) : panel;
            if (tv) content = withTvControls(panel, content);
        }
        root.addView(content, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        if (!(this instanceof WatchActivity)) {
            android.widget.FrameLayout.LayoutParams overlayParams = new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT);
            overlayParams.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
            root.addView(performance, overlayParams);
        }
        setContentView(root);
        if (device == Device.PHONE && hasPip(this)) panel.onLayout(this::updatePip);
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (!tv && Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();
        if (!watch) Installer.recover(this);
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        if (device == Device.PHONE) {
            quickActions = new GuestQuickActions(this, panel);
            bootHelp = new BootHelp(this);
        }
        if (savedInstanceState == null) handleQuickActions(getIntent());
        else pendingQuickActions = savedInstanceState.getBoolean("pending_quick_actions", false);
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
        if (savedInstanceState == null) maybeWarnBatteryOptimization();
    }

    private Dialogs.Modal batteryDialog;

    private void maybeWarnBatteryOptimization() {
        if (isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        if (!Setup.shouldPromptBatteryOnLaunch(this)) return;
        if (batteryDialog != null) batteryDialog.dismiss();
        batteryDialog = Dialogs.builder(this)
                .setTitle(R.string.battery_warn_title)
                .setMessage(Device.current(this).words(getString(R.string.battery_warn_body)))
                .setPositiveButton(R.string.battery_allow, (d, w) -> Setup.requestBatteryUnrestricted(this))
                .setNeutralButton(R.string.battery_skip_confirm, null)
                .setNegativeButton(R.string.battery_dont_ask, (d, w) -> Setup.dismissBatteryPrompt(this))
                .show();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        if (ACTION_MAC_RESTARTED.equals(intent.getAction())) {
            if (!isFinishing() && !isDestroyed()) recreate();
            return;
        }
        if (hasWindowFocus()) GuestClipboard.onPanelFocus(this);
        Installer.handle(this, intent);
        handleQuickActions(intent);
    }

    private void handleQuickActions(android.content.Intent intent) {
        if (quickActions == null || !GuestQuickActions.ACTION.equals(intent.getAction())) return;
        if (hasWindowFocus()) quickActions.show();
        else pendingQuickActions = true;
    }

    private boolean pendingQuickActions;
    private boolean recreatePendingQuickActions;

    /** A completed back with no left-edge gesture closes macOS IME, takes iOS Home, or leaves the app. */
    private void backWithoutGesture() {
        if (macControls != null && macControls.isBarOpen()) {
            macControls.closeBar();
            return;
        }
        if (mac || !panel.showsIos()) {
            moveTaskToBack(true);
        } else {
            panel.home();
        }
    }

    /**
     * A back before Android 14, which says nothing of its gesture: the panel saw where the touch
     * that became it came down (PanelView.takenEdge). From the right edge it is Home, as on
     * Android 14; from the left edge it is nothing on iOS, as before (the middle of that edge is
     * iOS's own, PanelView.updateGestureExclusion). With no such touch it is the button's, so
     * Home, where Android has a back button: where it navigates by gestures, or does not say how,
     * the gesture was one the panel did not see (begun over a system bar, say) and its edge is
     * not known, so nothing is done rather than a Home that a swipe from the left did not ask for.
     */
    private void backUnseen() {
        if (tv && panel.showsIos()) {
            panel.tvPress(TvRemote.BACK);
            return;
        }
        if (mac || !panel.showsIos()) {
            backWithoutGesture();
            return;
        }
        int edge = panel.takenEdge();
        if (edge == PanelView.EDGE_RIGHT) {
            if (rightEdgeForwardsToIos(this)) {
                if (panel.backStart(panel.getWidth(), panel.getHeight() / 2f, true)) panel.backEnd(true);
            } else {
                backWithoutGesture();
            }
            return;
        }
        if (edge == PanelView.EDGE_NONE && hasBackButton()) backWithoutGesture();
    }

    /**
     * Whether Android is known to have a back button. Before Android 10 it always has. From
     * then on the system's own setting says (config_navBarInteractionMode: 2 is gestures, no
     * button), read through this activity's resources: the navigation mode is an overlay of the
     * framework's, which Resources.getSystem() does not have applied. A system that does not
     * say is not known to have one.
     */
    private boolean hasBackButton() {
        if (Build.VERSION.SDK_INT < 29) return true;
        int id = getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
        return id != 0 && getResources().getInteger(id) != 2;
    }

    /**
     * A back gesture's touch in the panel's own coordinates: BackEvent's are the window's, and
     * the panel need not sit at the window's origin (below the strip left to Android's status
     * bar, say, or beside a navigation bar kept shown).
     */
    @android.annotation.TargetApi(34)
    private float[] inPanel(BackEvent e) {
        int[] at = new int[2];
        panel.getLocationInWindow(at);
        return new float[] {e.getTouchX() - at[0], e.getTouchY() - at[1]};
    }

    /**
     * Android's back gesture from the left edge — and from the right edge where right-edge-to-Home
     * is turned off — is forwarded directly to iOS as an edge swipe as it happens (PanelView.backStart),
     * so pages and horizontal gestures follow the finger without Android kicking iOS to Home.
     * On iPhone and iPad with right-edge-to-Home on (the default), a right-edge swipe is mapped live
     * to iOS's bottom-edge Home swipe (PanelView.homeStart), so apps shrink interactively with the
     * finger instead of waiting for release. A hardware/3-button back with no edge, or non-iOS guests,
     * go through backWithoutGesture: Home, or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;    // a gesture under way, which iOS takes
                    private boolean fromEdge;     // a gesture from an edge owned by iOS (taken or not)
                    private boolean homeGesture;  // right-edge swipe mapped to iOS's bottom-edge Home swipe

                    @Override
                    public void onBackStarted(BackEvent e) {
                        int swipeEdge = e.getSwipeEdge();
                        boolean left = swipeEdge == BackEvent.EDGE_LEFT;
                        boolean right = swipeEdge == BackEvent.EDGE_RIGHT;
                        boolean rightForIos = right && rightEdgeForwardsToIos(MainActivity.this);
                        boolean rightForHome = right && !rightForIos && Device.current(MainActivity.this).ios();
                        fromEdge = !mac && (left || rightForIos || rightForHome);
                        homeGesture = !mac && rightForHome;
                        float[] at = inPanel(e);
                        if (homeGesture) {
                            boolean hasTouch = e.getTouchX() != 0f || e.getTouchY() != 0f;
                            following = panel.homeStart(hasTouch ? at[0] : Float.NaN, e.getProgress());
                        } else {
                            following = fromEdge && panel.backStart(at[0], at[1], rightForIos);
                        }
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (!following) return;
                        float[] at = inPanel(e);
                        if (homeGesture) {
                            boolean hasTouch = e.getTouchX() != 0f || e.getTouchY() != 0f;
                            panel.homeMove(hasTouch ? at[0] : Float.NaN, e.getProgress());
                        } else {
                            panel.backMove(at[0], at[1]);
                        }
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = fromEdge = homeGesture = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following, wasFromEdge = fromEdge;
                        following = fromEdge = homeGesture = false;
                        if (wasFollowing) panel.backEnd(true);
                        // An edge swipe meant for iOS that iOS did not take is no Home either.
                        else if (!wasFromEdge || !panel.showsIos()) backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backUnseen);
    }

    // Send both HID events on release: no repeated submits on a long press, and
    // no stuck key if Android cancels the press or a dialog takes focus.
    static final class ReturnKey {
        private int pressed = KeyEvent.KEYCODE_UNKNOWN;

        void cancel() { pressed = KeyEvent.KEYCODE_UNKNOWN; }

        boolean handle(KeyEvent e, PanelLink link) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (e.getRepeatCount() == 0) pressed = e.getKeyCode();
                return true;
            }
            if (e.getAction() != KeyEvent.ACTION_UP || pressed != e.getKeyCode()) return false;
            cancel();
            if (!e.isCanceled()) link.tapReturn();
            return true;
        }
    }

    @Override
    public boolean dispatchKeyShortcutEvent(KeyEvent e) {
        // Android can offer a chord here instead of dispatchKeyEvent. System-reserved
        // shortcuts that never reach this window remain Android's.
        if (!watch && !mac && link != null && (gamepad.key(e) || panel.mouseKey(e) || link.keyboard.key(e))) return true;
        return super.dispatchKeyShortcutEvent(e);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (tv) {
            int code = e.getKeyCode();
            // Apple TV outputs fixed-level HDMI; let Android handle volume/mute keys from both
            // the device rocker and external keyboards before forwarding keyboard events to tvOS.
            if (code == KeyEvent.KEYCODE_VOLUME_UP
                    || code == KeyEvent.KEYCODE_VOLUME_DOWN
                    || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
                return super.dispatchKeyEvent(e);
            }
        }
        if (tv && panel != null && panel.tvPhysicalKey(e)) return true;
        if (mac && e.getKeyCode() == KeyEvent.KEYCODE_BACK
                && (e.isFromSource(InputDevice.SOURCE_MOUSE) || e.isFromSource(InputDevice.SOURCE_TOUCHPAD))) {
            return true;
        }
        // A physical keyboard's Back and volume keys belong to that keyboard, not
        // the host navigation bar or the phone's volume rocker.
        if (!watch && !mac && link != null && (gamepad.key(e) || panel.mouseKey(e) || link.keyboard.key(e))) return true;
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backUnseen();
            return true;
        }
        if (macControls != null && macControls.handleKeyEvent(e)) return true;
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                View focused = getCurrentFocus();
                if (watch || mac || panel == null || !hasWindowFocus() || !panel.showsIos()
                        || (focused != null && focused != panel)) {
                    returnKey.cancel();
                    return super.dispatchKeyEvent(e);
                }
                return returnKey.handle(e, link) || super.dispatchKeyEvent(e);
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                if (watch) { usage = 0; break; }  // the Digital Crown, below
                if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
                    volumeKeys.handle(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP,
                            e.getAction() == KeyEvent.ACTION_DOWN, e.isCanceled(), !mac);
                return true;
            // A headset's or keyboard's media keys: the consumer page's, as an iPhone's accessories send them.
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: usage = PanelLink.USAGE_PLAY_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_PLAY: usage = PanelLink.USAGE_PLAY; break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: usage = PanelLink.USAGE_PAUSE; break;
            case KeyEvent.KEYCODE_MEDIA_NEXT: usage = PanelLink.USAGE_NEXT; break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS: usage = PanelLink.USAGE_PREVIOUS; break;
            case KeyEvent.KEYCODE_VOLUME_MUTE: usage = PanelLink.USAGE_MUTE; break;
            default: return super.dispatchKeyEvent(e);
        }
        // A watch has no volume keys: this device's turn its Digital Crown, one way each, and
        // go on turning it while held (the crown is pressed, and the side button, on the case).
        if (watch && usage == 0) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && watchCase != null)
                watchCase.spin(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getRepeatCount());
            return true;
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (!watch && !mac && e.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD) && gamepad.touch(e)) return true;
        boolean wakeAfter = macControls != null && macControls.onPhoneTouchBeforeDispatch(e);
        boolean handled = super.dispatchTouchEvent(e);
        if (wakeAfter) macControls.wakeFromBlackout();
        return handled;
    }

    @Override
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent e) {
        if (!watch && !mac && ((e.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD) && gamepad.touch(e))
                || gamepad.motion(e))) return true;
        return super.dispatchGenericMotionEvent(e);
    }

    /**
     * Keyboards and controllers that come and go. Release the departing Mac
     * keyboard's held keys even when Android sends no matching key-up.
     */
    private final android.hardware.input.InputManager.InputDeviceListener inputDevices =
            new android.hardware.input.InputManager.InputDeviceListener() {
                @Override public void onInputDeviceAdded(int id) { inputDevicesChanged(); }
                @Override public void onInputDeviceRemoved(int id) {
                    if (macControls != null) macControls.inputDeviceRemoved(id);
                    if (tv && panel != null) panel.tvInputDeviceRemoved(id);
                    inputDevicesChanged();
                }
                @Override public void onInputDeviceChanged(int id) { inputDevicesChanged(); }
            };

    private void inputDevicesChanged() {
        if (mac) return;
        panel.mouseDevicesChanged();
        link.keyboard.devicesChanged();
        gamepad.devicesChanged();
        sound.devicesChanged(this);
    }

    /** The keyboard is macOS's while either of its windows, here or external, has the focus. */
    private void syncKeyCapture() {
        if (keyCapture != null)
            keyCapture.focus(resumed && panelHasFocus() && !isInPictureInPictureMode());
    }

    private void inputFocus(boolean focused) {
        syncKeyCapture();
        if (watch || mac || link == null) return;
        if (tv && panel != null) panel.tvInputFocus(focused);
        link.keyboard.focus(focused);
        panel.mouseFocus(focused);
        gamepad.focus(focused);
    }

    /** Draws into the display cutout so the iOS status bar renders edge-to-edge. */
    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    static final String NAV_BAR = "navigation-bar";
    static final String STATUS_ROOM = "status-bar-room";
    static final String BOTTOM_ROOM = "bottom-gesture-room";
    static final String RIGHT_EDGE_HOME = "right-edge-home";
    static final String PIN_SCREEN = "pin-screen";
    private boolean pinAttemptedThisVisit;

    /**
     * Single shared policy for right-edge gesture handling and exclusion: a right-edge swipe is
     * Home unless the user turned RIGHT_EDGE_HOME off, and then only iPhone guests get it as
     * iOS's own. Home is the default because Android can take the swipe up from the bottom, and
     * with gesture navigation there is no back button: this may be the only way Home left.
     * iPad, Watch, and Mac guests preserve their existing right-edge Back behavior.
     */
    static boolean rightEdgeForwardsToIos(android.content.Context c) {
        return Device.current(c) == Device.PHONE
                && !c.getSharedPreferences("panel", MODE_PRIVATE).getBoolean(RIGHT_EDGE_HOME, true);
    }

    private boolean wantsScreenPin() {
        return Device.current(this) == Device.PHONE
                && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PIN_SCREEN, false);
    }

    // Resume and window focus can arrive in either order. The second one
    // requests pinning once, even if Android later returns from the lock screen.
    private void maybePinScreen() {
        if (!resumed || !hasWindowFocus() || pinAttemptedThisVisit || isFinishing()
                || isInPictureInPictureMode() || !wantsScreenPin()) return;
        pinAttemptedThisVisit = true;
        if (isScreenPinned()) return;
        try {
            startLockTask();
        } catch (IllegalStateException | SecurityException e) {
            android.util.Log.w("iDroid", "auto startLockTask unavailable", e);
        }
    }

    /** Whether Android Screen Pinning (Lock Task Mode) is currently active for this task. */
    boolean isScreenPinned() {
        android.app.ActivityManager am = getSystemService(android.app.ActivityManager.class);
        return am != null && am.getLockTaskModeState() != android.app.ActivityManager.LOCK_TASK_MODE_NONE;
    }

    /** Unpins if pinned so separate-affinity activities like SettingsActivity can launch. */
    void unpinIfPinned() {
        if (!isScreenPinned()) return;
        try {
            stopLockTask();
        } catch (IllegalStateException | SecurityException e) {
            android.util.Log.w("iDroid", "stopLockTask failed", e);
        }
    }

    /** Toggles Android Screen Pinning to block Android Home, Recents, and notification shade swipes. */
    void toggleScreenPin() {
        if (isScreenPinned()) {
            unpinIfPinned();
            return;
        }
        try {
            startLockTask();
        } catch (IllegalStateException | SecurityException e) {
            android.util.Log.w("iDroid", "startLockTask unavailable", e);
            android.widget.Toast.makeText(this, R.string.nav_pin_unavailable,
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Whether the picture leaves a strip at the top to Android (a phone's setting, off by default).
     * With the picture to the very edge, Android's status bar swipe and its top-edge touch zone can
     * take a swipe or a tap meant for iOS's top edge (Control Center, Notification Center, the
     * buttons at the top of the wallpaper editor). The strip is the status bar's height, 28 dp
     * at most, plus 4: a touch on the picture's own edge is iOS's, one in the strip Android's.
     */
    private boolean leavesRoomAtTop() {
        return Build.VERSION.SDK_INT >= 30 && Device.current(this) == Device.PHONE
                && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(STATUS_ROOM, false);
    }

    /**
     * Whether the picture leaves a thin black strip at the bottom for Android's Home gesture zone
     * while keeping Android's navigation bar hidden (API 30+, phone, off by default).
     */
    private boolean leavesRoomAtBottom() {
        return Build.VERSION.SDK_INT >= 30 && Device.current(this) == Device.PHONE
                && !keepsNavigationBar()
                && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(BOTTOM_ROOM, false);
    }

    /**
     * Whether Android's navigation bar stays shown (a phone's setting, off by default): with
     * every bar hidden, a swipe up from the bottom edge meant for iOS's home indicator can
     * reveal Android's bar instead (three-button navigation, or gestures on some devices).
     */
    private boolean keepsNavigationBar() {
        return Build.VERSION.SDK_INT >= 30 && Device.current(this) == Device.PHONE
                && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(NAV_BAR, false);
    }

    /** The panel in a container padded by the navigation bar or gesture room strips. */
    @android.annotation.TargetApi(30)
    private View aboveNavigationBar(PanelView panel) {
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xff000000);
        root.addView(panel);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            float density = getResources().getDisplayMetrics().density;
            android.graphics.Insets nav = keepsNavigationBar()
                    ? insets.getInsets(WindowInsets.Type.navigationBars()) : android.graphics.Insets.NONE;
            int top = 0;
            if (leavesRoomAtTop()) {
                top = Math.min(insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top,
                        Math.round(28 * density));
                if (top > 0) top += Math.round(4 * density);
            }
            int bottom = nav.bottom;
            if (bottom == 0 && leavesRoomAtBottom()) {
                int mandatory = insets.getInsetsIgnoringVisibility(WindowInsets.Type.mandatorySystemGestures()).bottom;
                int cap = Math.round(24 * density);
                bottom = mandatory > 0 ? Math.min(mandatory, cap) : Math.round(16 * density);
            }
            panel.setAboveNavigationBar(nav.bottom > 0);
            v.setPadding(nav.left, top, nav.right, bottom);
            return insets;
        });
        return root;
    }

    /** The system bars that immersive mode hides. */
    @android.annotation.TargetApi(30)
    private int hiddenBars() {
        return keepsNavigationBar() ? WindowInsets.Type.statusBars() : WindowInsets.Type.systemBars();
    }

    /** Re-hides system bars if they stay visible unexpectedly, without fighting transient peeks or IME. */
    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars())))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars()));
    }

    /** Sticky immersive fullscreen: edge swipes reveal transient bars instead of exiting immediately. */
    private void applyImmersiveMode() {
        if (isFinishing() || isInPictureInPictureMode()) return;
        setImmersive(true);
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        int hide = hiddenBars();
        c.hide(hide);
        if (hide != WindowInsets.Type.systemBars()) c.show(WindowInsets.Type.navigationBars());
        boolean room = leavesRoomAtTop();
        boolean bottomRoom = leavesRoomAtBottom();
        if (hide != shownBarsApplied || room != topRoomApplied || bottomRoom != bottomRoomApplied) {  // a setting changed: the padding follows
            shownBarsApplied = hide;
            topRoomApplied = room;
            bottomRoomApplied = bottomRoom;
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.requestApplyInsets();
        }
    }

    private int shownBarsApplied;
    private boolean topRoomApplied;
    private boolean bottomRoomApplied;

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    static final String PIP = "picture-in-picture";
    /** Opt-in: normal AudioTrack path so system audio effects (Dolby, spatial) apply. */
    static final String AUDIO_EFFECTS = "audio-effects";
    private boolean resumed;
    private boolean phone;
    /**
     * The panel is being entered: this activity is new, it was stopped, or Android's screen
     * went off. The next resume wakes iOS to its Lock Screen where Settings asks for it;
     * a pause alone (a dialog, a permission) is not an entry and does not set this.
     */
    private boolean lockEntryPending = true;
    private boolean started;
    private boolean lockReceiverRegistered;
    private final android.content.BroadcastReceiver lockReceiver =
            new android.content.BroadcastReceiver() {
                @Override
                public void onReceive(android.content.Context context, android.content.Intent intent) {
                    if (android.content.Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                        lockEntryPending = true;
                        // Android's screen going off locks iOS too, where its Lock
                        // Screen is asked for; waking it is the return's work.
                        if (panel != null && lockScreen() && !isInPictureInPictureMode())
                            panel.lockGuest();
                    } else if (android.content.Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                        // Unlocked with iDroid in front: wake now. Behind another app, the
                        // entry that follows wakes it, so this only marks it. In
                        // picture-in-picture there is no entry to mark for later.
                        if (resumed && !isInPictureInPictureMode()) {
                            // This broadcast is the entry: consume any pending mark
                            // (a resume that found the keyguard still locked), or a later
                            // pause alone would wake it again.
                            lockEntryPending = false;
                            if (lockScreen() && panel != null) panel.wakeGuest();
                        } else if (!isInPictureInPictureMode()) lockEntryPending = true;
                    }
                }
            };
    /** Settings can flip the switch beside a started panel (split-screen): follow it live. */
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener
            lockPrefChanged = (prefs, key) -> {
                if (!LockScreen.LOCK_PREF.equals(key)) return;
                if (prefs.getBoolean(LockScreen.LOCK_PREF, false)) registerLockReceiver();
                else {
                    unregisterLockReceiver();
                    if (panel != null) panel.cancelGuestLock();
                }
            };

    /** Settings asks for iOS's own Lock Screen on leaving and returning. */
    private boolean lockScreen() {
        return phone && getSharedPreferences("panel", MODE_PRIVATE)
                .getBoolean(LockScreen.LOCK_PREF, false);
    }

    /**
     * Listens for Android's screen going off and the user coming back past its lock, while
     * this activity is started and the Lock Screen is switched on. Stopped, the entry that
     * follows is already marked, so nothing needs to listen in the background.
     */
    private void registerLockReceiver() {
        if (!phone || !started || lockReceiverRegistered) return;
        if (!lockScreen()) return;
        android.content.IntentFilter lock = new android.content.IntentFilter();
        lock.addAction(android.content.Intent.ACTION_SCREEN_OFF);
        lock.addAction(android.content.Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= 33)
            registerReceiver(lockReceiver, lock, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(lockReceiver, lock);
        lockReceiverRegistered = true;
    }

    private void unregisterLockReceiver() {
        if (!lockReceiverRegistered) return;
        unregisterReceiver(lockReceiver);
        lockReceiverRegistered = false;
    }

    private int watchReadyBoot = -1;

    /** Whether this activity gave up its guest before the boot thread got to start it. */
    boolean bootAbandoned() {
        return false;
    }

    private void floatWatchIfReady() {
        if (watchReadyBoot < 0 || !resumed || !hasWindowFocus() || isFinishing() || isDestroyed()
                || isInPictureInPictureMode() || !Kernel.takeWatchLaunch(watchReadyBoot)) return;
        if (!getSharedPreferences("panel", MODE_PRIVATE).getBoolean(WatchActivity.AUTO_FLOAT, false)
                || !pipAllowed(this) || wantsScreenPin() || isScreenPinned()
                || !WatchActivity.available(this) || Kernel.companionRunning(this)) return;
        try {
            startActivity(new android.content.Intent(this, WatchActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                    .putExtra(WatchActivity.AUTO_FLOAT, true));
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            android.util.Log.w("iDroid", "Cannot open companion watch", e);
        }
    }

    static boolean hasPip(android.content.Context c) {
        return c.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    /**
     * Whether a window of this app can enter picture-in-picture now: the device has it and the
     * user has not turned it off for the app (Settings > Apps > Picture-in-picture).
     */
    static boolean pipAllowed(android.content.Context c) {
        if (!hasPip(c)) return false;
        android.app.AppOpsManager ops = c.getSystemService(android.app.AppOpsManager.class);
        if (ops == null) return true;
        int uid = android.os.Process.myUid();
        String op = android.app.AppOpsManager.OPSTR_PICTURE_IN_PICTURE;
        try {
            int mode = Build.VERSION.SDK_INT >= 29 ? ops.unsafeCheckOpNoThrow(op, uid, c.getPackageName())
                    : ops.checkOpNoThrow(op, uid, c.getPackageName());
            return mode != android.app.AppOpsManager.MODE_IGNORED && mode != android.app.AppOpsManager.MODE_ERRORED;
        } catch (RuntimeException e) {
            return true;  // let enterPictureInPictureMode decide
        }
    }

    private boolean wantsPip() {
        return Device.current(this) == Device.PHONE && getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PIP, false);
    }

    // Use the displayed panel, excluding any letterboxing. The guest keeps its boot geometry.
    private android.app.PictureInPictureParams pipParams() {
        android.app.PictureInPictureParams.Builder b = new android.app.PictureInPictureParams.Builder();
        android.graphics.RectF bounds = new android.graphics.RectF();
        panel.screen(bounds);
        if (!bounds.isEmpty()) {
            int[] xy = new int[2];
            // Android 13 QPR1 and later add the window origin. On the first 13 release
            // Shell may instead fall back to the task bounds for an offset split pane.
            if (Build.VERSION.SDK_INT >= 33) panel.getLocationInWindow(xy);
            else panel.getLocationOnScreen(xy);
            bounds.offset(xy[0], xy[1]);
            android.graphics.Rect source = new android.graphics.Rect();
            bounds.round(source);
            // Stay just inside Android's supported interval of 1:2.39 to 2.39:1.
            int ratio = Math.round(10000f * bounds.width() / bounds.height());
            b.setAspectRatio(new android.util.Rational(Math.max(4200, Math.min(23800, ratio)), 10000));
            if (!source.isEmpty()) b.setSourceRectHint(source);
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsPip());
        return b.build();
    }

    private void updatePip() {
        if (Build.VERSION.SDK_INT < 31 || !resumed || panel == null || watch || !hasPip(this)
                || isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        try { setPictureInPictureParams(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    @android.annotation.TargetApi(29)
    @Override
    public void onTopResumedActivityChanged(boolean topResumed) {
        super.onTopResumedActivityChanged(topResumed);
        // 分屏中设置页修改自动画中画后，面板可能一直处于 resumed，切回时不会再走 onResume。
        if (topResumed) updatePip();
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Unpinning can pause the panel for device credentials and return straight
        // here. Only rearm automatic pinning when the user actually leaves.
        pinAttemptedThisVisit = false;
        if (Build.VERSION.SDK_INT >= 31 || panel == null || watch || isFinishing()
                || isInPictureInPictureMode() || !hasPip(this) || !wantsPip()) return;
        try { enterPictureInPictureMode(pipParams()); }
        catch (IllegalStateException | IllegalArgumentException e) { android.util.Log.w("iDroid", "PiP unavailable", e); }
    }

    private void openCameraLink() {
        if (camera != null) { camera.resume(); return; }
        try { camera = new CameraLink(this); }
        catch (java.io.IOException e) { android.util.Log.w("iDroidCamera", "Cannot serve camera", e); }
    }

    /** The window's orientation from what the orientation lock is now (any thread). */
    private void syncRequestedOrientation() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            runOnUiThread(this::syncRequestedOrientation);
            return;
        }
        if (orientationLock != null) applyRequestedOrientation(orientationLock.currentRequestedOrientation());
    }

    private void applyRequestedOrientation(int orientation) {
        if (watch || mac || isFinishing() || isDestroyed() || isInPictureInPictureMode()) return;
        if (orientation != appliedOrientation) {
            appliedOrientation = orientation;
            panel.setPortraitLocked(orientation == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            int previous = getRequestedOrientation();
            setRequestedOrientation(orientation);
            android.view.Display display = currentDisplay();
            android.util.Log.i("iDroid", "orientation window requested=" + orientation
                    + " previous=" + previous
                    + " config=" + getResources().getConfiguration().orientation
                    + " displayRotation=" + (display != null ? display.getRotation() : -1));
        }
    }

    private void syncPerformanceOverlay(boolean inPip) {
        if (performance == null) return;
        boolean hidden = !resumed || inPip
                || (macControls != null && (macControls.isBarOpen() || macControls.isBlackedOut()));
        performance.sync(hidden);
    }
    @Override
    public void onPictureInPictureModeChanged(boolean small, android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        // 画中画和窗口焦点回调的顺序因系统而异，缩小时立即停止采集。
        if (mic != null) mic.focus(!small && resumed && hasWindowFocus());
        bluetooth.focus(resumed && hasWindowFocus() && !small);
        if (panel == null) return;
        if (quickActions != null) quickActions.setActive(resumed && !small);
        // The panel and audio stay connected until onStop. Release capture while minimized.
        if (small) {
            inputFocus(false);
            if (bootHelp != null) bootHelp.hide();
            syncPerformanceOverlay(true);
            lockEntryPending = false;  // no stale entry to replay after picture-in-picture
            panel.cancelTouches();
            if (camera != null) camera.pause();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            // On while iOS's screen is (PanelView.onPower); off, Android's timeout applies.
            if (panel.isPanelOn()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (orientationLock != null) applyRequestedOrientation(orientationLock.currentRequestedOrientation());
            if (resumed) {
                if (!watch) {
                    inputFocus(panelHasFocus());
                    openCameraLink();
                }
                applyImmersiveMode();
                updatePip();
                syncPerformanceOverlay(false);
            }
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (link != null) link.refreshDisplayRotation();
        if (motionLink != null) motionLink.refreshDisplay(this);
        syncGuestDisplay();
        if (newConfig.densityDpi != lastDensityDpi) {
            lastDensityDpi = newConfig.densityDpi;
            if (panel != null) panel.onDensityChanged();
            if (watchCase != null) watchCase.onDensityChanged();
            if (mac && macRoot != null && macControls != null) rebuildMacControls();
        }
        if (mac && macControls != null) macControls.updateHardwareKeyboard(newConfig);
        if (panel != null && !mac && !watch) panel.syncRotation();
    }

    private void applyPanelBrightness() {
        if (macControls != null && macControls.isBlackedOut()) {
            WindowBrightness.setBlackout(this, true);
            return;
        }
        if (tvControls != null && tvControls.isDark()) {
            WindowBrightness.setBlackout(this, true);
            return;
        }
        if (panel != null) panel.applyBrightness(this);
        else WindowBrightness.apply(this);
    }

    /**
     * Settings flipped "Use guest brightness": re-apply on the visible panel. GUEST is already
     * re-read on every IDPW apply (SharedPreferences cache); this only covers the gap until the
     * next event / onResume. No listener — one call per toggle.
     */
    static void refreshBrightnessFromPrefs() {
        MainActivity a = visible == null ? null : visible.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        a.runOnUiThread(a::applyPanelBrightness);
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        bluetooth.input();
    }

    /**
     * One UI (Samsung DeX above all) keeps the Meta key's shortcuts for itself: Meta+Tab, +D,
     * +N, +Space... never reach the app. macOS's Command key is that key, so the Mac asks for
     * them while it is in front (SemWindowManager.requestMetaKeyEvent). Elsewhere: nothing.
     */
    private void requestMetaKeys() {
        try {
            Class<?> c = Class.forName("com.samsung.android.view.SemWindowManager");
            Object wm = c.getMethod("getInstance").invoke(null);
            c.getMethod("requestMetaKeyEvent", android.content.ComponentName.class, boolean.class)
                    .invoke(wm, getComponentName(), true);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // Not One UI, or a version without it.
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isFinishing() && (AppLanguage.needsRefresh(this)
                || appliedThemeMode != ThemePrefs.mode(this))) {
            if (pendingQuickActions) {
                recreatePendingQuickActions = true;
                pendingQuickActions = false;
            }
            recreate();
            return;
        }
        resumed = true;
        if (batteryDialog != null && Setup.batteryUnrestricted(this)) {
            batteryDialog.dismiss();
            batteryDialog = null;
        }
        refreshPowerState();
        bluetooth.focus(hasWindowFocus() && !isInPictureInPictureMode());
        syncGuestDisplay();
        syncDisplayRefreshRate();
        if (quickActions != null) quickActions.setActive(!isInPictureInPictureMode());
        if (mic != null) mic.focus(hasWindowFocus() && !isInPictureInPictureMode());
        if (mac && panel != null) panel.reloadMacPrefs();
        if (mac) requestMetaKeys();
        if (mac && macControls != null) {
            macControls.reloadPrefs();
            macControls.updateHardwareKeyboard(getResources().getConfiguration());
        }
        if (panel != null && !isInPictureInPictureMode()) {
            inputFocus(panelHasFocus());
            openCameraLink();
        }
        updatePip();
        applyPanelBrightness();
        applyImmersiveMode();
        if (panel != null) panel.refreshGestureExclusion();
        syncPerformanceOverlay(isInPictureInPictureMode());
        registerLockReceiver();
        maybePinScreen();
        if (lockEntryPending) {
            lockEntryPending = false;
            if (lockScreen() && !isInPictureInPictureMode()) {
                android.app.KeyguardManager keyguard =
                        getSystemService(android.app.KeyguardManager.class);
                if (keyguard != null && keyguard.isKeyguardLocked())
                    lockEntryPending = true;  // user-present wakes it, not this resume
                else if (panel != null) panel.wakeGuest();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(android.os.Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("pin_attempted", pinAttemptedThisVisit);
        out.putBoolean("pending_quick_actions", pendingQuickActions || recreatePendingQuickActions);
    }

    @Override
    protected void onPause() {
        resumed = false;
        bluetooth.focus(false);
        returnKey.cancel();
        inputFocus(false);
        volumeKeys.cancel();
        if (panel != null) panel.cancelTouches();
        if (bootHelp != null) bootHelp.hide();
        if (performance != null) performance.stop();
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (mic != null) mic.focus(false);
        pendingQuickActions = false;
        if (quickActions != null) quickActions.setActive(false);
        super.onPause();
    }

    private final VolumeKeys volumeKeys = new VolumeKeys() {
        @Override void delay(boolean start) {
            if (start) volumeHandler.postDelayed(this, CHORD_MS);
            else volumeHandler.removeCallbacks(this);
        }
        @Override void key(int usage, boolean down) { link.key(usage, down); }
        @Override void chord(int... changes) { link.consumerChord(changes); }
    };

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        View decor = getWindow().peekDecorView();
        if (mic != null) mic.focus(resumed && hasFocus && !isInPictureInPictureMode());
        bluetooth.focus(resumed && hasFocus && !isInPictureInPictureMode());
        if (hasFocus) GuestClipboard.onPanelFocus(this);
        inputFocus(panelHasFocus() && resumed && !isInPictureInPictureMode());
        if (hasFocus) {
            if (decor != null) decor.removeCallbacks(releaseKeysIfUnfocused);
            applyPanelBrightness();
            if (pendingQuickActions) {
                pendingQuickActions = false;
                quickActions.show();
            } else floatWatchIfReady();
            applyImmersiveMode();
            if (panel != null) panel.refreshGestureExclusion();
            maybePinScreen();
        } else {
            returnKey.cancel();
            volumeKeys.cancel();
            if (!panelHasFocus() && panel != null) panel.cancelTouches();
            if (macControls != null) scheduleKeyRelease();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        startGeneration++;
        volumeHandler.removeCallbacks(stopLinkWhenLockSettles);  // back: the link stays
        linkRetiring = false;
        if (watch && panel != null && link != null) timerWake = new WatchTimerWake(this, panel, link);
        if (displayManager != null) {
            if (Build.VERSION.SDK_INT >= 36) registerDisplayListenerApi36();
            else displayManager.registerDisplayListener(displayListener, volumeHandler);
        }
        if (Build.VERSION.SDK_INT >= 29) registerThermalListener();
        android.content.IntentFilter powerSaveFilter = new android.content.IntentFilter(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(powerSaveMode, powerSaveFilter, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(powerSaveMode, powerSaveFilter);
        registerLockReceiver();
        refreshPowerState();
        if (orientationLock != null) orientationLock.start();
        android.view.Display startDisplay = currentDisplay();
        lastDisplayRotationState = displayRotationState(startDisplay);
        if (panel != null && !mac && !watch) panel.syncRotation();
        syncDisplayRefreshRate(startDisplay);
        final android.content.Context app = getApplicationContext();
        final PanelLink startLink = link;
        final int generation = startGeneration;
        // Seed the phone's ringer position before starting the boot thread so
        // PanelLink's connect handshake never sends its default (ring=true) ahead
        // of the actual Android ringer mode (#1103).
        startLink.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        AudioLink held = BackgroundService.takeAudio();  // it played on while the panel was away
        final AudioLink startSound = held != null ? held : new AudioLink();
        sound = startSound;
        syncGuestDisplay();
        if (!watch) {
            getSystemService(android.hardware.input.InputManager.class).registerInputDeviceListener(inputDevices, volumeHandler);
            inputDevicesChanged();
        }
        new Thread(() -> {  // (it looks for a running system at its panel socket first)
            if (Kernel.ended()) Kernel.awaitPhantomKill(Kernel.generation(), 1500);
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            BootStats previous = Kernel.stats;
            // The service follows the guest, not the Activity connection. Keep the
            // decision with boot so an old failure cannot stop a newer guest.
            synchronized (Kernel.class) {
                if (bootAbandoned()) return;
                Kernel.DisplayFailure failure = Kernel.displayFailure();
                if (failure != null) {
                    end.onFailure(failure.ran, false, failure.detail);
                    return;
                }
                if (Kernel.needsSetup(app)) {
                    runOnUiThread(() -> openSetup(startLink, generation));
                    return;
                }
                Kernel.State state = Kernel.boot(app);
                if (state != Kernel.State.RUNNING) {
                    BackgroundService.stop();
                    boolean gpu = state == Kernel.State.FAILED && Kernel.gpuRequired();
                    runOnUiThread(() -> showBootFailure(startLink, generation, state, gpu));
                    return;
                }
                if (bootAbandoned()) return;  // its stop is waiting for this lock
                BackgroundService.start(app);
                // Under the lock, as Kernel reports a failure: one of this boot's, however
                // early, comes after this and stays.
                panel.clearFailure(first || Kernel.started());
                if (first)
                    panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
            }
            // Boot has selected (or restored) the effective Mac geometry.
            if (Device.current(app) == Device.MAC) {
                IosFiles.rootsChanged(app);
                runOnUiThread(() -> {
                    if (link == startLink && !startLink.stopped() && !isFinishing() && !isDestroyed())
                        syncGuestDisplay();
                });
            }
            // A reconnect skips GuestFiles.install. Never create input for a running guest.
            if (MicLink.available(app)) {
                runOnUiThread(() -> {
                    // onStop retired this connection, or a quick restart superseded
                    // this boot thread (same link kept up for a settling lock).
                    if (!bootCallbackCurrent(startLink, generation)) return;
                    mic = new MicLink(this);
                    mic.focus(resumed && hasWindowFocus() && !isInPictureInPictureMode());
                });
            }
            BootStats current = Kernel.stats;
            panel.observe(startLink, current, previous != current);
            if (orientationLock != null) orientationLock.onBootObserved(current, previous != current);
            startLink.start(PanelLink.socketPath(app));
            startSound.start(app, AudioLink.socketPath(app));
            if (homeReady != null) {
                // A new boot has now removed the previous marker. onStop retires the link
                // before stopping these watches; check it under the same lock as stop().
                synchronized (homeReady) {
                    if (!startLink.stopped() && !linkRetiring) homeReady.start();
                }
            }
        }, "boot").start();
        if (!isInPictureInPictureMode()) openCameraLink();
        haptics = HapticLink.open(this, startSound::outputLatencyMs);
        volume = new VolumeLink(new java.io.File(Kernel.home(this), "volume.sock").getPath(),
                this::onGuestVolume, mac ? this::syncMacVolume : this::decideReturn);
        linkDecided = false;  // the answer comes with this connection, before one of its records
        volume.start();
        // Android remembers each output's volume. On iOS, let volumePoll report
        // the new level instead of copying the speaker level to a headset.
        audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
        volumeHandler.postDelayed(volumePoll, 1000);
        android.content.IntentFilter ringer = new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(ringerMode, ringer, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(ringerMode, ringer);
        if (external != null) external.start();
        if (Device.current(this) == Device.PHONE) motionLink = MotionLink.start(this);
        Device cur = Device.current(this);
        if (cur.ios() || cur == Device.MAC) LocationLink.start(this);  // while iDroid is in front (where the permission is granted)
        CellularLink.start(this);  // the same for the phone's SIM cards, where the user turned that on
        // What iOS puts in On My iPhone > Send to Android, in Download/iOS.
        if (Device.current(this).ios()) SendToAndroid.start(this);
    }

    /**
     * A boot thread's callback still owns the activity: same link (onStop may keep it
     * up while a lock settles, so identity alone is not enough), not retiring, no
     * newer start, and the activity still started and alive. Main thread.
     */
    private boolean bootCallbackCurrent(PanelLink startLink, int generation) {
        return link == startLink && !linkRetiring && generation == startGeneration
                && started && !isFinishing() && !isDestroyed();
    }

    private void openSetup(PanelLink startLink, int generation) {
        if (!bootCallbackCurrent(startLink, generation)) return;
        if (WatchActivity.companion) {
            android.widget.Toast.makeText(this, R.string.companion_failed, android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        startActivity(new android.content.Intent(this, SetupActivity.class)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
        finish();
    }

    private void showBootFailure(PanelLink startLink, int generation,
            Kernel.State state, boolean gpu) {
        if (!bootCallbackCurrent(startLink, generation)) return;
        if (WatchActivity.companion) {
            android.widget.Toast.makeText(this, R.string.companion_failed, android.widget.Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        Device device = Device.current(this);
        String detail;
        if (state == Kernel.State.NO_FIRMWARE)
            detail = getString(R.string.first_boot_no_firmware);
        else if (gpu)
            detail = device.words(getString(R.string.gpu_start_failed)).toString();
        else
            detail = getString(R.string.settings_title) + " → " + getString(R.string.settings_logs);
        panel.showFailure(device.words(getString(R.string.status_failed)).toString(), detail);
        if (gpu) {
            // The guide checks GPU support separately and offers a retry.
            startActivity(new android.content.Intent(this, SetupActivity.class).putExtra(SetupActivity.GPU_STEP, true)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
        }
    }

    /**
     * The phone's ringer mode, as iOS's ring/silent switch: silent or vibrate is the switch at
     * silent. A phone with no switch would otherwise be taken for one at silent.
     */
    private final android.content.BroadcastReceiver ringerMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
            link.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        }
    };

    private final android.content.BroadcastReceiver powerSaveMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
            powerSave = powerManager != null && powerManager.isPowerSaveMode();
            syncDisplayRefreshRate();
        }
    };

    /** The phone's own volume, to iOS: only a change, and not while iOS's is landing. */
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            panel.sampleFrames();
            syncDisplayRefreshRate();
            if (bootHelp != null && resumed && !isInPictureInPictureMode()) bootHelp.update();
            float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
            boolean landing = android.os.SystemClock.uptimeMillis() - guestAt < 1500;
            // Not before the answer to whose volume is newer: until then the phone's step is
            // not the one iOS is to get.
            if (linkDecided && volumeAtHide < 0 && !landing
                    && (sentVolume < 0 || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                saveSentVolume(v);
                // What the Mac's volume now is: a route change reapplying the level from before
                // would restore it, not this one.
                if (mac) guestVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000);
        }
    };

    /** Retain the existing route-change policy on macOS and watchOS. */
    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { update(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { update(); }
        private void update() {
            if (!watch && !mac && sound != null) sound.devicesChanged(MainActivity.this);
            if (mac || watch) applyGuestVolume();
        }
    };

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && camera != null)
            camera.permissionResult(results.length != 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        else if (request == LocationLink.REQUEST) {
            Device cur = Device.current(this);
            if (cur.ios() || cur == Device.MAC)
                LocationLink.start(this);
            if (cur == Device.MAC)
                WifiLink.refresh();
        } else if (request == BluetoothPower.PERMISSION)
            bluetooth.permissionResult(results.length > 0);
        else if (request == BluetoothPairing.PERMISSION)
            bluetooth.pairing.permissionResult(results.length > 0
                    && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    @Override
    protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        if (request == BluetoothPower.ENABLE) bluetooth.enableResult(result == RESULT_OK);
        else if (request == BluetoothPairing.DISCOVERABLE) bluetooth.pairing.result(result);
    }

    /** Seeds macOS with Android's current media volume whenever the volume link connects. */
    private void syncMacVolume() {
        volumeAtHide = -1;  // answered here: the phone's volume is the Mac's
        float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
        sentVolume = v;
        saveSentVolume(v);
        // The Mac has just been seeded: the level the kernel kept from before the connection
        // is older than that seed and is not to be applied on top of it.
        muteReplay = true;
        guestVolume = v;
        VolumeLink l = volume;
        if (l != null) l.set(v);
        linkDecided = true;  // published when the seed is out: no poll interleaves the answer
    }

    /**
     * A link came up, before it reads a record: whose volume is the newer one? The phone's,
     * if it was changed while iOS's was not being applied (iDroid behind, or this app started
     * again); otherwise iOS's, and the kernel's replay of it stands. The answer to the phone's
     * side keeps the replay from being applied: it is the level from before the answer.
     */
    private void decideReturn() {
        muteReplay = false;  // per connection: a flag left from the last one is not this one's
        int step = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        int atHide = volumeAtHide;
        volumeAtHide = -1;  // the question is answered once, for this link
        try {
            // The phone's level when iOS's was last the one applied: the step at iDroid
            // going behind, or — after a process that died there has no such field — the
            // one it last told iOS.
            int known;
            if (atHide >= 0) known = atHide;
            else if (sentVolume >= 0) known = Math.round(sentVolume * maxVolume);
            else return;  // nothing was ever applied: there is nothing to prefer
            if (step == known) return;  // changed nothing outside: iOS's replay stands
            // The phone's level is the newer one: it is what iOS gets, and the replay of the
            // level from before it is not to be applied.
            muteReplay = true;
            guestVolume = step / (float) maxVolume;
            sentVolume = guestVolume;
            saveSentVolume(guestVolume);
            VolumeLink l = volume;
            if (l != null) l.set(guestVolume);
        } finally {
            linkDecided = true;  // published when the answer is out: no poll interleaves it
        }
    }

    private void saveSentVolume(float v) {
        getSharedPreferences("volume", MODE_PRIVATE).edit().putFloat("sent", v).apply();
    }

    /**
     * iOS's volume: the phone's media volume follows it, so the sound heard is the volume the
     * iOS HUD shows (the keys are iOS's, and its HUD is the one that appears).
     */
    private void onGuestVolume(float v, boolean replay) {
        if (replay) {
            if (muteReplay) {
                muteReplay = false;  // the level from before the answer: the phone's is newer
                return;
            }
        } else if (muteReplay) {
            muteReplay = false;  // no replay came: a record of iOS's own is not one to drop
        }
        guestVolume = v;
        guestAt = android.os.SystemClock.uptimeMillis();
        sentVolume = v;  // what the phone has now came from iOS
        saveSentVolume(v);
        applyGuestVolume();
    }

    /** Apply a guest volume change to Android's current media stream. */
    private void applyGuestVolume() {
        if (!linkDecided) return;  // nothing is to be applied before this link's answer
        float v = guestVolume;
        if (v < 0) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != step)
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0);
    }

    /** How often a settling lock re-checks whether its link may retire (see onStop). */
    private static final long LOCK_SETTLE_CHECK_MS = 1000;

    // The link is only being kept up for a settling lock (see onStop): boot
    // callbacks from it are stale, as if onStop had retired it at once.
    private boolean linkRetiring;
    private int startGeneration;  // main thread: bumped each onStart; boot callbacks capture it

    private long lockRetiringSince;  // main thread: when the settling lock kept the link

    private final Runnable stopLinkWhenLockSettles = this::stopLinkWhenLockSettles;

    private void stopLinkWhenLockSettles() {
        if (started || isDestroyed()) return;
        // Keep the link while the lock want is inside its reconciliation window: a
        // report slower than any fixed deadline must still reach the gate, or iOS
        // is stranded awake. LockScreen.lockLinkMayRetire bounds the wait.
        boolean pending = panel != null && panel.guestLockPending();
        long retiringFor = android.os.SystemClock.uptimeMillis() - lockRetiringSince;
        if (LockScreen.lockLinkMayRetire(pending, retiringFor)) stopLink();
        else volumeHandler.postDelayed(stopLinkWhenLockSettles, LOCK_SETTLE_CHECK_MS);
    }

    /** Retires the panel link and leaves a fresh one for the next start. Main thread. */
    private void stopLink() {
        linkRetiring = false;
        link.stop();
        link = new PanelLink(panel, this, gamepad);
        panel.setLink(link);
    }

    @Override
    protected void onStop() {
        Kernel.DisplayFailure failure = displayedFailure;
        if (failure != null && Kernel.onEnd == end)
            failure.leave(isChangingConfigurations() || recreatingAfterRestart);
        if (timerWake != null) { timerWake.stop(); timerWake = null; }
        started = false;
        lockEntryPending = true;  // coming back from here is an entry
        if (panel != null) {
            // Leaving for another app locks iOS, where its Lock Screen is asked for.
            // Picture-in-picture is still in front of the user, so it is not leaving,
            // and neither is recreation (rotation, theme): the replacement activity
            // is the same visit, and a lock press here would land under it.
            if (lockScreen() && !isInPictureInPictureMode() && !isChangingConfigurations())
                panel.lockGuest();
        }
        unregisterLockReceiver();
        bluetooth.stop();
        if (mic != null) { mic.focus(false); mic = null; }
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(releaseKeysIfUnfocused);
        if (macControls != null) macControls.releaseAllKeys();
        volumeKeys.cancel();
        if (motionLink != null) { motionLink.release(); motionLink = null; }
        LocationLink.stop(this);
        CellularLink.stop();
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        if (Build.VERSION.SDK_INT >= 29) unregisterThermalListener();
        lastDisplayRotationState = -1;
        if (orientationLock != null) orientationLock.stop();
        if (camera != null) camera.pause();
        if (haptics != null) { haptics.close(); haptics = null; }
        volumeHandler.removeCallbacks(volumePoll);
        volumeAtHide = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        panel.sampleFrames();
        audio.unregisterAudioDeviceCallback(deviceCallback);
        unregisterReceiver(ringerMode);
        unregisterReceiver(powerSaveMode);
        if (!watch) {
            getSystemService(android.hardware.input.InputManager.class).unregisterInputDeviceListener(inputDevices);
            inputFocus(false);
        }
        if (volume != null) volume.stop();
        if (sound != null && !(visible == self && BackgroundService.keepAudio(sound))) sound.stop();
        if (panel != null && panel.guestLockPending()) {
            // A lock asked for above is still settling (a quick wake-and-leave): the
            // link must stay up to hear the power report and press if iOS finished
            // waking behind the user, or the pending lock is stranded on a dead link
            // and iOS stays unlocked. Bounded; onStart cancels it if the user returns.
            linkRetiring = true;
            lockRetiringSince = android.os.SystemClock.uptimeMillis();
            volumeHandler.postDelayed(stopLinkWhenLockSettles, LOCK_SETTLE_CHECK_MS);
        } else {
            stopLink();
        }
        if (homeReady != null) homeReady.stop();
        if (external != null) external.stop();
        hasSyncedRefresh = false;
        powerSave = false;
        thermalStatus = 0;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        // A replacement activity owns the guest now: a settling lock or deferred
        // link stop from this one must not lock its guest or retire its link.
        volumeHandler.removeCallbacks(stopLinkWhenLockSettles);
        if (panel != null) panel.cancelGuestLock();
        if (linkRetiring) stopLink();
        if (phone) getSharedPreferences("panel", MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(lockPrefChanged);
        unregisterLockReceiver();
        if (visible == self) visible = null;
        self.clear();
        if (Kernel.onEnd == end) Kernel.onEnd = null;
        if (camera != null) { camera.close(); camera = null; }
        if (keyCapture != null) { keyCapture.stop(); keyCapture = null; }
        if (batteryDialog != null) { batteryDialog.dismiss(); batteryDialog = null; }
        if (mac && isFinishing()) ExternalDisplay.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
        super.onDestroy();
    }
}
