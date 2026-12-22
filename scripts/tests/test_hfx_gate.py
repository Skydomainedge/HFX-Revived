import contextlib
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import hfx_gate as gate
import verify_apk_16kb as apk_gate


class GateTests(unittest.TestCase):
    def test_log_override_keeps_old_evidence_and_rejects_escape_before_writing(self):
        destination=self.repo / "build/pr0/pr4-accept/full"
        seen=[]
        def fake_run(command, repo, log):
            seen.append(log.parent)
            return 0, ""
        with patch.object(gate, "ROOT", self.repo), patch.object(gate, "run", side_effect=fake_run), \
                patch.dict(os.environ, {"HFX_GATE_LOG_DIR":str(destination)}), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(gate.main(["--mode","static-only"]),0)
        self.assertEqual(len(seen),3);self.assertTrue(all(path==destination for path in seen))
        outside=self.repo / "forbidden"
        with patch.object(gate, "ROOT", self.repo), patch.object(gate, "run") as runner, \
                patch.dict(os.environ, {"HFX_GATE_LOG_DIR":str(outside)}), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(gate.main(["--mode","static-only"]),1)
            runner.assert_not_called()
        self.assertFalse(outside.exists())

    def setUp(self):
        environment = patch.dict(os.environ)
        environment.start()
        self.addCleanup(environment.stop)
        os.environ.pop("HFX_GATE_LOG_DIR", None)
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.repo = Path(self.temporary.name).resolve()
        for folder in ("scripts", "core", "pc-engine", "pc-shell", "gradle"):
            (self.repo / folder).mkdir()
        (self.repo / "scripts/gate-policy.properties").write_text(
            "core.release=17\npc.release=21\nandroid.minSdk=34\nandroid.targetSdk=36\nandroid.compileSdk=37\n", encoding="utf-8")
        (self.repo / "core/build.gradle.kts").write_text(
            "sourceCompatibility = JavaVersion.VERSION_17\n"
            "targetCompatibility = JavaVersion.VERSION_17\noptions.release.set(17)\n", encoding="utf-8")
        for module in ("pc-engine", "pc-shell"):
            (self.repo / module / "build.gradle.kts").write_text(
                "toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }\n"
                "sourceCompatibility = JavaVersion.VERSION_21\n"
                "targetCompatibility = JavaVersion.VERSION_21\noptions.release.set(21)\n", encoding="utf-8")
        (self.repo / "gradle/libs.versions.toml").write_text(
            'minSdk = "34"\ntargetSdk = "36"\ncompileSdk = "37"\n', encoding="utf-8")

    def test_current_policy_rejects_unapproved_java_and_sdk_changes(self):
        values = gate.policy(self.repo)
        self.assertEqual(gate.config_errors(self.repo, values), [])
        (self.repo / "core/build.gradle.kts").write_text("options.release.set(8)\n", encoding="utf-8")
        (self.repo / "gradle/libs.versions.toml").write_text('targetSdk = "35"\n', encoding="utf-8")
        self.assertEqual(len(gate.config_errors(self.repo, values)), 6)

    def test_apk_metadata_rejects_old_target_and_missing_or_wrong_sdk_fields(self):
        expected = dict(minSdk=34, targetSdk=36, compileSdk=37)
        correct = "sdkVersion:'34' targetSdkVersion:'36' package: compileSdkVersion='37'"
        self.assertEqual(apk_gate.sdk_metadata_errors(correct, expected), [])
        for old, new in (("targetSdkVersion:'36'", "targetSdkVersion:'34'"),
                         ("sdkVersion:'34'", "sdkVersion:'24'"),
                         ("compileSdkVersion='37'", "compileSdkVersion='36'"),
                         ("compileSdkVersion='37'", "")):
            with self.subTest(new=new):
                self.assertEqual(len(apk_gate.sdk_metadata_errors(correct.replace(old, new), expected)), 1)

    def test_built_apk_failure_keeps_unified_gate_red(self):
        calls = []
        def fake_run(command, repo, log):
            calls.append(log.name)
            if log.name == "gradle.log":
                return 0, "\n".join(f"> Task {task}" for task in gate.TASKS["android"])
            if log.name == "apk.log":
                self.assertEqual(command[-2:], ["--expected-target-sdk", "36"])
                return 1, "SDK mismatch"
            return 0, ""
        output = io.StringIO()
        with patch.object(gate, "ROOT", self.repo), patch.object(gate, "run", side_effect=fake_run), \
                patch.object(gate, "junit_totals", return_value=dict(tests=2, failures=0, errors=0, skipped=0)), \
                contextlib.redirect_stdout(output):
            self.assertEqual(gate.main(["--mode", "fast", "--modules", "android"]), 1)
        self.assertIn("apk.log", calls)
        self.assertFalse(json.loads(output.getvalue())["gates"]["apk"]["ok"])

    def test_java17_requires_release_api_fence_beyond_source_and_target(self):
        path = self.repo / "core/build.gradle.kts"
        original = path.read_text(encoding="utf-8")
        for declaration in ("", "options.release.set(21)\n"):
            with self.subTest(declaration=declaration):
                path.write_text(original.replace("options.release.set(17)\n", declaration), encoding="utf-8")
                self.assertEqual(gate.config_errors(self.repo, gate.policy(self.repo)),
                                 ["core options.release must match policy 17"])

    def test_policy_rejects_downgrades_before_gradle_checks(self):
        policy = self.repo / "scripts/gate-policy.properties"
        original = policy.read_text(encoding="utf-8")
        for key, old, new in (("core", 17, 8), ("core", 17, 16), ("pc", 21, 17)):
            with self.subTest(key=key, release=new):
                policy.write_text(original.replace(f"{key}.release={old}", f"{key}.release={new}"), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "Invalid release"):
                    gate.policy(self.repo)

    def test_approved_policy_migration_keeps_bytecode_and_platform_guards(self):
        folder = self.repo / "core/build/classes/java/main"
        folder.mkdir(parents=True)
        path = folder / "Example.class"
        path.write_bytes(b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, 52))
        self.assertTrue(gate.bytecode_errors(self.repo, 8))
        self.assertTrue(gate.bytecode_errors(self.repo, 17))
        path.write_bytes(b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, 61) + b"java/time/Instant")
        self.assertEqual(gate.bytecode_errors(self.repo, 17), [])
        path.write_bytes(b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, 62))
        self.assertTrue(gate.bytecode_errors(self.repo, 17))
        for token in (b"android/app/Service", b"java/io/PrintStream", b"javax/swing/JFrame", b"java/awt/Frame"):
            path.write_bytes(b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, 61) + token)
            self.assertTrue(gate.bytecode_errors(self.repo, 17))

    def test_pc_requires_jdk21_toolchain_and_release_api_fence(self):
        for module in ("pc-engine", "pc-shell"):
            path = self.repo / module / "build.gradle.kts"
            original = path.read_text(encoding="utf-8")
            for old, new, error in (
                ("options.release.set(21)", "", "options.release"),
                ("options.release.set(21)", "options.release.set(17)", "options.release"),
                ("languageVersion.set(JavaLanguageVersion.of(21))", "", "toolchain"),
                ("JavaLanguageVersion.of(21)", "JavaLanguageVersion.of(17)", "toolchain"),
                ("sourceCompatibility = JavaVersion.VERSION_21",
                 "sourceCompatibility = JavaVersion.VERSION_17", "sourceCompatibility"),
                ("targetCompatibility = JavaVersion.VERSION_21",
                 "targetCompatibility = JavaVersion.VERSION_17", "targetCompatibility"),
            ):
                with self.subTest(module=module, error=error, new=new):
                    path.write_text(original.replace(old, new), encoding="utf-8")
                    errors = gate.config_errors(self.repo, gate.policy(self.repo))
                    self.assertEqual(len(errors), 1)
                    self.assertIn(f"{module} {error}", errors[0])
            path.write_text(original, encoding="utf-8")

    def test_pc_bytecode_cli_rejects_missing_old_newer_and_corrupt_classes(self):
        for module in ("pc-engine", "pc-shell"):
            folder = self.repo / module / "build/classes/java/main"
            folder.mkdir(parents=True)
            path = folder / "Example.class"
            for major in (None, 61, 64, 66, 65):
                with self.subTest(module=module, major=major):
                    if major is not None:
                        path.write_bytes(b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, major))
                    output = io.StringIO()
                    with patch.object(gate, "ROOT", self.repo), contextlib.redirect_stdout(output):
                        self.assertEqual(gate.main(["--repo", str(self.repo), "--check-bytecode",
                                                   "--modules", module]), 0 if major == 65 else 1)
                    self.assertEqual(json.loads(output.getvalue())["gates"][f"{module}_bytecode"]["ok"],
                                     major == 65)
            path.write_bytes(b"broken")
            self.assertTrue(gate.bytecode_errors(self.repo, 21, module))

    def test_bytecode_cli_is_red_for_missing_old_and_newer_output(self):
        folder = self.repo / "core/build/classes/java/main"
        folder.mkdir(parents=True)
        path = folder / "Example.class"
        for major in (None, 52, 62):
            with self.subTest(major=major):
                if major is not None:
                    path.write_bytes(b"\xca\xfe\xba\xbe" + struct.pack(">HH", 0, major))
                output = io.StringIO()
                with patch.object(gate, "ROOT", self.repo), contextlib.redirect_stdout(output):
                    self.assertEqual(gate.main(["--repo", str(self.repo), "--check-bytecode"]), 1)
                self.assertFalse(json.loads(output.getvalue())["gates"]["core_bytecode"]["ok"])

    def test_task_missing_skipped_and_failed_do_not_pass(self):
        tasks = [":core:test", ":android:lintDebug", ":android:assembleDebug", ":pc-shell:test"]
        states = gate.task_states("> Task :core:test UP-TO-DATE\n> Task :android:lintDebug FAILED\n"
                                  "> Task :android:assembleDebug SKIPPED\n", tasks)
        self.assertEqual(list(states.values()), ["passed", "failed", "skipped", "unavailable"])

    def test_stale_junit_cannot_hide_nonzero_gradle_exit(self):
        def fake_run(command, repo, log):
            if "--continue" in command:
                return 1, "BUILD FAILED\n"
            return 0, ""
        output = io.StringIO()
        with patch.object(gate, "ROOT", self.repo), patch.object(gate, "run", side_effect=fake_run), \
                patch.object(gate, "junit_totals") as junit, contextlib.redirect_stdout(output):
            self.assertEqual(gate.main(["--repo", str(self.repo)]), 1)
        junit.assert_not_called()
        self.assertFalse(json.loads(output.getvalue())["gates"]["gradle"]["ok"])

    def test_static_failure_preserves_exit_and_continues_independent_commands(self):
        calls = []
        def fake_run(command, repo, log):
            calls.append(log.name)
            return (1 if log.name == "governance.log" else 0), ""
        with patch.object(gate, "ROOT", self.repo), patch.object(gate, "run", side_effect=fake_run), \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(gate.main(["--repo", str(self.repo), "--mode", "static-only"]), 1)
        self.assertEqual(calls, ["governance.log", "licenses.log", "gate_tests.log"])

    def test_missing_or_zero_junit_fails_and_totals_include_failures(self):
        with self.assertRaises(ValueError):
            gate.junit_totals(self.repo, "core")
        folder = self.repo / gate.TEST_ROOTS["core"]
        folder.mkdir(parents=True)
        path = folder / "TEST-example.xml"
        path.write_text('<testsuite tests="1" skipped="1"/>', encoding="utf-8")
        with self.assertRaises(ValueError):
            gate.junit_totals(self.repo, "core")
        path.write_text('<testsuite tests="2" failures="1"/>', encoding="utf-8")
        self.assertEqual(gate.junit_totals(self.repo, "core")["failures"], 1)

    def test_timeout_is_red(self):
        with patch.object(subprocess, "run", side_effect=subprocess.TimeoutExpired(["gradle"], 1800)):
            code, _ = gate.run(["gradle"], self.repo, self.repo / "timeout.log")
        self.assertEqual(code, 124)


if __name__ == "__main__":
    unittest.main()
