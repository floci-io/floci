package io.floci.aws.services.s3;

import java.util.Map;
import java.util.Optional;

/**
 * The names S3 server access logs record requests under, by the S3 operation a request calls. AWS publishes no
 * complete list, so each name here is one AWS shows for its operation:
 * <ul>
 *   <li>the S3 User Guide's "Amazon S3 server access log format": {@code REST.GET.VERSIONING},
 *   {@code REST.GET.LOGGING_STATUS}, {@code REST.GET.BUCKETPOLICY}, {@code REST.PUT.OBJECT},
 *   {@code REST.COPY.OBJECT_GET} and {@code BATCH.DELETE.OBJECT};</li>
 *   <li>the AWS Storage Blog's "Disabling ACLs for existing Amazon S3 workloads with information in S3 server access
 *   logs and AWS CloudTrail", whose table pairs CloudTrail's names with these: {@code REST.GET.OBJECT},
 *   {@code REST.PUT.OBJECT}, {@code REST.GET.BUCKET} for {@code ListObjects}, {@code REST.DELETE.OBJECT}, and
 *   {@code REST.PUT.ACL} for both {@code PutObjectAcl} and {@code PutBucketAcl};</li>
 *   <li>the AWS Storage Blog's "Optimize storage costs by analyzing API operations on Amazon S3":
 *   {@code REST.HEAD.OBJECT} and {@code REST.GET.LIFECYCLE};</li>
 *   <li>the AWS Storage Blog's "Query Amazon S3 access logs instantly with CloudWatch and S3 Tables":
 *   {@code REST.GET.OBJECT_ACL}, {@code REST.GET.OBJECT_ATTRIBUTES}, {@code REST.GET.OBJECT_TAGGING} and
 *   {@code REST.SELECT.OBJECT_CONTENT};</li>
 *   <li>AWS re:Post's article on reading multipart uploads in server access logs: {@code REST.POST.UPLOADS},
 *   {@code REST.PUT.PART}, {@code REST.COPY.PART}, {@code REST.POST.UPLOAD} and {@code REST.COPY.OBJECT}.</li>
 * </ul>
 * A request whose operation has no name here is not recorded. S3 delivers server access logs on a best-effort basis,
 * so a request missing from them is within what it promises, where a record under a name S3 doesn't use would not be.
 */
final class S3AccessLogOperations {

    /** The record a copy leaves in the log of the bucket it reads from. */
    static final String COPY_OBJECT_GET = "REST.COPY.OBJECT_GET";
    /** The record of each object a {@code DeleteObjects} request deletes. */
    static final String BATCH_DELETE_OBJECT = "BATCH.DELETE.OBJECT";

    static final String COPY_OBJECT = "CopyObject";
    static final String DELETE_OBJECTS = "DeleteObjects";

    private static final Map<String, String> NAMES = Map.ofEntries(
            Map.entry("GetObject", "REST.GET.OBJECT"),
            Map.entry("PutObject", "REST.PUT.OBJECT"),
            Map.entry("DeleteObject", "REST.DELETE.OBJECT"),
            Map.entry("HeadObject", "REST.HEAD.OBJECT"),
            Map.entry("ListObjects", "REST.GET.BUCKET"),
            // CloudTrail records ListObjectsV2 as ListObjects, the name the table pairs with REST.GET.BUCKET.
            Map.entry("ListObjectsV2", "REST.GET.BUCKET"),
            Map.entry("GetBucketVersioning", "REST.GET.VERSIONING"),
            Map.entry("GetBucketLogging", "REST.GET.LOGGING_STATUS"),
            Map.entry("GetBucketPolicy", "REST.GET.BUCKETPOLICY"),
            Map.entry("GetBucketLifecycle", "REST.GET.LIFECYCLE"),
            Map.entry("GetBucketLifecycleConfiguration", "REST.GET.LIFECYCLE"),
            Map.entry("PutObjectAcl", "REST.PUT.ACL"),
            Map.entry("PutBucketAcl", "REST.PUT.ACL"),
            Map.entry("GetObjectAcl", "REST.GET.OBJECT_ACL"),
            Map.entry("GetObjectAttributes", "REST.GET.OBJECT_ATTRIBUTES"),
            Map.entry("GetObjectTagging", "REST.GET.OBJECT_TAGGING"),
            Map.entry("SelectObjectContent", "REST.SELECT.OBJECT_CONTENT"),
            Map.entry(COPY_OBJECT, "REST.COPY.OBJECT"),
            Map.entry("CreateMultipartUpload", "REST.POST.UPLOADS"),
            Map.entry("UploadPart", "REST.PUT.PART"),
            Map.entry("UploadPartCopy", "REST.COPY.PART"),
            Map.entry("CompleteMultipartUpload", "REST.POST.UPLOAD"),
            Map.entry(DELETE_OBJECTS, BATCH_DELETE_OBJECT));

    private S3AccessLogOperations() {
    }

    /** The name a request calling the S3 {@code operation} is recorded under; empty when it isn't recorded. */
    static Optional<String> forOperation(String operation) {
        return operation == null ? Optional.empty() : Optional.ofNullable(NAMES.get(operation));
    }
}
