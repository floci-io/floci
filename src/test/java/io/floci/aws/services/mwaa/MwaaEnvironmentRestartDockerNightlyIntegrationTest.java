package io.floci.aws.services.mwaa;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentRuntime;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.services.mwaa.proxy.AirflowUser;
import io.floci.aws.services.mwaa.proxy.MwaaProxyManager;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssooidc.SsoOidcService;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LogsRequests;
import io.floci.aws.testutil.FreePorts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #5664: an MWAA environment comes back after Floci restarts with what its metadata database holds. Shutdown removes
 * the environment's containers and keeps their volumes; the startup restore starts new ones on them with the secrets
 * the database was set up with, so an Airflow variable set before, which Airflow stores encrypted with the
 * environment's Fernet key, still reads back, through the same webserver URL, and in a DAG's task. Stopping the web proxy and the
 * containers, as shutdown does, stands in for the shutdown, reloading the records from disk for what a restart reads
 * back, and the restore is what startup calls.
 *
 * <p>A Docker end-to-end check: it runs real Postgres and Airflow containers, which the shared test configuration
 * mocks, with the environment records on disk, which it keeps in memory.
 */
@QuarkusTest
@TestProfile(MwaaEnvironmentRestartDockerNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits, for each test: the Airflow images' pull, then the environment starting up to six times.
@Timeout(value = 10, unit = TimeUnit.MINUTES)
class MwaaEnvironmentRestartDockerNightlyIntegrationTest {

    /** Real Airflow environments, their records on disk. */
    public static final class Profile implements QuarkusTestProfile {
        // Its own directory, so the restore finds no environment records but this test's.
        private static final String DATA = "./target/test-data/mwaa-restart-" + UUID.randomUUID();
        /** The port Floci tells the containers it is at, so what runs in them can call it. */
        private static final int PORT = freePort();

        private static int freePort() {
            try {
                return FreePorts.anyInterfacePorts(1)[0];
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.mwaa.mock", "false",
                    "floci.storage.mode", "persistent",
                    "floci.storage.persistent-path", DATA,
                    "quarkus.http.test-port", String.valueOf(PORT),
                    "floci.port", String.valueOf(PORT),
                    "floci.base-url", "http://localhost:" + PORT);
        }
    }

    private static final String JSON = "application/json";
    private static final String VARIABLE = "restart_check";
    private static final Duration ENVIRONMENT_TIMEOUT = Duration.ofMinutes(4);
    private static final Duration DAG_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration METRICS_TIMEOUT = Duration.ofSeconds(150);
    private static final String DAG = "read_variable";
    private static final String ROLE = "mwaa-restart-check";
    /** Fails unless its task reads the variable the test set, and calls AWS as the environment's role. */
    private static final String DAG_FILE = """
            import datetime
            import os
            import subprocess

            import boto3
            from floci_check_plugin import GREETING
            try:
                from airflow.sdk import Variable, dag, task
            except ImportError:
                from airflow.decorators import dag, task
                from airflow.models import Variable


            @dag(schedule=None, start_date=datetime.datetime(2025, 1, 1), is_paused_upon_creation=False)
            def %s():
                @task
                def read():
                    assert Variable.get("%s") == "kept"
                    assert os.environ["AIRFLOW_HOME"] == "/usr/local/airflow"
                    assert __file__.startswith("/usr/local/airflow/dags/"), __file__
                    program = "/usr/local/airflow/plugins/bin/greet"
                    assert subprocess.check_output([program], text=True).strip() == GREETING
                    identity = boto3.client("sts").get_caller_identity()["Arn"]
                    assert identity.endswith(":assumed-role/%s/AmazonMWAA-airflow"), identity

                    print("read by the task")

                read()


            %s()
            """.formatted(DAG, VARIABLE, ROLE, DAG);

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    @Inject
    DockerClient dockerClient;

    @Inject
    MwaaService mwaaService;

    @Inject
    MwaaEnvironmentManager environmentManager;

    @Inject
    MwaaProxyManager proxyManager;

    @Inject
    StorageFactory storageFactory;

    @Inject
    SsoAdminService ssoAdmin;

    @Inject
    IdentityStoreService identityStore;

    @Inject
    SsoOidcService oidc;

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for the MWAA restart check");
    }

    /** The default version, and the latest Airflow 2, whose container runs other processes. */
    @ParameterizedTest
    @ValueSource(strings = {"3.3.1", "2.11.2"})
    void anEnvironmentKeepsItsMetadataAcrossARestart(String airflowVersion) throws Exception {
        String name = "restart-" + UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/" + name).then().statusCode(200);
        given().body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + name + "?versioning").then().statusCode(200);
        String pluginsVersion = given().contentType("application/zip").body(pluginsZip())
                .when().put("/" + name + "/plugins.zip")
                .then().statusCode(200).extract().header("x-amz-version-id");
        // The latest version is no archive, so Airflow only starts with the one the environment names.
        given().body("broken").when().put("/" + name + "/plugins.zip").then().statusCode(200);
        // Installed already, so pip only has to find that the default constraints allow it.
        given().body("apache-airflow-providers-amazon\n").when().put("/" + name + "/requirements.txt")
                .then().statusCode(200);
        given().body(DAG_FILE).when().put("/" + name + "/dags/" + DAG + ".py").then().statusCode(200);
        // Already there for the second version.
        given().formParam("Action", "CreateRole").formParam("RoleName", ROLE)
                .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[]}")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261223/us-east-1/iam/aws4_request")
                .when().post("/").then().statusCode(anyOf(equalTo(200), equalTo(409)));
        // The startup script can call AWS as the role too, and the environment only starts if it does.
        given().body("""
                python3 -c 'import boto3; print(boto3.client("sts").get_caller_identity()["Arn"])' \\
                    | grep ':assumed-role/%s/'
                """.formatted(ROLE)).when().put("/" + name + "/startup.sh").then().statusCode(200);
        // Airflow looks for new DAG files every 5 minutes by default, and Floci copies them in once it is up.
        String refreshOption = airflowVersion.startsWith("3.")
                ? "dag_processor.refresh_interval" : "scheduler.dag_dir_list_interval";
        given().contentType(JSON)
                .body("""
                        {"ExecutionRoleArn": "arn:aws:iam::000000000000:role/%s",
                         "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]},
                         "SourceBucketArn": "arn:aws:s3:::%s", "DagS3Path": "dags",
                         "RequirementsS3Path": "requirements.txt", "StartupScriptS3Path": "startup.sh",
                         "PluginsS3Path": "plugins.zip", "PluginsS3ObjectVersion": "%s",
                         "LoggingConfiguration": {
                             "DagProcessingLogs": {"Enabled": true, "LogLevel": "INFO"},
                             "SchedulerLogs": {"Enabled": true, "LogLevel": "INFO"},
                             "TaskLogs": {"Enabled": true, "LogLevel": "INFO"},
                             "WebserverLogs": {"Enabled": true, "LogLevel": "CRITICAL"},
                             "WorkerLogs": {"Enabled": false, "LogLevel": "INFO"}},
                         "AirflowVersion": "%s", "AirflowConfigurationOptions": {"%s": "10"}}
                        """.formatted(ROLE, name, pluginsVersion, airflowVersion, refreshOption))
                .when().put("/environments/" + name)
                .then().statusCode(200);
        try {
            String webserverUrl = awaitAvailable(name);
            CliResult set = cli(name, "variables set " + VARIABLE + " kept");
            assertEquals(200, set.status(), set.toString());

            Environment running = mwaaService.getEnvironment(name);
            String airflowContainer = running.getAirflowContainerId();
            // This Floci would otherwise bring the containers back itself while the test stops them.
            running.setStatus(EnvironmentStatus.UNAVAILABLE);
            proxyManager.stopProxy(mwaaService.environmentIdentity(running));
            environmentManager.stopContainers(running);
            // What a restart reads back: the records on disk, not the ones in memory.
            storageFactory.create("mwaa", "mwaa-environments.json",
                    new TypeReference<Map<String, Environment>>() {}).load();
            storageFactory.create("mwaa", "mwaa-environment-runtime.json",
                    new TypeReference<Map<String, EnvironmentRuntime>>() {}).load();
            assertNotSame(running, mwaaService.getEnvironment(name));
            mwaaService.restorePersistedRuntime().join();

            assertEquals(webserverUrl, awaitAvailable(name));
            assertNotEquals(airflowContainer, mwaaService.getEnvironment(name).getAirflowContainerId());
            CliResult get = cli(name, "variables get " + VARIABLE);
            assertEquals(200, get.status(), get.toString());
            assertTrue(get.stdout().contains("kept"), get.toString());
            assertEquals(0, environmentManager.lastRequirementsInstallExitCode(mwaaService.getEnvironment(name)));
            assertADagRuns(name, airflowVersion.startsWith("3."));
            assertLogsAreInCloudWatch(name, airflowVersion.startsWith("3."));
            assertMetricsAreInCloudWatch(name);
            assertInvokeRestApi(name, airflowVersion.startsWith("3."));
            assertACallerHasTheRolesTheyAreAllowed(name);
            assertTheDefaultConstraintsRefuseAnotherVersion(name);
        } finally {
            given().when().delete("/environments/" + name);
        }
    }

    /**
     * An environment moves to Airflow 3 and back with what its metadata database holds. The first move back fails, as
     * its startup script does, once the database is at the older version's schema, so it only comes back up from the
     * copy the update made.
     */
    @Test
    void anEnvironmentKeepsItsMetadataAcrossVersionChangesAndAFailedOne() throws Exception {
        String name = "update-" + UUID.randomUUID().toString().substring(0, 8);
        given().when().put("/" + name).then().statusCode(200);
        given().body("exit 1\n").when().put("/" + name + "/broken.sh").then().statusCode(200);
        given().contentType(JSON)
                .body("""
                        {"ExecutionRoleArn": "arn:aws:iam::000000000000:role/mwaa-execution-role",
                         "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]},
                         "SourceBucketArn": "arn:aws:s3:::%s", "DagS3Path": "dags", "AirflowVersion": "2.11.2"}
                        """.formatted(name))
                .when().put("/environments/" + name)
                .then().statusCode(200);
        try {
            String webserverUrl = awaitAvailable(name);
            CliResult set = cli(name, "variables set " + VARIABLE + " kept");
            assertEquals(200, set.status(), set.toString());

            update(name, "{\"AirflowVersion\": \"3.3.1\", \"AirflowConfigurationOptions\": {\"core.parallelism\": \"8\"}}");
            assertEquals(webserverUrl, awaitAvailable(name));
            assertVersionWithTheVariable(name, "3.3.1");

            update(name, "{\"AirflowVersion\": \"2.11.2\", \"StartupScriptS3Path\": \"broken.sh\"}");
            awaitStatus(name, "UPDATE_FAILED");
            given().when().get("/environments/" + name).then().statusCode(200)
                    .body("Environment.LastUpdate.Status", equalTo("FAILED"))
                    .body("Environment.LastUpdate.Error.ErrorCode", equalTo("AIRFLOW_COMPONENT_FAILURE"))
                    .body("Environment.StartupScriptS3Path", nullValue());
            assertVersionWithTheVariable(name, "3.3.1");

            // The sign-in tables go back to 3.0.6's version too, without which 3.0.6 cannot take the database further.
            update(name, "{\"AirflowVersion\": \"3.0.6\"}");
            awaitAvailable(name);
            assertVersionWithTheVariable(name, "3.0.6");

            update(name, "{\"AirflowVersion\": \"2.11.2\"}");
            awaitAvailable(name);
            assertVersionWithTheVariable(name, "2.11.2");
        } finally {
            given().when().delete("/environments/" + name);
        }
    }

    /**
     * Airflow keeps the teams of a multi-team environment apart, through the auth manager Floci gives it: a user who
     * signs in with IAM Identity Center reaches what is shared and what is of their own team, and nobody reaches what
     * a removed team leaves behind.
     */
    @Test
    void aUserReachesTheirOwnTeamsDagsAndVariablesOnly() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String name = "teams-" + suffix;
        String own = "ml-" + suffix;
        String other = "finance-" + suffix;
        IdentityCenterUsers users = new IdentityCenterUsers(ssoAdmin, identityStore);
        String userId = users.user("ana-" + suffix);
        users.groupOf(userId, own);
        users.assign("Airflow-" + suffix, "PT1H", "000000000000", userId, "USER");
        given().when().put("/" + name).then().statusCode(200);
        for (String[] dag : new String[][]{{"dags", "shared"}, {"teams/ml", "own"}, {"teams/finance", "other"}}) {
            given().body("from airflow.sdk import DAG\n\ndag = DAG(\"" + dag[1] + "\", schedule=None)\n")
                    .when().put("/" + name + "/" + dag[0] + "/dag.py").then().statusCode(200);
        }
        String folder = "{\"SourceBucketArn\": \"arn:aws:s3:::" + name + "\", \"DagS3Path\": \"teams/%s/\"}";
        given().contentType(JSON)
                .body("""
                        {"ExecutionRoleArn": "arn:aws:iam::000000000000:role/mwaa-execution-role",
                         "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]},
                         "SourceBucketArn": "arn:aws:s3:::%s", "DagS3Path": "dags/", "AirflowVersion": "3.3.1",
                         "AirflowConfigurationOptions": {"dag_processor.refresh_interval": "10"},
                         "IdentityCenterConfiguration": {"StartUrl": "https://example.awsapps.com/start",
                                                         "IdentityStoreId": "%s"},
                         "Teams": {"%s": %s, "%s": %s}}
                        """.formatted(name, ssoAdmin.getIdentityStoreId(), own, folder.formatted("ml"), other,
                        folder.formatted("finance")))
                .when().put("/environments/" + name)
                .then().statusCode(200);
        try {
            String api = awaitAvailable(name) + "/api/v2";
            // Airflow has read all three before what the user sees of them says anything.
            await("DAGs parsed").atMost(DAG_TIMEOUT).pollInterval(Duration.ofSeconds(3)).until(() ->
                    cli(name, "dags list -o plain").stdout().lines().map(line -> line.split("\\s+")[0]).toList()
                            .containsAll(List.of("shared", "own", "other")));
            String token = signIn(name, userId);

            assertEquals(Set.of("shared", "own"), dagIds(api, token));
            assertEquals(200, airflow(api + "/dags/own", token, null).statusCode());
            assertEquals(403, airflow(api + "/dags/other", token, null).statusCode());
            assertEquals(201, airflow(api + "/variables", token, variable("mine", own)).statusCode());
            assertEquals(403, airflow(api + "/variables", token, variable("theirs", other)).statusCode());
            assertEquals(200, airflow(api + "/variables/mine", token, null).statusCode());

            update(name, "{\"Teams\": {\"Remove\": [\"" + own + "\", \"" + other + "\"]}}");
            awaitAvailable(name);
            token = signIn(name, userId);

            assertEquals(Set.of("shared"), dagIds(api, token));
            assertEquals(403, airflow(api + "/dags/own", token, null).statusCode());
            assertEquals(403, airflow(api + "/variables/mine", token, null).statusCode());
        } finally {
            given().when().delete("/environments/" + name);
        }
    }

    private static String variable(String key, String team) {
        return "{\"key\": \"" + key + "\", \"value\": \"set\", \"team_name\": \"" + team + "\"}";
    }

    private Set<String> dagIds(String api, String token) throws Exception {
        HttpResponse<String> dags = airflow(api + "/dags", token, null);
        assertEquals(200, dags.statusCode(), dags.body());
        return Set.copyOf(new JsonPath(dags.body()).getList("dags.dag_id", String.class));
    }

    /** Calls Airflow's REST API, with a POST of {@code body} unless it is {@code null}. */
    private HttpResponse<String> airflow(String url, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + token).header("Content-Type", JSON);
        return http.send((body == null ? request : request.POST(HttpRequest.BodyPublishers.ofString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /** Signs the user in as a browser does, confirming the one-time code for them, and returns Airflow's token. */
    private String signIn(String name, String userId) throws Exception {
        URI page = URI.create(mwaaService.getEnvironment(name).getWebserverUrl() + "/aws_mwaa/identity-center");
        HttpResponse<String> started = http.send(HttpRequest.newBuilder(page).timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("next=%2F")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(303, started.statusCode(), started.body());
        HttpRequest goOn = HttpRequest.newBuilder(page).timeout(Duration.ofSeconds(60))
                .header("Cookie", started.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0]).build();
        String waiting = http.send(goOn, HttpResponse.BodyHandlers.ofString()).body();
        Matcher code = Pattern.compile("<strong>([^<]+)</strong>").matcher(waiting);
        assertTrue(code.find(), waiting);
        oidc.authorizeDevice(code.group(1), userId);
        HttpResponse<String> signedIn = http.send(goOn, HttpResponse.BodyHandlers.ofString());
        assertEquals(303, signedIn.statusCode(), signedIn.body());
        String cookie = signedIn.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.startsWith("_token="), cookie);
        return cookie.substring("_token=".length(), cookie.indexOf(';'));
    }

    /** Airflow's own, with the DAG's finished task, and what Floci measures, once the minute they are of has ended. */
    private static void assertMetricsAreInCloudWatch(String name) {
        for (String[] metric : new String[][]{{"AmazonMWAA", "TaskInstanceSuccesses"}, {"AmazonMWAA", "RunningTasks"},
                {"AmazonMWAA", "SchedulerHeartbeat"}, {"AWS/MWAA", "CPUUtilization"},
                {"AWS/MWAA", "DatabaseConnections"}, {"AWS/MWAA", "QueuedTasks"}}) {
            await(metric[0] + " " + metric[1]).atMost(METRICS_TIMEOUT).pollInterval(Duration.ofSeconds(2))
                    .untilAsserted(() -> given().formParam("Action", "ListMetrics")
                            .formParam("Namespace", metric[0]).formParam("MetricName", metric[1])
                            .formParam("Dimensions.member.1.Name", "Environment")
                            .formParam("Dimensions.member.1.Value", name)
                            .header("Authorization",
                                    "AWS4-HMAC-SHA256 Credential=test/20261223/us-east-1/monitoring/aws4_request")
                            .when().post("/").then().statusCode(200)
                            .body(containsString("<MetricName>" + metric[1] + "</MetricName>")));
        }
    }

    private static void update(String name, String body) {
        given().contentType(JSON).body(body).when().patch("/environments/" + name).then().statusCode(200);
        given().when().get("/environments/" + name).then().statusCode(200)
                .body("Environment.Status", not(equalTo("AVAILABLE")))
                .body("Environment.LastUpdate.Status", equalTo("PENDING"));
    }

    private void assertVersionWithTheVariable(String name, String airflowVersion) throws Exception {
        given().when().get("/environments/" + name).then().statusCode(200)
                .body("Environment.AirflowVersion", equalTo(airflowVersion));
        CliResult version = cli(name, "version");
        assertTrue(version.stdout().contains(airflowVersion), version.toString());
        CliResult get = cli(name, "variables get " + VARIABLE);
        assertTrue(get.stdout().contains("kept"), get.toString());
    }

    /** A module DAGs import, and a program they run. */
    private static byte[] pluginsZip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            putFile(zip, "floci_check_plugin.py", 0644, "GREETING = 'from the plugins'\n");
            putFile(zip, "bin/greet", 0755, "#!/bin/sh\necho from the plugins\n");
        }
        return bytes.toByteArray();
    }

    private static void putFile(ZipArchiveOutputStream zip, String name, int mode, String content) throws IOException {
        ZipArchiveEntry entry = new ZipArchiveEntry(name);
        entry.setUnixMode(mode);
        zip.putArchiveEntry(entry);
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeArchiveEntry();
    }

    /** pip installs this version when nothing constrains it, so only the default constraints can refuse it. */
    private void assertTheDefaultConstraintsRefuseAnotherVersion(String name) {
        given().body("requests==2.0.0\n").when().put("/" + name + "/requirements.txt").then().statusCode(200);
        await("requirements refused").atMost(DAG_TIMEOUT).pollInterval(Duration.ofSeconds(3))
                .until(() -> environmentManager.lastRequirementsInstallExitCode(mwaaService.getEnvironment(name)),
                        code -> code != null && code != 0);
    }

    /**
     * Signs in with a web login token, as Amazon MWAA's REST API guide does for each version, and runs the DAG synced
     * from S3 through the REST API. Its task reads the variable, which on Airflow 3 it asks the API server for.
     */
    private void assertADagRuns(String name, boolean airflow3) throws Exception {
        JsonPath token = given().contentType(JSON).when().post("/webtoken/" + name)
                .then().statusCode(200).extract().jsonPath();
        String webserver = "http://" + token.getString("WebServerHostname");
        HttpResponse<String> login = http.send(HttpRequest.newBuilder(
                        URI.create(webserver + (airflow3 ? "/pluginsv2/aws_mwaa/login" : "/aws_mwaa/login")))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("token=" + token.getString("WebToken")))
                .timeout(Duration.ofSeconds(60))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(airflow3 ? 200 : 302, login.statusCode(), login.body());
        String cookieName = airflow3 ? "_token=" : "session=";
        String cookie = login.headers().allValues("Set-Cookie").stream()
                .filter(header -> header.startsWith(cookieName))
                .map(header -> header.split(";", 2)[0])
                .findFirst().orElseThrow();
        String dag = webserver + (airflow3 ? "/api/v2/dags/" : "/api/v1/dags/") + DAG;
        String header = airflow3 ? "Authorization" : "Cookie";
        String credentials = airflow3 ? "Bearer " + cookie.substring(cookieName.length()) : cookie;

        await("DAG parsed").atMost(DAG_TIMEOUT).pollInterval(Duration.ofSeconds(3))
                .until(() -> http.send(HttpRequest.newBuilder(URI.create(dag)).header(header, credentials)
                        .timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofString())
                        .statusCode() == 200);
        HttpResponse<String> run = http.send(HttpRequest.newBuilder(URI.create(dag + "/dagRuns"))
                .header(header, credentials)
                .header("Content-Type", JSON)
                .POST(HttpRequest.BodyPublishers.ofString(airflow3 ? "{\"logical_date\": null}" : "{\"conf\": {}}"))
                .timeout(Duration.ofSeconds(60))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, run.statusCode(), run.body());
        await("DAG run finished").atMost(DAG_TIMEOUT).pollInterval(Duration.ofSeconds(3))
                .until(() -> new JsonPath(http.send(HttpRequest.newBuilder(URI.create(dag + "/dagRuns"))
                        .header(header, credentials).timeout(Duration.ofSeconds(60)).build(),
                        HttpResponse.BodyHandlers.ofString()).body()).getString("dag_runs[0].state"), state -> {
                            if ("failed".equals(state)) {
                                throw new AssertionError("the DAG run failed");
                            }
                            return "success".equals(state);
                        });
    }

    /** Each enabled log type has what its component logged, and the web server nothing below its level. */
    private static void assertLogsAreInCloudWatch(String name, boolean airflow3) {
        awaitLogged(name, "Task", "dag_id=" + DAG + "/", "read by the task");
        awaitLogged(name, "Scheduler", "scheduler_", "Starting the scheduler");
        awaitLogged(name, "Scheduler", "requirements_install_", "apache-airflow-providers-amazon");
        awaitLogged(name, "WebServer", "requirements_install_", "apache-airflow-providers-amazon");
        awaitLogged(name, "DAGProcessing",
                airflow3 ? "scheduler_dag_processor_" + DAG + ".py.log" : "scheduler_" + DAG + ".py.log", DAG);
        assertEquals(List.of(), logs("FilterLogEvents", """
                {"logGroupName": "airflow-%s-WebServer", "logStreamNamePrefix": "webserver_"}""".formatted(name))
                .getList("events"));
        assertEquals(List.of(), logs("DescribeLogGroups", """
                {"logGroupNamePrefix": "airflow-%s-Worker"}""".formatted(name)).getList("logGroups"));
    }

    private static void awaitLogged(String name, String logType, String streamPrefix, String text) {
        await(text + " in " + logType).atMost(DAG_TIMEOUT).pollInterval(Duration.ofSeconds(2))
                .until(() -> logs("FilterLogEvents", """
                        {"logGroupName": "airflow-%s-%s", "logStreamNamePrefix": "%s", "filterPattern": "\\"%s\\""}
                        """.formatted(name, logType, streamPrefix, text)).getList("events"), events -> !events.isEmpty());
    }

    private static JsonPath logs(String action, String body) {
        return LogsRequests.logs(action, body).then().statusCode(200).extract().jsonPath();
    }

    /** Reads, writes and fails through InvokeRestApi, on the DAG the environment now has. */
    private static void assertInvokeRestApi(String name, boolean airflow3) {
        invokeRestApi(name, "GET", "/dags", "\"QueryParameters\": {\"paused\": false}")
                .then().statusCode(200)
                .body("RestApiStatusCode", equalTo(200))
                .body("RestApiResponse.dags.dag_id", hasItem(DAG));
        invokeRestApi(name, "POST", "/variables", "\"Body\": {\"key\": \"from_api\", \"value\": \"set\"}")
                .then().statusCode(200)
                .body("RestApiStatusCode", equalTo(airflow3 ? 201 : 200))
                .body("RestApiResponse.key", equalTo("from_api"));
        invokeRestApi(name, "DELETE", "/variables/from_api", "\"Body\": {}")
                .then().statusCode(200)
                .body("RestApiStatusCode", equalTo(204));
        invokeRestApi(name, "GET", "/variables/from_api", "\"Body\": {}, \"QueryParameters\": {}")
                .then().statusCode(400)
                .body("__type", equalTo("RestApiClientException"))
                .body("RestApiStatusCode", equalTo(404))
                .body("RestApiResponse.detail", notNullValue());
        // Airflow resolves no dot segments, so a path cannot leave the API.
        invokeRestApi(name, "GET", "/../../login/", "\"Body\": {}")
                .then().statusCode(400)
                .body("__type", equalTo("RestApiClientException"))
                .body("RestApiStatusCode", equalTo(404));
    }

    /** What a caller may do in Airflow follows the roles they are allowed at each call. */
    private void assertACallerHasTheRolesTheyAreAllowed(String name) {
        List<String> defaults = List.of("Admin", "Op", "User", "Viewer", "Public");
        AirflowUser viewer = new AirflowUser("assumed-role/Dev/ana@example.com", List.of("Viewer"), defaults);
        AirflowUser op = new AirflowUser(viewer.identity(), List.of("Op"), defaults);
        InvokeRestApiRequest read = new InvokeRestApiRequest("/dags", "GET", null, null);
        InvokeRestApiRequest write = new InvokeRestApiRequest("/variables", "POST", null,
                new ObjectMapper().readTree("{\"key\": \"from_ana\", \"value\": \"set\"}"));

        assertEquals(200, mwaaService.invokeRestApi(name, read, viewer).get("RestApiStatusCode"));
        assertForbidden(name, write, viewer);
        assertTrue((int) mwaaService.invokeRestApi(name, write, op).get("RestApiStatusCode") < 300);
        assertForbidden(name, write, viewer);
    }

    private void assertForbidden(String name, InvokeRestApiRequest request, AirflowUser user) {
        AwsException refused = assertThrows(AwsException.class, () -> mwaaService.invokeRestApi(name, request, user));
        assertEquals(403, refused.getExtendedData().get("RestApiStatusCode"));
    }

    private static Response invokeRestApi(String name, String method, String path, String documents) {
        return given().contentType(JSON)
                .body("{\"Path\": \"" + path + "\", \"Method\": \"" + method + "\", " + documents + "}")
                .when().post("/restapi/" + name);
    }

    private static void awaitStatus(String name, String expected) {
        await("environment " + name + " " + expected).atMost(ENVIRONMENT_TIMEOUT).pollInterval(Duration.ofSeconds(3))
                .until(() -> given().when().get("/environments/" + name)
                        .then().statusCode(200).extract().<String>path("Environment.Status"), status -> {
                            if (!expected.equals(status)
                                    && List.of("CREATE_FAILED", "UPDATE_FAILED", "UNAVAILABLE").contains(status)) {
                                throw new AssertionError("environment " + name + " is " + status);
                            }
                            return expected.equals(status);
                        });
    }

    /** Waits for the environment to be AVAILABLE and returns its webserver URL. */
    private static String awaitAvailable(String name) {
        awaitStatus(name, "AVAILABLE");
        return given().when().get("/environments/" + name)
                .then().statusCode(200).extract().path("Environment.WebserverUrl");
    }

    /** The HTTP status of a CLI call and the command's output. */
    private record CliResult(int status, String stdout, String stderr) {
    }

    /** Runs an Airflow CLI command through the environment's web server, as an Amazon MWAA CLI token allows. */
    private CliResult cli(String name, String command) throws Exception {
        JsonPath token = given().contentType(JSON).when().post("/clitoken/" + name)
                .then().statusCode(200).extract().jsonPath();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://" + token.getString("WebServerHostname") + "/aws_mwaa/cli"))
                .header("Authorization", "Bearer " + token.getString("CliToken"))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(command))
                .timeout(Duration.ofSeconds(60))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            return new CliResult(response.statusCode(), "", response.body());
        }
        JsonPath body = new JsonPath(response.body());
        return new CliResult(response.statusCode(), decode(body.getString("stdout")), decode(body.getString("stderr")));
    }

    private static String decode(String base64) {
        return base64 == null ? "" : new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }
}
