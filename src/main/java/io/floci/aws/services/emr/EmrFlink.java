package io.floci.aws.services.emr;

import java.util.List;
import java.util.Map;

/**
 * EMR's Flink on a {@code docker} cluster whose {@code Applications} name Flink, with {@code
 * floci.services.emr.flink.enabled} on. "You can run a Flink application as a YARN job on a long-running cluster or
 * on a transient cluster" (Release Guide, "Working with Flink jobs in Amazon EMR"), so the cluster's image, which its
 * steps and its YARN's containers run in, takes EMR's Flink from AWS's Amazon EMR on EKS Flink image of the release,
 * where it is as on an EMR cluster: Flink in {@code /usr/lib/flink}, its configuration in {@code /etc/flink}, and
 * EMR's {@code flink} and {@code flink-yarn-session} commands, which a step runs with {@code command-runner.jar}.
 */
final class EmrFlink {

    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Flink";
    /**
     * What a cluster with Flink takes from AWS's Flink image: Flink, its configuration, EMR's commands, and the folders
     * Flink logs to, which everyone may write to.
     */
    static final List<EmrReleaseImages.Copy> COPIES = List.of(
            new EmrReleaseImages.Copy("/usr/lib/flink", "/usr/lib"),
            new EmrReleaseImages.Copy("/etc/flink", "/etc"),
            new EmrReleaseImages.Copy("/usr/bin/flink", "/usr/bin"),
            new EmrReleaseImages.Copy("/usr/bin/flink-yarn-session", "/usr/bin"),
            new EmrReleaseImages.Copy("/var/log/flink", "/var/log"),
            new EmrReleaseImages.Copy("/var/log/flink-cli", "/var/log"));
    /** The folder of the cluster's image holding the defaults EMR's commands read, and its name. */
    static final String DEFAULTS_FOLDER = "/etc/default";
    static final String DEFAULTS_NAME = "flink";
    /**
     * The defaults EMR's {@code flink} and {@code flink-yarn-session} read before they run Flink. AWS's image sets the
     * Hadoop and YARN configuration to {@code /etc/hadoop/conf} there, whatever a step names; Floci's keeps the one a
     * step names, as a step's Hadoop configuration is the copy that reaches the cluster's HDFS, YARN and Floci's S3.
     */
    static final String DEFAULTS = """
            export FLINK_CONF_DIR="${FLINK_CONF_DIR:-/etc/flink/conf}"
            export HADOOP_CONF_DIR="${HADOOP_CONF_DIR:-/etc/hadoop/conf}"
            export YARN_CONF_DIR="${YARN_CONF_DIR:-$HADOOP_CONF_DIR}"
            """;

    /**
     * The port Flink's history server takes on the primary node: the Management Guide's web interfaces have "Flink
     * history server (EMR version 5.33 and later)" at "http://master-public-dns-name:8082/".
     */
    static final int HISTORY_WEB_PORT = 8082;
    /** The {@code flink-conf} property that moves the history server's port. */
    static final String HISTORY_WEB_PORT_PROPERTY = "historyserver.web.port";
    /** The first label of the host a cluster's Flink history server is reached on ({@link EmrFlinkRoutes}). */
    static final String HOST_LABEL = "emr-flink";
    /** Why Floci does not serve a cluster's Flink history server with IAM enforcement on. */
    static final String UI_REFUSED = "The Flink history server of EMR cluster %s takes no credentials, and on AWS only"
            + " those who reach the primary node's network reach it, so Floci does not serve it with IAM enforcement"
            + " on, where any caller reaching Floci would read the cluster's jobs.";

    private EmrFlink() {
    }

    /**
     * The port the history server takes with the cluster's {@code flink-conf}: its {@link #HISTORY_WEB_PORT_PROPERTY},
     * {@link #HISTORY_WEB_PORT} where it names none, or a value that names no port.
     */
    static int historyWebPort(Map<String, String> flinkConf) {
        return EmrSparkSteps.port(flinkConf.get(HISTORY_WEB_PORT_PROPERTY), HISTORY_WEB_PORT);
    }
}
