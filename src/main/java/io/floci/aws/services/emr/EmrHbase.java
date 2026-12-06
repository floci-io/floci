package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Apache HBase on a {@code docker} cluster whose {@code Applications} name it, with {@code
 * floci.services.emr.hbase.enabled} on: "HBase runs on top of Hadoop Distributed File System (HDFS)", and EMR installs
 * {@code hbase-hmaster}, {@code hbase-region-server} and {@code zookeeper-server} with it. No AWS image carries HBase
 * or ZooKeeper, so the cluster's image takes Apache's builds ({@link HbaseDistribution}): its primary node runs
 * ZooKeeper and HBase's master, and each core node a region server, which the primary node runs itself where the
 * cluster has none, as it runs a DataNode then. HBase's root folder is in the cluster's HDFS, under {@link
 * #ROOT_FOLDER}, or in S3 where the cluster's {@code hbase} classification says so ({@link #STORAGE_MODE}), HBase then
 * running on the release's own Hadoop, whose S3A reaches Floci's S3 ({@link #onReleaseHadoop}); the cluster's {@code
 * hbase-site} properties go after Floci's, its {@code hbase-log4j2} ones after the
 * image's {@code log4j2.properties}, the variables its {@code hbase-env} exports into HBase's environment, and its
 * {@code zookeeper-config} properties into ZooKeeper's {@code zoo.cfg}, after Floci's. A step runs {@code hbase shell}
 * as EMR's does on the primary node ("Run hbase shell"), reaching the cluster's ZooKeeper.
 */
final class EmrHbase {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "HBase";
    /**
     * HBase's master's web interface, which EMR serves on the primary node: "http://master-public-dns-name:16010/",
     * unless the cluster's {@code hbase-site} names another {@code hbase.master.info.port} ({@link #masterUiPort}).
     */
    static final int MASTER_UI_PORT = 16010;
    /** The label of the host of a cluster's own that reaches its master's web interface through Floci. */
    static final String HOST_LABEL = "emr-hbase";
    /**
     * Why the host of a cluster's own does not reach its master's web interface with IAM enforcement on; no source
     * gives it, as no AWS API serves the interface: the cluster's id.
     */
    static final String UI_REFUSED = "The web interface of HBase's master on EMR cluster %s takes no credentials, and"
            + " on AWS only those who reach the primary node's network reach it, so Floci does not serve it with IAM"
            + " enforcement on, where any caller reaching Floci would read the cluster's tables.";
    /**
     * The port ZooKeeper takes its clients on, on the primary node, unless the cluster's {@code zookeeper-config} names
     * another {@code clientPort} ({@link #zookeeperPort}).
     */
    static final int ZOOKEEPER_PORT = 2181;
    /** Where the cluster's image keeps HBase and ZooKeeper. */
    static final String HOME = "/usr/lib/hbase";
    static final String ZOOKEEPER_HOME = "/usr/lib/zookeeper";
    /** HBase's root folder in the cluster's HDFS, EMR's. */
    static final String ROOT_FOLDER = "/user/hbase";
    /**
     * Where HBase on S3 keeps its write-ahead logs: in the cluster's HDFS, as "WAL is the only Apache HBase component
     * that gets stored in the local disk for clusters" then (Release Guide, "Write-ahead logs (WAL) for Amazon EMR").
     */
    static final String WAL_FOLDER = ROOT_FOLDER + "/WAL";
    /**
     * The property of the cluster's {@code hbase} classification that puts HBase's root folder in S3, given {@link
     * #S3_STORAGE}, with an {@code s3://} {@code hbase.rootdir} in its {@code hbase-site} (Release Guide, "HBase on
     * Amazon S3").
     */
    static final String STORAGE_MODE = "hbase.emr.storageMode";
    static final String S3_STORAGE = "s3";
    /**
     * Why Floci runs no HBase on a cluster whose {@code hbase} classification asks for HBase on S3; no source gives
     * these, as EMR runs it: the release, for the first.
     */
    static final String RELEASE_HADOOP_REFUSED = "HBase on Amazon S3 runs on the release's Hadoop, and HBase 2.6 is"
            + " tested on Hadoop 3.3.5 and later, which releases from emr-6.15.0 ship, not on %s's";
    static final String NO_S3_ROOT = "its hbase classification puts HBase's root folder in S3, and its hbase-site's"
            + " hbase.rootdir names no s3:// location, a bucket's root with a slash at its end";
    /**
     * Set on a node that runs HBase's daemons: on the primary node ZooKeeper and the master, on a core node a region
     * server.
     */
    static final String DAEMONS_VARIABLE = "FLOCI_HBASE";
    /** The variables Floci's {@code hbase} writes HBase's {@code hbase-site.xml} and log properties from. */
    static final String SITE_VARIABLE = EmrServerlessSparkRunner.HBASE_SITE_VARIABLE;
    static final String LOG4J2_VARIABLE = "FLOCI_HBASE_LOG4J2";
    /** The variable the primary node writes ZooKeeper's {@code zoo.cfg} from. */
    static final String ZOOKEEPER_CONFIG_VARIABLE = "FLOCI_ZOOKEEPER_CONFIG";
    /**
     * The variables a node running HBase's daemons finds the cluster's ports in, ZooKeeper's and the master's web
     * interface's, which the node's checks of their readiness ask at.
     */
    static final String ZOOKEEPER_PORT_VARIABLE = "FLOCI_ZOOKEEPER_PORT";
    static final String MASTER_UI_PORT_VARIABLE = "FLOCI_HBASE_UI_PORT";
    /** The folder of the cluster's image holding Floci's {@code hbase}, and its name. */
    static final String COMMAND_FOLDER = "/usr/bin";
    static final String COMMAND_NAME = "hbase";
    // Floci's hbase (command): the launcher with a configuration folder of the call's own, then, for HBase on the
    // release's Hadoop, S3A's AWS SDK on its class path, or, for HBase on its own Hadoop jars, the image's Hadoop left
    // off it.
    private static final String COMMAND = """
            #!/bin/bash
            conf=$(mktemp -d /tmp/floci-hbase-conf.XXXXXX) || exit
            cp %1$s/conf/* "$conf"/ || exit
            printf '%%s\\n' '<configuration>' "$%2$s" '</configuration>' > "$conf/hbase-site.xml" || exit
            [ -z "$%3$s" ] || printf '\\n%%s\\n' "$%3$s" >> "$conf/log4j2.properties" || exit
            [ -d /usr/lib/jvm/jre-17 ] && export JAVA_HOME=/usr/lib/jvm/jre-17
            export HBASE_CONF_DIR="$conf" HBASE_LOG_DIR="${HBASE_LOG_DIR:-/tmp/floci-hbase-logs}"
            %4$sexec %1$s/bin/hbase "$@"
            """;
    /**
     * The address a node's HBase daemons listen on, as its HDFS and YARN do: the node's address on its cluster's
     * network alone where it joins the steps' network too, which other clusters' steps share, else every address (see
     * EmrClusterStorage's BIND_SETUP), which Hadoop's configuration reads from the node's environment as HBase starts
     * (measured on HBase 2.6.4's hadoop-common 3.4.2).
     */
    static final String BIND_ADDRESS = "${env.FLOCI_HDFS_BIND}";

    private EmrHbase() {
    }

    /**
     * Floci's {@code hbase}: Apache HBase's launcher on the image's Java 17, with a configuration folder of the call's
     * own, as daemons and steps may run it at once in one container, holding the image's HBase configuration, the
     * cluster's {@code hbase-site.xml} ({@link #SITE_VARIABLE}) and its log properties after the image's, its logs in a
     * folder it can write; on the release's Hadoop, which the launcher finds through the image's {@code hadoop}, where
     * the image's HBase runs on it ({@link #onReleaseHadoop}), with the AWS SDK the release's S3A needs, which that
     * lookup leaves out ({@link EmrServerlessSparkRunner#AWS_SDK_JARS}), else on HBase's own Hadoop jars alone, which
     * the image's would meet on one class path otherwise; with Phoenix's server jar too where the image has {@code
     * phoenix} ({@link EmrPhoenix#SERVER_CLASSPATH}).
     */
    static String command(boolean releaseHadoop, boolean phoenix) {
        return COMMAND.formatted(HOME, SITE_VARIABLE, LOG4J2_VARIABLE, (releaseHadoop
                ? "sdk=; for jar in " + String.join(" ", EmrServerlessSparkRunner.AWS_SDK_JARS)
                        + "; do [ -f \"$jar\" ] && sdk=\"$sdk:$jar\"; done\n"
                        + "export HBASE_CLASSPATH=\"${HBASE_CLASSPATH:-}$sdk\"\n"
                : "export HBASE_DISABLE_HADOOP_CLASSPATH_LOOKUP=true\n")
                + (phoenix ? EmrPhoenix.SERVER_CLASSPATH : ""));
    }

    /**
     * Whether a release's image keeps HBase without the Hadoop jars Apache's build bundles, HBase running on the
     * release's Hadoop, as "In distributed mode, it is critical that the version of Hadoop that is out on your cluster
     * match what is under HBase. Replace the hadoop jars found in the HBase lib directory with the equivalent hadoop
     * jars from the version you are running on your cluster" (HBase's reference guide), and as HBase on S3 needs the
     * release's S3A, which needs the release's Hadoop (measured on emr-7.5.0's Hadoop 3.4.0-amzn-1: beside HBase's own
     * Apache Hadoop 3.4.2 jars it fails, NoSuchMethodError, on S3AFileStatus.initializeMetadata). HBase 2.6 is "Tested
     * to be fully-functional" on Hadoop 3.3.5 and later, and "Known to not be fully-functional" on Hadoop 3.3.4 and
     * earlier (its Hadoop version support matrix), so from emr-6.15.0, which ships Hadoop 3.3.6, where emr-6.14.0
     * ships 3.3.3 (Release Guide, the releases' component versions); HBase on an earlier release keeps its own jars.
     */
    static boolean onReleaseHadoop(String releaseLabel) {
        return EmrService.releaseAtLeast(releaseLabel, 6, 15, 0);
    }

    /** Whether a cluster's {@code hbase} classification puts HBase's root folder in S3 ({@link #STORAGE_MODE}). */
    static boolean onS3(Map<String, String> hbase) {
        String mode = hbase.get(STORAGE_MODE);
        return mode != null && S3_STORAGE.equalsIgnoreCase(mode.trim());
    }

    /**
     * Why Floci runs no HBase on a cluster of {@code releaseLabel} with these {@code hbase} and {@code hbase-site}
     * classifications, null where it runs it: HBase on S3 on a release whose Hadoop HBase does not run on ({@link
     * #onReleaseHadoop}), or whose root folder is not in S3, as nothing else would hold it then, a bucket's root with
     * the slash "you must add ... at the end" (Release Guide, "HBase on Amazon S3").
     */
    static String refusal(String releaseLabel, Map<String, String> hbase, Map<String, String> site) {
        if (!onS3(hbase)) {
            return null;
        }
        String root = site.get("hbase.rootdir");
        if (root == null || !root.trim().matches("(?i)s3a?://[^/]+/.*")) {
            return NO_S3_ROOT;
        }
        return onReleaseHadoop(releaseLabel) ? null : String.format(RELEASE_HADOOP_REFUSED, releaseLabel);
    }

    /**
     * The cluster's {@code hbase-site.xml}: a distributed HBase whose root folder is in the cluster's HDFS, on the
     * primary node named {@code primaryHost}, as is its ZooKeeper, at {@code zookeeperPort}, or, given {@code s3}, the
     * settings that reach Floci's S3, in the S3 location of the cluster's {@code hbase.rootdir}, its write-ahead logs
     * in that HDFS, under {@link #WAL_FOLDER}; files kept in {@code replication} copies, the cluster's HDFS's, where
     * HBase's own default is 3; on a cluster with {@code phoenix}, the WAL codec Phoenix's indexes need ({@link
     * EmrPhoenix#WAL_CODEC}); and the cluster's {@code hbase-site} after these, each in its place.
     */
    static Map<String, String> site(Map<String, String> classification, String primaryHost, int zookeeperPort,
                                    int replication, Map<String, String> s3, boolean phoenix) {
        Map<String, String> site = new LinkedHashMap<>();
        site.put("hbase.cluster.distributed", "true");
        if (s3 != null) {
            site.put("hbase.wal.dir", "hdfs://" + primaryHost + ":8020" + WAL_FOLDER);
            site.putAll(s3);
        } else {
            site.put("hbase.rootdir", "hdfs://" + primaryHost + ":8020" + ROOT_FOLDER);
        }
        site.put("hbase.zookeeper.quorum", primaryHost);
        site.put("hbase.zookeeper.property.clientPort", String.valueOf(zookeeperPort));
        site.put("dfs.replication", String.valueOf(replication));
        if (phoenix) {
            site.putAll(EmrPhoenix.WAL_CODEC);
        }
        site.putAll(classification);
        return site;
    }

    /**
     * The {@code hbase-site.xml} of a node's HBase daemons: the cluster's; the master's and region server's RPC and web
     * servers on {@link #BIND_ADDRESS}, unless the cluster's {@code hbase-site} names an address of their own, as a
     * node's other network, the steps', reaches none; the node's {@code host} as the name its region server goes by,
     * where the master would name it after its container, which Docker's reverse DNS gives, and the region server, told
     * a name other than its own, stops ("Master passed us a different hostname to use", measured on HBase 2.6.4); and
     * the master's web interface on a port, {@link #masterUiPort}'s, as the nodes' readiness is read there, where the
     * cluster's {@code hbase-site} would turn it off.
     */
    static Map<String, String> daemonSite(Map<String, String> site, String host) {
        Map<String, String> daemon = new LinkedHashMap<>(site);
        daemon.putIfAbsent("hbase.master.ipc.address", BIND_ADDRESS);
        daemon.putIfAbsent("hbase.regionserver.ipc.address", BIND_ADDRESS);
        daemon.putIfAbsent("hbase.master.info.bindAddress", BIND_ADDRESS);
        daemon.putIfAbsent("hbase.regionserver.info.bindAddress", BIND_ADDRESS);
        daemon.put("hbase.unsafe.regionserver.hostname", host);
        daemon.put("hbase.master.info.port", String.valueOf(masterUiPort(site)));
        return daemon;
    }

    /**
     * The port of the master's web interface an {@code hbase-site} names, {@link #MASTER_UI_PORT} where it names none.
     */
    static int masterUiPort(Map<String, String> site) {
        return port(site.get("hbase.master.info.port"), MASTER_UI_PORT);
    }

    /**
     * The port ZooKeeper takes its clients on with a cluster's {@code zookeeper-config}, {@link #ZOOKEEPER_PORT} where
     * it names none.
     */
    static int zookeeperPort(Map<String, String> classification) {
        return port(classification.get("clientPort"), ZOOKEEPER_PORT);
    }

    // The port a property names, or otherwise, a value that is no port, such as -1, which turns a web interface off.
    private static int port(String value, int otherwise) {
        try {
            int port = value != null ? Integer.parseInt(value.trim()) : otherwise;
            return port > 0 && port <= 65535 ? port : otherwise;
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    /** Whether ZooKeeper at {@code address} takes connections, at the cluster's port. */
    static String zookeeperReady(String address) {
        return "(exec 3<>/dev/tcp/" + address + "/$" + ZOOKEEPER_PORT_VARIABLE + ") 2>/dev/null";
    }

    /**
     * Whether HBase's master, its web interface at {@code address} on the primary node, has finished initializing,
     * which it needs a region server for: until it has, a table cannot be made ("PleaseHoldException: Master is
     * initializing"), and its JMX gives {@code masterFinishedInitializationTime} 0 (measured on HBase 2.6.4).
     */
    static String masterReady(String address) {
        return "curl -sf -m 5 \"http://" + address + ":$" + MASTER_UI_PORT_VARIABLE
                + "/jmx?qry=Hadoop:service=HBase,name=Master,sub=Server\""
                + " | grep -q \"\\\"masterFinishedInitializationTime\\\": [1-9]\"";
    }

    /**
     * ZooKeeper's {@code zoo.cfg} on the primary node: a standalone server on {@link #ZOOKEEPER_PORT}, its data in the
     * node's volume, its admin server off, as nothing reads it; then the cluster's {@code zookeeper-config}, each in
     * its place.
     */
    static Map<String, String> zookeeperConfig(Map<String, String> classification) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("tickTime", "2000");
        config.put("initLimit", "10");
        config.put("syncLimit", "5");
        config.put("dataDir", "/mnt/zookeeper");
        config.put("clientPort", String.valueOf(ZOOKEEPER_PORT));
        config.put("admin.enableServer", "false");
        config.putAll(classification);
        return config;
    }

    /**
     * Whether the master on the primary node named {@code primaryHost}, at the cluster's port, lists the region server
     * of the node named {@code host} as live, as its host, port and start code, at whichever port the cluster's
     * {@code hbase-site} gives it.
     */
    static String regionServerReady(String primaryHost, String host) {
        return "curl -sf -m 5 \"http://" + primaryHost + ":$" + MASTER_UI_PORT_VARIABLE
                + "/jmx?qry=Hadoop:service=HBase,name=Master,sub=Server\" | grep -q \"" + host + ",[0-9]*,\"";
    }

    /** {@code site} as the lines of an {@code hbase-site.xml}'s properties, each escaped for XML. */
    static String siteLines(Map<String, String> site) {
        return site.entrySet().stream()
                .map(property -> EmrServerlessSparkRunner.siteProperty(property.getKey(), property.getValue()))
                .collect(Collectors.joining("\n"));
    }

    /** {@code config} as the lines of a {@code zoo.cfg}, a Java properties file. */
    static String zookeeperConfigLines(Map<String, String> config) {
        return EmrServerlessSparkRunner.propertiesLines(config);
    }

    /** The variables a cluster's {@code hbase-env} exports, as a container's environment takes them. */
    static List<String> environment(Map<String, String> exports) {
        return exports.entrySet().stream().map(variable -> variable.getKey() + "=" + variable.getValue()).toList();
    }
}
