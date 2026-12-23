#!/usr/bin/env python3
"""
HFX-Revived Unified Format, Static Hygiene & Decoupling Governance Checker.

Zero third-party dependencies (Python 3 stdlib only) so local Windows/Linux
developers and GitHub Actions Runners execute the exact same verification suite.

Usage:
  python .github/scripts/check_format_and_governance.py
  python .github/scripts/check_format_and_governance.py --pr-base <base-sha>
  python .github/scripts/check_format_and_governance.py --working-tree
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Iterable

REPO_ROOT = Path(__file__).resolve().parents[2]

REQUIRED_RELEASE_TOKENS = {
    "{{VERSION_TAG}}",
    "{{RELEASE_CHANNEL}}",
    "{{SHORT_SHA}}",
    "{{COMMIT_URL}}",
    "{{PROTOCOL_VERSION}}",
    "{{ENGINE_VERSION}}",
    "{{APK_SIGNING_BADGE}}",
    "{{APK_SIGNING_NOTICE}}",
    "{{RELEASE_DATE_UTC}}",
    "{{WORKFLOW_RUN_URL}}",
    "{{RELEASE_HIGHLIGHTS}}",
    "{{APK_FILENAME}}",
    "{{APK_SIZE_HUMAN}}",
    "{{APK_SHA256}}",
    "{{PC_ZIP_FILENAME}}",
    "{{PC_ZIP_SIZE_HUMAN}}",
    "{{PC_ZIP_SHA256}}",
    "{{SHA256SUMS_CONTENT}}",
}

STRICT_JAVA_MODULES = ("core", "pc-engine", "pc-shell")
GOVERNANCE_MD_PATHS = (
    "AGENTS.md",
    "CONTRIBUTING.md",
    ".antigravity/rules.md",
    ".github/PULL_REQUEST_TEMPLATE.md",
    ".github/RELEASE_TEMPLATES/RELEASE_TEMPLATE.md",
    ".github/RELEASE_TEMPLATES/PRERELEASE_TEMPLATE.md",
    "docs/GITHUB_GOVERNANCE_SETUP.md",
    "docs/releases/README.md",
    "docs/releases/_TEMPLATE_HIGHLIGHTS.md",
)

errors: list[str] = []


def fail(msg: str) -> None:
    if "FIX:" not in msg:
        if any(token in msg for token in ("CRLF", "BOM", "EOF")):
            msg += "; FIX: run python -B v5_planning/scripts/hfx_preflight.py --fix-eol from workspace"
        elif "UTF-8" in msg:
            msg += "; FIX: save the file as valid UTF-8"
        elif "tab" in msg or "whitespace" in msg:
            msg += "; FIX: replace tabs with spaces and remove trailing whitespace"
        elif "import" in msg:
            msg += "; FIX: replace wildcard imports with explicit imports"
        else:
            msg += "; FIX: correct the reported governance violation and rerun this checker"
    errors.append(msg)
    print(f"[FAIL] {msg}")


def ok(msg: str) -> None:
    print(f"[PASS] {msg}")


def rel(path: Path) -> str:
    return path.relative_to(REPO_ROOT).as_posix()


def git_output(*args: str) -> list[str]:
    proc = subprocess.run(
        ["git", "-C", str(REPO_ROOT), *args],
        text=True,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        return []
    return [line for line in proc.stdout.splitlines() if line.strip()]


def check_yaml_and_workflows() -> None:
    yaml_files = sorted(
        list((REPO_ROOT / ".github").rglob("*.yml"))
        + list((REPO_ROOT / ".github").rglob("*.yaml"))
        + [p for p in (REPO_ROOT / ".yamllint.yml", REPO_ROOT / ".markdownlint-cli2.yaml") if p.is_file()]
    )
    if not yaml_files:
        fail("No YAML governance files found.")
        return

    for yf in yaml_files:
        raw = yf.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(f"{rel(yf)}: contains UTF-8 BOM")
        if raw and not raw.endswith(b"\n"):
            fail(f"{rel(yf)}: missing final newline at EOF")
        if b"\r\n" in raw:
            fail(f"{rel(yf)}: must use LF line endings, found CRLF")
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            fail(f"{rel(yf)}: invalid UTF-8 ({exc})")
            continue

        lines = text.splitlines()
        for idx, line in enumerate(lines, 1):
            if "\t" in line:
                fail(f"{rel(yf)}:{idx}: tab character is forbidden in YAML")
            if line.rstrip(" ") != line:
                fail(f"{rel(yf)}:{idx}: trailing whitespace in YAML")
            # Every ${{ expression must close on the same line
            pos = 0
            while True:
                o = line.find("${{", pos)
                if o == -1:
                    break
                c = line.find("}}", o + 3)
                if c == -1:
                    fail(f"{rel(yf)}:{idx}: unclosed GitHub Actions expression")
                    break
                pos = c + 2

        if yf.parent == REPO_ROOT / ".github" / "workflows":
            check_workflow_supply_chain_and_scripts(yf, lines)

    ok(f"YAML format, encoding (UTF-8 LF), and workflow static checks completed ({len(yaml_files)} files)")


def check_workflow_supply_chain_and_scripts(wf: Path, lines: list[str]) -> None:
    check_workflow_timeouts_credentials_and_sdk(wf, lines)
    if wf.name == "ci.yml":
        text = "\n".join(lines)
        if "emit_ci_diagnostics.py" not in text or "ci-diagnostics-" not in text:
            fail("ci.yml: diagnostic emitter and ci-diagnostics artifact uploads are required")
    # 1. Version pinning on all third-party actions
    for idx, line in enumerate(lines, 1):
        m = re.match(r"^\s*-?\s*uses:\s*([^\s#]+)", line)
        if not m:
            continue
        ref = m.group(1).strip("'\"")
        if ref.startswith("./"):
            continue
        if "@" not in ref:
            fail(f"{rel(wf)}:{idx}: action missing @version pin: {ref}")
            continue
        ver = ref.split("@", 1)[1]
        if ver in ("main", "master", "HEAD"):
            fail(f"{rel(wf)}:{idx}: forbidden unpinned ref @{ver} in {ref}")
        elif not (re.match(r"^v\d+(\.\d+)*$", ver) or re.match(r"^[0-9a-f]{40}$", ver)):
            fail(f"{rel(wf)}:{idx}: unexpected action pin format: {ref}")

    # 2. Extract and AST-compile any embedded python3 - <<'PY' ... PY blocks
    i = 0
    n = len(lines)
    while i < n:
        m_run = re.match(r"^(\s*)run:\s*\|[-+]?\s*$", lines[i])
        if not m_run:
            i += 1
            continue
        base_indent = len(m_run.group(1))
        start_line = i + 2
        i += 1
        block_indent = None
        block_lines: list[str] = []
        while i < n:
            cur = lines[i]
            if cur.strip() == "":
                block_lines.append("")
                i += 1
                continue
            cur_indent = len(cur) - len(cur.lstrip(" "))
            if cur_indent <= base_indent:
                break
            if block_indent is None:
                block_indent = cur_indent
            block_lines.append(cur[block_indent:])
            i += 1
        script = "\n".join(block_lines)
        for pm in re.finditer(r"python3\s+-\s+<<'PY'\n(.*?)\nPY(?:\n|$)", script, flags=re.S):
            try:
                compile(pm.group(1), f"{rel(wf)}:{start_line}:embedded_py", "exec")
            except SyntaxError as exc:
                fail(f"{rel(wf)}:{start_line}: embedded python3 SyntaxError: {exc}")

    # 3. Release workflow least-privilege & verify-gate lock
    if wf.name == "release.yml":
        text = "\n".join(lines)
        if not re.search(r"(?m)^  build-and-publish:\n(?:    .*\n)*?    needs: \[verify-gate, package\]", text):
            fail("release.yml: build-and-publish must depend on verify-gate and package")
        write_jobs = re.findall(r"(?m)^  ([a-zA-Z0-9_-]+):\n(?:    .*\n)*?      contents:\s*write\b", text)
        if write_jobs != ["build-and-publish"]:
            fail(f"release.yml: contents:write must be granted ONLY to build-and-publish (found: {write_jobs})")


def check_workflow_timeouts_credentials_and_sdk(wf: Path, lines: list[str]) -> None:
    """Check explicit job/step mappings without adding a YAML runtime dependency."""
    def blocks(pattern: str, source: list[str]) -> Iterable[tuple[str, list[str]]]:
        starts = [(i, m.group(1)) for i, line in enumerate(source)
                  if (m := re.match(pattern, line))]
        for n, (start, name) in enumerate(starts):
            end = starts[n + 1][0] if n + 1 < len(starts) else len(source)
            yield name, source[start:end]

    jobs_start = next((i for i, line in enumerate(lines) if line == "jobs:"), None)
    if jobs_start is None:
        fail(f"{rel(wf)}: missing jobs mapping")
        return
    jobs = lines[jobs_start + 1:]
    for job, body in blocks(r"^  ([\w-]+):\s*$", jobs):
        calls = [line.partition(":")[2].strip() for line in body if line.startswith("    uses:")]
        if calls:
            target = REPO_ROOT / calls[0].removeprefix("./")
            package_call = wf.name in ("release.yml", "attestation-only.yml", "nightly.yml") and job == "package"
            callee = "_reusable-package.yml" if package_call else "_reusable-verify.yml"
            if calls != [f"./.github/workflows/{callee}"] or not target.is_file():
                fail(f"{rel(wf)}: job {job} must resolve to the checked local workflow {callee}")
            elif "  workflow_call:" not in target.read_text(encoding="utf-8"):
                fail(f"{rel(wf)}: job {job} target must declare workflow_call")
            invalid_keys = ("    timeout-minutes:", "    runs-on:", "    steps:")
            if not (wf.name == "release.yml" and package_call):
                invalid_keys += ("    secrets:",)
            if any(line.startswith(invalid_keys) for line in body):
                fail(f"{rel(wf)}: job {job} local call contains invalid execution keys or secrets")
            continue
        timeouts = [line.partition(":")[2].split("#", 1)[0].strip()
                    for line in body if line.startswith("    timeout-minutes:")]
        # Only positive integer literals are statically proven; arbitrary input,
        # boolean and arithmetic expressions can resolve to zero or invalid values.
        if len(timeouts) != 1 or not re.fullmatch(r"[1-9]\d*|\$\{\{\s*[1-9]\d*\s*\}\}", timeouts[0]):
            fail(f"{rel(wf)}: job {job} must specify a proven positive timeout-minutes")

    catalog = (REPO_ROOT / "gradle/libs.versions.toml").read_text(encoding="utf-8")
    versions = {}
    for key in ("compileSdk", "ndk", "cmake"):
        match = re.search(rf'(?m)^{key}\s*=\s*"([^"\n]+)"\s*$', catalog)
        if not match:
            fail(f"gradle/libs.versions.toml: missing {key} version")
            return
        versions[key] = match.group(1)
    sdk = versions["compileSdk"]
    # API 37's base platform package is named android-37.0 by the SDK repository.
    platform = "37.0" if sdk == "37" else sdk
    expected = {"platform-tools", f"platforms;android-{platform}", f"build-tools;{sdk}.0.0",
                f"ndk;{versions['ndk']}", f"cmake;{versions['cmake']}"}
    android_steps = 0
    for _, step in blocks(r"^      - (.+)$", jobs):
        uses = next((m.group(1).strip("'\"") for line in step
                     if (m := re.match(r"^\s{6}(?:- |  )uses:\s*([^\s#]+)", line))), "")
        # Inputs belong to this step's with mapping, never to env or another step.
        with_start = next((i for i, line in enumerate(step) if line == "        with:"), None)
        inputs = {}
        if with_start is not None:
            for line in step[with_start + 1:]:
                if not line.strip() or line.lstrip().startswith("#"):
                    continue
                if not line.startswith("          "):
                    break
                match = re.match(r"^          ([\w-]+):\s*(.*?)\s*(?:#.*)?$", line)
                if match:
                    inputs[match.group(1)] = match.group(2).strip("'\"")
        if uses.startswith("actions/checkout@") and inputs.get("persist-credentials") != "false":
            fail(f"{rel(wf)}: every actions/checkout must specify persist-credentials: false")
        if uses.startswith("android-actions/setup-android@") :
            android_steps += 1
            actual = set(inputs.get("packages", "").split())
            if actual != expected:
                fail(f"{rel(wf)}: Android SDK packages must match catalog: {sorted(expected)}; got {sorted(actual)}")
    if wf.name in ("_reusable-verify.yml", "_reusable-package.yml") and not android_steps:
        fail(f"{rel(wf)}: missing explicit Android SDK setup packages")



def workflow_jobs(text: str) -> dict[str, str]:
    """Read our fixed two-space job schema without a YAML dependency."""
    body = text.partition("\njobs:\n")[2]
    matches = list(re.finditer(r"(?m)^  ([\w-]+):\s*$", body))
    return {m.group(1): body[m.end():matches[i + 1].start() if i + 1 < len(matches) else len(body)]
            for i, m in enumerate(matches)}


def workflow_steps(job: str) -> list[str]:
    return re.split(r"(?m)^      - ", job)[1:]


def workflow_contract_errors(workflows: dict[str, str], scorecard_policy: str) -> list[str]:
    """Validate execution-site and cross-file verification contracts offline."""
    issues: list[str] = []

    def need(condition: bool, message: str) -> None:
        if not condition:
            issues.append(message)

    ci = workflow_jobs(workflows.get("ci.yml", ""))
    release = workflow_jobs(workflows.get("release.yml", ""))
    shared = workflow_jobs(workflows.get("_reusable-verify.yml", ""))
    release_text = workflows.get("release.yml", "")
    release_push = release_text.partition("  push:\n")[2].partition("  workflow_dispatch:")[0]
    need(release_push.splitlines() == ["    tags:", "      - 'v[0-9]+.[0-9]+.[0-9]+'", "      - 'v[0-9]+.[0-9]+.[0-9]+-*'"],
         "release: tag-only push trigger must be preserved")
    need(not re.search(r"(?m)^  (workflow_call|pull_request|pull_request_target|workflow_run):", release_text),
         "release: publication workflow must only support tags and manual dispatch")
    legal_writes = {
        ("release.yml", "build-and-publish"): {"contents", "id-token", "attestations"},
        ("attestation-only.yml", "attest"): {"id-token", "attestations"},
        ("pr-governance.yml", "auto-label"): {"pull-requests"},
    }
    for filename, text in workflows.items():
        need(not re.search(r"(?m)^(?:  [\w-]+: write|permissions: write-all)\s*(?:#.*)?$", text),
             f"{filename}: global write grant forbidden")
        for job_id, body in workflow_jobs(text).items():
            grants = set(re.findall(r"(?m)^      ([\w-]+): write\s*(?:#.*)?$", body))
            need(not re.search(r"(?m)^    permissions: write-all\b", body)
                 and grants <= legal_writes.get((filename, job_id), set()),
                 f"{filename}/{job_id}: unsafe write grant")
    for name in ("module-build-test", "windows-verify"):
        need("uses: ./.github/workflows/_reusable-verify.yml" in ci.get(name, ""), f"CI {name}: missing local call")
    for name, target in (("verify-gate-linux", "linux"), ("verify-gate-windows", "windows")):
        body = release.get(name, "")
        need(all(t in body for t in ("uses: ./.github/workflows/_reusable-verify.yml", f"target: {target}",
                                    "mode: full", "needs: verify-metadata")), f"release {name}: full call missing")
        # Omission uses workflow_call's typed true default. Overrides must stay true.
        if target == "windows":
            overrides = re.findall(r"(?m)^      run-pc-tests:\s*([^\n]+)$", body)
            default_true = re.search(
                r"(?m)^      run-pc-tests:\n        type: boolean\n        default: true$",
                workflows.get("_reusable-verify.yml", ""))
            need(overrides == ["true"] or (not overrides and bool(default_true)),
                 "release: Windows full PC tests must be enabled")
    gate = release.get("verify-gate", "")
    need("needs: [verify-metadata, verify-gate-linux, verify-gate-windows]" in gate and "    if:" not in gate,
         "release: successful verification prerequisites required")
    for key in ("version_tag", "is_prerelease", "is_dry_run", "is_draft"):
        need(f"{key}: ${{{{ needs.verify-metadata.outputs.{key} }}}}" in gate, f"release: missing metadata {key}")
    need("needs: [changes, lint-and-audit, module-build-test, windows-verify]" in ci.get("ci-gate", "")
         and "if: always()" in ci.get("ci-gate", ""), "CI: fail-closed gate dependencies missing")
    gate_body = ci.get("ci-gate", "")
    # Keep the executable outcome checks fail-closed, including legitimate docs skips.
    required_checks = (
        'if [[ "${RES_CHANGES}" != "success" ]]; then',
        'if [[ "${RES_AUDIT}" != "success" ]]; then',
        'if [[ "${RES_MODULES}" != "success" ]]; then',
        'if [[ "${RES_WINDOWS}" != "success" ]]; then',
    )
    for check in required_checks:
        section = gate_body.partition(check)[2].partition('          fi')[0]
        need(bool(section) and 'failed=true' in section, "CI: gate failure propagation check missing")
    need(bool(re.search(r'if \[\[ "\$\{failed\}" == "true" \]\]; then\s+exit 1\s+fi', gate_body)),
         "CI: gate failure propagation exit missing")
    need("merge_group:" in workflows.get("ci.yml", ""), "CI: merge queue trigger missing")
    need("python3 -m unittest discover -s .github/scripts" in ci.get("lint-and-audit", ""), "CI: offline tests missing")
    need(set(shared) == {"linux", "windows"}, "shared: Linux and Windows executable jobs required")
    for name, body in shared.items():
        need("continue-on-error:" not in body, f"shared/{name}: failure propagation must not be ignored")
        need("runs-on: " + ("windows-latest" if name == "windows" else "ubuntu-latest") in body,
             f"shared/{name}: runner must be fixed")
        need("cache-disabled: ${{ inputs.mode == 'full' }}" in body, f"shared/{name}: release cache must be disabled")
        need("cache-read-only: ${{ inputs.mode == 'full' || (github.ref != 'refs/heads/main' && github.ref != 'refs/heads/ci-build') }}" in body,
             f"shared/{name}: cache trust boundary missing")
    for name, body in (("lint", ci.get("lint-and-audit", "")), *shared.items()):
        steps = workflow_steps(body)
        emit = [t for t in steps if t.startswith("name: Emit CI Diagnostics\n")]
        upload = [t for t in steps if t.startswith("name: Upload CI Diagnostics\n")]
        need(len(emit) == len(upload) == 1 and "if: always()" in emit[0] and "if: always()" in upload[0]
             and "emit_ci_diagnostics.py" in emit[0] and "ci-diagnostics-" in upload[0], f"{name}: diagnostics must run always")
        if emit:
            for step_id in re.findall(r"(?m)^        id: ([\w-]+)$", body):
                if step_id != "diagnostics":
                    need(f"steps.{step_id}.outcome" in emit[0], f"{name}: missing telemetry {step_id}")
    linux, windows = shared.get("linux", ""), shared.get("windows", "")
    need(all(t in linux for t in ("full)", "./gradlew clean :core:test", ":android:assembleDebug",
                                 "verify_m0a_licenses.py", "wrapper-validation@")), "Linux: full verification missing")
    for token in (".\\gradlew.bat clean", "dotnet clean", "verify_life01_windows.ps1", "ParseFile(",
                  "--verify-toast-xml", "--verify-job-object", "dotnet format style", "dotnet format analyzers"):
        need(token in windows, f"Windows: missing {token}")
    engine = next((t for t in workflow_steps(windows) if "id: engine_jar\n" in t), "")
    need(bool(engine) and "        if:" not in engine and ":pc-engine:shadowJar" in engine, "Windows: unconditional engine JAR required")
    pc = next((t for t in workflow_steps(windows) if "id: windows_tests\n" in t), "")
    need("if: ${{ inputs.run-pc-tests }}" in pc, "Windows: selective PC tests lost")
    package_call = release.get("package", "")
    publish = release.get("build-and-publish", "")
    need("    needs: verify-gate" in package_call.splitlines()
         and "    uses: ./.github/workflows/_reusable-package.yml" in package_call.splitlines(),
         "release: package must follow the full verification gate")
    need("    needs: [verify-gate, package]" in publish.splitlines() and not re.search(r"(?m)^    if:", publish),
         "release: publisher gate and package required")
    signing_inputs = ("ANDROID_KEYSTORE_BASE64", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
    for key in signing_inputs:
        need(f"      {key}: ${{{{ secrets.{key} }}}}" in package_call.splitlines(),
             f"release: signing input {key} must be preserved")
    for grant in ("contents", "id-token", "attestations"):
        need(f"      {grant}: write" in publish.splitlines(), f"release: missing {grant} permission")
    issues.extend(provenance_workflow_errors(publish, "release", "needs.verify-gate.outputs.version_tag"))
    steps = workflow_steps(publish)
    publication = [step for step in steps if "uses: softprops/action-gh-release@" in step]
    build_guard = "needs.verify-gate.outputs.is_dry_run == 'false'"
    publication_guard = build_guard + " && (github.ref == 'refs/heads/main' || startsWith(github.ref, 'refs/tags/'))"
    need(len(publication) == 1 and f"        if: ${{{{ {publication_guard} }}}}" in publication[0].splitlines(),
         "release: dry-run must skip publication and release refs must be enforced")
    if publication and "name: Attest Final Release Assets" in publish:
        need(publish.index("name: Attest Final Release Assets") < publish.index(publication[0]),
             "release: provenance must precede publication")

    package_text = workflows.get("_reusable-package.yml", "")
    package_jobs = workflow_jobs(package_text)
    package = package_jobs.get("package", "")
    need(set(package_jobs) == {"package"} and "\non:\n  workflow_call:\n" in package_text
         and "\npermissions:\n  contents: read\n" in package_text
         and "    permissions:" not in package and "continue-on-error:" not in package
         and "    if:" not in package and "action-gh-release" not in package,
         "shared packaging must only run as a read-only reusable workflow")
    need(not re.search(r"\bneeds\.", package), "shared packaging must use reusable workflow inputs without caller job references")
    for key in signing_inputs:
        need(f"      {key}:\n        required: false" in package_text
             and f"          {key}: ${{{{ secrets.{key} }}}}" in package.splitlines(),
             f"shared packaging must receive {key} as an optional caller secret")
    asset_upload = next((step for step in workflow_steps(package) if step.startswith("name: Upload Verified Assets\n")), "")
    need("verified-win11-launcher" in windows and "verified-win11-launcher" in package
         and "cache-disabled: true" in package and "name: verified-package" in asset_upload
         and "if-no-files-found: error" in asset_upload and "        if:" not in asset_upload
         and all(f"            {asset}" in asset_upload.splitlines() for asset in provenance_assets("inputs.version_tag")),
         "shared packaging must use verified Windows binaries and upload all three assets")
    issues.extend(branch_attestation_errors(workflows))
    if "nightly.yml" in workflows:
        issues.extend(nightly_workflow_errors(workflows["nightly.yml"]))
    issues.extend(scorecard_errors(workflows, scorecard_policy))
    return issues


def nightly_workflow_errors(workflow: str) -> list[str]:
    errors = []
    header, _, jobs_text = workflow.partition("\njobs:\n")
    events, _, permissions = header.partition("\npermissions:\n")
    if (events.partition("\non:\n")[2].strip("\n").splitlines()
            != ["  schedule:", "    - cron: '0 2 * * *'", "  workflow_dispatch:"]
            or permissions.strip("\n") != "  contents: read"
            or re.search(r"(?m)^ +(?:permissions|secrets|continue-on-error):", jobs_text)):
        errors.append("nightly: require scheduled/manual triggers and read-only jobs without secrets or ignored failures")
    jobs = workflow_jobs(workflow)
    metadata = jobs.get("metadata", "").splitlines()
    verify = jobs.get("verify", "").splitlines()
    package = jobs.get("package", "").splitlines()
    if (set(jobs) != {"metadata", "verify", "package"}
            or "    if: ${{ github.ref == 'refs/heads/ci-build' }}" not in metadata
            or any(line.startswith("    if:") for line in verify + package)
            or not all(line in verify for line in ("    needs: metadata",
                                                  "    uses: ./.github/workflows/_reusable-verify.yml",
                                                  "      target: windows", "      mode: full"))
            or not all(line in package for line in ("    needs: [metadata, verify]",
                                                   "    uses: ./.github/workflows/_reusable-package.yml",
                                                   "      version_tag: ${{ needs.metadata.outputs.version_tag }}",
                                                   "      is_prerelease: true", "      is_dry_run: true"))):
        errors.append("nightly: require ci-build metadata and successful Windows full verification before dry-run packaging")
    return errors


def provenance_assets(version_source: str) -> tuple[str, ...]:
    prefix = f"release-dist/HFX-Revived-${{{{ {version_source} }}}}"
    return (f"{prefix}-android.apk", f"{prefix}-pc-win-x64.zip", "release-dist/SHA256SUMS.txt")


def provenance_workflow_errors(job: str, label: str, version_source: str) -> list[str]:
    steps = workflow_steps(job)
    actions = {
        "download": [step for step in steps if "uses: actions/download-artifact@" in step
                     and "name: verified-package" in step and "path: release-dist" in step],
        "validation": [step for step in steps if step.startswith("name: Validate Final Provenance Subjects\n")],
        "attestation": [step for step in steps if
                        "uses: actions/attest-build-provenance@977bb373ede98d70efdf65b84cb5f73e068dcc2a" in step],
    }
    if any(len(matches) != 1 for matches in actions.values()):
        return [f"{label}: package download, subject validation and pinned attestation required"]
    download, validation, attestation = (matches[0] for matches in actions.values())
    errors = []
    if not steps.index(download) < steps.index(validation) < steps.index(attestation):
        errors.append(f"{label}: assets must be downloaded and validated before attestation")
    for subject in provenance_assets(version_source):
        if f"            {subject}" not in attestation.splitlines():
            errors.append(f"{label}: missing provenance subject {subject}")
    for command in ('test -s "${apk}"', 'test -s "${zip}"', 'test -s SHA256SUMS.txt',
                    'sha256sum --text "${apk}" "${zip}" | cmp - SHA256SUMS.txt'):
        if command not in validation:
            errors.append(f"{label}: checksum validation missing {command}")
    guard = "        if: ${{ needs.verify-gate.outputs.is_dry_run == 'false' }}"
    if label == "release":
        if any(guard not in step.splitlines() for step in (validation, attestation)):
            errors.append("release: dry-run must skip attestation and subject validation")
    elif any("        if:" in step for step in (download, validation, attestation)):
        errors.append(f"{label}: provenance steps must run unconditionally after prerequisites succeed")
    if "continue-on-error:" in job or "          set -euo pipefail" not in validation.splitlines():
        errors.append(f"{label}: provenance must fail closed")
    return errors


def branch_push_is_scoped(text: str, workflow: str) -> bool:
    events = text.partition("\non:\n")[2].partition("\npermissions:\n")[0]
    scope, _, paths = events.partition("    paths:\n")
    return (scope.splitlines() == ["  push:", "    branches:", "      - ci/v4.5-0-ci-v2-g08-g09"]
            and f"      - .github/workflows/{workflow}" in paths.splitlines()
            and all(path.startswith("      - .github/") for path in paths.splitlines() if path))


def branch_attestation_errors(workflows: dict[str, str]) -> list[str]:
    text = workflows.get("attestation-only.yml", "")
    jobs = workflow_jobs(text)
    required = {"metadata", "verify-gate-linux", "verify-gate-windows", "package", "attest"}
    errors = []
    if not branch_push_is_scoped(text, "attestation-only.yml"):
        errors.append("attestation-only workflow trigger must be scoped to the CI V2 branch and workflow path")
    if (set(jobs) != required or "\npermissions:\n  contents: read\n" not in text
            or re.search(r"(?m)^    (if|continue-on-error|secrets):", text)
            or any(token in text for token in ("secrets.", "action-gh-release", "gh release", "./.github/workflows/release.yml"))):
        errors.append("attestation-only workflow must have no signing secrets, publication, or skipped prerequisites")
    for target in ("linux", "windows"):
        body = jobs.get(f"verify-gate-{target}", "").splitlines()
        if not all(line in body for line in ("    uses: ./.github/workflows/_reusable-verify.yml",
                                            f"      target: {target}", "      mode: full")):
            errors.append(f"attestation-only: {target} full verification required")
        if target == "windows" and "      run-pc-tests: true" not in body:
            errors.append("attestation-only: Windows full PC tests must be enabled")
    package = jobs.get("package", "").splitlines()
    if not all(line in package for line in ("    needs: [metadata, verify-gate-linux, verify-gate-windows]",
                                           "    uses: ./.github/workflows/_reusable-package.yml",
                                           "      version_tag: ${{ needs.metadata.outputs.version_tag }}",
                                           "      is_prerelease: true", "      is_dry_run: false")):
        errors.append("attestation-only: package must follow both verification gates and use CI prerelease inputs")
    attest = jobs.get("attest", "")
    attest_permissions = attest.partition("    permissions:\n")[2].partition("    steps:\n")[0]
    if ("    needs: [metadata, package]" not in attest.splitlines()
            or attest_permissions.splitlines() != ["      contents: read", "      id-token: write", "      attestations: write"]
            or any(re.search(r"(?m)^    permissions:", jobs.get(job, "")) for job in required - {"attest"})):
        errors.append("attestation-only: restricted attest job must follow packaging")
    errors.extend(provenance_workflow_errors(attest, "attestation-only", "needs.metadata.outputs.version_tag"))
    verify = next((step for step in workflow_steps(attest) if step.startswith("name: Verify Final Asset Attestations\n")), "")
    if (not verify or "        if:" in verify or "subject-path:" not in attest
            or attest.index("subject-path:") > attest.index(verify) or not all(token in verify for token in (
                "set -euo pipefail",
                'gh attestation verify "release-dist/${asset}" --repo "${GITHUB_REPOSITORY}"',
                '--source-ref "${GITHUB_REF}" --source-digest "${GITHUB_SHA}"',
                '--signer-workflow "${GITHUB_REPOSITORY}/.github/workflows/attestation-only.yml"',
                'for asset in "HFX-Revived-${VERSION_TAG}-android.apk" "HFX-Revived-${VERSION_TAG}-pc-win-x64.zip" SHA256SUMS.txt; do'))):
        errors.append("attestation-only: verify all subjects with the source ref, SHA and signer workflow")
    return errors


def scorecard_errors(workflows: dict[str, str], policy: str) -> list[str]:
    score = workflows.get("scorecard.yml", "")
    ci = workflows.get("scorecard-ci.yml", "")
    errors = []
    events = score.partition("\non:\n")[2].partition("\npermissions:\n")[0]
    if events.splitlines() != ["  schedule:", "    - cron: '17 3 * * 1'", "  workflow_dispatch:"]:
        errors.append("Scorecard: weekly schedule and manual dispatch without PR or push required")
    if (not branch_push_is_scoped(ci, "scorecard-ci.yml")
            or "      - .github/scorecard-policy.yml" not in ci.splitlines()):
        errors.append("Scorecard CI: push must be scoped to the CI V2 branch and workflow path")
    if not all(token in score for token in (
            "ossf/scorecard-action@4eaacf0543bb3f2c246792bd56e8cdeffafb205a", "publish_results: false")):
        errors.append("Scorecard: pinned private report required")
    for text in (score, ci):
        if ("\npermissions:\n  contents: read\n" not in text
                or re.search(r"\bwrite\b|secrets\.|repo_token:|upload-sarif|continue-on-error:", text)):
            errors.append("Scorecard: read-only token without PAT or external publication required")
        jobs = workflow_jobs(text)
        job = jobs.get("scorecard", "")
        if set(jobs) != {"scorecard"} or re.search(r"(?m)^    permissions:", job):
            errors.append("Scorecard: a single read-only report job required")
        upload = [step for step in workflow_steps(job) if "uses: actions/upload-artifact@" in step]
        if len(upload) != 1 or not all(token in upload[0] for token in (
                "name: scorecard-report", "retention-days: 7", "path: scorecard-results.sarif", "if-no-files-found: error")):
            errors.append("Scorecard: bounded private SARIF artifact required")
    errors.extend(scorecard_ci_execution_errors(ci))
    # OpenSSF v5.7.0 internal/checkdef/definitions.go marks these checks CommitBased.
    checks = {"Binary-Artifacts", "CI-Tests", "Code-Review", "Dangerous-Workflow", "License",
              "Pinned-Dependencies", "Security-Policy", "Token-Permissions", "Vulnerabilities"}
    entries = [line for line in policy.splitlines() if line.strip() and not line.lstrip().startswith("#")]
    expected = {f"  {check}: {{mode: enforced, score: 10}}" for check in checks}
    if entries[:2] != ["version: 1", "policies:"] or len(entries[2:]) != len(expected) or set(entries[2:]) != expected:
        errors.append("Scorecard CI: version 1 policy must cover all nine v5.7.0 commit checks")
    return errors


def scorecard_ci_execution_errors(workflow: str) -> list[str]:
    """Lock the branch job's checkout, executed scripts, and report inputs."""
    header, _, rest = workflow.partition("\npermissions:\n")
    permissions, _, job = rest.partition("\njobs:\n")
    if (header.partition("\non:\n")[0] != "name: Scorecard CI\n"
            or permissions != "  contents: read\n"
            or job.partition("    steps:\n")[0].splitlines() != [
                "  scorecard:", "    name: Read-only CI Commit Report", "    runs-on: ubuntu-latest", "    timeout-minutes: 15"]):
        return ["Scorecard CI: read-only workflow and runner configuration required"]

    checkout = r'''name: Checkout Scorecard Policy
        uses: actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7
        with:
          persist-credentials: false'''
    install = r'''name: Install Verified Scorecard CLI
        shell: bash
        run: |
          set -euo pipefail
          work_dir="${RUNNER_TEMP}/scorecard-v5.7.0"
          mkdir -p "${work_dir}"
          cd "${work_dir}"
          archive=scorecard_5.7.0_linux_amd64.tar.gz
          curl --fail --silent --show-error --location --output "${archive}" \
            "https://github.com/ossf/scorecard/releases/download/v5.7.0/${archive}"
          printf '%s  %s\n' 3b08ec0a8681806c3e744ec9210742a502c7d66f06f25523b70f7128738235d3 "${archive}" | sha256sum --check --strict
          tar -xzf "${archive}" scorecard'''
    scan = r'''name: Analyze CI Commit
        shell: bash
        env:
          ENABLE_SARIF: 'true'
          GITHUB_AUTH_TOKEN: ${{ github.token }}
        run: |
          set -euo pipefail
          "${RUNNER_TEMP}/scorecard-v5.7.0/scorecard" --repo "https://github.com/${GITHUB_REPOSITORY}" \
            --commit "${GITHUB_SHA}" --policy .github/scorecard-policy.yml --format sarif > scorecard-results.sarif
          jq -e '.version == "2.1.0" and (.runs | length > 0)' scorecard-results.sarif > /dev/null'''
    upload = r'''name: Retain Scorecard Report
        uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7
        with:
          name: scorecard-report
          path: scorecard-results.sarif
          retention-days: 7
          if-no-files-found: error
          overwrite: true'''
    expected = (
        (checkout, "checkout must use the triggering revision without credentials or overrides"),
        (install, "pinned CLI archive must be checksum verified before extraction"),
        (scan, "scan must use the triggering commit and tracked policy without narrowing checks, and validate the SARIF"),
        (upload, "upload must retain only the bounded private SARIF artifact"),
    )
    steps = workflow_steps(job)
    if len(steps) != len(expected):
        return ["Scorecard CI: checkout, install, scan, and upload are required in that order"]
    return [f"Scorecard CI: {message}" for step, (required, message) in zip(steps, expected)
            if step.rstrip("\n") != required]


