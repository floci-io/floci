package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.CloudMapRequests.call;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class CloudMapDiscoverInputIntegrationTest {
    private static final String NAMESPACE_NAME = "cm-discover-input-ns";
    private static final String SERVICE_NAME = "cm-discover-input-svc";

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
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
        call("DiscoverInstances", requestPrefix() + "\"QueryParameters\":{\"AWS_INSTANCE_IPV4\":\"192.0.2.1\"}}")
                .then().statusCode(400).body("__type", equalTo("InvalidInput"))
                .body("message", equalTo("Request QueryParameters contains invalid attribute: [AWS_INSTANCE_IPV4]. "
                        + "[aws_] prefix is reserved for AWS attributes."));
    }

    @Test
    void discoverInstancesRejectsReservedOptionalParameterKey() {
        call("DiscoverInstances", requestPrefix() + "\"OptionalParameters\":{\"AWS_CUSTOM\":\"x\"}}")
                .then().statusCode(400).body("__type", equalTo("InvalidInput"))
                .body("message", equalTo("Request OptionalParameters contains invalid attribute: [AWS_CUSTOM]. "
                        + "[aws_] prefix is reserved for AWS attributes."));
    }

    @Test
    void discoverInstancesRejectsLowercaseReservedKey() {
        call("DiscoverInstances", requestPrefix() + "\"QueryParameters\":{\"aws_foo\":\"x\"}}")
                .then().statusCode(400).body("__type", equalTo("InvalidInput"))
                .body("message", equalTo("Request QueryParameters contains invalid attribute: [aws_foo]. "
                        + "[aws_] prefix is reserved for AWS attributes."));
    }

    private String requestPrefix() {
        return "{\"NamespaceName\":\"" + NAMESPACE_NAME + "\",\"ServiceName\":\"" + SERVICE_NAME + "\",";
    }
}
