package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.*;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3TablesTest {
    private static S3TablesClient client;
    private static String bucketName;
    private static String bucketArn;
    private static String tableName;
    private static String versionToken;
    private static String tableArn;
    private static final String NAMESPACE = "analytics";
    private static final Deque<Runnable> CLEANUP = new ArrayDeque<>();

    @BeforeAll
    static void setup() {
        client = TestFixtures.s3tablesClient();
        CLEANUP.addFirst(client::close);
        bucketName = TestFixtures.uniqueName("table-bucket");
        tableName = TestFixtures.uniqueName("events");
    }

    @AfterAll
    static void cleanup() {
        FixtureCleanup.run(CLEANUP, null);
    }

    private static void deleteUnlessGone(Runnable deletion) {
        try {
            deletion.run();
        } catch (NotFoundException expected) {
            // deletesPoliciesAndResourceHierarchy deletes every resource itself when the run gets that far.
        }
    }

    @Test
    @Order(1)
    void createsAndGetsTableBucket() {
        CreateTableBucketResponse created = client.createTableBucket(
                CreateTableBucketRequest.builder()
                        .name(bucketName)
                        .tags(Map.of("suite", "sdk-java"))
                        .encryptionConfiguration(EncryptionConfiguration.builder().sseAlgorithm(SSEAlgorithm.AES256).build())
                        .storageClassConfiguration(StorageClassConfiguration.builder().storageClass(StorageClass.STANDARD).build())
                        .build());
        bucketArn = created.arn();
        CLEANUP.addFirst(() -> deleteUnlessGone(() -> client.deleteTableBucket(DeleteTableBucketRequest.builder()
                .tableBucketARN(bucketArn).build())));
        assertThat(bucketArn).contains("arn:" + TestFixtures.partition() + ":s3tables:")
                .endsWith("bucket/" + bucketName);

        GetTableBucketResponse fetched = client.getTableBucket(
                GetTableBucketRequest.builder().tableBucketARN(bucketArn).build());
        assertThat(fetched.name()).isEqualTo(bucketName);
        assertThat(fetched.arn()).isEqualTo(bucketArn);
        assertThat(fetched.tableBucketId()).isNotBlank();
    }

    @Test
    @Order(2)
    void createsNamespaceAndTable() {
        CreateNamespaceResponse namespace = client.createNamespace(
                CreateNamespaceRequest.builder().tableBucketARN(bucketArn).namespace(NAMESPACE).build());
        CLEANUP.addFirst(() -> deleteUnlessGone(() -> client.deleteNamespace(DeleteNamespaceRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).build())));
        assertThat(namespace.namespace()).containsExactly(NAMESPACE);

        CreateTableResponse table = client.createTable(CreateTableRequest.builder()
                .tableBucketARN(bucketArn)
                .namespace(NAMESPACE)
                .name(tableName)
                .format(OpenTableFormat.ICEBERG)
                .metadata(TableMetadata.builder().iceberg(IcebergMetadata.builder()
                        .schema(IcebergSchema.builder().fields(
                                SchemaField.builder().name("id").type("long").required(true).build()).build())
                        .properties(Map.of("format-version", "2")).build()).build())
                .encryptionConfiguration(EncryptionConfiguration.builder().sseAlgorithm(SSEAlgorithm.AES256).build())
                .storageClassConfiguration(StorageClassConfiguration.builder().storageClass(StorageClass.STANDARD).build())
                .tags(Map.of("suite", "sdk-java"))
                .build());
        CLEANUP.addFirst(() -> deleteUnlessGone(() -> client.deleteTable(DeleteTableRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build())));
        versionToken = table.versionToken();
        // AWS ends a table's ARN in an id it mints, not the table's name.
        tableArn = table.tableARN();
        assertThat(tableArn).startsWith(bucketArn + "/table/").isNotEqualTo(bucketArn + "/table/" + tableName);
        assertThat(versionToken).isNotBlank();

        GetTableResponse fetched = client.getTable(GetTableRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build());
        assertThat(fetched.tableARN()).isEqualTo(table.tableARN());
        assertThat(fetched.namespace()).containsExactly(NAMESPACE);
        assertThat(fetched.format()).isEqualTo(OpenTableFormat.ICEBERG);
    }

    @Test
    @Order(3)
    void getsAndListsResourcesWithPrefixes() {
        GetTableBucketResponse bucket = client.getTableBucket(
                GetTableBucketRequest.builder().tableBucketARN(bucketArn).build());
        String bucketId = bucket.tableBucketId();
        assertThat(client.listTableBuckets(ListTableBucketsRequest.builder().prefix("table-bucket").build()).tableBuckets())
                .anyMatch(summary -> bucketName.equals(summary.name()) && bucketId.equals(summary.tableBucketId()));
        GetNamespaceResponse namespace = client.getNamespace(
                GetNamespaceRequest.builder().tableBucketARN(bucketArn).namespace(NAMESPACE).build());
        assertThat(namespace.namespace()).containsExactly(NAMESPACE);
        assertThat(namespace.namespaceId()).isNotBlank();
        assertThat(namespace.tableBucketId()).isEqualTo(bucketId);
        assertThat(namespace.ownerAccountId()).isEqualTo(bucket.ownerAccountId());
        assertThat(namespace.createdBy()).isEqualTo(bucket.ownerAccountId());
        assertThat(client.listNamespaces(ListNamespacesRequest.builder().tableBucketARN(bucketArn).prefix("anal").build())
                .namespaces()).anyMatch(summary -> summary.namespace().contains(NAMESPACE)
                        && namespace.namespaceId().equals(summary.namespaceId())
                        && bucket.ownerAccountId().equals(summary.ownerAccountId())
                        && bucket.ownerAccountId().equals(summary.createdBy()));
        assertThat(client.getTable(GetTableRequest.builder()
                        .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build()))
                .satisfies(table -> {
                    assertThat(table.namespaceId()).isEqualTo(namespace.namespaceId());
                    assertThat(table.tableBucketId()).isEqualTo(bucketId);
                });
        assertThat(client.listTables(ListTablesRequest.builder().tableBucketARN(bucketArn).namespace(NAMESPACE)
                        .prefix("events").build()).tables())
                .anyMatch(table -> tableName.equals(table.name()) && namespace.namespaceId().equals(table.namespaceId())
                        && bucketId.equals(table.tableBucketId()));
    }

    @Test
    @Order(4)
    void updatesAndGetsMetadataLocationAndRejectsStaleVersionToken() {
        UpdateTableMetadataLocationResponse updated = client.updateTableMetadataLocation(
                UpdateTableMetadataLocationRequest.builder()
                        .tableBucketARN(bucketArn)
                        .namespace(NAMESPACE)
                        .name(tableName)
                        .metadataLocation("s3://warehouse/" + tableName + "/v2.metadata.json")
                        .versionToken(versionToken)
                        .build());
        assertThat(updated.metadataLocation()).endsWith("v2.metadata.json");
        assertThat(updated.versionToken()).isNotEqualTo(versionToken);
        assertThat(client.getTableMetadataLocation(GetTableMetadataLocationRequest.builder()
                        .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build())
                .metadataLocation()).isEqualTo(updated.metadataLocation());

        assertThatThrownBy(() -> client.updateTableMetadataLocation(
                UpdateTableMetadataLocationRequest.builder()
                        .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName)
                        .metadataLocation("s3://warehouse/stale.metadata.json")
                        .versionToken(versionToken).build()))
                .isInstanceOf(ConflictException.class);
        versionToken = updated.versionToken();
    }

    @Test
    @Order(5)
    void roundTripsAndDeletesBucketAndTablePolicies() {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        client.putTableBucketPolicy(PutTableBucketPolicyRequest.builder()
                .tableBucketARN(bucketArn).resourcePolicy(policy).build());
        assertThat(client.getTableBucketPolicy(GetTableBucketPolicyRequest.builder().tableBucketARN(bucketArn).build())
                .resourcePolicy()).isEqualTo(policy);

        client.putTablePolicy(PutTablePolicyRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).resourcePolicy(policy).build());
        assertThat(client.getTablePolicy(GetTablePolicyRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build()).resourcePolicy()).isEqualTo(policy);
    }

    @Test
    @Order(6)
    void roundTripsTypedMaintenanceConfigurations() {
        TableBucketMaintenanceConfigurationValue bucketValue = TableBucketMaintenanceConfigurationValue.builder()
                .status(MaintenanceStatus.ENABLED).build();
        client.putTableBucketMaintenanceConfiguration(PutTableBucketMaintenanceConfigurationRequest.builder()
                .tableBucketARN(bucketArn)
                .type(TableBucketMaintenanceType.ICEBERG_UNREFERENCED_FILE_REMOVAL)
                .value(bucketValue)
                .build());
        assertThat(client.getTableBucketMaintenanceConfiguration(GetTableBucketMaintenanceConfigurationRequest.builder()
                        .tableBucketARN(bucketArn).build())
                .configuration().get(TableBucketMaintenanceType.ICEBERG_UNREFERENCED_FILE_REMOVAL).status())
                .isEqualTo(MaintenanceStatus.ENABLED);

        TableMaintenanceConfigurationValue tableValue = TableMaintenanceConfigurationValue.builder()
                .status(MaintenanceStatus.ENABLED).build();
        client.putTableMaintenanceConfiguration(PutTableMaintenanceConfigurationRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName)
                .type(TableMaintenanceType.ICEBERG_COMPACTION)
                .value(tableValue)
                .build());
        assertThat(client.getTableMaintenanceConfiguration(GetTableMaintenanceConfigurationRequest.builder()
                        .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build())
                .configuration().get(TableMaintenanceType.ICEBERG_COMPACTION).status())
                .isEqualTo(MaintenanceStatus.ENABLED);
    }

    @Test
    @Order(7)
    void renamesTableAndRotatesItsVersionToken() {
        String originalName = tableName;
        String originalToken = versionToken;
        String renamedTableName = originalName + "-renamed";
        client.renameTable(RenameTableRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(originalName)
                .newName(renamedTableName).versionToken(originalToken).build());
        tableName = renamedTableName;

        GetTableResponse renamed = client.getTable(GetTableRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(renamedTableName).build());
        assertThat(renamed.name()).isEqualTo(renamedTableName);
        assertThat(renamed.tableARN()).isEqualTo(tableArn);
        assertThat(renamed.versionToken()).isNotEqualTo(originalToken);
        assertThatThrownBy(() -> client.getTable(GetTableRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(originalName).build()))
                .isInstanceOf(NotFoundException.class);
        versionToken = renamed.versionToken();
    }

    @Test
    @Order(8)
    void tagsAndUntagsTheTableBucketAndTheTable() {
        assertThat(client.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(bucketArn).build())
                .tags()).containsExactlyEntriesOf(Map.of("suite", "sdk-java"));
        assertThat(client.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(tableArn).build())
                .tags()).containsExactlyEntriesOf(Map.of("suite", "sdk-java"));

        client.tagResource(TagResourceRequest.builder().resourceArn(bucketArn).tags(Map.of("team", "data")).build());
        client.tagResource(TagResourceRequest.builder().resourceArn(tableArn).tags(Map.of("owner", "alice")).build());
        assertThat(client.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(bucketArn).build())
                .tags()).containsOnly(Map.entry("suite", "sdk-java"), Map.entry("team", "data"));
        assertThat(client.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(tableArn).build())
                .tags()).containsOnly(Map.entry("suite", "sdk-java"), Map.entry("owner", "alice"));

        client.untagResource(UntagResourceRequest.builder().resourceArn(bucketArn).tagKeys("suite", "team").build());
        client.untagResource(UntagResourceRequest.builder().resourceArn(tableArn).tagKeys("suite").build());
        assertThat(client.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(bucketArn).build())
                .tags()).isEmpty();
        assertThat(client.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(tableArn).build())
                .tags()).containsOnly(Map.entry("owner", "alice"));
    }

    @Test
    @Order(9)
    void deletesPoliciesAndResourceHierarchy() {
        client.deleteTablePolicy(DeleteTablePolicyRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build());
        assertThatThrownBy(() -> client.getTablePolicy(GetTablePolicyRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build()))
                .isInstanceOf(NotFoundException.class);

        client.deleteTableBucketPolicy(DeleteTableBucketPolicyRequest.builder().tableBucketARN(bucketArn).build());
        assertThatThrownBy(() -> client.getTableBucketPolicy(GetTableBucketPolicyRequest.builder().tableBucketARN(bucketArn).build()))
                .isInstanceOf(NotFoundException.class);

        client.deleteTable(DeleteTableRequest.builder().tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build());
        assertThatThrownBy(() -> client.getTable(GetTableRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).name(tableName).build()))
                .isInstanceOf(NotFoundException.class);
        client.deleteNamespace(DeleteNamespaceRequest.builder().tableBucketARN(bucketArn).namespace(NAMESPACE).build());
        assertThatThrownBy(() -> client.getNamespace(GetNamespaceRequest.builder()
                .tableBucketARN(bucketArn).namespace(NAMESPACE).build()))
                .isInstanceOf(NotFoundException.class);
        client.deleteTableBucket(DeleteTableBucketRequest.builder().tableBucketARN(bucketArn).build());
        assertThatThrownBy(() -> client.getTableBucket(GetTableBucketRequest.builder().tableBucketARN(bucketArn).build()))
                .isInstanceOf(NotFoundException.class);
    }
}
