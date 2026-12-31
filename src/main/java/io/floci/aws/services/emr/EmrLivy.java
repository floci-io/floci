package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Apache Livy's server on a {@code docker} cluster whose {@code Applications} name Livy, with {@code
 * floci.services.emr.livy.enabled} on: "Livy enables interaction over a REST interface with an EMR cluster running
 * Spark" (Release Guide, "Apache Livy"), and "is included in Amazon EMR release version 5.9.0 and later". No AWS
 * image carries Livy's server, so the cluster's image takes Apache's build ({@link LivyDistribution}) in {@link
 * #HOME}, beside the {@code /usr/lib/livy} of EMR Serverless's own Livy 0.7.1 jars, which Livy 0.8.0 would otherwise
 * load with its own. The server runs as a command on the cluster, as a step's command does ({@link
 * EmrService#runOnCluster}): in a container of the cluster's image on its network, with the cluster's Spark settings
 * and its instance profile's credentials, so each of its sessions and batches is a YARN application on the cluster.
 * It listens on {@link #PORT}, the Management Guide's "http://master-public-dns-name:8998/", or the {@code
 * livy.server.port} the cluster's {@code livy-conf} names, which Floci reaches and serves to clients outside the
 * cluster ({@link EmrLivyRoutes}). Its {@code livy.conf} is Floci's, then the cluster's {@code livy-conf}; its {@code
 * livy-env.sh} Floci's, then the variables the cluster's {@code livy-env} exports; and its {@code log4j.properties}
 * Livy's own, then the cluster's {@code livy-log4j}. With the cluster's in-transit encryption it serves HTTPS alone
 * from emr-7.4.0 ({@link #TLS_VARIABLE}).
 */
final class EmrLivy {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Livy";
    /** Where the cluster's image keeps Floci's Livy server. */
    static final String HOME = "/usr/lib/livy-server";
    /** The port Livy's server listens on, unless the cluster names another {@link #PORT_PROPERTY}. */
    static final int PORT = 8998;
    /** The setting of the port, which Livy reads from its {@code livy.conf}. */
    static final String PORT_PROPERTY = "livy.server.port";
    /** The label of the host of a cluster's own that reaches its Livy server through Floci. */
    static final String HOST_LABEL = "emr-livy";
    /**
     * Why the host of a cluster's own does not reach its Livy server with IAM enforcement on; no source gives it, as no
     * AWS API serves Livy: the cluster's id.
     */
    static final String SERVER_REFUSED = "Livy's server on EMR cluster %s takes no credentials, and on AWS only those"
            + " who reach the primary node's network reach it, so Floci does not serve it with IAM enforcement on,"
            + " where any caller reaching Floci would run code on the cluster.";
    /** The lines of the cluster's {@code livy-conf}, which follow Floci's in {@code livy.conf}. */
    static final String CONF_VARIABLE = "FLOCI_LIVY_CONF";
    /** The {@code export} lines of the cluster's {@code livy-env}, which follow Floci's in {@code livy-env.sh}. */
    static final String ENV_VARIABLE = "FLOCI_LIVY_ENV";
    /** The lines of the cluster's {@code livy-log4j}, which follow Livy's in {@code log4j.properties}. */
    static final String LOG4J_VARIABLE = "FLOCI_LIVY_LOG4J";
    /** The port the server listens on ({@link #port}). */
    static final String PORT_VARIABLE = "FLOCI_LIVY_PORT";
    /**
     * Set where the server serves HTTPS on its port in place of HTTP: "By default, Livy supports TLS when in-transit
     * encryption is enabled in Amazon EMR clusters", on {@code livy.server.port} from emr-7.4.0 (Management Guide, the
     * in-transit table), as "Beginning with release 7.4.0, HTTPS is enabled with Apache Livy by default" (Release
     * Guide, "Enabling HTTPS with Apache Livy"). Its {@code livy.conf} then names the key store, and its passwords,
     * that the node's ssl-server.xml names ({@link EmrTlsCertificates#SSL_SERVER_READER}), as that topic's commands for
     * an earlier release have it; with {@code livy.keystore} set Livy serves HTTPS alone (Livy 0.8.0's {@code
     * WebServer}).
     */
    static final String TLS_VARIABLE = "FLOCI_LIVY_HTTPS";
    /**
     * The name of the cluster's primary node, whose network the server shares, as it runs there on EMR, which a
     * cluster-mode session's driver, on a core node, calls the server back at.
     */
    static final String HOST_VARIABLE = "FLOCI_LIVY_HOST";
    /** The folder of the cluster's image holding Floci's command for the server, and its name. */
    static final String COMMAND_FOLDER = HOME + "/bin";
    static final String COMMAND_NAME = "floci-livy-server";
    /**
     * The Java Livy's server runs on, where the image has it: from release 7.0.0 EMR "ships with Amazon Corretto 17
     * (built on OpenJDK) by default for applications that support Corretto 17 (JDK 17), with the exception of Apache
     * Livy" (Release Guide, the release notes' default Java versions).
     */
    static final String JAVA_8_HOME = "/usr/lib/jvm/java-1.8.0";
    /**
     * Floci's command for the server, which runs after Floci's Spark and Hadoop configurations of the container's own
     * are set up, as a step's command does. It takes EMR Serverless's Livy jars off the class path the image's {@code
     * spark-defaults.conf} gives drivers, as Livy ships its own; gives Livy's own YARN client, which looks its
     * sessions' applications up, a {@code yarn-site.xml} of the container's own with the timeline service's client off,
     * as Livy's Hadoop 2.7.3 client cannot make one ("NoClassDefFoundError: com/sun/jersey/api/client/config/
     * ClientConfig", measured on Livy 0.8.0), and its sessions would stay {@code starting}: in Livy's configuration
     * folder, which Livy's launcher puts on the server's class path right after its jars, ahead of {@code
     * HADOOP_CONF_DIR} and {@code YARN_CONF_DIR}, so Hadoop finds it first; writes Livy's {@code
     * livy.conf}, YARN as its Spark's master, the key store where it serves HTTPS ({@link #TLS_VARIABLE}), then the
     * cluster's {@code livy-conf}, then the address and port Floci reaches it at, which the cluster's do not change,
     * and its {@code livy-client.conf}, the server's name on the cluster's network for a cluster-mode driver to call it
     * back at; its {@code livy-env.sh}, Java 8 and a log folder, then the cluster's {@code livy-env}; and its {@code
     * log4j.properties}, Livy's, its log on the standard error, then the cluster's {@code livy-log4j}. Livy's {@code
     * livy-server} without an argument runs the server in the foreground, so the command runs as long as it does.
     */
    static final String SERVER_COMMAND = """
            #!/bin/bash
            conf=/tmp/floci-livy-conf
            mkdir -p "$conf" /tmp/floci-livy-logs || exit
            spark_defaults="${SPARK_CONF_DIR:-/usr/lib/spark/conf}/spark-defaults.conf"
            if [ -f "$spark_defaults" ]; then
              sed -i -E 's#/usr/lib/livy/[^/:[:space:]]+/\\*:?##g' "$spark_defaults" || exit
            fi
            hadoop_conf="${HADOOP_CONF_DIR:-/etc/hadoop/conf}"
            %9$s
            {
              echo '<configuration xmlns:xi="http://www.w3.org/2001/XInclude">'
              [ ! -f "$hadoop_conf/yarn-site.xml" ] || echo "<xi:include href=\\"file://$hadoop_conf/yarn-site.xml\\"/>"
              echo '<property><name>yarn.timeline-service.enabled</name><value>false</value></property>'
              echo '</configuration>'
            } > "$conf/yarn-site.xml" || exit
            {
              echo 'livy.spark.master = yarn'
              if [ -n "${%8$s:-}" ]; then
                echo "livy.keystore = $(ssl_server keystore.location)"
                echo "livy.keystore.password = $(ssl_server keystore.password)"
                echo "livy.key-password = $(ssl_server keystore.keypassword)"
              fi
              [ -z "${%2$s:-}" ] || printf '%%s\\n' "$%2$s"
              echo 'livy.server.host = 0.0.0.0'
              echo "livy.server.port = $%5$s"
            } > "$conf/livy.conf" || exit
            echo "livy.rsc.launcher.address = $%6$s" > "$conf/livy-client.conf" || exit
            {
              [ ! -d %7$s ] || echo 'export JAVA_HOME=%7$s'
              echo 'export LIVY_LOG_DIR=/tmp/floci-livy-logs'
              echo 'export LIVY_PID_DIR=/tmp/floci-livy-logs'
              [ -z "${%3$s:-}" ] || printf '%%s\\n' "$%3$s"
            } > "$conf/livy-env.sh" || exit
            cp %1$s/conf/log4j.properties.template "$conf/log4j.properties" || exit
            [ -z "${%4$s:-}" ] || printf '\\n%%s\\n' "$%4$s" >> "$conf/log4j.properties" || exit
            export LIVY_CONF_DIR="$conf"
            exec %1$s/bin/livy-server
            """.formatted(HOME, CONF_VARIABLE, ENV_VARIABLE, LOG4J_VARIABLE, PORT_VARIABLE, HOST_VARIABLE,
            JAVA_8_HOME, TLS_VARIABLE, EmrTlsCertificates.SSL_SERVER_READER);

    private EmrLivy() {
    }

    /**
     * The port Livy's server listens on with the cluster's {@code livy-conf}: its {@link #PORT_PROPERTY}, {@link #PORT}
     * where it names none, or a value that names no port.
     */
    static int port(Map<String, String> livyConf) {
        return EmrSparkSteps.port(livyConf.get(PORT_PROPERTY), PORT);
    }

    /**
     * The variables the server's command runs with ({@link #SERVER_COMMAND}): the cluster's {@code livy-conf}, {@code
     * livy-env} and {@code livy-log4j}, each where it has any, the port the server listens on, {@code host}, the name
     * of the cluster's primary node, which the server runs on, and {@link #TLS_VARIABLE} where it serves {@code https}.
     */
    static Map<String, String> environment(Map<String, String> livyConf, Map<String, String> livyEnvironment,
                                           Map<String, String> livyLog4j, String host, boolean https) {
        Map<String, String> variables = new LinkedHashMap<>();
        if (!livyConf.isEmpty()) {
            variables.put(CONF_VARIABLE, EmrServerlessSparkRunner.propertiesLines(livyConf));
        }
        if (!livyEnvironment.isEmpty()) {
            variables.put(ENV_VARIABLE, EmrServerlessSparkRunner.exportLines(livyEnvironment));
        }
        if (!livyLog4j.isEmpty()) {
            variables.put(LOG4J_VARIABLE, EmrServerlessSparkRunner.propertiesLines(livyLog4j));
        }
        variables.put(PORT_VARIABLE, String.valueOf(port(livyConf)));
        variables.put(HOST_VARIABLE, host);
        if (https) {
            variables.put(TLS_VARIABLE, "true");
        }
        return variables;
    }
}
