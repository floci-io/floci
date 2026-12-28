package io.floci.aws.services.appconfig;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

@QuarkusTest
class AppConfigUpdatesIntegrationTest {

    private static final String PROTECTION_CHECK = "x-amzn-deletion-protection-check";
    private static final String ALARM = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:errors";
    private static final String ROLE = "arn:aws:iam::000000000000:role/appconfig-monitor";
    private static final Map<String, String> BOOLEAN_FLAG = Map.of("Type", "JSON_SCHEMA", "Content",
            "{\"type\": \"object\", \"properties\": {\"enabled\": {\"type\": \"boolean\"}}}");

    private String app;
    private String environment;
    private String profile;

    @BeforeAll
    static void setup() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void create() {
        app = id("/applications", Map.of("Name", "app-" + UUID.randomUUID()));
        environment = id("/applications/" + app + "/environments", Map.of("Name", "beta", "Description", "first"));
        profile = id("/applications/" + app + "/configurationprofiles", Map.of("Name", "settings",
                "LocationUri", "hosted", "Type", "AWS.Freeform", "Description", "first"));
    }

    @Test
    void anEnvironmentUpdateKeepsWhatItLeavesOut() {
        patch(environmentPath(), Map.of("Name", "gamma",
                "Monitors", new Object[] {Map.of("AlarmArn", ALARM, "AlarmRoleArn", ROLE)}))
                .statusCode(200)
                .body("Id", equalTo(environment))
                .body("Name", equalTo("gamma"))
                .body("Description", equalTo("first"))
                .body("State", equalTo("ReadyForDeployment"))
                .body("$", not(hasKey("tags")));

        patch(environmentPath(), Map.of("Description", "second")).statusCode(200);

        given().when().get(environmentPath()).then().statusCode(200)
                .body("Name", equalTo("gamma"))
                .body("Description", equalTo("second"))
                .body("Monitors.AlarmArn", contains(ALARM));
    }

    @Test
    void anEnvironmentUpdateRequiresTheRoleOfAMonitorAndChangesNothingWhenRefused() {
        patch(environmentPath(), Map.of("Name", "gamma", "Monitors", new Object[] {Map.of("AlarmArn", ALARM)}))
                .statusCode(400)
                .body("message", equalTo("1 validation error detected: Value null at 'alarmRoleArn' failed to satisfy "
                        + "constraint: Member must not be null."));

        Map<String, String> monitor = Map.of("AlarmArn", ALARM, "AlarmRoleArn", ROLE);
        patch(environmentPath(), Map.of("Monitors", Collections.nCopies(6, monitor))).statusCode(400)
                .body("message", containsString("Value '[Monitor(alarmArn=" + ALARM + ", alarmRoleArn=" + ROLE + "), "))
                .body("message", containsString("'monitors' failed to satisfy constraint: Member must have length "
                        + "less than or equal to 5"));

        given().when().get(environmentPath()).then().statusCode(200).body("Name", equalTo("beta"));
    }

    @Test
    void aProfileUpdateSetsAndClearsItsValidatorsAndKey() {
        patch(profilePath(), Map.of("Validators", new Object[] {BOOLEAN_FLAG}, "KmsKeyIdentifier", "alias/settings",
                "RetrievalRoleArn", ROLE))
                .statusCode(200)
                .body("Name", equalTo("settings"))
                .body("Description", equalTo("first"))
                .body("Validators", contains(BOOLEAN_FLAG))
                .body("RetrievalRoleArn", equalTo(ROLE))
                .body("KmsKeyArn", equalTo("arn:aws:kms:us-east-1:000000000000:alias/settings"));

        given().when().get("/applications/" + app + "/configurationprofiles").then().statusCode(200)
                .body("Items[0].ValidatorTypes", contains("JSON_SCHEMA"))
                .body("Items[0]", not(hasKey("Validators")))
                .body("Items[0]", not(hasKey("KmsKeyArn")));

        patch(profilePath(), Map.of("Validators", new Object[0], "KmsKeyIdentifier", "")).statusCode(200);

        given().when().get(profilePath()).then().statusCode(200)
                .body("$", not(hasKey("Validators")))
                .body("$", not(hasKey("KmsKeyIdentifier")))
                .body("$", not(hasKey("KmsKeyArn")))
                .body("RetrievalRoleArn", equalTo(ROLE));
    }

    @Test
    void aProfileUpdateCannotChangeTheType() {
        patch(profilePath(), Map.of("Description", "second", "Type", "AWS.AppConfig.FeatureFlags"))
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", containsString("Type"));

        given().when().get(profilePath()).then().statusCode(200)
                .body("Type", equalTo("AWS.Freeform"))
                .body("Description", equalTo("first"));
    }

