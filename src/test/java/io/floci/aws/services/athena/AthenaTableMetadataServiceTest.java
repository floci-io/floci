package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.GlueServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.vertx.core.Vertx;
import jakarta.ws.rs.core.Response;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.LONGEST_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.MALFORMED_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.NAMES;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TABLE;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TOO_LONG_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingDatabase;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingTable;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedRefusal;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** GetDatabase, ListDatabases, ListTableMetadata and GetTableMetadata over a real Glue catalog. */
class AthenaTableMetadataServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DESCRIBED =
            "{\"Name\":\"returns\",\"Description\":\"Returned orders\",\"Parameters\":{\"owner\":\"Alice\"}}";

    private GlueService glue;
    private AthenaService athena;
    private AthenaJsonHandler handler;

    @BeforeEach
    void setUp() {
        GlueServiceFixtures.Wiring wiring = GlueServiceFixtures.inMemory();
        glue = wiring.glue();
        glue.createDatabase(new Database("sales"));
        NAMES.forEach(name -> createTable("sales", name));
        athena = new AthenaService(new InMemoryStorageFactory(GlueServiceFixtures.ACCOUNT),
                mock(FlociDuckClient.class), glue, mock(S3Service.class), AthenaTestConfigs.realQueries(),
                mock(Vertx.class), mock(GlueViewDdlBuilder.class), wiring.regions(),
                mock(AthenaIcebergStatements.class), mock(IamEnforcementFilter.class),
                mock(AthenaPreparedStatements.class));
        handler = new AthenaJsonHandler(athena, mock(AthenaNamedQueryService.class),
                mock(AthenaPreparedStatements.class), MAPPER);
    }

    @Test
    void anExpressionNarrowsTheListing() throws Exception {
        assertEquals(List.of(VIEW), tableNames(VIEW_PATTERN));
        assertEquals(List.of(TABLE), tableNames(LONGEST_PATTERN));
        assertEquals(List.of(TABLE), tableNames(TABLE));
        assertEquals(List.of(), tableNames("absent"));
    }

    @Test
    void anEmptyOrAbsentExpressionListsEveryTable() throws Exception {
        assertEquals(NAMES, tableNames(""));
        assertEquals(NAMES, tableNames(null));
    }

    @Test
    void anExpressionOver256CharactersIsRefused() {
        assertInvalidRequest(request("sales").put("Expression", TOO_LONG_PATTERN), GlueServiceFixtures.REGION);
    }

    @Test
    void aMalformedExpressionRelaysGluesRefusal() {
        assertMetadataRefused("ListTableMetadata", request("sales").put("Expression", MALFORMED_PATTERN),
                relayedRefusal());
    }

    @Test
    void listingAMissingDatabaseRelaysGluesRefusal() {
        assertMetadataRefused("ListTableMetadata", request("absent"), relayedMissingDatabase("absent"));
    }

    @Test
    void aDatabaseWithoutTablesListsNone() throws Exception {
        glue.createDatabase(new Database("bare"));

        JsonNode page = list(request("bare"));
        assertTrue(page.path("TableMetadataList").isArray());
        assertEquals(List.of(), names(page));
        assertFalse(page.has("NextToken"));
    }

    @Test
    void theDefaultDatabaseListsNoTablesUntilItIsCreated() throws Exception {
        for (String name : List.of("default", "DEFAULT")) {
            assertEquals(List.of(), names(list(request(name))));
        }

        createTables("default", List.of(TABLE));
        assertEquals(List.of(TABLE), names(list(request("default"))));
    }

    @Test
    void aMissingDatabaseIsRefusedBeforeItsExpressionOrToken() throws Exception {
        String token = token(list(request("sales").put("MaxResults", 1)));

        for (ObjectNode request : List.of(request("absent").put("Expression", MALFORMED_PATTERN),
                request("absent").put("NextToken", "not-a-token"), request("absent").put("NextToken", token))) {
            assertMetadataRefused("ListTableMetadata", request, relayedMissingDatabase("absent"));
        }
    }

    @Test
    void aRequestOutsideTheModelIsRefusedBeforeItsMissingDatabase() {
        for (ObjectNode request : List.of(request("absent").put("MaxResults", 51),
                request("absent").put("NextToken", ""), request("absent").put("Expression", TOO_LONG_PATTERN))) {
            assertInvalidRequest(request, GlueServiceFixtures.REGION);
        }
    }

    @Test
    void anUnknownCatalogIsRefusedBeforeItsMissingDatabase() {
        for (String action : List.of("GetDatabase", "ListTableMetadata", "GetTableMetadata")) {
            ObjectNode request = request("absent").put("CatalogName", "absent_catalog").put("TableName", TABLE);
            AwsException refused = assertRefused("InvalidRequestException", action, request, GlueServiceFixtures.REGION);
            assertEquals("Cannot find catalog absent_catalog.", refused.getMessage());
            assertEquals(Map.of("AthenaErrorCode", "INVALID_INPUT", "ErrorCode", "INVALID_INPUT"),
                    refused.getExtendedData());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            DESCRIBED,
            "{\"Name\":\"returns\",\"Description\":\"Returned orders\"}",
            "{\"Name\":\"returns\"}"
    })
    void readingOrListingADatabaseReturnsWhatGlueHoldsOfTheMembersAthenaHas(String held) throws Exception {
        Database database = MAPPER.readValue(held, Database.class);
        database.setLocationUri("s3://bucket/returns/");
        database.setCreateTime(Instant.EPOCH);
        glue.createDatabase(database);
        athena.createDataCatalog(GlueServiceFixtures.REGION, "own_glue", "GLUE", null,
                Map.of("catalog-id", GlueServiceFixtures.ACCOUNT), List.of());

        JsonNode expected = MAPPER.createObjectNode().set("Database", MAPPER.readTree(held));
        for (ObjectNode request : List.of(request("returns"), request("RETURNS"),
                request("returns").put("CatalogName", "own_glue"))) {
            assertEquals(expected, call("GetDatabase", request, GlueServiceFixtures.REGION));
        }
        for (String catalog : List.of(AthenaService.DEFAULT_CATALOG, "own_glue")) {
            for (ObjectNode request : List.of(MAPPER.createObjectNode().put("CatalogName", catalog),
                    listing(catalog))) {
                assertDatabasesListed("[" + held + ",{\"Name\":\"sales\"}]", request);
            }
        }
    }

    @Test
    void listingDatabasesByNameLeavesOutTheirOtherMembers() throws Exception {
        glue.createDatabase(MAPPER.readValue(DESCRIBED, Database.class));

        assertDatabasesListed("[{\"Name\":\"returns\"},{\"Name\":\"sales\"}]",
                listing(AthenaService.DEFAULT_CATALOG, "NAME"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "default"})
    void readingAMissingDatabaseRelaysGluesRefusal(String database) {
        assertMetadataRefused("GetDatabase", request(database), relayedMissingDatabase(database));
    }

    @Test
    void readingATableReturnsItInAnyLetterCase() throws Exception {
        JsonNode table = call("GetTableMetadata", request("SALES").put("TableName", "Orders"),
                GlueServiceFixtures.REGION);

        assertEquals(TABLE, table.path("TableMetadata").path("Name").stringValue());
    }

    @Test
    void readingAMissingTableRelaysGluesRefusal() {
        for (String database : List.of("sales", "absent", "default")) {
            assertMetadataRefused("GetTableMetadata", request(database).put("TableName", "absent_table"),
                    relayedMissingTable());
        }
    }

    @Test
    void aTokenContinuesAfterThePageItCameWith() throws Exception {
        JsonNode first = list(request("sales").put("MaxResults", 2));
        assertEquals(NAMES.subList(0, 2), names(first));

        JsonNode last = list(request("sales").put("MaxResults", 2).put("NextToken", token(first)));
        assertEquals(NAMES.subList(2, 3), names(last));
        assertFalse(last.has("NextToken"));
    }

    @Test
    void aPageThatHoldsEveryTableHasNoToken() throws Exception {
        for (int maxResults : new int[] {NAMES.size(), 50}) {
            JsonNode page = list(request("sales").put("MaxResults", maxResults));
            assertEquals(NAMES, names(page));
            assertFalse(page.has("NextToken"));
        }
    }

    @Test
    void aPageHolds50TablesWithoutMaxResults() throws Exception {
        List<String> tables = IntStream.range(0, 51).mapToObj("t%02d"::formatted).toList();
        createTables("wide", tables);

        JsonNode first = list(request("wide"));
        assertEquals(tables.subList(0, 50), names(first));
        JsonNode last = list(request("wide").put("NextToken", token(first)));
        assertEquals(tables.subList(50, 51), names(last));
        assertFalse(last.has("NextToken"));
    }

    @Test
    void onlyTheTablesTheExpressionFindsArePaged() throws Exception {
        JsonNode first = list(request("sales").put("Expression", "orders*").put("MaxResults", 1));
        assertEquals(List.of(TABLE), names(first));

        JsonNode last = list(request("sales").put("Expression", "orders*").put("MaxResults", 1)
                .put("NextToken", token(first)));
        assertEquals(List.of("orders_old"), names(last));
        assertFalse(last.has("NextToken"));
    }

    @Test
    void aTokenContinuesAfterItsLastTableIsDeleted() throws Exception {
        String token = token(list(request("sales").put("MaxResults", 1)));
        glue.deleteTable("sales", TABLE);

        assertEquals(NAMES.subList(1, 3), names(list(request("sales").put("NextToken", token))));
    }

    @Test
    void aTokenContinuesTheDatabaseInAnyLetterCase() throws Exception {
        String token = token(list(request("sales").put("MaxResults", 2)));

        assertEquals(List.of(VIEW), names(list(request("SALES").put("NextToken", token))));
    }

    @Test
    void aTokenIsRefusedOutsideTheListingItCameFrom() throws Exception {
        createTables("returns", NAMES);
        athena.createDataCatalog(GlueServiceFixtures.REGION, "own_glue", "GLUE", null,
                Map.of("catalog-id", GlueServiceFixtures.ACCOUNT), List.of());
        String token = token(list(request("sales").put("MaxResults", 1)));
        String filtered = token(list(request("sales").put("Expression", "orders*").put("MaxResults", 1)));

        assertInvalidToken(request("returns").put("NextToken", token));
        assertInvalidToken(request("sales").put("CatalogName", "own_glue").put("NextToken", token));
        assertInvalidToken(request("sales").put("Expression", "orders*").put("NextToken", token));
        assertInvalidToken(request("sales").put("NextToken", filtered));
        assertInvalidToken(request("sales").put("Expression", "orders|v_*").put("NextToken", filtered));
        assertInvalidToken(request("sales").put("NextToken", "not-a-token"));
        assertInvalidToken(request("sales").put("NextToken", token), "eu-west-1");
    }

    @Test
    void theLongestNamesGiveATokenTheCallAccepts() throws Exception {
        String database = "d".repeat(128);
        String longest = "\u8868".repeat(254);
        createTables(database, List.of(longest + "a", longest + "b"));
        String expression = longest.charAt(0) + "*|" + "w".repeat(253);

        String token = token(list(request(database).put("Expression", expression).put("MaxResults", 1)));
        assertEquals(List.of(longest + "b"),
                names(list(request(database).put("Expression", expression).put("NextToken", token))));
    }

    @Test
    void aPageSizeOrTokenOutsideTheModelIsRefused() {
        for (ObjectNode request : List.of(request("sales").put("MaxResults", 0), request("sales").put("MaxResults", 51),
                request("sales").put("NextToken", ""), request("sales").put("NextToken", "A".repeat(1025)))) {
            assertInvalidRequest(request, GlueServiceFixtures.REGION);
        }
    }

    private void createTables(String database, List<String> names) {
        glue.createDatabase(new Database(database));
        names.forEach(name -> createTable(database, name));
    }

    private void createTable(String database, String name) {
        Table table = new Table();
        table.setName(name);
        glue.createTable(database, table);
    }

    private void assertInvalidToken(ObjectNode request) {
        assertInvalidToken(request, GlueServiceFixtures.REGION);
    }

    private void assertInvalidToken(ObjectNode request, String region) {
        assertEquals("Invalid NextToken.", assertInvalidRequest(request, region).getMessage());
    }

    private void assertMetadataRefused(String action, ObjectNode request, Matcher<String> message) {
        AwsException refused = assertRefused("MetadataException", action, request, GlueServiceFixtures.REGION);
        assertThat(refused.getMessage(), message);
    }

    private void assertDatabasesListed(String databases, ObjectNode request) throws Exception {
        assertEquals(MAPPER.createObjectNode().set("DatabaseList", MAPPER.readTree(databases)),
                call("ListDatabases", request, GlueServiceFixtures.REGION));
    }

    private AwsException assertInvalidRequest(ObjectNode request, String region) {
        return assertRefused("InvalidRequestException", "ListTableMetadata", request, region);
    }

    private AwsException assertRefused(String code, String action, ObjectNode request, String region) {
        AwsException refused = assertThrows(AwsException.class, () -> call(action, request, region),
                () -> action + " " + request);
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        return refused;
    }

    private List<String> tableNames(String expression) throws Exception {
        ObjectNode request = request("sales");
        if (expression != null) {
            request.put("Expression", expression);
        }
        return names(list(request));
    }

    private static ObjectNode request(String database) {
        return MAPPER.createObjectNode()
                .put("CatalogName", AthenaService.DEFAULT_CATALOG).put("DatabaseName", database);
    }

    /** A ListDatabases request whose AttributesToGet is a list, empty for no attribute. */
    private static ObjectNode listing(String catalog, String... attributes) {
        ObjectNode request = MAPPER.createObjectNode().put("CatalogName", catalog);
        request.set("AttributesToGet", MAPPER.valueToTree(attributes));
        return request;
    }

    private JsonNode list(ObjectNode request) throws Exception {
        return list(request, GlueServiceFixtures.REGION);
    }

    private JsonNode list(ObjectNode request, String region) throws Exception {
        return call("ListTableMetadata", request, region);
    }

    private JsonNode call(String action, ObjectNode request, String region) throws Exception {
        try (Response response = handler.handle(action, request, region)) {
            return MAPPER.valueToTree(response.getEntity());
        }
    }

    private static List<String> names(JsonNode page) {
        return page.path("TableMetadataList").valueStream().map(table -> table.path("Name").stringValue()).toList();
    }

    private static String token(JsonNode page) {
        assertTrue(page.path("NextToken").isString(), "the page has no NextToken");
        return page.path("NextToken").stringValue();
    }
}
