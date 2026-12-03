package io.floci.aws.services.redshiftdata;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.eventbridge.EventBridgeService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedshiftDataEventPublisherTest {

    @Test
    @SuppressWarnings("unchecked")
    void publishesAwsEnvelopeInResourceAccountAndRegion() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        EventBridgeService events = mock(EventBridgeService.class);
        ServiceRegistry registry = mock(ServiceRegistry.class);
        when(registry.isServiceEnabled("events")).thenReturn(true);
        when(events.putEvents(anyList(), anyString(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));
        RedshiftDataEventPublisher publisher = new RedshiftDataEventPublisher(events, mapper, registry);
        RedshiftDataStatementStore.StoredStatement statement = new RedshiftDataStatementStore.StoredStatement();
        statement.id = "statement-id";
        statement.accountId = "111111111111";
        statement.region = "cn-north-1";
        statement.resourceArn = "arn:aws-cn:redshift-serverless:cn-north-1:111111111111:workgroup/group-id";
        statement.principal = "arn:aws-cn:iam::111111111111:role/etl";
        statement.statementName = "etl";
        statement.status = RedshiftDataStatementStore.Status.FINISHED;
        statement.resultRows = 3;
        statement.expiresAt = Instant.parse("2026-10-11T00:00:00Z");
        publisher.publish(statement);
        ArgumentCaptor<List<Map<String, Object>>> entries = ArgumentCaptor.forClass(List.class);
        verify(events).putEvents(entries.capture(), eq("cn-north-1"), eq("111111111111"));
        Map<String, Object> entry = entries.getValue().getFirst();
        assertEquals("aws.redshift-data", entry.get("Source"));
        assertEquals("Redshift Data Statement Status Change", entry.get("DetailType"));
        assertEquals(statement.resourceArn, mapper.valueToTree(entry.get("Resources")).get(0).asString());
        ObjectNode detail = (ObjectNode) mapper.readTree((String) entry.get("Detail"));
        assertEquals("FINISHED", detail.path("state").asString());
        assertEquals(3, detail.path("rows").asInt());
        assertEquals(statement.principal, detail.path("principal").asString());
        assertEquals(statement.expiresAt.getEpochSecond(), detail.path("expireAt").asLong());
        assertEquals(statement.id.hashCode() & Integer.MAX_VALUE, detail.path("redshiftQueryId").asLong());
    }

    @Test
    void rejectedEntriesAndRefusalsDoNotFailSqlCompletion() {
        EventBridgeService events = mock(EventBridgeService.class);
        ServiceRegistry registry = mock(ServiceRegistry.class);
        when(registry.isServiceEnabled("events")).thenReturn(true);
        RedshiftDataEventPublisher publisher = new RedshiftDataEventPublisher(events, JacksonConfig.jsonMapper(), registry);
        RedshiftDataStatementStore.StoredStatement statement = new RedshiftDataStatementStore.StoredStatement();
        statement.id = "id";
        statement.accountId = "111111111111";
        statement.region = "us-east-1";
        statement.status = RedshiftDataStatementStore.Status.FAILED;
        statement.expiresAt = Instant.now();
        when(events.putEvents(anyList(), anyString(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(1, List.of(Map.of("ErrorCode", "InternalFailure"))))
                .thenThrow(new AwsException("InvalidEventPatternException", "refused", 400))
                .thenThrow(new IllegalStateException("programming error"));
        assertDoesNotThrow(() -> publisher.publish(statement));
        assertDoesNotThrow(() -> publisher.publish(statement));
        assertThrows(IllegalStateException.class, () -> publisher.publish(statement));
    }

    @Test
    void aDisabledEventBridgeDropsTheEventWithoutFailing() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().eventbridge().enabled()).thenReturn(false);
        ServiceRegistry registry = new ServiceRegistry(new ResolvedServiceCatalog(config));
        EventBridgeService events = mock(EventBridgeService.class);
        RedshiftDataEventPublisher publisher = new RedshiftDataEventPublisher(events, JacksonConfig.jsonMapper(), registry);
        RedshiftDataStatementStore.StoredStatement statement = new RedshiftDataStatementStore.StoredStatement();
        statement.id = "id";
        statement.accountId = "111111111111";
        statement.region = "us-east-1";
        statement.status = RedshiftDataStatementStore.Status.FINISHED;
        statement.expiresAt = Instant.now();

        assertDoesNotThrow(() -> publisher.publish(statement));

        verifyNoInteractions(events);
    }
}
