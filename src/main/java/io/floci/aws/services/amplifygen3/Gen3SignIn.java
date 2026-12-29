package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.BoundedMaps;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.Html;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.ProviderException;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Oidc;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Team;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.identitystore.model.User;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Has the visitors of environments with access control sign in. The identity provider sends them to one host for all
 * sites, whose cookies a site does not see, so from there they get back to the site with a ticket for its cookie.
 *
 * <p>Who is signed in is kept in memory, so after a restart everyone signs in again.
 */
@ApplicationScoped
public class Gen3SignIn {

    /** Amplify User Guide, "Use an OIDC provider". The host is the same for every app. */
    static final String CALLBACK_PATH = "/callback";
    private static final String ORIGIN = "https://auth.amplify.app";
    private static final Pattern LOCAL_SITE =
            Pattern.compile(".+(\\.amplify\\.localhost(?:\\.floci\\.io)?(?::\\d+)?)", Pattern.CASE_INSENSITIVE);

    // AWS documents none of these.
    static final String TEAM_PATH = "/identity-center";
    static final String TICKET_PATH = "/_amplify/signed-in";
    static final String SESSION_COOKIE = "amplify-session";
    static final String VISITOR_COOKIE = "amplify-visitor";
    private static final Duration TO_SIGN_IN = Duration.ofMinutes(10);
    private static final Duration TEAM_SESSION = Duration.ofHours(8);
    private static final int DEFAULT_TOKEN_SECONDS = 3600;
    private static final int MAX_KEPT = 10_000;

    private final Gen3Access access;
    private final Gen3AccessStore store;
    private final Gen3Aliases aliases;
    private final Gen3OidcClient client;
    private final IdentityStoreService identityStores;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    // By the secret a browser has. The entries of each of the first two last equally long, so what goes first when
    // there are too many is what expires first.
    private final Map<String, Pending> pending = BoundedMaps.firstInFirstOut(MAX_KEPT);
    private final Map<String, Ticket> tickets = BoundedMaps.firstInFirstOut(MAX_KEPT);
    private final Map<String, Session> sessions = BoundedMaps.firstInFirstOut(MAX_KEPT);

