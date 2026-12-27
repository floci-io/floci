package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amplify.AmplifyService.HostedApp;
import io.floci.aws.services.amplify.AmplifyService.HostedBranch;
import io.floci.aws.services.amplify.AmplifySiteFilter.Visit;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.Branch;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AmplifySiteControllerTest {

    @ParameterizedTest
    @ValueSource(ints = {500, 503})
    void visitThatFailsIsRecordedWithTheStatusItIsAnsweredWith(int status) {
        RuntimeException failure = status == 500 ? new IllegalStateException("disk")
                : new AwsException("SlowDown", "Reduce your request rate.", status);
        App app = new App();
        app.setAppArn("arn:aws:amplify:us-east-1:000000000000:apps/d1");
        HostedBranch branch = new HostedBranch("000000000000", "us-east-1", app, new Branch(), Optional.empty());
        Visit visit = new Visit(new HostedApp("000000000000", "us-east-1", app, "main"), Optional.of(branch),
                Instant.now(), "main.d1.amplifyapp.com", "/a", null);
        AmplifySite site = mock(AmplifySite.class);
        when(site.answer(any(), any(), any(), any(), any())).thenThrow(failure);
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(5000, "192.0.2.1"));
        when(request.method()).thenReturn(HttpMethod.GET);
        RoutingContext context = mock(RoutingContext.class);
        when(context.get(AmplifySiteFilter.VISIT_KEY)).thenReturn(visit);
        when(context.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(context);
        AmplifyVisits visits = new AmplifyVisits();
        AmplifySiteController controller = new AmplifySiteController(site, mock(AmplifySiteFiles.class), visits,
                current);

        assertSame(failure, assertThrows(RuntimeException.class, () -> controller.get(mock(HttpHeaders.class))));
        assertEquals(List.of(status), visits.between(app, Optional.empty(), Instant.EPOCH, Instant.now()).stream()
                .map(AmplifyVisits.Visited::status).toList());
    }
}
