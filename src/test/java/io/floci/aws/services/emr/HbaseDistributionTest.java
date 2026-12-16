package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HbaseDistributionTest {

    @Test
    void theImageNamesHbaseAndZookeeperByTheirChecksums() {
        EmulatorConfig.EmrHbaseConfig config = mock(EmulatorConfig.EmrHbaseConfig.class);
        when(config.urls()).thenReturn(List.of("https://downloads.example/hbase.tar.gz"));
        when(config.sha512()).thenReturn("AA".repeat(64));
        when(config.zookeeperUrls()).thenReturn(List.of("https://downloads.example/zookeeper.tar.gz"));
        when(config.zookeeperSha512()).thenReturn("bb".repeat(64));

        HbaseDistribution distribution = new HbaseDistribution(config, Duration.ofSeconds(1), Duration.ofSeconds(1),
                Path.of("/tmp"));

        assertEquals("hbase " + "aa".repeat(64) + "\nzookeeper " + "bb".repeat(64), distribution.identity());
    }

    @Test
    void hbaseKeepsWhatItRunsFromAndItsWebInterfacesAndZookeeperWhatItRunsFrom() {
        assertEquals("hbase/bin/hbase", HbaseDistribution.HBASE.kept("hbase-2.6.4-hadoop3/bin/hbase"));
        assertEquals("hbase/hbase-webapps/master/index.html",
                HbaseDistribution.HBASE.kept("hbase-2.6.4-hadoop3/hbase-webapps/master/index.html"));
        assertEquals("hbase/lib/zookeeper-3.8.4.jar",
                HbaseDistribution.HBASE.kept("hbase-2.6.4-hadoop3/lib/zookeeper-3.8.4.jar"));
        assertNull(HbaseDistribution.HBASE.kept("hbase-2.6.4-hadoop3/docs/book.html"));
        assertEquals("zookeeper/conf/logback.xml",
                HbaseDistribution.ZOOKEEPER.kept("apache-zookeeper-3.9.3-bin/conf/logback.xml"));
        assertNull(HbaseDistribution.ZOOKEEPER.kept("apache-zookeeper-3.9.3-bin/docs/index.html"));
        assertEquals(EmrHbase.HOME, HbaseDistribution.HBASE.home());
        assertEquals(EmrHbase.ZOOKEEPER_HOME, HbaseDistribution.ZOOKEEPER.home());
    }

    @Test
    void hbaseOnTheReleasesHadoopGoesWithoutTheHadoopModulesItsBuildBundlesButKeepsTheirShadedLibraries() {
        String lib = "hbase-2.6.4-hadoop3/lib/";
        for (String jar : List.of("hadoop-annotations-3.4.2.jar", "hadoop-auth-3.4.2.jar", "hadoop-common-3.4.2.jar",
                "hadoop-distcp-3.4.2.jar", "hadoop-hdfs-3.4.2.jar", "hadoop-hdfs-3.4.2-tests.jar",
                "hadoop-hdfs-client-3.4.2.jar", "hadoop-mapreduce-client-core-3.4.2.jar",
                "hadoop-minicluster-3.4.2.jar", "hadoop-minikdc-3.4.2.jar", "hadoop-registry-3.4.2.jar",
                "hadoop-yarn-server-tests-3.4.2-tests.jar")) {
            assertNull(HbaseDistribution.HBASE_ON_RELEASE_HADOOP.kept(lib + jar), jar);
            assertEquals("hbase/lib/" + jar, HbaseDistribution.HBASE.kept(lib + jar));
        }
        for (String jar : List.of("hadoop-shaded-guava-1.4.0.jar", "hadoop-shaded-protobuf_3_25-1.4.0.jar",
                "hbase-hadoop-compat-2.6.4-hadoop3.jar", "zookeeper-3.8.4.jar")) {
            assertEquals("hbase/lib/" + jar, HbaseDistribution.HBASE_ON_RELEASE_HADOOP.kept(lib + jar), jar);
        }
        assertEquals("hbase/bin/hbase",
                HbaseDistribution.HBASE_ON_RELEASE_HADOOP.kept("hbase-2.6.4-hadoop3/bin/hbase"));
        assertEquals(EmrHbase.HOME, HbaseDistribution.HBASE_ON_RELEASE_HADOOP.home());
    }
}
