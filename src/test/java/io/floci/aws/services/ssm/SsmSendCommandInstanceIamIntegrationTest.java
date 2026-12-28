package io.floci.aws.services.ssm;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.TargetNotConnectedException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

    @Inject
    Ec2Service ec2Service;

    @InjectMock
    DockerClient docker;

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

    /**
     * The request is checked on the instance's ARN in the request's Region, and the instance is in another one. A grant
     * for the checked ARN alone does not run the command there, and a Deny on the ARN of the instance is not passed by.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommandDoesNotRunInTheContainerOfAnInstanceOfAnotherRegion(boolean deniedThere) throws Exception {
        String instance = fixture().instance();
        runsIn("container-1", instance);
        SsmClient admin = client("test", "test", Region.US_WEST_2);
        cleanup.register(admin::close);
        List<Map<String, Object>> policy = deniedThere
                ? List.of(grant("Allow", "*"), grant("Deny", INSTANCE + instance))
                : List.of(grant("Allow", "arn:aws:ssm:us-west-2:*:document/AWS-RunShellScript"),
                        grant("Allow", "arn:aws:ec2:us-west-2:000000000000:instance/" + instance));
        try (SignedIamUsers.User user = user(policy);
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey(), Region.US_WEST_2);
             SsmClient local = client(user.accessKeyId(), user.secretAccessKey())) {
            denied(() -> shell(local, instance));
            String command = shell(actor, instance);
            cleanup.register(() -> admin.cancelCommand(request -> request.commandId(command)));

            // It waits for an agent in the Region of the request, and the instance's agent asks in its own.
            assertEquals("Pending", invocation(admin, command, instance).statusAsString());
            assertEquals(List.of(), messages("us-east-1", instance).getList("Messages"));
            assertEquals(1, messages("us-west-2", instance).getList("Messages").size());
            verify(docker, never()).execCreateCmd(any());
        }
    }

    @Test
    void aCommandRunsInTheContainerOfAnInstanceOfItsRegion() throws Exception {
        Fixture fixture = fixture();
        runsIn("container-1", fixture.instance());
        try (SignedIamUsers.User user = user(List.of(
                grant("Allow", "arn:aws:ssm:us-east-1:*:document/AWS-RunShellScript"),
                grant("Allow", INSTANCE + fixture.instance())));
             SsmClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
            String command = shell(actor, fixture.instance());
            await().untilAsserted(() -> assertEquals("reached container-1",
                    invocation(fixture.admin(), command, fixture.instance()).standardErrorContent()));
        }
    }

    /** Gives {@code instance}, one of us-east-1, the running container {@code container}. A command in it fails. */
    private void runsIn(String container, String instance) {
        ec2Service.findInstanceForAccount("000000000000", "us-east-1", instance).orElseThrow()
                .setDockerContainerId(container);
        when(docker.execCreateCmd(container)).thenThrow(new IllegalStateException("reached " + container));
    }

    private static String shell(SsmClient actor, String instance) {
        return actor.sendCommand(request -> request.documentName("AWS-RunShellScript").instanceIds(instance)
                .parameters(Map.of("commands", List.of("true")))).command().commandId();
    }

    private static GetCommandInvocationResponse invocation(SsmClient client, String command, String instance) {
        return client.getCommandInvocation(request -> request.commandId(command).instanceId(instance));
    }

    /** What the agent of {@code instance} is given when it asks in {@code region}. */
    private JsonPath messages(String region, String instance) throws Exception {
        return agentCall("ec2messages", region, "AmazonSSMMessageDeliveryService.GetMessages",
                Map.of("Destination", instance));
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
        agentCall("ssm", "us-east-1", "AmazonSSM.UpdateInstanceInformation", Map.of(
                "InstanceId", instanceId, "AgentName", "amazon-ssm-agent",
                "AgentVersion", "3.3.5700.0", "PlatformType", "Linux"));
    }

    private JsonPath agentCall(String service, String region, String target, Map<String, String> request)
            throws Exception {
        byte[] body = MAPPER.writeValueAsString(request).getBytes(StandardCharsets.UTF_8);
        return given().filter(AwsRequestSigner.signedAs("test", "test", service).inRegion(region).signingContentType())
                .header("X-Amz-Target", target).contentType("application/x-amz-json-1.1").body(body)
                .post(endpoint).then().statusCode(200).extract().jsonPath();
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
        return client(access, secret, Region.US_EAST_1);
    }

    private SsmClient client(String access, String secret, Region region) {
        return AwsTestClients.create(SsmClient.builder(), access, secret, region, endpoint);
    }

    private record Fixture(SsmClient admin, String name, String instance) {
    }
}
