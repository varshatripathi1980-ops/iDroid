// SPDX-License-Identifier: GPL-3.0-or-later

// kernel/callbridge.cpp: fixed 96-byte call-control frame validation, dial-char sanitization,
// replay rejection, command queue ordering, state delivery, and synthetic disconnect on link drop.
#include <cstdio>
#include <cstring>
#include <thread>
#include <unistd.h>

#include "../../kernel/callbridge.h"
#include "../../kernel/shm.h"

using namespace idroid;

static int failures = 0;

static void check(bool ok, const char* what) {
  printf("%s: %s\n", what, ok ? "ok" : "FAILED");
  if (!ok) ++failures;
}

static callbridge::Frame make_frame(callbridge::Kind kind, uint64_t session, uint64_t seq,
                                    const char* number = "", callbridge::State state = callbridge::State::kDialing,
                                    uint16_t flags = 0) {
  callbridge::Frame f{};
  f.magic = callbridge::kMagic;
  f.version = callbridge::kVersion;
  f.kind = static_cast<uint16_t>(kind);
  f.session = session;
  f.sequence = seq;
  if (number && number[0]) {
    const size_t n = std::strlen(number);
    std::memcpy(f.number, number, n < callbridge::kNumberBytes - 1 ? n : callbridge::kNumberBytes - 1);
  }
  f.state = kind == callbridge::Kind::kState ? static_cast<uint16_t>(state) : 0;
  f.flags = flags;
  return f;
}

int main() {
  shm::init();
  callbridge::init();

  check(callbridge::submit(make_frame(callbridge::Kind::kDial, 1, 1, "5550100")) ==
            callbridge::SubmitResult::kDisabled,
        "submit rejected while disabled");

  callbridge::set_enabled(true);
  check(callbridge::submit(make_frame(callbridge::Kind::kDial, 1, 1, "5550100")) ==
            callbridge::SubmitResult::kDisconnected,
        "submit rejected while client disconnected");

  callbridge::set_connected(true);

  check(callbridge::submit(make_frame(callbridge::Kind::kDial, 1, 1, "")) ==
            callbridge::SubmitResult::kInvalid,
        "empty dial number rejected");
  check(callbridge::submit(make_frame(callbridge::Kind::kDial, 1, 2, "555;rm")) ==
            callbridge::SubmitResult::kInvalid,
        "non-dial characters rejected");
  check(callbridge::submit(make_frame(callbridge::Kind::kState, 1, 3, "5550100")) ==
            callbridge::SubmitResult::kInvalid,
        "state frame rejected on command path");
  check(callbridge::submit(make_frame(callbridge::Kind::kAnswer, 1, 4, "555;bad")) ==
            callbridge::SubmitResult::kInvalid,
        "answer command with non-dial chars rejected");
  check(callbridge::submit(make_frame(callbridge::Kind::kReject, 1, 5, "555;bad")) ==
            callbridge::SubmitResult::kInvalid,
        "reject command with non-dial chars rejected");
  check(callbridge::submit(make_frame(callbridge::Kind::kAnswer, 7, 1, "+15550100")) ==
            callbridge::SubmitResult::kOk,
        "valid answer command queued");
  check(callbridge::submit(make_frame(callbridge::Kind::kReject, 7, 2, "")) ==
            callbridge::SubmitResult::kOk,
        "valid reject command queued");
  callbridge::Frame ctrl{};
  check(callbridge::pop_command(&ctrl) && ctrl.kind == static_cast<uint16_t>(callbridge::Kind::kAnswer),
        "answer dequeued first");
  check(callbridge::pop_command(&ctrl) && ctrl.kind == static_cast<uint16_t>(callbridge::Kind::kReject),
        "reject dequeued second");

  const auto dial = make_frame(callbridge::Kind::kDial, 42, 1, "+15550100");
  check(callbridge::submit(dial) == callbridge::SubmitResult::kOk, "valid dial queued");
  check(callbridge::submit(dial) == callbridge::SubmitResult::kInvalid, "replayed sequence rejected");
  const auto mute = make_frame(callbridge::Kind::kMute, 42, 2, "+15550100", callbridge::State::kDialing, 1);
  check(callbridge::submit(mute) == callbridge::SubmitResult::kOk, "valid mute queued");

  callbridge::Frame out{};
  check(callbridge::pop_command(&out) && out.kind == static_cast<uint16_t>(callbridge::Kind::kDial) &&
            std::strcmp(reinterpret_cast<const char*>(out.number), "+15550100") == 0,
        "dial dequeued first");
  check(callbridge::pop_command(&out) && out.kind == static_cast<uint16_t>(callbridge::Kind::kMute) &&
            out.flags == 1,
        "mute dequeued second");
  check(!callbridge::pop_command(&out), "queue empty after drain");

  callbridge::Frame st{};
  uint32_t gen = 0;
  check(!callbridge::wait_state(0, 0, &st, &gen), "no state before first report");

  const auto dialing = make_frame(callbridge::Kind::kState, 42, 1, "+15550100", callbridge::State::kDialing);
  callbridge::report_state(dialing);
  check(callbridge::wait_state(0, 0, &st, &gen) &&
            st.state == static_cast<uint16_t>(callbridge::State::kDialing),
        "first state delivered");
  const uint32_t first_gen = gen;

  callbridge::Frame bad_state = dialing;
  bad_state.state = 99;
  callbridge::report_state(bad_state);
  check(!callbridge::wait_state(first_gen, 20, &st, &gen), "invalid state dropped");

  std::thread wake([&] {
    usleep(50000);
    callbridge::report_disconnect();
  });
  check(callbridge::wait_state(first_gen, 5000, &st, &gen) &&
            gen != first_gen &&
            st.state == static_cast<uint16_t>(callbridge::State::kDisconnected),
        "disconnect wakes waiter with kDisconnected");
  wake.join();

  const uint32_t disc_gen = gen;
  callbridge::report_disconnect();
  check(!callbridge::wait_state(disc_gen, 20, &st, &gen),
        "disconnect after terminal state is a no-op");

  check(callbridge::submit(make_frame(callbridge::Kind::kDial, 42, 3, "5550100")) ==
            callbridge::SubmitResult::kOk,
        "fresh command queued before link drop");
  callbridge::set_connected(false);
  check(!callbridge::pop_command(&out), "disconnect clears pending commands");

  return failures ? 1 : 0;
}
