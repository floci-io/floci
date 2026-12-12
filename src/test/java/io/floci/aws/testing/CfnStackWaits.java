package io.floci.aws.testing;

import io.restassured.path.xml.XmlPath;
import io.restassured.path.xml.element.Node;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.awaitility.core.ConditionTimeoutException;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.DeleteStackRequest;
import software.amazon.awssdk.services.cloudformation.model.DescribeStackEventsRequest;
import software.amazon.awssdk.services.cloudformation.model.DescribeStacksRequest;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * DeleteStack answers before the stack is gone. The deletion runs on an executor, so a test
 * that looks at the stack's resources right after the answer races it.
 */
public final class CfnStackWaits {

    private CfnStackWaits() {
    }

    /** What DescribeStacks reported: the status and, when present, the StackStatusReason. */
    public record StackState(String status, String reason) {
    }

    private static final Set<String> TERMINAL = Set.of(
            "CREATE_COMPLETE", "CREATE_FAILED", "ROLLBACK_COMPLETE", "ROLLBACK_FAILED",
            "UPDATE_COMPLETE", "UPDATE_FAILED", "UPDATE_ROLLBACK_COMPLETE", "UPDATE_ROLLBACK_FAILED",
            "DELETE_COMPLETE", "DELETE_FAILED");

    private static final Set<String> OPERATION_STARTS = Set.of("CREATE_IN_PROGRESS", "UPDATE_IN_PROGRESS");

    /**
     * Waits until DescribeStacks reports a terminal status for a create or update and returns
     * it, so the caller decides what counts as success. A DescribeStacks that is not 200 (the
     * stack does not exist) fails at once with the error body rather than polling the clock out;
     * ten seconds without a terminal status fails too.
     */
    public static StackState awaitTerminal(String stackName) {
        return awaitTerminal(stackName, null);
    }

