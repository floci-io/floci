package io.floci.aws.services.emr;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It runs the server's command with bash.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrZeppelinTest {

    @Test
    void theServerListensOnThePortItsEnvironmentNamesElseItsSitesElseEmrs() {
        assertEquals(EmrZeppelin.PORT, EmrZeppelin.port(false, Map.of(), Map.of()));
        assertEquals(9001, EmrZeppelin.port(false, Map.of(), Map.of(EmrZeppelin.PORT_PROPERTY, " 9001 ")));
        // Zeppelin reads the variable ahead of the property.
        assertEquals(9002, EmrZeppelin.port(false, Map.of(EmrZeppelin.PORT_ENV, "9002"),
                Map.of(EmrZeppelin.PORT_PROPERTY, "9001")));
        // One that names no port gives way to the next.
        assertEquals(9001, EmrZeppelin.port(false, Map.of(EmrZeppelin.PORT_ENV, "zeppelin"),
                Map.of(EmrZeppelin.PORT_PROPERTY, "9001")));
        assertEquals(EmrZeppelin.PORT, EmrZeppelin.port(false, Map.of(EmrZeppelin.PORT_ENV, "0"),
                Map.of(EmrZeppelin.PORT_PROPERTY, "65536")));
    }

    @Test
    void overHttpsTheServerListensOnTheSslPortItsEnvironmentNamesElseItsSitesElseEmrs() {
        Map<String, String> site = Map.of(EmrZeppelin.PORT_PROPERTY, "9001");
        // EMR's table gives zeppelin.server.ssl.port 8890, and the HTTP port opens nothing then.
        assertEquals(EmrZeppelin.PORT, EmrZeppelin.port(true, Map.of(EmrZeppelin.PORT_ENV, "9002"), site));
        assertEquals(9443, EmrZeppelin.port(true, Map.of(), Map.of(EmrZeppelin.SSL_PORT_PROPERTY, "9443")));
        assertEquals(9444, EmrZeppelin.port(true, Map.of(EmrZeppelin.SSL_PORT_ENV, "9444"),
                Map.of(EmrZeppelin.SSL_PORT_PROPERTY, "9443")));
        // The cluster's own HTTPS, and its own HTTP over Floci's settings.
        assertEquals(9443, EmrZeppelin.port(false, Map.of(EmrZeppelin.SSL_ENV, "true"),
                Map.of(EmrZeppelin.SSL_PORT_PROPERTY, "9443")));
        assertEquals(9001, EmrZeppelin.port(true, Map.of(), Map.of(EmrZeppelin.SSL_PROPERTY, "false",
                EmrZeppelin.PORT_PROPERTY, "9001")));
    }

    @Test
    void itServesHttpsWhereItsEnvironmentSaysElseItsSiteElseFlocisSettings() {
        assertFalse(EmrZeppelin.https(false, Map.of(), Map.of()));
        assertTrue(EmrZeppelin.https(true, Map.of(), Map.of()));
        assertFalse(EmrZeppelin.https(true, Map.of(), Map.of(EmrZeppelin.SSL_PROPERTY, "false")));
        assertTrue(EmrZeppelin.https(false, Map.of(), Map.of(EmrZeppelin.SSL_PROPERTY, " TRUE ")));
        assertTrue(EmrZeppelin.https(false, Map.of(EmrZeppelin.SSL_ENV, "true"), Map.of()));
        // Zeppelin reads the variable ahead of the property.
        assertFalse(EmrZeppelin.https(true, Map.of(EmrZeppelin.SSL_ENV, "false"),
                Map.of(EmrZeppelin.SSL_PROPERTY, "true")));
    }

    @Test
    void itTakesTheSparkOfEveryReleaseItRunsOnButEmr5s() {
        assertTrue(EmrZeppelin.takesSparkOf("emr-7.5.0"));
        assertTrue(EmrZeppelin.takesSparkOf("emr-6.14.0"));
        // Spark 2.4.8, which Zeppelin 0.11.1's Spark interpreter refuses.
        assertFalse(EmrZeppelin.takesSparkOf("emr-5.36.2"));
        assertFalse(EmrZeppelin.takesSparkOf("emr-1.0.0"));
        assertTrue(EmrZeppelin.takesSpark("3.2.0"));
        assertTrue(EmrZeppelin.takesSpark("3.5.2-amzn-1"));
        assertFalse(EmrZeppelin.takesSpark("3.1.2"));
        assertFalse(EmrZeppelin.takesSpark("4.0.2"));
        assertFalse(EmrZeppelin.takesSpark("spark"));
    }

    @Test
    void itsSiteIsFlocisFoldersThenTheClustersZeppelinSiteWhichReplacesAnyOfThem() {
        String site = EmrZeppelin.site(Map.of("zeppelin.notebook.dir", "/mnt/notes",
                "zeppelin.server.allowed.origins", "http://a&b"), false);

        assertEquals("""
                <?xml version="1.0"?>
                <configuration>
                <property><name>zeppelin.notebook.dir</name><value>/mnt/notes</value></property>
                <property><name>zeppelin.war.tempdir</name><value>/tmp/floci-zeppelin/webapps</value></property>
                <property><name>zeppelin.interpreter.localRepo</name><value>/tmp/floci-zeppelin/local-repo</value>\
                </property>
                <property><name>zeppelin.dep.localrepo</name><value>/tmp/floci-zeppelin/local-repo</value></property>
                <property><name>zeppelin.server.allowed.origins</name><value>http://a&amp;b</value></property>
                </configuration>""", site);
    }

    @Test
    void theServersCommandGetsTheClustersSparkEnvItsZeppelinEnvWhereItHasAnyItsSiteAndItsPort() {
        Map<String, String> variables = EmrZeppelin.environment(Map.of("PYSPARK_PYTHON", "/usr/bin/python3.11"),
                Map.of("ZEPPELIN_MEM", "-Xmx2g"), Map.of(EmrZeppelin.PORT_PROPERTY, "9001"), false);

        // As a step's container gets the cluster's spark-env, for the Spark interpreter's spark-submit.
        assertEquals("/usr/bin/python3.11", variables.get("PYSPARK_PYTHON"));
        assertEquals("export ZEPPELIN_MEM='-Xmx2g'", variables.get(EmrZeppelin.ENV_VARIABLE));
        assertEquals(EmrZeppelin.site(Map.of(EmrZeppelin.PORT_PROPERTY, "9001"), false),
                variables.get(EmrZeppelin.SITE_VARIABLE));
        assertEquals("9001", variables.get(EmrZeppelin.PORT_VARIABLE));
        assertEquals(Map.of(EmrZeppelin.SITE_VARIABLE, EmrZeppelin.site(Map.of(), false), EmrZeppelin.PORT_VARIABLE,
                "8890", EmrZeppelin.SSL_VARIABLE, "false"),
                EmrZeppelin.environment(Map.of(), Map.of(), Map.of(), false));
        // Over HTTPS, its site has Floci's settings for it and its port is the SSL one, whatever the cluster's
        // spark-env, which is Spark's alone, says of Zeppelin's HTTPS.
        Map<String, String> site = Map.of(EmrZeppelin.PORT_PROPERTY, "9001", EmrZeppelin.SSL_PORT_PROPERTY, "9443");
        assertEquals(Map.of(EmrZeppelin.SSL_ENV, "false", EmrZeppelin.SITE_VARIABLE, EmrZeppelin.site(site, true),
                EmrZeppelin.PORT_VARIABLE, "9443", EmrZeppelin.TLS_VARIABLE, "true", EmrZeppelin.SSL_VARIABLE, "true"),
                EmrZeppelin.environment(Map.of(EmrZeppelin.SSL_ENV, "false"), Map.of(), site, true));
    }

    @Test
    void overHttpsTheServersSiteNamesTheKeyStoreItsNodesSslServerXmlNamesBeforeTheClustersOwn(@TempDir Path folder)
            throws Exception {
        // A value as ssl-server.xml writes it, escaped, so as zeppelin-site.xml reads it too.
        ServerCommandFixture.writeSslServer(folder, "store&password");
        // The cluster's zeppelin-site names a key store of its own, which wins.
        Map<String, String> zeppelinSite = Map.of("zeppelin.ssl.keystore.path", "/home/hadoop/own.jks");

        // The cluster's spark-env, which the server's process gets, says HTTP, which is Spark's alone.
        Path conf = serverConf(folder, EmrZeppelin.environment(Map.of(EmrZeppelin.SSL_ENV, "false"), Map.of(),
                zeppelinSite, true));

        assertEquals("""
                <?xml version="1.0"?>
                <configuration>
                <property><name>zeppelin.notebook.dir</name><value>/tmp/floci-zeppelin/notebook</value></property>
                <property><name>zeppelin.war.tempdir</name><value>/tmp/floci-zeppelin/webapps</value></property>
                <property><name>zeppelin.interpreter.localRepo</name><value>/tmp/floci-zeppelin/local-repo</value>\
                </property>
                <property><name>zeppelin.dep.localrepo</name><value>/tmp/floci-zeppelin/local-repo</value></property>
                <property><name>zeppelin.ssl</name><value>true</value></property>
                <property><name>zeppelin.ssl.keystore.path</name><value>/home/hadoop/own.jks</value></property>
                <property><name>zeppelin.ssl.keystore.type</name><value>jks</value></property>
                <property><name>zeppelin.ssl.keystore.password</name><value>store&amp;password</value></property>
                <property><name>zeppelin.ssl.key.manager.password</name><value>key-password</value></property>
                </configuration>
                """, Files.readString(conf.resolve("zeppelin-site.xml")));
        List<String> env = Files.readAllLines(conf.resolve("zeppelin-env.sh"));
        // Floci reaches it at the port it serves HTTPS on, over HTTPS, whichever the cluster's zeppelin-env exports.
        assertEquals(List.of("export ZEPPELIN_PORT=8890", "export ZEPPELIN_SSL_PORT=8890", "export ZEPPELIN_SSL=true"),
                env.subList(env.size() - 3, env.size()));
        // Over HTTP it has none of them.
        conf = serverConf(folder, EmrZeppelin.environment(Map.of(), Map.of(), zeppelinSite, false));
        assertEquals(EmrZeppelin.site(zeppelinSite, false) + "\n", Files.readString(conf.resolve("zeppelin-site.xml")));
    }

    // The folder of the configuration the server's command writes, run with variables in folder, which holds the
    // node's ssl-server.xml and a Zeppelin whose zeppelin.sh does nothing in place of the image's.
    private static Path serverConf(Path folder, Map<String, String> variables)
            throws IOException, InterruptedException {
        Path home = ServerCommandFixture.home(folder, "zeppelin", List.of("conf/log4j.properties",
                "conf/log4j2.properties"), "bin/zeppelin.sh");
        Path work = folder.resolve("work");
        ServerCommandFixture.run(folder, EmrZeppelin.SERVER_COMMAND, Map.of(EmrZeppelin.WORK, work.toString(),
                EmrZeppelin.HOME, home.toString()), variables);
        return work.resolve("conf");
    }
}
