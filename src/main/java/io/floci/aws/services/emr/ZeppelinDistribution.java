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
 * Apache Zeppelin's server for the image of a cluster that installs Zeppelin, when {@code
 * floci.services.emr.zeppelin.enabled} is on: no AWS image carries it, so Floci downloads Apache's binary distribution
 * with the Spark interpreter from the first of its URLs that gives it with its SHA-512, as Apache publishes it, and
 * writes what the server runs from into {@link EmrZeppelin#HOME}. Its default is Zeppelin 0.11.1, which EMR's 7.x
 * releases ship from {@code emr-7.3.0}, and whose Spark interpreter takes Spark 3.2 up to 4.0, the Spark of every
 * release AWS publishes an image for.
 */
@ApplicationScoped
public class ZeppelinDistribution extends ApacheDistribution {

    // What the server runs from: its launchers, its configuration's templates, its jars, its web archives, its
    // interpreters and plugins, and its licences. The interpreters left out run nothing on a cluster's image: R's has
    // no R there, Flink's no Flink of its own, and InfluxDB's no InfluxDB.
    static final ApacheDistribution.Layout ZEPPELIN = new ApacheDistribution.Layout("/usr/lib",
            EmrZeppelin.HOME.substring("/usr/lib/".length()),
            Set.of("bin", "conf", "lib", "interpreter", "plugins", "licenses"), Set.of("LICENSE", "NOTICE"),
            Set.of(".war"), List.of("interpreter/r/", "interpreter/flink/", "interpreter/flink-cmd/",
                    "interpreter/influxdb/"), Map.of(),
            Map.of(EmrZeppelin.SPARK_INTERPRETER_SETTINGS, EmrZeppelin.DEPLOY_MODE_EDIT));

    @Inject
    public ZeppelinDistribution(EmulatorConfig config) {
        this(config.services().emr().zeppelin(), CONNECT_TIMEOUT, READ_TIMEOUT, downloads());
    }

    ZeppelinDistribution(EmulatorConfig.EmrZeppelinConfig config, Duration connectTimeout, Duration readTimeout,
                         Path downloads) {
        super("Apache Zeppelin", ZEPPELIN, config.urls(), "SHA-512", config.sha512(),
                "floci.services.emr.zeppelin.sha512", connectTimeout, readTimeout, downloads);
    }

    /** Writes what the server runs from, of its downloaded gzipped archive {@code archive}, to {@code out}. */
    static void write(Path archive, OutputStream out) throws IOException {
        ApacheDistribution.write(ZEPPELIN, archive, out);
    }
}
