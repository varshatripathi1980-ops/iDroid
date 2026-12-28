#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds and runs the host-side tests (tests/host) on the device, or on this machine with
# IDROID_TARGET=local (scripts/device.sh). Only there may a build/host/ binary brought from
# another machine's build be run, where there is no NDK (it has none for arm64 Linux).
#   scripts/test-host.sh [build]    build: only builds (for another machine to run)
set -e
cd "$(dirname "$0")/.."
# The shell tools test needs no cross build: it runs here, on the host.
sh tests/host/triagelogtest.sh

# Keep these lists one test per line so concurrent PRs adding host tests do not
# collide on a single line. PREBUILT_TESTS is sorted; HOST_TESTS preserves the
# original execution order, and locktest stays last at run time because callers
# check its final "done" line.
PREBUILT_TESTS="
  bluetoothaudiotest
  bluetoothtest
  bsdlocktest
  bsdproctest
  countertest
  credtest
  darwintest
  deviceidtest
  displaygeometrytest
  displayreleasetest
  gpuperftest
  iokittest
  isacompattest
  keventdeletetest
  keventservicetest
  keygrabtest
  locktest
  logtest
  memwarmtest
  objectlisttest
  pathtest
  proclifecycle
  procsignaltest
  airdropenvtest
  procstatparsetest
  rcpc2test
  readaheadtest
  scalertest
  scalertransfertest
  semtest
  sysvsemtest
  sysvshmtest
  stattest
  surfaceexittest
  threadinfotest
  torchtest
  vulkanadapttest
  vulkanshimtest
  waittest
"

HOST_TESTS="
  machotest
  loaderheadertest
  pathtest
  credtest
  darwintest
  proccredtest
  fdtest
  proclifecycle
  procsignaltest
  airdropenvtest
  waittest
  rlimittest
  socktest
  netiftest
  stattest
  bsdproctest
  procstatparsetest
  xattrtest
  bundletest
  bluetoothtest
  bluetoothaudiotest
  audiolinktest
  torchtest
  wifitest
  fileporttest
  sensorstest
  batterytest
  cellulartest
  callbridgetest
  msgtest
  psettest
  kcdatatest
  memobjtest
  memobjsparsetest
  memobjsnapshotpintest
  memobjsharedsnapshottest
  identitytest
  deviceidtest
  iokittest
  scalertest
  signtest
  sigpendingtest
  personatest
  semtest
  sysvsemtest
  sysvshmtest
  codesigntest
  vmforktest
  knownfiletest
  sigwaittest
  sysctltest
  framehinttest
  gpulocktest
  frametracetest
  framepacetest
  swapimagestest
  peerwatchtest
  objectlisttest
  keventidletest
  signalkevtest
  keventdeletetest
  keventservicetest
  vulkanadapttest
  vulkanshimtest
  gpuperftest
  memwarmtest
  readaheadtest
  cputopotest
  iosurfacetest
  surfaceexittest
  avcseektest
  avctest
  bsdlocktest
  carplaytouchtest
  videosurfacetest
  plainformtest
  isacompattest
  rcpc2test
  panelreadtest
  logtest
  displaysockettest
  regiontest
  akstest
  acmtest
  commpagetest
  countertest
  aiotest
  shareabletest
  threadinfotest
  tsdtest
  pacgatest
  shmtest
  lockreusetest
  inocachetest
  procpathtest
  fchmodexttest
  semopentest
  displayrefreshtest
  displaygatetest
  displayeventstest
  displaygeometrytest
  displayreleasetest
  keygrabtest
  scalertransfertest
  clipboardrestoretest
  coalitionpolicytest
  systemeventtest
  diskimagetest
  dirstatstest
  methodreplytest
  mmaptailtest
  workqueue_pending
  sandboxtest
  owncontainertest
  keventactivetest
  keventvnodetest
  fseventsidtest
  vmfixedclaimtest
  qosnicetest
  pthreadcanceltest
  stacklayouttest
"

have_prebuilt_tests() {
  for t in $PREBUILT_TESTS; do
    [ -f "build/host/$t" ] || return 1
  done
}

chmod_host_tests() {
  set --
  for t in $HOST_TESTS locktest; do
    set -- "$@" "build/host/$t"
  done
  chmod 755 "$@"
}

push_host_tests() {
  set --
  for t in $HOST_TESTS locktest; do
    set -- "$@" "build/host/$t"
  done
  adb push -q "$@" /data/local/tmp/idroid/ >/dev/null
}

