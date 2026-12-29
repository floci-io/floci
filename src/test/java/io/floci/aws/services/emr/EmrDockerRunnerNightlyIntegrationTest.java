package io.floci.aws.services.emr;

import com.github.dockerjava.api.command.TopContainerResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CloudFormationSettingsProfile;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EmrRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3TestClients;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.RetryingTarCopier;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EmrRequests.awaitStep;
import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.floci.aws.testing.EmrServerlessRequests.awaitJobRun;
import static io.floci.aws.testing.EmrServerlessRequests.createSparkApplication;
import static io.floci.aws.testing.EmrServerlessRequests.deleteApplication;
import static io.floci.aws.testing.EmrServerlessRequests.startJobRun;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * EMR steps and EMR Serverless job runs through Floci's Docker runner for real: a cluster in the {@code docker}
 * runner mode runs each step, and an application each job run, in a container of the release's EMR Serverless image,
 * which reaches Floci's S3 and Glue from there, a job run's executors each in a container of their own, as the profile sets. The cached {@code emr-7.5.0} image keeps a local run from pulling;
 * CI pulls it (3.5 GB) the first time.
 *
 * <p>A nightly check: it pulls a 3.5 GB image and runs for over ten minutes, about half of a pull request shard, so
 * it runs with {@code -Dnightly.checks.enabled=true}.
 */
