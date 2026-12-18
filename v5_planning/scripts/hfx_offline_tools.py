"""Shared host toolbox resolution; never prefer WinGet reparse points."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path

TOOLS_ROOT = (Path("C:/Users/Skydo") if os.name == "nt" else Path.home()) / ".gemlatch-hfx/tools"


def toolbox_bins() -> list[str]:
    return [str(p) for p in (TOOLS_ROOT, TOOLS_ROOT / "lint-venv/Scripts") if p.is_dir()]


def find_zizmor() -> str | None:
    local = TOOLS_ROOT / "zizmor.exe"
    if local.is_file():
        return str(local)
    found = shutil.which("zizmor")
    if found:
        return found
    old = Path.home() / ".gemini/antigravity/brain/89ef7fbd-94ad-4360-a79d-6eea011253cb/scratch/zizmor_win/zizmor.exe"
    return str(old) if old.is_file() else None


def find_actionlint() -> str | None:
    local = TOOLS_ROOT / "actionlint.exe"
    if local.is_file():
        return str(local)
    found = shutil.which("actionlint")
    if found:
        return found
    if os.name == "nt":
        packages = Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft/WinGet/Packages"
        if packages.is_dir():
            return next((str(p) for p in packages.rglob("actionlint.exe")), None)
    return None


def find_yamllint() -> list[str] | None:
    scripts = TOOLS_ROOT / "lint-venv/Scripts"
    if (scripts / "yamllint.exe").is_file():
        return [str(scripts / "yamllint.exe")]
    if (scripts / "python.exe").is_file():
        return [str(scripts / "python.exe"), "-B", "-m", "yamllint"]
    cmd = [sys.executable, "-B", "-m", "yamllint"]
    try:
        result = subprocess.run(cmd + ["--version"], capture_output=True, timeout=2, check=False)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return cmd if result.returncode == 0 else None
