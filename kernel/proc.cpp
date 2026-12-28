// SPDX-License-Identifier: GPL-3.0-or-later

#include "proc.h"

#include "battery.h"
#include "bluetooth.h"
#include "bluetooth_audio.h"
#include "bsd_aio.h"
#include "fileport.h"
#include "fsevents.h"
#include "gpu.h"
#include "home_cores.h"
#include "hostlink.h"
#include "identity.h"
#include "launch_boost.h"
#include "panel_clients.h"
#include "iokit.h"
#include "iosurface.h"
#include "mig.h"
#include "pthread_cancel.h"
#include "readahead.h"
#include "torch.h"
#include "wifi.h"

#include <dirent.h>
#include <fcntl.h>
#include <signal.h>
#include <sched.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysinfo.h>
#include <sys/wait.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

#include "commpage.h"
#include "diskimage.h"
#include "cred.h"
#include "cpu_topo.h"
#include "darwin.h"
#include "ipc.h"
#include "kevent.h"
#include "loader.h"
#include "log.h"
#include "maps_reader.h"
#include "path.h"
#include "sandbox.h"
#include "shm.h"
#include "signals.h"
#include "swap_warm.h"
#include "sysv_sem.h"
#include "sysv_shm.h"
#include "threads.h"
#include "vm.h"

namespace idroid {
extern char g_exe_path[1024];
}

namespace idroid::proc {
// A knote lives in its owner's private address space. Keep its last status
// in shared memory so collection in another process can precede delivery.
struct ExitWatch {
  ExitWatch* next;
  int32_t owner, target, status;
};
const char* g_guest_env[16];
bool g_guest_env_all[16];
int g_nguest_env = 0;
const char* g_p_core_programs = nullptr;
const char* g_e_core_programs = nullptr;
bool g_packages_enabled = false;
bool g_tweaks_enabled = false;
const char* g_panel_env = nullptr;
namespace {

namespace d = idroid::darwin;
enum : uint32_t { kIdle, kStarting, kStarted };
std::atomic<uint32_t> g_reaper{kIdle};
bool g_frame_thread_sent = false;

pid_t fork_guest(int32_t inherit_shm_child_pid = 0) {
  loader::stop_cache_prefetch();
  mig::before_fork();
  battery::before_fork();
  hostlink::battery_before_fork();
  hostlink::volume_before_fork();
  torch::before_fork();
  hostlink::torch_before_fork();
  hostlink::call_before_fork();
  wifi::before_fork();
  hostlink::wifi_before_fork();
  fileport::before_fork();
  trap::necp_before_fork();
  // IOSurface attach acquires its local lock before the GPU RAM lock.
  iosurface::before_fork();
  sysv_shm::before_fork();
  if (inherit_shm_child_pid > 0 && !sysv_shm::inherit_locked(self_pid(), inherit_shm_child_pid)) {
    sysv_shm::after_fork(false);
    iosurface::after_fork(false);
    trap::necp_after_fork();
    fileport::after_fork(false);
    hostlink::wifi_after_fork(false);
    wifi::after_fork(false);
    hostlink::torch_after_fork(false);
    torch::after_fork(false);
    hostlink::volume_after_fork(false);
    hostlink::battery_after_fork(false);
    battery::after_fork(false);
    mig::after_fork(false);
    errno = ENOMEM;
    return -1;
  }
  gpu::before_fork();
  trap::codesign_before_fork();
  trap::open_before_fork();
  kevent::before_fork();
  sandbox::before_fork();
  probes_before_fork();
  // Last, as nothing is taken under these two. A copy to or from the guest under any lock
  // above can fault, and the handler takes the VM lock where it maps the page.
  vm::before_fork();
  vm::share_before_fork();
  pid_t child;
  int saved_errno;
  {
    auto placement = home_cores::before_clone();
    launch_boost::CloneGuard boost_guard;
    child = ::fork();
    saved_errno = errno;
    boost_guard.after_fork(child == 0);
  }
  vm::share_after_fork();
  vm::after_fork();
  probes_after_fork();
  sandbox::after_fork(child == 0);
  kevent::after_fork(child == 0);
  trap::open_after_fork(child == 0);
  trap::codesign_after_fork(child == 0);
  if (child == 0) {
    shm::reset_after_fork();
    bluetooth::audio::reset_after_fork();
    trap::reset_fd_slots_after_fork();
    path::fork_child();
    readahead::reset_launch_window();
    g_reaper.store(kIdle, std::memory_order_relaxed);
    g_frame_thread_sent = false;
  }
  gpu::after_fork(child == 0);
  if (child < 0 && inherit_shm_child_pid > 0) sysv_shm::release(inherit_shm_child_pid);
  sysv_shm::after_fork(child == 0);
  iosurface::after_fork(child == 0);
  trap::necp_after_fork();
  fileport::after_fork(child == 0);
  hostlink::wifi_after_fork(child == 0);
  wifi::after_fork(child == 0);
  hostlink::call_after_fork(child == 0);
  hostlink::torch_after_fork(child == 0);
  torch::after_fork(child == 0);
  hostlink::volume_after_fork(child == 0);
  hostlink::battery_after_fork(child == 0);
  battery::after_fork(child == 0);
  mig::after_fork(child == 0);
  errno = saved_errno;
  return child;
}

struct DyldInfo {
  uint64_t addr, size;
  bool finalized;
};

struct Proc {
  DyldInfo dyld;
  bool used;
  bool exited;
  bool cleanup_pending;  // collected, invisible to lookup, slot reserved until task_destroy returns
  bool suspended_spawn;  // distinguish image startup from setpgid/setsid-only publication
  bool setsid_spawn;     // child requested POSIX_SPAWN_SETSID handshake
  bool auto_collect;              // adopted orphan or abandoned spawn, never a guest wait target
  bool readers_stopped;          // local kevent users can no longer read shared watches
  bool defer_release;            // teardown began before host death was confirmed
  bool exit_ready;               // on_exit can hand off to a surviving process
  bool exit_reported;             // on_exit ran; host death is confirmed separately by the parent
  int32_t killed_by;              // who sent the SIGKILL ending it: a guest pid, kKilledByJetsam, 0 none
  int32_t pid;
  int32_t ppid;
  int parent_slot;  // verify ppid under the process lock in case the slot was reused
  std::atomic<uint32_t> child_events;  // only this parent's observer and waiters
  int32_t pgid;
  int32_t sid;
  int32_t host_pid;
  int32_t host_pgid;
  int32_t task;
  int32_t status;
  int32_t suspend_count;          // > 0: held before entering guest code
  std::atomic<uint32_t> suspend_seq;
  TaskHold hold;                  // pid_suspend: its guest threads stand still (signals.h)
  int64_t held_since_ns;          // steady_clock ns when hold.held became 1 (0 if not held)
  std::atomic<uint32_t> setsid_state;  // 0: pending, 1: done, 2: failed/exited
  int32_t setsid_err;                  // Darwin errno when setsid_state == 2
  std::atomic<uint32_t> spawn_state;  // 0: loading, 1: dyld published, 2: failed/exited
  int32_t spawn_err;                  // Darwin errno when spawn_state == 2
  bool spawn_pending;                 // parent exclusively owns slot/reap until spawn setup commits
  uint32_t execs;                 // EVFILT_PROC: images entered (NOTE_EXEC)
  uint32_t forks;                 // children created (NOTE_FORK)
  char path[path::kMax];
  ExecImage image;                // the file the executable was mapped from (see proc.h)
  char comm[17];                  // the executable's name (p_comm, MAXCOMLEN), from its full path
  uint32_t argc;                  // the arguments of its exec, as KERN_PROCARGS2 gives them: argc,
  uint16_t args_len;              // and the first arguments, each NUL-ended, as many whole ones as
  char args[1024];                // fit (argc counts those kept)
  Cred cred;                      // inherited by spawned children
  uint32_t persona;               // kNoPersona, or the persona it was spawned into (inherited)
  int32_t asid;                   // audit session id (default 100000, inherited)
  bool task_gone;                 // its task (port space) has been destroyed
  bool sandboxed;                 // a sandbox profile was applied to it (inherited); see set_sandboxed
  bool sandbox_bypass;            // running executable has container-bypass entitlement (set at exec)
  bool tweak_injected;            // managed opt-in injector applied by ikernel
  uint8_t tweak_daemon;           // 1 + its entry in Table::tweak_daemons, where it was applied as to a
                                  // daemon a tweak names (by the name it was started under)
  uint32_t child_exited;          // nonzero when a child exited (for lock-free SIGCHLD autoreap)
  bool sigchld_posted;            // SIGCHLD for this child has been posted (once per child)
  uint32_t sig_posted[32];        // EVFILT_SIGNAL: signals posted to it, by number
  bool sig_watched;               // it has an EVFILT_SIGNAL watch (posts then wake it)
  bool killed;                    // sent SIGKILL: its parent's observer looks for it soon
  // Its process watcher (kevent's proc_main) sleeps on this word unless it is pid 1: bumped
  // and futex-woken only by the events it follows (see Wakes).
  std::atomic<uint32_t> wake_seq;
  // The slots of the processes with an EVFILT_PROC knote on this one (watch_proc), woken on
  // its exec, fork and exit. A bit may outlive its knote or its process (until the slot is
  // taken again, reset_watch_slot): that costs a spurious wakeup, never a lost one.
  uint64_t watchers[kMaxProcs / 64];
  shm::Lock container_lock;       // per-Proc process-shared lock guarding container[]
  char container[512];            // sandbox data container path, if containerized
  std::atomic<bool> has_container;
  bool container_from_env;        // only guessed from HOME at spawn: no container is expected
  char pending_container[512];    // issued to this pid, not inherited on fork or spawn
  char cwd[512];                  // process-wide virtual guest working directory (inherited)
  uint64_t coalition_id[2];       // resource (0) and jetsam (1) coalition ids (inherited)
  uint64_t start_abstime;         // mach_absolute_time when this process started
  int32_t task_role;              // task_role_t, TASK_UNSPECIFIED (0) until set
  DirtyState dirty;               // whether it is at work, as it says itself (jetsam spares it)
  MemoryStatus memstat;           // jetsam priority, assertions, managed flag, relaunch behavior
  TaskSuppressionPolicy task_suppression;  // TASK_SUPPRESSION_POLICY (macOS)
  uint64_t tcp_rx_bytes, tcp_tx_bytes, tcp_rx_packets, tcp_tx_packets;
  uint64_t udp_rx_bytes, udp_tx_bytes, udp_rx_packets, udp_tx_packets;
  struct rusage children_ru;      // RUSAGE_CHILDREN: the guest children its wait4 collected (kept
                                  // across exec, as XNU's p_cru; a new process starts with none)
};

constexpr int kMaxTweakDaemons = 64;
// A daemon that crashed this often with tweaks starts without them until the next boot.
constexpr uint32_t kTweakDaemonCrashes = 3;
constexpr int kStrays = 16;

struct Helper {
  Helper* next;
  int owner_slot;
  int32_t owner;
  pid_t host;
};

struct Table {
  Helper* helpers;
  bool subreaper;
  ExitWatch* watches;
  shm::Lock cleanup_lock;
  Transfers transfers;
  shm::Lock lock;
  // Bumped and futex-woken on every process event (exec, fork, exit, a watched signal, a
  // freed stray record): pid 1's process watcher sleeps on it, and claim_reservation_or_exit.
  std::atomic<uint32_t> events;
  void* slots[8];                // shared kernel objects other modules keep (by name below)
  int32_t next_pid;
  std::atomic<MemoryPressure> pressure;  // shared percentage and sample validity
  std::atomic<int64_t> panel_hidden_since_ns;  // steady_clock ns when last panel client disconnected (0 if visible)
  std::atomic<bool> panel_hidden;              // shared cancel flag for shell resume-warm threads
  std::atomic<uint32_t> panel_resume_gen;      // bumped and futex-woken on qualifying panel resume
  std::atomic<pid_t> panel_resume_skip_pid;    // host PID already warming locally (avoid double warm)
  std::atomic<uint32_t> sb_tweak_crashes;  // consecutive startup crashes of tweak-injected SpringBoard
  std::atomic<int64_t> sb_last_exec_ns;    // steady_clock ns of last SpringBoard exec
  bool sb_culprit_exact;                   // true if sb_culprit came directly from a crash backtrace
  char sb_culprit[256];                    // culprit tweak .dylib name(s) recorded before safe mode
  // The daemons tweaks ask to be loaded into (load_tweak_daemons), each with the times it
  // crashed with them in this boot.
  uint32_t tweak_daemon_count;
  struct TweakDaemon {
    char name[48];  // the executable's name, as a tweak's filter gives it
    std::atomic<uint32_t> crashes;
  } tweak_daemons[kMaxTweakDaemons];
  Proc procs[kMaxProcs];  // a slot stays taken until the process is reaped
  // Host children of pid 1 with no slot: real children whose reservation pid 1 retired
  // after their parent died before publishing them. pid 1 collects each by exact pid and
  // frees the record only once collected.
  int32_t strays[kStrays];
};

static_assert(std::atomic<MemoryPressure>::is_always_lock_free);
static_assert(sizeof(std::atomic<MemoryPressure>) == sizeof(std::atomic<int32_t>));
static_assert(std::atomic<bool>::is_always_lock_free);
Table* g;
int g_self = 0;  // slot (== task) of this process

Proc& self() { return g->procs[g_self]; }

// Process watcher wakeups. Each process's watcher sleeps on its own word (Proc::wake_seq),
// so an event wakes only the processes it concerns: those with an EVFILT_PROC knote on the
// process it happens to (Proc::watchers) and the process a signal is posted to; never every
// process in the system. Every event also bumps the table's word, which pid 1 sleeps on.
// Collected and bumped under g->lock, after the state change it announces, so the slots
// cannot be taken by another process meanwhile; futex-woken after the lock is released. A
// watcher loads its word before it reads the table under the lock, so it either sees the
// new state or finds its word changed and does not sleep. A slot reused before the wake
// goes out gets a spurious wakeup, which its watcher tolerates.
//
// From the bump to the end of the send, the thread stays counted in this process's exit
// quiescence (shm::QuiesceGuard, as ipc's deferred wakes): otherwise a sibling thread that
// begins this process's exit parks it on its unlock of g->lock, between the two, and a
// watcher already asleep on a bumped word never gets the wake (no other event wakes it).
struct Wakes {
  uint64_t slots[kMaxProcs / 64] = {};
  bool bumped = false;
  std::optional<shm::QuiesceGuard> quiesce;
  void add(const Proc& p) {
    const int s = static_cast<int>(&p - g->procs);
    slots[s / 64] |= 1ull << (s % 64);
  }
  void add_watchers(const Proc& p) {
    for (int i = 0; i < kMaxProcs / 64; ++i) slots[i] |= p.watchers[i];
  }
  // Under g->lock (so entering the guard here never parks).
  void bump() {
    if (!quiesce) quiesce.emplace();
    bumped = true;
    g->events.fetch_add(1);
    for (int i = 0; i < kMaxProcs / 64; ++i)
      for (uint64_t m = slots[i]; m; m &= m - 1)
        g->procs[i * 64 + __builtin_ctzll(m)].wake_seq.fetch_add(1);
  }
  // After releasing g->lock. A sibling's exit may park this thread only once it returns.
  void send() {
    if (!bumped) return;
    shm::futex_wake_all(&g->events);
    for (int i = 0; i < kMaxProcs / 64; ++i)
      for (uint64_t m = slots[i]; m; m &= m - 1)
        shm::futex_wake_all(&g->procs[i * 64 + __builtin_ctzll(m)].wake_seq);
    bumped = false;
    quiesce.reset();
  }
};

// Slot `slot` is taken by a new process (its entry was just cleared, so no one follows it):
// drop what its previous occupant followed, so that one's subscriptions do not wake it.
// Under g->lock.
void reset_watch_slot(int slot) {
  const uint64_t keep = ~(1ull << (slot % 64));
  for (auto& q : g->procs) q.watchers[slot / 64] &= keep;
}

// Where iOS has the apps that are installed, its own and others', each with its extensions.
constexpr char kAppsDir[] = "/var/containers/Bundle/Application/";

// Whether the Sandbox policy lets this process make another one (XNU asks it in fork1(), for
// fork() and for posix_spawn()). The profile of apps does not. They rely on it: many call fork()
// to see whether it fails, and a child that was made all the same cannot use the frameworks of its
// parent and ends on a fault. An app whose signature asks for no sandbox may.
bool may_fork() {
  if (!strstr(self().path, kAppsDir)) return true;
  char value[16];
  return trap::entitlement(self().path, "com.apple.private.security.no-sandbox", value, sizeof value);
}

// This process's host descriptor on its executable (ExecImage::fd), at a high number the
// guest does not use (as fileports keep theirs). A fork's child inherits it with the image.
int g_image_fd = -1;

// Called under the process lock. If the parent is gone, wake the subreaper
// so it can adopt the child even before the next periodic scan.
void wake_parent(const Proc& child) {
  Proc& parent = g->procs[child.parent_slot];
  Proc& owner = parent.used && parent.pid == child.ppid && !parent.exited ? parent : g->procs[0];
  shm::wake_all(&owner.child_events);
}

// Under the process lock, claim the task once. The IPC slot and the process
// table entry have independent lifetimes. Destroy the task after unlocking.
int take_task(Proc& p) {
  if (p.task_gone) return -1;
  p.task_gone = true;
  return p.task;
}

// Leave a durable record until both IPC and watch retirement complete.
// The initial process handles teardown while alive. Standalone programs
// can leave descendants behind when the initial process itself exits.
void retire(Proc& p) {
  p.cleanup_pending = true;
  p.used = false;
}

// Under the process lock. A detached process can drop its task before
// its kevent thread stops. Retain its watches and reserve the slot until
// both teardown and the last local reader have finished, in either order.
void release_slot(Proc& p) {
  if (!p.cleanup_pending || !p.task_gone || p.defer_release) return;
  p.used = false;
  for (auto** link = &g->watches; *link;) {
    ExitWatch* w = *link;
    if (w->owner == p.pid) {
      *link = w->next;
      shm::free(w);
      continue;
    }
    if (w->target == p.pid) w->status = p.status;
    link = &w->next;
  }
  p.cleanup_pending = false;
}

// Shared resources belong to the guest PID, not the reusable host PID
// or task slot. A reaper repeats this cleanup if a process died in it.
void release_process_state(int32_t pid) {
  sysv_sem::release(pid);
  sysv_shm::release(pid);
  iokit::release_process(pid);
}

void finish_cleanup(int slot, int task, int32_t pid) {
  // A reaping parent must see SEM_UNDO even if task destruction is deferred.
  release_process_state(pid);
  if (g_self != 0) {
    int32_t lost_initial = 0;
    Wakes w;  // the initial process's EVFILT_PROC watchers, if this finds it gone
    {
      shm::Hold h(g->lock);
      Proc& initial = g->procs[0];
      if (!initial.exited && self().parent_slot == 0 && ::getppid() != initial.host_pid) {
        initial.exited = true;  // reparented after an unreported host death
        lost_initial = initial.pid;
        w.add_watchers(initial);
        w.bump();
      }
      if (!initial.exited) {
        shm::wake_all(&initial.child_events);
        return;
      }
    }
    if (lost_initial) release_process_state(lost_initial);
    w.send();
  }
  // Serialize the handoff with in-flight cleanup and with other survivors.
  // Never acquire this lock with the process table locked.
  shm::Hold cleanup(g->cleanup_lock);
  {
    shm::Hold h(g->lock);
    const Proc& p = g->procs[slot];
    if (p.pid != pid || (p.task_gone && !p.cleanup_pending)) return;
  }
  ipc::task_destroy(task, pid);
  // Once pid 1 is gone a process comes here that still runs its last steps: it keeps its surfaces.
  if (!g->procs[0].exited) iosurface::process_gone(pid);
  shm::Hold h(g->lock);
  Proc& p = g->procs[slot];
  if (p.pid != pid) return;
  p.task_gone = true;
  release_slot(p);
}

// Release a reservation when fork failed before there was a host child.
void discard_child(int pslot, int slot, int32_t pid) {
  Wakes w;
  {
    shm::Hold h(g->lock);
    Proc& p = g->procs[pslot];
    if (!p.used || p.pid != pid || p.host_pid != 0 || p.task != slot) return;
    p.exited = true;
    retire(p);
    w.add_watchers(p);  // their EVFILT_PROC knotes find it gone
    w.bump();
  }
  finish_cleanup(pslot, slot, pid);
  shm::wake_all(&self().child_events);
  w.send();
}

// A new host child publishes itself in its reserved slot. pid 1 retires a reservation
// whose parent died before publishing a host child; a real child that arrives after that
// must not touch the retired (maybe reused) slot or its destroyed IPC task. Its parent
// died, so the subreaper (pid 1's host process) is now its parent: record the host pid
// for pid 1 to collect by exact pid, then exit.
void claim_reservation_or_exit(int pslot, int32_t pid) {
  const pid_t me = getpid();
  for (;;) {
    const uint32_t seq = g->events.load(std::memory_order_acquire);
    int done = 0;  // 1: recorded; 2: not pid 1's child, nothing here can collect it
    {
      shm::Hold h(g->lock);
      Proc& p = g->procs[pslot];
      if (p.used && p.pid == pid && !p.exited) {
        p.host_pid = me;
        return;
      }
      if (::getppid() != g->procs[0].host_pid) {
        done = 2;
      } else {
        for (int32_t& s : g->strays)
          if (!s) { s = me; done = 1; break; }
      }
    }
    if (done == 1) shm::wake_all(&g->procs[0].child_events);
    if (done) _exit(127);
    // Every record is in use. pid 1 frees one only after collecting that child, then bumps
    // events: wait for it rather than exit unrecorded.
    shm::wait(&g->events, seq, 50LL * 1000 * 1000);
  }
}

// p_comm as XNU sets it at exec: the last component of the full path, before `path` may
// cut it off.
void set_comm(Proc& p, const char* full_path) {
  const char* base = strrchr(full_path, '/');
  snprintf(p.comm, sizeof p.comm, "%s", base ? base + 1 : full_path);
}

Proc* by_pid(int32_t pid) {
  for (auto& p : g->procs)
    if (p.used && p.pid == pid) return &p;
  return nullptr;
}

// Proc::killed_by for a process this kernel's jetsam shed: it says so as it sheds it.
constexpr int32_t kKilledByJetsam = -1;

// Sends SIGKILL to guest `gpid` (host `hpid`) for `sender`, a guest pid (jetsam: shed_picked),
// and records the sender first, so the parent that finds the process dead (poll_children)
// names who ended it instead of an unknown host signal: launchd's proc_terminate and
// RunningBoard's terminate_with_payload end processes this way, as Android's own kills
// (its low memory killer, a vendor's process manager) cannot be told apart from without it.
// A refused kill takes the record back. Returns ::kill's result, errno kept. g->lock not held.
static int sigkill_from(int32_t gpid, pid_t hpid, int32_t sender) {
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(gpid);
    if (p && p->host_pid == hpid && !p->exited) p->killed_by = sender;
  }
  if (::kill(hpid, SIGKILL) == 0) return 0;
  const int err = errno;
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(gpid);
    if (p && p->host_pid == hpid && p->killed_by == sender) p->killed_by = 0;
  }
  errno = err;
  return -1;
}

// posix_spawn's persona attributes (_posix_spawn_persona_info: id, flags, uid, gid): the
// process enters the persona, with the ids the flags name (POSIX_SPAWN_PERSONA_UID/GID).
void adopt_persona(Proc& p, const uint32_t* info) {
  p.persona = info[0];
  if (info[1] & 0x10000) p.cred.ruid = p.cred.euid = p.cred.svuid = info[2];
  if (info[1] & 0x20000) p.cred.rgid = p.cred.egid = p.cred.svgid = info[3];
}

Proc* by_host_pid(int32_t hp) {
  for (auto& p : g->procs)
    if (p.used && p.host_pid == hp) return &p;
  return nullptr;
}

bool program_matches(const char* gpath, const char* names) {
  const char* base = strrchr(gpath, '/');
  base = base ? base + 1 : gpath;
  size_t n = strlen(base);
  for (const char* p = names; *p;) {
    const char* e = strchr(p, ',');
    size_t len = e ? static_cast<size_t>(e - p) : strlen(p);
    if (len == n && strncmp(p, base, n) == 0) return true;
    p += len + (e ? 1 : 0);
  }
  return false;
}

bool only_matches(const char* gpath) {
  return !g_log_only[0] || program_matches(gpath, g_log_only);
}

// Set the exec thread's affinity before any guest threads are created. An
// in-process exec and a fork inherit it, so put the original mask back when
// an unlisted helper (or a command started from Terminal) replaces the image.
void exec_affinity(const char* path) {
  if (!g_p_core_programs && !g_e_core_programs) return;
  static cpu_set_t original;
  static const cpu_set_t* active;
  const auto& topo = cpu_topo::info();
  if (!topo.heterogeneous) return;
  const cpu_set_t* selected = nullptr;
  if (g_p_core_programs && program_matches(path, g_p_core_programs)) selected = &topo.p_mask;
  else if (g_e_core_programs && program_matches(path, g_e_core_programs)) selected = &topo.e_mask;
  if (selected == active) return;
  // Keep the original mask across a switch between clusters, including a child
  // of a selected app that execs a program on the other cluster.
  if (!active && sched_getaffinity(0, sizeof original, &original) != 0) return;
  if (selected) {
    cpu_set_t allowed;
    CPU_AND(&allowed, &original, selected);
    if (CPU_COUNT(&allowed) >= 2 && !CPU_EQUAL(&original, &allowed) &&
        !sched_setaffinity(0, sizeof allowed, &allowed)) {
      active = selected;
      return;
    }
  }
  if (active && !sched_setaffinity(0, sizeof original, &original)) active = nullptr;
}

// The strings added to a program's environment, into `out` (room for 20): the --system-env
// ones, the --guest-env ones unless --only names other programs (some daemons do not survive
// a changed environment), and the panel's, which every program gets. Returns how many.
int guest_env(const char* gpath, const char** out) {
  int n = 0;
  const bool traced = only_matches(gpath);
  for (int i = 0; i < g_nguest_env; ++i) {
    if (!g_guest_env_all[i] && !traced) continue;
    // A later one of the same name that this program gets replaces this one (ikernel.args,
    // which follows the app's options, overrides them): a guest's getenv finds the first.
    const char* eq = strchr(g_guest_env[i], '=');
    size_t len = eq ? static_cast<size_t>(eq - g_guest_env[i]) + 1 : strlen(g_guest_env[i]) + 1;
    bool replaced = false;
    for (int j = i + 1; j < g_nguest_env && !replaced; ++j)
      replaced = (g_guest_env_all[j] || traced) && strncmp(g_guest_env[i], g_guest_env[j], len) == 0;
    if (!replaced) out[n++] = g_guest_env[i];
  }
  if (g_panel_env) out[n++] = g_panel_env;
  if (bluetooth::socket_path && bluetooth::daemon(gpath)) {
    out[n++] = bluetooth::kTransport;
    return n;
  }
  // Keep IDROID_CAMERA_HOLE in SpringBoard's environment so the status bar library sees it.
  if (identity::phone() &&
      !strcmp(gpath, "/System/Library/CoreServices/SpringBoard.app/SpringBoard")) {
    static const char* hole = getenv("IDROID_CAMERA_HOLE");
    static const std::string variable = std::string("IDROID_CAMERA_HOLE=") + (hole ? hole : "");
    if (hole) out[n++] = variable.c_str();
  }
  // Only SpringBoard draws the shared status bar and the Home Screen. The library keeps the
  // stock choice where there is one, and is told where the panel has its camera hole. Respect
  // developer overrides.
  if (identity::phone() &&
      !strcmp(gpath, "/System/Library/CoreServices/SpringBoard.app/SpringBoard")) {
    for (int i = 0; i < n; ++i)
      if (std::string_view(out[i]).starts_with("DYLD_INSERT_LIBRARIES=")) return n;
    char host[path::kMax];
    if (path::resolve("/usr/libexec/idroid-status-bar.dylib", true, host) == 0 && access(host, R_OK) == 0) {
      out[n++] = "DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-status-bar.dylib";
    }
  }
  // Only the system Camera needs CameraUI's dual-wide zoom conversion adjusted.
  if (identity::phone() && std::string_view(gpath).ends_with("/Camera.app/Camera")) {
    for (int i = 0; i < n; ++i)
      if (std::string_view(out[i]).starts_with("DYLD_INSERT_LIBRARIES=")) return n;
    char identifier[64], host[path::kMax];
    if (trap::entitlement(gpath, "application-identifier", identifier, sizeof identifier) &&
        std::string_view(identifier) == "com.apple.camera" &&
        path::resolve("/usr/libexec/idroid-camera-zoom.dylib", true, host) == 0 && access(host, R_OK) == 0)
      out[n++] = "DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-camera-zoom.dylib";
  }
  // The Maps widget can request a snapshot before loading Metal. Load its MapKit
  // adapter at exec, only where installed and without replacing a developer's override.
  if (identity::phone() &&
      std::string_view(gpath).ends_with("/Maps.app/PlugIns/GeneralMapsWidget.appex/GeneralMapsWidget")) {
    for (int i = 0; i < n; ++i)
      if (std::string_view(out[i]).starts_with("DYLD_INSERT_LIBRARIES=")) return n;
    char host[path::kMax];
    if (path::resolve("/usr/libexec/idroid-map-snapshot.dylib", true, host) == 0 && access(host, R_OK) == 0)
      out[n++] = "DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-map-snapshot.dylib";
  }
  // AirDrop's window in the share sheet: its adapter hands what is shared to Android's Quick
  // Share, since there is no AWDL here to find anyone with (guest/airdrop/AirDrop.m).
  if (identity::phone() && std::string_view(gpath).ends_with("/Sharing.framework/PlugIns/AirDrop.appex/AirDrop")) {
    for (int i = 0; i < n; ++i)
      if (std::string_view(out[i]).starts_with("DYLD_INSERT_LIBRARIES=")) return n;
    char host[path::kMax];
    if (path::resolve("/usr/libexec/idroid-airdrop.dylib", true, host) == 0 && access(host, R_OK) == 0)
      out[n++] = "DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-airdrop.dylib";
  }
  // The JDK's ZGC on macOS takes 47-bit addresses as given and puts its heap at 4 TiB and up
  // (from 4 to 8 TiB at the least). Guest addresses end below that (vm::guest_hi; Android's
  // 39-bit hosts have nothing there either), so a JVM asked for ZGC cannot start ("Failed to
  // reserve enough address space for Java heap": Ani). _JAVA_OPTIONS, which the JVM reads
  // after an app's own options, turns ZGC off: the JVM picks G1 instead. A JVM older than
  // ZGC (JDK 8) refuses an option it does not know unless told to ignore those. Appended, so
  // a _JAVA_OPTIONS of the program's own comes first and is the one used.
  if (vm::guest_hi() < (uint64_t{1} << 43))
    out[n++] = "_JAVA_OPTIONS=-XX:+IgnoreUnrecognizedVMOptions -XX:-UseZGC";
  // Leave explicit developer overrides alone, including those used for tracing.
  if (identity::phone() && panel::motion_client(gpath)) {
    for (int i = 0; i < n; ++i)
      if (std::string_view(out[i]).starts_with("DYLD_INSERT_LIBRARIES=")) return n;
    char host[path::kMax];
    if (path::resolve("/usr/libexec/idroid-sensors.dylib", true, host) == 0 && access(host, R_OK) == 0)
      out[n++] = "DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-sensors.dylib";
  }
  return n;
}

void free_strings(char** v) {
  if (!v) return;
  for (char** s = v; *s; ++s) free(*s);
  free(v);
}

struct StringList {
  char** data = nullptr;
  StringList() = default;
  explicit StringList(char** p) : data(p) {}
  ~StringList() { free_strings(data); }
  StringList(const StringList&) = delete;
  StringList& operator=(const StringList&) = delete;
  operator char**() const { return data; }
  explicit operator bool() const { return data != nullptr; }
};

