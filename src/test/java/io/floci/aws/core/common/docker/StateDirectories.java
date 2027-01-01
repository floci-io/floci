package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.testing.StorageFactories;

import java.nio.file.Path;
import java.util.Set;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Starts of a Floci on a data directory, for the tests of what carries its ID ({@link StateDirectoryId}). */
public final class StateDirectories {

    private StateDirectories() {
    }

    /** The config of a Floci started on {@code directory} that keeps every service's records there. */
    public static EmulatorConfig start(Path directory) {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        start(config, Set.of("ec2", "ecr", "emr", "emrserverless"));
        return config;
    }

    /** Starts the Floci {@code config} configures, which keeps the records of {@code services} in its directory. */
    public static void start(EmulatorConfig config, Set<String> services) {
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString())).thenAnswer(asked ->
                services.contains(asked.<String>getArgument(0)) ? "persistent" : "memory");
        new StateDirectoryId(config, access).load();
    }
}
