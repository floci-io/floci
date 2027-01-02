package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.model.Bucket;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Internal S3 transfers retain separate object and prefix permissions. */
public enum S3ScratchSpace {
    /** Spectrum writes each scratch object, deletes it, and stops an upload of one it abandons. */
    SPECTRUM(S3Service.REDSHIFT_SPECTRUM_SCRATCH_BUCKET, S3Service.REDSHIFT_SPECTRUM_SCRATCH_TAG_VALUE,
            "spectrum-%s\\.csv", false),
    /** UNLOAD does as much with the objects it stages, and reads them back and lists their prefix too. */
    UNLOAD(S3Service.REDSHIFT_UNLOAD_STAGING_BUCKET, S3Service.REDSHIFT_UNLOAD_STAGING_TAG_VALUE,
            "unload/%s/", true);

    private final String bucketName;
    private final String tagValue;
    private final Pattern resourcePattern;
    private final Set<String> actions;
    private final String listing;

    /**
     * The actions are those of the requests a transfer sends, as the route table resolves them ({@link S3Requests}):
     * they are the same whatever object of the space a request names, so the bucket's name stands for the key.
     */
    S3ScratchSpace(String bucketName, String tagValue, String keyPattern, boolean readBack) {
        this.bucketName = bucketName;
        this.tagValue = tagValue;
        listing = S3Requests.action(S3Requests.listing(bucketName, bucketName));
        Set<String> granted = new HashSet<>();
        List.of(S3Requests.objectWrite(bucketName, bucketName), S3Requests.objectDelete(bucketName, bucketName),
                S3Requests.uploadAbort(bucketName, bucketName, bucketName))
                .forEach(operation -> granted.add(S3Requests.action(operation)));
        if (readBack) {
            granted.add(S3Requests.action(S3Requests.objectRead(bucketName, bucketName)));
            granted.add(listing);
        }
        actions = Set.copyOf(granted);
        resourcePattern = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":s3:::" + Pattern.quote(bucketName)
                + "/" + keyPattern.formatted("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"));
    }

    public String bucketName() {
        return bucketName;
    }

    boolean matchesBucket(Bucket bucket) {
        return bucketName.equals(bucket.getName()) && bucket.getTags() != null
                && tagValue.equals(bucket.getTags().get(S3Service.INTERNAL_BUCKET_TAG_KEY));
    }

    /** Creation and tagging must finish before another transfer checks ownership. */
    public synchronized void ensureBucket(S3Service s3, String region) throws IOException {
        try {
            s3.createInternalBucket(bucketName, region);
        } catch (AwsException exception) {
            if (!"BucketAlreadyOwnedByYou".equals(exception.getErrorCode())) {
                throw exception;
            }
            if (!tagValue.equals(s3.getBucketTagging(bucketName).get(S3Service.INTERNAL_BUCKET_TAG_KEY))) {
                throw new IOException("Bucket \"" + bucketName + "\" already exists and is not Floci scratch space");
            }
            return;
        }
        s3.putBucketTagging(bucketName, Map.of(S3Service.INTERNAL_BUCKET_TAG_KEY, tagValue));
    }

    /**
     * Whether {@code action} is that of a transfer this space takes, on the registered resource alone. A listing has to
     * name {@code prefix}, the request's own, under it.
     */
    public boolean permits(String action, String registeredArn, List<String> resources, String prefix) {
        if (!actions.contains(action) || resources.isEmpty() || !resourcePattern.matcher(registeredArn).matches()) {
            return false;
        }
        if (listing.equals(action)) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(registeredArn);
            String bucketArn = AwsArnUtils.Arn.global(arn.partition(), "s3", "", bucketName).toString();
            String allowedPrefix = arn.resource().substring(bucketName.length() + 1);
            return prefix != null && prefix.startsWith(allowedPrefix)
                    && resources.stream().allMatch(bucketArn::equals);
        }
        return resources.stream().allMatch(resource -> this == UNLOAD
                ? resource.startsWith(registeredArn) : resource.equals(registeredArn));
    }
}