// Copies a NULL-terminated array of NUL-terminated guest strings via trap::copy_in.
// `extra`: strings appended to the copy (--guest-env, for every program's environment).
int copy_in_strings(uint64_t arr, char*** out, const char* const* extra = nullptr, int nextra = 0) {
  constexpr size_t kMaxArgs = 65536;
  constexpr size_t kMaxBytes = 1024 * 1024;  // matches kern.argmax
  std::vector<char*> items;
  auto cleanup = [&] {
    for (char* s : items) free(s);
    items.clear();
  };
  if (arr) {
    size_t total = 0;
    for (size_t n = 0;; ++n) {
      uint64_t ptr = 0;
      if (!trap::copy_in(&ptr, arr + n * 8, 8)) {
        cleanup();
        return d::EFAULT_;
      }
      if (!ptr) break;
      if (n >= kMaxArgs) {
        cleanup();
        return d::E2BIG_;
      }
      std::string s;
      for (;;) {
        const size_t rem = kMaxBytes - total;
        if (rem == 0) {
          cleanup();
          return d::E2BIG_;
        }
        const size_t chunk = std::min<size_t>(rem, 4096 - ((ptr + s.size()) & 4095));
        const size_t old = s.size();
        s.resize(old + chunk);
        if (!trap::copy_in(s.data() + old, ptr + old, chunk)) {
          cleanup();
          return d::EFAULT_;
        }
        if (void* nul = memchr(s.data() + old, 0, chunk)) {
          const size_t piece = static_cast<size_t>(static_cast<const char*>(nul) - (s.data() + old));
          s.resize(old + piece);
          total += piece + 1;
          break;
        }
        total += chunk;
      }
      char* dup = static_cast<char*>(malloc(s.size() + 1));
      if (!dup) {
        cleanup();
        return d::ENOMEM_;
      }
      memcpy(dup, s.c_str(), s.size() + 1);
      items.push_back(dup);
    }
  }
  const size_t n = items.size();
  char** r = static_cast<char**>(calloc(n + static_cast<size_t>(nextra) + 1, sizeof(char*)));
  if (!r) {
    cleanup();
    return d::ENOMEM_;
  }
  for (size_t i = 0; i < n; ++i) r[i] = items[i];
  size_t out_n = n;
  for (int i = 0; i < nextra; ++i) {
    if (strncmp(extra[i], "DYLD_INSERT_LIBRARIES=", 22) == 0) {
      size_t existing = out_n;
      for (size_t j = 0; j < out_n; ++j) {
        if (strncmp(r[j], "DYLD_INSERT_LIBRARIES=", 22) == 0) {
          existing = j;
          break;
        }
      }
      if (existing < out_n) {
        // Merge iDroid helper dylibs onto SystemHook-idroid.dylib; leave explicit overrides alone.
        if (strcmp(r[existing], "DYLD_INSERT_LIBRARIES=/usr/lib/SystemHook-idroid.dylib") == 0) {
          const char* add = extra[i] + 22;
          if (!strstr(r[existing] + 22, add)) {
            size_t need = strlen(r[existing]) + 1 + strlen(add) + 1;
            char* merged = static_cast<char*>(malloc(need));
            if (!merged) {
              free_strings(r);
              return d::ENOMEM_;
            }
            snprintf(merged, need, "%s:%s", r[existing], add);
            free(r[existing]);
            r[existing] = merged;
          }
        }
        continue;
      }
    }
    r[out_n] = strdup(extra[i]);
    if (!r[out_n]) {
      free_strings(r);
      return d::ENOMEM_;
    }
    ++out_n;
  }
  *out = r;
  return 0;
}

const int kSigMap[][2] = {  // Darwin, Linux (those that differ)
    {7, 0} /*SIGEMT*/, {10, SIGBUS}, {12, SIGSYS}, {16, SIGURG}, {17, SIGSTOP}, {18, SIGTSTP},
    {19, SIGCONT}, {20, SIGCHLD}, {23, SIGIO}, {29, 0} /*SIGINFO*/, {30, SIGUSR1}, {31, SIGUSR2},
    {21, SIGTTIN}, {22, SIGTTOU}, {24, SIGXCPU}, {25, SIGXFSZ}, {26, SIGVTALRM}, {27, SIGPROF},
    {28, SIGWINCH}};

int wait_status_to_darwin(int st) {
  if (WIFSIGNALED(st)) return (st & ~0x7f) | (linux_signal_to_darwin(WTERMSIG(st)) & 0x7f);
  if (WIFSTOPPED(st)) return (linux_signal_to_darwin(WSTOPSIG(st)) << 8) | 0x7f;
  return st;
}

}  // namespace

int darwin_signal_to_linux(int sig) {
  for (auto& m : kSigMap)
    if (m[0] == sig) return m[1];
  return sig;
}

int linux_signal_to_darwin(int sig) {
  for (auto& m : kSigMap)
    if (m[1] == sig && m[1]) return m[0];
  return sig;
}

namespace {
const char* const kSlotNames[8] = {"personas", "audit", "loopback", "ptys", "necp-offers", "fsevents"};
}

void* shared_slot(const char* name, size_t size) {
  for (int i = 0; i < 8; ++i)
    if (kSlotNames[i] && strcmp(kSlotNames[i], name) == 0) {
      // Made by the first process (before any fork), so every process has the same pointer.
      if (!g->slots[i]) g->slots[i] = shm::alloc(size);
      return g->slots[i];
    }
  return nullptr;
}

void set_pty_owner(unsigned n, uint32_t uid) {
  auto* owners = static_cast<std::atomic<uint32_t>*>(shared_slot("ptys", sizeof(uint32_t) * kMaxPtys));
  if (owners && n < kMaxPtys) owners[n].store(uid + 1, std::memory_order_relaxed);
}

void forget_pty_owner(unsigned n) {
  auto* owners = static_cast<std::atomic<uint32_t>*>(shared_slot("ptys", sizeof(uint32_t) * kMaxPtys));
  if (owners && n < kMaxPtys) owners[n].store(0, std::memory_order_relaxed);
}

uint32_t pty_owner(unsigned n) {
  auto* owners = static_cast<std::atomic<uint32_t>*>(shared_slot("ptys", sizeof(uint32_t) * kMaxPtys));
  const uint32_t v = owners && n < kMaxPtys ? owners[n].load(std::memory_order_relaxed) : 0;
  return v ? v - 1 : cred().ruid;
}

// The daemons tweaks are loaded into, besides SpringBoard and the apps: those a tweak's
// filter names by executable. fwprep lists them before the boot (tools/fwprep/pkgjobs.go),
// one name a line; a tweak installed later reaches a daemon at the next boot.
void load_tweak_daemons() {
  if (!g || !g_tweaks_enabled) return;
  char hp[path::kMax];
  if (path::resolve("/System/Library/Caches/idroid/tweak-daemons", true, hp) != 0) return;
  int fd = open(hp, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return;
  char buf[kMaxTweakDaemons * 48];
  ssize_t n = read(fd, buf, sizeof buf - 1);
  close(fd);
  if (n <= 0) return;
  buf[n] = 0;
  for (char* line = buf; line && *line && g->tweak_daemon_count < kMaxTweakDaemons;) {
    char* nl = strchr(line, '\n');
    if (nl) *nl = 0;
    // Never launchd, which every process hangs on, nor iDroid's own daemons.
    if (*line && !strchr(line, '/') && strlen(line) < sizeof g->tweak_daemons[0].name &&
        strcmp(line, "launchd") != 0 && strncmp(line, "idroid-", 7) != 0) {
      snprintf(g->tweak_daemons[g->tweak_daemon_count++].name, sizeof g->tweak_daemons[0].name, "%s", line);
      logf("ikernel: tweaks may be loaded into %s", line);
    }
    line = nl ? nl + 1 : nullptr;
  }
}

// The entry, counted from 1, of the daemon a program is started as, if tweaks ask for it
// (0: they do not).
uint8_t tweak_daemon(const char* gpath) {
  if (!g || !g->tweak_daemon_count) return 0;
  const char* base = strrchr(gpath, '/');
  base = base ? base + 1 : gpath;
  for (uint32_t i = 0; i < g->tweak_daemon_count; ++i)
    if (strcmp(g->tweak_daemons[i].name, base) == 0) return static_cast<uint8_t>(i + 1);
  return 0;
}

void init_first(int32_t pid) {
  // Keep orphaned host children in this guest system, so its first process can reap
  // them and release their tasks even when their original parent has already exited.
  g = shm::make<Table>();
  g->subreaper = prctl(PR_SET_CHILD_SUBREAPER, 1) == 0;
  if (!g->subreaper)
    logf("ikernel: child subreaper unavailable: %s", strerror(errno));
  g->next_pid = pid + 1;
  g->pressure.store({80, false});  // until the first pressure sample
  shared_slot("personas", 32 * 1024);
  shared_slot("audit", 16 * 1024);
  shared_slot("loopback", sizeof(shm::Lock));
  shared_slot("ptys", sizeof(uint32_t) * kMaxPtys);
  shared_slot("necp-offers", 72 * 1024);
  Proc& p = g->procs[0];
  p.used = true;
  p.pid = pid;
  p.ppid = 0;
  p.pgid = pid;
  p.sid = pid;
  p.host_pid = getpid();
  p.host_pgid = static_cast<int32_t>(getpgrp());
  p.task = 0;
  p.persona = kNoPersona;
  p.asid = 100000;
  snprintf(p.cwd, sizeof p.cwd, "/");
  p.coalition_id[0] = 1;
  p.coalition_id[1] = 2;
  p.start_abstime = commpage::absolute_time();
  g_self = 0;
  g_task_hold = &self().hold;
}

int32_t self_pid() { return self().pid; }

void post_signal(int32_t pid, int dsig) {
  if (!g || dsig < 1 || dsig >= 32) return;
  Wakes w;
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(pid);
    if (p && p->sig_watched) {
      p->sig_posted[dsig]++;
      w.add(*p);  // its own watcher only: EVFILT_SIGNAL watches the process itself
      w.bump();
    }
  }
  w.send();  // its watcher consumes the count under the kevent lock
}

uint32_t signal_posts(int32_t pid, int dsig) {
  if (!g || dsig < 1 || dsig >= 32) return 0;
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p ? p->sig_posted[dsig] : 0;
}

void set_signal_watched(bool on) {
  if (!g) return;
  shm::Hold h(g->lock);
  self().sig_watched = on;
}

// Sets this process's signal watch and returns its count of `dsig` posts so far, under one
// lock: reading the count and setting the watch apart would drop a post that lands between
// them, before the watch exists.
uint32_t watch_signal(int32_t dsig) {
  if (!g || dsig < 1 || dsig >= 32) return 0;
  shm::Hold h(g->lock);
  self().sig_watched = true;
  return self().sig_posted[dsig];
}

Transfers& transfers() { return g->transfers; }

std::atomic<uint32_t>* events_word() {
  if (!g) return nullptr;
  return self().pid == 1 ? &g->events : &self().wake_seq;
}

void signal_posts_all(int32_t pid, uint32_t (&out)[32]) {
  for (auto& n : out) n = 0;
  if (!g) return;
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return;
  for (int s = 1; s < 32; ++s) out[s] = p->sig_posted[s];
}

// Called with the process lock held.
static void remove_helper(Helper** link) {
  Helper* h = *link;
  *link = h->next;
  shm::free(h);
}

int clone_helper(int (*fn)(void*), void* stack, int flags, void* arg) {
  if (!g || !g->subreaper || g_self == 0) return clone(fn, stack, flags, arg);
  Helper* h = shm::make<Helper>();
  {
    shm::Hold lock(g->lock);
    *h = {g->helpers, g_self, self().pid, 0};
    g->helpers = h;
  }
  // Publish before either side returns from clone. Never hold the process
  // lock across CLONE_VFORK or the operation the helper performs.
  int pid = clone(fn, stack, flags | CLONE_PARENT_SETTID, arg, &h->host);
  if (pid < 0) {
    int error = errno;
    {
      shm::Hold lock(g->lock);
      for (auto** link = &g->helpers; *link; link = &(*link)->next)
        if (*link == h) { remove_helper(link); break; }
    }
    errno = error;
  }
  return pid;
}

int wait_helper(int pid, int* status, bool nohang) {
  if (!g || !g->subreaper || g_self == 0)
    return waitpid(pid, status, __WCLONE | (nohang ? WNOHANG : 0));
  if (!nohang) {
    siginfo_t info{};
    if (waitid(P_PID, pid, &info, __WCLONE | WEXITED | WNOWAIT)) return -1;
  }
  // Consume and unlink together so an adopted helper cannot be mistaken
  // for an unrelated guest that later reuses its host PID.
  shm::Hold lock(g->lock);
  int result = waitpid(pid, status, __WCLONE | WNOHANG);
  if (result == pid || (result < 0 && errno == ECHILD)) {
    for (auto** link = &g->helpers; *link; link = &(*link)->next)
      if ((*link)->owner == self().pid && (*link)->host == pid) { remove_helper(link); break; }
  }
  return result;
}

void unwatch_exit(ExitWatch* watch) {
  shm::Hold h(g->lock);
  for (auto** link = &g->watches; *link; link = &(*link)->next) {
    if (*link != watch || (*link)->owner != self().pid) continue;
    *link = watch->next;
    shm::free(watch);
    return;
  }
}

// event_state's lookup, under g->lock. Returns the process, if there is one.
Proc* event_state_locked(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status,
                         ExitWatch** watch) {
  Proc* p = by_pid(pid);
  if (!p) {
    if (watch && *watch) {
      *status = (*watch)->status;
      // The watch snapshot and the slot are handed over under this lock.
      for (const auto& retired : g->procs)
        if (retired.cleanup_pending && retired.pid == pid) { *status = retired.status; break; }
    }
    return nullptr;
  }
  if (watch && !*watch) {
    *watch = shm::make<ExitWatch>();
    **watch = {g->watches, self().pid, pid, p->status};
    g->watches = *watch;
  }
  *execs = p->execs;
  *forks = p->forks;
  *exited = p->exited;
  *status = p->status;
  return p;
}

bool event_state(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status,
                 ExitWatch** watch) {
  shm::Hold h(g->lock);
  return event_state_locked(pid, execs, forks, exited, status, watch) != nullptr;
}

bool watch_proc(int32_t pid, uint32_t* execs, uint32_t* forks, bool* exited, int32_t* status,
                ExitWatch** watch) {
  if (!g) return false;
  shm::Hold h(g->lock);
  Proc* p = event_state_locked(pid, execs, forks, exited, status, watch);
  if (!p) return false;
  p->watchers[g_self / 64] |= 1ull << (g_self % 64);
  return true;
}

void unwatch_proc(int32_t pid) {
  if (!g) return;
  shm::Hold h(g->lock);
  if (Proc* p = by_pid(pid)) p->watchers[g_self / 64] &= ~(1ull << (g_self % 64));
}

void event_states(EventState* st, int n) {
  if (n <= 0) return;
  shm::Hold h(g->lock);
  for (int i = 0; i < n; ++i) {
    EventState& e = st[i];
    e.found = event_state_locked(e.pid, &e.execs, &e.forks, &e.exited, &e.status, &e.watch) != nullptr;
  }
}

int task_of_pid(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p && !p->exited ? p->task : -1;
}

void record_exec_image(const char* gpath, char* canonical_out, size_t canonical_cap, int argc,
                       const char* const* argv) {
  ExecImage img = {};
  img.host_pid = getpid();
  img.fd = -1;
  char hp[path::kMax], canonical[path::kMax];
  const bool resolved = path::resolve(gpath, true, hp, canonical) == 0;
  // Match XNU's vn_getpath(p_textvp) so PROC_PIDPATHINFO and dyld executable_path agree
  // (e.g. both report /private/var/... instead of /var/...).
  const char* stored = resolved ? canonical : gpath;
  int fd = resolved ? open(hp, O_RDONLY | O_CLOEXEC) : -1;
  struct stat st;
  if (fd >= 0 && fstat(fd, &st) == 0) {
    img.dev = st.st_dev;
    img.ino = st.st_ino;
    img.size = static_cast<uint64_t>(st.st_size);
    img.mtime_ns = static_cast<int64_t>(st.st_mtim.tv_sec) * 1000000000 + st.st_mtim.tv_nsec;
    img.fd = fcntl(fd, F_DUPFD_CLOEXEC, fileport::kPrivate);
  }
  if (fd >= 0) close(fd);
  if (g_image_fd >= 0) close(g_image_fd);
  g_image_fd = img.fd;
  {
    shm::Hold h(g->lock);
    Proc& me = self();
    snprintf(me.path, sizeof me.path, "%s", stored);
    set_comm(me, stored);
    me.image = img;
    // What KERN_PROCARGS2 answers others with (ps, pkill -f): the arguments that fit. With the
    // path, under the one hold, so that no one reads the new path with the old arguments.
    me.argc = 0;
    me.args_len = 0;
    for (int i = 0; i < argc; ++i) {
      const size_t n = strlen(argv[i]) + 1;
      if (me.args_len + n > sizeof me.args) break;
      memcpy(me.args + me.args_len, argv[i], n);
      me.args_len = static_cast<uint16_t>(me.args_len + n);
      ++me.argc;
    }
  }
  if (canonical_out && canonical_cap) snprintf(canonical_out, canonical_cap, "%s", stored);
}

