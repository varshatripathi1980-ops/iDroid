# CallKit bridge target

Primary validation devices

- Redmi Note 13 5G, 6 GB / 128 GB (Android 15, HyperOS 3.0.5.0)
- OnePlus Nord CE5 (`CPH2717` / `OP613BL1`, MediaTek `MT6897`, ~7.3 GiB RAM, Android 16 SDK 36, `CPH2717_16.0.5.1301(EX01)`)
- iOS guest 27.2.1 (`24B156`)
- Base revision `648bf35b`

The beta already has a read-only SIM-status transport (`kernel/cellular.*`, `app/.../CellularLink.java`, and `guest/cellular/idroid-cellular.m`). That transport remains intact and completely separate from call control.

The Phase 2 outgoing cellular call bridge uses no root, no Linux kernel module, and no unauthenticated TCP relay port:

1. **Guest daemon (`guest/callservices/idroid-callservices.m`)**
   - Hosts `NSXPCListener` services for `callstatecontroller`, `callprovidermanager` (`com.apple.coretelephony` `TUCallProvider`), and `callcapabilities` (`TUCallCapabilitiesState` with telephony enabled and all FaceTime/relay/emergency flags disabled), plus passive raw-XPC listeners for the remaining `callservicesd.plist` services.
   - Maps live-captured iOS 27.2.1 (`24B156`) outgoing Phone selectors (`dialWithRequest:displayContext:`, `setUplinkMuted:forCallWithUniqueProxyIdentifier:`, `disconnectCurrentCallAndActivateHeld`, `disconnectCurrentCall`, `disconnectCallWithUniqueProxyIdentifier:`, `disconnectAllCalls`, `answerCallWithRequest:`, and `TURouteControllerActions` speaker selection) to fixed 96-byte `'ICLL'` frames written to `sysctl("net.idroid.call")`.
   - Reads Android call-state transitions from `sysctl("net.idroid.call.state")` on a background thread and notifies registered `TUCallServicesXPCClient` anonymous endpoints (`registerAnonymousXPCEndpoint:`) to clear Call Ending when supported by the runtime protocol.
   - Advertises `receiver` and `speaker` `TURoute` entries only if `NSSecureCoding` succeeds on the target build (otherwise falls back to `@{}`).
   - Logs masked phone numbers (`***1234`) and runtime introspection details for `TUCallServicesXPCClient`, `TURouteControllerActions`, `TURoute`, and `TUProxyCall` to `/private/var/logs/idroid-callservices.log`.
   - Keeps FaceTime/video disabled (video `TUDialRequest` calls are rejected immediately).

2. **Host kernel link (`kernel/callbridge.{h,cpp}`, `kernel/hostlink.{h,cpp}`, `kernel/bsd_sysctl.cpp`, `kernel/main.cpp`, `kernel/proc.cpp`)**
   - Validates fixed 96-byte `'ICLL'` frames (magic, version, non-zero session and monotonic sequence, dial-character whitelist `[0-9+*#,;]`, NUL termination, zero reserved word).
   - Serves `--call-socket PATH` (only when enabled on a phone root) using `SO_PEERCRED` peer-UID verification matching `torch`/`battery`/`wifi` links.
   - Rejects commands when the bridge is disabled (`ENOENT`), when Android is disconnected (`ENODEV`), on invalid/replayed frames (`EINVAL`), or when the 16-slot command queue is full (`EAGAIN`). Clears pending commands on disconnect so a reconnect never replays stale dials, and emits a synthetic `kDisconnected` state if the link drops mid-call.
   - Exposes root-only, phone-only sysctls `net.idroid.call` (`0x1ff7`, write-only command submission) and `net.idroid.call.state` (`0x1ff6`, blocking state wait).

3. **Android host bridge (`app/src/dev/idroid/panel/CallLink.java`)**
   - Off by default behind Settings → Hardware → **Phone call bridge** (`call-bridge` preference). Enabling it requests `READ_PHONE_STATE`, `CALL_PHONE`, and `ANSWER_PHONE_CALLS` at runtime (`MODIFY_AUDIO_SETTINGS` is a normal permission). Takes effect on the next iOS boot.
   - Connects over the app-private `files/call.sock` Unix socket, checks peer UID, validates headers, replays, and dial characters, and executes:
     - `kDial` → `TelecomManager.placeCall("tel:<number>")`
     - `kAnswer` → `TelecomManager.acceptRingingCall()`
     - `kHangup` / `kReject` → `TelecomManager.endCall()` (API 28+; emits `kDisconnected` immediately if unavailable or `false`)
     - `kMute` → `AudioManager.setMicrophoneMute(...)`
     - `kSpeaker` → `AudioManager.setCommunicationDevice(...)` (API 31+) / `setSpeakerphoneOn(...)` (API < 31)
   - Streams `TelephonyCallback.CallStateListener` (API 31+) / `PhoneStateListener` (API < 31) transitions back as `kState` frames and restores mute/speaker when a call returns to idle.

## OnePlus Nord CE5 (`24B156`) verified milestones

- Dialing `5550100` on `46c9ba0f` opened the native iOS 27.2.1 dialer and Caller Screen (`callcapabilities` gatekeeper resolved) and logged:
  - `dialWithRequest:displayContext:` (`TUHandle` value read directly because `[handle description]` hashes it)
  - `shouldAllowRingingCallStatusIndicator:`
  - `enteredForegroundForCallWithUniqueProxyIdentifier:`
  - `setUplinkMuted:forCallWithUniqueProxyIdentifier:` (mute + unmute)
  - `disconnectCurrentCallAndActivateHeld`
- `localRoutesByUniqueIdentifier:` previously returned `@{}` (leaving Speaker inactive) and no callback was sent to `registerAnonymousXPCEndpoint:` (leaving "Call Ending" on screen). Both are wired in this phase.
- `MobilePhone` also queried `com.apple.commcenter.coretelephony.xpc` (`NSCocoaErrorDomain Code=4101`), owned by `com.apple.CommCenter`, which remains disabled and unclaimed.

## Testing

- Unit test: `tests/host/callbridgetest.cpp` (registered in `scripts/test-host.sh` and `scripts/test_host_wrapper.py`).
- Test calls on hardware should use non-emergency reserved numbers (e.g. `5550100`) or a second phone you own.
- Installing a new CI-signed APK over an earlier build with a different ephemeral key triggers `INSTALL_FAILED_UPDATE_INCOMPATIBLE`; back up `files/root` before uninstalling if you want to preserve guest data.

Official beta asset: https://github.com/tiann/iDroid/releases/download/beta/iDroid-beta.apk
