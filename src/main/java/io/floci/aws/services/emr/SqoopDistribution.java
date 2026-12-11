package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Apache Sqoop for the image of a cluster that installs it, when {@code floci.services.emr.sqoop.enabled} is on: no AWS
 * image carries Sqoop, so Floci downloads Apache's binary distribution from the first of its URLs that gives it with
 * its SHA-512, and writes what Sqoop runs from as the archive of {@link #HOME}, EMR's folder for it. EMR ships Sqoop
 * 1.4.7 through {@code emr-7.4.0}, the Release Guide saying "The last release to include Apache Sqoop was Amazon EMR
 * Release 7.4", and Floci's default is Apache's 1.4.7. That build needs commons-lang 2, which Hadoop 3.3 no longer
 * carries, and EMR's Sqoop "has a MariaDB and PostgreSQL driver installed": the images carry commons-lang 2.6, Spark's,
 * and MariaDB Connector/J, so its {@code sqoop-env.sh} puts those two on Sqoop's class path ({@link #ENVIRONMENT}).
 */
@ApplicationScoped
public class SqoopDistribution {

    /** The folder Sqoop goes in, under its own name. */
    static final String FOLDER = "/usr/lib";
    static final String NAME = "sqoop";
    static final String HOME = FOLDER + "/" + NAME;
    /** The folder of the {@code sqoop} a step runs. */
    static final String COMMAND_FOLDER = "/usr/bin";
    /**
     * That {@code sqoop}, which runs Sqoop's launcher by the launcher's own path: the launcher takes Sqoop's folder
     * from the path it was run by, so a link would lead it to {@code /usr} instead.
     */
    static final String COMMAND = "#!/bin/bash\nexec " + HOME + "/bin/" + NAME + " \"$@\"\n";
    /**
     * Sqoop's {@code conf/sqoop-env.sh}, which its launcher reads before it builds its class path: the image's Hadoop,
     * and on the class path the image's commons-lang 2.6 and MariaDB Connector/J, before any a cluster sets.
     */
    static final String ENVIRONMENT = "export HADOOP_COMMON_HOME=\"${HADOOP_COMMON_HOME:-/usr/lib/hadoop}\"\n"
            + "export HADOOP_MAPRED_HOME=\"${HADOOP_MAPRED_HOME:-/usr/lib/hadoop-mapreduce}\"\n"
            + "export HADOOP_CLASSPATH=\"/usr/lib/spark/jars/commons-lang-2.6.jar"
            + ":/usr/share/java/mariadb-java-client.jar${HADOOP_CLASSPATH:+:$HADOOP_CLASSPATH}\"\n";
    // What Sqoop runs from: its launchers, its configuration, its jars, at its top level and in lib, and its licence.
    // The docs, the sources and the test data stay out, Floci writing its own sqoop-env.sh (ENVIRONMENT).
    private static final ApacheDistribution.Layout LAYOUT = new ApacheDistribution.Layout(FOLDER, NAME,
            Set.of("bin", "conf", "lib"), Set.of("LICENSE.txt", "NOTICE.txt"), true, List.of("conf/sqoop-env.sh"),
            Map.of("conf/sqoop-env.sh", ENVIRONMENT));
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // A download that sends nothing for this long has stalled, and the next URL is tried.
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final ApacheDistribution distribution;

    @Inject
    public SqoopDistribution(EmulatorConfig config) {
        this(config.services().emr().sqoop().urls(), config.services().emr().sqoop().sha512(), CONNECT_TIMEOUT,
                READ_TIMEOUT, Path.of(System.getProperty("java.io.tmpdir")));
    }

    SqoopDistribution(List<String> urls, String sha512, Duration connectTimeout, Duration readTimeout,
                      Path downloads) {
        this.distribution = new ApacheDistribution("Apache Sqoop", LAYOUT, urls, "SHA-512", sha512,
                "floci.services.emr.sqoop.sha512", connectTimeout, readTimeout, downloads);
    }

    /** What the image's name says it holds: the distribution, by its checksum. */
    String identity() {
        return distribution.identity();
    }

    /**
     * Downloads the distribution to a temporary file, which the caller deletes, from the first URL that gives it whole
     * with its SHA-512 ({@link ApacheDistribution#download}).
     */
    Path download() throws IOException {
        return distribution.download();
    }

    /**
     * Writes the folders and files Sqoop runs from, of the gzipped archive {@code download}, to {@code out} as an
     * archive of {@link #FOLDER}, under {@link #NAME} in place of the distribution's own folder, owned by root, and
     * {@link #ENVIRONMENT} as its {@code sqoop-env.sh}.
     */
    static void write(Path download, OutputStream out) throws IOException {
        ApacheDistribution.write(LAYOUT, download, out);
    }

    // A path of the distribution, its own folder first, under NAME, or null for one Sqoop does not run from, or that
    // leaves the folder.
    static String kept(String path) {
        return LAYOUT.kept(path);
    }
}
