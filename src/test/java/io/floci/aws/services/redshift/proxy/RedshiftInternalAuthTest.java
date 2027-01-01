package io.floci.aws.services.redshift.proxy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftInternalAuthTest {

    @Test
    void issuedTokenIsValidOnceAndSingleUse() {
        String token = RedshiftInternalAuth.issueDataApiToken();
        assertNotNull(token);
        assertTrue(token.startsWith("floci-redshift-data:"));

        // First consume must succeed
        assertTrue(RedshiftInternalAuth.consumeDataApiToken(token).isPresent());

        // Replay of the same token must fail
        assertFalse(RedshiftInternalAuth.consumeDataApiToken(token).isPresent());
    }

    @Test
    void theTokenCarriesTheAccessKeyOfTheIdentityTheStatementRunsAs() {
        String asIdentity = RedshiftInternalAuth.issueDataApiToken(
                new RedshiftInternalAuth.DataApiConnection("ASIA123"));
        String asDatabaseUser = RedshiftInternalAuth.issueDataApiToken();

        assertEquals("ASIA123", RedshiftInternalAuth.consumeDataApiToken(asIdentity).orElseThrow().callerAccessKeyId());
        assertNull(RedshiftInternalAuth.consumeDataApiToken(asDatabaseUser).orElseThrow().callerAccessKeyId());
    }

    @Test
    void unauthenticatedOrMalformedTokensAreRejected() {
        assertFalse(RedshiftInternalAuth.consumeDataApiToken(null).isPresent());
        assertFalse(RedshiftInternalAuth.consumeDataApiToken("").isPresent());
        assertFalse(RedshiftInternalAuth.consumeDataApiToken("floci-redshift-data").isPresent());
        assertFalse(RedshiftInternalAuth.consumeDataApiToken("floci-redshift-data:unknown-uuid").isPresent());
        assertFalse(RedshiftInternalAuth.consumeDataApiToken("other-app:token").isPresent());
    }
}