    @Inject
    public Gen3SignIn(Gen3Access access, Gen3AccessStore store, Gen3Aliases aliases, Gen3OidcClient client,
                      IdentityStoreService identityStores, ObjectMapper objectMapper, Clock clock) {
        this.access = access;
        this.store = store;
        this.aliases = aliases;
        this.client = client;
        this.identityStores = identityStores;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * A request to a site.
     *
     * @param authority the host as the visitor sent it, with its port
     * @param session   the value of {@link #SESSION_COOKIE}, or null
     * @param visitor   the value of {@link #VISITOR_COOKIE}, or null
     */
    record Request(String scheme, String authority, String rawPath, String rawQuery, String session,
                   String visitor) {

        private String origin() {
            return scheme + "://" + authority;
        }

        private boolean secure() {
            return "https".equals(scheme);
        }
    }

    /** What access control has to say to a visitor. {@code refusal} is null for one that is let in. */
    record Verdict(Response refusal) {
    }

    /** A sign-in that has begun. {@code visitor} is the browser it began in, the only one it can end in. */
    private record Pending(String accountId, Gen3IdentityProvider provider, String visitor, String site,
                           String target, String callback, String nonce, String verifier, Instant expiresAt) {
    }

    private record Ticket(Pending pending, Session session, Instant expiresAt) {
    }

    /** Who a visitor signed in as. It is changed only by the thread that holds its monitor. */
    private static final class Session {

        private final String providerId;
        private final String userId;
        private JsonNode claims;
        private Instant expiresAt;
        private String refreshToken;

        private Session(String providerId, String userId, JsonNode claims, Instant expiresAt, String refreshToken) {
            this.providerId = providerId;
            this.userId = userId;
            this.claims = claims;
            this.expiresAt = expiresAt;
            this.refreshToken = refreshToken;
        }
    }

    // ------------------------------------------------------------- the gate

    /**
     * Called as the site's account.
     *
     * @param chosen what would serve the visitor, or null for nothing
     * @return empty where no sign-in is required
     */
    Optional<Verdict> check(Hosted hosted, Gen3Deployment chosen, Request request) {
        Optional<Gen3AccessControl> control =
                store.control(hosted.region(), hosted.appName(), hosted.environmentName());
        if (control.isEmpty() || !Gen3AccessControl.ALL_DEPLOYMENTS.equals(control.get().scope())
                && (chosen == null || isActive(chosen))) {
            return Optional.empty();
        }
        if (TICKET_PATH.equals(request.rawPath())) {
            return Optional.of(new Verdict(signedIn(request)));
        }
        Gen3IdentityProvider provider = access.providerOf(control.get());
        Optional<Session> session = Optional.ofNullable(sessions.get(request.session()))
                .filter(found -> found.providerId.equals(provider.id()));
        if (session.isEmpty() || !lasts(session.get(), provider)) {
            return Optional.of(new Verdict(begin(hosted.accountId(), provider, request)));
        }
        return Optional.of(new Verdict(admits(control.get(), provider, session.get()) ? null
                : page(403, "Access denied", "<p>You are signed in, but may not open this site.</p>")));
    }

    /** Whether the environment's own URL leads to the deployment. During a rollout it leads to two. */
    private boolean isActive(Gen3Deployment deployment) {
        return aliases.current(deployment.region(), deployment.appName(), deployment.environmentName())
                .filter(alias -> alias.serves(deployment.id())).isPresent();
    }

    private boolean admits(Gen3AccessControl control, Gen3IdentityProvider provider, Session session) {
        if (provider.team() != null) {
            return isIn(provider.team(), session.userId);
        }
        JsonNode claims;
        synchronized (session) {
            claims = session.claims;
        }
        return control.conditions() == null || control.conditions().stream().anyMatch(condition ->
                Gen3OidcClient.texts(claims.path(condition.key())).stream().anyMatch(condition::matches));
    }

    private boolean isIn(Team team, String userId) {
        return identityStores.findUser(team.identityStoreId(), userId).isPresent()
                && (team.groupId() == null || identityStores.groupIdsForUser(team.identityStoreId(), userId)
                .contains(team.groupId()));
    }

    private boolean lasts(Session session, Gen3IdentityProvider provider) {
        synchronized (session) {
            if (clock.instant().isBefore(session.expiresAt)) {
                return true;
            }
            if (session.refreshToken == null) {
                return false;
            }
            try {
                JsonNode tokens = client.tokens(provider.oidc(), Map.of("grant_type", "refresh_token",
                        "refresh_token", session.refreshToken));
                // A provider need not send a new ID token.
                if (tokens.has(tokenMember(provider.oidc()))) {
                    session.claims = claims(provider.oidc(), tokens, null);
                }
                session.expiresAt = expiry(tokens, tokens.has(tokenMember(provider.oidc())) ? session.claims : null);
                session.refreshToken = tokens.path("refresh_token").stringValue(session.refreshToken);
                return true;
            } catch (ProviderException e) {
                session.refreshToken = null;
                return false;
            }
        }
    }

    // ----------------------------------------------------------- the sign-in

    private Response begin(String accountId, Gen3IdentityProvider provider, Request request) {
        String state = secret();
        String visitor = request.visitor() == null ? secret() : request.visitor();
        Matcher local = LOCAL_SITE.matcher(request.authority());
        String origin = local.matches() ? request.scheme() + "://auth" + local.group(1) : ORIGIN;
        Pending begun = new Pending(accountId, provider, visitor, request.origin(),
                request.origin() + request.rawPath() + (request.rawQuery() == null ? "" : "?" + request.rawQuery()),
                origin + CALLBACK_PATH, secret(), secret(), clock.instant().plus(TO_SIGN_IN));
        pending.put(state, begun);
        Response.ResponseBuilder response = Response.status(302).header(HttpHeaders.LOCATION,
                provider.oidc() == null ? origin + TEAM_PATH + "?state=" + state : authorization(begun, state));
        if (request.visitor() == null) {
            response.cookie(cookie(cookieName(VISITOR_COOKIE, request.scheme()), visitor, request.secure()));
        }
        return uncached(response).build();
    }

    private static String authorization(Pending begun, String state) {
        Oidc oidc = begun.provider().oidc();
        Map<String, String> query = new LinkedHashMap<>();
        query.put("scope", "OFFLINE_ACCESS_SCOPE".equals(oidc.refreshTokenStrategy()) ? "openid offline_access"
                : "openid");
        query.putAll(oidc.authorizeRequestParams());
        query.put("response_type", "code");
        query.put("client_id", oidc.clientId());
        query.put("redirect_uri", begun.callback());
        query.put("state", state);
        query.put("nonce", begun.nonce());
        if (usesPkce(oidc)) {
            query.put("code_challenge", Base64Url.encode(Digests.sha256(
                    begun.verifier().getBytes(StandardCharsets.US_ASCII))));
            query.put("code_challenge_method", "S256");
        }
        return oidc.authorizationEndpoint() + (oidc.authorizationEndpoint().contains("?") ? "&" : "?")
                + query.entrySet().stream().map(entry -> Gen3OidcClient.encoded(entry.getKey()) + "="
                        + Gen3OidcClient.encoded(entry.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static boolean usesPkce(Oidc oidc) {
        return !"CODE".equals(oidc.grantType());
    }

    /** The provider sends the visitor back with a code, or with an error. */
    Response callback(String state, String code, String error) {
        Optional<Pending> begun = Optional.ofNullable(pending.remove(state)).filter(this::isInTime);
        if (begun.isEmpty() || begun.get().provider().oidc() == null) {
            return expired();
        }
        if (code == null) {
            return page(403, "Sign-in failed", "<p>The identity provider answered: "
                    + Html.escape(error == null ? "no code" : error) + "</p>");
        }
        Oidc oidc = begun.get().provider().oidc();
        Map<String, String> grant = new LinkedHashMap<>();
        grant.put("grant_type", "authorization_code");
        grant.put("code", code);
        grant.put("redirect_uri", begun.get().callback());
        if (usesPkce(oidc)) {
            grant.put("code_verifier", begun.get().verifier());
        }
        try {
            JsonNode tokens = client.tokens(oidc, grant);
            JsonNode claims = claims(oidc, tokens, begun.get().nonce());
            return handOver(begun.get(), new Session(begun.get().provider().id(), null, claims,
                    expiry(tokens, claims), "OFFLINE_ACCESS_SCOPE".equals(oidc.refreshTokenStrategy())
                    ? tokens.path("refresh_token").stringValue(null) : null));
        } catch (ProviderException e) {
            return page(502, "Sign-in failed", "<p>" + Html.escape(e.getMessage()) + "</p>");
        }
    }

    /**
     * Signs a user of the identity store in by name, or asks for the name when it is null. The store has no passwords
     * to check.
     */
    Response team(String state, String userName) {
        Optional<Pending> begun = Optional.ofNullable(pending.get(state)).filter(this::isInTime)
                .filter(found -> found.provider().team() != null);
        if (begun.isEmpty()) {
            return expired();
        }
        Team team = begun.get().provider().team();
        Optional<User> user = RequestScopes.callAs(begun.get().accountId(), begun.get().provider().region(),
                () -> identityStores.findUserByName(team.identityStoreId(), userName));
        if (user.isEmpty()) {
            return page(userName == null ? 200 : 403, "Sign in with IAM Identity Center",
                    (userName == null ? "" : "<p>There is no user of this name.</p>\n")
                            + "<form method=\"post\"><input type=\"hidden\" name=\"state\" value=\""
                            + Html.escape(state) + "\"><label>User name <input name=\"username\" autofocus></label> "
                            + "<button>Sign in</button></form>");
        }
        return Optional.ofNullable(pending.remove(state))
                .map(found -> handOver(found, new Session(found.provider().id(), user.get().userId(), null,
                        clock.instant().plus(TEAM_SESSION), null))).orElseGet(Gen3SignIn::expired);
    }

    private Response handOver(Pending begun, Session session) {
        String ticket = secret();
        tickets.put(ticket, new Ticket(begun, session, clock.instant().plus(TO_SIGN_IN)));
        return uncached(Response.status(303).header(HttpHeaders.LOCATION,
                begun.site() + TICKET_PATH + "?ticket=" + ticket)).build();
    }

    /** Someone else's ticket would sign the visitor in as them, so it is of use only where its sign-in began. */
    private Response signedIn(Request request) {
        String given = request.rawQuery() == null ? "" : request.rawQuery().replaceFirst("^ticket=", "");
        Optional<Ticket> ticket = Optional.ofNullable(tickets.remove(given))
                .filter(found -> clock.instant().isBefore(found.expiresAt())
                        && found.pending().visitor().equals(request.visitor())
                        && found.pending().site().equals(request.origin()));
        if (ticket.isEmpty()) {
            return expired();
        }
        String session = secret();
        sessions.put(session, ticket.get().session());
        return uncached(Response.status(303).header(HttpHeaders.LOCATION, ticket.get().pending().target())
                .cookie(cookie(cookieName(SESSION_COOKIE, request.scheme()), session,
                        request.secure()))).build();
    }

    // --------------------------------------------------------------- tokens

    private static String tokenMember(Oidc oidc) {
        return "ACCESS".equals(oidc.tokenType()) ? "access_token" : "id_token";
    }

    /**
     * The claims of the token Amplify reads. It came from the provider's own endpoint, so its signature needs no check
     * (OpenID Connect Core 1.0, section 3.1.3.7).
     *
     * @param nonce what an ID token has to carry, or null for any
     */
    private JsonNode claims(Oidc oidc, JsonNode tokens, String nonce) throws ProviderException {
        boolean id = !"ACCESS".equals(oidc.tokenType());
        JsonNode claims = payload(tokens.path(tokenMember(oidc)).stringValue(""));
        if (id && (!oidc.issuer().equals(claims.path("iss").stringValue(null))
                || nonce != null && !nonce.equals(claims.path("nonce").stringValue(null)))) {
            throw new ProviderException("The identity provider sent an ID token that is not for this sign-in.");
        }
        List<String> audiences = Gen3OidcClient.texts(claims.path("aud"));
        if (!oidc.tokenValidations().isEmpty() && oidc.tokenValidations().stream().noneMatch(audiences::contains)) {
            throw new ProviderException("The token of the identity provider is for another audience.");
        }
        return claims;
    }

    private JsonNode payload(String token) throws ProviderException {
        String[] parts = token.split("\\.", -1);
        try {
            JsonNode claims = parts.length == 3 ? objectMapper.readTree(Base64Url.decode(parts[1])) : null;
            if (claims != null && claims.isObject()) {
                return claims;
            }
        } catch (IllegalArgumentException | JacksonException e) {
            throw new ProviderException("The identity provider sent a token that cannot be read.");
        }
        throw new ProviderException("The identity provider sent no token with claims.");
    }

    private Instant expiry(JsonNode tokens, JsonNode claims) {
        return claims != null && claims.path("exp").isNumber() ? Instant.ofEpochSecond(claims.get("exp").asLong())
                : clock.instant().plusSeconds(tokens.path("expires_in").asLong(DEFAULT_TOKEN_SECONDS));
    }

    // -------------------------------------------------------------- helpers

    private boolean isInTime(Pending begun) {
        return clock.instant().isBefore(begun.expiresAt());
    }

    private static Response expired() {
        return page(400, "Sign-in expired", "<p>Open the site again to sign in.</p>");
    }

    private static Response page(int status, String title, String body) {
        return uncached(Response.status(status).type(MediaType.TEXT_HTML_TYPE.withCharset("UTF-8"))
                .header("Content-Security-Policy", "default-src 'none'; base-uri 'none'; frame-ancestors 'none'")
                .entity(Html.page(title, List.of(body)))).build();
    }

    /** User Guide, "View and verify access control". */
    static Response.ResponseBuilder uncached(Response.ResponseBuilder response) {
        return response.header(HttpHeaders.CACHE_CONTROL, null)
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store");
    }

    /** Over HTTPS a browser takes a cookie of this name only from the site itself, and not from one next to it. */
    static String cookieName(String name, String scheme) {
        return "https".equals(scheme) ? "__Host-" + name : name;
    }

    private static NewCookie cookie(String name, String value, boolean secure) {
        return new NewCookie.Builder(name).value(value).path("/").httpOnly(true).secure(secure)
                .sameSite(NewCookie.SameSite.LAX).build();
    }

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64Url.encode(bytes);
    }
}
