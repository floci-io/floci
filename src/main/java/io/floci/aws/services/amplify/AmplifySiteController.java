package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySite.Answer;
import io.floci.aws.services.amplify.AmplifySite.ServerCall;
import io.floci.aws.services.amplify.AmplifySiteFilter.Visit;
import io.floci.aws.services.amplify.AmplifyVisits.Visited;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplify.SiteServerProxy.Relay;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Serves the sites of Amplify branches to the visitors {@link AmplifySiteFilter} routes here. On virtual threads, since
 * a visitor may wait for a server to start, or read a page for as long as it is streamed.
 */
@Path(AmplifySiteFilter.SITE_PATH)
@RunOnVirtualThread
public class AmplifySiteController {

    private static final Logger LOG = Logger.getLogger(AmplifySiteController.class);
    // User Guide, "The .amplify-hosting/compute directory": "a maximum execution time of 15 minutes".
    private static final Duration RESPONSE_TIMEOUT = Duration.ofMinutes(15);
    private static final String CHALLENGE = "Basic realm=\"Amplify\"";

    private final AmplifySite site;
    private final AmplifySiteFiles files;
    private final AmplifyVisits visits;
    private final AmplifyCompute compute;
    private final SiteServerProxy proxy;
    private final AmplifyService amplify;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public AmplifySiteController(AmplifySite site, AmplifySiteFiles files, AmplifyVisits visits,
                                 AmplifyCompute compute, SiteServerProxy proxy, AmplifyService amplify,
                                 CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.files = files;
        this.visits = visits;
        this.compute = compute;
        this.proxy = proxy;
        this.amplify = amplify;
        this.currentVertxRequest = currentVertxRequest;
    }

    @GET
    @Consumes(MediaType.WILDCARD)
    public Response get(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @HEAD
    @Consumes(MediaType.WILDCARD)
    public Response head(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @OPTIONS
    @Consumes(MediaType.WILDCARD)
    public Response options(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    public Response post(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @PUT
    @Consumes(MediaType.WILDCARD)
    public Response put(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @PATCH
    @Consumes(MediaType.WILDCARD)
    public Response patch(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    @DELETE
    @Consumes(MediaType.WILDCARD)
    public Response delete(@Context HttpHeaders headers, InputStream body) {
        return serve(headers, body);
    }

    private Response serve(HttpHeaders headers, InputStream body) {
        // Absent when a client asked for the internal path itself.
        Visit visit = currentVertxRequest.getCurrent().get(AmplifySiteFilter.VISIT_KEY);
        if (visit == null) {
            return Response.status(404).build();
        }
        try {
            Response response = visit.branch().map(branch -> answer(branch, visit, headers, body))
                    .orElseGet(() -> Response.status(404).build());
            if (response.getEntity() instanceof Relay relay) {
                // Its size and time are known once it has gone by.
                relay.whenDone(bytes -> record(visit, headers, response, bytes));
            } else {
                String length = response.getHeaderString(HttpHeaders.CONTENT_LENGTH);
                record(visit, headers, response,
                        response.getEntity() == null || length == null ? 0 : Long.parseLong(length));
            }
            return response;
        } catch (RuntimeException e) {
            record(visit, headers, Response.status(e instanceof AwsException refused ? refused.getHttpStatus() : 500)
                    .build(), 0);
            throw e;
        }
    }

    private Response answer(HostedBranch branch, Visit visit, HttpHeaders headers, InputStream body) {
        String method = currentVertxRequest.getCurrent().request().method().name();
        return RequestScopes.callAs(branch.accountId(), branch.region(), () -> {
            Answer answer = site.answer(branch, method, visit.host(), visit.rawPath(), visit.rawQuery(),
                    headers.getHeaderString(HttpHeaders.AUTHORIZATION));
            return answer.server() == null ? respond(answer, headers, method)
                    : ask(answer.server(), branch, headers, method, body);
        });
    }

    private void record(Visit visit, HttpHeaders headers, Response response, long bytes) {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        visits.add(visit.app().app(), new Visited(visit.at(), request.remoteAddress().hostAddress(),
                request.remoteAddress().port(), request.method().name(), visit.app().label(), visit.host(),
                visit.rawPath(), visit.rawQuery(),
                response.getStatus(), headers.getHeaderString("Referer"),
                headers.getHeaderString(HttpHeaders.USER_AGENT), headers.getHeaderString("X-Forwarded-For"),
                request.scheme(), request.version() == HttpVersion.HTTP_2 ? "HTTP/2.0" : "HTTP/1.1",
                response.getHeaderString(HttpHeaders.CONTENT_TYPE), bytes,
                Duration.between(visit.at(), Instant.now()).toMillis() / 1000.0, UUID.randomUUID().toString()));
    }

    // --------------------------------------------------------------- files

    private Response respond(Answer answer, HttpHeaders headers, String method) {
        boolean options = answer.status() == 405 && HttpMethod.OPTIONS.equals(method);
        Response.ResponseBuilder response = Response.status(options ? 200 : answer.status());
        if (answer.status() == 405) {
            response.header(HttpHeaders.ALLOW, "GET, HEAD, OPTIONS");
        }
        if (answer.status() == 401) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, CHALLENGE);
        }
        if (answer.location() != null) {
            response.header(HttpHeaders.LOCATION, answer.location());
        }
        if (answer.key() != null) {
            SiteFileResponse.add(response, files.open(answer.bucket(), answer.key()), answer.status(), method,
                    headers.getHeaderString(HttpHeaders.IF_NONE_MATCH));
        }
        setAll(response, answer.headers());
        return response.build();
    }

    private static void setAll(Response.ResponseBuilder response, Map<String, String> headers) {
        headers.forEach((name, value) -> {
            response.header(name, null);
            response.header(name, value);
        });
    }

    // --------------------------------------------------------------- the server

    private Response ask(ServerCall wanted, HostedBranch branch, HttpHeaders headers, String method,
                         InputStream body) {
        try {
            Reply reply = proxy.ask(() -> compute.serverOf(wanted.job(), wanted.compute(),
                            () -> amplify.isDeployed(branch, wanted.job())), compute::hasExited,
                    Call.of(currentVertxRequest.getCurrent().request(), wanted.uri(), wanted.fallback() ? null : body,
                            RESPONSE_TIMEOUT));
            if (reply.status() == 404 && wanted.notFound().isPresent()) {
                reply.close();
                return respond(wanted.notFound().get(), headers, method);
            }
            Response.ResponseBuilder response = reply.toResponse();
            setAll(response, wanted.headers().apply(reply.status()));
            return response.build();
        } catch (SocketTimeoutException e) {
            LOG.warnv("The server of {0} did not answer in time", wanted.job().jobArn());
            return Response.status(504).build();
        } catch (IOException e) {
            LOG.warnv("The server of {0} did not answer: {1}", wanted.job().jobArn(), e.getMessage());
            return Response.status(500).build();
        }
    }
}
