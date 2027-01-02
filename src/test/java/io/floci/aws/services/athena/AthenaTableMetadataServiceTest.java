package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ClientTokens;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Column;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.StorageDescriptor;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.LONGEST_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.MALFORMED_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.NAMES;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TABLE;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TOO_LONG_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingDatabase;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedMissingName;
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

    /** One character short of the 255 a name may have, each of three bytes. */
    private static final String LONGEST_NAME = "\u8868".repeat(254);

    /** The paged listings, each with the member that holds its items. */
    private enum Listing {
        DATABASES("ListDatabases", "DatabaseList"),
        TABLES("ListTableMetadata", "TableMetadataList");

        private final String action;
        private final String items;

        Listing(String action, String items) {
            this.action = action;
            this.items = items;
        }
    }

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
                mock(AthenaPreparedStatements.class), MAPPER,
                new ClientTokens(wiring.regions()));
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
        assertInvalidRequest(request("sales").put("Expression", TOO_LONG_PATTERN));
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
    void aMissingDatabaseIsRefusedBeforeItsExpressionTokenOrAttributes() throws Exception {
        String token = token(list(request("sales").put("MaxResults", 1)));

        for (ObjectNode request : List.of(request("absent").put("Expression", MALFORMED_PATTERN),
                request("absent").put("NextToken", "not-a-token"), request("absent").put("NextToken", token),
                withAttributes(request("absent"), "TABLE_TYPE"))) {
            assertMetadataRefused("ListTableMetadata", request, relayedMissingDatabase("absent"));
        }
    }

    @Test
    void aRequestOutsideTheModelIsRefusedBeforeItsMissingDatabase() {
        for (ObjectNode request : List.of(request("absent").put("MaxResults", 51),
                request("absent").put("NextToken", ""), request("absent").put("Expression", TOO_LONG_PATTERN),
                withAttributes(request("absent"), "COLUMNS"))) {
            assertInvalidRequest(request);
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
        registerOwnGlueCatalog();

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
    @CsvSource(delimiter = '|', textBlock = """
            NAME            | {"Name":"typed","Parameters":{}}
            NAME,NAME       | {"Name":"typed","Parameters":{}}
            NAME,TABLE_TYPE | {"Name":"typed","TableType":"VIRTUAL_VIEW","Parameters":{}}
            TABLE_TYPE,NAME | {"Name":"typed","TableType":"VIRTUAL_VIEW","Parameters":{}}
            """)
    void listingTablesByAttributeLeavesOutTheirOtherMembers(String attributes, String expected) throws Exception {
        createTypedTable();

        assertEquals(MAPPER.readTree("[" + expected + "]"),
                list(withAttributes(request("sales").put("Expression", "typed"), attributes.split(",")))
                        .path("TableMetadataList"));
    }

    @Test
    void listingTablesWithoutAttributesReturnsEveryMember() throws Exception {
        createTypedTable();

        assertEquals(MAPPER.readTree("""
                [{"Name":"typed","CreateTime":0,"LastAccessTime":0,"TableType":"VIRTUAL_VIEW",
                "Columns":[{"Name":"id","Type":"bigint"}],"Parameters":{"comment":"Presto View"},
                "PartitionKeys":[{"Name":"day","Type":"date"}]}]"""),
                MAPPER.readTree(list(request("sales").put("Expression", "typed")).path("TableMetadataList").toString()));
    }

    @Test
    void attributesWithoutNameRelayGluesRefusalBeforeThatOfTheExpressionOrToken() {
        for (ObjectNode request : List.of(request("sales"), request("default"),
                request("sales").put("Expression", MALFORMED_PATTERN),
                request("sales").put("NextToken", "not-a-token"))) {
            assertMetadataRefused("ListTableMetadata", withAttributes(request, "TABLE_TYPE"), relayedMissingName());
        }
    }

    /** The wording follows the API model. No recording has AWS's for this member. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            [] | Member must have length greater than or equal to 1
            ["name"] | Member must satisfy constraint: [Member must satisfy enum value set: [NAME, TABLE_TYPE], Member must not be null]
            ["NAME","COLUMNS"] | Member must satisfy constraint: [Member must satisfy enum value set: [NAME, TABLE_TYPE], Member must not be null]
            ["NAME","TABLE_TYPE","NAME"] | Member must have length less than or equal to 2
            """)
    void attributesOutsideTheModelAreRefused(String attributes, String constraint) throws Exception {
        ObjectNode request = request("sales");
        request.set("AttributesToGet", MAPPER.readTree(attributes));

        assertEquals("1 validation error detected: Value at 'attributesToGet' failed to satisfy constraint: "
                + constraint, assertRefused("InvalidRequestException", "ListTableMetadata", request,
                GlueServiceFixtures.REGION).getMessage());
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
    void namesAloneArePagedToo() throws Exception {
        glue.createDatabase(MAPPER.readValue(DESCRIBED, Database.class));
        glue.createDatabase(MAPPER.readValue(DESCRIBED.replace("returns", "stock"), Database.class));

        List<JsonNode> databases = pages(Listing.DATABASES, listing(AthenaService.DEFAULT_CATALOG, "NAME"), 1).stream()
                .map(page -> page.path("DatabaseList")).toList();
        assertEquals(List.of(MAPPER.readTree("[{\"Name\":\"returns\"}]"), MAPPER.readTree("[{\"Name\":\"sales\"}]"),
                MAPPER.readTree("[{\"Name\":\"stock\"}]")), databases);
    }

    @ParameterizedTest
    @EnumSource
    void aTokenContinuesTheListingWhateverAttributesAreAskedFor(Listing listing) throws Exception {
        ObjectNode whole = hold(listing, NAMES);
        ObjectNode named = withAttributes(whole.deepCopy(), "NAME");

        for (List<ObjectNode> requests : List.of(List.of(named, whole), List.of(whole, named))) {
            String token = token(list(listing, requests.getFirst().deepCopy().put("MaxResults", 1)));
            ObjectNode next = requests.getLast();

            JsonNode rest = list(listing, next.deepCopy().put("NextToken", token));
            assertEquals(NAMES.subList(1, 3), names(rest));
            assertEquals(members(listing, list(listing, next)), members(listing, rest));
        }
    }

    @ParameterizedTest
    @EnumSource
    void followingTheTokensListsEveryItemOnce(Listing listing) throws Exception {
        ObjectNode request = hold(listing, NAMES);

        for (int maxResults : new int[] {1, 2, NAMES.size(), 50}) {
            assertPaged(NAMES, listing, request, maxResults);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aPageHolds50ItemsWithoutMaxResults(Listing listing) throws Exception {
        List<String> items = IntStream.range(0, 51).mapToObj("t%02d"::formatted).toList();
        ObjectNode request = hold(listing, items);

        JsonNode first = list(listing, request);
        assertEquals(items.subList(0, 50), names(first));
        JsonNode last = list(listing, request.put("NextToken", token(first)));
        assertEquals(items.subList(50, 51), names(last));
        assertFalse(last.has("NextToken"));
    }

    @Test
    void onlyTheTablesTheExpressionFindsArePaged() throws Exception {
        assertPaged(List.of(TABLE, "orders_old"), Listing.TABLES, request("sales").put("Expression", "orders*"), 1);
    }

    @ParameterizedTest
    @EnumSource
    void aTokenContinuesAfterItsLastItemWhateverIsCreatedOrDeleted(Listing listing) throws Exception {
        ObjectNode request = hold(listing, NAMES);
        String token = token(list(listing, request.put("MaxResults", 1)));
        delete(listing, TABLE);
        create(listing, "a_new_first");
        create(listing, "z_new_last");

        assertEquals(List.of("orders_old", VIEW, "z_new_last"),
                names(list(listing, request.put("MaxResults", 50).put("NextToken", token))));
    }

    @Test
    void aTokenContinuesTheDatabaseInAnyLetterCase() throws Exception {
        String token = token(list(request("sales").put("MaxResults", 2)));

        assertEquals(List.of(VIEW), names(list(request("SALES").put("NextToken", token))));
    }

    @ParameterizedTest
    @EnumSource
    void aTokenIsRefusedOutsideTheCatalogOrRegionItCameFrom(Listing listing) throws Exception {
        registerOwnGlueCatalog();
        ObjectNode request = hold(listing, NAMES);
        String token = token(list(listing, request.deepCopy().put("MaxResults", 1)));

        assertInvalidToken(listing, request.deepCopy().put("CatalogName", "own_glue").put("NextToken", token),
                GlueServiceFixtures.REGION);
        assertInvalidToken(listing, request.deepCopy().put("NextToken", "not-a-token"), GlueServiceFixtures.REGION);
        assertInvalidToken(listing, request.deepCopy().put("NextToken", token), "eu-west-1");
    }

    @Test
    void aTokenOfOneListingIsRefusedByTheOther() throws Exception {
        glue.createDatabase(new Database("returns"));
        String databases = token(list(Listing.DATABASES, request("sales").put("MaxResults", 1)));
        String tables = token(list(request("sales").put("MaxResults", 1)));

        assertInvalidToken(request("sales").put("NextToken", databases));
        assertInvalidToken(Listing.DATABASES, request("sales").put("NextToken", tables), GlueServiceFixtures.REGION);
    }

    @Test
    void aTokenIsRefusedOutsideTheDatabaseOrExpressionItCameFrom() throws Exception {
        createTables("returns", NAMES);
        String token = token(list(request("sales").put("MaxResults", 1)));
        String filtered = token(list(request("sales").put("Expression", "orders*").put("MaxResults", 1)));

        assertInvalidToken(request("returns").put("NextToken", token));
        assertInvalidToken(request("sales").put("Expression", "orders*").put("NextToken", token));
        assertInvalidToken(request("sales").put("NextToken", filtered));
        assertInvalidToken(request("sales").put("Expression", "orders|v_*").put("NextToken", filtered));
    }

    @ParameterizedTest
    @EnumSource
    void theLongestNamesGiveATokenTheCallAccepts(Listing listing) throws Exception {
        List<String> longest = List.of(LONGEST_NAME + "a", LONGEST_NAME + "b");

        assertPaged(longest, listing, hold(listing, longest), 1);
    }

    @Test
    void theLongestDatabaseAndExpressionGiveATokenTheCallAccepts() throws Exception {
        String database = "d".repeat(128);
        List<String> longest = List.of(LONGEST_NAME + "a", LONGEST_NAME + "b");
        createTables(database, longest);

        assertPaged(longest, Listing.TABLES, request(database)
                .put("Expression", LONGEST_NAME.charAt(0) + "*|" + "w".repeat(253)), 1);
    }

    @ParameterizedTest
    @EnumSource
    void aPageSizeOrTokenOutsideTheModelIsRefused(Listing listing) {
        for (ObjectNode request : List.of(request("sales").put("MaxResults", 0), request("sales").put("MaxResults", 51),
                request("sales").put("NextToken", ""), request("sales").put("NextToken", "A".repeat(1025)))) {
            assertRefused("InvalidRequestException", listing.action, request, GlueServiceFixtures.REGION);
        }
    }

    /** Makes {@code names} all that {@code listing} finds, and returns the request for it. */
    private ObjectNode hold(Listing listing, List<String> names) {
        glue.deleteDatabase("sales");
        if (listing == Listing.TABLES) {
            glue.createDatabase(new Database("sales"));
        }
        names.forEach(name -> create(listing, name));
        return switch (listing) {
            case DATABASES -> MAPPER.createObjectNode().put("CatalogName", AthenaService.DEFAULT_CATALOG);
            case TABLES -> request("sales");
        };
    }

    private void create(Listing listing, String name) {
        switch (listing) {
            case DATABASES -> {
                Database database = new Database(name);
                database.setDescription("Returned orders");
                glue.createDatabase(database);
            }
            case TABLES -> createTable("sales", name);
        }
    }

    private void delete(Listing listing, String name) {
        switch (listing) {
            case DATABASES -> glue.deleteDatabase(name);
            case TABLES -> glue.deleteTable("sales", name);
        }
    }

    private void registerOwnGlueCatalog() {
        athena.createDataCatalog(GlueServiceFixtures.REGION, "own_glue", "GLUE", null,
                Map.of("catalog-id", GlueServiceFixtures.ACCOUNT), List.of());
    }

    /** Asserts that following the tokens gives {@code names} in full pages, but for the last one. */
    private void assertPaged(List<String> names, Listing listing, ObjectNode request, int maxResults) throws Exception {
        List<List<String>> expected = new ArrayList<>();
        for (int start = 0; start < names.size(); start += maxResults) {
            expected.add(names.subList(start, Math.min(start + maxResults, names.size())));
        }
        assertEquals(expected, pages(listing, request, maxResults).stream()
                .map(AthenaTableMetadataServiceTest::names).toList());
    }

    /** Every page of {@code listing}, up to the one without a token. */
    private List<JsonNode> pages(Listing listing, ObjectNode request, int maxResults) throws Exception {
        ObjectNode next = request.deepCopy().put("MaxResults", maxResults);
        List<JsonNode> pages = new ArrayList<>(List.of(list(listing, next)));
        while (pages.getLast().has("NextToken")) {
            assertTrue(pages.size() < 10, "the tokens do not come to an end");
            pages.add(list(listing, next.put("NextToken", token(pages.getLast()))));
        }
        return pages;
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

    /** A view with every member Athena has for a table. */
    private void createTypedTable() {
        Table table = new Table();
        table.setName("typed");
        table.setCreateTime(Instant.EPOCH);
        table.setLastAccessTime(Instant.EPOCH);
        table.setTableType("VIRTUAL_VIEW");
        table.setParameters(Map.of("comment", "Presto View"));
        table.setPartitionKeys(List.of(new Column("day", "date")));
        StorageDescriptor storage = new StorageDescriptor();
        storage.setColumns(List.of(new Column("id", "bigint")));
        table.setStorageDescriptor(storage);
        glue.createTable("sales", table);
    }

    private void assertInvalidToken(ObjectNode request) {
        assertInvalidToken(Listing.TABLES, request, GlueServiceFixtures.REGION);
    }

    private void assertInvalidToken(Listing listing, ObjectNode request, String region) {
        assertEquals("Invalid NextToken.",
                assertRefused("InvalidRequestException", listing.action, request, region).getMessage());
    }

    private void assertMetadataRefused(String action, ObjectNode request, Matcher<String> message) {
        AwsException refused = assertRefused("MetadataException", action, request, GlueServiceFixtures.REGION);
        assertThat(refused.getMessage(), message);
    }

    private void assertDatabasesListed(String databases, ObjectNode request) throws Exception {
        assertEquals(MAPPER.createObjectNode().set("DatabaseList", MAPPER.readTree(databases)),
                call("ListDatabases", request, GlueServiceFixtures.REGION));
    }

    private void assertInvalidRequest(ObjectNode request) {
        assertRefused("InvalidRequestException", "ListTableMetadata", request, GlueServiceFixtures.REGION);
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
        return withAttributes(MAPPER.createObjectNode().put("CatalogName", catalog), attributes);
    }

    private static ObjectNode withAttributes(ObjectNode request, String... attributes) {
        request.set("AttributesToGet", MAPPER.valueToTree(attributes));
        return request;
    }

    private JsonNode list(ObjectNode request) throws Exception {
        return list(Listing.TABLES, request);
    }

    private JsonNode list(Listing listing, ObjectNode request) throws Exception {
        JsonNode page = call(listing.action, request, GlueServiceFixtures.REGION);
        assertTrue(page.path(listing.items).isArray(), () -> listing + " " + page);
        return page;
    }

    private JsonNode call(String action, ObjectNode request, String region) throws Exception {
        try (Response response = handler.handle(action, request, region)) {
            return MAPPER.valueToTree(response.getEntity());
        }
    }

    private static List<String> names(JsonNode page) {
        return Arrays.stream(Listing.values()).flatMap(listing -> page.path(listing.items).valueStream())
                .map(item -> item.path("Name").stringValue()).toList();
    }

    /** The members the items of {@code page} have between them. */
    private static Set<String> members(Listing listing, JsonNode page) {
        return page.path(listing.items).valueStream().flatMap(item -> item.propertyNames().stream())
                .collect(Collectors.toSet());
    }

    private static String token(JsonNode page) {
        assertTrue(page.path("NextToken").isString(), "the page has no NextToken");
        return page.path("NextToken").stringValue();
    }
}