def check_workflow_contracts() -> None:
    workflows = {p.name: p.read_text(encoding="utf-8") for p in (REPO_ROOT / ".github/workflows").glob("*.yml")}
    policy_path = REPO_ROOT / ".github/scorecard-policy.yml"
    policy = policy_path.read_text(encoding="utf-8") if policy_path.is_file() else ""
    for issue in workflow_contract_errors(workflows, policy):
        fail(issue)


def check_repo_hygiene_and_decoupling() -> None:
    tracked = git_output("ls-files")
    for f in tracked:
        if re.search(r"\.(jks|keystore|p12|pfx|pem|key|apk|aab|exe|dll)$", f) or f == "local.properties":
            fail(f"Forbidden secret or binary artifact tracked in Git: {f}")
        if f.endswith(".jar") and f != "gradle/wrapper/gradle-wrapper.jar":
            fail(f"Unauthorized JAR tracked outside gradle-wrapper: {f}")

    # Gradle module dependency direction guard (supports Kotlin DSL .gradle.kts and legacy .gradle)
    def read_build_script(mod_dir: str) -> str:
        for name in ("build.gradle.kts", "build.gradle"):
            candidate = REPO_ROOT / mod_dir / name
            if candidate.is_file():
                return candidate.read_text(encoding="utf-8")
        fail(f"Missing Gradle build script under {mod_dir}/")
        return ""

    core_gradle = read_build_script("core")
    if re.search(r"project\(['\"]:(pc-engine|pc-shell|android)['\"]\)", core_gradle):
        fail("Decoupling violation: :core must not depend on :pc-engine, :pc-shell, or :android")

    pc_engine_gradle = read_build_script("pc-engine")
    if re.search(r"project\(['\"]:(pc-shell|android)['\"]\)", pc_engine_gradle):
        fail("Decoupling violation: :pc-engine must not depend on :pc-shell or :android")

    android_gradle = read_build_script("HybridFileXfer-Android/app")
    if re.search(r"project\(['\"]:(pc-engine|pc-shell)['\"]\)", android_gradle):
        fail("Decoupling violation: :android must not depend on :pc-engine or :pc-shell")

    # Architecture red-line static invariants
    for jf in (REPO_ROOT / "HybridFileXfer-Android/app/src/main").rglob("*.java"):
        if re.search(r"HFXServer\.instance\b", jf.read_text(encoding="utf-8", errors="ignore")):
            fail(f"Architecture red-line: forbidden HFXServer.instance in {rel(jf)}")

    for csf in (REPO_ROOT / "HybridFileXferLauncher").glob("*.cs"):
        if re.search(r'new\s+XAttribute\s*\(\s*"placement"\s*,\s*"hero"\s*\)', csf.read_text(encoding="utf-8", errors="ignore")):
            fail(f"Architecture red-line: forbidden Toast placement=\"hero\" emission in {rel(csf)}")

    toast_builder = REPO_ROOT / "HybridFileXferLauncher/ToastXmlBuilder.cs"
    if not toast_builder.is_file() or "AssertQrToastXmlInvariants" not in toast_builder.read_text(encoding="utf-8"):
        fail("Architecture red-line: ToastXmlBuilder.AssertQrToastXmlInvariants guard missing")

    ok("Repository hygiene, secret/binary guard, and module decoupling invariants verified")


