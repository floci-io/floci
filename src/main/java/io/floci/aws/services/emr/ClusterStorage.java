package io.floci.aws.services.emr;

import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.emrserverless.SparkJobRunner;
import io.floci.aws.services.iam.model.SessionCreds;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A cluster's storage in the EMR {@code docker} runner mode: the disks of its primary node, which every one of
 * its steps' containers mounts, so what a step leaves in {@code /home/hadoop}, or in HDFS, is there for the
 * next, until the cluster ends ("HDFS is ephemeral storage that is reclaimed when you terminate a cluster").
 * {@link EmrClusterStorage} is the Docker implementation, and a test supplies its own.
 */
public interface ClusterStorage {

    /** The name {@link #identify} knows a cluster's primary node by: the first instance of its group numbered 0. */
    String PRIMARY_NODE = "0-1";

    /** The volumes holding {@code clusterId}'s storage, whether or not they are there yet. */
    SparkJobRunner.Storage volumes(String clusterId);

    /** Makes the volumes of {@code clusterId}'s storage, in its account and Region, when they are not there. */
    void create(String clusterId, String accountId, String region);

    /**
     * Whether a cluster's primary node runs on a Docker network of the cluster's own with its steps on
     * {@code dockerNetwork}: not on one with no network, nor in a namespace the steps share, where a service on it
     * would serve every interface of the namespace.
     */
    boolean ownNetwork(String dockerNetwork);

    /**
     * Whether a cluster whose steps run on {@code dockerNetwork} has an instance metadata relay on a network of its
     * own, which {@link #metadataNetwork} makes.
     */
    default boolean metadataServed(String dockerNetwork) {
        return false;
    }

    /**
     * Cluster {@code clusterId}'s network, its own, made when missing, with its instance metadata relay running there
     * in {@code relayImage}, which the cluster's containers join to read their nodes' metadata at 169.254.169.254; null
     * where its steps share a namespace or have no network, or no relay serves the metadata.
     */
    default String metadataNetwork(String clusterId, String accountId, String region, String relayImage,
                                   String dockerNetwork) {
        return null;
    }

    /**
     * A link-local address on cluster {@code clusterId}'s network, which {@link #metadataNetwork} made, for a container
     * that is {@code instance}, whose metadata its relay answers until the address is released; null where none is.
     */
    default String metadataAddress(String clusterId, Instance instance) {
        return null;
    }

    /** The container given {@code address} has gone, and its metadata with it. */
    default void releaseMetadataAddress(String address) {
    }

    /**
     * How cluster {@code clusterId}'s nodes are known as EC2 instances, by node name: {@link #PRIMARY_NODE} its primary
     * node, {@code <group>-<n>} each core or task node, as {@link Node#id} has it; each node's container started
     * from then on is given its metadata.
     */
    default void identify(String clusterId, Function<String, Instance> nodes) {
    }

    /**
     * Starts {@code clusterId}'s HDFS, a NameNode and a DataNode keeping their data in a volume of their own, and,
     * unless {@code hiveMetastore} is null, Hive's metastore service, and unless {@code yarn} is null, YARN, in a
     * container of {@code image} on a Docker network of the cluster's own, or on the host's when its steps run there,
     * unless it is running, and returns the cluster's storage with them: its primary node's {@code host} name, which a
     * step's container resolves to the address given, on the network given, the metastore's URI, and YARN's
     * ResourceManager with the address Floci has on that network, the metastore and YARN only on a network of the
     * cluster's own, where its query engine's coordinator runs too, in a container of its own on the primary node's
     * network, when {@code hiveMetastore} asks for it, and its workers ({@link QueryEngine}). Its core and task nodes,
     * {@code yarn}'s, run in containers of their own on that network, and {@code yarn} is read as they start, so a
     * resize since the step was queued counts, as the engine's own nodes are. A failure to start them is thrown, and
     * {@link Stopped} once {@code stopped} says the step is past starting, or a teardown has stopped the HDFS.
     */
    SparkJobRunner.Storage hdfs(String clusterId, String accountId, String region, String host, String image,
                                String dockerNetwork, HiveMetastore hiveMetastore, Supplier<Yarn> yarn,
                                BooleanSupplier stopped);

    /**
     * Brings {@code clusterId}'s core and task nodes to what {@code yarn} says at that moment, when a step has started
     * them: a node that is new starts, and one that is no longer wanted is decommissioned and then goes, while the rest
     * carry on. Clusters no step has started yet get theirs when one does. Whether the nodes are as {@code yarn} says:
     * false where bringing them to it failed, so it is tried again, and true too where no step of this process has
     * started them, as after a restart, as there are none to bring.
     */
    boolean resize(String clusterId, Supplier<Yarn> yarn);

    /**
     * Waits until the core and task nodes of {@code clusterId} being decommissioned at the call have gone, those
     * {@link #resize} no longer wanted among them, or no longer will: a node a later resize wants again carries on, and
     * a teardown or the cluster's end stops them.
     */
    void awaitNodesGone(String clusterId);

