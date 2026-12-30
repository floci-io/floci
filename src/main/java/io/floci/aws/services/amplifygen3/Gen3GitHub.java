package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.Gen3GitClient.Answer;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException.Kind;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** GitHub's REST API, in the version of 2022-11-28. */
final class Gen3GitHub implements Gen3GitProvider {

    private static final Map<String, String> HEADERS =
            Map.of("Accept", "application/vnd.github+json", "X-GitHub-Api-Version", "2022-11-28");

    /** GitHub lists no more entries of a folder than this as its contents. */
    private static final int MAX_CONTENTS = 1000;

    private final Gen3GitClient client;
    private final String api;

    Gen3GitHub(Gen3GitClient client, String api) {
        this.client = client;
        this.api = api;
    }

    @Override
    public String user(String token) throws GitProviderException {
        return get("/user", token).body().path("login").stringValue("");
    }

    @Override
    public String organization(String name, String token) throws GitProviderException {
        String path = "/orgs/" + Gen3GitClient.encoded(name);
        String login = get(path, token).body().path("login").stringValue("");
        get(path + "/repos?per_page=1", token);
        return login;
    }

    @Override
    public Listed<Repository> repositories(Gen3GitConnection connection, int page, int size)
            throws GitProviderException {
        String path = connection.organization()
                ? "/orgs/" + Gen3GitClient.encoded(connection.owner()) + "/repos?sort=full_name"
                : "/user/repos?affiliation=owner&sort=full_name";
        Answer answer = get(path + "&per_page=" + size + "&page=" + page, connection.token());
        List<Repository> found = answer.body().valueStream().map(repository -> new Repository(
                repository.path("name").stringValue(""), repository.path("full_name").stringValue(""),
                repository.path("default_branch").stringValue(""), time(repository.path("updated_at")),
                repository.path("clone_url").stringValue(null))).toList();
        return new Listed<>(found, answer.more());
    }

    private static Instant time(JsonNode value) {
        return value.isString() ? Instant.parse(value.stringValue()) : null;
    }

    @Override
    public Listed<String> branches(Gen3GitConnection connection, String repository, int page, int size)
            throws GitProviderException {
        Answer answer = get(path(repository) + "/branches?per_page=" + size + "&page=" + page, connection.token());
        return new Listed<>(answer.body().valueStream().map(branch -> branch.path("name").stringValue("")).toList(),
                answer.more());
    }

    @Override
    public void checkRepository(Gen3GitConnection connection, String repository) throws GitProviderException {
        get(path(repository), connection.token());
    }

    @Override
    public String commitMessage(Gen3GitConnection connection, String repository, String commit)
            throws GitProviderException {
        return get(path(repository) + "/commits/" + commit, connection.token()).body().path("commit").path("message")
                .stringValue("");
    }

    @Override
    public File file(Gen3GitConnection connection, String repository, String path, String branch, int maxBytes)
            throws GitProviderException {
        JsonNode found = contents(connection, repository, path, branch);
        if (!"file".equals(found.path("type").stringValue(""))) {
            throw new GitProviderException(Kind.REFUSED, path + " is no file.");
        }
        long size = found.path("size").asLong();
        return new File(found.path("sha").stringValue(""), size, size > maxBytes ? null
                : Base64.getMimeDecoder().decode(found.path("content").stringValue("")));
    }

    @Override
    public Folder folder(Gen3GitConnection connection, String repository, String path, String branch)
            throws GitProviderException {
        JsonNode found = contents(connection, repository, path, branch);
        if (!found.isArray()) {
            throw new GitProviderException(Kind.REFUSED, path + " is no folder.");
        }
        Folder folder = new Folder(new ArrayList<>(), new ArrayList<>());
        if (found.size() < MAX_CONTENTS) {
            for (JsonNode entry : found) {
                folder.add(entry, entry.path("path").stringValue(""), Set.of("dir"), Set.of("file", "symlink"));
            }
            return folder;
        }
        String above = path.isEmpty() ? "" : path + "/";
        for (JsonNode entry : tree(connection, repository, path, branch)) {
            folder.add(entry, above + entry.path("path").stringValue(""), Set.of("tree"), Set.of("blob"));
        }
        return folder;
    }

    /** The entries of a folder of any size, found from the root of the repository on. */
    private JsonNode tree(Gen3GitConnection connection, String repository, String path, String branch)
            throws GitProviderException {
        String trees = path(repository) + "/git/trees/";
        JsonNode tree = get(trees + Gen3GitClient.encoded(branch), connection.token()).body();
        for (String name : path.isEmpty() ? new String[0] : path.split("/")) {
            String sha = tree.path("tree").valueStream()
                    .filter(entry -> name.equals(entry.path("path").stringValue("")))
                    .map(entry -> entry.path("sha").stringValue("")).findFirst()
                    .orElseThrow(() -> new GitProviderException(Kind.REFUSED, path + " is no folder."));
            tree = get(trees + sha, connection.token()).body();
        }
        if (tree.path("truncated").asBoolean(false)) {
            throw new GitProviderException(Kind.FAILED, "GitHub does not list all of the folder " + path + ".");
        }
        return tree.path("tree");
    }

    private JsonNode contents(Gen3GitConnection connection, String repository, String path, String branch)
            throws GitProviderException {
        return get(path(repository) + "/contents/" + Gen3GitClient.encodedPath(path) + "?ref="
                + Gen3GitClient.encoded(branch), connection.token()).body();
    }

    private static String path(String repository) {
        return "/repos/" + Gen3GitClient.encodedPath(repository);
    }

    private Answer get(String path, String token) throws GitProviderException {
        return client.get(api + path, token, HEADERS);
    }
}
