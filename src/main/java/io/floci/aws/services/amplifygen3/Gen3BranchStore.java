package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.stream.Stream;

/**
 * The branches of the environments. Deleting one removes its database too, in the background. A database that could not
 * be removed is remembered, and removed when Floci starts again.
 */
@ApplicationScoped
public class Gen3BranchStore implements AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(Gen3BranchStore.class);

    private final AccountAwareStorageBackend<Gen3Branch> branches;
    /** Deleted branches whose database is still to be removed, by their ID. */
    private final AccountAwareStorageBackend<Gen3Branch> removing;
    private final Gen3Databases databases;
    private final Executor background;

    @Inject
    public Gen3BranchStore(StorageFactory storageFactory, Gen3Databases databases) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-branches.json",
                        new TypeReference<Map<String, Gen3Branch>>() {}),
                storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-removed-branches.json",
                        new TypeReference<Map<String, Gen3Branch>>() {}), databases,
                task -> Thread.ofVirtual().start(task));
    }

    Gen3BranchStore(AccountAwareStorageBackend<Gen3Branch> branches, AccountAwareStorageBackend<Gen3Branch> removing,
                    Gen3Databases databases, Executor background) {
        this.branches = branches;
        this.removing = removing;
        this.databases = databases;
        this.background = background;
        failInterrupted();
        all(removing).forEach(branch -> background.execute(() -> remove(branch)));
    }

    /** A branch whose creation a restart interrupted. The next deployment to it tries again. */
    private void failInterrupted() {
        for (AccountEntry<Gen3Branch> entry : branches.scanAllAccountEntries(key -> true)) {
            if (Gen3Branch.CREATING.equals(entry.value().status())) {
                branches.putForAccount(entry.accountId(), entry.key(),
                        entry.value().as(Gen3Branch.FAILED_TO_CREATE));
            }
        }
    }

    List<Gen3Branch> ofEnvironment(String region, String appName, String environmentName) {
        return branches.scan(key -> key.startsWith(key(region, appName, environmentName, "")));
    }

    Optional<Gen3Branch> find(String region, String appName, String environmentName, String name) {
        return branches.get(key(region, appName, environmentName, name));
    }

    Optional<Gen3Branch> byArn(String region, String arn) {
        return branches.scan(key -> key.startsWith(region + "/")).stream()
                .filter(branch -> branch.arn().equals(arn)).findFirst();
    }

    /** The branch whose backend has a host name. */
    Optional<Gen3Branch> inAnyAccount(String id) {
        return all(branches).stream().filter(branch -> branch.id().equals(id)).findFirst();
    }

    /** {@code branch} as it is stored now, or empty when it was deleted, even if another has its name. */
    Optional<Gen3Branch> current(Gen3Branch branch) {
        return find(branch.region(), branch.appName(), branch.environmentName(), branch.name())
                .filter(found -> found.id().equals(branch.id()));
    }

    void put(Gen3Branch branch) {
        branches.put(key(branch), branch);
    }

    /** Deletes the branch, and in the background its database, which can take a while. */
    void delete(Gen3Branch branch) {
        removing.putForAccount(branch.accountId(), branch.id(), branch);
        branches.delete(key(branch));
        background.execute(() -> remove(branch));
    }

    void deleteOfEnvironment(String region, String appName, String environmentName) {
        ofEnvironment(region, appName, environmentName).forEach(this::delete);
    }

    void deleteOfApp(String region, String appName) {
        String prefix = region + "/" + appName + "/";
        branches.scan(key -> key.startsWith(prefix)).forEach(this::delete);
    }

    /** Removes every database, for a reset, which wipes the branches after that. */
    void removeAll() {
        all(branches).forEach(this::remove);
        all(removing).forEach(this::remove);
    }

    void clear() {
        branches.clear();
        removing.clear();
    }

    private static List<Gen3Branch> all(AccountAwareStorageBackend<Gen3Branch> stored) {
        return stored.scanAllAccountEntries(key -> true).stream().map(AccountEntry::value).toList();
    }

    private void remove(Gen3Branch branch) {
        try {
            databases.remove(branch);
            removing.deleteForAccount(branch.accountId(), branch.id());
        } catch (RuntimeException e) {
            LOG.warnv(e, "The database of the deleted {0} could not be removed. Floci tries again at its next start.",
                    branch.arn());
        }
    }

    @Override
    public void purgeAccount(String accountId) {
        Stream.concat(all(branches).stream(), all(removing).stream())
                .filter(branch -> branch.accountId().equals(accountId)).forEach(databases::remove);
    }

    private static String key(Gen3Branch branch) {
        return key(branch.region(), branch.appName(), branch.environmentName(), branch.name());
    }

    private static String key(String region, String appName, String environmentName, String name) {
        return region + "/" + appName + "/" + environmentName + "/" + name;
    }
}
