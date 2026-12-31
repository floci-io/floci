package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs a server command of Floci's on this host with bash, as a cluster's run does, in a folder holding the node's
 * {@code ssl-server.xml} in place of its Hadoop configuration's, with an application home whose server does nothing.
 */
final class ServerCommandFixture {

    private ServerCommandFixture() {}

    /**
     * Writes in folder the node's {@code ssl-server.xml}, as a cluster's run gets it, with storePassword as its key
     * store's password.
     */
    static void writeSslServer(Path folder, String storePassword) throws IOException {
        Map<String, String> server = new LinkedHashMap<>();
        server.put("ssl.server.keystore.type", "jks");
        server.put("ssl.server.keystore.location", "/usr/share/aws/emr/security/conf/keystore.jks");
        server.put("ssl.server.keystore.password", storePassword);
        server.put("ssl.server.keystore.keypassword", "key-password");
        server.put("ssl.server.truststore.location", "/usr/share/aws/emr/security/conf/truststore.jks");
        server.put("ssl.server.truststore.password", "trust-password");
        Files.write(folder.resolve("ssl-server.xml"), EmrTlsCertificates.siteFile(server));
    }

    /**
     * An application's home in folder, named name, holding each of files, empty, and server, an executable that does
     * nothing.
     */
    static Path home(Path folder, String name, List<String> files, String server) throws IOException {
        Path home = folder.resolve(name);
        for (String file : files) {
            Path path = home.resolve(file);
            Files.createDirectories(path.getParent());
            Files.writeString(path, "");
        }
        Path executable = home.resolve(server);
        Files.createDirectories(executable.getParent());
        Files.writeString(executable, "#!/bin/sh\n");
        assertTrue(executable.toFile().setExecutable(true));
        return home;
    }

    /**
     * Runs command with bash and variables, the node's {@code ssl-server.xml} it reads being the one in folder, and
     * each key of paths, none of which holds another, replaced in it with its value.
     */
    static void run(Path folder, String command, Map<String, String> paths, Map<String, String> variables)
            throws IOException, InterruptedException {
        String sslServer = EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml";
        assertTrue(command.contains(sslServer));
        String script = command.replace(sslServer, folder.resolve("ssl-server.xml").toString());
        for (Map.Entry<String, String> path : paths.entrySet()) {
            script = script.replace(path.getKey(), path.getValue());
        }
        Path file = folder.resolve("server-command");
        Files.writeString(file, script);
        ProcessBuilder builder = new ProcessBuilder("bash", file.toString()).redirectErrorStream(true);
        builder.environment().put("SPARK_CONF_DIR", folder.resolve("spark").toString());
        builder.environment().put("HADOOP_CONF_DIR", folder.resolve("hadoop").toString());
        builder.environment().putAll(variables);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
    }
}
