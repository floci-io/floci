package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It starts bash to run Floci's hbase, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrHbaseTest {

    private static final String PRIMARY = "ip-10-0-0-1.ec2.internal";

    @Test
    void theClustersSiteIsADistributedHbaseOnItsHdfsAndZookeeperWithItsClassificationAfterFlocis() {
        Map<String, String> site = EmrHbase.site(Map.of("hbase.rootdir", "hdfs://elsewhere:8020/hbase",
                "hbase.regionserver.handler.count", "60"), PRIMARY, 2182, 2, null, false);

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
                EmrHbase.site(Map.of(), PRIMARY, 2181, 1, null, false).get("hbase.rootdir"));
    }

    @Test
    void hbaseOnS3KeepsItsRootFolderWhereTheClusterNamesItReachingFlocisS3AndItsWriteAheadLogsInItsHdfs() {
        Map<String, String> s3 = new LinkedHashMap<>();
        s3.put("fs.s3a.endpoint", "http://floci:4566");
        s3.put("fs.s3.impl", "org.apache.hadoop.fs.s3a.S3AFileSystem");
        Map<String, String> site = EmrHbase.site(Map.of("hbase.rootdir", "s3://tables/hbase/",
                "fs.s3a.endpoint", "http://elsewhere:4566"), PRIMARY, 2181, 2, s3, false);

        assertEquals("s3://tables/hbase/", site.get("hbase.rootdir"));
        assertEquals("hdfs://" + PRIMARY + ":8020/user/hbase/WAL", site.get("hbase.wal.dir"));
        assertEquals("org.apache.hadoop.fs.s3a.S3AFileSystem", site.get("fs.s3.impl"));
        // Floci's settings come first, so the cluster's own win in their place.
        assertEquals("http://elsewhere:4566", site.get("fs.s3a.endpoint"));
        assertEquals(List.of("hbase.cluster.distributed", "hbase.wal.dir", "fs.s3a.endpoint", "fs.s3.impl",
                "hbase.zookeeper.quorum", "hbase.zookeeper.property.clientPort", "dfs.replication", "hbase.rootdir"),
                List.copyOf(site.keySet()));
    }

    @Test
    void hbaseRunsOnTheReleasesHadoopFromTheFirstReleaseWhoseHadoopItIsTestedOn() {
        assertFalse(EmrHbase.onReleaseHadoop("emr-6.14.0"));
        assertTrue(EmrHbase.onReleaseHadoop("emr-6.15.0"));
        assertTrue(EmrHbase.onReleaseHadoop("emr-7.5.0"));
    }

    @Test
    void hbaseOnS3DoesNotRunOnAnEarlierReleaseOrWithoutAnS3RootFolder() {
        Map<String, String> s3 = Map.of("hbase.emr.storageMode", " S3 ");
        Map<String, String> root = Map.of("hbase.rootdir", "s3://tables/");

        assertTrue(EmrHbase.onS3(s3));
        assertFalse(EmrHbase.onS3(Map.of("hbase.emr.storageMode", "hdfs")));
        assertFalse(EmrHbase.onS3(Map.of()));
        assertNull(EmrHbase.refusal("emr-7.5.0", s3, root));
        assertNull(EmrHbase.refusal("emr-7.5.0", s3, Map.of("hbase.rootdir", "s3a://tables/hbase")));
        assertEquals("HBase on Amazon S3 runs on the release's Hadoop, and HBase 2.6 is tested on Hadoop 3.3.5 and"
                + " later, which releases from emr-6.15.0 ship, not on emr-6.14.0's",
                EmrHbase.refusal("emr-6.14.0", s3, root));
        assertEquals(EmrHbase.NO_S3_ROOT, EmrHbase.refusal("emr-7.5.0", s3, Map.of()));
        assertEquals(EmrHbase.NO_S3_ROOT, EmrHbase.refusal("emr-7.5.0", s3,
                Map.of("hbase.rootdir", "hdfs://elsewhere:8020/hbase")));
        // A bucket's root takes the slash at its end the Release Guide asks for.
        assertEquals(EmrHbase.NO_S3_ROOT, EmrHbase.refusal("emr-7.5.0", s3, Map.of("hbase.rootdir", "s3://tables")));
        // HBase on HDFS runs on any release.
        assertNull(EmrHbase.refusal("emr-6.14.0", Map.of(), Map.of()));
    }

    @Test
    void aRegionServerGoesByItsNodesHostAsTheMastersReverseDnsWouldNameItAfterItsContainer() {
        Map<String, String> site = EmrHbase.daemonSite(EmrHbase.site(Map.of(), PRIMARY, 2181, 1, null, false),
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
                "10.1.0.1", "hbase.unsafe.regionserver.hostname", "elsewhere"), PRIMARY, 2181, 1, null, false),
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
                2181, 1, null, false), PRIMARY).get("hbase.master.info.port"));
        assertEquals("16010", EmrHbase.daemonSite(EmrHbase.site(Map.of("hbase.master.info.port", "-1"), PRIMARY,
                2181, 1, null, false), PRIMARY).get("hbase.master.info.port"));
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
                + "/log4j2.properties\"\necho \"lookup=$HBASE_DISABLE_HADOOP_CLASSPATH_LOOKUP\"\n"
                + "echo \"classpath=$HBASE_CLASSPATH\"\necho \"args=$*\"\n");
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxr-xr-x"));
        // HBase on its own Hadoop jars leaves the image's off its class path; on the release's, the launcher finds it,
        // and S3A's AWS SDK goes on it from where the image has it, here nowhere.
        for (boolean releaseHadoop : List.of(false, true)) {
            Path command = folder.resolve("hbase-command");
            String text = EmrHbase.command(releaseHadoop, false);
            assertTrue(text.contains(EmrHbase.HOME + "/bin/hbase"));
            assertEquals(releaseHadoop, text.contains(" " + EmrServerlessSparkRunner.AWS_SDK_JARS.get(1) + ";"));
            Files.writeString(command, text.replace(EmrHbase.HOME, home.toString())
                    .replace("/tmp/floci-hbase-conf", folder.resolve("conf").toString()));
            ProcessBuilder builder = new ProcessBuilder("bash", command.toString(), "shell", "-n")
                    .redirectErrorStream(true);
            builder.environment().remove("HBASE_DISABLE_HADOOP_CLASSPATH_LOOKUP");
            builder.environment().remove("HBASE_CLASSPATH");
            builder.environment().put(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(Map.of("hbase.zookeeper.quorum",
                    PRIMARY)));
            builder.environment().put(EmrHbase.LOG4J2_VARIABLE, "logger.zk.level = WARN");
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));

            assertEquals(0, process.exitValue(), output);
            assertEquals("<configuration>\n<property><name>hbase.zookeeper.quorum</name><value>" + PRIMARY
                    + "</value></property>\n</configuration>\nrootLogger = INFO,console\n\nlogger.zk.level = WARN\n"
                    + "lookup=" + (releaseHadoop ? "" : "true") + "\nclasspath=\nargs=shell -n\n", output);
        }
    }

    @Test
    void onAClusterWithPhoenixFlocisHbaseHasPhoenixsServerJarOnItsClassPathNotTheLinkToIt(@TempDir Path folder)
            throws Exception {
        // An HBase whose launcher prints its class path, and Phoenix's server jar beside the link Phoenix's build has.
        Path home = folder.resolve("hbase");
        Files.createDirectories(home.resolve("conf"));
        Files.createDirectories(home.resolve("bin"));
        Files.writeString(home.resolve("conf/hbase-site.xml"), "<configuration/>\n");
        Path launcher = home.resolve("bin/hbase");
        Files.writeString(launcher, "#!/bin/bash\necho \"classpath=$HBASE_CLASSPATH\"\n");
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path phoenix = Files.createDirectories(folder.resolve("phoenix"));
        Path jar = Files.writeString(phoenix.resolve("phoenix-server-hbase-2.6-5.3.0.jar"), "classes");
        Files.createSymbolicLink(phoenix.resolve("phoenix-server-hbase-2.6.jar"), jar.getFileName());
        Path command = folder.resolve("hbase-command");
        String text = EmrHbase.command(false, true);
        assertTrue(text.contains(EmrPhoenix.SERVER_CLASSPATH), text);
        assertFalse(EmrHbase.command(false, false).contains("phoenix"));
        Files.writeString(command, text.replace(EmrHbase.HOME, home.toString())
                .replace(EmrPhoenix.HOME, phoenix.toString())
                .replace("/tmp/floci-hbase-conf", folder.resolve("conf").toString()));
        ProcessBuilder builder = new ProcessBuilder("bash", command.toString(), "master", "start")
                .redirectErrorStream(true);
        builder.environment().remove("HBASE_CLASSPATH");
        builder.environment().put(EmrHbase.SITE_VARIABLE, "");
        builder.environment().remove(EmrHbase.LOG4J2_VARIABLE);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));

        assertEquals(0, process.exitValue(), output);
        assertEquals("classpath=:" + jar + "\n", output);
    }

    @Test
    void onAClusterWithPhoenixTheSiteHasTheWalCodecItsIndexesNeedWhichTheClustersHbaseSiteReplaces() {
        String codec = "hbase.regionserver.wal.codec";

        assertEquals("org.apache.hadoop.hbase.regionserver.wal.IndexedWALEditCodec",
                EmrHbase.site(Map.of(), PRIMARY, 2181, 1, null, true).get(codec));
        assertNull(EmrHbase.site(Map.of(), PRIMARY, 2181, 1, null, false).get(codec));
        assertEquals("org.example.Codec",
                EmrHbase.site(Map.of(codec, "org.example.Codec"), PRIMARY, 2181, 1, null, true).get(codec));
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
