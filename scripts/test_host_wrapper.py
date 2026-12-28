# SPDX-License-Identifier: GPL-3.0-or-later

from __future__ import annotations

import os
import shlex
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from unittest.mock import patch


REPO_ROOT = Path(__file__).resolve().parent.parent
TEST_GUEST_SH = REPO_ROOT / "scripts" / "test-guest.sh"
TEST_HOST_SH = REPO_ROOT / "scripts" / "test-host.sh"

EXPECTED_HOST_ORDER = [
    "machotest",
    "loaderheadertest",
    "pathtest",
    "credtest",
    "darwintest",
    "proccredtest",
    "fdtest",
    "proclifecycle",
    "procsignaltest",
    "airdropenvtest",
    "waittest",
    "rlimittest",
    "socktest",
    "netiftest",
    "stattest",
    "bsdproctest",
    "procstatparsetest",
    "xattrtest",
    "bundletest",
    "bluetoothtest",
    "bluetoothaudiotest",
    "audiolinktest",
    "torchtest",
    "wifitest",
    "fileporttest",
    "sensorstest",
    "batterytest",
    "cellulartest",
    "callbridgetest",
    "msgtest",
    "psettest",
    "kcdatatest",
    "memobjtest",
    "memobjsparsetest",
    "memobjsnapshotpintest",
    "memobjsharedsnapshottest",
    "identitytest",
    "deviceidtest",
    "iokittest",
    "scalertest",
    "signtest",
    "sigpendingtest",
    "personatest",
    "semtest",
    "sysvsemtest",
    "sysvshmtest",
    "codesigntest",
    "vmforktest",
    "knownfiletest",
    "sigwaittest",
    "sysctltest",
    "framehinttest",
    "gpulocktest",
    "frametracetest",
    "framepacetest",
    "swapimagestest",
    "peerwatchtest",
    "objectlisttest",
    "keventidletest",
    "signalkevtest",
    "keventdeletetest",
    "keventservicetest",
    "vulkanadapttest",
    "vulkanshimtest",
    "gpuperftest",
    "memwarmtest",
    "readaheadtest",
    "cputopotest",
    "iosurfacetest",
    "surfaceexittest",
    "avcseektest",
    "avctest",
    "bsdlocktest",
    "carplaytouchtest",
    "videosurfacetest",
    "plainformtest",
    "isacompattest",
    "rcpc2test",
    "panelreadtest",
    "logtest",
    "displaysockettest",
    "regiontest",
    "akstest",
    "acmtest",
    "commpagetest",
    "countertest",
    "aiotest",
    "shareabletest",
    "threadinfotest",
    "tsdtest",
    "pacgatest",
    "shmtest",
    "lockreusetest",
    "inocachetest",
    "procpathtest",
    "fchmodexttest",
    "semopentest",
    "displayrefreshtest",
    "displaygatetest",
    "displayeventstest",
    "displaygeometrytest",
    "displayreleasetest",
    "keygrabtest",
    "scalertransfertest",
    "clipboardrestoretest",
    "coalitionpolicytest",
    "systemeventtest",
    "diskimagetest",
    "dirstatstest",
    "methodreplytest",
    "mmaptailtest",
    "workqueue_pending",
    "sandboxtest",
    "owncontainertest",
    "keventactivetest",
    "keventvnodetest",
    "fseventsidtest",
    "vmfixedclaimtest",
    "qosnicetest",
    "pthreadcanceltest",
    "stacklayouttest",
    "workqtest",
    "locktest",
]


