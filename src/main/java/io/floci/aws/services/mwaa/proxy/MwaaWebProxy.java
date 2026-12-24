package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.core.common.BackendAuthenticator;
import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.services.mwaa.MwaaEnvironmentManager;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.KeyCertOptions;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * HTTP relay for a single MWAA environment's webserver traffic.
 *
 * <p>Every request is transparently forwarded to the backend Airflow container's internal
 * {@code host:8080} and the response streamed back verbatim, using the same Vert.x
 * {@code HttpClient}/{@code HttpServer} style as {@code ElbV2DataPlane} — except for
 * {@code POST /aws_mwaa/cli}, which this proxy intercepts itself: it validates the
 * {@code Authorization: Bearer <token>} header against the token(s) minted by
 * {@code CreateCliToken} for this environment, then runs the request body (the raw Airflow CLI
 * command, e.g. {@code "dags list"}) inside the Airflow container and returns the
 * AWS-documented {@code {"stdout": "<base64>", "stderr": "<base64>"}} shape.
 *
 * <p>{@code POST /aws_mwaa/login} is intercepted too. A valid {@code CreateWebLoginToken} token in
 * its {@code token} form field signs in to Airflow's own login form as its {@link AirflowUser}, and
 * the response hands back Airflow's {@code session} cookie with a redirect to {@code /home}, the
 * cookie Amazon MWAA's REST API guide has clients send to {@code /api/v1}. On Airflow 3 the same guide moves the
 * login to {@code POST /pluginsv2/aws_mwaa/login}, answered with {@code 200} and Airflow's API token in the
 * {@code _token} cookie, which clients send to {@code /api/v2} as a bearer token.
 *
 * <p>With IAM Identity Center on, users sign in through {@link IdentityCenterLogin} only: the guide keeps the token
 * login for environments without it.
 */
public class MwaaWebProxy {

    private static final Logger LOG = Logger.getLogger(MwaaWebProxy.class);
    private static final String CLI_PATH = "/aws_mwaa/cli";
    private static final String LOGIN_PATH = "/aws_mwaa/login";
    private static final String AIRFLOW_LOGIN_PATH = "/login/";
    private static final String LOGIN_PATH_V3 = "/pluginsv2/aws_mwaa/login";
    private static final String AIRFLOW_TOKEN_PATH = "/auth/token";
    static final String TOKEN_COOKIE = "_token";
    private static final String USERS_PATH = "/api/v1/users";
    private static final String USERS_PATH_V3 = "/auth/fab/v1/users";
    private static final String API_ROOT = "/api/v1";
    private static final String API_ROOT_V3 = "/api/v2";
    /** Amazon MWAA ends an InvokeRestApi call after 10 seconds and fails one whose response exceeds 6 MB. */
    private static final Duration REST_API_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_REST_API_RESPONSE_BYTES = 6 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CSRF_TOKEN_INPUT = Pattern.compile("<input[^>]*name=\"csrf_token\"[^>]*>");
    private static final Pattern VALUE_ATTRIBUTE = Pattern.compile("value=\"([^\"]*)\"");
    // CLI execs get their own small pool, shared by name across environments, so a burst of
    // slow Docker execs cannot occupy the Vert.x worker pool the rest of the emulator uses.
    private static final String CLI_WORKER_POOL_NAME = "mwaa-cli";
    private static final int CLI_WORKER_POOL_SIZE = 4;

    private final String environmentName;
    private final Vertx vertx;
    private final String backendHost;
    private final int backendPort;
    private final TokenValidator cliTokenValidator;
    private final CliExecutor cliExecutor;
    private final WebLogins webLogins;
    /** By username, the last sign-in still setting up its Airflow user, which the user's next one waits for. */
    private final Map<String, Future<AirflowAccount>> settingUp = new HashMap<>();
    private final AirflowAccount airflowAccount;
    private final boolean airflow3;
    private final WorkerExecutor cliWorkers;

    private final Duration restApiTimeout;
    /** {@code null} for an environment without IAM Identity Center. */
    private final IdentityCenterLogin identityCenterLogin;

