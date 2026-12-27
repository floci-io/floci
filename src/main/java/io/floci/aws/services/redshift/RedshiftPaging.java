package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;

/** The page size the Redshift Describe operations share: {@code MaxRecords} from 20 to 100, 100 when left out. */
final class RedshiftPaging {

    private static final int MIN_MAX_RECORDS = 20;
    private static final int MAX_MAX_RECORDS = 100;

    private RedshiftPaging() {
    }

    /** {@code maxRecords}, or 100 for a request without one; InvalidParameterValue outside 20 to 100. */
    static int maxRecords(Integer maxRecords) {
        int limit = maxRecords == null ? MAX_MAX_RECORDS : maxRecords;
        if (limit < MIN_MAX_RECORDS || limit > MAX_MAX_RECORDS) {
            throw new AwsException("InvalidParameterValue",
                    "MaxRecords must be between " + MIN_MAX_RECORDS + " and " + MAX_MAX_RECORDS + ".", 400);
        }
        return limit;
    }
}
