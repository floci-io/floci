package io.floci.aws.services.amplify;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.services.amplify.AmplifyBuildSpec.Phase;
import io.floci.aws.services.amplify.AmplifyBuildSpec.Tests;
import io.floci.aws.services.amplify.BuildContainers.Build;
import io.floci.aws.services.amplify.BuildContainers.Log;
import io.floci.aws.services.amplify.model.Job;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Builds an app from its repository: clones the branch in a container of the build image, which therefore needs Git,
 * and runs the phases of the build specification there. All of them run in one shell, since a {@code cd} of one phase
 * applies to the later ones (Amplify Hosting User Guide, "Setting a command to navigate to a subfolder").
 */
@ApplicationScoped
public class AmplifyBuilder implements AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(AmplifyBuilder.class);
    private static final String FOLDER = BuildContainers.FOLDER;
    private static final String SOURCE = BuildContainers.SOURCE;
    private static final String OUTPUT = BuildContainers.OUTPUT;
    private static final String COMMIT = FOLDER + "/commit";
    private static final String SCRIPT = "build.sh";
    private static final String TEST_SCRIPT = "test.sh";
    private static final String TESTS_DISABLED = "USER_DISABLE_TESTS";

    // The names of what a build leaves in its working folder.
    static final String SITE = "site";
    static final String LOG_FILE = "build.txt";
    static final String TEST_LOG_FILE = "test.txt";
    static final String TEST_FILES = "tested";
    static final String TEST_REPORT = "test-report";
    static final String CACHE = "cache.tar";

    private static final String TESTED = FOLDER + "/" + TEST_FILES;

    private final BuildContainers containers;
    private final DockerClient dockerClient;
    private final EmulatorConfig config;
    /** What the repositories of apps are read with. In memory alone, since AWS stores no such token either. */
    private final Map<AppKey, RepositoryToken> tokens = new ConcurrentHashMap<>();

    @Inject
    public AmplifyBuilder(BuildContainers containers, DockerClient dockerClient, EmulatorConfig config) {
        this.containers = containers;
        this.dockerClient = dockerClient;
        this.config = config;
    }

    private record AppKey(String accountId, String region, String appId) {
    }

    private record RepositoryToken(String repository, String token) {
    }

    /**
     * What to build.
     *
     * @param commitId  the commit to build, or null for the branch's latest
     * @param buildSpec the specification to use when the repository has no {@code amplify.yml}
     * @param variables the environment variables of the app and the branch
     */
    record Request(Job job, String repository, String commitId, Optional<String> buildSpec,
                   Map<String, String> variables, Duration timeout) {
    }

    /** Hears how far a build is. */
    interface Progress {
        void cloned(Commit commit);

        /** The site is built and its log complete, and the tests start. Not called for a build without tests. */
        void testing();
    }

    /** The commit a build is of. */
    record Commit(String id, double time, String message) {
    }

    /**
     * Makes the build of {@code job} one that can be stopped, which {@link #build} may be long in starting. Whoever
     * accepts a build calls {@link #forget} once its worker is done.
     */
    void accept(Job job) {
        containers.accept(job.filesId(), job.accountId());
    }

    void forget(Job job) {
        containers.forget(job.filesId());
    }

    /**
     * Builds {@code request}, whose job was given to {@link #accept}, in the folder {@code work}: the files to deploy
     * go to {@link #SITE} and the output of every command to {@link #LOG_FILE}, and those of the tests to
     * {@link #TEST_FILES}, {@link #TEST_REPORT} and {@link #TEST_LOG_FILE}. A {@link #CACHE} that is there is restored
     * first, and replaced by what this build keeps.
     *
     * @throws IOException when the build or a test failed or was stopped, with the reason
     */
    void build(Request request, Path work, Progress progress) throws IOException {
        Build build = containers.of(request.job().filesId());
        try {
            buildSite(build, request, work, progress);
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage(), e);
        } finally {
            forget(request.job());
            containers.remove(build);
        }
    }

    private void buildSite(Build build, Request request, Path work, Progress progress) throws IOException {
        AmplifyBuildSpec spec;
        Map<String, String> variables;
        try (Log output = new Log(work.resolve(LOG_FILE))) {
            Job job = request.job();
            containers.start(build, config.services().amplify().defaultBuildImage(),
                    job.appId() + "/" + job.branchName() + "/" + job.number(), job.region(), request.timeout());
            output.line("Cloning " + request.repository());
            containers.run(build, "/", cloneVariables(request), cloneScript(FOLDER), output);
            Commit commit = commit(build.containerId());
            progress.cloned(commit);
            output.line("Building commit " + commit.id());
            spec = spec(build.containerId(), request);
            variables = buildVariables(request, commit, spec);
            restoreCache(build.containerId(), spec, work);
            containers.runScript(build, SCRIPT, script(spec, OUTPUT, FOLDER + "/" + CACHE), variables, work, output);
            containers.copyOutput(build.containerId(), OUTPUT, Files.createDirectories(work.resolve(SITE)),
                    deployed(spec.files()), spec.discardPaths());
            keepCache(build.containerId(), spec, work, output);
        }
        Optional<Tests> tests = spec.tests()
                .filter(any -> !"true".equalsIgnoreCase(variables.getOrDefault(TESTS_DISABLED, "").strip()));
        if (tests.isPresent()) {
            progress.testing();
            test(build, spec, tests.get(), variables, work);
        }
    }

    /** Runs the tests in a shell of their own, and keeps what they made also when they fail. */
    private void test(Build build, AmplifyBuildSpec spec, Tests tests, Map<String, String> variables, Path work)
            throws IOException {
        try (Log output = new Log(work.resolve(TEST_LOG_FILE))) {
            try {
                containers.runScript(build, TEST_SCRIPT, testScript(spec, tests, TESTED), variables, work, output);
            } finally {
                if (!build.stopped()) {
                    copyTested(build.containerId(), tests, work);
                }
            }
        }
    }

    /**
     * Has {@code repository} read with {@code token} from now on in builds of the app, or without one when it is empty.
     * Another repository that the app gets later is not sent the token.
     */
    void useToken(String accountId, String region, String appId, String repository, String token) {
        AppKey app = new AppKey(accountId, region, appId);
        if (token.isEmpty()) {
            tokens.remove(app);
        } else {
            tokens.put(app, new RepositoryToken(repository, token));
        }
    }

    void forgetTokens() {
        tokens.clear();
    }

    /** Stops the build of the job whose files are {@code filesId}, if it is accepted or running. */
    void stop(String filesId) {
        containers.stop(filesId);
    }

    void stopAll() {
        containers.stopAll();
    }

    /** The builds of the account are stopped by {@link BuildContainers}. */
    @Override
    public void purgeAccount(String accountId) {
        tokens.keySet().removeIf(app -> app.accountId().equals(accountId));
    }

    // --------------------------------------------------------------- the repository

    /** The variables of the clone alone, so that no command of the build sees the token. */
    Map<String, String> cloneVariables(Request request) {
        Job job = request.job();
        Map<String, String> variables = new LinkedHashMap<>();
        // Without a token Git asks for no password, which nothing could answer.
        variables.put("GIT_TERMINAL_PROMPT", "0");
        variables.put("FLOCI_REPOSITORY", request.repository());
        variables.put("FLOCI_BRANCH", job.branchName());
        variables.put("FLOCI_COMMIT", request.commitId() == null ? "" : request.commitId());
        RepositoryToken token = tokens.get(new AppKey(job.accountId(), job.region(), job.appId()));
        if (token != null && request.repository().equals(token.repository())) {
            variables.putAll(login(request.repository(), token.token()));
        }
        return variables;
    }

    /** What Git signs in to {@code repository} with, and to no other host. Empty for one that is not at an HTTP URL. */
    static Map<String, String> login(String repository, String token) {
        URI uri;
        try {
            uri = new URI(repository);
        } catch (URISyntaxException e) {
            LOG.debugv("The repository of an Amplify app is not at a URL: {0}", e.getMessage());
            return Map.of();
        }
        if (uri.getHost() == null || !AmplifySiteFiles.isHttp(uri.getScheme())) {
            return Map.of();
        }
        String host = uri.getPort() < 0 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
        return Map.of("FLOCI_HOST", host, "FLOCI_USER", tokenUser(uri.getHost()), "FLOCI_TOKEN", token);
    }

    /** The user name each provider documents for Git with an access token. The others take any. */
    private static String tokenUser(String host) {
        return switch (host.toLowerCase(Locale.ROOT)) {
            case "bitbucket.org" -> "x-token-auth";
            case "gitlab.com" -> "oauth2";
            default -> "x-access-token";
        };
    }

    /** Clones the repository into {@code folder}. Git asks a program there for the login, so no command line has it. */
    static String cloneScript(String folder) {
        return """
                mkdir -p %1$s
                if [ -n "$FLOCI_TOKEN" ]; then
                  cat > %1$s/askpass <<'END'
                #!/bin/sh
                case "$1" in
                  *"//$FLOCI_HOST'"*|*"@$FLOCI_HOST'"*) ;;
                  *) exit 1 ;;
                esac
                case "$1" in
                  Username*) echo "$FLOCI_USER" ;;
                  *) echo "$FLOCI_TOKEN" ;;
                esac
                END
                  chmod 700 %1$s/askpass
                  export GIT_ASKPASS=%1$s/askpass
                fi
                git clone --quiet --branch="$FLOCI_BRANCH" -- "$FLOCI_REPOSITORY" %2$s
                cd %2$s
                if [ -n "$FLOCI_COMMIT" ]; then
                  commit=$(git rev-parse --verify --quiet --end-of-options "$FLOCI_COMMIT^{commit}") || {
                    echo "The branch has no commit $FLOCI_COMMIT."
                    exit 1
                  }
                  git checkout --quiet --detach "$commit"
                fi
                git log -1 --format='%%H%%n%%ct%%n%%s' > %3$s
                """.formatted(folder, folder + "/source", folder + "/commit");
    }

    private Commit commit(String containerId) throws IOException {
        String[] lines = containers.read(containerId,
                COMMIT).orElseThrow(() -> new IOException("The clone has no commit."))
                .split("\n", 3);
        return new Commit(lines[0], Double.parseDouble(lines[1]), lines[2].strip());
    }

    private AmplifyBuildSpec spec(String containerId, Request request) {
        String content = containers.read(containerId, SOURCE + "/amplify.yml").or(request::buildSpec)
                .orElseThrow(() -> new IllegalArgumentException("The repository has no amplify.yml, and neither the "
                        + "branch nor the app has a build specification."));
        return AmplifyBuildSpec.parse(content,
                Optional.ofNullable(request.variables().get("AMPLIFY_MONOREPO_APP_ROOT")));
    }

    // --------------------------------------------------------------- the commands

    /** The variables of a build (User Guide, "Amplify environment variable reference"). */
    private static Map<String, String> buildVariables(Request request, Commit commit, AmplifyBuildSpec spec) {
        Job job = request.job();
        Map<String, String> variables = new LinkedHashMap<>(request.variables());
        variables.putAll(spec.variables());
        variables.put("AWS_APP_ID", job.appId());
        variables.put("AWS_BRANCH", job.branchName());
        variables.put("AWS_BRANCH_ARN", job.jobArn().substring(0, job.jobArn().lastIndexOf("/jobs/")));
        variables.put("AWS_CLONE_URL", request.repository());
        variables.put("AWS_COMMIT_ID", Job.RETRY.equals(job.build().type()) ? "HEAD" : commit.id());
        variables.put("AWS_JOB_ID", job.paddedNumber());
        return variables;
    }

    static String script(AmplifyBuildSpec spec, String output, String cache) {
        StringBuilder script = new StringBuilder("cd " + quoted(spec.buildPath()) + "\nfloci_root=$PWD\n");
        if (!spec.cached().isEmpty()) {
            script.append("""
                    if [ -f %1$s ]; then
                      echo '# Restoring the cache'
                      tar -xf %1$s || echo 'The cache could not be restored.'
                      rm -f %1$s
                    fi
                    """.formatted(quoted(cache)));
        }
        spec.beforeArtifacts().forEach(phase -> append(script, phase));
        script.append("""
                (
                  cd "$floci_root"
                  floci_output=%1$s
                  if [ ! -d "$floci_output" ]; then
                    floci_output=./.amplify-hosting
                  fi
                  if [ ! -d "$floci_output" ]; then
                    echo %2$s
                    exit 1
                  fi
                  mkdir -p %3$s
                  cp -RL "$floci_output/." %3$s/
                )
                """.formatted(quoted("./" + spec.baseDirectory()),
                quoted("The baseDirectory " + spec.baseDirectory() + " does not exist."), quoted(output)));
        append(script, spec.postBuild());
        if (!spec.cached().isEmpty()) {
            // Unquoted, with no field separator, a pattern becomes the names it matches and nothing else.
            script.append("""
                    (
                      set +e
                      cd "$floci_root"
                      shopt -s globstar dotglob nullglob
                      IFS=
                      floci_kept=()
                      for floci_pattern in %1$s; do
                        for floci_path in $floci_pattern; do
                          if [ -e "$floci_path" ]; then floci_kept+=("./$floci_path"); fi
                        done
                      done
                      if [ ${#floci_kept[@]} -gt 0 ]; then
                        echo '# Saving the cache'
                        printf '%%s\\0' "${floci_kept[@]}" | tar -cf %2$s --null -T - || {
                          echo 'The cache could not be saved.'
                          rm -f %2$s
                        }
                      fi
                      exit 0
                    )
                    """.formatted(String.join(" ", spec.cached().stream().map(AmplifyBuilder::quoted).toList()),
                    quoted(cache)));
        }
        return script.toString();
    }

    /**
     * The tests start at the project's root again, and what is in their folder is taken however they end. AWS runs
     * {@code postTest} also after a failed {@code test}, for its artifacts (aws-amplify/amplify-hosting issue 589), so
     * it runs as the shell ends, in a shell of its own that starts where the tests stopped.
     */
    static String testScript(AmplifyBuildSpec spec, Tests tests, String output) {
        StringBuilder script = new StringBuilder("""
                cd %1$s
                floci_root=$PWD
                floci_take() {
                  cd "$floci_root"
                  if [ -d %2$s ]; then
                    mkdir -p %3$s
                    cp -RL %2$s/. %3$s/ || echo 'Not every artifact of the tests could be copied.'
                  fi
                }
                floci_tested=
                floci_end() {
                  floci_status=$?
                  set +e
                  if [ -n "$floci_tested" ]; then
                    (
                      set -e
                """.formatted(quoted(spec.buildPath()), quoted("./" + tests.baseDirectory()), quoted(output)));
        append(script, tests, AmplifyBuildSpec.POST_TEST);
        script.append("""
                      true
                    )
                    floci_post=$?
                    [ $floci_status -ne 0 ] || floci_status=$floci_post
                  fi
                """);
        if (!tests.files().isEmpty() || tests.report() != null) {
            script.append("  floci_take\n");
        }
        script.append("""
                  exit $floci_status
                }
                trap floci_end EXIT
                """);
        append(script, tests, AmplifyBuildSpec.PRE_TEST);
        script.append("floci_tested=1\n");
        append(script, tests, AmplifyBuildSpec.TEST);
        return script.toString();
    }

    private static void append(StringBuilder script, Tests tests, String phaseName) {
        tests.phases().stream().filter(phase -> phase.name().equals(phaseName)).forEach(phase -> append(script, phase));
    }

    private static void append(StringBuilder script, Phase phase) {
        if (phase.commands().isEmpty()) {
            return;
        }
        script.append("echo ").append(quoted("## " + phase.name())).append('\n');
        for (String command : phase.commands()) {
            script.append("echo ").append(quoted("# " + command)).append('\n').append(command).append('\n');
        }
    }

    private static String quoted(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }

    // --------------------------------------------------------------- the files to deploy

    static Predicate<Path> deployed(List<String> patterns) {
        List<PathMatcher> matchers = new ArrayList<>();
        for (String pattern : patterns) {
            matchers.add(FileSystems.getDefault().getPathMatcher("glob:" + pattern));
            if (pattern.startsWith("**/")) {
                // It means the files at the root too.
                matchers.add(FileSystems.getDefault().getPathMatcher("glob:" + pattern.substring(3)));
            }
        }
        return path -> matchers.stream().anyMatch(matcher -> matcher.matches(path));
    }

    private void restoreCache(String containerId, AmplifyBuildSpec spec, Path work) throws IOException {
        Path cache = work.resolve(CACHE);
        if (Files.exists(cache) && !spec.cached().isEmpty()) {
            RetryingTarCopier.copyFile(dockerClient, containerId, FOLDER, CACHE, cache, 0644);
        }
        Files.deleteIfExists(cache);
    }

    /** Fetches what the build keeps. A cache that is too large is left out, since a build works without one. */
    private void keepCache(String containerId, AmplifyBuildSpec spec, Path work, Log output) throws IOException {
        if (spec.cached().isEmpty()) {
            return;
        }
        try (InputStream archive = dockerClient
                .copyArchiveFromContainerCmd(containerId, FOLDER + "/" + CACHE).exec();
             TarArchiveInputStream entries = new TarArchiveInputStream(archive)) {
            TarArchiveEntry entry = entries.getNextEntry();
            if (entry != null && entry.getSize() <= AmplifySiteFiles.MAX_BYTES) {
                Files.copy(entries, work.resolve(CACHE));
            } else {
                output.line("The cache is too large to keep.");
            }
        } catch (NotFoundException e) {
            LOG.debugv("An Amplify build has none of the files it asks to cache: {0}", e.getMessage());
        }
    }

    private void copyTested(String containerId, Tests tests, Path work) throws IOException {
        Path all = Files.createDirectories(work.resolve(TEST_FILES + "-all"));
        try {
            containers.copyOutput(containerId, TESTED, all, path -> true, false);
        } catch (NotFoundException e) {
            LOG.debugv("The tests of an Amplify build have no artifacts: {0}", e.getMessage());
            return;
        }
        Path kept = Files.createDirectories(work.resolve(TEST_FILES));
        Predicate<Path> wanted = deployed(tests.files());
        Predicate<Path> report = tests.report() == null ? path -> false : deployed(List.of(tests.report()));
        for (Path file : AmplifySiteFiles.filesOf(all)) {
            Path name = all.relativize(file);
            if (report.test(name) && !Files.exists(work.resolve(TEST_REPORT))) {
                Files.copy(file, work.resolve(TEST_REPORT));
            }
            if (wanted.test(name)) {
                Path target = kept.resolve(name);
                Files.createDirectories(target.getParent());
                Files.move(file, target);
            }
        }
    }
}
