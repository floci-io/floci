package io.floci.aws.services.iot;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iot.model.CommandExecutionStatus;
import software.amazon.awssdk.services.iot.model.CommandExecutionSummary;
import software.amazon.awssdk.services.iot.model.CommandParameterType;
import software.amazon.awssdk.services.iot.model.CommandSummary;
import software.amazon.awssdk.services.iot.model.ConflictException;
import software.amazon.awssdk.services.iot.model.GetCommandExecutionResponse;
import software.amazon.awssdk.services.iot.model.GetCommandResponse;
import software.amazon.awssdk.services.iot.model.IotException;
import software.amazon.awssdk.services.iot.model.ListCommandExecutionsResponse;
import software.amazon.awssdk.services.iot.model.ResourceNotFoundException;
import software.amazon.awssdk.services.iot.model.SortOrder;
import software.amazon.awssdk.services.iot.model.TimeFilter;
import software.amazon.awssdk.services.iot.model.ValidationException;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.presignedQuery;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IoT commands, driven by the AWS SDK. StartCommandExecution belongs to the Jobs Data Plane and is
 * sent signed as {@code iot-jobs-data}. Each test uses its own account.
 */
@QuarkusTest
class IotCommandIntegrationTest {

    private static final Consumer<TimeFilter.Builder> SINCE = filter -> filter.after("2026-01-01T00:00");

    @Test
    void aCommandIsCreatedListedDeprecatedAndDeleted() {
        try (IotClient iot = client("111100000501")) {
            String arn = iot.createCommand(r -> r.commandId("restart").displayName("Restart")
                    .payload(p -> p.content(SdkBytes.fromUtf8String("{\"restart\":true}"))
                            .contentType("application/json"))).commandArn();
            assertEquals("arn:aws:iot:us-east-1:111100000501:command/restart", arn);
            assertThrows(ConflictException.class, () -> iot.createCommand(r -> r.commandId("restart")
                    .payloadTemplate("{}")));
            assertThrows(ValidationException.class, () -> iot.createCommand(r -> r.commandId("empty")));

            GetCommandResponse command = iot.getCommand(r -> r.commandId("restart"));
            assertEquals("{\"restart\":true}", command.payload().content().asUtf8String());
            assertEquals("AWS-IoT", command.namespaceAsString());
            assertEquals(List.of("restart"), iot.listCommands(r -> { }).commands().stream()
                    .map(CommandSummary::commandId).toList());

            assertTrue(iot.updateCommand(r -> r.commandId("restart").description("reboots").deprecated(true))
                    .deprecated());
            assertEquals(202, iot.deleteCommand(r -> r.commandId("restart")).statusCode());
            assertTrue(iot.getCommand(r -> r.commandId("restart")).pendingDeletion());
            assertEquals(List.of(), iot.listCommands(r -> { }).commands());
        }
    }

