package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplify.SiteServerProxy.Unreachable;
import io.floci.aws.services.amplifygen3.Gen3Databases.AuthDatabase;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The sign-in of the backends: passes the requests for {@code /auth} on to the instance of the branch in
 * {@link Gen3AuthSidecar}, which is set up when it is first asked, and checks the tokens of the users.
 */
@ApplicationScoped
public class Gen3Auth {

    private static final Logger LOG = Logger.getLogger(Gen3Auth.class);
    /**
     * Carries the cookies of a browser app on another site, which keeps them itself as the browser would not. The
     * header alone selects that, as the client SDK documents it in its {@code token-mode} module.
     */
    private static final String SESSION = "x-amplifygen3-session";
    /** Answers with the cookies to keep, a JSON array of {@code Set-Cookie} lines. */
    static final String SET_SESSION = "X-AmplifyGen3-Set-Session";
    private static final String TRUSTED = "x-trusted-origins";
    private static final String SIGNED = "x-signed";
    private static final String KEY = "x-floci-key";
    /** The sidecar's, on an answer to a request that ran nothing. */
    private static final String INSTANCE = "x-instance";
    private static final Set<String> KEPT_BACK = Set.of("apikey", "authorization", SESSION, TRUSTED, SIGNED, KEY);
    // The first installs Better Auth.
    private static final Duration SET_UP_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(30);

    private final Gen3AuthSidecar sidecar;
    private final Gen3Databases databases;
    private final Gen3BranchStore branches;
    private final Gen3BackendHost host;
    private final SiteServerProxy proxy;
    private final Gen3AuthEmails emails;
    private final Gen3AuthProviders providers;
    private final ObjectMapper mapper;
    private final Map<String, Instance> instances = new ConcurrentHashMap<>();
    /** Where the sidecar was last asked, or null before that and after it was not there. */
    private volatile EndpointInfo endpoint;

    @Inject
    public Gen3Auth(Gen3AuthSidecar sidecar, Gen3Databases databases, Gen3BranchStore branches, Gen3BackendHost host,
                    SiteServerProxy proxy, Gen3AuthEmails emails, Gen3AuthProviders providers, ObjectMapper mapper) {
        this.sidecar = sidecar;
        this.databases = databases;
        this.branches = branches;
        this.host = host;
        this.proxy = proxy;
        this.emails = emails;
        this.providers = providers;
        this.mapper = mapper;
    }

    /** How the instance of a branch was last set up, or null before it was. Its monitor is held while it is set up. */
    private static final class Instance {
        private volatile SetUp last;
    }

    private record SetUp(String settings, Map<String, String> secrets, String url, boolean ownPool) {
    }

    /** Whether a token is a user's. {@code claims} is null for one that is refused, and {@code ended} says why. */
    record Verified(JsonNode claims, boolean ended) {

        static final Verified INVALID = new Verified(null, false);
    }

