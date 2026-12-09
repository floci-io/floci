package io.floci.aws.services.emr;

import java.util.List;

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

    private EmrFlink() {
    }
}