    @Test
    void executionsAreStartedOnAThingAndRead() {
        String account = "111100000502";
        try (IotClient iot = client(account)) {
            String thingArn = iot.createThing(r -> r.thingName("gateway")).thingArn();
            String commandArn = iot.createCommand(r -> r.commandId("collect").payloadTemplate("{}")
                    .mandatoryParameters(p -> p.name("lines").type(CommandParameterType.INTEGER))).commandArn();
            assertEquals(List.of(), iot.listCommandExecutions(r -> r.startedTimeFilter(SINCE)
                    .targetArn(thingArn)).commandExecutions());

            start(account, commandArn, thingArn, "").then().statusCode(400)
                    .body(containsString("lines"));
            String first = start(account, commandArn, thingArn, ", \"parameters\": {\"lines\": {\"I\": 10}},"
                    + " \"executionTimeoutSeconds\": 3600").then().statusCode(200).extract().path("executionId");
            String second = start(account, commandArn, thingArn, ", \"parameters\": {\"lines\": {\"I\": 20}},"
                    + " \"executionTimeoutSeconds\": 3600").then().statusCode(200).extract().path("executionId");

            GetCommandExecutionResponse execution = iot.getCommandExecution(r -> r.executionId(first)
                    .targetArn(thingArn));
            assertEquals(CommandExecutionStatus.CREATED, execution.status());
            assertEquals(commandArn, execution.commandArn());
            assertEquals(10, execution.parameters().get("lines").i());

            ListCommandExecutionsResponse newest = iot.listCommandExecutions(r -> r.startedTimeFilter(SINCE)
                    .commandArn(commandArn)
                    .maxResults(1));
            assertEquals(List.of(second), ids(newest));
            assertEquals(List.of(first), ids(iot.listCommandExecutions(r -> r.startedTimeFilter(SINCE)
                    .commandArn(commandArn)
                    .maxResults(1).nextToken(newest.nextToken()))));
            assertEquals(List.of(first, second), ids(iot.listCommandExecutions(r -> r.startedTimeFilter(SINCE)
                    .targetArn(thingArn)
                    .sortOrder(SortOrder.ASCENDING))));
            assertThrows(ValidationException.class, () -> iot.listCommandExecutions(r -> r.targetArn(thingArn)
                    .commandArn(commandArn)));
            assertThrows(ValidationException.class, () -> iot.deleteCommandExecution(r -> r.executionId(first)
                    .targetArn(thingArn)));

            iot.updateCommand(r -> r.commandId("collect").deprecated(true));
            start(account, commandArn, thingArn, "").then().statusCode(400)
                    .body(containsString("deprecated"));
        }
    }

    @Test
    void refusalsAndSoftDeletionAnswerAsAwsDoes() {
        String account = "111100000505";
        try (IotClient iot = client(account)) {
            assertEquals("Command absent cannot be found.",
                    message(ResourceNotFoundException.class, () -> iot.getCommand(r -> r.commandId("absent"))));
            String thingArn = iot.createThing(r -> r.thingName("worded")).thingArn();
            String commandArn = iot.createCommand(r -> r.commandId("worded").payloadTemplate("{}")).commandArn();
            String executionId = start(account, commandArn, thingArn, ", \"executionTimeoutSeconds\": 600")
                    .then().statusCode(200).extract().path("executionId");

            assertEquals("Failed to delete command execution as it hasn't become terminal.",
                    message(ValidationException.class, () -> iot.deleteCommandExecution(r -> r
                            .executionId(executionId).targetArn(thingArn))));
            assertEquals("Command execution gone cannot be found.", message(ResourceNotFoundException.class,
                    () -> iot.getCommandExecution(r -> r.executionId("gone").targetArn(thingArn))));
            assertEquals("Both 'targetArn' and 'commandArn' parameter values were provided. "
                            + "Only one valid parameter value is accepted.",
                    message(ValidationException.class, () -> iot.listCommandExecutions(r -> r.targetArn(thingArn)
                            .commandArn(commandArn))));
            assertEquals("Both 'startedTimeFilter' and 'completedTimeFilter' parameter values were provided. "
                            + "Only one valid parameter value is accepted.",
                    message(ValidationException.class, () -> iot.listCommandExecutions(r -> r.targetArn(thingArn)
                            .startedTimeFilter(f -> f.after("2026-01-01T00:00"))
                            .completedTimeFilter(f -> f.after("2026-01-01T00:00")))));

            assertEquals("Next token is invalid.", message(ValidationException.class,
                    () -> iot.listCommandExecutions(r -> r.startedTimeFilter(SINCE)
                            .targetArn(thingArn).nextToken("forged"))));

            iot.deleteCommand(r -> r.commandId("worded"));
            GetCommandResponse pending = iot.getCommand(r -> r.commandId("worded"));
            assertTrue(pending.deprecated());
            assertTrue(pending.pendingDeletion());
            assertEquals("Failed to update command worded as it's pending deletion.",
                    message(ConflictException.class,
                            () -> iot.updateCommand(r -> r.commandId("worded").description("late"))));
        }
    }

