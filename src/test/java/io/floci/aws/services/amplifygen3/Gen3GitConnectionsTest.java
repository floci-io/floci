package io.floci.aws.services.amplifygen3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.File;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.Folder;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.Repository;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3GitConnectionsTest {

    private static final String REGION = "us-east-1";
    private static final String CONSOLE = "https://us-east-1.console.aws.amazon.com/amplify/home";
    private static final String GITHUB = "GITHUB";
    private static final String GITLAB = "GITLAB";
    private static final String SHOP = "/repos/ann/shop";

    private record Reply(int status, String body, Map<String, String> headers) {
    }

    /** What the provider answers, by the path with its query as it is sent. Everything else is a 404. */
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final MutableClock clock = new MutableClock();
    private final AccountAwareStorageBackend<Gen3GitConnection> stored =
            AccountAwareStorageBackend.inMemory("000000000000");
    private volatile String authorization;
    private HttpServer provider;
    private Gen3GitClient client;
    private Gen3GitConnections connections;
    private Gen3GitConnectController page;

    @BeforeEach
    void start() throws IOException {
        provider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        provider.createContext("/", this::answer);
        provider.start();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn("http://floci.test:4566");
        when(config.tls().enabled()).thenReturn(false);
        when(config.tls().extraCaPath()).thenReturn(Optional.empty());
        client = new Gen3GitClient(config, JacksonConfig.jsonMapper());
        String url = "http://127.0.0.1:" + provider.getAddress().getPort();
        connections = new Gen3GitConnections(stored, Map.of(GITHUB, new Gen3GitHub(client, url), GITLAB,
                new Gen3GitLab(client, url + "/api/v4")), config, new RegionResolver(REGION, "000000000000"), clock);
        page = new Gen3GitConnectController(connections);
        reply("/user", "{\"login\":\"Ann\"}");
        reply("/api/v4/user", "{\"username\":\"ann\"}");
    }

    private void answer(HttpExchange exchange) throws IOException {
        authorization = exchange.getRequestHeaders().getFirst("Authorization");
        Reply reply = replies.getOrDefault(exchange.getRequestURI().toString(), new Reply(404, "{}", Map.of()));
        reply.headers().forEach(exchange.getResponseHeaders()::set);
        byte[] body = reply.body().getBytes(StandardCharsets.ISO_8859_1);
        boolean head = "HEAD".equals(exchange.getRequestMethod());
        exchange.sendResponseHeaders(reply.status(), head ? -1 : body.length);
        if (!head) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    @AfterEach
    void stop() throws IOException {
        client.close();
        provider.stop(0);
    }

    @Test
    void aTokenConnectsItsAccountOnce() {
        String state = begin(GITHUB);
        assertEquals(200, page.ask(state).getStatus());

        Response connected = page.connect(state, " secret ", "");

        assertEquals(200, connected.getStatus());
        assertEquals("Bearer secret", authorization);
        Gen3GitConnection connection = connections.list(null, null, REGION).items().getFirst();
        assertEquals(new Gen3GitConnection(REGION, GITHUB, "Ann", false, "secret", connection.webhook(),
                connection.secret()), connection);
        String shown = connected.getEntity().toString();
        for (String part : List.of("href=\"" + CONSOLE + "\"", connections.payloadUrl(connection),
                connection.secret())) {
            assertTrue(shown.contains(part), shown);
        }
        assertTrue(connections.list(null, null, "eu-west-1").items().isEmpty());
        assertEquals(400, page.connect(state, "secret", "").getStatus());
        assertFalse(connections.list(null, null, REGION).items().toString().contains("secret"));

        connections.delete(request(GITHUB, "ann"), REGION);
        connections.delete(request(GITHUB, "ann"), REGION);
        assertTrue(stored.scanAllAccounts().isEmpty());
    }

    @Test
    void anAuthorizationLastsTenMinutes() {
        String state = begin(GITHUB);
        clock.advance(Duration.ofMinutes(10));

        assertEquals(400, page.ask(state).getStatus());
        assertEquals(400, page.connect(state, "secret", null).getStatus());
        assertEquals(400, page.ask(null).getStatus());
        assertTrue(stored.scanAllAccounts().isEmpty());
    }

    @Test
    void aTokenTheProviderRefusesCanBeEnteredAgain() {
        replies.put("/user", new Reply(401, "{}", Map.of()));
        String state = begin(GITHUB);

        assertEquals(403, page.connect(state, "wrong", null).getStatus());
        assertEquals(400, page.connect(state, "a\nb", null).getStatus());
        assertTrue(stored.scanAllAccounts().isEmpty());

        reply("/user", "{\"login\":\"Ann\"}");
        assertEquals(200, page.connect(state, "right", null).getStatus());
    }

    @Test
    void onlyTheConsoleIsReturnedTo() {
        for (String url : List.of("http://console.aws.amazon.com/", "https://console.aws.amazon.com.evil.test/",
                "https://evilconsole.aws.amazon.com/", "https://console.aws.amazon.com@evil.test/", "/home", "a b")) {
            assertInvalid(() -> connections.startAuthorization(authorizationRequest(GITHUB, url), REGION));
        }
    }

    @Test
    void anOrganizationHasItsOwnConnection() {
        String state = begin(GITHUB);
        assertEquals(403, page.connect(state, "secret", "acme").getStatus());
        reply("/orgs/acme", "{\"login\":\"Acme\"}");
        reply("/orgs/acme/repos?per_page=1", "[]");
        assertEquals(200, page.connect(state, "secret", "acme").getStatus());
        reply("/orgs/Acme/repos?sort=full_name&per_page=50&page=1", "[{\"name\":\"site\",\"full_name\":\"Acme/site\","
                + "\"default_branch\":\"main\",\"updated_at\":\"2026-12-01T00:00:00Z\",\"clone_url\":\"u\"}]");

        assertEquals(List.of(new Repository("site", "Acme/site", "main", Instant.parse("2026-12-01T00:00:00Z"), "u")),
                connections.repositories(request(GITHUB, "ACME"), null, null, REGION).items());
        assertEquals(403, page.connect(begin(GITLAB), "secret", "acme").getStatus());
    }

    @Test
    void listsHaveThePagesOfTheProvider() {
        connect(GITHUB);
        replies.put(SHOP + "/branches?per_page=2&page=1", new Reply(200, "[{\"name\":\"a\"},{\"name\":\"b/c\"}]",
                Map.of("Link", "<https://x/?page=2>; rel=\"next\", <https://x/?page=2>; rel=\"last\"")));
        replies.put(SHOP + "/branches?per_page=2&page=2", new Reply(200, "[{\"name\":\"d\"}]",
                Map.of("Link", "<https://x/?page=1>; rel=\"prev\"")));

        PaginatedResult<String> first = connections.branches(shop(GITHUB), 2, null, REGION);
        assertEquals(List.of("a", "b/c"), first.items());
        PaginatedResult<String> second = connections.branches(shop(GITHUB), 2, first.nextToken(), REGION);
        assertEquals(List.of("d"), second.items());
        assertNull(second.nextToken());

        assertInvalid(() -> connections.branches(shop(GITHUB), 3, first.nextToken(), REGION));
        assertInvalid(() -> connections.branches(shop(GITHUB), 2, "0-2", REGION));
    }

    @Test
    void readsFilesAndFoldersOfGitHub() {
        connect(GITHUB);
        reply(SHOP, "{}");
        reply(SHOP + "/contents/src/a%20b.txt?ref=feature%2Fx",
                "{\"type\":\"file\",\"size\":2,\"sha\":\"s1\",\"content\":\"aGk=\\n\"}");
        reply(SHOP + "/contents/big?ref=main", "{\"type\":\"file\",\"size\":1048577,\"sha\":\"s2\",\"content\":\"\"}");
        reply(SHOP + "/contents/?ref=main", "[{\"type\":\"dir\",\"path\":\"src\"},{\"type\":\"file\",\"path\":"
                + "\"package.json\"},{\"type\":\"submodule\",\"path\":\"lib\"}]");

        File file = connections.file(at(shop(GITHUB), "FilePath", "src/a b.txt", "feature/x"), REGION);
        assertEquals("s1", file.sha());
        assertArrayEquals("hi".getBytes(StandardCharsets.UTF_8), file.content());
        assertEquals(new Folder(List.of("src"), List.of("package.json")),
                connections.folder(at(shop(GITHUB), "FolderPath", "/", "main"), REGION));
        for (String path : List.of("big", "missing", "/", "../../user", "a//b")) {
            assertInvalid(() -> connections.file(at(shop(GITHUB), "FilePath", path, "main"), REGION));
        }
        assertInvalid(() -> connections.folder(at(shop(GITHUB), "FolderPath", "big", "main"), REGION));
    }

    @Test
    void readsProjectsFilesAndFoldersOfGitLab() {
        connect(GITLAB);
        String project = "/api/v4/projects/group%2Fsub%2Fshop";
        reply("/api/v4/projects?membership=true&order_by=last_activity_at&sort=desc&per_page=50&page=1",
                "[{\"path\":\"shop\",\"path_with_namespace\":\"group/sub/shop\",\"default_branch\":null,"
                        + "\"last_activity_at\":\"2026-12-01T01:00:00.000+01:00\",\"http_url_to_repo\":\"u\"}]");
        replies.put(project + "/repository/files/src%2Fa.txt?ref=main", new Reply(200, "{}",
                Map.of("X-Gitlab-Blob-Id", "s1", "X-Gitlab-Size", "2")));
        reply(project + "/repository/files/src%2Fa.txt/raw?ref=main", "h\u00fc");
        replies.put(project + "/repository/files/big?ref=main", new Reply(200, "{}",
                Map.of("X-Gitlab-Blob-Id", "s2", "X-Gitlab-Size", "1048577")));
        replies.put(project + "/repository/tree?path=src&ref=main&per_page=100&page=1", new Reply(200,
                "[{\"type\":\"tree\",\"path\":\"src/app\"}]", Map.of("Link", "<https://x/>; rel=\"next\"")));
        reply(project + "/repository/tree?path=src&ref=main&per_page=100&page=2",
                "[{\"type\":\"blob\",\"path\":\"src/a.txt\"}]");
        ObjectNode shop = request(GITLAB, "ann").put("RepositoryPath", "group/sub/shop");

        assertEquals(List.of(new Repository("shop", "group/sub/shop", "", Instant.parse("2026-12-01T00:00:00Z"), "u")),
                connections.repositories(request(GITLAB, "ann"), null, null, REGION).items());
        File file = connections.file(at(shop, "FilePath", "src/a.txt", "main"), REGION);
        assertEquals("s1", file.sha());
        assertArrayEquals(new byte[] {'h', (byte) 0xFC}, file.content());
        assertInvalid(() -> connections.file(at(shop, "FilePath", "big", "main"), REGION));
        assertEquals(new Folder(List.of("src/app"), List.of("src/a.txt")),
                connections.folder(at(shop, "FolderPath", "/src/", "main"), REGION));
    }

    @Test
    void aProviderThatRefusesIsDisconnected() {
        assertEquals("GitConnectionDisconnectedException", refused(() ->
                connections.repositories(request(GITHUB, "ann"), null, null, REGION)));
        connect(GITHUB);
        assertEquals("GitConnectionDisconnectedException", refused(() ->
                connections.branches(shop(GITHUB), null, null, REGION)));
        assertEquals("GitConnectionDisconnectedException", refused(() ->
                connections.file(at(shop(GITHUB), "FilePath", "a", "main"), REGION)));
        String url = SHOP + "/branches?per_page=50&page=1";
        replies.put(url, new Reply(403, "{}", Map.of("X-RateLimit-Remaining", "0")));
        assertEquals("ThrottlingException", refused(() -> connections.branches(shop(GITHUB), null, null, REGION)));
        for (Reply unusable : List.of(new Reply(502, "", Map.of()), new Reply(200, "<html>", Map.of()),
                new Reply(301, "", Map.of("Location", "/user")))) {
            replies.put(url, unusable);
            assertEquals("InternalServerException", refused(() ->
                    connections.branches(shop(GITHUB), null, null, REGION)));
        }
        assertInvalid(() -> connections.branches(request(GITHUB, "ann").put("RepositoryPath", "a/b/c"), null, null,
                REGION));
        assertInvalid(() -> connections.branches(request(GITHUB, "ann").put("RepositoryPath", "../user"), null, null,
                REGION));
    }

    @Test
    void anAppNeedsARepositoryItsConnectedOwnerCanRead() {
        ObjectNode source = JacksonConfig.jsonMapper().createObjectNode();
        source.putObject("GitHubSource").put("RepositoryUrl", "https://github.com/ann/shop.git");
        connections.checkSource(source, REGION);

        connect(GITHUB);
        assertEquals("AccessDeniedException", refused(() -> connections.checkSource(source, REGION)));
        replies.put(SHOP, new Reply(502, "", Map.of()));
        assertEquals("InternalServerException", refused(() -> connections.checkSource(source, REGION)));
        replies.put(SHOP, new Reply(429, "", Map.of()));
        assertEquals("ThrottlingException", refused(() -> connections.checkSource(source, REGION)));
        reply(SHOP, "{}");
        connections.checkSource(source, REGION);
    }

    @Test
    void anAppCanHaveTheCloneUrlOfAGitLabProject() {
        connect(GITLAB);
        reply("/api/v4/projects/group%2Fsub%2Fshop", "{}");
        for (String url : List.of("https://gitlab.com/group/sub/shop", "https://gitlab.com/group/sub/shop.git")) {
            ObjectNode source = JacksonConfig.jsonMapper().createObjectNode();
            source.putObject("GitLabSource").put("RepositoryUrl", url).put("Owner", "ann");
            connections.checkSource(source, REGION);
        }
    }

    @Test
    void listsAllOfALargeFolderOfGitHub() {
        connect(GITHUB);
        ArrayNode contents = JacksonConfig.jsonMapper().createArrayNode();
        for (int i = 0; i < 1000; i++) {
            contents.addObject().put("type", "file").put("path", "src/app/" + i);
        }
        reply(SHOP + "/contents/src/app?ref=feature%2Fx", contents.toString());
        reply(SHOP + "/git/trees/feature%2Fx", "{\"tree\":[{\"path\":\"src\",\"type\":\"tree\",\"sha\":\"t1\"}]}");
        reply(SHOP + "/git/trees/t1", "{\"tree\":[{\"path\":\"app\",\"type\":\"tree\",\"sha\":\"t2\"}]}");
        reply(SHOP + "/git/trees/t2", "{\"tree\":[{\"path\":\"lib\",\"type\":\"tree\"},{\"path\":\"a.txt\",\"type\":"
                + "\"blob\"},{\"path\":\"module\",\"type\":\"commit\"}],\"truncated\":false}");
        ObjectNode request = at(shop(GITHUB), "FolderPath", "src/app", "feature/x");

        assertEquals(new Folder(List.of("src/app/lib"), List.of("src/app/a.txt")),
                connections.folder(request, REGION));
        reply(SHOP + "/git/trees/t2", "{\"tree\":[],\"truncated\":true}");
        assertEquals("InternalServerException", refused(() -> connections.folder(request, REGION)));
    }

    @Test
    void aTokenIsOnlyForItsProviderAndOwner() {
        connect(GITHUB);
        connect(GITLAB);

        assertEquals("secret", login("https://github.com/Ann/shop", null).get("FLOCI_TOKEN"));
        assertEquals("oauth2", login("https://gitlab.com/group/sub/shop.git", "ann").get("FLOCI_USER"));
        for (String url : List.of("http://github.com/ann/shop", "https://github.com.evil.test/ann/shop",
                "https://github.com/bob/shop", "https://gitlab.com/group/shop")) {
            assertEquals(Map.of(), login(url, null), url);
        }
    }

    // --------------------------------------------------------------- helpers

    private Map<String, String> login(String url, String owner) {
        return connections.login(new GitSource("main", url, owner), REGION);
    }

    private void reply(String url, String body) {
        replies.put(url, new Reply(200, body, Map.of()));
    }

    private String begin(String gitProvider) {
        String url = connections.startAuthorization(authorizationRequest(gitProvider, CONSOLE), REGION);
        String prefix = "http://floci.test:4566/_floci/amplifygen3/git-connections?state=";
        assertTrue(url.startsWith(prefix), url);
        return url.substring(prefix.length());
    }

    private void connect(String gitProvider) {
        assertEquals(200, page.connect(begin(gitProvider), "secret", null).getStatus());
    }

    private static ObjectNode authorizationRequest(String gitProvider, String url) {
        return JacksonConfig.jsonMapper().createObjectNode().put("Provider", gitProvider).put("RedirectUrl", url);
    }

    private static ObjectNode request(String gitProvider, String owner) {
        return JacksonConfig.jsonMapper().createObjectNode().put("Provider", gitProvider).put("Owner", owner);
    }

    private static ObjectNode shop(String gitProvider) {
        return request(gitProvider, "ann").put("RepositoryPath", "ann/shop");
    }

    private static ObjectNode at(ObjectNode request, String member, String path, String branch) {
        return request.deepCopy().put(member, path).put("Branch", branch);
    }

    private void assertInvalid(Executable call) {
        assertEquals("ValidationException", refused(call));
    }

    /** The error of {@code call}, which must leave the connections as they are. */
    private String refused(Executable call) {
        List<Gen3GitConnection> before = stored.scanAllAccounts();
        String code = assertThrows(AwsException.class, call).getErrorCode();
        assertEquals(before, stored.scanAllAccounts());
        return code;
    }
}
