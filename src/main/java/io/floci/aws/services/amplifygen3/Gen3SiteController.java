package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.HttpMessageSize;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.SiteFileResponse;
import io.floci.aws.services.amplifygen3.Gen3AccessLogs.Visited;
import io.floci.aws.services.amplifygen3.Gen3SignIn.Request;
import io.floci.aws.services.amplifygen3.Gen3SignIn.Verdict;
import io.floci.aws.services.amplifygen3.Gen3Site.Answer;
import io.floci.aws.services.amplifygen3.Gen3Site.Chosen;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.Gen3SiteFilter.Visit;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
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
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import org.apache.commons.io.input.CloseShieldInputStream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** Serves the sites of Gen 3 deployments to the visitors {@link Gen3SiteFilter} routes here. */
@Path(Gen3SiteFilter.SITE_PATH)
@Consumes(MediaType.WILDCARD)
@RunOnVirtualThread
public class Gen3SiteController {

    /** Names the deployment a page came from. AWS does not document the name of its cookie. */
    static final String COOKIE = "amplify-deployment";
    /** CloudFront's, which AWS serves a site through. It names the visit in the access log. */
    private static final String REQUEST_ID_HEADER = "x-amz-cf-id";

    private final Gen3Site site;
    private final AmplifySiteFiles files;
    private final Gen3App app;
    private final Gen3SignIn signIn;
    private final Gen3AccessLogs accessLogs;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public Gen3SiteController(Gen3Site site, AmplifySiteFiles files, Gen3App app, Gen3SignIn signIn,
                              Gen3AccessLogs accessLogs, CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.files = files;
        this.app = app;
        this.signIn = signIn;
        this.accessLogs = accessLogs;
        this.currentVertxRequest = currentVertxRequest;
    }

