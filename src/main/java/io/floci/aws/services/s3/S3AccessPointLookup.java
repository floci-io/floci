package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.s3.model.S3AccessPoint;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;

import java.util.Optional;

final class S3AccessPointLookup {

    private S3AccessPointLookup() {
    }

    static S3AccessPointService resolveService(Instance<S3AccessPointService> instance) {
        if (instance == null || !instance.isResolvable()) {
            return null;
        }
        return instance.get();
    }

    static String currentAccessPointArn(Instance<RequestContext> requestContextInstance) {
        if (requestContextInstance == null || !requestContextInstance.isResolvable()) {
            return null;
        }
        try {
            return requestContextInstance.get().getS3AccessPointArn();
        } catch (ContextNotActiveException ignored) {
            // Outside an active HTTP request scope; no access point routing applies.
            return null;
        }
    }

    static Optional<S3AccessPoint> currentAccessPointForBucket(
            Instance<S3AccessPointService> accessPointServiceInstance,
            Instance<RequestContext> requestContextInstance,
            String bucketName) {
        String apArn = currentAccessPointArn(requestContextInstance);
        if (apArn == null) {
            return Optional.empty();
        }
        S3AccessPointService apService = resolveService(accessPointServiceInstance);
        if (apService == null) {
            return Optional.empty();
        }
        return apService.findByArn(apArn)
                .filter(ap -> bucketName != null && bucketName.equals(ap.getBucket()));
    }
}
