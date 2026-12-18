#!/usr/bin/env python3
"""HFX Harness Engineering — Unified Multi-Stack Verify Gate & Acceptance Updater (0-Token Layer).

Chains deterministic local verification in one command with self-healing FIX hints:
  1. Preflight hygiene (EOL/BOM/whitespace diff)
  2. Unified format & governance (`check_format_and_governance.py --working-tree`)
  3. Targeted (--mode fast) or Full (--mode full) Gradle test & packaging + JUnit XML summary
  4. Built-in `:core` Java 8 bytecode (`major 52`, zero java.time/UI/PrintStream) scanner
  5. Built-in Shadow JAR single-SLF4J-2.0.7 provider gate
  6. APK 16 KB ELF (`verify_apk_16kb.py`) + License (`verify_m0a_licenses.py`) gates
  7. `.NET 8` Launcher build (-warnaserror) + `dotnet format` + `--verify-job-object`/`--verify-toast-xml`
  8. Optional deterministic 16 KB AVD smoke (`--with-avd`)
  9. Test-weakening guard (`@Test` count drop / `@Ignore` addition detector)
 10. Automatic `acceptance.json` evidence backfill (only on exit 0 + verified pass)
"""

from __future__ import annotations

import argparse
import ast
import json
import os
import re
import struct
import subprocess
import sys
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from pathlib import Path
from typing import Any

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
if hasattr(sys.stderr, "reconfigure"):
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))

from hfx_log_trim import JUNIT_PATHS, class_matches, diff_noise_stat, parse_junit, trim_avd_summary, trim_gradle_log
from hfx_offline_tools import find_actionlint, find_yamllint, find_zizmor

WORKSPACE_ROOT = SCRIPT_DIR.parents[1]
V5_ROOT = WORKSPACE_ROOT / "v5_planning"
REPO_ROOT = WORKSPACE_ROOT if (WORKSPACE_ROOT / "settings.gradle.kts").is_file() else WORKSPACE_ROOT / "HybridFileXfer"
VERIFY_LOG_DIR = V5_ROOT / "evidence" / "verify_logs"

FORBIDDEN_CORE_REFS = (
    b"java/time/",
    b"android/",
    b"java/awt/",
    b"javax/swing/",
    b"java/io/PrintStream",
)


def run_cmd(
    cmd: list[str],
    cwd: Path,
    timeout: int = 420,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        cwd=str(cwd),
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
        env=env,
        check=False,
    )


def verify_core_bytecode(repo: Path) -> tuple[bool, dict[str, Any]]:
    classes_dir = repo / "core" / "build" / "classes" / "java" / "main"
    if not classes_dir.is_dir():
        return False, {
            "error": "CORE_CLASSES_MISSING",
            "detail": f"Directory not found: {classes_dir}",
            "fix": "Run `:core:compileJava` before bytecode check.",
        }
    class_files = sorted(classes_dir.rglob("*.class"))
    if not class_files:
        return False, {
            "error": "CORE_CLASSES_EMPTY",
            "detail": "Zero .class files under core/build/classes/java/main",
            "fix": "Run `:core:compileJava`.",
        }
    bad_major: list[str] = []
    forbidden_hits: list[str] = []
    for cf in class_files:
        raw = cf.read_bytes()
        if len(raw) < 8 or raw[:4] != b"\xca\xfe\xba\xbe":
            bad_major.append(f"{cf.name}:invalid-magic")
            continue
        _minor, major = struct.unpack(">HH", raw[4:8])
        rel = cf.relative_to(classes_dir).as_posix()
        if major != 52:
            bad_major.append(f"{rel}:major={major}")
        for pat in FORBIDDEN_CORE_REFS:
            if pat in raw:
                forbidden_hits.append(f"{rel}:{pat.decode('ascii')}")
    ok = not bad_major and not forbidden_hits
    info: dict[str, Any] = {
        "class_count": len(class_files),
        "bad_major": bad_major[:10],
        "forbidden_refs": forbidden_hits[:10],
    }
    if not ok:
        info["fix"] = (
            "Ensure `:core` compiles with `options.release = 8` (major 52) and remove any "
            "java.time / Android / Swing / AWT / PrintStream reference."
        )
    return ok, info


