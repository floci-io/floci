package io.floci.aws.services.ecs;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EcsTaskWaits.awaitLastStatus;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The edges of the Fargate rules: the boundary values of the documented ranges, the parameters
 * that are only invalid in combination, and the limits AWS puts on a single call.
 */
@QuarkusTest
class EcsFargateEdgeCaseIntegrationTest {

    private static final String TARGET = "AmazonEC2ContainerServiceV20141113.";
    private static final String CT = "application/x-amz-json-1.1";
    private static final String CLUSTER = "fargate-edge-cluster";
    private static final String NETWORK =
            "\"networkConfiguration\":{\"awsvpcConfiguration\":{\"subnets\":"
                    + "[\"" + Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000") + "\"]}}";

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String action, String body, int expectedStatus) {
        return given().contentType(CT).header("X-Amz-Target", TARGET + action)
                .body(body)
                .when().post("/")
                .then().statusCode(expectedStatus)
                .extract().response();
    }

    private static void registerSize(String family, String cpu, String memory, int expectedStatus) {
        call("RegisterTaskDefinition", "{\"family\":\"" + family + "\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"" + cpu + "\",\"memory\":\"" + memory + "\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}",
                expectedStatus);
    }

    private static String seed(String family) {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        registerSize(family, "256", "512", 200);
        return family;
    }

    // ── Task size ─────────────────────────────────────────────────────────────

    @Test
    void theEdgesOfEveryFargateSizeRangeAreAccepted() {
        registerSize("edge-256-low", "256", "512", 200);
        registerSize("edge-256-high", "256", "2048", 200);
        registerSize("edge-512-low", "512", "1024", 200);
        registerSize("edge-512-high", "512", "4096", 200);
        registerSize("edge-2048-low", "2048", "4096", 200);
        registerSize("edge-2048-high", "2048", "16384", 200);
        registerSize("edge-4096-high", "4096", "30720", 200);
        registerSize("edge-8192-low", "8192", "16384", 200);
        registerSize("edge-16384-high", "16384", "122880", 200);
    }

    @Test
    void justOutsideEveryFargateSizeRangeIsRejected() {
        registerSize("edge-256-below", "256", "256", 400);
        registerSize("edge-256-above", "256", "3072", 400);
        registerSize("edge-512-below", "512", "512", 400);
        registerSize("edge-512-above", "512", "5120", 400);
        registerSize("edge-4096-above", "4096", "31744", 400);
        registerSize("edge-16384-above", "16384", "131072", 400);
        registerSize("edge-unknown-cpu", "384", "1024", 400);
    }

    @Test
    void theThirtyTwoVcpuSizesAreTheThreeFargateOffers() {
        registerSize("edge-32vcpu-60", "32768", "61440", 200);
        registerSize("edge-32vcpu-120", "32768", "122880", 200);
        registerSize("edge-32vcpu-244", "32768", "249856", 200);
        // 32 vCPU is not a range: anything between the three offers is not a configuration.
        registerSize("edge-32vcpu-between", "32768", "65536", 400);
    }

    @Test
    void theStringFormsOfCpuAndMemoryAreAccepted() {
        registerSize("edge-vcpu-string", "0.5 vCPU", "1 GB", 200);
        registerSize("edge-vcpu-lowercase", "1 vcpu", "2GB", 200);
    }

    // ── Ephemeral storage ─────────────────────────────────────────────────────

    @Test
    void ephemeralStorageIsAcceptedAtBothEndsOfItsRange() {
        String body = "{\"family\":\"edge-storage-%s\",\"requiresCompatibilities\":[\"FARGATE\"],"
                + "\"networkMode\":\"awsvpc\",\"cpu\":\"256\",\"memory\":\"512\","
                + "\"ephemeralStorage\":{\"sizeInGiB\":%d},"
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}";

        call("RegisterTaskDefinition", body.formatted("min", 21), 200);
        call("RegisterTaskDefinition", body.formatted("max", 200), 200);
        call("RegisterTaskDefinition", body.formatted("below", 20), 400);
        call("RegisterTaskDefinition", body.formatted("above", 201), 400);
    }

    // ── Parameters Fargate does not support ───────────────────────────────────

    @Test
    void everyFargateUnsupportedParameterIsRejected() {
        String container = "{\"family\":\"edge-unsupported-%s\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",%s}]}";

        call("RegisterTaskDefinition",
                container.formatted("dso", "\"dockerSecurityOptions\":[\"label:user:jdoe\"]"), 400)
                .then().body("message", containsString("dockerSecurityOptions"));
        call("RegisterTaskDefinition",
                container.formatted("hosts", "\"extraHosts\":[{\"hostname\":\"db\",\"ipAddress\":\"10.0.0.9\"}]"), 400)
                .then().body("message", containsString("extraHosts"));
        call("RegisterTaskDefinition",
                container.formatted("gpu", "\"resourceRequirements\":[{\"type\":\"GPU\",\"value\":\"1\"}]"), 400)
                .then().body("message", containsString("gpu"));
        call("RegisterTaskDefinition",
                container.formatted("swap", "\"linuxParameters\":{\"maxSwap\":128,\"swappiness\":10}"), 400)
                .then().body("message", containsString("maxSwap"));
        call("RegisterTaskDefinition",
                container.formatted("swappiness", "\"linuxParameters\":{\"swappiness\":10}"), 400)
                .then().body("message", containsString("swappiness"));

        call("RegisterTaskDefinition", "{\"family\":\"edge-unsupported-placement\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\","
                + "\"placementConstraints\":[{\"type\":\"memberOf\",\"expression\":\"attribute:ecs.os-type==linux\"}],"
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 400)
                .then().body("message", containsString("placementConstraints"));
    }

    // Each message below is what RegisterTaskDefinition answered on AWS (eu-west-1, 2026-10-03),
    // without a trailing period unless AWS writes one.
    @Test
    void fargateRefusesTheLinuxParametersItCannotHonour() {
        String body = "{\"family\":\"edge-linux-%s\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":%s}]}";

        call("RegisterTaskDefinition", body.formatted("devices", "{\"devices\":[{\"hostPath\":\"/dev/null\"}]}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support devices"));
        call("RegisterTaskDefinition", body.formatted("shm", "{\"sharedMemorySize\":64}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support sharedMemorySize"));
        call("RegisterTaskDefinition", body.formatted("swap", "{\"maxSwap\":10,\"swappiness\":10}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support maxSwap"));
        call("RegisterTaskDefinition", body.formatted("swappiness", "{\"swappiness\":10}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support swappiness"));
        call("RegisterTaskDefinition", body.formatted("netadmin",
                "{\"capabilities\":{\"add\":[\"SYS_PTRACE\",\"NET_ADMIN\",\"SYS_ADMIN\"]}}"), 400)
                .then().body("message", equalTo("NET_ADMIN is not allowed on Fargate."));
        // Fargate's one capability is matched as written: in lower case it is refused by name.
        call("RegisterTaskDefinition", body.formatted("lowerptrace", "{\"capabilities\":{\"add\":[\"sys_ptrace\"]}}"), 400)
                .then().body("message", equalTo("sys_ptrace is not allowed on Fargate."));

        // The first rule a definition breaks is the one reported, in this order.
        call("RegisterTaskDefinition", body.formatted("order1", "{\"devices\":[{\"hostPath\":\"/dev/null\"}],"
                + "\"sharedMemorySize\":64,\"capabilities\":{\"add\":[\"NET_ADMIN\"]}}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support devices"));
        call("RegisterTaskDefinition", body.formatted("order2", "{\"swappiness\":10,\"sharedMemorySize\":64}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support sharedMemorySize"));
        call("RegisterTaskDefinition", body.formatted("order3",
                "{\"swappiness\":10,\"capabilities\":{\"add\":[\"NET_ADMIN\"]}}"), 400)
                .then().body("message", equalTo("Fargate compatible task definitions do not support swappiness"));

        call("RegisterTaskDefinition", body.formatted("nodevices", "{\"devices\":[]}"), 200);
        call("RegisterTaskDefinition", body.formatted("ptrace",
                "{\"capabilities\":{\"add\":[\"SYS_PTRACE\"],\"drop\":[\"net_raw\",\"ALL\"]}}"), 200);
        call("RegisterTaskDefinition", body.formatted("init",
                "{\"initProcessEnabled\":true,\"tmpfs\":[{\"containerPath\":\"/t\",\"size\":16}]}"), 200);
    }

    @Test
    void linuxParametersAreCheckedWhateverTheLaunchType() {
        String body = "{\"family\":\"edge-linux-ec2-%s\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":%s}]}";

        call("RegisterTaskDefinition", body.formatted("swap", "{\"maxSwap\":10}"), 400)
                .then().body("message",
                        equalTo("When a container has a swap memory, it must also specify a swappiness value."));
        call("RegisterTaskDefinition", body.formatted("capprefix", "{\"capabilities\":{\"add\":[\"CAP_NET_ADMIN\"]}}"), 400)
                .then().body("message", equalTo("Unrecognized Linux capabilities in add: [CAP_NET_ADMIN]"));
        call("RegisterTaskDefinition", body.formatted("unknowndrop", "{\"capabilities\":{\"drop\":[\"FOO\"]}}"), 400)
                .then().body("message", equalTo("Unrecognized Linux capabilities in drop: [FOO]"));
        call("RegisterTaskDefinition", body.formatted("lower", "{\"capabilities\":{\"add\":[\"net_admin\"]}}"), 200);

        // The swap rule comes before Fargate's own, which would otherwise name maxSwap.
        call("RegisterTaskDefinition", "{\"family\":\"edge-linux-fargate-swap\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":{\"maxSwap\":10}}]}", 400)
                .then().body("message",
                        equalTo("When a container has a swap memory, it must also specify a swappiness value."));
    }

    /** Measured on RegisterTaskDefinition (eu-west-1, 2026-10-16), each with AWS's message. */
    @Test
    void devicesTmpfsSharedMemoryAndSwapAreChecked() {
        String body = "{\"family\":\"edge-linux-values-%s\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":%s}]}";
        String[][] refused = {
                {"nohost", "{\"devices\":[{\"containerPath\":\"/dev/x\"}]}", "Device cannot have empty hostPath"},
                {"perm", "{\"devices\":[{\"hostPath\":\"/dev/null\",\"permissions\":[\"READ\"]}]}",
                        "Invalid permission: READ for device /dev/null"},
                {"nopath", "{\"tmpfs\":[{\"size\":64}]}", "All tmpfs mounts must have a specified containerPath value."},
                {"nosize", "{\"tmpfs\":[{\"containerPath\":\"/t\"}]}",
                        "The container has an invalid tmpfs size value specified. It must be a non-zero, non-negative integer."},
                {"zerosize", "{\"tmpfs\":[{\"containerPath\":\"/t\",\"size\":0}]}",
                        "The container has an invalid tmpfs size value specified. It must be a non-zero, non-negative integer."},
                {"option", "{\"tmpfs\":[{\"containerPath\":\"/t\",\"size\":64,\"mountOptions\":[\"NOEXEC\"]}]}",
                        "The NOEXEC tmpfs mount option specified is invalid."},
                {"shm", "{\"sharedMemorySize\":0}",
                        "The container has an invalid shared memory volume size. It must be a non-zero, non-negative integer."},
                {"negswap", "{\"maxSwap\":-1,\"swappiness\":150}",
                        "The container has an invalid swap memory size. It must be non-negative integer."},
                {"swappiness", "{\"maxSwap\":1024,\"swappiness\":150}",
                        "The container has an invalid swappiness value. It must be between 0 and 100."},
                {"order", "{\"tmpfs\":[{\"containerPath\":\"/t\",\"size\":0}],\"devices\":[{\"containerPath\":\"/x\"}]}",
                        "Device cannot have empty hostPath"},
        };
        for (String[] c : refused) {
            call("RegisterTaskDefinition", body.formatted(c[0], c[1]), 400).then().body("message", equalTo(c[2]));
        }

        call("RegisterTaskDefinition", body.formatted("ok", "{\"tmpfs\":[{\"containerPath\":\"/t\",\"size\":64,"
                + "\"mountOptions\":[\"mode=1777\",\"noexec\"]}],\"maxSwap\":0,\"swappiness\":0}"), 200);
    }

    /** Measured: a swappiness without maxSwap is dropped, and capabilities get both lists. */
    @Test
    void theStoredLinuxParametersAreTheOnesAwsKeeps() {
        String body = "{\"family\":\"edge-linux-stored\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":"
                + "{\"swappiness\":10,\"sharedMemorySize\":64,\"capabilities\":{\"drop\":[\"NET_RAW\"]}}}]}";

        call("RegisterTaskDefinition", body, 200).then()
                .body("taskDefinition.containerDefinitions[0].linuxParameters.swappiness", nullValue())
                .body("taskDefinition.containerDefinitions[0].linuxParameters.sharedMemorySize", equalTo(64))
                .body("taskDefinition.containerDefinitions[0].linuxParameters.capabilities.add", hasSize(0))
                .body("taskDefinition.containerDefinitions[0].linuxParameters.capabilities.drop[0]", equalTo("NET_RAW"));
    }

    /**
     * Measured with raw requests (eu-west-1, 2026-10-18): a member of the wrong JSON type is
     * refused by RegisterTaskDefinition's deserializer, with these messages, before any rule on the
     * values; a list where none is expected carries no message.
     */
    @Test
    void aLinuxParametersMemberOfTheWrongJsonTypeIsRefusedFirst() {
        String body = "{\"family\":\"edge-linux-types-%s\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":%s}]}";
        String[][] refused = {
                {"lp", "\"x\"", "Unexpected field type"},
                {"caps", "{\"capabilities\":\"x\"}", "Unexpected field type"},
                {"devices", "{\"devices\":\"x\"}", "Unexpected field type"},
                {"devobj", "{\"devices\":{\"hostPath\":\"/dev/null\"}}", "Start of structure or map found where not expected"},
                {"devitem", "{\"devices\":[\"not-a-device\"]}", "Unexpected value type in payload"},
                {"tmpfsitem", "{\"tmpfs\":[\"not-a-mount\"]}", "Unexpected value type in payload"},
                {"addnum", "{\"capabilities\":{\"add\":[5]}}", "NUMBER_VALUE cannot be converted to String"},
                {"hosttrue", "{\"devices\":[{\"hostPath\":true}]}", "TRUE_VALUE cannot be converted to String"},
                {"shmstring", "{\"sharedMemorySize\":\"64\"}", "STRING_VALUE cannot be converted to Integer"},
                {"shmfalse", "{\"sharedMemorySize\":false}", "FALSE_VALUE cannot be converted to Integer"},
                {"initnum", "{\"initProcessEnabled\":1}", "NUMBER_VALUE cannot be converted to Boolean"},
                {"inittext", "{\"initProcessEnabled\":\"abc\"}", "Unexpected token received from parser"},
                {"order", "{\"capabilities\":{\"add\":[\"CAP_X\"]},\"devices\":[\"x\"]}",
                        "Unexpected value type in payload"},
        };
        for (String[] c : refused) {
            call("RegisterTaskDefinition", body.formatted(c[0], c[1]), 400).then()
                    .body("__type", containsString("InvalidParameterException"))
                    .body("message", equalTo(c[2]));
        }
        call("RegisterTaskDefinition", body.formatted("capslist", "{\"capabilities\":[]}"), 400).then()
                .body("__type", containsString("InvalidParameterException"))
                .body("message", nullValue());

        // Read as AWS reads them, then checked: a null device is an empty one, half a MiB is none.
        call("RegisterTaskDefinition", body.formatted("devnull", "{\"devices\":[null]}"), 400).then()
                .body("message", equalTo("Device cannot have empty hostPath"));
        call("RegisterTaskDefinition", body.formatted("shmhalf", "{\"sharedMemorySize\":0.5}"), 400).then()
                .body("message", equalTo(
                        "The container has an invalid shared memory volume size. It must be a non-zero, non-negative integer."));
    }

    /**
     * The deserializer reads every member of a container definition as it reads its
     * linuxParameters: a {@code privileged} of 1 is refused as {@code initProcessEnabled}'s is,
     * not read as true, and a boolean as text is read in any case, a mount point's and a volume's
     * {@code readOnly} too.
     */
    @Test
    void aContainerDefinitionMemberOfTheWrongJsonTypeIsRefusedFirst() {
        String body = "{\"family\":\"edge-container-types-%s\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",%s}]}";
        String[][] refused = {
                {"privnum", "\"privileged\":1", "NUMBER_VALUE cannot be converted to Boolean"},
                {"privtext", "\"privileged\":\"abc\"", "Unexpected token received from parser"},
                {"essentialnum", "\"essential\":0", "NUMBER_VALUE cannot be converted to Boolean"},
                {"cpustring", "\"cpu\":\"256\"", "STRING_VALUE cannot be converted to Integer"},
        };
        for (String[] c : refused) {
            call("RegisterTaskDefinition", body.formatted(c[0], c[1]), 400).then()
                    .body("__type", containsString("InvalidParameterException"))
                    .body("message", equalTo(c[2]));
        }
        call("RegisterTaskDefinition", body.formatted("privcase", "\"privileged\":\"TRUE\""), 200).then()
                .body("taskDefinition.containerDefinitions[0].privileged", equalTo(true));
        String mounts = "{\"family\":\"edge-container-types-mounts\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"volumes\":[{\"name\":\"data\"}],"
                + "\"containerDefinitions\":[{\"name\":\"store\",\"image\":\"nginx:latest\"},{\"name\":\"app\","
                + "\"image\":\"nginx:latest\",\"mountPoints\":[{\"sourceVolume\":\"data\",\"containerPath\":\"/d\","
                + "\"readOnly\":\"TRUE\"}],\"volumesFrom\":[{\"sourceContainer\":\"store\",\"readOnly\":\"True\"}]}]}";
        call("RegisterTaskDefinition", mounts, 200).then()
                .body("taskDefinition.containerDefinitions[1].mountPoints[0].readOnly", equalTo(true))
                .body("taskDefinition.containerDefinitions[1].volumesFrom[0].readOnly", equalTo(true));
    }

    /**
     * Measured: numbers are stored as the integers AWS reads (the fraction dropped, the range
     * capped), a boolean as text is read in any case, and a null member or list entry is absent.
     */
    @Test
    void numbersBooleansAndNullsAreStoredAsAwsReadsThem() {
        String body = "{\"family\":\"edge-linux-read-%s\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\",\"linuxParameters\":%s}]}";
        String linux = "taskDefinition.containerDefinitions[0].linuxParameters.";

        call("RegisterTaskDefinition", body.formatted("fractions", "{\"sharedMemorySize\":1.9,\"maxSwap\":1.5,"
                + "\"swappiness\":10.5,\"tmpfs\":[{\"containerPath\":\"/t\",\"size\":2.5}]}"), 200).then()
                .body(linux + "sharedMemorySize", equalTo(1))
                .body(linux + "maxSwap", equalTo(1))
                .body(linux + "swappiness", equalTo(10))
                .body(linux + "tmpfs[0].size", equalTo(2));
        call("RegisterTaskDefinition", body.formatted("capped", "{\"sharedMemorySize\":3000000000,"
                + "\"initProcessEnabled\":\"False\",\"capabilities\":{\"add\":[null]},\"devices\":null}"), 200).then()
                .body(linux + "sharedMemorySize", equalTo(Integer.MAX_VALUE))
                .body(linux + "initProcessEnabled", equalTo(false))
                .body(linux + "capabilities.add", hasSize(0))
                .body(linux + "capabilities.drop", hasSize(0))
                .body(linux + "devices", nullValue());
    }

    /**
     * A device hands the container the host's hardware, so Floci refuses one as it refuses a host
     * volume, by default and after AWS's own checks: floci.services.ecs.host-volume-roots or
     * allow-unsafe-host-volumes let it through.
     */
    @Test
    void aDeviceIsRefusedByDefaultLikeAHostVolume() {
        String body = "{\"family\":\"edge-linux-device\",\"requiresCompatibilities\":[\"EC2\"],"
                + "\"networkMode\":\"bridge\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\","
                + "\"linuxParameters\":{\"devices\":[{\"hostPath\":\"/dev/null\"}]}}]}";

        call("RegisterTaskDefinition", body, 400).then()
                .body("__type", containsString("InvalidParameterException"))
                .body("message", containsString(
                        "containerDefinitions[].linuxParameters.devices[].hostPath is rejected by default: /dev/null"));
    }

    @Test
    void pidModeTaskIsTheOnlyOneFargateAccepts() {
        String body = "{\"family\":\"edge-pidmode-%s\",\"requiresCompatibilities\":[\"FARGATE\"],"
                + "\"networkMode\":\"awsvpc\",\"cpu\":\"256\",\"memory\":\"512\",\"pidMode\":\"%s\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}";

        call("RegisterTaskDefinition", body.formatted("task", "task"), 200);
        call("RegisterTaskDefinition", body.formatted("host", "host"), 400)
                .then().body("message", containsString("pidMode"));
    }

    @Test
    void aDependencyCycleIsRejectedAtRegistration() {
        call("RegisterTaskDefinition", "{\"family\":\"edge-cycle\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"containerDefinitions\":["
                + "{\"name\":\"a\",\"image\":\"busybox\","
                + "\"dependsOn\":[{\"containerName\":\"b\",\"condition\":\"START\"}]},"
                + "{\"name\":\"b\",\"image\":\"busybox\","
                + "\"dependsOn\":[{\"containerName\":\"a\",\"condition\":\"START\"}]}]}", 400)
                .then().body("message", containsString("cycle"));
    }

    // ── RunTask limits ────────────────────────────────────────────────────────

    @Test
    void runTaskPlacesAtMostTenTasksPerCall() {
        String family = seed("edge-count");

        Response ten = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"count\":10,\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);
        ten.then().body("tasks", hasSize(10));

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"count\":11,\"launchType\":\"FARGATE\"," + NETWORK + "}", 400)
                .then().body("message", containsString("between 1 and 10"));
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"count\":0,\"launchType\":\"FARGATE\"," + NETWORK + "}", 400);

        ten.jsonPath().getList("tasks.taskArn", String.class).forEach(taskArn ->
                call("StopTask", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\"" + taskArn + "\"}", 200));
    }

    @Test
    void propagatingServiceTagsIsRefusedForAStandaloneTask() {
        String family = seed("edge-propagate");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"," + NETWORK + ",\"propagateTags\":\"SERVICE\"}", 400)
                .then().body("message", containsString("SERVICE"));
    }

    @Test
    void propagatingTaskDefinitionTagsCopiesThemOntoTheTask() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-td-tags\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"tags\":[{\"key\":\"owner\",\"value\":\"platform\"}],"
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 200);

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"edge-td-tags\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + ",\"propagateTags\":\"TASK_DEFINITION\"}", 200)
                .then()
                .body("tasks[0].tags[0].key", equalTo("owner"))
                .body("tasks[0].tags[0].value", equalTo("platform"));
    }

    @Test
    void managedTagsNameTheClusterOfAStandaloneTask() {
        String family = seed("edge-managed-tags");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"," + NETWORK + ",\"enableECSManagedTags\":true}", 200)
                .then()
                .body("tasks[0].tags.size()", equalTo(1))
                .body("tasks[0].tags[0].key", equalTo("aws:ecs:clusterName"))
                .body("tasks[0].tags[0].value", equalTo(CLUSTER));
    }

    @Test
    void aCallerCannotSetOrRemoveAManagedTag() {
        String family = seed("edge-reserved-tags");
        String task = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"," + NETWORK + ",\"enableECSManagedTags\":true}", 200)
                .path("tasks[0].taskArn");

        call("TagResource", "{\"resourceArn\":\"" + task
                + "\",\"tags\":[{\"key\":\"aws:ecs:clusterName\",\"value\":\"other\"}]}", 400)
                .then().body("message", containsString("reserved for AWS use"));
        call("UntagResource", "{\"resourceArn\":\"" + task + "\",\"tagKeys\":[\"AWS:ecs:clusterName\"]}", 400)
                .then().body("message", containsString("reserved for AWS use"));

        call("ListTagsForResource", "{\"resourceArn\":\"" + task + "\"}", 200)
                .then()
                .body("tags.size()", equalTo(1))
                .body("tags[0].value", equalTo(CLUSTER));
    }

    @Test
    void aTagValueWithTheReservedPrefixIsRefused() {
        String cluster = call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200).path("cluster.clusterArn");

        call("TagResource", "{\"resourceArn\":\"" + cluster
                + "\",\"tags\":[{\"key\":\"team\",\"value\":\"AWS:something\"}]}", 400)
                .then().body("message", equalTo("Tag values cannot start with aws:, which is reserved for AWS use."));

        call("ListTagsForResource", "{\"resourceArn\":\"" + cluster + "\"}", 200)
                .then().body("tags.key", not(hasItems("team")));
    }

    /**
     * Propagating the task definition's tags adds them to the ones the request names rather than replacing them, and
     * a key in both keeps the request's value: the request's tags are the ones a RunTask is authorized for.
     */
    @Test
    void propagatedTaskDefinitionTagsJoinTheRequestsOwn() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-td-tags-both\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"tags\":[{\"key\":\"owner\",\"value\":\"platform\"},"
                + "{\"key\":\"team\",\"value\":\"definition\"}],"
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 200);

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"edge-td-tags-both\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + ",\"propagateTags\":\"TASK_DEFINITION\","
                + "\"tags\":[{\"key\":\"team\",\"value\":\"data\"},{\"key\":\"run\",\"value\":\"7\"}]}", 200)
                .then()
                .body("tasks[0].tags.size()", equalTo(3))
                .body("tasks[0].tags.find { it.key == 'owner' }.value", equalTo("platform"))
                .body("tasks[0].tags.find { it.key == 'team' }.value", equalTo("data"))
                .body("tasks[0].tags.find { it.key == 'run' }.value", equalTo("7"));
    }

    /**
     * The tags a task would carry, its own and the task definition's it propagates, are held to the 50 a resource
     * takes, a key in both counted once: two lists within the limit whose union is over it are refused and launch
     * nothing, and a union of exactly 50 runs.
     */
    @Test
    void propagatedAndOwnTagsTogetherAreHeldToTheResourceLimit() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-td-tag-limit\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"tags\":" + tagList("d", 0, 30) + ","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 200);
        String run = "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"edge-td-tag-limit\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + ",\"propagateTags\":\"TASK_DEFINITION\",\"tags\":";
        int before = call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\"}", 200).jsonPath()
                .getList("taskArns").size();

        call("RunTask", run + tagList("r", 0, 30) + "}", 400)
                .then().body("__type", containsString("InvalidParameterException"))
                .body("message", containsString("Too many tags"));
        assertEquals(before, call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\"}", 200).jsonPath()
                .getList("taskArns").size());

        // 10 of the request's keys are the definition's own: 30 + 30 - 10 = 50.
        call("RunTask", run + tagList("d", 20, 30) + "}", 200)
                .then().body("tasks[0].tags.size()", equalTo(50));
    }

    /** {@code count} tags {@code <prefix><n>}, n from {@code from}, each valued by its key. */
    private static String tagList(String prefix, int from, int count) {
        StringBuilder tags = new StringBuilder("[");
        for (int i = from; i < from + count; i++) {
            tags.append(i == from ? "" : ",").append("{\"key\":\"").append(prefix).append(i)
                    .append("\",\"value\":\"v\"}");
        }
        return tags.append("]").toString();
    }

    /**
     * The ENI allocation reaches into EC2, whose not-found codes RunTask does not declare. An SDK
     * given {@code InvalidSubnetID.NotFound} sees an unmodelled failure instead of the
     * InvalidParameterException AWS returns for a subnet that is not there.
     */
    @Test
    void runTaskRejectsAnUnknownSubnetAsAnInvalidParameter() {
        String family = seed("edge-unknown-subnet");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\",\"networkConfiguration\":{\"awsvpcConfiguration\":"
                + "{\"subnets\":[\"subnet-does-not-exist\"]}}}", 400)
                .then()
                .body("__type", containsString("InvalidParameterException"))
                .body("message", containsString("subnet-does-not-exist"));
    }

    @Test
    void runTaskRejectsAnUnknownSecurityGroupAsAnInvalidParameter() {
        String family = seed("edge-unknown-sg");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\",\"networkConfiguration\":{\"awsvpcConfiguration\":"
                + "{\"subnets\":[\"" + Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000") + "\"],\"securityGroups\":[\"sg-nope\"]}}}", 400)
                .then()
                .body("__type", containsString("InvalidParameterException"))
                .body("message", containsString("sg-nope"));
    }

    /**
     * MANAGED_INSTANCES joined LaunchType and Compatibility in the ECS model. Rejecting it would
     * 400 a request the SDK considers valid.
     */
    @Test
    void managedInstancesIsAcceptedAsACompatibilityAndALaunchType() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-managed-instances\","
                + "\"requiresCompatibilities\":[\"EC2\",\"MANAGED_INSTANCES\"],"
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\","
                + "\"memory\":512}]}", 200)
                .then().body("taskDefinition.requiresCompatibilities", hasItems("MANAGED_INSTANCES"));

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"edge-managed-instances\","
                + "\"launchType\":\"MANAGED_INSTANCES\"}", 200)
                .then().body("tasks[0].launchType", equalTo("MANAGED_INSTANCES"));
    }

    // ── Capacity provider strategy ────────────────────────────────────────────

    @Test
    void aStrategyWithTwoBasesIsRejected() {
        String family = seed("edge-two-bases");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":["
                + "{\"capacityProvider\":\"FARGATE\",\"base\":1,\"weight\":1},"
                + "{\"capacityProvider\":\"FARGATE_SPOT\",\"base\":1,\"weight\":1}]}", 400)
                .then().body("message", containsString("base"));
    }

    @Test
    void aLoneProviderOfWeightZeroStillPlacesEveryTask() {
        String family = seed("edge-zero-weight");

        Response response = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"count\":3," + NETWORK + ",\"capacityProviderStrategy\":"
                + "[{\"capacityProvider\":\"FARGATE_SPOT\",\"weight\":0}]}", 200);

        List<String> providers = response.jsonPath().getList("tasks.capacityProviderName");
        assertEquals(3, providers.size(), "a weightless strategy must still place every task");
        assertTrue(providers.stream().allMatch("FARGATE_SPOT"::equals), providers.toString());
    }

    @Test
    void aStrategyWhoseProvidersAllWeighZeroIsRejected() {
        String family = seed("edge-all-zero-weights");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":["
                + "{\"capacityProvider\":\"FARGATE\",\"weight\":0},"
                + "{\"capacityProvider\":\"FARGATE_SPOT\",\"weight\":0}]}", 400)
                .then().body("message", containsString("weight greater than zero"));
    }

    @Test
    void aStrategyEntryOutsideTheWeightAndBaseRangesIsRejected() {
        String family = seed("edge-strategy-ranges");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":"
                + "[{\"capacityProvider\":\"FARGATE\",\"weight\":1001}]}", 400)
                .then().body("message", containsString("between 0 and 1000"));
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":"
                + "[{\"capacityProvider\":\"FARGATE\",\"weight\":1,\"base\":100001}]}", 400)
                .then().body("message", containsString("between 0 and 100000"));

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":"
                + "[{\"capacityProvider\":\"FARGATE\",\"weight\":1000,\"base\":100000}]}", 200)
                .then().body("tasks[0].capacityProviderName", equalTo("FARGATE"));
    }

    @Test
    void aStrategyOfMoreThanTwentyProvidersIsRejected() {
        String family = seed("edge-strategy-size");
        StringBuilder strategy = new StringBuilder();
        for (int i = 0; i < 21; i++) {
            strategy.append(i == 0 ? "" : ",")
                    .append("{\"capacityProvider\":\"FARGATE\",\"weight\":1}");
        }

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\","
                + NETWORK + ",\"capacityProviderStrategy\":[" + strategy + "]}", 400)
                .then().body("message", containsString("maximum of 20 capacity providers"));
    }

    @Test
    void anEmptyStrategyFallsBackToTheLaunchType() {
        String family = seed("edge-empty-strategy");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"," + NETWORK + ",\"capacityProviderStrategy\":[]}", 200)
                .then().body("tasks[0].launchType", equalTo("FARGATE"));
    }

    // ── Task shape ────────────────────────────────────────────────────────────

    @Test
    void aStoppedTaskReportsTheTimestampsAndCodesAwsReports() {
        String family = seed("edge-stopped-shape");
        String taskArn = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .jsonPath().getString("tasks[0].taskArn");
        awaitLastStatus(
                () -> call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\"" + taskArn + "\"]}", 200),
                r -> r.jsonPath().getString("tasks[0].lastStatus"), Duration.ofSeconds(10), "RUNNING");

        Response stopped = call("StopTask", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\""
                + taskArn + "\",\"reason\":\"edge\"}", 200);

        stopped.then()
                .body("task.stopCode", equalTo("UserInitiated"))
                .body("task.lastStatus", equalTo("STOPPED"));
        assertTrue(stopped.jsonPath().getDouble("task.stoppingAt") > 0,
                "stoppingAt must be reported for a task that went through STOPPING");
        assertTrue(stopped.jsonPath().getDouble("task.executionStoppedAt") > 0,
                "executionStoppedAt must be reported");
    }

    @Test
    void aFargateTaskReportsBothEphemeralStorageMembersAndZeroCpuContainers() {
        String family = seed("edge-storage-members");

        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .then()
                .body("tasks[0].ephemeralStorage.sizeInGiB", equalTo(20))
                .body("tasks[0].fargateEphemeralStorage.sizeInGiB", equalTo(20))
                // A container definition without cpu units reports zero, not nothing.
                .body("tasks[0].containers[0].cpu", equalTo("0"));
    }

    @Test
    void describeTasksReportsTagsOnlyWhenTheyAreAskedFor() {
        String family = seed("edge-describe-tags");
        String taskArn = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK
                + ",\"tags\":[{\"key\":\"owner\",\"value\":\"platform\"}]}", 200)
                .jsonPath().getString("tasks[0].taskArn");

        call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\"" + taskArn + "\"]}", 200)
                .then().body("tasks[0].tags", nullValue());

        call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\"" + taskArn
                + "\"],\"include\":[\"TAGS\"]}", 200)
                .then().body("tasks[0].tags[0].key", equalTo("owner"));
    }

    @Test
    void aTaskAlwaysReportsAnOverrideEntryPerContainer() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-overrides\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"containerDefinitions\":["
                + "{\"name\":\"app\",\"image\":\"nginx:latest\"},"
                + "{\"name\":\"sidecar\",\"image\":\"busybox\",\"essential\":false}]}", 200);

        // Nothing was overridden, and AWS still lists every container under overrides.
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"edge-overrides\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .then()
                .body("tasks[0].overrides.containerOverrides", hasSize(2))
                .body("tasks[0].overrides.containerOverrides[0].name", equalTo("app"))
                .body("tasks[0].overrides.containerOverrides[1].name", equalTo("sidecar"));
    }

    @Test
    void anAwsvpcTaskReportsTheAttachmentDetailsAwsReports() {
        String family = seed("edge-attachment-details");
        Response response = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);

        List<String> names = response.jsonPath().getList("tasks[0].attachments[0].details.name");
        assertTrue(names.containsAll(List.of("subnetId", "networkInterfaceId", "macAddress",
                        "privateDnsName", "privateIPv4Address")),
                "the attachment must carry the details AWS reports, got: " + names);
    }

    @Test
    void aCreatedServiceReportsTheDocumentedDefaults() {
        String family = seed("edge-service-defaults");

        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-defaults-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\","
                + NETWORK + "}", 200)
                .then()
                .body("service.propagateTags", equalTo("NONE"))
                .body("service.healthCheckGracePeriodSeconds", equalTo(0))
                .body("service.enableExecuteCommand", equalTo(false))
                .body("service.enableECSManagedTags", equalTo(false));
    }

    @Test
    void aServiceRoleIsOnlyPermittedWithALoadBalancerAndWithoutAwsvpc() {
        String family = seed("edge-service-role");

        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-role-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\","
                + NETWORK + ",\"role\":\"arn:aws:iam::000000000000:role/ecsServiceRole\"}", 400)
                .then().body("message", containsString("role parameter"));
    }

    // ── ListTasks filters ─────────────────────────────────────────────────────

    @Test
    void listTasksDefaultsToTheRunningTasks() {
        String family = seed("edge-list-default");
        String running = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .jsonPath().getString("tasks[0].taskArn");
        String stopped = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .jsonPath().getString("tasks[0].taskArn");
        call("StopTask", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\"" + stopped + "\"}", 200);

        // Without a desiredStatus the listing is RUNNING only, which is AWS's default filter.
        List<String> byDefault = call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\""
                + family + "\"}", 200).jsonPath().getList("taskArns");
        assertTrue(byDefault.contains(running), "a running task must be listed by default");
        assertFalse(byDefault.contains(stopped), "a stopped task must not be listed by default");

        List<String> stoppedOnly = call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\""
                + family + "\",\"desiredStatus\":\"STOPPED\"}", 200).jsonPath().getList("taskArns");
        assertTrue(stoppedOnly.contains(stopped), "STOPPED must list the stopped task");
        assertFalse(stoppedOnly.contains(running), "STOPPED must not list the running task");

        // ECS never sets a desired status of PENDING, so that filter matches nothing.
        assertTrue(call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\"" + family
                + "\",\"desiredStatus\":\"PENDING\"}", 200)
                .jsonPath().getList("taskArns").isEmpty(), "PENDING must match nothing");
    }

    @Test
    void listTasksFiltersByLaunchTypeAndStartedBy() {
        String family = seed("edge-list-filters");
        String tagged = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK
                + ",\"startedBy\":\"edge-batch-7\"}", 200)
                .jsonPath().getString("tasks[0].taskArn");

        assertTrue(call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\"" + family
                + "\",\"launchType\":\"FARGATE\"}", 200)
                .jsonPath().getList("taskArns").contains(tagged));
        assertTrue(call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\"" + family
                + "\",\"launchType\":\"EC2\"}", 200)
                .jsonPath().getList("taskArns").isEmpty(), "no task here runs on EC2");

        assertTrue(call("ListTasks", "{\"startedBy\":\"edge-batch-7\"}", 200)
                .jsonPath().getList("taskArns").contains(tagged));
        // The cluster scopes the listing rather than filtering it, so it pairs with startedBy.
        assertTrue(call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"startedBy\":\"edge-batch-7\"}", 200)
                .jsonPath().getList("taskArns").contains(tagged));
        // Any other filter alongside startedBy is still refused.
        call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\"" + family
                + "\",\"startedBy\":\"edge-batch-7\"}", 400)
                .then().body("message", containsString("only filter"));
    }

    @Test
    void listTasksPaginates() {
        String family = seed("edge-list-paging");
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"count\":3,\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);

        Response first = call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\"" + family
                + "\",\"maxResults\":2}", 200);
        first.then().body("taskArns", hasSize(2));
        String token = first.jsonPath().getString("nextToken");
        assertTrue(token != null && !token.isBlank(), "a truncated listing must return a token");

        Response second = call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"family\":\"" + family
                + "\",\"maxResults\":2,\"nextToken\":\"" + token + "\"}", 200);
        second.then().body("taskArns", hasSize(1));
        assertEquals(null, second.jsonPath().getString("nextToken"),
                "the last page carries no token");
    }

    @Test
    void listTasksTakesTheServiceNameOrItsArn() {
        String family = seed("edge-list-service");
        String serviceArn = call("CreateService", "{\"cluster\":\"" + CLUSTER
                + "\",\"serviceName\":\"edge-list-svc\",\"taskDefinition\":\"" + family
                + "\",\"desiredCount\":1,\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .jsonPath().getString("service.serviceArn");
        String idleArn = call("CreateService", "{\"cluster\":\"" + CLUSTER
                + "\",\"serviceName\":\"edge-list-idle-svc\",\"taskDefinition\":\"" + family
                + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .jsonPath().getString("service.serviceArn");

        // The reconciler launches the service's task on its own schedule.
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200))
                .until(() -> listTaskArns("edge-list-svc").size() == 1);
        List<String> byName = listTaskArns("edge-list-svc");

        assertEquals(byName, listTaskArns(serviceArn), "the service ARN must select the same task");
        assertEquals(byName, listTaskArns(serviceArn.replace("service/" + CLUSTER + "/", "service/")),
                "the old service/<name> ARN format must select it too");
        assertEquals(List.of(), listTaskArns(idleArn),
                "another service's ARN must not select this service's task");
    }

    private static List<String> listTaskArns(String serviceName) {
        return call("ListTasks", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"" + serviceName
                + "\"}", 200).jsonPath().getList("taskArns");
    }

    @Test
    void onlyTheDocumentedUpdatesRollTheServiceDeployment() {
        String family = seed("edge-update-rolls");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-roll-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\","
                + NETWORK + "}", 200);

        String initial = deploymentId("edge-roll-svc");

        // desiredCount and the exec switch are documented as not triggering a deployment.
        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-roll-svc\","
                + "\"desiredCount\":0,\"enableExecuteCommand\":true}", 200);
        assertEquals(initial, deploymentId("edge-roll-svc"),
                "desiredCount and enableExecuteCommand must not roll the deployment");

        // A changed network configuration starts new tasks, so it rolls.
        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-roll-svc\","
                + "\"networkConfiguration\":{\"awsvpcConfiguration\":{\"subnets\":"
                + "[\"" + Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000") + "\"]}}}", 200);
        assertNotEquals(initial, deploymentId("edge-roll-svc"),
                "a changed network configuration must roll the deployment");

        // platformVersion is documented as triggering a deployment, but only where it changes:
        // LATEST on a service already running the version LATEST resolves to is not a change.
        String rolled = deploymentId("edge-roll-svc");
        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-roll-svc\","
                + "\"platformVersion\":\"LATEST\"}", 200);
        assertEquals(rolled, deploymentId("edge-roll-svc"),
                "LATEST on a service already at the resolved version must not roll the deployment");

        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-roll-svc\","
                + "\"platformVersion\":\"1.3.0\"}", 200)
                .then().body("service.platformVersion", equalTo("1.3.0"));
        assertNotEquals(rolled, deploymentId("edge-roll-svc"),
                "a changed platformVersion must roll the deployment");
    }

    @Test
    void anUpdateReplacesOnlyTheMembersItNames() {
        String family = seed("edge-update-members");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-members-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,\"launchType\":\"FARGATE\","
                + NETWORK + ",\"placementConstraints\":[{\"type\":\"distinctInstance\"}]}", 200)
                .then().body("service.placementConstraints[0].type", equalTo("distinctInstance"));

        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-members-svc\","
                + "\"placementStrategy\":[{\"type\":\"spread\","
                + "\"field\":\"attribute:ecs.availability-zone\"}]}", 200)
                .then().body("service.placementStrategy[0].type", equalTo("spread"))
                .body("service.placementConstraints[0].type", equalTo("distinctInstance"));

        call("DescribeServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"services\":[\"edge-members-svc\"]}", 200)
                .then().body("services[0].placementConstraints[0].type", equalTo("distinctInstance"))
                .body("services[0].placementStrategy[0].type", equalTo("spread"));

        // A member the update does name is replaced outright, which is how an empty array clears it.
        call("UpdateService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-members-svc\","
                + "\"placementConstraints\":[]}", 200)
                .then().body("service.placementConstraints", hasSize(0))
                .body("service.placementStrategy[0].type", equalTo("spread"));
    }

    private static String deploymentId(String serviceName) {
        return call("DescribeServices", "{\"cluster\":\"" + CLUSTER + "\",\"services\":[\""
                + serviceName + "\"]}", 200)
                .jsonPath().getString("services[0].deployments[0].id");
    }

    // ── Task definition lifecycle ─────────────────────────────────────────────

    @Test
    void aDeletedRevisionStaysDescribableAsDeleteInProgress() {
        registerSize("edge-delete-lifecycle", "256", "512", 200);

        // Deleting before deregistering is refused, and a family without a revision is not a
        // reference this API takes.
        call("DeleteTaskDefinitions", "{\"taskDefinitions\":[\"edge-delete-lifecycle:1\"]}", 400)
                .then().body("message", containsString("INACTIVE"));
        call("DeregisterTaskDefinition", "{\"taskDefinition\":\"edge-delete-lifecycle:1\"}", 200)
                .then().body("taskDefinition.status", equalTo("INACTIVE"));
        call("DeleteTaskDefinitions", "{\"taskDefinitions\":[\"edge-delete-lifecycle\"]}", 400)
                .then().body("message", containsString("revision"));

        call("DeleteTaskDefinitions", "{\"taskDefinitions\":[\"edge-delete-lifecycle:1\"]}", 200)
                .then().body("taskDefinitions[0].status", equalTo("DELETE_IN_PROGRESS"));

        // The revision is still describable, and carries the lifecycle timestamps.
        Response described = call("DescribeTaskDefinition",
                "{\"taskDefinition\":\"edge-delete-lifecycle:1\"}", 200);
        described.then().body("taskDefinition.status", equalTo("DELETE_IN_PROGRESS"));
        assertTrue(described.jsonPath().getDouble("taskDefinition.deregisteredAt") > 0,
                "a deregistered revision reports deregisteredAt");
        assertTrue(described.jsonPath().getDouble("taskDefinition.deleteRequestedAt") > 0,
                "a revision being deleted reports deleteRequestedAt");

        // And it can no longer start anything new.
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"edge-delete-lifecycle:1\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 400)
                .then().body("message", containsString("being deleted"));
    }

    @Test
    void listTaskDefinitionsDefaultsToActiveAndOrdersByRevision() {
        for (int i = 0; i < 11; i++) {
            registerSize("edge-list-td", "256", "512", 200);
        }
        call("DeregisterTaskDefinition", "{\"taskDefinition\":\"edge-list-td:1\"}", 200);

        List<String> active = call("ListTaskDefinitions",
                "{\"familyPrefix\":\"edge-list-td\"}", 200).jsonPath().getList("taskDefinitionArns");
        assertFalse(active.stream().anyMatch(arn -> arn.endsWith("edge-list-td:1")),
                "a deregistered revision is not listed by default");
        // Ascending by revision, so revision 11 comes after revision 2 rather than before it.
        assertTrue(active.getFirst().endsWith(":2"), "the lowest active revision comes first: " + active);
        assertTrue(active.getLast().endsWith(":11"), "the newest revision comes last: " + active);

        List<String> descending = call("ListTaskDefinitions",
                "{\"familyPrefix\":\"edge-list-td\",\"sort\":\"DESC\"}", 200)
                .jsonPath().getList("taskDefinitionArns");
        assertTrue(descending.getFirst().endsWith(":11"), "DESC lists the newest first: " + descending);

        List<String> inactive = call("ListTaskDefinitions",
                "{\"familyPrefix\":\"edge-list-td\",\"status\":\"INACTIVE\"}", 200)
                .jsonPath().getList("taskDefinitionArns");
        assertEquals(1, inactive.size(), "only the deregistered revision is INACTIVE");

        Response firstPage = call("ListTaskDefinitions",
                "{\"familyPrefix\":\"edge-list-td\",\"maxResults\":3}", 200);
        firstPage.then().body("taskDefinitionArns", hasSize(3));
        assertTrue(firstPage.jsonPath().getString("nextToken") != null,
                "a truncated listing returns a token");
    }

    @Test
    void listServicesFiltersAndPagesTheWayAwsDoes() {
        String family = seed("edge-list-services");
        for (int i = 0; i < 12; i++) {
            call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-svc-" + i
                    + "\",\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,"
                    + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);
        }

        // ListServices pages ten at a time by default, unlike the other listings.
        Response defaultPage = call("ListServices", "{\"cluster\":\"" + CLUSTER + "\"}", 200);
        defaultPage.then().body("serviceArns", hasSize(10));
        assertTrue(defaultPage.jsonPath().getString("nextToken") != null,
                "a truncated listing returns a token");

        assertTrue(call("ListServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"launchType\":\"EC2\",\"maxResults\":100}", 200)
                .jsonPath().getList("serviceArns").isEmpty(), "no service here runs on EC2");
        assertFalse(call("ListServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"launchType\":\"FARGATE\",\"maxResults\":100}", 200)
                .jsonPath().getList("serviceArns").isEmpty(), "the Fargate services are listed");
        assertTrue(call("ListServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"schedulingStrategy\":\"DAEMON\",\"maxResults\":100}", 200)
                .jsonPath().getList("serviceArns").isEmpty(), "none of these are daemons");
    }

    @Test
    void listTaskDefinitionFamiliesFiltersByWhetherARevisionIsActive() {
        registerSize("edge-family-active", "256", "512", 200);
        registerSize("edge-family-gone", "256", "512", 200);
        call("DeregisterTaskDefinition", "{\"taskDefinition\":\"edge-family-gone:1\"}", 200);

        // Both are listed without a status, which is AWS's default.
        List<String> all = call("ListTaskDefinitionFamilies",
                "{\"familyPrefix\":\"edge-family-\",\"maxResults\":100}", 200)
                .jsonPath().getList("families");
        assertTrue(all.containsAll(List.of("edge-family-active", "edge-family-gone")), all.toString());

        assertEquals(List.of("edge-family-active"), call("ListTaskDefinitionFamilies",
                "{\"familyPrefix\":\"edge-family-\",\"status\":\"ACTIVE\",\"maxResults\":100}", 200)
                .jsonPath().getList("families"));
        assertEquals(List.of("edge-family-gone"), call("ListTaskDefinitionFamilies",
                "{\"familyPrefix\":\"edge-family-\",\"status\":\"INACTIVE\",\"maxResults\":100}", 200)
                .jsonPath().getList("families"));
    }

    @Test
    void describeClustersWithholdsEverythingTheIncludeDidNotAskFor() {
        String cluster = "edge-include-cluster";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\","
                + "\"settings\":[{\"name\":\"containerInsights\",\"value\":\"enabled\"}],"
                + "\"tags\":[{\"key\":\"team\",\"value\":\"platform\"}],"
                + "\"configuration\":{\"executeCommandConfiguration\":{\"logging\":\"DEFAULT\"}}}", 200);

        Response bare = call("DescribeClusters", "{\"clusters\":[\"" + cluster + "\"]}", 200);
        bare.then()
                .body("clusters[0].clusterName", equalTo(cluster))
                .body("clusters[0].settings", nullValue())
                .body("clusters[0].tags", nullValue())
                .body("clusters[0].statistics", nullValue())
                .body("clusters[0].attachments", nullValue())
                .body("clusters[0].configuration", nullValue());

        call("DescribeClusters", "{\"clusters\":[\"" + cluster + "\"],"
                + "\"include\":[\"SETTINGS\",\"TAGS\",\"STATISTICS\",\"ATTACHMENTS\",\"CONFIGURATIONS\"]}", 200)
                .then()
                .body("clusters[0].settings", hasSize(1))
                .body("clusters[0].tags", hasSize(1))
                .body("clusters[0].attachments", hasSize(0))
                .body("clusters[0].configuration.executeCommandConfiguration.logging", equalTo("DEFAULT"))
                .body("clusters[0].statistics", hasSize(8))
                .body("clusters[0].statistics.find { it.name == 'runningFargateTasksCount' }.value",
                        equalTo("0"));

        call("DescribeClusters", "{\"clusters\":[\"" + cluster + "\"],\"include\":[\"NOPE\"]}", 400);
    }

    @Test
    void describeClustersReportsAnUnknownClusterAsMissingRatherThanDroppingIt() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);

        call("DescribeClusters", "{\"clusters\":[\"" + CLUSTER + "\",\"edge-no-such-cluster\"]}", 200)
                .then()
                .body("clusters", hasSize(1))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("MISSING"))
                .body("failures[0].arn", containsString("cluster/edge-no-such-cluster"));
    }

    @Test
    void describeTasksReportsAnUnknownTaskAsMissingRatherThanDroppingIt() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);

        call("DescribeTasks", "{\"cluster\":\"" + CLUSTER + "\",\"tasks\":[\"00000000000000000000000000000000\"]}", 200)
                .then()
                .body("tasks", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("MISSING"));
    }

    @Test
    void listClustersPagesTheWayAwsDoes() {
        for (int i = 0; i < 3; i++) {
            call("CreateCluster", "{\"clusterName\":\"edge-page-cluster-" + i + "\"}", 200);
        }

        Response first = call("ListClusters", "{\"maxResults\":1}", 200);
        first.then().body("clusterArns", hasSize(1)).body("nextToken", notNullValue());

        String token = first.jsonPath().getString("nextToken");
        Response second = call("ListClusters", "{\"maxResults\":1,\"nextToken\":\"" + token + "\"}", 200);
        second.then().body("clusterArns", hasSize(1));
        assertNotEquals(first.jsonPath().getString("clusterArns[0]"),
                second.jsonPath().getString("clusterArns[0]"));

        // No maxResults pages a hundred at a time, so a handful of clusters comes back whole.
        call("ListClusters", "{}", 200).then().body("nextToken", nullValue());
    }

    @Test
    void clusterStatisticsCountRunningFargateTasks() {
        String cluster = "edge-stats-cluster";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        registerSize("edge-stats", "256", "512", 200);
        String taskArn = call("RunTask", "{\"cluster\":\"" + cluster + "\",\"taskDefinition\":\"edge-stats\","
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200)
                .jsonPath().getString("tasks[0].taskArn");
        awaitLastStatus(
                () -> call("DescribeTasks", "{\"cluster\":\"" + cluster + "\",\"tasks\":[\"" + taskArn + "\"]}", 200),
                r -> r.jsonPath().getString("tasks[0].lastStatus"), Duration.ofSeconds(10), "RUNNING");

        List<Map<String, String>> statistics = call("DescribeClusters",
                "{\"clusters\":[\"" + cluster + "\"],\"include\":[\"STATISTICS\"]}", 200)
                .jsonPath().getList("clusters[0].statistics");

        assertEquals("1", statistics.stream()
                .filter(s -> "runningFargateTasksCount".equals(s.get("name")))
                .findFirst().orElseThrow().get("value"));
        assertEquals("0", statistics.stream()
                .filter(s -> "runningEC2TasksCount".equals(s.get("name")))
                .findFirst().orElseThrow().get("value"));
    }

    // ── Task sets ─────────────────────────────────────────────────────────────

    /** Creates an EXTERNAL-controller service, which is the only kind that can hold task sets. */
    private static String seedExternalService(String name) {
        String family = seed(name + "-td");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"" + name + "\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":3,"
                + "\"deploymentController\":{\"type\":\"EXTERNAL\"},"
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);
        return family;
    }

    @Test
    void aServiceAndItsTaskSetsTakeNoClusterOfAnotherRegion() {
        String otherClusterArn = given().contentType(CT).header("X-Amz-Target", TARGET + "CreateCluster")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260215/us-west-2/ecs/aws4_request, "
                        + "SignedHeaders=host, Signature=abc")
                .body("{\"clusterName\":\"" + CLUSTER + "\"}")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("cluster.clusterArn");
        assertEquals("arn:aws:ecs:us-west-2:000000000000:cluster/" + CLUSTER, otherClusterArn);
        String family = seedExternalService("edge-taskset-region");
        String taskSetArns = "arn:aws:ecs:us-east-1:000000000000:task-set/" + CLUSTER + "/edge-taskset-region/";

        String members = ",\"taskDefinition\":\"" + family + "\",\"cluster\":\"" + otherClusterArn + "\"}";
        call("CreateService", "{\"serviceName\":\"edge-taskset-other\"" + members, 400)
                .then().body("message", equalTo("Invalid Region in ARN"));
        call("CreateTaskSet", "{\"service\":\"edge-taskset-region\"" + members, 400)
                .then().body("message", equalTo("Invalid Region in ARN"));
        call("DescribeTaskSets", "{\"cluster\":\"" + otherClusterArn + "\",\"service\":\"edge-taskset-region\"}", 400)
                .then().body("message", equalTo("Invalid Region in ARN"));
        Response created = call("CreateTaskSet", "{\"cluster\":\"" + CLUSTER
                + "\",\"service\":\"edge-taskset-region\",\"taskDefinition\":\"" + family + "\"}", 200);
        created.then().body("taskSet.taskSetArn", equalTo(taskSetArns + created.jsonPath().getString("taskSet.id")));
        call("DescribeTaskSets", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-region\","
                + "\"taskSets\":[\"ecs-svc/0000000000000000001\"]}", 200)
                .then().body("failures[0].arn", equalTo(taskSetArns + "ecs-svc/0000000000000000001"));
    }

    @Test
    void aTaskSetNeedsAServiceThatUsesAnExternalDeploymentController() {
        String family = seed("edge-rolling-td");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-rolling-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":1,"
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);

        call("CreateTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-rolling-svc\","
                + "\"taskDefinition\":\"" + family + "\"}", 400)
                .then().body("message", containsString("EXTERNAL"));
    }

    @Test
    void aTaskSetRoundTripsItsMembersAndComputesItsDesiredCount() {
        String family = seedExternalService("edge-taskset-svc");

        Response created = call("CreateTaskSet", "{\"cluster\":\"" + CLUSTER
                + "\",\"service\":\"edge-taskset-svc\",\"taskDefinition\":\"" + family + "\","
                + "\"launchType\":\"FARGATE\",\"externalId\":\"d-EXAMPLE\","
                + "\"scale\":{\"value\":50,\"unit\":\"PERCENT\"},"
                + "\"networkConfiguration\":{\"awsvpcConfiguration\":{\"subnets\":"
                + "[\"" + Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000") + "\"]}},"
                + "\"loadBalancers\":[{\"targetGroupArn\":\"arn:aws:elasticloadbalancing:us-east-1:"
                + "000000000000:targetgroup/tg/1\",\"containerName\":\"app\",\"containerPort\":80}],"
                + "\"tags\":[{\"key\":\"team\",\"value\":\"platform\"}]}", 200);

        created.then()
                .body("taskSet.status", equalTo("ACTIVE"))
                .body("taskSet.launchType", equalTo("FARGATE"))
                .body("taskSet.platformVersion", equalTo("1.4.0"))
                .body("taskSet.platformFamily", equalTo("Linux"))
                .body("taskSet.externalId", equalTo("d-EXAMPLE"))
                .body("taskSet.scale.value", equalTo(50.0f))
                .body("taskSet.scale.unit", equalTo("PERCENT"))
                // 3 desired at 50 percent is 1.5, and AWS always rounds the computed count up.
                .body("taskSet.computedDesiredCount", equalTo(2))
                // Floci places no tasks for a task set, so it is steady rather than for ever
                // stabilising towards a count that nothing will ever reach.
                .body("taskSet.stabilityStatus", equalTo("STEADY_STATE"))
                .body("taskSet.stabilityStatusAt", notNullValue())
                .body("taskSet.networkConfiguration.awsvpcConfiguration.subnets", hasSize(1))
                .body("taskSet.loadBalancers[0].containerPort", equalTo(80));

        String id = created.jsonPath().getString("taskSet.id");
        String taskSetArns = "arn:aws:ecs:us-east-1:000000000000:task-set/" + CLUSTER + "/edge-taskset-svc/";
        created.then().body("taskSet.taskSetArn", equalTo(taskSetArns + id));

        // A task set the service doesn't have is reported MISSING under the ARN it would have had.
        call("DescribeTaskSets", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-svc\","
                + "\"taskSets\":[\"ecs-svc/0000000000000000000\"]}", 200)
                .then()
                .body("taskSets", hasSize(0))
                .body("failures[0].arn", equalTo(taskSetArns + "ecs-svc/0000000000000000000"))
                .body("failures[0].reason", equalTo("MISSING"));

        // Tags come back from DescribeTaskSets only when the request asks for them.
        call("DescribeTaskSets", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-svc\"}", 200)
                .then()
                .body("taskSets[0].tags", nullValue())
                .body("taskSets[0].stabilityStatus", equalTo("STEADY_STATE"));
        call("DescribeTaskSets", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-svc\","
                + "\"include\":[\"TAGS\"]}", 200)
                .then().body("taskSets[0].tags", hasSize(1));

        // A scale change recomputes the desired count.
        call("UpdateTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-svc\","
                + "\"taskSet\":\"" + id + "\",\"scale\":{\"value\":100,\"unit\":\"PERCENT\"}}", 200)
                .then()
                .body("taskSet.computedDesiredCount", equalTo(3))
                .body("taskSet.stabilityStatus", equalTo("STEADY_STATE"));

        // Deleting a task set that has not been scaled to zero needs force.
        call("DeleteTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-svc\","
                + "\"taskSet\":\"" + id + "\"}", 400)
                .then().body("message", containsString("scaled down to zero"));
        call("DeleteTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-svc\","
                + "\"taskSet\":\"" + id + "\",\"force\":true}", 200)
                .then().body("taskSet.status", equalTo("DRAINING"));
    }

    @Test
    void describeTaskSetsReportsAnUnknownTaskSetAsMissing() {
        seedExternalService("edge-taskset-missing");

        call("DescribeTaskSets", "{\"cluster\":\"" + CLUSTER + "\","
                + "\"service\":\"edge-taskset-missing\",\"taskSets\":[\"ecs-svc/nope\"]}", 200)
                .then()
                .body("taskSets", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("MISSING"));

        call("UpdateTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-missing\","
                + "\"taskSet\":\"ecs-svc/nope\",\"scale\":{\"value\":100,\"unit\":\"PERCENT\"}}", 400)
                .then().body("__type", containsString("TaskSetNotFoundException"));
    }

    @Test
    void aTaskSetCannotNameBothALaunchTypeAndACapacityProviderStrategy() {
        String family = seedExternalService("edge-taskset-both");

        call("CreateTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-taskset-both\","
                + "\"taskDefinition\":\"" + family + "\",\"launchType\":\"FARGATE\","
                + "\"capacityProviderStrategy\":[{\"capacityProvider\":\"FARGATE_SPOT\",\"weight\":1}]}", 400)
                .then().body("message", containsString("capacity provider strategy"));
    }

    // ── Account settings and attributes ───────────────────────────────────────

    @Test
    void accountSettingsAreValidatedPerName() {
        call("PutAccountSetting", "{\"name\":\"nonsenseSetting\",\"value\":\"enabled\"}", 400)
                .then().body("message", containsString("Invalid account setting name"));
        call("PutAccountSetting", "{\"name\":\"containerInsights\",\"value\":\"maybe\"}", 400)
                .then().body("message", containsString("Invalid value"));

        // Two settings are not opt-in flags: a wait period in days and a log delivery mode.
        call("PutAccountSetting", "{\"name\":\"fargateTaskRetirementWaitPeriod\",\"value\":\"14\"}", 200);
        call("PutAccountSetting", "{\"name\":\"fargateTaskRetirementWaitPeriod\",\"value\":\"3\"}", 400);
        call("PutAccountSetting", "{\"name\":\"defaultLogDriverMode\",\"value\":\"blocking\"}", 200);
        call("PutAccountSetting", "{\"name\":\"defaultLogDriverMode\",\"value\":\"enabled\"}", 400);
        // enhanced is a containerInsights value only.
        call("PutAccountSetting", "{\"name\":\"containerInsights\",\"value\":\"enhanced\"}", 200);
        call("PutAccountSetting", "{\"name\":\"awsvpcTrunking\",\"value\":\"enhanced\"}", 400);
    }

    @Test
    void anAccountSettingReportsItsPrincipalAndType() {
        call("PutAccountSetting", "{\"name\":\"awsvpcTrunking\",\"value\":\"enabled\","
                + "\"principalArn\":\"arn:aws:iam::000000000000:user/edge\"}", 200)
                .then()
                .body("setting.name", equalTo("awsvpcTrunking"))
                .body("setting.value", equalTo("enabled"))
                .body("setting.principalArn", equalTo("arn:aws:iam::000000000000:user/edge"))
                .body("setting.type", equalTo("user"));

        // A principal sees only what it set; effectiveSettings fills in the rest.
        call("ListAccountSettings", "{\"principalArn\":\"arn:aws:iam::000000000000:user/edge\","
                + "\"name\":\"containerInsights\"}", 200)
                .then().body("settings", hasSize(0));
        call("ListAccountSettings", "{\"principalArn\":\"arn:aws:iam::000000000000:user/edge\","
                + "\"name\":\"containerInsights\",\"effectiveSettings\":true}", 200)
                .then().body("settings", hasSize(1));

        // GuardDuty owns its setting on the account's behalf.
        call("ListAccountSettings", "{\"name\":\"guardDutyActivate\",\"effectiveSettings\":true}", 200)
                .then().body("settings[0].type", equalTo("aws_managed"));
    }

    @Test
    void effectiveAccountSettingsFallBackToTheAccountDefaultThenTheBuiltIn() {
        String principal = "arn:aws:iam::000000000000:user/edge-fallback";

        // Untouched, the built-in default applies.
        call("ListAccountSettings", "{\"principalArn\":\"" + principal + "\","
                + "\"name\":\"awsvpcTrunking\",\"effectiveSettings\":true}", 200)
                .then().body("settings[0].value", equalTo("disabled"));

        // The account default lives on the root user, which is where AWS keeps it too.
        call("PutAccountSettingDefault", "{\"name\":\"awsvpcTrunking\",\"value\":\"enabled\"}", 200)
                .then().body("setting.principalArn", containsString(":root"));
        call("ListAccountSettings", "{\"principalArn\":\"" + principal + "\","
                + "\"name\":\"awsvpcTrunking\",\"effectiveSettings\":true}", 200)
                .then().body("settings[0].value", equalTo("enabled"));

        // The principal's own setting wins over the account default.
        call("PutAccountSetting", "{\"name\":\"awsvpcTrunking\",\"value\":\"disabled\","
                + "\"principalArn\":\"" + principal + "\"}", 200);
        call("ListAccountSettings", "{\"principalArn\":\"" + principal + "\","
                + "\"name\":\"awsvpcTrunking\",\"effectiveSettings\":true}", 200)
                .then().body("settings[0].value", equalTo("disabled"));

        // Deleting it falls back to the account default again.
        call("DeleteAccountSetting", "{\"name\":\"awsvpcTrunking\",\"principalArn\":\""
                + principal + "\"}", 200)
                .then().body("setting.value", equalTo("disabled"));
        call("ListAccountSettings", "{\"principalArn\":\"" + principal + "\","
                + "\"name\":\"awsvpcTrunking\",\"effectiveSettings\":true}", 200)
                .then().body("settings[0].value", equalTo("enabled"));

        // The full effective listing is eleven settings, which pages ten at a time.
        Response page = call("ListAccountSettings",
                "{\"principalArn\":\"" + principal + "\",\"effectiveSettings\":true}", 200);
        page.then().body("settings", hasSize(10)).body("nextToken", notNullValue());
        call("ListAccountSettings", "{\"principalArn\":\"" + principal + "\","
                + "\"effectiveSettings\":true,\"nextToken\":\"" + page.jsonPath().getString("nextToken")
                + "\"}", 200)
                .then().body("settings", hasSize(1)).body("nextToken", nullValue());
    }

    @Test
    void attributesAreScopedToTheirClusterAndNeedARegisteredTarget() {
        String cluster = "edge-attr-cluster";
        String other = "edge-attr-other";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        call("CreateCluster", "{\"clusterName\":\"" + other + "\"}", 200);

        String instance = call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\"}", 200)
                .jsonPath().getString("containerInstance.containerInstanceArn");

        // An attribute on a target the cluster does not have is a TargetNotFoundException.
        call("PutAttributes", "{\"cluster\":\"" + cluster + "\",\"attributes\":"
                + "[{\"name\":\"stack\",\"value\":\"prod\",\"targetType\":\"container-instance\","
                + "\"targetId\":\"nope\"}]}", 400)
                .then().body("__type", containsString("TargetNotFoundException"));

        call("PutAttributes", "{\"cluster\":\"" + cluster + "\",\"attributes\":"
                + "[{\"name\":\"stack\",\"value\":\"prod\",\"targetType\":\"container-instance\","
                + "\"targetId\":\"" + instance + "\"}]}", 200)
                .then().body("attributes", hasSize(1));

        // targetType is required, and container-instance is its only value.
        call("ListAttributes", "{\"cluster\":\"" + cluster + "\"}", 400)
                .then().body("message", containsString("targetType"));
        call("ListAttributes", "{\"cluster\":\"" + cluster + "\",\"targetType\":\"task\"}", 400);

        call("ListAttributes", "{\"cluster\":\"" + cluster + "\","
                + "\"targetType\":\"container-instance\"}", 200)
                .then().body("attributes.find { it.name == 'stack' }.value", equalTo("prod"));

        // The other cluster never sees it.
        call("ListAttributes", "{\"cluster\":\"" + other + "\","
                + "\"targetType\":\"container-instance\"}", 200)
                .then().body("attributes.findAll { it.name == 'stack' }", hasSize(0));
    }

    @Test
    void aTargetTakesAtMostTenCustomAttributes() {
        String cluster = "edge-attr-limit";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        String instance = call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\"}", 200)
                .jsonPath().getString("containerInstance.containerInstanceArn");

        StringBuilder ten = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            if (i > 0) { ten.append(','); }
            ten.append("{\"name\":\"a").append(i).append("\",\"value\":\"v\",")
                    .append("\"targetType\":\"container-instance\",\"targetId\":\"")
                    .append(instance).append("\"}");
        }
        call("PutAttributes", "{\"cluster\":\"" + cluster + "\",\"attributes\":[" + ten + "]}", 200);

        call("PutAttributes", "{\"cluster\":\"" + cluster + "\",\"attributes\":"
                + "[{\"name\":\"a10\",\"value\":\"v\",\"targetType\":\"container-instance\","
                + "\"targetId\":\"" + instance + "\"}]}", 400)
                .then().body("__type", containsString("AttributeLimitExceededException"));
    }

    // ── Container instances ───────────────────────────────────────────────────

    @Test
    void aRegisteredContainerInstanceReportsWhatTheAgentSent() {
        String cluster = "edge-ci-register";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);

        call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\","
                + "\"versionInfo\":{\"agentVersion\":\"1.79.0\",\"agentHash\":\"abc1234\","
                + "\"dockerVersion\":\"DockerVersion: 24.0.5\"},"
                + "\"totalResources\":[{\"name\":\"CPU\",\"type\":\"INTEGER\",\"integerValue\":4096},"
                + "{\"name\":\"MEMORY\",\"type\":\"INTEGER\",\"integerValue\":7482}],"
                + "\"tags\":[{\"key\":\"fleet\",\"value\":\"batch\"}]}", 200)
                .then()
                .body("containerInstance.status", equalTo("ACTIVE"))
                .body("containerInstance.registeredAt", notNullValue())
                .body("containerInstance.version", equalTo(1))
                // versionInfo is where the agent version lives; there is no top-level agentVersion.
                .body("containerInstance.agentVersion", nullValue())
                .body("containerInstance.versionInfo.agentVersion", equalTo("1.79.0"))
                .body("containerInstance.versionInfo.dockerVersion", equalTo("DockerVersion: 24.0.5"))
                .body("containerInstance.registeredResources", hasSize(2))
                .body("containerInstance.remainingResources", hasSize(2))
                .body("containerInstance.tags", hasSize(1));

        call("DescribeClusters", "{\"clusters\":[\"" + cluster + "\"]}", 200)
                .then().body("clusters[0].registeredContainerInstancesCount", equalTo(1));
    }

    @Test
    void aDeregisteredContainerInstanceStaysDescribableAsInactive() {
        String cluster = "edge-ci-deregister";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        String instance = call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\"}", 200)
                .jsonPath().getString("containerInstance.containerInstanceArn");

        call("DeregisterContainerInstance", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstance\":\"" + instance + "\"}", 200)
                .then().body("containerInstance.status", equalTo("INACTIVE"));

        // AWS keeps answering a describe for a deregistered instance.
        call("DescribeContainerInstances", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"" + instance + "\"]}", 200)
                .then()
                .body("containerInstances", hasSize(1))
                .body("containerInstances[0].status", equalTo("INACTIVE"));

        // The default listing excludes it, and only ACTIVE and DRAINING instances are registered.
        call("ListContainerInstances", "{\"cluster\":\"" + cluster + "\"}", 200)
                .then().body("containerInstanceArns", hasSize(0));
        call("DescribeClusters", "{\"clusters\":[\"" + cluster + "\"]}", 200)
                .then().body("clusters[0].registeredContainerInstancesCount", equalTo(0));
    }

    @Test
    void containerInstanceStateOnlyMovesBetweenActiveAndDraining() {
        String cluster = "edge-ci-state";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        String instance = call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\"}", 200)
                .jsonPath().getString("containerInstance.containerInstanceArn");

        call("UpdateContainerInstancesState", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"" + instance + "\"],\"status\":\"REGISTERING\"}", 400)
                .then().body("message", containsString("ACTIVE and DRAINING"));

        call("UpdateContainerInstancesState", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"" + instance + "\"],\"status\":\"DRAINING\"}", 200)
                .then().body("containerInstances[0].status", equalTo("DRAINING"));

        // A DRAINING instance is not ACTIVE, so it cannot be set to DRAINING again.
        call("UpdateContainerInstancesState", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"" + instance + "\"],\"status\":\"DRAINING\"}", 400)
                .then().body("message", containsString("must be ACTIVE"));

        // A DRAINING instance still counts as registered and still lists by default.
        call("ListContainerInstances", "{\"cluster\":\"" + cluster + "\"}", 200)
                .then().body("containerInstanceArns", hasSize(1));
        call("ListContainerInstances", "{\"cluster\":\"" + cluster + "\",\"status\":\"ACTIVE\"}", 200)
                .then().body("containerInstanceArns", hasSize(0));
        call("ListContainerInstances", "{\"cluster\":\"" + cluster + "\",\"status\":\"nonsense\"}", 400);

        call("UpdateContainerInstancesState", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"" + instance + "\"],\"status\":\"ACTIVE\"}", 200)
                .then().body("containerInstances[0].status", equalTo("ACTIVE"));
    }

    @Test
    void anUnknownContainerInstanceIsAFailureNotAnError() {
        String cluster = "edge-ci-missing";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);

        call("DescribeContainerInstances", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"no-such-instance\"]}", 200)
                .then()
                .body("containerInstances", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("MISSING"));

        call("UpdateContainerInstancesState", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstances\":[\"no-such-instance\"],\"status\":\"DRAINING\"}", 200)
                .then()
                .body("containerInstances", hasSize(0))
                .body("failures[0].reason", equalTo("MISSING"));
    }

    // ── Derived compatibilities and requiresAttributes ────────────────────────

    @Test
    void compatibilitiesAreDerivedFromTheDefinitionNotJustEchoed() {
        // Fargate-valid but never asked for FARGATE: ECS still reports the launch types it works on.
        call("RegisterTaskDefinition", "{\"family\":\"edge-compat-implicit\",\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\",\"containerDefinitions\":"
                + "[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 200)
                .then().body("taskDefinition.compatibilities", equalTo(List.of("EC2", "FARGATE")));

        // awsvpc rules out EXTERNAL; bridge rules out FARGATE and allows EXTERNAL.
        call("RegisterTaskDefinition", "{\"family\":\"edge-compat-bridge\",\"networkMode\":\"bridge\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\",\"memory\":128}]}", 200)
                .then().body("taskDefinition.compatibilities", equalTo(List.of("EC2", "EXTERNAL")));

        // awsvpc without a Fargate size pair is EC2 only.
        call("RegisterTaskDefinition", "{\"family\":\"edge-compat-nosize\",\"networkMode\":\"awsvpc\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\",\"memory\":128}]}", 200)
                .then().body("taskDefinition.compatibilities", equalTo(List.of("EC2")));
    }

    @Test
    void requiresAttributesNamesTheCapabilitiesTheDefinitionUses() {
        call("RegisterTaskDefinition", "{\"family\":\"edge-attrs\",\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\","
                + "\"taskRoleArn\":\"arn:aws:iam::000000000000:role/task\","
                + "\"containerDefinitions\":[{\"name\":\"app\","
                + "\"image\":\"000000000000.dkr.ecr.us-east-1.amazonaws.com/app:1\","
                + "\"logConfiguration\":{\"logDriver\":\"awslogs\",\"options\":{}}}]}", 200)
                .then()
                .body("taskDefinition.requiresAttributes.name", hasItems(
                        "com.amazonaws.ecs.capability.docker-remote-api.1.18",
                        "ecs.capability.task-eni",
                        "com.amazonaws.ecs.capability.task-iam-role",
                        "com.amazonaws.ecs.capability.ecr-auth",
                        "com.amazonaws.ecs.capability.logging-driver.awslogs"));

        // A task role under host networking has its own capability name.
        call("RegisterTaskDefinition", "{\"family\":\"edge-attrs-host\",\"networkMode\":\"host\","
                + "\"taskRoleArn\":\"arn:aws:iam::000000000000:role/task\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\",\"memory\":128}]}", 200)
                .then()
                .body("taskDefinition.requiresAttributes.name", hasItems(
                        "com.amazonaws.ecs.capability.task-iam-role-network-host"))
                .body("taskDefinition.requiresAttributes.name", not(hasItems("ecs.capability.task-eni")));
    }

    @Test
    void startTaskRequiresContainerInstances() {
        String family = seed("edge-start-task");

        call("StartTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family + "\"}", 400)
                .then().body("message", containsString("containerInstances"));
    }

    @Test
    void executeCommandOnlySupportsInteractiveSessions() {
        String family = seed("edge-interactive");
        String taskArn = call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\""
                + family + "\",\"launchType\":\"FARGATE\"," + NETWORK
                + ",\"enableExecuteCommand\":true}", 200)
                .jsonPath().getString("tasks[0].taskArn");

        call("ExecuteCommand", "{\"cluster\":\"" + CLUSTER + "\",\"task\":\"" + taskArn
                + "\",\"container\":\"app\",\"command\":\"/bin/sh\",\"interactive\":false}", 400)
                .then().body("message", containsString("interactive"));
    }

    // ── The Service shape's own members ──────────────────────────────────────

    @Test
    void aServiceReportsItsEventsAndTaskSetsAndWhatItsDeploymentRunsOn() {
        String family = seed("edge-svc-shape-td");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-svc-shape\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,"
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);

        call("DescribeServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"services\":[\"edge-svc-shape\"]}", 200)
                .then()
                // Both members are always present, so a client can tell an empty answer from one
                // the emulator never wrote.
                .body("services[0].taskSets", hasSize(0))
                .body("services[0].events", hasSize(1))
                .body("services[0].events[0].message",
                        containsString("(service edge-svc-shape) has reached a steady state."))
                .body("services[0].events[0].id", notNullValue())
                .body("services[0].events[0].createdAt", notNullValue())
                // The deployment carries the placement the service runs under, not just its id.
                .body("services[0].deployments[0].launchType", equalTo("FARGATE"))
                .body("services[0].deployments[0].platformVersion", equalTo("1.4.0"))
                .body("services[0].deployments[0].platformFamily", equalTo("Linux"))
                .body("services[0].deployments[0].networkConfiguration.awsvpcConfiguration.subnets",
                        hasSize(1));
    }

    @Test
    void aServicesTaskSetsAreVisibleOnTheServiceItself() {
        String family = seedExternalService("edge-svc-tasksets");
        call("CreateTaskSet", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-svc-tasksets\","
                + "\"taskDefinition\":\"" + family + "\",\"launchType\":\"FARGATE\"}", 200);

        call("DescribeServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"services\":[\"edge-svc-tasksets\"]}", 200)
                .then()
                .body("services[0].taskSets", hasSize(1))
                .body("services[0].taskSets[0].status", equalTo("ACTIVE"));
    }

    // ── Cluster deletion ─────────────────────────────────────────────────────

    @Test
    void aClusterWithRegisteredContainerInstancesCannotBeDeleted() {
        String cluster = "edge-delete-with-instances";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        String instance = call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\"}", 200)
                .jsonPath().getString("containerInstance.containerInstanceArn");

        call("DeleteCluster", "{\"cluster\":\"" + cluster + "\"}", 400)
                .then().body("__type", containsString("ClusterContainsContainerInstancesException"));

        call("DeregisterContainerInstance", "{\"cluster\":\"" + cluster + "\","
                + "\"containerInstance\":\"" + instance + "\"}", 200);
        call("DeleteCluster", "{\"cluster\":\"" + cluster + "\"}", 200)
                .then().body("cluster.status", equalTo("INACTIVE"));
    }

    // ── Capacity providers ───────────────────────────────────────────────────

    @Test
    void capacityProviderNamesCannotUseTheReservedPrefixes() {
        for (String reserved : List.of("aws-edge-cp", "ecs-edge-cp", "fargate-edge-cp")) {
            call("CreateCapacityProvider", "{\"name\":\"" + reserved + "\","
                    + "\"autoScalingGroupProvider\":{\"autoScalingGroupArn\":\"arn:aws:autoscaling:"
                    + "us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x\"}}", 400)
                    .then().body("message", containsString("prefixed"));
        }
        call("CreateCapacityProvider", "{\"name\":\"edge cp with spaces\","
                + "\"autoScalingGroupProvider\":{\"autoScalingGroupArn\":\"arn:aws:autoscaling:"
                + "us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x\"}}", 400);
    }

    @Test
    void aCapacityProviderRoundTripsItsGroupAndGatesItsTags() {
        String name = "edge-cp-roundtrip";
        call("CreateCapacityProvider", "{\"name\":\"" + name + "\","
                + "\"autoScalingGroupProvider\":{\"autoScalingGroupArn\":\"arn:aws:autoscaling:"
                + "us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x\","
                + "\"managedScaling\":{\"status\":\"ENABLED\",\"targetCapacity\":75}},"
                + "\"tags\":[{\"key\":\"owner\",\"value\":\"platform\"}]}", 200)
                .then()
                .body("capacityProvider.type", equalTo("EC2_AUTOSCALING"))
                .body("capacityProvider.capacityProviderArn", containsString("capacity-provider/" + name));

        call("DescribeCapacityProviders", "{\"capacityProviders\":[\"" + name + "\"]}", 200)
                .then()
                .body("capacityProviders[0].autoScalingGroupProvider.managedScaling.targetCapacity",
                        equalTo(75))
                // Tags are held back until the request asks for them.
                .body("capacityProviders[0].tags", nullValue());

        call("DescribeCapacityProviders", "{\"capacityProviders\":[\"" + name
                + "\"],\"include\":[\"TAGS\"]}", 200)
                .then().body("capacityProviders[0].tags", hasSize(1));
    }

    @Test
    void anUnknownCapacityProviderIsAFailureAndTheFargateOnesCannotBeDeleted() {
        call("DescribeCapacityProviders", "{\"capacityProviders\":[\"edge-cp-nope\"]}", 200)
                .then()
                .body("capacityProviders", hasSize(0))
                .body("failures", hasSize(1))
                .body("failures[0].reason", equalTo("MISSING"))
                .body("failures[0].arn", containsString("capacity-provider/edge-cp-nope"));

        call("DescribeCapacityProviders", "{\"capacityProviders\":[\"FARGATE\"]}", 200)
                .then()
                .body("capacityProviders[0].type", equalTo("FARGATE"))
                .body("capacityProviders[0].capacityProviderArn",
                        containsString("capacity-provider/FARGATE"));

        call("DeleteCapacityProvider", "{\"capacityProvider\":\"FARGATE\"}", 400)
                .then().body("message", containsString("reserved"));
    }

    @Test
    void aCapacityProviderAttachedToAClusterCannotBeDeleted() {
        String cluster = "edge-cp-attached-cluster";
        String name = "edge-cp-attached";
        call("CreateCapacityProvider", "{\"name\":\"" + name + "\","
                + "\"autoScalingGroupProvider\":{\"autoScalingGroupArn\":\"arn:aws:autoscaling:"
                + "us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x\"}}", 200);
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\",\"capacityProviders\":[\""
                + name + "\"]}", 200);

        call("DeleteCapacityProvider", "{\"capacityProvider\":\"" + name + "\"}", 400)
                .then().body("message", containsString(cluster));

        call("PutClusterCapacityProviders", "{\"cluster\":\"" + cluster + "\","
                + "\"capacityProviders\":[],\"defaultCapacityProviderStrategy\":[]}", 200);
        call("DeleteCapacityProvider", "{\"capacityProvider\":\"" + name + "\"}", 200)
                .then().body("capacityProvider.updateStatus", equalTo("DELETE_IN_PROGRESS"))
                .body("capacityProvider.status", equalTo("DEPROVISIONING"));
    }

    @Test
    void aCapacityProviderInAServiceStrategyCannotBeDeleted() {
        String family = seed("edge-cp-in-service");
        String name = "edge-cp-in-strategy";
        call("CreateCapacityProvider", "{\"name\":\"" + name + "\","
                + "\"autoScalingGroupProvider\":{\"autoScalingGroupArn\":\"arn:aws:autoscaling:"
                + "us-east-1:000000000000:autoScalingGroup:y:autoScalingGroupName/asg-y\"}}", 200);
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-cp-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0," + NETWORK + ","
                + "\"capacityProviderStrategy\":[{\"capacityProvider\":\"" + name
                + "\",\"weight\":1}]}", 200);

        // The provider is in no cluster, so only the service's strategy holds the delete back.
        call("DeleteCapacityProvider", "{\"capacityProvider\":\"" + name + "\"}", 400)
                .then().body("message", containsString("edge-cp-svc"));

        call("DeleteService", "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-cp-svc\"}", 200);
        call("DeleteCapacityProvider", "{\"capacityProvider\":\"" + name + "\"}", 200)
                .then().body("capacityProvider.updateStatus", equalTo("DELETE_IN_PROGRESS"));
    }

    // ── Round trips the parser used to drop ──────────────────────────────────

    @Test
    void aPortMappingRoundTripsItsServiceConnectMembers() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-portmapping\","
                + "\"requiresCompatibilities\":[\"FARGATE\"],\"networkMode\":\"awsvpc\","
                + "\"cpu\":\"256\",\"memory\":\"512\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\","
                + "\"portMappings\":[{\"containerPort\":8080,\"protocol\":\"tcp\","
                + "\"name\":\"api\",\"appProtocol\":\"http\"}]}]}", 200);

        // name and appProtocol are what a service's serviceConnectConfiguration references, so
        // losing them on the round trip breaks Service Connect.
        call("DescribeTaskDefinition", "{\"taskDefinition\":\"edge-portmapping\"}", 200)
                .then()
                .body("taskDefinition.containerDefinitions[0].portMappings[0].name", equalTo("api"))
                .body("taskDefinition.containerDefinitions[0].portMappings[0].appProtocol",
                        equalTo("http"))
                .body("taskDefinition.containerDefinitions[0].portMappings[0].containerPort",
                        equalTo(8080));
    }

    @Test
    void aVolumeRoundTripsTheConfigurationsFlociDoesNotBack() {
        call("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}", 200);
        call("RegisterTaskDefinition", "{\"family\":\"edge-volume-roundtrip\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}],"
                + "\"volumes\":[{\"name\":\"docker-vol\",\"configuredAtLaunch\":false,"
                + "\"dockerVolumeConfiguration\":{\"scope\":\"shared\",\"autoprovision\":true,"
                + "\"driver\":\"local\"}}]}", 200);

        call("DescribeTaskDefinition", "{\"taskDefinition\":\"edge-volume-roundtrip\"}", 200)
                .then()
                .body("taskDefinition.volumes[0].name", equalTo("docker-vol"))
                .body("taskDefinition.volumes[0].dockerVolumeConfiguration.scope", equalTo("shared"))
                .body("taskDefinition.volumes[0].dockerVolumeConfiguration.driver", equalTo("local"))
                .body("taskDefinition.volumes[0].configuredAtLaunch", equalTo(false));
    }

    // ── Request validation ───────────────────────────────────────────────────

    @Test
    void anEnumValueTheApiDoesNotHaveIsRejectedRatherThanIgnored() {
        String family = seed("edge-bad-enum");

        // Silently treating this as absent would place the task on Floci's default launch type,
        // which is not what the caller asked for.
        call("RunTask", "{\"cluster\":\"" + CLUSTER + "\",\"taskDefinition\":\"" + family
                + "\",\"launchType\":\"EC22\"," + NETWORK + "}", 400)
                .then().body("message", containsString("launchType"));

        call("RegisterTaskDefinition", "{\"family\":\"edge-bad-network-mode\","
                + "\"networkMode\":\"AWSVPC\","
                + "\"containerDefinitions\":[{\"name\":\"app\",\"image\":\"nginx:latest\"}]}", 400)
                .then().body("message", containsString("networkMode"));

        call("ListContainerInstances", "{\"cluster\":\"" + CLUSTER + "\",\"status\":\"BOGUS\"}", 400)
                .then().body("message", containsString("status"));
    }

    @Test
    void aResourceTakesAtMostFiftyTags() {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < 51; i++) {
            tags.append(i > 0 ? "," : "")
                    .append("{\"key\":\"k").append(i).append("\",\"value\":\"v\"}");
        }
        call("CreateCluster", "{\"clusterName\":\"edge-too-many-tags\",\"tags\":[" + tags + "]}", 400)
                .then().body("message", containsString("50"));

        call("CreateCluster", "{\"clusterName\":\"edge-empty-tag-key\","
                + "\"tags\":[{\"key\":\"\",\"value\":\"v\"}]}", 400)
                .then().body("message", containsString("Tag keys"));
    }

    // ── Container instance health ────────────────────────────────────────────

    @Test
    void containerInstanceHealthIsWithheldUntilTheRequestAsksForIt() {
        String cluster = "edge-ci-health";
        call("CreateCluster", "{\"clusterName\":\"" + cluster + "\"}", 200);
        String instance = call("RegisterContainerInstance", "{\"cluster\":\"" + cluster + "\"}", 200)
                .jsonPath().getString("containerInstance.containerInstanceArn");
        String describe = "{\"cluster\":\"" + cluster + "\",\"containerInstances\":[\""
                + instance + "\"]";

        call("DescribeContainerInstances", describe + "}", 200)
                .then().body("containerInstances[0].healthStatus", nullValue());

        call("DescribeContainerInstances", describe + ",\"include\":[\"CONTAINER_INSTANCE_HEALTH\"]}", 200)
                .then()
                .body("containerInstances[0].healthStatus.overallStatus", equalTo("OK"))
                .body("containerInstances[0].healthStatus.details[0].type",
                        equalTo("AGENT_CONNECTIVITY"));

        call("DescribeContainerInstances", describe + ",\"include\":[\"NOPE\"]}", 400)
                .then().body("message", containsString("include"));
    }

    // ── Service deployments and revisions ────────────────────────────────────

    @Test
    void aServiceDeploymentPointsAtTheRevisionItDeployed() {
        String family = seed("edge-deployment-td");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-deployment-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,"
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);

        Response listed = call("ListServiceDeployments", "{\"cluster\":\"" + CLUSTER
                + "\",\"service\":\"edge-deployment-svc\"}", 200);
        listed.then()
                .body("serviceDeployments", hasSize(1))
                .body("serviceDeployments[0].targetServiceRevisionArn",
                        containsString("service-revision/"))
                .body("serviceDeployments[0].startedAt", notNullValue())
                .body("serviceDeployments[0].finishedAt", notNullValue());

        String deploymentArn = listed.jsonPath().getString("serviceDeployments[0].serviceDeploymentArn");
        String revisionArn = listed.jsonPath().getString("serviceDeployments[0].targetServiceRevisionArn");

        call("DescribeServiceDeployments", "{\"serviceDeploymentArns\":[\"" + deploymentArn + "\"]}", 200)
                .then()
                .body("serviceDeployments[0].status", equalTo("SUCCESSFUL"))
                .body("serviceDeployments[0].targetServiceRevision.arn", equalTo(revisionArn))
                .body("serviceDeployments[0].targetServiceRevision.requestedTaskCount", equalTo(0))
                // AWS's ServiceDeployment shape has no taskDefinition; the revision carries it.
                .body("serviceDeployments[0].taskDefinition", nullValue());

        // The service points back at both, so a caller never has to list first.
        call("DescribeServices", "{\"cluster\":\"" + CLUSTER
                + "\",\"services\":[\"edge-deployment-svc\"]}", 200)
                .then()
                .body("services[0].currentServiceDeployment", equalTo(deploymentArn))
                .body("services[0].currentServiceRevisions[0].arn", equalTo(revisionArn));
    }

    @Test
    void aServiceRevisionSnapshotsTheConfigurationItWasCreatedWith() {
        String family = seed("edge-revision-td");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-revision-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,"
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);

        String revisionArn = call("ListServiceDeployments", "{\"cluster\":\"" + CLUSTER
                + "\",\"service\":\"edge-revision-svc\"}", 200)
                .jsonPath().getString("serviceDeployments[0].targetServiceRevisionArn");

        call("DescribeServiceRevisions", "{\"serviceRevisionArns\":[\"" + revisionArn + "\"]}", 200)
                .then()
                .body("serviceRevisions[0].taskDefinition", containsString(family))
                .body("serviceRevisions[0].launchType", equalTo("FARGATE"))
                .body("serviceRevisions[0].platformVersion", equalTo("1.4.0"))
                .body("serviceRevisions[0].platformFamily", equalTo("Linux"))
                .body("serviceRevisions[0].networkConfiguration.awsvpcConfiguration.subnets",
                        hasSize(1))
                .body("serviceRevisions[0].containerImages[0].containerName", equalTo("app"))
                .body("serviceRevisions[0].containerImages[0].image", equalTo("nginx:latest"))
                .body("serviceRevisions[0].guardDutyEnabled", equalTo(false));

        call("DescribeServiceRevisions", "{\"serviceRevisionArns\":[\"arn:aws:ecs:us-east-1:"
                + "000000000000:service-revision/nope\"]}", 200)
                .then()
                .body("serviceRevisions", hasSize(0))
                .body("failures[0].reason", equalTo("MISSING"));
    }

    @Test
    void deletingAServiceDeletesItsDeploymentsAndRevisions() {
        String family = seed("edge-deleted-td");
        call("CreateService", "{\"cluster\":\"" + CLUSTER + "\",\"serviceName\":\"edge-deleted-svc\","
                + "\"taskDefinition\":\"" + family + "\",\"desiredCount\":0,"
                + "\"launchType\":\"FARGATE\"," + NETWORK + "}", 200);
        String list = "{\"cluster\":\"" + CLUSTER + "\",\"service\":\"edge-deleted-svc\"}";
        Response listed = call("ListServiceDeployments", list, 200);
        String deploymentArn = listed.jsonPath().getString("serviceDeployments[0].serviceDeploymentArn");
        String revisionArn = listed.jsonPath().getString("serviceDeployments[0].targetServiceRevisionArn");

        call("DeleteService", list, 200);

        call("ListServiceDeployments", list, 200)
                .then().body("serviceDeployments", hasSize(0));
        call("DescribeServiceDeployments", "{\"serviceDeploymentArns\":[\"" + deploymentArn + "\"]}", 200)
                .then()
                .body("serviceDeployments", hasSize(0))
                .body("failures[0].arn", equalTo(deploymentArn))
                .body("failures[0].reason", equalTo("MISSING"));
        call("DescribeServiceRevisions", "{\"serviceRevisionArns\":[\"" + revisionArn + "\"]}", 200)
                .then()
                .body("serviceRevisions", hasSize(0))
                .body("failures[0].reason", equalTo("MISSING"));
        call("DescribeServices", "{\"cluster\":\"" + CLUSTER + "\",\"services\":[\"edge-deleted-svc\"]}", 200)
                .then()
                .body("services[0].status", equalTo("INACTIVE"))
                .body("services[0].currentServiceDeployment", nullValue());
    }
}
