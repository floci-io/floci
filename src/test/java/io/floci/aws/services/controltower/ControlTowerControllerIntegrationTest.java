package io.floci.aws.services.controltower;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.organizations.model.OrganizationalUnit;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Drives the Control Tower REST-JSON wire in the same order LZA's Prepare stage does. */
@QuarkusTest
class ControlTowerControllerIntegrationTest {

    private static final String EAST = "us-east-1";

    @Inject
    OrganizationsService organizationsService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void listLandingZonesWithEmptyBodyReturnsSeededLandingZone() {
        String authorization = auth("000000000201", EAST);

        Response response = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-landingzones")
                .then()
                .statusCode(200)
                .extract().response();

        List<Map<String, Object>> landingZones = response.path("landingZones");
        assertEquals(1, landingZones.size());
        String arn = (String) landingZones.get(0).get("arn");
        assertNotNull(arn);
        assertTrue(arn.contains("000000000201"));
        assertTrue(arn.endsWith(":landingzone/FLOCISEEDEDLZ1"));
    }

    @Test
    void listLandingZoneOperationsPreservesPageSizeParsingAndErrors() {
        String authorization = auth("000000000210", EAST);
        for (String body : new String[] {"{}", "{\"maxResults\":null}", "{\"maxResults\":1}",
                "{\"maxResults\":100}"}) {
            given().contentType("application/json").header("Authorization", authorization)
                    .body(body).post("/list-landingzone-operations")
                    .then().statusCode(200).body("landingZoneOperations", equalTo(List.of()));
        }
        for (String value : new String[] {"0", "101", "\"1\""}) {
            given().contentType("application/json").header("Authorization", authorization)
                    .body("{\"maxResults\":" + value + "}").post("/list-landingzone-operations")
                    .then().statusCode(400).body("__type", containsString("ValidationException"))
                    .body("message", equalTo("maxResults must be between 1 and 100."));
        }
    }

