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
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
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
    void aCallerAllowedTheVpcsTagActionTagsIt() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT, statement("Allow", "ec2:CreateTags", vpc));

        assertTrue(tag(caller, List.of(vpc), Map.of("team", "a")).isEmpty());

        assertEquals(Map.of("team", "a"), listedTags(vpc));
    }

    /** The negative control: before this check, the same call tagged the VPC with an empty FailedResourcesMap. */
    @Test
    void aCallerAllowedOnlyTheTaggingApiIsRefusedForTheVpcAndItIsLeftAlone() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT);

        JsonNode failed = tag(caller, List.of(vpc), Map.of("team", "a"));

        assertAccessDenied(failed, vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(vpc));
    }

    @Test
    void anUntagByACallerAllowedOnlyTheTaggingApiIsRefusedAndTheTagStays() {
        String vpc = vpc(ACCOUNT);
        tag(ACCOUNT, List.of(vpc), Map.of("team", "a"));
        String caller = user(ACCOUNT);

        JsonNode failed = untag(caller, List.of(vpc), List.of("team"));

        assertAccessDenied(failed, vpc, "ec2:DeleteTags");
        assertEquals(Map.of("team", "a"), listedTags(vpc));
    }

    /** A call naming one allowed and one refused resource succeeds, writing the first and reporting the second. */
    @Test
    void aMixedCallWritesTheAllowedVpcAndReportsTheRefusedOne() {
        String allowed = vpc(ACCOUNT);
        String refused = vpc(ACCOUNT);
        String caller = user(ACCOUNT, statement("Allow", "ec2:CreateTags", allowed));

        JsonNode failed = tag(caller, List.of(allowed, refused), Map.of("team", "a"));

        assertEquals(List.of(refused), List.copyOf(failed.propertyNames()));
        assertAccessDenied(failed, refused, "ec2:CreateTags");
        assertEquals(Map.of("team", "a"), listedTags(allowed));
        assertEquals(Map.of(), listedTags(refused));
    }

    /** The owning action is checked with the tags the request writes as {@code aws:RequestTag/<key>}. */
    @Test
    void aGrantConditionedOnTheRequestsTagsRefusesAnotherValue() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""".formatted(vpc));

        assertAccessDenied(tag(caller, List.of(vpc), Map.of("team", "b")), vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(vpc));
        assertTrue(tag(caller, List.of(vpc), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(vpc));
    }

    /** The owning action is checked with the resource's own tags as {@code aws:ResourceTag/<key>}. */
    @Test
    void aDenyConditionedOnTheResourcesTagRefusesTheUntag() {
        String vpc = createVpc("10.209.0.0/16", Map.of("env", "prod", "team", "a"));
        String caller = user(ACCOUNT, statement("Allow", "ec2:DeleteTags", "*"), untagWhere("Deny", "env", "prod"));

        assertAccessDenied(untag(caller, List.of(vpc), List.of("team")), vpc, "ec2:DeleteTags");
        assertEquals(Map.of("env", "prod", "team", "a"), listedTags(vpc));
    }

    @Test
    void aDenyConditionedOnAStoredTagRefusesTheUntag() {
        String vpc = vpc(ACCOUNT);
        tag(ACCOUNT, List.of(vpc), Map.of("team", "a", "env", "prod"));
        String caller = user(ACCOUNT, statement("Allow", "ec2:DeleteTags", vpc), untagWhere("Deny", "env", "prod"));

        assertAccessDenied(untag(caller, List.of(vpc), List.of("team")), vpc, "ec2:DeleteTags");
        assertEquals(Map.of("team", "a", "env", "prod"), listedTags(vpc));
    }

    /**
     * A VPC EC2 holds has its own value of a tag for those conditions: another one the store keeps is not read, so a
     * grant on the store's value refuses the untag and one on the VPC's own value allows it.
     */
    @Test
    void aVpcEc2HoldsKeepsIgnoringAStaleTaggingStoreCopy() {
        String vpc = createVpc("10.211.0.0/16", Map.of("team", "red"));
        tag(ACCOUNT, List.of(vpc), Map.of("team", "stale"));
        String stale = user(ACCOUNT, untagWhere("Allow", "team", "stale"));
        String own = user(ACCOUNT, untagWhere("Allow", "team", "red"));

        assertAccessDenied(untag(stale, List.of(vpc), List.of("team")), vpc, "ec2:DeleteTags");
        assertTrue(untag(own, List.of(vpc), List.of("team")).isEmpty());
    }

    /**
     * A tag the tagging API writes on a VPC EC2 holds goes to the tagging store, as EC2 takes none from it: a Deny on
     * it refuses, as one on the VPC's own tag does. The store's tag grants nothing, the VPC's own does.
     */
    @Test
    void aDenyOnATagTheStoreHoldsForAVpcEc2HoldsRefusesTheUntag() {
        String vpc = createVpc("10.212.0.0/16", Map.of("team", "red"));
        tag(ACCOUNT, List.of(vpc), Map.of("env", "prod", "owner", "x"));
        String deniedOnCopy = user(ACCOUNT, statement("Allow", "ec2:DeleteTags", vpc),
                untagWhere("Deny", "env", "prod"));
        String deniedOnOwn = user(ACCOUNT, statement("Allow", "ec2:DeleteTags", vpc),
                untagWhere("Deny", "team", "red"));
        String grantOnCopy = user(ACCOUNT, untagWhere("Allow", "env", "prod"));
        String grantOnOwn = user(ACCOUNT, untagWhere("Allow", "team", "red"));

        for (String caller : List.of(deniedOnCopy, deniedOnOwn, grantOnCopy)) {
            assertAccessDenied(untag(caller, List.of(vpc), List.of("owner")), vpc, "ec2:DeleteTags");
        }
        assertEquals(Map.of("team", "red", "env", "prod", "owner", "x"), listedTags(vpc));
        assertTrue(untag(grantOnOwn, List.of(vpc), List.of("owner")).isEmpty());
        assertEquals(Map.of("team", "red", "env", "prod"), listedTags(vpc));
    }

    /**
     * EC2 keeps nothing for a VPC without tags, so it cannot say it holds one: a copy the store kept of a tag the VPC
     * itself has not grants nothing, and a Deny on it refuses still.
     */
    @Test
    void anUntaggedVpcsTaggingStoreCopyGrantsNothingAndADenyOnItRefuses() {
        String arn = createVpc("10.210.0.0/16", Map.of());
        tag(ACCOUNT, List.of(arn), Map.of("team", "a", "env", "dev"));
        String onCopy = user(ACCOUNT, untagWhere("Allow", "team", "a"));
        String denied = user(ACCOUNT, statement("Allow", "ec2:DeleteTags", "*"), untagWhere("Deny", "env", "dev"));

        assertAccessDenied(untag(onCopy, List.of(arn), List.of("env")), arn, "ec2:DeleteTags");
        assertAccessDenied(untag(denied, List.of(arn), List.of("team")), arn, "ec2:DeleteTags");
        assertEquals(Map.of("team", "a", "env", "dev"), listedTags(arn));
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team", "env")).isEmpty());
    }

    /** The keys a request writes are {@code aws:TagKeys}, so an allowlist of keys holds through the tagging API. */
    @Test
    void anAllowlistOfTagKeysIsHonoured() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                 "Condition":{"ForAllValues:StringEquals":{"aws:TagKeys":["team"]}}}""");

        assertAccessDenied(tag(caller, List.of(vpc), Map.of("owner", "x")), vpc, "ec2:CreateTags");
        assertTrue(tag(caller, List.of(vpc), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(vpc));
    }

    /**
     * A resource only the tagging store holds is checked too, a VPC EC2 does not have here, and a refused untag leaves
     * the store's copy alone.
     */
    @Test
    void aResourceOnlyTheTaggingStoreHoldsIsRefusedToACallerAllowedOnlyTheTaggingApiAndItsStoredTagsStay() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT);

        assertAccessDenied(tag(caller, List.of(vpc), Map.of("team", "a")), vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(vpc));

        tag(ACCOUNT, List.of(vpc), Map.of("team", "a"));
        assertAccessDenied(untag(caller, List.of(vpc), List.of("team")), vpc, "ec2:DeleteTags");
        assertEquals(Map.of("team", "a"), listedTags(vpc));
        untag(ACCOUNT, List.of(vpc), List.of("team"));
    }

    /** An explicit deny of the owning action in the caller's permissions boundary refuses the resource. */
    @Test
    void aPermissionsBoundaryDenyOfTheOwningActionRefusesTheResource() {
        String vpc = vpc(ACCOUNT);
        String name = uniqueName("tagging-boundary");
        String caller = namedUser(ACCOUNT, name, statement("Allow", "ec2:CreateTags", vpc));
        String iam = auth(ACCOUNT, "iam");
        String boundary = EnforcementFixtures.query(baseUri.getPort(), iam, "CreatePolicy", "PolicyName", name,
                        "PolicyDocument", policyOf(TAGGING + "," + statement("Deny", "ec2:CreateTags", "*")))
                .statusCode(200).extract().xmlPath().getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), iam, boundary));
        EnforcementFixtures.query(baseUri.getPort(), iam, "PutUserPermissionsBoundary", "UserName", name,
                "PermissionsBoundary", boundary).statusCode(200);
        cleanup.register(() -> EnforcementFixtures.query(baseUri.getPort(), iam, "DeleteUserPermissionsBoundary",
                "UserName", name));

        assertAccessDenied(tag(caller, List.of(vpc), Map.of("team", "a")), vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(vpc));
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
        String vpc = vpc(member);
        String caller = user(member, statement("Allow", "ec2:CreateTags", vpc));
        String policyId = org(management, "CreatePolicy", Map.of("Name", "deny-tag-vpc",
                "Type", "SERVICE_CONTROL_POLICY", "Description", "Deny tagging VPCs", "Content",
                policyOf(statement("Deny", "ec2:CreateTags", "*"))))
                .then().statusCode(200).extract().path("Policy.PolicySummary.Id");
        cleanup.register(() -> org(management, "DeletePolicy", Map.of("PolicyId", policyId)));
        org(management, "AttachPolicy", Map.of("PolicyId", policyId, "TargetId", member)).then().statusCode(200);
        cleanup.register(() -> org(management, "DetachPolicy", Map.of("PolicyId", policyId, "TargetId", member)));

        assertAccessDenied(tag(caller, List.of(vpc), Map.of("team", "a")), vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(member, vpc));
    }

    /**
     * A resource whose tagging action the table does not give is written on the tagging API's own permission alone: a
     * queue and a Glue job, whose tagging actions no example of the tagging API's pages gives a side, an Auto Scaling
     * group, of a namespace the table does not have, and an S3 object.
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

    /**
     * An ECS cluster's tagging actions are in the table's gap, as no example of the tagging API's pages gives them a
     * side, so a cluster is written on the tagging API's own permission alone.
     */
    @Test
    void anEcsClusterIsWrittenOnTheTaggingApisOwnPermission() {
        String cluster = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + uniqueName("tagging");
        String caller = user(ACCOUNT);

        assertTrue(tag(caller, List.of(cluster), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(cluster));
        assertTrue(untag(caller, List.of(cluster), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(cluster));
    }

    /** A caller without the tagging API's own permission is refused the whole call, as before. */
    @Test
    void aCallerWithoutTagTagResourcesIsRefusedTheWholeCall() {
        String vpc = vpc(ACCOUNT);
        String caller = userWithout(ACCOUNT, statement("Allow", "ec2:CreateTags", vpc));

        Response response = tagRequest(caller, List.of(vpc), Map.of("team", "a"));

        assertEquals(400, response.statusCode(), response.asString());
        assertThat(response.asString(), containsString("AccessDeniedException"));
        assertEquals(Map.of(), listedTags(vpc));
    }

    /**
     * "to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission". No page says so of an untag,
     * nor which of a bucket's tagging actions a write needs, so a caller allowed the tagging API's own actions alone
     * untags it.
     */
    @Test
    void aBucketIsTaggedByACallerAllowedToReadItsTagsAlone() {
        String arn = "arn:aws:s3:::" + bucket();
        String caller = user(ACCOUNT);
        String reader = user(ACCOUNT, statement("Allow", "s3:GetBucketTagging", arn));

        assertAccessDenied(tag(caller, List.of(arn), Map.of("team", "a")), arn, "s3:GetBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
        assertTrue(tag(reader, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));
        assertTrue(untag(caller, List.of(arn), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(arn));
        assertTrue(tag(ACCOUNT, List.of(arn), Map.of("team", "b")).isEmpty());
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(arn));
    }

    /**
     * The bucket's own policy decides the read beside the caller's, as it does for a request reading the tags, and its
     * Deny refuses the account's root too.
     */
    @Test
    void aBucketsPolicyDecidesTheReadOfItsTagsToo() {
        String bucket = bucket();
        String arn = "arn:aws:s3:::" + bucket;
        String granted = uniqueName("tagging");
        String caller = namedUser(ACCOUNT, granted);
        String reader = user(ACCOUNT, statement("Allow", "s3:GetBucketTagging", arn));
        String principal = "{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":user/" + granted + "\"}";

        bucketPolicy(bucket, "Allow", principal);
        assertTrue(tag(caller, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));

        bucketPolicy(bucket, "Deny", "\"*\"");
        for (String denied : List.of(caller, reader, ACCOUNT)) {
            assertAccessDenied(tag(denied, List.of(arn), Map.of("team", "b")), arn, "s3:GetBucketTagging");
        }
        assertEquals(Map.of("team", "a"), listedTags(arn));
    }

    /**
     * "to tag a Amazon CloudWatch alarm resource, you need permission to call both TagResources and TagResource in the
     * CloudWatch API", with the tags of the request as CloudWatch's own request has them. The page says nothing of an
     * untag.
     */
    @Test
    void anAlarmIsTaggedByACallerAllowedCloudWatchsTagResourceAlone() {
        String alarm = "arn:aws:cloudwatch:us-east-1:" + ACCOUNT + ":alarm:" + uniqueName("tagging");
        String caller = user(ACCOUNT);
        String tagger = user(ACCOUNT, """
                {"Effect":"Allow","Action":"cloudwatch:TagResource","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""".formatted(alarm));

        assertAccessDenied(tag(caller, List.of(alarm), Map.of("team", "a")), alarm, "cloudwatch:TagResource");
        assertAccessDenied(tag(tagger, List.of(alarm), Map.of("team", "b")), alarm, "cloudwatch:TagResource");
        assertEquals(Map.of(), listedTags(alarm));
        assertTrue(tag(tagger, List.of(alarm), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(alarm));
        assertTrue(untag(caller, List.of(alarm), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(alarm));
    }

    /** "to untag AWS Glue Connection, you must also have the glue:GetConnection permission", which no tag needs. */
    @Test
    void aGlueConnectionIsUntaggedByACallerAllowedToReadItAlone() {
        String connection = "arn:aws:glue:us-east-1:" + ACCOUNT + ":connection/" + uniqueName("tagging");
        String caller = user(ACCOUNT);
        String reader = user(ACCOUNT, statement("Allow", "glue:GetConnection", connection));

        assertTrue(tag(caller, List.of(connection), Map.of("team", "a")).isEmpty());
        assertAccessDenied(untag(caller, List.of(connection), List.of("team")), connection, "glue:GetConnection");
        assertEquals(Map.of("team", "a"), listedTags(connection));
        assertTrue(untag(reader, List.of(connection), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(connection));
    }

    /** A log group is written so, whose tagging actions no page of the tagging API gives a side. */
    @Test
    void aLogGroupIsWrittenOnTheTaggingApisOwnPermission() {
        String logGroup = logGroup(ACCOUNT);
        String caller = user(ACCOUNT);

        assertTrue(tag(caller, List.of(logGroup), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), logGroupTags(ACCOUNT, logGroup));
        assertTrue(untag(caller, List.of(logGroup), List.of("team")).isEmpty());
        assertEquals(Map.of(), logGroupTags(ACCOUNT, logGroup));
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
        String anyTagging = user(ACCOUNT, statement("Allow", "ec2:CreateTags", "*"));

        assertAccessDenied(tag(launchOnly, List.of(instance), Map.of("team", "a")), instance, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(instance));
        assertTrue(tag(anyTagging, List.of(instance), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(instance));
        untag(ACCOUNT, List.of(instance), List.of("team"));
    }

    /**
     * The Service Reference marks none of API Gateway's actions as only tagging, so its resources are not in the table,
     * and a REST API and an HTTP API are written on the tagging API's own permission alone.
     */
    @Test
    void anApiGatewayResourceIsWrittenOnTheTaggingApisOwnPermission() {
        List<String> apis = List.of(restApi(Map.of("env", "prod")),
                "arn:aws:apigateway:us-east-1::/apis/" + UUID.randomUUID().toString().substring(0, 10));
        String caller = user(ACCOUNT);

        assertTrue(tag(caller, apis, Map.of("team", "a")).isEmpty());
        for (String api : apis) {
            assertEquals("a", listedTags(api).get("team"), api);
        }
        assertTrue(untag(caller, apis, List.of("team")).isEmpty());
        for (String api : apis) {
            assertEquals(null, listedTags(api).get("team"), api);
        }
    }

    /** The same answers over rpc-v2-cbor, whose requests reach the same handler. */
    @Test
    void theSameAnswersHoldOverRpcV2Cbor() throws Exception {
        String allowed = vpc(ACCOUNT);
        String refused = vpc(ACCOUNT);
        String caller = user(ACCOUNT, statement("Allow", "ec2:CreateTags", allowed));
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
        assertEquals(List.of(refused), List.copyOf(failed.propertyNames()));
        assertAccessDenied(failed, refused, "ec2:CreateTags");
        assertEquals(Map.of("team", "a"), listedTags(allowed));
        assertEquals(Map.of(), listedTags(refused));
    }

    private static void assertAccessDenied(JsonNode failed, String arn, String action) {
        JsonNode entry = failed.path(arn);
        assertEquals("AccessDeniedException", entry.path("ErrorCode").asString(), failed.toString());
        assertEquals(403, entry.path("StatusCode").asInt(), failed.toString());
        assertThat(entry.path("ErrorMessage").asString(), containsString("is not authorized to perform: " + action));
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
        String name = uniqueName("tagging");
        try (CloudWatchLogsClient logs = logs(account)) {
            logs.createLogGroup(r -> r.logGroupName(name));
        }
        registerDelete(() -> logs(account), owner -> owner.deleteLogGroup(r -> r.logGroupName(name)));
        return "arn:aws:logs:us-east-1:" + account + ":log-group:" + name;
    }

    /** A VPC of {@code account} EC2 does not hold, so that the tagging store alone keeps its tags, by its ARN. */
    private static String vpc(String account) {
        return "arn:aws:ec2:us-east-1:" + account + ":vpc/vpc-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 17);
    }

    /** A VPC of the account EC2 holds, carrying {@code tags}, by its ARN, deleted after the test. */
    private String createVpc(String cidr, Map<String, String> tags) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            String vpc = ec2.createVpc(r -> r.cidrBlock(cidr)).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(vpc)));
            if (!tags.isEmpty()) {
                ec2.createTags(r -> r.resources(vpc).tags(tags.entrySet().stream()
                        .map(tag -> Tag.builder().key(tag.getKey()).value(tag.getValue()).build()).toList()));
            }
            return "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/" + vpc;
        }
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
        String name = uniqueName("tagging");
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
            String id = apigateway.createRestApi(r -> r.name(uniqueName("tagging"))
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
        String name = uniqueName("tagging");
        try (S3Client s3 = s3()) {
            s3.createBucket(r -> r.bucket(name));
        }
        registerDelete(this::s3, owner -> owner.deleteBucket(r -> r.bucket(name)));
        return name;
    }

    /** Gives {@code bucket} a policy of {@code effect} on the read of its tags for {@code principal}. */
    private void bucketPolicy(String bucket, String effect, String principal) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":%s,
                 "Action":"s3:GetBucketTagging","Resource":"arn:aws:s3:::%s"}]}""".formatted(effect, principal, bucket);
        try (S3Client s3 = s3()) {
            s3.putBucketPolicy(r -> r.bucket(bucket).policy(policy));
        }
    }

    /** The tags the tagging API lists for {@code arn}, read by the account's root. */
    private Map<String, String> listedTags(String arn) {
        return listedTags(ACCOUNT, arn);
    }

    /** The tags the tagging API lists for {@code arn}, read by the root of {@code account}. */
    private Map<String, String> listedTags(String account, String arn) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("ResourceARNList").add(arn);
        Response response = tagging(account, "GetResources", body);
        assertEquals(200, response.statusCode(), response.asString());
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode mapping : JSON.readTree(response.asByteArray()).path("ResourceTagMappingList")) {
            for (JsonNode tag : mapping.path("Tags")) {
                tags.put(tag.path("Key").asString(), tag.path("Value").asString());
            }
        }
        return tags;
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
        String name = uniqueName("tagging");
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
        return namedUser(account, uniqueName("tagging"), statements);
    }

    private String namedUser(String account, String name, String... statements) {
        String[] all = new String[statements.length + 1];
        all[0] = TAGGING;
        System.arraycopy(statements, 0, all, 1, statements.length);
        return userWithPolicy(account, name, policyOf(String.join(",", all)));
    }

    /** A user of {@code account} allowed {@code statements} and not the tagging API's own actions. */
    private String userWithout(String account, String... statements) {
        return userWithPolicy(account, uniqueName("tagging"), policyOf(String.join(",", statements)));
    }

    private String userWithPolicy(String account, String name, String document) {
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(account, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(account, "iam"), name, "tagging", document);
        return key;
    }

    /** A statement of {@code effect} on {@code ec2:DeleteTags} for what is tagged {@code key} with {@code value}. */
    private static String untagWhere(String effect, String key, String value) {
        return """
                {"Effect":"%s","Action":"ec2:DeleteTags","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/%s":"%s"}}}""".formatted(effect, key, value);
    }

    private Response org(String account, String action, Map<String, String> body) {
        ObjectNode request = JSON.createObjectNode();
        body.forEach(request::put);
        return OrganizationsRequests.request(account, action, request.toString()).port(baseUri.getPort()).post("/");
    }
}
