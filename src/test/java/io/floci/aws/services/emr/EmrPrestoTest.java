package io.floci.aws.services.emr;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It starts bash to run the entrypoint, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrPrestoTest {

    private static final EmrQueryEngine PRESTO = EmrPresto.ENGINE;
    private static final String ENDPOINT = "http://floci:4566";
    private static final String PRIMARY = "ip-10-0-0-1.ec2.internal";

    @Test
    void prestoRunsTheProjectsImageOfTheReleasesPrestoVersion() {
        // "Presto 0.287-amzn-8" on emr-7.14.0, without AWS's build suffix.
        assertEquals("prestodb/presto:0.287", PRESTO.image("prestodb/presto:%s", "emr-7.14.0"));
        assertEquals("prestodb/presto:0.287", PRESTO.image("prestodb/presto:%s", "emr-7.5.0"));
        // The AWS runtime for Apache Spark has no Presto.
        assertNull(PRESTO.image("prestodb/presto:%s", "emr-spark-8.0.0"));
    }

    @Test
    void theCoordinatorRunsPrestosDiscoveryServerAndLeavesTheQueriesToItsWorkers() {
        Map<String, String> config = PRESTO.config(Map.of("query.max-memory", "1GB"), true, "s3cret");

        assertEquals(List.of("coordinator=true", "node-scheduler.include-coordinator=false",
                "http-server.http.port=8889", "discovery-server.enabled=true", "discovery.uri=http://localhost:8889",
                "query.max-memory=1GB"), List.of(EmrQueryEngine.properties(config).split("\n")));
        // PrestoDB refuses Trino's forwarded setting, and signs nothing with a secret unless the cluster turns that on.
        assertFalse(config.containsKey("http-server.process-forwarded"));
        assertFalse(config.containsValue("s3cret"));
        assertEquals("true", PRESTO.config(Map.of(), false, "s3cret").get("node-scheduler.include-coordinator"));
    }

    @Test
    void aWorkerFindsTheCoordinatorsDiscoveryServerOnThePrimaryNodeAtThePortTheClusterGives() {
        assertEquals(List.of("coordinator=false", "http-server.http.port=8890",
                        "discovery.uri=http://" + PRIMARY + ":8890"),
                List.of(EmrQueryEngine.properties(PRESTO.workerConfig(Map.of("http-server.http.port", "8890"),
                        PRIMARY, 8890, "s3cret")).split("\n")));
        // A node.id the cluster gives is the coordinator's alone.
        assertEquals(Map.of("node.internal-address", "ip-10-1-0-1.ec2.internal", "node.environment", "production"),
                PRESTO.workerNode(Map.of("node.environment", "production", "node.id", "coordinator"),
                        "ip-10-1-0-1.ec2.internal"));
    }

    @Test
    void theHiveCatalogIsPrestosHiveConnectorOnTheClustersMetastoreOrFlocisGlueAndFlocisS3() {
        Map<String, Map<String, String>> catalogs = PRESTO.catalogs(Map.of("tpch", Map.of()), "localhost", false,
                ENDPOINT, "us-east-1");

        assertEquals(List.of("hive", "tpch"), List.copyOf(catalogs.keySet()));
        assertEquals(List.of("connector.name=hive-hadoop2", "hive.metastore.uri=thrift://localhost:9083",
                "hive.s3.endpoint=" + ENDPOINT, "hive.s3.path-style-access=true", "hive.s3.ssl.enabled=false"),
                List.of(EmrQueryEngine.properties(catalogs.get("hive")).split("\n")));
        assertEquals(Map.of("connector.name", "tpch"), catalogs.get("tpch"));
        Map<String, String> glue = EmrPresto.catalog("iceberg", Map.of("hive.metastore", "glue"), PRIMARY,
                "https://floci:4566", "eu-west-1");
        assertEquals("iceberg", glue.get("connector.name"));
        assertEquals("glue", glue.get("hive.metastore"));
        assertEquals("eu-west-1", glue.get("hive.metastore.glue.region"));
        assertEquals("https://floci:4566", glue.get("hive.metastore.glue.endpoint-url"));
        assertEquals("true", glue.get("hive.s3.ssl.enabled"));
        assertFalse(glue.containsKey("hive.metastore.uri"));
    }

    @Test
    void overHttpsEveryPrestoNodeFindsTheCoordinatorAtThePrimaryNodesNameAndIsReachedAtItsOwn() {
        EmrTlsCertificates.Stores stores = new EmrTlsCertificates.Stores(new byte[0], null, Map.of(), Map.of(), "",
                "", "key-password", null);
        Map<String, String> tls = PRESTO.tls(PRIMARY, 8446, stores);

        assertEquals("https://ip-10-0-0-1.ec2.internal:8446", PRESTO.config(tls, true, "unused").get("discovery.uri"));
        assertEquals("https://ip-10-0-0-1.ec2.internal:8446",
                PRESTO.workerConfig(tls, PRIMARY, 8446, "unused").get("discovery.uri"));
        assertEquals(List.of("node.internal-address=ip-10-0-0-2.ec2.internal"),
                List.of(EmrQueryEngine.properties(PRESTO.workerNode(Map.of("node.id", "mine"),
                        "ip-10-0-0-2.ec2.internal")).split("\n")));
    }

    @Test
    void prestoIsReadyOverHttpsWhereItsConfigTurnsHttpOffTakingTheCertificateAsItIs(@TempDir Path folder)
            throws Exception {
        // A curl that writes its arguments down and answers as a started PrestoDB does.
        Path asked = folder.resolve("asked");
        Path curl = folder.resolve("curl");
        Files.writeString(curl, "#!/bin/sh\nprintf '%s\\n' \"$@\" > " + asked + "\necho '{\"starting\":false}'\n");
        Files.setPosixFilePermissions(curl, PosixFilePermissions.fromString("rwxr-xr-x"));

        Files.writeString(folder.resolve("config.properties"), String.join("\n", "http-server.http.port=8889",
                "http-server.http.enabled=false", "http-server.https.enabled=true", "http-server.https.port=9443"));
        assertEquals(0, ready(folder));
        assertEquals(List.of("-sfk", "-m", "5", "https://localhost:9443/v1/info"), Files.readAllLines(asked));
        // Over HTTP, on the port it names, else EMR's.
        Files.writeString(folder.resolve("config.properties"), "http-server.http.port=8890\n");
        assertEquals(0, ready(folder));
        assertEquals(List.of("-sfk", "-m", "5", "http://localhost:8890/v1/info"), Files.readAllLines(asked));
        Files.writeString(folder.resolve("config.properties"), "coordinator=true\n");
        assertEquals(0, ready(folder));
        assertEquals(List.of("-sfk", "-m", "5", "http://localhost:8889/v1/info"), Files.readAllLines(asked));
    }

    @Test
    void prestoDoesNotRunWhereTheClusterAsksItToAuthenticateAsItWouldRefuseItsOwnNodesOrLetEveryoneIn() {
        assertEquals(EmrPresto.NO_AUTHENTICATION,
                PRESTO.refusal(Map.of("http-server.authentication.type", "PASSWORD")));
        assertEquals(EmrPresto.NO_AUTHENTICATION, PRESTO.refusal(Map.of("http-server.authentication.type", "JWT")));
        assertNull(PRESTO.refusal(Map.of("http-server.http.port", "8890")));
        assertNull(PRESTO.refusal(Map.of("http-server.authentication.type", " ")));
        // Trino authenticates over Floci's TLS, and refuses plain HTTP itself.
        assertNull(EmrTrino.ENGINE.refusal(Map.of("http-server.authentication.type", "PASSWORD")));
    }

    @Test
    void onlyThePasswordFileOfPrestosAuthenticatorsIsAFile() {
        assertEquals(List.of("/home/hadoop/password.db"), PRESTO.authenticatorFiles(Map.of(
                "password-authenticator.name", "file", "file.password-file", "/home/hadoop/password.db")));
        assertEquals(List.of(), PRESTO.authenticatorFiles(Map.of("password-authenticator.name", "ldap",
                "ldap.url", "ldaps://ldap.example.com:636")));
    }

    // The entrypoint edits files with GNU sed's "-i" as the image has it, which BSD sed reads as a backup suffix.
    @Test
    @EnabledOnOs(OS.LINUX)
    void theEntrypointNamesTheNodeWithoutDotsAndGivesPrestoItsContainersMemory(@TempDir Path etc) throws Exception {
        runEntrypoint(etc, Map.of(EmrQueryEngine.CONFIG_VARIABLE, "coordinator=true",
                EmrQueryEngine.NODE_VARIABLE, "node.environment=production",
                EmrQueryEngine.LOG_VARIABLE, "com.facebook.presto=DEBUG",
                EmrQueryEngine.CATALOG_PREFIX + "hive", "connector.name=hive-hadoop2",
                EmrQueryEngine.PASSWORD_AUTHENTICATOR_VARIABLE, ""));

        assertEquals("coordinator=true\n", Files.readString(etc.resolve("config.properties")));
        // The image's node.id, its dotted host name, which PrestoDB refuses, goes.
        assertEquals("node.environment=test\nnode.data-dir=/var/lib/presto/data\n\nnode.environment=production\n"
                + "\nnode.id=ip-10-0-0-1-ec2-internal\n", Files.readString(etc.resolve("node.properties")));
        assertEquals("\ncom.facebook.presto=DEBUG\n", Files.readString(etc.resolve("log.properties")));
        assertEquals("-server\n-XX:MaxRAMPercentage=80\n-XX:+UseG1GC\n", Files.readString(etc.resolve("jvm.config")));
        assertEquals(List.of("hive.properties"), List.of(etc.resolve("catalog").toFile().list()));
        assertFalse(Files.exists(etc.resolve("password-authenticator.properties")));
    }

    // The entrypoint edits files with GNU sed's "-i" as the image has it, which BSD sed reads as a backup suffix.
    @Test
    @EnabledOnOs(OS.LINUX)
    void aNodeIdTheClusterGivesIsPrestosOwn(@TempDir Path etc) throws Exception {
        runEntrypoint(etc, Map.of(EmrQueryEngine.CONFIG_VARIABLE, "coordinator=true",
                EmrQueryEngine.NODE_VARIABLE, "node.id=presto-node-1"));

        assertTrue(Files.readString(etc.resolve("node.properties")).endsWith("\nnode.id=presto-node-1\n"));
        assertEquals(1, Files.readAllLines(etc.resolve("node.properties")).stream()
                .filter(line -> line.startsWith("node.id=")).count());
    }

    // The exit status of PrestoDB's ready check over folder, its etc, with the curl folder holds.
    private static int ready(Path folder) throws Exception {
        assertEquals("bash", EmrPresto.READY_CHECK.get(0));
        assertTrue(EmrPresto.READY_CHECK.get(2).contains(EmrPresto.ETC + "/config.properties"));
        ProcessBuilder builder = new ProcessBuilder("bash", "-c",
                EmrPresto.READY_CHECK.get(2).replace(EmrPresto.ETC, folder.toString())).redirectErrorStream(true);
        builder.environment().put("PATH", folder + ":" + System.getenv("PATH"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), output);
        return process.exitValue();
    }

    // Runs the PrestoDB container's entrypoint with environment, over an etc here as the Presto project's image ships
    // it, its PrestoDB left out, on the primary node's host name, which the container shares.
    private static void runEntrypoint(Path etc, Map<String, String> environment) throws Exception {
        Files.createDirectories(etc.resolve("catalog"));
        Files.writeString(etc.resolve("catalog/jmx.properties"), "connector.name=jmx\n");
        Files.writeString(etc.resolve("node.properties"),
                "node.id=${ENV:HOSTNAME}\nnode.environment=test\nnode.data-dir=/var/lib/presto/data\n");
        Files.writeString(etc.resolve("jvm.config"), "-server\n-Xmx1G\n-XX:+UseG1GC\n");
        String entrypoint = EmrPresto.ENTRYPOINT.replace(EmrPresto.ETC, etc.toString())
                .replace("exec /opt/presto-server/bin/launcher run", "true");
        assertTrue(EmrPresto.ENTRYPOINT.endsWith("exec /opt/presto-server/bin/launcher run"));
        ProcessBuilder builder = new ProcessBuilder("bash", "-c", entrypoint).redirectErrorStream(true);
        builder.environment().putAll(environment);
        builder.environment().put("HOSTNAME", PRIMARY);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
    }
}
