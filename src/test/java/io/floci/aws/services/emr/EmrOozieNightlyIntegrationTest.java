package io.floci.aws.services.emr;

import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EmrRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EmrRequests.awaitStep;
import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Oozie on an EMR cluster through Floci's Docker runner for real, with {@code floci.services.emr.oozie.enabled} and
 * {@code floci.services.emr.hue.enabled} on: an emr-7.5.0 cluster whose {@code Applications} name Hadoop, Spark, Oozie
 * and Hue has its image take Apache Bigtop's Oozie, converted in a container of the release's image, and starts
 * Oozie's server as it becomes ready. A client outside the cluster submits a workflow through Floci on the cluster's
 * own host, naming the cluster's HDFS and YARN by the primary instance's private DNS name, as on EMR: its shell action
 * runs on the cluster's YARN and hands its output to the workflow, and its Spark action runs SparkPi in cluster mode on
 * the cluster's YARN from the sharelib Floci put in HDFS, with the cluster's Spark. A step reaches the server at the
 * primary node's name, whose network it shares, and the job browser of the cluster's Hue lists the workflow.
 *
 * <p>A nightly check: the release's Spark and Hive images, Bigtop's 1.2 GB of packages, Hue's image of about 600 MB,
 * the cluster's HDFS and YARN, and three YARN applications take minutes and gigabytes.
 */
