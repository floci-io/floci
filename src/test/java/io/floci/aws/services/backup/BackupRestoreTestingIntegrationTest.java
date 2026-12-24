package io.floci.aws.services.backup;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.backup.model.RestoreTestingPlanForGet;
import software.amazon.awssdk.services.backup.model.RestoreTestingSelectionForGet;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Restore testing plans, selections and the Region settings over the wire. The expected bodies are the ones AWS gave in
 * the {@code wire/backup} fixtures of {@code aws/aws-emulator-evaluation-suite}.
 */
@QuarkusTest
class BackupRestoreTestingIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ACCOUNT = "741677900041";
    private static final String REGION = "eu-west-2";
    private static final String PLANS = "/restore-testing/plans";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/restore";
    private static final String SELECTION = "\"RecoveryPointSelection\":{\"Algorithm\":\"LATEST_WITHIN_WINDOW\","
            + "\"RecoveryPointTypes\":[\"SNAPSHOT\"],\"IncludeVaults\":[\"*\"]}";

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final List<String> plans = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void cleanUp() {
        for (String plan : plans) {
            List<String> selections = request(REGION).get(PLANS + "/" + plan + "/selections").jsonPath()
                    .getList("RestoreTestingSelections.RestoreTestingSelectionName");
            if (selections != null) {
                selections.forEach(s -> request(REGION).delete(PLANS + "/" + plan + "/selections/" + s));
            }
            request(REGION).delete(PLANS + "/" + plan);
        }
    }

    @Test
    void aPlanSentWithoutDefaultsAnswersAwsDefaults() {
        String name = plan("defaults");
        String arn = create(name).then().statusCode(201)
                .body("$", aMapWithSize(3))
                .body("CreationTime", notNullValue())
                .body("RestoreTestingPlanName", equalTo(name))
                .body("RestoreTestingPlanArn", matchesPattern("arn:aws:backup:" + REGION + ":" + ACCOUNT
                        + ":restore-testing-plan:" + name + "-[0-9a-f-]{36}"))
                .extract().path("RestoreTestingPlanArn");

        request(REGION).get(PLANS + "/" + name).then().statusCode(200)
                .body("RestoreTestingPlan", aMapWithSize(12))
                .body("RestoreTestingPlan.CreatorRequestId", nullValue())
                .body("RestoreTestingPlan.LastExecutionTime", nullValue())
                .body("RestoreTestingPlan.LastScheduleStatusUpdateTime", nullValue())
                .body("RestoreTestingPlan.ScheduleStatus", nullValue())
                .body("RestoreTestingPlan.LastUpdateTime", notNullValue())
                .body("RestoreTestingPlan.RestoreTestingPlanArn", equalTo(arn))
                .body("RestoreTestingPlan.ScheduleExpression", equalTo("cron(0 5 ? * * *)"))
                .body("RestoreTestingPlan.ScheduleExpressionTimezone", equalTo("Etc/UTC"))
                .body("RestoreTestingPlan.StartWindowHours", equalTo(24))
                .body("RestoreTestingPlan.RecoveryPointSelection", equalTo(Map.of("Algorithm", "LATEST_WITHIN_WINDOW",
                        "ExcludeVaults", List.of(), "IncludeVaults", List.of("*"), "RecoveryPointTypes",
                        List.of("SNAPSHOT"), "SelectionWindowDays", 30)));
    }

    @Test
    void anUpdateKeepsTheIdentityAndMovesTheUpdateTime() {
        String name = plan("update");
        String arn = create(name).path("RestoreTestingPlanArn");

        put(PLANS + "/" + name, "{\"RestoreTestingPlan\":{\"ScheduleExpression\":\"cron(0 6 ? * * *)\","
                + "\"RecoveryPointSelection\":{\"Algorithm\":\"RANDOM_WITHIN_WINDOW\",\"RecoveryPointTypes\":"
                + "[\"CONTINUOUS\"],\"IncludeVaults\":[\"*\"],\"SelectionWindowDays\":45}}}").then().statusCode(200)
                .body("$", aMapWithSize(4))
                .body("UpdateTime", notNullValue())
                .body("RestoreTestingPlanArn", equalTo(arn));

        request(REGION).get(PLANS + "/" + name).then()
                .body("RestoreTestingPlan.RestoreTestingPlanArn", equalTo(arn))
                .body("RestoreTestingPlan.ScheduleExpression", equalTo("cron(0 6 ? * * *)"))
                .body("RestoreTestingPlan.StartWindowHours", equalTo(24))
                .body("RestoreTestingPlan.RecoveryPointSelection.Algorithm", equalTo("RANDOM_WITHIN_WINDOW"))
                .body("RestoreTestingPlan.RecoveryPointSelection.SelectionWindowDays", equalTo(45));
    }

    @Test
    void aDuplicatePlanIsRefusedAndLeavesTheFirst() {
        String name = plan("dup");
        create(name).then().statusCode(201);

        refused(put(PLANS, planBody(name, "cron(0 9 ? * * *)")), "AlreadyExistsException", "ERROR_RT_3000",
                "Restore testing plan [" + name + "] already exists in account [" + ACCOUNT + "].");
        request(REGION).get(PLANS + "/" + name).then()
                .body("RestoreTestingPlan.ScheduleExpression", equalTo("cron(0 5 ? * * *)"));
    }

    @Test
    void aMissingPlanIsRefusedEverywhereButOnItsOwnDelete() {
        String missing = PLANS + "/" + plan("missing");

        for (Response answer : List.of(request(REGION).get(missing), put(missing, "{\"RestoreTestingPlan\":{}}"),
                request(REGION).get(missing + "/selections"), request(REGION).get(missing + "/selections/s"),
                request(REGION).delete(missing + "/selections/s"),
                put(missing + "/selections", selectionBody("s", "EC2", "")))) {
            refused(answer, "ResourceNotFoundException", "ERROR_RT_5000", "Restore testing plan does not exist.");
        }
        request(REGION).delete(missing).then().statusCode(204);
    }

    @Test
    void aSelectionSentWithoutDefaultsAnswersAwsDefaults() {
        String path = PLANS + "/" + plan("sel");
        String arn = create(plans.getLast()).path("RestoreTestingPlanArn");

        put(path + "/selections", selectionBody("every_table", "DynamoDB", "")).then().statusCode(201)
                .body("$", aMapWithSize(4))
                .body("CreationTime", notNullValue())
                .body("RestoreTestingPlanArn", equalTo(arn))
                .body("RestoreTestingPlanName", equalTo(plans.getLast()))
                .body("RestoreTestingSelectionName", equalTo("every_table"));

        request(REGION).get(path + "/selections/every_table").then().statusCode(200)
                .body("RestoreTestingSelection", aMapWithSize(10))
                .body("RestoreTestingSelection.CreatorRequestId", nullValue())
                .body("RestoreTestingSelection.IamRoleArn", equalTo(ROLE))
                .body("RestoreTestingSelection.ProtectedResourceArns", equalTo(List.of("*")))
                .body("RestoreTestingSelection.ProtectedResourceConditions",
                        equalTo(Map.of("StringEquals", List.of(), "StringNotEquals", List.of())))
                .body("RestoreTestingSelection.ProtectedResourceType", equalTo("DynamoDB"))
                .body("RestoreTestingSelection.RestoreMetadataOverrides", equalTo(Map.of()))
                .body("RestoreTestingSelection.ValidationWindowHours", equalTo(0));
        request(REGION).get(path + "/selections").then().statusCode(200)
                .body("NextToken", nullValue())
                .body("RestoreTestingSelections", hasSize(1))
                .body("RestoreTestingSelections[0]", aMapWithSize(6))
                .body("RestoreTestingSelections[0].RestoreTestingSelectionName", equalTo("every_table"));
    }

    @Test
    void aSelectionKeepsItsConditionsOverridesAndTypeThroughAnUpdateOfItsRole() {
        String path = PLANS + "/" + plan("cond") + "/selections";
        create(plans.getLast());
        put(path, selectionBody("tagged", "DynamoDB", ",\"ProtectedResourceConditions\":{\"StringEquals\":"
                + "[{\"Key\":\"aws:ResourceTag/env\",\"Value\":\"prod\"}]},\"ValidationWindowHours\":2,"
                + "\"RestoreMetadataOverrides\":{\"encryptiontype\":\"DEFAULT\"}")).then().statusCode(201);

        put(path + "/tagged", "{\"RestoreTestingSelection\":{\"IamRoleArn\":\"" + ROLE + "-b\"}}").then()
                .statusCode(200).body("$", aMapWithSize(5)).body("UpdateTime", notNullValue());

        request(REGION).get(path + "/tagged").then()
                .body("RestoreTestingSelection.IamRoleArn", equalTo(ROLE + "-b"))
                .body("RestoreTestingSelection.ProtectedResourceConditions", equalTo(Map.of("StringEquals",
                        List.of(Map.of("Key", "aws:ResourceTag/env", "Value", "prod")), "StringNotEquals", List.of())))
                .body("RestoreTestingSelection.RestoreMetadataOverrides", equalTo(Map.of("encryptiontype", "DEFAULT")))
                .body("RestoreTestingSelection.ProtectedResourceType", equalTo("DynamoDB"))
                .body("RestoreTestingSelection.ValidationWindowHours", equalTo(2));
    }

    @Test
    void aSelectionIsRefusedTwiceAndMissedOnlyByARead() {
        String name = plan("twice");
        String path = PLANS + "/" + name + "/selections";
        create(name);
        put(path, selectionBody("one", "EC2", "")).then().statusCode(201);

        refused(put(path, selectionBody("one", "EBS", "")), "AlreadyExistsException", "ERROR_RT_3001",
                "Restore testing plan [" + name + "] in account [" + ACCOUNT + "] already contains selection [one].");
        request(REGION).delete(path + "/one").then().statusCode(204);
        request(REGION).delete(path + "/one").then().statusCode(204);
        refused(request(REGION).get(path + "/one"), "ResourceNotFoundException", "ERROR_RT_5001",
                "Restore testing selection does not exist.");
        request(REGION).get(path).then().body("RestoreTestingSelections", empty());
    }

    @Test
    void plansPageAndEachRegionAndAccountHoldsItsOwn() {
        String account = "741677900042";
        String a = "page_a_" + suffix;
        String b = "page_b_" + suffix;
        RequestSpecification other = given().header("Authorization", auth(account, "eu-west-1"));
        try {
            for (String name : List.of(a, b)) {
                given().spec(other).contentType("application/json").body(planBody(name, "cron(0 5 ? * * *)"))
                        .put(PLANS).then().statusCode(201);
            }
            String token = given().spec(other).get(PLANS + "?MaxResults=1").then().statusCode(200)
                    .body("RestoreTestingPlans.RestoreTestingPlanName", equalTo(List.of(a)))
                    .body("RestoreTestingPlans[0]", aMapWithSize(10))
                    .body("NextToken", notNullValue()).extract().path("NextToken");
            given().spec(other).queryParam("NextToken", token).get(PLANS).then().statusCode(200)
                    .body("RestoreTestingPlans.RestoreTestingPlanName", equalTo(List.of(b)))
                    .body("NextToken", nullValue());
            given().header("Authorization", auth(account, "us-west-2")).get(PLANS).then()
                    .body("RestoreTestingPlans", empty());
            request("eu-west-1").get(PLANS + "/" + a).then().statusCode(400);
        } finally {
            given().spec(other).delete(PLANS + "/" + a);
            given().spec(other).delete(PLANS + "/" + b);
        }
    }

    @Test
    void theSdkReadsPlansSelectionsAndTags() {
        String name = plan("sdk");
        try (BackupClient client = AwsTestClients.create(BackupClient.builder(), ACCOUNT, Region.of(REGION))) {
            String arn = client.createRestoreTestingPlan(r -> r.tags(Map.of("env", "test")).creatorRequestId("r-" + name)
                    .restoreTestingPlan(p -> p.restoreTestingPlanName(name).scheduleExpression("cron(0 5 ? * * *)")
                            .recoveryPointSelection(s -> s.algorithm("LATEST_WITHIN_WINDOW").includeVaults("*")
                                    .recoveryPointTypesWithStrings("SNAPSHOT")))).restoreTestingPlanArn();
            client.createRestoreTestingSelection(r -> r.restoreTestingPlanName(name).restoreTestingSelection(
                    s -> s.restoreTestingSelectionName("s").protectedResourceType("EC2").iamRoleArn(ROLE)));

            RestoreTestingPlanForGet plan = client.getRestoreTestingPlan(r -> r.restoreTestingPlanName(name))
                    .restoreTestingPlan();
            assertEquals("r-" + name, plan.creatorRequestId());
            assertEquals(plan.creationTime(), plan.lastUpdateTime());
            RestoreTestingSelectionForGet selection = client.getRestoreTestingSelection(
                    r -> r.restoreTestingPlanName(name).restoreTestingSelectionName("s")).restoreTestingSelection();
            assertEquals(List.of("*"), selection.protectedResourceArns());

            assertEquals(Map.of("env", "test"), client.listTags(r -> r.resourceArn(arn)).tags());
            client.tagResource(r -> r.resourceArn(arn).tags(Map.of("added", "yes")));
            client.untagResource(r -> r.resourceArn(arn).tagKeyList("env"));
            assertEquals(Map.of("added", "yes"), client.listTags(r -> r.resourceArn(arn)).tags());
        }
    }

    @Test
    void regionSettingsStartWithEveryTypeOnAndKeepWhatAnUpdateLeavesOut() {
        String region = "ap-south-1";
        request(region).get("/account-settings").then().statusCode(200)
                .body("$", aMapWithSize(3))
                .body("ResourceTypeOptInIncremental", nullValue())
                .body("ResourceTypeManagementPreference", equalTo(Map.of("DynamoDB", true, "EFS", true)))
                .body("ResourceTypeOptInPreference", aMapWithSize(19))
                .body("ResourceTypeOptInPreference.values()", everyItem(is(true)))
                .body("ResourceTypeOptInPreference", hasKey("SAP HANA on Amazon EC2"));

        given().spec(request(region)).contentType("application/json")
                .body("{\"ResourceTypeOptInPreference\":{\"Aurora\":false},"
                        + "\"ResourceTypeManagementPreference\":{\"EFS\":false}}")
                .put("/account-settings").then().statusCode(200).body(emptyString());

        request(region).get("/account-settings").then()
                .body("ResourceTypeOptInPreference", aMapWithSize(19))
                .body("ResourceTypeOptInPreference.Aurora", is(false))
                .body("ResourceTypeOptInPreference.EC2", is(true))
                .body("ResourceTypeManagementPreference", equalTo(Map.of("DynamoDB", true, "EFS", false)));
        request("ap-south-2").get("/account-settings").then()
                .body("ResourceTypeOptInPreference.Aurora", is(true));
    }

    /** Each plan refusal AWS was probed for: the member as sent, the error type, its code and its message. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "-", value = {
        "RestoreTestingPlanName | \"a-dash\" | InvalidParameterValueException | ERROR_RT_0020 | Invalid restore testing plan name.",
        "RestoreTestingPlanName | \"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\" | InvalidParameterValueException | ERROR_RT_0020 | Invalid restore testing plan name.",
        "ScheduleExpression | \"nope\" | InvalidParameterValueException | ERROR_RT_0030 | Schedule expression is not valid.",
        "ScheduleExpression | \"at(2099-01-01T05:00:00)\" | InvalidParameterValueException | ERROR_RT_0030 | Schedule expression is not valid.",
        "ScheduleExpressionTimezone | \"Mars/Base\" | InvalidParameterValueException | ERROR_RT_0028 | Invalid schedule expression timezone.",
        "StartWindowHours | -1 | InvalidParameterValueException | ERROR_RT_0013 | Start window hours must be between [1] and [168].",
        "StartWindowHours | 169 | InvalidParameterValueException | ERROR_RT_0013 | Start window hours must be between [1] and [168].",
        "Algorithm | null | MissingParameterValueException | ERROR_RT_1003 | Recovery point selection algorithm cannot be null.",
        "RecoveryPointTypes | null | MissingParameterValueException | ERROR_RT_1010 | Recovery point types cannot be null or empty.",
        "RecoveryPointTypes | [] | MissingParameterValueException | ERROR_RT_1010 | Recovery point types cannot be null or empty.",
        "IncludeVaults | null | MissingParameterValueException | ERROR_RT_1004 | \"IncludeVaults\" list cannot be null or empty.",
        "IncludeVaults | [] | MissingParameterValueException | ERROR_RT_1004 | \"IncludeVaults\" list cannot be null or empty.",
        "IncludeVaults | [\"vault-name\"] | InvalidParameterValueException | ERROR_RT_0009 | Invalid ARN.",
        "ExcludeVaults | [\"vault-name\"] | InvalidParameterValueException | ERROR_RT_0009 | Invalid ARN.",
        "SelectionWindowDays | 0 | InvalidParameterValueException | ERROR_RT_0012 | Restore testing selection window days must be between [1] and [365].",
        "SelectionWindowDays | 366 | InvalidParameterValueException | ERROR_RT_0012 | Restore testing selection window days must be between [1] and [365].",
        "Tags | {\"a\":null} | InvalidParameterValueException | ERROR_RT_0040 | Tag value must be between 0 and 256 characters and must not be null.",
        "StartWindowHours | 2147483648 | InvalidParameterValueException | ERROR_RT_0013 | Start window hours must be between [1] and [168].",
        "StartWindowHours | 4294967303 | InvalidParameterValueException | ERROR_RT_0013 | Start window hours must be between [1] and [168].",
        "StartWindowHours | \"abc\" | SerializationException | - | STRING_VALUE can not be converted to an Integer",
        "RestoreTestingPlanName | null | ValidationException | - | 1 validation error detected: Value null at 'restoreTestingPlan.restoreTestingPlanName' failed to satisfy constraint: Member must not be null",
        "RestoreTestingPlan | null | ValidationException | - | 1 validation error detected: Value null at 'restoreTestingPlan' failed to satisfy constraint: Member must not be null",
        "RestoreTestingPlan | {} | ValidationException | - | 3 validation errors detected: Value null at 'restoreTestingPlan.restoreTestingPlanName' failed to satisfy constraint: Member must not be null; Value null at 'restoreTestingPlan.scheduleExpression' failed to satisfy constraint: Member must not be null; Value null at 'restoreTestingPlan.recoveryPointSelection' failed to satisfy constraint: Member must not be null",
        "Algorithm | \"NEWEST\" | ValidationException | - | 1 validation error detected: Value 'NEWEST' at 'restoreTestingPlan.recoveryPointSelection.algorithm' failed to satisfy constraint: Member must satisfy enum value set: [RANDOM_WITHIN_WINDOW, LATEST_WITHIN_WINDOW]",
        "RecoveryPointTypes | [\"TAPE\"] | ValidationException | - | 1 validation error detected: Value '[TAPE]' at 'restoreTestingPlan.recoveryPointSelection.recoveryPointTypes' failed to satisfy constraint: Member must satisfy constraint: [Member must satisfy enum value set: [SNAPSHOT, CONTINUOUS]]"})
    void aPlanIsRefusedAsOnAws(String member, String value, String type, String code, String message) {
        String name = plan("refused");
        ObjectNode body = (ObjectNode) JSON.readTree(planBody(name, "cron(0 5 ? * * *)"));
        ObjectNode plan = (ObjectNode) body.get("RestoreTestingPlan");
        ObjectNode owner = List.of("Tags", "RestoreTestingPlan").contains(member) ? body
                : List.of("Algorithm", "RecoveryPointTypes", "IncludeVaults", "ExcludeVaults", "SelectionWindowDays")
                        .contains(member) ? (ObjectNode) plan.get("RecoveryPointSelection") : plan;
        owner.set(member, JSON.readTree(value));

        refusedAs(put(PLANS, body.toString()), type, code, message);
        request(REGION).get(PLANS + "/" + name).then().statusCode(400);
    }

    /** Each selection refusal AWS was probed for, as {@link #aPlanIsRefusedAsOnAws}. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "-", value = {
        "RestoreTestingSelectionName | \"x-dash\" | InvalidParameterValueException | ERROR_RT_0021 | Invalid restore testing selection name.",
        "ProtectedResourceType | \"Lambda\" | InvalidParameterValueException | ERROR_RT_0022 | Invalid resource type. Valid options: [EFS, RDS, FSX, DOCUMENTDB, NEPTUNE, DYNAMODB, REDSHIFT, EC2, EBS, AURORA, S3].",
        "ProtectedResourceArns | [\"nope\"] | InvalidParameterValueException | ERROR_RT_0016 | The selection contains [1] invalid protected resource ARN(s) for resource type [EC2].",
        "ProtectedResourceArns | [\"*\",\"arn:aws:ec2:eu-west-2:741677900041:instance/i-1\"] | InvalidParameterValueException | ERROR_RT_0015 | If using the wildcard selector \"*\" in protected resource ARNs, it must be the only value in the list.",
        "ProtectedResourceConditions | {\"StringEquals\":[{\"Key\":\"env\",\"Value\":\"prod\"}]} | InvalidParameterValueException | ERROR_RT_0043 | A condition key must start with one of the following prefixes: [aws:ResourceTag/]",
        "ValidationWindowHours | 169 | InvalidParameterValueException | ERROR_RT_0019 | Validation window hours must be between [0] and [168].",
        "RestoreMetadataOverrides | {\"nope\":\"1\"} | InvalidParameterValueException | ERROR_RT_0031 | Restore metadata overrides are invalid: Restore metadata overrides contain an invalid or non-overridable key. Overridable keys: [iaminstanceprofilename, instancetype, subnetid, securitygroupids, requireimdsv2].",
        "RestoreTestingSelectionName | null | ValidationException | - | 1 validation error detected: Value null at 'restoreTestingSelection.restoreTestingSelectionName' failed to satisfy constraint: Member must not be null",
        "ProtectedResourceType | null | ValidationException | - | 1 validation error detected: Value null at 'restoreTestingSelection.protectedResourceType' failed to satisfy constraint: Member must not be null",
        "IamRoleArn | null | ValidationException | - | 1 validation error detected: Value null at 'restoreTestingSelection.iamRoleArn' failed to satisfy constraint: Member must not be null",
        "RestoreTestingSelection | null | ValidationException | - | 1 validation error detected: Value null at 'restoreTestingSelection' failed to satisfy constraint: Member must not be null"})
    void aSelectionIsRefusedAsOnAws(String member, String value, String type, String code, String message) {
        String path = PLANS + "/" + plan("selref") + "/selections";
        create(plans.getLast());
        ObjectNode body = (ObjectNode) JSON.readTree(selectionBody("x", "EC2", ""));
        ObjectNode owner = "RestoreTestingSelection".equals(member) ? body
                : (ObjectNode) body.get("RestoreTestingSelection");
        owner.set(member, JSON.readTree(value));

        refusedAs(put(path, body.toString()), type, code, message);
        request(REGION).get(path).then().body("RestoreTestingSelections", empty());
    }

    @Test
    void aSelectionTakesArnsOrConditionsAndARoleArn() {
        String path = PLANS + "/" + plan("arns") + "/selections";
        create(plans.getLast());
        String arns = ",\"ProtectedResourceArns\":[\"arn:aws:ec2:eu-west-2:" + ACCOUNT + ":instance/i-1\"]";

        refused(put(path, selectionBody("x", "EC2", arns + ",\"ProtectedResourceConditions\":{\"StringEquals\":"
                + "[{\"Key\":\"aws:ResourceTag/env\",\"Value\":\"prod\"}]}")), "InvalidParameterValueException",
                "ERROR_RT_0018", "A selection can have either protected resource ARNs or conditions, not both.");
        put(path, selectionBody("x", "EC2", "").replace(ROLE, "nope")).then().statusCode(403)
                .header("X-Amzn-Errortype", "AccessDeniedException")
                .body("$", aMapWithSize(2)).body("Context", nullValue())
                .body("Message", equalTo("Insufficient privileges to perform this action."));
        for (String role : List.of("arn:aws:iam::12345:role/r", "arn:aws:iam:eu-west-2:" + ACCOUNT + ":role/r",
                "arn:aws:iam::" + ACCOUNT + ":user/r", "arn:aws:iam::" + ACCOUNT + ":role/")) {
            put(path, selectionBody("x", "EC2", "").replace(ROLE, role)).then().statusCode(403);
        }
        for (String arn : List.of("arn:aws:ec2:eu-west-2:" + ACCOUNT, "arn::ec2:eu-west-2:" + ACCOUNT + ":instance/i-1",
                "arn:aws::eu-west-2:" + ACCOUNT + ":instance/i-1", "arn:aws:ec2:eu-west-2:" + ACCOUNT + ":")) {
            refused(put(path, selectionBody("x", "EC2", ",\"ProtectedResourceArns\":[\"" + arn + "\"]")),
                    "InvalidParameterValueException", "ERROR_RT_0016", "The selection contains [1] invalid protected "
                            + "resource ARN(s) for resource type [EC2].");
        }
        put(path, selectionBody("x", "ec2", arns)).then().statusCode(201);
        put(path, selectionBody("cn", "EC2", "").replace(ROLE, "arn:aws-cn:iam::" + ACCOUNT + ":role/path/r")).then()
                .statusCode(201);
    }

    @Test
    void anUpdateOfOneConditionListEmptiesTheOther() {
        String path = PLANS + "/" + plan("lists") + "/selections";
        create(plans.getLast());
        put(path, selectionBody("s", "EC2", conditions("\"StringNotEquals\":" + pair("env", "dev")))).then()
                .statusCode(201);

        updateConditions(path + "/s", "\"StringEquals\":" + pair("team", "data"));
        assertConditions(path + "/s", List.of(Map.of("Key", "aws:ResourceTag/team", "Value", "data")),
                List.of());

        updateConditions(path + "/s", "\"StringNotEquals\":[]");
        assertConditions(path + "/s", List.of(), List.of());
    }

    private static void updateConditions(String path, String lists) {
        put(path, "{\"RestoreTestingSelection\":{" + conditions(lists).substring(1) + "}}").then().statusCode(200);
    }

    private static void assertConditions(String path, List<Map<String, String>> equal, List<Map<String, String>> not) {
        request(REGION).get(path).then().body("RestoreTestingSelection.ProtectedResourceConditions",
                equalTo(Map.of("StringEquals", equal, "StringNotEquals", not)));
    }

    private static String conditions(String lists) {
        return ",\"ProtectedResourceConditions\":{" + lists + "}";
    }

    private static String pair(String tag, String value) {
        return "[{\"Key\":\"aws:ResourceTag/" + tag + "\",\"Value\":\"" + value + "\"}]";
    }

    @Test
    void aFractionIsDroppedFromAnInteger() {
        String name = plan("fraction");
        put(PLANS, planBody(name, "cron(0 5 ? * * *)").replace("\"ScheduleExpression\"",
                "\"StartWindowHours\":7.5,\"ScheduleExpression\"")).then().statusCode(201);
        request(REGION).get(PLANS + "/" + name).then().body("RestoreTestingPlan.StartWindowHours", equalTo(7));
    }

    @Test
    void tagResourceRefusesAValueOver256Characters() {
        String arn = create(plan("longtag")).then().statusCode(201).extract().path("RestoreTestingPlanArn");
        String longest = "v".repeat(256);

        request(REGION).contentType("application/json").body("{\"Tags\":{\"a\":\"" + longest + "\"}}")
                .post("/tags/" + arn).then().statusCode(200);
        request(REGION).contentType("application/json").body("{\"Tags\":{\"a\":\"" + longest + "v\"}}")
                .post("/tags/" + arn).then().statusCode(400)
                .header("X-Amzn-Errortype", "InvalidParameterValueException")
                .body("$", aMapWithSize(4)).body("Code", equalTo("ERROR_3030"))
                .body("Message", equalTo("Invalid tag value, tag values can be up to 256 characters"));
        request(REGION).get("/tags/" + arn).then().body("Tags", equalTo(Map.of("a", longest)));
    }

    @Test
    void aRepeatedCreatorRequestIdAnswersTheFirstPlan() {
        String name = plan("token");
        String body = planBody(name, "cron(99 99 ? * * *)").replaceFirst("\\{", "{\"CreatorRequestId\":\"r1\",");

        String first = put(PLANS, body).then().statusCode(201).extract().asString();
        put(PLANS, body).then().statusCode(201).body(equalTo(first));
        refused(put(PLANS, body.replace("r1", "r2")), "AlreadyExistsException", "ERROR_RT_3000",
                "Restore testing plan [" + name + "] already exists in account [" + ACCOUNT + "].");
    }

    @Test
    void anUpdateMergesTheRecoveryPointSelectionAndARefusedOneChangesNothing() {
        String name = plan("merge");
        create(name);

        put(PLANS + "/" + name, "{\"RestoreTestingPlan\":{\"RecoveryPointSelection\":{\"SelectionWindowDays\":9}}}")
                .then().statusCode(200);
        refused(put(PLANS + "/" + name, "{\"RestoreTestingPlan\":{\"ScheduleExpression\":\"cron(0 7 ? * * *)\","
                + "\"StartWindowHours\":169}}"), "InvalidParameterValueException", "ERROR_RT_0013",
                "Start window hours must be between [1] and [168].");
        refusedAs(put(PLANS + "/" + name, "{}"), "ValidationException", null, "1 validation error detected: Value "
                + "null at 'restoreTestingPlan' failed to satisfy constraint: Member must not be null");

        request(REGION).get(PLANS + "/" + name).then()
                .body("RestoreTestingPlan.ScheduleExpression", equalTo("cron(0 5 ? * * *)"))
                .body("RestoreTestingPlan.RecoveryPointSelection", equalTo(Map.of("Algorithm", "LATEST_WITHIN_WINDOW",
                        "ExcludeVaults", List.of(), "IncludeVaults", List.of("*"), "RecoveryPointTypes",
                        List.of("SNAPSHOT"), "SelectionWindowDays", 9)));
    }

    @Test
    void aPlanIsDeletedOnlyOnceItsSelectionsAre() {
        String name = plan("holds");
        create(name);
        put(PLANS + "/" + name + "/selections", selectionBody("s", "EC2", "")).then().statusCode(201);

        refused(request(REGION).delete(PLANS + "/" + name), "InvalidRequestException", "ERROR_RT_7000",
                "Related restore testing selections must be deleted prior to deleting restore testing plan [" + name
                        + "].");
        request(REGION).delete(PLANS + "/" + name + "/selections/s").then().statusCode(204);
        request(REGION).delete(PLANS + "/" + name).then().statusCode(204);
        request(REGION).get(PLANS + "/" + name).then().statusCode(400);
    }

    @Test
    void aListRefusesAPageSizeOutOfBoundsAndAnUnknownToken() {
        refusedAs(request(REGION).get(PLANS + "?MaxResults=0"), "ValidationException", null, "1 validation error "
                + "detected: Value '0' at 'maxResults' failed to satisfy constraint: Member must have value greater than "
                + "or equal to 1");
        refusedAs(request(REGION).get(PLANS + "?MaxResults=1001"), "ValidationException", null, "1 validation error "
                + "detected: Value '1001' at 'maxResults' failed to satisfy constraint: Member must have value less than "
                + "or equal to 1000");
        refused(request(REGION).get(PLANS + "?NextToken=nope"), "InvalidParameterValueException", "ERROR_RT_0023",
                "Next token is invalid.");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "ResourceTypeOptInPreference | ERROR_41007 | Element present in resource type opt in preference has invalid values. Please use describeRegionSettings API to know the supported resource types",
        "ResourceTypeManagementPreference | ERROR_41014 | Management Preference contains resources that does not have an option to be managed by AWS Backup.Please use describeRegionSettings API to know the supported resource types",
        "ResourceTypeOptInIncremental | ERROR_41021 | Element present in incremental preference has invalid values. Please check your incremental preference input value"})
    void regionSettingsRefuseAnUnknownType(String member, String code, String message) {
        String region = "ap-south-2";
        String before = request(region).get("/account-settings").asString();

        given().spec(request(region)).contentType("application/json").body("{\"" + member + "\":{\"Nope\":true}}")
                .put("/account-settings").then().statusCode(400)
                .header("X-Amzn-Errortype", "InvalidParameterValueException")
                .body("$", aMapWithSize(4)).body("Code", equalTo(code)).body("Message", equalTo(message));
        assertEquals(before, request(region).get("/account-settings").asString());
    }

    @Test
    void regionSettingsRefuseTextAndTakeTheIncrementalAndExternalTypes() {
        RequestSpecification region = request("ap-south-3").contentType("application/json");
        given().spec(region).body("{\"ResourceTypeOptInPreference\":{\"EKS\":\"abc\"}}").put("/account-settings").then()
                .statusCode(400).header("X-Amzn-Errortype", "SerializationException")
                .body(containsString("STRING_VALUE can not be converted to an Boolean"));
        given().spec(region).body("{}").put("/account-settings").then().statusCode(200);
        given().spec(region).body("{\"ResourceTypeOptInPreference\":{\"BackupExternal-VMWARE_VM\":false},"
                + "\"ResourceTypeOptInIncremental\":{\"DynamoDB\":true}}").put("/account-settings").then().statusCode(200);
        given().spec(region).get("/account-settings").then()
                .body("ResourceTypeOptInPreference", aMapWithSize(20))
                .body("ResourceTypeOptInPreference.'BackupExternal-VMWARE_VM'", is(false))
                .body("ResourceTypeOptInIncremental", equalTo(Map.of("DynamoDB", true)));
    }

    private String plan(String label) {
        String name = label + "_" + suffix;
        plans.add(name);
        return name;
    }

    private static Response create(String name) {
        return put(PLANS, planBody(name, "cron(0 5 ? * * *)"));
    }

    private static String planBody(String name, String schedule) {
        return "{\"RestoreTestingPlan\":{\"RestoreTestingPlanName\":\"" + name + "\",\"ScheduleExpression\":\""
                + schedule + "\"," + SELECTION + "}}";
    }

    private static String selectionBody(String name, String type, String more) {
        return "{\"RestoreTestingSelection\":{\"RestoreTestingSelectionName\":\"" + name
                + "\",\"ProtectedResourceType\":\"" + type + "\",\"IamRoleArn\":\"" + ROLE + "\"" + more + "}}";
    }

    private static Response put(String path, String body) {
        return request(REGION).contentType("application/json").body(body).put(path);
    }

    private static RequestSpecification request(String region) {
        return given().header("Authorization", auth(ACCOUNT, region));
    }

    private static String auth(String account, String region) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261223/" + region + "/backup/aws4_request";
    }

    /** A refusal with AWS's {@code Code}, or without one, where the message is all the body says. */
    private static void refusedAs(Response answer, String type, String code, String message) {
        if (code != null) {
            refused(answer, type, code, message);
            return;
        }
        answer.then().statusCode(400).header("X-Amzn-Errortype", type);
        String member = answer.jsonPath().get("message") != null ? "message" : "Message";
        assertEquals(message, answer.jsonPath().getString(member));
    }

    /** The refusal AWS answers: the type in the header, and a body of {@code Code} and {@code Message} alone. */
    private static ValidatableResponse refused(Response answer, String type, String code, String message) {
        return answer.then().statusCode(400)
                .header("X-Amzn-Errortype", type)
                .body("$", equalTo(Map.of("Code", code, "Message", message)));
    }
}
