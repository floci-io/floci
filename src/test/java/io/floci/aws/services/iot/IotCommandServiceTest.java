package io.floci.aws.services.iot;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** The behaviour of commands and executions that depends on time passing. */
class IotCommandServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TARGET = "arn:aws:iot:us-east-1:000000000000:client/device-1";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final MovableClock clock = new MovableClock();
    private final IotCommandService service = new IotCommandService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            mock(IotService.class), new RegionResolver(REGION, ACCOUNT), clock);

    @Test
    void anExecutionTimesOutAfterTenSecondsAndStaysUndeletable() throws Exception {
        String executionId = start(createCommand("reboot"), "{}");

        clock.advance(Duration.ofSeconds(9));
        assertEquals("CREATED", service.status(service.getCommandExecution(executionId, TARGET, REGION)));

        clock.advance(Duration.ofSeconds(1));
        assertEquals("TIMED_OUT", service.status(service.getCommandExecution(executionId, TARGET, REGION)));
        assertEquals(Instant.parse("2026-06-01T00:00:10Z"),
                service.timedOutAt(service.getCommandExecution(executionId, TARGET, REGION)).orElseThrow());
        assertEquals(1, service.listCommandExecutions(json("""
                {"status": "TIMED_OUT", "startedTimeFilter": {"after": "2026-01-01T00:00"}}
                """), null, null, REGION).items().size());
        assertEquals(0, service.listCommandExecutions(json("""
                {"completedTimeFilter": {"after": "2026-01-01T00:00"}}
                """), null, null, REGION).items().size());
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.deleteCommandExecution(executionId, TARGET, REGION)).getErrorCode());
    }

    @Test
    void aReusedClientTokenReturnsTheSameExecutionUnlessTheRequestChanged() throws Exception {
        String arn = createCommand("ping");
        String first = start(arn, "{\"clientToken\": \"token\"}");

        assertEquals(first, start(arn, "{\"clientToken\": \"token\"}"));
        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> start(arn, "{\"clientToken\": \"token\", \"executionTimeoutSeconds\": 60}")).getErrorCode());
    }

    @Test
    void aDeletedCommandStaysPendingForTwelveHours() throws Exception {
        createCommand("old");

        assertEquals(202, service.deleteCommand("old", REGION));
        clock.advance(Duration.ofHours(11));
        assertEquals("ConflictException",
                assertThrows(AwsException.class, () -> createCommand("old")).getErrorCode());
        clock.advance(Duration.ofHours(1));
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.getCommand("old", REGION)).getErrorCode());
        createCommand("old");
    }

    @Test
    void aCommandDeprecatedForTwelveHoursIsDeletedAtOnce() throws Exception {
        createCommand("stale");
        service.updateCommand("stale", json("{\"deprecated\": true}"), REGION);
        clock.advance(Duration.ofHours(12));

        assertEquals(204, service.deleteCommand("stale", REGION));
        assertEquals(204, service.deleteCommand("stale", REGION));
    }

    private String createCommand(String commandId) throws Exception {
        return service.createCommand(commandId, json("{\"payload\": {\"content\": \"e30=\"}}"), REGION)
                .getCommandArn();
    }

    private String start(String commandArn, String extra) throws Exception {
        String body = "{\"commandArn\": \"" + commandArn + "\", \"targetArn\": \"" + TARGET + "\""
                + ("{}".equals(extra) ? "}" : ", " + extra.substring(1));
        return service.startCommandExecution(json(body), ACCOUNT, REGION);
    }

    private JsonNode json(String body) throws Exception {
        return objectMapper.readTree(body);
    }

    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-06-01T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
