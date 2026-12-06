package io.floci.aws.services.redshift;

import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redshift zero-ETL integrations.
 *
 * <p>The response shape was captured from a live integration in us-west-2: {@code Status} is lower
 * case ({@code active}), {@code Errors} is present but empty on a healthy integration, and an
 * unknown {@code IntegrationArn} is {@code IntegrationNotFoundFault}. An account with no
 * integrations returns an empty list rather than an error.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class RedshiftIntegrationsDockerNightlyIntegrationTest {

    @Inject
    RedshiftService service;

    private String source;
    private String otherSource;
    private static final String TARGET = "arn:aws:redshift:us-east-1:000000000000:cluster:zero-etl-cluster";

    /**
     * The Authorization header is what routes a Query request to a service; without it the
     * emulator cannot tell which service the action belongs to.
     */
    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260822/us-east-1/redshift/aws4_request";

    private static Response query(String... formParams) {
        RequestSpecification spec = given()
                .contentType("application/x-www-form-urlencoded")
                .header("Authorization", AUTH_HEADER)
                .formParam("Version", "2012-12-01");
        for (int i = 0; i < formParams.length; i += 2) {
            spec = spec.formParam(formParams[i], formParams[i + 1]);
        }
        return spec.when().post("/");
    }

    @BeforeEach
    void createZeroEtlResources() {
        if (source != null) {
            return;
        }
        RestAssured.config = RestAssuredConfig.config()
                .httpClient(HttpClientConfig.httpClientConfig().setParam("http.socket.timeout", 180_000));
        RestAssuredJsonUtils.configureAwsContentTypes();
        String newSource = createDynamoTable("keystone-main");
        String newOtherSource = createDynamoTable("keystone-other");
        query("Action", "CreateCluster", "ClusterIdentifier", "zero-etl-cluster",
                "NodeType", "dc2.large", "MasterUsername", "admin", "MasterUserPassword", "password123")
                .then().statusCode(200);
        source = newSource;
        otherSource = newOtherSource;
    }

    @AfterAll
    void deleteZeroEtlCluster() {
        if (source != null) {
            service.deleteCluster("zero-etl-cluster");
        }
    }

    private static String createDynamoTable(String tableName) {
        Response response = given()
                .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
                .contentType("application/x-amz-json-1.0")
                .body("""
                        {
                          "TableName": "%s",
                          "KeySchema": [{"AttributeName":"id","KeyType":"HASH"}],
                          "AttributeDefinitions": [{"AttributeName":"id","AttributeType":"S"}],
                          "BillingMode": "PAY_PER_REQUEST",
                          "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"}
                        }
                        """.formatted(tableName))
                .when().post("/");
        if (response.statusCode() != 200) {
            return given()
                    .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
                    .contentType("application/x-amz-json-1.0")
                    .body("{\"TableName\":\"%s\"}".formatted(tableName))
                    .when().post("/")
                    .then().statusCode(200).extract().path("Table.LatestStreamArn");
        }
        return response.then().statusCode(200).extract().path("TableDescription.LatestStreamArn");
    }

    private String createIntegration(String name) {
        return query("Action", "CreateIntegration", "IntegrationName", name,
                "SourceArn", source, "TargetArn", TARGET)
                .then().statusCode(200)
                .extract().body().asString();
    }

    private static String arnOf(String createResponseXml) {
        int start = createResponseXml.indexOf("<IntegrationArn>") + "<IntegrationArn>".length();
        return createResponseXml.substring(start, createResponseXml.indexOf("</IntegrationArn>"));
    }

    @Test
    void aCreatedIntegrationIsDescribed() {
        createIntegration("zetl-described");

        query("Action", "DescribeIntegrations")
                .then().statusCode(200)
                .body(containsString("zetl-described"))
                .body(containsString(source))
                .body(containsString(TARGET))
                // Lower case on real Redshift, not ACTIVE. `syncing` right after creation: the
                // zero-ETL consumer has not yet confirmed the backfill scan of the source table.
                .body(containsString("<Status>syncing</Status>"))
                .body(containsString("<Errors></Errors>"));
    }

    @Test
    void anEmptySourceTableEventuallyReachesActiveStatus() {
        String arn = arnOf(createIntegration("zetl-eventually-active"));

        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> query("Action", "DescribeIntegrations", "IntegrationArn", arn)
                        .then().statusCode(200)
                        .body(containsString("<Status>active</Status>")));
    }

    @Test
    void preExistingDynamoDbItemsAreBackfilledIntoTheLandingTable() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        String tableName = "keystone-backfill-" + System.nanoTime();
        String streamArn = createDynamoTable(tableName);
        given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType("application/x-amz-json-1.0")
                .body("""
                        {
                          "TableName": "%s",
                          "Item": {"id": {"S": "pre-existing-1"}, "note": {"S": "seeded before integration"}}
                        }
                        """.formatted(tableName))
                .when().post("/")
                .then().statusCode(200);

        String createResponse = query("Action", "CreateIntegration", "IntegrationName", "zetl-backfill-proof",
                "SourceArn", streamArn, "TargetArn", TARGET)
                .then().statusCode(200)
                .extract().body().asString();
        String arn = arnOf(createResponse);
        String landingTable = "floci_zetl_" + arn.substring(arn.lastIndexOf(':') + 1).replace('-', '_');
        int port = clusterPort("zero-etl-cluster");

        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofMillis(500))
                .ignoreExceptions()
                .untilAsserted(() -> assertTrue(
                        landingTableHasBackfilledRow(port, landingTable, "pre-existing-1")));
    }

    /**
     * The current-state table is named after the DynamoDB table in {@code public}, holds the item under its key
     * columns in a {@code value} column of DynamoDB JSON, and follows the source: a backfilled item is there, a
     * put replaces it, and a delete removes it.
     */
    @Test
    void theSourceTablesCurrentStateIsProjectedUnderItsOwnName() throws SQLException {
        RestAssuredJsonUtils.configureAwsContentTypes();
        String tableName = "keystone-state-" + System.nanoTime();
        String streamArn = createDynamoTable(tableName);
        putItem(tableName, "order-1", "seeded");
        query("Action", "CreateIntegration", "IntegrationName", "zetl-current-state",
                "SourceArn", streamArn, "TargetArn", TARGET)
                .then().statusCode(200);
        int port = clusterPort("zero-etl-cluster");

        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).ignoreExceptions()
                .untilAsserted(() -> assertEquals("seeded", currentNote(port, tableName, "order-1")));

        putItem(tableName, "order-1", "replaced");
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).ignoreExceptions()
                .untilAsserted(() -> assertEquals("replaced", currentNote(port, tableName, "order-1")));

        given()
                .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
                .contentType("application/x-amz-json-1.0")
                .body("{\"TableName\":\"%s\",\"Key\":{\"id\":{\"S\":\"order-1\"}}}".formatted(tableName))
                .when().post("/")
                .then().statusCode(200);
        Awaitility.await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).ignoreExceptions()
                .untilAsserted(() -> assertEquals(null, currentNote(port, tableName, "order-1")));
    }

    private static void putItem(String tableName, String id, String note) {
        given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType("application/x-amz-json-1.0")
                .body("""
                        {
                          "TableName": "%s",
                          "Item": {"id": {"S": "%s"}, "note": {"S": "%s"}}
                        }
                        """.formatted(tableName, id, note))
                .when().post("/")
                .then().statusCode(200);
    }

    /** The item's {@code note} read the way a SUPER path is read on Redshift, or null when the row is gone. */
    private static String currentNote(int port, String tableName, String id) throws SQLException {
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/dev";
        try (Connection connection = JdbcConnections.open(url, "admin", "password123");
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT value->'note'->>'S' FROM public.\"" + tableName + "\" WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private static int clusterPort(String clusterIdentifier) {
        String xml = query("Action", "DescribeClusters", "ClusterIdentifier", clusterIdentifier)
                .then().statusCode(200).extract().body().asString();
        Matcher matcher = Pattern.compile("<Endpoint>.*?<Port>(\\d+)</Port>", Pattern.DOTALL).matcher(xml);
        assertTrue(matcher.find(), "DescribeClusters returned no endpoint port: " + xml);
        return Integer.parseInt(matcher.group(1));
    }

    private static boolean landingTableHasBackfilledRow(int port, String landingTable, String itemId)
            throws SQLException {
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/dev";
        try (Connection connection = JdbcConnections.open(url, "admin", "password123");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT new_image_json FROM " + landingTable
                     + " WHERE event_id LIKE 'backfill#%'")) {
            while (rows.next()) {
                if (rows.getString(1).contains(itemId)) {
                    return true;
                }
            }
            return false;
        }
    }

    @Test
    void describingByArnReturnsOnlyThatIntegration() {
        String arn = arnOf(createIntegration("zetl-byarn"));
        createIntegration("zetl-other");

        query("Action", "DescribeIntegrations", "IntegrationArn", arn)
                .then().statusCode(200)
                .body(containsString("zetl-byarn"))
                .body(not(containsString("zetl-other")));
    }

    @Test
    void anUnknownArnIsNotFound() {
        query("Action", "DescribeIntegrations", "IntegrationArn",
                "arn:aws:redshift:us-east-1:000000000000:integration:00000000-0000-0000-0000-000000000000")
                .then().statusCode(404)
                .body(containsString("IntegrationNotFoundFault"));
    }

    @Test
    void aDeletedIntegrationNoLongerAppears() {
        String arn = arnOf(createIntegration("zetl-deleted"));

        query("Action", "DeleteIntegration", "IntegrationArn", arn)
                .then().statusCode(200)
                .body(containsString("zetl-deleted"));

        query("Action", "DescribeIntegrations")
                .then().statusCode(200)
                .body(not(containsString("zetl-deleted")));
    }

    @Test
    void deletingAnUnknownIntegrationIsNotFound() {
        query("Action", "DeleteIntegration", "IntegrationArn",
                "arn:aws:redshift:us-east-1:000000000000:integration:00000000-0000-0000-0000-000000000000")
                .then().statusCode(404)
                .body(containsString("IntegrationNotFoundFault"));
    }

    @Test
    void aDuplicateIntegrationNameIsRejected() {
        createIntegration("zetl-duplicate");

        query("Action", "CreateIntegration", "IntegrationName", "zetl-duplicate",
                "SourceArn", source, "TargetArn", TARGET)
                .then().statusCode(400)
                .body(containsString("IntegrationAlreadyExistsFault"));
    }

    @Test
    void anIntegrationNameOutsideTheModelledPatternIsRejected() {
        // CreateIntegration.IntegrationName is modelled as
        // ^[a-zA-Z][a-zA-Z0-9]*(-[a-zA-Z0-9]+)*$: a letter first, then alphanumeric groups joined
        // by single hyphens. A leading digit or hyphen, an underscore, a doubled hyphen and a
        // trailing hyphen are each outside it, so AWS refuses names floci used to accept.
        for (String name : new String[] {"1zetl", "-zetl", "zetl_name", "zetl--name", "zetl-"}) {
            query("Action", "CreateIntegration", "IntegrationName", name,
                    "SourceArn", source, "TargetArn", TARGET)
                    .then().statusCode(400)
                    .body(containsString("InvalidParameterValue"))
                    .body(containsString("IntegrationName"));
        }
    }

    @Test
    void anIntegrationNameOverTheModelledLengthIsRejected() {
        query("Action", "CreateIntegration", "IntegrationName", "z".repeat(64),
                "SourceArn", source, "TargetArn", TARGET)
                .then().statusCode(400)
                .body(containsString("InvalidParameterValue"));
    }

    @Test
    void anIntegrationNameAtTheModelledLengthIsAccepted() {
        // 63 characters is the documented maximum, so the boundary itself must still create.
        String atLimit = "zetl" + "a".repeat(59);
        assertEquals(63, atLimit.length());
        createIntegration(atLimit);
    }

    @Test
    void createRequiresSourceAndTarget() {
        query("Action", "CreateIntegration", "IntegrationName", "zetl-missing")
                .then().statusCode(400)
                .body(containsString("SourceArn"));
    }

    @Test
    void tagsSurviveTheRoundTrip() {
        // The Query member is TagList, not Tags: an SDK serialises the list under its own name.
        query("Action", "CreateIntegration", "IntegrationName", "zetl-tagged",
                "SourceArn", source, "TargetArn", TARGET,
                "TagList.Tag.1.Key", "Environment", "TagList.Tag.1.Value", "dev")
                .then().statusCode(200);

        query("Action", "DescribeIntegrations")
                .then().statusCode(200)
                .body(containsString("<Key>Environment</Key>"))
                .body(containsString("<Value>dev</Value>"));
    }

    @Test
    void anAccountWithNoIntegrationsGetsAnEmptyList() {
        // Not an error: real Redshift answers an account with none with an empty Integrations list.
        query("Action", "DescribeIntegrations")
                .then().statusCode(200)
                .body(containsString("<DescribeIntegrationsResult>"));
    }

    @Test
    void descriptionAndEncryptionContextAreStoredAndReturned() {
        query("Action", "CreateIntegration", "IntegrationName", "zetl-full",
                "SourceArn", source, "TargetArn", TARGET,
                "Description", "nightly replica",
                "KMSKeyId", "arn:aws:kms:us-east-1:000000000000:key/abc",
                "AdditionalEncryptionContext.entry.1.key", "team",
                "AdditionalEncryptionContext.entry.1.value", "data")
                .then().statusCode(200);

        query("Action", "DescribeIntegrations")
                .then().statusCode(200)
                .body(containsString("<Description>nightly replica</Description>"))
                .body(containsString("<key>team</key>"))
                .body(containsString("<value>data</value>"));
    }

    @Test
    void encryptionContextWithoutAKmsKeyIsRejected() {
        query("Action", "CreateIntegration", "IntegrationName", "zetl-nokms",
                "SourceArn", source, "TargetArn", TARGET,
                "AdditionalEncryptionContext.entry.1.key", "team",
                "AdditionalEncryptionContext.entry.1.value", "data")
                .then().statusCode(400)
                .body(containsString("KMSKeyId"));
    }

    @Test
    void describeCrossesAPageBoundaryAndResumesFromTheMarker() {
        // 21 records against the smallest legal page size guarantees more than one page. Other
        // tests in this class share the store, so the assertions below are about the traversal
        // rather than absolute counts.
        for (int i = 0; i < 21; i++) {
            query("Action", "CreateIntegration", "IntegrationName", String.format("zetl-page-%02d", i),
                    "SourceArn", source, "TargetArn", TARGET)
                    .then().statusCode(200);
        }

        String firstPage = query("Action", "DescribeIntegrations", "MaxRecords", "20")
                .then().statusCode(200).extract().body().asString();
        assertEquals(20, arnsIn(firstPage).size(), "a full page must carry exactly MaxRecords records");
        assertTrue(firstPage.contains("<Marker>"), "a non-terminal page must carry a Marker");

        // Walk every page, proving the marker resumes correctly rather than repeating or skipping.
        List<String> seen = new ArrayList<>(arnsIn(firstPage));
        String marker = between(firstPage, "<Marker>", "</Marker>");
        String page = firstPage;
        int guard = 0;
        while (page.contains("<Marker>") && guard++ < 20) {
            marker = between(page, "<Marker>", "</Marker>");
            page = query("Action", "DescribeIntegrations", "MaxRecords", "20", "Marker", marker)
                    .then().statusCode(200).extract().body().asString();
            List<String> arns = arnsIn(page);
            assertFalse(arns.isEmpty(), "a page reached through a Marker must not be empty");
            for (String arn : arns) {
                assertFalse(seen.contains(arn), "no record may appear on two pages: " + arn);
            }
            seen.addAll(arns);
        }
        assertFalse(page.contains("<Marker>"), "the final page must omit Marker");

        // The traversal must have seen every record exactly once.
        List<String> everything = arnsIn(
                query("Action", "DescribeIntegrations", "MaxRecords", "100")
                        .then().statusCode(200).extract().body().asString());
        assertEquals(everything.size(), seen.size(), "paging must omit nothing");
        assertTrue(seen.containsAll(everything), "paging must return the same records as one page");
        assertTrue(seen.size() >= 21, "the 21 records created here must all be reachable");
    }

    private static List<String> arnsIn(String xml) {
        List<String> arns = new ArrayList<>();
        int from = 0;
        while ((from = xml.indexOf("<IntegrationArn>", from)) >= 0) {
            int start = from + "<IntegrationArn>".length();
            arns.add(xml.substring(start, xml.indexOf("</IntegrationArn>", start)));
            from = start;
        }
        return arns;
    }

    private static String between(String xml, String open, String close) {
        int start = xml.indexOf(open) + open.length();
        return xml.substring(start, xml.indexOf(close, start));
    }

    @Test
    void maxRecordsOutsideTheDocumentedRangeIsRejected() {
        query("Action", "DescribeIntegrations", "MaxRecords", "5")
                .then().statusCode(400)
                .body(containsString("MaxRecords"));
        query("Action", "DescribeIntegrations", "MaxRecords", "101")
                .then().statusCode(400)
                .body(containsString("MaxRecords"));
    }

    @Test
    void filteringBySourceArnNarrowsTheResult() {
        query("Action", "CreateIntegration", "IntegrationName", "zetl-filtered",
                "SourceArn", otherSource, "TargetArn", TARGET)
                .then().statusCode(200);
        query("Action", "CreateIntegration", "IntegrationName", "zetl-unfiltered",
                "SourceArn", source, "TargetArn", TARGET)
                .then().statusCode(200);

        query("Action", "DescribeIntegrations",
                "Filters.DescribeIntegrationsFilter.1.Name", "source-arn",
                "Filters.DescribeIntegrationsFilter.1.Values.Value.1", otherSource)
                .then().statusCode(200)
                .body(containsString("zetl-filtered"))
                .body(not(containsString("zetl-unfiltered")));
    }

    @Test
    void anUnrecognisedFilterNameIsRejected() {
        query("Action", "DescribeIntegrations",
                "Filters.DescribeIntegrationsFilter.1.Name", "not-a-filter",
                "Filters.DescribeIntegrationsFilter.1.Values.Value.1", "x")
                .then().statusCode(400);
    }

    @Test
    void anInvalidMarkerIsRejected() {
        query("Action", "DescribeIntegrations", "Marker", "nonsense")
                .then().statusCode(400)
                .body(containsString("Marker"));
    }
}
