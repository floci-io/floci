package io.floci.aws.services.iam;

import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import tools.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each service that holds a resource-based policy supplies it to IAM policy evaluation for the resource its ARN names,
 * read in the account the ARN names, whichever account asks, and owned by that account: {@code OWNER} attaches a
 * policy to a resource of its own, and the policies supplied for the resource's ARN, outside any request of that
 * account, carry it. The same ARN in another account carries none.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ResourcePolicyProvidersIntegrationTest {

    /** The account that owns every resource this class makes, which no other test uses. */
    private static final String OWNER = "731000000171";
    /** The account a policy here grants, and the one this class's checks read as. */
    private static final String GRANTEE = "000000000000";
    /** The management account of an organization of this class's own. */
    private static final String ORGANIZATION_OWNER = "731000000173";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    Instance<ResourcePolicyProvider> providers;

    @Inject
    ObjectMapper objectMapper;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void secretsManagerSuppliesASecretsPolicy() {
        String arn = json("secretsmanager", "secretsmanager.CreateSecret", "1.1",
                Map.of("Name", name("secret"), "SecretString", "s")).extract().path("ARN");
        String sid = sid();
        json("secretsmanager", "secretsmanager.PutResourcePolicy", "1.1",
                Map.of("SecretId", arn, "ResourcePolicy", policy(sid, "secretsmanager:GetSecretValue", arn)));
        assertSupplied(arn, sid);
    }

    @Test
    void dynamoDbSuppliesATablesPolicyForTheTableAndItsIndexes() {
        String arn = json("dynamodb", "DynamoDB_20120810.CreateTable", "1.0", Map.of("TableName", name("table"),
                "AttributeDefinitions", List.of(Map.of("AttributeName", "id", "AttributeType", "S")),
                "KeySchema", List.of(Map.of("AttributeName", "id", "KeyType", "HASH")),
                "BillingMode", "PAY_PER_REQUEST")).extract().path("TableDescription.TableArn");
        String sid = sid();
        json("dynamodb", "DynamoDB_20120810.PutResourcePolicy", "1.0",
                Map.of("ResourceArn", arn, "Policy", policy(sid, "dynamodb:GetItem", arn)));
        assertSupplied(arn, sid);
    }

    @Test
    void dynamoDbSuppliesAStreamsPolicyForTheStreamAndNotTheTable() {
        ValidatableResponse created = json("dynamodb", "DynamoDB_20120810.CreateTable", "1.0",
                Map.of("TableName", name("table"),
                        "AttributeDefinitions", List.of(Map.of("AttributeName", "id", "AttributeType", "S")),
                        "KeySchema", List.of(Map.of("AttributeName", "id", "KeyType", "HASH")),
                        "BillingMode", "PAY_PER_REQUEST",
                        "StreamSpecification", Map.of("StreamEnabled", true, "StreamViewType", "KEYS_ONLY")));
        String tableArn = created.extract().path("TableDescription.TableArn");
        String streamArn = created.extract().path("TableDescription.LatestStreamArn");
        String sid = sid();
        json("dynamodb", "DynamoDB_20120810.PutResourcePolicy", "1.0",
                Map.of("ResourceArn", streamArn, "Policy", policy(sid, "dynamodb:GetRecords", streamArn)));
        assertSupplied(streamArn, sid);
        assertTrue(ResourcePolicyProviders.policiesFor(providers, null, tableArn).stream()
                .noneMatch(policy -> policy.policyDocument() != null && policy.policyDocument().contains(sid)),
                () -> tableArn + " supplied the policy of " + streamArn);
    }

    @Test
    void backupSuppliesAVaultsAccessPolicy() {
        String vault = name("vault");
        String arn = owner("backup").body("{}").put("/backup-vaults/" + vault).then().statusCode(200)
                .extract().path("BackupVaultArn");
        String sid = sid();
        owner("backup").body(Map.of("Policy", policy(sid, "backup:CopyIntoBackupVault", arn)))
                .put("/backup-vaults/" + vault + "/access-policy").then().statusCode(lessThan(300));
        assertSupplied(arn, sid);
    }

    @Test
    void s3VectorsSuppliesABucketsPolicyForTheBucketAndItsIndexes() {
        String bucket = name("vectors");
        String arn = owner("s3vectors").body(Map.of("vectorBucketName", bucket)).post("/CreateVectorBucket").then()
                .statusCode(200).extract().path("vectorBucketArn");
        String sid = sid();
        owner("s3vectors").body(Map.of("vectorBucketName", bucket,
                        "policy", policy(sid, "s3vectors:QueryVectors", arn + "/*")))
                .post("/PutVectorBucketPolicy").then().statusCode(200);
        assertSupplied(arn, sid);
    }

    @Test
    void s3TablesSuppliesATableBucketsPolicy() {
        String arn = owner("s3tables").body(Map.of("name", name("tables"))).put("/buckets").then().statusCode(200)
                .extract().path("arn");
        String sid = sid();
        owner("s3tables").urlEncodingEnabled(false)
                .body(Map.of("resourcePolicy", policy(sid, "s3tables:GetTableBucket", arn)))
                .put("/buckets/" + URLEncoder.encode(arn, StandardCharsets.UTF_8) + "/policy").then().statusCode(200);
        assertSupplied(arn, sid);
    }

    @Test
    void ssmSuppliesAParametersPolicy() {
        String parameter = name("parameter");
        json("ssm", "AmazonSSM.PutParameter", "1.1",
                Map.of("Name", parameter, "Value", "v", "Type", "String", "Tier", "Advanced"));
        String arn = "arn:aws:ssm:" + REGION + ":" + OWNER + ":parameter/" + parameter;
        String sid = sid();
        json("ssm", "AmazonSSM.PutResourcePolicy", "1.1",
                Map.of("ResourceArn", arn, "Policy", policy(sid, "ssm:GetParameter", arn)));
        assertSupplied(arn, sid);
    }

    @Test
    void sesSuppliesAnIdentitysSendingAuthorizationPolicies() {
        String identity = name("sender") + "@example.com";
        owner("ses").body(Map.of("EmailIdentity", identity)).post("/v2/email/identities").then().statusCode(200);
        String arn = "arn:aws:ses:" + REGION + ":" + OWNER + ":identity/" + identity;
        String sid = sid();
        owner("ses").body(Map.of("Policy", policy(sid, "ses:SendEmail", arn)))
                .post("/v2/email/identities/" + identity + "/policies/send").then().statusCode(200);
        assertSupplied(arn, sid);
    }

    @Test
    void cloudWatchLogsSuppliesADestinationsPolicy() {
        KinesisClient kinesis = AwsTestClients.create(KinesisClient.builder(), OWNER, Region.of(REGION));
        cleanup.register(kinesis::close);
        String stream = name("logs-stream");
        kinesis.createStream(b -> b.streamName(stream).shardCount(1));
        cleanup.register(() -> kinesis.deleteStream(b -> b.streamName(stream)));
        String streamArn = kinesis.describeStreamSummary(b -> b.streamName(stream))
                .streamDescriptionSummary().streamARN();
        String roleArn = createLogsDeliveryRole(streamArn);

        String destination = name("destination");
        String arn = json("logs", "Logs_20140328.PutDestination", "1.1", Map.of("destinationName", destination,
                "targetArn", streamArn, "roleArn", roleArn)).extract().path("destination.arn");
        String sid = sid();
        json("logs", "Logs_20140328.PutDestinationPolicy", "1.1", Map.of("destinationName", destination,
                "accessPolicy", policy(sid, "logs:PutSubscriptionFilter", arn)));
        assertSupplied(arn, sid);
    }

    private String createLogsDeliveryRole(String streamArn) {
        String trust = objectMapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(Map.of(
                "Effect", "Allow", "Principal", Map.of("Service", ServicePrincipals.of("logs")),
                "Action", "sts:AssumeRole"))));
        String delivery = objectMapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(Map.of(
                "Effect", "Allow", "Action", "kinesis:PutRecord", "Resource", streamArn))));
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, OWNER, "/", name("logs-role"), trust, delivery);
    }

    @Test
    void glueSuppliesTheDataCatalogsPolicyForItsResources() {
        String arn = "arn:aws:glue:" + REGION + ":" + OWNER + ":catalog";
        String sid = sid();
        json("glue", "AWSGlue.PutResourcePolicy", "1.1",
                Map.of("PolicyInJson", policy(sid, "glue:GetDatabase", arn)));
        assertSupplied(arn, sid);
        assertSupplied("arn:aws:glue:" + REGION + ":" + OWNER + ":database/" + name("db"), sid);
        // A job is no Data Catalog resource, which the catalog's policy governs alone: it is its account's, with none.
        String job = "arn:aws:glue:" + REGION + ":" + OWNER + ":job/" + name("job");
        assertEquals(List.of(new ResourcePolicyProvider.ResourcePolicy(null, OWNER)),
                ResourcePolicyProviders.policiesFor(providers, null, job), job);
    }

    @Test
    void wafSuppliesARuleGroupsPermissionPolicy() {
        String arn = json("wafv2", "AWSWAF_20190729.CreateRuleGroup", "1.1", Map.of("Name", name("rules"),
                "Scope", "REGIONAL", "Capacity", 1, "Rules", List.of(), "VisibilityConfig",
                Map.of("SampledRequestsEnabled", false, "CloudWatchMetricsEnabled", false, "MetricName", "rules")))
                .extract().path("Summary.ARN");
        String sid = sid();
        json("wafv2", "AWSWAF_20190729.PutPermissionPolicy", "1.1",
                Map.of("ResourceArn", arn, "Policy", policy(sid, "wafv2:CreateWebACL", arn)));
        assertSupplied(arn, sid);
    }

    @Test
    void bedrockSuppliesAGuardrailsPolicy() {
        String arn = owner("bedrock").body(Map.of("name", name("guardrail"), "blockedInputMessaging", "no",
                        "blockedOutputsMessaging", "no", "wordPolicyConfig",
                        Map.of("wordsConfig", List.of(Map.of("text", "blocked"))))).post("/guardrails").then().statusCode(202)
                .extract().path("guardrailArn");
        String sid = sid();
        owner("bedrock").body(Map.of("resourceArn", arn, "resourcePolicy", policy(sid,
                        "arn:aws:iam::" + OWNER + ":root", "bedrock:ApplyGuardrail", arn)))
                .post("/resource-policy").then().statusCode(201);
        assertSupplied(arn, sid);
    }

    @Test
    void bedrockAgentCoreSuppliesAResourcesPolicy() {
        String arn = "arn:aws:bedrock-agentcore:" + REGION + ":" + OWNER + ":runtime/" + name("runtime");
        String sid = sid();
        owner("bedrock-agentcore").urlEncodingEnabled(false)
                .body(Map.of("policy", policy(sid, "bedrock-agentcore:InvokeAgentRuntime", arn)))
                .put("/resourcepolicy/" + URLEncoder.encode(arn, StandardCharsets.UTF_8)).then().statusCode(201);
        assertSupplied(arn, sid);
    }

    @Test
    void paymentCryptographySuppliesAKeysPolicy() {
        String arn = json("payment-cryptography", "PaymentCryptographyControlPlane.CreateKey", "1.0",
                Map.of("KeyAttributes", Map.of("KeyAlgorithm", "AES_256", "KeyClass", "SYMMETRIC_KEY",
                                "KeyUsage", "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
                                "KeyModesOfUse", Map.of("Encrypt", true, "Decrypt", true)),
                        "Exportable", true)).extract().path("Key.KeyArn");
        String sid = sid();
        json("payment-cryptography", "PaymentCryptographyControlPlane.PutResourcePolicy", "1.0",
                Map.of("ResourceArn", arn, "Policy", policy(sid, "payment-cryptography:EncryptData", arn)));
        assertSupplied(arn, sid);
    }

    @Test
    void ecrSuppliesTheRegistrysPolicyForItsRepositories() {
        String sid = sid();
        String repositories = "arn:aws:ecr:" + REGION + ":" + OWNER + ":repository/*";
        json("ecr", "AmazonEC2ContainerRegistry_V20150921.PutRegistryPolicy", "1.1",
                Map.of("policyText", policy(sid, "ecr:ReplicateImage", repositories)));
        assertSupplied("arn:aws:ecr:" + REGION + ":" + OWNER + ":repository/" + name("repo"), sid);
    }

    @Test
    void cloudHsmSuppliesABackupsPolicy() {
        String cluster = json("cloudhsmv2", "BaldrApiService.CreateCluster", "1.1",
                Map.of("HsmType", "hsm1.medium", "SubnetIds", List.of("subnet-rp01")))
                .extract().path("Cluster.ClusterId");
        String arn = json("cloudhsmv2", "BaldrApiService.DescribeBackups", "1.1",
                Map.of("Filters", Map.of("clusterIds", List.of(cluster)))).extract().path("Backups[0].BackupArn");
        assertTrue(arn.startsWith("arn:aws:cloudhsm:" + REGION + ":" + OWNER + ":backup/backup-"), arn);
        String sid = sid();
        json("cloudhsmv2", "BaldrApiService.PutResourcePolicy", "1.1",
                Map.of("ResourceArn", arn, "Policy", policy(sid, "cloudhsm:CopyBackupToRegion", arn)));
        assertSupplied(arn, sid);
    }

    @Test
    void marketplaceSuppliesAnEntitysPolicy() {
        String changeSet = owner("aws-marketplace").body(Map.of("Catalog", "AWSMarketplace", "ChangeSet",
                        List.of(Map.of("ChangeType", "CreateProduct", "Entity",
                                Map.of("Type", "SaaSProduct@1.0", "Identifier", "@1"), "DetailsDocument", Map.of()))))
                .post("/StartChangeSet").then().statusCode(200).extract().path("ChangeSetId");
        String arn = owner("aws-marketplace").get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=" + changeSet)
                .then().statusCode(200).extract().path("ChangeSet[0].EntityArn");
        String sid = sid();
        owner("aws-marketplace").body(Map.of("ResourceArn", arn,
                        "Policy", policy(sid, "aws-marketplace:DescribeEntity", arn)))
                .post("/PutResourcePolicy").then().statusCode(200);
        assertSupplied(arn, sid);
    }

    @Test
    void organizationsSuppliesAnOrganizationsPolicyForItsResources() {
        String arn = OrganizationsRequests.request(ORGANIZATION_OWNER, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .post("/").then().statusCode(200).extract().path("Organization.Arn");
        String sid = sid();
        OrganizationsRequests.request(ORGANIZATION_OWNER, "PutResourcePolicy",
                        objectMapper.writeValueAsString(Map.of("Content",
                                policy(sid, "organizations:DescribeOrganization", arn))))
                .post("/").then().statusCode(200);
        assertSupplied(ORGANIZATION_OWNER, arn, sid);
    }

    /** The policy of each statement attached in {@code OWNER}'s account, as the ARN's providers supply it. */
    private void assertSupplied(String arn, String sid) {
        assertSupplied(OWNER, arn, sid);
    }

    private void assertSupplied(String owner, String arn, String sid) {
        List<ResourcePolicyProvider.ResourcePolicy> policies = ResourcePolicyProviders.policiesFor(providers, null,
                arn);
        assertTrue(policies.stream().anyMatch(policy -> policy.policyDocument() != null
                && policy.policyDocument().contains(sid) && owner.equals(policy.ownerAccountId())),
                () -> arn + " supplied " + policies);
        assertEquals(owner, ResourcePolicyProviders.ownerAccount(policies, arn));

        String elsewhere = arn.replace(":" + owner + ":", ":" + GRANTEE + ":");
        assertTrue(ResourcePolicyProviders.policiesFor(providers, null, elsewhere).stream()
                .noneMatch(policy -> policy.policyDocument() != null && policy.policyDocument().contains(sid)),
                () -> elsewhere + " supplied the policy of " + arn);
    }

    /** A policy granting {@code GRANTEE} the action on the resource, its one statement marked by {@code sid}. */
    private String policy(String sid, String action, String resource) {
        return policy(sid, GRANTEE, action, resource);
    }

    private String policy(String sid, String principal, String action, String resource) {
        return objectMapper.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(Map.of(
                "Sid", sid, "Effect", "Allow", "Principal", Map.of("AWS", principal), "Action", action,
                "Resource", resource))));
    }

    /** A JSON-protocol request of {@code OWNER}'s, which must succeed. */
    private static ValidatableResponse json(String service, String target, String version, Map<String, ?> body) {
        return owner(service).header("X-Amz-Target", target).contentType("application/x-amz-json-" + version)
                .body(body).post("/").then().statusCode(200);
    }

    /** A request signed as the root of {@code OWNER}, which owns what it makes. */
    private static RequestSpecification owner(String service) {
        return given().header("Authorization", auth(OWNER, REGION, service)).contentType("application/json");
    }

    private static String name(String kind) {
        return "rp-" + kind + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String sid() {
        return "Sid" + UUID.randomUUID().toString().replace("-", "");
    }
}