def check_release_templates() -> None:
    for tpl_rel in (
        ".github/RELEASE_TEMPLATES/RELEASE_TEMPLATE.md",
        ".github/RELEASE_TEMPLATES/PRERELEASE_TEMPLATE.md",
    ):
        tpl = REPO_ROOT / tpl_rel
        if not tpl.is_file():
            fail(f"Missing required release template: {tpl_rel}")
            continue
        content = tpl.read_text(encoding="utf-8")
        found = set(re.findall(r"\{\{[A-Z0-9_]+\}\}", content))
        missing = sorted(REQUIRED_RELEASE_TOKENS - found)
        unknown = sorted(found - REQUIRED_RELEASE_TOKENS)
        if missing or unknown:
            fail(f"Release template token contract mismatch in {tpl_rel} (missing={missing}, unknown={unknown})")

    proto = REPO_ROOT / "core/src/main/java/top/weixiansen574/hybridfilexfer/core/protocol/ProtocolConstants.java"
    proto_txt = proto.read_text(encoding="utf-8")
    if not (re.search(r"VERSION_CODE\s*=\s*\d+\s*;", proto_txt) and re.search(r'ENGINE_VERSION\s*=\s*"[^"]+"\s*;', proto_txt)):
        fail("Unable to parse VERSION_CODE / ENGINE_VERSION from ProtocolConstants.java")

    ok("Release & Pre-release template token contracts (18/18) and ProtocolConstants parse verified")


