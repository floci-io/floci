package io.floci.aws.services.emr;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It starts bash to run Floci's hbase, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrHbaseTest {

    private static final String PRIMARY = "ip-10-0-0-1.ec2.internal";

    @Test
    void theClustersSiteIsADistributedHbaseOnItsHdfsAndZookeeperWithItsClassificationAfterFlocis() {
        Map<String, String> site = EmrHbase.site(Map.of("hbase.rootdir", "hdfs://elsewhere:8020/hbase",
                "hbase.regionserver.handler.count", "60"), PRIMARY, 2182, 2);

        assertEquals("true", site.get("hbase.cluster.distributed"));
        assertEquals(PRIMARY, site.get("hbase.zookeeper.quorum"));
        // ZooKeeper's port, which its zookeeper-config may name.
        assertEquals("2182", site.get("hbase.zookeeper.property.clientPort"));
        // The cluster's HDFS's copies, where HBase's own default is 3.
        assertEquals("2", site.get("dfs.replication"));
        assertEquals("60", site.get("hbase.regionserver.handler.count"));
        // The cluster's own root folder wins, in Floci's place.
        assertEquals("hdfs://elsewhere:8020/hbase", site.get("hbase.rootdir"));
        assertEquals(List.of("hbase.cluster.distributed", "hbase.rootdir", "hbase.zookeeper.quorum",
                "hbase.zookeeper.property.clientPort", "dfs.replication", "hbase.regionserver.handler.count"),
                List.copyOf(site.keySet()));
        assertEquals("hdfs://" + PRIMARY + ":8020/user/hbase",
                EmrHbase.site(Map.of(), PRIMARY, 2181, 1).get("hbase.rootdir"));
    }

    @Test
    void aRegionServerGoesByItsNodesHostAsTheMastersReverseDnsWouldNameItAfterItsContainer() {
        Map<String, String> site = EmrHbase.daemonSite(EmrHbase.site(Map.of(), PRIMARY, 2181, 1),
                "ip-10-1-0-1.ec2.internal");

        assertEquals("ip-10-1-0-1.ec2.internal", site.get("hbase.unsafe.regionserver.hostname"));
        assertEquals(PRIMARY, site.get("hbase.zookeeper.quorum"));
        // Its RPC and web servers where the node's HDFS listens, its address on its cluster's network alone where it
        // joins the steps' network too, as Hadoop's configuration reads it from the node's environment.
        assertEquals("${env.FLOCI_HDFS_BIND}", site.get("hbase.master.ipc.address"));
        assertEquals("${env.FLOCI_HDFS_BIND}", site.get("hbase.regionserver.ipc.address"));
        assertEquals("${env.FLOCI_HDFS_BIND}", site.get("hbase.master.info.bindAddress"));
        assertEquals("${env.FLOCI_HDFS_BIND}", site.get("hbase.regionserver.info.bindAddress"));
        // Unless the cluster's hbase-site names one; its name is Floci's, as another would stop it.
        Map<String, String> named = EmrHbase.daemonSite(EmrHbase.site(Map.of("hbase.regionserver.ipc.address",
                "10.1.0.1", "hbase.unsafe.regionserver.hostname", "elsewhere"), PRIMARY, 2181, 1),
                "ip-10-1-0-1.ec2.internal");
        assertEquals("10.1.0.1", named.get("hbase.regionserver.ipc.address"));
        assertEquals("ip-10-1-0-1.ec2.internal", named.get("hbase.unsafe.regionserver.hostname"));
    }

    @Test
    void theMastersWebPortAndZookeepersAreThoseTheClassificationsNameAndTheWebInterfaceStaysOn() {
        assertEquals(16010, EmrHbase.masterUiPort(Map.of()));
        assertEquals(16011, EmrHbase.masterUiPort(Map.of("hbase.master.info.port", " 16011 ")));
        assertEquals(2181, EmrHbase.zookeeperPort(Map.of()));
        assertEquals(2182, EmrHbase.zookeeperPort(Map.of("clientPort", "2182")));
        assertEquals(2181, EmrHbase.zookeeperPort(Map.of("clientPort", "elsewhere")));
        // The daemons' site names the master's web port, Floci's where the cluster's would turn the interface off, as
        // the nodes' readiness is read there.
        assertEquals("16011", EmrHbase.daemonSite(EmrHbase.site(Map.of("hbase.master.info.port", "16011"), PRIMARY,
                2181, 1), PRIMARY).get("hbase.master.info.port"));
        assertEquals("16010", EmrHbase.daemonSite(EmrHbase.site(Map.of("hbase.master.info.port", "-1"), PRIMARY,
                2181, 1), PRIMARY).get("hbase.master.info.port"));
    }

    @Test
    void zookeeperIsAStandaloneServerWithTheClustersZooCfgAfterFlocis() {
        assertEquals(List.of("tickTime = 2000", "initLimit = 10", "syncLimit = 5", "dataDir = /mnt/zookeeper",
                "clientPort = 2181", "admin.enableServer = false", "maxClientCnxns = 100"),
                List.of(EmrHbase.zookeeperConfigLines(EmrHbase.zookeeperConfig(Map.of("maxClientCnxns", "100",
                        "tickTime", "2000"))).split("\n")));
    }

    @Test
    void aSitePropertyIsEscapedForXml() {
        assertEquals("<property><name>hbase.coprocessor.region.classes</name><value>a&lt;b&amp;c</value></property>",
                EmrHbase.siteLines(Map.of("hbase.coprocessor.region.classes", "a<b&c")));
    }

    @Test
    void flocisHbaseRunsHbasesLauncherWithTheClustersSiteAndLogPropertiesInAFolderOfItsOwn(@TempDir Path folder)
            throws Exception {
        // An HBase whose launcher prints its configuration folder's files, its Hadoop lookup, and its arguments.
        Path home = folder.resolve("hbase");
        Files.createDirectories(home.resolve("conf"));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("conf/hbase-site.xml"), "<configuration/>\n");
        Files.writeString(home.resolve("conf/log4j2.properties"), "rootLogger = INFO,console\n");
        Path launcher = home.resolve("bin/hbase");
        Files.writeString(launcher, "#!/bin/bash\ncat \"$HBASE_CONF_DIR/hbase-site.xml\" \"$HBASE_CONF_DIR"
                + "/log4j2.properties\"\necho \"lookup=$HBASE_DISABLE_HADOOP_CLASSPATH_LOOKUP\"\necho \"args=$*\"\n");
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path command = folder.resolve("hbase-command");
        assertTrue(EmrHbase.COMMAND.contains(EmrHbase.HOME + "/bin/hbase"));
        Files.writeString(command, EmrHbase.COMMAND.replace(EmrHbase.HOME, home.toString())
                .replace("/tmp/floci-hbase-conf", folder.resolve("conf").toString()));
        ProcessBuilder builder = new ProcessBuilder("bash", command.toString(), "shell", "-n")
                .redirectErrorStream(true);
        builder.environment().put(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(Map.of("hbase.zookeeper.quorum",
                PRIMARY)));
        builder.environment().put(EmrHbase.LOG4J2_VARIABLE, "logger.zk.level = WARN");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));

        assertEquals(0, process.exitValue(), output);
        assertEquals("<configuration>\n<property><name>hbase.zookeeper.quorum</name><value>" + PRIMARY
                + "</value></property>\n</configuration>\nrootLogger = INFO,console\n\nlogger.zk.level = WARN\n"
                + "lookup=true\nargs=shell -n\n", output);
    }

    @Test
    void aCoreNodesRegionServerIsReadyOnceTheMasterListsItsHost() {
        // At the cluster's ports, its region server at whichever port it takes clients on.
        assertEquals("curl -sf -m 5 \"http://$FLOCI_HDFS_HOST:$FLOCI_HBASE_UI_PORT/jmx?qry=Hadoop:service=HBase,"
                + "name=Master,sub=Server\" | grep -q \"$NODE,[0-9]*,\"",
                EmrHbase.regionServerReady("$FLOCI_HDFS_HOST", "$NODE"));
        assertEquals("curl -sf -m 5 \"http://10.0.0.1:$FLOCI_HBASE_UI_PORT/jmx?qry=Hadoop:service=HBase,name=Master,"
                + "sub=Server\" | grep -q \"\\\"masterFinishedInitializationTime\\\": [1-9]\"",
                EmrHbase.masterReady("10.0.0.1"));
        assertEquals("(exec 3<>/dev/tcp/$FLOCI_HDFS_HOST/$FLOCI_ZOOKEEPER_PORT) 2>/dev/null",
                EmrHbase.zookeeperReady("$FLOCI_HDFS_HOST"));
    }
}