    /**
     * Brings the query engine's workers of {@code clusterId}, a cluster whose engine has nodes of its own
     * ({@link QueryEngine#ownNodes}), to its core and task nodes as they are at that moment, when a step has started
     * its engine: a worker on a node that is new starts, and one on a node that is no longer wanted goes, while the
     * rest carry on. Clusters no step has started yet get theirs when one does. Whether its workers are as its nodes
     * are, as {@link #resize} answers.
     */
    default boolean resizeQueryEngine(String clusterId) {
        return true;
    }

    /**
     * Puts the logs of the YARN applications on {@code clusterId}'s nodes in {@code logFolder}, an S3 folder
     * ending in a slash, each container's files gzipped in {@code <application>/<container>/}, those already there
     * and unchanged left as they are. Logs that cannot be read or written leave the step as it ended, and are only
     * logged.
     */
    void archiveContainerLogs(String clusterId, String accountId, String region, String logFolder);

    /**
     * Hive's metastore service on a cluster's primary node, which reaches S3 as the cluster's EC2 instance profile's
     * {@code role} does, or as its account when that is null, with the cluster's {@code settings}, its {@code
     * core-site} and {@code hive-site} properties, after its own, and {@code queryEngine} beside it unless that is
     * null, as EMR installs {@code hcatalog-server} with Trino; with the cluster's HDFS unless {@code hdfs} is false,
     * as on a cluster with Trino alone from emr-7.14.0 ({@link EmrSparkSteps#trinoAlone}), whose primary node runs the
     * metastore without it. {@code tls}, where not null, are the certificates of the cluster's in-transit encryption
     * for a primary node that runs no YARN, as on that cluster, whose YARN would carry them otherwise ({@link
     * Yarn#tls}): EMR distributes them to every node, YARN or not.
     */
    record HiveMetastore(String role, Map<String, String> settings, QueryEngine queryEngine, boolean hdfs, Tls tls) {

        /** The metastore alone, beside the cluster's HDFS. */
        HiveMetastore(String role, Map<String, String> settings) {
            this(role, settings, null, true);
        }

        /** The metastore and {@code queryEngine}, beside the cluster's HDFS. */
        HiveMetastore(String role, Map<String, String> settings, QueryEngine queryEngine) {
            this(role, settings, queryEngine, true);
        }

        /** The metastore and {@code queryEngine}, with the cluster's HDFS unless {@code hdfs} is false. */
        HiveMetastore(String role, Map<String, String> settings, QueryEngine queryEngine, boolean hdfs) {
            this(role, settings, queryEngine, hdfs, null);
        }
    }

    /**
     * A query engine on a cluster, {@code engine}, Trino: its coordinator on the primary node, and its workers on the
     * core and task nodes, no more than {@code maxWorkers} of them, each container getting {@code workerMemoryMb}. The
     * {@code image} they run from, the memory the coordinator's container gets, the cluster's {@code
     * <engine>-connector-<catalog>} properties by catalog, which its catalogs get after Floci's (see {@link
     * EmrQueryEngine#catalogs}), whether the cluster's metastore serves TLS ({@code metastoreTls}), which those on it
     * reach it over, trusting the certificate chain of the cluster's certificates, whether its nodes serve HTTPS alone
     * and reach each other over it with the primary node's key stores ({@code serverTls}, {@link
     * EmrQueryEngine#tls}), its {@code <engine>-config} properties, which its {@code config.properties} gets after
     * Floci's (see {@link EmrQueryEngine#config}), its {@code <engine>-node} and {@code <engine>-log} properties, which
     * its {@code node.properties} and {@code log.properties} get after its image's own (see {@link
     * EmrQueryEngine#entrypoint}), the variables its {@code <engine>-env} exports, which its environment gets after
     * Floci's own, its {@code trino-exchange-manager} properties, null where it has none, which make its exchange
     * manager (see {@link EmrTrino#exchangeManager}), its {@code <engine>-password-authenticator} properties, which
     * make its password authenticator, and the image its bootstrap actions left, null where it has none, from which the
     * files those properties name are copied into the coordinator's container ({@link
     * EmrQueryEngine#authenticatorFiles}), as EMR's engine finds what they wrote on the primary node it runs on, and
     * into a worker's from its node's own, else that one. Every node reaches S3 and Glue as the metastore does. Its
     * workers run on {@code yarn}'s nodes, sharing each node's network, on a cluster that runs YARN, and on {@code
     * ownNodes}, its core and task nodes as they are when read, on one with Trino alone from emr-7.14.0, whose nodes
     * run no YARN or HDFS ({@link EmrSparkSteps#trinoAlone}): there a worker is all its node runs, in a container of
     * its own on the cluster's network at its node's host name. {@code ownNodes} is null on any other cluster.
     */
    record QueryEngine(EmrQueryEngine engine, String image, int memoryMb, Map<String, Map<String, String>> connectors,
                       boolean metastoreTls, boolean serverTls, Map<String, String> config, Map<String, String> node,
                       Map<String, String> log, Map<String, String> environment, Map<String, String> exchangeManager,
                       Map<String, String> passwordAuthenticator, String bootstrapImage, int maxWorkers,
                       int workerMemoryMb, Supplier<List<Node>> ownNodes) {

        /** The same, its catalogs on a metastore that serves no TLS, its nodes serving HTTP. */
        QueryEngine(EmrQueryEngine engine, String image, int memoryMb, Map<String, Map<String, String>> connectors,
                    Map<String, String> config, Map<String, String> node, Map<String, String> log,
                    Map<String, String> environment, Map<String, String> exchangeManager,
                    Map<String, String> passwordAuthenticator, String bootstrapImage, int maxWorkers,
                    int workerMemoryMb, Supplier<List<Node>> ownNodes) {
            this(engine, image, memoryMb, connectors, false, false, config, node, log, environment, exchangeManager,
                    passwordAuthenticator, bootstrapImage, maxWorkers, workerMemoryMb, ownNodes);
        }

        /**
         * The port its coordinator serves clients on, and its nodes each other ({@link EmrQueryEngine#port(Map,
         * boolean)}).
         */
        int port() {
            return EmrQueryEngine.port(config, serverTls);
        }

        /**
         * The nodes that run its workers: {@code yarn}'s, else its own, read now, else none
         * ({@link #workers(List, int)}).
         */
        List<Node> workers(Yarn yarn) {
            return workers(yarn != null ? yarn.nodes() : ownNodes != null ? ownNodes.get() : List.of(), maxWorkers);
        }

        /** The first {@code maxWorkers} of {@code nodes}, the core nodes first, as they come, each running a worker. */
        static List<Node> workers(List<Node> nodes, int maxWorkers) {
            return List.copyOf(nodes.subList(0, Math.max(0, Math.min(maxWorkers, nodes.size()))));
        }

        /** Whether {@code other} runs a node of the engine as this does: all of it but the nodes each reads. */
        boolean runsAs(QueryEngine other) {
            return other != null && withOwnNodes(null).equals(other.withOwnNodes(null));
        }

        private QueryEngine withOwnNodes(Supplier<List<Node>> nodes) {
            return new QueryEngine(engine, image, memoryMb, connectors, metastoreTls, serverTls, config, node, log,
                    environment, exchangeManager, passwordAuthenticator, bootstrapImage, maxWorkers, workerMemoryMb,
                    nodes);
        }
    }

