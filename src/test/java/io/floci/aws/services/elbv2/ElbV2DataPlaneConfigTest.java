package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.PoolOptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ElbV2DataPlaneConfigTest {

    @ParameterizedTest
    @ValueSource(longs = {-1, Long.MIN_VALUE})
    void negativeHealthCheckIntervalCeilingNamesTheInvalidSetting(long millis) {
        ElbV2DataPlane plane = plane(60);
        plane.vertx = mock(Vertx.class);
        when(plane.config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(millis);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, plane::init);

        assertEquals("floci.services.elbv2.max-health-check-interval-millis must not be negative",
                error.getMessage());
        verifyNoInteractions(plane.vertx);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 1, 5000})
    void nonNegativeHealthCheckIntervalCeilingAllowsInitialization(long millis) {
        ElbV2DataPlane plane = plane(60);
        plane.vertx = mock(Vertx.class);
        when(plane.config.services().elbv2().maxHealthCheckIntervalMillis()).thenReturn(millis);

        plane.init();

        verify(plane.vertx, times(2)).createHttpClient(any(HttpClientOptions.class), any(PoolOptions.class));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, Integer.MIN_VALUE})
    void negativeBackendKeepAliveTimeoutNamesTheInvalidSetting(int seconds) {
        ElbV2DataPlane plane = plane(seconds);
        plane.vertx = mock(Vertx.class);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, plane::init);

        assertEquals("floci.services.elbv2.backend-keep-alive-timeout-seconds must be non-negative",
                error.getMessage());
        verifyNoInteractions(plane.vertx);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 60})
    void backendClientsUseConfiguredKeepAliveTimeout(int seconds) {
        ElbV2DataPlane plane = plane(seconds);
        plane.vertx = mock(Vertx.class);

        plane.init();

        ArgumentCaptor<HttpClientOptions> options = ArgumentCaptor.forClass(HttpClientOptions.class);
        verify(plane.vertx, times(2)).createHttpClient(options.capture(), any(PoolOptions.class));
        assertEquals(seconds, options.getAllValues().getFirst().getKeepAliveTimeout());
        assertEquals(seconds, options.getAllValues().getLast().getHttp2KeepAliveTimeout());
    }

    private static ElbV2DataPlane plane(int seconds) {
        ElbV2DataPlane plane = new ElbV2DataPlane(new ProxyPeerAddresses());
        plane.config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(plane.config.services().elbv2().backendKeepAliveTimeoutSeconds()).thenReturn(seconds);
        return plane;
    }
}
