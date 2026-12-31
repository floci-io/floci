package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The identity provider of each app and the access control of its environments. */
@ApplicationScoped
public class Gen3AccessStore {

    private final AccountAwareStorageBackend<Gen3IdentityProvider> providers;
    private final AccountAwareStorageBackend<Gen3AccessControl> controls;

    @Inject
    public Gen3AccessStore(StorageFactory storageFactory) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-identity-providers.json",
                        new TypeReference<Map<String, Gen3IdentityProvider>>() {}),
                storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-access-controls.json",
                        new TypeReference<Map<String, Gen3AccessControl>>() {}));
    }

    Gen3AccessStore(AccountAwareStorageBackend<Gen3IdentityProvider> providers,
                    AccountAwareStorageBackend<Gen3AccessControl> controls) {
        this.providers = providers;
        this.controls = controls;
    }

    Optional<Gen3IdentityProvider> provider(String region, String appName) {
        return providers.get(region + "/" + appName);
    }

    void put(Gen3IdentityProvider provider) {
        providers.put(provider.region() + "/" + provider.appName(), provider);
    }

    void deleteProvider(String region, String appName) {
        providers.delete(region + "/" + appName);
    }

    Optional<Gen3AccessControl> control(String region, String appName, String environmentName) {
        return controls.get(key(region, appName, environmentName));
    }

    List<Gen3AccessControl> controls(String region, String appName) {
        return controls.scan(key -> key.startsWith(key(region, appName, "")));
    }

    void put(Gen3AccessControl control) {
        controls.put(key(control.region(), control.appName(), control.environmentName()), control);
    }

    void deleteControl(String region, String appName, String environmentName) {
        controls.delete(key(region, appName, environmentName));
    }

    void deleteOfApp(String region, String appName) {
        controls(region, appName).forEach(control -> deleteControl(region, appName, control.environmentName()));
        deleteProvider(region, appName);
    }

    void clear() {
        providers.clear();
        controls.clear();
    }

    private static String key(String region, String appName, String environmentName) {
        return region + "/" + appName + "/" + environmentName;
    }
}
