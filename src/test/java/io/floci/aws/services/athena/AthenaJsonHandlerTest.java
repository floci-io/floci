package io.floci.aws.services.athena;

import io.floci.aws.core.common.ClientTokens;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.athena.model.QueryExecution;
import io.floci.aws.services.athena.model.QueryExecutionState;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AthenaJsonHandlerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private AthenaService athenaService;
    private AthenaJsonHandler handler;

    @BeforeEach
    void setUp() {
        athenaService = mock(AthenaService.class);
        when(athenaService.startQueryExecution(anyString(), anyString(), any(), any(), anyList())).thenReturn("query-id");
        handler = new AthenaJsonHandler(athenaService, mock(AthenaNamedQueryService.class),
                mock(AthenaPreparedStatements.class), mapper,
                new ClientTokens(new RegionResolver("us-east-1", "000000000000")));
    }

    @Test
    void aQueryIsStartedWithItsExecutionParametersInOrder() throws Exception {
        handler.handle("StartQueryExecution", mapper.readTree(
                "{\"QueryString\": \"SELECT ? AS region, ? AS n\", \"ExecutionParameters\": [\"'eu'\", \"10\"]}"),
                "us-east-1");

        verify(athenaService).startQueryExecution(eq("SELECT ? AS region, ? AS n"), eq("primary"), isNull(),
                isNull(), eq(List.of("'eu'", "10")));
    }

    @Test
    void aQueryWithoutExecutionParametersIsStartedWithNone() throws Exception {
        handler.handle("StartQueryExecution", mapper.readTree("{\"QueryString\": \"SELECT 1\"}"), "us-east-1");

        verify(athenaService).startQueryExecution(eq("SELECT 1"), eq("primary"), isNull(), isNull(), eq(List.of()));
    }

    @Test
    void eachQueryReadKeepsTheStatusItObserved() throws Exception {
        QueryExecution execution = new QueryExecution("query-id", "SELECT 1", "primary", null, null);
        execution.getStatus().setState(QueryExecutionState.RUNNING);
        execution.getStatus().setSubmissionDateTime(Instant.parse("2025-01-10T12:00:00.125Z"));
        when(athenaService.getQueryExecution("us-east-1", "query-id")).thenReturn(execution);
        JsonNode request = mapper.readTree("{\"QueryExecutionId\":\"query-id\"}");
        JsonNode expectedRunning = mapper.readTree(mapper.writeValueAsBytes(execution));

        try (Response running = handler.handle("GetQueryExecution", request, "us-east-1")) {
            execution.getStatus().setState(QueryExecutionState.SUCCEEDED);
            execution.getStatus().setCompletionDateTime(Instant.parse("2025-01-10T12:01:00.375Z"));

            JsonNode sent = mapper.readTree(mapper.writeValueAsBytes(running.getEntity()));
            assertEquals(expectedRunning, sent.path("QueryExecution"));
        }

        try (Response finished = handler.handle("GetQueryExecution", request, "us-east-1")) {
            JsonNode sent = mapper.readTree(mapper.writeValueAsBytes(finished.getEntity()));
            JsonNode status = sent.path("QueryExecution").path("Status");
            assertEquals("SUCCEEDED", status.path("State").stringValue());
            assertTrue(status.path("CompletionDateTime").isNumber());
        }
    }

    @Test
    void aResourceIsUntaggedOfTheKeysTheRequestNames() throws Exception {
        String arn = "arn:aws:athena:us-east-1:000000000000:workgroup/analytics";
        handler.handle("UntagResource", mapper.readTree(
                "{\"ResourceARN\": \"" + arn + "\", \"TagKeys\": [\"Owner\", \"Environment\"]}"), "us-east-1");

        verify(athenaService).untagResource(arn, List.of("Owner", "Environment"));
    }
}
