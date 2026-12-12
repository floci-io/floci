package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition on a service key a request names as one of its members, by the key's own name, reads that member: a
 * caller allowed everything but denied an operation when the key holds a value is refused a request carrying that
 * value, and served one carrying another, in a JSON body, a Query form (a list there too), an XML body S3 names as
 * its whole payload, and beside the keys a namespace's own reader gives (S3's, Lambda's).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class NamedRequestConditionKeysIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ECS = "AmazonEC2ContainerServiceV20141113.";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSecretsManagerNameIsReadFromItsJsonBody() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("secretsmanager:CreateSecret",
                "{\"StringLike\":{\"secretsmanager:Name\":\"denied-*\"}}");
        try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint);
             SecretsManagerClient caller = AwsTestClients.create(SecretsManagerClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createSecret(r -> r.name("denied-" + suffix).secretString("s")));
            caller.createSecret(r -> r.name("allowed-" + suffix).secretString("s"));
            admin.deleteSecret(r -> r.secretId("allowed-" + suffix).forceDeleteWithoutRecovery(true));
        }
    }

    @Test
    void aKmsKeySpecIsReadFromItsJsonBody() {
        UserCredentials user = deniedWhen("kms:CreateKey", "{\"StringEquals\":{\"kms:KeySpec\":\"RSA_2048\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createKey(r -> r.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.SIGN_VERIFY)));
            String keyId = caller.createKey(r -> r.keySpec(KeySpec.SYMMETRIC_DEFAULT)).keyMetadata().keyId();
            admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
        }
    }

    @Test
    void anElastiCacheParameterGroupNameIsReadFromItsQueryForm() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("elasticache:CreateCacheParameterGroup",
                "{\"StringLike\":{\"elasticache:CacheParameterGroupName\":\"denied-*\"}}");
        try (ElastiCacheClient admin = AwsTestClients.create(ElastiCacheClient.builder(), ACCOUNT, Region.US_EAST_1,
                endpoint);
             ElastiCacheClient caller = AwsTestClients.create(ElastiCacheClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createCacheParameterGroup(r -> r.cacheParameterGroupName("denied-" + suffix)
                    .cacheParameterGroupFamily("redis7").description("d")));
            caller.createCacheParameterGroup(r -> r.cacheParameterGroupName("allowed-" + suffix)
                    .cacheParameterGroupFamily("redis7").description("d"));
            admin.deleteCacheParameterGroup(r -> r.cacheParameterGroupName("allowed-" + suffix));
        }
    }

    /**
     * A list in a Query form is read value by value, each of the parameters the SDK numbers it as: CreateStack's
     * ResourceTypes, as {@code cloudformation:ResourceTypes}.
     */
    @Test
    void aCloudFormationResourceTypesListIsReadFromItsQueryForm() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("cloudformation:CreateStack",
                "{\"ForAnyValue:StringLike\":{\"cloudformation:ResourceTypes\":\"AWS::IAM::*\"}}");
        String template = """
                {"Resources":{"Handle":{"Type":"AWS::CloudFormation::WaitConditionHandle"}}}""";
        try (CloudFormationClient admin = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint);
             CloudFormationClient caller = AwsTestClients.create(CloudFormationClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.createStack(r -> r.stackName("denied-" + suffix).templateBody(template)
                    .resourceTypes("AWS::CloudFormation::WaitConditionHandle", "AWS::IAM::Role")));
            caller.createStack(r -> r.stackName("allowed-" + suffix).templateBody(template)
                    .resourceTypes("AWS::CloudFormation::WaitConditionHandle"));
            admin.deleteStack(r -> r.stackName("allowed-" + suffix));
        }
    }

    /**
     * CreateBucket's body is its CreateBucketConfiguration, whose LocationConstraint is read beside the keys S3's own
     * reader gives.
     */
    @Test
    void anS3LocationConstraintIsReadFromTheConfigurationThatIsItsWholeBody() {
        String suffix = suffix();
        UserCredentials user = deniedWhen("s3:CreateBucket",
                "{\"StringEquals\":{\"s3:locationconstraint\":\"eu-west-1\"}}");
        try (S3Client admin = s3(ACCOUNT, "test", Region.EU_WEST_2);
             S3Client denied = s3(user.accessKeyId(), user.secretAccessKey(), Region.EU_WEST_1);
             S3Client served = s3(user.accessKeyId(), user.secretAccessKey(), Region.EU_WEST_2)) {
            denied(() -> denied.createBucket(r -> r.bucket("denied-" + suffix)
                    .createBucketConfiguration(c -> c.locationConstraint("eu-west-1"))));
            served.createBucket(r -> r.bucket("allowed-" + suffix)
                    .createBucketConfiguration(c -> c.locationConstraint("eu-west-2")));
            admin.deleteBucket(r -> r.bucket("allowed-" + suffix));
        }
    }

    /** Lambda's own reader gives a web function endpoint's keys; AddPermission's Principal is read beside them. */
    @Test
    void aLambdaPrincipalIsReadBesideTheKeysLambdasOwnReaderGives() {
        UserCredentials user = deniedWhen("lambda:AddPermission",
                "{\"StringEquals\":{\"lambda:Principal\":\"sns.amazonaws.com\"}}");
        String function = "missing-" + suffix();
        try (LambdaClient caller = AwsTestClients.create(LambdaClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            denied(() -> caller.addPermission(r -> r.functionName(function).statementId("s")
                    .action("lambda:InvokeFunction").principal("sns.amazonaws.com")));
            // Another principal is not refused, so the request reaches Lambda, which has no such function.
            assertThrows(ResourceNotFoundException.class, () -> caller.addPermission(r -> r.functionName(function)
                    .statementId("s").action("lambda:InvokeFunction").principal("s3.amazonaws.com")));
        }
    }

    /**
     * A boolean member is read as AWS's JSON deserializers read one: a {@code MultiRegion} of {@code "yes"} is
     * {@code true}, so a deny on {@code kms:MultiRegion} being true refuses it, and one of {@code "no"} is served. A
     * number, which they refuse before the request is authorized, names nothing ({@code EksClusterConditions}).
     */
    @Test
    void aKmsMultiRegionFlagIsReadAsTheDeserializerReadsIt() {
        UserCredentials user = deniedWhen("kms:CreateKey", "{\"Bool\":{\"kms:MultiRegion\":\"true\"}}");
        json("kms", "TrentService.CreateKey", user.accessKeyId(), "{\"MultiRegion\":\"yes\"}").statusCode(400)
                .body(containsString("AccessDenied"));
        String keyId = json("kms", "TrentService.CreateKey", user.accessKeyId(), "{\"MultiRegion\":\"no\"}")
                .statusCode(200).extract().jsonPath().getString("KeyMetadata.KeyId");
        json("kms", "TrentService.ScheduleKeyDeletion", ACCOUNT,
                "{\"KeyId\":\"" + keyId + "\",\"PendingWindowInDays\":7}").statusCode(200);
    }

    /**
     * A key holding an ARN takes no name a member also accepts: {@code ecs:cluster} is given a cluster's ARN, and a
     * request naming the cluster by its name gives it no value, so a condition matching the name matches nothing.
     */
    @Test
    void anArnKeyTakesNoNameItsMemberAlsoAccepts() {
        String cluster = "denied-" + suffix();
        UserCredentials byArn = deniedWhen("ecs:ListServices",
                "{\"ArnLike\":{\"ecs:cluster\":\"arn:aws:ecs:*:*:cluster/denied-*\"}}");
        json("ecs", ECS + "ListServices", byArn.accessKeyId(),
                "{\"cluster\":\"arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + cluster + "\"}").statusCode(400)
                .body(containsString("AccessDenied"));
        UserCredentials byName = deniedWhen("ecs:ListServices", "{\"StringLike\":{\"ecs:cluster\":\"denied-*\"}}");
        json("ecs", ECS + "ListServices", byName.accessKeyId(), "{\"cluster\":\"" + cluster + "\"}")
                .body(not(containsString("AccessDenied")));
    }

    /**
     * A key naming a path of members reads the member at that path from the top of the request:
     * {@code codebuild:vpcConfig.vpcId}, CreateProject's {@code vpcConfig.vpcId}. A key holding a variable is read
     * under the name each element of its list fills it with:
     * {@code codebuild:secondarySources/${sourceIdentifier}.location}, each secondary source's location under its
     * identifier.
     */
    @Test
    void aCodeBuildPathKeyAndAKeyHoldingAVariableReadTheMembersTheyName() {
        UserCredentials byPath = deniedWhen("codebuild:CreateProject",
                "{\"StringEquals\":{\"codebuild:vpcConfig.vpcId\":\"vpc-denied\"}}");
        String vpc = ",\"vpcConfig\":{\"vpcId\":\"%s\",\"subnets\":[\"subnet-1\"],\"securityGroupIds\":[\"sg-1\"]}";
        createProject(byPath, vpc.formatted("vpc-denied")).statusCode(400).body(containsString("AccessDenied"));
        servedProject(byPath, vpc.formatted("vpc-other"));
        UserCredentials byVariable = deniedWhen("codebuild:CreateProject",
                "{\"StringLike\":{\"codebuild:secondarySources/restricted.location\":\"*\"}}");
        String source = ",\"secondarySources\":[{\"type\":\"S3\",\"sourceIdentifier\":\"%s\","
                + "\"location\":\"bucket/source.zip\"}]";
        createProject(byVariable, source.formatted("restricted")).statusCode(400)
                .body(containsString("AccessDenied"));
        servedProject(byVariable, source.formatted("other"));
    }

    /**
     * {@code kms:EncryptionContext:${EncryptionContextKey}} is read once for each pair of the request's encryption
     * context, under its key, which a policy names letter case aside, as KMS's guide says: "The key name is not case
     * sensitive."
     */
    @Test
    void aKmsEncryptionContextPairIsReadUnderItsKey() {
        UserCredentials user = deniedWhen("kms:Encrypt",
                "{\"StringEquals\":{\"kms:EncryptionContext:Stage\":\"prod\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String keyId = admin.createKey(r -> r.description("encryption context")).keyMetadata().keyId();
            try {
                SdkBytes plaintext = SdkBytes.fromUtf8String("p");
                denied(() -> caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("Stage", "prod"))));
                denied(() -> caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("stage", "prod"))));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Stage", "dev")));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Team", "prod")));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * {@code kms:EncryptionContextKeys} holds the key of each pair of the request's encryption context, without its
     * value, as the Service Authorization Reference says: "This condition key evaluates only the key in each key-value
     * encryption context pair".
     */
    @Test
    void aKmsEncryptionContextKeysAreReadWithoutTheirValues() {
        UserCredentials user = deniedWhen("kms:Encrypt",
                "{\"ForAnyValue:StringEquals\":{\"kms:EncryptionContextKeys\":\"Stage\"}}");
        // Denied any key but Team: a blank key is a key of the context KMS keeps, so it is outside the list too.
        UserCredentials listed = deniedWhen("kms:Encrypt",
                "{\"ForAnyValue:StringNotEquals\":{\"kms:EncryptionContextKeys\":[\"Team\"]}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient caller = AwsTestClients.create(KmsClient.builder(), user.accessKeyId(),
                     user.secretAccessKey(), Region.US_EAST_1, endpoint);
             KmsClient teams = AwsTestClients.create(KmsClient.builder(), listed.accessKeyId(),
                     listed.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String keyId = admin.createKey(r -> r.description("encryption context keys")).keyMetadata().keyId();
            try {
                SdkBytes plaintext = SdkBytes.fromUtf8String("p");
                denied(() -> caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("Stage", "any", "Team", "a"))));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Team", "Stage")));
                caller.encrypt(r -> r.keyId(keyId).plaintext(plaintext));
                teams.encrypt(r -> r.keyId(keyId).plaintext(plaintext).encryptionContext(Map.of("Team", "a")));
                denied(() -> teams.encrypt(r -> r.keyId(keyId).plaintext(plaintext)
                        .encryptionContext(Map.of("Team", "a", " ", "extra"))));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /**
     * {@code kms:CallerAccount} holds the caller's account, as the Service Authorization Reference says: "based on the
     * AWS account ID of the caller".
     */
    @Test
    void aKmsRequestCarriesItsCallersAccount() {
        UserCredentials ours = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:CallerAccount\":\"" + ACCOUNT + "\"}}");
        UserCredentials others = deniedWhen("kms:DescribeKey",
                "{\"StringEquals\":{\"kms:CallerAccount\":\"111122223333\"}}");
        try (KmsClient admin = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
             KmsClient denied = AwsTestClients.create(KmsClient.builder(), ours.accessKeyId(),
                     ours.secretAccessKey(), Region.US_EAST_1, endpoint);
             KmsClient served = AwsTestClients.create(KmsClient.builder(), others.accessKeyId(),
                     others.secretAccessKey(), Region.US_EAST_1, endpoint)) {
            String keyId = admin.createKey(r -> r.description("caller account")).keyMetadata().keyId();
            try {
                denied(() -> denied.describeKey(r -> r.keyId(keyId)));
                served.describeKey(r -> r.keyId(keyId));
            } finally {
                admin.scheduleKeyDeletion(r -> r.keyId(keyId).pendingWindowInDays(7));
            }
        }
    }

    /** A CodeBuild CreateProject request, with {@code extra} members, signed as {@code user}. */
    private ValidatableResponse createProject(UserCredentials user, String extra) {
        return json("codebuild", "CodeBuild_20161006.CreateProject", user.accessKeyId(), ("{\"name\":\"named-keys-%s\","
                + "\"source\":{\"type\":\"NO_SOURCE\",\"buildspec\":\"version: 0.2\"},"
                + "\"artifacts\":{\"type\":\"NO_ARTIFACTS\"},\"environment\":{\"type\":\"LINUX_CONTAINER\","
                + "\"image\":\"aws/codebuild/standard:7.0\",\"computeType\":\"BUILD_GENERAL1_SMALL\"},"
                + "\"serviceRole\":\"arn:aws:iam::%s:role/named-keys\"%s}").formatted(suffix(), ACCOUNT, extra));
    }

    /** A CreateProject request the deny does not refuse, its project deleted. */
    private void servedProject(UserCredentials user, String extra) {
        String name = createProject(user, extra).statusCode(200).extract().jsonPath().getString("project.name");
        json("codebuild", "CodeBuild_20161006.DeleteProject", ACCOUNT, "{\"name\":\"" + name + "\"}")
                .statusCode(200);
    }

    /** A new user allowed everything, but denied {@code action} under {@code condition}. */
    private UserCredentials deniedWhen(String action, String condition) {
        String name = "named-keys-" + suffix();
        String authorization = auth(ACCOUNT, "iam");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "named-keys", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
                {"Effect":"Deny","Action":"%s","Resource":"*","Condition":%s}]}""".formatted(action, condition));
        return user;
    }

    /** A JSON request to {@code target}, as {@code <prefix>.<Operation>}, signed as {@code accessKeyId}. */
    private ValidatableResponse json(String service, String target, String accessKeyId, String body) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1").header("X-Amz-Target", target)
                .header("Authorization", auth(accessKeyId, service)).body(body.getBytes(StandardCharsets.UTF_8))
                .post("/").then();
    }

    private S3Client s3(String accessKeyId, String secretAccessKey, Region region) {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), accessKeyId, secretAccessKey, region,
                endpoint);
    }

    /** Refused by the deny, with the status each protocol gives it: 400 over JSON, 403 otherwise. */
    private static void denied(Executable call) {
        AwsServiceException error = assertThrows(AwsServiceException.class, call);
        assertTrue(error.awsErrorDetails().errorCode().startsWith("AccessDenied"), error.getMessage());
        assertTrue(error.getMessage().contains("with an explicit deny"), error.getMessage());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
