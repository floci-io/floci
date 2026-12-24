package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.DeviceCode;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.Role;
import io.floci.aws.services.mwaa.proxy.IdentityCenterSignIn.SignInException;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The sign-in pages of an environment with IAM Identity Center on, before an Airflow that only issues its token. */
@ResourceLock(ParallelLocks.PORTS)
class IdentityCenterLoginTest {

    private static final String PATH = "/aws_mwaa/identity-center";

    private final HttpClient client = HttpClient.newHttpClient();
    private final FakeSignIn signIn = new FakeSignIn();
    private volatile String credentials;
    private Vertx vertx;
    private MwaaWebProxy proxy;
    private String url;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        HttpServer airflow = vertx.createHttpServer()
                .requestHandler(req -> {
                    boolean token = "/auth/token".equals(req.path());
                    if (token) {
                        req.bodyHandler(body -> credentials = body.toString());
                    }
                    req.response().setStatusCode(token ? 201 : 200)
                            .end(token ? "{\"access_token\":\"a.jwt.token\"}" : "forwarded " + req.uri()
                                    + (req.getHeader("Cookie") == null ? "" : " with " + req.getHeader("Cookie"))
                                    + (req.getHeader("Authorization") == null ? "" : " as a client"));
                })
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        proxy = new MwaaWebProxy("000000000000/us-east-1/env1", vertx, "127.0.0.1", airflow.actualPort(),
                (environmentName, token) -> false, command -> new ContainerExec.Result(0, "", "", false),
                (environmentName, token) -> Optional.of(AirflowUser.ADMIN),
                new MwaaWebProxy.AirflowAccount("admin", "pw", "3.3.1"), signIn);
        int port = FreePorts.anyInterfacePort();
        proxy.start(port);
        url = "http://127.0.0.1:" + port;
    }

    @AfterEach
    void tearDown() throws Exception {
        proxy.stop();
        vertx.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url + path));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String cookie, String name, String value) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url + path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(
                        name + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8)));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Starts a sign-in and returns the browser's cookie. */
    private String start(String next) throws Exception {
        HttpResponse<String> started = post(PATH, null, "next", next);
        assertEquals(303, started.statusCode(), started.body());
        assertEquals(PATH, location(started));
        String cookie = cookieOf(started);
        assertTrue(cookie.contains("; HTTPOnly"), cookie);
        return cookie.substring(0, cookie.indexOf(';'));
    }

    private static String cookieOf(HttpResponse<String> response) {
        return response.headers().firstValue("Set-Cookie").orElseThrow();
    }

    private static String location(HttpResponse<String> response) {
        return response.headers().firstValue("Location").orElseThrow();
    }

    @Test
    void airflowsLoginPageIsReplacedAndEverythingElseIsForwarded() throws Exception {
        HttpResponse<String> page = get("/auth/login/?next=http%3A%2F%2Flocalhost%2Fdags%3Ftag%3D%22a%22", null);

        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("Sign in with IAM Identity Center"), page.body());
        assertEquals("forwarded /dags", get("/dags", null).body());
        assertEquals("forwarded /auth/logout", get("/auth/logout", null).body());
    }

    @Test
    void aUserWithOnePermissionSetIsSignedInOnceTheCodeIsConfirmed() throws Exception {
        String cookie = start("http://localhost:8080/dags?tag=a");

        HttpResponse<String> waiting = get(PATH, cookie);
        assertEquals(200, waiting.statusCode());
        assertTrue(waiting.body().contains("SMCL-BTVJ"), waiting.body());
        assertTrue(waiting.body().contains("href=\"http://floci/device?user_code=SMCL-BTVJ\""), waiting.body());
        assertTrue(waiting.body().contains("http-equiv=\"refresh\""), waiting.body());

        signIn.roles = List.of(new Role("Airflow", "arn:aws:sso:::permissionSet/Airflow", Duration.ofHours(1)));
        HttpResponse<String> signedIn = get(PATH, cookie);

        assertEquals(303, signedIn.statusCode());
        assertEquals("/dags?tag=a", location(signedIn));
        assertEquals("_token=a.jwt.token; Path=/; HttpOnly; Max-Age=3600", cookieOf(signedIn));
        assertEquals(400, get(PATH, cookie).statusCode());
    }

    @Test
    void aUserWithSeveralPermissionSetsSelectsOne() throws Exception {
        String cookie = start("/");
        assertEquals(PATH, location(post(PATH + "/role", cookie, "role", "Admins")));
        signIn.roles = List.of(new Role("Admins", "arn:aws:sso:::permissionSet/Admins", Duration.ofHours(2)),
                new Role("Readers", "arn:aws:sso:::permissionSet/Readers", Duration.ofMinutes(15)));

        HttpResponse<String> choice = get(PATH, cookie);
        assertTrue(choice.body().contains("Select Your Role"), choice.body());
        assertFalse(choice.body().contains("http-equiv=\"refresh\""), choice.body());
        assertEquals(PATH, location(post(PATH + "/role", cookie, "role", "Others")));
        HttpResponse<String> signedIn = post(PATH + "/role", cookie, "role", "Readers");

        assertEquals("/", location(signedIn));
        assertTrue(cookieOf(signedIn).endsWith("Max-Age=900"), cookieOf(signedIn));
        assertEquals(1, signIn.answers);
    }

    @Test
    void airflowsTokenIsAskedForWithTheTeamsOfTheUser() throws Exception {
        signIn.roles = List.of(new Role("Airflow", "arn:aws:sso:::permissionSet/Airflow", Duration.ofHours(1)));
        signIn.teams = Set.of("ml-ops");

        assertEquals(303, get(PATH, start("/")).statusCode());

        assertEquals("{\"username\":\"admin\",\"password\":\"pw\",\"teams\":[\"ml-ops\"]}", credentials);
    }

    @Test
    void airflowGetsATokenOnlyWhileItsSessionLasts() throws Exception {
        String token = "_token=a.jwt.token";
        assertEquals("forwarded /dags", get("/dags", token).body());

        signIn.roles = List.of(new Role("Airflow", "arn:aws:sso:::permissionSet/Airflow", Duration.ofHours(1)));
        get(PATH, start("/"));
        assertEquals("forwarded /dags with " + token, get("/dags", token).body());
        assertEquals("forwarded /dags as a client", getAs("Bearer a.jwt.token").body());
        assertEquals("forwarded /dags", getAs("Bearer another.jwt.token").body());
        assertEquals("forwarded /dags", getAs("Basic YWRtaW46cHc=").body());

        signIn.roles = List.of(new Role("Airflow", "arn:aws:sso:::permissionSet/Airflow", Duration.ZERO));
        get(PATH, start("/"));
        assertEquals("forwarded /dags", get("/dags", token).body());
        assertEquals("forwarded /dags", getAs("Bearer a.jwt.token").body());
    }

    private HttpResponse<String> getAs(String authorization) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url + "/dags")).header("Authorization", authorization)
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aRefusedSignInShowsItsReason() throws Exception {
        String cookie = start("/");
        signIn.failure = new SignInException(403, "Your account does not have access");
        HttpResponse<String> refused = get(PATH, cookie);
        signIn.failure = new SignInException(502, "Unable to start sign-in");
        HttpResponse<String> notStarted = post(PATH, null, "next", "/");

        assertEquals(403, refused.statusCode());
        assertTrue(refused.body().contains("Your account does not have access"), refused.body());
        assertEquals(502, notStarted.statusCode());
        assertTrue(notStarted.body().contains("Unable to start sign-in"), notStarted.body());
    }

    @Test
    void aBrowserThatDidNotStartTheSignInOrIsTooLateStartsAgain() throws Exception {
        signIn.roles = List.of(new Role("Airflow", "arn:aws:sso:::permissionSet/Airflow", Duration.ofHours(1)));
        start("/");
        signIn.expiresAt = Instant.now().minusSeconds(1);
        String expired = start("/");

        for (String cookie : new String[] {null, "mwaa_sign_in_000000000000-us-east-1-env1=guess", expired}) {
            HttpResponse<String> response = get(PATH, cookie);
            assertEquals(400, response.statusCode());
            assertTrue(response.body().contains("Please restart the sign-in process."), response.body());
            assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
        }
        assertEquals(0, signIn.answers);
    }

    @Test
    void aWebLoginTokenDoesNotGoRoundTheSignIn() throws Exception {
        HttpResponse<String> response = post("/pluginsv2/aws_mwaa/login", null, "token", "good-token");

        assertEquals(403, response.statusCode());
        assertTrue(response.headers().firstValue("Set-Cookie").isEmpty());
    }

    @Test
    void theTokenNamesTheSessionTheUsersRequestsAreCheckedUnder() throws Exception {
        signIn.roles = List.of(new Role("Viewer", "arn:aws:sso:::permissionSet/Viewer", Duration.ofHours(1)));
        signIn.session = "session-1";

        HttpResponse<String> response = get(PATH, start("/dags"));

        assertEquals(303, response.statusCode(), response.body());
        assertTrue(credentials.contains("\"session\":\"session-1 of user-1 as Viewer\""), credentials);
    }

    @Test
    void theSignInLeadsBackToAirflowOnly() {
        assertEquals("/dags?a=b", IdentityCenterLogin.localPath("https://other.example/dags?a=b"));
        assertEquals("/x", IdentityCenterLogin.localPath("//other.example/x"));
        for (String next : new String[] {null, "", "https://a//other.example", "javascript:x",
                "/\\other.example", "/auth/login?next=/", "dags"}) {
            assertEquals("/", IdentityCenterLogin.localPath(next), next);
        }
    }

    private static final class FakeSignIn implements IdentityCenterSignIn {

        private volatile List<Role> roles;
        private volatile Set<String> teams = Set.of();
        private volatile SignInException failure;
        private volatile Instant expiresAt = Instant.now().plusSeconds(600);
        private volatile int answers;
        private volatile String session;

        @Override
        public DeviceCode start() {
            refuse();
            return new DeviceCode("device", "SMCL-BTVJ", "http://floci/device?user_code=SMCL-BTVJ", expiresAt);
        }

        @Override
        public synchronized Optional<User> user(DeviceCode code) {
            refuse();
            if (roles != null) {
                answers++;
            }
            return Optional.ofNullable(roles).map(list -> new User("user-1", list, teams, teams));
        }

        @Override
        public Optional<String> session(User user, Role role) {
            return Optional.ofNullable(session).map(name -> name + " of " + user.id() + " as " + role.name());
        }

        private void refuse() {
            if (failure != null) {
                throw failure;
            }
        }
    }
}
