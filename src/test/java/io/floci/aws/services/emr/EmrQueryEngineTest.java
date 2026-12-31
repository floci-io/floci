package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It names the engines' port, localhost:8889, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrQueryEngineTest {

    private static final String SERVER = "http://ip-10-0-0-1.ec2.internal:8889";
    private static final String HTTPS = "https://ip-10-0-0-1.ec2.internal:8446";
    private static final String PRIMARY = "ip-10-0-0-1.ec2.internal";

    static List<EmrQueryEngine> engines() {
        return EmrQueryEngine.all();
    }

    // Each engine with the names it gives its internal trust store: Trino's, and PrestoDB 0.287's own.
    static Stream<Arguments> trustStoreNames() {
        return Stream.of(
                Arguments.of(EmrTrino.ENGINE, "internal-communication.https.truststore.path",
                        "internal-communication.https.truststore.key"),
                Arguments.of(EmrPresto.ENGINE, "internal-communication.https.trust-store-path",
                        "internal-communication.https.trust-store-password"));
    }

    @ParameterizedTest
    @MethodSource("trustStoreNames")
    void withInTransitEncryptionEachEnginesNodesServeHttpsAloneAndReachEachOtherWithTheirStoresAtThePrimaryNodesName(
            EmrQueryEngine engine, String trustStorePath, String trustStorePassword) {
        EmrTlsCertificates.Stores stores = new EmrTlsCertificates.Stores(new byte[0], new byte[0], Map.of(), Map.of(),
                "", "", "key-password", "trust-password");

        assertEquals(List.of("http-server.http.enabled=false", "http-server.https.enabled=true",
                "http-server.https.port=8446",
                "http-server.https.keystore.path=/usr/share/aws/emr/security/conf/keystore.jks",
                "http-server.https.keystore.key=key-password", "internal-communication.https.required=true",
                "internal-communication.https.keystore.path=/usr/share/aws/emr/security/conf/keystore.jks",
                "internal-communication.https.keystore.key=key-password",
                trustStorePath + "=/usr/share/aws/emr/security/conf/truststore.jks",
                trustStorePassword + "=trust-password", "discovery.uri=" + HTTPS),
                List.of(EmrQueryEngine.properties(engine.tls(PRIMARY, 8446, stores)).split("\n")));
        // Without a trust store, Java's own authorities, on the port the cluster gives.
        EmrTlsCertificates.Stores keyAlone = new EmrTlsCertificates.Stores(new byte[0], null, Map.of(), Map.of(), "",
                "", "key-password", null);
        Map<String, String> tls = engine.tls(PRIMARY, 9443, keyAlone);
        assertFalse(tls.containsKey(trustStorePath) || tls.containsKey(trustStorePassword), tls::toString);
        assertEquals("key-password", tls.get("internal-communication.https.keystore.key"));
        assertEquals("9443", tls.get("http-server.https.port"));
        assertEquals("https://ip-10-0-0-1.ec2.internal:9443", tls.get("discovery.uri"));
    }

    @ParameterizedTest
    @MethodSource("engines")
    void eachEnginesCliReachesTheClustersCoordinatorUnlessTheStepNamesAServer(EmrQueryEngine engine,
                                                                             @TempDir Path folder) throws Exception {
        Path command = command(engine, folder, null);

        assertEquals(List.of("-jar", engine.cli(), "--server", SERVER, "--execute", "SHOW CATALOGS"),
                run(engine, command, SERVER, "--execute", "SHOW CATALOGS"));
        assertEquals(List.of("-jar", engine.cli(), "--server", "localhost:8889", "--version"),
                run(engine, command, null, "--version"));
        assertEquals(List.of("-jar", engine.cli(), "--server=http://other:8080", "--version"),
                run(engine, command, SERVER, "--server=http://other:8080", "--version"));
        assertEquals(List.of("-jar", engine.cli(), "--execute", "SELECT 1", "--server", "http://other:8080"),
                run(engine, command, SERVER, "--execute", "SELECT 1", "--server", "http://other:8080"));
    }

    @ParameterizedTest
    @MethodSource("engines")
    void overHttpsEachEnginesCliTrustsTheTrustStoreTheNodesSslServerNamesElseJavasOwnAuthorities(
            EmrQueryEngine engine, @TempDir Path folder) throws Exception {
        Path store = folder.resolve("truststore.jks");
        Files.writeString(store, "store");
        Path site = folder.resolve("ssl-server.xml");
        Map<String, String> server = new LinkedHashMap<>();
        server.put("ssl.server.keystore.location", "/usr/share/aws/emr/security/conf/keystore.jks");
        server.put("ssl.server.keystore.password", "key-password");
        server.put("ssl.server.truststore.location", store.toString());
        server.put("ssl.server.truststore.password", "trust-password");
        Files.write(site, EmrTlsCertificates.siteFile(server));
        Path command = command(engine, folder, site);

        assertEquals(List.of("-jar", engine.cli(), "--server", HTTPS, "--truststore-path", store.toString(),
                "--truststore-password", "trust-password", "--execute", "SELECT 1"),
                run(engine, command, HTTPS, "--execute", "SELECT 1"));
        // Over HTTP it trusts nothing of the node's, as it needs nothing.
        assertEquals(List.of("-jar", engine.cli(), "--server", SERVER, "--execute", "SELECT 1"),
                run(engine, command, SERVER, "--execute", "SELECT 1"));
        // A trust store the step names is the one it trusts, as the CLI takes each option once.
        assertEquals(List.of("-jar", engine.cli(), "--server", HTTPS, "--truststore-path", "/home/hadoop/mine.jks",
                "--truststore-password", "mine", "--execute", "SELECT 1"),
                run(engine, command, HTTPS, "--truststore-path", "/home/hadoop/mine.jks", "--truststore-password",
                        "mine", "--execute", "SELECT 1"));
        // Where the certificates gave the node no trust store, Java's own authorities.
        server.remove("ssl.server.truststore.location");
        server.remove("ssl.server.truststore.password");
        Files.write(site, EmrTlsCertificates.siteFile(server));
        assertEquals(List.of("-jar", engine.cli(), "--server", HTTPS, "--execute", "SELECT 1"),
                run(engine, command, HTTPS, "--execute", "SELECT 1"));
    }

    // The engine's command in folder, on a java that prints its arguments, one to a line, in place of the image's
    // Java 17, reading site, unless that is null, in place of the node's ssl-server.xml.
    private static Path command(EmrQueryEngine engine, Path folder, Path site) throws IOException {
        Path java = folder.resolve("java");
        Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n");
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        String sslServer = EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml";
        assertTrue(engine.command().contains("/usr/lib/jvm/jre-17/bin/java"));
        assertTrue(engine.command().contains(sslServer));
        Path command = folder.resolve(engine.commandName());
        Files.writeString(command, engine.command().replace("/usr/lib/jvm/jre-17/bin/java", java.toString())
                .replace(sslServer, site != null ? site.toString() : sslServer));
        return command;
    }

    // What command passes its java, run with server as the engine's server variable, unless that is null.
    private static List<String> run(EmrQueryEngine engine, Path command, String server, String... arguments)
            throws IOException, InterruptedException {
        List<String> line = new ArrayList<>(List.of("bash", command.toString()));
        line.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(line).redirectErrorStream(true);
        builder.environment().remove(engine.serverVariable());
        if (server != null) {
            builder.environment().put(engine.serverVariable(), server);
        }
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
        return List.of(output.strip().split("\n"));
    }
}
