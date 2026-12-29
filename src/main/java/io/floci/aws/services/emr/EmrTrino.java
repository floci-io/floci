package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Trino on a {@code docker} cluster whose {@code Applications} name it, with
 * {@code floci.services.emr.trino.enabled} on: no AWS image carries Trino, so its coordinator runs on the primary node
 * from the Trino project's image of the version the release's page in the Release Guide gives, in a container of its
 * own that shares the primary node's network, as a daemon of that node, and a worker the same way on each of the core
 * and task nodes Floci runs, up to {@code trino.max-workers}, in EMR's "coordinator-worker model". The coordinator runs
 * the queries too only on a cluster with no workers, as Trino's deployment guide has a coordinator with workers run
 * none, and a cluster of one node run them.
 * "By default, Amazon EMR configures the Presto web interface on the Presto coordinator to use port 8889 (for PrestoDB
 * and Trino)", where it listens unless the cluster's {@code trino-config} sets {@code http-server.http.port}, which
 * classification changes "Trino's config.properties file". Its catalogs are the {@code hive} one and those the
 * cluster's {@code trino-connector-<catalog>} classifications name, each of which changes "Trino's
 * {@code <catalog>.properties} file". EMR installs {@code hcatalog-server} with Trino, so the catalogs whose tables
 * are in S3, {@code hive}, {@code delta}, {@code hudi} and {@code iceberg}, are on the cluster's Hive metastore, as
 * the Release Guide's Delta Lake and Iceberg tutorials have them at {@code thrift://localhost:9083}, unless the
 * classification puts them in the Glue Data Catalog, as "Launch an Amazon EMR cluster with Trino" does. It starts as
 * the cluster becomes ready, with the primary node, steps or none. Its steps run {@code trino-cli}, EMR's command for
 * Trino's CLI, which this class writes for the image they run in, and clients outside the cluster reach it through
 * Floci on a host of the cluster's own ({@link EmrTrinoRoutes}).
 */
final class EmrTrino implements EmrQueryEngine {

