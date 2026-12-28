// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * This project's own files for iOS's side that the package carries as assets and puts into
 * the root at every boot, so that they are always of the package's build: the speaker's
 * driver (guest/audio, scripts/build-audio.sh), which scripts/install-audio.sh puts there
 * from a computer, the installer and DNS daemons, and the optional camera provider.
 * The app also installs the managed preference for an 8-bit framebuffer.
 */
final class GuestFiles {
    private static final String TAG = "iDroid";
    private static final long APP_CRYPTEX_BOOT_WAIT_MS = 8_000L;
    private static final long APP_CRYPTEX_BG_DEADLINE_NS = 120_000_000_000L;
    private static final long APP_CRYPTEX_MIN_FREE_BYTES = 64L << 20;
    private static final Object BACKFILL_LOCK = new Object();
    private static final Map<String, BackfillTask> activeBackfills = new HashMap<>();

    private static final class BackfillTask {
        final FirmwareDownload download;
        final Thread thread;

        BackfillTask(FirmwareDownload download, Thread thread) {
            this.download = download;
            this.thread = thread;
        }
    }

    private GuestFiles() { }

    static void install(Context c, File root, boolean enableCamera, boolean enablePackages,
            boolean islandFill, boolean lockScreen, boolean enableCallBridge) {
        Device device = Device.current(c);
        if (device == Device.MAC) {
            copyCached(c, "assets/audio-mac/iDroidAudio.driver/", new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"));
            copyCached(c, "assets/daemons-mac/", new File(root, "usr/libexec"));
            daemonJobs(c, root, false, null, null);
            timeZone(root, device);
            registry(c, root);
            return;
        }
        if (device == Device.TV) {
            // Interrupted boots can otherwise send PreBoard into hardware recovery.
            new File(root, "private/var/mobile/Library/Caches/com.apple.PreBoard/BootCount").delete();
            copyCached(c, "assets/daemons-tv/", new File(root, "usr/libexec"));
            deleteRetiredDaemons(root, "idroid-dns", "idroid-installd");
            copyCached(c, "assets/hooks-tvos/", new File(root, "usr/lib"));
            tvAudio(c, root);
        } else if (device.tvos()) {
            // Interrupted boots can otherwise send PreBoard into hardware recovery.
            new File(root, "private/var/mobile/Library/Caches/com.apple.PreBoard/BootCount").delete();
        }
        if (!device.ios()) {  // the iOS daemons and audio driver are built for iOS
            // The watch also starts with a UTC Data volume, even alongside a local-time phone.
            timeZone(root, device);
            // fwprep's part of an update all the same: its daemon lists and the cache's code
            // patches for a root an older build prepared (iDroid's own jobs it leaves out there).
            daemonJobs(c, root, false, null, null);
            registry(c, root);
            return;
        }
        if (device == Device.PHONE) MicLink.prepare(c, root.getParentFile());
        copyCached(c, "assets/audio/iDroidAudio.driver/", new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"));
        copyCached(c, "assets/daemons/", new File(root, "usr/libexec"));
        deleteRetiredDaemons(root, "idroid-installd", "idroid-dns", "idroid-location", "idroid-cellular");
        if (device == Device.PHONE) {
            // SpringBoard keeps previously published status bar overrides over a restart;
            // idroid-daemon republishes fresh data when cellular is enabled, and clearing
            // here ensures turning cellular off removes stale overrides.
            new File(root, "private/var/mobile/Library/SpringBoard/StatusBarOverrides.archive").delete();
        }
        copyCached(c, "assets/hooks-ios/", new File(root, "usr/lib"));
        // The HEVC (screen mirroring) and ftvc (mirroring, CarPlay) encoders in H264H7.videoencoder.
        // The cache patch mirroring needs is the phone's (tools/fwprep/cache.go).
        int videoEncoders = device == Device.PHONE
                ? copyCached(c, "assets/airplay/", new File(root, "System/Library/VideoEncoders")) : 0;
        if (CarPlay.enabled(c) && videoEncoders == 0) {
            Log.w(TAG, "CarPlay disabled for this boot: the display encoder could not be installed");
            CarPlay.stop();
        }
        if (device == Device.PHONE) {
            callservices(c, root, enableCallBridge);
        }
        copyCached(c, "assets/gamepad/", new File(root, "System/Library/HIDPlugins/ServiceFilters"));
        appCryptex(c, root, device);
        // Package LaunchDaemons are now managed dynamically at runtime by idroid-daemon;
        // fwprep job still cleans up any legacy synthetic entries from older boots.
        boolean jobsReady = daemonJobs(c, root, false,
                device == Device.PHONE ? (islandFill ? "yes" : "no") : null,
                device == Device.PHONE ? (lockScreen ? "yes" : "no") : null);
        if (!jobsReady && CarPlay.enabled(c)) {
            Log.w(TAG, "CarPlay disabled for this boot: the guest services could not be prepared");
            CarPlay.stop();
        }
        shallowFramebuffer(root);
        timeZone(root, device);
        registry(c, root);
        if (enableCamera) camera(c, root);
    }

    /**
     * Cancels any in-flight App cryptex backfill targeting {@code root} and waits briefly for it
     * to exit so callers about to delete or replace {@code root} do not race with it.
     */
    static void cancelAppCryptexBackfill(File root) {
        String key = rootKey(root);
        BackfillTask task;
        synchronized (BACKFILL_LOCK) {
            task = activeBackfills.get(key);
        }
        if (task == null) return;
        task.download.stop();
        task.thread.interrupt();
        try {
            task.thread.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String rootKey(File root) {
        try {
            return root.getCanonicalPath();
        } catch (IOException e) {
            return root.getAbsolutePath();
        }
    }

    /**
     * Roots installed before the App cryptex (141-08824-252.dmg) was unpacked lack
     * private/preboot/Cryptexes/App, leaving System/Cryptexes/App dangling. Without it,
     * launchd spawns xpcproxy for AuthenticationServicesAgent (which exits 78) and holds
     * clients such as TikTok's ASAuthorizationController waiting forever, and Safari's
     * Settings pane is empty. Fetch and unpack the small App cryptex once when missing;
     * offline/metered boots skip downloading cleanly and fwprep job prunes the dangling
     * daemons until it is present.
     *
     * Temporary files live inside {@code root/private/preboot/Cryptexes/.app-backfill} so
     * {@link Kernel#deleteSystem} and {@link FirmwareInstall} remove them together with
     * {@code root}. Downloads resume via {@code .part} and continue in the background after
     * a short boot wait so slow connections complete once instead of restarting on every boot.
     */
    private static void appCryptex(Context c, File root, Device device) {
        String member = device.appCryptex();
        if (member == null) return;
        File appRoot = new File(root, "private/preboot/Cryptexes/App");
        File cryptexesDir = appRoot.getParentFile();
        File backfillDir = new File(cryptexesDir, ".app-backfill");
        File staging = new File(cryptexesDir, "App.new");
        File old = new File(cryptexesDir, "App.old");
        if (new File(appRoot, "usr/libexec/AuthenticationServicesAgent").isFile()) {
            cancelAppCryptexBackfill(root);
            FirmwareInstall.deleteTree(backfillDir);
            FirmwareInstall.deleteTree(staging);
            FirmwareInstall.deleteTree(old);
            return;
        }
        // Recover interrupted extraction leftovers before any early returns.
        FirmwareInstall.deleteTree(staging);
        FirmwareInstall.deleteTree(old);
        File stagedDmg = new File(backfillDir, member);
        File stagedInflated = new File(stagedDmg.getPath() + ".inflated");
        String key = rootKey(root);
        boolean active;
        synchronized (BACKFILL_LOCK) {
            active = activeBackfills.containsKey(key);
        }
        if (!active) stagedInflated.delete();

        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File home = root.getParentFile();
        File existing = FirmwareDownload.file(c, member);
        if (existing.isFile()) cancelAppCryptexBackfill(root);
        File dmg = existing.isFile() ? existing : (stagedDmg.isFile() ? stagedDmg : null);
        if (dmg == null) {
            if (!hasUnmeteredInternet(c)) return;
            if (!hasAppCryptexSpace(c, home)) return;
            BackfillTask task = startAppCryptexBackfill(key, root, cryptexesDir, backfillDir, device, member, stagedDmg);
            try {
                task.thread.join(APP_CRYPTEX_BOOT_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (task.thread.isAlive()) {
                Log.i(TAG, "App cryptex download continuing in background for next boot");
                return;
            }
            if (!stagedDmg.isFile()) return;
            dmg = stagedDmg;
        }
        // Check extraction space for cached, deferred, and newly downloaded images alike;
        // preserve stagedDmg when space is low so a later boot can unpack it without re-downloading.
        if (!hasAppCryptexSpace(c, home)) return;
        boolean fromBackfill = dmg.equals(stagedDmg);
        File extractLog = new File(home, "fwprep-cryptex.log");
        try {
            cryptexesDir.mkdirs();
            Process p = new ProcessBuilder(Pin.wrap(fwprep.getPath(), "extract", dmg.getPath(), staging.getPath()))
                    .redirectErrorStream(true)
                    .redirectOutput(extractLog)
                    .start();
            if (!BootWait.exited(p, 60)) {
                p.destroyForcibly();
                BootWait.exited(p, 5);
                Log.w(TAG, "App cryptex extraction timed out");
                return;
            }
            if (p.exitValue() != 0 || !new File(staging, "usr/libexec/AuthenticationServicesAgent").isFile()) {
                Log.w(TAG, "App cryptex extraction failed (files/fwprep-cryptex.log)");
                if (fromBackfill && !isLowSpaceExtractionFailure(c, home, extractLog)) stagedDmg.delete();
                return;
            }
            if (appRoot.exists() && !appRoot.renameTo(old)) {
                if (!FirmwareInstall.deleteTree(appRoot)) {
                    Log.w(TAG, "cannot replace incomplete App cryptex at " + appRoot);
                    return;
                }
            }
            if (!staging.renameTo(appRoot)) {
                Log.w(TAG, "cannot move App cryptex into " + appRoot);
                if (old.exists()) old.renameTo(appRoot);
                return;
            }
            FirmwareInstall.deleteTree(backfillDir);
            Log.i(TAG, "installed App cryptex into " + appRoot);
        } catch (IOException e) {
            Log.w(TAG, "cannot unpack App cryptex", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            FirmwareInstall.deleteTree(staging);
            FirmwareInstall.deleteTree(old);
        }
    }

    private static BackfillTask startAppCryptexBackfill(String key, File root, File cryptexesDir,
                                                        File backfillDir, Device device,
                                                        String member, File stagedDmg) {
        synchronized (BACKFILL_LOCK) {
            BackfillTask current = activeBackfills.get(key);
            if (current != null && current.thread.isAlive()) return current;
            long deadline = System.nanoTime() + APP_CRYPTEX_BG_DEADLINE_NS;
            if (deadline == 0) deadline = 1L;
            FirmwareDownload download = FirmwareDownload.forMember(device, 5000, 10000, deadline);
            Thread worker = new Thread(() -> {
                try {
                    if (download.isStopped() || !root.isDirectory()) return;
                    if (!cryptexesDir.isDirectory() && !cryptexesDir.mkdirs()) return;
                    if (!backfillDir.isDirectory() && !backfillDir.mkdir()) return;
                    download.fetchMemberResumable(member, stagedDmg);
                } catch (IOException e) {
                    if (!download.isStopped() || download.isTimedOut())
                        Log.w(TAG, "cannot fetch App cryptex " + member, e);
                } finally {
                    synchronized (BACKFILL_LOCK) {
                        BackfillTask registered = activeBackfills.get(key);
                        if (registered != null && registered.thread == Thread.currentThread())
                            activeBackfills.remove(key);
                    }
                }
            }, "idroid-app-cryptex");
            worker.setDaemon(true);
            BackfillTask task = new BackfillTask(download, worker);
            activeBackfills.put(key, task);
            worker.start();
            return task;
        }
    }

    private static boolean hasAppCryptexSpace(Context c, File home) {
        if (new File(home, "setup-ignore-space").exists()) return true;
        if (Setup.freeStorage(c) >= APP_CRYPTEX_MIN_FREE_BYTES) return true;
        Log.w(TAG, "not enough free storage to install App cryptex");
        return false;
    }

    private static boolean isLowSpaceExtractionFailure(Context c, File home, File log) {
        if (!new File(home, "setup-ignore-space").exists() && Setup.freeStorage(c) < APP_CRYPTEX_MIN_FREE_BYTES)
            return true;
        try (InputStream in = new FileInputStream(log)) {
            byte[] buf = new byte[8192];
            int total = 0;
            for (int n; total < buf.length && (n = in.read(buf, total, buf.length - total)) > 0; ) total += n;
            String text = new String(buf, 0, total, java.nio.charset.StandardCharsets.UTF_8)
                    .toLowerCase(java.util.Locale.ROOT);
            return text.contains("no space left on device") || text.contains("enospc");
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasUnmeteredInternet(Context c) {
        try {
            android.net.ConnectivityManager cm = c.getSystemService(android.net.ConnectivityManager.class);
            if (cm == null) return true;
            android.net.Network network = cm.getActiveNetwork();
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps != null
                    && caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && !cm.isActiveNetworkMetered();
        } catch (RuntimeException e) {
            return true;
        }
    }

    // A transient Camera2 failure leaves the installed ISP usable. Rebuild its profile
    // with the last lens inventory so a microphone setting change still takes effect.
    static ProcessBuilder cameraCommand(File fwprep, File root, File provider, File inventory,
                                        org.json.JSONObject lenses, boolean microphone) throws IOException {
        android.util.AtomicFile file = new android.util.AtomicFile(inventory);
        if (lenses != null && lenses.length() != 0) {
            FileOutputStream out = file.startWrite();
            try {
                out.write(lenses.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (IOException e) {
                file.failWrite(out);
                throw e;
            }
        } else if (!new File(root, "System/Library/MediaCapture/ISP.mediacapture").isFile()
                || !inventory.isFile()) {
            return null;
        }
        ProcessBuilder camera = new ProcessBuilder(Pin.wrap(fwprep.getPath(), "camera", root.getPath(),
                provider.getPath(), inventory.getPath()));
        if (microphone) camera.command().add("-microphone");
        return camera;
    }

    private static void camera(Context c, File root) {
        File staging = new File(c.getFilesDir(), "camera-provider");
        if (copyCached(c, "assets/camera/", staging) == 0) return;
        org.json.JSONObject lenses = null;
        try {
            lenses = CameraLink.capabilities(c);
            if (lenses.length() != 0) {
                c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
                        .putBoolean(CameraLink.HAS_WIDE, lenses.has(CameraLink.ULTRA_WIDE)).apply();
            }
        } catch (android.hardware.camera2.CameraAccessException | org.json.JSONException | SecurityException e) {
            Log.w(TAG, "Cannot refresh camera inventory", e);
        }
        try {
            ProcessBuilder camera = cameraCommand(new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so"),
                    root, new File(staging, "ISP.mediacapture"), new File(c.getFilesDir(), "camera-capabilities.json"),
                    lenses, MicLink.available(c));
            if (camera == null) return;
            Process p = camera.redirectErrorStream(true)
                    .redirectOutput(new File(c.getFilesDir(), "fwprep-camera.log")).start();
            if (!BootWait.exited(p, 30)) {
                p.destroyForcibly();
                Log.w(TAG, "Camera preparation timed out");
            } else if (p.exitValue() != 0) Log.w(TAG, "Camera preparation failed (files/fwprep-camera.log)");
        } catch (IOException | SecurityException e) {
            Log.w(TAG, "Cannot prepare camera", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Follow Android's time zone. /var/db/timezone/localtime names the zone, as the firmware's
     * own Settings writes it (a link into /var/db/timezone/zoneinfo, which tzinit points at the
     * system's zone data). `fwprep data` makes a Data volume with UTC there; without this the
     * status bar's clock is the phone's less its offset from UTC. Set at every boot, so that a
     * zone Android changed to while the guest was off holds at the next. A zone the firmware's data
     * does not have leaves the link as it is.
     */
    private static void timeZone(File root, Device device) {
        String zone = java.util.TimeZone.getDefault().getID();
        if (!zone.matches("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*")) return;
        if (!new File(root, "usr/share/zoneinfo.default/" + zone).isFile()) {
            Log.w(TAG, "Guest zone data has no " + zone + ": its time zone stays as it is");
            return;
        }
        String target = "/var/db/timezone/zoneinfo/" + zone;
        setTimeZoneLink(new File(root, "private/var/db/timezone/localtime"), target);
        // macOS seeds /etc/localtime as a separate link directly to US/Pacific.
        // The menu bar and date read that link even when the one above is current.
        if (device == Device.MAC) setTimeZoneLink(new File(root, "private/etc/localtime"), target);
    }

    private static void setTimeZoneLink(File link, String target) {
        try {
            if (target.equals(android.system.Os.readlink(link.getPath()))) return;
        } catch (android.system.ErrnoException e) {
            // No link yet, or not a link: made below.
        }
        try {
            File fresh = new File(link.getPath() + ".new");
            fresh.delete();
            link.getParentFile().mkdirs();
            android.system.Os.symlink(target, fresh.getPath());
            android.system.Os.rename(fresh.getPath(), link.getPath());
        } catch (android.system.ErrnoException e) {
            Log.w(TAG, "cannot set guest time zone at " + link, e);
        }
    }

    /**
     * The IOKit registry of this build's fwprep: `fwprep registry -root` makes it again when an
     * older one made it, from the device tree the root keeps, or, in a root installed before
     * it kept one, from the download's or by updating the existing registry in place.
     */
    private static void registry(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File tree = new File(FirmwareDownload.dir(c), Device.current(c).deviceTree());
        java.util.List<String> cmd = new java.util.ArrayList<>(
                Arrays.asList(fwprep.getPath(), "registry", "-root", root.getPath()));
        if (tree.exists()) cmd.add(tree.getPath());
        Pin.wrap(cmd);  // S20: off the M5 cores (#1961)
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-registry.log"))
                    .start();
            if (!BootWait.exited(p, 30)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep registry failed (files/fwprep-registry.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot make the registry again", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Core Animation composites into an 8-bit framebuffer: a managed preference of the user,
     * CAEnableDeepFramebuffer false, which `fwprep data` writes into a Data volume it makes, and
     * this into one made before. Without it the firmware's display (extended colour) gets a
     * deep framebuffer, RGB10A8_2P_XR10 with its alpha in a plane of its own, whose pipelines
     * read that plane in place, which a GPU without VK_EXT_attachment_feedback_loop_layout
     * cannot (backboardd aborts), and whose 10-bit words the display shows as 8-bit ones.
     * A file there with the key is left as it is.
     */
    private static void shallowFramebuffer(File root) {
        File f = new File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist");
        String key = "CAEnableDeepFramebuffer";
        try {
            if (f.exists() && new String(readAll(f), java.nio.charset.StandardCharsets.ISO_8859_1).contains(key)) return;
            if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) throw new IOException("no " + f.getParent());
            String plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                    + "<plist version=\"1.0\">\n<dict>\n\t<key>" + key + "</key>\n\t<false/>\n</dict>\n</plist>\n";
            File fresh = new File(f.getPath() + ".new");
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(plist.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            fresh.setReadable(true, false);
            if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
        } catch (IOException e) {
            Log.w(TAG, "cannot set the framebuffer's depth", e);
        }
    }

    /**
     * fwprep owns the job cache, which a firmware install replaces: `fwprep job` decides what
     * a root needs (an older prune version, a missing stamp, iDroid's jobs, the guest daemons
     * present) and changes nothing where it is current, so it runs before every boot.
     */
    private static boolean daemonJobs(Context c, File root, boolean packages, String islandFill, String lockScreen) {
        if (!new File(root, "System/Library/xpc/launchd.plist").exists()
                && !new File(root, "System/Library/xpc/launchd.plist.orig").exists()) return false;
        try {
            File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
            if (!fwprep.exists()) {
                Log.w(TAG, "no fwprep in this build: cannot register guest daemons");
                return false;
            }
            java.util.List<String> command = new java.util.ArrayList<>(
                    java.util.Arrays.asList(fwprep.getPath(), "job", "-root", root.getPath()));
            if (packages) command.add("-packages");
            if (CarPlay.enabled(c)) command.add("-carplay");
            if (Device.current(c) == Device.PHONE && Device.WATCH.installed(c))
                command.add("-watch-companion");
            if (islandFill != null) {
                command.add("-island-fill");
                command.add(islandFill);
            }
            if (lockScreen != null) {
                command.add("-lockscreen");
                command.add(lockScreen);
            }
            Pin.wrap(command);  // S20: off the M5 cores (#1961)
            Process p = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-job.log"))
                    .start();
            if (!BootWait.exited(p, 30)) p.destroy();
            else if (p.exitValue() == 0) return true;
            else Log.w(TAG, "fwprep job failed (files/fwprep-job.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot register guest daemons", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    /** Deletes retired per-service daemon binaries now consolidated into idroid-daemon. */
    private static void deleteRetiredDaemons(File root, String... names) {
        for (String name : names) {
            new File(root, "usr/libexec/" + name).delete();
        }
    }

    /** Applies exact POSIX permissions (e.g. 0755 or 0644), propagating errors as IOException. */
    static void chmod(File f, int mode) throws IOException {
        try {
            android.system.Os.chmod(f.getPath(), mode);
        } catch (android.system.ErrnoException e) {
            throw new IOException("chmod " + Integer.toOctalString(mode) + " " + f, e);
        }
    }

    /**
     * The package's files under `prefix` into `to`, where they differ; none: nothing.
     * Returns how many files the package has there (0 also when it cannot be read).
     * Does not write a persistent stamp so one-off staging destinations do not accumulate stamps.
     */
    static int copy(Context c, String prefix, File to) {
        return copy(c, prefix, to, false);
    }

    static boolean stopwatch(Context c, Device device, File root) {
        if (device != Device.PHONE && device != Device.WATCH) return false;
        String prefix = device == Device.PHONE ? "native-clock-phone/" : "native-clock-watch/";
        try (java.io.InputStream ignored = c.getAssets().open(prefix + "idroid-stopwatch.dylib")) {
            return copyCached(c, "assets/" + prefix, new File(root, "usr/libexec")) > 0;
        } catch (IOException missing) {
            return false;
        }
    }

    /**
     * Stages the bundled iDroidAudio HAL plug-in for Apple TV by adapting its Info.plist
     * to AppleTVOS and retargeting the iOS binary via `fwprep tv-binary`.
     */
    private static void tvAudio(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        File dest = new File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver");
        File stage = new File(root.getParentFile(), "iDroidAudio.ios");
        File target = new File(dest, "iDroidAudio");
        File plist = new File(dest, "Info.plist");
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            ZipEntry binEntry = apk.getEntry("assets/audio/iDroidAudio.driver/iDroidAudio");
            ZipEntry plistEntry = apk.getEntry("assets/audio/iDroidAudio.driver/Info.plist");
            if (binEntry == null || plistEntry == null) return;
            if (!dest.isDirectory() && !dest.mkdirs()) throw new IOException("cannot create " + dest);
            chmod(dest, 0755);

            byte[] rawInfo;
            try (InputStream in = apk.getInputStream(plistEntry)) {
                rawInfo = readAll(in);
            }
            String infoXml = new String(rawInfo, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("<string>iPhoneOS</string>", "<string>AppleTVOS</string>");
            byte[] infoBytes = infoXml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (!plist.isFile() || plist.length() != infoBytes.length || !Arrays.equals(readAll(plist), infoBytes)) {
                File tmp = new File(plist.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    out.write(infoBytes);
                }
                chmod(tmp, 0644);
                if (!tmp.renameTo(plist)) throw new IOException("cannot install " + plist);
            }

            byte[] src;
            try (InputStream in = apk.getInputStream(binEntry)) {
                src = readAll(in);
            }
            if (!stage.isFile() || stage.length() != src.length || !Arrays.equals(readAll(stage), src)) {
                File tmp = new File(stage.getPath() + ".new");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    out.write(src);
                }
                if (!tmp.renameTo(stage)) throw new IOException("cannot stage " + stage);
            }
            // Always run tv-binary so a previously interrupted or failed upgrade is retried;
            // fwprep's replaceFile leaves an already-current target untouched.
            Process p = new ProcessBuilder(Pin.wrap(fwprep.getPath(), "tv-binary", stage.getPath(), target.getPath()))
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-tv-audio.log"))
                    .start();
            if (!BootWait.exited(p, 30)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep tv-binary iDroidAudio failed");
        } catch (IOException e) {
            Log.w(TAG, "cannot install tvOS audio driver", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The outgoing Phone call bridge adapter, installed only when opted in, granted, and not in safe boot (CallLink). */
    private static void callservices(Context c, File root, boolean on) {
        File daemon = new File(root, "usr/libexec/idroid-callservices");
        if (on) copyCached(c, "assets/callservices/", daemon.getParentFile());
        else daemon.delete();
    }

    /** Same as {@link #copy(Context, String, File)} with a persistent fingerprint stamp for stable destinations. */
    private static int copyCached(Context c, String prefix, File to) {
        return copy(c, prefix, to, true);
    }

    private static int copy(Context c, String prefix, File to, boolean useStamp) {
        try {
            File stamp = useStamp
                    ? BundleAssets.stampFile(new File(c.getFilesDir(), "bundle-stamps"), prefix, to)
                    : null;
            return BundleAssets.install(
                    new File(c.getApplicationInfo().sourceDir), prefix, to, true, GuestFiles::chmod, stamp);
        } catch (IOException e) {
            Log.w(TAG, "cannot install " + prefix, e);
            return 0;
        }
    }

    // An APK built without the iOS SDK has no bundled files to update.
    static boolean differs(Context c, String prefix, File installed) throws IOException {
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                File file = new File(installed, e.getName().substring(prefix.length()));
                if (!file.isFile() || file.length() != e.getSize()) return true;
                try (InputStream in = apk.getInputStream(e)) {
                    if (!Arrays.equals(readAll(in), readAll(file))) return true;
                }
            }
        }
        return false;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }
}