    /**
     * YARN on a cluster: a ResourceManager on its primary node, and a NodeManager on each of its {@code nodes}, and on
     * the primary node too when it {@code primaryWorks}, each offering its containers {@code memoryMb} of memory and
     * {@code vcores} virtual cores, which run its steps' Spark executors; the folder of the nodes' image holding the
     * Hadoop their daemons run from, or null for the image's own; the copies of a block its HDFS keeps; the S3
     * folder its applications' logs go in, or null; whether its primary node runs a Spark History Server, as on a
     * cluster with Spark; whether it runs the YARN timeline server, as on a cluster with Hadoop, and the Tez UI, as on
     * one with Tez; the HBase its primary node runs, and its core nodes but one whose own differs ({@link
     * Node#hbase}), null for none; the Flink history server its primary node runs, as on a cluster with Floci's Flink,
     * null for none; the servers its primary node runs beside it, each in a container of its own, Hue and JupyterHub,
     * as on a cluster with Floci's; and the properties of Floci's own its daemons' {@code
     * core-site.xml} gets after {@code fs.defaultFS},
     * those letting a server of an application act for its users, as Oozie's, Hue's and HiveServer2's do ({@link
     * EmrOozie#PROXY_USER}, {@link EmrHue#PROXY_USER}, {@link EmrHiveServer2#PROXY_USER}); the properties its daemons'
     * {@code hdfs-site.xml} gets after Floci's own, those its security configuration gave it, and its daemons' {@code
     * mapred-site.xml} and {@code yarn-site.xml} the same; the certificates its nodes hold, which its daemons' {@code
     * ssl-server.xml} and {@code ssl-client.xml} name, null for none; and the ports of the servers of its applications
     * that run on its primary node, in the node's network namespace ({@link SparkJobRunner.Job#primaryNode}), Livy's,
     * Zeppelin's, Oozie's and HiveServer2's, which the node publishes for Floci; and whether its NodeManagers run
     * Tez's own shuffle handler beside MapReduce's, which Hive's Tez shuffles through, as from emr-6.11.0; and whether
     * its primary node's Spark History Server serves HTTPS with the node's certificates, and its Tez UI the same. A
     * primary node that works runs a DataNode as well.
     */
    record Yarn(int memoryMb, int vcores, String hadoopFolder, List<Node> nodes, int replication, String logFolder,
                boolean primaryWorks, boolean sparkHistory, boolean timelineServer, boolean tezUi, Hbase hbase,
                FlinkHistory flinkHistory, List<Sidecar> sidecars, Map<String, String> coreSite,
                Map<String, String> hdfsSite, Map<String, String> mapredSite, Map<String, String> yarnSite, Tls tls,
                List<Integer> serverPorts, boolean tezShuffle, boolean sparkHistoryHttps, boolean tezUiHttps) {

        Yarn(int memoryMb, int vcores) {
            this(memoryMb, vcores, null, List.of(), 1, null, true, false, false, false, null, null, List.of(),
                    Map.of(), Map.of(), Map.of(), Map.of(), null, List.of(), false, false, false);
        }

        /** This YARN with its daemons run from the Hadoop in {@code folder}. */
        Yarn withHadoopFolder(String folder) {
            return new Yarn(memoryMb, vcores, folder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite,
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /**
         * This YARN on these nodes, its HDFS keeping {@code copies} of a block, its logs going to {@code folder}, its
         * primary node working when none of them is a core node.
         */
        Yarn onNodes(List<Node> workers, int copies, String folder) {
            return new Yarn(memoryMb, vcores, hadoopFolder, List.copyOf(workers), copies, folder,
                    workers.stream().noneMatch(Node::core), sparkHistory, timelineServer, tezUi, hbase, flinkHistory,
                    sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls, serverPorts,
                    tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node running a DataNode and a NodeManager, or not. */
        Yarn withPrimaryWorking(boolean works) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, works, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite,
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node running the YARN timeline server, and the Tez UI, or not. */
        Yarn withHistories(boolean timeline, boolean tez) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timeline, tez, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls,
                    serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node running a Spark History Server, or not. */
        Yarn withSparkHistory(boolean runs) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, runs,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite,
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its nodes running {@code with}, HBase, or none where that is null. */
        Yarn withHbase(Hbase with) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, with, flinkHistory, sidecars, coreSite, hdfsSite,
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node running {@code with}, Flink's history server, or none where that is null. */
        Yarn withFlinkHistory(FlinkHistory with) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, with, sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls,
                    serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node running {@code with} beside it, Hue and JupyterHub, where it has them. */
        Yarn withSidecars(List<Sidecar> with) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, List.copyOf(with), coreSite, hdfsSite,
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /**
         * The properties of a cluster's {@code core-site.xml} that let a server running as {@code user} act for any
         * user, from any host, as Hadoop's proxy users do: {@code hadoop.proxyuser.<user>.hosts} and {@code .groups}.
         */
        static Map<String, String> proxyUser(String user) {
            return proxyUser("hadoop.proxyuser.", user);
        }

        /**
         * The properties that let a client running as {@code user} act for any user, from any host, where a server
         * names its proxy users' under {@code prefix}: {@code <prefix><user>.hosts} and {@code .groups}.
         */
        static Map<String, String> proxyUser(String prefix, String user) {
            Map<String, String> properties = new LinkedHashMap<>();
            properties.put(prefix + user + ".hosts", "*");
            properties.put(prefix + user + ".groups", "*");
            return Collections.unmodifiableMap(properties);
        }

        /** This YARN with {@code properties} in its daemons' {@code core-site.xml}. */
        Yarn withCoreSite(Map<String, String> properties) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, Map.copyOf(properties), hdfsSite,
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with {@code properties} in its daemons' {@code hdfs-site.xml}, after Floci's own. */
        Yarn withHdfsSite(Map<String, String> properties) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, Map.copyOf(properties),
                    mapredSite, yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with {@code properties} in its daemons' {@code mapred-site.xml}, after Floci's own. */
        Yarn withMapredSite(Map<String, String> properties) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, Map.copyOf(properties),
                    yarnSite, tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with {@code properties} in its daemons' {@code yarn-site.xml}, after Floci's own. */
        Yarn withYarnSite(Map<String, String> properties) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite,
                    Map.copyOf(properties), tls, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its nodes holding the certificates {@code with} names, null for none. */
        Yarn withTls(Tls with) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite, yarnSite,
                    with, serverPorts, tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node publishing {@code ports}, those of its applications' servers there. */
        Yarn withServerPorts(List<Integer> ports) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls,
                    List.copyOf(ports), tezShuffle, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its NodeManagers running Tez's own shuffle handler too, or not. */
        Yarn withTezShuffle(boolean runs) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls,
                    serverPorts, runs, sparkHistoryHttps, tezUiHttps);
        }

        /** This YARN with its primary node's Spark History Server serving HTTPS, or not. */
        Yarn withSparkHistoryHttps(boolean https) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls,
                    serverPorts, tezShuffle, https, tezUiHttps);
        }

        /** This YARN with its primary node's Tez UI serving HTTPS, or not. */
        Yarn withTezUiHttps(boolean https) {
            return new Yarn(memoryMb, vcores, hadoopFolder, nodes, replication, logFolder, primaryWorks, sparkHistory,
                    timelineServer, tezUi, hbase, flinkHistory, sidecars, coreSite, hdfsSite, mapredSite, yarnSite, tls,
                    serverPorts, tezShuffle, sparkHistoryHttps, https);
        }
    }

