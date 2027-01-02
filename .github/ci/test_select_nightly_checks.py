"""Run with python3 -m unittest discover -s .github/ci -p 'test_select_nightly_checks.py'."""
from pathlib import Path
import json
import os
import re
import subprocess
import tempfile
import unittest
import unittest.mock

PATH = Path(__file__).with_name('select-nightly-checks.sh').resolve()
MAIN = 'src/main/java/io/floci/aws'
TEST = 'src/test/java/io/floci/aws'

# Class path -> source. Imports and names decide what a change selects, so each fixture carries only those.
SOURCES = {
    'services/rds/RdsMysqlDockerNightlyIntegrationTest': '',
    'services/cur/CurEmissionDockerNightlyIntegrationTest':
        'import io.floci.aws.services.floci.duck.FlociDuckClient;\nimport io.floci.aws.testing.TestImages;\n',
    'services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest':
        'import io.floci.aws.services.floci.duck.FlociDuckClient;\n',
    'services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest': '',
    'services/redshift/RedshiftSpectrumRoleChainDockerNightlyIntegrationTest': '',
    'services/redshift/RedshiftCopyJobDockerNightlyIntegrationTest': '',
    'services/firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest':
        'import io.floci.aws.services.redshift.RedshiftService;\n',
    'services/redshiftserverless/RedshiftServerlessRuntimeDockerNightlyIntegrationTest': '',
    'services/stepfunctions/StepFunctionsRedshiftDataDockerNightlyIntegrationTest': '',
    'services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest': '',
    'services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest': '',
    'services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest': '',
    'services/cur/ParquetEmitterDockerNightlyIntegrationTest': 'import io.floci.aws.services.s3.S3Service;\n',
    'services/emrserverless/EmrServerlessHiveDockerNightlyIntegrationTest': '',
    'services/emr/EmrDockerRunnerNightlyIntegrationTest': '',
    'services/emr/EmrHueNightlyIntegrationTest': '',
    'services/emr/EmrJupyterHubNightlyIntegrationTest': '',
    'services/emr/EmrOozieNightlyIntegrationTest': '',
    'services/emr/EmrZeppelinNightlyIntegrationTest': '',
    'services/eks/EksEcrMirrorNightlyIntegrationTest': '',
}
CHECK = 'io/floci/aws/services/'
RDS = [CHECK + 'rds/RdsMysqlDockerNightlyIntegrationTest',
       CHECK + 'rds/export/RdsSnapshotExportDockerNightlyIntegrationTest']
YAML = 'src/main/resources/application.yml'
CONFIG = MAIN + '/config/EmulatorConfig.java'
DOCKER = MAIN + '/core/common/docker/'
SELECTOR = '.github/ci/select-nightly-checks.sh'
SCOPE = '.github/ci/nightly_change_scope.py'
WORKFLOW = '.github/workflows/nightly-checks.yml'

