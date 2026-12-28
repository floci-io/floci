package io.floci.aws.services.textract;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.textract.model.Adapter;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AdapterServiceTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final MutableClock clock = new MutableClock();
    private final AdapterService adapters = new AdapterService(new InMemoryStorageFactory(ACCOUNT),
            new RegionResolver(REGION, ACCOUNT), clock);

    @Test
    void concurrentCreatesWithOneTokenMakeOneAdapter() throws Exception {
        List<Future<String>> created = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) {
                created.add(pool.submit(() -> adapters.create(request("one"), "token", REGION).id()));
            }
        }
        Set<String> ids = new HashSet<>();
        for (Future<String> id : created) {
            ids.add(id.get());
        }
        assertEquals(1, ids.size());
        assertEquals(1, list(null, null, null, null).items().size());
    }

    @Test
    void aTokenComparesWithTheRequestThatMadeTheAdapterAndIsFreeOnceItIsDeleted() {
        Adapter first = adapters.create(request("one"), "token", REGION);
        adapters.update(first.id(), "renamed", null, null, REGION);

        assertEquals(first.id(), adapters.create(request("one"), "token", REGION).id());
        refused("ValidationException", "ClientRequestToken already sent with different parameters.",
                () -> adapters.create(request("renamed"), "token", REGION));

        assertNotEquals(first.id(), adapters.create(request("one"), "token", "eu-west-1").id());
        adapters.delete(first.id(), REGION);
        assertNotEquals(first.id(), adapters.create(request("renamed"), "token", REGION).id());
    }

    @Test
    void aRegionHoldsTenAdapters() {
        IntStream.range(0, 10).forEach(i -> adapters.create(request("adapter-" + i), "token-" + i, REGION));

        refused("ServiceQuotaExceededException", "An account can have at most 10 adapters in a Region.",
                () -> adapters.create(request("eleventh"), null, REGION));
        assertEquals("adapter-3", adapters.create(request("adapter-3"), "token-3", REGION).name());
        assertEquals("elsewhere", adapters.create(request("elsewhere"), null, "eu-west-1").name());
    }

    @Test
    void onlyQueriesIsAFeatureTypeOfAdapters() {
        for (List<String> types : List.of(List.<String>of(), List.of("TABLES"), List.of("QUERIES", "FORMS"))) {
            refused("InvalidParameterException", "Request has invalid parameters", () -> adapters.create(
                    new Adapter.Creation("one", null, null, types, Map.of()), null, REGION));
        }
        assertEquals(List.of(), list(null, null, null, null).items());
    }

    @Test
    void aNameIsOfOneAdapterInARegion() {
        Adapter first = adapters.create(request("one"), null, REGION);
        Adapter second = adapters.create(
                new Adapter.Creation("two", null, null, List.of("QUERIES", "QUERIES"), Map.of()), null, REGION);

        refused("ConflictException", "Adapter name already exists.",
                () -> adapters.create(request("one"), null, REGION));
        refused("ConflictException", "Adapter name already exists.",
                () -> adapters.update(second.id(), "one", "changed", null, REGION));
        assertEquals(second, adapters.get(second.id(), REGION));
        assertEquals("changed", adapters.update(first.id(), "one", "changed", null, REGION).description());
        assertEquals("one", adapters.create(request("one"), null, "eu-west-1").name());
        adapters.delete(first.id(), REGION);
        assertEquals("one", adapters.create(request("one"), null, REGION).name());
    }

    @Test
    void anUpdateChangesWhatItNamesAndNeedsSomething() {
        Adapter adapter = adapters.create(request("one"), null, REGION);

        refused("InvalidParameterException", "Request has invalid parameters",
                () -> adapters.update(adapter.id(), null, null, null, REGION));
        assertEquals(adapter, adapters.get(adapter.id(), REGION));

        Adapter updated = adapters.update(adapter.id(), null, null, "ENABLED", REGION);
        assertEquals("one", updated.name());
        assertEquals("for tests", updated.description());
        assertEquals("ENABLED", updated.autoUpdate());
        assertEquals(updated, adapters.get(adapter.id(), REGION));
    }

    @Test
    void aListingIsBoundedByCreationTime() {
        List<Instant> created = new ArrayList<>();
        for (String name : List.of("first", "second", "third")) {
            created.add(adapters.create(request(name), null, REGION).createdAt());
            clock.advance(Duration.ofMinutes(1));
        }

        assertEquals(Set.of("second", "third"), names(list(created.get(0), null, null, null)));
        assertEquals(Set.of("first"), names(list(null, created.get(1), null, null)));
        assertEquals(Set.of("second"), names(list(created.get(0), created.get(2), null, null)));
        refused("ValidationException", "Request has invalid time range.",
                () -> list(created.get(1), created.get(0), null, null));
    }

    @Test
    void aPageTokenServesOnlyTheListingItCameFrom() {
        List<String> ids = IntStream.range(0, 3)
                .mapToObj(i -> adapters.create(request("adapter-" + i), null, REGION).id()).toList();
        PaginatedResult<Adapter> first = list(null, null, 2, null);
        PaginatedResult<Adapter> second = list(null, null, 2, first.nextToken());

        assertEquals(2, first.items().size());
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        Set<String> seen = new HashSet<>();
        first.items().forEach(adapter -> seen.add(adapter.id()));
        second.items().forEach(adapter -> seen.add(adapter.id()));
        assertEquals(Set.copyOf(ids), seen);

        refused("InvalidParameterException", "Request has invalid parameters",
                () -> list(null, clock.instant().plusSeconds(1), 2, first.nextToken()));
        refused("InvalidParameterException", "Request has invalid parameters",
                () -> adapters.list(null, null, 2, first.nextToken(), "eu-west-1"));
        refused("InvalidParameterException", "Request has invalid parameters",
                () -> list(null, null, 2, "sim2real"));
    }

    @Test
    void tagsAreMergedUpToFiftyAndReadByArn() {
        Adapter adapter = adapters.create(request("one"), null, REGION);
        Map<String, String> many = IntStream.range(0, 50).boxed()
                .collect(Collectors.toMap(i -> "key-" + i, i -> "value"));

        adapters.tag(adapter.arn(), many, REGION);
        refused("ServiceQuotaExceededException", "A resource can have at most 50 tags.",
                () -> adapters.tag(adapter.arn(), Map.of("one-more", "value"), REGION));
        assertEquals(many, adapters.tags(adapter.arn(), REGION));
        assertEquals(many, adapters.storedTags(adapter.arn()));

        adapters.untag(adapter.arn(), List.copyOf(many.keySet()), REGION);
        assertEquals(Map.of(), adapters.tags(adapter.arn(), REGION));
    }

    @Test
    void anArnThatIsNotTheCallersAdapterHasNoTags() {
        Adapter adapter = adapters.create(request("one"), null, REGION);
        for (String arn : List.of(adapter.arn().replace(ACCOUNT, "111111111111"), adapter.arn() + "/versions/1",
                adapter.arn().replace(REGION, "eu-west-1"), adapter.arn().replace("arn:aws:", "arn:aws-cn:"))) {
            refused("ResourceNotFoundException", "Adapter Id not found", () -> adapters.tags(arn, REGION));
            assertEquals(Map.of(), adapters.storedTags(arn));
        }
        refused("InvalidParameterException", "Request has invalid parameters", () -> adapters.tags("adapter", REGION));
        assertEquals(Map.of(), adapters.storedTags("adapter"));
    }

    @Test
    void tagsAreReadInARegionOnlyTheDeploymentsPartitionKnows() {
        AdapterService elsewhere = new AdapterService(new InMemoryStorageFactory(ACCOUNT),
                new RegionResolver("local-1", ACCOUNT, "aws-cn"), clock);
        Adapter adapter = elsewhere.create(request("one"), null, "local-1");

        elsewhere.tag(adapter.arn(), Map.of("team", "blue"), "local-1");

        assertEquals("aws-cn", AwsArnUtils.parse(adapter.arn()).partition());
        assertEquals(Map.of("team", "blue"), elsewhere.storedTags(adapter.arn()));
    }

    private PaginatedResult<Adapter> list(Instant after, Instant before, Integer maxResults, String token) {
        return adapters.list(after, before, maxResults, token, REGION);
    }

    private static Set<String> names(PaginatedResult<Adapter> page) {
        return page.items().stream().map(Adapter::name).collect(Collectors.toSet());
    }

    private static Adapter.Creation request(String name) {
        return new Adapter.Creation(name, "for tests", null, List.of("QUERIES"), Map.of());
    }

    private static void refused(String code, String message, Runnable call) {
        AwsException e = assertThrows(AwsException.class, call::run);
        assertEquals(code, e.getErrorCode());
        assertEquals(message, e.getMessage());
    }
}