namespace {
constexpr size_t kShebangRead = 512;

// Parses the first line of a script, split on spaces and tabs. A '#' or newline ends
// the line; without either within the bounded read it is not a shell image.
bool parse_shebang(const char* buf, ssize_t n, std::vector<std::string>* words) {
  if (n < 3 || buf[0] != '#' || buf[1] != '!') return false;

  ssize_t line_end = 2;
  while (line_end < n && buf[line_end] != '\n' && buf[line_end] != '#') ++line_end;
  if (line_end == n) return false;
  ssize_t p = 2;
  while (p < line_end) {
    while (p < line_end && (buf[p] == ' ' || buf[p] == '\t')) ++p;
    if (p >= line_end) break;
    ssize_t q = p;
    while (q < line_end && buf[q] != ' ' && buf[q] != '\t') ++q;
    words->emplace_back(buf + p, q - p);
    p = q;
  }
  return !words->empty();
}

// XNU shell image activation: read the first line of the script at guest_path
// and split it on spaces and tabs. The first word is the interpreter and the rest
// are its arguments. XNU permits one such interpreter activation, not recursive ones.
bool read_shebang(const char* guest_path, std::vector<std::string>* words,
                  const char* base = nullptr) {
  char host[path::kMax];
  if (path::resolve(guest_path, true, host, nullptr, base)) return false;
  int fd = open(host, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  char buf[kShebangRead];
  ssize_t n = pread(fd, buf, sizeof buf, 0);
  close(fd);
  return parse_shebang(buf, n, words);
}
}  // namespace

// Checks an exec target and the one #! interpreter it may name can be executed, before
// the old image is replaced. Returns 0 or the errno execve would fail with. XNU allows a
// single shebang layer: an interpreter that is itself a script fails with ENOEXEC. Runs in
// a private file table so closing the inspected files cannot release the caller's record
// locks; non-blocking open plus fstat refuse FIFOs before reading them.
static int validate_exec_image_impl(const char* path_in, const char* base) {
  char path_buf[path::kMax];
  snprintf(path_buf, sizeof path_buf, "%s", path_in);
  for (int depth = 0; depth < 2; ++depth) {
    char host_path[path::kMax];
    int e = path::resolve(path_buf, true, host_path, nullptr, base);
    if (e) return e;
    if (access(host_path, X_OK) != 0) return d::err(errno);
    int sfd = open(host_path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (sfd < 0) {
      if (errno == EMFILE || errno == ENFILE) return 0;
      return d::err(errno);
    }
    struct stat st;
    if (fstat(sfd, &st) != 0) {
      int error = d::err(errno);
      close(sfd);
      return error;
    }
    if (!S_ISREG(st.st_mode)) {
      close(sfd);
      return d::EACCES_;
    }
    char hdr[kShebangRead];
    ssize_t n = pread(sfd, hdr, sizeof hdr, 0);
    int read_error = n < 0 ? d::err(errno) : 0;
    close(sfd);
    if (n < 0) return read_error;
    std::vector<std::string> words;
    if (!parse_shebang(hdr, n, &words)) return 0;
    if (depth == 1) return d::err(ENOEXEC);
    std::string interpreter = words[0];
    char resolved_host[path::kMax];
    int resolve_error = path::resolve(interpreter.c_str(), true, resolved_host, nullptr, base);
    int exec_error = resolve_error == 0 && access(resolved_host, X_OK) != 0 ? errno : 0;
    if ((resolve_error != 0 || exec_error != 0) && g_packages_enabled) {
      static constexpr const char* kRhRoot = "/private/var/containers/Bundle/Application/.jbroot-000114514191980C";
      const char* rel = nullptr;
      if (interpreter == "/bin/sh") rel = "/bin/sh";
      else if (interpreter == "/bin/bash") rel = "/bin/bash";
      else if (interpreter == "/usr/bin/env") rel = "/usr/bin/env";
      if (rel) {
        const std::string candidates[2] = {std::string(kRhRoot) + rel, std::string("/var/jb") + rel};
        for (const std::string& cand : candidates) {
          char fallback_host[path::kMax];
          if (path::resolve(cand.c_str(), true, fallback_host, nullptr, base) == 0 &&
              access(fallback_host, X_OK) == 0) {
            interpreter = cand;
            resolve_error = 0;
            exec_error = 0;
            break;
          }
        }
      }
    }
    if (resolve_error != 0) return resolve_error;
    if (exec_error != 0) return d::err(exec_error);
    snprintf(path_buf, sizeof path_buf, "%s", interpreter.c_str());
  }
  return 0;
}

static int validate_exec_image(const char* path_in, const char* base = nullptr) {
  struct Request {
    const char* path;
    const char* base;
    int error;
  } request{path_in, base, 0};
  auto run = [](void* arg) -> int {
    auto& r = *static_cast<Request*>(arg);
    close(0);  // private table: free one slot without touching the caller's stdin
    r.error = validate_exec_image_impl(r.path, r.base);
    return 0;
  };
  constexpr size_t kStack = 128 * 1024;
  void* stack = mmap(nullptr, kStack, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (stack == MAP_FAILED) return d::err(errno);
  int pid = clone(run, static_cast<char*>(stack) + kStack, CLONE_VM | CLONE_VFORK, &request);
  int error = errno;
  if (pid < 0) {
    munmap(stack, kStack);
    return d::err(error);
  }
  int status = 0, result;
  do result = waitpid(pid, &status, __WCLONE); while (result < 0 && errno == EINTR);
  int wait_error = result < 0 ? errno : 0;
  munmap(stack, kStack);
  shm::clear_tid_cache();
  if (result < 0) return d::err(wait_error);
  return request.error;
}

static void* resume_warm_main(void*) {
  pthread_setname_np(pthread_self(), "resume-warm");
  (void)setpriority(PRIO_PROCESS, 0, 2);
  if (!g) return nullptr;
  const pid_t self_pid = getpid();
  uint32_t seen = g->panel_resume_gen.load(std::memory_order_acquire);
  for (;;) {
    shm::wait_raw(&g->panel_resume_gen, seen, -1);
    const uint32_t cur = g->panel_resume_gen.load(std::memory_order_acquire);
    const bool hidden = g->panel_hidden.load(std::memory_order_acquire);
    const pid_t skip = g->panel_resume_skip_pid.load(std::memory_order_acquire);
    const uint32_t prev = seen;
    seen = cur;
    if (!should_run_shell_resume_warm(prev, cur, hidden, skip, self_pid)) continue;
    const auto t0 = std::chrono::steady_clock::now();
    idroid::swap_warm::Config cfg;
    cfg.max_warm_bytes = 128ULL << 20;
    const auto st = idroid::swap_warm::warm_swapped_pages(cfg, &g->panel_hidden);
    const bool cancelled = st.cancelled || g->panel_hidden.load(std::memory_order_acquire);
    if (st.bytes_advised > 0) {
      const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                          std::chrono::steady_clock::now() - t0)
                          .count();
      logf("ikernel: shell resume warm%s: %.1f MiB swap populated in %lld ms",
           cancelled ? " (cancelled)" : "",
           static_cast<double>(st.bytes_advised) / (1024.0 * 1024.0),
           static_cast<long long>(ms));
    }
  }
  return nullptr;
}

static void publish_dyld(const loader::Image& dyld, bool notify_exec) {
  // Single publication point: make standalone dyld's __all_image_info (and NOTE_EXEC for
  // execve/SETEXEC) visible before waking a START_SUSPENDED parent or entering guest code.
  Wakes w;
  {
    shm::Hold h(g->lock);
    self().dyld = {dyld.all_image_info_addr, dyld.all_image_info_size, false};
    if (notify_exec) {
      // XNU resets requested suppression policy on exec while keeping task_role inherited
      // (osfmk/kern/task.c, osfmk/kern/task_policy.c).
      self().task_suppression = {};
      self().dirty = {};
      self().execs++;
      w.add_watchers(self());
      w.bump();
    }
    self().spawn_state.store(1, std::memory_order_release);
  }
  w.send();
  shm::futex_wake_all(&self().spawn_state);
}

static void set_assumed_identity(const Cred& cr);
static void clear_assumed_identity();

// Replaces this process's guest image with `path_in` and enters dyld. When `notify_exec` is
// true (execve / POSIX_SPAWN_SETEXEC), NOTE_EXEC is published atomically with the new dyld
// info so observers never see stale pre-exec or cleared state.
[[noreturn]] void exec_image_impl(const char* path_in, const char* invoked_path, const char* const* argv_in,
                                  const char* const* envp_in, bool notify_exec) {
  // Copy everything that may live in the old image first.
  char path_buf[path::kMax];
  snprintf(path_buf, sizeof path_buf, "%s", path_in);
  char invoked_buf[path::kMax];
  snprintf(invoked_buf, sizeof invoked_buf, "%s", invoked_path);
  int argc = 0, nenv = 0;
  while (argv_in && argv_in[argc]) ++argc;
  while (envp_in && envp_in[nenv]) ++nenv;
  char** argv = static_cast<char**>(calloc(argc + 1, sizeof(char*)));
  char** envp = static_cast<char**>(calloc(nenv + 1, sizeof(char*)));
  for (int i = 0; i < argc; ++i) argv[i] = strdup(argv_in[i]);
  for (int i = 0; i < nenv; ++i) envp[i] = strdup(envp_in[i]);
  diskimage::ExecRequest request;
  const bool hdiutil = diskimage::plan_exec(path_buf, argv, request);
  if (hdiutil) snprintf(path_buf, sizeof path_buf, "/bin/sh");

  // XNU shell image activation: replace a script with its interpreter, passing
  // all interpreter arguments, the script path, then the original arguments.
  // XNU allows one activation; the interpreter itself must be a Mach-O image.
  // An opt-in tweak injection may resolve a missing rootless interpreter under
  // /var/jb for package maintainer and CLI scripts written against /bin/sh,
  // /bin/bash and /usr/bin/env.
  std::vector<std::string> shebang;
  if (read_shebang(path_buf, &shebang)) {
    std::string interpreter = shebang[0];
    char host[path::kMax];
    int resolve_error = path::resolve(interpreter.c_str(), true, host);
    int exec_error = resolve_error == 0 && access(host, X_OK) != 0 ? errno : 0;
    if ((resolve_error != 0 || exec_error != 0) && g_packages_enabled) {
      static constexpr const char* kRhRoot = "/private/var/containers/Bundle/Application/.jbroot-000114514191980C";
      const char* rel = nullptr;
      if (interpreter == "/bin/sh") rel = "/bin/sh";
      else if (interpreter == "/bin/bash") rel = "/bin/bash";
      else if (interpreter == "/usr/bin/env") rel = "/usr/bin/env";
      if (rel) {
        const std::string candidates[2] = {std::string(kRhRoot) + rel, std::string("/var/jb") + rel};
        for (const std::string& cand : candidates) {
          char fallback_host[path::kMax];
          if (path::resolve(cand.c_str(), true, fallback_host) == 0 &&
              access(fallback_host, X_OK) == 0) {
            interpreter = cand;
            shebang[0] = cand;
            resolve_error = 0;
            exec_error = 0;
            break;
          }
        }
      }
    }
    if (resolve_error != 0 || exec_error != 0) {
      logf("ikernel: cannot execute script interpreter %s: %s\n", interpreter.c_str(),
           resolve_error ? "cannot resolve" : strerror(exec_error));
      on_exit(127 << 8);
      _exit(127);
    }
    ILOG(kLoad, "shebang %s -> %s", path_buf, interpreter.c_str());
    const int new_argc = static_cast<int>(shebang.size()) + 1 + (argc > 1 ? argc - 1 : 0);
    char** next = static_cast<char**>(calloc(new_argc + 1, sizeof(char*)));
    int n = 0;
    for (const std::string& word : shebang) next[n++] = strdup(word.c_str());
    next[n++] = strdup(invoked_buf);
    for (int i = 1; i < argc; ++i) next[n++] = argv[i];
    if (argc > 0) free(argv[0]);
    free(argv);
    argv = next;
    argc = new_argc;
    snprintf(path_buf, sizeof path_buf, "%s", interpreter.c_str());
  }

  ipc::set_reclaim_buffer(0, 0);
  char resolved[path::kMax];
  record_exec_image(path_buf, resolved, sizeof resolved, argc, argv);
  launch_boost::end();
  g_frame_thread_sent = false;
  exec_affinity(resolved);
  snprintf(g_exe_path, 1024, "%s", resolved);
  // Opt-in rootless ElleKit / TweakInject injection into SpringBoard, UIKit apps and the
  // daemons tweaks name (load_tweak_daemons). Disabled by default. Both --packages and --tweaks must be enabled; a guest process
  // setting DYLD_INSERT_LIBRARIES itself does not activate managed injection.
  {
    self().tweak_injected = false;
    self().tweak_daemon = 0;
    bool safe_mode_env = false;
    int insert_idx = -1;
    for (int i = 0; i < nenv; ++i) {
      if (strncmp(envp[i], "DYLD_INSERT_LIBRARIES=", 22) == 0) {
        insert_idx = i;
      } else if (strcmp(envp[i], "DISABLE_TWEAKS=1") == 0 ||
                 strcmp(envp[i], "_SafeMode=1") == 0 ||
                 strcmp(envp[i], "_MSSafeMode=1") == 0) {
        safe_mode_env = true;
      }
    }

    auto is_tweak_target = [](const char* p) -> bool {
      if (strcmp(p, "/System/Library/CoreServices/SpringBoard.app/SpringBoard") == 0) return true;
      if (!strstr(p, ".app/")) return false;
      return strncmp(p, "/Applications/", 14) == 0 ||
             strncmp(p, "/System/Applications/", 21) == 0 ||
             strncmp(p, "/var/containers/Bundle/Application/", 35) == 0 ||
             strncmp(p, "/private/var/containers/Bundle/Application/", 43) == 0 ||
             strncmp(p, "/var/jb/Applications/", 21) == 0 ||
             strncmp(p, "/private/var/jb/Applications/", 29) == 0;
    };
    auto host_exists = [](const char* gpath) -> bool {
      char hp[path::kMax];
      return path::resolve(gpath, true, hp) == 0 && access(hp, R_OK) == 0;
    };
    auto dir_has_dylib = [](const char* gdir) -> bool {
      char hp[path::kMax];
      if (path::resolve(gdir, true, hp) != 0) return false;
      DIR* dir = opendir(hp);
      if (!dir) return false;
      bool found = false;
      while (dirent* e = readdir(dir)) {
        size_t l = strlen(e->d_name);
        if (l > 6 && strcmp(e->d_name + l - 6, ".dylib") == 0) {
          found = true;
          break;
        }
      }
      closedir(dir);
      return found;
    };

    const bool tweaks_opt_in = g_tweaks_enabled && g_packages_enabled;
    const bool is_springboard =
        strcmp(path_buf, "/System/Library/CoreServices/SpringBoard.app/SpringBoard") == 0;
    const bool safe_mode_active =
        tweaks_opt_in && g && g->sb_tweak_crashes.load(std::memory_order_acquire) >= 2;
    if (tweaks_opt_in && is_springboard && g) {
      const int64_t now_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                 std::chrono::steady_clock::now().time_since_epoch())
                                 .count();
      g->sb_last_exec_ns.store(now_ns, std::memory_order_release);
      uint32_t crashes = g->sb_tweak_crashes.load(std::memory_order_acquire);
      if (crashes >= 2) {
        char culprit[256] = {};
        bool exact = false;
        {
          shm::Hold h(g->lock);
          snprintf(culprit, sizeof culprit, "%s", g->sb_culprit);
          exact = g->sb_culprit_exact;
        }
        logf("ikernel: SpringBoard crashed %u times with tweaks (culprit: %s); booting SpringBoard in safe mode",
             crashes, culprit[0] ? culprit : "unknown");
        char dir_hp[path::kMax], part_hp[path::kMax], final_hp[path::kMax];
        if (path::resolve("/private/var/idroid", true, dir_hp) == 0) mkdir(dir_hp, 0755);
        if (path::resolve("/private/var/idroid/safe-mode.txt.part", false, part_hp) == 0 &&
            path::resolve("/private/var/idroid/safe-mode.txt", false, final_hp) == 0) {
          int sfd = open(part_hp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
          if (sfd >= 0) {
            char msg[384];
            int n = snprintf(msg, sizeof msg, "crashes=%u\nexact=%d\nculprit=%s\n",
                             crashes, exact ? 1 : 0, culprit[0] ? culprit : "unknown");
            bool ok = n > 0;
            size_t total = ok ? std::min<size_t>(static_cast<size_t>(n), sizeof msg - 1) : 0;
            size_t off = 0;
            while (ok && off < total) {
              ssize_t w = write(sfd, msg + off, total - off);
              if (w < 0) {
                if (errno == EINTR) continue;
                ok = false;
                break;
              }
              if (w == 0) {
                ok = false;
                break;
              }
              off += static_cast<size_t>(w);
            }
            if (close(sfd) != 0) ok = false;
            if (ok) rename(part_hp, final_hp);
            else unlink(part_hp);
          }
        }
      }
    }

    // A daemon a tweak's filter names, unless it has kept crashing with tweaks in this boot.
    const uint8_t daemon = tweaks_opt_in && self().pid != 1 ? tweak_daemon(path_buf) : 0;
    const bool daemon_target =
        daemon && g->tweak_daemons[daemon - 1].crashes.load(std::memory_order_acquire) < kTweakDaemonCrashes;
    // When SystemHook-idroid.dylib is installed, LaunchHook + SystemHook own tweak loading;
    // keep the legacy ikernel fallback only when SystemHook is absent, while preserving
    // SpringBoard crash tracking and safe-mode propagation in both modes.
    const bool systemhook_active = host_exists("/usr/lib/SystemHook-idroid.dylib");
    if (systemhook_active && safe_mode_active && is_springboard && !safe_mode_env) {
      char** new_envp = static_cast<char**>(realloc(envp, static_cast<size_t>(nenv + 2) * sizeof(char*)));
      if (new_envp) {
        envp = new_envp;
        if (char* entry = strdup("_SafeMode=1")) {
          envp[nenv++] = entry;
          envp[nenv] = nullptr;
          safe_mode_env = true;
        }
      }
    }
    if (systemhook_active && tweaks_opt_in && !safe_mode_env && !safe_mode_active &&
        is_springboard &&
        !host_exists("/var/mobile/.eksafemode") &&
        !host_exists("/var/jb/var/mobile/.eksafemode") &&
        !host_exists("/var/jb/usr/lib/ellekit/.safemode")) {
      static constexpr const char* kRhRoot =
          "/private/var/containers/Bundle/Application/.jbroot-000114514191980C";
      auto root_has_loader = [&](const char* r) {
        char p[path::kMax];
        static constexpr const char* kLoaders[] = {
            "/usr/lib/TweakLoader.dylib",
            "/usr/lib/TweakInject.dylib",
            "/usr/lib/ellekit/libinjector.dylib",
        };
        for (const char* l : kLoaders) {
          if (snprintf(p, sizeof p, "%s%s", r, l) < static_cast<int>(sizeof p) && host_exists(p))
            return true;
        }
        return false;
      };
      if (root_has_loader(kRhRoot) || root_has_loader("/var/jb")) self().tweak_injected = true;
    }
    if (!systemhook_active && tweaks_opt_in && !safe_mode_env && !safe_mode_active &&
        (is_tweak_target(path_buf) || daemon_target) &&
        !host_exists("/var/mobile/.eksafemode") &&
        !host_exists("/var/jb/var/mobile/.eksafemode") &&
        !host_exists("/var/jb/usr/lib/ellekit/.safemode")) {
      const char* injector = nullptr;
      if (host_exists("/var/jb/usr/lib/TweakInject.dylib"))
        injector = "/var/jb/usr/lib/TweakInject.dylib";
      else if (host_exists("/var/jb/usr/lib/ellekit/libinjector.dylib"))
        injector = "/var/jb/usr/lib/ellekit/libinjector.dylib";
      if (injector && (dir_has_dylib("/var/jb/usr/lib/TweakInject") ||
                       dir_has_dylib("/var/jb/Library/MobileSubstrate/DynamicLibraries"))) {
        bool injected = false;
        if (insert_idx >= 0) {
          if (strstr(envp[insert_idx] + 22, injector) != nullptr) {
            injected = true;
          } else {
            size_t need = strlen(envp[insert_idx]) + 1 + strlen(injector) + 1;
            char* updated = static_cast<char*>(malloc(need));
            if (updated) {
              snprintf(updated, need, "%s:%s", envp[insert_idx], injector);
              free(envp[insert_idx]);
              envp[insert_idx] = updated;
              injected = true;
            }
          }
        } else {
          char** new_envp = static_cast<char**>(realloc(envp, static_cast<size_t>(nenv + 2) * sizeof(char*)));
          if (new_envp) {
            envp = new_envp;
            size_t need = 22 + strlen(injector) + 1;
            char* entry = static_cast<char*>(malloc(need));
            if (entry) {
              snprintf(entry, need, "DYLD_INSERT_LIBRARIES=%s", injector);
              envp[nenv++] = entry;
              envp[nenv] = nullptr;
              injected = true;
            }
          }
        }
        if (injected) {
          self().tweak_injected = true;
          // Its crashes count for the name it was found under, which a link's target does not have.
          if (daemon_target) self().tweak_daemon = daemon;
        }
      }
    }
  }
  {
    // The host thread name shows the guest program in ps/top (15 characters).
    const char* base = strrchr(resolved, '/');
    prctl(PR_SET_NAME, base ? base + 1 : resolved, 0, 0, 0);
    log_program(base ? base + 1 : resolved);
    ipc::set_task_comm(ipc::current_task(), base ? base + 1 : resolved);
  }

  trap::end_open_exec();
  trap::reset_darwin_proc_prio();
  ILOG(kLoad, "exec %s: fd0 %s", resolved, fcntl(0, F_GETFD) >= 0 ? "open" : "closed");
  bsd_aio::reset();
  gpu::reset();
  loader::stop_cache_prefetch();
  readahead::reset_launch_window();
  loader::reset_and_map_shared_cache(loader::shared_cache_dir());
  sysv_shm::release(self_pid());
  iosurface::reset();
  commpage::install();
  loader::Image exe;
  if (int e = loader::map_executable(resolved, &exe)) {
    logf("ikernel: cannot load %s: errno %d", resolved, e);
    {
      shm::Hold h(g->lock);
      self().spawn_err = e;
    }
    self().spawn_state.store(2, std::memory_order_release);
    shm::futex_wake_all(&self().spawn_state);
    on_exit(127 << 8);
    _exit(127);
  }
  {
    // XNU clears per-thread assumed credentials (UT_SETUID / settid) on exec.
    clear_assumed_identity();
    char host_path[path::kMax], canonical_path[path::kMax];
    if (path::resolve(resolved, true, host_path, canonical_path) == 0) {
      struct stat st;
      if (stat(host_path, &st) == 0) {
        idroid::darwin::apply_guest_mode(st, host_path, -1, true, true, true);
        const uint32_t mode = static_cast<uint32_t>(st.st_mode);
        Cred& cr = self().cred;
        cred::Ids uid{cr.ruid, cr.euid, cr.svuid};
        cred::Ids gid{cr.rgid, cr.egid, cr.svgid};
        // The disk images' notifyutil (diskimage.h): as if setuid root.
        const bool root_exec = diskimage::root_exec(resolved, argv);
        const bool setuid_exec = (mode & S_ISUID) != 0 || root_exec;
        const bool setgid_exec = (mode & S_ISGID) != 0;
        const uint32_t file_uid = root_exec ? 0 : st.st_uid;
        // XNU's exec_handle_sugid: every exec clears the taint, and a set-ID image sets it
        // again where it changes the effective id (a process here belongs to no group but
        // its effective one). zsh, exec'd by the setuid login, is not tainted.
        const bool taints = (setuid_exec && cr.euid != file_uid) || (setgid_exec && cr.egid != st.st_gid);
        cred::exec_setid(uid, file_uid, setuid_exec);
        cred::exec_setid(gid, st.st_gid, setgid_exec);
        cr.ruid = uid.real;
        cr.euid = uid.eff;
        cr.svuid = uid.saved;
        cr.rgid = gid.real;
        cr.egid = gid.eff;
        cr.svgid = gid.saved;
        cr.sugid = taints;
      }
    }
  }
  // The Sandbox policy puts a program into a sandbox as it is entered when its signature
  // names a profile, or when it is an app (those run in containers; see may_fork). "temporary-sandbox"
  // is the profile of daemons that have none of their own yet: it restricts nothing, and
  // such a process does not count as sandboxed (LaunchServices lets it map its database).
  static const char* const kProfileKeys[] = {"com.apple.private.sandbox.profile:embedded",
                                             "com.apple.private.sandbox.profile", "seatbelt-profiles"};
  bool profile = strstr(resolved, kAppsDir) != nullptr;
  char value[128];
  for (const char* key : kProfileKeys)
    if (trap::entitlement(resolved, key, value, sizeof value) && strcmp(value, "temporary-sandbox")) profile = true;
  if (trap::entitlement(resolved, "com.apple.private.security.container-required", value, sizeof value)) profile = true;
  if (profile) set_sandboxed();
  sandbox::on_exec(resolved);
  probes_enable(only_matches(resolved));
  ThreadHost* th = current_thread();
  if (!th) th = thread_prepare();
  th->host_tid = static_cast<int32_t>(gettid());
  const uint64_t old_key = __atomic_load_n(&th->thread_port_key, __ATOMIC_ACQUIRE);
  const bool old_name_matches =
      th->thread_port &&
      (old_key ? ipc::kobject_key(th->thread_port, mig::Kobj::kThread) == old_key
               : ipc::kobject_of(th->thread_port) == mig::Kobj::kThread);
  if (old_key) {
    ipc::kobject_destroy_key(old_key);
    if (old_name_matches) ipc::port_deallocate(th->thread_port);
  } else if (old_name_matches) {
    ipc::kobject_destroy(th->thread_port);
    ipc::port_deallocate(th->thread_port);
  }
  th->thread_port = ipc::kobject_port(mig::Kobj::kThread, 0);
  th->reply_port = 0;
  th->tsd = 0;  // Match the new image's initial x18 until dyld sets its thread pointer.
  // An execve's call does not return to the old image: the thread is in no call.
  th->in_call = nullptr;
  th->call_state = 0;
  th->suspend_count = th->suspend_holds = 0;
  th->stopped = 0;
  guest_signals_on_exec(th);
  // Publish the new thread port key after guest_signals_on_exec, which clears the old image's.
  __atomic_store_n(&th->thread_port_key, ipc::kobject_key(th->thread_port, mig::Kobj::kThread),
                   __ATOMIC_RELEASE);
  // libpthread learns this class at bsdthread_register and need never set it again.
  // Initialize it only on exec so a later registration cannot replace an explicit policy.
  threads::qos_nice_reset_self(qos_nice::main_class(spawned_as_app() || is_ui_shell(resolved)));

  uint64_t lo, hi;
  auto stack = [&] { return loader::build_stack(exe, resolved, argc, argv, envp, &lo, &hi, th->thread_port); };
  uint64_t sp = hdiutil ? 0 : stack();
  loader::Image dyld;
  if (int e = loader::map_dylinker("/usr/lib/dyld", &dyld)) {
    {
      shm::Hold h(g->lock);
      self().spawn_err = e;
    }
    self().spawn_state.store(2, std::memory_order_release);
    shm::futex_wake_all(&self().spawn_state);
    fatal("cannot load dyld: errno %d", e);
  }
  publish_dyld(dyld, notify_exec);
  if (home_cores::until && home_cores::needs_watcher(
          !strcmp(resolved, "/System/Library/CoreServices/SpringBoard.app/SpringBoard"))) {
    auto* placement = new home_cores::Placement;
    pthread_t thread;
    if (int err = create_host_thread(&thread, nullptr, home_cores::watch, placement)) {
      logf("home-cores: cannot start the watcher (error %d)", err);
      delete placement;
    } else {
      home_cores::owner = placement;
      pthread_detach(thread);
      ILOG(kFrames, "home-cores: watching for the first swap after a touch");
    }
  }
  if (g && is_resume_warm_shell(resolved)) {
    static std::atomic<pid_t> resume_warm_pid{0};
    const pid_t me = getpid();
    if (resume_warm_pid.exchange(me, std::memory_order_acq_rel) != me) {
      pthread_t thread;
      if (create_host_thread(&thread, nullptr, resume_warm_main, nullptr) == 0) {
        pthread_detach(thread);
      } else {
        resume_warm_pid.store(0, std::memory_order_release);
      }
    }
  }

  // posix_spawn with START_SUSPENDED: hold until task_resume/pid_resume.
  while (true) {
    uint32_t seq = self().suspend_seq.load();
    if (__atomic_load_n(&self().suspend_count, __ATOMIC_ACQUIRE) <= 0) break;
    shm::wait(&self().suspend_seq, seq, -1);
  }

  // hdiutil's output supplies the shell arguments. Neither the spawn deadline nor
  // the suspended interval should include extracting or ejecting an image.
  if (hdiutil) {
    char** reply = diskimage::run_exec(request);
    for (int i = 0; i < argc; ++i) free(argv[i]);
    free(argv);
    argv = reply;
    for (argc = 0; argv[argc]; ++argc) {}
    sp = stack();
  }

  ILOG(kLoad, "exec %s: dyld %#llx sp %#llx", resolved, (unsigned long long)dyld.entry,
       (unsigned long long)sp);
  threads::GuestRegs r{};
  r.pc = dyld.entry;
  r.sp = sp;
  wait_task_hold();  // pid_suspend while this process was being made
  if (readahead::should_prefetch_app(resolved, spawned_as_app())) {
    readahead::begin_launch_window();
    loader::start_cache_prefetch();
  }
  if (launch_boost::should_boost(resolved, spawned_as_app())) {
    launch_boost::begin_with(cpu_topo::info());
    if (gpu::frame_thread(false, true)) g_frame_thread_sent = true;
  }
  idroid_enter_guest_regs(&r.x[0]);
}

void exec_image(const char* path_in, const char* invoked_path, const char* const* argv_in, const char* const* envp_in) {
  exec_image_impl(path_in, invoked_path, argv_in, envp_in, false);
}

// The host thread that ends this process, 0 while it lives. What on_exit() takes apart, the other
// threads still use until the host has ended them: a wait of theirs would return that its semaphore
// is gone, and libdispatch ends on a breakpoint of its own then, so that the log showed that crash
// in place of the process's own end, or the parent was told of a signal for an exit. On XNU none
// of them gets back to its program once exit() has begun.
static std::atomic<int> g_ending{0};

// The process type of this process's spawn (psa_apptype & POSIX_SPAWN_PROC_TYPE_MASK, 0x0f00):
// 0x100 an app, 0x200 an app that launched in the background (TAL), 0x300 to 0x700 daemons and
// drivers. A fork's child and a spawn that names none keep it.
static uint32_t g_proc_type = 0;

bool spawned_as_app() { return g_proc_type == 0x100 || g_proc_type == 0x200; }

bool is_ui_shell(const char* path) {
  if (!path || !*path) return false;
  const std::string_view gp(path);
  return gp == "/System/Library/CoreServices/SpringBoard.app/SpringBoard" ||
         gp == "/System/Library/CoreServices/Carousel.app/Carousel" ||
         gp == "/Applications/PineBoard.app/PineBoard";
}

bool interactive_main_thread() { return spawned_as_app() || (g && is_ui_shell(self().path)); }

bool frame_thread_sent() { return g_frame_thread_sent; }

bool ending() { return g_ending.load(std::memory_order_acquire) != 0; }

void stay_if_ending() {
  const int by = g_ending.load(std::memory_order_acquire);
  if (by == 0 || by == gettid()) return;
  while (true) pause();  // (until the host ends the process)
}

void note_tweak_culprit(const char* dylib_name, bool from_backtrace) {
  if (!g || !dylib_name || !dylib_name[0]) return;
  if (!self().tweak_injected ||
      strcmp(self().path, "/System/Library/CoreServices/SpringBoard.app/SpringBoard") != 0)
    return;
  shm::Hold h(g->lock);
  if (g->sb_culprit_exact && !from_backtrace) return;
  snprintf(g->sb_culprit, sizeof g->sb_culprit, "%s", dylib_name);
  g->sb_culprit_exact = from_backtrace;
}

void on_exit(int status) {
  int none = 0;
  if (!g_ending.compare_exchange_strong(none, gettid(), std::memory_order_acq_rel)) stay_if_ending();
  if (g) {
    if (self().pid == 1 || log_on(Log::kLoad))
      logf("ikernel: pid %d (%s) exits, status %#x", self().pid, self().path, status);
    if (Table::TweakDaemon* daemon =
            self().tweak_injected && self().tweak_daemon ? &g->tweak_daemons[self().tweak_daemon - 1] : nullptr) {
      // launchd starts a crashed daemon again; one that crashes with tweaks every time
      // would keep whatever waits for it waiting.
      int sig = status & 0x7f;
      if (sig == 4 || sig == 5 || sig == 6 || sig == 10 || sig == 11) {
        uint32_t n = daemon->crashes.fetch_add(1, std::memory_order_acq_rel) + 1;
        if (n <= kTweakDaemonCrashes)
          logf("ikernel: %s crashed on signal %d with tweaks (%u/%u)%s", daemon->name, sig, n, kTweakDaemonCrashes,
               n == kTweakDaemonCrashes ? "; it starts without them until the next boot" : "");
      }
    }
    if (self().tweak_injected &&
        strcmp(self().path, "/System/Library/CoreServices/SpringBoard.app/SpringBoard") == 0) {
      int sig = status & 0x7f;
      if (sig == 4 || sig == 5 || sig == 6 || sig == 10 || sig == 11) {
        const int64_t now_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                   std::chrono::steady_clock::now().time_since_epoch())
                                   .count();
        const int64_t started = g->sb_last_exec_ns.load(std::memory_order_acquire);
        if (started > 0 && now_ns - started < 60LL * 1000000000LL) {
          uint32_t n = g->sb_tweak_crashes.fetch_add(1, std::memory_order_acq_rel) + 1;
          logf("ikernel: SpringBoard crashed on signal %d with tweaks (%u/2 before safe mode)",
               sig, n);
        } else {
          g->sb_tweak_crashes.store(0, std::memory_order_release);
          shm::Hold h(g->lock);
          g->sb_culprit[0] = 0;
          g->sb_culprit_exact = false;
        }
      } else if (status == 0) {
        g->sb_tweak_crashes.store(0, std::memory_order_release);
        shm::Hold h(g->lock);
        g->sb_culprit[0] = 0;
        g->sb_culprit_exact = false;
      }
    }
    int task = -1;
    {
      shm::Hold h(g->lock);
      Proc& p = self();
      p.status = status;
      p.exit_reported = true;
      if (g_self != 0) wake_parent(p);
    }
    uint32_t expected = 0;
    if (self().spawn_state.compare_exchange_strong(expected, 2, std::memory_order_release))
      shm::futex_wake_all(&self().spawn_state);
    if (self().setsid_spawn && self().setsid_state.load(std::memory_order_relaxed) == 0) {
      uint32_t setsid_expected = 0;
      if (self().setsid_state.compare_exchange_strong(setsid_expected, 2, std::memory_order_release))
        shm::futex_wake_all(&self().setsid_state);
    }
    torch::on_process_exit();

    // Standalone descendants can outlive the initial process. Once it
    // leaves, each exiting parent and child participates in the same
    // handoff. The last of them to publish exit_ready sees both records,
    // regardless of generation or slot order. A live parent still owns
    // its child's wait status.
    struct Pending { int slot, task, pid; };
    static thread_local Pending pending[kMaxProcs];
    int count = 0;
    bool detached;
    int32_t lost_initial = 0;
    Wakes handoff;
    {
      shm::Hold h(g->lock);
      Proc& p = self();
      Proc& initial = g->procs[0];
      p.exit_ready = true;
      if (g_self == 0) {
        initial.exited = true;
        task = take_task(initial);
        for (auto& survivor : g->procs)
          if (survivor.used && !survivor.exited) shm::wake_all(&survivor.child_events);
      } else if (!initial.exited && p.parent_slot == 0 && ::getppid() != initial.host_pid) {
        initial.exited = true;
        lost_initial = initial.pid;
      }
      detached = initial.exited;
      if (detached) {
        // A surviving parent killed by the host never sets exit_ready.
        // Linux has already reparented its descendants by the time they
        // can observe that loss. Never trust an unpublished host PID.
        Proc& recorded = g->procs[p.parent_slot];
        bool reparented = g_self != 0 && recorded.host_pid > 0 &&
                          recorded.pid == p.ppid && ::getppid() != recorded.host_pid;
        if (reparented && p.parent_slot != 0) {
          // Reparenting also proves that the old parent's readers have
          // stopped. A living grandparent still owns the host wait.
          recorded.readers_stopped = true;
          recorded.defer_release = false;
          const Proc& grandparent = g->procs[recorded.parent_slot];
          if (recorded.used && (!grandparent.used || grandparent.pid != recorded.ppid ||
                                grandparent.exited || grandparent.exit_ready)) {
            recorded.exited = true;
            retire(recorded);
          }
        }
        for (int k = 1; k < kMaxProcs; ++k) {
          Proc& child = g->procs[k];
          if (child.used && child.exit_ready) {
            const Proc& parent = g->procs[child.parent_slot];
            if ((k == g_self && reparented) || !parent.used || parent.pid != child.ppid ||
                parent.exited || parent.exit_ready) {
              child.exited = true;
              child.defer_release = !child.readers_stopped;
              retire(child);
            }
          }
          if (child.cleanup_pending || (child.used && child.exited && !child.task_gone)) {
            pending[count++] = {k, child.task, child.pid};
            handoff.add_watchers(child);  // their EVFILT_PROC knotes see it exited or gone
          }
        }
        handoff.add_watchers(initial);
        handoff.bump();
      }
    }
    if (lost_initial) release_process_state(lost_initial);
    for (int k = 0; k < count; ++k)
      finish_cleanup(pending[k].slot, pending[k].task, pending[k].pid);
    if (task >= 0) ipc::task_destroy(task, self().pid);
    handoff.send();
  }
  // Fileport and other teardown callbacks can take process-local locks.
  // Finish them before parking siblings that may still own those locks.
  shm::quiesce_others();
  // A sibling blocked in semop must not consume an adjustment as we exit.
  if (g) release_process_state(self_pid());
  if (g && g_self != 0) {
    Wakes w;
    {
      shm::Hold h(g->lock);
      Proc& p = self();
      p.readers_stopped = true;
      if (p.defer_release) {
        p.defer_release = false;
        release_slot(p);
        w.add_watchers(p);
        w.bump();
      }
    }
    w.send();
  }
}

// Host memory pressure as the guest's memorystatus level (kern.memorystatus_level,
// memorystatus_get_level): XNU exposes available memory as a percentage of total memory
// (0..100, falling as pressure rises; the base answered a constant 80). iOS sheds processes
// itself when memory runs out, lowest priority first; ikernel has no memorystatus daemon,
// and until now the first thing to die under Android pressure was the panel app whole
// (LMK-killed, every guest process in it). So pid 1, from poll_children, watches the host's
// MemAvailable and under pressure kills restartable guest processes: on-demand extensions
// (widget and poster .appex processes, which launchd starts again when asked) below 12%,
// and non-core system daemons below 6%. Core daemons (including iDroid's own installer and
// DNS daemons), active camera capture, and foreground apps are never shed.
MemoryPressure memory_pressure() {
  return g ? g->pressure.load() : MemoryPressure{80, false};
}

bool host_mem_available_bytes(uint64_t* out) {
  if (!out) return false;
  long avail_kb = 0, free_kb = 0;
  bool have_avail = false, have_free = false;
  if (FILE* f = fopen("/proc/meminfo", "re")) {
    char line[128];
    while (fgets(line, sizeof line, f)) {
      if (sscanf(line, "MemAvailable: %ld", &avail_kb) == 1) {
        have_avail = true;
        break;
      }
      if (sscanf(line, "MemFree: %ld", &free_kb) == 1) have_free = true;
    }
    fclose(f);
  }
  if (have_avail) {
    *out = avail_kb > 0 ? static_cast<uint64_t>(avail_kb) * 1024ull : 0;
    return true;
  }
  if (have_free) {
    *out = free_kb > 0 ? static_cast<uint64_t>(free_kb) * 1024ull : 0;
    return true;
  }
  struct sysinfo si{};
  if (sysinfo(&si) == 0) {
    *out = static_cast<uint64_t>(si.freeram) * si.mem_unit;
    return true;
  }
  return false;
}

bool is_protected_daemon(const char* path) {
  if (!path || !*path) return false;
  static constexpr std::string_view kProtectedPaths[] = {
      "/usr/libexec/idroid-installd",
      "/usr/libexec/idroid-dns",
      "/usr/libexec/idroid-location",
      "/usr/libexec/idroid-cellular",
      "/usr/libexec/idroid-anisette",
      "/usr/libexec/idroid-nacd",
      "/usr/libexec/cameracaptured",
  };
  const std::string_view p(path);
  for (std::string_view prot : kProtectedPaths)
    if (p == prot) return true;
  // Core system daemons matching fwprep's launchdCoreKeepLabels and macCoreDaemons sets,
  // matched by full executable basename rather than 16-byte truncated p.comm (which would
  // truncate containermanagerd, iconservicesagent, MobileFileIntegrity, etc.).
  const size_t slash = p.rfind('/');
  const std::string_view base = slash == std::string_view::npos ? p : p.substr(slash + 1);
  static constexpr std::string_view kCore[] = {
      "launchd",              "SpringBoard",         "backboardd",       "runningboardd",
      "configd",              "logd",                "tccd",             "securityd",
      "notifyd",              "distnoted",           "fseventsd",        "containermanagerd",
      "cfprefsd",             "lsd",                 "trustd",           "timed",
      "powerd",               "powerexceptionsd",    "UserEventAgent",   "mDNSResponder",
      "audiomxd",             "iconservicesagent",   "pkd",              "fontservicesd",
      "keybagd",              "usermanagerd",        "MobileFileIntegrity", "apfs_iosd",
      "syslogd",              "bluetoothd",          "wifid",            "WirelessRadioManager",
      "PerfPowerServices",    "seld",                "aonsensed",        "dhcp6d",
      "sntpd",                "ClarityBoard",        "checkerboard",     "idroid-daemon",
      "idroid-installd",      "idroid-dns",          "idroid-location",  "idroid-cellular",
      "idroid-anisette",      "idroid-nacd",         "cameracaptured",
      // macOS core session, input, display, directory, and sandbox daemons.
      "WindowServer",         "hidd",                "opendirectoryd",   "diskarbitrationd",
      "logind",               "loginwindow",         "coreaudiod",       "iconservicesd",
      "launchservicesd",      "coreservicesd",       "secinitd",         "coreauthd",
      "amfid",                "pboard",              "xpcproxy",
  };
  for (std::string_view k : kCore)
    if (base == k) return true;
  return false;
}

namespace {

bool is_webkit_helper(std::string_view gp) {
  return gp.find("com.apple.WebKit.WebContent") != std::string_view::npos ||
         gp.find("com.apple.WebKit.Networking") != std::string_view::npos ||
         gp.find("com.apple.WebKit.GPU") != std::string_view::npos;
}

}  // namespace

bool is_early_shed_appex(const char* path) {
  if (!path || !*path) return false;
  const std::string_view gp(path);
  const size_t appex = gp.find(".appex/");
  if (appex == std::string_view::npos || is_webkit_helper(gp)) return false;
  // macOS WallpaperAgent keeps these providers attached to the desktop and does
  // not request them again after a kill, leaving a gray desktop; Wallpaper.appex
  // is the interactive System Settings Wallpaper pane. On iOS,
  // PhotosPosterProvider.appex serves interactive photo-wallpaper selection and
  // editing as well as active custom photo wallpapers. Give them the interactive
  // extension threshold even during a burst of widget launches.
  if (gp.starts_with("/System/Library/ExtensionKit/Extensions/Wallpaper.appex/") ||
      gp.starts_with("/System/Library/ExtensionKit/Extensions/WallpaperImageExtension.appex/") ||
      gp.starts_with("/System/Library/ExtensionKit/Extensions/WallpaperAerialsExtension.appex/") ||
      gp.starts_with("/System/Library/ExtensionKit/Extensions/PhotosPosterProvider.appex/"))
    return false;
  const size_t slash = gp.rfind('/', appex);
  const std::string_view bundle =
      (slash == std::string_view::npos) ? gp.substr(0, appex) : gp.substr(slash + 1, appex - slash - 1);
  return bundle.find("Widget") != std::string_view::npos ||
         bundle.find("Poster") != std::string_view::npos ||
         bundle.find("Wallpaper") != std::string_view::npos ||
         bundle.find("Complication") != std::string_view::npos;
}

ShedLevels shed_levels(long total_kb) {
  ShedLevels l{12, 12, 6, 3};
  if (total_kb <= 0) return l;
  // Floors in bytes: with a MemTotal of 10 GB or more, 12% and 6% are already above them.
  constexpr long kOndemandFloorKb = 1200L * 1024, kSevereFloorKb = 600L * 1024;
  l.ondemand_pct = std::max(l.ondemand_pct, (kOndemandFloorKb * 100 + total_kb - 1) / total_kb);
  // Kept under the interactive level, so a helper of the page in use goes after Share.appex.
  l.severe_pct = std::min(l.interactive_pct - 1,
                          std::max(l.severe_pct, (kSevereFloorKb * 100 + total_kb - 1) / total_kb));
  l.critical_pct = l.severe_pct / 2;
  return l;
}

int shed_tier(const char* path, long pct, const ShedLevels& levels, bool busy) {
  if (!path) return -1;
  const std::string_view gp(path);
  if (gp.find(".appex/") != std::string_view::npos) {
    if (is_webkit_helper(gp)) return pct < levels.severe_pct ? 1 : -1;
    if (is_early_shed_appex(path)) return 0;  // on-demand: restarted when asked again
    return pct < levels.interactive_pct ? 0 : -1;
  }
  if (pct < levels.severe_pct && !is_protected_daemon(path) && gp.find(".app/") == std::string_view::npos &&
      (gp.starts_with("/usr/libexec/") || gp.starts_with("/System/Library/"))) {
    // a non-core system daemon binary, never an app or protected daemon
    if (!busy) return 1;
    return pct < levels.critical_pct ? 2 : -1;
  }
  return -1;
}

int shed_budget(long total_kb, long avail_kb, long swap_total_kb, long swap_free_kb,
                int early_appex) {
  if (total_kb <= 0) return 0;
  const long pct = avail_kb * 100 / total_kb;
  const ShedLevels levels = shed_levels(total_kb);
  if (pct < levels.severe_pct) return 16;
  if (pct < levels.ondemand_pct) return 8;
  if (pct >= 35 || early_appex <= 16) return 0;

  // Above the low-memory threshold, shed only the excess. With 17 live
  // extensions and high swap use, one brings the count back to 16. A full
  // batch would give chronod up to seven more extensions to restart.
  const long used = swap_total_kb > swap_free_kb && swap_free_kb >= 0
                        ? swap_total_kb - swap_free_kb : 0;
  const int limit = used * 100 / total_kb >= 25 ? 16 : 32;
  return std::clamp(early_appex - limit, 0, 8);
}

SwapPressurePolicy swap_pressure_policy(long total_kb, long avail_kb, long swap_total_kb,
                                        long swap_free_kb, int64_t hidden_for_ns, bool is_mac,
                                        int live_procs) {
  SwapPressurePolicy p{};
  if (total_kb <= 0 || avail_kb < 0 || avail_kb > total_kb) return p;
  constexpr int64_t kSec = 1000000000LL;
  const long pct = avail_kb * 100 / total_kb;
  const long swap_used = (swap_total_kb > swap_free_kb && swap_free_kb >= 0)
                             ? (swap_total_kb - swap_free_kb)
                             : 0;
  const long swap_used_pct = swap_used * 100 / total_kb;
  const ShedLevels levels = shed_levels(total_kb);
  const bool hidden_long = hidden_for_ns >= 30 * kSec;

  if (!is_mac) {
    // Scale suspended user-app LRU retention with host RAM capacity (rounded GiB: ~5-6 on 6 GB,
    // ~7-8 on 8 GB, ~11 on 12 GB, ~15 on 16 GB phones) so higher-RAM devices keep recent apps
    // warm for instant switching and SpringBoard scene-snapshot transitions, while keeping
    // helper .apps bounded separately and dropping smoothly under tighter RAM pressure.
    const int ram_gb = static_cast<int>((total_kb + 512L * 1024) / (1024L * 1024));
    if (pct < levels.severe_pct) {
      p.keep_suspended_apps = 1;
      p.keep_suspended_helpers = 0;
      p.min_suspended_ns = 15 * kSec;
      p.swap_budget = 4;
    } else if (pct < levels.ondemand_pct) {
      p.keep_suspended_apps = std::clamp((ram_gb + 1) / 3, 2, 6);
      p.keep_suspended_helpers = 0;
      p.min_suspended_ns = 45 * kSec;
      p.swap_budget = 4;
    } else if (hidden_long && (swap_used_pct >= 25 || pct < 30)) {
      p.keep_suspended_apps = pct < 18 ? std::clamp((ram_gb + 1) / 3, 2, 6)
                                       : std::clamp((ram_gb + 1) / 2, 3, 9);
      p.keep_suspended_helpers = 0;
      p.min_suspended_ns = 60 * kSec;
      p.swap_budget = 4;
    } else if (swap_used_pct >= 40 && pct < 35) {
      p.keep_suspended_apps = std::clamp((ram_gb * 3 + 2) / 4, 4, 12);
      p.keep_suspended_helpers = 1;
      p.min_suspended_ns = 180 * kSec;
      p.swap_budget = 4;
    }
  }

  // Require either tight host MemAvailable (< 22%) or bloated guest process count (> 140 in
  // foreground, > 110 in background) before shedding idle daemons on system-wide swap alone,
  // so another Android app's zram usage never triggers daemon shedding during a clean iOS boot.
  const bool fg_daemon_pressure =
      swap_used_pct >= 45 && (pct < 22 || (pct < 28 && live_procs > 140));
  const bool bg_daemon_pressure =
      hidden_long && swap_used_pct >= 25 && pct < 35 && (live_procs == 0 || live_procs > 110);
  if (fg_daemon_pressure || bg_daemon_pressure) {
    p.shed_idle_daemons = true;
    p.early_appex_limit = 8;
    if (p.swap_budget < 4) p.swap_budget = 4;
  }

  if (fg_daemon_pressure || bg_daemon_pressure || (hidden_long && p.swap_budget > 0)) {
    p.elevated_pressure = true;
  }
  return p;
}

bool is_early_shed_idle_daemon(const char* path, const DirtyState& dirty, int64_t now_ns,
                               const MemoryStatus& memstat) {
  if (!path || !*path) return false;
  if (!(dirty.flags & DirtyState::kTracked)) return false;
  if (dirty.flags & DirtyState::kLaunching) return false;
  if (dirty.dirty()) return false;
  if (memstat.has_assertion()) return false;
  if ((dirty.flags & DirtyState::kIdleExit) && !memstat.in_idle_band()) return false;
  const int64_t idle_at_ns = std::max(dirty.clean_at_ns, memstat.idle_since_ns);
  if (dirty.clean_at_ns <= 0 || idle_at_ns <= 0 || now_ns < idle_at_ns ||
      (now_ns - idle_at_ns) < DirtyState::kIdleAfterNs) {
    return false;
  }
  if (is_protected_daemon(path)) return false;
  const std::string_view gp(path);
  if (gp.find(".app/") != std::string_view::npos || gp.find(".appex/") != std::string_view::npos)
    return false;
  return gp.starts_with("/usr/libexec/") || gp.starts_with("/System/Library/");
}

IdleExitPolicy idle_exit_policy(int64_t uptime_ns, int64_t hidden_for_ns, int live_procs,
                                bool is_mac) {
  IdleExitPolicy p{};
  // XNU disables the long-idle reaper on macOS (MEMORYSTATUS_REAPER_ENABLED_DEFAULT = FALSE).
  if (is_mac) return p;
  constexpr int64_t kSec = 1000000000LL;
  // Let boot and initial migrations settle before proactive idle-exit begins.
  if (uptime_ns < 90 * kSec) return p;
  // XNU's long-idle reaper defaults to 300 s (MEMORYSTATUS_REAPER_MIN_AGE_SECS_DEFAULT) below
  // its ~16% available-page threshold and rescans every 30 s. On ZRAM-backed Android hosts,
  // kswapd keeps MemAvailable well above 16% while idle boot daemons accumulate >1 GiB of
  // swap, so we gate by live process count and use 120 s foreground (240 s for kDefer) / 30 s
  // background (matching XNU's rescan interval) to reclaim one-shot daemons before ZRAM swells.
  if (hidden_for_ns >= 15 * kSec && live_procs > 65) {
    p.min_idle_ns = 30 * kSec;
    p.budget = 3;
  } else if (live_procs > 80) {
    p.min_idle_ns = 120 * kSec;
    p.budget = 2;
  }
  return p;
}

bool is_reapable_idle_exit(const char* path, const DirtyState& dirty, const MemoryStatus& memstat,
                           int64_t now_ns, int64_t min_idle_ns, bool allow_early_appex) {
  if (!path || !*path || min_idle_ns <= 0) return false;
  if (!(dirty.flags & DirtyState::kTracked)) return false;
  if (!(dirty.flags & DirtyState::kIdleExit)) return false;
  if (dirty.flags & DirtyState::kLaunching) return false;
  if (dirty.dirty()) return false;
  // Match XNU: only processes currently in JETSAM_PRIORITY_IDLE (not promoted via
  // memorystatus_control, RunningBoard assertions, or elevated inactive band) and with
  // LOW/UNKNOWN relaunch behavior (MEMORYSTATUS_REAPER_REAP_RELAUNCH_MASK_DEFAULT) are
  // eligible for proactive idle-exit.
  if (!memstat.in_idle_band() || memstat.has_assertion() || !memstat.relaunch_reapable())
    return false;
  const int64_t base_idle = std::max<int64_t>(min_idle_ns, DirtyState::kIdleAfterNs);
  const bool deferred = (dirty.flags & (DirtyState::kDefer | DirtyState::kDeferAlways)) != 0;
  const int64_t need_idle = deferred ? base_idle * 2 : base_idle;
  const int64_t idle_at_ns = std::max(dirty.clean_at_ns, memstat.idle_since_ns);
  if (dirty.clean_at_ns <= 0 || idle_at_ns <= 0 || now_ns < idle_at_ns ||
      (now_ns - idle_at_ns) < need_idle) {
    return false;
  }
  if (is_protected_daemon(path)) return false;
  const std::string_view gp(path);
  if (gp.find(".appex/") != std::string_view::npos)
    return allow_early_appex && is_early_shed_appex(path);
  if (gp.find(".app/") != std::string_view::npos) return false;
  return gp.starts_with("/usr/libexec/") || gp.starts_with("/System/Library/");
}

bool is_reapable_idle_managed_appex(const char* path, const DirtyState& dirty,
                                    const MemoryStatus& memstat, bool held, int64_t held_since_ns,
                                    int64_t now_ns, int64_t min_idle_ns) {
  if (!path || !*path || min_idle_ns <= 0) return false;
  if (!held || held_since_ns <= 0) return false;
  if (!memstat.managed()) return false;
  // Require RunningBoard to have explicitly demoted the extension to JETSAM_PRIORITY_IDLE
  // with no active assertion, and honor XNU's LOW/UNKNOWN relaunch mask.
  if (!(memstat.state & MemoryStatus::kEffectiveInit) ||
      memstat.effective_priority != MemoryStatus::kPrioIdle || memstat.idle_since_ns <= 0 ||
      memstat.has_assertion() || !memstat.relaunch_reapable()) {
    return false;
  }
  int64_t idle_at_ns = std::max(held_since_ns, memstat.idle_since_ns);
  const int64_t base_idle = std::max<int64_t>(min_idle_ns, DirtyState::kIdleAfterNs);
  int64_t need_idle = base_idle;
  if (dirty.flags & DirtyState::kTracked) {
    if ((dirty.flags & DirtyState::kLaunching) || dirty.dirty() || dirty.clean_at_ns <= 0)
      return false;
    idle_at_ns = std::max(idle_at_ns, dirty.clean_at_ns);
    if (dirty.flags & (DirtyState::kDefer | DirtyState::kDeferAlways)) need_idle = base_idle * 2;
  }
  if (now_ns < idle_at_ns || (now_ns - idle_at_ns) < need_idle) return false;
  if (is_protected_daemon(path)) return false;
  const std::string_view gp(path);
  if (gp.find(".appex/") == std::string_view::npos || is_webkit_helper(gp)) return false;
  return true;
}

uint64_t IdleExitHistory::hash(const char* path) {
  uint64_t h = 1469598103934665603ull;
  for (const char* s = path; *s; ++s) {
    h ^= static_cast<uint8_t>(*s);
    h *= 1099511628211ull;
  }
  return h ? h : 1;
}

bool IdleExitHistory::may_reap(const char* path, int64_t back_ns) {
  if (!path || !*path || back_ns <= 0) return false;
  const uint64_t h = hash(path);
  for (Entry& e : entries_) {
    if (e.hash != h) continue;
    if (e.pinned) return false;
    // A pre-existing sibling instance of the same binary was there before the reap and is
    // not a respawn; allow reaping it without false-pinning the path.
    if (back_ns <= e.last_reap_ns) return true;
    // Reappeared quickly after reaping: held by an auto-reconnecting live client. Pin it
    // out of proactive idle-exit to avoid respawn storms.
    if ((back_ns - e.last_reap_ns) < kFastRespawnNs) {
      e.pinned = true;
      return false;
    }
    return true;
  }
  return true;
}

void IdleExitHistory::reaped(const char* path, int64_t now_ns) {
  if (!path || !*path) return;
  const uint64_t h = hash(path);
  Entry* free_slot = nullptr;
  Entry* oldest_unpinned = nullptr;
  Entry* oldest_any = &entries_[0];
  for (Entry& e : entries_) {
    if (e.hash == h) {
      e.last_reap_ns = now_ns;
      return;
    }
    if (!e.hash && !free_slot) free_slot = &e;
    if (e.hash && !e.pinned && (!oldest_unpinned || e.last_reap_ns < oldest_unpinned->last_reap_ns))
      oldest_unpinned = &e;
    if (e.hash && e.last_reap_ns < oldest_any->last_reap_ns) oldest_any = &e;
  }
  Entry* dst = free_slot ? free_slot : oldest_unpinned ? oldest_unpinned : oldest_any;
  *dst = {h, now_ns, false};
}

namespace {

bool is_protected_suspended_app_base(std::string_view base) {
  static constexpr std::string_view kProtectedApps[] = {
      "PosterBoard", "InputUI", "Spotlight", "SpringBoard", "Carousel",
  };
  for (std::string_view k : kProtectedApps)
    if (base == k) return true;
  return false;
}

bool is_helper_app_path(std::string_view gp, std::string_view base) {
  if (!gp.starts_with("/Applications/")) return false;
  if (base.starts_with("WidgetRenderer_")) return true;
  if (base.ends_with("ViewService") || base.ends_with("UIService") ||
      base.ends_with("UISceneService") || base.ends_with("UIServiceApp") ||
      base.ends_with("Angel") || base.ends_with("RemoteAlert") ||
      base.ends_with("RemoteAlerts") || base.ends_with("ExtensionContainer") ||
      base.ends_with("WidgetContainer") || base.ends_with("ExtensionsWrapper")) {
    return true;
  }
  static constexpr std::string_view kHelperApps[] = {
      "StickerPickerService",
      "SystemVoiceAssistant",
      "MailCompositionService",
      "ScreenshotServicesService",
      "AuthorizationPromptService",
      "DDActionsService",
      "HomeControlService",
      "PeopleMessageService",
      "DiagnosticsService",
      "GameCenterWidgets",
      "AutoFillSuggestions",
      "AccountAuthenticationDialog",
  };
  for (std::string_view k : kHelperApps)
    if (base == k) return true;
  return false;
}

bool classify_sheddable_suspended_app(const char* path, bool held, int64_t held_since_ns,
                                      int64_t now_ns, int64_t min_suspended_ns, bool want_helper) {
  if (!held || held_since_ns <= 0 || now_ns < held_since_ns ||
      (now_ns - held_since_ns) < min_suspended_ns || !path || !*path) {
    return false;
  }
  const std::string_view gp(path);
  if (gp.find(".app/") == std::string_view::npos || gp.find(".appex/") != std::string_view::npos)
    return false;
  if (gp.starts_with("/System/Library/")) return false;
  if (is_protected_daemon(path)) return false;
  // Never shed persistent iOS system UI hosts even if temporarily suspended.
  const size_t slash = gp.rfind('/');
  const std::string_view base = slash == std::string_view::npos ? gp : gp.substr(slash + 1);
  if (is_protected_suspended_app_base(base)) return false;
  return is_helper_app_path(gp, base) == want_helper;
}

}  // namespace

bool is_sheddable_suspended_app(const char* path, bool held, int64_t held_since_ns,
                                int64_t now_ns, int64_t min_suspended_ns) {
  return classify_sheddable_suspended_app(path, held, held_since_ns, now_ns, min_suspended_ns,
                                          /*want_helper=*/false);
}

bool is_sheddable_suspended_helper_app(const char* path, bool held, int64_t held_since_ns,
                                       int64_t now_ns, int64_t min_suspended_ns) {
  return classify_sheddable_suspended_app(path, held, held_since_ns, now_ns, min_suspended_ns,
                                          /*want_helper=*/true);
}

void set_panel_visible(bool visible) {
  if (!g) return;
  if (visible) {
    g->panel_hidden.store(false, std::memory_order_release);
    g->panel_hidden_since_ns.store(0, std::memory_order_release);
  } else {
    g->panel_hidden.store(true, std::memory_order_release);
    const int64_t now = std::chrono::duration_cast<std::chrono::nanoseconds>(
                            std::chrono::steady_clock::now().time_since_epoch())
                            .count();
    g->panel_hidden_since_ns.store(now > 0 ? now : 1, std::memory_order_release);
  }
}

void notify_panel_resume(pid_t skip_host_pid) {
  if (!g) return;
  g->panel_resume_skip_pid.store(skip_host_pid, std::memory_order_release);
  g->panel_resume_gen.fetch_add(1, std::memory_order_release);
  shm::futex_wake_all(&g->panel_resume_gen);
}

bool should_run_shell_resume_warm(uint32_t seen_gen, uint32_t cur_gen, bool hidden,
                                  pid_t skip_host_pid, pid_t self_host_pid) {
  if (cur_gen == seen_gen) return false;
  if (hidden) return false;
  if (skip_host_pid > 0 && skip_host_pid == self_host_pid) return false;
  return true;
}

bool is_resume_warm_shell(const char* path) {
  if (!path || !*path) return false;
  const std::string_view gp(path);
  return gp == "/System/Library/CoreServices/SpringBoard.app/SpringBoard" ||
         gp == "/System/Library/CoreServices/Carousel.app/Carousel" ||
         gp == "/Applications/PineBoard.app/PineBoard" ||
         gp == "/System/Library/PrivateFrameworks/SkyLight.framework/Versions/A/Resources/WindowServer";
}

uint64_t ShedHistory::hash(const char* path) {
  uint64_t h = 1469598103934665603ull;
  for (const char* s = path; *s; ++s) {
    h ^= static_cast<uint8_t>(*s);
    h *= 1099511628211ull;
  }
  return h ? h : 1;
}

bool ShedHistory::may_shed(const char* path, int64_t now_ns, bool severe) const {
  const uint64_t h = hash(path);
  for (const Entry& e : entries_)
    if (e.hash == h) return now_ns - e.at_ns >= (severe ? kBaseNs : wait_ns(e.again));
  return true;
}

void ShedHistory::shed(const char* path, int64_t now_ns) {
  const uint64_t h = hash(path);
  Entry* to = &entries_[0];
  for (Entry& e : entries_) {
    if (e.hash == h) {
      // Back soon after its wait: in use. Before its wait ended only a severe shortage
      // sheds it, which says nothing about that: the wait stays.
      const int64_t since = now_ns - e.at_ns, wait = wait_ns(e.again);
      if (since >= 2 * wait) e.again = 0;
      else if (since >= wait) e.again = std::min(e.again + 1, kMaxDoublings);
      e.at_ns = now_ns;
      return;
    }
    if (to->hash && (!e.hash || e.at_ns < to->at_ns)) to = &e;  // a free entry, or the oldest
  }
  *to = {h, now_ns, 0};
}

namespace {

// Kills a process jetsam picked for `tier`, if it may still go there: since then it may have
// taken a request, exited or become another program. A process needs g->lock to say that it is
// at work (dirty_control), and this looks and kills in one hold of it, so one that has said so
// is not killed as an idle one. Returns whether it was killed.
bool shed_picked(int32_t pid, pid_t host, int tier, long pct, const ShedLevels& levels,
                 int64_t now, bool allow_idle_daemon = false) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited || p->host_pid != host) return false;
  int still = shed_tier(p->path, pct, levels, p->dirty.busy(now));
  if (still < 0 && allow_idle_daemon &&
      is_early_shed_idle_daemon(p->path, p->dirty, now, p->memstat)) {
    still = 1;
  }
  if (still < 0 || still > tier) return false;
  const int32_t before = p->killed_by;
  p->killed_by = kKilledByJetsam;  // first, as sigkill_from
  if (::kill(host, SIGKILL) == 0) return true;
  p->killed_by = before;
  return false;
}

