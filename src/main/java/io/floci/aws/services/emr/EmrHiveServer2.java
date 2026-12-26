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
 * Glue, Tez on the cluster's YARN, the cluster's HDFS and metastore, then the proxy users of the nodes' {@code
 * core-site.xml}, as EMR's reads the primary node's, which it checks a client asking it to act for another user
 * against, as Hue does, then its Hive classifications, in a {@code hive-site.xml} of its own, as it makes only Hive's
 * own {@code --hiveconf} settings its sessions', on the primary node, in the node's network namespace, so the cluster,
 * and Hue on that node, reach it at the node's name and {@link #port}. Its Thrift is binary, which no HTTP route of
 * Floci's carries, so clients outside the cluster do not reach it through Floci.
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
     * queries in Amazon EMR"). The cluster's image has no such user, so the server's JVM gets {@link #USER_OPTION}.
     */
    static final String USER = "hive";
    /**
     * The variable of the JVM options the server's launcher, Hive's {@code bin/ext/hiveserver2.sh}, gives it, its own.
     */
    static final String OPTIONS_VARIABLE = "HIVESERVER2_HADOOP_OPTS";
    /**
     * The JVM option that makes {@link #USER} the user the server acts as: under Hadoop's simple authentication, a
     * process with no {@code HADOOP_USER_NAME} variable acts as the user the system property of that name names
     * (Hadoop's {@code UserGroupInformation}). Not the variable, which Hive's {@code Utils.getUGI} takes as the user of
     * every session, so the server would run each client's queries as {@link #USER} rather than as the user the client
     * connects as, which {@code hive.server2.enable.doAs}, on by default, has it act for.
     */
    static final String USER_OPTION = "-DHADOOP_USER_NAME=" + USER;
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

    /**
     * The server's environment: the cluster's {@code hive-env} exports, as its {@code hive-env.sh} gives them on EMR,
     * and {@link #USER_OPTION} ahead of the JVM options an export of {@link #OPTIONS_VARIABLE} gives.
     */
    static Map<String, String> environment(Map<String, String> hiveEnvironment) {
        Map<String, String> environment = new LinkedHashMap<>(hiveEnvironment);
        String options = hiveEnvironment.get(OPTIONS_VARIABLE);
        environment.put(OPTIONS_VARIABLE, options == null ? USER_OPTION : USER_OPTION + " " + options);
        return environment;
    }
}
