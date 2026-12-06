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
 * Apache HBase and Apache ZooKeeper for the image of a cluster that installs HBase, when {@code
 * floci.services.emr.hbase.enabled} is on: no AWS image carries either, so Floci downloads Apache's binary
 * distributions, each from the first of its URLs that gives it with its SHA-512, as Apache publishes it, and writes
 * what each runs from as the archive of its folder ({@link EmrHbase#HOME}, {@link EmrHbase#ZOOKEEPER_HOME}), HBase
 * without the Hadoop jars its build bundles where it runs on the release's Hadoop ({@link EmrHbase#onReleaseHadoop}).
 * Its defaults are the newest release's versions, HBase 2.6.4 in its build for Hadoop 3 and ZooKeeper 3.9.3, which
 * Apache's archive keeps.
 */
@ApplicationScoped
public class HbaseDistribution {

    // What HBase runs from: its launcher, its configuration, its jars, its web interfaces' files and its licence; its
    // docs stay out.
    static final ApacheDistribution.Layout HBASE = new ApacheDistribution.Layout("/usr/lib", "hbase",
            Set.of("bin", "conf", "lib", "hbase-webapps"), Set.of("LICENSE.txt", "NOTICE.txt"), false, List.of(),
            Map.of());
    // The jars of Apache Hadoop's own modules HBase's build bundles, which HBase on the release's Hadoop goes without;
    // Hadoop's shaded third-party libraries stay, as with them HBase 2.6.4 ran on emr-7.5.0's Hadoop (measured).
    static final List<String> HADOOP_JARS = List.of("lib/hadoop-annotations-", "lib/hadoop-auth-",
            "lib/hadoop-common-", "lib/hadoop-distcp-", "lib/hadoop-hdfs-", "lib/hadoop-mapreduce-",
            "lib/hadoop-minicluster-", "lib/hadoop-minikdc-", "lib/hadoop-registry-", "lib/hadoop-yarn-");
    // What HBase on the release's Hadoop runs from: HBase's, but those jars.
    static final ApacheDistribution.Layout HBASE_ON_RELEASE_HADOOP = new ApacheDistribution.Layout(HBASE.folder(),
            HBASE.name(), HBASE.folders(), HBASE.files(), HBASE.topJars(), HADOOP_JARS, HBASE.written());
    // What ZooKeeper runs from: its launcher, its configuration, its jars and its licence; its docs stay out.
    static final ApacheDistribution.Layout ZOOKEEPER = new ApacheDistribution.Layout("/usr/lib", "zookeeper",
            Set.of("bin", "conf", "lib"), Set.of("LICENSE.txt", "NOTICE.txt"), false, List.of(), Map.of());
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    // A download that sends nothing for this long has stalled, and the next URL is tried.
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    private final ApacheDistribution hbase;
    private final ApacheDistribution zookeeper;

    @Inject
    public HbaseDistribution(EmulatorConfig config) {
        this(config.services().emr().hbase(), CONNECT_TIMEOUT, READ_TIMEOUT,
                Path.of(System.getProperty("java.io.tmpdir")));
    }

    HbaseDistribution(EmulatorConfig.EmrHbaseConfig config, Duration connectTimeout, Duration readTimeout,
                      Path downloads) {
        this.hbase = new ApacheDistribution("Apache HBase", HBASE, config.urls(), "SHA-512", config.sha512(),
                "floci.services.emr.hbase.sha512", connectTimeout, readTimeout, downloads);
        this.zookeeper = new ApacheDistribution("Apache ZooKeeper", ZOOKEEPER, config.zookeeperUrls(), "SHA-512",
                config.zookeeperSha512(), "floci.services.emr.hbase.zookeeper-sha512", connectTimeout, readTimeout,
                downloads);
    }

    /** What the image's name says it holds: both distributions, by their checksums. */
    String identity() {
        return hbase.identity() + "\n" + zookeeper.identity();
    }

    /** Downloads HBase's distribution to a temporary file, which the caller deletes ({@link ApacheDistribution}). */
    Path downloadHbase() throws IOException {
        return hbase.download();
    }

    /** Downloads ZooKeeper's distribution to a temporary file, which the caller deletes. */
    Path downloadZookeeper() throws IOException {
        return zookeeper.download();
    }

    /**
     * Writes what HBase runs from, of its downloaded {@code archive}, to {@code out}, as the archive of its folder:
     * without its Hadoop jars where it runs on the release's Hadoop ({@code releaseHadoop}).
     */
    static void writeHbase(Path archive, OutputStream out, boolean releaseHadoop) throws IOException {
        ApacheDistribution.write(releaseHadoop ? HBASE_ON_RELEASE_HADOOP : HBASE, archive, out);
    }

    /** Writes what ZooKeeper runs from, of its downloaded {@code archive}, to {@code out}. */
    static void writeZookeeper(Path archive, OutputStream out) throws IOException {
        ApacheDistribution.write(ZOOKEEPER, archive, out);
    }
}
