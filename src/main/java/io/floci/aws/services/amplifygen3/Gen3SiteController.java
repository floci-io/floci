package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.SiteFileResponse;
import io.floci.aws.services.amplifygen3.Gen3Site.Answer;
import io.floci.aws.services.amplifygen3.Gen3Site.Chosen;
import io.floci.aws.services.amplifygen3.Gen3SiteFilter.Visit;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.smallrye.common.annotation.RunOnVirtualThread;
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

import java.util.Optional;

/** Serves the sites of Gen 3 deployments to the visitors {@link Gen3SiteFilter} routes here. */
@Path(Gen3SiteFilter.SITE_PATH)
@Consumes(MediaType.WILDCARD)
@RunOnVirtualThread
public class Gen3SiteController {

    /** Names the deployment a page came from. AWS does not document the name of its cookie. */
    static final String COOKIE = "amplify-deployment";

    private final Gen3Site site;
    private final AmplifySiteFiles files;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public Gen3SiteController(Gen3Site site, AmplifySiteFiles files, CurrentVertxRequest currentVertxRequest) {
        this.site = site;
        this.files = files;
        this.currentVertxRequest = currentVertxRequest;
    }

    @GET
    public Response get(@Context HttpHeaders headers) {
        return serve(headers);
    }

    @HEAD
    public Response head(@Context HttpHeaders headers) {
        return serve(headers);
    }

    @OPTIONS
    public Response options(@Context HttpHeaders headers) {
        return serve(headers);
    }

    @POST
    public Response post(@Context HttpHeaders headers) {
        return serve(headers);
    }

    @PUT
    public Response put(@Context HttpHeaders headers) {
        return serve(headers);
    }

    @PATCH
    public Response patch(@Context HttpHeaders headers) {
        return serve(headers);
    }

    @DELETE
    public Response delete(@Context HttpHeaders headers) {
        return serve(headers);
    }

    private Response serve(HttpHeaders headers) {
        // Absent when a client asked for the internal path itself.
        Visit visit = currentVertxRequest.getCurrent().get(Gen3SiteFilter.VISIT_KEY);
        if (visit == null) {
            return Response.status(404).build();
        }
        String method = currentVertxRequest.getCurrent().request().method().name();
        return RequestScopes.callAs(visit.hosted().accountId(), visit.hosted().region(), () -> {
            Cookie cookie = headers.getCookies().get(COOKIE);
            Optional<Chosen> chosen = site.choose(visit.hosted(), isPage(headers),
                    cookie == null ? null : cookie.getValue());
            return chosen.map(found -> respond(found, method, visit.rawPath(), headers))
                    .orElseGet(() -> Response.status(404).build());
        });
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

    private Response respond(Chosen chosen, String method, String rawPath, HttpHeaders headers) {
        Answer answer = site.answer(chosen.deployment(), method, rawPath);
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
        if (chosen.cookieMaxAge() != null) {
            response.cookie(new NewCookie.Builder(COOKIE).value(chosen.deployment().id()).path("/")
                    .maxAge(chosen.cookieMaxAge()).httpOnly(true).sameSite(NewCookie.SameSite.LAX).build());
        }
        return response.build();
    }
}
