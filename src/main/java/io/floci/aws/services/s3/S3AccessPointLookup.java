package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.s3.model.S3AccessPoint;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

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

    static String currentAccessPointOperation(Instance<RequestContext> requestContextInstance) {
        if (requestContextInstance == null || !requestContextInstance.isResolvable()) {
            return null;
        }
        try {
            return requestContextInstance.get().getS3AccessPointOperation();
        } catch (ContextNotActiveException ignored) {
            // Outside an active HTTP request scope; no access point routing applies.
            return null;
        }
    }

    static String routedBucketAccountId(Instance<RequestContext> requestContextInstance, String bucketName) {
        if (bucketName == null || requestContextInstance == null || !requestContextInstance.isResolvable()) {
            return null;
        }
        try {
            RequestContext ctx = requestContextInstance.get();
            return bucketName.equals(ctx.getS3AccessPointBucket()) ? ctx.getS3AccessPointBucketAccountId() : null;
        } catch (ContextNotActiveException ignored) {
            // Outside an active HTTP request scope; no access point routing applies.
            return null;
        }
    }

    static <T> T withAccessPointRoute(Instance<RequestContext> requestContextInstance,
                                      S3AccessPoint accessPoint, Supplier<T> action) {
        if (requestContextInstance == null || !requestContextInstance.isResolvable()) {
            return action.get();
        }
        RequestContext ctx;
        String previousArn;
        String previousBucket;
        String previousAccount;
        try {
            ctx = requestContextInstance.get();
            previousArn = ctx.getS3AccessPointArn();
            previousBucket = ctx.getS3AccessPointBucket();
            previousAccount = ctx.getS3AccessPointBucketAccountId();
        } catch (ContextNotActiveException ignored) {
            // Outside an active HTTP request scope; run without modifying request state.
            return action.get();
        }
        String nextArn = accessPoint != null ? accessPoint.arn() : null;
        String nextBucket = accessPoint != null ? accessPoint.getBucket() : null;
        String nextAccount = accessPoint != null ? accessPoint.getBucketAccountId() : null;
        if (Objects.equals(previousArn, nextArn)
                && Objects.equals(previousBucket, nextBucket)
                && Objects.equals(previousAccount, nextAccount)) {
            return action.get();
        }
        ctx.setS3AccessPointRoute(nextArn, nextBucket, nextAccount);
        try {
            return action.get();
        } finally {
            ctx.setS3AccessPointRoute(previousArn, previousBucket, previousAccount);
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