@QuarkusTest
@TestProfile(CloudFormationSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EmrDockerRunnerNightlyIntegrationTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String WORDS = "a b a\nc b a\n";
    private static final Map<String, Integer> WORD_COUNTS = Map.of("a", 3, "b", 2, "c", 1);
    private static final String MAPPER = """
            import sys
            for line in sys.stdin:
                for word in line.split():
                    print(word + "\\t1")
            """;
    private static final String REDUCER = """
            import sys
            counts = {}
            for line in sys.stdin:
                word, count = line.rstrip("\\n").split("\\t")
                counts[word] = counts.get(word, 0) + int(count)
            for word in sorted(counts):
                print(word + "\\t" + str(counts[word]))
            """;

    // Where a check of a cluster's TLS writes the zip file's certificate in a node's container, and the curl that
    // fetches a page trusting it, its answer an error where the fetch fails.
    private static final String CERTIFICATE_FILE = "/tmp/floci-ca.pem";
    private static final String CURL_TRUSTING_CERTIFICATE = "curl -sSf -m 20 --cacert " + CERTIFICATE_FILE + " ";
    // The Release Guide's commands for a HiveServer2 client on the primary node, which read the trust store and its
    // password out of /etc/hadoop/conf/ssl-server.xml ("In-transit encryption in HiveServer2").
    private static final String TRUST_STORE_FROM_SSL_SERVER = "TRUSTSTORE_PATH=$(sed -n"
            + " '/ssl.server.truststore.location/,+2p' /etc/hadoop/conf/ssl-server.xml | awk -F \"[><]\""
            + " '/value/{print $3}') && TRUSTSTORE_PASSWORD=$(sed -n '/ssl.server.truststore.password/,+2p'"
            + " /etc/hadoop/conf/ssl-server.xml | awk -F \"[><]\" '/value/{print $3}')";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    ContainerLifecycleManager lifecycle;

    @Inject
    EmulatorConfig config;

    @Inject
    EmrService emrService;

    @Inject
    CloudWatchMetricsService metricsService;

    private S3Client s3;
    private String bucket;
    private String clusterId;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void putInputs() throws InterruptedException {
        assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for EMR's Docker runner tests");
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "000000000000", Region.US_EAST_1);
        cleanup.register(s3::close);
        bucket = "emr-docker-" + UUID.randomUUID().toString().substring(0, 8);
        s3.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> S3TestClients.deleteBucket(s3, bucket));
        put("in/words.txt", WORDS);
        put("side/mapper.py", MAPPER);
        put("side/reducer.py", REDUCER);
    }

    @Test
    void aStreamingWordCountStepReadsItsInputAndWritesItsCountsInFlocisS3() {
        startCluster("[]");

        assertEquals("COMPLETED", runSingleTaskStreamingStep("command-runner.jar",
                "-files", side("mapper.py", "reducer.py"), "-mapper", "python3 mapper.py",
                "-reducer", "python3 reducer.py", "-input", s3Uri("in/"), "-output", s3Uri("out/")));
        assertEquals(WORD_COUNTS, counts("out/"));
    }

    /**
     * The cluster's {@code AWS/ElasticMapReduce} metrics through CloudWatch's API, with what its primary node says: the
     * streaming word count's one application, and the bytes it read from Floci's S3 and wrote there, in the five
     * minutes it ran in. Each of those is published by a tick at its end; the application's own publisher may publish
     * one again, with the same counts from the same window, so each period's maximum is its count. The JobHistory
     * server may list the job only some time after it ends, so the five minutes are published again until it does.
     */
    @Test
    void theClustersMetricsCountItsStepsApplicationAndTheBytesItMovedInS3() {
        startCluster("[]");
        long first = Math.floorDiv(Instant.now().getEpochSecond(), 300) * 300;

        assertEquals("COMPLETED", runSingleTaskStreamingStep("command-runner.jar",
                "-files", side("mapper.py", "reducer.py"), "-mapper", "python3 mapper.py",
                "-reducer", "python3 reducer.py", "-input", s3Uri("in/"), "-output", s3Uri("metrics-out/")));
        long last = Math.floorDiv(Instant.now().getEpochSecond(), 300) * 300;

        try (CloudWatchClient cloudWatch = AwsTestClients.create(CloudWatchClient.builder(), "000000000000",
                Region.US_EAST_1)) {
            await().atMost(Duration.ofMinutes(4)).pollInterval(Duration.ofSeconds(10)).untilAsserted(() -> {
                for (long period = first; period <= last; period += 300) {
                    new EmrMetricsPublisher(emrService, metricsService, type -> Optional.empty(), Runnable::run,
                            Runnable::run, true, 0).publish(Instant.ofEpochSecond(period + 301));
                }
                assertEquals(WORDS.length(), countedOver(cloudWatch, "S3BytesRead", first, last));
            });
            assertEquals(1, countedOver(cloudWatch, "AppsSubmitted", first, last));
            assertEquals(1, countedOver(cloudWatch, "AppsCompleted", first, last));
            assertEquals(0, countedOver(cloudWatch, "AppsFailed", first, last));
            assertTrue(countedOver(cloudWatch, "S3BytesWritten", first, last) > 0);
            assertTrue(countedOver(cloudWatch, "MemoryTotalMB", first, last) > 0);
            assertTrue(countedOver(cloudWatch, "LiveDataNodes", first, last) > 0);
        }
    }

    // A metric's maximum in each five minutes from first to last, in seconds since the epoch, summed.
    private long countedOver(CloudWatchClient cloudWatch, String metric, long first, long last) {
        return Math.round(cloudWatch.getMetricStatistics(request -> request.namespace("AWS/ElasticMapReduce")
                .metricName(metric).dimensions(dimension -> dimension.name("JobFlowId").value(clusterId))
                .startTime(Instant.ofEpochSecond(first)).endTime(Instant.ofEpochSecond(last + 300)).period(300)
                .statistics(Statistic.MAXIMUM)).datapoints().stream().mapToDouble(Datapoint::maximum).sum());
    }

    /**
     * CancelSteps' options (Management Guide, "Cancel steps"): SEND_INTERRUPT "sends a SIGTERM signal to the step",
     * which a handler may catch to clean up, and TERMINATE_PROCESS "a SIGKILL signal to the step and all its descendant
     * processes". Each step's command traps SIGTERM to print a line and exit; only the interrupted one's log holds it.
     */
    @Test
    void aSendInterruptCancelLetsTheStepHandleSigtermWhereTerminateProcessKillsIt() {
        startCluster("[]", s3Uri("logs/"));
        String script = "trap 'echo interrupted-cleanly; exit 0' TERM; echo started; sleep 300 & wait";

        for (String option : List.of("SEND_INTERRUPT", "TERMINATE_PROCESS")) {
            String stepId = EmrRequests.addStep(clusterId, option, "command-runner.jar", "bash", "-c", script);
            awaitSleeping(stepId);
            emr("CancelSteps", "{\"ClusterId\":\"" + clusterId + "\",\"StepIds\":[\"" + stepId + "\"],"
                    + "\"StepCancellationOption\":\"" + option + "\"}").then().statusCode(200);

            assertEquals("CANCELLED", awaitCancelEnded(stepId));
            String stdout = S3TestClients.gunzipped(s3, bucket,
                    "logs/" + clusterId + "/steps/" + stepId + "/stdout.gz");
            assertTrue(stdout.contains("started"), stdout);
            assertEquals("SEND_INTERRUPT".equals(option), stdout.contains("interrupted-cleanly"),
                    option + ": " + stdout);
        }
    }

    // Waits until the step is no longer RUNNING nor CANCEL_PENDING, its driver gone, and gives its state then.
    private String awaitCancelEnded(String stepId) {
        return await("step " + stepId + "'s cancel to end").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> emr("DescribeStep", "{\"ClusterId\":\"" + clusterId + "\",\"StepId\":\"" + stepId + "\"}")
                                .then().statusCode(200).extract().jsonPath().getString("Step.Status.State"),
                        state -> !"RUNNING".equals(state) && !"CANCEL_PENDING".equals(state));
    }

    // Waits until the step's command sleeps in its container, its SIGTERM handler set before that.
    private void awaitSleeping(String stepId) {
        // Named as the runner names a step's driver: its service, "emr", and its id.
        String container = ContainerStorageHelper.dockerName(config, "emr-" + stepId);
        await("step " + stepId + "'s command to sleep").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(1))
                .until(() -> sleeping(container));
    }

    private boolean sleeping(String container) {
        try {
            TopContainerResponse top = lifecycle.getDockerClient().topContainerCmd(container).exec();
            return top.getProcesses() != null && Arrays.stream(top.getProcesses())
                    .anyMatch(process -> String.join(" ", process).contains("sleep 300"));
        } catch (RuntimeException notRunningYet) {
            return false;
        }
    }

    @Test
    void aStreamingJobsMapperAndReducerRunInYarnContainersOnItsClustersCoreAndTaskNodes() {
        // Each says the host it ran on, after the words it counted.
        String where = """
                import socket
                print(sys.argv[1] + " " + socket.gethostname() + "\\t1")
                """;
        put("side/where-mapper.py", MAPPER + where);
        put("side/where-reducer.py", REDUCER + where);
        startCluster("[]", null, ",{\"Name\":\"core\",\"InstanceRole\":\"CORE\",\"InstanceType\":\"m5.xlarge\","
                + "\"InstanceCount\":1},{\"Name\":\"task\",\"InstanceRole\":\"TASK\",\"InstanceType\":\"m5.xlarge\","
                + "\"InstanceCount\":1}");
        List<String> instances = emr("ListInstances", "{\"ClusterId\":\"" + clusterId + "\"}").jsonPath()
                .getList("Instances.PrivateDnsName");
        List<String> nodes = instances.subList(1, instances.size());

        // The mapper and the reducer, from the files -files sends, with a shuffle between them, run on the core and
        // task nodes, not in the step's container.
        assertEquals("COMPLETED", runSingleTaskStreamingStep("command-runner.jar",
                "-files", side("where-mapper.py", "where-reducer.py"), "-mapper", "python3 where-mapper.py mapper",
                "-reducer", "python3 where-reducer.py reducer", "-input", s3Uri("in/"), "-output", s3Uri("where/")));
        Map<String, Integer> counts = counts("where/");
        assertEquals(WORD_COUNTS, counts.entrySet().stream().filter(entry -> !entry.getKey().contains(" "))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)), counts::toString);
        List<String> ranOn = counts.keySet().stream().filter(key -> key.contains(" ")).toList();
        assertEquals(List.of("mapper", "reducer"), ranOn.stream().map(task -> task.split(" ")[0]).distinct().toList(),
                ranOn::toString);
        for (String task : ranOn) {
            assertTrue(nodes.contains(task.split(" ")[1]), task + " among " + nodes);
        }
    }

    @Test
    void aCustomJarAtEmrsStreamingJarPathRunsItsWordCountInTheDriver() {
        startCluster("[]");

        assertEquals("COMPLETED", runSingleTaskStreamingStep("/usr/lib/hadoop-mapreduce/hadoop-streaming.jar",
                "-files", side("mapper.py", "reducer.py"), "-mapper", "python3 mapper.py",
                "-reducer", "python3 reducer.py", "-input", s3Uri("in/"), "-output", s3Uri("jar-out/")));
        assertEquals(WORD_COUNTS, counts("jar-out/"));
    }

    @Test
    void s3DistCpCopiesFromFlocisS3IntoTheClustersHdfsAndBack() {
        startCluster("[]");

        assertEquals("COMPLETED", runStep("command-runner.jar", "s3-dist-cp",
                "--src", s3Uri("in/"), "--dest", "hdfs:///input/"));
        assertEquals("COMPLETED", runStep("command-runner.jar", "s3-dist-cp",
                "--src", "hdfs:///input/", "--dest", s3Uri("copied/")));
        assertEquals(WORDS,
                s3.getObjectAsBytes(request -> request.bucket(bucket).key("copied/words.txt")).asUtf8String());
    }

    @Test
    void aSparkStepKeepsAHiveTableAndAStreamingQuerysCheckpointsInTheClustersHdfsWhichListsFromItsRoot() {
        put("side/stream.py", """
                import sys
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.enableHiveSupport().getOrCreate()
                # Hive, which Spark writes the table through, looks up the HDFS encryption zone of its folder.
                spark.sql("create table words (w string) stored as textfile location 'hdfs:///hive-format/words'")
                spark.sql("insert into words values ('a'), ('b')")
                spark.table("words").write.text("/stream/in")
                query = spark.readStream.text("/stream/in").writeStream.format("parquet") \\
                    .option("checkpointLocation", "hdfs:///stream/checkpoint").option("path", "hdfs:///stream/out") \\
                    .trigger(availableNow=True).start()
                query.awaitTermination()
                rows = sorted(row.value for row in spark.read.parquet("/stream/out").collect())
                spark.createDataFrame([(" ".join(rows),)], ["value"]).coalesce(1).write.text(sys.argv[1])
                """);
        startCluster("[]");

        // The checkpoint and the sink are hdfs:// paths without a host, as the Management Guide's
        // "hdfs:///path-to-data", which Hadoop's FileContext, behind Spark's default checkpoint manager, refuses.
        assertEquals("COMPLETED", runStep("command-runner.jar", "spark-submit",
                s3Uri("side/stream.py"), s3Uri("stream-out/")));
        assertEquals("a b\n", partFiles("stream-out/"));
        assertEquals("COMPLETED", runStep("command-runner.jar", "hadoop", "fs", "-test", "-e",
                "/stream/checkpoint/offsets/0"));
        assertEquals("COMPLETED", runStep("command-runner.jar", "hadoop", "fs", "-ls", "/"));
    }

    @Test
    void aSparkStepRunsOnTheClustersYarnInEitherDeployMode() {
        put("side/where.py", """
                import socket
                import sys
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.getOrCreate()
                sc = spark.sparkContext
                executors = sc.parallelize(range(4), 4).map(lambda _: socket.gethostname()).distinct().collect()
                where = " ".join([sc.master, sc.getConf().get("spark.submit.deployMode"),
                                  str(socket.gethostname() in executors)])
                print("driver: " + where, flush=True)
                spark.createDataFrame([(where,)], ["value"]).coalesce(1).write.text(sys.argv[1])
                """);
        startCluster("[]", s3Uri("logs/"));

        // Its driver in the step's container, its executors on the primary node.
        assertEquals("COMPLETED", runStep("command-runner.jar", "spark-submit",
                s3Uri("side/where.py"), s3Uri("client/")));
        assertEquals("yarn client False\n", partFiles("client/"));
        // Its driver on the primary node too, whose output is in its application's container logs, where a user
        // reads it, the step's own holding only the client's.
        assertEquals("COMPLETED", runStep("command-runner.jar", "spark-submit", "--deploy-mode", "cluster",
                s3Uri("side/where.py"), s3Uri("cluster/")));
        assertEquals("yarn cluster True\n", partFiles("cluster/"));
        List<String> driverLogs = containerStdoutsHolding("driver: yarn cluster True");
        assertEquals(1, driverLogs.size(), () -> "container stdouts with the driver's line: " + driverLogs);
        String containers = "logs/" + clusterId + "/containers/";
        assertTrue(driverLogs.get(0).matches(containers + "application_\\d+_\\d+/container_\\w+/stdout\\.gz"),
                driverLogs.get(0));
    }

    @Test
    void aClustersHdfsWhoseDataNodeExitsStartsAgainOnItsDataForTheNextStep() {
        startCluster("[]");
        assertEquals("COMPLETED", runStep("command-runner.jar", "s3-dist-cp",
                "--src", s3Uri("in/"), "--dest", "hdfs:///kept/"));
        String hdfs = ContainerStorageHelper.dockerName(config, "emr-" + clusterId + "-hdfs");

        // The DataNode exits, as one the kernel stops for memory does, and its container ends with it.
        ContainerExec.run(lifecycle.getDockerClient(), hdfs,
                new String[]{"pkill", "-f", "org.apache.hadoop.hdfs.server.datanode.DataNode"}, 10);
        await("the HDFS container of " + clusterId + " to stop").atMost(Duration.ofMinutes(1))
                .pollInterval(Duration.ofMillis(200))
                .until(() -> lifecycle.probeContainer(hdfs) == ContainerLiveness.NOT_RUNNING);

        // The next step starts it again on its volume, once the NameNode has left safe mode, with the file there.
        assertEquals("COMPLETED", runStep("command-runner.jar", "s3-dist-cp",
                "--src", "hdfs:///kept/", "--dest", s3Uri("kept/")));
        assertEquals(WORDS,
                s3.getObjectAsBytes(request -> request.bucket(bucket).key("kept/words.txt")).asUtf8String());
    }

    @Test
    void aClusterWhoseSecurityConfigurationEncryptsItsLocalDisksCarriesItsHdfsBlocksEncryptedWithAes() {
        String securityConfiguration = "docker-runner-local-disk-" + System.nanoTime();
        emr("CreateSecurityConfiguration", JSON.createObjectNode().put("Name", securityConfiguration)
                .put("SecurityConfiguration", """
                    {"EncryptionConfiguration": {"EnableInTransitEncryption": false, "EnableAtRestEncryption": true,
                      "AtRestEncryptionConfiguration": {"LocalDiskEncryptionConfiguration": {
                        "EncryptionKeyProviderType": "AwsKms",
                        "AwsKmsKey": "arn:aws:kms:us-east-1:000000000000:key/disks"}}}}""").toString())
                .then().statusCode(200);
        cleanup.register(() -> emr("DeleteSecurityConfiguration", "{\"Name\":\"" + securityConfiguration + "\"}"));
        startCluster("[]", null, "", securityConfiguration);

        // A step's copies into the cluster's HDFS and back out go through its DataNode, which asks for encryption.
        assertEquals("COMPLETED", runStep("command-runner.jar", "s3-dist-cp",
                "--src", s3Uri("in/"), "--dest", "hdfs:///encrypted/"));
        assertEquals("COMPLETED", runStep("command-runner.jar", "s3-dist-cp",
                "--src", "hdfs:///encrypted/", "--dest", s3Uri("encrypted/")));
        assertEquals(WORDS,
                s3.getObjectAsBytes(request -> request.bucket(bucket).key("encrypted/words.txt")).asUtf8String());
        // A Hadoop client logging its handshake with the DataNode.
        String saslLogged = "printf '%s\\n' 'log4j.rootLogger=WARN,console'"
                + " 'log4j.appender.console=org.apache.log4j.ConsoleAppender'"
                + " 'log4j.appender.console.layout=org.apache.log4j.PatternLayout'"
                + " 'log4j.logger.org.apache.hadoop.hdfs.protocol.datatransfer.sasl=DEBUG'"
                + " > /tmp/floci-sasl-log4j.properties"
                + " && HADOOP_CLIENT_OPTS=-Dlog4j.configuration=file:/tmp/floci-sasl-log4j.properties";
        // A step's own client, with the step's configuration, reads the block encrypted with AES, and fails otherwise.
        assertEquals("COMPLETED", runStep("command-runner.jar", "bash", "-c", saslLogged
                + " hadoop fs -cat hdfs:///encrypted/words.txt 2>&1"
                + " | grep -q 'Client using cipher suite AES/CTR/NoPadding'"));
        // So does a client on the node, with the node's configuration.
        String hdfs = ContainerStorageHelper.dockerName(config, "emr-" + clusterId + "-hdfs");
        ContainerExec.Result read = ContainerExec.runMerged(lifecycle.getDockerClient(), hdfs,
                new String[]{"bash", "-c", saslLogged + " hdfs dfs -cat hdfs:///encrypted/words.txt"}, 120);
        assertEquals(0, read.exitCode(), read.summary());
        assertTrue(read.stdout().contains("Client using cipher suite AES/CTR/NoPadding"), read.stdout());
        assertTrue(read.stdout().contains("a b a") && read.stdout().contains("c b a"), read.stdout());
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void aClusterWhoseInTransitEncryptionServesItsShuffleAndWebInterfacesOverTlsWithItsPemCertificates() {
        String securityConfiguration = inTransitSecurityConfiguration();
        startCluster("[]", null, ",{\"Name\":\"core\",\"InstanceRole\":\"CORE\",\"InstanceType\":\"m5.xlarge\","
                + "\"InstanceCount\":1}", securityConfiguration,
                "[{\"Name\":\"Hadoop\"},{\"Name\":\"Hive\"},{\"Name\":\"Spark\"},{\"Name\":\"Tez\"}]");

        // Its reducer, on the core node, fetches the mapper's output from the node's NodeManager, which serves it only
        // over TLS.
        assertEquals("COMPLETED", runSingleTaskStreamingStep("command-runner.jar",
                "-files", side("mapper.py", "reducer.py"), "-mapper", "python3 mapper.py",
                "-reducer", "python3 reducer.py", "-input", s3Uri("in/"), "-output", s3Uri("shuffled/")));
        assertEquals(WORD_COUNTS, counts("shuffled/"));
        // With the certificate of the zip file, valid for the node's name.
        String core = ContainerStorageHelper.dockerName(config, "emr-" + clusterId + "-node-1-1");
        ContainerExec.Result handshake = trustingCertificate(core, "openssl s_client -connect \"$(hostname):13562\""
                + " -CAfile " + CERTIFICATE_FILE + " -verify_return_error -verify_hostname \"$(hostname)\""
                + " < /dev/null");
        assertEquals(0, handshake.exitCode(), handshake.summary());
        assertTrue(handshake.stdout().contains("Verify return code: 0 (ok)"), handshake.stdout());
        // Its DataNode, and the primary node's NameNode, serve their web interfaces over TLS with it as well, valid
        // for their names, and over HTTP beside.
        ContainerExec.Result web = answerTrustingCertificate(core, "https://$FLOCI_HDFS_HOST:9871/jmx",
                "https://$(hostname):9865/jmx", "http://$FLOCI_HDFS_HOST:9870/jmx", "http://$(hostname):9864/jmx");
        assertEquals(0, web.exitCode(), web.summary());
        // Its emr-7.5.0's ResourceManager, timeline server and JobHistory server on the primary node, and the node's
        // NodeManager, serve theirs over TLS alone, the first two on their HTTP ports; the cluster got ready and ran
        // its job reading them so.
        ContainerExec.Result yarnWeb = answerTrustingCertificate(core,
                "https://$FLOCI_HDFS_HOST:8088/ws/v1/cluster/info", "https://$FLOCI_HDFS_HOST:8188/ws/v1/timeline",
                "https://$FLOCI_HDFS_HOST:19890/ws/v1/history/info", "https://$(hostname):8044/ws/v1/node/info");
        assertEquals(0, yarnWeb.exitCode(), yarnWeb.summary());
        // Its ResourceManager's HTTP is closed.
        ContainerExec.Result http = trustingCertificate(core,
                "! curl -s -m 20 -o /dev/null \"http://$FLOCI_HDFS_HOST:8088/ws/v1/cluster/info\"");
        assertEquals(0, http.exitCode(), http.summary());
        // Its Spark History Server serves TLS on its own port, and its HTTP one sends a browser there.
        ContainerExec.Result sparkHistory = answerTrustingCertificate(core,
                "https://$FLOCI_HDFS_HOST:18480/api/v1/version");
        assertEquals(0, sparkHistory.exitCode(), sparkHistory.summary());
        ContainerExec.Result redirect = trustingCertificate(core, "[ \"$(curl -s -m 20 -o /dev/null"
                + " -w '%{http_code} %{redirect_url}' \"http://$FLOCI_HDFS_HOST:18080/\")\""
                + " = \"302 https://$FLOCI_HDFS_HOST:18480/\" ]");
        assertEquals(0, redirect.exitCode(), redirect.summary());
        // Its Tez UI serves TLS alone on its port.
        ContainerExec.Result tezUi = answerTrustingCertificate(core, "https://$FLOCI_HDFS_HOST:8080/tez-ui/");
        assertEquals(0, tezUi.exitCode(), tezUi.summary());
        ContainerExec.Result tezUiHttp = trustingCertificate(core,
                "! curl -s -m 20 -o /dev/null \"http://$FLOCI_HDFS_HOST:8080/tez-ui/\"");
        assertEquals(0, tezUiHttp.exitCode(), tezUiHttp.summary());
        // A step, which on EMR runs on the primary node, finds the trust store as the Release Guide's commands for a
        // HiveServer2 client there read it out of /etc/hadoop/conf/ssl-server.xml, and its Hadoop takes the files.
        assertEquals("COMPLETED", runStep("command-runner.jar", "bash", "-c", TRUST_STORE_FROM_SSL_SERVER
                + " && keytool -list -keystore \"$TRUSTSTORE_PATH\" -storepass \"$TRUSTSTORE_PASSWORD\""
                + " | grep -q trustedCertEntry && [ -f \"$HADOOP_CONF_DIR/ssl-client.xml\" ]"));
        // A Hive query's Tez application master, on the core node, logs its DAG to the timeline server over TLS,
        // trusting the certificates as the node's Hadoop configuration says. Its second query's reducer fetches its
        // input from Tez's own shuffle handler on the node over HTTP, as on EMR, beside MapReduce's TLS one; local
        // fetches turned off, it goes through the handler on one node too.
        assertEquals("COMPLETED", runStep("command-runner.jar", "hive", "--hiveconf",
                "tez.runtime.optimize.local.fetch=false", "-e", "CREATE TABLE tls_rows AS SELECT 1 AS x;"
                        + " CREATE TABLE tls_counts AS SELECT x, count(*) AS n FROM tls_rows GROUP BY x"));
        ContainerExec.Result dags = trustingCertificate(core,
                CURL_TRUSTING_CERTIFICATE + "\"https://$FLOCI_HDFS_HOST:8188/ws/v1/timeline/TEZ_DAG_ID\"");
        assertEquals(0, dags.exitCode(), dags.summary());
        assertTrue(dags.stdout().contains("\"entitytype\":\"TEZ_DAG_ID\""), dags.stdout());
        // That step's Hive kept its tables in the cluster's metastore, which serves TLS with it too from emr-7.3.0,
        // valid for the primary node's name, and a Spark SQL step reads one back through it, as Spark's defaults from
        // emr-7.4.0 have it trust the metastore's certificate.
        ContainerExec.Result metastore = trustingCertificate(core, "openssl s_client -connect"
                + " \"$FLOCI_HDFS_HOST:9083\" -CAfile " + CERTIFICATE_FILE + " -verify_return_error"
                + " -verify_hostname \"$FLOCI_HDFS_HOST\" < /dev/null");
        assertEquals(0, metastore.exitCode(), metastore.summary());
        assertTrue(metastore.stdout().contains("Verify return code: 0 (ok)"), metastore.stdout());
        assertEquals("COMPLETED", runStep("command-runner.jar", "bash", "-c",
                "spark-sql -S -e 'SELECT x * 10 + n FROM tls_counts' | grep -qx 11"));
        // Its HiveServer2, started as the cluster got ready, serves TLS with the zip file's certificate, valid for the
        // primary node's name, and a step connects to it there with the Release Guide's JDBC URL, the trust store and
        // its password read out of ssl-server.xml. Its web interface serves TLS too, from emr-7.3.0.
        ContainerExec.Result hiveServer = trustingCertificate(core, "openssl s_client -connect"
                + " \"$FLOCI_HDFS_HOST:10000\" -CAfile " + CERTIFICATE_FILE + " -verify_return_error"
                + " -verify_hostname \"$FLOCI_HDFS_HOST\" < /dev/null");
        assertEquals(0, hiveServer.exitCode(), hiveServer.summary());
        assertTrue(hiveServer.stdout().contains("Verify return code: 0 (ok)"), hiveServer.stdout());
        String primary = emr("DescribeCluster", "{\"ClusterId\": \"" + clusterId + "\"}").then().statusCode(200)
                .extract().jsonPath().getString("Cluster.MasterPublicDnsName");
        assertEquals("COMPLETED", runStep("command-runner.jar", "bash", "-c", TRUST_STORE_FROM_SSL_SERVER
                + " && beeline -n hadoop -u \"jdbc:hive2://" + primary + ":10000/default;ssl=true;"
                + "sslTrustStore=$TRUSTSTORE_PATH;trustStorePassword=$TRUSTSTORE_PASSWORD\" --silent=true"
                + " --outputformat=csv2 -e 'SELECT 41 + 1' | grep -qx 42"));
        ContainerExec.Result hiveWeb = answerTrustingCertificate(core, "https://$FLOCI_HDFS_HOST:10002/jmx");
        assertEquals(0, hiveWeb.exitCode(), hiveWeb.summary());
    }

    @Test
    void aClusterWhoseSecurityConfigurationEncryptsInTransitRunsItsSparkStepsWithAesEncryptedRpc() {
        String securityConfiguration = inTransitSecurityConfiguration();
        put("side/rpc.py", """
                import sys
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.getOrCreate()
                sc = spark.sparkContext
                keys = sc.parallelize(range(1000), 4).map(lambda x: (x % 7, 1)).reduceByKey(lambda a, b: a + b).count()
                conf = sc.getConf()
                where = " ".join([sc.master, conf.get("spark.authenticate"), conf.get("spark.network.crypto.enabled"),
                                  str(keys)])
                spark.createDataFrame([(where,)], ["value"]).coalesce(1).write.text(sys.argv[1])
                """);
        startCluster("[]", null, "", securityConfiguration);

        // Its driver, in the step's container, authenticates its executors, on the primary node, with Spark's AES-based
        // protocol, which logs each one it lets in, and the step fails without one.
        String logged = "printf '%s\\n' 'rootLogger.level = warn' 'rootLogger.appenderRef.stdout.ref = console'"
                + " 'appender.console.type = Console' 'appender.console.name = console'"
                + " 'appender.console.layout.type = PatternLayout' 'appender.console.layout.pattern = %p %c{1}: %m%n'"
                + " 'logger.crypto.name = org.apache.spark.network.crypto' 'logger.crypto.level = debug'"
                + " > /tmp/floci-rpc-log4j2.properties"
                + " && spark-submit --driver-java-options"
                + " -Dlog4j.configurationFile=file:/tmp/floci-rpc-log4j2.properties "
                + s3Uri("side/rpc.py") + " " + s3Uri("rpc/") + " > /tmp/floci-rpc.log 2>&1;"
                + " grep -q 'AuthRpcHandler: Authorization successful' /tmp/floci-rpc.log";
        assertEquals("COMPLETED", runStep("command-runner.jar", "bash", "-c", logged));
        assertEquals("yarn true true 7\n", partFiles("rpc/"));
    }

    @Test
    void aClustersSparkEnvExportReachesItsSparkStepsDriver() {
        put("side/env.py", """
                import os, sys
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.getOrCreate()
                value = os.environ.get("FLOCI_PROBE", "unset")
                spark.createDataFrame([(value,)], ["value"]).coalesce(1).write.text(sys.argv[1])
                """);
        startCluster("""
                [{"Classification": "spark-env", "Configurations": [
                  {"Classification": "export", "Properties": {"FLOCI_PROBE": "from spark-env"}}]}]
                """);

        assertEquals("COMPLETED", runStep("command-runner.jar", "spark-submit",
                s3Uri("side/env.py"), s3Uri("env-out/")));
        assertEquals("from spark-env\n", partFiles("env-out/"));
    }

    @Test
    void aSparkStepOnTheGlueCatalogWritesAndReadsBackAPartitionedTableInFlocisGlue() {
        String database = bucket.replace('-', '_');
        put("side/glue.py", """
                import sys
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.enableHiveSupport().getOrCreate()
                database, warehouse, out = sys.argv[1:4]
                spark.sql(f"create database {database} location '{warehouse}'")
                spark.sql(f"create table {database}.words (word string, n int, d string) using parquet"
                          f" partitioned by (d) location '{warehouse}words/'")
                spark.sql(f"insert into {database}.words values ('a', 1, 'one'), ('b', 2, 'two'), ('c', 3, 'two')")
                rows = spark.sql(f"select d, count(*) from {database}.words group by d order by d").collect()
                spark.createDataFrame([(" ".join(f"{d}={n}" for d, n in rows),)], ["value"]) \\
                    .coalesce(1).write.text(out)
                """);
        GlueClient glue = AwsTestClients.create(GlueClient.builder(), "000000000000", Region.US_EAST_1);
        cleanup.register(glue::close);
        cleanup.register(() -> glue.deleteDatabase(request -> request.name(database)));
        // The Management Guide's setting for a cluster's Spark on the Glue Data Catalog.
        startCluster("""
                [{"Classification": "spark-hive-site", "Properties": {"hive.metastore.client.factory.class":
                  "com.amazonaws.glue.catalog.metastore.AWSGlueDataCatalogHiveClientFactory"}}]
                """);

        assertEquals("COMPLETED", runStep("command-runner.jar", "spark-submit",
                s3Uri("side/glue.py"), database, s3Uri("warehouse/"), s3Uri("glue-out/")));
        // Each row once, though the Glue client reads a table's partitions in five segments.
        assertEquals("one=1 two=2\n", partFiles("glue-out/"));
        // Floci's Glue holds the partitions, so the step's Spark used the Glue catalog, not a metastore of its own.
        assertEquals(List.of("one", "two"),
                glue.getPartitions(request -> request.databaseName(database).tableName("words")).partitions().stream()
                        .map(partition -> partition.values().get(0)).sorted().toList());
    }

    @Test
    void anEmrServerlessRunsPythonIsTheOneInTheArchiveItsSparkArchivesUnpack() throws IOException {
        put("side/job.py", """
                import os, sys
                import floci_probe
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.getOrCreate()
                folder = os.path.basename(os.path.dirname(os.path.dirname(floci_probe.__file__)))
                spark.createDataFrame([(floci_probe.VALUE + " " + folder,)], ["value"]) \\
                    .coalesce(1).write.text(sys.argv[1])
                """);
        s3.putObject(request -> request.bucket(bucket).key("envs/pyspark_venv.tar.gz"),
                RequestBody.fromBytes(environmentArchive()));
        String applicationId = createSparkApplication(REGION, "emr-7.5.0");
        cleanup.register(() -> deleteApplication(REGION, applicationId));
        // The user guide's recipe for a virtual environment: the archive, and the driver's and executors' Python in it.
        String python = "./environment/bin/python";
        ObjectNode run = JSON.createObjectNode().put("clientToken", UUID.randomUUID().toString())
                .put("executionRoleArn", "arn:aws:iam::000000000000:role/emr-serverless-job");
        ObjectNode sparkSubmit = run.putObject("jobDriver").putObject("sparkSubmit")
                .put("entryPoint", s3Uri("side/job.py"))
                .put("sparkSubmitParameters", "--conf spark.archives=" + s3Uri("envs/pyspark_venv.tar.gz#environment")
                        + " --conf spark.emr-serverless.driverEnv.PYSPARK_DRIVER_PYTHON=" + python
                        + " --conf spark.emr-serverless.driverEnv.PYSPARK_PYTHON=" + python
                        + " --conf spark.executorEnv.PYSPARK_PYTHON=" + python);
        sparkSubmit.putArray("entryPointArguments").add(s3Uri("venv-out/"));
        String jobRunId = startJobRun(REGION, applicationId, run.toString());

        Response ended = awaitJobRun(REGION, applicationId, jobRunId);

        assertEquals("SUCCESS", ended.jsonPath().getString("jobRun.state"));
        assertEquals("from the archive environment\n", partFiles("venv-out/"));
    }

    @Test
    void anEmrServerlessRunsExecutorsRunInContainersOfTheirOwnThatGoWithIt() {
        put("side/hosts.py", """
                import socket, sys, time
                from pyspark.sql import SparkSession
                spark = SparkSession.builder.getOrCreate()
                hosts = spark.sparkContext.parallelize(range(24), 24) \\
                    .map(lambda i: (time.sleep(0.5), socket.gethostname())[1]).distinct().collect()
                where = "with the driver" if socket.gethostname() in hosts else "apart from the driver"
                spark.createDataFrame([("%d executors, %s" % (len(hosts), where),)], ["value"]) \\
                    .coalesce(1).write.text(sys.argv[1])
                """);
        String applicationId = createSparkApplication(REGION, "emr-7.5.0");
        cleanup.register(() -> deleteApplication(REGION, applicationId));
        ObjectNode run = JSON.createObjectNode().put("clientToken", UUID.randomUUID().toString())
                .put("executionRoleArn", "arn:aws:iam::000000000000:role/emr-serverless-job");
        ObjectNode sparkSubmit = run.putObject("jobDriver").putObject("sparkSubmit")
                .put("entryPoint", s3Uri("side/hosts.py"))
                .put("sparkSubmitParameters", "--conf spark.executor.cores=2 --conf spark.executor.memory=1g");
        sparkSubmit.putArray("entryPointArguments").add(s3Uri("hosts-out/"));
        String jobRunId = startJobRun(REGION, applicationId, run.toString());

        Response ended = awaitJobRun(REGION, applicationId, jobRunId);

        assertEquals("SUCCESS", ended.jsonPath().getString("jobRun.state"));
        // Each executor has a worker of its own, as on EMR Serverless, up to the profile's two.
        assertEquals("2 executors, apart from the driver\n", partFiles("hosts-out/"));
        await().atMost(Duration.ofSeconds(30)).until(() -> lifecycle.getDockerClient().listContainersCmd()
                .withShowAll(true).withLabelFilter(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, jobRunId))
                .exec().isEmpty());
    }

    /**
     * A stand-in for the guide's packed virtual environment that needs no package index: its {@code bin/python}
     * runs the image's Python with the archive's own {@code lib} on the path, where the module the job imports is.
     */
    private static byte[] environmentArchive() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(new GzipCompressorOutputStream(out))) {
            RetryingTarCopier.putEntry(tar, "bin/python", """
                    #!/bin/sh
                    here="$(cd "$(dirname "$0")/.." && pwd)"
                    PYTHONPATH="$here/lib${PYTHONPATH:+:$PYTHONPATH}" exec /usr/bin/python3 "$@"
                    """.getBytes(StandardCharsets.UTF_8), 0755);
            RetryingTarCopier.putEntry(tar, "lib/floci_probe.py",
                    "VALUE = \"from the archive\"\n".getBytes(StandardCharsets.UTF_8), 0644);
        }
        return out.toByteArray();
    }

    /** A one-primary cluster of the cached release, with {@code configurations} as its Configurations. */
    private void startCluster(String configurations) {
        startCluster(configurations, null);
    }

    /** The same, its logs under {@code logUri} when that is not null, as the cluster's {@code LogUri}. */
    private void startCluster(String configurations, String logUri) {
        startCluster(configurations, logUri, "");
    }

    /** The same, with the instance groups {@code moreGroups}, each led by a comma, after its primary node's. */
    private void startCluster(String configurations, String logUri, String moreGroups) {
        startCluster(configurations, logUri, moreGroups, null);
    }

    /** The same, with {@code securityConfiguration} as its SecurityConfiguration when that is not null. */
    private void startCluster(String configurations, String logUri, String moreGroups, String securityConfiguration) {
        startCluster(configurations, logUri, moreGroups, securityConfiguration,
                "[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"}]");
    }

    /** The same, running {@code applications}, the cluster's Applications, in place of Hadoop and Spark. */
    private void startCluster(String configurations, String logUri, String moreGroups, String securityConfiguration,
                              String applications) {
        clusterId = emr("RunJobFlow", "{\"Name\":\"docker-runner\",\"ReleaseLabel\":\"emr-7.5.0\","
                + (logUri == null ? "" : "\"LogUri\":\"" + logUri + "\",")
                + (securityConfiguration == null ? ""
                        : "\"SecurityConfiguration\":\"" + securityConfiguration + "\",")
                + "\"Applications\":" + applications + ","
                + "\"Configurations\":" + configurations + ","
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":[{\"Name\":\"primary\","
                + "\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1}" + moreGroups + "]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        cleanup.register(() -> terminateClusterAndAwaitCleanup(clusterId, emrService));
    }

    // Runs command with bash in container, the zip file's certificate written to CERTIFICATE_FILE first, its output
    // merged, two minutes given.
    private ContainerExec.Result trustingCertificate(String container, String command) {
        return ContainerExec.runMerged(lifecycle.getDockerClient(), container, new String[]{"bash", "-c",
                "printf '%s' \"$1\" > " + CERTIFICATE_FILE + " && " + command, "_",
                EmrCertificateFixtures.CERTIFICATE.certificatePem()}, 120);
    }

    // Fetches each of urls from container, trusting the zip file's certificate, the command failing at the first one
    // that does not answer.
    private ContainerExec.Result answerTrustingCertificate(String container, String... urls) {
        String quoted = Arrays.stream(urls).map(url -> "\"" + url + "\"").collect(Collectors.joining(" "));
        return trustingCertificate(container, "for url in " + quoted + "; do " + CURL_TRUSTING_CERTIFICATE
                + "\"$url\" > /dev/null || exit; done");
    }

    /**
     * A security configuration of in-transit encryption with EmrCertificateFixtures' PEM certificates, in a zip file in
     * the test's bucket, by its name.
     */
    private String inTransitSecurityConfiguration() {
        String name = "docker-runner-in-transit-" + System.nanoTime();
        s3.putObject(request -> request.bucket(bucket).key("certificates/certs.zip"),
                RequestBody.fromBytes(EmrCertificateFixtures.certificatesZip()));
        emr("CreateSecurityConfiguration", JSON.createObjectNode().put("Name", name)
                .put("SecurityConfiguration", """
                    {"EncryptionConfiguration": {"EnableInTransitEncryption": true, "EnableAtRestEncryption": false,
                      "InTransitEncryptionConfiguration": {"TLSCertificateConfiguration": {
                        "CertificateProviderType": "PEM", "S3Object": "%s"}}}}"""
                        .formatted(s3Uri("certificates/certs.zip"))).toString()).then().statusCode(200);
        cleanup.register(() -> emr("DeleteSecurityConfiguration", "{\"Name\":\"" + name + "\"}"));
        return name;
    }

    /** Runs a tiny streaming fixture with one mapper and one reducer. */
    private String runSingleTaskStreamingStep(String jar, String... args) {
        List<String> streamingArgs = new ArrayList<>();
        if ("command-runner.jar".equals(jar)) {
            streamingArgs.add("hadoop-streaming");
        }
        streamingArgs.addAll(List.of("-D", "mapreduce.job.maps=1", "-D", "mapreduce.job.reduces=1"));
        streamingArgs.addAll(List.of(args));
        return runStep(jar, streamingArgs.toArray(String[]::new));
    }

    /** Adds one step to the cluster and returns the state it ended in. */
    private String runStep(String jar, String... args) {
        String stepId = EmrRequests.addStep(clusterId, jar, jar, args);
        return awaitStep(clusterId, stepId).jsonPath().getString("Step.Status.State");
    }

    private void put(String key, String text) {
        s3.putObject(request -> request.bucket(bucket).key(key), RequestBody.fromString(text));
    }

    private String s3Uri(String key) {
        return "s3://" + bucket + "/" + key;
    }

    private String side(String... names) {
        return Stream.of(names).map(name -> s3Uri("side/" + name)).collect(Collectors.joining(","));
    }

    /** The word counts a streaming job wrote, one {@code word<TAB>count} line each, over all its part files. */
    private Map<String, Integer> counts(String prefix) {
        Map<String, Integer> counts = new TreeMap<>();
        for (String line : partFiles(prefix).split("\n")) {
            if (!line.isBlank()) {
                String[] fields = line.split("\t");
                counts.merge(fields[0], Integer.parseInt(fields[1].trim()), Integer::sum);
            }
        }
        return counts;
    }

    /** The keys of the cluster's container {@code stdout} logs under {@code logs/} that hold {@code line}. */
    private List<String> containerStdoutsHolding(String line) {
        String prefix = "logs/" + clusterId + "/containers/";
        return s3.listObjectsV2Paginator(request -> request.bucket(bucket).prefix(prefix)).contents().stream()
                .map(S3Object::key)
                .filter(key -> key.endsWith("/stdout.gz"))
                .filter(key -> S3TestClients.gunzipped(s3, bucket, key).contains(line))
                .toList();
    }

    private String partFiles(String prefix) {
        return S3TestClients.partFiles(s3, bucket, prefix);
    }
}
