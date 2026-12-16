package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DocDbQueryHandlerTest {

    private DocDbQueryHandler handler;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAvailabilityZone()).thenReturn("us-east-1a");
        handler = new DocDbQueryHandler(mock(DocDbService.class), config);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeDBClusters", "DescribeDBInstances"})
    void unpagedListDescribesOmitMarker(String action) {
        Response response = handler.handle(action, new MultivaluedHashMap<>());

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        assertFalse(((String) response.getEntity()).contains("<Marker"), "A list with no next page must omit Marker");
    }
}
