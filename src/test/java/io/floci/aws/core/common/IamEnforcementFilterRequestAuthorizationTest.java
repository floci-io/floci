package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The credential a handler authorizes a second resource with is the one {@link IamEnforcementFilter} evaluated: the
 * {@code Authorization} header, else the presigned {@code X-Amz-Credential}, a blank header being no credential as the
 * filter reads it, so a request carrying one cannot pass a handler's check as unsigned.
 */
class IamEnforcementFilterRequestAuthorizationTest {

    private static final String CREDENTIAL = "query/20261130/us-east-1/lambda/aws4_request";

    @Test
    void aHeaderIsTheCredential() {
        String header = "AWS4-HMAC-SHA256 Credential=header/20261130/us-east-1/lambda/aws4_request";
        assertEquals(header, IamEnforcementFilter.requestAuthorization(header, presigned()));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void anAbsentOrBlankHeaderFallsBackToThePresignedCredential(String header) {
        assertEquals("AWS4-HMAC-SHA256 Credential=" + CREDENTIAL,
                IamEnforcementFilter.requestAuthorization(header, presigned()));
    }

    @Test
    void neitherIsNoCredential() {
        assertNull(IamEnforcementFilter.requestAuthorization(" ", new MultivaluedHashMap<>()));
    }

    private static MultivaluedMap<String, String> presigned() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.putSingle("X-Amz-Credential", CREDENTIAL);
        return query;
    }
}
