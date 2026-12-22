package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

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
    void anEpochFinerThanAMillisecondIsReadAtMillisecondResolution() {
        assertEquals(Instant.parse("2026-10-21T11:59:59.500Z"),
                QueryTimestamps.parse("ValidationException", "createdAtAfter", "1792583999.5005"));
        assertEquals(Instant.parse("2026-10-21T11:59:59.999Z"),
                QueryTimestamps.parse("ValidationException", "createdBefore", "1792583999.999999999999"));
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

    @Test
    void anEpochWhoseDigitsWouldHaveToBeExpandedIsAnsweredFromTheirCount() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            AwsException wide = assertThrows(AwsException.class,
                    () -> QueryTimestamps.parse("ValidationException", "createdAfter", "1e100000000"));
            assertEquals(400, wide.getHttpStatus());
            assertEquals("createdAfter is outside the timestamp range.", wide.getMessage());
            assertEquals("createdAtBefore is outside the timestamp range.", assertThrows(AwsException.class,
                    () -> QueryTimestamps.parse("ValidationException", "createdAtBefore", "-1e100000000"))
                            .getMessage());
            assertEquals(Instant.EPOCH,
                    QueryTimestamps.parse("ValidationException", "createdAfter", "1e-100000000"));
        });
    }
}