bool shed_picked_suspended_app(int32_t pid, pid_t host, int64_t expected_held_since_ns,
                               int64_t now, int64_t min_suspended_ns, bool helper) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited || p->host_pid != host) return false;
  const bool held = __atomic_load_n(&p->hold.held, __ATOMIC_ACQUIRE) != 0;
  if (!held || p->held_since_ns != expected_held_since_ns) return false;
  const bool eligible =
      helper ? is_sheddable_suspended_helper_app(p->path, held, p->held_since_ns, now,
                                                 min_suspended_ns)
             : is_sheddable_suspended_app(p->path, held, p->held_since_ns, now, min_suspended_ns);
  if (!eligible) return false;
  const int32_t before = p->killed_by;
  p->killed_by = kKilledByJetsam;
  if (::kill(host, SIGKILL) == 0) return true;
  p->killed_by = before;
  return false;
}

bool reap_picked_idle_exit(int32_t pid, pid_t host, int64_t now, int64_t min_idle_ns,
                           bool allow_early_appex = true) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited || p->host_pid != host) return false;
  const bool held = __atomic_load_n(&p->hold.held, __ATOMIC_ACQUIRE) != 0;
  const bool ok =
      is_reapable_idle_exit(p->path, p->dirty, p->memstat, now, min_idle_ns, allow_early_appex) ||
      (allow_early_appex &&
       is_reapable_idle_managed_appex(p->path, p->dirty, p->memstat, held, p->held_since_ns, now,
                                      min_idle_ns));
  if (!ok) return false;
  const int32_t before = p->killed_by;
  p->killed_by = kKilledByJetsam;
  if (::kill(host, SIGKILL) == 0) return true;
  p->killed_by = before;
  return false;
}

void shed_under_pressure() {
  static std::atomic<int64_t> last_ns{0};
  const int64_t now = std::chrono::duration_cast<std::chrono::nanoseconds>(
                          std::chrono::steady_clock::now().time_since_epoch())
                          .count();
  // Stamp only when sampling, so a stream of child events cannot postpone the next look.
  int64_t last = last_ns.load();
  if (now - last < 1000000000LL) return;
  if (!last_ns.compare_exchange_strong(last, now)) return;

  long total_kb = 0, avail_kb = -1, swap_total_kb = 0, swap_free_kb = 0;
  int seen = 0;
  if (FILE* f = fopen("/proc/meminfo", "re")) {
    char line[128];
    while (seen < 4 && fgets(line, sizeof line, f)) {
      if (sscanf(line, "MemTotal: %ld", &total_kb) == 1) { ++seen; continue; }
      if (sscanf(line, "MemAvailable: %ld", &avail_kb) == 1) { ++seen; continue; }
      if (sscanf(line, "SwapTotal: %ld", &swap_total_kb) == 1) { ++seen; continue; }
      if (sscanf(line, "SwapFree: %ld", &swap_free_kb) == 1) { ++seen; continue; }
    }
    fclose(f);
  }
  const auto pressure = memory_pressure().sample(total_kb, avail_kb);
  if (pressure.incomplete) {
    g->pressure.store(pressure);
    return;
  }
  static std::atomic<int64_t> first_ns{0};
  int64_t booted_at = first_ns.load(std::memory_order_relaxed);
  if (!booted_at) {
    first_ns.compare_exchange_strong(booted_at, now, std::memory_order_relaxed);
    booted_at = first_ns.load(std::memory_order_relaxed);
  }
  const int64_t uptime_ns = now >= booted_at ? (now - booted_at) : 0;
  const bool past_boot_grace = uptime_ns >= 60000000000LL;
  const bool is_mac = identity::mac();

  const long pct = pressure.level;
  const int64_t hidden_since = g->panel_hidden_since_ns.load(std::memory_order_acquire);
  const int64_t hidden_for = (hidden_since > 0 && now > hidden_since) ? (now - hidden_since) : 0;

  // On Android hosts with large ZRAM (8-16 GB), kswapd compresses anonymous guest pages into
  // swap so MemAvailable stays near 18-25% even while dozens of idle widget/poster .appex
  // extensions, stale suspended apps, and idle daemons accumulate gigabytes of VmSwap and
  // push core processes (gpu-host, backboardd, SpringBoard) into swap.
  ShedLevels levels = shed_levels(total_kb);
  const long low_pct = levels.interactive_pct;  // 12%, for a Mac too
  // A Mac shows its interactive extensions in place: System Settings' panes (the open one's
  // loss reads "Extension process exited") and the desktop's wallpaper providers. macOS has no
  // jetsam for them, so they go only with WebKit's helpers, at the severe level.
  if (is_mac) levels.interactive_pct = levels.severe_pct;
  int early_appex = 0;
  int live_procs = 0;
  {
    shm::Hold h(g->lock);
    for (const auto& p : g->procs) {
      if (!p.used || p.exited || p.host_pid <= 0 || p.pid == 1) continue;
      ++live_procs;
      if (pct >= levels.ondemand_pct && pct < 35 && is_early_shed_appex(p.path)) ++early_appex;
    }
  }
  SwapPressurePolicy sp = past_boot_grace
                              ? swap_pressure_policy(total_kb, avail_kb, swap_total_kb, swap_free_kb,
                                                     hidden_for, is_mac, live_procs)
                              : SwapPressurePolicy{};
  const IdleExitPolicy iep = idle_exit_policy(uptime_ns, hidden_for, live_procs, is_mac);
  const int orig_budget = shed_budget(total_kb, avail_kb, swap_total_kb, swap_free_kb, early_appex);
  const int swap_tier0_cap =
      (sp.shed_idle_daemons && early_appex > sp.early_appex_limit)
          ? std::clamp(early_appex - sp.early_appex_limit - orig_budget, 0, sp.swap_budget)
          : 0;
  const bool report_pressure = (orig_budget > 0 || sp.elevated_pressure) && pct >= 20;
  g->pressure.store({static_cast<int16_t>(report_pressure ? 20 : pct), false});
  if (orig_budget <= 0 && sp.swap_budget <= 0 && iep.budget <= 0) return;

  struct Victim {
    int32_t pid;
    int32_t host;
    int tier;
    bool from_swap_policy;
    int64_t stamp_ns;  // held_since_ns (susp_apps), clean_at_ns (idle_cands), tracked_at_ns (swap)
    char path[256];
  };
  static thread_local Victim victims[kMaxProcs];
  static thread_local Victim susp_apps[kMaxProcs];
  static thread_local Victim susp_helpers[kMaxProcs];
  static thread_local Victim idle_cands[kMaxProcs];
  int n = 0;
  int nsusp = 0;
  int nhelpers = 0;
  int nidle = 0;
  {
    shm::Hold h(g->lock);
    for (auto& p : g->procs) {
      if (!p.used || p.exited || p.host_pid <= 0 || p.pid == 1) continue;
      const bool held = __atomic_load_n(&p.hold.held, __ATOMIC_ACQUIRE) != 0;
      const int64_t sample_now = std::max(now, p.held_since_ns);
      if (sp.keep_suspended_helpers >= 0 &&
          is_sheddable_suspended_helper_app(p.path, held, p.held_since_ns, sample_now, 0)) {
        susp_helpers[nhelpers].pid = p.pid;
        susp_helpers[nhelpers].host = p.host_pid;
        susp_helpers[nhelpers].tier = 0;
        susp_helpers[nhelpers].from_swap_policy = true;
        susp_helpers[nhelpers].stamp_ns = p.held_since_ns;
        snprintf(susp_helpers[nhelpers].path, sizeof susp_helpers[nhelpers].path, "%s", p.path);
        ++nhelpers;
        continue;
      }
      if (sp.keep_suspended_apps >= 0 &&
          is_sheddable_suspended_app(p.path, held, p.held_since_ns, sample_now, 0)) {
        susp_apps[nsusp].pid = p.pid;
        susp_apps[nsusp].host = p.host_pid;
        susp_apps[nsusp].tier = 0;
        susp_apps[nsusp].from_swap_policy = true;
        susp_apps[nsusp].stamp_ns = p.held_since_ns;
        snprintf(susp_apps[nsusp].path, sizeof susp_apps[nsusp].path, "%s", p.path);
        ++nsusp;
        continue;
      }
      int tier = shed_tier(p.path, pct, levels, p.dirty.busy(now));
      bool from_swap_policy = false;
      if (tier < 0 && sp.shed_idle_daemons &&
          is_early_shed_idle_daemon(p.path, p.dirty, now, p.memstat)) {
        tier = 1;
        from_swap_policy = true;
      }
      if (tier >= 0) {
        victims[n].pid = p.pid;
        victims[n].host = p.host_pid;
        victims[n].tier = tier;
        victims[n].from_swap_policy = from_swap_policy;
        victims[n].stamp_ns = from_swap_policy ? p.dirty.tracked_at_ns : 0;
        snprintf(victims[n].path, sizeof victims[n].path, "%s", p.path);
        ++n;
      }
      if (iep.budget > 0) {
        if (is_reapable_idle_exit(p.path, p.dirty, p.memstat, now, iep.min_idle_ns, !is_mac)) {
          idle_cands[nidle].pid = p.pid;
          idle_cands[nidle].host = p.host_pid;
          idle_cands[nidle].tier = 0;
          idle_cands[nidle].from_swap_policy = false;
          idle_cands[nidle].stamp_ns = std::max(p.dirty.clean_at_ns, p.memstat.idle_since_ns);
          snprintf(idle_cands[nidle].path, sizeof idle_cands[nidle].path, "%s", p.path);
          ++nidle;
        } else if (!is_mac &&
                   is_reapable_idle_managed_appex(p.path, p.dirty, p.memstat, held,
                                                  p.held_since_ns, now, iep.min_idle_ns)) {
          idle_cands[nidle].pid = p.pid;
          idle_cands[nidle].host = p.host_pid;
          idle_cands[nidle].tier = 1;
          idle_cands[nidle].from_swap_policy = false;
          int64_t stamp = std::max(p.held_since_ns, p.memstat.idle_since_ns);
          if (p.dirty.flags & DirtyState::kTracked) stamp = std::max(stamp, p.dirty.clean_at_ns);
          idle_cands[nidle].stamp_ns = stamp;
          snprintf(idle_cands[nidle].path, sizeof idle_cands[nidle].path, "%s", p.path);
          ++nidle;
        }
      }
    }
  }
  // A batch a tick, lowest tier first. Shed processes come back (chronod respawns a shed
  // widget extension, PosterBoard the poster on screen): ShedHistory says how soon the same
  // path may go again. Recorded only after a successful kill.
  // Keep kills under the swap/background policy strictly bounded by sp.swap_budget,
  // independent of orig_budget reserved for candidates eligible under the original policy.
  static ShedHistory history;
  static IdleExitHistory idle_history;
  const bool severe = pct < levels.severe_pct;
  int orig_killed = 0;
  int swap_killed = 0;
  int32_t killed_pids[64];
  int nkilled_pids = 0;
  auto record_killed = [&](int32_t pid) {
    if (nkilled_pids < 64) killed_pids[nkilled_pids++] = pid;
  };
  auto was_killed = [&](int32_t pid) {
    for (int j = 0; j < nkilled_pids; ++j)
      if (killed_pids[j] == pid) return true;
    return false;
  };

  // 1a. Shed excess stale suspended helper .apps (WidgetRenderer_*, *ViewService, *UIService,
  // StickerPickerService, *Angel, etc.) independently so they never consume user-app LRU slots.
  auto shed_suspended_lru = [&](Victim* list, int count, int keep, bool helper) {
    if (keep < 0 || count <= keep) return;
    std::sort(list, list + count, [](const Victim& a, const Victim& b) {
      return a.stamp_ns < b.stamp_ns;
    });
    const int excess = count - keep;
    for (int i = 0; i < excess && swap_killed < sp.swap_budget; ++i) {
      if (now < list[i].stamp_ns || (now - list[i].stamp_ns) < sp.min_suspended_ns) {
        break;  // sorted oldest-first: remaining candidates are even younger
      }
      if (!history.may_shed(list[i].path, now, severe)) continue;
      if (!shed_picked_suspended_app(list[i].pid, list[i].host, list[i].stamp_ns, now,
                                     sp.min_suspended_ns, helper)) {
        continue;
      }
      ++swap_killed;
      record_killed(list[i].pid);
      history.shed(list[i].path, now);
      logf("ikernel: jetsam: pid %d (%s, host %d) shed suspended %sapp at memory level %d "
           "(available %ld of %ld kB, swap %ld of %ld kB)",
           list[i].pid, list[i].path, list[i].host, helper ? "helper " : "", memorystatus_level(),
           avail_kb, total_kb, swap_total_kb > swap_free_kb ? swap_total_kb - swap_free_kb : 0L,
           swap_total_kb);
    }
  };
  shed_suspended_lru(susp_helpers, nhelpers, sp.keep_suspended_helpers, /*helper=*/true);
  // 1b. Shed excess stale suspended user apps (LRU: oldest suspended first), always sparing the
  // `keep_suspended_apps` most recently suspended user apps for instant warm resume with snapshots.
  shed_suspended_lru(susp_apps, nsusp, sp.keep_suspended_apps, /*helper=*/false);

  // 2. Shed extensions and idle daemons by tier.
  int swap_tier0_killed = 0;
  for (int tier = 0; tier <= 2 && (orig_killed < orig_budget || swap_killed < sp.swap_budget); ++tier) {
    for (int i = 0; i < n && (orig_killed < orig_budget || swap_killed < sp.swap_budget); ++i) {
      if (victims[i].tier != tier) continue;
      bool charge_swap = false;
      if (victims[i].from_swap_policy) {
        if (swap_killed >= sp.swap_budget) continue;
        charge_swap = true;
      } else if (tier == 0) {
        if (orig_killed < orig_budget) {
          charge_swap = false;
        } else if (swap_tier0_killed < swap_tier0_cap && swap_killed < sp.swap_budget) {
          charge_swap = true;
        } else {
          continue;
        }
      } else {
        if (orig_killed >= orig_budget) continue;
      }
      if (!history.may_shed(victims[i].path, now, severe)) continue;
      // Swap use can stay high however much is shed. A daemon that came straight back is in use:
      // spare it, as step 3 does, or it is killed and started again for as long as iOS runs. Not
      // once memory itself is low: what it holds until it is back may keep the guest above severe.
      if (victims[i].from_swap_policy && pct >= low_pct &&
          !idle_history.may_reap(victims[i].path, victims[i].stamp_ns)) {
        continue;
      }
      if (!shed_picked(victims[i].pid, victims[i].host, tier, pct, levels, now,
                       victims[i].from_swap_policy && sp.shed_idle_daemons)) {
        continue;
      }
      if (charge_swap) {
        ++swap_killed;
        if (tier == 0) ++swap_tier0_killed;
      } else {
        ++orig_killed;
      }
      record_killed(victims[i].pid);
      history.shed(victims[i].path, now);
      if (victims[i].from_swap_policy) idle_history.reaped(victims[i].path, now);
      logf("ikernel: jetsam: pid %d (%s, host %d) shed at memory level %d (available %ld of %ld kB)%s",
           victims[i].pid, victims[i].path, victims[i].host, memorystatus_level(), avail_kb, total_kb,
           tier == 2 ? ", at work" : "");
    }
  }

  // 3. Proactive XNU-style idle-exit for clean kIdleExit processes (longest-idle first),
  // strictly capped by iep.budget and protected by IdleExitHistory so daemons respawned
  // quickly by live clients are pinned out and never churned in a loop.
  if (iep.budget > 0 && nidle > 0) {
    std::sort(idle_cands, idle_cands + nidle, [](const Victim& a, const Victim& b) {
      return a.stamp_ns < b.stamp_ns;
    });
    int idle_killed = 0;
    for (int i = 0; i < nidle && idle_killed < iep.budget; ++i) {
      if (was_killed(idle_cands[i].pid)) continue;
      if (!history.may_shed(idle_cands[i].path, now, /*severe=*/false)) continue;
      if (!idle_history.may_reap(idle_cands[i].path, idle_cands[i].stamp_ns)) continue;
      if (!reap_picked_idle_exit(idle_cands[i].pid, idle_cands[i].host, now, iep.min_idle_ns,
                                 !is_mac)) {
        continue;
      }
      ++idle_killed;
      idle_history.reaped(idle_cands[i].path, now);
      history.shed(idle_cands[i].path, now);
      logf("ikernel: jetsam: pid %d (%s, host %d) idle-exit after %lld s %s",
           idle_cands[i].pid, idle_cands[i].path, idle_cands[i].host,
           static_cast<long long>((now - idle_cands[i].stamp_ns) / 1000000000LL),
           idle_cands[i].tier ? "suspended" : "clean");
    }
  }
}

// Copies a NUL-terminated guest path via trap::copy_in (page-bounded so a string
// ending before an unmapped page is read cleanly).
int copy_in_spawn_path(uint64_t p, char out[1024]) {
  if (!p) return d::EFAULT_;
  size_t len = 0;
  while (len < 1024) {
    const size_t n = std::min<size_t>(1024 - len, 4096 - ((p + len) & 4095));
    if (!trap::copy_in(out + len, p + len, n)) return d::EFAULT_;
    if (memchr(out + len, 0, n)) return 0;
    len += n;
  }
  return d::ENAMETOOLONG_;
}

// Copies and validates a guest _posix_spawn_file_actions block ({int alloc, int count,
// _psfa_action_t acts[count]}, 1040 bytes per action) via trap::copy_in so unmapped or
// PROT_NONE guest pages return EFAULT instead of faulting in the parent.
int copy_spawn_file_actions(uint64_t fa, uint64_t fa_size, std::vector<uint8_t>* actions_out) {
  constexpr uint64_t kHdr = 8;
  constexpr uint64_t kAct = 1040;
  constexpr int kMaxActs = 256;
  actions_out->clear();
  if (fa_size == 0) return 0;
  if (fa_size < kHdr) return d::EINVAL_;
  uint8_t hdr[kHdr];
  if (!fa || !trap::copy_in(hdr, fa, kHdr)) return d::EFAULT_;
  int count = 0;
  memcpy(&count, hdr + 4, 4);
  const uint64_t max_acts = (fa_size - kHdr) / kAct;
  if (count < 0 || count > kMaxActs || static_cast<uint64_t>(count) > max_acts) return d::EINVAL_;
  if (count == 0) return 0;
  const size_t bytes = static_cast<size_t>(count) * kAct;
  actions_out->resize(bytes);
  if (!trap::copy_in(actions_out->data(), fa + kHdr, bytes)) {
    actions_out->clear();
    return d::EFAULT_;
  }
  return 0;
}

}  // namespace

int read_spawn_attr(uint64_t attr, uint64_t attr_size, uint8_t out[16], uint32_t& proc_type,
                    uint16_t* jetsam_flags, int32_t* jetsam_priority) {
  constexpr uint64_t kMinAttr = 16;
  proc_type = 0;
  if (jetsam_flags) *jetsam_flags = 0;
  if (jetsam_priority) *jetsam_priority = 0;
  if (attr_size == 0) return 0;
  if (attr_size < kMinAttr) return d::EINVAL_;
  // XNU bsd/sys/spawn_internal.h (_posix_spawnattr):
  //   +36 psa_apptype (4), +64 psa_jetsam_flags (2), +68 psa_priority (4).
  constexpr size_t kAppType = 36;
  constexpr size_t kJetsamFlags = 64;
  constexpr size_t kJetsamPriority = 68;
  constexpr size_t kWithType = kAppType + sizeof(proc_type);
  constexpr size_t kWithJetsam = kJetsamPriority + sizeof(int32_t);
  uint8_t buf[kWithJetsam];
  const bool has_jetsam = attr_size >= kWithJetsam;
  const bool has_type = attr_size >= kWithType;
  const size_t want = has_jetsam ? kWithJetsam : (has_type ? kWithType : kMinAttr);
  if (!attr || !trap::copy_in(buf, attr, want)) return d::EFAULT_;
  memcpy(out, buf, kMinAttr);
  if (has_type) {
    memcpy(&proc_type, buf + kAppType, sizeof proc_type);
    proc_type &= 0x0f00;  // POSIX_SPAWN_PROC_TYPE_MASK
  }
  if (has_jetsam) {
    if (jetsam_flags) memcpy(jetsam_flags, buf + kJetsamFlags, sizeof(uint16_t));
    if (jetsam_priority) memcpy(jetsam_priority, buf + kJetsamPriority, sizeof(int32_t));
  }
  return 0;
}

