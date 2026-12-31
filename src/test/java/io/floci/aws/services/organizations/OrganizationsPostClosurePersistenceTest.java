package io.floci.aws.services.organizations;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurge;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.organizations.model.OrganizationAccount;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The end of a post-closure period across restarts of Floci, on stored data: the time an account was closed is kept,
 * the account stays permanently closed, the records of the other accounts are kept, and a store that was not open
 * when the period ended loses the closed account's records when it opens. The placement listeners hear of the
 * account leaving.
 */
class OrganizationsPostClosurePersistenceTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};
    private static final String MANAGEMENT_ACCOUNT = "100000000001";
    private static final int POST_CLOSURE_PERIOD_DAYS = 90;

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void theAccountStaysClosedAndTheOtherAccountsKeepTheirRecordsAcrossRestarts(String mode) {
        EmulatorConfig config = config();

        StorageFactory first = StorageFactories.open(config, mode);
        OrganizationsService service = service(first, config, List.of());
        service.createOrganization(MANAGEMENT_ACCOUNT, "ALL");
        String closed = service.createAccount(MANAGEMENT_ACCOUNT, "closed@example.com", "Closed", null, false)
                .getAccountId();
        String open = service.createAccount(MANAGEMENT_ACCOUNT, "open@example.com", "Open", null, false)
                .getAccountId();
        for (String fileName : Set.of("iam-access-keys.json", "sqs-queues.json")) {
            AccountAwareStorageBackend<String> store = first.create("svc", fileName, TYPE);
            store.putForAccount(closed, "record", "of the closed account");
            store.putForAccount(open, "record", "of the open account");
        }
        service.closeAccount(MANAGEMENT_ACCOUNT, closed);
        Instant closedAt = service.describeAccount(MANAGEMENT_ACCOUNT, closed).getClosedTimestamp();
        first.shutdownAll();

        // The period ends in a run in which no service has opened its stores yet.
        StorageFactory second = StorageFactories.open(config, mode);
        List<String> placementChanges = new ArrayList<>();
        service = service(second, config, List.of((management, account) -> placementChanges.add(account)));
        assertEquals(closedAt, service.describeAccount(MANAGEMENT_ACCOUNT, closed).getClosedTimestamp());
        service.endPostClosurePeriods(closedAt.plus(Duration.ofDays(POST_CLOSURE_PERIOD_DAYS)));
        assertEquals(List.of(closed), placementChanges, "the listeners hear that the account has left");
        second.shutdownAll();

        StorageFactory third = StorageFactories.open(config, mode);
        service = service(third, config, List.of());
        assertTrue(service.isClosed(closed), "its credentials stay refused");
        assertFalse(service.isClosed(open));
        assertEquals(Set.of(MANAGEMENT_ACCOUNT, open), Set.copyOf(service.listAccounts(MANAGEMENT_ACCOUNT).stream()
                .map(OrganizationAccount::getId).toList()));
        for (String fileName : Set.of("iam-access-keys.json", "sqs-queues.json")) {
            AccountAwareStorageBackend<String> store = third.create("svc", fileName, TYPE);
            assertEquals(Set.of(), store.keysIn(closed), fileName);
            assertEquals(Optional.of("of the open account"), store.getForAccount(open, "record"), fileName);
        }
        third.shutdownAll();
    }

    private EmulatorConfig config() {
        EmulatorConfig config = StorageFactories.config(directory, MANAGEMENT_ACCOUNT);
        when(config.services().organizations().managementAccountEmail()).thenReturn(Optional.empty());
        when(config.services().organizations().postClosurePeriodDays()).thenReturn(POST_CLOSURE_PERIOD_DAYS);
        return config;
    }

    @SuppressWarnings("unchecked")
    private static OrganizationsService service(StorageFactory storageFactory, EmulatorConfig config,
                                                List<AccountPlacementListener> placementListeners) {
        Instance<AccountPlacementListener> listeners = mock(Instance.class);
        when(listeners.iterator()).thenAnswer(invocation -> placementListeners.iterator());
        Instance<AccountPurgeable> purgeables = mock(Instance.class);
        when(purgeables.iterator()).thenReturn(Collections.emptyIterator());
        return new OrganizationsService(storageFactory, JacksonConfig.jsonMapper(), config,
                new RegionResolver("us-east-1", MANAGEMENT_ACCOUNT), AccountAccessRoleProvisioner.NOOP, listeners,
                new AccountPurge(purgeables, storageFactory));
    }
}
