package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A SQL query engine of the Presto line that Floci runs on a {@code docker} cluster whose {@code Applications} name it,
 * with its setting on: Trino ({@link EmrTrino}), and PrestoDB, its predecessor ({@link EmrPresto}). No AWS image carries one, so its coordinator runs on the primary node
 * from its project's image of the version the release's page in the Release Guide gives, in a container of its own that
 * shares the primary node's network, beside the cluster's Hive metastore, and a worker the same way on each of the core
 * and task nodes Floci runs, up to its setting. Its steps run its CLI, and clients outside the cluster reach it through
 * Floci on a host of the cluster's own. What one engine does otherwise than another is here; a container's entrypoint
 * writes the engine's files from the variables below, which every engine shares.
 */
interface EmrQueryEngine {

    /**
     * The port the coordinator listens on, on the primary node, unless the cluster's {@code <engine>-config} names
     * another: "By default, Amazon EMR configures the Presto web interface on the Presto coordinator to use port 8889
     * (for PrestoDB and Trino)".
     */
    int PORT = 8889;
    /**
     * The port the coordinator and workers serve HTTPS on with in-transit encryption, unless the cluster's
     * {@code <engine>-config} names another: "Presto on Amazon EMR uses port 8446 for internal HTTPS by default. The
     * port used for internal communication must be the same port used for client HTTPS access to the Presto
     * coordinator" (Release Guide, "Using SSL/TLS and configuring LDAPS with Presto"), {@code http-server.https.port}
     * 8446 for Trino's coordinator and workers from emr-6.1.0 (Management Guide, "Understanding in-transit
     * encryption").
     */
    int HTTPS_PORT = 8446;
    /**
     * A catalog's name as Floci takes it: the engine's own, letters, digits and underscores, which the entrypoint
     * passes as the name of a shell variable.
     */
    Pattern CATALOG_NAME = Pattern.compile("[a-z][a-z0-9_]*");
    /** The variables an engine's container's entrypoint writes its configuration, node and log properties from. */
    String CONFIG_VARIABLE = "FLOCI_ENGINE_CONFIG";
    String NODE_VARIABLE = "FLOCI_ENGINE_NODE";
    String LOG_VARIABLE = "FLOCI_ENGINE_LOG";
    /** The variables it writes its exchange manager and that manager's Hadoop configuration from, where it has one. */
    String EXCHANGE_VARIABLE = "FLOCI_ENGINE_EXCHANGE";
    String EXCHANGE_SITE_VARIABLE = "FLOCI_ENGINE_EXCHANGE_SITE";
    /** The variable it writes its password authenticator from. */
    String PASSWORD_AUTHENTICATOR_VARIABLE = "FLOCI_ENGINE_PASSWORD_AUTHENTICATOR";
    /** The prefix of the variables it writes its catalogs from, one each, the rest of whose name names it. */
    String CATALOG_PREFIX = "FLOCI_ENGINE_CATALOG_";
    /**
     * The variable it writes the certificate chain of the cluster's certificates from, which its catalogs trust in the
     * cluster's metastore where that serves TLS ({@link ClusterStorage.QueryEngine#metastoreTls}).
     */
    String METASTORE_CA_VARIABLE = "FLOCI_ENGINE_METASTORE_CA";
    /** The folder of the cluster's image that holds EMR's command for the engine's CLI ({@link #commandName}). */
    String COMMAND_FOLDER = "/usr/bin";

    /** The application's name, as the Release Guide's list of applications spells it, such as {@code Trino}. */
    String application();

    /**
     * What the names of the engine's classifications start with, such as {@code trino}: {@code <prefix>-config} changes
     * its {@code config.properties} and {@code <prefix>-connector-<catalog>} a catalog's properties.
     */
    String prefix();

    /**
     * The component label of the engine's containers on a cluster, which go with its nodes, and the last part of their
     * names, such as {@code emr-trino}.
     */
    String component();

    /**
     * The label under Floci's host name of the hosts clients outside the cluster reach the engine at, one per cluster
     * ({@link #address}).
     */
    String hostLabel();

    /**
     * Whether the engine has an exchange manager, which the cluster's {@code <prefix>-exchange-manager} makes, for its
     * fault-tolerant execution: Trino's ({@link EmrTrino#exchangeManager}).
     */
    boolean exchanges();

    /** The variable a step's CLI command reads the coordinator's address from. */
    String serverVariable();

