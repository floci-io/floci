package io.floci.aws.services.account;

import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Map;

/** The opt-in Regions each account enabled, which {@code DescribeRegions} of EC2 reads too. */
@ApplicationScoped
public class AccountRegions implements Resettable {

    private final AccountAwareStorageBackend<Boolean> enabled;

    @Inject
    public AccountRegions(StorageFactory storageFactory) {
        this.enabled = storageFactory.create("account", "account-regions.json",
                new TypeReference<Map<String, Boolean>>() {});
    }

    /** Whether the account can use the Region: one that needs no opt-in, or one it enabled. */
    public boolean isEnabled(String accountId, AwsPartition.Region region) {
        return !region.optIn() || enabled.getForAccount(accountId, region.id()).orElse(false);
    }

    void enable(String accountId, String region) {
        enabled.putForAccount(accountId, region, true);
    }

    void disable(String accountId, String region) {
        enabled.deleteForAccount(accountId, region);
    }

    @Override
    public void clear() {
        enabled.clear();
    }
}
