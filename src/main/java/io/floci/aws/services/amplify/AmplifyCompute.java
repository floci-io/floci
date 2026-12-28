package io.floci.aws.services.amplify;

import io.floci.aws.services.amplify.AmplifyDeployManifest.Compute;
import io.floci.aws.services.amplify.SiteServers.Program;
import io.floci.aws.services.amplify.SiteServers.Server;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * The servers of Hosting's sites: one for each branch, which runs the {@code compute} folder of the job that deployed
 * it.
 */
@ApplicationScoped
class AmplifyCompute {

    /** Starts the key of a branch's server, which another generation's never has. */
    private static final String KEY = "hosting|";
    private static final DateTimeFormatter LOG_STREAM_DATE = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private final SiteServers servers;
    private final LaunchedContainerAwsEnv awsEnv;

    @Inject
    AmplifyCompute(SiteServers servers, LaunchedContainerAwsEnv awsEnv) {
        this.servers = servers;
        this.awsEnv = awsEnv;
    }

    /** The running server of {@code job}, or of a job that was deployed to its branch since. */
    Server serverOf(Job job, Compute compute, BooleanSupplier deployed) throws IOException {
        // The app's own variables are for its builds: a server gets none of them (User Guide, "Making environment
        // variables accessible to server-side runtimes").
        return servers.serverOf(new Program(key(job), job.filesId(), job.number(), job.accountId(), job.region(),
                job.appId() + "/" + job.branchName() + "/" + job.number(), job.jobArn(), image(compute.runtime()),
                awsEnv.sdkBaselineEnv(job.region(), Optional.empty(), Optional.empty(), job.accountId()),
                compute.entrypoint(), AmplifyJobStore.bucket(job),
                AmplifyJobStore.siteFolder(job) + AmplifyDeployManifest.COMPUTE_FOLDER,
                "/aws/amplify/" + job.appId(), job.branchName() + "/"
                        + LocalDate.now(ZoneOffset.UTC).format(LOG_STREAM_DATE) + "/"
                        + UUID.randomUUID().toString().replace("-", "")), deployed);
    }

    boolean hasExited(Server server) {
        return servers.hasExited(server);
    }

    /** Stops the server of the job whose files are {@code filesId}, if it has one. */
    void stop(String filesId) {
        servers.stopWhere(program -> program.key().startsWith(KEY) && program.version().equals(filesId));
    }

    /** Stops the server of the branch of {@code job} when it is another job's. */
    void stopReplacedBy(Job job) {
        servers.stopWhere(program -> program.key().equals(key(job)) && !program.version().equals(job.filesId()));
    }

    void stopAll() {
        servers.stopWhere(program -> program.key().startsWith(KEY));
    }

    private static String key(Job job) {
        return KEY + String.join("|", job.accountId(), job.region(), job.appId(), job.branchName());
    }

    /** The image of a runtime such as {@code nodejs22.x}: the full one, as native modules are built in the same. */
    static String image(String runtime) {
        return "node:" + runtime.substring("nodejs".length(), runtime.indexOf('.'));
    }
}
