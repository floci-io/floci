package io.floci.aws.services.emr;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SqoopDistributionTest {

    private static final String TOP = "sqoop-1.4.7.bin__hadoop-2.6.0/";

    @Test
    void theImageNamesSqoopByItsChecksumAndTheSqoopEnvFlociWrites() {
        String identity = new SqoopDistribution(List.of("https://downloads.example/sqoop.tar.gz"), "AA".repeat(64),
                Duration.ofSeconds(1), Duration.ofSeconds(1), Path.of("/tmp")).identity();

        assertEquals("sqoop " + "aa".repeat(64) + " {conf/sqoop-env.sh=" + SqoopDistribution.ENVIRONMENT + "}",
                identity);
    }

    @Test
    void sqoopKeepsItsLaunchersItsConfigurationItsJarsAndItsLicenceInItsHome() {
        for (String kept : List.of("bin/sqoop", "bin/configure-sqoop", "conf/sqoop-site.xml", "lib/avro-1.8.1.jar",
                "sqoop-1.4.7.jar", "LICENSE.txt", "NOTICE.txt")) {
            assertEquals("sqoop/" + kept, SqoopDistribution.kept(TOP + kept), kept);
        }
        assertEquals("sqoop/", SqoopDistribution.kept(TOP));
    }

    @Test
    void itsDocsSourcesTestDataAndAnySqoopEnvOfItsOwnStayOut() {
        for (String path : new String[]{TOP + "docs/index.html", TOP + "src/java/Sqoop.java",
                TOP + "testdata/hcatalog/conf/hive-site.xml", TOP + "build.xml", TOP + "README.txt",
                TOP + "conf/sqoop-env.sh", "/etc/passwd", TOP + "lib/../../etc/passwd", null}) {
            assertNull(SqoopDistribution.kept(path), path);
        }
    }

    @Test
    void sqoopOnThePathRunsItsLauncherByItsOwnPath() {
        assertEquals("#!/bin/bash\nexec /usr/lib/sqoop/bin/sqoop \"$@\"\n", SqoopDistribution.COMMAND);
    }

    @Test
    void sqoopsEnvironmentGivesItTheImagesHadoopCommonsLangAndMariaDbDriverAheadOfTheClassPathAClusterSets() {
        assertEquals("export HADOOP_COMMON_HOME=\"${HADOOP_COMMON_HOME:-/usr/lib/hadoop}\"\n"
                + "export HADOOP_MAPRED_HOME=\"${HADOOP_MAPRED_HOME:-/usr/lib/hadoop-mapreduce}\"\n"
                + "export HADOOP_CLASSPATH=\"/usr/lib/spark/jars/commons-lang-2.6.jar:/usr/share/java/"
                + "mariadb-java-client.jar${HADOOP_CLASSPATH:+:$HADOOP_CLASSPATH}\"\n", SqoopDistribution.ENVIRONMENT);
    }
}
