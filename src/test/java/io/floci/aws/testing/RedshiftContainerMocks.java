package io.floci.aws.testing;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Stubs of a mocked {@link RedshiftContainerManager}. */
public final class RedshiftContainerMocks {

    private RedshiftContainerMocks() {
    }

    /** Has {@code containers} start any cluster without Docker, answering a handle that names that cluster. */
    public static void startWithoutDocker(RedshiftContainerManager containers) {
        when(containers.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                .thenAnswer(call -> new RedshiftContainerHandle("mock-container",
                        call.getArgument(1), "localhost", 5432));
    }
}
