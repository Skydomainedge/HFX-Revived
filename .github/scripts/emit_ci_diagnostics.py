#!/usr/bin/env python3
"""Emit a bounded, redacted CI diagnostics document."""
from __future__ import annotations

import argparse
import json
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

MAX_BYTES = 16_384
ANSI = re.compile(r"\x1b\[[0-?]*[ -/]*[@-~]")
SECRETS = [
    re.compile(r"github_pat_[A-Za-z0-9_]+", re.I),
    re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}", re.I),
    re.compile(r"AIza[0-9A-Za-z_-]{20,}"),
    re.compile(r"(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]+"),
    re.compile(
        r"(?i)\b(password|passwd|secret|token|keystore(?:_password)?|key_password|api_key|access_token|client_secret)\b"
        r"\s*(?:\\?['\"]\\?)?\s*[:=]\s*"
        r"(?:\\\"(?:\\\\.|[^\"\\])*\\\"|"
        r"\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'|[^\s,;}\]]+)"
        r"[^\s,;}\]]*"
    ),
    re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----.*?-----END (?:RSA |EC |OPENSSH )?PRIVATE KEY-----", re.S),
]
SECRET_KEY = re.compile(
    r"(?i)\b(password|passwd|secret|token|keystore(?:_password)?|key_password|"
    r"api_key|access_token|client_secret)\b(?:\\*[\"'])?\s*(?:\\*[\"'])?\s*[:=]\s*"
)
NOISE = re.compile(r"(?i)(?:post checkout[^\n]*|orphan process[^\n]*)")
ERROR_SIGNAL = re.compile(
    r"(?i)(\[FAIL\]|::error::|\berror\b|\bfail(?:ed|ure)?\b|exception|assertionerror|"
    r"error CS\d+|RPC rejected|WSAEACCES|(?:zizmor|actionlint|yamllint).*error)"
)
REPRODUCE = {
    "format_governance": "python .github/scripts/check_format_and_governance.py --pr-base main --working-tree",
    "life01_leak": ".\\gradlew.bat :pc-engine:shadowJar --no-daemon; pwsh -NoProfile -File scripts/verify_life01_windows.ps1",
    "launcher_verify": "dotnet build HybridFileXferLauncher/HybridFileXferLauncher.csproj -c Release -warnaserror; & ./HybridFileXferLauncher/bin/Release/net8.0-windows10.0.19041.0/HybridFileXferLauncher.exe --verify-toast-xml; & ./HybridFileXferLauncher/bin/Release/net8.0-windows10.0.19041.0/HybridFileXferLauncher.exe --verify-job-object",
    "junit_assertion": "./gradlew :core:test :pc-engine:test :pc-shell:test --no-daemon --stacktrace",
    "toolchain_env": "java -version; ./gradlew --version; dotnet --info",
    "unknown": "python -m unittest discover -s .github/scripts -p 'test_*.py' -v; ./gradlew :core:test :pc-engine:test :pc-shell:test --no-daemon --stacktrace",
}


def redact(text: str) -> str:
    # Consume quoted credential values by scanning delimiter escapes. This handles
    # JSON strings escaped once or repeatedly without regex backtracking.
    matches = list(SECRET_KEY.finditer(text))
    for match in reversed(matches):
        start = match.end()
        if start >= len(text):
            continue
        quote_index = start
        while quote_index < len(text) and text[quote_index] == "\\":
            quote_index += 1
        if quote_index >= len(text) or text[quote_index] not in "\"'":
            continue
        quote = text[quote_index]
        opening_escapes = quote_index - start
        cursor = quote_index + 1
        while cursor < len(text) and text[cursor] not in "\r\n":
            if text[cursor] == quote:
                slash = cursor - 1
                while slash >= quote_index + 1 and text[slash] == "\\":
                    slash -= 1
                escape_count = cursor - slash - 1
                if escape_count == opening_escapes:
                    cursor += 1
                    break
            cursor += 1
        text = text[:start] + "[REDACTED]" + text[cursor:]
    for pattern in SECRETS:
        text = pattern.sub("[REDACTED]", text)
    return text


