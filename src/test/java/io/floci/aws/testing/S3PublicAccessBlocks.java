package io.floci.aws.testing;

/** The {@code PublicAccessBlockConfiguration} body a test sends to PutPublicAccessBlock. */
public final class S3PublicAccessBlocks {

    private S3PublicAccessBlocks() {
    }

    public static String configuration(boolean blockPublicAcls, boolean ignorePublicAcls,
                                       boolean blockPublicPolicy, boolean restrictPublicBuckets) {
        return """
                <PublicAccessBlockConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <BlockPublicAcls>%s</BlockPublicAcls>
                  <IgnorePublicAcls>%s</IgnorePublicAcls>
                  <BlockPublicPolicy>%s</BlockPublicPolicy>
                  <RestrictPublicBuckets>%s</RestrictPublicBuckets>
                </PublicAccessBlockConfiguration>
                """.formatted(blockPublicAcls, ignorePublicAcls, blockPublicPolicy, restrictPublicBuckets);
    }
}