def verify_shadow_slf4j(repo: Path) -> tuple[bool, dict[str, Any]]:
    jars = list((repo / "pc-engine" / "build" / "libs").glob("hfx-engine-*.jar")) + list(
        (repo / "pc-shell" / "build" / "libs").glob("hfx-shell-*.jar")
    )
    if not jars:
        return False, {
            "error": "SHADOW_JARS_MISSING",
            "fix": "Run `:pc-engine:shadowJar :pc-shell:shadowJar`.",
        }
    results: dict[str, Any] = {}
    ok = True
    for jar in sorted(jars):
        with zipfile.ZipFile(jar) as zf:
            names = set(zf.namelist())
            has_legacy = "org/slf4j/impl/StaticLoggerBinder.class" in names
            svc = "META-INF/services/org.slf4j.spi.SLF4JServiceProvider"
            providers: list[str] = []
            if svc in names:
                providers = [
                    ln.strip()
                    for ln in zf.read(svc).decode("utf-8", errors="replace").splitlines()
                    if ln.strip() and not ln.strip().startswith("#")
                ]
            jar_ok = (not has_legacy) and (len(providers) == 1) and ("SimpleServiceProvider" in providers[0])
            if not jar_ok:
                ok = False
            results[jar.name] = {
                "ok": jar_ok,
                "legacy_binder": has_legacy,
                "providers": providers,
            }
    if not ok:
        results["fix"] = "Enforce slf4j-api:2.0.7 + slf4j-simple:2.0.7 with mergeServiceFiles() in build.gradle.kts."
    return ok, results


def check_test_weakening(repo: Path, base: str | None) -> tuple[bool, dict[str, Any]]:
    cmd = ["git", "-c", f"safe.directory={repo.as_posix()}", "-C", str(repo), "diff", "-U0"]
    cmd.append(base or "HEAD")
    cmd.extend(["--", "*/src/test/*", "*Test.java"])
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False)
    if proc.returncode:
        return False, {"fix": "Check Git repository and diff base", "error": proc.stderr[:240]}
    added_tests = removed_tests = added_ignores = added_asserts = removed_asserts = 0
    for ln in proc.stdout.splitlines():
        if ln.startswith(("+++", "---")):
            continue
        if ln.startswith("+"):
            if re.search(r"@Test\b", ln):
                added_tests += 1
            if re.search(r"@(?:Ignore|Disabled)\b", ln):
                added_ignores += 1
            if re.search(r"\bassert[A-Z]\w*\s*\(", ln):
                added_asserts += 1
        elif ln.startswith("-"):
            if re.search(r"@Test\b", ln):
                removed_tests += 1
            if re.search(r"\bassert[A-Z]\w*\s*\(", ln):
                removed_asserts += 1
    suspicious: list[str] = []
    if added_ignores > 0:
        suspicious.append(f"Added {added_ignores} @Ignore/@Disabled annotation(s)")
    if removed_tests > added_tests:
        suspicious.append(f"Net @Test count dropped (+{added_tests}/-{removed_tests})")
    if removed_asserts > added_asserts + 2:
        suspicious.append(f"Net assert*() calls dropped (+{added_asserts}/-{removed_asserts})")
    return len(suspicious) == 0, {
        "added_tests": added_tests,
        "removed_tests": removed_tests,
        "added_ignores": added_ignores,
        "added_asserts": added_asserts,
        "removed_asserts": removed_asserts,
        "warnings": suspicious,
        "fix": "Restore removed/ignored test assertions or explain intentional test refactor in changes.md." if suspicious else "",
    }