# The shared files at the base commit, which nightly_change_scope.py reads beside the change.
BASE_FILES = {
    YAML: '''floci:
  network:
    helper-image: floci/network-helper:local
  storage:
    services:
      rds:
        init-image: busybox:stable
  services:
    rds:
      enabled: true
      default-image: "postgres:16"  # the engine
    emr:
      hue:
        image: gethue/hue:4
    ui:
      image: floci/ui:1
    imagebuilder:
      enabled: true
''',
    CONFIG: '''public interface EmulatorConfig {
    ServicesConfig services();
    NetworkConfig network();
    interface NetworkConfig {
        @WithDefault("helper:1")
        String helperImage();
        SharedConfig shared();
    }
    interface ServicesConfig {
        RdsServiceConfig rds();
        EmrServiceConfig emr();
        CurServiceConfig cur();
    }
    interface RdsServiceConfig {
        String DEFAULT_MYSQL_IMAGE = "mysql:8.0";
        /** The image {@code "of"} the engine. */
        @WithDefault("postgres:16")
        String defaultImage();
        boolean enabled();
        SharedConfig shared();
    }
    interface EmrServiceConfig { Optional<HueConfig> hue(); }
    interface HueConfig { @WithDefault("hue:{4;}") String image(); }
    interface CurServiceConfig extends DuckConfig { boolean enabled(); }
    interface DuckConfig { String duckImage(); }
    interface SharedConfig { String sharedImage(); }
}
''',
    MAIN + '/services/rds/RdsService.java': 'class RdsService { ContainerFiles files; }',
    MAIN + '/services/emr/EmrService.java': 'class EmrService { /** Not a {@link ContainerFiles}. */ }',
    MAIN + '/services/cur/CurService.java': 'class CurService {}',
    MAIN + '/services/imagebuilder/ImageBuilderService.java': 'class ImageBuilderService {}',
    MAIN + '/services/redshift/RedshiftService.java':
        'class RedshiftService { String image = config.services().rds().defaultImage(); }',
    MAIN + '/lifecycle/Startup.java': 'class Startup { SharedTool tool; }',
    MAIN + '/core/common/dns/DnsServer.java': 'class DnsServer { BridgeAddress address; }',
    DOCKER + 'ContainerFiles.java': 'class ContainerFiles { TarReader reader; }',
    DOCKER + 'TarReader.java': 'class TarReader {}',
    DOCKER + 'SharedTool.java': 'class SharedTool {}',
    DOCKER + 'BridgeAddress.java': 'class BridgeAddress {}',
    DOCKER + 'Unnamed.java': 'class Unnamed {}',
    DOCKER + 'Listener.java': 'class Listener { void on(@Observes Event e) {} }',
    DOCKER + 'Plan.java': 'interface Plan {}',
    DOCKER + 'FastPlan.java': 'class FastPlan implements Plan {}',
    MAIN + '/services/cur/CurRunner.java': 'class CurRunner { Plan plan; Listener listener; }',
    WORKFLOW: 'jobs:\n  # a comment\n  - uses: actions/checkout@abc # v1\n  checks:\n    timeout: 1\n',
    SELECTOR: PATH.read_text(),
    SCOPE: PATH.with_name('nightly_change_scope.py').read_text(),
}
E2E = sorted('io/floci/aws/' + name for name in SOURCES if name.endswith('DockerNightlyIntegrationTest'))


def git(root, *args):
    subprocess.run(['git', '-c', 'user.name=t', '-c', 'user.email=t@example.com', '-c', 'commit.gpgsign=false', *args],
                   cwd=root, check=True, capture_output=True, text=True)


def write(root, path, text):
    (root / path).parent.mkdir(parents=True, exist_ok=True)
    (root / path).write_text(text)


def repository(test_class, files):
    """The root of a repository with the files committed, removed with the test class."""
    directory = tempfile.TemporaryDirectory()
    test_class.addClassCleanup(directory.cleanup)
    root = Path(directory.name)
    for path, text in files.items():
        write(root, path, text)
    git(root, 'init', '-q')
    git(root, 'add', '-A')
    git(root, 'commit', '-qm', 'base')
    return root


def run_selector(root, changes=None):
    """The selection's matrix, for a commit that makes changes ({path: text, or None to delete}) or for a schedule."""
    env = {key: value for key, value in os.environ.items() if key not in ('BASE', 'GITHUB_OUTPUT')}
    if changes is not None:
        for path, text in changes.items():
            if text is None:
                (root / path).unlink()
            else:
                write(root, path, text)
        git(root, 'add', '-A')
        git(root, 'commit', '-qm', 'change')
        env['BASE'] = 'HEAD^1'
    try:
        result = subprocess.run(['bash', SELECTOR], cwd=root, capture_output=True, text=True, env=env)
    finally:
        if changes is not None:
            git(root, 'reset', '-q', '--hard', 'HEAD^1')
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return json.loads(result.stdout)


class SelectNightlyChecksTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tests = {f'{TEST}/{name}.java': body + 'class Fixture {}\n' for name, body in SOURCES.items()}
        cls.root = repository(cls, {**tests, **BASE_FILES})

    def select(self, files=None):
        """The selected classes per group, for a pull request changing files, or for a scheduled run when None."""
        return {entry['group']: sorted(entry['classes'].split()) for entry in run_selector(self.root, files)}

    def e2e(self, files):
        return self.select(files).get('docker-e2e', [])

    def replaced(self, path, old, new):
        """The base's file with one text replaced, as a change to it."""
        self.assertEqual(1, BASE_FILES[path].count(old), old)
        return {path: BASE_FILES[path].replace(old, new)}

    def test_dnsChangesStartThePullRequestWorkflow(self):
        workflow = PATH.parent.parent / 'workflows' / 'nightly-checks.yml'
        pull_request = workflow.read_text().split('  pull_request:', 1)[1].split('\npermissions:', 1)[0]
        self.assertIn("      - 'src/main/java/io/floci/aws/core/common/dns/**'", pull_request)

    def test_scheduleRunsEveryCheck(self):
        groups = self.select()
        self.assertEqual(E2E, groups['docker-e2e'])
        self.assertEqual(['io/floci/aws/services/emr/EmrDockerRunnerNightlyIntegrationTest'], groups['docker-runner'])
        self.assertEqual(['io/floci/aws/services/emr/EmrHueNightlyIntegrationTest',
                          'io/floci/aws/services/emr/EmrJupyterHubNightlyIntegrationTest',
                          'io/floci/aws/services/emr/EmrOozieNightlyIntegrationTest',
                          'io/floci/aws/services/emr/EmrZeppelinNightlyIntegrationTest'], groups['emr-apps'])
        self.assertEqual(['io/floci/aws/services/eks/EksEcrMirrorNightlyIntegrationTest'], groups['standard'])

    def test_changingTheWorkflowRunsEveryCheck(self):
        self.assertEqual(self.select(), self.select(self.replaced(WORKFLOW, 'timeout: 1', 'timeout: 2')))

    def test_changingTheWorkflowsCommentsSelectsNothing(self):
        self.assertEqual({}, self.select(self.replaced(WORKFLOW, '# a comment', '# another')))
        self.assertEqual({}, self.select(self.replaced(WORKFLOW, '# v1', '# v1.0')))
        self.assertEqual(self.select(), self.select(self.replaced(WORKFLOW, '@abc', '@abd')))

    def test_changingTheSelectionRulesRunsEveryCheck(self):
        for change in (self.replaced(SELECTOR, "    'floci:/services/redshift/", "    'sqs:/services/redshift/"),
                       self.replaced(SELECTOR, 'SPLIT_OVER=60', 'SPLIT_OVER=70'),
                       self.replaced(SCOPE, "PER_SERVICE = ('ServicesConfig', ", "PER_SERVICE = ("
                                                                                 "'ServicesConfig', 'Other', ")):
            with self.subTest(change=list(change)):
                self.assertEqual(self.select(), self.select(change))

    def test_anImageSettingSelectsItsServicesChecksOfEveryGroup(self):
        for change in (self.replaced(YAML, 'gethue/hue:4', 'gethue/hue:5'),
                       self.replaced(CONFIG, 'hue:{4;}', 'hue:{5;}')):
            with self.subTest(change=list(change)):
                groups = self.select(change)
                self.assertEqual(['docker-runner', 'emr-apps'], sorted(groups))
                self.assertTrue(all('/services/emr/' in name for checks in groups.values() for name in checks))
        self.assertEqual({}, self.select({MAIN + '/services/emr/EmrService.java': 'class EmrService {}'}))

    def test_changingAGroupsTimeoutRunsThatGroup(self):
        self.assertEqual(['emr-apps'], list(self.select(self.replaced(SELECTOR, 'emr-apps:221', 'emr-apps:230'))))

    def test_movingACheckToAnotherGroupRunsTheGroupItJoins(self):
        groups = self.select(self.replaced(SELECTOR, "APPS='/(EmrZeppelin|", "APPS='/(EksEcrMirror|EmrZeppelin|"))
        # standard lost its only check here, so it has nothing left to run.
        self.assertEqual(['emr-apps'], list(groups))
        self.assertIn(CHECK + 'eks/EksEcrMirrorNightlyIntegrationTest', groups['emr-apps'])

    def test_addingACheckToAGroupRunsNoOtherGroup(self):
        added = CHECK + 'emr/EmrLivyNightlyIntegrationTest'
        change = self.replaced(SELECTOR, "APPS='/(EmrZeppelin|", "APPS='/(EmrLivy|EmrZeppelin|")
        self.assertEqual({'emr-apps': [added]}, self.select({**change, f'src/test/java/{added}.java': 'class X {}'}))

    def test_aSelectorChangeThatMovesNoCheckSelectsNothing(self):
        self.assertEqual({}, self.select(self.replaced(SELECTOR, '# Groups:', '# The groups:')))

    def test_aSelectorThatCannotBeComparedReachesEverything(self):
        write(self.root, SELECTOR, 'exit 1\n')
        self.addCleanup(git, self.root, 'reset', '-q', '--hard', 'HEAD^1')
        git(self.root, 'commit', '-qam', 'change')
        result = subprocess.run(['python3', SCOPE, 'HEAD^1'], cwd=self.root, capture_output=True, text=True, check=True)
        self.assertEqual('everything\n', result.stdout)

    def test_aServiceSelectsItsOwnChecks(self):
        self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/rds/RdsService.java': '+x'}))

    def test_flociDuckSelectsTheChecksThatImportItAndItsConsumers(self):
        self.assertEqual(['io/floci/aws/services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumRoleChainDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/floci/duck/FlociDuckManager.java': '+x'}))

    def test_redshiftSelectsTheServicesThatRunOnItsEngine(self):
        self.assertEqual(['io/floci/aws/services/firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftCopyJobDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftSpectrumRoleChainDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshiftserverless/'
                          'RedshiftServerlessRuntimeDockerNightlyIntegrationTest',
                          'io/floci/aws/services/stepfunctions/StepFunctionsRedshiftDataDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/redshift/RedshiftService.java': '+x'}))

    def test_s3SelectsTheChecksThatImportItAndThoseThatReachItThroughItsApi(self):
        self.assertEqual(['io/floci/aws/services/cur/CurDailyEmissionAccountIsolationDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/CurNonDefaultAccountEmissionDockerNightlyIntegrationTest',
                          'io/floci/aws/services/cur/ParquetEmitterDockerNightlyIntegrationTest',
                          'io/floci/aws/services/emrserverless/EmrServerlessHiveDockerNightlyIntegrationTest',
                          'io/floci/aws/services/redshift/RedshiftS3AutoCopyDockerNightlyIntegrationTest'],
                         self.e2e({MAIN + '/services/s3/S3Service.java': '+x'}))

    def test_anImageSettingSelectsItsServiceAndTheServicesThatReadIt(self):
        firehose = CHECK + 'firehose/FirehoseRedshiftDeliveryDockerNightlyIntegrationTest'
        for change in (self.replaced(YAML, 'postgres:16', 'postgres:17'),
                       self.replaced(CONFIG, 'postgres:16', 'postgres:17')):
            with self.subTest(change=list(change)):
                selected = self.e2e(change)
                self.assertTrue(set(RDS) <= set(selected))
                self.assertIn(firehose, selected)
                self.assertNotIn(CHECK + 'cur/ParquetEmitterDockerNightlyIntegrationTest', selected)

    def test_anImageSettingNothingElseReadsSelectsItsService(self):
        cur = sorted(name for name in E2E if '/services/cur/' in name)
        for change, expected in (
                (self.replaced(CONFIG, 'mysql:8.0', 'mysql:8.4'), RDS),
                (self.replaced(YAML, 'busybox:stable', 'busybox:1.37'), RDS),
                # An interface the service's own extends, and one nested in an Optional.
                (self.replaced(CONFIG, 'String duckImage();', '@WithDefault("duck:2") String duckImage();'), cur),
                (self.replaced(CONFIG, 'hue:{4;}', 'hue:{5;}'), []),
                (self.replaced(YAML, 'gethue/hue:4', 'gethue/hue:5'), []),
                (self.replaced(YAML, '    emr:\n', '    cur:\n      duck-image: duck:1\n    emr:\n'), cur)):
            with self.subTest(change=change):
                self.assertEqual(expected, self.e2e(change))

    def test_anImageSettingOfNoOneServiceSelectsEveryContainerCheck(self):
        for change in (self.replaced(YAML, 'network-helper:local', 'network-helper:1'),
                       self.replaced(YAML, 'floci/ui:1', 'floci/ui:2'),
                       self.replaced(CONFIG, 'helper:1', 'helper:2'),
                       self.replaced(CONFIG, 'String sharedImage();', '@WithDefault("a:1") String sharedImage();'),
                       {MAIN + '/config/Defaults.java': 'class Defaults { String IMAGE = "a:1"; }'},
                       {**self.replaced(YAML, 'gethue/hue:4', 'gethue/hue:5'),
                        MAIN + '/lifecycle/Hue.java': 'class Hue { String i = c.services().emr().hue().image(); }'}):
            with self.subTest(change=change):
                self.assertEqual(E2E, self.e2e(change))

    def test_aRemovedConfigFileSelectsEveryContainerCheck(self):
        self.assertEqual(E2E, self.e2e({YAML: None}))

    def test_aConfigChangeWithoutAnImageSelectsNoContainerCheck(self):
        for change in (self.replaced(YAML, 'rds:\n      enabled: true', 'rds:\n      enabled: false'),
                       self.replaced(YAML, 'imagebuilder:\n      enabled: true', 'imagebuilder:\n      enabled: false'),
                       self.replaced(YAML, '# the engine', '# the image of the engine'),
                       self.replaced(CONFIG, 'The image {@code', 'The Docker image {@code'),
                       self.replaced(CONFIG, 'CurServiceConfig cur();',
                                     'CurServiceConfig cur(); ImageBuilderServiceConfig imagebuilder();')):
            with self.subTest(change=change):
                self.assertEqual({}, self.select(change))

    def test_aDockerClassSelectsTheServicesThatReachIt(self):
        cur = sorted(name for name in E2E if '/services/cur/' in name)
        for name, expected in (('ContainerFiles', RDS), ('TarReader', RDS), ('FastPlan', cur)):
            with self.subTest(name=name):
                path = DOCKER + name + '.java'
                self.assertEqual(expected, self.e2e({path: BASE_FILES[path] + ' '}))

    def test_aDockerClassWithWiderReachSelectsEveryContainerCheck(self):
        for name in ('SharedTool', 'Unnamed', 'Listener'):
            with self.subTest(name=name):
                self.assertEqual(E2E, self.e2e({DOCKER + name + '.java': BASE_FILES[DOCKER + name + '.java'] + ' '}))
        self.assertEqual(E2E, self.e2e({DOCKER + 'TarReader.java': None}))

    def test_aDockerClassTheDnsServerUsesSelectsTheDnsChecks(self):
        dns = 'io/floci/aws/core/common/dns/ZoneDockerNightlyIntegrationTest'
        self.assertEqual([dns], self.e2e({f'src/test/java/{dns}.java': 'class X {}',
                                          DOCKER + 'BridgeAddress.java': 'class BridgeAddress { int a; }'}))

    def test_aLargeContainerSelectionIsSplit(self):
        added = {f'{TEST}/services/eks/Eks{n:02}DockerNightlyIntegrationTest.java': 'class X {}' for n in range(61)}
        jobs = run_selector(self.root, added)
        self.assertEqual(['docker-e2e-1', 'docker-e2e-2', 'docker-e2e-3'], [job['name'] for job in jobs])
        self.assertEqual({'docker-e2e'}, {job['group'] for job in jobs})
        classes = [name for job in jobs for name in job['classes'].split()]
        self.assertEqual(sorted(path[len('src/test/java/'):-len('.java')] for path in added), sorted(classes))
        self.assertLessEqual(max(len(job['classes'].split()) for job in jobs), 21)

    def test_aSmallContainerSelectionIsOneJob(self):
        self.assertEqual(['docker-e2e'],
                         [job['name'] for job in run_selector(self.root, {MAIN + '/services/rds/A.java': 'class A {}'})])

    def test_aTestHelperSelectsTheChecksThatNameIt(self):
        self.assertEqual(['io/floci/aws/services/cur/CurEmissionDockerNightlyIntegrationTest'],
                         self.e2e({TEST + '/testing/TestImages.java': '+x'}))

    def test_aChangedNightlyCheckRunsInItsGroup(self):
        self.assertEqual({'standard': ['io/floci/aws/services/eks/EksEcrMirrorNightlyIntegrationTest']},
                         self.select({TEST + '/services/eks/EksEcrMirrorNightlyIntegrationTest.java': '+x'}))

    def test_theSelectionDoesNotDependOnTheCallersLocale(self):
        # The lists are sorted bytewise; comm would refuse or misjoin them under a locale that collates otherwise.
        with unittest.mock.patch.dict(os.environ, LC_ALL='en_US.UTF-8', LANG='en_US.UTF-8'):
            self.assertEqual(['io/floci/aws/services/rds/RdsMysqlDockerNightlyIntegrationTest',
                              'io/floci/aws/services/rds/export/RdsSnapshotExportDockerNightlyIntegrationTest'],
                             self.e2e({MAIN + '/services/rds/RdsService.java': '+x'}))

    def test_aServiceWithoutContainerChecksSelectsNothing(self):
        self.assertEqual({}, self.select({MAIN + '/services/sqs/SqsService.java': '+x'}))


