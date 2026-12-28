// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * iOS on this device: ikernel (the native library libikernel.so of this package, an
 * executable) running the firmware in the app's data directory, launchd first. Its
 * processes are children of the app's process and share its identity and sandbox. So is
 * the GPU's host (Gpu), started before them where the device has a GPU for it.
 */
final class Kernel {
    private static final String TAG = "iDroid";
    private static final long PANEL_GONE_MS = 5000;  // for a killed system's panel link to close
    private static final long PHANTOM_SETTLE_MS = 300;  // wait for PhantomProcessList trimming to finish
    static final String DEFAULT_SERIAL = "F2LXJ0NN0D27";
    /**
     * In the "panel" preferences: how the phone boots with iOS's Dynamic Island, "off" (the
     * iPhone 14's notch), "activities" (the island, shown with Live Activities) or "always"
     * (also its idle pill): --dynamic-island's mode.
     */
    static final String DYNAMIC_ISLAND = "dynamic_island_mode";
    private static final String DEFAULT_PAD_SERIAL = "F2LXJ0NN0J31";
    private static final String DEFAULT_MAC_SERIAL = "C02MAC00IDRD";
    private static final String DEVICE_IDENTITY_PATH = "private/var/db/idroid/device-identity";
    static final int MAX_SERIAL_LENGTH = 32;
    private static final String SERIAL_FIRST = "CDFGHJKMNP";
    private static final String SERIAL_CHARS = "0123456789ACDEFGHJKLMNPQRTUVWXYZ";
    static volatile BootStats stats;
    private static volatile String activeMacPanelSpec;
    private static volatile File lastMacPanelFile;
    private static Process process;  // the first ikernel process (launchd), if this app process started it
    private static VideoDecoderLink video;  // owned by this boot, not by an Activity
    private static boolean shuttingDown;  // terminal for this app process, guarded by Kernel.class
    private static volatile int generation;  // one more for each boot, to tell a watcher its boot is gone
    private static volatile int floatWatchBoot = -1;
    private static volatile int carPlayBluetoothBoot = -1;
    private static final Object bootLock = new Object();  // a boot beginning and a watcher reporting do not cross
    private static final Object exitLock = new Object();  // guards unexpected-exit analysis per boot
    private static int analyzedBoot;
    private static int phantomKilledBoot;

    /** A system an earlier app process booted: watchReattached looks after launchd's end. */
    private static final class Reattached {
        final int boot;  // the generation its watcher belongs to
        final long[] launchd;  // pid and start time, or null: not found

        Reattached(int boot, long[] launchd) {
            this.boot = boot;
            this.launchd = launchd;
        }
    }

    private static Reattached reattached;  // guarded by Kernel.class; of the past where its boot is not `generation`
    private static volatile int shownBoot = -1;  // the generation whose iOS the panel showed with no BootStats

    enum State { NO_FIRMWARE, RUNNING, FAILED }

    /** The last boot needed a working GPU host. Setup checks the device separately. */
    private static volatile boolean gpuRequired;

    static boolean gpuRequired() {
        return gpuRequired;
    }

    private Kernel() { }

    /** The directory of the device the app is now (Device): files/ for the phone. */
    static File home(Context c) {
        return Device.current(c).home(c);
    }

    /** Is the firmware's root file system in place (scripts/demo.sh puts it there)? */
    static boolean hasFirmware(Context c) {
        return new File(home(c), "root/sbin/launchd").exists();
    }

    /** Boots iOS unless it is running already (from this or an earlier app process). */
    static synchronized State boot(Context c) {
        if (shuttingDown || displayFailure() != null) return State.FAILED;
        if (WatchActivity.companion) {
            return WatchActivity.locked(c, () -> {
                if (!WatchActivity.available(c) || !panelAnswers(new File(c.getFilesDir(), "panel.sock")))
                    return State.FAILED;
                return boot(c, false);
            });
        }
        return boot(c, false);
    }

    /**
     * Whether no guest is running and the setup guide must run before starting one again
     * (for example, after phantom-process recovery cleared a stale ADB confirmation).
     * Preserves reconnects to an already-running guest and returns false while shutting down.
     */
    static synchronized boolean needsSetup(Context c) {
        if (shuttingDown) return false;
        if (process != null && process.isAlive()) return false;
        if (!Setup.needed(c)) return false;
        if (hasFirmware(c) && runsWithoutHandle(c)) return false;
        synchronized (bootLock) { ++generation; }
        shutdown(c);
        return true;
    }

    static synchronized State safeBoot(Context c) throws IOException {
        if (shuttingDown) return State.FAILED;
        if (Device.current(c) != Device.PHONE || !hasFirmware(c) || Setup.needed(c))
            throw new IOException(c.getString(R.string.safe_setup));
        if (DownloadService.running())
            throw new IOException(c.getString(R.string.settings_device_busy));
        if (Installer.busy())
            throw new IOException(c.getString(Installer.busyMessage()));
        // Safe mode draws on the CPU: a way around a GPU setting that went wrong, not a way
        // to run iOS where the GPU cannot draw for it.
        if (!Gpu.cpuAllowed(c, home(c))) {
            Gpu.Probe probe = Gpu.probe(c);
            if (probe.cpuRendering())
                throw new IOException(c.getString(!Gpu.supportsHost() ? R.string.gpu_required_android
                        : probe == Gpu.Probe.REFUSED ? R.string.gpu_required : probe.message(Device.PHONE, false)));
        }
        offline(c);
        return boot(c, true);
    }

