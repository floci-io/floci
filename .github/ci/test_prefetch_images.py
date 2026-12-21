"""Run the prefetch script with an owned fake Docker command; never contact a daemon."""
import os
import re
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = Path(os.environ.get("PREFETCH_SCRIPT_UNDER_TEST", ROOT / ".github/ci/prefetch-images.sh"))
FIXTURE = "RdsTemplateDatabaseRestoreDockerNightlyIntegrationTest"
IMAGE_ENTRY = re.compile(r'("floci\.services\.rds\.default-postgres-image"\s*,\s*")([^"]+)(")')


def configured_image(text):
    matches = IMAGE_ENTRY.findall(text)
    if len(matches) != 1:
        raise AssertionError("Expected exactly one PostgreSQL image setting")
    return matches[0][1]


def run_shard(root: Path, class_name: str) -> tuple[list[str], str]:
    (root / "src/main/resources").mkdir(parents=True)
    (root / "src/main/java").mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ROOT / "src/main/resources/application.yml", root / "src/main/resources/application.yml")
    binary = root / "bin"
    binary.mkdir()
    docker = binary / "docker"
    docker.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$PREFETCH_DOCKER_CALLS"\n')
    docker.chmod(0o755)
    shard = root / "shard.txt"
    shard.write_text(class_name + "\n")
    calls = root / "docker-calls"
    calls.touch()
    log = root / "prefetch.log"
    env = {**os.environ, "PATH": str(binary) + os.pathsep + os.environ["PATH"],
           "PREFETCH_DOCKER_CALLS": str(calls), "PREFETCH_LOG": str(log)}
    result = subprocess.run(["bash", str(SCRIPT), str(shard)], cwd=root, env=env,
                            capture_output=True, text=True, timeout=30)
    if result.returncode:
        raise AssertionError(result.stderr)
    return calls.read_text().splitlines(), log.read_text()


class PostgisPrefetchTest(unittest.TestCase):
    def run_prefetch(self, selected=True, profile_image=None, missing_profile=False, inline_image=None, alternate_profile=False):
        with tempfile.TemporaryDirectory(prefix="postgis-prefetch-test-") as directory:
            root = Path(directory)
            test_sources = root / "src/test/java/renamed"
            test_sources.mkdir(parents=True)
            fixture = next((ROOT / "src/test/java").rglob(FIXTURE + ".java"))
            shutil.copyfile(fixture, test_sources / fixture.name)
            profile = next((ROOT / "src/test/java").rglob("CloudFormationSettingsProfile.java"))
            text = profile.read_text()
            if profile_image is not None:
                configured_image(text)
                text, replacements = IMAGE_ENTRY.subn(lambda match: match[1] + profile_image + match[3], text)
                self.assertEqual(1, replacements)
            if not missing_profile:
                (test_sources / profile.name).write_text(text)
            if alternate_profile:
                alternate_name = "SelectedRestoreProfile"
                fixture_copy = test_sources / fixture.name
                fixture_text, replacements = re.subn(
                    r"@TestProfile\([A-Za-z0-9_]+\.class\)",
                    "@TestProfile(" + alternate_name + ".class)", fixture_copy.read_text())
                self.assertEqual(1, replacements)
                fixture_copy.write_text(fixture_text)
                (test_sources / profile.name).write_text(profile.read_text())
                (test_sources / (alternate_name + ".java")).write_text(
                    text.replace(profile.stem, alternate_name))
            if inline_image is not None:
                with (test_sources / fixture.name).open("a") as out:
                    out.write('\nMap.entry("floci.services.rds.default-postgres-image", "' + inline_image + '");\n')
            return run_shard(root, FIXTURE if selected else "UnrelatedUnitTest")

    def test_current_named_profile_image_is_prefetched(self):
        calls, _ = self.run_prefetch()
        profile = next((ROOT / "src/test/java").rglob("CloudFormationSettingsProfile.java"))
        self.assertIn("pull -q " + configured_image(profile.read_text()), calls)

    def test_profile_override_is_read_instead_of_copying_an_image_pin(self):
        calls, _ = self.run_prefetch(profile_image="example.invalid/owned-postgis:test")
        self.assertIn("pull -q example.invalid/owned-postgis:test", calls)
        self.assertFalse(any("postgis/postgis:" in call for call in calls))

    def test_annotation_selects_alternate_profile_while_original_remains_available(self):
        image = "example.invalid/selected-postgis:test"
        calls, _ = self.run_prefetch(profile_image=image, alternate_profile=True)
        profile = next((ROOT / "src/test/java").rglob("CloudFormationSettingsProfile.java"))
        self.assertIn("pull -q " + image, calls)
        self.assertNotIn("pull -q " + configured_image(profile.read_text()), calls)

    def test_unselected_fixture_does_not_pull_its_image(self):
        calls, _ = self.run_prefetch(selected=False)
        self.assertFalse(any("postgis" in call for call in calls))

    def test_unreadable_profile_keeps_best_effort_skip_diagnostic(self):
        calls, log = self.run_prefetch(missing_profile=True)
        self.assertFalse(any("postgis" in call for call in calls))
        self.assertIn(FIXTURE + " default-postgres-image not readable", log)

    def test_inline_fixture_override_retains_precedence(self):
        calls, _ = self.run_prefetch(inline_image="example.invalid/inline-postgis:test")
        self.assertIn("pull -q example.invalid/inline-postgis:test", calls)
        self.assertFalse(any("postgis/postgis:" in call for call in calls))


