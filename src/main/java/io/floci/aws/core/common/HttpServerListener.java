package io.floci.aws.core.common;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;

import java.net.BindException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

/** One HTTP listener. Closing it also prevents a pending rebind from opening its address again. */
public final class HttpServerListener {

    private static final int REBIND_RETRIES = 6;
    private static final long FIRST_REBIND_WAIT_MILLIS = 10;

    private final Vertx vertx;
    private final Supplier<HttpServer> createServer;
    private final Function<HttpServer, Future<HttpServer>> bind;
    private final Duration operationTimeout;
    private HttpServer server;
    private Future<Void> closing;
    private boolean stopped;

    public HttpServerListener(Vertx vertx, Supplier<HttpServer> createServer,
                              Function<HttpServer, Future<HttpServer>> bind) {
        this(vertx, createServer, bind, Duration.ZERO);
    }

    /** The optional timeout bounds each bind and close. A zero duration leaves them to Vert.x. */
    public HttpServerListener(Vertx vertx, Supplier<HttpServer> createServer,
                              Function<HttpServer, Future<HttpServer>> bind, Duration operationTimeout) {
        this.operationTimeout = operationTimeout;
        this.vertx = vertx;
        this.createServer = createServer;
        this.bind = bind;
    }

    /**
     * Starts this listener once, retrying a fixed port only when a previous listener may still hold it.
     * Completes with no server if the owner closed the listener before the bind.
     */
    public Future<HttpServer> listen(int port, boolean rebind) {
        int retries = port != 0 && rebind ? REBIND_RETRIES : 0;
        return Future.succeededFuture().compose(ignored -> attempt(create(), retries, FIRST_REBIND_WAIT_MILLIS));
    }

    private synchronized HttpServer create() {
        if (stopped) {
            return null;
        }
        server = createServer.get();
        closing = null;
        return server;
    }

    private synchronized Future<HttpServer> bindIfOpen(HttpServer next) {
        return stopped ? Future.succeededFuture() : bounded(bind.apply(next));
    }

    private Future<HttpServer> attempt(HttpServer next, int retries, long waitMillis) {
        return Future.succeededFuture().compose(ignored -> bindIfOpen(next)).recover(failure -> {
            if (retries == 0 || !(failure instanceof BindException)) {
                return Future.failedFuture(failure);
            }
            return closeAfterBindFailure(failure).compose(ignored -> rebindAfter(retries - 1, waitMillis));
        });
    }

    private Future<Void> closeAfterBindFailure(Throwable failure) {
        return closeServer().recover(closeFailure -> {
            if (closeFailure != failure) {
                failure.addSuppressed(closeFailure);
            }
            return Future.failedFuture(failure);
        });
    }

    private Future<HttpServer> rebindAfter(int retries, long waitMillis) {
        HttpServer replacement = create();
        if (replacement == null) {
            return Future.succeededFuture();
        }
        Promise<Void> delay = Promise.promise();
        vertx.setTimer(waitMillis, fired -> delay.complete());
        return bounded(delay.future()).compose(fired -> attempt(replacement, retries, waitMillis * 2));
    }

    /** Stops the current server, including one whose bind failed or whose retry is still waiting. */
    public synchronized Future<Void> close() {
        stopped = true;
        return closeServer();
    }

    private synchronized Future<Void> closeServer() {
        if (server == null) {
            return Future.succeededFuture();
        }
        if (closing == null || closing.failed()) {
            closing = Future.succeededFuture().compose(ignored -> bounded(server.close()));
        }
        return closing;
    }

    private <T> Future<T> bounded(Future<T> operation) {
        if (operationTimeout.isZero()) {
            return operation;
        }
        return Future.fromCompletionStage(operation.toCompletionStage().toCompletableFuture()
                .orTimeout(operationTimeout.toMillis(), TimeUnit.MILLISECONDS));
    }
}
