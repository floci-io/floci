package com.floci.test;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.*;
import software.amazon.awssdk.services.athena.model.Tag; // Athena's, not the Tag JUnit's wildcard brings in
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Athena Query Execution")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@ResourceLock("floci-duck")
class AthenaTest {

    private static AthenaClient athena;
    private static String queryExecutionId;

    @BeforeAll
    static void setup() {
        athena = TestFixtures.athenaClient();
    }

    @AfterAll
    static void cleanup() {
        if (athena != null) {
            athena.close();
        }
    }

    @Test
    @Order(1)
    @DisplayName("Start query execution returns an execution ID")
    void startQueryExecution() {
        StartQueryExecutionResponse response = athena.startQueryExecution(
                StartQueryExecutionRequest.builder()
                        .queryString("SELECT 1 AS value")
                        .workGroup("primary")
                        .resultConfiguration(ResultConfiguration.builder()
                                .outputLocation("s3://floci-athena-results/sdk-tests/")
                                .build())
                        .build());

        assertThat(response.queryExecutionId()).isNotBlank();
        queryExecutionId = response.queryExecutionId();
    }

    @Test
    @Order(2)
    @DisplayName("Get query execution returns execution details")
    void getQueryExecution() {
        GetQueryExecutionResponse response = athena.getQueryExecution(
                GetQueryExecutionRequest.builder()
                        .queryExecutionId(queryExecutionId)
                        .build());

        QueryExecution execution = response.queryExecution();
        assertThat(execution.queryExecutionId()).isEqualTo(queryExecutionId);
        assertThat(execution.query()).isEqualTo("SELECT 1 AS value");
        assertThat(execution.status().state()).isIn(
                QueryExecutionState.RUNNING, QueryExecutionState.SUCCEEDED);
    }

    @Test
    @Order(3)
    @DisplayName("Get query results returns result set")
    void getQueryResults() throws InterruptedException {
        QueryExecutionStatus status = TestFixtures.awaitAthenaQueryTerminal(
                athena, queryExecutionId, Duration.ofSeconds(60));
        assertThat(status.state())
                .as("Athena query did not succeed: %s", status.stateChangeReason())
                .isEqualTo(QueryExecutionState.SUCCEEDED);

        GetQueryResultsResponse results = athena.getQueryResults(
                GetQueryResultsRequest.builder()
                        .queryExecutionId(queryExecutionId)
                        .build());

        assertThat(results.resultSet()).isNotNull();
    }

    @Test
    @Order(4)
    @DisplayName("List query executions includes started execution")
    void listQueryExecutions() {
        ListQueryExecutionsResponse response = athena.listQueryExecutions(
                ListQueryExecutionsRequest.builder().build());

        assertThat(response.queryExecutionIds()).contains(queryExecutionId);
    }

    @Test
    @Order(5)
    @DisplayName("Get non-existent query execution throws InvalidRequestException")
    void getQueryExecutionNotFound() {
        assertThatThrownBy(() -> athena.getQueryExecution(
                GetQueryExecutionRequest.builder()
                        .queryExecutionId("00000000-0000-0000-0000-000000000000")
                        .build()))
                .isInstanceOf(InvalidRequestException.class);
    }

    /**
     * Reproduces issue #1498: the AthenaClient fails to unmarshal the {@code CreationTime} field returned by Floci's
     * {@code GetWorkGroup} response.
     */
    @Test
    @Order(6)
    @DisplayName("getWorkGroup must unmarshal creationTime successfully")
    void getWorkGroupCreationTimeCanBeUnmarshalledBySdk() {
        String groupName = UUID.randomUUID().toString();
        athena.createWorkGroup(
                CreateWorkGroupRequest.builder()
                        .name(groupName)
                        .build()
        );

        GetWorkGroupResponse response = athena.getWorkGroup(
                GetWorkGroupRequest.builder()
                        .workGroup(groupName)
                        .build()
        );

        Instant creationTime = response.workGroup().creationTime();
        assertThat(creationTime)
                .as("creationTime must be parseable by the AWS SDK")
                .isNotNull();
    }