    public static StackState awaitTerminal(String stackName, String authorization) {
        long deadline = System.currentTimeMillis() + 10_000;
        StackState last = new StackState(null, "");
        while (System.currentTimeMillis() < deadline) {
            RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stackName);
            if (authorization != null) {
                request.header("Authorization", authorization);
            }
            Response response = request.when().post("/");
            if (response.statusCode() != 200) {
                fail("DescribeStacks " + stackName + " answered " + response.statusCode() + ": " + response.asString());
            }
            XmlPath xml = response.xmlPath();
            String status = xml.getString("**.find { it.name() == 'StackStatus' }");
            String reason = xml.getString("**.find { it.name() == 'StackStatusReason' }");
            last = new StackState(status == null || status.isEmpty() ? null : status, reason == null ? "" : reason);
            if (last.status() != null && TERMINAL.contains(last.status())) {
                return last;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for stack " + stackName, e);
            }
        }
        fail("Stack " + stackName + " reached no terminal status within ten seconds, last: " + last);
        return last;
    }

    /**
     * Waits until DescribeStacks reports {@code expectedStatus} and returns that state. Any other
     * terminal status fails at once with its reason, as do a DescribeStacks that is not 200 and ten
     * seconds without the expected status.
     */
    public static StackState awaitStatus(String stackName, String expectedStatus) {
        return awaitStatus(stackName, expectedStatus, null);
    }

    public static StackState awaitStatus(String stackName, String expectedStatus, String authorization) {
        return awaitStatus(stackName, expectedStatus, authorization, Duration.ofSeconds(10));
    }

    /** Like {@link #awaitStatus(String, String)}, with a caller-supplied timeout. */
    public static StackState awaitStatusWithin(String stackName, String expectedStatus, Duration timeout) {
        return awaitStatus(stackName, expectedStatus, null, timeout);
    }

    private static StackState awaitStatus(String stackName, String expectedStatus, String authorization, Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        StackState last = new StackState(null, "");
        while (System.currentTimeMillis() < deadline) {
            RequestSpecification request = given()
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DescribeStacks")
                .formParam("StackName", stackName);
            if (authorization != null) {
                request.header("Authorization", authorization);
            }
            Response response = request.when().post("/");
            if (response.statusCode() != 200) {
                fail("DescribeStacks " + stackName + " answered " + response.statusCode() + ": " + response.asString());
            }
            XmlPath xml = response.xmlPath();
            String status = xml.getString("**.find { it.name() == 'StackStatus' }");
            String reason = xml.getString("**.find { it.name() == 'StackStatusReason' }");
            last = new StackState(status == null || status.isEmpty() ? null : status, reason == null ? "" : reason);
            if (hasExpectedStatus(stackName, expectedStatus, last)) {
                return last;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for stack " + stackName, e);
            }
        }
        fail("Stack " + stackName + " did not reach " + expectedStatus + " within " + timeout + ", last: " + last);
        return last;
    }

    /** SDK counterpart of {@link #awaitStatus(String, String)}, retaining the complete stack response. */
    public static Stack awaitStatus(CloudFormationClient client, String stackName, String expectedStatus) {
        DescribeStacksRequest request = DescribeStacksRequest.builder().stackName(stackName).build();
        return await("Stack " + stackName + " to reach " + expectedStatus)
                .atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50))
                .until(() -> describeStack(client, request),
                        stack -> hasExpectedStatus(stackName, expectedStatus, stateOf(stack)));
    }

    private static StackState stateOf(Stack stack) {
        return new StackState(stack.stackStatusAsString(),
                stack.stackStatusReason() == null ? "" : stack.stackStatusReason());
    }

    /** Creates {@code stackName} from {@code template} through the SDK and waits for {@code expectedStatus}. */
    public static Stack createStack(CloudFormationClient client, String stackName, String template,
                                    String expectedStatus) {
        client.createStack(request -> request.stackName(stackName).templateBody(template));
        return awaitStatus(client, stackName, expectedStatus);
    }

    /** Updates {@code stackName} to {@code template} through the SDK and waits for {@code expectedStatus}. */
    public static Stack updateStack(CloudFormationClient client, String stackName, String template,
                                    String expectedStatus) {
        client.updateStack(request -> request.stackName(stackName).templateBody(template));
        return awaitStatus(client, stackName, expectedStatus);
    }

    /** Waits for prior work, deletes through the SDK, and follows the retained stack id until deletion completes. */
    public static void deleteStack(CloudFormationClient client, String stackName) {
        DescribeStacksRequest request = DescribeStacksRequest.builder().stackName(stackName).build();
        Stack stack = await("Stack " + stackName + " to finish before cleanup")
                .atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50))
                .until(() -> describeStack(client, request),
                        current -> TERMINAL.contains(current.stackStatusAsString()));
        if ("DELETE_COMPLETE".equals(stack.stackStatusAsString())) {
            return;
        }
        String stackId = stack.stackId();
        String token = UUID.randomUUID().toString();
        client.deleteStack(DeleteStackRequest.builder().stackName(stackId).clientRequestToken(token).build());
        awaitDeletion(client, stackId, stateOf(stack), token);
    }

    private static void awaitDeletion(CloudFormationClient client, String stackId, StackState before, String token) {
        DescribeStacksRequest request = DescribeStacksRequest.builder().stackName(stackId).build();
        AtomicReference<StackState> last = new AtomicReference<>(before);
        try {
            await("Stack " + stackId + " to reach DELETE_COMPLETE")
                    .atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50))
                    .until(() -> {
                        StackState current = stateOf(describeStack(client, request));
                        StackState previous = last.getAndSet(current);
                        if (before.equals(previous) && before.equals(current)) {
                            // A retry can finish before the first poll and repeat the previous failure exactly.
                            if ("DELETE_FAILED".equals(current.status())) {
                                checkRetryEvents(client, stackId, token);
                            }
                            return false;
                        }
                        return hasExpectedStatus(stackId, "DELETE_COMPLETE", current);
                    });
        } catch (ConditionTimeoutException timeout) {
            throw new AssertionError("Stack " + stackId + " did not reach DELETE_COMPLETE, last: " + last.get(), timeout);
        }
    }

    private static void checkRetryEvents(CloudFormationClient client, String stackId, String token) {
        DescribeStackEventsRequest request = DescribeStackEventsRequest.builder().stackName(stackId).build();
        for (StackEvent event : client.describeStackEventsPaginator(request).stackEvents()) {
            if (token.equals(event.clientRequestToken()) && stackId.equals(event.physicalResourceId())
                    && "AWS::CloudFormation::Stack".equals(event.resourceType())) {
                // Events are newest first. Only the retry's most recent stack event can establish its outcome.
                hasExpectedStatus(stackId, "DELETE_COMPLETE",
                        new StackState(event.resourceStatusAsString(), event.resourceStatusReason()));
                return;
            }
        }
    }

    private static Stack describeStack(CloudFormationClient client, DescribeStacksRequest request) {
        List<Stack> stacks = client.describeStacks(request).stacks();
        if (stacks.isEmpty()) {
            fail("DescribeStacks " + request.stackName() + " returned no stacks");
        }
        return stacks.getFirst();
    }

    /**
     * A resource to append to a template's {@code Resources}, after the one named {@code logicalId}:
     * an instance that names a launch template that does not exist, so it fails once that resource
     * is done, and an update that changed it rolls back.
     */
    public static String failingResourceAfter(String logicalId) {
        return """
                ,
                  "Later": {"Type": "AWS::EC2::Instance", "DependsOn": "%s", "Properties": {"LaunchTemplate": {
                    "LaunchTemplateId": "lt-0123456789abcdef0", "Version": "1"}}}""".formatted(logicalId);
    }

    /** The value of {@code stack}'s output {@code key}; fails when the stack has no such output. */
    public static String output(Stack stack, String key) {
        return stack.outputs().stream().filter(output -> key.equals(output.outputKey())).findFirst()
                .orElseThrow(() -> new AssertionError(
                        "Stack " + stack.stackName() + " has no output " + key + ": " + stack.outputs()))
                .outputValue();
    }

    private static boolean hasExpectedStatus(String stackName, String expectedStatus, StackState state) {
        if (expectedStatus.equals(state.status())) {
            return true;
        }
        if (state.status() != null && TERMINAL.contains(state.status())) {
            fail("Stack " + stackName + " reached " + state.status() + " instead of " + expectedStatus
                    + ": " + state.reason());
        }
        return false;
    }

    /**
     * The reason on the first resource event that failed a create or update in the stack's latest
     * operation, the one its last stack-level CREATE_IN_PROGRESS or UPDATE_IN_PROGRESS began. The
     * stack's own reason only names the failed resource, as on AWS, so the failure's message is read
     * here. Fails when DescribeStackEvents is not 200 or no resource failed in that operation.
     */
    public static String failedResourceReason(String stackName) {
        return failedResourceReason(stackName, null);
    }

    public static String failedResourceReason(String stackName, String authorization) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        Response response = request.when().post("/");
        if (response.statusCode() != 200) {
            fail("DescribeStackEvents " + stackName + " answered " + response.statusCode() + ": " + response.asString());
        }
        List<Node> newestFirst = response.xmlPath().getList("**.findAll { it.name() == 'member' }", Node.class);
        String reason = null;
        for (Node event : newestFirst) {
            String status = text(event, "ResourceStatus");
            if (text(event, "StackName").equals(text(event, "LogicalResourceId"))
                    && text(event, "StackId").equals(text(event, "PhysicalResourceId"))) {
                if (OPERATION_STARTS.contains(status)) {
                    break;
                }
            } else if ("CREATE_FAILED".equals(status) || "UPDATE_FAILED".equals(status)) {
                reason = text(event, "ResourceStatusReason");
            }
        }
        if (reason == null) {
            fail("Stack " + stackName + " has no failed resource event in its latest operation: " + response.asString());
        }
        return reason;
    }

    private static String text(Node event, String name) {
        Node child = event.getNode(name);
        return child == null ? "" : child.value();
    }

    /**
     * Deletes the stack by name, waits for the name to disappear, and checks the retained stack by ID.
     * A {@code null} authorization sends all requests unsigned.
     */
    public static void deleteStackAndVerifyStatus(String stackName, String stackId, String authorization) {
        deleteStack(stackName, authorization);
        XmlPath retained = CfnRequests.describe(stackId, authorization);
        assertThat(retained.getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member.StackStatus"),
                equalTo("DELETE_COMPLETE"));
    }

    public static void deleteStack(String stackName) {
        deleteStack(stackName, null);
    }

    public static void deleteStack(String stackName, String authorization) {
        deleteStack(stackName, authorization, Duration.ofSeconds(10));
    }

    /** Deletes in the caller's account and waits up to the specified duration for the stack name to disappear. */
    public static void deleteStack(String stackName, String authorization, Duration deadline) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStack")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        request.when().post("/").then().statusCode(200);
        awaitStackDeleted(stackName, authorization, deadline);
    }

    /**
     * Sends ContinueUpdateRollback and checks it was accepted; the caller waits for the outcome.
     * {@code authorization} may be null, and each of {@code resourcesToSkip} is sent as a
     * ResourcesToSkip member.
     */
    public static void continueUpdateRollback(String stackName, String authorization, String... resourcesToSkip) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ContinueUpdateRollback")
            .formParam("StackName", stackName);
        if (authorization != null) {
            request.header("Authorization", authorization);
        }
        for (int i = 0; i < resourcesToSkip.length; i++) {
            request.formParam("ResourcesToSkip.member." + (i + 1), resourcesToSkip[i]);
        }
        request.when().post("/").then().statusCode(200);
    }

    /**
     * Waits until DescribeStacks reports ValidationError for this missing stack. Fails on
     * other errors, DELETE_FAILED or after ten seconds.
     */
    public static void awaitStackDeleted(String stackName) {
        awaitStackDeleted(stackName, null);
    }

    public static void awaitStackDeleted(String stackName, String authorization) {
        awaitStackDeleted(stackName, authorization, Duration.ofSeconds(10));
    }

    static void awaitStackDeleted(String stackName, String authorization, Duration deadline) {
        AtomicReference<String> lastResponse = new AtomicReference<>("No completed DescribeStacks response");
        Response response;
        try {
            response = await("DescribeStacks to stop resolving " + stackName)
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(50)).atMost(deadline)
                    .until(() -> {
                        RequestSpecification request = given()
                                .contentType("application/x-www-form-urlencoded")
                                .formParam("Action", "DescribeStacks")
                                .formParam("StackName", stackName);
                        if (authorization != null) {
                            request.header("Authorization", authorization);
                        }
                        Response probe = request.when().post("/");
                        lastResponse.set(probe.asString());
                        assertThat(probe.asString(), not(containsString("<StackStatus>DELETE_FAILED</StackStatus>")));
                        return probe;
                    }, probe -> probe.statusCode() != 200);
        } catch (ConditionTimeoutException timeout) {
            throw new AssertionError("Stack " + stackName + " was not deleted: " + lastResponse.get(), timeout);
        }
        response.then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message",
                        equalTo("Stack with id " + stackName + " does not exist"));
    }
}
