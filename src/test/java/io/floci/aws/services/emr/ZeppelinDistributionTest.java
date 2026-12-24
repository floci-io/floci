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

class ZeppelinDistributionTest {

    private static final String TOP = "zeppelin-0.11.1-bin-netinst/";

    @Test
    void theImageNamesZeppelinByItsChecksum() {
        EmulatorConfig.EmrZeppelinConfig config = mock(EmulatorConfig.EmrZeppelinConfig.class);
        when(config.urls()).thenReturn(List.of("https://downloads.example/zeppelin.tgz"));
        when(config.sha512()).thenReturn("AA".repeat(64));

        String identity = new ZeppelinDistribution(config, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Path.of("/tmp")).identity();

        assertEquals("zeppelin " + "aa".repeat(64) + " {" + EmrZeppelin.SPARK_INTERPRETER_SETTINGS + "="
                + EmrZeppelin.DEPLOY_MODE_EDIT + "}", identity);
    }

    @Test
    void theSparkInterpretersDeployModeIsClientUnlessItsSettingsGiveAnother() {
        String settings = """
                      "spark.submit.deployMode": {
                        "envName": "",
                        "propertyName": "spark.submit.deployMode",
                        "defaultValue": "",
                        "description": "The deploy mode of Spark driver program",
                """;

        String edited = EmrZeppelin.DEPLOY_MODE_EDIT.apply(settings);

        assertEquals(settings.replace("\"defaultValue\": \"\"", "\"defaultValue\": \"client\""), edited);
        assertEquals(Map.of(EmrZeppelin.SPARK_INTERPRETER_SETTINGS, EmrZeppelin.DEPLOY_MODE_EDIT),
                ZeppelinDistribution.ZEPPELIN.edited());
        // Another property's empty default stays empty.
        String other = settings.replace("spark.submit.deployMode", "spark.jars");
        assertEquals(other, EmrZeppelin.DEPLOY_MODE_EDIT.apply(other));
    }

    @Test
    void zeppelinKeepsItsServerItsWebArchivesAndTheInterpretersThatRunOnAClustersImage() {
        for (String kept : List.of("bin/zeppelin.sh", "conf/log4j.properties", "conf/zeppelin-site.xml.template",
                "lib/zeppelin-server-0.11.1.jar", "zeppelin-web-0.11.1.war", "zeppelin-web-angular-0.11.1.war",
                "interpreter/zeppelin-interpreter-shaded-0.11.1.jar", "interpreter/spark/spark-interpreter-0.11.1.jar",
                "interpreter/python/python-interpreter-with-py4j-0.11.1.jar", "interpreter/md/interpreter-setting.json",
                "plugins/NotebookRepo/S3NotebookRepo/s3.jar", "LICENSE", "NOTICE")) {
            assertEquals("zeppelin/" + kept, ZeppelinDistribution.ZEPPELIN.kept(TOP + kept), kept);
        }
        for (String left : List.of("interpreter/r/r-interpreter.jar", "interpreter/flink/flink.jar",
                "interpreter/flink-cmd/flink-cmd.jar", "interpreter/influxdb/influxdb.jar", "notebook/Tutorial.zpln",
                "scripts/docker/Dockerfile", "k8s/interpreter/100-interpreter-spec.yaml", "README.md",
                "lib/._zeppelin-server-0.11.1.jar", "._zeppelin-web-0.11.1.war")) {
            assertNull(ZeppelinDistribution.ZEPPELIN.kept(TOP + left), left);
        }
        assertEquals(EmrZeppelin.HOME, ZeppelinDistribution.ZEPPELIN.home());
    }
}