int read_spawn_posix_cred(uint64_t addr, uint64_t size, bool privileged,
                          idroid::cred::SpawnPosixCred* out, bool* present) {
  if (present) *present = false;
  if (out) *out = {};
  if (size == 0 || addr == 0) return 0;
  if (size != sizeof(idroid::cred::SpawnPosixCred)) return d::ERANGE_;
  if (!privileged) return d::EPERM_;
  idroid::cred::SpawnPosixCred info{};
  if (!trap::copy_in(&info, addr, sizeof info)) return d::EFAULT_;
  if (!idroid::cred::valid_spawn_cred(info)) return d::EINVAL_;
  if (out) *out = info;
  if (present) *present = true;
  return 0;
}

static int resolve_spawn_path_actions(const char* gpath, const std::vector<uint8_t>& actions,
                                      char* host_out, char* canonical_out, char* base_out) {
  if (!gpath) return d::EFAULT_;
  const char* base = nullptr;
  char chdir_cwd[path::kMax];
  const size_t fa_count = actions.size() / 1040;
  for (size_t i = 0; i < fa_count; ++i) {
    const uint8_t* act = actions.data() + i * 1040;
    int type = 0;
    memcpy(&type, act, 4);
    if (type == 0) {  // PSFA_OPEN: path occupies 1024 bytes starting at offset 14
      if (strnlen(reinterpret_cast<const char*>(act + 14), 1024) >= 1024) return d::ENAMETOOLONG_;
      continue;
    }
    if (type == 6) {
      // PSFA_FCHDIR is unimplemented; fail instead of resolving in the wrong directory.
      ILOG(kMissing, "posix_spawn file action %d", type);
      return d::ENOTSUP_;
    }
    if (type != 5) continue;  // PSFA_CHDIR
    const char* raw_dir = reinterpret_cast<const char*>(act + 8);
    const size_t len = strnlen(raw_dir, 1024);
    if (len >= 1024) return d::ENAMETOOLONG_;
    if (len == 0) return d::ENOENT_;
    char dir[1024];
    memcpy(dir, raw_dir, len);
    dir[len] = 0;
    char dir_host[path::kMax], next_cwd[path::kMax];
    if (int e = path::resolve(dir, true, dir_host, next_cwd, base)) return e;
    struct stat st;
    if (stat(dir_host, &st) != 0) return d::err(errno);
    if (!S_ISDIR(st.st_mode)) return d::ENOTDIR_;
    memcpy(chdir_cwd, next_cwd, strlen(next_cwd) + 1);
    base = chdir_cwd;
  }
  if (base_out) {
    const char* cwd = base ? base : path::cwd();
    snprintf(base_out, path::kMax, "%s", (cwd && cwd[0]) ? cwd : "/");
  }
  return path::resolve(gpath, true, host_out, canonical_out, base);
}

int resolve_spawn_path(const char* gpath, uint64_t fa, uint64_t fa_size,
                       char* host_out, char* canonical_out,
                       std::vector<uint8_t>* actions_out, char* base_out) {
  if (!gpath) return d::EFAULT_;
  std::vector<uint8_t> local_actions;
  std::vector<uint8_t>& actions = actions_out ? *actions_out : local_actions;
  if (int e = copy_spawn_file_actions(fa, fa_size, &actions)) return e;
  return resolve_spawn_path_actions(gpath, actions, host_out, canonical_out, base_out);
}

// A process that is killed (SIGKILL from another guest, from Android, a crash inside the
// kernel) never gets to say so. Its parent finds out here: called from time to time in
// every process that has children, it marks those that have died exited (EVFILT_PROC
// then tells the guest, which reaps them) and ends their tasks. Returns whether this
// process has children that run.
static bool poll_children(bool* exiting = nullptr) {
  struct Child { int slot; pid_t host; int32_t pid; bool detached; };
  static thread_local Child kids[kMaxProcs];
  struct Retired { int slot, task; int32_t pid; };
  static thread_local Retired retired[kMaxProcs];
  struct Stray { int idx; int32_t host; };
  Stray strays[kStrays];
  int n = 0, nretired = 0, nstrays = 0;
  bool running = false, has_adopted = false;
  Wakes retired_wakes;  // the EVFILT_PROC watchers of the retired processes
  // One thread of pid 1 at a time collects strays, so a record is freed only by the thread
  // that collected its child.
  static std::atomic<bool> collecting{false};
  const bool collect = g_self == 0 && !collecting.exchange(true, std::memory_order_acquire);
  {
    shm::Hold h(g->lock);
    if (g_self == 0) {
      for (auto** link = &g->helpers; *link;) {
        Helper& helper = **link;
        const Proc& owner = g->procs[helper.owner_slot];
        if (!owner.used || owner.pid != helper.owner || owner.exited) {
          // Reparenting can change a clone child's exit signal to SIGCHLD.
          // __WALL accepts both kinds, always by exact host PID.
          int result = helper.host ? waitpid(helper.host, nullptr, __WALL | WNOHANG) : 0;
          if (result == helper.host || (result < 0 && errno == ECHILD)) {
            remove_helper(link);
            continue;
          }
          running = true;
        }
        link = &helper.next;
      }
    }
    if (g_self == 0)
      for (int i = 0; i < kStrays; ++i) {
        if (!g->strays[i]) continue;
        if (collect) strays[nstrays++] = {i, g->strays[i]};
        else running = true;  // another thread is collecting: look again
      }
    for (int k = 1; k < kMaxProcs; ++k) {
      Proc& p = g->procs[k];
      if (p.cleanup_pending) {
        if (g_self == 0 || g->procs[0].exited) {
          retired[nretired++] = {k, p.task, p.pid};
          retired_wakes.add_watchers(p);
        }
        continue;
      }
      if (!p.used) continue;
      // An observer can confirm death before the guest consumes its wait
      // status. Teardown is independent of that later wait.
      if (g_self == 0 && p.exited && !p.task_gone && p.parent_slot != 0 && p.host_pid > 0) {
        retired[nretired++] = {k, p.task, p.pid};
        retired_wakes.add_watchers(p);
      }
      // One pass even in launchd. A reused slot no longer names the original parent.
      if (g_self == 0 && p.parent_slot != 0) {
        const Proc& parent = g->procs[p.parent_slot];
        if (!parent.used || parent.pid != p.ppid || parent.exited) {
          if (p.host_pid <= 0) {
            // The parent died between reserving this slot and publishing a host child.
            // Retire it; a real child that arrives later fails its claim (see above).
            p.exited = true;
            retire(p);
            retired[nretired++] = {k, p.task, p.pid};
            retired_wakes.add_watchers(p);
            continue;
          }
          // No caller survives to resume an uncommitted suspended
          // image or enforce its deadline. A committed suspension belongs
          // to the guest, even if its original parent is gone.
          if (p.spawn_pending && p.suspended_spawn && !p.exited) {
            ::kill(p.host_pid, SIGKILL);
            if (exiting) *exiting = true;
          }
          p.ppid = self().pid;
          p.parent_slot = 0;
          p.auto_collect = true;
          p.spawn_pending = false;
        }
      }
      if ((p.exited && p.task_gone && !p.auto_collect) || p.ppid != self().pid) continue;
      if (p.spawn_pending || p.host_pid <= 0) {
        running = true;  // keep polling while the spawning thread owns publication/reaping
        continue;
      }
      if (exiting && (p.exit_reported || p.killed)) *exiting = true;
      has_adopted |= p.auto_collect;
      kids[n++] = {k, p.host_pid, p.pid, p.auto_collect && !g->subreaper && g_self == 0};
    }
  }
  for (int i = 0; i < nretired; ++i) finish_cleanup(retired[i].slot, retired[i].task, retired[i].pid);
  if (nretired) {
    {
      shm::Hold h(g->lock);
      retired_wakes.bump();
    }
    retired_wakes.send();
  }
  bool freed = false;
  for (int i = 0; i < nstrays; ++i) {
    // Only this exact pid, never a wildcard: unpublished guest children keep their status.
    siginfo_t si{};
    int r;
    do r = waitid(P_PID, static_cast<id_t>(strays[i].host), &si, WEXITED | WNOHANG);
    while (r != 0 && errno == EINTR);
    if (r == 0 && si.si_pid == 0) {  // recorded, not yet exited: look again soon
      running = true;
      if (exiting) *exiting = true;
      continue;
    }
    if (r != 0 && errno != ECHILD) {  // keep the record and try again on the next pass
      logf("ikernel: stray host child %d: waitid errno %d", strays[i].host, errno);
      running = true;
      continue;
    }
    // Collected now, or (ECHILD) nothing is left to collect: only then free the record.
    shm::Hold h(g->lock);
    if (g->strays[strays[i].idx] == strays[i].host) g->strays[strays[i].idx] = 0;
    freed = true;
  }
  if (collect) collecting.store(false, std::memory_order_release);
  // A rejected child may be waiting for a free record (on the table's word, which every
  // process event bumps, so this wakes no process watcher but pid 1's).
  if (freed) shm::wake_all(&g->events);
  // Probe once for a group of live children without consuming any status.
  // Adoption and cleanup above must still run. Adopted children can require
  // an exact ECHILD check even when no new exit is observable.
  if (n > 1 && !has_adopted) {
    siginfo_t any{};
    if (waitid(P_ALL, 0, &any, WEXITED | WNOHANG | WNOWAIT) == 0 && !any.si_pid) {
      running = true;
      n = 0;
    }
  }
  for (int i = 0; i < n; ++i) {
    siginfo_t si{};
    // First observe death without consuming any status owned by guest wait4.
    int result = waitid(P_PID, static_cast<id_t>(kids[i].host), &si, WEXITED | WNOHANG | WNOWAIT);
    // If the host refused subreaper mode, Linux reaps adopted children elsewhere.
    bool gone = result < 0 && errno == ECHILD && kids[i].detached &&
                ::kill(kids[i].host, 0) < 0 && errno == ESRCH;
    if (result < 0 && errno == ECHILD && g_self == 0 && !gone) {
      // The former parent may have consumed the host status just before
      // dying. Only a previously confirmed exit permits this recovery.
      shm::Hold h(g->lock);
      const Proc& p = g->procs[kids[i].slot];
      gone = p.used && p.pid == kids[i].pid && p.auto_collect && p.exited;
    }
    if (!gone && (result != 0 || si.si_pid == 0)) {
      running = true;
      continue;
    }
    int task = -1;
    int32_t dead_pid = -1;
    bool newly_exited = false, posted = false;
    Wakes w;
    {
      shm::Hold h(g->lock);
      Proc& p = g->procs[kids[i].slot];
      if (!p.used || p.spawn_pending || p.pid != kids[i].pid || p.host_pid != kids[i].host) continue;
      // A host kill can interrupt on_exit between exit_ready and quiescing readers.
      p.readers_stopped = true;
      if (!p.exited) {
        // It ended without saying so: by a signal of the host's (the guest's own faults and
        // exits are reported by the process itself). One a guest sent (sigkill_from) names its
        // sender; jetsam's said so as it shed it; any other is Android's or unknown.
        const bool signaled = si.si_code != CLD_EXITED;
        if (!p.exit_reported && !p.auto_collect) {
          if (signaled && p.killed_by > 0) {
            const Proc* sender = by_pid(p.killed_by);
            logf("ikernel: pid %d (%s, host %d) ended by pid %d (%s): signal %d", p.pid, p.path,
                 kids[i].host, p.killed_by, sender ? sender->comm : "gone", si.si_status);
          } else if (!(signaled && p.killed_by == kKilledByJetsam)) {
            logf("ikernel: pid %d (%s, host %d) ended without notice: %s %d", p.pid, p.path, kids[i].host,
                 signaled ? "host signal" : "exit status", si.si_status);
          }
        }
        // A guest abort reports SIGABRT before the host calls _exit(134).
        // Only a real host signal supersedes an already reported guest status.
        if (!gone && si.si_code != CLD_EXITED)
          p.status = linux_signal_to_darwin(si.si_status) & 0x7f;
        else if (!p.exit_reported)
          p.status = (si.si_status & 0xff) << 8;
        p.exited = true;
        if (!p.auto_collect) __atomic_store_n(&self().child_exited, 1, __ATOMIC_RELEASE);
        newly_exited = true;
      }
      if (p.auto_collect) {
        // No guest wait owns this status. Collect this exact host child before
        // freeing the slot, even if its former parent already observed the exit.
        if (!gone && waitpid(p.host_pid, nullptr, WNOHANG) != p.host_pid) {
          running = true;
          continue;
        }
        retire(p);
        newly_exited = true;
      }
      if (!p.auto_collect && !p.sigchld_posted) {
        p.sigchld_posted = true;
        posted = true;
      }
      if (!p.task_gone || p.cleanup_pending) { task = p.task; dead_pid = p.pid; }
      if (newly_exited) {
        w.add_watchers(p);  // their EVFILT_PROC knotes see it exited
        w.bump();
      }
    }
    if (task >= 0) finish_cleanup(kids[i].slot, task, dead_pid);
    if (posted) post_signal(self_pid(), 20 /*SIGCHLD*/);
    if (newly_exited) {
      torch::release_process(kids[i].host);
      shm::wake_all(&self().child_events);
      w.send();
    }
  }
  if (self().pid == 1) shed_under_pressure();
  return running;
}

namespace {
void* reap_children(void*) {
  auto* word = &self().child_events;
  constexpr int64_t kIdleNs = 1000000000;
  int64_t retry = 1000000;
  for (;;) {
    uint32_t seq = word->load(std::memory_order_acquire);
    bool exiting = false;
    bool children = poll_children(&exiting);
    // on_exit may run just before waitid can see the status. Retry briefly
    // then back off to the normal one-second check for silent host deaths.
    shm::wait(word, seq, !children ? -1 : exiting ? retry : kIdleNs);
    retry = exiting && children ? std::min(retry * 2, kIdleNs) : 1000000;
  }
  return nullptr;
}

// Ensure an observer exists before reserving a slot or creating a host child.
// A concurrent caller must not proceed until thread creation actually succeeds.
int start_reaper() {
  for (;;) {
    uint32_t state = g_reaper.load(std::memory_order_acquire);
    if (state == kStarted) return 0;
    if (state == kStarting) {
      shm::wait(&g_reaper, kStarting, -1);
      continue;
    }
    if (!g_reaper.compare_exchange_strong(state, kStarting)) continue;
    pthread_t th;
    int err = create_host_thread(&th, nullptr, reap_children, nullptr);
    if (!err) pthread_detach(th);
    g_reaper.store(err ? kIdle : kStarted, std::memory_order_release);
    shm::futex_wake_all(&g_reaper);
    return err ? d::err(err) : 0;
  }
}

// The spawning thread owns this reservation until publication or abandonment.
// Never replace the startup deadline with a blocking wait for a stalled host.
int await_spawn_milestone(Proc& child, pid_t host, std::atomic<uint32_t>& state_word,
                          const int32_t& error_field, int default_error,
                          std::chrono::steady_clock::time_point deadline) {
  using namespace std::chrono;
  int error = default_error;
  for (;;) {
    uint32_t state = state_word.load(std::memory_order_acquire);
    if (state == 1) return 0;
    if (state == 2) {
      if (error_field) error = error_field;
      break;
    }
    siginfo_t si{};
    int wr = waitid(P_PID, static_cast<id_t>(host), &si, WEXITED | WNOHANG | WNOWAIT);
    bool dead = (wr == 0 && si.si_pid) || (wr < 0 && errno == ECHILD);
    auto remaining = duration_cast<nanoseconds>(deadline - steady_clock::now());
    if (dead || remaining <= nanoseconds::zero()) {
      // Publication can race both waitid and the last deadline check.
      if (state_word.load(std::memory_order_acquire) != 0) continue;
      if (dead) break;
      error = d::ETIMEDOUT_;
      ::kill(host, SIGKILL);
      break;
    }
    shm::wait(&state_word, 0, std::min(remaining, nanoseconds(milliseconds(50))).count());
  }
  {
    shm::Hold h(g->lock);
    child.auto_collect = true;
    child.spawn_pending = false;
  }
  shm::wake_all(&self().child_events);
  return error;
}

// Wait for a POSIX_SPAWN_SETSID child to complete session setup, file actions, and signal
// attributes before returning to the parent, so getsid(child)/getpgid(child)/kill(-child, ...)
// observe the new session and signal state immediately, matching XNU (bsd/kern/kern_exec.c).
int await_setsid(Proc& child, pid_t host, std::chrono::steady_clock::time_point deadline) {
  return await_spawn_milestone(child, host, child.setsid_state, child.setsid_err, d::EPERM_,
                               deadline);
}

int await_suspended_image(Proc& child, pid_t host, std::chrono::steady_clock::time_point deadline) {
  return await_spawn_milestone(child, host, child.spawn_state, child.spawn_err, d::err(ENOEXEC),
                               deadline);
}
}  // namespace

namespace {

// Whether two spellings (/var or /private/var, a trailing slash) name the same container.
bool same_container(const char* a, const char* b) {
  char x[sandbox::kMaxSubjectLen], y[sandbox::kMaxSubjectLen];
  return sandbox::normalize_guest_path(a, x, sizeof x) && sandbox::normalize_guest_path(b, y, sizeof y) &&
         strcmp(x, y) == 0;
}

// Whether a container token path names a process's own Data container (rather than a Bundle or
// Shared/AppGroup/SystemGroup container looked up on another bundle's behalf).
bool is_data_container_path(const char* path) {
  char norm[sandbox::kMaxSubjectLen];
  if (!sandbox::normalize_guest_path(path, norm, sizeof norm)) return false;
  auto has_class_and_id = [&](const char* prefix, size_t plen) {
    if (strncmp(norm, prefix, plen) != 0) return false;
    const char* cls = norm + plen;
    const char* slash = strchr(cls, '/');
    return slash && slash > cls && slash[1] != '\0';
  };
  if (has_class_and_id("/private/var/mobile/Containers/Data/", 36)) return true;
  if (has_class_and_id("/private/var/containers/Data/", 29)) return true;
  char mac_root[sandbox::kMaxPathLen];
  return sandbox::extract_app_container_root(norm, mac_root, sizeof mac_root);
}

}  // namespace