    @GET
    public Response get(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @HEAD
    public Response head(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @OPTIONS
    public Response options(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @POST
    public Response post(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @PUT
    public Response put(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @PATCH
    public Response patch(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @DELETE
    public Response delete(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    /** Reads what the site had no use for: the access log has the size of the body, and only what is read counts. */
    private static void readRest(InputStream body) {
        try {
            body.transferTo(OutputStream.nullOutputStream());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Response serve(HttpHeaders headers, InputStream sent) {
        // Absent when a client asked for the internal path itself.
        Visit visit = currentVertxRequest.getCurrent().get(Gen3SiteFilter.VISIT_KEY);
        if (visit == null) {
            return Response.status(404).build();
        }
        String id = UUID.randomUUID().toString();
        currentVertxRequest.getCurrent().response().putHeader(REQUEST_ID_HEADER, id);
        Hosted hosted = visit.hosted();
        if (hosted.redirect() != null) {
            return Response.status(hosted.redirect().status()).header(HttpHeaders.LOCATION,
                    hosted.redirect().location(visit.rawPath(), visit.rawQuery())).build();
        }
        if (hosted.alias() == null && hosted.deployment() == null) {
            return Response.status(404).build();
        }
        logWhenAnswered(visit, id, currentVertxRequest.getCurrent());
        // Passing it on to a server closes it, after which its rest could not be read.
        InputStream body = CloseShieldInputStream.wrap(sent);
        return RequestScopes.callAs(hosted.accountId(), hosted.region(), () -> {
            Optional<Chosen> chosen = site.choose(hosted, isPage(headers), cookie(headers, COOKIE));
            Optional<Verdict> verdict = signIn.check(hosted, chosen.map(Chosen::deployment).orElse(null),
                    request(visit, headers));
            Response response = verdict.map(Verdict::refusal).orElseGet(() ->
                    chosen.map(found -> respond(found, visit, headers, body))
                            .orElseGet(() -> Response.status(404).build()));
            readRest(body);
            return verdict.isPresent() ? Gen3SignIn.uncached(Response.fromResponse(response)).build() : response;
        });
    }

    private Request request(Visit visit, HttpHeaders headers) {
        String scheme = currentVertxRequest.getCurrent().request().scheme();
        return new Request(scheme, visit.authority(), visit.rawPath(),
                visit.rawQuery(), cookie(headers, Gen3SignIn.cookieName(Gen3SignIn.SESSION_COOKIE, scheme)),
                cookie(headers, Gen3SignIn.cookieName(Gen3SignIn.VISITOR_COOKIE, scheme)));
    }

    private static String cookie(HttpHeaders headers, String name) {
        Cookie cookie = headers.getCookies().get(name);
        return cookie == null ? null : cookie.getValue();
    }

    /** Logs the visit once its answer is sent, so with the time and the size of the whole of it. */
    private void logWhenAnswered(Visit visit, String id, RoutingContext routing) {
        routing.addEndHandler(ended -> {
            Visited visited = visited(visit, id, routing);
            Hosted hosted = visit.hosted();
            // Not on this thread, which is of the event loop.
            Thread.ofVirtual().start(() -> RequestScopes.runAs(hosted.accountId(), hosted.region(), () ->
                    accessLogs.add(hosted.appName(), hosted.environmentName(), hosted.region(), visited)));
        });
    }

    private static Visited visited(Visit visit, String id, RoutingContext routing) {
        HttpServerRequest request = routing.request();
        HttpServerResponse response = routing.response();
        return new Visited(visit.at(), id, RequestSourceAddress.of(request),
                request.getHeader(HttpHeaders.USER_AGENT), request.method().name(), visit.rawPath(), visit.rawQuery(),
                visit.host(), HttpMessageSize.protocol(request.version()), request.getHeader("Referer"),
                HttpMessageSize.headOf(request) + request.bytesRead(), response.getStatusCode(),
                HttpMessageSize.headOf(response) + response.bytesWritten(),
                response.headers().get(HttpHeaders.CONTENT_TYPE),
                Duration.between(visit.at(), Instant.now()).toMillis());
    }

    /** Whether the browser loads a page. One that does not say so asks for HTML. */
    static boolean isPage(HttpHeaders headers) {
        String destination = headers.getHeaderString("Sec-Fetch-Dest");
        if (destination != null) {
            return destination.equals("document");
        }
        String accept = headers.getHeaderString(HttpHeaders.ACCEPT);
        return accept != null && accept.contains(MediaType.TEXT_HTML);
    }

    private Response respond(Chosen chosen, Visit visit, HttpHeaders headers, InputStream body) {
        Gen3Deployment deployment = chosen.deployment();
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        Response.ResponseBuilder response = site.manifest(AmplifyJobStore.bucket(deployment.accountId(),
                        deployment.region()), Gen3DeploymentStore.siteFolder(deployment))
                .map(manifest -> app.answer(deployment, manifest, request, visit.rawQuery() == null ? visit.rawPath()
                        : visit.rawPath() + "?" + visit.rawQuery(), body))
                .orElseGet(() -> file(deployment, request.method().name(), visit.rawPath(), headers));
        if (chosen.cookieMaxAge() != null) {
            response.cookie(new NewCookie.Builder(COOKIE).value(chosen.deployment().id()).path("/")
                    .maxAge(chosen.cookieMaxAge()).httpOnly(true).sameSite(NewCookie.SameSite.LAX).build());
        }
        return response.build();
    }

    private Response.ResponseBuilder file(Gen3Deployment deployment, String method, String rawPath,
                                          HttpHeaders headers) {
        Answer answer = site.answer(deployment, method, rawPath);
        boolean options = answer.status() == 405 && "OPTIONS".equals(method);
        Response.ResponseBuilder response = Response.status(options ? 200 : answer.status());
        if (answer.status() == 405) {
            response.header(HttpHeaders.ALLOW, "GET, HEAD, OPTIONS");
        }
        if (answer.location() != null) {
            response.header(HttpHeaders.LOCATION, answer.location());
        }
        if (answer.key() != null) {
            SiteFileResponse.add(response, files.open(answer.bucket(), answer.key()), answer.status(), method,
                    headers.getHeaderString(HttpHeaders.IF_NONE_MATCH));
        }
        return response;
    }
}
