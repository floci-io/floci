package io.floci.aws.services.amplifygen3;

import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.BuildContainers.Build;
import io.floci.aws.services.amplify.BuildContainers.Log;
import io.floci.aws.services.amplify.RepositoryClone;
import io.floci.aws.services.amplify.RepositoryClone.Commit;
import io.floci.aws.services.amplify.RoleCredentials;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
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
import java.util.function.Consumer;

/** Builds the source of a deployment in a container on Node.js 24, and writes the output of its commands to a log. */
@ApplicationScoped
public class Gen3Builder {

    private static final Logger LOG = Logger.getLogger(Gen3Builder.class);
    // Amplify User Guide, "Service quotas" (the longest build) and the scopes of variables a build has.
    private static final Duration TIMEOUT = Duration.ofHours(1);
    private static final Set<String> BUILD_SCOPES = Set.of("BUILD", "ALL");
    private static final int LINES_PER_PUT = 10_000;

    private final BuildContainers containers;
    private final CloudWatchLogsService logs;
    private final EmulatorConfig config;
    private final Gen3GitConnections connections;

    @Inject
    public Gen3Builder(BuildContainers containers, CloudWatchLogsService logs, EmulatorConfig config,
                       Gen3GitConnections connections) {
        this.containers = containers;
        this.logs = logs;
        this.config = config;
        this.connections = connections;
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

    /** The app of a build, ready in its container. {@code folder} is that of the app, from the source on. */
    private record Prepared(String folder, Optional<String> config, Gen3BuildSettings settings, Path migrations,
                            Path emails) {
    }

    /**
     * Hears, before the commands of a build run, where the migrations are, which an app without a backend has none of,
     * the {@code amplify.jsonc} of the app, and where the templates of its emails are, if it has a backend.
     */
    @FunctionalInterface
    interface BeforeBuild {
        void run(Path migrations, Optional<String> config, Path emails) throws IOException;
    }

    /** Starts the container of a build and puts the source there. */
    @FunctionalInterface
    private interface Preparation {
        Prepared prepare(Build build, Log log) throws IOException;
    }

    /**
     * Builds the app in {@code source}, and returns the folder with the files to deploy.
     *
     * @param stored the {@code BuildConfig} of the app
     * @param work   a temporary folder
     * @throws IllegalArgumentException for an {@code amplify.jsonc} that cannot be used, with the reason
     */
    Path build(Gen3Deployment deployment, JsonNode stored, Path source, Path work, BeforeBuild before)
            throws IOException {
        return build(deployment, work, before, (build, log) -> {
            Path app = appFolder(source, root(stored));
            Optional<String> config = text(app.resolve(Gen3SiteRules.FILE));
            // Before the container, which a configuration that cannot be used needs none of.
            Gen3BuildSettings settings = Gen3BuildSettings.of(config, stored);
            start(build, deployment);
            containers.copySource(build, source, work, log);
            return new Prepared("./" + source.relativize(app), config, settings, migrationsIn(deployment, source),
                    emailsIn(deployment, source));
        });
    }

    /** As above, of the deployment's Git repository. {@code cloned} hears the commit before it is built. */
    Path buildRepository(Gen3Deployment deployment, JsonNode stored, Path work, Consumer<Commit> cloned,
                         BeforeBuild before) throws IOException {
        return build(deployment, work, before, (build, log) -> {
            String folder = folderInRepository(root(stored));
            start(build, deployment);
            GitSource git = deployment.git();
            log.line("Cloning " + git.repositoryUrl());
            Commit commit;
            try {
                Map<String, String> variables = RepositoryClone.variables(git.repositoryUrl(), git.ref(),
                        connections.headOf(git), git.commitId());
                variables.putAll(connections.login(git, deployment.region()));
                commit = RepositoryClone.run(containers, build, variables, log);
            } catch (BuildContainers.TimedOutException e) {
                throw e;
            } catch (IOException e) {
                throw new BuildException("GIT_CLONE_FAILED", "Could not clone " + git.ref() + " of "
                        + git.repositoryUrl() + ": " + e.getMessage(), e);
            }
            cloned.accept(commit);
            log.line("Building commit " + commit.id());
            Path migrations = null;
            Path emails = null;
            if (deployment.backend() != null) {
                migrations = copyFolder(deployment, build, migrationsFolder(deployment).toString(), work, "migrations");
                emails = copyFolder(deployment, build, Gen3EmailTemplates.FOLDER, work, "emails");
            }
            Optional<String> config = containers.read(build.containerId(),
                    BuildContainers.SOURCE + "/" + folder + "/" + Gen3SiteRules.FILE);
            if (config.isPresent() && config.get().getBytes(StandardCharsets.UTF_8).length > Gen3SiteRules.MAX_BYTES) {
                throw tooLarge();
            }
            return new Prepared(folder, config, Gen3BuildSettings.of(config, stored), migrations, emails);
        });
    }

    private static String folderInRepository(String root) {
        return "./" + inside(root, "The root directory ");
    }

    private static Path inside(String name, String what) {
        Path folder = Path.of("./" + name).normalize();
        if (folder.startsWith("..")) {
            throw new IllegalArgumentException(what + name + " is outside the repository.");
        }
        return folder;
    }

    /** The folder with the migrations of the app in an uploaded source, or null for an app without a backend. */
    static Path migrationsIn(Gen3Deployment deployment, Path source) {
        return deployment.backend() == null ? null : source.resolve(migrationsFolder(deployment));
    }

    /** The folder with the templates of the emails in an uploaded source, or null for an app without a backend. */
    static Path emailsIn(Gen3Deployment deployment, Path source) {
        return deployment.backend() == null ? null : source.resolve(Gen3EmailTemplates.FOLDER);
    }

    private static Path migrationsFolder(Gen3Deployment deployment) {
        return inside(deployment.backend().migrationsDirectory(), "The migrations directory ");
    }

    /** Copies the files of a folder out of the repository, which need not have it. */
    private Path copyFolder(Gen3Deployment deployment, Build build, String name, Path work, String to)
            throws IOException {
        Path folder = Files.createDirectories(work.resolve(to));
        try {
            containers.copyOutput(build.containerId(),
                    BuildContainers.SOURCE + "/" + name, folder, file -> file.getNameCount() == 1, false);
        } catch (NotFoundException e) {
            LOG.debugv("The repository of {0} has no folder {1}", deployment.arn(), name);
        }
        return folder;
    }

    private static String root(JsonNode stored) {
        return stored.path("RootDirectory").stringValue("");
    }

    private void start(Build build, Gen3Deployment deployment) throws IOException {
        containers.start(build, config.services().amplifygen3().buildImage(),
                deployment.appName() + "/" + deployment.environmentName() + "/" + deployment.id(),
                deployment.region(), deployment.role() == null ? null : Gen3Servers.roleOf(deployment, null), TIMEOUT);
    }

    private Path build(Gen3Deployment deployment, Path work, BeforeBuild before, Preparation preparation)
            throws IOException {
        Path log = work.resolve("build.txt");
        try {
            return build(deployment, work, log, before, preparation);
        } finally {
            keepLog(deployment, log);
        }
    }

    private Path build(Gen3Deployment deployment, Path work, Path logFile, BeforeBuild before,
                       Preparation preparation) throws IOException {
        Path site = Files.createDirectories(work.resolve("built"));
        Build build = containers.of(deployment.arn());
        Prepared app;
        try (Log log = new Log(logFile)) {
            app = prepare(build, log, preparation);
            before.run(app.migrations(), app.config(), app.emails());
            Gen3BuildSettings settings = app.settings();
            String enter = "cd " + Gen3BuildSettings.quoted(app.folder()) + "\n";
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
        } catch (RoleCredentials.NotAssumableException e) {
            throw new BuildException("ROLE_NOT_ASSUMABLE", e.getMessage(), e);
        } catch (IOException e) {
            throw new BuildException("BUILD_FAILED", e.getMessage(), e);
        } finally {
            containers.remove(build);
        }
        Path rules = site.resolve(Gen3SiteRules.FILE);
        if (app.config().isPresent() && !Files.exists(rules)) {
            // The rules of the site, which are read with its files.
            Files.writeString(rules, app.config().get());
        }
        return site;
    }

    private static Prepared prepare(Build build, Log log, Preparation preparation) throws IOException {
        try {
            return preparation.prepare(build, log);
        } catch (IllegalArgumentException e) {
            log.line(e.getMessage());
            throw e;
        }
    }

    /** The app's root folder in the upload. Someone who deploys from inside that folder uploads it without its name. */
    private static Path appFolder(Path source, String root) {
        Path folder = source.resolve(root).normalize();
        return !root.startsWith("/") && folder.startsWith(source) && Files.isDirectory(folder) ? folder : source;
    }

    static Optional<String> text(Path file) throws IOException {
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        if (Files.size(file) > Gen3SiteRules.MAX_BYTES) {
            throw tooLarge();
        }
        return Optional.of(Files.readString(file));
    }

    private static IllegalArgumentException tooLarge() {
        return new IllegalArgumentException(Gen3SiteRules.FILE + " is larger than 1 MB");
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
        try {
            // The output of a command need not be UTF-8, which reading it as lines would insist on.
            write(deployment, List.of(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).split("\\R")));
        } catch (IOException | AwsException e) {
            LOG.warnv(e, "Could not write the build log of the Amplify Gen 3 deployment {0}", deployment.arn());
        }
    }

    /** Writes what the migrations did to the log of the build, which a prebuilt app has too when it has some. */
    void logMigration(Gen3Deployment deployment, List<String> lines) {
        try {
            write(deployment, lines.stream().map(line -> "[migrate] " + line).toList());
        } catch (AwsException e) {
            LOG.warnv(e, "Could not write the migrations of the Amplify Gen 3 deployment {0} to its log",
                    deployment.arn());
        }
    }

    private void write(Gen3Deployment deployment, List<String> lines) {
        String group = logGroup(deployment.appName());
        create(() -> logs.createLogGroup(group, null, null, deployment.region()));
        create(() -> logs.createLogStream(group, deployment.id(), deployment.region()));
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
    }

    /** Creates what may exist: a build of another environment has the same group, and the migrations the stream. */
    private static void create(Runnable creation) {
        try {
            creation.run();
        } catch (AwsException e) {
            if (!"ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
        }
    }
}
