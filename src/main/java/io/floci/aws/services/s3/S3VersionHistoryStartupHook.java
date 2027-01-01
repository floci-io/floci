package io.floci.aws.services.s3;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Moves the S3 version history persisted beside the objects into its own namespace, once the stores have loaded and
 * before any request reads it; see {@link S3Service#migrateLegacyVersionHistory()}.
 */
@ApplicationScoped
public class S3VersionHistoryStartupHook implements StartupHook {

    private final S3Service s3Service;

    @Inject
    public S3VersionHistoryStartupHook(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    @Override
    public String startupHookName() {
        return "S3 version history";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 60;
    }

    @Override
    public void onStartup() {
        s3Service.migrateLegacyVersionHistory();
    }
}
