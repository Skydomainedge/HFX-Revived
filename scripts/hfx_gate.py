#!/usr/bin/env python3
"""Repository-owned local gate; stdout results, disposable build/pr0 logs, no receipts."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
TASKS = {
    "core": [":core:test"],
    "pc-engine": [":pc-engine:test"],
    "pc-shell": [":pc-shell:test"],
    "android": [":android:testDebugUnitTest", ":android:assembleDebug", ":android:lintDebug"],
}
TEST_ROOTS = {
    "core": "core/build/test-results/test",
    "pc-engine": "pc-engine/build/test-results/test",
    "pc-shell": "pc-shell/build/test-results/test",
    "android": "HybridFileXfer-Android/app/build/test-results/testDebugUnitTest",
}


def policy(repo: Path) -> dict[str, int]:
    values = {}
    for line in (repo / "scripts/gate-policy.properties").read_text(encoding="utf-8").splitlines():
        if line.strip() and not line.startswith("#"):
            key, value = line.split("=", 1)
            if key in values:
                raise ValueError(f"Duplicate policy key: {key}")
            values[key] = int(value)
    if set(values) != {"core.release", "pc.release", "android.minSdk", "android.targetSdk", "android.compileSdk"}:
        raise ValueError("Incomplete or unknown gate policy")
    if values["core.release"] < 17 or values["pc.release"] < 21 or not 1 <= values["android.minSdk"] <= values["android.targetSdk"] <= values["android.compileSdk"]:
        raise ValueError("Invalid release or SDK policy")
    return values


def config_errors(repo: Path, values: dict[str, int]) -> list[str]:
    errors = []
    for module in ("core", "pc-engine", "pc-shell"):
        build = (repo / module / "build.gradle.kts").read_text(encoding="utf-8")
        release = values["core.release" if module == "core" else "pc.release"]
        declarations = re.findall(r"options\.release\.set\((\d+)\)", build)
        if declarations != [str(release)]:
            errors.append(f"{module} options.release must match policy {release}")
        version = str(release)
        for name in ("sourceCompatibility", "targetCompatibility"):
            if re.findall(rf"{name}\s*=\s*JavaVersion\.VERSION_(\w+)", build) != [version]:
                errors.append(f"{module} {name} must match policy {release}")
        if module != "core":
            if re.findall(r"languageVersion\.set\(JavaLanguageVersion\.of\((\d+)\)\)", build) != [str(release)]:
                errors.append(f"{module} toolchain must match policy {release}")
    toml = (repo / "gradle/libs.versions.toml").read_text(encoding="utf-8")
    for name in ("minSdk", "targetSdk", "compileSdk"):
        if re.findall(rf'(?m)^{name}\s*=\s*"(\d+)"\s*$', toml) != [str(values[f"android.{name}"])]:
            errors.append(f"android {name} must match policy {values[f'android.{name}']}")
    return errors


def bytecode_errors(repo: Path, release: int, module: str = "core") -> list[str]:
    minimum = 17 if module == "core" else 21
    if release < minimum:
        return [f"{module} requires Java {minimum} or later"]
    files = sorted((repo / module / "build/classes/java/main").rglob("*.class"))
    if not files:
        return [f"No compiled {module} classes"]
    errors = []
    # Preserve core's platform/API fence; PC layering is also checked by its existing architecture tests.
    forbidden = [b"android/", b"java/awt/", b"javax/swing/", b"java/io/PrintStream"] if module == "core" else []
    for path in files:
        raw = path.read_bytes()
        if len(raw) < 8 or raw[:4] != b"\xca\xfe\xba\xbe" or struct.unpack(">H", raw[6:8])[0] != release + 44:
            errors.append(f"{path.name}: invalid class or major != {release + 44}")
        for token in forbidden:
            if token in raw:
                errors.append(f"{path.name}: forbidden {token.decode('ascii')}")
    return errors


def task_states(output: str, tasks: list[str]) -> dict[str, str]:
    found = dict(re.findall(r"(?m)^> Task (:[\w:-]+)(?: ([A-Z-]+))?\s*$", output))
    return {task: ("passed" if found[task] in ("", "UP-TO-DATE", "FROM-CACHE") else found[task].lower())
            if task in found else "unavailable" for task in tasks}


def junit_totals(repo: Path, module: str) -> dict[str, int]:
    files = sorted((repo / TEST_ROOTS[module]).glob("TEST-*.xml"))
    if not files:
        raise ValueError(f"No JUnit reports for {module}")
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    for path in files:
        root = ET.parse(path).getroot()
        suites = [root] if root.tag == "testsuite" else list(root.iter("testsuite"))
        for suite in suites:
            for key in totals:
                count = int(suite.get(key, "0"))
                if count < 0:
                    raise ValueError(f"Invalid JUnit count: {path.name}")
                totals[key] += count
    if totals["tests"] <= totals["skipped"]:
        raise ValueError(f"Zero executed tests for {module}")
    return totals


def run(command: list[str], repo: Path, log: Path) -> tuple[int, str]:
    try:
        result = subprocess.run(command, cwd=repo, capture_output=True, text=True,
                                encoding="utf-8", errors="replace", timeout=1800, check=False)
        output = result.stdout + "\n" + result.stderr
        code = result.returncode
    except (OSError, subprocess.TimeoutExpired) as error:
        output = str(error)
        code = 124 if isinstance(error, subprocess.TimeoutExpired) else 127
    log.write_text(output, encoding="utf-8", newline="\n")
    return code, output


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=ROOT)
    parser.add_argument("--mode", choices=("fast", "full", "static-only"), default="full")
    parser.add_argument("--modules", default=",".join(TASKS))
    parser.add_argument("--tests", action="append", default=[])
    parser.add_argument("--base")
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--json", action="store_true")
    parser.add_argument("--check-config", action="store_true")
    parser.add_argument("--check-bytecode", action="store_true")
    args = parser.parse_args(argv)
    repo = args.repo.resolve()
    if repo != ROOT:
        parser.error("Run the gate from the selected repo's scripts/hfx_gate.py")
    modules = args.modules.split(",")
    if not modules or any(m not in TASKS for m in modules):
        parser.error("Unknown or empty module selection")
    if args.tests and (args.mode != "fast" or len(modules) != 1):
        parser.error("--tests requires fast mode with exactly one module")
    result = {"repo": str(repo), "mode": args.mode, "gates": {}}
    gates = result["gates"]
    try:
        values = policy(repo)
        errors = config_errors(repo, values)
        gates["configuration"] = {"ok": not errors, "errors": errors, "policy": values}
        if args.check_bytecode:
            for module in modules:
                if module == "android":
                    continue
                release = values["core.release" if module == "core" else "pc.release"]
                errors = bytecode_errors(repo, release, module)
                gates[f"{module}_bytecode"] = {"ok": not errors, "errors": errors[:10]}
        if not (args.check_config or args.check_bytecode):
            log_root = (repo / "build/pr0").resolve()
            logs = Path(os.environ.get("HFX_GATE_LOG_DIR", str(log_root))).resolve()
            if not logs.is_relative_to(log_root):
                raise ValueError("HFX_GATE_LOG_DIR must stay within the selected repo build/pr0")
            logs.mkdir(parents=True, exist_ok=True)
            commands = {
                "governance": [sys.executable, "-B", str(repo / ".github/scripts/check_format_and_governance.py"), "--working-tree"],
                "licenses": [sys.executable, "-B", str(repo / "scripts/verify_m0a_licenses.py")],
                "gate_tests": [sys.executable, "-B", "-m", "unittest", "discover", "-s", str(repo / "scripts/tests")],
            }
            if args.base:
                commands["governance"] += ["--pr-base", args.base]
            for name, command in commands.items():
                code, _ = run(command, repo, logs / f"{name}.log")
                gates[name] = {"ok": code == 0, "exit": code, "log": str(logs / f"{name}.log")}
            if args.mode != "static-only":
                selected = list(TASKS) if args.mode == "full" else modules
                tasks = [task for module in selected for task in TASKS[module]]
                command = [str(repo / ("gradlew.bat" if os.name == "nt" else "gradlew"))]
                for task in tasks:
                    command.append(task)
                    for pattern in args.tests:
                        if task.endswith((":test", ":testDebugUnitTest")):
                            command += ["--tests", pattern]
                command += ["--continue", "--console=plain"]
                if args.offline:
                    command.append("--offline")
                code, output = run(command, repo, logs / "gradle.log")
                states = task_states(output, tasks)
                gates["gradle"] = {"ok": code == 0 and all(s == "passed" for s in states.values()),
                                   "exit": code, "tasks": states, "log": str(logs / "gradle.log")}
                if states.get(":android:assembleDebug") == "passed":
                    apk_command = [sys.executable, "-B", str(repo / "scripts/verify_apk_16kb.py"),
                                   str(repo / "HybridFileXfer-Android/app/build/outputs/apk/debug/android-debug.apk"),
                                   "--expected-target-sdk", str(values["android.targetSdk"])]
                    apk_code, _ = run(apk_command, repo, logs / "apk.log")
                    gates["apk"] = {"ok": apk_code == 0, "exit": apk_code, "log": str(logs / "apk.log")}
                for module in selected:
                    task = TASKS[module][0]
                    if states[task] != "passed":
                        gates[f"junit_{module}"] = {"ok": False, "status": states[task]}
                        continue
                    totals = junit_totals(repo, module)
                    gates[f"junit_{module}"] = {"ok": totals["failures"] == totals["errors"] == 0, **totals}
                for module in selected:
                    if module == "android":
                        continue
                    release = values["core.release" if module == "core" else "pc.release"]
                    errors = bytecode_errors(repo, release, module)
                    gates[f"{module}_bytecode"] = {"ok": not errors, "errors": errors[:10]}
            else:
                result["unverified"] = ["build", "unit tests", "Android Lint"]
    except (OSError, ValueError, ET.ParseError) as error:
        gates["input"] = {"ok": False, "error": str(error)}
    result["ok"] = bool(gates) and all(gate["ok"] for gate in gates.values())
    print(json.dumps(result, ensure_ascii=True, sort_keys=True))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