    /**
     * Blocks while the sidecar and the database of the branch start.
     *
     * @param call    the request, with its whole path
     * @param body    its whole body, or null for none
     * @param trusted the origins it names that are sites of the environment
     * @param signed  whether AWS credentials signed it, so that it may ask as an admin
     */
    Response.ResponseBuilder answer(Gen3Branch branch, Call call, byte[] body, List<String> trusted,
                                    boolean signed) {
        Optional<String> unsupported = Gen3AuthEmails.unsupported(call.headers());
        if (unsupported.isPresent()) {
            return Gen3DataApi.error(400, "UNSUPPORTED_LOCALE",
                    "The backend does not support the language " + unsupported.get() + ".");
        }
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        String session = null;
        for (Map.Entry<String, String> header : call.headers()) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            if (name.equals(SESSION)) {
                session = header.getValue();
            }
            if (!KEPT_BACK.contains(name)) {
                headers.add(header);
            }
        }
        boolean tokenMode = session != null;
        if (tokenMode) {
            headers.removeIf(header -> header.getKey().equalsIgnoreCase(HttpHeaders.COOKIE));
            if (!session.isBlank()) {
                headers.add(Map.entry(HttpHeaders.COOKIE, session));
            }
        }
        if (!trusted.isEmpty()) {
            headers.add(Map.entry(TRUSTED, array(trusted)));
        }
        if (signed) {
            headers.add(Map.entry(SIGNED, "true"));
        }
        try {
            Reply reply = emails.send(branch, call.headers(), ask(branch, new Call(call.method(), call.host(),
                    instance(branch) + call.uri(), headers, null, -1, call.timeout()), body));
            return (tokenMode ? withSession(reply) : reply).toResponse();
        } catch (SocketTimeoutException e) {
            LOG.warnv("The sign-in of {0} did not answer in time", branch.arn());
            return Gen3DataApi.error(504, "GATEWAY_TIMEOUT", "The backend did not answer in time.");
        } catch (IOException | SQLException | RuntimeException e) {
            LOG.warnv(e, "The sign-in of {0} is not available", branch.arn());
            return unavailable();
        }
    }

    /** The answer when the sign-in, or its database, does not run. The client SDK sends such a request again. */
    static Response.ResponseBuilder unavailable() {
        return Gen3DataApi.error(503, "DATABASE_UNAVAILABLE", "The sign-in of the backend is not available.")
                .header(HttpHeaders.RETRY_AFTER, 1);
    }

    /** {@code reply} with its cookies in the header that a browser app reads, and not as cookies. */
    private Reply withSession(Reply reply) {
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        List<String> cookies = new ArrayList<>();
        for (Map.Entry<String, String> header : reply.headers()) {
            if (header.getKey().equalsIgnoreCase(HttpHeaders.SET_COOKIE)) {
                cookies.add(header.getValue());
            } else {
                headers.add(header);
            }
        }
        if (!cookies.isEmpty()) {
            headers.add(Map.entry(SET_SESSION, array(cookies)));
        }
        return new Reply(reply.status(), headers, reply.length(), reply.body(), reply.exchange());
    }

    private String array(List<String> values) {
        ArrayNode array = mapper.createArrayNode();
        values.forEach(array::add);
        return array.toString();
    }

    /** Whether {@code token} is of a user of the branch whose session goes on. */
    Verified verify(Gen3Branch branch, String token) throws IOException, SQLException {
        // Any other text needs no container.
        if (!host.url(branch).equals(issuer(token))) {
            return Verified.INVALID;
        }
        byte[] body = mapper.createObjectNode().put("token", token).toString().getBytes(StandardCharsets.UTF_8);
        try (Reply reply = ask(branch, new Call("POST", "localhost", instance(branch) + "/verify", List.of(), null, -1,
                VERIFY_TIMEOUT), body)) {
            JsonNode answer = read(reply);
            if (reply.status() != 200) {
                throw new IOException("The token could not be checked: "
                        + answer.path("message").stringValue("status " + reply.status()));
            }
            return answer.has("claims") ? new Verified(answer.get("claims"), false)
                    : new Verified(null, "ended".equals(answer.path("refused").stringValue("")));
        }
    }

    private String issuer(String token) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return null;
        }
        try {
            return mapper.readTree(Base64.getUrlDecoder().decode(parts[1])).path("iss").stringValue(null);
        } catch (JacksonException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Asks the instance of the branch, once more after it is set up when it has run nothing of the request. */
    private Reply ask(Gen3Branch branch, Call call, byte[] body) throws IOException, SQLException {
        Instance instance = instances.computeIfAbsent(branch.id(), id -> new Instance());
        SetUp wanted = new SetUp(branch.auth(), branch.authSecrets(), host.url(branch),
                providers.haveOwnPool(Gen3AuthSettings.of(branch.auth())));
        SetUp known = instance.last;
        if (wanted.equals(known)) {
            try {
                Reply reply = send(call, body);
                if (header(reply, INSTANCE).isEmpty()) {
                    return reply;
                }
                reply.close();
            } catch (Unreachable e) {
                LOG.debugv(e, "The sign-in of {0} has stopped", branch.arn());
            }
        }
        synchronized (instance) {
            // Another request can have set it up meanwhile.
            if (instance.last == known || !wanted.equals(instance.last)) {
                setUp(branch, wanted);
                instance.last = wanted;
            }
        }
        Reply reply = send(call, body);
        Optional<String> refused = header(reply, INSTANCE);
        if (refused.isPresent()) {
            reply.close();
            throw new IOException("The sidecar refused the request: " + refused.get());
        }
        return reply;
    }

    private void setUp(Gen3Branch branch, SetUp wanted) throws IOException, SQLException {
        AuthDatabase database = databases.authDatabase(branch, () -> branches.inAnyAccount(branch.id()).isPresent());
        ObjectNode request = mapper.createObjectNode().put("baseURL", wanted.url()).put("secret", database.secret());
        request.putObject("database").put("host", database.host()).put("port", 5432).put("user", Gen3Databases.AUTH)
                .put("database", Gen3Databases.DATABASE);
        JsonNode settings = Gen3AuthSettings.of(wanted.settings());
        ObjectNode options = Gen3AuthSettings.options(settings, wanted.url());
        ObjectNode plugins = Gen3AuthSettings.plugins(settings, wanted.url());
        providers.add(settings, wanted.secrets(), options, plugins);
        request.set("options", options);
        request.set("plugins", plugins);
        try (Reply reply = send(new Call("PUT", "localhost", instance(branch), List.of(), null, -1, SET_UP_TIMEOUT),
                request.toString().getBytes(StandardCharsets.UTF_8))) {
            if (reply.status() != 200) {
                throw new IOException("The sign-in could not be set up: "
                        + read(reply).path("message").stringValue("status " + reply.status()));
            }
        }
        LOG.infov("The sign-in of {0} is set up", branch.arn());
    }

    /** Asks the sidecar where it last was. Only one that is not there any more is looked for, and started, again. */
    private Reply send(Call call, byte[] body) throws IOException {
        EndpointInfo known = endpoint;
        if (known == null) {
            known = locate();
            endpoint = known;
        }
        List<Map.Entry<String, String>> headers = new ArrayList<>(call.headers());
        headers.add(Map.entry(KEY, sidecar.key()));
        try {
            return proxy.send(known, new Call(call.method(), call.host(), call.uri(), headers,
                    body == null ? null : new ByteArrayInputStream(body), body == null ? -1 : body.length,
                    call.timeout()));
        } catch (Unreachable e) {
            endpoint = null;
            throw e;
        }
    }

    private EndpointInfo locate() throws IOException {
        URI server = URI.create(sidecar.ensureReady());
        if (!"http".equalsIgnoreCase(server.getScheme())) {
            throw new IOException("FLOCI_SERVICES_AMPLIFYGEN3_AUTH_URL has to be an http:// URL, and is " + server);
        }
        return new EndpointInfo(server.getHost(), server.getPort() < 0 ? 80 : server.getPort());
    }

    private JsonNode read(Reply reply) throws IOException {
        try {
            return mapper.readTree(reply.body() == null ? new byte[0] : reply.body().readAllBytes());
        } catch (JacksonException e) {
            throw new IOException("The sidecar answered with the status " + reply.status() + " and no JSON.", e);
        }
    }

    private static Optional<String> header(Reply reply, String name) {
        return reply.headers().stream().filter(header -> header.getKey().equalsIgnoreCase(name))
                .map(Map.Entry::getValue).filter(Objects::nonNull).findFirst();
    }

    private static String instance(Gen3Branch branch) {
        return "/instances/" + branch.id();
    }
}
