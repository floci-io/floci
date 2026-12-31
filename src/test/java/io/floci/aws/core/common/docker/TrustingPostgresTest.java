package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TrustingPostgresTest {

    private static final TrustingPostgres.Database DATABASE = new TrustingPostgres.Database("shop", "d1",
            "000000000000", "us-east-1", "postgres:17-alpine", Optional.empty(), "owner", "app");

    private final EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
    private final ContainerBuilder containers = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder spec = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final TrustingPostgres postgres = new TrustingPostgres(containers, lifecycle, detector, config);

    TrustingPostgresTest() {
        when(config.storage().mode()).thenReturn("memory");
        when(containers.newContainer("postgres:17-alpine")).thenReturn(spec);
        when(lifecycle.create(any())).thenReturn("c-1");
    }

    @Test
    void aDatabaseThatDoesNotStartLeavesNoContainer() {
        IllegalStateException failure = new IllegalStateException("no such network");
        when(lifecycle.startCreated(any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { })));

        verify(spec).withEnv(List.of("POSTGRES_USER=owner", "POSTGRES_DB=app", "POSTGRES_HOST_AUTH_METHOD=trust"));
        // Once for what an earlier run left, once for this one.
        verify(lifecycle, times(2)).removeIfExistsStrict(anyString());
    }

    @Test
    void theFailureToRemoveItDoesNotHideWhyItFailed() {
        IllegalStateException failure = new IllegalStateException("no such network");
        IllegalStateException removal = new IllegalStateException("in use");
        when(lifecycle.startCreated(any(), any())).thenAnswer(call -> {
            doThrow(removal).when(lifecycle).removeIfExistsStrict(anyString());
            throw failure;
        });

        assertSame(removal, assertThrows(IllegalStateException.class,
                () -> postgres.start(DATABASE, started -> { })).getSuppressed()[0]);
    }

    @Test
    void itsPortIsPublishedOnTheLoopbackAddressOnlyOrNotAtAll() {
        when(lifecycle.startCreated(any(), any())).thenThrow(new IllegalStateException("stop here"));

        assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { }));
        verify(spec).withLoopbackPortBinding(5432, 0);
        verify(spec, never()).withExposedPort(5432);

        when(detector.isRunningInContainer()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> postgres.start(DATABASE, started -> { }));
        verify(spec, times(1)).withLoopbackPortBinding(5432, 0);
        verify(spec).withExposedPort(5432);
    }
}
