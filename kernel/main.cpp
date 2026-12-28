// SPDX-License-Identifier: GPL-3.0-or-later

// ikernel: runs one iOS program from the firmware root with this process as its kernel.
//
//   ikernel --root DIR [--direct-lookup] [--log trap,missing,load,vm,path] [-e KEY=VALUE]... /guest/path [args...]
#include <cstdint>
#include <dirent.h>
#include <signal.h>
#include <sys/stat.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "aks.h"
#include "avc.h"
#include "battery.h"
#include "bluetooth.h"
#include "bluetooth_audio.h"
#include "callbridge.h"
#include "cellular.h"
#include "cpu_topo.h"
#include "darwin.h"
#include "device_id.h"
#include "diskimage.h"
#include "fileport.h"
#include "fsevents.h"
#include "sensors.h"
#include "gpu.h"
#include "home_cores.h"
#include "hostlink.h"
#include "identity.h"
#include "isa_compat.h"
#include "torch.h"
#include "wifi.h"
#include "commpage.h"
#include "loader.h"
#include "log.h"
#include "path.h"
#include "signals.h"
#include "threads.h"
#include "tcp_endpoints.h"
#include "ipc.h"
#include "kcdata.h"
#include "iokit.h"
#include "sandbox.h"
#include "shm.h"
#include "sysv_sem.h"
#include "sysv_shm.h"
#include "proc.h"
#include "iokit.h"
#include "iosurface.h"
#include "memobj.h"
#include "vm.h"

using namespace idroid;

namespace idroid {
char g_exe_path[1024];
bool g_carplay = false;
}

namespace {

void usage() {
  fprintf(stderr,
          "usage: ikernel --root DIR [--direct-lookup] [--log trap,missing,load,vm,path] [-e KEY=VALUE]... "
          "[--device-model MODEL] [--phone-display WxH@SCALE] [--dynamic-island activities|always] [--allow-passcode] [--panel-port N] [--panel-socket PATH] [--audio-socket PATH] [--panel WxH[@PPI]] [--touch-rotate DEG] [--refresh HZ] [--glass-lead US] [--home-cores] [--adaptive-phase] [--no-frame-pace] [--serial SERIAL] [--packages] [--tweaks] [--gpu SOCKET | --gpu-record FILE] [--gpu-not PROGRAM]... [--gpu-only PROGRAM]... "
          "[--bluetooth-socket PATH] [--carplay-bluetooth] [--carplay] [--casefold-volume PATH] "
          "[--scratch DIR] [--pacga-trap] [--rcv-spin US] [--battery-socket PATH] [--torch-socket PATH] [--wifi-socket PATH] "
          "[--gamepad SLOT VID PID FLAGS UUID NAME]... [--keyboard SLOT VID PID FLAGS UUID NAME]... [--mouse SLOT VID PID FLAGS UUID NAME]... "
          "[--p-cores PROGRAMS] [--e-cores PROGRAMS] "
          "[--avc-decoder] [--hevc-decoder] [--vp9-decoder] [--av1-decoder] "
          "/guest/program [args...]\n");
  exit(2);
}

uint32_t parse_log(const char* s) {
  uint32_t m = 0;
  struct { const char* n; Log l; } kNames[] = {
      {"trap", Log::kTrap}, {"missing", Log::kMissing}, {"load", Log::kLoad},
      {"vm", Log::kVm}, {"path", Log::kPath}, {"enter", Log::kEnter}, {"caller", Log::kCaller},
      {"frames", Log::kFrames}};
  char buf[256];
  snprintf(buf, sizeof buf, "%s", s);
  char* save = nullptr;
  for (char* tok = strtok_r(buf, ",", &save); tok; tok = strtok_r(nullptr, ",", &save))
    for (auto& n : kNames)
      if (strcmp(tok, n.n) == 0) m |= static_cast<uint32_t>(n.l);
  return m;
}

// Until the guest's handlers are in place: a system call the host's own seccomp filter
// rejects (an Android app's processes run under one) would end the process silently.
void host_rejects_syscall(int, siginfo_t* si, void*) {
  char line[96];
  int n = snprintf(line, sizeof line, "ikernel: the host's seccomp filter rejects system call %d\n", si->si_syscall);
  if (n > 0) {
    const size_t len = static_cast<size_t>(n) >= sizeof line ? sizeof line - 1 : static_cast<size_t>(n);
    if (write(2, line, len) < 0) {}
  }
  _exit(126);
}

}  // namespace

