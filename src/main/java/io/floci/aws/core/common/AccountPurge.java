package io.floci.aws.core.common;

import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;

/** Removes everything Floci keeps for an account: what services keep outside their storage, then the storage. */
@ApplicationScoped
public class AccountPurge {

    private final Instance<AccountPurgeable> purgeables;
    private final StorageFactory storageFactory;

    @Inject
    public AccountPurge(Instance<AccountPurgeable> purgeables, StorageFactory storageFactory) {
        this.purgeables = purgeables;
        this.storageFactory = storageFactory;
    }

    /**
     * Purges {@code accountId}. A service that fails does not keep the others from purging it, but the storage is then
     * left alone and this throws: the records say what is left to remove, so a later call needs them. The storage
     * comes last for the same reason: from the start of its own purge, a store that opens loses the account's
     * records at once.
     */
    public void purge(String accountId) {
        List<RuntimeException> failures = new ArrayList<>();
        for (AccountPurgeable purgeable : purgeables) {
            try {
                purgeable.purgeAccount(accountId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        if (!failures.isEmpty()) {
            IllegalStateException incomplete = new IllegalStateException("Could not purge account " + accountId
                    + " from every service");
            failures.forEach(incomplete::addSuppressed);
            throw incomplete;
        }
        storageFactory.purgeAccount(accountId);
    }
}
