package io.floci.aws.testing;

import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationDescription;
import software.amazon.awssdk.services.dynamodb.model.BulkOperationInputFormat;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.S3SseAlgorithm;

import java.net.URI;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The users, clients and refusal DynamoDB IAM enforcement tests share, in account {@value #ACCOUNT_ID} and
 * {@code us-east-1}.
 */
public final class DynamoDbEnforcementFixtures {

    public static final String ACCOUNT_ID = "000000000000";

    /** DynamoDB's endpoint in {@code us-east-1}, which {@code kms:ViaService} names in a request DynamoDB makes. */
    public static final String THROUGH_DYNAMODB = "dynamodb.us-east-1.amazonaws.com";

    /** The service principal of the role DynamoDB creates the first time Contributor Insights is enabled. */
    public static final String CONTRIBUTOR_INSIGHTS = "contributorinsights.dynamodb.amazonaws.com";

    /** The name of the role DynamoDB creates the first time Contributor Insights is enabled. */
    public static final String CONTRIBUTOR_INSIGHTS_ROLE = "AWSServiceRoleForDynamoDBCloudWatchContributorInsights";

    /** The service principal of the role DynamoDB creates the first time a replica is added in the account. */
    public static final String REPLICATION = "replication.dynamodb.amazonaws.com";

    /** The name of the role DynamoDB creates the first time a replica is added in the account. */
    public static final String REPLICATION_ROLE = "AWSServiceRoleForDynamoDBReplication";

    /**
     * The actions an UpdateTable adding a replica needs on the table in the replica's Region: the one botocore says the
     * request invokes there and those the global tables security page lists beside it.
     */
    public static final List<String> REPLICA_ACTIONS = List.of("dynamodb:CreateTable",
            "dynamodb:CreateTableReplica", "dynamodb:Query", "dynamodb:Scan", "dynamodb:UpdateItem", "dynamodb:PutItem",
            "dynamodb:GetItem", "dynamodb:DeleteItem", "dynamodb:BatchWriteItem");

    /** A user, and a DynamoDB client signing as it. */
    public record User(String name, DynamoDbClient client) {
    }

    private DynamoDbEnforcementFixtures() {
    }

    /** A client signing as the account's root, which no policy refuses. */
    public static DynamoDbClient admin(URI baseUri) {
        return AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT_ID, Region.US_EAST_1, baseUri);
    }

    /** A user named by {@code prefix}, whose one policy holds {@code statements}, removed by {@code cleanup}. */
    public static User userWith(PartitionCleanup cleanup, URI baseUri, String prefix, String statements) {
        String userName = EnforcementFixtures.uniqueName(prefix);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), userName, "only",
                policyOf(statements));
        return new User(userName, AwsTestClients.create(DynamoDbClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1, baseUri));
    }

    /** Gives {@code user} a further policy, named {@code name}, holding {@code statements}. */
    public static void addPolicy(URI baseUri, User user, String name, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), user.name(), name,
                policyOf(statements));
    }

    /** The ARN of {@code table} in {@code region}. */
    public static String tableArn(String region, String table) {
        return "arn:aws:dynamodb:" + region + ":" + ACCOUNT_ID + ":table/" + table;
    }

    /** The ARN of {@code table} in {@code us-east-1}. */
    public static String tableArn(String table) {
        return tableArn("us-east-1", table);
    }

    /** A customer managed KMS key of the account, by its ARN, named by a new alias. */
    public static String customerManagedKey(URI baseUri) {
        return EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT_ID, "kms"),
                "alias/" + EnforcementFixtures.uniqueName("table-key"));
    }

    /** A statement allowing {@code actions} on {@code key} asked through DynamoDB's endpoint. */
    public static String throughDynamoDb(String key, String... actions) {
        return through(THROUGH_DYNAMODB, key, actions);
    }

    /** A statement allowing {@code actions} on {@code key} asked through the service endpoint {@code endpoint}. */
    public static String through(String endpoint, String key, String... actions) {
        return "{\"Effect\":\"Allow\",\"Action\":["
                + Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(","))
                + "],\"Resource\":\"" + key + "\",\"Condition\":{\"StringEquals\":{\"kms:ViaService\":\""
                + endpoint + "\"}}}";
    }

    /**
     * The developer guide's statement allowing DynamoDB to create, as the caller, the service-linked role
     * {@code roleName} of {@code principal}, on any account's role of that path and name, for that principal alone.
     */
    public static String createsServiceLinkedRole(String principal, String roleName) {
        return "{\"Effect\":\"Allow\",\"Action\":\"iam:CreateServiceLinkedRole\",\"Resource\":\""
                + "arn:aws:iam::*:role/aws-service-role/" + principal + "/" + roleName + "\",\"Condition\":"
                + "{\"StringLike\":{\"iam:AWSServiceName\":\"" + principal + "\"}}}";
    }

    /** Deletes the account's service-linked role {@code roleName} where it has one, as the account's root. */
    public static void removeServiceLinkedRole(URI baseUri, String roleName) {
        if (roleStatus(baseUri, roleName) == 200) {
            query(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), "DeleteServiceLinkedRole", "RoleName", roleName)
                    .statusCode(200);
        }
    }

    /** The status of a GetRole of the account's role {@code roleName}: 200 where it has it, 404 where not. */
    public static int roleStatus(URI baseUri, String roleName) {
        return query(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), "GetRole", "RoleName", roleName)
                .extract().statusCode();
    }

    /** The ARN of the service-linked role {@code roleName} of {@code principal} in the account. */
    public static String serviceLinkedRoleArn(String principal, String roleName) {
        return "arn:aws:iam::" + ACCOUNT_ID + ":role/aws-service-role/" + principal + "/" + roleName;
    }

    /** A StartBulkPutItems into {@code table}, reading and reporting under buckets named from {@code buckets}. */
    public static BulkOperationDescription startBulkPutItems(DynamoDbClient client, String table, String buckets) {
        return startBulkPutItems(client, table, buckets, null);
    }

    /**
     * {@link #startBulkPutItems(DynamoDbClient, String, String)}, writing its reports under the KMS key
     * {@code outputKey} where it is given.
     */
    public static BulkOperationDescription startBulkPutItems(DynamoDbClient client, String table, String buckets,
                                                             String outputKey) {
        return client.startBulkPutItems(r -> r.tableName(table)
                .inputS3Configuration(in -> in.s3Bucket(buckets + "-input").s3KeyPrefix("in/")
                        .inputFormat(BulkOperationInputFormat.DYNAMODB_JSON))
                .outputS3Configuration(out -> {
                    out.s3Bucket(buckets + "-output").s3KeyPrefix("out").outputTypeWithStrings("ERROR");
                    if (outputKey != null) {
                        out.s3SseAlgorithm(S3SseAlgorithm.KMS).s3SseKmsKeyId(outputKey);
                    }
                })).bulkOperationDescription();
    }

    /** {@code call} refused because no identity-based policy allows {@code user} {@code action} on {@code resource}. */
    public static void assertDenied(User user, String action, String resource, Runnable call) {
        DynamoDbException denied = assertThrows(DynamoDbException.class, call::run);
        assertEquals(400, denied.statusCode());
        assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
        assertEquals("User: arn:aws:iam::" + ACCOUNT_ID + ":user/" + user.name() + " is not authorized to perform: "
                + action + " on resource: " + resource + " because no identity-based policy allows the " + action
                + " action", denied.awsErrorDetails().errorMessage());
    }
}