    /**
     * Flink's history server on a cluster's primary node ({@link EmrFlink}): the port it takes, {@code webPort}, which
     * the cluster's {@code flink-conf} may move ({@link EmrFlink#historyWebPort}), and the variables its configuration
     * takes the cluster's {@code flink-conf} and Log4j lines from, as a step's Flink does.
     */
    record FlinkHistory(int webPort, Map<String, String> environment) {
    }

    /**
     * Hue on a cluster's primary node ({@link EmrHue}): the image it runs from, the memory its container gets, the port
     * it takes, {@code port}, which the cluster's {@code hue-ini} may move ({@link EmrHue#port}), whether it serves
     * HTTPS there, with the node's PEM certificate files, which its container then holds ({@link EmrHue#https}), that
     * {@code hue-ini} as an {@code .ini} file, which Hue reads after Floci's ({@link EmrHue#clusterIni}), the ports of
     * the cluster's Livy and Oozie servers and HiveServer2 on that node, which its Spark notebook, Oozie editor and
     * Hive editor reach, 0 where it runs none, whether that Livy and that Oozie serve HTTPS and that HiveServer2 TLS,
     * the folder Hue reads the {@code hive-site.xml} that says so from ({@link EmrHue#hiveConf}), and the role of the
     * cluster's EC2 instance profile, whose session its S3 browser reaches Floci's S3 with, null where IAM holds none.
     */
    record Hue(String image, int memoryMb, int port, boolean tls, String clusterIni, int livyPort, boolean livyTls,
               int ooziePort, boolean oozieTls, int hiveServerPort, boolean hiveServerTls, String hiveConf, String role)
            implements Sidecar {

        @Override
        public EmrSidecar kind() {
            return EmrHue.SIDECAR;
        }

        @Override
        public boolean certificates() {
            return tls;
        }

        @Override
        public List<String> entrypoint() {
            return List.of("/bin/sh", "-c", EmrHue.ENTRYPOINT);
        }

        /** Floci's {@code hue.ini}, pointing Hue at the cluster's servers and Floci's S3, and the cluster's. */
        @Override
        public Map<String, String> env(SidecarStart start) {
            Map<String, String> env = new LinkedHashMap<>();
            env.put(EmrHue.FLOCI_INI_VARIABLE, EmrHue.flociIni(start.host(), start.yarn().sparkHistory(),
                    start.yarn().sparkHistoryHttps(), EmrClusterStorage.yarnHttps(start.yarn()),
                    EmrClusterStorage.jobHistoryHttps(start.yarn()), livyPort, livyTls, ooziePort, oozieTls,
                    hiveServerPort, hiveServerTls, new EmrHue.S3(start.region(), start.endpoint(),
                    start.credentials())));
            env.put(EmrHue.CLUSTER_INI_VARIABLE, clusterIni);
            if (hiveServerTls) {
                env.put(EmrHue.HIVE_SITE_VARIABLE, EmrHue.hiveSite());
                env.put(EmrHue.HIVE_CONF_VARIABLE, hiveConf);
            }
            return env;
        }
    }

