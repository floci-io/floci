package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueryTimestampsTest {

    @Test
    void anIsoTimestampKeepsItsOffsetAndAnEpochOneItsFraction() {
        assertEquals(Instant.parse("2026-10-21T12:00:00Z"),
                QueryTimestamps.parse("ValidationException", "createdAtAfter", "2026-10-21T12:00:00Z"));
        assertEquals(Instant.parse("2026-10-21T12:00:00Z"),
                QueryTimestamps.parse("ValidationException", "createdAtAfter", "2026-10-21T13:00:00+01:00"));
        assertEquals(Instant.parse("2026-10-21T11:59:59.500Z"),
                QueryTimestamps.parse("ValidationException", "createdAtAfter", "1792583999.5"));
    }

    @Test
    void anAbsentOrBlankMemberLeavesTheBoundOpen() {
        assertNull(QueryTimestamps.parse("ValidationException", "createdAtAfter", null));
        assertNull(QueryTimestamps.parse("ValidationException", "createdAtAfter", ""));
        assertNull(QueryTimestamps.parse("ValidationException", "createdAtAfter", "  "));
    }

    @Test
    void theCallingOperationNamesTheErrorAndTheMemberItRejected() {
        AwsException invalid = assertThrows(AwsException.class,
                () -> QueryTimestamps.parse("InvalidParameterValueException", "completeAfter", "yesterday"));
        assertEquals("InvalidParameterValueException", invalid.getErrorCode());
        assertEquals(400, invalid.getHttpStatus());
        assertEquals("completeAfter must be a timestamp.", invalid.getMessage());
    }

    @Test
    void anEpochTooWideForAnInstantIsRefusedRatherThanThrownAsAServerError() {
        AwsException overflow = assertThrows(AwsException.class,
                () -> QueryTimestamps.parse("InvalidParameterValueException", "createdAfter",
                        String.valueOf(Long.MAX_VALUE)));
        assertEquals(400, overflow.getHttpStatus());
        assertEquals("createdAfter is outside the timestamp range.", overflow.getMessage());
        assertEquals(400, assertThrows(AwsException.class,
                () -> QueryTimestamps.parse("ValidationException", "createdAtBefore", "1e300")).getHttpStatus());
    }
}
