#!/usr/bin/env python3
"""HFX Harness Engineering — Deterministic Log, JUnit XML, AVD & Diff Trimmer (0-Token Layer).

Zero third-party dependencies (Python 3 stdlib only). Guarantees bounded <=4 KB stdout so
Codex workers and the Coordinator never ingest raw 40 KB+ logs, JUnit dumps, or full diffs.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
if hasattr(sys.stderr, "reconfigure"):
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

WORKSPACE_ROOT = Path(__file__).resolve().parents[2]
REPO_ROOT = WORKSPACE_ROOT if (WORKSPACE_ROOT / "settings.gradle.kts").is_file() else WORKSPACE_ROOT / "HybridFileXfer"
MAX_OUT_BYTES = 3800
JUNIT_PATHS = {
    "core": "core/build/test-results/test",
    "pc-engine": "pc-engine/build/test-results/test",
    "pc-shell": "pc-shell/build/test-results/test",
    "android": "HybridFileXfer-Android/app/build/test-results/testDebugUnitTest",
}


def _cap(text: str, limit: int = MAX_OUT_BYTES) -> str:
    raw = text.encode("utf-8")
    if len(raw) <= limit:
        return text
    suffix = f"\n... [TRUNCATED; cap={limit} bytes]"
    return raw[:max(0, limit - len(suffix))].decode("utf-8", errors="ignore") + suffix[:limit]


def class_matches(name: str, classes: set[str]) -> bool:
    return name in classes or sum(candidate.rsplit(".", 1)[-1] == name for candidate in classes) == 1


def parse_junit(
    repo_root: Path = REPO_ROOT,
    modules: list[str] | None = None,
    assert_classes: list[str] | None = None,
    *,
    collect_classes: set[str] | None = None,
) -> dict[str, Any]:
    filter_set = {mod.strip().lower() for mod in modules} if modules is not None else None
    summary: dict[str, Any] = {
        "ok": True,
        "totals": {"tests": 0, "passed": 0, "failed": 0, "errors": 0, "skipped": 0},
        "modules": {},
        "failures": [],
        "matched_classes": [],
        "missing_assert_classes": [],
    }
    passed_classes: set[str] = set()

    for mod_name, relative in JUNIT_PATHS.items():
        if filter_set is not None and mod_name not in filter_set:
            continue
        xml_dir = repo_root / relative
        mod_stat = {"tests": 0, "passed": 0, "failed": 0, "errors": 0, "skipped": 0, "files": 0}
        if xml_dir.is_dir():
            for xf in sorted(xml_dir.glob("TEST-*.xml")):
                mod_stat["files"] += 1
                try:
                    root = ET.parse(xf).getroot()
                    counts = [int(root.attrib.get(key, 0)) for key in ("tests", "failures", "errors", "skipped")]
                    if min(counts) < 0 or sum(counts[1:]) > counts[0]:
                        raise ValueError("inconsistent suite totals")
                except (ET.ParseError, ValueError, OSError) as exc:
                    summary["ok"] = False
                    summary["failures"].append({"module": mod_name, "case": xf.name, "message": f"XML parse error: {exc}"})
                    continue
                tests, failed, errors, skipped = counts
                passed = tests - failed - errors - skipped
                mod_stat["tests"] += tests
                mod_stat["passed"] += passed
                mod_stat["failed"] += failed
                mod_stat["errors"] += errors
                mod_stat["skipped"] += skipped
                suite_name = root.attrib.get("name", xf.stem)
                if passed == tests and passed > 0:
                    passed_classes.add(suite_name)
                for tc in root.findall("testcase"):
                    cname = tc.attrib.get("classname", suite_name)
                    mname = tc.attrib.get("name", "?")
                    fail_el = tc.find("failure")
                    err_el = tc.find("error")
                    bad = fail_el if fail_el is not None else err_el
                    if bad is not None:
                        summary["ok"] = False
                        msg = (bad.attrib.get("message") or "").strip()
                        body_lines = [ln.rstrip() for ln in (bad.text or "").splitlines() if ln.strip()][:12]
                        summary["failures"].append(
                            {
                                "module": mod_name,
                                "case": f"{cname}.{mname}",
                                "message": msg[:240],
                                "stack_top": body_lines,
                            }
                        )
        summary["modules"][mod_name] = mod_stat
        for k in ("tests", "passed", "failed", "errors", "skipped"):
            summary["totals"][k] += mod_stat[k]

    if summary["totals"]["failed"] > 0 or summary["totals"]["errors"] > 0:
        summary["ok"] = False

    missing = sorted((filter_set or set()) - summary["modules"].keys())
    if filter_set is not None:
        missing.extend(name for name, stats in summary["modules"].items() if not stats["passed"])
    if missing or not summary["totals"]["passed"]:
        summary["ok"] = False
        summary["failures"].append({"case": ",".join(missing) or "JUnit", "message": "No passing tests"})
    if assert_classes:
        for needle in assert_classes:
            if class_matches(needle, passed_classes):
                summary["matched_classes"].append(needle)
            else:
                summary["missing_assert_classes"].append(needle)
                summary["ok"] = False
        summary["matched_classes"] = sorted(set(summary["matched_classes"]))

    # Cap failure list to keep stdout concise
    if len(summary["failures"]) > 8:
        extra = len(summary["failures"]) - 8
        summary["failures"] = summary["failures"][:8]
        summary["truncated_failures"] = extra
    if collect_classes is not None and summary["ok"]:
        collect_classes.update(passed_classes)
    return summary


def trim_gradle_log(text: str) -> str:
    lines = text.splitlines()
    picked: list[str] = []
    in_failure_block = False
    fail_lines = 0
    for idx, line in enumerate(lines, 1):
        s = line.strip()
        if re.search(r"(^> Task :.*FAILED|BUILD (SUCCESSFUL|FAILED)|\berror:\s|error CS\d+:|FAILURES!!!)", line):
            picked.append(f"L{idx}: {line[:220]}")
        elif s.startswith("FAILURE:"):
            in_failure_block = True
            fail_lines = 0
            picked.append(f"L{idx}: {line[:220]}")
        elif in_failure_block:
            if s.startswith("* Try:") or fail_lines >= 15:
                in_failure_block = False
            elif s:
                picked.append(f"L{idx}: {line[:220]}")
                fail_lines += 1
        elif re.search(r"\.(?:java|kt|kts|cs|cpp|h):\d+:.*(?:error|warning):", line, re.IGNORECASE):
            picked.append(f"L{idx}: {line[:220]}")
    if not picked:
        picked = [f"L{i}: {ln[:200]}" for i, ln in enumerate(lines[-25:], max(1, len(lines) - 24))]
    return _cap("\n".join(picked[:50]))


def trim_avd_summary(target: Path) -> dict[str, Any]:
    if target.is_dir():
        for name in ("current_verification.json", "verification.json", "avd16k_smoke_summary.json"):
            cand = target / name
            if cand.is_file():
                target = cand
                break
    if not target.is_file():
        return {"ok": False, "error": f"AVD summary not found: {target}"}
    try:
        data = json.loads(target.read_text(encoding="utf-8", errors="replace"))
    except json.JSONDecodeError as exc:
        return {"ok": False, "error": f"Invalid JSON in {target}: {exc}"}

    compact: dict[str, Any] = {"source": str(target)}
    for key in (
        "ok",
        "passed",
        "page_size",
        "apk_sha256",
        "native_libs_loaded",
        "dlopen_pass",
        "fatal_count",
        "anr_count",
        "launch_ok",
        "checks_passed",
        "checks_total",
        "summary",
        "verdict",
        "errors",
    ):
        if key in data:
            compact[key] = data[key]
    if len(compact) == 1:
        # Generic compact top-level preview
        for k, v in list(data.items())[:12]:
            compact[k] = v if isinstance(v, (bool, int, float, str)) else f"<{type(v).__name__}:{len(v)}>"
    return compact


def diff_noise_stat(repo_root: Path = REPO_ROOT, base: str | None = None) -> dict[str, Any]:
    args_raw = ["git", "-C", str(repo_root), "diff", "--numstat"]
    args_w = ["git", "-C", str(repo_root), "diff", "-w", "--numstat"]
    args_raw.append(base or "HEAD")
    args_w.append(base or "HEAD")

    def _run_numstat(cmd: list[str]) -> tuple[int, int, dict[str, tuple[int, int]]]:
        p = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False)
        ins_tot = del_tot = 0
        per_file: dict[str, tuple[int, int]] = {}
        for ln in p.stdout.splitlines():
            parts = ln.split("\t")
            if len(parts) == 3 and parts[0].isdigit() and parts[1].isdigit():
                i, d = int(parts[0]), int(parts[1])
                ins_tot += i
                del_tot += d
                per_file[parts[2]] = (i, d)
        return ins_tot, del_tot, per_file

    r_ins, r_del, r_map = _run_numstat(args_raw)
    w_ins, w_del, w_map = _run_numstat(args_w)
    raw_tot = r_ins + r_del
    w_tot = w_ins + w_del
    ws_only = max(0, raw_tot - w_tot)
    ws_ratio = round((ws_only * 100.0 / raw_tot), 1) if raw_tot > 0 else 0.0
    noisy_files = []
    for f, (ri, rd) in sorted(r_map.items()):
        wi, wd = w_map.get(f, (0, 0))
        f_ws = (ri + rd) - (wi + wd)
        if f_ws >= 20 and f_ws > (wi + wd):
            noisy_files.append({"file": f, "raw": ri + rd, "logic_w": wi + wd, "ws_only": f_ws})
    return {
        "base": base or "HEAD",
        "files_changed": len(r_map),
        "raw_lines": {"insertions": r_ins, "deletions": r_del, "total": raw_tot},
        "logic_lines_w": {"insertions": w_ins, "deletions": w_del, "total": w_tot},
        "whitespace_only_lines": ws_only,
        "whitespace_noise_pct": ws_ratio,
        "noisy_files": noisy_files[:10],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="HFX Deterministic Log/JUnit/AVD/Diff Trimmer")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_j = sub.add_parser("junit", help="Parse Gradle JUnit XML reports into compact JSON")
    p_j.add_argument("--repo", type=Path, default=REPO_ROOT)
    p_j.add_argument("--modules", help="Comma-separated modules (core,pc-engine,pc-shell,android)")
    p_j.add_argument("--assert-class", action="append", default=[], help="Require matching test class passed")

    p_g = sub.add_parser("gradle", help="Extract errors/failures/summary from Gradle or dotnet log")
    p_g.add_argument("logfile", nargs="?", help="Log file path (or omit to read stdin)")

    p_a = sub.add_parser("avd", help="Summarize AVD 16KB smoke JSON without reading raw logcat")
    p_a.add_argument("target", type=Path, help="Path to AVD evidence directory or summary JSON")

    p_d = sub.add_parser("diff-stat", help="Compare git diff vs git diff -w to quantify whitespace noise")
    p_d.add_argument("--repo", type=Path, default=REPO_ROOT)
    p_d.add_argument("--base", help="Optional git base ref (defaults to working tree vs index/HEAD)")

    p_t = sub.add_parser("tail", help="Bounded log reader with optional regex filter (cap 3.8KB)")
    p_t.add_argument("logfile", type=Path)
    p_t.add_argument("--lines", type=int, default=50)
    p_t.add_argument("--grep", help="Optional regex filter")

    args = parser.parse_args()

    if args.cmd == "junit":
        mods = [m for m in (args.modules or "").split(",") if m.strip()] or None
        res = parse_junit(args.repo, mods, args.assert_class)
        print(_cap(json.dumps(res, ensure_ascii=False, indent=2)))
        return 0 if res["ok"] else 1

    if args.cmd == "gradle":
        raw = Path(args.logfile).read_text(encoding="utf-8", errors="replace") if args.logfile else sys.stdin.read()
        print(trim_gradle_log(raw))
        return 0

    if args.cmd == "avd":
        res = trim_avd_summary(args.target)
        print(_cap(json.dumps(res, ensure_ascii=False, indent=2)))
        return 0 if res.get("ok", True) is not False else 1

    if args.cmd == "diff-stat":
        res = diff_noise_stat(args.repo, args.base)
        print(_cap(json.dumps(res, ensure_ascii=False, indent=2)))
        return 0

    if args.cmd == "tail":
        if not args.logfile.is_file():
            print(f"[FAIL] File not found: {args.logfile}", file=sys.stderr)
            return 1
        lines = args.logfile.read_text(encoding="utf-8", errors="replace").splitlines()
        if args.grep:
            pat = re.compile(args.grep, re.IGNORECASE)
            lines = [f"L{i}: {ln}" for i, ln in enumerate(lines, 1) if pat.search(ln)]
        else:
            start = max(1, len(lines) - args.lines + 1)
            lines = [f"L{i}: {ln}" for i, ln in enumerate(lines[-args.lines :], start)]
        print(_cap("\n".join(lines[-args.lines :])))
        return 0

    return 1


if __name__ == "__main__":
    sys.exit(main())
