// SPDX-License-Identifier: GPL-3.0-or-later
#include "callbridge.h"

#include <atomic>
#include <cstring>
#include <ctime>
#include <new>

#include "shm.h"

namespace idroid::callbridge {
namespace {

constexpr size_t kQueueCap = 16;

struct Shared {
  shm::Lock lock;
  std::atomic<bool> enabled{false};
  std::atomic<bool> connected{false};
  std::atomic<uint32_t> cmd_generation{0};
  std::atomic<uint32_t> state_generation{0};
  uint64_t active_cmd_session = 0;
  uint64_t active_cmd_seq = 0;
  size_t cmd_head = 0;
  size_t cmd_tail = 0;
  size_t cmd_count = 0;
  Frame cmd_queue[kQueueCap]{};
  Frame latest_state{};
  bool has_state = false;
  uint64_t synth_state_seq = 1;
};

Shared* g_shared = nullptr;

bool is_dial_char(uint8_t c) {
  return (c >= '0' && c <= '9') || c == '+' || c == '*' || c == '#' || c == ',' || c == ';';
}

bool valid_number(const uint8_t* num, bool require_non_empty) {
  const void* nul = std::memchr(num, 0, kNumberBytes);
  if (!nul) return false;
  const size_t len = static_cast<size_t>(static_cast<const uint8_t*>(nul) - num);
  if (require_non_empty && len == 0) return false;
  for (size_t i = 0; i < len; ++i) {
    if (!is_dial_char(num[i])) return false;
  }
  return true;
}

bool is_active_state(uint16_t s) {
  return s >= static_cast<uint16_t>(State::kConnecting) &&
         s <= static_cast<uint16_t>(State::kHolding);
}

int64_t boottime_ns() {
  timespec ts{};
  clock_gettime(CLOCK_BOOTTIME, &ts);
  return int64_t{ts.tv_sec} * 1000000000 + ts.tv_nsec;
}

} // namespace

bool valid(const Frame& f) {
  if (f.magic != kMagic || f.version != kVersion || f.session == 0 || f.sequence == 0 || f.reserved != 0)
    return false;
  const auto kind = static_cast<Kind>(f.kind);
  if (kind != Kind::kDial && kind != Kind::kAnswer && kind != Kind::kReject &&
      kind != Kind::kHangup && kind != Kind::kMute && kind != Kind::kSpeaker && kind != Kind::kState)
    return false;
  if (kind == Kind::kState &&
      (f.state < static_cast<uint16_t>(State::kConnecting) || f.state > static_cast<uint16_t>(State::kFailed)))
    return false;
  return std::memchr(f.number, 0, sizeof f.number) != nullptr;
}

bool valid_command(const Frame& f) {
  if (!valid(f)) return false;
  const auto kind = static_cast<Kind>(f.kind);
  if (kind != Kind::kDial && kind != Kind::kAnswer && kind != Kind::kReject &&
      kind != Kind::kHangup && kind != Kind::kMute && kind != Kind::kSpeaker)
    return false;
  return valid_number(f.number, kind == Kind::kDial);
}

bool valid_state(const Frame& f) {
  if (!valid(f)) return false;
  if (static_cast<Kind>(f.kind) != Kind::kState) return false;
  return valid_number(f.number, false);
}

void clear(Frame* f) {
  if (f) std::memset(f, 0, sizeof *f);
}

void init() {
  g_shared = new (shm::alloc(sizeof(Shared))) Shared();
}

void set_enabled(bool enabled) {
  if (!g_shared) return;
  g_shared->enabled.store(enabled, std::memory_order_release);
}

bool enabled() {
  return g_shared && g_shared->enabled.load(std::memory_order_acquire);
}

void set_connected(bool connected) {
  if (!g_shared) return;
  g_shared->connected.store(connected, std::memory_order_release);
  if (!connected) {
    shm::Hold hold(g_shared->lock);
    g_shared->cmd_head = 0;
    g_shared->cmd_tail = 0;
    g_shared->cmd_count = 0;
  }
}

bool connected() {
  return g_shared && g_shared->connected.load(std::memory_order_acquire);
}

SubmitResult submit(const Frame& f) {
  if (!g_shared || !g_shared->enabled.load(std::memory_order_acquire))
    return SubmitResult::kDisabled;
  if (!valid_command(f)) return SubmitResult::kInvalid;
  if (!g_shared->connected.load(std::memory_order_acquire))
    return SubmitResult::kDisconnected;
  {
    shm::Hold hold(g_shared->lock);
    if (f.session == g_shared->active_cmd_session && f.sequence <= g_shared->active_cmd_seq)
      return SubmitResult::kInvalid;
    if (g_shared->cmd_count >= kQueueCap) return SubmitResult::kBusy;
    g_shared->cmd_queue[g_shared->cmd_tail] = f;
    g_shared->cmd_tail = (g_shared->cmd_tail + 1) % kQueueCap;
    ++g_shared->cmd_count;
    g_shared->active_cmd_session = f.session;
    g_shared->active_cmd_seq = f.sequence;
    g_shared->cmd_generation.fetch_add(1, std::memory_order_release);
  }
  shm::futex_wake_all(&g_shared->cmd_generation);
  return SubmitResult::kOk;
}

bool pop_command(Frame* out) {
  if (!g_shared || !out) return false;
  shm::Hold hold(g_shared->lock);
  if (g_shared->cmd_count == 0) return false;
  *out = g_shared->cmd_queue[g_shared->cmd_head];
  clear(&g_shared->cmd_queue[g_shared->cmd_head]);
  g_shared->cmd_head = (g_shared->cmd_head + 1) % kQueueCap;
  --g_shared->cmd_count;
  return true;
}

void report_state(const Frame& f) {
  if (!g_shared || !valid_state(f)) return;
  {
    shm::Hold hold(g_shared->lock);
    g_shared->latest_state = f;
    g_shared->has_state = true;
    if (f.sequence >= g_shared->synth_state_seq)
      g_shared->synth_state_seq = f.sequence + 1;
    g_shared->state_generation.fetch_add(1, std::memory_order_release);
  }
  shm::futex_wake_all(&g_shared->state_generation);
}

void report_disconnect() {
  if (!g_shared) return;
  bool emit = false;
  {
    shm::Hold hold(g_shared->lock);
    if (g_shared->has_state && is_active_state(g_shared->latest_state.state)) {
      Frame disc = g_shared->latest_state;
      disc.magic = kMagic;
      disc.version = kVersion;
      disc.kind = static_cast<uint16_t>(Kind::kState);
      if (disc.session == 0) disc.session = 1;
      disc.sequence = g_shared->synth_state_seq++;
      if (disc.sequence == 0) disc.sequence = g_shared->synth_state_seq++;
      disc.state = static_cast<uint16_t>(State::kDisconnected);
      disc.flags = 0;
      disc.reserved = 0;
      g_shared->latest_state = disc;
      g_shared->state_generation.fetch_add(1, std::memory_order_release);
      emit = true;
    }
  }
  if (emit) shm::futex_wake_all(&g_shared->state_generation);
}

bool wait_state(uint32_t seen, int timeout_ms, Frame* out, uint32_t* generation) {
  if (!g_shared || !out || !generation) return false;
  const int64_t deadline = boottime_ns() + int64_t{timeout_ms} * 1000000;
  for (;;) {
    const uint32_t now = g_shared->state_generation.load(std::memory_order_acquire);
    if (now != 0 && now != seen) break;
    const int64_t left = deadline - boottime_ns();
    bool interrupted = false;
    if (left <= 0 || !shm::wait(&g_shared->state_generation, now, left, &interrupted) || interrupted)
      return false;
  }
  shm::Hold hold(g_shared->lock);
  *out = g_shared->latest_state;
  *generation = g_shared->state_generation.load(std::memory_order_relaxed);
  return true;
}

std::atomic<uint32_t>* cmd_generation() {
  return g_shared ? &g_shared->cmd_generation : nullptr;
}

void wake_cmd_watchers() {
  if (!g_shared) return;
  g_shared->cmd_generation.fetch_add(1, std::memory_order_release);
  shm::futex_wake_all(&g_shared->cmd_generation);
}

} // namespace idroid::callbridge