int main(int argc, char** argv) {
  {
    struct sigaction sa{};
    sa.sa_sigaction = host_rejects_syscall;
    sa.sa_flags = SA_SIGINFO;
    sigaction(SIGSYS, &sa, nullptr);
  }
  const char* root = nullptr;
  const char* device_model = nullptr;
  const char* display = nullptr;
  const char* gpu_record = nullptr;
  const char* gpu_host = nullptr;
  const char* scratch = nullptr;
  const char* fold_volume = nullptr;
  const char* battery_socket = nullptr;
  const char* torch_socket = nullptr;
  const char* call_socket = nullptr;
  const char* wifi_socket = nullptr;
  int first_pid = -1;
  bool packages_enabled = false;
  bool home_placement = false;
  const char* envs[64];
  int nenv = 0;
  envs[nenv++] = "PATH=/usr/bin:/bin:/usr/sbin:/sbin";
  envs[nenv++] = "HOME=/var/root";
  envs[nenv++] = "TMPDIR=/tmp/";
  int i = 1;
  for (; i < argc && argv[i][0] == '-'; ++i) {
    if (!strcmp(argv[i], "--root") && i + 1 < argc) root = argv[++i];
    else if (!strcmp(argv[i], "--direct-lookup")) path::g_direct_lookup = true;
    else if (!strcmp(argv[i], "--avc-decoder")) avc::requested |= avc::kAvc;
    else if (!strcmp(argv[i], "--hevc-decoder")) avc::requested |= avc::kHevc;
    else if (!strcmp(argv[i], "--vp9-decoder")) avc::requested |= avc::kVp9;
    else if (!strcmp(argv[i], "--av1-decoder")) avc::requested |= avc::kAv1;
    else if (!strcmp(argv[i], "--log") && i + 1 < argc) g_log_mask |= parse_log(argv[++i]);
    else if (!strcmp(argv[i], "-e") && i + 1 < argc && nenv < 62) envs[nenv++] = argv[++i];
    else if ((!strcmp(argv[i], "--guest-env") || !strcmp(argv[i], "--system-env")) && i + 1 < argc &&
             proc::g_nguest_env < 16) {
      proc::g_guest_env_all[proc::g_nguest_env] = argv[i][2] == 's';
      proc::g_guest_env[proc::g_nguest_env++] = argv[++i];
    }
    else if (!strcmp(argv[i], "--probe-after") && i + 1 < argc) g_probe_after = static_cast<uint32_t>(atoi(argv[++i]));
    else if (!strcmp(argv[i], "--poke") && i + 1 < argc) {
      char* end;
      uint64_t addr = strtoull(argv[++i], &end, 16);
      if (*end == '=') poke_add(addr, static_cast<uint32_t>(strtoul(end + 1, nullptr, 16)));
    }
    else if (!strcmp(argv[i], "--probe") && i + 1 < argc) {
      char* end;
      uint64_t addr = strtoull(argv[++i], &end, 16);
      int hits = 1, reg = -1;
      long long off = 0, off2 = INT64_MIN;
      if (*end == ':') hits = static_cast<int>(strtol(end + 1, &end, 10));
      if (*end == ':') reg = static_cast<int>(strtol(end + 1, &end, 10));
      if (*end == ':') off = strtoll(end + 1, &end, 16);
      if (*end == ':') off2 = strtoll(end + 1, &end, 16);
      probe_add(addr, hits, reg, off, off2);
    }
    else if (!strcmp(argv[i], "--pid") && i + 1 < argc) first_pid = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--pacga-trap")) isa_compat::set_pacga_stubs(false);
    else if (!strcmp(argv[i], "--device-model") && i + 1 < argc) device_model = argv[++i];
    else if (!strcmp(argv[i], "--phone-display") && i + 1 < argc) display = argv[++i];
    else if (!strcmp(argv[i], "--dynamic-island") && i + 1 < argc) {
      const char* how = argv[++i];
      if (strcmp(how, "always") && strcmp(how, "activities")) usage();
      iokit::g_dynamic_island = true;
    }
    else if (!strcmp(argv[i], "--allow-passcode")) iokit::g_allow_passcode = true;
    else if (!strcmp(argv[i], "--panel-port") && i + 1 < argc) hostlink::g_port = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--panel-socket") && i + 1 < argc) {
      const char* path = argv[++i];
      hostlink::g_panel_socket = *path ? path : nullptr;
    }
    else if (!strcmp(argv[i], "--audio-socket") && i + 1 < argc) {
      const char* path = argv[++i];
      hostlink::g_audio_socket = *path ? path : nullptr;
    }
    else if (!strcmp(argv[i], "--panel") && i + 1 < argc) {
      unsigned pw = 0, ph = 0, ppi = 0;
      const int n = sscanf(argv[++i], "%ux%u@%u", &pw, &ph, &ppi);
      if (n >= 2 && pw >= 320 && pw <= 4096 && ph >= 320 && ph <= 4096) {
        iokit::g_panel_width = pw;
        iokit::g_panel_height = ph;
        if (n == 3 && ppi >= 120 && ppi <= 1000) iokit::g_panel_ppi = ppi;
      }
    }
    else if (!strcmp(argv[i], "--bluetooth-socket") && i + 1 < argc) bluetooth::socket_path = argv[++i];
    else if (!strcmp(argv[i], "--carplay")) g_carplay = true;
    else if (!strcmp(argv[i], "--carplay-bluetooth")) bluetooth::wireless_iap = true;
    else if (!strcmp(argv[i], "--battery-socket") && i + 1 < argc) battery_socket = argv[++i];
    else if (!strcmp(argv[i], "--touch-rotate") && i + 1 < argc) {
      const int deg = atoi(argv[++i]);
      if (deg == 0 || deg == 90 || deg == 180 || deg == 270) iokit::g_touch_rotate = deg;
    }
    else if (!strcmp(argv[i], "--torch-socket") && i + 1 < argc) torch_socket = argv[++i];
    else if (!strcmp(argv[i], "--call-socket") && i + 1 < argc) call_socket = argv[++i];
    else if (!strcmp(argv[i], "--wifi-socket") && i + 1 < argc) wifi_socket = argv[++i];
    else if ((!strcmp(argv[i], "--keyboard") || !strcmp(argv[i], "--mouse") || !strcmp(argv[i], "--gamepad")) &&
             i + 6 < argc) {
      bool mouse = !strcmp(argv[i], "--mouse"), pad = !strcmp(argv[i], "--gamepad");
      unsigned slot = atoi(argv[i + 1]);
      if (slot >= (pad ? hostlink::kGamepads : mouse ? hostlink::kMice : hostlink::kKeyboards)) usage();
      auto& k = (pad ? hostlink::boot_gamepads : mouse ? hostlink::boot_mice : hostlink::boot_keyboards)[slot];
      k.vendor = atoi(argv[i + 2]);
      k.product = atoi(argv[i + 3]);
      k.flags = atoi(argv[i + 4]);
      snprintf(k.uuid, sizeof k.uuid, "%s", argv[i + 5]);
      const char* name = argv[i + 6];
      size_t length = strnlen(name, sizeof k.name - 1);
      while (length && (name[length] & 0xc0) == 0x80) --length;
      memcpy(k.name, name, length);
      k.name[length] = 0;
      i += 6;
    }
    else if (!strcmp(argv[i], "--serial") && i + 1 < argc) iokit::set_serial(argv[++i]);
    else if (!strcmp(argv[i], "--refresh") && i + 1 < argc) {
      // The panel's refresh rate. The framebuffer here reports no timing of its own, so Core
      // Animation takes its display's beat from its default (60 a second) or from this
      // variable of its render server's environment; its clients learn the rate from the
      // server. Where the screen tells when each swap was on the glass, the beat keeps this
      // rate and takes the screen's phase and exact period (kernel/iokit.cpp, the display's
      // frame info).
      const int hz = atoi(argv[++i]);
      static char beat[40];
      if (hz >= 10 && hz <= 240) {
        hostlink::g_refresh_hz = hz;
        snprintf(beat, sizeof beat, "CA_HEARTBEAT_RATE=%d", hz);
        proc::g_panel_env = beat;
      }
    }
    else if (!strcmp(argv[i], "--glass-lead") && i + 1 < argc) iokit::g_glass_lead_us = atoi(argv[++i]);
    else if (!strcmp(argv[i], "--home-cores")) home_placement = true;
    else if (!strcmp(argv[i], "--adaptive-phase")) iokit::g_adaptive_phase = true;
    else if (!strcmp(argv[i], "--no-frame-pace")) iokit::g_frame_pace = false;
    else if (!strcmp(argv[i], "--gpu-record") && i + 1 < argc) gpu_record = argv[++i];
    else if (!strcmp(argv[i], "--gpu") && i + 1 < argc) gpu_host = argv[++i];
    else if (!strcmp(argv[i], "--gpu-only") && i + 1 < argc) gpu::allow_only(argv[++i]);
    else if (!strcmp(argv[i], "--gpu-not") && i + 1 < argc) gpu::keep_from(argv[++i]);
    else if (!strcmp(argv[i], "--scratch") && i + 1 < argc) scratch = argv[++i];
    else if (!strcmp(argv[i], "--casefold-volume") && !fold_volume && i + 1 < argc) fold_volume = argv[++i];
    else if (!strcmp(argv[i], "--packages")) packages_enabled = true;
    else if (!strcmp(argv[i], "--tweaks")) proc::g_tweaks_enabled = true;
    else if (!strcmp(argv[i], "--p-cores") && i + 1 < argc) proc::g_p_core_programs = argv[++i];
    else if (!strcmp(argv[i], "--e-cores") && i + 1 < argc) proc::g_e_core_programs = argv[++i];
    else if (!strcmp(argv[i], "--no-qos-nice")) threads::g_qos_nice = false;
    else if (!strcmp(argv[i], "--rcv-spin") && i + 1 < argc) {
      const int us = atoi(argv[++i]);
      shm::g_spin_cap_us = us <= 0 ? 0 : us > 10000 ? 10000 : static_cast<uint32_t>(us);
    }
    else if (!strcmp(argv[i], "--only") && i + 1 < argc) snprintf(g_log_only, sizeof g_log_only, "%s", argv[++i]);
    else usage();
  }
  if (!root || i >= argc) usage();
  // With one CPU what a watcher waits for can only come once it stops.
  if (sysconf(_SC_NPROCESSORS_ONLN) <= 1) shm::g_spin_cap_us = 0;
  proc::g_packages_enabled = packages_enabled;
  proc::g_tweaks_enabled = proc::g_tweaks_enabled && packages_enabled;
  if (packages_enabled) {
    envs[0] = "PATH=/var/jb/usr/bin:/var/jb/bin:/var/jb/usr/sbin:/var/jb/sbin:/usr/bin:/bin:/usr/sbin:/sbin";
  }
  const char* program = argv[i];
  snprintf(g_exe_path, sizeof g_exe_path, "%s", program);

  rlimit was, files;
  bool have_limits = fileport::raise_open_files(was, files);
  log_init();
  if (!have_limits) logf("ikernel: cannot read open-file limit");
  else if (files.rlim_cur != was.rlim_cur || files.rlim_cur <= fileport::kPrivate)
    logf("ikernel: open files per process: %llu, was %llu%s",
         static_cast<unsigned long long>(files.rlim_cur), static_cast<unsigned long long>(was.rlim_cur),
         files.rlim_cur <= fileport::kPrivate ? ": too few for fileports" : "");
  threads::qos_nice_init();
  if (scratch) path::set_shm_parent(scratch);
  path::set_root(root);
  if (bluetooth::socket_path) {
    // Keep the idle VM fallback for other roots or a developer's own transport.
    const auto& model = identity::get();
    if (!bluetooth::supported(model.machine, model.os_build, bluetooth::socket_path))
      bluetooth::socket_path = nullptr;
    for (int j = 0; j < proc::g_nguest_env; ++j)
      if (!strncmp(proc::g_guest_env[j], "BT_HCI_TRANSPORT=", sizeof("BT_HCI_TRANSPORT=") - 1))
        bluetooth::socket_path = nullptr;
  }
  if (g_carplay) {
    g_carplay = bluetooth::socket_path && wifi_socket && !scratch && identity::phone() &&
                !strcmp(program, "/sbin/launchd");
    if (g_carplay) bluetooth::wireless_iap = true;
  }
  if (device_model && !identity::configure_device_model(device_model)) usage();
  if (display) {
    if (!identity::configure_display(display)) usage();
    // 和 --panel 共用显示时序更新，避免缩放后仍上报固件的原始尺寸。
    const auto& phone = identity::get();
    iokit::g_panel_width = phone.panel_width;
    iokit::g_panel_height = phone.panel_height;
    iokit::g_panel_ppi = phone.panel_ppi;
  }
  // Determine System-volume seal policy once from the host-selected guest root and preserve
  // it across all guest fork/exec calls (never derived from guest Mach-O metadata).
  darwin::g_macos_ssv = identity::mac();
  if (fold_volume && !trap::set_casefold_volume(fold_volume)) {
    logf("ikernel: --casefold-volume requires a casefold directory under /Users/darwin/");
    return 2;
  }
  // Load or persist the per-installation AppleKeyStore master key outside the canonical guest
  // rootfs once before the first fork so every guest process shares the same key material.
  // Keep aks.key alongside the Data volume when migrating an installation; legacy plaintext
  // envelopes remain readable without authentication for pre-existing Data volumes.
  if (!aks::init_master_key(path::root(), scratch)) {
    logf("ikernel: cannot initialize AppleKeyStore master key beside %s (errno %d)", path::root(), errno);
  }
  // Load or generate the installation's persistent device identity once before the first fork
  // so IOKit, gethostuuid(), and network interfaces all agree.
  device_id::init();
  if (!scratch) device_id::sync_mobilegestalt_cache(root);
  {
    // The volume link's socket, beside the root (the app's files directory): a filesystem
    // socket there is this app's alone, its directory being 0700.
    std::string d(root);
    size_t slash = d.find_last_of('/');
    if (slash != std::string::npos) d.resize(slash);
    hostlink::g_volume_socket = strdup((d + "/volume.sock").c_str());
  }
  if (identity::ios() && !scratch) {
    // MobileGestalt caches its answers, main-screen-width, -height and -scale among them, and
    // rebuilds the cache only for a new build (its CacheVersion), as a phone's screen never
    // changes. iDroid's does (--phone-display): SpringBoard would lay the home screen out for
    // the cached screen (icons of a 320-point layout on a 390-point screen). The cache is
    // dropped when the display, whether it has a Dynamic Island (--dynamic-island, the
    // device tree's shape of it), or the overridden --device-model differs from the last
    // boot's, recorded beside the root. The display is the one IOKit describes: --panel's
    // where it is given.
    const auto& phone = identity::get();
    const unsigned width = iokit::g_panel_width ? iokit::g_panel_width : phone.panel_width;
    const unsigned height = iokit::g_panel_height ? iokit::g_panel_height : phone.panel_height;
    identity::sync_mobilegestalt_mode(root, width, height, iokit::g_dynamic_island);
  }
  {
    // A boot starts with no POSIX shared memory objects.
    const char* cmd = path::shm_dir();
    if (DIR* d = opendir(cmd)) {
      while (dirent* e = readdir(d)) {
        if (e->d_name[0] == '.') continue;
        char f[path::kMax + 300];
        snprintf(f, sizeof f, "%s/%s", cmd, e->d_name);
        unlink(f);
      }
      closedir(d);
    }
  }
  cpu_topo::init();
  shm::init();
  path::init_root_cache_gen(shm::make<std::atomic<uint32_t>>());
  if (home_placement && cpu_topo::info().heterogeneous && cpu_topo::info().p_cpus >= 2)
    home_cores::until = shm::make<std::atomic<uint32_t>>();
  sandbox::init();
  if (bluetooth::socket_path) bluetooth::audio::init();
  trap::init_status_lock();  // serialize file status flag updates across guest processes
  hostlink::init_brightness();  // before fork: guest backlight publishes into shm for the panel
  hostlink::init();
  trap::init_ino_cache();  // before the first fork: shared fsgetpath/openbyid inode cache
  // The disk images' volumes an earlier boot left: gone. Only by the macOS system's own boot
  // (not a --scratch run or a single program beside a running guest, whose volumes they are).
  if (identity::mac() && !scratch && !strcmp(program, "/sbin/launchd")) diskimage::boot();
  trap::init_boot_session();
  iokit::init_panel_power();
  battery::init();  // before the first fork: every guest process reads the same report
  cellular::init();  // the same for the phone's SIM cards
  sensors::init();  // the same for location fixes
  wifi::init();
  torch::init();  // before the first fork: shared torch state and requests
  callbridge::init();  // before the first fork: shared call-control queue and state
  if (wifi_socket) wifi::enable();
  // Start host link listeners before the rest of kernel setup so Android providers
  // connect and send their initial reports while IOKit, IPC, GPU, and VM initialize.
  const bool wait_battery = battery_socket && hostlink::serve_battery(battery_socket);
  if (wait_battery) battery::enable();
  const bool wait_wifi = wifi_socket && hostlink::serve_wifi(wifi_socket);
  if (torch_socket) hostlink::serve_torch(torch_socket);
  if (call_socket && identity::phone()) hostlink::serve_call(call_socket);
  iokit::init();
  iokit::init_passcode(path::root(), scratch);
  // launchd is pid 1; other first programs (tests) get an ordinary pid, since pid 1
  // makes dyld point stdin/stdout/stderr at /dev/null.
  if (first_pid < 0) first_pid = strcmp(program, "/sbin/launchd") == 0 ? 1 : 100;
  ipc::init(first_pid);
  proc::init_first(first_pid);
  sysv_sem::init();
  sysv_shm::init();
  proc::load_tweak_daemons();
  fileport::init();
  fsevents::init();
  if (darwin::g_macos_ssv) tcp_endpoints::init();
  memobj::init();
  kcdata::init();
  if (first_pid == 1) memobj::start_collector();
  iosurface::init();
  iokit::init_input();
  // A GPU device recorded on a host: the accelerator Metal finds answers for it.
  if (gpu_host ? !gpu::use_host(gpu_host) : gpu_record && !gpu::use_record(gpu_record)) exit(2);
  // A boot: CoreVideo's rows at the alignment IOSurface's are, before cfprefsd starts.
  if (first_pid == 1) gpu::write_corevideo_alignment();
  vm::reserve_all();
  if (wait_battery || wait_wifi) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    if (wait_battery && !battery::wait_for_report_until(deadline))
      logf("ikernel: battery link: no initial reading");
    if (wait_wifi && !wifi::wait_for_report_until(deadline))
      logf("ikernel: wifi link: no initial reading");
  }
  // Android's Zygote starts app processes with umask 0077; XNU's PID 1 starts with CMASK
  // (0022). Reset it right before entering the guest so daemons like macOS's installd do not
  // create /Applications folders as 0700 root:wheel (unreadable by user darwin).
  umask(0022);
  install_signal_handlers();
  install_seccomp();
  // Load launchdhook-idroid.dylib into PID 1 (/sbin/launchd) on iOS/tvOS when present,
  // aligning with vphone-cli's LaunchHook -> SystemHook injection chain.
  static std::string launchd_insert_env;
  if (first_pid == 1 && !identity::mac()) {
    char hook_host[path::kMax];
    if (path::resolve("/usr/lib/launchdhook-idroid.dylib", true, hook_host) == 0 &&
        access(hook_host, R_OK) == 0) {
      int insert_idx = -1;
      for (int e = 0; e < nenv; ++e) {
        if (envs[e] && strncmp(envs[e], "DYLD_INSERT_LIBRARIES=", 22) == 0) {
          insert_idx = e;
          break;
        }
      }
      if (insert_idx >= 0) {
        if (strstr(envs[insert_idx] + 22, "/usr/lib/launchdhook-idroid.dylib") == nullptr) {
          launchd_insert_env = std::string("DYLD_INSERT_LIBRARIES=/usr/lib/launchdhook-idroid.dylib:") +
                               (envs[insert_idx] + 22);
          envs[insert_idx] = launchd_insert_env.c_str();
        }
      } else if (nenv < 31) {
        envs[nenv++] = "DYLD_INSERT_LIBRARIES=/usr/lib/launchdhook-idroid.dylib";
      }
    }
  }
  envs[nenv] = nullptr;
  char* gargv[64];
  int gargc = 0;
  for (int k = i; k < argc && gargc < 63; ++k) gargv[gargc++] = argv[k];
  gargv[gargc] = nullptr;
  proc::exec_image(program, program, gargv, envs);
}