    @Test
    @Order(6)
    @DisplayName("listWorkGroups returns the summary members of a work group")
    void listWorkGroupsReturnsSummaryMembers() {
        String groupName = UUID.randomUUID().toString();
        athena.createWorkGroup(
                CreateWorkGroupRequest.builder()
                        .name(groupName)
                        .description("reporting queries")
                        .build()
        );

        WorkGroupSummary summary = athena.listWorkGroupsPaginator(request -> {}).stream()
                .flatMap(page -> page.workGroups().stream())
                .filter(workGroup -> groupName.equals(workGroup.name()))
                .findFirst()
                .orElseThrow();

        assertThat(summary.description()).isEqualTo("reporting queries");
        assertThat(summary.creationTime()).isNotNull();
        assertThat(summary.engineVersion().selectedEngineVersion()).isEqualTo("AUTO");
        assertThat(summary.engineVersion().effectiveEngineVersion()).isEqualTo("Athena engine version 3");
    }

    @Test
    @Order(7)
    @DisplayName("Table metadata unmarshals its timestamps, and AttributesToGet leaves the rest of it out")
    void tableMetadataIsReadWholeOrByAttribute() {
        GlueClient glue = TestFixtures.glueClient();
        String dbName = "athena_ts_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String tableName = "orders";

        glue.createDatabase(r -> r.databaseInput(i -> i.name(dbName)));
        glue.createTable(r -> r
                .databaseName(dbName)
                .tableInput(t -> t
                        .name(tableName)
                        .tableType("EXTERNAL_TABLE")
                        .storageDescriptor(
                                sd -> sd
                                        .location("s3://test-bucket/" + dbName + "/")
                                        .columns(c -> c.name("id").type("string"))
                        )
                )
        );

        try {
            GetTableMetadataResponse response = athena.getTableMetadata(
                    GetTableMetadataRequest.builder()
                            .catalogName("AwsDataCatalog")
                            .databaseName(dbName)
                            .tableName(tableName)
                            .build()
            );

            assertThat(response.tableMetadata().createTime())
                    .as("createTime must be parseable by the AWS SDK")
                    .isNotNull();
            assertThat(response.tableMetadata().lastAccessTime())
                    .as("lastAccessTime must be parseable by the AWS SDK")
                    .isNotNull();

            assertThat(athena.listTableMetadata(r -> r.catalogName("AwsDataCatalog").databaseName(dbName)
                    .attributesToGet(TableAttributes.NAME, TableAttributes.TABLE_TYPE)).tableMetadataList())
                    .containsExactly(TableMetadata.builder()
                            .name(tableName).tableType("EXTERNAL_TABLE").parameters(Map.of()).build());
        } finally {
            try {
                glue.deleteTable(r -> r.databaseName(dbName).name(tableName));
                glue.deleteDatabase(r -> r.name(dbName));
            } catch (Exception ignored) {
                // Best-effort test cleanup
            }
            glue.close();
        }
    }

