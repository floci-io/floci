"""Tests for .github/ci/native-build-report.py and the native build steps that use it."""
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
REPORT = ROOT / '.github' / 'ci' / 'native-build-report.py'
WORKFLOWS = ROOT / '.github' / 'workflows'
NATIVE_WORKFLOWS = ['nightly.yml', 'release.yml', 'build-images.yml', 'compatibility.yml']

# Trimmed from GraalVM's build output of a PR quick build on ubuntu-24.04-arm (2026-12-29).
STATS = {
    'resource_usage': {
        'memory': {'system_total': 16715862016, 'peak_rss_bytes': 15623446528},
        'garbage_collection': {'count': 848, 'total_secs': 75.913, 'max_heap': 12631670784},
        'total_secs': 607.68,
    },
    'image_details': {
        'total_bytes': 519789104,
        'code_area': {'bytes': 182239232},
        'image_heap': {'bytes': 312573952, 'resources': {'bytes': 12000, 'count': 988}},
    },
    'analysis_results': {'types': {'reachable': 72650}, 'methods': {'reachable': 389491}},
}


class NativeBuildReportTest(unittest.TestCase):

    def run_report(self, stats, *args):
        work = pathlib.Path(tempfile.mkdtemp())
        summary = work / 'summary.md'
        if stats is not None:
            jar = work / 'target' / 'floci-native-image-source-jar'
            jar.mkdir(parents=True)
            (jar / 'floci-runner-build-output-stats.json').write_text(json.dumps(stats))
        env = dict(os.environ, GITHUB_STEP_SUMMARY=str(summary))
        result = subprocess.run([sys.executable, str(REPORT), 'arm64', *args], cwd=work, env=env,
                                capture_output=True, text=True)
        return result, summary.read_text() if summary.exists() else ''

    def test_summary_carries_size_and_memory(self):
        result, summary = self.run_report(STATS)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('### Native build (arm64)', summary)
        self.assertIn('| reachable types / methods | 72650 / 389491 |', summary)
        self.assertIn('12.5 percent GC, 848 GCs', summary)
        self.assertIn('| builder heap (max) | 11.76 GiB |', summary)
        self.assertIn('peak RSS | 14.55 GiB of 15.57 GiB (93 percent)', summary)

    def test_no_warning_below_the_thresholds(self):
        stats = json.loads(json.dumps(STATS))
        stats['resource_usage']['memory']['peak_rss_bytes'] = 14_500_000_000
        result, _ = self.run_report(stats)
        self.assertNotIn('::warning', result.stdout)

    def test_warns_on_gc_share(self):
        stats = json.loads(json.dumps(STATS))
        stats['resource_usage']['garbage_collection']['total_secs'] = 450.0
        result, _ = self.run_report(stats)
        self.assertRegex(result.stdout, r'::warning title=native build memory \(arm64\)::The builder spent 74 percent')

    def test_warns_on_peak_rss(self):
        # The peak that took a runner down before the heap was capped was 93 percent of its memory.
        result, _ = self.run_report(STATS)
        self.assertIn("peak RSS was 93 percent of the runner's memory", result.stdout)

    def test_missing_stats_is_reported_and_passes(self):
        result, summary = self.run_report(None)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('did not get far enough', summary)

    def test_unreadable_stats_never_fail_the_job(self):
        result, _ = self.run_report({'resource_usage': 'not an object'})
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('::warning title=native build report::', result.stdout)


class NativeBuildStepsTest(unittest.TestCase):
    """Every Linux native build caps the heap, grows swap first and reports its memory after."""

    def test_every_native_build_is_capped_swapped_and_reported(self):
        builds = 0
        for name in NATIVE_WORKFLOWS:
            steps = re.split(r'\n(?=      - )', (WORKFLOWS / name).read_text())
            for i, step in enumerate(steps):
                run = re.search(r'run: \./mvnw clean package -Dnative[^\n]*', step)
                if not run:
                    continue
                builds += 1
                where = f'{name}: {step.splitlines()[0].strip()}'
                self.assertIn('-Dquarkus.native.native-image-xmx=12g', run.group(0), where)
                swap = '.workflow-ci/.github/ci/native-build-swap.sh' if name == 'release.yml' else '.github/ci/native-build-swap.sh'
                self.assertIn(f'run: {swap}', steps[i - 1], where)
                self.assertIn('native-build-report.py', steps[i + 1], where)
                self.assertIn('if: ${{ !cancelled() }}', steps[i + 1], where)
        self.assertEqual(builds, 8)

    def test_release_runs_the_helpers_from_the_workflow_commit(self):
        # A backfill checks out an older tag, which may predate the helpers: each Linux build job
        # takes them from the commit the workflow runs on, and never from the tag's tree.
        text = (WORKFLOWS / 'release.yml').read_text()
        jobs = [job for job in re.split(r'\n(?=  [a-z][\w-]*:\n)', text)
                if re.search(r'run: \./mvnw clean package -Dnative', job)]
        self.assertEqual(len(jobs), 3)
        for job in jobs:
            where = job.splitlines()[0].strip()
            self.assertIn('path: .workflow-ci', job, where)
            self.assertIn('sparse-checkout: .github/ci', job, where)
            self.assertNotRegex(job, r'run: (python3 )?\.github/ci/native-build-', where)

if __name__ == '__main__':
    unittest.main()
