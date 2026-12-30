package io.floci.aws.services.amplifygen3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplify.AmplifyJobStore;
import io.floci.aws.services.amplify.AmplifySiteFiles;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServers;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.SocketAddress;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3AppTest {

    private static final String BUCKET = AmplifyJobStore.bucket("000000000000", "us-east-1");
    private static final String FOLDER = "gen3/sites/shop/preview/d1/";
    private static final String ROUTES = """
            {"source": "^/", "target": {"kind": "headers"}, "headers": {"x-powered-by": "Floci", "set-cookie": "r=1"}},
            {"source": "^/_image", "target": {"kind": "imageOptimization"}},
            {"source": "^/moved/(.*)$", "target": {"kind": "redirect", "statusCode": 308, "targetUri": "/$1"}},
            {"source": "^/$", "target": {"kind": "rewrite", "targetUri": "/index.html"}},
            {"source": ".*", "target": {"kind": "static", "cacheControl": "max-age=60"},
             "fallback": {"kind": "compute", "computeName": "web"}}""";
    private static final String MIDDLEWARE = """
            , "middleware": {"preCache": {"computeName": "first", "includeBody": true,
              "matcher": [{"source": "^/"}]}}""";

    private final AmplifySiteFiles files = mock(AmplifySiteFiles.class);
    private final Gen3Servers servers = mock(Gen3Servers.class);
    private final Gen3App app = new Gen3App(new Gen3Site(null, null, null, null, files, () -> 0),
            mock(Gen3DeploymentStore.class), servers, new SiteServerProxy(), files);
    private final Gen3Deployment deployment = new Gen3Deployment("000000000000", "us-east-1", "shop", "preview", "d1",
            "arn", "up", Gen3Deployment.SOURCE_CODE, null, Map.of(), Map.of(), Gen3Deployment.SUCCEEDED, null, null,
            0, null, null, null, null, null, null, null);
    private final MultiMap sent = MultiMap.caseInsensitiveMultiMap().add("Host", "shop.amplify.app");
    private HttpServer server;

    @BeforeEach
    void startTheServers() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("x-powered-by", "Node");
            exchange.getResponseHeaders().add("set-cookie", "s=1");
            answer(exchange, 201, exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + exchange.getRequestHeaders().getFirst("x-user") + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        });
        server.start();
        SiteServers.Server running = mock(SiteServers.Server.class);
        when(running.endpoint()).thenReturn(new EndpointInfo("127.0.0.1", server.getAddress().getPort()));
        when(servers.serverOf(any(), any(), any(), any())).thenReturn(running);
    }

    @AfterEach
    void stopTheServers() {
        server.stop(0);
    }

    @Test
    void aFileComesBeforeTheServer() throws IOException {
        has("static/a b.css", "css");

        Response file = get("/a%20b.css");
        assertEquals("200 css", read(file));
        assertEquals("max-age=60", file.getHeaderString("Cache-Control"));
        assertEquals("Floci", file.getHeaderString("x-powered-by"));

        Response rendered = get("/page?x=1");
        assertEquals("201 GET /page?x=1 null ", read(rendered));
        assertEquals(List.of("Floci"), rendered.getHeaders().get("x-powered-by"));
        assertEquals(List.of("s=1", "r=1"), rendered.getHeaders().get("set-cookie"));
    }

    @Test
    void rewritesAndRedirectsFollowTheRoute() throws IOException {
        has("static/index.html", "home");
        has("static/about/index.html", "about");

        assertEquals("200 home", read(get("/")));
        assertEquals("200 about", read(get("/about")));
        Response moved = get("/moved/x");
        assertEquals(308, moved.getStatus());
        assertEquals("/x", moved.getHeaderString("Location"));
    }

    @Test
    void theRoutesOfTheAppComeFirst() throws IOException {
        has("amplify.jsonc", "{\"routes\": {\"/page\": {\"to\": \"/other\"}, \"/old\": {\"to\": \"/n\", "
                + "\"status\": 302}}}");

        assertEquals("201 GET /other null ", read(get("/page")));
        assertEquals(302, get("/old").getStatus());
    }

    @Test
    void anImageIsServedAsItIsAndOneOfAnotherHostIsLeftToTheBrowser() throws IOException {
        has("static/sky.png", "png");

        assertEquals("200 png", read(get("/_image?url=%2Fsky.png&w=64")));
        assertEquals(404, get("/_image?url=https%3A%2F%2Fother.example%2Fa.png").getStatus());
        Response remote = get("/_image?url=https%3A%2F%2Fimg.example%2Fa.png");
        assertEquals(302, remote.getStatus());
        assertEquals("https://img.example/a.png", remote.getHeaderString("Location"));
    }

    @Test
    void theMiddlewareChangesTheRequestAndTheAnswer() throws IOException {
        first("modifiedRequest", Map.of("req-uri", "/inner?y=2", "req-0-header-set-x-user", "ann",
                "res-1-header-remove-x-powered-by", "", "res-0-header-append-set-cookie", "m=1"));

        Response response = visit(HttpMethod.POST, "/page", "body", MIDDLEWARE);

        assertEquals("201 POST /inner?y=2 ann body", read(response));
        assertNull(response.getHeaderString("x-powered-by"));
        assertEquals(List.of("s=1", "r=1", "m=1"), response.getHeaders().get("set-cookie"));
    }

    @Test
    void whatTheMiddlewareAppendsTakesThePlaceOfTheHeader() throws IOException {
        sent.set("x-user", "eve");
        first("modifiedRequest", Map.of("req-0-header-append-x-user", "ann", "res-0-header-append-x-powered-by", "me"));

        Response response = visit(HttpMethod.GET, "/page", null, MIDDLEWARE);

        assertEquals("201 GET /page ann ", read(response));
        assertEquals(List.of("me"), response.getHeaders().get("x-powered-by"));
    }

    @Test
    void theMiddlewareCanAnswerItself() throws IOException {
        first("earlyResponse", Map.of());

        Response response = visit(HttpMethod.GET, "/page", null, MIDDLEWARE);

        assertEquals("401 first", read(response));
        assertNull(response.getHeaderString("x-amplify-middleware-result"));
        assertNull(response.getHeaderString("x-powered-by"));
    }

    @Test
    void aServerThatDoesNotStartIsABadGateway() throws IOException {
        when(servers.serverOf(any(), any(), any(), any())).thenThrow(new IOException("no Docker"));

        assertEquals(502, get("/page").getStatus());
    }

    /** Has the middleware decide {@code result}, with what its protocol says of it in {@code headers}. */
    private void first(String result, Map<String, String> headers) throws IOException {
        HttpServer middleware = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        middleware.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("x-amplify-middleware-result", result);
            headers.forEach((name, value) -> exchange.getResponseHeaders().add("x-amplify-middleware-" + name, value));
            answer(exchange, 401, "first");
            middleware.stop(0);
        });
        middleware.start();
        SiteServers.Server running = mock(SiteServers.Server.class);
        when(running.endpoint()).thenReturn(new EndpointInfo("127.0.0.1", middleware.getAddress().getPort()));
        when(servers.serverOf(any(), eq("first"), any(), any())).thenReturn(running);
    }

    private static void answer(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private void has(String name, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        when(files.exists(BUCKET, FOLDER + name)).thenReturn(true);
        when(files.head(eq(BUCKET), eq(FOLDER + name), any(Integer.class))).thenReturn(bytes);
        when(files.open(BUCKET, FOLDER + name)).thenReturn(new S3Service.ObjectRead(
                new S3Object(BUCKET, FOLDER + name, bytes, "text/plain"), new ByteArrayInputStream(bytes)));
    }

    private Response get(String uri) {
        return visit(HttpMethod.GET, uri, null, "");
    }

    private Response visit(HttpMethod method, String uri, String body, String more) {
        Gen3Manifest manifest = Gen3Manifest.parse("""
                {"version": 1, "staticAssets": "static", "routes": [%s], "compute": {
                 "web": {"runtime": "NodeJs-24.x", "directory": "web", "entrypoint": "s.js"},
                 "first": {"runtime": "NodeJs-24.x", "directory": "first", "entrypoint": "s.js"}},
                 "imageSettings": {"domains": ["img.example"]}%s}""".formatted(ROUTES, more));
        HttpServerRequest request = mock(HttpServerRequest.class);
        if (body != null) {
            sent.set("Content-Length", String.valueOf(body.length()));
        }
        when(request.method()).thenReturn(method);
        when(request.scheme()).thenReturn("http");
        when(request.version()).thenReturn(HttpVersion.HTTP_1_1);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(5000, "192.0.2.1"));
        when(request.headers()).thenReturn(sent);
        when(request.getHeader(anyString())).thenAnswer(call -> sent.get(call.<String>getArgument(0)));
        return app.answer(deployment, manifest, request, uri,
                new ByteArrayInputStream(Optional.ofNullable(body).orElse("").getBytes(StandardCharsets.UTF_8)))
                .build();
    }

    private static String read(Response response) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        ((StreamingOutput) response.getEntity()).write(body);
        return response.getStatus() + " " + body.toString(StandardCharsets.UTF_8);
    }
}
