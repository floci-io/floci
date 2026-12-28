package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CostAllocationTagServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String QUEUE = "arn:aws:sqs:eu-west-1:" + ACCOUNT + ":queue";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final ResourceGroupsTaggingService tagging = new ResourceGroupsTaggingService(storage,
            new RegionResolver("eu-west-1", ACCOUNT));
    private final CostAllocationTagService service = new CostAllocationTagService(storage, tagging, mapper,
            clock("2026-12-15T10:00:00.5Z"));

    @BeforeEach
    void tagAResource() {
        tagging.tagResources(List.of(QUEUE), Map.of("team", "data", "aws:made", "x", "env", "prod"), "eu-west-1");
    }

    @Test
    void aKeyIsInactiveUntilActivatedAndOutlivesTheResourcesThatCarriedIt() {
        JsonNode tag = list("{'TagKeys':['team']}").get(0);
        assertEquals("UserDefined", tag.path("Type").asString());
        assertEquals("Inactive", tag.path("Status").asString());
        assertEquals("2026-12-01T00:00:00Z", tag.path("LastUsedDate").asString());
        assertFalse(tag.has("LastUpdatedDate"));

        assertEquals("[]", update("team", "Active", "env", "Inactive").toString());
        assertEquals("2026-12-15T10:00:00Z", list("{'Status':'Active'}").get(0).path("LastUpdatedDate").asString());
        assertFalse(list("{'TagKeys':['env']}").get(0).has("LastUpdatedDate"));
        assertEquals(List.of("aws:made"), keys("{'Type':'AWSGenerated'}"));

        tagging.deleteResources(List.of(QUEUE), "eu-west-1");
        assertEquals(List.of("team"), keys("{}"));
        assertEquals("2026-12-01T00:00:00Z", list("{}").get(0).path("LastUsedDate").asString());
    }

    @Test
    void theLastMonthAKeyWasSeenInOutlivesTheResourceThatCarriedIt() {
        update("team", "Active");
        CostAllocationTagService later = new CostAllocationTagService(storage, tagging, mapper,
                clock("2027-01-10T00:00:00Z"));
        later.list(json("{}"));
        tagging.deleteResources(List.of(QUEUE), "eu-west-1");
        assertEquals("2027-01-01T00:00:00Z",
                later.list(json("{}")).path("CostAllocationTags").get(0).path("LastUsedDate").asString());
    }

    @Test
    void missingKeysAreReportedAndARequestWithNoneExistingIsRefused() {
        assertEquals("[{\"TagKey\":\"gone\",\"Code\":\"404\",\"Message\":\"tag key missing\"}]",
                update("gone", "Active", "team", "Active").toString());
        assertEquals(List.of("team"), keys("{'Status':'Active'}"));
        assertRefused("ValidationException", "None of the tag keys exist: gone", () -> update("gone", "Active"));
        assertRefused("ValidationException", "CostAllocationTagsStatus lists the tag key 'env' more than once.",
                () -> update("env", "Active", "env", "Active"));
        assertEquals(List.of("team"), keys("{'Status':'Active'}"));
        assertRefused("ValidationException", "TagKeys lists the tag key 'env' more than once.",
                () -> list("{'TagKeys':['env','env']}"));
    }

    @Test
    void anAccountHasFiveHundredActiveKeys() {
        for (int batch = 0; batch < 25; batch++) {
            int from = batch * 20;
            Map<String, String> tags = IntStream.range(from, from + 20).boxed()
                    .collect(Collectors.toMap(index -> "key" + index, index -> "v"));
            tagging.tagResources(List.of(QUEUE + batch), tags, "eu-west-1");
            update(tags.keySet().stream().flatMap(key -> List.of(key, "Active").stream()).toArray(String[]::new));
        }
        assertRefused("ValidationException",
                "The account's limit of 500 active cost allocation tag keys would be exceeded.",
                () -> update("team", "Active", "key0", "Inactive", "env", "Active"));
        assertEquals(500, list("{'Status':'Active','MaxResults':1000}").size());
        assertEquals("[]", update("team", "Active", "key0", "Inactive").toString());
    }

    @Test
    void aPageTokenIsForTheListingThatGaveIt() {
        JsonNode first = service.list(json("{'MaxResults':2}"));
        String token = first.path("NextToken").asString();
        assertEquals(2, first.path("CostAllocationTags").size());
        assertEquals(List.of("team"), keys("{'MaxResults':2,'NextToken':'" + token + "'}"));
        assertRefused("InvalidNextTokenException", "The NextToken is not valid.",
                () -> list("{'Status':'Inactive','NextToken':'" + token + "'}"));
    }

    private static Clock clock(String now) {
        return Clock.fixed(Instant.parse(now), ZoneOffset.UTC);
    }

    private JsonNode update(String... keysAndStatuses) {
        String entries = IntStream.range(0, keysAndStatuses.length / 2).mapToObj(index -> "{'TagKey':'"
                + keysAndStatuses[2 * index] + "','Status':'" + keysAndStatuses[2 * index + 1] + "'}")
                .collect(Collectors.joining(","));
        return service.updateStatus(json("{'CostAllocationTagsStatus':[" + entries + "]}")).path("Errors");
    }

    private JsonNode list(String request) {
        return service.list(json(request)).path("CostAllocationTags");
    }

    private List<String> keys(String request) {
        return list(request).valueStream().map(tag -> tag.path("TagKey").asString()).toList();
    }

    private JsonNode json(String text) {
        return mapper.readTree(text.replace("'", "\""));
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals(code, refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
    }
}
