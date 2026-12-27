package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.amplify.AmplifyCompute.Server;
import io.floci.aws.services.amplify.AmplifyComputeProxy.Call;
import io.floci.aws.services.amplify.AmplifyComputeProxy.Reply;
import io.floci.aws.services.amplify.AmplifyComputeProxy.Unreachable;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySite.Answer;
import io.floci.aws.services.amplify.AmplifySite.ServerCall;
import io.floci.aws.services.amplify.AmplifySiteFilter.Visit;
import io.floci.aws.services.amplify.AmplifyVisits.Visited;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.smallrye.common.annotation.RunOnVirtualThread;
import io.vertx.core.MultiMap;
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
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongConsumer;

/**
 * Serves the sites of Amplify branches to the visitors {@link AmplifySiteFilter} routes here. On virtual threads, since
 * a visitor may wait for a server to start, or read a page for as long as it is streamed.
 */
@Path(AmplifySiteFilter.SITE_PATH)
@RunOnVirtualThread
public class AmplifySiteController {

    private static final Logger LOG = Logger.getLogger(AmplifySiteController.class);
    private static final String FORWARDED_FOR = "X-Forwarded-For";
    private static final int BUFFER_BYTES = 16 * 1024;
    private static final String CHALLENGE = "Basic realm=\"Amplify\"";

    private final AmplifySite site;
    private final AmplifySiteFiles files;
    private final AmplifyVisits visits;
    private final AmplifyCompute compute;
    private final AmplifyComputeProxy proxy;
    private final AmplifyService amplify;
    private final CurrentVertxRequest currentVertxRequest;

    @Inject
    public AmplifySiteController(AmplifySite site, AmplifySiteFiles files, AmplifyVisits visits,
                                 AmplifyCompute compute, AmplifyComputeProxy proxy, AmplifyService amplify,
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
            S3Service.ObjectRead read = files.open(answer.bucket(), answer.key());
            S3Object file = read.object();
            response.header(HttpHeaders.CONTENT_TYPE, file.getContentType())
                    .header(HttpHeaders.ETAG, file.getETag());
            boolean unchanged = answer.status() == 200
                    && file.getETag().equals(headers.getHeaderString(HttpHeaders.IF_NONE_MATCH));
            if (unchanged) {
                response.status(304);
            } else {
                response.header(HttpHeaders.CONTENT_LENGTH, file.getSize());
            }
            if (HttpMethod.HEAD.equals(method) || unchanged) {
                close(read);
            } else {
                response.entity((StreamingOutput) out -> {
                    try (read) {
                        read.body().transferTo(out);
                    }
                });
            }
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
        Reply reply;
        try {
            reply = reply(wanted, branch, call(wanted, method, body));
        } catch (SocketTimeoutException e) {
            LOG.warnv("The server of {0} did not answer in time", wanted.job().jobArn());
            return Response.status(504).build();
        } catch (IOException e) {
            LOG.warnv("The server of {0} did not answer: {1}", wanted.job().jobArn(), e.getMessage());
            return Response.status(500).build();
        }
        if (reply.status() == 404 && wanted.notFound().isPresent()) {
            close(reply);
            return respond(wanted.notFound().get(), headers, method);
        }
        Response.ResponseBuilder response = Response.status(reply.status());
        MultiMap answered = MultiMap.caseInsensitiveMultiMap();
        reply.headers().forEach(header -> answered.add(header.getKey(), header.getValue()));
        HttpRelay.endToEnd(answered).remove(HttpHeaders.CONTENT_LENGTH)
                .forEach(header -> response.header(header.getKey(), header.getValue()));
        if (reply.length() >= 0) {
            response.header(HttpHeaders.CONTENT_LENGTH, reply.length());
        }
        if (reply.body() == null) {
            close(reply);
        } else {
            response.entity(new Relay(reply));
        }
        setAll(response, wanted.headers().apply(reply.status()));
        return response.build();
    }

    /** Asks the server, once more when it turns out to have exited before it got the request. */
    private Reply reply(ServerCall wanted, HostedBranch branch, Call call) throws IOException {
        Server server = server(wanted, branch);
        try {
            return proxy.send(server.endpoint(), call);
        } catch (Unreachable e) {
            if (!compute.hasExited(server)) {
                throw e;
            }
            return proxy.send(server(wanted, branch).endpoint(), call);
        } catch (IOException e) {
            compute.hasExited(server);
            throw e;
        }
    }

    private Server server(ServerCall wanted, HostedBranch branch) throws IOException {
        return compute.serverOf(wanted.job(), wanted.compute(), () -> amplify.isDeployed(branch, wanted.job()));
    }

    private Call call(ServerCall wanted, String method, InputStream body) throws IOException {
        HttpServerRequest request = currentVertxRequest.getCurrent().request();
        String host = RequestHost.of(request);
        MultiMap sent = HttpRelay.endToEnd(request.headers());
        String visitor = request.remoteAddress().hostAddress();
        String before = sent.get(FORWARDED_FOR);
        sent.set(FORWARDED_FOR, before == null ? visitor : before + ", " + visitor);
        sent.set("X-Forwarded-Proto", request.scheme());
        sent.set("X-Forwarded-Host", host);
        String declared = request.getHeader(HttpHeaders.CONTENT_LENGTH);
        boolean chunked = request.getHeader("Transfer-Encoding") != null;
        InputStream passed = body;
        if (wanted.fallback() || declared == null && !chunked && request.version() != HttpVersion.HTTP_2) {
            passed = null;
        } else if (declared == null && !chunked) {
            // Over HTTP/2 only reading tells whether there is a body.
            PushbackInputStream unread = new PushbackInputStream(body);
            int first = unread.read();
            if (first >= 0) {
                unread.unread(first);
            }
            passed = first >= 0 ? unread : null;
        }
        return new Call(method, host, wanted.uri(), sent.entries(), passed,
                declared == null || chunked ? -1 : Long.parseLong(declared.strip()));
    }

    /** The body of a server's answer. Each part goes to the visitor as it comes, as a framework streams a page. */
    private static final class Relay implements StreamingOutput {
        private final Reply reply;
        private LongConsumer done = bytes -> { };

        private Relay(Reply reply) {
            this.reply = reply;
        }

        private void whenDone(LongConsumer action) {
            done = action;
        }

        @Override
        public void write(OutputStream out) throws IOException {
            long bytes = 0;
            try (reply) {
                byte[] buffer = new byte[BUFFER_BYTES];
                for (int read = reply.body().read(buffer); read >= 0; read = reply.body().read(buffer)) {
                    out.write(buffer, 0, read);
                    out.flush();
                    bytes += read;
                }
            } finally {
                done.accept(bytes);
            }
        }
    }

    private static void close(Closeable read) {
        try {
            read.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
