package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.BuildContainers.Build;
import io.floci.aws.services.amplify.BuildContainers.Log;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Builds the source of a deployment in a container on Node.js 24, and writes the output of its commands to a log. */
@ApplicationScoped
public class Gen3Builder {

    private static final Logger LOG = Logger.getLogger(Gen3Builder.class);
    // Amplify User Guide, "Service quotas" (the longest build) and the scopes of variables a build has.
    private static final Duration TIMEOUT = Duration.ofHours(1);
    private static final Set<String> BUILD_SCOPES = Set.of("BUILD", "ALL");
    /** What an adapter describes the server of an app with. */
    private static final String MANIFEST = "deployment-manifest.json";
    private static final int LINES_PER_PUT = 10_000;

    private final BuildContainers containers;
    private final CloudWatchLogsService logs;
    private final EmulatorConfig config;

    @Inject
    public Gen3Builder(BuildContainers containers, CloudWatchLogsService logs, EmulatorConfig config) {
        this.containers = containers;
        this.logs = logs;
        this.config = config;
    }

    /** A build that failed, with the reason code of its deployment. */
    static final class BuildException extends IOException {
        private final String code;

        BuildException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        String code() {
            return code;
        }
    }

    /** From here on the build of {@code deployment} can be stopped. Whoever accepts it calls {@link #forget}. */
    void accept(Gen3Deployment deployment) {
        containers.accept(deployment.arn(), deployment.accountId());
    }

    void forget(Gen3Deployment deployment) {
        containers.forget(deployment.arn());
    }

    /**
     * Builds the app in {@code source}, and returns the folder with the files to deploy.
     *
     * @param stored the {@code BuildConfig} of the app
     * @param work   a temporary folder
     * @throws IllegalArgumentException for an {@code amplify.jsonc} that cannot be used, with the reason
     */
    Path build(Gen3Deployment deployment, JsonNode stored, Path source, Path work) throws IOException {
        Path log = work.resolve("build.txt");
        try {
            return build(deployment, stored, source, work, log);
        } finally {
            keepLog(deployment, log);
        }
    }

    private Path build(Gen3Deployment deployment, JsonNode stored, Path source, Path work, Path logFile)
            throws IOException {
        Path app = appFolder(source, stored.path("RootDirectory").stringValue(""));
        Path file = app.resolve(Gen3SiteRules.FILE);
        Gen3BuildSettings settings;
        try {
            settings = Gen3BuildSettings.of(text(file), stored);
        } catch (IllegalArgumentException e) {
            Files.writeString(logFile, e.getMessage());
            throw e;
        }
        String folder = Gen3BuildSettings.quoted("./" + source.relativize(app));
        Path site = Files.createDirectories(work.resolve("built"));
        Build build = containers.of(deployment.arn());
        try (Log log = new Log(logFile)) {
            containers.start(build, config.services().amplifygen3().buildImage(),
                    deployment.appName() + "/" + deployment.environmentName() + "/" + deployment.id(),
                    deployment.region(), TIMEOUT);
            containers.copySource(build, source, work, log);
            String enter = "cd " + folder + "\n";
            containers.runScript(build, "build.sh", enter + settings.script(), variables(deployment), work, log);
            try {
                containers.runScript(build, "check.sh", enter + settings.outputCheck(), Map.of(), work, log);
            } catch (BuildContainers.TimedOutException e) {
                throw e;
            } catch (IOException e) {
                throw new BuildException("OUTPUT_DIRECTORY_NOT_FOUND", settings.missingOutput(), e);
            }
            containers.runScript(build, "output.sh", enter + settings.outputScript(BuildContainers.OUTPUT), Map.of(),
                    work, log);
            containers.copyOutput(build.containerId(), BuildContainers.OUTPUT, site, path -> true, false);
        } catch (BuildException e) {
            throw e;
        } catch (BuildContainers.TimedOutException e) {
            throw new BuildException("BUILD_TIMEOUT", e.getMessage(), e);
        } catch (IOException e) {
            throw new BuildException("BUILD_FAILED", e.getMessage(), e);
        } finally {
            containers.remove(build);
        }
        if (Files.exists(site.resolve(MANIFEST))) {
            throw new BuildException("INTERNAL_SERVICE_ERROR", "The build made an app with a server ("
                    + MANIFEST + "), which Floci does not run yet.", null);
        }
        if (Files.exists(file) && !Files.exists(site.resolve(Gen3SiteRules.FILE))) {
            // The rules of the site, which are read with its files.
            Files.copy(file, site.resolve(Gen3SiteRules.FILE));
        }
        return site;
    }

    /** The app's root folder in the upload. Someone who deploys from inside that folder uploads it without its name. */
    private static Path appFolder(Path source, String root) {
        Path folder = source.resolve(root).normalize();
        return !root.startsWith("/") && folder.startsWith(source) && Files.isDirectory(folder) ? folder : source;
    }

    private static Optional<String> text(Path file) throws IOException {
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        if (Files.size(file) > Gen3SiteRules.MAX_BYTES) {
            throw new IllegalArgumentException(Gen3SiteRules.FILE + " is larger than 1 MB");
        }
        return Optional.of(Files.readString(file));
    }

    static Map<String, String> variables(Gen3Deployment deployment) {
        Map<String, String> variables = new LinkedHashMap<>();
        deployment.variables().forEach((name, variable) -> {
            if (variable.scope() == null || BUILD_SCOPES.contains(variable.scope())) {
                variables.put(name, variable.value());
            }
        });
        return variables;
    }

    static String logGroup(String appName) {
        return "/aws/amplifygen3/" + appName + "/build";
    }

    /** Writes the log to the stream of the deployment. A deployment does not fail for its log. */
    private void keepLog(Gen3Deployment deployment, Path file) {
        if (!Files.exists(file)) {
            return;
        }
        String group = logGroup(deployment.appName());
        try {
            // The output of a command need not be UTF-8, which reading it as lines would insist on.
            String[] lines = new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\\R");
            createGroup(group, deployment.region());
            logs.createLogStream(group, deployment.id(), deployment.region());
            long now = System.currentTimeMillis();
            List<Map<String, Object>> events = new ArrayList<>();
            for (String line : lines) {
                if (!line.isBlank()) {
                    events.add(Map.of("timestamp", now, "message", line));
                }
            }
            for (int from = 0; from < events.size(); from += LINES_PER_PUT) {
                logs.putLogEvents(group, deployment.id(),
                        events.subList(from, Math.min(events.size(), from + LINES_PER_PUT)), deployment.region());
            }
        } catch (IOException | AwsException e) {
            LOG.warnv(e, "Could not write the build log of the Amplify Gen 3 deployment {0}", deployment.arn());
        }
    }

    /** Creates the group of the app's logs, which a build of another environment may do at the same moment. */
    private void createGroup(String group, String region) {
        try {
            logs.createLogGroup(group, null, null, region);
        } catch (AwsException e) {
            if (!"ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
        }
    }
}
