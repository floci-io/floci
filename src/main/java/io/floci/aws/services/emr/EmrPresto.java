package io.floci.aws.services.emr;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * PrestoDB on a {@code docker} cluster whose {@code Applications} name Presto, with
 * {@code floci.services.emr.presto.enabled} on: "Presto, the previous version of Trino, is still available for use with
 * Amazon EMR", as {@code presto-coordinator} on the primary node and {@code presto-worker} on the core and task nodes.
 * No AWS image carries it, so it runs from the Presto project's image of the version the release's page in the Release
 * Guide gives, as Trino does ({@link EmrQueryEngine}). "Trino and Presto can't run simultaneously on the same cluster";
 * a cluster that names both runs Trino. It listens on 8889, "for PrestoDB and Trino", unless the cluster's
 * {@code presto-config} sets {@code http-server.http.port}; that classification "Change[s] values in Presto's
 * config.properties file", {@code presto-node} its {@code node.properties}, {@code presto-log} its
 * {@code log.properties}, {@code presto-env} its {@code presto-env.sh}, {@code presto-password-authenticator} its
 * {@code password-authenticator.properties} and each {@code presto-connector-<catalog>} a catalog's. Its steps run
 * {@code presto-cli}, as "PrestoDB and Trino both use the same command line executable, presto-cli". PrestoDB has no
 * exchange manager, and its nodes sign nothing to each other unless the cluster's {@code presto-config} turns on
 * {@code internal-communication.jwt.enabled}, with a secret of its own. With in-transit encryption its nodes serve
 * HTTPS alone ({@link #tls}). It authenticates a client only over its own HTTPS, and there checks every request against
 * the cluster's authenticator, its own nodes' calls to each other included, which it has no credentials for, so its
 * nodes never find each other; over HTTP it lets every request in, Floci's TLS included (both measured on PrestoDB
 * 0.287). So it does not run where the cluster asks it to authenticate ({@link #refusal}).
 */
final class EmrPresto implements EmrQueryEngine {

    /** PrestoDB, the one engine of this class. */
    static final EmrPresto ENGINE = new EmrPresto();
    /** The application's name, as the Release Guide's list of applications spells it. */
    static final String APPLICATION = "Presto";
    /** The component label of a cluster's PrestoDB containers. */
    static final String COMPONENT = "emr-presto";
    /** The label under Floci's host name of the hosts clients outside the cluster reach a cluster's PrestoDB at. */
    static final String HOST_LABEL = "emr-presto";
    /** The variable a step's {@code presto-cli} reads the coordinator's address from. */
    static final String SERVER_VARIABLE = "FLOCI_PRESTO_SERVER";
    /** PrestoDB's CLI in its image, an executable jar, which the cluster's image takes. */
    static final String IMAGE_CLI = "/opt/presto-cli";
    /** Where the cluster's image keeps that jar. */
    static final String CLI = "/usr/lib/presto/presto-cli";
    /** The name of EMR's {@code presto-cli} command, in {@link #COMMAND_FOLDER}. */
    static final String COMMAND_NAME = "presto-cli";
    /** EMR's {@code presto-cli} ({@link EmrQueryEngine#cliCommand}). */
    static final String COMMAND = EmrQueryEngine.cliCommand(CLI, SERVER_VARIABLE);
    /** The folder of PrestoDB's configuration in its image. */
    static final String ETC = "/opt/presto-server/etc";
    /**
     * A PrestoDB container's entrypoint, the coordinator's or a worker's: its configuration, as Floci gives it; the
     * cluster's node and log properties after those of its image's own files, which a property given twice takes the
     * later of, but the image's {@code node.id}, its host name, whose dots PrestoDB refuses in a node's id ("is
     * malformed", measured on PrestoDB 0.287), so a node given no id is named after its host with hyphens instead; its
     * password authenticator, where the cluster gives one; a heap of 80% of its container's memory, as Trino's image
     * gives Trino, where PrestoDB's image fixes 1 GB; and the catalogs Floci gives it alone, as EMR's PrestoDB has the
     * catalogs the cluster configures; then PrestoDB, as its image starts it.
     */
    static final String ENTRYPOINT = "printf '%s\\n' \"$" + CONFIG_VARIABLE + "\" > " + ETC + "/config.properties"
            + " && sed -i '/^node\\.id=/d' " + ETC + "/node.properties"
            + " && { [ -z \"$" + NODE_VARIABLE + "\" ] || printf '\\n%s\\n' \"$" + NODE_VARIABLE + "\""
            + " >> " + ETC + "/node.properties; }"
            + " && { [ -z \"$" + LOG_VARIABLE + "\" ] || printf '\\n%s\\n' \"$" + LOG_VARIABLE + "\""
            + " >> " + ETC + "/log.properties; }"
            + " && { [ -z \"$" + PASSWORD_AUTHENTICATOR_VARIABLE + "\" ] || printf '%s\\n' \"$"
            + PASSWORD_AUTHENTICATOR_VARIABLE + "\" > " + ETC + "/password-authenticator.properties; }"
            + " && sed -i 's/^-Xmx.*/-XX:MaxRAMPercentage=80/' " + ETC + "/jvm.config"
            + " && rm -f " + ETC + "/catalog/*.properties"
            + " && for catalog in ${!" + CATALOG_PREFIX + "@}; do printf '%s\\n' \"${!catalog}\""
            + " > \"" + ETC + "/catalog/${catalog#" + CATALOG_PREFIX + "}.properties\" || exit; done"
            + " && { grep -q '^node\\.id=' " + ETC + "/node.properties"
            + " || printf '\\nnode.id=%s\\n' \"${HOSTNAME//./-}\" >> " + ETC + "/node.properties; }"
            + " && exec /opt/presto-server/bin/launcher run";
    /**
     * What tells the PrestoDB container is ready: PrestoDB's {@code /v1/info}, which takes no credentials, says it is
     * no longer starting, on the port its {@code config.properties} names, as its image has no health check of its own;
     * where that turns HTTP off, over HTTPS on its HTTPS port, taking the certificate as it is, as Trino's image's own
     * health check does, the certificate being for the node's name and not {@code localhost}.
     */
    static final List<String> READY_CHECK = List.of("bash", "-c",
            "config=" + ETC + "/config.properties;"
                    + " if [ \"$(sed -n 's/^http-server\\.http\\.enabled=//p' \"$config\" | tail -n 1)\" = false ];"
                    + " then url=\"https://localhost:$(sed -n 's/^http-server\\.https\\.port=//p' \"$config\""
                    + " | tail -n 1)\";"
                    + " else port=$(sed -n 's/^http-server\\.http\\.port=//p' \"$config\" | tail -n 1);"
                    + " url=\"http://localhost:${port:-" + PORT + "}\"; fi;"
                    + " curl -sfk -m 5 \"$url/v1/info\" | grep -q '\"starting\":false'");
    /** The properties of PrestoDB's password authenticators that name a file: the {@code file} one's password file. */
    static final List<String> AUTHENTICATOR_FILES = List.of("file.password-file");
    /** The catalog every PrestoDB cluster has. */
    static final String HIVE = "hive";

    /**
     * Why PrestoDB does not run where the cluster's {@code presto-config} names an
     * {@code http-server.authentication.type}: it would let every client in, with no password or a wrong one.
     */
    static final String NO_AUTHENTICATION = "PrestoDB authenticates a client only over its own HTTPS, where it refuses"
            + " its own nodes' calls to each other, which it has no credentials for, and lets every request in over"
            + " HTTP, so Floci does not run it with the http-server.authentication.type of the cluster's presto-config";

    private static final String GLUE = "glue";
    private static final String NODE_ID = "node.id";
    // The catalogs of EMR's classifications whose connector PrestoDB names otherwise; the others are named as theirs.
    private static final Map<String, String> CONNECTORS = Map.of(HIVE, "hive-hadoop2");
    // The catalogs whose tables are in S3, their metadata in a Hive metastore or the Glue Data Catalog.
    private static final Set<String> LAKES = Set.of(HIVE, "delta", "hudi", "iceberg");

    private EmrPresto() {
    }

    @Override
    public String application() {
        return APPLICATION;
    }

    @Override
    public String prefix() {
        return "presto";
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
        return false;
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
     * The coordinator's {@code config.properties}: a coordinator that runs the queries too only where the cluster has
     * no workers, on its {@link #port}, with PrestoDB's discovery server, which its workers announce themselves to, at
     * that port unless the cluster's {@code presto-config} names another; and that classification's properties after
     * these, each in its place. PrestoDB takes the scheme a client reached it over from {@code X-Forwarded-Proto} with
     * no setting, and refuses Trino's {@code http-server.process-forwarded}; {@code secret} it has no use for.
     */
    @Override
    public Map<String, String> config(Map<String, String> classification, boolean withWorkers, String secret) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("coordinator", "true");
        config.put("node-scheduler.include-coordinator", String.valueOf(!withWorkers));
        config.put("http-server.http.port", String.valueOf(PORT));
        config.put("discovery-server.enabled", "true");
        config.put("discovery.uri", "http://localhost:" + EmrQueryEngine.port(classification));
        config.putAll(classification);
        return config;
    }

    /**
     * A worker's {@code config.properties}: no coordinator, on the cluster's {@link #port}, finding the coordinator's
     * discovery server on the primary node named {@code primaryHost} at that port, and the cluster's
     * {@code presto-config} after these.
     */
    @Override
    public Map<String, String> workerConfig(Map<String, String> classification, String primaryHost, int coordinatorPort,
                                            String secret) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("coordinator", "false");
        config.put("http-server.http.port", String.valueOf(PORT));
        config.put("discovery.uri", EmrQueryEngine.server(primaryHost, coordinatorPort));
        config.putAll(classification);
        return config;
    }

    /**
     * PrestoDB's {@link EmrQueryEngine#httpsSettings}, its trust store in
     * {@code internal-communication.https.trust-store-path} and {@code trust-store-password}, as PrestoDB names them
     * (PrestoDB 0.287's InternalCommunicationConfig). It makes no certificates of its own for its nodes.
     */
    @Override
    public Map<String, String> tls(String primaryHost, int port, EmrTlsCertificates.Stores stores) {
        return EmrQueryEngine.httpsSettings(primaryHost, port, stores, "internal-communication.https.trust-store-path",
                "internal-communication.https.trust-store-password");
    }

    /**
     * A worker's {@code node.properties} additions: its {@link EmrQueryEngine#addressedNode}, then the cluster's
     * {@code presto-node}, but a {@code node.id}, which must be every node's own: that one is the coordinator's, and
     * the entrypoint names a worker after its node's host.
     */
    @Override
    public Map<String, String> workerNode(Map<String, String> classification, String host) {
        Map<String, String> node = EmrQueryEngine.addressedNode(classification, host);
        node.remove(NODE_ID);
        return node;
    }

    /**
     * PrestoDB's catalogs, by name: {@code hive}, then each that {@code connectors}, the cluster's
     * {@code presto-connector-<catalog>} classifications' properties by catalog, name (see {@link #catalog}). They
     * reach the metastore without TLS, whatever {@code metastoreTls} says, as PrestoDB has no TLS client for a
     * metastore (EmrService#HIVE_METASTORE_SSL).
     */
    @Override
    public Map<String, Map<String, String>> catalogs(Map<String, Map<String, String>> connectors, String metastoreHost,
                                                     boolean metastoreTls, String endpoint, String region) {
        Map<String, Map<String, String>> catalogs = new LinkedHashMap<>();
        catalogs.put(HIVE, catalog(HIVE, connectors.getOrDefault(HIVE, Map.of()), metastoreHost, endpoint, region));
        connectors.forEach((name, classification) -> catalogs.computeIfAbsent(name,
                catalog -> catalog(catalog, classification, metastoreHost, endpoint, region)));
        return catalogs;
    }

    /**
     * A catalog: the connector of its name, PrestoDB's {@code hive-hadoop2} for {@code hive}; for {@code hive},
     * {@code delta}, {@code hudi} and {@code iceberg}, the cluster's metastore on the primary node, at
     * {@code metastoreHost}, or Floci's Glue where the classification says {@code glue} ({@code hive.metastore}), and
     * Floci's S3 at {@code endpoint} in {@code region}, by path; and the classification's properties after these, each
     * in its place. Credentials come from the container's environment, which PrestoDB reads where no property names
     * any (measured on PrestoDB 0.287).
     */
    static Map<String, String> catalog(String name, Map<String, String> classification, String metastoreHost,
                                       String endpoint, String region) {
        Map<String, String> catalog = new LinkedHashMap<>();
        catalog.put("connector.name", CONNECTORS.getOrDefault(name, name));
        if (LAKES.contains(name)) {
            String type = classification.get("hive.metastore");
            if (GLUE.equalsIgnoreCase(type)) {
                catalog.put("hive.metastore", GLUE);
                catalog.put("hive.metastore.glue.region", region);
                catalog.put("hive.metastore.glue.endpoint-url", endpoint);
            } else if (type == null || "thrift".equalsIgnoreCase(type)) {
                catalog.put("hive.metastore.uri", "thrift://" + metastoreHost + ":"
                        + EmrClusterStorage.HIVE_METASTORE_PORT);
            }
            catalog.put("hive.s3.endpoint", endpoint);
            catalog.put("hive.s3.path-style-access", "true");
            catalog.put("hive.s3.ssl.enabled", String.valueOf(endpoint.startsWith("https://")));
        }
        catalog.putAll(classification);
        return catalog;
    }

    /**
     * {@link #NO_AUTHENTICATION} where the cluster's {@code presto-config} asks for any authentication, as a cluster
     * that configures it means to keep out who has no password, which PrestoDB would let in over Floci.
     */
    @Override
    public String refusal(Map<String, String> config) {
        String type = config.get("http-server.authentication.type");
        return type != null && !type.isBlank() ? NO_AUTHENTICATION : null;
    }

    @Override
    public List<String> authenticatorFiles(Map<String, String> passwordAuthenticator) {
        return AUTHENTICATOR_FILES.stream().map(passwordAuthenticator::get)
                .filter(path -> path != null && path.trim().startsWith("/")).map(String::trim).distinct().toList();
    }
}
