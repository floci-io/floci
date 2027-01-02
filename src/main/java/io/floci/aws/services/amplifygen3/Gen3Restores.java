package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.Gen3BranchStore.Restoration;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;

/**
 * Restores of the production branch into a new one (Amplify User Guide, "Backups and restore"). Floci keeps no backups,
 * so the new branch gets the data that production has when the restore runs, whatever time of the window is asked for.
 */
@ApplicationScoped
public class Gen3Restores {

    private static final Logger LOG = Logger.getLogger(Gen3Restores.class);
    private static final long DAY = Duration.ofDays(1).toSeconds();

    private final AmplifyGen3Service gen3;
    private final Gen3BranchStore store;
    private final Gen3Databases databases;
    private final Clock clock;
    private final Executor background;

    @Inject
    public Gen3Restores(AmplifyGen3Service gen3, Gen3BranchStore store, Gen3Databases databases, Clock clock) {
        this(gen3, store, databases, clock, task -> Thread.ofVirtual().start(task));
    }

    Gen3Restores(AmplifyGen3Service gen3, Gen3BranchStore store, Gen3Databases databases, Clock clock,
                 Executor background) {
        this.gen3 = gen3;
        this.store = store;
        this.databases = databases;
        this.clock = clock;
        this.background = background;
    }

    /** The times a restore can name, both included, in whole seconds since the epoch. */
    public record Window(long earliest, long latest) {
    }

    /** The window of the production branch, or empty before a deployment to it has succeeded. */
    public Optional<Window> window(String branchArn, String region) {
        ObjectNode request = AmplifyGen3Service.object();
        JsonNodes.putIfPresent(request, "BranchArn", branchArn);
        AmplifyGen3RequestShapes.check("GetRestoreWindow", request);
        return window(production(branchArn, region));
    }

    /** Starts the restore to a time, or finds the branch that an earlier one to the same time made. */
    public Gen3Branch restore(JsonNode request, String region) {
        AmplifyGen3RequestShapes.checkRestore(request);
        JsonNode asked = request.get("RestoreToTime");
        if (!asked.isNumber()) {
            throw Gen3Settings.invalid("RestoreToTime must be a time in seconds since the epoch.");
        }
        String branchArn = request.get("BranchArn").stringValue();
        long time = (long) Math.floor(asked.doubleValue());
        return store.restore(() -> create(branchArn, time, region),
                (restored, wanted) -> copy(branchArn, restored, wanted), background);
    }

    private Restoration create(String branchArn, long time, String region) {
        synchronized (gen3.lock()) {
            Gen3Branch source = production(branchArn, region);
            String name = Gen3Branches.PRODUCTION + "-" + time;
            Optional<Gen3Branch> earlier = store.find(region, source.appName(), source.environmentName(), name);
            if (earlier.isPresent()) {
                return new Restoration(requireNotFailed(earlier.get()), false);
            }
            Window window = window(source).orElseThrow(() ->
                    Gen3Settings.invalid("The production branch has no restorable window yet."));
            if (time < window.earliest() || time > window.latest()) {
                throw Gen3Settings.invalid("RestoreToTime must be within the restore window of the branch.");
            }
            Gen3Branch restored = source.restored(time, UUID.randomUUID().toString(),
                    EpochSeconds.fromInstant(clock.instant()));
            store.put(restored);
            return new Restoration(restored, true);
        }
    }

    private static Gen3Branch requireNotFailed(Gen3Branch earlier) {
        if (Gen3Branch.FAILED_TO_CREATE.equals(earlier.status())) {
            throw new AwsException("ConflictException", "The restore into branch '" + earlier.name()
                    + "' failed. Delete the branch before you restore to the same time again.", 409);
        }
        return earlier;
    }

    private Gen3Branch production(String branchArn, String region) {
        Gen3Branch branch = store.require(region, branchArn);
        if (!Gen3Branches.PRODUCTION.equals(branch.name()) || !Gen3Branches.isProduction(
                gen3.requireEnvironment(branch.appName(), branch.environmentName(), region))) {
            throw Gen3Settings.invalid("Only the production branch of the production environment can be restored.");
        }
        return branch;
    }

    /** From the first deployment or as far back as the backups would reach, whichever is later, until now. */
    private Optional<Window> window(Gen3Branch branch) {
        if (branch.deployedAt() == null) {
            return Optional.empty();
        }
        long latest = clock.instant().getEpochSecond();
        // A new backend keeps its backups for 1 day.
        int days = branch.database() == null ? 1 : branch.database().path("BackupRetentionDays").asInt(1);
        long earliest = Math.max((long) Math.ceil(branch.deployedAt()), latest - days * DAY);
        return earliest > latest ? Optional.empty() : Optional.of(new Window(earliest, latest));
    }

    private void copy(String sourceArn, Gen3Branch restored, BooleanSupplier wanted) {
        String status = Gen3Branch.READY;
        try {
            databases.copy(store.require(restored.region(), sourceArn), restored, wanted);
        } catch (SQLException | RuntimeException e) {
            LOG.warnv(e, "The restore into {0} failed", restored.arn());
            status = Gen3Branch.FAILED_TO_CREATE;
        }
        synchronized (gen3.lock()) {
            Optional<Gen3Branch> current = store.current(restored);
            if (current.isPresent()) {
                store.put(current.get().as(status));
                return;
            }
        }
        // It was deleted meanwhile, which may have been before its database came.
        databases.remove(restored);
    }
}
