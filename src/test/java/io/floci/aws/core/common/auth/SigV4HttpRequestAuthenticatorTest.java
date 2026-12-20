package io.floci.aws.core.common.auth;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SigV4HttpRequestAuthenticatorTest {

    @Test
    void aRegionSetIsCommaSeparatedPatternsWhereOnlyAStarIsAWildcard() {
        for (String covering : List.of("*", "**", "us-*", "*-west-2", "us-*-2", "u*-w*-2", "us-west-2*", "US-WEST-2",
                "us-east-1,us-west-2", "us-west-2, us-east-1", "eu-*,us-west-*")) {
            assertTrue(SigV4HttpRequestAuthenticator.regionSetCovers(covering, "us-west-2"), covering);
        }
        for (String other : Arrays.asList(null, "", "us-east-1", "us-east-*", "us-west-?", "us-west", "us-west-2a",
                "aws-global", "us-west-2;us-east-1", "us-east-1, us-west-2", "us-west-2,", ",us-west-2")) {
            assertFalse(SigV4HttpRequestAuthenticator.regionSetCovers(other, "us-west-2"), other);
        }
        String manyStars = "*".repeat(5000) + "Z";
        assertFalse(assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> SigV4HttpRequestAuthenticator.regionSetCovers(manyStars, "us-west-2")));
    }

    @Test
    void aPresignedSignaturesParametersLeaveTheQueryAndTheRestStaysAsSent() {
        assertEquals("pretty=true&q=a%20b", SigV4HttpRequestAuthenticator.withoutPresignedSignature(
                "X-Amz-Algorithm=AWS4-HMAC-SHA256&pretty=true&x-amz-signature=ab&X-Amz-Region-Set=us-*&q=a%20b"
                        + "&X%2DAmz%2DDate=20261206T000000Z"));
        assertNull(SigV4HttpRequestAuthenticator.withoutPresignedSignature(
                "X-Amz-Signature=ab&X-Amz-Security-Token=t"));
        assertNull(SigV4HttpRequestAuthenticator.withoutPresignedSignature(null));
    }
}
