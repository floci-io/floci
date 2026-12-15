"""Tests for .github/scripts/nightly-images-mirror.sh and the image pushes in nightly.yml.

The script runs against the stub docker of test_release_images: it logs every `buildx imagetools
create` and fails the first COPY_FAILS of them, as public ECR does when it drops a blob upload.
"""
import os
import pathlib
import re
import subprocess
import tempfile
import unittest

from test_release_images import STUB_DOCKER

ROOT = pathlib.Path(__file__).resolve().parents[2]
MIRROR = ROOT / '.github' / 'scripts' / 'nightly-images-mirror.sh'
NIGHTLY = ROOT / '.github' / 'workflows' / 'nightly.yml'

NATIVE = 'sha256:' + 'a' * 64
COMPAT = 'sha256:' + 'c' * 64


class NightlyImagesMirrorTest(unittest.TestCase):

    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        bin_dir = self.tmp / 'bin'
        bin_dir.mkdir()
        stub = bin_dir / 'docker'
        stub.write_text(STUB_DOCKER)
        stub.chmod(0o755)
        self.calls = self.tmp / 'docker.log'
        self.env = {
            'PATH': f'{bin_dir}:{os.environ["PATH"]}',
            'DOCKER_CALLS': str(self.calls),
            'RETRY_DELAYS': '0 0',
            'GITHUB_STEP_SUMMARY': str(self.tmp / 'summary.md'),
            'VERSION': '12012026',
            'NATIVE_DIGEST': NATIVE,
            'COMPAT_DIGEST': COMPAT,
        }

    def run_mirror(self, **env):
        return subprocess.run(['bash', str(MIRROR)], env={**self.env, **env},
                              capture_output=True, text=True)

    def copies(self):
        return self.calls.read_text().splitlines() if self.calls.exists() else []

    def test_each_nightly_tag_points_at_the_digest_docker_hub_got(self):
        result = self.run_mirror()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.copies(), [
            f'--tag public.ecr.aws/floci/floci:nightly floci/floci@{NATIVE}',
            f'--tag public.ecr.aws/floci/floci:nightly-12012026 floci/floci@{NATIVE}',
            f'--tag public.ecr.aws/floci/floci:nightly-compat floci/floci@{COMPAT}',
            f'--tag public.ecr.aws/floci/floci:nightly-12012026-compat floci/floci@{COMPAT}',
        ])

    def test_a_dropped_upload_is_retried(self):
        result = self.run_mirror(COPY_FAILS='2')

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(self.copies()), 6)
        self.assertIn('retrying', result.stderr)

    def test_a_copy_that_keeps_failing_fails_the_run_after_the_other_copies(self):
        result = self.run_mirror(COPY_FAILS='3')

        self.assertNotEqual(result.returncode, 0)
        self.assertIn('could not copy', result.stderr)
        # The first tag used up its three attempts; the three other tags were still copied.
        self.assertEqual(len(self.copies()), 6)

    def test_an_image_docker_hub_did_not_get_is_not_copied(self):
        result = self.run_mirror(COMPAT_DIGEST='')

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([c.split()[1] for c in self.copies()],
                         ['public.ecr.aws/floci/floci:nightly', 'public.ecr.aws/floci/floci:nightly-12012026'])

    def test_a_malformed_digest_or_version_is_refused_before_anything_is_copied(self):
        for env in ({'NATIVE_DIGEST': 'latest'}, {'VERSION': '2026-12-01'},
                    {'NATIVE_DIGEST': '', 'COMPAT_DIGEST': ''}):
            with self.subTest(env=env):
                result = self.run_mirror(**env)
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.copies(), [])


class NightlyWorkflowTest(unittest.TestCase):

    def test_the_image_pushes_go_to_docker_hub_only(self):
        # Public ECR gets its tags from the mirror script, by digest, so a dropped ECR upload
        # neither fails the build nor skips the compat image.
        steps = re.split(r'\n      - ', NIGHTLY.read_text())
        pushes = [s for s in steps if 'uses: ./.github/actions/push-zstd-image' in s]

        self.assertEqual(len(pushes), 2)
        for push in pushes:
            self.assertNotIn('public.ecr.aws', push)
        self.assertIn('.github/scripts/nightly-images-mirror.sh', NIGHTLY.read_text())


if __name__ == '__main__':
    unittest.main()
