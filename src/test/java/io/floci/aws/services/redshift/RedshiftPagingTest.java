package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RedshiftPagingTest {

    @Test
    void maxRecordsDefaultsToTheMaximumAndKeepsAValueInRange() {
        assertEquals(100, RedshiftPaging.maxRecords(null));
        assertEquals(20, RedshiftPaging.maxRecords(20));
        assertEquals(57, RedshiftPaging.maxRecords(57));
        assertEquals(100, RedshiftPaging.maxRecords(100));
    }

    @Test
    void maxRecordsOutsideTheRangeIsAnInvalidParameterValue() {
        for (int outOfRange : new int[] {-1, 0, 19, 101}) {
            AwsException refused = assertThrows(AwsException.class, () -> RedshiftPaging.maxRecords(outOfRange));

            assertEquals("InvalidParameterValue", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
            assertEquals("MaxRecords must be between 20 and 100.", refused.getMessage());
        }
    }
}