    /**
     * An engine's container's entrypoint, the coordinator's or a worker's, which writes the engine's files from the
     * variables this interface names, then starts the engine as its image does.
     */
    String entrypoint();

    /**
     * What tells the engine's container is ready, a command run in it that takes no credentials, as a query would need
     * those of an engine that takes passwords, which Floci does not have.
     */
    List<String> readyCheck();

    /** The engine's CLI in its image, an executable jar, which the cluster's image takes. */
    String imageCli();

    /** Where the cluster's image keeps that jar. */
    String cli();

    /** The name of EMR's command for the CLI, in {@link #COMMAND_FOLDER} of the cluster's image. */
    String commandName();

    /** That command: the CLI to the cluster's coordinator, unless the step names a server of its own. */
    String command();

    /**
     * The coordinator's {@code config.properties}: a coordinator that runs the queries too only where the cluster has
     * no workers, on the cluster's {@link #port}, the cluster's {@code secret} for its nodes, and the cluster's
     * {@code <engine>-config} after Floci's.
     */
    Map<String, String> config(Map<String, String> classification, boolean withWorkers, String secret);

    /**
     * A worker's {@code config.properties}: no coordinator, finding it on the primary node named {@code primaryHost} at
     * {@code coordinatorPort}, the port the coordinator's {@code <engine>-config} gives it ({@link #port}), the
     * cluster's {@code secret}, and its node's {@code <engine>-config} after these.
     */
    Map<String, String> workerConfig(Map<String, String> classification, String primaryHost, int coordinatorPort,
                                     String secret);

    /**
     * A worker's {@code node.properties} additions: the address the other nodes reach it at, its node's {@code host},
     * then the cluster's {@code <engine>-node}, but the node's id, which must be every node's own.
     */
    Map<String, String> workerNode(Map<String, String> classification, String host);

    /**
     * The engine's catalogs, by name, for {@code connectors}, the cluster's {@code <engine>-connector-<catalog>}
     * classifications' properties by catalog: their metastore on the primary node, at {@code metastoreHost}, over TLS
     * where it serves it ({@code metastoreTls}) and the engine reaches it so, and Floci's S3 and Glue at
     * {@code endpoint} in {@code region}.
     */
    Map<String, Map<String, String>> catalogs(Map<String, Map<String, String>> connectors, String metastoreHost,
                                              boolean metastoreTls, String endpoint, String region);

    /**
     * Why the engine does not run with {@code config}, the cluster's {@code <engine>-config} properties, as it would
     * not keep what they ask for; null where it runs, as Trino always does.
     */
    default String refusal(Map<String, String> config) {
        return null;
    }

    /**
     * The files a cluster's {@code <engine>-password-authenticator} properties name, each once, in their order: those
     * whose path is absolute, as the engine's container has no folder of the cluster's own a relative one would be in.
     */
    List<String> authenticatorFiles(Map<String, String> passwordAuthenticator);

    /**
     * The image the engine runs from for a release: {@code template} with the release's version of the engine for
     * {@code %s}, as its page in the Release Guide gives it without AWS's build suffix, or {@code template} itself when
     * it has no {@code %s}. Null for a release whose version Floci does not know, which then runs no engine.
     */
    default String image(String template, String releaseLabel) {
        if (template == null || template.isBlank()) {
            return null;
        }
        if (!template.contains("%s")) {
            return template;
        }
        return EmrReleaseCatalog.applicationVersion(releaseLabel, application())
                .map(version -> template.formatted(version))
                .orElse(null);
    }

    /**
     * The address clients outside the cluster reach its engine at, through Floci at {@code baseUrl}: a host of the
     * cluster's own under {@link #hostLabel}, as EMR's clients reach the primary node's.
     */
    default String address(String baseUrl, String clusterId) {
        return EmrClusterHostRoutes.address(hostLabel(), baseUrl, clusterId);
    }

    /**
     * The engine's {@code config.properties} settings with in-transit encryption, on {@code port}, with the primary
     * node's {@code stores}, the primary node named {@code primaryHost} ({@link #httpsSettings}).
     */
    Map<String, String> tls(String primaryHost, int port, EmrTlsCertificates.Stores stores);

    /** Every engine Floci runs. */
    static List<EmrQueryEngine> all() {
        return List.of(EmrTrino.ENGINE, EmrPresto.ENGINE);
    }

