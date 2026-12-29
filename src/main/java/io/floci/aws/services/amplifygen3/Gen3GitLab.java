package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplifygen3.Gen3GitClient.Answer;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException.Kind;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** GitLab's REST API, in version 4. */
final class Gen3GitLab implements Gen3GitProvider {

    private static final int PER_PAGE = 100;

    private final Gen3GitClient client;
    private final String api;

    Gen3GitLab(Gen3GitClient client, String api) {
        this.client = client;
        this.api = api;
    }

    @Override
    public String user(String token) throws GitProviderException {
        return get("/user", token).body().path("username").stringValue("");
    }

    /** A connection to GitLab is of a user, whose projects are also those of the groups they are a member of. */
    @Override
    public String organization(String name, String token) throws GitProviderException {
        throw new GitProviderException(Kind.REFUSED, "The token is of another GitLab user than " + name + ".");
    }

    @Override
    public Listed<Repository> repositories(Gen3GitConnection connection, int page, int size)
            throws GitProviderException {
        Answer answer = get("/projects?membership=true&order_by=last_activity_at&sort=desc&per_page=" + size
                + "&page=" + page, connection.token());
        List<Repository> found = answer.body().valueStream().map(project -> {
            JsonNode changed = project.path("last_activity_at");
            return new Repository(project.path("path").stringValue(""),
                    project.path("path_with_namespace").stringValue(""),
                    project.path("default_branch").stringValue(""),
                    changed.isString() ? OffsetDateTime.parse(changed.stringValue()).toInstant() : null,
                    project.path("http_url_to_repo").stringValue(null));
        }).toList();
        return new Listed<>(found, answer.more());
    }

    @Override
    public Listed<String> branches(Gen3GitConnection connection, String repository, int page, int size)
            throws GitProviderException {
        Answer answer = get(path(repository) + "/repository/branches?per_page=" + size + "&page=" + page,
                connection.token());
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
        return get(path(repository) + "/repository/commits/" + commit, connection.token()).body().path("message")
                .stringValue("");
    }

    @Override
    public File file(Gen3GitConnection connection, String repository, String path, String branch, int maxBytes)
            throws GitProviderException {
        String file = path(repository) + "/repository/files/" + Gen3GitClient.encoded(path);
        String ref = "?ref=" + Gen3GitClient.encoded(branch);
        // Asked for first, since the answer has the whole file in it.
        List<String> about = client.headers(api + file + ref, connection.token(), "X-Gitlab-Blob-Id", "X-Gitlab-Size");
        long size = Long.parseLong(about.get(1));
        // The raw file, since the other answer has text in another encoding as UTF-8.
        return new File(about.get(0), size, size > maxBytes ? null
                : client.bytes(api + file + "/raw" + ref, connection.token()));
    }

    @Override
    public Folder folder(Gen3GitConnection connection, String repository, String path, String branch)
            throws GitProviderException {
        Folder folder = new Folder(new ArrayList<>(), new ArrayList<>());
        Answer answer;
        int page = 1;
        do {
            answer = get(path(repository) + "/repository/tree?path=" + Gen3GitClient.encoded(path) + "&ref="
                    + Gen3GitClient.encoded(branch) + "&per_page=" + PER_PAGE + "&page=" + page++,
                    connection.token());
            for (JsonNode entry : answer.body()) {
                folder.add(entry, entry.path("path").stringValue(""), Set.of("tree"), Set.of("blob"));
            }
        } while (answer.more());
        return folder;
    }

    private static String path(String repository) {
        return "/projects/" + Gen3GitClient.encoded(repository);
    }

    private Answer get(String path, String token) throws GitProviderException {
        return client.get(api + path, token, Map.of());
    }
}
