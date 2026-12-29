package io.floci.aws.services.emr;

import io.floci.aws.services.emrserverless.EmrServerlessSparkRunner;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// It names Trino's port, localhost:8889, and opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EmrTrinoTest {

    private static final EmrQueryEngine TRINO = EmrTrino.ENGINE;

    private static final String ENDPOINT = "http://floci:4566";
    private static final String SERVER = "http://ip-10-0-0-1.ec2.internal:8889";
    private static final String PRIMARY = "ip-10-0-0-1.ec2.internal";
    private static final String NAMENODE = EmrTrino.namenode(PRIMARY);

    @Test
    void theImageIsOfTheTrinoTheReleaseShips() {
        assertEquals("trinodb/trino:446", TRINO.image("trinodb/trino:%s", "emr-7.5.0"));
        assertEquals("trinodb/trino:479", TRINO.image("trinodb/trino:%s", "emr-7.14.0"));
        // The AWS runtime for Apache Spark ships none, and a release Floci does not list has no version.
        assertNull(TRINO.image("trinodb/trino:%s", "emr-spark-8.0.0"));
        assertNull(TRINO.image("trinodb/trino:%s", "emr-9.9.9"));
        // An image with no %s serves every release.
        assertEquals("registry.internal/trino:446", TRINO.image("registry.internal/trino:446", "emr-9.9.9"));
    }

    @Test
    void theHiveCatalogIsTheClustersMetastoreOnFlocisS3() {
        Map<String, String> catalog = EmrTrino.catalog("hive", Map.of(), "localhost", false, ENDPOINT, "us-east-1");

        assertEquals(List.of("connector.name=hive", "hive.metastore.uri=thrift://localhost:9083",
                "fs.native-s3.enabled=true", "fs.hadoop.enabled=true", "s3.endpoint=" + ENDPOINT,
                "s3.region=us-east-1", "s3.path-style-access=true"),
                List.of(EmrQueryEngine.properties(catalog).split("\n")));
    }

    @Test
    void theHiveCatalogIsFlocisGlueWhenTheClassificationSaysSoItsOwnPropertiesWinning() {
        Map<String, String> classification = new LinkedHashMap<>();
        classification.put("hive.metastore", "glue");
        classification.put("hive.metastore.glue.catalogid", "111122223333");
        classification.put("s3.path-style-access", "false");

        Map<String, String> catalog = EmrTrino.catalog("hive", classification, "localhost", false, ENDPOINT,
                "eu-west-1");

        assertEquals(List.of("connector.name=hive", "hive.metastore=glue", "hive.metastore.glue.region=eu-west-1",
                "hive.metastore.glue.endpoint-url=" + ENDPOINT, "fs.native-s3.enabled=true",
                "fs.hadoop.enabled=true", "s3.endpoint=" + ENDPOINT, "s3.region=eu-west-1",
                "s3.path-style-access=false", "hive.metastore.glue.catalogid=111122223333"),
                List.of(EmrQueryEngine.properties(catalog).split("\n")));
    }

    @Test
    void deltaIsTrinosDeltaLakeConnectorOnTheClustersMetastoreAsTheGuidesTutorialHasIt() {
        // "trino-connector-delta" with "hive.metastore.uri":"thrift://localhost:9083" and no connector of its own.
        Map<String, String> catalog = EmrTrino.catalog("delta", Map.of("hive.metastore.uri",
                "thrift://localhost:9083"), "localhost", false, ENDPOINT, "us-east-1");

        assertEquals("delta_lake", catalog.get("connector.name"));
        assertEquals("thrift://localhost:9083", catalog.get("hive.metastore.uri"));
        assertEquals(ENDPOINT, catalog.get("s3.endpoint"));
        // Its INSERT INTO a table in S3, which Trino makes only so; the classification may say otherwise.
        assertEquals("true", catalog.get("delta.enable-non-concurrent-writes"));
        assertEquals("false", EmrTrino.catalog("delta", Map.of("delta.enable-non-concurrent-writes", "false"),
                "localhost", false, ENDPOINT, "us-east-1").get("delta.enable-non-concurrent-writes"));
    }

    @Test
    void icebergIsOnFlocisGlueWithItsCatalogTypeGlueElseOnTheClustersMetastore() {
        Map<String, String> glue = EmrTrino.catalog("iceberg", Map.of("connector.name", "iceberg",
                "iceberg.catalog.type", "glue"), "localhost", false, ENDPOINT, "us-east-1");
        Map<String, String> metastore = EmrTrino.catalog("iceberg", Map.of("connector.name", "iceberg"), "localhost",
                false, ENDPOINT, "us-east-1");
        Map<String, String> rest = EmrTrino.catalog("iceberg", Map.of("iceberg.catalog.type", "rest"), "localhost",
                false, ENDPOINT, "us-east-1");

        assertEquals("glue", glue.get("iceberg.catalog.type"));
        assertEquals(ENDPOINT, glue.get("hive.metastore.glue.endpoint-url"));
        assertEquals("us-east-1", glue.get("hive.metastore.glue.region"));
        assertNull(glue.get("hive.metastore.uri"));
        // Trino's Iceberg catalog is a Hive metastore by default.
        assertEquals("thrift://localhost:9083", metastore.get("hive.metastore.uri"));
        assertNull(metastore.get("hive.metastore.glue.endpoint-url"));
        // Another kind of catalog is the classification's alone, on Floci's S3.
        assertNull(rest.get("hive.metastore.uri"));
        assertNull(rest.get("hive.metastore.glue.endpoint-url"));
        assertEquals(ENDPOINT, rest.get("s3.endpoint"));
    }

    @Test
    void aCatalogNotInS3IsItsConnectorAndTheClassificationsPropertiesAlone() {
        assertEquals(Map.of("connector.name", "tpch"),
                EmrTrino.catalog("tpch", Map.of(), "localhost", false, ENDPOINT, "us-east-1"));
        assertEquals(Map.of("connector.name", "raptor_legacy"), EmrTrino.catalog("raptor", Map.of(), "localhost", false,
                ENDPOINT, "us-east-1"));
        assertEquals(Map.of("connector.name", "postgresql", "connection-url", "jdbc:postgresql://db:5432/app"),
                EmrTrino.catalog("postgresql", Map.of("connection-url", "jdbc:postgresql://db:5432/app"), "localhost",
                        false, ENDPOINT, "us-east-1"));
    }

    @Test
    void theCatalogsAreHiveThenEachTheClusterConfigures() {
        Map<String, Map<String, String>> connectors = new LinkedHashMap<>();
        connectors.put("tpch", Map.of());
        connectors.put("hive", Map.of("hive.metastore", "glue"));

        Map<String, Map<String, String>> catalogs = TRINO.catalogs(connectors, "localhost", false, ENDPOINT,
                "us-east-1");

        assertEquals(List.of("hive", "tpch"), List.copyOf(catalogs.keySet()));
        assertEquals("glue", catalogs.get("hive").get("hive.metastore"));
        assertEquals(List.of("hive"),
                List.copyOf(TRINO.catalogs(Map.of(), "localhost", false, ENDPOINT, "us-east-1").keySet()));
    }

    @Test
    void theCoordinatorRunsTheQueriesTooOnEmrsPortOrTheOneTrinoConfigNames() {
        // Clients through Floci reach it on a host of the cluster's own, over the scheme they used, and EMR
        // "automatically configures a shared secret key for secure internal communication between cluster nodes".
        assertEquals(List.of("coordinator=true", "node-scheduler.include-coordinator=true",
                "http-server.http.port=8889", "discovery.uri=http://localhost:8889",
                "http-server.process-forwarded=true", "internal-communication.shared-secret=s3cret"),
                List.of(EmrQueryEngine.properties(TRINO.config(Map.of(), false, "s3cret")).split("\n")));
        // "To change the port, use the presto-config configuration classification to set the http-server.http.port
        // property", trino-config for Trino: its discovery follows.
        Map<String, String> moved = TRINO.config(Map.of("http-server.http.port", "8890",
                "query.max-memory", "1GB"), false, "s3cret");
        assertEquals(List.of("coordinator=true", "node-scheduler.include-coordinator=true",
                "http-server.http.port=8890", "discovery.uri=http://localhost:8890",
                "http-server.process-forwarded=true", "internal-communication.shared-secret=s3cret",
                "query.max-memory=1GB"),
                List.of(EmrQueryEngine.properties(moved).split("\n")));
        assertEquals(8890, EmrQueryEngine.port(moved));
        assertEquals(8889, EmrQueryEngine.port(Map.of("http-server.http.port", "eighty")));
        // No port either, which the engine refuses as it starts: the primary node publishes EMR's in its place.
        assertEquals(8889, EmrQueryEngine.port(Map.of("http-server.http.port", "70000")));
        assertEquals(8889, EmrQueryEngine.port(Map.of("http-server.http.port", "0")));
        assertEquals("http://ip-10-0-0-1.ec2.internal:8890", EmrQueryEngine.server("ip-10-0-0-1.ec2.internal", 8890));
        // Its image's own health check, which asks the port config.properties names, without credentials.
        assertEquals(List.of("/usr/lib/trino/bin/health-check"), EmrTrino.READY_CHECK);
    }

    @Test
    void aCoordinatorWithWorkersLeavesTheQueriesToThem() {
        // Trino's deployment guide: a coordinator of a cluster with workers runs none of their work, as AWS's
        // "coordinator-worker model, where each component has a specialized role in query execution" has it.
        assertEquals("false", TRINO.config(Map.of(), true, "s3cret").get("node-scheduler.include-coordinator"));
        // The cluster's trino-config says otherwise, if it does.
        assertEquals("true", TRINO.config(Map.of("node-scheduler.include-coordinator", "true"), true, "s3cret")
                .get("node-scheduler.include-coordinator"));
    }

    @Test
    void aSharedSecretTheClusterGivesIsTrinosOwn() {
        // "you can override the configuration with your own secret key", on every node.
        Map<String, String> own = Map.of("internal-communication.shared-secret", "mine");

        assertEquals("mine", TRINO.config(own, true, "s3cret").get(EmrTrino.SHARED_SECRET));
        assertEquals("mine", TRINO.workerConfig(own, PRIMARY, 8889, "s3cret").get(EmrTrino.SHARED_SECRET));
    }

    @Test
    void aWorkerFindsTheCoordinatorOnThePrimaryNodeAndTakesTheClustersTrinoConfig() {
        assertEquals(List.of("coordinator=false", "http-server.http.port=8889",
                "discovery.uri=http://ip-10-0-0-1.ec2.internal:8889", "internal-communication.shared-secret=s3cret"),
                List.of(EmrQueryEngine.properties(TRINO.workerConfig(Map.of(), PRIMARY, 8889, "s3cret")).split("\n")));
        // "configuration properties must be set on the coordinator and all worker nodes": a port of the cluster's own
        // is every node's, the coordinator's discovery with it; one its node's group gives it alone leaves the
        // coordinator where it is.
        Map<String, String> classification = new LinkedHashMap<>();
        classification.put("http-server.http.port", "8890");
        classification.put("query.max-memory-per-node", "512MB");
        assertEquals(List.of("coordinator=false", "http-server.http.port=8890",
                "discovery.uri=http://ip-10-0-0-1.ec2.internal:8890", "internal-communication.shared-secret=s3cret",
                "query.max-memory-per-node=512MB"),
                List.of(EmrQueryEngine.properties(TRINO.workerConfig(classification, PRIMARY, 8890, "s3cret"))
                        .split("\n")));
        assertEquals("http://ip-10-0-0-1.ec2.internal:8889",
                TRINO.workerConfig(classification, PRIMARY, 8889, "s3cret").get("discovery.uri"));
    }

    @Test
    void withInTransitEncryptionEveryNodeServesHttpsAloneAndReachesTheOthersWithItsStoresAtThePrimaryNodesName() {
        EmrTlsCertificates.Stores stores = new EmrTlsCertificates.Stores(new byte[0], new byte[0], Map.of(), Map.of(),
                "", "", "key-password", "trust-password");

        assertEquals(List.of("http-server.http.enabled=false", "http-server.https.enabled=true",
                "http-server.https.port=8446",
                "http-server.https.keystore.path=/usr/share/aws/emr/security/conf/keystore.jks",
                "http-server.https.keystore.key=key-password", "internal-communication.https.required=true",
                "internal-communication.https.keystore.path=/usr/share/aws/emr/security/conf/keystore.jks",
                "internal-communication.https.keystore.key=key-password",
                "internal-communication.https.truststore.path=/usr/share/aws/emr/security/conf/truststore.jks",
                "internal-communication.https.truststore.key=trust-password",
                "discovery.uri=https://ip-10-0-0-1.ec2.internal:8446"),
                List.of(EmrQueryEngine.properties(EmrTrino.tls(PRIMARY, 8446, stores)).split("\n")));
    }

    @Test
    void withoutATrustStoreTrinosNodesTrustJavasOwnAuthoritiesInEachOther() {
        EmrTlsCertificates.Stores stores = new EmrTlsCertificates.Stores(new byte[0], null, Map.of(), Map.of(), "",
                "", "key-password", null);

        Map<String, String> tls = EmrTrino.tls(PRIMARY, 9443, stores);

        assertTrue(tls.keySet().stream().noneMatch(name -> name.contains("truststore")), tls::toString);
        assertEquals("key-password", tls.get("internal-communication.https.keystore.key"));
        assertEquals("9443", tls.get("http-server.https.port"));
        assertEquals("https://ip-10-0-0-1.ec2.internal:9443", tls.get("discovery.uri"));
    }

    @Test
    void theCoordinatorWithInTransitEncryptionIsReachedAtThePrimaryNodesNameKeepingTheIdTheClusterGivesIt() {
        assertEquals(List.of("node.internal-address=ip-10-0-0-1.ec2.internal", "node.id=mine"),
                List.of(EmrQueryEngine.properties(EmrTrino.addressedNode(Map.of("node.id", "mine"), PRIMARY))
                        .split("\n")));
    }

    @Test
    void overHttpsTrinoListensOnEmrsPortForItElseTheOneTrinoConfigNames() {
        Map<String, String> config = Map.of("http-server.http.port", "8890", "http-server.https.port", "9443");

        assertEquals(8446, EmrQueryEngine.port(Map.of(), true));
        assertEquals(9443, EmrQueryEngine.port(config, true));
        assertEquals(8889, EmrQueryEngine.port(Map.of(), false));
        assertEquals(8890, EmrQueryEngine.port(config, false));
        assertEquals("https://ip-10-0-0-1.ec2.internal:8446", EmrQueryEngine.server(PRIMARY, 8446, true));
        assertEquals("http://ip-10-0-0-1.ec2.internal:8889", EmrQueryEngine.server(PRIMARY, 8889, false));
    }

    @Test
    void aWorkerIsReachedAtItsNodesHostTheClustersTrinoNodeAfter() {
        // Not at whichever of the node's addresses Trino would pick, a link-local one among them.
        assertEquals(List.of("node.internal-address=ip-10-0-0-2.ec2.internal", "node.environment=production"),
                List.of(EmrQueryEngine.properties(TRINO.workerNode(Map.of("node.environment", "production"),
                        "ip-10-0-0-2.ec2.internal")).split("\n")));
    }

    @Test
    void aNodeIdTheClusterGivesIsTheCoordinatorsAloneAsTrinoNeedsEveryNodesOwn() {
        Map<String, String> classification = new LinkedHashMap<>();
        classification.put("node.id", "coordinator-1");
        classification.put("node.environment", "production");

        // Each worker is then named after its node's host by the entrypoint, as a node given no id is.
        assertEquals(List.of("node.internal-address=ip-10-0-0-2.ec2.internal", "node.environment=production"),
                List.of(EmrQueryEngine.properties(TRINO.workerNode(classification, "ip-10-0-0-2.ec2.internal"))
                        .split("\n")));
    }

    @Test
    void aWorkersCatalogsReachTheMetastoreOnThePrimaryNode() {
        assertEquals("thrift://ip-10-0-0-1.ec2.internal:9083",
                TRINO.catalogs(Map.of(), PRIMARY, false, ENDPOINT, "us-east-1").get("hive").get("hive.metastore.uri"));
    }

    @Test
    void theFilesAPasswordAuthenticatorNamesAreItsAbsolutePathsEachOnce() {
        Map<String, String> ldap = new LinkedHashMap<>();
        ldap.put("password-authenticator.name", "ldap");
        ldap.put("ldap.url", "ldaps://ldap.example.com:636");
        ldap.put("ldap.ssl.truststore.path", " /etc/trino/ldap-truststore.pem ");
        ldap.put("ldap.ssl-trust-certificate", "/etc/trino/ldap-truststore.pem");
        ldap.put("ldap.ssl.keystore.path", "keys/ldap-key.pem");

        // The key store's path is relative, and the trust store named twice is one file.
        assertEquals(List.of("/etc/trino/ldap-truststore.pem"), TRINO.authenticatorFiles(ldap));
        assertEquals(List.of("/home/hadoop/password.db"), TRINO.authenticatorFiles(Map.of(
                "password-authenticator.name", "file", "file.password-file", "/home/hadoop/password.db")));
        assertEquals(List.of(), TRINO.authenticatorFiles(Map.of()));
    }

    @Test
    void theExchangeManagerSpoolsInTheClustersHdfsByDefaultAsEmrsDoesInTrinoExchange() {
        // "To use the default settings, set the following configuration:
        // { "Classification": "trino-exchange-manager" }"
        assertEquals(List.of("exchange-manager.name=hdfs",
                "exchange.base-directories=hdfs://ip-10-0-0-1.ec2.internal:8020/user/trino/trino-exchange/",
                "hdfs.config.resources=/etc/trino/exchange-core-site.xml"),
                List.of(EmrQueryEngine.properties(EmrTrino.exchangeManager(Map.of(), NAMENODE, ENDPOINT, "us-east-1"))
                        .split("\n")));
        // "Set exchange.use-local-hdfs to true. Set exchange.base-directories to the custom directory location in
        // HDFS", a property the Trino project's Trino does not take; the HDFS settings EMR lists go on.
        Map<String, String> custom = new LinkedHashMap<>();
        custom.put("exchange.use-local-hdfs", "true");
        custom.put("exchange.base-directories", "/exchange");
        custom.put("exchange.hdfs.block-size", "8MB");
        assertEquals(List.of("exchange-manager.name=hdfs",
                "exchange.base-directories=hdfs://ip-10-0-0-1.ec2.internal:8020/exchange",
                "hdfs.config.resources=/etc/trino/exchange-core-site.xml", "exchange.hdfs.block-size=8MB"),
                List.of(EmrQueryEngine.properties(EmrTrino.exchangeManager(custom, NAMENODE, ENDPOINT, "us-east-1"))
                        .split("\n")));
    }

    @Test
    void anExchangeManagerInS3SpoolsInFlocisS3ItsOwnPropertiesWinning() {
        Map<String, String> s3 = new LinkedHashMap<>();
        s3.put("exchange.base-directories", "s3://spool-a/exchange, s3://spool-b/exchange");
        s3.put("exchange.s3.path-style-access", "false");
        s3.put("exchange.sink-buffers-per-partition", "4");

        assertEquals(List.of("exchange-manager.name=filesystem",
                "exchange.base-directories=s3://spool-a/exchange,s3://spool-b/exchange",
                "exchange.s3.endpoint=" + ENDPOINT, "exchange.s3.region=eu-west-1",
                "exchange.s3.path-style-access=false", "exchange.sink-buffers-per-partition=4"),
                List.of(EmrQueryEngine.properties(EmrTrino.exchangeManager(s3, NAMENODE, ENDPOINT, "eu-west-1"))
                        .split("\n")));
    }

    @Test
    void clientsOutsideTheClusterReachItsTrinoOnAHostOfTheClustersOwnUnderFlocis() {
        assertEquals("http://j-2axxxxxxgaplf.emr-trino.localhost:4566",
                TRINO.address("http://localhost:4566", "j-2AXXXXXXGAPLF"));
        assertEquals("https://j-2axxxxxxgaplf.emr-trino.localhost.floci.io:4566",
                TRINO.address("https://localhost.floci.io:4566/", "j-2AXXXXXXGAPLF"));
    }

    @Test
    void theEntrypointWritesTheConfigurationNodeLogAndCatalogsFlociGivesAloneAndANodeIdTrinoTakes(@TempDir Path etc)
            throws Exception {
        String config = EmrQueryEngine.properties(TRINO.config(Map.of(), false, "s3cret"));
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put(EmrTrino.CONFIG_VARIABLE, config);
        environment.put(EmrTrino.NODE_VARIABLE, "node.environment=production");
        environment.put(EmrTrino.LOG_VARIABLE, "io.trino=DEBUG");
        environment.put(EmrTrino.CATALOG_PREFIX + "hive", "connector.name=hive");
        environment.put(EmrTrino.CATALOG_PREFIX + "iceberg", "connector.name=iceberg\niceberg.catalog.type=glue");

        runEntrypoint(etc, environment);

        // Floci's configuration, the cluster's shared secret in it.
        assertEquals(config + "\n", Files.readString(etc.resolve("config.properties")));
        try (Stream<Path> catalogs = Files.list(etc.resolve("catalog"))) {
            assertEquals(List.of("hive.properties", "iceberg.properties"),
                    catalogs.map(path -> path.getFileName().toString()).sorted().toList());
        }
        assertEquals("connector.name=hive\n", Files.readString(etc.resolve("catalog/hive.properties")));
        assertEquals("connector.name=iceberg\niceberg.catalog.type=glue\n",
                Files.readString(etc.resolve("catalog/iceberg.properties")));
        // The image's node and log properties, the classification's after them, which Trino takes the later of,
        // and an id Trino takes: letters, digits, hyphens and underscores, as the image's run-trino names none once
        // node.properties does.
        assertEquals("node.environment=docker\nnode.data-dir=/data/trino\n\nnode.environment=production\n"
                + "\nnode.id=ip-10-0-0-1-ec2-internal\n", Files.readString(etc.resolve("node.properties")));
        assertEquals("# Enable verbose logging from Trino\n#io.trino=DEBUG\n\nio.trino=DEBUG\n",
                Files.readString(etc.resolve("log.properties")));
    }

    @Test
    void theCatalogsOnTheClustersMetastoreReachItOverTlsTrustingTheClustersCertificateChainWhereItServesIt() {
        Map<String, Map<String, String>> connectors = new LinkedHashMap<>();
        connectors.put("delta", Map.of());
        connectors.put("hudi", Map.of());
        connectors.put("iceberg", Map.of());
        connectors.put("lake", Map.of("connector.name", "hive", "hive.metastore", "glue"));
        connectors.put("tpch", Map.of());
        connectors.put("own", Map.of("connector.name", "hive", "hive.metastore.thrift.client.ssl.enabled", "false"));

        Map<String, Map<String, String>> tls = TRINO.catalogs(connectors, "localhost", true, ENDPOINT, "us-east-1");
        Map<String, Map<String, String>> plain = TRINO.catalogs(connectors, "localhost", false, ENDPOINT,
                "us-east-1");

        for (String name : List.of("hive", "delta", "hudi", "iceberg")) {
            assertEquals("true", tls.get(name).get("hive.metastore.thrift.client.ssl.enabled"), name);
            assertEquals(EmrTrino.METASTORE_CA, tls.get(name).get("hive.metastore.thrift.client.ssl.trust-certificate"),
                    name);
            assertNull(plain.get(name).get("hive.metastore.thrift.client.ssl.enabled"), name);
        }
        // Nothing for a catalog on Glue, which Trino would refuse as a property it does not use, nor for one that is no
        // lake; and the classification's own wins.
        assertNull(tls.get("lake").get("hive.metastore.thrift.client.ssl.enabled"));
        assertEquals(Map.of("connector.name", "tpch"), tls.get("tpch"));
        assertEquals("false", tls.get("own").get("hive.metastore.thrift.client.ssl.enabled"));
    }

    @Test
    void theEntrypointWritesTheCertificateChainTheCatalogsTrustInTheMetastore(@TempDir Path etc) throws Exception {
        String chain = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";

        runEntrypoint(etc, Map.of(EmrTrino.METASTORE_CA_VARIABLE, chain));

        assertTrue(EmrTrino.METASTORE_CA.startsWith("/etc/trino/"));
        assertEquals(chain + "\n", Files.readString(etc.resolve(EmrTrino.METASTORE_CA.substring(
                "/etc/trino/".length()))));
    }

    @Test
    void aNodeIdTheClusterGivesIsTrinosOwn(@TempDir Path etc) throws Exception {
        runEntrypoint(etc, Map.of(EmrTrino.NODE_VARIABLE, "node.id=coordinator-1"));

        assertEquals("node.environment=docker\nnode.data-dir=/data/trino\n\nnode.id=coordinator-1\n",
                Files.readString(etc.resolve("node.properties")));
        // No trino-exchange-manager, no exchange manager, and no trino-password-authenticator, no password
        // authenticator; and no metastore over TLS, no certificate chain.
        assertFalse(Files.exists(etc.resolve("exchange-manager.properties")));
        assertFalse(Files.exists(etc.resolve("password-authenticator.properties")));
        assertFalse(Files.exists(etc.resolve(EmrTrino.METASTORE_CA.substring("/etc/trino/".length()))));
    }

    @Test
    void theEntrypointWritesThePasswordAuthenticatorTheClusterGives(@TempDir Path etc) throws Exception {
        String authenticator = "password-authenticator.name=file\nfile.password-file=/home/hadoop/password.db";

        runEntrypoint(etc, Map.of(EmrTrino.PASSWORD_AUTHENTICATOR_VARIABLE, authenticator));

        assertEquals(authenticator + "\n", Files.readString(etc.resolve("password-authenticator.properties")));
    }

    @Test
    void theEntrypointWritesTheExchangeManagerTheClusterGives(@TempDir Path etc) throws Exception {
        String exchange = EmrQueryEngine.properties(EmrTrino.exchangeManager(Map.of(), NAMENODE, ENDPOINT,
                "us-east-1"));

        runEntrypoint(etc, Map.of(EmrTrino.EXCHANGE_VARIABLE, exchange, EmrTrino.EXCHANGE_SITE_VARIABLE,
                EmrTrino.exchangeSite(NAMENODE)));

        assertEquals(exchange + "\n", Files.readString(etc.resolve("exchange-manager.properties")));
        // The Hadoop configuration its hdfs.config.resources names, the cluster's NameNode its default file system.
        assertEquals("<configuration><property><name>fs.defaultFS</name>"
                + "<value>hdfs://ip-10-0-0-1.ec2.internal:8020</value></property></configuration>\n",
                Files.readString(etc.resolve("exchange-core-site.xml")));
    }

    @Test
    void anImageOfTheClustersOwnKeepsItsNodeAndLogSettingsWhereTheClusterGivesNone(@TempDir Path etc)
            throws Exception {
        // trino.image may name an image whose files differ from the Trino project's.
        Files.writeString(etc.resolve("node.properties"), "node.environment=staging\nnode.data-dir=/var/lib/trino");
        Files.writeString(etc.resolve("log.properties"), "io.trino=WARN\n");
        Files.writeString(etc.resolve("password-authenticator.properties"), "password-authenticator.name=ldap\n");

        runEntrypoint(etc, Map.of(EmrTrino.NODE_VARIABLE, "", EmrTrino.LOG_VARIABLE, "",
                EmrTrino.PASSWORD_AUTHENTICATOR_VARIABLE, ""));

        // Its last line had no newline of its own.
        assertEquals("node.environment=staging\nnode.data-dir=/var/lib/trino\nnode.id=ip-10-0-0-1-ec2-internal\n",
                Files.readString(etc.resolve("node.properties")));
        assertEquals("io.trino=WARN\n", Files.readString(etc.resolve("log.properties")));
        assertEquals("password-authenticator.name=ldap\n",
                Files.readString(etc.resolve("password-authenticator.properties")));
    }

    // Runs the Trino container's entrypoint with environment, over an /etc/trino here as the Trino project's image
    // ships it, unless the test wrote its own files, its Trino left out, on the primary node's host name, which the
    // container shares.
    private static void runEntrypoint(Path etc, Map<String, String> environment) throws Exception {
        Files.createDirectories(etc.resolve("catalog"));
        Files.writeString(etc.resolve("catalog/tpcds.properties"), "connector.name=tpcds\n");
        if (!Files.exists(etc.resolve("node.properties"))) {
            Files.writeString(etc.resolve("node.properties"), "node.environment=docker\nnode.data-dir=/data/trino\n");
        }
        if (!Files.exists(etc.resolve("log.properties"))) {
            Files.writeString(etc.resolve("log.properties"), "# Enable verbose logging from Trino\n#io.trino=DEBUG\n");
        }
        String entrypoint = EmrTrino.ENTRYPOINT.replace("/etc/trino", etc.toString())
                .replace("exec /usr/lib/trino/bin/run-trino", "true");
        assertTrue(EmrTrino.ENTRYPOINT.endsWith("exec /usr/lib/trino/bin/run-trino"));
        ProcessBuilder builder = new ProcessBuilder("bash", "-c", entrypoint).redirectErrorStream(true);
        builder.environment().putAll(environment);
        builder.environment().put("HOSTNAME", "ip-10-0-0-1.ec2.internal");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
    }

    @Test
    void trinoCliReachesTheClustersCoordinatorUnlessTheStepNamesAServer(@TempDir Path folder) throws Exception {
        // A java that prints its arguments, one to a line, in place of the image's Java 17.
        Path java = folder.resolve("java");
        Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n");
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path command = folder.resolve("trino-cli");
        assertTrue(EmrTrino.COMMAND.contains("/usr/lib/jvm/jre-17/bin/java"));
        Files.writeString(command, EmrTrino.COMMAND.replace("/usr/lib/jvm/jre-17/bin/java", java.toString()));

        assertEquals(List.of("-jar", EmrTrino.CLI, "--server", SERVER, "--execute", "SHOW CATALOGS"),
                run(command, SERVER, "--execute", "SHOW CATALOGS"));
        assertEquals(List.of("-jar", EmrTrino.CLI, "--server", "localhost:8889", "--version"),
                run(command, null, "--version"));
        assertEquals(List.of("-jar", EmrTrino.CLI, "--server=http://other:8080", "--version"),
                run(command, SERVER, "--server=http://other:8080", "--version"));
        assertEquals(List.of("-jar", EmrTrino.CLI, "--execute", "SELECT 1", "--server", "http://other:8080"),
                run(command, SERVER, "--execute", "SELECT 1", "--server", "http://other:8080"));
    }

    @Test
    void overHttpsTrinoCliTrustsTheTrustStoreTheNodesSslServerNamesElseJavasOwnAuthorities(@TempDir Path folder)
            throws Exception {
        Path java = folder.resolve("java");
        Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n");
        Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        Path store = folder.resolve("truststore.jks");
        Files.writeString(store, "store");
        Path site = folder.resolve("ssl-server.xml");
        Map<String, String> server = new LinkedHashMap<>();
        server.put("ssl.server.keystore.location", "/usr/share/aws/emr/security/conf/keystore.jks");
        server.put("ssl.server.keystore.password", "key-password");
        server.put("ssl.server.truststore.location", store.toString());
        server.put("ssl.server.truststore.password", "trust-password");
        Files.write(site, EmrTlsCertificates.siteFile(server));
        String sslServer = EmrServerlessSparkRunner.HADOOP_CONF + "/ssl-server.xml";
        assertTrue(EmrTrino.COMMAND.contains(sslServer));
        Path command = folder.resolve("trino-cli");
        Files.writeString(command, EmrTrino.COMMAND.replace("/usr/lib/jvm/jre-17/bin/java", java.toString())
                .replace(sslServer, site.toString()));
        String https = "https://ip-10-0-0-1.ec2.internal:8446";

        assertEquals(List.of("-jar", EmrTrino.CLI, "--server", https, "--truststore-path", store.toString(),
                "--truststore-password", "trust-password", "--execute", "SELECT 1"),
                run(command, https, "--execute", "SELECT 1"));
        // Over HTTP it trusts nothing of the node's, as it needs nothing.
        assertEquals(List.of("-jar", EmrTrino.CLI, "--server", SERVER, "--execute", "SELECT 1"),
                run(command, SERVER, "--execute", "SELECT 1"));
        // A trust store the step names is the one it trusts, as the CLI takes each option once.
        assertEquals(List.of("-jar", EmrTrino.CLI, "--server", https, "--truststore-path", "/home/hadoop/mine.jks",
                "--truststore-password", "mine", "--execute", "SELECT 1"),
                run(command, https, "--truststore-path", "/home/hadoop/mine.jks", "--truststore-password", "mine",
                        "--execute", "SELECT 1"));
        // Where the certificates gave the node no trust store, Java's own authorities.
        server.remove("ssl.server.truststore.location");
        server.remove("ssl.server.truststore.password");
        Files.write(site, EmrTlsCertificates.siteFile(server));
        assertEquals(List.of("-jar", EmrTrino.CLI, "--server", https, "--execute", "SELECT 1"),
                run(command, https, "--execute", "SELECT 1"));
    }

    // What command passes its java, run with server as its FLOCI_TRINO_SERVER, unless that is null.
    private static List<String> run(Path command, String server, String... arguments)
            throws IOException, InterruptedException {
        List<String> line = new ArrayList<>(List.of("bash", command.toString()));
        line.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(line).redirectErrorStream(true);
        builder.environment().remove(EmrTrino.SERVER_VARIABLE);
        if (server != null) {
            builder.environment().put(EmrTrino.SERVER_VARIABLE, server);
        }
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
        return List.of(output.strip().split("\n"));
    }
}
