package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/**
 * The files a service offers for download through presigned URLs, in a bucket Floci keeps for the service in each
 * account and Region. AWS keeps them in buckets of its own.
 */
@ApplicationScoped
public class ServiceFiles {

    private final S3Service s3Service;
    private final PreSignedUrlGenerator presignedUrls;
    private final String baseUrl;

    @Inject
    public ServiceFiles(S3Service s3Service, PreSignedUrlGenerator presignedUrls, EmulatorConfig config) {
        this.s3Service = s3Service;
        this.presignedUrls = presignedUrls;
        this.baseUrl = config.effectiveBaseUrl();
    }

    /**
     * Writes the file and presigns its URL. {@code files} names the bucket's kind of files, such as
     * {@code translate-terminologies}. An account that made the bucket first is refused as {@code errorCode}, so its
     * owner gets no other account's files.
     */
    public synchronized String link(String files, String account, String region, String key, byte[] file,
                                    String contentType, int expirySeconds, String errorCode) {
        String bucket = bucket(files, account, region);
        if (!s3Service.ownsBucket(bucket)) {
            if (s3Service.bucketExists(bucket)) {
                throw new AwsException(errorCode, "The bucket " + bucket
                        + ", which Floci keeps these files in, belongs to another account.", 500);
            }
            s3Service.createBucket(bucket, region);
        }
        s3Service.putObject(bucket, key, file, contentType, Map.of());
        return presignedUrls.generatePresignedUrl(baseUrl, bucket, key, "GET", expirySeconds, region, account);
    }

    /** Deletes the files whose key starts with {@code prefix}. */
    public synchronized void delete(String files, String account, String region, String prefix) {
        String bucket = bucket(files, account, region);
        if (s3Service.ownsBucket(bucket)) {
            s3Service.deleteObjectsWithPrefix(bucket, prefix, object -> { });
        }
    }

    private static String bucket(String files, String account, String region) {
        return "floci-" + account + "-" + region + "-" + files;
    }
}
