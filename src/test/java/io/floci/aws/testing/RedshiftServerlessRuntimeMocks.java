package io.floci.aws.testing;

import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

/** Stubs of a mocked {@link RedshiftServerlessRuntime}. */
public final class RedshiftServerlessRuntimeMocks {

    private RedshiftServerlessRuntimeMocks() {
    }

    /** Has {@code runtime} generate a password and start any workgroup without Docker. */
    public static void startWithoutDocker(RedshiftServerlessRuntime runtime) {
        when(runtime.generatePassword()).thenReturn("Generated123");
        when(runtime.start(any(String.class), any(String.class), any(String.class), any(String.class),
                any(String.class), any(String.class), any(Endpoint.class), anyBoolean(), any(), any(),
                any()))
                .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432));
    }
}
