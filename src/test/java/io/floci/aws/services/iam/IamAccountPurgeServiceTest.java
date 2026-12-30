package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurge;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.StorageFactories;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A purged account's access keys are deleted, but Floci still knows whose they were, also after a crash. */
class IamAccountPurgeServiceTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String CLOSED = "111111111111";
    private static final String OPEN = "222222222222";
    private static final String CLOSED_USER_KEY = "AKIACLOSEDUSER000001";
    private static final String CLOSED_SESSION_KEY = "ASIACLOSEDSESSION001";
    private static final String OPEN_USER_KEY = "AKIAOPENUSER00000001";

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void theAccountsKeysAreNoCredentialsButStillNameTheAccount(String mode) {
        EmulatorConfig config = StorageFactories.config(directory, DEFAULT_ACCOUNT);
        StorageFactory first = StorageFactories.open(config, mode);
        IamService iam = iamService(first, config);
        AccountAwareStorageBackend<AccessKey> accessKeys = first.create("iam", "iam-access-keys.json",
                new TypeReference<>() {});
        accessKeys.putForAccount(CLOSED, CLOSED_USER_KEY, new AccessKey(CLOSED_USER_KEY, "secret", "user"));
        accessKeys.putForAccount(OPEN, OPEN_USER_KEY, new AccessKey(OPEN_USER_KEY, "secret", "user"));
        iam.registerLambdaExecutionRoleSession(CLOSED, CLOSED_SESSION_KEY, "secret",
                "arn:aws:iam::" + CLOSED + ":role/function");
        for (String key : List.of(CLOSED_USER_KEY, CLOSED_SESSION_KEY)) {
            assertEquals(Optional.of(CLOSED), iam.resolveAccountId(key));
            assertEquals(Optional.empty(), iam.purgedAccountOf(key));
        }

        first.flushAll();

        accountPurge(iam, first).purge(CLOSED);

        assertOnlyTheClosedAccountsKeysArePurged(iam);
        // A kill: nothing is flushed.
        first.releaseDataDirectory();
        StorageFactory second = StorageFactories.open(config, mode);
        assertOnlyTheClosedAccountsKeysArePurged(iamService(second, config));
        second.shutdownAll();
    }

    private static void assertOnlyTheClosedAccountsKeysArePurged(IamService iam) {
        for (String key : List.of(CLOSED_USER_KEY, CLOSED_SESSION_KEY)) {
            assertEquals(Optional.empty(), iam.resolveAccountId(key), key);
            assertEquals(Optional.of(CLOSED), iam.purgedAccountOf(key), key);
        }
        assertEquals(Optional.of(OPEN), iam.resolveAccountId(OPEN_USER_KEY));
        assertEquals(Optional.empty(), iam.purgedAccountOf(OPEN_USER_KEY));
    }

    private static IamService iamService(StorageFactory storageFactory, EmulatorConfig config) {
        return new IamService(storageFactory, config, new RegionResolver("us-east-1", DEFAULT_ACCOUNT),
                Clock.systemUTC());
    }

    @SuppressWarnings("unchecked")
    private static AccountPurge accountPurge(IamService iam, StorageFactory storageFactory) {
        Instance<AccountPurgeable> purgeables = mock(Instance.class);
        when(purgeables.iterator()).thenAnswer(invocation -> List.<AccountPurgeable>of(iam).iterator());
        return new AccountPurge(purgeables, storageFactory);
    }
}
