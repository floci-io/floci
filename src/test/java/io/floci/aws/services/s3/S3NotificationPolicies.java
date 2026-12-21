package io.floci.aws.services.s3;

final class S3NotificationPolicies {

    private S3NotificationPolicies() {
    }

    static String allowBucket(String action, String arn, String bucket, String owner) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"s3.amazonaws.com"},
                 "Action":"%s","Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"arn:aws:s3:::%s"},
                 "StringEquals":{"aws:SourceAccount":"%s"}}}]}
                """.formatted(action, arn, bucket, owner);
    }
}