def check_java_file_format(jf: Path, check_star_imports: bool) -> None:
    raw = jf.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        fail(f"{rel(jf)}: UTF-8 BOM is forbidden in Java source")
    if raw and not raw.endswith(b"\n"):
        fail(f"{rel(jf)}: missing final newline at EOF")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        fail(f"{rel(jf)}: invalid UTF-8 ({exc})")
        return

    for idx, line in enumerate(text.splitlines(), 1):
        if "\t" in line:
            fail(f"{rel(jf)}:{idx}: hard tab character is forbidden in Java source")
        if line.rstrip(" \t") != line:
            fail(f"{rel(jf)}:{idx}: trailing whitespace in Java source")
        if check_star_imports and re.match(r"^\s*import\s+(?:static\s+)?[A-Za-z0-9_.]+\.\*\s*;", line):
            fail(f"{rel(jf)}:{idx}: wildcard star import is disallowed by Checkstyle policy")


def check_strict_baseline_formatting() -> None:
    # 1. Core + PC Java modules (baseline is already 100% clean)
    java_count = 0
    for mod in STRICT_JAVA_MODULES:
        for jf in sorted((REPO_ROOT / mod).rglob("*.java")):
            java_count += 1
            check_java_file_format(jf, check_star_imports=False)

    # 2. Android Java: zero tabs & valid UTF-8 across entire module
    android_java_count = 0
    for jf in sorted((REPO_ROOT / "HybridFileXfer-Android/app/src").rglob("*.java")):
        android_java_count += 1
        raw = jf.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(f"{rel(jf)}: UTF-8 BOM is forbidden in Java source")
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            fail(f"{rel(jf)}: invalid UTF-8 ({exc})")
            continue
        for idx, line in enumerate(text.splitlines(), 1):
            if "\t" in line:
                fail(f"{rel(jf)}:{idx}: hard tab character is forbidden in Java source")

    # 3. Windows batch scripts: UTF-8 without BOM
    bat_files = sorted((REPO_ROOT / "scripts").glob("*.bat"))
    for bf in bat_files:
        raw = bf.read_bytes()
        if raw.startswith(b"\xef\xbb\xbf"):
            fail(f"{rel(bf)}: UTF-8 BOM breaks Windows cmd.exe execution")
        try:
            raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            fail(f"{rel(bf)}: invalid UTF-8 ({exc})")

    # 4. PowerShell scripts: valid UTF-8 (BOM expected for Windows PS 5.1 compatibility)
    ps1_files = sorted(
        list((REPO_ROOT / "scripts").glob("*.ps1"))
        + list((REPO_ROOT / ".github/scripts").glob("*.ps1"))
    )
    for pf in ps1_files:
        try:
            pf.read_bytes().decode("utf-8-sig")
        except UnicodeDecodeError as exc:
            fail(f"{rel(pf)}: invalid UTF-8 ({exc})")

    # 4b. Checkstyle XML config well-formedness & root EditorConfig presence
    checkstyle_xml = REPO_ROOT / "config/checkstyle/checkstyle.xml"
    if not checkstyle_xml.is_file():
        fail("Missing config/checkstyle/checkstyle.xml")
    else:
        try:
            ET.parse(checkstyle_xml)
        except ET.ParseError as exc:
            fail(f"config/checkstyle/checkstyle.xml: invalid XML ({exc})")

    for cfg in (".editorconfig", ".gitattributes", ".yamllint.yml", ".markdownlint-cli2.yaml"):
        if not (REPO_ROOT / cfg).is_file():
            fail(f"Missing root formatting config: {cfg}")

    # 5. Governance & Release Markdown files: UTF-8 no-BOM, no tabs, balanced fences, EOF newline
    for md_rel in GOVERNANCE_MD_PATHS:
        mp = REPO_ROOT / md_rel
        if not mp.is_file():
            fail(f"Missing governance Markdown document: {md_rel}")
            continue
        check_markdown_hygiene(mp)

    ok(
        f"Baseline formatting verified ({java_count} core/pc Java, {android_java_count} Android Java, "
        f"{len(bat_files)} bat, {len(ps1_files)} ps1, {len(GOVERNANCE_MD_PATHS)} governance docs)"
    )


