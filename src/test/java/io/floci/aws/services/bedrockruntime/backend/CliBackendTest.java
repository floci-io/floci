package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EventStreamMessages;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.testing.ProcessAssertions.assertProcessGone;
import static io.floci.aws.testing.ProcessAssertions.awaitPid;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.lessThan;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Runs the cli backend against small {@code /bin/sh} scripts standing in for the configured command.
 */
@DisabledOnOs(OS.WINDOWS)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CliBackendTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String MODEL_ID = "test.model-v1";
    private static final String ANTHROPIC_MODEL_ID = "anthropic.claude-3-haiku-20240307-v1:0";
    private static final String PROFILE_ARN_PREFIX =
            "arn:aws:bedrock:us-east-1:123456789012:application-inference-profile/";
    private static final String CLAUDE_PROFILE_ARN = PROFILE_ARN_PREFIX + "claude1";
    /** A profile whose models are not all the same, to show the command gets them all, in order, repeats included. */
    private static final String MIXED_PROFILE_ARN = PROFILE_ARN_PREFIX + "mixed1";
    private static final String UNKNOWN_PROFILE_ARN = PROFILE_ARN_PREFIX + "missing";
    private static final String CLAUDE_MODEL = "anthropic.claude-sonnet-4-5-20250929-v1:0";
    private static final String GPT_OSS_MODEL = "openai.gpt-oss-120b-1:0";
    private static final String ANTHROPIC_BODY = """
            {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
             "messages": [{"role": "user", "content": "hi"}]}
            """;
    /** The deadline of a request a test times out by moving the clock past it, not by waiting. */
    private static final Duration DEADLINE = Duration.ofSeconds(30);
    /** Past the deadline plus the watchdog's grace period, so the watchdog stops the command too. */
    private static final Duration PAST_WATCHDOG = DEADLINE.plusSeconds(3);

    @TempDir
    Path dir;

    /** How far this test has moved the backends' clock past the wall clock. */
    private final AtomicLong clockOffset = new AtomicLong();

    @Test
    void converse_returnsTheCommandsTextAndUsage() throws IOException {
        CliBackend backend = backend("""
                cat > /dev/null
                echo '{"messageStart":{"role":"assistant"}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"text":"Hel"}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"text":"lo"}}}'
                echo '{"contentBlockStop":{"contentBlockIndex":0}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":12,"outputTokens":2,"totalTokens":14},"metrics":{"latencyMs":99999}}}'
                """);

        ObjectNode response = backend.converse(MODEL_ID, request());

        assertEquals("Hello", response.path("output").path("message").path("content").path(0).path("text").stringValue());
        assertEquals("end_turn", response.path("stopReason").stringValue());
        assertEquals(14, response.path("usage").path("totalTokens").intValue());
        assertThat(response.path("metrics").path("latencyMs").longValue(), lessThan(99999L));
    }

    @Test
    void converse_writesTheProtocolRequestToStdin() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n");

        backend.converse(MODEL_ID, request());

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals(1, stdin.path("protocolVersion").intValue());
        assertEquals("Converse", stdin.path("operation").stringValue());
        assertEquals(MODEL_ID, stdin.path("modelId").stringValue());
        assertFalse(stdin.path("requestId").stringValue().isBlank());
        assertEquals(request(), stdin.path("request"));
    }

    @Test
    void converse_sendsTheModelIdsOfAnApplicationInferenceProfileInOrder() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n");

        backend.converse(MIXED_PROFILE_ARN, request());

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals(MIXED_PROFILE_ARN, stdin.path("modelId").stringValue());
        assertEquals(List.of(CLAUDE_MODEL, GPT_OSS_MODEL, CLAUDE_MODEL), profileModelIds(stdin));
        assertEquals(1, stdin.path("protocolVersion").intValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        MODEL_ID,
        "us.anthropic.claude-sonnet-4-5-20250929-v1:0",
        "arn:aws:bedrock:us-east-1:123456789012:inference-profile/us.anthropic.claude-sonnet-4-5-20250929-v1:0",
        "arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-sonnet-4-5-20250929-v1:0",
    })
    void converse_leavesOutProfileModelIdsForAModelIdThatIsNoApplicationInferenceProfile(String modelId)
            throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n");

        backend.converse(modelId, request());

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals(modelId, stdin.path("modelId").stringValue());
        assertFalse(stdin.has(CliProtocol.PROFILE_MODEL_IDS));
    }

    @Test
    void converse_returnsInvalidModelIdentifierForAnUnknownProfileWithoutStartingTheCommand() throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(UNKNOWN_PROFILE_ARN, request()));

        assertInvalidModelIdentifier(error);
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void converse_fillsStopReasonAndUsageForAMinimalCommand() throws IOException {
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}'\n");

        ObjectNode response = backend.converse(MODEL_ID, request());

        assertEquals("hi", response.path("output").path("message").path("content").path(0).path("text").stringValue());
        assertEquals("end_turn", response.path("stopReason").stringValue());
        assertEquals(0, response.path("usage").path("inputTokens").intValue());
        assertEquals(0, response.path("usage").path("totalTokens").intValue());
    }

    @Test
    void converse_joinsToolInputFragmentsIntoAnObject() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockStart":{"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"t-1","name":"get_weather"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"{\\"city\\":"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"\\"Taipei\\"}"}}}}'
                echo '{"messageStop":{"stopReason":"tool_use"}}'
                """);

        ObjectNode response = backend.converse(MODEL_ID, request());

        JsonNode toolUse = response.path("output").path("message").path("content").path(0).path("toolUse");
        assertEquals("t-1", toolUse.path("toolUseId").stringValue());
        assertEquals("get_weather", toolUse.path("name").stringValue());
        assertEquals("Taipei", toolUse.path("input").path("city").stringValue());
        assertEquals("tool_use", response.path("stopReason").stringValue());
    }

    @Test
    void converse_rejectsToolInputThatIsNotAnObject() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockStart":{"start":{"toolUse":{"toolUseId":"t-1","name":"f"}}}}'
                echo '{"contentBlockDelta":{"delta":{"toolUse":{"input":"[1,2]"}}}}'
                echo '{"messageStop":{"stopReason":"tool_use"}}'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertEquals("ModelErrorException", error.getErrorCode());
    }

    @Test
    void converse_buildsReasoningContent() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"reasoningContent":{"text":"think"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"reasoningContent":{"signature":"sig"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":1,"delta":{"text":"answer"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """);

        ObjectNode response = backend.converse(MODEL_ID, request());

        JsonNode content = response.path("output").path("message").path("content");
        assertEquals("think", content.path(0).path("reasoningContent").path("reasoningText").path("text").stringValue());
        assertEquals("sig", content.path(0).path("reasoningContent").path("reasoningText").path("signature").stringValue());
        assertEquals("answer", content.path(1).path("text").stringValue());
    }

    @Test
    void converse_rejectsAnUnknownStopReason() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"done"}}'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("stopReason"));
    }

    @ParameterizedTest
    @CsvSource({
        "validation, ValidationException, 400",
        "accessDenied, AccessDeniedException, 403",
        "throttling, ThrottlingException, 429",
        "timeout, ModelTimeoutException, 408",
        "unavailable, ServiceUnavailableException, 503",
        "modelError, ModelErrorException, 424",
        "internal, InternalServerException, 500",
        "somethingElse, ModelErrorException, 424"
    })
    void converse_mapsAnErrorEventToTheMatchingHttpError(String kind, String errorCode, int status) throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"" + kind + "\",\"message\":\"boom\"}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(errorCode, error.getErrorCode());
        assertEquals(status, error.getHttpStatus());
        assertEquals("boom", error.getMessage());
        assertFalse(error instanceof CliThrottlingException, "an error without retryAfterSeconds has no retry headers");
    }

    @ParameterizedTest
    @CsvSource({"7, 7", "0, 0", "2147483647, 2147483647"})
    void converse_carriesRetryAfterSecondsOnAThrottlingError(String value, int seconds) throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"limit\","
                + "\"retryAfterSeconds\":" + value + "}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        CliThrottlingException throttled = assertInstanceOf(CliThrottlingException.class, error);
        assertEquals("ThrottlingException", throttled.getErrorCode());
        assertEquals(429, throttled.getHttpStatus());
        assertEquals("limit", throttled.getMessage());
        assertEquals(seconds, throttled.retryAfterSeconds());
    }

    @Test
    void converse_treatsANullRetryAfterSecondsAsAbsent() throws IOException {
        CliBackend backend = backend(
                "echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"limit\",\"retryAfterSeconds\":null}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(429, error.getHttpStatus());
        assertFalse(error instanceof CliThrottlingException, "a null retryAfterSeconds has no retry headers");
    }

    @Test
    void converse_ignoresRetryAfterSecondsOnAnErrorThatIsNotThrottling() throws IOException {
        CliBackend backend = backend(
                "echo '{\"error\":{\"kind\":\"unavailable\",\"message\":\"down\",\"retryAfterSeconds\":5}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(503, error.getHttpStatus());
        assertFalse(error instanceof CliThrottlingException, "only throttling carries retry headers");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1.5", "-1", "\"5\""})
    void converse_ignoresAMalformedRetryAfterSecondsOnAnErrorThatIsNotThrottling(String value) throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"unavailable\",\"message\":\"down\","
                + "\"retryAfterSeconds\":" + value + "}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals("ServiceUnavailableException", error.getErrorCode());
        assertEquals(503, error.getHttpStatus());
        assertEquals("down", error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"-1", "1.5", "\"5\"", "true", "2147483648", "{}"})
    void converse_rejectsARetryAfterSecondsThatIsNotANonNegativeInteger(String value) throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"limit\","
                + "\"retryAfterSeconds\":" + value + "}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals("ModelErrorException", error.getErrorCode());
        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("retryAfterSeconds"));
    }

    @Test
    void converse_reportsTheLineThatIsNotJson() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo 'not json'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("line 2"));
    }

    @Test
    void converse_failsWithTheStderrTailWhenTheCommandExitsNonZero() throws IOException {
        CliBackend backend = backend("""
                echo 'login expired' >&2
                exit 3
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("code 3"));
        assertThat(error.getMessage(), not(containsString("login expired")));
        assertEquals("login expired", error.getExtendedData().get("stderr"));
    }

    @Test
    void converse_failsWhenTheCommandExitsNonZeroAfterMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                exit 1
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("code 1"));
    }

    @Test
    void converse_joinsSignatureAndRedactedContentFragments() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"reasoningContent":{"text":"think"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"reasoningContent":{"signature":"sig-"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"reasoningContent":{"signature":"part2"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":1,"delta":{"reasoningContent":{"redactedContent":"YQ=="}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":1,"delta":{"reasoningContent":{"redactedContent":"Yg=="}}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """);

        ObjectNode response = backend.converse(MODEL_ID, request());

        JsonNode content = response.path("output").path("message").path("content");
        assertEquals("sig-part2",
                content.path(0).path("reasoningContent").path("reasoningText").path("signature").stringValue());
        assertEquals("YWI=", content.path(1).path("reasoningContent").path("redactedContent").stringValue());
    }

    @Test
    void converse_rejectsRedactedContentThatIsNotBase64() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"reasoningContent":{"redactedContent":"not base64!"}}}}'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("not base64"));
    }

    @Test
    void converse_givesTheWholeTreeTheGracePeriodToStop() throws Exception {
        // On SIGTERM the child writes a marker, then cleans up and exits only once the test has seen
        // the marker, so it is still running after the signal. Its stdio is detached because some
        // shells skip the trap when a SIGTERM arrives while their output is a pipe.
        Path pidFile = dir.resolve("child.pid");
        Path marker = dir.resolve("child.term");
        Path cleanedFile = dir.resolve("cleaned.txt");
        CliBackend backend = backend("sh -c 'trap \"echo term > " + marker + "; "
                + "while [ ! -e " + marker + ".go ]; do sleep 0.05; done; echo cleaned > " + cleanedFile + "; exit 0\" TERM; "
                + "echo $$ > " + pidFile + "; while :; do sleep 0.1; done' </dev/null >/dev/null 2>&1 &\nwait\n",
                DEADLINE, () -> false);
        CompletableFuture<ObjectNode> call = converseAsync(backend);
        awaitPid(pidFile);

        advanceClock(DEADLINE);
        await("SIGTERM handled").atMost(Duration.ofSeconds(10)).until(() -> Files.exists(marker));
        Files.writeString(Path.of(marker + ".go"), "go");

        failure(call);
        assertProcessGone(pidFile);
        assertTrue(Files.exists(cleanedFile), "the child was killed before its SIGTERM cleanup finished");
    }

    @Test
    void converse_failsWhenTheCommandPrintsNothing() throws IOException {
        CliBackend backend = backend("exit 0\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
    }

    @Test
    void converse_timesOutAndStopsTheProcessTree() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", DEADLINE, () -> false);
        CompletableFuture<ObjectNode> call = converseAsync(backend);
        awaitPid(pidFile);

        advanceClock(DEADLINE);
        AwsException error = failure(call);

        assertEquals("ModelTimeoutException", error.getErrorCode());
        assertEquals(408, error.getHttpStatus());
        assertProcessGone(pidFile);
    }

    @Test
    void converse_doesNotWaitForAChildThatKeepsStdoutOpen() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("sleep 60 &\necho $! > '" + pidFile + "'\n" + """
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":1,"outputTokens":1,"totalTokens":2}}}'
                wait
                """);

        long start = System.nanoTime();
        ObjectNode response = backend.converse(MODEL_ID, request());
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertEquals("hi", response.path("output").path("message").path("content").path(0).path("text").stringValue());
        assertThat(elapsedMillis, lessThan(8_000L));
        assertProcessGone(pidFile);
    }

    @Test
    void converse_stopsAChildLeftBehindWhenTheCommandExits() throws Exception {
        // The command exits only once Floci has recorded its child, so the child is known to be
        // Floci's to stop even though it is reparented when the command exits.
        Path pidFile = dir.resolve("child.pid");
        Path go = dir.resolve("child.go");
        CliBackend backend = backend("sleep 60 &\necho $! > '" + pidFile + "'\n"
                + "while [ ! -e '" + go + "' ]; do sleep 0.05; done\n" + """
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":1,"outputTokens":1,"totalTokens":2}}}'
                exit 0
                """);
        CompletableFuture<ObjectNode> call = converseAsync(backend);
        awaitPid(pidFile);

        await("the child recorded").atMost(Duration.ofSeconds(10)).until(() -> backend.recordedDescendants() >= 1);
        Files.writeString(go, "go");

        call.get(30, TimeUnit.SECONDS);
        assertProcessGone(pidFile);
    }

    @Test
    void converse_timesOutWhenTheCommandNeverReadsALargeRequest() throws Exception {
        Path pidFile = dir.resolve("command.pid");
        CliBackend backend = backend("echo $$ > '" + pidFile + "'\nsleep 60\n", DEADLINE, () -> false);
        ObjectNode request = request();
        request.withArray("messages").addObject().put("role", "user").putArray("content").addObject()
                .put("text", "x".repeat(2 * 1024 * 1024));
        CompletableFuture<ObjectNode> call = converseAsync(backend, request);
        awaitPid(pidFile);

        long start = System.nanoTime();
        advanceClock(DEADLINE);
        AwsException error = failure(call);

        assertEquals(408, error.getHttpStatus());
        assertThat((System.nanoTime() - start) / 1_000_000, lessThan(10_000L));
    }

    @Test
    void converse_rejectsMetadataBeforeMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"metadata":{"usage":{"inputTokens":1,"outputTokens":1,"totalTokens":2}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("metadata must follow messageStop"));
    }

    @Test
    void converseStream_stopsTheCommandAtTheDeadlineWhenTheResponseIsNeverWritten() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}'\n"
                + "sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", DEADLINE, () -> false);

        backend.converseStream(MODEL_ID, request());
        awaitPid(pidFile);

        advanceClock(PAST_WATCHDOG);
        assertProcessGone(pidFile);
    }

    @Test
    void commandLine_resolvesARelativePathAgainstFlocisWorkingDirectory() {
        EmulatorConfig.BedrockCliConfig cli = mock(EmulatorConfig.BedrockCliConfig.class);
        when(cli.command()).thenReturn(Optional.of("./bin/command"));
        when(cli.args()).thenReturn(Optional.of(List.of("--flag")));

        List<String> line = CliBackend.commandLine(cli);

        assertEquals(List.of(Path.of("./bin/command").toAbsolutePath().toString(), "--flag"), line);
    }

    @Test
    void converse_stopsTheCommandWhenTheCallerDisconnects() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        AtomicBoolean disconnected = new AtomicBoolean();
        CliBackend backend = backend("sleep 60 &\necho $! > '" + pidFile + "'\nwait\n",
                Duration.ofSeconds(60), disconnected::get);
        Thread.ofVirtual().start(() -> {
            try {
                awaitPid(pidFile);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                // Disconnect even if the pid never shows up, so the request below cannot hang.
                disconnected.set(true);
            }
        });

        assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertProcessGone(pidFile);
    }

    @Test
    void converse_passesOnlyTheAllowlistedEnvironment() throws IOException {
        Path envFile = dir.resolve("env.txt");
        CliBackend backend = backend("env > '" + envFile + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n");

        backend.converse(MODEL_ID, request());

        String env = Files.readString(envFile);
        assertThat(env, containsString("PATH="));
        if (System.getenv("HOME") != null) {
            assertThat(env, containsString("HOME="));
        }
        assertFalse(env.contains("FLOCI_"), env);
        assertFalse(env.contains("AWS_"), env);
    }

    @Test
    void allowedEnvironment_dropsCredentialsAndFlociSettings() {
        Map<String, String> allowed = CliProcess.allowedEnvironment(Map.of(
                "PATH", "/usr/bin", "HOME", "/home/dev", "LC_ALL", "C",
                "AWS_ACCESS_KEY_ID", "key", "AWS_SECRET_ACCESS_KEY", "secret",
                "FLOCI_SERVICES_BEDROCK_RUNTIME_BACKEND", "cli", "ANTHROPIC_API_KEY", "api-key"));

        assertEquals(Map.of("PATH", "/usr/bin", "HOME", "/home/dev", "LC_ALL", "C"), allowed);
    }

    @Test
    void invokeModel_sendsAConverseRequestAndReturnsAnAnthropicMessagesResponse() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n" + """
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
                """);

        JsonNode response = MAPPER.readTree(backend.invokeModel(ANTHROPIC_MODEL_ID, utf8("""
                {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 64,
                 "messages": [{"role": "user", "content": "hi"}]}
                """)).body());

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals("Converse", stdin.path("operation").stringValue());
        assertEquals(ANTHROPIC_MODEL_ID, stdin.path("modelId").stringValue());
        assertEquals(MAPPER.readTree("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}], "inferenceConfig": {"maxTokens": 64}}
                """), stdin.path("request"));
        assertEquals("message", response.path("type").stringValue());
        assertEquals("Hello", response.path("content").path(0).path("text").stringValue());
        assertEquals("end_turn", response.path("stop_reason").stringValue());
        assertEquals(3, response.path("usage").path("input_tokens").intValue());
        assertEquals(5, response.path("usage").path("output_tokens").intValue());
    }

    @Test
    void invokeModel_resolvesAnApplicationInferenceProfileAndKeepsItsArnAsTheModelId() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"Hello\"}}}'\n");

        JsonNode response = MAPPER.readTree(backend.invokeModel(CLAUDE_PROFILE_ARN, utf8(ANTHROPIC_BODY)).body());

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals("Converse", stdin.path("operation").stringValue());
        assertEquals(CLAUDE_PROFILE_ARN, stdin.path("modelId").stringValue());
        assertEquals(List.of(CLAUDE_MODEL, CLAUDE_MODEL), profileModelIds(stdin));
        assertEquals("message", response.path("type").stringValue());
        assertEquals(CLAUDE_PROFILE_ARN, response.path("model").stringValue());
    }

    @Test
    void invokeModel_returnsInvalidModelIdentifierForAnUnknownProfileWithoutStartingTheCommand() throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");
        AwsException error = assertThrows(AwsException.class,
                () -> backend.invokeModel(UNKNOWN_PROFILE_ARN, utf8(ANTHROPIC_BODY)));

        assertInvalidModelIdentifier(error);
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void invokeModel_reportsTheCommandsTokenCountsAndTheLatencyFlociMeasured() throws IOException {
        CliBackend backend = backend("""
                cat > /dev/null
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":12,"outputTokens":2,"cacheReadInputTokens":7,"cacheWriteInputTokens":4},"metrics":{"latencyMs":99999}}}'
                """);

        InvokeModelResult.Metrics metrics = backend.invokeModel(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY)).metrics();

        assertEquals(12L, metrics.inputTokenCount());
        assertEquals(2L, metrics.outputTokenCount());
        assertEquals(7L, metrics.cacheReadInputTokenCount());
        assertEquals(4L, metrics.cacheWriteInputTokenCount());
        assertThat(metrics.invocationLatencyMs(), lessThan(99999L));
    }

    @Test
    void invokeModel_returnsAChatCompletionForAnOpenAiModel() throws IOException {
        CliBackend backend = backend("""
                cat > /dev/null
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"max_tokens"}}'
                """);

        JsonNode response = MAPPER.readTree(backend.invokeModel("openai.gpt-oss-20b-1:0", utf8("""
                {"messages": [{"role": "user", "content": "hi"}], "max_completion_tokens": 1}
                """)).body());

        assertEquals("chat.completion", response.path("object").stringValue());
        assertEquals("Hello", response.path("choices").path(0).path("message").path("content").stringValue());
        assertEquals("length", response.path("choices").path(0).path("finish_reason").stringValue());
    }

    @Test
    void invokeModel_mapsAnErrorEventToTheMatchingHttpError() throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"slow down\"}}'\n");

        AwsException error = assertThrows(AwsException.class,
                () -> backend.invokeModel(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY)));

        assertEquals("ThrottlingException", error.getErrorCode());
        assertEquals(429, error.getHttpStatus());
        assertEquals("slow down", error.getMessage());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            anthropic.claude-3-haiku-20240307-v1:0 | {"messages": []}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2024-01-01", "max_tokens": 10, "messages": [{"role": "user", "content": "hi"}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "", "max_tokens": 10, "messages": [{"role": "user", "content": "hi"}]}
            my-local-model | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "messages": [{"role": "user", "content": "hi"}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "messages": [{"role": "user", "content": "hi"}]} {}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "messages": [{"role": "user", "content": [{"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": "@@@@"}}]}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "tool_choice": {"type": "auto"}, "messages": [{"role": "user", "content": "hi"}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "messages": [{"role": "user", "content": []}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "messages": [{"role": "user", "content": ""}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "messages": [{"role": "user", "content": [{"type": "text", "text": ""}]}]}
            anthropic.claude-3-haiku-20240307-v1:0 | {"anthropic_version": "bedrock-2023-05-31", "max_tokens": 10, "temperature": 1.5, "messages": [{"role": "user", "content": "hi"}]}
            openai.gpt-oss-20b-1:0 | {"messages": [{"role": "assistant", "tool_calls": [{"id": "c", "type": "function", "function": {"name": "f", "arguments": "{} {}"}}]}, {"role": "user", "content": "hi"}]}
            openai.gpt-oss-20b-1:0 | {"messages": [{"role": "user", "content": "hi"}, {"role": "assistant", "content": ""}, {"role": "user", "content": "again"}]}
            openai.gpt-oss-20b-1:0 | {"temperature": 2.5, "messages": [{"role": "user", "content": "hi"}]}
            """)
    void invokeModel_rejectsAMalformedBodyWithoutStartingTheCommand(String modelId, String body) throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.invokeModel(modelId, utf8(body)));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void invokeModel_timesOutAndStopsTheProcessTreeAsConverseDoes() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", DEADLINE, () -> false);
        CompletableFuture<InvokeModelResult> call = CompletableFuture.supplyAsync(
                () -> backend.invokeModel(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY)), virtualThreads());
        awaitPid(pidFile);

        advanceClock(DEADLINE);
        AwsException error = failure(call);

        assertEquals("ModelTimeoutException", error.getErrorCode());
        assertEquals(408, error.getHttpStatus());
        assertProcessGone(pidFile);
    }

    @Test
    void invokeModelWithResponseStream_sendsAConverseStreamCallAndStreamsAnthropicEvents() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n" + """
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
                """);

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(
                invokeStream(backend, ANTHROPIC_MODEL_ID, ANTHROPIC_BODY));

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals(1, stdin.path("protocolVersion").intValue());
        assertEquals("ConverseStream", stdin.path("operation").stringValue());
        assertEquals(ANTHROPIC_MODEL_ID, stdin.path("modelId").stringValue());
        assertEquals(MAPPER.readTree("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}], "inferenceConfig": {"maxTokens": 64}}
                """), stdin.path("request"));
        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        assertEquals("Hello", chunks.get(2).path("delta").path("text").stringValue());
        assertEquals(5, chunks.get(5).path("amazon-bedrock-invocationMetrics").path("outputTokenCount").intValue());
    }

    @Test
    void invokeModelWithResponseStream_streamsChatCompletionChunksForAnOpenAiModel() throws IOException {
        CliBackend backend = backend("""
                cat > /dev/null
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"max_tokens"}}'
                """);

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(invokeStream(backend, "openai.gpt-oss-20b-1:0", """
                {"messages": [{"role": "user", "content": "hi"}], "max_completion_tokens": 1, "stream": true}
                """));

        assertEquals("Hello", chunks.get(1).path("choices").path(0).path("delta").path("content").stringValue());
        JsonNode last = chunks.get(chunks.size() - 1);
        assertEquals("length", last.path("choices").path(0).path("finish_reason").stringValue());
        assertTrue(last.has("amazon-bedrock-invocationMetrics"));
    }

    @Test
    void invokeModelWithResponseStream_resolvesAnApplicationInferenceProfileAndKeepsItsArnAsTheModelId()
            throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"Hello\"}}}'\n");

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(invokeStream(backend, CLAUDE_PROFILE_ARN, ANTHROPIC_BODY));

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals("ConverseStream", stdin.path("operation").stringValue());
        assertEquals(CLAUDE_PROFILE_ARN, stdin.path("modelId").stringValue());
        assertEquals(List.of(CLAUDE_MODEL, CLAUDE_MODEL), profileModelIds(stdin));
        assertEquals("message_start", chunks.get(0).path("type").stringValue());
        assertEquals(CLAUDE_PROFILE_ARN, chunks.get(0).path("message").path("model").stringValue());
    }

    @Test
    void invokeModelWithResponseStream_returnsInvalidModelIdentifierForAnUnknownProfileWithoutStartingTheCommand()
            throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");
        AwsException error = assertThrows(AwsException.class,
                () -> backend.invokeModelWithResponseStream(UNKNOWN_PROFILE_ARN, utf8(ANTHROPIC_BODY)));

        assertInvalidModelIdentifier(error);
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void invokeModelWithResponseStream_returnsAnHttpErrorForAnErrorBeforeTheFirstContent() throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"limit\"}}'\n");

        AwsException error = assertThrows(AwsException.class,
                () -> backend.invokeModelWithResponseStream(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY)));

        assertEquals("ThrottlingException", error.getErrorCode());
        assertEquals(429, error.getHttpStatus());
        awaitNoRunningCommands(backend);
    }

    @Test
    void invokeModelWithResponseStream_sendsAStreamExceptionForAnErrorAfterTheFirstContent() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"throttling","message":"limit"}}'
                """);

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(
                invokeStream(backend, ANTHROPIC_MODEL_ID, ANTHROPIC_BODY));

        InvokeModelStreamEvents.Event last = events.get(events.size() - 1);
        assertTrue(last.exception());
        assertEquals("throttlingException", last.type());
        assertEquals("limit", last.body().path("message").stringValue());
        assertEquals("partial", events.get(events.size() - 2).body().path("delta").path("text").stringValue());
    }

    @Test
    void invokeModelWithResponseStream_sendsATimeoutErrorAfterTheFirstContentAsModelTimeoutException()
            throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"timeout","message":"too slow"}}'
                """);

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(
                invokeStream(backend, ANTHROPIC_MODEL_ID, ANTHROPIC_BODY));

        InvokeModelStreamEvents.Event last = events.get(events.size() - 1);
        assertTrue(last.exception());
        assertEquals("modelTimeoutException", last.type());
        assertEquals("too slow", last.body().path("message").stringValue());
    }

    @Test
    void invokeModelWithResponseStream_rejectsAMalformedBodyWithoutStartingTheCommand() throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.invokeModelWithResponseStream(
                "openai.gpt-oss-20b-1:0", utf8("{\"stream\": false, \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}")));

        assertEquals("ValidationException", error.getErrorCode());
        assertEquals("stream must be true or omitted for InvokeModelWithResponseStream.", error.getMessage());
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void invokeModelWithResponseStream_sendsTheFirstChunkBeforeTheCommandFinishes() throws IOException {
        Path go = dir.resolve("second.go");
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"first\"}}}'\n"
                + "while [ ! -e '" + go + "' ]; do sleep 0.05; done\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"second\"}}}'\n",
                Duration.ofSeconds(10), () -> false);
        ReleasingOutputStream out = new ReleasingOutputStream(go, bytes -> InvokeModelStreamEvents.chunks(bytes)
                .stream().anyMatch(chunk -> "content_block_delta".equals(chunk.path("type").stringValue())));

        backend.invokeModelWithResponseStream(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY)).accept(out);

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(out.bytes.toByteArray());
        assertTrue(out.released, "no content_block_delta chunk was flushed before the command finished");
        assertEquals("message_stop", chunks.get(chunks.size() - 1).path("type").stringValue());
    }

    @Test
    @Timeout(30)
    void invokeModelWithResponseStream_sendsModelTimeoutExceptionAtTheDeadlineAndStopsTheProcessTree() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}'\n"
                + "sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", DEADLINE, () -> false);
        Consumer<OutputStream> stream = backend.invokeModelWithResponseStream(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY));

        byte[] response = finishStreamAtDeadline(stream, pidFile);

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(response);
        assertEquals("modelTimeoutException", events.get(events.size() - 1).type());
        assertProcessGone(pidFile);
    }

    @Test
    void invokeModelWithResponseStream_stopsTheCommandWhenTheCallerLeavesBeforeTheStreamIsWritten() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        AtomicBoolean disconnected = new AtomicBoolean();
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}'\n"
                + "sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", Duration.ofSeconds(60), disconnected::get);

        backend.invokeModelWithResponseStream(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY));
        awaitPid(pidFile);
        disconnected.set(true);

        assertProcessGone(pidFile);
        awaitNoRunningCommands(backend);
    }

    @Test
    void invokeModelWithResponseStream_stopsTheCommandWhenTheCallerDisconnectsMidStream() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        AtomicBoolean disconnected = new AtomicBoolean();
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}'\n"
                + "sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", Duration.ofSeconds(60), disconnected::get);
        Consumer<OutputStream> stream = backend.invokeModelWithResponseStream(ANTHROPIC_MODEL_ID, utf8(ANTHROPIC_BODY));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompletableFuture<Void> writing = CompletableFuture.runAsync(() -> stream.accept(out), virtualThreads());
        awaitPid(pidFile);

        disconnected.set(true);
        // What is written after the disconnect depends on whether the reader or the watchdog notices
        // it first, and nobody reads it; only the stream returning and the tree stopping are promised.
        writing.get(30, TimeUnit.SECONDS);

        assertProcessGone(pidFile);
        awaitNoRunningCommands(backend);
    }

    @Test
    void translateInvokeModel_startsNoCommandAndBuildsTheConverseRequest() throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");

        InvokeModelTranslation translation = backend.translateInvokeModel(ANTHROPIC_MODEL_ID,
                backend.readInvokeModelBody(utf8(ANTHROPIC_BODY)), false);

        assertEquals(MAPPER.readTree("""
                {"messages": [{"role": "user", "content": [{"text": "hi"}]}], "inferenceConfig": {"maxTokens": 64}}
                """), translation.converseRequest());
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void translateInvokeModel_runsTheConverseCallAndTranslatesTheAnswerBack() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n" + """
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
                """);
        InvokeModelTranslation translation = backend.translateInvokeModel(ANTHROPIC_MODEL_ID,
                backend.readInvokeModelBody(utf8(ANTHROPIC_BODY)), false);

        ObjectNode response = translation.converse(translation.converseRequest());
        InvokeModelResult result = translation.result(translation.toBody(response), response);

        assertEquals("Converse", MAPPER.readTree(Files.readString(captured)).path("operation").stringValue());
        assertEquals("Hello", MAPPER.readTree(result.body()).path("content").path(0).path("text").stringValue());
        assertEquals(5L, result.metrics().outputTokenCount());
    }

    @Test
    void translatedStream_putsTheLastChunkFieldsOnMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
                """);

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(translatedStream(backend, ANTHROPIC_MODEL_ID,
                ANTHROPIC_BODY, null, Function.identity()));

        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        JsonNode last = chunks.getLast();
        assertEquals("NONE", last.path("amazon-bedrock-guardrailAction").stringValue());
        assertEquals(5, last.path("amazon-bedrock-invocationMetrics").path("outputTokenCount").intValue());
    }

    @Test
    void translatedStream_putsTheLastChunkFieldsOnTheLastChatCompletionChunk() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """);

        JsonNode last = InvokeModelStreamEvents.chunks(translatedStream(backend, "openai.gpt-oss-20b-1:0", """
                {"messages": [{"role": "user", "content": "hi"}], "max_completion_tokens": 1, "stream": true,
                 "stream_options": {"include_usage": true}}
                """, null, Function.identity())).getLast();

        assertEquals("NONE", last.path("amazon-bedrock-guardrailAction").stringValue());
        assertTrue(last.has("amazon-bedrock-invocationMetrics"));
        assertTrue(last.has("usage"));
    }

    @Test
    void translatedStream_keepsATimeoutAsModelTimeoutException() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"timeout","message":"too slow"}}'
                """);

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(
                translatedStream(backend, ANTHROPIC_MODEL_ID, ANTHROPIC_BODY, null, Function.identity()));

        InvokeModelStreamEvents.Event last = events.getLast();
        assertTrue(last.exception());
        assertEquals("modelTimeoutException", last.type());
        assertEquals("too slow", last.body().path("message").stringValue());
    }

    @Test
    void translatedStream_sendsAFailureAfterTheResponseStartedAsAnExceptionFrame() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """);

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(translatedStream(backend,
                ANTHROPIC_MODEL_ID, ANTHROPIC_BODY, null, stream -> out -> {
                    stream.accept(OutputStream.nullOutputStream());
                    throw new UncheckedIOException(new IOException("guardrail store unreadable"));
                }));

        assertEquals(1, events.size());
        assertTrue(events.getFirst().exception());
        assertEquals("modelStreamErrorException", events.getFirst().type());
        assertThat(events.getFirst().body().path("message").stringValue(),
                containsString("guardrail store unreadable"));
    }

    @Test
    void translatedStream_aGuardrailsOwnAnswerHasItsIdAndNoInvocationMetrics() throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");
        InvokeModelTranslation translation = backend.translateInvokeModel(ANTHROPIC_MODEL_ID,
                backend.readInvokeModelBody(utf8(ANTHROPIC_BODY)), true);
        Consumer<OutputStream> blocked = out -> InvokeModelStreamEvents.write(new CliStreamWriter(MAPPER,
                CliStreamWriter.eventStream(MAPPER, out), System.nanoTime()),
                "{\"contentBlockDelta\":{\"delta\":{\"text\":\"Prompt refused.\"}}}",
                "{\"messageStop\":{\"stopReason\":\"end_turn\"}}",
                "{\"metadata\":{\"usage\":{\"inputTokens\":0,\"outputTokens\":0}}}");
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        translation.stream(blocked, MAPPER::createObjectNode, "bedrock-guardrails-0a1b2c3d").accept(out);

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(out.toByteArray());
        assertTrue(InvokeModelStreamEvents.GUARDRAIL_RESPONSE_ID.matcher(
                chunks.getFirst().path("message").path("id").stringValue()).matches());
        assertEquals(0, chunks.getFirst().path("message").path("usage").path("input_tokens").asInt(-1));
        assertEquals("message_stop", chunks.getLast().path("type").stringValue());
        assertFalse(chunks.getLast().has("amazon-bedrock-invocationMetrics"));
        assertFalse(Files.exists(started));
    }

    @Test
    void translatedStream_endsAFrameLeftUnfinishedWithAnExceptionFrame() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """);

        List<InvokeModelStreamEvents.Event> events = InvokeModelStreamEvents.decode(translatedStream(backend,
                ANTHROPIC_MODEL_ID, ANTHROPIC_BODY, null, stream -> out -> {
                    stream.accept(OutputStream.nullOutputStream());
                    try {
                        out.write(new byte[] {0, 0, 0, 40, 0});
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }));

        assertEquals(1, events.size());
        assertEquals("modelStreamErrorException", events.getFirst().type());
        assertThat(events.getFirst().body().path("message").stringValue(), containsString("Truncated event stream"));
    }

    @Test
    void translatedStream_replaysFramesSplitAcrossWrites() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"Hello"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"metadata":{"usage":{"inputTokens":3,"outputTokens":5}}}'
                """);

        List<JsonNode> chunks = InvokeModelStreamEvents.chunks(translatedStream(backend, ANTHROPIC_MODEL_ID,
                ANTHROPIC_BODY, null, stream -> out -> stream.accept(new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        out.write(b);
                    }
                })));

        assertThat(InvokeModelStreamEvents.types(chunks), contains("message_start", "content_block_start",
                "content_block_delta", "content_block_stop", "message_delta", "message_stop"));
        assertEquals("Hello", chunks.get(2).path("delta").path("text").stringValue());
        assertEquals("NONE", chunks.getLast().path("amazon-bedrock-guardrailAction").stringValue());
    }

    /**
     * Streams {@code body} through {@link InvokeModelTranslation#stream}, its ConverseStream passed through
     * {@code converseFrames}, with action {@code NONE} as the last chunk's guardrail field.
     */
    private static byte[] translatedStream(CliBackend backend, String modelId, String body, String responseId,
            Function<Consumer<OutputStream>, Consumer<OutputStream>> converseFrames) {
        InvokeModelTranslation translation = backend.translateInvokeModel(modelId,
                backend.readInvokeModelBody(utf8(body)), true);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        translation.stream(converseFrames.apply(translation.converseStream(translation.converseRequest())),
                () -> MAPPER.createObjectNode().put("amazon-bedrock-guardrailAction", "NONE"), responseId)
                .accept(out);
        return out.toByteArray();
    }

    @Test
    void converseStream_sendsTheModelIdsOfAnApplicationInferenceProfile() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n");

        stream(backend, CLAUDE_PROFILE_ARN);

        JsonNode stdin = MAPPER.readTree(Files.readString(captured));
        assertEquals("ConverseStream", stdin.path("operation").stringValue());
        assertEquals(CLAUDE_PROFILE_ARN, stdin.path("modelId").stringValue());
        assertEquals(List.of(CLAUDE_MODEL, CLAUDE_MODEL), profileModelIds(stdin));
    }

    @Test
    void converseStream_leavesOutProfileModelIdsForAModelIdThatIsNoApplicationInferenceProfile() throws IOException {
        Path captured = dir.resolve("stdin.json");
        CliBackend backend = backend("cat > '" + captured + "'\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n");

        stream(backend);

        assertFalse(MAPPER.readTree(Files.readString(captured)).has(CliProtocol.PROFILE_MODEL_IDS));
    }

    @Test
    void converseStream_returnsInvalidModelIdentifierForAnUnknownProfileWithoutStartingTheCommand() throws IOException {
        Path started = dir.resolve("started");
        CliBackend backend = backend("touch '" + started + "'\n");

        AwsException error = assertThrows(AwsException.class,
                () -> backend.converseStream(UNKNOWN_PROFILE_ARN, request()));

        assertInvalidModelIdentifier(error);
        assertFalse(Files.exists(started));
        assertEquals(0, backend.runningCommands());
    }

    @Test
    void converseStream_doesNotAddAStartEventForATextBlock() throws IOException {
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"hi\"}}}'\n");

        List<Frame> frames = stream(backend);

        assertFalse(frames.stream().anyMatch(frame -> frame.type().equals("contentBlockStart")));
    }

    @Test
    void converseStream_forwardsToolUseStartAndInputFragments() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockStart":{"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"t-1","name":"f"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"{\\"a\\":"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"1}"}}}}'
                echo '{"contentBlockStop":{"contentBlockIndex":0}}'
                echo '{"messageStop":{"stopReason":"tool_use"}}'
                """);

        List<Frame> frames = stream(backend);

        assertThat(frames.stream().map(Frame::type).toList(), contains("messageStart", "contentBlockStart",
                "contentBlockDelta", "contentBlockDelta", "contentBlockStop", "messageStop", "metadata"));
        assertEquals("t-1", frames.get(1).payload().path("start").path("toolUse").path("toolUseId").stringValue());
        assertEquals("{\"a\":", frames.get(2).payload().path("delta").path("toolUse").path("input").stringValue());
        assertEquals("tool_use", frames.get(5).payload().path("stopReason").stringValue());
    }

    @Test
    void converseStream_sendsTheFirstDeltaBeforeTheCommandFinishes() throws IOException {
        // The command prints its second delta only once the caller has received the first, so the
        // stream finishes only if Floci flushes each delta as it arrives.
        Path go = dir.resolve("second.go");
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"first\"}}}'\n"
                + "while [ ! -e '" + go + "' ]; do sleep 0.05; done\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"second\"}}}'\n",
                Duration.ofSeconds(10), () -> false);
        ReleasingOutputStream out = new ReleasingOutputStream(go);

        backend.converseStream(MODEL_ID, request()).accept(out);

        List<Frame> frames = decode(out.bytes.toByteArray());
        assertTrue(out.released, "no contentBlockDelta frame was flushed before the command finished");
        assertEquals("metadata", frames.get(frames.size() - 1).type());
        assertEquals("second", frames.stream().filter(frame -> "contentBlockDelta".equals(frame.type()))
                .reduce((first, second) -> second).orElseThrow().payload().path("delta").path("text").stringValue());
    }

    @Test
    void converseStream_returnsAnHttpErrorForAnErrorBeforeTheFirstContent() throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"limit\"}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converseStream(MODEL_ID, request()));

        assertEquals(429, error.getHttpStatus());
        assertEquals("ThrottlingException", error.getErrorCode());
    }

    @Test
    void converseStream_carriesRetryAfterSecondsOnAThrottlingErrorBeforeTheFirstContent() throws IOException {
        CliBackend backend = backend(
                "echo '{\"error\":{\"kind\":\"throttling\",\"message\":\"limit\",\"retryAfterSeconds\":7}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converseStream(MODEL_ID, request()));

        CliThrottlingException throttled = assertInstanceOf(CliThrottlingException.class, error);
        assertEquals(429, throttled.getHttpStatus());
        assertEquals(7, throttled.retryAfterSeconds());
    }

    @Test
    void converseStream_sendsAThrottlingStreamExceptionWithRetryAfterSecondsAfterTheFirstContent() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"throttling","message":"limit","retryAfterSeconds":7}}'
                """);

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("exception", last.messageType());
        assertEquals("throttlingException", last.type());
        assertEquals("limit", last.payload().path("message").stringValue());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1.5", "-1", "\"5\""})
    void converseStream_ignoresAMalformedRetryAfterSecondsOnAnEarlyErrorThatIsNotThrottling(String value)
            throws IOException {
        CliBackend backend = backend("echo '{\"error\":{\"kind\":\"unavailable\",\"message\":\"down\","
                + "\"retryAfterSeconds\":" + value + "}}'\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converseStream(MODEL_ID, request()));

        assertEquals("ServiceUnavailableException", error.getErrorCode());
        assertEquals(503, error.getHttpStatus());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1.5", "-1", "\"5\""})
    void converseStream_ignoresAMalformedRetryAfterSecondsOnAStreamErrorThatIsNotThrottling(String value)
            throws IOException {
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}'\n"
                + "echo '{\"error\":{\"kind\":\"unavailable\",\"message\":\"down\",\"retryAfterSeconds\":"
                + value + "}}'\n");

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("exception", last.messageType());
        assertEquals("serviceUnavailableException", last.type());
        assertEquals("down", last.payload().path("message").stringValue());
    }

    @Test
    void converseStream_sendsAStreamExceptionForAMalformedRetryAfterSecondsAfterTheFirstContent() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"throttling","message":"limit","retryAfterSeconds":-1}}'
                """);

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("modelStreamErrorException", last.type());
        assertThat(last.payload().path("message").stringValue(), containsString("retryAfterSeconds"));
    }

    @Test
    void converseStream_sendsAStreamExceptionForAnErrorAfterTheFirstContent() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"throttling","message":"limit"}}'
                """);

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("exception", last.messageType());
        assertEquals("throttlingException", last.type());
        assertEquals("limit", last.payload().path("message").stringValue());
    }

    @Test
    void converseStream_sendsATimeoutErrorAfterTheFirstContentAsModelStreamErrorException() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"error":{"kind":"timeout","message":"too slow"}}'
                """);

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("modelStreamErrorException", last.type());
        assertEquals("too slow", last.payload().path("message").stringValue());
    }

    @Test
    void converseStream_sendsAStreamExceptionWhenTheCommandDiesMidStream() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo 'crashed' >&2
                exit 1
                """);

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("modelStreamErrorException", last.type());
        assertThat(last.payload().path("message").stringValue(), not(containsString("crashed")));
        assertEquals("crashed", last.payload().path("stderr").stringValue());
    }

    @Test
    void converseStream_sendsAStreamExceptionWhenTheCommandExitsNonZeroAfterMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"partial"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                exit 1
                """);

        List<Frame> frames = stream(backend);

        Frame last = frames.get(frames.size() - 1);
        assertEquals("exception", last.messageType());
        assertEquals("modelStreamErrorException", last.type());
    }

    @Test
    void watchdog_releasesTheStdoutReaderWhenNobodyReadsAFullQueue() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        Path command = dir.resolve("flood.sh");
        Files.writeString(command, "#!/bin/sh\nsleep 60 &\necho $! > '" + pidFile + "'\n"
                + "i=0\nwhile [ $i -lt 5000 ]; do\n"
                + "  echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"x\"}}}'\n  i=$((i+1))\ndone\nwait\n");
        assertTrue(command.toFile().setExecutable(true));

        CountDownLatch finished = new CountDownLatch(1);
        CliProcess process = CliProcess.start(List.of(command.toString()), new byte[0],
                nanoTime() + DEADLINE.toNanos(), this::nanoTime, () -> false, finished::countDown);

        awaitPid(pidFile);
        advanceClock(PAST_WATCHDOG);
        assertTrue(process.awaitStdoutReader(Duration.ofSeconds(10)), "the stdout reader is still blocked");
        assertProcessGone(pidFile);
        assertTrue(finished.await(10, TimeUnit.SECONDS), "the run never reported that it finished");
    }

    @Test
    void converse_queuesRequestsBeyondMaxConcurrencyInOrder() throws Exception {
        CliBackend backend = backend(waitForGoScript(), Duration.ofSeconds(30), () -> () -> false, 2);
        List<CompletableFuture<ObjectNode>> calls = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            calls.add(converseAsync(backend));
            awaitStarted(Math.min(i + 1, 2));
        }

        await().atMost(Duration.ofSeconds(10)).until(() -> backend.queuedRequests() == 1);
        assertEquals(2, started().size(), "a third command started past the limit");
        assertEquals(2, backend.runningCommands());

        Path first = started().get(0);
        long firstPid = Long.parseLong(Files.readString(first).trim());
        Files.writeString(Path.of(first + ".go"), "go");
        awaitStarted(3);
        assertFalse(ProcessHandle.of(firstPid).map(ProcessHandle::isAlive).orElse(false),
                "the third command started while the first one was still running");
        assertTrue(ProcessHandle.of(Long.parseLong(Files.readString(started().get(1)).trim()))
                .map(ProcessHandle::isAlive).orElse(false), "the second command should still be waiting");

        for (Path marker : started()) {
            Files.writeString(Path.of(marker + ".go"), "go");
        }
        for (CompletableFuture<ObjectNode> call : calls) {
            assertEquals("ok", call.get(30, TimeUnit.SECONDS).path("output").path("message").path("content")
                    .path(0).path("text").stringValue());
        }
        awaitNoRunningCommands(backend);
    }

    @Test
    void converseStream_releasesItsSlotWhenTheStreamEnds() throws Exception {
        CliBackend backend = backend("""
                cat > /dev/null
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"text":"ok"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                """, Duration.ofSeconds(30), () -> () -> false, 1);
        ByteArrayOutputStream held = new ByteArrayOutputStream();

        backend.converseStream(MODEL_ID, request()).accept(held);
        ObjectNode checked = CompletableFuture.supplyAsync(() -> backend.converse(MODEL_ID, request()))
                .get(10, TimeUnit.SECONDS);

        assertEquals("ok", checked.path("output").path("message").path("content").path(0).path("text")
                .stringValue());
        awaitNoRunningCommands(backend);
    }

    @Test
    void converse_timesOutInTheQueueAndKeepsTheSlotUntilAStoppedCommandExits() throws Exception {
        // Both deadlines pass at once. The running command ignores SIGTERM, so its slot stays taken
        // through the grace periods Floci gives it to stop, and the queued request times out meanwhile.
        CliBackend backend = backend("trap '' TERM\n" + waitForGoScript(), DEADLINE, () -> () -> false, 1);
        CompletableFuture<ObjectNode> running = converseAsync(backend);
        awaitStarted(1);
        long runningPid = Long.parseLong(Files.readString(started().get(0)).trim());
        CompletableFuture<ObjectNode> waiting = converseAsync(backend);
        await().atMost(Duration.ofSeconds(10)).until(() -> backend.queuedRequests() == 1);

        advanceClock(DEADLINE);
        AwsException queued = failure(waiting);

        assertEquals(408, queued.getHttpStatus());
        assertThat(queued.getMessage(), containsString("waiting"));
        assertTrue(ProcessHandle.of(runningPid).map(ProcessHandle::isAlive).orElse(false),
                "the stopped command exited before the queued request timed out; the test proves nothing");
        assertEquals(1, started().size(), "the queued request started a command");
        assertThrows(Exception.class, () -> running.get(30, TimeUnit.SECONDS));
        awaitNoRunningCommands(backend);
        assertFalse(ProcessHandle.of(runningPid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void converse_leavesTheQueueWithoutStartingACommandWhenTheCallerDisconnects() throws Exception {
        AtomicBoolean queuedCallerLeft = new AtomicBoolean();
        CliBackend backend = backend(waitForGoScript(), Duration.ofSeconds(30),
                () -> "queued".equals(Thread.currentThread().getName()) ? queuedCallerLeft::get : () -> false, 1);
        CompletableFuture<ObjectNode> running = converseAsync(backend);
        awaitStarted(1);
        CompletableFuture<AwsException> queued = new CompletableFuture<>();
        Thread.ofVirtual().name("queued").start(() -> {
            try {
                backend.converse(MODEL_ID, request());
                queued.complete(null);
            } catch (AwsException e) {
                queued.complete(e);
            }
        });

        await().atMost(Duration.ofSeconds(10)).until(() -> backend.queuedRequests() == 1);
        queuedCallerLeft.set(true);
        AwsException error = queued.get(10, TimeUnit.SECONDS);

        assertEquals(424, error.getHttpStatus());
        assertEquals(1, started().size(), "the request that left the queue started a command");
        Files.writeString(Path.of(started().get(0) + ".go"), "go");
        running.get(30, TimeUnit.SECONDS);
        // The queue is not stuck behind the request that left: the next one runs.
        CompletableFuture<ObjectNode> next = converseAsync(backend);
        awaitStarted(2);
        Files.writeString(Path.of(started().get(1) + ".go"), "go");
        next.get(30, TimeUnit.SECONDS);
    }

    @Test
    @Timeout(30)
    void converseStream_sendsAStreamExceptionOnTimeoutAfterTheFirstContent() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}'\n"
                + "sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", DEADLINE, () -> false);
        Consumer<OutputStream> stream = backend.converseStream(MODEL_ID, request());

        byte[] response = finishStreamAtDeadline(stream, pidFile);

        List<Frame> frames = decode(response);
        assertEquals("modelStreamErrorException", frames.get(frames.size() - 1).type());
        assertProcessGone(pidFile);
    }

    @Test
    void converseStream_stopsTheCommandWhenTheCallerLeavesBeforeTheStreamIsWritten() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        AtomicBoolean disconnected = new AtomicBoolean();
        CliBackend backend = backend("echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"partial\"}}}'\n"
                + "sleep 60 &\necho $! > '" + pidFile + "'\nwait\n", Duration.ofSeconds(60), disconnected::get);

        backend.converseStream(MODEL_ID, request());
        awaitPid(pidFile);
        disconnected.set(true);

        // The returned stream is never written, so only the watchdog can notice the disconnect.
        assertProcessGone(pidFile);
        awaitNoRunningCommands(backend);
    }

    @Test
    void converse_keepsAdditionalFieldsFromMessageStopAndMetadata() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"end_turn","additionalModelResponseFields":{"note":"kept"}}}'
                echo '{"metadata":{"usage":{"inputTokens":1,"outputTokens":1},"trace":{"guardrail":{}},"serviceTier":{"type":"default"}}}'
                """);

        ObjectNode response = backend.converse(MODEL_ID, request());

        assertEquals("kept", response.path("additionalModelResponseFields").path("note").stringValue());
        assertTrue(response.path("trace").has("guardrail"));
        assertEquals("default", response.path("serviceTier").path("type").stringValue());
    }

    @Test
    void converseStream_keepsAdditionalFieldsFromMessageStopAndMetadata() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"end_turn","additionalModelResponseFields":{"note":"kept"}}}'
                echo '{"metadata":{"usage":{"inputTokens":1,"outputTokens":1},"trace":{"guardrail":{}},"metrics":{"latencyMs":99999}}}'
                """);

        List<Frame> frames = stream(backend);

        JsonNode stop = frames.stream().filter(frame -> "messageStop".equals(frame.type())).findFirst().orElseThrow().payload();
        JsonNode metadata = frames.get(frames.size() - 1).payload();
        assertEquals("kept", stop.path("additionalModelResponseFields").path("note").stringValue());
        assertTrue(metadata.path("trace").has("guardrail"));
        assertThat(metadata.path("metrics").path("latencyMs").longValue(), lessThan(99999L));
    }

    @Test
    void converse_rejectsContentAfterMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"contentBlockDelta":{"delta":{"text":"late"}}}'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("content event after messageStop"));
    }

    @Test
    void converseStream_sendsAStreamExceptionForContentAfterMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockDelta":{"delta":{"text":"hi"}}}'
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"contentBlockDelta":{"delta":{"text":"late"}}}'
                """);

        List<Frame> frames = stream(backend);

        assertEquals("modelStreamErrorException", frames.get(frames.size() - 1).type());
        assertThat(frames.get(frames.size() - 1).payload().path("message").stringValue(),
                containsString("content event after messageStop"));
    }

    @Test
    void converse_reportsToolUseWhenTheCommandOmitsMessageStop() throws IOException {
        CliBackend backend = backend("""
                echo '{"contentBlockStart":{"contentBlockIndex":0,"start":{"toolUse":{"toolUseId":"t-1","name":"f"}}}}'
                echo '{"contentBlockDelta":{"contentBlockIndex":0,"delta":{"toolUse":{"input":"{}"}}}}'
                """);

        assertEquals("tool_use", backend.converse(MODEL_ID, request()).path("stopReason").stringValue());
        JsonNode stop = stream(backend).stream().filter(frame -> "messageStop".equals(frame.type()))
                .findFirst().orElseThrow().payload();
        assertEquals("tool_use", stop.path("stopReason").stringValue());
    }

    @Test
    void converseStream_returnsAnHttpErrorForAnErrorAfterAMessageStopWithoutContent() throws IOException {
        CliBackend backend = backend("""
                echo '{"messageStop":{"stopReason":"end_turn"}}'
                echo '{"error":{"kind":"throttling","message":"slow down"}}'
                """);

        AwsException error = assertThrows(AwsException.class, () -> backend.converseStream(MODEL_ID, request()));

        assertEquals(429, error.getHttpStatus());
    }

    @Test
    void converseStream_returnsAnHttpErrorForANonZeroExitAfterAMessageStopWithoutContent() throws IOException {
        CliBackend backend = backend("echo '{\"messageStop\":{\"stopReason\":\"end_turn\"}}'\nexit 3\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converseStream(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("code 3"));
    }

    @Test
    void converse_rejectsANewlineTerminatedLineLongerThanTheLimit() throws IOException {
        CliBackend backend = backend("head -c " + (CliProcess.MAX_LINE_BYTES + 10)
                + " /dev/zero | tr '\\000' a\necho\n");

        AwsException error = assertThrows(AwsException.class, () -> backend.converse(MODEL_ID, request()));

        assertEquals(424, error.getHttpStatus());
        assertThat(error.getMessage(), containsString("longer than"));
    }

    @Test
    void converse_timesOutWhenTheCommandIgnoresSigtermAndNeverReadsStdin() throws Exception {
        // The request is larger than a pipe buffer, so the stdin writer stays blocked; stopping the
        // command must not wait on that pipe.
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("trap '' TERM\nsleep 60 &\necho $! > '" + pidFile + "'\n"
                + "while :; do sleep 1; done\n", DEADLINE, () -> false);
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("messages").addObject().put("role", "user").putArray("content").addObject()
                .put("text", "x".repeat(1024 * 1024));
        CompletableFuture<ObjectNode> call = converseAsync(backend, request);
        awaitPid(pidFile);
        long start = System.nanoTime();

        advanceClock(DEADLINE);
        AwsException error = failure(call);

        assertEquals(408, error.getHttpStatus());
        assertThat(Duration.ofNanos(System.nanoTime() - start).toSeconds(), lessThan(20L));
        assertProcessGone(pidFile);
        awaitNoRunningCommands(backend);
    }

    @Test
    void stopRunningCommands_stopsACommandThatIsStillRunning() throws Exception {
        Path pidFile = dir.resolve("child.pid");
        CliBackend backend = backend("sleep 60 &\necho $! > '" + pidFile + "'\nwait\n");
        CompletableFuture<ObjectNode> call = converseAsync(backend);
        awaitPid(pidFile);

        backend.stopRunningCommands();

        assertProcessGone(pidFile);
        assertThrows(Exception.class, () -> call.get(15, TimeUnit.SECONDS));
    }

    @Test
    void commandLine_launchesABareNameFoundThroughARelativePathEntry() throws IOException {
        Path bin = Files.createDirectories(dir.resolve("relative-bin"));
        Path script = bin.resolve("my-bedrock-command");
        Files.writeString(script, "#!/bin/sh\n");
        assertTrue(script.toFile().setExecutable(true));
        String relativeEntry = Path.of("").toAbsolutePath().relativize(bin).toString();
        EmulatorConfig.BedrockCliConfig cli = mock(EmulatorConfig.BedrockCliConfig.class);
        when(cli.command()).thenReturn(Optional.of("my-bedrock-command"));
        when(cli.args()).thenReturn(Optional.empty());

        List<String> line = CliBackend.commandLine(cli, "/nonexistent" + File.pathSeparator + relativeEntry);

        assertEquals(List.of(script.toAbsolutePath().toString()), line);
    }

    private CliBackend backend(String script) throws IOException {
        return backend(script, Duration.ofSeconds(30), () -> false);
    }

    private CliBackend backend(String script, Duration timeout, BooleanSupplier cancelled) throws IOException {
        return backend(script, timeout, () -> cancelled, 4);
    }

    private CliBackend backend(String script, Duration timeout, Supplier<BooleanSupplier> cancellation,
            int maxConcurrency) throws IOException {
        Path command = dir.resolve("command-" + System.nanoTime() + ".sh");
        Files.writeString(command, "#!/bin/sh\n" + script);
        assertTrue(command.toFile().setExecutable(true));
        return new CliBackend(MAPPER, List.of(command.toString()), timeout, cancellation, maxConcurrency,
                this::nanoTime, CliBackendTest::applicationProfileModels);
    }

    /**
     * Stands in for Floci's control plane: the model ARNs of the known profiles, empty otherwise. The
     * Claude profile copies from a cross-Region system profile, so it lists one model per Region.
     */
    private static Optional<List<String>> applicationProfileModels(String profileArn) {
        return switch (profileArn) {
            case CLAUDE_PROFILE_ARN -> Optional.of(List.of(
                    "arn:aws:bedrock:us-east-1::foundation-model/" + CLAUDE_MODEL,
                    "arn:aws:bedrock:us-west-2::foundation-model/" + CLAUDE_MODEL));
            case MIXED_PROFILE_ARN -> Optional.of(List.of(
                    "arn:aws:bedrock:us-east-1::foundation-model/" + CLAUDE_MODEL,
                    "arn:aws:bedrock:us-west-2::foundation-model/" + GPT_OSS_MODEL,
                    "arn:aws:bedrock:us-west-2::foundation-model/" + CLAUDE_MODEL));
            default -> Optional.empty();
        };
    }

    /** AWS's answer to a profile it does not hold in the request's account and Region. */
    private static void assertInvalidModelIdentifier(AwsException error) {
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertEquals("The provided model identifier is invalid.", error.getMessage());
    }

    /** The profileModelIds of the request the command received, failing when the field is absent. */
    private static List<String> profileModelIds(JsonNode stdin) {
        JsonNode ids = stdin.get(CliProtocol.PROFILE_MODEL_IDS);
        assertTrue(ids != null && ids.isArray(), "profileModelIds is missing: " + stdin);
        List<String> values = new ArrayList<>();
        ids.forEach(id -> values.add(id.stringValue()));
        return values;
    }

    /** The backends' clock: the wall clock, moved on by {@link #advanceClock}. */
    private long nanoTime() {
        return System.nanoTime() + clockOffset.get();
    }

    private void advanceClock(Duration by) {
        clockOffset.addAndGet(by.toNanos());
    }

    private static CompletableFuture<ObjectNode> converseAsync(CliBackend backend) {
        return converseAsync(backend, request());
    }

    private static CompletableFuture<ObjectNode> converseAsync(CliBackend backend, ObjectNode request) {
        return CompletableFuture.supplyAsync(() -> backend.converse(MODEL_ID, request), virtualThreads());
    }

    /** The AwsException a call fails with, waiting up to 30 seconds for it. */
    private static AwsException failure(CompletableFuture<?> call) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> call.get(30, TimeUnit.SECONDS));
        return assertInstanceOf(AwsException.class, e.getCause());
    }

    /** Records its start in a started.* file holding its pid, then waits for that file plus .go before answering. */
    private String waitForGoScript() {
        return "marker=$(mktemp '" + dir + "/started.XXXXXX')\n"
                + "echo $$ > \"$marker\"\n"
                + "while [ ! -e \"$marker.go\" ]; do sleep 0.05; done\n"
                + "echo '{\"contentBlockDelta\":{\"delta\":{\"text\":\"ok\"}}}'\n";
    }

    /** The started.* files the commands wrote, oldest first. */
    private List<Path> started() throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().startsWith("started."))
                    .filter(file -> !file.getFileName().toString().endsWith(".go"))
                    .filter(file -> {
                        try {
                            return !Files.readString(file).isBlank();
                        } catch (IOException ignored) {
                            // A command may be writing its file right now; the caller polls again.
                            return false;
                        }
                    })
                    .sorted(Comparator.comparing(file -> {
                        try {
                            return Files.getLastModifiedTime(file);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    }))
                    .toList();
        }
    }

    private void awaitStarted(int count) {
        await("commands started").atMost(Duration.ofSeconds(10)).until(() -> started().size() >= count);
    }

    private static void awaitNoRunningCommands(CliBackend backend) {
        await("slots released").atMost(Duration.ofSeconds(10)).until(() -> backend.runningCommands() == 0);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static Executor virtualThreads() {
        return task -> Thread.ofVirtual().start(task);
    }

    private static ObjectNode request() {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("messages").addObject().put("role", "user").putArray("content").addObject().put("text", "hi");
        return request;
    }

    private byte[] finishStreamAtDeadline(Consumer<OutputStream> stream, Path pidFile) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompletableFuture<Void> writing = CompletableFuture.runAsync(() -> stream.accept(out), virtualThreads());
        awaitPid(pidFile);
        advanceClock(DEADLINE);
        writing.get(30, TimeUnit.SECONDS);
        return out.toByteArray();
    }

    private static List<Frame> stream(CliBackend backend) {
        return stream(backend, MODEL_ID);
    }

    private static List<Frame> stream(CliBackend backend, String modelId) {
        Consumer<OutputStream> stream = backend.converseStream(modelId, request());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.accept(out);
        return decode(out.toByteArray());
    }

    private static byte[] invokeStream(CliBackend backend, String modelId, String body) {
        Consumer<OutputStream> stream = backend.invokeModelWithResponseStream(modelId, utf8(body));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.accept(out);
        return out.toByteArray();
    }

    private record Frame(String messageType, String type, JsonNode payload) {
    }

    /**
     * Decodes a ConverseStream body with the shared {@link EventStreamMessages}, which also checks
     * each frame's CRCs. {@code type} is the event type, or the exception type of an exception frame.
     */
    private static List<Frame> decode(byte[] bytes) {
        return EventStreamMessages.decode(bytes).stream()
                .map(message -> new Frame(message.headers().get(":message-type"),
                        message.headers().getOrDefault(":exception-type", message.type()),
                        MAPPER.readTree(message.payload())))
                .toList();
    }

    /** Creates {@code release} once what has been flushed to it satisfies {@code ready}. */
    private static final class ReleasingOutputStream extends OutputStream {

        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final Path release;
        private final Predicate<byte[]> ready;
        private boolean released;

        /** Releases once a contentBlockDelta frame is flushed. */
        ReleasingOutputStream(Path release) {
            this(release, flushed -> new String(flushed, StandardCharsets.ISO_8859_1).contains("contentBlockDelta"));
        }

        ReleasingOutputStream(Path release, Predicate<byte[]> ready) {
            this.release = release;
            this.ready = ready;
        }

        @Override
        public void write(int b) {
            bytes.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) {
            bytes.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            if (!released && ready.test(bytes.toByteArray())) {
                released = true;
                Files.writeString(release, "go");
            }
        }
    }
}
