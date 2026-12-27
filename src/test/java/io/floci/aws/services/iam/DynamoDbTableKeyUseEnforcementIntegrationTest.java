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
import org.junit.jupiter.params.provider.CsvSource;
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
import software.amazon.awssdk.services.dynamodb.model.ImportTableDescription;
import software.amazon.awssdk.services.dynamodb.model.InputFormat;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.SSESpecification;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.floci.aws.testing.DynamoDbEnforcementFixtures.ACCOUNT_ID;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS_ROLE;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.THROUGH_DYNAMODB;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.admin;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.createsServiceLinkedRole;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.startBulkPutItems;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.throughDynamoDb;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    private static final String INDEX = "by-other";
    private static final String AWS_MANAGED_KEY = "alias/aws/dynamodb";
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
                + statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(table) + "/index/*") + ","
                + createsServiceLinkedRole(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE);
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
        User user = userWith(statement("Allow", "dynamodb:UpdateContributorInsights", tableArn(table)) + ","
                + createsServiceLinkedRole(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE));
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
    @ValueSource(strings = {"", AWS_MANAGED_KEY})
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

    @Test
    void creatingATableUnderACustomerManagedKeyNeedsDescribeKeyOnTheKeyThroughDynamoDb() {
        String key = key();
        String table = EnforcementFixtures.uniqueName("key-use");
        User user = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(table)));
        try (DynamoDbClient creating = user.client()) {
            DynamoDbEnforcementFixtures.assertDenied(user, "kms:DescribeKey", key,
                    () -> create(creating, table, underKey(key)));
        }
    }

    @Test
    void creatingATableAllowedToDescribeItsKeyStillNeedsCreateGrantOnTheKeyThroughDynamoDb() {
        String key = key();
        String table = EnforcementFixtures.uniqueName("key-use");
        User user = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(table)) + ","
                + throughDynamoDb(key, "kms:DescribeKey"));
        try (DynamoDbClient creating = user.client()) {
            DynamoDbEnforcementFixtures.assertDenied(user, "kms:CreateGrant", key,
                    () -> create(creating, table, underKey(key)));
        }
    }

    @Test
    void creatingATableAllowedDescribeKeyAndCreateGrantThroughDynamoDbPutsItUnderTheKey() {
        String key = key();
        String table = EnforcementFixtures.uniqueName("key-use");
        User user = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(table)) + ","
                + throughDynamoDb(key, "kms:DescribeKey", "kms:CreateGrant"));
        try (DynamoDbClient creating = user.client()) {
            assertEquals(key, create(creating, table, underKey(key)).sseDescription().kmsMasterKeyArn());
        }
    }

    /**
     * The grant DynamoDB asks for as the caller is for DynamoDB's principal in the Region, retired by it, under an
     * encryption context subset constraint, for an AWS resource, with the operations the developer guide's event gives
     * it: a policy allowing just that grant lets the table be created, and one allowing it only for DynamoDB's global
     * principal, or only under an encryption context equals constraint, refuses it.
     */
    @ParameterizedTest
    @CsvSource({
            "dynamodb.us-east-1.amazonaws.com,EncryptionContextSubset,true",
            "dynamodb.amazonaws.com,EncryptionContextSubset,false",
            "dynamodb.us-east-1.amazonaws.com,EncryptionContextEquals,false"
    })
    void theGrantDynamoDbAsksForIsForItsRegionalPrincipalUnderAnEncryptionContextSubset(String principal,
                                                                                         String constraint,
                                                                                         boolean allowed) {
        String key = key();
        String table = EnforcementFixtures.uniqueName("key-use");
        User user = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(table)) + ","
                + throughDynamoDb(key, "kms:DescribeKey") + "," + grantFor(key, principal, constraint));
        try (DynamoDbClient creating = user.client()) {
            if (allowed) {
                assertEquals(key, create(creating, table, underKey(key)).sseDescription().kmsMasterKeyArn());
            } else {
                DynamoDbEnforcementFixtures.assertDenied(user, "kms:CreateGrant", key,
                        () -> create(creating, table, underKey(key)));
            }
        }
    }

    /**
     * A table under the AWS managed key, named or taken by an {@code SSESpecification} that is {@code Enabled} without
     * a key ("the default DynamoDB key alias/aws/dynamodb", as botocore's model says), has DynamoDB make the grant as
     * the caller, decided by that key's policy as well, which lets the account's principals make it through DynamoDB:
     * the caller needs no KMS permission of its own, and an explicit deny of kms:CreateGrant refuses the table. One of
     * kms:DescribeKey does not, as the key's policy lets DynamoDB's own principal describe it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", AWS_MANAGED_KEY})
    void aTableUnderTheAwsManagedKeyIsDecidedByThatKeysPolicy(String named) {
        Consumer<SSESpecification.Builder> sse = spec -> spec.enabled(true).sseType(SSEType.KMS)
                .kmsMasterKeyId(named.isEmpty() ? null : named);
        String table = EnforcementFixtures.uniqueName("key-use");
        User user = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(table)) + ","
                + statement("Deny", "kms:DescribeKey", "*"));
        try (DynamoDbClient creating = user.client()) {
            assertEquals(SSEType.KMS, create(creating, table, sse).sseDescription().sseType());
        }
        String other = EnforcementFixtures.uniqueName("key-use");
        User denied = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(other)) + ","
                + statement("Deny", "kms:CreateGrant", "*"));
        try (DynamoDbClient creating = denied.client()) {
            assertDeniedExplicitly(denied, "kms:CreateGrant", awsManagedKey(), () -> create(creating, other, sse));
        }
    }

    @Test
    void updatingATableOntoTheAwsManagedKeyWithoutNamingItIsRefusedByADenyOfCreateGrant() {
        String table = table(null);
        User user = userWith(statement("Allow", "dynamodb:UpdateTable", tableArn(table)) + ","
                + statement("Deny", "kms:CreateGrant", "*"));
        try (DynamoDbClient updating = user.client()) {
            assertDeniedExplicitly(user, "kms:CreateGrant", awsManagedKey(),
                    () -> updating.updateTable(r -> r.tableName(table).sseSpecification(spec -> spec.enabled(true))));
        }
    }

    /** A table under the AWS owned key, its SSESpecification left out or not Enabled, has DynamoDB ask KMS nothing. */
    @Test
    void aTableUnderTheAwsOwnedKeyAsksNothingOfKms() {
        String table = EnforcementFixtures.uniqueName("key-use");
        String other = EnforcementFixtures.uniqueName("key-use");
        User user = userWith(statement("Allow", "dynamodb:CreateTable", tableArn(table)) + ","
                + statement("Allow", "dynamodb:CreateTable", tableArn(other)) + ","
                + statement("Deny", "kms:*", "*"));
        try (DynamoDbClient creating = user.client()) {
            assertEquals(tableArn(table), create(creating, table, null).tableArn());
            assertEquals(tableArn(other), create(creating, other, spec -> spec.enabled(false)).tableArn());
        }
    }

    @Test
    void updatingATableOntoACustomerManagedKeyNeedsCreateGrantOnTheKeyThroughDynamoDb() {
        String key = key();
        String table = table(null);
        User user = userWith(statement("Allow", "dynamodb:UpdateTable", tableArn(table)) + ","
                + throughDynamoDb(key, "kms:DescribeKey"));
        try (DynamoDbClient updating = user.client()) {
            DynamoDbEnforcementFixtures.assertDenied(user, "kms:CreateGrant", key,
                    () -> updating.updateTable(r -> r.tableName(table).sseSpecification(underKey(key))));
        }
    }

    @Test
    void importingATableUnderACustomerManagedKeyNeedsDescribeKeyAndCreateGrantOnTheKeyThroughDynamoDb() {
        String key = key();
        String table = EnforcementFixtures.uniqueName("key-use");
        String importing = statement("Allow", "dynamodb:ImportTable", tableArn(table));
        User user = userWith(importing);
        try (DynamoDbClient client = user.client()) {
            DynamoDbEnforcementFixtures.assertDenied(user, "kms:DescribeKey", key,
                    () -> importTable(client, table, key));
        }
        User allowed = userWith(importing + "," + throughDynamoDb(key, "kms:DescribeKey", "kms:CreateGrant"));
        try (DynamoDbClient client = allowed.client()) {
            assertEquals(tableArn(table), importTable(client, table, key).tableArn());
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

    /** A refusal of {@code action} on {@code resource} by an explicit deny in the policies of {@code user}. */
    private static void assertDeniedExplicitly(User user, String action, String resource, Runnable call) {
        DynamoDbException denied = assertThrows(DynamoDbException.class, call::run);
        assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
        String message = denied.awsErrorDetails().errorMessage();
        assertTrue(message.startsWith("User: arn:aws:iam::" + ACCOUNT_ID + ":user/" + user.name()
                + " is not authorized to perform: " + action + " on resource: " + resource
                + " with an explicit deny in an identity-based policy"), message);
    }

    /** SSE under {@code key}, named as a table's {@code KMSMasterKeyId} names it. */
    private static Consumer<SSESpecification.Builder> underKey(String key) {
        return sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key);
    }

    /**
     * kms:CreateGrant on {@code key}, asked through DynamoDB for a grant to {@code principal}, retired by it, under a
     * {@code constraint} constraint, for an AWS resource, with the operations DynamoDB's grant gives.
     */
    private static String grantFor(String key, String principal, String constraint) {
        return "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key + "\",\"Condition\":"
                + "{\"StringEquals\":{\"kms:ViaService\":\"" + THROUGH_DYNAMODB + "\",\"kms:GranteePrincipal\":\""
                + principal + "\",\"kms:RetiringPrincipal\":\"" + principal + "\","
                + "\"kms:GrantConstraintType\":\"" + constraint + "\"},"
                + "\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},"
                + "\"ForAllValues:StringEquals\":{\"kms:GrantOperations\":[\"DescribeKey\",\"GenerateDataKey\","
                + "\"Decrypt\",\"Encrypt\",\"ReEncryptFrom\",\"ReEncryptTo\",\"RetireGrant\"]}}}";
    }

    /**
     * Creates {@code table} as {@code client}, with an index on {@code other}, encrypted as {@code sse} says, or as by
     * default where it is null; the table is deleted after the test.
     */
    private TableDescription create(DynamoDbClient client, String table, Consumer<SSESpecification.Builder> sse) {
        cleanup.register(() -> deleteTable(table));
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
        return client.createTable(request.build()).tableDescription();
    }

    /** Imports {@code table} as {@code client}, under {@code key}; the table is deleted after the test. */
    private ImportTableDescription importTable(DynamoDbClient client, String table, String key) {
        cleanup.register(() -> deleteTable(table));
        return client.importTable(r -> r.s3BucketSource(source -> source.s3Bucket("key-use-import").s3KeyPrefix("in/"))
                .inputFormat(InputFormat.DYNAMODB_JSON)
                .tableCreationParameters(parameters -> parameters.tableName(table)
                        .billingMode(BillingMode.PAY_PER_REQUEST)
                        .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                        .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH)).sseSpecification(underKey(key))))
                .importTableDescription();
    }

    private void deleteTable(String table) {
        try (DynamoDbClient cleaning = admin(baseUri)) {
            cleaning.deleteTable(r -> r.tableName(table));
        }
    }

    private KmsClient kms() {
        return AwsTestClients.create(KmsClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    private String key() {
        return DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
    }

    /** The ARN of the AWS managed key for DynamoDB in the test's account and Region. */
    private String awsManagedKey() {
        try (KmsClient kms = kms()) {
            return kms.describeKey(r -> r.keyId(AWS_MANAGED_KEY)).keyMetadata().arn();
        }
    }

    /** A table with an index on {@code other}, encrypted as {@code sse} says, or as by default where it is null. */
    private String table(Consumer<SSESpecification.Builder> sse) {
        String table = EnforcementFixtures.uniqueName("key-use");
        try (DynamoDbClient admin = admin(baseUri)) {
            create(admin, table, sse);
        }
        return table;
    }

    /** A user whose one policy holds {@code statements}. */
    private User userWith(String statements) {
        return DynamoDbEnforcementFixtures.userWith(cleanup, baseUri, "key-use", statements);
    }
}
