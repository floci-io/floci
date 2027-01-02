package io.floci.aws.services.floci.duck;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerReachableEndpoint;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class FlociDuckClientServiceTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void executeOmitsNullOutputPath() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/execute", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestBody.set(mapper.readTree(body));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        FlociDuckManager duckManager = mock(FlociDuckManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        when(duckManager.ensureReady()).thenReturn("http://localhost:" + server.getAddress().getPort());
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.hostname()).thenReturn(Optional.of("floci.internal"));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("127.0.0.1"));

        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));

        FlociDuckClient client = new FlociDuckClient(duckManager, config,
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), mapper);
        client.execute("CREATE VIEW example AS SELECT 1", "", null);

        assertEquals("CREATE VIEW example AS SELECT 1", requestBody.get().path("sql").asString());
        assertFalse(requestBody.get().has("output_s3_path"));
        assertFalse(requestBody.get().has("allowed_statement_types"), "floci-duck then admits a SELECT only");
    }

    @Test
    void requestsNameTheirStatementTypesTheHadoopS3SchemesAndTheToken() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Map<String, JsonNode> bodies = new ConcurrentHashMap<>();
        Map<String, String> authorizations = new ConcurrentHashMap<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        for (String path : List.of("/execute", "/query")) {
            server.createContext(path, exchange -> {
                bodies.put(path, mapper.readTree(exchange.getRequestBody().readAllBytes()));
                authorizations.put(path, String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
                byte[] response = "{\"status\": \"success\", \"rows\": []}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
        }
        server.start();

        FlociDuckClient client = clientOfServer(mapper, "duck-secret");
        client.execute("MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN DELETE", null, null, "111111111111",
                List.of("MERGE_INTO"));
        client.query("COPY (SELECT 1) TO 's3://b/k.parquet' (FORMAT PARQUET)", null, "111111111111",
                FlociDuckClient.COPY_STATEMENT);

        assertEquals("[\"MERGE_INTO\"]", bodies.get("/execute").path("allowed_statement_types").toString());
        assertEquals("[\"COPY\"]", bodies.get("/query").path("allowed_statement_types").toString());
        for (String path : List.of("/execute", "/query")) {
            assertEquals("[\"s3a://\",\"s3n://\"]", bodies.get(path).path("allowed_prefixes").toString());
            assertEquals("Bearer duck-secret", authorizations.get(path));
        }
    }

    @Test
    void noTokenSendsNoAuthorization() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<String> authorization = new AtomicReference<>("unset");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/execute", exchange -> {
            exchange.getRequestBody().readAllBytes();
            authorization.set(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        FlociDuckClient client = clientOfServer(mapper, null);
        client.execute("SELECT 1", null, null);

        assertEquals("null", authorization.get());
    }

    /** A client of the floci-duck {@link #server} stands in for, sending {@code token} when it is not null. */
    private FlociDuckClient clientOfServer(ObjectMapper mapper, String token) {
        return clientOfServer(mapper, token, bucket -> Optional.empty());
    }

    private FlociDuckClient clientOfServer(ObjectMapper mapper, String token,
                                           Function<String, Optional<String>> bucketRegions) {
        FlociDuckManager duckManager = mock(FlociDuckManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(duckManager.ensureReady()).thenReturn("http://localhost:" + server.getAddress().getPort());
        when(duckManager.token()).thenReturn(Optional.ofNullable(token));
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("127.0.0.1");
        return new FlociDuckClient(duckManager, () -> "us-east-1",
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), mapper,
                bucketRegions);
    }

    @Test
    void s3EndpointUsesListenPortNotAdvertisedPort() throws Exception {
        // docker run -p 4811:4566 -e FLOCI_BASE_URL=http://localhost:4811: 4811 exists only on the
        // host, so the sidecar must call Floci on the port it listens on.
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/execute", exchange -> {
            requestBody.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        FlociDuckManager duckManager = mock(FlociDuckManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(duckManager.ensureReady()).thenReturn("http://localhost:" + server.getAddress().getPort());
        when(config.baseUrl()).thenReturn("http://localhost:4811");
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.2");

        FlociDuckClient client = new FlociDuckClient(duckManager, config,
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), mapper);
        client.execute("SELECT 1", "", null);

        assertEquals("http://172.18.0.2:4566", requestBody.get().path("s3_endpoint").asString());
    }

    @Test
    void executeInjectsSessionTokenDdlAndPassesCredentials() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/execute", exchange -> {
            requestBody.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        FlociDuckManager duckManager = mock(FlociDuckManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(duckManager.ensureReady()).thenReturn("http://localhost:" + server.getAddress().getPort());
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("127.0.0.1");

        FlociDuckClient client = new FlociDuckClient(duckManager, config,
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), mapper);
        client.execute("SELECT 1", "INSTALL iceberg;", "s3://bucket/out.csv",
                "ASIAEXAMPLE", "secretKey123", "tokenXYZ");

        JsonNode body = requestBody.get();
        assertEquals("ASIAEXAMPLE", body.path("s3_access_key").asString());
        assertEquals("secretKey123", body.path("s3_secret_key").asString());
        assertEquals("s3://bucket/out.csv", body.path("output_s3_path").asString());
        String setupSql = body.path("setup_sql").asString();
        assertTrue(setupSql.startsWith("SET s3_session_token = 'tokenXYZ';\n"));
        assertTrue(setupSql.contains("INSTALL iceberg;"));
    }

    @Test
    void executeAsWritesTheOutputBucketWithTheWritersCredentials() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/execute", exchange -> {
            requestBody.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        FlociDuckClient client = clientOfServer(mapper, null, bucket -> Optional.of("eu-west-1"));

        client.executeAs("SELECT 1", "SET threads = 1;", "s3://scratch/out.csv",
                new FlociDuckClient.S3Credentials("ASIAREADER", "reader-secret", "reader-token"),
                new FlociDuckClient.S3Credentials("ASIAWRITER", "writer'secret", "writer-token"));

        JsonNode body = requestBody.get();
        assertEquals("ASIAREADER", body.path("s3_access_key").asString());
        assertEquals("reader-secret", body.path("s3_secret_key").asString());
        assertEquals("s3://scratch/out.csv", body.path("output_s3_path").asString());
        assertEquals("CREATE OR REPLACE TEMPORARY SECRET floci_output (TYPE s3, KEY_ID 'ASIAWRITER', "
                + "SECRET 'writer''secret', SESSION_TOKEN 'writer-token', REGION 'eu-west-1', "
                + "ENDPOINT '127.0.0.1:4566', URL_STYLE 'path', USE_SSL false, SCOPE 's3://scratch/');\n"
                + "SET s3_session_token = 'reader-token';\nSET threads = 1;", body.path("setup_sql").asString());
    }

    @Test
    void queryInjectsSessionTokenDdlAndPassesCredentials() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/query", exchange -> {
            requestBody.set(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            String response = "{\"status\": \"success\", \"rows\": [{\"col\": 1}]}";
            exchange.sendResponseHeaders(200, response.length());
            exchange.getResponseBody().write(response.getBytes(StandardCharsets.UTF_8));
            exchange.close();
        });
        server.start();

        FlociDuckManager duckManager = mock(FlociDuckManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        DockerHostResolver dockerHostResolver = mock(DockerHostResolver.class);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(duckManager.ensureReady()).thenReturn("http://localhost:" + server.getAddress().getPort());
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        when(dockerHostResolver.resolve()).thenReturn("127.0.0.1");

        FlociDuckClient client = new FlociDuckClient(duckManager, config,
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), mapper);
        client.query("SELECT 1 AS col", "", "ASIAEXAMPLE", "secretKey123", "tokenXYZ");

        JsonNode body = requestBody.get();
        assertEquals("ASIAEXAMPLE", body.path("s3_access_key").asString());
        assertEquals("secretKey123", body.path("s3_secret_key").asString());
        String setupSql = body.path("setup_sql").asString();
        assertEquals("SET s3_session_token = 'tokenXYZ';\n", setupSql);
    }

    @Test
    void viewsAreSentToRunAfterTheLockdownAndTheirBucketsGetASecret() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        List<JsonNode> bodies = new ArrayList<>();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            bodies.add(mapper.readTree(exchange.getRequestBody().readAllBytes()));
            byte[] response = "{\"status\": \"success\", \"rows\": []}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        FlociDuckClient client = clientOfServer(mapper, null, bucket -> Optional.of("eu-west-1"));
        String view = "CREATE OR REPLACE VIEW memory.main.t AS SELECT * FROM read_csv('s3://eu-data/a.csv')";
        FlociDuckSetup setup = new FlociDuckSetup("SET threads = 1;", List.of(view));

        client.executeWithViews("SELECT * FROM t", setup, null, "111111111111", List.of());
        client.queryWithViews("SELECT * FROM t", setup, "111111111111");
        client.query("SELECT 1", "SET threads = 1;", "111111111111");

        for (JsonNode body : bodies.subList(0, 2)) {
            assertEquals(1, body.path("locked_setup_sql").size());
            assertEquals(view, body.path("locked_setup_sql").get(0).asString());
            String statements = body.path("setup_sql").asString();
            assertTrue(statements.contains("SCOPE 's3://eu-data/'"), statements);
            assertTrue(statements.endsWith("SET threads = 1;"), statements);
        }
        assertFalse(bodies.get(2).has("locked_setup_sql"));
    }

    @Test
    void sessionTokenQuotesAreEscaped() {
        assertEquals("SET s3_session_token = 'a''b';\nINSTALL x;",
                FlociDuckClient.injectSessionToken("INSTALL x;", "a'b"));
    }

    @Test
    void aBucketOutsideTheCallersRegionGetsASecretSignedForItsRegion() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmbeddedDnsServer embeddedDnsServer = mock(EmbeddedDnsServer.class);
        when(config.hostname()).thenReturn(Optional.of("floci.internal"));
        when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("127.0.0.1"));
        Map<String, String> regions = Map.of("eu-data", "eu-west-1", "us-data", "us-east-1");
        FlociDuckClient client = new FlociDuckClient(mock(FlociDuckManager.class), () -> "us-east-1",
                new ContainerReachableEndpoint(config, mock(DockerHostResolver.class), embeddedDnsServer, null, 4566),
                JacksonConfig.jsonMapper(), bucket -> Optional.ofNullable(regions.get(bucket)));

        String setup = client.withBucketRegions("SET threads = 1;", "111111111111", "o'secret", "token",
                "SELECT * FROM read_csv('s3://eu-data/a.csv') JOIN read_csv('s3://us-data/b.csv') USING (id)",
                null, "s3://eu-data/out/");

        assertEquals("CREATE OR REPLACE TEMPORARY SECRET floci_bucket_0 (TYPE s3, KEY_ID '111111111111', SECRET 'o''secret', "
                + "SESSION_TOKEN 'token', REGION 'eu-west-1', ENDPOINT 'floci.internal:4566', URL_STYLE 'path', "
                + "USE_SSL false, SCOPE 's3://eu-data/');\nSET threads = 1;", setup);
        assertEquals("SET threads = 1;", client.withBucketRegions("SET threads = 1;", null, null, null,
                "SELECT * FROM read_csv('s3://us-data/b.csv') JOIN read_csv('s3://unknown/c.csv') USING (id)"));
    }
}
