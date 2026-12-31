package io.floci.aws.services.aps;

import io.floci.aws.testing.LogsRequests;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scraper operations through HTTP, with EKS in its metadata-only mode, as the test profile runs it: a scraper of a
 * cluster that runs no API server is ACTIVE with no collector, so every operation is covered without Docker.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApsScraperIntegrationTest {

    private static final String JSON = "application/json";
    private static final String IAM_AUTH = "AWS4-HMAC-SHA256 Credential=test/20261219/us-east-1/iam/aws4_request";
    private static final String KMS_AUTH = "AWS4-HMAC-SHA256 Credential=test/20261219/us-east-1/kms/aws4_request";
    private static final String CONFIGURATION = Base64.getEncoder().encodeToString(
            "global:\n  scrape_interval: 30s\nscrape_configs: []\n".getBytes(StandardCharsets.UTF_8));

    /** No Cortex starts: the workspace is stored as without Docker. */
    @InjectMock
    CortexAdminClient cortex;

    private String subnetId;
    private String clusterArn;
    private String workspaceArn;

    // Not @BeforeAll: the Quarkus test port is only bound once the first test starts.
    @BeforeEach
    void setUp() {
        if (workspaceArn != null) {
            return;
        }
        String vpcId = given()
                .formParam("Action", "CreateVpc")
                .formParam("CidrBlock", "10.70.0.0/16")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateVpcResponse.vpc.vpcId");
        subnetId = given()
                .formParam("Action", "CreateSubnet")
                .formParam("VpcId", vpcId)
                .formParam("CidrBlock", "10.70.1.0/24")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateSubnetResponse.subnet.subnetId");
        String cluster = "aps-scraper-it-" + UUID.randomUUID().toString().substring(0, 8);
        clusterArn = given().contentType(JSON)
                .body("{\"name\":\"" + cluster + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/eks-role\","
                        + "\"resourcesVpcConfig\":{\"subnetIds\":[\"" + subnetId + "\"]}}")
                .when().post("/clusters")
                .then().statusCode(200)
                .extract().path("cluster.arn");
        workspaceArn = given().contentType(JSON)
                .body("{\"alias\":\"scraper-it\"}")
                .when().post("/workspaces")
                .then().statusCode(202)
                .extract().path("arn");
    }

    @Test
    void aScraperIsCreatedDescribedListedUpdatedAndDeleted() {
        String scraperId = given().contentType(JSON)
                .body(createRequest(clusterArn, "lifecycle", UUID.randomUUID().toString()))
                .when().post("/scrapers")
                .then().statusCode(202)
                .body("scraperId", startsWith("s-"))
                .body("arn", startsWith("arn:aws:aps:us-east-1:000000000000:scraper/s-"))
                .body("status.statusCode", equalTo("CREATING"))
                .body("tags.team", equalTo("metrics"))
                .extract().path("scraperId");
        awaitStatus(scraperId, "ACTIVE");

        describe(scraperId).statusCode(200)
                .body("scraper.scraperId", equalTo(scraperId))
                .body("scraper.arn", equalTo("arn:aws:aps:us-east-1:000000000000:scraper/" + scraperId))
                .body("scraper.alias", equalTo("lifecycle"))
                .body("scraper.roleArn", equalTo("arn:aws:iam::000000000000:role/aws-service-role/"
                        + "scraper.aps.amazonaws.com/AWSServiceRoleForAmazonPrometheusScraper_"
                        + scraperId.substring(2, 17)))
                .body("scraper.scrapeConfiguration.configurationBlob", equalTo(CONFIGURATION))
                .body("scraper.source.eksConfiguration.clusterArn", equalTo(clusterArn))
                .body("scraper.source.eksConfiguration.subnetIds", hasItem(subnetId))
                .body("scraper.destination.ampConfiguration.workspaceArn", equalTo(workspaceArn))
                .body("scraper.createdAt", instanceOf(Number.class))
                .body("scraper.lastModifiedAt", instanceOf(Number.class))
                .body("scraper.statusReason", nullValue());

        given().when().get("/scrapers?status=ACTIVE&alias=lifecycle&alias=other")
                .then().statusCode(200)
                .body("scrapers.scraperId", hasItem(scraperId))
                .body("scrapers.scrapeConfiguration", everyItem(nullValue()));
        given().when().get("/scrapers?alias=lifecycle&status=CREATION_FAILED")
                .then().statusCode(200)
                .body("scrapers.scraperId", not(hasItem(scraperId)));

        given().contentType(JSON)
                .body("{\"alias\":\"renamed\",\"clientToken\":\"" + UUID.randomUUID() + "\"}")
                .when().put("/scrapers/" + scraperId)
                .then().statusCode(202)
                .body("scraperId", equalTo(scraperId))
                .body("status.statusCode", equalTo("UPDATING"));
        awaitStatus(scraperId, "ACTIVE");
        describe(scraperId).body("scraper.alias", equalTo("renamed"));

        given().when().delete("/scrapers/" + scraperId + "?clientToken=" + UUID.randomUUID())
                .then().statusCode(202)
                .body("scraperId", equalTo(scraperId))
                .body("status.statusCode", equalTo("DELETING"))
                .body("arn", nullValue());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> describe(scraperId).statusCode(404)
                .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException")));
    }

    @Test
    void theScrapersServiceLinkedRoleIsCreatedInIamAndDeletedWithIt() {
        String scraperId = createScraper(clusterArn);
        String role = roleName(scraperId);

        getRole(role).statusCode(200)
                .body("GetRoleResponse.GetRoleResult.Role.Path",
                        equalTo("/aws-service-role/scraper.aps.amazonaws.com/"));

        awaitStatus(scraperId, "ACTIVE");
        given().when().delete("/scrapers/" + scraperId)
                .then().statusCode(202);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> describe(scraperId).statusCode(404));
        getRole(role).statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("NoSuchEntity"));
    }

    private ValidatableResponse getRole(String name) {
        return given()
                .header("Authorization", IAM_AUTH)
                .formParam("Action", "GetRole")
                .formParam("RoleName", name)
                .when().post("/")
                .then();
    }

    @Test
    void aScraperOfAClusterWithAccessEntriesGivesItsRoleAnEntryThereUntilItIsDeleted() {
        String cluster = "aps-access-it-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = given().contentType(JSON)
                .body("{\"name\":\"" + cluster + "\",\"roleArn\":\"arn:aws:iam::000000000000:role/eks-role\","
                        + "\"resourcesVpcConfig\":{\"subnetIds\":[\"" + subnetId + "\"]},\"accessConfig\":"
                        + "{\"authenticationMode\":\"" + ScraperAccessEntries.authenticationModes().getFirst() + "\"}}")
                .when().post("/clusters")
                .then().statusCode(200)
                .extract().path("cluster.arn");
        String scraperId = null;
        try {
            scraperId = createScraper(arn);
            String id = scraperId;
            awaitStatus(id, "ACTIVE");
            String name = roleName(id);
            String role = "arn:aws:iam::000000000000:role/aws-service-role/scraper.aps.amazonaws.com/" + name;

            given().when().get("/clusters/" + cluster + "/access-entries")
                    .then().statusCode(200)
                    .body("accessEntries", hasItem(role));
            String entry = URLEncoder.encode(role, StandardCharsets.UTF_8);
            given().urlEncodingEnabled(false)
                    .when().get("/clusters/" + cluster + "/access-entries/" + entry)
                    .then().statusCode(200)
                    .body("accessEntry.type", equalTo("STANDARD"))
                    .body("accessEntry.username", equalTo("arn:aws:sts::000000000000:assumed-role/" + name
                            + "/{{SessionName}}"))
                    .body("accessEntry.kubernetesGroups", empty());

            given().when().delete("/scrapers/" + id)
                    .then().statusCode(202);
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> describe(id).statusCode(404));
            given().when().get("/clusters/" + cluster + "/access-entries")
                    .then().statusCode(200)
                    .body("accessEntries", not(hasItem(role)));
        } finally {
            if (scraperId != null) {
                // Gone already when the test got that far: a second delete is ResourceNotFoundException.
                given().when().delete("/scrapers/" + scraperId);
            }
            given().when().delete("/clusters/" + cluster).then().statusCode(200);
        }
    }

    @Test
    void aScraperOfAClusterThatDoesNotExistFailsWithTheReason() {
        String missing = "arn:aws:eks:us-east-1:000000000000:cluster/missing-" + UUID.randomUUID();
        String scraperId = createScraper(missing);

        awaitStatus(scraperId, "CREATION_FAILED");
        describe(scraperId).body("scraper.statusReason", equalTo("The Amazon EKS cluster " + missing
                + " does not exist."));
    }

    // Catches: a scraper of a cluster in another Region failed as one that does not exist, where the user guide's
    // limitation is that the cluster, the scraper and the workspace are all in one Region.
    @Test
    void aScraperOfAClusterInAnotherRegionFailsWithTheGuidesLimitation() {
        // A short name, so the reason fits the status reason's 256 characters whole.
        String elsewhere = "arn:aws:eks:eu-west-1:000000000000:cluster/elsewhere-"
                + UUID.randomUUID().toString().substring(0, 8);
        String scraperId = createScraper(elsewhere);
        try {
            awaitStatus(scraperId, "CREATION_FAILED");
            describe(scraperId).body("scraper.statusReason", equalTo("Your EKS cluster, managed scraper, and Amazon "
                    + "Managed Service for Prometheus workspace must all be in the same AWS Region. The Amazon EKS "
                    + "cluster " + elsewhere + " is in another Region than the scraper."));
        } finally {
            // An account's scrapers in a Region are counted against the guide's maximum, so a failed check leaves none.
            given().when().delete("/scrapers/" + scraperId);
        }
    }

    // Catches: a scraper writing to a workspace created with a customer managed key ran as the collector AWS manages,
    // which the user guide's encryption page says such a workspace cannot use.
    @Test
    void aWorkspaceWithACustomerManagedKeyFailsAScraperUntilItNamesASourceAndTargetRoleOfOneAccount() {
        String key = kms("TrentService.CreateKey", "{}").extract().path("KeyMetadata.Arn");
        String workspaceId = null;
        String scraperId = null;
        try {
            ExtractableResponse<Response> created = given().contentType(JSON)
                    .body("{\"alias\":\"scraper-it-cmk\",\"kmsKeyArn\":\"" + key + "\"}")
                    .when().post("/workspaces")
                    .then().statusCode(202)
                    .extract();
            workspaceId = created.path("workspaceId");
            scraperId = given().contentType(JSON)
                    .body(createRequest(clusterArn, null, null).replace(workspaceArn, created.path("arn")))
                    .when().post("/scrapers")
                    .then().statusCode(202)
                    .extract().path("scraperId");
            awaitStatus(scraperId, "CREATION_FAILED");
            describe(scraperId).body("scraper.statusReason", equalTo("Workspaces created with customer managed keys"
                    + " cannot use AWS managed collectors for ingestion: give the scraper a role configuration with"
                    + " both the source and target set to the same account."));

            given().contentType(JSON)
                    .body("{\"roleConfiguration\":{\"sourceRoleArn\":\"arn:aws:iam::000000000000:role/Source\","
                            + "\"targetRoleArn\":\"arn:aws:iam::000000000000:role/Target\"}}")
                    .when().put("/scrapers/" + scraperId)
                    .then().statusCode(202);
            awaitStatus(scraperId, "ACTIVE");
        } finally {
            if (scraperId != null) {
                given().when().delete("/scrapers/" + scraperId);
            }
            if (workspaceId != null) {
                given().when().delete("/workspaces/" + workspaceId);
            }
            kms("TrentService.ScheduleKeyDeletion", "{\"KeyId\":\"" + key + "\",\"PendingWindowInDays\":7}");
        }
    }

    @Test
    void aRetriedCreateAnswersTheSameScraper() {
        String token = UUID.randomUUID().toString();
        String first = given().contentType(JSON).body(createRequest(clusterArn, "retry", token))
                .when().post("/scrapers").then().statusCode(202).extract().path("scraperId");

        given().contentType(JSON).body(createRequest(clusterArn, "retry", token))
                .when().post("/scrapers")
                .then().statusCode(202)
                .body("scraperId", equalTo(first));
        given().contentType(JSON).body(createRequest(clusterArn, "another", token))
                .when().post("/scrapers")
                .then().statusCode(409)
                .header("X-Amzn-Errortype", equalTo("ConflictException"));
    }

    @Test
    void aRequestOutsideTheModelIsAValidationException() {
        given().contentType(JSON)
                .body("{\"scrapeConfiguration\":{\"configurationBlob\":\"" + CONFIGURATION + "\"},"
                        + "\"destination\":{\"ampConfiguration\":{\"workspaceArn\":\"" + workspaceArn + "\"}}}")
                .when().post("/scrapers")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ValidationException"));
        given().when().get("/scrapers?maxResults=0")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ValidationException"));
        given().when().get("/scrapers/not-a-scraper-id!")
                .then().statusCode(400)
                .header("X-Amzn-Errortype", equalTo("ValidationException"));
    }

    @Test
    void theDefaultConfigurationIsBase64Yaml() {
        String configuration = given().when().get("/scraperconfiguration")
                .then().statusCode(200)
                .extract().path("configuration");

        String yaml = new String(Base64.getDecoder().decode(configuration), StandardCharsets.UTF_8);
        assertTrue(yaml.startsWith("global:"), yaml);
    }

    @Test
    void aScrapersLoggingConfigurationIsUpdatedDescribedAndDeleted() {
        String scraperId = createScraper(clusterArn);
        String group = "/aws/vendedlogs/scraper-" + scraperId;
        LogsRequests.logs("CreateLogGroup", "{\"logGroupName\":\"" + group + "\"}").then().statusCode(200);
        String groupArn = "arn:aws:logs:us-east-1:000000000000:log-group:" + group + ":*";
        String path = "/scrapers/" + scraperId + "/logging-configuration";

        given().contentType(JSON)
                .body("{\"loggingDestination\":{\"cloudWatchLogs\":{\"logGroupArn\":\"" + groupArn + "\"}},"
                        + "\"scraperComponents\":[{\"type\":\"COLLECTOR\"}]}")
                .when().put(path)
                .then().statusCode(202)
                .body("status.statusCode", equalTo("ACTIVE"));
        given().when().get(path)
                .then().statusCode(200)
                .body("scraperId", equalTo(scraperId))
                .body("status.statusCode", equalTo("ACTIVE"))
                .body("loggingDestination.cloudWatchLogs.logGroupArn", equalTo(groupArn))
                .body("scraperComponents", hasSize(1))
                .body("scraperComponents[0].type", equalTo("COLLECTOR"))
                .body("modifiedAt", instanceOf(Number.class));

        given().when().delete(path).then().statusCode(202);
        given().when().get(path)
                .then().statusCode(404)
                .header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aLogGroupTheAccountDoesNotHaveFailsTheLoggingConfiguration() {
        String scraperId = createScraper(clusterArn);

        given().contentType(JSON)
                .body("{\"loggingDestination\":{\"cloudWatchLogs\":{\"logGroupArn\":"
                        + "\"arn:aws:logs:us-east-1:000000000000:log-group:missing-" + scraperId + ":*\"}}}")
                .when().put("/scrapers/" + scraperId + "/logging-configuration")
                .then().statusCode(202)
                .body("status.statusCode", equalTo("CREATION_FAILED"))
                .body("status.statusReason", containsString("missing-" + scraperId));
    }

    @Test
    void scrapersAreTaggedThroughTheTagsPath() {
        String scraperId = createScraper(clusterArn);
        String arn = "arn:aws:aps:us-east-1:000000000000:scraper/" + scraperId;

        given().contentType(JSON).body("{\"tags\":{\"env\":\"test\"}}")
                .when().post("/tags/{arn}", arn)
                .then().statusCode(200);
        given().when().delete("/tags/{arn}?tagKeys=team", arn)
                .then().statusCode(200);

        given().when().get("/tags/{arn}", arn)
                .then().statusCode(200)
                .body("tags.env", equalTo("test"))
                .body("tags.team", nullValue());
        describe(scraperId).body("scraper.tags.env", equalTo("test"));
    }

    private String createScraper(String cluster) {
        return given().contentType(JSON)
                .body(createRequest(cluster, null, null))
                .when().post("/scrapers")
                .then().statusCode(202)
                .extract().path("scraperId");
    }

    private String createRequest(String cluster, String alias, String clientToken) {
        return "{" + (alias == null ? "" : "\"alias\":\"" + alias + "\",")
                + (clientToken == null ? "" : "\"clientToken\":\"" + clientToken + "\",")
                + "\"scrapeConfiguration\":{\"configurationBlob\":\"" + CONFIGURATION + "\"},"
                + "\"source\":{\"eksConfiguration\":{\"clusterArn\":\"" + cluster + "\",\"subnetIds\":[\""
                + subnetId + "\"]}},"
                + "\"destination\":{\"ampConfiguration\":{\"workspaceArn\":\"" + workspaceArn + "\"}},"
                + "\"tags\":{\"team\":\"metrics\"}}";
    }

    /** The service-linked role a scraper's create gets: AMP's role name with the scraper's id as its suffix. */
    private static String roleName(String scraperId) {
        return "AWSServiceRoleForAmazonPrometheusScraper_" + scraperId.substring(2, 17);
    }

    private static ValidatableResponse kms(String target, String body) {
        return given()
                .header("X-Amz-Target", target)
                .header("Authorization", KMS_AUTH)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/")
                .then().statusCode(200);
    }

    private static ValidatableResponse describe(String scraperId) {
        return given().when().get("/scrapers/" + scraperId).then();
    }

    private static void awaitStatus(String scraperId, String status) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> describe(scraperId).statusCode(200)
                .body("scraper.status.statusCode", equalTo(status)));
    }
}