    private HttpServer server;
    private HttpClient client;

    public MwaaWebProxy(String environmentName, Vertx vertx, String backendHost, int backendPort,
                        TokenValidator cliTokenValidator, CliExecutor cliExecutor,
                        WebLogins webLogins, AirflowAccount airflowAccount,
                        IdentityCenterSignIn identityCenter) {
        this(environmentName, vertx, backendHost, backendPort, cliTokenValidator, cliExecutor, webLogins,
                airflowAccount, identityCenter, REST_API_TIMEOUT);
    }

    MwaaWebProxy(String environmentName, Vertx vertx, String backendHost, int backendPort,
                 TokenValidator cliTokenValidator, CliExecutor cliExecutor, WebLogins webLogins,
                 AirflowAccount airflowAccount, IdentityCenterSignIn identityCenter, Duration restApiTimeout) {
        this.environmentName = environmentName;
        this.vertx = vertx;
        this.backendHost = backendHost;
        this.backendPort = backendPort;
        this.cliTokenValidator = cliTokenValidator;
        this.cliExecutor = cliExecutor;
        this.webLogins = webLogins;
        this.airflowAccount = airflowAccount;
        this.restApiTimeout = restApiTimeout;
        this.airflow3 = MwaaEnvironmentManager.isAirflow3(airflowAccount.airflowVersion());
        this.identityCenterLogin = identityCenter == null ? null : new IdentityCenterLogin(vertx, environmentName,
                identityCenter, (teams, session) -> airflowToken(new AirflowCall(), airflowAccount, teams, session),
                this::tokenCookie);
        this.cliWorkers = vertx.createSharedWorkerExecutor(CLI_WORKER_POOL_NAME, CLI_WORKER_POOL_SIZE);
    }

    /** Starts listening on {@code proxyPort} over plain HTTP, blocking until bound (or throwing on failure). */
    public void start(int proxyPort) throws Exception {
        start(proxyPort, null);
    }

    /**
     * Starts listening on {@code proxyPort}, blocking until bound (or throwing on failure). With
     * {@code serverKeyCertOptions} the proxy serves HTTPS with that key and certificate.
     */
    public void start(int proxyPort, KeyCertOptions serverKeyCertOptions) throws Exception {
        client = vertx.createHttpClient(new HttpClientOptions()
                .setConnectTimeout(5000)
                .setKeepAlive(true));
        HttpServerOptions serverOptions = new HttpServerOptions()
                .setHost("0.0.0.0")
                .setPort(proxyPort);
        if (serverKeyCertOptions != null) {
            serverOptions.setSsl(true).setKeyCertOptions(serverKeyCertOptions);
        }
        server = vertx.createHttpServer(serverOptions);
        server.requestHandler(this::handleRequest);
        try {
            server.listen().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            // The manager only tracks proxies that started, so release what this one holds here.
            stop();
            throw new IllegalStateException("Could not bind MWAA web proxy for environment "
                    + environmentName + " on port " + proxyPort, e.getCause() != null ? e.getCause() : e);
        } catch (TimeoutException e) {
            stop();
            throw new IllegalStateException("Timed out binding MWAA web proxy for environment "
                    + environmentName + " on port " + proxyPort, e);
        }
        LOG.infov("MWAA web proxy started for environment {0} on port {1} -> {2}:{3}",
                environmentName, String.valueOf(proxyPort), backendHost, String.valueOf(backendPort));
    }

    public void stop() {
        if (server != null) {
            server.close();
        }
        if (client != null) {
            client.close();
        }
        cliWorkers.close();
    }

    private void handleRequest(HttpServerRequest req) {
        if (req.method() == HttpMethod.POST && CLI_PATH.equals(req.path())) {
            handleCli(req);
        } else if (req.method() == HttpMethod.POST && (airflow3 ? LOGIN_PATH_V3 : LOGIN_PATH).equals(req.path())) {
            handleLogin(req);
        } else if (identityCenterLogin == null || !identityCenterLogin.handle(req)) {
            forward(req);
        }
    }