    @Test
    void aStrategyUpdateKeepsWhatItLeavesOut() {
        String strategy = "/deploymentstrategies/" + id("/deploymentstrategies", Map.of("Name", "slow",
                "DeploymentDurationInMinutes", 10, "GrowthFactor", 20, "FinalBakeTimeInMinutes", 5,
                "ReplicateTo", "NONE"));

        patch(strategy, Map.of("FinalBakeTimeInMinutes", 0, "GrowthType", "EXPONENTIAL")).statusCode(200)
                .body("DeploymentDurationInMinutes", equalTo(10))
                .body("FinalBakeTimeInMinutes", equalTo(0))
                .body("GrowthFactor", equalTo(20.0f))
                .body("GrowthType", equalTo("EXPONENTIAL"));

        patch(strategy, Map.of("DeploymentDurationInMinutes", 1441)).statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '1441' at 'deploymentDurationInMinutes' "
                        + "failed to satisfy constraint: Member must have value less than or equal to 1440"));
        patch(strategy, Map.of("GrowthType", "STEPWISE")).statusCode(400)
                .body("message", equalTo("1 validation error detected: Value 'STEPWISE' at 'growthType' failed to "
                        + "satisfy constraint: Member must satisfy enum value set: [EXPONENTIAL, LINEAR]"));
        given().when().get(strategy).then().statusCode(200)
                .body("DeploymentDurationInMinutes", equalTo(10))
                .body("GrowthType", equalTo("EXPONENTIAL"));
    }

    @Test
    void whatAnUpdateDoesNotFindIsNamed() {
        String missing = " could not be found for account 000000000000.";
        patch("/applications/abcd123/environments/" + environment, Map.of("Name", "x")).statusCode(404)
                .body("message", equalTo("Environment with Application Id abcd123 and Environment Id " + environment
                        + missing));
        patch("/applications/" + app + "/configurationprofiles/abcd123", Map.of("Name", "x")).statusCode(404)
                .body("message", equalTo("Configuration Profile with Application Id " + app
                        + " and Configuration Profile Id abcd123" + missing));
        patch("/deploymentstrategies/qzx7k2m", Map.of("Description", "x")).statusCode(404)
                .body("message", equalTo("DeploymentStrategy with Id qzx7k2m could not be found."));
        patch("/deploymentstrategies/AppConfig.AllAtOnce", Map.of("Description", "x")).statusCode(400)
                .body("message", equalTo("Cannot update predefined Deployment Strategy AppConfig.AllAtOnce"));
    }

    @Test
    void aWrongProfileIdentifierIsNamedBeforeAWrongApplication() {
        String longApp = "a".repeat(65);
        String longProfile = "p".repeat(129);
        patch("/applications/" + longApp + "/configurationprofiles/" + longProfile, Map.of("Name", "x"))
                .statusCode(400)
                .body("message", equalTo("2 validation errors detected: Value '" + longProfile
                        + "' at 'configurationProfileId' failed to satisfy constraint: Member must have length less "
                        + "than or equal to 128; Value '" + longApp + "' at 'applicationId' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 64"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "\"text\"", "{\"Name\":"})
    void aBodyThatIsNotAnObjectIsRefused(String body) {
        given().contentType(ContentType.JSON).body(body).when().patch(environmentPath())
                .then().statusCode(400).body("__type", equalTo("BadRequestException"));
        given().when().get(environmentPath()).then().statusCode(200).body("Name", equalTo("beta"));
    }

    @Test
    void aValidatorDecidesValidateConfigurationAndStartDeployment() {
        patch(profilePath(), Map.of("Validators", new Object[] {BOOLEAN_FLAG})).statusCode(200);
        String accepted = version("{\"enabled\": true}");
        String refused = version("{\"enabled\": \"yes\"}");
        String reason = "instance type (string) does not match any allowed primitive type";

        validate(accepted).statusCode(204);
        validate(refused).statusCode(400).body("message", containsString(reason));
        validate("99").statusCode(404);
        given().when().post(profilePath() + "/validators").then().statusCode(400)
                .body("message", containsString("'configurationVersion'"));

        deploy(refused).statusCode(400).body("message", containsString(reason));
        given().when().get(environmentPath() + "/deployments").then().statusCode(200).body("Items", empty());
        deploy(accepted).statusCode(201);
    }

    @Test
    void aThirdValidatorIsRefusedWithoutItsContent() {
        given().contentType(ContentType.JSON)
                .body(Map.of("Name", "three", "LocationUri", "hosted",
                        "Validators", new Object[] {BOOLEAN_FLAG, BOOLEAN_FLAG, BOOLEAN_FLAG}))
                .when().post("/applications/" + app + "/configurationprofiles")
                .then().statusCode(400)
                .body("message", containsString("Validator(type=JSON_SCHEMA, content=*** REDACTED ***)"))
                .body("message", containsString("'validators' failed to satisfy constraint: Member must have length "
                        + "less than or equal to 2"));
    }

    @Test
    void aDeleteIsRefusedForWhatIsInUseUntilBypassed() {
        String version = version("{}");
        deploy(version).statusCode(201);
        given().queryParam("client_id", "client").when()
                .get("/applications/" + app + "/environments/" + environment + "/configurations/" + profile)
                .then().statusCode(200);

        delete(environmentPath(), "APPLY").statusCode(400).body("message", equalTo(
                "Environment beta is actively being used in your application and cannot be deleted."));
        delete(profilePath(), "BYPASS").statusCode(400).body("message", equalTo("Cannot delete configuration profile "
                + profile + " because there are still hosted configuration versions existing under it."));
        given().when().delete(profilePath() + "/hostedconfigurationversions/" + version).then().statusCode(204);
        delete(profilePath(), "APPLY").statusCode(400);
        given().when().get(profilePath()).then().statusCode(200);

        delete(profilePath(), "BYPASS").statusCode(204);
        delete(environmentPath(), "BYPASS").statusCode(204);
        given().when().get(environmentPath()).then().statusCode(404);
    }

    @ParameterizedTest
    @CsvSource({"SKIP", "bypass"})
    void anUnknownProtectionCheckIsRefused(String check) {
        delete(profilePath(), check).statusCode(400).body("message", equalTo("1 validation error detected: Value '"
                + check + "' at 'deletionProtectionCheck' failed to satisfy constraint: Member must satisfy enum value "
                + "set: [BYPASS, APPLY, ACCOUNT_DEFAULT]"));
        given().when().get(profilePath()).then().statusCode(200);
    }

    @Test
    void accountSettingsAreKept() {
        try {
            given().when().get("/settings").then().statusCode(200)
                    .body("DeletionProtection", equalTo(Map.of("Enabled", false, "ProtectionPeriodInMinutes", 60)))
                    .body("VendedMetrics", equalTo(Map.of()));

            patch("/settings", Map.of("DeletionProtection", Map.of("ProtectionPeriodInMinutes", 30))).statusCode(200);
            patch("/settings", Map.of("DeletionProtection", Map.of("ProtectionPeriodInMinutes", 14))).statusCode(400)
                    .body("message", containsString("'deletionProtection.protectionPeriodInMinutes'"));

            given().when().get("/settings").then().statusCode(200)
                    .body("DeletionProtection", equalTo(Map.of("Enabled", false, "ProtectionPeriodInMinutes", 30)));
        } finally {
            patch("/settings", Map.of("DeletionProtection", Map.of("ProtectionPeriodInMinutes", 60)));
        }
    }

    private String environmentPath() {
        return "/applications/" + app + "/environments/" + environment;
    }

    private String profilePath() {
        return "/applications/" + app + "/configurationprofiles/" + profile;
    }

    private static String id(String path, Map<String, ?> body) {
        return given().contentType(ContentType.JSON).body(body).when().post(path)
                .then().statusCode(201).extract().path("Id");
    }

    private static ValidatableResponse patch(String path, Map<String, ?> body) {
        return given().contentType(ContentType.JSON).body(body).when().patch(path).then();
    }

    private static ValidatableResponse delete(String path, String check) {
        return given().header(PROTECTION_CHECK, check).when().delete(path).then();
    }

    private String version(String content) {
        return given().contentType(ContentType.JSON).body(content).when()
                .post(profilePath() + "/hostedconfigurationversions")
                .then().statusCode(201).extract().header("Version-Number");
    }

    private ValidatableResponse validate(String version) {
        return given().queryParam("configuration_version", version).when().post(profilePath() + "/validators").then();
    }

    private ValidatableResponse deploy(String version) {
        return given().contentType(ContentType.JSON).body(Map.of("ConfigurationProfileId", profile,
                        "ConfigurationVersion", version, "DeploymentStrategyId", "AppConfig.AllAtOnce"))
                .when().post(environmentPath() + "/deployments").then();
    }
}