// posix_spawn(pid_t* pid, const char* path, struct _posix_spawn_args_desc* adesc,
//             char** argv, char** envp)
trap::Sys posix_spawn(trap::Ctx& c, const uint64_t* a) {
  char gpath[1024];
  if (int e = copy_in_spawn_path(a[1], gpath)) return trap::Sys::fail(e);
  char hpath[path::kMax], canonical[path::kMax], effective_cwd[path::kMax] = {};
  // Copy the first 14 words (112 bytes) of struct _posix_spawn_args_desc, through
  // posix_cred_info_size (+96) and posix_cred_info (+104), keeping compatibility with
  // callers passing pre-conclave descriptors while Darwin 27 libSystem passes 144 bytes.
  uint64_t desc[14] = {};
  uint64_t attr = 0, fa_size = 0, fa = 0, pa = 0;
  short flags = 0;
  uint32_t sigdefault = 0;
  uint32_t sigmask = 0;
  int32_t spawn_pgroup = 0;
  uint32_t spawn_proc_type = 0;
  uint16_t spawn_jetsam_flags = 0;
  int32_t spawn_jetsam_priority = 0;
  idroid::cred::SpawnPosixCred spawn_pcred;
  bool have_pcred = false;
  uint32_t persona[4] = {};
  bool have_persona = false;
  std::vector<uint8_t> fa_actions;
  if (a[2]) {
    if (!trap::copy_in(desc, a[2], sizeof desc)) return trap::Sys::fail(d::EFAULT_);
    const uint64_t attr_size = desc[0];
    attr = desc[1];
    fa_size = desc[2];
    fa = desc[3];
    pa = desc[5];
    uint8_t attr_buf[16] = {};
    if (int e = read_spawn_attr(attr, attr_size, attr_buf, spawn_proc_type, &spawn_jetsam_flags,
                                &spawn_jetsam_priority))
      return trap::Sys::fail(e);
    if (attr_size != 0) {
      // Darwin _posix_spawnattr: psa_flags (+0), psa_sigdefault (+4), psa_sigmask (+8), psa_pgroup (+12).
      memcpy(&flags, attr_buf, 2);
      memcpy(&sigdefault, attr_buf + 4, 4);
      memcpy(&sigmask, attr_buf + 8, 4);
      memcpy(&spawn_pgroup, attr_buf + 12, 4);
    }
    // Match XNU bsd/kern/kern_exec.c: copy and validate file_actions before checking
    // posix_cred_info so invalid file_actions (EFAULT/EINVAL) are not masked by EPERM/ERANGE.
    if (int e = copy_spawn_file_actions(fa, fa_size, &fa_actions)) return trap::Sys::fail(e);
    if (desc[12] != 0 && desc[13] != 0) {
      if (desc[12] != sizeof(idroid::cred::SpawnPosixCred)) return trap::Sys::fail(d::ERANGE_);
      bool caller_root = false;
      {
        shm::Hold h(g->lock);
        caller_root = cred().euid == 0;
      }
      if (int e = read_spawn_posix_cred(desc[13], desc[12], caller_root, &spawn_pcred, &have_pcred))
        return trap::Sys::fail(e);
      // XNU bsd/kern/kern_exec.c: posix_cred_info is only adopted when attr_size != 0
      // (ip_px_sa != NULL), and POSIX_SPAWN_SETEXEC with posix_cred_info fails with ENOTSUP.
      if (attr_size == 0) {
        have_pcred = false;
      } else if (flags & 0x40) {
        return trap::Sys::fail(d::ENOTSUP_);
      } else if (have_pcred) {
        ILOG(kLoad, "posix_spawn %s: posix_cred flags %#x uid %u gid %u ngroups %u", gpath,
             spawn_pcred.flags, spawn_pcred.uid, spawn_pcred.gid, spawn_pcred.ngroups);
      }
    }
    if (desc[10] >= 16 && desc[11]) {
      // _posix_spawn_persona_info: id, flags, uid, gid, ...
      if (!trap::copy_in(persona, desc[11], sizeof persona)) return trap::Sys::fail(d::EFAULT_);
      // As on XNU, an exec in place takes none: a process keeps the persona it was spawned with,
      // and self_persona() reads it without a lock.
      if (flags & 0x40) return trap::Sys::fail(d::ENOTSUP_);
      have_persona = true;
      ILOG(kLoad, "posix_spawn %s: persona id %u flags %#x uid %u gid %u", gpath, persona[0], persona[1],
           persona[2], persona[3]);
    }
  }
  bool resolved = false;
  if (!may_fork()) {
    // Asked before the program is looked for, as XNU makes the process first. With SETEXEC
    // (psa_flags, as below) no process is made.
    if (!(flags & 0x40)) {
      // With the package manager enabled, a container app such as a terminal may
      // posix_spawn a jailbreak binary under /var/jb (NewTerm's shell lives
      // there, and without this it surfaces as "Exec format error").
      // fork() itself stays denied for container apps, as apps probe for
      // that failure.
      bool jb_spawn = false;
      if (g_packages_enabled) {
        const int spawn_err =
            resolve_spawn_path_actions(gpath, fa_actions, hpath, canonical, effective_cwd);
        if (spawn_err == 0) {
          resolved = true;
          jb_spawn = is_bootstrap_tool(canonical);
        } else if (gpath[0] == '/') {
          // Keep file-action errors for eligible absolute bootstrap targets rather than masking them as EPERM.
          char jb_host[path::kMax], jb_canon[path::kMax];
          if (path::resolve(gpath, true, jb_host, jb_canon) == 0 && is_bootstrap_tool(jb_canon))
            return trap::Sys::fail(spawn_err);
        }
      }
      if (!jb_spawn) return trap::Sys::fail(d::EPERM_);
    }
  }
  if (!resolved) {
    if (int e = resolve_spawn_path_actions(gpath, fa_actions, hpath, canonical, effective_cwd))
      return trap::Sys::fail(e);
  }
  if (access(hpath, X_OK) != 0) return trap::Sys::fail(d::err(errno));
  if (int e = validate_exec_image(canonical, effective_cwd[0] ? effective_cwd : nullptr))
    return trap::Sys::fail(e);

  uint64_t spawn_coal[2] = {};
  bool spawn_sandbox = false;
  char spawn_container[512] = {};
  if (a[2]) {
    if (desc[8] >= 48 && desc[9]) {
      // _posix_spawn_coalition_info: two 24-byte entries (resource, jetsam), psci_id at +0.
      uint8_t ci[48];
      if (!trap::copy_in(ci, desc[9], sizeof ci)) return trap::Sys::fail(d::EFAULT_);
      memcpy(&spawn_coal[0], ci, 8);
      memcpy(&spawn_coal[1], ci + 24, 8);
    }
    if (desc[6] >= 8 && desc[7] && !identity::mac()) {
      // _posix_spawn_mac_policy_extensions: {alloc, count, {policy name[128], data, length}...}.
      // Data for the "Sandbox" policy is sandbox_spawnattrs_t: container length at +0x0c and
      // null-terminated container path at +0x50 (_sandbox_spawnattrs_setcontainer).
      // On macOS, Seatbelt profiles live as .sb files compiled in user space (secinitd /
      // libsandbox) rather than built-in kernel profiles applied at exec; skipping
      // sandbox_spawnattrs_t lets secinitd + user containermanagerd assign the user's
      // container and apply App Sandbox after exec.
      int32_t count = 0;
      if (!trap::copy_in(&count, desc[7] + 4, 4)) return trap::Sys::fail(d::EFAULT_);
      for (int32_t i = 0; i < count && 8 + static_cast<uint64_t>(i + 1) * 144ull <= desc[6]; ++i) {
        uint8_t ent[144];
        if (!trap::copy_in(ent, desc[7] + 8 + static_cast<uint64_t>(i) * 144ull, sizeof ent))
          return trap::Sys::fail(d::EFAULT_);
        if (!strncmp(reinterpret_cast<const char*>(ent), "Sandbox", 128)) {
          spawn_sandbox = true;
          uint64_t sdata = 0, slen = 0;
          memcpy(&sdata, ent + 128, 8);
          memcpy(&slen, ent + 136, 8);
          if (sdata && slen > 0x50) {
            uint32_t clen = 0;
            if (!trap::copy_in(&clen, sdata + 0x0c, 4)) return trap::Sys::fail(d::EFAULT_);
            if (clen > 0 && clen < sizeof(spawn_container) && 0x50ull + clen <= slen) {
              if (!trap::copy_in(spawn_container, sdata + 0x50, clen))
                return trap::Sys::fail(d::EFAULT_);
              spawn_container[clen] = 0;
            } else {
              char first = 0;
              if (!trap::copy_in(&first, sdata + 0x50, 1)) return trap::Sys::fail(d::EFAULT_);
              if (first == '/') {
                uint64_t maxn = slen - 0x50;
                if (maxn >= sizeof(spawn_container)) maxn = sizeof(spawn_container) - 1;
                size_t got = 0;
                while (got < static_cast<size_t>(maxn)) {
                  const size_t chunk = std::min<size_t>(static_cast<size_t>(maxn) - got,
                                                        4096 - ((sdata + 0x50 + got) & 4095));
                  if (!trap::copy_in(spawn_container + got, sdata + 0x50 + got, chunk))
                    return trap::Sys::fail(d::EFAULT_);
                  if (void* nul = memchr(spawn_container + got, 0, chunk)) {
                    got = static_cast<size_t>(static_cast<char*>(nul) - spawn_container);
                    break;
                  }
                  got += chunk;
                }
                spawn_container[got] = 0;
              }
            }
          }
        }
      }
    }
  }
  struct SpawnPortAction {
    int type;
    uint32_t port;
    int which;
  };
  std::vector<SpawnPortAction> staged_pa;
  if (pa) {
    int count = 0;
    if (!trap::copy_in(&count, pa + 4, 4)) return trap::Sys::fail(d::EFAULT_);
    if (count < 0) return trap::Sys::fail(d::EINVAL_);
    const int n = std::min(count, 4096);  // a job with many services has hundreds (watch ports)
    if (n > 0) {
      std::vector<uint8_t> raw(static_cast<size_t>(n) * 24);
      if (!trap::copy_in(raw.data(), pa + 8, raw.size())) return trap::Sys::fail(d::EFAULT_);
      staged_pa.reserve(static_cast<size_t>(n));
      for (int i = 0; i < n; ++i) {
        const uint8_t* act = raw.data() + static_cast<size_t>(i) * 24;
        SpawnPortAction spa{};
        memcpy(&spa.type, act, 4);
        memcpy(&spa.port, act + 8, 4);
        memcpy(&spa.which, act + 20, 4);
        staged_pa.push_back(spa);
      }
    }
  }
  StringList argv;
  if (int e = copy_in_strings(a[3], &argv.data)) return trap::Sys::fail(e);
  const char* spawn_path = canonical;
  const char* added[20];
  const int nadded = guest_env(spawn_path, added);
  StringList envp;
  if (int e = copy_in_strings(a[4], &envp.data, added, nadded)) return trap::Sys::fail(e);
  const bool setexec = (flags & 0x40) != 0;        // POSIX_SPAWN_SETEXEC (XNU bsd/sys/spawn.h)
  const bool want_setsid = (flags & 0x400) != 0;   // POSIX_SPAWN_SETSID (XNU bsd/sys/spawn.h)
  const bool want_setpgroup = (flags & 0x02) != 0; // POSIX_SPAWN_SETPGROUP (XNU bsd/sys/spawn.h)
  if (!setexec && want_setpgroup) {
    if (spawn_pgroup < 0) return trap::Sys::fail(d::EINVAL_);
    // XNU (bsd/kern/kern_exec.c) applies POSIX_SPAWN_SETPGROUP before POSIX_SPAWN_SETSID:
    // pgroup == 0 makes the new child a process-group leader, so setsid_internal() always
    // fails with EPERM.
    if (want_setsid && spawn_pgroup == 0) return trap::Sys::fail(d::EPERM_);
    if (spawn_pgroup > 0) {
      shm::Hold h(g->lock);
      int32_t self_sid = self().sid ? self().sid : kProcessGroup;
      bool found = false;
      for (const auto& p : g->procs) {
        if (p.used && !p.exited && p.pgid == spawn_pgroup &&
            (p.sid ? p.sid : kProcessGroup) == self_sid && p.host_pgid > 0) {
          found = true;
          break;
        }
      }
      if (!found) {
        Proc* leader = by_pid(spawn_pgroup);
        if (leader && !leader->exited &&
            (leader->sid ? leader->sid : kProcessGroup) == self_sid && leader->host_pid > 0)
          found = true;
      }
      if (!found) return trap::Sys::fail(d::EPERM_);
    }
  }
  if (setexec && !trap::begin_open_exec()) return trap::Sys::fail(d::EBUSY_);
  if (setexec && (want_setpgroup || want_setsid)) {
    // XNU (bsd/kern/kern_exec.c) ends the process with SIGKILL when SETEXEC cannot apply
    // SETPGROUP or SETSID (tests/abi/spawn_group.c, tests/abi/spawn_setsid.c). Check before
    // changing credentials, ports or files, and never enter the new image.
    bool was_pgroup_leader = false;
    if (want_setsid) {
      shm::Hold h(g->lock);
      was_pgroup_leader = self().pid != 1 && self().pgid == self().pid;
    }
    if (want_setpgroup && proc::setpgid(0, spawn_pgroup).err) trap::guest_crashed(SIGKILL);
    if (want_setsid && (was_pgroup_leader || proc::setsid().err)) trap::guest_crashed(SIGKILL);
  }
  if (!setexec) {
    if (int err = start_reaper()) return trap::Sys::fail(err);
  }
  bool container_from_env = false;
  if (!spawn_container[0] && envp) {
    // Fallback when launchd/runningboardd passes the app's Data container via
    // CFFIXED_USER_HOME or HOME without sandbox_spawnattrs_setcontainer.
    auto is_container_home = [](const char* v) {
      return strncmp(v, "/private/var/mobile/Containers/Data/", 36) == 0 ||
             strncmp(v, "/var/mobile/Containers/Data/", 28) == 0 ||
             strncmp(v, "/private/var/containers/Data/", 29) == 0;
    };
    const char* found = nullptr;
    for (char** s = envp; *s; ++s) {
      if (strncmp(*s, "CFFIXED_USER_HOME=", 18) == 0 && is_container_home(*s + 18)) {
        found = *s + 18;
        break;
      }
      if (!found && strncmp(*s, "HOME=", 5) == 0 && is_container_home(*s + 5)) found = *s + 5;
    }
    if (found) {
      snprintf(spawn_container, sizeof spawn_container, "%s", found);
      // The parent's own container handed on in the environment is not a guess.
      shm::Hold ch(self().container_lock);
      container_from_env = self().container_from_env || !same_container(self().container, found);
    }
  }

  int32_t pid;
  int slot;   // the child's task
  int pslot;  // its process table slot
  Cred spawn_parent_cred{};
  Wakes fork_wakes;
  if (setexec) {
    pid = self().pid;
    slot = self().task;
    pslot = g_self;
    if (spawn_sandbox) self().sandboxed = true;
    if (spawn_container[0]) {
      shm::Hold h(g->lock);
      shm::Hold ch(self().container_lock);
      snprintf(self().container, sizeof self().container, "%s", spawn_container);
      self().container_from_env = container_from_env;
      self().has_container.store(true, std::memory_order_release);
    }
    if (spawn_jetsam_flags || spawn_proc_type == 0x0700) {
      const int64_t now_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                 std::chrono::steady_clock::now().time_since_epoch())
                                 .count();
      shm::Hold h(g->lock);
      self().memstat.apply_spawn(spawn_jetsam_flags, spawn_jetsam_priority, spawn_proc_type,
                                 self().dirty, now_ns);
    }
  } else {
    if (guest_sigchld_autoreap()) reap_auto_reaped_children();
    shm::Hold h(g->lock);
    if (have_pcred) {
      spawn_parent_cred = cred();
      if (spawn_parent_cred.euid != 0) return trap::Sys::fail(d::EPERM_);
    }
    pslot = -1;
    for (int k = 0; k < kMaxProcs; ++k)
      if (!g->procs[k].used && !g->procs[k].cleanup_pending) { pslot = k; break; }
    if (pslot < 0) return trap::Sys::fail(d::EAGAIN_);
    pid = g->next_pid++;
    slot = ipc::task_create_for_spawn(pid, self().task);
    if (slot < 0) return trap::Sys::fail(d::EAGAIN_);
    Proc& p = g->procs[pslot];
    memset(static_cast<void*>(&p), 0, sizeof p);
    p.used = true;
    p.pid = pid;
    p.ppid = self().pid;
    p.parent_slot = g_self;
    p.pgid = self().pgid ? self().pgid : kProcessGroup;
    p.sid = self().sid ? self().sid : kProcessGroup;
    p.host_pgid = self().host_pgid;
    p.cred = self().cred;
    p.persona = self().persona;
    p.asid = self().asid ? self().asid : 100000;
    p.coalition_id[0] = spawn_coal[0] ? spawn_coal[0] : (self().coalition_id[0] ? self().coalition_id[0] : 1);
    p.coalition_id[1] = spawn_coal[1] ? spawn_coal[1] : (self().coalition_id[1] ? self().coalition_id[1] : 2);
    p.start_abstime = commpage::absolute_time();
    const char* cur_cwd = path::cwd();
    snprintf(p.cwd, sizeof p.cwd, "%s", (cur_cwd && cur_cwd[0]) ? cur_cwd : "/");
    p.sandboxed = self().sandboxed || spawn_sandbox;
    if (spawn_container[0]) {
      snprintf(p.container, sizeof p.container, "%s", spawn_container);
      p.container_from_env = container_from_env;
    } else {
      shm::Hold ch(self().container_lock);
      memcpy(p.container, self().container, sizeof p.container);
      p.container_from_env = self().container_from_env;
    }
    p.has_container.store(p.container[0] != '\0', std::memory_order_release);
    // Match XNU (bsd/kern/kern_exec.c): adopt posix_cred_info before persona_info so
    // persona UID/GID overrides take precedence when both are supplied.
    if (have_pcred) adopt_posix_cred(p.cred, spawn_pcred);
    if (have_persona) adopt_persona(p, persona);
    reset_watch_slot(pslot);
    self().forks++;
    fork_wakes.add_watchers(self());  // NOTE_FORK for the processes that follow this one
    fork_wakes.bump();
    p.task = slot;
    p.suspend_count = (flags & 0x80) ? 1 : 0;  // POSIX_SPAWN_START_SUSPENDED
    p.suspended_spawn = (flags & 0x80) != 0;
    p.setsid_spawn = want_setsid;
    p.spawn_pending = p.suspended_spawn || want_setpgroup || want_setsid;
    const int64_t spawn_now_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                     std::chrono::steady_clock::now().time_since_epoch())
                                     .count();
    p.memstat.apply_spawn(spawn_jetsam_flags, spawn_jetsam_priority, spawn_proc_type, p.dirty,
                          spawn_now_ns);
    snprintf(p.path, sizeof p.path, "%s", spawn_path);
    set_comm(p, spawn_path);
  }
  fork_wakes.send();
  if (!setexec) ipc::set_task_comm(slot, spawn_path);

  // Port actions: special ports for the child (TASK_BOOTSTRAP_PORT, ...).
  for (const auto& spa : staged_pa) {
    ILOG(kLoad, "posix_spawn %s: port action type %d port %#x which %d", gpath, spa.type, spa.port, spa.which);
    if (spa.type == 0) ipc::special_port_set(slot, spa.which, spa.port);          // PSPA_SPECIAL
    else if (spa.type == 2) {                                                      // PSPA_AU_SESSION
      uint64_t asid = 0;
      shm::Hold h(g->lock);
      if (ipc::kobject_of(spa.port, &asid) == mig::Kobj::kAuditSession && asid)
        g->procs[pslot].asid = static_cast<int32_t>(asid);
    } else if (spa.type == 4) ipc::registered_set(slot, spa.which, spa.port);     // PSPA_REGISTERED_PORTS
    else ILOG(kMissing, "posix_spawn port action type %d", spa.type);
  }
  std::vector<SpawnPortAction>().swap(staged_pa);

  auto finish = [&](trap::Sys result) { return result; };
  pid_t host = setexec ? 0 : fork_guest();
  if (host < 0) {
    int e = errno;
    discard_child(pslot, slot, pid);
    return finish(trap::Sys::fail(d::err(e)));
  }
  if (host > 0) {
    Wakes published;
    {
      shm::Hold h(g->lock);
      Proc& p = g->procs[pslot];
      if (p.used && p.pid == pid) {
        p.host_pid = host;
        kevent::watch_processes();
        published.add_watchers(p);
        published.bump();
      }
    }
    // Notify kevent watchers of publication (the child's, and pid 1's as for every event).
    // The parent's child observer has a separate wake below, after process group setup.
    published.send();
    Proc& child = g->procs[pslot];
    const auto startup_deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    if (want_setsid) {
      if (int error = await_setsid(child, host, startup_deadline))
        return finish(trap::Sys::fail(error));
    } else if (want_setpgroup) {
      trap::Sys pr = proc::setpgid(pid, spawn_pgroup);
      if (pr.err) {
        int32_t want_pgid = spawn_pgroup ? spawn_pgroup : pid;
        if (proc::pgid_of(pid) != want_pgid) {
          ::kill(host, SIGKILL);
          {
            shm::Hold h(g->lock);
            child.auto_collect = true;
            child.spawn_pending = false;
          }
          shm::wake_all(&self().child_events);
          return finish(pr);
        }
      }
    }
    if (flags & 0x80) {
      if (int error = await_suspended_image(child, host, startup_deadline))
        return finish(trap::Sys::fail(error));
    }
    if ((flags & 0x80) || want_setpgroup || want_setsid) {
      shm::Hold h(g->lock);
      child.spawn_pending = false;
    }
    shm::wake_all(&self().child_events);
    // XNU spawns the child and ignores a failed pid copyout rather than faulting or failing after launch.
    if (a[0]) (void)trap::copy_out(a[0], &pid, 4);
    ILOG(kTrap, "  posix_spawn %s -> pid %d (host %d, task %d)", gpath, pid, host, slot);
    return finish(trap::Sys::ok());
  }

  // Child (or exec in place).
  if (!setexec) {
    g_self = pslot;
    g_task_hold = &self().hold;
    claim_reservation_or_exit(pslot, pid);
    ipc::become_task(slot);
    threads::reset_after_fork();
    g_ending.store(0, std::memory_order_relaxed);  // (another thread of the parent's may have begun to end it)
    kevent::reset_after_fork();
    gpu::reset_after_fork();
    iosurface::reset_after_fork();
    sysv_shm::reset_after_fork();
    iokit::reset_after_fork();
    trap::reset_sync_after_fork();
    guest_signals_on_fork(current_thread());
    trap::necp_reset(trap::NecpReset::Spawn);
    if (trap::reconcile_exec_fds_after_fork) trap::reconcile_exec_fds_after_fork();
    // XNU runs exec_handle_file_actions under the parent's credentials before adopting
    // posix_cred_info. Assume the parent's credentials on this thread while file actions
    // run (keeping self().cred already published with the adopted credentials, and preserving
    // macOS SIP checks in sandbox::host_path_denied).
    if (have_pcred) set_assumed_identity(spawn_parent_cred);
  } else {
    stay_if_ending();
    threads::kill_others();
    trap::reset_sync_after_fork();
    gpu::reset_after_fork();
    iokit::forget_credentials();
    // Collapse any per-thread __pthread_chdir into the process cwd before PSFA_CHDIR runs.
    path::fork_child();
    set_cwd(path::process_cwd());
  }
  // File actions (copied and validated in the parent before fork/exec).
  bool keep[1025] = {};
  std::vector<int> keep_high;
  const size_t fa_count = fa_actions.size() / 1040;
  for (size_t i = 0; i < fa_count; ++i) {
    const uint8_t* act = fa_actions.data() + i * 1040;
    int type, fd;
    memcpy(&type, act, 4);
    memcpy(&fd, act + 4, 4);
    if (type >= 0 && type <= 3 &&
        (fileport::is_endpoint(fd) || is_image_fd(fd) || gpu::is_host_pidfd(fd))) continue;
    if (type == 2) {
      int nfd;
      memcpy(&nfd, act + 8, 4);
      if (fileport::is_endpoint(nfd) || is_image_fd(nfd) || gpu::is_host_pidfd(nfd)) continue;
      if (nfd >= 0 && nfd < 1024) keep[nfd] = true;
      else if (nfd >= 1024) keep_high.push_back(nfd);
    } else if (type != 1) {
      if (fd >= 0 && fd < 1024) keep[fd] = true;
      else if (fd >= 1024) keep_high.push_back(fd);
    }
    // POSIX_SPAWN_SETEXEC keeps this process's kevent state (no reset_after_fork): drop
    // the old socket or kqueue association on close or replacement.
    if (type == 1) {
      if (setexec) kevent::fd_gone(fd);
      trap::net_fd_closed(fd);
    }
    switch (type) {
      case 0: {  // OPEN
        int oflag;
        uint16_t mode;
        memcpy(&oflag, act + 8, 4);
        memcpy(&mode, act + 12, 2);
        char hp[path::kMax];
        const char* raw_open = reinterpret_cast<const char*>(act + 14);
        const size_t open_len = strnlen(raw_open, 1024);
        if (open_len < 1024) {
          char gpth[1024];
          memcpy(gpth, raw_open, open_len);
          gpth[open_len] = 0;
          if (path::resolve(gpth, !(oflag & (d::O_NOFOLLOW_ | d::O_SYMLINK_)), hp) == 0) {
            int lflags = d::open_flags_to_linux(oflag, hp);
            if (path::has_nofollow_prefix(gpth)) lflags |= O_NOFOLLOW;
            int nfd = trap::spawn_open(hp, lflags, mode);
            if (nfd >= 0 && nfd != fd) {
              if (trap::replace_guest_slot(nfd, fd, 0) >= 0) {
                if (setexec) kevent::fd_gone(fd);
                trap::net_fd_closed(fd);
                fsevents::forget(fd);
              }
              trap::close_guest_slot(nfd);
            }
          }
        }
        break;
      }
      case 1:  // CLOSE
        fsevents::forget(fd);
        trap::close_guest_slot(fd);
        break;
      case 2: {  // DUP2
        int nfd;
        memcpy(&nfd, act + 8, 4);
        // As on XNU, dup2(fd, fd) leaves CLOEXEC set. INHERIT (case 3)
        // explicitly clears it, as does duplication onto another slot.
        if (trap::replace_guest_slot(fd, nfd, 0) >= 0 && fd != nfd) {
          if (setexec) kevent::fd_duplicated(fd, nfd);
          trap::net_fd_closed(nfd);
          trap::necp_duplicated(fd, nfd);
          fsevents::fd_duplicated(fd, nfd);
        }
        break;
      }
      case 3: { int fl = fcntl(fd, F_GETFD); if (fl >= 0) fcntl(fd, F_SETFD, fl & ~FD_CLOEXEC); break; }
      case 5: {  // CHDIR
        const char* raw_dir = reinterpret_cast<const char*>(act + 8);
        const size_t len = strnlen(raw_dir, 1024);
        if (len > 0 && len < 1024) {
          char dir[1024];
          memcpy(dir, raw_dir, len);
          dir[len] = 0;
          if (path::chdir(dir) == 0) set_cwd(path::process_cwd());
        }
        break;
      }
      default: ILOG(kMissing, "posix_spawn file action %d", type); break;
    }
  }
  // exec_image() does not return, so release the host heap snapshot before entering it.
  std::vector<uint8_t>().swap(fa_actions);
  if (flags & 0x4000) {  // CLOEXEC_DEFAULT: descriptors no action named are closed
    auto close_unlisted = [&](int fd) {
      if (fd < 0 || trap::is_internal_exec_fd(fd)) return;
      if (fd < 1024) {
        if (keep[fd]) return;
      } else {
        for (int kept : keep_high)
          if (kept == fd) return;
      }
      if (setexec) kevent::fd_gone(fd);
      trap::net_fd_closed(fd);
      fsevents::forget(fd);
      trap::close_guest_slot(fd);
    };
    for (int fd = 0; fd < 1024; ++fd) close_unlisted(fd);
    if (DIR* dir = opendir("/proc/self/fd")) {
      int dfd = dirfd(dir);
      std::vector<int> extra;
      while (dirent* ent = readdir(dir)) {
        if (ent->d_name[0] < '0' || ent->d_name[0] > '9') continue;
        int fd = atoi(ent->d_name);
        if (fd >= 1024 && fd != dfd && !trap::is_internal_exec_fd(fd)) extra.push_back(fd);
      }
      closedir(dir);
      for (int fd : extra) close_unlisted(fd);
    }
  }
  if (flags & 0x400) {
    if (!setexec) {
      // Apply SETPGROUP (if also requested) then SETSID after file actions, matching
      // XNU (bsd/kern/kern_exec.c). Publication happens below once requested signal
      // attributes (SETSIGDEF / SETSIGMASK) have also taken effect.
      int err = 0;
      if (want_setpgroup) err = proc::setpgid(0, spawn_pgroup).err;
      if (!err) err = proc::setsid().err;
      if (err) {
        if (have_pcred) clear_assumed_identity();
        {
          shm::Hold h(g->lock);
          self().setsid_err = err;
        }
        self().setsid_state.store(2, std::memory_order_release);
        shm::futex_wake_all(&self().setsid_state);
        on_exit(127 << 8);
        _exit(127);
      }
    }
  } else if (want_setpgroup && !setexec) {
    (void)proc::setpgid(0, spawn_pgroup);  // also set by the parent
  }
  if (have_pcred) clear_assumed_identity();
  if (flags & 0x04) {  // POSIX_SPAWN_SETSIGDEF: reset specified signals to SIG_DFL
    guest_signals_reset_default(sigdefault);
  }
  if (flags & 0x08) {  // POSIX_SPAWN_SETSIGMASK: apply signal mask
    guest_signals_set_mask(current_thread(), sigmask);
  }
  if (want_setsid && !setexec) {
    // Publish SETSID completion only after file actions and requested signal attributes
    // have taken effect so immediate group signalling observes the child's signal state.
    self().setsid_state.store(1, std::memory_order_release);
    shm::futex_wake_all(&self().setsid_state);
  }
  if (setexec) kevent::reset_after_exec();  // retire old queues after file actions
  if (spawn_proc_type) g_proc_type = spawn_proc_type;
  trap::close_exec_pipes();
  trap::necp_reset(trap::NecpReset::Exec);
  exec_image_impl(gpath, gpath, argv, envp, setexec);
}

// fork(): the child is a copy of this process (the host's fork) with only the calling
// thread, as a new task with an empty port space that inherits the special ports.
// Returns the child's pid and 0 to the parent, and (anything, 1) to the child.
trap::Sys fork() {
  if (!may_fork()) return trap::Sys::fail(d::EPERM_);
  if (int err = start_reaper()) return trap::Sys::fail(err);
  if (guest_sigchld_autoreap()) reap_auto_reaped_children();
  int32_t pid;
  int slot, pslot = -1;
  Wakes fork_wakes;
  {
    shm::Hold h(g->lock);
    for (int k = 0; k < kMaxProcs; ++k)
      if (!g->procs[k].used && !g->procs[k].cleanup_pending) { pslot = k; break; }
    if (pslot < 0) return trap::Sys::fail(d::EAGAIN_);
    pid = g->next_pid++;
    slot = ipc::task_create_for_spawn(pid, self().task, /*inherit_vm=*/true);
    if (slot < 0) return trap::Sys::fail(d::EAGAIN_);
    Proc& p = g->procs[pslot];
    memset(static_cast<void*>(&p), 0, sizeof p);
    p.used = true;
    p.pid = pid;
    p.ppid = self().pid;
    p.parent_slot = g_self;
    p.pgid = self().pgid ? self().pgid : kProcessGroup;
    p.sid = self().sid ? self().sid : kProcessGroup;
    p.host_pgid = self().host_pgid;
    p.cred = self().cred;
    p.persona = self().persona;
    p.asid = self().asid ? self().asid : 100000;
    p.coalition_id[0] = self().coalition_id[0] ? self().coalition_id[0] : 1;
    p.coalition_id[1] = self().coalition_id[1] ? self().coalition_id[1] : 2;
    p.start_abstime = commpage::absolute_time();
    const char* cur_cwd = path::cwd();
    snprintf(p.cwd, sizeof p.cwd, "%s", (cur_cwd && cur_cwd[0]) ? cur_cwd : "/");
    p.sandboxed = self().sandboxed;
    p.sandbox_bypass = self().sandbox_bypass;
    {
      shm::Hold ch(self().container_lock);
      memcpy(p.container, self().container, sizeof p.container);
      p.container_from_env = self().container_from_env;
    }
    p.has_container.store(p.container[0] != '\0', std::memory_order_release);
    p.task = slot;
    snprintf(p.path, sizeof p.path, "%s", self().path);
    p.dyld = self().dyld;
    p.image = self().image;  // the same image, and the descriptor on it is inherited
    memcpy(p.comm, self().comm, sizeof p.comm);
    p.argc = self().argc;
    p.args_len = self().args_len;
    memcpy(p.args, self().args, self().args_len);
    reset_watch_slot(pslot);
    self().forks++;
    fork_wakes.add_watchers(self());  // NOTE_FORK for the processes that follow this one
    fork_wakes.bump();
  }
  fork_wakes.send();
  pid_t host = fork_guest(pid);
  if (host < 0) {
    int e = errno;
    discard_child(pslot, slot, pid);
    return trap::Sys::fail(d::err(e));
  }
  if (host > 0) {
    {
      shm::Hold h(g->lock);
      Proc& p = g->procs[pslot];
      if (p.used && p.pid == pid) {
        p.host_pid = host;
        kevent::watch_processes();
      }
    }
    shm::wake_all(&self().child_events);
    ILOG(kTrap, "  fork -> pid %d (host %d, task %d)", pid, host, slot);
    return trap::Sys::ok(static_cast<uint64_t>(pid), 0);
  }
  g_self = pslot;
  g_task_hold = &self().hold;
  claim_reservation_or_exit(pslot, pid);
  ipc::become_task(slot);
  threads::reset_after_fork();
  g_ending.store(0, std::memory_order_relaxed);  // (another thread of the parent's may have begun to end it)
  kevent::reset_after_fork();
  gpu::reset_after_fork();
  iosurface::reset_after_fork();
  sysv_shm::reset_after_fork();
  iokit::reset_after_fork();
  trap::reset_sync_after_fork();
  iosurface::finish_fork_cleanup();
  if (ThreadHost* th = current_thread()) {
    th->host_tid = static_cast<int32_t>(gettid());
    th->thread_port = ipc::kobject_port(mig::Kobj::kThread, 0);
    th->reply_port = 0;
    guest_signals_on_fork(th);
    __atomic_store_n(&th->thread_port_key, ipc::kobject_key(th->thread_port, mig::Kobj::kThread),
                     __ATOMIC_RELEASE);
  }
  trap::necp_reset(trap::NecpReset::Fork);
  if (trap::reconcile_exec_fds_after_fork) trap::reconcile_exec_fds_after_fork();
  return trap::Sys::ok(static_cast<uint64_t>(pid), 1);
}

static void prepare_exec_replace() {
  // Other threads of the old image end with it (exec keeps only the calling thread).
  stay_if_ending();
  threads::kill_others();
  kevent::reset_after_exec();
  gpu::reset_after_fork();
  iosurface::reset_after_fork();
  sysv_shm::reset_after_fork();
  iokit::reset_after_fork();
  trap::reset_sync_after_fork();
  trap::close_exec_pipes();
  trap::necp_reset(trap::NecpReset::Exec);
}

// execve(path, argv, envp)
trap::Sys execve(trap::Ctx& c, const uint64_t* a) {
  char hpath[path::kMax], canonical[path::kMax];
  char invoked[1024];
  if (int e = copy_in_spawn_path(a[0], invoked)) return trap::Sys::fail(e);
  if (int e = path::resolve(invoked, true, hpath, canonical)) return trap::Sys::fail(e);
  if (access(hpath, X_OK) != 0) return trap::Sys::fail(d::err(errno));
  if (int e = validate_exec_image(canonical)) return trap::Sys::fail(e);
  StringList argv;
  if (int e = copy_in_strings(a[1], &argv.data)) return trap::Sys::fail(e);
  const char* added[20];
  const int nadded = guest_env(canonical, added);
  StringList envp;
  if (int e = copy_in_strings(a[2], &envp.data, added, nadded)) return trap::Sys::fail(e);
  if (!trap::begin_open_exec()) return trap::Sys::fail(d::EBUSY_);
  prepare_exec_replace();
  exec_image_impl(canonical, invoked, argv, envp, true);
}

void exec_replace(const char* gpath_in, const char* const* argv) {
  char hpath[path::kMax], canonical[path::kMax];
  if (path::resolve(gpath_in, true, hpath, canonical) != 0) snprintf(canonical, sizeof canonical, "%s", gpath_in);
  const char* env[22];
  int n = 0;
  env[n++] = "PATH=/usr/bin:/bin:/usr/sbin:/sbin";
  n += guest_env(canonical, env + n);
  env[n] = nullptr;
  prepare_exec_replace();
  exec_image_impl(canonical, gpath_in, argv, env, true);
}

// The identity the calling thread has assumed (settid), if any: that of the process whose
// pid is t_assumed_by. A fork's child (another pid) acts as its process again: XNU takes
// the child's credentials from the process, not from the forking thread.
static thread_local int32_t t_assumed_by;  // 0: none
static thread_local Cred t_cred;

static void set_assumed_identity(const Cred& cr) {
  t_cred = cr;
  t_assumed_by = self().pid;
}

static void clear_assumed_identity() { t_assumed_by = 0; }

static bool assumed() { return t_assumed_by && t_assumed_by == self().pid; }

Cred& cred() { return assumed() ? t_cred : self().cred; }

static void write_groups_locked(Cred& cr, const uint32_t* gids, uint32_t n,
                                bool set_egid = false, uint32_t new_egid = 0) {
  uint32_t kept[idroid::cred::kMaxGroups];
  const uint32_t k = idroid::cred::dedup_groups(gids, n, kept);
  const uint32_t seq = cr.groups_seq;
  __atomic_store_n(&cr.groups_seq, seq + 1, __ATOMIC_RELAXED);
  __atomic_thread_fence(__ATOMIC_RELEASE);
  if (set_egid) __atomic_store_n(&cr.egid, new_egid, __ATOMIC_RELAXED);
  for (uint32_t i = 0; i < idroid::cred::kMaxGroups; ++i)
    __atomic_store_n(&cr.groups[i], kept[i], __ATOMIC_RELAXED);
  __atomic_store_n(&cr.ngroups, k, __ATOMIC_RELAXED);
  __atomic_store_n(&cr.groups_seq, seq + 2, __ATOMIC_RELEASE);
}

int set_groups(const uint32_t* gids, uint32_t n) {
  shm::Hold h(g->lock);
  Cred& cr = cred();
  if (cr.euid != 0) return d::EPERM_;
  write_groups_locked(cr, gids, n);
  return 0;
}

void adopt_posix_cred(Cred& cr, const idroid::cred::SpawnPosixCred& info) {
  // Match XNU's spawn_posix_cred_adopt order (bsd/kern/kern_exec.c): GID, GROUPS, then UID.
  // KAUTH_UID_NONE / KAUTH_GID_NONE (kAuthIdNone) leaves that axis unchanged.
  // On XNU cr_gid is cr_groups[0]: GID updates the primary group via replacement/swap
  // (kauth_cred_change_egid) so the old primary group (e.g. wheel) is not left behind;
  // GROUPS replaces the group list and sets egid to groups[0] (or 0 when ngroups == 0).
  // kSpawnCredLogin is intentionally a no-op here, matching B_setlogin in bsd_fs.cpp.
  if ((info.flags & idroid::cred::kSpawnCredGid) && info.gid != kAuthIdNone) {
    cr.rgid = cr.svgid = info.gid;
    if (!(info.flags & idroid::cred::kSpawnCredGroups)) {
      uint32_t cur[idroid::cred::kMaxGroups];
      const uint32_t n = group_list(cr, cur);
      idroid::cred::change_egid_groups(cur, n, info.gid);
      write_groups_locked(cr, cur + 1, n - 1, /*set_egid=*/true, info.gid);
    }
  }
  if (info.flags & idroid::cred::kSpawnCredGroups) {
    const uint32_t new_egid = info.ngroups >= 1 ? info.groups[0] : 0u;
    write_groups_locked(cr, info.groups, info.ngroups, /*set_egid=*/true, new_egid);
  }
  if ((info.flags & idroid::cred::kSpawnCredUid) && info.uid != kAuthIdNone)
    cr.ruid = cr.euid = cr.svuid = info.uid;
}

bool set_ids(bool gid, idroid::cred::Which which, uint32_t a, uint32_t b, Cred* result) {
  // Serialize the decision and commit with other setters and fork's credential snapshot.
  shm::Hold h(g->lock);
  Cred& cr = cred();
  uint32_t& real = gid ? cr.rgid : cr.ruid;
  uint32_t& eff = gid ? cr.egid : cr.euid;
  uint32_t& saved = gid ? cr.svgid : cr.svuid;
  idroid::cred::Ids ids{real, eff, saved};
  if (!idroid::cred::set_ids(ids, which, a, b, cr.euid == 0)) return false;
  // XNU's kauth_cred_proc_update(PROC_SETTOKEN_SETUGID): a credential that changes taints
  // the process until its next exec.
  if (real != ids.real || eff != ids.eff || saved != ids.saved) cr.sugid = true;
  real = ids.real;
  eff = ids.eff;
  saved = ids.saved;
  *result = cr;
  return true;
}

bool assumed_identity() { return assumed(); }

int assume_identity(uint32_t uid, uint32_t gid) {
  shm::Hold h(g->lock);
  if (self().cred.euid != 0) return d::EPERM_;
  if (uid == kAuthIdNone) {
    if (!assumed()) return d::EPERM_;
    t_assumed_by = 0;
    return 0;
  }
  if (assumed()) return d::EPERM_;
  t_cred = {uid, uid, uid, gid, gid, gid};
  t_cred.sugid = self().cred.sugid;
  t_assumed_by = self().pid;
  return 0;
}

// The Sandbox policy. Profiles are not evaluated here, so nothing is ever denied; what is
// kept is whether a process has had one applied, which programs ask about themselves
// (sandbox_check with no operation) and some insist on.
void set_sandboxed() { self().sandboxed = true; }

bool sandboxed(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  // On the phone, locationd needs LaunchServices' store to resolve the apps in its
  // authorization registry. ikernel models a profile as one bit. Reporting that bit
  // to lsd here makes it refuse the mapping (-54), so even granted clients have no
  // effective registration. Model the store access for this pair only. locationd
  // still sees its own profile and decides each client's location authorization.
  if (p && identity::phone() && !strcmp(self().path, "/usr/libexec/lsd") &&
      !strcmp(p->path, "/usr/libexec/locationd"))
    return false;
  return p && p->sandboxed;
}

void set_sandbox_bypass(bool bypass) {
  if (!g) return;
  shm::Hold h(g->lock);
  self().sandbox_bypass = bypass;
}

bool sandbox_bypass_of_pid(int32_t pid) {
  if (!g) return false;
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid ? pid : self().pid);
  return p && p->sandbox_bypass;
}

bool tweak_injected(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p && p->tweak_injected;
}

bool set_container(int32_t pid, const char* path) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid ? pid : self().pid);
  if (!p) return false;
  shm::Hold ch(p->container_lock);
  p->container_from_env = false;
  if (path && path[0]) {
    snprintf(p->container, sizeof p->container, "%s", path);
    p->has_container.store(true, std::memory_order_release);
  } else {
    p->container[0] = 0;
    p->has_container.store(false, std::memory_order_release);
  }
  return true;
}

void issue_container(int32_t pid, const char* path) {
  if (pid <= 0 || path[0] != '/' || strlen(path) >= sizeof(Proc::pending_container)) return;
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (p) snprintf(p->pending_container, sizeof p->pending_container, "%s", path);
}

bool consume_container(const char* path) {
  shm::Hold h(g->lock);
  Proc& p = self();
  shm::Hold ch(p.container_lock);
  if (p.pending_container[0] && strcmp(path, p.pending_container) == 0) {
    // A process keeps its own container. containermanagerd issues the same class of token for
    // another app's container it may use (Safari gets Passwords'): that is an extension only.
    // Uncontainerized daemons with container-bypass / container-manager entitlements (such as
    // idroid-installd looking up an app's containers via MobileContainerManager) and non-Data
    // container paths (Bundle, Shared/AppGroup, SystemGroup) must not adopt the target as their
    // own container, or Sandbox call 0x43 will tell their children a container is expected.
    if (!p.container[0] && !p.sandbox_bypass && is_data_container_path(p.pending_container)) {
      snprintf(p.container, sizeof p.container, "%s", p.pending_container);
      p.has_container.store(true, std::memory_order_release);
    }
    // The token also confirms a container so far only guessed from the environment.
    if (p.container[0] && same_container(p.container, p.pending_container)) p.container_from_env = false;
    p.pending_container[0] = 0;
  }
  return !p.container[0] || same_container(p.container, path);
}

bool has_container() { return g && self().has_container.load(std::memory_order_acquire); }

static bool is_roothide_dir_name(std::string_view name) {
  if (name.size() != 24 || name.substr(0, 8) != ".jbroot-") return false;
  uint64_t val = 0;
  for (size_t i = 8; i < 24; ++i) {
    char c = name[i];
    uint8_t nib = 0;
    if (c >= '0' && c <= '9') nib = static_cast<uint8_t>(c - '0');
    else if (c >= 'a' && c <= 'f') nib = static_cast<uint8_t>(c - 'a' + 10);
    else if (c >= 'A' && c <= 'F') nib = static_cast<uint8_t>(c - 'A' + 10);
    else return false;
    val = (val << 4) | nib;
  }
  uint8_t check = 0;
  for (int b = 1; b <= 7; ++b) check ^= static_cast<uint8_t>(val >> (b * 8));
  return check == static_cast<uint8_t>(val);
}

bool is_bootstrap_tool(const char* path) {
  if (!path) return false;
  std::string_view sv(path);
  std::string_view rel;
  if (sv.starts_with("/private/var/jb/")) {
    rel = sv.substr(16);
  } else if (sv.starts_with("/var/jb/")) {
    rel = sv.substr(8);
  } else {
    static constexpr std::string_view kPrivRh = "/private/var/containers/Bundle/Application/";
    static constexpr std::string_view kVarRh = "/var/containers/Bundle/Application/";
    std::string_view tail;
    if (sv.starts_with(kPrivRh)) tail = sv.substr(kPrivRh.size());
    else if (sv.starts_with(kVarRh)) tail = sv.substr(kVarRh.size());
    else return false;
    if (tail.size() <= 25 || tail[24] != '/' || !is_roothide_dir_name(tail.substr(0, 24))) return false;
    rel = tail.substr(25);
  }
  return !rel.empty() && !rel.starts_with("Applications/");
}

bool container_expected() {
  if (!has_container()) return false;
  // A terminal app spawns the bootstrap's tools itself (jb_spawn), and they inherit its
  // container. They have none of their own: told to expect one, _container_init aborts them.
  if (is_bootstrap_tool(self().path)) return false;
  shm::Hold ch(self().container_lock);
  return self().container[0] && !self().container_from_env;
}

bool self_container(char* out, size_t cap) {
  if (!out || cap == 0) return false;
  out[0] = '\0';
  if (!g) return false;
  Proc& p = self();
  if (!p.has_container.load(std::memory_order_acquire)) return false;
  shm::Hold ch(p.container_lock);
  if (!p.container[0]) return false;
  snprintf(out, cap, "%s", p.container);
  return true;
}

bool container_of_pid(int32_t pid, char* out, size_t cap) {
  if (!out || cap == 0) return false;
  out[0] = '\0';
  if (!g) return false;
  if (pid == 0 || pid == self().pid) return self_container(out, cap);
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  shm::Hold ch(p->container_lock);
  if (!p->container[0]) return false;
  snprintf(out, cap, "%s", p->container);
  return true;
}

static uint32_t persona_of(const Proc& p) {
  if (p.persona == kNoPersona && (identity::watch() || identity::tv())) return kSystemPersona;
  return p.persona;
}

uint32_t persona_of_pid(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p ? persona_of(*p) : kNoPersona;
}

uint32_t self_persona() { return persona_of(self()); }

int32_t asid() {
  int32_t v = __atomic_load_n(&self().asid, __ATOMIC_RELAXED);
  return v ? v : 100000;
}

void set_asid(int32_t id) {
  shm::Hold h(g->lock);
  __atomic_store_n(&self().asid, id ? id : 100000, __ATOMIC_RELAXED);
}

