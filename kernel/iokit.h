// SPDX-License-Identifier: GPL-3.0-or-later

// IOKit, as the kernel side of IOKitLib sees it: the registry (loaded from
// /System/Library/Caches/idroid/registry.bin, built by tools/fwprep/registry.go), matching,
// properties in binary and XML form, iterators and user-client connections.
#pragma once
#include <string>

#include "mig.h"

namespace idroid::iokit {

// Allocates the shared input queue before guest processes fork.
void init_input();

// An exiting or reaped guest process may still own the display digitizer.
void release_process(int32_t pid);

// Built-in panel geometry reported by IOMobileFramebufferShim and touch rim detection
// (defaults to iPhone14,7: 1170 x 2532 at 460 ppi; overridable with --panel WxH[@PPI]).
extern uint32_t g_panel_width;
extern uint32_t g_panel_height;
extern uint32_t g_panel_ppi;
extern int g_touch_rotate;  // degrees (0, 90, 180, 270) applied to touch-as-trackpad deltas
// --glass-lead US: how long before a frame is on the glass the display's frame info says it was
// shown, in microseconds, in place of the lead the screen's compositor is measured to take
// (kernel/iokit.cpp, the display's frame info). -1: the measured one.
extern int g_glass_lead_us;
// --no-frame-pace: each swap's picture is shown as soon as the screen can, not at the refresh
// the swap asks for (kernel/frame_pace.h).
extern bool g_frame_pace;
extern bool g_adaptive_phase;
// --dynamic-island: the phone's device tree says it has a Dynamic Island (MobileGestalt's
// DeviceSupportsDynamicIsland is IODeviceTree:/product's island-notch-location being nonzero),
// so SpringBoard shows its own island in place of the notch.
extern bool g_dynamic_island;
// --allow-passcode: enables software Lock Screen passcode persistence outside files/root
// (passed only when Android's Lock Screen setting is on and not in safe boot).
extern bool g_allow_passcode;
// Loads <root_parent>/passcode.state (or <scratch>/passcode.state) into shm before the first fork.
void init_passcode(const char* root, const char* scratch = nullptr);
// Includes the firmware's native island even without --dynamic-island.
bool has_dynamic_island();

// Answers an IOKit MIG request (ids 2800..2899) sent to the main port or to an IOKit
// object. Returns false if the routine is not one handled here.
bool serve(mig::Kobj kind, const mig::Request& rq, mig::ReplySpec& out);

// devfs: is `name` ("disk0s1", or "rdisk0s1" for the raw device) the node of a disk in
// the registry (an IOMedia with that BSD name)? Gives its device number.
bool disk_node(const char* name, bool* raw, uint32_t* rdev);

// The UUID of the system volume (the AppleAPFSVolume "Macintosh HD"), as kern.bootuuid gives it:
// apfs_boot_util looks the boot device up by it. nullptr where there is none (iOS).
const char* boot_volume_uuid();

// An APFS volume of the registry by its BSD name (disk0s1s1): its name and UUID, as apfs.util's
// probes give them to diskarbitrationd (diskimage::plan_exec). False for any other name.
bool apfs_volume(const char* bsd, std::string* name, std::string* uuid);

// iokit_user_client_trap(connect, index, p1..p6): a[0] is the connection's name.
uint64_t user_client_trap(const uint64_t* a);

// Before the first fork: the latest device motion, which the process that takes the host's
// samples (backboardd) writes and the FastPath clients of every process (locationd) read.
void init();

// In a fork's child: the display's swaps are shown by a thread of the parent's.
void reset_after_fork();
// Drops a Mac's credential contexts: they are of the program that made them. For a fork's child
// (reset_after_fork calls it) and a new image, which has no other thread.
void forget_credentials();

// Allocate the built-in display state once, before the first guest fork.
void init_panel_power();

// Override the platform serial number (IOPlatformSerialNumber and DeviceTree serial-number)
// reported by IOKit. Empty or null keeps the registry's default.
void set_serial(const char* serial);

// Cached Qualcomm KGSL gpubusy utilization state shared across guest processes.
struct GpuBusyState {
  uint64_t last_ns;        // monotonic timestamp of last attempted sample
  uint64_t last_valid_ns;  // monotonic timestamp of last valid (total > 0) sample
  uint64_t last_util;      // rounded, clamped 0..100 percentage from last valid sample
  uint8_t has_sample;      // nonzero once at least one sample has been attempted
  uint8_t has_valid;       // nonzero once at least one valid sample has been parsed
};

// Samples or returns cached GPU utilization for `now_ns` (CLOCK_MONOTONIC).
// When `allow_sample` is true and at least 200 ms have elapsed since the last attempt, invokes
// `read_sample` to obtain a "busy total" string (returning true on a readable sample). A valid
// sample (total > 0) refreshes `last_util` and `last_valid_ns`; empty/malformed/failed reads
// preserve the previous valid sample for a 1-second grace period before expiring to 0.
uint64_t sample_gpu_utilization(GpuBusyState& state, uint64_t now_ns, bool allow_sample,
                                bool (*read_sample)(char* buf, size_t size, void* ctx),
                                void* ctx);

}  // namespace idroid::iokit
