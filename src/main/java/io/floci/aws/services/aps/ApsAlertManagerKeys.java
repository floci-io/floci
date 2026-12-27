package io.floci.aws.services.aps;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.ServicePrincipalKeys;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

/**
 * The keys standing for AMP acting for a workspace, which the workspace's Alertmanager signs SNS publishes with, kept
 * in AMP's storage beside the workspaces, so that a key lasts exactly as long as its workspace does.
 */
@ApplicationScoped
public class ApsAlertManagerKeys extends ServicePrincipalKeys {

    @Inject
    public ApsAlertManagerKeys(StorageFactory storageFactory) {
        super(storageFactory.create("aps", "aps-alert-manager-keys.json", new TypeReference<>() {}));
    }
}