    /** Trino, the one engine of this class. */
    static final EmrTrino ENGINE = new EmrTrino();
    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Trino";
    /** The prefix of the classifications that each change a catalog, the rest of whose name names it. */
    static final String CONNECTOR_PREFIX = "trino-connector-";
    /** The classification that changes Trino's {@code config.properties}. */
    static final String CONFIG_CLASSIFICATION = "trino-config";
    /** The classifications that change Trino's {@code node.properties} and {@code log.properties}. */
    static final String NODE_CLASSIFICATION = "trino-node";
    static final String LOG_CLASSIFICATION = "trino-log";
    /** The classification that makes Trino's {@code exchange-manager.properties}, for fault-tolerant execution. */
    static final String EXCHANGE_CLASSIFICATION = "trino-exchange-manager";
    /** The classification whose nested {@code export} gives Trino's environment, Trino's {@code trino-env.sh}. */
    static final String ENV_CLASSIFICATION = "trino-env";
    /** The classification that makes Trino's {@code password-authenticator.properties}. */
    static final String PASSWORD_AUTHENTICATOR_CLASSIFICATION = "trino-password-authenticator";
    /**
     * The properties of Trino's password authenticators that name a file on the coordinator: the {@code file}
     * authenticator's password file, and the key and trust stores of the {@code ldap} one's connection to its server,
     * the trust store under its older name too, as Trino 446's plugins name them.
     */
    static final List<String> AUTHENTICATOR_FILES = List.of("file.password-file", "ldap.ssl.keystore.path",
            "ldap.ssl.truststore.path", "ldap.ssl-trust-certificate");
    /** The catalog every Trino cluster has. */
    static final String HIVE = "hive";
    /** The component label of a cluster's Trino container, which goes with its primary node's. */
    static final String COMPONENT = "emr-trino";
    /**
     * The label under Floci's host name of the hosts clients outside the cluster reach a cluster's Trino at, one per
     * cluster ({@link #address}).
     */
    static final String HOST_LABEL = "emr-trino";
    /** The variable a step's {@code trino-cli} reads the coordinator's address from. */
    static final String SERVER_VARIABLE = "FLOCI_TRINO_SERVER";
    /** Trino's CLI in its image, an executable jar, which the cluster's image takes. */
    static final String IMAGE_CLI = "/usr/bin/trino";
    /** Where the cluster's image keeps that jar. */
    static final String CLI = "/usr/lib/trino/trino-cli";
    /** The name of EMR's {@code trino-cli} command, in {@link #COMMAND_FOLDER}. */
    static final String COMMAND_NAME = "trino-cli";
    /**
     * EMR's {@code trino-cli}: the CLI on the image's Java 17, which a release whose default is Java 8 has besides, to
     * the cluster's coordinator, unless the step names a server of its own. Over HTTPS it trusts the node's trust
     * store, its path and password read from the Hadoop configuration's ssl-server.xml with the Release Guide's own
     * commands for a HiveServer2 client on the primary node ("In-transit encryption in HiveServer2"), as the Management
     * Guide's examples run {@code trino-cli} on a cluster with in-transit encryption naming no server or trust store
     * ("Using LDAP authentication with Trino"), and its self-signed certificate goes in trustedCertificates.pem for the
     * cluster's clients to trust ("Using PEM certificates"); where the cluster's certificates give no trust store, it
     * trusts Java's own authorities, and where the step names a trust store of its own, that one, as the CLI takes
     * each option once.
     */
    static final String COMMAND = """
            #!/bin/bash
            java=/usr/lib/jvm/jre-17/bin/java
            [ -x "$java" ] || java=java
            own=
            for argument in "$@"; do
              case "$argument" in
                --server|--server=*) exec "$java" -jar %1$s "$@" ;;
                --truststore-*) own=1 ;;
              esac
            done
            server="${%2$s:-localhost:%3$d}"
            trust=()
            if [ -z "$own" ] && [ "${server#https://}" != "$server" ]; then
              store=$(sed -n '/ssl.server.truststore.location/,+2p' %4$s | awk -F "[><]" '/value/{print $3}')
              password=$(sed -n '/ssl.server.truststore.password/,+2p' %4$s | awk -F "[><]" '/value/{print $3}')
              [ ! -f "$store" ] || trust=(--truststore-path "$store" --truststore-password "$password")
            fi
            exec "$java" -jar %1$s --server "$server" "${trust[@]}" "$@"
            """.formatted(CLI, SERVER_VARIABLE, PORT, EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml");
    /**
     * The Hadoop configuration Trino's {@code hdfs} exchange manager reads, as EMR's {@code hdfs.config.resources}
     * names "the paths to core-site.xml, hdfs-site.xml files", which the entrypoint writes from the variable after
     * ({@link #exchangeSite}).
     */
    static final String EXCHANGE_HDFS_CONFIG = "/etc/trino/exchange-core-site.xml";
    /**
     * The certificate chain of the cluster's certificates, which the entrypoint writes from the variable where the
     * cluster's metastore serves TLS, and which the catalogs on it trust ({@link #catalog}).
     */
    static final String METASTORE_CA = "/etc/trino/floci-metastore-ca.pem";
    /**
     * The property of Trino's {@code config.properties} that holds the secret its nodes sign their requests to each
     * other with, which Trino needs with authentication on and every node shares.
     */
    static final String SHARED_SECRET = "internal-communication.shared-secret";
    /** The property of Trino's {@code node.properties} that names a node, which must be every node's own. */
    static final String NODE_ID = "node.id";
    /**
     * A Trino container's entrypoint, the coordinator's or a worker's: its configuration, as Floci gives it, the
     * cluster's shared secret in it ({@link #config}); the cluster's node and log properties after those of its image's
     * own files, which a property given twice takes the later of, so an image of the cluster's own keeps its settings;
     * its exchange manager and password authenticator, where the cluster gives them; the certificate chain its catalogs
     * trust in the cluster's metastore, where that serves TLS ({@link #METASTORE_CA}); and the catalogs Floci gives it
     * alone, as EMR's Trino has the catalogs the cluster configures; then Trino, as its image starts it. Where
     * {@code node.properties} gives the node no id, its image names it after its host, the node's, whose dots Trino
     * refuses in a node's id, so Floci names it with hyphens instead.
     */
    static final String ENTRYPOINT = "printf '%s\\n' \"$" + CONFIG_VARIABLE + "\" > /etc/trino/config.properties"
            + " && { [ -z \"$" + NODE_VARIABLE + "\" ] || printf '\\n%s\\n' \"$" + NODE_VARIABLE + "\""
            + " >> /etc/trino/node.properties; }"
            + " && { [ -z \"$" + LOG_VARIABLE + "\" ] || printf '\\n%s\\n' \"$" + LOG_VARIABLE + "\""
            + " >> /etc/trino/log.properties; }"
            + " && { [ -z \"$" + EXCHANGE_VARIABLE + "\" ] || { printf '%s\\n' \"$" + EXCHANGE_VARIABLE + "\""
            + " > /etc/trino/exchange-manager.properties && printf '%s\\n' \"$" + EXCHANGE_SITE_VARIABLE + "\" > "
            + EXCHANGE_HDFS_CONFIG + "; }; }"
            + " && { [ -z \"$" + PASSWORD_AUTHENTICATOR_VARIABLE + "\" ] || printf '%s\\n' \"$"
            + PASSWORD_AUTHENTICATOR_VARIABLE + "\" > /etc/trino/password-authenticator.properties; }"
            + " && { [ -z \"$" + METASTORE_CA_VARIABLE + "\" ] || printf '%s\\n' \"$" + METASTORE_CA_VARIABLE + "\" > "
            + METASTORE_CA + "; }"
            + " && rm -f /etc/trino/catalog/*.properties"
            + " && for catalog in ${!" + CATALOG_PREFIX + "@}; do printf '%s\\n' \"${!catalog}\""
            + " > \"/etc/trino/catalog/${catalog#" + CATALOG_PREFIX + "}.properties\" || exit; done"
            + " && { grep -q '^node\\.id=' /etc/trino/node.properties"
            + " || printf '\\nnode.id=%s\\n' \"${HOSTNAME//./-}\" >> /etc/trino/node.properties; }"
            + " && exec /usr/lib/trino/bin/run-trino";

    private static final String GLUE = "glue";
    // EMR's exchange manager properties that Trino's own does not take, and the one Floci maps them onto.
    private static final String USE_LOCAL_HDFS = "exchange.use-local-hdfs";
    private static final String BASE_DIRECTORIES = "exchange.base-directories";
    // "spooling occurs in the trino-exchange/ directory by default", relative, so in the HDFS home of the user Trino
    // runs as, its image's trino, on the cluster's NameNode.
    private static final String DEFAULT_EXCHANGE_DIRECTORY = "trino-exchange/";
    private static final String HDFS_HOME = "/user/trino/";
    private static final String METASTORE_URI = "hive.metastore.uri";
    // The catalogs of EMR's classifications whose connector Trino names otherwise; the others are named as theirs.
    private static final Map<String, String> CONNECTORS = Map.of("delta", "delta_lake", "raptor", "raptor_legacy");
    // The catalogs whose tables are in S3, their metadata in a Hive metastore or the Glue Data Catalog.
    private static final Set<String> LAKES = Set.of(HIVE, "delta", "hudi", "iceberg");

    private EmrTrino() {
    }

    @Override
    public String application() {
        return APPLICATION;
    }

    @Override
    public String prefix() {
        return "trino";
    }

    @Override
    public String component() {
        return COMPONENT;
    }

    @Override
    public String hostLabel() {
        return HOST_LABEL;
    }

    @Override
    public boolean exchanges() {
        return true;
    }

    @Override
    public String serverVariable() {
        return SERVER_VARIABLE;
    }

    @Override
    public String entrypoint() {
        return ENTRYPOINT;
    }

    @Override
    public List<String> readyCheck() {
        return READY_CHECK;
    }

    @Override
    public String imageCli() {
        return IMAGE_CLI;
    }

    @Override
    public String cli() {
        return CLI;
    }

    @Override
    public String commandName() {
        return COMMAND_NAME;
    }

    @Override
    public String command() {
        return COMMAND;
    }

    /**
     * What tells the Trino container is ready: its image's own health check, which asks Trino, on the port its
     * {@code config.properties} names, whether it is still starting, at {@code /v1/info}, which takes no credentials. A
     * query would need those of a Trino that takes passwords, which Floci does not have.
     */
    static final List<String> READY_CHECK = List.of("/usr/lib/trino/bin/health-check");

    /**
     * The coordinator's {@code config.properties}: a coordinator that runs the queries too only where the cluster has
     * no workers, on its {@link #port}, its discovery at that port unless the cluster's {@code trino-config} names
     * another; the scheme a client reached it over through Floci taken from {@code X-Forwarded-Proto}, as it names the
     * query's next pages by the host and scheme it was asked on; the cluster's {@code secret}, as EMR "automatically
     * configures a shared secret key for secure internal communication between cluster nodes"; and that
     * classification's properties after these, each in its place, as "you can override the configuration with your own
     * secret key".
     */
    @Override
    public Map<String, String> config(Map<String, String> classification, boolean withWorkers, String secret) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("coordinator", "true");
        config.put("node-scheduler.include-coordinator", String.valueOf(!withWorkers));
        config.put("http-server.http.port", String.valueOf(PORT));
        config.put("discovery.uri", "http://localhost:" + EmrQueryEngine.port(classification));
        config.put("http-server.process-forwarded", "true");
        config.put(SHARED_SECRET, secret);
        config.putAll(classification);
        return config;
    }

