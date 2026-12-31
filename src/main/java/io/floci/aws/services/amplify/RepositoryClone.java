package io.floci.aws.services.amplify;

import io.floci.aws.services.amplify.BuildContainers.Build;
import io.floci.aws.services.amplify.BuildContainers.Log;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Clones the repository of an app in the container of its build, to {@link BuildContainers#SOURCE}. */
public final class RepositoryClone {

    private static final Logger LOG = Logger.getLogger(RepositoryClone.class);

    private RepositoryClone() {
    }

    /** The commit a build is of. */
    public record Commit(String id, double time, String author, String message) {
    }

    /**
     * What a clone of {@code repository} is run with.
     *
     * @param ref      a branch or a tag
     * @param commitId the commit to build, or null for the latest of {@code ref}
     */
    public static Map<String, String> variables(String repository, String ref, String commitId) {
        return variables(repository, ref, null, commitId);
    }

    /** @param fetched the full name of a reference that is no branch and no tag, to use in place of {@code ref} */
    public static Map<String, String> variables(String repository, String ref, String fetched, String commitId) {
        Map<String, String> variables = new LinkedHashMap<>();
        // Without a token Git asks for no password, which nothing could answer.
        variables.put("GIT_TERMINAL_PROMPT", "0");
        variables.put("FLOCI_REPOSITORY", repository);
        variables.put("FLOCI_BRANCH", ref);
        variables.put("FLOCI_FETCH", fetched == null ? "" : fetched);
        variables.put("FLOCI_COMMIT", commitId == null ? "" : commitId);
        return variables;
    }

    /** Clones with {@code variables}, those of {@link #variables} and, for a private repository, {@link #login}. */
    public static Commit run(BuildContainers containers, Build build, Map<String, String> variables, Log log)
            throws IOException {
        containers.run(build, "/", variables, script(BuildContainers.FOLDER), log);
        String[] lines = containers.read(build.containerId(), BuildContainers.FOLDER + "/commit")
                .orElseThrow(() -> new IOException("The clone has no commit.")).split("\n", 4);
        return new Commit(lines[0], Double.parseDouble(lines[1]), lines[2], lines[3].strip());
    }

    /** What Git signs in to {@code repository} with, and to no other host. Empty for one that is not at an HTTP URL. */
    public static Map<String, String> login(String repository, String token) {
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
    static String script(String folder) {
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
                if [ -n "$FLOCI_FETCH" ]; then
                  git clone --quiet --no-checkout -- "$FLOCI_REPOSITORY" %2$s
                  cd %2$s
                  git fetch --quiet origin "$FLOCI_FETCH"
                  git checkout --quiet --detach FETCH_HEAD
                else
                  git clone --quiet --branch="$FLOCI_BRANCH" -- "$FLOCI_REPOSITORY" %2$s
                  cd %2$s
                fi
                if [ -n "$FLOCI_COMMIT" ]; then
                  commit=$(git rev-parse --verify --quiet --end-of-options "$FLOCI_COMMIT^{commit}") || {
                    echo "The branch has no commit $FLOCI_COMMIT."
                    exit 1
                  }
                  git checkout --quiet --detach "$commit"
                fi
                git log -1 --format='%%H%%n%%ct%%n%%an%%n%%s' > %3$s
                """.formatted(folder, folder + "/source", folder + "/commit");
    }
}
