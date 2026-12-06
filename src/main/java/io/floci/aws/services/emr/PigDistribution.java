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
 * Apache Pig for the image of a cluster that installs it, when {@code floci.services.emr.pig.enabled} is on: no AWS
 * image carries Pig, so Floci downloads Apache's binary distribution from the first of its URLs that gives it with its
 * SHA-256, and writes what Pig runs from as the archive of {@link #HOME}, EMR's folder for it. EMR 7.x
 * releases ship Pig 0.17.0, whose Apache build is "compatible with Hadoop 2.5+ releases"; Floci's default is 0.18.0,
 * whose {@code pig-0.18.0.tar.gz} "is compatible with Hadoop 3, Spark 3, Hive 3 and HBase 2", the Hadoop the images
 * hold. Pig runs on the image's Tez, as EMR's runs on EMR's: the Tez 0.10.3 its distribution bundles needs protobuf 3,
 * which it bundles too, and the image's Tez 0.10.2 protobuf 2.5, so the two would meet on one class path. Both of its own
 * stay out, and its {@code pig-env.sh} puts the image's Tez on Pig's class path ({@link #ENVIRONMENT}).
 */
@ApplicationScoped
public class PigDistribution {

    /** The folder Pig goes in, under its own name. */
    static final String FOLDER = "/usr/lib";
    static final String NAME = "pig";
    static final String HOME = FOLDER + "/" + NAME;
    /** The folder of the {@code pig} a step runs, as EMR's {@code pig-script} does the one it finds. */
    static final String COMMAND_FOLDER = "/usr/bin";
    /**
     * That {@code pig}, which runs Pig's launcher by the launcher's own path: the launcher takes Pig's folder from the
     * path it was run by, so a link would lead it to {@code /usr} instead.
     */
    static final String COMMAND = "#!/bin/bash\nexec " + HOME + "/bin/" + NAME + " \"$@\"\n";
    /**
     * Pig's {@code conf/pig-env.sh}, which its launcher reads before it builds its class path: the image's Tez, with
     * its protobuf 2.5, then the class path a cluster's {@code pig-env} sets, whose exports come first.
     */
    static final String ENVIRONMENT = "export PIG_CLASSPATH=\"/usr/lib/tez/*:/usr/lib/tez/lib/*"
            + "${PIG_CLASSPATH:+:$PIG_CLASSPATH}\"\n";
    // What Pig runs from: its launcher, its configuration, its jars and its licence. The docs, the sources, the tests,
    // the jars of Pig on Spark, which EMR does not run, the Hadoop it bundles for a machine without one, and its Tez
    // and the protobuf that Tez needs stay out, as does a pig-env.sh, Floci writing its own (ENVIRONMENT).
    private static final ApacheDistribution.Layout LAYOUT = new ApacheDistribution.Layout(FOLDER, NAME,
            Set.of("bin", "conf", "lib"), Set.of("LICENSE.txt", "NOTICE.txt"), true,
            List.of("lib/spark/", "lib/hadoop2-runtime/", "lib/hadoop3-runtime/", "lib/h3/tez-", "lib/protobuf-java-",
                    "conf/pig-env.sh"),
            Map.of("conf/pig-env.sh", ENVIRONMENT));
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // A download that sends nothing for this long has stalled, and the next URL is tried.
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final ApacheDistribution distribution;

    @Inject
    public PigDistribution(EmulatorConfig config) {
        this(config.services().emr().pig().urls(), config.services().emr().pig().sha256(), CONNECT_TIMEOUT,
                READ_TIMEOUT, Path.of(System.getProperty("java.io.tmpdir")));
    }

    PigDistribution(List<String> urls, String sha256, Duration connectTimeout, Duration readTimeout,
                    Path downloads) {
        this.distribution = new ApacheDistribution("Apache Pig", LAYOUT, urls, "SHA-256", sha256,
                "floci.services.emr.pig.sha256", connectTimeout, readTimeout, downloads);
    }

    /** What the image's name says it holds: the distribution, by its checksum. */
    String identity() {
        return distribution.identity();
    }

    /**
     * Downloads the distribution to a temporary file, which the caller deletes, from the first URL that gives it whole
     * with its SHA-256 ({@link ApacheDistribution#download}).
     */
    Path download() throws IOException {
        return distribution.download();
    }

    /**
     * Writes the folders and files Pig runs from, of the gzipped archive {@code download}, to {@code out} as an archive
     * of {@link #FOLDER}, under {@link #NAME} in place of the distribution's own folder, owned by root, and
     * {@link #ENVIRONMENT} as its {@code pig-env.sh}.
     */
    static void write(Path download, OutputStream out) throws IOException {
        ApacheDistribution.write(LAYOUT, download, out);
    }

    // A path of the distribution, its own folder first, under NAME, or null for one Pig does not run from, or that
    // leaves the folder.
    static String kept(String path) {
        return LAYOUT.kept(path);
    }
}