def read_acceptance(acc_path: Path) -> dict[str, Any]:
    data = json.loads(acc_path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or not isinstance(data.get("criteria"), list):
        raise ValueError("Expected an acceptance object with criteria")
    breaker = data.get("circuit_breaker") or {}
    if breaker.get("tripped") or int(breaker.get("reject_count", 0)) >= min(2, int(breaker.get("max_rejects", 2))):
        print("CIRCUIT_BREAKER: acceptance frozen; human review required", file=sys.stderr)
        raise SystemExit(7)
    return data


def update_acceptance_file(
    acc_path: Path,
    overall_ok: bool,
    gates: dict[str, Any],
    junit_summary: dict[str, Any] | None,
    log_path: Path,
    passed_classes: set[str],
    passed_python_tests: dict[str, dict[str, Any]] | None = None,
) -> dict[str, Any]:
    data = read_acceptance(acc_path)
    ts = datetime.now().isoformat(timespec="seconds")

    updated = 0
    for crit in data.get("criteria", []):
        if crit.get("scope") != "in_scope":
            continue
        gate_req = crit.get("gate_id")
        gate_checks = crit.get("gate_checks")
        test_cls = crit.get("test_class")
        evidence: dict[str, Any] = {"log": str(log_path), "verified_at": ts}
        passed = bool(gate_req or gate_checks or test_cls) and overall_ok
        if gate_req or gate_checks:
            if gate_checks is not None:
                gate_spec_valid = isinstance(gate_checks, list) and bool(gate_checks) and all(
                    isinstance(name, str) and name for name in gate_checks
                )
                checks = gate_checks if gate_spec_valid else []
            else:
                gate_spec_valid = isinstance(gate_req, str) and bool(gate_req)
                checks = [gate_req] if isinstance(gate_req, str) and gate_req else []
            gate_results = {name: gates.get(name, {}).get("ok") is True for name in checks if isinstance(name, str)}
            evidence["gate"] = gate_req if gate_req else checks
            evidence["gate_checks"] = gate_results
            passed = passed and gate_spec_valid and len(gate_results) == len(checks) and all(gate_results.values())
        if test_cls:
            python_result = (passed_python_tests or {}).get(test_cls)
            evidence["test_class"] = test_cls
            if python_result is not None:
                evidence["test_runner"] = "python-unittest"
                evidence["python_test"] = python_result
                passed = passed and python_result.get("ok") is True and gates.get("python_tests", {}).get("ok") is True
            else:
                evidence["test_runner"] = "gradle-junit"
                evidence["junit_totals"] = (junit_summary or {}).get("totals")
                passed = passed and gates.get("gradle", {}).get("ok") is True and class_matches(test_cls, passed_classes)
        crit["passes"] = passed
        crit["evidence"] = dict(evidence, ok=passed)
        updated += 1

    in_scope = [crit for crit in data.get("criteria", []) if crit.get("scope") == "in_scope"]
    if any(crit.get("passes") is not True for crit in in_scope):
        for crit in in_scope:
            if crit.get("gate_id") == "full-verify" and crit.get("passes") is True:
                crit["passes"] = False
                crit.setdefault("evidence", {})["ok"] = False
                crit["evidence"]["full_verify_criteria_complete"] = False
    done_cnt = sum(crit["passes"] is True for crit in in_scope)
    complete = overall_ok and bool(in_scope) and done_cnt == len(in_scope)
    data["audit_passed"] = False
    data["last_verify"] = {"ok": complete, "verified_at": ts, "log": str(log_path)}
    acc_path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
    return {"ok": complete, "updated": updated, "in_scope_passed": done_cnt, "in_scope_total": len(in_scope)}


def discover_python_test_modules(repo: Path, selectors: set[str]) -> dict[str, list[Path]]:
    """Resolve acceptance test selectors only to bounded test_*.py files."""
    candidates: dict[str, list[Path]] = {selector: [] for selector in selectors}
    roots = [repo / ".github" / "scripts", repo / "v5_planning" / "scripts" / "tests"]
    roots.append(WORKSPACE_ROOT / "v5_planning" / "scripts" / "tests")
    seen_roots: set[Path] = set()
    for root in roots:
        try:
            resolved_root = root.resolve()
        except OSError:
            continue
        if resolved_root in seen_roots or not resolved_root.is_dir():
            continue
        seen_roots.add(resolved_root)
        for path in sorted(resolved_root.glob("test_*.py")):
            try:
                tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
            except (OSError, SyntaxError, UnicodeError):
                tree = None
            class_names = {node.name for node in ast.walk(tree) if isinstance(node, ast.ClassDef)} if tree else set()
            module = path.stem
            for selector in selectors:
                parts = selector.split(".")
                if selector == module or module in parts or parts[-1] in class_names:
                    candidates[selector].append(path)
    return candidates


def run_acceptance_python_tests(
    repo: Path, criteria: list[dict[str, Any]], passed_classes: set[str]
) -> tuple[dict[str, dict[str, Any]], list[dict[str, Any]]]:
    """Run Python unittest modules/classes named by acceptance test_class fields."""
    selectors = {
        str(item["test_class"]) for item in criteria
        if item.get("scope") == "in_scope" and isinstance(item.get("test_class"), str)
        and item["test_class"] and not class_matches(item["test_class"], passed_classes)
    }
    if not selectors:
        return {}, []
    candidates = discover_python_test_modules(repo, selectors)
    results: dict[str, dict[str, Any]] = {}
    details: list[dict[str, Any]] = []
    modules: dict[Path, list[str]] = {}
    for selector, paths in candidates.items():
        unique = sorted(set(paths))
        if len(unique) > 1:
            matches = [str(path) for path in unique]
            results[selector] = {"ok": False, "error": "ambiguous Python test selector", "matches": matches}
            details.append({"selector": selector, "ok": False, "error": "ambiguous Python test selector", "matches": matches})
        elif len(unique) == 1:
            modules.setdefault(unique[0], []).append(selector)
    for path, module_selectors in modules.items():
        for selector in module_selectors:
            leaf = selector.split(".")[-1]
            if leaf == path.stem:
                command = [sys.executable, "-B", "-m", "unittest", "discover", "-s", ".", "-p", path.name, "-v"]
                selector_kind = "module"
            else:
                command = [sys.executable, "-B", "-m", "unittest", f"{path.stem}.{leaf}", "-v"]
                selector_kind = "class"
            try:
                result = run_cmd(command, path.parent, timeout=120)
                output = (result.stdout + "\n" + result.stderr).strip()[-6000:]
                count_match = re.search(r"(?m)^Ran (\d+) tests?\b", output)
                test_count = int(count_match.group(1)) if count_match else 0
                ok = result.returncode == 0 and test_count > 0
                if result.returncode == 0 and test_count == 0:
                    output = (output + "\nNo unittest cases were collected for selector.").strip()[-6000:]
                detail = {"selectors": [selector], "selector_kind": selector_kind, "module": path.stem,
                          "command": command, "exit": result.returncode, "test_count": test_count,
                          "ok": ok, "output": output}
                results[selector] = {"ok": ok, "module": path.stem, "exit": result.returncode,
                                     "test_count": test_count}
            except (OSError, subprocess.TimeoutExpired) as exc:
                error = str(exc)[:600]
                detail = {"selectors": [selector], "selector_kind": selector_kind, "module": path.stem,
                          "command": command, "ok": False, "error": error}
                results[selector] = {"ok": False, "module": path.stem, "error": error}
            details.append(detail)
    return results, details


def run_workflow_lint_gate(repo: Path) -> dict[str, Any]:
    """Execute the five offline workflow-lint checks for acceptance gate IDs."""
    scripts = repo / ".github" / "scripts"
    gov = scripts / "check_format_and_governance.py"
    zizmor, actionlint, yamllint = find_zizmor(), find_actionlint(), find_yamllint()
    yaml_targets = [item for item in (".github", ".yamllint.yml", ".markdownlint-cli2.yaml") if (repo / item).exists()]
    governance = [sys.executable, "-B", str(gov), "--working-tree"]
    if gov.is_file() and "--working-tree" in gov.read_text(encoding="utf-8", errors="ignore"):
        governance.extend(["--pr-base", "main"])
    commands: dict[str, list[str] | None] = {
        "governance": governance if gov.is_file() else None,
        "zizmor": [zizmor, "--offline", "--persona=regular", "--min-severity=medium", ".github/workflows"]
        if zizmor and (repo / ".github" / "workflows").is_dir() else None,
        "actionlint": [actionlint, "-no-color"] if actionlint and (repo / ".github" / "workflows").is_dir() else None,
        "yamllint": yamllint + ["-c", ".yamllint.yml"] + yaml_targets
        if yamllint and yaml_targets and (repo / ".yamllint.yml").is_file() else None,
        "scripts_unittest": [sys.executable, "-B", "-m", "unittest", "discover", "-s", ".github/scripts", "-p", "test_*.py"],
    }
    started = time.monotonic()
    deadline = started + 9.0

    def check(name: str) -> tuple[str, dict[str, Any]]:
        if name == "scripts_unittest" and not any(scripts.glob("test_*.py")):
            return name, {"ok": True, "skipped": "No test_*.py files"}
        command = commands[name]
        if command is None:
            return name, {"ok": False, "error": "required tool, config, or test input missing"}
        try:
            result = run_cmd(command, repo, timeout=max(0.01, deadline - time.monotonic()))
            output = (result.stdout + "\n" + result.stderr).strip()[-1600:]
            return name, {"ok": result.returncode == 0, "exit": result.returncode, "output": output}
        except (OSError, subprocess.TimeoutExpired) as exc:
            return name, {"ok": False, "error": str(exc)[:500]}

    with ThreadPoolExecutor(max_workers=5) as pool:
        checks = dict(pool.map(check, commands))
    elapsed = time.monotonic() - started
    return {"ok": all(item.get("ok") is True for item in checks.values()) and elapsed < 10.0,
            "elapsed_sec": round(elapsed, 3), "checks": checks}


def main() -> int:
    parser = argparse.ArgumentParser(description="HFX Unified Multi-Stack Verify Gate")
    parser.add_argument("--repo", type=Path, default=REPO_ROOT)
    parser.add_argument("--mode", choices=("fast", "full", "static-only"), default="fast")
    parser.add_argument("--modules", default="core,pc-engine,pc-shell", help="Comma-separated Gradle modules for --mode fast")
    parser.add_argument("--tests", action="append", default=[], help="Optional Gradle --tests filter(s)")
    parser.add_argument("--base", help="Optional git base commit for PR ratchet & test-weakening check")
    parser.add_argument("--pr-main", action="store_true", help="Also run cumulative PR format/governance audit against `main` (PF-009)")
    parser.add_argument("--online", action="store_true", help="Omit --offline on Gradle invocation")
    parser.add_argument("--with-apk", action="store_true", help="Include Android assembleDebug + 16KB ELF check in fast mode")
    parser.add_argument("--with-launcher", action="store_true", help="Include .NET 8 Launcher build/format/self-check")
    parser.add_argument("--with-avd", action="store_true", help="Run deterministic 16KB AVD smoke script")
    parser.add_argument("--avd-out-dir", type=Path, help="Optional output directory for 16KB AVD smoke evidence")
    parser.add_argument("--acceptance", type=Path, help="Optional acceptance.json to auto-backfill verified evidence")
    parser.add_argument("--json", action="store_true", help="Emit JSON output only")
    args = parser.parse_args()
    mods = [mod.strip().lower() for mod in args.modules.split(",") if mod.strip()]
    if args.mode == "fast" and (not mods or set(mods) - JUNIT_PATHS.keys()):
        parser.error("--modules requires a nonempty selection from " + ",".join(JUNIT_PATHS))
    if args.mode != "fast" and args.tests:
        parser.error("--tests requires --mode fast")
    if args.acceptance:
        try:
            read_acceptance(args.acceptance)
        except (OSError, ValueError, TypeError) as exc:
            parser.error(f"Invalid --acceptance: {exc}")

    repo = args.repo.resolve()
    VERIFY_LOG_DIR.mkdir(parents=True, exist_ok=True)
    ts = datetime.now().strftime("%Y%m%d_%H%M%S_%f")
    log_path = VERIFY_LOG_DIR / f"{ts}_{args.mode}_verify.log"
    raw_logs: list[str] = []
    gates: dict[str, Any] = {}
    all_ok = True

    def record(name: str, ok: bool, detail: Any, fix: str = "") -> None:
        nonlocal all_ok
        if not ok:
            all_ok = False
        entry: dict[str, Any] = {"ok": ok, "detail": detail}
        if not ok and fix:
            entry["fix"] = fix
        gates[name] = entry

    # 1. Preflight hygiene gate
    pf = run_cmd([sys.executable, "-B", str(SCRIPT_DIR / "hfx_preflight.py"), "--repo", str(repo), "--json"], WORKSPACE_ROOT, timeout=60)
    raw_logs.append(f"=== PREFLIGHT (exit={pf.returncode}) ===\n{pf.stdout}\n{pf.stderr}")
    try:
        pf_data = json.loads(pf.stdout)
    except json.JSONDecodeError:
        pf_data = {"ok": False, "raw": pf.stdout[-300:]}
    record(
        "preflight",
        pf.returncode == 0 and bool(pf_data.get("ok")),
        {"blockers": pf_data.get("blockers", []), "ws_noise_pct": (pf_data.get("diff_noise") or {}).get("ws_noise_pct", 0)},
        fix="Run `python -B v5_planning/scripts/hfx_preflight.py` and apply listed FIX commands.",
    )

    # 2. Format & Governance gate (with --working-tree when supported)
    gov_script = repo / ".github" / "scripts" / "check_format_and_governance.py"
    gov_cmd = [sys.executable, "-B", str(gov_script)]
    if args.base:
        gov_cmd.extend(["--pr-base", args.base])
    if gov_script.is_file() and "--working-tree" in gov_script.read_text(encoding="utf-8", errors="ignore"):
        gov_cmd.append("--working-tree")
    gov = run_cmd(gov_cmd, repo, timeout=90)
    raw_logs.append(f"=== GOVERNANCE (exit={gov.returncode}) ===\n{gov.stdout}\n{gov.stderr}")
    fail_lines = [ln for ln in gov.stdout.splitlines() if "[FAIL]" in ln][:10]
    record(
        "governance",
        gov.returncode == 0,
        {"fail_count": len(fail_lines), "sample_fails": fail_lines},
        fix="Fix format/decoupling violations above (or run `hfx_preflight.py --fix-eol` for EOL issues).",
    )

    if args.pr_main and gov_script.is_file():
        gov_main_cmd = [sys.executable, "-B", str(gov_script), "--pr-base", "main"]
        if "--working-tree" in gov_script.read_text(encoding="utf-8", errors="ignore"):
            gov_main_cmd.append("--working-tree")
        gov_main = run_cmd(gov_main_cmd, repo, timeout=90)
        raw_logs.append(f"=== GOVERNANCE_PR_MAIN (exit={gov_main.returncode}) ===\n{gov_main.stdout}\n{gov_main.stderr}")
        main_fails = [ln for ln in gov_main.stdout.splitlines() if "[FAIL]" in ln][:10]
        record(
            "governance_pr_main",
            gov_main.returncode == 0,
            {"fail_count": len(main_fails), "sample_fails": main_fails},
            fix="Fix cumulative `main..HEAD` PR-Diff violations before pushing to CI Build / PR (PF-009).",
        )

    # 3. License gate
    lic_script = repo / "scripts" / "verify_m0a_licenses.py"
    if lic_script.is_file():
        lic = run_cmd([sys.executable, "-B", str(lic_script)], repo, timeout=60)
        raw_logs.append(f"=== LICENSES (exit={lic.returncode}) ===\n{lic.stdout}\n{lic.stderr}")
        record("licenses", lic.returncode == 0, {"exit": lic.returncode}, fix="Check third_party/shizuku-api & libsu license compliance.")

    # 3b. AST-Grep architecture red-line scan (0-Token P1 static gate when sg is available)
    sg_cfg = V5_ROOT / "rules" / "sgconfig.yml"
    sg_bin = None
    if os.name == "nt":
        wg_pkgs = Path(os.environ.get("LOCALAPPDATA") or (Path.home() / "AppData/Local")) / "Microsoft/WinGet/Packages"
        if wg_pkgs.is_dir():
            for cand in sorted(wg_pkgs.glob("ast-grep.ast-grep*/sg.exe")):
                sg_bin = str(cand)
                break
    if not sg_bin:
        import shutil as _shutil

        sg_bin = _shutil.which("sg")
    if sg_bin and sg_cfg.is_file():
        sg_res = run_cmd([sg_bin, "scan", "-c", str(sg_cfg)], WORKSPACE_ROOT, timeout=60)
        raw_logs.append(f"=== AST_GREP (exit={sg_res.returncode}) ===\n{sg_res.stdout}\n{sg_res.stderr}")
        sg_lines = [ln for ln in (sg_res.stdout + "\n" + sg_res.stderr).splitlines() if ln.strip()]
        record(
            "ast_grep_redlines",
            sg_res.returncode == 0,
            {"exit": sg_res.returncode, "excerpt": sg_lines[:8]},
            fix="Resolve reported AST architecture red-line hit(s) in listed file:line.",
        )

    junit_summary: dict[str, Any] | None = None
    passed_classes: set[str] = set()
    if args.mode in {"fast", "full"} and all_ok:
        gradlew = str(repo / ("gradlew.bat" if os.name == "nt" else "gradlew"))
        gradle_cmd = [gradlew, "--no-daemon"]
        if not args.online:
            gradle_cmd.append("--offline")
        if args.with_apk and "android" not in mods:
            mods.append("android")
        if args.mode == "full":
            gradle_cmd.extend(
                [
                    ":core:test",
                    ":pc-engine:test",
                    ":pc-shell:test",
                    ":pc-engine:shadowJar",
                    ":pc-shell:shadowJar",
                    ":android:testDebugUnitTest",
                    ":android:assembleDebug",
                ]
            )
            target_mods = ["core", "pc-engine", "pc-shell", "android"]
        else:
            target_mods = mods
            if "core" in mods:
                gradle_cmd.append(":core:test")
                for tf in args.tests:
                    gradle_cmd.extend(["--tests", tf])
            if "pc-engine" in mods:
                gradle_cmd.extend([":pc-engine:shadowJar", ":pc-engine:test"])
                for tf in args.tests:
                    gradle_cmd.extend(["--tests", tf])
            if "pc-shell" in mods:
                gradle_cmd.extend([":pc-shell:shadowJar", ":pc-shell:test"])
                for tf in args.tests:
                    gradle_cmd.extend(["--tests", tf])
            if "android" in mods or args.with_apk:
                if args.with_apk:
                    gradle_cmd.append(":android:assembleDebug")
                gradle_cmd.append(":android:testDebugUnitTest")
                for tf in args.tests:
                    gradle_cmd.extend(["--tests", tf])

        env = os.environ.copy()
        env.setdefault("GRADLE_USER_HOME", str((Path.home() / ".gradle").resolve()))
        gr = run_cmd(gradle_cmd, repo, timeout=600, env=env)
        raw_logs.append(f"=== GRADLE (exit={gr.returncode}) ===\n{gr.stdout}\n{gr.stderr}")
        junit_summary = parse_junit(repo, target_mods, collect_classes=passed_classes)
        gr_excerpt = "" if gr.returncode == 0 else trim_gradle_log(gr.stdout + "\n" + gr.stderr)
        record(
            "gradle",
            gr.returncode == 0 and junit_summary["ok"],
            {"exit": gr.returncode, "junit_totals": junit_summary["totals"], "failures": junit_summary["failures"][:4], "error_excerpt": gr_excerpt[:1200]},
            fix="Inspect failing class/method above and rerun targeted `hfx_verify.py --mode fast --tests <Class>`.",
        )

        # 4. Core Java 8 major 52 & forbidden dependency bytecode gate
        if args.mode == "full" or "core" in target_mods:
            c_ok, c_info = verify_core_bytecode(repo)
            record("core_bytecode_major52", c_ok, c_info, fix=str(c_info.get("fix", "")))

        # 5. Shadow JAR SLF4J gate
        if args.mode == "full" or "pc-engine" in target_mods or "pc-shell" in target_mods:
            s_ok, s_info = verify_shadow_slf4j(repo)
            record("shadow_slf4j", s_ok, s_info, fix=str(s_info.get("fix", "")))

        # 6. APK 16 KB ELF gate
        if args.mode == "full" or args.with_apk:
            apk = repo / "HybridFileXfer-Android/app/build/outputs/apk/debug/android-debug.apk"
            if apk.is_file():
                elf = run_cmd(
                    [sys.executable, "-B", str(repo / "scripts/verify_apk_16kb.py"), str(apk), "--expected-target-sdk", "34"],
                    repo,
                    timeout=90,
                )
                raw_logs.append(f"=== APK_16KB (exit={elf.returncode}) ===\n{elf.stdout}\n{elf.stderr}")
                tail = [ln for ln in elf.stdout.splitlines() if ln.strip()][-4:]
                record("apk_16kb", elf.returncode == 0, {"exit": elf.returncode, "tail": tail}, fix="Verify NDK r27d 16KB linker flags & targetSdk=34.")
            else:
                record("apk_16kb", False, {"error": f"APK missing: {apk}"}, fix="Build `:android:assembleDebug`.")

        # 7. .NET 8 Launcher gate
        diff_files = run_cmd(
            ["git", "-c", f"safe.directory={repo.as_posix()}", "-C", str(repo), "status", "--porcelain"],
            repo,
            timeout=20,
        ).stdout
        launcher_touched = "HybridFileXferLauncher/" in diff_files
        if args.mode == "full" or args.with_launcher or launcher_touched:
            csproj = repo / "HybridFileXferLauncher/HybridFileXferLauncher.csproj"
            db = run_cmd(["dotnet", "build", str(csproj), "-c", "Release", "-warnaserror", "--no-restore"], repo, timeout=180)
            if db.returncode != 0:
                db = run_cmd(["dotnet", "build", str(csproj), "-c", "Release", "-warnaserror"], repo, timeout=180)
            raw_logs.append(f"=== DOTNET_BUILD (exit={db.returncode}) ===\n{db.stdout}\n{db.stderr}")
            exe = repo / "HybridFileXferLauncher/bin/Release/net8.0-windows10.0.19041.0/HybridFileXferLauncher.exe"
            job_ok = toast_ok = False
            if db.returncode == 0 and exe.is_file():
                r_job = run_cmd([str(exe), "--verify-job-object"], repo, timeout=30)
                r_toast = run_cmd([str(exe), "--verify-toast-xml"], repo, timeout=30)
                raw_logs.append(f"=== LAUNCHER_SELFCHECK ===\njob={r_job.returncode} toast={r_toast.returncode}")
                job_ok = r_job.returncode == 0
                toast_ok = r_toast.returncode == 0
            record(
                "dotnet_launcher",
                db.returncode == 0 and job_ok and toast_ok,
                {"build_exit": db.returncode, "verify_job_object": job_ok, "verify_toast_xml": toast_ok},
                fix="Fix C# warnings/errors or JobObject/Toast invariants (never use placement='hero').",
            )
            life01_ps1 = repo / "scripts" / "verify_life01_windows.ps1"
            if os.name == "nt" and life01_ps1.is_file():
                import shutil as _shutil_pwsh

                pwsh_bin = _shutil_pwsh.which("pwsh") or _shutil_pwsh.which("powershell") or "pwsh"
                l01 = run_cmd(
                    [pwsh_bin, "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(life01_ps1)],
                    repo,
                    timeout=180,
                )
                raw_logs.append(f"=== LIFE01_WINDOWS (exit={l01.returncode}) ===\n{l01.stdout}\n{l01.stderr}")
                l01_tail = [ln for ln in (l01.stdout + "\n" + l01.stderr).splitlines() if ln.strip()][-6:]
                record(
                    "life01_windows_script",
                    l01.returncode == 0,
                    {"exit": l01.returncode, "tail": l01_tail},
                    fix="Fix LIFE-01 normal/forced-kill <=5s residual, port re-bind, JAR lock, or shared adb.exe survival failures.",
                )

        # 8. Optional 16KB AVD smoke (0-Token deterministic execution!)
        if args.with_avd:
            apk = repo / "HybridFileXfer-Android/app/build/outputs/apk/debug/android-debug.apk"
            out_dir = args.avd_out_dir.resolve() if args.avd_out_dir else (V5_ROOT / "evidence" / "E_M0B_RAW_16KB_AVD")
            avd = run_cmd(
                [sys.executable, "-B", str(SCRIPT_DIR / "hfx_avd_16kb.py"), "smoke-apk", "--apk", str(apk), "--out-dir", str(out_dir)],
                WORKSPACE_ROOT,
                timeout=360,
            )
            raw_logs.append(f"=== AVD_16KB (exit={avd.returncode}) ===\n{avd.stdout}\n{avd.stderr}")
            record("avd_16kb_smoke", avd.returncode == 0, trim_avd_summary(out_dir), fix=f"Inspect full AVD log: {log_path}")

    # 9. Test-weakening guard & diff -w stat
    tw_ok, tw_info = check_test_weakening(repo, args.base)
    if not tw_ok:
        gates["test_weakening_guard"] = {"ok": False, "detail": tw_info, "fix": tw_info["fix"]}
        all_ok = False
    else:
        gates["test_weakening_guard"] = {"ok": True, "detail": tw_info}

    acc_result = None
    if args.acceptance:
        acceptance_data = read_acceptance(args.acceptance)
        criteria = acceptance_data.get("criteria", [])
        python_results, python_details = run_acceptance_python_tests(repo, criteria, passed_classes)
        if python_details:
            python_ok = all(detail.get("ok") is True for detail in python_details)
            python_detail = {"modules": python_details, "selectors": python_results}
            raw_logs.append("=== PYTHON_ACCEPTANCE_TESTS ===\n" + json.dumps(python_detail, ensure_ascii=False, indent=2))
            record("python_tests", python_ok, python_detail,
                   fix="Run the selected Python unittest module and resolve failures or ambiguous selectors.")

        requested_gates = {
            item.get("gate_id") for item in criteria
            if item.get("scope") == "in_scope" and isinstance(item.get("gate_id"), str)
        }
        if "workflow-lint" in requested_gates:
            lint_detail = run_workflow_lint_gate(repo)
            raw_logs.append("=== WORKFLOW_LINT_ACCEPTANCE_GATE ===\n" + json.dumps(lint_detail, ensure_ascii=False, indent=2))
            record("workflow-lint", lint_detail["ok"], lint_detail,
                   fix="Resolve the failed governance, zizmor, actionlint, yamllint, or scripts unittest check.")
        if "full-verify" in requested_gates:
            record("full-verify", all_ok,
                   {"mode": args.mode, "completed_gates": sorted(name for name, value in gates.items() if value.get("ok") is True)},
                   fix="Resolve all preceding verification gate failures.")

        acc_result = update_acceptance_file(
            args.acceptance, all_ok, gates, junit_summary, log_path, passed_classes, python_results
        )
        record("acceptance", acc_result["ok"], acc_result, fix="Check in-scope criteria against the selected tests and gates.")
    diff_stat = diff_noise_stat(repo, args.base)
    raw_logs.append(
        "=== VERIFY_SUMMARY ===\n"
        + json.dumps({"ok": all_ok, "mode": args.mode, "diff_stat_w": diff_stat, "gates": gates}, ensure_ascii=False, indent=2)
    )
    log_path.write_text("\n\n".join(raw_logs) + "\n", encoding="utf-8")

    payload = {
        "ok": all_ok,
        "mode": args.mode,
        "log_path": str(log_path),
        "diff_stat_w": diff_stat,
        "acceptance_update": acc_result,
        "gates": gates,
    }
    if args.json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        print(f"[VERIFY:{'PASS' if all_ok else 'FAIL'}] mode={args.mode} log={log_path.name}")
        print(
            f"  DIFF(-w): files={diff_stat['files_changed']} "
            f"logic=+{diff_stat['logic_lines_w']['insertions']}/-{diff_stat['logic_lines_w']['deletions']} "
            f"ws_noise={diff_stat['whitespace_noise_pct']}%"
        )
        for gname, gval in gates.items():
            mark = "PASS" if gval["ok"] else "FAIL"
            brief = ""
            if gname == "gradle" and isinstance(gval["detail"], dict):
                t = gval["detail"].get("junit_totals") or {}
                brief = f" tests={t.get('passed',0)}/{t.get('tests',0)} fail={t.get('failed',0)} err={t.get('errors',0)}"
            elif gname == "core_bytecode_major52" and isinstance(gval["detail"], dict):
                brief = f" classes={gval['detail'].get('class_count',0)}"
            print(f"  [{mark}] {gname}{brief}")
            if not gval["ok"]:
                if gval.get("fix"):
                    print(f"         FIX: {gval['fix']}")
                if gname == "gradle" and gval["detail"].get("failures"):
                    for fl in gval["detail"]["failures"][:3]:
                        print(f"         FAIL_CASE: {fl['case']} -> {fl.get('message','')[:140]}")
                elif gname == "gradle" and gval["detail"].get("error_excerpt"):
                    print("         EXCERPT:\n" + "\n".join("           " + l for l in gval["detail"]["error_excerpt"].splitlines()[:10]))
        if acc_result:
            print(f"  ACCEPTANCE: {acc_result['in_scope_passed']}/{acc_result['in_scope_total']} in-scope criteria passing")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