    @Test
    @Order(8)
    @DisplayName("CREATE DATABASE through Athena updates the Glue catalog")
    void createDatabaseDdlUsesGlueCatalog() throws InterruptedException {
        String dbName = "athena_ddl_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String location = "s3://test-bucket/" + dbName + "/";

        try (GlueClient glue = TestFixtures.glueClient()) {
            try {
                StartQueryExecutionResponse started = athena.startQueryExecution(
                        StartQueryExecutionRequest.builder()
                                .queryString("CREATE DATABASE IF NOT EXISTS " + dbName
                                        + " COMMENT 'Returned orders' LOCATION '" + location + "'")
                                .workGroup("primary")
                                .build());

                QueryExecutionStatus status = TestFixtures.awaitAthenaQueryTerminal(
                        athena, started.queryExecutionId(), Duration.ofSeconds(60));
                assertThat(status.state())
                        .as("Athena DDL did not succeed: %s", status.stateChangeReason())
                        .isEqualTo(QueryExecutionState.SUCCEEDED);

                QueryExecution execution = athena.getQueryExecution(r -> r
                        .queryExecutionId(started.queryExecutionId())).queryExecution();
                assertThat(execution.statementType()).isEqualTo(StatementType.DDL);
                assertThat(execution.resultConfiguration().outputLocation())
                        .endsWith("/" + started.queryExecutionId() + ".txt");

                GetQueryResultsResponse results = athena.getQueryResults(r -> r
                        .queryExecutionId(started.queryExecutionId()));
                assertThat(results.resultSet().rows()).isEmpty();
                assertThat(results.resultSet().resultSetMetadata().columnInfo()).isEmpty();

                assertThat(glue.getDatabase(r -> r.name(dbName)).database().locationUri())
                        .isEqualTo(location);
                Database database = athena.getDatabase(r -> r.catalogName("AwsDataCatalog").databaseName(dbName))
                        .database();
                assertThat(database.name()).isEqualTo(dbName);
                assertThat(database.description()).isEqualTo("Returned orders");
                assertThat(athena.listDatabasesPaginator(r -> r.catalogName("AwsDataCatalog").maxResults(1)).stream()
                        .flatMap(page -> page.databaseList().stream()))
                        .contains(database)
                        .doesNotHaveDuplicates();
            } finally {
                try {
                    glue.deleteDatabase(r -> r.name(dbName));
                } catch (Exception ignored) {
                    // Best-effort test cleanup
                }
            }
        }
    }

    /**
     * Reproduces issue #2859: Athena queries referencing tables with qualified names (e.g.
     * {@code FROM shop.orders}) failed with "schema does not exist" when DuckDB schemas were not
     * registered for Glue databases.
     */
    @Test
    @Order(9)
    @DisplayName("Query table with qualified database schema resolves and executes")
    void queryTableWithQualifiedDatabaseSchemaResolves() throws InterruptedException {
        String uniqueSuffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String dbName = "shop_" + uniqueSuffix;
        String tableName = "orders";
        String bucketName = "athena-compat-" + uniqueSuffix;
        String dataPrefix = "orders/";
        String location = "s3://" + bucketName + "/" + dataPrefix;

        try (GlueClient glue = TestFixtures.glueClient();
             S3Client s3 = TestFixtures.s3Client()) {

            s3.createBucket(r -> r.bucket(bucketName));
            s3.putObject(r -> r.bucket(bucketName).key(dataPrefix + "orders.json"),
                    RequestBody.fromString(
                            "{\"customer\":\"ana\",\"amount\":10}\n{\"customer\":\"leo\",\"amount\":7}\n"));

            glue.createDatabase(r -> r.databaseInput(i -> i.name(dbName)));
            glue.createTable(r -> r
                    .databaseName(dbName)
                    .tableInput(t -> t
                            .name(tableName)
                            .tableType("EXTERNAL_TABLE")
                            .storageDescriptor(sd -> sd
                                    .location(location)
                                    .inputFormat("org.apache.hadoop.mapred.TextInputFormat")
                                    .outputFormat("org.apache.hadoop.hive.ql.io.HiveIgnoreKeyTextOutputFormat")
                                    .serdeInfo(s -> s
                                            .serializationLibrary("org.openx.data.jsonserde.JsonSerDe")
                                            .parameters(Map.of("serialization.format", "1")))
                                    .columns(
                                            software.amazon.awssdk.services.glue.model.Column.builder().name("customer").type("string").build(),
                                            software.amazon.awssdk.services.glue.model.Column.builder().name("amount").type("int").build()
                                    )
                            )
                    )
            );

            try {
                // Qualified query without context database (issue #2859 exact shape)
                StartQueryExecutionResponse started = athena.startQueryExecution(
                        StartQueryExecutionRequest.builder()
                                .queryString("SELECT customer, sum(amount) as total FROM " + dbName + "." + tableName
                                        + " GROUP BY customer ORDER BY customer")
                                .workGroup("primary")
                                .resultConfiguration(ResultConfiguration.builder()
                                        .outputLocation("s3://" + bucketName + "/results/")
                                        .build())
                                .build());

                QueryExecutionStatus status = TestFixtures.awaitAthenaQueryTerminal(
                        athena, started.queryExecutionId(), Duration.ofSeconds(60));
                assertThat(status.state())
                        .as("Athena qualified query did not succeed: %s", status.stateChangeReason())
                        .isEqualTo(QueryExecutionState.SUCCEEDED);

                GetQueryResultsResponse results = athena.getQueryResults(r -> r
                        .queryExecutionId(started.queryExecutionId()));
                assertThat(results.resultSet().rows()).hasSizeGreaterThanOrEqualTo(3);

                // Unqualified query with context database (context alias verification)
                StartQueryExecutionResponse startedUnqualified = athena.startQueryExecution(
                        StartQueryExecutionRequest.builder()
                                .queryString("SELECT customer, sum(amount) as total FROM " + tableName
                                        + " GROUP BY customer ORDER BY customer")
                                .queryExecutionContext(QueryExecutionContext.builder().database(dbName).build())
                                .workGroup("primary")
                                .resultConfiguration(ResultConfiguration.builder()
                                        .outputLocation("s3://" + bucketName + "/results/")
                                        .build())
                                .build());

                QueryExecutionStatus statusUnqualified = TestFixtures.awaitAthenaQueryTerminal(
                        athena, startedUnqualified.queryExecutionId(), Duration.ofSeconds(60));
                assertThat(statusUnqualified.state())
                        .as("Athena unqualified query did not succeed: %s", statusUnqualified.stateChangeReason())
                        .isEqualTo(QueryExecutionState.SUCCEEDED);
            } finally {
                try {
                    glue.deleteTable(r -> r.databaseName(dbName).name(tableName));
                    glue.deleteDatabase(r -> r.name(dbName));
                } catch (Exception ignored) {
                    // Best-effort test cleanup
                }
                try {
                    s3.listObjectsV2(r -> r.bucket(bucketName)).contents().forEach(obj ->
                            s3.deleteObject(r -> r.bucket(bucketName).key(obj.key())));
                    s3.deleteBucket(r -> r.bucket(bucketName));
                } catch (Exception ignored) {
                    // Best-effort test cleanup
                }
            }
        }
    }

