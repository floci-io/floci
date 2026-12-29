package io.floci.aws.services.amazonmq;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationService.Reservation;
import io.floci.aws.services.amazonmq.model.MqConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

class AmazonMqConfigurationServiceTest {

    private static final String ACCOUNT = "000000000000";

    private AmazonMqConfigurationService service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = Mockito.mock(StorageFactory.class);
        when(storageFactory.create(Mockito.anyString(), Mockito.anyString(), Mockito.any()))
                .thenReturn(AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new AmazonMqConfigurationService(storageFactory, new RegionResolver("us-east-1", ACCOUNT),
                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void aConfigurationABrokerIsBeingCreatedWithIsNotDeletedUntilEveryReservationEnds() {
        String id = create("3.13");
        Reservation first = service.reserve(Map.of("id", id), "3.13");
        try (Reservation second = service.reserve(Map.of("id", id, "revision", 1), "3.13")) {
            assertEquals(Map.of("id", id, "revision", 1), second.reference());
            first.close();
            assertRefused("ConflictException", () -> service.delete(id, held -> false));
        }
        assertRefused("ConflictException", () -> service.delete(id, id::equals));
        service.delete(id, held -> false);
        assertRefused("NotFoundException", () -> service.describe(id));
    }

    @Test
    void sectionsAreRefusedForARabbitMq3BrokerOnly() {
        String id = create("4.2");
        service.update(id, encoded("{{m7g.large.1}}\nvhost_max = 5\n{{m7g.large.1}}"), null);
        assertRefused("BadRequestException", () -> service.reserve(Map.of("id", id), "3.13"));
        service.reserve(Map.of("id", id, "revision", 1), "3.13").close();
        service.reserve(Map.of("id", id), "4.2").close();
        service.delete(id, held -> false);
    }

    @Test
    void aConfigurationHasAtMostThreeHundredRevisions() {
        String id = create("3.13");
        String data = encoded("heartbeat = 60");
        for (int revision = 2; revision <= 300; revision++) {
            service.update(id, data, null);
        }
        assertRefused("BadRequestException", () -> service.update(id, data, null));
        assertEquals(300, service.describe(id).latest().revision());
    }

    private String create(String version) {
        MqConfiguration created = service.create("orders", "RABBITMQ", version, null, Map.of());
        return created.id();
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertRefused(String code, Runnable call) {
        assertEquals(code, assertThrows(AwsException.class, call::run).getErrorCode());
    }
}