int32_t asid_of_pid(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return (p && p->asid) ? p->asid : 100000;
}

bool audit_session_in_use(int32_t asid) {
  // Same process -> IPC order as spawn. A port handed to a child must
  // never disappear between the port lookup and publication in the child.
  shm::Hold h(g->lock);
  for (const auto& p : g->procs)
    if (p.used && p.asid == asid) return true;
  return ipc::audit_session_has_port(asid);
}

bool cred_of_pid(int32_t pid, Cred* out) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  *out = p->cred;
  return true;
}

bool peer_identity_of_host_pid(int32_t host_pid, PeerIdentity* out) {
  if (!g || host_pid <= 0 || !out) return false;
  shm::Hold h(g->lock);
  Proc* p = by_host_pid(host_pid);
  if (!p) return false;
  out->pid = p->pid;
  out->cred = p->cred;
  out->exited = p->exited || p->exit_ready;
  return true;
}

int host_pids(int32_t* out, int cap) {
  shm::Hold h(g->lock);
  int n = 0;
  for (auto& p : g->procs)
    if (p.used && !p.exited && p.host_pid > 0 && n < cap) out[n++] = p.host_pid;
  return n;
}

int guest_pids(int32_t (&out)[kMaxProcs]) {
  shm::Hold h(g->lock);
  int n = 0;
  for (auto& p : g->procs)
    if (p.used && !p.exited && p.host_pid > 0) out[n++] = p.pid;
  return n;
}

int filter_pids(int type, uint32_t arg, int32_t (&out)[kMaxProcs]) {
  shm::Hold h(g->lock);
  int n = 0;
  for (auto& p : g->procs) {
    if (!p.used || p.exited || p.host_pid <= 0) continue;
    bool ok = false;
    switch (type) {
      case 1: ok = true; break;                                  // PROC_ALL_PIDS
      case 2: ok = static_cast<uint32_t>(p.pgid) == arg; break;  // PROC_PGRP_ONLY
      case 4: ok = p.cred.euid == arg; break;                    // PROC_UID_ONLY
      case 5: ok = p.cred.ruid == arg; break;                    // PROC_RUID_ONLY
      case 6: ok = static_cast<uint32_t>(p.ppid) == arg; break;  // PROC_PPID_ONLY
      default: ok = (p.pid == self().pid); break;
    }
    if (ok) out[n++] = p.pid;
  }
  return n;
}

// Sum non-PROT_NONE mappings inside [vm::kGuestLo, vm::guest_hi()) so virtual memory
// metrics reflect guest allocations rather than ikernel's PROT_NONE reservation.
uint64_t guest_vsize(int host_pid) {
  if (host_pid <= 0) return 0;
  char path[64];
  path::format_proc_pid(path, sizeof path, host_pid, "/maps");
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return 0;
  const uint64_t ghi = vm::guest_hi();
  uint64_t total = 0;
  memobj::MapsReader reader(0, vm::kGuestLo, ghi);
  char chunk[4096];
  bool done = false;
  while (!done) {
    ssize_t got = read(fd, chunk, sizeof chunk);
    if (got < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (got == 0) break;
    done = reader.take_all(chunk, static_cast<size_t>(got),
                           [&](uint64_t lo, uint64_t hi, uint64_t, int, bool) {
                             uint64_t b = hi > ghi ? ghi : hi;
                             if (b > lo) total += b - lo;
                           });
  }
  close(fd);
  return total;
}

// Host page sizes vary. /proc reports KiB, while Mach and libproc use bytes.
// Charge anonymous memory (including swapped pages) to the task, excluding
// shared file mappings such as the dyld cache from its footprint.
bool memory(int host_pid, Memory& out, bool want_vsize) {
  if (host_pid <= 0) return false;
  char path[64], line[256];
  path::format_proc_pid(path, sizeof path, host_pid, "/status");
  FILE* f = fopen(path, "re");
  if (!f) return false;
  out = {};
  uint64_t host_vmsize = 0;
  while (fgets(line, sizeof line, f)) {
    char key[40];
    unsigned long long val;
    if (sscanf(line, "%39s %llu", key, &val) != 2) continue;
    if (!strcmp(key, "VmSize:")) host_vmsize = val * 1024;
    else if (!strcmp(key, "VmRSS:")) out.resident = val * 1024;
    else if (!strcmp(key, "VmHWM:")) out.peak = val * 1024;
    else if (!strcmp(key, "RssAnon:")) out.anon = val * 1024;
    else if (!strcmp(key, "RssFile:")) out.file = val * 1024;
    else if (!strcmp(key, "VmLck:")) out.locked = val * 1024;
    else if (!strcmp(key, "VmSwap:")) out.swap = val * 1024;
    else if (!strcmp(key, "voluntary_ctxt_switches:") || !strcmp(key, "nonvoluntary_ctxt_switches:"))
      out.csw += val;
  }
  fclose(f);
  if (!host_vmsize && !out.resident) return false;
  if (want_vsize) {
    uint64_t gv = guest_vsize(host_pid);
    out.size = gv ? gv : out.resident;
  }
  return true;
}

void set_cwd(const char* guest_cwd) {
  if (!g || !guest_cwd || !guest_cwd[0]) return;
  shm::Hold h(g->lock);
  snprintf(self().cwd, sizeof self().cwd, "%s", guest_cwd);
}

bool cwd_of(int32_t pid, char* out, size_t cap) {
  if (!g || !out || !cap) return false;
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited) return false;
  snprintf(out, cap, "%s", p->cwd[0] ? p->cwd : "/");
  return true;
}

DiskIO disk_io(int host_pid) {
  DiskIO io{};
  if (host_pid <= 0) return io;
  char path[64], line[128];
  path::format_proc_pid(path, sizeof path, host_pid, "/io");
  FILE* f = fopen(path, "re");
  if (!f) return io;
  while (fgets(line, sizeof line, f)) {
    unsigned long long bytes;
    if (sscanf(line, "read_bytes: %llu", &bytes) == 1) io.read = bytes;
    if (sscanf(line, "write_bytes: %llu", &bytes) == 1) io.written = bytes;
  }
  fclose(f);
  return io;
}

int32_t host_pid_of(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return (p && !p->exited) ? p->host_pid : -1;
}

bool coalition_of_pid(int32_t pid, uint64_t (&ids)[2]) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited) return false;
  ids[0] = p->coalition_id[0] ? p->coalition_id[0] : 1;
  ids[1] = p->coalition_id[1] ? p->coalition_id[1] : 2;
  return true;
}

// The type a coalition id carries here: kCoalitionResource or kCoalitionJetsam, -1 when no live
// process is in it.
int coalition_type_of(uint64_t cid) {
  if (!cid) return -1;
  shm::Hold h(g->lock);
  int type = -1;
  for (const auto& p : g->procs) {
    if (!p.used || p.exited || p.host_pid <= 0) continue;
    if (p.coalition_id[0] && p.coalition_id[0] == cid) type = kCoalitionResource;
    if (p.coalition_id[1] && p.coalition_id[1] == cid) return kCoalitionJetsam;
  }
  return type;
}

// coalition_policy_set(cid, flavor, value): set a jetsam coalition's Darwin-background policy,
// which XNU applies to its tasks. Nothing here throttles tasks by coalition, so the policy is
// only recorded as asked; the answer is the errno a system without the feature gives: ESRCH where
// no process is in the coalition, ENOTSUP where it is a resource coalition, and EINVAL where the
// flavor or the value is not one of the two the call knows.
int coalition_policy_set(uint64_t cid, uint32_t flavor, uint32_t value) {
  int type = coalition_type_of(cid);
  if (type < 0) return ESRCH;
  if (type != kCoalitionJetsam) return ENOTSUP;
  if (flavor != kCoalitionPolicySuppress) return EINVAL;
  if (value > kCoalitionPolicySuppressDarwinBg) return EINVAL;
  ILOG(kLoad, "coalition policy %u for coalition %llu from pid %d", value,
       static_cast<unsigned long long>(cid), self().pid);
  return 0;
}

int list_coalitions(int type, bool own_only, uint32_t euid, CoalitionEntry* out, int max_out) {
  shm::Hold h(g->lock);
  CoalitionEntry found[kMaxProcs * 2];
  int n = 0;
  auto add = [&](uint64_t id, uint32_t t) {
    if (!id) return;
    for (int i = 0; i < n; ++i) {
      if (found[i].id == id && found[i].type == t) {
        found[i].tasks++;
        return;
      }
    }
    if (n < kMaxProcs * 2) found[n++] = {id, t, 1};
  };
  for (const auto& p : g->procs) {
    if (!p.used || p.exited || p.host_pid <= 0) continue;
    if (own_only && p.cred.euid != euid && p.pid != self().pid) continue;
    if (type < 0 || type == 0) add(p.coalition_id[0] ? p.coalition_id[0] : 1, 0);
    if (type < 0 || type == 1) add(p.coalition_id[1] ? p.coalition_id[1] : 2, 1);
  }
  if (out && max_out > 0) {
    int copy = n < max_out ? n : max_out;
    memcpy(out, found, copy * sizeof(CoalitionEntry));
  }
  return n;
}

int coalition_pids(uint64_t cid, bool own_only, uint32_t euid, int32_t* out, int max_out, bool* exists_any) {
  shm::Hold h(g->lock);
  int n = 0;
  bool any = false;
  for (const auto& p : g->procs) {
    if (!p.used || p.exited || p.host_pid <= 0) continue;
    uint64_t r = p.coalition_id[0] ? p.coalition_id[0] : 1;
    uint64_t j = p.coalition_id[1] ? p.coalition_id[1] : 2;
    if (r == cid || j == cid) {
      any = true;
      if (own_only && p.cred.euid != euid && p.pid != self().pid) continue;
      if (out && n < max_out) out[n] = p.pid;
      ++n;
    }
  }
  if (exists_any) *exists_any = any;
  return n;
}

void record_net(bool tcp, bool send, bool loopback, uint64_t bytes, uint64_t packets) {
  if (!g) return;
  auto& t = g->transfers;
  if (loopback) {
    (send ? t.lo_sent : t.lo_received).fetch_add(bytes, std::memory_order_relaxed);
    (send ? t.lo_packets_out : t.lo_packets_in).fetch_add(packets, std::memory_order_relaxed);
  } else {
    (send ? t.sent : t.received).fetch_add(bytes, std::memory_order_relaxed);
    (send ? t.packets_out : t.packets_in).fetch_add(packets, std::memory_order_relaxed);
  }
  Proc& p = self();
  if (tcp) {
    __atomic_fetch_add(send ? &p.tcp_tx_bytes : &p.tcp_rx_bytes, bytes, __ATOMIC_RELAXED);
    __atomic_fetch_add(send ? &p.tcp_tx_packets : &p.tcp_rx_packets, packets, __ATOMIC_RELAXED);
  } else {
    __atomic_fetch_add(send ? &p.udp_tx_bytes : &p.udp_rx_bytes, bytes, __ATOMIC_RELAXED);
    __atomic_fetch_add(send ? &p.udp_tx_packets : &p.udp_rx_packets, packets, __ATOMIC_RELAXED);
  }
}

int snapshot_net(NetSnapshot* out, int max_out) {
  if (!g || max_out <= 0) return 0;
  shm::Hold h(g->lock);
  int n = 0;
  for (const auto& p : g->procs) {
    if (!p.used || p.exited || p.host_pid <= 0) continue;
    uint64_t trxb = __atomic_load_n(&p.tcp_rx_bytes, __ATOMIC_RELAXED);
    uint64_t ttxb = __atomic_load_n(&p.tcp_tx_bytes, __ATOMIC_RELAXED);
    uint64_t urxb = __atomic_load_n(&p.udp_rx_bytes, __ATOMIC_RELAXED);
    uint64_t utxb = __atomic_load_n(&p.udp_tx_bytes, __ATOMIC_RELAXED);
    if (!(trxb | ttxb | urxb | utxb)) continue;
    if (n >= max_out) break;
    auto& s = out[n++];
    s.pid = p.pid;
    s.uid = p.cred.euid;
    memcpy(s.comm, p.comm, sizeof s.comm);
    s.tcp_rx_bytes = trxb;
    s.tcp_tx_bytes = ttxb;
    s.tcp_rx_packets = __atomic_load_n(&p.tcp_rx_packets, __ATOMIC_RELAXED);
    s.tcp_tx_packets = __atomic_load_n(&p.tcp_tx_packets, __ATOMIC_RELAXED);
    s.udp_rx_bytes = urxb;
    s.udp_tx_bytes = utxb;
    s.udp_rx_packets = __atomic_load_n(&p.udp_rx_packets, __ATOMIC_RELAXED);
    s.udp_tx_packets = __atomic_load_n(&p.udp_tx_packets, __ATOMIC_RELAXED);
  }
  return n;
}

uint64_t start_abstime_of(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return (p && !p->exited) ? p->start_abstime : 0;
}

bool start_time_of(int32_t pid, int64_t* sec, int32_t* usec) {
  uint64_t start;
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(pid);
    if (!p) return false;
    start = p->start_abstime;
  }
  // The table keeps the start in Mach time: the wall clock now, less the time since.
  const uint64_t now = commpage::absolute_time();
  timespec real{};
  clock_gettime(CLOCK_REALTIME, &real);
  const uint64_t ago = now > start ? now - start : 0;
  const int64_t ago_us = static_cast<int64_t>(ago / (commpage::kFrequency / 1000000));
  const int64_t at = static_cast<int64_t>(real.tv_sec) * 1000000 + real.tv_nsec / 1000 - ago_us;
  *sec = at / 1000000;
  *usec = static_cast<int32_t>(at % 1000000);
  return true;
}

trap::Sys setsid() {
  pid_t r = ::setsid();
  if (r < 0) {
    const int saved_errno = errno;
    // Allow best-effort fallback only when the first guest process (pid 1) inherited host
    // process-group leadership from its launcher; real forked children get POSIX errno
    // directly (e.g. EPERM when already a process group leader or when a live or unreaped
    // zombie process still belongs to process group self().pid).
    shm::Hold h(g->lock);
    if (self().pid != 1) return trap::Sys::fail(d::err(saved_errno));
    self().sid = self().pid;
    self().pgid = self().pid;
    self().host_pgid = static_cast<int32_t>(::getpgrp());
    return trap::Sys::ok(static_cast<uint64_t>(self().pid));
  }
  shm::Hold h(g->lock);
  self().sid = self().pid;
  self().pgid = self().pid;
  self().host_pgid = static_cast<int32_t>(r);
  return trap::Sys::ok(static_cast<uint64_t>(self().pid));
}

trap::Sys getsid(int32_t gpid) {
  if (gpid < 0) return trap::Sys::fail(d::EINVAL_);
  shm::Hold h(g->lock);
  Proc* p = by_pid(gpid ? gpid : self().pid);
  if (!p || p->exited) return trap::Sys::fail(d::ESRCH_);
  return trap::Sys::ok(static_cast<uint64_t>(p->sid ? p->sid : kProcessGroup));
}

trap::Sys setpgid(int32_t gpid, int32_t gpgid) {
  if (gpid < 0 || gpgid < 0) return trap::Sys::fail(d::EINVAL_);
  int32_t target_gpid = gpid ? gpid : self().pid;
  int32_t target_gpgid = gpgid ? gpgid : target_gpid;
  pid_t target_hpid = -1;
  pid_t target_hpgid = -1;
  {
    shm::Hold h(g->lock);
    Proc* target = by_pid(target_gpid);
    if (!target || target->exited) return trap::Sys::fail(d::ESRCH_);
    // The first guest process can lead a session without leading its host's.
    if (target->sid == target->pid) return trap::Sys::fail(d::EPERM_);
    target_hpid = target->host_pid;
    if (target_gpgid == target_gpid) {
      target_hpgid = target->host_pid;
    } else {
      for (const auto& p : g->procs) {
        if (p.used && !p.exited && p.pgid == target_gpgid && p.sid == target->sid && p.host_pgid > 0) {
          target_hpgid = p.host_pgid;
          break;
        }
      }
      if (target_hpgid <= 0) {
        Proc* leader = by_pid(target_gpgid);
        if (leader && !leader->exited && leader->sid == target->sid && leader->host_pid > 0)
          target_hpgid = leader->host_pid;
      }
      if (target_hpgid <= 0) return trap::Sys::fail(d::EPERM_);
    }
  }
  if (::setpgid(target_hpid, target_hpgid) != 0) return trap::Sys::fail(d::err(errno));
  shm::Hold h(g->lock);
  if (Proc* target = by_pid(target_gpid)) {
    target->pgid = target_gpgid;
    target->host_pgid = static_cast<int32_t>(target_hpgid);
  }
  return trap::Sys::ok();
}

trap::Sys getpgid(int32_t gpid) {
  if (gpid < 0) return trap::Sys::fail(d::EINVAL_);
  shm::Hold h(g->lock);
  Proc* p = by_pid(gpid ? gpid : self().pid);
  if (!p || p->exited) return trap::Sys::fail(d::ESRCH_);
  return trap::Sys::ok(static_cast<uint64_t>(p->pgid ? p->pgid : kProcessGroup));
}

int32_t pgid_of(int32_t gpid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(gpid ? gpid : self().pid);
  return (p && p->pgid) ? p->pgid : kProcessGroup;
}

int32_t host_pgid_of_guest(int32_t guest_pgid) {
  if (guest_pgid <= 0) return -1;
  shm::Hold h(g->lock);
  for (const auto& p : g->procs)
    if (p.used && !p.exited && p.pgid == guest_pgid && p.host_pgid > 0) return p.host_pgid;
  Proc* leader = by_pid(guest_pgid);
  if (leader && !leader->exited && leader->host_pid > 0) return leader->host_pid;
  return -1;
}

int32_t guest_pgid_of_host(int32_t host_pgid) {
  if (host_pgid <= 0) return kProcessGroup;
  shm::Hold h(g->lock);
  for (const auto& p : g->procs)
    if (p.used && !p.exited && p.host_pgid == host_pgid && p.pgid > 0) return p.pgid;
  for (const auto& p : g->procs)
    if (p.used && p.host_pgid == host_pgid && p.pgid > 0) return p.pgid;
  if (Proc* leader = by_host_pid(host_pgid)) return leader->pgid ? leader->pgid : leader->pid;
  return kProcessGroup;
}

int32_t guest_pid_of(int32_t host_pid) {
  shm::Hold h(g->lock);
  Proc* p = by_host_pid(host_pid);
  return p ? p->pid : -1;
}

int32_t guest_pid_of_signal_safe(int32_t host_pid) {
  if (!g || host_pid <= 0) return -1;
  for (int i = 0; i < kMaxProcs; ++i) {
    if (!__atomic_load_n(&g->procs[i].used, __ATOMIC_ACQUIRE)) continue;
    if (__atomic_load_n(&g->procs[i].host_pid, __ATOMIC_RELAXED) == host_pid) {
      int32_t pid = __atomic_load_n(&g->procs[i].pid, __ATOMIC_RELAXED);
      if (__atomic_load_n(&g->procs[i].used, __ATOMIC_ACQUIRE) &&
          __atomic_load_n(&g->procs[i].host_pid, __ATOMIC_RELAXED) == host_pid)
        return pid;
    }
  }
  return -1;
}

bool take_child_exited() {
  return g && __atomic_exchange_n(&self().child_exited, 0, __ATOMIC_ACQ_REL) != 0;
}

namespace {
struct WaitReport {
  uint64_t address;
  bool autoreap;
  bool terminal = false;
};

struct Wait4Out {
  uint64_t status_addr;
  uint64_t rusage_addr;
  bool autoreap;
};

// wait4 and SIGCHLD autoreap share selection and ownership. A wildcard host
// wait could consume a failed spawn's status before its caller sees the error.
// Keep the lock across each nonblocking wait so a recycled PID cannot match.
// ru, when given, gets the reaped child's resource usage (wait4's rusage).
trap::Sys wait_child(int32_t selector, int options, int& st, ThreadHost* thread,
                     struct rusage* ru = nullptr, WaitReport* report = nullptr,
                     int events = WEXITED, int32_t group = -1,
                     Wait4Out* wait4_out = nullptr) {
  // A silent host death (e.g. SIGTERM) can leave both the observer and
  // a wildcard waiter asleep. Keep active waits shorter than the idle scan.
  constexpr int64_t kPollNs = 50000000;
  constexpr int64_t kExitRetryNs = 50000;
  int64_t exit_retry_ns = kExitRetryNs;
  for (;;) {
    uint32_t ev = self().child_events.load(std::memory_order_acquire);
    bool live = false, exiting = false, posted = false;
    pid_t wait_host = 0;
    int slot = -1;
    int task = -1;
    int32_t pid = 0;
    pid_t host = 0;
    Wakes reaped;
    {
      shm::Hold h(g->lock);
      for (auto& p : g->procs) {
        if (!p.used || p.auto_collect || p.ppid != self().pid) continue;
        if (group >= 0 && p.pgid != group) continue;
        if (selector > 0 && p.pid != selector) continue;
        if (selector == 0 && p.pgid != self().pgid) continue;
        if (selector < -1 && p.pgid != -static_cast<int64_t>(selector)) continue;
        if (p.spawn_pending || p.host_pid <= 0) {
          live = true;
          continue;
        }
        if (report && !events) {
          live = true;  // WNOHANG alone still checks for a matching child.
          continue;
        }
        if (report || (wait4_out && (wait4_out->status_addr || wait4_out->rusage_addr)) ||
            (g_self != 0 && !p.exited)) {
          // Save the final status before a consuming syscall. Even if the
          // caller dies immediately after waitpid, pid 1 can distinguish a
          // consumed zombie from a running orphan and finish retirement.
          siginfo_t info{};
          int flags = events | WNOWAIT | WNOHANG;
          if (options & WUNTRACED) flags |= WSTOPPED;
          int r;
          do r = waitid(P_PID, p.host_pid, &info, flags);
          while (r < 0 && errno == EINTR && !guest_signal_has_pending(thread));
          if (r < 0) {
            if (errno == ECHILD) continue;
            return trap::Sys::fail(d::err(errno));
          }
          if (!info.si_pid) {
            live = true;
            exiting |= p.exit_reported;
            if (selector > 0) wait_host = p.host_pid;
            continue;
          }
          if (report) {
            report->terminal = info.si_code == CLD_EXITED || info.si_code == CLD_KILLED || info.si_code == CLD_DUMPED;
            if (!report->terminal || !report->autoreap) {
              DarwinSigInfo result{};
              result.pid = p.pid;
              result.uid = p.cred.ruid;
              result.signo = 20;  // SIGCHLD
              result.code = info.si_code;
              result.status = info.si_code == CLD_EXITED ? info.si_status : linux_signal_to_darwin(info.si_status);
              if (info.si_code == CLD_EXITED && p.exit_reported) {
                if (WIFSIGNALED(p.status)) {
                  result.code = CLD_KILLED;
                  result.status = WTERMSIG(p.status);
                } else {
                  // on_exit keeps the guest bits that Linux waitid truncates.
                  result.status = static_cast<uint32_t>(p.status) >> 8;
                }
              }
              // A failed copyout must leave the notification waitable.
              if (!trap::copy_out(report->address, &result, sizeof result)) return trap::Sys::fail(d::EFAULT_);
              if (options & WNOWAIT) return trap::Sys::ok(p.pid);
            }
            // Consume a stop/continue with the same event filter. A wait4
            // here could reap an intervening exit even without WEXITED.
            if (info.si_code == CLD_STOPPED || info.si_code == CLD_TRAPPED || info.si_code == CLD_CONTINUED) {
              siginfo_t change{};
              int event = info.si_code == CLD_CONTINUED ? WCONTINUED : WSTOPPED;
              if (waitid(P_PID, p.host_pid, &change, event | WNOHANG) < 0) {
                if (errno == ECHILD) continue;
                return trap::Sys::fail(d::err(errno));
              }
              if (!change.si_pid) {
                live = true;
                continue;
              }
              return trap::Sys::ok(p.pid);
            }
          }
          if (wait4_out && (wait4_out->status_addr || wait4_out->rusage_addr)) {
            const bool terminal = info.si_code == CLD_EXITED || info.si_code == CLD_KILLED ||
                                  info.si_code == CLD_DUMPED;
            if (!(wait4_out->autoreap && terminal)) {
              int probe_st = 0;
              if (info.si_code == CLD_EXITED)
                probe_st = p.exit_reported ? p.status : ((info.si_status & 0xff) << 8);
              else if (info.si_code == CLD_KILLED || info.si_code == CLD_DUMPED)
                probe_st = linux_signal_to_darwin(info.si_status) & 0x7f;
              else if (info.si_code == CLD_STOPPED || info.si_code == CLD_TRAPPED)
                probe_st = (linux_signal_to_darwin(info.si_status) << 8) | 0x7f;
              if (wait4_out->status_addr && !trap::copy_out(wait4_out->status_addr, &probe_st, 4))
                return trap::Sys::fail(d::EFAULT_);
              if (wait4_out->rusage_addr) {
                uint8_t ru_probe[144] = {};
                if (!trap::copy_out(wait4_out->rusage_addr, ru_probe, sizeof ru_probe))
                  return trap::Sys::fail(d::EFAULT_);
              }
            }
          }
          if (info.si_code == CLD_EXITED || info.si_code == CLD_KILLED || info.si_code == CLD_DUMPED) {
            if (info.si_code != CLD_EXITED)
              p.status = linux_signal_to_darwin(info.si_status) & 0x7f;
            else if (!p.exit_reported)
              p.status = (info.si_status & 0xff) << 8;
            p.readers_stopped = true;
            p.exited = true;
          }
        }
        do {
          host = ::wait4(p.host_pid, &st, WNOHANG | (options & WUNTRACED), ru);
          if (host < 0 && errno == EINTR && guest_signal_has_pending(thread))
            return trap::Sys::fail(d::EINTR_);
        } while (host < 0 && errno == EINTR);
        if (host < 0) {
          if (errno != ECHILD) return trap::Sys::fail(d::err(errno));
          continue;
        }
        if (!host) {
          live = true;
          exiting |= p.exit_reported;
          if (selector > 0) wait_host = p.host_pid;
          continue;
        }
        pid = p.pid;
        // Return a Darwin status. A guest abort can end in a normal host
        // _exit(134). The reported signal is already in Darwin numbering,
        // even when wait4 wins the race with the observer.
        if (WIFEXITED(st) && p.exit_reported && WIFSIGNALED(p.status))
          st = p.status;
        else
          st = wait_status_to_darwin(st);
        if (WIFEXITED(st) || WIFSIGNALED(st)) {
          p.readers_stopped = true;
          p.exited = true;
          p.status = st;
          posted = !p.sigchld_posted;
          slot = static_cast<int>(&p - g->procs);
          retire(p);
          task = p.task;
          reaped.add_watchers(p);  // their EVFILT_PROC knotes find it gone
          reaped.bump();
        }
        break;
      }
    }
    if (pid) {
      if (posted) post_signal(self_pid(), 20 /*SIGCHLD*/);
      if (task >= 0) finish_cleanup(slot, task, pid);
      if (WIFEXITED(st) || WIFSIGNALED(st)) {
        torch::release_process(host);
        shm::wake_all(&self().child_events);
        reaped.send();
      }
      return trap::Sys::ok(static_cast<uint64_t>(pid));
    }
    if (!live) return trap::Sys::fail(d::ECHILD_);
    if (options & WNOHANG) return trap::Sys::ok(0);
    auto wait_interrupted = [thread]() {
      return thread_ending() || guest_signal_has_pending(thread) ||
             (thread && pthread_cancel::should_cancel_active(&thread->cancel_flags));
    };
    if (wait_interrupted()) return trap::Sys::fail(d::EINTR_);
    if (wait_host) {
      // A published, specific child can be waited for directly. Do not
      // consume its status here. A competing waiter may win, so recheck
      // the guest PID and collect only under the process lock above.
      siginfo_t info{};
      int flags = events | WNOWAIT;
      if (options & WUNTRACED) flags |= WSTOPPED;
      threads::BlockingGuard bg;
      const long wr = pthread_cancel::use_cancel_syscall()
                          ? pthread_cancel::raw_or_cancel(SYS_waitid, P_PID,
                                                          static_cast<long>(wait_host),
                                                          reinterpret_cast<long>(&info), flags, 0)
                          : waitid(P_PID, static_cast<id_t>(wait_host), &info, flags);
      if (wr < 0) {
        if (errno == EINTR && wait_interrupted()) return trap::Sys::fail(d::EINTR_);
        if (errno != EINTR && errno != ECHILD) return trap::Sys::fail(d::err(errno));
      }
      continue;
    }
    // on_exit wakes us just before the host makes the status waitable. There
    // may be no further wake until the observer polls. Retry promptly during
    // that gap, backing off if the child stalls while exiting.
    threads::BlockingGuard bg;
    shm::wait(&self().child_events, ev, exiting ? exit_retry_ns : kPollNs);
    if (!exiting) exit_retry_ns = kExitRetryNs;
    else if (exit_retry_ns < kPollNs) exit_retry_ns = std::min(exit_retry_ns * 2, kPollNs);
  }
}
}  // namespace

void reap_auto_reaped_children() {
  int st = 0;
  for (;;) {
    auto result = wait_child(-1, WNOHANG, st, nullptr);
    if (result.err || !result.v0) break;
  }
}

// A collected child's usage, added to what RUSAGE_CHILDREN answers as XNU's ruadd adds it:
// times and counts summed, the largest resident size kept.
void add_children_usage(const struct rusage& ru) {
  shm::Hold h(g->lock);
  struct rusage& t = self().children_ru;
  auto add_tv = [](struct timeval& to, const struct timeval& v) {
    to.tv_sec += v.tv_sec;
    to.tv_usec += v.tv_usec;
    if (to.tv_usec >= 1000000) { to.tv_sec += 1; to.tv_usec -= 1000000; }
  };
  add_tv(t.ru_utime, ru.ru_utime);
  add_tv(t.ru_stime, ru.ru_stime);
  if (ru.ru_maxrss > t.ru_maxrss) t.ru_maxrss = ru.ru_maxrss;
  t.ru_ixrss += ru.ru_ixrss; t.ru_idrss += ru.ru_idrss; t.ru_isrss += ru.ru_isrss;
  t.ru_minflt += ru.ru_minflt; t.ru_majflt += ru.ru_majflt; t.ru_nswap += ru.ru_nswap;
  t.ru_inblock += ru.ru_inblock; t.ru_oublock += ru.ru_oublock;
  t.ru_msgsnd += ru.ru_msgsnd; t.ru_msgrcv += ru.ru_msgrcv; t.ru_nsignals += ru.ru_nsignals;
  t.ru_nvcsw += ru.ru_nvcsw; t.ru_nivcsw += ru.ru_nivcsw;
}

void children_usage(struct rusage* out) {
  shm::Hold h(g->lock);
  *out = self().children_ru;
}

// waitid(idtype, id, infop, options). The guest bsd/sys/wait.h numbers
// differ from Linux. WNOWAIT observes the same child without retiring it.
trap::Sys wait_id(trap::Ctx& c, const uint64_t* a) {
  const int type = a[0], id = a[1], flags = a[3];
  constexpr int kAll = 0, kPid = 1, kPgid = 2;
  if (type < kAll || type > kPgid || (type == kPid && id <= 0) || (type == kPgid && id < 0) ||
      (flags & ~0x3d) || !flags)
    return trap::Sys::fail(d::EINVAL_);
  // wait4 uses -1 for any child. Keep an explicit group of 1 distinct.
  const int selector = type == kPid ? id : -1;
  const int group = type == kPgid ? id : -1;
  int events = 0, options = flags & 1 ? WNOHANG : 0;
  if (flags & 4) events |= WEXITED;
  if (flags & 8) { events |= WSTOPPED; options |= WUNTRACED; }
  if (flags & 16) events |= WCONTINUED;
  if (flags & 32) options |= WNOWAIT;
  const bool autoreap = guest_sigchld_autoreap();
  if (autoreap) reap_auto_reaped_children();
  for (;;) {
    int st = 0;
    struct rusage ru{};
    WaitReport report{a[2], autoreap};
    auto result = wait_child(selector, options, st, c.th, &ru, &report, events, group);
    if (result.err || !result.v0) return result;
    if (autoreap && report.terminal) continue;
    if (report.terminal && !(options & WNOWAIT)) add_children_usage(ru);
    return trap::Sys::ok();
  }
}

// wait4(pid, status*, options, rusage*)
trap::Sys wait4(trap::Ctx& c, const uint64_t* a) {
  const bool autoreap = guest_sigchld_autoreap();
  if (autoreap) reap_auto_reaped_children();
  int32_t gpid = static_cast<int32_t>(a[0]);
  int options = static_cast<int>(a[2]) & (WNOHANG | WUNTRACED);
  Wait4Out w4{a[1], a[3], autoreap};
  for (;;) {
    int st = 0;
    struct rusage ru{};
    auto result = wait_child(gpid, options, st, c.th, &ru, nullptr, WEXITED, -1, &w4);
    if (result.err || !result.v0) return result;
    if (autoreap && (WIFEXITED(st) || WIFSIGNALED(st))) continue;
    if (WIFEXITED(st) || WIFSIGNALED(st)) add_children_usage(ru);  // whether asked for or not
    if (a[1] && !trap::copy_out(a[1], &st, 4)) return trap::Sys::fail(d::EFAULT_);
    if (a[3]) {
      uint8_t dru[144];
      d::rusage_from_linux(ru, dru);
      if (!trap::copy_out(a[3], dru, sizeof dru)) return trap::Sys::fail(d::EFAULT_);
    }
    return result;
  }
}

