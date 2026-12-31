package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.RoleCredentials.Role;
import io.floci.aws.services.amplify.SiteServers;
import io.floci.aws.services.amplify.SiteServers.Program;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** The servers of Gen 3 deployments: one for each deployment and each of the servers its manifest names. */
@ApplicationScoped
public class Gen3Servers {

    /** Starts the key of a deployment's server, which another generation's never has. */
    private static final String KEY = "gen3|";
    private static final Set<String> RUNTIME_SCOPES = Set.of("RUNTIME", "ALL");

    private final SiteServers servers;
    private final EmulatorConfig config;

    @Inject
    public Gen3Servers(SiteServers servers, EmulatorConfig config) {
        this.servers = servers;
        this.config = config;
    }

    /**
     * The running server {@code name} of a deployment. Blocks while it starts.
     *
     * @param deployed whether the deployment can still serve
     */
    SiteServers.Server serverOf(Gen3Deployment deployment, String name, Gen3Manifest.Server server,
                                BooleanSupplier deployed) throws IOException {
        return servers.serverOf(new Program(key(deployment) + name, deployment.id(), 0, deployment.accountId(),
                deployment.region(), deployment.appName() + "/" + deployment.environmentName() + "/" + deployment.id()
                        + "/" + name, deployment.arn(),
                // What a build made with native modules runs in the image it was built in.
                config.services().amplifygen3().buildImage(),
                deployment.role() == null ? null : roleOf(deployment, deployment.role().sessionPolicy()),
                environment(deployment), server.entrypoint(),
                AmplifyJobStore.bucket(deployment.accountId(), deployment.region()),
                Gen3DeploymentStore.siteFolder(deployment) + server.folder(), logGroup(deployment),
                deployment.id() + "/" + name), deployed);
    }

    boolean hasExited(SiteServers.Server server) {
        return servers.hasExited(server);
    }

    /** The role of {@code deployment}, limited to {@code sessionPolicy} unless that is null, as a build's is not. */
    static Role roleOf(Gen3Deployment deployment, String sessionPolicy) {
        return new Role(AmplifyGen3Service.SERVICE, deployment.role().arn(), deployment.role().sourceArn(),
                deployment.accountId(), deployment.id(), sessionPolicy);
    }

    private static List<String> environment(Gen3Deployment deployment) {
        List<String> environment = new ArrayList<>();
        deployment.variables().forEach((name, variable) -> {
            if (variable.scope() == null || RUNTIME_SCOPES.contains(variable.scope())) {
                environment.add(name + "=" + variable.value());
            }
        });
        // Where the adapters of AWS have the server of a framework listen.
        environment.add("AWS_LAMBDA_HTTP_ENDPOINT=0.0.0.0:" + SiteServers.PORT);
        return environment;
    }

    static String logGroup(Gen3Deployment deployment) {
        return "/aws/amplifygen3/" + deployment.appName() + "/" + deployment.environmentName() + "/runtime-logs.local";
    }

    void stop(Gen3Deployment deployment) {
        servers.stopWhere(program -> program.key().startsWith(key(deployment)));
    }

    void stopAll() {
        servers.stopWhere(program -> program.key().startsWith(KEY));
    }

    private static String key(Gen3Deployment deployment) {
        return KEY + deployment.accountId() + "|" + deployment.arn() + "|";
    }
}
