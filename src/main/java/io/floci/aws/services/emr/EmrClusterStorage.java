package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.Statistics;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociVersion;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.core.common.Sleeper;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerFiles;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerStatsSamples;
import io.floci.aws.core.common.docker.DockerStatsUsage;
import io.floci.aws.core.common.docker.ImagePullPolicy;
import io.floci.aws.core.common.docker.StateDirectoryId;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner.HttpsAddress;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.FlociLabels;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

/**
 * Keeps each EMR cluster's storage in Docker volumes, one for its primary node's {@code /home/hadoop} and one for its
 * {@code /mnt}. Both paths belong to the image's {@code hadoop} user, and Docker gives an empty volume what the image
 * has at the path it is first mounted on, owner included, so the steps, which run as that user, can write to both, and
 * what the cluster's bootstrap left there comes with them. Its HDFS, which every EMR cluster runs (from emr-7.14.0 on,
 * "When you select Trino as the only application at launch, Amazon EMR no longer starts YARN and HDFS", which Floci
 * follows), is a NameNode and a DataNode in a container of their own, the cluster's primary node's, with their data in
 * a third volume, so that the first container to mount the {@code /mnt} one is a step's, which fills it from the step's
 * image. On a cluster with Hive or HCatalog the same container runs Hive's metastore service, as EMR's primary node
 * does, with its database in that third volume, reaching S3 with a session for the cluster's instance profile's role,
 * which goes with the container. Where it has core nodes, "Core nodes run the Data Node daemon" and "a core node runs
 * YARN NodeManager daemons", and "Task nodes don't run the Data Node daemon", each is a container of its own on the
 * cluster's network, with its data in a volume of its own. Each node is on the network the cluster's steps run on too,
 * the one Floci's other containers are on, MSK's brokers and RDS's databases among them, from before it starts, with
 * Floci's DNS, so a cluster-mode driver or an executor on it reaches them by the endpoints Floci gives, as a cluster's
 * nodes reach what is in their VPC, and a virtual-hosted bucket name under Floci's host name resolves. Their HDFS,
 * YARN, HBase and ZooKeeper listen on their address on the cluster's network alone (see BIND_SETUP), so that network's
 * other containers reach none; Hive 3's metastore has no setting for the address it listens on, nor does Phoenix's
 * Query Server, so the primary node of a cluster with Hive or HCatalog, or with Phoenix, which runs it, stays off that
 * network, and so does every node where Docker does not say the subnet of the cluster's network.
 */
