package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySite.Answer;
import io.floci.aws.services.amplify.AmplifySiteFilter.Visit;
import io.floci.aws.services.amplify.AmplifyVisits.Visited;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** Serves the sites of Amplify branches to the visitors {@link AmplifySiteFilter} routes here. */
@Path(AmplifySiteFilter.SITE_PATH)
public class AmplifySiteController {

    private static final String CHALLENGE = "Basic realm=\"Amplify\"";

    private final AmplifySite site;
    private final AmplifySiteFiles files;
    private final AmplifyVisits visits;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public AmplifySiteController(AmplifySite site, AmplifySiteFiles files, AmplifyVisits visits,
                                 CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.files = files;
        this.visits = visits;
        this.currentVertxRequest = currentVertxRequest;
    }

    @GET
    public Response get(@Context HttpHeaders headers) {
        return serve(headers, true);
    }

    @HEAD
    public Response head(@Context HttpHeaders headers) {
        return serve(headers, false);
    }

    private Response serve(HttpHeaders headers, boolean withBody) {
        // Absent when a client asked for the internal path itself.
        Visit visit = currentVertxRequest.getCurrent().get(AmplifySiteFilter.VISIT_KEY);
        if (visit == null) {
            return Response.status(404).build();
        }
        try {
            Response response = visit.branch().map(branch -> answer(branch, visit, headers, withBody))
                    .orElseGet(() -> Response.status(404).build());
            record(visit, headers, response);
            return response;
        } catch (RuntimeException e) {
            record(visit, headers, Response.status(e instanceof AwsException refused ? refused.getHttpStatus() : 500)
                    .build());
            throw e;
        }
    }

    private Response answer(HostedBranch branch, Visit visit, HttpHeaders headers, boolean withBody) {
        return RequestScopes.callAs(branch.accountId(), branch.region(), () -> respond(
                site.answer(branch, visit.host(), visit.rawPath(), visit.rawQuery(),
                        headers.getHeaderString(HttpHeaders.AUTHORIZATION)),
                headers.getHeaderString(HttpHeaders.IF_NONE_MATCH), withBody));
    }

    private void record(Visit visit, HttpHeaders headers, Response response) {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String length = response.getHeaderString(HttpHeaders.CONTENT_LENGTH);
        visits.add(visit.app().app(), new Visited(visit.at(), request.remoteAddress().hostAddress(),
                request.remoteAddress().port(), request.method().name(), visit.app().label(), visit.host(),
                visit.rawPath(), visit.rawQuery(),
                response.getStatus(), headers.getHeaderString("Referer"),
                headers.getHeaderString(HttpHeaders.USER_AGENT), headers.getHeaderString("X-Forwarded-For"),
                request.scheme(), request.version() == HttpVersion.HTTP_2 ? "HTTP/2.0" : "HTTP/1.1",
                response.getHeaderString(HttpHeaders.CONTENT_TYPE),
                response.getEntity() == null || length == null ? 0 : Long.parseLong(length),
                Duration.between(visit.at(), Instant.now()).toMillis() / 1000.0, UUID.randomUUID().toString()));
    }

    private Response respond(Answer answer, String ifNoneMatch, boolean withBody) {
        Response.ResponseBuilder response = Response.status(answer.status());
        if (answer.status() == 401) {
            response.header(HttpHeaders.WWW_AUTHENTICATE, CHALLENGE);
        }
        if (answer.location() != null) {
            response.header(HttpHeaders.LOCATION, answer.location());
        }
        if (answer.key() != null) {
            S3Service.ObjectRead read = files.open(answer.bucket(), answer.key());
            S3Object file = read.object();
            response.header(HttpHeaders.CONTENT_TYPE, file.getContentType())
                    .header(HttpHeaders.ETAG, file.getETag());
            boolean unchanged = answer.status() == 200 && ifNoneMatch != null && ifNoneMatch.equals(file.getETag());
            if (unchanged) {
                response.status(304);
            } else {
                response.header(HttpHeaders.CONTENT_LENGTH, file.getSize());
            }
            if (withBody && !unchanged) {
                response.entity((StreamingOutput) out -> {
                    try (read) {
                        read.body().transferTo(out);
                    }
                });
            } else {
                close(read);
            }
        }
        answer.headers().forEach((name, value) -> {
            response.header(name, null);
            response.header(name, value);
        });
        return response.build();
    }

    private static void close(S3Service.ObjectRead read) {
        try {
            read.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