    /**
     * github.com/floci-io/floci/issues/2791: terraform-provider-aws's read/refresh for
     * aws_athena_workgroup calls ListTagsForResource unconditionally. Round-trips through the
     * real AthenaClient (rather than raw JSON) to validate the request/response shapes.
     */
    @Test
    @Order(10)
    @DisplayName("listTagsForResource returns the tags set on workgroup creation")
    void listTagsForResourceReturnsTagsSetOnCreation() {
        String groupName = TestFixtures.uniqueName("sdk-tags");
        athena.createWorkGroup(CreateWorkGroupRequest.builder()
                .name(groupName)
                .tags(Tag.builder()
                        .key("env").value("prod").build())
                .build());

        ListTagsForResourceResponse response = athena.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .resourceARN(TestFixtures.arn("athena", "000000000000", "workgroup/" + groupName))
                        .build());

        assertThat(response.tags()).hasSize(1);
        assertThat(response.tags().get(0).key()).isEqualTo("env");
        assertThat(response.tags().get(0).value()).isEqualTo("prod");
    }

    @Test
    @Order(11)
    @DisplayName("updateWorkGroup round-trips changes through the Athena SDK")
    void updateWorkGroupRoundTripsThroughSdk() {
        String groupName = TestFixtures.uniqueName("sdk-update");
        athena.createWorkGroup(CreateWorkGroupRequest.builder()
                .name(groupName)
                .description("before")
                .configuration(WorkGroupConfiguration.builder()
                        .resultConfiguration(ResultConfiguration.builder()
                                .outputLocation("s3://before/results/")
                                .build())
                        .enforceWorkGroupConfiguration(true)
                        .build())
                .build());

        athena.updateWorkGroup(UpdateWorkGroupRequest.builder()
                .workGroup(groupName)
                .description("after")
                .state(WorkGroupState.DISABLED)
                .configurationUpdates(WorkGroupConfigurationUpdates.builder()
                        .resultConfigurationUpdates(ResultConfigurationUpdates.builder()
                                .outputLocation("s3://after/results/")
                                .build())
                        .enforceWorkGroupConfiguration(false)
                        .publishCloudWatchMetricsEnabled(true)
                        .build())
                .build());

        WorkGroup workGroup = athena.getWorkGroup(r -> r.workGroup(groupName)).workGroup();
        assertThat(workGroup.description()).isEqualTo("after");
        assertThat(workGroup.state()).isEqualTo(WorkGroupState.DISABLED);
        assertThat(workGroup.configuration().resultConfiguration().outputLocation())
                .isEqualTo("s3://after/results/");
        assertThat(workGroup.configuration().enforceWorkGroupConfiguration()).isFalse();
        assertThat(workGroup.configuration().publishCloudWatchMetricsEnabled()).isTrue();
    }

    @Test
    @Order(12)
    @DisplayName("a query in a work group that enforces its configuration writes its result there")
    void aQueryWritesItsResultToTheLocationItsWorkGroupEnforces() throws InterruptedException {
        String groupName = TestFixtures.uniqueName("sdk-enforced");
        String bucket = TestFixtures.uniqueName("sdk-athena-wg");
        try (S3Client s3 = TestFixtures.s3Client()) {
            s3.createBucket(r -> r.bucket(bucket));
            try {
                athena.createWorkGroup(CreateWorkGroupRequest.builder()
                        .name(groupName)
                        .configuration(WorkGroupConfiguration.builder()
                                .resultConfiguration(ResultConfiguration.builder()
                                        .outputLocation("s3://" + bucket + "/enforced/")
                                        .build())
                                .enforceWorkGroupConfiguration(true)
                                .build())
                        .build());

                String id = athena.startQueryExecution(StartQueryExecutionRequest.builder()
                        .queryString("SELECT 1 AS value")
                        .workGroup(groupName)
                        .resultConfiguration(ResultConfiguration.builder()
                                .outputLocation("s3://" + bucket + "/query/")
                                .build())
                        .build()).queryExecutionId();

                QueryExecutionStatus status =
                        TestFixtures.awaitAthenaQueryTerminal(athena, id, Duration.ofSeconds(60));
                assertThat(status.state())
                        .as("Athena query did not succeed: %s", status.stateChangeReason())
                        .isEqualTo(QueryExecutionState.SUCCEEDED);
                QueryExecution execution = athena.getQueryExecution(r -> r.queryExecutionId(id)).queryExecution();
                assertThat(execution.workGroup()).isEqualTo(groupName);
                assertThat(execution.resultConfiguration().outputLocation())
                        .isEqualTo("s3://" + bucket + "/enforced/" + id + ".csv");
                assertThat(s3.listObjectsV2(r -> r.bucket(bucket)).contents())
                        .extracting(object -> object.key())
                        .contains("enforced/" + id + ".csv")
                        .noneMatch(key -> key.startsWith("query/"));
                assertThat(athena.getQueryResults(r -> r.queryExecutionId(id)).resultSet().rows()).hasSize(2);
            } finally {
                try {
                    athena.deleteWorkGroup(r -> r.workGroup(groupName).recursiveDeleteOption(true));
                } catch (Exception ignored) {
                    // Best-effort test cleanup
                }
                try {
                    TestFixtures.deleteBucketContents(s3, bucket);
                    s3.deleteBucket(r -> r.bucket(bucket));
                } catch (Exception ignored) {
                    // Best-effort test cleanup
                }
            }
        }
    }

    @Test
    @Order(13)
    @DisplayName("to_iso8601 writes a zoned timestamp with the wall time and offset of its zone")
    void toIso8601WritesAZonedTimestampInItsZone() throws InterruptedException {
        String id = athena.startQueryExecution(StartQueryExecutionRequest.builder()
                .queryString("SELECT "
                        + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 17:22:50.946', 'Asia/Tokyo')) AS named, "
                        + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 17:22:50.946', '+09:00')) AS by_offset, "
                        + "to_iso8601(from_iso8601_timestamp('2026-12-02T17:22:50.946+09:00')) AS parsed, "
                        + "to_iso8601(with_timezone(TIMESTAMP '2026-12-02 08:22:50.946', 'UTC')) AS utc")
                .workGroup("primary")
                .resultConfiguration(ResultConfiguration.builder()
                        .outputLocation("s3://floci-athena-results/sdk-tests/")
                        .build())
                .build()).queryExecutionId();

        QueryExecutionStatus status = TestFixtures.awaitAthenaQueryTerminal(athena, id, Duration.ofSeconds(60));
        assertThat(status.state())
                .as("Athena query did not succeed: %s", status.stateChangeReason())
                .isEqualTo(QueryExecutionState.SUCCEEDED);

        ResultSet results = athena.getQueryResults(r -> r.queryExecutionId(id)).resultSet();
        assertThat(results.rows()).hasSize(2);
        assertThat(results.rows().get(0).data()).extracting(Datum::varCharValue)
                .containsExactly("named", "by_offset", "parsed", "utc");
        assertThat(results.rows().get(1).data()).extracting(Datum::varCharValue)
                .containsExactly("2026-12-02T17:22:50.946+09:00", "2026-12-02T17:22:50.946+09:00",
                        "2026-12-02T17:22:50.946+09:00", "2026-12-02T08:22:50.946Z");
    }

    @Test
    @Order(14)
    @DisplayName("a named query round-trips through create, list, update and delete")
    void namedQueryRoundTripsThroughSdk() {
        String groupName = TestFixtures.uniqueName("sdk-named");
        athena.createWorkGroup(CreateWorkGroupRequest.builder().name(groupName).build());
        try {
            String id = athena.createNamedQuery(CreateNamedQueryRequest.builder()
                    .name("daily")
                    .database("default")
                    .queryString("SELECT 1")
                    .workGroup(groupName)
                    .build()).namedQueryId();

            assertThat(athena.listNamedQueries(r -> r.workGroup(groupName)).namedQueryIds())
                    .containsExactly(id);
            assertThat(athena.batchGetNamedQuery(r -> r.namedQueryIds(id)).namedQueries())
                    .extracting(NamedQuery::namedQueryId)
                    .containsExactly(id);

            athena.updateNamedQuery(r -> r.namedQueryId(id).name("renamed").queryString("SELECT 2"));

            NamedQuery namedQuery = athena.getNamedQuery(r -> r.namedQueryId(id)).namedQuery();
            assertThat(namedQuery.name()).isEqualTo("renamed");
            assertThat(namedQuery.queryString()).isEqualTo("SELECT 2");
            assertThat(namedQuery.workGroup()).isEqualTo(groupName);

            athena.deleteNamedQuery(r -> r.namedQueryId(id));

            assertThat(athena.listNamedQueries(r -> r.workGroup(groupName)).namedQueryIds()).isEmpty();
        } finally {
            athena.deleteWorkGroup(r -> r.workGroup(groupName).recursiveDeleteOption(true));
        }
    }

    @Test
    @Order(15)
    @DisplayName("untagResource removes every tag key it names")
    void untagResourceRemovesEveryKeyItNames() {
        String groupName = TestFixtures.uniqueName("sdk-untag");
        String arn = TestFixtures.arn("athena", "000000000000", "workgroup/" + groupName);
        athena.createWorkGroup(CreateWorkGroupRequest.builder().name(groupName).build());
        try {
            athena.tagResource(r -> r.resourceARN(arn).tags(
                    Tag.builder().key("team").value("data").build(),
                    Tag.builder().key("stage").value("dev").build(),
                    Tag.builder().key("owner").value("Alice").build()));

            athena.untagResource(r -> r.resourceARN(arn).tagKeys("team", "stage"));

            assertThat(athena.listTagsForResource(r -> r.resourceARN(arn)).tags())
                    .extracting(Tag::key)
                    .containsExactly("owner");
        } finally {
            athena.deleteWorkGroup(r -> r.workGroup(groupName));
        }
    }

    @Test
    @Order(16)
    @DisplayName("listWorkGroups pages through MaxResults and NextToken")
    void listWorkGroupsPagesThroughMaxResultsAndNextToken() {
        String first = TestFixtures.uniqueName("sdk-page");
        String second = TestFixtures.uniqueName("sdk-page");
        athena.createWorkGroup(CreateWorkGroupRequest.builder().name(first).build());
        athena.createWorkGroup(CreateWorkGroupRequest.builder().name(second).build());
        try {
            ListWorkGroupsResponse page = athena.listWorkGroups(r -> r.maxResults(1));

            assertThat(page.workGroups()).hasSize(1);
            assertThat(page.nextToken()).isNotBlank();

            List<ListWorkGroupsResponse> pages = athena.listWorkGroupsPaginator(r -> r.maxResults(1)).stream()
                    .toList();
            // A request that carries NextToken keeps the page size too.
            assertThat(pages).allSatisfy(response -> assertThat(response.workGroups()).hasSizeLessThanOrEqualTo(1));

            List<String> names = pages.stream()
                    .flatMap(response -> response.workGroups().stream())
                    .map(WorkGroupSummary::name)
                    .toList();
            assertThat(names).contains(first, second).doesNotHaveDuplicates();
        } finally {
            athena.deleteWorkGroup(r -> r.workGroup(first));
            athena.deleteWorkGroup(r -> r.workGroup(second));
        }
    }

    @Test
    @Order(17)
    @DisplayName("a data catalog round-trips through create, list, update and delete")
    void dataCatalogRoundTripsThroughSdk() {
        String name = TestFixtures.uniqueName("sdk-catalog");
        Map<String, String> parameters = Map.of("metadata-function",
                TestFixtures.arn("lambda", "000000000000", "function:catalog"));
        athena.createDataCatalog(r -> r.name(name).type(DataCatalogType.HIVE).parameters(parameters));
        try {
            assertThat(athena.listDataCatalogsPaginator(r -> {}).stream()
                    .flatMap(response -> response.dataCatalogsSummary().stream())
                    .map(DataCatalogSummary::catalogName))
                    .contains(name);

            athena.updateDataCatalog(r -> r.name(name).type(DataCatalogType.HIVE)
                    .description("updated").parameters(parameters));

            DataCatalog catalog = athena.getDataCatalog(r -> r.name(name)).dataCatalog();
            assertThat(catalog.type()).isEqualTo(DataCatalogType.HIVE);
            assertThat(catalog.description()).isEqualTo("updated");
        } finally {
            athena.deleteDataCatalog(r -> r.name(name));
        }

        assertThatThrownBy(() -> athena.getDataCatalog(r -> r.name(name)))
                .isInstanceOf(InvalidRequestException.class);
    }

    @Test
    @Order(18)
    @DisplayName("a query in a DuckDB work group runs as DuckDB SQL and returns DuckDB's names, types and values")
    void aDuckDbWorkGroupRunsItsQueriesAsDuckDbSql() throws InterruptedException {
        String groupName = TestFixtures.uniqueName("sdk-duckdb");
        athena.createWorkGroup(r -> r.name(groupName)
                .configuration(c -> c.engineVersion(v -> v.selectedEngineVersion("DuckDB"))));
        try {
            // Engine version 3 counts no whole day between the two values.
            String id = athena.startQueryExecution(StartQueryExecutionRequest.builder()
                    .queryString("SELECT date_diff('day', TIMESTAMP '2026-12-02 23:00:00', "
                            + "TIMESTAMP '2026-12-03 01:00:00') AS d, TIMESTAMP '2026-12-02 10:00:00' AS ts, 1 + 1")
                    .workGroup(groupName)
                    .resultConfiguration(ResultConfiguration.builder()
                            .outputLocation("s3://floci-athena-results/sdk-tests/")
                            .build())
                    .build()).queryExecutionId();

            QueryExecutionStatus status = TestFixtures.awaitAthenaQueryTerminal(athena, id, Duration.ofSeconds(60));
            assertThat(status.state())
                    .as("Athena query did not succeed: %s", status.stateChangeReason())
                    .isEqualTo(QueryExecutionState.SUCCEEDED);
            EngineVersion engineVersion =
                    athena.getQueryExecution(r -> r.queryExecutionId(id)).queryExecution().engineVersion();
            assertThat(engineVersion.selectedEngineVersion()).isEqualTo("DuckDB");
            assertThat(engineVersion.effectiveEngineVersion()).isEqualTo("DuckDB");

            ResultSet results = athena.getQueryResults(r -> r.queryExecutionId(id)).resultSet();
            assertThat(results.resultSetMetadata().columnInfo()).extracting(ColumnInfo::name)
                    .containsExactly("d", "ts", "(1 + 1)");
            assertThat(results.resultSetMetadata().columnInfo()).extracting(ColumnInfo::type)
                    .containsExactly("BIGINT", "TIMESTAMP", "INTEGER");
            assertThat(results.rows()).hasSize(2);
            assertThat(results.rows().get(1).data()).extracting(Datum::varCharValue)
                    .containsExactly("1", "2026-12-02 10:00:00", "2");
        } finally {
            athena.deleteWorkGroup(r -> r.workGroup(groupName).recursiveDeleteOption(true));
        }
    }

    @Test
    @Order(19)
    @DisplayName("regexp_like selects a boolean and filters rows, and is NULL for a NULL argument")
    void regexpLikeMatchesAnywhereInTheString() throws InterruptedException {
        ResultSet results = resultsOf("SELECT name, regexp_like(name, '^[a-z]+$') AS matches "
                + "FROM (VALUES (1, 'plan'), (2, 'plan 9'), (3, NULL), (4, 'order')) AS t (id, name) "
                + "WHERE name IS NULL OR regexp_like(name, 'la') ORDER BY id");

        assertThat(results.resultSetMetadata().columnInfo()).extracting(ColumnInfo::type)
                .containsExactly("varchar", "boolean");
        assertThat(results.rows()).hasSize(4);
        assertThat(results.rows().get(1).data()).extracting(Datum::varCharValue).containsExactly("plan", "true");
        assertThat(results.rows().get(2).data()).extracting(Datum::varCharValue).containsExactly("plan 9", "false");
        assertThat(results.rows().get(3).data()).extracting(Datum::varCharValue).containsExactly(null, null);
    }

    @Test
    @Order(20)
    @DisplayName("regexp_replace replaces every match, fills in groups, and removes the matches without a replacement")
    void regexpReplaceReplacesEveryMatch() throws InterruptedException {
        ResultSet results = resultsOf("SELECT regexp_replace(s, '(\\d+)([ab]) ', '3c$2 ') AS replaced, "
                + "regexp_replace(s, '\\d+[ab] ') AS removed "
                + "FROM (VALUES (1, '1a 2b 14m'), (2, NULL)) AS t (id, s) ORDER BY id");

        assertThat(results.resultSetMetadata().columnInfo()).extracting(ColumnInfo::type)
                .containsExactly("varchar", "varchar");
        assertThat(results.rows()).hasSize(3);
        assertThat(results.rows().get(1).data()).extracting(Datum::varCharValue).containsExactly("3ca 3cb 14m", "14m");
        assertThat(results.rows().get(2).data()).extracting(Datum::varCharValue).containsExactly(null, null);
    }

    /** The results of {@code sql} in the primary work group, which has to succeed. */
    private static ResultSet resultsOf(String sql) throws InterruptedException {
        String id = athena.startQueryExecution(StartQueryExecutionRequest.builder()
                .queryString(sql)
                .workGroup("primary")
                .resultConfiguration(ResultConfiguration.builder()
                        .outputLocation("s3://floci-athena-results/sdk-tests/")
                        .build())
                .build()).queryExecutionId();

        QueryExecutionStatus status = TestFixtures.awaitAthenaQueryTerminal(athena, id, Duration.ofSeconds(60));
        assertThat(status.state())
                .as("Athena query did not succeed: %s", status.stateChangeReason())
                .isEqualTo(QueryExecutionState.SUCCEEDED);
        return athena.getQueryResults(r -> r.queryExecutionId(id)).resultSet();
    }
}