    /**
     * The port the engine listens on: the {@code http-server.http.port} of the cluster's {@code <engine>-config}, or
     * EMR's, as for one that names no port, which the engine refuses as it starts, saying so in its log.
     */
    static int port(Map<String, String> config) {
        return EmrSparkSteps.port(config.get("http-server.http.port"), PORT);
    }

    /**
     * The port the engine serves clients on: where it serves HTTPS ({@code tls}), the {@code http-server.https.port} of
     * the cluster's {@code <engine>-config}, or {@link #HTTPS_PORT}; else its {@link #port(Map)}.
     */
    static int port(Map<String, String> config, boolean tls) {
        return tls ? EmrSparkSteps.port(config.get("http-server.https.port"), HTTPS_PORT) : port(config);
    }

    /** The address a step's CLI reaches the coordinator at, on the primary node named {@code host}. */
    static String server(String host, int port) {
        return server(host, port, false);
    }

    /** The same, over HTTPS where the engine serves it ({@code tls}). */
    static String server(String host, int port, boolean tls) {
        return (tls ? "https://" : "http://") + host + ":" + port;
    }

    /**
     * An engine's {@code config.properties} settings with in-transit encryption, as EMR "Sets http-server.http.enabled
     * to false on all nodes, which disables HTTP in favor of HTTPS" and "Sets http-server.https.* values" (Release
     * Guide, "Using SSL/TLS and configuring LDAPS with Presto"), and its "internal communication between the ...
     * coordinator and workers uses TLS" (Management Guide, "Understanding in-transit encryption"): HTTPS alone on
     * {@code port}, with the node's key store, and the nodes reaching each other over it with that key store and the
     * node's trust store, in the engine's {@code trustStorePath} and {@code trustStorePassword}, where the cluster's
     * certificates give one, else Java's own authorities, as the node's Hadoop trusts; the coordinator found at the
     * primary node's name, which the cluster's certificates are for.
     */
    static Map<String, String> httpsSettings(String primaryHost, int port, EmrTlsCertificates.Stores stores,
                                             String trustStorePath, String trustStorePassword) {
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
            tls.put(trustStorePath, EmrTlsCertificates.TRUST_STORE);
            tls.put(trustStorePassword, stores.trustPassword());
        }
        tls.put("discovery.uri", server(primaryHost, port, true));
        return tls;
    }

    /**
     * A node's {@code node.properties}: the address the other nodes, and the node itself, reach it at, its node's
     * {@code host}, which the engine would otherwise pick from the node's addresses, link-local ones and those of
     * other networks among them, and IP addresses, which the cluster's certificates are not for; then the cluster's
     * {@code <engine>-node}. A worker's ({@link #workerNode}), and the coordinator's with in-transit encryption.
     */
    static Map<String, String> addressedNode(Map<String, String> classification, String host) {
        Map<String, String> node = new LinkedHashMap<>();
        node.put("node.internal-address", host);
        node.putAll(classification);
        return node;
    }

    /**
     * EMR's command for the engine's CLI, the executable jar {@code cli}: on the image's Java 17, which a release whose
     * default is Java 8 has besides, to the cluster's coordinator, whose address {@code serverVariable} holds, unless
     * the step names a server of its own. Over HTTPS it trusts the node's trust store, its path and password read from
     * the Hadoop configuration's ssl-server.xml with the Release Guide's own commands for a HiveServer2 client on the
     * primary node ("In-transit encryption in HiveServer2"), as the Management Guide's examples run {@code trino-cli}
     * on a cluster with in-transit encryption naming no server or trust store ("Using LDAP authentication with
     * Trino"), and its self-signed certificate goes in trustedCertificates.pem for the cluster's clients to trust
     * ("Using PEM certificates"); where the cluster's certificates give no trust store, it trusts Java's own
     * authorities, and where the step names a trust store of its own, that one, as the CLI takes each option once.
     * "PrestoDB and Trino both use the same command line executable, presto-cli", PrestoDB's with the same trust store
     * options (PrestoDB 0.287's ClientOptions).
     */
    static String cliCommand(String cli, String serverVariable) {
        return """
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
                """.formatted(cli, serverVariable, PORT, EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml");
    }

    /** {@code properties} as the lines of a Java properties file, in their order. */
    static String properties(Map<String, String> properties) {
        return properties.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining("\n"));
    }
}
