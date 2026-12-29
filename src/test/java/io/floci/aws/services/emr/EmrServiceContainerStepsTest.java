package io.floci.aws.services.emr;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SparkConnectProxy;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2MetadataTestFixture;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.emr.model.EmrCluster;
import io.floci.aws.services.emr.model.EmrErrorDetail;
import io.floci.aws.services.emr.model.EmrInstanceFleet;
import io.floci.aws.services.emr.model.EmrInstanceGroup;
import io.floci.aws.services.emr.model.EmrStep;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SelfSignedHttpsServers;
import io.floci.core.docker.ContainerTeardown;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

import static io.floci.aws.services.emr.EmrServiceFixture.ACCOUNT;
import static io.floci.aws.services.emr.EmrServiceFixture.REGION;
import static io.floci.aws.services.emr.EmrServiceFixture.cluster;
import static io.floci.aws.services.emr.EmrServiceFixture.group;
import static io.floci.aws.services.emr.EmrServiceFixture.stepStates;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@code docker} runner mode: each step runs in a container from when it goes RUNNING until its Spark
 * driver ends, and then is COMPLETED, or FAILED with its ActionOnFailure taken, as the API reference and
 * the Management Guide give it. A cluster's bootstrap actions run while it is BOOTSTRAPPING, and its steps
 * then in the image they left.
 */
