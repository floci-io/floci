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

    /** The operation a listing calls, as {@code s3:<Operation>}, whose request the table reads its keys from. */
    private static final String LISTING = "s3:ListObjectsV2";
    /** The query parameter a ListObjectsV2 names the key prefix it lists under by. */
    private static final String PREFIX_PARAMETER = "prefix";

    private S3ConditionKeys() {}

    /** The context of a listing under {@code prefix}, offered as the empty string when the listing names none. */
    public static Map<String, List<String>> listing(String prefix) {
        return IamConditionContextResolver.withQueryParameter(Map.of(), LISTING, PREFIX_PARAMETER,
                prefix == null ? "" : prefix);
    }

    /** The context of a listing naming {@code prefix}; none for a listing naming no prefix. */
    public static Map<String, List<String>> namedListing(String prefix) {
        return prefix == null ? Map.of() : listing(prefix);
    }
}
