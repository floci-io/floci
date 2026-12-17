package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.testutil.LogCapture;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** An unexpected failure of ValidateIamAuthToken is neither logged nor answered with the exception's message. */
class ElastiCacheValidateIamAuthTokenLogTest {

    private static final String SECRET = "SESSIONTOKENVALUE0123";

    @Test
    void anUnexpectedFailureCarriesNoMessageInTheLogOrTheResponse() {
        SigV4Validator validator = mock(SigV4Validator.class);
        when(validator.validate(anyString(), any(), any()))
                .thenThrow(new IllegalStateException("could not read token " + SECRET));
        RegionResolver regionResolver = mock(RegionResolver.class);
        ElastiCacheQueryHandler handler = new ElastiCacheQueryHandler(validator, mock(ElastiCacheService.class),
                mock(ElastiCacheMemcachedService.class), regionResolver, mock(ElastiCacheServerlessQueryHandler.class));
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("Token", "cache-cluster-01/?Action=connect&X-Amz-Security-Token=" + SECRET);
        Response[] answered = new Response[1];

        List<String> logged = LogCapture.captureFromThisThread(ElastiCacheQueryHandler.class,
                () -> answered[0] = handler.handle("ValidateIamAuthToken", params, "us-east-1")).stream()
                .map(LogCapture::formatted).toList();

        assertEquals(400, answered[0].getStatus());
        assertFalse(String.valueOf(answered[0].getEntity()).contains(SECRET), String.valueOf(answered[0].getEntity()));
        assertFalse(logged.isEmpty(), "the failure is logged");
        assertTrue(logged.stream().noneMatch(line -> line.contains(SECRET)), logged.toString());
    }
}