def clean(text: str) -> str:
    return redact(NOISE.sub("", ANSI.sub("", text)))


def collect_junit(dirs: list[Path]) -> list[str]:
    found: list[str] = []
    for directory in dirs:
        if not directory.is_dir():
            continue
        for path in sorted(directory.rglob("*.xml")):
            try:
                root = ET.parse(path).getroot()
            except (ET.ParseError, OSError):
                continue
            for node in root.iter():
                if node.tag.rsplit("}", 1)[-1] in ("failure", "error"):
                    body = " ".join(part for part in (node.get("message"), node.text) if part)
                    if body:
                        found.append(clean(body))
    return found


def collect_logs(directory: Path | None) -> list[str]:
    if directory is None or not directory.is_dir():
        return []
    lines: list[str] = []
    for path in sorted(p for p in directory.rglob("*") if p.is_file()):
        try:
            content = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        lines.extend(line for line in clean(content).splitlines() if line.strip())
    signals = [line for line in lines if ERROR_SIGNAL.search(line)]
    return signals if signals else lines[-8:]


def classify(text: str, status: str) -> tuple[str, str | None]:
    if status.lower() in ("success", "skipped"):
        return "none", None
    low = text.lower()
    rules = (
        ("life01_leak", ("life-01", "thread leak", "non-daemon thread", "orphan process")),
        ("format_governance", ("format", "governance", "trailing whitespace", "utf-8 bom", "zizmor", "actionlint", "yamllint")),
        ("launcher_verify", ("verify-toast", "verify-job-object", "launcher", "job object")),
        ("toolchain_env", ("sdk location", "could not resolve", "toolchain", "command not found", "rpc rejected", "wsaeacces")),
        ("junit_assertion", ("assertionerror", "assertion failed", "expected:", "junit")),
    )
    for category, needles in rules:
        if any(word in low for word in needles):
            return category, REPRODUCE[category]
    return "unknown", REPRODUCE["unknown"]


def encode_bounded(data: dict) -> bytes:
    def encode() -> bytes:
        return (json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")

    errors = data["first_errors"]
    if len(errors) > 8 or any(len(value) > 1500 for value in errors):
        data["truncated"] = True
    data["first_errors"] = [value[:1500] for value in errors[:8]]
    encoded = encode()
    while len(encoded) > MAX_BYTES:
        data["truncated"] = True
        errors = data["first_errors"]
        if errors:
            longest = max(range(len(errors)), key=lambda index: len(errors[index]))
            if len(errors[longest]) > 64:
                errors[longest] = errors[longest][:len(errors[longest]) // 2]
            else:
                errors.pop()
        else:
            # CLI metadata is untrusted and can exceed the cap on its own.
            key = max((key for key, value in data.items() if isinstance(value, str)),
                      key=lambda key: len(data[key]))
            data[key] = data[key][:len(data[key]) // 2]
        encoded = encode()
    return encoded


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--job", required=True)
    parser.add_argument("--status", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--commit-sha", default="")
    parser.add_argument("--run-id", default="")
    parser.add_argument("--step-outcome", action="append", default=[])
    parser.add_argument("--junit-dir", action="append", type=Path, default=[])
    parser.add_argument("--log-dir", type=Path)
    args = parser.parse_args(argv)
    steps: dict[str, str] = {}
    for item in args.step_outcome:
        name, sep, outcome = item.partition("=")
        if sep:
            steps[name] = outcome
    failed_step = next((name for name, value in steps.items() if value == "failure"), None)
    errors = []
    if args.status.lower() not in ("success", "skipped"):
        errors = collect_junit(args.junit_dir) or collect_logs(args.log_dir)
    failure_class, reproduce = classify(" ".join(errors), args.status)
    data = {
        "schema_version": 1, "job": redact(args.job), "run_id": redact(args.run_id),
        "commit_sha": redact(args.commit_sha), "status": redact(args.status),
        "failed_step": redact(failed_step) if failed_step else None,
        "failure_class": failure_class, "first_errors": errors,
        "reproduce_locally": reproduce, "truncated": False,
    }
    encoded = encode_bounded(data)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(encoded)
    return 0


if __name__ == "__main__":
    sys.exit(main())
