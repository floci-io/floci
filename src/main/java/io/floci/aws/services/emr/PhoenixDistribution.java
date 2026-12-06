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
 * Apache Phoenix and its Query Server for the image of a cluster that installs Phoenix, when {@code
 * floci.services.emr.phoenix.enabled} is on: no AWS image carries either, so Floci downloads Apache's binary
 * distributions, each from the first of its URLs that gives it with its SHA-512, as Apache publishes it, and writes
 * what each runs from into {@link EmrPhoenix#HOME}, Phoenix first, then the Query Server, whose launchers the folder
 * shares with Phoenix's, as EMR's step runs "/usr/lib/phoenix/bin/sqlline-thin.py". Its defaults are the newest
 * release's versions, Phoenix 5.3.0 in its build for HBase 2.6 and the Query Server 6.0.0, which Apache's archive
 * keeps.
 */
@ApplicationScoped
public class PhoenixDistribution {

    // What Phoenix runs from: its launchers, the jars they run, its server, client and tool jars, with the links its
    // build has to them, and its licence; its docs and examples stay out.
    static final ApacheDistribution.Layout PHOENIX = new ApacheDistribution.Layout("/usr/lib", "phoenix",
            Set.of("bin", "lib"), Set.of("LICENSE", "NOTICE"), true, List.of(), Map.of());
    // What the Query Server runs from, in Phoenix's folder: its launchers, which a step's sqlline-thin.py gets edited
    // for (EmrPhoenix.THIN_CLIENT_EDIT, EmrPhoenix.PYTHON_3_EDIT), its client's jars and its own.
    static final ApacheDistribution.Layout QUERY_SERVER = new ApacheDistribution.Layout(PHOENIX.folder(),
            PHOENIX.name(), Set.of("bin", "lib"), Set.of(), true, List.of(), Map.of(),
            Map.of("bin/sqlline-thin.py", EmrPhoenix.THIN_CLIENT_EDIT,
                    "bin/phoenix_queryserver_utils.py", EmrPhoenix.PYTHON_3_EDIT));
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // A download that sends nothing for this long has stalled, and the next URL is tried.
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final ApacheDistribution phoenix;
    private final ApacheDistribution queryServer;

    @Inject
    public PhoenixDistribution(EmulatorConfig config) {
        this(config.services().emr().phoenix(), CONNECT_TIMEOUT, READ_TIMEOUT,
                Path.of(System.getProperty("java.io.tmpdir")));
    }

    PhoenixDistribution(EmulatorConfig.EmrPhoenixConfig config, Duration connectTimeout, Duration readTimeout,
                        Path downloads) {
        this.phoenix = new ApacheDistribution("Apache Phoenix", PHOENIX, config.urls(), "SHA-512", config.sha512(),
                "floci.services.emr.phoenix.sha512", connectTimeout, readTimeout, downloads);
        this.queryServer = new ApacheDistribution("Apache Phoenix Query Server", QUERY_SERVER,
                config.queryServerUrls(), "SHA-512", config.queryServerSha512(),
                "floci.services.emr.phoenix.query-server-sha512", connectTimeout, readTimeout, downloads);
    }

    /** What the image's name says it holds: both distributions, by their checksums, with the edits made to them. */
    String identity() {
        return phoenix.identity() + "\n" + queryServer.identity();
    }

    /** Downloads Phoenix's distribution to a temporary file, which the caller deletes ({@link ApacheDistribution}). */
    Path downloadPhoenix() throws IOException {
        return phoenix.download();
    }

    /** Downloads the Query Server's distribution to a temporary file, which the caller deletes. */
    Path downloadQueryServer() throws IOException {
        return queryServer.download();
    }

    /** Writes what Phoenix runs from, of its downloaded {@code archive}, to {@code out}. */
    static void writePhoenix(Path archive, OutputStream out) throws IOException {
        ApacheDistribution.write(PHOENIX, archive, out);
    }

    /** Writes what the Query Server runs from, of its downloaded {@code archive}, to {@code out}, edited. */
    static void writeQueryServer(Path archive, OutputStream out) throws IOException {
        ApacheDistribution.write(QUERY_SERVER, archive, out);
    }
}
