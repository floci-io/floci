package io.floci.aws.services.amplify;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySite.Answer;
import io.floci.aws.services.amplify.AmplifySiteFilter.Visit;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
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

/** Serves the sites of Amplify branches to the visitors {@link AmplifySiteFilter} routes here. */
@Path(AmplifySiteFilter.SITE_PATH)
public class AmplifySiteController {

    private static final String CHALLENGE = "Basic realm=\"Amplify\"";

    private final AmplifySite site;
    private final AmplifySiteFiles files;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public AmplifySiteController(AmplifySite site, AmplifySiteFiles files, CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.files = files;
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
        if (visit == null || visit.branch().isEmpty()) {
            return Response.status(404).build();
        }
        HostedBranch branch = visit.branch().get();
        return RequestScopes.callAs(branch.accountId(), branch.region(), () -> respond(
                site.answer(branch, visit.host(), visit.rawPath(), visit.rawQuery(),
                        headers.getHeaderString(HttpHeaders.AUTHORIZATION)),
                headers.getHeaderString(HttpHeaders.IF_NONE_MATCH), withBody));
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
