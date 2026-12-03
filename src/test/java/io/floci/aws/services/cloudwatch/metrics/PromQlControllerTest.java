package io.floci.aws.services.cloudwatch.metrics;

import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A query's response not written within the execution timeout is reset, so a client that stops reading cannot keep
 * its result's memory counted; a response that ends first cancels the deadline.
 */
class PromQlControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void aResponseStillUnwrittenAtTheDeadlineIsReset() {
        Vertx vertx = mock(Vertx.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        RoutingContext context = mock(RoutingContext.class);
        when(context.vertx()).thenReturn(vertx);
        when(context.response()).thenReturn(response);
        when(vertx.setTimer(anyLong(), any())).thenReturn(7L);
        when(response.reset()).thenReturn(Future.succeededFuture());

        PromQlController.deadline(context, 20_000);

        ArgumentCaptor<Handler<Long>> timer = ArgumentCaptor.forClass(Handler.class);
        verify(vertx).setTimer(eq(20_000L), timer.capture());
        timer.getValue().handle(7L);
        verify(response).reset();
    }

    @Test
    @SuppressWarnings("unchecked")
    void aResponseThatEndedIsLeftAloneAndCancelsItsDeadline() {
        Vertx vertx = mock(Vertx.class);
        HttpServerResponse response = mock(HttpServerResponse.class);
        RoutingContext context = mock(RoutingContext.class);
        when(context.vertx()).thenReturn(vertx);
        when(context.response()).thenReturn(response);
        when(vertx.setTimer(anyLong(), any())).thenReturn(7L);
        when(response.ended()).thenReturn(true);

        PromQlController.deadline(context, 20_000);

        ArgumentCaptor<Handler<Long>> timer = ArgumentCaptor.forClass(Handler.class);
        verify(vertx).setTimer(eq(20_000L), timer.capture());
        timer.getValue().handle(7L);
        verify(response, never()).reset();
        ArgumentCaptor<Handler<AsyncResult<Void>>> ended = ArgumentCaptor.forClass(Handler.class);
        verify(context).addEndHandler(ended.capture());
        ended.getValue().handle(Future.succeededFuture());
        verify(vertx).cancelTimer(7L);
    }
}
