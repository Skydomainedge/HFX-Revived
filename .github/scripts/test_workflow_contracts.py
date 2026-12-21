"""Stdlib offline contracts and negative workflow mutations for G08/G09."""
import contextlib
import io
import fnmatch
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from unittest.mock import patch

import check_format_and_governance as governance


class WorkflowContracts(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parents[2]
        self.workflows = {p.name: p.read_text(encoding="utf-8")
                          for p in (self.root / ".github/workflows").glob("*.yml")}

        self.scorecard_policy = (self.root / ".github/scorecard-policy.yml").read_text(encoding="utf-8")

    def test_current_contracts(self):
        self.assertEqual([], governance.workflow_contract_errors(self.workflows, self.scorecard_policy))

    def test_verifier_suite_is_discoverable(self):
        import test_hfx_verify

        suite = unittest.defaultTestLoader.loadTestsFromModule(test_hfx_verify)
        self.assertGreater(suite.countTestCases(), 0)
        for workflow in ('ci.yml', '_reusable-verify.yml'):
            self.assertIn("python3 -m unittest discover -s .github/scripts -p 'test_*.py' -v",
                          self.workflows[workflow])

    def reject(self, filename, old, new, expected):
        self.assertIn(old, self.workflows[filename])
        mutated = dict(self.workflows)
        mutated[filename] = mutated[filename].replace(old, new, 1)
        errors = governance.workflow_contract_errors(mutated, self.scorecard_policy)
        self.assertTrue(any(expected in error for error in errors), errors)

    def test_missing_ci_gate_dependency(self):
        self.reject("ci.yml", "needs: [changes, lint-and-audit, module-build-test, windows-verify]",
                    "needs: [changes, lint-and-audit]", "gate dependencies")

    def test_missing_release_gate(self):
        self.reject("release.yml", "needs: [verify-gate, package]", "needs: verify-gate", "publisher gate")

    def test_missing_windows_full_gate(self):
        self.reject("release.yml", "needs: [verify-metadata, verify-gate-linux, verify-gate-windows]",
                    "needs: [verify-metadata, verify-gate-linux]", "prerequisites")

    def test_broken_call(self):
        self.reject("ci.yml", "uses: ./.github/workflows/_reusable-verify.yml", "uses: ./.github/workflows/missing.yml", "missing local call")

    def test_unsafe_grant(self):
        self.reject("_reusable-verify.yml", "    steps:", "    permissions:\n      contents: write\n    steps:", "unsafe write grant")

    def test_global_write(self):
        self.reject("ci.yml", "  contents: read", "  contents: write", "global write")

    def test_dropped_diagnostics(self):
        self.reject("_reusable-verify.yml", "name: Upload CI Diagnostics", "name: Removed Diagnostics", "diagnostics")

    def test_conditional_diagnostics(self):
        self.reject("_reusable-verify.yml", "id: diagnostics\n        if: always()", "id: diagnostics\n        if: success()", "diagnostics")

    def test_missing_outcome(self):
        self.reject("_reusable-verify.yml", "steps.build_test.outcome", "steps.android.outcome", "telemetry build_test")

    def test_conditional_engine_jar(self):
        self.reject("_reusable-verify.yml", "name: Build LIFE-01 Engine JAR for every Windows run\n        id: engine_jar\n", "name: Build LIFE-01 Engine JAR for every Windows run\n        id: engine_jar\n        if: false\n", "unconditional engine JAR")

    def test_missing_life01(self):
        self.reject("_reusable-verify.yml", "verify_life01_windows.ps1", "removed.ps1", "Windows: missing")

    def test_release_cache_enabled(self):
        self.reject("_reusable-verify.yml", "cache-disabled: ${{ inputs.mode == 'full' }}", "cache-disabled: false", "cache must be disabled")

    def test_each_missing_subject(self):
        for suffix in ("-android.apk", "-pc-win-x64.zip", "SHA256SUMS.txt"):
            with self.subTest(subject=suffix):
                token = ("release-dist/SHA256SUMS.txt" if suffix == "SHA256SUMS.txt" else
                         "release-dist/HFX-Revived-${{ needs.verify-gate.outputs.version_tag }}" + suffix)
                self.reject("release.yml", "            " + token, "            removed", "missing provenance subject")

    def test_dry_run_attestation(self):
        self.reject("release.yml", "name: Attest Final Release Assets\n        if: ${{ needs.verify-gate.outputs.is_dry_run == 'false' }}",
                    "name: Attest Final Release Assets\n        if: always()", "dry-run must skip attestation")

    def test_dry_run_publication(self):
        self.reject("release.yml", "is_dry_run == 'false' && (github.ref", "(github.ref", "dry-run must skip publication")

    def test_publication_ref_guard(self):
        self.reject("release.yml", " && (github.ref == 'refs/heads/main' || startsWith(github.ref, 'refs/tags/'))",
                    "", "release refs must be enforced")

    def test_attestation_failure_not_ignored(self):
        self.reject("release.yml", "name: Attest Final Release Assets", "continue-on-error: true\n        name: Attest Final Release Assets", "fail closed")

    def test_attestation_only_branch_is_scoped_and_cannot_publish(self):
        release = self.workflows["release.yml"]
        push = release.partition("  push:\n")[2].partition("  workflow_dispatch:")[0]
        caller = self.workflows["attestation-only.yml"]
        caller_push = caller.partition("  push:\n")[2].partition("\njobs:")[0]
        self.assertIn("      - 'v[0-9]+.[0-9]+.[0-9]+'", push)
        self.assertIn("      - 'v[0-9]+.[0-9]+.[0-9]+-*'", push)
        self.assertNotIn("branches:", push)
        self.assertIn("      - ci/v4.5-0-ci-v2-g08-g09", caller_push)
        self.assertIn("uses: ./.github/workflows/_reusable-package.yml", caller)
        self.assertNotIn("uses: ./.github/workflows/release.yml", caller)
        self.assertNotIn("contents: write", caller)
        self.assertNotIn("action-gh-release", caller)
        self.assertNotIn("secrets:", caller)

    def test_release_tag_trigger_cannot_gain_branch_filters(self):
        self.reject("release.yml", "      - 'v[0-9]+.[0-9]+.[0-9]+-*'\n  workflow_dispatch:",
                    "      - 'v[0-9]+.[0-9]+.[0-9]+-*'\n    branches:\n      - ci/test\n  workflow_dispatch:",
                    "release: tag-only push trigger")

    def test_attestation_only_caller_branch_is_enforced(self):
        for branches in ("      - ci/other", "      - ci/v4.5-0-ci-v2-g08-g09\n      - ci/**"):
            with self.subTest(branches=branches):
                self.reject("attestation-only.yml", "      - ci/v4.5-0-ci-v2-g08-g09",
                            branches, "attestation-only workflow trigger")

    def test_attestation_only_caller_inputs_are_enforced(self):
        self.reject("attestation-only.yml", "      is_prerelease: true", "      is_prerelease: false",
                    "both verification gates and use CI prerelease inputs")
        self.reject("attestation-only.yml", "      run-pc-tests: true", "      run-pc-tests: false",
                    "Windows full PC tests must be enabled")
        self.reject("attestation-only.yml", "needs: [metadata, verify-gate-linux, verify-gate-windows]",
                    "needs: [metadata, verify-gate-linux]", "both verification gates")
        self.reject("attestation-only.yml", "      mode: full", "      mode: fast", "linux full verification required")
        self.reject("attestation-only.yml", "needs: [metadata, package]", "needs: metadata",
                    "restricted attest job must follow packaging")

    def test_attestation_only_cannot_gain_write_access_or_secrets(self):
        self.reject("attestation-only.yml", "      contents: read", "      contents: write", "unsafe write grant")
        self.reject("attestation-only.yml", "      id-token: write", "      id-token: write\n      packages: write", "unsafe write grant")
        self.reject("attestation-only.yml", "    uses: ./.github/workflows/_reusable-package.yml",
                    "    uses: ./.github/workflows/_reusable-package.yml\n    secrets: inherit", "no signing secrets")
        self.reject("_reusable-package.yml", "  contents: read", "  contents: write", "global write grant")
        self.reject("_reusable-package.yml", "name: Upload Verified Assets\n        uses: actions/upload-artifact",
                    "name: Upload Verified Assets\n        uses: softprops/action-gh-release", "read-only reusable workflow")

    def test_shared_package_signing_uses_only_optional_caller_secrets(self):
        self.reject("_reusable-package.yml", "${{ secrets.ANDROID_KEYSTORE_BASE64 }}",
                    "${{ needs.verify-gate.outputs.is_attestation_only == 'false' && secrets.ANDROID_KEYSTORE_BASE64 || '' }}",
                    "without caller job references")
        self.reject("_reusable-package.yml", "      ANDROID_KEYSTORE_BASE64:\n        required: false",
                    "      ANDROID_KEYSTORE_BASE64:\n        required: true", "as an optional caller secret")

    def test_attestation_only_verify_requires_bound_identity(self):
        for flag in ("--source-ref", "--source-digest", "--signer-workflow"):
            with self.subTest(flag=flag):
                self.reject("attestation-only.yml", flag, "--removed", "source ref, SHA and signer workflow")

    def test_release_metadata_routes_existing_release_events(self):
        job = governance.workflow_jobs(self.workflows["release.yml"])["verify-metadata"]
        script = self.step_script(job, "Resolve & Validate Release Metadata")
        branch = "ci/v4.5-0-ci-v2-g08-g09"
        push = dict(EVENT_NAME="push", REF_FULL=f"refs/heads/{branch}", REF_NAME=branch,
                    INPUT_DRY_RUN="false", INPUT_TAG="", INPUT_PUBLISH_MODE="")
        tag = dict(push, REF_FULL="refs/tags/v4.5.0", REF_NAME="v4.5.0")
        dispatch = dict(push, EVENT_NAME="workflow_dispatch", INPUT_TAG="v0.0.0-dryrun",
                        INPUT_DRY_RUN="true", INPUT_PUBLISH_MODE="draft")
        cases = ((tag, ("v4.5.0", "false", "true")),
                 (dispatch, ("v0.0.0-dryrun", "true", "true")),
                 (dict(dispatch, REF_FULL="refs/heads/main", INPUT_DRY_RUN="false", INPUT_PUBLISH_MODE="published"),
                  ("v0.0.0-dryrun", "false", "false")))
        for inputs, expected in cases:
            with self.subTest(inputs=inputs):
                result, output = self.run_bash(script, inputs)
                self.assertEqual(0, result.returncode, result.stderr)
                keys = ("version_tag", "is_dry_run", "is_draft")
                self.assertEqual(expected, tuple(output[key] for key in keys))
        for inputs in (push, dict(dispatch, INPUT_DRY_RUN="false"), dict(tag, REF_NAME="main")):
            with self.subTest(inputs=inputs):
                result, output = self.run_bash(script, inputs)
                self.assertNotEqual(0, result.returncode)
                self.assertEqual({}, output)

    def test_provenance_requires_both_assets_and_their_checksums(self):
        job = governance.workflow_jobs(self.workflows["attestation-only.yml"])["attest"]
        script = 'cd "$TEST_DIR"\n' + self.step_script(job, "Validate Final Provenance Subjects")
        with tempfile.TemporaryDirectory() as directory:
            bundle = Path(directory) / "release-dist"
            bundle.mkdir()
            apk = bundle / "HFX-Revived-v0.0.0-ci.17-android.apk"
            archive = bundle / "HFX-Revived-v0.0.0-ci.17-pc-win-x64.zip"
            checksums = bundle / "SHA256SUMS.txt"
            assets = {apk: b"apk fixture", archive: b"zip fixture"}
            manifest = "".join(f"{hashlib.sha256(data).hexdigest()}  {asset.name}\n" for asset, data in assets.items())
            fixtures = {**assets, checksums: manifest.encode("ascii")}
            context = dict(TEST_DIR=Path(directory).as_posix(), VERSION_TAG="v0.0.0-ci.17")
            for asset, data in fixtures.items():
                asset.write_bytes(data)
            result, _ = self.run_bash(script, context)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            for asset, data in fixtures.items():
                with self.subTest(missing=asset.name):
                    asset.unlink()
                    self.assertNotEqual(0, self.run_bash(script, context)[0].returncode)
                    asset.write_bytes(data)
            checksums.write_bytes(manifest.splitlines(keepends=True)[0].encode("ascii"))
            self.assertNotEqual(0, self.run_bash(script, context)[0].returncode)

    def test_attestation_only_verifies_each_subject_and_propagates_failure(self):
        job = governance.workflow_jobs(self.workflows["attestation-only.yml"])["attest"]
        script = self.step_script(job, "Verify Final Asset Attestations")
        mock_gh = '''gh() {
          [[ "$1 $2 $4 $5 $6 $7 $8 $9" == "attestation verify --repo $GITHUB_REPOSITORY --source-ref $GITHUB_REF --source-digest $GITHUB_SHA" ]] || return 99
          [[ "$3" != "$FAIL_ASSET" ]] || return 42
          printf '%s=verified\n' "$3" >> "$GITHUB_OUTPUT"
        }
        '''
        context = dict(VERSION_TAG="v0.0.0-ci.17", GITHUB_REPOSITORY="example/hfx",
                       GITHUB_REF="refs/heads/ci/v4.5-0-ci-v2-g08-g09", GITHUB_SHA="1" * 40, FAIL_ASSET="")
        assets = ["release-dist/HFX-Revived-v0.0.0-ci.17-android.apk",
                  "release-dist/HFX-Revived-v0.0.0-ci.17-pc-win-x64.zip", "release-dist/SHA256SUMS.txt"]
        result, output = self.run_bash(mock_gh + script, context)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(assets, list(output))
        for index, asset in enumerate(assets):
            with self.subTest(asset=asset):
                result, output = self.run_bash(mock_gh + script, dict(context, FAIL_ASSET=asset))
                self.assertEqual(42, result.returncode, result.stderr)
                self.assertEqual(assets[:index], list(output))

    def test_scorecard_external_publication(self):
        self.reject("scorecard.yml", "publish_results: false", "publish_results: true", "private report")

    def test_scorecard_push_is_branch_and_path_scoped(self):
        scorecard = self.workflows["scorecard-ci.yml"]
        self.assertTrue(governance.branch_push_is_scoped(scorecard, "scorecard-ci.yml"))
        self.assertNotIn("  push:", self.workflows["scorecard.yml"])
        self.reject("scorecard-ci.yml", "      - ci/v4.5-0-ci-v2-g08-g09", "      - ci/**", "push must be scoped")

    def test_scorecard_ci_pins_archive_and_source_commit(self):
        self.reject("scorecard-ci.yml", "sha256sum --check --strict", "cat", "checksum verified before extraction")
        self.reject("scorecard-ci.yml", '--commit "${GITHUB_SHA}"', '--commit HEAD', "triggering commit")
        self.reject("scorecard-ci.yml", "uses: actions/upload-artifact@", "uses: github/codeql-action/upload-sarif@",
                    "without PAT or external publication")
        self.reject("scorecard-ci.yml", "contents: read", "contents: write", "read-only token")

    def test_scorecard_ci_requires_policy_and_preserves_check_scope(self):
        self.reject("scorecard-ci.yml", "--policy .github/scorecard-policy.yml", "", "triggering commit and tracked policy")
        self.reject("scorecard-ci.yml", "--policy .github/scorecard-policy.yml",
                    "--policy .github/scorecard-policy.yml --checks Binary-Artifacts", "without narrowing checks")
        self.reject("scorecard-ci.yml", "      - .github/scorecard-policy.yml\n", "", "push must be scoped")
        line = "  Binary-Artifacts: {mode: enforced, score: 10}\n"
        for policy in ("", self.scorecard_policy.replace(line, ""),
                       self.scorecard_policy.replace(line, line.replace("enforced", "disabled"))):
            with self.subTest(policy=policy):
                self.assertIn("Scorecard CI: version 1 policy must cover all nine v5.7.0 commit checks",
                              governance.workflow_contract_errors(self.workflows, policy))

    def test_scorecard_ci_rejects_checkout_overrides(self):
        checkout = "          persist-credentials: false"
        for option in ("ref: main", "repository: other/repo", "path: alternate", "persist-credentials: true",
                       "token: ${{ github.token }}"):
            with self.subTest(option=option):
                self.reject("scorecard-ci.yml", checkout, f"{checkout}\n          {option}", "checkout must use the triggering revision")
        self.reject("scorecard-ci.yml", checkout, f"          # {checkout.strip()}", "checkout must use the triggering revision")
        self.reject("scorecard-ci.yml", "    timeout-minutes: 15", "    timeout-minutes: 15\n    defaults:\n      run:\n        working-directory: alternate",
                    "runner configuration required")

    def test_scorecard_ci_rejects_duplicate_args_and_comment_spoofs(self):
        policy = "--policy .github/scorecard-policy.yml"
        for override in (f"{policy}.missing", f"{policy} --policy alternate.yml", f"{policy} --commit HEAD",
                         f"{policy} --repo https://github.com/other/repo"):
            with self.subTest(override=override):
                self.reject("scorecard-ci.yml", policy, override, "triggering commit and tracked policy")
        self.reject("scorecard-ci.yml", f"{policy} --format sarif", f"--format sarif # {policy}",
                    "triggering commit and tracked policy")
        self.reject("scorecard-ci.yml", "          ENABLE_SARIF: 'true'", "          # ENABLE_SARIF: 'true'",
                    "triggering commit and tracked policy")
        self.reject("scorecard-ci.yml", "          retention-days: 7", "          retention-days: 70",
                    "bounded private SARIF artifact")

    def test_scorecard_ci_stops_before_extracting_unverified_archive(self):
        job = governance.workflow_jobs(self.workflows["scorecard-ci.yml"])["scorecard"]
        install = self.step_script(job, "Install Verified Scorecard CLI")
        mocks = r'''curl() { return 0; }
        sha256sum() {
          read -r digest asset
          [[ "$digest" == '3b08ec0a8681806c3e744ec9210742a502c7d66f06f25523b70f7128738235d3' ]] || return 97
          [[ "$asset" == 'scorecard_5.7.0_linux_amd64.tar.gz' ]] || return 98
          return "$CHECKSUM_EXIT"
        }
        tar() { printf 'extracted=true\n' >> "$GITHUB_OUTPUT"; }
        '''
        with tempfile.TemporaryDirectory() as directory:
            for checksum_exit in (0, 42):
                with self.subTest(checksum_exit=checksum_exit):
                    values = dict(RUNNER_TEMP=Path(directory).as_posix(), CHECKSUM_EXIT=str(checksum_exit))
                    result, output = self.run_bash(mocks + install, values)
                    self.assertEqual(checksum_exit, result.returncode, result.stderr)
                    self.assertEqual({} if checksum_exit else {"extracted": "true"}, output)

    def test_scorecard_pr_trigger(self):
        self.reject("scorecard.yml", "  workflow_dispatch:", "  pull_request:", "without PR")

    def test_scorecard_pat(self):
        self.reject("scorecard.yml", "publish_results: false", "publish_results: false\n          repo_token: ${{ secrets.PAT }}", "without PAT")

    def check_execution_guard(self, filename, old, new, expected):
        original = self.workflows[filename]
        self.assertIn(old, original)
        governance.errors.clear()
        with contextlib.redirect_stdout(io.StringIO()):
            governance.check_workflow_timeouts_credentials_and_sdk(
                self.root / ".github/workflows" / filename, original.replace(old, new, 1).splitlines())
        self.assertTrue(any(expected in error for error in governance.errors), governance.errors)
        governance.errors.clear()

    def test_missing_executable_timeout(self):
        self.check_execution_guard("_reusable-verify.yml", "    timeout-minutes: 35\n", "", "positive timeout")

    def test_call_timeout_forbidden(self):
        self.check_execution_guard("ci.yml", "    uses: ./.github/workflows/_reusable-verify.yml",
                                   "    timeout-minutes: 5\n    uses: ./.github/workflows/_reusable-verify.yml", "invalid execution keys")

    def test_target_requires_workflow_call(self):
        text = self.workflows["ci.yml"]
        governance.errors.clear()
        with patch.object(Path, "read_text", return_value="name: ordinary workflow"), contextlib.redirect_stdout(io.StringIO()):
            governance.check_workflow_timeouts_credentials_and_sdk(self.root / ".github/workflows/ci.yml", text.splitlines())
        self.assertTrue(any("workflow_call" in error for error in governance.errors))
        governance.errors.clear()

    def test_checkout_credentials(self):
        self.check_execution_guard("_reusable-verify.yml", "persist-credentials: false", "persist-credentials: true", "persist-credentials")

    def test_sdk_at_execution_site(self):
        for invalid in ("platforms;android-36", "platforms;android-37"):
            with self.subTest(package=invalid):
                self.check_execution_guard("_reusable-verify.yml", "platforms;android-37.0", invalid, "SDK packages")

    def test_current_sdk_packages_at_execution_sites(self):
        for filename in ("_reusable-verify.yml", "_reusable-package.yml"):
            with self.subTest(workflow=filename), contextlib.redirect_stdout(io.StringIO()):
                governance.errors.clear()
                governance.check_workflow_timeouts_credentials_and_sdk(
                    self.root / ".github/workflows" / filename, self.workflows[filename].splitlines())
                self.assertEqual(governance.errors, [])

    def run_bash(self, script, values):
        bash = shutil.which("bash")
        if os.name == "nt":
            bash = str(Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "Git/bin/bash.exe")
        self.assertTrue(bash and Path(bash).is_file(), "Bash required for workflow behavior tests")
        with tempfile.TemporaryDirectory() as tmp:
            output = Path(tmp) / "output"
            summary = Path(tmp) / "summary"
            result = subprocess.run(
                [bash, "--noprofile", "--norc", "-c", script],
                env={**os.environ, **values, "GITHUB_OUTPUT": output.as_posix(),
                     "GITHUB_STEP_SUMMARY": summary.as_posix()},
                capture_output=True, text=True, timeout=15, check=False)
            data = dict(line.split("=", 1) for line in output.read_text().splitlines()) if output.exists() else {}
        return result, data

    def step_script(self, job, name):
        step = next(s for s in governance.workflow_steps(job) if s.startswith("name: " + name + "\n"))
        return textwrap.dedent(step.partition("        run: |\n")[2])

    def test_r2_b1_shared_only_routes_both_platforms(self):
        jobs = governance.workflow_jobs(self.workflows["ci.yml"])
        filters = jobs["changes"].partition("          filters: |\n")[2].partition("      - name:")[0]
        patterns = re.findall(r"(?m)^              - '([^']+)'$", filters.partition("            workflows:\n")[2])
        script = self.step_script(jobs["changes"], "Compute Transitive Module Impact Matrix")
        for changed, full in ((".github/workflows/_reusable-verify.yml", True), ("docs/readme.md", False)):
            with self.subTest(changed=changed):
                values = {key: "false" for key in re.findall(r"\$\{(CHG_\w+)\}", script)}
                values.update(EVENT_NAME="pull_request", CHG_WORKFLOWS=str(any(fnmatch.fnmatchcase(changed, p) for p in patterns)).lower())
                result, outputs = self.run_bash(script, values)
                self.assertEqual(0, result.returncode, result.stderr)
                for key in ("is_full", "has_gradle_modules", "run_windows", "run_core", "run_pc_engine", "run_pc_shell", "run_android"):
                    self.assertEqual(str(full).lower(), outputs[key], (changed, key))
                self.assertIn("outputs.has_gradle_modules == 'true'", jobs["module-build-test"])
                self.assertIn("outputs.run_windows == 'true'", jobs["windows-verify"])

    def test_r2_b2_shared_linux_cannot_ignore_failure(self):
        for old, new in (("    runs-on: ubuntu-latest", "    continue-on-error: true\n    runs-on: ubuntu-latest"),
                         ("        id: build_test", "        continue-on-error: true\n        id: build_test")):
            with self.subTest(old=old):
                self.reject("_reusable-verify.yml", old, new, "failure propagation")

    def test_r2_b2_ci_gate_exit_required(self):
        self.reject("ci.yml", "            exit 1\n", "            :\n", "failure propagation")

    def test_r2_b2_release_windows_full_pc_tests(self):
        self.reject("release.yml", "      target: windows\n      mode: full",
                    "      target: windows\n      mode: full\n      run-pc-tests: false", "full PC tests")

    def test_r2_b2_gate_runtime_failure_propagation(self):
        gate = governance.workflow_jobs(self.workflows["ci.yml"])["ci-gate"]
        script = self.step_script(gate, "Evaluate All Required CI Outcomes")
        good = dict(RES_CHANGES="success", RES_AUDIT="success", RES_MODULES="success", RES_WINDOWS="success", HAS_GRADLE="true", RUN_WINDOWS="true")
        self.assertEqual(0, self.run_bash(script, good)[0].returncode)
        docs = {**good, "RES_MODULES": "skipped", "RES_WINDOWS": "skipped", "HAS_GRADLE": "false", "RUN_WINDOWS": "false"}
        self.assertEqual(0, self.run_bash(script, docs)[0].returncode)
        for key in ("RES_CHANGES", "RES_AUDIT", "RES_MODULES", "RES_WINDOWS"):
            for outcome in ("failure", "cancelled", "skipped", ""):
                with self.subTest(key=key, outcome=outcome):
                    self.assertNotEqual(0, self.run_bash(script, {**good, key: outcome})[0].returncode)

    def test_r2_b3_unproven_timeouts_rejected(self):
        for value in ("0", "-1", "${{ 0 }}", "${{ -1 }}", "${{ inputs.timeout }}",
                      "${{ github.event.inputs.timeout }}", "${{ 0 || 0 }}", "${{ true }}"):
            with self.subTest(value=value):
                self.check_execution_guard("_reusable-verify.yml", "    timeout-minutes: 35",
                                           "    timeout-minutes: " + value, "positive timeout")

    def test_r2_b3_proven_positive_timeouts(self):
        for value in ("1", "35", "${{ 5 }}"):
            with self.subTest(value=value), contextlib.redirect_stdout(io.StringIO()):
                governance.errors.clear()
                try:
                    governance.check_workflow_timeouts_credentials_and_sdk(
                        self.root / ".github/workflows/_reusable-verify.yml",
                        self.workflows["_reusable-verify.yml"].replace("timeout-minutes: 35", "timeout-minutes: " + value).splitlines())
                    self.assertEqual([], governance.errors)
                finally:
                    governance.errors.clear()


if __name__ == "__main__":
    unittest.main()
