package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudWatchLogsGroupPageSortTest {

    @Test
    void aLargePageStaysWithinOneSortsNameReadBudget() {
        AtomicInteger nameReads = new AtomicInteger();
        List<LogGroup> groups = new ArrayList<>();
        for (int i = 999; i >= 0; i--) {
            LogGroup group = new LogGroup() {
                @Override
                public String getLogGroupName() {
                    nameReads.incrementAndGet();
                    return super.getLogGroupName();
                }
            };
            group.setLogGroupName(String.format("group-%03d", i));
            groups.add(group);
        }
        InMemoryStorage<String, LogGroup> groupStore = new InMemoryStorage<>() {
            @Override
            public List<LogGroup> scan(Predicate<String> keyFilter) {
                return new ArrayList<>(groups);
            }
        };
        CloudWatchLogsHandlerTestSupport.Fixture fixture = CloudWatchLogsHandlerTestSupport.create(groupStore);
        CloudWatchLogsService service = fixture.service();
        CloudWatchLogsHandler handler = fixture.handler();
        ObjectMapper mapper = fixture.mapper();
        List<Integer> measurements = new ArrayList<>();
        for (int sample = 0; sample < 3; sample++) {
            nameReads.set(0);
            try (Response response = handler.handle("DescribeLogGroups", mapper.createObjectNode(), "us-east-1")) {
                ObjectNode entity = (ObjectNode) response.getEntity();
                assertEquals(50, entity.path("logGroups").size());
                assertEquals("group-000", entity.path("logGroups").get(0).path("logGroupName").asString());
                assertEquals("group-049", entity.path("logGroups").get(49).path("logGroupName").asString());
                assertTrue(entity.has("nextToken"));
            }
            measurements.add(nameReads.get());
        }
        // A single TimSort run over 1000 reverse-ordered names takes about 2000 reads; allow page rendering too.
        assertTrue(measurements.stream().allMatch(reads -> reads < 3000),
                "Redundant full-list sorting exceeds the name-read budget: " + measurements);
        List<LogGroup> unpaged = service.describeLogGroups(null, "us-east-1");
        assertEquals("group-000", unpaged.getFirst().getLogGroupName());
        assertEquals("group-999", unpaged.getLast().getLogGroupName());
    }
}