class MysqlSnapshotPrefetchTest(unittest.TestCase):
    fixture = "RdsMysqlSnapshotDockerNightlyIntegrationTest"

    def snapshot_shard(self, rows: str, *, selected: bool = True) -> tuple[list[str], str]:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sources = root / "src/test/java/rds"
            sources.mkdir(parents=True)
            (sources / (self.fixture + ".java")).write_text(rows)
            config = Path("src/main/java/io/floci/aws/config/EmulatorConfig.java")
            (root / config.parent).mkdir(parents=True)
            shutil.copyfile(ROOT / config, root / config)
            return run_shard(root, self.fixture if selected else "UnrelatedUnitTest")

    def test_only_the_snapshot_shard_pulls_its_requested_engine_versions(self):
        rows = '    "mysql | 8.4 | SQL",\n    "mariadb | 11.4 | SQL"})\n'
        for selected in (True, False):
            with self.subTest(selected=selected):
                calls, log = self.snapshot_shard(rows, selected=selected)
                engines = [call for call in calls if call.startswith(("pull -q mysql:", "pull -q mariadb:"))]
                expected = ["pull -q mysql:8.4", "pull -q mariadb:11.4"] if selected else []
                self.assertCountEqual(expected, engines)
                self.assertNotIn("prefetch skipped: " + self.fixture, log)

    def test_unreadable_engine_row_warns_and_keeps_the_other_engine(self):
        rows = '    "mysql | 8.4 | SQL",\n    "mariadb, 11.4, SQL"})\n'
        calls, log = self.snapshot_shard(rows)
        self.assertIn("pull -q mysql:8.4", calls)
        self.assertFalse(any(call.startswith("pull -q mariadb:") for call in calls))
        self.assertIn("prefetch skipped: " + self.fixture + " mariadb", log)
        self.assertNotIn("prefetch skipped: " + self.fixture + " mysql", log)

    def test_current_fixture_supplies_both_engines(self):
        fixture = next((ROOT / "src/test/java").rglob(self.fixture + ".java"))
        calls, log = self.snapshot_shard(fixture.read_text())
        for engine in ("mysql", "mariadb"):
            self.assertTrue(any(call.startswith("pull -q " + engine + ":") for call in calls), engine)
        self.assertNotIn("prefetch skipped: " + self.fixture, log)


if __name__ == "__main__":
    unittest.main()