    /**
     * Trino's {@code config.properties} settings with in-transit encryption, as EMR "Sets http-server.http.enabled to
     * false on all nodes, which disables HTTP in favor of HTTPS" and "Sets http-server.https.* values" (Release Guide,
     * "Using SSL/TLS and configuring LDAPS with Presto"), and its "internal communication between the ... coordinator
     * and workers uses TLS" (Management Guide, "Understanding in-transit encryption"): HTTPS alone on {@code port},
     * with the node's key store, and the nodes reaching each other over it with that key store and the node's trust
     * store, where the cluster's certificates give one, else Java's own authorities, as the node's Hadoop trusts; the
     * coordinator found at the primary node's name, which the cluster's certificates are for. Trino's automatic
     * certificates for its internal communication, which it makes where it is given neither store, are for the nodes'
     * IP addresses, and a node serving the cluster's certificate is not reached with them.
     */
    static Map<String, String> tls(String primaryHost, int port, EmrTlsCertificates.Stores stores) {
        Map<String, String> tls = new LinkedHashMap<>();
        tls.put("http-server.http.enabled", "false");
        tls.put("http-server.https.enabled", "true");
        tls.put("http-server.https.port", String.valueOf(port));
        tls.put("http-server.https.keystore.path", EmrTlsCertificates.KEY_STORE);
        tls.put("http-server.https.keystore.key", stores.keyPassword());
        tls.put("internal-communication.https.required", "true");
        tls.put("internal-communication.https.keystore.path", EmrTlsCertificates.KEY_STORE);
        tls.put("internal-communication.https.keystore.key", stores.keyPassword());
        if (stores.trustStore() != null) {
            tls.put("internal-communication.https.truststore.path", EmrTlsCertificates.TRUST_STORE);
            tls.put("internal-communication.https.truststore.key", stores.trustPassword());
        }
        tls.put("discovery.uri", EmrQueryEngine.server(primaryHost, port, true));
        return tls;
    }

