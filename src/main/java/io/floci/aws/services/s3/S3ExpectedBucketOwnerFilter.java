package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ResteasyRequests;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;

/**
 * Refuses a request whose {@code x-amz-expected-bucket-owner} names another account than the bucket's owner. The
 * operations the condition does not apply to are left out: ListBuckets, which names no bucket, CreateBucket, and
 * S3 Control, which is another route. {@link S3Controller} checks a copy's
 * {@code x-amz-source-expected-bucket-owner}.
 *
 * <p>Runs after {@code IamEnforcementFilter}, at the default priority, so a request IAM refuses is answered by IAM.
 * A bucket that does not exist is left to the request, which answers {@code NoSuchBucket}.
 */
@Provider
@Priority(Priorities.USER + 50)
public class S3ExpectedBucketOwnerFilter implements ContainerRequestFilter {

    private final S3Service s3Service;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3ExpectedBucketOwnerFilter(S3Service s3Service, @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        String expectedOwner = ctx.getHeaderString("x-amz-expected-bucket-owner");
        if (expectedOwner == null || !S3SignatureFilterScope.routedToS3(resourceInfo)) {
            return;
        }
        MultivaluedMap<String, String> pathParameters = ctx.getUriInfo().getPathParameters();
        String bucket = pathParameters.getFirst("bucket");
        if (bucket == null || bucket.isEmpty()
                || createsBucket(ctx.getMethod(), pathParameters.getFirst("key") == null,
                        ResteasyRequests.queryParameters(ctx))) {
            return;
        }
        try {
            s3Service.requireExpectedBucketOwner(bucket, pathParameters.getFirst("key"), expectedOwner);
        } catch (AwsException refused) {
            // S3Controller never takes this request, so it records none of the events it records itself.
            ctx.setProperty(S3CloudTrailFilter.REFUSED_BEFORE_CONTROLLER_PROPERTY, Boolean.TRUE);
            throw refused;
        }
    }

    /** CreateBucket is a PUT of the bucket's own path with no subresource, as the other bucket PUTs have one. */
    private static boolean createsBucket(String method, boolean bucketRequest, MultivaluedMap<String, String> query) {
        return bucketRequest && "PUT".equals(method) && query.keySet().stream().allMatch("x-id"::equals);
    }
}
