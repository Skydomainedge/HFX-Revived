#!/usr/bin/env python3
"""
HFX-Revived 16 KB Page-Size AVD bridge (delegates cleanly to D:/AndroidTestVM/vmctl).

Reuses the portable L0-L4 AndroidTestVM manager and read-only golden snapshot architecture
(--profile api36-ps16k-x86_64) without duplicating emulator/rollback logic in this workspace.
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import time


DEFAULT_TESTVM_HOME = pathlib.Path(r"D:\AndroidTestVM")
DEFAULT_PROFILE = "api36-ps16k-x86_64"


def resolve_testvm_home() -> pathlib.Path:
    env_home = os.environ.get("ANDROID_TESTVM_HOME")
    if env_home:
        p = pathlib.Path(env_home).expanduser().resolve()
        if (p / "vmctl" / "cli.py").is_file():
            return p
    if (DEFAULT_TESTVM_HOME / "vmctl" / "cli.py").is_file():
        return DEFAULT_TESTVM_HOME
    raise FileNotFoundError(
        "AndroidTestVM vmctl manager not found. Set ANDROID_TESTVM_HOME to the directory containing vmctl/cli.py."
    )


def run_vmctl(testvm_home: pathlib.Path, profile: str, extra_args: list[str]) -> subprocess.CompletedProcess[str]:
    env = os.environ.copy()
    env["ANDROID_TESTVM_HOME"] = str(testvm_home)
    cmd = [sys.executable, "-B", "-X", "utf8", str(testvm_home / "vmctl" / "cli.py"), "--profile", profile, *extra_args]
    # Use temp files rather than anonymous pipes so detached emulator grandchildren on Windows cannot hold stdout EOF open.
    out_fd, out_path = tempfile.mkstemp(prefix="hfx_vmctl_out_", suffix=".log")
    err_fd, err_path = tempfile.mkstemp(prefix="hfx_vmctl_err_", suffix=".log")
    try:
        with os.fdopen(out_fd, "wb") as fout, os.fdopen(err_fd, "wb") as ferr:
            proc = subprocess.Popen(cmd, cwd=str(testvm_home), env=env, stdout=fout, stderr=ferr, close_fds=True)
            rc = proc.wait()
        stdout = pathlib.Path(out_path).read_text(encoding="utf-8", errors="replace")
        stderr = pathlib.Path(err_path).read_text(encoding="utf-8", errors="replace")
        return subprocess.CompletedProcess(cmd, rc, stdout, stderr)
    finally:
        for p in (out_path, err_path):
            try:
                os.unlink(p)
            except OSError:
                pass


def run_smoke_apk(testvm_home: pathlib.Path, profile: str, apk_path: pathlib.Path, out_dir: pathlib.Path, restore: bool) -> int:
    if not apk_path.is_file():
        print(json.dumps({"ok": False, "error": f"APK not found: {apk_path}"}, ensure_ascii=False, indent=2))
        return 1
    out_dir.mkdir(parents=True, exist_ok=True)
    start_args = ["start", "--out-dir", str(out_dir)]
    if restore:
        start_args.extend(["--restore", "--verify-sha256"])

    st = run_vmctl(testvm_home, profile, start_args)
    if st.returncode != 0:
        print(st.stdout)
        print(st.stderr, file=sys.stderr)
        return st.returncode

    start_info = json.loads(st.stdout)
    serial = start_info.get("serial")
    if not serial:
        print(json.dumps({"ok": False, "error": "Missing emulator serial from vmctl start", "start": start_info}, indent=2))
        return 1

    adb = os.environ.get("ADB_BIN") or "adb"
    result: dict[str, object] = {
        "ok": False,
        "profile": profile,
        "serial": serial,
        "apk": str(apk_path),
        "boot_s": start_info.get("boot_s"),
    }

    try:
        def adb_cmd(*args: str, timeout: int = 30) -> subprocess.CompletedProcess[str]:
            return subprocess.run([adb, "-s", serial, *args], text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=timeout)

        page_size = adb_cmd("shell", "getconf", "PAGE_SIZE").stdout.strip()
        uname = adb_cmd("shell", "uname", "-a").stdout.strip()
        abi = adb_cmd("shell", "getprop", "ro.product.cpu.abi").stdout.strip()
        sdk = adb_cmd("shell", "getprop", "ro.build.version.sdk").stdout.strip()
        selinux = adb_cmd("shell", "getenforce").stdout.strip()

        result.update({
            "page_size": page_size,
            "uname": uname,
            "abi": abi,
            "sdk": sdk,
            "selinux": selinux,
        })

        adb_cmd("logcat", "-c")
        inst = adb_cmd("install", "-r", "-g", str(apk_path), timeout=90)
        result["install_rc"] = inst.returncode
        result["install_out"] = (inst.stdout + inst.stderr).strip()

        pkg = "top.weixiansen574.hybridfilexfer"
        launch_main = adb_cmd("shell", "am", "start", "-W", "-n", f"{pkg}/.MainActivity")
        time.sleep(3.0)
        pid_main = adb_cmd("shell", "pidof", pkg).stdout.strip()

        # Capture MainActivity UI layout via unified android CLI (--device)
        layout_file = out_dir / "avd16k_layout.json"
        layout_proc = subprocess.run(
            ["android", "layout", f"--device={serial}", "-o", str(layout_file)],
            text=True, encoding="utf-8", errors="replace", capture_output=True, timeout=25,
        )

        # Launch QrScanActivity (CameraX) via su 0 since it is non-exported
        launch_qr = adb_cmd("shell", f"su 0 am start -W -n {pkg}/.QrScanActivity")
        time.sleep(3.0)
        pid_after_qr = adb_cmd("shell", "pidof", pkg).stdout.strip()

        # Direct Android 16 bionic 16 KB linker64 dlopen probe on base.apk!/lib/x86_64/*.so
        apk_on_device = adb_cmd("shell", "pm", "path", pkg).stdout.strip().removeprefix("package:").splitlines()[0].strip()
        dlopen_results: dict[str, object] = {"apk_on_device": apk_on_device, "libs": {}, "maps": []}
        ndk_clang = pathlib.Path(
            r"C:\Users\Skydo\AppData\Local\Android\Sdk\ndk\27.3.13750724\toolchains\llvm\prebuilt\windows-x86_64\bin\x86_64-linux-android35-clang.cmd"
        )
        if ndk_clang.is_file() and apk_on_device:
            probe_c = out_dir / "_dlopen_probe.c"
            probe_bin = out_dir / "_dlopen_probe"
            probe_c.write_text(
                '#include <dlfcn.h>\n'
                '#include <stdio.h>\n'
                '#include <unistd.h>\n'
                'int main(int argc, char** argv) {\n'
                '  printf("GETPAGESIZE=%ld\\n", sysconf(_SC_PAGESIZE));\n'
                '  int fail = 0;\n'
                '  for (int i = 1; i < argc; ++i) {\n'
                '    void* h = dlopen(argv[i], RTLD_NOW);\n'
                '    if (!h) { printf("DLOPEN_FAIL %s :: %s\\n", argv[i], dlerror()); fail = 1; }\n'
                '    else { printf("DLOPEN_OK %s\\n", argv[i]); }\n'
                '  }\n'
                '  FILE* f = fopen("/proc/self/maps", "r");\n'
                '  if (f) {\n'
                '    char buf[1024];\n'
                '    while (fgets(buf, sizeof(buf), f)) {\n'
                '      if (strstr(buf, "hybridfilexfer")) printf("MAP %s", buf);\n'
                '    }\n'
                '    fclose(f);\n'
                '  }\n'
                '  return fail;\n'
                '}\n',
                encoding="utf-8",
            )
            # Add string.h for strstr
            probe_c.write_text("#include <string.h>\n" + probe_c.read_text(encoding="utf-8"), encoding="utf-8")
            cc = subprocess.run(
                [str(ndk_clang), "-Wl,-z,max-page-size=16384", "-Wl,-z,common-page-size=16384", str(probe_c), "-o", str(probe_bin), "-ldl"],
                capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30,
            )
            if cc.returncode == 0 and probe_bin.is_file():
                adb_cmd("push", str(probe_bin), "/data/local/tmp/_hfx_dlopen_probe")
                adb_cmd("shell", "chmod 755 /data/local/tmp/_hfx_dlopen_probe")
                targets = [
                    f"{apk_on_device}!/lib/x86_64/libnative-memory.so",
                    f"{apk_on_device}!/lib/x86_64/libimage_processing_util_jni.so",
                    f"{apk_on_device}!/lib/x86_64/libsurface_util_jni.so",
                ]
                dp = adb_cmd("shell", "su 0 /data/local/tmp/_hfx_dlopen_probe " + " ".join(f"'{t}'" for t in targets))
                dlopen_results["rc"] = dp.returncode
                libs_map: dict[str, str] = {}
                maps_list: list[str] = []
                for line in dp.stdout.splitlines():
                    if line.startswith("GETPAGESIZE="):
                        dlopen_results["probe_getpagesize"] = line.split("=", 1)[1].strip()
                    elif line.startswith("DLOPEN_OK "):
                        libs_map[line.split("!/lib/x86_64/", 1)[-1].strip()] = "PASS"
                    elif line.startswith("DLOPEN_FAIL "):
                        libs_map[line.split("!/lib/x86_64/", 1)[-1].split(" ::", 1)[0].strip()] = line
                    elif line.startswith("MAP "):
                        maps_list.append(line[4:].strip())
                dlopen_results["libs"] = libs_map
                dlopen_results["maps"] = maps_list[:12]
                adb_cmd("shell", "rm -f /data/local/tmp/_hfx_dlopen_probe")
            else:
                dlopen_results["cc_error"] = (cc.stdout + cc.stderr).strip()[-300:]
            for tmpf in (probe_c, probe_bin):
                try:
                    tmpf.unlink()
                except OSError:
                    pass

        # Dump logcat & inspect for fatal crashes / dlopen / 16KB ELF alignment errors
        lc = adb_cmd("logcat", "-d", "-v", "time", timeout=30).stdout
        (out_dir / "avd16k_logcat.txt").write_text(lc, encoding="utf-8")

        fatal_lines = [
            line for line in lc.splitlines()
            if any(k in line for k in (
                "FATAL EXCEPTION",
                "SIGSEGV",
                "SIGABRT",
                "UnsatisfiedLinkError",
                "not 16 KB aligned",
                "page size",
                "LOAD segment",
                "dlopen failed",
            )) and (pkg in line or "native-memory" in line or "image_processing_util_jni" in line or "surface_util_jni" in line or "AndroidRuntime" in line or "DEBUG" in line)
        ]

        result.update({
            "launch_main_rc": launch_main.returncode,
            "launch_main_out": launch_main.stdout.strip(),
            "pid_after_main": pid_main,
            "launch_qr_rc": launch_qr.returncode,
            "launch_qr_out": launch_qr.stdout.strip(),
            "pid_after_qr": pid_after_qr,
            "dlopen_16kb_probe": dlopen_results,
            "android_layout_rc": layout_proc.returncode,
            "android_layout_file": str(layout_file) if layout_file.is_file() else "",
            "fatal_or_elf_error_count": len(fatal_lines),
            "fatal_or_elf_errors": fatal_lines[:20],
        })

        dlopen_ok = dlopen_results.get("rc") == 0 and len(dlopen_results.get("libs", {})) == 3
        passed = (
            page_size == "16384"
            and inst.returncode == 0
            and launch_main.returncode == 0
            and launch_qr.returncode == 0
            and bool(pid_main)
            and bool(pid_after_qr)
            and layout_proc.returncode == 0
            and dlopen_ok
            and len(fatal_lines) == 0
        )
        result["ok"] = passed
    finally:
        stop_proc = run_vmctl(testvm_home, profile, ["stop"])
        result["stop_rc"] = stop_proc.returncode
        if restore:
            res_proc = run_vmctl(testvm_home, profile, ["restore", "--verify-sha256"])
            result["post_restore_rc"] = res_proc.returncode

    summary_file = out_dir / "avd16k_smoke_summary.json"
    summary_file.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(json.dumps(result, indent=2, ensure_ascii=False))
    return 0 if result["ok"] else 1


def main() -> int:
    parser = argparse.ArgumentParser(description="HFX 16 KB AVD bridge backed by AndroidTestVM vmctl.")
    parser.add_argument("--profile", default=DEFAULT_PROFILE)
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_pass = sub.add_parser("vmctl", help="Forward raw arguments to AndroidTestVM vmctl/cli.py")
    p_pass.add_argument("args", nargs=argparse.REMAINDER)

    p_smoke = sub.add_parser("smoke-apk", help="Boot 16 KB AVD from golden snapshot, verify APK runtime & JNI, stop & restore")
    p_smoke.add_argument("--apk", required=True, type=pathlib.Path)
    p_smoke.add_argument("--out-dir", required=True, type=pathlib.Path)
    p_smoke.add_argument("--no-restore", action="store_true")

    ns = parser.parse_args()
    home = resolve_testvm_home()

    if ns.cmd == "vmctl":
        fwd = ns.args[1:] if (ns.args and ns.args[0] == "--") else ns.args
        proc = run_vmctl(home, ns.profile, fwd)
        if proc.stdout:
            sys.stdout.write(proc.stdout)
        if proc.stderr:
            sys.stderr.write(proc.stderr)
        return proc.returncode

    return run_smoke_apk(home, ns.profile, ns.apk.resolve(), ns.out_dir.resolve(), restore=not ns.no_restore)


if __name__ == "__main__":
    sys.exit(main())