// A server on the primary node is reached at a loopback port of its own.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrServiceContainerStepsTest {

    private static final String REPORT = "s3://bucket/jobs/report.py";
    private static final String DRIVER_FAILED = "The Spark driver exited with code 1.";
    private static final String INSTALL = "s3://bucket/bootstrap/install.sh";
    private static final String PIG = "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Pig\"}]";
    private static final String FLINK = "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Flink\"}]";
    private static final String SQOOP = "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Sqoop\"}]";
    private static final String TRINO = "[{\"Name\": \"Trino\"}]";
    private static final String HUE = "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Spark\"}, {\"Name\": \"Hue\"}]";
    private static final String JUPYTERHUB = "[{\"Name\": \"JupyterHub\"}]";
    // A cluster's classifications that put its HBase's root folder in S3 (Release Guide, "HBase on Amazon S3").
    private static final String HBASE_ON_S3 = """
            [{"Classification": "hbase", "Properties": {"hbase.emr.storageMode": "s3"}},
             {"Classification": "hbase-site", "Properties": {"hbase.rootdir": "s3://tables/hbase/"}}]""";
    private static final String ERROR_CODE_PAGES = "https://docs.aws.amazon.com/emr/latest/ManagementGuide/";
    // The id of the image a bootstrap kept, which the cluster's steps run in.
    private static final String IMAGE = "sha256:" + "2".repeat(64);

    private final FakeRunner runner = new FakeRunner();
    private final FakeBootstrap bootstrap = new FakeBootstrap();
    private final EmrServiceFixture fixture = EmrServiceFixture.docker(runner, null);
    private final EmrService service = fixture.service;

    @Test
    void aStepRunsInAContainerFromWhenItStartsUntilItsDriverExits() {
        EmrCluster requested = cluster("real", true, sparkStep("report", "CONTINUE"));
        requested.setConfigurations("""
                [{"Classification": "spark-defaults", "Properties": {"spark.executor.cores": "2"}},
                 {"Classification": "spark-hive-site", "Properties": {"hive.metastore.glue.catalogid": "111122223333"}},
                 {"Classification": "spark-env", "Configurations": [
                   {"Classification": "export", "Properties": {"PYSPARK_PYTHON": "/usr/bin/python3.11"}}]}]""");
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String stepId = cluster.getSteps().get(0).getId();

        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals("RUNNING", service.describeCluster(cluster.getId()).getState());
        fixture.clock.advance(Duration.ofSeconds(30));
        fixture.runStepThread();

        EmrStep completed = service.describeStep(cluster.getId(), stepId);
        assertEquals("COMPLETED", completed.getState());
        assertEquals(30, Duration.between(completed.getStartDateTime(), completed.getEndDateTime()).toSeconds());
        assertEquals("WAITING", service.describeCluster(cluster.getId()).getState());
        assertEquals(List.of("STARTING", "PENDING report", "RUNNING report", "COMPLETED report", "WAITING"),
                fixture.states());
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals("emr", job.service());
        assertEquals(stepId, job.runId());
        assertEquals(ACCOUNT, job.accountId());
        assertEquals(REGION, job.region());
        assertEquals("emr-7.5.0", job.releaseLabel());
        assertNull(job.imageTemplate());
        assertNull(job.dockerNetwork());
        assertEquals(List.of(REPORT, "s3://bucket/out/"), job.application());
        assertNull(job.command());
        assertEquals(Map.of("spark.executor.cores", "2", "spark.hadoop.hive.metastore.glue.catalogid", "111122223333"),
                job.sparkDefaults());
        assertEquals(Duration.ZERO, job.timeout());
        assertNull(job.logFolder());
        assertNull(job.cloudWatchLogs());
        assertEquals(Map.of("PYSPARK_PYTHON", "/usr/bin/python3.11"), job.environment());
        assertEquals(hdfsStorage(cluster), job.storage());
        assertEquals(List.of(cluster.getId()), fixture.clusterStorage.created);
    }

    @Test
    void aCustomJarStepGetsItsPropertiesAndItsClustersCoreSiteAndSparkLog4j2() {
        EmrStep report = sparkStep("report", "CONTINUE");
        report.setJar("s3://bucket/jobs/report.jar");
        report.setMainClass("com.example.Report");
        report.setArgs(List.of("2026-11-01"));
        report.setProperties(Map.of("report.title", "Nightly"));
        EmrCluster requested = cluster("configured", true, report);
        requested.setConfigurations("""
                [{"Classification": "core-site", "Properties": {"fs.s3a.connection.maximum": "50"}},
                 {"Classification": "spark-log4j2", "Properties": {"rootLogger.level": "warn"}}]""");
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of("--class", "com.example.Report", "s3://bucket/jobs/report.jar", "2026-11-01"),
                job.application());
        assertEquals(Map.of("SPARK_SUBMIT_OPTS", "'-Dreport.title=Nightly'"), job.environment());
        assertEquals(Map.of("spark.hadoop.fs.s3a.connection.maximum", "50"), job.sparkDefaults());
        assertEquals(Map.of("fs.s3a.connection.maximum", "50"), job.coreSite());
        assertEquals(Map.of("rootLogger.level", "warn"), job.sparkLog4j2());
    }

    @Test
    void aMapReduceCustomJarStepGetsItsClustersMapredSiteHadoopLog4jAndHadoopEnv() {
        // The Management Guide's custom JAR step, the word count of Hadoop's MapReduce examples.
        EmrStep wordCount = sparkStep("word-count", "CONTINUE");
        wordCount.setJar("s3://bucket/jars/hadoop-mapreduce-examples-3.4.0-amzn-1.jar");
        wordCount.setArgs(List.of("wordcount", "s3://bucket/input/input.txt", "s3://bucket/output/"));
        EmrCluster requested = cluster("mapreduce", true, wordCount);
        requested.setConfigurations("""
                [{"Classification": "mapred-site", "Properties": {"mapreduce.job.reduces": "1"}},
                 {"Classification": "hadoop-log4j", "Properties": {"log4j.logger.org.apache.hadoop": "WARN"}},
                 {"Classification": "hadoop-env", "Configurations": [
                   {"Classification": "export", "Properties": {"HADOOP_CLASSPATH": "/path/to/my.jar"}}]}]""");
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of("s3://bucket/jars/hadoop-mapreduce-examples-3.4.0-amzn-1.jar", "wordcount",
                "s3://bucket/input/input.txt", "s3://bucket/output/"), job.application());
        assertEquals(Map.of("mapreduce.job.reduces", "1"), job.mapredSite());
        assertEquals(Map.of("log4j.logger.org.apache.hadoop", "WARN"), job.hadoopLog4j());
        assertEquals(Map.of("HADOOP_CLASSPATH", "/path/to/my.jar"), job.hadoopEnvironment());
        assertEquals(Map.of(), job.environment());
    }

    @Test
    void aStepsLogsGoUnderItsClustersLogUri() {
        EmrCluster requested = cluster("logged", true, sparkStep("report", "CONTINUE"));
        // The DescribeCluster example in the Management Guide has a LogUri in the s3n:// scheme.
        requested.setLogUri("s3n://aws-logs-" + ACCOUNT + "-" + REGION + "/elasticmapreduce/");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals("s3n://aws-logs-" + ACCOUNT + "-" + REGION + "/elasticmapreduce/" + cluster.getId() + "/steps/"
                + cluster.getSteps().get(0).getId() + "/", runner.jobs.get(0).logFolder());
    }

    @Test
    void aStepWhoseDriverFailsIsFailedAndOnContinueTheNextOneRuns() {
        EmrCluster cluster = service.runJobFlow(cluster("continuing", true,
                sparkStep("breaks", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String failedId = cluster.getSteps().get(0).getId();

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), failedId);
        assertEquals("FAILED", failed.getState());
        assertEquals("Unknown Error", failed.getFailureReason());
        assertEquals(DRIVER_FAILED, failed.getFailureMessage());
        assertEquals("RUNNING", service.describeStep(cluster.getId(), cluster.getSteps().get(1).getId()).getState());
        // The step's FAILED, then the next one's RUNNING.
        JsonNode event = fixture.published.get(fixture.published.size() - 2).path("detail");
        assertEquals("FAILED", event.path("state").asString());
        assertEquals("ERROR", event.path("severity").asString());
        assertEquals("Step " + failedId + " (breaks) in Amazon EMR cluster " + cluster.getId() + " (continuing) failed"
                + " at 2026-01-01 00:00 UTC.", event.path("message").asString());
        runner.outcome = SparkJobRunner.Outcome.exitedWith(0);
        fixture.runStepThread();
        assertEquals("WAITING", service.describeCluster(cluster.getId()).getState());
    }

    @Test
    void terminateClusterEndsTheClusterWithErrorsAndCancelsTheStepsLeft() {
        EmrCluster cluster = service.runJobFlow(cluster("doomed", true,
                sparkStep("breaks", "TERMINATE_CLUSTER"), sparkStep("never", "CONTINUE")), REGION);

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        EmrCluster ended = service.describeCluster(cluster.getId());
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("STEP_FAILURE", ended.getStateChangeReasonCode());
        assertEquals("Shut down as step failed", ended.getStateChangeMessage());
        assertEquals("CANCELLED", service.describeStep(cluster.getId(), cluster.getSteps().get(1).getId()).getState());
        assertEquals(1, runner.jobs.size());
        assertEquals(List.of("STARTING", "PENDING breaks", "PENDING never", "RUNNING breaks", "FAILED breaks",
                "CANCELLED never", "TERMINATED_WITH_ERRORS"), fixture.states());
        JsonNode event = fixture.published.get(fixture.published.size() - 1).path("detail");
        assertEquals("CRITICAL", event.path("severity").asString());
        assertEquals("{\"code\":\"STEP_FAILURE\",\"message\":\"Shut down as step failed\"}",
                event.path("stateChangeReason").asString());
        assertEquals("Amazon EMR Cluster " + cluster.getId() + " (doomed) has terminated with errors at"
                + " 2026-01-01 00:00 UTC with a reason of STEP_FAILURE.", event.path("message").asString());
    }

    @Test
    void aClusterEndedWithErrorsRefusesChangesAndTagChanges() {
        String id = service.runJobFlow(cluster("doomed", true, sparkStep("breaks", "TERMINATE_CLUSTER")), REGION)
                .getId();
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        AwsException modifying = assertThrows(AwsException.class, () -> service.modifyCluster(id, 2));
        AwsException protecting = assertThrows(AwsException.class,
                () -> service.setTerminationProtection(List.of(id), true));
        AwsException tagging = assertThrows(AwsException.class, () -> service.addTags(id, Map.of("team", "data")));

        assertEquals("TERMINATED_WITH_ERRORS", service.describeCluster(id).getState());
        assertEquals(Map.of("ErrorCode", "INVALID_JOB_SHUT_DOWN"), modifying.getExtendedData());
        assertEquals("ValidationException", protecting.getErrorCode());
        assertEquals("Tags cannot be modified on terminated clusters.", tagging.getMessage());
    }

    @Test
    void terminateClusterLeavesAProtectedClusterThatWaitsAfterItsStepsRunning() {
        EmrCluster requested = cluster("protected", true, sparkStep("breaks", "TERMINATE_CLUSTER"),
                sparkStep("next", "CONTINUE"));
        requested.setTerminationProtected(true);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        assertEquals("RUNNING", service.describeCluster(cluster.getId()).getState());
        assertEquals("RUNNING", service.describeStep(cluster.getId(), cluster.getSteps().get(1).getId()).getState());
    }

    @Test
    void terminateClusterEndsAProtectedClusterSetToEndAfterItsSteps() {
        EmrCluster requested = cluster("transient", false, sparkStep("breaks", "TERMINATE_CLUSTER"));
        requested.setTerminationProtected(true);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        assertEquals("TERMINATED_WITH_ERRORS", service.describeCluster(cluster.getId()).getState());
    }

    @Test
    void cancelAndWaitCancelsThePendingStepsAndWaits() {
        EmrCluster cluster = service.runJobFlow(cluster("waits", true,
                sparkStep("breaks", "CANCEL_AND_WAIT"), sparkStep("cancelled", "CONTINUE")), REGION);

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        EmrCluster waiting = service.describeCluster(cluster.getId());
        assertEquals("WAITING", waiting.getState());
        assertEquals("CANCELLED", waiting.getSteps().get(1).getState());
        assertEquals(1, runner.jobs.size());
    }

    @Test
    void cancelAndWaitEndsAClusterSetToEndAfterItsSteps() {
        EmrCluster cluster = service.runJobFlow(cluster("transient", false,
                sparkStep("breaks", "CANCEL_AND_WAIT"), sparkStep("never", "CONTINUE")), REGION);

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        EmrCluster ended = service.describeCluster(cluster.getId());
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("STEP_FAILURE", ended.getStateChangeReasonCode());
        assertEquals("CANCELLED", ended.getSteps().get(1).getState());
    }

    @Test
    void actionOnFailureDoesNotActivateWhileTheConcurrencyLevelIsAboveOne() {
        EmrCluster requested = cluster("parallel", true, sparkStep("breaks", "TERMINATE_CLUSTER"),
                sparkStep("alongside", "CONTINUE"));
        requested.setStepConcurrencyLevel(2);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();

        assertEquals("RUNNING", service.describeCluster(cluster.getId()).getState());
        assertEquals("RUNNING", service.describeStep(cluster.getId(), cluster.getSteps().get(1).getId()).getState());
    }

    @Test
    void aCommandStepRunsItsCommandAndFailsWithItsExitCode() {
        EmrStep copy = sparkStep("copy", "CONTINUE");
        copy.setArgs(List.of("bash", "-c", "aws s3 cp s3://bucket/in/ s3://bucket/out/ --recursive"));
        EmrCluster cluster = service.runJobFlow(cluster("commands", true, copy), REGION);
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);

        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(copy.getArgs(), job.command());
        assertEquals(List.of(), job.application());
        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals("The step's command exited with code 1.", failed.getFailureMessage());
    }

    @Test
    void aScriptRunnerStepRunsItsScriptAsACommand() {
        EmrStep script = sparkStep("script", "CONTINUE");
        script.setJar("s3://us-east-1.elasticmapreduce/libs/script-runner/script-runner.jar");
        script.setArgs(List.of("s3://bucket/scripts/load.sh", "2026-10-26"));
        EmrCluster cluster = service.runJobFlow(cluster("scripts", true, script), REGION);

        fixture.runStepThread();

        List<String> command = runner.jobs.get(0).command();
        assertEquals(List.of("script-runner", "s3://bucket/scripts/load.sh", "2026-10-26"),
                command.subList(3, command.size()));
        assertEquals("COMPLETED", service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId()).getState());
    }

    @Test
    void aClustersCoreAndTaskGroupsAreItsNodesNamedAsListInstancesNamesThem() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("nodes", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("CORE", 2), group("MASTER", 1), group("TASK", 1))));
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        assertEquals(List.of(new ClusterStorage.Node("1-1", "ip-10-1-0-1.ec2.internal", true),
                new ClusterStorage.Node("1-2", "ip-10-1-0-2.ec2.internal", true),
                new ClusterStorage.Node("2-1", "ip-10-2-0-1.ec2.internal", false)), yarn.nodes());
        assertEquals(1, yarn.replication());
    }

    @Test
    void aPrimaryNodeWorksUnlessItsClusterWasCreatedWithCoreNodes() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster withoutCore = cluster("task-only", true, sparkStep("report", "CONTINUE"));
        withoutCore.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("TASK", 1))));
        EmrCluster grown = service.runJobFlow(withoutCore, REGION);
        fixture.runStepThread();
        EmrCluster withCore = cluster("with-core", true, sparkStep("report", "CONTINUE"));
        withCore.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        service.runJobFlow(withCore, REGION);
        fixture.runStepThread();

        service.addInstanceGroups(grown.getId(), List.of(group("CORE", 2)));
        fixture.runStepThread();

        assertTrue(fixture.clusterStorage.yarns.get(0).primaryWorks());
        assertFalse(fixture.clusterStorage.yarns.get(1).primaryWorks());
        // Its DataNode holds the blocks written before, which core nodes added since do not.
        ClusterStorage.Yarn withCoreNodes = fixture.clusterStorage.resizes.get(0);
        assertEquals(List.of(true, true, false), withCoreNodes.nodes().stream().map(ClusterStorage.Node::core).toList());
        assertTrue(withCoreNodes.primaryWorks());
    }

    @Test
    void aFleetsUnitOfCapacityIsOneNode() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("fleets", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceFleets(new ArrayList<>(List.of(fleet("MASTER", 1, 0), fleet("CORE", 1, 1),
                fleet("TASK", 0, 1))));
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(new ClusterStorage.Node("1-1", "ip-10-1-0-1.ec2.internal", true),
                new ClusterStorage.Node("1-2", "ip-10-1-0-2.ec2.internal", true),
                new ClusterStorage.Node("2-1", "ip-10-2-0-1.ec2.internal", false)),
                fixture.clusterStorage.yarns.get(0).nodes());
    }

    @Test
    void aFleetListedBeforeThePrimaryOneIsNamedAsListInstancesNamesIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("core-first", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceFleets(new ArrayList<>(List.of(fleet("CORE", 1, 0), fleet("MASTER", 1, 0),
                fleet("TASK", 0, 1))));
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(new ClusterStorage.Node("1-1", "ip-10-1-0-1.ec2.internal", true),
                new ClusterStorage.Node("2-1", "ip-10-2-0-1.ec2.internal", false)),
                fixture.clusterStorage.yarns.get(0).nodes());
    }

    @Test
    void noMoreNodesRunThanTheSettingAllowsCoreNodesFirst() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("capped", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("TASK", 5), group("CORE", 3))));
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        List<ClusterStorage.Node> nodes = fixture.clusterStorage.yarns.get(0).nodes();
        assertEquals(4, nodes.size());
        assertEquals(List.of(true, true, true, false), nodes.stream().map(ClusterStorage.Node::core).toList());
    }

    @Test
    void itsHdfsKeepsTheCopiesEmrKeepsForTheCoreNodesItWasCreatedWith() {
        assertEquals(1, replicationOf(3, null));
        assertEquals(2, replicationOf(4, null));
        assertEquals(3, replicationOf(10, null));
        // Never more than the nodes that hold them.
        assertEquals(2, replicationOf(2, "3"));
        // "To overwrite the default value, use the hdfs-site classification."
        assertEquals(3, replicationOf(3, "3"));
        // One it cannot use keeps EMR's default, which its log says.
        assertEquals(1, replicationOf(2, "not-a-number"));
        assertEquals(2, replicationOf(4, "0"));
        assertEquals(2, replicationOf(4, "-1"));
    }

    private int replicationOf(int coreNodes, String configured) {
        EmrServiceFixture own = EmrServiceFixture.docker(runner, null);
        own.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("copies", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", coreNodes))));
        if (configured != null) {
            requested.setConfigurations("[{\"Classification\":\"hdfs-site\",\"Properties\":"
                    + "{\"dfs.replication\":\"" + configured + "\"}}]");
        }
        own.service.runJobFlow(requested, REGION);
        own.runStepThread();
        return own.clusterStorage.yarns.get(0).replication();
    }

    @Test
    void itsCoreNodesAreNotShrunkBelowTheCopiesItsHdfsKeeps() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("floor", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 4))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        String core = cluster.getInstanceGroups().get(1).getId();

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(core, 1, null)));
        fixture.runStepThread();

        assertEquals(2, fixture.clusterStorage.resizes.get(0).nodes().size());
        assertEquals(2, fixture.clusterStorage.resizes.get(0).replication());
    }

    // A running cluster of a primary node, a core node and {@code tasks} task nodes, which its first step has started.
    private EmrCluster runningWithTasks(String name, int tasks) {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster(name, true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1),
                group("TASK", tasks))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        return cluster;
    }

    @Test
    void aResizeReachesTheNodesOnceAStepHasStartedThem() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("resize", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        String task = cluster.getInstanceGroups().get(2).getId();

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 3, null)));
        fixture.runStepThread();
        assertEquals(4, fixture.clusterStorage.resizes.get(0).nodes().size());

        EmrInstanceGroup added = group("TASK", 1);
        service.addInstanceGroups(cluster.getId(), List.of(added));
        fixture.runStepThread();
        assertEquals(4, fixture.clusterStorage.resizes.get(1).nodes().size());
        assertEquals(new ClusterStorage.Node("2-3", "ip-10-2-0-3.ec2.internal", false),
                fixture.clusterStorage.resizes.get(1).nodes().get(3));
    }

    @Test
    void aResizeOfAFleetReachesItsNodesToo() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("fleet-resize", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceFleets(new ArrayList<>(List.of(fleet("MASTER", 1, 0), fleet("CORE", 1, 0))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        String core = cluster.getInstanceFleets().get(1).getId();

        service.modifyInstanceFleet(cluster.getId(), core, 2, null);
        fixture.runStepThread();
        assertEquals(2, fixture.clusterStorage.resizes.get(0).nodes().size());

        service.addInstanceFleet(cluster.getId(), fleet("TASK", 1, 0));
        fixture.runStepThread();
        assertEquals(3, fixture.clusterStorage.resizes.get(1).nodes().size());
    }

    /**
     * "When you make a change to the number of nodes, the Status of the instance group updates. When the change you
     * requested is complete, the Status is Running": RESIZING, its instances as they were, until its nodes have
     * followed, with the guide's events of the resize started and done.
     */
    @Test
    void aResizedGroupIsResizingUntilItsNodesHaveFollowed() {
        EmrCluster cluster = runningWithTasks("resizing", 1);
        String task = cluster.getInstanceGroups().get(2).getId();

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 3, null)));

        EmrInstanceGroup resizing = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RESIZING", resizing.getState());
        assertEquals(3, resizing.getRequestedInstanceCount());
        assertEquals(1, resizing.getRunningInstanceCount());
        JsonNode started = fixture.published.getLast();
        assertEquals("EMR Instance Group State Change", started.path("detail-type").asString());
        assertEquals("RESIZING", started.path("detail").path("state").asString());
        assertEquals(task, started.path("detail").path("instanceGroupId").asString());
        assertTrue(started.path("detail").path("message").asString().endsWith(
                "It is resizing from an instance count of 1 to 3."), started.toString());

        fixture.runStepThread();

        EmrInstanceGroup resized = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(3, resized.getRunningInstanceCount());
        JsonNode done = fixture.published.getLast();
        assertEquals("EMR Instance Group State Change", done.path("detail-type").asString());
        assertEquals("RUNNING", done.path("detail").path("state").asString());
        assertEquals(3, done.path("detail").path("runningInstanceCount").asInt());
        assertTrue(done.path("detail").path("message").asString().contains(
                "is complete. It now has an instance count of 3."), done.toString());
    }

    /**
     * A rule's resize holds the group's rules back while its nodes follow it, however long that takes, and its CoolDown
     * counts from when it ends, as the API Reference has it, "after a scaling activity completes".
     */
    @Test
    void aRulesResizeHoldsTheGroupsRulesBackWhileUnderWayAndItsCoolDownCountsFromItsEnd() {
        EmrCluster cluster = runningWithTasks("rule-cool-down", 1);
        String id = cluster.getId();
        String task = cluster.getInstanceGroups().get(2).getId();

        assertTrue(service.resizeForRule(id, task, 2, 30, REGION));
        fixture.clock.advance(Duration.ofSeconds(45));
        boolean underWay = service.resizeForRule(id, task, 3, 0, REGION);
        fixture.runStepThread();
        fixture.clock.advance(Duration.ofSeconds(29));
        boolean coolingDown = service.resizeForRule(id, task, 3, 0, REGION);
        fixture.clock.advance(Duration.ofSeconds(1));
        boolean due = service.resizeForRule(id, task, 3, 0, REGION);

        assertFalse(underWay);
        assertFalse(coolingDown);
        assertTrue(due);
        assertEquals(3, service.describeCluster(id).getInstanceGroups().get(2).getRequestedInstanceCount());
    }

    /**
     * A resize asked with ModifyInstanceGroups before a rule's has ended takes it over, Floci's reading: the rules are
     * not held back while it is under way, and the rule's CoolDown does not start as it ends.
     */
    @Test
    void aResizeThatTakesARulesOverHoldsNoRuleBackNorStartsItsCoolDown() {
        EmrCluster cluster = runningWithTasks("taken-over", 1);
        String id = cluster.getId();
        String task = cluster.getInstanceGroups().get(2).getId();
        EmrCluster other = runningWithTasks("taken-over-later", 1);
        String otherId = other.getId();
        String otherTask = other.getInstanceGroups().get(2).getId();

        assertTrue(service.resizeForRule(id, task, 2, 60, REGION));
        service.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(task, 3, null)));
        boolean whileUnderWay = service.resizeForRule(id, task, 4, 0, REGION);
        assertTrue(service.resizeForRule(otherId, otherTask, 2, 60, REGION));
        service.modifyInstanceGroups(otherId, REGION,
                List.of(new EmrService.InstanceGroupModification(otherTask, 3, null)));
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        String ended = service.describeCluster(otherId).getInstanceGroups().get(2).getState();
        boolean afterItEnded = service.resizeForRule(otherId, otherTask, 4, 0, REGION);

        assertTrue(whileUnderWay);
        assertEquals("RUNNING", ended);
        assertTrue(afterItEnded);
    }

    /**
     * A shrink is complete once the nodes it no longer wants have gone, as their instances are terminated then: the
     * group resizes on with its instances as they were while they are decommissioned.
     */
    @Test
    void aShrunkGroupIsResizingUntilTheNodesItNoLongerWantsHaveGone() {
        EmrCluster cluster = runningWithTasks("shrinking", 3);
        String task = cluster.getInstanceGroups().get(2).getId();
        List<String> whileLeaving = new ArrayList<>();
        fixture.clusterStorage.whileNodesLeave = () -> {
            EmrInstanceGroup leaving = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
            whileLeaving.add(leaving.getState() + " " + leaving.getRunningInstanceCount());
        };
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 1, null)));

        fixture.runStepThread();

        assertEquals(List.of("RESIZING 3"), whileLeaving);
        EmrInstanceGroup shrunk = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", shrunk.getState());
        assertEquals(1, shrunk.getRunningInstanceCount());
    }

    /** One resized again before its nodes followed resizes on until they have followed the last resize. */
    @Test
    void aGroupResizedAgainResizesOnUntilItsNodesHaveFollowedTheLastResize() {
        EmrCluster cluster = runningWithTasks("resized-again", 1);
        String task = cluster.getInstanceGroups().get(2).getId();
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 3, null)));
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 2, null)));

        fixture.runStepThread();
        assertEquals("RESIZING", service.describeCluster(cluster.getId()).getInstanceGroups().get(2).getState());
        fixture.runStepThread();

        EmrInstanceGroup resized = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(2, resized.getRunningInstanceCount());
        assertEquals(List.of("RESIZING", "RUNNING"), fixture.groupStates());
    }

    /**
     * A group resizing stays so as its cluster goes from waiting to running a step and back, and its resize ends once
     * its nodes have followed.
     */
    @Test
    void aGroupResizingStaysSoAsItsClusterRunsAStepAndWaitsAgain() {
        EmrCluster cluster = runningWithTasks("busy", 1);
        String task = cluster.getInstanceGroups().get(2).getId();
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 3, null)));

        service.addJobFlowSteps(cluster.getId(), List.of(sparkStep("more", "CONTINUE")));
        EmrCluster running = service.describeCluster(cluster.getId());
        assertEquals("RUNNING", running.getState());
        assertEquals("RESIZING", running.getInstanceGroups().get(2).getState());
        assertEquals(1, running.getInstanceGroups().get(2).getRunningInstanceCount());
        fixture.runLastStepThread();
        EmrCluster waiting = service.describeCluster(cluster.getId());
        assertEquals("WAITING", waiting.getState());
        assertEquals("RESIZING", waiting.getInstanceGroups().get(2).getState());

        fixture.runStepThread();

        EmrInstanceGroup resized = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(3, resized.getRunningInstanceCount());
        assertEquals(List.of("RESIZING", "RUNNING"), fixture.groupStates());
    }

    /**
     * Asked back for the size of an earlier resize whose nodes have not yet followed, a group resizes on until the
     * last resize's have: the earlier one may have brought them to the size asked in between.
     */
    @Test
    void aGroupAskedBackForAnEarlierSizeResizesOnUntilTheLastResizesNodesHaveFollowed() {
        EmrCluster cluster = runningWithTasks("back-again", 1);
        String task = cluster.getInstanceGroups().get(2).getId();
        for (int count : List.of(3, 2, 3)) {
            service.modifyInstanceGroups(cluster.getId(), REGION,
                    List.of(new EmrService.InstanceGroupModification(task, count, null)));
        }

        fixture.runStepThread();
        fixture.runStepThread();
        assertEquals("RESIZING", service.describeCluster(cluster.getId()).getInstanceGroups().get(2).getState());
        fixture.runStepThread();

        EmrInstanceGroup resized = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(3, resized.getRunningInstanceCount());
    }

    /**
     * A resize whose nodes Docker would not bring to its sizes stays RESIZING and is tried again, as EMR goes on until
     * "Your clusters will start or finish resizing as soon as Amazon EC2 capacity becomes available."
     */
    @Test
    void aResizeWhoseNodesCouldNotFollowItIsTriedAgain() {
        EmrCluster cluster = runningWithTasks("refused", 1);
        String task = cluster.getInstanceGroups().get(2).getId();
        fixture.clusterStorage.resizesRefused = 1;
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 3, null)));

        fixture.runStepThread();
        assertEquals("RESIZING", service.describeCluster(cluster.getId()).getInstanceGroups().get(2).getState());
        fixture.pass(Duration.ofSeconds(30));
        fixture.runStepThread();

        EmrInstanceGroup resized = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(3, resized.getRunningInstanceCount());
        assertEquals(List.of("RESIZING", "RUNNING"), fixture.groupStates());
    }

    /** Of resizes whose nodes could not follow them, only the last asked is tried again, for the sizes asked last. */
    @Test
    void onlyTheLastOfTheResizesWhoseNodesCouldNotFollowIsTriedAgain() {
        EmrCluster cluster = runningWithTasks("refused-twice", 1);
        String task = cluster.getInstanceGroups().get(2).getId();
        fixture.clusterStorage.resizesRefused = 2;
        for (int count : List.of(3, 2)) {
            service.modifyInstanceGroups(cluster.getId(), REGION,
                    List.of(new EmrService.InstanceGroupModification(task, count, null)));
        }
        fixture.runStepThread();
        fixture.runStepThread();

        fixture.pass(Duration.ofSeconds(30));

        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        EmrInstanceGroup resized = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(2, resized.getRunningInstanceCount());
    }

    /**
     * An instance a shrink is already removing, one of the group's last, ended while it leaves goes at once, but the
     * group still asks for as many instances, as before.
     */
    @Test
    void anInstanceEndedWhileAShrinkRemovesItLeavesTheGroupTheSizeAsked() {
        EmrCluster cluster = runningWithTasks("ending-leaving", 3);
        String task = cluster.getInstanceGroups().get(2).getId();
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 1, null)));

        // The task group's third instance, after the primary's and the core's.
        service.modifyInstanceGroups(cluster.getId(), REGION, List.of(new EmrService.InstanceGroupModification(task,
                null, null, null, List.of(EmrService.ec2InstanceId(5)))));
        EmrInstanceGroup leaving = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals(1, leaving.getRequestedInstanceCount());
        assertEquals(2, leaving.getRunningInstanceCount());
        fixture.runStepThread();
        fixture.runStepThread();

        EmrInstanceGroup shrunk = service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", shrunk.getState());
        assertEquals(1, shrunk.getRunningInstanceCount());
        assertEquals(List.of(3), shrunk.getTerminatedOrdinals());
    }

    /**
     * A resize whose nodes the earlier process had not brought to its sizes is taken up again when Floci comes back,
     * in the docker mode by its nodes, in the immediate mode, where none follow, at once.
     */
    @Test
    void aResizeARestartLeftUnfinishedIsTakenUpAgain() {
        EmrCluster cluster = runningWithTasks("restarted", 1);
        String task = cluster.getInstanceGroups().get(2).getId();
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 3, null)));
        int resizesBefore = fixture.clusterStorage.resizes.size();

        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ZERO);
        assertEquals("RESIZING", restarted.service.describeCluster(cluster.getId()).getInstanceGroups().get(2)
                .getState());
        restarted.runStepThread();

        assertEquals(resizesBefore + 1, fixture.clusterStorage.resizes.size());
        EmrInstanceGroup resized = restarted.service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(3, resized.getRunningInstanceCount());
        assertEquals("RUNNING", restarted.published.getLast().path("detail").path("state").asString());

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 1, null)));
        EmrServiceFixture immediate = fixture.restartImmediate();
        immediate.pass(Duration.ZERO);
        assertEquals("RUNNING", immediate.service.describeCluster(cluster.getId()).getInstanceGroups().get(2)
                .getState());
        assertEquals(1, immediate.service.describeCluster(cluster.getId()).getInstanceGroups().get(2)
                .getRunningInstanceCount());
    }

    /**
     * A resize asked just before a restart, which had not yet made its group RESIZING, is taken up as one the restart
     * left unfinished.
     */
    @Test
    void aResizeARestartCutOffBeforeItStartedIsTakenUp() {
        EmrCluster cluster = runningWithTasks("cut-off", 1);
        AccountAwareStorageBackend<EmrCluster> clusters = fixture.storage.create("emr", "emr-clusters.json",
                new TypeReference<Map<String, EmrCluster>>() {});
        EmrCluster stored = clusters.get(cluster.getId()).orElseThrow();
        stored.getInstanceGroups().get(2).setRequestedInstanceCount(3);
        clusters.put(cluster.getId(), stored);

        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ZERO);
        assertEquals("RESIZING", restarted.service.describeCluster(cluster.getId()).getInstanceGroups().get(2)
                .getState());
        restarted.runStepThread();

        EmrInstanceGroup resized = restarted.service.describeCluster(cluster.getId()).getInstanceGroups().get(2);
        assertEquals("RUNNING", resized.getState());
        assertEquals(3, resized.getRunningInstanceCount());
        assertEquals(List.of("RESIZING", "RUNNING"), restarted.groupStates());
    }

    /** An instance fleet resizes as a group does, its capacity provisioned once its nodes have followed. */
    @Test
    void aResizedFleetIsResizingUntilItsNodesHaveFollowed() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("fleet-resizing", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceFleets(new ArrayList<>(List.of(fleet("MASTER", 1, 0), fleet("CORE", 1, 0))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        String core = cluster.getInstanceFleets().get(1).getId();

        service.modifyInstanceFleet(cluster.getId(), core, 2, null);

        EmrInstanceFleet resizing = service.describeCluster(cluster.getId()).getInstanceFleets().get(1);
        assertEquals("RESIZING", resizing.getState());
        assertEquals(2, resizing.getTargetOnDemandCapacity());
        assertEquals(1, resizing.getProvisionedOnDemandCapacity());
        JsonNode started = fixture.published.getLast();
        assertEquals("EMR Instance Fleet State Change", started.path("detail-type").asString());
        assertTrue(started.path("detail").path("message").asString().endsWith("The instance fleet is resizing from an "
                + "On-Demand capacity of 1 to a target of 2, and from a Spot capacity of 0 to a target of 0."),
                started.toString());

        fixture.runStepThread();

        EmrInstanceFleet resized = service.describeCluster(cluster.getId()).getInstanceFleets().get(1);
        assertEquals("RUNNING", resized.getState());
        assertEquals(2, resized.getProvisionedOnDemandCapacity());
        JsonNode done = fixture.published.getLast();
        assertEquals("RUNNING", done.path("detail").path("state").asString());
        assertTrue(done.path("detail").path("message").asString().endsWith("The instance fleet now has On-Demand "
                + "capacity of 2 and Spot capacity of 0. Target On-Demand capacity was 2 and target Spot capacity "
                + "was 0."), done.toString());
    }

    @Test
    void aResizeBeforeAStepHasStartedTheNodesIsLeftToThatStep() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("early", true);
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String core = cluster.getInstanceGroups().get(1).getId();

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(core, 2, null)));

        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(List.of(), fixture.clusterStorage.resizes);
    }

    @Test
    void aStepQueuedBeforeAResizeStartsTheNodesItAsksForByThen() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("queued", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String core = cluster.getInstanceGroups().get(1).getId();

        // The step's thread has not run yet.
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(core, 3, null)));
        fixture.runStepThread();

        assertEquals(3, fixture.clusterStorage.yarns.get(0).nodes().size());
    }

    @Test
    void aClusterThatDoesNotRunYarnFollowsNoResize() {
        fixture.clusterStorage.ownNetwork = false;
        EmrCluster requested = cluster("no-yarn", true, sparkStep("report", "CONTINUE"));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("TASK", 1))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        String task = cluster.getInstanceGroups().get(1).getId();

        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 2, null)));

        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(List.of(), fixture.clusterStorage.resizes);
    }

    @Test
    void aStepStartsItsClustersHdfsOnItsPrimaryNodeFromTheReleasesHiveImage() {
        EmrCluster requested = cluster("hdfs", true, sparkStep("report", "CONTINUE"), sparkStep("next", "CONTINUE"));
        // ListInstances lists the core group's two instances before the master's, which it numbers first.
        requested.setInstanceGroups(new ArrayList<>(List.of(group("CORE", 2), group("MASTER", 1))));
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();
        // The core group grows, which leaves the primary node as it is, and its HDFS's name with it.
        String core = cluster.getInstanceGroups().get(0).getId();
        service.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(core, 3, null)));
        fixture.pass(Duration.ofMinutes(5));
        assertEquals(3, service.listInstanceGroups(cluster.getId()).get(0).getRunningInstanceCount());
        fixture.runStepThread();

        // A cluster without Hive runs no metastore service.
        List<String> started = Arrays.asList(cluster.getId(), "ip-10-0-0-1.ec2.internal",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", null, "false", null);
        assertEquals(List.of(started, started), fixture.clusterStorage.hdfs);
        assertEquals(new SparkJobRunner.Storage(cluster.getId() + "-home", cluster.getId() + "-mnt")
                .withHdfs("ip-10-0-0-1.ec2.internal", EmrServiceFixture.RecordingStorage.HDFS_ADDRESS,
                        EmrServiceFixture.RecordingStorage.HDFS_NETWORK), runner.jobs.get(0).storage());
    }

    @Test
    void aClusterOnANetworkOfItsOwnRunsYarnOnItsPrimaryNodeInTheImageItsStepsRunIn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster cluster = service.runJobFlow(cluster("yarn", true, sparkStep("report", "CONTINUE")), REGION);

        fixture.runStepThread();

        // Its release's image with Hadoop's services, as it has no Hive, made on the step's thread: its steps and its
        // primary node's HDFS and YARN run in it, the NodeManager offering what Floci gives it.
        assertEquals(List.of(List.of("emr-7.5.0", "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", "false", "false")), fixture.releaseImages.asked);
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, fixture.clusterStorage.hdfs.get(0).get(2));
        assertEquals(List.of(new ClusterStorage.Yarn(4096, 4)), fixture.clusterStorage.yarns);
        assertEquals(hdfsStorage(cluster).withYarn("ip-10-0-0-1.ec2.internal",
                EmrServiceFixture.RecordingStorage.FLOCI_ON_NETWORK), job.storage());
    }

    @Test
    void aStepOnYarnPutsItsClustersContainerLogsInItsLogUriBeforeItEnds() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("yarn", true, sparkStep("report", "CONTINUE"));
        requested.setLogUri("s3://logs/emr/");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(List.of(cluster.getId(), "s3://logs/emr/" + cluster.getId() + "/containers/")),
                fixture.clusterStorage.containerLogs);
    }

    @Test
    void aStepThatCouldNotStartPutsNoContainerLogs() {
        fixture.clusterStorage.ownNetwork = true;
        fixture.clusterStorage.hdfsFailure = new IllegalStateException("The HDFS did not start");
        EmrCluster requested = cluster("yarn", true, sparkStep("report", "CONTINUE"));
        requested.setLogUri("s3://logs/emr/");
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(), fixture.clusterStorage.containerLogs);
    }

    @Test
    void aClusterWithoutALogUriOrWithoutYarnPutsNoContainerLogs() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster noLogUri = cluster("yarn", true, sparkStep("report", "CONTINUE"));
        noLogUri.setLogUri(null);
        service.runJobFlow(noLogUri, REGION);
        fixture.runStepThread();
        fixture.clusterStorage.ownNetwork = false;
        EmrCluster noYarn = cluster("local", true, sparkStep("report", "CONTINUE"));
        noYarn.setLogUri("s3://logs/emr/");
        service.runJobFlow(noYarn, REGION);
        fixture.runStepThread();

        assertEquals(List.of(), fixture.clusterStorage.containerLogs);
    }

    @Test
    void aClusterBootstrappedOnYarnRunsItsStepsThereFromTheImageItsBootstrapLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrapping.service.runJobFlow(bootstrapped(cluster("on-yarn", true, sparkStep("report", "CONTINUE"))), REGION);

        bootstrapping.runStepThread();
        bootstrapping.runStepThread();

        assertEquals(1, bootstrapping.clusterStorage.yarns.size());
        assertEquals(runner.jobs.get(0).imageTemplate(), bootstrapping.clusterStorage.hdfs.get(0).get(2));
        assertEquals("ip-10-0-0-1.ec2.internal", runner.jobs.get(0).storage().resourceManager());
    }

    @Test
    void aClusterBootstrappedByAnEarlierFlociKeepsToLocalModeAndItsHdfsToTheHiveImage() {
        // As an earlier Floci left it: a bootstrap image with no YARN in it.
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = false;
        EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("from-before", true)), REGION);
        bootstrapping.runStepThread();
        bootstrapping.clusterStorage.ownNetwork = true;

        bootstrapping.service.addJobFlowSteps(cluster.getId(), List.of(sparkStep("report", "CONTINUE")));
        bootstrapping.runStepThread();

        assertEquals(List.of(), bootstrapping.clusterStorage.yarns);
        assertEquals("public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest",
                bootstrapping.clusterStorage.hdfs.get(0).get(2));
        assertEquals(null, runner.jobs.get(0).storage().resourceManager());
    }

    @Test
    void aSparkStepOnAClusterThatRunsYarnKeepsItsOwnMasterAndDeployMode() {
        fixture.clusterStorage.ownNetwork = true;
        EmrStep step = sparkStep("report", "CONTINUE");
        step.setArgs(new ArrayList<>(List.of("spark-submit", "--master", "yarn", "--deploy-mode", "cluster", REPORT)));
        service.runJobFlow(cluster("yarn", true, step), REGION);

        fixture.runStepThread();

        // As EMR's spark-submit takes them: a cluster-mode driver runs on the cluster's YARN.
        assertEquals(List.of("--master", "yarn", "--deploy-mode", "cluster", REPORT), runner.jobs.get(0).application());
    }

    @Test
    void aStepReadsItsPrimaryNodesInstanceMetadataAtAnAddressItsClusterGivesIt() {
        fixture.clusterStorage.metadata = true;
        EmrCluster requested = cluster("metadata", true, sparkStep("report", "CONTINUE"));
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        EmrInstanceGroup primaryGroup = new EmrInstanceGroup();
        primaryGroup.setInstanceGroupType("MASTER");
        primaryGroup.setInstanceType("m5.xlarge");
        primaryGroup.setRequestedInstanceCount(1);
        requested.setInstanceGroups(new ArrayList<>(List.of(primaryGroup)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The relay runs in the step's image, and the step's container is given an address on the cluster's network.
        assertEquals(List.of(List.of(cluster.getId(), "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest")),
                fixture.clusterStorage.relays);
        assertEquals("169.254.0.1", runner.jobs.get(0).storage().metadataAddress());
        // Answered as the primary node, as ListInstances and DescribeCluster give it.
        Instance primary = fixture.clusterStorage.given.get(0);
        assertEquals("i-00000000000000001", primary.getInstanceId());
        assertEquals("m5.xlarge", primary.getInstanceType());
        assertEquals("10.0.0.1", primary.getPrivateIpAddress());
        assertEquals("ip-10-0-0-1.ec2.internal", primary.getPrivateDnsName());
        assertEquals("us-east-1a", primary.getPlacement().getAvailabilityZone());
        assertEquals("arn:aws:iam::000000000000:instance-profile/EMR_EC2_DefaultRole",
                primary.getIamInstanceProfileArn());
        // Released once the step ended, and its nodes known as the cluster numbers them.
        assertEquals(List.of("169.254.0.1"), fixture.clusterStorage.released);
        assertEquals("i-00000000000000001",
                fixture.clusterStorage.identities.get(cluster.getId()).apply("0-1").getInstanceId());
    }

    @Test
    @ResourceLock(ParallelLocks.PORTS)
    void nodeIdentityDocumentKeepsTheClusterCreationTime() throws Exception {
        EmrCluster requested = cluster("identity", true);
        requested.setInstanceGroups(List.of(group("MASTER", 1)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.clock.advance(Duration.ofHours(1));

        Instance primary = service.nodeInstance(service.describeCluster(cluster.getId()), ACCOUNT, 0, 1);
        JsonObject document = Ec2MetadataTestFixture.readIdentityDocument(primary);

        assertEquals(primary.getInstanceId(), document.getString("instanceId"));
        assertEquals(cluster.getCreationDateTime().truncatedTo(ChronoUnit.SECONDS).toString(),
                document.getString("pendingTime"));
    }

    @Test
    void aStepOnAClusterWithoutARelayHasNoMetadataAddress() {
        service.runJobFlow(cluster("no-metadata", true, sparkStep("report", "CONTINUE")), REGION);

        fixture.runStepThread();

        assertNull(runner.jobs.get(0).storage().metadataAddress());
        assertEquals(List.of(), fixture.clusterStorage.given);
    }

    @Test
    void aNodeIsAnInstanceOfItsClustersAccountWithThePublicNameListInstancesGivesIt() {
        EmrCluster requested = cluster("other-account", true);
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        Instance primary = service.nodeInstance(cluster, "111111111111", 0, 1);

        // Its owner is its cluster's account, which its identity document and its credentials name.
        assertEquals("111111111111", primary.getOwnerId());
        assertEquals("arn:aws:iam::111111111111:instance-profile/EMR_EC2_DefaultRole",
                primary.getIamInstanceProfileArn());
        assertEquals("ec2-203-0-113-1.compute-1.amazonaws.com", primary.getPublicDnsName());
    }

    @Test
    void theNodesOfAClusterWhoseSecurityConfigurationAllowsOnlyImdsV2RefuseImdsV1AsItWasCreated() {
        service.createSecurityConfiguration("imds-v2", "{\"InstanceMetadataServiceConfiguration\": "
                + "{\"MinimumInstanceMetadataServiceVersion\": 2, \"HttpPutResponseHopLimit\": 2}}", REGION);
        service.createSecurityConfiguration("imds-v1", "{\"InstanceMetadataServiceConfiguration\": "
                + "{\"MinimumInstanceMetadataServiceVersion\": 1}}", REGION);
        EmrCluster requested = cluster("imds-v2", true);
        requested.setSecurityConfiguration("imds-v2");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster v2 = service.runJobFlow(requested, REGION);
        EmrCluster v1 = cluster("imds-v1", true);
        v1.setSecurityConfiguration("imds-v1");
        v1 = service.runJobFlow(v1, REGION);
        EmrCluster none = service.runJobFlow(cluster("imds-none", true), REGION);
        // What the cluster was created with holds, whatever later becomes of the configuration's name.
        service.deleteSecurityConfiguration("imds-v2", REGION);
        service.createSecurityConfiguration("imds-v2", "{}", REGION);

        // Its primary and core nodes' metadata refuse a read without a token; the others', with IMDSv1, take one.
        assertEquals("required", service.nodeInstance(v2, ACCOUNT, 0, 1).effectiveMetadataOptions().getHttpTokens());
        assertEquals("required", service.nodeInstance(v2, ACCOUNT, 1, 1).effectiveMetadataOptions().getHttpTokens());
        assertEquals("optional", service.nodeInstance(v1, ACCOUNT, 0, 1).effectiveMetadataOptions().getHttpTokens());
        assertEquals("optional",
                service.nodeInstance(none, ACCOUNT, 0, 1).effectiveMetadataOptions().getHttpTokens());
    }

    @Test
    void aClustersHdfsEncryptsWhatItsBlocksCarryAsItsSecurityConfigurationsLocalDiskEncryptionSaidAsItWasCreated() {
        fixture.clusterStorage.ownNetwork = true;
        service.createSecurityConfiguration("local-disk", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": false, "EnableAtRestEncryption": true,
                  "AtRestEncryptionConfiguration": {"LocalDiskEncryptionConfiguration": {
                    "EncryptionKeyProviderType": "AwsKms",
                    "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/disks"}}}}""", REGION);
        service.createSecurityConfiguration("s3-only", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": false, "EnableAtRestEncryption": true,
                  "AtRestEncryptionConfiguration": {"S3EncryptionConfiguration": {"EncryptionMode": "SSE-S3"}}}}""",
                REGION);
        service.createSecurityConfiguration("local-disk-off", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": false, "EnableAtRestEncryption": false,
                  "AtRestEncryptionConfiguration": {"LocalDiskEncryptionConfiguration": {
                    "EncryptionKeyProviderType": "AwsKms",
                    "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/disks"}}}}""", REGION);
        EmrCluster requested = cluster("encrypted", true, sparkStep("first", "CONTINUE"));
        requested.setSecurityConfiguration("local-disk");
        // A setting its own Configurations name takes the place of the security configuration's; the rest of its own
        // hdfs-site does not reach the daemons.
        requested.setConfigurations("[{\"Classification\": \"hdfs-site\", \"Properties\": "
                + "{\"dfs.encrypt.data.transfer.cipher.key.bitlength\": \"128\", "
                + "\"dfs.namenode.handler.count\": \"20\"}}]");
        service.runJobFlow(requested, REGION);
        // What it was created with holds, whatever later becomes of the configuration's name.
        service.deleteSecurityConfiguration("local-disk", REGION);
        service.createSecurityConfiguration("local-disk", "{}", REGION);
        fixture.runLastStepThread();
        for (String other : List.of("s3-only", "local-disk-off")) {
            EmrCluster plain = cluster(other, true, sparkStep(other, "CONTINUE"));
            plain.setSecurityConfiguration(other);
            service.runJobFlow(plain, REGION);
            fixture.runLastStepThread();
        }

        // Its NameNode and DataNodes encrypt the blocks they carry, with AES and the cluster's own key length, and give
        // their clients block access tokens, without which they could not.
        Map<String, String> encrypting = new LinkedHashMap<>(EmrService.HDFS_TRANSFER_ENCRYPTION);
        encrypting.put("dfs.encrypt.data.transfer.cipher.key.bitlength", "128");
        assertEquals(encrypting, fixture.clusterStorage.yarns.get(0).hdfsSite());
        assertEquals(Map.of("dfs.encrypt.data.transfer", "true",
                "dfs.encrypt.data.transfer.cipher.suites", "AES/CTR/NoPadding",
                "dfs.encrypt.data.transfer.cipher.key.bitlength", "256", "dfs.block.access.token.enable", "true"),
                EmrService.HDFS_TRANSFER_ENCRYPTION);
        // Encryption at rest of S3 alone, or local disk encryption with encryption at rest off, gives HDFS none.
        assertEquals(Map.of(), fixture.clusterStorage.yarns.get(1).hdfsSite());
        assertEquals(Map.of(), fixture.clusterStorage.yarns.get(2).hdfsSite());
        assertEquals(3, fixture.clusterStorage.yarns.size());
    }

    @Test
    void eachNodeOfAClustersHdfsTakesTheEncryptionSettingsItsOwnGroupsConfigurationsGiveIt() {
        fixture.clusterStorage.ownNetwork = true;
        service.createSecurityConfiguration("local-disk", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": false, "EnableAtRestEncryption": true,
                  "AtRestEncryptionConfiguration": {"LocalDiskEncryptionConfiguration": {
                    "EncryptionKeyProviderType": "AwsKms",
                    "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/disks"}}}}""", REGION);
        EmrCluster requested = cluster("groups", true, sparkStep("first", "CONTINUE"));
        requested.setSecurityConfiguration("local-disk");
        requested.setConfigurations("""
                [{"Classification": "hdfs-site", "Properties": {
                  "dfs.encrypt.data.transfer.cipher.key.bitlength": "128"}}]""");
        EmrInstanceGroup master = group("MASTER", 1);
        master.setConfigurations("""
                [{"Classification": "hdfs-site", "Properties": {
                  "dfs.encrypt.data.transfer.cipher.key.bitlength": "192"}}]""");
        EmrInstanceGroup core = group("CORE", 1);
        core.setConfigurations("""
                [{"Classification": "hdfs-site", "Properties": {
                  "dfs.encrypt.data.transfer.cipher.key.bitlength": "256", "dfs.namenode.handler.count": "20"}}]""");
        // Settings other than the primary node's, but its hdfs-site as the primary node's.
        EmrInstanceGroup task = group("TASK", 1);
        task.setConfigurations("""
                [{"Classification": "hdfs-site", "Properties": {
                  "dfs.encrypt.data.transfer.cipher.key.bitlength": "192"}},
                 {"Classification": "spark-defaults", "Properties": {"spark.executor.cores": "2"}}]""");
        requested.setInstanceGroups(new ArrayList<>(List.of(master, core, task)));
        service.runJobFlow(requested, REGION);
        fixture.runLastStepThread();

        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        // The primary node's daemons, and so its steps, with its master group's.
        assertEquals("192", yarn.hdfsSite().get("dfs.encrypt.data.transfer.cipher.key.bitlength"));
        ClusterStorage.Node coreNode = yarn.nodes().stream().filter(ClusterStorage.Node::core).findFirst()
                .orElseThrow();
        assertEquals(EmrService.HDFS_TRANSFER_ENCRYPTION, coreNode.hdfsSite());
        ClusterStorage.Node taskNode = yarn.nodes().stream().filter(node -> !node.core()).findFirst().orElseThrow();
        assertNull(taskNode.hdfsSite());
    }

    @Test
    void aClustersMapReduceShuffleTakesTlsWithThePemCertificatesItsSecurityConfigurationNamedAsItWasCreated() {
        fixture.clusterStorage.ownNetwork = true;
        String inTransit = """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                  "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                    "CertificateProviderType": "%s", "S3Object": "arn:aws:s3:::certificates/artifacts/certs.zip"}}}}""";
        service.createSecurityConfiguration("pem", inTransit.formatted("PEM"), REGION);
        service.createSecurityConfiguration("custom", inTransit.formatted("Custom"), REGION);
        EmrCluster requested = cluster("pem", true, sparkStep("first", "CONTINUE"));
        requested.setSecurityConfiguration("pem");
        requested.setConfigurations("""
                [{"Classification": "hadoop-ssl-server", "Properties": {
                  "ssl.server.exclude.cipher.list": "TLS_RSA_WITH_AES_128_CBC_SHA"}},
                 {"Classification": "hadoop-ssl-client", "Properties": {
                  "ssl.client.truststore.reload.interval": "5000"}}]""");
        // A group whose own mapred-site turns its NodeManagers' shuffle TLS off, and whose own hadoop-ssl-server
        // excludes another cipher.
        EmrInstanceGroup core = group("CORE", 1);
        core.setConfigurations("""
                [{"Classification": "mapred-site", "Properties": {"mapreduce.shuffle.ssl.enabled": "false"}},
                 {"Classification": "hadoop-ssl-server", "Properties": {
                  "ssl.server.exclude.cipher.list": "TLS_RSA_WITH_AES_256_CBC_SHA"}}]""");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), core)));
        EmrCluster pem = service.runJobFlow(requested, REGION);
        // What it was created with holds, whatever later becomes of the configuration's name.
        service.deleteSecurityConfiguration("pem", REGION);
        service.createSecurityConfiguration("pem", "{}", REGION);
        fixture.runLastStepThread();
        EmrCluster custom = cluster("custom", true, sparkStep("custom", "CONTINUE"));
        custom.setSecurityConfiguration("custom");
        service.runJobFlow(custom, REGION);
        fixture.runLastStepThread();

        // Its nodes hold its certificates, with its own ssl-server.xml and ssl-client.xml properties, and their
        // NodeManagers serve the shuffle over TLS, but where a node's group says otherwise; its emr-7.5.0's JobHistory
        // server serves HTTPS too.
        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        assertEquals(new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip",
                Map.of("ssl.server.exclude.cipher.list", "TLS_RSA_WITH_AES_128_CBC_SHA"),
                Map.of("ssl.client.truststore.reload.interval", "5000")), yarn.tls());
        assertEquals(Map.of(EmrService.SHUFFLE_SSL, "true", EmrService.JOB_HISTORY_HTTP_POLICY, EmrService.HTTPS_ONLY),
                yarn.mapredSite());
        ClusterStorage.Node coreNode = yarn.nodes().stream().filter(ClusterStorage.Node::core).findFirst()
                .orElseThrow();
        assertEquals(Map.of(EmrService.SHUFFLE_SSL, "false", EmrService.JOB_HISTORY_HTTP_POLICY,
                EmrService.HTTPS_ONLY), coreNode.mapredSite());
        assertEquals(new ClusterStorage.Tls("arn:aws:s3:::certificates/artifacts/certs.zip",
                Map.of("ssl.server.exclude.cipher.list", "TLS_RSA_WITH_AES_256_CBC_SHA"),
                Map.of("ssl.client.truststore.reload.interval", "5000")), coreNode.tls());
        // Its steps' jobs, whose reducers fetch over TLS.
        assertEquals("true", runner.jobs.get(0).mapredSite().get(EmrService.SHUFFLE_SSL));
        assertEquals("arn:aws:s3:::certificates/artifacts/certs.zip", pem.getTlsCertificates());
        // Certificates of a custom provider Floci does not make: no shuffle TLS, but Spark's AES all the same.
        assertNull(fixture.clusterStorage.yarns.get(1).tls());
        assertEquals(Map.of(), fixture.clusterStorage.yarns.get(1).mapredSite());
        assertFalse(runner.jobs.get(1).mapredSite().containsKey(EmrService.SHUFFLE_SSL));
        assertEquals("true", runner.jobs.get(1).sparkDefaults().get("spark.network.crypto.enabled"));
        // EMR sets it on the cluster, not in the Configurations it gives back.
        String configurations = service.describeCluster(pem.getId()).getConfigurations();
        assertTrue(configurations == null || !configurations.contains(EmrService.SHUFFLE_SSL));
        // A PEM provider with no S3Object, whose nodes then fail to start (EmrTlsCertificates#object), not a cluster
        // without TLS.
        service.createSecurityConfiguration("pem-nowhere", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                  "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                    "CertificateProviderType": "PEM"}}}}""", REGION);
        EmrCluster nowhere = cluster("nowhere", true, sparkStep("nowhere", "CONTINUE"));
        nowhere.setSecurityConfiguration("pem-nowhere");
        service.runJobFlow(nowhere, REGION);
        fixture.runLastStepThread();
        assertEquals("", fixture.clusterStorage.yarns.get(2).tls().location());
        assertEquals("true", runner.jobs.get(2).mapredSite().get(EmrService.SHUFFLE_SSL));
    }

    @Test
    void aClustersHdfsServesItsWebInterfacesOverTlsBesideHttpWithThePemCertificatesItsSecurityConfigurationNamed() {
        fixture.clusterStorage.ownNetwork = true;
        String inTransit = """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": %s,
                  "AtRestEncryptionConfiguration": {"LocalDiskEncryptionConfiguration": {
                    "EncryptionKeyProviderType": "AwsKms",
                    "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/disks"}},
                  "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                    "CertificateProviderType": "%s", "S3Object": "arn:aws:s3:::certificates/artifacts/certs.zip"}}}}""";
        service.createSecurityConfiguration("pem", inTransit.formatted("false", "PEM"), REGION);
        service.createSecurityConfiguration("pem-and-disks", inTransit.formatted("true", "PEM"), REGION);
        service.createSecurityConfiguration("custom", inTransit.formatted("false", "Custom"), REGION);
        for (String name : List.of("pem", "pem-and-disks", "custom")) {
            EmrCluster requested = cluster(name, true, sparkStep(name, "CONTINUE"));
            requested.setSecurityConfiguration(name);
            service.runJobFlow(requested, REGION);
            fixture.runLastStepThread();
        }
        EmrCluster own = cluster("own", true, sparkStep("own", "CONTINUE"));
        own.setSecurityConfiguration("pem");
        own.setConfigurations(
                "[{\"Classification\": \"hdfs-site\", \"Properties\": {\"dfs.http.policy\": \"HTTP_ONLY\"}}]");
        service.runJobFlow(own, REGION);
        fixture.runLastStepThread();

        // Its NameNode and DataNodes serve their web interfaces over TLS beside HTTP, with block transfers encrypted
        // too where its local disks are.
        Map<String, String> tls = Map.of("dfs.http.policy", "HTTP_AND_HTTPS");
        assertEquals(tls, fixture.clusterStorage.yarns.get(0).hdfsSite());
        Map<String, String> both = new LinkedHashMap<>(EmrService.HDFS_TRANSFER_ENCRYPTION);
        both.putAll(tls);
        assertEquals(both, fixture.clusterStorage.yarns.get(1).hdfsSite());
        // Certificates Floci does not make give it none, and the cluster's own policy takes the place of the
        // configuration's.
        assertEquals(Map.of(), fixture.clusterStorage.yarns.get(2).hdfsSite());
        assertEquals(Map.of("dfs.http.policy", "HTTP_ONLY"), fixture.clusterStorage.yarns.get(3).hdfsSite());
        assertEquals(4, fixture.clusterStorage.yarns.size());
    }

    @Test
    void aClustersTezUiServesTlsWithItsPemCertificatesFromEmr730() {
        fixture.clusterStorage.ownNetwork = true;
        createPemSecurityConfiguration(service);
        Map<String, EmrCluster> clusters = new LinkedHashMap<>();
        Map<String, ClusterStorage.Yarn> yarns = new LinkedHashMap<>();
        for (String name : List.of("emr-7.3.0", "emr-7.2.0", "no-certificates", "no-tez")) {
            EmrCluster requested = cluster(name, true, sparkStep(name, "CONTINUE"));
            requested.setReleaseLabel(name.startsWith("emr-") ? name : "emr-7.3.0");
            requested.setApplications(name.equals("no-tez") ? "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Hive\"}]"
                    : "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Hive\"}, {\"Name\": \"Tez\"}]");
            if (!name.equals("no-certificates")) {
                requested.setSecurityConfiguration("pem");
            }
            clusters.put(name, service.runJobFlow(requested, REGION));
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            yarns.put(name, fixture.clusterStorage.yarns.getLast());
        }

        assertTrue(yarns.get("emr-7.3.0").tezUi());
        assertTrue(yarns.get("emr-7.3.0").tezUiHttps());
        assertTrue(service.webInterfaces(clusters.get("emr-7.3.0")).orElseThrow().tlsPorts()
                .contains(EmrClusterStorage.TEZ_UI_PORT));
        // Before emr-7.3.0, without certificates, and on a cluster without the Tez UI, it serves HTTP.
        assertTrue(yarns.get("emr-7.2.0").tezUi());
        assertEquals(List.of(false, false, false), List.of(yarns.get("emr-7.2.0").tezUiHttps(),
                yarns.get("no-certificates").tezUiHttps(), yarns.get("no-tez").tezUiHttps()));
        assertFalse(service.webInterfaces(clusters.get("emr-7.2.0")).orElseThrow().tlsPorts()
                .contains(EmrClusterStorage.TEZ_UI_PORT));
    }

    @Test
    void aClustersSparkHistoryServerServesTlsWithItsPemCertificatesAndYarnLinksToItsHttpsPortFromEmr7100() {
        fixture.clusterStorage.ownNetwork = true;
        createPemSecurityConfiguration(service);
        Map<String, EmrCluster> clusters = new LinkedHashMap<>();
        Map<String, ClusterStorage.Yarn> yarns = new LinkedHashMap<>();
        Map<String, Map<String, String>> sparkDefaults = new LinkedHashMap<>();
        for (String release : List.of("emr-7.10.0", "emr-7.9.0", "own", "no-spark")) {
            EmrCluster requested = cluster(release, true, sparkStep(release, "CONTINUE"));
            requested.setSecurityConfiguration("pem");
            requested.setApplications(release.equals("no-spark") ? "[{\"Name\": \"Hadoop\"}]"
                    : "[{\"Name\": \"Spark\"}]");
            if (release.startsWith("emr-")) {
                requested.setReleaseLabel(release);
            }
            if (release.equals("own")) {
                requested.setConfigurations("[{\"Classification\": \"spark-defaults\", \"Properties\": "
                        + "{\"spark.ssl.historyServer.enabled\": \"false\"}}]");
            }
            clusters.put(release, service.runJobFlow(requested, REGION));
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            yarns.put(release, fixture.clusterStorage.yarns.getLast());
            sparkDefaults.put(release, runner.jobs.getLast().sparkDefaults());
        }

        // Its Spark History Server serves HTTPS, its applications' history told so in their spark-defaults.
        assertTrue(yarns.get("emr-7.10.0").sparkHistoryHttps());
        assertEquals("true", sparkDefaults.get("emr-7.10.0").get(EmrService.SPARK_HISTORY_SSL));
        EmrService.WebInterfaces interfaces = service.webInterfaces(clusters.get("emr-7.10.0")).orElseThrow();
        assertEquals(List.of(true, false, true), List.of(
                interfaces.ports().contains(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT),
                interfaces.ports().contains(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT),
                interfaces.tlsPorts().contains(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT)));
        // From emr-7.10.0 YARN's links to an ended application lead to its HTTPS port; before, to 18080, AWS's known
        // issue from emr-7.3.0 to emr-7.9.0.
        assertEquals("${hadoopconf-yarn.resourcemanager.hostname}:18480",
                sparkDefaults.get("emr-7.10.0").get(EmrService.SPARK_HISTORY_ADDRESS));
        assertTrue(yarns.get("emr-7.9.0").sparkHistoryHttps());
        assertNull(sparkDefaults.get("emr-7.9.0").get(EmrService.SPARK_HISTORY_ADDRESS));
        // The cluster's own spark-defaults turn it off, and a cluster without Spark runs none.
        assertFalse(yarns.get("own").sparkHistoryHttps());
        assertEquals("false", sparkDefaults.get("own").get(EmrService.SPARK_HISTORY_SSL));
        assertTrue(service.webInterfaces(clusters.get("own")).orElseThrow().ports()
                .contains(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT));
        assertFalse(yarns.get("no-spark").sparkHistoryHttps());
    }

    @Test
    void aClustersYarnAndJobHistoryServeTheirWebInterfacesOverTlsFromEmr730WithItsPemCertificates() {
        fixture.clusterStorage.ownNetwork = true;
        createPemSecurityConfiguration(service);
        List<EmrCluster> released = new ArrayList<>();
        for (String release : List.of("emr-7.3.0", "emr-7.2.0")) {
            EmrCluster requested = cluster(release, true, sparkStep(release, "CONTINUE"));
            requested.setReleaseLabel(release);
            requested.setSecurityConfiguration("pem");
            released.add(service.runJobFlow(requested, REGION));
            fixture.runLastStepThread();
        }
        // A cluster whose own yarn-site and mapred-site keep HTTP, and one whose core group's own yarn-site does.
        EmrCluster own = cluster("own", true, sparkStep("own", "CONTINUE"));
        own.setSecurityConfiguration("pem");
        own.setConfigurations("""
                [{"Classification": "yarn-site", "Properties": {"yarn.http.policy": "HTTP_ONLY"}},
                 {"Classification": "mapred-site", "Properties": {
                   "mapreduce.jobhistory.http.policy": "HTTP_ONLY"}}]""");
        service.runJobFlow(own, REGION);
        fixture.runLastStepThread();
        EmrCluster group = cluster("group", true, sparkStep("group", "CONTINUE"));
        group.setSecurityConfiguration("pem");
        EmrInstanceGroup core = group("CORE", 1);
        core.setConfigurations(
                "[{\"Classification\": \"yarn-site\", \"Properties\": {\"yarn.http.policy\": \"HTTP_ONLY\"}}]");
        group.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), core)));
        service.runJobFlow(group, REGION);
        fixture.runLastStepThread();

        // From emr-7.3.0, its YARN daemons and JobHistory server serve HTTPS alone, and its steps' jobs know it.
        Map<String, String> https = Map.of(EmrService.YARN_HTTP_POLICY, EmrService.HTTPS_ONLY);
        ClusterStorage.Yarn tls = fixture.clusterStorage.yarns.get(0);
        assertEquals(https, tls.yarnSite());
        assertEquals(EmrService.HTTPS_ONLY, tls.mapredSite().get(EmrService.JOB_HISTORY_HTTP_POLICY));
        assertTrue(EmrClusterStorage.yarnHttps(tls));
        assertTrue(EmrClusterStorage.jobHistoryHttps(tls));
        assertEquals(EmrService.HTTPS_ONLY, runner.jobs.get(0).mapredSite().get(EmrService.JOB_HISTORY_HTTP_POLICY));
        // Before it, they serve HTTP, as its shuffle and HDFS take TLS all the same.
        ClusterStorage.Yarn before = fixture.clusterStorage.yarns.get(1);
        assertEquals(Map.of(), before.yarnSite());
        assertEquals(Map.of(EmrService.SHUFFLE_SSL, "true"), before.mapredSite());
        assertNull(runner.jobs.get(1).mapredSite().get(EmrService.JOB_HISTORY_HTTP_POLICY));
        // The cluster's own policies take the place of the configuration's.
        ClusterStorage.Yarn kept = fixture.clusterStorage.yarns.get(2);
        assertEquals(Map.of(EmrService.YARN_HTTP_POLICY, "HTTP_ONLY"), kept.yarnSite());
        assertFalse(EmrClusterStorage.yarnHttps(kept));
        assertFalse(EmrClusterStorage.jobHistoryHttps(kept));
        // A core node whose group keeps HTTP runs its NodeManager so, as the primary node's YARN serves HTTPS.
        ClusterStorage.Yarn grouped = fixture.clusterStorage.yarns.get(3);
        assertEquals(https, grouped.yarnSite());
        ClusterStorage.Node coreNode = grouped.nodes().stream().filter(ClusterStorage.Node::core).findFirst()
                .orElseThrow();
        assertEquals(Map.of(EmrService.YARN_HTTP_POLICY, "HTTP_ONLY"), coreNode.yarnSite());
        assertEquals(4, fixture.clusterStorage.yarns.size());
        // Its interfaces on the primary node, on their HTTPS ports, those of YARN and the JobHistory server over HTTPS.
        EmrService.WebInterfaces interfaces = service.webInterfaces(released.get(0)).orElseThrow();
        assertTrue(interfaces.ports().contains(EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT), interfaces.toString());
        assertFalse(interfaces.ports().contains(EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT), interfaces.toString());
        assertTrue(interfaces.tlsPorts().containsAll(List.of(EmrClusterStorage.RESOURCE_MANAGER_WEB_PORT,
                EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT)), interfaces.toString());
        assertFalse(interfaces.tlsPorts().contains(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT));
    }

    @Test
    void aClustersSparkStepsEncryptTheirRpcWithAesAsItsSecurityConfigurationsInTransitEncryptionSaidAsItWasCreated() {
        String inTransit = """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": %s, "EnableAtRestEncryption": false,
                  "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                    "CertificateProviderType": "PEM", "S3Object": "s3://certificates/artifacts/certs.zip"}}}}""";
        service.createSecurityConfiguration("in-transit", inTransit.formatted("true"), REGION);
        service.createSecurityConfiguration("in-transit-off", inTransit.formatted("false"), REGION);
        EmrCluster requested = cluster("encrypted", true, sparkStep("first", "CONTINUE"));
        requested.setSecurityConfiguration("in-transit");
        EmrCluster encrypted = service.runJobFlow(requested, REGION);
        // What it was created with holds, whatever later becomes of the configuration's name.
        service.deleteSecurityConfiguration("in-transit", REGION);
        service.createSecurityConfiguration("in-transit", "{}", REGION);
        fixture.runLastStepThread();
        // A setting its own Configurations name takes the place of the security configuration's.
        service.createSecurityConfiguration("in-transit-own", inTransit.formatted("true"), REGION);
        EmrCluster own = cluster("own", true, sparkStep("own", "CONTINUE"));
        own.setSecurityConfiguration("in-transit-own");
        own.setConfigurations("[{\"Classification\": \"spark-defaults\", \"Properties\": "
                + "{\"spark.network.crypto.enabled\": \"false\"}}]");
        service.runJobFlow(own, REGION);
        fixture.runLastStepThread();
        EmrCluster off = cluster("off", true, sparkStep("off", "CONTINUE"));
        off.setSecurityConfiguration("in-transit-off");
        service.runJobFlow(off, REGION);
        fixture.runLastStepThread();

        Map<String, String> first = runner.jobs.get(0).sparkDefaults();
        assertEquals(List.of("true", "true"), List.of(first.get("spark.authenticate"),
                first.get("spark.network.crypto.enabled")));
        Map<String, String> second = runner.jobs.get(1).sparkDefaults();
        assertEquals(List.of("true", "false"), List.of(second.get("spark.authenticate"),
                second.get("spark.network.crypto.enabled")));
        // In-transit encryption off gives none.
        assertFalse(runner.jobs.get(2).sparkDefaults().containsKey("spark.authenticate"));
        assertFalse(runner.jobs.get(2).sparkDefaults().containsKey("spark.network.crypto.enabled"));
        assertEquals(Map.of("spark.authenticate", "true", "spark.network.crypto.enabled", "true"),
                EmrService.SPARK_RPC_ENCRYPTION);
        // EMR sets them on the cluster, not in the Configurations it gives back.
        String configurations = service.describeCluster(encrypted.getId()).getConfigurations();
        assertTrue(configurations == null || !configurations.contains("spark.authenticate"));
    }

    @Test
    void aClustersStepsWriteToS3EncryptedAsItsSecurityConfigurationSaidAsItWasCreated() {
        service.createSecurityConfiguration("s3-kms", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": false, "EnableAtRestEncryption": true,
                  "AtRestEncryptionConfiguration": {"S3EncryptionConfiguration": {"EncryptionMode": "SSE-KMS",
                    "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/cluster",
                    "Overrides": [{"BucketName": "plain", "EncryptionMode": "SSE-S3"},
                      {"BucketName": "own", "EncryptionMode": "SSE-S3"},
                      {"BucketName": "client", "EncryptionMode": "CSE-KMS",
                       "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/client"}]}}}}""", REGION);
        service.createSecurityConfiguration("s3-off", """
                {"EncryptionConfiguration": {"EnableAtRestEncryption": false,
                  "AtRestEncryptionConfiguration": {"S3EncryptionConfiguration": {"EncryptionMode": "SSE-S3"}}}}""",
                REGION);
        EmrCluster requested = cluster("encrypted", true, sparkStep("first", "CONTINUE"));
        requested.setSecurityConfiguration("s3-kms");
        // Its groups' nodes run the cluster's with their group's over them, the security configuration's among them.
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        // A bucket's encryption its own Configurations name, which take the place of the security configuration's.
        requested.setConfigurations("[{\"Classification\": \"core-site\", \"Properties\": "
                + "{\"fs.s3a.bucket.own.encryption.algorithm\": \"SSE-KMS\", "
                + "\"fs.s3a.bucket.own.encryption.key\": \"arn:aws:kms:us-east-1:111122223333:key/own\"}}]");
        EmrCluster encrypted = service.runJobFlow(requested, REGION);
        // What it was created with holds, whatever later becomes of the configuration's name.
        service.deleteSecurityConfiguration("s3-kms", REGION);
        service.createSecurityConfiguration("s3-kms", "{}", REGION);
        fixture.runStepThread();
        EmrCluster off = cluster("off", true, sparkStep("off", "CONTINUE"));
        off.setSecurityConfiguration("s3-off");
        service.runJobFlow(off, REGION);
        fixture.runLastStepThread();

        // Its Spark writes through S3A with the cluster's key, AES256 to the bucket that asks for SSE-S3, with a blank
        // key, and without encryption to the bucket whose client-side encryption S3A has not; its hadoop command too.
        Map<String, String> spark = runner.jobs.get(0).sparkDefaults();
        assertEquals("SSE-KMS", spark.get("spark.hadoop.fs.s3a.encryption.algorithm"));
        assertEquals("arn:aws:kms:us-east-1:111122223333:key/cluster", spark.get("spark.hadoop.fs.s3a.encryption.key"));
        assertEquals("AES256", spark.get("spark.hadoop.fs.s3a.bucket.plain.encryption.algorithm"));
        assertEquals(" ", spark.get("spark.hadoop.fs.s3a.bucket.plain.encryption.key"));
        assertEquals(" ", spark.get("spark.hadoop.fs.s3a.bucket.client.encryption.algorithm"));
        assertEquals(" ", spark.get("spark.hadoop.fs.s3a.bucket.client.encryption.key"));
        assertEquals("SSE-KMS", spark.get("spark.hadoop.fs.s3a.bucket.own.encryption.algorithm"));
        assertEquals("arn:aws:kms:us-east-1:111122223333:key/own",
                spark.get("spark.hadoop.fs.s3a.bucket.own.encryption.key"));
        assertEquals("SSE-KMS", runner.jobs.get(0).coreSite().get("fs.s3a.encryption.algorithm"));
        // At rest encryption off, none.
        assertFalse(runner.jobs.get(1).sparkDefaults().keySet().stream().anyMatch(key -> key.contains("encryption")));
        // DescribeCluster gives its own Configurations back alone.
        assertFalse(service.describeCluster(encrypted.getId()).getConfigurations().contains("key/cluster"));
    }

    @Test
    void aNodeOfAGroupWithItsOwnAmiRunsThatAmiAndHasThePublicAddressItsNameNames() {
        EmrCluster requested = cluster("own-ami", true);
        requested.setCustomAmiId("ami-0000000000000c1a5");
        EmrInstanceGroup master = new EmrInstanceGroup();
        master.setInstanceGroupType("MASTER");
        master.setInstanceType("m5.xlarge");
        master.setRequestedInstanceCount(1);
        EmrInstanceGroup core = new EmrInstanceGroup();
        core.setInstanceGroupType("CORE");
        core.setInstanceType("m5.xlarge");
        core.setRequestedInstanceCount(1);
        core.setCustomAmiId("ami-00000000000000c0e");
        requested.setInstanceGroups(new ArrayList<>(List.of(master, core)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        Instance primary = service.nodeInstance(cluster, "111111111111", 0, 1);
        Instance coreNode = service.nodeInstance(cluster, "111111111111", 1, 1);

        assertEquals("ami-0000000000000c1a5", primary.getImageId());
        assertEquals("ami-00000000000000c0e", coreNode.getImageId());
        assertEquals("203.0.113.2", coreNode.getPublicIpAddress());
        assertEquals("ec2-203-0-113-2.compute-1.amazonaws.com", coreNode.getPublicDnsName());
    }

    @Test
    void aRelayThatCannotStartFailsTheStepThatWouldReadIt() {
        fixture.clusterStorage.metadata = true;
        fixture.clusterStorage.metadataFailure = new IllegalStateException("The relay did not listen");
        EmrCluster cluster = service.runJobFlow(cluster("no-relay", true, sparkStep("report", "CONTINUE")), REGION);

        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals("The step could not start: The instance metadata of EMR cluster " + cluster.getId()
                + " could not start: The relay did not listen", failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aClusterOfTheAwsRuntimeForSparkRunsYarnFromTheHadoopItsImageKeepsApart() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("spark-runtime", true, sparkStep("report", "CONTINUE"));
        requested.setReleaseLabel("emr-spark-8.1.0");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // Its release has no Hive image, so emr-7.5.0's gives the Hadoop its image holds for the node's daemons.
        assertEquals(List.of(List.of("emr-spark-8.1.0", "public.ecr.aws/emr-serverless/spark4/emr-spark-8.1.0:latest",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", "false", "false")), fixture.releaseImages.asked);
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, fixture.clusterStorage.hdfs.get(0).get(2));
        assertEquals(List.of(new ClusterStorage.Yarn(4096, 4).withHadoopFolder("/opt")),
                fixture.clusterStorage.yarns);
        assertEquals(hdfsStorage(cluster).withYarn("ip-10-0-0-1.ec2.internal",
                EmrServiceFixture.RecordingStorage.FLOCI_ON_NETWORK), job.storage());
    }

    @Test
    void theNodeManagersOfAClusterWithHiveServeTezsOwnShuffleFromEmr6110() {
        fixture.clusterStorage.ownNetwork = true;
        Map<String, Boolean> tezShuffle = new LinkedHashMap<>();
        for (String release : List.of("emr-6.11.0", "emr-6.10.0", "pig")) {
            EmrCluster requested = cluster(release, true, sparkStep(release, "CONTINUE"));
            if (release.equals("pig")) {
                requested.setApplications(PIG);
            } else {
                requested.setReleaseLabel(release);
                requested.setApplications("[{\"Name\": \"Hive\"}, {\"Name\": \"Spark\"}]");
            }
            service.runJobFlow(requested, REGION);
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            tezShuffle.put(release, fixture.clusterStorage.yarns.getLast().tezShuffle());
        }

        // "Enabled Tez Shuffle Handler by default for Hive on Tez jobs", from emr-6.11.0; Pig's Tez alone keeps
        // MapReduce's.
        assertEquals(Map.of("emr-6.11.0", true, "emr-6.10.0", false, "pig", false), tezShuffle);
    }

    @Test
    void aClusterOfTheAwsRuntimeForSparkOnYarnNamingHiveStillRunsNoHive() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("spark-runtime-hive", true, sparkStep("report", "CONTINUE"));
        requested.setReleaseLabel("emr-spark-8.1.0");
        requested.setApplications("[{\"Name\": \"Hive\"}, {\"Name\": \"Spark\"}]");
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals("false", fixture.releaseImages.asked.get(0).get(3));
        assertEquals("false", fixture.clusterStorage.hdfs.get(0).get(4));
    }

    @Test
    void aHiveStepOnAClusterWithHCatalogRunsHiveInTheReleasesImageWithHive() {
        EmrCluster requested = cluster("hcatalog", true, hiveStep("report", "-e", "show tables;"));
        requested.setApplications("[{\"Name\": \"HCatalog\"}]");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // EMR installs Hive's client with HCatalog, the hive EMR's hive-script looks for.
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(SparkJobRunner.Engine.HIVE, job.engine());
        assertEquals(List.of(List.of("emr-7.5.0", "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", "true", "false")), fixture.releaseImages.asked);
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
        assertEquals(hdfsStorage(cluster).withHiveMetastore("thrift://ip-10-0-0-1.ec2.internal:9083"), job.storage());
    }

    @Test
    void aClusterWithHCatalogRunsHivesMetastoreServiceWhichItsSparkStepsUse() {
        EmrCluster requested = cluster("hcatalog", true, sparkStep("report", "CONTINUE"));
        requested.setApplications("[{\"Name\": \"HCatalog\"}, {\"Name\": \"Spark\"}]");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // EMR's HCatalog server is that service.
        assertEquals("true", fixture.clusterStorage.hdfs.get(0).get(4));
        assertEquals(hdfsStorage(cluster).withHiveMetastore("thrift://ip-10-0-0-1.ec2.internal:9083"),
                runner.jobs.get(0).storage());
    }

    @Test
    void aClusterOfTheAwsRuntimeForSparkNamingHiveOrHCatalogRunsAsOneWithout() {
        // Its releases include neither, and there is no Hive image of them to make its steps' image from.
        EmrCluster requested = cluster("spark-runtime-hive", true, hiveStep("report", "-e", "show tables;"));
        requested.setReleaseLabel("emr-spark-8.1.0");
        requested.setApplications("[{\"Name\": \"Hive\"}, {\"Name\": \"HCatalog\"}, {\"Name\": \"Spark\"}]");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(), fixture.releaseImages.asked);
        assertEquals("false", fixture.clusterStorage.hdfs.get(0).get(4));
        // Its Hive step runs hive-script in the release's own image, which says "Hive isn't installed.".
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(SparkJobRunner.Engine.SPARK, job.engine());
        assertEquals(List.of("hive-script", "--run-hive-script", "--args", "-e", "show tables;"), job.command());
        assertEquals("public.ecr.aws/emr-serverless/spark4/emr-spark-8.1.0:latest",
                EmrServerlessSparkRunner.image(job.imageTemplate(), job.releaseLabel(), job.engine()));
        assertEquals(hdfsStorage(cluster), job.storage());
    }

    @Test
    void aClusterOfTheAwsRuntimeForSparkWhichHasNoHiveImageRunsItsHdfsInTheHiveImageOfEmr750() {
        EmrCluster requested = cluster("spark-runtime", true, sparkStep("report", "CONTINUE"));
        requested.setReleaseLabel("emr-spark-8.0.0");
        service.runJobFlow(requested, REGION);
        EmrService templated = fixture.withHiveImageTemplate("registry.internal/emr-serverless/hive/%s:20250425");
        EmrCluster mirrored = cluster("mirrored", true, sparkStep("report", "CONTINUE"));
        mirrored.setReleaseLabel("emr-spark-8.1.0");
        templated.runJobFlow(mirrored, REGION);

        fixture.runStepThread();
        fixture.runStepThread();

        assertEquals(List.of("public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest",
                "registry.internal/emr-serverless/hive/emr-7.5.0:20250425"),
                fixture.clusterStorage.hdfs.stream().map(hdfs -> hdfs.get(2)).toList());
        // Its steps still run in the release's own image.
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals("public.ecr.aws/emr-serverless/spark4/emr-spark-8.0.0:latest",
                EmrServerlessSparkRunner.image(job.imageTemplate(), job.releaseLabel(), job.engine()));
    }

    @Test
    void aClustersHdfsThatCannotStartFailsTheStep() {
        fixture.clusterStorage.hdfsFailure = new IllegalStateException(
                "The HDFS of EMR cluster j-1 did not start within 120 seconds");
        EmrCluster cluster = service.runJobFlow(cluster("no-hdfs", true, sparkStep("report", "CONTINUE")), REGION);

        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals("The step could not start: The HDFS of EMR cluster j-1 did not start within 120 seconds",
                failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aStepWhoseHdfsATeardownStoppedBeforeItsDriverStartedIsLeftAsADriverFlociStoppedIs() {
        // A reset's or a shutdown's teardown stops the HDFS the step was waiting for.
        fixture.clusterStorage.hdfsFailure = new ClusterStorage.Stopped("Floci stopped the HDFS of EMR cluster j-1");
        EmrCluster cluster = service.runJobFlow(
                cluster("torn-down", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();

        fixture.runStepThread();

        // Taking CONTINUE now would start the next step after the teardown has passed.
        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aTeardownWhileAStepsHdfsStartsStopsTheStepBeforeItsDriverStarts() {
        List<Boolean> stoppedAsHdfsStarts = new ArrayList<>();
        fixture.clusterStorage.whileStartingHdfs = stopped -> {
            stoppedAsHdfsStarts.add(stopped.getAsBoolean());
            // A reset's or a shutdown's teardown begins as the HDFS starts, before the runner knows of the driver.
            service.stopManagedContainers();
            stoppedAsHdfsStarts.add(stopped.getAsBoolean());
        };
        EmrCluster cluster = service.runJobFlow(
                cluster("torn-down", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();

        fixture.runStepThread();

        assertEquals(List.of(false, true), stoppedAsHdfsStarts);
        assertEquals(List.of(), runner.driversStarted);
        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aStepWhoseStartATeardownCutShortIsLeftAsADriverFlociStoppedIs() {
        // The teardown removes the HDFS as it starts, which Docker then refuses to start.
        fixture.clusterStorage.whileStartingHdfs = stopped -> service.stopManagedContainers();
        fixture.clusterStorage.hdfsFailure = new IllegalStateException("No such container: emr-j-1-hdfs");
        EmrCluster cluster = service.runJobFlow(
                cluster("cut-short", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();

        fixture.runStepThread();

        // Taking CONTINUE now would start the next step after the teardown has passed.
        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aStepWhoseThreadIsInterruptedAsItStartsIsLeftAsADriverFlociStoppedIs() {
        // Floci's shutdown interrupts the step's thread while it waits for its HDFS.
        fixture.clusterStorage.whileStartingHdfs = stopped -> Thread.currentThread().interrupt();
        fixture.clusterStorage.hdfsFailure = new IllegalStateException(
                "Stopped waiting for the HDFS of EMR cluster j-1");
        EmrCluster cluster = service.runJobFlow(
                cluster("interrupted", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();

        try {
            fixture.runStepThread();
        } finally {
            Thread.interrupted();
        }

        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aStepHandedToItsThreadBeforeATeardownStartsNoHdfsAndNoDriver() {
        EmrCluster cluster = service.runJobFlow(
                cluster("torn-down", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();
        service.stopManagedContainers();

        fixture.runStepThread();

        assertEquals(List.of(), fixture.clusterStorage.hdfs);
        assertEquals(List.of(), runner.driversStarted);
        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aStepFlociDoesNotRunHandedOffBeforeATeardownEndsAsAStoppedDriverAndStartsNoOther() {
        EmrStep pig = sparkStep("query", "CONTINUE");
        pig.setArgs(List.of("pig-script", "--run-pig-script", "--args", "-f", "s3://bucket/query.pig"));
        EmrCluster requested = cluster("pig", true, pig, sparkStep("next", "CONTINUE"));
        requested.setApplications(PIG);
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        service.stopManagedContainers();

        fixture.runStepThread();

        assertEquals("RUNNING", service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId()).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aDriverThatEndsAfterATeardownBeganEndsAsAStoppedOneAndStartsNoOtherStep() {
        // The driver exits on its own as the teardown begins, so its run says it ended.
        runner.whileRunning = service::stopManagedContainers;
        EmrCluster cluster = service.runJobFlow(
                cluster("ending", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);

        fixture.runStepThread();

        assertEquals("RUNNING", service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId()).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void theServicesTeardownRunsBeforeThoseThatStopContainers() {
        ContainerTeardown drivers = () -> { };

        assertTrue(service.teardownOrder() < drivers.teardownOrder());
    }

    @Test
    void aStepFlociDoesNotRunFailsWithoutRunning() {
        // A cluster that installs Pig, which Floci adds only with floci.services.emr.pig.enabled.
        EmrStep pig = sparkStep("query", "CONTINUE");
        pig.setArgs(List.of("pig-script", "--run-pig-script", "--args", "-f", "s3://bucket/query.pig"));
        EmrCluster requested = cluster("pig", true, pig);
        requested.setApplications(PIG);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.NOT_RUN, failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
        assertEquals(List.of(), fixture.releaseImages.asked);
    }

    @Test
    void aPigStepOnAClusterWithoutPigRunsEmrsPigScriptWhichFindsNoPig() {
        EmrStep pig = sparkStep("query", "CONTINUE");
        List<String> args = List.of("pig-script", "--run-pig-script", "--args", "-f", "s3://bucket/query.pig");
        pig.setArgs(args);
        service.runJobFlow(cluster("no-pig", true, pig), REGION);

        fixture.runStepThread();

        // EMR's pig-script says "Pig isn't installed." there, and the step fails with its exit code.
        assertEquals(args, runner.jobs.get(0).command());
        assertFalse(runner.jobs.get(0).environment().containsKey("FLOCI_PIG_PROPERTIES"));
    }

    @Test
    void aPigStepWithFlocisPigRunsEmrsPigScriptOnTezInTheReleasesImageWithPig() {
        EmrService withPig = fixture.withPig();
        EmrStep pig = sparkStep("query", "CONTINUE");
        List<String> args = List.of("pig-script", "--run-pig-script", "--args", "-f", "s3://bucket/query.pig");
        pig.setArgs(args);
        EmrCluster requested = cluster("pig", true, pig);
        requested.setApplications(PIG);
        requested.setConfigurations("[{\"Classification\": \"pig-properties\", \"Properties\": "
                + "{\"pig.exec.reducers.max\": \"8\"}}]");
        withPig.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(List.of("emr-7.5.0", "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", "false", "true")),
                fixture.releaseImages.asked);
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(args, job.command());
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
        assertEquals("exectype = tez\nmapreduce.job.working.dir = /user/${user.name}\npig.exec.reducers.max = 8",
                job.environment().get("FLOCI_PIG_PROPERTIES"));
    }

    @Test
    void aSqoopStepWithFlocisSqoopRunsInTheReleasesImageWithSqoop() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withSqoop = fixture.withSqoop();
        EmrStep sqoop = sparkStep("import", "CONTINUE");
        List<String> args = List.of("sqoop", "import", "--connect", "jdbc:mariadb://db:3306/shop", "--table",
                "orders", "--target-dir", "s3://bucket/orders");
        sqoop.setArgs(args);
        EmrCluster requested = cluster("sqoop", true, sqoop);
        requested.setApplications(SQOOP);
        requested.setReleaseLabel("emr-7.4.0");
        withSqoop.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(true), fixture.releaseImages.sqoop);
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(args, job.command());
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
    }

    @Test
    void aSqoopStepOnAClusterWithSqoopWithoutFlocisSqoopFailsWithoutRunning() {
        fixture.clusterStorage.ownNetwork = true;
        EmrStep sqoop = sparkStep("import", "CONTINUE");
        sqoop.setArgs(List.of("sqoop", "import", "--connect", "jdbc:mariadb://db:3306/shop", "--table", "orders"));
        EmrCluster requested = cluster("sqoop", true, sqoop);
        requested.setApplications(SQOOP);
        requested.setReleaseLabel("emr-6.15.0");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.SQOOP_NOT_RUN, failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aReleaseWithoutSqoopGetsNoSqoopAndItsSqoopStepRunsAsEmrsWouldFindingNoSqoop() {
        // "The last release to include Apache Sqoop was Amazon EMR Release 7.4."
        fixture.clusterStorage.ownNetwork = true;
        EmrService withSqoop = fixture.withSqoop();
        EmrStep sqoop = sparkStep("import", "CONTINUE");
        List<String> args = List.of("sqoop", "import", "--connect", "jdbc:mariadb://db:3306/shop", "--table",
                "orders");
        sqoop.setArgs(args);
        EmrCluster requested = cluster("sqoop", true, sqoop);
        requested.setApplications(SQOOP);
        withSqoop.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(false), fixture.releaseImages.sqoop);
        assertEquals(args, runner.jobs.get(0).command());
    }

    @Test
    void aSqoopStepOnAClusterBootstrappedWhileFlocisSqoopWasOffFailsWithoutRunning() {
        // Its bootstrap actions left an image made without Sqoop, which its steps keep running in.
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrCluster requested = bootstrapped(cluster("sqoop-off", true));
        requested.setApplications(SQOOP);
        requested.setReleaseLabel("emr-6.15.0");
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        bootstrapping.runStepThread();
        EmrService withSqoop = bootstrapping.withSqoop();
        EmrStep sqoop = sparkStep("import", "CONTINUE");
        sqoop.setArgs(List.of("sqoop", "import", "--connect", "jdbc:mariadb://db:3306/shop", "--table", "orders"));

        String stepId = withSqoop.addJobFlowSteps(cluster.getId(), List.of(sqoop)).get(0);
        bootstrapping.runStepThread();

        assertFalse(withSqoop.describeCluster(cluster.getId()).isBootstrapImageHasSqoop());
        EmrStep failed = withSqoop.describeStep(cluster.getId(), stepId);
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.SQOOP_NOT_RUN, failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aSqoopStepOnAClusterBootstrappedWithFlocisSqoopRunsInTheImageItsBootstrapActionsLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrService withSqoop = bootstrapping.withSqoop();
        EmrStep sqoop = sparkStep("import", "CONTINUE");
        List<String> args = List.of("sqoop", "import", "--connect", "jdbc:mariadb://db:3306/shop", "--table",
                "orders");
        sqoop.setArgs(args);
        EmrCluster requested = bootstrapped(cluster("sqoop-on", true, sqoop));
        requested.setApplications(SQOOP);
        requested.setReleaseLabel("emr-6.15.0");
        EmrCluster cluster = withSqoop.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();
        bootstrapping.runStepThread();

        assertTrue(withSqoop.describeCluster(cluster.getId()).isBootstrapImageHasSqoop());
        assertEquals(List.of(true), bootstrapping.releaseImages.sqoop);
        assertEquals(args, runner.jobs.get(0).command());
    }

    @Test
    void aFlinkStepWithFlocisFlinkRunsInTheReleasesImageWithEmrsFlinkAndItsClassifications() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withFlink = fixture.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));
        EmrCluster requested = cluster("flink", true, session);
        requested.setApplications(FLINK);
        requested.setConfigurations("[{\"Classification\": \"flink-conf\", \"Properties\": "
                + "{\"taskmanager.numberOfTaskSlots\": \"2\"}}, {\"Classification\": \"flink-log4j-cli\", "
                + "\"Properties\": {\"rootLogger.level\": \"WARN\"}}]");
        withFlink.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of("public.ecr.aws/emr-on-eks/flink/emr-7.5.0-flink:latest"),
                fixture.releaseImages.flinkImages);
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of("flink-yarn-session", "-d"), job.command());
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
        assertEquals("1", job.environment().get("FLOCI_FLINK"));
        assertEquals("taskmanager.numberOfTaskSlots: 2", job.environment().get("FLOCI_FLINK_CONF"));
        assertEquals("rootLogger.level = WARN", job.environment().get("FLOCI_FLINK_LOG4J_CLI"));
        assertFalse(job.environment().containsKey("FLOCI_FLINK_LOG4J"));
        // Its primary node runs Flink's history server, with the cluster's lines too.
        assertEquals(new ClusterStorage.FlinkHistory(8082, Map.of("FLOCI_FLINK_CONF", "taskmanager.numberOfTaskSlots: 2",
                "FLOCI_FLINK_LOG4J_CLI", "rootLogger.level = WARN")), fixture.clusterStorage.yarns.get(0).flinkHistory());
    }

    @Test
    void aFlinkStepOnAClusterWithFlinkWithoutFlocisFlinkFailsWithoutRunning() {
        fixture.clusterStorage.ownNetwork = true;
        EmrStep run = sparkStep("run", "CONTINUE");
        run.setArgs(List.of("flink", "run", "-m", "yarn-cluster", "/usr/lib/flink/examples/streaming/WordCount.jar"));
        EmrCluster requested = cluster("flink", true, run);
        requested.setApplications(FLINK);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.FLINK_NOT_RUN, failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aFlinkStepOnAReleaseWithoutEmrsFlinkImageFailsWithoutRunning() {
        // EMR on EKS publishes no Flink image for emr-5.x releases.
        fixture.clusterStorage.ownNetwork = true;
        EmrService withFlink = fixture.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));
        EmrCluster requested = cluster("flink", true, session);
        requested.setApplications(FLINK);
        requested.setReleaseLabel("emr-5.36.2");
        EmrCluster cluster = withFlink.runJobFlow(requested, REGION);

        fixture.runStepThread();

        EmrStep failed = withFlink.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.FLINK_NOT_RUN, failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aFlinkStepOnAClusterWithoutFlinkRunsItsCommandWhichFindsNoFlink() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withFlink = fixture.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));
        withFlink.runJobFlow(cluster("no-flink", true, session), REGION);

        fixture.runStepThread();

        assertEquals(List.of("flink-yarn-session", "-d"), runner.jobs.get(0).command());
        assertEquals(Collections.singletonList(null), fixture.releaseImages.flinkImages);
        assertFalse(runner.jobs.get(0).environment().containsKey("FLOCI_FLINK"));
        assertNull(fixture.clusterStorage.yarns.get(0).flinkHistory());
    }

    @Test
    void aClustersFlinkHistoryServerIsFoundByItsIdAtEmrsPortAndRefusedWithIamEnforcementOn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withFlink = fixture.withFlink();
        EmrCluster flink = cluster("flink", true);
        flink.setApplications(FLINK);
        String flinkId = withFlink.runJobFlow(flink, REGION).getId();
        EmrCluster spark = cluster("spark", true);
        String sparkId = withFlink.runJobFlow(spark, REGION).getId();

        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, flinkId, "WAITING", 8082,
                null)), withFlink.flinkCluster(flinkId));
        assertEquals(Optional.empty(), withFlink.flinkCluster(sparkId));
        assertEquals(Optional.empty(), withFlink.flinkCluster("j-NOSUCHCLUSTER"));
        // Off, there is no Flink of Floci's to reach.
        assertEquals(Optional.empty(), service.flinkCluster(flinkId));
        // It takes no credentials, so IAM enforcement refuses it.
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, flinkId, "WAITING", 8082,
                String.format(EmrFlink.UI_REFUSED, flinkId))), fixture.withFlink(true).flinkCluster(flinkId));
        // At the port its flink-conf names.
        EmrCluster moved = cluster("moved", true);
        moved.setApplications(FLINK);
        moved.setConfigurations("[{\"Classification\": \"flink-conf\", \"Properties\": "
                + "{\"historyserver.web.port\": \"18082\"}}]");
        String movedId = withFlink.runJobFlow(moved, REGION).getId();
        assertEquals(18082, withFlink.flinkCluster(movedId).orElseThrow().port());
        // A value that names no port leaves it at EMR's, where Floci's line, after the cluster's, keeps it.
        EmrCluster unmoved = cluster("unmoved", true);
        unmoved.setApplications(FLINK);
        unmoved.setConfigurations("[{\"Classification\": \"flink-conf\", \"Properties\": "
                + "{\"historyserver.web.port\": \"not-a-port\"}}]");
        String unmovedId = withFlink.runJobFlow(unmoved, REGION).getId();
        assertEquals(8082, withFlink.flinkCluster(unmovedId).orElseThrow().port());
    }

    @Test
    void aFlinkClustersPrimaryNodeRunsItsHistoryServerAtThePortItsFlinkConfNames() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withFlink = fixture.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));
        EmrCluster requested = cluster("flink", true, session);
        requested.setApplications(FLINK);
        requested.setConfigurations("[{\"Classification\": \"flink-conf\", \"Properties\": "
                + "{\"historyserver.web.port\": \"18082\"}}]");
        withFlink.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(new ClusterStorage.FlinkHistory(18082, Map.of("FLOCI_FLINK_CONF", "historyserver.web.port: 18082")),
                fixture.clusterStorage.yarns.get(0).flinkHistory());
    }

    @Test
    void aFlinkClustersStepsWithoutARuntimeRoleGiveItsYarnApplicationsOneSessionOfItsInstanceProfilesRole() {
        // A session's JobManager and TaskManagers outlive the step that started them, whose credentials end with it.
        IamService iam = instanceProfileIam();
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, iam);
        withIam.clusterStorage.ownNetwork = true;
        EmrService withFlink = withIam.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));
        EmrStep job = sparkStep("job", "CONTINUE");
        job.setArgs(List.of("flink", "run", "-m", "yarn-cluster", "/usr/lib/flink/examples/streaming/WordCount.jar"));
        EmrStep withRole = sparkStep("with-role", "CONTINUE");
        withRole.setArgs(List.of("flink", "run", "-m", "yarn-cluster", "/usr/lib/flink/examples/streaming/WordCount.jar"));
        withRole.setExecutionRoleArn("arn:aws:iam::" + ACCOUNT + ":role/step");
        EmrCluster requested = cluster("flink", true, session, job, withRole);
        requested.setApplications(FLINK);
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        EmrCluster cluster = withFlink.runJobFlow(requested, REGION);

        withIam.runStepThread();
        withIam.runStepThread();
        withIam.runStepThread();

        // The steps that run as the instance profile's role share one of its sessions, which outlives each of them.
        List<String> asked = List.of(cluster.getId(), "arn:aws:iam::" + ACCOUNT + ":role/emr-ec2", ACCOUNT);
        assertEquals(List.of(asked, asked), withIam.clusterStorage.instanceSessions);
        assertEquals(EmrServiceFixture.RecordingStorage.INSTANCE_SESSION,
                runner.jobs.get(0).storage().instanceSession());
        assertEquals(EmrServiceFixture.RecordingStorage.INSTANCE_SESSION,
                runner.jobs.get(1).storage().instanceSession());
        // A runtime role's jobs "can't ... use the EC2 instance profile of the cluster".
        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/step", runner.jobs.get(2).executionRole());
        assertNull(runner.jobs.get(2).storage().instanceSession());
    }

    @Test
    void aClusterWithoutFlocisFlinkAsksForNoSessionOfItsInstanceProfilesRole() {
        IamService iam = instanceProfileIam();
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, iam);
        withIam.clusterStorage.ownNetwork = true;
        EmrStep step = sparkStep("report", "CONTINUE");
        EmrCluster requested = cluster("spark", true, step);
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        withIam.withFlink().runJobFlow(requested, REGION);

        withIam.runStepThread();

        assertEquals(List.of(), withIam.clusterStorage.instanceSessions);
        assertNull(runner.jobs.get(0).storage().instanceSession());
    }

    @Test
    void aFlinkStepOnAClusterBootstrappedWhileFlocisFlinkWasOffFailsWithoutRunning() {
        // Its bootstrap actions left an image made without Flink, which its steps keep running in.
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrCluster requested = bootstrapped(cluster("flink-off", true));
        requested.setApplications(FLINK);
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        bootstrapping.runStepThread();
        EmrService withFlink = bootstrapping.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));

        String stepId = withFlink.addJobFlowSteps(cluster.getId(), List.of(session)).get(0);
        bootstrapping.runStepThread();

        EmrStep failed = withFlink.describeStep(cluster.getId(), stepId);
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.FLINK_NOT_RUN, failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aFlinkStepOnAClusterBootstrappedWithFlocisFlinkRunsInTheImageItsBootstrapActionsLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrService withFlink = bootstrapping.withFlink();
        EmrStep session = sparkStep("session", "CONTINUE");
        session.setArgs(List.of("flink-yarn-session", "-d"));
        EmrCluster requested = bootstrapped(cluster("flink-on", true, session));
        requested.setApplications(FLINK);
        EmrCluster cluster = withFlink.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();
        bootstrapping.runStepThread();

        assertTrue(withFlink.describeCluster(cluster.getId()).isBootstrapImageHasFlink());
        assertEquals(List.of("flink-yarn-session", "-d"), runner.jobs.get(0).command());
        assertEquals("1", runner.jobs.get(0).environment().get("FLOCI_FLINK"));
    }

    @Test
    void aClusterWithFlocisTrinoRunsItBesideTheMetastoreWhereItsStepsTrinoCliReachesIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrStep query = sparkStep("query", "CONTINUE");
        List<String> args = List.of("trino-cli", "--execute", "SHOW CATALOGS");
        query.setArgs(args);
        EmrCluster requested = cluster("trino", true, query);
        requested.setApplications(TRINO);
        requested.setConfigurations("[{\"Classification\": \"trino-connector-hive\", \"Properties\": "
                + "{\"hive.metastore\": \"glue\"}}, {\"Classification\": \"trino-connector-tpch\"}, "
                + "{\"Classification\": \"trino-config\", \"Properties\": {\"http-server.http.port\": \"8890\"}}, "
                + "{\"Classification\": \"trino-node\", \"Properties\": {\"node.environment\": \"production\"}}, "
                + "{\"Classification\": \"trino-log\", \"Properties\": {\"io.trino\": \"DEBUG\"}}, "
                + "{\"Classification\": \"trino-env\", \"Configurations\": [{\"Classification\": \"export\", "
                + "\"Properties\": {\"DB_PASSWORD\": \"s3cret\"}}]}, "
                + "{\"Classification\": \"trino-exchange-manager\"}, "
                + "{\"Classification\": \"trino-password-authenticator\", \"Properties\": "
                + "{\"password-authenticator.name\": \"ldap\", \"ldap.url\": \"ldaps://ldap.example.com:636\"}}]");
        withTrino.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The image has Hive, as EMR installs hive-client and hcatalog-server with Trino, and the CLI of the Trino the
        // release ships, 446 for emr-7.5.0.
        assertEquals(List.of(List.of("emr-7.5.0", "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", "true", "false")),
                fixture.releaseImages.asked);
        assertEquals(List.of("trinodb/trino:446"), fixture.releaseImages.trinoImages);
        assertEquals(new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048,
                Map.of("hive", Map.of("hive.metastore", "glue"), "tpch", Map.of()),
                Map.of("http-server.http.port", "8890"), Map.of("node.environment", "production"),
                Map.of("io.trino", "DEBUG"),
                Map.of("DB_PASSWORD", "s3cret"), Map.of(), Map.of("password-authenticator.name", "ldap", "ldap.url",
                "ldaps://ldap.example.com:636"), null, 4, 1024, null),
                fixture.clusterStorage.metastores.get(0).queryEngine());
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(args, job.command());
        String host = fixture.clusterStorage.hdfs.get(0).get(1);
        // On the port its trino-config names.
        assertEquals("http://" + host + ":8890", job.environment().get("FLOCI_TRINO_SERVER"));
    }

    @Test
    void aClusterWithFlocisTrinoStartsItsPrimaryNodeAndTrinoAsItBecomesReadyStepsOrNone() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrCluster requested = cluster("trino", true);
        requested.setApplications(TRINO);

        String clusterId = withTrino.runJobFlow(requested, REGION).getId();

        assertEquals("WAITING", withTrino.describeCluster(clusterId).getState());
        // On a thread of its own, which starts the node as an application UI link does, by running nothing on it.
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        assertEquals(List.of("true"), runner.jobs.get(0).command());
        assertEquals(new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(), Map.of(),
                Map.of(), Map.of(), Map.of(), null, Map.of(), null, 4, 1024, null),
                fixture.clusterStorage.metastores.get(0).queryEngine());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClustersTrinoCopiesTheFilesItsPasswordAuthenticatorNamesFromTheImageItsBootstrapActionsLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrap.outcomes = ran -> BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrService withTrino = bootstrapping.withTrino();
        EmrCluster requested = bootstrapped(cluster("trino", true));
        requested.setApplications(TRINO);
        requested.setConfigurations("""
                [{"Classification": "trino-config", "Properties": {"http-server.authentication.type": "PASSWORD"}},
                 {"Classification": "trino-password-authenticator", "Properties": {
                  "password-authenticator.name": "file", "file.password-file": "/home/hadoop/password.db"}}]""");
        String id = withTrino.runJobFlow(requested, REGION).getId();

        // Its bootstrap, then its primary node and Trino, as it becomes ready.
        while (bootstrapping.stepThreadsWaiting() > 0) {
            bootstrapping.runStepThread();
        }

        // What the actions wrote is in the image they left, the primary node's.
        assertEquals(new ClusterStorage.QueryEngine(EmrTrino.ENGINE, "trinodb/trino:446", 2048, Map.of(),
                Map.of("http-server.authentication.type", "PASSWORD"), Map.of(), Map.of(), Map.of(), null,
                Map.of("password-authenticator.name", "file", "file.password-file", "/home/hadoop/password.db"),
                "sha256:" + id, 4, 1024, null), bootstrapping.clusterStorage.metastores.get(0).queryEngine());
    }

    @Test
    void aClusterWithPrestoRunsPrestoDbBesideItsMetastoreAndItsStepsPrestoCliReachesIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withPresto = fixture.withEngines(false, true);
        List<String> args = List.of("presto-cli", "--catalog", "hive", "--execute", "SHOW SCHEMAS");
        EmrStep step = sparkStep("presto", "CONTINUE");
        step.setArgs(args);
        EmrCluster requested = cluster("presto", true, step);
        requested.setApplications("[{\"Name\": \"Presto\"}]");
        requested.setConfigurations("[{\"Classification\": \"presto-connector-hive\", \"Properties\": "
                + "{\"hive.metastore\": \"glue\"}}, {\"Classification\": \"presto-config\", \"Properties\": "
                + "{\"http-server.http.port\": \"8890\"}}, {\"Classification\": \"presto-node\", \"Properties\": "
                + "{\"node.environment\": \"production\"}}, {\"Classification\": \"trino-config\", \"Properties\": "
                + "{\"query.max-memory\": \"1GB\"}}]");
        withPresto.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The image has Hive, as EMR installs hive-client and hcatalog-server with Presto, and the CLI of the PrestoDB
        // the release ships, 0.287 for emr-7.5.0.
        assertEquals(List.of("prestodb/presto:0.287"), fixture.releaseImages.trinoImages);
        ClusterStorage.QueryEngine presto = fixture.clusterStorage.metastores.get(0).queryEngine();
        assertEquals(EmrPresto.ENGINE, presto.engine());
        assertEquals("prestodb/presto:0.287", presto.image());
        // Its presto- classifications, no trino- one, and no exchange manager.
        assertEquals(Map.of("hive", Map.of("hive.metastore", "glue")), presto.connectors());
        assertEquals(Map.of("http-server.http.port", "8890"), presto.config());
        assertEquals(Map.of("node.environment", "production"), presto.node());
        assertNull(presto.exchangeManager());
        String host = fixture.clusterStorage.hdfs.get(0).get(1);
        assertEquals("http://" + host + ":8890", runner.jobs.get(0).environment().get("FLOCI_PRESTO_SERVER"));
        assertFalse(runner.jobs.get(0).environment().containsKey("FLOCI_TRINO_SERVER"));
    }

    @Test
    void aClusterWhosePrestoWouldLetEveryoneInSaysWhyItsHostRefusesItsClients() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withPresto = fixture.withEngines(false, true);
        EmrCluster requested = cluster("presto", true);
        requested.setApplications("[{\"Name\": \"Presto\"}]");
        requested.setConfigurations("[{\"Classification\": \"presto-config\", \"Properties\": "
                + "{\"http-server.authentication.type\": \"PASSWORD\"}}]");
        String id = withPresto.runJobFlow(requested, REGION).getId();

        assertEquals(EmrPresto.NO_AUTHENTICATION, withPresto.queryEngineCluster(id).orElseThrow().refusal());
        // Nothing of it starts as the cluster becomes ready, its image not even pulled.
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClusterThatNamesTrinoAndPrestoRunsTrinoAsTheyCannotRunTogether() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withBoth = fixture.withEngines(true, true);
        EmrCluster requested = cluster("both", true);
        requested.setApplications("[{\"Name\": \"Presto\"}, {\"Name\": \"Trino\"}]");
        withBoth.runJobFlow(requested, REGION);

        fixture.runStepThread();
        fixture.runStepThread();

        // "Trino and Presto can't run simultaneously on the same cluster."
        assertEquals(EmrTrino.ENGINE, fixture.clusterStorage.metastores.get(0).queryEngine().engine());
    }

    @Test
    void aClusterWithPrestoRunsNoneWhereFlocisPrestoIsOff() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("presto", true);
        requested.setApplications("[{\"Name\": \"Presto\"}]");

        fixture.withEngines(true, false).runJobFlow(requested, REGION);

        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClusterWithTrinoAloneFromEmr714RunsItsMetastoreAndTrinoWithoutHdfsOrYarn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrCluster requested = cluster("trino", true);
        requested.setReleaseLabel("emr-7.14.0");
        requested.setApplications(TRINO);

        withTrino.runJobFlow(requested, REGION);
        fixture.runStepThread();
        fixture.runStepThread();

        // "When you select Trino as the only application at launch, Amazon EMR no longer starts YARN and HDFS"; the
        // metastore EMR installs with Trino runs, and the release's Trino, 479.
        ClusterStorage.HiveMetastore metastore = fixture.clusterStorage.metastores.get(0);
        assertFalse(metastore.hdfs());
        assertEquals("trinodb/trino:479", metastore.queryEngine().image());
        assertEquals(List.of(), fixture.clusterStorage.yarns);
        // In the release's Hive image, as on a cluster without YARN.
        assertEquals("public.ecr.aws/emr-serverless/hive/emr-7.14.0:latest", fixture.clusterStorage.hdfs.get(0).get(2));
    }

    @Test
    void aClusterWithTrinoAloneServesItsMetastoreOverTlsWithTheCertificatesItsPrimaryNodeHoldsWithoutYarn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        createPemSecurityConfiguration(withTrino);
        EmrCluster requested = cluster("trino", true);
        requested.setReleaseLabel("emr-7.14.0");
        requested.setApplications(TRINO);
        requested.setSecurityConfiguration("pem");

        withTrino.runJobFlow(requested, REGION);
        fixture.runStepThread();
        fixture.runStepThread();

        // EMR distributes the certificates to every node, YARN or not: the primary node holds them with the metastore
        // it runs, which serves TLS with them, and Trino's catalogs reach it so.
        ClusterStorage.HiveMetastore metastore = fixture.clusterStorage.metastores.get(0);
        assertEquals(List.of(), fixture.clusterStorage.yarns);
        assertEquals("s3://certificates/certs.zip", metastore.tls().location());
        assertEquals("true", metastore.settings().get(EmrService.HIVE_METASTORE_SSL));
        assertTrue(metastore.queryEngine().metastoreTls());

        // In a namespace the steps share, where no YARN runs either, the primary node holds none, as a step finds.
        fixture.clusterStorage.ownNetwork = false;
        EmrStep query = sparkStep("query", "CONTINUE");
        query.setArgs(List.of("trino-cli", "--execute", "SELECT 1"));
        EmrCluster shared = cluster("trino-shared", true, query);
        shared.setReleaseLabel("emr-7.14.0");
        shared.setApplications(TRINO);
        shared.setSecurityConfiguration("pem");
        withTrino.runJobFlow(shared, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        ClusterStorage.HiveMetastore sharing = fixture.clusterStorage.metastores.getLast();
        assertNull(sharing.tls());
        assertNull(sharing.settings().get(EmrService.HIVE_METASTORE_SSL));
    }

    @Test
    void aClustersQueryEngineServesHttpsOnEmrsPortWithItsPemCertificatesWhereItsPrimaryNodeHoldsThem() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService engines = fixture.withEngines(true, true);
        createPemSecurityConfiguration(engines);
        Map<String, Boolean> serverTls = new LinkedHashMap<>();
        Map<String, Boolean> withMetastore = new LinkedHashMap<>();
        Map<String, EmrService.QueryEngineCluster> found = new LinkedHashMap<>();
        Map<String, String> servers = new LinkedHashMap<>();
        for (String kind : List.of("trino", "trino-alone", "presto", "no-certificates", "https-off",
                "presto-https-off")) {
            boolean presto = kind.startsWith("presto");
            EmrStep query = sparkStep(kind, "CONTINUE");
            List<String> args = List.of(presto ? "presto-cli" : "trino-cli", "--execute", kind);
            query.setArgs(args);
            EmrCluster requested = cluster(kind, true, query);
            requested.setApplications(presto ? "[{\"Name\": \"Presto\"}]" : TRINO);
            requested.setReleaseLabel(kind.equals("trino-alone") ? "emr-7.14.0" : "emr-7.5.0");
            if (!kind.equals("no-certificates")) {
                requested.setSecurityConfiguration("pem");
            }
            if (kind.endsWith("https-off")) {
                requested.setConfigurations("""
                        [{"Classification": "%s-config", "Properties": {"http-server.https.enabled": "false"}}]"""
                        .formatted(presto ? "presto" : "trino"));
            }
            String id = engines.runJobFlow(requested, REGION).getId();
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            serverTls.put(kind, fixture.clusterStorage.metastores.getLast().queryEngine().serverTls());
            withMetastore.put(kind, fixture.clusterStorage.metastores.getLast().tls() != null);
            found.put(kind, engines.queryEngineCluster(id).orElseThrow());
            runner.jobs.stream().filter(job -> args.equals(job.command())).findFirst().ifPresent(job -> servers.put(
                    kind, job.environment().getOrDefault(EmrTrino.SERVER_VARIABLE,
                            job.environment().get(EmrPresto.SERVER_VARIABLE))));
        }

        // Trino or PrestoDB on a cluster whose primary node holds the certificates, with its YARN or, on Trino alone,
        // which runs none, with its metastore: its nodes serve HTTPS on 8446, where Floci's routes and its steps' CLI
        // reach it, at the primary node's name, which they are for. Not on a cluster without certificates, nor on one
        // whose own <engine>-config turns HTTPS off.
        assertEquals(List.of(true, true, true, false, false, false), List.copyOf(serverTls.values()));
        assertEquals(List.of(false, true, false, false, false, false), List.copyOf(withMetastore.values()));
        assertEquals(List.of(8446, 8446, 8446, 8889, 8889, 8889), found.values().stream()
                .map(EmrService.QueryEngineCluster::port).toList());
        assertEquals(List.of(true, true, true, false, false, false), found.values().stream()
                .map(EmrService.QueryEngineCluster::tls).toList());
        assertEquals("https://" + fixture.clusterStorage.hdfs.get(0).get(1) + ":8446", servers.get("trino"));
        assertEquals("https://" + fixture.clusterStorage.hdfs.get(1).get(1) + ":8446", servers.get("trino-alone"));
        assertEquals("https://" + fixture.clusterStorage.hdfs.get(2).get(1) + ":8446", servers.get("presto"));
        assertTrue(servers.get("no-certificates").matches("http://[^/]+:8889"), servers::toString);
        assertTrue(servers.get("https-off").matches("http://[^/]+:8889"), servers::toString);
        assertTrue(servers.get("presto-https-off").matches("http://[^/]+:8889"), servers::toString);
    }

    @Test
    void aClusterThatAddsHadoopToTrinoOrIsOfAnEarlierReleaseRunsHdfsAndYarnAsBefore() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        // "To add Hadoop and HDFS to a Trino cluster, these applications will need to be explicitly added to the list
        // of applications at cluster launch."
        EmrCluster withHadoop = cluster("trino-hadoop", true);
        withHadoop.setReleaseLabel("emr-7.14.0");
        withHadoop.setApplications("[{\"Name\": \"Trino\"}, {\"Name\": \"Hadoop\"}]");
        EmrCluster earlier = cluster("trino-7.13", true);
        earlier.setReleaseLabel("emr-7.13.0");
        earlier.setApplications(TRINO);

        withTrino.runJobFlow(withHadoop, REGION);
        withTrino.runJobFlow(earlier, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }

        assertEquals(List.of(true, true), fixture.clusterStorage.metastores.stream()
                .map(ClusterStorage.HiveMetastore::hdfs).toList());
        assertEquals(2, fixture.clusterStorage.yarns.size());
        // Their Trino's workers run on YARN's nodes.
        assertTrue(fixture.clusterStorage.metastores.stream()
                .allMatch(metastore -> metastore.queryEngine().ownNodes() == null));
    }

    @Test
    void aClusterWithTrinoAloneFromEmr714GivesItsTrinoItsNodesAsTheyAreWhenReadAndAResizeItsWorkers() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrCluster requested = cluster("trino", true);
        requested.setReleaseLabel("emr-7.14.0");
        requested.setApplications(TRINO);
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = withTrino.runJobFlow(requested, REGION);
        fixture.runStepThread();
        fixture.runStepThread();

        // Its core and task nodes run Trino's workers, and no YARN.
        ClusterStorage.QueryEngine trino = fixture.clusterStorage.metastores.get(0).queryEngine();
        assertEquals(List.of("1-1", "2-1"), trino.ownNodes().get().stream().map(ClusterStorage.Node::id).toList());
        assertEquals(List.of(), fixture.clusterStorage.yarns);
        String task = cluster.getInstanceGroups().get(2).getId();

        withTrino.modifyInstanceGroups(cluster.getId(), REGION,
                List.of(new EmrService.InstanceGroupModification(task, 2, null)));
        fixture.runStepThread();

        // Its workers follow its nodes, read as the storage brings them there.
        assertEquals(List.of(cluster.getId()), fixture.clusterStorage.trinoResizes);
        assertEquals(List.of(), fixture.clusterStorage.resizes);
        assertEquals(List.of("1-1", "2-1", "2-2"),
                trino.ownNodes().get().stream().map(ClusterStorage.Node::id).toList());
    }

    @Test
    void theNodesOfATrinoAloneRunTheBootstrapActionsAsThemselvesAndItsWorkersCopyFromWhatTheyLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrap.outcomes = ran -> BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrService withTrino = bootstrapping.withTrino();
        EmrCluster requested = bootstrapped(cluster("trino", true));
        requested.setReleaseLabel("emr-7.14.0");
        requested.setApplications(TRINO);
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        String id = withTrino.runJobFlow(requested, REGION).getId();

        while (bootstrapping.stepThreadsWaiting() > 0) {
            bootstrapping.runStepThread();
        }

        // Each node as itself, as on a cluster whose nodes run YARN.
        Map<String, String> roles = new HashMap<>();
        bootstrap.bootstraps.forEach(ran -> roles.put(String.valueOf(ran.node()), ran.instanceRole()));
        assertEquals(Map.of("null", "MASTER", "1-1", "CORE", "2-1", "TASK"), roles);
        assertEquals(List.of("sha256:" + id + "-1-1", "sha256:" + id + "-2-1"), bootstrapping.clusterStorage.metastores
                .get(0).queryEngine().workers(null).stream().map(ClusterStorage.Node::image).toList());
    }

    @Test
    void aStepOnAClusterWithTrinoAloneWhereFlociRunsNoTrinoGetsTheClustersVolumesAlone() {
        fixture.clusterStorage.ownNetwork = true;
        EmrStep step = sparkStep("ls", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "ls"));
        EmrCluster requested = cluster("trino", true, step);
        requested.setReleaseLabel("emr-7.14.0");
        requested.setApplications(TRINO);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // No HDFS, and no metastore, which Floci runs for its Trino.
        assertEquals(List.of(), fixture.clusterStorage.hdfs);
        assertEquals(new SparkJobRunner.Storage(cluster.getId() + "-home", cluster.getId() + "-mnt"),
                runner.jobs.get(0).storage());
    }

    @Test
    void aStepOnAClusterWithTrinoAloneWhereFlociRunsNoTrinoStillJoinsTheNetworkOfItsInstanceMetadata() {
        fixture.clusterStorage.ownNetwork = true;
        fixture.clusterStorage.metadata = true;
        EmrStep step = sparkStep("ls", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "ls"));
        EmrCluster requested = cluster("trino", true, step);
        requested.setReleaseLabel("emr-7.14.0");
        requested.setApplications(TRINO);
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // No HDFS, but the cluster's network, where the step reads its primary node's metadata, as on any cluster.
        assertEquals(List.of(), fixture.clusterStorage.hdfs);
        assertEquals(new SparkJobRunner.Storage(cluster.getId() + "-home", cluster.getId() + "-mnt")
                .withMetadata(EmrServiceFixture.RecordingStorage.HDFS_NETWORK, "169.254.0.1"),
                runner.jobs.get(0).storage());
    }

    @Test
    void aClusterWithHbaseRunsItWithItsClassificationsAndItsStepsHbaseShellReachesIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHbase = fixture.withHbase();
        EmrStep step = sparkStep("hbase", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "echo list | hbase shell -n"));
        EmrCluster requested = cluster("hbase", true, step);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations("[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"60\"}}, {\"Classification\": \"hbase-log4j2\", "
                + "\"Properties\": {\"logger.zk.level\": \"WARN\"}}, {\"Classification\": \"hbase-env\", "
                + "\"Configurations\": [{\"Classification\": \"export\", \"Properties\": "
                + "{\"HBASE_HEAPSIZE\": \"1g\"}}]}, {\"Classification\": \"zookeeper-config\", \"Properties\": "
                + "{\"maxClientCnxns\": \"100\"}}]");
        EmrCluster cluster = withHbase.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // Its image has HBase and ZooKeeper, and its nodes run them with its classifications.
        assertEquals(List.of(true), fixture.releaseImages.hbase);
        assertEquals(new ClusterStorage.Hbase(Map.of("hbase.regionserver.handler.count", "60"),
                Map.of("logger.zk.level", "WARN"), Map.of("HBASE_HEAPSIZE", "1g"), Map.of("maxClientCnxns", "100")),
                fixture.clusterStorage.yarns.get(0).hbase());
        // Its step's hbase reaches ZooKeeper on the primary node, with the cluster's site and log properties.
        Map<String, String> environment = runner.jobs.get(0).environment();
        String host = EmrService.masterPrivateDnsName(cluster);
        assertTrue(environment.get(EmrHbase.SITE_VARIABLE).contains(
                "<property><name>hbase.zookeeper.quorum</name><value>" + host + "</value></property>"));
        assertTrue(environment.get(EmrHbase.SITE_VARIABLE).contains(
                "<property><name>hbase.regionserver.handler.count</name><value>60</value></property>"));
        assertEquals("logger.zk.level = WARN", environment.get(EmrHbase.LOG4J2_VARIABLE));
        assertEquals("1g", environment.get("HBASE_HEAPSIZE"));
    }

    @Test
    void aClustersHbaseRunsWithItsMasterGroupsConfigurationsOnThePrimaryNodeAndItsCoreGroupsOnTheCoreNodes() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHbase = fixture.withHbase();
        EmrStep step = sparkStep("hbase", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "echo list | hbase shell -n"));
        EmrCluster requested = cluster("hbase", true, step);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations("[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"60\", \"hbase.rpc.timeout\": \"90000\"}}]");
        EmrInstanceGroup master = group("MASTER", 1);
        master.setConfigurations("[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"70\"}}]");
        EmrInstanceGroup task = group("TASK", 1);
        task.setConfigurations("[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"80\"}}]");
        requested.setInstanceGroups(new ArrayList<>(List.of(master, group("CORE", 1), task)));
        EmrCluster cluster = withHbase.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The primary node's master, and the step, which runs there, take its master group's over the cluster's.
        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        assertEquals(Map.of("hbase.regionserver.handler.count", "70", "hbase.rpc.timeout", "90000"),
                yarn.hbase().site());
        assertTrue(runner.jobs.get(0).environment().get(EmrHbase.SITE_VARIABLE).contains(
                "<property><name>hbase.regionserver.handler.count</name><value>70</value></property>"));
        // The core node's region server the cluster's, as its group has none; a task node runs none.
        assertEquals(List.of("1-1", "2-1"), yarn.nodes().stream().map(ClusterStorage.Node::id).toList());
        assertEquals(Map.of("hbase.regionserver.handler.count", "60", "hbase.rpc.timeout", "90000"),
                yarn.nodes().get(0).hbase().site());
        assertNull(yarn.nodes().get(1).hbase());

        // Its HBase's start as the cluster becomes ready.
        runStepThreads();
        String core = cluster.getInstanceGroups().get(1).getId();
        withHbase.modifyInstanceGroups(cluster.getId(), REGION, List.of(new EmrService.InstanceGroupModification(core,
                null, "[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"90\"}}]", null)));
        runStepThreads();

        // A reconfiguration of its core group reaches its nodes as a resize does, its region server taking the
        // group's over the cluster's; one that makes them the primary node's leaves it to that.
        ClusterStorage.Node node = fixture.clusterStorage.resizes.get(0).nodes().get(0);
        assertEquals(Map.of("hbase.regionserver.handler.count", "90", "hbase.rpc.timeout", "90000"),
                node.hbase().site());
        withHbase.modifyInstanceGroups(cluster.getId(), REGION, List.of(new EmrService.InstanceGroupModification(core,
                null, "[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"70\"}}]", null)));
        runStepThreads();
        assertNull(fixture.clusterStorage.resizes.get(1).nodes().get(0).hbase());
    }

    // Runs each step thread waiting, and those they start, up to ten.
    private void runStepThreads() {
        for (int k = 0; k < 10 && fixture.stepThreadsWaiting() > 0; k++) {
            fixture.runStepThread();
        }
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aCoreGroupsRegionServerKeepsItsClustersHbaseWhereThePrimaryNodeSaysItKeepsItsData() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHbase = fixture.withHbase();
        EmrCluster requested = cluster("hbase-s3", true, sparkStep("hbase", "CONTINUE"));
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations(HBASE_ON_S3);
        EmrInstanceGroup core = group("CORE", 1);
        core.setConfigurations("[{\"Classification\": \"hbase\", \"Properties\": {\"hbase.emr.storageMode\": "
                + "\"hdfs\"}}, {\"Classification\": \"hbase-site\", \"Properties\": {\"hbase.rootdir\": "
                + "\"s3://other/hbase/\", \"hbase.regionserver.handler.count\": \"90\"}}]");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), core)));
        withHbase.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // Its own handlers, on S3 at the cluster's root folder, as HBase's master and every region server share it.
        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        ClusterStorage.Hbase regionServer = yarn.nodes().get(0).hbase();
        assertEquals(Map.of("hbase.rootdir", "s3://tables/hbase/", "hbase.regionserver.handler.count", "90"),
                regionServer.site());
        assertTrue(regionServer.s3());
        assertEquals(yarn.hbase().role(), regionServer.role());
    }

    @Test
    void aClustersTrinoCoordinatorRunsWithItsMasterGroupsConfigurationsAndEachWorkerWithItsNodesGroups() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrStep query = sparkStep("query", "CONTINUE");
        query.setArgs(List.of("trino-cli", "--execute", "SHOW CATALOGS"));
        EmrCluster requested = cluster("trino", true, query);
        requested.setApplications(TRINO);
        requested.setConfigurations("[{\"Classification\": \"trino-config\", \"Properties\": "
                + "{\"query.max-memory-per-node\": \"1GB\"}}]");
        EmrInstanceGroup master = group("MASTER", 1);
        master.setConfigurations("[{\"Classification\": \"trino-config\", \"Properties\": "
                + "{\"http-server.http.port\": \"8890\"}}]");
        EmrInstanceGroup task = group("TASK", 1);
        task.setConfigurations("[{\"Classification\": \"trino-config\", \"Properties\": "
                + "{\"query.max-memory-per-node\": \"2GB\"}}]");
        requested.setInstanceGroups(new ArrayList<>(List.of(master, group("CORE", 1), task)));
        EmrCluster cluster = withTrino.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The coordinator on the primary node, which the step's CLI reaches at the port its master group names.
        assertEquals(Map.of("query.max-memory-per-node", "1GB", "http-server.http.port", "8890"),
                fixture.clusterStorage.metastores.get(0).queryEngine().config());
        String host = fixture.clusterStorage.hdfs.get(0).get(1);
        assertEquals("http://" + host + ":8890", runner.jobs.get(0).environment().get("FLOCI_TRINO_SERVER"));
        assertEquals(8890, withTrino.queryEngineCluster(cluster.getId()).orElseThrow().port());
        // A worker runs with its node's group's over the cluster's: the core node's, whose group has none, the
        // cluster's alone, as the coordinator's are not; the task node's, its group's.
        List<ClusterStorage.Node> nodes = fixture.clusterStorage.yarns.get(0).nodes();
        assertEquals(Map.of("query.max-memory-per-node", "1GB"), nodes.get(0).engine().config());
        assertEquals(Map.of("query.max-memory-per-node", "2GB"), nodes.get(1).engine().config());
        assertNull(nodes.get(1).hbase());
    }

    @Test
    void aClusterOfInstanceFleetsRunsHbaseWithTheConfigurationsOfTheInstanceTypeEachFleetsNodesAre() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHbase = fixture.withHbase();
        EmrStep step = sparkStep("hbase", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "echo list | hbase shell -n"));
        EmrCluster requested = cluster("hbase", true, step);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations("[{\"Classification\": \"hbase-site\", \"Properties\": "
                + "{\"hbase.regionserver.handler.count\": \"60\", \"hbase.rpc.timeout\": \"90000\"}}]");
        // The core fleet's nodes are its first instance type's, as Floci provisions them; its second's are not run.
        requested.setInstanceFleets(new ArrayList<>(List.of(
                typedFleet("MASTER", List.of("m5.xlarge"), handlers("m5.xlarge", "70")),
                typedFleet("CORE", List.of("m5.xlarge", "r5.xlarge"),
                        handlers("m5.xlarge", "90") + ", " + handlers("r5.xlarge", "100")))));
        EmrCluster cluster = withHbase.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The primary node's master, and the step, take the master fleet's instance type's over the cluster's.
        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        assertEquals(Map.of("hbase.regionserver.handler.count", "70", "hbase.rpc.timeout", "90000"),
                yarn.hbase().site());
        assertTrue(runner.jobs.get(0).environment().get(EmrHbase.SITE_VARIABLE).contains(
                "<property><name>hbase.regionserver.handler.count</name><value>70</value></property>"));
        assertEquals(Map.of("hbase.regionserver.handler.count", "90", "hbase.rpc.timeout", "90000"),
                yarn.nodes().get(0).hbase().site());

        // Its HBase's start as the cluster becomes ready.
        runStepThreads();
        String core = cluster.getInstanceFleets().get(1).getId();
        withHbase.modifyInstanceFleet(cluster.getId(), core, new EmrService.InstanceFleetModification(null, null,
                null, "[" + handlers("r5.xlarge", "100") + ", " + handlers("m5.xlarge", "95") + "]",
                List.of("r5.xlarge", "m5.xlarge"), null));
        runStepThreads();

        // A reconfiguration of the core fleet reaches its nodes as a resize does: they take the config of their own
        // instance type, whatever order the request names the fleet's instance types in.
        assertEquals(Map.of("hbase.regionserver.handler.count", "95", "hbase.rpc.timeout", "90000"),
                fixture.clusterStorage.resizes.get(0).nodes().get(0).hbase().site());
        // The master fleet's, as they were, leave the primary node as it is.
        String masterFleet = cluster.getInstanceFleets().get(0).getId();
        int started = fixture.clusterStorage.yarns.size();
        withHbase.modifyInstanceFleet(cluster.getId(), masterFleet, new EmrService.InstanceFleetModification(null,
                null, null, "[" + handlers("m5.xlarge", "70") + "]", List.of("m5.xlarge"), null));
        runStepThreads();
        assertEquals(started, fixture.clusterStorage.yarns.size());
        withHbase.modifyInstanceFleet(cluster.getId(), masterFleet, new EmrService.InstanceFleetModification(null,
                null, null, "[" + handlers("m5.xlarge", "75") + "]", List.of("m5.xlarge"), null));
        runStepThreads();

        // The master fleet's, the primary node, brought to them as a master group's reconfiguration brings it.
        List<ClusterStorage.Yarn> yarns = fixture.clusterStorage.yarns;
        assertTrue(yarns.size() > started);
        assertEquals(Map.of("hbase.regionserver.handler.count", "75", "hbase.rpc.timeout", "90000"),
                yarns.get(yarns.size() - 1).hbase().site());
    }

    @Test
    void aTrinoWorkerOnAnInstanceFleetRunsWithTheConfigurationsOfItsInstanceType() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrStep query = sparkStep("query", "CONTINUE");
        query.setArgs(List.of("trino-cli", "--execute", "SHOW CATALOGS"));
        EmrCluster requested = cluster("trino", true, query);
        requested.setApplications(TRINO);
        requested.setConfigurations("[{\"Classification\": \"trino-config\", \"Properties\": "
                + "{\"query.max-memory-per-node\": \"1GB\"}}]");
        List<String> m5 = List.of("m5.xlarge");
        requested.setInstanceFleets(new ArrayList<>(List.of(
                typedFleet("MASTER", m5, "{\"InstanceType\": \"m5.xlarge\"}"),
                typedFleet("CORE", m5, "{\"InstanceType\": \"m5.xlarge\"}"),
                typedFleet("TASK", m5, "{\"InstanceType\": \"m5.xlarge\", \"Configurations\": [{\"Classification\": "
                        + "\"trino-config\", \"Properties\": {\"query.max-memory-per-node\": \"2GB\"}}]}"))));
        withTrino.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // The coordinator and the core node's worker, whose instance types' configs have none, the cluster's; the
        // task node's worker, its instance type's.
        assertEquals(Map.of("query.max-memory-per-node", "1GB"),
                fixture.clusterStorage.metastores.get(0).queryEngine().config());
        List<ClusterStorage.Node> nodes = fixture.clusterStorage.yarns.get(0).nodes();
        assertNull(nodes.get(0).engine());
        assertEquals(Map.of("query.max-memory-per-node", "2GB"), nodes.get(1).engine().config());
    }

    // An instance type config giving HBase's region servers that many handlers.
    private static String handlers(String instanceType, String count) {
        return "{\"InstanceType\": \"" + instanceType + "\", \"Configurations\": [{\"Classification\": "
                + "\"hbase-site\", \"Properties\": {\"hbase.regionserver.handler.count\": \"" + count + "\"}}]}";
    }

    @Test
    void aClusterWithHbaseOnS3RunsItThereAndItsStepsReachFlocisS3WhereTheirEnvironmentSays() {
        IamService iam = instanceProfileIam();
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, iam);
        withIam.clusterStorage.ownNetwork = true;
        EmrService withHbase = withIam.withHbase();
        EmrStep step = sparkStep("hbase", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "echo list | hbase shell -n"));
        EmrCluster requested = cluster("hbase-s3", true, step);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations(HBASE_ON_S3);
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        withHbase.runJobFlow(requested, REGION);

        withIam.runStepThread();

        // Its daemons reach S3 as the cluster's instance profile's role.
        assertEquals(List.of(true), withIam.releaseImages.hbase);
        assertEquals(new ClusterStorage.Hbase(Map.of("hbase.rootdir", "s3://tables/hbase/"), Map.of(), Map.of(),
                Map.of(), true, "arn:aws:iam::" + ACCOUNT + ":role/emr-ec2"),
                withIam.clusterStorage.yarns.get(0).hbase());
        // Its step's hbase finds its root folder there, and Floci's S3 where the step's environment says it reaches it.
        String site = runner.jobs.get(0).environment().get(EmrHbase.SITE_VARIABLE);
        assertTrue(site.contains("<property><name>hbase.rootdir</name><value>s3://tables/hbase/</value></property>"));
        assertTrue(site.contains(
                "<property><name>fs.s3a.endpoint</name><value>${env.AWS_ENDPOINT_URL}</value></property>"));
        assertTrue(site.contains(
                "<property><name>fs.s3a.endpoint.region</name><value>${env.AWS_REGION}</value></property>"));
    }

    @Test
    void hbaseOnS3WritesEncryptedAsTheClustersSecurityConfigurationSaysWithTheClustersOwnSettingsInTheirPlace() {
        IamService iam = instanceProfileIam();
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, iam);
        withIam.clusterStorage.ownNetwork = true;
        EmrService withHbase = withIam.withHbase();
        withHbase.createSecurityConfiguration("s3-kms", """
                {"EncryptionConfiguration": {"EnableAtRestEncryption": true,
                  "AtRestEncryptionConfiguration": {"S3EncryptionConfiguration": {"EncryptionMode": "SSE-KMS",
                    "AwsKmsKey": "arn:aws:kms:us-east-1:111122223333:key/cluster",
                    "Overrides": [{"BucketName": "logs", "EncryptionMode": "SSE-S3"}]}}}}""", REGION);
        EmrStep step = sparkStep("hbase", "CONTINUE");
        step.setArgs(List.of("bash", "-c", "echo list | hbase shell -n"));
        EmrCluster requested = cluster("hbase-s3", true, step);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations(HBASE_ON_S3.replace("[{", "[{\"Classification\": \"core-site\", \"Properties\": "
                + "{\"fs.s3a.encryption.key\": \"arn:aws:kms:us-east-1:111122223333:key/own\"}}, {"));
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        requested.setSecurityConfiguration("s3-kms");
        withHbase.runJobFlow(requested, REGION);

        withIam.runStepThread();

        // Its daemons' hbase-site, where their S3A settings are, has the security configuration's, the cluster's own
        // key in place of its key, before the cluster's hbase-site.
        assertEquals(List.of("fs.s3a.encryption.algorithm", "fs.s3a.encryption.key",
                "fs.s3a.bucket.logs.encryption.algorithm", "fs.s3a.bucket.logs.encryption.key", "hbase.rootdir"),
                List.copyOf(withIam.clusterStorage.yarns.get(0).hbase().site().keySet()));
        Map<String, String> site = withIam.clusterStorage.yarns.get(0).hbase().site();
        assertEquals("SSE-KMS", site.get("fs.s3a.encryption.algorithm"));
        assertEquals("arn:aws:kms:us-east-1:111122223333:key/own", site.get("fs.s3a.encryption.key"));
        assertEquals("AES256", site.get("fs.s3a.bucket.logs.encryption.algorithm"));
        assertEquals(" ", site.get("fs.s3a.bucket.logs.encryption.key"));
        // Its step's hbase too, the blank key kept in the file, as Hadoop keeps a blank value where it drops an empty
        // one.
        String stepSite = runner.jobs.get(0).environment().get(EmrHbase.SITE_VARIABLE);
        assertTrue(stepSite.contains(
                "<property><name>fs.s3a.bucket.logs.encryption.key</name><value> </value></property>"));
    }

    @Test
    void aClusterWithHbaseOnS3OnAnEarlierReleaseRunsNoneAndItsHostSaysWhy() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHbase = fixture.withHbase();
        EmrCluster requested = cluster("hbase-s3", true, sparkStep("ls", "CONTINUE"));
        requested.setReleaseLabel("emr-6.14.0");
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"HBase\"}]");
        requested.setConfigurations(HBASE_ON_S3);
        String id = withHbase.runJobFlow(requested, REGION).getId();

        fixture.runStepThread();

        // Nothing of it: its image has no HBase, and its nodes run none.
        assertEquals(List.of(false), fixture.releaseImages.hbase);
        assertNull(fixture.clusterStorage.yarns.get(0).hbase());
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, id, "WAITING",
                EmrHbase.MASTER_UI_PORT, String.format(EmrClusterHostRoutes.NOT_RUN, id, "HBase",
                        String.format(EmrHbase.RELEASE_HADOOP_REFUSED, "emr-6.14.0")))), withHbase.hbaseCluster(id));
    }

    @Test
    void aClustersHbaseIsFoundByItsIdAtItsMastersWebPort() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHbase = fixture.withHbase();
        EmrCluster hbase = cluster("hbase", true);
        hbase.setApplications("[{\"Name\": \"HBase\"}]");
        String hbaseId = withHbase.runJobFlow(hbase, REGION).getId();
        EmrCluster hive = cluster("hive", true);
        hive.setApplications("[{\"Name\": \"Hive\"}]");
        String hiveId = withHbase.runJobFlow(hive, REGION).getId();

        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, hbaseId, "WAITING",
                EmrHbase.MASTER_UI_PORT, null)), withHbase.hbaseCluster(hbaseId));
        assertEquals(Optional.empty(), withHbase.hbaseCluster(hiveId));
        assertEquals(Optional.empty(), withHbase.hbaseCluster("j-NOSUCHCLUSTER"));
        // At the master's web port its hbase-site names.
        EmrCluster moved = cluster("moved", true);
        moved.setApplications("[{\"Name\": \"HBase\"}]");
        moved.setConfigurations("""
                [{"Classification": "hbase-site", "Properties": {"hbase.master.info.port": "16011"}}]""");
        String movedId = withHbase.runJobFlow(moved, REGION).getId();
        assertEquals(16011, withHbase.hbaseCluster(movedId).orElseThrow().port());
        // With Floci's HBase off, or on a network its steps share, it runs none.
        assertEquals(Optional.empty(), service.hbaseCluster(hbaseId));
        fixture.clusterStorage.ownNetwork = false;
        assertEquals(Optional.empty(), withHbase.hbaseCluster(hbaseId));
    }

    @Test
    void aClustersHbaseWebInterfaceIsReachedByNoOneWithIamEnforcementOnAsItTakesNoCredentials() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService enforced = fixture.withHbase(true);
        EmrCluster hbase = cluster("hbase", true);
        hbase.setApplications("[{\"Name\": \"HBase\"}]");
        String hbaseId = enforced.runJobFlow(hbase, REGION).getId();

        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, hbaseId, "WAITING",
                EmrHbase.MASTER_UI_PORT, String.format(EmrHbase.UI_REFUSED, hbaseId))), enforced.hbaseCluster(hbaseId));
    }

    @Test
    void aClusterWithHbaseRunsNoneWhereFlocisHbaseIsOffAndStartsAsItBecomesReadyWhereItIsOn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster off = cluster("hbase-off", true, sparkStep("ls", "CONTINUE"));
        off.setApplications("[{\"Name\": \"HBase\"}]");
        service.runJobFlow(off, REGION);
        fixture.runStepThread();
        assertEquals(List.of(false), fixture.releaseImages.hbase);
        assertNull(fixture.clusterStorage.yarns.get(0).hbase());
        assertFalse(runner.jobs.get(0).environment().containsKey(EmrHbase.SITE_VARIABLE));

        // With no step, its primary node, and HBase on it, start as the cluster becomes ready, as EMR's run once it is
        // up.
        EmrCluster on = cluster("hbase-on", true);
        on.setApplications("[{\"Name\": \"HBase\"}]");
        fixture.withHbase().runJobFlow(on, REGION);

        // On a thread of its own, which starts the node as an application UI link does, by running nothing on it.
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        assertEquals(List.of("true"), runner.jobs.get(1).command());
    }

    @Test
    void aClusterWithPhoenixRunsItOnItsHbaseAndItsStepsThinClientReachesThePrimaryNodesQueryServer() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withPhoenix = fixture.withPhoenix(false);
        EmrStep step = sparkStep("phoenix", "CONTINUE");
        // The thin client's own default URL, the loopback's port 8765.
        step.setArgs(List.of("/usr/lib/phoenix/bin/sqlline-thin.py", "/tmp/q.sql"));
        EmrCluster requested = cluster("phoenix", true, step);
        // Phoenix alone, which EMR installs HBase's components with.
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Phoenix\"}]");
        requested.setConfigurations("[{\"Classification\": \"phoenix-hbase-site\", \"Properties\": "
                + "{\"phoenix.schema.isNamespaceMappingEnabled\": \"true\"}}, {\"Classification\": "
                + "\"phoenix-log4j2\", \"Properties\": {\"logger.pqs.level\": \"DEBUG\"}}]");
        EmrCluster cluster = withPhoenix.runJobFlow(requested, REGION);

        fixture.runStepThread();

        // Its image has HBase and Phoenix, and its nodes run them with its classifications.
        assertEquals(List.of(true), fixture.releaseImages.hbase);
        assertEquals(List.of(true), fixture.releaseImages.phoenix);
        assertEquals(new ClusterStorage.Phoenix(Map.of("phoenix.schema.isNamespaceMappingEnabled", "true"),
                Map.of("logger.pqs.level", "DEBUG")), fixture.clusterStorage.yarns.get(0).hbase().phoenix());
        // Its step's clients read the cluster's phoenix-hbase-site after its hbase-site, and its thin client reaches
        // the Query Server on the primary node for the loopback its URL names.
        Map<String, String> environment = runner.jobs.get(0).environment();
        String host = EmrService.masterPrivateDnsName(cluster);
        assertTrue(environment.get(EmrHbase.SITE_VARIABLE).contains(
                "<property><name>phoenix.schema.isNamespaceMappingEnabled</name><value>true</value></property>"));
        assertTrue(environment.get(EmrHbase.SITE_VARIABLE).contains("<property><name>hbase.regionserver.wal.codec"
                + "</name><value>org.apache.hadoop.hbase.regionserver.wal.IndexedWALEditCodec</value></property>"));
        assertEquals(host, environment.get(EmrPhoenix.HOST_VARIABLE));
    }

    @Test
    void aClusterWithPhoenixRunsHbaseAloneWhereFlocisPhoenixIsOff() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("phoenix-off", true, sparkStep("ls", "CONTINUE"));
        requested.setApplications("[{\"Name\": \"HBase\"}, {\"Name\": \"Phoenix\"}]");
        EmrService withHbase = fixture.withHbase();
        String id = withHbase.runJobFlow(requested, REGION).getId();

        fixture.runStepThread();

        assertEquals(List.of(true), fixture.releaseImages.hbase);
        assertEquals(List.of(false), fixture.releaseImages.phoenix);
        assertNull(fixture.clusterStorage.yarns.get(0).hbase().phoenix());
        assertFalse(runner.jobs.get(0).environment().containsKey(EmrPhoenix.HOST_VARIABLE));
        assertFalse(runner.jobs.get(0).environment().get(EmrHbase.SITE_VARIABLE).contains("wal.codec"));
        assertEquals(Optional.empty(), withHbase.phoenixCluster(id));
    }

    @Test
    void aClustersQueryServerIsFoundByItsIdAtItsPortAndReachedByNoOneWithIamEnforcementOn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withPhoenix = fixture.withPhoenix(false);
        EmrCluster phoenix = cluster("phoenix", true);
        phoenix.setApplications("[{\"Name\": \"Phoenix\"}]");
        String phoenixId = withPhoenix.runJobFlow(phoenix, REGION).getId();
        EmrCluster hbase = cluster("hbase", true);
        hbase.setApplications("[{\"Name\": \"HBase\"}]");
        String hbaseId = withPhoenix.runJobFlow(hbase, REGION).getId();
        EmrCluster moved = cluster("moved", true);
        moved.setApplications("[{\"Name\": \"Phoenix\"}]");
        moved.setConfigurations("""
                [{"Classification": "phoenix-hbase-site", "Properties": {"phoenix.queryserver.http.port": "8770"}}]""");
        String movedId = withPhoenix.runJobFlow(moved, REGION).getId();

        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, phoenixId, "WAITING",
                EmrPhoenix.QUERY_SERVER_PORT, null)), withPhoenix.phoenixCluster(phoenixId));
        // At the port its phoenix-hbase-site names; none on a cluster with HBase alone.
        assertEquals(8770, withPhoenix.phoenixCluster(movedId).orElseThrow().port());
        assertEquals(Optional.empty(), withPhoenix.phoenixCluster(hbaseId));
        assertEquals(Optional.empty(), withPhoenix.phoenixCluster("j-NOSUCHCLUSTER"));
        // It takes no credentials.
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, phoenixId, "WAITING",
                EmrPhoenix.QUERY_SERVER_PORT, String.format(EmrPhoenix.SERVER_REFUSED, phoenixId))),
                fixture.withPhoenix(true).phoenixCluster(phoenixId));
        // On a network its steps share, it runs none.
        fixture.clusterStorage.ownNetwork = false;
        assertEquals(Optional.empty(), withPhoenix.phoenixCluster(phoenixId));
    }

    @Test
    void aServerOnThePrimaryNodeIsReachedAtTheNodesBindingOfItsPortOnceItAnswersThere() throws IOException {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Livy\"}]");
        String id = withLivy.runJobFlow(requested, REGION).getId();
        HttpServer livy = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        livy.createContext("/version", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        livy.start();
        try {
            ContainerLifecycleManager.EndpointInfo node = new ContainerLifecycleManager.EndpointInfo(
                    livy.getAddress().getHostString(), livy.getAddress().getPort());
            List<Optional<ContainerLifecycleManager.EndpointInfo>> reached = new ArrayList<>();
            runner.whileRunning = () -> {
                reached.add(withLivy.livyInterface(id));
                fixture.clusterStorage.webInterfaces.put(EmrLivy.PORT, node);
                reached.add(withLivy.livyInterface(id));
            };

            fixture.runStepThread();
            fixture.runStepThread();

            // Not where its run says it listens, where nothing answers, but at the primary node's binding of its port,
            // once the node publishes it.
            assertEquals(List.of(Optional.empty(), Optional.of(node)), reached);
        } finally {
            livy.stop(0);
        }
    }

    @Test
    void aServerServingHttpsIsReachedOnceItAnswersHttpsWithTheClustersCertificateAsItIs() throws Exception {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        createPemSecurityConfiguration(withLivy);
        // Its certificate, self-signed, names the primary node, not the address Floci reaches it at.
        HttpsServer livy = SelfSignedHttpsServers.started("ip-10-0-0-1.ec2.internal", 200);
        try {
            ContainerLifecycleManager.EndpointInfo node = new ContainerLifecycleManager.EndpointInfo(
                    livy.getAddress().getHostString(), livy.getAddress().getPort());
            fixture.clusterStorage.webInterfaces.put(EmrLivy.PORT, node);
            Map<String, Optional<ContainerLifecycleManager.EndpointInfo>> reached = new LinkedHashMap<>();
            for (String kind : List.of("https", "http")) {
                EmrCluster requested = cluster(kind, true);
                requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Livy\"}]");
                requested.setReleaseLabel("emr-7.5.0");
                if (kind.equals("https")) {
                    requested.setSecurityConfiguration("pem");
                }
                String id = withLivy.runJobFlow(requested, REGION).getId();
                runner.whileRunning = () -> reached.put(kind, withLivy.livyInterface(id));
                while (fixture.stepThreadsWaiting() > 0) {
                    fixture.runStepThread();
                }
            }

            // A Livy serving HTTPS is asked over it; one serving HTTP, over that, which the server does not answer.
            assertEquals(Optional.of(node), reached.get("https"));
            assertEquals(Optional.empty(), reached.get("http"));
        } finally {
            livy.stop(0);
        }
    }

    @Test
    void aClusterWithLivyRunsItsServerAsItBecomesReadyWithItsClassificationsAndStartsNoOtherWhileItRuns() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Livy\"}]");
        requested.setConfigurations("""
                [{"Classification": "livy-conf", "Properties": {"livy.server.port": "8999",
                  "livy.spark.deploy-mode": "cluster"}},
                 {"Classification": "livy-env", "Configurations": [{"Classification": "export",
                  "Properties": {"LIVY_SERVER_JAVA_OPTS": "-Xmx1g"}}]},
                 {"Classification": "livy-log4j", "Properties": {"log4j.logger.org.apache.livy": "DEBUG"}}]""");
        String id = withLivy.runJobFlow(requested, REGION).getId();
        AtomicInteger startsWhileRunning = new AtomicInteger(-1);
        List<Optional<?>> reachedWhileRunning = new ArrayList<>();
        List<Optional<EmrClusterHostRoutes.HostedCluster>> hostedWhileRunning = new ArrayList<>();
        runner.whileRunning = () -> {
            withLivy.startLivyServer(id);
            startsWhileRunning.set(fixture.stepThreadsWaiting());
            reachedWhileRunning.add(withLivy.livyInterface(id));
            hostedWhileRunning.add(withLivy.livyCluster(id));
        };

        // On a thread of its own, which runs the server as a command on the cluster, on another.
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of(EmrLivy.COMMAND_FOLDER + "/" + EmrLivy.COMMAND_NAME), job.command());
        assertEquals(List.of(true), fixture.releaseImages.livy);
        // It listens for Floci at the port its livy-conf names, with no time limit.
        assertEquals(8999, job.listenPort());
        assertEquals(Duration.ZERO, job.timeout());
        Map<String, String> environment = job.environment();
        assertEquals("livy.server.port = 8999\nlivy.spark.deploy-mode = cluster",
                environment.get(EmrLivy.CONF_VARIABLE));
        assertEquals("export LIVY_SERVER_JAVA_OPTS='-Xmx1g'", environment.get(EmrLivy.ENV_VARIABLE));
        assertEquals("log4j.logger.org.apache.livy = DEBUG", environment.get(EmrLivy.LOG4J_VARIABLE));
        assertEquals("8999", environment.get(EmrLivy.PORT_VARIABLE));
        // It runs on the primary node, whose name its sessions call it back at, and which publishes its port.
        assertTrue(job.primaryNode());
        assertEquals(fixture.clusterStorage.hdfs.get(0).get(1), environment.get(EmrLivy.HOST_VARIABLE));
        assertEquals(List.of(8999), fixture.clusterStorage.yarns.get(0).serverPorts());
        // While it runs another start starts none, and a server that does not answer where it listens is not reached.
        assertEquals(0, startsWhileRunning.get());
        assertEquals(List.of(Optional.empty()), reachedWhileRunning);
        assertEquals(List.of(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, id, "WAITING", 8999,
                null))), hostedWhileRunning);
    }

    @Test
    void aLivyServerThatEndsWhileItsClusterRunsDoesNotStartAgainAndItsHostSaysHow() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Livy\"}]");
        String id = withLivy.runJobFlow(requested, REGION).getId();
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);

        fixture.runStepThread();
        fixture.runStepThread();

        // A client of its host starts none, as it would end again, a container each time.
        assertEquals(Optional.empty(), withLivy.livyInterface(id));
        withLivy.startLivyServer(id);
        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, id, "WAITING",
                EmrLivy.PORT, String.format(EmrClusterHostRoutes.NOT_RUN, id, "Livy",
                        "its server exited with code 1"))), withLivy.livyCluster(id));
        // Once the cluster has ended its host says so instead.
        withLivy.terminateJobFlows(List.of(id));
        assertNull(withLivy.livyCluster(id).orElseThrow().refusal());
    }

    @Test
    void aLivyServerThatWasStoppedIsNotTakenForOneThatEndedAndStartsAgain() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Livy\"}]");
        String id = withLivy.runJobFlow(requested, REGION).getId();
        runner.outcome = SparkJobRunner.Outcome.halted();

        fixture.runStepThread();
        fixture.runStepThread();

        assertNull(withLivy.livyCluster(id).orElseThrow().refusal());
        withLivy.startLivyServer(id);
        assertEquals(1, fixture.stepThreadsWaiting());
    }

    @Test
    void aServerStoppedWithItsPrimaryNodeStartsAgainWithTheNodeAStepStartsInItsPlace() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Livy\"}]");
        String id = withLivy.runJobFlow(requested, REGION).getId();
        // Its server stops with the node it runs on.
        runner.outcome = SparkJobRunner.Outcome.halted();
        fixture.runStepThread();
        fixture.runStepThread();
        assertEquals(0, fixture.stepThreadsWaiting());

        // A step starts a node in its place, which starts the server again, on a thread of its own.
        runner.outcome = SparkJobRunner.Outcome.exitedWith(0);
        withLivy.addJobFlowSteps(id, List.of(sparkStep("after", "CONTINUE")));
        fixture.runLastStepThread();
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        assertEquals(List.of(true, false, true), runner.jobs.stream().map(SparkJobRunner.Job::primaryNode).toList());
    }

    @Test
    void aStepRunsWithItsMasterGroupsConfigurationsOverItsClustersAndThoseAReconfigurationGivesTheGroupAfter() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("groups", true, sparkStep("first", "CONTINUE"));
        requested.setConfigurations("""
                [{"Classification": "spark-defaults", "Properties": {"spark.driver.memory": "1g",
                  "spark.executor.memory": "2g"}}]""");
        EmrInstanceGroup master = group("MASTER", 1);
        master.setConfigurations("""
                [{"Classification": "spark-defaults", "Properties": {"spark.executor.memory": "4g"}}]""");
        // A core group's, which no step reads, as each runs on the primary node.
        EmrInstanceGroup core = group("CORE", 1);
        core.setConfigurations("""
                [{"Classification": "spark-defaults", "Properties": {"spark.executor.cores": "8"}}]""");
        requested.setInstanceGroups(new ArrayList<>(List.of(master, core)));
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();
        // Its new Configurations take the place of the group's old ones, the cluster's staying.
        service.modifyInstanceGroups(cluster.getId(), REGION, List.of(new EmrService.InstanceGroupModification(
                cluster.getInstanceGroups().get(0).getId(), null,
                "[{\"Classification\": \"spark-defaults\", \"Properties\": {\"spark.executor.cores\": \"2\"}}]",
                "OVERWRITE")));
        service.addJobFlowSteps(cluster.getId(), List.of(sparkStep("second", "CONTINUE")));
        fixture.runLastStepThread();

        Map<String, String> first = runner.jobs.get(0).sparkDefaults();
        assertEquals(List.of("1g", "4g"), List.of(first.get("spark.driver.memory"),
                first.get("spark.executor.memory")));
        assertNull(first.get("spark.executor.cores"));
        Map<String, String> second = runner.jobs.get(1).sparkDefaults();
        assertEquals(List.of("1g", "2g", "2"), List.of(second.get("spark.driver.memory"),
                second.get("spark.executor.memory"), second.get("spark.executor.cores")));
    }

    @Test
    void aReconfigurationOfItsMasterGroupStartsAgainEachServerWhoseSettingsItChangesAndNoOther() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService both = fixture.withZeppelin(true, false);
        EmrCluster requested = cluster("both", true);
        requested.setApplications("[{\"Name\": \"Livy\"}, {\"Name\": \"Zeppelin\"}]");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster cluster = both.runJobFlow(requested, REGION);
        String id = cluster.getId();
        String master = cluster.getInstanceGroups().get(0).getId();
        AtomicBoolean reconfigured = new AtomicBoolean();
        // Reconfigured while Livy's server, whose command runs first, runs, and Zeppelin's has started.
        runner.whileRunning = () -> {
            if (!reconfigured.getAndSet(true)) {
                both.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(master, null,
                        "[{\"Classification\": \"livy-conf\", \"Properties\": {\"livy.server.port\": \"8999\"}}]",
                        null)));
            }
        };

        // Each server's thread, then each one's command, Livy's first.
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();
        // The resize every ModifyInstanceGroups reaches the nodes with, the primary node brought to the new settings,
        // Livy's server, stopped, starting again on a thread of its own, and Livy's command, which Zeppelin's started
        // first, as each command does where a server has stopped (the thread of Livy's then starts none).
        assertEquals(4, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();

        assertEquals(List.of(EmrLivy.PORT, EmrZeppelin.PORT, 0, 8999),
                runner.jobs.stream().map(SparkJobRunner.Job::listenPort).toList());
        assertEquals(List.of("true"), runner.jobs.get(2).command());
        assertEquals(Set.of(runner.jobs.get(0).runId()), runner.stopped);
        // The node it runs on publishes its new port.
        assertTrue(fixture.clusterStorage.yarns.get(fixture.clusterStorage.yarns.size() - 1).serverPorts()
                .contains(8999));
        assertEquals("livy.server.port = 8999", runner.jobs.get(3).environment().get(EmrLivy.CONF_VARIABLE));
        assertEquals(8999, both.livyCluster(id).orElseThrow().port());
    }

    @Test
    void aServerAReconfigurationReplacesBeforeItsCommandRunsNeverStartsWithItsOldSettings() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Livy\"}]");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster cluster = withLivy.runJobFlow(requested, REGION);
        // Its server's thread hands its command to another, which has not run yet.
        fixture.runStepThread();

        withLivy.modifyInstanceGroups(cluster.getId(), REGION, List.of(new EmrService.InstanceGroupModification(
                cluster.getInstanceGroups().get(0).getId(), null,
                "[{\"Classification\": \"livy-conf\", \"Properties\": {\"livy.server.port\": \"8999\"}}]",
                null)));
        // As the Docker runner, which drops a stop that comes before the run is handed to it.
        runner.stopped.clear();
        fixture.runStepThread();
        // Cancelled, it starts again: the resize every ModifyInstanceGroups reaches the nodes with, the primary node
        // brought to the new settings, which starts the server first, and the server's own thread, which then starts
        // none; then the server's command.
        assertEquals(3, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();

        List<SparkJobRunner.Job> livy = runner.jobs.stream().filter(job -> job.listenPort() > 0).toList();
        assertEquals(List.of(EmrLivy.PORT, 8999), livy.stream().map(SparkJobRunner.Job::listenPort).toList());
        assertFalse(runner.driversStarted.contains(livy.get(0).runId()));
        assertTrue(runner.driversStarted.contains(livy.get(1).runId()));
    }

    @Test
    void aServerThatEndedStartsAgainOnceAReconfigurationOfItsMasterGroupChangesItsSettingsAndNotBefore() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster requested = cluster("livy", true);
        requested.setApplications("[{\"Name\": \"Livy\"}]");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster cluster = withLivy.runJobFlow(requested, REGION);
        String id = cluster.getId();
        String master = cluster.getInstanceGroups().get(0).getId();
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        fixture.runStepThread();
        fixture.runStepThread();

        // One that leaves its settings as they were starts none: the threads are the resize every
        // ModifyInstanceGroups reaches the nodes with, and the primary node brought to the new settings.
        withLivy.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(master, null,
                "[{\"Classification\": \"hive-site\", \"Properties\": {\"hive.exec.parallel\": \"true\"}}]",
                null)));
        assertEquals(2, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        assertEquals(0, fixture.stepThreadsWaiting());
        runner.outcome = SparkJobRunner.Outcome.exitedWith(0);
        withLivy.modifyInstanceGroups(id, REGION, List.of(new EmrService.InstanceGroupModification(master, null,
                "[{\"Classification\": \"livy-conf\", \"Properties\": {\"livy.server.port\": \"8999\"}}]",
                null)));
        // Its resize, the server's thread, which runs its command on another, and the primary node's.
        assertEquals(3, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();

        assertEquals(List.of(EmrLivy.PORT, 8999), runner.jobs.stream().filter(job -> job.listenPort() > 0)
                .map(SparkJobRunner.Job::listenPort).toList());
    }

    @Test
    void aClusterWithLivyRunsNoServerWhereFlocisLivyIsOffNorWithIamEnforcementOnWhereItsHostRefusesIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster off = cluster("livy-off", true);
        off.setApplications("[{\"Name\": \"Livy\"}]");
        String offId = service.runJobFlow(off, REGION).getId();
        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(Optional.empty(), service.livyCluster(offId));

        // It takes no credentials.
        EmrService enforced = fixture.withLivy(true);
        EmrCluster on = cluster("livy-enforced", true);
        on.setApplications("[{\"Name\": \"Livy\"}]");
        String onId = enforced.runJobFlow(on, REGION).getId();
        enforced.startLivyServer(onId);
        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, onId, "WAITING",
                EmrLivy.PORT, String.format(EmrLivy.SERVER_REFUSED, onId))), enforced.livyCluster(onId));

        // None on a cluster without Livy, nor on a network its steps share.
        EmrService withLivy = fixture.withLivy(false);
        EmrCluster spark = cluster("spark", true);
        spark.setApplications("[{\"Name\": \"Spark\"}]");
        String sparkId = withLivy.runJobFlow(spark, REGION).getId();
        withLivy.startLivyServer(sparkId);
        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(Optional.empty(), withLivy.livyCluster(sparkId));
        fixture.clusterStorage.ownNetwork = false;
        assertEquals(Optional.empty(), withLivy.livyCluster(onId));
    }

    @Test
    void aClusterWithZeppelinRunsItsServerAsItBecomesReadyWithItsClassifications() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withZeppelin = fixture.withZeppelin(false, false);
        EmrCluster requested = cluster("zeppelin", true);
        requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Zeppelin\"}]");
        requested.setConfigurations("""
                [{"Classification": "zeppelin-env", "Configurations": [{"Classification": "export",
                  "Properties": {"ZEPPELIN_PORT": "9002", "ZEPPELIN_MEM": "-Xmx2g"}}]},
                 {"Classification": "zeppelin-site", "Properties": {"zeppelin.server.port": "9001"}},
                 {"Classification": "spark-env", "Configurations": [{"Classification": "export",
                  "Properties": {"PYSPARK_PYTHON": "/usr/bin/python3.11"}}]}]""");
        String id = withZeppelin.runJobFlow(requested, REGION).getId();
        List<Optional<EmrClusterHostRoutes.HostedCluster>> hostedWhileRunning = new ArrayList<>();
        runner.whileRunning = () -> hostedWhileRunning.add(withZeppelin.zeppelinCluster(id));

        fixture.runStepThread();
        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of(EmrZeppelin.COMMAND_FOLDER + "/" + EmrZeppelin.COMMAND_NAME), job.command());
        assertTrue(job.runId().startsWith("zeppelin-" + id + "-"), job.runId());
        assertEquals(List.of(true), fixture.releaseImages.zeppelin);
        // It listens for Floci at the port its zeppelin-env names, ahead of its zeppelin-site's, with no time limit.
        assertEquals(9002, job.listenPort());
        assertEquals(Duration.ZERO, job.timeout());
        assertEquals(EmrZeppelin.site(Map.of("zeppelin.server.port", "9001"), false),
                job.environment().get(EmrZeppelin.SITE_VARIABLE));
        assertEquals("9002", job.environment().get(EmrZeppelin.PORT_VARIABLE));
        // Its Spark interpreter's spark-submit gets the cluster's spark-env, as a step does.
        assertEquals("/usr/bin/python3.11", job.environment().get("PYSPARK_PYTHON"));
        assertEquals(List.of(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, id, "WAITING", 9002,
                null))), hostedWhileRunning);
        // Its server is the cluster's Zeppelin's alone.
        assertEquals(Optional.empty(), withZeppelin.livyCluster(id));
    }

    @Test
    void aClusterWithLivyAndZeppelinRunsBothServersEachEndingOnItsOwn() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService both = fixture.withZeppelin(true, false);
        EmrCluster requested = cluster("both", true);
        requested.setApplications("[{\"Name\": \"Livy\"}, {\"Name\": \"Zeppelin\"}]");
        String id = both.runJobFlow(requested, REGION).getId();
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);

        // Each on a thread of its own, which runs its server as a command on the cluster, on another.
        assertEquals(2, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();
        fixture.runStepThread();

        assertEquals(List.of(List.of(EmrLivy.COMMAND_FOLDER + "/" + EmrLivy.COMMAND_NAME),
                List.of(EmrZeppelin.COMMAND_FOLDER + "/" + EmrZeppelin.COMMAND_NAME)),
                runner.jobs.stream().map(SparkJobRunner.Job::command).toList());
        assertEquals(String.format(EmrClusterHostRoutes.NOT_RUN, id, "Livy", "its server exited with code 1"),
                both.livyCluster(id).orElseThrow().refusal());
        assertEquals(String.format(EmrClusterHostRoutes.NOT_RUN, id, "Zeppelin", "its server exited with code 1"),
                both.zeppelinCluster(id).orElseThrow().refusal());
    }

    @Test
    void aClusterWithOozieRunsItsServerAsItBecomesReadyWithItsClassificationsAndItsNodesLetItActForItsUsers() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withOozie = fixture.withOozie(false);
        EmrCluster requested = cluster("oozie", true);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Spark\"}, {\"Name\": \"Oozie\"}]");
        requested.setConfigurations("""
                [{"Classification": "oozie-env", "Configurations": [{"Classification": "export",
                  "Properties": {"OOZIE_HEAPSIZE": "2048"}}]},
                 {"Classification": "oozie-site", "Properties": {"oozie.http.port": "11001",
                  "oozie.service.coord.check.maximum.frequency": "false"}},
                 {"Classification": "spark-env", "Configurations": [{"Classification": "export",
                  "Properties": {"PYSPARK_PYTHON": "/usr/bin/python3.11"}}]}]""");
        String id = withOozie.runJobFlow(requested, REGION).getId();
        List<Optional<EmrClusterHostRoutes.HostedCluster>> hostedWhileRunning = new ArrayList<>();
        runner.whileRunning = () -> hostedWhileRunning.add(withOozie.oozieCluster(id));

        fixture.runStepThread();
        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of(EmrOozie.COMMAND_FOLDER + "/" + EmrOozie.COMMAND_NAME), job.command());
        assertTrue(job.runId().startsWith("oozie-" + id + "-"), job.runId());
        assertEquals(List.of(true), fixture.releaseImages.oozie);
        // It listens for Floci at the port its oozie-site names, with no time limit.
        assertEquals(11001, job.listenPort());
        assertEquals(Duration.ZERO, job.timeout());
        // It runs on the primary node, which publishes its port, and its launchers call it back at the node's name;
        // the cluster's properties in its oozie-site's order.
        assertTrue(job.primaryNode());
        assertEquals(List.of(11001), fixture.clusterStorage.yarns.get(0).serverPorts());
        Map<String, String> oozieSite = new LinkedHashMap<>();
        oozieSite.put("oozie.http.port", "11001");
        oozieSite.put("oozie.service.coord.check.maximum.frequency", "false");
        assertEquals(EmrOozie.site(oozieSite, fixture.clusterStorage.hdfs.get(0).get(1), false),
                job.environment().get(EmrOozie.SITE_VARIABLE));
        assertEquals("export OOZIE_HEAPSIZE='2048'", job.environment().get(EmrOozie.ENV_VARIABLE));
        assertEquals("/user/oozie/share/lib", job.environment().get(EmrOozie.LIBPATH_VARIABLE));
        // Its launchers find Hadoop in the layout of the nodes of the cluster's release.
        assertEquals(EmrServerlessSparkRunner.siteProperty(EmrOozie.CLASSPATH_PROPERTY,
                EmrServerlessSparkRunner.yarnApplicationClassPath(job.releaseLabel())),
                job.environment().get(EmrOozie.YARN_SITE_VARIABLE));
        // Its Spark actions get the cluster's spark-env, as a step does.
        assertEquals("/usr/bin/python3.11", job.environment().get("PYSPARK_PYTHON"));
        assertEquals(List.of(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, id, "WAITING", 11001,
                null))), hostedWhileRunning);
        // The NameNode and the ResourceManager let its user act for those whose workflows it runs.
        assertEquals(EmrOozie.PROXY_USER, fixture.clusterStorage.yarns.get(0).coreSite());
        // Its server is the cluster's Oozie's alone.
        assertEquals(Optional.empty(), withOozie.zeppelinCluster(id));
    }

    @Test
    void aClusterWithHiveRunsItsHiveServer2AsAHiveCommandOnItsPrimaryNodeAsItBecomesReady() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("hive", true);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Hive\"}]");
        requested.setConfigurations("""
                [{"Classification": "hive-env", "Configurations": [{"Classification": "export",
                  "Properties": {"HADOOP_HEAPSIZE": "2048"}}]},
                 {"Classification": "hive-site", "Properties": {"hive.server2.thrift.port": "10010",
                  "hive.server2.enable.doAs": "false"}}]""");
        String id = service.runJobFlow(requested, REGION).getId();

        fixture.runStepThread();
        fixture.runStepThread();

        // EMR's hiveserver2, run as a Hive step's hive is, with Floci's settings, then the proxy users of the nodes'
        // core-site.xml, then the cluster's hive-site, and its hive-env's variables.
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(SparkJobRunner.Engine.HIVE, job.engine());
        assertEquals(List.of(EmrHiveServer2.COMMAND), job.command());
        assertTrue(job.runId().startsWith("hiveserver2-" + id + "-"), job.runId());
        List<String> arguments = new ArrayList<>(EmrServerlessSparkRunner.hiveSettings(EmrHiveServer2.PROXY_USER));
        arguments.addAll(List.of("--hiveconf", "hive.server2.thrift.port=10010", "--hiveconf",
                "hive.server2.enable.doAs=false"));
        assertEquals(arguments, job.application());
        // As the hive user, as on EMR, which the nodes and the metastore service let act for its users.
        assertEquals(Map.of("HIVESERVER2_HADOOP_OPTS", "-DHADOOP_USER_NAME=hive", "HADOOP_HEAPSIZE", "2048"),
                job.environment());
        assertEquals(EmrHiveServer2.PROXY_USER, fixture.clusterStorage.yarns.get(0).coreSite());
        // At the port its hive-site names, on the primary node, which publishes it, with no time limit.
        assertEquals(10010, job.listenPort());
        assertTrue(job.primaryNode());
        assertEquals(Duration.ZERO, job.timeout());
        assertEquals(List.of(10010), fixture.clusterStorage.yarns.get(0).serverPorts());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClustersHiveServer2ServesTlsWithItsPemCertificatesFromEmr690AndItsWebInterfaceFromEmr730() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHue = fixture.withHue(false);
        createPemSecurityConfiguration(withHue);
        Map<String, List<String>> settings = new LinkedHashMap<>();
        Map<String, Boolean> hueOverTls = new LinkedHashMap<>();
        Map<String, String> hueHiveConf = new LinkedHashMap<>();
        for (String release : List.of("emr-7.3.0", "emr-7.2.0", "emr-6.9.0", "emr-6.8.0", "own", "moved")) {
            EmrCluster requested = cluster(release, true);
            requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Hive\"}, {\"Name\": \"Hue\"}]");
            requested.setSecurityConfiguration("pem");
            if (release.startsWith("emr-")) {
                requested.setReleaseLabel(release);
            } else if (release.equals("own")) {
                requested.setConfigurations("""
                        [{"Classification": "hive-site", "Properties": {"hive.server2.use.SSL": "false"}}]""");
            } else {
                requested.setConfigurations("""
                        [{"Classification": "hue-ini", "Configurations": [{"Classification": "beeswax",
                          "Properties": {"hive_conf_dir": "/etc/own-hive"}}]}]""");
            }
            String id = withHue.runJobFlow(requested, REGION).getId();
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            settings.put(release, runner.jobs.stream().filter(job -> job.runId().startsWith("hiveserver2-" + id))
                    .findFirst().orElseThrow().application().stream()
                    .filter(argument -> argument.startsWith("hive.server2.")).toList());
            if (!release.startsWith("emr-6.")) {
                hueOverTls.put(release, hueOf(fixture.clusterStorage.yarns.getLast()).hiveServerTls());
                hueHiveConf.put(release, hueOf(fixture.clusterStorage.yarns.getLast()).hiveConf());
            }
        }

        // From emr-6.9.0 its Thrift service serves TLS, from emr-7.3.0 its web interface too, and Hue reaches it so.
        assertEquals(List.of("hive.server2.use.SSL=true", "hive.server2.webui.use.ssl=true"),
                settings.get("emr-7.3.0"));
        assertEquals(List.of("hive.server2.use.SSL=true"), settings.get("emr-7.2.0"));
        assertEquals(List.of("hive.server2.use.SSL=true"), settings.get("emr-6.9.0"));
        assertEquals(List.of(), settings.get("emr-6.8.0"));
        // The cluster's own hive-site takes the configuration's place.
        assertEquals("hive.server2.use.SSL=false", settings.get("own").getFirst());
        assertEquals(Map.of("emr-7.3.0", true, "emr-7.2.0", true, "own", false, "moved", true), hueOverTls);
        // Hue reads the hive-site.xml that says so in the folder its hue-ini names, else in Hive's.
        assertEquals(Map.of("emr-7.3.0", EmrHue.HIVE_CONF, "emr-7.2.0", EmrHue.HIVE_CONF, "own", EmrHue.HIVE_CONF,
                "moved", "/etc/own-hive"), hueHiveConf);
    }

    @Test
    void aClustersMetastoreServesTlsWithItsPemCertificatesFromEmr730ItsSparkReachingItSoFromEmr740() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService engines = fixture.withEngines(true, true);
        createPemSecurityConfiguration(engines);
        Map<String, String> metastore = new LinkedHashMap<>();
        Map<String, Map<String, String>> sparkDefaults = new LinkedHashMap<>();
        Map<String, Boolean> engineTls = new LinkedHashMap<>();
        for (String release : List.of("emr-7.4.0", "emr-7.3.0", "emr-7.2.0", "own", "presto", "no-certificates")) {
            EmrCluster requested = cluster(release, true, sparkStep(release, "CONTINUE"));
            requested.setApplications("[{\"Name\": \"Hive\"}, {\"Name\": \"Spark\"}, {\"Name\": \""
                    + (release.equals("presto") ? "Presto" : "Trino") + "\"}]");
            requested.setReleaseLabel(release.startsWith("emr-") ? release : "emr-7.4.0");
            if (!release.equals("no-certificates")) {
                requested.setSecurityConfiguration("pem");
            }
            if (release.equals("own")) {
                requested.setConfigurations("""
                        [{"Classification": "hive-site", "Properties": {"hive.metastore.use.SSL": "false"}}]""");
            }
            engines.runJobFlow(requested, REGION);
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            ClusterStorage.HiveMetastore last = fixture.clusterStorage.metastores.getLast();
            metastore.put(release, last.settings().get(EmrService.HIVE_METASTORE_SSL));
            engineTls.put(release, last.queryEngine().metastoreTls());
            sparkDefaults.put(release, runner.jobs.stream().filter(job -> job.engine() == SparkJobRunner.Engine.SPARK)
                    .reduce((first, second) -> second).orElseThrow().sparkDefaults());
        }

        // From emr-7.3.0 the metastore serves TLS, and Trino's catalogs reach it so; the cluster's own hive-site
        // takes the configuration's place.
        assertEquals(Arrays.asList("true", "true", null, "false", null, null), new ArrayList<>(metastore.values()));
        assertEquals(List.of(true, true, false, false, false, false), List.copyOf(engineTls.values()));
        // Its Spark reaches it so from emr-7.4.0, with the Release Guide's settings for emr-7.3.0, whose Spark lacks
        // them; not where the cluster's hive-site turns the metastore's TLS off, nor where PrestoDB, which reaches no
        // metastore over TLS, keeps it off.
        assertEquals("true", sparkDefaults.get("emr-7.4.0").get(EmrService.SPARK_METASTORE_SSL));
        assertEquals("/usr/share/aws/emr/security/conf/keystore-thrift.jks",
                sparkDefaults.get("emr-7.4.0").get(EmrService.SPARK_METASTORE_TRUST_STORE));
        for (String release : List.of("emr-7.3.0", "emr-7.2.0", "own", "presto", "no-certificates")) {
            assertNull(sparkDefaults.get(release).get(EmrService.SPARK_METASTORE_SSL), release);
        }
    }

    @Test
    void aClusterWithHCatalogAloneRunsNoHiveServer2NorOneWithHiveUnderIamEnforcement() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster hcatalog = cluster("hcatalog", true);
        hcatalog.setApplications("[{\"Name\": \"HCatalog\"}]");
        service.runJobFlow(hcatalog, REGION);
        assertEquals(0, fixture.stepThreadsWaiting());

        // It runs as the instance profile and Hive does not authenticate its clients, so a step with a runtime role,
        // whose jobs cannot use the instance profile, would act as it through the server.
        EmrCluster hive = cluster("hive", true);
        hive.setApplications("[{\"Name\": \"Hive\"}]");
        fixture.withIamEnforcement().runJobFlow(hive, REGION);

        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(List.of(), runner.jobs);
    }

    @Test
    void aClusterWithFlocisHueStartsItsPrimaryNodeAndHueOfItsReleaseAsItBecomesReadyWithItsHueIni() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHue = fixture.withHue(false);
        EmrCluster requested = cluster("hue", true);
        requested.setApplications(HUE);
        requested.setConfigurations("[{\"Classification\": \"hue-ini\", \"Configurations\": [{\"Classification\":"
                + " \"desktop\", \"Properties\": {\"http_port\": \"8889\"}, \"Configurations\": [{\"Classification\":"
                + " \"database\", \"Properties\": {\"engine\": \"mysql\"}}]}]}]");

        String clusterId = withHue.runJobFlow(requested, REGION).getId();

        assertEquals("WAITING", withHue.describeCluster(clusterId).getState());
        // On a thread of its own, which starts the node as an application UI link does, by running nothing on it.
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        assertEquals(List.of("true"), runner.jobs.get(0).command());
        // The release's Hue, at the port its hue-ini names, with that hue-ini's sections, and no Livy or Oozie server
        // of the cluster's to reach.
        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        assertEquals(new ClusterStorage.Hue("gethue/hue:4.11.0", 1024, 8889, false,
                "[desktop]\nhttp_port=8889\n[[database]]\nengine=mysql\n", 0, false, 0, false, 0, false,
                EmrHue.HIVE_CONF, null), hueOf(yarn));
        // The NameNode lets Hue's user act for those signed in to it.
        assertEquals(EmrHue.PROXY_USER, yarn.coreSite());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClustersHueBrowsesS3AsItsInstanceProfilesRole() {
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, instanceProfileIam());
        withIam.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("hue", true);
        requested.setApplications(HUE);
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        withIam.withHue(false).runJobFlow(requested, REGION);

        while (withIam.stepThreadsWaiting() > 0) {
            withIam.runStepThread();
        }

        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/emr-ec2", hueOf(withIam.clusterStorage.yarns.get(0)).role());
    }

    @Test
    void aClustersHueReachesItsLivyAndOozieServersAtTheirPortsAndItsOozieLetsHueActForTheUsersSignedInToIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withServers = fixture.withHue(true, true, false);
        EmrCluster requested = cluster("hue", true);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Spark\"}, {\"Name\": \"Livy\"},"
                + " {\"Name\": \"Oozie\"}, {\"Name\": \"Hue\"}]");
        requested.setConfigurations("""
                [{"Classification": "livy-conf", "Properties": {"livy.server.port": "8999"}},
                 {"Classification": "oozie-site", "Properties": {"oozie.http.port": "11001",
                  "oozie.service.ProxyUserService.proxyuser.hue.hosts": "ip-10-0-0-9.ec2.internal"}}]""");
        withServers.runJobFlow(requested, REGION);

        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }

        // Its Spark notebook and Oozie editor reach the servers at the ports the cluster's classifications name.
        ClusterStorage.Hue hue = hueOf(fixture.clusterStorage.yarns.get(0));
        assertEquals(8999, hue.livyPort());
        assertEquals(11001, hue.ooziePort());
        // Oozie lets Hue act for any user from any host, before the cluster's oozie-site, which may narrow it.
        SparkJobRunner.Job oozie = runner.jobs.stream().filter(job -> job.runId().startsWith("oozie-")).findFirst()
                .orElseThrow();
        Map<String, String> oozieSite = new LinkedHashMap<>();
        oozieSite.put("oozie.service.ProxyUserService.proxyuser.hue.hosts", "ip-10-0-0-9.ec2.internal");
        oozieSite.put("oozie.service.ProxyUserService.proxyuser.hue.groups", "*");
        oozieSite.put("oozie.http.port", "11001");
        assertEquals(EmrOozie.site(oozieSite, fixture.clusterStorage.hdfs.get(0).get(1), false),
                oozie.environment().get(EmrOozie.SITE_VARIABLE));
    }

    @Test
    void aClustersOozieServesHttpsWithItsPemCertificatesFromEmr730AndItsHostAndHueReachItSoAsItsOwnSiteSays() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withServers = fixture.withHue(false, true, false);
        createPemSecurityConfiguration(withServers);
        Map<String, Boolean> launched = new LinkedHashMap<>();
        Map<String, Integer> ports = new LinkedHashMap<>();
        Map<String, Boolean> hosted = new LinkedHashMap<>();
        Map<String, String> hue = new LinkedHashMap<>();
        Map<String, Boolean> calledBackOverHttp = new LinkedHashMap<>();
        for (String kind : List.of("emr-7.3.0", "emr-7.2.0", "no-certificates", "own-http", "own-https")) {
            EmrCluster requested = cluster(kind, true);
            requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Oozie\"}, {\"Name\": \"Hue\"}]");
            requested.setReleaseLabel(kind.startsWith("emr-") ? kind : "emr-7.5.0");
            if (!kind.equals("no-certificates") && !kind.equals("own-https")) {
                requested.setSecurityConfiguration("pem");
            }
            if (kind.equals("emr-7.3.0")) {
                requested.setConfigurations("""
                        [{"Classification": "oozie-site", "Properties": {"oozie.http.port": "11001"}}]""");
            } else if (kind.equals("own-http")) {
                requested.setConfigurations("""
                        [{"Classification": "oozie-site", "Properties": {"oozie.https.enabled": "false"}}]""");
            } else if (kind.equals("own-https")) {
                requested.setConfigurations("""
                        [{"Classification": "oozie-site", "Properties": {"oozie.https.enabled": "true",
                          "oozie.https.port": "11444"}}]""");
            }
            String id = withServers.runJobFlow(requested, REGION).getId();
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            SparkJobRunner.Job job = runner.jobs.stream()
                    .filter(each -> each.runId().startsWith("oozie-" + id + "-")).findFirst().orElseThrow();
            launched.put(kind, job.environment().containsKey(EmrOozie.TLS_VARIABLE));
            ports.put(kind, job.listenPort());
            hosted.put(kind, withServers.oozieCluster(id).orElseThrow().tls());
            ClusterStorage.Hue primaryHue = hueOf(fixture.clusterStorage.yarns.getLast());
            hue.put(kind, primaryHue.ooziePort() + " " + primaryHue.oozieTls());
            calledBackOverHttp.put(kind, job.environment().get(EmrOozie.SITE_VARIABLE).contains("<name>"
                    + EmrOozie.BASE_URL_PROPERTY + "</name><value>http://"));
        }

        // From emr-7.3.0 its server gets Floci's settings for HTTPS; not on an earlier release, nor on a cluster
        // without certificates.
        assertEquals(List.of(true, false, false, true, false), List.copyOf(launched.values()));
        // Its host and Hue's Oozie editor reach its web services API over HTTPS at its HTTPS port, whatever HTTP port
        // the cluster's oozie-site names, unless that oozie-site turns HTTPS off; and the cluster's own settings for it
        // serve HTTPS too, at the port they name.
        assertEquals(List.of(true, false, false, false, true), List.copyOf(hosted.values()));
        assertEquals(List.of(11443, 11000, 11000, 11000, 11444), List.copyOf(ports.values()));
        assertEquals(List.of("11443 true", "11000 false", "11000 false", "11000 false", "11444 true"),
                List.copyOf(hue.values()));
        // Its launchers call it back over HTTP, at its HTTP port, as EMR's do.
        assertEquals(List.of(true, true, true, true, true), List.copyOf(calledBackOverHttp.values()));
    }

    @Test
    void aClustersLivyServesHttpsWithItsPemCertificatesFromEmr740AndItsHostAndHueReachItSo() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withServers = fixture.withHue(true, false, false);
        createPemSecurityConfiguration(withServers);
        Map<String, Boolean> launched = new LinkedHashMap<>();
        Map<String, Boolean> hosted = new LinkedHashMap<>();
        Map<String, Boolean> hue = new LinkedHashMap<>();
        for (String kind : List.of("emr-7.4.0", "emr-7.3.0", "no-certificates")) {
            EmrCluster requested = cluster(kind, true);
            requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Livy\"}, {\"Name\": \"Hue\"}]");
            if (kind.startsWith("emr-")) {
                requested.setReleaseLabel(kind);
                requested.setSecurityConfiguration("pem");
            } else {
                requested.setReleaseLabel("emr-7.5.0");
            }
            String id = withServers.runJobFlow(requested, REGION).getId();
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            launched.put(kind, runner.jobs.stream().filter(job -> job.runId().startsWith("livy-" + id + "-"))
                    .findFirst().orElseThrow().environment().containsKey(EmrLivy.TLS_VARIABLE));
            hosted.put(kind, withServers.livyCluster(id).orElseThrow().tls());
            hue.put(kind, hueOf(fixture.clusterStorage.yarns.getLast()).livyTls());
        }

        // From emr-7.4.0 its server serves HTTPS alone, which its host and Hue's Spark notebook reach it over; not on
        // an earlier release, nor on a cluster without certificates.
        assertEquals(List.of(true, false, false), List.copyOf(launched.values()));
        assertEquals(List.of(true, false, false), List.copyOf(hosted.values()));
        assertEquals(List.of(true, false, false), List.copyOf(hue.values()));
    }

    @Test
    void aClustersZeppelinServesHttpsWithItsPemCertificatesFromEmr730AndItsHostReachesItSoAsItsOwnSettingsSay() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withZeppelin = fixture.withZeppelin(false, false);
        createPemSecurityConfiguration(withZeppelin);
        Map<String, Boolean> launched = new LinkedHashMap<>();
        Map<String, Integer> ports = new LinkedHashMap<>();
        Map<String, Boolean> hosted = new LinkedHashMap<>();
        Map<String, Boolean> served = new LinkedHashMap<>();
        for (String kind : List.of("emr-7.3.0", "emr-7.2.0", "no-certificates", "own-http", "own-https")) {
            EmrCluster requested = cluster(kind, true);
            requested.setApplications("[{\"Name\": \"Spark\"}, {\"Name\": \"Zeppelin\"}]");
            requested.setReleaseLabel(kind.startsWith("emr-") ? kind : "emr-7.5.0");
            if (!kind.equals("no-certificates") && !kind.equals("own-https")) {
                requested.setSecurityConfiguration("pem");
            }
            if (kind.equals("emr-7.3.0")) {
                requested.setConfigurations("""
                        [{"Classification": "zeppelin-site", "Properties": {"zeppelin.server.port": "9001"}},
                         {"Classification": "spark-env", "Configurations": [{"Classification": "export",
                          "Properties": {"ZEPPELIN_SSL": "false"}}]}]""");
            } else if (kind.equals("own-http")) {
                requested.setConfigurations("""
                        [{"Classification": "zeppelin-site", "Properties": {"zeppelin.ssl": "false",
                          "zeppelin.server.port": "9001"}}]""");
            } else if (kind.equals("own-https")) {
                requested.setConfigurations("""
                        [{"Classification": "zeppelin-env", "Configurations": [{"Classification": "export",
                          "Properties": {"ZEPPELIN_SSL": "true"}}]},
                         {"Classification": "zeppelin-site", "Properties": {"zeppelin.server.ssl.port": "9443"}}]""");
            }
            String id = withZeppelin.runJobFlow(requested, REGION).getId();
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            SparkJobRunner.Job job = runner.jobs.stream()
                    .filter(each -> each.runId().startsWith("zeppelin-" + id + "-")).findFirst().orElseThrow();
            launched.put(kind, job.environment().containsKey(EmrZeppelin.TLS_VARIABLE));
            ports.put(kind, job.listenPort());
            hosted.put(kind, withZeppelin.zeppelinCluster(id).orElseThrow().tls());
            served.put(kind, Boolean.parseBoolean(job.environment().get(EmrZeppelin.SSL_VARIABLE)));
        }

        // From emr-7.3.0 its server gets Floci's settings for HTTPS; not on an earlier release, nor on a cluster
        // without certificates.
        assertEquals(List.of(true, false, false, true, false), List.copyOf(launched.values()));
        // It serves HTTPS alone, at its SSL port, whatever HTTP port the cluster's zeppelin-site names, which its host
        // reaches it over, unless the cluster's zeppelin-site turns it off; and the cluster's own settings for it serve
        // HTTPS too, at the SSL port they name. Its server serves what its host reaches it over, whatever the cluster's
        // spark-env, which is Spark's alone, says of Zeppelin's HTTPS.
        assertEquals(List.of(true, false, false, false, true), List.copyOf(hosted.values()));
        assertEquals(List.copyOf(hosted.values()), List.copyOf(served.values()));
        assertEquals(List.of(8890, 8890, 8890, 9001, 9443), List.copyOf(ports.values()));
    }

    @Test
    void aClustersHueReachesItsHiveServer2AtItsPortWhichLetsHueActForTheUsersSignedInToIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHue = fixture.withHue(false);
        EmrCluster requested = cluster("hue", true);
        requested.setApplications("[{\"Name\": \"Hadoop\"}, {\"Name\": \"Hive\"}, {\"Name\": \"Hue\"}]");
        requested.setConfigurations("""
                [{"Classification": "hive-site", "Properties": {"hive.server2.thrift.port": "10010"}}]""");
        withHue.runJobFlow(requested, REGION);

        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }

        // Its Hive editor reaches the server at the port the cluster's hive-site names.
        assertEquals(10010, hueOf(fixture.clusterStorage.yarns.get(0)).hiveServerPort());
        // The server lets Hue act for any user, as the nodes do, before the cluster's own Hive classifications.
        SparkJobRunner.Job hiveServer = runner.jobs.stream().filter(job -> job.runId().startsWith("hiveserver2-"))
                .findFirst().orElseThrow();
        Map<String, String> proxyUsers = new LinkedHashMap<>(EmrHue.PROXY_USER);
        proxyUsers.putAll(EmrHiveServer2.PROXY_USER);
        assertEquals(proxyUsers, fixture.clusterStorage.yarns.get(0).coreSite());
        List<String> arguments = new ArrayList<>(EmrServerlessSparkRunner.hiveSettings(proxyUsers));
        arguments.addAll(List.of("--hiveconf", "hive.server2.thrift.port=10010"));
        assertEquals(arguments, hiveServer.application());
    }

    @Test
    void aClustersHueServesHttpsWithItsPemCertificatesFromEmr740AndItsHostReachesItSoUnlessItsOwnHueIniSaysNot() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHue = fixture.withHue(false);
        createPemSecurityConfiguration(withHue);
        Map<String, Boolean> started = new LinkedHashMap<>();
        Map<String, Boolean> hosted = new LinkedHashMap<>();
        Map<String, String> ini = new LinkedHashMap<>();
        for (String kind : List.of("emr-7.4.0", "emr-7.3.0", "no-certificates", "own-hue-ini")) {
            EmrCluster requested = cluster(kind, true);
            requested.setApplications(HUE);
            requested.setReleaseLabel(kind.startsWith("emr-") ? kind : "emr-7.5.0");
            if (!"no-certificates".equals(kind)) {
                requested.setSecurityConfiguration("pem");
            }
            if ("own-hue-ini".equals(kind)) {
                requested.setConfigurations("[{\"Classification\": \"hue-ini\", \"Configurations\":"
                        + " [{\"Classification\": \"desktop\", \"Properties\": {\"ssl_certificate\": \"\"}}]}]");
            }
            String id = withHue.runJobFlow(requested, REGION).getId();
            while (fixture.stepThreadsWaiting() > 0) {
                fixture.runStepThread();
            }
            ClusterStorage.Hue hue = hueOf(fixture.clusterStorage.yarns.getLast());
            started.put(kind, hue.tls());
            hosted.put(kind, withHue.hueCluster(id).orElseThrow().tls());
            ini.put(kind, hue.clusterIni());
        }

        // From emr-7.4.0 it serves HTTPS with the node's PEM files, which its container holds and its host reaches it
        // over; not on an earlier release, nor on a cluster without certificates, nor where the cluster's own hue-ini
        // names no certificate.
        assertEquals(List.of(true, false, false, false), List.copyOf(started.values()));
        assertEquals(List.of(true, false, false, false), List.copyOf(hosted.values()));
        assertEquals("[desktop]\nssl_certificate=" + EmrTlsCertificates.PEM_CERTIFICATE_CHAIN + "\nssl_private_key="
                + EmrTlsCertificates.PEM_PRIVATE_KEY + "\n", ini.get("emr-7.4.0"));
        assertEquals("", ini.get("emr-7.3.0"));
        assertEquals("[desktop]\nssl_certificate=\"\"\nssl_private_key=" + EmrTlsCertificates.PEM_PRIVATE_KEY
                + "\n", ini.get("own-hue-ini"));
    }

    @Test
    void aClustersHueIsFoundByItsIdAtHuesPortAndRefusedWithIamEnforcementOnWhereNoneRuns() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHue = fixture.withHue(false);
        EmrCluster hue = cluster("hue", true);
        hue.setApplications(HUE);
        String hueId = withHue.runJobFlow(hue, REGION).getId();
        String sparkId = withHue.runJobFlow(cluster("spark", true), REGION).getId();

        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, hueId, "WAITING", 8888,
                null)), withHue.hueCluster(hueId));
        assertEquals(Optional.empty(), withHue.hueCluster(sparkId));
        assertEquals(Optional.empty(), withHue.hueCluster("j-NOSUCHCLUSTER"));
        // Off, there is no Hue of Floci's to reach.
        assertEquals(Optional.empty(), service.hueCluster(hueId));
        // Its first sign-in makes its superuser, so IAM enforcement refuses it.
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, hueId, "WAITING", 8888,
                String.format(EmrHue.UI_REFUSED, hueId))), fixture.withHue(true).hueCluster(hueId));
        // At the port its hue-ini names; a value that names no port leaves it at Hue's.
        EmrCluster moved = cluster("moved", true);
        moved.setApplications(HUE);
        moved.setConfigurations("[{\"Classification\": \"hue-ini\", \"Configurations\": [{\"Classification\":"
                + " \"desktop\", \"Properties\": {\"http_port\": \"18888\"}}]}]");
        assertEquals(18888, withHue.hueCluster(withHue.runJobFlow(moved, REGION).getId()).orElseThrow().port());
        EmrCluster unmoved = cluster("unmoved", true);
        unmoved.setApplications(HUE);
        unmoved.setConfigurations("[{\"Classification\": \"hue-ini\", \"Configurations\": [{\"Classification\":"
                + " \"desktop\", \"Properties\": {\"http_port\": \"not-a-port\"}}]}]");
        assertEquals(8888, withHue.hueCluster(withHue.runJobFlow(unmoved, REGION).getId()).orElseThrow().port());
    }

    @Test
    void aClusterRunsNoHueWithIamEnforcementOnAndOtherwiseTheHueOfItsRelease() {
        fixture.clusterStorage.ownNetwork = true;
        // None starts with the primary node, and its nodes let no Hue act for anyone.
        EmrCluster refused = cluster("refused", true, sparkStep("step", "CONTINUE"));
        refused.setApplications(HUE);
        fixture.withHue(true).runJobFlow(refused, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        assertFalse(fixture.clusterStorage.yarns.isEmpty());
        fixture.clusterStorage.yarns.forEach(yarn -> {
            assertNull(hueOf(yarn));
            assertEquals(Map.of(), yarn.coreSite());
        });
        // A cluster of emr-5.36.2 runs its release's Hue, 4.10.0.
        fixture.clusterStorage.yarns.clear();
        EmrCluster older = cluster("older", true, sparkStep("step", "CONTINUE"));
        older.setApplications(HUE);
        older.setReleaseLabel("emr-5.36.2");
        fixture.withHue(false).runJobFlow(older, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        assertFalse(fixture.clusterStorage.yarns.isEmpty());
        fixture.clusterStorage.yarns.forEach(yarn -> assertEquals("gethue/hue:4.10.0", hueOf(yarn).image()));
    }

    @Test
    void aClusterWithFlocisJupyterHubStartsItsPrimaryNodeAndJupyterHubOfItsReleaseAsItBecomesReady() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHub = fixture.withJupyterHub(EmrJupyterHub.DEFAULT_IMAGE, false, false);
        EmrCluster requested = cluster("hub", true);
        requested.setApplications(JUPYTERHUB);
        requested.setConfigurations("""
                [{"Classification": "livy-conf", "Properties": {"livy.server.port": "8999"}},
                 {"Classification": "jupyter-sparkmagic-conf",
                  "Properties": {"livy_session_startup_timeout_seconds": "120"}}]""");

        String clusterId = withHub.runJobFlow(requested, REGION).getId();

        assertEquals("WAITING", withHub.describeCluster(clusterId).getState());
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        fixture.runStepThread();
        // The release's JupyterHub, from Floci's image of the Jupyter project's, its kernels on the cluster's Livy at
        // the port its livy-conf names, then its jupyter-sparkmagic-conf; and the Spark History Server, as a cluster
        // with JupyterHub has Spark.
        ClusterStorage.Yarn yarn = fixture.clusterStorage.yarns.get(0);
        String host = EmrService.masterPrivateDnsName(withHub.describeCluster(clusterId));
        assertEquals(List.of(new ClusterStorage.JupyterHub("jupyter/scipy-notebook:hub-1.5.0", 2048,
                EmrJupyterHub.sparkmagicConfig(host, 8999, false, Map.of("livy_session_startup_timeout_seconds", "120"),
                        EmrService.SNAPSHOT_MAPPER), null, null, EmrJupyterHub.INSTALL)), yarn.sidecars());
        assertTrue(yarn.sparkHistory());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aJupyterHubsKernelsReachTheClustersLivyOverHttpsWhereItServesIt() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHub = fixture.withJupyterHub(EmrJupyterHub.DEFAULT_IMAGE, true, false);
        createPemSecurityConfiguration(withHub);
        EmrCluster requested = cluster("hub", true);
        requested.setApplications(JUPYTERHUB);
        requested.setReleaseLabel("emr-7.5.0");
        requested.setSecurityConfiguration("pem");

        String clusterId = withHub.runJobFlow(requested, REGION).getId();
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }

        String host = EmrService.masterPrivateDnsName(withHub.describeCluster(clusterId));
        ClusterStorage.JupyterHub hub = fixture.clusterStorage.yarns.get(0).sidecars().stream()
                .filter(ClusterStorage.JupyterHub.class::isInstance).map(ClusterStorage.JupyterHub.class::cast)
                .findFirst().orElseThrow();
        assertEquals(EmrJupyterHub.sparkmagicConfig(host, EmrLivy.PORT, true, Map.of(), EmrService.SNAPSHOT_MAPPER),
                hub.sparkmagicConfig());
    }

    @Test
    void aJupyterHubFromAnImageOfTheUsersOwnRunsItAsItIs() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("hub", true, sparkStep("step", "CONTINUE"));
        requested.setApplications(JUPYTERHUB);

        fixture.withJupyterHub("my/jupyterhub:%s", false, false).runJobFlow(requested, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }

        ClusterStorage.JupyterHub hub = (ClusterStorage.JupyterHub) fixture.clusterStorage.yarns.get(0).sidecars()
                .getFirst();
        assertEquals("my/jupyterhub:1.5.0", hub.image());
        assertNull(hub.install());
        assertNull(hub.s3Bucket());
    }

    @Test
    void aClustersJupyterS3ConfSavesItsJupyterHubsNotebooksInItsBucket() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("hub", true, sparkStep("step", "CONTINUE"));
        requested.setApplications(JUPYTERHUB);
        // As EMR's example sets it.
        requested.setConfigurations("""
                [{"Classification": "jupyter-s3-conf",
                  "Properties": {"s3.persistence.enabled": "true", "s3.persistence.bucket": "MyJupyterBackups"}}]""");

        fixture.withJupyterHub(EmrJupyterHub.DEFAULT_IMAGE, false, false).runJobFlow(requested, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }

        ClusterStorage.JupyterHub hub = (ClusterStorage.JupyterHub) fixture.clusterStorage.yarns.get(0).sidecars()
                .getFirst();
        assertEquals("MyJupyterBackups", hub.s3Bucket());
        assertEquals(EmrJupyterHub.INSTALL, hub.install());
    }

    @Test
    void aClustersJupyterHubIsFoundByItsIdAtItsPortAndRefusedWithIamEnforcementOnWhereNoneRuns() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withHub = fixture.withJupyterHub(EmrJupyterHub.DEFAULT_IMAGE, false, false);
        EmrCluster hub = cluster("hub", true);
        hub.setApplications(JUPYTERHUB);
        String hubId = withHub.runJobFlow(hub, REGION).getId();
        String sparkId = withHub.runJobFlow(cluster("spark", true), REGION).getId();

        // Over HTTPS, as it serves, with the certificate its container makes.
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, hubId, "WAITING", 9443,
                true, null)), withHub.jupyterHubCluster(hubId));
        assertEquals(Optional.empty(), withHub.jupyterHubCluster(sparkId));
        assertEquals(Optional.empty(), withHub.jupyterHubCluster("j-NOSUCHCLUSTER"));
        // Off, there is no JupyterHub of Floci's to reach.
        assertEquals(Optional.empty(), service.jupyterHubCluster(hubId));
        // Its administrator's password is every cluster's, so IAM enforcement refuses it, and none runs.
        EmrService enforced = fixture.withJupyterHub(EmrJupyterHub.DEFAULT_IMAGE, false, true);
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, hubId, "WAITING", 9443,
                true, String.format(EmrJupyterHub.UI_REFUSED, hubId))), enforced.jupyterHubCluster(hubId));
        // The first cluster's node starts as it became ready, with IAM enforcement off.
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        fixture.clusterStorage.yarns.clear();
        EmrCluster refused = cluster("refused", true, sparkStep("step", "CONTINUE"));
        refused.setApplications(JUPYTERHUB);
        enforced.runJobFlow(refused, REGION);
        while (fixture.stepThreadsWaiting() > 0) {
            fixture.runStepThread();
        }
        assertFalse(fixture.clusterStorage.yarns.isEmpty());
        fixture.clusterStorage.yarns.forEach(yarn -> assertEquals(List.of(), yarn.sidecars()));
    }

    /**
     * A server Floci runs on a cluster as a command, Zeppelin's or Oozie's, as the tests below turn it on for a
     * fixture: the applications a cluster names to run it, its port, why IAM enforcement refuses it, and the service's
     * methods that start it and look its cluster up, with what a cluster and its release image record of it.
     */
    record ClusterServer(String application, String applications, int port, String refused,
                         BiFunction<EmrServiceFixture, Boolean, EmrService> enabled,
                         BiConsumer<EmrService, String> start,
                         BiFunction<EmrService, String, Optional<EmrClusterHostRoutes.HostedCluster>> hosted,
                         Predicate<EmrCluster> bootstrapImageHas,
                         Function<EmrServiceFixture.RecordingReleaseImages, List<Boolean>> inImage) {

        String name(String suffix) {
            return application.toLowerCase(Locale.ROOT) + "-" + suffix;
        }

        @Override
        public String toString() {
            return application;
        }
    }

    static List<ClusterServer> clusterServers() {
        return List.of(
                new ClusterServer("Zeppelin", "[{\"Name\": \"Spark\"}, {\"Name\": \"Zeppelin\"}]", EmrZeppelin.PORT,
                        EmrZeppelin.SERVER_REFUSED, (fixture, enforced) -> fixture.withZeppelin(false, enforced),
                        EmrService::startZeppelinServer, EmrService::zeppelinCluster,
                        EmrCluster::isBootstrapImageHasZeppelin, images -> images.zeppelin),
                new ClusterServer("Oozie", "[{\"Name\": \"Hadoop\"}, {\"Name\": \"Oozie\"}]", EmrOozie.PORT,
                        EmrOozie.SERVER_REFUSED, (fixture, enforced) -> fixture.withOozie(enforced),
                        EmrService::startOozieServer, EmrService::oozieCluster,
                        EmrCluster::isBootstrapImageHasOozie, images -> images.oozie));
    }

    @ParameterizedTest
    @MethodSource("clusterServers")
    void aClustersServerIsNotRunWithIamEnforcementOnWhereItsHostRefusesIt(ClusterServer server) {
        fixture.clusterStorage.ownNetwork = true;
        // It takes no credentials.
        EmrService enforced = server.enabled().apply(fixture, true);
        EmrCluster on = cluster(server.name("enforced"), true);
        on.setApplications(server.applications());
        String onId = enforced.runJobFlow(on, REGION).getId();
        server.start().accept(enforced, onId);

        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(Optional.of(new EmrClusterHostRoutes.HostedCluster(ACCOUNT, REGION, onId, "WAITING",
                server.port(), String.format(server.refused(), onId))), server.hosted().apply(enforced, onId));
        // None where Floci's server is off.
        assertEquals(Optional.empty(), server.hosted().apply(service, onId));
    }

    @ParameterizedTest
    @MethodSource("clusterServers")
    void aClusterOfAReleaseItsServerDoesNotRunOnRunsNone(ClusterServer server) {
        fixture.clusterStorage.ownNetwork = true;
        EmrService enabled = server.enabled().apply(fixture, false);
        // emr-5.36.2's Spark 2.4.8, which Zeppelin's Spark interpreter refuses, and its Hadoop 2.10.1, which Bigtop's
        // Oozie does not run on.
        EmrCluster requested = cluster(server.name("5"), true);
        requested.setApplications(server.applications());
        requested.setReleaseLabel("emr-5.36.2");
        String id = enabled.runJobFlow(requested, REGION).getId();

        server.start().accept(enabled, id);

        assertTrue(runner.jobs.stream().noneMatch(job -> job.runId().startsWith(server.name(""))),
                runner.jobs.toString());
        assertEquals(Optional.empty(), server.hosted().apply(enabled, id));
    }

    @ParameterizedTest
    @MethodSource("clusterServers")
    void aClusterBootstrappedWhileFlocisServerWasOffRunsNoServer(ClusterServer server) {
        // Its bootstrap actions left an image made without the server, which its commands keep running in.
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrCluster requested = bootstrapped(cluster(server.name("off"), true));
        requested.setApplications(server.applications());
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        bootstrapping.runStepThread();
        EmrService enabled = server.enabled().apply(bootstrapping, false);

        server.start().accept(enabled, cluster.getId());

        assertFalse(server.bootstrapImageHas().test(enabled.describeCluster(cluster.getId())));
        assertEquals(0, bootstrapping.stepThreadsWaiting());
        assertEquals(Optional.empty(), server.hosted().apply(enabled, cluster.getId()));
    }

    @ParameterizedTest
    @MethodSource("clusterServers")
    void aClusterBootstrappedWithFlocisServerKeepsIt(ClusterServer server) {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrService enabled = server.enabled().apply(bootstrapping, false);
        EmrCluster requested = bootstrapped(cluster(server.name("on"), true));
        requested.setApplications(server.applications());
        EmrCluster cluster = enabled.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();

        assertTrue(server.bootstrapImageHas().test(enabled.describeCluster(cluster.getId())));
        assertEquals(List.of(true), server.inImage().apply(bootstrapping.releaseImages));
        assertTrue(server.hosted().apply(enabled, cluster.getId()).isPresent());
    }

    @Test
    void aClusterWithoutFlocisTrinoStartsNothingAsItBecomesReady() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster trino = cluster("trino", true);
        trino.setApplications(TRINO);
        EmrCluster spark = cluster("spark", true);
        spark.setApplications("[{\"Name\": \"Spark\"}]");

        // Floci's Trino off, and on for a cluster that does not install Trino.
        service.runJobFlow(trino, REGION);
        fixture.withTrino().runJobFlow(spark, REGION);

        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClustersTrinoIsFoundByItsIdOnThePortItsTrinoConfigNames() {
        fixture.clusterStorage.ownNetwork = true;
        EmrService withTrino = fixture.withTrino();
        EmrCluster trino = cluster("trino", true);
        trino.setApplications(TRINO);
        trino.setConfigurations("[{\"Classification\": \"trino-config\", \"Properties\": "
                + "{\"http-server.http.port\": \"8890\"}}]");
        String trinoId = withTrino.runJobFlow(trino, REGION).getId();
        EmrCluster hive = cluster("hive", true);
        hive.setApplications("[{\"Name\": \"Hive\"}]");
        String hiveId = withTrino.runJobFlow(hive, REGION).getId();

        assertEquals(Optional.of(new EmrService.QueryEngineCluster(ACCOUNT, REGION, trinoId, "WAITING",
                EmrTrino.ENGINE, 8890)),
                withTrino.queryEngineCluster(trinoId));
        assertEquals(Optional.empty(), withTrino.queryEngineCluster(hiveId));
        assertEquals(Optional.empty(), withTrino.queryEngineCluster("j-NOSUCHCLUSTER"));
        // With Floci's Trino off, or on a network its steps share, it runs none.
        assertEquals(Optional.empty(), service.queryEngineCluster(trinoId));
        fixture.clusterStorage.ownNetwork = false;
        assertEquals(Optional.empty(), withTrino.queryEngineCluster(trinoId));
    }

    @Test
    void onANetworkItsStepsShareTheirTrinoCliIsGivenNoCoordinatorAsNoneRunsThere() {
        // docker-network host, container:<id> or none: the primary node runs no metastore, so no Trino.
        fixture.clusterStorage.ownNetwork = false;
        EmrService withTrino = fixture.withTrino();
        EmrStep query = sparkStep("query", "CONTINUE");
        query.setArgs(List.of("trino-cli", "--execute", "SHOW CATALOGS"));
        EmrCluster requested = cluster("trino", true, query);
        requested.setApplications(TRINO);
        withTrino.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertFalse(runner.jobs.get(0).environment().containsKey("FLOCI_TRINO_SERVER"));
        // Nor does the cluster start one as it becomes ready.
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClusterWithTrinoRunsNoneWhileFlocisTrinoIsOff() {
        EmrStep query = sparkStep("query", "CONTINUE");
        query.setArgs(List.of("trino-cli", "--execute", "SHOW CATALOGS"));
        EmrCluster requested = cluster("trino", true, query);
        requested.setApplications(TRINO);
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(), fixture.releaseImages.asked);
        assertEquals(List.of(), fixture.clusterStorage.metastores);
        assertFalse(runner.jobs.get(0).environment().containsKey("FLOCI_TRINO_SERVER"));
    }

    @Test
    void aStreamingStepRunsItsCommandOnTheClustersStorage() {
        EmrStep streaming = sparkStep("Streaming program", "CONTINUE");
        List<String> args = List.of("hadoop-streaming", "-files", "s3://bucket/mapper.py", "-mapper", "mapper.py",
                "-reducer", "aggregate", "-input", "s3://bucket/input/", "-output", "s3://bucket/output/");
        streaming.setArgs(new ArrayList<>(args));
        EmrCluster cluster = service.runJobFlow(cluster("streaming", true, streaming), REGION);

        fixture.runStepThread();

        assertEquals("COMPLETED", service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId()).getState());
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(args, job.command());
        assertEquals(hdfsStorage(cluster), job.storage());
    }

    @Test
    void anS3DistCpStepRunsFlocisS3DistCpOnTheClustersStorage() {
        EmrStep copy = sparkStep("copy", "CONTINUE");
        copy.setArgs(new ArrayList<>(List.of("s3-dist-cp", "--src=s3://bucket/logs/", "--dest=hdfs:///output")));
        EmrCluster cluster = service.runJobFlow(cluster("copying", true, copy), REGION);

        fixture.runStepThread();

        assertEquals("COMPLETED", service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId()).getState());
        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(List.of("bash", "-c"), job.command().subList(0, 2));
        assertEquals(List.of("s3-dist-cp", "--src=s3://bucket/logs/", "--dest=hdfs:///output"),
                job.command().subList(3, job.command().size()));
        assertEquals(List.of(), job.application());
        assertEquals(hdfsStorage(cluster), job.storage());
    }

    @Test
    void describeStepAnswersAFailedStepsFailureDetails() {
        EmrCluster cluster = service.runJobFlow(cluster("described", true, sparkStep("breaks", "CONTINUE")), REGION);
        runner.outcome = SparkJobRunner.Outcome.couldNotStart("Could not pull image: Downloading");
        fixture.runStepThread();
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();

        JsonNode answer = (JsonNode) new EmrHandler(service, mock(EmrStudioService.class),
                mock(EmrNotebookExecutionService.class), mock(EmrAppUiService.class), objectMapper)
                .handle("DescribeStep", objectMapper.createObjectNode().put("ClusterId", cluster.getId())
                        .put("StepId", cluster.getSteps().get(0).getId()), REGION).getEntity();

        JsonNode status = answer.path("Step").path("Status");
        assertEquals("FAILED", status.path("State").asString());
        assertEquals("Unknown Error", status.path("FailureDetails").path("Reason").asString());
        assertEquals("The step could not start: Could not pull image: Downloading",
                status.path("FailureDetails").path("Message").asString());
    }

    @Test
    void aCancelledRunningStepKeepsItsPlaceWhileItsDriverStopsThenTheNextStarts() {
        EmrCluster cluster = service.runJobFlow(cluster("cancelling", true,
                sparkStep("stopped", "TERMINATE_CLUSTER"), sparkStep("next", "CONTINUE")), REGION);
        String stoppedId = cluster.getSteps().get(0).getId();
        List<String> whileStopping = new ArrayList<>();
        List<EmrService.CancelStepInfo> again = new ArrayList<>();
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(stoppedId));
            again.addAll(service.cancelSteps(cluster.getId(), List.of(stoppedId)));
            // A step added meanwhile waits too.
            service.addJobFlowSteps(cluster.getId(), List.of(sparkStep("added", "CONTINUE")));
            EmrCluster stopping = service.describeCluster(cluster.getId());
            whileStopping.add(stopping.getState());
            stopping.getSteps().forEach(step -> whileStopping.add(step.getState()));
        };

        fixture.runStepThread();

        // The next step starts once the driver is gone, before anything reads the cluster.
        assertEquals(1, fixture.stepThreadsWaiting());
        // SEND_INTERRUPT, the default, sends it SIGTERM, which ends it.
        assertEquals(Set.of(stoppedId), runner.interrupted);
        // "Canceling a running step does not allow a pending step to start running" while its driver stops.
        assertEquals(List.of("RUNNING", "CANCEL_PENDING", "PENDING", "PENDING"), whileStopping);
        // "CancelSteps is idempotent".
        assertEquals(List.of(new EmrService.CancelStepInfo(stoppedId, "SUBMITTED", null)), again);
        EmrCluster running = service.describeCluster(cluster.getId());
        // "Canceling a running step does not trigger the step ActionOnFailure."
        assertEquals("RUNNING", running.getState());
        assertEquals(List.of("CANCELLED", "RUNNING", "PENDING"), stepStates(running.getSteps()));
        assertEquals(List.of("STARTING", "PENDING stopped", "PENDING next", "RUNNING stopped", "CANCEL_PENDING stopped",
                "PENDING added", "CANCELLED stopped", "RUNNING next"), fixture.states());
    }

    /**
     * SEND_INTERRUPT, the default: "EMR sends a SIGTERM signal to the step", which may "terminate descendant step
     * processes or wait for them to complete". The step is CANCEL_PENDING while its driver goes on, and CANCELLED,
     * without its ActionOnFailure, once the driver has ended on its own.
     */
    @Test
    void aSendInterruptCancelSignalsTheStepAndLetsItsDriverEndOnItsOwn() {
        EmrCluster cluster = service.runJobFlow(cluster("interrupted", true,
                sparkStep("interrupted", "TERMINATE_CLUSTER"), sparkStep("next", "CONTINUE")), REGION);
        String interruptedId = cluster.getSteps().get(0).getId();
        List<String> whileInterrupted = new ArrayList<>();
        // A driver ended by SIGTERM: 128 + 15.
        runner.outcome = SparkJobRunner.Outcome.exitedWith(143);
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(interruptedId));
            whileInterrupted.add(service.describeCluster(cluster.getId()).getSteps().get(0).getState());
        };

        fixture.runStepThread();

        assertEquals(Set.of(interruptedId), runner.interrupted);
        assertEquals(Set.of(), runner.stopped);
        assertEquals(List.of(false, false), runner.cancelledAsRunning, "the driver may go on until it ends");
        assertEquals(List.of("CANCEL_PENDING"), whileInterrupted);
        EmrCluster running = service.describeCluster(cluster.getId());
        assertEquals("RUNNING", running.getState());
        assertEquals(List.of("CANCELLED", "RUNNING"), stepStates(running.getSteps()));
        assertNull(running.getSteps().get(0).getFailureMessage());
    }

    /** TERMINATE_PROCESS: "EMR sends a SIGKILL signal to the step and all its descendant processes". */
    @Test
    void aTerminateProcessCancelKillsTheStepAtOnce() {
        EmrCluster cluster = service.runJobFlow(cluster("killed", true, sparkStep("killed", "CONTINUE")), REGION);
        String killedId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> service.cancelSteps(cluster.getId(), List.of(killedId), "TERMINATE_PROCESS");

        fixture.runStepThread();

        assertEquals(Set.of(killedId), runner.stopped);
        assertEquals(Set.of(), runner.interrupted);
        assertEquals(List.of(false, true), runner.cancelledAsRunning);
        assertEquals("CANCELLED", service.describeCluster(cluster.getId()).getSteps().get(0).getState());
    }

    @Test
    void aTerminateProcessCancelKillsAStepAnInterruptLeftRunning() {
        EmrCluster cluster = service.runJobFlow(cluster("escalated", true, sparkStep("escalated", "CONTINUE")),
                REGION);
        String escalatedId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(escalatedId), "SEND_INTERRUPT");
            service.cancelSteps(cluster.getId(), List.of(escalatedId), "TERMINATE_PROCESS");
        };

        fixture.runStepThread();

        assertEquals(Set.of(escalatedId), runner.interrupted);
        assertEquals(Set.of(escalatedId), runner.stopped);
        assertEquals(List.of(false, true), runner.cancelledAsRunning);
        assertEquals("CANCELLED", service.describeCluster(cluster.getId()).getSteps().get(0).getState());
    }

    @Test
    void aStepWhoseDriverEndsByItselfWhileItsCancelIsPendingIsCancelledAndTakesNoAction() {
        EmrCluster cluster = service.runJobFlow(cluster("raced", true,
                sparkStep("raced", "TERMINATE_CLUSTER"), sparkStep("next", "CONTINUE")), REGION);
        String racedId = cluster.getSteps().get(0).getId();
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(racedId));
            // Its driver exits before the stop reaches it.
            runner.stopped.remove(racedId);
        };

        fixture.runStepThread();

        assertEquals(1, fixture.stepThreadsWaiting());
        EmrCluster going = service.describeCluster(cluster.getId());
        assertEquals("CANCELLED", going.getSteps().get(0).getState());
        assertNull(going.getSteps().get(0).getFailureMessage());
        assertEquals("RUNNING", going.getState());
        assertEquals("RUNNING", going.getSteps().get(1).getState());
    }

    @Test
    void aStepFlociStopsWhileItsCancelIsPendingIsLeftForTheRestartToCancel() {
        EmrCluster cluster = service.runJobFlow(
                cluster("torn-down", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(stepId));
            service.stopManagedContainers();
        };

        fixture.runStepThread();

        // Cancelling it now would start the next step's driver after the teardown has passed.
        assertEquals("CANCEL_PENDING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ZERO);
        assertEquals("CANCELLED", restarted.service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(List.of("CANCELLED cut", "RUNNING next"), restarted.states());
    }

    @Test
    void aStepWhoseCancelWasPendingIsCancelledWhenFlociComesBackInTheImmediateMode() {
        EmrCluster cluster = service.runJobFlow(
                cluster("to-immediate", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(stepId));
            service.stopManagedContainers();
        };
        fixture.runStepThread();

        EmrServiceFixture immediate = fixture.restartImmediate();
        immediate.pass(Duration.ZERO);

        // Nothing would end it there: it is cancelled at once, and the next step completes by time.
        assertEquals(List.of("CANCELLED cut", "RUNNING next", "COMPLETED next", "WAITING"), immediate.states());
    }

    @Test
    void aStepWhoseCancelIsPendingStillRunsForAFailedStepsCancelAndWait() {
        EmrCluster cluster = service.runJobFlow(cluster("lowered", true, sparkStep("failing", "CANCEL_AND_WAIT"),
                sparkStep("cancelled", "CONTINUE"), sparkStep("queued", "CONTINUE")), REGION);
        String cancelledId = cluster.getSteps().get(1).getId();
        // Both run at level 2, which is lowered to 1 while they do.
        service.modifyCluster(cluster.getId(), 2);
        runner.outcome = SparkJobRunner.Outcome.exitedWith(1);
        runner.whileRunning = () -> {
            service.modifyCluster(cluster.getId(), 1);
            service.cancelSteps(cluster.getId(), List.of(cancelledId));
        };

        fixture.runStepThread();

        // "If a cluster has step concurrency level 1 but has multiple running steps, ... CANCEL_AND_WAIT
        // ActionOnFailure will not" activate.
        assertEquals(List.of("FAILED", "CANCEL_PENDING", "PENDING"),
                stepStates(service.describeCluster(cluster.getId()).getSteps()));
        runner.whileRunning = () -> { };
        fixture.runStepThread();
        assertEquals(List.of("FAILED", "CANCELLED", "RUNNING"),
                stepStates(service.describeCluster(cluster.getId()).getSteps()));
    }

    @Test
    void terminatingAClusterWhileAStepsCancelIsPendingCancelsTheStepOnce() {
        EmrCluster cluster = service.runJobFlow(cluster("ended", true, sparkStep("cut", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> {
            service.cancelSteps(cluster.getId(), List.of(stepId));
            service.terminateJobFlows(List.of(cluster.getId()));
        };

        fixture.runStepThread();

        EmrCluster ended = service.describeCluster(cluster.getId());
        assertEquals("TERMINATED", ended.getState());
        assertEquals("CANCELLED", ended.getSteps().get(0).getState());
        assertEquals(List.of("STARTING", "PENDING cut", "RUNNING cut", "CANCEL_PENDING cut", "CANCELLED cut",
                "TERMINATED"), fixture.states());
    }

    @Test
    void aStepCancelledAsItRunsOnYarnLeavesItsApplicationsLogsInS3() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("cancel-logs", true, sparkStep("report", "CONTINUE"));
        requested.setLogUri("s3://logs/emr/");
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String stepId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> service.cancelSteps(cluster.getId(), List.of(stepId));

        fixture.runStepThread();

        assertEquals("CANCELLED", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(List.of(List.of(cluster.getId(), "s3://logs/emr/" + cluster.getId() + "/containers/")),
                fixture.clusterStorage.containerLogs);
    }

    @Test
    void aStepCancelledBeforeItsDriverStartedHasNoLogsToArchive() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("cancel-early", true, sparkStep("never", "CONTINUE"));
        requested.setLogUri("s3://logs/emr/");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        service.cancelSteps(cluster.getId(), List.of(cluster.getSteps().get(0).getId()));
        fixture.runStepThread();

        assertEquals(List.of(), fixture.clusterStorage.containerLogs);
    }

    @Test
    void aStepFlociStopsInATeardownLeavesItsApplicationsLogsOnTheNode() {
        fixture.clusterStorage.ownNetwork = true;
        EmrCluster requested = cluster("teardown-logs", true, sparkStep("cut", "CONTINUE"));
        requested.setLogUri("s3://logs/emr/");
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        runner.whileRunning = () -> {
            service.stopManagedContainers();
            runner.stop(cluster.getSteps().get(0).getId());
        };

        fixture.runStepThread();

        assertEquals(List.of(), fixture.clusterStorage.containerLogs);
    }

    @Test
    void aStepCancelledBeforeItsDriverStartsNeverStartsIt() {
        EmrCluster cluster = service.runJobFlow(cluster("early", true, sparkStep("never", "CONTINUE")), REGION);

        service.cancelSteps(cluster.getId(), List.of(cluster.getSteps().get(0).getId()));
        fixture.runStepThread();

        assertEquals(List.of(), runner.driversStarted);
        assertEquals("CANCELLED", service.describeCluster(cluster.getId()).getSteps().get(0).getState());
    }

    @Test
    void terminatingTheClusterStopsTheDriversOfItsRunningSteps() {
        EmrCluster cluster = service.runJobFlow(cluster("ended", true, sparkStep("stopped", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();
        runner.whileRunning = () -> service.terminateJobFlows(List.of(cluster.getId()));

        fixture.runStepThread();

        assertEquals(Set.of(stepId), runner.stopped);
        EmrCluster ended = service.describeCluster(cluster.getId());
        assertEquals("TERMINATED", ended.getState());
        assertEquals("USER_REQUEST", ended.getStateChangeReasonCode());
        assertEquals("CANCELLED", ended.getSteps().get(0).getState());
    }

    @Test
    void aStepRunningWhenFlociStoppedFailsOnceFlociIsBack() {
        EmrCluster cluster = service.runJobFlow(cluster("restarted", true, sparkStep("cut", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();

        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ZERO);

        EmrStep failed = restarted.service.describeStep(cluster.getId(), stepId);
        assertEquals("FAILED", failed.getState());
        assertEquals(EmrSparkSteps.INTERRUPTED, failed.getFailureMessage());
        assertEquals(List.of("FAILED cut", "WAITING"), restarted.states());
    }

    @Test
    void aStepsThreadWritesNothingOnceAResetHasBegun() {
        service.runJobFlow(cluster("reset", true, sparkStep("cut", "CONTINUE")), REGION);
        // The reset's teardown stops the driver while it runs; beforeReset() comes before the storage wipe.
        runner.whileRunning = service::beforeReset;

        fixture.runStepThread();

        assertEquals(List.of("STARTING", "PENDING cut", "RUNNING cut"), fixture.states());
        // The runner stops a running driver whose step the reset removed.
        assertEquals(List.of(false, true), runner.cancelledAsRunning);
    }

    @Test
    void aDriverFlociStoppedLeavesItsStepForTheResetOrTheRestartToEnd() {
        EmrCluster cluster = service.runJobFlow(
                cluster("stopped", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")), REGION);
        String stepId = cluster.getSteps().get(0).getId();
        // A reset's teardown, or Floci's shutdown, stops the driver; the step asked for no stop.
        runner.outcome = SparkJobRunner.Outcome.halted();

        fixture.runStepThread();

        // Taking CONTINUE now would start the next step's driver after the teardown has passed.
        assertEquals("RUNNING", service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(0, fixture.stepThreadsWaiting());
        assertEquals(List.of("STARTING", "PENDING cut", "PENDING next", "RUNNING cut"), fixture.states());
        EmrServiceFixture restarted = fixture.restart();
        restarted.pass(Duration.ZERO);
        assertEquals("FAILED", restarted.service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(List.of("FAILED cut", "RUNNING next"), restarted.states());
    }

    @Test
    void leftoverDriversAreRemovedBeforeARestartedClusterCanStartAStep() {
        service.runJobFlow(cluster("restarted", true, sparkStep("cut", "CONTINUE"), sparkStep("next", "CONTINUE")),
                REGION);
        SparkJobRunner restartedRunner = mock(SparkJobRunner.class);
        EmrService.Wakeups wakeups = mock(EmrService.Wakeups.class);

        fixture.restartReconciling(restartedRunner, wakeups);

        // The wakeup that fails the step Floci was running starts the next one, whose driver the sweep would remove.
        InOrder order = inOrder(restartedRunner, wakeups);
        order.verify(restartedRunner).removeLeftoverDrivers("emr");
        order.verify(wakeups).at(any(), any());
    }

    @Test
    void leftoverBootstrapImagesAreRemovedBeforeARestartedClusterCanMoveOn() {
        BootstrapRunner bootstrapRunner = mock(BootstrapRunner.class);
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrapRunner, null);
        bootstrapping.service.runJobFlow(bootstrapped(cluster("restarted", true)), REGION);
        EmrService.Wakeups wakeups = mock(EmrService.Wakeups.class);

        bootstrapping.restartReconciling(runner, wakeups);

        // A wakeup runs on the timer's thread: a cluster it moved on could keep an image the sweep never knew of.
        InOrder order = inOrder(bootstrapRunner, wakeups);
        order.verify(bootstrapRunner).removeImages(Set.of());
        order.verify(wakeups).at(any(), any());
    }

    @Test
    void aStepRunsAsItsRuntimeRoleOrElseAsTheClustersInstanceProfileRole() {
        IamService iam = instanceProfileIam();
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, iam);
        EmrStep runtime = sparkStep("runtime", "CONTINUE");
        runtime.setExecutionRoleArn("arn:aws:iam::" + ACCOUNT + ":role/step");
        EmrCluster requested = cluster("roles", true, sparkStep("profile", "CONTINUE"), runtime);
        requested.setJobFlowRole("EMR_EC2_DefaultRole");

        withIam.service.runJobFlow(requested, REGION);
        withIam.runStepThread();
        withIam.runStepThread();

        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/emr-ec2", runner.jobs.get(0).executionRole());
        assertEquals("arn:aws:iam::" + ACCOUNT + ":role/step", runner.jobs.get(1).executionRole());
    }

    @Test
    void aJobFlowRoleArnOfAnotherAccountOrPathNamesNoProfile() {
        // The instance profile is read as IAM's passed-role check reads it: by its name or by its own ARN, so an ARN
        // of another account or path, which that check finds no role for, gives the steps no role either.
        IamService iam = mock(IamService.class);
        InstanceProfile profile = new InstanceProfile();
        profile.setArn("arn:aws:iam::" + ACCOUNT + ":instance-profile/EMR_EC2_DefaultRole");
        profile.setRoleNames(List.of("emr-ec2"));
        IamRole role = new IamRole();
        role.setArn("arn:aws:iam::" + ACCOUNT + ":role/emr-ec2");
        when(iam.findInstanceProfile(ACCOUNT, "EMR_EC2_DefaultRole")).thenReturn(Optional.of(profile));
        when(iam.findRole(ACCOUNT, "emr-ec2")).thenReturn(Optional.of(role));
        EmrServiceFixture withIam = EmrServiceFixture.docker(runner, iam);
        List<String> named = List.of("arn:aws:iam::999999999999:instance-profile/EMR_EC2_DefaultRole",
                "arn:aws:iam::" + ACCOUNT + ":instance-profile/other/EMR_EC2_DefaultRole", profile.getArn());
        for (int i = 0; i < named.size(); i++) {
            EmrCluster requested = cluster("named-" + i, true, sparkStep("profile", "CONTINUE"));
            requested.setJobFlowRole(named.get(i));
            withIam.service.runJobFlow(requested, REGION);
            withIam.runStepThread();
        }

        assertNull(runner.jobs.get(0).executionRole());
        assertNull(runner.jobs.get(1).executionRole());
        assertEquals(role.getArn(), runner.jobs.get(2).executionRole());
    }

    @Test
    void aStepRunsWithoutARoleWhenIamKnowsNone() {
        service.runJobFlow(cluster("roleless", true, sparkStep("plain", "CONTINUE")), REGION);

        fixture.runStepThread();

        assertNull(runner.jobs.get(0).executionRole());
    }

    @Test
    void leftoverDriversBootstrapImagesAndStorageAreRemovedWhenTheServiceStartsUnlessReconcilingIsOff() {
        for (boolean reconcile : List.of(true, false)) {
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().emr().runnerMode()).thenReturn("docker");
            when(config.services().emr().reconcileContainersOnStartup()).thenReturn(reconcile);
            EmrServerlessSparkRunner sparkRunner = mock(EmrServerlessSparkRunner.class);
            EmrBootstrapRunner bootstrapRunner = mock(EmrBootstrapRunner.class);
            EmrClusterStorage clusterStorage = mock(EmrClusterStorage.class);
            RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);

            new EmrService(new InMemoryStorageFactory(ACCOUNT), config, regionResolver,
                    new EmrEventPublisher(mock(EventBridgeService.class), JacksonConfig.jsonMapper(), regionResolver),
                    sparkRunner, bootstrapRunner, clusterStorage, mock(EmrReleaseImages.class), mock(IamService.class),
                    mock(SparkConnectProxy.class), mock(EmrAutomaticScaling.class))
                    .shutdown();

            verify(sparkRunner, times(reconcile ? 1 : 0)).removeLeftoverDrivers("emr");
            verify(bootstrapRunner, times(reconcile ? 1 : 0)).removeImages(Set.of());
            verify(clusterStorage, times(reconcile ? 1 : 0)).removeAllBut(Set.of());
        }
    }

    @Test
    void aClustersBootstrapActionsRunWhileItIsBootstrappingThenItsStepsRunInTheImageTheyLeft() {
        IamService iam = instanceProfileIam();
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, iam);
        EmrCluster requested = bootstrapped(cluster("bootstrapped", true, sparkStep("report", "CONTINUE")));
        requested.setJobFlowRole("EMR_EC2_DefaultRole");
        requested.setLogUri("s3://logs/emr/");
        // ListInstances lists the core group's two instances before the master's.
        requested.setInstanceGroups(new ArrayList<>(List.of(group("CORE", 2), group("MASTER", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String stepId = cluster.getSteps().get(0).getId();

        assertEquals("BOOTSTRAPPING", bootstrapping.service.describeCluster(cluster.getId()).getState());
        assertEquals("PENDING", bootstrapping.service.describeStep(cluster.getId(), stepId).getState());
        bootstrapping.runStepThread();

        // "logs/<cluster-id>/node/<primary-instance-id>/bootstrap-actions/<action-number>/stdout.gz"
        assertEquals(new BootstrapRunner.Bootstrap(cluster.getId(), ACCOUNT, REGION, "emr-7.5.0", null, null,
                "arn:aws:iam::" + ACCOUNT + ":role/emr-ec2", List.of(
                        new BootstrapRunner.Action("pandas", INSTALL, List.of("pandas", "2.2")),
                        new BootstrapRunner.Action("jars", "s3://bucket/bootstrap/jars.sh", List.of())),
                "s3://logs/emr/" + cluster.getId() + "/node/i-00000000000000001/bootstrap-actions/"),
                bootstrap.bootstraps.get(0));
        assertEquals("RUNNING", bootstrapping.service.describeCluster(cluster.getId()).getState());
        assertEquals("RUNNING", bootstrapping.service.describeStep(cluster.getId(), stepId).getState());
        bootstrapping.runStepThread();

        assertEquals(IMAGE, runner.jobs.get(0).imageTemplate());
        // A cluster without Hive runs in the release's EMR Serverless image, which none makes.
        assertEquals(List.of(), bootstrapping.releaseImages.asked);
        assertEquals("COMPLETED", bootstrapping.service.describeStep(cluster.getId(), stepId).getState());
        assertEquals(List.of("STARTING", "PENDING report", "RUNNING report", "COMPLETED report", "WAITING"),
                bootstrapping.states());
    }

    @Test
    void aClusterWithoutBootstrapActionsRunsItsStepsInTheReleasesImage() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(cluster("plain", true, sparkStep("report", "CONTINUE")),
                REGION);

        assertEquals("RUNNING", bootstrapping.service.describeCluster(cluster.getId()).getState());
        bootstrapping.runStepThread();

        assertTrue(bootstrap.bootstraps.isEmpty());
        assertNull(runner.jobs.get(0).imageTemplate());
    }

    @Test
    void aHiveStepOnAClusterWithHiveRunsHiveScriptsHiveOnTheClustersStorage() {
        EmrStep query = hiveStep("report", "-f", "s3://bucket/queries/report.q", "-d", "INPUT=s3://bucket/in/");
        EmrCluster requested = cluster("hive", true, query);
        requested.setApplications("[{\"Name\": \"Hive\"}, {\"Name\": \"Spark\"}]");
        requested.setLogUri("s3://logs/emr/");
        requested.setConfigurations("""
                [{"Classification": "hive-site", "Properties": {"hive.exec.reducers.max": "8"}},
                 {"Classification": "hive-env", "Configurations": [
                   {"Classification": "export", "Properties": {"HADOOP_HEAPSIZE": "2048"}}]},
                 {"Classification": "spark-defaults", "Properties": {"spark.executor.cores": "2"}},
                 {"Classification": "spark-env", "Configurations": [
                   {"Classification": "export", "Properties": {"PYSPARK_PYTHON": "/usr/bin/python3.11"}}]}]""");
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        String stepId = cluster.getSteps().get(0).getId();

        fixture.runStepThread();

        SparkJobRunner.Job job = runner.jobs.get(0);
        assertEquals(SparkJobRunner.Engine.HIVE, job.engine());
        assertEquals(stepId, job.runId());
        // The release's EMR Serverless image with its EMR Serverless Hive image's Hive, made on the step's thread.
        assertEquals(List.of(List.of("emr-7.5.0", "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest",
                "public.ecr.aws/emr-serverless/hive/emr-7.5.0:latest", "true", "false")), fixture.releaseImages.asked);
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, job.imageTemplate());
        assertNull(job.customImage());
        assertEquals(List.of("hive-script", "--run-hive-script", "--args"), job.command());
        assertEquals(List.of("--hiveconf", "hive.exec.reducers.max=8", "-f", "s3://bucket/queries/report.q", "-d",
                "INPUT=s3://bucket/in/"), job.application());
        // Its cluster's Spark settings are not Hive's.
        assertEquals(Map.of(), job.sparkDefaults());
        assertEquals(Map.of("HADOOP_HEAPSIZE", "2048"), job.environment());
        // A cluster with Hive's primary node runs its metastore service, which its steps use, with its hive-site.
        assertEquals("true", fixture.clusterStorage.hdfs.get(0).get(4));
        assertEquals(Map.of("hive.exec.reducers.max", "8"), fixture.clusterStorage.metastores.get(0).settings());
        assertEquals(hdfsStorage(cluster).withHiveMetastore("thrift://ip-10-0-0-1.ec2.internal:9083"), job.storage());
        assertEquals("s3://logs/emr/" + cluster.getId() + "/steps/" + stepId + "/", job.logFolder());
        assertEquals(List.of(cluster.getId()), fixture.clusterStorage.created);
        assertEquals("COMPLETED", service.describeStep(cluster.getId(), stepId).getState());
        // Held from when the step got it until it ended, so no newer image of its kind removed it under the step.
        assertEquals(List.of(EmrServiceFixture.RecordingReleaseImages.IMAGE), fixture.releaseImages.released);
    }

    @Test
    void aStepThatCouldNotStartReleasesTheImageItWasGiven() {
        EmrCluster requested = cluster("hive-failing", true, hiveStep("report", "-e", "show tables;"));
        requested.setApplications("[{\"Name\": \"Hive\"}]");
        runner.whileRunning = () -> {
            throw new IllegalStateException("The step's container could not be created");
        };
        service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(EmrServiceFixture.RecordingReleaseImages.IMAGE), fixture.releaseImages.released);
    }

    @Test
    void aClusterWithHivesImageIsMadeOfTheImagesTheTemplatesNameAndItsSparkStepsRunInItToo() {
        EmrService templated = fixture.withHiveImageTemplate("registry.internal/emr-serverless/hive/%s:20250425");
        EmrCluster requested = cluster("templated", true, sparkStep("report", "CONTINUE"));
        requested.setApplications("[{\"Name\": \"Hive\"}, {\"Name\": \"Spark\"}]");
        templated.runJobFlow(requested, REGION);

        fixture.runStepThread();

        assertEquals(List.of(List.of("emr-7.5.0", "public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest",
                "registry.internal/emr-serverless/hive/emr-7.5.0:20250425", "true", "false")),
                fixture.releaseImages.asked);
        assertEquals(SparkJobRunner.Engine.SPARK, runner.jobs.get(0).engine());
        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, runner.jobs.get(0).imageTemplate());
    }

    @Test
    void aBootstrappedClusterWithHiveBootstrapsInItsImageAndItsStepsRunInTheImageTheBootstrapLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster requested = bootstrapped(cluster("bootstrapped-hive", true, hiveStep("report", "-e", "select 1")));
        requested.setApplications("[{\"Name\": \"Hive\"}]");
        bootstrapping.service.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();
        bootstrapping.runStepThread();

        assertEquals(EmrServiceFixture.RecordingReleaseImages.IMAGE, bootstrap.bootstraps.get(0).imageTemplate());
        assertEquals(SparkJobRunner.Engine.HIVE, runner.jobs.get(0).engine());
        assertEquals(IMAGE, runner.jobs.get(0).imageTemplate());
        // Made once, for the bootstrap: the image it left holds it. Released once the bootstrap ended.
        assertEquals(1, bootstrapping.releaseImages.asked.size());
        assertEquals(List.of(EmrServiceFixture.RecordingReleaseImages.IMAGE), bootstrapping.releaseImages.released);
    }

    @Test
    void aBootstrapRunsOnItsClustersNetworkAtAnAddressItsRelayAnswersAsThePrimaryNode() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.metadata = true;
        EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("bootstrapped-metadata", true)),
                REGION);

        bootstrapping.runStepThread();

        BootstrapRunner.Bootstrap ran = bootstrap.bootstraps.get(0);
        assertEquals(EmrServiceFixture.RecordingStorage.HDFS_NETWORK, ran.metadataNetwork());
        assertEquals("169.254.0.1", ran.metadataAddress());
        assertEquals("i-00000000000000001", bootstrapping.clusterStorage.given.get(0).getInstanceId());
        assertEquals(List.of("169.254.0.1"), bootstrapping.clusterStorage.released);
        assertEquals(cluster.getId(), bootstrapping.clusterStorage.relays.get(0).get(0));
    }

    @Test
    void aClusterWhoseBootstrapAloneHadAMetadataRelayRemovesItAsItEnds() {
        bootstrap.outcome = BootstrapRunner.Outcome.actionFailed(1, 1);
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.metadata = true;
        EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("bootstrap-only", true)), REGION);

        bootstrapping.runStepThread();
        assertEquals("TERMINATED_WITH_ERRORS", bootstrapping.service.describeCluster(cluster.getId()).getState());
        bootstrapping.runStepThread();

        // Its network and relay go as its storage does, though no step of it ran.
        assertEquals(List.of(cluster.getId()), bootstrapping.clusterStorage.removed);
    }

    @Test
    void aBootstrapWhoseRelayCannotStartEndsItsClusterWhoseNetworkThenGoes() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.metadata = true;
        bootstrapping.clusterStorage.metadataFailure = new IllegalStateException("The relay did not listen");
        EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("no-relay", true)), REGION);

        bootstrapping.runStepThread();

        EmrCluster ended = bootstrapping.service.describeCluster(cluster.getId());
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("INTERNAL_ERROR", ended.getStateChangeReasonCode());
        assertEquals(List.of(), bootstrap.bootstraps);
        bootstrapping.runStepThread();
        assertEquals(List.of(cluster.getId()), bootstrapping.clusterStorage.removed);
    }

    @Test
    void eachCoreAndTaskNodeRunsTheBootstrapActionsAsItselfBesideThePrimaryNodeAndRunsFromWhatTheyLeft() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrap.outcomes = ran -> BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrCluster requested = bootstrapped(cluster("node-bootstraps", true, sparkStep("report", "CONTINUE")));
        requested.setLogUri("s3://logs/emr/");
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 2), group("TASK", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String id = cluster.getId();

        bootstrapping.runStepThread();

        // The primary node's, and each node's as that node, in the same image, its output under its own instance.
        Map<String, BootstrapRunner.Bootstrap> byNode = new HashMap<>();
        bootstrap.bootstraps.forEach(ran -> byNode.put(String.valueOf(ran.node()), ran));
        assertEquals(Set.of("null", "1-1", "1-2", "2-1"), byNode.keySet());
        assertEquals("MASTER", byNode.get("null").instanceRole());
        assertEquals("CORE", byNode.get("1-1").instanceRole());
        assertEquals("CORE", byNode.get("1-2").instanceRole());
        assertEquals("TASK", byNode.get("2-1").instanceRole());
        assertEquals("s3://logs/emr/" + id + "/node/i-00000000000000001/bootstrap-actions/",
                byNode.get("null").logFolder());
        assertEquals("s3://logs/emr/" + id + "/node/i-00000000000000004/bootstrap-actions/",
                byNode.get("2-1").logFolder());
        assertEquals(byNode.get("null").imageTemplate(), byNode.get("2-1").imageTemplate());
        assertEquals(byNode.get("null").actions(), byNode.get("1-2").actions());
        EmrCluster ready = bootstrapping.service.describeCluster(id);
        assertEquals("sha256:" + id, ready.getBootstrapImage());
        assertEquals(Map.of("1-1", "sha256:" + id + "-1-1", "1-2", "sha256:" + id + "-1-2", "2-1",
                "sha256:" + id + "-2-1"), ready.getNodeBootstrapImages());

        bootstrapping.runStepThread();

        // Each node runs from what its own actions left, the steps from the primary node's.
        assertEquals(List.of("sha256:" + id + "-1-1", "sha256:" + id + "-1-2", "sha256:" + id + "-2-1"),
                bootstrapping.clusterStorage.yarns.get(0).nodes().stream().map(ClusterStorage.Node::image).toList());
        assertEquals("sha256:" + id, runner.jobs.get(0).imageTemplate());
    }

    @Test
    void aClusterWhoseNodesRunInNoContainersOfTheirOwnRunsItsBootstrapOnThePrimaryNodeAlone() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster requested = bootstrapped(cluster("primary-bootstrap", true));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 2))));
        bootstrapping.service.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();

        assertEquals(1, bootstrap.bootstraps.size());
        assertNull(bootstrap.bootstraps.get(0).node());
    }

    @Test
    void aNodeWhoseActionsFailRunsThemAgainInAFreshContainerAndTheClusterCarriesOn() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        AtomicInteger attempts = new AtomicInteger();
        bootstrap.outcomes = ran -> "1-1".equals(ran.node()) && attempts.getAndIncrement() == 0
                ? BootstrapRunner.Outcome.actionFailed(2, 1)
                : BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrCluster requested = bootstrapped(cluster("node-retry", true));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();

        // As EMR "attempts to reallocate the failed instances and continue".
        assertEquals(2, bootstrap.bootstraps.stream().filter(ran -> "1-1".equals(ran.node())).count());
        EmrCluster ready = bootstrapping.service.describeCluster(cluster.getId());
        assertEquals("WAITING", ready.getState());
        assertEquals(Map.of("1-1", "sha256:" + cluster.getId() + "-1-1"), ready.getNodeBootstrapImages());
    }

    @Test
    void aNodeWhoseActionsFailTwiceEndsTheClusterInFlocisWordsAndItsImagesGo() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrap.outcomes = ran -> "2-1".equals(ran.node()) ? BootstrapRunner.Outcome.actionFailed(1, 3)
                : BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrCluster requested = bootstrapped(cluster("node-failure", true, sparkStep("report", "CONTINUE")));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String id = cluster.getId();

        bootstrapping.runStepThread();

        assertEquals(2, bootstrap.bootstraps.stream().filter(ran -> "2-1".equals(ran.node())).count());
        EmrCluster ended = bootstrapping.service.describeCluster(id);
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("BOOTSTRAP_FAILURE", ended.getStateChangeReasonCode());
        assertEquals("On the task instance (i-00000000000000003), bootstrap action 1 returned a non-zero return code",
                ended.getStateChangeMessage());
        // No source gives an error code for a node that is not the primary.
        assertEquals(List.of(), ended.getErrorDetails());
        assertEquals("CANCELLED", bootstrapping.service.describeStep(id, cluster.getSteps().get(0).getId()).getState());
        while (bootstrapping.stepThreadsWaiting() > 0) {
            bootstrapping.runStepThread();
        }
        assertEquals(Set.of("sha256:" + id, "sha256:" + id + "-1-1"), Set.copyOf(bootstrap.removed));
    }

    @Test
    void aNodeAResizeAddsRunsTheBootstrapActionsBeforeItStartsAndOneThatLeavesKeepsItsImageUntilTheClusterEnds() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrap.outcomes = ran -> BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrCluster requested = bootstrapped(cluster("node-resize", true, sparkStep("report", "CONTINUE")));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String id = cluster.getId();
        bootstrapping.runStepThread();
        bootstrapping.runStepThread();
        String task = cluster.getInstanceGroups().get(2).getId();

        bootstrapping.service.modifyInstanceGroups(id, REGION,
                List.of(new EmrService.InstanceGroupModification(task, 2, null)));
        bootstrapping.runStepThread();

        // "If you add nodes to a running cluster, bootstrap actions also run on those nodes in the same way."
        BootstrapRunner.Bootstrap added = bootstrap.bootstraps.get(bootstrap.bootstraps.size() - 1);
        assertEquals("2-2", added.node());
        assertEquals("TASK", added.instanceRole());
        assertEquals("sha256:" + id + "-2-2", bootstrapping.clusterStorage.resizes.get(0).nodes().get(2).image());

        bootstrapping.service.modifyInstanceGroups(id, REGION,
                List.of(new EmrService.InstanceGroupModification(task, 1, null)));
        bootstrapping.runStepThread();

        // Added again, it would run them again, as a new instance does; being decommissioned, it may still run from
        // its image, which goes as the cluster ends.
        EmrCluster shrunk = bootstrapping.service.describeCluster(id);
        assertFalse(shrunk.getNodeBootstrapImages().containsKey("2-2"));
        assertEquals(List.of("sha256:" + id + "-2-2"), shrunk.getRetiredBootstrapImages());
        assertFalse(bootstrap.removed.contains("sha256:" + id + "-2-2"));
        bootstrapping.service.terminateJobFlows(List.of(id));
        while (bootstrapping.stepThreadsWaiting() > 0) {
            bootstrapping.runStepThread();
        }
        assertTrue(bootstrap.removed.contains("sha256:" + id + "-2-2"));
        assertEquals(List.of(), bootstrapping.service.describeCluster(id).getRetiredBootstrapImages());
    }

    @Test
    void aNodeAResizeTookAwayWhileItsBootstrapRanLeavesNoImageForOneAddedInItsPlace() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrCluster requested = bootstrapped(cluster("node-gone", true, sparkStep("report", "CONTINUE")));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String id = cluster.getId();
        String task = cluster.getInstanceGroups().get(2).getId();
        AtomicBoolean shrunk = new AtomicBoolean();
        bootstrap.outcomes = ran -> {
            if ("2-2".equals(ran.node()) && shrunk.compareAndSet(false, true)) {
                bootstrapping.service.modifyInstanceGroups(id, REGION,
                        List.of(new EmrService.InstanceGroupModification(task, 1, null)));
            }
            return BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        };
        bootstrapping.runStepThread();
        bootstrapping.runStepThread();

        bootstrapping.service.modifyInstanceGroups(id, REGION,
                List.of(new EmrService.InstanceGroupModification(task, 2, null)));
        bootstrapping.runStepThread();

        EmrCluster now = bootstrapping.service.describeCluster(id);
        assertFalse(now.getNodeBootstrapImages().containsKey("2-2"));
        assertEquals(List.of("sha256:" + id + "-2-2"), now.getRetiredBootstrapImages());
    }

    @Test
    void aBootstrapThatCannotRunForTheNodesAResizeAddsEndsTheClusterAsAtItsStart() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        bootstrapping.clusterStorage.metadata = true;
        bootstrap.outcomes = ran -> BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        EmrCluster requested = bootstrapped(cluster("node-setup", true, sparkStep("report", "CONTINUE")));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String id = cluster.getId();
        bootstrapping.runStepThread();
        bootstrapping.runStepThread();
        bootstrapping.clusterStorage.metadataFailure = new IllegalStateException("The relay did not listen");

        bootstrapping.service.modifyInstanceGroups(id, REGION,
                List.of(new EmrService.InstanceGroupModification(cluster.getInstanceGroups().get(2).getId(), 2, null)));
        bootstrapping.runStepThread();

        EmrCluster ended = bootstrapping.service.describeCluster(id);
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("INTERNAL_ERROR", ended.getStateChangeReasonCode());
        assertEquals("Floci could not run the bootstrap actions: The relay did not listen",
                ended.getStateChangeMessage());
        // Its nodes do not change.
        assertEquals(List.of(), bootstrapping.clusterStorage.resizes);
    }

    @Test
    void aPrimaryNodeWhoseActionsFailStopsItsNodesBootstrapsAndEndsTheClusterWithItsFailure() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        // A node's bootstrap ends stopped, as the stop removes its container.
        bootstrap.outcomes = ran -> ran.node() == null ? BootstrapRunner.Outcome.actionFailed(1, 2)
                : BootstrapRunner.Outcome.halted();
        EmrCluster requested = bootstrapped(cluster("primary-failure", true));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 2))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);

        bootstrapping.runStepThread();

        assertEquals(List.of(cluster.getId()), bootstrap.stopped);
        EmrCluster ended = bootstrapping.service.describeCluster(cluster.getId());
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("On the master instance (i-00000000000000001), bootstrap action 1 returned a non-zero return code",
                ended.getStateChangeMessage());
    }

    @Test
    void aClusterThatEndsWhileANodeAResizeAddedRunsItsBootstrapStopsIt() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.clusterStorage.ownNetwork = true;
        EmrCluster requested = bootstrapped(cluster("ends-resizing", true, sparkStep("report", "CONTINUE")));
        requested.setInstanceGroups(new ArrayList<>(List.of(group("MASTER", 1), group("CORE", 1), group("TASK", 1))));
        EmrCluster cluster = bootstrapping.service.runJobFlow(requested, REGION);
        String id = cluster.getId();
        AtomicBoolean ended = new AtomicBoolean();
        bootstrap.outcomes = ran -> {
            if ("2-2".equals(ran.node()) && ended.compareAndSet(false, true)) {
                bootstrapping.service.terminateJobFlows(List.of(id));
                // As the stop removes its container.
                return BootstrapRunner.Outcome.halted();
            }
            return BootstrapRunner.Outcome.succeeded("sha256:" + ran.name());
        };
        bootstrapping.runStepThread();
        bootstrapping.runStepThread();

        bootstrapping.service.modifyInstanceGroups(id, REGION,
                List.of(new EmrService.InstanceGroupModification(cluster.getInstanceGroups().get(2).getId(), 2, null)));
        while (bootstrapping.stepThreadsWaiting() > 0) {
            bootstrapping.runStepThread();
        }

        assertEquals(List.of(id), bootstrap.stopped);
        assertEquals("TERMINATED", bootstrapping.service.describeCluster(id).getState());
        assertEquals(List.of(), bootstrapping.clusterStorage.resizes);
    }

    @Test
    void aClusterWithHiveThatEndsBeforeItsBootstrapOrStepRunsMakesNoImage() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster unbooted = bootstrapped(cluster("ended-bootstrapping", true));
        unbooted.setApplications("[{\"Name\": \"Hive\"}]");
        String unbootedId = bootstrapping.service.runJobFlow(unbooted, REGION).getId();
        EmrCluster unrun = cluster("ended-running", true, hiveStep("report", "-e", "select 1"));
        unrun.setApplications("[{\"Name\": \"Hive\"}]");
        String unrunId = service.runJobFlow(unrun, REGION).getId();

        bootstrapping.service.terminateJobFlows(List.of(unbootedId));
        service.terminateJobFlows(List.of(unrunId));
        bootstrapping.runStepThread();
        fixture.runStepThread();

        // Each image would be pulled, several GB, and made: a thread that comes after the cluster's end makes none.
        assertEquals(List.of(), bootstrapping.releaseImages.asked);
        assertEquals(List.of(), fixture.releaseImages.asked);
    }

    @Test
    void anImageWithHiveThatCannotBeMadeFailsTheStepOrEndsTheBootstrappingCluster() {
        fixture.releaseImages.failure = new IllegalStateException("Could not pull the Hive image");
        EmrCluster requested = cluster("unmade", true, hiveStep("report", "-e", "select 1"));
        requested.setApplications("[{\"Name\": \"Hive\"}]");
        EmrCluster cluster = service.runJobFlow(requested, REGION);

        fixture.runStepThread();

        EmrStep failed = service.describeStep(cluster.getId(), cluster.getSteps().get(0).getId());
        assertEquals("FAILED", failed.getState());
        assertEquals("The step could not start: Could not pull the Hive image", failed.getFailureMessage());
        assertEquals(List.of(), runner.jobs);

        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.releaseImages.failure = new IllegalStateException("Could not pull the Hive image");
        EmrCluster unbooted = bootstrapped(cluster("unbooted", true));
        unbooted.setApplications("[{\"Name\": \"Hive\"}]");
        String unbootedId = bootstrapping.service.runJobFlow(unbooted, REGION).getId();

        bootstrapping.runStepThread();

        EmrCluster ended = bootstrapping.service.describeCluster(unbootedId);
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals(List.of("INTERNAL_ERROR",
                "Floci could not run the bootstrap actions: Could not pull the Hive image"),
                List.of(ended.getStateChangeReasonCode(), ended.getStateChangeMessage()));
        assertEquals(List.of(), bootstrap.bootstraps);
    }

    @Test
    void aFailedBootstrapActionEndsTheClusterWithErrorsBeforeAnyStepRuns() {
        bootstrap.outcome = BootstrapRunner.Outcome.actionFailed(2, 1);
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(
                bootstrapped(cluster("failing", true, sparkStep("report", "CONTINUE"))), REGION);

        bootstrapping.runStepThread();

        EmrCluster ended = bootstrapping.service.describeCluster(cluster.getId());
        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("BOOTSTRAP_FAILURE", ended.getStateChangeReasonCode());
        assertEquals("On the master instance (i-00000000000000001), bootstrap action 2 returned a non-zero return code",
                ended.getStateChangeMessage());
        assertEquals("CANCELLED", bootstrapping.service.describeStep(cluster.getId(),
                cluster.getSteps().get(0).getId()).getState());
        assertTrue(runner.jobs.isEmpty());
        assertEquals(0, bootstrapping.stepThreadsWaiting());
    }

    @Test
    void aScriptThatCannotBeReadOrABootstrapThatCannotRunEndsTheClusterWithErrorsToo() {
        Map<BootstrapRunner.Outcome, List<String>> reasons = Map.of(
                BootstrapRunner.Outcome.notDownloaded(1, "The specified key does not exist."),
                List.of("BOOTSTRAP_FAILURE", "On the master instance (i-00000000000000001), bootstrap action 1 could"
                        + " not be read from " + INSTALL + ": The specified key does not exist."),
                BootstrapRunner.Outcome.couldNotRun("the image could not be pulled"),
                List.of("INTERNAL_ERROR", "Floci could not run the bootstrap actions: the image could not be pulled"));
        reasons.forEach((outcome, reason) -> {
            bootstrap.outcome = outcome;
            EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
            EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("broken", true)), REGION);

            bootstrapping.runStepThread();

            EmrCluster ended = bootstrapping.service.describeCluster(cluster.getId());
            assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
            assertEquals(reason, List.of(ended.getStateChangeReasonCode(), ended.getStateChangeMessage()));
        });
    }

    @Test
    void aFailedActionOrAScriptThatCannotBeReadGivesTheErrorDetailOfItsCodeAndABootstrapThatCannotRunNone() {
        String failedPage = ERROR_CODE_PAGES + "BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE.html";
        String unreadPage = ERROR_CODE_PAGES + "BOOTSTRAP_FAILURE_BA_DOWNLOAD_FAILED_PRIMARY.html";
        Map<BootstrapRunner.Outcome, List<List<Object>>> details = Map.of(
                BootstrapRunner.Outcome.actionFailed(2, 7), List.of(List.of(
                        "BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE",
                        List.of(List.of("primary-instance-id=i-00000000000000001", "bootstrap-action=2",
                                "return-code=7", "amazon-s3-path=s3://bucket/bootstrap/jars.sh",
                                "public-doc=" + failedPage)),
                        "On the master instance (i-00000000000000001), bootstrap action 2 returned a non-zero return"
                                + " code. For more information, see " + failedPage)),
                BootstrapRunner.Outcome.notDownloaded(1, "The specified key does not exist."), List.of(List.of(
                        "BOOTSTRAP_FAILURE_BA_DOWNLOAD_FAILED_PRIMARY",
                        List.of(List.of("primary-instance-id=i-00000000000000001", "bootstrap-action=1",
                                "amazon-s3-path=" + INSTALL, "public-doc=" + unreadPage)),
                        "On the master instance (i-00000000000000001), bootstrap action 1 could not be read from "
                                + INSTALL + ": The specified key does not exist. For more information, see "
                                + unreadPage)),
                // No ErrorDetail code is an image that cannot be pulled.
                BootstrapRunner.Outcome.couldNotRun("the image could not be pulled"), List.of());
        details.forEach((outcome, expected) -> {
            bootstrap.outcome = outcome;
            EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
            EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("broken", true)), REGION);

            bootstrapping.runStepThread();

            assertEquals(expected, errorDetails(bootstrapping.service.describeCluster(cluster.getId())));
            assertEquals(expected, errorDetails(bootstrapping.restart().service.describeCluster(cluster.getId())));
        });
    }

    @Test
    void describeClusterAndListClustersGiveTheErrorDetailsOfAClusterAFailedActionEndedAndNoneForAnother()
            throws Exception {
        bootstrap.outcome = BootstrapRunner.Outcome.actionFailed(1, 3);
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        String failedId = bootstrapping.service.runJobFlow(bootstrapped(cluster("failed", true)), REGION).getId();
        bootstrapping.runStepThread();
        String waitingId = bootstrapping.service.runJobFlow(cluster("waiting", true), REGION).getId();
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        EmrHandler handler = new EmrHandler(bootstrapping.service, mock(EmrStudioService.class),
                mock(EmrNotebookExecutionService.class), mock(EmrAppUiService.class), objectMapper);
        String page = ERROR_CODE_PAGES + "BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE.html";
        JsonNode expected = objectMapper.readTree("""
                [{"ErrorCode": "BOOTSTRAP_FAILURE_PRIMARY_WITH_NON_ZERO_CODE",
                  "ErrorData": [{"primary-instance-id": "i-00000000000000001", "bootstrap-action": "1",
                                 "return-code": "3", "amazon-s3-path": "%s", "public-doc": "%s"}],
                  "ErrorMessage": "On the master instance (i-00000000000000001), bootstrap action 1 returned a \
                non-zero return code. For more information, see %s"}]""".formatted(INSTALL, page, page));

        Map<String, JsonNode> statuses = Map.of(
                failedId, describedStatus(handler, objectMapper, failedId),
                waitingId, describedStatus(handler, objectMapper, waitingId));
        JsonNode listed = ((JsonNode) handler.handle("ListClusters", objectMapper.createObjectNode(), REGION)
                .getEntity()).path("Clusters");

        assertEquals(expected, statuses.get(failedId).path("ErrorDetails"));
        assertFalse(statuses.get(waitingId).has("ErrorDetails"));
        assertEquals(2, listed.size());
        for (JsonNode summary : listed) {
            assertEquals(statuses.get(summary.path("Id").asString()), summary.path("Status"));
        }
    }

    @Test
    void aBootstrapHandedOffBeforeATeardownLeavesItsClusterBootstrappingAndStartsNoStep() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(
                bootstrapped(cluster("torn-down", true, sparkStep("report", "CONTINUE"))), REGION);
        List<String> ran = new ArrayList<>();
        bootstrap.whileRunning = () -> ran.add("actions");
        bootstrapping.service.stopManagedContainers();

        bootstrapping.runStepThread();

        // Its actions' container would start after the bootstrap runner's teardown had passed.
        assertEquals(List.of(), ran);
        assertEquals("BOOTSTRAPPING", bootstrapping.service.describeCluster(cluster.getId()).getState());
        assertEquals(0, bootstrapping.stepThreadsWaiting());
        assertTrue(runner.jobs.isEmpty());
    }

    @Test
    void aBootstrapThatEndsAfterATeardownBeganLeavesItsClusterBootstrappingAndStartsNoStep() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(
                bootstrapped(cluster("ending", true, sparkStep("report", "CONTINUE"))), REGION);
        // Its actions succeed as the teardown begins, so its run says it ended, with the image it committed.
        bootstrap.whileRunning = bootstrapping.service::stopManagedContainers;

        bootstrapping.runStepThread();

        assertEquals("BOOTSTRAPPING", bootstrapping.service.describeCluster(cluster.getId()).getState());
        assertEquals(0, bootstrapping.stepThreadsWaiting());
        assertTrue(runner.jobs.isEmpty());
        // No cluster starts from that image, so it goes.
        assertEquals(List.of(IMAGE), bootstrap.removed);
    }

    @Test
    void fromATeardownUntilItsResetIsOverNoStepOrBootstrapIsHandedToAThread() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        bootstrapping.service.stopManagedContainers();

        // A cluster moved on after the teardowns, as a wakeup of a delayed one would.
        EmrCluster stepping = bootstrapping.service.runJobFlow(
                cluster("after", true, sparkStep("report", "CONTINUE")), REGION);
        EmrCluster bootstrapped = bootstrapping.service.runJobFlow(
                bootstrapped(cluster("bootstrapped-after", true, sparkStep("report", "CONTINUE"))), REGION);

        assertEquals(0, bootstrapping.stepThreadsWaiting());
        assertEquals("BOOTSTRAPPING", bootstrapping.service.describeCluster(bootstrapped.getId()).getState());
        assertEquals("RUNNING", bootstrapping.service.describeStep(stepping.getId(),
                stepping.getSteps().get(0).getId()).getState());
        // Once the reset is over, they are again.
        bootstrapping.service.afterReset();
        bootstrapping.service.runJobFlow(cluster("reset-over", true, sparkStep("report", "CONTINUE")), REGION);
        assertEquals(1, bootstrapping.stepThreadsWaiting());
    }

    @Test
    void aClusterTerminatedWhileBootstrappingStopsItsBootstrapAndTheImageItLeftGoes() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(
                bootstrapped(cluster("cut short", true, sparkStep("report", "CONTINUE"))), REGION);
        // As a bootstrap that had kept its image just as its cluster ended.
        bootstrap.whileRunning = () -> bootstrapping.service.terminateJobFlows(List.of(cluster.getId()));

        while (bootstrapping.stepThreadsWaiting() > 0) {
            bootstrapping.runStepThread();
        }

        EmrCluster ended = bootstrapping.service.describeCluster(cluster.getId());
        assertEquals("TERMINATED", ended.getState());
        assertEquals("USER_REQUEST", ended.getStateChangeReasonCode());
        assertEquals(List.of(cluster.getId()), bootstrap.stopped);
        assertEquals(List.of(IMAGE), bootstrap.removed);
        assertTrue(runner.jobs.isEmpty());
    }

    @Test
    void theImageABootstrapLeftGoesOnceItsClusterHasEndedAndItsLastStepIsDone() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(
                bootstrapped(cluster("transient", false, sparkStep("report", "CONTINUE"))), REGION);
        bootstrapping.runStepThread();
        // The step's driver, still running as its cluster ends, still needs the image.
        List<Integer> threadsAsTheClusterEnded = new ArrayList<>();
        runner.whileRunning = () -> {
            bootstrapping.service.terminateJobFlows(List.of(cluster.getId()));
            threadsAsTheClusterEnded.add(bootstrapping.stepThreadsWaiting());
        };

        bootstrapping.runStepThread();
        assertEquals(List.of(0), threadsAsTheClusterEnded);
        assertEquals("TERMINATED", bootstrapping.service.describeCluster(cluster.getId()).getState());
        bootstrapping.runStepThread();

        assertEquals(List.of(IMAGE), bootstrap.removed);
        assertNull(bootstrapping.service.describeCluster(cluster.getId()).getBootstrapImage());
    }

    @Test
    void anImageDockerRefusesToRemoveIsTriedAgainTheNextTimeItsClusterIsRead() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("refused", true)), REGION);
        bootstrapping.runStepThread();
        bootstrap.removes = false;
        bootstrapping.service.terminateJobFlows(List.of(cluster.getId()));

        // One removal at a time, however often the cluster is read meanwhile.
        bootstrapping.service.describeCluster(cluster.getId());
        assertEquals(1, bootstrapping.stepThreadsWaiting());
        bootstrapping.runStepThread();
        // Refused: the cluster still names its image, and reading it tries again.
        assertEquals(IMAGE, bootstrapping.service.describeCluster(cluster.getId()).getBootstrapImage());
        bootstrap.removes = true;
        bootstrapping.runStepThread();

        assertEquals(List.of(IMAGE, IMAGE), bootstrap.removed);
        assertNull(bootstrapping.service.describeCluster(cluster.getId()).getBootstrapImage());
        assertEquals(0, bootstrapping.stepThreadsWaiting());
    }

    @Test
    void aClustersStepsShareItsStorageWhichGoesOnceItHasEndedAndItsLastStepIsDone() {
        EmrCluster cluster = service.runJobFlow(cluster("shared", false, sparkStep("load", "CONTINUE"),
                sparkStep("report", "CONTINUE")), REGION);
        fixture.runStepThread();
        // The second step's driver, still running as its cluster ends, still needs the storage, however often
        // the cluster is read meanwhile.
        List<Integer> threadsAsTheClusterEnded = new ArrayList<>();
        runner.whileRunning = () -> {
            service.terminateJobFlows(List.of(cluster.getId()));
            service.describeCluster(cluster.getId());
            threadsAsTheClusterEnded.add(fixture.stepThreadsWaiting());
        };

        fixture.runStepThread();
        assertEquals(List.of(0), threadsAsTheClusterEnded);
        assertTrue(service.describeCluster(cluster.getId()).isStorageCreated());
        fixture.runStepThread();

        SparkJobRunner.Storage storage = hdfsStorage(cluster);
        assertEquals(List.of(storage, storage), runner.jobs.stream().map(SparkJobRunner.Job::storage).toList());
        assertEquals(List.of(cluster.getId()), fixture.clusterStorage.removed);
        assertFalse(service.describeCluster(cluster.getId()).isStorageCreated());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void theStorageOfAClusterItsLastStepEndedGoesWithoutTheClusterBeingReadAgain() {
        EmrCluster cluster = service.runJobFlow(cluster("finished", false, sparkStep("report", "CONTINUE")), REGION);

        fixture.runStepThread();
        // The step's end ended the cluster, and its storage's removal is on a thread of its own already.
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();

        assertEquals(List.of(cluster.getId()), fixture.clusterStorage.removed);
        EmrCluster ended = service.describeCluster(cluster.getId());
        assertEquals("TERMINATED", ended.getState());
        assertFalse(ended.isStorageCreated());
    }

    @Test
    void storageMadeAsAResetSweptGoesOnceItsStepsThreadIsDone() {
        EmrCluster cluster = service.runJobFlow(cluster("reset", true, sparkStep("load", "CONTINUE")), REGION);
        // The reset sweeps every cluster's storage while the step's thread is making it.
        fixture.clusterStorage.whileCreating = service::beforeReset;

        fixture.runStepThread();

        assertEquals(List.of(Set.of()), fixture.clusterStorage.kept);
        assertEquals(List.of(cluster.getId()), fixture.clusterStorage.removed);
        assertEquals(List.of(), runner.driversStarted);
    }

    @Test
    void storageDockerRefusesToRemoveIsTriedAgainTheNextTimeItsClusterIsRead() {
        EmrCluster cluster = service.runJobFlow(cluster("refused", true, sparkStep("load", "CONTINUE")), REGION);
        fixture.runStepThread();
        fixture.clusterStorage.refuse = true;
        service.terminateJobFlows(List.of(cluster.getId()));

        // One removal at a time, however often the cluster is read meanwhile.
        service.describeCluster(cluster.getId());
        assertEquals(1, fixture.stepThreadsWaiting());
        fixture.runStepThread();
        // Refused: the cluster still keeps its storage, and reading it tries again.
        assertTrue(service.describeCluster(cluster.getId()).isStorageCreated());
        fixture.clusterStorage.refuse = false;
        fixture.runStepThread();

        assertEquals(List.of(cluster.getId(), cluster.getId()), fixture.clusterStorage.removed);
        assertFalse(service.describeCluster(cluster.getId()).isStorageCreated());
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void aClusterWhoseStepsNoContainerRanHasNoStorage() {
        EmrStep query = sparkStep("query", "CONTINUE");
        query.setArgs(new ArrayList<>(List.of("pig-script", "--run-pig-script", "--args", "-f", "s3://bucket/q.pig")));
        EmrCluster requested = cluster("unrun", true, query);
        requested.setApplications(PIG);
        EmrCluster cluster = service.runJobFlow(requested, REGION);
        fixture.runStepThread();

        service.terminateJobFlows(List.of(cluster.getId()));

        assertFalse(service.describeCluster(cluster.getId()).isStorageCreated());
        assertEquals(List.of(), fixture.clusterStorage.created);
        assertEquals(List.of(), fixture.clusterStorage.removed);
        assertEquals(0, fixture.stepThreadsWaiting());
    }

    @Test
    void theStorageOfClustersThatAreGoneOrHaveEndedIsRemovedBeforeARestartedClusterCanMoveOn() {
        // Its step was running as Floci stopped: the wakeup that fails it could start another step.
        EmrCluster up = service.runJobFlow(cluster("up", true, sparkStep("cut", "CONTINUE")), REGION);
        EmrCluster ended = service.runJobFlow(cluster("ended", true), REGION);
        service.terminateJobFlows(List.of(ended.getId()));
        EmrService.Wakeups wakeups = mock(EmrService.Wakeups.class);
        doAnswer(invocation -> {
            assertEquals(List.of(Set.of(up.getId())), fixture.clusterStorage.kept);
            return null;
        }).when(wakeups).at(any(), any());

        fixture.restartReconciling(mock(SparkJobRunner.class), wakeups);

        verify(wakeups, atLeastOnce()).at(any(), any());
        assertEquals(List.of(Set.of(up.getId())), fixture.clusterStorage.kept);
    }

    @Test
    void aResetRemovesTheStorageOfEveryCluster() {
        service.beforeReset();

        assertEquals(List.of(Set.of()), fixture.clusterStorage.kept);
    }

    @Test
    void aClusterARestartLeftBootstrappingEndsWithErrors() {
        EmrServiceFixture bootstrapping = EmrServiceFixture.docker(runner, bootstrap, null);
        EmrCluster cluster = bootstrapping.service.runJobFlow(bootstrapped(cluster("interrupted", true)), REGION);

        EmrCluster ended = bootstrapping.restart().service.describeCluster(cluster.getId());

        assertEquals("TERMINATED_WITH_ERRORS", ended.getState());
        assertEquals("INTERNAL_ERROR", ended.getStateChangeReasonCode());
        assertEquals(EmrService.BOOTSTRAP_INTERRUPTED, ended.getStateChangeMessage());
        assertEquals(List.of(), ended.getErrorDetails());
    }

    @Test
    void aResetRemovesEveryImageABootstrapLeft() {
        EmrServiceFixture.docker(runner, bootstrap, null).service.beforeReset();

        assertEquals(List.of(Set.of()), bootstrap.kept);
    }

    // A cluster's ErrorDetails, each as its code, each of its ErrorData maps as its pairs in order, and its message.
    private static List<List<Object>> errorDetails(EmrCluster cluster) {
        List<List<Object>> details = new ArrayList<>();
        for (EmrErrorDetail detail : cluster.getErrorDetails()) {
            List<List<String>> data = new ArrayList<>();
            for (Map<String, String> pairs : detail.getErrorData()) {
                data.add(pairs.entrySet().stream().map(pair -> pair.getKey() + "=" + pair.getValue()).toList());
            }
            details.add(List.of(detail.getErrorCode(), data, detail.getErrorMessage()));
        }
        return details;
    }

    // The Status DescribeCluster gives a cluster.
    private static JsonNode describedStatus(EmrHandler handler, ObjectMapper objectMapper, String clusterId) {
        JsonNode answer = (JsonNode) handler.handle("DescribeCluster",
                objectMapper.createObjectNode().put("ClusterId", clusterId), REGION).getEntity();
        return answer.path("Cluster").path("Status");
    }

    // Two bootstrap actions, as RunJobFlow stores them.
    private static EmrCluster bootstrapped(EmrCluster cluster) {
        cluster.setBootstrapActions("""
                [{"Name": "pandas", "ScriptBootstrapAction": {"Path": "%s", "Args": ["pandas", "2.2"]}},
                 {"Name": "jars", "ScriptBootstrapAction": {"Path": "s3://bucket/bootstrap/jars.sh"}}]"""
                .formatted(INSTALL));
        return cluster;
    }

    // A fleet of one on-demand unit of those instance types, with those instance type configs for them.
    private static EmrInstanceFleet typedFleet(String type, List<String> instanceTypes, String instanceTypeConfigs) {
        EmrInstanceFleet fleet = fleet(type, 1, 0);
        fleet.setInstanceTypes(instanceTypes);
        fleet.setInstanceTypeConfigs("[" + instanceTypeConfigs + "]");
        return fleet;
    }

    private static EmrInstanceFleet fleet(String type, int onDemand, int spot) {
        EmrInstanceFleet fleet = new EmrInstanceFleet();
        fleet.setInstanceFleetType(type);
        fleet.setTargetOnDemandCapacity(onDemand);
        fleet.setTargetSpotCapacity(spot);
        return fleet;
    }

    // A spark-submit step through command-runner.jar, written for a cluster with YARN.
    // A cluster's storage as a step gets it, its HDFS on the primary node of a cluster with no instance groups.
    private static SparkJobRunner.Storage hdfsStorage(EmrCluster cluster) {
        return new SparkJobRunner.Storage(cluster.getId() + "-home", cluster.getId() + "-mnt")
                .withHdfs("ip-10-0-0-1.ec2.internal", EmrServiceFixture.RecordingStorage.HDFS_ADDRESS,
                        EmrServiceFixture.RecordingStorage.HDFS_NETWORK);
    }

    // The AWS CLI's Hive step: command-runner.jar running hive-script with the step's arguments after its --args.
    private static EmrStep hiveStep(String name, String... args) {
        EmrStep step = new EmrStep();
        step.setName(name);
        step.setActionOnFailure("CONTINUE");
        step.setJar("command-runner.jar");
        List<String> command = new ArrayList<>(List.of("hive-script", "--run-hive-script", "--args"));
        command.addAll(List.of(args));
        step.setArgs(command);
        return step;
    }

    // IAM holding the account's instance profile EMR_EC2_DefaultRole, whose role is emr-ec2.
    private static IamService instanceProfileIam() {
        IamService iam = mock(IamService.class);
        InstanceProfile profile = new InstanceProfile();
        profile.setRoleNames(List.of("emr-ec2"));
        IamRole role = new IamRole();
        role.setArn("arn:aws:iam::" + ACCOUNT + ":role/emr-ec2");
        when(iam.findInstanceProfile(ACCOUNT, "EMR_EC2_DefaultRole")).thenReturn(Optional.of(profile));
        when(iam.findRole(ACCOUNT, "emr-ec2")).thenReturn(Optional.of(role));
        return iam;
    }

    private static EmrStep sparkStep(String name, String actionOnFailure) {
        EmrStep step = new EmrStep();
        step.setName(name);
        step.setActionOnFailure(actionOnFailure);
        step.setJar("command-runner.jar");
        step.setArgs(new ArrayList<>(List.of("spark-submit", "--deploy-mode", "cluster", REPORT, "s3://bucket/out/")));
        return step;
    }

    /**
     * Runs a step's driver on the test's thread: it starts, does what the test asks, and ends with
     * {@code outcome}, or stopped once {@link #stop} has been called for it.
     */
    private static final class FakeBootstrap implements BootstrapRunner {
        // A cluster's nodes' bootstraps run on threads of their own.
        final List<Bootstrap> bootstraps = Collections.synchronizedList(new ArrayList<>());
        final List<String> stopped = new ArrayList<>();
        final List<String> removed = Collections.synchronizedList(new ArrayList<>());
        final List<Set<String>> kept = new ArrayList<>();
        Outcome outcome = Outcome.succeeded(IMAGE);
        // How each bootstrap ends, where not as outcome says.
        Function<Bootstrap, Outcome> outcomes;
        Runnable whileRunning = () -> { };
        // Whether Docker removes an image it is asked to.
        boolean removes = true;

        @Override
        public Outcome run(Bootstrap bootstrap, BooleanSupplier cancelled) {
            bootstraps.add(bootstrap);
            if (cancelled.getAsBoolean()) {
                return Outcome.halted();
            }
            whileRunning.run();
            return outcomes != null ? outcomes.apply(bootstrap) : outcome;
        }

        @Override
        public void stop(String clusterId) {
            stopped.add(clusterId);
        }

        @Override
        public boolean removeImage(String image) {
            removed.add(image);
            return removes;
        }

        @Override
        public void removeImages(Set<String> kept) {
            this.kept.add(kept);
        }
    }

    private static final class FakeRunner implements SparkJobRunner {
        final List<Job> jobs = new ArrayList<>();
        final Set<String> stopped = new HashSet<>();
        // Runs sent SIGTERM: a driver that ignores it runs on.
        final Set<String> interrupted = new HashSet<>();
        final List<String> driversStarted = new ArrayList<>();
        // What progress.cancelled() said once the driver ran, and again after whileRunning.
        final List<Boolean> cancelledAsRunning = new ArrayList<>();
        Outcome outcome = Outcome.exitedWith(0);
        Runnable whileRunning = () -> { };

        @Override
        public Outcome run(Job job, Progress progress) {
            jobs.add(job);
            // As the Docker runner, a stop counts only for a run in progress, so a cancel before then is read here.
            if (progress.cancelled() || stopped.contains(job.runId())) {
                return Outcome.halted();
            }
            driversStarted.add(job.runId());
            progress.started();
            if (job.listenPort() > 0) {
                // Where nothing listens, as a server that does not answer yet.
                progress.listening("127.0.0.1", 1);
            }
            cancelledAsRunning.add(progress.cancelled());
            whileRunning.run();
            cancelledAsRunning.add(progress.cancelled());
            return stopped.contains(job.runId()) ? Outcome.halted() : outcome;
        }

        @Override
        public void stop(String runId) {
            stopped.add(runId);
        }

        // As the Docker runner, only a run whose driver runs is interrupted; one before then reads as cancelled.
        @Override
        public void interrupt(String runId) {
            if (driversStarted.contains(runId)) {
                interrupted.add(runId);
            }
        }

        @Override
        public void removeLeftoverDrivers(String service) {
            // A test's drivers live no longer than its runs.
        }
    }

    // A security configuration of service's, "pem", whose in-transit encryption has PEM certificates in S3.
    private static void createPemSecurityConfiguration(EmrService service) {
        service.createSecurityConfiguration("pem", """
                {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                  "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                    "CertificateProviderType": "PEM", "S3Object": "s3://certificates/certs.zip"}}}}""", REGION);
    }

    // The Hue among the servers yarn's primary node runs beside it, null where it runs none.
    private static ClusterStorage.Hue hueOf(ClusterStorage.Yarn yarn) {
        return yarn.sidecars().stream().filter(ClusterStorage.Hue.class::isInstance)
                .map(ClusterStorage.Hue.class::cast).findFirst().orElse(null);
    }
}