    /**
     * JupyterHub on a cluster's primary node ({@link EmrJupyterHub}): the image it runs from, the memory its container
     * gets, Sparkmagic's {@code config.json}, which points its kernels at the cluster's Livy ({@link
     * EmrJupyterHub#sparkmagicConfig}), the bucket of Floci's S3 its users' notebooks are saved in, null where they
     * stay in their homes ({@link EmrJupyterHub#s3Bucket}), the role of the cluster's EC2 instance profile, null where
     * IAM holds none, and what Floci runs in a container of that image to make the one JupyterHub runs from, null to
     * run it as it is ({@link EmrJupyterHub#INSTALL}).
     */
    record JupyterHub(String image, int memoryMb, String sparkmagicConfig, String s3Bucket, String role,
                      String install) implements Sidecar {

        @Override
        public EmrSidecar kind() {
            return EmrJupyterHub.SIDECAR;
        }

        @Override
        public int port() {
            return EmrJupyterHub.PORT;
        }

        @Override
        public List<String> entrypoint() {
            return List.of("/bin/sh", "-c", EmrJupyterHub.ENTRYPOINT);
        }

        /**
         * Floci's {@code jupyterhub_config.py}, the cluster's Sparkmagic {@code config.json} and Floci's {@code
         * jupyter_notebook_config.py}; and, where its users' notebooks are saved in S3, their bucket, Floci's endpoint
         * as the primary node reaches it, the cluster's Region and the session the container starts with, the one of
         * the instance profile's role, whose "role for the EC2 instance profile ... must have permissions to the
         * bucket" on EMR.
         */
        @Override
        public Map<String, String> env(SidecarStart start) {
            Map<String, String> env = new LinkedHashMap<>();
            env.put(EmrJupyterHub.HUB_CONFIG_VARIABLE, EmrJupyterHub.HUB_CONFIG);
            env.put(EmrJupyterHub.SPARKMAGIC_CONFIG_VARIABLE, sparkmagicConfig);
            env.put(EmrJupyterHub.NOTEBOOK_CONFIG_VARIABLE, EmrJupyterHub.NOTEBOOK_CONFIG);
            if (s3Bucket != null) {
                SessionCreds credentials = start.credentials();
                env.put(EmrJupyterHub.S3_BUCKET_VARIABLE, s3Bucket);
                env.put(EmrJupyterHub.S3_ENDPOINT_VARIABLE, start.endpoint());
                env.put(EmrJupyterHub.S3_REGION_VARIABLE, start.region());
                env.put(EmrJupyterHub.S3_ACCESS_KEY_ID_VARIABLE, credentials.accessKeyId());
                env.put(EmrJupyterHub.S3_SECRET_ACCESS_KEY_VARIABLE, credentials.secretAccessKey());
                env.put(EmrJupyterHub.S3_SESSION_TOKEN_VARIABLE,
                        credentials.sessionToken() == null ? "" : credentials.sessionToken());
            }
            return env;
        }
    }

