package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A custom-resource response token and a wait-condition handle token let their holder answer the resource or signal the
 * wait, so neither is logged or put in an error message.
 */
class CustomResourceTokenLogTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void anUnparseableResponseIsLoggedWithoutItsToken() {
        String token = "11111111-2222-3333-4444-555555555555";
        CfnResponseController controller = new CfnResponseController(mock(CustomResourceResponseStore.class), MAPPER);

        List<String> logged = LogCapture.captureFromThisThread(CfnResponseController.class,
                () -> controller.receive(token, "{ not json")).stream().map(LogCapture::formatted).toList();

        assertFalse(logged.isEmpty(), "the failure is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(token)), logged.toString());
    }

    @Test
    void aSignalWithoutAUniqueIdIsLoggedWithoutItsHandleToken() {
        WaitConditionSignals signals = new WaitConditionSignals();
        String token = signals.createHandle("000000000000",
                "arn:aws:cloudformation:us-east-1:000000000000:stack/waits/1/Handle");

        List<String> logged = LogCapture.captureFromThisThread(WaitConditionSignals.class,
                () -> signals.signal(token, MAPPER.createObjectNode().put("Status", "SUCCESS"))).stream()
                .map(LogCapture::formatted).toList();

        assertFalse(logged.isEmpty(), "the refusal is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(token)), logged.toString());
    }

    @Test
    void aSignalToAnUnknownHandleIsLoggedWithoutItsToken() {
        WaitConditionSignals signals = new WaitConditionSignals();
        String token = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";

        List<String> logged = LogCapture.captureFromThisThread(WaitConditionSignals.class,
                () -> signals.signal(token, MAPPER.createObjectNode().put("Status", "SUCCESS"))).stream()
                .map(LogCapture::formatted).toList();

        assertFalse(logged.isEmpty(), "the signal is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(token)), logged.toString());
    }

    @Test
    void aResponseForAnUnknownTokenIsLoggedWithoutIt() {
        String token = "ffffffff-0000-1111-2222-333333333333";
        CustomResourceResponseStore store = new CustomResourceResponseStore(
                new ProviderFrameworkDetector(mock(LambdaService.class)), System::nanoTime, () -> null);

        List<String> logged = LogCapture.captureFromThisThread(CustomResourceResponseStore.class,
                () -> store.complete(token, MAPPER.createObjectNode().put("Status", "SUCCESS"))).stream()
                .map(LogCapture::formatted).toList();

        assertFalse(logged.isEmpty(), "the response is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(token)), logged.toString());
    }

    @Test
    void awaitingAnUnknownTokenDoesNotEchoIt() {
        String token = "66666666-7777-8888-9999-000000000000";
        CustomResourceResponseStore store = new CustomResourceResponseStore(
                new ProviderFrameworkDetector(mock(LambdaService.class)),
                System::nanoTime, () -> null);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> store.await(token, Duration.ofSeconds(1)));

        assertFalse(refused.getMessage().contains(token), refused.getMessage());
    }
}