export ANDROID_SERIAL="${ANDROID_SERIAL:-emulator-5554}"
SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
CXX="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin 2>/dev/null | head -1)/clang++"
TARGET="${IDROID_TARGET:-shell}"
case "$TARGET" in
  shell|app|local) ;;
  *) echo "IDROID_TARGET=$TARGET: shell, app or local" >&2; exit 1 ;;
esac
mkdir -p build/host
JOBS="${JOBS:-$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)}"
PIDS=""
NJOBS=0
wait_pool() {
  pool_fail=0
  for p in $PIDS; do
    wait "$p" || pool_fail=1
  done
  PIDS=""
  NJOBS=0
  [ "$pool_fail" = 0 ] || exit 1
}
spawn() {
  "$@" &
  PIDS="$PIDS $!"
  NJOBS=$((NJOBS + 1))
  if [ "$NJOBS" -ge "$JOBS" ]; then
    wait_pool
  fi
}
OBJ="$(mktemp -d)"
trap 'rm -rf "$OBJ"' EXIT
if [ -x "$CXX" ]; then
  # Compile each shared kernel source once in parallel, then build all host tests in parallel.
  # --gc-sections: each test calls into the kernel's own files and drops what it does not use.
  KFLAGS="--target=aarch64-linux-android33 -std=gnu++20 -O2 -fno-exceptions -fno-rtti -ffunction-sections -fdata-sections -pthread"
  for k in bsd_aio bsd_fd bsd_fs bsd_lock bsd_net bsd_proc callbridge cellular commpage counter cred darwin device_id diskimage fileport fsevents hostlink \
           identity iokit iosurface ipc kcdata kevent log memobj mig path proc rlimit sandbox scaler sem sensors shm signals \
           sysv_sem sysv_shm torch vm wifi; do
    # shellcheck disable=SC2086
    spawn "$CXX" $KFLAGS -c "kernel/$k.cpp" -o "$OBJ/$k.o"
  done
  wait_pool
  link_test() {
    out="$1"; shift
    # shellcheck disable=SC2086
    spawn "$CXX" $KFLAGS -static -Wl,--gc-sections "$@" -o "build/host/$out"
  }
  link_test locktest       tests/host/locktest.cpp "$OBJ/commpage.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/bsd_lock.o" "$OBJ/proc.o" "$OBJ/darwin.o"
  link_test bsdlocktest    tests/host/bsdlocktest.cpp "$OBJ/bsd_lock.o" "$OBJ/darwin.o"
  link_test proclifecycle  -Wl,--wrap=waitid -Wl,--wrap=waitpid -Wl,--wrap=wait4 tests/host/proclifecycle.cpp "$OBJ/fileport.o" "$OBJ/kevent.o" "$OBJ/commpage.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/log.o" "$OBJ/sysv_sem.o" "$OBJ/sysv_shm.o"
  link_test procsignaltest -Wl,--wrap=kill,--wrap=fopen,--wrap=clock_gettime tests/host/procsignaltest.cpp "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/log.o"
  link_test airdropenvtest tests/host/airdropenvtest.cpp "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/commpage.o"
  link_test lockreusetest  tests/host/lockreusetest.cpp "$OBJ/counter.o"
  link_test waittest       tests/host/waittest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test rlimittest     tests/host/rlimittest.cpp "$OBJ/rlimit.o"
  link_test semtest        tests/host/semtest.cpp "$OBJ/sem.o" "$OBJ/shm.o"
  link_test sysvsemtest    tests/host/sysvsemtest.cpp "$OBJ/sysv_sem.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o"
  link_test sysvshmtest    tests/host/sysvshmtest.cpp "$OBJ/sysv_shm.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o"
  link_test bsdproctest    tests/host/bsdproctest.cpp "$OBJ/bsd_proc.o"
  link_test procstatparsetest tests/host/procstatparsetest.cpp
  link_test pathtest       tests/host/pathtest.cpp "$OBJ/path.o" "$OBJ/darwin.o"
  link_test credtest       tests/host/credtest.cpp "$OBJ/cred.o"
  link_test darwintest     tests/host/darwintest.cpp "$OBJ/darwin.o"
  link_test bluetoothtest  tests/host/bluetoothtest.cpp kernel/bluetooth.cpp
  link_test bluetoothaudiotest -Wl,-z,separate-code tests/host/bluetoothaudiotest.cpp kernel/bluetooth_audio.cpp \
    "$OBJ/fileport.o" "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/log.o"
  link_test proccredtest   -Wl,--wrap=_ZN6idroid4cred7set_idsERNS0_3IdsENS0_5WhichEjjb \
                          -Wl,--wrap=_ZN6idroid3shm4Lock4lockEv \
                          tests/host/proccredtest.cpp "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test fdtest         tests/host/fdtest.cpp "$OBJ/bsd_fd.o" "$OBJ/darwin.o" "$OBJ/path.o"
  link_test socktest       -Wl,--wrap=unlink,--wrap=fopen,--wrap=sendmsg,--wrap=getifaddrs,--wrap=setsockopt tests/host/socktest.cpp "$OBJ/bsd_net.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o"
  link_test netiftest      tests/host/netiftest.cpp kernel/bsd_if.cpp "$OBJ/device_id.o" "$OBJ/darwin.o"
  link_test stattest       tests/host/stattest.cpp "$OBJ/darwin.o" "$OBJ/path.o"
  link_test xattrtest      tests/host/xattrtest.cpp "$OBJ/darwin.o" "$OBJ/path.o"
  link_test bundletest     tests/host/bundletest.cpp "$OBJ/darwin.o" "$OBJ/path.o" "$OBJ/log.o"
  link_test fileporttest   -Wl,-z,separate-code tests/host/fileporttest.cpp "$OBJ/fileport.o" "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/log.o"
  link_test audiolinktest  tests/host/audiolinktest.cpp "$OBJ/hostlink.o"
  link_test torchtest      -Wl,-z,separate-code tests/host/torchtest.cpp "$OBJ/torch.o" "$OBJ/hostlink.o" "$OBJ/callbridge.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test wifitest       -Wl,-z,separate-code tests/host/wifitest.cpp "$OBJ/wifi.o" "$OBJ/hostlink.o" "$OBJ/callbridge.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test sensorstest    tests/host/sensorstest.cpp "$OBJ/sensors.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test batterytest    tests/host/batterytest.cpp kernel/battery.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test cellulartest   tests/host/cellulartest.cpp "$OBJ/cellular.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/log.o"
  link_test callbridgetest tests/host/callbridgetest.cpp "$OBJ/callbridge.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/log.o"
  link_test machotest      tests/host/machotest.cpp
  link_test loaderheadertest tests/host/loaderheadertest.cpp
  link_test msgtest        tests/host/msgtest.cpp "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test psettest       tests/host/psettest.cpp "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test kcdatatest     tests/host/kcdatatest.cpp "$OBJ/kcdata.o" "$OBJ/ipc.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test memobjtest     -DIDROID_MEMOBJ_REAL_VM -Wl,--wrap=mmap,--wrap=fallocate tests/host/memobjtest.cpp "$OBJ/memobj.o" "$OBJ/vm.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test memobjsparsetest tests/host/memobjsparsetest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test memobjsnapshotpintest tests/host/memobjsnapshotpintest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test memobjsharedsnapshottest tests/host/memobjsharedsnapshottest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test identitytest   tests/host/identitytest.cpp "$OBJ/identity.o" "$OBJ/path.o" "$OBJ/darwin.o"
  link_test deviceidtest   tests/host/deviceidtest.cpp "$OBJ/device_id.o" "$OBJ/path.o" "$OBJ/darwin.o"
  link_test iokittest      tests/host/iokittest.cpp "$OBJ/iokit.o" "$OBJ/device_id.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/log.o"
  link_test scalertest     tests/host/scalertest.cpp "$OBJ/scaler.o" "$OBJ/log.o"
  link_test signtest       tests/host/signtest.cpp
  link_test sigpendingtest tests/host/sigpendingtest.cpp
  link_test personatest    tests/host/personatest.cpp
  link_test codesigntest   tests/host/codesigntest.cpp
  link_test knownfiletest tests/host/knownfiletest.cpp
  link_test sigwaittest    tests/host/sigwaittest.cpp
  link_test sysctltest     tests/host/sysctltest.cpp kernel/entry.S
  link_test framehinttest  tests/host/framehinttest.cpp -ldl
  link_test gpulocktest    tests/host/gpulocktest.cpp kernel/gpu.cpp
  link_test frametracetest tests/host/frametracetest.cpp
  link_test framepacetest  tests/host/framepacetest.cpp
  link_test swapimagestest tests/host/swapimagestest.cpp
  link_test peerwatchtest  tests/host/peerwatchtest.cpp
  link_test objectlisttest tests/host/objectlisttest.cpp
  link_test tsdtest        tests/host/tsdtest.cpp
  link_test pacgatest      tests/host/pacgatest.cpp kernel/pacga.cpp
  link_test keventidletest tests/host/keventidletest.cpp "$OBJ/kevent.o" "$OBJ/commpage.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/log.o"
  link_test signalkevtest tests/host/signalkevtest.cpp "$OBJ/kevent.o" "$OBJ/commpage.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/log.o"
  link_test keventdeletetest tests/host/keventdeletetest.cpp
  link_test keventservicetest tests/host/keventservicetest.cpp "$OBJ/kevent.o"
  spawn "$(dirname "$CXX")/clang" --target=aarch64-linux-android33 -std=gnu11 -O2 -static \
    tests/host/vulkanadapttest.c -o build/host/vulkanadapttest
  spawn "$(dirname "$CXX")/clang" --target=aarch64-linux-android33 -std=gnu11 -O2 -static \
    tests/host/vulkanshimtest.c -o build/host/vulkanshimtest
  link_test gpuperftest    tests/host/gpuperftest.cpp
  link_test memwarmtest    tests/host/memwarmtest.cpp
  link_test readaheadtest  tests/host/readaheadtest.cpp
  link_test cputopotest    tests/host/cputopotest.cpp
  link_test iosurfacetest  tests/host/iosurfacetest.cpp "$OBJ/iosurface.o"
  link_test surfaceexittest -Wl,--wrap=waitid -Wl,--wrap=waitpid -Wl,--wrap=wait4 tests/host/surfaceexittest.cpp "$OBJ/iosurface.o" "$OBJ/fileport.o" "$OBJ/kevent.o" "$OBJ/commpage.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/log.o" "$OBJ/sysv_sem.o" "$OBJ/sysv_shm.o"
  link_test avcseektest     tests/host/avcseektest.cpp
  link_test avctest         tests/host/avctest.cpp
  link_test carplaytouchtest tests/host/carplaytouchtest.cpp
  link_test videosurfacetest tests/host/videosurfacetest.cpp kernel/bsd.cpp "$OBJ/log.o"
  link_test plainformtest  tests/host/plainformtest.cpp
  link_test isacompattest  -Wl,--wrap=getauxval tests/host/isacompattest.cpp kernel/isa_compat.cpp kernel/entry.S kernel/pacga.cpp
  link_test rcpc2test      -Wl,--wrap=getauxval tests/host/rcpc2test.cpp kernel/isa_compat.cpp kernel/entry.S kernel/pacga.cpp
  link_test panelreadtest  tests/host/panelreadtest.cpp
  link_test logtest        tests/host/logtest.cpp "$OBJ/log.o"
  link_test displaysockettest tests/host/displaysockettest.cpp
  link_test regiontest     tests/host/regiontest.cpp
  link_test akstest        tests/host/akstest.cpp
  link_test acmtest        tests/host/acmtest.cpp
  link_test commpagetest   tests/host/commpagetest.cpp "$OBJ/commpage.o" "$OBJ/counter.o"
  link_test countertest    tests/host/countertest.cpp "$OBJ/counter.o"
  link_test aiotest        tests/host/aiotest.cpp "$OBJ/bsd_aio.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o"
  link_test shareabletest  tests/host/shareabletest.cpp "$OBJ/vm.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test vmforktest     tests/host/vmforktest.cpp "$OBJ/vm.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test vmfixedclaimtest tests/host/vmfixedclaimtest.cpp "$OBJ/vm.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test threadinfotest tests/host/threadinfotest.cpp "$OBJ/mig.o" "$OBJ/signals.o"
  link_test shmtest        tests/host/shmtest.cpp "$OBJ/shm.o" "$OBJ/counter.o"
  link_test inocachetest   -Wl,--wrap=setxattr -Wl,--wrap=getxattr tests/host/inocachetest.cpp "$OBJ/bsd_fs.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o"
  link_test procpathtest   tests/host/procpathtest.cpp "$OBJ/proc.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/commpage.o"
  link_test fchmodexttest  tests/host/fchmodexttest.cpp "$OBJ/bsd_fs.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/commpage.o"
  link_test semopentest    tests/host/semopentest.cpp "$OBJ/bsd_fs.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/commpage.o"
  link_test displayrefreshtest tests/host/displayrefreshtest.cpp
  link_test displaygatetest tests/host/displaygatetest.cpp
  link_test displayeventstest tests/host/displayeventstest.cpp
  # The app's display code, included whole; section GC drops its JNI entry points, and the
  # release test counts worker starts through a wrapped pthread_create.
  spawn "$(dirname "$CXX")/clang" --target=aarch64-linux-android33 -std=gnu11 -O2 -static \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/displaygeometrytest.c -o build/host/displaygeometrytest
  spawn "$(dirname "$CXX")/clang" --target=aarch64-linux-android33 -std=gnu11 -O2 -static \
    -ffunction-sections -fdata-sections -Wl,--gc-sections,--wrap=pthread_create \
    tests/host/displayreleasetest.c -o build/host/displayreleasetest
  spawn "$(dirname "$CXX")/clang" --target=aarch64-linux-android33 -std=gnu11 -O2 -static \
    tests/host/keygrabtest.c -o build/host/keygrabtest
  link_test scalertransfertest tests/host/scalertransfertest.cpp "$OBJ/scaler.o"
  link_test clipboardrestoretest tests/host/clipboardrestoretest.cpp
  link_test coalitionpolicytest tests/host/coalitionpolicytest.cpp "$OBJ/proc.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/commpage.o"
  link_test systemeventtest tests/host/systemeventtest.cpp
  link_test diskimagetest  -Wl,--wrap=opendir tests/host/diskimagetest.cpp "$OBJ/diskimage.o" "$OBJ/bsd_fs.o" "$OBJ/sandbox.o" "$OBJ/identity.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/commpage.o"
  link_test dirstatstest   tests/host/dirstatstest.cpp "$OBJ/bsd_fs.o" "$OBJ/sandbox.o" "$OBJ/identity.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/commpage.o"
  link_test methodreplytest tests/host/methodreplytest.cpp
  link_test mmaptailtest tests/host/mmaptailtest.cpp
  link_test workqueue_pending tests/host/workqueue_pending.cpp
  link_test sandboxtest    tests/host/sandboxtest.cpp
  link_test owncontainertest tests/host/owncontainertest.cpp "$OBJ/bsd_fs.o" "$OBJ/sandbox.o" "$OBJ/path.o" "$OBJ/darwin.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/proc.o" "$OBJ/cred.o" "$OBJ/commpage.o"
  link_test keventactivetest tests/host/keventactivetest.cpp
  link_test keventvnodetest tests/host/keventvnodetest.cpp
  link_test fseventsidtest -Wl,--wrap=sendto tests/host/fseventsidtest.cpp "$OBJ/fsevents.o" "$OBJ/shm.o" "$OBJ/counter.o" "$OBJ/darwin.o" "$OBJ/log.o"
  link_test qosnicetest    tests/host/qosnicetest.cpp
  link_test pthreadcanceltest tests/host/pthreadcanceltest.cpp
  link_test stacklayouttest tests/host/stacklayouttest.cpp
  wait_pool
  rm -rf "$OBJ"
