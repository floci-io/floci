package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LivyDistributionTest {

    private static final String TOP = "apache-livy-0.8.0-incubating_2.12-bin/";

    @Test
    void theImageNamesLivyByItsChecksum() {
        EmulatorConfig.EmrLivyConfig config = mock(EmulatorConfig.EmrLivyConfig.class);
        when(config.urls()).thenReturn(List.of("https://downloads.example/livy.zip"));
        when(config.sha512()).thenReturn("AA".repeat(64));

        String identity = new LivyDistribution(config, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Path.of("/tmp")).identity();

        assertEquals("livy-server " + "aa".repeat(64), identity);
    }

    @Test
    void livyKeepsItsLauncherItsJarsThoseOfItsSessionsItsTemplatesAndItsLicenceInItsHome() {
        for (String kept : List.of("bin/livy-server", "jars/livy-server-0.8.0-incubating.jar",
                "repl_2.12-jars/livy-repl_2.12-0.8.0-incubating.jar", "rsc-jars/livy-rsc-0.8.0-incubating.jar",
                "conf/log4j.properties.template", "conf/livy.conf.template", "LICENSE", "NOTICE", "DISCLAIMER",
                "THIRD-PARTY")) {
            assertEquals("livy-server/" + kept, LivyDistribution.LIVY.kept(TOP + kept), kept);
        }
        assertEquals("livy-server/", LivyDistribution.LIVY.kept(TOP));
        assertNull(LivyDistribution.LIVY.kept(TOP + "README.md"));
        assertEquals(EmrLivy.HOME, LivyDistribution.LIVY.home());
        assertEquals(Map.of(), LivyDistribution.LIVY.edited());
    }
}
