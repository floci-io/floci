package io.floci.aws.config;

import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.EmulatorStorageSettings;
import io.floci.aws.lifecycle.ResetPreservedPaths;
import io.floci.aws.services.pricing.PricingService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

@ApplicationScoped
public class AwsResetPreservedPaths implements ResetPreservedPaths {

    private final EmulatorConfig config;
    private final EmulatorStorageSettings storage;

    @Inject
    public AwsResetPreservedPaths(EmulatorConfig config, ServiceConfigAccess serviceConfigAccess) {
        this.config = config;
        this.storage = new EmulatorStorageSettings(config, serviceConfigAccess);
    }

    @Override
    public Set<Path> paths() {
        Set<Path> paths = new HashSet<>();
        paths.add(Path.of(config.storage().persistentPath(), PricingService.AWS_PRICE_LIST_DIRECTORY));
        Stream.of(config.aiMockConfigFile(),
                        config.services().stepfunctions().mockConfigFile(),
                        config.services().pricing().snapshotPath(),
                        config.services().iam().partnerPermissionBoundariesPath(),
                        config.services().ec2().managedPrefixListCatalogPath(),
                        config.services().appsync().trustedCognitoPoolsFile(),
                        config.storage().regionMigrationFile(),
                        config.docker().dockerConfigPath())
                .flatMap(Optional::stream)
                .filter(value -> !value.isBlank())
                .map(Path::of)
                .forEach(paths::add);
        paths.addAll(storage.filesOfServicesInMemory());
        return paths;
    }
}
