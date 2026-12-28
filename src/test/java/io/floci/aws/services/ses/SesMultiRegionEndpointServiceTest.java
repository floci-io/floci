package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.ses.model.MultiRegionEndpoint;
import io.floci.aws.services.ses.model.Tag;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SesMultiRegionEndpointServiceTest {

    private static final String REGION = "us-west-2";
    private static final Instant NOW = Instant.parse("2026-12-27T12:00:00Z");

    private final SesMultiRegionEndpointService service = new SesMultiRegionEndpointService(
            new InMemoryStorage<>(), Clock.fixed(NOW, ZoneOffset.UTC), new SecureRandom());

    @Test
    void createKeepsTheEndpointInItsPrimaryRegion() {
        MultiRegionEndpoint created = create("orders", "us-east-1");

        assertTrue(created.endpointId().matches("[a-z0-9]{8}\\.[a-z0-9]{3}"), created.endpointId());
        assertEquals(List.of("us-east-1", REGION), created.regions());
        assertEquals(NOW, created.createdTimestamp());
        assertEquals(created, service.get("orders", REGION));
        assertRefused("NotFoundException", null, () -> service.get("orders", "us-east-1"));
    }

    @Test
    void createRefusesATakenNameAndRoutesThatAreNotOneOtherRegion() {
        create("orders", "us-east-1");

        assertRefused("AlreadyExistsException", "Endpoint already exists.", () -> create("orders", "eu-west-1"));
        assertRefused("BadRequestException", "Number of routes must be equal to 1.",
                () -> service.create("other", List.of(REGION, "eu-west-1"), null, REGION));
        assertRefused("BadRequestException", "Number of routes must be equal to 1.",
                () -> service.create("other", List.of(), null, REGION));
        assertRefused("BadRequestException", "The secondary region must be different from the primary region.",
                () -> create("other", REGION));
        assertRefused("BadRequestException", "Invalid secondary region mars-1.", () -> create("other", "mars-1"));
        assertRefused("BadRequestException", "Invalid secondary region cn-north-1.",
                () -> create("other", "cn-north-1"));
        assertEquals(List.of("us-east-1", REGION), service.get("orders", REGION).regions());
    }

    @Test
    void sendRegionIsTheEndpointsPrimaryRegionUntilItIsDeleted() {
        String endpointId = create("orders", "us-east-1").endpointId();
        service.create("orders", List.of(REGION), null, "eu-west-1");

        assertEquals(REGION, service.sendRegion(endpointId));
        service.delete("orders", REGION);
        assertRefused("NotFoundException", "Endpoint does not exist.", () -> service.sendRegion(endpointId));
        assertRefused("NotFoundException", "Endpoint does not exist.", () -> service.delete("orders", REGION));
        assertEquals("eu-west-1", service.get("orders", "eu-west-1").primaryRegion());
    }

    @Test
    void listPagesByNameWithinTheRegion() {
        create("b", "us-east-1");
        create("a", "us-east-1");
        create("c", "us-east-1");
        service.create("d", List.of(REGION), null, "eu-west-1");

        PaginatedResult<MultiRegionEndpoint> first = service.list(REGION, 2, null);
        assertEquals(List.of("a", "b"), names(first));
        PaginatedResult<MultiRegionEndpoint> second = service.list(REGION, 2, first.nextToken());
        assertEquals(List.of("c"), names(second));
        assertRefused("BadRequestException", "Invalid NextToken.",
                () -> service.list("eu-west-1", 2, first.nextToken()));
    }

    @Test
    void tagsMergeAndAreRemovedByKey() {
        service.create("orders", List.of("us-east-1"), List.of(new Tag("team", "a"), new Tag("env", "dev")), REGION);

        service.tag("orders", REGION, List.of(new Tag("env", "prod")));
        service.untag("orders", REGION, List.of("team", "missing"));

        assertEquals(List.of(new Tag("env", "prod")), service.listTags("orders", REGION));
        assertRefused("NotFoundException", "No MultiRegionEndpoint present with name: none",
                () -> service.tag("none", REGION, List.of()));
    }

    private MultiRegionEndpoint create(String name, String secondary) {
        return service.create(name, List.of(secondary), null, REGION);
    }

    private static List<String> names(PaginatedResult<MultiRegionEndpoint> page) {
        return page.items().stream().map(MultiRegionEndpoint::endpointName).toList();
    }

    private static void assertRefused(String code, String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals(code, refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }
}
