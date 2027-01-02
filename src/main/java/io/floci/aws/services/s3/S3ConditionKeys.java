package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamConditionContextResolver;

import java.util.List;
import java.util.Map;

/**
 * The S3 condition keys a check Floci makes on a caller's behalf offers, read from the request condition key table as
 * a real request's are, for every place that makes one: a direct listing, a signed listing another service makes as a
 * role (Redshift COPY), and a Step Functions Distributed Map reading a bucket.
 */
public final class S3ConditionKeys {

    private S3ConditionKeys() {}

    /**
     * The context of a listing of {@code bucket} under {@code prefix}, offered as the empty string when the listing
     * names none, read for the operation the route table resolves the listing to ({@link S3Requests#listing}).
     */
    public static Map<String, List<String>> listing(String bucket, String prefix) {
        String value = prefix == null ? "" : prefix;
        return IamConditionContextResolver.withQueryParameter(Map.of(),
                S3Requests.entry(S3Requests.listing(bucket, value)), S3Requests.PREFIX_PARAMETER, value);
    }

    /** The context of a listing of {@code bucket} naming {@code prefix}; none for a listing naming no prefix. */
    public static Map<String, List<String>> namedListing(String bucket, String prefix) {
        return prefix == null ? Map.of() : listing(bucket, prefix);
    }
}
