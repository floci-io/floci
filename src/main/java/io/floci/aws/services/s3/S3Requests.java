package io.floci.aws.services.s3;

import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

/**
 * The operation, and the action it is authorized as, of a request Floci sends to S3 on another service's behalf, as the
 * role or the service that service acts as: the one the generated REST route table resolves the request's method and
 * path to, as S3 resolves a client's request, and the generated action table gives that operation. A service reads an
 * object with a GET of it, writes one with a PUT of it and deletes one with a DELETE of it, and lists a bucket with a
 * GET of the bucket naming the prefix it lists under, as the Amazon Redshift database developer guide has the role of a
 * COPY need "permission to perform a LIST operation on the Amazon S3 bucket to be accessed and a GET operation on the
 * Amazon S3 objects the bucket contains".
 */
public final class S3Requests {

    private static final String SERVICE = "s3";
    /** The query parameter a listing names the key prefix it lists under by. */
    static final String PREFIX_PARAMETER = "prefix";
    /** The query parameter a request on a multipart upload names the upload by. */
    private static final String UPLOAD_PARAMETER = "uploadId";

    private S3Requests() {}

    /** The operation a read of {@code key} in {@code bucket} is: a GET of the object, naming nothing else. */
    public static String objectRead(String bucket, String key) {
        return objectRequest(HttpMethod.GET, bucket, key);
    }

    /**
     * The operation a request by {@code method} of {@code key} in {@code bucket}, naming nothing else, is: a read of
     * the object by the method a client sends it with, as CloudFront reads an S3 origin by the viewer's GET or HEAD.
     */
    public static String objectRequest(String method, String bucket, String key) {
        return objectOperation(method, bucket, key, new MultivaluedHashMap<>());
    }

    /** The operation a write of {@code key} in {@code bucket} is: a PUT of the object, naming nothing else. */
    public static String objectWrite(String bucket, String key) {
        return objectOperation(HttpMethod.PUT, bucket, key, new MultivaluedHashMap<>());
    }

    /** The operation a delete of {@code key} in {@code bucket} is: a DELETE of the object, naming nothing else. */
    public static String objectDelete(String bucket, String key) {
        return objectOperation(HttpMethod.DELETE, bucket, key, new MultivaluedHashMap<>());
    }

    /** The operation stopping the multipart upload {@code uploadId} of {@code key}: a DELETE naming the upload. */
    public static String uploadAbort(String bucket, String key, String uploadId) {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle(UPLOAD_PARAMETER, uploadId);
        return objectOperation(HttpMethod.DELETE, bucket, key, query);
    }

    /** The operation a listing of {@code bucket} under {@code prefix}, none for a listing naming none, is. */
    public static String listing(String bucket, String prefix) {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        if (prefix != null) {
            query.putSingle(PREFIX_PARAMETER, prefix);
        }
        return operation(HttpMethod.GET, "/" + bucket, query);
    }

    /** The action {@code operation}, one of S3's, is authorized as. */
    public static String action(String operation) {
        return IamAuthorizedActions.actionFor(SERVICE, operation);
    }

    /** {@code operation} as {@code s3:<Operation>}, as the request condition key table gives an operation apart. */
    public static String entry(String operation) {
        return SERVICE + ":" + operation;
    }

    private static String objectOperation(String method, String bucket, String key,
                                          MultivaluedMap<String, String> query) {
        return operation(method, "/" + bucket + "/" + key, query);
    }

    private static String operation(String method, String path, MultivaluedMap<String, String> query) {
        return IamActionRegistry.routedOperation(SERVICE, method, path, query)
                .orElseThrow(() -> new IllegalStateException("The generated route table routes a " + method + " of "
                        + path + " to no S3 operation"));
    }
}