def check_markdown_hygiene(mp: Path) -> None:
    raw = mp.read_bytes()
    if raw.startswith(b"\xef\xbb\xbf"):
        fail(f"{rel(mp)}: UTF-8 BOM is forbidden in Markdown")
    if raw and not raw.endswith(b"\n"):
        fail(f"{rel(mp)}: missing final newline at EOF")
    text = raw.decode("utf-8")
    fence_open = False
    for idx, line in enumerate(text.splitlines(), 1):
        if "\t" in line and not fence_open:
            fail(f"{rel(mp)}:{idx}: hard tab character in Markdown")
        if re.match(r"^\s*```", line):
            fence_open = not fence_open
    if fence_open:
        fail(f"{rel(mp)}: unclosed fenced code block (```)")


RATCHET_SUFFIXES = {
    ".java", ".kt", ".kts", ".gradle", ".xml", ".json", ".md", ".py",
    ".aidl", ".cpp", ".cc", ".c", ".h", ".hpp", ".sh", ".toml",
    ".properties", ".pro", ".yml", ".yaml",
}
RATCHET_NAMES = {".editorconfig", ".gitattributes", ".gitignore", "CMakeLists.txt", "gradlew"}


def git_records(*args: str) -> list[str]:
    proc = subprocess.run(
        ["git", "-C", str(REPO_ROOT), *args], capture_output=True, check=False,
    )
    if proc.returncode != 0:
        fail("Cannot collect Git ratchet paths; FIX: verify the Git repository and base ref")
        return []
    return proc.stdout.decode("utf-8", errors="surrogateescape").split("\0")[:-1]


