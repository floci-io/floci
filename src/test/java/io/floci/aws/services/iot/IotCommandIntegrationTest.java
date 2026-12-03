package io.floci.aws.services.iot;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iot.model.CommandExecutionStatus;
import software.amazon.awssdk.services.iot.model.CommandExecutionSummary;
import software.amazon.awssdk.services.iot.model.CommandParameterType;
import software.amazon.awssdk.services.iot.model.CommandSummary;
import software.amazon.awssdk.services.iot.model.ConflictException;
import software.amazon.awssdk.services.iot.model.GetCommandExecutionResponse;
import software.amazon.awssdk.services.iot.model.GetCommandResponse;
import software.amazon.awssdk.services.iot.model.ListCommandExecutionsResponse;
import software.amazon.awssdk.services.iot.model.SortOrder;
import software.amazon.awssdk.services.iot.model.ValidationException;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IoT commands, driven by the AWS SDK. StartCommandExecution belongs to the Jobs Data Plane and is
 * sent signed as {@code iot-jobs-data}. Each test uses its own account.
 */
@QuarkusTest
class IotCommandIntegrationTest {

    @TestHTTPResource
    URI endpoint;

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
            assertEquals(List.of(), iot.listCommandExecutions(r -> r.targetArn(thingArn)).commandExecutions());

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

            ListCommandExecutionsResponse newest = iot.listCommandExecutions(r -> r.commandArn(commandArn)
                    .maxResults(1));
            assertEquals(List.of(second), ids(newest));
            assertEquals(List.of(first), ids(iot.listCommandExecutions(r -> r.commandArn(commandArn)
                    .maxResults(1).nextToken(newest.nextToken()))));
            assertEquals(List.of(first, second), ids(iot.listCommandExecutions(r -> r.targetArn(thingArn)
                    .sortOrder(SortOrder.ASCENDING))));
            assertThrows(ValidationException.class, () -> iot.listCommandExecutions(r -> r.targetArn(thingArn)
                    .commandArn(commandArn)));
            assertThrows(ConflictException.class, () -> iot.deleteCommandExecution(r -> r.executionId(first)
                    .targetArn(thingArn)));

            iot.updateCommand(r -> r.commandId("collect").deprecated(true));
            start(account, commandArn, thingArn, "").then().statusCode(400)
                    .body(containsString("deprecated"));
        }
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

    private IotClient client(String account) {
        return IotClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .build();
    }
}
