package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.TargetNotConnectedException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Under IAM enforcement {@code SendCommand} is checked on the instances its {@code InstanceIds} name as well as on its
 * document, so a policy that names one instance, or a tag of it, decides for that instance.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SsmSendCommandInstanceIamIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DOCUMENT = "arn:aws:ssm:us-east-1:000000000000:document/";
    private static final String INSTANCE = "arn:aws:ec2:us-east-1:000000000000:instance/";
    private static final String CONTENT = """
            {"schemaVersion":"2.2","mainSteps":[{"action":"aws:runShellScript","name":"check",
             "inputs":{"runCommand":["true"]}}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Test
    void aDocumentAndInstanceGrantCanSendTheCommand() throws Exception {
        Fixture fixture = fixture();
        try (SignedIamUsers.User user = user(List.of(
                grant("Allow", DOCUMENT + fixture.name()), grant("Allow", INSTANCE + fixture.instance())));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertNotNull(assertDoesNotThrow(() -> send(fixture, actor, fixture.instance())));
        }
    }

    @Test
    void aDocumentOnlyGrantDoesNotAuthorizeTheInstance() throws Exception {
        Fixture fixture = fixture();
        try (SignedIamUsers.User user = user(List.of(grant("Allow", DOCUMENT + fixture.name())));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> send(fixture, actor, fixture.instance()));
        }
    }

    @Test
    void anExplicitInstanceDenyPreventsTheCommand() throws Exception {
        Fixture fixture = fixture();
        try (SignedIamUsers.User user = user(List.of(
                grant("Allow", "*"), grant("Deny", INSTANCE + fixture.instance())));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            // The refusal in AWS's words names the instance.
            assertEquals("User: arn:aws:iam::000000000000:user/" + user.name() + " is not authorized to perform:"
                    + " ssm:SendCommand on resource: " + INSTANCE + fixture.instance()
                    + " with an explicit deny in an identity-based policy",
                    denied(() -> send(fixture, actor, fixture.instance())));
            assertEquals(List.of(), fixture.admin().listCommands(request -> request.instanceId(fixture.instance()))
                    .commands());
        }
    }

    @Test
    void aGrantForOneInstanceDoesNotAuthorizeAnother() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        try (SignedIamUsers.User user = user(List.of(
                grant("Allow", DOCUMENT + fixture.name()), grant("Allow", INSTANCE + fixture.instance())));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> send(fixture, actor, other.instance()));
            denied(() -> send(fixture, actor, fixture.instance(), other.instance()));
        }
    }

    @Test
    void aManagedNodeIsCheckedUnderItsOwnArn() throws Exception {
        Fixture fixture = fixture();
        String node = "mi-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        register(node);
        try (SignedIamUsers.User user = user(List.of(grant("Allow", DOCUMENT + fixture.name()),
                grant("Allow", "arn:aws:ssm:us-east-1:000000000000:managed-instance/" + node)));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertNotNull(assertDoesNotThrow(() -> send(fixture, actor, node)));
        }
        try (SignedIamUsers.User user = user(List.of(grant("Allow", DOCUMENT + "*"), grant("Allow", INSTANCE + "*")));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> send(fixture, actor, node));
        }
    }

    /** The policy of AWS's Run Command guide that restricts commands to the nodes of a tag. */
    @Test
    void aGrantOnATagReachesOnlyTheInstancesThatHoldIt() throws Exception {
        Fixture fixture = fixture();
        Fixture other = fixture();
        List<Map<String, Object>> policy = List.of(
                Map.of("Effect", "Allow", "Action", List.of("ssm:SendCommand", "ssm:StartSession"),
                        "Resource", "arn:aws:ssm:*:*:document/*"),
                Map.of("Effect", "Allow", "Action", List.of("ssm:SendCommand", "ssm:StartSession"),
                        "Resource", "arn:aws:ec2:*:*:instance/*",
                        "Condition", Map.of("StringLike", Map.of("ssm:resourceTag/Finance", List.of(fixture.name())))));
        try (SignedIamUsers.User user = user(policy);
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertNotNull(assertDoesNotThrow(() -> send(fixture, actor, fixture.instance())));
            denied(() -> send(fixture, actor, other.instance()));
            denied(() -> send(fixture, actor, fixture.instance(), other.instance()));
            // No agent is connected, so a session that is authorized is refused for that alone.
            assertThrows(TargetNotConnectedException.class,
                    () -> actor.startSession(request -> request.target(fixture.instance())));
            denied(() -> actor.startSession(request -> request.target(other.instance())));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-an-instance-id", "i-not-an-instance-id"})
    void anIdThatNamesNoNodeIsRefusedAsAwsRefusesIt(String id) throws Exception {
        Fixture fixture = fixture();
        register(id);
        try (SignedIamUsers.User user = user(List.of(grant("Allow", "*"), grant("Deny", INSTANCE + "*")));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            assertAwsError("ValidationException", 400,
                    "1 validation error detected: Value '[" + id + "]' at 'instanceIds' failed to satisfy"
                    + " constraint: Member must satisfy constraint: [Member must have length less than or equal to 20,"
                    + " Member must have length greater than or equal to 10, Member must satisfy regular expression"
                    + " pattern: (^i-(\\w{8}|\\w{17})$)|(^mi-\\w{17}$), Member must not be null]",
                    () -> send(fixture, actor, id));
            assertEquals(List.of(), fixture.admin().listCommands().commands().stream()
                    .filter(command -> command.instanceIds().contains(id)).toList());
        }
    }

    private Fixture fixture() throws Exception {
        String name = "send-command-iam-" + UUID.randomUUID();
        SsmClient admin = client("test", "test");
        cleanup.register(admin::close);
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1, endpoint);
        cleanup.register(ec2::close);
        String instance = ec2.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                .instanceType("t3.micro").minCount(1).maxCount(1)
                .tagSpecifications(spec -> spec.resourceType("instance")
                        .tags(tag -> tag.key("Finance").value(name)))).instances().getFirst().instanceId();
        cleanup.register(() -> ec2.terminateInstances(request -> request.instanceIds(instance)));
        register(instance);
        admin.createDocument(request -> request.name(name).documentType("Command").content(CONTENT));
        cleanup.register(() -> admin.deleteDocument(request -> request.name(name)));
        return new Fixture(admin, name, instance);
    }

    /** Registers {@code instanceId} as a managed node, as its agent's UpdateInstanceInformation does. */
    private void register(String instanceId) throws Exception {
        byte[] body = MAPPER.writeValueAsString(Map.of(
                "InstanceId", instanceId, "AgentName", "amazon-ssm-agent",
                "AgentVersion", "3.3.5700.0", "PlatformType", "Linux")).getBytes(StandardCharsets.UTF_8);
        given().filter(AwsRequestSigner.signedAs("test", "test", "ssm").signingContentType())
                .header("X-Amz-Target", "AmazonSSM.UpdateInstanceInformation")
                .contentType("application/x-amz-json-1.1").body(body).post(endpoint).then().statusCode(200);
    }

    private String send(Fixture fixture, SsmClient actor, String... instances) {
        String command = actor.sendCommand(request -> request.documentName(fixture.name()).instanceIds(instances)
                .comment(fixture.name())).command().commandId();
        cleanup.register(() -> fixture.admin().cancelCommand(value -> value.commandId(command)));
        return command;
    }

    private SignedIamUsers.User user(List<Map<String, Object>> statements) throws Exception {
        return SignedIamUsers.createUser(endpoint, "send-command-iam-", "command",
                MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", statements)));
    }

    private static Map<String, Object> grant(String effect, String resource) {
        return Map.of("Effect", effect, "Action", "ssm:SendCommand", "Resource", resource);
    }

    /** The message of the refusal. */
    private static String denied(Executable operation) {
        return assertAwsError("AccessDeniedException", 400, operation).awsErrorDetails().errorMessage();
    }

    private SsmClient client(String access, String secret) {
        return AwsTestClients.create(SsmClient.builder(), access, secret, Region.US_EAST_1, endpoint);
    }

    private record Fixture(SsmClient admin, String name, String instance) {
    }
}
