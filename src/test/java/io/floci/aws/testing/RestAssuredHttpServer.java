package io.floci.aws.testing;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.restassured.RestAssured;
import io.restassured.config.RestAssuredConfig;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Objects;

/** A handler-backed stub that temporarily redirects RestAssured; callers must hold {@link ParallelLocks#PORTS}. */
public final class RestAssuredHttpServer implements AutoCloseable {

    private final HttpServer server;
    private final String previousBaseUri = RestAssured.baseURI;
    private final String previousBasePath = RestAssured.basePath;
    private final int previousPort = RestAssured.port;
    private final RestAssuredConfig previousConfig = RestAssured.config;

    public RestAssuredHttpServer(HttpHandler handler) throws IOException {
        Objects.requireNonNull(handler);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/", handler);
            server.start();
        } catch (RuntimeException | Error failure) {
            server.stop(0);
            throw failure;
        }
        RestAssured.baseURI = "http://127.0.0.1";
        RestAssured.basePath = "";
        RestAssured.port = server.getAddress().getPort();
    }

    @Override
    public void close() {
        try {
            server.stop(0);
        } finally {
            RestAssured.baseURI = previousBaseUri;
            RestAssured.basePath = previousBasePath;
            RestAssured.port = previousPort;
            RestAssured.config = previousConfig;
        }
    }
}
