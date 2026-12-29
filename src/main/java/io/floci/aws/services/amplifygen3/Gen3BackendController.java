package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * The backend of a branch, on a host of its own that {@link Gen3BackendFilter} routes here. It checks who asks, and
 * leaves {@code /rest} to {@link Gen3DataApi}.
 */
@Path(Gen3BackendFilter.BACKEND_PATH)
@Consumes(MediaType.WILDCARD)
@RunOnVirtualThread
public class Gen3BackendController {

    private static final String REST = "/rest";
    // Amplify User Guide, "Limits and errors" and "Data API errors".
    private static final int MAX_BODY = 10 * 1024 * 1024;
    private static final int MAX_SIGNED_BODY = 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String REQUEST_ID = "x-request-id";
    private static final String ORIGIN = "Origin";
    private static final String REQUESTED_HEADERS = "Access-Control-Request-Headers";

    private final Gen3DataApi dataApi;
    private final Gen3Site site;
    private final RequestContext requestContext;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public Gen3BackendController(Gen3DataApi dataApi, Gen3Site site, RequestContext requestContext,
                                 CurrentVertxRequest currentVertxRequest) {
        this.dataApi = dataApi;
        this.site = site;
        this.requestContext = requestContext;
        this.currentVertxRequest = currentVertxRequest;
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
                    "Content-Range, Location, Preference-Applied, Retry-After, " + REQUEST_ID);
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
        boolean signed = isSigned(request.getHeader(HttpHeaders.AUTHORIZATION));
        Response.ResponseBuilder refusal = signed ? refusalOfSigner(branch, caller) : refusal(branch, request);
        if (refusal != null) {
            return refusal;
        }
        if (!path.equals(REST) && !path.startsWith(REST + "/")) {
            return Gen3DataApi.error(404, "NOT_FOUND", "The backend has nothing at " + path + ".");
        }
        String rest = uri.substring(REST.length());
        int limit = signed ? MAX_SIGNED_BODY : MAX_BODY;
        try {
            Call call = Call.of(request, rest.startsWith("/") ? rest : "/" + rest, body, TIMEOUT);
            byte[] sent = call.body() == null ? null : call.body().readNBytes(limit + 1);
            if (sent != null && sent.length > limit) {
                return Gen3DataApi.error(413, "PAYLOAD_TOO_LARGE", "The body is larger than " + limit + " bytes.");
            }
            return dataApi.answer(branch, call, sent, signed);
        } catch (IOException e) {
            throw new UncheckedIOException("The body of the request could not be read.", e);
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

    private static Response.ResponseBuilder refusalOfSigner(Gen3Branch branch, String caller) {
        return branch.accountId().equals(caller) ? null : Gen3DataApi.error(403, "FORBIDDEN",
                "The identity that signed the request is not of the account of the backend.");
    }

    private static Response.ResponseBuilder refusal(Gen3Branch branch, HttpServerRequest request) {
        String key = request.getHeader("apikey");
        if (key == null) {
            return unauthorized("No apikey was sent.");
        }
        byte[] sent = key.getBytes(StandardCharsets.UTF_8);
        if (branch.keys().stream().noneMatch(known -> known.active()
                && MessageDigest.isEqual(known.value().getBytes(StandardCharsets.UTF_8), sent))) {
            return unauthorized("The apikey is not a valid key for this backend.");
        }
        // Nobody can sign in yet, so no token is one of the backend's.
        return request.getHeader(HttpHeaders.AUTHORIZATION) == null ? null
                : unauthorized("The bearer token is not valid for this backend.");
    }

    private static Response.ResponseBuilder unauthorized(String message) {
        return Gen3DataApi.error(401, "invalid_credential", message);
    }

    /** The origin when it is a site of the environment, by any of its host names, or null. */
    private String trusted(Gen3Branch branch, String origin) {
        if (origin == null) {
            return null;
        }
        String host;
        try {
            host = URI.create(origin).getAuthority();
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (host == null) {
            return null;
        }
        Optional<Hosted> hosted = site.hosted(host)
                .filter(found -> found.alias() != null || found.deployment() != null);
        return hosted.filter(found -> found.accountId().equals(branch.accountId())
                && found.region().equals(branch.region()) && found.appName().equals(branch.appName())
                && found.environmentName().equals(branch.environmentName())).isPresent() ? origin : null;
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