    /**
     * A server a cluster's primary node runs beside it, in a container of its own that shares the node's network
     * ({@link EmrSidecar}), as the cluster runs it: the image it runs from, the memory its container gets, the port it
     * takes on that network, which the node publishes for Floci, and the role of the cluster's EC2 instance profile,
     * whose session it reaches Floci's S3 with, null where IAM holds none; its container's entrypoint, which starts as
     * root, gives the cluster's volume for it to the application's user and runs it as that user, and the variables
     * that entrypoint reads, of where it starts; and what Floci runs, as root, in a container of its image to make the
     * one it runs from, null to run its image as it is.
     */
    interface Sidecar {

        /** Which application it is. */
        EmrSidecar kind();

        String image();

        int memoryMb();

        int port();

        String role();

        List<String> entrypoint();

        Map<String, String> env(SidecarStart start);

        default String install() {
            return null;
        }

        /**
         * Whether its container holds the PEM certificate files of the primary node, which it serves HTTPS with, in
         * the node's folder for them ({@link EmrTlsCertificates#writePem}).
         */
        default boolean certificates() {
            return false;
        }
    }

    /**
     * Where a sidecar starts: its primary node's {@code host} name, the cluster's {@code region}, Floci's
     * {@code endpoint} as the node reaches it, the {@code credentials} of its session, and the cluster's {@code yarn}.
     */
    record SidecarStart(String host, String region, String endpoint, SessionCreds credentials, Yarn yarn) {
    }

    /**
     * HBase on a cluster ({@link EmrHbase}): ZooKeeper and HBase's master on its primary node, and a region server on
     * each core node, on the primary node too where it works; its {@code hbase-site} properties, which its {@code
     * hbase-site.xml} gets after Floci's ({@link EmrHbase#site}), its {@code hbase-log4j2} properties, which its {@code
     * log4j2.properties} gets after its image's own, the variables its {@code hbase-env} exports, which HBase's
     * environment gets, and its {@code zookeeper-config} properties, which ZooKeeper's {@code zoo.cfg} gets after
     * Floci's ({@link EmrHbase#zookeeperConfig}); its root folder in S3 where {@code s3}, its {@code hbase}
     * classification saying so ({@link EmrHbase#onS3}), else in the cluster's HDFS; the role of the cluster's
     * instance profile, a session of which its daemons reach S3 with, as its metastore does, null where IAM holds none;
     * and Phoenix on it, null where it runs none.
     */
    record Hbase(Map<String, String> site, Map<String, String> log4j2, Map<String, String> environment,
                 Map<String, String> zookeeperConfig, boolean s3, String role, Phoenix phoenix) {

        /** HBase whose root folder is in the cluster's HDFS. */
        Hbase(Map<String, String> site, Map<String, String> log4j2, Map<String, String> environment,
              Map<String, String> zookeeperConfig) {
            this(site, log4j2, environment, zookeeperConfig, false, null);
        }

        /** HBase without Phoenix. */
        Hbase(Map<String, String> site, Map<String, String> log4j2, Map<String, String> environment,
              Map<String, String> zookeeperConfig, boolean s3, String role) {
            this(site, log4j2, environment, zookeeperConfig, s3, role, null);
        }

        /** This HBase with {@code with}, Phoenix, on it. */
        Hbase withPhoenix(Phoenix with) {
            return new Hbase(site, log4j2, environment, zookeeperConfig, s3, role, with);
        }

        /** The port its ZooKeeper takes clients on, which its {@code zookeeper-config} may name. */
        int zookeeperPort() {
            return EmrHbase.zookeeperPort(zookeeperConfig);
        }
    }

    /**
     * Phoenix on a cluster's HBase ({@link EmrPhoenix}): its {@code phoenix-hbase-site} properties, which the Query
     * Server's {@code hbase-site.xml} gets after the cluster's, as do its steps' ({@link EmrPhoenix#queryServerSite}),
     * and its {@code phoenix-log4j2} properties, which the Query Server's {@code log4j2.properties} gets after
     * Phoenix's own.
     */
    record Phoenix(Map<String, String> site, Map<String, String> log4j2) {
    }

