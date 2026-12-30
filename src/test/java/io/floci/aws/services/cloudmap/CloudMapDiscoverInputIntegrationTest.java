package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.floci.aws.testing.CloudMapRequests.call;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class CloudMapDiscoverInputIntegrationTest {
    private static final String SERVICE_NAME = "cm-discover-input-svc";
    private String namespaceName;
    private String namespaceId;
    private String serviceId;
    private String operationId;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        namespaceName = "cm-discover-input-" + UUID.randomUUID().toString().substring(0, 8);
        operationId = call("CreateHttpNamespace", "{\"Name\":\"" + namespaceName + "\"}")
                .then().statusCode(200).extract().path("OperationId");
        namespaceId = call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200).extract().path("Operation.Targets.NAMESPACE");
        serviceId = call("CreateService", "{\"Name\":\"" + SERVICE_NAME
                + "\",\"NamespaceId\":\"" + namespaceId + "\"}")
                .then().statusCode(200).extract().path("Service.Id");
    }

    @AfterEach
    void cleanUp() {
        try {
            if (serviceId != null) {
                call("DeleteService", "{\"Id\":\"" + serviceId + "\"}").then().statusCode(200);
            }
        } finally {
            if (namespaceId == null && operationId != null) {
                namespaceId = call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                        .then().statusCode(200).extract().path("Operation.Targets.NAMESPACE");
            }
            if (namespaceId != null) {
                call("DeleteNamespace", "{\"Id\":\"" + namespaceId + "\"}").then().statusCode(200);
            }
        }
    }

    @Test
    void discoverInstancesRejectsOptionalParametersArray() {
        call("DiscoverInstances", requestPrefix() + "\"OptionalParameters\":[]}")
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void discoverInstancesRejectsNumericQueryParameterValue() {
        call("DiscoverInstances", requestPrefix() + "\"QueryParameters\":{\"az\":1}}")
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void discoverInstancesRejectsQueryParametersArray() {
        call("DiscoverInstances", requestPrefix() + "\"QueryParameters\":[]}")
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void discoverInstancesRejectsNumericOptionalParameterValue() {
        call("DiscoverInstances", requestPrefix() + "\"OptionalParameters\":{\"az\":1}}")
                .then().statusCode(400).body("__type", equalTo("SerializationException"));
    }

    @Test
    void discoverInstancesRejectsReservedQueryParameterKey() {
        call("DiscoverInstances", requestPrefix() + "\"QueryParameters\":{\"AWS_INSTANCE_PORT\":\"80\"}}")
                .then().statusCode(400).body("__type", equalTo("InvalidInput"));
    }

    @Test
    void discoverInstancesRejectsReservedOptionalParameterKey() {
        call("DiscoverInstances", requestPrefix() + "\"OptionalParameters\":{\"AWS_CUSTOM\":\"x\"}}")
                .then().statusCode(400).body("__type", equalTo("InvalidInput"));
    }

    private String requestPrefix() {
        return "{\"NamespaceName\":\"" + namespaceName + "\",\"ServiceName\":\"" + SERVICE_NAME + "\",";
    }
}