    private void handleCli(HttpServerRequest req) {
        String token = extractBearerToken(req.getHeader("Authorization"));
        if (token == null || !cliTokenValidator.isValid(environmentName, token)) {
            req.response().setStatusCode(401)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"message\":\"Missing or invalid CLI token\"}");
            return;
        }
        req.bodyHandler(body -> {
            String command = body.toString(StandardCharsets.UTF_8).trim();
            // The Docker exec can block for up to 30 seconds, so keep it off the event loop.
            // Unordered: independent CLI calls should not queue behind each other.
            cliWorkers.<ContainerExec.Result>executeBlocking(() -> cliExecutor.execute(command), false)
                    .onSuccess(result -> {
                        String stdoutB64 = Base64.getEncoder().encodeToString(result.stdout().getBytes(StandardCharsets.UTF_8));
                        String stderrB64 = Base64.getEncoder().encodeToString(result.stderr().getBytes(StandardCharsets.UTF_8));
                        req.response()
                                .putHeader("Content-Type", "application/json")
                                .end("{\"stdout\":\"" + stdoutB64 + "\",\"stderr\":\"" + stderrB64 + "\"}");
                    })
                    .onFailure(e -> {
                        LOG.warnv("MWAA CLI exec failed for environment {0}: {1}", environmentName, e.getMessage());
                        req.response().setStatusCode(500)
                                .putHeader("Content-Type", "application/json")
                                .end("{\"message\":\"" + escapeJson(e.getMessage()) + "\"}");
                    });
        });
    }

    private void handleLogin(HttpServerRequest req) {
        if (identityCenterLogin != null) {
            req.response().setStatusCode(403)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"message\":\"This environment's users sign in with IAM Identity Center\"}");
            return;
        }
        req.setExpectMultipart(true);
        req.endHandler(ignored -> {
            String token = req.getFormAttribute("token");
            Optional<AirflowUser> user = token == null ? Optional.empty() : webLogins.userOf(environmentName, token);
            if (user.isEmpty()) {
                req.response().setStatusCode(401)
                        .putHeader("Content-Type", "application/json")
                        .end("{\"message\":\"Missing, invalid or expired web login token\"}");
                return;
            }
            AirflowCall call = new AirflowCall();
            Future<AirflowAccount> account = accountOf(call, user.get());
            Future<Void> signIn = airflow3
                    ? account.compose(its -> airflowToken(call, its, Set.of(), null))
                            .compose(airflowToken -> req.response()
                                    .putHeader("Set-Cookie", tokenCookie(airflowToken, req.isSSL()))
                                    .end())
                    : account.compose(its -> signInToAirflow(call, its)).compose(cookies -> {
                        HttpServerResponse response = req.response().setStatusCode(302).putHeader("Location", "/home");
                        cookies.forEach(cookie -> response.headers().add("Set-Cookie", cookie));
                        return response.end();
                    });
            signIn.onFailure(e -> {
                LOG.warnv("MWAA web login failed for environment {0}: {1}", environmentName, e.getMessage());
                if (req.response().headWritten()) {
                    return;
                }
                req.response().setStatusCode(502)
                        .putHeader("Content-Type", "application/json")
                        .end("{\"message\":\"" + escapeJson(e.getMessage()) + "\"}");
            });
        });
    }

    /**
     * Signs in through Airflow's login form the way a browser does: GET it for the CSRF token and
     * the anonymous session cookie, POST the account's credentials back with both, and return the
     * {@code Set-Cookie} headers of the redirect Airflow answers a successful sign-in with.
     */
    private Future<List<String>> signInToAirflow(AirflowCall call, AirflowAccount account) {
        return call.open(backendRequest(HttpMethod.GET, AIRFLOW_LOGIN_PATH))
                .compose(get -> send(get, null, loginPage -> loginPage.body()
                        .map(body -> Map.entry(loginPage, body.toString(StandardCharsets.UTF_8)))))
                .compose(loginPage -> call.open(backendRequest(HttpMethod.POST, AIRFLOW_LOGIN_PATH))
                        .compose(post -> {
                            String cookie = sessionCookie(loginPage.getKey().cookies());
                            if (cookie != null) {
                                post.putHeader("Cookie", cookie);
                            }
                            post.putHeader("Content-Type", "application/x-www-form-urlencoded");
                            return send(post, loginForm(csrfToken(loginPage.getValue()), account),
                                    response -> response.body().compose(ignored -> signedInCookies(response)));
                        }));
    }

    /**
     * Sends the request with its reader already in place. A response's body is lost to a reader attached after it
     * arrives, which a caller off the event loop can be too late for.
     */
    private static <T> Future<T> send(HttpClientRequest request, Buffer body,
                                      Function<HttpClientResponse, Future<T>> reader) {
        Future<T> answer = request.response().compose(reader);
        if (body == null) {
            request.end();
        } else {
            request.end(body);
        }
        return answer;
    }

    /**
     * An API token for the account, from the endpoint Airflow 3's Flask-AppBuilder auth manager serves. The auth
     * manager of an environment with IAM Identity Center has the token name {@code teams} as the ones of its user, and
     * the {@code session} their requests are checked under, null for none.
     */
    private Future<String> airflowToken(AirflowCall call, AirflowAccount account, Set<String> teams,
                                        String session) {
        ObjectNode credentials = JSON.createObjectNode()
                .put("username", account.username())
                .put("password", account.password());
        if (!teams.isEmpty()) {
            teams.forEach(credentials.putArray("teams")::add);
        }
        if (session != null) {
            credentials.put("session", session);
        }
        return call.open(backendRequest(HttpMethod.POST, AIRFLOW_TOKEN_PATH))
                .compose(request -> send(request.putHeader("Content-Type", "application/json"),
                        Buffer.buffer(credentials.toString()), response -> response.body().compose(body -> {
                    String token = response.statusCode() == 201
                            ? JSON.readTree(body.getBytes()).path("access_token").asString("") : "";
                    return token.isEmpty()
                            ? Future.failedFuture("Airflow did not accept the sign-in (HTTP "
                                    + response.statusCode() + ")")
                            : Future.succeededFuture(token);
                })));
    }

    /** The header a request to Airflow's REST API carries for the account. */
    private Future<Map.Entry<String, String>> signedIn(AirflowCall call, AirflowAccount account) {
        return airflow3
                ? airflowToken(call, account, Set.of(), null)
                        .map(token -> Map.entry("Authorization", "Bearer " + token))
                : signInToAirflow(call, account).map(cookies -> Map.entry("Cookie", sessionCookie(cookies)));
    }

    /**
     * The Airflow account of {@code user}, made at their first sign-in. It has the default roles they are allowed,
     * and keeps the custom ones it was given in Airflow: "Any of the 5 default roles (such as Admin) not authorized by
     * IAM which are added using the Apache Airflow UI will be removed on next user log-in".
     */
    private synchronized Future<AirflowAccount> accountOf(AirflowCall call, AirflowUser user) {
        if (user.isAdmin()) {
            return Future.succeededFuture(airflowAccount);
        }
        // One at a time for a user: Airflow 3.0 answers 500 to two requests creating the same one at once.
        String username = user.username();
        Future<AirflowAccount> before = settingUp.getOrDefault(username, Future.succeededFuture());
        Future<AirflowAccount> account = before.otherwiseEmpty().compose(ignored -> setUpAccount(call, user)
                .timeout(restApiTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .onFailure(e -> call.end()));
        settingUp.put(username, account);
        account.onComplete(ignored -> isSetUp(username, account));
        return account;
    }

    private synchronized void isSetUp(String username, Future<AirflowAccount> account) {
        settingUp.remove(username, account);
    }

    private Future<AirflowAccount> setUpAccount(AirflowCall call, AirflowUser user) {
        AirflowAccount account = new AirflowAccount(user.username(), passwordOf(user), airflowAccount.airflowVersion());
        String users = airflow3 ? USERS_PATH_V3 : USERS_PATH;
        String own = users + "/" + SigV4Canonicalization.uriEncode(user.username());
        return signedIn(call, airflowAccount)
                .compose(admin -> usersApi(call, HttpMethod.GET, own, admin, null).compose(found -> {
                    if (found.statusCode() != 401 || !airflow3) {
                        return Future.succeededFuture(Map.entry(admin, found));
                    }
                    // Airflow 3.0 still serves these from Flask-AppBuilder's own API, which takes no API token.
                    Map.Entry<String, String> basic = basicCredentials();
                    return usersApi(call, HttpMethod.GET, own, basic, null).map(answer -> Map.entry(basic, answer));
                }))
                .compose(looked -> {
                    Map.Entry<String, String> admin = looked.getKey();
                    AirflowRestResponse found = looked.getValue();
                    if (found.statusCode() == 200) {
                        return usersApi(call, HttpMethod.PATCH, own + "?update_mask=roles,password", admin,
                                accountBody(user, account, found.body()));
                    }
                    if (found.statusCode() != 404) {
                        return Future.succeededFuture(found);
                    }
                    return usersApi(call, HttpMethod.POST, users, admin, accountBody(user, account, null));
                })
                .compose(answer -> answer.statusCode() / 100 == 2 ? Future.succeededFuture(account)
                        : Future.failedFuture("Airflow did not set the roles of " + user.username() + " (HTTP "
                                + answer.statusCode() + ")"));
    }

    /** The account with the default roles the user is allowed, and those of {@code held}'s that are no default. */
    private static ObjectNode accountBody(AirflowUser user, AirflowAccount account, JsonNode held) {
        Set<String> names = new LinkedHashSet<>(user.roles());
        if (held != null) {
            for (JsonNode role : held.path("roles")) {
                String name = role.path("name").asString("");
                if (!name.isEmpty() && !user.defaultRoles().contains(name)) {
                    names.add(name);
                }
            }
        }
        // Airflow requires an email of its own for each user, and a last name, which may be a space.
        ObjectNode body = JSON.createObjectNode().put("username", account.username())
                .put("password", account.password()).put("email", account.username())
                .put("first_name", user.name()).put("last_name", " ");
        names.forEach(name -> body.withArray("roles").addObject().put("name", name));
        return body;
    }

    private Future<AirflowRestResponse> usersApi(AirflowCall call, HttpMethod method, String uri,
                                                 Map.Entry<String, String> credentials, ObjectNode body) {
        return call.open(backendRequest(method, uri)).compose(request -> send(
                request.putHeader(credentials.getKey(), credentials.getValue())
                        .putHeader("Content-Type", "application/json"),
                body == null ? null : Buffer.buffer(body.toString()), response -> limitedBody(response)
                        .map(answered -> new AirflowRestResponse(response.statusCode(), jsonOf(answered)))));
    }

    private Map.Entry<String, String> basicCredentials() {
        String credentials = airflowAccount.username() + ":" + airflowAccount.password();
        return Map.entry("Authorization", "Basic "
                + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
    }

    /** The password of the user's Airflow account, the same at each sign-in and known only to this environment. */
    private String passwordOf(AirflowUser user) {
        try {
            return HexFormat.of().formatHex(BackendAuthenticator.hmac(
                    airflowAccount.password().getBytes(StandardCharsets.UTF_8),
                    user.username().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not derive the password of an Airflow account", e);
        }
    }

    /**
     * The cookie Airflow 3's own sign-in sets. From 3.1 its UI leaves the cookie to the server, so scripts cannot
     * read it; the 3.0 UI reads the token from it.
     */
    private String tokenCookie(String token, boolean secure) {
        return TOKEN_COOKIE + "=" + token + "; Path=/"
                + (MwaaEnvironmentManager.isAtLeast(airflowAccount.airflowVersion(), 3, 1) ? "; HttpOnly" : "")
                + (secure ? "; Secure" : "");
    }

    /**
     * Calls Airflow's REST API as {@code user}, for {@code InvokeRestApi}, waiting for the answer. The time
     * limit covers the sign-in too. When it passes, the request still running ends, and none is sent after it.
     */
    AirflowRestResponse callRestApi(InvokeRestApiRequest request, AirflowUser user) throws IOException {
        AirflowCall call = new AirflowCall();
        Future<AirflowRestResponse> answer = accountOf(call, user).compose(account -> signedIn(call, account))
                .compose(credentials -> call.open(backendRequest(HttpMethod.valueOf(request.method()),
                                restApiUri(airflow3 ? API_ROOT_V3 : API_ROOT, request)))
                        .compose(backend -> {
                            backend.putHeader(credentials.getKey(), credentials.getValue())
                                    .putHeader("Accept", "application/json");
                            Buffer body = null;
                            if (!isAbsent(request.body())) {
                                backend.putHeader("Content-Type", "application/json");
                                body = Buffer.buffer(request.body().toString());
                            }
                            return send(backend, body, response -> limitedBody(response)
                                    .map(answered -> new AirflowRestResponse(response.statusCode(), jsonOf(answered))));
                        }));
        try {
            return answer.toCompletionStage().toCompletableFuture()
                    .get(restApiTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.end();
            throw new IOException("The Apache Airflow REST API did not answer within "
                    + restApiTimeout.toSeconds() + " seconds", e);
        } catch (ExecutionException e) {
            throw new IOException("The Apache Airflow REST API call failed: " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            call.end();
            Thread.currentThread().interrupt();
            throw new IOException("The Apache Airflow REST API call was interrupted", e);
        }
    }

    /**
     * The path as given, escapes and query included, with every character a URI's path or query cannot hold escaped,
     * and the query parameters.
     */
    static String restApiUri(String apiRoot, InvokeRestApiRequest request) {
        String path = apiRoot + SigV4Canonicalization.percentEncode(request.path(), MwaaWebProxy::isLegalInPathOrQuery);
        if (isAbsent(request.queryParameters())) {
            return path;
        }
        List<String> query = new ArrayList<>();
        for (Map.Entry<String, JsonNode> parameter : request.queryParameters().properties()) {
            // A list repeats its parameter, as Airflow's list filters expect.
            Iterable<JsonNode> values = parameter.getValue().isArray() ? parameter.getValue()
                    : List.of(parameter.getValue());
            for (JsonNode value : values) {
                if (!value.isNull()) {
                    query.add(SigV4Canonicalization.uriEncode(parameter.getKey()) + "="
                            + SigV4Canonicalization.uriEncode(value.isString() ? value.stringValue() : value.toString()));
                }
            }
        }
        return query.isEmpty() ? path : path + (path.contains("?") ? "&" : "?") + String.join("&", query);
    }

    /** RFC 3986's characters of a path and a query, and {@code %} for an escape the caller wrote. */
    private static boolean isLegalInPathOrQuery(int b) {
        return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9'
                || "-._~!$&'()*+,;=:@/?%".indexOf(b) >= 0;
    }

    private static boolean isAbsent(JsonNode document) {
        return document == null || document.isNull();
    }

    private static Future<Buffer> limitedBody(HttpClientResponse response) {
        Promise<Buffer> promise = Promise.promise();
        Buffer body = Buffer.buffer();
        response.exceptionHandler(promise::tryFail);
        response.endHandler(ignored -> promise.tryComplete(body));
        response.handler(chunk -> {
            if (body.length() + chunk.length() > MAX_REST_API_RESPONSE_BYTES) {
                promise.tryFail("the response exceeds 6 MB");
                response.request().reset();
            } else {
                body.appendBuffer(chunk);
            }
        });
        return promise.future();
    }

    /** Airflow's JSON answer; a text one becomes a JSON string. */
    private static JsonNode jsonOf(Buffer body) {
        if (body.length() == 0) {
            return null;
        }
        try {
            return JSON.readTree(body.getBytes());
        } catch (JacksonException e) {
            LOG.debugv("The Airflow REST API answered with text instead of JSON: {0}", e.getMessage());
            return JSON.getNodeFactory().stringNode(body.toString(StandardCharsets.UTF_8));
        }
    }

    private RequestOptions backendRequest(HttpMethod method, String uri) {
        return new RequestOptions()
                .setHost(backendHost)
                .setPort(backendPort)
                .setURI(uri)
                .setMethod(method);
    }

    private static Future<List<String>> signedInCookies(HttpClientResponse response) {
        String location = response.getHeader("Location");
        if (response.statusCode() != 302 || sessionCookie(response.cookies()) == null
                || !leavesTheLoginForm(location)) {
            return Future.failedFuture("Airflow did not accept the sign-in (HTTP "
                    + response.statusCode() + (location != null ? ", redirected to " + location : "") + ")");
        }
        return Future.succeededFuture(response.cookies());
    }

    /**
     * Whether a sign-in's redirect leads away from the login form. Flask-AppBuilder answers refused
     * credentials with a redirect back to it, carrying a session cookie that only holds the flashed
     * message.
     */
    static boolean leavesTheLoginForm(String location) {
        if (location == null || location.isBlank()) {
            return false;
        }
        try {
            String path = URI.create(location).getPath();
            return path != null && !path.startsWith("/login");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String csrfToken(String loginPage) {
        Matcher input = CSRF_TOKEN_INPUT.matcher(loginPage);
        if (!input.find()) {
            return null;
        }
        Matcher value = VALUE_ATTRIBUTE.matcher(input.group());
        return value.find() ? value.group(1) : null;
    }

    static String sessionCookie(List<String> setCookieHeaders) {
        for (String header : setCookieHeaders) {
            if (header.startsWith("session=")) {
                int end = header.indexOf(';');
                return end >= 0 ? header.substring(0, end) : header;
            }
        }
        return null;
    }

    static Buffer loginForm(String csrfToken, AirflowAccount account) {
        String form = "username=" + URLEncoder.encode(account.username(), StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(account.password(), StandardCharsets.UTF_8);
        if (csrfToken != null) {
            form += "&csrf_token=" + URLEncoder.encode(csrfToken, StandardCharsets.UTF_8);
        }
        return Buffer.buffer(form);
    }

    private void forward(HttpServerRequest req) {
        MultiMap headers = HttpRelay.endToEnd(req.headers());
        if (identityCenterLogin != null && !identityCenterLogin.isSignedIn(req)) {
            // Airflow then answers as it does anyone who is not signed in, and its UI leads to the sign-in.
            headers.remove("Cookie").remove("Authorization");
        }
        req.bodyHandler(body -> HttpRelay.forward(client, req, body, backendHost, backendPort, headers));
    }

    static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null) {
            return null;
        }
        String prefix = "Bearer ";
        if (!authorizationHeader.regionMatches(true, 0, prefix, 0, prefix.length())) {
            return null;
        }
        String token = authorizationHeader.substring(prefix.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private static String escapeJson(String message) {
        return message == null ? "" : message.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** Determines which path/method combination is routed to the CLI handler. Used by tests. */
    public static boolean isCliRequest(String method, String path) {
        return "POST".equalsIgnoreCase(method) && CLI_PATH.equals(path);
    }

    /** The requests one call sends to Airflow in turn, so that ending it resets the running one and sends no other. */
    private final class AirflowCall {

        private HttpClientRequest running;
        private boolean ended;

        Future<HttpClientRequest> open(RequestOptions options) {
            return client.request(options).compose(this::track);
        }

        private synchronized Future<HttpClientRequest> track(HttpClientRequest request) {
            if (ended) {
                request.reset();
                return Future.failedFuture("the call has already ended");
            }
            running = request;
            return Future.succeededFuture(request);
        }

        synchronized void end() {
            ended = true;
            if (running != null) {
                running.reset();
            }
        }
    }

    @FunctionalInterface
    public interface TokenValidator {
        boolean isValid(String environmentName, String token);
    }

    /** Whom a web login token signs in, empty for a token that is not valid. */
    @FunctionalInterface
    public interface WebLogins {
        Optional<AirflowUser> userOf(String environmentName, String token);
    }

    /** An Airflow web UI account a valid web login token signs in as, on an Airflow of {@code airflowVersion}. */
    public record AirflowAccount(String username, String password, String airflowVersion) {
    }

    @FunctionalInterface
    public interface CliExecutor {
        ContainerExec.Result execute(String cliCommand) throws Exception;
    }
}
