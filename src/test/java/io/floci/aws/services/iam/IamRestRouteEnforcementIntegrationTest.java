package io.floci.aws.services.iam;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.EksException;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * REST requests whose route mapped to no IAM action were let through under enforcement
 * unchecked. These routes are mapped now, and a caller needs the action AWS checks for them.
 * A request signed under a name that is no IAM namespace (the IoT data plane's {@code iotdata})
 * is checked under the namespace AWS authorizes it under.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamRestRouteEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ACCOUNT = "000000000000";
    /** The management account of an organization of this class's own, which no other test uses. */
    private static final String MANAGEMENT = "731000000154";
    /** Another account, owning the sinks and shares this class's own account reaches across accounts. */
    private static final String PEER = "731000000162";
    /** The XML namespace of CloudFront's 2020-05-31 control plane requests. */
    private static final String CLOUDFRONT_XMLNS = "http://cloudfront.amazonaws.com/doc/2020-05-31/";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Each user's access key ID, by user name. */
    private final Map<String, String> keys = new HashMap<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void apiGatewayManagementRoutesBeyondRestApisAreCheckedByMethod() {
        String user = user("route-apigateway");
        String plan = "{\"name\":\"route-plan-" + suffix() + "\"}";

        policy(user, allow("apigateway:GET", "*"));
        refused(as(user, "apigateway").body(plan).post("/usageplans").then(), "apigateway:POST");
        as(user, "apigateway").get("/usageplans").then().statusCode(200);

        policy(user, allow("apigateway:POST", "*"));
        String id = as(user, "apigateway").body(plan).post("/usageplans").then().statusCode(201).extract().path("id");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway")).delete("/usageplans/" + id));
    }

    @Test
    void getLayerVersionByArnIsCheckedAsGetLayerVersion() {
        String user = user("route-layer");
        String arn = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":layer:route-layer-" + suffix() + ":1";

        policy(user, allow("lambda:ListLayers", "*"));
        refused(as(user, "lambda").queryParam("find", "LayerVersion").queryParam("Arn", arn)
                .get("/2018-10-31/layers").then(), "lambda:GetLayerVersion");
        policy(user, allow("lambda:GetLayerVersion", "*"));
        // Allowed, the request reaches Lambda, which has no such layer.
        as(user, "lambda").queryParam("find", "LayerVersion").queryParam("Arn", arn)
                .get("/2018-10-31/layers").then().statusCode(404);
    }

    @Test
    void cloudFrontKeyValueStoreDataPlaneRoutesAreCheckedByOperation() {
        String user = user("route-kvs");
        String arn = "arn:aws:cloudfront::" + ACCOUNT + ":key-value-store/" + UUID.randomUUID();
        String path = "/key-value-stores/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);

        policy(user, allow("cloudfront-keyvaluestore:ListKeys", "*"));
        refused(as(user, "cloudfront-keyvaluestore").urlEncodingEnabled(false).get(path).then(),
                "cloudfront-keyvaluestore:DescribeKeyValueStore");
        refused(as(user, "cloudfront-keyvaluestore").urlEncodingEnabled(false).header("If-Match", "etag")
                .body("{\"Value\":\"v\"}").put(path + "/keys/k").then(), "cloudfront-keyvaluestore:PutKey");

        policy(user, allow("cloudfront-keyvaluestore:DescribeKeyValueStore", arn));
        // Allowed on that store, the request reaches the data plane, which has no such store.
        as(user, "cloudfront-keyvaluestore").urlEncodingEnabled(false).get(path).then().statusCode(404);
    }
    @Test
    void cloudFrontKeyValueStoreControlPlaneIsCheckedAgainstTheStoresReturnedArn() {
        String user = user("route-kvs-control");
        KeyValueStoreFixture created = keyValueStore();
        String name = created.name();
        String arn = created.arn();
        String etag = created.etag();

        policy(user, allow("cloudfront:*", "*") + "," +
                "{\"Effect\":\"Deny\",\"Action\":\"cloudfront:DeleteKeyValueStore\",\"Resource\":\"" + arn + "\"}");
        refused(as(user, "cloudfront").header("If-Match", etag).delete("/2020-05-31/key-value-store/" + name).then(),
                "cloudfront:DeleteKeyValueStore");
        as(user, "cloudfront").get("/2020-05-31/key-value-store/" + name).then().statusCode(200);

        policy(user, allow("cloudfront:DescribeKeyValueStore", "arn:aws:cloudfront::" + ACCOUNT
                + ":key-value-store/not-this-one"));
        refused(as(user, "cloudfront").get("/2020-05-31/key-value-store/" + name).then(),
                "cloudfront:DescribeKeyValueStore");
        policy(user, allow("cloudfront:DescribeKeyValueStore", arn));
        as(user, "cloudfront").get("/2020-05-31/key-value-store/" + name).then().statusCode(200);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags CloudFront holds on the key value store a request names, so
     * an allow on one team's tag lets the caller describe that team's store and not another's.
     */
    @Test
    void aCloudFrontResourceTagConditionReadsTheTagsOfTheKeyValueStore() {
        String user = user("route-kvs-tags");
        KeyValueStoreFixture tagged = keyValueStore();
        KeyValueStoreFixture other = keyValueStore();
        tagCloudFront(tagged.arn(), "data");
        tagCloudFront(other.arn(), "web");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"cloudfront:DescribeKeyValueStore\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "cloudfront").get("/2020-05-31/key-value-store/" + tagged.name()).then().statusCode(200);
        refused(as(user, "cloudfront").get("/2020-05-31/key-value-store/" + other.name()).then(),
                "cloudfront:DescribeKeyValueStore");
    }

    /** A CloudFront key value store an administrator created, by its name, ARN and control plane ETag. */
    private record KeyValueStoreFixture(String name, String arn, String etag) {}

    /** A key value store an administrator creates, deleted after the test. */
    private KeyValueStoreFixture keyValueStore() {
        String name = "kvs-" + suffix();
        Response created = given().header("Authorization", auth(ADMIN, "cloudfront"))
                .contentType("application/xml")
                .body("<CreateKeyValueStoreRequest xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Name>" + name
                        + "</Name></CreateKeyValueStoreRequest>")
                .post("/2020-05-31/key-value-store");
        created.then().statusCode(201);
        String etag = created.header("ETag");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "cloudfront")).header("If-Match", etag)
                .delete("/2020-05-31/key-value-store/" + name).then().statusCode(204));
        return new KeyValueStoreFixture(name, XmlParser.extractFirst(created.asString(), "ARN", null), etag);
    }

    /** Tags the CloudFront resource {@code arn} with the team, as an administrator. */
    private static void tagCloudFront(String arn, String team) {
        given().header("Authorization", auth(ADMIN, "cloudfront")).contentType("application/xml")
                .queryParam("Operation", "Tag").queryParam("Resource", arn)
                .body("<Tags xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Items><Tag><Key>team</Key><Value>" + team
                        + "</Value></Tag></Items></Tags>")
                .post("/2020-05-31/tagging").then().statusCode(204);
    }

    @Test
    void aScheduleRequestSignedForAnotherServiceIsStillCheckedAsScheduler() {
        // Checked by the route it reached, not by the credential scope it was signed with: an S3
        // grant does not let the request through as an S3 request.
        String user = user("route-scheduler-scope");
        policy(user, allow("s3:*", "*"));
        refused(as(user, "s3").get("/schedules/route-schedule-" + suffix()).then(), "scheduler:GetSchedule");
    }

    @Test
    void aRefusedScheduleRequestIsWrittenAsSchedulerWritesItsErrors() {
        String user = user("route-scheduler-body");
        policy(user, allow("s3:*", "*"));
        as(user, "scheduler").get("/schedules/route-schedule-" + suffix()).then().statusCode(403)
                .header("x-amzn-ErrorType", startsWith("AccessDeniedException:"))
                .body("$", hasKey("Context")).body("Context", nullValue())
                .body("$", not(hasKey("__type")))
                .body("Message", containsString("scheduler:GetSchedule"));
        as(user, "scheduler").urlEncodingEnabled(false)
                .get("/tags/" + encoded(scheduleGroup("route-group-" + suffix()))).then().statusCode(403)
                .header("x-amzn-ErrorType", startsWith("AccessDeniedException:"))
                .body("$", hasKey("Context")).body("Context", nullValue())
                .body("$", not(hasKey("__type")))
                .body("Message", containsString("scheduler:ListTagsForResource"));
    }

    @Test
    void schedulerTaggingIsCheckedOnTheGroupItsModeledRouteNamesAndServedOnNoOtherRoute() {
        // Scheduler tags the group whose ARN its modeled /tags/{ResourceArn} carries, which the generated request
        // resources read, so a Deny on that group holds against an Allow on every resource. The shared controller's
        // bare POST /tags is no route of Scheduler's model, as AWS gives it none: let through, it is refused as an
        // ARN that path does not serve, and tags nothing.
        String user = user("route-scheduler-tags");
        String group = scheduleGroup("route-group-" + suffix());
        String tagsPath = "/tags/" + encoded(group);
        String tags = "{\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}";

        policy(user, allow("scheduler:ListTagsForResource", "*"));
        refused(as(user, "scheduler").urlEncodingEnabled(false).body(tags).post(tagsPath).then(),
                "scheduler:TagResource");
        policy(user, allow("scheduler:TagResource", group));
        // Allowed on that group, the request reaches Scheduler, which has no such group.
        as(user, "scheduler").urlEncodingEnabled(false).body(tags).post(tagsPath).then().statusCode(not(403));
        policy(user, allow("scheduler:TagResource", "*") + "," + deny("scheduler:TagResource", group));
        refused(as(user, "scheduler").urlEncodingEnabled(false).body(tags).post(tagsPath).then(),
                "scheduler:TagResource");
        as(user, "scheduler").body(tagBody(group)).post("/tags").then().statusCode(400)
                .body(containsString("Invalid resource ARN"));
    }

    /** A resource-tag condition reads the tags Scheduler holds on the schedule group a request names. */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheScheduleGroup() {
        String tagged = "route-tagged-" + suffix();
        String untagged = "route-untagged-" + suffix();
        for (String[] group : new String[][] {{tagged, "{\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}"},
                {untagged, "{}"}}) {
            given().header("Authorization", auth(ADMIN, "scheduler")).contentType("application/json").body(group[1])
                    .post("/schedule-groups/" + group[0]).then().statusCode(200);
            cleanup.register(() -> given().header("Authorization", auth(ADMIN, "scheduler"))
                    .delete("/schedule-groups/" + group[0]).then().statusCode(200));
        }
        String user = user("route-scheduler-tag-condition");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"scheduler:GetScheduleGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "scheduler").get("/schedule-groups/" + tagged).then().statusCode(200);
        refused(as(user, "scheduler").get("/schedule-groups/" + untagged).then(), "scheduler:GetScheduleGroup");
    }

    @Test
    void postTagsIsCheckedAgainstTheArnItsBodyNames() {
        // POST /tags tags the ARN its body names: one named in the query does not move the check. FIS's generated
        // routes give the bare path the shared tags controller also serves it on.
        String user = user("route-tags-body");
        String allowed = "arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment-template/EXTallowed" + suffix();
        String other = "arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment-template/EXTother" + suffix();

        policy(user, allow("fis:TagResource", allowed));
        refused(as(user, "fis").queryParam("resourceArn", allowed).body(tagBody(other)).post("/tags").then(),
                "fis:TagResource");
    }

    /**
     * A Pipes route is checked on the pipe its path names, from the generated table, and an {@code aws:ResourceTag}
     * condition reads the tags Pipes holds on it, so an allow on one team's tag lets the caller describe that team's
     * pipe and not another's.
     */
    @Test
    void aPipesResourceTagConditionReadsTheTagsOfThePipe() {
        String tagged = pipe("route-pipe-" + suffix(), "data");
        String other = pipe("route-pipe-" + suffix(), "web");
        String user = user("route-pipe-tags");

        policy(user, onTeam("Allow", "pipes:DescribePipe", "data"));
        request(user, "pipes", "GET", "/v1/pipes/" + tagged, null).statusCode(200);
        refused(request(user, "pipes", "GET", "/v1/pipes/" + other, null), "pipes:DescribePipe");
    }

    /** A stopped pipe an administrator creates between two queue ARNs, tagged with {@code team}; its name. */
    private String pipe(String name, String team) {
        adminOf("pipes").body("{\"Source\":\"arn:aws:sqs:us-east-1:" + ACCOUNT + ":route-source\",\"Target\":"
                + "\"arn:aws:sqs:us-east-1:" + ACCOUNT + ":route-target\",\"RoleArn\":\"arn:aws:iam::" + ACCOUNT
                + ":role/route-pipe\",\"DesiredState\":\"STOPPED\",\"Tags\":{\"team\":\"" + team + "\"}}")
                .post("/v1/pipes/" + name).then().statusCode(200);
        cleanup.register(() -> adminOf("pipes").delete("/v1/pipes/" + name).then().statusCode(200));
        return name;
    }

    /**
     * An AppSync route is checked on the GraphQL API or the custom domain name it names, by the id or the name in its
     * path, as the Service Reference gives their own operations and the listing of an API's data sources; and an
     * {@code aws:ResourceTag} condition reads the tags AppSync holds on the API or the domain name.
     */
    @Test
    void anAppSyncRouteIsCheckedOnTheGraphqlApiOrDomainNameItNames() {
        String user = user("route-appsync");
        String tagged = graphqlApi("route-api-" + suffix(), "data");
        String other = graphqlApi("route-api-" + suffix(), "web");
        String prefix = "arn:aws:appsync:us-east-1:" + ACCOUNT + ":";

        policy(user, allow("appsync:GetGraphqlApi", prefix + "apis/" + tagged));
        request(user, "appsync", "GET", "/v1/apis/" + tagged, null).statusCode(200);
        refused(request(user, "appsync", "GET", "/v1/apis/" + other, null), "appsync:GetGraphqlApi");

        // Listing an API's data sources is checked on that API.
        policy(user, allow("appsync:ListDataSources", prefix + "apis/" + other));
        refused(request(user, "appsync", "GET", "/v1/apis/" + tagged + "/datasources", null),
                "appsync:ListDataSources");
        policy(user, allow("appsync:ListDataSources", prefix + "apis/" + tagged));
        request(user, "appsync", "GET", "/v1/apis/" + tagged + "/datasources", null).statusCode(200);

        policy(user, onTeam("Allow", "appsync:GetGraphqlApi", "data"));
        request(user, "appsync", "GET", "/v1/apis/" + tagged, null).statusCode(200);
        refused(request(user, "appsync", "GET", "/v1/apis/" + other, null), "appsync:GetGraphqlApi");

        String domain = domainName("route-" + suffix() + ".example.com", "data");
        String untagged = domainName("route-" + suffix() + ".example.com", "web");
        policy(user, allow("appsync:GetDomainName", prefix + "domainnames/" + domain));
        request(user, "appsync", "GET", "/v1/domainnames/" + domain, null).statusCode(200);
        refused(request(user, "appsync", "GET", "/v1/domainnames/" + untagged, null), "appsync:GetDomainName");
        policy(user, onTeam("Allow", "appsync:GetDomainName", "data"));
        request(user, "appsync", "GET", "/v1/domainnames/" + domain, null).statusCode(200);
        refused(request(user, "appsync", "GET", "/v1/domainnames/" + untagged, null), "appsync:GetDomainName");

        // A grant on the ARN AppSync returns for a channel namespace or an association covers it, and a deny on it
        // holds.
        String namespace = adminOf("appsync").body("{\"name\":\"routens\"}").post("/v2/apis/" + tagged
                + "/channelNamespaces").then().statusCode(200).extract().path("channelNamespace.channelNamespaceArn");
        adminOf("appsync").body("{\"name\":\"otherns\"}").post("/v2/apis/" + tagged + "/channelNamespaces").then()
                .statusCode(200);
        policy(user, allow("appsync:GetChannelNamespace", namespace));
        request(user, "appsync", "GET", "/v2/apis/" + tagged + "/channelNamespaces/routens", null).statusCode(200);
        refused(request(user, "appsync", "GET", "/v2/apis/" + tagged + "/channelNamespaces/otherns", null),
                "appsync:GetChannelNamespace");
        ExtractableResponse<Response> association = adminOf("appsync").body("{\"sourceApiIdentifier\":\"" + other
                + "\"}").post("/v1/mergedApis/" + tagged + "/sourceApiAssociations").then().statusCode(200).extract();
        String associationArn = association.path("sourceApiAssociation.associationArn");
        String associationPath = "/v1/mergedApis/" + tagged + "/sourceApiAssociations/"
                + association.path("sourceApiAssociation.associationId");
        policy(user, allow("appsync:GetSourceApiAssociation", associationArn));
        request(user, "appsync", "GET", associationPath, null).statusCode(200);
        policy(user, allow("appsync:GetSourceApiAssociation", "*") + ","
                + deny("appsync:GetSourceApiAssociation", associationArn));
        refused(request(user, "appsync", "GET", associationPath, null), "appsync:GetSourceApiAssociation");
        // The source API's side of the association is the mergedApiAssociation the Service Reference gives
        // DisassociateMergedGraphqlApi, apis/<sourceApiId>/mergedApiAssociations/<associationId>, not the ARN returned.
        String sourceSide = "/v1/sourceApis/" + other + "/mergedApiAssociations/"
                + association.path("sourceApiAssociation.associationId");
        policy(user, allow("appsync:DisassociateMergedGraphqlApi", associationArn));
        refused(request(user, "appsync", "DELETE", sourceSide, null), "appsync:DisassociateMergedGraphqlApi");
        policy(user, allow("appsync:DisassociateMergedGraphqlApi", prefix + "apis/" + other + "/mergedApiAssociations/"
                + association.path("sourceApiAssociation.associationId")));
        request(user, "appsync", "DELETE", sourceSide, null).statusCode(not(403));
    }

    /** A GraphQL API an administrator creates, tagged with {@code team}; its id. */
    private String graphqlApi(String name, String team) {
        String id = adminOf("appsync").body("{\"name\":\"" + name + "\",\"authenticationType\":\"API_KEY\","
                + "\"tags\":{\"team\":\"" + team + "\"}}").post("/v1/apis").then().statusCode(200)
                .extract().path("graphqlApi.apiId");
        cleanup.register(() -> adminOf("appsync").delete("/v1/apis/" + id));
        return id;
    }

    /** A custom domain name an administrator creates, tagged with {@code team}; the name. */
    private String domainName(String name, String team) {
        adminOf("appsync").body("{\"domainName\":\"" + name + "\",\"certificateArn\":\"arn:aws:acm:us-east-1:"
                + ACCOUNT + ":certificate/route\",\"tags\":{\"team\":\"" + team + "\"}}").post("/v1/domainnames")
                .then().statusCode(200);
        cleanup.register(() -> adminOf("appsync").delete("/v1/domainnames/" + name));
        return name;
    }

    @Test
    void sharedTaggingIsCheckedAsTheServiceItsArnNames() {
        // The shared tagging routes hand the request to the service its ARN names, whatever scope it is
        // signed with: a Pipes grant does not let the caller tag a schedule group, and a scope with no
        // tagging route does not let the request through unchecked.
        String user = user("route-tags-scope");
        String group = scheduleGroup("route-group-" + suffix());
        String queue = "arn:aws:batch:us-east-1:" + ACCOUNT + ":job-queue/route-queue-" + suffix();
        String tags = "{\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}";

        // Nor is an ARN of a service with no tagging route checked as the signing scope's action.
        as(user, "pipes").body(tagBody(queue)).post("/tags").then().body(not(containsString("pipes:TagResource")));
        policy(user, allow("pipes:TagResource", "*"));
        refused(as(user, "pipes").urlEncodingEnabled(false).body(tags).post("/tags/" + encoded(group)).then(),
                "scheduler:TagResource");
        refused(as(user, "sqs").urlEncodingEnabled(false).body(tags).post("/tags/" + encoded(group)).then(),
                "scheduler:TagResource");
    }

    @Test
    void eksRoutesAreCheckedAgainstTheClusterAndTheNodeGroupEksHolds() {
        // Every EKS route was let through unchecked. A cluster route is checked against the cluster, and a node
        // group route against the ARN EKS holds the node group under, which ends in an id the request does not
        // carry, so a Deny on that node group applies where the action is allowed on every resource.
        String user = user("route-eks");
        String name = "route-eks-" + suffix();
        String cluster = eksCluster(name);
        String nodegroup = eks().body("{\"nodegroupName\":\"ng\",\"subnets\":[\"subnet-abc\"],"
                + "\"nodeRole\":\"arn:aws:iam::" + ACCOUNT + ":role/route-node\"}")
                .post("/clusters/" + name + "/node-groups").then().statusCode(200)
                .extract().path("nodegroup.nodegroupArn");
        cleanup.register(() -> eks().delete("/clusters/" + name + "/node-groups/ng"));

        policy(user, allow("eks:DescribeCluster", cluster + "-other"));
        refused(as(user, "eks").get("/clusters/" + name).then(), "eks:DescribeCluster");
        policy(user, allow("eks:DescribeCluster", cluster));
        as(user, "eks").get("/clusters/" + name).then().statusCode(200);

        String path = "/clusters/" + name + "/node-groups/ng";
        policy(user, allow("eks:DescribeNodegroup", "*") + "," + deny("eks:DescribeNodegroup", nodegroup));
        refused(as(user, "eks").get(path).then(), "eks:DescribeNodegroup");
        policy(user, allow("eks:DescribeNodegroup", cluster.replace(":cluster/", ":nodegroup/") + "/ng/*"));
        as(user, "eks").get(path).then().statusCode(200).body("nodegroup.nodegroupArn", equalTo(nodegroup));
    }

    /** A resource-tag condition reads the tags EKS holds on the cluster a request names. */
    @Test
    void anEksResourceTagConditionReadsTheTagsOfTheCluster() {
        String tagged = "route-eks-data-" + suffix();
        String other = "route-eks-web-" + suffix();
        eksCluster(tagged, "{\"team\":\"data\"}");
        eksCluster(other, "{\"team\":\"web\"}");
        String user = user("route-eks-tags");

        policy(user, onTeam("Allow", "eks:DescribeCluster", "data"));
        request(user, "eks", "GET", "/clusters/" + tagged, null).statusCode(200);
        refused(request(user, "eks", "GET", "/clusters/" + other, null), "eks:DescribeCluster");
    }

    @Test
    void deletedEksAddonRemainsAuthorizedForItsScopedDescribeWaiter() {
        String name = "addon-waiter-" + suffix();
        String cluster = eksCluster(name);
        String base = "/clusters/" + name + "/addons";
        String arn = eks().body("{\"addonName\":\"vpc-cni\"}").post(base).then().statusCode(200)
                .extract().path("addon.addonArn");
        String user = "addon-waiter-user-" + suffix();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, baseUri.getPort(), auth(ADMIN, "iam"), user);
        // The Service Reference lists the cluster's Pod Identity associations for DeleteAddon, beside the add-on.
        policy(user, allow("eks:DescribeAddon", arn) + "," + allow("eks:DeleteAddon", arn) + ","
                + allow("eks:DeleteAddon", cluster.replace(":cluster/", ":podidentityassociation/") + "/*"));
        try (EksClient client = AwsTestClients.create(EksClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1, baseUri)) {
            assertEquals(arn, client.describeAddon(r -> r.clusterName(name).addonName("vpc-cni")).addon().addonArn());
            client.deleteAddon(r -> r.clusterName(name).addonName("vpc-cni"));
            assertThrows(ResourceNotFoundException.class,
                    () -> client.describeAddon(r -> r.clusterName(name).addonName("vpc-cni")));
            policy(user, allow("eks:DescribeAddon", arn + "-foreign"));
            assertEquals(403, assertThrows(EksException.class,
                    () -> client.describeAddon(r -> r.clusterName(name).addonName("vpc-cni"))).statusCode());
            policy(user, allow("eks:DescribeAddon", "*") + "," + deny("eks:DescribeAddon", arn));
            assertEquals(403, assertThrows(EksException.class,
                    () -> client.describeAddon(r -> r.clusterName(name).addonName("vpc-cni"))).statusCode());
        }
    }

    @Test
    void deletedEksFargateProfileRemainsAuthorizedForItsScopedDescribeWaiter() {
        String name = "fargate-waiter-" + suffix();
        eksCluster(name);
        String path = "/clusters/" + name + "/fargate-profiles";
        String arn = eks().body("{\"fargateProfileName\":\"fp\",\"podExecutionRoleArn\":\"arn:aws:iam::"
                + ACCOUNT + ":role/route-fargate\"}").post(path).then().statusCode(200)
                .extract().path("fargateProfile.fargateProfileArn");
        String user = "fargate-waiter-user-" + suffix();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, baseUri.getPort(), auth(ADMIN, "iam"), user);
        policy(user, allow("eks:DescribeFargateProfile", arn) + "," + allow("eks:DeleteFargateProfile", arn));
        try (EksClient client = AwsTestClients.create(EksClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1, baseUri)) {
            assertEquals(arn, client.describeFargateProfile(r -> r.clusterName(name).fargateProfileName("fp"))
                    .fargateProfile().fargateProfileArn());
            client.deleteFargateProfile(r -> r.clusterName(name).fargateProfileName("fp"));
            assertThrows(ResourceNotFoundException.class,
                    () -> client.describeFargateProfile(r -> r.clusterName(name).fargateProfileName("fp")));
            policy(user, allow("eks:DescribeFargateProfile", arn + "-foreign"));
            assertEquals(403, assertThrows(EksException.class,
                    () -> client.describeFargateProfile(r -> r.clusterName(name).fargateProfileName("fp"))).statusCode());
            policy(user, allow("eks:DescribeFargateProfile", "*") + "," + deny("eks:DescribeFargateProfile", arn));
            assertEquals(403, assertThrows(EksException.class,
                    () -> client.describeFargateProfile(r -> r.clusterName(name).fargateProfileName("fp"))).statusCode());
        }
    }

    @Test
    void eachResourceAnEksClusterHoldsIsCheckedAsTheGeneratedTableReadsIt() {
        // A Fargate profile and an add-on, whose ARNs end in an id EKS minted, are found as EKS finds them, so a Deny
        // on their own ARN applies where the action is allowed on every resource, and a grant on that ARN alone
        // covers them. An update is checked on its cluster, and an access entry or a Pod Identity association with the
        // parts of its ARN the request does not give open, so a policy names those with a wildcard.
        String user = user("route-eks-held");
        String name = "route-held-" + suffix();
        String base = "/clusters/" + name;
        String cluster = eksCluster(name);
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "route-held-" + suffix(),
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow("s3:*", "*") + "]}");
        String profile = eks().body("{\"fargateProfileName\":\"fp\",\"podExecutionRoleArn\":\"" + role + "\"}")
                .post(base + "/fargate-profiles").then().statusCode(200)
                .extract().path("fargateProfile.fargateProfileArn");
        cleanup.register(() -> eks().delete(base + "/fargate-profiles/fp"));
        String addon = eks().body("{\"addonName\":\"vpc-cni\"}").post(base + "/addons").then().statusCode(200)
                .extract().path("addon.addonArn");
        String update = eks().body("{}").post(base + "/addons/vpc-cni/update").then().statusCode(200)
                .extract().path("update.id");
        eks().body("{\"principalArn\":\"" + role + "\"}").post(base + "/access-entries").then().statusCode(200);
        String association = eks().body("{\"namespace\":\"default\",\"serviceAccount\":\"app\",\"roleArn\":\"" + role
                + "\"}").post(base + "/pod-identity-associations").then().statusCode(200)
                .extract().path("association.associationArn");
        String[][] routes = {
            {"eks:DescribeFargateProfile", base + "/fargate-profiles/fp", profile},
            {"eks:DescribeAddon", base + "/addons/vpc-cni", addon},
            {"eks:DescribeUpdate", base + "/updates/" + update, cluster},
            {"eks:DescribeAccessEntry", base + "/access-entries/" + encoded(role),
                cluster.replace(":cluster/", ":access-entry/") + "/*"},
            {"eks:DescribePodIdentityAssociation",
                base + "/pod-identity-associations/" + association.substring(association.lastIndexOf('/') + 1),
                cluster.replace(":cluster/", ":podidentityassociation/") + "/*"},
        };
        for (String[] route : routes) {
            policy(user, allow(route[0], "*") + "," + deny(route[0], route[2]));
            refused(as(user, "eks").urlEncodingEnabled(false).get(route[1]).then(), route[0]);
            policy(user, allow(route[0], route[2]));
            as(user, "eks").urlEncodingEnabled(false).get(route[1]).then().statusCode(200);
        }
    }

    @Test
    void anEksClusterRouteIsCheckedAgainstTheClusterEksActsOn() {
        // EKS clusters are Regional: a request signed for the cluster's Region is checked against the cluster it
        // acts on, and one signed for another Region acts on that Region's cluster of the name, which is not there.
        String user = user("route-eks-region");
        String name = "route-west-" + suffix();
        String cluster = given().header("Authorization", auth(ADMIN, "us-west-2", "eks"))
                .contentType("application/json")
                .body("{\"name\":\"" + name + "\",\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/route-cluster\"}")
                .post("/clusters").then().statusCode(200).extract().path("cluster.arn");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "us-west-2", "eks"))
                .delete("/clusters/" + name));

        policy(user, allow("eks:DescribeCluster", "*") + "," + deny("eks:DescribeCluster", cluster));
        refused(as(user, "us-west-2", "eks").get("/clusters/" + name).then(), "eks:DescribeCluster");
        as(user, "eks").get("/clusters/" + name).then().statusCode(404);
        policy(user, allow("eks:DescribeCluster", cluster));
        as(user, "us-west-2", "eks").get("/clusters/" + name).then().statusCode(200);
    }

    @Test
    void anEksAccessEntrysPolicyRoutesAreCheckedAsTheirOwnActionsOnTheEntry() {
        // Associating, listing and disassociating an entry's access policies act on the cluster's entries, the parts
        // of an entry's ARN the request does not give open, so a grant on another cluster's entries does not cover
        // them, and one on this cluster's does. So does describing the entry with its principal sent unencoded, which
        // EKS takes whole.
        String user = user("route-eks-entry");
        String name = "route-entry-" + suffix();
        String base = "/clusters/" + name + "/access-entries";
        eksCluster(name);
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow("s3:*", "*") + "]}";
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "route-entry-" + suffix(),
                trust);
        String otherRole = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/",
                "route-other-" + suffix(), trust);
        String entry = eks().body("{\"principalArn\":\"" + role + "\"}").post(base).then().statusCode(200)
                .extract().path("accessEntry.accessEntryArn");
        eks().body("{\"principalArn\":\"" + otherRole + "\"}").post(base).then().statusCode(200);
        String entries = entry.substring(0, entry.indexOf(":access-entry/")) + ":access-entry/" + name + "/*";
        String other = entries.replace("/" + name + "/", "/" + name + "-other/");
        String policies = base + "/" + encoded(role) + "/access-policies";
        String admin = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy";
        String associate = "{\"policyArn\":\"" + admin + "\",\"accessScope\":{\"type\":\"cluster\"}}";
        String actions = "[\"eks:AssociateAccessPolicy\",\"eks:ListAssociatedAccessPolicies\","
                + "\"eks:DisassociateAccessPolicy\",\"eks:DescribeAccessEntry\"]";

        policy(user, "{\"Effect\":\"Allow\",\"Action\":" + actions + ",\"Resource\":\"" + other + "\"}");
        refused(as(user, "eks").urlEncodingEnabled(false).body(associate).post(policies).then(),
                "eks:AssociateAccessPolicy");
        refused(as(user, "eks").urlEncodingEnabled(false).get(policies).then(), "eks:ListAssociatedAccessPolicies");
        refused(as(user, "eks").urlEncodingEnabled(false).delete(policies + "/" + encoded(admin)).then(),
                "eks:DisassociateAccessPolicy");
        refused(as(user, "eks").urlEncodingEnabled(false).get(base + "/" + role).then(), "eks:DescribeAccessEntry");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":" + actions + ",\"Resource\":\"" + entries + "\"}");
        as(user, "eks").urlEncodingEnabled(false).body(associate).post(policies).then().statusCode(200);
        as(user, "eks").urlEncodingEnabled(false).get(policies).then().statusCode(200)
                .body("associatedAccessPolicies[0].policyArn", equalTo(admin));
        as(user, "eks").urlEncodingEnabled(false).delete(policies + "/" + encoded(admin)).then().statusCode(200);
        as(user, "eks").urlEncodingEnabled(false).get(base + "/" + role).then().statusCode(200)
                .body("accessEntry.principalArn", equalTo(role));
        // A principal whose IAM path holds access-policies is an entry, so deleting it is DeleteAccessEntry.
        refused(as(user, "eks").urlEncodingEnabled(false)
                .delete(base + "/arn:aws:iam::" + ACCOUNT + ":role/ci/access-policies/runner").then(),
                "eks:DeleteAccessEntry");
        // So is one whose IAM path holds access-entries, the route's own segment.
        refused(as(user, "eks").urlEncodingEnabled(false)
                .delete(base + "/arn:aws:iam::" + ACCOUNT + ":role/team/access-entries/worker").then(),
                "eks:DeleteAccessEntry");
    }

    @Test
    void updatingAnEksAccessEntryIsCheckedAsUpdateAccessEntryOnTheClustersEntries() {
        // The update shares its path with DescribeAccessEntry and its method with AssociateAccessPolicy, so a grant
        // of either must not cover it, and a grant of it on another cluster's entries must not either.
        String user = user("route-eks-update");
        String name = "route-update-" + suffix();
        String base = "/clusters/" + name + "/access-entries";
        eksCluster(name);
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow("s3:*", "*") + "]}";
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "route-update-" + suffix(),
                trust);
        String entry = eks().body("{\"principalArn\":\"" + role + "\"}").post(base).then().statusCode(200)
                .extract().path("accessEntry.accessEntryArn");
        String entries = entry.substring(0, entry.indexOf(":access-entry/")) + ":access-entry/" + name + "/*";
        String other = entries.replace("/" + name + "/", "/" + name + "-other/");
        String update = "{\"kubernetesGroups\":[\"writers\"]}";

        policy(user, "{\"Effect\":\"Allow\",\"Action\":[\"eks:DescribeAccessEntry\",\"eks:AssociateAccessPolicy\"],"
                + "\"Resource\":\"" + entries + "\"}");
        refused(as(user, "eks").urlEncodingEnabled(false).body(update).post(base + "/" + encoded(role)).then(),
                "eks:UpdateAccessEntry");
        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"eks:UpdateAccessEntry\",\"Resource\":\"" + other + "\"}");
        refused(as(user, "eks").urlEncodingEnabled(false).body(update).post(base + "/" + encoded(role)).then(),
                "eks:UpdateAccessEntry");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"eks:UpdateAccessEntry\",\"Resource\":\"" + entries + "\"}");
        as(user, "eks").urlEncodingEnabled(false).body(update).post(base + "/" + encoded(role)).then().statusCode(200)
                .body("accessEntry.kubernetesGroups[0]", equalTo("writers"));
    }

    @Test
    void eksTaggingIsCheckedOnTheArnItCarriesAndTagsOnlyThatResource() {
        // A tagging request is checked on the ARN its modeled route carries, and on the caller's resource of that name
        // when the ARN names another account. That account's cluster is another account's resource, which EKS holds no
        // resource-based policy on, so no grant of the caller's own reaches it.
        String user = user("route-eks-tags");
        String cluster = eksCluster("route-tagged-" + suffix());
        String foreign = cluster.replace(ACCOUNT, "111122223333");
        String body = "{\"tags\":{\"team\":\"a\"}}";

        policy(user, allow("eks:TagResource", foreign));
        refused(as(user, "eks").urlEncodingEnabled(false).body(body).post("/tags/" + encoded(foreign)).then(),
                "eks:TagResource");
        policy(user, allow("eks:TagResource", foreign) + "," + allow("eks:TagResource", cluster));
        refused(as(user, "eks").urlEncodingEnabled(false).body(body).post("/tags/" + encoded(foreign)).then(),
                "eks:TagResource");
        policy(user, allow("eks:TagResource", cluster));
        as(user, "eks").urlEncodingEnabled(false).body(body).post("/tags/" + encoded(cluster)).then().statusCode(200);
        eks().urlEncodingEnabled(false).get("/tags/" + encoded(cluster)).then().statusCode(200)
                .body("tags.team", equalTo("a"));
    }

    @Test
    void controlTowerTaggingIsChecked() {
        // Control Tower requests name their resources in the path, and its routes are not vendored, so the request
        // resources read none of them and its tagging is checked on *.
        String user = user("route-controltower-tags");
        String landingZone = "arn:aws:controltower:us-east-1:" + ACCOUNT + ":landingzone/ROUTE" + suffix();

        refused(as(user, "controltower").get("/tags/" + landingZone).then(), "controltower:ListTagsForResource");
        refused(as(user, "controltower").body("{\"tags\":{\"team\":\"a\"}}").post("/tags/" + landingZone).then(),
                "controltower:TagResource");
        refused(as(user, "controltower").queryParam("tagKeys", "team").delete("/tags/" + landingZone).then(),
                "controltower:UntagResource");
        // The shared controller also serves the bare /tags path, naming the ARN in the query or the body.
        refused(as(user, "controltower").queryParam("resourceArn", landingZone).get("/tags").then(),
                "controltower:ListTagsForResource");
        refused(as(user, "controltower").body("{\"resourceArn\":\"" + landingZone + "\",\"tags\":{\"team\":\"a\"}}")
                .post("/tags").then(), "controltower:TagResource");
        refused(as(user, "controltower").queryParam("resourceArn", landingZone).queryParam("tagKeys", "team")
                .delete("/tags").then(), "controltower:UntagResource");

        policy(user, allow("controltower:ListTagsForResource", "*"));
        as(user, "controltower").get("/tags/" + landingZone).then().statusCode(not(403));
    }

    @Test
    void aTrailingSlashDoesNotLetARouteThroughUnchecked() {
        // The router matches /clusters/ as /clusters, so the request is checked as the route it reaches.
        String user = user("route-trailing-slash");
        policy(user, allow("sqs:ListQueues", "*"));
        refused(as(user, "eks").body("{\"name\":\"route-slash-" + suffix() + "\"}").post("/clusters/").then(),
                "eks:CreateCluster");
        refused(as(user, "eks").get("/clusters/").then(), "eks:ListClusters");
        refused(as(user, "scheduler").get("/schedules/").then(), "scheduler:ListSchedules");
        refused(as(user, "lambda").get("/2015-03-31/functions/route-fn/").then(), "lambda:GetFunction");
    }

    @Test
    void aListCallAwsChecksOnItsServicesResourcesIsAllowedByAPolicyScopedToThem() {
        // AWS checks these list calls on every resource of the type, not on *, as measured in #9039: a policy on
        // the type's wildcard allows the call, and one on a single resource of the type does not.
        String user = user("route-measured-list");
        String[][] calls = {
                {"es:ListDomainNames", "es", "/2021-01-01/domain", "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/"},
                {"s3tables:ListTableBuckets", "s3tables", "/buckets",
                        "arn:aws:s3tables:us-east-1:" + ACCOUNT + ":bucket/"},
                {"eks:ListClusters", "eks", "/clusters", "arn:aws:eks:us-east-1:" + ACCOUNT + ":cluster/"}};
        for (String[] call : calls) {
            policy(user, allow(call[0], call[3] + "*"));
            as(user, call[1]).get(call[2]).then().statusCode(200);
            policy(user, allow(call[0], call[3] + "one"));
            refused(as(user, call[1]).get(call[2]).then(), call[0]);
        }
    }

    /** Creates an EKS cluster as the account's admin, removed afterwards, and returns its ARN. */
    private String eksCluster(String name) {
        return eksCluster(name, "{}");
    }

    /**
     * The legacy GET routes an SDK built on the sesv2 model before it moved its list operations to the POST
     * {@code /v2/email/list-*} routes still sends are checked as the same actions: a caller with no SES grant is
     * refused, an allow on everything lists, and a deny on the action holds under an allow on everything.
     */
    @Test
    void aLegacySesListRouteIsCheckedAsItsOperationsAction() {
        String user = user("route-ses-legacy-list");
        refused(as(user, "ses").get("/v2/email/identities").then(), "ses:ListEmailIdentities");
        refused(as(user, "ses").get("/v2/email/configuration-sets").then(), "ses:ListConfigurationSets");

        policy(user, allow("ses:ListEmailIdentities", "*") + "," + allow("ses:ListConfigurationSets", "*"));
        as(user, "ses").get("/v2/email/identities").then().statusCode(200);
        as(user, "ses").get("/v2/email/configuration-sets").then().statusCode(200);

        policy(user, allow("ses:*", "*") + "," + deny("ses:ListEmailIdentities", "*"));
        refused(as(user, "ses").get("/v2/email/identities").then(), "ses:ListEmailIdentities");
        as(user, "ses").get("/v2/email/configuration-sets").then().statusCode(200);
    }

    /** A cluster an administrator creates with {@code tags}, a JSON map, removed afterwards; its ARN. */
    private String eksCluster(String name, String tags) {
        String arn = eks().body("{\"name\":\"" + name + "\",\"roleArn\":\"arn:aws:iam::" + ACCOUNT
                + ":role/route-cluster\",\"accessConfig\":{\"authenticationMode\":\"API\"},\"tags\":" + tags + "}")
                .post("/clusters").then().statusCode(200).extract().path("cluster.arn");
        cleanup.register(() -> eks().delete("/clusters/" + name));
        return arn;
    }

    private static RequestSpecification eks() {
        return given().header("Authorization", auth(ADMIN, "eks")).contentType("application/json");
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String scheduleGroup(String name) {
        return "arn:aws:scheduler:us-east-1:" + ACCOUNT + ":schedule-group/" + name;
    }

    private static String tagBody(String arn) {
        return "{\"resourceArn\":\"" + arn + "\",\"tags\":[{\"key\":\"team\",\"value\":\"a\"}]}";
    }

    @Test
    void lambdaTaggingIsCheckedAgainstTheTaggedFunction() {
        String user = user("route-lambda-tags");
        String function = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:route-fn-" + suffix();
        String path = "/2017-03-31/tags/" + function;
        String body = "{\"Tags\":{\"team\":\"a\"}}";

        policy(user, allow("lambda:TagResource", function + "-other"));
        refused(as(user, "lambda").body(body).post(path).then(), "lambda:TagResource");
        // A grant on the function itself covers it; the request reaches Lambda, which has no such function.
        policy(user, allow("lambda:TagResource", function));
        as(user, "lambda").body(body).post(path).then().statusCode(not(403));
    }

    @Test
    void lambdaTaggingByAnotherAccountsArnIsCheckedOnThatArnAndTheCallersOwnResourceOfItsName() {
        // The ARN names another account's function or MicroVM image, which is checked, and Lambda tags the caller's
        // own of that name, which is checked too, so a grant on either alone does not cover it; one on the caller's
        // own covers a request naming its own ARN.
        String user = user("route-lambda-tags-account");
        String name = "route-tagged-" + suffix();
        String body = "{\"Tags\":{\"team\":\"a\"}}";

        for (String type : new String[] {"function:", "microvm-image:"}) {
            String own = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":" + type + name;
            String foreign = "arn:aws:lambda:us-east-1:111122223333:" + type + name;
            policy(user, allow("lambda:TagResource", foreign));
            refused(as(user, "lambda").body(body).post("/2017-03-31/tags/" + foreign).then(), "lambda:TagResource");
            policy(user, allow("lambda:TagResource", own));
            refused(as(user, "lambda").body(body).post("/2017-03-31/tags/" + foreign).then(), "lambda:TagResource");
            as(user, "lambda").body(body).post("/2017-03-31/tags/" + own).then().statusCode(not(403));
        }
    }

    @Test
    void lambdaFunctionSettingsRoutesAreCheckedAgainstTheFunction() {
        // Each is checked as its own action against the function it names: a grant on another function
        // does not cover it, and one on the function does. The request then reaches Lambda, which has no
        // such function.
        String user = user("route-lambda-settings");
        String name = "route-settings-" + suffix();
        String function = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + name;
        String[][] routes = {
            {"GET", "/2015-03-31/functions/" + name + "/configuration", "lambda:GetFunctionConfiguration"},
            {"GET", "/2015-03-31/functions/" + name + "/versions", "lambda:ListVersionsByFunction"},
            {"POST", "/2015-03-31/functions/" + name + "/versions", "lambda:PublishVersion"},
            {"PUT", "/2017-10-31/functions/" + name + "/concurrency", "lambda:PutFunctionConcurrency"},
            {"GET", "/2019-09-30/functions/" + name + "/concurrency", "lambda:GetFunctionConcurrency"},
            {"PUT", "/2024-08-31/functions/" + name + "/recursion-config", "lambda:PutFunctionRecursionConfig"},
            {"GET", "/2024-08-31/functions/" + name + "/recursion-config", "lambda:GetFunctionRecursionConfig"},
            {"PUT", "/2021-07-20/functions/" + name + "/runtime-management-config",
                "lambda:PutRuntimeManagementConfig"},
            {"GET", "/2021-07-20/functions/" + name + "/runtime-management-config",
                "lambda:GetRuntimeManagementConfig"},
            {"PUT", "/2019-09-25/functions/" + name + "/event-invoke-config", "lambda:PutFunctionEventInvokeConfig"},
            {"GET", "/2020-06-30/functions/" + name + "/code-signing-config", "lambda:GetFunctionCodeSigningConfig"},
        };
        for (String[] route : routes) {
            policy(user, allow(route[2], function + "-other"));
            refused(send(user, route[0], route[1]), route[2]);
            policy(user, allow(route[2], function));
            send(user, route[0], route[1]).statusCode(not(403));
        }
    }

    @Test
    void lambdaCodeSigningNamespacedFunctionIsCheckedAgainstItsTarget() {
        String user = user("route-lambda-code-signing-namespace");
        String name = "route-protected-" + suffix();
        String function = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + name;
        String path = "/2020-06-30/functions/function:" + name + "/code-signing-config";

        policy(user, allow("lambda:GetFunctionCodeSigningConfig", function + "-other"));
        refused(send(user, "GET", path), "lambda:GetFunctionCodeSigningConfig");
        policy(user, allow("lambda:GetFunctionCodeSigningConfig", function));
        send(user, "GET", path).statusCode(not(403));
    }

    @Test
    void lambdaMappingConfigAndLayerRoutesAreCheckedAgainstWhatTheyName() {
        // A grant on the same resource in another account does not cover the caller's own.
        String user = user("route-lambda-resources");
        String uuid = "14e0db71-5d35-4eb5-b481-8945cf9d10c2";
        String layerName = "route-layer-" + suffix();
        String mapping = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":event-source-mapping:" + uuid;
        String config = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":code-signing-config:csc-0123456789abcdef0";
        String layer = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":layer:" + layerName;
        String[][] routes = {
            {"GET", "/2015-03-31/event-source-mappings/" + uuid, "lambda:GetEventSourceMapping", mapping},
            {"PUT", "/2015-03-31/event-source-mappings/" + uuid, "lambda:UpdateEventSourceMapping", mapping},
            {"GET", "/2020-04-22/code-signing-configs/" + config, "lambda:GetCodeSigningConfig", config},
            {"GET", "/2020-04-22/code-signing-configs/" + config + "/functions",
                "lambda:ListFunctionsByCodeSigningConfig", config},
            {"GET", "/2018-10-31/layers/" + layerName + "/versions/1", "lambda:GetLayerVersion", layer + ":1"},
            {"DELETE", "/2018-10-31/layers/" + layerName + "/versions/1", "lambda:DeleteLayerVersion", layer + ":1"},
            {"POST", "/2018-10-31/layers/" + layerName + "/versions", "lambda:PublishLayerVersion", layer},
            {"GET", "/2018-10-31/layers/" + layerName + "/versions", "lambda:ListLayerVersions", layer},
        };
        for (String[] route : routes) {
            policy(user, allow(route[2], route[3].replace(ACCOUNT, "111122223333")));
            refused(send(user, route[0], route[1]), route[2]);
            policy(user, allow(route[2], route[3]));
            send(user, route[0], route[1]).statusCode(not(403));
        }
        // A config's function list ends in /functions, as ListFunctions does, and is not checked as it.
        policy(user, allow("lambda:ListFunctions", "*"));
        refused(send(user, "GET", "/2020-04-22/code-signing-configs/" + config + "/functions"),
                "lambda:ListFunctionsByCodeSigningConfig");
    }

    @Test
    void aLayerVersionIsCheckedAsLambdaReadsItsNameAndNumber() {
        // Lambda parses version 01 as version 1, and the router keeps an encoded / inside the layer's name, so
        // a Deny on that layer version applies however the request spells them.
        String user = user("route-layer-spelling");
        String name = "route-spelt-" + suffix();
        String layer = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":layer:" + name;
        policy(user, allow("lambda:GetLayerVersion", "*") + "," + deny("lambda:GetLayerVersion", layer + ":1")
                + "," + deny("lambda:GetLayerVersion", layer + "/x:1"));
        refused(as(user, "lambda").get("/2018-10-31/layers/" + name + "/versions/01").then(),
                "lambda:GetLayerVersion");
        refused(as(user, "lambda").queryParam("find", "LayerVersion").queryParam("Arn", layer + ":01")
                .get("/2018-10-31/layers").then(), "lambda:GetLayerVersion");
        refused(as(user, "lambda").urlEncodingEnabled(false).get("/2018-10-31/layers/" + name + "%2Fx/versions/1")
                .then(), "lambda:GetLayerVersion");
        // Allowed, each reaches Lambda, which looks up that version of that layer.
        policy(user, allow("lambda:GetLayerVersion", "*"));
        as(user, "lambda").get("/2018-10-31/layers/" + name + "/versions/01").then().statusCode(404)
                .body("message", containsString("Layer version 1 for layer " + name + " not found"));
        as(user, "lambda").urlEncodingEnabled(false).get("/2018-10-31/layers/" + name + "%2Fx/versions/1").then()
                .statusCode(404).body("message", containsString("for layer " + name + "/x not found"));
    }

    @Test
    void lambdaAccountSettingsAreChecked() {
        String user = user("route-lambda-account");
        policy(user, allow("lambda:ListFunctions", "*"));
        refused(as(user, "lambda").get("/2016-08-19/account-settings").then(), "lambda:GetAccountSettings");
        policy(user, allow("lambda:GetAccountSettings", "*"));
        as(user, "lambda").get("/2016-08-19/account-settings").then().statusCode(200);
    }

    @Test
    void aMicrovmIsCheckedAgainstTheImageItRuns() {
        // RunMicrovm and the actions on a running MicroVM act on its image, so a Deny on the image applies to
        // them even where the action is allowed on every resource, and a grant on the image alone covers them.
        String user = user("route-microvm-image");
        String image = microvmImage("route-image-" + suffix());
        String run = "{\"imageIdentifier\":\"" + image.substring(image.lastIndexOf(':') + 1) + "\"}";

        policy(user, allow("lambda:RunMicrovm", "*") + "," + deny("lambda:RunMicrovm", image));
        refused(as(user, "lambda").body(run).post("/2025-09-09/microvms").then(), "lambda:RunMicrovm");
        // It also passes the managed connectors a MicroVM gets when it names none.
        policy(user, allow("lambda:RunMicrovm", image) + "," + allow("lambda:PassNetworkConnector", "*"));
        String microvm = as(user, "lambda").body(run).post("/2025-09-09/microvms").then().statusCode(200)
                .extract().path("microvmId");
        cleanup.register(() -> admin().delete("/2025-09-09/microvms/" + microvm));

        policy(user, allow("lambda:GetMicrovm", "*") + "," + deny("lambda:GetMicrovm", image));
        refused(as(user, "lambda").get("/2025-09-09/microvms/" + microvm).then(), "lambda:GetMicrovm");
        policy(user, allow("lambda:GetMicrovm", image));
        as(user, "lambda").get("/2025-09-09/microvms/" + microvm).then().statusCode(200);
    }

    @Test
    void aMicrovmImageTagTargetWithoutTheArnPrefixIsRefusedAndTagsNothing() {
        // TagResource takes only an ARN, so a target without arn: names no image, whatever it holds.
        String user = user("route-image-tags");
        String image = microvmImage("route-tagged-image-" + suffix());
        String target = "/2017-03-31/tags/x:y:z:us-east-1:microvm-image:" + image.substring(image.lastIndexOf(':') + 1);

        policy(user, allow("lambda:TagResource", "*"));
        as(user, "lambda").body("{\"Tags\":{\"team\":\"a\"}}").post(target).then()
                .statusCode(400).body(containsString("InvalidParameterValueException"));
        admin().get("/2017-03-31/tags/" + image).then().statusCode(200).body("Tags.size()", equalTo(0));
    }

    /**
     * A route is checked as the operation of its vendored route when AWS authorizes that operation's
     * action on no resource type, in both OpenSearch API versions and for Access Analyzer.
     */
    @Test
    void aVendoredRouteIsCheckedWhenAwsAuthorizesItsActionOnNoResourceType() {
        String user = user("route-vendored");

        policy(user, allow("es:ListVpcEndpoints", "*"));
        refused(as(user, "es").get("/2021-01-01/domain").then(), "es:ListDomainNames");
        refused(as(user, "es").get("/2015-01-01/domain").then(), "es:ListDomainNames");
        refused(as(user, "es").get("/2021-01-01/opensearch/versions").then(), "es:ListVersions");
        refused(as(user, "access-analyzer").get("/analyzer").then(), "access-analyzer:ListAnalyzers");

        policy(user, allow("es:ListDomainNames", "*"));
        as(user, "es").get("/2021-01-01/domain").then().statusCode(200);
        as(user, "es").get("/2015-01-01/domain").then().statusCode(200);
    }

    /**
     * A route of Lake Formation, Macie or Inspector that AWS authorizes on no resource type is checked as its vendored
     * route's operation, Macie's on the paths it shares with other services among them: refused
     * without its action, past the check with it.
     */
    @Test
    void lakeFormationMacieAndInspectorAreCheckedByTheirRoutes() {
        String user = user("route-no-type");

        policy(user, allow("lakeformation:ListLFTags", "*"));
        refused(as(user, "lakeformation").body("{}").post("/GetDataLakeSettings").then(),
                "lakeformation:GetDataLakeSettings");
        refused(as(user, "macie2").get("/admin/configuration").then(), "macie2:DescribeOrganizationConfiguration");
        refused(as(user, "macie2").get("/members").then(), "macie2:ListMembers");
        refused(as(user, "macie2").get("/admin").then(), "macie2:ListOrganizationAdminAccounts");
        refused(as(user, "inspector2").body("{}").post("/status/batch/get").then(),
                "inspector2:BatchGetAccountStatus");
        refused(as(user, "inspector2").body("{}").post("/disable").then(), "inspector2:Disable");

        policy(user, allow("lakeformation:GetDataLakeSettings", "*") + ","
                + allow("macie2:DescribeOrganizationConfiguration", "*") + ","
                + allow("inspector2:BatchGetAccountStatus", "*"));
        as(user, "lakeformation").body("{}").post("/GetDataLakeSettings").then().statusCode(200);
        // Past the check, Macie answers that this account has no session.
        as(user, "macie2").get("/admin/configuration").then().statusCode(404);
        as(user, "inspector2").body("{}").post("/status/batch/get").then().statusCode(200);
    }

    /**
     * EFS is checked by its vendored routes on the file system a request names: by its id, and through a resource id,
     * which EFS answers with the file system of that id.
     */
    @Test
    void efsIsCheckedOnTheFileSystemItsRequestNames() {
        String fileSystem = createFileSystem();
        String other = createFileSystem();
        String user = user("route-efs");
        String arn = "arn:aws:elasticfilesystem:us-east-1:000000000000:file-system/";
        policy(user, allow("elasticfilesystem:DescribeFileSystems", arn + fileSystem) + ","
                + allow("elasticfilesystem:ListTagsForResource", arn + fileSystem));

        as(user, "elasticfilesystem").queryParam("FileSystemId", fileSystem).get("/2015-02-01/file-systems")
                .then().statusCode(200);
        refused(as(user, "elasticfilesystem").queryParam("FileSystemId", other).get("/2015-02-01/file-systems").then(),
                "elasticfilesystem:DescribeFileSystems");
        as(user, "elasticfilesystem").get("/2015-02-01/resource-tags/" + fileSystem).then().statusCode(200);
        refused(as(user, "elasticfilesystem").get("/2015-02-01/resource-tags/" + other).then(),
                "elasticfilesystem:ListTagsForResource");
    }

    /**
     * A tagged {@code CreateAccessPoint} is checked as its action on the file system its request names, and its tags,
     * as {@code elasticfilesystem:TagResource}, on the access point it makes, whose id is EFS's to mint:
     * {@code access-point/*}. A grant on the file system alone does not tag it.
     */
    @Test
    void efsChecksATaggedAccessPointsTagsOnTheAccessPointItMakes() {
        String fileSystem = createFileSystem();
        String arn = "arn:aws:elasticfilesystem:us-east-1:" + ACCOUNT + ":";
        String body = "{\"ClientToken\":\"route-ap-" + suffix() + "\",\"FileSystemId\":\"" + fileSystem
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}";
        String user = user("route-efs-ap");
        policy(user, allow("elasticfilesystem:CreateAccessPoint", arn + "file-system/" + fileSystem) + ","
                + allow("elasticfilesystem:TagResource", arn + "file-system/" + fileSystem));

        refused(as(user, "elasticfilesystem").contentType("application/json").body(body)
                .post("/2015-02-01/access-points").then(), "elasticfilesystem:TagResource");

        policy(user, allow("elasticfilesystem:CreateAccessPoint", arn + "file-system/" + fileSystem) + ","
                + allow("elasticfilesystem:TagResource", arn + "access-point/*"));
        String accessPoint = as(user, "elasticfilesystem").contentType("application/json").body(body)
                .post("/2015-02-01/access-points").then().statusCode(200).extract().path("AccessPointId");
        cleanup.register(() -> adminOf("elasticfilesystem").delete("/2015-02-01/access-points/" + accessPoint));
    }

    /**
     * AppConfig Data's calls are checked by their modeled routes, signed for {@code appconfig} as its SDK signs them:
     * {@code GetLatestConfiguration}'s {@code GET /configuration}, which a route filter moves onto an internal path that
     * records its prefix, and {@code StartConfigurationSession}. A caller holding no grant is refused either, and so is
     * one sending the internal path itself, and one signing for {@code appconfigdata}, its model's own name, which
     * Floci serves too and is checked under the {@code appconfig} its model gives as its signing name.
     */
    @Test
    void appConfigDataCallsAreCheckedByTheirModeledRoutes() {
        String user = user("route-appconfigdata");
        refused(as(user, "appconfig").queryParam("configuration_token", "token").get("/configuration").then(),
                "appconfig:GetLatestConfiguration");
        refused(as(user, "appconfig").queryParam("configuration_token", "token").get("/_appconfigdata/configuration")
                .then(), "appconfig:GetLatestConfiguration");
        refused(as(user, "appconfig").body("{\"ApplicationIdentifier\":\"a\",\"EnvironmentIdentifier\":\"e\","
                + "\"ConfigurationProfileIdentifier\":\"p\"}").post("/configurationsessions").then(),
                "appconfig:StartConfigurationSession");
        refused(as(user, "appconfigdata").body("{\"ApplicationIdentifier\":\"a\",\"EnvironmentIdentifier\":\"e\","
                + "\"ConfigurationProfileIdentifier\":\"p\"}").post("/configurationsessions").then(),
                "appconfig:StartConfigurationSession");
        refused(as(user, "appconfigdata").queryParam("configuration_token", "token").get("/configuration").then(),
                "appconfig:GetLatestConfiguration");
    }

    /**
     * AppConfig Data's {@code GetLatestConfiguration} is checked on the configuration the session its token names is on,
     * which AppConfig Data finds by the token: a grant on another configuration is refused, and a grant on that one
     * lets the poll through.
     */
    @Test
    void getLatestConfigurationIsCheckedOnTheConfigurationItsSessionIsOn() {
        String application = adminOf("appconfig").body("{\"Name\":\"route-poll-" + suffix() + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        String environment = adminOf("appconfig").body("{\"Name\":\"route-poll-env\"}")
                .post("/applications/" + application + "/environments").then().statusCode(201).extract().path("Id");
        String profile = adminOf("appconfig")
                .body("{\"Name\":\"route-poll-profile\",\"LocationUri\":\"hosted\",\"Type\":\"AWS.Freeform\"}")
                .post("/applications/" + application + "/configurationprofiles").then().statusCode(201)
                .extract().path("Id");
        String token = adminOf("appconfig").body("{\"ApplicationIdentifier\":\"" + application
                        + "\",\"EnvironmentIdentifier\":\"" + environment + "\",\"ConfigurationProfileIdentifier\":\""
                        + profile + "\"}")
                .post("/configurationsessions").then().statusCode(201).extract().path("InitialConfigurationToken");
        String configuration = "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + application
                + "/environment/" + environment + "/configuration/" + profile;
        String user = user("route-latest-config");

        policy(user, allow("appconfig:GetLatestConfiguration", configuration + "-other"));
        refused(as(user, "appconfig").queryParam("configuration_token", token).get("/configuration").then(),
                "appconfig:GetLatestConfiguration");
        policy(user, allow("appconfig:GetLatestConfiguration", configuration));
        as(user, "appconfig").queryParam("configuration_token", token).get("/configuration").then().statusCode(200);
    }

    /**
     * AppConfig Data's {@code StartConfigurationSession} is checked on the application its {@code ApplicationIdentifier}
     * names, by its id or its name, as AWS's refusal names it by its id: a grant on that application lets the request
     * through to AppConfig Data either way, and a grant on another application does not.
     */
    @Test
    void startConfigurationSessionIsCheckedOnTheApplicationItNames() {
        String name = "route-session-" + suffix();
        String application = adminOf("appconfig").body("{\"Name\":\"" + name + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        String otherApplication = adminOf("appconfig").body("{\"Name\":\"route-session-" + suffix() + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + otherApplication));
        String user = user("route-appconfig-session");
        policy(user, allow("appconfig:StartConfigurationSession",
                "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + application));

        // Past the check, AppConfig Data answers that the application has no such environment.
        for (String identifier : new String[] {application, name}) {
            as(user, "appconfig").body("{\"ApplicationIdentifier\":\"" + identifier + "\",\"EnvironmentIdentifier\":\"e\","
                    + "\"ConfigurationProfileIdentifier\":\"p\"}").post("/configurationsessions").then().statusCode(404);
        }
        refused(as(user, "appconfig").body("{\"ApplicationIdentifier\":\"" + otherApplication
                + "\",\"EnvironmentIdentifier\":\"e\",\"ConfigurationProfileIdentifier\":\"p\"}")
                .post("/configurationsessions").then(), "appconfig:StartConfigurationSession");
    }

    /**
     * AppConfig's {@code GetDeployment} and {@code StopDeployment} are checked on the deployment their path names by
     * number, besides its application and environment, as the Service Reference gives the deployment's ARN
     * ({@code deployment/${DeploymentNumber}}). A grant on deployment 1 lets a request for it through, written with
     * leading zeroes too, which name the same number, and refuses one for deployment 2; a deny on deployment 1 under a
     * grant on everything refuses a request for it either way and lets one for deployment 2 through.
     */
    @Test
    void deploymentCallsAreCheckedOnTheDeploymentTheirPathNumbers() {
        String application = adminOf("appconfig").body("{\"Name\":\"route-deployment-" + suffix() + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        String environment = adminOf("appconfig").body("{\"Name\":\"route-deployment-env\"}")
                .post("/applications/" + application + "/environments").then().statusCode(201).extract().path("Id");
        String applicationArn = "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + application;
        String environmentArn = applicationArn + "/environment/" + environment;
        String deployments = "/applications/" + application + "/environments/" + environment + "/deployments/";
        String granted = user("route-deployment-granted");
        String denied = user("route-deployment-denied");
        List<String> grants = new ArrayList<>();
        List<String> denies = new ArrayList<>();
        for (String action : new String[] {"appconfig:GetDeployment", "appconfig:StopDeployment"}) {
            grants.add(allow(action, applicationArn));
            grants.add(allow(action, environmentArn));
            grants.add(allow(action, environmentArn + "/deployment/1"));
            denies.add("{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + environmentArn
                    + "/deployment/1\"}");
        }
        policy(granted, String.join(",", grants));
        policy(denied, allow("appconfig:*", "*") + "," + String.join(",", denies));

        // Past the check, AppConfig answers that the environment has no such deployment.
        for (String number : new String[] {"1", "01"}) {
            as(granted, "appconfig").get(deployments + number).then().statusCode(404);
            as(granted, "appconfig").delete(deployments + number).then().statusCode(404);
            refused(as(denied, "appconfig").get(deployments + number).then(), "appconfig:GetDeployment");
            refused(as(denied, "appconfig").delete(deployments + number).then(), "appconfig:StopDeployment");
        }
        refused(as(granted, "appconfig").get(deployments + "2").then(), "appconfig:GetDeployment");
        refused(as(granted, "appconfig").delete(deployments + "2").then(), "appconfig:StopDeployment");
        as(denied, "appconfig").get(deployments + "2").then().statusCode(404);
        as(denied, "appconfig").delete(deployments + "2").then().statusCode(404);
    }

    /**
     * AppConfig's {@code GetHostedConfigurationVersion} and {@code DeleteHostedConfigurationVersion} are checked on the
     * configuration profile their path names, besides its application, as the Service Reference gives the hosted
     * version the profile's own ARN
     * ({@code application/${ApplicationId}/configurationprofile/${ConfigurationProfileId}}): a grant on that profile
     * lets a request for its version through, and refuses one for another profile's.
     */
    @Test
    void hostedConfigurationVersionCallsAreCheckedOnTheirConfigurationProfile() {
        String application = adminOf("appconfig").body("{\"Name\":\"route-hosted-" + suffix() + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        String profile = hostedProfile(application, "route-hosted-profile");
        String otherProfile = hostedProfile(application, "route-hosted-other");
        String applicationArn = "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + application;
        String granted = user("route-hosted-granted");
        List<String> grants = new ArrayList<>();
        for (String action : new String[] {"appconfig:GetHostedConfigurationVersion",
                "appconfig:DeleteHostedConfigurationVersion"}) {
            grants.add(allow(action, applicationArn));
            grants.add(allow(action, applicationArn + "/configurationprofile/" + profile));
        }
        policy(granted, String.join(",", grants));

        refused(as(granted, "appconfig").get(hostedVersion(application, otherProfile)).then(),
                "appconfig:GetHostedConfigurationVersion");
        refused(as(granted, "appconfig").delete(hostedVersion(application, otherProfile)).then(),
                "appconfig:DeleteHostedConfigurationVersion");
        as(granted, "appconfig").get(hostedVersion(application, profile)).then().statusCode(200);
        as(granted, "appconfig").delete(hostedVersion(application, profile)).then().statusCode(204);
    }

    /**
     * AppConfig's deprecated {@code GetConfiguration} is checked on the configuration profile its path names, by its
     * name or its id, besides the application and the environment: its route spells the configuration's ARN, whose
     * last segment is the profile's id ({@code configuration/${ConfigurationProfileId}}). A grant on that profile lets
     * a request naming everything by id or by name through, and refuses one naming another profile.
     */
    @Test
    void getConfigurationIsCheckedOnTheConfigurationProfileItNames() {
        String applicationName = "route-legacy-" + suffix();
        String application = adminOf("appconfig").body("{\"Name\":\"" + applicationName + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        String environment = adminOf("appconfig").body("{\"Name\":\"route-legacy-env\"}")
                .post("/applications/" + application + "/environments").then().statusCode(201).extract().path("Id");
        String profile = hostedProfile(application, "route-legacy-profile");
        String otherProfile = hostedProfile(application, "route-legacy-other");
        String applicationArn = "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + application;
        String user = user("route-legacy-config");
        policy(user, String.join(",", allow("appconfig:GetConfiguration", applicationArn),
                allow("appconfig:GetConfiguration", applicationArn + "/environment/" + environment),
                allow("appconfig:GetConfiguration", applicationArn + "/configurationprofile/" + profile)));

        // Past the check, AppConfig answers that nothing is deployed to the environment.
        for (String path : new String[] {legacyConfiguration(application, environment, profile),
                legacyConfiguration(applicationName, "route-legacy-env", "route-legacy-profile")}) {
            as(user, "appconfig").queryParam("client_id", "client").get(path).then().statusCode(400);
        }
        refused(as(user, "appconfig").queryParam("client_id", "client")
                .get(legacyConfiguration(application, environment, otherProfile)).then(), "appconfig:GetConfiguration");
    }

    /** A hosted configuration profile of {@code application} named {@code name}, holding one version. */
    private String hostedProfile(String application, String name) {
        String profile = adminOf("appconfig")
                .body("{\"Name\":\"" + name + "\",\"LocationUri\":\"hosted\",\"Type\":\"AWS.Freeform\"}")
                .post("/applications/" + application + "/configurationprofiles").then().statusCode(201)
                .extract().path("Id");
        adminOf("appconfig").body("{\"enabled\":true}")
                .post("/applications/" + application + "/configurationprofiles/" + profile
                        + "/hostedconfigurationversions").then().statusCode(201);
        return profile;
    }

    private static String hostedVersion(String application, String profile) {
        return "/applications/" + application + "/configurationprofiles/" + profile + "/hostedconfigurationversions/1";
    }

    private static String legacyConfiguration(String application, String environment, String profile) {
        return "/applications/" + application + "/environments/" + environment + "/configurations/" + profile;
    }

    private String createFileSystem() {
        String id = adminOf("elasticfilesystem").contentType("application/json")
                .body("{\"CreationToken\":\"route-efs-" + suffix() + "\"}")
                .post("/2015-02-01/file-systems").then().statusCode(201).extract().path("FileSystemId");
        cleanup.register(() -> adminOf("elasticfilesystem").delete("/2015-02-01/file-systems/" + id));
        return id;
    }

    /**
     * AppConfig, CodeArtifact and CodeGuru Reviewer are checked by their vendored routes on the resources the
     * generated table reads: an AppConfig application by its id and a CodeArtifact domain by its name, so a grant on
     * one does not reach another, and CodeGuru Reviewer's association by the ARN its request names.
     */
    @Test
    void appConfigCodeArtifactAndCodeGuruReviewerAreCheckedOnTheResourcesTheirRequestsName() {
        String applicationName = "route-app-" + suffix();
        String application = adminOf("appconfig").body("{\"Name\":\"" + applicationName + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        String otherApplication = adminOf("appconfig").body("{\"Name\":\"route-app-" + suffix() + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + otherApplication));
        String domain = "route-domain-" + suffix();
        String otherDomain = "route-domain-" + suffix();
        for (String name : new String[] {domain, otherDomain}) {
            adminOf("codeartifact").queryParam("domain", name).body("{}").post("/v1/domain").then().statusCode(200);
            cleanup.register(() -> adminOf("codeartifact").queryParam("domain", name).delete("/v1/domain"));
        }
        String user = user("route-app-artifact");
        policy(user, allow("appconfig:GetApplication",
                "arn:aws:appconfig:us-east-1:000000000000:application/" + application) + ","
                + allow("codeartifact:DescribeDomain", "arn:aws:codeartifact:us-east-1:000000000000:domain/" + domain));

        as(user, "appconfig").get("/applications/" + application).then().statusCode(200);
        // Floci's AppConfig also takes an application's name, which is checked on that application's own ARN.
        as(user, "appconfig").get("/applications/" + applicationName).then().statusCode(200);
        refused(as(user, "appconfig").get("/applications/" + otherApplication).then(), "appconfig:GetApplication");
        as(user, "codeartifact").queryParam("domain", domain).get("/v1/domain").then().statusCode(200);
        refused(as(user, "codeartifact").queryParam("domain", otherDomain).get("/v1/domain").then(),
                "codeartifact:DescribeDomain");

        String association = "arn:aws:codeguru-reviewer:us-east-1:000000000000:association:"
                + "11111111-2222-3333-4444-555555555555";
        refused(as(user, "codeguru-reviewer").get("/associations/" + association).then(),
                "codeguru-reviewer:DescribeRepositoryAssociation");
        policy(user, allow("codeguru-reviewer:DescribeRepositoryAssociation", association));
        // Past the check, CodeGuru Reviewer answers that it holds no such association.
        as(user, "codeguru-reviewer").get("/associations/" + association).then().statusCode(404);
    }

    /**
     * A CodeArtifact request naming its domain's owner by {@code domain-owner}, an account id, is checked on that
     * account's domain, where its handler looks the domain up, as AWS checks a cross-account request: a grant on the
     * caller's own domain of that name does not reach another account's, and a grant on the other account's needs
     * that account's domain policy to allow it too, after which CodeArtifact answers from that account.
     */
    @Test
    void aCodeArtifactDomainIsCheckedInTheAccountItsDomainOwnerNames() {
        String domain = "route-domain-" + suffix();
        adminOf("codeartifact").queryParam("domain", domain).body("{}").post("/v1/domain").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).delete("/v1/domain"));
        String user = user("route-artifact-owner");
        policy(user, allow("codeartifact:DescribeDomain",
                "arn:aws:codeartifact:us-east-1:" + ACCOUNT + ":domain/" + domain));

        as(user, "codeartifact").queryParam("domain", domain).queryParam("domain-owner", ACCOUNT)
                .get("/v1/domain").then().statusCode(200);
        refused(as(user, "codeartifact").queryParam("domain", domain).queryParam("domain-owner", "111122223333")
                .get("/v1/domain").then(), "codeartifact:DescribeDomain");

        policy(user, allow("codeartifact:DescribeDomain", "arn:aws:codeartifact:us-east-1:111122223333:domain/" + domain));
        codeArtifactOf("111122223333").queryParam("domain", domain).body("{}").post("/v1/domain").then().statusCode(200);
        cleanup.register(() -> codeArtifactOf("111122223333").queryParam("domain", domain).delete("/v1/domain"));
        // The other account's domain policy grants this account nothing yet.
        refused(as(user, "codeartifact").queryParam("domain", domain).queryParam("domain-owner", "111122223333")
                .get("/v1/domain").then(), "codeartifact:DescribeDomain");

        String grant = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + ACCOUNT + "\"},\"Action\":\"codeartifact:DescribeDomain\",\"Resource\":\"*\"}]}";
        codeArtifactOf("111122223333").body("{\"domain\":\"" + domain + "\",\"policyDocument\":"
                + quoted(grant) + "}").put("/v1/domain/permissions/policy").then().statusCode(200);
        as(user, "codeartifact").queryParam("domain", domain).queryParam("domain-owner", "111122223333")
                .get("/v1/domain").then().statusCode(200).body("domain.owner", equalTo("111122223333"));
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags AppConfig, CodeArtifact and CodeGuru Reviewer hold on the
     * resource a request names: an allow on one team's tag lets the caller read that team's application, domain and
     * association, and not another team's.
     */
    @Test
    void aResourceTagConditionReadsTheTagsAppConfigCodeArtifactAndCodeGuruReviewerHold() {
        String[] applications = new String[2];
        String[] domains = new String[2];
        String[] associations = new String[2];
        String[] teams = {"data", "web"};
        for (int i = 0; i < 2; i++) {
            String application = adminOf("appconfig").body("{\"Name\":\"route-tags-" + suffix() + "\"}")
                    .post("/applications").then().statusCode(201).extract().path("Id");
            cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
            adminOf("appconfig").urlEncodingEnabled(false).body("{\"Tags\":{\"team\":\"" + teams[i] + "\"}}")
                    .post("/tags/" + URLEncoder.encode("arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/"
                            + application, StandardCharsets.UTF_8)).then().statusCode(204);
            String domain = "route-tags-" + suffix();
            adminOf("codeartifact").queryParam("domain", domain)
                    .body("{\"tags\":[{\"key\":\"team\",\"value\":\"" + teams[i] + "\"}]}")
                    .post("/v1/domain").then().statusCode(200);
            cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).delete("/v1/domain"));
            String association = adminOf("codeguru-reviewer")
                    .body("{\"Repository\":{\"CodeCommit\":{\"Name\":\"route-tags-" + suffix() + "\"}},"
                            + "\"Tags\":{\"team\":\"" + teams[i] + "\"}}")
                    .post("/associations").then().statusCode(200)
                    .extract().path("RepositoryAssociation.AssociationArn");
            cleanup.register(() -> adminOf("codeguru-reviewer").delete("/associations/" + association));
            applications[i] = application;
            domains[i] = domain;
            associations[i] = association;
        }
        String user = user("route-tags-three");
        policy(user, "{\"Effect\":\"Allow\",\"Action\":[\"appconfig:GetApplication\",\"codeartifact:DescribeDomain\","
                + "\"codeguru-reviewer:DescribeRepositoryAssociation\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");

        as(user, "appconfig").get("/applications/" + applications[0]).then().statusCode(200);
        refused(as(user, "appconfig").get("/applications/" + applications[1]).then(), "appconfig:GetApplication");
        as(user, "codeartifact").queryParam("domain", domains[0]).get("/v1/domain").then().statusCode(200);
        refused(as(user, "codeartifact").queryParam("domain", domains[1]).get("/v1/domain").then(),
                "codeartifact:DescribeDomain");
        as(user, "codeguru-reviewer").get("/associations/" + associations[0]).then().statusCode(200);
        refused(as(user, "codeguru-reviewer").get("/associations/" + associations[1]).then(),
                "codeguru-reviewer:DescribeRepositoryAssociation");
    }

    /**
     * A CodeArtifact request naming a package group by its pattern is checked on that group's ARN, its pattern
     * percent-encoded as CodeArtifact writes it ({@code /npm/team/*} is {@code /npm/team/%2a}), the ARN CodeArtifact
     * answers for the group: a grant on it lets the caller describe the group, and a grant on another group does not.
     * A tag call naming the group by another spelling of its pattern ({@code %2A}), which CodeArtifact reads as the same
     * group, is checked on the group's own ARN, so a deny on that ARN holds.
     */
    @Test
    void aPackageGroupIsCheckedOnItsEncodedArn() {
        String domain = "route-groups-" + suffix();
        adminOf("codeartifact").queryParam("domain", domain).body("{}").post("/v1/domain").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).delete("/v1/domain"));
        String arn = adminOf("codeartifact").queryParam("domain", domain).body("{\"packageGroup\":\"/npm/team/*\"}")
                .post("/v1/package-group").then().statusCode(200).extract().path("packageGroup.arn");
        adminOf("codeartifact").queryParam("domain", domain).body("{\"packageGroup\":\"/npm/other/*\"}")
                .post("/v1/package-group").then().statusCode(200);
        assertEquals("arn:aws:codeartifact:us-east-1:" + ACCOUNT + ":package-group/" + domain + "/npm/team/%2a", arn);
        String user = user("route-package-group");
        policy(user, allow("codeartifact:DescribePackageGroup", arn));

        as(user, "codeartifact").queryParam("domain", domain).queryParam("package-group", "/npm/team/*")
                .get("/v1/package-group").then().statusCode(200).body("packageGroup.arn", equalTo(arn));
        refused(as(user, "codeartifact").queryParam("domain", domain).queryParam("package-group", "/npm/other/*")
                .get("/v1/package-group").then(), "codeartifact:DescribePackageGroup");

        policy(user, allow("codeartifact:TagResource", "*") + "," + deny("codeartifact:TagResource", arn));
        refused(as(user, "codeartifact").queryParam("resourceArn", arn.replace("%2a", "%2A"))
                .body("{\"tags\":[{\"key\":\"team\",\"value\":\"red\"}]}").post("/v1/tag").then(),
                "codeartifact:TagResource");
    }

    /**
     * A {@code CopyPackageVersions} is checked as the CodeArtifact user guide says: as {@code ReadFromRepository} on
     * its source repository and as {@code CopyPackageVersions} on its destination repository. The two grants that way
     * round let the copy through to CodeArtifact, and the same two the other way round are refused.
     */
    @Test
    void aCopyIsCheckedAsReadOnItsSourceAndCopyOnItsDestination() {
        String domain = "route-copy-" + suffix();
        adminOf("codeartifact").queryParam("domain", domain).body("{}").post("/v1/domain").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).delete("/v1/domain"));
        for (String repository : new String[] {"source", "destination"}) {
            adminOf("codeartifact").queryParam("domain", domain).queryParam("repository", repository).body("{}")
                    .post("/v1/repository").then().statusCode(200);
            cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain)
                    .queryParam("repository", repository).delete("/v1/repository"));
        }
        String repositories = "arn:aws:codeartifact:us-east-1:" + ACCOUNT + ":repository/" + domain + "/";
        String user = user("route-copy");

        policy(user, allow("codeartifact:ReadFromRepository", repositories + "source") + ","
                + allow("codeartifact:CopyPackageVersions", repositories + "destination"));
        // Past the check, CodeArtifact answers which of the versions it could not copy.
        copy(user, domain).statusCode(200);
        policy(user, allow("codeartifact:ReadFromRepository", repositories + "destination") + ","
                + allow("codeartifact:CopyPackageVersions", repositories + "source"));
        refused(copy(user, domain), "codeartifact:ReadFromRepository");
    }

    private ValidatableResponse copy(String user, String domain) {
        return as(user, "codeartifact").queryParam("domain", domain).queryParam("source-repository", "source")
                .queryParam("destination-repository", "destination").queryParam("format", "npm")
                .queryParam("package", "left-pad").body("{\"versions\":[\"1.0.0\"]}")
                .post("/v1/package/versions/copy").then();
    }

    /**
     * A CodeArtifact request naming a package with no {@code namespace}, as a PyPI or an unscoped npm package is, is
     * checked on the package with its namespace empty, as the CodeArtifact user guide writes its ARN
     * ({@code package/my_domain/my_repo/npm//react}): a grant on that ARN lets the request through, and one on the
     * package under a namespace does not.
     */
    @Test
    void aPackageWithNoNamespaceIsCheckedWithItsNamespaceEmpty() {
        String domain = "route-pypi-" + suffix();
        adminOf("codeartifact").queryParam("domain", domain).body("{}").post("/v1/domain").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).delete("/v1/domain"));
        adminOf("codeartifact").queryParam("domain", domain).queryParam("repository", "python").body("{}")
                .post("/v1/repository").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).queryParam("repository", "python")
                .delete("/v1/repository"));
        String packages = "arn:aws:codeartifact:us-east-1:" + ACCOUNT + ":package/" + domain + "/python/pypi/";
        String user = user("route-pypi");

        policy(user, allow("codeartifact:DescribePackage", packages + "scope/requests"));
        refused(describePackage(user, domain), "codeartifact:DescribePackage");
        policy(user, allow("codeartifact:DescribePackage", packages + "/requests"));
        // Past the check, CodeArtifact answers that the repository holds no such package.
        describePackage(user, domain).statusCode(404);
    }

    private ValidatableResponse describePackage(String user, String domain) {
        return as(user, "codeartifact").queryParam("domain", domain).queryParam("repository", "python")
                .queryParam("format", "pypi").queryParam("package", "requests").get("/v1/package").then();
    }

    /**
     * A request naming an AppConfig environment by its name, which Floci's AppConfig resolves to the environment, is
     * checked on that environment by its id, so a deny on the environment's ARN holds whichever the request names it by.
     */
    @Test
    void anAppConfigEnvironmentNamedByItsNameIsCheckedByItsId() {
        String application = adminOf("appconfig").body("{\"Name\":\"route-names-" + suffix() + "\"}")
                .post("/applications").then().statusCode(201).extract().path("Id");
        cleanup.register(() -> adminOf("appconfig").delete("/applications/" + application));
        String environment = adminOf("appconfig").body("{\"Name\":\"route-env\"}")
                .post("/applications/" + application + "/environments").then().statusCode(201).extract().path("Id");
        String user = user("route-env-names");
        policy(user, allow("appconfig:GetEnvironment", "*") + "," + deny("appconfig:GetEnvironment",
                "arn:aws:appconfig:us-east-1:" + ACCOUNT + ":application/" + application + "/environment/" + environment));

        refused(as(user, "appconfig").get("/applications/" + application + "/environments/" + environment).then(),
                "appconfig:GetEnvironment");
        refused(as(user, "appconfig").get("/applications/" + application + "/environments/route-env").then(),
                "appconfig:GetEnvironment");
    }

    /**
     * A PyPI package a request names by a name CodeArtifact normalizes ({@code Foo_Bar} is {@code foo-bar}) is checked
     * on the package by its normalized name, as AWS writes it in the ARN, so a deny on that ARN holds whichever spelling
     * the request gives.
     */
    @Test
    void aPackageNamedByAnUnnormalizedNameIsCheckedByItsNormalizedName() {
        String domain = "route-norm-" + suffix();
        adminOf("codeartifact").queryParam("domain", domain).body("{}").post("/v1/domain").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).delete("/v1/domain"));
        adminOf("codeartifact").queryParam("domain", domain).queryParam("repository", "python").body("{}")
                .post("/v1/repository").then().statusCode(200);
        cleanup.register(() -> adminOf("codeartifact").queryParam("domain", domain).queryParam("repository", "python")
                .delete("/v1/repository"));
        String user = user("route-norm");
        policy(user, allow("codeartifact:DescribePackage", "*") + "," + deny("codeartifact:DescribePackage",
                "arn:aws:codeartifact:us-east-1:" + ACCOUNT + ":package/" + domain + "/python/pypi//foo-bar"));

        refused(as(user, "codeartifact").queryParam("domain", domain).queryParam("repository", "python")
                .queryParam("format", "pypi").queryParam("package", "Foo_Bar").get("/v1/package").then(),
                "codeartifact:DescribePackage");
    }

    /** A JSON string holding the text, as a request body carries a policy document. */
    private static String quoted(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /** A CodeArtifact request of {@code account}'s root, whose access key is that account's id. */
    private static RequestSpecification codeArtifactOf(String account) {
        return given().header("Authorization", auth(account, "codeartifact")).contentType("application/json");
    }

    /**
     * Macie's {@code CreateMember} is checked on the account's members, {@code member/*}: nothing botocore or the
     * Service Reference says names the member it makes by its {@code account.accountId}, so a grant scoped to one
     * member does not reach it, a grant on the members lets the request reach Macie, which answers that this account
     * has no session, and a deny on them holds under an allow on everything.
     */
    @Test
    void macieCreateMemberIsCheckedOnTheAccountsMembers() {
        String user = user("route-macie-member");
        String members = "arn:aws:macie2:us-east-1:" + ACCOUNT + ":member/*";

        policy(user, allow("macie2:CreateMember", "arn:aws:macie2:us-east-1:" + ACCOUNT + ":member/111122223333"));
        refused(createMember(user, "111122223333", null), "macie2:CreateMember");

        policy(user, allow("macie2:CreateMember", members));
        createMember(user, "111122223333", null).statusCode(404);
        createMember(user, "444455556666", null).statusCode(404);

        policy(user, allow("macie2:CreateMember", "*") + "," + deny("macie2:CreateMember", members));
        refused(createMember(user, "111122223333", null), "macie2:CreateMember");
    }

    /**
     * A Macie {@code CreateMember} that carries tags also needs {@code macie2:TagResource} on the member it makes, and
     * a condition on {@code aws:RequestTag/<key>} sees those tags. One that carries none needs only its own action.
     */
    @Test
    void macieCreateMemberIsCheckedWithTheTagsItCarries() {
        String user = user("route-macie-tags");
        String member = "arn:aws:macie2:us-east-1:" + ACCOUNT + ":member/*";

        policy(user, allow("macie2:CreateMember", member));
        createMember(user, "111122223333", null).statusCode(404);
        refused(createMember(user, "111122223333", "blue"), "macie2:TagResource");

        policy(user, allow("macie2:CreateMember", member) + "," + allow("macie2:TagResource", member));
        createMember(user, "111122223333", "blue").statusCode(404);

        policy(user, allow("macie2:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"macie2:CreateMember\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"red\"}}}");
        refused(createMember(user, "111122223333", "red"), "macie2:CreateMember");
        createMember(user, "111122223333", "blue").statusCode(404);
    }

    /**
     * An OpenSearch request naming its domain in its path, or its ARN in its query, is checked on that domain, in
     * both API versions: a grant scoped to the domain lets the request reach OpenSearch, which has no such domain, a
     * request naming another domain is refused, and a deny on the domain holds under an allow on everything. A domain
     * a request's body gives where OpenSearch reads it from the query names nothing: {@code GetCompatibleVersions}
     * with the domain in its body alone, which OpenSearch answers with every version, is checked on {@code *}.
     */
    @Test
    void anOpenSearchRequestIsCheckedOnTheDomainItsPathOrQueryNames() {
        String user = user("route-domain");
        String domain = "route-domain-" + suffix();
        String arn = "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/" + domain;
        policy(user, allow("es:DescribeDomain", arn) + "," + allow("es:DescribeElasticsearchDomain", arn) + ","
                + allow("es:ListTags", arn) + "," + allow("es:GetCompatibleVersions", arn));
        as(user, "es").queryParam("domainName", domain).get("/2021-01-01/opensearch/compatibleVersions").then()
                .statusCode(409);
        refused(as(user, "es").body("{\"DomainName\":\"" + domain + "\"}").get("/2021-01-01/opensearch/compatibleVersions")
                .then(), "es:GetCompatibleVersions");
        as(user, "es").get("/2021-01-01/opensearch/domain/" + domain).then().statusCode(409);
        as(user, "es").get("/2015-01-01/es/domain/" + domain).then().statusCode(409);
        as(user, "es").queryParam("arn", arn).get("/2021-01-01/tags/").then().statusCode(not(403));
        refused(as(user, "es").get("/2021-01-01/opensearch/domain/other-" + domain).then(), "es:DescribeDomain");
        refused(as(user, "es").get("/2015-01-01/es/domain/other-" + domain).then(), "es:DescribeElasticsearchDomain");
        refused(as(user, "es").queryParam("arn", arn + "-other").get("/2021-01-01/tags/").then(), "es:ListTags");

        policy(user, allow("es:*", "*") + "," + deny("es:DescribeDomain", arn));
        refused(as(user, "es").get("/2021-01-01/opensearch/domain/" + domain).then(), "es:DescribeDomain");
        as(user, "es").get("/2021-01-01/opensearch/domain/other-" + domain).then().statusCode(409);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags OpenSearch holds on the domain a request names in its path,
     * as a tag call leaves them, so an allow on one team's tag lets the caller describe that team's domain and not
     * another's.
     */
    @Test
    void anOpenSearchResourceTagConditionReadsTheTagsOfTheDomain() {
        String tagged = openSearchDomain("web");
        String other = openSearchDomain("web");
        adminOf("es").body("{\"ARN\":\"arn:aws:es:us-east-1:" + ACCOUNT + ":domain/" + tagged
                + "\",\"TagList\":[{\"Key\":\"team\",\"Value\":\"data\"}]}").post("/2021-01-01/tags").then()
                .statusCode(200);
        String user = user("route-domain-tags");

        policy(user, onTeam("Allow", "es:DescribeDomain", "data"));
        request(user, "es", "GET", "/2021-01-01/opensearch/domain/" + tagged, null).statusCode(200);
        refused(request(user, "es", "GET", "/2021-01-01/opensearch/domain/" + other, null), "es:DescribeDomain");
    }

    /** The name of an OpenSearch domain an administrator creates tagged with the team, deleted after the test. */
    private String openSearchDomain(String team) {
        String name = "route-tags-" + suffix();
        adminOf("es").body("{\"DomainName\":\"" + name + "\",\"EngineVersion\":\"OpenSearch_2.11\",\"TagList\":"
                + "[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]}").post("/2021-01-01/opensearch/domain").then()
                .statusCode(200);
        cleanup.register(() -> adminOf("es").delete("/2021-01-01/opensearch/domain/" + name));
        return name;
    }

    /**
     * An Access Analyzer request naming its analyzer, in its path or its body, is checked on that analyzer, the ARN
     * Access Analyzer gives it: a caller with no grant is refused, a grant scoped to the analyzer lets
     * {@code GetAnalyzer} read it and {@code CreateAnalyzer} reach its validation of the type, a request naming
     * another analyzer is refused, a deny on the analyzer holds under an allow on everything, and that allow lets
     * {@code DeleteAnalyzer} delete it.
     */
    @Test
    void anAccessAnalyzerRequestIsCheckedOnTheAnalyzerItsPathOrBodyNames() {
        String user = user("route-analyzer");
        String analyzer = "route-analyzer-" + suffix();
        String arn = "arn:aws:access-analyzer:us-east-1:" + ACCOUNT + ":analyzer/" + analyzer;
        refused(as(user, "access-analyzer").get("/analyzer/" + analyzer).then(), "access-analyzer:GetAnalyzer");
        accessAnalyzer().body("{\"analyzerName\":\"" + analyzer + "\",\"type\":\"ORGANIZATION\"}").put("/analyzer")
                .then().statusCode(200).body("arn", equalTo(arn));
        cleanup.register(() -> accessAnalyzer().delete("/analyzer/" + analyzer));

        policy(user, allow("access-analyzer:GetAnalyzer", arn) + "," + allow("access-analyzer:DeleteAnalyzer", arn)
                + "," + allow("access-analyzer:CreateAnalyzer", arn));
        as(user, "access-analyzer").get("/analyzer/" + analyzer).then().statusCode(200)
                .body("analyzer.arn", equalTo(arn));
        as(user, "access-analyzer").body(createAnalyzer(analyzer)).put("/analyzer").then().statusCode(400)
                .body(containsString("ValidationException"));
        refused(as(user, "access-analyzer").get("/analyzer/other-" + analyzer).then(), "access-analyzer:GetAnalyzer");
        refused(as(user, "access-analyzer").delete("/analyzer/other-" + analyzer).then(),
                "access-analyzer:DeleteAnalyzer");
        refused(as(user, "access-analyzer").body(createAnalyzer("other-" + analyzer)).put("/analyzer").then(),
                "access-analyzer:CreateAnalyzer");

        policy(user, allow("access-analyzer:*", "*") + "," + deny("access-analyzer:GetAnalyzer", arn));
        refused(as(user, "access-analyzer").get("/analyzer/" + analyzer).then(), "access-analyzer:GetAnalyzer");
        as(user, "access-analyzer").get("/analyzer/other-" + analyzer).then().statusCode(404);
        as(user, "access-analyzer").delete("/analyzer/" + analyzer).then().statusCode(200);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Access Analyzer holds on the analyzer a request names in its
     * path, the ones it was created with, so an allow on one team's tag lets the caller read that team's analyzer and
     * not another's.
     */
    @Test
    void anAccessAnalyzerResourceTagConditionReadsTheTagsOfTheAnalyzer() {
        String tagged = analyzer("data");
        String other = analyzer("web");
        String user = user("route-analyzer-tags");

        policy(user, onTeam("Allow", "access-analyzer:GetAnalyzer", "data"));
        as(user, "access-analyzer").get("/analyzer/" + tagged).then().statusCode(200);
        refused(as(user, "access-analyzer").get("/analyzer/" + other).then(), "access-analyzer:GetAnalyzer");
    }

    /** The name of an organization analyzer an administrator creates tagged with the team, deleted after the test. */
    private String analyzer(String team) {
        String name = "route-tags-" + suffix();
        accessAnalyzer().body("{\"analyzerName\":\"" + name + "\",\"type\":\"ORGANIZATION\",\"tags\":{\"team\":\""
                + team + "\"}}").put("/analyzer").then().statusCode(200);
        cleanup.register(() -> accessAnalyzer().delete("/analyzer/" + name));
        return name;
    }

    /**
     * A Security Hub request is checked on the caller's hub in the Region it is signed for, {@code hub/default}, the
     * ARN Security Hub gives it, or on the hub its {@code HubArn} names: a caller with no grant is refused, a grant
     * scoped to the hub lets {@code DescribeStandards} through and {@code DescribeHub} reach Security Hub, which is
     * not enabled there, with or without the hub's ARN, a request naming or signed for another Region's hub is
     * refused, and a deny on the hub holds under an allow on everything.
     */
    @Test
    void aSecurityHubRequestIsCheckedOnTheHub() {
        String user = user("route-hub");
        String region = "eu-west-3";
        String hub = "arn:aws:securityhub:" + region + ":" + ACCOUNT + ":hub/default";
        String otherHub = "arn:aws:securityhub:us-west-2:" + ACCOUNT + ":hub/default";
        refused(as(user, region, "securityhub").get("/standards").then(), "securityhub:DescribeStandards");
        refused(as(user, region, "securityhub").body("{}").post("/accounts").then(), "securityhub:EnableSecurityHub");

        policy(user, allow("securityhub:DescribeStandards", hub) + "," + allow("securityhub:DescribeHub", hub));
        as(user, region, "securityhub").get("/standards").then().statusCode(200);
        as(user, region, "securityhub").get("/accounts").then().statusCode(404)
                .body(containsString("ResourceNotFoundException"));
        as(user, region, "securityhub").queryParam("HubArn", hub).get("/accounts").then().statusCode(404)
                .body(containsString("ResourceNotFoundException"));
        refused(as(user, region, "securityhub").queryParam("HubArn", otherHub).get("/accounts").then(),
                "securityhub:DescribeHub");
        refused(as(user, "us-west-2", "securityhub").get("/standards").then(), "securityhub:DescribeStandards");

        policy(user, allow("securityhub:*", "*") + "," + deny("securityhub:DescribeStandards", hub));
        refused(as(user, region, "securityhub").get("/standards").then(), "securityhub:DescribeStandards");
        as(user, "us-west-2", "securityhub").get("/standards").then().statusCode(200);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Security Hub holds on the hub a request names, as TagResource
     * leaves them, so an allow on one team's tag lets the caller describe that team's hub and not another's. An
     * account has one hub a Region, so the two are in two Regions.
     */
    @Test
    void aSecurityHubResourceTagConditionReadsTheTagsOfTheHub() {
        String taggedRegion = "ca-central-1";
        String otherRegion = "sa-east-1";
        securityHub(taggedRegion, "web");
        securityHub(otherRegion, "web");
        String taggedHub = "arn:aws:securityhub:" + taggedRegion + ":" + ACCOUNT + ":hub/default";
        given().header("Authorization", auth(ADMIN, taggedRegion, "securityhub")).contentType("application/json")
                .body("{\"Tags\":{\"team\":\"data\"}}")
                .post("/tags/{arn}", taggedHub).then().statusCode(200);
        String user = user("route-hub-tags");

        policy(user, onTeam("Allow", "securityhub:DescribeHub", "data"));
        as(user, taggedRegion, "securityhub").get("/accounts").then().statusCode(200);
        refused(as(user, otherRegion, "securityhub").get("/accounts").then(), "securityhub:DescribeHub");
    }

    /**
     * Security Hub enabled for the administrator in {@code region}, its hub tagged with the team. Floci serves no
     * DisableSecurityHub, so each Region a test enables it in is one no other test uses.
     */
    private void securityHub(String region, String team) {
        given().header("Authorization", auth(ADMIN, region, "securityhub")).contentType("application/json")
                .body("{\"EnableDefaultStandards\":false,\"Tags\":{\"team\":\"" + team + "\"}}").post("/accounts")
                .then().statusCode(200);
    }

    /**
     * A GuardDuty request naming its detector in its path is checked on that detector, the ARN GuardDuty gives it,
     * and one naming none as its action on {@code *}: a caller with no grant is refused, a grant scoped to the
     * detector lets {@code GetDetector} read it, a request naming another detector is refused, and a deny on the
     * detector holds under an allow on everything.
     */
    @Test
    void aGuardDutyRequestIsCheckedOnTheDetectorItsPathNames() {
        String user = user("route-detector");
        String region = "eu-west-3";
        refused(as(user, region, "guardduty").get("/detector").then(), "guardduty:ListDetectors");
        String detector = guardDutyDetector(region, null);
        String arn = "arn:aws:guardduty:" + region + ":" + ACCOUNT + ":detector/" + detector;
        refused(as(user, region, "guardduty").get("/detector/" + detector).then(), "guardduty:GetDetector");

        policy(user, allow("guardduty:GetDetector", arn));
        as(user, region, "guardduty").get("/detector/" + detector).then().statusCode(200)
                .body("status", equalTo("ENABLED"));
        refused(as(user, region, "guardduty").get("/detector/other" + detector).then(), "guardduty:GetDetector");
        refused(as(user, region, "guardduty").get("/detector").then(), "guardduty:ListDetectors");

        policy(user, allow("guardduty:*", "*") + "," + deny("guardduty:GetDetector", arn));
        refused(as(user, region, "guardduty").get("/detector/" + detector).then(), "guardduty:GetDetector");
        as(user, region, "guardduty").get("/detector").then().statusCode(200);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags GuardDuty holds on the detector a request names, as
     * TagResource leaves them, so an allow on one team's tag lets the caller read that team's detector and not
     * another's. An account has one detector a Region, so the two are in two Regions.
     */
    @Test
    void aGuardDutyResourceTagConditionReadsTheTagsOfTheDetector() {
        String taggedRegion = "eu-north-1";
        String otherRegion = "eu-south-2";
        String tagged = guardDutyDetector(taggedRegion, "web");
        String other = guardDutyDetector(otherRegion, "web");
        String taggedArn = "arn:aws:guardduty:" + taggedRegion + ":" + ACCOUNT + ":detector/" + tagged;
        given().header("Authorization", auth(ADMIN, taggedRegion, "guardduty")).contentType("application/json")
                .body("{\"tags\":{\"team\":\"data\"}}")
                .post("/tags/{arn}", taggedArn).then().statusCode(204);
        String user = user("route-detector-tags");

        policy(user, onTeam("Allow", "guardduty:GetDetector", "data"));
        as(user, taggedRegion, "guardduty").get("/detector/" + tagged).then().statusCode(200);
        refused(as(user, otherRegion, "guardduty").get("/detector/" + other).then(), "guardduty:GetDetector");
    }

    /**
     * The id of a detector an administrator creates in {@code region}, tagged with the team if one is given, deleted
     * after the test.
     */
    private String guardDutyDetector(String region, String team) {
        String detector = given().header("Authorization", auth(ADMIN, region, "guardduty"))
                .contentType("application/json")
                .body("{\"enable\":true" + (team == null ? "" : ",\"tags\":{\"team\":\"" + team + "\"}") + "}")
                .post("/detector").then().statusCode(200).extract().path("detectorId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, region, "guardduty"))
                .delete("/detector/" + detector));
        return detector;
    }

    /**
     * A GuardDuty malware protection plan request, which GuardDutyRouteFilter moves onto {@code /_guardduty}, is
     * checked as the model's route for it, on the plan its path names, and so is one sent to {@code /_guardduty}
     * itself: a caller with no grant is refused before a plan is created, a grant scoped to the plan lets
     * {@code GetMalwareProtectionPlan} read it and refuses another, and a deny on the plan keeps it from being
     * deleted under an allow on everything.
     */
    @Test
    void aGuardDutyMalwareProtectionPlanRequestIsCheckedOnThePlanItsPathNames() {
        String user = user("route-plan");
        String region = "eu-west-3";
        String plan = "{\"role\":\"arn:aws:iam::" + ACCOUNT + ":role/malware-scan\","
                + "\"protectedResource\":{\"s3Bucket\":{\"bucketName\":\"route-plan-" + suffix() + "\"}}}";
        refused(as(user, region, "guardduty").body(plan).post("/malware-protection-plan").then(),
                "guardduty:CreateMalwareProtectionPlan");
        refused(as(user, region, "guardduty").get("/malware-protection-plan").then(),
                "guardduty:ListMalwareProtectionPlans");
        // GuardDuty refuses a second plan for one bucket, so this create also shows the refused one made none.
        String id = given().header("Authorization", auth(ADMIN, region, "guardduty"))
                .contentType("application/json").body(plan).post("/malware-protection-plan")
                .then().statusCode(200).extract().path("malwareProtectionPlanId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, region, "guardduty"))
                .delete("/malware-protection-plan/" + id));
        String arn = "arn:aws:guardduty:" + region + ":" + ACCOUNT + ":malware-protection-plan/" + id;
        refused(as(user, region, "guardduty").get("/malware-protection-plan/" + id).then(),
                "guardduty:GetMalwareProtectionPlan");
        refused(as(user, region, "guardduty").get("/_guardduty/malware-protection-plan/" + id).then(),
                "guardduty:GetMalwareProtectionPlan");

        policy(user, allow("guardduty:GetMalwareProtectionPlan", arn));
        as(user, region, "guardduty").get("/malware-protection-plan/" + id).then().statusCode(200)
                .body("arn", equalTo(arn));
        as(user, region, "guardduty").get("/_guardduty/malware-protection-plan/" + id).then().statusCode(200)
                .body("arn", equalTo(arn));
        refused(as(user, region, "guardduty").get("/malware-protection-plan/other" + id).then(),
                "guardduty:GetMalwareProtectionPlan");

        policy(user, allow("guardduty:*", "*") + "," + deny("guardduty:DeleteMalwareProtectionPlan", arn));
        refused(as(user, region, "guardduty").delete("/malware-protection-plan/" + id).then(),
                "guardduty:DeleteMalwareProtectionPlan");
        as(user, region, "guardduty").get("/malware-protection-plan/" + id).then().statusCode(200);
    }

    /**
     * A segment ending in a matrix parameter, which the router ignores, is checked as the route it reaches, on the
     * resource its path names: the routed path carries no matrix parameter, so the route matches and the ARN is the
     * named resource's, and a grant scoped to it lets the request through while a caller with none is refused.
     */
    @Test
    void aMatrixParameterLeavesARouteCheckedOnTheResourceItNames() {
        String scheduler = user("route-matrix-scheduler");
        String lambda = user("route-matrix-lambda");
        String nobody = user("route-matrix-nobody");
        policy(scheduler, allow("scheduler:GetScheduleGroup",
                "arn:aws:scheduler:us-east-1:" + ACCOUNT + ":schedule-group/default"));
        policy(lambda, allow("lambda:GetFunction", "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:route-matrix-fn"));
        for (String path : new String[]{"/schedule-groups;ignored=yes/default", "/schedule-groups/default;ignored=yes"}) {
            as(scheduler, "scheduler").urlEncodingEnabled(false).get(path).then().statusCode(200);
            refused(as(nobody, "scheduler").urlEncodingEnabled(false).get(path).then(), "scheduler:GetScheduleGroup");
        }
        for (String path : new String[]{"/2015-03-31/functions;ignored=yes/route-matrix-fn",
                "/2015-03-31/functions/route-matrix-fn;ignored=yes"}) {
            as(lambda, "lambda").urlEncodingEnabled(false).get(path).then().statusCode(404);
            refused(as(nobody, "lambda").urlEncodingEnabled(false).get(path).then(), "lambda:GetFunction");
        }
    }

    @Test
    void fisRamOamResourceExplorerAccountAndControlCatalogAreCheckedByTheirRoutes() {
        String user = user("route-governance");

        checkedAs(user, "account", "POST", "/getAlternateContact", "{\"AlternateContactType\":\"BILLING\"}",
                "account:GetAlternateContact");
        checkedAs(user, "account", "POST", "/getContactInformation", "{}", "account:GetContactInformation");
        checkedAs(user, "account", "POST", "/putContactInformation", "{}", "account:PutContactInformation");
        checkedAs(user, "account", "POST", "/sendPhoneNumberVerification", "{}",
                "account:SendPhoneNumberVerification");
        checkedAs(user, "account", "POST", "/verifyPhoneNumber", "{\"Otp\":\"123456\"}", "account:VerifyPhoneNumber");
        checkedAs(user, "account", "POST", "/getAccountInformation", "{}", "account:GetAccountInformation");
        checkedAs(user, "account", "POST", "/putAccountName", "{}", "account:PutAccountName");
        checkedAs(user, "controlcatalog", "POST", "/list-controls", "{}", "controlcatalog:ListControls");
        checkedAs(user, "fis", "GET", "/experimentTemplates", null, "fis:ListExperimentTemplates");
        checkedAs(user, "oam", "POST", "/ListSinks", "{}", "oam:ListSinks");
        checkedAs(user, "ram", "POST", "/getresourceshares", "{\"resourceOwner\":\"SELF\"}", "ram:GetResourceShares");
        checkedAs(user, "resource-explorer-2", "POST", "/ListViews", "{}", "resource-explorer-2:ListViews");
    }

    @Test
    void resourceExplorerRoutesItsFilterMovesOffSharedPathsAreChecked() {
        String user = user("route-re2-moved");

        checkedAs(user, "resource-explorer-2", "POST", "/ListIndexes", "{}", "resource-explorer-2:ListIndexes");
        // AWS authorizes ListResources as Search.
        checkedAs(user, "resource-explorer-2", "POST", "/ListResources", "{}", "resource-explorer-2:Search");
    }

    @Test
    void sharedTagRoutesAreCheckedForFisAndResourceExplorerOnBothPaths() {
        String user = user("route-shared-tags");
        String template = encoded("arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment-template/EXTabsent");
        String view = encoded("arn:aws:resource-explorer-2:us-east-1:" + ACCOUNT + ":view/absent/1");

        checkedAs(user, "fis", "GET", "/tags/" + template, null, "fis:ListTagsForResource");
        policy(user, allow("sts:GetCallerIdentity", "*"));
        checkedAs(user, "fis", "GET", "/tags?resourceArn=" + template, null, "fis:ListTagsForResource");
        checkedAs(user, "resource-explorer-2", "GET", "/tags/" + view, null, "resource-explorer-2:ListTagsForResource");
        policy(user, allow("sts:GetCallerIdentity", "*"));
        checkedAs(user, "resource-explorer-2", "GET", "/tags?resourceArn=" + view, null,
                "resource-explorer-2:ListTagsForResource");
    }

    @Test
    void accountIsCheckedOnTheAccountARequestActsOn() {
        String user = user("route-account");
        String own = "{\"AlternateContactType\":\"BILLING\"}";
        String member = "{\"AccountId\":\"111122223333\",\"AlternateContactType\":\"BILLING\"}";
        String action = "account:GetAlternateContact";

        policy(user, allow(action, "arn:aws:account::" + ACCOUNT + ":account"));
        request(user, "account", "POST", "/getAlternateContact", own).statusCode(404);
        refused(request(user, "account", "POST", "/getAlternateContact", member), action);

        policy(user, allow(action, "arn:aws:account::*:account/o-*/111122223333"));
        // Past the check: the caller is in no organization, which Account Management refuses itself.
        request(user, "account", "POST", "/getAlternateContact", member)
                .statusCode(403).body(containsString("The specified account"));
        refused(request(user, "account", "POST", "/getAlternateContact", own), action);
    }

    @Test
    void accountIsCheckedOnTheMemberAccountOfTheCallersOrganization() {
        OrganizationsRequests.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> OrganizationsRequests.request(MANAGEMENT, "DeleteOrganization", "{}")
                .when().post("/").then().statusCode(200));
        String organization = OrganizationsRequests.request(MANAGEMENT, "DescribeOrganization", "{}")
                .when().post("/").then().statusCode(200).extract().path("Organization.Id");
        String member = OrganizationsRequests.request(MANAGEMENT, "CreateAccount",
                        "{\"Email\":\"route-contact@example.com\",\"AccountName\":\"RouteContact\"}")
                .when().post("/").then().statusCode(200).extract().path("CreateAccountStatus.AccountId");
        cleanup.register(() -> OrganizationsRequests.request(MANAGEMENT, "RemoveAccountFromOrganization",
                "{\"AccountId\":\"" + member + "\"}").when().post("/").then().statusCode(200));
        OrganizationsRequests.request(MANAGEMENT, "EnableAWSServiceAccess",
                        "{\"ServicePrincipal\":\"account.amazonaws.com\"}")
                .when().post("/").then().statusCode(200);
        String userName = "route-account-member-" + suffix();
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(MANAGEMENT, "iam"),
                userName).accessKeyId();
        String action = "account:GetAlternateContact";
        String memberArn = "arn:aws:account::" + MANAGEMENT + ":account/" + organization + "/" + member;
        String body = "{\"AccountId\":\"" + member + "\",\"AlternateContactType\":\"BILLING\"}";
        Consumer<String> policy = statements -> EnforcementFixtures.putUserPolicy(baseUri.getPort(),
                auth(MANAGEMENT, "iam"), userName, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");

        // The member account's own ARN, its organization and management account the ones the caller's organization has.
        policy.accept(allow(action, memberArn));
        given().header("Authorization", auth(accessKeyId, "account")).contentType("application/json").body(body)
                .post("/getAlternateContact").then().statusCode(404);
        policy.accept(allow(action, "arn:aws:account::" + MANAGEMENT + ":account/o-other00000/" + member));
        refused(given().header("Authorization", auth(accessKeyId, "account")).contentType("application/json")
                .body(body).post("/getAlternateContact").then(), action);
        policy.accept(allow(action, "*") + "," + deny(action, memberArn));
        refused(given().header("Authorization", auth(accessKeyId, "account")).contentType("application/json")
                .body(body).post("/getAlternateContact").then(), action);
    }

    @Test
    void controlCatalogIsCheckedOnTheControlItNames() {
        String user = user("route-control");
        String control = "arn:aws:controlcatalog:::control/" + "a".repeat(34);
        String other = "arn:aws:controlcatalog:::control/" + "b".repeat(34);

        policy(user, allow("controlcatalog:GetControl", control));
        request(user, "controlcatalog", "POST", "/get-control", "{\"ControlArn\":\"" + control + "\"}").statusCode(404);
        refused(request(user, "controlcatalog", "POST", "/get-control", "{\"ControlArn\":\"" + other + "\"}"),
                "controlcatalog:GetControl");
    }

    @Test
    void fisIsCheckedOnTheTemplateItsPathNames() {
        String id = fisTemplate(null);
        String arn = fisTemplateArn(id);
        String user = user("route-fis");

        policy(user, allow("fis:GetExperimentTemplate", arn));
        request(user, "fis", "GET", "/experimentTemplates/" + id, null)
                .statusCode(200).body("experimentTemplate.arn", equalTo(arn));
        refused(request(user, "fis", "GET", "/experimentTemplates/EXTother", null), "fis:GetExperimentTemplate");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags AWS FIS holds on the experiment template a request names,
     * as TagResource leaves them, so an allow on one team's tag lets the caller read that team's template and not
     * another's.
     */
    @Test
    void aFisResourceTagConditionReadsTheTagsOfTheTemplate() {
        String tagged = fisTemplate("{\"team\":\"web\"}");
        String other = fisTemplate("{\"team\":\"web\"}");
        adminOf("fis").body("{\"tags\":{\"team\":\"data\"}}").post("/tags/" + fisTemplateArn(tagged))
                .then().statusCode(200);
        String user = user("route-fis-tags");

        policy(user, onTeam("Allow", "fis:GetExperimentTemplate", "data"));
        request(user, "fis", "GET", "/experimentTemplates/" + tagged, null).statusCode(200);
        refused(request(user, "fis", "GET", "/experimentTemplates/" + other, null), "fis:GetExperimentTemplate");
    }

    /** The id of an experiment template an administrator creates, with the {@code tags} JSON object if any. */
    private String fisTemplate(String tags) {
        String template = "{\"clientToken\":\"" + suffix() + "\",\"description\":\"d\",\"roleArn\":\"arn:aws:iam::"
                + ACCOUNT + ":role/fis\",\"stopConditions\":[{\"source\":\"none\"}],\"targets\":{},\"actions\":"
                + "{\"wait\":{\"actionId\":\"aws:fis:wait\",\"parameters\":{\"duration\":\"PT1M\"}}}"
                + (tags == null ? "" : ",\"tags\":" + tags) + "}";
        String id = adminOf("fis").body(template).post("/experimentTemplates")
                .then().statusCode(200).extract().path("experimentTemplate.id");
        cleanup.register(() -> adminOf("fis").delete("/experimentTemplates/" + id));
        return id;
    }

    private static String fisTemplateArn(String id) {
        return "arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment-template/" + id;
    }

    @Test
    void fisSafetyLeverUpdateIsCheckedOnTheLever() {
        String user = user("route-lever");
        String action = "fis:UpdateSafetyLeverState";
        String body = "{\"state\":{\"status\":\"disengaged\",\"reason\":\"route test\"}}";

        policy(user, allow(action, "arn:aws:fis:us-east-1:" + ACCOUNT + ":safety-lever/default"));
        request(user, "fis", "PATCH", "/safetyLevers/default/state", body).statusCode(200);
        policy(user, allow(action, "arn:aws:fis:us-east-1:" + ACCOUNT + ":safety-lever/other"));
        refused(request(user, "fis", "PATCH", "/safetyLevers/default/state", body), action);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags OAM holds on the sink a request names: an allow on the team
     * the sink is tagged with lets the caller read it, one on another team does not, and a deny on its team holds
     * against an allow on every resource. A Region holds one sink, so the one sink answers each policy.
     */
    @Test
    void anOamResourceTagConditionReadsTheTagsOfTheSink() {
        String sink = oamSink("{\"team\":\"data\"}");
        String user = user("route-oam-tags");
        String getSink = "{\"Identifier\":\"" + sink + "\"}";

        policy(user, onTeam("Allow", "oam:GetSink", "data"));
        request(user, "oam", "POST", "/GetSink", getSink).statusCode(200);
        policy(user, onTeam("Allow", "oam:GetSink", "web"));
        refused(request(user, "oam", "POST", "/GetSink", getSink), "oam:GetSink");
        policy(user, allow("oam:GetSink", "*") + "," + onTeam("Deny", "oam:GetSink", "data"));
        refused(request(user, "oam", "POST", "/GetSink", getSink), "oam:GetSink");
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags EMR on EKS holds on the job template a request names, those
     * it was created with (TagResource takes only virtual clusters, job runs and managed endpoints), so an allow on one
     * team's tag lets the caller read that team's template and not another's.
     */
    @Test
    void anEmrContainersResourceTagConditionReadsTheTagsOfTheJobTemplate() {
        String tagged = emrContainersJobTemplate("data");
        String other = emrContainersJobTemplate("web");
        String user = user("route-emrc-tags");

        policy(user, onTeam("Allow", "emr-containers:DescribeJobTemplate", "data"));
        request(user, "emr-containers", "GET", "/jobtemplates/" + tagged, null).statusCode(200);
        refused(request(user, "emr-containers", "GET", "/jobtemplates/" + other, null),
                "emr-containers:DescribeJobTemplate");
    }

    /** The id of an EMR on EKS job template an administrator creates, tagged with {@code team}, deleted after. */
    private String emrContainersJobTemplate(String team) {
        String body = "{\"name\":\"route-template-" + suffix() + "\",\"clientToken\":\"" + suffix()
                + "\",\"tags\":{\"team\":\"" + team + "\"},\"jobTemplateData\":{\"executionRoleArn\":\"arn:aws:iam::"
                + ACCOUNT + ":role/emr-job\",\"releaseLabel\":\"emr-7.5.0-latest\",\"jobDriver\":"
                + "{\"sparkSubmitJobDriver\":{\"entryPoint\":\"s3://bucket/pi.py\"}}}}";
        String id = adminOf("emr-containers").body(body).post("/jobtemplates").then().statusCode(200).extract()
                .path("id");
        cleanup.register(() -> adminOf("emr-containers").delete("/jobtemplates/" + id).then().statusCode(200));
        return id;
    }

    /** A statement with {@code effect} on {@code action} for every resource whose {@code team} tag is the one given. */
    /**
     * A Backup route is checked on the backup vault or the backup plan it names, by the name or the id its path gives,
     * an {@code aws:ResourceTag} condition reads the tags Backup holds on it, and a vault created with tags needs
     * {@code backup:TagResource}.
     */
    @Test
    void aBackupRouteIsCheckedOnTheVaultOrPlanItNames() {
        String user = user("route-backup");
        String tagged = backupVault("route-vault-" + suffix(), "data");
        String other = backupVault("route-vault-" + suffix(), "web");
        String prefix = "arn:aws:backup:us-east-1:" + ACCOUNT + ":";

        policy(user, allow("backup:DescribeBackupVault", prefix + "backup-vault:" + tagged));
        request(user, "backup", "GET", "/backup-vaults/" + tagged, null).statusCode(200);
        refused(request(user, "backup", "GET", "/backup-vaults/" + other, null), "backup:DescribeBackupVault");
        policy(user, onTeam("Allow", "backup:DescribeBackupVault", "data"));
        request(user, "backup", "GET", "/backup-vaults/" + tagged, null).statusCode(200);
        refused(request(user, "backup", "GET", "/backup-vaults/" + other, null), "backup:DescribeBackupVault");
        // Backup untags on POST /untag/{arn}, so the shared DELETE /tags/{arn}, which no Backup operation is and so no
        // action checks, is refused before it reaches the vault's tags.
        String vaultTags = "/tags/" + encoded(prefix + "backup-vault:" + tagged);
        request(user, "backup", "DELETE", vaultTags + "?tagKeys=team", null).statusCode(405)
                .body(containsString("MethodNotAllowedException"));
        adminOf("backup").urlEncodingEnabled(false).get(vaultTags).then().statusCode(200)
                .body("Tags.team", equalTo("data"));

        String plan = backupPlan(tagged, "data");
        String otherPlan = backupPlan(tagged, "web");
        policy(user, allow("backup:GetBackupPlan", prefix + "backup-plan:" + plan));
        request(user, "backup", "GET", "/backup/plans/" + plan + "/", null).statusCode(200);
        refused(request(user, "backup", "GET", "/backup/plans/" + otherPlan + "/", null), "backup:GetBackupPlan");
        policy(user, onTeam("Allow", "backup:GetBackupPlan", "data"));
        request(user, "backup", "GET", "/backup/plans/" + plan + "/", null).statusCode(200);
        refused(request(user, "backup", "GET", "/backup/plans/" + otherPlan + "/", null), "backup:GetBackupPlan");

        String made = "route-vault-" + suffix();
        cleanup.register(() -> adminOf("backup").delete("/backup-vaults/" + made));
        policy(user, allow("backup:CreateBackupVault", "*"));
        refused(request(user, "backup", "PUT", "/backup-vaults/" + made, "{\"BackupVaultTags\":{\"team\":\"data\"}}"),
                "backup:TagResource");
        policy(user, allow("backup:CreateBackupVault", "*") + "," + allow("backup:TagResource", "*"));
        request(user, "backup", "PUT", "/backup-vaults/" + made, "{\"BackupVaultTags\":{\"team\":\"data\"}}")
                .statusCode(200);
    }

    /** A backup vault an administrator creates, tagged with {@code team}; its name. */
    private String backupVault(String name, String team) {
        adminOf("backup").body("{\"BackupVaultTags\":{\"team\":\"" + team + "\"}}").put("/backup-vaults/" + name)
                .then().statusCode(200);
        cleanup.register(() -> adminOf("backup").delete("/backup-vaults/" + name));
        return name;
    }

    /** A backup plan an administrator creates into {@code vault}, tagged with {@code team}; its id. */
    private String backupPlan(String vault, String team) {
        String id = adminOf("backup").body("{\"BackupPlan\":{\"BackupPlanName\":\"route-plan-" + suffix()
                + "\",\"Rules\":[{\"RuleName\":\"daily\",\"TargetBackupVaultName\":\"" + vault + "\"}]},"
                + "\"BackupPlanTags\":{\"team\":\"" + team + "\"}}").put("/backup/plans/").then().statusCode(200)
                .extract().path("BackupPlanId");
        cleanup.register(() -> adminOf("backup").delete("/backup/plans/" + id));
        return id;
    }

    private static String onTeam(String effect, String action, String team) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"" + team + "\"}}}";
    }

    /** The ARN of a sink an administrator creates with the {@code tags} JSON object, deleted after the test. */
    private String oamSink(String tags) {
        String sink = adminOf("oam").body("{\"Name\":\"route-sink-" + suffix() + "\",\"Tags\":" + tags + "}")
                .post("/CreateSink").then().statusCode(200).extract().path("Arn");
        cleanup.register(() -> adminOf("oam").body("{\"Identifier\":\"" + sink + "\"}").post("/DeleteSink"));
        return sink;
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags Resource Explorer holds on the view a request names, so an
     * allow on one team's tag lets the caller read that team's view and not another's.
     */
    @Test
    void aResourceExplorerResourceTagConditionReadsTheTagsOfTheView() {
        String tagged = taggedView("data");
        String other = taggedView("web");
        String user = user("route-view-tags");

        policy(user, onTeam("Allow", "resource-explorer-2:GetView", "data"));
        request(user, "resource-explorer-2", "POST", "/GetView", "{\"ViewArn\":\"" + tagged + "\"}").statusCode(200);
        refused(request(user, "resource-explorer-2", "POST", "/GetView", "{\"ViewArn\":\"" + other + "\"}"),
                "resource-explorer-2:GetView");
    }

    /** The ARN of a Resource Explorer view an administrator creates tagged with the team, deleted after the test. */
    private String taggedView(String team) {
        String view = adminOf("resource-explorer-2").body("{\"ViewName\":\"route-view-" + suffix()
                        + "\",\"Tags\":{\"team\":\"" + team + "\"}}").post("/CreateView")
                .then().statusCode(200).extract().path("View.ViewArn");
        cleanup.register(() -> adminOf("resource-explorer-2").body("{\"ViewArn\":\"" + view + "\"}")
                .post("/DeleteView"));
        return view;
    }

    @Test
    void oamIsCheckedOnTheArnItsIdentifiersHold() {
        String sink = oamSink("{}");
        String link = "arn:aws:oam:us-east-1:" + ACCOUNT + ":link/absent";
        String other = "arn:aws:oam:us-east-1:" + ACCOUNT + ":sink/other";
        String user = user("route-oam");

        policy(user, allow("oam:GetSink", sink));
        request(user, "oam", "POST", "/GetSink", "{\"Identifier\":\"" + sink + "\"}")
                .statusCode(200).body("Arn", equalTo(sink));
        refused(request(user, "oam", "POST", "/GetSink", "{\"Identifier\":\"" + other + "\"}"), "oam:GetSink");

        policy(user, allow("oam:GetSinkPolicy", sink));
        request(user, "oam", "POST", "/GetSinkPolicy", "{\"SinkIdentifier\":\"" + sink + "\"}").statusCode(not(403));
        refused(request(user, "oam", "POST", "/GetSinkPolicy", "{\"SinkIdentifier\":\"" + other + "\"}"),
                "oam:GetSinkPolicy");

        policy(user, allow("oam:GetLink", link));
        request(user, "oam", "POST", "/GetLink", "{\"Identifier\":\"" + link + "\"}").statusCode(404);
        refused(request(user, "oam", "POST", "/GetLink", "{\"Identifier\":\"" + link + "x\"}"), "oam:GetLink");
    }

    @Test
    void anApiGatewayV2TagRouteIsCheckedOnAnArnSentWithItsSlashesUnencoded() {
        // The controller takes /v2/tags/{resourceArn: .+}, so the request is the model's route on the ARN the router
        // took whole.
        String user = user("route-apigwv2-tags");
        checkedAs(user, "apigateway", "GET", "/v2/tags/arn:aws:apigateway:us-east-1::/apis/route-api", null,
                "apigateway:GET");
    }

    @Test
    void oamTagRoutesAreCheckedOnTheArnTheyName() {
        String sink = "arn:aws:oam:us-east-1:" + ACCOUNT + ":sink/allowed";
        String other = "arn:aws:oam:us-east-1:" + ACCOUNT + ":sink/other";
        String user = user("route-oam-tags");
        String tags = "{\"Tags\":{\"team\":\"red\"}}";

        // OAM's tag routes are /tags/{ResourceArn}, the sink's slash encoded as an SDK sends it.
        policy(user, allow("oam:TagResource", sink) + "," + allow("oam:ListTagsForResource", sink) + ","
                + allow("oam:UntagResource", sink));
        request(user, "oam", "PUT", "/tags/" + encoded(sink), tags).statusCode(not(403));
        request(user, "oam", "GET", "/tags/" + encoded(sink), null).statusCode(not(403));
        request(user, "oam", "DELETE", "/tags/" + encoded(sink) + "?tagKeys=team", null).statusCode(not(403));
        refused(request(user, "oam", "PUT", "/tags/" + encoded(other), tags), "oam:TagResource");
        refused(request(user, "oam", "GET", "/tags/" + encoded(other), null), "oam:ListTagsForResource");
        refused(request(user, "oam", "DELETE", "/tags/" + encoded(other) + "?tagKeys=team", null),
                "oam:UntagResource");
    }

    @Test
    void ramIsCheckedOnTheResourceShareItNamesInItsBodyAndQuery() {
        String share = madeShare(adminOf("ram").body("{\"name\":\"route-share-" + suffix() + "\"}")
                .post("/createresourceshare").then());
        String other = "arn:aws:ram:us-east-1:" + ACCOUNT + ":resource-share/other";
        String user = user("route-ram");

        policy(user, allow("ram:UpdateResourceShare", share));
        request(user, "ram", "POST", "/updateresourceshare",
                "{\"resourceShareArn\":\"" + share + "\",\"name\":\"route-renamed-" + suffix() + "\"}").statusCode(200);
        refused(request(user, "ram", "POST", "/updateresourceshare", "{\"resourceShareArn\":\"" + other + "\"}"),
                "ram:UpdateResourceShare");

        policy(user, allow("ram:DeleteResourceShare", share));
        refused(request(user, "ram", "DELETE", "/deleteresourceshare?resourceShareArn=" + encoded(other), null),
                "ram:DeleteResourceShare");
        request(user, "ram", "DELETE", "/deleteresourceshare?resourceShareArn=" + encoded(share), null).statusCode(200);
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags RAM holds on the resource share a request names, so an allow
     * on one team's tag lets the caller update that team's share and not another's.
     */
    @Test
    void aRamResourceTagConditionReadsTheTagsOfTheResourceShare() {
        String tagged = taggedShare("data");
        String other = taggedShare("web");
        String user = user("route-ram-tags");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"ram:UpdateResourceShare\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        request(user, "ram", "POST", "/updateresourceshare", "{\"resourceShareArn\":\"" + tagged + "\"}")
                .statusCode(200);
        refused(request(user, "ram", "POST", "/updateresourceshare", "{\"resourceShareArn\":\"" + other + "\"}"),
                "ram:UpdateResourceShare");
    }

    /** A resource share an administrator makes and tags with the team, deleted after the test; its ARN. */
    private String taggedShare(String team) {
        String share = madeShare(adminOf("ram").body("{\"name\":\"route-share-" + suffix() + "\"}")
                .post("/createresourceshare").then());
        adminOf("ram").body("{\"resourceShareArn\":\"" + share + "\",\"tags\":[{\"key\":\"team\",\"value\":\""
                + team + "\"}]}").post("/tagresource").then().statusCode(200);
        return share;
    }

    @Test
    void ramCreateIsCheckedOnTheShareItMakesAndThePermissionsItNames() {
        String user = user("route-ram-create");
        String action = "ram:CreateResourceShare";
        String shares = "arn:aws:ram:us-east-1:" + ACCOUNT + ":resource-share/*";
        String permission = "arn:aws:ram::aws:permission/AWSRAMDefaultPermissionSubnet";
        String named = "{\"permissionArns\":[\"" + permission + "\"]}";

        policy(user, allow(action, shares));
        madeShare(request(user, "ram", "POST", "/createresourceshare", "{}"));
        refused(request(user, "ram", "POST", "/createresourceshare", named), action);

        policy(user, allow(action, shares) + "," + allow(action, permission));
        madeShare(request(user, "ram", "POST", "/createresourceshare", named));

        policy(user, allow(action, permission));
        refused(request(user, "ram", "POST", "/createresourceshare", named), action);

        // Its tags go on the share it makes.
        policy(user, allow(action, shares) + "," + allow("ram:TagResource", shares));
        madeShare(request(user, "ram", "POST", "/createresourceshare",
                "{\"tags\":[{\"key\":\"team\",\"value\":\"red\"}]}"));
    }

    @Test
    void resourceExplorerIsCheckedOnTheViewItsMembersName() {
        String service = "resource-explorer-2";
        String view = adminOf(service).body("{\"ViewName\":\"route-view-" + suffix() + "\"}").post("/CreateView")
                .then().statusCode(200).extract().path("View.ViewArn");
        cleanup.register(() -> adminOf(service).body("{\"ViewArn\":\"" + view + "\"}").post("/DeleteView"));
        String other = "arn:aws:resource-explorer-2:us-east-1:" + ACCOUNT + ":view/other/1";
        String user = user("route-re2-view");

        policy(user, allow("resource-explorer-2:GetView", view));
        request(user, service, "POST", "/GetView", "{\"ViewArn\":\"" + view + "\"}")
                .statusCode(200).body("View.ViewArn", equalTo(view));
        refused(request(user, service, "POST", "/GetView", "{\"ViewArn\":\"" + other + "\"}"),
                "resource-explorer-2:GetView");
    }

    /**
     * BatchGetView needs resource-explorer-2:GetView on each view it names, as its API reference's minimum permissions
     * say ("Resource: the ARN of each view you want to retrieve"), beside its own action on {@code *}.
     */
    @Test
    void batchGetViewIsCheckedAsGetViewOnEachViewItNames() {
        String service = "resource-explorer-2";
        String view = adminOf(service).body("{\"ViewName\":\"route-batch-" + suffix() + "\"}").post("/CreateView")
                .then().statusCode(200).extract().path("View.ViewArn");
        cleanup.register(() -> adminOf(service).body("{\"ViewArn\":\"" + view + "\"}").post("/DeleteView"));
        String other = "arn:aws:resource-explorer-2:us-east-1:" + ACCOUNT + ":view/other/1";
        String user = user("route-re2-batch");

        policy(user, allow("resource-explorer-2:BatchGetView", "*"));
        refused(request(user, service, "POST", "/BatchGetView", "{\"ViewArns\":[\"" + view + "\"]}"),
                "resource-explorer-2:GetView");
        policy(user, allow("resource-explorer-2:BatchGetView", "*") + "," + allow("resource-explorer-2:GetView", view));
        request(user, service, "POST", "/BatchGetView", "{\"ViewArns\":[\"" + view + "\"]}")
                .statusCode(200).body("Views[0].ViewArn", equalTo(view));
        refused(request(user, service, "POST", "/BatchGetView",
                "{\"ViewArns\":[\"" + view + "\",\"" + other + "\"]}"), "resource-explorer-2:GetView");
    }

    @Test
    void createsActingOnNoResourceTypeAreCheckedForTheirTagsOnWhatTheyMake() {
        String service = "resource-explorer-2";
        String user = user("route-made-tags");
        String views = "arn:aws:resource-explorer-2:us-east-1:" + ACCOUNT + ":view/*";
        String indexes = "arn:aws:resource-explorer-2:eu-west-2:" + ACCOUNT + ":index/*";
        String sinks = "arn:aws:oam:us-east-1:" + ACCOUNT + ":sink/*";
        String tags = "\"Tags\":{\"team\":\"red\"}";
        String creates = allow("resource-explorer-2:CreateView", "*") + "," + allow("resource-explorer-2:CreateIndex", "*")
                + "," + allow("oam:CreateSink", "*");

        // A tagging grant scoped to the type a create makes lets its tags through.
        policy(user, creates + "," + allow("resource-explorer-2:TagResource", views) + ","
                + allow("resource-explorer-2:TagResource", indexes) + "," + allow("oam:TagResource", sinks));
        String view = request(user, service, "POST", "/CreateView",
                "{\"ViewName\":\"route-made-" + suffix() + "\"," + tags + "}").statusCode(200).extract().path("View.ViewArn");
        cleanup.register(() -> adminOf(service).body("{\"ViewArn\":\"" + view + "\"}").post("/DeleteView"));
        String sink = request(user, "oam", "POST", "/CreateSink", "{\"Name\":\"route-made-" + suffix() + "\"," + tags + "}")
                .statusCode(200).extract().path("Arn");
        cleanup.register(() -> adminOf("oam").body("{\"Identifier\":\"" + sink + "\"}").post("/DeleteSink"));
        Response index = as(user, "eu-west-2", service).body("{" + tags + "}").post("/CreateIndex");
        index.then().statusCode(not(403));
        if (index.statusCode() == 200) {
            String arn = index.path("Arn");
            cleanup.register(() -> given().header("Authorization", auth(ADMIN, "eu-west-2", service))
                    .contentType("application/json").body("{\"Arn\":\"" + arn + "\"}").post("/DeleteIndex"));
        }

        // A grant on another type, or a deny on the type made, refuses them.
        policy(user, creates + "," + allow("resource-explorer-2:TagResource", indexes.replace("eu-west-2", "us-east-1"))
                + "," + allow("oam:TagResource", "*") + "," + deny("oam:TagResource", sinks));
        refused(request(user, service, "POST", "/CreateView", "{\"ViewName\":\"route-made-" + suffix() + "\"," + tags + "}"),
                "resource-explorer-2:TagResource");
        refused(as(user, "eu-west-2", service).body("{" + tags + "}").post("/CreateIndex").then(),
                "resource-explorer-2:TagResource");
        refused(request(user, "oam", "POST", "/CreateSink", "{\"Name\":\"route-made-" + suffix() + "\"," + tags + "}"),
                "oam:TagResource");
    }

    @Test
    void oamCreateLinkIsCheckedOnTheSinkOfTheAccountItsArnNamesAlone() {
        String sink = given().header("Authorization", auth(PEER, "oam")).contentType("application/json")
                .body("{\"Name\":\"route-peer-" + suffix() + "\"}").post("/CreateSink")
                .then().statusCode(200).extract().path("Arn");
        cleanup.register(() -> given().header("Authorization", auth(PEER, "oam")).contentType("application/json")
                .body("{\"Identifier\":\"" + sink + "\"}").post("/DeleteSink"));
        String sinkPolicy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\""
                + ACCOUNT + "\"]},\"Action\":[\"oam:CreateLink\"],\"Resource\":\"*\"}]}";
        given().header("Authorization", auth(PEER, "oam")).contentType("application/json")
                .body("{\"SinkIdentifier\":\"" + sink + "\",\"Policy\":\"" + sinkPolicy.replace("\"", "\\\"") + "\"}")
                .post("/PutSinkPolicy").then().statusCode(200);
        String user = user("route-oam-link");
        String action = "oam:CreateLink";
        String body = "{\"SinkIdentifier\":\"" + sink + "\",\"LabelTemplate\":\"$AccountName\","
                + "\"ResourceTypes\":[\"AWS::CloudWatch::Metric\"]}";

        String links = "arn:aws:oam:us-east-1:" + ACCOUNT + ":link/*";

        // The sink is the other account's, which the link is made to: a grant on a sink of that name of the caller's
        // own is no grant on it. The link it makes is the caller's, and is checked too.
        policy(user, allow(action, sink.replace(PEER, ACCOUNT)) + "," + allow(action, links));
        refused(request(user, "oam", "POST", "/CreateLink", body), action);
        policy(user, allow(action, "*") + "," + deny(action, sink));
        refused(request(user, "oam", "POST", "/CreateLink", body), action);
        policy(user, allow(action, sink));
        refused(request(user, "oam", "POST", "/CreateLink", body), action);
        policy(user, allow(action, sink) + "," + allow(action, links));
        String link = request(user, "oam", "POST", "/CreateLink", body).statusCode(200).extract().path("Arn");
        cleanup.register(() -> adminOf("oam").body("{\"Identifier\":\"" + link + "\"}").post("/DeleteLink"));
    }

    @Test
    void ramInvitationIsCheckedOnTheInvitationOfTheAccountThatSentIt() {
        String share = given().header("Authorization", auth(PEER, "ram")).contentType("application/json")
                .body("{\"name\":\"route-invite-" + suffix() + "\",\"principals\":[\"" + ACCOUNT + "\"]}")
                .post("/createresourceshare").then().statusCode(200).extract().path("resourceShare.resourceShareArn");
        cleanup.register(() -> given().header("Authorization", auth(PEER, "ram")).queryParam("resourceShareArn", share)
                .delete("/deleteresourceshare"));
        String invitation = adminOf("ram").body("{\"resourceShareArns\":[\"" + share + "\"]}")
                .post("/getresourceshareinvitations").then().statusCode(200)
                .extract().path("resourceShareInvitations[0].resourceShareInvitationArn");
        String user = user("route-ram-invite");
        String action = "ram:AcceptResourceShareInvitation";
        String body = "{\"resourceShareInvitationArn\":\"" + invitation + "\"}";

        policy(user, allow(action, invitation.replace(PEER, ACCOUNT)));
        refused(request(user, "ram", "POST", "/acceptresourceshareinvitation", body), action);
        policy(user, allow(action, invitation));
        request(user, "ram", "POST", "/acceptresourceshareinvitation", body).statusCode(200)
                .body("resourceShareInvitation.status", equalTo("ACCEPTED"));
        // The share it accepted is the other account's, whose permissions it reads there.
        policy(user, allow("ram:ListResourceSharePermissions", share));
        request(user, "ram", "POST", "/listresourcesharepermissions", "{\"resourceShareArn\":\"" + share + "\"}")
                .statusCode(200);
    }

    @Test
    void fisTemplatesAreCheckedOnTheActionsTheyName() {
        String user = user("route-fis-actions");
        String create = "fis:CreateExperimentTemplate";
        String update = "fis:UpdateExperimentTemplate";
        String wait = "arn:aws:fis:us-east-1:" + ACCOUNT + ":action/aws:fis:wait";
        String templates = "arn:aws:fis:us-east-1:" + ACCOUNT + ":experiment-template/*";
        String template = "{\"clientToken\":\"" + suffix() + "\",\"description\":\"d\",\"roleArn\":\"arn:aws:iam::"
                + ACCOUNT + ":role/fis\",\"stopConditions\":[{\"source\":\"none\"}],\"targets\":{},\"actions\":"
                + "{\"wait\":{\"actionId\":\"aws:fis:wait\",\"parameters\":{\"duration\":\"PT1M\"}}}}";
        String actions = "{\"actions\":{\"wait\":{\"actionId\":\"aws:fis:wait\",\"parameters\":{\"duration\":\"PT2M\"}}}}";
        String passRole = allow("iam:PassRole", "*");

        policy(user, allow(create, "*") + "," + deny(create, wait) + "," + passRole);
        refused(request(user, "fis", "POST", "/experimentTemplates", template), create);
        policy(user, allow(create, templates) + "," + passRole);
        refused(request(user, "fis", "POST", "/experimentTemplates", template), create);
        policy(user, allow(create, templates) + "," + allow(create, wait) + "," + passRole);
        String id = request(user, "fis", "POST", "/experimentTemplates", template)
                .statusCode(200).extract().path("experimentTemplate.id");
        cleanup.register(() -> adminOf("fis").delete("/experimentTemplates/" + id));

        policy(user, allow(update, "*") + "," + deny(update, wait));
        refused(request(user, "fis", "PATCH", "/experimentTemplates/" + id, actions), update);
        policy(user, allow(update, templates) + "," + allow(update, wait));
        request(user, "fis", "PATCH", "/experimentTemplates/" + id, actions).statusCode(200);
    }

    @Test
    void resourceExplorerSearchesNamingNoViewAreCheckedOnTheDefaultView() {
        String service = "resource-explorer-2";
        String view = adminOf(service).body("{}").post("/GetDefaultView").then().statusCode(200).extract().path("ViewArn");
        String other = "arn:aws:resource-explorer-2:us-east-1:" + ACCOUNT + ":view/other/1";
        String user = user("route-re2-default");
        String action = "resource-explorer-2:Search";
        String search = "{\"QueryString\":\"\"}";

        policy(user, allow(action, view));
        request(user, service, "POST", "/Search", search).statusCode(200);
        request(user, service, "POST", "/ListResources", "{}").statusCode(200);
        policy(user, allow(action, other));
        refused(request(user, service, "POST", "/Search", search), action);
        refused(request(user, service, "POST", "/ListResources", "{}"), action);
        policy(user, allow(action, "*") + "," + deny(action, view));
        refused(request(user, service, "POST", "/Search", search), action);
        refused(request(user, service, "POST", "/ListResources", "{}"), action);
    }

    @Test
    void createsAreCheckedWithTheTagsTheyCarry() {
        // These three name too little to be created, so past the check the service refuses them; RAM makes the share.
        Consumer<ValidatableResponse> refusedByTheService = response -> response.statusCode(400);
        createIsCheckedWithItsTags("fis", "/experimentTemplates", "fis:CreateExperimentTemplate", "fis:TagResource",
                team -> "{\"tags\":{\"team\":\"" + team + "\"}}", refusedByTheService);
        createIsCheckedWithItsTags("oam", "/CreateSink", "oam:CreateSink", "oam:TagResource",
                team -> "{\"Tags\":{\"team\":\"" + team + "\"}}", refusedByTheService);
        createIsCheckedWithItsTags("resource-explorer-2", "/CreateView", "resource-explorer-2:CreateView",
                "resource-explorer-2:TagResource", team -> "{\"Tags\":{\"team\":\"" + team + "\"}}",
                refusedByTheService);
        createIsCheckedWithItsTags("ram", "/createresourceshare", "ram:CreateResourceShare", "ram:TagResource",
                team -> "{\"tags\":[{\"key\":\"team\",\"value\":\"" + team + "\"}]}", this::madeShare);
    }

    /**
     * An untagged request needs only the create, one with tags the tagging action too, and a deny on a tag refuses
     * that tag and no other. {@code passed} takes a response that got past the check.
     */
    private void createIsCheckedWithItsTags(String service, String path, String action, String tagging,
                                            UnaryOperator<String> body, Consumer<ValidatableResponse> passed) {
        String user = user("route-tags-" + service);

        policy(user, allow(action, "*"));
        passed.accept(request(user, service, "POST", path, "{}"));
        refused(request(user, service, "POST", path, body.apply("red")), tagging);

        policy(user, allow(action, "*") + "," + allow(tagging, "*") + ",{\"Effect\":\"Deny\",\"Action\":\"" + action
                + "\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"red\"}}}");
        passed.accept(request(user, service, "POST", path, body.apply("blue")));
        refused(request(user, service, "POST", path, body.apply("red")), action);
    }

    /** A create that got past the check and made a resource share, removed afterwards; returns the share's ARN. */
    private String madeShare(ValidatableResponse response) {
        String share = response.statusCode(200).extract().path("resourceShare.resourceShareArn");
        cleanup.register(() -> adminOf("ram").queryParam("resourceShareArn", share).delete("/deleteresourceshare"));
        return share;
    }

    /** Refuses a request until the caller holds the action, then lets it past the check. */
    @Test
    void aLambdaLabelItsControllerTakesWithItsSlashesIsCheckedAsTheRouteTheRouterChose() {
        // Durable executions, their callbacks and Web Functions take an ARN or a callback id with the slashes it was
        // sent with unencoded, where the model gives the label one segment, so each is checked as the route whose
        // labels span them to the values the router dispatched it with.
        String user = user("route-lambda-spans");
        String execution = "arn:aws:lambda:us-east-1:" + ACCOUNT
                + ":function:route-fn:$LATEST/durable-execution/run/id";
        checkedAs(user, "lambda", "GET", "/2025-12-01/durable-executions/" + execution + "/state", null,
                "lambda:GetDurableExecutionState");
        checkedAs(user, "lambda", "POST", "/2025-12-01/durable-execution-callbacks/QUJD+REVG/R0g=/succeed", "{}",
                "lambda:SendDurableExecutionCallbackSuccess");
        checkedAs(user, "lambda", "GET", "/2025-03-07/tags/arn:aws:lambda:us-east-1:" + ACCOUNT
                + ":web-function/route-app", null, "lambda:ListTags");
    }

    /**
     * An RDS Data statement is checked on the cluster its {@code resourceArn} names, which the generated request
     * resources read: a grant on one cluster lets the caller run a statement against it and not against another, and
     * the secret the request names is no cluster. Floci also runs statements on a DB instance, which AWS's Data API
     * does not serve and gives no resource type: one names no resource the check reads, so it is checked on
     * {@code *}, and a grant on a cluster does not cover it. The secret it names needs
     * {@code secretsmanager:GetSecretValue} as well, which the Data API reads as its caller.
     */
    @Test
    void anRdsDataStatementIsCheckedOnTheClusterItsBodyNames() {
        String user = user("route-rds-data");
        String allowed = "arn:aws:rds:us-east-1:" + ACCOUNT + ":cluster:route-allowed-" + suffix();
        String other = "arn:aws:rds:us-east-1:" + ACCOUNT + ":cluster:route-other-" + suffix();
        String secret = "arn:aws:secretsmanager:us-east-1:" + ACCOUNT + ":secret:route-db-AbCdEf";
        String statement = "{\"resourceArn\":\"%s\",\"secretArn\":\"" + secret + "\",\"sql\":\"select 1\"}";
        policy(user, allow("rds-data:ExecuteStatement", allowed) + ","
                + allow("secretsmanager:GetSecretValue", secret));

        refused(as(user, "rds-data").body(statement.formatted(other)).post("/Execute").then(),
                "rds-data:ExecuteStatement");
        refused(as(user, "rds-data").body(statement.formatted("arn:aws:rds:us-east-1:" + ACCOUNT + ":db:route-db"))
                .post("/Execute").then(), "rds-data:ExecuteStatement");
        as(user, "rds-data").body(statement.formatted(allowed)).post("/Execute").then()
                .body(not(containsString("rds-data:ExecuteStatement")))
                .body(not(containsString("secretsmanager:GetSecretValue")));

        // The Data API reads the secret the request names as its caller, as the Aurora user guide says.
        policy(user, allow("rds-data:ExecuteStatement", allowed));
        refused(as(user, "rds-data").body(statement.formatted(allowed)).post("/Execute").then(),
                "secretsmanager:GetSecretValue");
    }

    /**
     * An MSK route is checked on the resource its path names by its ARN, read by the generated table: with no grant a
     * configuration's read is refused, a grant on one configuration reads it and refuses another, and an
     * {@code aws:ResourceTag} condition reads the tags MSK holds on a cluster, the type the Service Reference gives the
     * key.
     */
    @Test
    void anMskRouteIsCheckedOnTheResourceItsPathNames() {
        String user = user("route-msk");
        String mine = mskConfiguration("route-msk-" + suffix());
        String other = mskConfiguration("route-msk-other-" + suffix());

        refused(as(user, "kafka").get("/v1/configurations/{arn}", mine).then(), "kafka:DescribeConfiguration");
        policy(user, allow("kafka:DescribeConfiguration", mine));
        as(user, "kafka").get("/v1/configurations/{arn}", mine).then().statusCode(200);
        refused(as(user, "kafka").get("/v1/configurations/{arn}", other).then(), "kafka:DescribeConfiguration");

        String data = mskCluster("route-msk-data-" + suffix(), "data");
        String web = mskCluster("route-msk-web-" + suffix(), "web");
        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"kafka:DescribeCluster\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "kafka").get("/v1/clusters/{arn}", data).then().statusCode(200);
        refused(as(user, "kafka").get("/v1/clusters/{arn}", web).then(), "kafka:DescribeCluster");

        // A tag with no value, which MSK keeps as given, is read as an empty one rather than failing the check.
        String blank = adminOf("kafka").body("{\"clusterName\":\"route-msk-blank-" + suffix() + "\","
                        + "\"kafkaVersion\":\"3.6.0\",\"tags\":{\"team\":null}}")
                .post("/v1/clusters").then().statusCode(200).extract().path("clusterArn");
        cleanup.register(() -> adminOf("kafka").delete("/v1/clusters/{arn}", blank));
        refused(as(user, "kafka").get("/v1/clusters/{arn}", blank).then(), "kafka:DescribeCluster");

        // A create is checked on the configuration of the name MSK reads from its body, `name`, so a body giving
        // another under the botocore spelling too is checked on the one MSK makes.
        String allowed = "route-msk-made-" + suffix();
        String blocked = "route-msk-blocked-" + suffix();
        policy(user, allow("kafka:CreateConfiguration", "arn:aws:kafka:us-east-1:" + ACCOUNT + ":configuration/"
                + allowed + "/*"));
        refused(as(user, "kafka").body(mskConfigurationBody("\"name\":\"" + blocked + "\""))
                .post("/v1/configurations").then(), "kafka:CreateConfiguration");
        String both = "\"Name\":\"" + allowed + "\",\"name\":\"" + blocked + "\"";
        refused(as(user, "kafka").body(mskConfigurationBody(both)).post("/v1/configurations").then(),
                "kafka:CreateConfiguration");
        String made = as(user, "kafka").body(mskConfigurationBody("\"name\":\"" + allowed + "\""))
                .post("/v1/configurations").then().statusCode(200).extract().path("arn");
        cleanup.register(() -> adminOf("kafka").delete("/v1/configurations/{arn}", made));

        // CreateClusterV2 names the configuration its brokers start from two structures deep, at
        // provisioned.configurationInfo.arn, and is checked on it too: a deny on that configuration refuses the create.
        String v2 = "{\"clusterName\":\"route-msk-v2-" + suffix() + "\",\"provisioned\":{\"kafkaVersion\":\"3.6.0\","
                + "\"configurationInfo\":{\"arn\":\"" + mine + "\",\"revision\":1}}}";
        policy(user, allow("kafka:CreateClusterV2", "*") + "," + deny("kafka:CreateClusterV2", mine));
        refused(as(user, "kafka").body(v2).post("/api/v2/clusters").then(), "kafka:CreateClusterV2");
        policy(user, allow("kafka:CreateClusterV2", "*") + "," + deny("kafka:CreateClusterV2", other));
        String cluster = as(user, "kafka").body(v2).post("/api/v2/clusters").then().statusCode(200)
                .extract().path("clusterArn");
        cleanup.register(() -> adminOf("kafka").delete("/v1/clusters/{arn}", cluster));

        // Tagged, it needs kafka:TagResource on the cluster it makes alone, not on the configuration it starts from.
        String tagged = "route-msk-v2-tagged-" + suffix();
        String taggedV2 = "{\"clusterName\":\"" + tagged + "\",\"tags\":{\"team\":\"data\"},\"provisioned\":{"
                + "\"kafkaVersion\":\"3.6.0\",\"configurationInfo\":{\"arn\":\"" + mine + "\",\"revision\":1}}}";
        policy(user, allow("kafka:CreateClusterV2", "*") + "," + allow("kafka:TagResource",
                "arn:aws:kafka:us-east-1:" + ACCOUNT + ":cluster/" + tagged + "/*"));
        String taggedCluster = as(user, "kafka").body(taggedV2).post("/api/v2/clusters").then().statusCode(200)
                .extract().path("clusterArn");
        cleanup.register(() -> adminOf("kafka").delete("/v1/clusters/{arn}", taggedCluster));
    }

    /**
     * An IoT route is checked on the resource its path names, read by the generated table: with no grant a policy's
     * read is refused, a grant on one policy reads it and refuses another, an {@code aws:ResourceTag} condition reads
     * the tags IoT holds on a topic rule, a domain configuration a request names by its name alone is checked on the
     * ARN IoT minted for it, and a topic rule whose action names a role needs {@code iam:PassRole} on that role, its
     * payload sent as the body or wrapped under {@code topicRulePayload}.
     */
    @Test
    void anIotRouteIsCheckedOnTheResourceItsPathNames() {
        String user = user("route-iot");
        String iot = "arn:aws:iot:us-east-1:" + ACCOUNT + ":";
        String mine = iotPolicy("route_iot_" + suffix());
        String other = iotPolicy("route_iot_other_" + suffix());

        refused(as(user, "iot").get("/policies/{name}", mine).then(), "iot:GetPolicy");
        policy(user, allow("iot:GetPolicy", iot + "policy/" + mine));
        as(user, "iot").get("/policies/{name}", mine).then().statusCode(200);
        refused(as(user, "iot").get("/policies/{name}", other).then(), "iot:GetPolicy");

        String data = iotRule("route_iot_data_" + suffix(), "data");
        String web = iotRule("route_iot_web_" + suffix(), "web");
        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"iot:GetTopicRule\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "iot").get("/rules/{name}", data).then().statusCode(200);
        refused(as(user, "iot").get("/rules/{name}", web).then(), "iot:GetTopicRule");

        // DescribeDomainConfiguration names a configuration by its name alone; its ARN carries an id IoT mints.
        String configuration = "route-iot-" + suffix();
        String configurationArn = adminOf("iot").body("{}").post("/domainConfigurations/{name}", configuration)
                .then().statusCode(200).extract().path("domainConfigurationArn");
        cleanup.register(() -> {
            adminOf("iot").body("{\"domainConfigurationStatus\":\"DISABLED\"}")
                    .put("/domainConfigurations/{name}", configuration);
            adminOf("iot").delete("/domainConfigurations/{name}", configuration);
        });
        policy(user, allow("iot:DescribeDomainConfiguration", configurationArn));
        as(user, "iot").get("/domainConfigurations/{name}", configuration).then().statusCode(200);
        policy(user, allow("iot:DescribeDomainConfiguration", iot + "domainconfiguration/" + configuration + "/other"));
        refused(as(user, "iot").get("/domainConfigurations/{name}", configuration).then(),
                "iot:DescribeDomainConfiguration");

        // A topic rule's republish action names the role IoT assumes, passed to IoT, read from the payload however
        // the body carries it.
        String role = "arn:aws:iam::" + ACCOUNT + ":role/route-iot-rule";
        String payload = "{\"sql\":\"SELECT * FROM 'route/iot'\",\"actions\":[{\"republish\":{\"roleArn\":\"" + role
                + "\",\"topic\":\"route/out\"}}]}";
        String wrapped = "{\"topicRulePayload\":" + payload + "}";
        String create = allow("iot:CreateTopicRule", "*");
        policy(user, create);
        for (String body : List.of(payload, wrapped)) {
            as(user, "iot").body(body).post("/rules/{name}", "route_iot_role_" + suffix()).then().statusCode(403)
                    .body(containsString("iam:PassRole"));
        }
        policy(user, create + "," + allow("iam:PassRole", role));
        String rule = "route_iot_role_" + suffix();
        as(user, "iot").body(wrapped).post("/rules/{name}", rule).then().statusCode(200);
        cleanup.register(() -> adminOf("iot").delete("/rules/{name}", rule));
    }

    /**
     * A route Floci serves under a method AWS IoT does not give it is no operation, so nothing a caller's policies
     * allow covers it: it is refused and does nothing, signed, unsigned, or carrying a credential that cannot be read.
     */
    @Test
    void aMethodIotDoesNotGiveOnItsPathIsRefusedWhateverTheCallerIsAllowed() {
        String user = user("route-iot-alias");
        policy(user, allow("*", "*"));
        String rule = "route_iot_alias_" + suffix();
        String path = "/rules/" + rule;
        String body = "{\"sql\":\"SELECT * FROM 'route/iot'\",\"actions\":[]}";
        String malformed = "AWS4-HMAC-SHA256 Credential=" + keys.get(user) + "/20260101/us-east-1/iot, "
                + "SignedHeaders=host, Signature=not-a-real-signature";

        methodNotAllowed(as(user, "iot").body(body).put(path).then());
        // Whatever service it is signed for, S3 too, whose PutObject takes the same path: IoT is the one that would run it.
        methodNotAllowed(as(user, "ec2").body(body).put(path).then());
        methodNotAllowed(as(user, "s3").body(body).put(path).then());
        given().contentType("application/json").body(body).put(path).then().statusCode(403)
                .header("x-amzn-ErrorType", equalTo("MissingAuthenticationTokenException"));
        for (String authorization : List.of(malformed, "Bearer not-an-aws-credential")) {
            given().header("Authorization", authorization).contentType("application/json").body(body).put(path)
                    .then().statusCode(400).body(containsString("IncompleteSignatureException"));
        }
        as(user, "iot").get(path).then().statusCode(not(equalTo(200)));

        String policy = iotPolicy("route_iot_alias_" + suffix());
        methodNotAllowed(as(user, "iot").get("/policy-targets/" + policy).then());
        methodNotAllowed(as(user, "iot").get("/attached-policies/arn:aws:iot:us-east-1:" + ACCOUNT + ":cert/abc")
                .then());

        // AWS's own method is checked as the operation it is, and runs.
        as(user, "iot").post("/policy-targets/" + policy).then().statusCode(200);
        as(user, "iot").body(body).post(path).then().statusCode(200);
        cleanup.register(() -> adminOf("iot").delete(path));
    }

    private static void methodNotAllowed(ValidatableResponse response) {
        response.statusCode(405).header("x-amzn-ErrorType", equalTo("MethodNotAllowedException"))
                .body("message", equalTo("The specified combination of HTTP verb and URI is not supported."));
    }

    /**
     * A route GuardDuty, Macie and Security Hub share is refused unsigned as any of theirs is, and checked as the
     * service it is signed for.
     */
    @Test
    void aRouteSeveralSecurityServicesShareIsRefusedUnsignedAndCheckedAsTheSignedOne() {
        String user = user("route-security");
        for (String path : List.of("/admin", "/members")) {
            given().get(path).then().statusCode(403)
                    .header("x-amzn-ErrorType", equalTo("MissingAuthenticationTokenException"));
        }
        given().contentType("application/json").body("{}").post("/members").then().statusCode(403)
                .header("x-amzn-ErrorType", equalTo("MissingAuthenticationTokenException"));

        refused(as(user, "macie2").get("/admin").then(), "macie2:ListOrganizationAdminAccounts");
        refused(as(user, "guardduty").get("/admin").then(), "guardduty:ListOrganizationAdminAccounts");
        refused(as(user, "securityhub").get("/members").then(), "securityhub:ListMembers");
    }

    /** Creates an IoT policy as the account's admin, removed afterwards, and returns its name. */
    private String iotPolicy(String name) {
        adminOf("iot").body("{\"policyDocument\":\"{\\\"Version\\\":\\\"2012-10-17\\\",\\\"Statement\\\":[{"
                        + "\\\"Effect\\\":\\\"Allow\\\",\\\"Action\\\":\\\"iot:Connect\\\",\\\"Resource\\\":\\\"*\\\"}]}\"}")
                .post("/policies/{name}", name).then().statusCode(200);
        cleanup.register(() -> adminOf("iot").delete("/policies/{name}", name));
        return name;
    }

    /** Creates an IoT topic rule as the account's admin, tagged with {@code team}, removed afterwards; its name. */
    private String iotRule(String name, String team) {
        String arn = adminOf("iot").body("{\"sql\":\"SELECT * FROM 'route/iot'\",\"actions\":[]}")
                .post("/rules/{name}", name).then().statusCode(200).extract().path("ruleArn");
        cleanup.register(() -> adminOf("iot").delete("/rules/{name}", name));
        adminOf("iot").body("{\"resourceArn\":\"" + arn + "\",\"tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]}")
                .post("/tags").then().statusCode(200);
        return name;
    }

    /**
     * An AWS Marketplace route is checked on the resource its path or query string names, read by the generated table:
     * with no grant a change set's description is refused, a grant on one change set reads it and refuses another, an
     * {@code aws:ResourceTag} condition reads the tags the catalog keeps on a change set, an entity its query string
     * names by its catalog and id alone is checked under the ARN the catalog minted it with, and a deployment parameter
     * is checked under the product its path names.
     */
    @Test
    void aMarketplaceRouteIsCheckedOnTheResourceItsPathNames() {
        String user = user("route-marketplace");
        String changeSets = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":AWSMarketplace/ChangeSet/";
        String mine = marketplaceChangeSet("data");
        String other = marketplaceChangeSet("web");
        String describe = "/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=";

        refused(as(user, "aws-marketplace").get(describe + mine).then(), "aws-marketplace:DescribeChangeSet");
        policy(user, allow("aws-marketplace:DescribeChangeSet", changeSets + mine));
        as(user, "aws-marketplace").get(describe + mine).then().statusCode(200);
        refused(as(user, "aws-marketplace").get(describe + other).then(), "aws-marketplace:DescribeChangeSet");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"aws-marketplace:DescribeChangeSet\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "aws-marketplace").get(describe + mine).then().statusCode(200);
        refused(as(user, "aws-marketplace").get(describe + other).then(), "aws-marketplace:DescribeChangeSet");

        String describeEntity = "/DescribeEntity?catalog=AWSMarketplace&entityId=";
        String mineEntity = marketplaceEntity(mine);
        String otherEntity = marketplaceEntity(other);
        policy(user, allow("aws-marketplace:DescribeEntity", "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT
                + ":AWSMarketplace/SaaSProduct/" + mineEntity));
        as(user, "aws-marketplace").get(describeEntity + mineEntity).then().statusCode(200);
        refused(as(user, "aws-marketplace").get(describeEntity + otherEntity).then(), "aws-marketplace:DescribeEntity");

        // The parameter's id is one the service mints, so a grant names the product the path gives.
        policy(user, allow("aws-marketplace:PutDeploymentParameter", "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT
                + ":DeploymentParameter:catalogs/AWSMarketplace/products/route-mine/*"));
        String parameter = "{\"agreementId\":\"agr-route\",\"deploymentParameter\":{\"name\":\"Key" + suffix()
                + "\",\"secretString\":\"one\"}}";
        as(user, "aws-marketplace").body(parameter)
                .post("/catalogs/AWSMarketplace/products/route-mine/deployment-parameters").then().statusCode(200);
        refused(as(user, "aws-marketplace").body(parameter)
                .post("/catalogs/AWSMarketplace/products/route-other/deployment-parameters").then(),
                "aws-marketplace:PutDeploymentParameter");
    }

    /**
     * A Marketplace BatchDescribeEntities, which "uses the same IAM permission action as DescribeEntity API", is
     * checked as {@code aws-marketplace:DescribeEntity} on each entity it lists, under the ARN the catalog minted it
     * with, and a StartChangeSet on the entity each change names, as the Catalog API's access control page scopes it to
     * a seller product and the account's change sets: a grant on one product describes it alone and refuses a batch
     * listing another beside it, and a grant to change one product changes it and refuses a change to another, and a
     * change creating a product beside one to it, as it refuses a create alone.
     */
    @Test
    void aMarketplaceBatchOrChangeSetIsCheckedOnEachEntityItNames() {
        String user = user("route-marketplace-entities");
        String products = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":AWSMarketplace/SaaSProduct/";
        String mine = marketplaceEntity(marketplaceChangeSet("entities-mine"));
        String other = marketplaceEntity(marketplaceChangeSet("entities-other"));
        String entry = "{\"Catalog\":\"AWSMarketplace\",\"EntityId\":\"%s\"}";
        policy(user, allow("aws-marketplace:DescribeEntity", products + mine));
        as(user, "aws-marketplace").body("{\"EntityRequestList\":[" + entry.formatted(mine) + "]}")
                .post("/BatchDescribeEntities").then().statusCode(200);
        refused(as(user, "aws-marketplace").body("{\"EntityRequestList\":[" + entry.formatted(mine) + ","
                + entry.formatted(other) + "]}").post("/BatchDescribeEntities").then(),
                "aws-marketplace:DescribeEntity");

        String update = "{\"ChangeType\":\"UpdateInformation\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\","
                + "\"Identifier\":\"%s\"},\"DetailsDocument\":{}}";
        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"aws-marketplace:StartChangeSet\",\"Resource\":[\""
                + products + mine + "\",\"arn:aws:aws-marketplace:us-east-1:" + ACCOUNT
                + ":AWSMarketplace/ChangeSet/*\"]}");
        as(user, "aws-marketplace").body(changes(update.formatted(mine))).post("/StartChangeSet").then()
                .statusCode(200);
        refused(as(user, "aws-marketplace").body(changes(update.formatted(other))).post("/StartChangeSet").then(),
                "aws-marketplace:StartChangeSet");
        String create = "{\"ChangeType\":\"CreateProduct\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\"},"
                + "\"DetailsDocument\":{}}";
        refused(as(user, "aws-marketplace").body(changes(create)).post("/StartChangeSet").then(),
                "aws-marketplace:StartChangeSet");
        refused(as(user, "aws-marketplace").body(changes(update.formatted(mine), create)).post("/StartChangeSet")
                .then(), "aws-marketplace:StartChangeSet");
    }

    /**
     * A Marketplace change adding an AMI product's delivery options passes the role each AMI source's
     * {@code AccessRoleArn} names to AWS Marketplace, read from the change's details whether they come as a JSON value
     * or as a string, so it needs {@code iam:PassRole} on that role.
     */
    @Test
    void aMarketplaceChangeAddingDeliveryOptionsNeedsPassRoleOnEachAmiSourceRole() {
        String user = user("route-marketplace-ami");
        String role = "arn:aws:iam::" + ACCOUNT + ":role/route-marketplace-ingestion";
        String details = "{\"Version\":{\"VersionTitle\":\"1.0\",\"ReleaseNotes\":\"First\"},\"DeliveryOptions\":[{"
                + "\"Details\":{\"AmiDeliveryOptionDetails\":{\"AmiSource\":{\"AmiId\":\"ami-1234567890abcdef0\","
                + "\"AccessRoleArn\":\"" + role + "\",\"UserName\":\"ec2-user\"}}}}]}";
        String change = "{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[{\"ChangeType\":\"AddDeliveryOptions\","
                + "\"Entity\":{\"Type\":\"AmiProduct@1.0\",\"Identifier\":\"prod-route-ami\"},";
        List<String> bodies = List.of(change + "\"DetailsDocument\":" + details + "}]}",
                change + "\"Details\":\"" + details.replace("\"", "\\\"") + "\"}]}");
        String start = allow("aws-marketplace:StartChangeSet", "*");
        policy(user, start);
        for (String body : bodies) {
            as(user, "aws-marketplace").body(body).post("/StartChangeSet").then().statusCode(403)
                    .body(containsString("iam:PassRole"));
        }
        policy(user, start + "," + allow("iam:PassRole", role));
        for (String body : bodies) {
            as(user, "aws-marketplace").body(body).post("/StartChangeSet").then().statusCode(200);
        }
    }

    /**
     * A Marketplace change set is checked once for each change, with {@code catalog:ChangeType}, a key AWS types as one
     * value, holding that change's type: an allow limited to {@code UpdateInformation} does not let a second change of
     * another type through, and a deny on {@code ReleaseProduct} refuses it wherever it is listed.
     */
    @Test
    void aMarketplaceChangeSetIsCheckedWithEachChangesType() {
        String user = user("route-marketplace-change-type");
        String update = "{\"ChangeType\":\"UpdateInformation\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\","
                + "\"Identifier\":\"prod-route-type\"},\"DetailsDocument\":{}}";
        String release = update.replace("UpdateInformation", "ReleaseProduct");
        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"aws-marketplace:StartChangeSet\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"catalog:ChangeType\":\"UpdateInformation\"}}}");
        as(user, "aws-marketplace").body(changes(update)).post("/StartChangeSet").then().statusCode(200);
        refused(as(user, "aws-marketplace").body(changes(update, release)).post("/StartChangeSet").then(),
                "aws-marketplace:StartChangeSet");

        policy(user, allow("aws-marketplace:StartChangeSet", "*") + ",{\"Effect\":\"Deny\",\"Action\":"
                + "\"aws-marketplace:StartChangeSet\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"catalog:ChangeType\":\"ReleaseProduct\"}}}");
        refused(as(user, "aws-marketplace").body(changes(update, release)).post("/StartChangeSet").then(),
                "aws-marketplace:StartChangeSet");
        refused(as(user, "aws-marketplace").body(changes(release, update)).post("/StartChangeSet").then(),
                "aws-marketplace:StartChangeSet");
        as(user, "aws-marketplace").body(changes(update)).post("/StartChangeSet").then().statusCode(200);
    }

    /** A StartChangeSet body on the AWSMarketplace catalog making the {@code changes} given. */
    private static String changes(String... changes) {
        return changeSet("", changes);
    }

    /**
     * A StartChangeSet body on the AWSMarketplace catalog making the {@code changes} given, followed by the
     * {@code more} members, each led by its comma.
     */
    private static String changeSet(String more, String... changes) {
        return "{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[" + String.join(",", changes) + "]" + more + "}";
    }

    /** Starts a change set creating a product as the account's admin, tagged with {@code team}, and returns its id. */
    private String marketplaceChangeSet(String team) {
        return adminOf("aws-marketplace").body(changeSet(",\"ChangeSetTags\":[{\"Key\":\"team\",\"Value\":\"" + team
                        + "\"}]", "{\"ChangeType\":\"CreateProduct\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\","
                        + "\"Identifier\":\"@1\"},\"DetailsDocument\":{}}"))
                .post("/StartChangeSet").then().statusCode(200).extract().path("ChangeSetId");
    }

    /** The id of the product a change set creates, read back as the account's admin once the change set is applied. */
    private String marketplaceEntity(String changeSet) {
        String arn = adminOf("aws-marketplace").get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=" + changeSet)
                .then().statusCode(200).extract().path("ChangeSet[0].EntityArn");
        String id = arn.substring(arn.lastIndexOf('/') + 1);
        adminOf("aws-marketplace").get("/DescribeEntity?catalog=AWSMarketplace&entityId=" + id).then().statusCode(200);
        return id;
    }

    /**
     * IAM Identity Center OIDC and AWS Sign-In routes are checked as the action AWS checks for their operation, read by
     * the generated tables: a signed CreateTokenWithIAM is refused with no grant and reaches the service with
     * {@code sso-oauth:CreateTokenWithIAM} granted, a signed Sign-In IAM token request likewise with
     * {@code signin:CreateOAuth2Token} on its two public clients, each refusal a 400 as both API references give it,
     * and the operations AWS serves without credentials are served unsigned as before.
     */
    @Test
    void anSsoOidcOrSigninRouteIsCheckedAsItsOperation() {
        String user = user("route-sso-oidc");
        String token = "{\"clientId\":\"arn:aws:sso::" + ACCOUNT + ":application/ssoins-route/apl-route\","
                + "\"grantType\":\"authorization_code\",\"code\":\"route\",\"redirectUri\":\"http://127.0.0.1/cb\"}";
        String exchange = "{\"clientId\":\"route\",\"grantType\":\"password\"}";
        as(user, "sso-oauth").body(token).post("/token?aws_iam=t").then().statusCode(400)
                .body(containsString("sso-oauth:CreateTokenWithIAM"));
        as(user, "signin").body(exchange).post("/v1/token?x-amz-client-auth-method=iam").then().statusCode(400)
                .body(containsString("signin:CreateOAuth2Token"));

        String clients = "arn:aws:signin:us-east-1:" + ACCOUNT + ":oauth2/public-client/";
        policy(user, allow("sso-oauth:CreateTokenWithIAM", "*") + ",{\"Effect\":\"Allow\",\"Action\":"
                + "\"signin:CreateOAuth2Token\",\"Resource\":[\"" + clients + "localhost\",\"" + clients + "remote\"]}");
        as(user, "sso-oauth").body(token).post("/token?aws_iam=t").then().statusCode(401)
                .body("error", equalTo("invalid_client"));
        as(user, "signin").body(exchange).post("/v1/token?x-amz-client-auth-method=iam").then().statusCode(400)
                .body(not(containsString("signin:CreateOAuth2Token")));

        given().contentType("application/json").body("{\"clientName\":\"route\",\"clientType\":\"public\"}")
                .post("/client/register").then().statusCode(200);
        given().contentType("application/json").body(exchange).post("/v1/token").then().statusCode(400)
                .body(not(containsString("signin:CreateOAuth2Token")));
    }

    /**
     * A CreateTokenWithIAM is checked on the application its {@code clientId} names, which botocore documents as "This
     * value is an application ARN that has OAuth grants configured": a grant on one application reaches the service
     * for that one and is refused for another, and a Deny on one application refuses that one alone.
     */
    @Test
    void aCreateTokenWithIamIsCheckedOnTheApplicationItsClientIdNames() {
        String user = user("route-sso-app");
        String applications = "arn:aws:sso::" + ACCOUNT + ":application/ssoins-route/";
        policy(user, allow("sso-oauth:CreateTokenWithIAM", applications + "apl-one"));
        as(user, "sso-oauth").body(iamToken(applications + "apl-one")).post("/token?aws_iam=t").then().statusCode(401)
                .body("error", equalTo("invalid_client"));
        as(user, "sso-oauth").body(iamToken(applications + "apl-two")).post("/token?aws_iam=t").then().statusCode(400)
                .body(containsString("sso-oauth:CreateTokenWithIAM"));

        policy(user, allow("sso-oauth:CreateTokenWithIAM", "*") + ","
                + deny("sso-oauth:CreateTokenWithIAM", applications + "apl-two"));
        as(user, "sso-oauth").body(iamToken(applications + "apl-one")).post("/token?aws_iam=t").then().statusCode(401)
                .body("error", equalTo("invalid_client"));
        as(user, "sso-oauth").body(iamToken(applications + "apl-two")).post("/token?aws_iam=t").then().statusCode(400)
                .body(containsString("sso-oauth:CreateTokenWithIAM"));
    }

    /** A CreateTokenWithIAM request body for the application {@code clientId}, of the Authorization Code grant. */
    private static String iamToken(String clientId) {
        return "{\"clientId\":\"" + clientId + "\",\"grantType\":\"authorization_code\",\"code\":\"route\","
                + "\"redirectUri\":\"http://127.0.0.1/cb\"}";
    }

    /**
     * SageMaker Runtime's InvokeEndpoint is checked as {@code sagemaker:InvokeEndpoint} on the endpoint its path names,
     * read by the generated tables: refused with no grant and with a grant on another endpoint, and reaching the
     * service with the grant on its own, which answers that no such endpoint exists.
     */
    @Test
    void aSageMakerRuntimeInvocationIsCheckedOnTheEndpointItsPathNames() {
        String user = user("route-sagemaker");
        String endpoint = "route-endpoint-" + suffix();
        String endpoints = "arn:aws:sagemaker:us-east-1:" + ACCOUNT + ":endpoint/";
        refused(invokeEndpoint(user, endpoint), "sagemaker:InvokeEndpoint");

        policy(user, allow("sagemaker:InvokeEndpoint", endpoints + "route-other"));
        refused(invokeEndpoint(user, endpoint), "sagemaker:InvokeEndpoint");

        policy(user, allow("sagemaker:InvokeEndpoint", endpoints + endpoint));
        invokeEndpoint(user, endpoint).statusCode(400)
                .body(containsString("Endpoint " + endpoint + " of account " + ACCOUNT + " not found."));
    }

    /**
     * An invocation naming an inference component in its {@code X-Amzn-SageMaker-Inference-Component} header is
     * checked on that component too, and one naming a model of a multi-model endpoint in its
     * {@code X-Amzn-SageMaker-Target-Model} header carries it as {@code sagemaker:TargetModel}, which the SageMaker
     * guide's policy matches with {@code StringLike}.
     */
    @Test
    void aSageMakerRuntimeInvocationIsCheckedOnTheComponentAndModelItsHeadersName() {
        String user = user("route-sagemaker-headers");
        String endpoint = "route-endpoint-" + suffix();
        String region = "arn:aws:sagemaker:us-east-1:" + ACCOUNT;
        policy(user, allow("sagemaker:InvokeEndpoint", region + ":endpoint/" + endpoint));
        refused(invokeEndpoint(user, endpoint, Map.of("X-Amzn-SageMaker-Inference-Component", "route-component")),
                "inference-component/route-component");
        policy(user, allow("sagemaker:InvokeEndpoint", region + ":endpoint/" + endpoint) + ","
                + allow("sagemaker:InvokeEndpoint", region + ":inference-component/route-component"));
        invokeEndpoint(user, endpoint, Map.of("X-Amzn-SageMaker-Inference-Component", "route-component"))
                .statusCode(400);

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"sagemaker:InvokeEndpoint\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringLike\":{\"sagemaker:TargetModel\":[\"company_a/*\",\"common/*\"]}}}");
        invokeEndpoint(user, endpoint, Map.of("X-Amzn-SageMaker-Target-Model", "company_a/model.tar.gz"))
                .statusCode(400);
        refused(invokeEndpoint(user, endpoint, Map.of("X-Amzn-SageMaker-Target-Model", "company_b/model.tar.gz")),
                "sagemaker:InvokeEndpoint");
        refused(invokeEndpoint(user, endpoint), "sagemaker:InvokeEndpoint");
    }

    private ValidatableResponse invokeEndpoint(String user, String endpoint) {
        return invokeEndpoint(user, endpoint, Map.of());
    }

    private ValidatableResponse invokeEndpoint(String user, String endpoint, Map<String, String> headers) {
        return as(user, "sagemaker").headers(headers).body("{}").post("/endpoints/{name}/invocations", endpoint)
                .then();
    }

    /** Creates an MSK configuration as the admin, removed afterwards, and returns its ARN. */
    private String mskConfiguration(String name) {
        String arn = adminOf("kafka").body(mskConfigurationBody("\"name\":\"" + name + "\""))
                .post("/v1/configurations").then().statusCode(200).extract().path("arn");
        cleanup.register(() -> adminOf("kafka").delete("/v1/configurations/{arn}", arn));
        return arn;
    }

    /** An MSK CreateConfiguration body with the members naming it given, for Kafka 3.6.0. */
    private static String mskConfigurationBody(String naming) {
        String properties = Base64.getEncoder().encodeToString("auto.create.topics.enable=true".getBytes(
                StandardCharsets.UTF_8));
        return "{" + naming + ",\"kafkaVersions\":[\"3.6.0\"],\"serverProperties\":\"" + properties + "\"}";
    }

    /** Creates an MSK cluster tagged with the team as the admin, removed afterwards, and returns its ARN. */
    private String mskCluster(String name, String team) {
        String arn = adminOf("kafka").body("{\"clusterName\":\"" + name + "\",\"kafkaVersion\":\"3.6.0\","
                        + "\"tags\":{\"team\":\"" + team + "\"}}")
                .post("/v1/clusters").then().statusCode(200).extract().path("clusterArn");
        cleanup.register(() -> adminOf("kafka").delete("/v1/clusters/{arn}", arn));
        return arn;
    }

    /**
     * An Amazon MQ route is checked on the broker its path names by its id alone, whose whole ARN MQ gives, as a
     * broker's ARN also carries the name it was created with ({@code broker:<name>:<id>}): with no grant a
     * broker's read is refused, a grant on one broker's ARN reads it and refuses another, a deny on one broker's ARN
     * refuses it and leaves another, an {@code aws:ResourceTag} condition reads the tags MQ holds on a broker, and a
     * create carrying tags needs {@code mq:CreateTags} on the broker of the name it gives.
     */
    @Test
    void anAmazonMqRouteIsCheckedOnTheBrokerItsPathNames() {
        String user = user("route-mq");
        ExtractableResponse<Response> data = mqBroker("route-mq-data-" + suffix(), "data");
        ExtractableResponse<Response> web = mqBroker("route-mq-web-" + suffix(), "web");
        String dataId = data.path("brokerId");
        String dataArn = data.path("brokerArn");
        String webId = web.path("brokerId");
        String action = "mq:DescribeBroker";

        refused(as(user, "mq").get("/v1/brokers/{id}", dataId).then(), action);
        policy(user, allow(action, dataArn));
        as(user, "mq").get("/v1/brokers/{id}", dataId).then().statusCode(200);
        refused(as(user, "mq").get("/v1/brokers/{id}", webId).then(), action);

        policy(user, allow(action, "*") + "," + deny(action, dataArn));
        refused(as(user, "mq").get("/v1/brokers/{id}", dataId).then(), action);
        as(user, "mq").get("/v1/brokers/{id}", webId).then().statusCode(200);

        policy(user, onTeam("Allow", action, "data"));
        as(user, "mq").get("/v1/brokers/{id}", dataId).then().statusCode(200);
        refused(as(user, "mq").get("/v1/brokers/{id}", webId).then(), action);

        String name = "route-mq-made-" + suffix();
        policy(user, allow("mq:CreateBroker", "*"));
        refused(as(user, "mq").body(mqBrokerBody(name, "data")).post("/v1/brokers").then(), "mq:CreateTags");
        policy(user, allow("mq:CreateBroker", "*") + ","
                + allow("mq:CreateTags", "arn:aws:mq:us-east-1:" + ACCOUNT + ":broker:" + name + ":*"));
        String made = as(user, "mq").body(mqBrokerBody(name, "data")).post("/v1/brokers").then().statusCode(200)
                .extract().path("brokerId");
        cleanup.register(() -> adminOf("mq").delete("/v1/brokers/{id}", made));
    }

    /** Creates an Amazon MQ broker tagged with the team as the admin, removed afterwards, and returns its answer. */
    private ExtractableResponse<Response> mqBroker(String name, String team) {
        ExtractableResponse<Response> broker = adminOf("mq").body(mqBrokerBody(name, team)).post("/v1/brokers")
                .then().statusCode(200).extract();
        String id = broker.path("brokerId");
        cleanup.register(() -> adminOf("mq").delete("/v1/brokers/{id}", id));
        return broker;
    }

    /** The body of a create of a RabbitMQ broker of the name, tagged with the team. */
    private static String mqBrokerBody(String name, String team) {
        return "{\"brokerName\":\"" + name + "\",\"engineType\":\"RABBITMQ\",\"deploymentMode\":\"SINGLE_INSTANCE\","
                + "\"hostInstanceType\":\"mq.t3.micro\",\"publiclyAccessible\":false,"
                + "\"users\":[{\"username\":\"admin\",\"password\":\"AdminPass123\"}],"
                + "\"tags\":{\"team\":\"" + team + "\"}}";
    }

    /**
     * A DLM route is checked as the generated table reads it: a tag route on the lifecycle policy its path names,
     * with no grant refused, a grant on one policy's ARN reading it and refusing another, a deny on one policy's ARN
     * refusing it and leaving another, and an {@code aws:ResourceTag} condition reading the tags DLM holds on a
     * policy; a route naming a policy by its {@code PolicyId} on {@code *}, as the table fills no policy from that id.
     */
    @Test
    void aDlmRouteIsCheckedOnThePolicyItsPathNames() {
        String user = user("route-dlm");
        String policies = "arn:aws:dlm:us-east-1:" + ACCOUNT + ":policy/";
        String data = policies + dlmPolicy("data");
        String web = policies + dlmPolicy("web");
        String action = "dlm:ListTagsForResource";

        refused(dlmTags(user, data), action);
        policy(user, allow(action, data));
        dlmTags(user, data).statusCode(200);
        refused(dlmTags(user, web), action);

        policy(user, allow(action, "*") + "," + deny(action, data));
        refused(dlmTags(user, data), action);
        dlmTags(user, web).statusCode(200);

        policy(user, onTeam("Allow", action, "data"));
        dlmTags(user, data).statusCode(200);
        refused(dlmTags(user, web), action);

        String id = data.substring(policies.length());
        refused(as(user, "dlm").get("/policies/{id}", id).then(), "dlm:GetLifecyclePolicy");
        policy(user, allow("dlm:GetLifecyclePolicy", "*"));
        as(user, "dlm").get("/policies/{id}", id).then().statusCode(200);
    }

    /**
     * A DLM create passes the role its {@code ExecutionRoleArn} names to DLM, which needs {@code iam:PassRole} on that
     * role, and the tags it carries need {@code dlm:TagResource} beside {@code dlm:CreateLifecyclePolicy}, checked on
     * {@code *}: the generated table names the policy a create makes by its {@code DefaultPolicy}, which this request
     * leaves out.
     */
    @Test
    void aDlmCreateNeedsItsRolePassedAndTagResource() {
        String user = user("route-dlm-create");
        String role = "arn:aws:iam::" + ACCOUNT + ":role/route-dlm";
        String policies = "arn:aws:dlm:us-east-1:" + ACCOUNT + ":policy/";
        String body = dlmPolicyBody(role, "data");
        String create = allow("dlm:CreateLifecyclePolicy", "*");

        policy(user, create + "," + allow("dlm:TagResource", "*"));
        as(user, "dlm").body(body).post("/policies").then().statusCode(403).body(containsString("iam:PassRole"));
        policy(user, create + "," + allow("iam:PassRole", role) + "," + allow("dlm:TagResource", policies + "other"));
        refused(as(user, "dlm").body(body).post("/policies").then(), "dlm:TagResource");
        policy(user, create + "," + allow("iam:PassRole", role) + "," + allow("dlm:TagResource", "*"));
        String id = as(user, "dlm").body(body).post("/policies").then().statusCode(200).extract().path("PolicyId");
        cleanup.register(() -> adminOf("dlm").delete("/policies/{id}", id));
    }

    /** Lists the tags of the DLM lifecycle policy of the ARN as the user, its ARN encoded in the path as SDKs do. */
    private ValidatableResponse dlmTags(String user, String arn) {
        return as(user, "dlm").get("/tags/{arn}", arn).then();
    }

    /** Creates a DLM lifecycle policy tagged with the team as the admin, removed afterwards, and returns its id. */
    private String dlmPolicy(String team) {
        String id = adminOf("dlm").body(dlmPolicyBody("arn:aws:iam::" + ACCOUNT + ":role/route-dlm", team))
                .post("/policies").then().statusCode(200).extract().path("PolicyId");
        cleanup.register(() -> adminOf("dlm").delete("/policies/{id}", id));
        return id;
    }

    /** The body of a create of an EBS snapshot lifecycle policy run by the role, tagged with the team. */
    private static String dlmPolicyBody(String role, String team) {
        return "{\"ExecutionRoleArn\":\"" + role + "\",\"Description\":\"route-dlm\",\"State\":\"ENABLED\","
                + "\"Tags\":{\"team\":\"" + team + "\"},\"PolicyDetails\":{\"PolicyType\":\"EBS_SNAPSHOT_MANAGEMENT\","
                + "\"ResourceTypes\":[\"VOLUME\"],\"TargetTags\":[{\"Key\":\"backup\",\"Value\":\"true\"}],"
                + "\"Schedules\":[{\"Name\":\"daily\",\"CreateRule\":{\"Interval\":24,\"IntervalUnit\":\"HOURS\"},"
                + "\"RetainRule\":{\"Count\":7}}]}}";
    }

    /**
     * An MWAA route is checked on the environment its path names, read by the generated table: with no grant the read
     * is refused, a grant on one environment reads it and refuses another, and an {@code aws:ResourceTag} condition
     * reads the tags MWAA holds on it.
     */
    @Test
    void anMwaaRouteIsCheckedOnTheEnvironmentItsPathNames() {
        String user = user("route-mwaa");
        String data = mwaaEnvironment("route-mwaa-data-" + suffix(), "data");
        String web = mwaaEnvironment("route-mwaa-web-" + suffix(), "web");
        String arn = "arn:aws:airflow:us-east-1:" + ACCOUNT + ":environment/";

        refused(as(user, "airflow").get("/environments/" + data).then(), "airflow:GetEnvironment");
        policy(user, allow("airflow:GetEnvironment", arn + data));
        as(user, "airflow").get("/environments/" + data).then().statusCode(200);
        refused(as(user, "airflow").get("/environments/" + web).then(), "airflow:GetEnvironment");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"airflow:GetEnvironment\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "airflow").get("/environments/" + data).then().statusCode(200);
        refused(as(user, "airflow").get("/environments/" + web).then(), "airflow:GetEnvironment");
    }

    /**
     * A web login and a REST API call are checked on the ARN of each Airflow role of the environment, one a policy
     * allows being enough: the caller signs in as an Airflow user of their own, and another environment's role, or a
     * denial of every role, refuses them.
     */
    @Test
    void anMwaaLoginNeedsOneOfTheEnvironmentsAirflowRoles() {
        String user = user("route-mwaa-role");
        String name = mwaaEnvironment("route-mwaa-role-" + suffix(), "data");
        String other = mwaaEnvironment("route-mwaa-role-" + suffix(), "web");
        String role = "arn:aws:airflow:us-east-1:" + ACCOUNT + ":role/";
        String call = "{\"Path\":\"/dags\",\"Method\":\"GET\"}";

        policy(user, allow("airflow:GetEnvironment", "*"));
        refused(as(user, "airflow").post("/webtoken/" + name).then(), "airflow:CreateWebLoginToken");
        refused(as(user, "airflow").body(call).post("/restapi/" + name).then(), "airflow:InvokeRestApi");

        policy(user, allow("airflow:CreateWebLoginToken", role + name + "/Viewer") + ","
                + allow("airflow:InvokeRestApi", role + name + "/Op"));
        as(user, "airflow").post("/webtoken/" + name).then().statusCode(200)
                .body("AirflowIdentity", startsWith("user:route-mwaa-role-"));
        // The mocked environment has no Airflow to call.
        as(user, "airflow").body(call).post("/restapi/" + name).then()
                .statusCode(404).body(containsString("mock mode"));
        refused(as(user, "airflow").post("/webtoken/" + other).then(), "airflow:CreateWebLoginToken");
        refused(as(user, "airflow").body(call).post("/restapi/" + other).then(), "airflow:InvokeRestApi");

        policy(user, allow("airflow:CreateWebLoginToken", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"airflow:*\","
                + "\"Resource\":\"" + role + name + "/*\"}");
        refused(as(user, "airflow").post("/webtoken/" + name).then(), "airflow:CreateWebLoginToken");
    }

    /**
     * An environment with a customer managed key has Amazon MWAA ask AWS KMS for the key as the caller: refused
     * {@code kms:DescribeKey} or a grant, they get no environment, and a grant is allowed by the conditions a request
     * MWAA makes for them carries.
     */
    @Test
    void anMwaaEnvironmentsKeyIsItsCreatorsToUse() {
        String user = user("route-mwaa-key");
        String name = "route-mwaa-key-" + suffix();
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ADMIN, "kms"), "alias/" + name);
        String body = "{\"ExecutionRoleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/mwaa-execution-role\","
                + "\"SourceBucketArn\":\"arn:aws:s3:::route-mwaa-bucket\",\"DagS3Path\":\"dags\","
                + "\"NetworkConfiguration\":{\"SubnetIds\":[\"subnet-1\",\"subnet-2\"],"
                + "\"SecurityGroupIds\":[\"sg-1\"]},\"KmsKey\":\"" + key.substring(key.lastIndexOf('/') + 1) + "\"}";
        String create = allow("airflow:CreateEnvironment", "*") + "," + allow("iam:PassRole", "*");
        String describe = create + "," + allow("kms:DescribeKey", key);
        cleanup.register(() -> adminOf("airflow").delete("/environments/" + name));

        policy(user, create);
        refused(as(user, "airflow").body(body).put("/environments/" + name).then(), "kms:DescribeKey");
        policy(user, describe);
        refused(as(user, "airflow").body(body).put("/environments/" + name).then(), "kms:CreateGrant");
        adminOf("airflow").get("/environments/" + name).then().statusCode(404);

        policy(user, describe + ",{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"StringEquals\":{"
                + "\"kms:ViaService\":\"airflow.us-east-1.amazonaws.com\"}}}");
        as(user, "airflow").body(body).put("/environments/" + name).then().statusCode(200);
    }

    /**
     * Another account's environment is that account's to grant on, and MWAA holds no resource-based policy, so a
     * caller's allow of its own never reaches it, whether or not a tag condition in it matches the environment's tags.
     */
    @Test
    void anotherAccountsMwaaEnvironmentIsRefusedWhateverItsTags() {
        String name = "route-mwaa-peer-" + suffix();
        given().header("Authorization", auth(PEER, "airflow")).contentType("application/json")
                .body("{\"ExecutionRoleArn\":\"arn:aws:iam::" + PEER + ":role/mwaa-execution-role\","
                        + "\"SourceBucketArn\":\"arn:aws:s3:::route-mwaa-bucket\",\"DagS3Path\":\"dags\","
                        + "\"NetworkConfiguration\":{\"SubnetIds\":[\"subnet-1\",\"subnet-2\"],"
                        + "\"SecurityGroupIds\":[\"sg-1\"]},\"Tags\":{\"team\":\"data\"}}")
                .put("/environments/" + name).then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", auth(PEER, "airflow"))
                .delete("/environments/" + name));
        String peer = "arn:aws:airflow:us-east-1:" + PEER + ":environment/" + name;
        String user = user("route-mwaa-peer");

        for (String team : List.of("data", "web")) {
            policy(user, "{\"Effect\":\"Allow\",\"Action\":\"airflow:ListTagsForResource\",\"Resource\":\"*\","
                    + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"" + team + "\"}}}");
            refused(as(user, "airflow").urlEncodingEnabled(false).get("/tags/" + encoded(peer)).then(),
                    "airflow:ListTagsForResource");
        }
        // Where the caller's own policy allows it, the owner's side is what refuses it.
        policy(user, allow("airflow:ListTagsForResource", peer));
        as(user, "airflow").urlEncodingEnabled(false).get("/tags/" + encoded(peer)).then().statusCode(403)
                .body(containsString("because no resource-based policy allows"));
    }

    /** Creates an MWAA environment tagged with the team as the admin, removed afterwards, and returns its name. */
    private String mwaaEnvironment(String name, String team) {
        adminOf("airflow").body("{\"ExecutionRoleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/mwaa-execution-role\","
                        + "\"SourceBucketArn\":\"arn:aws:s3:::route-mwaa-bucket\",\"DagS3Path\":\"dags\","
                        + "\"NetworkConfiguration\":{\"SubnetIds\":[\"subnet-1\",\"subnet-2\"],"
                        + "\"SecurityGroupIds\":[\"sg-1\"]},\"Tags\":{\"team\":\"" + team + "\"}}")
                .put("/environments/" + name).then().statusCode(200);
        cleanup.register(() -> adminOf("airflow").delete("/environments/" + name));
        return name;
    }

    /**
     * A CloudWatch RUM route is checked on the app monitor its path names, read by the generated table: with no grant
     * the read is refused, a grant on one monitor reads it and refuses another, and an {@code aws:ResourceTag}
     * condition reads the tags RUM holds on it. A create is checked on the monitor its {@code Name} makes, and the
     * guest role its configuration names, an IAM role's ARN, is not taken for a monitor; the tags a create carries
     * need {@code rum:TagResource} on the monitor it makes.
     */
    @Test
    void aRumRouteIsCheckedOnTheAppMonitorItsPathNames() {
        String user = user("route-rum");
        String data = rumAppMonitor("route-rum-data-" + suffix(), "data");
        String web = rumAppMonitor("route-rum-web-" + suffix(), "web");
        String arn = "arn:aws:rum:us-east-1:" + ACCOUNT + ":appmonitor/";

        refused(as(user, "rum").get("/appmonitor/" + data).then(), "rum:GetAppMonitor");
        policy(user, allow("rum:GetAppMonitor", arn + data));
        as(user, "rum").get("/appmonitor/" + data).then().statusCode(200);
        refused(as(user, "rum").get("/appmonitor/" + web).then(), "rum:GetAppMonitor");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"rum:GetAppMonitor\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "rum").get("/appmonitor/" + data).then().statusCode(200);
        refused(as(user, "rum").get("/appmonitor/" + web).then(), "rum:GetAppMonitor");

        String plain = "route-rum-made-" + suffix();
        String tagged = "route-rum-tagged-" + suffix();
        policy(user, allow("rum:CreateAppMonitor", arn + plain) + "," + allow("rum:CreateAppMonitor", arn + tagged));
        as(user, "rum").body("{\"Name\":\"" + plain + "\",\"Domain\":\"localhost\",\"AppMonitorConfiguration\":{"
                + "\"GuestRoleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/rum-guest\"}}").post("/appmonitor").then()
                .statusCode(200);
        cleanup.register(() -> adminOf("rum").delete("/appmonitor/" + plain));
        String taggedBody = "{\"Name\":\"" + tagged + "\",\"Domain\":\"localhost\",\"Tags\":{\"team\":\"data\"}}";
        refused(as(user, "rum").body(taggedBody).post("/appmonitor").then(), "rum:TagResource");
        policy(user, allow("rum:CreateAppMonitor", arn + tagged) + "," + allow("rum:TagResource", arn + tagged));
        as(user, "rum").body(taggedBody).post("/appmonitor").then().statusCode(200);
        cleanup.register(() -> adminOf("rum").delete("/appmonitor/" + tagged));
    }

    /** Creates a RUM app monitor tagged with the team as the admin, removed afterwards, and returns its name. */
    private String rumAppMonitor(String name, String team) {
        adminOf("rum").body("{\"Name\":\"" + name + "\",\"Domain\":\"localhost\",\"Tags\":{\"team\":\"" + team
                + "\"}}").post("/appmonitor").then().statusCode(200);
        cleanup.register(() -> adminOf("rum").delete("/appmonitor/" + name));
        return name;
    }

    /**
     * A Detective route is checked on the behavior graph its body names by its ARN, read by the generated table: with
     * no grant listing its members is refused, as it is under a grant on another graph, and a grant on the graph lets
     * the request through to Detective, which has no graph enabled here to answer for. An operation the Service
     * Reference gives no resource type is checked on {@code *}: listing the organization's administrator accounts is
     * refused until a grant of its action lets it through.
     */
    @Test
    void aDetectiveRouteIsCheckedOnTheGraphItsBodyNames() {
        String user = user("route-detective");
        String graph = "arn:aws:detective:us-east-1:" + ACCOUNT + ":graph:" + "0".repeat(31) + "1";
        String other = graph.substring(0, graph.length() - 1) + "2";
        String list = "{\"GraphArn\":\"" + graph + "\"}";

        refused(as(user, "detective").body(list).post("/graph/members/list").then(), "detective:ListMembers");
        policy(user, allow("detective:ListMembers", other));
        refused(as(user, "detective").body(list).post("/graph/members/list").then(), "detective:ListMembers");
        policy(user, allow("detective:ListMembers", graph));
        as(user, "detective").body(list).post("/graph/members/list").then().statusCode(404);

        refused(as(user, "detective").body("{}").post("/orgs/adminAccountslist").then(),
                "detective:ListOrganizationAdminAccount");
        policy(user, allow("detective:ListOrganizationAdminAccount", "*"));
        as(user, "detective").body("{}").post("/orgs/adminAccountslist").then().statusCode(200);
    }

    /**
     * An AppIntegrations route is checked on the integration its request names, read by the generated table: an event
     * integration by the name its path gives, an {@code aws:ResourceTag} condition reading the tags AppIntegrations
     * holds on it, the tags a create carries needing {@code app-integrations:TagResource} on the event integration it
     * makes, the data integration a create names, found by its name, as its ARN carries the id it mints, and the one a
     * request names by its id, by that id alone.
     */
    @Test
    void anAppIntegrationsRouteIsCheckedOnTheIntegrationItsRequestNames() {
        String user = user("route-appintegrations");
        String data = appEventIntegration("route-ai-data-" + suffix(), "data");
        String web = appEventIntegration("route-ai-web-" + suffix(), "web");
        String arn = "arn:aws:app-integrations:us-east-1:" + ACCOUNT + ":";
        String get = "app-integrations:GetEventIntegration";

        refused(as(user, "app-integrations").get("/eventIntegrations/" + data).then(), get);
        policy(user, allow(get, arn + "event-integration/" + data));
        as(user, "app-integrations").get("/eventIntegrations/" + data).then().statusCode(200);
        refused(as(user, "app-integrations").get("/eventIntegrations/" + web).then(), get);

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"" + get + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "app-integrations").get("/eventIntegrations/" + data).then().statusCode(200);
        refused(as(user, "app-integrations").get("/eventIntegrations/" + web).then(), get);

        String tagged = "route-ai-tagged-" + suffix();
        String made = arn + "event-integration/" + tagged;
        String createEvent = "app-integrations:CreateEventIntegration";
        String taggedBody = "{\"Name\":\"" + tagged + "\",\"EventBridgeBus\":\"default\","
                + "\"EventFilter\":{\"Source\":\"aws.partner/example.com/1\"},\"Tags\":{\"team\":\"data\"}}";
        policy(user, allow(createEvent, made));
        refused(as(user, "app-integrations").body(taggedBody).post("/eventIntegrations").then(),
                "app-integrations:TagResource");
        policy(user, allow(createEvent, made) + "," + allow("app-integrations:TagResource", made));
        as(user, "app-integrations").body(taggedBody).post("/eventIntegrations").then().statusCode(200);
        cleanup.register(() -> adminOf("app-integrations").delete("/eventIntegrations/" + tagged));

        String name = "route-ai-dataset-" + suffix();
        String create = "{\"Name\":\"" + name + "\",\"KmsKey\":\"arn:aws:kms:us-east-1:" + ACCOUNT + ":key/route\","
                + "\"SourceURI\":\"Salesforce://AppFlow/route\"}";
        String existing = adminOf("app-integrations").body(create).post("/dataIntegrations").then().statusCode(200)
                .extract().path("Arn");
        String id = existing.substring(existing.lastIndexOf('/') + 1);
        cleanup.register(() -> adminOf("app-integrations").delete("/dataIntegrations/" + id));
        String createAction = "app-integrations:CreateDataIntegration";
        policy(user, allow(createAction, arn + "data-integration/other"));
        refused(as(user, "app-integrations").body(create).post("/dataIntegrations").then(), createAction);
        policy(user, allow(createAction, existing));
        as(user, "app-integrations").body(create).post("/dataIntegrations").then().statusCode(409);

        // A request naming a data integration by its id is checked on that one, never on another whose name is the id.
        String namedLikeTheId = adminOf("app-integrations").body(create.replace(name, id)).post("/dataIntegrations")
                .then().statusCode(200).extract().path("Arn");
        String other = namedLikeTheId.substring(namedLikeTheId.lastIndexOf('/') + 1);
        cleanup.register(() -> adminOf("app-integrations").delete("/dataIntegrations/" + other));
        String getData = "app-integrations:GetDataIntegration";
        policy(user, allow(getData, namedLikeTheId));
        refused(as(user, "app-integrations").get("/dataIntegrations/" + id).then(), getData);
        policy(user, allow(getData, existing));
        as(user, "app-integrations").get("/dataIntegrations/" + id).then().statusCode(200);
    }

    /** Creates an AppIntegrations event integration tagged with the team as the admin, removed afterwards. */
    private String appEventIntegration(String name, String team) {
        adminOf("app-integrations").body("{\"Name\":\"" + name + "\",\"EventBridgeBus\":\"default\","
                + "\"EventFilter\":{\"Source\":\"aws.partner/example.com/1\"},\"Tags\":{\"team\":\"" + team
                + "\"}}").post("/eventIntegrations").then().statusCode(200);
        cleanup.register(() -> adminOf("app-integrations").delete("/eventIntegrations/" + name));
        return name;
    }

    /**
     * An Amazon Connect route is checked on the instance its path names, read by the generated table: with no grant the
     * read is refused, a grant on one instance reads it and refuses another, and an {@code aws:ResourceTag} condition
     * reads the tags Connect holds on it.
     */
    @Test
    void aConnectRouteIsCheckedOnTheInstanceItsPathNames() {
        String user = user("route-connect");
        String data = connectInstance("route-connect-data-" + suffix(), "data");
        String web = connectInstance("route-connect-web-" + suffix(), "web");
        String arn = "arn:aws:connect:us-east-1:" + ACCOUNT + ":instance/";

        refused(as(user, "connect").get("/instance/" + data).then(), "connect:DescribeInstance");
        policy(user, allow("connect:DescribeInstance", arn + data));
        as(user, "connect").get("/instance/" + data).then().statusCode(200);
        refused(as(user, "connect").get("/instance/" + web).then(), "connect:DescribeInstance");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"connect:DescribeInstance\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "connect").get("/instance/" + data).then().statusCode(200);
        refused(as(user, "connect").get("/instance/" + web).then(), "connect:DescribeInstance");
    }

    /**
     * An instance-specific deny on Amazon Connect holds whichever form the path gives the instance in: by its id, by
     * its own ARN, which names it, by an ARN of another shape, which Connect refuses rather than read for the id after
     * its first slash, and by its ARN in another Region, which is checked on the request's instance of that id too.
     */
    @Test
    void aConnectInstanceDenyHoldsWhateverFormThePathGivesIt() {
        String user = user("route-connect-deny");
        String id = connectInstance("route-connect-deny-" + suffix(), "data");
        String arn = "arn:aws:connect:us-east-1:" + ACCOUNT + ":instance/" + id;
        policy(user, allow("connect:DescribeInstance", "*") + "," + deny("connect:DescribeInstance", arn));

        refused(as(user, "connect").get("/instance/" + id).then(), "connect:DescribeInstance");
        refused(as(user, "connect").urlEncodingEnabled(false).get("/instance/" + encoded(arn)).then(),
                "connect:DescribeInstance");
        as(user, "connect").urlEncodingEnabled(false).get("/instance/" + encoded("arn:aws:connect:us-east-1::other/"
                + id)).then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        refused(as(user, "connect").urlEncodingEnabled(false).get("/instance/" + encoded(arn.replace(":us-east-1:",
                ":us-west-2:"))).then(), "connect:DescribeInstance");
    }

    /**
     * A Connect instance create carrying tags needs {@code connect:TagResource} on the instance it makes, whose id
     * Connect mints, beside {@code connect:CreateInstance}.
     */
    @Test
    void aTaggedConnectInstanceCreateNeedsTagResource() {
        String user = user("route-connect-create");
        String instances = "arn:aws:connect:us-east-1:" + ACCOUNT + ":instance/";
        String body = "{\"IdentityManagementType\":\"CONNECT_MANAGED\",\"InstanceAlias\":\"route-connect-made-"
                + suffix() + "\",\"InboundCallsEnabled\":true,\"OutboundCallsEnabled\":false,"
                + "\"Tags\":{\"team\":\"data\"}}";

        policy(user, allow("connect:CreateInstance", "*") + "," + allow("connect:TagResource", instances + "other"));
        refused(as(user, "connect").body(body).put("/instance").then(), "connect:TagResource");
        policy(user, allow("connect:CreateInstance", "*") + "," + allow("connect:TagResource", instances + "*"));
        String id = as(user, "connect").body(body).put("/instance").then().statusCode(200).extract().path("Id");
        cleanup.register(() -> adminOf("connect").delete("/instance/" + id));
    }

    /** Creates an Amazon Connect instance tagged with the team as the admin, removed afterwards, and returns its id. */
    private String connectInstance(String alias, String team) {
        String id = adminOf("connect").body("{\"IdentityManagementType\":\"CONNECT_MANAGED\",\"InstanceAlias\":\""
                        + alias + "\",\"InboundCallsEnabled\":true,\"OutboundCallsEnabled\":false,"
                        + "\"Tags\":{\"team\":\"" + team + "\"}}")
                .put("/instance").then().statusCode(200).extract().path("Id");
        cleanup.register(() -> adminOf("connect").delete("/instance/" + id));
        return id;
    }

    /**
     * A Bedrock AgentCore control route is checked on the gateway its path names, read by the generated table: with no
     * grant the read is refused, a grant on one gateway reads it and refuses another, and an {@code aws:ResourceTag}
     * condition reads the tags AgentCore holds on it.
     */
    @Test
    void aBedrockAgentCoreRouteIsCheckedOnTheGatewayItsPathNames() {
        String user = user("route-agentcore");
        String data = agentCoreGateway("route-agentcore-data-" + suffix(), "data");
        String web = agentCoreGateway("route-agentcore-web-" + suffix(), "web");
        String arn = "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT + ":gateway/";
        String action = "bedrock-agentcore:GetGateway";

        refused(as(user, "bedrock-agentcore").get("/gateways/" + data + "/").then(), action);
        policy(user, allow(action, arn + data));
        as(user, "bedrock-agentcore").get("/gateways/" + data + "/").then().statusCode(200);
        refused(as(user, "bedrock-agentcore").get("/gateways/" + web + "/").then(), action);

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}");
        as(user, "bedrock-agentcore").get("/gateways/" + data + "/").then().statusCode(200);
        refused(as(user, "bedrock-agentcore").get("/gateways/" + web + "/").then(), action);
    }

    /**
     * An AgentCore gateway create passes the role its {@code roleArn} names to AgentCore, which needs
     * {@code iam:PassRole} on that role, and the tags it carries need {@code bedrock-agentcore:TagResource} on the
     * gateway it makes, whose id AgentCore mints, beside {@code bedrock-agentcore:CreateGateway}.
     */
    @Test
    void aBedrockAgentCoreGatewayCreateNeedsItsRolePassedAndTagResource() {
        String user = user("route-agentcore-create");
        String role = "arn:aws:iam::" + ACCOUNT + ":role/route-agentcore-gateway";
        String gateways = "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT + ":gateway/";
        String body = "{\"name\":\"route-agentcore-made-" + suffix() + "\",\"authorizerType\":\"AWS_IAM\","
                + "\"roleArn\":\"" + role + "\",\"tags\":{\"team\":\"data\"}}";
        String create = allow("bedrock-agentcore:CreateGateway", "*");

        policy(user, create + "," + allow("bedrock-agentcore:TagResource", gateways + "*"));
        as(user, "bedrock-agentcore").body(body).post("/gateways/").then().statusCode(403)
                .body(containsString("iam:PassRole"));
        policy(user, create + "," + allow("iam:PassRole", role) + ","
                + allow("bedrock-agentcore:TagResource", gateways + "other"));
        refused(as(user, "bedrock-agentcore").body(body).post("/gateways/").then(), "bedrock-agentcore:TagResource");
        policy(user, create + "," + allow("iam:PassRole", role) + ","
                + allow("bedrock-agentcore:TagResource", gateways + "*"));
        String id = as(user, "bedrock-agentcore").body(body).post("/gateways/").then().statusCode(202)
                .extract().path("gatewayId");
        cleanup.register(() -> adminOf("bedrock-agentcore").delete("/gateways/" + id + "/"));
    }

    /**
     * A Bedrock AgentCore data plane route is checked on the memory its path names: an event is written to a memory
     * only under a grant on that memory.
     */
    @Test
    void aBedrockAgentCoreEventIsCheckedOnTheMemoryItsPathNames() {
        String user = user("route-agentcore-event");
        String memory = adminOf("bedrock-agentcore").body("{\"name\":\"routeAgentCoreMemory" + suffix()
                        + "\",\"eventExpiryDuration\":30}")
                .post("/memories/create").then().statusCode(202).extract().path("memory.id");
        cleanup.register(() -> adminOf("bedrock-agentcore").delete("/memories/" + memory + "/delete"));
        String memories = "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT + ":memory/";
        String event = "{\"actorId\":\"actor-1\",\"eventTimestamp\":1789300800,\"payload\":[]}";
        String action = "bedrock-agentcore:CreateEvent";

        refused(as(user, "bedrock-agentcore").body(event).post("/memories/" + memory + "/events").then(), action);
        policy(user, allow(action, memories + "other"));
        refused(as(user, "bedrock-agentcore").body(event).post("/memories/" + memory + "/events").then(), action);
        policy(user, allow(action, memories + memory));
        as(user, "bedrock-agentcore").body(event).post("/memories/" + memory + "/events").then().statusCode(201);
    }

    /**
     * An AgentCore tool keeps its tags with the tool, which an {@code aws:ResourceTag} condition reads: a grant on the
     * browsers of one team reads that team's browser and refuses another's.
     */
    @Test
    void aBedrockAgentCoreBrowserIsCheckedOnTheTagsItHolds() {
        String user = user("route-agentcore-browser");
        String data = agentCoreBrowser("routeAgentCoreData" + suffix(), "data");
        String web = agentCoreBrowser("routeAgentCoreWeb" + suffix(), "web");
        String action = "bedrock-agentcore:GetBrowser";

        refused(as(user, "bedrock-agentcore").get("/browsers/" + data).then(), action);
        policy(user, onTeam("Allow", action, "data"));
        as(user, "bedrock-agentcore").get("/browsers/" + data).then().statusCode(200);
        refused(as(user, "bedrock-agentcore").get("/browsers/" + web).then(), action);
    }

    /**
     * A deny on a runtime's tags holds whichever spelling of the runtime a tag route is sent: its ARN, or its ARN with
     * a qualifier, which the tag routes read as the runtime. The {@code agentEndpoint/<uuid>} form Floci minted before
     * AgentCore's own names no AWS resource, so the tag routes refuse it rather than reach the endpoint past the deny.
     */
    @Test
    void aBedrockAgentCoreTagDenyHoldsForEverySpellingOfTheRuntime() {
        String user = user("route-agentcore-spelling");
        ExtractableResponse<Response> runtime = adminOf("bedrock-agentcore").body("{\"agentRuntimeName\":"
                        + "\"routeAgentCoreRuntime" + suffix() + "\",\"agentRuntimeArtifact\":"
                        + "{\"containerConfiguration\":{\"containerUri\":\"x:latest\"}},"
                        + "\"networkConfiguration\":{\"networkMode\":\"PUBLIC\"},"
                        + "\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/route-agentcore-runtime\","
                        + "\"tags\":{\"team\":\"data\"}}")
                .put("/runtimes/").then().statusCode(202).extract();
        String id = runtime.path("agentRuntimeId");
        String arn = runtime.path("agentRuntimeArn");
        cleanup.register(() -> adminOf("bedrock-agentcore").delete("/runtimes/" + id + "/"));
        adminOf("bedrock-agentcore").body("{\"name\":\"prod\",\"tags\":{\"team\":\"data\"}}")
                .put("/runtimes/" + id + "/runtime-endpoints/").then().statusCode(202);
        String endpoint = adminOf("bedrock-agentcore").get("/runtimes/" + id + "/runtime-endpoints/prod/")
                .then().statusCode(200).extract().path("id");
        String action = "bedrock-agentcore:ListTagsForResource";

        policy(user, allow(action, "*") + "," + onTeam("Deny", action, "data"));
        refused(as(user, "bedrock-agentcore").get("/tags/{arn}", arn).then(), action);
        refused(as(user, "bedrock-agentcore").get("/tags/{arn}", arn + ":DEFAULT").then(), action);
        as(user, "bedrock-agentcore").get("/tags/{arn}", "arn:aws:bedrock-agentcore:us-east-1:" + ACCOUNT
                + ":agentEndpoint/" + endpoint).then().statusCode(400).body(containsString("ValidationException"));
    }

    /**
     * Bedrock AgentCore's {@code GetAgentRuntimeEndpoint}, {@code UpdateAgentRuntimeEndpoint} and
     * {@code DeleteAgentRuntimeEndpoint} are checked on the endpoint their {@code endpointName} names, besides its
     * runtime, as the Service Reference gives the endpoint's ARN
     * ({@code runtime/${RuntimeId}/runtime-endpoint/${Name}}): a grant on one endpoint of a runtime lets requests for
     * it through, and refuses them for the runtime's other one.
     */
    @Test
    void agentRuntimeEndpointCallsAreCheckedOnTheEndpointTheyName() {
        ExtractableResponse<Response> runtime = adminOf("bedrock-agentcore").body("{\"agentRuntimeName\":"
                        + "\"routeAgentCoreEndpoints" + suffix() + "\",\"agentRuntimeArtifact\":"
                        + "{\"containerConfiguration\":{\"containerUri\":\"x:latest\"}},"
                        + "\"networkConfiguration\":{\"networkMode\":\"PUBLIC\"},"
                        + "\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/route-agentcore-runtime\"}")
                .put("/runtimes/").then().statusCode(202).extract();
        String id = runtime.path("agentRuntimeId");
        String runtimeArn = runtime.path("agentRuntimeArn");
        cleanup.register(() -> adminOf("bedrock-agentcore").delete("/runtimes/" + id + "/"));
        for (String name : new String[] {"granted", "other"}) {
            adminOf("bedrock-agentcore").body("{\"name\":\"" + name + "\"}")
                    .put("/runtimes/" + id + "/runtime-endpoints/").then().statusCode(202);
        }
        String user = user("route-agentcore-endpoints");
        List<String> grants = new ArrayList<>();
        for (String action : new String[] {"bedrock-agentcore:GetAgentRuntimeEndpoint",
                "bedrock-agentcore:UpdateAgentRuntimeEndpoint", "bedrock-agentcore:DeleteAgentRuntimeEndpoint"}) {
            grants.add(allow(action, runtimeArn));
            grants.add(allow(action, runtimeArn + "/runtime-endpoint/granted"));
        }
        policy(user, String.join(",", grants));
        String endpoints = "/runtimes/" + id + "/runtime-endpoints/";

        refused(as(user, "bedrock-agentcore").get(endpoints + "other/").then(),
                "bedrock-agentcore:GetAgentRuntimeEndpoint");
        refused(as(user, "bedrock-agentcore").body("{}").put(endpoints + "other/").then(),
                "bedrock-agentcore:UpdateAgentRuntimeEndpoint");
        refused(as(user, "bedrock-agentcore").delete(endpoints + "other/").then(),
                "bedrock-agentcore:DeleteAgentRuntimeEndpoint");
        as(user, "bedrock-agentcore").get(endpoints + "granted/").then().statusCode(200);
        as(user, "bedrock-agentcore").body("{}").put(endpoints + "granted/").then().statusCode(202);
        as(user, "bedrock-agentcore").delete(endpoints + "granted/").then().statusCode(202);
    }

    /** Creates an AgentCore browser tagged with the team as the admin, removed afterwards, and returns its id. */
    private String agentCoreBrowser(String name, String team) {
        String id = adminOf("bedrock-agentcore").body("{\"name\":\"" + name + "\","
                        + "\"networkConfiguration\":{\"networkMode\":\"PUBLIC\"},\"tags\":{\"team\":\"" + team + "\"}}")
                .put("/browsers").then().statusCode(202).extract().path("browserId");
        cleanup.register(() -> adminOf("bedrock-agentcore").delete("/browsers/" + id));
        return id;
    }

    /** Creates an AgentCore gateway tagged with the team as the admin, removed afterwards, and returns its id. */
    private String agentCoreGateway(String name, String team) {
        String id = adminOf("bedrock-agentcore").body("{\"name\":\"" + name + "\",\"authorizerType\":\"AWS_IAM\","
                        + "\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/route-agentcore-gateway\","
                        + "\"tags\":{\"team\":\"" + team + "\"}}")
                .post("/gateways/").then().statusCode(202).extract().path("gatewayId");
        cleanup.register(() -> adminOf("bedrock-agentcore").delete("/gateways/" + id + "/"));
        return id;
    }

    /**
     * A Batch route is checked on the resource its request names, read by the generated table: a job queue by its name,
     * the compute environments a queue's order names, the job definition revision a name and revision names, and the
     * revision a definition's name alone names when a job is submitted, its latest active one, as Batch resolves them
     * ("the request ARN includes the revision"), so a grant on one revision does not cover another.
     */
    @Test
    void aBatchRouteIsCheckedOnTheQueueOrTheJobDefinitionRevisionItNames() {
        String user = user("route-batch");
        String environment = "route-env-" + suffix();
        String queue = "route-queue-" + suffix();
        String other = "route-queue-other-" + suffix();
        String definition = "route-def-" + suffix();
        adminOf("batch").body("{\"computeEnvironmentName\":\"" + environment + "\",\"type\":\"UNMANAGED\"}")
                .post("/v1/createcomputeenvironment").then().statusCode(200);
        cleanup.register(() -> adminOf("batch").body("{\"computeEnvironment\":\"" + environment + "\"}")
                .post("/v1/deletecomputeenvironment"));
        for (String name : List.of(queue, other)) {
            adminOf("batch").body("{\"jobQueueName\":\"" + name + "\",\"priority\":1,\"computeEnvironmentOrder\":"
                    + "[{\"order\":1,\"computeEnvironment\":\"" + environment + "\"}]}")
                    .post("/v1/createjobqueue").then().statusCode(200);
            cleanup.register(() -> adminOf("batch").body("{\"jobQueue\":\"" + name + "\"}").post("/v1/deletejobqueue"));
        }
        for (int i = 0; i < 2; i++) {
            adminOf("batch").body("{\"jobDefinitionName\":\"" + definition + "\",\"type\":\"container\","
                    + "\"containerProperties\":{\"image\":\"busybox\",\"vcpus\":1,\"memory\":128}}")
                    .post("/v1/registerjobdefinition").then().statusCode(200);
        }
        String prefix = "arn:aws:batch:us-east-1:" + ACCOUNT + ":";

        policy(user, allow("batch:UpdateJobQueue", prefix + "job-queue/" + queue));
        refused(as(user, "batch").body("{\"jobQueue\":\"" + other + "\",\"priority\":2}").post("/v1/updatejobqueue")
                .then(), "batch:UpdateJobQueue");
        as(user, "batch").body("{\"jobQueue\":\"" + queue + "\",\"priority\":2}").post("/v1/updatejobqueue").then()
                .statusCode(200);

        // A queue's order attaches compute environments, which a deny on one of them holds against.
        String order = "{\"jobQueue\":\"" + queue + "\",\"computeEnvironmentOrder\":[{\"order\":1,"
                + "\"computeEnvironment\":\"" + prefix + "compute-environment/" + environment + "\"}]}";
        policy(user, allow("batch:UpdateJobQueue", "*") + ","
                + deny("batch:UpdateJobQueue", prefix + "compute-environment/" + environment));
        refused(as(user, "batch").body(order).post("/v1/updatejobqueue").then(), "batch:UpdateJobQueue");
        policy(user, allow("batch:UpdateJobQueue", "*"));
        as(user, "batch").body(order).post("/v1/updatejobqueue").then().statusCode(200);

        // A job submitted from a definition's name runs its latest active revision, the second.
        String job = "{\"jobName\":\"route-job\",\"jobQueue\":\"" + queue + "\",\"jobDefinition\":\""
                + definition + "\"}";
        String queues = allow("batch:SubmitJob", prefix + "job-queue/*") + "," + allow("batch:SubmitJob", prefix + "job/*");
        policy(user, queues + "," + allow("batch:SubmitJob", prefix + "job-definition/" + definition + ":1"));
        refused(as(user, "batch").body(job).post("/v1/submitjob").then(), "batch:SubmitJob");
        policy(user, queues + "," + allow("batch:SubmitJob", prefix + "job-definition/" + definition));
        refused(as(user, "batch").body(job).post("/v1/submitjob").then(), "batch:SubmitJob");
        policy(user, queues + "," + allow("batch:SubmitJob", prefix + "job-definition/" + definition + ":2"));
        as(user, "batch").body(job).post("/v1/submitjob").then().statusCode(not(403));

        // Its tags are checked on the job it makes alone, not on the queue and definition it names.
        String tagged = "{\"jobName\":\"route-tagged\",\"jobQueue\":\"" + queue + "\",\"jobDefinition\":\""
                + definition + "\",\"tags\":{\"team\":\"data\"}}";
        String submits = queues + "," + allow("batch:SubmitJob", prefix + "job-definition/" + definition + ":2");
        policy(user, submits + "," + allow("batch:TagResource", prefix + "job/*"));
        as(user, "batch").body(tagged).post("/v1/submitjob").then().statusCode(not(403));
        policy(user, submits + "," + allow("batch:TagResource", "*") + ","
                + deny("batch:TagResource", prefix + "job/*"));
        refused(as(user, "batch").body(tagged).post("/v1/submitjob").then(), "batch:TagResource");

        policy(user, allow("batch:DeregisterJobDefinition", prefix + "job-definition/" + definition + ":1"));
        refused(as(user, "batch").body("{\"jobDefinition\":\"" + definition + ":2\"}")
                .post("/v1/deregisterjobdefinition").then(), "batch:DeregisterJobDefinition");
        as(user, "batch").body("{\"jobDefinition\":\"" + definition + ":1\"}").post("/v1/deregisterjobdefinition")
                .then().statusCode(200);
    }

    private void checkedAs(String user, String service, String method, String path, String body, String action) {
        refused(request(user, service, method, path, body), action);
        policy(user, allow(action, "*"));
        request(user, service, method, path, body).statusCode(not(403));
    }

    private ValidatableResponse request(String user, String service, String method, String path, String body) {
        RequestSpecification request = as(user, service).urlEncodingEnabled(false);
        if (body != null) {
            request.body(body);
        }
        return request.request(method, path).then();
    }

    private static RequestSpecification adminOf(String service) {
        return given().header("Authorization", auth(ADMIN, service)).contentType("application/json");
    }

    /** Creates a MicroVM image as the account's admin, removed afterwards, and returns its ARN. */
    private String microvmImage(String name) {
        admin().body("""
                {"name":"%s","baseImageArn":"arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1",
                 "buildRoleArn":"arn:aws:iam::%s:role/route-build","codeArtifact":{"uri":"s3://bucket/code.zip"}}"""
                .formatted(name, ACCOUNT)).post("/2025-09-09/microvm-images").then().statusCode(201);
        cleanup.register(() -> admin().delete("/2025-09-09/microvm-images/" + name));
        return "arn:aws:lambda:us-east-1:" + ACCOUNT + ":microvm-image:" + name;
    }

    /** A {@code CreateAnalyzer} body of a type Access Analyzer refuses, so a request let through creates nothing. */
    private static String createAnalyzer(String analyzer) {
        return "{\"analyzerName\":\"" + analyzer + "\",\"type\":\"NONE\"}";
    }

    /** An Access Analyzer request as the account's admin. */
    private static RequestSpecification accessAnalyzer() {
        return given().header("Authorization", auth(ADMIN, "access-analyzer")).contentType("application/json");
    }

    private static RequestSpecification admin() {
        return adminOf("lambda");
    }

    /** Macie's {@code CreateMember} for {@code accountId}, with a {@code team} tag unless {@code team} is null. */
    private ValidatableResponse createMember(String user, String accountId, String team) {
        String tags = team == null ? "" : ",\"tags\":{\"team\":\"" + team + "\"}";
        return as(user, "macie2")
                .body("{\"account\":{\"accountId\":\"" + accountId + "\",\"email\":\"m@example.com\"}" + tags + "}")
                .post("/members").then();
    }

    @Test
    void iotDataPlaneRequestsAreCheckedAsIotActions() {
        String user = user("route-iotdata");
        String topic = "route-sensors-" + suffix();

        policy(user, allow("iot:Subscribe", "*"));
        refused(as(user, "iotdata").body("{}").post("/topics/" + topic).then(), "iot:Publish");

        policy(user, allow("iot:Publish", "arn:aws:iot:us-east-1:" + ACCOUNT + ":topic/" + topic));
        as(user, "iotdata").body("{}").post("/topics/" + topic).then().statusCode(200);
        refused(as(user, "iotdata").body("{}").post("/topics/other-" + topic).then(), "iot:Publish");

        // A message with the RETAIN flag set needs iot:RetainPublish on its topic too.
        as(user, "iotdata").body("{}").post("/topics/" + topic + "?retain=false").then().statusCode(200);
        refused(as(user, "iotdata").body("{}").post("/topics/" + topic + "?retain=true").then(), "iot:RetainPublish");
        policy(user, allow("iot:*", "arn:aws:iot:us-east-1:" + ACCOUNT + ":topic/" + topic));
        as(user, "iotdata").body("{}").post("/topics/" + topic + "?retain=true").then().statusCode(200);
    }

    @Test
    void iotJobsDataPlaneRequestsAreCheckedUnderItsOwnNamespaceWithTheirJobId() {
        String user = user("route-iotjobs");
        String thing = "route-thing-" + suffix();
        String path = "/things/" + thing + "/jobs/";

        // The control plane's action of the same name does not authorize the data plane's request.
        policy(user, allow("iot:DescribeJobExecution", "*"));
        refused(as(user, "iot-jobs-data").get(path + "route-job").then(), "iotjobsdata:DescribeJobExecution");

        policy(user, "{\"Effect\":\"Allow\",\"Action\":\"iotjobsdata:DescribeJobExecution\",\"Resource\":"
                + "\"arn:aws:iot:us-east-1:" + ACCOUNT + ":thing/" + thing + "\",\"Condition\":{\"StringEquals\":"
                + "{\"iot:JobId\":\"route-job\"}}}");
        // Allowed for that job, the request reaches the data plane, which has no such job execution.
        as(user, "iot-jobs-data").get(path + "route-job").then().statusCode(404);
        refused(as(user, "iot-jobs-data").get(path + "other-job").then(), "iotjobsdata:DescribeJobExecution");
    }

    /**
     * The Jobs data plane's StartNextPendingJobExecution is the same request whether its {@code $next} is sent as
     * itself or percent-encoded, as the router decodes it either way.
     */
    @Test
    void iotJobsDataPlanesNextIsCheckedHoweverItIsEncoded() {
        String user = user("route-iotnext");
        String path = "/things/route-thing-" + suffix() + "/jobs/";
        policy(user, allow("iotjobsdata:DescribeJobExecution", "*"));
        for (String next : List.of("$next", "%24next")) {
            refused(as(user, "iot-jobs-data").urlEncodingEnabled(false).body("{}").put(path + next).then(),
                    "iotjobsdata:StartNextPendingJobExecution");
        }
    }

    /**
     * IoT's ListJobExecutionsForThing and the Jobs data plane's GetPendingJobExecutions share a path, as do the two
     * DescribeJobExecution: each answers only its own members, so the data plane's action lists no finished
     * execution, and the control plane's execution carries no job document.
     */
    @Test
    void iotJobsPlanesSharingAPathAnswerOnlyTheirOwnMembers() {
        String user = user("route-iotplanes");
        String thing = "route-thing-" + suffix();
        String thingArn = adminOf("iot").body("{}").post("/things/{thing}", thing).then().statusCode(200)
                .extract().path("thingArn");
        cleanup.register(() -> adminOf("iot").delete("/things/{thing}", thing));
        String done = "route-done-" + suffix();
        String queued = "route-queued-" + suffix();
        for (String job : List.of(done, queued)) {
            adminOf("iot").body("{\"targets\":[\"" + thingArn + "\"],\"document\":\"{}\"}")
                    .put("/jobs/{job}", job).then().statusCode(200);
        }
        adminOf("iot-jobs-data").body("{\"status\":\"SUCCEEDED\"}")
                .post("/things/{thing}/jobs/{job}", thing, done).then().statusCode(200);

        policy(user, allow("iotjobsdata:GetPendingJobExecutions", "*") + ","
                + allow("iotjobsdata:DescribeJobExecution", "*") + "," + allow("iot:DescribeJobExecution", "*"));
        as(user, "iot-jobs-data").get("/things/{thing}/jobs", thing).then().statusCode(200)
                .body("queuedJobs.jobId", contains(queued))
                .body("inProgressJobs", empty())
                .body("$", not(hasKey("executionSummaries")));
        // Signed for another IoT name, the request is checked as the control plane's action and answered as it.
        for (String signedFor : List.of("iot", "iotdata")) {
            as(user, signedFor).get("/things/{thing}/jobs/{job}", thing, queued).then().statusCode(200)
                    .body("execution.jobId", equalTo(queued))
                    .body("execution", not(hasKey("jobDocument")));
        }
        as(user, "iot-jobs-data").get("/things/{thing}/jobs/{job}", thing, queued).then().statusCode(200)
                .body("execution.jobDocument", equalTo("{}"));
    }

    /**
     * The IoT Jobs data plane's StartCommandExecution is {@code iot:StartCommandExecution}, on the command and the
     * thing its request names; the same request signed for the control plane lists command executions.
     */
    @Test
    void iotJobsDataPlanesStartCommandExecutionIsCheckedAsIotsActionOnItsCommandAndThing() {
        String user = user("route-iotcmd");
        String commandArn = "arn:aws:iot:us-east-1:" + ACCOUNT + ":command/route-cmd-" + suffix();
        String thingArn = "arn:aws:iot:us-east-1:" + ACCOUNT + ":thing/route-thing-" + suffix();
        String body = "{\"commandArn\":\"" + commandArn + "\",\"targetArn\":\"" + thingArn + "\"}";

        policy(user, allow("iotjobsdata:*", "*") + "," + allow("iot:ListCommandExecutions", "*"));
        refused(as(user, "iot-jobs-data").body(body).post("/command-executions").then(),
                "iot:StartCommandExecution");

        policy(user, allow("iot:StartCommandExecution", commandArn));
        refused(as(user, "iot-jobs-data").body(body).post("/command-executions").then(),
                "iot:StartCommandExecution");

        policy(user, allow("iot:StartCommandExecution", commandArn) + ","
                + allow("iot:StartCommandExecution", thingArn));
        // Allowed on both, the request reaches the data plane, which has no such command.
        as(user, "iot-jobs-data").body(body).post("/command-executions").then().statusCode(400)
                .body(containsString("was not found"));
    }

    @Test
    void resourceGroupsTaggingApiRequestsAreCheckedAsTagActions() {
        String user = user("route-tagging");

        // A JSON protocol request is refused with a 400 AccessDeniedException.
        policy(user, allow("tagging:GetResources", "*"));
        as(user, "tagging").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126.GetResources").body("{}")
                .post("/").then().statusCode(400).body(containsString("tag:GetResources"));

        policy(user, allow("tag:GetResources", "*"));
        as(user, "tagging").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126.GetResources").body("{}")
                .post("/").then().statusCode(200);
    }

    @Test
    void cloudControlRequestsAreCheckedAsCloudFormationActions() {
        String user = user("route-cloudcontrol");
        String body = "{\"TypeName\":\"AWS::S3::Bucket\"}";

        policy(user, allow("cloudcontrolapi:ListResources", "*"));
        as(user, "cloudcontrolapi").contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "CloudApiService.ListResources").body(body).post("/").then()
                .statusCode(400).body(containsString("cloudformation:ListResources"));

        policy(user, allow("cloudformation:ListResources", "*"));
        as(user, "cloudcontrolapi").contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "CloudApiService.ListResources").body(body).post("/").then()
                .statusCode(200);
    }

    private static String deny(String action, String resource) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static void refused(ValidatableResponse response, String action) {
        response.statusCode(403).body(containsString(action)).body(not(containsString("iam:PassRole")));
    }

    private static String allow(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    /** Creates a user, removed afterwards, and returns its access key ID under the user's name. */
    private String user(String name) {
        String userName = name + "-" + suffix();
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), userName)
                .accessKeyId();
        keys.put(userName, accessKeyId);
        return userName;
    }

    private RequestSpecification as(String user, String service) {
        return as(user, "us-east-1", service);
    }

    private RequestSpecification as(String user, String region, String service) {
        return given().header("Authorization", auth(keys.get(user), region, service)).contentType("application/json");
    }

    /** A Lambda request as {@code user}, with an empty JSON body on a write. */
    private ValidatableResponse send(String user, String method, String path) {
        RequestSpecification request = as(user, "lambda");
        if ("POST".equals(method) || "PUT".equals(method)) {
            request.body("{}");
        }
        return request.request(method, path).then();
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
