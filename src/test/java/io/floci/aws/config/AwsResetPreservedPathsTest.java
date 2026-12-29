package io.floci.aws.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AwsResetPreservedPathsTest {

    // StorageFactory keeps everything under a preserved path, and Path.of("") resolves to the working directory,
    // which usually holds the data directory. A blank setting kept as a path would stop reset deleting anything.
    @Test
    void blankSettingsAreNotPreserved() {
        Optional<String> empty = Optional.of("");
        Optional<String> blank = Optional.of(" ");
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.storage().persistentPath()).thenReturn("/data");
        when(config.aiMockConfigFile()).thenReturn(empty);
        when(config.services().stepfunctions().mockConfigFile()).thenReturn(blank);
        when(config.services().pricing().snapshotPath()).thenReturn(empty);
        when(config.services().iam().partnerPermissionBoundariesPath()).thenReturn(blank);
        when(config.services().ec2().managedPrefixListCatalogPath()).thenReturn(empty);
        when(config.services().appsync().trustedCognitoPoolsFile()).thenReturn(blank);
        when(config.storage().regionMigrationFile()).thenReturn(empty);
        when(config.docker().dockerConfigPath()).thenReturn(blank);

        when(config.docker().resourceNamespace()).thenReturn(blank);

        assertEquals(Stream.of("pricing", "amazonmq", "amplifygen3", "aps", "docdb", "dsql", "ec2", "memorydb", "msk",
                        "neptune", "opensearch", "rds", "timestream-influxdb")
                .map(name -> Path.of("/data", name)).collect(Collectors.toSet()),
                new AwsResetPreservedPaths(config).paths());
    }
}