    @Test
    void startsAndListingsAreRefusedInTheWordsAwsUses() {
        String account = "111100000508";
        try (IotClient iot = client(account)) {
            String thingArn = iot.createThing(r -> r.thingName("refused")).thingArn();
            String commandArn = iot.createCommand(r -> r.commandId("fixed")
                    .payload(p -> p.content(SdkBytes.fromUtf8String("{}")))).commandArn();
            String absentArn = commandArn.replace("/fixed", "/absent");

            start(account, absentArn, thingArn, "").then().statusCode(400)
                    .body("message", equalTo("The command absent was not found."));
            start(account, commandArn, thingArn, ", \"parameters\": {\"lines\": {\"I\": 1}}")
                    .then().statusCode(400)
                    .body("message", equalTo("The parameters option is unsupported for commands with static payloads."));
            start(account, commandArn, "not-an-arn", "").then().statusCode(400)
                    .body("message", equalTo("Invalid target arn not-an-arn not supported as a target"));
            iot.updateCommand(r -> r.commandId("fixed").deprecated(true));
            start(account, commandArn, thingArn, "").then().statusCode(400)
                    .body("message", equalTo("The command fixed has been deprecated."));

            assertEquals("No 'startedTimeFilter' or 'completedTimeFilter' parameter value was provided. "
                            + "At least one valid parameter is expected.",
                    message(ValidationException.class, () -> iot.listCommandExecutions(r -> r.targetArn(thingArn))));
            assertEquals("Command absent cannot be found.", message(ResourceNotFoundException.class,
                    () -> iot.listCommandExecutions(r -> r.commandArn(absentArn).startedTimeFilter(SINCE))));
        }
    }

    @Test
    void aTimedOutExecutionSaysNoDeviceAnsweredAndHasNoCompletionTime() {
        String account = "111100000509";
        try (IotClient iot = client(account)) {
            String thingArn = iot.createThing(r -> r.thingName("silent")).thingArn();
            String commandArn = iot.createCommand(r -> r.commandId("silent").payloadTemplate("{}")).commandArn();
            String executionId = start(account, commandArn, thingArn, ", \"executionTimeoutSeconds\": 1")
                    .then().statusCode(200).extract().path("executionId");

            GetCommandExecutionResponse execution = await().atMost(Duration.ofSeconds(10))
                    .until(() -> iot.getCommandExecution(r -> r.executionId(executionId).targetArn(thingArn)),
                            response -> response.status() == CommandExecutionStatus.TIMED_OUT);
            assertEquals("$NO_RESPONSE_FROM_DEVICE", execution.statusReason().reasonCode());
            assertNull(execution.completedAt());
        }
    }

    @Test
    void anUnregisteredThingIsAcceptedAndAChangedTokenReuseIsRefused() {
        String account = "111100000510";
        try (IotClient iot = client(account)) {
            String ghostArn = "arn:aws:iot:us-east-1:" + account + ":thing/ghost";
            String commandArn = iot.createCommand(r -> r.commandId("ghost").payloadTemplate("{}")).commandArn();
            String body = ", \"clientToken\": \"once\", \"executionTimeoutSeconds\": ";

            String executionId = start(account, commandArn, ghostArn, body + "600")
                    .then().statusCode(200).extract().path("executionId");

            assertEquals(ghostArn, iot.getCommandExecution(r -> r.executionId(executionId).targetArn(ghostArn))
                    .targetArn());
            start(account, commandArn, ghostArn, body + "601").then().statusCode(409)
                    .header("x-amzn-ErrorType", equalTo("ConflictException"))
                    .body("message", equalTo("Client token was previously used and hasn't been expired yet."));
            assertThrows(ResourceNotFoundException.class,
                    () -> iot.describeThing(r -> r.thingName("ghost")));
        }
    }

