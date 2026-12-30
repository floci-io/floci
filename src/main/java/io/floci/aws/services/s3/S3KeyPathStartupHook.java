package io.floci.aws.services.s3;

import io.floci.core.lifecycle.StartupHook;
import io.floci.core.lifecycle.StartupOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/**
 * Moves the S3 object bodies earlier releases kept at a path another key shared to paths of their own keys, once the
 * stores have loaded and the version history has moved, and before any request reads them; see
 * {@link S3Service#migrateFoldedKeyPaths()}.
 */
@ApplicationScoped
public class S3KeyPathStartupHook implements StartupHook {

    private final S3Service s3Service;

    @Inject
    public S3KeyPathStartupHook(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    @Override
    public String startupHookName() {
        return "S3 key paths";
    }

    @Override
    public int startupOrder() {
        return StartupOrder.STATE_RECOVERY + 61;
    }

    @Override
    public void onStartup() {
        s3Service.migrateFoldedKeyPaths();
    }
}
