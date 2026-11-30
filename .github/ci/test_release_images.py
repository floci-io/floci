"""Tests for .github/scripts/release-images-mirror.sh and the image-free plan, run against stubs on PATH.

The stub docker answers `buildx imagetools inspect` from IMAGES (a JSON object of reference to
digest; a reference it lacks is not found) and logs every `buildx imagetools create`. It fails the
first COPY_FAILS creates, so a test can tell a retried copy from one that never succeeds.
"""
import json
import os
import pathlib
import subprocess
import tempfile
import textwrap
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1] / 'scripts'
MIRROR = SCRIPTS / 'release-images-mirror.sh'
PLAN = SCRIPTS / 'release-binaries-plan.sh'

STUB_DOCKER = textwrap.dedent('''\
    #!/usr/bin/env python3
    import json, os, pathlib, sys
    args = sys.argv[1:]
    if args[:3] == ['buildx', 'imagetools', 'inspect']:
        images = json.loads(os.environ.get('IMAGES', '{}'))
        if args[3] not in images:
            print('not found', file=sys.stderr)
            sys.exit(1)
        print(images[args[3]])
        sys.exit(0)
    if args[:3] == ['buildx', 'imagetools', 'create']:
        with open(os.environ['DOCKER_CALLS'], 'a') as log:
            log.write(' '.join(args[3:]) + '\\n')
        counter = pathlib.Path(os.environ['DOCKER_CALLS'] + '.failed')
        failed = int(counter.read_text()) if counter.exists() else 0
        if failed < int(os.environ.get('COPY_FAILS', '0')):
            counter.write_text(str(failed + 1))
            print('unknown: The upload with id does not exist', file=sys.stderr)
            sys.exit(1)
        sys.exit(0)
    sys.exit(2)
    ''')

STUB_GH = textwrap.dedent('''\
    #!/usr/bin/env python3
    import json, os, sys
    if sys.argv[1:3] == ['release', 'view']:
        print('\\n'.join(json.loads(os.environ.get('RELEASE_ASSETS', '[]'))))
        sys.exit(0)
    sys.exit(2)
    ''')

RELEASE = {
    'floci/floci:2.6.0': 'sha256:native',
    'floci/floci:2.6.0-baseline': 'sha256:baseline',
    'floci/floci:2.6.0-compat': 'sha256:compat',
}


class ReleaseImagesTest(unittest.TestCase):

    def setUp(self):
        self.tmp = pathlib.Path(tempfile.mkdtemp())
        bin_dir = self.tmp / 'bin'
        bin_dir.mkdir()
        for name, body in (('docker', STUB_DOCKER), ('gh', STUB_GH)):
            stub = bin_dir / name
            stub.write_text(body)
            stub.chmod(0o755)
        self.calls = self.tmp / 'docker.log'
        self.calls.touch()
        self.out = self.tmp / 'out'
        self.out.touch()
        self.env = dict(os.environ, PATH=f'{bin_dir}:{os.environ["PATH"]}', DOCKER_CALLS=str(self.calls),
                        GITHUB_OUTPUT=str(self.out), RETRY_DELAYS='0 0')

    def mirror(self, images, copy_fails=0, version='2.6.0'):
        env = dict(self.env, IMAGES=json.dumps(images), COPY_FAILS=str(copy_fails), VERSION=version)
        return subprocess.run([str(MIRROR)], env=env, capture_output=True, text=True)

    def copies(self):
        return self.calls.read_text().splitlines()

    def outputs(self):
        return dict(line.split('=', 1) for line in self.out.read_text().splitlines())

    def test_each_variant_is_copied_by_digest_to_its_version_tag(self):
        result = self.mirror(RELEASE)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.copies(), [
            '--tag public.ecr.aws/floci/floci:2.6.0 floci/floci@sha256:native',
            '--tag public.ecr.aws/floci/floci:2.6.0-baseline floci/floci@sha256:baseline',
            '--tag public.ecr.aws/floci/floci:2.6.0-compat floci/floci@sha256:compat',
        ])
        self.assertEqual(self.outputs(), {'native-digest': 'sha256:native', 'baseline-digest': 'sha256:baseline',
                                          'compat-digest': 'sha256:compat'})

    def test_latest_moves_only_where_docker_hub_latest_is_this_release(self):
        images = dict(RELEASE, **{'floci/floci:latest': 'sha256:native',
                                  'floci/floci:latest-compat': 'sha256:compat',
                                  'floci/floci:latest-baseline': 'sha256:newer-release'})
        result = self.mirror(images)
        self.assertEqual(result.returncode, 0, result.stderr)
        tags = [line.split()[1] for line in self.copies()]
        self.assertIn('public.ecr.aws/floci/floci:latest', tags)
        self.assertIn('public.ecr.aws/floci/floci:latest-compat', tags)
        self.assertNotIn('public.ecr.aws/floci/floci:latest-baseline', tags)

    def test_a_dropped_upload_is_retried(self):
        result = self.mirror(RELEASE, copy_fails=2)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(len(self.copies()), 5)
        self.assertIn('retrying', result.stderr)

    def test_a_copy_that_keeps_failing_fails_the_run_but_still_reports_the_digests(self):
        result = self.mirror(RELEASE, copy_fails=100)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('after 3 attempts', result.stderr)
        self.assertEqual(self.outputs()['compat-digest'], 'sha256:compat')

    def test_a_variant_missing_from_docker_hub_copies_nothing(self):
        images = {k: v for k, v in RELEASE.items() if not k.endswith('-compat')}
        result = self.mirror(images)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('2.6.0-compat is not on Docker Hub', result.stderr)
        self.assertEqual(self.copies(), [])

    def test_a_version_that_is_not_a_release_is_refused(self):
        result = self.mirror(RELEASE, version='nightly')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.copies(), [])

    def test_the_plan_builds_no_binaries_for_an_images_only_dispatch(self):
        env = dict(self.env, EVENT='workflow_dispatch', TAG='2.6.0', PLATFORMS='none', REF='refs/heads/main',
                   RELEASE_ASSETS=json.dumps(['floci-aws-linux-amd64']))
        result = subprocess.run([str(PLAN)], env=env, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.outputs()['any'], 'false')
        self.assertEqual(self.outputs()['standalone'], '')


if __name__ == '__main__':
    unittest.main()