    @Test
    void anEmptyMandatoryParameterListIsRefused() {
        given().header("Authorization", auth("111100000506", "iot")).contentType("application/json")
                .body("{\"payloadTemplate\": \"{}\", \"mandatoryParameters\": []}")
        .when().put("/commands/empty-list")
        .then().statusCode(400).body(containsString("1 validation error detected: Value '[]' at "
                + "'mandatoryParameters' failed to satisfy constraint: Member must have length greater than "
                + "or equal to 1"));
    }

    @Test
    void aQuerySignedStartIsAStart() {
        String account = "111100000507";
        try (IotClient iot = client(account)) {
            String thingArn = iot.createThing(r -> r.thingName("presigned")).thingArn();
            String commandArn = iot.createCommand(r -> r.commandId("presigned").payloadTemplate("{}")).commandArn();

            // The query is already encoded.
            given().urlEncodingEnabled(false).contentType("application/json")
                    .body("{\"commandArn\": \"" + commandArn + "\", \"targetArn\": \"" + thingArn + "\"}")
            .when().post("/command-executions?" + presignedQuery(account, "iot-jobs-data"))
            .then().statusCode(200).body("executionId", notNullValue());
        }
    }

    @Test
    void aQuerySignedStartUsesTheSignedRegion() {
        String account = "111100000511";
        try (IotClient iot = AwsTestClients.create(IotClient.builder(), account, Region.EU_WEST_1,
                Apache5HttpClient.builder())) {
            String thingArn = iot.createThing(r -> r.thingName("elsewhere")).thingArn();
            String commandArn = iot.createCommand(r -> r.commandId("elsewhere").payloadTemplate("{}")).commandArn();

            given().urlEncodingEnabled(false).contentType("application/json")
                    .body("{\"commandArn\": \"" + commandArn + "\", \"targetArn\": \"" + thingArn + "\"}")
            .when().post("/command-executions?" + presignedQuery(account, "iot-jobs-data", "eu-west-1"))
            .then().statusCode(200).body("executionId", notNullValue());
        }
    }

    private static <T extends IotException> String message(Class<T> type, Executable call) {
        return assertThrows(type, call).awsErrorDetails().errorMessage();
    }

    @Test
    void aPageSizeThatIsNotANumberIsAValidationError() {
        given().header("Authorization", auth("111100000504", "iot"))
        .when().get("/commands?maxResults=abc")
        .then().statusCode(400).header("x-amzn-ErrorType", equalTo("ValidationException"));
    }

    @Test
    void s3BucketsNamedLikeTheCommandPathsAreNotShadowed() {
        String s3 = auth("111100000503", "s3");
        for (String bucket : List.of("commands", "command-executions")) {
            given().header("Authorization", s3).when().put("/" + bucket).then().statusCode(200);
            try {
                given().header("Authorization", s3)
                .when().get("/" + bucket)
                .then().statusCode(200).body(containsString("<Name>" + bucket + "</Name>"));
            } finally {
                given().header("Authorization", s3).when().delete("/" + bucket).then().statusCode(204);
            }
        }
    }

    private static Response start(String account, String commandArn, String targetArn,
                                                          String extra) {
        return given()
                .header("Authorization", auth(account, "iot-jobs-data"))
                .contentType("application/json")
                .body("{\"commandArn\": \"" + commandArn + "\", \"targetArn\": \"" + targetArn + "\"" + extra + "}")
                .post("/command-executions");
    }

    private static List<String> ids(ListCommandExecutionsResponse response) {
        return response.commandExecutions().stream().map(CommandExecutionSummary::executionId).toList();
    }

    private static IotClient client(String account) {
        return AwsTestClients.create(IotClient.builder(), account, Region.US_EAST_1, Apache5HttpClient.builder());
    }
}