def write_executable(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")
    path.chmod(0o755)


class HostWrapperTest(unittest.TestCase):
    def make_workspace(
        self,
        *,
        failing_tests: set[str] | None = None,
        done_tests: set[str] | None = None,
        custom_test_host: str | None = None,
    ) -> tuple[Path, Path]:
        failing = failing_tests or set()
        printers = {"aiotest", "locktest"} if done_tests is None else done_tests

        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name) / "ws"
        (root / "scripts").mkdir(parents=True)
        shutil.copy2(TEST_GUEST_SH, root / "scripts" / "test-guest.sh")
        if custom_test_host is None:
            shutil.copy2(TEST_HOST_SH, root / "scripts" / "test-host.sh")
        else:
            write_executable(root / "scripts" / "test-host.sh", custom_test_host)

        write_executable(root / "scripts" / "run.sh", "#!/bin/sh\nprintf 'done\\n'\n")
        (root / "scripts" / "device.sh").write_text("", encoding="utf-8")
        write_executable(root / "tests" / "host" / "triagelogtest.sh", "#!/bin/sh\nexit 0\n")

        log_path = root / "exec.log"
        for name in EXPECTED_HOST_ORDER:
            lines = ["#!/bin/sh", f'printf "%s\\n" "{name}" >> "{log_path}"']
            if name in failing:
                lines.append("exit 1")
            else:
                if name in printers:
                    lines.append("printf 'done\\n'")
                lines.append("exit 0")
            write_executable(root / "build" / "host" / name, "\n".join(lines) + "\n")

        return root, log_path

    def run_guest_wrapper(self, root: Path, *args: str, cxx_host: Path | None = None) -> subprocess.CompletedProcess:
        env = {
            **os.environ,
            "IDROID_TARGET": "local",
            "IDROID_PREPARE": "skip",
            "ANDROID_NDK": str(root / "no-such-ndk"),
        }
        if cxx_host is not None:
            env["CXX_HOST"] = str(cxx_host)
        return subprocess.run(
            ["/bin/sh", str(root / "scripts" / "test-guest.sh"), *args],
            cwd=str(root),
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )

    def test_guest_requires_success_and_done(self):
        root, _ = self.make_workspace()
        for output in ("done", "not done"):
            for status in (0, 17):
                with self.subTest(output=output, status=status):
                    write_executable(root / "scripts" / "run.sh",
                                     f"#!/bin/sh\necho '{output}' >&2\nexit {status}\n")
                    res = self.run_guest_wrapper(root, "--no-host", "foundation")
                    passed = output == "done" and status == 0
                    self.assertEqual(res.returncode, 0 if passed else 1, res.stdout)
                    self.assertEqual(res.stdout.strip(),
                                     "ok      foundation" if passed else "FAILED  foundation")

    def test_host_execution_order_and_success(self):
        root, log_path = self.make_workspace()
        res = self.run_guest_wrapper(root)
        self.assertEqual(res.returncode, 0, res.stdout)
        self.assertIn("ok      locktest (host)", res.stdout)
        ran = log_path.read_text(encoding="utf-8").splitlines()
        self.assertEqual(ran, EXPECTED_HOST_ORDER)

    def test_host_ndk_selection(self):
        root, log_path = self.make_workspace()
        home = root / "home"
        sdk = root / "Android SDK"
        pinned = Path("ndk/29.0.14206865")
        default = home / "dev/env/android-sdk" / pinned
        override = root / "custom NDK"
        bin_dir = Path("toolchains/llvm/prebuilt/test/bin")
        calls = root / "compiler.log"
        for ndk in (default, sdk / pinned, override):
            for compiler in ("clang", "clang++"):
                write_executable(ndk / bin_dir / compiler, '#!/bin/sh\nprintf "%s\\n" "${0%/*}" >> compiler.log\n')

        env = dict(os.environ, HOME=str(home), IDROID_TARGET="local", JOBS="2")
        env.pop("ANDROID_HOME", None)
        env.pop("ANDROID_NDK", None)
        command = ["/bin/sh", "scripts/test-host.sh"]
        for settings, expected in (
            ({}, default),
            ({"ANDROID_HOME": str(sdk)}, sdk / pinned),
            ({"ANDROID_HOME": str(sdk), "ANDROID_NDK": str(override)}, override),
        ):
            with self.subTest(settings=settings):
                calls.write_text("", encoding="utf-8")
                res = subprocess.run(command + ["build"], cwd=root, env={**env, **settings},
                                     capture_output=True, text=True)
                self.assertEqual(res.returncode, 0, res.stderr)
                self.assertEqual(set(calls.read_text(encoding="utf-8").splitlines()),
                                 {str(expected / bin_dir)})
                self.assertFalse(log_path.exists())

        # A configured SDK without an NDK should still allow local prebuilts.
        calls.unlink()
        env["ANDROID_HOME"] = str(root / "missing SDK")
        res = subprocess.run(command, cwd=root, env=env, capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertFalse(calls.exists())
        self.assertEqual(log_path.read_text(encoding="utf-8").splitlines(), EXPECTED_HOST_ORDER)

    def test_missing_prebuilt_uses_native_fallback(self):
        root, log_path = self.make_workspace()
        for name in ("memobjsparsetest", "tsdtest", "workqtest"):
            (root / "build" / "host" / name).unlink()
        # The workqtest fallback links objects from the caller's temporary directory.
        tmpdir = root / "Build Temp"
        tmpdir.mkdir()
        (root / "kernel").mkdir()
        (root / "kernel" / "probe.cpp").touch()
        compiler = root / "native-compiler"
        program = f'#!/bin/sh\nprintf "%s\\n" "${{0##*/}}" >> {shlex.quote(str(log_path))}\n'
        write_executable(compiler, "#!/bin/sh\n"
                         "while [ \"$#\" -gt 0 ]; do\n"
                         "  if [ \"$1\" = -o ]; then shift; output=$1; break; fi\n"
                         '  case "$1" in *.o) [ -f "$1" ] || exit 2 ;; esac\n'
                         "  shift\n"
                         "done\n"
                         "[ -n \"${output:-}\" ] || exit 2\n"
                         f"printf '%s' {shlex.quote(program)} > \"$output\"\n"
                         "chmod 755 \"$output\"\n")
        with patch.dict(os.environ, TMPDIR=str(tmpdir)):
            res = self.run_guest_wrapper(root, cxx_host=compiler)
        self.assertEqual(res.returncode, 0, res.stdout)
        self.assertIn("ok      locktest (host)", res.stdout)
        self.assertEqual(log_path.read_text(encoding="utf-8").splitlines(), EXPECTED_HOST_ORDER)

    def test_machotest_failure_fails_even_when_aiotest_prints_done(self):
        root, _ = self.make_workspace(failing_tests={"machotest"})
        res = self.run_guest_wrapper(root)
        self.assertNotEqual(res.returncode, 0, res.stdout)
        self.assertIn("FAILED  locktest (host)", res.stdout)
        self.assertNotIn("ok      locktest (host)", res.stdout)

    def test_failure_after_aiotest_done_still_fails(self):
        root, _ = self.make_workspace(failing_tests={"shareabletest"})
        res = self.run_guest_wrapper(root)
        self.assertNotEqual(res.returncode, 0, res.stdout)
        self.assertIn("FAILED  locktest (host)", res.stdout)
        self.assertNotIn("ok      locktest (host)", res.stdout)

    def test_wrapper_checks_exit_status_when_aiotest_runs_before_failing_machotest(self):
        # Directly simulate a host runner where aiotest prints "done" first and machotest then fails.
        stub_runner = (
            "#!/bin/sh\n"
            "set -e\n"
            "build/host/aiotest\n"
            "build/host/machotest\n"
        )
        root, log_path = self.make_workspace(
            failing_tests={"machotest"},
            done_tests={"aiotest"},
            custom_test_host=stub_runner,
        )
        res = self.run_guest_wrapper(root)
        self.assertNotEqual(res.returncode, 0, res.stdout)
        self.assertIn("FAILED  locktest (host)", res.stdout)
        self.assertNotIn("ok      locktest (host)", res.stdout)
        self.assertEqual(
            log_path.read_text(encoding="utf-8").splitlines(),
            ["aiotest", "machotest"],
        )

    def test_wrapper_fails_when_host_runner_exits_zero_without_done(self):
        root, _ = self.make_workspace(done_tests=set())
        res = self.run_guest_wrapper(root)
        self.assertNotEqual(res.returncode, 0, res.stdout)
        self.assertIn("FAILED  locktest (host)", res.stdout)
        self.assertNotIn("ok      locktest (host)", res.stdout)

    def test_aiotest_done_cannot_mask_silent_locktest(self):
        root, log_path = self.make_workspace(done_tests={"aiotest"})
        res = self.run_guest_wrapper(root)
        self.assertNotEqual(res.returncode, 0, res.stdout)
        self.assertIn("FAILED  locktest (host)", res.stdout)
        self.assertEqual(log_path.read_text(encoding="utf-8").splitlines(), EXPECTED_HOST_ORDER)

    def test_remote_locktest_requires_own_marker_and_success(self):
        root, log_path = self.make_workspace(done_tests={"aiotest"})
        ndk = root / "ndk"
        tools = ndk / "toolchains/llvm/prebuilt/stub/bin"
        for compiler in ("clang", "clang++"):
            write_executable(tools / compiler, "#!/bin/sh\nexit 0\n")
        write_executable(tools / "adb", '#!/bin/sh\n'
                         '[ "$1" = push ] && exit 0\n'
                         '[ "$1" = shell ] || exit 2\n'
                         'exec "build/host/${2##*/}"\n')
        env = {**os.environ, "IDROID_TARGET": "shell", "ANDROID_NDK": str(ndk),
               "PATH": f"{tools}{os.pathsep}{os.environ['PATH']}", "JOBS": "2"}
        for output, status, expected in (
            ("", 0, 1), ("done\n", 0, 0), ("done\r\n", 0, 0), ("done\r\n", 17, 17),
            ("not done\r\n", 0, 1), ("done \r\n", 0, 1), ("done\r\r\n", 0, 1),
        ):
            with self.subTest(output=output, status=status):
                log_path.write_text("", encoding="utf-8")
                write_executable(root / "build/host/locktest", "#!/bin/sh\n"
                                 "echo locktest >> exec.log\n"
                                 "echo done >&2\n"
                                 f"printf '%s' {shlex.quote(output)}\nexit {status}\n")
                res = subprocess.run(["/bin/sh", "scripts/test-host.sh"], cwd=root,
                                     env=env, capture_output=True)
                self.assertEqual(res.returncode, expected, res)
                self.assertEqual(res.stdout, b"done\n" + output.encode())
                self.assertIn(b"done\n", res.stderr)
                self.assertEqual(b"test-host.sh: locktest did not print done" in res.stderr,
                                 expected == 1)
                self.assertEqual(log_path.read_text(encoding="utf-8").splitlines(),
                                 EXPECTED_HOST_ORDER[:-2] + ["locktest"])

        # No earlier LF marker may hide a CRLF mismatch in the outer wrapper.
        write_executable(root / "build/host/aiotest", "#!/bin/sh\nexit 0\n")
        write_executable(root / "build/host/locktest", "#!/bin/sh\nprintf 'done\\r\\n'\n")
        res = subprocess.run(["/bin/sh", "scripts/test-guest.sh"], cwd=root,
                             env={**env, "IDROID_TARGET": "app", "IDROID_PREPARE": "skip"},
                             capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res)
        self.assertIn("ok      locktest (host)", res.stdout)

    def test_host_cleans_up_temp_files(self):
        root, _ = self.make_workspace()
        tmpdir = root / "tmp"
        tmpdir.mkdir()
        env = {**os.environ, "IDROID_TARGET": "local", "ANDROID_NDK": str(root / "no-such-ndk"),
               "TMPDIR": str(tmpdir)}
        res = subprocess.run(["/bin/sh", "scripts/test-host.sh"], cwd=root,
                             env=env, capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertEqual(list(tmpdir.iterdir()), [])

    def test_guest_requires_exact_host_stdout_marker(self):
        for command in ("echo done >&2", "printf 'not done\\r\\n'", "printf 'done \\r\\n'"):
            with self.subTest(command=command):
                root, _ = self.make_workspace(custom_test_host=f"#!/bin/sh\n{command}\n")
                res = self.run_guest_wrapper(root)
                self.assertEqual(res.returncode, 1, res.stdout)
                self.assertIn("FAILED  locktest (host)", res.stdout)


if __name__ == "__main__":
    unittest.main()