    private static State boot(Context c, boolean safe) {
        if (!hasFirmware(c)) return State.NO_FIRMWARE;
        if (Device.current(c) == Device.PHONE) GuestAirDrop.start(c);
        if (process != null && process.isAlive()) {
            if (Device.current(c).wifiBridge()) WifiLink.start(c);
            return State.RUNNING;
        }
        gpuRequired = false;
        ExitReport.finish();
        NetworkLink.start(c, home(c));
        AndroidFolder.start(c, Device.current(c));
        if (runsWithoutHandle(c)) {
            Device current = Device.current(c);
            if (current == Device.MAC) activeMacPanelSpec = savedMacPanelSpec(c);
            if ((current == Device.PHONE || current == Device.MAC) && video == null)
                video = VideoDecoderLink.reattach(home(c), current == Device.MAC);
            // A recreated :watch process finds its guest still running: the clock relay
            // starts again only in a process that boots or reattaches, so restore it here
            // with the alarm choice that guest booted with.
            if (WatchActivity.companion) resumeClockRelay(c, new File(home(c), CLOCK_BOOT));
            if (current.wifiBridge()) WifiLink.start(c);
            reattach(c.getApplicationContext(), new File(home(c), "ikernel.reboot"));
            return State.RUNNING;
        }
        WifiLink.stop();
        synchronized (bootLock) {
            stopForBoot(c);  // what is left of a boot that no longer serves the panel
            ++generation;  // a watcher of the last boot's end belongs to that one, not this
        }
        BootStats boot = new BootStats(android.os.SystemClock.elapsedRealtime(), DisplayLink.frames());
        stats = boot;
        File home = home(c);
        Device device = Device.current(c);
        java.util.List<String> extra = safe ? java.util.Collections.emptyList() : lines(new File(home, "ikernel.args"));
        // Before the options below are taken out: any kernel option makes this a custom boot.
        boolean customArgs = !extra.isEmpty();
        BootStats.CarPlayMode carPlay = BootStats.takeCarPlay(extra);
        if (!device.ios() && !device.tvos()) extra = BootStats.withoutPhonePackageFlags(extra);
        java.util.List<String> decoders = takeDecoderOptions(extra, device == Device.MAC);
        String customSerial = serial(c);
        String bootSerial = resolveBootSerial(defaultSerial(c), customSerial, extra);
        SafeModeNotice.forget(c);
        HomeReady.forget(c);  // the new system says again when its Home Screen is up
        OrientationLockSync.forget(c);
        new InstallJobs(home).discardPreviews();
        String panelSocket = PanelLink.socketPath(c).getPath();
        java.util.List<String> program = safe ? java.util.Collections.emptyList() : lines(new File(home, "ikernel.run"));
        if (device == Device.PHONE && program.isEmpty() && panelEnabled(extra, panelSocket))
            boot.watchPhone(Setup.firstBoot(c));
        String ikernel = c.getApplicationInfo().nativeLibraryDir + "/libikernel.so";
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(ikernel);
        cmd.add("--root");
        cmd.add(new File(home, "root").getPath());
        // The panel and the speaker on sockets in the app's own directory, not TCP ports on
        // 127.0.0.1 that any program on the phone could connect to (#1521) or already hold
        // (#114). --panel-port in ikernel.args opens TCP too, for tools/panel.py.
        cmd.add("--panel-port");
        cmd.add("0");
        cmd.add("--panel-socket");
        cmd.add(panelSocket);
        cmd.add("--audio-socket");
        cmd.add(AudioLink.socketPath(c).getPath());
        cmd.add("--battery-socket");
        cmd.add(BatteryLink.socketPath(c).getPath());
        cmd.add("--torch-socket");
        cmd.add(TorchLink.socketPath(c).getPath());
        boolean callBridge = device == Device.PHONE && !safe && CallLink.optedIn(c) && CallLink.granted(c);
        if (callBridge) {
            cmd.add("--call-socket");
            cmd.add(CallLink.socketPath(c).getPath());
        }
        // Let iOS own its Bluetooth switch even before Android grants radio access.
        boolean bluetooth = device == Device.PHONE && !safe && BluetoothLink.supported(c);
        boolean regularPhone = bluetooth && android.os.Build.VERSION.SDK_INT >= 36 && program.isEmpty();
        CarPlay.configure(c, regularPhone && carPlay == BootStats.CarPlayMode.DISPLAY);
        if (bluetooth) {
            cmd.add("--bluetooth-socket");
            cmd.add(BluetoothLink.path(c).getPath());
        }
        if (device.wifiBridge()) {
            cmd.add("--wifi-socket");
            cmd.add(WifiLink.socketPath(c).getPath());
            Keyboard.bootArguments(cmd);
            MouseState.bootArguments(cmd, Mouse.devices());
            Gamepad.bootArguments(cmd);
        }
        // Read once so a change during startup takes effect on the next boot.
        File root = new File(home, "root");
        android.content.SharedPreferences panelPrefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE);
        boolean camera = device != Device.PHONE || !safe && panelPrefs.getBoolean(CameraLink.ENABLED, true);
        // Keep --packages enabled on non-safe iOS/tvOS boots so first-time online bootstrap
        // installation (postinst /bin/sh scripts and in-session terminal spawns) works without
        // a reboot; all --packages paths are no-ops when no bootstrap root exists, and --tweaks
        // stays gated separately below on an installed bootstrap + explicit opt-in.
        boolean packages = !safe && (device.ios() || device == Device.TV);
        PhoneDisplay display = null, lighter = null;
        String macPanelSpec = null;
        if (device == Device.PHONE) {
            android.content.SharedPreferences prefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE);
            int quality = prefs.getInt(PhoneDisplay.SCALE, 3);
            int points = prefs.getInt(PhoneDisplay.WIDTH, 390);
            try {
                display = Device.phoneDisplay(c, points, quality).effective(extra);
                // Drawn on the CPU, every pixel is the processor's to draw and the link's to
                // carry: the same layout at 2x has 4/9 of 3x's. --phone-display in
                // ikernel.args still decides either.
                lighter = Device.phoneDisplay(c, points, 2).effective(extra);
            } catch (IllegalArgumentException e) {
                return launchFailed(c, boot, "Invalid phone display option", e);
            }
        } else if (device == Device.MAC) {
            // fwprep job (in GuestFiles.install) writes the macOS display override from
            // mac-panel, so record the effective geometry, including any valid --panel
            // override in ikernel.args, before guestPrep runs.
            macPanelSpec = effectiveMacPanelSpec(c, extra);
            saveMacPanelSpec(c, macPanelSpec);
        }
        String islandOverride = device == Device.PHONE ? BootStats.dynamicIslandOverride(extra) : null;
        String islandMode = device == Device.PHONE
                ? BootStats.resolveDynamicIslandMode(panelPrefs.getString(DYNAMIC_ISLAND, "off"), extra)
                : "off";
        boolean islandFill = "always".equals(islandMode);
        // Guest file staging, fwprep helpers, and locale sync touch different paths from gpu-host
        // startup; overlap them on a worker thread and join before reading camera/package state.
        Runnable guestPrep = () -> {
            // A safe boot leaves the Lock Screen off, so recovery is never behind a
            // passcode the user may not be able to type.
            boolean lockScreen = device == Device.PHONE && !safe
                    && panelPrefs.getBoolean(LockScreen.LOCK_PREF, false);
            GuestFiles.install(c, root, camera, packages, islandFill, lockScreen, callBridge);
            syncAppliedSerial(home, bootSerial);
            if (device.ios()) Locales.apply(c, root);  // Android's languages, region, clock format
        };
        Gpu.Launch graphics;
        if (safe) {
            guestPrep.run();
            graphics = Gpu.Launch.NONE;
        } else {
            Thread prepThread = new Thread(guestPrep, "guest-prep");
            prepThread.start();
            Runnable awaitPrep = () -> BootWait.joinUninterruptibly(prepThread);
            try {
                graphics = Gpu.start(c, home, display, lighter, camera, awaitPrep);
            } finally {
                awaitPrep.run();
            }
        }
        java.util.List<String> gpu = graphics.options;
        // The worker can disable the display if the APK lacks the encoder.
        boolean displayReady = CarPlay.enabled(c);
        boolean enableIap = regularPhone && (carPlay == BootStats.CarPlayMode.BLUETOOTH || displayReady);
        if (enableIap) cmd.add(displayReady ? "--carplay" : "--carplay-bluetooth");
        boolean tweaks = packages
                && panelPrefs.getBoolean(DaemonClient.TWEAKS_ENABLED + device.model, false)
                && DaemonClient.readLocalBootstrap(root) != null;
        if (packages && !extra.contains("--packages")) cmd.add("--packages");
        if (tweaks && !extra.contains("--tweaks")) cmd.add("--tweaks");
        if (device == Device.MAC) {
            cmd.add("--panel");
            cmd.add(macPanelSpec);
            cmd.add("--touch-rotate");
            cmd.add("0");
        }
        boolean cpuDisplay = gpu.isEmpty() || gpu.contains("--gpu-only");
        if (cpuDisplay && !safe && program.isEmpty() && !Gpu.cpuAllowed(c, home)
                && !BootStats.requestsGpu(withProgram(extra))) {
            // No boot drawn on the CPU that was not chosen (Gpu.cpuAllowed): the app says why
            // iOS did not start, and opens the guide's GPU step, where it can be. Not an
            // exit to report: nothing was started.
            synchronized (boot) { boot.failed = true; }
            gpuRequired = true;
            Log.e(TAG, "GPU host unavailable for " + device.system + " (see " + new File(home, "gpu-host.log") + ")");
            return State.FAILED;
        }
        cmd.addAll(gpu);
        if (device == Device.PHONE) {
            // The picture drawn on the CPU is the lighter one (Gpu.start gave a host for the
            // wallpapers the same). Use the resolved scale, including Battery Saver and
            // command-line overrides. A pre-upgrade installation may have an untracked cache
            // at either scale.
            if (cpuDisplay) display = lighter;
            android.content.SharedPreferences prefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE);
            int scale = display == null ? 3 : display.scale;
            int previous = prefs.getInt("boot-scale", 0);
            if (previous != scale) {
                if (PhoneDisplay.refreshScale(root, previous, scale))
                    prefs.edit().putInt("boot-scale", scale).commit();
                else Log.w(TAG, "could not refresh MobileGestalt scale");
            }
            if (display != null && !PhoneDisplay.overrides(extra)) {
                cmd.add("--phone-display");
                cmd.add(display.spec());
            }
            if (!"off".equals(islandMode) && islandOverride == null) {
                cmd.add("--dynamic-island");
                cmd.add(islandMode);
            }
            if (!safe && panelPrefs.getBoolean(LockScreen.LOCK_PREF, false)) {
                cmd.add("--allow-passcode");
            }
        }
        if (cpuDisplay) {
            // Drawn on the CPU there are no GPU options, --refresh included: at most ikernel's
            // default 60, whatever the screen allows, or Settings' refresh rate where lower.
            int limited = Gpu.limitedRate(c);
            if (limited > 0) {
                cmd.add("--refresh");
                cmd.add(String.valueOf(limited));
            }
        }
        if (device.ios() && (cpuDisplay || gpu.contains("backboardd"))) {
            // Drawn on the CPU, going Home from an app can abort backboardd ("found !=
            // slist->end ()", push_surface, ogl-context.cpp, under
            // CA::OGL::AsynchronousNode::retain_surface), and SpringBoard starts again. It
            // depends on timing: a Pixel 6 whose shared cache traps on few PAC instructions
            // aborts every time, the same phone kept busy does not. Without Core Animation's
            // asynchronous layers the path is not taken. Like the GPU's options this is a
            // --system-env: one of ikernel's 16, given to every program whatever --only
            // names, and replaced by a later one of the same name in ikernel.args.
            cmd.add("--system-env");
            cmd.add("CA_DISABLE_ASYNCHRONOUS=1");
        }
        if (customSerial != null) {
            cmd.add("--serial");
            cmd.add(customSerial);
        }
        String repairKey = IconCache.REBUILD + device.model;
        boolean repair = IconCache.eligible(device.ios(), program, gpu, extra)
                && panelPrefs.getBoolean(repairKey, false);
        if (repair) {
            try {
                File discarded = IconCache.prepare(home, cmd);
                if (discarded != null && !FirmwareInstall.deleteTree(discarded))
                    Log.w(TAG, "Cannot remove old icon cache " + discarded);
            } catch (IOException e) {
                Log.w(TAG, "Cannot rebuild icons", e);
                repair = false;
            }
        }
        // Load only for the supported companion pair. The phone boots before
        // the user opens the watch, so check its installation at phone boot.
        File clockBoot = new File(home, CLOCK_BOOT);
        if (!safe && program.isEmpty() && !customArgs
                && ((device == Device.PHONE && Device.WATCH.installed(c))
                    || (device == Device.WATCH && WatchActivity.companion))
                && "24B156".equals(Device.PHONE.installedBuild(c))
                && "24S118".equals(Device.WATCH.installedBuild(c))
                && GuestFiles.stopwatch(c, device, root)) {
            boolean alarms = WatchSettings.flag(c, NativeAlarms.ENABLED, false);
            writeClockBoot(clockBoot, alarms);
            if (WatchActivity.companion) NativeStopwatch.start(c, alarms);
            if (alarms) {
                cmd.add("--guest-env");
                cmd.add("IDROID_SYNC_ALARMS=1");
            }
            cmd.add("--only");
            cmd.add(device == Device.PHONE ? "MobileTimer" : "NanoStopwatch,NanoTimer" + (alarms ? ",NanoAlarm" : ""));
            cmd.add("--guest-env");
            cmd.add("DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-stopwatch.dylib");
        } else {
            clockBoot.delete();
        }
        int beforeExtra = cmd.size();
        cmd.addAll(extra);
        boolean requestsGpu = BootStats.requestsGpu(cmd);
        if (device.ios()) Locales.reduceTransparency(c, root, cpuDisplay);
        if (program.isEmpty()) cmd.add("/sbin/launchd"); else cmd.addAll(program);
        File ended = new File(home, "ikernel.reboot");
        ended.delete();  // what an earlier system said as it ended
        final int thisBoot = generation;
        if (device == Device.PHONE || device == Device.MAC) {
            video = VideoDecoderLink.forBoot(home, decoders, device == Device.MAC);
            if (video != null) cmd.addAll(beforeExtra, decoders);
        }
        try {
            LogShare.beforeBoot(home);
            Pin.wrap(cmd);  // S20: keep ikernel and its guests off the M5 cores (#1961)
            ProcessBuilder builder = new ProcessBuilder(cmd);
            String hole = device == Device.PHONE && (display != null || !PhoneDisplay.panel(extra))
                    ? Device.cameraHole(c, display) : null;
            if (hole != null) builder.environment().put("IDROID_CAMERA_HOLE", hole);
            process = builder
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "ikernel.log"))
                    .start();
            if (device == Device.PHONE && !safe && program.isEmpty() && !customArgs
                    && panelPrefs.getBoolean(WatchActivity.AUTO_FLOAT, false) && Device.WATCH.installed(c))
                floatWatchBoot = thisBoot;
            if (enableIap) carPlayBluetoothBoot = thisBoot;
            synchronized (boot) {
                boot.launched = android.os.SystemClock.elapsedRealtime();
                boot.child = process;
                boot.gpu = requestsGpu;
                boot.serviceGpu = gpu.contains("--gpu-only");
            }
            if (repair && !panelPrefs.edit().remove(repairKey).commit())
                Log.w(TAG, "Cannot clear icon rebuild request");
            ExitReport.watch(c, process);
            activeMacPanelSpec = macPanelSpec;
            saveMacPanelSpec(c, macPanelSpec);
            Log.i(TAG, "booted: " + ikernel);
            BatteryLink.poke();
            TorchLink.poke();
            if (callBridge) {
                CallLink.start(c);
                CallLink.poke();
            } else {
                CallLink.stop();
            }
            if (device.wifiBridge()) {
                WifiLink.start(c);
                WifiLink.poke();
            }
            watchEnd(c.getApplicationContext(), process, ended, thisBoot);
            if (graphics.displayHost != null && program.isEmpty() && !customArgs && !WatchActivity.companion)
                watchDisplay(c.getApplicationContext(), graphics.displayHost, process, ended, thisBoot);
            return State.RUNNING;
        } catch (IOException e) {
            closeVideo();
            return launchFailed(c, boot, "cannot start ikernel", e);
        }
    }

    // Extract these value-less flags before parsing serial, panel and GPU options.
    // A value or an argument to a guest executable is not a request to start a listener.
    private static java.util.List<String> takeDecoderOptions(java.util.List<String> args, boolean mac) {
        java.util.List<String> requested = new java.util.ArrayList<>();
        for (int i = 0; i < args.size() && args.get(i).startsWith("-"); ) {
            if (BootStats.decoderFlag(args.get(i))) {
                String flag = args.remove(i);
                if (mac || "--avc-decoder".equals(flag) || "--hevc-decoder".equals(flag)) requested.add(flag);
            } else i += BootStats.optionWidth(args.get(i));
        }
        return requested;
    }

    private static void closeVideo() {
        if (video != null) {
            video.close();
            video = null;
        }
    }

    /** ikernel.args as requestsGpu reads a command: after the program's name. */
    private static java.util.List<String> withProgram(java.util.List<String> args) {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("ikernel");
        command.addAll(args);
        command.add("/sbin/launchd");
        return command;
    }

    private static State launchFailed(Context c, BootStats boot, String reason, Exception e) {
        synchronized (boot) { boot.failed = true; }
        ExitReport.save(c, 0, 0, 0);
        Log.e(TAG, reason, e);
        return State.FAILED;
    }

    /**
     * Whether the system now running is the one this app process started: boot did not find
     * one already (another app process's, which outlives this one's watching).
     */
    static boolean started() {
        return process != null;
    }

    /** The boot this is: a watcher reports only while its own is still the latest. */
    static int generation() {
        return generation;
    }

    // Consumed on the phone UI thread. Dismissing the watch must not reopen
    // it on the next focus change, Home Screen notification or recreation.
    /** In a device home: this boot loaded the native clock adapter ("alarms" when it syncs alarms too). */
    private static final String CLOCK_BOOT = "native-clock.boot";

    private static void writeClockBoot(File f, boolean alarms) {
        try {
            java.nio.file.Files.write(f.toPath(), (alarms ? "alarms\n" : "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "Cannot record the native clock boot", e);
        }
    }

    private static void resumeClockRelay(Context c, File f) {
        if (!f.isFile()) return;
        try {
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            NativeStopwatch.start(c, s.trim().equals("alarms"));
        } catch (IOException e) {
            Log.w(TAG, "Cannot read the native clock boot", e);
        }
    }

    static boolean takeWatchLaunch(int readyBoot) {
        if (readyBoot < 0 || readyBoot != floatWatchBoot || readyBoot != generation
                || !started() || ended()) return false;
        floatWatchBoot = -1;
        return true;
    }

    static boolean carPlayBluetooth() {
        return carPlayBluetoothBoot == generation && started() && !ended();
    }

    /**
     * Whether the system this app process started has ended: its first process, the one that
     * runs launchd. False while it runs, and when this process did not start it (a system
     * booted earlier, by another app process, still runs: boot found its panel).
     */
    static boolean ended() {
        Process p = process;  // one read: a device switch clears the field meanwhile
        return p != null && !p.isAlive();
    }

    /**
     * The last word the log has on why a boot ended: the guest process that trapped or was
     * signalled (ikernel writes "guest breakpoint", or launchd "exits, status"), a panic, an
     * abort. Null when the end of the log says nothing of the kind. Only the end: a boot that
     * fails writes the reason last, and the log of a long run is large (64 KiB read).
     */
    static String why(Context c) {
        File log = new File(home(c), "ikernel.log");
        final int tail = 64 * 1024;
        try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(log, "r")) {
            long from = Math.max(0, f.length() - tail);
            f.seek(from);
            byte[] b = new byte[(int) (f.length() - from)];
            f.readFully(b);
            String[] lines = new String(b, java.nio.charset.StandardCharsets.UTF_8).split("\n");
            String recent = null;
            for (int i = lines.length - 1; i >= 0; i--) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                if (!(line.contains("guest breakpoint") || line.contains("exits, status")
                        || line.contains("panic") || line.contains("abort")))
                    continue;
                // The system's own end is launchd's: a daemon that aborted and was started again
                // before it says nothing of why this boot stopped.
                if (line.contains("launchd") || line.contains("pid 1 "))
                    return shorten(line);
                if (recent == null) recent = line;
            }
            // Nothing of launchd's: the last failure in the log, and said to be just that.
            return recent == null ? null : shorten("last log: " + recent);
        } catch (IOException e) {
            Log.w(TAG, "cannot read the end of " + log, e);
        }
        return null;
    }

    private static String shorten(String line) {
        return line.length() > 200 ? line.substring(0, 200) : line;
    }

    /**
     * For debugging, two files beside the root, absent normally, one argument per line:
     * ikernel.args, options for ikernel (tracing and the like), and ikernel.run, a guest
     * program and its arguments to run instead of launchd (a test, in the app's sandbox).
     * (A third, gpu-host.args, is the GPU's host's: Gpu.)
     */
    static java.util.List<String> lines(File f) {
        java.util.List<String> args = new java.util.ArrayList<>();
        if (!f.exists()) return args;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
            for (String line; (line = r.readLine()) != null; )
                if (!line.trim().isEmpty()) args.add(line.trim());
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + f, e);
        }
        return args;
    }

    /**
     * Makes the app another device: the one that runs is powered off and the choice is kept,
     * both under boot's lock, so a boot asked for meanwhile (an activity that came back while
     * the switch ran) waits and then starts the new device, never the old one again, and
     * never takes the old one's last moments for the new one running.
     */
    static synchronized void switchTo(Context c, Device d) {
        WatchActivity.locked(c, () -> {
            switchLocked(c, d);
            return null;
        });
    }

    private static void switchLocked(Context c, Device d) {
        WatchActivity.retire(c);
        synchronized (bootLock) { ++generation; }  // retire even a watcher without a Process
        BackgroundService.stop();
        WifiLink.stop();
        CallLink.stop();
        ExitReport.finish();
        killAll();
        stats = null;
        process = null;
        activeMacPanelSpec = null;
        saveMacPanelSpec(c, null);
        // The processes are ending, not ended: the new device's system starts once the old
        // one's panel link is gone (its own socket), not beside the old one's last moments.
        awaitPanelGone(c);
        Device.select(c, d);
    }

    interface OfflineTask<T> {
        T run() throws IOException, InterruptedException;
    }

    /**
     * Stops the guest for {@code d}, verifies that no {@code libikernel.so} process remains
     * alive under this app UID, and runs {@code task} while holding both the Kernel monitor
     * and the WatchActivity lock so no concurrent boot or device switch can race with offline
     * root maintenance.
     */
    static synchronized <T> T runOfflineMaintenance(Context c, Device d, OfflineTask<T> task)
            throws IOException, InterruptedException {
        final Object[] result = new Object[1];
        final IOException[] ioErr = new IOException[1];
        final InterruptedException[] intErr = new InterruptedException[1];
        WatchActivity.locked(c, () -> {
            // Only refuse repair for a pending guest IPA transaction while the guest is
            // actually alive; a stale BootStats left by a failed boot or unexpected exit
            // must not block recovery when the guest is no longer running.
            final boolean running = d == Device.current(c)
                    && ((process != null && process.isAlive()) || panelAnswers(c));
            if (running && new InstallJobs(d.home(c)).guestBusy()) {
                ioErr[0] = new IOException(c.getString(R.string.settings_delete_system_installing));
                return null;
            }
            if (d == Device.current(c)) {
                switchLocked(c, d);
            } else if (d == Device.WATCH && Device.current(c) == Device.PHONE) {
                WatchActivity.retire(c);
                killAll(false, true);
            }
            if (panelAnswers(c)) {
                ioErr[0] = new IOException(d.system + " is still running");
                return null;
            }
            boolean stillAlive = true;
            for (int i = 0; i < 30; ++i) {
                File[] all = new File("/proc").listFiles();
                if (all == null) {
                    ioErr[0] = new IOException("Cannot check guest processes");
                    return null;
                }
                boolean alive = false;
                for (File f : all) {
                    try {
                        if (Os.stat(f.getPath()).st_uid == android.os.Process.myUid()
                                && exePath(Os.readlink(f + "/exe")).endsWith("/libikernel.so")) {
                            alive = true;
                            break;
                        }
                    } catch (ErrnoException ignored) { }
                }
                if (!alive) {
                    stillAlive = false;
                    break;
                }
                android.os.SystemClock.sleep(100);
            }
            if (stillAlive) {
                ioErr[0] = new IOException("Guest processes are still running");
                return null;
            }
            try {
                result[0] = task.run();
            } catch (IOException e) {
                ioErr[0] = e;
            } catch (InterruptedException e) {
                intErr[0] = e;
            }
            return null;
        });
        if (ioErr[0] != null) throw ioErr[0];
        if (intErr[0] != null) throw intErr[0];
        @SuppressWarnings("unchecked")
        T typed = (T) result[0];
        return typed;
    }

    static synchronized void offline(Context c) throws IOException {
        switchTo(c, Device.PHONE);
        if (panelAnswers(c)) throw new IOException("iOS is still running");
        for (int i = 0; i < 30; ++i) {
            File[] all = new File("/proc").listFiles();
            if (all == null) throw new IOException("Cannot check iOS processes");
            boolean alive = false;
            for (File f : all) {
                try {
                    if (Os.stat(f.getPath()).st_uid == android.os.Process.myUid()
                            && exePath(Os.readlink(f + "/exe")).endsWith("/libikernel.so")) {
                        alive = true;
                        break;
                    }
                } catch (ErrnoException ignored) { }
            }
            if (!alive) return;
            android.os.SystemClock.sleep(100);
        }
        throw new IOException("iOS processes are still running");
    }

    /** Where a deleted system goes until it is all deleted (deleteSystem, finishDeleting). */
    static File trash(Context c) {
        return new File(c.getFilesDir(), "deleting");
    }

    /**
     * Takes a device's system away (tiann/iDroid#1291): its root, with the apps and data on
     * it, and what is left of a download or an install, so that the device has no firmware
     * again. The device's settings and logs stay. A system that runs is powered off first.
     * All of it is moved aside under boot's lock, so a boot asked for meanwhile finds no
     * firmware; finishDeleting then frees the storage. Returns whether all of it moved. Run
     * between the IPA worker's tasks (Installer.between), which leave a deleted system alone.
     */
    static synchronized boolean deleteSystem(Context c, Device d) {
        return WatchActivity.locked(c, () -> deleteLocked(c, d));
    }

    private static boolean deleteLocked(Context c, Device d) {
        AndroidFolder.stop(d);
        if (d == Device.current(c)) {
            WifiLink.stop();
            switchLocked(c, d);
        } else if (d == Device.WATCH && Device.current(c) == Device.PHONE) {
            WatchActivity.retire(c);
            killAll(false, true);
        }
        File home = d.home(c), trash = trash(c);
        GuestFiles.cancelAppCryptexBackfill(new File(home, "root"));
        trash.mkdirs();
        boolean moved = true;
        for (String name : new String[] {"root", "root.new", "firmware", "pending-shares", "mac-apps.new"}) {
            if (d != Device.MAC && name.equals("mac-apps.new")) continue;
            File f = new File(home, name);
            if (!f.exists()) continue;
            File to = new File(trash, d.model + "-" + name + "-" + System.nanoTime());
            if (!f.renameTo(to)) {
                Log.w(TAG, "cannot move " + f + " aside");
                moved = false;
            } else if ((d == Device.PHONE || d == Device.WATCH) && name.equals("root")) {
                c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                        .remove(WatchActivity.AUTO_FLOAT).remove(NativeAlarms.ENABLED).apply();
            } else if (d == Device.MAC && name.equals("root")) {
                IosFiles.rootsChanged(c);
            }
        }
        return moved;
    }

    /** Deletes what deleteSystem moved aside, a deletion an ended app left too; returns whether all is gone. */
    static boolean finishDeleting(Context c) {
        return FirmwareInstall.deleteTree(trash(c));
    }

    /** Whether ikernel.args leaves the app's own panel socket enabled. */
    private static boolean panelEnabled(java.util.List<String> extra, String expected) {
        String socket = expected;
        for (int i = 0; i < extra.size(); ) {
            String option = extra.get(i++);
            if (!option.startsWith("-")) break;
            int width = BootStats.optionWidth(option);
            if (width == 1) continue;
            if (i + width - 1 > extra.size()) break;
            if (width == 2 && "--panel-socket".equals(option)) socket = extra.get(i);
            i += width - 1;
        }
        return expected.equals(socket);
    }

    /** Finish a requested restart even if its activity goes away while the guest stops. */
    static synchronized void restartPhone(Context c) {
        if (Device.current(c) != Device.PHONE || !hasFirmware(c)) return;
        switchTo(c, Device.PHONE);
        boot(c);
    }

    /** Accept a delayed package reboot only while its original guest boot still owns it. */
    static synchronized boolean restartPhoneIfCurrent(Context c, int expectedGeneration) {
        synchronized (bootLock) {
            if (generation != expectedGeneration || Device.current(c) != Device.PHONE
                    || !hasFirmware(c)) return false;
            ++generation;  // claim the request before an end watcher can advance this boot
        }
        restartPhone(c);
        return true;
    }

    /** Recheck the confirmed boot under the switch lock. The Home signal can beat its observer. */
    static synchronized boolean restartWaitingPhone(Context c, BootStats expected) {
        if (expected == null || expected != stats || process == null || process != expected.child
                || Device.current(c) != Device.PHONE || !hasFirmware(c)) return false;
        String report = BootDiagnostics.summary(c, expected);
        if (expected.waiting(android.os.SystemClock.elapsedRealtime()) == null || HomeReady.isSince(c, 0))
            return false;
        BootDiagnostics.keepPrevious(c, report);
        restartPhone(c);
        return true;
    }

    /** Restarts macOS with freshly resolved panel geometry when desktop settings change. */
    static synchronized void restartMac(Context c) {
        if (Device.current(c) != Device.MAC || !hasFirmware(c)) return;
        switchTo(c, Device.MAC);
        boot(c);
    }

    /**
     * The macOS panel specification the next boot will actually use: the desktop's
     * geometry after any valid --panel in ikernel.args. Shared with SettingsActivity so
     * the restart prompt compares against the geometry Kernel records.
     */
    static String effectiveMacPanelSpec(Context c) {
        java.util.List<String> extra = lines(new File(Device.MAC.home(c), "ikernel.args"));
        return effectiveMacPanelSpec(c, BootStats.withoutPhonePackageFlags(extra));
    }

    private static String effectiveMacPanelSpec(Context c, java.util.List<String> extra) {
        return BootStats.resolvePanelSpec(MacDesktop.panelSpec(Device.macPanelGeometry(c)), extra);
    }

    /** Active panel geometry from a local boot or successful reattach, without probing sockets on the UI thread. */
    static String cachedMacPanelSpec() {
        Process p = process;
        return p != null && !p.isAlive() ? null : activeMacPanelSpec;
    }

    /** Returns the active macOS panel spec if this process booted macOS and it is still alive. */
    static String runningMacPanelSpec() {
        Process p = process;
        return p != null && p.isAlive() ? activeMacPanelSpec : null;
    }

    /**
     * Probes whether macOS is running (in this process or reattached from an earlier app process)
     * and returns its panel spec, "" if running with unknown geometry, or null if not running.
     * Performs socket I/O when process is null; call off the main thread.
     */
    static synchronized String probeRunningMacPanelSpec(Context c) {
        if (Device.current(c) != Device.MAC) return null;
        Process p = process;
        if (p != null && p.isAlive()) {
            if (activeMacPanelSpec != null && !activeMacPanelSpec.isEmpty()) return activeMacPanelSpec;
            return savedMacPanelSpec(c);
        }
        if (!panelAnswers(c)) return null;
        return savedMacPanelSpec(c);
    }

    private static File macPanelFile(Context c) {
        return new File(Device.MAC.home(c), "mac-panel");
    }

    private static String savedMacPanelSpec(Context c) {
        java.util.List<String> lines = lines(macPanelFile(c));
        return lines.isEmpty() ? "" : lines.get(0);
    }

    private static void saveMacPanelSpec(Context c, String spec) {
        File f = macPanelFile(c);
        lastMacPanelFile = f;
        if (spec == null || spec.isEmpty()) {
            f.delete();
            return;
        }
        try (java.io.FileWriter w = new java.io.FileWriter(f)) {
            w.write(spec + "\n");
        } catch (IOException e) {
            Log.w(TAG, "cannot keep macOS panel geometry", e);
        }
    }

    /** What the activity on screen does when iOS ends (MainActivity). On no particular thread, and no boot meanwhile. */
    interface EndListener {
        /** iOS ended itself: the system is off and, for a restart, not yet booted. */
        void onEnd(boolean restart);

        /**
         * It ended and nobody had asked for that. `ran`: it had come up, so it did not fail to
         * start. `phantom`: Android's child process limit is the likely cause. `why`: else the
         * log's last word on it (Kernel.why), or null.
         */
        void onFailure(boolean ran, boolean phantom, String why);
    }

    /** The activity on screen's, or null: then a restart boots here, and the next start shows it. */
    static volatile EndListener onEnd;

    /** launchd's exit status after reboot() (kernel/bsd_misc.cpp), when ikernel.reboot is missing. */
    private static final int HALT_STATUS = 'H', RESTART_STATUS = 'R';

    // watchEnd may already have consumed ikernel.reboot when ExitReport runs.
    static boolean expectedExit(int status) {
        return status == 0 || status == HALT_STATUS || status == RESTART_STATUS;
    }

    /**
     * iOS's shut down and restart (tiann/iDroid#264): launchd ends them with reboot(), which
     * ikernel answers by writing ikernel.reboot beside the root ("halt" or "restart"), and
     * ending launchd's process with status 'H' or 'R'. If the boot that started `p` is still
     * the latest, under the lock a boot and a watcher's report share, its end is taken as
     * intended: the marker is consumed, the boot's generation moves on, and the system is shut
     * down. Then the activity on screen is told (onEnd): it closes for a shut down, and boots
     * again and recreates its links (new ports) for a restart.
     *
     * Any other end, seconds or hours after the boot, is a failure (a guest process trapped, a
     * daemon crash-looped until launchd gave up, Android killed launchd): guestFailed.
     */
    private static void watchEnd(Context c, Process p, File ended, int boot) {
        Thread t = new Thread(() -> {
            boolean failed = false, phantom = false;
            try {
                try {
                    p.waitFor();
                } catch (InterruptedException e) {
                    return;
                }
                failed = guestEnded(c, p, ended, boot);
                if (failed) phantom = inspectUnexpectedExit(c, p, boot, p.exitValue());
            } finally {
                synchronized (exitLock) {
                    if (phantom) phantomKilledBoot = boot;
                    if (analyzedBoot < boot) analyzedBoot = boot;
                    exitLock.notifyAll();
                }
            }
            if (failed) guestFailed(c, p, boot, phantom);
        }, "ikernel-end");
        t.setDaemon(true);
        t.start();
    }

    // The failure belongs to a visit, not an Activity. The UI can retire the
    // exact failure it showed without waiting on the boot lock in onStop.
    static final class DisplayFailure {
        final int boot;
        final boolean ran;
        final String detail;
        private volatile boolean left;

        DisplayFailure(int boot, boolean ran, int status) {
            this.boot = boot;
            this.ran = ran;
            detail = Gpu.HOST + " (" + status + ") · " + LogShare.LOST_GPU;
        }

        void leave(boolean recreating) {
            if (!recreating) left = true;
        }
    }

    private static volatile DisplayFailure failedDisplay;

    static DisplayFailure displayFailure() {
        DisplayFailure failure = failedDisplay;
        return failure != null && failure.boot == generation && !failure.left ? failure : null;
    }

    private static final java.util.EnumMap<Device, BootWait.DisplayRecovery> displayRecovery =
            new java.util.EnumMap<>(Device.class);

    // A driver crash takes the display with it but can leave launchd and the panel socket alive.
    private static void watchDisplay(Context app, Process host, Process child, File marker, int boot) {
        Thread watcher = new Thread(() -> {
            try {
                int status = host.waitFor();
                // Give a simultaneous launchd exit (including an Android process trim)
                // to watchEnd, which knows how to diagnose it.
                if (!child.waitFor(PHANTOM_SETTLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS))
                    displayEnded(app, child, marker, boot, status);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "gpu-host-end");
        watcher.setDaemon(true);
        watcher.start();
    }

    private static synchronized void displayEnded(Context app, Process child, File marker, int boot, int status) {
        synchronized (bootLock) {
            if (shuttingDown || process != child || generation != boot || !child.isAlive()
                    || BootWait.rebootRequest(marker) != null) return;
            ++generation;  // retire the launchd watcher before stopping this boot
        }
        Device device = Device.current(app);
        boolean restart = displayRecovery.computeIfAbsent(device, d -> new BootWait.DisplayRecovery())
                .restart(android.os.SystemClock.elapsedRealtime());
        Log.e(TAG, "GPU host exited with status " + status + (restart ? ", restarting" : ", stopping"));
        LogShare.saveTail(home(app), "gpu-host.log", LogShare.LOST_GPU);
        boolean ran = stats != null && stats.wasShown();
        // A background restart cannot count on an Activity to start the
        // foreground service again. Keep it until the replacement boot fails.
        // Giving up ends this device alone, leaving its companion running.
        if (!restart) failedDisplay = new DisplayFailure(generation, ran, status);
        powerOff(app, restart);
        awaitPanelGone(app);
        EndListener listener = onEnd;
        if (restart) {
            if (listener != null) listener.onEnd(true);
            else if (boot(app) != State.RUNNING) BackgroundService.stop();
        } else {
            BackgroundService.stop();
            if (listener != null) listener.onFailure(ran, false, failedDisplay.detail);
        }
    }

    /**
     * Waits briefly for {@link #watchEnd} to finish checking whether `boot` was stopped by
     * Android's phantom process limit. Returns true if it was.
     */
    static boolean awaitPhantomKill(int boot, long timeoutMs) {
        long deadline = android.os.SystemClock.uptimeMillis() + timeoutMs;
        synchronized (exitLock) {
            while (analyzedBoot < boot && boot == generation) {
                long left = deadline - android.os.SystemClock.uptimeMillis();
                if (left <= 0) break;
                try {
                    exitLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return phantomKilledBoot == boot;
        }
    }

    private static boolean stillOwnsBoot(Process p, int boot) {
        synchronized (Kernel.class) {
            synchronized (bootLock) {
                return process == p && boot == generation;
            }
        }
    }

    private static boolean inspectUnexpectedExit(Context c, Process p, int boot, int status) {
        if (Build.VERSION.SDK_INT >= 31 && status == ExitSummary.SIGKILL_STATUS) {
            // PhantomProcessList trims excess child processes one by one; let the pass finish
            // before counting survivors so a fast wake-up does not read the pre-trim total.
            android.os.SystemClock.sleep(PHANTOM_SETTLE_MS);
            if (!stillOwnsBoot(p, boot)) return false;
            int surviving = countOwnProcesses(Device.current(c) == Device.WATCH);
            String why = why(c);
            Setup.Phantom limit = Setup.phantom(c);
            boolean monitorEnabled = limit == Setup.Phantom.ON || limit == Setup.Phantom.ADB;
            boolean phantom = ExitSummary.likelyPhantomKill(
                    Build.VERSION.SDK_INT, monitorEnabled, status, why, surviving);
            synchronized (Kernel.class) {
                synchronized (bootLock) {
                    if (process != p || boot != generation) return false;
                    if (phantom) Setup.clearPhantomAdb(c);
                }
            }
            Log.w(TAG, "ikernel ended unexpectedly: status=" + status
                    + ", surviving=" + surviving
                    + ", phantom=" + Setup.phantomSummary(limit)
                    + (phantom ? " (suspected Android phantom process limit)" : ""));
            return phantom;
        }
        Log.w(TAG, "ikernel ended unexpectedly: status=" + status);
        return false;
    }

    // A reattached guest has no Process or exit status. Only an explicit marker
    // can distinguish Power Off and Restart from losing the panel in that case.
    enum End { HALT, RESTART, UNKNOWN }

    static End takeEnd(File marker, int status) {
        String how = BootWait.rebootRequest(marker);
        if (how != null) {
            marker.delete();
            return "halt".equals(how) ? End.HALT : End.RESTART;
        }
        if (status == HALT_STATUS) return End.HALT;
        if (status == RESTART_STATUS) return End.RESTART;
        return End.UNKNOWN;
    }

    /** Does what iOS asked for as it ended. True: it asked for nothing, and guestFailed is to follow. */
    private static synchronized boolean guestEnded(Context app, Process child, File marker, int boot) {
        if (process != child) return false;
        End end;
        synchronized (bootLock) {
            if (boot != generation) return false;  // the marker may already belong to another guest
            end = takeEnd(marker, child == null ? -1 : child.exitValue());
            if (end != End.UNKNOWN) ++generation;
        }
        if (end == End.UNKNOWN) {
            closeVideo();
            NativeStopwatch.stop();
            WifiLink.stop();
            return true;
        }
        boolean restart = end == End.RESTART;
        Log.i(TAG, "iOS ended itself: " + (restart ? "restart" : "shut down"));
        shutdown(app);
        if (restart) awaitPanelGone(app);  // both boots below look for a running system first
        EndListener listener = onEnd;
        if (listener != null) listener.onEnd(restart);
        else if (restart) boot(app);
        return false;
    }

    /**
     * iOS ended and nobody had asked for that: the activity on screen says so, unless another
     * boot or a stop came first. With none there, the next one to come boots. What launchd left
     * behind ends too: it would go on with its sound, and with a picture in which nothing opens.
     */
    private static synchronized void guestFailed(Context app, Process child, int boot, boolean phantom) {
        if (process != child || boot != generation) return;
        BootStats begun = stats;  // none for a system an earlier app process booted
        boolean ran = HomeReady.isSince(app, 0) || (begun != null ? begun.wasShown() : shownBoot == boot);
        String why = phantom ? null : why(app);  // read before the others end, and log that
        EndListener listener = onEnd;
        if (listener != null) listener.onFailure(ran, phantom, why);
        if (child == null) {
            Log.w(TAG, "iOS, booted by an earlier app process, ended unexpectedly");
            synchronized (bootLock) { ++generation; }
            powerOff(app, false);
            awaitPanelGone(app);  // with no handle, boot would take what still answers for iOS
        } else {
            stopDevice(app);
        }
        BackgroundService.stop();  // last: it keeps this process going until all is done
    }

    /** The panel shows an iOS that has no BootStats: if it ends now, it did not fail to start. */
    static void shown() {
        shownBoot = generation;
    }

    /**
     * Whether the device's system runs, booted by an earlier app process. A child that launchd
     * left behind can still answer the panel, so where launchd is known the socket is not enough.
     */
    private static boolean runsWithoutHandle(Context c) {
        if (process != null) return false;
        Reattached known = reattached;
        if (known != null && known.boot == generation && known.launchd != null
                && !initialIkernelAlive((int) known.launchd[0], known.launchd[1])) return false;
        return panelAnswers(c);
    }

    /** Watches that system, for as long as it runs: a later start finds it already watched. */
    private static void reattach(Context app, File marker) {
        if (reattached != null && reattached.boot == generation) return;
        final int boot;
        synchronized (bootLock) {
            boot = ++generation;
        }
        reattached = new Reattached(boot, findInitialIkernelIdentity(app));
        watchReattached(app, marker, reattached);
    }

    private static long procStartTime(int pid) {
        try {
            String stat = new String(java.nio.file.Files.readAllBytes(new File("/proc/" + pid + "/stat").toPath()),
                    java.nio.charset.StandardCharsets.US_ASCII);
            int rparen = stat.lastIndexOf(')');
            if (rparen < 0 || rparen + 2 >= stat.length()) return -1L;
            String[] fields = stat.substring(rparen + 2).trim().split("\\s+");
            return fields.length > 19 ? Long.parseLong(fields[19]) : -1L;
        } catch (Exception ignored) {
            return -1L;
        }
    }

    private static long[] findInitialIkernelIdentity(Context app) {
        File[] all = new File("/proc").listFiles();
        if (all == null) return null;
        int selfUid = android.os.Process.myUid();
        int bestPid = -1;
        long bestStart = Long.MAX_VALUE;
        for (File f : all) {
            try {
                int pid = Integer.parseInt(f.getName());
                if (Os.stat(f.getPath()).st_uid != selfUid) continue;
                if (watchProcess(f) != (Device.current(app) == Device.WATCH)) continue;
                if (!exePath(Os.readlink(f + "/exe")).endsWith("/libikernel.so")) continue;
                long st = procStartTime(pid);
                if (st >= 0 && st < bestStart) {
                    bestStart = st;
                    bestPid = pid;
                }
            } catch (Exception ignored) {
            }
        }
        return bestPid > 0 ? new long[] { bestPid, bestStart } : null;
    }

    private static boolean initialIkernelAlive(int pid, long startTime) {
        try {
            if (procStartTime(pid) != startTime) return false;
            return exePath(Os.readlink("/proc/" + pid + "/exe")).endsWith("/libikernel.so");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void watchReattached(Context app, File marker, Reattached system) {
        final int boot = system.boot;
        final long[] identity = system.launchd;
        Thread t = new Thread(() -> {
            BootWait.PanelLoss loss = new BootWait.PanelLoss();
            while (true) {
                android.os.SystemClock.sleep(1000);
                synchronized (bootLock) {
                    if (boot != generation || process != null) return;
                }
                if (identity != null) {
                    if (initialIkernelAlive((int) identity[0], identity[1])) continue;
                } else if (!loss.ended(panelAnswers(app), android.os.SystemClock.elapsedRealtime(), marker)) {
                    continue;
                }
                synchronized (Kernel.class) {  // no boot in between: it would take what is left for iOS
                    if (reattached == system && guestEnded(app, null, marker, boot))
                        guestFailed(app, null, boot, false);
                }
                return;
            }
        }, "ikernel-reattach-watch");
        t.setDaemon(true);
        t.start();
    }

    /** Powers the phone off: ends every guest process. */
    static synchronized void shutdown(Context c) {
        BackgroundService.stop();
        powerOff(c, true);
    }

    /** shutdown, but for the background service. `companion`: a companion watch ends with its phone. */
    private static void powerOff(Context c, boolean companion) {
        WifiLink.stop();
        CallLink.stop();
        ExitReport.finish();
        TorchLink.turnOff();
        if (companion) stopForBoot(c); else stopDevice(c);
        stats = null;
        process = null;
        reattached = null;
        activeMacPanelSpec = null;
        File f = lastMacPanelFile;
        if (f != null) f.delete();
    }

    /** Powers the current device off and waits for its panel link to go away so the next boot starts fresh. */
    static synchronized void restart(Context c) {
        synchronized (bootLock) { ++generation; }  // a watcher's end belongs to this boot, not a failure
        shutdown(c);
        awaitPanelGone(c);
    }

    /**
     * Waits for the panel link of a system just killed to go away. Its processes may take a while
     * to end where memory is short, and until they have, boot would take them for a system that
     * still runs and start none.
     */
    private static void awaitPanelGone(Context c) {
        long deadline = android.os.SystemClock.uptimeMillis() + PANEL_GONE_MS;
        while (panelAnswers(c) && android.os.SystemClock.uptimeMillis() < deadline)
            android.os.SystemClock.sleep(50);
    }

    /** Whether `value` is a valid non-empty ASCII alphanumeric serial number. */
    static boolean isValidSerial(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_SERIAL_LENGTH) return false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            boolean ok = (ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
            if (!ok) return false;
        }
        return true;
    }

    /** Generates a random 12-character Apple-style uppercase alphanumeric serial number. */
    static String randomSerial() {
        java.security.SecureRandom rng = new java.security.SecureRandom();
        StringBuilder sb = new StringBuilder(12);
        sb.append(SERIAL_FIRST.charAt(rng.nextInt(SERIAL_FIRST.length())));
        for (int i = 1; i < 12; i++) sb.append(SERIAL_CHARS.charAt(rng.nextInt(SERIAL_CHARS.length())));
        return sb.toString();
    }

    private static File serialFile(Context c) {
        return new File(home(c), "serial");
    }

    private static File appliedSerialFile(File home) {
        return new File(home, "serial.applied");
    }

    /** The user-configured serial number for the current device, or null if using the default. */
    static String serial(Context c) {
        java.util.List<String> saved = lines(serialFile(c));
        if (saved.isEmpty()) return null;
        String s = saved.get(0).trim().toUpperCase(java.util.Locale.US);
        return isValidSerial(s) ? s : null;
    }

    /** Reads the persisted per-installation serial from the root's Data volume, or null if absent. */
    static String readDeviceIdentitySerial(File root) {
        if (root == null) return null;
        for (String line : lines(new File(root, DEVICE_IDENTITY_PATH))) {
            if (!line.startsWith("serial=")) continue;
            String value = line.substring("serial=".length()).trim().toUpperCase(java.util.Locale.US);
            return isValidSerial(value) ? value : null;
        }
        return null;
    }

    /** Default serial number for the current installation (persisted in device-identity, or legacy fallback). */
    static String defaultSerial(Context c) {
        String persisted = readDeviceIdentitySerial(new File(home(c), "root"));
        if (persisted != null) return persisted;
        Device d = Device.current(c);
        if (d == Device.HOMEVIEW) return "H0MEV1EWJ490";
        if (d == Device.TV) return "F2LXJ0NNJ255";
        if (d == Device.PAD) return DEFAULT_PAD_SERIAL;
        if (d == Device.MAC) return DEFAULT_MAC_SERIAL;
        return DEFAULT_SERIAL;
    }

    /** The serial number that the guest OS will see on the next boot. */
    static String effectiveSerial(Context c) {
        String s = serial(c);
        return s != null ? s : defaultSerial(c);
    }

    /**
     * Saves (or resets, when blank or equal to the device's default) the current device's serial
     * number, and clears MobileGestalt's on-disk cache so the new value is picked up on next boot.
     */
    static void setSerial(Context c, String value) throws IOException {
        String trimmed = value == null ? "" : value.trim().toUpperCase(java.util.Locale.US);
        File home = home(c);
        File f = new File(home, "serial");
        if (trimmed.isEmpty() || defaultSerial(c).equals(trimmed)) {
            if (f.exists() && !f.delete()) throw new IOException("cannot remove " + f.getName());
        } else {
            if (!isValidSerial(trimmed)) throw new IllegalArgumentException("invalid serial number");
            writeLineAtomic(f, trimmed);
        }
        clearMobileGestaltCache(new File(home, "root"));
        appliedSerialFile(home).delete();
    }

    /**
     * Resolves the serial number ikernel will actually use for this boot, matching kernel/main.cpp's
     * option precedence: the saved setting (or device default), overridden by any `--serial` in
     * ikernel.args (last value wins; an empty value clears the override back to default).
     */
    static String resolveBootSerial(String defaultSerial, String savedSerial, java.util.List<String> extra) {
        String effective = savedSerial != null ? savedSerial : defaultSerial;
        for (int i = 0; i < extra.size(); ) {
            String arg = extra.get(i++);
            if (!arg.startsWith("-")) break;
            int width = BootStats.optionWidth(arg);
            if (width == 1) continue;
            if (i + width - 1 > extra.size()) break;
            if (width == 2 && "--serial".equals(arg)) {
                String v = extra.get(i);
                if (v.length() > 63) v = v.substring(0, 63);  // kernel/iokit.cpp g_serial_override[64]
                effective = v.isEmpty() ? defaultSerial : v;
            }
            i += width - 1;
        }
        return effective;
    }

    static void syncAppliedSerial(File home, String want) {
        File stamp = appliedSerialFile(home);
        java.util.List<String> prev = lines(stamp);
        if (!prev.isEmpty() && want.equals(prev.get(0))) return;
        clearMobileGestaltCache(new File(home, "root"));
        try {
            writeLineAtomic(stamp, want);
        } catch (IOException e) {
            Log.w(TAG, "cannot record applied serial", e);
        }
    }

    private static void writeLineAtomic(File dst, String line) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs())
            throw new IOException("cannot create " + parent);
        File fresh = new File(dst.getPath() + ".new");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(fresh)) {
            out.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        if (!fresh.renameTo(dst)) {
            fresh.delete();
            throw new IOException("cannot replace " + dst.getName());
        }
    }

    /**
     * Removes on-disk MobileGestalt caches strictly inside the selected guest root, skipping any
     * symlinked directory component so a guest-controlled link cannot redirect deletion outside.
     */
    static void clearMobileGestaltCache(File root) {
        Path base = root.toPath();
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return;
        deleteGuestRegularFile(base, "private", "var", "mobile", "Library", "Caches", "com.apple.MobileGestalt.plist");
        Path sg = walkRealDirs(base, "private", "var", "containers", "Shared", "SystemGroup");
        if (sg == null) return;
        try (DirectoryStream<Path> groups = Files.newDirectoryStream(sg)) {
            for (Path g : groups) {
                if (!Files.isDirectory(g, LinkOption.NOFOLLOW_LINKS)) continue;
                deleteGuestRegularFile(g, "Library", "Caches", "com.apple.MobileGestalt.plist");
            }
        } catch (IOException e) {
            Log.w(TAG, "cannot scan SystemGroup for MobileGestalt cache", e);
        }
    }

    private static Path walkRealDirs(Path base, String... dirs) {
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return null;
        Path cur = base;
        for (String d : dirs) {
            cur = cur.resolve(d);
            if (!Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)) return null;
        }
        return cur;
    }

    private static void deleteGuestRegularFile(Path base, String... components) {
        if (components.length == 0 || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return;
        Path cur = base;
        for (int i = 0; i < components.length - 1; i++) {
            cur = cur.resolve(components[i]);
            if (!Files.isDirectory(cur, LinkOption.NOFOLLOW_LINKS)) return;
        }
        Path target = cur.resolve(components[components.length - 1]);
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException e) {
                Log.w(TAG, "cannot remove MobileGestalt cache " + target, e);
            }
        }
    }

    /**
     * Settings' "Shut down all instances": ends every running iDroid process, including
     * guests left by an earlier boot, the GPU host and its helpers, and stops the background
     * service. The caller then removes the app's tasks and ends this process, so Android can
     * reclaim all of iDroid's memory.
     */
    static synchronized void shutdownAll(Context c) {
        shuttingDown = true;  // watchEnd may already have accepted a restart under bootLock
        synchronized (bootLock) { ++generation; }  // a watcher's end belongs to this boot, not a failure
        shutdown(c);
    }

    /**
     * Does a system serve the panel link? Its socket is in the app's own directory, where only
     * this app's processes can listen, so a listener there is one of its systems, and taking a
     * connection is enough: no other program can hold it (a TCP port could be another's, a
     * Frida server's default is 27042, #114), and waiting for the panel's first message could
     * take a slow system for a gone one and end it. A listener whose queue is full answers too.
     * Not on the main thread.
     */
    static boolean panelAnswers(Context c) {
        return panelAnswers(PanelLink.socketPath(c));
    }

    static boolean companionRunning(Context c) {
        return Device.current(c) == Device.PHONE && Device.WATCH.installed(c)
                && panelAnswers(new File(Device.WATCH.home(c), "panel.sock"));
    }

    private static boolean panelAnswers(File path) {
        if (!path.exists()) return false;
        // Natively the connect does not wait: on a full queue it says so (EAGAIN) at once.
        if (DisplayLink.LOADED) return DisplayLink.listening(path.getPath());
        try {
            HostSocket.connect(path).close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Ends what a boot left: iOS's processes at once, then the GPU's host with SIGTERM, which it
     * takes as a quiesce, writing its pipeline cache, so the next boot does not compile again what
     * this one did (seconds of stalls on a driver whose creates are slow). A host that has not
     * ended in HOST_EXIT_MS is killed. Not on the main thread: boot's callers run it on their own.
     */
    private static void stopForBoot(Context c) {
        NativeStopwatch.stop();
        if (WatchActivity.companion) {
            killAll();
            return;
        }
        WatchActivity.locked(c, () -> {
            WatchActivity.retire(c);
            killAll();
            return null;
        });
    }

    /** Ends this device's processes alone: a phone's companion watch is a system of its own, and goes on. */
    private static void stopDevice(Context c) {
        NativeStopwatch.stop();
        closeVideo();
        boolean watch = Device.current(c) == Device.WATCH;
        killAll(!watch, watch);
    }

    private static void killAll() {
        closeVideo();  // new boot, device switch or shutdown
        killAll(!WatchActivity.companion, true);
    }

    // The native launcher and GPU helpers run in the device home (or its gpu
    // subdirectory). readlink may spell /data/user/0 as /data/data.
    private static boolean watchProcess(File proc) throws ErrnoException {
        String cwd = Os.readlink(proc + "/cwd");
        return cwd.endsWith("/files/watch") || cwd.endsWith("/files/watch/gpu");
    }

    /** `watch`: the processes in the watch's home, a companion's too. `others`: those of the other devices. */
    private static void killAll(boolean others, boolean watch) {
        long began = android.os.SystemClock.uptimeMillis();
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        int mine = 0;
        java.util.List<Integer> hosts = new java.util.ArrayList<>();
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            // A phone's /proc holds a thousand entries and most are other apps' processes: their
            // exe cannot be read (EACCES), so a readlink at each is a refused permission check,
            // and on a phone that is most of what this scan costs (AGENTS.md: seconds). The
            // owner of the directory is the process's uid: one stat, which never looks at the
            // exe, tells whose it is, and only this app's - ikernel's, the GPU host's - go on.
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
            } catch (ErrnoException x) {
                continue;
            }
            ++mine;
            try {
                if (others != watch && watchProcess(e) != watch) continue;
                String exe = exePath(Os.readlink("/proc/" + pid + "/exe"));
                if (exe.endsWith("/libikernel.so")) {
                    android.os.Process.killProcess(pid);
                } else if (exe.endsWith("/" + Gpu.HOST)) {
                    hosts.add(pid);
                } else {
                    for (String program : Gpu.PROGRAMS)
                        if (exe.endsWith("/" + program)) android.os.Process.killProcess(pid);
                }
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
        // What the scan cost, for a bug report: a phone's /proc is a thousand entries and this
        // used to readlink at nearly every one (AGENTS.md: seconds), so the number says whether
        // the uid check is doing what it is there for. Before the wait below, which is the GPU
        // host's time, not the scan's.
        Log.i(TAG, "killAll: " + entries.length + " entries, " + mine + " ours, "
                + (android.os.SystemClock.uptimeMillis() - began) + " ms");
        for (int pid : hosts) {
            try {
                Os.kill(pid, android.system.OsConstants.SIGTERM);
            } catch (ErrnoException x) {
                // gone
            }
        }
        long deadline = android.os.SystemClock.uptimeMillis() + HOST_EXIT_MS;
        for (int pid : hosts) {
            while (new File("/proc/" + pid).exists() && android.os.SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50);
                } catch (InterruptedException x) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (new File("/proc/" + pid).exists()) android.os.Process.killProcess(pid);
        }
    }

    /** Counts live managed child processes of this app (ikernel and GPU helpers) in /proc. */
    private static int countOwnProcesses(boolean watch) {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return -1;
        int self = android.os.Process.myPid();
        int uid = android.os.Process.myUid();
        int count = 0;
        for (File e : entries) {
            int pid;
            try {
                pid = Integer.parseInt(e.getName());
            } catch (NumberFormatException x) {
                continue;
            }
            if (pid == self) continue;
            try {
                if (Os.stat(e.getPath()).st_uid != uid) continue;
                String exe = exePath(Os.readlink("/proc/" + pid + "/exe"));
                if (isManagedProgram(exe) && watchProcess(e) == watch) ++count;
            } catch (ErrnoException x) {
                // not ours, or gone
            }
        }
        return count;
    }

    private static boolean isManagedProgram(String exe) {
        if (exe.endsWith("/libikernel.so")) return true;
        for (String program : Gpu.PROGRAMS)
            if (exe.endsWith("/" + program)) return true;
        return false;
    }

    /** Strips Linux's unlinked-binary suffix so upgraded-APK orphans still match by basename. */
    private static String exePath(String path) {
        final String suffix = " (deleted)";
        return path.endsWith(suffix) ? path.substring(0, path.length() - suffix.length()) : path;
    }

    /**
     * How long the GPU's host may take to write its caches and end (killAll): past its own quiesce
     * deadline (2.5 s, gpu-host.cpp's exit_on_sigterm), so that a quiesce that takes its whole
     * time still reaches the last write.
     */
    private static final long HOST_EXIT_MS = 3000;
}
