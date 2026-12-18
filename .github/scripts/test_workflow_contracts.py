"""Stdlib offline contracts and negative workflow mutations for G08/G09."""
import contextlib
import io
import fnmatch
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

    def test_current_contracts(self):
        self.assertEqual([], governance.workflow_contract_errors(self.workflows))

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
        errors = governance.workflow_contract_errors(mutated)
        self.assertTrue(any(expected in error for error in errors), errors)

    def test_missing_ci_gate_dependency(self):
        self.reject("ci.yml", "needs: [changes, lint-and-audit, module-build-test, windows-verify]",
                    "needs: [changes, lint-and-audit]", "gate dependencies")

    def test_missing_release_gate(self):
        self.reject("release.yml", "needs: verify-gate\n", "needs: verify-metadata\n", "publisher gate")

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
        self.reject("release.yml", "name: Attest Final Release Assets\n        if: ${{ needs.verify-gate.outputs.is_dry_run != 'true' }}",
                    "name: Attest Final Release Assets\n        if: always()", "dry-run")

    def test_dry_run_publication(self):
        self.reject("release.yml", "name: Publish Controlled GitHub Release (Draft by Default)\n        if: ${{ needs.verify-gate.outputs.is_dry_run != 'true' }}",
                    "name: Publish Controlled GitHub Release (Draft by Default)\n        if: always()", "dry-run")

    def test_attestation_failure_not_ignored(self):
        self.reject("release.yml", "name: Attest Final Release Assets", "continue-on-error: true\n        name: Attest Final Release Assets", "fail closed")

    def test_scorecard_external_publication(self):
        self.reject("scorecard.yml", "publish_results: false", "publish_results: true", "private report")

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
        self.check_execution_guard("_reusable-verify.yml", "platforms;android-36", "platforms;android-35", "SDK packages")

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