    @Test
    void createLandingZoneReturnsArnAndOperationIdentifier() {
        String authorization = auth("000000000299", "us-west-2");

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"version\":\"4.0\",\"tags\":{\"Environment\":\"test\"},"
                        + "\"manifest\":{\"accessManagement\":{\"enabled\":true}}}")
                .when()
                .post("/create-landingzone")
                .then()
                .statusCode(200)
                .body("arn", containsString(":landingzone/"))
                .body("operationIdentifier", containsString("-"));
    }

    @Test
    void landingZoneTagsCanBeListedAddedAndRemoved() {
        String authorization = auth("000000000298", "eu-central-1");
        String arn = given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"version\":\"4.0\",\"tags\":{\"env\":\"test\"},"
                        + "\"manifest\":{\"accessManagement\":{\"enabled\":true}}}")
                .when()
                .post("/create-landingzone")
                .then()
                .statusCode(200)
                .extract().path("arn");

        given()
                .header("Authorization", authorization)
                .when()
                .get("/tags/" + arn)
                .then()
                .statusCode(200)
                .body("tags.env", equalTo("test"));

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"tags\":{\"team\":\"platform\"}}")
                .when()
                .post("/tags/" + arn)
                .then()
                .statusCode(204);

        given()
                .header("Authorization", authorization)
                .queryParam("tagKeys", "env")
                .when()
                .delete("/tags/" + arn)
                .then()
                .statusCode(204);

        given()
                .header("Authorization", authorization)
                .when()
                .get("/tags/" + arn)
                .then()
                .statusCode(200)
                .body("tags.team", equalTo("platform"))
                .body("tags.env", nullValue());
    }

    @Test
    void landingZoneTagsForAnUnknownLandingZoneReturnResourceNotFound() {
        String authorization = auth("000000000297", "eu-west-1");
        String arn = listLandingZonesArn(authorization);

        given()
                .header("Authorization", authorization)
                .when()
                .get("/tags/" + new AwsArnUtils.Arn(AwsArnUtils.parse(arn).partition(), "controltower",
                        AwsArnUtils.parse(arn).region(), AwsArnUtils.parse(arn).accountId(),
                        "landingzone/UNKNOWNLZ"))
                .then()
                .statusCode(404)
                .body("__type", containsString("ResourceNotFoundException"));
    }

    @Test
    void landingZoneTagsForAnotherAccountAreNotFoundAndSeedNothing() {
        String caller = auth("000000000296", EAST);
        String other = listLandingZonesArn(auth("000000000295", EAST));

        given()
                .header("Authorization", caller)
                .when()
                .get("/tags/" + other)
                .then()
                .statusCode(404)
                .body("__type", containsString("ResourceNotFoundException"));

        assertTrue(listLandingZonesArn(caller).contains(":000000000296:"));
    }

    @Test
    void landingZoneTagRequestsWithMalformedTagsAreRejected() {
        String authorization = auth("000000000294", EAST);
        String arn = listLandingZonesArn(authorization);

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"tags\":{\"env\":123}}")
                .when()
                .post("/tags/" + arn)
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));

        given()
                .header("Authorization", authorization)
                .when()
                .delete("/tags/" + arn)
                .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"));
    }

    @Test
    void getLandingZoneAcceptsLandingZoneIdLikeTheTerraformProvider() {
        String authorization = auth("000000000250", EAST);
        String arn = listLandingZonesArn(authorization);
        String id = AwsArnUtils.parse(arn).resource().substring("landingzone/".length());

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"landingZoneIdentifier\":\"" + id + "\"}")
                .when()
                .post("/get-landingzone")
                .then()
                .statusCode(200)
                .body("landingZone.arn", equalTo(arn));
    }

    @Test
    void getLandingZoneReturnsEveryFieldLzaNonNullAsserts() {
        String authorization = auth("000000000202", EAST);
        String arn = listLandingZonesArn(authorization);

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"landingZoneIdentifier\":\"" + arn + "\"}")
                .when()
                .post("/get-landingzone")
                .then()
                .statusCode(200)
                .body("landingZone.arn", equalTo(arn))
                .body("landingZone.status", equalTo("ACTIVE"))
                .body("landingZone.version", equalTo("4.0"))
                .body("landingZone.latestAvailableVersion", equalTo("4.0"))
                .body("landingZone.driftStatus.status", equalTo("IN_SYNC"))
                .body("landingZone.manifest.securityRoles.enabled", equalTo(true))
                .body("landingZone.manifest.accessManagement.enabled", equalTo(true));
    }

    @Test
    void updateLandingZoneRejectsInvalidRemediationTypes() {
        String authorization = auth("000000000203", EAST);
        String arn = listLandingZonesArn(authorization);

        // The model pins remediationTypes to exactly one element with the single
        // valid value INHERITANCE_DRIFT (list min 1 / max 1, enum of one).
        String[] invalidArrays = {
                "[\"FOO\"]",
                "[]",
                "[\"INHERITANCE_DRIFT\", \"INHERITANCE_DRIFT\"]"
        };
        for (String invalid : invalidArrays) {
            given()
                    .contentType("application/json")
                    .header("Authorization", authorization)
                    .body("""
                            {"version":"4.0","landingZoneIdentifier":"%s","remediationTypes":%s,
                             "manifest":{"governedRegions":["us-east-1"],
                               "securityRoles":{"enabled":true,"accountId":"000000000203"},
                               "accessManagement":{"enabled":true}}}
                            """.formatted(arn, invalid))
                    .when()
                    .post("/update-landingzone")
                    .then()
                    .statusCode(400)
                    .body("__type", containsString("ValidationException"));
        }
    }

    @Test
    void updateLandingZoneReconcilesManifestAndOperationSucceeds() {
        String authorization = auth("000000000203", EAST);
        String arn = listLandingZonesArn(authorization);

        String updateBody = """
                {
                  "version": "4.0",
                  "landingZoneIdentifier": "%s",
                  "remediationTypes": ["INHERITANCE_DRIFT"],
                  "manifest": {
                    "governedRegions": ["us-east-1"],
                    "centralizedLogging": {"configurations": {"loggingBucket": {"retentionDays": 90}}},
                    "securityRoles": {"enabled": true, "accountId": "000000000203"},
                    "accessManagement": {"enabled": true}
                  }
                }
                """.formatted(arn);

        String operationIdentifier = given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body(updateBody)
                .when()
                .post("/update-landingzone")
                .then()
                .statusCode(200)
                .extract().path("operationIdentifier");
        assertNotNull(operationIdentifier);

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"operationIdentifier\":\"" + operationIdentifier + "\"}")
                .when()
                .post("/get-landingzone-operation")
                .then()
                .statusCode(200)
                .body("operationDetails.status", equalTo("SUCCEEDED"));

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"landingZoneIdentifier\":\"" + arn + "\"}")
                .when()
                .post("/get-landingzone")
                .then()
                .statusCode(200)
                .body("landingZone.manifest.centralizedLogging.configurations.loggingBucket.retentionDays",
                        equalTo(90))
                .body("landingZone.latestAvailableVersion", equalTo("4.0"))
                .body("landingZone.remediationTypes[0]", equalTo("INHERITANCE_DRIFT"));
    }

    @Test
    void deleteLandingZoneReturnsOperationIdentifierAndCanBePolled() {
        String authorization = auth("000000000205", EAST);
        String arn = listLandingZonesArn(authorization);

        String operationIdentifier = given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"landingZoneIdentifier\":\"" + arn + "\"}")
                .when()
                .post("/delete-landingzone")
                .then()
                .statusCode(200)
                .extract().path("operationIdentifier");

        assertNotNull(operationIdentifier);
        assertTrue(operationIdentifier.matches("^[a-f0-9-]{36}$"));

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"operationIdentifier\":\"" + operationIdentifier + "\"}")
                .when()
                .post("/get-landingzone-operation")
                .then()
                .statusCode(200)
                .body("operationDetails.operationType", equalTo("DELETE"))
                .body("operationDetails.status", equalTo("SUCCEEDED"));
    }

    @Test
    void resetLandingZoneReturnsOperationIdentifierAndCanBePolled() {
        String authorization = auth("000000000206", EAST);
        String arn = listLandingZonesArn(authorization);

        String operationIdentifier = given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"landingZoneIdentifier\":\"" + arn + "\"}")
                .when()
                .post("/reset-landingzone")
                .then()
                .statusCode(200)
                .extract().path("operationIdentifier");

        assertNotNull(operationIdentifier);
        assertTrue(operationIdentifier.matches("^[a-f0-9-]{36}$"));

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"operationIdentifier\":\"" + operationIdentifier + "\"}")
                .when()
                .post("/get-landingzone-operation")
                .then()
                .statusCode(200)
                .body("operationDetails.operationType", equalTo("RESET"))
                .body("operationDetails.status", equalTo("SUCCEEDED"));
    }

    @Test
    void registerOuFlowListEnableAndPollBaseline() {
        String authorization = auth("000000000204", EAST);
        listLandingZonesArn(authorization);

        Response baselines = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-baselines")
                .then()
                .statusCode(200)
                .extract().response();
        List<Map<String, Object>> baselineList = baselines.path("baselines");
        String ctBaselineArn = baselineList.stream()
                .filter(b -> "AWSControlTowerBaseline".equals(b.get("name")))
                .findFirst().orElseThrow().get("arn").toString();
        String identityCenterBaselineArn = baselineList.stream()
                .filter(b -> "IdentityCenterBaseline".equals(b.get("name")))
                .findFirst().orElseThrow().get("arn").toString();

        Response enabledBaselines = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-enabled-baselines")
                .then()
                .statusCode(200)
                .extract().response();
        List<Map<String, Object>> enabledList = enabledBaselines.path("enabledBaselines");
        String identityCenterArn = enabledList.stream()
                .filter(e -> identityCenterBaselineArn.equals(e.get("baselineIdentifier")))
                .findFirst().orElseThrow().get("arn").toString();

        String ouArn = createOuArn("000000000204", "register-ou");
        String enableBody = """
                {"baselineIdentifier":"%s","baselineVersion":"5.0","targetIdentifier":"%s",
                 "parameters":[{"key":"IdentityCenterEnabledBaselineArn","value":"%s"}]}
                """.formatted(ctBaselineArn, ouArn, identityCenterArn);

        String operationIdentifier = given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body(enableBody)
                .when()
                .post("/enable-baseline")
                .then()
                .statusCode(200)
                .extract().path("operationIdentifier");
        assertNotNull(operationIdentifier);

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"operationIdentifier\":\"" + operationIdentifier + "\"}")
                .when()
                .post("/get-baseline-operation")
                .then()
                .statusCode(200)
                .body("baselineOperation.status", equalTo("SUCCEEDED"));

        Response finalList = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-enabled-baselines")
                .then()
                .statusCode(200)
                .extract().response();
        List<Map<String, Object>> finalEnabled = finalList.path("enabledBaselines");
        Map<String, Object> ouEntry = finalEnabled.stream()
                .filter(e -> ouArn.equals(e.get("targetIdentifier")))
                .findFirst().orElseThrow();
        assertEquals("5.0", ouEntry.get("baselineVersion"));
        assertEquals("SUCCEEDED", ((Map<?, ?>) ouEntry.get("statusSummary")).get("status"));
        for (Map<String, Object> entry : finalEnabled) {
            assertNotNull(entry.get("targetIdentifier"));
        }
    }

    @Test
    void updateEnabledBaselineReturnsOperationAndPersistsVersionAndParameters() {
        String authorization = auth("000000000207", EAST);
        Response baselines = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-baselines")
                .then()
                .statusCode(200)
                .extract().response();
        String baselineArn = ((List<Map<String, Object>>) baselines.path("baselines")).stream()
                .filter(b -> "AWSControlTowerBaseline".equals(b.get("name")))
                .findFirst().orElseThrow().get("arn").toString();
        String targetArn = createOuArn("000000000207", "update-ou");

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"baselineIdentifier\":\"" + baselineArn
                        + "\",\"baselineVersion\":\"5.0\",\"targetIdentifier\":\""
                        + targetArn + "\"}")
                .when()
                .post("/enable-baseline")
                .then()
                .statusCode(200);

        Response enabled = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-enabled-baselines")
                .then()
                .statusCode(200)
                .extract().response();
        String enabledArn = ((List<Map<String, Object>>) enabled.path("enabledBaselines")).stream()
                .filter(b -> targetArn.equals(b.get("targetIdentifier")))
                .findFirst().orElseThrow().get("arn").toString();

        String operationIdentifier = given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"enabledBaselineIdentifier\":\"" + enabledArn
                        + "\",\"baselineVersion\":\"4.0\",\"parameters\":[{\"key\":\"Example\",\"value\":{\"enabled\":true}}]}")
                .when()
                .post("/update-enabled-baseline")
                .then()
                .statusCode(200)
                .extract().path("operationIdentifier");
        assertNotNull(operationIdentifier);

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"operationIdentifier\":\"" + operationIdentifier + "\"}")
                .when()
                .post("/get-baseline-operation")
                .then()
                .statusCode(200)
                .body("baselineOperation.operationType", equalTo("UPDATE_ENABLED_BASELINE"))
                .body("baselineOperation.status", equalTo("SUCCEEDED"));

        given()
                .contentType("application/json")
                .header("Authorization", authorization)
                .body("{\"enabledBaselineIdentifier\":\"" + enabledArn + "\"}")
                .when()
                .post("/get-enabled-baseline")
                .then()
                .statusCode(200)
                .body("enabledBaselineDetails.baselineVersion", equalTo("4.0"))
                .body("enabledBaselineDetails.parameters[0].key", equalTo("Example"))
                .body("enabledBaselineDetails.parameters[0].value.enabled", equalTo(true));
    }

    @Test
    void disablingTheControlTowerBaselineDeregistersTheUnit() {
        String accountId = "000000000231";
        String authorization = auth(accountId, EAST);
        Organization organization = organizationsService.createOrganization(accountId, "ALL");
        OrganizationalUnit parent = organizationsService.createOrganizationalUnit(
                accountId, organization.getRoot().getId(), "Workloads", Map.of());
        OrganizationalUnit child = organizationsService.createOrganizationalUnit(
                accountId, parent.getId(), "Production", Map.of());
        String baseline = "arn:aws:controltower:us-east-1::baseline/17BSJV3IGJ2QSGA2";
        post(authorization, "/get-baseline", "{\"baselineIdentifier\":\"" + baseline + "\"}")
                .then().statusCode(200).body("arn", equalTo(baseline)).body("name", equalTo("AWSControlTowerBaseline"));
        post(authorization, "/get-baseline",
                "{\"baselineIdentifier\":\"arn:aws:controltower:us-east-1::baseline/AAAAAAAAAAAAAAAA\"}")
                .then().statusCode(404).body("__type", containsString("ResourceNotFoundException"));

        String parentBaseline = enable(authorization, baseline, parent.getArn());
        String childBaseline = enable(authorization, baseline, child.getArn());
        post(authorization, "/enable-control", "{\"controlIdentifier\":"
                + "\"arn:aws:controltower:us-east-1::control/AWS-GR_ENCRYPTED_VOLUMES\",\"targetIdentifier\":\""
                + parent.getArn() + "\"}").then().statusCode(200);
        assertTrue(hasGuardrail(accountId, parent.getId()));

        disable(authorization, parentBaseline)
                .body("baselineOperation.status", equalTo("FAILED"))
                .body("baselineOperation.statusMessage",
                        equalTo("Can't perform DisableBaseline on a parent target with governed child OUs"));
        post(authorization, "/get-enabled-baseline", "{\"enabledBaselineIdentifier\":\"" + parentBaseline + "\"}")
                .then().statusCode(200);

        disable(authorization, childBaseline).body("baselineOperation.status", equalTo("SUCCEEDED"));
        String root = organization.getRoot().getId();
        String member = organizationsService.createAccount(
                accountId, "member@example.com", "Member", Map.of(), false).getAccountId();
        organizationsService.moveAccount(accountId, member, root, parent.getId());
        disable(authorization, parentBaseline).body("baselineOperation.status", equalTo("FAILED"));
        organizationsService.moveAccount(accountId, member, parent.getId(), root);
        disable(authorization, parentBaseline).body("baselineOperation.status", equalTo("SUCCEEDED"))
                .body("baselineOperation.operationType", equalTo("DISABLE_BASELINE"));

        post(authorization, "/get-enabled-baseline", "{\"enabledBaselineIdentifier\":\"" + parentBaseline + "\"}")
                .then().statusCode(404);
        post(authorization, "/list-enabled-controls", "{}").then().statusCode(200)
                .body("enabledControls.size()", equalTo(0));
        assertFalse(hasGuardrail(accountId, parent.getId()));
        organizationsService.describeOrganizationalUnit(accountId, parent.getId());
    }

    @Test
    void theSecurityUnitKeepsTheLandingZonesGuardrail() {
        String accountId = "000000000232";
        String authorization = auth(accountId, EAST);
        Organization organization = organizationsService.createOrganization(accountId, "ALL");
        OrganizationalUnit security = organizationsService.createOrganizationalUnit(
                accountId, organization.getRoot().getId(), "Security", Map.of());
        String enabled = enable(authorization, "arn:aws:controltower:us-east-1::baseline/17BSJV3IGJ2QSGA2",
                security.getArn());

        disable(authorization, enabled).body("baselineOperation.status", equalTo("SUCCEEDED"));

        assertTrue(hasGuardrail(accountId, security.getId()));
    }

    private static String enable(String authorization, String baseline, String target) {
        return post(authorization, "/enable-baseline", "{\"baselineIdentifier\":\"" + baseline
                + "\",\"baselineVersion\":\"5.0\",\"targetIdentifier\":\"" + target + "\"}")
                .then().statusCode(200).extract().path("arn");
    }

    private static ValidatableResponse disable(String authorization, String enabledBaseline) {
        String operation = post(authorization, "/disable-baseline",
                "{\"enabledBaselineIdentifier\":\"" + enabledBaseline + "\"}")
                .then().statusCode(200).extract().path("operationIdentifier");
        return post(authorization, "/get-baseline-operation", "{\"operationIdentifier\":\"" + operation + "\"}")
                .then().statusCode(200);
    }

    private boolean hasGuardrail(String accountId, String targetId) {
        return organizationsService.listPoliciesForTarget(accountId, targetId, "SERVICE_CONTROL_POLICY").stream()
                .anyMatch(policy -> policy.getName().startsWith("aws-guardrails-"));
    }

    private static Response post(String authorization, String path, String body) {
        return given().contentType("application/json").header("Authorization", authorization).body(body).post(path);
    }

    @Test
    void landingZonesAreIsolatedPerAccount() {
        String authA = auth("000000000205", EAST);
        String authB = auth("000000000206", EAST);

        String arnA = listLandingZonesArn(authA);
        String arnB = listLandingZonesArn(authB);
        assertNotEquals(arnA, arnB);
        assertTrue(arnA.contains("000000000205"));
        assertTrue(arnB.contains("000000000206"));

        String updateBody = """
                {"version":"4.0","landingZoneIdentifier":"%s",
                 "manifest":{"securityRoles":{"enabled":true},"accessManagement":{"enabled":true},"marker":"A"}}
                """.formatted(arnA);
        given()
                .contentType("application/json")
                .header("Authorization", authA)
                .body(updateBody)
                .when()
                .post("/update-landingzone")
                .then()
                .statusCode(200);

        given()
                .contentType("application/json")
                .header("Authorization", authB)
                .body("{\"landingZoneIdentifier\":\"" + arnB + "\"}")
                .when()
                .post("/get-landingzone")
                .then()
                .statusCode(200)
                .body("landingZone.manifest.marker", equalTo(null));
    }

    @Test
    void healthReportsControltowerService() {
        given()
                .when()
                .get("/_floci/health")
                .then()
                .statusCode(200)
                .body(containsString("controltower"));
    }

    private String createOuArn(String accountId, String name) {
        Organization organization = organizationsService.createOrganization(accountId, "ALL");
        OrganizationalUnit unit = organizationsService.createOrganizationalUnit(
                accountId, organization.getRoot().getId(), name, Map.of());
        return unit.getArn();
    }

    private static String listLandingZonesArn(String authorization) {
        Response response = given()
                .header("Authorization", authorization)
                .when()
                .post("/list-landingzones")
                .then()
                .statusCode(200)
                .extract().response();
        List<Map<String, Object>> landingZones = response.path("landingZones");
        return (String) landingZones.get(0).get("arn");
    }

    private static String auth(String accountId, String region) {
        return "AWS4-HMAC-SHA256 Credential=" + accountId + "/20260809/" + region + "/controltower/aws4_request";
    }
}