    /**
     * A core or task node of a cluster: {@code id} tells its container from its cluster's others, {@code host} is its
     * private DNS name, a {@code core} node holds a DataNode beside its NodeManager, and {@code image} is the image its
     * own bootstrap left, which it runs from, null where it has none and runs from the steps' image. Its instance
     * group's or fleet's configurations may give it settings other than the primary node's: {@code hbase} is what a
     * core node's region server runs with, null where it is {@link Yarn#hbase}, {@code engine} what its query engine
     * worker runs with, null where it is what the coordinator runs with, {@code hdfsSite} what its daemons'
     * {@code hdfs-site.xml} gets after Floci's own, null where it is {@link Yarn#hdfsSite}, {@code mapredSite} the
     * same for their {@code mapred-site.xml} and {@link Yarn#mapredSite}, {@code yarnSite} for their {@code
     * yarn-site.xml} and {@link Yarn#yarnSite}, and {@code tls} the certificates it holds
     * with its own {@code ssl-server.xml} and {@code ssl-client.xml} properties, null where it is {@link Yarn#tls}.
     */
    record Node(String id, String host, boolean core, String image, Hbase hbase, QueryEngine engine,
                Map<String, String> hdfsSite, Map<String, String> mapredSite, Map<String, String> yarnSite, Tls tls) {

        Node(String id, String host, boolean core) {
            this(id, host, core, null);
        }

        Node(String id, String host, boolean core, String image) {
            this(id, host, core, image, null, null);
        }

        Node(String id, String host, boolean core, String image, Hbase hbase, QueryEngine engine) {
            this(id, host, core, image, hbase, engine, null, null, null, null);
        }
    }

    /**
     * The certificates of a cluster's in-transit encryption, which its nodes hold: a zip file of PEM files at {@code
     * location}, an s3:// path or an S3 ARN, read as the cluster's account in its Region, with the cluster's {@code
     * hadoop-ssl-server} properties, {@code sslServer}, and {@code hadoop-ssl-client} ones, {@code sslClient}, over the
     * ssl-server.xml and ssl-client.xml properties naming them ({@link EmrTlsCertificates}).
     */
    record Tls(String location, Map<String, String> sslServer, Map<String, String> sslClient) {
    }

    /**
     * Where Floci reaches {@code port}, a web interface's, on {@code clusterId}'s primary node: empty while the node is
     * not running and ready, or where Floci cannot reach it.
     */
    default Optional<ContainerLifecycleManager.EndpointInfo> webInterface(String clusterId, int port) {
        return Optional.empty();
    }

    /**
     * Where Floci reaches {@code port}, its query engine's, on {@code clusterId}'s primary node: empty until that
     * engine has answered queries ({@link #hdfs}), and while it is not running, or where Floci cannot reach it.
     */
    default Optional<ContainerLifecycleManager.EndpointInfo> queryEngineInterface(String clusterId, int port) {
        return Optional.empty();
    }

    /**
     * Where Floci reaches {@code port}, that of its server {@code kind}, on {@code clusterId}'s primary node: empty
     * while that server's container is not running ({@link Yarn#sidecars}), or where Floci cannot reach it.
     */
    default Optional<ContainerLifecycleManager.EndpointInfo> sidecarInterface(String clusterId, EmrSidecar kind,
                                                                             int port) {
        return Optional.empty();
    }

    /**
     * Keeps what a cluster's history interfaces show once it has ended, before its storage goes: the Spark
     * applications' event logs, copied out of its HDFS into the volume of its primary node that already holds the
     * YARN timeline server's store, which outlives the cluster's other storage until {@link #removeHistoriesBut} lets
     * it go: true once they are kept, or where there is nothing it can keep, the node not running or keeping no
     * history; false where the copy failed, so the caller keeps the storage, which holds them, and tries again.
     */
    default boolean keepHistory(String clusterId) {
        return true;
    }

    /** Whether a cluster's history is kept. */
    default boolean historyKept(String clusterId) {
        return false;
    }

    /**
     * Where Floci reaches {@code port} of the container that serves a cluster's kept history: its Spark History
     * Server, YARN timeline server and Tez UI, as {@code yarn} had its primary node run them, their links naming
     * {@code primaryHost}, as the node's did. Started, as {@code accountId} in {@code region}, in the image
     * {@code image} gives, {@code released} told once the container is made, where it is not running; empty until it
     * answers.
     */
    default Optional<ContainerLifecycleManager.EndpointInfo> historyInterface(String clusterId, String accountId,
                                                                              String region, Supplier<String> image,
                                                                              Consumer<String> released,
                                                                              String primaryHost, Yarn yarn,
                                                                              int port) {
        return Optional.empty();
    }

    /** Stops the container serving a cluster's kept history, which a later link starts again. */
    default void stopHistory(String clusterId) {
    }

    /** Removes the kept history of every cluster but those in {@code kept}, and the container serving it. */
    default void removeHistoriesBut(Set<String> kept) {
    }

