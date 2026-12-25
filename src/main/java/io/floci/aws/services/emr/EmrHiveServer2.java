package io.floci.aws.services.emr;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HiveServer2 on a {@code docker} cluster whose {@code Applications} name Hive and that runs YARN: "hive-server2" is
 * among the "Components Installed With Hive" (Release Guide, "Apache Hive"), and its Thrift service is "running by
 * default" on port 10000 (Management Guide, "Amazon EMR service ports"), where the Hive JDBC driver connects, {@code
 * jdbc:hive2://localhost:10000/default} through "an SSH tunnel to the master node" (Release Guide, "Use the Hive JDBC
 * driver"). The cluster's image has it, as it has Hive, so it runs on every such cluster, as Floci's metastore service
 * does. It runs as a command on the cluster, as a Hive step's {@code hive} does, with the same settings, Floci's S3 and
 * Glue, Tez on the cluster's YARN, the cluster's HDFS and metastore, then its Hive classifications, in a {@code
 * hive-site.xml} of its own, as it makes only Hive's own {@code --hiveconf} settings its sessions', on the primary
 * node, in the node's network namespace, so the cluster reaches it at the node's name and {@link #port}. Its Thrift is
 * binary, which no HTTP route of Floci's carries, so clients outside the cluster do not reach it through Floci.
 */
final class EmrHiveServer2 {

    /** The server's name, as the service ports page spells it. */
    static final String APPLICATION = "HiveServer2";
    /** What runs the server in the cluster's image, the {@code hiveserver2} of EMR's Hive. */
    static final String COMMAND = "/usr/bin/hiveserver2";
    /** The port of the server's Thrift service, unless the cluster names another: "HiveServer2 Thrift", 10000. */
    static final int PORT = 10000;
    /** The property of {@code hive-site.xml} that sets the port, as the service ports page names it. */
    static final String PORT_PROPERTY = "hive.server2.thrift.port";
    /**
     * The user the server acts as, as on EMR, whose primary node's {@code /mnt/var/log/hive} holds a {@code
     * hive-server2.log} of the {@code hive} user's (Knowledge Center, "Use logs to troubleshoot issues with Hive
     * queries in Amazon EMR"). The cluster's image has no such user, and under Hadoop's simple authentication a process
     * acts as the one {@link #USER_VARIABLE} names, as Oozie's server does.
     */
    static final String USER = "hive";
    /** The variable naming the user a process of Hadoop acts as under its simple authentication. */
    static final String USER_VARIABLE = "HADOOP_USER_NAME";
    /**
     * The properties of the cluster's {@code core-site.xml} that let the server act for its users, as the release
     * image's own {@code core-site.xml} does, which names "hadoop.proxyuser.hive.hosts" and "groups": toward HDFS and
     * YARN for the users its clients connect as, and toward the metastore service, whose notifications, which the
     * server reads as it starts, Hive 3 gives only a proxy user ({@code hive.metastore.event.db.notification.api.auth},
     * on by default).
     */
    static final Map<String, String> PROXY_USER = ClusterStorage.Yarn.proxyUser(USER);

    private EmrHiveServer2() {
    }

    /**
     * The port the server's Thrift service listens on with the cluster's {@code hive-site}: its {@link #PORT_PROPERTY},
     * else {@link #PORT}; a value that names no port gives way to the default.
     */
    static int port(Map<String, String> hiveSite) {
        return EmrSparkSteps.port(hiveSite.get(PORT_PROPERTY), PORT);
    }

    /** The server's environment: the user it acts as ({@link #USER}), then the cluster's {@code hive-env} exports. */
    static Map<String, String> environment(Map<String, String> hiveEnvironment) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put(USER_VARIABLE, USER);
        environment.putAll(hiveEnvironment);
        return environment;
    }
}
