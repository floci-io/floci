package io.floci.aws.services.redshift;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.sagemaker.SageMakerService;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.RedshiftTestCluster;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static io.floci.aws.services.redshift.RedshiftDataStatements.awaitDataStatement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Creates, queries, inspects and drops Redshift ML remote-inference models on a real backend. The endpoint is a
 * scoring server in this JVM, so the only container is the cluster's.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftMlRemoteInferenceDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ENDPOINT = "scoring-endpoint";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/MlItRole";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Inject
    RedshiftService redshiftService;

    @Inject
    RedshiftDataService redshiftDataService;

    @InjectMock
    SageMakerService sageMakerService;

    private FakeSageMakerContainer endpoint;
    private RedshiftTestCluster cluster;

    @BeforeAll
    static void requireDocker() throws InterruptedException {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for Redshift integration tests");
    }

    @BeforeEach
    void startEndpointAndCluster() throws IOException {
        endpoint = FakeSageMakerContainer.start();
        when(sageMakerService.endpoint(ACCOUNT, REGION, ENDPOINT))
                .thenReturn(Optional.of(endpoint.endpoint(ENDPOINT)));
        cluster = RedshiftTestCluster.create(redshiftService, "it-ml");
    }

    @AfterEach
    void cleanUp() {
        endpoint.close();
        if (cluster != null) {
            cluster.close();
        }
    }

    private static String createModel(String model, String signature, String settings) {
        return "CREATE MODEL " + model + " FUNCTION " + signature + " SAGEMAKER '" + ENDPOINT + "' IAM_ROLE '"
                + ROLE_ARN + "'" + settings;
    }

    /** Doubles the last field of every CSV line; an empty field, which is a NULL argument, scores as NULL. */
    private static String doubleLastField(String request) {
        return request.lines()
                .map(line -> line.substring(line.lastIndexOf(',') + 1))
                .map(field -> field.isEmpty() ? "" : String.valueOf(Integer.parseInt(field) * 2))
                .collect(Collectors.joining("\n", "", "\n"));
    }

    /** Answers every JSON document of the request with one that holds its {@code n} plus one. */
    private static String incrementDocuments(String request) {
        return request.lines()
                .map(line -> JSON.createObjectNode().put("score", JSON.readTree(line).get("n").asInt() + 1).toString())
                .collect(Collectors.joining("\n"));
    }

    private static List<Integer> integers(Statement statement, String sql) throws SQLException {
        List<Integer> values = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                values.add(rows.getObject(1, Integer.class));
            }
        }
        return values;
    }

    private static List<Integer> scores(Statement statement, String sql) throws SQLException {
        List<Integer> scores = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                JsonNode document = JSON.readTree(rows.getString(1));
                scores.add(document.get("score").asInt());
            }
        }
        return scores;
    }

    private List<Long> batchSizes() {
        return endpoint.requests().stream().map(request -> request.lines().count()).sorted().toList();
    }

    @Test
    @Timeout(120)
    void scoresScalarRowsAsCsvInBatchesAcrossStatementKinds() throws Exception {
        endpoint.respond(RedshiftMlRemoteInferenceDockerNightlyIntegrationTest::doubleLastField);
        try (Connection connection = cluster.connect(RedshiftTestCluster.MASTER_USER);
             Statement statement = connection.createStatement()) {
            statement.execute(createModel("churn", "predict_churn(VARCHAR, INT) RETURNS INT",
                    " SETTINGS (MAX_BATCH_ROWS 2)"));
            statement.execute("CREATE TABLE customers (name VARCHAR(20), visits INT)");
            statement.execute("INSERT INTO customers VALUES ('ann', 1), ('bob', 5), ('cat', NULL)");

            assertEquals(Arrays.asList(2, 10, null),
                    integers(statement, "SELECT predict_churn(name, visits) FROM customers ORDER BY name"));
            assertEquals(List.of(1L, 2L), batchSizes());
            assertEquals("text/csv", endpoint.lastHeaders().getFirst("Content-Type"));
            assertEquals("text/csv", endpoint.lastHeaders().getFirst("Accept"));

            assertEquals(List.of(5), integers(statement,
                    "SELECT visits FROM customers WHERE predict_churn(name, visits) > 5"));
            assertEquals(List.of(20), integers(statement,
                    "WITH scored AS (SELECT predict_churn(name, visits) AS score FROM customers WHERE name = 'bob') "
                            + "SELECT predict_churn('again', score) FROM scored"));

            statement.execute("CREATE TABLE scored AS SELECT predict_churn(name, visits) AS score FROM customers "
                    + "WHERE name = 'ann'");
            statement.execute("INSERT INTO scored SELECT predict_churn(name, visits) FROM customers "
                    + "WHERE name = 'bob'");
            assertEquals(List.of(2, 10), integers(statement, "SELECT score FROM scored ORDER BY score"));

            try (PreparedStatement prepared = connection.prepareStatement("SELECT predict_churn(?, ?)")) {
                prepared.setString(1, "dan");
                prepared.setInt(2, 21);
                try (ResultSet rows = prepared.executeQuery()) {
                    assertTrue(rows.next());
                    assertEquals(42, rows.getInt(1));
                }
                prepared.setNull(2, Types.INTEGER);
                try (ResultSet rows = prepared.executeQuery()) {
                    assertTrue(rows.next());
                    assertNull(rows.getObject(1));
                }
            }
        }

        ObjectNode request = JSON.createObjectNode();
        request.put("ClusterIdentifier", cluster.identifier());
        request.put("Database", "dev");
        request.put("DbUser", RedshiftTestCluster.MASTER_USER);
        request.put("Sql", "SELECT predict_churn('eve', 30)");
        String statementId = redshiftDataService.executeStatement(request, REGION).get("Id").asString();
        ObjectNode described = awaitDataStatement(redshiftDataService, statementId);
        assertEquals("FINISHED", described.get("Status").asString(), described.toString());
        ObjectNode result = redshiftDataService.getStatementResult(JSON.createObjectNode().put("Id", statementId));
        assertEquals(60L, result.get("Records").get(0).get(0).get("longValue").asLong());
    }

    @Test
    @Timeout(120)
    void sendsSuperAsOneJsonDocumentOrAsJsonLines() throws Exception {
        endpoint.respond(RedshiftMlRemoteInferenceDockerNightlyIntegrationTest::incrementDocuments);
        try (Connection connection = cluster.connect(RedshiftTestCluster.MASTER_USER);
             Statement statement = connection.createStatement()) {
            statement.execute(createModel("single", "score_single(SUPER) RETURNS SUPER",
                    " SETTINGS (MAX_BATCH_ROWS 1)"));
            statement.execute(createModel("lines", "score_lines(SUPER) RETURNS SUPER",
                    " SETTINGS (MAX_BATCH_ROWS 10)"));
            statement.execute("CREATE TABLE documents (id INT, doc SUPER)");
            statement.execute("INSERT INTO documents VALUES (1, JSON_PARSE('{\"n\": 1}')), "
                    + "(2, JSON_PARSE('{\"n\": 2}'))");

            assertEquals(List.of(2, 3), scores(statement, "SELECT score_single(doc) FROM documents ORDER BY id"));
            assertEquals(List.of(1L, 1L), batchSizes());
            assertEquals("application/json", endpoint.lastHeaders().getFirst("Content-Type"));
            assertEquals("application/json", endpoint.lastHeaders().getFirst("Accept"));

            endpoint.requests().clear();
            assertEquals(List.of(2, 3), scores(statement, "SELECT score_lines(doc) FROM documents ORDER BY id"));
            assertEquals(List.of(2L), batchSizes());
            assertEquals("application/jsonlines", endpoint.lastHeaders().getFirst("Content-Type"));
            assertEquals("application/jsonlines", endpoint.lastHeaders().getFirst("Accept"));
        }
    }

    @Test
    @Timeout(120)
    void anEndpointErrorFailsTheStatementAndLeavesTheSessionUsable() throws Exception {
        try (Connection connection = cluster.connect(RedshiftTestCluster.MASTER_USER);
             Statement statement = connection.createStatement()) {
            statement.execute(createModel("churn", "predict_churn(INT) RETURNS INT", ""));
            statement.execute(createModel("orphan", "predict_orphan(INT) RETURNS INT", "")
                    .replace(ENDPOINT, "missing-endpoint"));
            statement.execute("CREATE TABLE scored (score INT)");

            endpoint.status(500);
            endpoint.respond("model exploded");
            SQLException failed = assertThrows(SQLException.class,
                    () -> statement.execute("INSERT INTO scored SELECT predict_churn(1)"));
            assertEquals("XX000", failed.getSQLState());
            assertTrue(failed.getMessage().contains("model exploded"), failed.getMessage());

            SQLException missing = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT predict_orphan(1)"));
            assertEquals("XX000", missing.getSQLState());
            assertTrue(missing.getMessage().contains("missing-endpoint"), missing.getMessage());

            endpoint.status(200);
            endpoint.respond(RedshiftMlRemoteInferenceDockerNightlyIntegrationTest::doubleLastField);
            assertEquals(List.of(0), integers(statement, "SELECT count(*)::int FROM scored"));
            assertEquals(List.of(8), integers(statement, "SELECT predict_churn(4)"));
        }
    }

    @Test
    @Timeout(120)
    void showsAndDropsAModelWithItsFunction() throws Exception {
        try (Connection connection = cluster.connect(RedshiftTestCluster.MASTER_USER);
             Statement statement = connection.createStatement()) {
            statement.execute(createModel("churn", "predict_churn(VARCHAR, INT) RETURNS INT",
                    " SETTINGS (MAX_BATCH_ROWS 50)"));

            Map<String, String> shown = new LinkedHashMap<>();
            try (ResultSet rows = statement.executeQuery("SHOW MODEL churn")) {
                while (rows.next()) {
                    shown.put(rows.getString(1), rows.getString(2));
                }
            }
            assertEquals("churn", shown.get("Model Name"));
            assertEquals("public", shown.get("Schema Name"));
            assertEquals("READY", shown.get("Model State"));
            assertEquals("predict_churn", shown.get("Function Name"));
            assertEquals(ENDPOINT, shown.get("SageMaker Endpoint"));
            assertEquals(ROLE_ARN, shown.get("IAM Role"));
            assertEquals("50", shown.get("Max Batch Rows"));

            try (ResultSet rows = statement.executeQuery(
                    "SELECT schema_name, model_name, model_state FROM svv_ml_model_info")) {
                assertTrue(rows.next());
                assertEquals("public", rows.getString(1).trim());
                assertEquals("churn", rows.getString(2).trim());
                assertEquals("Model is Ready", rows.getString(3).trim());
                assertFalse(rows.next());
            }

            SQLException owned = assertThrows(SQLException.class,
                    () -> statement.execute("DROP FUNCTION predict_churn(VARCHAR, INT)"));
            assertEquals("0A000", owned.getSQLState());

            statement.execute("DROP MODEL churn");

            assertEquals(List.of(0), integers(statement, "SELECT count(*)::int FROM svv_ml_model_info"));
            SQLException gone = assertThrows(SQLException.class,
                    () -> statement.executeQuery("SELECT predict_churn('ann', 1)"));
            assertEquals("42883", gone.getSQLState());
            SQLException unknown = assertThrows(SQLException.class, () -> statement.execute("SHOW MODEL churn"));
            assertEquals("42704", unknown.getSQLState());
            statement.execute("DROP MODEL IF EXISTS churn");
        }
    }

    @Test
    @Timeout(120)
    void onlyItsOwnerManagesAModelAndDroppingTheSchemaRemovesIt() throws Exception {
        try (Connection admin = cluster.connect(RedshiftTestCluster.MASTER_USER);
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE ml_alice LOGIN PASSWORD '" + RedshiftTestCluster.PASSWORD + "'");
            statement.execute("CREATE ROLE ml_bob LOGIN PASSWORD '" + RedshiftTestCluster.PASSWORD + "'");
            statement.execute("CREATE SCHEMA ml AUTHORIZATION ml_alice");

            try (Connection aliceConnection = cluster.connect("ml_alice");
                 Statement alice = aliceConnection.createStatement();
                 Connection bobConnection = cluster.connect("ml_bob");
                 Statement bob = bobConnection.createStatement()) {
                alice.execute(createModel("ml.churn", "predict_churn(INT) RETURNS INT", ""));
                assertEquals(List.of("ml.churn"), modelNames(alice));

                assertEquals(List.of(), modelNames(bob));
                assertEquals(List.of(0), integers(bob, "SELECT count(*)::int FROM svv_ml_model_info"));

                statement.execute("GRANT USAGE ON SCHEMA ml TO ml_bob");
                assertEquals(List.of("ml.churn"), modelNames(bob));
                assertEquals(List.of(0), integers(bob, "SELECT count(*)::int FROM svv_ml_model_info"));
                assertEquals(List.of(1), integers(statement, "SELECT count(*)::int FROM svv_ml_model_info"));
                for (String sql : List.of(
                        createModel("ml.other", "predict_other(INT) RETURNS INT", ""),
                        "DROP MODEL ml.churn",
                        "SELECT floci_internal.delete_ml_model('ml', 'churn')",
                        "SELECT floci_internal.delete_ml_models_in_schema('ml')")) {
                    SQLException denied = assertThrows(SQLException.class, () -> bob.execute(sql), sql);
                    assertEquals("42501", denied.getSQLState(), sql);
                }

                SQLException dependent = assertThrows(SQLException.class,
                        () -> alice.execute("DROP SCHEMA ml RESTRICT"));
                assertEquals("2BP01", dependent.getSQLState());
                assertEquals(List.of("ml.churn"), modelNames(alice));
                assertEquals(List.of(1), integers(alice, "SELECT count(*)::int FROM svv_ml_model_info"));

                statement.execute("CREATE ROLE ml_team");
                statement.execute("GRANT ml_team TO ml_alice");
                statement.execute("GRANT USAGE, CREATE ON SCHEMA ml TO ml_team");

                String visibleModels = "SELECT trim(model_name) FROM svv_ml_model_info ORDER BY model_name";
                alice.execute("SET ROLE ml_team");
                try {
                    alice.execute(createModel("ml.team_model", "predict_team(INT) RETURNS INT", ""));
                    assertEquals(List.of("team_model"), names(alice, visibleModels, row -> row.getString(1)));
                } finally {
                    alice.execute("RESET ROLE");
                }
                assertEquals(List.of("churn"), names(alice, visibleModels, row -> row.getString(1)));
                assertEquals(List.of(0), integers(bob, "SELECT count(*)::int FROM svv_ml_model_info"));
                assertEquals(List.of(2), integers(statement, "SELECT count(*)::int FROM svv_ml_model_info"));

                statement.execute("SET ROLE ml_bob");
                try {
                    assertEquals(List.of(0), integers(statement, "SELECT count(*)::int FROM svv_ml_model_info"));
                } finally {
                    statement.execute("RESET ROLE");
                }
                assertEquals(List.of(2), integers(statement, "SELECT count(*)::int FROM svv_ml_model_info"));

                alice.execute("DROP SCHEMA ml CASCADE");
                assertEquals(List.of(), modelNames(alice));
            }

            // A schema of the same name must not bring the dropped model's catalog row back.
            statement.execute("CREATE SCHEMA ml");
            assertEquals(List.of(0), integers(statement, "SELECT count(*)::int FROM svv_ml_model_info"));
        }
    }

    private static List<String> modelNames(Statement statement) throws SQLException {
        return names(statement, "SHOW MODEL ALL",
                row -> row.getString("Schema Name") + "." + row.getString("Model Name"));
    }

    private static List<String> names(Statement statement, String sql, RowReader reader) throws SQLException {
        List<String> names = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery(sql)) {
            while (rows.next()) {
                names.add(reader.read(rows));
            }
        }
        return names;
    }

    @FunctionalInterface
    private interface RowReader {
        String read(ResultSet row) throws SQLException;
    }
}