@QuarkusTest
@TestProfile(EmrOozieNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster's image of up to twenty-five minutes with Bigtop's downloads and their conversion, its
// HDFS and YARN, the step putting the workflow in HDFS, the server's sharelib, the step reaching the server, and the
// workflow's actions, of five minutes, as the workflow has ended within a minute on the nightlies (2026-12-25), fifty
// minutes together, five for the step that reports YARN's applications where the workflow does not succeed, five for
// the cluster's Hue, and six more for the requests between them; the Nightly checks job's timeout counts the 66.
@Timeout(value = 66, unit = TimeUnit.MINUTES)
class EmrOozieNightlyIntegrationTest {

    /** Clusters run in containers, and run Floci's Oozie and Hue. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.emr.runner-mode", "docker",
                    "floci.services.emr.oozie.enabled", "true",
                    "floci.services.emr.hue.enabled", "true");
        }
    }

    // A workflow that has ended, as Oozie's job status names it.
    private static final Set<String> ENDED = Set.of("SUCCEEDED", "KILLED", "FAILED");
    // The workflow's application in HDFS, and the jar of its Spark action, both put there by a step.
    private static final String APPLICATION = "/user/hadoop/floci-oozie";
    private static final String SPARK_EXAMPLES = "/user/hadoop/floci-jars/spark-examples.jar";
    // How much of Oozie's log of a workflow that did not succeed its failure carries.
    private static final int DIAGNOSTIC_LOG = 20_000;
    // A shell action whose output the workflow takes, then SparkPi in cluster mode, sized for a node's 4 GB, which
    // the launcher, the driver and an executor share.
    private static final String WORKFLOW = """
            <workflow-app xmlns="uri:oozie:workflow:1.0" name="floci">
              <start to="shell"/>
              <action name="shell">
                <shell xmlns="uri:oozie:shell-action:1.0">
                  <resource-manager>${resourceManager}</resource-manager>
                  <name-node>${nameNode}</name-node>
                  <exec>echo</exec>
                  <argument>floci=ok</argument>
                  <capture-output/>
                </shell>
                <ok to="spark"/>
                <error to="fail"/>
              </action>
              <action name="spark">
                <spark xmlns="uri:oozie:spark-action:1.0">
                  <resource-manager>${resourceManager}</resource-manager>
                  <name-node>${nameNode}</name-node>
                  <configuration>
                    <property><name>oozie.launcher.memory.mb</name><value>1024</value></property>
                  </configuration>
                  <master>yarn</master>
                  <mode>cluster</mode>
                  <name>floci-pi</name>
                  <class>org.apache.spark.examples.SparkPi</class>
                  <jar>${nameNode}%s</jar>
                  <spark-opts>--driver-memory 512m --executor-memory 512m --num-executors 1</spark-opts>
                  <arg>10</arg>
                </spark>
                <ok to="end"/>
                <error to="fail"/>
              </action>
              <kill name="fail">
                <message>${wf:errorMessage(wf:lastErrorNode())}</message>
              </kill>
              <end name="end"/>
            </workflow-app>
            """.formatted(SPARK_EXAMPLES);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EmrService emrService;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aWorkflowsShellAndSparkActionsRunOnTheClustersYarnThroughTheClustersHost() throws Exception {
        // Enabled, the check needs Docker: without a daemon it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        String clusterId = emr("RunJobFlow", "{\"Name\":\"oozie\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"Applications\":[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Oozie\"},"
                + "{\"Name\":\"Hue\"}],"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":[{\"Name\":\"primary\","
                + "\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        cleanup.register(() -> terminateClusterAndAwaitCleanup(clusterId, emrService));
        String state = await("cluster " + clusterId + " to be WAITING").atMost(Duration.ofMinutes(25))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}").jsonPath()
                        .getString("Cluster.Status.State"), found -> found.equals("WAITING")
                        || found.startsWith("TERMINATED"));
        assertEquals("WAITING", state);
        // The workflow's application and its Spark action's jar, in the cluster's HDFS.
        String workflow = Base64.getEncoder().encodeToString(WORKFLOW.getBytes(StandardCharsets.UTF_8));
        String put = EmrRequests.addStep(clusterId, "workflow", "command-runner.jar", "bash", "-c",
                "set -e; hadoop fs -mkdir -p " + APPLICATION + " /user/hadoop/floci-jars; echo " + workflow
                        + " | base64 -d | hadoop fs -put -f - " + APPLICATION + "/workflow.xml; hadoop fs -put -f"
                        + " /usr/lib/spark/examples/jars/spark-examples.jar " + SPARK_EXAMPLES);
        assertEquals("COMPLETED", awaitStep(clusterId, put).jsonPath().getString("Step.Status.State"));
        String primary = emr("ListInstances", "{\"ClusterId\":\"" + clusterId + "\","
                + "\"InstanceGroupTypes\":[\"MASTER\"]}").then().statusCode(200).extract().jsonPath()
                .getString("Instances[0].PrivateDnsName");
        String host = clusterId.toLowerCase(Locale.ROOT) + "." + EmrOozie.HOST_LABEL + ".localhost:"
                + RestAssured.port;
        // The host answers with a 503 until the server does, once its sharelib is in HDFS.
        await("the Oozie server of " + clusterId + " to answer").atMost(Duration.ofMinutes(10))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> oozie(host).get("/oozie/v1/admin/status").statusCode(), status -> status != 503);
        assertEquals("NORMAL", oozie(host).get("/oozie/v1/admin/status").then().statusCode(200).extract()
                .jsonPath().getString("systemMode"));
        List<String> sharelibs = oozie(host).get("/oozie/v2/admin/list_sharelib").then().statusCode(200).extract()
                .jsonPath().getList("sharelib.name");
        assertTrue(sharelibs.containsAll(List.of("oozie", "spark", "distcp", "mapreduce-streaming")),
                sharelibs.toString());
        // A step reaches the server at the primary node's name, as the server shares that node's network.
        String reached = EmrRequests.addStep(clusterId, "status", "command-runner.jar", "bash", "-c",
                "curl -sf -m 30 http://" + primary + ":11000/oozie/v1/admin/status | grep -q NORMAL");
        assertEquals("COMPLETED", awaitStep(clusterId, reached).jsonPath().getString("Step.Status.State"));

        String jobId = oozie(host).contentType("application/xml;charset=UTF-8").body("""
                <configuration>
                  <property><name>user.name</name><value>hadoop</value></property>
                  <property><name>oozie.wf.application.path</name><value>${nameNode}%s</value></property>
                  <property><name>nameNode</name><value>hdfs://%s:8020</value></property>
                  <property><name>resourceManager</name><value>%s:8032</value></property>
                  <property><name>oozie.use.system.libpath</name><value>true</value></property>
                </configuration>""".formatted(APPLICATION, primary, primary))
                .post("/oozie/v1/jobs?action=start").then().statusCode(201).extract().jsonPath().getString("id");
        String status;
        try {
            status = await("workflow " + jobId + " to end").atMost(Duration.ofMinutes(5))
                    .pollInterval(Duration.ofSeconds(5))
                    .until(() -> info(host, jobId).getString("status"), ENDED::contains);
        } catch (ConditionTimeoutException e) {
            throw new AssertionError(e.getMessage() + diagnostics(clusterId, host, jobId), e);
        }

        JsonPath info = info(host, jobId);
        if (!status.equals("SUCCEEDED")) {
            throw new AssertionError("workflow " + jobId + " ended " + status + diagnostics(clusterId, host, jobId));
        }
        assertEquals("OK", info.getString("actions.find { it.name == 'shell' }.status"), info.prettify());
        assertTrue(info.getString("actions.find { it.name == 'shell' }.data").contains("floci=ok"),
                info.prettify());
        // Its launcher a YARN application, whose spark-submit waits for SparkPi's own to end.
        assertEquals("OK", info.getString("actions.find { it.name == 'spark' }.status"), info.prettify());
        assertTrue(info.getString("actions.find { it.name == 'spark' }.externalId").startsWith("application_"),
                info.prettify());

        // Hue's Oozie editor: its job browser, signed in as its first user, Hue's superuser, lists the workflow from
        // the cluster's Oozie, which lets Hue act for that user, among those of the last week, as Hue's page asks.
        String hue = HueRequests.host(clusterId);
        HueRequests.awaitHue(hue, Duration.ofMinutes(5));
        JsonPath workflows = HueRequests.jobs(hue, HueRequests.signIn(hue, "floci", "Floci-Hue-Check-1"), "workflows",
                "[{\"time\":{\"time_value\":7,\"time_unit\":\"days\"}},"
                        + "{\"pagination\":{\"page\":1,\"offset\":1,\"limit\":100}}]");
        assertEquals("SUCCEEDED", workflows.getString("apps.find { it.id == '" + jobId + "' }.status"),
                workflows.prettify());
    }

    // What Oozie and the cluster's YARN know of a workflow that has not succeeded: its job's actions, Oozie's log of
    // it, and each YARN application with its diagnostics, which a step prints, as Floci's log carries a step's output.
    private static String diagnostics(String clusterId, String host, String jobId) {
        String log = oozie(host).get("/oozie/v2/job/" + jobId + "?show=log").asString();
        String step = EmrRequests.addStep(clusterId, "yarn", "command-runner.jar", "bash", "-c",
                "yarn application -list -appStates ALL; for app in $(yarn application -list -appStates ALL 2>/dev/null"
                        + " | awk '/^application_/ {print $1}'); do yarn application -status \"$app\"; done");
        return "\n" + info(host, jobId).prettify() + "\n--- Oozie's log of the job, its last "
                + Math.min(log.length(), DIAGNOSTIC_LOG) + " characters\n"
                + log.substring(Math.max(0, log.length() - DIAGNOSTIC_LOG)) + "\n--- YARN's applications: step " + step
                + ", " + awaitStep(clusterId, step).jsonPath().getString("Step.Status.State") + ", in Floci's log";
    }

    private static JsonPath info(String host, String jobId) {
        return oozie(host).get("/oozie/v1/job/" + jobId + "?show=info").then().statusCode(200).extract().jsonPath();
    }

    private static RequestSpecification oozie(String host) {
        return given().header("Host", host);
    }
}