ROOT = Path(__file__).resolve().parents[2]
TESTS = ROOT / 'src/test/java'
DNS = 'io/floci/aws/core/common/dns/'
NAMES = [kind + 'PrivateDnsGuestDockerNightlyIntegrationTest' for kind in
         ('Ec2', 'Ec2Protected', 'Ecs', 'EcsProtected', 'EcsShared')]
EXPECTED = {DNS + name for name in NAMES}
# The selector's own SETUP_ONLY patterns for IAM, and the checks they name.
IAM_SETUP_ONLY_PATTERNS = re.findall(r"^    'iam:(.*)'$", BASE_FILES[SELECTOR].split('\nSETUP_ONLY=(', 1)[1]
                                     .split('\n)', 1)[0], re.M)
CONTAINER_CHECKS = {str(path.relative_to(TESTS))[:-len('.java')]: path.read_text()
                    for path in TESTS.rglob('*DockerNightlyIntegrationTest.java')}
IAM_SETUP_ONLY = {name for name in CONTAINER_CHECKS
                  if any(re.search(pattern, name) for pattern in IAM_SETUP_ONLY_PATTERNS)}


class RealChecksTest(unittest.TestCase):
    """The selection over the repository's own nightly checks."""

    @classmethod
    def setUpClass(cls):
        cls.root = repository(cls, {SELECTOR: BASE_FILES[SELECTOR], SCOPE: BASE_FILES[SCOPE],
                                    **{str(path.relative_to(ROOT)): path.read_text()
                                       for path in TESTS.rglob('*NightlyIntegrationTest.java')}})

    def select(self, changed=None):
        changes = None if changed is None else {
            path: (ROOT / path).read_text() + '// changed\n' if (ROOT / path).is_file() else 'changed'
            for path in changed}
        return {name for job in run_selector(self.root, changes) if job['group'] == 'docker-e2e'
                for name in job['classes'].split()}

    def test_an_iam_change_leaves_out_the_checks_that_only_create_a_role(self):
        importing = {name for name, text in CONTAINER_CHECKS.items() if '\nimport io.floci.aws.services.iam.' in text}
        for pattern in IAM_SETUP_ONLY_PATTERNS:
            with self.subTest(pattern=pattern):
                self.assertTrue(any(re.search(pattern, name) for name in importing))
        self.assertTrue(IAM_SETUP_ONLY)
        self.assertEqual(importing - IAM_SETUP_ONLY | {CHECK + 'eks/EksIrsaDockerNightlyIntegrationTest'},
                         self.select([MAIN + '/services/iam/IamService.java']))

    def test_an_iam_change_runs_the_checks_of_what_iam_decides(self):
        selected = self.select([MAIN + '/services/iam/IamService.java'])
        for name in ('eks/EksIrsa', 'lambdaweb/LambdaWebDataPlane', 'redshift/RedshiftInterceptorIamRoleEnforced'):
            with self.subTest(name=name):
                self.assertIn(CHECK + name + 'DockerNightlyIntegrationTest', selected)

    def test_a_check_that_only_creates_a_role_runs_for_its_own_change_and_service(self):
        for name in sorted(IAM_SETUP_ONLY):
            service = name[len(CHECK):].split('/')[0]
            with self.subTest(name=name):
                self.assertIn(name, self.select([f'src/test/java/{name}.java']))
                self.assertIn(name, self.select([f'{MAIN}/services/iam/IamService.java',
                                                 f'{MAIN}/services/{service}/Service.java']))

    def test_schedule_discovers_all_five_guests(self):
        self.assertTrue(EXPECTED <= self.select())
        for name in NAMES:
            self.assertTrue((TESTS / DNS / (name + '.java')).is_file())

    def test_each_guest_change_selects_itself(self):
        for name in NAMES:
            with self.subTest(name=name):
                self.assertIn(DNS + name, self.select(['src/test/java/' + DNS + name + '.java']))

    def test_services_select_inherited_guests(self):
        for service in ('ec2', 'ecs', 'route53', 'cloudmap'):
            expected = {name for name in EXPECTED if service != 'ecs' or '/Ecs' in name}
            with self.subTest(service=service):
                selected = self.select(['src/main/java/io/floci/aws/services/' + service + '/Service.java'])
                self.assertEqual(expected, selected & EXPECTED)

    def test_base_guest_change_selects_inherited_guests(self):
        for kind in ('Ec2', 'Ecs'):
            with self.subTest(kind=kind):
                expected = {name for name in EXPECTED if '/' + kind in name}
                base = 'src/test/java/' + DNS + kind + 'PrivateDnsGuestDockerNightlyIntegrationTest.java'
                self.assertEqual(expected, self.select([base]) & EXPECTED)

    def test_dns_implementation_selects_all_guests(self):
        selected = self.select(['src/main/java/io/floci/aws/core/common/dns/EmbeddedDnsServer.java'])
        self.assertEqual(EXPECTED, selected & EXPECTED)

    def test_each_guest_prefetches_python_and_helper_base(self):
        images = (TESTS / 'io/floci/aws/testing/TestImages.java').read_text()
        python_image = images.split('PYTHON_ALPINE = "', 1)[1].split('"', 1)[0]
        for name in NAMES:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                temp = Path(directory)
                docker = temp / 'docker'
                docker.write_text('#!/bin/sh\nprintf "%s\\n" "$3" >> "$PULLS"\n')
                docker.chmod(0o755)
                shard = temp / 'shard.txt'
                shard.write_text(DNS + name + '\n')
                pulls = temp / 'pulls.txt'
                pulls.write_text('')
                log = temp / 'prefetch.log'
                env = dict(os.environ, PATH=str(temp) + ':' + os.environ['PATH'],
                           PULLS=str(pulls), PREFETCH_LOG=str(log))
                subprocess.run(['bash', '.github/ci/prefetch-images.sh', str(shard)], cwd=ROOT,
                               env=env, capture_output=True, text=True, check=True)
                self.assertEqual({python_image, 'alpine:3.21'}, set(pulls.read_text().splitlines()))
                self.assertNotIn('stale prefetch key', log.read_text())


if __name__ == '__main__':
    unittest.main()