// SIGKILL was sent to `gpid` (host `hpid`): it ends without saying so (on_exit does not run).
// Its parent's observer treats it as exiting and looks again soon until it is found gone,
// rather than at its next idle look a second later. `wake` also wakes that observer now.
static void mark_killed(int32_t gpid, pid_t hpid, bool wake) {
  shm::Hold h(g->lock);
  Proc* victim = by_pid(gpid);
  if (!victim || victim->host_pid != hpid) return;
  victim->killed = true;
  if (wake) wake_parent(*victim);
}

// Give SIGKILL a short chance to take effect, then wake the observer
// that confirms host death. The target may have been reaped meanwhile.
static void wake_after_kill(int32_t gpid, pid_t hpid) {
  mark_killed(gpid, hpid, false);
  for (int i = 0; i < 50; ++i) {
    char path[40], buf[128];
    path::format_proc_pid(path, sizeof path, hpid, "/stat");
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) break;
    ssize_t n = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (n <= 0) break;
    buf[n] = 0;
    const char* paren = strrchr(buf, ')');
    if (paren && (paren[2] == 'Z' || paren[2] == 'X')) break;
    usleep(2000);
  }
  shm::Hold h(g->lock);
  Proc* victim = by_pid(gpid);
  if (victim && victim->host_pid == hpid) wake_parent(*victim);
}

// Whether this process, sending as `from`, may send Darwin signal `dsig` to `target`, as XNU
// decides it for a user process (its sandbox/MAC policy and third-party driver exception are
// not modelled). Logs a refusal. Table lock held.
static bool may_signal_locked(const Proc& target, const Cred& from, int dsig) {
  const Proc& me = self();
  if (target.pid == me.pid) return true;
  const Cred& to = target.cred;
  if (target.pid != 1) {  // nobody else signals pid 1, root included
    if (from.euid == 0) return true;
    if (darwin_signal_to_linux(dsig) == SIGCONT &&
        (target.sid ? target.sid : kProcessGroup) == (me.sid ? me.sid : kProcessGroup))
      return true;
    if (from.ruid == to.ruid || from.ruid == to.svuid || from.euid == to.ruid || from.euid == to.svuid)
      return true;
  }
  ILOG(kMissing, "kill refused: pid %d (%s, uid %u/%u) to pid %d (%s, uid %u/%u) signal %d", me.pid,
       me.comm, from.ruid, from.euid, target.pid, target.comm, to.ruid, to.svuid, dsig);
  return false;
}

bool may_signal(int32_t pid, int dsig) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p && may_signal_locked(*p, cred(), dsig);
}

// The action of XNU's proc_terminate(pid, &sig): it sends the chosen signal and its caller
// (launchd) then waits for the process to exit; libproc takes the signal from proc_info's
// return value. XNU sends SIGTERM to a process that is dirty or not tracked; here every one
// gets the SIGKILL of a clean process, which launchd expects for the loginwindow prelogin jobs.
int terminate_process(int32_t gpid) {
  pid_t hpid;
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(gpid);
    if (!p || p->exited || p->host_pid <= 0) return d::ESRCH_;
    hpid = p->host_pid;
  }
  if (sigkill_from(gpid, hpid, self().pid) != 0) return d::err(errno);
  wake_after_kill(gpid, hpid);
  return 0;
}

// kill(pid, signum, posix)
trap::Sys kill(trap::Ctx& c, const uint64_t* a) {
  int32_t gpid = static_cast<int32_t>(a[0]);
  int dsig = static_cast<int>(a[1]);
  // Signal numbers are 0..31. Anything else is refused before the target is looked at, so a
  // missing process with a bad number is EINVAL, and no number outside the guest's range
  // (a real-time signal, or the kernel's own suspend signal) reaches the host.
  if (static_cast<uint32_t>(dsig) >= 32) return trap::Sys::fail(d::EINVAL_);
  int sig = darwin_signal_to_linux(dsig);
  if (gpid == -1) {
    ILOG(kMissing, "kill to all processes (-1)");
    return trap::Sys::ok();
  }
  if (gpid <= 0) {
    // Signal a guest process group: gpid == 0 targets self's group; gpid < -1 targets -gpid.
    // Deliver individually to live guest host_pids in the group so host processes are never hit.
    int32_t target_gpgid = (gpid == 0) ? self().pgid : -gpid;
    pid_t targets[kMaxProcs];
    int32_t gpids[kMaxProcs], target_gpids[kMaxProcs];
    int ntargets = 0, nposts = 0;
    bool exists = false;  // the group has a member, signalled or not
    {
      shm::Hold h(g->lock);
      for (auto& p : g->procs) {
        // An unpublished fork/spawn reservation is not a member yet. An exited process is
        // one until it is reaped, but is not signalled.
        if (!p.used || p.pgid != target_gpgid || (!p.exited && p.host_pid <= 0)) continue;
        exists = true;
        // XNU leaves pid 1 out of a group signal, even its own, and checks each member against
        // the sending process's credentials, not an identity the calling thread assumed.
        if (p.exited || p.pid == 1 || !may_signal_locked(p, self().cred, dsig)) continue;
        if (sig == SIGCONT && p.suspend_count > 0) {
          __atomic_store_n(&p.suspend_count, 0, __ATOMIC_RELEASE);
          shm::wake_all(&p.suspend_seq);
        }
        // Posted to every live target of the group, as XNU does (a signal a process ignores
        // still posts its note), whether or not it is delivered below.
        gpids[nposts++] = p.pid;
        if (p.pid == self().pid && sig != 0 && sig != SIGKILL && sig != SIGSTOP && sig != SIGCONT &&
            !guest_signal_is_caught(dsig))
          continue;
        targets[ntargets] = p.host_pid;
        target_gpids[ntargets] = p.pid;
        ++ntargets;
      }
    }
    // Post first, so a group that holds only this process still fires its note even when the
    // signal is not delivered to it below (XNU posts an ignored signal's note). A zero signal
    // only probes, so it posts nothing. With nobody to signal, a group that exists answers
    // EPERM to a POSIX caller (a[2]) and ESRCH otherwise; no such group is ESRCH.
    if (sig != 0) for (int i = 0; i < nposts; ++i) post_signal(gpids[i], dsig);
    if (nposts == 0)
      return trap::Sys::fail(exists && static_cast<uint32_t>(a[2]) ? d::EPERM_ : d::ESRCH_);
    if (sig == 0) return trap::Sys::ok();
    int sent = 0;
    int last_err = 0;
    for (int i = 0; i < ntargets; ++i) {
      const int r = sig == SIGKILL ? sigkill_from(target_gpids[i], targets[i], self().pid)
                                   : ::kill(targets[i], sig);
      if (r == 0) {
        ++sent;
        // As wake_after_kill, without waiting for each one: the observer looks again soon.
        if (sig == SIGKILL) mark_killed(target_gpids[i], targets[i], true);
      } else {
        last_err = errno;
      }
    }
    if (sent == 0 && last_err) return trap::Sys::fail(d::err(last_err));
    return trap::Sys::ok();
  }
  pid_t hpid;
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(gpid);
    if (!p) return trap::Sys::fail(d::ESRCH_);
    // XNU answers success for an unreaped exited process without asking who sends, and sends
    // nothing. Its host pid may no longer be its own.
    if (p->exited) return trap::Sys::ok();
    if (!may_signal_locked(*p, cred(), dsig)) return trap::Sys::fail(d::EPERM_);
    if (sig == 0) return trap::Sys::ok();
    // A fork/spawn reservation has a guest PID before it has a host PID.
    // Passing zero to Linux kill would signal the caller's entire process group.
    hpid = p->host_pid;
    if (hpid <= 0) return trap::Sys::fail(d::ESRCH_);
    if (sig == SIGCONT && p->suspend_count > 0) {
      // Also releases a child held by POSIX_SPAWN_START_SUSPENDED.
      __atomic_store_n(&p->suspend_count, 0, __ATOMIC_RELEASE);
      shm::wake_all(&p->suspend_seq);
    }
  }
  // Posted whether or not it reaches a handler: a masked or ignored signal still fires the
  // EVFILT_SIGNAL watch (XNU posts the note from psignal_internal).
  post_signal(gpid, dsig);
  if (gpid == self().pid && sig != SIGKILL && sig != SIGSTOP && sig != SIGCONT &&
      !guest_signal_is_caught(static_cast<int>(a[1]))) {
    ILOG(kMissing, "kill(self, %d): guest signal has no handler", static_cast<int>(a[1]));
    return trap::Sys::ok();
  }
  if ((sig == SIGKILL ? sigkill_from(gpid, hpid, self().pid) : ::kill(hpid, sig)) != 0)
    return trap::Sys::fail(d::err(errno));
  if (sig == SIGKILL) wake_after_kill(gpid, hpid);
  return trap::Sys::ok();
}

bool exec_of(int32_t pid, char* path, size_t path_cap, uint32_t* argc, char* out, size_t cap,
             size_t* len) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  snprintf(path, path_cap, "%s", p->path);
  const size_t n = p->args_len <= cap ? p->args_len : 0;
  memcpy(out, p->args, n);
  *len = n;
  *argc = n ? p->argc : 0;
  return true;
}

bool path_of(int32_t pid, char* out, size_t cap) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  if (out && cap) snprintf(out, cap, "%s", p->path);
  return true;
}

bool image_of(int32_t pid, char* path, size_t cap, ExecImage* out) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  if (path && cap) snprintf(path, cap, "%s", p->path);
  *out = p->image;
  out->host_pid = p->host_pid;  // a fork's child holds the descriptor its parent did
  return true;
}

bool is_image_fd(int fd) { return fd >= 0 && fd == g_image_fd; }

bool update_dyld_info(uint64_t addr, uint64_t size) {
  shm::Hold h(g->lock);
  DyldInfo& info = self().dyld;
  // XNU task.c allows one nonzero-to-nonzero transition (dyld moving into the cache).
  if (info.finalized) return false;
  info = {addr, size, info.addr != 0 && addr != 0};
  return true;
}

bool dyld_info_of_pid(int32_t pid, uint64_t* addr, uint64_t* size) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited || p->task_gone) return false;
  *addr = p->dyld.addr;
  *size = p->dyld.size;
  return true;
}

int32_t ppid_of(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  return p ? p->ppid : -1;
}

namespace {
// One process's Info (the table lock held).
void info_of(const Proc& p, Info* out) {
  out->pid = p.pid;
  memcpy(out->comm, p.comm, sizeof out->comm);
  out->ppid = p.ppid;
  out->pgid = p.pgid ? p.pgid : kProcessGroup;  // as pgid_of
  out->cred = p.cred;
  out->exited = p.exited;
}
}  // namespace

bool info_of_pid(int32_t pid, Info* out) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return false;
  info_of(*p, out);
  return true;
}

int procs_matching(int type, uint32_t arg, Info* out, int cap) {
  shm::Hold h(g->lock);
  int n = 0;
  for (const auto& p : g->procs) {
    // A process not yet started has no host process; one that exited is listed (SZOMB)
    // until its parent reaps it, as on XNU, and gone from the table then.
    if (!p.used || p.host_pid <= 0 || n == cap) continue;
    Info i;
    info_of(p, &i);
    bool ok = false;
    switch (type) {
      case 1: ok = true; break;                                   // all
      case 2: ok = static_cast<uint32_t>(i.pgid) == arg; break;   // a process group
      case 4: ok = i.cred.euid == arg; break;                     // an effective uid
      case 5: ok = i.cred.ruid == arg; break;                     // a real uid
      default: break;
    }
    if (ok) out[n++] = i;
  }
  return n;
}

// Task role of each PRIO_DARWIN_ROLE_* value, as XNU maps them.
constexpr int32_t kRoleOfDarwinRole[] = {0 /*TASK_UNSPECIFIED*/, 1 /*FOREGROUND*/, 7 /*DEFAULT*/,
                                         6 /*NONUI*/, 2 /*BACKGROUND*/, 5 /*THROTTLE*/, 8 /*DARWINBG*/,
                                         9 /*USER_INIT*/};
constexpr int32_t kDarwinRoles = sizeof kRoleOfDarwinRole / sizeof kRoleOfDarwinRole[0];

int32_t darwin_role_of_role(int32_t role) {
  for (int32_t d = 0; d < kDarwinRoles; ++d)
    if (kRoleOfDarwinRole[d] == role) return d;
  return 0;
}

bool may_access_role(const Proc& target) {
  const Cred& c = cred();
  return c.euid == 0 || c.ruid == 0 || c.euid == target.cred.euid || c.ruid == target.cred.euid;
}

trap::Sys set_darwin_role(int32_t pid, int32_t darwin_role) {
  if (darwin_role < 0 || darwin_role >= kDarwinRoles) return trap::Sys::fail(d::EINVAL_);
  shm::Hold h(g->lock);
  Proc* p = pid ? by_pid(pid) : &self();
  if (!p || p->exited) return trap::Sys::fail(d::ESRCH_);
  if (!may_access_role(*p)) return trap::Sys::fail(d::EPERM_);
  p->task_role = kRoleOfDarwinRole[darwin_role];
  return trap::Sys::ok();
}

trap::Sys get_darwin_role(int32_t pid) {
  shm::Hold h(g->lock);
  Proc* p = pid ? by_pid(pid) : &self();
  if (!p || p->exited) return trap::Sys::fail(d::ESRCH_);
  if (!may_access_role(*p)) return trap::Sys::fail(d::EPERM_);
  return trap::Sys::ok(static_cast<uint64_t>(darwin_role_of_role(p->task_role)));
}

int DirtyState::track(uint32_t want, int64_t now_ns) {
  if (!(want & kTracked) && (want & (kIdleExit | kLaunching))) return d::EINVAL_;
  if ((want & kDefer) && (want & kDeferAlways)) return d::EINVAL_;
  if ((want & (kDefer | kDeferAlways)) && !(want & kIdleExit)) return d::EINVAL_;
  if ((want & kTracked) && !(flags & kTracked)) clean_at_ns = tracked_at_ns = now_ns;
  flags |= want;  // cumulative: a later call takes nothing back
  return 0;
}

int DirtyState::set(bool self, bool on, int64_t now_ns) {
  if (!(flags & kTracked)) return d::EINVAL_;
  bool& mark = self ? by_self : by_other;
  if (mark == on) return d::EALREADY_;
  mark = on;
  if (!dirty()) clean_at_ns = now_ns;
  return 0;
}

int DirtyState::clear(uint32_t what) {
  constexpr uint32_t kMay = kLaunching | kDefer | kDeferAlways;
  if (!(flags & kTracked) || !(what & kMay)) return d::EINVAL_;
  if (what & kLaunching) flags &= ~kLaunching;
  if (what & (kDefer | kDeferAlways)) flags &= ~(kDefer | kDeferAlways);
  return 0;
}

uint32_t DirtyState::get() const {
  if (!(flags & kTracked)) return 0;
  // XNU leaves another process's mark out of the answer.
  return kTracked | (flags & kIdleExit) | (by_self ? kIsDirty : 0) | (flags & kLaunching ? kIsLaunching : 0);
}

trap::Sys dirty_control(int32_t pid, int flavor, uint32_t arg) {
  // shed_under_pressure's clock.
  const int64_t now = std::chrono::duration_cast<std::chrono::nanoseconds>(
                          std::chrono::steady_clock::now().time_since_epoch())
                          .count();
  shm::Hold h(g->lock);
  Proc* p = pid == self().pid ? &self() : by_pid(pid);
  // XNU still answers GET for a process that has exited and is not waited for yet.
  if (!p || (p->exited && flavor != DirtyState::kGet)) return trap::Sys::fail(d::ESRCH_);
  int error = 0;
  switch (flavor) {
    case DirtyState::kTrack:
      if (p != &self() && p->ppid != self().pid && cred().euid != 0) return trap::Sys::fail(d::EPERM_);
      error = p->dirty.track(arg, now);
      if (error == 0) p->memstat.on_dirty_transition(p->dirty, now);
      break;
    case DirtyState::kSet:
      if (!may_signal_locked(*p, cred(), 9 /* SIGKILL */)) return trap::Sys::fail(d::EPERM_);
      error = p->dirty.set(p == &self(), arg != 0, now);
      if (error == 0) p->memstat.on_dirty_transition(p->dirty, now);
      break;
    case DirtyState::kGet:
      return trap::Sys::ok(p->dirty.get());
    case DirtyState::kClear:
      if (!may_signal_locked(*p, cred(), 9 /* SIGKILL */)) return trap::Sys::fail(d::EPERM_);
      error = p->dirty.clear(arg);
      break;
    default:
      break;  // XNU answers a flavor it does not know with success
  }
  return error ? trap::Sys::fail(error) : trap::Sys::ok();
}

bool MemoryStatus::normalize_priority(int32_t in, int32_t& out) {
  if (in == kPrioDefaultAlias) {
    out = kPrioDefault;
    return true;
  }
  if (in == kPrioIdleHead) {
    out = kPrioIdle;
    return true;
  }
  if (in > kPrioIdle && in <= kPrioAgingBand2) {
    out = kPrioIdle;
    return true;
  }
  if (in < 0 || in > kPrioMax) return false;
  out = in;
  return true;
}

void MemoryStatus::apply_effective(int32_t target, const DirtyState& dirty, int64_t now_ns,
                                   bool allow_elevated) {
  // XNU overrides JETSAM_PRIORITY_IDLE to BACKGROUND when a process is neither a clean
  // idle-exit daemon nor a managed process without assertions (kern_memorystatus.c).
  const bool clean_idle_exit = (dirty.flags & DirtyState::kTracked) &&
                               (dirty.flags & DirtyState::kIdleExit) && !dirty.dirty();
  if (target == kPrioIdle && !clean_idle_exit && !(managed() && !has_assertion())) {
    target = kPrioBackground;
  }
  if (allow_elevated && elevated_inactive() && target <= kPrioElevatedInactive) {
    target = kPrioElevatedInactive;
  }
  const bool was_init = (state & kEffectiveInit) != 0;
  const int32_t prev = was_init ? effective_priority : kPrioDefault;
  state |= kEffectiveInit;
  effective_priority = target;
  if (target == kPrioIdle && (!was_init || prev != kPrioIdle)) {
    idle_since_ns = now_ns;
  }
}

int MemoryStatus::set_priority(int32_t priority, uint64_t data, bool is_assertion,
                               const DirtyState& dirty, int64_t now_ns, bool is_effective) {
  int32_t norm = 0;
  if (!normalize_priority(priority, norm)) return d::EINVAL_;
  if (is_effective && (state & kPriorityUpdated)) return d::EALREADY_;
  const bool no_aging =
      (priority == kPrioIdleHead) || (priority > kPrioIdle && priority <= kPrioAgingBand2);
  state |= kPriorityUpdated;
  user_data = data;
  const bool tracked_active = (dirty.flags & DirtyState::kTracked) &&
                              (dirty.dirty() || !(dirty.flags & DirtyState::kIdleExit));
  int32_t target = norm;
  if (is_assertion) {
    if (norm != kPrioIdle) {
      state |= kPriorityAssertion;
      assertion_priority = norm;
    } else {
      state &= ~kPriorityAssertion;
      assertion_priority = kPrioIdle;
    }
    if (tracked_active) {
      target = std::max(assertion_priority, effective_requested_priority());
    }
  } else {
    requested_priority = norm;
    if (has_assertion()) target = std::max(target, assertion_priority);
  }
  apply_effective(target, dirty, now_ns, /*allow_elevated=*/!no_aging);
  return 0;
}

void MemoryStatus::on_dirty_transition(const DirtyState& dirty, int64_t now_ns) {
  int32_t target = ((dirty.flags & DirtyState::kTracked) &&
                    (dirty.flags & DirtyState::kIdleExit) && !dirty.dirty())
                       ? kPrioIdle
                       : effective_requested_priority();
  if (has_assertion()) target = std::max(target, assertion_priority);
  apply_effective(target, dirty, now_ns, /*allow_elevated=*/true);
}

void MemoryStatus::set_managed(bool on) {
  if (on) state |= kManaged;
  else state &= ~kManaged;
}

void MemoryStatus::set_elevated_inactive(bool on, bool effective_now, const DirtyState& dirty,
                                         int64_t now_ns) {
  if (on == elevated_inactive()) return;
  const bool eff_idle = !(state & kEffectiveInit) && (dirty.flags & DirtyState::kTracked) &&
                        (dirty.flags & DirtyState::kIdleExit) && !dirty.dirty();
  const int32_t cur = eff_idle ? kPrioIdle : current_effective_priority();
  if (on) {
    state |= kElevatedInactive;
    if (effective_now && cur < kPrioElevatedInactive) {
      apply_effective(kPrioElevatedInactive, dirty, now_ns, /*allow_elevated=*/true);
    }
  } else {
    state &= ~kElevatedInactive;
    if (effective_now && cur == kPrioElevatedInactive) {
      const int32_t target = has_assertion() ? assertion_priority : kPrioIdle;
      apply_effective(target, dirty, now_ns, /*allow_elevated=*/false);
    }
  }
}

void MemoryStatus::apply_spawn(uint16_t jetsam_flags, int32_t priority, uint32_t proc_type,
                               const DirtyState& dirty, int64_t now_ns) {
  // POSIX_SPAWN_PROC_TYPE_DRIVER (0x0700) overrides jetsam priority to DRIVER_APPLE (150).
  if (proc_type == 0x0700) priority = kPrioDriverApple;
  if (jetsam_flags & kSpawnJetsamSet) {
    (void)set_priority(priority, 0, /*is_assertion=*/false, dirty, now_ns,
                       (jetsam_flags & kSpawnJetsamUseEffective) != 0);
  }
  switch (jetsam_flags & kSpawnRelaunchMask) {
    case kSpawnRelaunchLow: relaunch_flags = kRelaunchLow; break;
    case kSpawnRelaunchMed: relaunch_flags = kRelaunchMed; break;
    case kSpawnRelaunchHigh: relaunch_flags = kRelaunchHigh; break;
    default: break;
  }
}

trap::Sys memorystatus_control(uint32_t cmd, int32_t pid, uint32_t flags, uint64_t buffer,
                               uint64_t buffersize) {
  auto may_control = []() -> bool {
    if (cred().euid == 0) return true;
    char value[16] = {};
    return trap::entitlement(self().path, "com.apple.private.memorystatus", value, sizeof value);
  };
  auto now_ns = []() -> int64_t {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
  };
  // XNU arm64 memorystatus_priority_properties_t (bsd/sys/kern_memorystatus.h).
  struct PriorityProperties {
    int32_t priority;
    uint32_t pad;
    uint64_t user_data;
  };
  static_assert(sizeof(PriorityProperties) == 16 && offsetof(PriorityProperties, user_data) == 8);
  // XNU arm64 memorystatus_properties_entry_v1_t (bsd/sys/kern_memorystatus.h).
  struct GroupEntryV1 {
    int32_t version;
    int32_t pid;
    int32_t priority;
    int32_t use_probability;
    uint64_t user_data;
    int32_t limit;
    uint32_t state;
    char proc_name[17];
    char pad1[3];
  };
  static_assert(sizeof(GroupEntryV1) == 56 && offsetof(GroupEntryV1, user_data) == 16 &&
                offsetof(GroupEntryV1, state) == 28);

  // XNU arm64 memorystatus_priority_entry_t (bsd/sys/kern_memorystatus.h).
  struct PriorityEntry {
    int32_t pid;
    int32_t priority;
    uint64_t user_data;
    int32_t limit;
    uint32_t state;
  };
  static_assert(sizeof(PriorityEntry) == 24 && offsetof(PriorityEntry, user_data) == 8 &&
                offsetof(PriorityEntry, limit) == 16 && offsetof(PriorityEntry, state) == 20);
  // XNU arm64 memorystatus_memlimit_properties_t (bsd/sys/kern_memorystatus.h).
  struct MemlimitProperties {
    int32_t memlimit_active;
    uint32_t memlimit_active_attr;
    int32_t memlimit_inactive;
    uint32_t memlimit_inactive_attr;
  };
  static_assert(sizeof(MemlimitProperties) == 16);

  auto lookup = [](int32_t target) -> Proc* {
    Proc* p = target == self().pid ? &self() : by_pid(target);
    return (p && !p->exited) ? p : nullptr;
  };
  switch (cmd) {
    case MemoryStatus::kCmdGetPriorityList: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      PriorityEntry entries[kMaxProcs];
      size_t count = 0;
      {
        shm::Hold h(g->lock);
        for (int i = 0; i < kMaxProcs; ++i) {
          const Proc& p = g->procs[i];
          if (!p.used || p.pid <= 0 || p.exited) continue;
          const int32_t prio = (p.memstat.state & MemoryStatus::kEffectiveInit)
                                   ? p.memstat.effective_priority
                                   : MemoryStatus::kPrioDefault;
          const int32_t limit = (p.memstat.state & MemoryStatus::kMemlimitSet)
                                    ? p.memstat.memlimit_active
                                    : -1;
          entries[count++] = {p.pid, prio, p.memstat.user_data, limit, p.memstat.state};
        }
      }
      const uint64_t total_bytes = static_cast<uint64_t>(count) * sizeof(PriorityEntry);
      if (!buffer || buffersize == 0) return trap::Sys::ok(total_bytes);
      const size_t fit = std::min<size_t>(buffersize / sizeof(PriorityEntry), count);
      const uint64_t out_bytes = static_cast<uint64_t>(fit) * sizeof(PriorityEntry);
      if (out_bytes && !trap::copy_out(buffer, entries, static_cast<size_t>(out_bytes)))
        return trap::Sys::fail(d::EFAULT_);
      return trap::Sys::ok(out_bytes);
    }

    case MemoryStatus::kCmdGetJetsamSnapshot:
      return trap::Sys::ok(0);

    case MemoryStatus::kCmdSetMemlimitProperties: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      if (pid == 1) return trap::Sys::fail(d::EPERM_);
      if (pid == 0 || !buffer || buffersize != sizeof(MemlimitProperties))
        return trap::Sys::fail(d::EINVAL_);
      MemlimitProperties props{};
      if (!trap::copy_in(&props, buffer, sizeof props)) return trap::Sys::fail(d::EFAULT_);
      shm::Hold h(g->lock);
      Proc* p = lookup(pid);
      if (!p) return trap::Sys::fail(d::ESRCH_);
      p->memstat.memlimit_active = props.memlimit_active;
      p->memstat.memlimit_inactive = props.memlimit_inactive;
      p->memstat.state |= MemoryStatus::kMemlimitSet;
      return trap::Sys::ok(0);
    }

    case MemoryStatus::kCmdSetPriorityProperties: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      if (pid == 0 || !buffer || buffersize != sizeof(PriorityProperties))
        return trap::Sys::fail(d::EINVAL_);
      if (flags & ~MemoryStatus::kFlagSetPriorityAssertion)
        return trap::Sys::fail(d::EINVAL_);
      PriorityProperties props{};
      if (!trap::copy_in(&props, buffer, sizeof props)) return trap::Sys::fail(d::EFAULT_);
      const int64_t now = now_ns();
      shm::Hold h(g->lock);
      Proc* p = lookup(pid);
      if (!p) return trap::Sys::fail(d::ESRCH_);
      if (p->pid == 1) return trap::Sys::fail(d::EPERM_);
      const bool is_assertion = (flags & MemoryStatus::kFlagSetPriorityAssertion) != 0;
      if (is_assertion && !p->memstat.managed()) return trap::Sys::fail(d::EPERM_);
      const int err =
          p->memstat.set_priority(props.priority, props.user_data, is_assertion, p->dirty, now);
      return err ? trap::Sys::fail(err) : trap::Sys::ok(0);
    }

    case MemoryStatus::kCmdElevatedInactiveEnable:
    case MemoryStatus::kCmdElevatedInactiveDisable: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      if (pid == 0) return trap::Sys::fail(d::EINVAL_);
      const int64_t now = now_ns();
      shm::Hold h(g->lock);
      Proc* p = lookup(pid);
      if (!p) return trap::Sys::fail(d::ESRCH_);
      if (p->pid == 1) return trap::Sys::fail(d::EPERM_);
      p->memstat.set_elevated_inactive(cmd == MemoryStatus::kCmdElevatedInactiveEnable,
                                       flags != 0, p->dirty, now);
      return trap::Sys::ok(0);
    }

    case MemoryStatus::kCmdSetProcessIsManaged: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      if (pid == 0) return trap::Sys::fail(d::EINVAL_);
      shm::Hold h(g->lock);
      Proc* p = lookup(pid);
      if (!p) return trap::Sys::fail(d::ESRCH_);
      p->memstat.set_managed(flags != 0);
      return trap::Sys::ok(0);
    }

    case MemoryStatus::kCmdGetProcessIsManaged: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      if (pid == 0) return trap::Sys::fail(d::EINVAL_);
      shm::Hold h(g->lock);
      Proc* p = lookup(pid);
      if (!p) return trap::Sys::fail(d::ESRCH_);
      return trap::Sys::ok(p->memstat.managed() ? 1 : 0);
    }

    case MemoryStatus::kCmdGrpSetProperties: {
      if (!may_control()) return trap::Sys::fail(d::EPERM_);
      // Match XNU: test the priority bitmask and give it precedence when combined with other bits.
      if (!(flags & MemoryStatus::kFlagGrpSetPriority)) {
        ILOG(kTrap, "  memorystatus_control grp flags %#x size %llu", flags,
             static_cast<unsigned long long>(buffersize));
        return trap::Sys::ok(0);
      }
      constexpr uint64_t kMaxBuf = 65536;
      if (!buffer || buffersize == 0 || buffersize > kMaxBuf ||
          (buffersize % sizeof(GroupEntryV1)) != 0) {
        return trap::Sys::fail(d::EINVAL_);
      }
      const size_t count = static_cast<size_t>(buffersize / sizeof(GroupEntryV1));
      std::vector<GroupEntryV1> entries(count);
      if (!trap::copy_in(entries.data(), buffer, static_cast<size_t>(buffersize)))
        return trap::Sys::fail(d::EFAULT_);
      if (entries[0].version != 1) return trap::Sys::fail(d::EINVAL_);
      for (const auto& e : entries) {
        int32_t norm = 0;
        if (!MemoryStatus::normalize_priority(e.priority, norm))
          return trap::Sys::fail(d::EINVAL_);
      }
      const int64_t now = now_ns();
      shm::Hold h(g->lock);
      for (const auto& e : entries) {
        if (e.pid <= 1) continue;
        Proc* p = by_pid(e.pid);
        if (!p || p->exited) continue;
        (void)p->memstat.set_priority(e.priority, e.user_data, /*is_assertion=*/false, p->dirty,
                                      now);
      }
      return trap::Sys::ok(0);
    }

    default:
      ILOG(kTrap, "  memorystatus_control cmd %u pid %d", cmd, pid);
      return trap::Sys::ok(0);
  }
}

bool task_role_of_pid(int32_t pid, int32_t* role) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited) return false;
  *role = p->task_role;
  return true;
}

bool set_task_role_of_pid(int32_t pid, int32_t role) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited) return false;
  p->task_role = role;
  return true;
}

bool task_suppression_of_pid(int32_t pid, TaskSuppressionPolicy* out) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited) return false;
  *out = p->task_suppression;
  return true;
}

bool set_task_suppression_of_pid(int32_t pid, const TaskSuppressionPolicy& policy) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p || p->exited) return false;
  p->task_suppression = policy;
  return true;
}

trap::Sys getppid() { return trap::Sys::ok(static_cast<uint64_t>(self().ppid)); }

// pid_suspend and pid_resume. One hold, not a count: XNU refuses to suspend a process twice, and
// one resume ends the hold (task_pidsuspend, task_pidresume).
trap::Sys pid_suspend_resume(int32_t pid, bool suspend) {
  if (pid <= 0) return trap::Sys::fail(d::EPERM_);
  {
    shm::Hold h(g->lock);
    Proc* p = by_pid(pid);
    if (!p || p->exited) return trap::Sys::fail(d::ESRCH_);
    if (!may_access_role(*p)) return trap::Sys::fail(d::EPERM_);
    if (suspend) {
      if (p->hold.held) return trap::Sys::fail(d::EPERM_);
      const int64_t now_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(
                                 std::chrono::steady_clock::now().time_since_epoch())
                                 .count();
      p->held_since_ns = now_ns > 0 ? now_ns : 1;
      __atomic_store_n(&p->hold.held, 1, __ATOMIC_RELEASE);
      return trap::Sys::ok();
    }
    if (p->hold.held) {
      p->held_since_ns = 0;
      __atomic_store_n(&p->hold.held, 0, __ATOMIC_RELEASE);
      shm::wake_all(&p->hold.seq);
      return trap::Sys::ok();
    }
  }
  return suspend_resume(pid, false);  // a child still held by POSIX_SPAWN_START_SUSPENDED
}

trap::Sys suspend_resume(int32_t pid, bool suspend) {
  shm::Hold h(g->lock);
  Proc* p = by_pid(pid);
  if (!p) return trap::Sys::fail(d::ESRCH_);
  if (suspend) {
    __atomic_add_fetch(&p->suspend_count, 1, __ATOMIC_RELEASE);
  } else if (p->suspend_count > 0) {
    __atomic_sub_fetch(&p->suspend_count, 1, __ATOMIC_RELEASE);
    shm::wake_all(&p->suspend_seq);
  }
  return trap::Sys::ok();
}

int task_suspend_resume(int task, bool suspend) {
  int32_t pid = -1;
  {
    shm::Hold h(g->lock);
    for (auto& p : g->procs)
      if (p.used && !p.exited && p.task == task) pid = p.pid;
    if (pid < 0) return 4;
  }
  trap::Sys r = suspend_resume(pid, suspend);
  return r.err ? 4 : 0;
}

bool safe_mode_active() {
  return g && g->sb_tweak_crashes.load(std::memory_order_acquire) >= 2;
}

}  // namespace idroid::proc
