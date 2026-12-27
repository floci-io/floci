package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrZeppelinTest {

    @Test
    void theServerListensOnThePortItsEnvironmentNamesElseItsSitesElseEmrs() {
        assertEquals(EmrZeppelin.PORT, EmrZeppelin.port(Map.of(), Map.of()));
        assertEquals(9001, EmrZeppelin.port(Map.of(), Map.of(EmrZeppelin.PORT_PROPERTY, " 9001 ")));
        // Zeppelin reads the variable ahead of the property.
        assertEquals(9002, EmrZeppelin.port(Map.of(EmrZeppelin.PORT_ENV, "9002"),
                Map.of(EmrZeppelin.PORT_PROPERTY, "9001")));
        // One that names no port gives way to the next.
        assertEquals(9001, EmrZeppelin.port(Map.of(EmrZeppelin.PORT_ENV, "zeppelin"),
                Map.of(EmrZeppelin.PORT_PROPERTY, "9001")));
        assertEquals(EmrZeppelin.PORT, EmrZeppelin.port(Map.of(EmrZeppelin.PORT_ENV, "0"),
                Map.of(EmrZeppelin.PORT_PROPERTY, "65536")));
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
                "zeppelin.server.allowed.origins", "http://a&b"));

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
                Map.of("ZEPPELIN_MEM", "-Xmx2g"), Map.of(EmrZeppelin.PORT_PROPERTY, "9001"));

        // As a step's container gets the cluster's spark-env, for the Spark interpreter's spark-submit.
        assertEquals("/usr/bin/python3.11", variables.get("PYSPARK_PYTHON"));
        assertEquals("export ZEPPELIN_MEM='-Xmx2g'", variables.get(EmrZeppelin.ENV_VARIABLE));
        assertEquals(EmrZeppelin.site(Map.of(EmrZeppelin.PORT_PROPERTY, "9001")),
                variables.get(EmrZeppelin.SITE_VARIABLE));
        assertEquals("9001", variables.get(EmrZeppelin.PORT_VARIABLE));
        assertEquals(Map.of(EmrZeppelin.SITE_VARIABLE, EmrZeppelin.site(Map.of()), EmrZeppelin.PORT_VARIABLE, "8890"),
                EmrZeppelin.environment(Map.of(), Map.of(), Map.of()));
    }
}
