package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.Gen3GitEvent.Kind;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3ForkCommit;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Deploys pushes and pull requests to the environments that track their branch. A commit of a fork waits until it is
 * accepted (Amplify User Guide, "Set up continuous deployment from Git" and "Pull requests").
 */
@ApplicationScoped
public class Gen3GitDeliveries {

    private static final Logger LOG = Logger.getLogger(Gen3GitDeliveries.class);
    private static final String PULL_REQUEST = "PULL_REQUEST";
    private static final List<String> SKIPS =
            List.of("[skip ci]", "[ci skip]", "[no ci]", "[skip amplify]", "[amplify skip]");

    private final AmplifyGen3Service gen3;
    private final Gen3GitConnections connections;
    private final Gen3DeploymentStore store;
    private final Gen3Deployments deployments;

    @Inject
    public Gen3GitDeliveries(AmplifyGen3Service gen3, Gen3GitConnections connections, Gen3DeploymentStore store,
                             Gen3Deployments deployments) {
        this.gen3 = gen3;
        this.connections = connections;
        this.store = store;
        this.deployments = deployments;
    }

    /** Called as the account of the connection. Answers what became of the event in each environment it is for. */
    List<String> receive(Gen3GitConnection connection, Gen3GitEvent event) {
        List<String> outcome = new ArrayList<>();
        Boolean skipped = null;
        for (Gen3App app : gen3.inRegion(connection.region())) {
            Optional<GitSource> source = connections.source(app.settings().path("SourceConfig"), connection,
                    event.repository(), event.branch());
            if (source.isEmpty()) {
                continue;
            }
            GitSource git = new GitSource(event.branch(), source.get().repositoryUrl(), source.get().owner(),
                    event.commit(), event.message(), event.author(), event.pullRequest(), true);
            for (Gen3Environment environment : app.environments().values()) {
                String place = app.name() + "/" + environment.name() + ": ";
                if (event.kind() == Kind.PULL_REQUEST_CLOSED) {
                    close(connection.region(), app.name(), environment.name(), event.pullRequest());
                    continue;
                }
                if (!takes(app, environment, event)) {
                    continue;
                }
                if (!event.fork() && skipped == null) {
                    skipped = isSkipped(connection, event);
                }
                if (!event.fork() && skipped) {
                    outcome.add(place + "skipped by the commit message");
                } else if (event.fork()) {
                    outcome.add(place + (waits(connection.region(), app.name(), environment.name(), git)
                            ? "waits until commit " + event.commit() + " is accepted"
                            : "commit " + event.commit() + " was accepted before"));
                } else {
                    outcome.add(place + deploy(app.name(), environment.name(), git, connection.region()));
                }
            }
        }
        return outcome;
    }

    /** One environment that cannot deploy keeps no other from it. */
    private String deploy(String appName, String environmentName, GitSource git, String region) {
        try {
            return "deployment " + deployments.create(appName, environmentName, git, region).id();
        } catch (AwsException e) {
            LOG.warnv("Commit {0} is not deployed to {1}/{2}: {3}", git.commitId(), appName, environmentName,
                    e.getMessage());
            return e.getMessage();
        }
    }

    private static boolean takes(Gen3App app, Gen3Environment environment, Gen3GitEvent event) {
        if (event.fork()) {
            return takesForks(app, environment);
        }
        return gitSetting(environment, "DeploymentTriggerEvents")
                .contains(event.kind() == Kind.PUSH ? "PUSH" : PULL_REQUEST)
                && Gen3GitEvent.tracks(gitSetting(environment, "BranchMatchPatterns"), event.branch());
    }

    /** The code of a fork would run against the backend of an app that has one. */
    private static boolean takesForks(Gen3App app, Gen3Environment environment) {
        return gitSetting(environment, "DeploymentTriggerEvents")
                .containsAll(List.of(PULL_REQUEST, "FORK_PULL_REQUEST")) && !app.settings().has("Backend");
    }

