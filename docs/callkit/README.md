# CallKit bridge target

Primary validation devices

- Redmi Note 13 5G, 6 GB / 128 GB (Android 15, HyperOS 3.0.5.0)
- OnePlus Nord CE5 (`CPH2717` / `OP613BL1`, MediaTek `MT6897`, ~7.3 GiB RAM, Android 16 SDK 36, `CPH2717_16.0.5.1301(EX01)`)
- iOS guest 27.2.1 (`24B156`)

The beta already has a read-only SIM-status transport (`kernel/cellular.*`, `app/.../CellularLink.java`, and `guest/cellular/idroid-cellular.m`). That transport remains intact and completely separate from call control.

The Phase 2 **outgoing-only** cellular call bridge uses no root, no Linux kernel module, and no unauthenticated TCP relay port:

1. **Packaging & opt-in activation (`scripts/build-apk.sh`, `GuestFiles.java`, `Kernel.java`, `tools/fwprep/launchd.go`)**
   - `idroid-callservices` is packaged in its own `assets/callservices/` directory (separate from `assets/daemons/`), mirroring `assets/cellular/`.
   - `GuestFiles.install()` installs `/usr/libexec/idroid-callservices` only on `Device.PHONE` when `CallLink.optedIn(c)` and `CallLink.granted(c)` are true and safe boot is off; otherwise it deletes the binary so `fwprep` removes the launchd job and nothing runs.
   - Only the three NSXPC services needed for outgoing calling are registered (`callcapabilities`, `callprovidermanager`, `callstatecontroller`). Passive listeners for unrelated CallKit/FaceTime/history/VoIP services are omitted.

2. **Guest daemon (`guest/callservices/idroid-callservices.m`)**
   - Exits `0` immediately before registering any Mach service if `sysctl("net.idroid.call")` returns `ENOENT` (bridge disabled in kernel).
   - Maps captured iOS 27.2.1 (`24B156`) outgoing Phone selectors (`dialWithRequest:displayContext:`, `setUplinkMuted:forCallWithUniqueProxyIdentifier:`, `disconnectCurrentCallAndActivateHeld`, `disconnectCurrentCall`, `disconnectCallWithUniqueProxyIdentifier:`, `disconnectAllCalls`, and `pickLocalRouteWithUniqueIdentifier:shouldWaitUntilAvailable:routeSelectionProvenance:`) to fixed 96-byte `'ICLL'` frames written to `sysctl("net.idroid.call")`.
   - Enforces single-call ownership by `uniqueProxyIdentifier`: mute, hang-up, and speaker route commands for missing or mismatched UUIDs are dropped, and incoming call controls (`answerCallWithRequest:`) are omitted.
   - Reads Android call-state transitions from `sysctl("net.idroid.call.state")` on a background thread (ignoring unrelated `kStateRinging`) and notifies registered `TUCallServicesXPCClient` endpoints on terminal states to clear Call Ending when supported by the runtime protocol.
   - Advertises `receiver` and `speaker` `TURoute` entries only if `NSSecureCoding` succeeds on the target build (otherwise falls back to `@{}`).
   - Keeps FaceTime/video disabled (video `TUDialRequest` calls are rejected) and masks phone numbers (`***1234`) in logs.

3. **Host kernel link (`kernel/callbridge.{h,cpp}`, `kernel/hostlink.{h,cpp}`, `kernel/bsd_sysctl.cpp`, `kernel/main.cpp`, `kernel/proc.cpp`)**
   - Validates fixed 96-byte `'ICLL'` frames (magic, version, non-zero session and monotonic sequence, outgoing-only command kinds `kDial`/`kHangup`/`kMute`/`kSpeaker`, dial-character whitelist `[0-9+*#,;]`, NUL termination, zero reserved word). `kAnswer` and `kReject` are rejected.
   - Serves `--call-socket PATH` (only when enabled on a phone root) using `SO_PEERCRED` peer-UID verification matching `torch`/`battery`/`wifi` links.
   - Rejects commands when the bridge is disabled (`ENOENT`), when Android is disconnected (`ENODEV`), on invalid/replayed frames (`EINVAL`), or when the 16-slot command queue is full (`EAGAIN`). Clears pending commands on disconnect so a reconnect never replays stale dials, and emits a synthetic `kDisconnected` state if the link drops mid-call.
   - Exposes root-only, phone-only sysctls `net.idroid.call` (`0x1ff7`, write-only command submission) and `net.idroid.call.state` (`0x1ff6`, blocking state wait).

4. **Android host bridge (`app/src/dev/idroid/panel/CallLink.java`)**
   - Off by default behind Settings → Hardware → **Phone call bridge** (`call-bridge` preference). Enabling it requests `READ_PHONE_STATE`, `CALL_PHONE`, and `ANSWER_PHONE_CALLS` at runtime (`MODIFY_AUDIO_SETTINGS` is a normal permission). Takes effect on the next iOS boot.
   - Connects over the app-private `files/call.sock` Unix socket, checks peer UID, validates headers, replays, and dial characters, and tracks strict ownership (`ownedOutgoing`, `activeCallSession`, `activeNumber`):
     - Rejects `kDial` with `kFailed` if Android's telephony state is not `CALL_STATE_IDLE` or if an iDroid outgoing call is already active.
     - Ignores `CALL_STATE_RINGING` and ignores `CALL_STATE_OFFHOOK` / `CALL_STATE_IDLE` when `!ownedOutgoing`, so unrelated Android calls are never reported or touched.
     - Accepts `kHangup`, `kMute`, and `kSpeaker` only when `ownedOutgoing` is true, `session == activeCallSession`, and any non-empty number matches `activeNumber`.
     - Restores mute/speaker when an owned call returns to idle.
   - **Optional default Phone app mode (`ROLE_DIALER` / `IdroidInCallService.java`, `DialerActivity.java`, `InCallActivity.java`)**
     - Accessible via Settings → Hardware → **Default Phone app**. When set as Android's default dialer, outgoing calls placed by iOS Phone are matched in `IdroidInCallService.onCallAdded()` by direction, handle, and timestamp so Android's dialer UI does **not** pop up and controls (`disconnect`, `setMuted`, `requestCallEndpointChange`/`setAudioRoute`) bind to that exact `android.telecom.Call` object.
     - Incoming, waiting, and non-iOS calls stay strictly separate and are surfaced via a call notification and `InCallActivity`.

## Testing

- Unit test: `tests/host/callbridgetest.cpp` (registered in `scripts/test-host.sh` and `scripts/test_host_wrapper.py`).
- Test calls on hardware should use non-emergency reserved numbers (e.g. `5550100`) or a second phone you own.
- Verify on device that an unrelated Android call is unaffected by guest controls.
- Installing a new CI-signed APK over an earlier build with a different ephemeral key triggers `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; back up `files/root` before uninstalling if you want to preserve guest data.