elif [ "$1" = build ] || [ "$TARGET" != local ]; then
  echo "test-host.sh: no NDK ($NDK)" >&2
  exit 1
elif ! have_prebuilt_tests; then
  echo "test-host.sh: no NDK ($NDK) and no build/host binaries from another machine" >&2
  exit 1
fi
# Artifacts downloaded from another machine lose their execute bits; restore them before
# checking which binaries still need to be built locally.
if [ "$TARGET" = local ]; then
  for b in build/host/*; do
    [ -f "$b" ] && chmod 755 "$b"
  done
fi
# fdtest, xattrtest and machotest need nothing of Android: without the NDK, this machine builds them.
if [ "$TARGET" = local ] && [ ! -x build/host/fdtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/fdtest.cpp kernel/bsd_fd.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/fdtest
fi
# rlimittest needs nothing of Android either.
if [ "$TARGET" = local ] && [ ! -x build/host/rlimittest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/rlimittest.cpp kernel/rlimit.cpp -o build/host/rlimittest
fi
# socktest needs nothing of Android either.
if [ "$TARGET" = local ] && [ ! -x build/host/socktest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -Wl,--wrap=unlink,--wrap=fopen,--wrap=sendmsg,--wrap=getifaddrs,--wrap=setsockopt tests/host/socktest.cpp kernel/bsd_net.cpp kernel/shm.cpp kernel/counter.cpp kernel/darwin.cpp -o build/host/socktest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/memobjsparsetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/memobjsparsetest.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/memobjsparsetest
fi
# The route serializer uses the arm64 trap headers; run it with the native host tests.
if [ "$TARGET" = local ] && [ ! -x build/host/netiftest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/netiftest.cpp kernel/bsd_if.cpp kernel/device_id.cpp kernel/darwin.cpp -o build/host/netiftest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/fileporttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/fileporttest.cpp kernel/fileport.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp kernel/log.cpp -o build/host/fileporttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/loaderheadertest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/loaderheadertest.cpp -o build/host/loaderheadertest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/machotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/machotest.cpp -o build/host/machotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/xattrtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/xattrtest.cpp kernel/darwin.cpp kernel/path.cpp -o build/host/xattrtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/bundletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/bundletest.cpp kernel/darwin.cpp kernel/path.cpp kernel/log.cpp -o build/host/bundletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/msgtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/msgtest.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/msgtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/psettest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/psettest.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/psettest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/kcdatatest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/kcdatatest.cpp kernel/kcdata.cpp kernel/ipc.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/kcdatatest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/proccredtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -Wl,--wrap=_ZN6idroid4cred7set_idsERNS0_3IdsENS0_5WhichEjjb \
    -Wl,--wrap=_ZN6idroid3shm4Lock4lockEv \
    tests/host/proccredtest.cpp kernel/proc.cpp kernel/cred.cpp kernel/shm.cpp kernel/counter.cpp \
    -o build/host/proccredtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sensorstest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/sensorstest.cpp kernel/sensors.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/sensorstest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/batterytest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/batterytest.cpp kernel/battery.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/batterytest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/cellulartest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/cellulartest.cpp kernel/cellular.cpp kernel/shm.cpp kernel/counter.cpp kernel/log.cpp -o build/host/cellulartest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/callbridgetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/callbridgetest.cpp kernel/callbridge.cpp kernel/shm.cpp kernel/counter.cpp kernel/log.cpp -o build/host/callbridgetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/memobjsnapshotpintest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/memobjsnapshotpintest.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/memobjsnapshotpintest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/memobjsharedsnapshottest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/memobjsharedsnapshottest.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/memobjsharedsnapshottest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/memobjtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -DIDROID_MEMOBJ_REAL_VM -Wl,--wrap=mmap,--wrap=fallocate tests/host/memobjtest.cpp kernel/memobj.cpp kernel/vm.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/memobjtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/identitytest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/identitytest.cpp kernel/identity.cpp kernel/path.cpp kernel/darwin.cpp -o build/host/identitytest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/deviceidtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/deviceidtest.cpp kernel/device_id.cpp kernel/path.cpp kernel/darwin.cpp -o build/host/deviceidtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/signtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/signtest.cpp -o build/host/signtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sigpendingtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/sigpendingtest.cpp -o build/host/sigpendingtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/personatest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/personatest.cpp -o build/host/personatest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/codesigntest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/codesigntest.cpp -o build/host/codesigntest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/knownfiletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/knownfiletest.cpp -o build/host/knownfiletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sigwaittest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/sigwaittest.cpp -o build/host/sigwaittest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sysctltest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/sysctltest.cpp kernel/entry.S -o build/host/sysctltest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/framehinttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/framehinttest.cpp -o build/host/framehinttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/frametracetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/frametracetest.cpp -o build/host/frametracetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/framepacetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/framepacetest.cpp -o build/host/framepacetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/swapimagestest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/swapimagestest.cpp -o build/host/swapimagestest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/peerwatchtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/peerwatchtest.cpp -o build/host/peerwatchtest
fi
# The GPU client's lock around a connection handshake, against a mock host in the test.
if [ "$TARGET" = local ] && [ ! -x build/host/gpulocktest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/gpulocktest.cpp kernel/gpu.cpp -o build/host/gpulocktest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventidletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventidletest.cpp kernel/kevent.cpp kernel/commpage.cpp kernel/counter.cpp kernel/darwin.cpp kernel/shm.cpp kernel/log.cpp \
    -o build/host/keventidletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/signalkevtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/signalkevtest.cpp kernel/kevent.cpp kernel/commpage.cpp kernel/counter.cpp kernel/darwin.cpp kernel/shm.cpp kernel/log.cpp \
    -o build/host/signalkevtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/gpuperftest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/gpuperftest.cpp -o build/host/gpuperftest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/memwarmtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/memwarmtest.cpp -o build/host/memwarmtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/readaheadtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/readaheadtest.cpp -o build/host/readaheadtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/cputopotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/cputopotest.cpp -o build/host/cputopotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/iosurfacetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/iosurfacetest.cpp kernel/iosurface.cpp -o build/host/iosurfacetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/avcseektest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/avcseektest.cpp -o build/host/avcseektest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/avctest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/avctest.cpp -o build/host/avctest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/carplaytouchtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/carplaytouchtest.cpp -o build/host/carplaytouchtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/videosurfacetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/videosurfacetest.cpp kernel/bsd.cpp kernel/log.cpp -o build/host/videosurfacetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/plainformtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/plainformtest.cpp -o build/host/plainformtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/panelreadtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/panelreadtest.cpp -o build/host/panelreadtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/displaysockettest ]; then
  "${CXX_HOST:-c++}" -std=gnu++17 -O2 -Wall -Wextra -Werror \
    tests/host/displaysockettest.cpp -o build/host/displaysockettest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/regiontest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/regiontest.cpp -o build/host/regiontest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/akstest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/akstest.cpp -o build/host/akstest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/acmtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/acmtest.cpp -o build/host/acmtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/audiolinktest ]; then
    "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
      -ffunction-sections -fdata-sections -Wl,--gc-sections \
      tests/host/audiolinktest.cpp kernel/hostlink.cpp -o build/host/audiolinktest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/wifitest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/wifitest.cpp kernel/wifi.cpp kernel/hostlink.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/wifitest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/commpagetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/commpagetest.cpp kernel/commpage.cpp kernel/counter.cpp -o build/host/commpagetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/countertest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/countertest.cpp kernel/counter.cpp -o build/host/countertest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/aiotest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/aiotest.cpp kernel/bsd_aio.cpp kernel/shm.cpp kernel/counter.cpp kernel/darwin.cpp -o build/host/aiotest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/shareabletest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/shareabletest.cpp kernel/vm.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/shareabletest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/vmforktest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/vmforktest.cpp kernel/vm.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/vmforktest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/vmfixedclaimtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/vmfixedclaimtest.cpp kernel/vm.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/vmfixedclaimtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/shmtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/shmtest.cpp kernel/shm.cpp kernel/counter.cpp -o build/host/shmtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/lockreusetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/lockreusetest.cpp kernel/counter.cpp -o build/host/lockreusetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventdeletetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventdeletetest.cpp -o build/host/keventdeletetest
fi
# Interleave two event collectors deterministically during a Mach lookup.
if [ "$TARGET" = local ] && [ ! -x build/host/keventservicetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventservicetest.cpp kernel/kevent.cpp -o build/host/keventservicetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/inocachetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/inocachetest.cpp kernel/bsd_fs.cpp kernel/path.cpp kernel/darwin.cpp kernel/shm.cpp kernel/counter.cpp \
    -Wl,--wrap=setxattr -Wl,--wrap=getxattr -o build/host/inocachetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/procpathtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/procpathtest.cpp kernel/proc.cpp kernel/path.cpp kernel/darwin.cpp kernel/shm.cpp kernel/counter.cpp kernel/commpage.cpp \
    -o build/host/procpathtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/fchmodexttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/fchmodexttest.cpp kernel/bsd_fs.cpp kernel/path.cpp kernel/darwin.cpp \
    kernel/shm.cpp kernel/counter.cpp kernel/proc.cpp kernel/cred.cpp kernel/commpage.cpp \
    -o build/host/fchmodexttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/semopentest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/semopentest.cpp kernel/bsd_fs.cpp kernel/path.cpp kernel/darwin.cpp \
    kernel/shm.cpp kernel/counter.cpp kernel/proc.cpp kernel/cred.cpp kernel/commpage.cpp \
    -o build/host/semopentest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/displayrefreshtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/displayrefreshtest.cpp -o build/host/displayrefreshtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/displaygatetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/displaygatetest.cpp -o build/host/displaygatetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/displayeventstest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/displayeventstest.cpp -o build/host/displayeventstest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/clipboardrestoretest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/clipboardrestoretest.cpp -o build/host/clipboardrestoretest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/coalitionpolicytest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/coalitionpolicytest.cpp kernel/proc.cpp kernel/shm.cpp kernel/counter.cpp \
    kernel/commpage.cpp -o build/host/coalitionpolicytest
fi
# systemeventtest needs nothing of the kernel beyond its own header.
if [ "$TARGET" = local ] && [ ! -x build/host/systemeventtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/systemeventtest.cpp -o build/host/systemeventtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/diskimagetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -Wl,--wrap=opendir tests/host/diskimagetest.cpp kernel/diskimage.cpp kernel/bsd_fs.cpp kernel/sandbox.cpp kernel/identity.cpp kernel/path.cpp kernel/darwin.cpp \
    kernel/shm.cpp kernel/counter.cpp kernel/proc.cpp kernel/cred.cpp kernel/commpage.cpp \
    -o build/host/diskimagetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/dirstatstest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/dirstatstest.cpp kernel/bsd_fs.cpp kernel/sandbox.cpp kernel/identity.cpp kernel/path.cpp kernel/darwin.cpp \
    kernel/shm.cpp kernel/counter.cpp kernel/proc.cpp kernel/cred.cpp kernel/commpage.cpp \
    -o build/host/dirstatstest
fi
# Portable method-reply layout regression; honor prebuilt host binaries.
if [ "$TARGET" = local ] && [ ! -x build/host/methodreplytest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/methodreplytest.cpp -o build/host/methodreplytest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/mmaptailtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/mmaptailtest.cpp -o build/host/mmaptailtest
fi
# Portable pending-order regression; no firmware or full kernel needed.
if [ "$TARGET" = local ] && [ ! -x build/host/workqueue_pending ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/workqueue_pending.cpp -o build/host/workqueue_pending
fi
if [ "$TARGET" = local ] && [ ! -x build/host/sandboxtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/sandboxtest.cpp -o build/host/sandboxtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/owncontainertest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/owncontainertest.cpp kernel/bsd_fs.cpp kernel/sandbox.cpp kernel/path.cpp kernel/darwin.cpp \
    kernel/shm.cpp kernel/counter.cpp kernel/proc.cpp kernel/cred.cpp kernel/commpage.cpp \
    -o build/host/owncontainertest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventactivetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventactivetest.cpp -o build/host/keventactivetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/keventvnodetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/keventvnodetest.cpp -o build/host/keventvnodetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/fseventsidtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -Wl,--wrap=sendto tests/host/fseventsidtest.cpp kernel/fsevents.cpp kernel/shm.cpp kernel/counter.cpp kernel/darwin.cpp kernel/log.cpp \
    -o build/host/fseventsidtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/qosnicetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/qosnicetest.cpp -o build/host/qosnicetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/pthreadcanceltest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    tests/host/pthreadcanceltest.cpp -o build/host/pthreadcanceltest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/stacklayouttest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/stacklayouttest.cpp -o build/host/stacklayouttest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/procstatparsetest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/procstatparsetest.cpp -o build/host/procstatparsetest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/bsdlocktest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/bsdlocktest.cpp kernel/bsd_lock.cpp kernel/darwin.cpp -o build/host/bsdlocktest
fi
# Exercise the native Linux workqueue and its guest upcall, with no firmware.
build_workqtest() {
  WQOBJ="$OBJ/workq"
  mkdir -p "$WQOBJ"
  for src in tests/host/workqtest.cpp kernel/entry.S kernel/*.cpp; do
    [ "$src" = kernel/main.cpp ] && continue
    o="$WQOBJ/$(basename "$src").o"
    set -- "$@" "$o"
    spawn "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -fno-stack-protector -c "$src" -o "$o"
  done
  wait_pool
  "${CXX_HOST:-c++}" -static "$@" -o build/host/workqtest
  rm -rf "$WQOBJ"
}
if [ "$TARGET" = local ] && [ ! -x build/host/workqtest ]; then
  build_workqtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/tsdtest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti -static -pthread \
    -ffunction-sections -fdata-sections -Wl,--gc-sections \
    tests/host/tsdtest.cpp -o build/host/tsdtest
fi
if [ "$TARGET" = local ] && [ ! -x build/host/pacgatest ]; then
  "${CXX_HOST:-c++}" -std=gnu++20 -O2 -fno-exceptions -fno-rtti \
    tests/host/pacgatest.cpp kernel/pacga.cpp -o build/host/pacgatest
fi
[ "$1" = build ] && exit 0
if [ "$TARGET" = local ]; then
  rm -rf "$OBJ"
  . scripts/device.sh
  chmod_host_tests
  for t in $HOST_TESTS; do
    "build/host/$t"
  done
  build/host/workqtest
  set -- build/host/locktest
else
  push_host_tests
  for t in $HOST_TESTS; do
    adb shell "/data/local/tmp/idroid/$t"
  done
  set -- adb shell /data/local/tmp/idroid/locktest
fi

# Earlier tests also print "done". Check only locktest's stdout and keep its exit status.
lock_log=$(mktemp)
trap 'rm -rf "$OBJ" "$lock_log"' EXIT
status=0
"$@" >"$lock_log" || status=$?
cat "$lock_log"
[ "$status" -eq 0 ] || exit "$status"
cr=$(printf '\r')
if LC_ALL=C grep -Fxq -e done -e "done$cr" "$lock_log"; then
  exit 0
fi
echo "test-host.sh: locktest did not print done" >&2
exit 1