@ApplicationScoped
public class EmrClusterStorage implements ClusterStorage, ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(EmrClusterStorage.class);
    private static final String SERVICE = "emr";
    private static final String COMPONENT = "emr-storage";
    private static final String HDFS_COMPONENT = SparkJobRunner.Storage.HDFS_COMPONENT;
    private static final String HDFS_CONF = "/tmp/floci-hdfs-conf";
    // The Hadoop configuration the primary node's metastore service reads (see HDFS_SCRIPT).
    private static final String METASTORE_CONF = "/tmp/floci-metastore-conf";
    // The Hive configuration it reads where the node holds the TLS settings of the cluster's Hive (see HDFS_SCRIPT).
    private static final String METASTORE_HIVE_CONF = "/tmp/floci-metastore-hive-conf";
    // Where the primary node writes ZooKeeper's zoo.cfg, with the image's logback.xml.
    private static final String ZOOKEEPER_CONF = "/tmp/floci-zookeeper-conf";
    private static final String HDFS_READY = "/tmp/floci-hdfs-ready";
    private static final String HOST_NETWORK = "host";
    private static final String CONTAINER_NETWORK_PREFIX = "container:";
    private static final String NO_NETWORK = "none";
    private static final String LOOPBACK = "127.0.0.1";
    // The address a node's daemons listen on, which its start writes here for what asks them later (see BIND_SETUP).
    private static final String BIND_FILE = "/tmp/floci-hdfs-bind";
    private static final String BIND = "$(cat " + BIND_FILE + ")";
    // The subnet of the cluster's own network, set where its node joins the steps' network too, whose containers then
    // do not reach the node's daemons, which listen on its address on the cluster's network alone.
    private static final String SUBNET_VARIABLE = "FLOCI_HDFS_SUBNET";
    // The properties of Floci's own a node's daemons' core-site.xml gets after fs.defaultFS, one to a line, set where
    // the cluster's YARN has any (ClusterStorage.Yarn#coreSite).
    private static final String CORE_SITE_VARIABLE = "FLOCI_HDFS_CORE_SITE";
    // The properties a node's daemons' hdfs-site.xml gets after Floci's own, and the primary node's metastore's, one to
    // a line, set where the cluster's YARN, or the node's group, has any (ClusterStorage.Yarn#hdfsSite).
    private static final String HDFS_SITE_VARIABLE = "FLOCI_HDFS_SITE";
    // The same for a node's daemons' mapred-site.xml (ClusterStorage.Yarn#mapredSite), and yarn-site.xml
    // (ClusterStorage.Yarn#yarnSite).
    private static final String MAPRED_SITE_VARIABLE = "FLOCI_HDFS_MAPRED_SITE";
    private static final String YARN_SITE_VARIABLE = "FLOCI_HDFS_YARN_SITE";
    // Set on every node of a cluster whose primary node's YARN serves its web pages over HTTPS alone, and to the HTTPS
    // port of its JobHistory server where that does (yarnHttps, jobHistoryHttps): what reads them reads them over
    // HTTPS, taking its own daemons' certificates as they are, as they need name no address it reaches them at.
    private static final String YARN_HTTPS_VARIABLE = "FLOCI_YARN_HTTPS";
    private static final String JOB_HISTORY_HTTPS_VARIABLE = "FLOCI_JOB_HISTORY_HTTPS_PORT";
    // How a read of these asks: curl, its answer an error where it fails, and over HTTPS without checking the
    // certificate, each look given five seconds.
    private static final String WEB_READ = "curl -sfk -m 5 ";

    // A YARN web server's address, the ResourceManager's or the timeline server's, at host on port, over HTTPS where
    // YARN_HTTPS_VARIABLE is set: its HTTPS address takes its HTTP one's port (EmrService#YARN_HTTP_POLICY).
    private static String yarnWeb(String host, int port) {
        return "http${" + YARN_HTTPS_VARIABLE + ":+s}://" + host + ":" + port;
    }

    // The JobHistory server's web address, at the node's address, over HTTPS on its HTTPS port where
    // JOB_HISTORY_HTTPS_VARIABLE names it.
    private static String jobHistoryWeb() {
        return "http${" + JOB_HISTORY_HTTPS_VARIABLE + ":+s}://" + BIND + ":${" + JOB_HISTORY_HTTPS_VARIABLE + ":-"
                + EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT + "}";
    }
    // The NameNode's JMX on its web port, which says when the DataNode has joined and safe mode has ended without
    // starting a JVM of hdfs's own each time it is asked; each look is given five seconds, so one the NameNode does not
    // answer while it starts is asked again.
    private static final String NAMENODE_JMX = "http://" + BIND + ":9870/jmx?qry=Hadoop:service=NameNode,name=";
    // The metastore service's --hiveconf settings, Floci's S3 among them; set only on a cluster with Hive or
    // HCatalog.
    private static final String HIVE_METASTORE_VARIABLE = "FLOCI_HIVE_METASTORE";
    // The cluster's core-site and hive-site, as --hiveconf settings one to a line, which the service gets after its
    // own.
    private static final String HIVE_METASTORE_SITE_VARIABLE = "FLOCI_HIVE_METASTORE_SITE";
    static final int HIVE_METASTORE_PORT = 9083;
    // The folder a Hive session uploads Hive's exec jar to when it is not there, named after its SHA-256, under the
    // image's hive.user.install.directory: the primary node puts it there first, as two sessions uploading it at once
    // can leave one with a jar that changed under it, whose Tez tasks then fail to launch.
    private static final String HIVE_JARS = "/tmp/hadoop/.hiveJars";
    // The memory, in MB, and the virtual cores a cluster's NodeManager offers YARN's containers; set only on a cluster
    // whose primary node runs YARN.
    private static final String YARN_MEMORY_VARIABLE = "FLOCI_YARN_MEMORY_MB";
    private static final String YARN_VCORES_VARIABLE = "FLOCI_YARN_VCORES";
    // The folder of the image holding the Hadoop the node's daemons run from; set only when that is not the image's
    // own.
    private static final String HADOOP_FOLDER_VARIABLE = "FLOCI_HADOOP_FOLDER";
    // A core or task node's container: its host name, and whether it holds a DataNode, as a resize must know them again
    // after Floci restarts.
    private static final String NODE_COMPONENT = SparkJobRunner.Storage.NODE_COMPONENT;
    private static final String NODE_HOST_LABEL = "io.floci.emr.node-host";
    private static final String NODE_CORE_LABEL = "io.floci.emr.node-core";
    // What a node's container runs, a primary node's or a core or task node's (primarySpec, nodeSpec): one found
    // running with another, as one an earlier Floci started or one from before a setting changed, starts again on its
    // data.
    static final String NODE_SPEC_LABEL = FlociLabels.key("emr.node-spec");
    private static final String NODE_HOST_VARIABLE = "FLOCI_NODE_HOST";
    private static final String NODE_CORE_VARIABLE = "FLOCI_NODE_CORE";
    // Set on a primary node whose cluster was created with core nodes, which hold its DataNodes and NodeManagers in its
    // place.
    private static final String NODE_WORKERS_VARIABLE = "FLOCI_NODE_WORKERS";
    // Set on a primary node that runs no HDFS, as on a cluster with Trino alone from emr-7.14.0, which runs its
    // metastore without it.
    private static final String NO_HDFS_VARIABLE = "FLOCI_NO_HDFS";
    private static final String REPLICATION_VARIABLE = "FLOCI_HDFS_REPLICATION";
    // The nodes being decommissioned, one host name to a line, as HDFS and YARN read them on the primary node.
    private static final String DFS_EXCLUDE = HDFS_CONF + "/dfs.exclude";
    private static final String YARN_EXCLUDE = HDFS_CONF + "/yarn.exclude";
    /** The ResourceManager's web port, "YARN ResourceManager | http://master-public-dns-name:8088/". */
    static final int RESOURCE_MANAGER_WEB_PORT = EmrServerlessSparkRunner.RESOURCE_MANAGER_WEB_PORT;
    /** A NodeManager's web port, "YARN NodeManager | http://coretask-public-dns-name:8042/". */
    static final int NODE_MANAGER_WEB_PORT = 8042;
    /**
     * Its HTTPS one, where YARN serves HTTPS, "8044" (Management Guide, "Understanding in-transit encryption"),
     * Hadoop's default {@code yarn.nodemanager.webapp.https.address}'s.
     */
    static final int NODE_MANAGER_HTTPS_PORT = 8044;
    // The ResourceManager's cluster metrics on its web port, which say when the NodeManager has registered.
    private static final String RESOURCE_MANAGER_METRICS = yarnWeb(BIND, RESOURCE_MANAGER_WEB_PORT)
            + "/ws/v1/cluster/metrics";
    private static final String RESOURCE_MANAGER_NODES = yarnWeb(BIND, RESOURCE_MANAGER_WEB_PORT)
            + "/ws/v1/cluster/nodes?states=";
    // "Amazon EMR versions 6.4.0 and later support an on-cluster file for detecting activity on the primary node:
    // /emr/metricscollector/isbusy."
    private static final String IS_BUSY_FILE = SparkJobRunner.Storage.METRICS_COLLECTOR + "/isbusy";
    // The start of what is read of the primary node's daemons, once the node is ready, a node not ready exiting with
    // ON_CLUSTER_NOT_READY: the ResourceManager's cluster metrics, as $yarn, where it runs YARN, a ResourceManager that
    // does not answer exiting with 4, and what follows them where it does, then the NameNode's FSNamesystem, as $hdfs,
    // where it runs HDFS, one that does not answer exiting with 5.
    private static String primaryReads(String withYarn) {
        return String.join("; ", yarnRead(withYarn),
                "if [ -z \"$" + NO_HDFS_VARIABLE + "\" ]; then hdfs=$(curl -sf -m 5 \"" + NAMENODE_JMX
                        + "FSNamesystem\") || exit 5; fi");
    }

    // The start of primaryReads: a node not ready exits with ON_CLUSTER_NOT_READY, and where it runs YARN, the
    // ResourceManager's cluster metrics are $yarn, one that does not answer exiting with 4.
    private static String yarnRead(String withYarn) {
        return String.join("; ",
                "test -f " + HDFS_READY + " || exit 3",
                "if [ -n \"$" + YARN_MEMORY_VARIABLE + "\" ]; then yarn=$(" + WEB_READ + "\"" + RESOURCE_MANAGER_METRICS
                        + "\") || exit 4" + withYarn + "; fi");
    }

    // Prints a variable holding JSON as a line of its own, key=value, its line breaks taken out.
    private static String printLine(String key, String variable) {
        return "printf '" + key + "=%s\\n' \"$(printf %s \"$" + variable + "\" | tr -d '\\n')\"";
    }

    // What keeps the cluster busy on its primary node, a line each: the ResourceManager's cluster metrics where the
    // node runs YARN, the NameNode's FSNamesystem where it runs HDFS, and the node's clock and isbusy's time, in
    // seconds since the epoch.
    private static final String ON_CLUSTER_WORK = String.join("; ", primaryReads(""),
            printLine("yarn", "yarn"), printLine("hdfs", "hdfs"),
            "printf 'now=%s\\nisbusy=%s\\n' \"$(date +%s)\" \"$(stat -c %Y " + IS_BUSY_FILE + " 2>/dev/null)\"");
    private static final int ON_CLUSTER_NOT_READY = 3;
    private static final int ON_CLUSTER_WORK_SECONDS = 30;
    // What managed scaling reads of YARN, the ResourceManager's cluster metrics on a line of their own, where the node
    // runs it, and how long the read may take.
    private static final String YARN_DEMAND = String.join("; ", yarnRead(""), printLine("yarn", "yarn"));
    private static final int YARN_DEMAND_SECONDS = 15;
    // How long the read for the metrics may take, and by when, in seconds since it began, it stops reading job
    // counters: each of the five reads before them may take five seconds.
    private static final int ON_CLUSTER_METRICS_SECONDS = 60;
    private static final int JOB_COUNTERS_UNTIL_SECONDS = 40;
    // How long the stats of a cluster's nodes may take: Docker sends a container's second sample a second after its
    // first.
    private static final int NODE_STATS_SECONDS = 5;
    // The MapReduce JobHistory server's information on its web port, which says it has started.
    private static final String JOB_HISTORY_INFO = jobHistoryWeb() + "/ws/v1/history/info";
    // The MapReduce jobs the JobHistory server has finished, and under each one's id its counters.
    private static final String JOB_HISTORY_JOBS = jobHistoryWeb() + "/ws/v1/history/mapreduce/jobs";
    // The ResourceManager's applications, without what each still asks for, which a query narrows.
    private static final String RESOURCE_MANAGER_APPS = yarnWeb(BIND, RESOURCE_MANAGER_WEB_PORT)
            + "/ws/v1/cluster/apps?deSelects=resourceRequests";
    /** The YARN timeline server's web port, Hadoop's default {@code yarn.timeline-service.webapp.address}'s. */
    static final int TIMELINE_WEB_PORT = EmrServerlessSparkRunner.TIMELINE_WEB_PORT;
    /** The port the Tez UI is served on, at {@link #TEZ_UI_PATH}: "Tez | http://master-public-dns-name:8080/tez-ui". */
    static final int TEZ_UI_PORT = 8080;
    static final String TEZ_UI_PATH = "/tez-ui/";
    // Set on a primary node that runs the YARN timeline server, as on a cluster with Hadoop, and the Tez UI, as on one
    // with Tez; what each answers on its web port says it has started. The Tez UI's configuration, which its page
    // reads, names the timeline server and the ResourceManager by the node's name, whose links Floci makes the
    // browser's.
    private static final String TIMELINE_VARIABLE = "FLOCI_YARN_TIMELINE";
    /**
     * The auxiliary service a cluster's NodeManagers serve Tez's own shuffle as, beside MapReduce's, where Hive's Tez
     * shuffles through it ("Enabled Tez Shuffle Handler by default for Hive on Tez jobs", Release Guide, "Amazon EMR
     * 6.11.0 - Hive changes"), by the name EMR Serverless's tez-site.xml gives it. Its handler, from the image's Tez,
     * in a class loader of its own, listens on Tez's default port, 13563, over HTTP whatever the cluster's in-transit
     * encryption, as EMR's Tez endpoints have none and MapReduce's shuffle port "is only used by Hadoop MapReduce"
     * (Management Guide, "Understanding in-transit encryption").
     */
    static final String TEZ_SHUFFLE_SERVICE = "tez_shuffle";
    private static final String TEZ_SHUFFLE_HANDLER = "org.apache.tez.auxservices.ShuffleHandler";
    private static final String TEZ_SHUFFLE_JAR = "/usr/lib/tez/tez-aux-services.jar";
    private static final String TEZ_SHUFFLE_VARIABLE = "FLOCI_TEZ_SHUFFLE";
    private static final String TEZ_UI_VARIABLE = "FLOCI_TEZ_UI";
    private static final String TIMELINE_ABOUT = yarnWeb(BIND, TIMELINE_WEB_PORT) + "/ws/v1/timeline";
    // Set on such a node whose Tez UI serves HTTPS (Yarn#tezUiHttps): its files are served over TLS with the node's PEM
    // files (EmrTlsCertificates.PEM_FOLDER) by TEZ_UI_SERVER, which the node writes, its key made the daemons' user's,
    // each connection's handshake in its own thread, so one that sends nothing holds up no other.
    private static final String TEZ_UI_HTTPS_VARIABLE = "FLOCI_TEZ_UI_HTTPS";
    private static final String TEZ_UI_SERVER = "/tmp/floci-tez-ui.py";
    private static final List<String> TEZ_UI_SERVER_PROGRAM = List.of(
            "import functools, http.server, ssl, sys",
            "context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)",
            "context.load_cert_chain(sys.argv[3], sys.argv[4])",
            "server = http.server.ThreadingHTTPServer((sys.argv[1], int(sys.argv[2])),",
            "    functools.partial(http.server.SimpleHTTPRequestHandler, directory=sys.argv[5]))",
            "server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)",
            "server.serve_forever()");
    private static final String TEZ_UI_PAGE = "http${" + TEZ_UI_HTTPS_VARIABLE + ":+s}://" + BIND + ":" + TEZ_UI_PORT
            + TEZ_UI_PATH;
    private static final String TEZ_UI_CONFIG = "/etc/tez-ui/conf/configs.js";
    // The Tez UI's files, which an image with Tez has, one with Hive or Floci's Pig.
    private static final String TEZ_UI_FILES = "/usr/lib/tez/tez-ui";
    // A cluster's kept history: a volume of its primary node's, mounted here, which holds the YARN timeline server's
    // store and, once the cluster has ended, its Spark applications' event logs, and which a container of its own
    // serves after the cluster's other storage has gone; set where the node runs either.
    static final String HISTORY_PATH = "/var/lib/floci-history";
    private static final String HISTORY_COMPONENT = "emr-history";
    private static final String HISTORY_VARIABLE = "FLOCI_HISTORY";
    private static final String HISTORY_READY = "/tmp/floci-history-ready";
    private static final String HISTORY_CONF = "/tmp/floci-history-conf";
    private static final String HISTORY_EVENT_LOGS = HISTORY_PATH + "/spark-events";
    private static final String HISTORY_TIMELINE = HISTORY_PATH + "/timeline";
    // How long the timeline server keeps an entity, 7 days by default: "The logs are available for 30 days after the
    // application ends".
    private static final long TIMELINE_TTL_MS = 30L * 24 * 60 * 60 * 1000;
    private static final int HISTORY_COPY_SECONDS = 120;
    // Set on a primary node that runs a Spark History Server, as on a cluster with Spark; its version on its web port
    // says it has started.
    private static final String SPARK_HISTORY_VARIABLE = "FLOCI_SPARK_HISTORY";
    // Set on such a node whose Spark History Server serves HTTPS (Yarn#sparkHistoryHttps), to its HTTPS port: it reads
    // the image's Spark defaults, then its TLS settings (EmrTlsCertificates.SPARK_HISTORY), from a file only hadoop,
    // whom the node's daemons run as, reads, and its version on that port says it has started.
    private static final String SPARK_HISTORY_HTTPS_VARIABLE = "FLOCI_SPARK_HISTORY_HTTPS_PORT";
    private static final String SPARK_HISTORY_PROPERTIES = "/tmp/floci-spark-history.conf";
    private static final String SPARK_DEFAULTS = "${SPARK_CONF_DIR:-/usr/lib/spark/conf}/spark-defaults.conf";
    // Set on a cluster's primary node that runs Flink's history server, to the port it takes, with the configuration it
    // reads in this folder; its configuration on its web port says it has started.
    private static final String FLINK_HISTORY_VARIABLE = "FLOCI_FLINK_HISTORY";
    private static final String FLINK_HISTORY_CONF = "/tmp/floci-flink-history-conf";
    private static final String FLINK_HISTORY_CONFIG = "http://" + BIND + ":$" + FLINK_HISTORY_VARIABLE + "/config";
    // Lines the history server's Log4j file gets after the cluster's, so what it logs reaches the node's output too,
    // as EMR's own log4j.properties writes only its log file, and a node that ends shows why.
    private static final List<String> FLINK_HISTORY_CONSOLE = List.of(
            "rootLogger.appenderRef.floci.ref = FlociConsoleAppender",
            "appender.floci.name = FlociConsoleAppender",
            "appender.floci.type = Console",
            "appender.floci.layout.type = PatternLayout",
            "appender.floci.layout.pattern = %d{yyyy-MM-dd HH:mm:ss,SSS} %-5p %-60c %x - %m%n");
    private static final String SPARK_HISTORY_VERSION = "http${" + SPARK_HISTORY_HTTPS_VARIABLE + ":+s}://" + BIND
            + ":${" + SPARK_HISTORY_HTTPS_VARIABLE + ":-" + EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT + "}"
            + "/api/v1/version";
    // Where a NodeManager keeps its containers' logs, on the node's volume, as <application>/<container>/<file>.
    private static final String YARN_LOGS = "/mnt/yarn/logs";
    private static final int LOG_LISTING_SECONDS = 30;
    // A container's launch script holds its environment, the step's AWS session among it, so it stays on the node.
    private static final String CONTAINER_LAUNCH_SCRIPT = "launch_container.sh";
    // The name Floci's own container has on a cluster's network, which it joins for the metastore service and YARN's
    // executors to reach it.
    private static final String FLOCI_ALIAS = "floci";
    // How long a cluster's HDFS and metastore may take to start, the NameNode formatted the first time, before a step
    // gives up.
    private static final Duration HDFS_START_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration HDFS_POLL_INTERVAL = Duration.ofMillis(500);
    // How long a query engine's coordinator has to answer once its container starts: Trino's took 18 s on a laptop, its
    // image's catalogs loaded.
    private static final Duration ENGINE_START_TIMEOUT = Duration.ofMinutes(3);
    // How long installing what a server beside a primary node adds to its image may take, a download among it
    // (Sidecar#install).
    private static final Duration SIDECAR_INSTALL_TIMEOUT = Duration.ofMinutes(10);
    // How long a query engine keeps saying it has started before it counts as ready. A query that reads a catalog needs
    // a node that serves it, which Trino's node manager learns from the nodes' announcements as it refreshes, every
    // five seconds (DiscoveryNodeManager), and Trino says it has started, and runs a query with no catalog, before
    // then: twice that, from the first time it says so.
    private static final Duration ENGINE_SETTLE = Duration.ofSeconds(10);
    // How long a node being decommissioned may take before it goes anyway: EMR's default for a graceful one, "3600s
    // (one hour)", and a minute more for the ResourceManager's own timeout to pass first.
    private static final Duration GRACEFUL_DECOMMISSION = Duration.ofHours(1);
    private static final Duration DECOMMISSION_MARGIN = Duration.ofMinutes(1);
    private static final Duration DECOMMISSION_POLL = Duration.ofSeconds(3);
    // A core node that has gone stays in HDFS's exclude list until the NameNode has it dead: taken out while the
    // NameNode still has it live, it is back in service, the copies of its blocks count again, and the NameNode drops
    // one copy of each block now held twice, which may be the remaining node's. The NameNode has a node dead after
    // twice its heartbeat recheck interval and ten heartbeats, 2 x 5s + 10 x 3s with NODE_SETUP's setting; this has a
    // margin.
    private static final Duration DEAD_NODE_WAIT = Duration.ofSeconds(60);
    private static final int NODE_COMMAND_SECONDS = 120;
    // How much of a node's output is logged when it does not become ready, and how long reading it may take.
    private static final int NODE_LOG_LINES = 40;
    private static final Duration NODE_LOG_READ = Duration.ofSeconds(5);
    // Every daemon of a node, and each command run on it, uses the Hadoop in HADOOP_FOLDER_VARIABLE when that is set.
    private static final String HADOOP_FOLDER_SETUP = String.join("\n",
            "if [ -n \"$" + HADOOP_FOLDER_VARIABLE + "\" ]; then",
            "  h=$" + HADOOP_FOLDER_VARIABLE,
            "  export HADOOP_HOME=$h/hadoop HADOOP_COMMON_HOME=$h/hadoop HADOOP_LIBEXEC_DIR=$h/hadoop/libexec"
                    + " HADOOP_HDFS_HOME=$h/hadoop-hdfs HADOOP_MAPRED_HOME=$h/hadoop-mapreduce"
                    + " HADOOP_YARN_HOME=$h/hadoop-yarn"
                    + " PATH=$h/hadoop-hdfs/bin:$h/hadoop-yarn/bin:$h/hadoop-mapreduce/bin:$h/hadoop/bin:$PATH",
            "fi");
    // What every node of a cluster writes before its daemons start: the files that say which node it is, the Hadoop
    // configuration, with CORE_SITE_VARIABLE's properties, its name among the nodes in HDFS's when it is given one and
    // HDFS_SITE_VARIABLE's properties, MAPRED_SITE_VARIABLE's in MapReduce's, and the ssl-server.xml and ssl-client.xml
    // naming the certificates it holds where it holds them (createAndStart), and the empty files listing the nodes
    // being decommissioned.
    private static final String NODE_SETUP = String.join("\n",
            "chown hadoop:hadoop /mnt || exit",
            EmrServerlessSparkRunner.NODE_INFO,
            EmrServerlessSparkRunner.HIVE_ONE_SDK,
            "mkdir -p " + HDFS_CONF + " || exit",
            "[ ! -f " + EmrTlsCertificates.SSL_SERVER + " ] || cp " + EmrTlsCertificates.SSL_SERVER + " "
                    + EmrTlsCertificates.SSL_CLIENT + " " + HDFS_CONF + " || exit",
            "printf '%s\\n' '<configuration>'"
                    + " \"<property><name>fs.defaultFS</name><value>hdfs://$FLOCI_HDFS_HOST:8020</value></property>\""
                    + " \"$" + CORE_SITE_VARIABLE + "\" '</configuration>' > " + HDFS_CONF + "/core-site.xml",
            "datanode_name=; [ -z \"$" + NODE_HOST_VARIABLE + "\" ] || datanode_name=\"<property>"
                    + "<name>dfs.datanode.hostname</name><value>$" + NODE_HOST_VARIABLE + "</value></property>\"",
            ": > " + DFS_EXCLUDE + " || exit",
            ": > " + YARN_EXCLUDE + " || exit",
            "printf '%s\\n' '<configuration>'"
                    + " '<property><name>dfs.namenode.name.dir</name><value>file:///mnt/namenode</value></property>'"
                    + " '<property><name>dfs.datanode.data.dir</name><value>file:///mnt/datanode</value></property>'"
                    + " \"<property><name>dfs.replication</name><value>${" + REPLICATION_VARIABLE
                    + ":-1}</value></property>\""
                    + " '<property><name>dfs.hosts.exclude</name><value>" + DFS_EXCLUDE + "</value></property>'"
                    + " '<property><name>dfs.namenode.decommission.interval</name><value>3</value></property>'"
                    + " '<property><name>dfs.namenode.heartbeat.recheck-interval</name><value>5000</value></property>'"
                    + " \"$datanode_name\""
                    + " '<property><name>dfs.permissions.enabled</name><value>false</value></property>'"
                    + " \"<property><name>dfs.namenode.rpc-bind-host</name><value>$FLOCI_HDFS_BIND</value></property>\""
                    + " \"<property><name>dfs.namenode.http-address</name>"
                    + "<value>$FLOCI_HDFS_BIND:9870</value></property>\""
                    + " \"<property><name>dfs.namenode.https-address</name>"
                    + "<value>$FLOCI_HDFS_BIND:9871</value></property>\""
                    + " \"<property><name>dfs.datanode.address</name><value>$FLOCI_HDFS_BIND:9866</value></property>\""
                    + " \"<property><name>dfs.datanode.http.address</name>"
                    + "<value>$FLOCI_HDFS_BIND:9864</value></property>\""
                    + " \"<property><name>dfs.datanode.https.address</name>"
                    + "<value>$FLOCI_HDFS_BIND:9865</value></property>\""
                    + " \"<property><name>dfs.datanode.ipc.address</name>"
                    + "<value>$FLOCI_HDFS_BIND:9867</value></property>\""
                    + " \"$" + HDFS_SITE_VARIABLE + "\""
                    + " '</configuration>' > " + HDFS_CONF + "/hdfs-site.xml",
            "timeline_store=/mnt/yarn/timeline",
            "if [ -n \"$" + HISTORY_VARIABLE + "\" ]; then",
            "  mkdir -p " + HISTORY_EVENT_LOGS + " " + HISTORY_TIMELINE + " && chown -R hadoop:hadoop " + HISTORY_PATH
                    + " || exit",
            "  timeline_store=" + HISTORY_TIMELINE,
            "fi",
            "tez_shuffle=; [ -z \"$" + TEZ_SHUFFLE_VARIABLE + "\" ] || tez_shuffle=\"" + String.join("", List.of(
                    property("yarn.nodemanager.aux-services." + TEZ_SHUFFLE_SERVICE + ".class", TEZ_SHUFFLE_HANDLER),
                    property("yarn.nodemanager.aux-services." + TEZ_SHUFFLE_SERVICE + ".classpath", TEZ_SHUFFLE_JAR)))
                    + "\"",
            "timeline=; [ -z \"$" + TIMELINE_VARIABLE + "\" ] || timeline=\"" + String.join("", List.of(
                    property("yarn.timeline-service.enabled", "true"),
                    property("yarn.timeline-service.hostname", "$FLOCI_HDFS_HOST"),
                    property("yarn.timeline-service.bind-host", "$FLOCI_HDFS_BIND"),
                    property(HttpsAddress.TIMELINE.property(), HttpsAddress.TIMELINE.on("$FLOCI_HDFS_HOST")),
                    property("yarn.timeline-service.leveldb-timeline-store.path", "$timeline_store"),
                    property("yarn.timeline-service.ttl-ms", String.valueOf(TIMELINE_TTL_MS)),
                    property("yarn.timeline-service.http-cross-origin.enabled", "true"),
                    property("yarn.resourcemanager.webapp.cross-origin.enabled", "true"),
                    // The ResourceManager publishes its applications there: Hadoop 3.4 reads the first, which
                    // deprecates the second that earlier releases' Hadoop may still read.
                    property("yarn.system-metrics-publisher.enabled", "true"),
                    property("yarn.resourcemanager.system-metrics-publisher.enabled", "true"))) + "\"",
            "if [ -n \"$" + TEZ_UI_VARIABLE + "\" ]; then",
            "  mkdir -p " + TEZ_UI_CONFIG.substring(0, TEZ_UI_CONFIG.lastIndexOf('/')) + " && printf '%s\\n' 'ENV = {'"
                    + " '  hosts: {' \"    timeline: '" + yarnWeb("$FLOCI_HDFS_HOST", TIMELINE_WEB_PORT) + "',\""
                    + " \"    rm: '" + yarnWeb("$FLOCI_HDFS_HOST", RESOURCE_MANAGER_WEB_PORT) + "',\" '  },' '};'"
                    + " > " + TEZ_UI_CONFIG + " || exit",
            "  if [ -n \"$" + TEZ_UI_HTTPS_VARIABLE + "\" ]; then",
            "    chown hadoop:hadoop " + EmrTlsCertificates.PEM_PRIVATE_KEY + " || exit",
            "    printf '%s\\n'" + TEZ_UI_SERVER_PROGRAM.stream().map(line -> " '" + line + "'")
                    .collect(Collectors.joining()) + " > " + TEZ_UI_SERVER + " || exit",
            "  fi",
            "fi",
            "if [ -n \"$" + YARN_MEMORY_VARIABLE + "\" ]; then",
            "  printf '%s\\n' '<configuration>'" + yarnProperties(List.of(
                    "yarn.resourcemanager.hostname", "$FLOCI_HDFS_HOST",
                    "yarn.resourcemanager.bind-host", "$FLOCI_HDFS_BIND",
                    HttpsAddress.RESOURCE_MANAGER.property(), HttpsAddress.RESOURCE_MANAGER.on("$FLOCI_HDFS_HOST"),
                    "yarn.nodemanager.bind-host", "$FLOCI_HDFS_BIND",
                    "yarn.nodemanager.resource.memory-mb", "$" + YARN_MEMORY_VARIABLE,
                    "yarn.nodemanager.resource.cpu-vcores", "$" + YARN_VCORES_VARIABLE,
                    "yarn.scheduler.minimum-allocation-mb", "256",
                    "yarn.scheduler.maximum-allocation-mb", "$" + YARN_MEMORY_VARIABLE,
                    "yarn.scheduler.maximum-allocation-vcores", "$" + YARN_VCORES_VARIABLE,
                    "yarn.nodemanager.vmem-check-enabled", "false",
                    "yarn.nodemanager.pmem-check-enabled", "false",
                    "yarn.nodemanager.local-dirs", "/mnt/yarn/local",
                    "yarn.nodemanager.log-dirs", "/mnt/yarn/logs",
                    "yarn.nodemanager.disk-health-checker.max-disk-utilization-per-disk-percentage", "100",
                    "yarn.nodemanager.aux-services",
                    "mapreduce_shuffle${" + TEZ_SHUFFLE_VARIABLE + ":+," + TEZ_SHUFFLE_SERVICE + "}",
                    "yarn.resourcemanager.nodes.exclude-path", YARN_EXCLUDE,
                    "yarn.resourcemanager.decommissioning-nodes-watcher.poll-interval-secs", "3"))
                    + " \"$tez_shuffle\" \"$timeline\" \"$" + YARN_SITE_VARIABLE + "\" '</configuration>' > "
                    + HDFS_CONF + "/yarn-site.xml || exit",
            "  printf '%s\\n' '<configuration>'" + yarnProperties(List.of(
                    "yarn.scheduler.capacity.root.queues", "default",
                    "yarn.scheduler.capacity.root.default.capacity", "100",
                    "yarn.scheduler.capacity.root.default.maximum-capacity", "100",
                    "yarn.scheduler.capacity.maximum-am-resource-percent", "0.5"))
                    + " '</configuration>' > " + HDFS_CONF + "/capacity-scheduler.xml || exit",
            "  printf '%s\\n' '<configuration>'" + yarnProperties(List.of(
                    "mapreduce.jobhistory.address", "$FLOCI_HDFS_HOST:" + EmrServerlessSparkRunner.JOB_HISTORY_PORT,
                    "mapreduce.jobhistory.webapp.address",
                    "$FLOCI_HDFS_HOST:" + EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT,
                    HttpsAddress.JOB_HISTORY.property(), HttpsAddress.JOB_HISTORY.on("$FLOCI_HDFS_HOST"),
                    "mapreduce.jobhistory.admin.address", "$FLOCI_HDFS_HOST:10033",
                    "mapreduce.jobhistory.bind-host", "$FLOCI_HDFS_BIND"))
                    + " \"$" + MAPRED_SITE_VARIABLE + "\" '</configuration>' > " + HDFS_CONF
                    + "/mapred-site.xml || exit",
            "fi",
            "printf '%s\\n' 'log4j.rootLogger=WARN,console' 'log4j.appender.console=org.apache.log4j.ConsoleAppender'"
                    + " 'log4j.appender.console.layout=org.apache.log4j.PatternLayout'"
                    + " 'log4j.appender.console.layout.ConversionPattern=%d %p %c: %m%n'"
                    + " > " + HDFS_CONF + "/log4j.properties",
            HADOOP_FOLDER_SETUP);
    // The primary node's HDFS, started as root: its daemons log their warnings and errors to the container's output,
    // which docker logs shows; its host name, FLOCI_HDFS_HOST, leads to this container's address, where the DataNode
    // registers, so steps reach both by it; /mnt, its data's volume, becomes the image's user's, which runs a NameNode
    // and a DataNode with their data in it, the NameNode formatted the first time, with one copy of each block and
    // without permissions, listening on FLOCI_HDFS_BIND: every address of the container, on the cluster's own network,
    // or, in a namespace the steps share, the host's or a container's, only its loopback, which its name leads to, so
    // no other interface serves files anyone could change; in a container's, the hosts file the name goes in is the one
    // the namespace's containers share, the steps' too. The other daemons start with them, as none needs the HDFS to
    // start. With HIVE_METASTORE_VARIABLE set, Hive's metastore service does, with the Hive image's Hadoop
    // configuration, which the node's image keeps at HIVE_HADOOP_CONF, as Hive steps run, in a copy whose core-site.xml
    // has CORE_SITE_VARIABLE's properties after the image's, as on EMR the service reads the primary node's
    // core-site.xml (Hadoop takes its proxy users from that file alone, and Hive 3's metastore gives its notifications
    // only to a proxy user, HiveServer2 among them), its settings after it: "Hive
    // records metastore information in a MySQL database on the primary node's file system", kept as a Derby database in
    // /mnt, which only the service opens, so any number of steps share it, its log in /tmp, and its warehouse in the
    // HDFS; the cluster's core-site and hive-site, last, replace any of them, as on EMR's primary node. With
    // YARN_MEMORY_VARIABLE set, YARN does, as "the primary node runs the YARN ResourceManager service": a
    // ResourceManager and, as on a cluster of one node, a NodeManager, which offers that much memory and
    // YARN_VCORES_VARIABLE's cores to the containers it runs the steps' Spark executors in, its local and log folders
    // in /mnt, and the MapReduce JobHistory server EMR runs too (a release's mapred-site "Restarts Hadoop
    // MapReduce-HistoryServer"), which a client asks about a MapReduce job whose application master has ended, the
    // jobs' history in the HDFS; Java 17 opening to each the packages they reach into. Where the cluster's core nodes
    // hold them (NODE_WORKERS_VARIABLE), the node runs no DataNode or NodeManager, but a DataNode on a volume that
    // holds one's data, so the blocks it kept stay in reach. Once the NameNode on its port is this container's own, its
    // ClusterId the one its format gave it, rather than another cluster's in that namespace, the DataNode has joined
    // and the NameNode has left safe mode, which on a restart waits for the blocks the volume holds, the folders EMR's
    // HDFS has for steps, /tmp and the hadoop user's home, are made, and the metastore's warehouse and HIVE_JARS, which
    // Hive's exec jar goes in, and, with YARN, the folder its Spark applications' event logs go in
    // (EmrServerlessSparkRunner.SPARK_EVENT_LOGS). With SPARK_HISTORY_VARIABLE set, a Spark History Server starts then,
    // as EMR's primary node runs one on a cluster with Spark, reading that folder, listening on its port where HDFS
    // does. With FLINK_HISTORY_VARIABLE set, to the port it takes, Flink's history server starts too, as EMR's restarts
    // on a change to the cluster's Flink classifications, reading the folder its steps' JobManagers archive their
    // completed jobs to (EmrServerlessSparkRunner.FLINK_COMPLETED_JOBS), with a copy of Flink's configuration that has
    // the cluster's lines, then, last so they win, the address and port Floci publishes it at: the port the cluster's
    // flink-conf names where that is a port (EmrFlink.historyWebPort), so a value Flink would refuse cannot keep the
    // node from being ready. Its log4j.properties is its console's too, as it runs in the foreground, with a console
    // appender of Floci's (FLINK_HISTORY_CONSOLE). HDFS_READY then says the node is
    // ready, once the metastore takes connections, the NodeManager has registered, and the JobHistory server and the
    // Spark and Flink history servers answer. A daemon that exits, before or after,
    // the metastore among them, ends the container, its readiness gone, so the next step starts it again on its data.
    // With HADOOP_FOLDER_VARIABLE set, every daemon runs from the Hadoop in that folder. With NO_HDFS_VARIABLE set, as
    // on a cluster with Trino alone from emr-7.14.0, no NameNode or DataNode runs, and nothing waits for them or puts
    // anything in the HDFS: the node is ready once the metastore takes connections. The metastore's warehouse stays in
    // that HDFS, which Hive 3 starts without, so a schema made without a location of its own fails, "Call From ...
    // failed on connection exception" (measured on emr-7.5.0's Hive image). Where a node's daemons listen:
    // FLOCI_HDFS_BIND, or, with SUBNET_VARIABLE set, the node's own address in that subnet, its cluster's network,
    // alone, so another network it joins does not reach its HDFS or its YARN; written to BIND_FILE. Hive 3's metastore
    // has no setting for the address it listens on, so it takes every one.
    private static final String BIND_SETUP = String.join("\n",
            "if [ -n \"${" + SUBNET_VARIABLE + ":-}\" ]; then",
            "  int() { local IFS=.; set -- $1; echo $(( ($1 << 24) + ($2 << 16) + ($3 << 8) + $4 )); }",
            "  net=${" + SUBNET_VARIABLE + "%/*} bits=${" + SUBNET_VARIABLE + "#*/}",
            "  mask=$(( (0xFFFFFFFF << (32 - bits)) & 0xFFFFFFFF ))",
            "  for a in $(hostname -I); do",
            "    case \"$a\" in *:*) continue ;; esac",
            "    [ $(( $(int \"$a\") & mask )) -ne $(( $(int \"$net\") & mask )) ] || FLOCI_HDFS_BIND=$a",
            "  done",
            "  if [ \"$FLOCI_HDFS_BIND\" = 0.0.0.0 ]; then",
            "    echo \"Floci: no address of this node is in $" + SUBNET_VARIABLE + "\" >&2; exit 1",
            "  fi",
            "  export FLOCI_HDFS_BIND",
            "fi",
            "echo \"$FLOCI_HDFS_BIND\" > " + BIND_FILE + " || exit");
    // On a primary node with Floci's HBase (EmrHbase.DAEMONS_VARIABLE), once its HDFS is up: ZooKeeper, its zoo.cfg
    // and data in the node's volume, listening where the node's HDFS does unless the cluster's zookeeper-config, after
    // it, names an address, then, once it takes connections, as HBase's daemons stop if they cannot reach it,
    // HBase's master, a region server where the node works, as it runs a DataNode then, and Phoenix's Query Server on
    // a cluster with Phoenix (EmrPhoenix.QUERY_SERVER_VARIABLE), each as one of the node's daemons, which the node ends
    // with if it exits.
    private static final String HBASE_PRIMARY_DAEMONS = "if [ -n \"$" + EmrHbase.DAEMONS_VARIABLE + "\" ]; then "
            + "mkdir -p " + ZOOKEEPER_CONF + " /tmp/floci-zookeeper-logs /mnt/zookeeper || exit 1; "
            + "printf \"%s\\n\" \"clientPortAddress=$FLOCI_HDFS_BIND\" \"$" + EmrHbase.ZOOKEEPER_CONFIG_VARIABLE
            + "\" > " + ZOOKEEPER_CONF + "/zoo.cfg || exit 1; "
            + "cp " + EmrHbase.ZOOKEEPER_HOME + "/conf/logback.xml " + ZOOKEEPER_CONF + "/ || exit 1; "
            + "ZOOCFGDIR=" + ZOOKEEPER_CONF + " ZOO_LOG_DIR=/tmp/floci-zookeeper-logs " + EmrHbase.ZOOKEEPER_HOME
            + "/bin/zkServer.sh start-foreground & n=$((n + 1)); "
            + untilReady(EmrHbase.zookeeperReady(BIND))
            + EmrHbase.COMMAND_NAME + " master start & n=$((n + 1)); "
            + "if [ -z \"$" + NODE_WORKERS_VARIABLE + "\" ]; then " + EmrHbase.COMMAND_NAME
            + " regionserver start & n=$((n + 1)); fi; "
            + "if [ -n \"$" + EmrPhoenix.QUERY_SERVER_VARIABLE + "\" ]; then " + EmrPhoenix.COMMAND_FOLDER + "/"
            + EmrPhoenix.COMMAND_NAME + " & n=$((n + 1)); fi; "
            + "fi; ";
    /**
     * Makes {@code $FLOCI_HDFS_HOST} name {@code $address} alone. Docker's own line for that host name comes first and
     * names the address on the network the node joined, so it goes: the DataNode would look for the NameNode there.
     * {@code /etc/hosts} is a mount, so it is written in place.
     */
    static final String HOSTS_SETUP = String.join("\n",
            "awk -v h=\"$FLOCI_HDFS_HOST\" '{ for (i = 2; i <= NF; i++) if ($i == h) next; print }' /etc/hosts"
                    + " > /tmp/floci-hosts || exit",
            "echo \"$address $FLOCI_HDFS_HOST\" >> /tmp/floci-hosts || exit",
            "cat /tmp/floci-hosts > /etc/hosts && rm /tmp/floci-hosts || exit");
    private static final String HDFS_SCRIPT = String.join("\n",
            BIND_SETUP,
            "address=$FLOCI_HDFS_BIND; [ \"$address\" != 0.0.0.0 ] || address=$(hostname -i | awk '{print $1}')",
            HOSTS_SETUP,
            "chown hadoop:hadoop " + SparkJobRunner.Storage.METRICS_COLLECTOR + " || exit",
            NODE_SETUP,
            "if [ -n \"$" + HIVE_METASTORE_VARIABLE + "\" ]; then",
            "  mkdir -p " + METASTORE_CONF + " && cp -rL " + EmrServerlessSparkRunner.HIVE_HADOOP_CONF + "/. "
                    + METASTORE_CONF + "/ || exit",
            "  " + EmrServerlessSparkRunner.siteFile("'<xi:include href=\"file://"
                    + EmrServerlessSparkRunner.HIVE_HADOOP_CONF + "/core-site.xml\"/>'",
                    "\"$" + CORE_SITE_VARIABLE + "\"", METASTORE_CONF + "/core-site.xml") + " || exit",
            "  [ -z \"$" + HDFS_SITE_VARIABLE + "\" ] || " + EmrServerlessSparkRunner.siteFile("",
                    "\"$" + HDFS_SITE_VARIABLE + "\"", METASTORE_CONF + "/hdfs-site.xml") + " || exit",
            // Where the node holds the TLS settings of the cluster's Hive, the metastore reads them from a copy of
            // Hive's configuration whose hive-site.xml includes the image's, then them, as Hive's runs do; its
            // hive-site, with hive.metastore.use.SSL, comes as --hiveconf settings, which win.
            "  if [ -f " + EmrServerlessSparkRunner.HIVE_SSL_SITE + " ]; then",
            EmrServerlessSparkRunner.hiveConfCopy("    ", METASTORE_HIVE_CONF, ""),
            "  fi",
            "fi",
            "exec setpriv --reuid=hadoop --regid=hadoop --clear-groups bash -c '"
                    + "n=0; if [ -z \"$" + NO_HDFS_VARIABLE + "\" ]; then "
                    + "[ -d /mnt/namenode/current ] || hdfs namenode -format -nonInteractive || exit; "
                    + "cid=$(sed -n \"s/^clusterID=//p\" /mnt/namenode/current/VERSION); "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" hdfs namenode & n=1; "
                    + "if [ -z \"$" + NODE_WORKERS_VARIABLE + "\" ] || [ -d /mnt/datanode/current ]; then "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" hdfs datanode & n=2; fi; "
                    + "fi; "
                    + "dirs=\"/tmp /user/hadoop\"; "
                    + "[ -z \"$" + YARN_MEMORY_VARIABLE + "\" ] || dirs=\"$dirs "
                    + EmrServerlessSparkRunner.SPARK_EVENT_LOGS + "\"; "
                    + "[ -z \"$" + FLINK_HISTORY_VARIABLE + "\" ] || dirs=\"$dirs "
                    + EmrServerlessSparkRunner.FLINK_COMPLETED_JOBS + "\"; "
                    + "if [ -n \"$" + HIVE_METASTORE_VARIABLE + "\" ]; then "
                    + "dirs=\"$dirs /user/hive/warehouse " + HIVE_JARS + "\"; "
                    + "[ -z \"$" + HIVE_METASTORE_SITE_VARIABLE + "\" ] || mapfile -t site <<< \"$"
                    + HIVE_METASTORE_SITE_VARIABLE + "\"; "
                    + "cd /tmp; LOGS_DIR=/tmp/floci-hive-logs HADOOP_CONF_DIR=" + METASTORE_CONF
                    + " hive --service metastore -p " + HIVE_METASTORE_PORT
                    + " --hiveconf fs.defaultFS=hdfs://$FLOCI_HDFS_HOST:8020 $"
                    + HIVE_METASTORE_VARIABLE
                    + " --hiveconf \"javax.jdo.option.ConnectionURL=jdbc:derby:;"
                    + "databaseName=/mnt/var/lib/hive/metastore_db;create=true\""
                    + " --hiveconf datanucleus.schema.autoCreateAll=true"
                    + " --hiveconf hive.metastore.schema.verification=false"
                    + " --hiveconf hive.metastore.warehouse.dir=hdfs://$FLOCI_HDFS_HOST:8020/user/hive/warehouse"
                    + " \"${site[@]}\" & n=$((n + 1)); "
                    + "fi; "
                    + "if [ -n \"$" + YARN_MEMORY_VARIABLE + "\" ]; then "
                    + "if [ -n \"$" + TIMELINE_VARIABLE + "\" ]; then "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" yarn timelineserver & n=$((n + 1)); fi; "
                    + "tez_ui=; if [ -n \"$" + TEZ_UI_VARIABLE + "\" ]; then "
                    + "if [ -d " + TEZ_UI_FILES + " ]; then tez_ui=1; "
                    + "else echo \"Floci: no Tez UI in this image, at " + TEZ_UI_FILES + "\" >&2; fi; fi; "
                    + "if [ -n \"$tez_ui\" ]; then "
                    + "if [ -n \"$" + TEZ_UI_HTTPS_VARIABLE + "\" ]; then "
                    + "python3 " + TEZ_UI_SERVER + " $FLOCI_HDFS_BIND " + TEZ_UI_PORT + " "
                    + EmrTlsCertificates.PEM_CERTIFICATE_CHAIN + " "
                    + EmrTlsCertificates.PEM_PRIVATE_KEY + " /usr/lib/tez > /dev/null 2>&1 & "
                    + "else python3 -m http.server " + TEZ_UI_PORT + " --bind $FLOCI_HDFS_BIND --directory /usr/lib/tez"
                    + " > /dev/null 2>&1 & fi; n=$((n + 1)); fi; "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" yarn resourcemanager & n=$((n + 1)); "
                    + "if [ -z \"$" + NODE_WORKERS_VARIABLE + "\" ]; then "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" yarn nodemanager & n=$((n + 1)); fi; "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" mapred historyserver & n=$((n + 1)); "
                    + "fi; "
                    + "if [ -z \"$" + NO_HDFS_VARIABLE + "\" ]; then "
                    + untilReady("curl -sf -m 5 \"" + NAMENODE_JMX + "NameNodeInfo\""
                            + " | grep -q \"\\\"ClusterId\\\" : \\\"$cid\\\"\"")
                    + untilReady("curl -sf -m 5 \"" + NAMENODE_JMX + "FSNamesystemState\""
                            + " | grep -q \"\\\"NumLiveDataNodes\\\" : [1-9]\"")
                    + untilReady("curl -sf -m 5 \"" + NAMENODE_JMX + "NameNodeInfo\""
                            + " | grep -q \"\\\"Safemode\\\" : \\\"\\\"\"")
                    + "hdfs dfs -mkdir -p $dirs || exit 1; "
                    + "fi; "
                    + HBASE_PRIMARY_DAEMONS
                    + "if [ -n \"$" + SPARK_HISTORY_VARIABLE + "\" ]; then history=; "
                    + "if [ -n \"$" + SPARK_HISTORY_HTTPS_VARIABLE + "\" ]; then "
                    + "(umask 077; { [ ! -f \"" + SPARK_DEFAULTS + "\" ] || cat \"" + SPARK_DEFAULTS + "\"; echo; cat "
                    + EmrTlsCertificates.SPARK_HISTORY + "; } > " + SPARK_HISTORY_PROPERTIES + ") || exit 1; "
                    + "history=\"--properties-file " + SPARK_HISTORY_PROPERTIES + "\"; fi; "
                    + "SPARK_LOCAL_IP=$FLOCI_HDFS_BIND SPARK_HISTORY_OPTS=\"-Dspark.history.fs.logDirectory="
                    + "hdfs://$FLOCI_HDFS_HOST:8020" + EmrServerlessSparkRunner.SPARK_EVENT_LOGS
                    + " -Dspark.history.ui.port=" + EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT + "\""
                    + " /usr/lib/spark/bin/spark-class org.apache.spark.deploy.history.HistoryServer $history"
                    + " & n=$((n + 1)); "
                    + "fi; "
                    + "if [ -n \"$" + FLINK_HISTORY_VARIABLE + "\" ]; then "
                    + String.join("; ", EmrServerlessSparkRunner.flinkConfCopy(FLINK_HISTORY_CONF,
                            "\"historyserver.archive.fs.dir: hdfs://$FLOCI_HDFS_HOST:8020"
                                    + EmrServerlessSparkRunner.FLINK_COMPLETED_JOBS + "\""))
                    + "; printf \"\\n%s\\n\" \"historyserver.web.address: $FLOCI_HDFS_BIND\" \""
                    + EmrFlink.HISTORY_WEB_PORT_PROPERTY + ": $" + FLINK_HISTORY_VARIABLE + "\" >> "
                    + FLINK_HISTORY_CONF + "/flink-conf.yaml; "
                    + "cp " + FLINK_HISTORY_CONF + "/log4j.properties " + FLINK_HISTORY_CONF
                    + "/log4j-console.properties; "
                    + "printf \"\\n%s\\n\" \"" + String.join("\" \"", FLINK_HISTORY_CONSOLE) + "\" >> "
                    + FLINK_HISTORY_CONF + "/log4j-console.properties; "
                    + "FLINK_CONF_DIR=" + FLINK_HISTORY_CONF + " HADOOP_CLASSPATH=\"$(hadoop classpath)\""
                    + " /usr/lib/flink/bin/historyserver.sh start-foreground & n=$((n + 1)); "
                    + "fi; "
                    + "if [ -n \"$" + HIVE_METASTORE_VARIABLE + "\" ]; then "
                    + "if [ -z \"$" + NO_HDFS_VARIABLE + "\" ]; then "
                    + "jar=$(ls /usr/lib/hive/lib/hive-exec-[0-9]*.jar | head -1); "
                    + "hdfs dfs -put -f \"$jar\" " + HIVE_JARS
                    + "/$(basename \"$jar\" .jar)-$(sha256sum \"$jar\" | cut -d\" \" -f1).jar || exit 1; fi; "
                    + untilReady("(exec 3<>/dev/tcp/127.0.0.1/" + HIVE_METASTORE_PORT + ") 2>/dev/null")
                    + "fi; "
                    + "if [ -n \"$" + YARN_MEMORY_VARIABLE + "\" ]; then "
                    + untilReady(WEB_READ + RESOURCE_MANAGER_METRICS
                            + " | grep -q \"\\\"activeNodes\\\":[1-9]\"")
                    + untilReady(WEB_READ + JOB_HISTORY_INFO + " | grep -q historyInfo")
                    + "fi; "
                    + "if [ -n \"$" + SPARK_HISTORY_VARIABLE + "\" ]; then "
                    + untilReady("curl -sfk -m 5 " + SPARK_HISTORY_VERSION + " > /dev/null")
                    + "fi; "
                    + "if [ -n \"$" + FLINK_HISTORY_VARIABLE + "\" ]; then "
                    + untilReady("curl -sf -m 5 " + FLINK_HISTORY_CONFIG + " > /dev/null")
                    + "fi; "
                    + "if [ -n \"$" + TIMELINE_VARIABLE + "\" ]; then "
                    + untilReady(WEB_READ + TIMELINE_ABOUT + " > /dev/null")
                    + "fi; "
                    + "if [ -n \"$tez_ui\" ]; then "
                    + untilReady("curl -sfk -m 5 " + TEZ_UI_PAGE + " > /dev/null")
                    + "fi; "
                    + "if [ -n \"$" + EmrHbase.DAEMONS_VARIABLE + "\" ]; then "
                    + untilReady(EmrHbase.masterReady(BIND))
                    + "fi; "
                    + "if [ -n \"$" + EmrPhoenix.QUERY_SERVER_VARIABLE + "\" ]; then "
                    + untilReady(EmrPhoenix.queryServerReady())
                    + "fi; "
                    + "touch " + HDFS_READY + "; "
                    // Not wait -n: an emr-6.x image's bash, 4.2, does not have it.
                    + "while [ \"$(jobs -rp | wc -l)\" = $n ]; do sleep 1; done; rm -f " + HDFS_READY
                    + "; kill $(jobs -rp) 2>/dev/null; exit 1'");

    // A core or task node, started as root: a NodeManager and, on a core node, a DataNode, which reach the primary node
    // by its name on the cluster's network and register under the node's own. It is ready once the ResourceManager, and
    // on a core node the NameNode, knows it; a core node of a cluster with Floci's HBase then starts a region server,
    // once the primary node's ZooKeeper takes connections, and is ready once the master lists it. A daemon that exits
    // ends the container, as on the primary node.
    private static final String NODE_SCRIPT = String.join("\n",
            BIND_SETUP,
            NODE_SETUP,
            "exec setpriv --reuid=hadoop --regid=hadoop --clear-groups bash -c '"
                    + "n=1; if [ -n \"$" + NODE_CORE_VARIABLE + "\" ]; then JDK_JAVA_OPTIONS=\"" + hadoopOpens()
                    + "\" hdfs datanode & n=2; fi; "
                    + "JDK_JAVA_OPTIONS=\"" + hadoopOpens() + "\" yarn nodemanager & "
                    + untilReady(WEB_READ + "\"" + yarnWeb("$FLOCI_HDFS_HOST", RESOURCE_MANAGER_WEB_PORT)
                            + "/ws/v1/cluster/nodes?states=RUNNING\""
                            + " | grep -q \"\\\"nodeHostName\\\":\\\"$" + NODE_HOST_VARIABLE + "\\\"\"")
                    + "if [ -n \"$" + NODE_CORE_VARIABLE + "\" ]; then "
                    + untilReady("curl -sf -m 5 \"http://$FLOCI_HDFS_HOST:9870/jmx?qry=Hadoop:service=NameNode,"
                            + "name=NameNodeInfo\" | grep -q \"$" + NODE_HOST_VARIABLE + ":9866\"")
                    + "fi; "
                    + "if [ -n \"$" + EmrHbase.DAEMONS_VARIABLE + "\" ]; then "
                    + untilReady(EmrHbase.zookeeperReady("$FLOCI_HDFS_HOST"))
                    + EmrHbase.COMMAND_NAME + " regionserver start & n=$((n + 1)); "
                    + untilReady(EmrHbase.regionServerReady("$FLOCI_HDFS_HOST", "$" + NODE_HOST_VARIABLE))
                    + "fi; "
                    + "touch " + HDFS_READY + "; "
                    + "while [ \"$(jobs -rp | wc -l)\" = $n ]; do sleep 1; done; rm -f " + HDFS_READY
                    + "; kill $(jobs -rp) 2>/dev/null; exit 1'");

    // What serves a cluster's kept history once it has ended, started as root: the Spark History Server, reading the
    // event logs kept beside the timeline server's store, the YARN timeline server, on that store, and the Tez UI, as
    // the primary node ran them (SPARK_HISTORY_VARIABLE, TIMELINE_VARIABLE and TEZ_UI_VARIABLE), on their ports, with
    // a configuration of their own, as the cluster's HDFS has gone; the Tez UI's naming the timeline server and the
    // ResourceManager by the primary node's name, FLOCI_HDFS_HOST, as on the node, whose links Floci makes the
    // browser's; with no ResourceManager there, the Tez UI's asks for it go to the timeline server, which answers them
    // that it has nothing, rather than to the node that has gone. HISTORY_READY says it is ready once each answers; a
    // daemon that exits ends the container, which the next link starts again.
    private static final String HISTORY_SCRIPT = String.join("\n",
            "mkdir -p " + HISTORY_CONF + " || exit",
            "printf '%s\\n' '<configuration>' '" + property("fs.defaultFS", "file:///") + "' '</configuration>'"
                    + " > " + HISTORY_CONF + "/core-site.xml || exit",
            "printf '%s\\n' '<configuration>' '" + String.join("", List.of(
                    property("yarn.timeline-service.enabled", "true"),
                    property("yarn.timeline-service.hostname", "localhost"),
                    property("yarn.timeline-service.bind-host", "0.0.0.0"),
                    property("yarn.timeline-service.leveldb-timeline-store.path", HISTORY_TIMELINE),
                    property("yarn.timeline-service.ttl-ms", String.valueOf(TIMELINE_TTL_MS)),
                    property("yarn.timeline-service.http-cross-origin.enabled", "true")))
                    + "' '</configuration>' > " + HISTORY_CONF + "/yarn-site.xml || exit",
            "printf '%s\\n' 'log4j.rootLogger=WARN,console' 'log4j.appender.console=org.apache.log4j.ConsoleAppender'"
                    + " 'log4j.appender.console.layout=org.apache.log4j.PatternLayout'"
                    + " 'log4j.appender.console.layout.ConversionPattern=%d %p %c: %m%n'"
                    + " > " + HISTORY_CONF + "/log4j.properties || exit",
            "if [ -n \"$" + TEZ_UI_VARIABLE + "\" ]; then",
            "  mkdir -p " + TEZ_UI_CONFIG.substring(0, TEZ_UI_CONFIG.lastIndexOf('/')) + " && printf '%s\\n' 'ENV = {'"
                    + " '  hosts: {' \"    timeline: 'http://$FLOCI_HDFS_HOST:" + TIMELINE_WEB_PORT + "',\""
                    + " \"    rm: 'http://$FLOCI_HDFS_HOST:" + TIMELINE_WEB_PORT + "',\" '  },' '};'"
                    + " > " + TEZ_UI_CONFIG + " || exit",
            "fi",
            HADOOP_FOLDER_SETUP,
            "exec setpriv --reuid=hadoop --regid=hadoop --clear-groups bash -c '"
                    + "n=0; "
                    + "if [ -n \"$" + SPARK_HISTORY_VARIABLE + "\" ]; then "
                    + "SPARK_HISTORY_OPTS=\"-Dspark.history.fs.logDirectory=file://" + HISTORY_EVENT_LOGS
                    + " -Dspark.history.ui.port=" + EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT + "\""
                    + " /usr/lib/spark/bin/spark-class org.apache.spark.deploy.history.HistoryServer & n=$((n + 1)); "
                    + "fi; "
                    + "if [ -n \"$" + TIMELINE_VARIABLE + "\" ]; then "
                    + "HADOOP_CONF_DIR=" + HISTORY_CONF + " JDK_JAVA_OPTIONS=\"" + hadoopOpens()
                    + "\" yarn timelineserver & n=$((n + 1)); fi; "
                    + "tez_ui=; [ -z \"$" + TEZ_UI_VARIABLE + "\" ] || [ ! -d " + TEZ_UI_FILES + " ] || tez_ui=1; "
                    + "if [ -n \"$tez_ui\" ]; then "
                    + "python3 -m http.server " + TEZ_UI_PORT + " --bind 0.0.0.0 --directory /usr/lib/tez"
                    + " > /dev/null 2>&1 & n=$((n + 1)); fi; "
                    + "if [ -n \"$" + SPARK_HISTORY_VARIABLE + "\" ]; then "
                    + untilReady("curl -sf -m 5 http://127.0.0.1:" + EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT
                            + "/api/v1/version > /dev/null")
                    + "fi; "
                    + "if [ -n \"$" + TIMELINE_VARIABLE + "\" ]; then "
                    + untilReady("curl -sf -m 5 http://127.0.0.1:" + TIMELINE_WEB_PORT + "/ws/v1/timeline > /dev/null")
                    + "fi; "
                    + "if [ -n \"$tez_ui\" ]; then "
                    + untilReady("curl -sf -m 5 http://127.0.0.1:" + TEZ_UI_PORT + TEZ_UI_PATH + " > /dev/null")
                    + "fi; "
                    + "touch " + HISTORY_READY + "; "
                    + "while [ \"$(jobs -rp | wc -l)\" = $n ]; do sleep 1; done; rm -f " + HISTORY_READY
                    + "; kill $(jobs -rp) 2>/dev/null; exit 1'");
    // Copies the Spark applications' event logs, where there are any, out of the cluster's HDFS into its kept history,
    // as the image's user, the node's daemons' (see keepHistory).
    private static final String KEEP_EVENT_LOGS = String.join("\n",
            HADOOP_FOLDER_SETUP,
            "[ -d " + HISTORY_EVENT_LOGS + " ] || exit 0",
            "hdfs dfs -test -d " + EmrServerlessSparkRunner.SPARK_EVENT_LOGS + " || exit 0",
            "[ -n \"$(hdfs dfs -ls -C " + EmrServerlessSparkRunner.SPARK_EVENT_LOGS + ")\" ] || exit 0",
            "exec hdfs dfs -get -f '" + EmrServerlessSparkRunner.SPARK_EVENT_LOGS + "/*' " + HISTORY_EVENT_LOGS + "/");
    // The clusters whose history container is being started, and the history containers this process has started or
    // found, by name, which a reset or a shutdown removes.
    private final Set<String> historyStarts = ConcurrentHashMap.newKeySet();
    private final Set<String> historyContainers = ConcurrentHashMap.newKeySet();

    // One start at a time in a namespace the steps share, whatever the cluster, as it holds one HDFS.
    private final Object sharedNamespaceStarts = new Object();
    // One start at a time for each cluster's HDFS; a step coming while it starts waits, then finds it running.
    private final Map<String, Object> starting = new ConcurrentHashMap<>();
    // A lock for each image Floci makes for a server beside a primary node, so two clusters starting at once make it
    // once.
    private final Map<String, Object> installing = new ConcurrentHashMap<>();
    // The servers beside primary nodes whose image Floci could not make, by container name: their clusters run without
    // them, rather than have each step wait on another make, until they end.
    private final Set<String> unmade = ConcurrentHashMap.newKeySet();
    // The containers this process started that reach Floci's S3, metastore services, query engines, HBase's daemons on
    // S3 and Hues, by container name: the session each reaches S3 with, if any, and the address of Floci's it was
    // given.
    private final Map<String, MetastoreSession> sessions = new ConcurrentHashMap<>();
    // For each cluster, the session of its instance profile's role what its steps leave on its YARN reaches S3 with.
    private final Map<String, InstanceSession> instanceSessions = new ConcurrentHashMap<>();
    // For each node, the size of each container log already in S3, by its path under YARN_LOGS.
    private final Map<String, Map<String, Long>> archivedLogs = new ConcurrentHashMap<>();
    // The HDFS containers this process has started or found running, by name, which a reset or a shutdown removes.
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    // The core and task nodes' containers this process has started or found, by name.
    private final Set<String> runningNodes = ConcurrentHashMap.newKeySet();
    // The query engine containers this process has started, which a reset or a shutdown removes before the primary
    // nodes whose network they share.
    private final Set<String> runningEngines = ConcurrentHashMap.newKeySet();
    // Those of them that have become ready, coordinators and workers, which a later step finds running and has at once.
    private final Set<String> readyEngines = ConcurrentHashMap.newKeySet();
    // The containers of the servers beside primary nodes this process has started, Hue's, by name, with which server
    // each is, which a reset or a shutdown removes before the primary nodes whose network they share.
    private final Map<String, EmrSidecar> runningSidecars = new ConcurrentHashMap<>();
    // What each of them was started with, its settings among it, by name.
    private final Map<String, Sidecar> startedSidecars = new ConcurrentHashMap<>();
    // For each cluster whose query engine's coordinator this process started, what its workers start from.
    private final Map<String, EngineCluster> engineClusters = new ConcurrentHashMap<>();
    // What each query engine worker this process started was started from, by container name.
    private final Map<String, WorkerStart> workerStarts = new ConcurrentHashMap<>();
    // What the region server of each core node this process started runs with, by container name, which it starts
    // with again while it is decommissioned.
    private final Map<String, ClusterStorage.Hbase> regionServers = new ConcurrentHashMap<>();
    // Where each cluster's query engine gets its shared secret from.
    private final SecureRandom secrets = new SecureRandom();
    // What each cluster's last step started its nodes from, which a resize starts new ones from.
    private final Map<String, NodeRequest> nodeRequests = new ConcurrentHashMap<>();
    // The key stores each cluster's primary node holds, which the runs on the cluster hold too, as on EMR they run on
    // that node. Certificates of other settings change the node's spec, which starts it again, with new ones.
    private final Map<String, EmrTlsCertificates.Stores> primaryStores = new ConcurrentHashMap<>();
    // For each cluster, the nodes being decommissioned, by container name.
    private final Map<String, Map<String, Draining>> draining = new ConcurrentHashMap<>();
    // For each cluster, the core nodes that have gone and are still in HDFS's exclude list, by host name, with the
    // nanoTime they went at.
    private final Map<String, Map<String, Long>> departed = new ConcurrentHashMap<>();
    // The clusters a thread is decommissioning nodes of.
    private final Set<String> decommissioning = ConcurrentHashMap.newKeySet();
    private final Executor decommissions;
    private final Duration decommissionPoll;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerBuilder containerBuilder;
    private final LaunchedContainerAwsEnv awsEnv;
    private final LambdaExecutionRoleCredentials roleCredentials;
    private final CurrentContainerNetworkResolver currentContainer;
    private final EmulatorConfig config;
    private final S3Service s3Service;
    private final Duration hdfsStartTimeout;
    private final LongSupplier nanoTime;
    // The wait between two looks at a starting HDFS or engine.
    private final Sleeper sleeper;
    // The subnet of each cluster's own network, once read (see clusterSubnet).
    private final Map<String, String> subnets = new ConcurrentHashMap<>();
    // The clusters' instance metadata relays; none in a test that has no use for them.
    private final EmrMetadataRelays relays;
    // How each cluster's nodes are known as EC2 instances, by node name (see ClusterStorage.identify).
    private final Map<String, Function<String, Instance>> identities = new ConcurrentHashMap<>();
    // The link-local address each node's container this process started was given, by container name.
    private final Map<String, String> nodeAddresses = new ConcurrentHashMap<>();
    // How many teardowns, by a reset or a shutdown, have run: a step waiting for its cluster's HDFS through one stops.
    private final AtomicLong teardowns = new AtomicLong();

    @Inject
    public EmrClusterStorage(ContainerLifecycleManager lifecycleManager, ContainerBuilder containerBuilder,
                             LaunchedContainerAwsEnv awsEnv, LambdaExecutionRoleCredentials roleCredentials,
                             CurrentContainerNetworkResolver currentContainer, EmulatorConfig config,
                             S3Service s3Service, EmrMetadataRelays relays) {
        this(lifecycleManager, containerBuilder, awsEnv, roleCredentials, currentContainer, config, s3Service,
                HDFS_START_TIMEOUT, System::nanoTime,
                Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("emr-decommission-", 0).factory()),
                DECOMMISSION_POLL, relays);
    }

    EmrClusterStorage(ContainerLifecycleManager lifecycleManager, ContainerBuilder containerBuilder,
                      LaunchedContainerAwsEnv awsEnv, LambdaExecutionRoleCredentials roleCredentials,
                      CurrentContainerNetworkResolver currentContainer, EmulatorConfig config, S3Service s3Service,
                      Duration hdfsStartTimeout, LongSupplier nanoTime) {
        this(lifecycleManager, containerBuilder, awsEnv, roleCredentials, currentContainer, config, s3Service,
                hdfsStartTimeout, nanoTime, Runnable::run, Duration.ZERO);
    }

    EmrClusterStorage(ContainerLifecycleManager lifecycleManager, ContainerBuilder containerBuilder,
                      LaunchedContainerAwsEnv awsEnv, LambdaExecutionRoleCredentials roleCredentials,
                      CurrentContainerNetworkResolver currentContainer, EmulatorConfig config, S3Service s3Service,
                      Duration hdfsStartTimeout, LongSupplier nanoTime, Executor decommissions,
                      Duration decommissionPoll) {
        this(lifecycleManager, containerBuilder, awsEnv, roleCredentials, currentContainer, config, s3Service,
                hdfsStartTimeout, nanoTime, decommissions, decommissionPoll, null);
    }

    EmrClusterStorage(ContainerLifecycleManager lifecycleManager, ContainerBuilder containerBuilder,
                      LaunchedContainerAwsEnv awsEnv, LambdaExecutionRoleCredentials roleCredentials,
                      CurrentContainerNetworkResolver currentContainer, EmulatorConfig config, S3Service s3Service,
                      Duration hdfsStartTimeout, LongSupplier nanoTime, Executor decommissions,
                      Duration decommissionPoll, EmrMetadataRelays relays) {
        this(lifecycleManager, containerBuilder, awsEnv, roleCredentials, currentContainer, config, s3Service,
                hdfsStartTimeout, nanoTime, decommissions, decommissionPoll, relays, Thread::sleep);
    }

    EmrClusterStorage(ContainerLifecycleManager lifecycleManager, ContainerBuilder containerBuilder,
                      LaunchedContainerAwsEnv awsEnv, LambdaExecutionRoleCredentials roleCredentials,
                      CurrentContainerNetworkResolver currentContainer, EmulatorConfig config, S3Service s3Service,
                      Duration hdfsStartTimeout, LongSupplier nanoTime, Executor decommissions,
                      Duration decommissionPoll, EmrMetadataRelays relays, Sleeper sleeper) {
        this.relays = relays;
        this.decommissions = decommissions;
        this.decommissionPoll = decommissionPoll;
        this.lifecycleManager = lifecycleManager;
        this.containerBuilder = containerBuilder;
        this.awsEnv = awsEnv;
        this.roleCredentials = roleCredentials;
        this.currentContainer = currentContainer;
        this.config = config;
        this.s3Service = s3Service;
        this.hdfsStartTimeout = hdfsStartTimeout;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    @Override
    public SparkJobRunner.Storage volumes(String clusterId) {
        return new SparkJobRunner.Storage(
                ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-home"),
                ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-mnt"));
    }

    @Override
    public void create(String clusterId, String accountId, String region) {
        Map<String, String> labels = labels(clusterId, accountId, region, COMPONENT);
        SparkJobRunner.Storage storage = volumes(clusterId);
        lifecycleManager.ensureVolume(storage.home(), labels);
        lifecycleManager.ensureVolume(storage.mnt(), labels);
        lifecycleManager.ensureVolume(storage.metricsCollector(), labels);
    }

    @Override
    public void archiveContainerLogs(String clusterId, String accountId, String region, String logFolder) {
        archiveNodeLogs(clusterId, hdfsName(clusterId), accountId, region, logFolder);
        Collection<String> nodes;
        try {
            nodes = nodeContainers(clusterId).keySet();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not find the nodes of EMR cluster {0} to write their container logs to {1}: {2}",
                    clusterId, logFolder, e.getMessage());
            return;
        }
        for (String node : nodes) {
            archiveNodeLogs(clusterId, node, accountId, region, logFolder);
        }
    }

    private void archiveNodeLogs(String clusterId, String name, String accountId, String region, String logFolder) {
        Map<String, Long> archived = archivedLogs.computeIfAbsent(name, node -> new ConcurrentHashMap<>());
        // One step's end at a time for a node, so of two reading a log that is still growing the later is written last.
        synchronized (archived) {
            try {
                S3Uri folder = S3Uri.parseAnyScheme(logFolder);
                if (lifecycleManager.probeContainer(name) == ContainerLiveness.NOT_RUNNING) {
                    archiveStoppedNodeLogs(name, archived, accountId, region, folder);
                    return;
                }
                for (String log : changedLogs(name, archived)) {
                    archiveLog(name, log, archived, accountId, region, folder);
                }
            } catch (IOException | RuntimeException e) {
                LOG.warnv(e, "Could not write the container logs of EMR cluster {0} to {1}: {2}", clusterId, logFolder,
                        e.getMessage());
            }
        }
    }

    // The node's container logs whose size is not the one already in S3, as <application>/<container>/<file>, but the
    // launch scripts: only those are read from Docker, so a step's end does not bring every earlier application's
    // again. A primary node whose core nodes run the NodeManagers has no such folder, and so none.
    private List<String> changedLogs(String name, Map<String, Long> archived) {
        ContainerExec.Result listed = ContainerExec.run(lifecycleManager.getDockerClient(), name,
                new String[]{"bash", "-c", "[ ! -d " + YARN_LOGS + " ] || exec find " + YARN_LOGS
                        + " -mindepth 3 -maxdepth 3 -type f -printf '%s %P\\n'"},
                LOG_LISTING_SECONDS);
        if (listed.exitCode() != 0) {
            throw new IllegalStateException("Could not list them: " + listed.stderr());
        }
        List<String> changed = new ArrayList<>();
        for (String line : listed.stdout().split("\n")) {
            int space = line.indexOf(' ');
            if (space > 0 && !line.endsWith("/" + CONTAINER_LAUNCH_SCRIPT)
                    && !Long.valueOf(line.substring(0, space)).equals(archived.get(line.substring(space + 1)))) {
                changed.add(line.substring(space + 1));
            }
        }
        return changed;
    }

    // A stopped node answers no command, a decommissioned one among them, whose NodeManager exits once it is, which
    // ends its container, but Docker still copies its files: the whole folder, as this is the last look at a node that
    // goes.
    private void archiveStoppedNodeLogs(String name, Map<String, Long> archived, String accountId, String region,
                                        S3Uri folder) throws IOException {
        try (InputStream archive = lifecycleManager.getDockerClient().copyArchiveFromContainerCmd(name, YARN_LOGS)
                .exec(); TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
            TarArchiveEntry entry;
            while ((entry = entries.getNextEntry()) != null) {
                // logs/<application>/<container>/<file>, as Docker archives the folder.
                String[] path = entry.getName().split("/");
                if (!entry.isFile() || path.length != 4 || CONTAINER_LAUNCH_SCRIPT.equals(path[3])) {
                    continue;
                }
                String log = path[1] + "/" + path[2] + "/" + path[3];
                if (!Objects.equals(archived.get(log), entry.getSize())) {
                    putContainerLog(entries, accountId, region, folder.bucket(), folder.key() + log + ".gz");
                    archived.put(log, entry.getSize());
                }
            }
        }
    }

    private void archiveLog(String name, String log, Map<String, Long> archived, String accountId, String region,
                            S3Uri folder) throws IOException {
        try (InputStream archive = lifecycleManager.getDockerClient()
                .copyArchiveFromContainerCmd(name, YARN_LOGS + "/" + log).exec();
                TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
            TarArchiveEntry entry = entries.getNextEntry();
            if (entry != null && entry.isFile()) {
                putContainerLog(entries, accountId, region, folder.bucket(), folder.key() + log + ".gz");
                // The size Docker gave, which the next look compares, as the log may have grown since it was listed.
                archived.put(log, entry.getSize());
            }
        }
    }

    // Spooled to a file while it is gzipped, as a container's log can be larger than memory should hold.
    private void putContainerLog(InputStream log, String accountId, String region, String bucket, String key)
            throws IOException {
        Path spool = Files.createTempFile("floci-emr-container-log", ".gz");
        try {
            try (OutputStream gzip = new GZIPOutputStream(Files.newOutputStream(spool))) {
                log.transferTo(gzip);
            }
            try (InputStream gzipped = Files.newInputStream(spool)) {
                EmrServerlessSparkRunner.putLog(s3Service, accountId, region, bucket, key, gzipped);
            }
        } finally {
            Files.deleteIfExists(spool);
        }
    }

    @Override
    public boolean metadataServed(String dockerNetwork) {
        String network = network(dockerNetwork);
        return relays != null && network != null && !NO_NETWORK.equals(network) && !sharesNamespace(network);
    }

    @Override
    public String metadataNetwork(String clusterId, String accountId, String region, String relayImage,
                                  String dockerNetwork) {
        if (!metadataServed(dockerNetwork)) {
            return null;
        }
        String name = hdfsName(clusterId);
        lifecycleManager.ensureNetwork(name, labels(clusterId, accountId, region, HDFS_COMPONENT));
        relays.start(clusterId, accountId, region, name, relayImage, metadataTarget(name));
        return name;
    }

    @Override
    public String metadataAddress(String clusterId, Instance instance) {
        return relays != null ? relays.give(clusterId, instance) : null;
    }

    @Override
    public void identify(String clusterId, Function<String, Instance> nodes) {
        identities.put(clusterId, nodes);
    }

    // The address the container of a cluster's node is given on its cluster's network, where its relay answers it as
    // that node, the one it had before released; null where no relay serves the cluster or the node is not known.
    private String nodeAddress(String clusterId, String containerName, String node) {
        releaseNodeAddress(containerName);
        Function<String, Instance> known = identities.get(clusterId);
        Instance instance = served(clusterId) && known != null ? known.apply(node) : null;
        if (instance == null) {
            return null;
        }
        String address = relays.give(clusterId, instance);
        nodeAddresses.put(containerName, address);
        return address;
    }

    private void releaseNodeAddress(String containerName) {
        String address = nodeAddresses.remove(containerName);
        if (address != null && relays != null) {
            relays.release(address);
        }
    }

    // Whether a node's container found running can serve its metadata: on a network a relay serves, one this process
    // did not give an address, an earlier Floci's, has one this process does not know, which it could give another
    // container, so it starts again. One in a namespace the steps share, which no relay serves, has none to know.
    private boolean metadataKnown(String clusterId, String containerName) {
        return !served(clusterId) || !identities.containsKey(clusterId) || nodeAddresses.containsKey(containerName);
    }

    // Whether a relay serves cluster clusterId's network.
    private boolean served(String clusterId) {
        return relays != null && relays.serves(clusterId);
    }

    @Override
    public void releaseMetadataAddress(String address) {
        if (relays != null) {
            relays.release(address);
        }
    }

    // Where the metadata relay on a cluster's network reaches Floci: as FLOCI_ALIAS, Floci's container joining the
    // network, as for the metastore, else Floci on the host at the host's address.
    private String metadataTarget(String network) {
        return attachFloci(network) ? FLOCI_ALIAS : URI.create(awsEnv.flociEndpoint(false)).getHost();
    }

    @Override
    public boolean ownNetwork(String dockerNetwork) {
        String network = network(dockerNetwork);
        return !NO_NETWORK.equals(network) && !sharesNamespace(network);
    }

    @Override
    public SparkJobRunner.Storage hdfs(String clusterId, String accountId, String region, String host, String image,
                                       String dockerNetwork, HiveMetastore hiveMetastore, Supplier<Yarn> yarnNow,
                                       BooleanSupplier stopped) {
        String name = hdfsName(clusterId);
        String network = network(dockerNetwork);
        if (NO_NETWORK.equals(network)) {
            // Its steps have no network, so no HDFS reaches them: they run as without one.
            return volumes(clusterId);
        }
        if (hiveMetastore != null && !hiveMetastore.hdfs() && sharesNamespace(network)) {
            // It runs no HDFS, and its metastore does not run in a namespace the steps share: nothing does.
            return volumes(clusterId);
        }
        long teardown = teardowns.get();
        stopIfStopped(clusterId, teardown, stopped);
        // Its image is there first, pulled when missing: the first pull of the Hive image, 2.7 GB, is no part of the
        // HDFS's start, which the deadline gives two minutes from then, a step waiting while another starts it too.
        // It starts from the id that pull resolved, which another pull of the same tag cannot move.
        String imageId = lifecycleManager.resolveImageForLaunch(containerBuilder.resolveImage(image),
                ImagePullPolicy.PREFER_CACHED, null).imageId();
        boolean shared = sharesNamespace(network);
        // Its query engine's too, Trino's about 1 GB at its first pull, where it runs: beside the metastore, on a
        // network of the cluster's own.
        QueryEngine queryEngine = hiveMetastore != null && !shared ? hiveMetastore.queryEngine() : null;
        String refusal = queryEngine != null ? queryEngine.engine().refusal(queryEngine.config()) : null;
        if (refusal != null) {
            // Failing closed: it does not start, its image not even pulled, as it would not keep out who the cluster
            // means it to, and the rest of the cluster carries on without it.
            LOG.warnv("The {0} does not start: {1}", engineWho(clusterId, queryEngine.engine()), refusal);
            queryEngine = null;
        }
        String engineImageId = queryEngine == null ? null : lifecycleManager.resolveImageForLaunch(
                containerBuilder.resolveImage(queryEngine.image()), ImagePullPolicy.PREFER_CACHED, null).imageId();
        // Those of the servers beside its primary node too, Hue's about 600 MB at its first pull, where the cluster
        // runs them, on a network of the cluster's own. Its YARN is read again under the lock, for its nodes; its
        // servers are the same then.
        Yarn planned = yarnNow != null && !shared ? yarnNow.get() : null;
        Map<EmrSidecar, String> sidecarImageIds = new LinkedHashMap<>();
        for (Sidecar sidecar : planned == null ? List.<Sidecar>of() : planned.sidecars()) {
            String sidecarImageId = sidecarImage(clusterId, sidecar);
            if (sidecarImageId != null) {
                sidecarImageIds.put(sidecar.kind(), sidecarImageId);
            }
        }
        long deadline = nanoTime.getAsLong() + hdfsStartTimeout.toNanos();
        synchronized (starting.computeIfAbsent(clusterId, id -> new Object())) {
            // Read here, so a resize before this took the lock counts, and one after it waits and finds these nodes.
            Yarn yarn = yarnNow != null ? yarnNow.get() : null;
            NodeRequest nodeRequest = yarn == null ? null
                    : new NodeRequest(clusterId, accountId, region, host, imageId, yarn, shared ? null : network);
            String containerId = null;
            List<String> nodes = List.of();
            // One found running whose daemon has just exited stops before it is ready, and is started again, once.
            for (int attempt = 0; containerId == null; attempt++) {
                stopIfStopped(clusterId, teardown, stopped);
                ContainerLiveness liveness = lifecycleManager.probeContainer(name);
                if (liveness == ContainerLiveness.UNKNOWN) {
                    // Docker did not answer: one that may be serving the cluster's other steps is left as it is.
                    throw new IllegalStateException("Could not tell whether the HDFS of EMR cluster " + clusterId
                            + " runs");
                }
                boolean found = liveness == ContainerLiveness.RUNNING && attempt == 0
                        && inStepsNamespace(name, shared ? network : name,
                                shared || primaryAlone(hiveMetastore, yarn) || clusterSubnet(clusterId) == null
                                        ? null : network,
                                imageId, primarySpec(shared, hiveMetastore, yarn))
                        && metadataKnown(clusterId, name)
                        && (shared || hiveMetastore == null && !hbaseOnS3(yarn) || sessionCurrent(name, name));
                // Known before it starts, so a teardown while it starts removes it.
                running.add(name);
                String candidate = found ? name
                        : start(clusterId, accountId, region, host, imageId, dockerNetwork, hiveMetastore, yarn);
                // Before it is awaited, as its readiness needs a DataNode of theirs.
                nodes = nodeRequest != null ? reconcileNodes(nodeRequest, teardown) : List.of();
                if (awaitReady(clusterId, candidate, deadline, teardown, stopped)) {
                    containerId = candidate;
                } else if (!found) {
                    stopIfStopped(clusterId, teardown, stopped);
                    logNodeOutput(clusterId, candidate);
                    throw new IllegalStateException("The HDFS of EMR cluster " + clusterId
                            + " stopped before it was ready");
                }
            }
            // The certificates its primary node holds, with its YARN or, where it runs none, its metastore.
            ClusterStorage.Tls tls = primaryTls(hiveMetastore, yarn);
            if (shared) {
                return withCertificates(volumes(clusterId).withHdfs(host, LOOPBACK, null), clusterId, accountId,
                        region, tls);
            }
            if (nodeRequest != null) {
                awaitNodes(nodeRequest, nodes, deadline, teardown, stopped);
                nodeRequests.put(clusterId, nodeRequest);
            }
            // After the nodes, whose wait has the HDFS's deadline, as the engine's has its own, its workers on them.
            if (queryEngine != null) {
                // The certificate chain its catalogs trust in its metastore, where that serves TLS with the primary
                // node's certificates.
                String metastoreCa = queryEngine.metastoreTls() && tls != null
                        ? primaryStores(clusterId, accountId, region, tls).certificateChain() : null;
                // The primary node's key stores its nodes serve HTTPS with, and trust each other by, where they do.
                EmrTlsCertificates.Stores stores = queryEngine.serverTls() && tls != null
                        ? primaryStores(clusterId, accountId, region, tls) : null;
                startQueryEngine(clusterId, accountId, region, containerId, host, engineImageId, hiveMetastore.role(),
                        queryEngine, metastoreCa, stores, queryEngine.workers(yarn), teardown, stopped);
            } else {
                stopQueryEngine(clusterId);
            }
            // The servers of its applications and those beside it run in the node's network namespace, as on that node
            // on EMR, so they reach Floci as the node does: as the steps do where it is on their network too, else at
            // Floci's address on the cluster's network, as its metastore and the executors YARN runs there do.
            String nodeEndpoint = null;
            if (yarn != null && (!yarn.sidecars().isEmpty() || !yarn.serverPorts().isEmpty())) {
                nodeEndpoint = primaryJoinsSteps(clusterId, network, hiveMetastore, yarn) ? awsEnv.flociEndpoint()
                        : flociEndpointOn(name);
            }
            for (Sidecar sidecar : yarn == null ? List.<Sidecar>of() : yarn.sidecars()) {
                String sidecarImageId = sidecarImageIds.get(sidecar.kind());
                if (sidecarImageId == null) {
                    continue;
                }
                try {
                    startSidecar(clusterId, accountId, region, containerId, host, sidecarImageId, sidecar, yarn,
                            nodeEndpoint, teardown, stopped);
                } catch (ClusterStorage.Stopped e) {
                    throw e;
                } catch (RuntimeException e) {
                    // No step uses it: the cluster runs on without it, and its next step, or its host, tries again.
                    LOG.warnv(e, "Could not start the {0} of EMR cluster {1}: {2}", sidecar.kind().application(),
                            clusterId, e.getMessage());
                }
            }
            SparkJobRunner.Storage storage = volumes(clusterId).withHdfs(host, address(clusterId, containerId), name);
            if (yarn != null && !yarn.serverPorts().isEmpty()) {
                storage = storage.withPrimaryNode(new SparkJobRunner.PrimaryNode(containerId, nodeEndpoint));
            }
            if (hiveMetastore != null) {
                storage = storage.withHiveMetastore("thrift://" + host + ":" + HIVE_METASTORE_PORT);
            }
            if (yarn == null) {
                return withCertificates(storage, clusterId, accountId, region, tls);
            }
            // Its executors reach Floci's S3 from the node as the steps do, the node being on their network too, else
            // at Floci's address on the cluster's network.
            boolean everyWorkerJoined = network != null && clusterSubnet(clusterId) != null
                    && (!primaryAlone(hiveMetastore, yarn) || !yarn.primaryWorks());
            storage = storage.withYarn(host, everyWorkerJoined ? awsEnv.flociEndpoint() : flociEndpointOn(name))
                    .withHdfsSite(yarn.hdfsSite()).withYarnSite(yarn.yarnSite());
            if (yarn.sparkHistory()) {
                storage = storage.withSparkHistoryServer(host);
            }
            if (yarn.timelineServer()) {
                storage = storage.withTimelineServer(host);
            }
            if (yarn.tezShuffle()) {
                storage = storage.withTezShuffle(TEZ_SHUFFLE_SERVICE);
            }
            storage = withCertificates(storage, clusterId, accountId, region, tls);
            return yarn.nodes().stream().anyMatch(Node::core) ? storage.withReplication(yarn.replication()) : storage;
        }
    }

    @Override
    public boolean resize(String clusterId, Supplier<Yarn> yarn) {
        long teardown = teardowns.get();
        try {
            synchronized (starting.computeIfAbsent(clusterId, id -> new Object())) {
                NodeRequest known = nodeRequests.get(clusterId);
                if (known == null) {
                    return true;
                }
                // Read here too, so of two resizes the one that takes the lock last applies what the cluster says now.
                NodeRequest request = known.resizedTo(yarn.get());
                nodeRequests.put(clusterId, request);
                reconcileNodes(request, teardown);
                // The engine's workers follow the nodes, where the cluster's engine runs, and join it as they become
                // ready.
                EngineCluster run = engineClusters.get(clusterId);
                if (run != null && readyEngines.contains(engineName(clusterId, run.queryEngine().engine()))) {
                    engineWorkers(clusterId, run.queryEngine().workers(request.yarn()), teardown);
                }
                return true;
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not resize the nodes of EMR cluster {0}: {1}", clusterId, e.getMessage());
            return false;
        }
    }

    @Override
    public void awaitNodesGone(String clusterId) {
        Map<String, Draining> leaving = draining.get(clusterId);
        if (leaving == null) {
            return;
        }
        Set<String> names = Set.copyOf(leaving.keySet());
        long teardown = teardowns.get();
        try {
            // Read at the decommissioning's own pace; with no thread decommissioning the cluster, none of them goes.
            while (teardowns.get() == teardown && decommissioning.contains(clusterId)) {
                Map<String, Draining> now = draining.get(clusterId);
                if (now == null || names.stream().noneMatch(now::containsKey)) {
                    return;
                }
                Thread.sleep(decommissionPoll.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean resizeQueryEngine(String clusterId) {
        long teardown = teardowns.get();
        try {
            synchronized (starting.computeIfAbsent(clusterId, id -> new Object())) {
                // Its nodes read here, so of two resizes the one that takes the lock last applies what the cluster says
                // now; they join the coordinator as they become ready.
                EngineCluster run = engineClusters.get(clusterId);
                if (run != null && run.queryEngine().ownNodes() != null
                        && readyEngines.contains(engineName(clusterId, run.queryEngine().engine()))) {
                    engineWorkers(clusterId, run.queryEngine().workers(null), teardown);
                }
                return true;
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not resize the query engine workers of EMR cluster {0}: {1}", clusterId,
                    e.getMessage());
            return false;
        }
    }

    // A cluster's core and task nodes: one wanted and not running in the image, or running other daemons (nodeSpec),
    // starts, on the data its volume keeps, one no longer wanted is decommissioned on a thread of its own, and one
    // being decommissioned that is wanted again carries on. A core node found only as its volume, as a shutdown leaves
    // one it cut off while it was decommissioned, starts again on its data to be decommissioned, so HDFS moves its
    // blocks; a task node's volume goes, as it holds none. The names of those wanted.
    private List<String> reconcileNodes(NodeRequest request, long teardown) {
        String clusterId = request.clusterId();
        Map<String, Container> present = nodeContainers(clusterId);
        Map<String, Draining> leaving = draining.computeIfAbsent(clusterId, id -> new ConcurrentHashMap<>());
        boolean changed = false;
        List<String> wanted = new ArrayList<>();
        for (Node node : request.yarn().nodes()) {
            String name = nodeName(clusterId, node);
            wanted.add(name);
            changed |= leaving.remove(name) != null;
            Container container = present.get(name);
            ClusterStorage.Hbase hbase = regionServer(request.yarn(), node);
            Yarn yarn = nodeYarn(request.yarn(), node);
            if (container == null || !"running".equals(container.getState())
                    || !imageOf(request, node).equals(container.getImageId())
                    || !joins(container.getNetworkSettings() != null ? container.getNetworkSettings().getNetworks()
                            : null, clusterSubnet(clusterId) != null ? request.joinedNetwork() : null)
                    || !metadataKnown(clusterId, name)
                    || container.getLabels() == null
                    || !nodeSpec(yarn, node.core(), hbase).equals(container.getLabels().get(NODE_SPEC_LABEL))
                    || hbase != null && hbase.s3() && !sessionCurrent(name, hdfsName(clusterId))) {
                startNode(request, yarn, node.host(), node.core(), imageOf(request, node), name, teardown, hbase);
            } else {
                runningNodes.add(name);
            }
        }
        for (Map.Entry<String, Container> node : present.entrySet()) {
            if (!wanted.contains(node.getKey()) && !leaving.containsKey(node.getKey())) {
                leaving.put(node.getKey(), draining(node.getValue().getLabels(), node.getValue().getImageId()));
                runningNodes.add(node.getKey());
                changed = true;
            }
        }
        for (Map.Entry<String, Map<String, String>> volume : nodeVolumes(clusterId).entrySet()) {
            String name = volume.getKey();
            if (wanted.contains(name) || present.containsKey(name) || leaving.containsKey(name)) {
                continue;
            }
            // Its container, and the image it ran, gone with a shutdown: it starts from the steps' image, which holds
            // HDFS too, and runs only until HDFS has moved its blocks.
            Draining node = draining(volume.getValue(), null);
            if (node.core()) {
                startNode(request, request.yarn(), node.host(), true, request.imageId(), name, teardown,
                        drainingRegionServer(request, name));
                leaving.put(name, node);
                changed = true;
            } else {
                lifecycleManager.removeVolume(name);
            }
        }
        if (changed) {
            syncExcludes(clusterId, leaving.values());
        }
        if (!leaving.isEmpty() && decommissioning.add(clusterId)) {
            decommissions.execute(() -> decommission(request, teardown));
        }
        return wanted;
    }

    // A node being decommissioned, as its container's or its volume's labels say, with an hour and a minute to go in,
    // and the image its container ran, null where it has none.
    private Draining draining(Map<String, String> labels, String imageId) {
        Map<String, String> known = labels != null ? labels : Map.of();
        return new Draining(known.get(NODE_HOST_LABEL), Boolean.parseBoolean(known.get(NODE_CORE_LABEL)),
                nanoTime.getAsLong() + GRACEFUL_DECOMMISSION.plus(DECOMMISSION_MARGIN).toNanos(), imageId);
    }

    // The image a node runs from: the one its own bootstrap left, else the steps'.
    private static String imageOf(NodeRequest request, Node node) {
        return node.image() != null ? node.image() : request.imageId();
    }

    // The YARN as node's daemons run it: the cluster's, with the hdfs-site, mapred-site and yarn-site settings and the
    // certificates' ssl-server.xml and ssl-client.xml properties of the node's own group where it has other ones.
    private static Yarn nodeYarn(Yarn yarn, Node node) {
        Yarn own = node.hdfsSite() != null ? yarn.withHdfsSite(node.hdfsSite()) : yarn;
        own = node.mapredSite() != null ? own.withMapredSite(node.mapredSite()) : own;
        own = node.yarnSite() != null ? own.withYarnSite(node.yarnSite()) : own;
        return node.tls() != null ? own.withTls(node.tls()) : own;
    }

    // The HBase a node's region server runs with, on a core node of a cluster that runs HBase: its own, where its
    // group's or fleet's configurations give it one, else the primary node's; null where it runs none.
    private static ClusterStorage.Hbase regionServer(Yarn yarn, Node node) {
        if (!node.core() || yarn.hbase() == null) {
            return null;
        }
        return node.hbase() != null ? node.hbase() : yarn.hbase();
    }

    // The HBase a core node no longer wanted runs its region server with while it is decommissioned: what it last
    // started with, else the primary node's, as one an earlier process started; null where the cluster runs no HBase.
    private ClusterStorage.Hbase drainingRegionServer(NodeRequest request, String name) {
        Yarn yarn = request.yarn();
        return yarn.hbase() == null ? null : regionServers.getOrDefault(name, yarn.hbase());
    }

    // A node's container, started on the data its volume keeps, from imageId, its daemons running with yarn, the
    // cluster's YARN as the node runs it (nodeYarn), a core node's region server running with hbase, null for none; one
    // whose start a teardown passed goes, as the teardown's sweep may have looked before it was there.
    private void startNode(NodeRequest request, Yarn yarn, String host, boolean core, String imageId, String name,
                           long teardown, ClusterStorage.Hbase hbase) {
        String clusterId = request.clusterId();
        // Known before it starts, so a teardown while it starts removes it.
        runningNodes.add(name);
        lifecycleManager.removeIfExistsStrict(name);
        releaseSession(name);
        // Its volume says whose it is too, so a shutdown that removes its container leaves it findable.
        Map<String, String> volumeLabels = labels(clusterId, request.accountId(), request.region(), COMPONENT);
        volumeLabels.put(NODE_HOST_LABEL, host);
        volumeLabels.put(NODE_CORE_LABEL, String.valueOf(core));
        lifecycleManager.ensureVolume(name, volumeLabels);
        Map<String, String> labels = labels(clusterId, request.accountId(), request.region(), NODE_COMPONENT);
        labels.put(NODE_HOST_LABEL, host);
        labels.put(NODE_CORE_LABEL, String.valueOf(core));
        labels.put(NODE_SPEC_LABEL, nodeSpec(yarn, core, hbase));
        if (hbase != null) {
            regionServers.put(name, hbase);
        } else {
            regionServers.remove(name);
        }
        ContainerBuilder.Builder spec = containerBuilder.newContainer(imageId)
                .withName(name)
                .withUser("root")
                .withEntrypoint(List.of("/bin/bash", "-c", NODE_SCRIPT))
                .withEnv(EmrServerlessSparkRunner.INSTANCE_ROLE_VARIABLE, core ? "CORE" : "TASK")
                .withEnv("FLOCI_HDFS_HOST", request.host())
                .withEnv("FLOCI_HDFS_BIND", "0.0.0.0")
                .withEnv(NODE_HOST_VARIABLE, host)
                .withEnv(REPLICATION_VARIABLE, String.valueOf(yarn.replication()))
                .withEnv(YARN_MEMORY_VARIABLE, String.valueOf(yarn.memoryMb()))
                .withEnv(YARN_VCORES_VARIABLE, String.valueOf(yarn.vcores()))
                .withEnv("HADOOP_CONF_DIR", HDFS_CONF)
                .withEnv("HADOOP_LOG_DIR", "/tmp/floci-hdfs-logs")
                .withNamedVolume(name, "/mnt")
                .withDockerNetwork(Optional.of(hdfsName(clusterId)))
                .withDnsName(host)
                .withLogRotation()
                .withLabels(labels)
                // Its executors reach Floci, Floci on the host by its address, Floci's own certificate trusted.
                .withHostDockerInternalOnLinux()
                .withJavaTrustStore();
        String subnet = request.joinedNetwork() != null ? clusterSubnet(clusterId) : null;
        if (subnet != null) {
            spec.withJoinedNetwork(request.joinedNetwork()).withEmbeddedDns().withEnv(SUBNET_VARIABLE, subnet);
        }
        String address = nodeAddress(clusterId, name, name.substring(name.lastIndexOf("-node-") + "-node-".length()));
        if (address != null) {
            spec.withLinkLocalIp(address);
        }
        if (core) {
            spec.withEnv(NODE_CORE_VARIABLE, "1");
            if (hbase != null) {
                // Reaching ZooKeeper where the primary node runs it.
                int zookeeperPort = yarn.hbase().zookeeperPort();
                hbaseEnvironment(spec, hbase, zookeeperPort, EmrHbase.daemonSite(EmrHbase.site(hbase.site(),
                        request.host(), zookeeperPort, yarn.replication(),
                        hbaseS3(hbase, request.region(), hdfsName(clusterId)), hbase.phoenix() != null), host));
                if (hbase.s3()) {
                    // Its region server reaches Floci's S3 with a session of its own of the instance profile's role.
                    String endpoint = flociEndpointOn(hdfsName(clusterId));
                    spec.withEnv(awsEnv.sdkBaselineEnv(request.region(), Optional.empty(), endpoint,
                            newSession(name, hbase.role(), request.accountId(), endpoint), request.accountId()));
                }
            }
        }
        if (yarn.hadoopFolder() != null) {
            spec.withEnv(HADOOP_FOLDER_VARIABLE, yarn.hadoopFolder());
        }
        siteVariables(spec, yarn);
        webVariables(spec, request.yarn());
        try {
            createAndStart(spec.build(), request.accountId(), request.region(), yarn.tls(), null);
        } catch (RuntimeException e) {
            releaseSession(name);
            throw e;
        }
        if (teardowns.get() != teardown) {
            removeNode(name, false);
            return;
        }
        LOG.infov("Started the {0} node {1} of EMR cluster {2}", core ? "core" : "task", host, clusterId);
    }

    // The settings with which a node's HBase daemons reach Floci's S3, where the cluster's hbase classification puts
    // HBase's root folder: Floci at its address on the cluster's network, named so, as the metastore reaches it; null
    // where the cluster's HDFS holds the folder. Their credentials are in the node's environment (hbaseOnS3, and
    // startNode for a core node's).
    private Map<String, String> hbaseS3(ClusterStorage.Hbase hbase, String region, String network) {
        return hbase.s3() ? EmrServerlessSparkRunner.s3Settings(region, flociEndpointOn(network)) : null;
    }

    // Whether a cluster's HBase keeps its root folder in S3 as its primary node runs it, so the node reaches Floci's S3
    // with a session of the cluster's instance profile's role in its environment, as EMR's daemons run with the
    // instance profile's credentials: S3A finds them there, as no instance metadata may serve the nodes. A core node's
    // region server does the same where what it runs with says so (startNode).
    private static boolean hbaseOnS3(Yarn yarn) {
        return yarn != null && yarn.hbase() != null && yarn.hbase().s3();
    }

    // Whether a cluster's HBase runs Phoenix, whose Query Server runs on the primary node.
    private static boolean runsPhoenix(Yarn yarn) {
        return yarn != null && yarn.hbase() != null && yarn.hbase().phoenix() != null;
    }

    // Whether a cluster's primary node stays on the cluster's network alone, off the steps' network the other nodes
    // join too: it runs Hive 3's metastore or Phoenix's Query Server, neither of which has a setting for the address it
    // listens on, so either would serve every network the node is on, another cluster's steps reaching it.
    private static boolean primaryAlone(HiveMetastore hiveMetastore, Yarn yarn) {
        return hiveMetastore != null || runsPhoenix(yarn);
    }

    // Whether a cluster's primary node joins the steps' network, with Floci's DNS, as its other nodes do: unless it
    // stays off it (primaryAlone), the steps have no network of Floci's, or Docker does not say its own's subnet.
    private boolean primaryJoinsSteps(String clusterId, String network, HiveMetastore hiveMetastore, Yarn yarn) {
        return network != null && !primaryAlone(hiveMetastore, yarn) && clusterSubnet(clusterId) != null;
    }

    // What a node's HBase daemons run with, hbase's: its hbase-env exports, before Floci's own, site as their
    // hbase-site.xml, ZooKeeper at zookeeperPort, and its hbase-log4j2 after the image's log properties.
    private static void hbaseEnvironment(ContainerBuilder.Builder spec, ClusterStorage.Hbase hbase, int zookeeperPort,
                                         Map<String, String> site) {
        spec.withEnv(EmrHbase.environment(hbase.environment()))
                .withEnv(EmrHbase.DAEMONS_VARIABLE, "1")
                .withEnv(EmrHbase.SITE_VARIABLE, EmrHbase.siteLines(site))
                .withEnv(EmrHbase.ZOOKEEPER_PORT_VARIABLE, String.valueOf(zookeeperPort))
                .withEnv(EmrHbase.MASTER_UI_PORT_VARIABLE, String.valueOf(EmrHbase.masterUiPort(site)));
        if (!hbase.log4j2().isEmpty()) {
            spec.withEnv(EmrHbase.LOG4J2_VARIABLE, EmrServerlessSparkRunner.propertiesLines(hbase.log4j2()));
        }
    }

    // Each node ready by the deadline; one that stopped before it was is started again, once.
    private void awaitNodes(NodeRequest request, List<String> nodes, long deadline, long teardown,
                            BooleanSupplier stopped) {
        List<String> wanted = nodes;
        for (int attempt = 0; ; attempt++) {
            boolean ready = true;
            for (String node : wanted) {
                ready = ready && awaitReady(request.clusterId(), node, deadline, teardown, stopped);
            }
            if (ready) {
                return;
            }
            stopIfStopped(request.clusterId(), teardown, stopped);
            if (attempt > 0) {
                throw new IllegalStateException("A node of EMR cluster " + request.clusterId()
                        + " stopped before it was ready");
            }
            wanted = reconcileNodes(request, teardown);
        }
    }

    // The containers of a cluster's core and task nodes, running or not, by name.
    private Map<String, Container> nodeContainers(String clusterId) {
        Map<String, Container> nodes = new LinkedHashMap<>();
        List<Container> containers = lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, NODE_COMPONENT,
                        ContainerStorageHelper.RESOURCE_ID_LABEL, clusterId,
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .exec();
        for (Container container : containers) {
            nodes.put(container.getNames()[0].substring(1), container);
        }
        return nodes;
    }

    // The volumes of a cluster's core and task nodes, with their labels, by name, whether a container has them or not.
    private Map<String, Map<String, String>> nodeVolumes(String clusterId) {
        ListVolumesResponse response = lifecycleManager.getDockerClient().listVolumesCmd()
                .withFilter("label", List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + COMPONENT,
                        ContainerStorageHelper.RESOURCE_ID_LABEL + "=" + clusterId,
                        ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config),
                        NODE_HOST_LABEL))
                .exec();
        Map<String, Map<String, String>> volumes = new LinkedHashMap<>();
        if (response != null && response.getVolumes() != null) {
            for (InspectVolumeResponse volume : response.getVolumes()) {
                Map<String, String> labels = volume.getLabels() != null ? volume.getLabels() : Map.of();
                if (clusterId.equals(labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL))
                        && labels.containsKey(NODE_HOST_LABEL)) {
                    volumes.put(volume.getName(), labels);
                }
            }
        }
        return volumes;
    }

    // Writes the lists of the nodes being decommissioned on the primary node, when they changed, a primary node started
    // again holding none, and has HDFS and YARN read them: "both YARN NodeManager and HDFS DataNode daemons must be
    // decommissioned" on a core node, and only the first on a task node. A node leaves YARN's list once it has gone, as
    // a node that comes back under its name is a new one, and HDFS's once the NameNode has it dead (DEAD_NODE_WAIT). A
    // refresh that fails takes its list away, so the next round's differs and is read again.
    private void syncExcludes(String clusterId, Collection<Draining> nodes) {
        String yarnHosts = hostLines(nodes.stream().filter(Draining::hdfsDone).map(Draining::host).toList());
        List<String> dfs = new ArrayList<>(nodes.stream().filter(Draining::core).map(Draining::host).toList());
        dfs.addAll(departed.getOrDefault(clusterId, Map.of()).keySet());
        String dfsHosts = hostLines(dfs);
        String script = String.join("\n", HADOOP_FOLDER_SETUP,
                "printf '" + yarnHosts + "' > " + YARN_EXCLUDE + ".new || exit 1",
                "printf '" + dfsHosts + "' > " + DFS_EXCLUDE + ".new || exit 1",
                "if ! cmp -s " + YARN_EXCLUDE + ".new " + YARN_EXCLUDE + "; then mv " + YARN_EXCLUDE + ".new "
                        + YARN_EXCLUDE + " && yarn rmadmin -refreshNodes -g " + GRACEFUL_DECOMMISSION.toSeconds()
                        + " -server || { rm -f " + YARN_EXCLUDE + "; exit 1; }; fi",
                "if ! cmp -s " + DFS_EXCLUDE + ".new " + DFS_EXCLUDE + "; then mv " + DFS_EXCLUDE + ".new "
                        + DFS_EXCLUDE + " && hdfs dfsadmin -refreshNodes || { rm -f " + DFS_EXCLUDE + "; exit 1; }; fi");
        try {
            ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), hdfsName(clusterId),
                    new String[]{"bash", "-c", script}, NODE_COMMAND_SECONDS);
            if (result.exitCode() != 0) {
                LOG.warnv("Could not tell EMR cluster {0} which nodes to decommission, which the next round tries"
                        + " again: {1}", clusterId, result.stderr());
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not tell EMR cluster {0} which nodes to decommission, which the next round tries"
                    + " again: {1}", clusterId, e.getMessage());
        }
    }

    private static String hostLines(List<String> hosts) {
        return hosts.stream().map(host -> host + "\\n").collect(Collectors.joining());
    }

    // A thread's work: each node being decommissioned goes once HDFS and YARN have let it, or the time it was given is
    // up, and its containers' logs with it. It ends once the last core node to go is dead to the NameNode, or with its
    // cluster or a teardown. A round that fails, Docker or a command on the primary node failing, leaves every node as
    // it is, and the next asks again.
    private void decommission(NodeRequest request, long teardown) {
        String clusterId = request.clusterId();
        boolean ended = false;
        boolean failing = false;
        try {
            while (true) {
                try {
                    synchronized (starting.computeIfAbsent(clusterId, id -> new Object())) {
                        if (decommissionRound(request, teardown)) {
                            // Under the lock, so a resize from now on starts a thread of its own.
                            decommissioning.remove(clusterId);
                            ended = true;
                            return;
                        }
                    }
                    failing = false;
                } catch (RuntimeException e) {
                    if (failing) {
                        LOG.debugv(e, "Could not decommission the nodes of EMR cluster {0} again: {1}", clusterId,
                                e.getMessage());
                    } else {
                        LOG.warnv(e, "Could not decommission the nodes of EMR cluster {0}, which the next round tries"
                                + " again: {1}", clusterId, e.getMessage());
                    }
                    failing = true;
                }
                Thread.sleep(decommissionPoll.toMillis());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (!ended) {
                decommissioning.remove(clusterId);
            }
        }
    }

    // One round of a cluster's decommissioning, under its lock: true once there is nothing left to do.
    private boolean decommissionRound(NodeRequest request, long teardown) {
        String clusterId = request.clusterId();
        Map<String, Draining> leaving = draining.get(clusterId);
        if (leaving == null || teardowns.get() != teardown) {
            return true;
        }
        Map<String, Long> gone = departed.computeIfAbsent(clusterId, id -> new ConcurrentHashMap<>());
        long now = nanoTime.getAsLong();
        gone.values().removeIf(at -> now - at >= DEAD_NODE_WAIT.toNanos());
        syncExcludes(clusterId, leaving.values());
        for (Map.Entry<String, Draining> node : List.copyOf(leaving.entrySet())) {
            boolean late = now >= node.getValue().deadline();
            if (late || decommissioned(request, node.getKey(), node.getValue(), teardown)) {
                if (late) {
                    LOG.warnv("Node {0} of EMR cluster {1} was not decommissioned in time, and goes anyway",
                            node.getValue().host(), clusterId);
                }
                if (removeDecommissioned(request, node.getKey())) {
                    leaving.remove(node.getKey());
                    if (node.getValue().core()) {
                        gone.put(node.getValue().host(), nanoTime.getAsLong());
                    }
                }
            } else if (!node.getValue().hdfsDone() && hdfsDecommissioned(clusterId, node.getValue())) {
                // YARN is told on the next round.
                leaving.put(node.getKey(), node.getValue().hdfsDecommissioned());
            }
        }
        if (leaving.isEmpty() && gone.isEmpty()) {
            syncExcludes(clusterId, leaving.values());
            return true;
        }
        return false;
    }

    // Whether YARN has finished with a node HDFS has finished with, or it has stopped with nothing left for HDFS to
    // move. A core node that stopped before HDFS moved its blocks holds them still, so it starts again on its data, and
    // one Docker cannot tell the state of is asked about again on the next round.
    private boolean decommissioned(NodeRequest request, String name, Draining node, long teardown) {
        ContainerLiveness liveness = lifecycleManager.probeContainer(name);
        if (liveness == ContainerLiveness.UNKNOWN) {
            return false;
        }
        if (liveness == ContainerLiveness.NOT_RUNNING) {
            if (node.hdfsDone()) {
                return true;
            }
            LOG.infov("The core node {0} of EMR cluster {1} stopped before HDFS moved its blocks, and starts again on"
                    + " its data", node.host(), request.clusterId());
            startNode(request, request.yarn(), node.host(), true, node.imageId() != null ? node.imageId()
                    : request.imageId(), name, teardown, drainingRegionServer(request, name));
            return false;
        }
        return node.hdfsDone() && onPrimary(request.clusterId(), WEB_READ + "\"" + RESOURCE_MANAGER_NODES
                + "DECOMMISSIONED\" | grep -q '\"nodeHostName\":\"" + node.host() + "\"'");
    }

    // Whether HDFS has moved a core node's blocks to the nodes that stay.
    private boolean hdfsDecommissioned(String clusterId, Draining node) {
        return onPrimary(clusterId, "curl -sf -m 5 \"" + NAMENODE_JMX + "NameNodeInfo\" | grep -Eq '" + node.host()
                + ":9866[^}]*Decommissioned'");
    }

    private boolean onPrimary(String clusterId, String command) {
        return ContainerExec.run(lifecycleManager.getDockerClient(), hdfsName(clusterId),
                new String[]{"bash", "-c", command}, NODE_COMMAND_SECONDS).exitCode() == 0;
    }

    // A node that has been decommissioned goes, with its data, as an EC2 instance's disks go with it, its containers'
    // logs in S3 first, while its container is there. Whether it has gone: one Docker keeps, or keeps the data of, is
    // tried again on the next round.
    private boolean removeDecommissioned(NodeRequest request, String name) {
        if (request.yarn().logFolder() != null && runningNodes.contains(name)) {
            archiveNodeLogs(request.clusterId(), name, request.accountId(), request.region(),
                    request.yarn().logFolder());
        }
        if (!removeNode(name, true)) {
            LOG.warnv("Docker kept node {0} of EMR cluster {1} or its data, which the next round removes",
                    name, request.clusterId());
            return false;
        }
        LOG.infov("Node {0} of EMR cluster {1} was decommissioned", name, request.clusterId());
        return true;
    }

    // Removes a node's container and, when asked, its volume; a removal Docker refuses leaves it known, so the next
    // reset or shutdown tries again. Whether it has gone.
    private boolean removeNode(String name, boolean withVolume) {
        // Its query engine's worker first, which shares its network.
        for (EmrQueryEngine engine : EmrQueryEngine.all()) {
            if (!removeEngineKnown(workerName(name, engine))) {
                return false;
            }
        }
        try {
            lifecycleManager.removeIfExistsStrict(name);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the EMR node container {0}: {1}", name, e.getMessage());
            return false;
        }
        // Its address goes only now, so no other container is given it while this one is there.
        releaseNodeAddress(name);
        releaseSession(name);
        regionServers.remove(name);
        runningNodes.remove(name);
        archivedLogs.remove(name);
        return !withVolume || lifecycleManager.removeVolume(name);
    }

    private record NodeRequest(String clusterId, String accountId, String region, String host, String imageId,
                               Yarn yarn, String joinedNetwork) {

        NodeRequest resizedTo(Yarn resized) {
            return new NodeRequest(clusterId, accountId, region, host, imageId, resized, joinedNetwork);
        }
    }

    // A node being decommissioned, which goes anyway at the nanoTime deadline, its own, so one a later resize adds has
    // the whole time too. A core node goes to YARN's decommission only once HDFS has moved its blocks: a decommissioned
    // NodeManager exits, which ends its container, the DataNode with it.
    // It starts again, where it must, from imageId, the image it ran, its own bootstrap's say, or the steps' where it
    // is not known.
    private record Draining(String host, boolean core, boolean hdfsDone, long deadline, String imageId) {
        Draining(String host, boolean core, long deadline, String imageId) {
            this(host, core, !core, deadline, imageId);
        }

        Draining hdfsDecommissioned() {
            return new Draining(host, core, true, deadline, imageId);
        }
    }

    // Whether the container named so, found running, the metastore service or HBase on S3 of a primary node or HBase's
    // region server on S3 of a node, is one this process started, with a session it holds, which reaches Floci's S3 at
    // the address it would be given now on network, Floci's container joining the network again if it has left. One an
    // earlier process left has a session that process's end took away, and one started while Floci's container could
    // not join the network has an address there that no join repairs: both start again, on the data their volume
    // keeps.
    private boolean sessionCurrent(String name, String network) {
        return sessionAt(name, flociEndpointOn(network));
    }

    // Whether the container named so has a session this process holds, with which it reaches Floci's S3 at endpoint.
    private boolean sessionAt(String name, String endpoint) {
        MetastoreSession session = sessions.get(name);
        return session != null && session.endpoint().equals(endpoint);
    }

    // Where a step reaches the cluster's HDFS: its container's address on the cluster's own Docker network.
    private String address(String clusterId, String containerId) {
        String address = lifecycleManager.resolveContainerNetworkIp(containerId, hdfsName(clusterId));
        if (address == null || address.isBlank()) {
            throw new IllegalStateException("The HDFS of EMR cluster " + clusterId
                    + " has no address on Docker network " + hdfsName(clusterId));
        }
        return address;
    }

    // Whether the HDFS container found running is in the namespace the steps run in, as its network mode says: the
    // cluster's own network, the host's, or the same container's, of the image they run in, and runs what spec says
    // (primarySpec); one a process with another docker-network left, one of another image, an earlier Floci's in the
    // Hive image, or one that runs other daemons, goes, and starts again on its data.
    private boolean inStepsNamespace(String name, String stepsNetwork, String joinedNetwork, String imageId,
                                     String spec) {
        InspectContainerResponse container = lifecycleManager.getDockerClient().inspectContainerCmd(name).exec();
        HostConfig hostConfig = container.getHostConfig();
        String networkMode = hostConfig != null ? hostConfig.getNetworkMode() : null;
        Map<String, String> labels = container.getConfig() != null ? container.getConfig().getLabels() : null;
        return Objects.equals(namespaceOf(networkMode), namespaceOf(stepsNetwork))
                && imageId.equals(container.getImageId())
                && labels != null && spec.equals(labels.get(NODE_SPEC_LABEL))
                && joins(container.getNetworkSettings() != null ? container.getNetworkSettings().getNetworks() : null,
                        joinedNetwork);
    }

    // Whether a node's container is on the network its cluster's steps run on too, as one an earlier Floci started on
    // its cluster's network alone is not; true where it need not be.
    private static boolean joins(Map<String, ContainerNetwork> networks, String joinedNetwork) {
        return joinedNetwork == null || networks != null && networks.containsKey(joinedNetwork);
    }

    /**
     * What a cluster's primary node runs, as its container's {@link #NODE_SPEC_LABEL} keeps it: this Floci's version,
     * its script, and the settings of the cluster's YARN and metastore that choose its daemons and how they run; in a
     * namespace the steps share, where none of those daemons runs, the version and script alone. Settings a resize
     * changes, the nodes, the copies of a block and whether the primary node works, are no part of it, so a resize
     * keeps the node.
     */
    static String primarySpec(boolean shared, HiveMetastore hiveMetastore, Yarn yarn) {
        StringBuilder spec = spec(HDFS_SCRIPT);
        specPart(spec, "shared", shared);
        if (shared) {
            return Digests.sha256Hex(spec.toString());
        }
        yarnSpec(spec, yarn, yarn != null ? yarn.hbase() : null);
        if (yarn != null) {
            specPart(spec, "sparkHistory", yarn.sparkHistory());
            specPart(spec, "sparkHistoryHttps", yarn.sparkHistoryHttps());
            specPart(spec, "timelineServer", yarn.timelineServer());
            specPart(spec, "tezUi", yarn.tezUi());
            specPart(spec, "tezUiHttps", yarn.tezUiHttps());
            specPart(spec, "flinkHistory", yarn.flinkHistory() == null ? null : yarn.flinkHistory().webPort());
            specPart(spec, "flinkHistoryEnvironment",
                    yarn.flinkHistory() == null ? null : yarn.flinkHistory().environment());
            specPart(spec, "sidecarPorts", yarn.sidecars().stream().map(Sidecar::port).toList());
            specPart(spec, "serverPorts", yarn.serverPorts());
        }
        specPart(spec, "metastore", hiveMetastore != null);
        if (hiveMetastore != null) {
            specPart(spec, "metastoreRole", hiveMetastore.role());
            specPart(spec, "metastoreSettings", hiveMetastore.settings());
            specPart(spec, "metastoreHdfs", hiveMetastore.hdfs());
            specPart(spec, "queryEnginePort", hiveMetastore.queryEngine() == null ? null
                    : hiveMetastore.queryEngine().port());
            tlsSpec(spec, hiveMetastore.tls());
        }
        return Digests.sha256Hex(spec.toString());
    }

    /**
     * What a cluster's core node, or task node, runs, as {@link #primarySpec} says for its primary node, from the
     * settings of the cluster's YARN that its daemons read, and {@code hbase}, what a core node's region server runs
     * with, null for none, with the port of the primary node's ZooKeeper, which it reaches.
     */
    static String nodeSpec(Yarn yarn, boolean core, ClusterStorage.Hbase hbase) {
        StringBuilder spec = spec(NODE_SCRIPT);
        specPart(spec, "core", core);
        yarnSpec(spec, yarn, hbase);
        specPart(spec, "zookeeperPort", hbase != null && yarn.hbase() != null ? yarn.hbase().zookeeperPort() : null);
        return Digests.sha256Hex(spec.toString());
    }

    // A node's spec as it starts: this Floci's version, which a change in how Floci starts the node's daemons comes
    // with, and the node's script.
    private static StringBuilder spec(String script) {
        StringBuilder spec = new StringBuilder();
        specPart(spec, "version", FlociVersion.current());
        specPart(spec, "script", script);
        return spec;
    }

    // The parts of a node's spec the certificates it holds, tls, give it: none where it holds none.
    private static void tlsSpec(StringBuilder spec, ClusterStorage.Tls tls) {
        if (tls != null) {
            specPart(spec, "tlsLocation", tls.location());
            specPart(spec, "sslServer", tls.sslServer());
            specPart(spec, "sslClient", tls.sslClient());
        }
    }

    // The settings of a cluster's YARN that its primary and its other nodes read alike, and those of hbase, what the
    // node's HBase daemons run with, null where it runs none.
    private static void yarnSpec(StringBuilder spec, Yarn yarn, ClusterStorage.Hbase hbase) {
        specPart(spec, "yarn", yarn != null);
        if (yarn == null) {
            return;
        }
        specPart(spec, "memoryMb", yarn.memoryMb());
        specPart(spec, "vcores", yarn.vcores());
        specPart(spec, "hadoopFolder", yarn.hadoopFolder());
        specPart(spec, "coreSite", yarn.coreSite());
        specPart(spec, "hdfsSite", yarn.hdfsSite());
        specPart(spec, "mapredSite", yarn.mapredSite());
        specPart(spec, "yarnSite", yarn.yarnSite());
        specPart(spec, "tezShuffle", yarn.tezShuffle());
        tlsSpec(spec, yarn.tls());
        specPart(spec, "hbase", hbase != null);
        if (hbase != null) {
            specPart(spec, "hbaseSite", hbase.site());
            specPart(spec, "hbaseLog4j2", hbase.log4j2());
            specPart(spec, "hbaseEnvironment", hbase.environment());
            specPart(spec, "zookeeperConfig", hbase.zookeeperConfig());
            specPart(spec, "hbaseS3", hbase.s3());
            specPart(spec, "hbaseRole", hbase.role());
            specPart(spec, "phoenix", hbase.phoenix() != null);
            if (hbase.phoenix() != null) {
                specPart(spec, "phoenixSite", hbase.phoenix().site());
                specPart(spec, "phoenixLog4j2", hbase.phoenix().log4j2());
            }
        }
    }

    // One setting of a node's spec, each name, value, key and entry's value with its length before it, so no value
    // reads as another setting or entry, and a map's entries in the order of their keys, as an equal map another
    // process holds may give them in another order.
    private static void specPart(StringBuilder spec, String name, Object value) {
        lengthFirst(spec, name);
        if (value instanceof Map<?, ?> map) {
            spec.append('{').append(map.size()).append(':');
            for (Map.Entry<?, ?> entry : new TreeMap<>(map).entrySet()) {
                lengthFirst(spec, String.valueOf(entry.getKey()));
                lengthFirst(spec, entry.getValue() == null ? null : String.valueOf(entry.getValue()));
            }
        } else {
            lengthFirst(spec, value == null ? null : String.valueOf(value));
        }
    }

    // Text with its length before it, null as a mark no text has.
    private static void lengthFirst(StringBuilder spec, String text) {
        if (text == null) {
            spec.append('~');
        } else {
            spec.append(text.length()).append(':').append(text);
        }
    }

    // The namespace a network mode puts a container in, the same for a container's name and its id: the network,
    // the host's, or the id of the container whose namespace it shares.
    private String namespaceOf(String networkMode) {
        if (networkMode == null || !networkMode.startsWith(CONTAINER_NETWORK_PREFIX)) {
            return networkMode;
        }
        String owner = networkMode.substring(CONTAINER_NETWORK_PREFIX.length());
        try {
            return CONTAINER_NETWORK_PREFIX
                    + lifecycleManager.getDockerClient().inspectContainerCmd(owner).exec().getId();
        } catch (RuntimeException e) {
            return networkMode;
        }
    }

    // The network steps run on: docker-network's, else the global one, else Floci's own.
    private String network(String dockerNetwork) {
        return containerBuilder.resolveDockerNetwork(Optional.ofNullable(dockerNetwork)).orElse(null);
    }

    // Whether the steps run in a network namespace they share, the host's or a container's, which the HDFS shares
    // too, as Docker joins a container placed there to no other network.
    private static boolean sharesNamespace(String network) {
        return HOST_NETWORK.equals(network) || network != null && network.startsWith(CONTAINER_NETWORK_PREFIX);
    }

    // Each name and value as a Hadoop property, an argument of the script's printf in double quotes, so a value may
    // name one of the container's variables.
    private static String yarnProperties(List<String> namesAndValues) {
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < namesAndValues.size(); i += 2) {
            properties.append(" \"<property><name>").append(namesAndValues.get(i)).append("</name><value>")
                    .append(namesAndValues.get(i + 1)).append("</value></property>\"");
        }
        return properties.toString();
    }

    // A Hadoop property, as a line of a site file.
    private static String property(String name, String value) {
        return "<property><name>" + name + "</name><value>" + value + "</value></property>";
    }

    // The variables NODE_SETUP writes a node's daemons' core-site.xml and hdfs-site.xml properties from, as yarn, the
    // cluster's YARN as the node runs it, has any, and the one that has its NodeManager run Tez's shuffle handler too.
    private static void siteVariables(ContainerBuilder.Builder spec, Yarn yarn) {
        if (yarn.tezShuffle()) {
            spec.withEnv(TEZ_SHUFFLE_VARIABLE, "1");
        }
        if (!yarn.coreSite().isEmpty()) {
            spec.withEnv(CORE_SITE_VARIABLE, EmrServerlessSparkRunner.siteProperties(yarn.coreSite()));
        }
        if (!yarn.hdfsSite().isEmpty()) {
            spec.withEnv(HDFS_SITE_VARIABLE, EmrServerlessSparkRunner.siteProperties(yarn.hdfsSite()));
        }
        if (!yarn.mapredSite().isEmpty()) {
            spec.withEnv(MAPRED_SITE_VARIABLE, EmrServerlessSparkRunner.siteProperties(yarn.mapredSite()));
        }
        if (!yarn.yarnSite().isEmpty()) {
            spec.withEnv(YARN_SITE_VARIABLE, EmrServerlessSparkRunner.siteProperties(yarn.yarnSite()));
        }
    }

    // The variables that make what reads the primary node's YARN and JobHistory web servers, on a node, read them over
    // HTTPS where they serve it, as primary, the cluster's YARN as that node runs it, says.
    private static void webVariables(ContainerBuilder.Builder spec, Yarn primary) {
        if (yarnHttps(primary)) {
            spec.withEnv(YARN_HTTPS_VARIABLE, "1");
        }
        if (jobHistoryHttps(primary)) {
            spec.withEnv(JOB_HISTORY_HTTPS_VARIABLE, String.valueOf(EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT));
        }
    }

    /**
     * Whether yarn's YARN daemons, as its primary node runs them, serve their web pages over HTTPS alone: Hadoop's
     * {@code HTTPS_ONLY}, in any case, as Hadoop reads it; any other value, its {@code HTTP_AND_HTTPS} among them, is
     * HTTP alone to YARN's web servers.
     */
    static boolean yarnHttps(Yarn yarn) {
        return EmrService.HTTPS_ONLY.equalsIgnoreCase(yarn.yarnSite().get(EmrService.YARN_HTTP_POLICY));
    }

    /** The same for its MapReduce JobHistory server. */
    static boolean jobHistoryHttps(Yarn yarn) {
        return EmrService.HTTPS_ONLY.equalsIgnoreCase(yarn.mapredSite().get(EmrService.JOB_HISTORY_HTTP_POLICY));
    }

    /** The port yarn's primary node's NodeManager serves its web pages on, HTTPS's where it serves HTTPS. */
    static int nodeManagerWebPort(Yarn yarn) {
        return yarnHttps(yarn) ? NODE_MANAGER_HTTPS_PORT : NODE_MANAGER_WEB_PORT;
    }

    /** The port of the web interface of a cluster's Spark History Server, its HTTPS one where it serves HTTPS. */
    static int sparkHistoryWebPort(Yarn yarn) {
        return yarn.sparkHistoryHttps() ? EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT
                : EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT;
    }

    /** The same for its JobHistory server. */
    static int jobHistoryWebPort(Yarn yarn) {
        return jobHistoryHttps(yarn) ? EmrServerlessSparkRunner.JOB_HISTORY_HTTPS_PORT
                : EmrServerlessSparkRunner.JOB_HISTORY_WEB_PORT;
    }

    // The certificates of a cluster's in-transit encryption its primary node holds: those its YARN, yarn, carries,
    // else, where it runs no YARN, those of its metastore, hiveMetastore (HiveMetastore#tls); null for none.
    private static ClusterStorage.Tls primaryTls(HiveMetastore hiveMetastore, Yarn yarn) {
        if (yarn != null) {
            return yarn.tls();
        }
        return hiveMetastore != null ? hiveMetastore.tls() : null;
    }

    // Creates and starts the container of a node of a cluster that holds the certificates tls, with the key stores
    // they give it (EmrTlsCertificates) copied in first where it holds any (certificateStores); those of the primary
    // node of cluster primaryOf, where it is one, kept for the cluster's runs (primaryStores).
    private ContainerLifecycleManager.ContainerInfo createAndStart(ContainerSpec spec, String accountId, String region,
                                                                   ClusterStorage.Tls tls, String primaryOf) {
        if (tls == null) {
            if (primaryOf != null) {
                primaryStores.remove(primaryOf);
            }
            return lifecycleManager.createAndStart(spec);
        }
        EmrTlsCertificates.Stores stores = certificateStores(accountId, region, tls);
        if (primaryOf != null) {
            primaryStores.put(primaryOf, stores);
        }
        return startWithCertificates(spec, tls, out -> EmrTlsCertificates.write(stores, out));
    }

    // Creates and starts the container spec makes, with the files of the certificates tls that files writes copied in
    // at its root first.
    private ContainerLifecycleManager.ContainerInfo startWithCertificates(ContainerSpec spec, ClusterStorage.Tls tls,
                                                                          RetryingTarCopier.TarWriter files) {
        return lifecycleManager.createAndStart(spec, container -> RetryingTarCopier.copyStreamed(
                lifecycleManager.getDockerClient(), container, "/", "the certificates " + tls.location(), files));
    }

    // storage, a run on cluster clusterId holding the certificate files of its primary node where that holds the
    // certificates tls (primaryStores).
    private SparkJobRunner.Storage withCertificates(SparkJobRunner.Storage storage, String clusterId, String accountId,
                                                    String region, ClusterStorage.Tls tls) {
        if (tls == null) {
            return storage;
        }
        EmrTlsCertificates.Stores stores = primaryStores(clusterId, accountId, region, tls);
        return storage.withCertificates(out -> EmrTlsCertificates.writeOnRun(stores, out));
    }

    // The key stores of cluster clusterId's primary node, which holds the certificates tls: those the node was started
    // with, or, where Floci found it running from before or it holds none, running HDFS alone in a namespace the steps
    // share, ones made from the certificates afresh, kept for the cluster's later runs.
    private EmrTlsCertificates.Stores primaryStores(String clusterId, String accountId, String region,
                                                    ClusterStorage.Tls tls) {
        EmrTlsCertificates.Stores kept = primaryStores.get(clusterId);
        EmrTlsCertificates.Stores stores = kept != null ? kept : certificateStores(accountId, region, tls);
        primaryStores.put(clusterId, stores);
        return stores;
    }

    // The key stores the certificates tls names give a node, read from Floci's S3 as the cluster's account in its
    // Region, as each node reads them as it starts. Certificates that cannot be read fail the start, and ones too large
    // to be certificates are not read.
    private EmrTlsCertificates.Stores certificateStores(String accountId, String region, ClusterStorage.Tls tls) {
        String location = tls.location();
        S3Uri object = EmrTlsCertificates.object(location);
        byte[] zip;
        try {
            zip = RequestScopes.callAs(accountId, region, () -> {
                EmrTlsCertificates.checkSize(location, s3Service.headObject(object.bucket(), object.key()).getSize());
                return s3Service.getObject(object.bucket(), object.key()).getData();
            });
        } catch (AwsException e) {
            throw new IllegalArgumentException("Could not read the certificates " + location + ": " + e.getMessage(),
                    e);
        }
        return EmrTlsCertificates.stores(location, zip, tls.sslServer(), tls.sslClient());
    }

    // A node script's wait until condition holds, polled; one of its n daemons exiting meanwhile ends the node.
    private static String untilReady(String condition) {
        return "until " + condition + "; do [ \"$(jobs -rp | wc -l)\" = $n ] || exit 1; sleep 0.2; done; ";
    }

    // The JVM options that open to Hadoop's classes the packages its daemons, HDFS's and YARN's, reach into, as the
    // hadoop-env.sh of EMR's images gives every daemon on Java 17: without them WebHDFS answers each request with a
    // 500, its JAXB unable to reach into java.lang (measured on emr-7.5.0's image).
    private static String hadoopOpens() {
        return EmrServerlessSparkRunner.yarnJavaOptions();
    }

    // A cluster's HDFS container, started anew on the HDFS data its volume holds, which goes with the cluster's other
    // two, with its metastore service when asked; one a restart, a stop or a daemon's exit left goes first. It runs on
    // a Docker network of the cluster's own, where its nodes and steps reach it by its name, and joins the steps'
    // network too, as the other nodes do, its HDFS on its address on the cluster's network alone, unless it runs the
    // metastore or Phoenix's Query Server, which listen on every one (see primaryAlone). In a namespace the steps share
    // it listens on the loopback alone, and the metastore does not run, as Hive 3's has no setting for the address it
    // listens on: it would serve every interface, the host's own for one.
    private String start(String clusterId, String accountId, String region, String host, String imageId,
                         String dockerNetwork, HiveMetastore hiveMetastore, Yarn yarn) {
        String network = network(dockerNetwork);
        if (!sharesNamespace(network)) {
            return createContainer(clusterId, accountId, region, host, imageId, network, false, hiveMetastore, yarn);
        }
        // One namespace holds one HDFS's ports, whose daemons would answer this one's readiness and its steps: the look
        // for another cluster's and this one's start go together, so two clusters' steps cannot both pass it.
        synchronized (sharedNamespaceStarts) {
            String other = otherRunningHdfs(clusterId, network);
            if (other != null) {
                throw new IllegalStateException("The HDFS of EMR cluster " + clusterId + " cannot start while that of"
                        + " EMR cluster " + other + " runs in the network namespace they share");
            }
            return createContainer(clusterId, accountId, region, host, imageId, network, true, null, null);
        }
    }

    // Creates and starts the container start() decided on, in the namespace the steps share or on a network of its
    // cluster's own.
    private String createContainer(String clusterId, String accountId, String region, String host, String imageId,
                                   String network, boolean shared, HiveMetastore hiveMetastore, Yarn yarn) {
        String name = hdfsName(clusterId);
        // One left stopped goes first, and a removal Docker refuses fails the start as it is, not as a name clash: the
        // servers beside it and the query engine on its network before it, the cluster's engine, else any.
        sidecars(clusterId).keySet().forEach(this::removeSidecar);
        for (EmrQueryEngine engine : hiveMetastore != null && hiveMetastore.queryEngine() != null
                ? List.of(hiveMetastore.queryEngine().engine()) : EmrQueryEngine.all()) {
            removeEngine(engineName(clusterId, engine));
        }
        lifecycleManager.removeIfExistsStrict(name);
        releaseSession(name);
        lifecycleManager.ensureVolume(name, labels(clusterId, accountId, region, COMPONENT));
        // Its steps touch its isbusy file in their own containers.
        String metricsCollector = volumes(clusterId).metricsCollector();
        lifecycleManager.ensureVolume(metricsCollector, labels(clusterId, accountId, region, COMPONENT));
        if (!shared) {
            lifecycleManager.ensureNetwork(name, labels(clusterId, accountId, region, HDFS_COMPONENT));
        }
        ContainerBuilder.Builder spec = containerBuilder.newContainer(imageId)
                .withName(name)
                .withUser("root")
                .withEntrypoint(List.of("/bin/bash", "-c", HDFS_SCRIPT))
                .withEnv(EmrServerlessSparkRunner.INSTANCE_ROLE_VARIABLE, "MASTER")
                .withEnv("FLOCI_HDFS_HOST", host)
                .withEnv("FLOCI_HDFS_BIND", shared ? LOOPBACK : "0.0.0.0")
                .withEnv("HADOOP_CONF_DIR", HDFS_CONF)
                .withEnv("HADOOP_LOG_DIR", "/tmp/floci-hdfs-logs")
                .withNamedVolume(name, "/mnt")
                .withNamedVolume(metricsCollector, SparkJobRunner.Storage.METRICS_COLLECTOR)
                .withDockerNetwork(Optional.of(shared ? network : name))
                .withLogRotation()
                .withLabels(labels(clusterId, accountId, region, HDFS_COMPONENT))
                .withLabel(NODE_SPEC_LABEL, primarySpec(shared, hiveMetastore, yarn));
        if (!shared) {
            // Its core and task nodes reach it by its name on the network, which a new address does not change.
            spec.withDnsName(host);
            if (primaryJoinsSteps(clusterId, network, hiveMetastore, yarn)) {
                spec.withJoinedNetwork(network).withEmbeddedDns().withEnv(SUBNET_VARIABLE, clusterSubnet(clusterId));
            }
            String address = nodeAddress(clusterId, name, PRIMARY_NODE);
            if (address != null) {
                spec.withLinkLocalIp(address);
            }
        }
        if (hiveMetastore != null && hiveMetastore.queryEngine() != null && !shared) {
            // Its query engine's port, as the engine's container shares its network, which clients outside the cluster
            // reach through Floci (see queryEngineInterface), as they do its web interfaces.
            spec.withLoopbackPortBinding(hiveMetastore.queryEngine().port(), 0);
        }
        if (yarn != null && !shared) {
            // Its web interfaces, which Floci's application UI links reach, published on the host's loopback interface
            // alone, as Floci on the host reaches them there, and they take no credentials.
            spec.withLoopbackPortBinding(RESOURCE_MANAGER_WEB_PORT, 0)
                    .withLoopbackPortBinding(jobHistoryWebPort(yarn), 0);
            if (yarn.primaryWorks()) {
                spec.withLoopbackPortBinding(nodeManagerWebPort(yarn), 0);
            }
            if (yarn.sparkHistory()) {
                spec.withLoopbackPortBinding(sparkHistoryWebPort(yarn), 0);
            }
            if (yarn.flinkHistory() != null) {
                spec.withLoopbackPortBinding(yarn.flinkHistory().webPort(), 0);
            }
            // Those of the servers beside it, Hue's, whose containers share its network (see sidecarInterface).
            for (Sidecar sidecar : yarn.sidecars()) {
                spec.withLoopbackPortBinding(sidecar.port(), 0);
            }
            // The ports of its applications' servers, Livy's, Zeppelin's, Oozie's and HiveServer2's, whose containers
            // share its network too.
            for (int port : yarn.serverPorts()) {
                spec.withLoopbackPortBinding(port, 0);
            }
            if (yarn.timelineServer()) {
                spec.withLoopbackPortBinding(TIMELINE_WEB_PORT, 0);
            }
            if (yarn.tezUi()) {
                spec.withLoopbackPortBinding(TEZ_UI_PORT, 0);
            }
            if (yarn.sparkHistory() || yarn.timelineServer()) {
                // Its history, in a volume of its own, which outlives the cluster's other storage (see keepHistory).
                String history = historyName(clusterId);
                lifecycleManager.ensureVolume(history, labels(clusterId, accountId, region, HISTORY_COMPONENT));
                spec.withNamedVolume(history, HISTORY_PATH).withEnv(HISTORY_VARIABLE, "1");
            }
        }
        if (yarn != null) {
            spec.withEnv(YARN_MEMORY_VARIABLE, String.valueOf(yarn.memoryMb()))
                    .withEnv(YARN_VCORES_VARIABLE, String.valueOf(yarn.vcores()))
                    .withEnv(REPLICATION_VARIABLE, String.valueOf(yarn.replication()));
            siteVariables(spec, yarn);
            webVariables(spec, yarn);
            if (!yarn.primaryWorks()) {
                spec.withEnv(NODE_WORKERS_VARIABLE, "1");
            }
            if (yarn.hadoopFolder() != null) {
                spec.withEnv(HADOOP_FOLDER_VARIABLE, yarn.hadoopFolder());
            }
            if (yarn.sparkHistory()) {
                spec.withEnv(SPARK_HISTORY_VARIABLE, "1");
            }
            if (yarn.sparkHistoryHttps()) {
                spec.withEnv(SPARK_HISTORY_HTTPS_VARIABLE,
                        String.valueOf(EmrServerlessSparkRunner.SPARK_HISTORY_HTTPS_PORT));
            }
            if (yarn.flinkHistory() != null) {
                spec.withEnv(FLINK_HISTORY_VARIABLE, String.valueOf(yarn.flinkHistory().webPort()));
                yarn.flinkHistory().environment().forEach(spec::withEnv);
            }
            if (yarn.timelineServer()) {
                spec.withEnv(TIMELINE_VARIABLE, "1");
            }
            if (yarn.tezUi()) {
                spec.withEnv(TEZ_UI_VARIABLE, "1");
            }
            if (yarn.tezUiHttps()) {
                spec.withEnv(TEZ_UI_HTTPS_VARIABLE, "1");
            }
            if (yarn.hbase() != null && !shared) {
                // ZooKeeper and HBase's master, and a region server where the node works, named after the node, as the
                // master's reverse DNS would name it after its container.
                Map<String, String> clusterSite = EmrHbase.site(yarn.hbase().site(), host,
                        yarn.hbase().zookeeperPort(), yarn.replication(), hbaseS3(yarn.hbase(), region, name),
                        runsPhoenix(yarn));
                Map<String, String> site = EmrHbase.daemonSite(clusterSite, host);
                hbaseEnvironment(spec, yarn.hbase(), yarn.hbase().zookeeperPort(), site);
                spec.withEnv(EmrHbase.ZOOKEEPER_CONFIG_VARIABLE, EmrHbase.zookeeperConfigLines(
                                EmrHbase.zookeeperConfig(yarn.hbase().zookeeperConfig())))
                        .withLoopbackPortBinding(EmrHbase.masterUiPort(site), 0);
                ClusterStorage.Phoenix phoenix = yarn.hbase().phoenix();
                if (phoenix != null) {
                    // Phoenix's Query Server, with the cluster's hbase-site.xml as its clients read it, its port
                    // published on the host's loopback interface alone, as Floci on the host reaches it there, and it
                    // takes no credentials.
                    Map<String, String> serverSite = EmrPhoenix.queryServerSite(clusterSite, phoenix.site());
                    int port = EmrPhoenix.queryServerPort(serverSite);
                    spec.withEnv(EmrPhoenix.QUERY_SERVER_VARIABLE, "1")
                            .withEnv(EmrPhoenix.SITE_VARIABLE, EmrHbase.siteLines(serverSite))
                            .withEnv(EmrPhoenix.PORT_VARIABLE, String.valueOf(port))
                            .withLoopbackPortBinding(port, 0);
                    if (!phoenix.log4j2().isEmpty()) {
                        spec.withEnv(EmrPhoenix.LOG4J2_VARIABLE,
                                EmrServerlessSparkRunner.propertiesLines(phoenix.log4j2()));
                    }
                }
            }
        }
        if (hiveMetastore != null && !hiveMetastore.hdfs()) {
            spec.withEnv(NO_HDFS_VARIABLE, "1");
        }
        // The metastore and the executors YARN runs reach Floci, Floci on the host by its address, Floci's own
        // certificate trusted when it serves TLS.
        if (hiveMetastore != null || yarn != null) {
            spec.withHostDockerInternalOnLinux().withJavaTrustStore();
        }
        // The metastore and HBase's daemons reach Floci's S3 with a session of the cluster's instance profile's role.
        boolean reachesS3 = hiveMetastore != null || hbaseOnS3(yarn) && !shared;
        String containerId;
        try {
            if (reachesS3) {
                String endpoint = flociEndpointOn(name);
                Optional<SessionCreds> credentials = newSession(name,
                        hiveMetastore != null ? hiveMetastore.role() : yarn.hbase().role(), accountId, endpoint);
                spec.withEnv(awsEnv.sdkBaselineEnv(region, Optional.empty(), endpoint, credentials, accountId));
                if (hiveMetastore != null) {
                    spec.withEnv(HIVE_METASTORE_VARIABLE, String.join(" ",
                                    EmrServerlessSparkRunner.hiveMetastoreSettings(region, accountId, endpoint)))
                            .withEnv(HIVE_METASTORE_SITE_VARIABLE, String.join("\n",
                                    EmrServerlessSparkRunner.hiveSettings(hiveMetastore.settings())));
                }
            }
            containerId = createAndStart(spec.build(), accountId, region, primaryTls(hiveMetastore, yarn),
                    clusterId).containerId();
        } catch (RuntimeException e) {
            // A start that fails leaves no session, nor Floci's container on a network with no service to reach it.
            releaseSession(name);
            if (reachesS3) {
                detachFloci(name);
            }
            throw e;
        }
        LOG.infov("Started the HDFS of EMR cluster {0} as {1}", clusterId, host);
        return containerId;
    }

    // The query engine's coordinator beside the metastore on cluster clusterId's primary node, the container primary,
    // named host, in a container of its own that shares that node's network, as a daemon of the node does, reaching
    // Floci's S3 and Glue with a session for role, as the metastore does, and a worker on each of workers, core and
    // task nodes, the same way (engineWorkers): one there is kept when it runs on this primary node with a session of
    // this process's and the settings queryEngine has, else another starts, with a shared secret of its own, which its
    // workers then share, and the primary node's key stores, stores, where its nodes serve HTTPS. Until the
    // coordinator and each worker have become ready they are waited for, as the step that asks runs the engine's CLI at
    // once: one an earlier step or a resize started too, which has not passed its health check yet.
    private void startQueryEngine(String clusterId, String accountId, String region, String primary, String host,
                                  String imageId, String role, QueryEngine queryEngine, String metastoreCa,
                                  EmrTlsCertificates.Stores stores, List<Node> workers, long teardown,
                                  BooleanSupplier stopped) {
        EmrQueryEngine engine = queryEngine.engine();
        String name = engineName(clusterId, engine);
        String network = CONTAINER_NETWORK_PREFIX
                + lifecycleManager.getDockerClient().inspectContainerCmd(primary).exec().getId();
        EngineCluster running = engineClusters.get(clusterId);
        if (!engineCurrent(name, network) || running == null || !running.queryEngine().runsAs(queryEngine)) {
            removeEngine(name);
            EngineCluster run = new EngineCluster(accountId, region, host, role, queryEngine, imageId, newSecret(),
                    metastoreCa, stores);
            engineClusters.put(clusterId, run);
            String endpoint = flociEndpointOn(hdfsName(clusterId));
            Optional<SessionCreds> credentials = newSession(name, role, accountId, endpoint);
            // Known before it starts, so a teardown while it starts removes it.
            runningEngines.add(name);
            try {
                ContainerBuilder.Builder spec = engineSpec(clusterId, run, queryEngine, name, network,
                                queryEngine.memoryMb(), endpoint, credentials.orElse(null))
                        .withEnv(EmrQueryEngine.CONFIG_VARIABLE, EmrQueryEngine.properties(engine.config(
                                engineConfig(run, queryEngine.config()), !workers.isEmpty(), run.secret())))
                        .withEnv(EmrQueryEngine.NODE_VARIABLE, EmrQueryEngine.properties(stores != null
                                ? EmrQueryEngine.addressedNode(queryEngine.node(), host) : queryEngine.node()));
                engine.catalogs(queryEngine.connectors(), "localhost", run.metastoreCa() != null, endpoint, region)
                        .forEach((catalog, properties) -> spec.withEnv(EmrQueryEngine.CATALOG_PREFIX + catalog,
                                EmrQueryEngine.properties(properties)));
                startEngine(clusterId, run, queryEngine, spec, queryEngine.bootstrapImage(), queryEngine.memoryMb(),
                        engineWho(clusterId, engine), engine.prefix() + ".memory-mb");
            } catch (RuntimeException e) {
                releaseSession(name);
                throw e;
            }
            // A teardown that looked for it before Docker made it has passed it by: it goes now, with the HDFS.
            stopIfStopped(clusterId, teardown, stopped);
            LOG.infov("Started the {0}", engineWho(clusterId, engine));
        }
        // Started before the coordinator is waited for, so that they start as it does.
        engineWorkers(clusterId, workers, teardown);
        if (!readyEngines.contains(name)) {
            awaitEngine(clusterId, engine, name, engineWho(clusterId, engine), teardown, stopped);
            readyEngines.add(name);
        }
        // A query the coordinator is asked before it has learnt of any worker waits for one, as the engine's
        // query-manager.required-workers, 1, has it.
        for (Node node : workers) {
            String worker = workerName(nodeName(clusterId, node), engine);
            if (runningEngines.contains(worker) && !readyEngines.contains(worker)) {
                awaitEngine(clusterId, engine, worker, workerWho(clusterId, node.host(), engine), teardown, stopped);
                readyEngines.add(worker);
            }
        }
    }

    // Removes cluster clusterId's query engine, its workers and then its coordinator, where this process runs one the
    // cluster runs no more, as the coordinator's settings now refuse it: failing closed, as it would no longer keep out
    // who the cluster means it to. A removal Docker refuses is thrown, the engine kept known, so the next start of the
    // cluster's storage tries again.
    private void stopQueryEngine(String clusterId) {
        EngineCluster run = engineClusters.get(clusterId);
        if (run == null) {
            return;
        }
        for (String name : List.copyOf(runningEngines)) {
            if (workerOf(clusterId, name)) {
                removeEngine(name);
            }
        }
        removeEngine(engineName(clusterId, run.queryEngine().engine()));
        engineClusters.remove(clusterId, run);
        LOG.infov("Removed the {0}, which the cluster runs no more", engineWho(clusterId, run.queryEngine().engine()));
    }

    // A worker on each of nodes, cluster clusterId's core and task nodes that run one, in a container of its own that
    // shares the node's network, as a daemon of the node does, or, where the cluster's engine has nodes of its own
    // (QueryEngine.ownNodes), whose nodes run nothing else, on the cluster's network at its node's host name, reaching
    // Floci's S3 and Glue with a session for the cluster's role, as the coordinator does: one there is kept when it
    // runs there now, with the shared secret of the coordinator now running, the files of the image its node has now,
    // what its node runs it with (workerEngine), and a session of this process's, else another starts, as one started
    // before its node's own bootstrap ended has the cluster's files; one on a node no longer among them goes, as its
    // node is decommissioned or leaves. None where this process runs no coordinator for the cluster. One it starts has
    // yet to become ready.
    private void engineWorkers(String clusterId, List<Node> nodes, long teardown) {
        EngineCluster run = engineClusters.get(clusterId);
        if (run == null) {
            return;
        }
        EmrQueryEngine engine = run.queryEngine().engine();
        Set<String> wanted = new HashSet<>();
        for (Node node : nodes) {
            String nodeName = nodeName(clusterId, node);
            String name = workerName(nodeName, engine);
            wanted.add(name);
            String network;
            if (run.queryEngine().ownNodes() != null) {
                network = hdfsName(clusterId);
            } else {
                try {
                    network = CONTAINER_NETWORK_PREFIX
                            + lifecycleManager.getDockerClient().inspectContainerCmd(nodeName).exec().getId();
                } catch (NotFoundException e) {
                    // Its node did not start: it runs no worker either.
                    LOG.warnv("Node {0} of EMR cluster {1} runs no {2} worker, as its container is not there",
                            node.host(), clusterId, engine.application());
                    continue;
                }
            }
            if (engineCurrent(name, network) && new WorkerStart(run.secret(), workerImage(run, node),
                    workerEngine(run, node)).equals(workerStarts.get(name))) {
                continue;
            }
            removeEngine(name);
            startWorker(clusterId, run, node, name, network);
            if (teardowns.get() != teardown) {
                // A teardown that looked for it before Docker made it has passed it by.
                removeEngineKnown(name);
                return;
            }
        }
        for (String name : List.copyOf(runningEngines)) {
            if (workerOf(clusterId, name) && !wanted.contains(name)) {
                removeEngineKnown(name);
            }
        }
    }

    // Cluster clusterId's query engine's worker on node, on network, its node's container's, or the cluster's own,
    // where it takes its node's host name and instance metadata: as the coordinator, but a worker finding it on the
    // primary node, at the address of its node's host, with the memory a worker gets, its catalogs' metastore on the
    // primary node, the files its password authenticator names copied from the image its node's own bootstrap actions
    // left, else the cluster's, and what its node runs it with (workerEngine).
    private void startWorker(String clusterId, EngineCluster run, Node node, String name, String network) {
        QueryEngine queryEngine = workerEngine(run, node);
        EmrQueryEngine engine = queryEngine.engine();
        String endpoint = flociEndpointOn(hdfsName(clusterId));
        Optional<SessionCreds> credentials = newSession(name, run.role(), run.accountId(), endpoint);
        // Known before it starts, so a teardown while it starts removes it.
        runningEngines.add(name);
        workerStarts.put(name, new WorkerStart(run.secret(), workerImage(run, node), queryEngine));
        try {
            ContainerBuilder.Builder spec = engineSpec(clusterId, run, queryEngine, name, network,
                            queryEngine.workerMemoryMb(), endpoint, credentials.orElse(null))
                    .withEnv(EmrQueryEngine.CONFIG_VARIABLE, EmrQueryEngine.properties(engine.workerConfig(
                            engineConfig(run, queryEngine.config()), run.host(),
                            EmrQueryEngine.port(run.queryEngine().config()), run.secret())))
                    .withEnv(EmrQueryEngine.NODE_VARIABLE, EmrQueryEngine.properties(engine.workerNode(
                            queryEngine.node(), node.host())));
            if (run.queryEngine().ownNodes() != null) {
                // Its node's host name, which the coordinator reaches it by on the cluster's network, and its node's
                // instance metadata, as it is all its node runs.
                spec.withDnsName(node.host());
                String address = nodeAddress(clusterId, name, node.id());
                if (address != null) {
                    spec.withLinkLocalIp(address);
                }
            }
            engine.catalogs(queryEngine.connectors(), run.host(), run.metastoreCa() != null, endpoint, run.region())
                    .forEach((catalog, properties) -> spec.withEnv(EmrQueryEngine.CATALOG_PREFIX + catalog,
                            EmrQueryEngine.properties(properties)));
            startEngine(clusterId, run, queryEngine, spec, workerImage(run, node), queryEngine.workerMemoryMb(),
                    workerWho(clusterId, node.host(), engine), engine.prefix() + ".worker-memory-mb");
        } catch (RuntimeException e) {
            releaseSession(name);
            releaseNodeAddress(name);
            workerStarts.remove(name);
            throw e;
        }
        LOG.infov("Started the {0}", workerWho(clusterId, node.host(), engine));
    }

    // A query engine's container named so, the coordinator's or a worker's, from the cluster's engine image in network
    // with memoryMb, reaching Floci's S3 and Glue at endpoint with credentials, null where there are none, with what
    // every node of the engine has, as queryEngine, what its node runs it with, gives it: its environment, log
    // properties, exchange manager and password authenticator; and the certificate chain its catalogs trust in the
    // cluster's metastore, run's, where that serves TLS. Its configuration, node properties and catalogs are its own,
    // the caller's to add.
    private ContainerBuilder.Builder engineSpec(String clusterId, EngineCluster run, QueryEngine queryEngine,
                                                String name, String network, int memoryMb, String endpoint,
                                                SessionCreds credentials) {
        EmrQueryEngine engine = queryEngine.engine();
        ContainerBuilder.Builder spec = containerBuilder.newContainer(run.imageId())
                .withName(name)
                .withNetworkMode(network)
                .withMemoryMb(memoryMb)
                .withEntrypoint(List.of("/bin/bash", "-c", engine.entrypoint()))
                .withEnv(awsEnv.sdkBaselineEnv(run.region(), Optional.empty(), endpoint,
                        Optional.ofNullable(credentials), run.accountId()))
                // After Floci's AWS settings, which an export may change as its trino-env.sh would, and before the
                // files Floci writes, which it may not: Docker keeps the last of a variable given twice.
                .withEnv(queryEngine.environment().entrySet().stream()
                        .map(variable -> variable.getKey() + "=" + variable.getValue()).toList())
                .withEnv(EmrQueryEngine.LOG_VARIABLE, EmrQueryEngine.properties(queryEngine.log()))
                .withEnv(EmrQueryEngine.PASSWORD_AUTHENTICATOR_VARIABLE,
                        EmrQueryEngine.properties(queryEngine.passwordAuthenticator()))
                .withJavaTrustStore()
                .withLogRotation()
                .withLabels(labels(clusterId, run.accountId(), run.region(), engine.component()));
        if (run.metastoreCa() != null) {
            spec.withEnv(EmrQueryEngine.METASTORE_CA_VARIABLE, run.metastoreCa());
        }
        if (queryEngine.exchangeManager() != null) {
            // Trino's alone, the same NameNode on every node, as a worker spools to the files the coordinator names.
            String namenode = EmrTrino.namenode(run.host());
            spec.withEnv(EmrQueryEngine.EXCHANGE_VARIABLE, EmrQueryEngine.properties(EmrTrino.exchangeManager(
                            queryEngine.exchangeManager(), namenode, endpoint, run.region())))
                    .withEnv(EmrQueryEngine.EXCHANGE_SITE_VARIABLE, EmrTrino.exchangeSite(namenode));
        }
        return spec;
    }

    // Starts a query engine's container from spec, with the primary node's key stores copied in first where its nodes
    // serve HTTPS (EngineCluster.stores), in the folder EMR's engine reads its node's from, and the files the password
    // authenticator queryEngine has names, from image, where there is one, none larger than memoryMb, the setting named
    // so, lets the container read: who names it, as "Trino of EMR cluster j-1".
    private void startEngine(String clusterId, EngineCluster run, QueryEngine queryEngine,
                             ContainerBuilder.Builder spec, String image, int memoryMb, String who, String setting) {
        List<String> files = queryEngine.engine().authenticatorFiles(queryEngine.passwordAuthenticator());
        boolean copiesFiles = !files.isEmpty() && image != null;
        if (!copiesFiles && run.stores() == null) {
            lifecycleManager.createAndStart(spec.build());
            return;
        }
        lifecycleManager.createAndStart(spec.build(), container -> {
            if (run.stores() != null) {
                RetryingTarCopier.copyStreamed(lifecycleManager.getDockerClient(), container, "/",
                        "the key stores of the " + who, out -> EmrTlsCertificates.writeOnEngine(run.stores(), out));
            }
            if (copiesFiles) {
                copyAuthenticatorFiles(clusterId, run.accountId(), run.region(), queryEngine.engine(), container,
                        image, files, memoryMb, who, setting);
            }
        });
    }

    // The <engine>-config properties a node of run's engine starts with, config: under them, where its nodes serve
    // HTTPS (EngineCluster.stores), the settings that make them, on the coordinator's port (EmrQueryEngine#tls).
    private static Map<String, String> engineConfig(EngineCluster run, Map<String, String> config) {
        if (run.stores() == null) {
            return config;
        }
        Map<String, String> settings = new LinkedHashMap<>(run.queryEngine().engine().tls(run.host(),
                run.queryEngine().port(), run.stores()));
        settings.putAll(config);
        return settings;
    }

    // A new shared secret for a cluster's query engine nodes, as EMR "automatically configures a shared secret key" for
    // Trino: 32 random bytes, in Base64. It is in each engine container's environment, as the rest of their
    // configuration is.
    private String newSecret() {
        byte[] bytes = new byte[32];
        secrets.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    // The image a query engine worker on node copies its password authenticator's files from: the one its node's own
    // bootstrap actions left, else the cluster's, null where there is neither.
    private static String workerImage(EngineCluster run, Node node) {
        return node.image() != null ? node.image() : run.queryEngine().bootstrapImage();
    }

    // What a query engine worker on node runs with: its own, where its group's or fleet's configurations give it one,
    // else what the coordinator runs with.
    private static QueryEngine workerEngine(EngineCluster run, Node node) {
        return node.engine() != null ? node.engine() : run.queryEngine();
    }

    // What a query engine worker was started from: the shared secret of its coordinator, the image its password
    // authenticator's files came from (workerImage), and what it runs with (workerEngine).
    private record WorkerStart(String secret, String image, QueryEngine queryEngine) {
    }

    // What a cluster's query engine workers start from: the account and Region of the cluster, its primary node's host,
    // the role its nodes reach S3 and Glue with, its engine, the image the engine runs from, the shared secret of the
    // coordinator now running, the certificate chain its catalogs trust in the metastore, null where that serves no
    // TLS, and the primary node's key stores its nodes serve HTTPS with, null where they serve HTTP.
    private record EngineCluster(String accountId, String region, String host, String role, QueryEngine queryEngine,
                                String imageId, String secret, String metastoreCa, EmrTlsCertificates.Stores stores) {
    }

    // The files the cluster's password authenticator names, copied into container, its engine's, made and not started,
    // from image, the one its bootstrap actions left, as EMR's engine finds what they wrote on the primary node it runs
    // on: readable by the user the engine runs as, whoever owned them there. One the image does not hold is left to the
    // engine's own image, and the engine says so where neither holds it. Each goes through a temporary file, never held
    // in Floci's memory, as the cluster makes it as large as it likes (ContainerFiles.copy), but none larger than the
    // memory the engine's container gets (engineMemoryBytes): the engine reads the password file and the key and trust
    // stores into its memory, so a larger one could never serve it, and it is refused before Floci reads any of it,
    // failing the engine's start. The image is read in a container made from it and never started, labelled as the
    // cluster's engine, so that a Floci that stops while it copies sweeps it with that engine.
    private void copyAuthenticatorFiles(String clusterId, String accountId, String region, EmrQueryEngine engine,
                                        String container, String image, List<String> files, int memoryMb, String who,
                                        String setting) {
        DockerClient docker = lifecycleManager.getDockerClient();
        String source = docker.createContainerCmd(image)
                .withLabels(labels(clusterId, accountId, region, engine.component())).exec().getId();
        try {
            long maxBytes = engineMemoryBytes(docker, memoryMb);
            for (String file : files) {
                boolean copied;
                try {
                    copied = ContainerFiles.copy(docker, source, file, container, 0644, maxBytes);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("The " + who + " cannot read " + file
                            + " into the memory its container gets (" + setting + "): " + e.getMessage(), e);
                }
                if (!copied) {
                    LOG.infov("The image the bootstrap actions of EMR cluster {0} left holds no {1}, which its"
                            + " password authenticator names: {2}''s own image may", clusterId, file,
                            engine.application());
                }
            }
        } finally {
            try {
                docker.removeContainerCmd(source).withForce(true).exec();
            } catch (RuntimeException e) {
                LOG.warnv("Could not remove container {0}, made to copy the {1} files of EMR cluster {2}: {3}",
                        source, engine.application(), clusterId, e.getMessage());
            }
        }
    }

    // The memory an engine's container gets: memoryMb, or, where that is not positive and its container has no limit,
    // the Docker host's, all of which it then has; none where Docker does not say how much that is.
    private static long engineMemoryBytes(DockerClient docker, int memoryMb) {
        if (memoryMb > 0) {
            return memoryMb * 1024L * 1024L;
        }
        Long host = docker.infoCmd().exec().getMemTotal();
        return host != null && host > 0 ? host : 0;
    }

    // Whether the query engine's container named so runs on network, the namespace of the primary node now running,
    // with a session of this process's; one an earlier process left has none.
    private boolean engineCurrent(String name, String network) {
        return sessions.containsKey(name) && runsOn(name, network);
    }

    // Removes the query engine's container named so, and its session and its node's metadata address, where it has
    // them, a removal Docker refuses thrown.
    private void removeEngine(String name) {
        lifecycleManager.removeIfExistsStrict(name);
        releaseSession(name);
        releaseNodeAddress(name);
        workerStarts.remove(name);
        runningEngines.remove(name);
        readyEngines.remove(name);
    }

    // The image of sidecar, pulled where the host does not have it, then the one Floci makes of it where sidecar
    // installs something in it (installed), or null where Docker cannot give it: the cluster runs without that server
    // then. Its next step, or its host, pulls again, but a make that failed is not tried again while the cluster lasts,
    // as one may take minutes, which each of its steps would wait.
    private String sidecarImage(String clusterId, Sidecar sidecar) {
        String name = sidecarName(clusterId, sidecar.kind());
        if (unmade.contains(name)) {
            return null;
        }
        String imageId;
        try {
            imageId = lifecycleManager.resolveImageForLaunch(containerBuilder.resolveImage(sidecar.image()),
                    ImagePullPolicy.PREFER_CACHED, null).imageId();
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not pull {0}, the {1} image of EMR cluster {2}: {3}", sidecar.image(),
                    sidecar.kind().application(), clusterId, e.getMessage());
            return null;
        }
        if (sidecar.install() == null) {
            return imageId;
        }
        try {
            return installed(imageId, sidecar);
        } catch (RuntimeException e) {
            unmade.add(name);
            LOG.warnv(e, "Could not make the {0} image of EMR cluster {1} from {2}, so the cluster runs without {0}:"
                    + " {3}", sidecar.kind().application(), clusterId, sidecar.image(), e.getMessage());
            return null;
        }
    }

    // The image Floci makes of imageId for sidecar: what sidecar installs, run as root in a container of imageId, which
    // is committed as the image, as the image's own user, named by both, so one an earlier cluster, or an earlier
    // process, made is used as it is. Its entrypoint is that container's, as nothing but a container of the sidecar's,
    // with an entrypoint of its own, runs it.
    private String installed(String imageId, Sidecar sidecar) {
        EmrSidecar kind = sidecar.kind();
        String repository = ContainerStorageHelper.dockerName(config, SERVICE + "-" + kind.suffix());
        String tag = Digests.sha256Hex(imageId + "\n" + sidecar.install()).substring(0, 12);
        DockerClient docker = lifecycleManager.getDockerClient();
        synchronized (installing.computeIfAbsent(repository + ":" + tag, image -> new Object())) {
            String existing = EmrMadeImages.existing(docker, repository + ":" + tag);
            if (existing != null) {
                return existing;
            }
            LOG.infov("Making {0}:{1}, the {2} image of EMR clusters, from {3}", repository, tag, kind.application(),
                    sidecar.image());
            String user = EmrMadeImages.user(docker, imageId);
            Map<String, String> labels = EmrMadeImages.labels(config, kind.component());
            AtomicReference<String> made = new AtomicReference<>();
            lifecycleManager.runHelper(docker.createContainerCmd(imageId).withLabels(labels).withUser("0")
                            .withEntrypoint("/bin/sh", "-c").withCmd(sidecar.install()),
                    "Making the " + kind.application() + " image of EMR clusters", SIDECAR_INSTALL_TIMEOUT,
                    helper -> { },
                    helper -> made.set(lifecycleManager.commit(helper, repository, tag, user, labels)));
            return made.get();
        }
    }

    // sidecar beside cluster clusterId's primary node, the container primary, named host, in a container of its own
    // that shares that node's network, as a daemon of the node does, from imageId: one there is kept when this process
    // started it on this primary node as sidecar and it runs, reaching Floci at endpoint, or when Docker cannot tell; a
    // reconfiguration of the primary node that changes its settings starts it again, as "Amazon EMR restarts the
    // applications to allow the new configurations to take effect"; else another starts, on the cluster's volume for
    // it, which keeps what it writes while the cluster lasts, Hue's database and session signing key for one, with a
    // session of the cluster's instance profile's role, as the metastore service has, else its account's credentials,
    // held until it goes, and, where it serves HTTPS with them, the PEM certificate files of the primary node, which
    // holds the cluster's, yarn's (Sidecar#certificates). Nothing waits for it, as no step uses it: its host reaches it
    // once it runs (sidecarInterface).
    private void startSidecar(String clusterId, String accountId, String region, String primary, String host,
                              String imageId, Sidecar sidecar, Yarn yarn, String endpoint, long teardown,
                              BooleanSupplier stopped) {
        EmrSidecar kind = sidecar.kind();
        String name = sidecarName(clusterId, kind);
        String network = CONTAINER_NETWORK_PREFIX
                + lifecycleManager.getDockerClient().inspectContainerCmd(primary).exec().getId();
        ContainerLiveness liveness = runningSidecars.containsKey(name) ? lifecycleManager.probeContainer(name)
                : ContainerLiveness.NOT_RUNNING;
        if (liveness == ContainerLiveness.UNKNOWN || liveness == ContainerLiveness.RUNNING
                && sidecar.equals(startedSidecars.get(name)) && onNetwork(name, network) && sessionAt(name, endpoint)) {
            return;
        }
        removeSidecar(name);
        String data = sidecarDataName(clusterId, kind);
        lifecycleManager.ensureVolume(data, labels(clusterId, accountId, region, COMPONENT));
        // Known before it starts, so a teardown while it starts removes it.
        runningSidecars.put(name, kind);
        startedSidecars.put(name, sidecar);
        SessionCreds credentials = newSession(name, sidecar.role(), accountId, endpoint)
                .orElseGet(() -> awsEnv.fallbackCredentials(accountId));
        try {
            ContainerBuilder.Builder spec = containerBuilder.newContainer(imageId)
                    .withName(name)
                    .withNetworkMode(network)
                    .withMemoryMb(sidecar.memoryMb())
                    // Root, to give the volume to the application's user, which its entrypoint runs it as.
                    .withUser("root")
                    .withNamedVolume(data, kind.data())
                    .withEntrypoint(sidecar.entrypoint());
            sidecar.env(new ClusterStorage.SidecarStart(host, region, endpoint, credentials, yarn))
                    .forEach(spec::withEnv);
            ContainerSpec built = spec
                    .withLogRotation()
                    .withLabels(labels(clusterId, accountId, region, kind.component()))
                    .build();
            ClusterStorage.Tls tls = yarn.tls();
            if (sidecar.certificates() && tls != null) {
                EmrTlsCertificates.Stores stores = primaryStores(clusterId, accountId, region, tls);
                startWithCertificates(built, tls, out -> EmrTlsCertificates.writePem(stores, out));
            } else {
                lifecycleManager.createAndStart(built);
            }
        } catch (RuntimeException e) {
            // A start that fails leaves no session.
            releaseSession(name);
            throw e;
        }
        // A teardown that looked for it before Docker made it has passed it by: it goes now, with the HDFS.
        stopIfStopped(clusterId, teardown, stopped);
        LOG.infov("Started the {0} of EMR cluster {1}", kind.application(), clusterId);
    }

    // Whether the container named so runs on network, the namespace of the primary node now running.
    private boolean runsOn(String name, String network) {
        return lifecycleManager.probeContainer(name) == ContainerLiveness.RUNNING && onNetwork(name, network);
    }

    // Whether the container named so is on network.
    private boolean onNetwork(String name, String network) {
        try {
            HostConfig hostConfig = lifecycleManager.getDockerClient().inspectContainerCmd(name).exec()
                    .getHostConfig();
            return hostConfig != null && network.equals(hostConfig.getNetworkMode());
        } catch (NotFoundException e) {
            return false;
        }
    }

    // Removes the container named so of a server beside a primary node, and its session, a removal Docker refuses
    // thrown.
    private void removeSidecar(String name) {
        lifecycleManager.removeIfExistsStrict(name);
        releaseSession(name);
        runningSidecars.remove(name);
        startedSidecars.remove(name);
    }

    // Removes the container named so of kind, as removeEngineKnown does a query engine's.
    private boolean removeSidecarKnown(String name, EmrSidecar kind) {
        return removedKnown(name, this::removeSidecar, kind.application());
    }

    // Removes the containers of servers beside primary nodes, by name with which server each is, as
    // removeSidecarKnown does each. Whether they are all gone.
    private boolean removeSidecarsKnown(Map<String, EmrSidecar> sidecars) {
        boolean gone = true;
        for (Map.Entry<String, EmrSidecar> sidecar : sidecars.entrySet()) {
            gone &= removeSidecarKnown(sidecar.getKey(), sidecar.getValue());
        }
        return gone;
    }

    // The containers of cluster clusterId's servers beside its primary node, by name, with which server each is.
    private Map<String, EmrSidecar> sidecars(String clusterId) {
        Map<String, EmrSidecar> sidecars = new LinkedHashMap<>();
        for (EmrSidecar kind : EmrSidecar.all()) {
            sidecars.put(sidecarName(clusterId, kind), kind);
        }
        return sidecars;
    }

    // The container of cluster clusterId's server kind.
    private String sidecarName(String clusterId, EmrSidecar kind) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-" + kind.suffix());
    }

    // The volume of cluster clusterId's server kind, what it writes, which goes with the cluster.
    private String sidecarDataName(String clusterId, EmrSidecar kind) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-" + kind.suffix() + "-data");
    }

    // Removes the query engine's container named so, a removal Docker refuses logged and the container kept known, so
    // the next reset or shutdown tries again. Whether it is gone.
    private boolean removeEngineKnown(String name) {
        return removedKnown(name, this::removeEngine, "query engine");
    }

    // Removes the container named so with removal, which forgets it once gone, a removal Docker refuses logged as of
    // what, as "query engine". Whether it is gone.
    private static boolean removedKnown(String name, Consumer<String> removal, String what) {
        try {
            removal.accept(name);
            return true;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the {0} container {1}: {2}", what, name, e.getMessage());
            return false;
        }
    }

    // Waits for engine's container named so, the coordinator's or a worker's, who names it, to have said it has started
    // for ENGINE_SETTLE, within ENGINE_START_TIMEOUT (EmrQueryEngine.readyCheck): until the coordinator's node manager
    // has learnt that a node serves its catalogs, a query that reads one fails "No nodes available to run query", one
    // with none running already.
    private void awaitEngine(String clusterId, EmrQueryEngine engine, String name, String who, long teardown,
                             BooleanSupplier stopped) {
        long deadline = nanoTime.getAsLong() + ENGINE_START_TIMEOUT.toNanos();
        long answering = Long.MIN_VALUE;
        while (teardowns.get() == teardown && !stopped.getAsBoolean()) {
            // Docker refuses an exec into a container that has stopped, so that is looked at first.
            if (lifecycleManager.probeContainer(name) == ContainerLiveness.NOT_RUNNING) {
                logEngineOutput(who, name);
                throw new IllegalStateException("The " + who + " stopped before it was ready");
            }
            ContainerExec.Result check;
            try {
                check = ContainerExec.run(lifecycleManager.getDockerClient(), name,
                        engine.readyCheck().toArray(String[]::new), 30);
            } catch (RuntimeException e) {
                // It may have stopped after it was looked at, which makes Docker refuse the exec: the next look
                // says so.
                if (lifecycleManager.probeContainer(name) == ContainerLiveness.NOT_RUNNING) {
                    continue;
                }
                throw e;
            }
            long now = nanoTime.getAsLong();
            if (check.exitCode() != 0) {
                answering = Long.MIN_VALUE;
            } else if (answering == Long.MIN_VALUE) {
                answering = now;
            }
            if (answering != Long.MIN_VALUE && now - answering >= ENGINE_SETTLE.toNanos()) {
                return;
            }
            if (now >= deadline) {
                logEngineOutput(who, name);
                throw new IllegalStateException("The " + who + " did not start within "
                        + ENGINE_START_TIMEOUT.toSeconds() + " seconds");
            }
            try {
                sleeper.sleep(HDFS_POLL_INTERVAL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Stopped waiting for the " + who, e);
            }
        }
        stopIfStopped(clusterId, teardown, stopped);
    }

    // What an engine that did not become ready, who names it, last wrote, in Floci's log, as its container goes with
    // its cluster.
    private void logEngineOutput(String who, String name) {
        LOG.warnv("The {0} did not become ready. It last wrote:\n{1}", who,
                lifecycleManager.lastLogLines(name, NODE_LOG_LINES, NODE_LOG_READ));
    }

    // Removes cluster clusterId's coordinator, as removeEngineKnown does: of the engine of run, what this process
    // started it from, else of each engine. Whether they are gone.
    private boolean removeEnginesKnown(String clusterId, EngineCluster run) {
        boolean gone = true;
        for (EmrQueryEngine engine : run != null ? List.of(run.queryEngine().engine()) : EmrQueryEngine.all()) {
            gone &= removeEngineKnown(engineName(clusterId, engine));
        }
        return gone;
    }

    // The container of cluster clusterId's coordinator of engine.
    private String engineName(String clusterId, EmrQueryEngine engine) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-" + engine.prefix());
    }

    // The container of engine's worker on the core or task node whose container is named nodeName.
    private static String workerName(String nodeName, EmrQueryEngine engine) {
        return nodeName + "-" + engine.prefix();
    }

    // Whether the container named so is one of cluster clusterId's query engine's workers.
    private boolean workerOf(String clusterId, String name) {
        return name.startsWith(ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-node-"))
                && EmrQueryEngine.all().stream().anyMatch(engine -> name.endsWith("-" + engine.prefix()));
    }

    // What names cluster clusterId's coordinator of engine in messages, as "Trino of EMR cluster j-1".
    private static String engineWho(String clusterId, EmrQueryEngine engine) {
        return engine.application() + " of EMR cluster " + clusterId;
    }

    // What names engine's worker on the node named host in messages.
    private static String workerWho(String clusterId, String host, EmrQueryEngine engine) {
        return engine.application() + " worker on node " + host + " of EMR cluster " + clusterId;
    }

    // The subnet of a cluster's own network, which exists, as Docker says it: where it is known, the cluster's nodes
    // join the steps' network too, their HDFS and YARN listening on their address in that subnet alone (see
    // BIND_SETUP), so the steps' network's containers, other clusters' among them, reach neither; where it is not, they
    // stay on their cluster's network alone, as is logged. Kept once read, for the network keeps it.
    private String clusterSubnet(String clusterId) {
        String known = subnets.get(clusterId);
        if (known != null) {
            return known;
        }
        String network = hdfsName(clusterId);
        String subnet = null;
        try {
            Network inspected = lifecycleManager.getDockerClient().inspectNetworkCmd().withNetworkId(network).exec();
            if (inspected != null && inspected.getIpam() != null && inspected.getIpam().getConfig() != null
                    && !inspected.getIpam().getConfig().isEmpty()) {
                subnet = inspected.getIpam().getConfig().getFirst().getSubnet();
            }
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read the subnet of Docker network {0}: {1}", network, e.getMessage());
        }
        if (subnet == null || !subnet.contains(".")) {
            LOG.warnv("The nodes of EMR cluster {0} stay on its network alone, as its subnet is not known", clusterId);
            return null;
        }
        subnets.put(clusterId, subnet);
        return subnet;
    }

    // Where the metastore service, on the cluster's network, which Docker keeps apart from Floci's, reaches Floci's
    // S3: Floci on the host at the host's address, as the steps reach it; Floci in a container of its own as
    // FLOCI_ALIAS, its container joining the cluster's network, as it joins the networks of EC2 VPCs.
    private String flociEndpointOn(String network) {
        String endpoint = awsEnv.flociEndpoint(false);
        return attachFloci(network) ? "http://" + FLOCI_ALIAS + ":" + URI.create(endpoint).getPort() : endpoint;
    }

    // Whether Floci's own container is on the network, joined to it unless it was; false when Floci runs on the host,
    // or its container could not join, which leaves the metastore service its address on Floci's network.
    private boolean attachFloci(String network) {
        Optional<String> floci = currentContainer.resolveContainerId();
        if (floci.isEmpty()) {
            return false;
        }
        try {
            lifecycleManager.ensureConnected(floci.get(), network, FLOCI_ALIAS);
            currentContainer.membershipChanged();
            return true;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not connect Floci''s container {0} to the Docker network {1}, so the Hive metastore"
                    + " on it may not reach Floci''s S3: {2}", floci.get(), network, e.getMessage());
            return false;
        }
    }

    // Floci's container leaves a cluster's network, which it joined for the metastore service, so the network can go,
    // and Floci's container, restarted, does not find itself on it. Whether it is off it.
    private boolean detachFloci(String network) {
        Optional<String> floci = currentContainer.resolveContainerId();
        if (floci.isEmpty()) {
            return true;
        }
        boolean off = lifecycleManager.disconnectFromNetwork(floci.get(), network);
        currentContainer.membershipChanged();
        return off;
    }

    // A session of role for the container named so, which reaches Floci's S3 at endpoint with it, held until the
    // container goes (releaseSession); empty where IAM holds no such role, the container keeping its account's
    // credentials then.
    private Optional<SessionCreds> newSession(String name, String role, String accountId, String endpoint) {
        Optional<SessionCreds> credentials = roleCredentials.forRole(role, accountId, name);
        sessions.put(name, new MetastoreSession(accountId, credentials.map(SessionCreds::accessKeyId).orElse(null),
                endpoint));
        return credentials;
    }

    // The session the container named so reached S3 with goes with the container.
    private void releaseSession(String name) {
        MetastoreSession session = sessions.remove(name);
        if (session != null && session.accessKeyId() != null) {
            roleCredentials.unregister(session.accountId(), session.accessKeyId());
        }
    }

    private record MetastoreSession(String accountId, String accessKeyId, String endpoint) {
    }

    @Override
    public Optional<SessionCreds> instanceSession(String clusterId, String role, String accountId) {
        if (role == null) {
            return Optional.empty();
        }
        // Made once, a step racing another for it taking the same, named for the cluster's primary node.
        return Optional.ofNullable(instanceSessions.computeIfAbsent(clusterId, known -> new InstanceSession(accountId,
                roleCredentials.forRole(role, accountId, hdfsName(known)).orElse(null))).credentials());
    }

    // The session the cluster's YARN applications reached S3 with goes with its storage, or with Floci's containers.
    private void releaseInstanceSession(String clusterId) {
        InstanceSession session = instanceSessions.remove(clusterId);
        if (session != null && session.credentials() != null) {
            roleCredentials.unregister(session.accountId(), session.credentials().accessKeyId());
        }
    }

    // A cluster's session, null where IAM holds no such role, which is kept so it is asked for once.
    private record InstanceSession(String accountId, SessionCreds credentials) {
    }

    // The cluster of another HDFS container of this deployment running in the namespace network gives, or null.
    private String otherRunningHdfs(String clusterId, String network) {
        for (Container container : lifecycleManager.getDockerClient().listContainersCmd()
                .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, HDFS_COMPONENT,
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .exec()) {
            String other = container.getLabels() != null
                    ? container.getLabels().get(ContainerStorageHelper.RESOURCE_ID_LABEL) : null;
            // Only one in this very namespace holds its ports, not one on its own network or in another namespace.
            String networkMode = container.getHostConfig() != null ? container.getHostConfig().getNetworkMode() : null;
            if (other != null && !other.equals(clusterId)
                    && Objects.equals(namespaceOf(networkMode), namespaceOf(network))) {
                return other;
            }
        }
        return null;
    }

    /**
     * Where Floci reaches a web interface's port on the cluster's primary node, once the node is ready: Floci on the
     * host at the port Docker published for it on the host's loopback interface; Floci in a container of its own at
     * the node's address on the cluster's network, which its container joins, as the node's daemons listen there
     * alone (see BIND_SETUP).
     */
    @Override
    public Optional<ContainerLifecycleManager.EndpointInfo> webInterface(String clusterId, int port) {
        String name = hdfsName(clusterId);
        try {
            if (lifecycleManager.probeContainer(name) != ContainerLiveness.RUNNING
                    || ContainerExec.run(lifecycleManager.getDockerClient(), name,
                            new String[]{"test", "-f", HDFS_READY}, 10).exitCode() != 0) {
                return Optional.empty();
            }
            if (currentContainer.resolveContainerId().isPresent() && !attachFloci(name)) {
                return Optional.empty();
            }
            return Optional.of(lifecycleManager.resolveEndpoint(name, port, name));
        } catch (RuntimeException e) {
            // Stopped since it was looked at, or started before its ports were published.
            LOG.debugv(e, "Port {0} of the primary node of EMR cluster {1} is not reachable: {2}", port, clusterId,
                    e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * What keeps the cluster busy on its primary node, once the node is ready: its ResourceManager's applications
     * pending or running, its HDFS's capacity in use, and how long ago its isbusy file was touched. A node that is not
     * running, or not ready, has nothing on it; one Docker cannot tell the state of, or whose daemons do not answer,
     * throws, as what runs on it is not known.
     */
    @Override
    public OnClusterWork onClusterWork(String clusterId) {
        return askPrimary(clusterId, ON_CLUSTER_WORK, ON_CLUSTER_WORK_SECONDS, EmrClusterStorage::readOnClusterWork,
                OnClusterWork.NONE, "did not say what keeps it busy");
    }

    /**
     * What managed scaling reads of YARN on the cluster's primary node, once the node is ready: its ResourceManager's
     * cluster metrics, where it runs YARN. A node that is not running, or not ready, gives none; one Docker cannot tell
     * the state of, or whose ResourceManager does not answer, throws.
     */
    @Override
    public YarnDemand yarnDemand(String clusterId) {
        return askPrimary(clusterId, YARN_DEMAND, YARN_DEMAND_SECONDS, EmrClusterStorage::readYarnDemand, null,
                "did not say what YARN asks for");
    }

    /**
     * What EMR's CloudWatch metrics read on the cluster's primary node, once the node is ready, for the window from
     * {@code from} to {@code to}: its ResourceManager's cluster metrics and the applications submitted and ended in the
     * window, and where {@code jobCounters} the counters of the MapReduce jobs its JobHistory server finished in it,
     * where it runs YARN; its NameNode's FSNamesystem where it runs HDFS. A node that is not running, or not ready,
     * gives none; one Docker cannot tell the state of, or whose daemons do not answer, throws.
     */
    @Override
    public OnClusterMetrics onClusterMetrics(String clusterId, Instant from, Instant to, boolean jobCounters) {
        return askPrimary(clusterId, onClusterMetricsCommand(from, to, jobCounters), ON_CLUSTER_METRICS_SECONDS,
                EmrClusterStorage::readOnClusterMetrics, null, "gave no metrics");
    }

    @Override
    public NodesInUse nodesInUse(String clusterId, boolean primaryWorks) {
        List<String> names = nodeManagerNames(clusterId, primaryWorks);
        if (names.isEmpty()) {
            return null;
        }
        // The streams go over the streaming client, so a cluster of many nodes takes no control-plane lease.
        return nodesInUse(names, DockerStatsSamples.consecutive(lifecycleManager.getStreamingDockerClient(), names,
                NODE_STATS_SECONDS), name -> lifecycleManager.probeContainer(name) != ContainerLiveness.NOT_RUNNING);
    }

    /**
     * The running containers of the nodes running a cluster's NodeManagers: its core and task nodes', and its primary
     * node's too where it {@code primaryWorks}.
     */
    List<String> nodeManagerNames(String clusterId, boolean primaryWorks) {
        List<String> names = new ArrayList<>(nodeContainers(clusterId).entrySet().stream()
                .filter(node -> "running".equals(node.getValue().getState())).map(Map.Entry::getKey).toList());
        String primary = hdfsName(clusterId);
        if (primaryWorks && running(primary, clusterId)) {
            names.add(primary);
        }
        return names;
    }

    /**
     * What the nodes of those names use, from two consecutive samples of each one's stats. A node that gave fewer, or
     * only samples with no memory, is not counted where it has stopped since it was listed, and otherwise, as when its
     * second sample did not come in time, leaves what they use unknown: null, as where none runs. {@code stillRunning}
     * says whether a node may still run.
     */
    static NodesInUse nodesInUse(List<String> names, Map<String, List<Statistics>> samples,
                                 Predicate<String> stillRunning) {
        int running = 0;
        double memoryMb = 0;
        double vcpus = 0;
        for (String name : names) {
            List<Statistics> read = samples.getOrDefault(name, List.of()).stream()
                    .filter(sample -> sample.getMemoryStats() != null && sample.getMemoryStats().getUsage() != null)
                    .toList();
            if (read.size() < 2) {
                if (stillRunning.test(name)) {
                    return null;
                }
                continue;
            }
            Double used = DockerStatsUsage.vcpusUsed(read.get(0), read.get(1));
            if (used == null) {
                return null;
            }
            running++;
            memoryMb += DockerStatsUsage.memoryInUse(read.get(1).getMemoryStats()) / (1024.0 * 1024.0);
            vcpus += used;
        }
        return running == 0 ? null : new NodesInUse(running, memoryMb, vcpus);
    }

    /**
     * Runs a command of {@link #primaryReads} on the cluster's primary node, for at most {@code seconds}, and reads
     * what it printed with {@code read}: {@code none} where the node is not running, or not ready. Where Docker cannot
     * tell whether it runs, or its daemons do not answer while it runs, throws, saying the node {@code failed}.
     */
    private <T> T askPrimary(String clusterId, String command, int seconds, Function<String, T> read, T none,
                             String failed) {
        String name = hdfsName(clusterId);
        if (running(name, clusterId)) {
            ContainerExec.Result printed;
            try {
                printed = ContainerExec.run(lifecycleManager.getDockerClient(), name,
                        new String[]{"bash", "-c", command}, seconds);
            } catch (RuntimeException e) {
                if (running(name, clusterId)) {
                    throw e;
                }
                return none;
            }
            if (printed.exitCode() == 0 && !printed.timedOut()) {
                return read.apply(printed.stdout());
            }
            if (printed.exitCode() != ON_CLUSTER_NOT_READY && running(name, clusterId)) {
                throw new IllegalStateException("The primary node of EMR cluster " + clusterId + " " + failed + ": "
                        + printed.summary());
            }
        }
        return none;
    }

    /**
     * What {@link #onClusterMetrics} runs on the primary node for the window from {@code from}, inclusive, to {@code
     * to}, exclusive, a line each: the ResourceManager's cluster metrics, the applications submitted in the window and
     * those that finished in it, and the JobHistory server's MapReduce jobs finished in it, each line of its counters
     * following, where the node runs YARN; the NameNode's FSNamesystem where it runs HDFS. The REST APIs' bounds,
     * {@code startedTimeEnd} and {@code finishedTimeEnd}, are taken as inclusive, so each window ends a millisecond
     * before the next begins. Job counters it could not read, as one fails or the read has taken
     * {@value #JOB_COUNTERS_UNTIL_SECONDS} seconds, it says it missed ({@code missed=counters}) and reads no more; and
     * where not {@code jobCounters} it reads neither the jobs nor their counters, and says it missed those.
     */
    static String onClusterMetricsCommand(Instant from, Instant to, boolean jobCounters) {
        long begin = from.toEpochMilli();
        long end = to.toEpochMilli() - 1;
        String started = "startedTimeBegin=" + begin + "&startedTimeEnd=" + end;
        String finished = "finishedTimeBegin=" + begin + "&finishedTimeEnd=" + end;
        String applications = "; submitted=$(" + WEB_READ + "\"" + RESOURCE_MANAGER_APPS + "&" + started
                + "\") || exit 4; ended=$(" + WEB_READ + "\"" + RESOURCE_MANAGER_APPS + "&" + finished
                + "\") || exit 4";
        if (!jobCounters) {
            return String.join("; ", primaryReads(applications), printLine("yarn", "yarn"),
                    printLine("submitted", "submitted"), printLine("ended", "ended"), printLine("hdfs", "hdfs"),
                    "printf 'missed=counters\\n'");
        }
        return String.join("; ",
                primaryReads(applications + "; jobs=$(" + WEB_READ + "\"" + JOB_HISTORY_JOBS + "?" + finished
                        + "\") || exit 4"),
                printLine("yarn", "yarn"), printLine("submitted", "submitted"), printLine("ended", "ended"),
                printLine("jobs", "jobs"), printLine("hdfs", "hdfs"),
                "for job in $(printf %s \"$jobs\" | grep -o '\"id\" *: *\"job_[0-9_]*\"' | grep -o 'job_[0-9_]*'); do "
                        + "if [ \"$SECONDS\" -ge " + JOB_COUNTERS_UNTIL_SECONDS + " ] || ! counters=$(" + WEB_READ
                        + "\""
                        + JOB_HISTORY_JOBS + "/$job/counters\"); then printf 'missed=counters\\n'; break; fi; "
                        + printLine("counters", "counters") + "; done");
    }

    /**
     * What {@link #onClusterMetricsCommand} printed, each part as its REST API gives it, where it printed it: the
     * ResourceManager's {@code clusterMetrics}, the applications submitted and ended, the counters of each MapReduce
     * job ({@code jobCounters}), null where it missed some, and the NameNode's FSNamesystem bean. One that cannot be
     * read throws.
     */
    static OnClusterMetrics readOnClusterMetrics(String printed) {
        Map<String, List<String>> parts = printedParts(printed);
        JsonNode yarn = null;
        List<JsonNode> submitted = List.of();
        List<JsonNode> ended = List.of();
        List<JsonNode> jobCounters = List.of();
        if (parts.containsKey("yarn")) {
            yarn = readPart(parts, "yarn").path("clusterMetrics");
            if (!yarn.isObject()) {
                throw new IllegalStateException("No cluster metrics from the ResourceManager: "
                        + parts.get("yarn").get(0));
            }
            submitted = applications(parts, "submitted");
            ended = applications(parts, "ended");
            List<JsonNode> counters = new ArrayList<>();
            for (String line : parts.getOrDefault("counters", List.of())) {
                JsonNode jobCounter = EmrService.SNAPSHOT_MAPPER.readTree(line).path("jobCounters");
                if (!jobCounter.isObject()) {
                    throw new IllegalStateException("No job counters from the JobHistory server: " + line);
                }
                counters.add(jobCounter);
            }
            jobCounters = parts.containsKey("missed") ? null : List.copyOf(counters);
        }
        JsonNode hdfs = parts.containsKey("hdfs") ? fsNamesystem(parts.get("hdfs").get(0)) : null;
        return new OnClusterMetrics(yarn, submitted, ended, jobCounters, hdfs);
    }

    // The applications a part lists, {"apps":{"app":[...]}}, none where it lists none ({"apps":{}}).
    private static List<JsonNode> applications(Map<String, List<String>> parts, String key) {
        if (!parts.containsKey(key)) {
            return List.of();
        }
        JsonNode apps = readPart(parts, key).path("apps");
        if (!apps.isObject()) {
            throw new IllegalStateException("No applications from the ResourceManager: " + parts.get(key).get(0));
        }
        List<JsonNode> listed = new ArrayList<>();
        apps.path("app").forEach(listed::add);
        return List.copyOf(listed);
    }

    private static JsonNode readPart(Map<String, List<String>> parts, String key) {
        return EmrService.SNAPSHOT_MAPPER.readTree(parts.get(key).get(0));
    }

    // The NameNode's FSNamesystem bean, the first of the beans its JMX gives.
    private static JsonNode fsNamesystem(String printed) {
        JsonNode bean = EmrService.SNAPSHOT_MAPPER.readTree(printed).path("beans").path(0);
        if (!bean.isObject()) {
            throw new IllegalStateException("No FSNamesystem from the NameNode: " + printed);
        }
        return bean;
    }

    // The lines key=value a command on the primary node printed, by key, in order, a line with no value left out.
    private static Map<String, List<String>> printedParts(String printed) {
        Map<String, List<String>> parts = new LinkedHashMap<>();
        for (String line : printed == null ? new String[0] : printed.split("\n")) {
            int at = line.indexOf('=');
            if (at > 0 && !line.substring(at + 1).isBlank()) {
                parts.computeIfAbsent(line.substring(0, at), key -> new ArrayList<>())
                        .add(line.substring(at + 1).trim());
            }
        }
        return parts;
    }

    // Whether the container is running: not where Docker says it is not, and not known where Docker cannot tell.
    private boolean running(String name, String clusterId) {
        ContainerLiveness liveness = lifecycleManager.probeContainer(name);
        if (liveness == ContainerLiveness.UNKNOWN) {
            throw new IllegalStateException("Docker could not tell whether the primary node of EMR cluster "
                    + clusterId + " runs");
        }
        return liveness == ContainerLiveness.RUNNING;
    }

    /** What YARN has of the cluster and asks of it, from {@link #YARN_DEMAND}'s output; none without YARN. */
    static YarnDemand readYarnDemand(String printed) {
        List<String> yarn = printedParts(printed).get("yarn");
        if (yarn == null) {
            return YarnDemand.NONE;
        }
        JsonNode metrics = clusterMetrics(yarn.get(yarn.size() - 1));
        return new YarnDemand(JsonNodes.asInt(metrics.path("appsPending"), 0),
                JsonNodes.asInt(metrics.path("appsRunning"), 0), JsonNodes.asInt(metrics.path("containersPending"), 0),
                JsonNodes.asLong(metrics.path("pendingMB"), 0L), JsonNodes.asLong(metrics.path("totalMB"), 0L),
                JsonNodes.asInt(metrics.path("activeNodes"), 0));
    }

    // The ResourceManager's cluster metrics, from what its REST API printed; it throws where they are not there.
    private static JsonNode clusterMetrics(String printed) {
        JsonNode metrics = EmrService.SNAPSHOT_MAPPER.readTree(printed).path("clusterMetrics");
        if (!metrics.isObject()) {
            throw new IllegalStateException("No cluster metrics from the ResourceManager: " + printed);
        }
        return metrics;
    }

    /**
     * What {@link #ON_CLUSTER_WORK} printed: the YARN applications pending or running, the share of HDFS's capacity in
     * use, and how long ago isbusy was touched by the node's own clock; a part not printed counts as none, and one
     * that cannot be read throws.
     */
    static OnClusterWork readOnClusterWork(String printed) {
        Map<String, String> parts = new LinkedHashMap<>();
        printedParts(printed).forEach((key, values) -> parts.put(key, values.get(values.size() - 1)));
        int applications = 0;
        double hdfsUsed = 0;
        Duration isBusyAge = null;
        if (parts.containsKey("yarn")) {
            JsonNode metrics = clusterMetrics(parts.get("yarn"));
            applications = JsonNodes.asInt(metrics.path("appsPending"), 0)
                    + JsonNodes.asInt(metrics.path("appsRunning"), 0);
        }
        if (parts.containsKey("hdfs")) {
            JsonNode state = fsNamesystem(parts.get("hdfs"));
            long total = JsonNodes.asLong(state.path("CapacityTotal"), 0L);
            hdfsUsed = total > 0 ? (double) JsonNodes.asLong(state.path("CapacityUsed"), 0L) / total : 0;
        }
        if (parts.containsKey("isbusy")) {
            long age = Long.parseLong(parts.get("now")) - Long.parseLong(parts.get("isbusy"));
            isBusyAge = Duration.ofSeconds(Math.max(0, age));
        }
        return new OnClusterWork(applications, hdfsUsed, isBusyAge);
    }

    /**
     * Where Floci reaches the cluster's query engine on {@code port}, once it has answered queries and while it runs:
     * at the port its primary node's container publishes for it, as for the node's web interfaces
     * ({@link #webInterface}).
     */
    @Override
    public Optional<ContainerLifecycleManager.EndpointInfo> queryEngineInterface(String clusterId, int port) {
        EngineCluster run = engineClusters.get(clusterId);
        if (run == null) {
            return Optional.empty();
        }
        String name = engineName(clusterId, run.queryEngine().engine());
        try {
            if (!readyEngines.contains(name) || lifecycleManager.probeContainer(name) != ContainerLiveness.RUNNING) {
                return Optional.empty();
            }
        } catch (RuntimeException e) {
            // Docker did not answer: as for a node not running, the client is told to try again.
            LOG.debugv(e, "The query engine of EMR cluster {0} could not be looked at: {1}", clusterId,
                    e.getMessage());
            return Optional.empty();
        }
        return webInterface(clusterId, port);
    }

    /**
     * Where Floci reaches the cluster's server {@code kind} on {@code port}, while the container this process started
     * for it runs: at the port its primary node's container publishes for it, as for the node's web interfaces ({@link
     * #webInterface}).
     */
    @Override
    public Optional<ContainerLifecycleManager.EndpointInfo> sidecarInterface(String clusterId, EmrSidecar kind,
                                                                            int port) {
        String name = sidecarName(clusterId, kind);
        try {
            if (!runningSidecars.containsKey(name)
                    || lifecycleManager.probeContainer(name) != ContainerLiveness.RUNNING) {
                return Optional.empty();
            }
        } catch (RuntimeException e) {
            // Docker did not answer: as for a node not running, the client is told to try again.
            LOG.debugv(e, "The {0} of EMR cluster {1} could not be looked at: {2}", kind.application(), clusterId,
                    e.getMessage());
            return Optional.empty();
        }
        return webInterface(clusterId, port);
    }

    @Override
    public boolean keepHistory(String clusterId) {
        try {
            if (!historyKept(clusterId)) {
                return true;
            }
            if (lifecycleManager.probeContainer(hdfsName(clusterId)) != ContainerLiveness.RUNNING) {
                // Its HDFS, which holds them, is read only through its NameNode.
                LOG.warnv("The Spark event logs of EMR cluster {0} since its primary node last stopped are not kept, as"
                        + " the node is not running", clusterId);
                return true;
            }
            return copyEventLogs(hdfsName(clusterId));
        } catch (RuntimeException e) {
            // Docker did not answer, so its storage stays for a later try.
            LOG.warnv(e, "Could not keep the Spark event logs of EMR cluster {0}: {1}", clusterId, e.getMessage());
            return false;
        }
    }

    // Copies a running primary node's Spark event logs into its kept history, where it has one (KEEP_EVENT_LOGS): as
    // its cluster's storage goes, and before a teardown or a sweep at start removes the node, which neither can put
    // off; whether they were kept.
    private boolean copyEventLogs(String name) {
        try {
            ContainerExec.Result copied = ContainerExec.run(lifecycleManager.getDockerClient(), name,
                    new String[]{"setpriv", "--reuid=hadoop", "--regid=hadoop", "--clear-groups", "bash", "-c",
                            KEEP_EVENT_LOGS}, HISTORY_COPY_SECONDS);
            if (copied.exitCode() != 0) {
                LOG.warnv("Could not keep the Spark event logs of {0}: {1}", name, copied.stderr());
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not keep the Spark event logs of {0}: {1}", name, e.getMessage());
            return false;
        }
    }

    // Whether the cluster's kept history's volume is there; a failure to tell is thrown, rather than taken for none.
    @Override
    public boolean historyKept(String clusterId) {
        try {
            lifecycleManager.getDockerClient().inspectVolumeCmd(historyName(clusterId)).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    /**
     * Where Floci reaches a port of the container serving a cluster's kept history, once it is ready: on the host's
     * loopback interface, where it is published, or, Floci in a container, on the history's own network, which Floci's
     * container joins, so no step's container reaches it. One not running is started on a thread of its own, as its
     * image may need making first.
     */
    @Override
    public Optional<ContainerLifecycleManager.EndpointInfo> historyInterface(String clusterId, String accountId,
                                                                             String region, Supplier<String> image,
                                                                             Consumer<String> released,
                                                                             String primaryHost, Yarn yarn,
                                                                             int port) {
        String name = historyUiName(clusterId);
        try {
            ContainerLiveness liveness = lifecycleManager.probeContainer(name);
            if (liveness == ContainerLiveness.RUNNING) {
                if (ContainerExec.run(lifecycleManager.getDockerClient(), name,
                        new String[]{"test", "-f", HISTORY_READY}, 10).exitCode() != 0) {
                    return Optional.empty();
                }
                String network = historyName(clusterId);
                if (currentContainer.resolveContainerId().isPresent() && !attachFloci(network)) {
                    return Optional.empty();
                }
                return Optional.of(lifecycleManager.resolveEndpoint(name, port, network));
            }
            if (liveness == ContainerLiveness.NOT_RUNNING && historyStarts.add(clusterId)) {
                long teardown = teardowns.get();
                decommissions.execute(() -> {
                    try {
                        startHistory(clusterId, accountId, region, image, released, primaryHost, yarn, teardown);
                    } catch (RuntimeException e) {
                        LOG.warnv(e, "Could not start the history of EMR cluster {0}: {1}", clusterId,
                                e.getMessage());
                    } finally {
                        historyStarts.remove(clusterId);
                    }
                });
            }
        } catch (RuntimeException e) {
            LOG.debugv(e, "The history of EMR cluster {0} is not reachable: {1}", clusterId, e.getMessage());
        }
        return Optional.empty();
    }

    // The container serving a cluster's kept history, on a network of its own, its ports published as the primary
    // node's were, made from the image the cluster ran; none once a teardown has run since it was asked for, or the
    // history has gone, whose volume the container would make again, empty.
    private void startHistory(String clusterId, String accountId, String region, Supplier<String> image,
                              Consumer<String> released, String primaryHost, Yarn yarn, long teardown) {
        String imageId = image.get();
        try {
            if (teardowns.get() != teardown || !historyKept(clusterId)) {
                return;
            }
            String name = historyUiName(clusterId);
            String network = historyName(clusterId);
            lifecycleManager.removeIfExistsStrict(name);
            lifecycleManager.ensureNetwork(network, labels(clusterId, accountId, region, HISTORY_COMPONENT));
            // Known before it starts, so a teardown while it starts removes it.
            historyContainers.add(name);
            ContainerBuilder.Builder spec = containerBuilder.newContainer(imageId)
                    .withName(name)
                    .withUser("root")
                    .withEntrypoint(List.of("/bin/bash", "-c", HISTORY_SCRIPT))
                    .withEnv("FLOCI_HDFS_HOST", primaryHost)
                    .withEnv("HADOOP_LOG_DIR", "/tmp/floci-history-logs")
                    .withNamedVolume(historyName(clusterId), HISTORY_PATH)
                    .withDockerNetwork(Optional.of(network))
                    .withLogRotation()
                    .withLabels(labels(clusterId, accountId, region, HISTORY_COMPONENT));
            if (yarn.sparkHistory()) {
                spec.withEnv(SPARK_HISTORY_VARIABLE, "1")
                        .withLoopbackPortBinding(EmrServerlessSparkRunner.SPARK_HISTORY_WEB_PORT, 0);
            }
            if (yarn.timelineServer()) {
                spec.withEnv(TIMELINE_VARIABLE, "1").withLoopbackPortBinding(TIMELINE_WEB_PORT, 0);
            }
            if (yarn.tezUi()) {
                spec.withEnv(TEZ_UI_VARIABLE, "1").withLoopbackPortBinding(TEZ_UI_PORT, 0);
            }
            if (yarn.hadoopFolder() != null) {
                spec.withEnv(HADOOP_FOLDER_VARIABLE, yarn.hadoopFolder());
            }
            lifecycleManager.createAndStart(spec.build());
            if (teardowns.get() != teardown) {
                // A teardown ran while it started, and may have missed it.
                lifecycleManager.removeIfExistsStrict(name);
                historyContainers.remove(name);
                return;
            }
            LOG.infov("Started the history of EMR cluster {0}", clusterId);
        } finally {
            released.accept(imageId);
        }
    }

    @Override
    public void stopHistory(String clusterId) {
        try {
            lifecycleManager.removeIfExistsStrict(historyUiName(clusterId));
            historyContainers.remove(historyUiName(clusterId));
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not stop the history of EMR cluster {0}: {1}", clusterId, e.getMessage());
        }
    }

    /** Removes the kept histories of the clusters not in {@code kept}, their containers first, as each holds one. */
    @Override
    public void removeHistoriesBut(Set<String> kept) {
        removeHistoryContainers(kept);
        try {
            ListVolumesResponse response = lifecycleManager.getDockerClient().listVolumesCmd()
                    .withFilter("label", historyLabels()).exec();
            List<InspectVolumeResponse> volumes = response != null && response.getVolumes() != null
                    ? response.getVolumes() : List.of();
            for (InspectVolumeResponse volume : volumes) {
                Map<String, String> labels = volume.getLabels() != null ? volume.getLabels() : Map.of();
                if (goes(labels, kept)) {
                    lifecycleManager.removeVolume(volume.getName());
                    // Its network, named as it is, with Floci's container off it first.
                    detachFloci(volume.getName());
                    lifecycleManager.removeNetwork(volume.getName());
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the kept histories of EMR clusters: {0}", e.getMessage());
        }
    }

    // Removes the containers serving the kept histories of the clusters not in kept; those of the clusters kept, which
    // an earlier process may have left, are known from now, so a reset or a shutdown removes them.
    private void removeHistoryContainers(Set<String> kept) {
        try {
            for (Container container : lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                    .withLabelFilter(historyLabels()).exec()) {
                Map<String, String> labels = container.getLabels() != null ? container.getLabels() : Map.of();
                String clusterId = labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL);
                if (!kept.contains(clusterId)) {
                    lifecycleManager.removeIfExistsStrict(container.getId());
                } else {
                    historyContainers.add(historyUiName(clusterId));
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the containers of EMR clusters'' kept histories: {0}", e.getMessage());
        }
    }

    private List<String> historyLabels() {
        return List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + HISTORY_COMPONENT,
                ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config));
    }

    // Whether the container became ready by the deadline, false when it stopped first, or the step did, or a teardown
    // has run since it asked; a failure to become ready in time is thrown.
    private boolean awaitReady(String clusterId, String containerId, long deadline, long teardown,
                               BooleanSupplier stopped) {
        while (teardowns.get() == teardown && !stopped.getAsBoolean()) {
            // Docker refuses an exec into a container that has stopped, so that is looked at first.
            if (lifecycleManager.probeContainer(containerId) == ContainerLiveness.NOT_RUNNING) {
                return false;
            }
            long exitCode;
            try {
                exitCode = ContainerExec.run(lifecycleManager.getDockerClient(), containerId,
                        new String[]{"test", "-f", HDFS_READY}, 10).exitCode();
            } catch (RuntimeException e) {
                // It may have stopped after it was looked at, which makes Docker refuse the exec.
                if (lifecycleManager.probeContainer(containerId) == ContainerLiveness.NOT_RUNNING) {
                    return false;
                }
                throw e;
            }
            if (exitCode == 0) {
                return true;
            }
            if (nanoTime.getAsLong() >= deadline) {
                logNodeOutput(clusterId, containerId);
                throw new IllegalStateException("The HDFS of EMR cluster " + clusterId + " did not start within "
                        + hdfsStartTimeout.toSeconds() + " seconds");
            }
            try {
                sleeper.sleep(HDFS_POLL_INTERVAL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Stopped waiting for the HDFS of EMR cluster " + clusterId, e);
            }
        }
        return false;
    }

    // What a node that did not become ready last wrote, in Floci's log, as the container goes with its cluster.
    private void logNodeOutput(String clusterId, String containerId) {
        LOG.warnv("A node of EMR cluster {0}, {1}, did not become ready. It last wrote:\n{2}", clusterId, containerId,
                lifecycleManager.lastLogLines(containerId, NODE_LOG_LINES, NODE_LOG_READ));
    }

    // A teardown since the step asked for its cluster's HDFS stops the step as it would its driver, and the container
    // goes, one the step started after the teardown looked too; a step past starting otherwise, by a cancel, its
    // cluster's end or a teardown that has not reached the HDFS yet, stops and leaves it to the cluster's other steps.
    private void stopIfStopped(String clusterId, long teardown, BooleanSupplier stopped) {
        if (teardowns.get() != teardown) {
            // The servers beside it and its query engine first, which share the HDFS container's network.
            removeSidecarsKnown(sidecars(clusterId));
            removeEnginesKnown(clusterId, engineClusters.get(clusterId));
            removeKnown(hdfsName(clusterId));
            throw new ClusterStorage.Stopped("Floci stopped the HDFS of EMR cluster " + clusterId);
        }
        if (stopped.getAsBoolean()) {
            throw new ClusterStorage.Stopped("A step of EMR cluster " + clusterId + " stopped while its HDFS started");
        }
    }

    // The name of a cluster's core or task node's container, and of the volume its data is in.
    private String nodeName(String clusterId, Node node) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-node-" + node.id());
    }

    // The name of a cluster's HDFS container, of the volume its data is in, and of the Docker network it is on.
    private String hdfsName(String clusterId) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-hdfs");
    }

    // A cluster's kept history's volume, and the container serving it.
    private String historyName(String clusterId) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-history");
    }

    private String historyUiName(String clusterId) {
        return ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-history-ui");
    }

    private Map<String, String> labels(String clusterId, String accountId, String region, String component) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(SERVICE,
                clusterId, accountId, region));
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, component);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        return labels;
    }

    @Override
    public boolean remove(String clusterId) {
        // Its HDFS goes first, as its container holds the volume of its data and its network, and its lock with it, so
        // the clusters that have ended leave none behind.
        starting.remove(clusterId);
        subnets.remove(clusterId);
        nodeRequests.remove(clusterId);
        primaryStores.remove(clusterId);
        draining.remove(clusterId);
        departed.remove(clusterId);
        EngineCluster run = engineClusters.remove(clusterId);
        // Its query engine's workers first, which share their nodes' networks or are on the cluster's, those this
        // process knows even where Docker lists no node, then any that goes with its node.
        boolean nodesGone = true;
        for (String name : List.copyOf(runningEngines)) {
            if (workerOf(clusterId, name)) {
                nodesGone &= removeEngineKnown(name);
            }
        }
        try {
            for (String node : nodeContainers(clusterId).keySet()) {
                nodesGone &= removeNode(node, true);
            }
            // A node's data whose container a shutdown removed, which no list of containers finds.
            for (String volume : nodeVolumes(clusterId).keySet()) {
                nodesGone &= lifecycleManager.removeVolume(volume);
            }
        } catch (RuntimeException e) {
            // The rest is removed all the same, and the cluster's storage is asked for again.
            LOG.warnv(e, "Could not find the nodes of EMR cluster {0} to remove: {1}", clusterId, e.getMessage());
            nodesGone = false;
        }
        // The servers beside it and its query engine before its primary node, whose network they share.
        unmade.removeAll(sidecars(clusterId).keySet());
        boolean sidecarsGone = removeSidecarsKnown(sidecars(clusterId));
        boolean engineGone = removeEnginesKnown(clusterId, run);
        boolean containerGone = engineGone && sidecarsGone && removeKnown(hdfsName(clusterId));
        // Its relay goes, trusted no more, and every address given on its network with it, as does the session its
        // YARN applications reached S3 with, which went with its nodes.
        boolean relayGone = relays == null || relays.stop(clusterId);
        releaseInstanceSession(clusterId);
        identities.remove(clusterId);
        String nodes = ContainerStorageHelper.dockerName(config, SERVICE + "-" + clusterId + "-node-");
        nodeAddresses.keySet().removeIf(name -> name.equals(hdfsName(clusterId)) || name.startsWith(nodes));
        SparkJobRunner.Storage storage = volumes(clusterId);
        // Each is tried, so one Docker refused does not keep the others.
        boolean networkGone = lifecycleManager.removeNetwork(hdfsName(clusterId));
        boolean homeGone = lifecycleManager.removeVolume(storage.home());
        boolean mntGone = lifecycleManager.removeVolume(storage.mnt());
        boolean metricsGone = lifecycleManager.removeVolume(storage.metricsCollector());
        boolean sidecarDataGone = true;
        for (EmrSidecar kind : EmrSidecar.all()) {
            sidecarDataGone &= lifecycleManager.removeVolume(sidecarDataName(clusterId, kind));
        }
        return lifecycleManager.removeVolume(hdfsName(clusterId)) && mntGone && homeGone && metricsGone && networkGone
                && containerGone && engineGone && sidecarsGone && sidecarDataGone && nodesGone && relayGone;
    }

    /**
     * Removes the HDFS containers this process has started or found running, so a reset or a shutdown leaves none
     * running; a cluster's next step starts its HDFS again, on the data its volume keeps. A step waiting for one
     * stops, as its driver would, and removes one it started since. This runs after the teardowns of the drivers,
     * which use the HDFS, so theirs stop first.
     */
    @Override
    public void stopManagedContainers() {
        teardowns.incrementAndGet();
        // The YARN applications that held them go with the nodes.
        for (String clusterId : List.copyOf(instanceSessions.keySet())) {
            releaseInstanceSession(clusterId);
        }
        nodeRequests.clear();
        primaryStores.clear();
        draining.clear();
        departed.clear();
        engineClusters.clear();
        unmade.clear();
        // Each node with its query engine's worker, which shares its network.
        for (String name : List.copyOf(runningNodes)) {
            removeNode(name, false);
        }
        for (String name : List.copyOf(runningEngines)) {
            removeEngineKnown(name);
        }
        removeSidecarsKnown(Map.copyOf(runningSidecars));
        for (String name : List.copyOf(running)) {
            // What its history interfaces show goes into its kept history first, as nothing reads its HDFS after.
            if (lifecycleManager.probeContainer(name) == ContainerLiveness.RUNNING) {
                copyEventLogs(name);
            }
            removeKnown(name);
        }
        // The containers serving kept histories, which a later link starts again; the histories stay.
        for (String name : List.copyOf(historyContainers)) {
            try {
                lifecycleManager.removeIfExistsStrict(name);
                historyContainers.remove(name);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not remove the history container {0}: {1}", name, e.getMessage());
            }
        }
    }

    // Removes an HDFS container, forgetting it only once Docker says it is gone and Floci's container has left its
    // network: one Docker keeps, or keeps Floci's container on the network of, stays known, so the next reset or
    // shutdown tries again. Its metastore's session goes with it. Whether both are done.
    private boolean removeKnown(String name) {
        try {
            lifecycleManager.removeIfExistsStrict(name);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the HDFS container {0}: {1}", name, e.getMessage());
            return false;
        }
        releaseNodeAddress(name);
        releaseSession(name);
        if (!detachFloci(name)) {
            return false;
        }
        running.remove(name);
        archivedLogs.remove(name);
        return true;
    }

    @Override
    public int teardownOrder() {
        return 1;
    }

    // Removes each container of component an earlier process left with removal, which logs a removal Docker refuses:
    // what names them, as "Trino". Docker refusing the list is logged too.
    private void removeLeft(String component, Predicate<String> removal, String what) {
        try {
            for (Container container : lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                    .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, component,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .exec()) {
                removal.test(container.getNames()[0].substring(1));
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the {0} an earlier Floci left: {1}", what, e.getMessage());
        }
    }

    @Override
    public void removeAllBut(Set<String> kept) {
        // Each sweep on its own, so Docker refusing one list does not keep the others from going. The query engine an
        // earlier process left goes whatever its cluster, as its session went with that process: its cluster's next
        // step starts another. It goes first, as it shares its primary node's network.
        for (EmrQueryEngine engine : EmrQueryEngine.all()) {
            // Known first, so one Docker refuses to remove is tried again at the next reset or shutdown, none
            // serving a step without a session of this process's.
            removeLeft(engine.component(), name -> {
                runningEngines.add(name);
                return removeEngineKnown(name);
            }, engine.application());
        }
        // The servers beside primary nodes too, whatever their cluster, not known as ones this process started, which
        // their hosts would reach: one Docker refuses to remove goes when its cluster does, when its primary node
        // starts again, or at the next start.
        for (EmrSidecar kind : EmrSidecar.all()) {
            removeLeft(kind.component(), name -> removeSidecarKnown(name, kind), kind.application());
        }
        try {
            for (Container container : lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                    .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, NODE_COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .exec()) {
                Map<String, String> labels = container.getLabels() != null ? container.getLabels() : Map.of();
                String name = container.getNames()[0].substring(1);
                boolean ended = goes(labels, kept);
                if (ended || isIn(kept, labels)) {
                    runningNodes.add(name);
                }
                if (ended) {
                    removeNode(name, false);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the nodes of EMR clusters that have ended: {0}", e.getMessage());
        }
        try {
            for (Container container : lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                    .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, HDFS_COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .exec()) {
                Map<String, String> labels = container.getLabels() != null ? container.getLabels() : Map.of();
                String clusterId = labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL);
                if (goes(labels, kept)) {
                    // Known first, so one Docker refuses to remove stays for the next reset or shutdown to remove.
                    String name = clusterId != null ? hdfsName(clusterId) : container.getId();
                    running.add(name);
                    if ("running".equals(container.getState())) {
                        copyEventLogs(name);
                    }
                    removeKnown(name);
                } else if (isIn(kept, labels)) {
                    // A cluster still up keeps the HDFS an earlier process left, which a reset or a shutdown removes.
                    running.add(hdfsName(clusterId));
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the HDFS of EMR clusters that have ended: {0}", e.getMessage());
        }
        // The instance metadata relays an earlier process left, whose networks they would keep: the next bootstrap or
        // step of a cluster still up starts another.
        try {
            for (Container container : lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                    .withLabelFilter(Map.of(ContainerStorageHelper.COMPONENT_LABEL, EmrMetadataRelays.COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                    .exec()) {
                Map<String, String> labels = container.getLabels() != null ? container.getLabels() : Map.of();
                if (EmrMetadataRelays.COMPONENT.equals(labels.get(ContainerStorageHelper.COMPONENT_LABEL))) {
                    lifecycleManager.stopAndRemove(container.getId(), null, 0);
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the instance metadata relays an earlier Floci left: {0}", e.getMessage());
        }
        try {
            for (Network network : lifecycleManager.getDockerClient().listNetworksCmd()
                    .withFilter("label", List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + HDFS_COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config)))
                    .exec()) {
                Map<String, String> labels = network.getLabels() != null ? network.getLabels() : Map.of();
                if (goes(labels, kept)) {
                    detachFloci(network.getName());
                    lifecycleManager.removeNetwork(network.getName());
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the HDFS networks of EMR clusters that have ended: {0}", e.getMessage());
        }
        try {
            ListVolumesResponse response = lifecycleManager.getDockerClient().listVolumesCmd()
                    .withFilter("label", List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + COMPONENT,
                            ContainerStorageHelper.OWNER_LABEL + "=" + ContainerStorageHelper.ownerIdentity(config)))
                    .exec();
            List<InspectVolumeResponse> volumes = response != null && response.getVolumes() != null
                    ? response.getVolumes() : List.of();
            for (InspectVolumeResponse volume : volumes) {
                Map<String, String> labels = volume.getLabels() != null ? volume.getLabels() : Map.of();
                if (goes(labels, kept)) {
                    lifecycleManager.removeVolume(volume.getName());
                }
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not remove the storage of EMR clusters that have ended: {0}", e.getMessage());
        }
    }

    // Whether what carries labels goes in a sweep that leaves the clusters in kept.
    private boolean goes(Map<String, String> labels, Set<String> kept) {
        return !isIn(kept, labels) && !StateDirectoryId.keptByAnotherState(config, labels);
    }

    // An immutable set refuses a null lookup, which would end the sweep at an object without the label.
    private static boolean isIn(Set<String> kept, Map<String, String> labels) {
        String clusterId = labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL);
        return clusterId != null && kept.contains(clusterId);
    }
}
