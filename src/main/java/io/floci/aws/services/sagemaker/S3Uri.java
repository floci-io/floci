package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;

record S3Uri(String bucket, String key) {

    /** The location a request gives as {@code member}, refused with {@code errorCode} when it is not one. */
    static S3Uri requested(String member, String location, String errorCode) {
        try {
            return parse(location);
        } catch (IllegalArgumentException e) {
            throw new AwsException(errorCode, member + " must be an s3:// location: " + location, 400);
        }
    }

    static S3Uri parse(String uri) {
        if (uri == null || !uri.startsWith("s3://")) {
            throw new IllegalArgumentException("Expected s3:// URI");
        }
        String rest = uri.substring(5);
        int slash = rest.indexOf('/');
        String bucket = slash < 0 ? rest : rest.substring(0, slash);
        if (bucket.isBlank()) {
            throw new IllegalArgumentException("Expected s3://<bucket>/<key>, got: " + uri);
        }
        if (slash < 0) {
            return new S3Uri(bucket, "");
        }
        return new S3Uri(bucket, rest.substring(slash + 1));
    }
}