    /**
     * Removes {@code clusterId}'s HDFS and the volumes of its storage once it no longer needs them: true when the
     * volumes are gone, false when Docker refused, so the caller can try again. Its kept history stays.
     */
    boolean remove(String clusterId);

    /**
     * A session of {@code role}, the role of cluster {@code clusterId}'s EC2 instance profile, in {@code accountId},
     * for what its steps leave running on its YARN past their own end, as a Flink session's JobManager and
     * TaskManagers: the same one each time, held until the cluster's storage is removed or Floci's containers stop;
     * empty where IAM holds no such role, which then reaches S3 with its account's credentials.
     */
    default Optional<SessionCreds> instanceSession(String clusterId, String role, String accountId) {
        return Optional.empty();
    }

    /**
     * Removes the storage of every cluster of this deployment but those in {@code kept}, by id: after a
     * restart, the storage of the clusters that are gone or have ended, and on a reset all of it.
     */
    void removeAllBut(Set<String> kept);

    /**
     * What keeps {@code clusterId} busy on its primary node, for its AutoTerminationPolicy; none where the node is not
     * running or not ready. Throws where what runs on it cannot be told, which is then not known.
     */
    default OnClusterWork onClusterWork(String clusterId) {
        return OnClusterWork.NONE;
    }

    /**
     * What keeps a cluster busy on its primary node: its YARN applications pending or running, the share of its HDFS's
     * capacity in use, and how long ago, by the node's own clock in whole seconds, its isbusy file was last touched,
     * null where it never was.
     */
    record OnClusterWork(int yarnApplications, double hdfsUsed, Duration isBusyAge) {

        /** Nothing found on the node. */
        public static final OnClusterWork NONE = new OnClusterWork(0, 0, null);
    }

    /**
     * What managed scaling reads of YARN on {@code clusterId}'s primary node, once the node is ready: its
     * ResourceManager's cluster metrics; {@link YarnDemand#NONE} where the node runs no YARN, and null where it is not
     * running or not ready. Throws where its ResourceManager does not answer, or Docker cannot tell whether it runs.
     */
    default YarnDemand yarnDemand(String clusterId) {
        return YarnDemand.NONE;
    }

    /**
     * What YARN has of a cluster and asks of it, as its ResourceManager's cluster metrics give it: its applications
     * pending and running, its containers pending and the memory they ask for, in MB, and the memory its NodeManagers
     * have, in MB, and how many of them are active.
     */
    record YarnDemand(int appsPending, int appsRunning, int containersPending, long pendingMB, long totalMB,
                      int activeNodes) {

        /** No YARN on the node. */
        public static final YarnDemand NONE = new YarnDemand(0, 0, 0, 0, 0, 0);
    }

    /**
     * What EMR's CloudWatch metrics read on {@code clusterId}'s primary node, once the node is ready, for the window
     * from {@code from}, inclusive, to {@code to}, exclusive, the counters of its MapReduce jobs only where {@code
     * jobCounters}, and otherwise as missed; {@link OnClusterMetrics#NONE} where no node runs, and null where the node
     * is not running or not ready, as EMR reports nothing of a cluster it cannot reach. Throws where its daemons do not
     * answer, or Docker cannot tell whether it runs.
     */
    default OnClusterMetrics onClusterMetrics(String clusterId, Instant from, Instant to, boolean jobCounters) {
        return OnClusterMetrics.NONE;
    }

    /**
     * What a cluster's primary node says of itself for EMR's CloudWatch metrics: its ResourceManager's cluster metrics,
     * the applications submitted to it in the window and those that ended in it, and the counters of the MapReduce jobs
     * its JobHistory server finished in it, each as its REST API gives it, where the node runs YARN, and otherwise
     * null; and its NameNode's {@code FSNamesystem} bean where it runs HDFS, and otherwise null. The counters are null
     * where not all of them could be read.
     */
    record OnClusterMetrics(JsonNode yarn, List<JsonNode> submitted, List<JsonNode> ended, List<JsonNode> jobCounters,
                            JsonNode hdfs) {

        /** Nothing read on a node: where no node runs, only what Floci knows of the cluster counts. */
        public static final OnClusterMetrics NONE = new OnClusterMetrics(null, List.of(), List.of(), List.of(), null);
    }

    /**
     * What the nodes running {@code clusterId}'s NodeManagers use of the machine they share: its core and task nodes,
     * and its primary node too where it {@code primaryWorks}. Null where no node runs, or Docker did not give a running
     * one's use within a few seconds.
     */
    default NodesInUse nodesInUse(String clusterId, boolean primaryWorks) {
        return null;
    }

    /**
     * The nodes running a cluster's NodeManagers: how many run, and the memory, in MB, and the vCPUs they use between
     * them, each node's as Docker's stats of its container count it, as {@code docker stats} shows it.
     */
    record NodesInUse(int running, double memoryMb, double vcpus) {
    }

    /** A step stopped while it waited for its cluster's HDFS, by a cancel, its cluster's end or a teardown. */
    final class Stopped extends RuntimeException {

        public Stopped(String message) {
            super(message);
        }
    }
}
