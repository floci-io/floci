package io.floci.aws.services.apigateway;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiGatewayResourceWriteServiceTest {

    /**
     * The resource writers share the service monitor with the method writers, so a DeleteResource
     * cannot race a PutMethod that stores the deleted resource back, and two CreateResource or
     * UpdateResource calls cannot both pass the sibling path check.
     */
    @Test
    void everyResourceWriterTakesTheServiceMonitor() throws NoSuchMethodException {
        for (Method writer : List.of(
                ApiGatewayService.class.getMethod("createResource",
                        String.class, String.class, String.class, Map.class),
                ApiGatewayService.class.getMethod("updateResource",
                        String.class, String.class, String.class, List.class),
                ApiGatewayService.class.getMethod("deleteResource",
                        String.class, String.class, String.class))) {
            assertTrue(Modifier.isSynchronized(writer.getModifiers()), writer.getName());
        }
    }
}
