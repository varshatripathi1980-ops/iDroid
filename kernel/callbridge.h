// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>

namespace idroid::callbridge {

inline constexpr uint32_t kMagic = 0x4C4C4349; // 'ICLL'
inline constexpr uint16_t kVersion = 1;
inline constexpr size_t kNumberBytes = 64;

// Fixed-size, length-delimited frames. No JSON, file paths or arbitrary guest pointers cross the link.
enum class Kind : uint16_t { kDial = 1, kAnswer = 2, kReject = 3, kHangup = 4,
                             kMute = 5, kSpeaker = 6, kState = 100 };
enum class State : uint16_t { kConnecting = 1, kDialing = 2, kRinging = 3, kActive = 4,
                              kHolding = 5, kDisconnected = 6, kFailed = 7 };
struct Frame {
  uint32_t magic;
  uint16_t version;
  uint16_t kind;
  uint64_t session;
  uint64_t sequence;
  uint8_t number[kNumberBytes];
  uint16_t state;
  uint16_t flags;
  uint32_t reserved;
};
static_assert(sizeof(Frame) == 96);

enum class SubmitResult : int {
  kOk = 0,
  kDisabled = 1,
  kDisconnected = 2,
  kInvalid = 3,
  kBusy = 4,
};

bool valid(const Frame& frame);
bool valid_command(const Frame& frame);
bool valid_state(const Frame& frame);
void clear(Frame* frame);

// Allocates the shared callbridge state in the shm arena: call once before the first fork.
void init();

// Marks the host call link listener (--call-socket) as active for this boot.
void set_enabled(bool enabled);
bool enabled();

// Tracks whether Android's CallLink client is currently connected to --call-socket.
// Disconnecting clears any undelivered guest commands so a reconnect never replays stale dials.
void set_connected(bool connected);
bool connected();

// Enqueues a validated guest command frame (dial/answer/reject/hangup/mute/speaker) and wakes
// hostlink's watcher thread. Rejects replayed sequences within the same session.
SubmitResult submit(const Frame& frame);

// Dequeues the next guest command frame for hostlink to send to Android.
bool pop_command(Frame* out);

// Records a validated state frame from Android and wakes guest waiters on net.idroid.call.state.
void report_state(const Frame& frame);

// Emits a synthetic kDisconnected state if Android disconnects while a call is non-terminal.
void report_disconnect();

// Waits until there is a state frame other than generation `seen` (0: any); false on timeout
// or signal interruption.
bool wait_state(uint32_t seen, int timeout_ms, Frame* out, uint32_t* generation);

// Shared futex word incremented on every queued command (for hostlink's watcher thread).
std::atomic<uint32_t>* cmd_generation();

// Advances cmd_generation and wakes watchers without enqueuing a command (used on shutdown).
void wake_cmd_watchers();

} // namespace idroid::callbridge
