package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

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

// It runs the server's command with bash.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrLivyTest {

    @Test
    void theServerListensOnThePortItsLivyConfNamesElseEmrs() {
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of()));
        assertEquals(8999, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, " 8999 ")));
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, "livy")));
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, "0")));
        assertEquals(EmrLivy.PORT, EmrLivy.port(Map.of(EmrLivy.PORT_PROPERTY, "65536")));
    }

    @Test
    void theServersCommandGetsTheClustersClassificationsWhereItHasAnyAndItsPortAndName() {
        Map<String, String> livyConf = new LinkedHashMap<>();
        livyConf.put("livy.spark.deploy-mode", "cluster");
        livyConf.put(EmrLivy.PORT_PROPERTY, "8999");

        Map<String, String> variables = EmrLivy.environment(livyConf, Map.of("LIVY_SERVER_JAVA_OPTS", "-Xmx1g"),
                Map.of("log4j.rootCategory", "DEBUG"), "ip-10-0-0-1.ec2.internal", false);

        assertEquals("livy.spark.deploy-mode = cluster\nlivy.server.port = 8999",
                variables.get(EmrLivy.CONF_VARIABLE));
        assertEquals("export LIVY_SERVER_JAVA_OPTS='-Xmx1g'", variables.get(EmrLivy.ENV_VARIABLE));
        assertEquals("log4j.rootCategory = DEBUG", variables.get(EmrLivy.LOG4J_VARIABLE));
        assertEquals("8999", variables.get(EmrLivy.PORT_VARIABLE));
        // The primary node's name, as the server runs there.
        assertEquals("ip-10-0-0-1.ec2.internal", variables.get(EmrLivy.HOST_VARIABLE));
        assertEquals(Map.of(EmrLivy.PORT_VARIABLE, "8998", EmrLivy.HOST_VARIABLE, "ip-10-0-0-2.ec2.internal"),
                EmrLivy.environment(Map.of(), Map.of(), Map.of(), "ip-10-0-0-2.ec2.internal", false));
        // Over HTTPS, the command is told so.
        assertEquals("true", EmrLivy.environment(Map.of(), Map.of(), Map.of(), "ip-10-0-0-2.ec2.internal", true)
                .get(EmrLivy.TLS_VARIABLE));
    }

    @Test
    void overHttpsTheServersLivyConfNamesTheKeyStoreItsNodesSslServerXmlNamesBeforeTheClustersOwn(@TempDir Path folder)
            throws Exception {
        Map<String, String> server = new LinkedHashMap<>();
        server.put("ssl.server.keystore.type", "jks");
        server.put("ssl.server.keystore.location", "/usr/share/aws/emr/security/conf/keystore.jks");
        server.put("ssl.server.keystore.password", "store-password");
        server.put("ssl.server.keystore.keypassword", "key-password");
        server.put("ssl.server.truststore.location", "/usr/share/aws/emr/security/conf/truststore.jks");
        server.put("ssl.server.truststore.password", "trust-password");
        Files.write(folder.resolve("ssl-server.xml"), EmrTlsCertificates.siteFile(server));
        // The cluster's livy-conf names a key store of its own, which wins.
        Map<String, String> livyConf = Map.of("livy.keystore", "/home/hadoop/own.jks");

        assertEquals(List.of("livy.spark.master = yarn",
                "livy.keystore = /usr/share/aws/emr/security/conf/keystore.jks",
                "livy.keystore.password = store-password", "livy.key-password = key-password",
                "livy.keystore = /home/hadoop/own.jks", "livy.server.host = 0.0.0.0", "livy.server.port = 8998"),
                livyConf(folder, EmrLivy.environment(livyConf, Map.of(), Map.of(), "ip-10-0-0-1.ec2.internal", true)));
        // Over HTTP it names none.
        assertEquals(List.of("livy.spark.master = yarn", "livy.keystore = /home/hadoop/own.jks",
                "livy.server.host = 0.0.0.0", "livy.server.port = 8998"),
                livyConf(folder, EmrLivy.environment(livyConf, Map.of(), Map.of(), "ip-10-0-0-1.ec2.internal", false)));
    }

    // The lines of the livy.conf the server's command writes, run with variables in folder, which holds the node's
    // ssl-server.xml, its own folders and a Livy whose livy-server does nothing in place of the image's.
    private static List<String> livyConf(Path folder, Map<String, String> variables)
            throws IOException, InterruptedException {
        Path home = folder.resolve("livy");
        Files.createDirectories(home.resolve("conf"));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("conf/log4j.properties.template"), "log4j.rootCategory=INFO, console\n");
        Files.writeString(home.resolve("bin/livy-server"), "#!/bin/sh\n");
        assertTrue(home.resolve("bin/livy-server").toFile().setExecutable(true));
        String sslServer = EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml";
        assertTrue(EmrLivy.SERVER_COMMAND.contains(sslServer));
        Path conf = folder.resolve("conf");
        Path command = folder.resolve(EmrLivy.COMMAND_NAME);
        Files.writeString(command, EmrLivy.SERVER_COMMAND.replace(sslServer, folder.resolve("ssl-server.xml")
                .toString()).replace("/tmp/floci-livy-conf", conf.toString())
                .replace("/tmp/floci-livy-logs", folder.resolve("logs").toString())
                .replace(EmrLivy.HOME, home.toString()));
        ProcessBuilder builder = new ProcessBuilder("bash", command.toString()).redirectErrorStream(true);
        builder.environment().put("SPARK_CONF_DIR", folder.resolve("spark").toString());
        builder.environment().put("HADOOP_CONF_DIR", folder.resolve("hadoop").toString());
        builder.environment().putAll(variables);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
        return Files.readAllLines(conf.resolve("livy.conf"));
    }

    @Test
    void theServersOwnAddressAndPortFollowTheClustersLivyConfSoItsDoNotMoveIt() {
        String command = EmrLivy.SERVER_COMMAND;
        int clusters = command.indexOf("$" + EmrLivy.CONF_VARIABLE);
        assertTrue(command.indexOf("livy.spark.master = yarn") < clusters, command);
        assertTrue(clusters < command.indexOf("livy.server.host = 0.0.0.0"), command);
        assertTrue(clusters < command.indexOf("livy.server.port = $" + EmrLivy.PORT_VARIABLE), command);
        assertTrue(command.contains("exec " + EmrLivy.HOME + "/bin/livy-server\n"), command);
    }
}
