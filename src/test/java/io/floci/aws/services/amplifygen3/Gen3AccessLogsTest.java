package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplifygen3.Gen3AccessLogs.Visited;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class Gen3AccessLogsTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "/aws/amplifygen3/shop/production/access-logs";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Visited VISIT = new Visited(Instant.parse("2026-12-28T10:00:00Z"), "id", "127.0.0.1", "curl",
            "GET", "/a", null, "shop.amplify.app", "HTTP/1.1", null, 0, 200, 12, "text/html", 3);

    private final CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
    private final AmplifyGen3Service gen3 = AmplifyGen3TestService.create("000000000000", REGION, logs,
            new MutableClock());
    private final AtomicInteger drawn = new AtomicInteger();
    private final Gen3AccessLogs accessLogs = new Gen3AccessLogs(gen3, logs, drawn::get);

    @BeforeEach
    void createTheApp() {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":"
                + "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/site\"}}";
        gen3.createApp(MAPPER.readTree("{\"AppName\":\"shop\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aVisitInTheSampleIsALineOfTheLog() {
        doThrow(new AwsException("ResourceAlreadyExistsException", "There is one.", 400)).when(logs)
                .createLogStream(anyString(), anyString(), anyString());
        drawn.set(4);

        accessLogs.add("shop", "production", REGION, VISIT);

        ArgumentCaptor<List<Map<String, Object>>> events = ArgumentCaptor.forClass(List.class);
        verify(logs).putLogEvents(eq(GROUP), eq("2026-12-28"), events.capture(), eq(REGION));
        assertEquals(VISIT.at().toEpochMilli(), events.getValue().getFirst().get("timestamp"));
        JsonNode line = MAPPER.readTree((String) events.getValue().getFirst().get("message"));
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/production/CWL",
                line.get("resource_arn").stringValue());
        assertEquals(VISIT.at().toEpochMilli(), line.get("event_timestamp").longValue());
        assertEquals("web", line.get("surface").stringValue());
        assertEquals("/a", line.get("path").stringValue());
        assertEquals(200, line.get("status_code").intValue());
        assertFalse(line.has("referer"));
    }

    @Test
    void theOthersAreNot() {
        drawn.set(5);
        accessLogs.add("shop", "production", REGION, VISIT);
        drawn.set(0);
        accessLogs.add("shop", "preview", REGION, VISIT);

        verify(logs, never()).putLogEvents(any(), any(), any(), any());
    }

    @Test
    void aLogThatIsGoneDoesNotStopTheVisit() {
        doThrow(new AwsException("ResourceNotFoundException", "The log group does not exist.", 400)).when(logs)
                .createLogStream(anyString(), anyString(), anyString());

        accessLogs.add("shop", "production", REGION, VISIT);

        verify(logs, never()).putLogEvents(any(), any(), any(), any());
    }
}