    /**
     * A node's {@code node.properties}: the address the other nodes, and the node itself, reach it at, its node's
     * {@code host}, which Trino would otherwise pick from the node's addresses, link-local ones and those of other
     * networks among them, and IP addresses, which the cluster's certificates are not for; then the cluster's
     * {@code trino-node}. A worker's ({@link #workerNode}), and the coordinator's with in-transit encryption.
     */
    static Map<String, String> addressedNode(Map<String, String> classification, String host) {
        Map<String, String> node = new LinkedHashMap<>();
        node.put("node.internal-address", host);
        node.putAll(classification);
        return node;
    }

    /**
     * A worker's {@code config.properties}: no coordinator, on Trino's {@link #PORT}, finding the coordinator on the
     * primary node named {@code primaryHost} at {@code coordinatorPort}; the cluster's {@code secret}; and its node's
     * {@code trino-config} after these, as "configuration properties must be set on the coordinator and all worker
     * nodes" unless Trino says otherwise of one.
     */
    @Override
    public Map<String, String> workerConfig(Map<String, String> classification, String primaryHost, int coordinatorPort,
                                            String secret) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("coordinator", "false");
        config.put("http-server.http.port", String.valueOf(PORT));
        config.put("discovery.uri", EmrQueryEngine.server(primaryHost, coordinatorPort));
        config.put(SHARED_SECRET, secret);
        config.putAll(classification);
        return config;
    }

    /**
     * A worker's {@code node.properties} additions: its {@link #addressedNode}, each of the cluster's
     * {@code trino-node} in its place, but a {@code node.id}, which Trino needs "unique for every node": that one is
     * the coordinator's, and the entrypoint names a worker after its node's host, as it does a node given no id.
     */
    @Override
    public Map<String, String> workerNode(Map<String, String> classification, String host) {
        Map<String, String> node = addressedNode(classification, host);
        node.remove(NODE_ID);
        return node;
    }

    /** The cluster's NameNode, on the primary node named {@code primaryHost}, as every node reaches it. */
    static String namenode(String primaryHost) {
        return "hdfs://" + primaryHost + ":8020";
    }

    /**
     * The Hadoop configuration for Trino's {@code hdfs} exchange manager ({@link #EXCHANGE_HDFS_CONFIG}): its default
     * file system the cluster's {@code namenode}, without which Trino takes an {@code hdfs://} directory for another
     * file system's, "Wrong FS ... expected: file:///".
     */
    static String exchangeSite(String namenode) {
        return "<configuration><property><name>fs.defaultFS</name><value>" + namenode
                + "</value></property></configuration>";
    }

    /**
     * Trino's {@code exchange-manager.properties} for a cluster's {@code trino-exchange-manager}, which on EMR
     * "internally creates a etc/exchange-manager.properties configuration file" and "sets exchange-manager.name ... to
     * filesystem", HDFS by default ("By default, Amazon EMR releases 6.9.0 and later use HDFS as an exchange manager"),
     * spooling "in the trino-exchange/ directory", or where {@code exchange.base-directories} says, which with
     * {@code exchange.use-local-hdfs} names HDFS directories. The Trino project's Trino takes neither EMR's
     * {@code exchange.use-local-hdfs} nor an {@code hdfs://} directory in a {@code filesystem} exchange manager, so a
     * directory with no scheme is the cluster's HDFS, at {@code namenode}, in its own {@code hdfs} exchange manager,
     * the same on every node, as the coordinator names the files its workers spool to; one in S3 is Floci's S3 at
     * {@code endpoint} in {@code region}, by path; and the classification's other properties come after these.
     */
    static Map<String, String> exchangeManager(Map<String, String> classification, String namenode, String endpoint,
                                               String region) {
        List<String> directories = new ArrayList<>();
        for (String directory : classification.getOrDefault(BASE_DIRECTORIES, DEFAULT_EXCHANGE_DIRECTORY).split(",")) {
            String trimmed = directory.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            directories.add(trimmed.contains("://") ? trimmed
                    : namenode + (trimmed.startsWith("/") ? trimmed : HDFS_HOME + trimmed));
        }
        boolean hdfs = directories.stream().anyMatch(directory -> directory.startsWith("hdfs://"));
        Map<String, String> exchange = new LinkedHashMap<>();
        exchange.put("exchange-manager.name", hdfs ? "hdfs" : "filesystem");
        exchange.put(BASE_DIRECTORIES, String.join(",", directories));
        if (hdfs) {
            exchange.put("hdfs.config.resources", EXCHANGE_HDFS_CONFIG);
        }
        if (directories.stream().anyMatch(directory -> directory.startsWith("s3://")
                || directory.startsWith("s3a://"))) {
            exchange.put("exchange.s3.endpoint", endpoint);
            exchange.put("exchange.s3.region", region);
            exchange.put("exchange.s3.path-style-access", "true");
        }
        classification.forEach((key, value) -> {
            if (!key.equals(USE_LOCAL_HDFS) && !key.equals(BASE_DIRECTORIES) && !key.equals("exchange-manager.name")) {
                exchange.put(key, value);
            }
        });
        return exchange;
    }

    /**
     * Trino's catalogs, by name: {@code hive}, then each that {@code connectors}, the cluster's
     * {@code trino-connector-<catalog>} classifications' properties by catalog, name (see {@link #catalog}).
     */
    @Override
    public Map<String, Map<String, String>> catalogs(Map<String, Map<String, String>> connectors,
                                                     String metastoreHost, boolean metastoreTls, String endpoint,
                                                     String region) {
        Map<String, Map<String, String>> catalogs = new LinkedHashMap<>();
        catalogs.put(HIVE, catalog(HIVE, connectors.getOrDefault(HIVE, Map.of()), metastoreHost, metastoreTls,
                endpoint, region));
        connectors.forEach((name, classification) -> catalogs.computeIfAbsent(name,
                catalog -> catalog(catalog, classification, metastoreHost, metastoreTls, endpoint, region)));
        return catalogs;
    }

    /**
     * A catalog: the connector of its name, as the Release Guide's Delta Lake tutorial gives {@code delta} no
     * {@code connector.name} of its own; for {@code hive}, {@code delta}, {@code hudi} and {@code iceberg}, the
     * cluster's metastore on the primary node, at {@code metastoreHost}, {@code localhost} for the coordinator beside
     * it and the primary node's host for a worker, over TLS where it serves it ({@code metastoreTls}), trusting the
     * cluster's certificate chain ({@link #METASTORE_CA}), as Trino's Thrift client checks no host name, so
     * {@code localhost} does, or Floci's Glue where the classification says
     * {@code glue} ({@code hive.metastore}, or Iceberg's {@code iceberg.catalog.type}), and Floci's S3 at
     * {@code endpoint} in {@code region}, by path, with the HDFS of the cluster's warehouse through Hadoop's file
     * system; for {@code delta}, writes to S3, which the tutorial makes with only a metastore configured; and the
     * classification's properties after these, each in its place. Credentials come from the container's environment,
     * as neither file system has a setting for a session's token.
     */
    static Map<String, String> catalog(String name, Map<String, String> classification, String metastoreHost,
                                       boolean metastoreTls, String endpoint, String region) {
        Map<String, String> catalog = new LinkedHashMap<>();
        catalog.put("connector.name", CONNECTORS.getOrDefault(name, name));
        if (LAKES.contains(name)) {
            String type = "iceberg".equals(name) ? classification.get("iceberg.catalog.type")
                    : classification.get("hive.metastore");
            if (GLUE.equalsIgnoreCase(type)) {
                catalog.put("iceberg".equals(name) ? "iceberg.catalog.type" : "hive.metastore", GLUE);
                catalog.put("hive.metastore.glue.region", region);
                catalog.put("hive.metastore.glue.endpoint-url", endpoint);
            } else if (type == null || "thrift".equalsIgnoreCase(type) || "hive_metastore".equalsIgnoreCase(type)) {
                catalog.put(METASTORE_URI, "thrift://" + metastoreHost + ":" + EmrClusterStorage.HIVE_METASTORE_PORT);
                if (metastoreTls) {
                    catalog.put("hive.metastore.thrift.client.ssl.enabled", "true");
                    catalog.put("hive.metastore.thrift.client.ssl.trust-certificate", METASTORE_CA);
                }
            }
            catalog.put("fs.native-s3.enabled", "true");
            catalog.put("fs.hadoop.enabled", "true");
            catalog.put("s3.endpoint", endpoint);
            catalog.put("s3.region", region);
            catalog.put("s3.path-style-access", "true");
        }
        if ("delta".equals(name)) {
            // The tutorial's INSERT INTO a table in S3, which Trino refuses there unless told it may.
            catalog.put("delta.enable-non-concurrent-writes", "true");
        }
        catalog.putAll(classification);
        return catalog;
    }

    /**
     * The files a cluster's {@code trino-password-authenticator} properties name ({@link #AUTHENTICATOR_FILES}), each
     * once, in their order: those whose path is absolute, as Trino's container has no folder of the cluster's own a
     * relative one would be in.
     */
    @Override
    public List<String> authenticatorFiles(Map<String, String> passwordAuthenticator) {
        return AUTHENTICATOR_FILES.stream().map(passwordAuthenticator::get)
                .filter(path -> path != null && path.trim().startsWith("/")).map(String::trim).distinct().toList();
    }
}