def check_touched_file(rel_path: str, context: str) -> bool:
    if rel_path.startswith("third_party/"):
        return False
    p = REPO_ROOT / rel_path
    suffix = p.suffix.lower()
    if rel_path.startswith("HybridFileXferLauncher/") and (
        suffix in {".cs", ".csproj", ".sln", ".config"} or p.name == ".editorconfig"
    ):
        return False
    if not p.is_file() or (suffix not in RATCHET_SUFFIXES and p.name not in RATCHET_NAMES):
        return False
    raw = p.read_bytes()
    label = f"[{context}] {rel_path}"
    if raw.startswith(b"\xef\xbb\xbf"):
        fail(f"{label}: UTF-8 BOM forbidden")
    if b"\r\n" in raw:
        fail(f"{label}: CRLF forbidden; use LF line endings")
    elif b"\r" in raw:
        fail(f"{label}: CR line endings forbidden; FIX: save with LF line endings")
    if raw and not raw.endswith(b"\n"):
        fail(f"{label}: missing final newline at EOF")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        fail(f"{label}: invalid UTF-8 ({exc})")
        return True
    for idx, line in enumerate(text.splitlines(), 1):
        if "\t" in line:
            fail(f"{label}:{idx}: hard tab character forbidden")
        if line.rstrip(" \t") != line:
            fail(f"{label}:{idx}: trailing whitespace")
        if suffix == ".java" and re.match(
            r"^\s*import\s+(?:static\s+)?[A-Za-z0-9_.]+\.\*\s*;", line
        ):
            fail(f"{label}:{idx}: wildcard star import forbidden")
    if suffix == ".md":
        check_markdown_hygiene(p)
    return True


