package io.floci.aws.core.common.auth;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A query's parameters read as the canonical query string reads them, so a check of a value agrees with the
 * signature.
 */
class SigV4CanonicalizationTest {

    @Test
    void aQuerysParametersAreDecodedAsTheCanonicalQueryDecodesThem() {
        String query = "X-Amz-Security-Token=a+b%2Bc%2Fd%3D&X-Amz-Credential=AKID%2F20261220%2Feu-west-1%2Fexecute-api"
                + "%2Faws4_request&empty=&flag&name=first&name=second";

        assertEquals(Map.of("X-Amz-Security-Token", "a+b+c/d=",
                        "X-Amz-Credential", "AKID/20261220/eu-west-1/execute-api/aws4_request",
                        "empty", "", "flag", "", "name", "first"),
                SigV4Canonicalization.queryParameters(query));
        // The canonical query reads the literal plus as the plus it signs.
        assertTrue(SigV4Canonicalization.canonicalQueryString(query, false)
                .contains("X-Amz-Security-Token=a%2Bb%2Bc%2Fd%3D"));
    }

    @Test
    void aBlankQueryHasNoParameters() {
        assertEquals(Map.of(), SigV4Canonicalization.queryParameters(null));
        assertEquals(Map.of(), SigV4Canonicalization.queryParameters(" "));
    }
}
