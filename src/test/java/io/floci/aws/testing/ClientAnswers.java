package io.floci.aws.testing;

import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;

import java.util.function.Function;

/**
 * Sends a Vert.x HTTP client request and reads its answer. The reader is attached before the request leaves: a body
 * that arrives before its reader is lost and reads as empty, so a test that asks for it after the send can fail on a
 * busy machine.
 */
public final class ClientAnswers {

    private ClientAnswers() {
    }

    public static <T> Future<T> answer(HttpClientRequest request, Function<HttpClientResponse, Future<T>> read) {
        return answer(request, (Buffer) null, read);
    }

    /** As above, with {@code body} as the request's own when it is not null. */
    public static <T> Future<T> answer(HttpClientRequest request, String body,
                                       Function<HttpClientResponse, Future<T>> read) {
        return answer(request, body == null ? null : Buffer.buffer(body), read);
    }

    public static <T> Future<T> answer(HttpClientRequest request, Buffer body,
                                       Function<HttpClientResponse, Future<T>> read) {
        Future<T> answer = request.response().compose(read);
        if (body == null) {
            request.end();
        } else {
            request.end(body);
        }
        return answer;
    }
}
