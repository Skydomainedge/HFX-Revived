#!/usr/bin/env python3
"""HFX Harness Engineering — 0-Token Preflight Environment & Hygiene Gate.

Catches deterministic environment noise BEFORE any Codex worker burns tokens:
  - ENV_NOISE: AUTOCRLF_TRUE (repo-local core.autocrlf not set to false)
  - ENV_NOISE: CRLF_DETECTED / BOM_DETECTED / MISSING_EOF_NEWLINE on touched/lane files
  - ENV_NOISE: WHITESPACE_DIFF_NOISE (>30% whitespace-only diff churn)
  - SPEC_PREMISE_ERROR: missing referenced file paths or non-existent Launcher CLI flags
  - TOOLCHAIN_MISSING / HOOK_MISSING / CONCURRENT_WORKER_ACTIVE warnings

Supports deterministic zero-LLM remediation:
  python -B v5_planning/scripts/hfx_preflight.py --fix-eol [--paths core/src/main/...]
  python -B v5_planning/scripts/hfx_preflight.py --install-hook
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import stat
import subprocess
import sys
from pathlib import Path
from typing import Any

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
if hasattr(sys.stderr, "reconfigure"):
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

WORKSPACE_ROOT = Path(__file__).resolve().parents[2]
V5_ROOT = WORKSPACE_ROOT / "v5_planning"
REPO_ROOT = WORKSPACE_ROOT if (WORKSPACE_ROOT / "settings.gradle.kts").is_file() else WORKSPACE_ROOT / "HybridFileXfer"
LIVE_STATUS_FILE = V5_ROOT / "evidence" / "codex_receipts" / "live_status.json"

LF_TEXT_EXTS = {
    ".java",
    ".kt",
    ".kts",
    ".gradle",
    ".aidl",
    ".cpp",
    ".cc",
    ".c",
    ".h",
    ".hpp",
    ".xml",
    ".json",
    ".jsonc",
    ".md",
    ".py",
    ".yml",
    ".yaml",
    ".sh",
    ".toml",
    ".properties",
    ".pro",
}
LF_EXACT_NAMES = {"gradlew", ".gitattributes", ".editorconfig", ".gitignore", "CMakeLists.txt"}
WIN_CRLF_NO_BOM_EXTS = {".bat", ".cmd"}
WIN_PS1_EXTS = {".ps1"}
LAUNCHER_EXEMPT_PREFIX = "HybridFileXferLauncher/"


def git_run(repo: Path, *args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", "-c", f"safe.directory={repo.as_posix()}", "-C", str(repo), *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )


def classify_eol_policy(rel_posix: str) -> str:
    """Return 'lf', 'win_bat', 'win_ps1', 'launcher_exempt', or 'skip'."""
    norm = rel_posix.replace("\\", "/")
    while norm.startswith("./"):
        norm = norm[2:]
    norm = norm.lstrip("/")
    if norm.startswith("third_party/"):
        return "skip"
    if norm.startswith(LAUNCHER_EXEMPT_PREFIX):
        p = Path(norm)
        if p.suffix.lower() in {".cs", ".csproj", ".sln", ".config"} or p.name == ".editorconfig":
            return "launcher_exempt"
    p = Path(norm)
    ext = p.suffix.lower()
    if ext in WIN_CRLF_NO_BOM_EXTS or p.name == "gradlew.bat":
        return "win_bat"
    if ext in WIN_PS1_EXTS:
        return "win_ps1"
    if ext in LF_TEXT_EXTS or p.name in LF_EXACT_NAMES:
        return "lf"
    return "skip"


def collect_target_files(repo: Path, mode: str, explicit_paths: list[str]) -> list[str]:
    if explicit_paths:
        out: list[str] = []
        for raw in explicit_paths:
            for part in raw.split(","):
                norm = part.strip().replace("\\", "/")
                while norm.startswith("./"):
                    norm = norm[2:]
                norm = norm.lstrip("/")
                norm = norm.removeprefix("HybridFileXfer/")
                if not norm:
                    continue
                target = repo / norm
                if target.is_file():
                    out.append(norm)
                elif target.is_dir():
                    for f in sorted(target.rglob("*")):
                        if f.is_file() and ".git" not in f.parts and "build" not in f.parts:
                            out.append(f.relative_to(repo).as_posix())
        return sorted(set(out))

    if mode == "staged":
        proc = git_run(repo, "diff", "--cached", "--name-only", "--diff-filter=ACM")
        return sorted({ln.strip().replace("\\", "/") for ln in proc.stdout.splitlines() if ln.strip()})

    # Default: all uncommitted working-tree (staged + unstaged + untracked)
    proc = git_run(repo, "status", "--porcelain=v1", "-uall")
    files: set[str] = set()
    for ln in proc.stdout.splitlines():
        if len(ln) < 4:
            continue
        code = ln[:2]
        if "D" in code:
            continue
        rel = ln[3:].strip()
        if " -> " in rel:
            rel = rel.split(" -> ", 1)[1].strip()
        files.add(rel.strip('"').replace("\\", "/"))
    return sorted(files)


def inspect_files_eol(repo: Path, rel_paths: list[str]) -> dict[str, Any]:
    crlf_files: list[str] = []
    bom_files: list[str] = []
    missing_eof: list[str] = []
    bad_utf8: list[str] = []
    checked = 0

    for rel in rel_paths:
        policy = classify_eol_policy(rel)
        if policy in {"skip", "launcher_exempt"}:
            continue
        fp = repo / rel
        if not fp.is_file():
            continue
        raw = fp.read_bytes()
        if b"\x00" in raw[:4096]:
            continue
        checked += 1

        if policy == "lf":
            if raw.startswith(b"\xef\xbb\xbf"):
                bom_files.append(rel)
            if b"\r\n" in raw:
                crlf_files.append(rel)
            if raw and not raw.endswith(b"\n"):
                missing_eof.append(rel)
            try:
                raw.decode("utf-8")
            except UnicodeDecodeError:
                bad_utf8.append(rel)
        elif policy == "win_bat":
            if raw.startswith(b"\xef\xbb\xbf"):
                bom_files.append(rel)
            try:
                raw.decode("utf-8")
            except UnicodeDecodeError:
                bad_utf8.append(rel)
        elif policy == "win_ps1":
            try:
                raw.decode("utf-8-sig")
            except UnicodeDecodeError:
                bad_utf8.append(rel)

    return {
        "checked_files": checked,
        "crlf_files": crlf_files,
        "bom_files": bom_files,
        "missing_eof_files": missing_eof,
        "bad_utf8_files": bad_utf8,
    }


def fix_eol_files(repo: Path, rel_paths: list[str]) -> list[str]:
    fixed: list[str] = []
    for rel in rel_paths:
        policy = classify_eol_policy(rel)
        if policy != "lf":
            continue
        fp = repo / rel
        if not fp.is_file():
            continue
        raw = fp.read_bytes()
        if b"\x00" in raw[:4096]:
            continue
        new_raw = raw
        if new_raw.startswith(b"\xef\xbb\xbf"):
            new_raw = new_raw[3:]
        if b"\r\n" in new_raw:
            new_raw = new_raw.replace(b"\r\n", b"\n")
        if new_raw and not new_raw.endswith(b"\n"):
            new_raw += b"\n"
        if new_raw != raw:
            fp.write_bytes(new_raw)
            fixed.append(rel)
    return fixed


def check_spec_premises(repo: Path, spec_path: Path) -> list[dict[str, str]]:
    issues: list[dict[str, str]] = []
    if not spec_path.is_file():
        return [
            {
                "code": "SPEC_PREMISE_ERROR: SPEC_NOT_FOUND",
                "detail": f"Spec file does not exist: {spec_path}",
                "fix": "Create the spec file before dispatching Codex.",
            }
        ]
    text = spec_path.read_text(encoding="utf-8", errors="replace")

    # 1. Verify any HybridFileXferLauncher.exe --flag references exist in Program.cs
    launcher_prog = repo / "HybridFileXferLauncher" / "Program.cs"
    if launcher_prog.is_file() and "HybridFileXferLauncher" in text:
        prog_txt = launcher_prog.read_text(encoding="utf-8-sig", errors="replace")
        supported_flags = set(re.findall(r'"(--[a-zA-Z0-9-]+)=?"', prog_txt))
        mentioned_flags: set[str] = set()
        for ln in text.splitlines():
            m_exe = re.search(r"HybridFileXferLauncher(?:\.exe)?\s+(.*)", ln)
            if m_exe:
                for fl in re.findall(r"(--[a-zA-Z0-9-]+)", m_exe.group(1)):
                    if fl not in {"--no-restore", "--verify-no-changes", "--severity", "--verbosity"}:
                        mentioned_flags.add(fl)
        unknown = sorted(fl for fl in mentioned_flags if fl not in supported_flags)
        if unknown:
            issues.append(
                {
                    "code": "SPEC_PREMISE_ERROR: UNKNOWN_LAUNCHER_FLAG",
                    "detail": f"Spec references unsupported HybridFileXferLauncher flags: {unknown}",
                    "fix": f"Replace with real flags from Program.cs: {sorted(supported_flags)}",
                }
            )

    # 2. Verify explicit existing source paths referenced in backticks (skip wildcards & '(new)' lines)
    for idx, line in enumerate(text.splitlines(), 1):
        if any(marker in line.lower() for marker in ("(new)", "新建", "create ", "new file")):
            continue
        for token in re.findall(r"`([A-Za-z0-9_./-]+\.(?:java|cs|kts|py|xml|aidl|ps1|bat|sh))`", line):
            if "*" in token or "..." in token or token.startswith("v5_planning/"):
                continue
            if re.match(r"^\.[a-z0-9]+/\.[a-z0-9]+", token, re.IGNORECASE):
                continue
            rel = token.removeprefix("HybridFileXfer/")
            if "/" in rel and not (repo / rel).exists():
                issues.append(
                    {
                        "code": "SPEC_PREMISE_ERROR: MISSING_PATH",
                        "detail": f"{spec_path.name}:L{idx} references non-existent path `{token}`",
                        "fix": f"Verify path via `python -B v5_planning/scripts/hfx_sym.py files --glob '*{Path(rel).name}'` or mark `(new)`.",
                    }
                )
    return issues


def check_diff_noise(repo: Path) -> dict[str, Any]:
    raw_p = git_run(repo, "diff", "--numstat")
    w_p = git_run(repo, "diff", "-w", "--numstat")

    def _sum(txt: str) -> int:
        tot = 0
        for ln in txt.splitlines():
            parts = ln.split("\t")
            if len(parts) == 3 and parts[0].isdigit() and parts[1].isdigit():
                tot += int(parts[0]) + int(parts[1])
        return tot

    r_tot = _sum(raw_p.stdout)
    w_tot = _sum(w_p.stdout)
    ws_only = max(0, r_tot - w_tot)
    pct = round(ws_only * 100.0 / r_tot, 1) if r_tot > 0 else 0.0
    return {"raw_lines": r_tot, "logic_lines_w": w_tot, "ws_only_lines": ws_only, "ws_noise_pct": pct}


def install_pre_commit_hook(repo: Path) -> dict[str, Any]:
    git_run(repo, "config", "--local", "core.autocrlf", "false")
    git_run(repo, "config", "--local", "core.safecrlf", "false")
    hook_path = repo / ".git" / "hooks" / "pre-commit"
    preflight_posix = (Path(__file__).resolve()).as_posix()
    hook_script = (
        "#!/bin/sh\n"
        "# HFX Harness Engineering — 0-Token Staged Preflight Guard\n"
        "set -e\n"
        f'python -B "{preflight_posix}" --staged --strict-eol\n'
    )
    hook_path.write_bytes(hook_script.encode("utf-8"))
    try:
        mode = hook_path.stat().st_mode
        hook_path.chmod(mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)
    except OSError:
        pass
    return {
        "ok": True,
        "hook_path": str(hook_path),
        "core_autocrlf_local": "false",
    }


def resolve_effective_repo(explicit_repo: Path | None) -> Path:
    if explicit_repo is not None:
        return explicit_repo.resolve()
    # When invoked from a git hook inside a linked worktree, resolve that worktree root
    # so file byte checks inspect the worktree being committed instead of main REPO_ROOT.
    try:
        proc = subprocess.run(
            ["git", "rev-parse", "--show-toplevel"],
            cwd=str(Path.cwd()),
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        if proc.returncode == 0 and proc.stdout.strip():
            return Path(proc.stdout.strip()).resolve()
    except OSError:
        pass
    return REPO_ROOT.resolve()


def main() -> int:
    parser = argparse.ArgumentParser(description="HFX 0-Token Preflight Environment & Hygiene Gate")
    parser.add_argument("--repo", type=Path, default=None)
    parser.add_argument("--staged", action="store_true", help="Inspect only git staged files (for pre-commit)")
    parser.add_argument("--paths", action="append", default=[], help="Explicit repo-relative paths/dirs to inspect")
    parser.add_argument("--spec", type=Path, help="Optional Spec Markdown file to validate file/flag premises")
    parser.add_argument("--fix-eol", action="store_true", help="Auto-normalize LF/no-BOM/EOF newline on target LF files")
    parser.add_argument("--install-hook", action="store_true", help="Set local core.autocrlf=false and install pre-commit hook")
    parser.add_argument("--strict-eol", action="store_true", help="Fail with non-zero exit if CRLF/BOM/EOF violations found")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON only")
    args = parser.parse_args()

    repo = resolve_effective_repo(args.repo)
    if args.install_hook:
        res = install_pre_commit_hook(repo)
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0

    mode = "staged" if args.staged else "working"
    targets = collect_target_files(repo, mode, args.paths)

    if args.fix_eol:
        fixed = fix_eol_files(repo, targets)
        print(json.dumps({"ok": True, "fixed_count": len(fixed), "fixed_files": fixed}, ensure_ascii=False, indent=2))
        return 0

    blockers: list[dict[str, str]] = []
    warnings: list[dict[str, str]] = []

    # 1. Local core.autocrlf check
    ac_local = git_run(repo, "config", "--local", "--get", "core.autocrlf").stdout.strip().lower()
    ac_eff = git_run(repo, "config", "--get", "core.autocrlf").stdout.strip().lower()
    if ac_eff == "true":
        blockers.append(
            {
                "code": "ENV_NOISE: AUTOCRLF_TRUE",
                "detail": f"Effective git core.autocrlf=true (local='{ac_local or 'unset'}') causes Windows CRLF churn.",
                "fix": "python -B v5_planning/scripts/hfx_preflight.py --install-hook",
            }
        )

    # 2. EOL / BOM / EOF check on target files
    eol = inspect_files_eol(repo, targets)
    if eol["crlf_files"]:
        blockers.append(
            {
                "code": "ENV_NOISE: CRLF_DETECTED",
                "detail": f"{len(eol['crlf_files'])} LF-policy file(s) contain CRLF: {eol['crlf_files'][:8]}",
                "fix": "python -B v5_planning/scripts/hfx_preflight.py --fix-eol",
            }
        )
    if eol["bom_files"]:
        blockers.append(
            {
                "code": "ENV_NOISE: BOM_DETECTED",
                "detail": f"{len(eol['bom_files'])} file(s) contain forbidden UTF-8 BOM: {eol['bom_files'][:8]}",
                "fix": "python -B v5_planning/scripts/hfx_preflight.py --fix-eol",
            }
        )
    if eol["missing_eof_files"]:
        blockers.append(
            {
                "code": "ENV_NOISE: MISSING_EOF_NEWLINE",
                "detail": f"{len(eol['missing_eof_files'])} file(s) lack trailing LF: {eol['missing_eof_files'][:8]}",
                "fix": "python -B v5_planning/scripts/hfx_preflight.py --fix-eol",
            }
        )
    if eol["bad_utf8_files"]:
        blockers.append(
            {
                "code": "ENV_NOISE: INVALID_UTF8",
                "detail": f"Invalid UTF-8 decoding in: {eol['bad_utf8_files'][:8]}",
                "fix": "Re-save listed files as UTF-8 without BOM.",
            }
        )

    # 3. Whitespace diff noise check
    diff_stat = check_diff_noise(repo)
    if diff_stat["raw_lines"] >= 40 and diff_stat["ws_noise_pct"] >= 30.0:
        warnings.append(
            {
                "code": "ENV_NOISE: WHITESPACE_DIFF_NOISE",
                "detail": (
                    f"Working tree diff has {diff_stat['ws_only_lines']}/{diff_stat['raw_lines']} "
                    f"({diff_stat['ws_noise_pct']}%) whitespace-only lines."
                ),
                "fix": "Inspect with `git -C HybridFileXfer diff -w --stat` and normalize CRLF via `--fix-eol`.",
            }
        )

    # 4. Staged secret/binary guard when running as pre-commit
    if args.staged:
        for rel in targets:
            if re.search(r"\.(jks|keystore|p12|pfx|pem|key|apk|aab|exe|dll)$", rel, re.IGNORECASE) or rel == "local.properties":
                blockers.append(
                    {
                        "code": "REPO_HYGIENE: FORBIDDEN_BINARY_OR_SECRET",
                        "detail": f"Staged forbidden artifact/secret: {rel}",
                        "fix": f"git -C HybridFileXfer reset HEAD -- {rel}",
                    }
                )
            if rel.endswith(".jar") and rel != "gradle/wrapper/gradle-wrapper.jar":
                blockers.append(
                    {
                        "code": "REPO_HYGIENE: FORBIDDEN_JAR",
                        "detail": f"Staged unauthorized JAR: {rel}",
                        "fix": f"git -C HybridFileXfer reset HEAD -- {rel}",
                    }
                )

    # 5. Optional Spec premise validation
    if args.spec:
        blockers.extend(check_spec_premises(repo, args.spec))

    # 6. Pre-commit hook & CLI tool availability (advisory warnings)
    hook_ok = (repo / ".git" / "hooks" / "pre-commit").is_file()
    if not hook_ok:
        warnings.append(
            {
                "code": "HOOK_MISSING",
                "detail": "HybridFileXfer/.git/hooks/pre-commit is not installed.",
                "fix": "python -B v5_planning/scripts/hfx_preflight.py --install-hook",
            }
        )
    extra_path_dirs: list[str] = []
    if os.name == "nt":
        local_app = Path(os.environ.get("LOCALAPPDATA") or (Path.home() / "AppData/Local"))
        for cand in [local_app / "Microsoft/WinGet/Links", Path(r"C:\Program Files\Git\usr\bin")] + list(
            (local_app / "Microsoft/WinGet/Packages").glob("ast-grep.ast-grep*")
            if (local_app / "Microsoft/WinGet/Packages").is_dir()
            else []
        ):
            if cand.is_dir():
                extra_path_dirs.append(str(cand))
    search_path = os.pathsep.join(extra_path_dirs + [os.environ.get("PATH", "")]) if extra_path_dirs else os.environ.get("PATH", "")
    cli_tools = {
        t: bool(shutil.which(t, path=search_path))
        for t in ("rg", "fd", "sg", "jq", "ruff", "actionlint", "ctags", "git", "python", "java", "dotnet")
    }

    ok = len(blockers) == 0
    payload = {
        "ok": ok,
        "mode": mode,
        "repo": str(repo),
        "target_file_count": len(targets),
        "eol_checked": eol["checked_files"],
        "diff_noise": diff_stat,
        "hook_installed": hook_ok,
        "cli_tools": cli_tools,
        "blockers": blockers,
        "warnings": warnings,
    }
    if args.json:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        status = "PASS" if ok else "BLOCKED"
        print(
            f"[PREFLIGHT:{status}] mode={mode} files={len(targets)} checked_eol={eol['checked_files']} "
            f"ws_noise={diff_stat['ws_noise_pct']}% hook={'ON' if hook_ok else 'OFF'}"
        )
        for b in blockers:
            print(f"  [BLOCK] {b['code']}: {b['detail']}")
            print(f"          FIX: {b['fix']}")
        for w in warnings:
            print(f"  [WARN]  {w['code']}: {w['detail']}")
            print(f"          FIX: {w['fix']}")
    return 0 if ok else 2


if __name__ == "__main__":
    sys.exit(main())
