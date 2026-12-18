"""Tests for CI diagnostic extraction and privacy bounds."""
import json
import tempfile
import unittest
from pathlib import Path

import emit_ci_diagnostics as diag


class DiagnosticsTests(unittest.TestCase):
    def invoke(self, root: Path, *extra: str) -> dict:
        output = root / "out.json"
        self.assertEqual(diag.main(["--job", "unit", "--status", "failure", "--output", str(output), *extra]), 0)
        return json.loads(output.read_text(encoding="utf-8"))

    def test_success(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "passing.log").write_text("Tests passed; ERROR from expected negative test", encoding="utf-8")
            for status in ("success", "skipped", "SUCCESS"):
                result = self.invoke(root, "--status", status, "--log-dir", str(logs))
                self.assertEqual(result["failure_class"], "none")
                self.assertEqual(result["first_errors"], [])
                self.assertIsNone(result["reproduce_locally"])

    def test_junit_failure_precedes_logs(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            junit = root / "junit"
            junit.mkdir()
            (junit / "result.xml").write_text('<testsuite><testcase><failure message="assertion failed">expected: 1</failure></testcase></testsuite>', encoding="utf-8")
            logs = root / "logs"
            logs.mkdir()
            (logs / "step.log").write_text("format failure", encoding="utf-8")
            result = self.invoke(root, "--junit-dir", str(junit), "--log-dir", str(logs))
            self.assertEqual(result["failure_class"], "junit_assertion")
            self.assertIn("assertion failed", result["first_errors"][0])

    def test_noise_stripping_and_classification(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "step.log").write_text("\x1b[31mPost Checkout cleanup noise\x1b[0m\nOrphan process killed\nLIFE-01 thread leak detected", encoding="utf-8")
            result = self.invoke(root, "--log-dir", str(logs))
            self.assertEqual(result["failure_class"], "life01_leak")
            self.assertNotIn("Post Checkout", " ".join(result["first_errors"]))
            (logs / "step.log").write_text("governance format check failed", encoding="utf-8")
            result = self.invoke(root, "--log-dir", str(logs))
            self.assertEqual(result["failure_class"], "format_governance")

    def test_secret_redaction(self):
        sample = ("github_pat_abcdef ghp_" + "a" * 25 + " AIza" + "b" * 25
                  + " Bearer abcdefg password=hunter2 Basic dXNlcjpwYXNz keystore_password=changeit"
                  + ' {"password":"AUDIT_DUMMY","token":"TOK_DUMMY","secret":"SEC_DUMMY","keystore_password":"KS_DUMMY"}'
                  + " 'secret': 'SINGLE QUOTED SECRET' and \"password\" : \"SPACED JSON SECRET\""
                  + ' secret="AUDIT DUMMY SECRET" password="a \"b\" secret"'
                  + r' {\"token\":\"ESC_DUMMY_TOK\"}'
                  + "\n-----BEGIN PRIVATE KEY-----\nprivate-key-body\n-----END PRIVATE KEY-----")
        cleaned = diag.redact(sample)
        for secret in ("github_pat_", "ghp_", "AIza", "abcdefg", "hunter2",
                       "dXNlcjpwYXNz", "changeit", "private-key-body", "PRIVATE KEY",
                       "AUDIT_DUMMY", "TOK_DUMMY", "SEC_DUMMY", "KS_DUMMY",
                       "SINGLE QUOTED SECRET", "SPACED JSON SECRET", "AUDIT DUMMY SECRET",
                       "a \"b\" secret", "ESC_DUMMY_TOK"):
            self.assertNotIn(secret, cleaned)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "step.log").write_text(sample, encoding="utf-8")
            result = self.invoke(root, "--log-dir", str(logs), "--run-id",
                                 '{"token":"RUN_ID_DUMMY"}', "--job",
                                 '{"secret":"JOB_DUMMY"}')
            self.assertNotIn("private-key-body", json.dumps(result))
            self.assertNotIn("changeit", json.dumps(result))
            self.assertNotIn("dXNlcjpwYXNz", json.dumps(result))
            raw = (root / "out.json").read_bytes()
            self.assertNotIn(b"RUN_ID_DUMMY", raw)
            self.assertNotIn(b"JOB_DUMMY", raw)

    def test_escaped_json_secret_redaction_in_logs_junit_and_metadata(self):
        markers = ("FIRST_AUDIT_MARKER", "MIDDLE_AUDIT_MARKER", "LAST_AUDIT_MARKER")
        value = markers[0] + ' "quoted" ' + markers[1] + r" C:\\private\\value " + markers[2]
        escaped_json = json.dumps(json.dumps({"token": value}))[1:-1]
        self.assertIn(r'\"', escaped_json)

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "step.log").write_text(
                "safe context before " + escaped_json + " safe context after\n", encoding="utf-8")
            result = self.invoke(
                root, "--log-dir", str(logs),
                "--job", escaped_json, "--run-id", escaped_json,
                "--commit-sha", escaped_json, "--status", escaped_json,
                "--step-outcome", escaped_json + "=failure")
            serialized = json.dumps(result)
            for marker in markers:
                self.assertNotIn(marker, serialized)
                for field in ("job", "run_id", "commit_sha", "status", "failed_step"):
                    self.assertNotIn(marker, json.dumps(result[field]))
            self.assertIn("safe context before", serialized)
            self.assertIn("safe context after", serialized)

            junit = root / "junit"
            junit.mkdir()
            (junit / "failure.xml").write_text(
                "<testsuite><testcase><failure message='safe " + escaped_json
                + " context'/></testcase></testsuite>", encoding="utf-8")
            result = self.invoke(root, "--junit-dir", str(junit))
            serialized = json.dumps(result)
            for marker in markers:
                self.assertNotIn(marker, serialized)
            self.assertIn("safe", serialized)

    def test_escaped_json_redaction_malformed_and_truncated_values(self):
        markers = ("BAD_FIRST_MARKER", "BAD_MIDDLE_MARKER", "BAD_LAST_MARKER")
        malformed = json.dumps(json.dumps({"secret": " ".join(markers)}))[1:-1]
        for sample in (malformed[:-3], malformed[: max(1, len(malformed) // 2)]):
            cleaned = diag.redact(sample)
            for marker in markers:
                self.assertNotIn(marker, cleaned)

    def test_hard_byte_cap(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "huge.log").write_text("x" * 100_000, encoding="utf-8")
            result = self.invoke(root, "--log-dir", str(logs))
            raw = (root / "out.json").read_bytes()
            self.assertLessEqual(len(raw), diag.MAX_BYTES)
            self.assertEqual(json.loads(raw.decode("utf-8")), result)
            self.assertTrue(result["truncated"])

    def test_multibyte_errors_and_metadata_cap(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "huge.log").write_text(("ERROR " + "界" * 1490 + "\n") * 8, encoding="utf-8")
            for metadata in ("short", "界" * 20000):
                result = self.invoke(root, "--log-dir", str(logs), "--run-id", metadata)
                raw = (root / "out.json").read_bytes()
                self.assertLessEqual(len(raw), diag.MAX_BYTES)
                self.assertEqual(json.loads(raw.decode("utf-8")), result)
                self.assertTrue(result["truncated"])

    def test_buried_errors_precede_normal_output(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            logs = root / "logs"
            logs.mkdir()
            (logs / "step.log").write_text("normal output\n" * 60 + "\x1b[31m::error::AssertionError expected: 1\x1b[0m\n" + "cleanup\n" * 60, encoding="utf-8")
            result = self.invoke(root, "--log-dir", str(logs), "--step-outcome", "build=failure")
            self.assertEqual(result["first_errors"], ["::error::AssertionError expected: 1"])
            self.assertEqual(result["failed_step"], "build")
            self.assertEqual(result["failure_class"], "junit_assertion")

    def test_log_tail_fallback(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "step.log").write_text("\n".join(str(i) for i in range(60)), encoding="utf-8")
            self.assertEqual(diag.collect_logs(root), [str(i) for i in range(52, 60)])

    def test_concrete_reproduction_commands(self):
        for signal, category in (("actionlint error", "format_governance"),
                                 ("LIFE-01 thread leak", "life01_leak"),
                                 ("verify-job-object", "launcher_verify"),
                                 ("AssertionError", "junit_assertion"),
                                 ("WSAEACCES", "toolchain_env"),
                                 ("unrecognized", "unknown")):
            with self.subTest(category=category):
                actual, command = diag.classify(signal, "failure")
                self.assertEqual(actual, category)
                self.assertTrue(any(tool in command for tool in ("python", "gradlew", "dotnet")))

    def test_missing_optional_directories(self):
        with tempfile.TemporaryDirectory() as temp:
            result = self.invoke(Path(temp), "--junit-dir", str(Path(temp) / "absent"), "--log-dir", str(Path(temp) / "missing"))
            self.assertEqual(result["failure_class"], "unknown")
            self.assertEqual(result["first_errors"], [])


if __name__ == "__main__":
    unittest.main()
