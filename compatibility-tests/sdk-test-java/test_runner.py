import os
import subprocess
import tempfile
import unittest
from pathlib import Path


RUNNER = Path(__file__).with_name("run-tests.sh").resolve()


class ReportCollectionTest(unittest.TestCase):
    def setUp(self) -> None:
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.root = Path(workspace.name)
        self.results = self.root / "collected reports"
        self.reports = self.root / "target" / "surefire-reports"
        mvn = self.root / "mvn"
        mvn.write_text(
            '#!/bin/sh\n'
            'printf "%s\\n" "$@" > arguments\n'
            'exit "$MAVEN_STATUS"\n'
        )
        mvn.chmod(0o755)

    def run_tests(self, maven_status: int, *args: str) -> subprocess.CompletedProcess[str]:
        env = {
            **os.environ,
            "PATH": str(self.root) + os.pathsep + os.environ["PATH"],
            "MAVEN_STATUS": str(maven_status),
            "SDK_TEST_RESULTS_DIR": str(self.results),
        }
        return subprocess.run(
            ["bash", str(RUNNER), *args], cwd=self.root, env=env, capture_output=True, text=True
        )

    def test_collects_available_reports_after_maven_exits(self) -> None:
        names = {"TEST-suite.xml", "suite report.txt", "jvm.dump", "jvm.dumpstream"}
        self.reports.mkdir(parents=True)
        for status in (0, 7):
            with self.subTest(status=status):
                for name in names | {"unrelated.xml", "build.log"}:
                    (self.reports / name).write_text(f"{status}: {name}")
                result = self.run_tests(status)
                self.assertEqual(status, result.returncode, result.stderr)
                self.assertEqual(names, {p.name for p in self.results.iterdir()})
                for name in names:
                    self.assertEqual(f"{status}: {name}", (self.results / name).read_text())

    def test_forwards_maven_arguments_without_splitting(self) -> None:
        result = self.run_tests(0, "-B", "-Dexample=two words")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(
            ["test", "-Dorg.slf4j.simpleLogger.defaultLogLevel=warn", "-B", "-Dexample=two words"],
            (self.root / "arguments").read_text().splitlines(),
        )

    def test_copy_failure_preserves_a_maven_failure_and_fails_a_successful_run(self) -> None:
        self.reports.mkdir(parents=True)
        (self.reports / "TEST-suite.xml").write_text("<testsuite/>")
        (self.results / "TEST-suite.xml").mkdir(parents=True)

        for maven_status, expected in ((0, 1), (7, 7)):
            with self.subTest(maven_status=maven_status):
                result = self.run_tests(maven_status)
                self.assertEqual(expected, result.returncode, result.stderr)
                self.assertIn("Could not collect Java SDK test reports", result.stderr)

    def test_missing_report_directory_preserves_maven_status(self) -> None:
        for status in (0, 7):
            with self.subTest(status=status):
                result = self.run_tests(status)
                self.assertEqual(status, result.returncode, result.stderr)
                self.assertEqual("", result.stderr)
