package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationKmsKeyPropertiesIntegrationTest {

    private static final String KEY_RESOURCE = "Key";
    private static final String KEY_DESCRIPTION = "CloudFormation key properties";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void createStackPreservesKmsKeySpecAndUsage() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-spec-" + account;
        createStack(account, stack, template("""
            "KeySpec": "ECC_NIST_P256",
            "KeyUsage": "SIGN_VERIFY"
            """));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", EnforcementFixtures.auth(account, "cloudformation"));

        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, EnforcementFixtures.auth(account, "cloudformation"));
        JsonPath key = kms(account, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId));
        assertAll(
                () -> assertEquals(keyId, key.getString("KeyMetadata.KeyId")),
                () -> assertEquals("ECC_NIST_P256", key.getString("KeyMetadata.KeySpec")),
                () -> assertEquals("SIGN_VERIFY", key.getString("KeyMetadata.KeyUsage")));
    }

    @Test
    void createStackUsesDefaultKeySpecAndUsageWhenOmitted() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-default-" + account;
        createStack(account, stack, template(""));
        CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", EnforcementFixtures.auth(account, "cloudformation"));

        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, EnforcementFixtures.auth(account, "cloudformation"));
        JsonPath key = kms(account, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId));

        assertAll(
                () -> assertEquals(keyId, key.getString("KeyMetadata.KeyId")),
                () -> assertEquals("SYMMETRIC_DEFAULT", key.getString("KeyMetadata.KeySpec")),
                () -> assertEquals("ENCRYPT_DECRYPT", key.getString("KeyMetadata.KeyUsage")));
    }

    @Test
    void updateStackChangesDescriptionAndTagsInPlace() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-update-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        CfnRequests.deploy("CreateStack", stack, template("v1", tags("one")), auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);
        String arn = kms(account, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId))
                .getString("KeyMetadata.Arn");
        int keysBefore = kms(account, "ListKeys", "{}").getList("Keys").size();

        CfnRequests.deploy("UpdateStack", stack, template("v2", tags("two")), auth, "UPDATE_COMPLETE");

        JsonPath key = kms(account, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId));
        assertAll(
                () -> assertEquals(keyId, CfnRequests.physicalId(stack, KEY_RESOURCE, auth)),
                () -> assertEquals(arn, key.getString("KeyMetadata.Arn")),
                () -> assertEquals("v2", key.getString("KeyMetadata.Description")),
                () -> assertEquals(keysBefore, kms(account, "ListKeys", "{}").getList("Keys").size()),
                () -> assertEquals(List.of("two"), kms(account, "ListResourceTags",
                        "{\"KeyId\":\"%s\"}".formatted(keyId)).getList("Tags.TagValue")));
    }

    @Test
    void updateStackRollsBackWhenKeyUsageChanges() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-immutable-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        CfnRequests.deploy("CreateStack", stack, template(KEY_DESCRIPTION, ""), auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);
        int keysBefore = kms(account, "ListKeys", "{}").getList("Keys").size();

        CfnRequests.deploy("UpdateStack", stack, template("v2", "\"KeySpec\": \"ECC_NIST_P256\",\n\"KeyUsage\": \"SIGN_VERIFY\""),
                auth, "UPDATE_ROLLBACK_COMPLETE");

        JsonPath key = kms(account, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId));
        assertAll(
                () -> assertEquals(keyId, CfnRequests.physicalId(stack, KEY_RESOURCE, auth)),
                () -> assertEquals(KEY_DESCRIPTION, key.getString("KeyMetadata.Description")),
                () -> assertEquals("ENCRYPT_DECRYPT", key.getString("KeyMetadata.KeyUsage")),
                () -> assertEquals(keysBefore, kms(account, "ListKeys", "{}").getList("Keys").size()));
    }

    private static final String POLICY_ONE = policy("PolicyOne");
    private static final String POLICY_TWO = policy("PolicyTwo");

    static Stream<Arguments> honoredCreateProperties() {
        return Stream.of(
                Arguments.of("\"KeyPolicy\": " + POLICY_ONE, "GetKeyPolicy", "Policy", "PolicyOne"),
                Arguments.of("\"Enabled\": false", "DescribeKey", "KeyMetadata.KeyState", "Disabled"),
                Arguments.of("\"Enabled\": false", "DescribeKey", "KeyMetadata.Enabled", "false"),
                Arguments.of("\"EnableKeyRotation\": true", "GetKeyRotationStatus", "KeyRotationEnabled", "true"),
                Arguments.of("\"EnableKeyRotation\": true", "GetKeyRotationStatus", "RotationPeriodInDays", "365"),
                Arguments.of(rotation(180), "GetKeyRotationStatus", "RotationPeriodInDays", "180"),
                Arguments.of("\"RotationPeriodInDays\": 180", "GetKeyRotationStatus", "KeyRotationEnabled", "false"),
                Arguments.of("\"Origin\": \"EXTERNAL\"", "DescribeKey", "KeyMetadata.Origin", "EXTERNAL"),
                Arguments.of("\"Origin\": \"EXTERNAL\"", "DescribeKey", "KeyMetadata.KeyState", "PendingImport"),
                Arguments.of("\"MultiRegion\": true", "DescribeKey", "KeyMetadata.MultiRegion", "true"));
    }

    @ParameterizedTest
    @MethodSource("honoredCreateProperties")
    void createStackHonorsKeyProperty(String property, String action, String path, String expected) {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-honor-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        CfnRequests.deploy("CreateStack", stack, template(property), auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);

        String actual = kms(account, action, "{\"KeyId\":\"%s\"}".formatted(keyId)).getString(path);

        assertTrue(actual.contains(expected), path + " was " + actual);
    }

    @Test
    void updateChangesKeyPropertiesInPlaceAndARolledBackUpdateRestoresThem() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-lifecycle-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        String keyBody = "{\"KeyId\":\"%s\"}";
        CfnRequests.deploy("CreateStack", stack, template("v1",
                "\"Enabled\": false,\n\"EnableKeyRotation\": false,\n\"KeyPolicy\": " + POLICY_ONE + ",\n" + tags("one")),
                auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);

        CfnRequests.deploy("UpdateStack", stack, template("v2",
                "\"Enabled\": true,\n\"EnableKeyRotation\": true,\n\"KeyPolicy\": " + POLICY_TWO + ",\n" + tags("two")),
                auth, "UPDATE_COMPLETE");

        JsonPath updated = kms(account, "DescribeKey", keyBody.formatted(keyId));
        assertAll(
                () -> assertEquals(keyId, CfnRequests.physicalId(stack, KEY_RESOURCE, auth)),
                () -> assertEquals("Enabled", updated.getString("KeyMetadata.KeyState")),
                () -> assertTrue(kms(account, "GetKeyRotationStatus", keyBody.formatted(keyId))
                        .getBoolean("KeyRotationEnabled")),
                () -> assertTrue(kms(account, "GetKeyPolicy", keyBody.formatted(keyId))
                        .getString("Policy").contains("PolicyTwo")));

        String failing = failing(template("v3",
                "\"Enabled\": false,\n\"EnableKeyRotation\": false,\n" + tags("three")));
        CfnRequests.deploy("UpdateStack", stack, failing, auth, "UPDATE_ROLLBACK_COMPLETE");

        JsonPath restored = kms(account, "DescribeKey", keyBody.formatted(keyId));
        assertAll(
                () -> assertEquals(keyId, CfnRequests.physicalId(stack, KEY_RESOURCE, auth)),
                () -> assertEquals("v2", restored.getString("KeyMetadata.Description")),
                () -> assertEquals("Enabled", restored.getString("KeyMetadata.KeyState")),
                () -> assertTrue(kms(account, "GetKeyRotationStatus", keyBody.formatted(keyId))
                        .getBoolean("KeyRotationEnabled")),
                () -> assertEquals(List.of("two"), kms(account, "ListResourceTags", keyBody.formatted(keyId))
                        .getList("Tags.TagValue")));

        CfnRequests.deploy("UpdateStack", stack, template("v4", ""), auth, "UPDATE_COMPLETE");

        List<String> tagKeys = kms(account, "ListResourceTags", keyBody.formatted(keyId)).getList("Tags.TagKey");
        assertTrue(tagKeys == null || !tagKeys.contains("env"), "tags after the drop: " + tagKeys);
    }

    @Test
    void updateChangesTheRotationPeriodInPlaceAndADroppedOneGoesBackToTheDefault() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-period-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        CfnRequests.deploy("CreateStack", stack, template(rotation(180)), auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);
        assertEquals(180, rotationPeriod(account, keyId));

        CfnRequests.deploy("UpdateStack", stack, template(rotation(90)), auth, "UPDATE_COMPLETE");
        assertEquals(keyId, CfnRequests.physicalId(stack, KEY_RESOURCE, auth));
        assertEquals(90, rotationPeriod(account, keyId));

        CfnRequests.deploy("UpdateStack", stack, failing(template(rotation(200))), auth, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(90, rotationPeriod(account, keyId));

        CfnRequests.deploy("UpdateStack", stack, failing(template("\"EnableKeyRotation\": false")), auth,
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(90, rotationPeriod(account, keyId));

        CfnRequests.deploy("UpdateStack", stack, template("\"EnableKeyRotation\": true"), auth, "UPDATE_COMPLETE");
        assertEquals(365, rotationPeriod(account, keyId));
    }

    @Test
    void updateKeepsARotationPeriodSetOutsideTheStack() {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-period-outside-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        String rotation = "\"EnableKeyRotation\": true";
        CfnRequests.deploy("CreateStack", stack, template("v1", rotation), auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);
        kms(account, "EnableKeyRotation", "{\"KeyId\":\"%s\",\"RotationPeriodInDays\":120}".formatted(keyId));

        CfnRequests.deploy("UpdateStack", stack, template("v2", rotation), auth, "UPDATE_COMPLETE");

        assertEquals(120, rotationPeriod(account, keyId));
    }

    @ParameterizedTest
    @ValueSource(ints = {89, 2561})
    void aRotationPeriodOutsideTheRangeFailsBeforeAKeyIsCreated(int period) {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-period-range-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");

        String everyKey = "{\"Limit\":1000}";
        List<Object> keysBefore = kms(account, "ListKeys", everyKey).getList("Keys");

        CfnRequests.deploy("CreateStack", stack, template(rotation(period)), auth, "ROLLBACK_COMPLETE");

        assertEquals(keysBefore, kms(account, "ListKeys", everyKey).getList("Keys"));
    }

    @Test
    void deletingTheStackSchedulesTheKeyForDeletionAfterItsPendingWindow() {
        assertEquals(30, deletionWindowAfter(template("")));
        assertEquals(7, deletionWindowAfter(template(pendingWindow(7))));
        assertEquals(10, deletionWindowAfter(template(pendingWindow(7)), template(pendingWindow(10))));
        assertEquals(30, deletionWindowAfter(template(pendingWindow(7)), template("")));
        assertEquals(7, deletionWindowAfter(template(pendingWindow(7)), failing(template(pendingWindow(10)))));
    }

    /** Creates a stack, updates it with each of {@code updates}, deletes it, and returns the key's waiting days. */
    private static long deletionWindowAfter(String template, String... updates) {
        String account = TestAccounts.randomId();
        String stack = "kms-cfn-window-" + account;
        String auth = EnforcementFixtures.auth(account, "cloudformation");
        CfnRequests.deploy("CreateStack", stack, template, auth, "CREATE_COMPLETE");
        String keyId = CfnRequests.physicalId(stack, KEY_RESOURCE, auth);
        for (String update : updates) {
            CfnRequests.deploy("UpdateStack", stack, update, auth,
                    update.contains("BadSecret") ? "UPDATE_ROLLBACK_COMPLETE" : "UPDATE_COMPLETE");
        }

        CfnStackWaits.deleteStack(stack, auth);

        JsonPath key = kms(account, "DescribeKey", "{\"KeyId\":\"%s\"}".formatted(keyId));
        assertEquals("PendingDeletion", key.getString("KeyMetadata.KeyState"));
        return Math.round((key.getDouble("KeyMetadata.DeletionDate") - Instant.now().getEpochSecond()) / 86400);
    }

    private static String pendingWindow(int days) {
        return "\"PendingWindowInDays\": " + days;
    }

    private static int rotationPeriod(String account, String keyId) {
        return kms(account, "GetKeyRotationStatus", "{\"KeyId\":\"%s\"}".formatted(keyId))
                .getInt("RotationPeriodInDays");
    }

    private static String rotation(int periodInDays) {
        return "\"EnableKeyRotation\": true,\n\"RotationPeriodInDays\": " + periodInDays;
    }

    /** The template with a resource that fails, so that its update rolls back. */
    private static String failing(String template) {
        return template.replace("\n  }\n}", ",\n"
                + "\"BadSecret\": {\"Type\": \"AWS::SecretsManager::Secret\", \"Properties\": "
                + "{\"SecretString\": \"x\", \"GenerateSecretString\": {\"PasswordLength\": 8}}}\n  }\n}");
    }

    private static String policy(String sid) {
        return "{\"Version\": \"2012-10-17\", \"Statement\": [{\"Sid\": \"%s\", \"Effect\": \"Allow\", "
                .formatted(sid) + "\"Principal\": {\"AWS\": \"*\"}, \"Action\": \"kms:*\", \"Resource\": \"*\"}]}";
    }

    private static String tags(String value) {
        return "\"Tags\": [{\"Key\": \"env\", \"Value\": \"%s\"}]".formatted(value);
    }

    private static String template(String additionalProperties) {
        return template(KEY_DESCRIPTION, additionalProperties);
    }

    private static String template(String description, String additionalProperties) {
        return """
            {
              "Resources": {
                "Key": {
                  "Type": "AWS::KMS::Key",
                  "Properties": {
                    "Description": "%s"%s
                  }
                }
              }
            }
            """.formatted(description, additionalProperties.isEmpty() ? ""
                    : ",\n" + additionalProperties.strip());
    }

    private static void createStack(String account, String stack, String template) {
        CfnRequests.cfn("CreateStack", stack)
            .header("Authorization", EnforcementFixtures.auth(account, "cloudformation"))
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private static JsonPath kms(String account, String action, String body) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(account, "kms"))
                .header("X-Amz-Target", "TrentService." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().jsonPath();
    }
}
