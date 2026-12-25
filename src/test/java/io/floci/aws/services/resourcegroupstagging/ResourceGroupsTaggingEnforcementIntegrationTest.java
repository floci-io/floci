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
import software.amazon.awssdk.services.ecs.EcsClient;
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
    void aCallerAllowedTheClustersTagActionTagsIt() {
        String cluster = cluster(ACCOUNT);
        String caller = user(ACCOUNT, statement("ecs:TagResource", cluster));

        assertTrue(tag(caller, List.of(cluster), Map.of("team", "a")).isEmpty());

        assertEquals(Map.of("team", "a"), listedTags(cluster));
    }

    /** The negative control: before this check, the same call tagged the group with an empty FailedResourcesMap. */
    @Test
    void aCallerAllowedOnlyTheTaggingApiIsRefusedForTheClusterAndItIsLeftAlone() {
        String cluster = cluster(ACCOUNT);
        String caller = user(ACCOUNT);

        JsonNode failed = tag(caller, List.of(cluster), Map.of("team", "a"));

        assertAccessDenied(failed, cluster, "ecs:TagResource");
        assertEquals(Map.of(), listedTags(cluster));
    }

    @Test
    void anUntagByACallerAllowedOnlyTheTaggingApiIsRefusedAndTheTagStays() {
        String cluster = cluster(ACCOUNT);
        tag(ACCOUNT, List.of(cluster), Map.of("team", "a"));
        String caller = user(ACCOUNT);

        JsonNode failed = untag(caller, List.of(cluster), List.of("team"));

        assertAccessDenied(failed, cluster, "ecs:UntagResource");
        assertEquals(Map.of("team", "a"), listedTags(cluster));
    }

    /** A call naming one allowed and one refused resource succeeds, writing the first and reporting the second. */
    @Test
    void aMixedCallWritesTheAllowedClusterAndReportsTheRefusedOne() {
        String allowed = cluster(ACCOUNT);
        String refused = cluster(ACCOUNT);
        String caller = user(ACCOUNT, statement("ecs:TagResource", allowed));

        JsonNode failed = tag(caller, List.of(allowed, refused), Map.of("team", "a"));

        assertEquals(List.of(refused), fieldNames(failed));
        assertAccessDenied(failed, refused, "ecs:TagResource");
        assertEquals(Map.of("team", "a"), listedTags(allowed));
        assertEquals(Map.of(), listedTags(refused));
    }

    /** The owning action is checked with the tags the request writes as {@code aws:RequestTag/<key>}. */
    @Test
    void aGrantConditionedOnTheRequestsTagsRefusesAnotherValue() {
        String cluster = cluster(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ecs:TagResource","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""".formatted(cluster));

        assertAccessDenied(tag(caller, List.of(cluster), Map.of("team", "b")), cluster, "ecs:TagResource");
        assertEquals(Map.of(), listedTags(cluster));
        assertTrue(tag(caller, List.of(cluster), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(cluster));
    }

    /** The owning action is checked with the resource's own tags as {@code aws:ResourceTag/<key>}. */
    @Test
    void aDenyConditionedOnTheResourcesTagRefusesTheUntag() {
        String vpc;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.209.0.0/16")).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(vpc)));
            ec2.createTags(r -> r.resources(vpc).tags(t -> t.key("env").value("prod"), t -> t.key("team").value("a")));
        }
        String arn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/" + vpc;
        String caller = user(ACCOUNT, statement("ec2:DeleteTags", "*"), """
                {"Effect":"Deny","Action":"ec2:DeleteTags","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertAccessDenied(untag(caller, List.of(arn), List.of("team")), arn, "ec2:DeleteTags");
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            assertEquals(2, ec2.describeTags(r -> r.filters(f -> f.name("resource-id").values(vpc))).tags().size());
        }
    }

    /**
     * A tag only the tagging store holds, on a cluster ECS has no record of, is the resource's tag for the condition on
     * the owning action: a grant on the tag lets the untag through, and one on another value refuses it.
     */
    @Test
    void aGrantConditionedOnAStoredTagLetsTheUntagThrough() {
        String cluster = cluster(ACCOUNT);
        tag(ACCOUNT, List.of(cluster), Map.of("team", "a", "env", "dev"));
        String otherValue = user(ACCOUNT, untagGrantOnTeam(cluster, "b"));
        String sameValue = user(ACCOUNT, untagGrantOnTeam(cluster, "a"));

        assertAccessDenied(untag(otherValue, List.of(cluster), List.of("env")), cluster, "ecs:UntagResource");
        assertEquals(Map.of("team", "a", "env", "dev"), listedTags(cluster));
        assertTrue(untag(sameValue, List.of(cluster), List.of("env")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(cluster));
    }

    @Test
    void aDenyConditionedOnAStoredTagRefusesTheUntag() {
        String cluster = cluster(ACCOUNT);
        tag(ACCOUNT, List.of(cluster), Map.of("team", "a", "env", "prod"));
        String caller = user(ACCOUNT, statement("ecs:UntagResource", cluster), """
                {"Effect":"Deny","Action":"ecs:UntagResource","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertAccessDenied(untag(caller, List.of(cluster), List.of("team")), cluster, "ecs:UntagResource");
        assertEquals(Map.of("team", "a", "env", "prod"), listedTags(cluster));
    }

    /**
     * A cluster ECS holds has its own value of a tag for those conditions: one the store kept from before the cluster
     * existed is not read, so a grant on the stale value refuses the untag and one on the cluster's own value allows
     * it.
     */
    @Test
    void aClusterEcsHoldsKeepsIgnoringAStaleTaggingStoreCopy() {
        String name = uniqueName(12);
        String cluster = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + name;
        tag(ACCOUNT, List.of(cluster), Map.of("team", "stale"));
        try (EcsClient ecs = ecs()) {
            ecs.createCluster(r -> r.clusterName(name).tags(t -> t.key("team").value("red")));
        }
        registerDelete(this::ecs, owner -> owner.deleteCluster(r -> r.cluster(name)));
        String stale = user(ACCOUNT, untagGrantOnTeam(cluster, "stale"));
        String own = user(ACCOUNT, untagGrantOnTeam(cluster, "red"));

        assertAccessDenied(untag(stale, List.of(cluster), List.of("team")), cluster, "ecs:UntagResource");
        assertTrue(untag(own, List.of(cluster), List.of("team")).isEmpty());
    }

    /**
     * A tag the tagging API writes on a cluster ECS holds goes to the tagging store, as ECS takes none from it: a Deny
     * on it refuses, as one on the cluster's own tag does. The store's tag grants nothing, the cluster's own does.
     */
    @Test
    void aDenyOnATagTheStoreHoldsForAClusterEcsHoldsRefusesTheUntag() {
        String name = uniqueName(12);
        String cluster = "arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + name;
        try (EcsClient ecs = ecs()) {
            ecs.createCluster(r -> r.clusterName(name).tags(t -> t.key("team").value("red")));
        }
        registerDelete(this::ecs, owner -> owner.deleteCluster(r -> r.cluster(name)));
        tag(ACCOUNT, List.of(cluster), Map.of("env", "prod", "owner", "x"));
        String deniedOnCopy = user(ACCOUNT, statement("ecs:UntagResource", cluster),
                untagWhere("Deny", "ecs:UntagResource", "env", "prod"));
        String deniedOnOwn = user(ACCOUNT, statement("ecs:UntagResource", cluster),
                untagWhere("Deny", "ecs:UntagResource", "team", "red"));
        String grantOnCopy = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "env", "prod"));
        String grantOnOwn = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "team", "red"));

        for (String caller : List.of(deniedOnCopy, deniedOnOwn, grantOnCopy)) {
            assertAccessDenied(untag(caller, List.of(cluster), List.of("owner")), cluster, "ecs:UntagResource");
        }
        assertEquals(Map.of("team", "red", "env", "prod", "owner", "x"), listedTags(cluster));
        assertTrue(untag(grantOnOwn, List.of(cluster), List.of("owner")).isEmpty());
        assertEquals(Map.of("team", "red", "env", "prod"), listedTags(cluster));
    }

    /**
     * EC2 keeps nothing for a VPC without tags, so it cannot say it holds one: a copy the store kept of a tag the VPC
     * itself has not grants nothing, and a Deny on it refuses still.
     */
    @Test
    void anUntaggedVpcsTaggingStoreCopyGrantsNothingAndADenyOnItRefuses() {
        String vpc;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.210.0.0/16")).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(vpc)));
        }
        String arn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/" + vpc;
        tag(ACCOUNT, List.of(arn), Map.of("team", "a", "env", "dev"));
        String onCopy = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ec2:DeleteTags","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"a"}}}""");
        String denied = user(ACCOUNT, statement("ec2:DeleteTags", "*"), """
                {"Effect":"Deny","Action":"ec2:DeleteTags","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"dev"}}}""");

        assertAccessDenied(untag(onCopy, List.of(arn), List.of("env")), arn, "ec2:DeleteTags");
        assertAccessDenied(untag(denied, List.of(arn), List.of("team")), arn, "ec2:DeleteTags");
        assertEquals(Map.of("team", "a", "env", "dev"), listedTags(arn));
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team", "env")).isEmpty());
    }

    /** The keys a request writes are {@code aws:TagKeys}, so an allowlist of keys holds through the tagging API. */
    @Test
    void anAllowlistOfTagKeysIsHonoured() {
        String cluster = cluster(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ecs:TagResource","Resource":"*",
                 "Condition":{"ForAllValues:StringEquals":{"aws:TagKeys":["team"]}}}""");

        assertAccessDenied(tag(caller, List.of(cluster), Map.of("owner", "x")), cluster, "ecs:TagResource");
        assertTrue(tag(caller, List.of(cluster), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(cluster));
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
        String cluster = cluster(ACCOUNT);
        String name = "tagging-boundary-" + UUID.randomUUID().toString().substring(0, 8);
        String caller = namedUser(ACCOUNT, name, statement("ecs:TagResource", cluster));
        String boundary = iam(ACCOUNT, "CreatePolicy", Map.of("PolicyName", name, "PolicyDocument", policy(TAGGING,
                "{\"Effect\":\"Deny\",\"Action\":\"ecs:Tag*\",\"Resource\":\"*\"}")))
                .then().statusCode(200).extract().xmlPath().getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam(ACCOUNT, "DeletePolicy", Map.of("PolicyArn", boundary)));
        iam(ACCOUNT, "PutUserPermissionsBoundary", Map.of("UserName", name, "PermissionsBoundary", boundary))
                .then().statusCode(200);
        cleanup.register(() -> iam(ACCOUNT, "DeleteUserPermissionsBoundary", Map.of("UserName", name)));

        assertAccessDenied(tag(caller, List.of(cluster), Map.of("team", "a")), cluster, "ecs:TagResource");
        assertEquals(Map.of(), listedTags(cluster));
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
        String cluster = cluster(member);
        String caller = user(member, statement("ecs:TagResource", cluster));
        String policyId = org(management, "CreatePolicy", Map.of("Name", "deny-tag-cluster",
                "Type", "SERVICE_CONTROL_POLICY", "Description", "Deny tagging clusters", "Content",
                policy("{\"Effect\":\"Deny\",\"Action\":\"ecs:Tag*\",\"Resource\":\"*\"}")))
                .then().statusCode(200).extract().path("Policy.PolicySummary.Id");
        cleanup.register(() -> org(management, "DeletePolicy", Map.of("PolicyId", policyId)));
        org(management, "AttachPolicy", Map.of("PolicyId", policyId, "TargetId", member)).then().statusCode(200);
        cleanup.register(() -> org(management, "DetachPolicy", Map.of("PolicyId", policyId, "TargetId", member)));

        assertAccessDenied(tag(caller, List.of(cluster), Map.of("team", "a")), cluster, "ecs:TagResource");
        assertEquals(Map.of(), listedTags(member, cluster));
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
        String cluster = cluster(ACCOUNT);
        String caller = userWithout(ACCOUNT, statement("ecs:TagResource", cluster));

        Response response = tagRequest(caller, List.of(cluster), Map.of("team", "a"));

        assertEquals(400, response.statusCode(), response.asString());
        assertThat(response.asString(), containsString("AccessDeniedException"));
        assertEquals(Map.of(), listedTags(cluster));
    }

    /**
     * A bucket's tagging actions are in the table's gap, whose sides the vendored sources do not give, so a caller
     * allowed the tagging API's own actions alone tags and untags it, as the root does.
     */
    @Test
    void aBucketIsWrittenOnTheTaggingApisOwnPermission() {
        String arn = "arn:aws:s3:::" + bucket();
        String caller = user(ACCOUNT);

        assertTrue(tag(caller, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));
        assertTrue(untag(caller, List.of(arn), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(arn));
        assertTrue(tag(ACCOUNT, List.of(arn), Map.of("team", "b")).isEmpty());
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(arn));
    }

    /** The same holds for a log group, whose tagging actions' sides the vendored sources do not give either. */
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
        String anyTagging = user(ACCOUNT, statement("ec2:CreateTags", "*"));

        assertAccessDenied(tag(launchOnly, List.of(instance), Map.of("team", "a")), instance, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(instance));
        assertTrue(tag(anyTagging, List.of(instance), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(instance));
        untag(ACCOUNT, List.of(instance), List.of("team"));
    }

    /**
     * API Gateway's resources are in the table's gap: its models name no tagging operation, so a REST API and an HTTP
     * API are written on the tagging API's own permission alone.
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
        String allowed = cluster(ACCOUNT);
        String refused = cluster(ACCOUNT);
        String caller = user(ACCOUNT, statement("ecs:TagResource", allowed));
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
        assertAccessDenied(failed, refused, "ecs:TagResource");
        assertEquals(Map.of("team", "a"), listedTags(allowed));
        assertEquals(Map.of(), listedTags(refused));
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

    /** A cluster of {@code account} the tagging store alone holds, by its ARN. */
    private String cluster(String account) {
        return "arn:aws:ecs:us-east-1:" + account + ":cluster/" + uniqueName(12);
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

    private EcsClient ecs() {
        return AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri);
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

    /** A grant of {@code ecs:UntagResource} on {@code cluster} while it is tagged {@code team} with {@code value}. */
    private static String untagGrantOnTeam(String cluster, String value) {
        return """
                {"Effect":"Allow","Action":"ecs:UntagResource","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"%s"}}}""".formatted(cluster, value);
    }

    /** A statement of {@code effect} on {@code action} for what is tagged {@code key} with {@code value}. */
    private static String untagWhere(String effect, String action, String key, String value) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/%s":"%s"}}}""".formatted(effect, action, key, value);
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