    private static List<String> gitSetting(Gen3Environment environment, String member) {
        return JsonNodes.asTexts(environment.settings().path("SourceConfig").path("GitSource").path(member));
    }

    private boolean isSkipped(Gen3GitConnection connection, Gen3GitEvent event) {
        String message = event.message() == null
                ? connections.commitMessage(connection, event.repository(), event.commit()) : event.message();
        String lower = message.toLowerCase(Locale.ROOT);
        return SKIPS.stream().anyMatch(lower::contains);
    }

    /**
     * Keeps the commit unless it was accepted before, which starts nothing again. It takes the place of an older one of
     * its pull request that waits.
     */
    private boolean waits(String region, String appName, String environmentName, GitSource git) {
        synchronized (gen3.lock()) {
            gen3.requireEnvironment(appName, environmentName, region);
            List<Gen3ForkCommit> known = store.forksOf(region, appName, environmentName).stream()
                    .filter(commit -> commit.git().pullRequest().equals(git.pullRequest())).toList();
            if (known.stream().anyMatch(commit -> commit.accepted()
                    && commit.git().commitId().equals(git.commitId()))) {
                return false;
            }
            known.stream().filter(commit -> !commit.accepted()).forEach(store::deleteFork);
            store.putFork(new Gen3ForkCommit(region, appName, environmentName, git, false, true));
            return true;
        }
    }

    private void close(String region, String appName, String environmentName, String pullRequest) {
        synchronized (gen3.lock()) {
            store.forksOf(region, appName, environmentName).stream()
                    .filter(commit -> commit.git().pullRequest().equals(pullRequest)).forEach(store::deleteFork);
            deployments.closed(region, appName, environmentName, pullRequest);
        }
    }

    /**
     * Accepts a commit of a fork and deploys it if it waits. Answers whether it was not accepted before.
     *
     * @throws AwsException for a commit no pull request was delivered with
     */
    public boolean accept(String appName, JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("AcceptForkPullRequestDeployment",
                AmplifyGen3Service.with(request, "AppName", appName));
        String environmentName = request.get("EnvironmentName").stringValue();
        String id = request.get("CommitSha").stringValue();
        String pullRequest = request.path("PullRequestNumber").stringValue(null);
        List<Gen3ForkCommit> found;
        synchronized (gen3.lock()) {
            Gen3App app = gen3.requireApp(appName, region);
            Gen3Environment environment = gen3.requireEnvironment(appName, environmentName, region);
            found = store.forksOf(region, appName, environmentName).stream()
                    .filter(commit -> commit.git().commitId().equals(id)
                            && (pullRequest == null || pullRequest.equals(commit.git().pullRequest()))).toList();
            if (found.isEmpty()) {
                throw AmplifyGen3Service.notFound("No pull request from a fork with commit '" + id
                        + "' was received for environment '" + environmentName + "' of app '" + appName + "'");
            }
            if (!takesForks(app, environment)) {
                throw Gen3Settings.invalid("Environment '" + environmentName
                        + "' does not deploy pull requests from forks.");
            }
            found.forEach(commit -> store.putFork(commit.as(true, false)));
        }
        for (Gen3ForkCommit commit : found) {
            if (commit.waiting()) {
                start(commit);
            }
        }
        return found.stream().anyMatch(commit -> !commit.accepted());
    }

    /** One that could not be started waits again, so that accepting it once more starts it. */
    private void start(Gen3ForkCommit commit) {
        try {
            deployments.create(commit.appName(), commit.environmentName(), commit.git(), commit.region());
        } catch (RuntimeException e) {
            synchronized (gen3.lock()) {
                if (store.forksOf(commit.region(), commit.appName(), commit.environmentName())
                        .contains(commit.as(true, false))) {
                    store.putFork(commit.as(true, true));
                }
            }
            throw e;
        }
    }
}
