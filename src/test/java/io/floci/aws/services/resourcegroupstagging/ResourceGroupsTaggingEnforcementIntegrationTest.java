package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.GlueRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Resource Groups Tagging API's writes need, beside {@code tag:TagResources} or {@code tag:UntagResources}, the
 * tagging permission of the service that owns each resource they name: "In addition to the tag:TagResources
 * permission required by this operation, you must also have the tagging permission defined by the service that
 * created the resource". A resource the caller may not tag is answered in {@code FailedResourcesMap} with
 * {@code AccessDeniedException}, as {@code FailureInfo} gives it, and is left as it was, while the others are written.
 *
 * <p>{@code anScpDenyOfTheOwningActionRefusesTheResource} relies on the SCP enforcement {@link IamEnforcementProfile}
 * turns on next to IAM enforcement, and removes the organization it creates once it ends.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ResourceGroupsTaggingEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TARGET = "ResourceGroupsTaggingAPI_20170126.";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final String TAGGING = """
            {"Effect":"Allow","Action":["tag:TagResources","tag:UntagResources","tag:GetResources"],"Resource":"*"}""";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** The shared Glue and Organizations senders send their bodies as text of the AWS JSON content types. */
    @BeforeAll
    static void encodeAwsJsonBodies() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aCallerAllowedTheLogGroupsTagActionTagsIt() {
        String logGroup = logGroup(ACCOUNT);
        String caller = user(ACCOUNT, statement("logs:TagResource", logGroup));

        assertTrue(tag(caller, List.of(logGroup), Map.of("team", "a")).isEmpty());

        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, logGroup));
    }

    /** The negative control: before this check, the same call tagged the group with an empty FailedResourcesMap. */
    @Test
    void aCallerAllowedOnlyTheTaggingApiIsRefusedForTheLogGroupAndItIsLeftAlone() {
        String logGroup = logGroup(ACCOUNT);
        String caller = user(ACCOUNT);

        JsonNode failed = tag(caller, List.of(logGroup), Map.of("team", "a"));

        assertAccessDenied(failed, logGroup, "logs:TagLogGroup");
        assertEquals(Map.of(), logGroupTags(ACCOUNT, logGroup));
    }

    @Test
    void anUntagByACallerAllowedOnlyTheTaggingApiIsRefusedAndTheTagStays() {
        String logGroup = logGroup(ACCOUNT);
        tag(ACCOUNT, List.of(logGroup), Map.of("team", "a"));
        String caller = user(ACCOUNT);

        JsonNode failed = untag(caller, List.of(logGroup), List.of("team"));

        assertAccessDenied(failed, logGroup, "logs:UntagLogGroup");
        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, logGroup));
    }

    /** A call naming one allowed and one refused resource succeeds, writing the first and reporting the second. */
    @Test
    void aMixedCallWritesTheAllowedLogGroupAndReportsTheRefusedOne() {
        String allowed = logGroup(ACCOUNT);
        String refused = logGroup(ACCOUNT);
        String caller = user(ACCOUNT, statement("logs:TagResource", allowed));

        JsonNode failed = tag(caller, List.of(allowed, refused), Map.of("team", "a"));

        assertEquals(List.of(refused), fieldNames(failed));
        assertAccessDenied(failed, refused, "logs:TagLogGroup");
        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, allowed));
        assertEquals(Map.of(), logGroupTags(ACCOUNT, refused));
    }

    /** The owning action is checked with the tags the request writes as {@code aws:RequestTag/<key>}. */
    @Test
    void aGrantConditionedOnTheRequestsTagsRefusesAnotherValue() {
        String logGroup = logGroup(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"logs:TagResource","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""".formatted(logGroup));

        assertAccessDenied(tag(caller, List.of(logGroup), Map.of("team", "b")), logGroup, "logs:TagLogGroup");
        assertEquals(Map.of(), logGroupTags(ACCOUNT, logGroup));
        assertTrue(tag(caller, List.of(logGroup), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, logGroup));
    }

    /** The owning action is checked with the resource's own tags as {@code aws:ResourceTag/<key>}. */
    @Test
    void aDenyConditionedOnTheResourcesTagRefusesTheUntag() {
        String logGroup = logGroup(ACCOUNT);
        tag(ACCOUNT, List.of(logGroup), Map.of("env", "prod", "team", "a"));
        String caller = user(ACCOUNT, statement("logs:UntagResource", "*"), """
                {"Effect":"Deny","Action":"logs:Untag*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertAccessDenied(untag(caller, List.of(logGroup), List.of("team")), logGroup, "logs:UntagLogGroup");
        assertEquals(Map.of("env", "prod", "team", "a"), logGroupTags(ACCOUNT, logGroup));
    }

    /** The keys a request writes are {@code aws:TagKeys}, so an allowlist of keys holds through the tagging API. */
    @Test
    void anAllowlistOfTagKeysIsHonoured() {
        String logGroup = logGroup(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"logs:TagResource","Resource":"*",
                 "Condition":{"ForAllValues:StringEquals":{"aws:TagKeys":["team"]}}}""");

        assertAccessDenied(tag(caller, List.of(logGroup), Map.of("owner", "x")), logGroup, "logs:TagLogGroup");
        assertTrue(tag(caller, List.of(logGroup), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, logGroup));
    }

    /**
     * A resource only the tagging store holds is checked too, an ECS cluster here, and a refused untag leaves the
     * store's copy alone.
     */
    @Test
    void aResourceOnlyTheTaggingStoreHoldsIsRefusedToACallerAllowedOnlyTheTaggingApiAndItsStoredTagsStay() {
        String cluster = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + uniqueName(12);
        String caller = user(ACCOUNT);

        assertAccessDenied(tag(caller, List.of(cluster), Map.of("team", "a")), cluster, "ecs:TagResource");
        assertEquals(Map.of(), listedTags(cluster));

        tag(ACCOUNT, List.of(cluster), Map.of("team", "a"));
        assertAccessDenied(untag(caller, List.of(cluster), List.of("team")), cluster, "ecs:UntagResource");
        assertEquals(Map.of("team", "a"), listedTags(cluster));
        untag(ACCOUNT, List.of(cluster), List.of("team"));
    }

    /** An explicit deny of the owning action in the caller's permissions boundary refuses the resource. */
    @Test
    void aPermissionsBoundaryDenyOfTheOwningActionRefusesTheResource() {
        String logGroup = logGroup(ACCOUNT);
        String name = "tagging-boundary-" + UUID.randomUUID().toString().substring(0, 8);
        String caller = namedUser(ACCOUNT, name, statement("logs:TagResource", logGroup));
        String boundary = iam(ACCOUNT, "CreatePolicy", Map.of("PolicyName", name, "PolicyDocument", policy(TAGGING,
                "{\"Effect\":\"Deny\",\"Action\":\"logs:Tag*\",\"Resource\":\"*\"}")))
                .then().statusCode(200).extract().xmlPath().getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam(ACCOUNT, "DeletePolicy", Map.of("PolicyArn", boundary)));
        iam(ACCOUNT, "PutUserPermissionsBoundary", Map.of("UserName", name, "PermissionsBoundary", boundary))
                .then().statusCode(200);
        cleanup.register(() -> iam(ACCOUNT, "DeleteUserPermissionsBoundary", Map.of("UserName", name)));

        assertAccessDenied(tag(caller, List.of(logGroup), Map.of("team", "a")), logGroup, "logs:TagLogGroup");
        assertEquals(Map.of(), logGroupTags(ACCOUNT, logGroup));
    }

    /** An explicit deny of the owning action in a service control policy refuses the resource. */
    @Test
    void anScpDenyOfTheOwningActionRefusesTheResource() {
        String management = Long.toString(ThreadLocalRandom.current().nextLong(800000000000L, 899999999999L));
        org(management, "CreateOrganization", Map.of("FeatureSet", "ALL")).then().statusCode(200);
        cleanup.register(() -> org(management, "DeleteOrganization", Map.of()));
        String root = org(management, "ListRoots", Map.of()).then().statusCode(200).extract().path("Roots[0].Id");
        org(management, "EnablePolicyType", Map.of("RootId", root, "PolicyType", "SERVICE_CONTROL_POLICY"))
                .then().statusCode(200);
        String member = org(management, "CreateAccount", Map.of("AccountName", "tagging-member",
                "Email", UUID.randomUUID() + "@example.com")).then().statusCode(200).extract()
                .path("CreateAccountStatus.AccountId");
        cleanup.register(() -> org(management, "RemoveAccountFromOrganization", Map.of("AccountId", member)));
        String logGroup = logGroup(member);
        String caller = user(member, statement("logs:TagResource", logGroup));
        String policyId = org(management, "CreatePolicy", Map.of("Name", "deny-tag-log-group",
                "Type", "SERVICE_CONTROL_POLICY", "Description", "Deny tagging log groups", "Content",
                policy("{\"Effect\":\"Deny\",\"Action\":\"logs:Tag*\",\"Resource\":\"*\"}")))
                .then().statusCode(200).extract().path("Policy.PolicySummary.Id");
        cleanup.register(() -> org(management, "DeletePolicy", Map.of("PolicyId", policyId)));
        org(management, "AttachPolicy", Map.of("PolicyId", policyId, "TargetId", member)).then().statusCode(200);
        cleanup.register(() -> org(management, "DetachPolicy", Map.of("PolicyId", policyId, "TargetId", member)));

        assertAccessDenied(tag(caller, List.of(logGroup), Map.of("team", "a")), logGroup, "logs:TagLogGroup");
        assertEquals(Map.of(), logGroupTags(member, logGroup));
    }

    /**
     * A resource whose tagging action the table does not give is written on the tagging API's own permission alone: a
     * queue and a Glue job, whose tagging actions no vendored source says tag or untag it, an Auto Scaling group, of a
     * namespace the table does not have, and an S3 object.
     */
    @Test
    void aResourceTheTableHasNoActionForIsWrittenOnTheTaggingApisOwnPermission() {
        List<String> arns = List.of(queue(), glueJob(), "arn:aws:autoscaling:us-east-1:" + ACCOUNT
                + ":autoScalingGroup:" + UUID.randomUUID() + ":autoScalingGroupName/tagging",
                "arn:aws:s3:::tagging-" + UUID.randomUUID() + "/key.txt");
        String caller = user(ACCOUNT);

        assertTrue(tag(caller, arns, Map.of("team", "a")).isEmpty());
        for (String arn : arns) {
            assertEquals(Map.of("team", "a"), listedTags(arn), arn);
        }
        assertTrue(untag(caller, arns, List.of("team")).isEmpty());
        for (String arn : arns) {
            assertEquals(Map.of(), listedTags(arn), arn);
        }
    }

    /** A caller without the tagging API's own permission is refused the whole call, as before. */
    @Test
    void aCallerWithoutTagTagResourcesIsRefusedTheWholeCall() {
        String logGroup = logGroup(ACCOUNT);
        String caller = userWithout(ACCOUNT, statement("logs:TagResource", logGroup));

        Response response = tagRequest(caller, List.of(logGroup), Map.of("team", "a"));

        assertEquals(400, response.statusCode(), response.asString());
        assertThat(response.asString(), containsString("AccessDeniedException"));
        assertEquals(Map.of(), logGroupTags(ACCOUNT, logGroup));
    }

    /** S3's classic grant, PutBucketTagging and GetBucketTagging without s3:TagResource, tags a bucket. */
    @Test
    void aBucketIsTaggedWithS3sClassicTaggingPermissions() {
        String bucket = bucket();
        String arn = "arn:aws:s3:::" + bucket;
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":["s3:PutBucketTagging","s3:GetBucketTagging"],"Resource":"%s"}"""
                .formatted(arn));

        assertTrue(tag(caller, List.of(arn), Map.of("team", "a")).isEmpty());

        assertEquals(Map.of("team", "a"), listedTags(arn));
        untag(ACCOUNT, List.of(arn), List.of("team"));
    }

    /**
     * An account's root is checked on each resource too: its identity allows every action, but the bucket's own policy
     * still refuses it by an explicit Deny. Any one candidate will do, so a Deny of both refuses the tag.
     */
    @Test
    void theRootIsRefusedATagTheBucketsPolicyDeniesEveryCandidateOf() {
        String arn = "arn:aws:s3:::" + bucket();
        denyInBucketPolicy(arn, "s3:PutBucketTagging", "s3:TagResource");

        assertAccessDenied(tag(ACCOUNT, List.of(arn), Map.of("team", "a")), arn, "s3:PutBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
    }

    /** What a bucket also needs is needed whatever the caller, so the bucket's Deny of reading its tags refuses root. */
    @Test
    void theRootIsRefusedATagWhenTheBucketsPolicyDeniesReadingItsTags() {
        String arn = "arn:aws:s3:::" + bucket();
        denyInBucketPolicy(arn, "s3:GetBucketTagging");

        assertAccessDenied(tag(ACCOUNT, List.of(arn), Map.of("team", "a")), arn, "s3:GetBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
    }

    /** An untag is checked for root the same way, on the untag candidates, and the tag stays. */
    @Test
    void theRootIsRefusedAnUntagTheBucketsPolicyDeniesEveryCandidateOf() {
        String arn = "arn:aws:s3:::" + bucket();
        assertTrue(tag(ACCOUNT, List.of(arn), Map.of("team", "a")).isEmpty());
        denyInBucketPolicy(arn, "s3:PutBucketTagging", "s3:UntagResource");

        assertAccessDenied(untag(ACCOUNT, List.of(arn), List.of("team")), arn, "s3:PutBucketTagging");
        assertEquals(Map.of("team", "a"), listedTags(arn));
    }

    /** With no Deny in the bucket's policy, root tags and untags the bucket. */
    @Test
    void theRootTagsAndUntagsABucketWhosePolicyDeniesNothing() {
        String arn = "arn:aws:s3:::" + bucket();

        assertTrue(tag(ACCOUNT, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(arn));
    }

    /**
     * An EC2 resource's own keys reach the owning service's check as they reach EC2's own: a grant of ec2:CreateTags
     * for the network interfaces of one VPC tags one there through the tagging API, and a grant for another VPC's does
     * not.
     */
    @Test
    void anEc2GrantConditionedOnTheResourcesVpcHoldsThroughTheTaggingApi() {
        String vpc;
        String other;
        String eni;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.207.0.0/16")).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(vpc)));
            other = ec2.createVpc(r -> r.cidrBlock("10.208.0.0/16")).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(other)));
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.207.1.0/24")).subnet().subnetId();
            registerEc2Delete(owner -> owner.deleteSubnet(r -> r.subnetId(subnet)));
            eni = ec2.createNetworkInterface(r -> r.subnetId(subnet)).networkInterface().networkInterfaceId();
            registerEc2Delete(owner -> owner.deleteNetworkInterface(r -> r.networkInterfaceId(eni)));
        }
        String arn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":network-interface/" + eni;
        String grant = """
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                 "Condition":{"StringEquals":{"ec2:Vpc":"arn:aws:ec2:us-east-1:%s:vpc/%s"}}}""";
        String inItsVpc = user(ACCOUNT, grant.formatted(ACCOUNT, vpc));
        String inAnother = user(ACCOUNT, grant.formatted(ACCOUNT, other));

        assertAccessDenied(tag(inAnother, List.of(arn), Map.of("team", "a")), arn, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(arn));
        assertTrue(tag(inItsVpc, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));
    }

    /** "to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission" */
    @Test
    void aBucketIsRefusedToACallerWhoMayNotReadItsTags() {
        String bucket = bucket();
        String arn = "arn:aws:s3:::" + bucket;
        String caller = user(ACCOUNT, statement("s3:PutBucketTagging", arn), statement("s3:TagResource", arn));

        assertAccessDenied(tag(caller, List.of(arn), Map.of("team", "a")), arn, "s3:GetBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
    }

    /**
     * Tagging an instance through the tagging API makes nothing, so {@code ec2:CreateAction} is not set and a grant of
     * {@code ec2:CreateTags} for launches alone does not reach it, as on AWS.
     */
    @Test
    void anEc2GrantForLaunchesAloneIsRefusedThroughTheTaggingApi() {
        String instance = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 17);
        String launchOnly = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                 "Condition":{"StringEquals":{"ec2:CreateAction":"RunInstances"}}}""");
        String anyTagging = user(ACCOUNT, statement("ec2:CreateTags", "*"));

        assertAccessDenied(tag(launchOnly, List.of(instance), Map.of("team", "a")), instance, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(instance));
        assertTrue(tag(anyTagging, List.of(instance), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(instance));
        untag(ACCOUNT, List.of(instance), List.of("team"));
    }

    /** An HTTP API is tagged as its own TagResource is authorized, a POST, and a PUT alone does not reach it. */
    @Test
    void anHttpApiIsTaggedWithApiGatewayPostAndRefusedWithPutAlone() {
        String api = "arn:aws:apigateway:us-east-1::/apis/" + UUID.randomUUID().toString().substring(0, 10);
        String put = user(ACCOUNT, statement("apigateway:PUT", "*"), statement("apigateway:PATCH", "*"));
        String post = user(ACCOUNT, statement("apigateway:POST", "*"), statement("apigateway:PATCH", "*"));

        assertAccessDenied(tag(put, List.of(api), Map.of("team", "a")), api, "apigateway:POST");
        assertEquals(Map.of(), listedTags(api));
        assertTrue(tag(post, List.of(api), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(api));
        untag(ACCOUNT, List.of(api), List.of("team"));
    }

    /**
     * Tagging an API Gateway resource also updates it, so the caller needs {@code apigateway:PATCH} on the resource
     * itself beside the method on its tags resource ("To update the tags for a resource, the user must have PATCH
     * permissions for that resource"): a REST API and an HTTP API are refused without it, both to tag and to untag,
     * and written with it.
     */
    @Test
    void anApiGatewayResourceIsRefusedWithoutPatchOnItselfAndWrittenWithIt() {
        String id = UUID.randomUUID().toString().substring(0, 10);
        String methods = user(ACCOUNT, statement("apigateway:PUT", "*"), statement("apigateway:POST", "*"),
                statement("apigateway:DELETE", "*"));
        String withPatch = user(ACCOUNT, statement("apigateway:PUT", "*"), statement("apigateway:POST", "*"),
                statement("apigateway:DELETE", "*"), statement("apigateway:PATCH", "*"));
        for (String api : List.of("arn:aws:apigateway:us-east-1::/restapis/" + id,
                "arn:aws:apigateway:us-east-1::/apis/" + id)) {
            assertAccessDenied(tag(methods, List.of(api), Map.of("team", "a")), api, "apigateway:PATCH");
            assertEquals(Map.of(), listedTags(api), api);
            assertTrue(tag(withPatch, List.of(api), Map.of("team", "a")).isEmpty(), api);
            assertEquals(Map.of("team", "a"), listedTags(api), api);
            assertAccessDenied(untag(methods, List.of(api), List.of("team")), api, "apigateway:PATCH");
            assertEquals(Map.of("team", "a"), listedTags(api), api);
            assertTrue(untag(withPatch, List.of(api), List.of("team")).isEmpty(), api);
            assertEquals(Map.of(), listedTags(api), api);
        }
    }

    /**
     * The PATCH is checked with the API's own tags as {@code aws:ResourceTag/<key>}, so the API Gateway guide's Deny
     * on a resource tag refuses tagging and untagging the API through the tagging API, as it refuses its own calls.
     */
    @Test
    void aDenyOnARestApisOwnTagRefusesTaggingAndUntaggingIt() {
        String api = restApi(Map.of("env", "prod"));
        String caller = user(ACCOUNT, statement("apigateway:*", "*"), """
                {"Effect":"Deny","Action":"apigateway:*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertAccessDenied(tag(caller, List.of(api), Map.of("team", "a")), api, "apigateway:PATCH");
        assertAccessDenied(untag(caller, List.of(api), List.of("env")), api, "apigateway:PATCH");
        assertEquals(Map.of("env", "prod"), listedTags(api));
    }

    /** The same answers over rpc-v2-cbor, whose requests reach the same handler. */
    @Test
    void theSameAnswersHoldOverRpcV2Cbor() throws Exception {
        String allowed = logGroup(ACCOUNT);
        String refused = logGroup(ACCOUNT);
        String caller = user(ACCOUNT, statement("logs:TagResource", allowed));
        ObjectNode body = JSON.createObjectNode();
        body.putArray("ResourceARNList").add(allowed).add(refused);
        body.putObject("Tags").put("team", "a");

        Response response = given().port(baseUri.getPort())
                .header("Authorization", auth(caller, "tagging"))
                .header("smithy-protocol", "rpc-v2-cbor")
                .contentType("application/cbor").accept("application/cbor")
                .body(CBOR.writeValueAsBytes(body))
                .post("/service/ResourceGroupsTaggingAPI_20170126/operation/TagResources");

        assertEquals(200, response.statusCode());
        JsonNode failed = CBOR.readTree(response.asByteArray()).path("FailedResourcesMap");
        assertEquals(List.of(refused), fieldNames(failed));
        assertAccessDenied(failed, refused, "logs:TagLogGroup");
        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, allowed));
        assertEquals(Map.of(), logGroupTags(ACCOUNT, refused));
    }

    private static void assertAccessDenied(JsonNode failed, String arn, String action) {
        JsonNode entry = failed.path(arn);
        assertEquals("AccessDeniedException", entry.path("ErrorCode").asString(), failed.toString());
        assertEquals(403, entry.path("StatusCode").asInt(), failed.toString());
        assertThat(entry.path("ErrorMessage").asString(), containsString("is not authorized to perform: " + action));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().iterator().forEachRemaining(names::add);
        return names;
    }

    private JsonNode tag(String caller, List<String> arns, Map<String, String> tags) {
        Response response = tagRequest(caller, arns, tags);
        assertEquals(200, response.statusCode(), response.asString());
        return JSON.readTree(response.asByteArray()).path("FailedResourcesMap");
    }

    private Response tagRequest(String caller, List<String> arns, Map<String, String> tags) {
        ObjectNode body = JSON.createObjectNode();
        arns.forEach(body.putArray("ResourceARNList")::add);
        ObjectNode tagged = body.putObject("Tags");
        tags.forEach(tagged::put);
        return tagging(caller, "TagResources", body);
    }

    private JsonNode untag(String caller, List<String> arns, List<String> keys) {
        ObjectNode body = JSON.createObjectNode();
        arns.forEach(body.putArray("ResourceARNList")::add);
        keys.forEach(body.putArray("TagKeys")::add);
        Response response = tagging(caller, "UntagResources", body);
        assertEquals(200, response.statusCode(), response.asString());
        return JSON.readTree(response.asByteArray()).path("FailedResourcesMap");
    }

    private Response tagging(String caller, String action, ObjectNode body) {
        return given().port(baseUri.getPort())
                .header("Authorization", auth(caller, "tagging"))
                .header("X-Amz-Target", TARGET + action)
                .contentType("application/x-amz-json-1.1")
                .body(body.toString().getBytes(StandardCharsets.UTF_8))
                .post("/");
    }

    private String logGroup(String account) {
        String name = uniqueName(12);
        try (CloudWatchLogsClient logs = logs(account)) {
            logs.createLogGroup(r -> r.logGroupName(name));
        }
        registerDelete(() -> logs(account), owner -> owner.deleteLogGroup(r -> r.logGroupName(name)));
        return "arn:aws:logs:us-east-1:" + account + ":log-group:" + name;
    }

    private Map<String, String> logGroupTags(String account, String logGroupArn) {
        try (CloudWatchLogsClient logs = logs(account)) {
            return logs.listTagsForResource(r -> r.resourceArn(logGroupArn)).tags();
        }
    }

    private CloudWatchLogsClient logs(String account) {
        return AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1, baseUri);
    }

    private String queue() {
        String name = uniqueName(12);
        try (SqsClient sqs = sqs()) {
            String url = sqs.createQueue(r -> r.queueName(name)).queueUrl();
            registerDelete(this::sqs, owner -> owner.deleteQueue(r -> r.queueUrl(url)));
        }
        return "arn:aws:sqs:us-east-1:" + ACCOUNT + ":" + name;
    }

    /** A REST API of the account carrying {@code tags}, by its ARN, deleted after the test. */
    private String restApi(Map<String, String> tags) {
        try (ApiGatewayClient apigateway = AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, Region.US_EAST_1,
                baseUri)) {
            String id = apigateway.createRestApi(r -> r.name(uniqueName(8))
                    .tags(tags)).id();
            registerDelete(() -> AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri),
                    owner -> owner.deleteRestApi(r -> r.restApiId(id)));
            return "arn:aws:apigateway:us-east-1::/restapis/" + id;
        }
    }

    private SqsClient sqs() {
        return AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    private String bucket() {
        String name = uniqueName(12);
        try (S3Client s3 = s3()) {
            s3.createBucket(r -> r.bucket(name));
        }
        registerDelete(this::s3, owner -> owner.deleteBucket(r -> r.bucket(name)));
        return name;
    }

    /** The tags the tagging API lists for {@code arn}, read by the account's root. */
    private Map<String, String> listedTags(String arn) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("ResourceARNList").add(arn);
        Response response = tagging(ACCOUNT, "GetResources", body);
        assertEquals(200, response.statusCode(), response.asString());
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode mapping : JSON.readTree(response.asByteArray()).path("ResourceTagMappingList")) {
            for (JsonNode tag : mapping.path("Tags")) {
                tags.put(tag.path("Key").asString(), tag.path("Value").asString());
            }
        }
        return tags;
    }

    /** Puts a policy on the bucket {@code arn} names that denies {@code actions} on it to every principal. */
    private void denyInBucketPolicy(String arn, String... actions) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":%s,"Resource":"%s"}]}"""
                .formatted(JSON.valueToTree(List.of(actions)).toString(), arn);
        try (S3Client s3 = s3()) {
            s3.putBucketPolicy(r -> r.bucket(arn.substring("arn:aws:s3:::".length())).policy(policy));
        }
    }

    private S3Client s3() {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    private void registerEc2Delete(Consumer<Ec2Client> delete) {
        registerDelete(() -> AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri), delete);
    }

    /** One delete, run after the test on a client of its own, so a failed delete skips no other. */
    private <C extends SdkClient> void registerDelete(Supplier<C> client, Consumer<C> delete) {
        cleanup.register(() -> {
            try (C owner = client.get()) {
                delete.accept(owner);
            }
        });
    }

    private String glueJob() {
        String name = uniqueName(12);
        ObjectNode job = JSON.createObjectNode().put("Name", name)
                .put("Role", "arn:aws:iam::" + ACCOUNT + ":role/tagging-glue");
        job.putObject("Command").put("Name", "glueetl").put("ScriptLocation", "s3://tagging-scripts/job.py");
        Response created = glue("CreateJob", job);
        assertEquals(200, created.statusCode(), created.asString());
        cleanup.register(() -> glue("DeleteJob", JSON.createObjectNode().put("JobName", name)));
        return "arn:aws:glue:us-east-1:" + ACCOUNT + ":job/" + name;
    }

    private Response glue(String action, ObjectNode body) {
        return GlueRequests.call(action, ACCOUNT, "us-east-1", body.toString()).extract().response();
    }

    /** A user of {@code account} allowed the tagging API's own actions and {@code statements} beside them. */
    private String user(String account, String... statements) {
        return namedUser(account, uniqueName(8), statements);
    }

    private String namedUser(String account, String name, String... statements) {
        String[] all = new String[statements.length + 1];
        all[0] = TAGGING;
        System.arraycopy(statements, 0, all, 1, statements.length);
        return userWithPolicy(account, name, policy(all));
    }

    /** A user of {@code account} allowed {@code statements} and not the tagging API's own actions. */
    private String userWithout(String account, String... statements) {
        return userWithPolicy(account, uniqueName(8), policy(statements));
    }

    private String userWithPolicy(String account, String name, String document) {
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(account, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(account, "iam"), name, "tagging", document);
        return key;
    }

    /** A name no other test's resource or user has: {@code tagging-} and the first {@code length} of a UUID. */
    private static String uniqueName(int length) {
        return "tagging-" + UUID.randomUUID().toString().substring(0, length);
    }

    private static String statement(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private Response iam(String account, String action, Map<String, String> params) {
        return given().port(baseUri.getPort())
                .header("Authorization", auth(account, "iam"))
                .formParam("Action", action)
                .formParams(params)
                .post("/");
    }

    private Response org(String account, String action, Map<String, String> body) {
        ObjectNode request = JSON.createObjectNode();
        body.forEach(request::put);
        return OrganizationsRequests.request(account, action, request.toString()).port(baseUri.getPort()).post("/");
    }
}
