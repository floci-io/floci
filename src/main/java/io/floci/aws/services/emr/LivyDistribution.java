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
 * Apache Livy's server for the image of a cluster that installs Livy, when {@code floci.services.emr.livy.enabled} is
 * on: no AWS image carries it, so Floci downloads Apache's binary distribution, a zip archive alone, from the first of
 * its URLs that gives it with its SHA-512, as Apache publishes it, and writes what the server runs from into {@link
 * EmrLivy#HOME}. Its default is the newest release's version, Livy 0.8.0-incubating in its build for Scala 2.12, the
 * Scala of the images' Spark, which Apache's archive keeps.
 */
@ApplicationScoped
public class LivyDistribution {

    // What the server runs from: its launcher, its jars, those it gives its sessions' drivers, its configuration's
    // templates, a log4j.properties among them, and its licence.
    static final ApacheDistribution.Layout LIVY = new ApacheDistribution.Layout("/usr/lib",
            EmrLivy.HOME.substring("/usr/lib/".length()), Set.of("bin", "conf", "jars", "repl_2.12-jars", "rsc-jars"),
            Set.of("LICENSE", "NOTICE", "DISCLAIMER", "THIRD-PARTY"), false, List.of(), Map.of());
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // A download that sends nothing for this long has stalled, and the next URL is tried.
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final ApacheDistribution livy;

    @Inject
    public LivyDistribution(EmulatorConfig config) {
        this(config.services().emr().livy(), CONNECT_TIMEOUT, READ_TIMEOUT,
                Path.of(System.getProperty("java.io.tmpdir")));
    }

    LivyDistribution(EmulatorConfig.EmrLivyConfig config, Duration connectTimeout, Duration readTimeout,
                     Path downloads) {
        this.livy = new ApacheDistribution("Apache Livy", LIVY, config.urls(), "SHA-512", config.sha512(),
                "floci.services.emr.livy.sha512", connectTimeout, readTimeout, downloads);
    }

    /** What the image's name says it holds: the distribution, by its checksum. */
    String identity() {
        return livy.identity();
    }

    /** Downloads Livy's distribution to a temporary file, which the caller deletes ({@link ApacheDistribution}). */
    Path download() throws IOException {
        return livy.download();
    }

    /** Writes what the server runs from, of its downloaded zip {@code archive}, to {@code out}. */
    static void write(Path archive, OutputStream out) throws IOException {
        ApacheDistribution.writeZip(LIVY, archive, out);
    }
}
