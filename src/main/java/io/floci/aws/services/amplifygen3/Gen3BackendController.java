package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplifygen3.Gen3Auth.Verified;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The backend of a branch, on a host of its own that {@link Gen3BackendFilter} routes here. It checks who asks, and
 * leaves {@code /rest} to {@link Gen3DataApi} and {@code /auth} to {@link Gen3Auth}.
 */
@Path(Gen3BackendFilter.BACKEND_PATH)
@Consumes(MediaType.WILDCARD)
@RunOnVirtualThread
public class Gen3BackendController {

    private static final String REST = "/rest";
    private static final String AUTH = "/auth";
    /** The routes that an email links to, which {@code auth-server.mjs} has too. */
    static final String EMAIL_LINKS = "verify-email|magic-link/verify|reset-password/[^/]+|delete-user/callback";
    private static final Pattern LINKS = Pattern.compile("/auth/(" + EMAIL_LINKS + "|opened|error)");
    /** Where a provider sends the browser back to, some with a form. */
    private static final Pattern CALLBACK = Pattern.compile("/auth/callback/[^/]+");
    private static final String BEARER = "Bearer ";
    /** Where a request for the sign-in names pages to go on to, which have to be of a trusted origin. */
    private static final List<String> PAGES =
            List.of("callbackURL", "redirectTo", "errorCallbackURL", "newUserCallbackURL");
    // Amplify User Guide, "Limits and errors" and "Data API errors".
    private static final int MAX_BODY = 10 * 1024 * 1024;
    /** Of a signed request, and of any to another path than that of the Data API. */
    private static final int MAX_SMALL_BODY = 1024 * 1024;
    /** What a signed request needs on the ARN of the branch it reaches. */
    private static final String CONNECT = IamAuthorizedActions.clientAction(AmplifyGen3Service.SERVICE, "Branch");
    private static final Logger LOG = Logger.getLogger(Gen3BackendController.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String REQUEST_ID = "x-request-id";
    private static final String ORIGIN = "Origin";
    private static final String REQUESTED_HEADERS = "Access-Control-Request-Headers";

    private final Gen3DataApi dataApi;
    private final Gen3Auth auth;
    private final Gen3BackendHost host;
    private final Gen3Site site;
    private final IamEnforcementFilter iam;
    private final RequestContext requestContext;
    private final CurrentVertxRequest currentVertxRequest;
    private final ObjectMapper mapper;

    @Inject
    public Gen3BackendController(Gen3DataApi dataApi, Gen3Auth auth, Gen3BackendHost host, Gen3Site site,
                                 IamEnforcementFilter iam, RequestContext requestContext,
                                 CurrentVertxRequest currentVertxRequest, ObjectMapper mapper) {
        this.dataApi = dataApi;
        this.auth = auth;
        this.host = host;
        this.site = site;
        this.iam = iam;
        this.requestContext = requestContext;
        this.currentVertxRequest = currentVertxRequest;
        this.mapper = mapper;
    }

    @GET
    public Response get(InputStream body) {
        return serve(body);
    }

    @HEAD
    public Response head() {
        return serve(null);
    }

    @OPTIONS
    public Response options(InputStream body) {
        return serve(body);
    }

    @POST
    public Response post(InputStream body) {
        return serve(body);
    }

    @PUT
    public Response put(InputStream body) {
        return serve(body);
    }

    @PATCH
    public Response patch(InputStream body) {
        return serve(body);
    }

    @DELETE
    public Response delete(InputStream body) {
        return serve(body);
    }

    private Response serve(InputStream body) {
        // Absent when a client asked for the internal path itself.
        Gen3Branch branch = currentVertxRequest.getCurrent().get(Gen3BackendFilter.BRANCH_KEY);
        if (branch == null) {
            return Response.status(404).build();
        }
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String caller = requestContext.getAccountId();
        return RequestScopes.callAs(branch.accountId(), branch.region(), () -> {
            String origin = trusted(branch, request.getHeader(ORIGIN));
            if (request.method().name().equals("OPTIONS")
                    && request.getHeader("Access-Control-Request-Method") != null) {
                return preflight(origin, request.getHeader(REQUESTED_HEADERS));
            }
            Response.ResponseBuilder response = answer(branch, request, body, caller)
                    .header(REQUEST_ID, UUID.randomUUID().toString());
            // An origin that Floci's own CORS settings allow reads them too.
            response.header("Access-Control-Expose-Headers",
                    "Content-Range, Location, Preference-Applied, Retry-After, " + Gen3Auth.SET_SESSION + ", "
                            + REQUEST_ID);
            if (origin != null) {
                allow(response, origin);
            }
            return response.build();
        });
    }

    private Response.ResponseBuilder answer(Gen3Branch branch, HttpServerRequest request, InputStream body,
                                            String caller) {
        if (request.getHeader(HttpHeaders.USER_AGENT) == null) {
            return Response.status(403).type(MediaType.TEXT_PLAIN_TYPE)
                    .entity("A request needs a User-Agent header.");
        }
        String uri = request.uri();
        int query = uri.indexOf('?');
        String path = query < 0 ? uri : uri.substring(0, query);
        if (path.equals("/health")) {
            return Response.ok("ok", MediaType.TEXT_PLAIN_TYPE);
        }
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        boolean signed = isSigned(authorization);
        // An email or a provider sends a browser there, which has no key.
        String method = request.method().name();
        boolean link = method.equals("GET") && LINKS.matcher(path).matches()
                || (method.equals("GET") || method.equals("POST")) && CALLBACK.matcher(path).matches();
        // A browser that is sent to the page cannot send a header.
        boolean page = isUnder(path, Gen3SignInPage.ROOT);
        Response.ResponseBuilder refusal = signed && !page ? refusalOfSigner(branch, caller, authorization)
                : link ? null : refusal(branch, page ? request.getParam("key") : request.getHeader("apikey"));
        if (refusal != null) {
            return refusal;
        }
        boolean data = isUnder(path, REST);
        if (!data && !isUnder(path, AUTH)) {
            return Gen3DataApi.notFound(path);
        }
        if (page) {
            JsonNode settings = Gen3AuthSettings.of(branch.auth());
            String url = host.url(branch);
            Response.ResponseBuilder refused = Gen3SignInPage.refusal(settings, request, path,
                    target -> trustsPage(branch, settings, url, target));
            if (refused != null || !path.equals(Gen3SignInPage.RETURN)) {
                return refused != null ? refused : Gen3SignInPage.page(settings, request, path, url);
            }
        }
        String rest = data ? uri.substring(REST.length()) : uri;
        int limit = data && !signed ? MAX_BODY : MAX_SMALL_BODY;
        try {
            Call call = Call.of(request, rest.startsWith("/") ? rest : "/" + rest, body, TIMEOUT);
            byte[] sent = call.body() == null ? null : call.body().readNBytes(limit + 1);
            if (sent != null && sent.length > limit) {
                return Gen3DataApi.error(413, "PAYLOAD_TOO_LARGE", "The body is larger than " + limit + " bytes.");
            }
            if (data) {
                return data(branch, call, sent, authorization, signed);
            }
            if (path.equals(AUTH + "/methods") && call.method().equals("GET")) {
                return Response.ok(Gen3AuthSettings.methods(Gen3AuthSettings.of(branch.auth()), host.url(branch))
                        .toString(), MediaType.APPLICATION_JSON_TYPE);
            }
            return auth.answer(branch, call, sent, sitesNamed(branch, request, sent), signed);
        } catch (IOException e) {
            throw new UncheckedIOException("The body of the request could not be read.", e);
        }
    }

    private boolean trustsPage(Gen3Branch branch, JsonNode settings, String url, String page) {
        try {
            String origin = originOf(page);
            return origin != null && (origin.equals(url) || isSite(branch, origin))
                    || Gen3AuthSettings.trustsPage(settings, page);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isUnder(String path, String root) {
        return path.equals(root) || path.startsWith(root + "/");
    }

    /** Asks the Data API as who signed it, else as the user whose token it has, else as nobody. */
    private Response.ResponseBuilder data(Gen3Branch branch, Call call, byte[] body, String authorization,
                                          boolean signed) {
        if (signed || authorization == null) {
            return dataApi.answer(branch, call, body, signed ? Gen3DataApi.SERVICE : null);
        }
        Verified user;
        try {
            user = authorization.regionMatches(true, 0, BEARER, 0, BEARER.length())
                    ? auth.verify(branch, authorization.substring(BEARER.length()).strip()) : Verified.INVALID;
        } catch (IOException | SQLException | RuntimeException e) {
            LOG.warnv(e, "The sign-in of {0} could not check a token", branch.arn());
            return Gen3Auth.unavailable();
        }
        if (user.claims() == null) {
            return unauthorized(user.ended() ? "invalid credential"
                    : "The bearer token is not valid for this backend.");
        }
        return dataApi.answer(branch, call, body, user.claims());
    }

    /** The origins that are sites of the environment among those a request for the sign-in comes from or names. */
    private List<String> sitesNamed(Gen3Branch branch, HttpServerRequest request, byte[] body) {
        Set<String> named = new LinkedHashSet<>();
        named.add(request.getHeader(ORIGIN));
        named.add(originOf(request.getHeader("Referer")));
        JsonNode sent = json(body);
        named.add(originOf(Gen3SignInPage.redirect(request)));
        for (String page : PAGES) {
            named.add(originOf(request.getParam(page)));
            named.add(originOf(sent.path(page).stringValue(null)));
        }
        return named.stream().filter(origin -> origin != null && isSite(branch, origin)).toList();
    }

    private JsonNode json(byte[] body) {
        try {
            return mapper.readTree(body == null ? new byte[0] : body);
        } catch (JacksonException e) {
            // A form, or nothing the sign-in will take.
            return mapper.missingNode();
        }
    }

    private static String originOf(String url) {
        try {
            URI page = url == null ? null : URI.create(url);
            return page == null || page.getScheme() == null || page.getRawAuthority() == null ? null
                    : page.getScheme() + "://" + page.getRawAuthority();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Whether it is signed for Amplify, which takes the place of the key. Like that of any other service, the signature
     * itself is verified before this, and only when {@code floci.auth.validate-signatures} is on.
     */
    private static boolean isSigned(String authorization) {
        SigV4AuthorizationHeader signature = SigV4AuthorizationHeader.parse(authorization);
        return signature != null && signature.credential() != null
                && signature.credential().endsWith("/" + AmplifyGen3Service.SERVICE + "/aws4_request");
    }

    private Response.ResponseBuilder refusalOfSigner(Gen3Branch branch, String caller, String authorization) {
        if (!branch.accountId().equals(caller)) {
            return Gen3DataApi.error(403, "FORBIDDEN",
                    "The identity that signed the request is not of the account of the backend.");
        }
        try {
            // A backend has no resource-based policy, and AWS does not give the requester's address to the check.
            return iam.signedCallerRefusalWithoutResourcePolicy(authorization, CONNECT, branch.arn(), Map.of(), null)
                    .map(refusal -> Gen3DataApi.error(403, "FORBIDDEN", "Forbidden")).orElse(null);
        } catch (AwsException e) {
            if (e.getHttpStatus() >= 500) {
                throw e;
            }
            LOG.debugv("A signed request to {0} was refused: {1}", branch.arn(), e.getMessage());
            return Gen3DataApi.error(403, "FORBIDDEN", "Forbidden");
        }
    }

    private static Response.ResponseBuilder refusal(Gen3Branch branch, String key) {
        if (key == null) {
            return unauthorized("No apikey was sent.");
        }
        byte[] sent = key.getBytes(StandardCharsets.UTF_8);
        if (branch.keys().stream().noneMatch(known -> known.active()
                && MessageDigest.isEqual(known.value().getBytes(StandardCharsets.UTF_8), sent))) {
            return unauthorized("The apikey is not a valid key for this backend.");
        }
        return null;
    }

    private static Response.ResponseBuilder unauthorized(String message) {
        return Gen3DataApi.error(401, "invalid_credential", message);
    }

    /** The origin when a browser may ask from it, or null. */
    private String trusted(Gen3Branch branch, String origin) {
        return origin != null && (isSite(branch, origin)
                || Gen3AuthSettings.trusts(Gen3AuthSettings.of(branch.auth()), origin)) ? origin : null;
    }

    /** Whether the origin is a site of the environment, by any of its host names. */
    private boolean isSite(Gen3Branch branch, String origin) {
        String host;
        try {
            host = URI.create(origin).getAuthority();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (host == null) {
            return false;
        }
        Optional<Hosted> hosted = site.hosted(host)
                .filter(found -> found.alias() != null || found.deployment() != null);
        return hosted.filter(found -> found.accountId().equals(branch.accountId())
                && found.region().equals(branch.region()) && found.appName().equals(branch.appName())
                && found.environmentName().equals(branch.environmentName())).isPresent();
    }

    private static Response preflight(String origin, String headers) {
        Response.ResponseBuilder response = Response.noContent();
        if (origin != null) {
            allow(response, origin).header("Access-Control-Allow-Methods",
                    "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS");
            if (headers != null) {
                response.header("Access-Control-Allow-Headers", headers);
            }
        }
        return response.build();
    }

    private static Response.ResponseBuilder allow(Response.ResponseBuilder response, String origin) {
        return response.header("Access-Control-Allow-Origin", origin)
                .header("Access-Control-Allow-Credentials", "true").header(HttpHeaders.VARY, ORIGIN);
    }
}
