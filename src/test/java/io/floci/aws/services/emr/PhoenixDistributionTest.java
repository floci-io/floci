package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PhoenixDistributionTest {

    @Test
    void theImageNamesPhoenixAndItsQueryServerByTheirChecksumsAndTheQueryServersEdits() {
        EmulatorConfig.EmrPhoenixConfig config = mock(EmulatorConfig.EmrPhoenixConfig.class);
        when(config.urls()).thenReturn(List.of("https://downloads.example/phoenix.tar.gz"));
        when(config.sha512()).thenReturn("AA".repeat(64));
        when(config.queryServerUrls()).thenReturn(List.of("https://downloads.example/queryserver.tar.gz"));
        when(config.queryServerSha512()).thenReturn("bb".repeat(64));

        String identity = new PhoenixDistribution(config, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Path.of("/tmp")).identity();

        assertTrue(identity.startsWith("phoenix " + "aa".repeat(64) + "\nphoenix " + "bb".repeat(64) + " {"),
                identity);
        assertTrue(identity.contains("bin/phoenix_queryserver_utils.py=" + EmrPhoenix.PYTHON_3_EDIT), identity);
        assertTrue(identity.contains("bin/sqlline-thin.py=" + EmrPhoenix.THIN_CLIENT_EDIT), identity);
    }

    @Test
    void phoenixKeepsItsLaunchersJarsAndTheLinksToThemButNotItsDocsOrExamples() {
        String top = "phoenix-hbase-2.6-5.3.0-bin/";
        for (String kept : List.of("bin/sqlline.py", "bin/psql.py", "bin/log4j2.properties",
                "lib/sqlline-1.9.0-jar-with-dependencies.jar", "lib/log4j-core-2.18.0.jar",
                "phoenix-server-hbase-2.6-5.3.0.jar", "phoenix-server-hbase-2.6.jar",
                "phoenix-client-embedded-hbase-2.6-5.3.0.jar", "phoenix-client-lite-hbase-2.6-5.3.0.jar",
                "LICENSE", "NOTICE")) {
            assertEquals("phoenix/" + kept, PhoenixDistribution.PHOENIX.kept(top + kept), kept);
        }
        assertNull(PhoenixDistribution.PHOENIX.kept(top + "docs/index.html"));
        assertNull(PhoenixDistribution.PHOENIX.kept(top + "examples/STOCK_SYMBOL.sql"));
        assertEquals(EmrPhoenix.HOME, PhoenixDistribution.PHOENIX.home());
        assertEquals(Map.of(), PhoenixDistribution.PHOENIX.edited());
    }

    @Test
    void theQueryServerGoesIntoPhoenixsFolderWithItsThinClientEditedAndNotItsMavenFiles() {
        String top = "phoenix-queryserver-6.0.0/";
        for (String kept : List.of("bin/queryserver.py", "bin/sqlline-thin.py", "bin/phoenix_queryserver_utils.py",
                "lib/slf4j-simple-1.7.30.jar", "phoenix-queryserver-6.0.0.jar",
                "phoenix-queryserver-client-6.0.0.jar")) {
            assertEquals("phoenix/" + kept, PhoenixDistribution.QUERY_SERVER.kept(top + kept), kept);
        }
        assertNull(PhoenixDistribution.QUERY_SERVER.kept(top + "maven/pom.xml"));
        assertEquals(EmrPhoenix.HOME, PhoenixDistribution.QUERY_SERVER.home());
        assertEquals(Map.of("bin/sqlline-thin.py", EmrPhoenix.THIN_CLIENT_EDIT,
                "bin/phoenix_queryserver_utils.py", EmrPhoenix.PYTHON_3_EDIT),
                PhoenixDistribution.QUERY_SERVER.edited());
    }
}
