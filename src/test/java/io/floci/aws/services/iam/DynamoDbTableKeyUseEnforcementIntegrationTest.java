package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.DynamoDbEnforcementFixtures.User;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationStatus;
import software.amazon.awssdk.services.dynamodb.model.ContributorInsightsAction;
import software.amazon.awssdk.services.dynamodb.model.ContributorInsightsStatus;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.SSESpecification;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.ACCOUNT_ID;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.startBulkPutItems;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A call on the items of a table encrypted under a customer managed key, or of its index, has DynamoDB use the key as
 * the caller, so the caller needs {@code kms:Decrypt} on it, asked through DynamoDB's endpoint with the table's name
 * and account in the encryption context, as AWS's emulator of DynamoDB decides it, and so does an update of its
 * Contributor Insights, as the developer guide says it needs {@code kms:Decrypt}. A table under the AWS managed key, or
 * under no KMS key, needs nothing of KMS.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DynamoDbTableKeyUseEnforcementIntegrationTest {

    private static final String THROUGH_DYNAMODB = "dynamodb.us-east-1.amazonaws.com";
    private static final String INDEX = "by-other";
    private static final List<String> READS = List.of("dynamodb:GetItem", "dynamodb:Query",
            "dynamodb:TransactGetItems");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void readingATableUnderACustomerManagedKeyNeedsDecryptOnTheKey() {
        String key = key();
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
        User user = userWith(reads(table));
        try (DynamoDbClient reading = user.client()) {
            assertDenied(user, key, () -> getItem(reading, table));
            assertDenied(user, key, () -> queryIndex(reading, table));
            assertDenied(user, key, () -> transactGet(reading, table));
        }
    }

    @Test
    void decryptAllowedThroughDynamoDbForTheTableAllowsItsReads() {
        String key = key();
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
        User user = userWith(reads(table) + "," + decrypt(key, THROUGH_DYNAMODB, table, ACCOUNT_ID));
        try (DynamoDbClient reading = user.client()) {
            getItem(reading, table);
            queryIndex(reading, table);
            transactGet(reading, table);
        }
    }

    /**
     * The bulk put items page: "For a table encrypted with a customer managed key, the caller needs kms:Decrypt on that
     * key. If the caller does not have it, StartBulkPutItems returns an AccessDeniedException and no operation starts".
     */
    @Test
    void startingABulkPutItemsIntoATableUnderACustomerManagedKeyNeedsDecryptOnTheKey() {
        String key = key();
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
        String starts = statement("Allow", "dynamodb:StartBulkOperation",
                "arn:aws:dynamodb:us-east-1:000000000000:bulk-operation/*") + ","
                + statement("Allow", "dynamodb:BulkPutItems", tableArn(table));
        User refused = userWith(starts);
        try (DynamoDbClient starting = refused.client()) {
            assertDenied(refused, key, () -> startBulkPutItems(starting, table, "key-use"));
        }
        User allowed = userWith(starts + "," + decrypt(key, THROUGH_DYNAMODB, table, ACCOUNT_ID));
        try (DynamoDbClient starting = allowed.client()) {
            assertEquals(BulkOperationStatus.IN_PROGRESS,
                    startBulkPutItems(starting, table, "key-use").bulkOperationStatus());
        }
    }

    /**
     * The Contributor Insights page: "For tables encryped by KMS key, the user needs to have kms:Decrypt permissions in
     * order to update Contributor Insights", the table's or its index's.
     */
    @Test
    void updatingContributorInsightsOnATableUnderACustomerManagedKeyNeedsDecryptOnTheKey() {
        String key = key();
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
        String updates = statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(table)) + ","
                + statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(table) + "/index/*");
        User refused = userWith(updates);
        try (DynamoDbClient updating = refused.client()) {
            assertDenied(refused, key, () -> enableInsights(updating, table, null));
            assertDenied(refused, key, () -> enableInsights(updating, table, INDEX));
        }
        User allowed = userWith(updates + "," + decrypt(key, THROUGH_DYNAMODB, table, ACCOUNT_ID));
        try (DynamoDbClient updating = allowed.client()) {
            assertEquals(ContributorInsightsStatus.ENABLING, enableInsights(updating, table, null));
            assertEquals(ContributorInsightsStatus.ENABLING, enableInsights(updating, table, INDEX));
        }
    }

    @Test
    void updatingContributorInsightsOnATableUnderTheAwsManagedKeyNeedsNothingOfKms() {
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS));
        User user = userWith(statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(table)));
        try (DynamoDbClient updating = user.client()) {
            assertEquals(ContributorInsightsStatus.ENABLING, enableInsights(updating, table, null));
        }
    }

    /** The key named by its alias is the key the alias names. */
    @Test
    void aTableNamingItsKeyByAnAliasNeedsDecryptOnTheKeyTheAliasNames() {
        String alias = "alias/" + EnforcementFixtures.uniqueName("table-key");
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT_ID, "kms"), alias);
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(alias));
        User user = userWith(reads(table));
        try (DynamoDbClient reading = user.client()) {
            assertDenied(user, key, () -> getItem(reading, table));
        }
    }

    /**
     * A table records the key its alias names when it is encrypted, by the key's ARN, as DynamoDB describes it: the
     * alias pointed at another key later, or deleted, leaves the table, and the decrypt its reads need, on that key.
     */
    @Test
    void aTableStaysOnTheKeyItsAliasNamedWhenTheAliasMovesOrGoes() {
        String alias = "alias/" + EnforcementFixtures.uniqueName("table-key");
        String named = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT_ID, "kms"), alias);
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(alias));
        String other = key();
        User onNamed = userWith(reads(table) + "," + decrypt(named, THROUGH_DYNAMODB, table, ACCOUNT_ID));
        User onOther = userWith(reads(table) + "," + decrypt(other, THROUGH_DYNAMODB, table, ACCOUNT_ID));
        try (KmsClient kms = kms();
             DynamoDbClient admin = admin(baseUri);
             DynamoDbClient readingNamed = onNamed.client();
             DynamoDbClient readingOther = onOther.client()) {
            assertEquals(named, admin.describeTable(r -> r.tableName(table)).table().sseDescription()
                    .kmsMasterKeyArn());
            kms.updateAlias(r -> r.aliasName(alias).targetKeyId(other));
            assertFalse(getItem(readingNamed, table).hasItem());
            assertDenied(onOther, named, () -> getItem(readingOther, table));
            kms.deleteAlias(r -> r.aliasName(alias));
            assertFalse(getItem(readingNamed, table).hasItem());
            assertDenied(onOther, named, () -> getItem(readingOther, table));
        }
    }

    /**
     * A customer managed key KMS no longer uses refuses its table's reads whatever the policies allow, as DynamoDB
     * refuses a call on a table whose key KMS will not use.
     */
    @Test
    void aDisabledKeyRefusesItsTablesReadsWhateverThePoliciesAllow() {
        String key = key();
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
        User user = userWith(reads(table) + "," + decrypt(key, THROUGH_DYNAMODB, table, ACCOUNT_ID));
        try (KmsClient kms = kms();
             DynamoDbClient reading = user.client()) {
            assertFalse(getItem(reading, table).hasItem());
            kms.disableKey(r -> r.keyId(key));
            DynamoDbException refused = assertThrows(DynamoDbException.class, () -> getItem(reading, table));
            assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"through", "table", "subscriber"})
    void decryptAllowedOtherwiseThanDynamoDbAsksItAllowsNoRead(String otherwise) {
        String key = key();
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
        String decrypt = switch (otherwise) {
            case "through" -> decrypt(key, "s3.us-east-1.amazonaws.com", table, ACCOUNT_ID);
            case "table" -> decrypt(key, THROUGH_DYNAMODB, table + "-other", ACCOUNT_ID);
            default -> decrypt(key, THROUGH_DYNAMODB, table, "111122223333");
        };
        User user = userWith(reads(table) + "," + decrypt);
        try (DynamoDbClient reading = user.client()) {
            assertDenied(user, key, () -> getItem(reading, table));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "alias/aws/dynamodb"})
    void readingATableUnderTheAwsManagedKeyNeedsNothingOfKms(String named) {
        String table = table(sse -> sse.enabled(true).sseType(SSEType.KMS)
                .kmsMasterKeyId(named.isEmpty() ? null : named));
        User user = userWith(reads(table));
        try (DynamoDbClient reading = user.client()) {
            assertFalse(getItem(reading, table).hasItem());
            assertEquals(0, queryIndex(reading, table));
        }
    }

    @Test
    void readingATableUnderNoKmsKeyNeedsNothingOfKms() {
        String table = table(null);
        User user = userWith(reads(table));
        try (DynamoDbClient reading = user.client()) {
            assertFalse(getItem(reading, table).hasItem());
            assertEquals(0, queryIndex(reading, table));
        }
    }

    private static GetItemResponse getItem(DynamoDbClient client, String table) {
        return client.getItem(r -> r.tableName(table).key(Map.of("pk", AttributeValue.fromS("absent"))));
    }

    private static int queryIndex(DynamoDbClient client, String table) {
        return client.query(r -> r.tableName(table).indexName(INDEX).keyConditionExpression("#other = :other")
                .expressionAttributeNames(Map.of("#other", "other"))
                .expressionAttributeValues(Map.of(":other", AttributeValue.fromS("absent")))).count();
    }

    /** An ENABLE of the Contributor Insights of {@code table}, or of its index {@code index}; the status answered. */
    private static ContributorInsightsStatus enableInsights(DynamoDbClient client, String table, String index) {
        return client.updateContributorInsights(r -> r.tableName(table).indexName(index)
                .contributorInsightsAction(ContributorInsightsAction.ENABLE)).contributorInsightsStatus();
    }

    private static void transactGet(DynamoDbClient client, String table) {
        client.transactGetItems(r -> r.transactItems(item -> item.get(get -> get.tableName(table)
                .key(Map.of("pk", AttributeValue.fromS("absent"))))));
    }

    private static void assertDenied(User user, String key, Runnable call) {
        DynamoDbEnforcementFixtures.assertDenied(user, "kms:Decrypt", key, call);
    }

    /** The reads on the table and on its indexes. */
    private static String reads(String table) {
        return statement("Allow", READS, tableArn(table)) + "," + statement("Allow", READS,
                tableArn(table) + "/index/*");
    }

    /** kms:Decrypt on {@code key}, asked through {@code through} with the table's name and account as its context. */
    private static String decrypt(String key, String through, String table, String account) {
        return "{\"Effect\":\"Allow\",\"Action\":\"kms:Decrypt\",\"Resource\":\"" + key + "\",\"Condition\":"
                + "{\"StringEquals\":{\"kms:ViaService\":\"" + through + "\","
                + "\"kms:EncryptionContext:aws:dynamodb:tableName\":\"" + table + "\","
                + "\"kms:EncryptionContext:aws:dynamodb:subscriberId\":\"" + account + "\"}}}";
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    private String key() {
        return EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT_ID, "kms"),
                "alias/" + EnforcementFixtures.uniqueName("table-key"));
    }

    /** A table with an index on {@code other}, encrypted as {@code sse} says, or as by default where it is null. */
    private String table(Consumer<SSESpecification.Builder> sse) {
        String table = EnforcementFixtures.uniqueName("key-use");
        CreateTableRequest.Builder request = CreateTableRequest.builder().tableName(table)
                .billingMode(BillingMode.PAY_PER_REQUEST)
                .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S),
                        a -> a.attributeName("other").attributeType(ScalarAttributeType.S))
                .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH))
                .globalSecondaryIndexes(index -> index.indexName(INDEX)
                        .keySchema(k -> k.attributeName("other").keyType(KeyType.HASH))
                        .projection(p -> p.projectionType(ProjectionType.ALL)));
        if (sse != null) {
            request.sseSpecification(sse);
        }
        try (DynamoDbClient admin = admin(baseUri)) {
            admin.createTable(request.build());
        }
        cleanup.register(() -> {
            try (DynamoDbClient cleaning = admin(baseUri)) {
                cleaning.deleteTable(r -> r.tableName(table));
            }
        });
        return table;
    }

    /** A user whose one policy holds {@code statements}. */
    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "key-use", statements);
    }
}
