package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.lifecycle.InfoContributor;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DynamoDbInfoContributorTest {

    // Catches: /_floci/info losing dynamodb_backend, or reporting it outside the identity keys it sits with.
    @Test
    void reportsTheSelectedBackendWithTheIdentityKeys() {
        DynamoDbBackendSelector selector = mock(DynamoDbBackendSelector.class);
        when(selector.selected()).thenReturn("local");
        DynamoDbInfoContributor contributor = new DynamoDbInfoContributor(selector);
        Map<String, Object> body = new LinkedHashMap<>();

        contributor.contribute(body);

        assertEquals(Map.of("dynamodb_backend", "local"), body);
        assertEquals(InfoContributor.Section.IDENTITY, contributor.section());
    }
}
