import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[2] / "v5_planning" / "scripts"
sys.path.insert(0, str(SCRIPTS))
import hfx_log_trim as trim
import hfx_verify as verify


class NativeVerifyTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name)
        self.acceptance = self.repo / "acceptance.json"

    def report(self, module, name, tests=1, skipped=0):
        folder = self.repo / trim.JUNIT_PATHS[module]
        folder.mkdir(parents=True, exist_ok=True)
        (folder / f"TEST-{name}.xml").write_text(
            f'<testsuite name="{name}" tests="{tests}" skipped="{skipped}" failures="0" errors="0"/>',
            encoding="utf-8",
        )

    def test_selected_reports_only(self):
        self.report("core", "org.FastTest")
        self.report("android", "org.OldTest")
        classes = set()
        result = trim.parse_junit(self.repo, ["core"], collect_classes=classes)
        self.assertTrue(result["ok"])
        self.assertEqual(classes, {"org.FastTest"})
        self.assertFalse(trim.parse_junit(self.repo, ["core", "pc-shell"])["ok"])
        self.assertFalse(trim.parse_junit(self.repo, ["core"], ["Test"])["ok"])
        self.assertTrue(trim.parse_junit(self.repo, ["core"], ["FastTest"])["ok"])

    def test_missing_skipped_invalid_and_ambiguous(self):
        self.assertFalse(trim.parse_junit(self.repo)["ok"])
        for count, skipped in [(0, 0), (1, 1), (1, 2), ("bad", 0)]:
            self.report("core", "org.Target", count, skipped)
            self.assertFalse(trim.parse_junit(self.repo, ["core"])["ok"])
        self.report("core", "org.Target")
        self.report("core", "other.Target")
        self.assertFalse(trim.parse_junit(self.repo, ["core"], ["Target"])["ok"])
        self.assertTrue(trim.parse_junit(self.repo, ["core"], ["org.Target"])["ok"])

    def test_acceptance_replaces_stale_results_without_touching_exclusions(self):
        excluded = {"scope": "out_of_scope", "passes": True}
        data = {"audit_passed": True, "criteria": [
            {"scope": "in_scope", "test_class": "Target", "passes": True},
            {"scope": "in_scope", "gate_id": "governance"}, excluded,
        ]}
        self.acceptance.write_text(json.dumps(data), encoding="utf-8")
        gates = {"gradle": {"ok": True}, "governance": {"ok": True}}
        for classes, success, expected in [({"pkg.OtherTarget"}, True, False),
                                           ({"pkg.Target"}, True, True), ({"pkg.Target"}, False, False)]:
            result = verify.update_acceptance_file(self.acceptance, success, gates, {}, self.repo / "log", classes)
            self.assertEqual(result["ok"], expected)
            saved = verify.read_acceptance(self.acceptance)
            self.assertFalse(saved["audit_passed"])
            self.assertEqual(saved["criteria"][0]["passes"], expected)
            self.assertEqual(saved["criteria"][2], excluded)

    def test_python_test_module_and_class_are_executed_and_backfilled(self):
        scripts = self.repo / ".github/scripts"
        scripts.mkdir(parents=True)
        (scripts / "test_contracts.py").write_text(
            "import unittest\nclass ContractTests(unittest.TestCase):\n    def test_contract(self):\n        self.assertTrue(True)\n",
            encoding="utf-8",
        )
        criteria = [
            {"scope": "in_scope", "test_class": "test_contracts"},
            {"scope": "in_scope", "test_class": "ContractTests"},
        ]
        results, details = verify.run_acceptance_python_tests(self.repo, criteria, set())
        self.assertEqual(results["test_contracts"]["ok"], True)
        self.assertEqual(results["ContractTests"]["ok"], True)
        self.assertEqual(len(details), 2)
        self.assertEqual(details[0]["exit"], 0)

        self.acceptance.write_text(json.dumps({"criteria": criteria}), encoding="utf-8")
        gates = {"python_tests": {"ok": True}}
        result = verify.update_acceptance_file(
            self.acceptance, True, gates, {}, self.repo / "log", set(), results
        )
        saved = verify.read_acceptance(self.acceptance)
        self.assertTrue(result["ok"])
        self.assertTrue(all(item["passes"] for item in saved["criteria"]))
        self.assertEqual(saved["criteria"][1]["evidence"]["test_runner"], "python-unittest")

    def test_python_test_failure_and_ambiguous_selector_fail_closed(self):
        scripts = self.repo / ".github/scripts"
        scripts.mkdir(parents=True)
        (scripts / "test_broken.py").write_text(
            "import unittest\nclass BrokenTests(unittest.TestCase):\n    def test_broken(self):\n        self.fail('expected')\n",
            encoding="utf-8",
        )
        (scripts / "test_other.py").write_text(
            "import unittest\nclass BrokenTests(unittest.TestCase):\n    def test_other(self):\n        self.assertTrue(True)\n",
            encoding="utf-8",
        )
        results, details = verify.run_acceptance_python_tests(
            self.repo, [{"scope": "in_scope", "test_class": "BrokenTests"}], set()
        )
        self.assertFalse(results["BrokenTests"]["ok"])
        self.assertTrue(any("ambiguous" in item.get("error", "") for item in details))

    def test_python_class_selector_runs_only_that_class_and_rejects_zero_tests(self):
        scripts = self.repo / ".github/scripts"
        scripts.mkdir(parents=True)
        (scripts / "test_selection.py").write_text(
            "import unittest\n"
            "class IntendedTests(unittest.TestCase):\n"
            "    def test_failure(self): self.fail('selected class must run')\n"
            "class PassingSiblingTests(unittest.TestCase):\n"
            "    def test_pass(self): self.assertTrue(True)\n"
            "class EmptyTests(unittest.TestCase):\n"
            "    pass\n",
            encoding="utf-8",
        )
        criteria = [
            {"scope": "in_scope", "test_class": "IntendedTests"},
            {"scope": "in_scope", "test_class": "PassingSiblingTests"},
            {"scope": "in_scope", "test_class": "EmptyTests"},
        ]
        results, details = verify.run_acceptance_python_tests(self.repo, criteria, set())
        self.assertFalse(results["IntendedTests"]["ok"])
        self.assertTrue(results["PassingSiblingTests"]["ok"])
        self.assertEqual(results["PassingSiblingTests"]["test_count"], 1)
        self.assertFalse(results["EmptyTests"]["ok"])
        self.assertEqual(results["EmptyTests"]["test_count"], 0)
        self.assertTrue(all(item["selector_kind"] == "class" for item in details))
        self.assertTrue(all(item["command"][4].endswith("Tests") for item in details))

    def test_custom_gate_ids_and_gate_check_aggregates(self):
        criteria = [
            {"scope": "in_scope", "gate_id": "workflow-lint"},
            {"scope": "in_scope", "gate_id": "full-verify"},
            {"scope": "in_scope", "gate_id": "custom-policy",
             "gate_checks": ["governance", "actionlint"]},
        ]
        self.acceptance.write_text(json.dumps({"criteria": criteria}), encoding="utf-8")
        gates = {
            "workflow-lint": {"ok": True},
            "full-verify": {"ok": True},
            "governance": {"ok": True},
            "actionlint": {"ok": True},
        }
        result = verify.update_acceptance_file(self.acceptance, True, gates, {}, self.repo / "log", set())
        self.assertTrue(result["ok"])
        self.assertTrue(all(item["passes"] for item in verify.read_acceptance(self.acceptance)["criteria"]))

        gates["actionlint"]["ok"] = False
        result = verify.update_acceptance_file(self.acceptance, True, gates, {}, self.repo / "log", set())
        self.assertFalse(result["ok"])
        self.assertFalse(verify.read_acceptance(self.acceptance)["criteria"][2]["passes"])

        malformed = [{"scope": "in_scope", "gate_checks": "governance"}]
        self.acceptance.write_text(json.dumps({"criteria": malformed}), encoding="utf-8")
        result = verify.update_acceptance_file(self.acceptance, True, gates, {}, self.repo / "log", set())
        self.assertFalse(result["ok"])

        for checks, available in [
            (["missing-gate"], gates),
            (["governance", "governance"], gates),
            (["governance"], {**gates, "governance": {"ok": 1}}),
        ]:
            self.acceptance.write_text(
                json.dumps({"criteria": [{"scope": "in_scope", "gate_checks": checks}]}),
                encoding="utf-8",
            )
            result = verify.update_acceptance_file(
                self.acceptance, True, available, {}, self.repo / "log", set()
            )
            self.assertFalse(result["ok"])
            saved = verify.read_acceptance(self.acceptance)
            self.assertIs(saved["criteria"][0]["passes"], False)

        self.acceptance.write_text(
            json.dumps({"criteria": [
                {"scope": "in_scope", "gate_id": "full-verify"},
                {"scope": "in_scope", "gate_id": "not-produced-by-main"},
            ]}),
            encoding="utf-8",
        )
        result = verify.update_acceptance_file(
            self.acceptance, True, {"full-verify": {"ok": True}}, {}, self.repo / "log", set()
        )
        saved = verify.read_acceptance(self.acceptance)
        self.assertFalse(result["ok"])
        self.assertIs(saved["criteria"][0]["passes"], False)
        self.assertFalse(saved["criteria"][0]["evidence"]["ok"])
        self.assertFalse(saved["criteria"][0]["evidence"]["full_verify_criteria_complete"])

    def test_workflow_lint_custom_gate_executes_all_five_checks(self):
        scripts = self.repo / ".github/scripts"
        workflows = self.repo / ".github/workflows"
        scripts.mkdir(parents=True)
        workflows.mkdir(parents=True)
        (scripts / "check_format_and_governance.py").write_text("# --working-tree\n", encoding="utf-8")
        (scripts / "test_fixture.py").write_text("", encoding="utf-8")
        (self.repo / ".yamllint.yml").write_text("extends: default\n", encoding="utf-8")
        tools = {
            "zizmor": "zizmor.exe",
            "actionlint": "actionlint.exe",
            "yamllint": ["python.exe", "-m", "yamllint"],
        }
        calls = []

        def fake_run(command, cwd, timeout=420, env=None):
            calls.append((command, cwd, timeout))
            return subprocess.CompletedProcess(command, 0, "ok", "")

        with (
            patch.object(verify, "find_zizmor", return_value=tools["zizmor"]),
            patch.object(verify, "find_actionlint", return_value=tools["actionlint"]),
            patch.object(verify, "find_yamllint", return_value=tools["yamllint"]),
            patch.object(verify, "run_cmd", side_effect=fake_run),
        ):
            result = verify.run_workflow_lint_gate(self.repo)
        self.assertTrue(result["ok"])
        self.assertEqual(set(result["checks"]), {"governance", "zizmor", "actionlint", "yamllint", "scripts_unittest"})
        self.assertEqual(len(calls), 5)
        self.assertTrue(all(call[2] <= 9.0 for call in calls))

        with (
            patch.object(verify, "find_zizmor", return_value=None),
            patch.object(verify, "find_actionlint", return_value=tools["actionlint"]),
            patch.object(verify, "find_yamllint", return_value=tools["yamllint"]),
            patch.object(verify, "run_cmd", side_effect=fake_run),
        ):
            result = verify.run_workflow_lint_gate(self.repo)
        self.assertFalse(result["ok"])
        self.assertFalse(result["checks"]["zizmor"]["ok"])

    def test_main_backfills_python_and_custom_gates_after_evaluation(self):
        scripts = self.repo / ".github/scripts"
        scripts.mkdir(parents=True)
        (scripts / "check_format_and_governance.py").write_text("# --working-tree\n", encoding="utf-8")
        (scripts / "test_contracts.py").write_text(
            "import unittest\nclass ContractTests(unittest.TestCase):\n    def test_contract(self):\n        self.assertTrue(True)\n",
            encoding="utf-8",
        )
        licenses = self.repo / "scripts/verify_m0a_licenses.py"
        licenses.parent.mkdir()
        licenses.write_text("# fixture\n", encoding="utf-8")
        workflow = self.repo / ".github/workflows/ci.yml"
        workflow.parent.mkdir()
        workflow.write_text("name: fixture\n", encoding="utf-8")
        (self.repo / ".yamllint.yml").write_text("extends: default\n", encoding="utf-8")
        criteria = [
            {"scope": "in_scope", "test_class": "ContractTests"},
            {"scope": "in_scope", "gate_id": "workflow-lint"},
            {"scope": "in_scope", "gate_id": "full-verify"},
            {"scope": "in_scope", "gate_id": "custom-policy",
             "gate_checks": ["governance", "workflow-lint"]},
        ]
        self.acceptance.write_text(json.dumps({"criteria": criteria}), encoding="utf-8")

        def fake_run(command, cwd, timeout=420, env=None):
            if str(command[0]) == sys.executable and str(command[2]).endswith("hfx_preflight.py"):
                return subprocess.CompletedProcess(command, 0, json.dumps({"ok": True}), "")
            if "unittest" in command:
                return subprocess.CompletedProcess(command, 0, "Ran 1 test in 0.001s\nOK", "")
            return subprocess.CompletedProcess(command, 0, "ok", "")

        output = io.StringIO()
        command = [
            "verify", "--repo", str(self.repo), "--mode", "static-only",
            "--acceptance", str(self.acceptance), "--json",
        ]
        tools = {"zizmor": "zizmor.exe", "actionlint": "actionlint.exe",
                 "yamllint": [sys.executable, "-m", "yamllint"]}
        with (
            patch.object(sys, "argv", command),
            redirect_stdout(output),
            patch.object(verify, "VERIFY_LOG_DIR", self.repo / "logs"),
            patch.object(verify, "run_cmd", side_effect=fake_run),
            patch.object(verify, "check_test_weakening", return_value=(True, {})),
            patch.object(verify, "diff_noise_stat", return_value={}),
            patch.object(verify, "find_zizmor", return_value=tools["zizmor"]),
            patch.object(verify, "find_actionlint", return_value=tools["actionlint"]),
            patch.object(verify, "find_yamllint", return_value=tools["yamllint"]),
        ):
            self.assertEqual(verify.main(), 0, output.getvalue())

        report = json.loads(output.getvalue())
        saved = verify.read_acceptance(self.acceptance)
        self.assertTrue(report["gates"]["workflow-lint"]["ok"])
        self.assertTrue(report["gates"]["python_tests"]["ok"])
        self.assertEqual(
            report["gates"]["full-verify"]["detail"]["completed_gates"],
            sorted(name for name, gate in report["gates"].items()
                   if name not in {"full-verify", "acceptance"} and gate["ok"] is True),
        )
        self.assertTrue(report["acceptance_update"]["ok"])
        self.assertTrue(all(item["passes"] for item in saved["criteria"]))
        self.assertEqual(saved["criteria"][0]["evidence"]["test_runner"], "python-unittest")
        self.assertEqual(saved["criteria"][3]["evidence"]["gate_checks"],
                         {"governance": True, "workflow-lint": True})
        self.assertFalse(saved["audit_passed"])

        # A failed workflow-lint check must keep every in-scope criterion failed.
        self.acceptance.write_text(json.dumps({"criteria": criteria}), encoding="utf-8")
        output = io.StringIO()
        with (
            patch.object(sys, "argv", command),
            redirect_stdout(output),
            patch.object(verify, "VERIFY_LOG_DIR", self.repo / "logs"),
            patch.object(verify, "run_cmd", side_effect=fake_run),
            patch.object(verify, "check_test_weakening", return_value=(True, {})),
            patch.object(verify, "diff_noise_stat", return_value={}),
            patch.object(verify, "find_zizmor", return_value=None),
            patch.object(verify, "find_actionlint", return_value=tools["actionlint"]),
            patch.object(verify, "find_yamllint", return_value=tools["yamllint"]),
        ):
            self.assertEqual(verify.main(), 1, output.getvalue())

        failed_report = json.loads(output.getvalue())
        failed_saved = verify.read_acceptance(self.acceptance)
        self.assertFalse(failed_report["ok"])
        self.assertFalse(failed_report["gates"]["workflow-lint"]["ok"])
        self.assertFalse(failed_report["gates"]["full-verify"]["ok"])
        self.assertFalse(failed_report["acceptance_update"]["ok"])
        self.assertTrue(all(item["passes"] is False for item in failed_saved["criteria"]))
        self.assertTrue(all(item["evidence"]["ok"] is False for item in failed_saved["criteria"]))
        self.assertFalse(failed_saved["audit_passed"])

    def test_invalid_requests_stop_before_build(self):
        frozen = json.dumps({"criteria": [], "circuit_breaker": {"reject_count": 2}})
        self.acceptance.write_text(frozen, encoding="utf-8")
        for flags, expected in [(["--modules", "unknown"], 2), (["--modules", ""], 2),
                                (["--acceptance", str(self.repo / "absent")], 2),
                                (["--acceptance", str(self.acceptance)], 7)]:
            with patch.object(sys, "argv", ["verify", *flags]), redirect_stderr(io.StringIO()), patch.object(verify, "run_cmd") as run:
                with self.assertRaises(SystemExit) as error:
                    verify.main()
                self.assertEqual(error.exception.code, expected)
                run.assert_not_called()
        self.assertEqual(self.acceptance.read_text(encoding="utf-8"), frozen)

    def test_git_diff_includes_index_and_fails_closed(self):
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 1, "", "bad ref")) as run:
            self.assertFalse(verify.check_test_weakening(self.repo, None)[0])
            self.assertIn("HEAD", run.call_args.args[0])

    def test_utf8_budget(self):
        self.assertEqual(trim._cap("正常"), "正常")
        self.assertLessEqual(len(trim._cap("测试🚀" * 2000).encode()), 3800)

    def test_preflight_failure_skips_build(self):
        command = ["verify", "--repo", str(self.repo), "--json"]
        output = io.StringIO()
        failed = subprocess.CompletedProcess([], 1, '{"ok":false}', "")
        with (
            patch.object(sys, "argv", command), redirect_stdout(output),
            patch.object(verify, "VERIFY_LOG_DIR", self.repo),
            patch.object(verify, "run_cmd", return_value=failed) as run,
            patch.object(verify, "check_test_weakening", return_value=(True, {})),
            patch.object(verify, "diff_noise_stat", return_value={}),
        ):
            self.assertEqual(verify.main(), 1)
        self.assertNotIn("gradle", json.loads(output.getvalue())["gates"])
        self.assertFalse(any("--no-daemon" in call.args[0] for call in run.call_args_list))
