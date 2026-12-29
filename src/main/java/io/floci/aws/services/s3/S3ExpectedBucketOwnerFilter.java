package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.UrlEncodedTags;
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
 * Refuses a request whose {@code x-amz-expected-bucket-owner} names another account than the bucket's owner: the
 * header, or the query parameter of that name an SDK presigner moves the header into. The operations the condition
 * does not apply to are left out: ListBuckets, which names no bucket, CreateBucket, and S3 Control, which is another
 * route. {@link S3Controller} checks a copy's {@code x-amz-source-expected-bucket-owner}.
 *
 * <p>Runs after {@code IamEnforcementFilter}, at the default priority, so a request IAM refuses is answered by IAM.
 * A bucket that does not exist is left to the request, which answers {@code NoSuchBucket}.
 */
@Provider
@Priority(Priorities.USER + 50)
public class S3ExpectedBucketOwnerFilter implements ContainerRequestFilter {

    private static final String EXPECTED_OWNER = "x-amz-expected-bucket-owner";

    private final S3Service s3Service;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3ExpectedBucketOwnerFilter(S3Service s3Service, @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext ctx) {
        if (!S3SignatureFilterScope.routedToS3(resourceInfo)) {
            return;
        }
        MultivaluedMap<String, String> query = ResteasyRequests.queryParameters(ctx);
        String expectedOwner = UrlEncodedTags.headerOrQuery(ctx.getHeaderString(EXPECTED_OWNER), query,
                EXPECTED_OWNER);
        if (expectedOwner == null) {
            return;
        }
        MultivaluedMap<String, String> pathParameters = ctx.getUriInfo().getPathParameters();
        String bucket = pathParameters.getFirst("bucket");
        String key = pathParameters.getFirst("key");
        if (bucket == null || bucket.isEmpty()
                || key == null && S3QueryParams.createsBucket(ctx.getMethod(), query)) {
            return;
        }
        try {
            s3Service.requireExpectedBucketOwner(bucket, key, expectedOwner);
        } catch (AwsException refused) {
            // S3Controller never takes this request, so it records none of the events it records itself.
            ctx.setProperty(S3CloudTrailFilter.REFUSED_BEFORE_CONTROLLER_PROPERTY, Boolean.TRUE);
            throw refused;
        }
    }
}