def check_working_tree_ratchet() -> None:
    before = len(errors)
    records = iter(git_records("status", "--porcelain=v1", "-uall", "-z"))
    if len(errors) != before:
        return
    changed = set()
    for record in records:
        status, rel_path = record[:2], record[3:]
        # With -z, renames/copies put the destination first, then the source.
        if "R" in status or "C" in status:
            next(records, None)
        changed.add(rel_path)
    checked = sum(check_touched_file(p, "Working-Tree") for p in sorted(changed))
    if len(errors) == before:
        ok(f"Working-tree strict format check passed ({checked} touched source/doc files)")


def check_pr_diff_ratchet(base_ref: str) -> None:
    before = len(errors)
    changed = git_records("diff", "--name-only", "--diff-filter=ACMR", "-z", f"{base_ref}...HEAD")
    if len(errors) != before:
        return
    if not changed:
        ok(f"Diff-ratchet format check: no modified files against {base_ref}")
        return

    checked = sum(check_touched_file(p, "PR-Diff") for p in changed)
    if len(errors) == before:
        ok(f"Diff-ratchet strict format check passed ({checked} touched source/doc files vs {base_ref})")


def check_github_python_scripts() -> None:
    scripts = REPO_ROOT / ".github" / "scripts"
    for path in sorted(scripts.glob("*.py")):
        try:
            raw = path.read_bytes()
            if raw.startswith(b"\xef\xbb\xbf"):
                fail(f"{rel(path)}: UTF-8 BOM is forbidden")
            text = raw.decode("utf-8")
            if b"\r" in raw:
                fail(f"{rel(path)}: CRLF line endings are forbidden")
            if raw and not raw.endswith(b"\n"):
                fail(f"{rel(path)}: missing final newline")
            compile(text, str(path), "exec")
        except (OSError, UnicodeDecodeError, SyntaxError) as exc:
            fail(f"{rel(path)}: Python source validation failed: {exc}")


def main(argv: Iterable[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="HFX-Revived Format & Governance Checker")
    parser.add_argument(
        "--pr-base",
        default="",
        help="Optional Git base commit/ref for strict diff-ratchet checks on PR-modified files.",
    )
    parser.add_argument(
        "--working-tree", action="store_true",
        help="Strictly check staged, unstaged and untracked source/doc files.",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    check_yaml_and_workflows()
    check_workflow_contracts()
    check_github_python_scripts()
    check_repo_hygiene_and_decoupling()
    check_release_templates()
    check_strict_baseline_formatting()
    if args.pr_base:
        check_pr_diff_ratchet(args.pr_base)
    if args.working_tree:
        check_working_tree_ratchet()

    print("\n=== Format & Governance Audit Summary ===")
    print(f"Total Errors: {len(errors)}")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
