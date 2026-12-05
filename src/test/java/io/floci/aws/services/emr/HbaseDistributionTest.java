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
}
