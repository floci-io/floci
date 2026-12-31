package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CloudMapRequests.call;
import static io.floci.aws.testing.CloudMapRequests.callIn;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * End-to-end Phase 1 flow for Cloud Map over the AWS JSON 1.1 wire protocol:
 * create namespace → poll operation → create service → register instance →
 * discover → deregister → delete. Mirrors the RestAssured convention used by the
 * other JSON 1.1 service tests (EventBridge).
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CloudMapIntegrationTest {

    private static String namespaceId;
    private static String serviceId;
    private static final String INSTANCE_ID = "i-cloudmap-1";

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createHttpNamespace() {
        String operationId = call("CreateHttpNamespace",
                "{\"Name\":\"floci-cm-ns\",\"Description\":\"test\"}")
                .then().statusCode(200)
                .body("OperationId", notNullValue())
                .extract().jsonPath().getString("OperationId");

        // Async op should be retrievable and SUCCESS (default 0s completion delay).
        call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200)
                .body("Operation.Status", equalTo("SUCCESS"))
                .body("Operation.Type", equalTo("CREATE_NAMESPACE"));
    }

    @Test
    @Order(2)
    void listNamespacesFindsIt() {
        namespaceId = call("ListNamespaces", "{}")
                .then().statusCode(200)
                .body("Namespaces.find { it.Name == 'floci-cm-ns' }.Id", startsWith("ns-"))
                .extract().jsonPath().getString("Namespaces.find { it.Name == 'floci-cm-ns' }.Id");
    }

    @Test
    @Order(3)
    void createService() {
        call("CreateService", "{\"Name\":\"invalid-ttl\",\"NamespaceId\":\"" + namespaceId
                + "\",\"DnsConfig\":{\"DnsRecords\":[{\"Type\":\"A\",\"TTL\":2147483648}]}}")
                .then().statusCode(400);

        serviceId = call("CreateService",
                "{\"Name\":\"floci-cm-svc\",\"NamespaceId\":\"" + namespaceId + "\"}")
                .then().statusCode(200)
                .body("Service.Id", startsWith("srv-"))
                .body("Service.Name", equalTo("floci-cm-svc"))
                .body("Service.NamespaceId", equalTo(namespaceId))
                .extract().jsonPath().getString("Service.Id");
    }

    @Test
    @Order(4)
    void registerInstance() {
        String operationId = call("RegisterInstance",
                "{\"ServiceId\":\"" + serviceId + "\",\"InstanceId\":\"" + INSTANCE_ID
                        + "\",\"Attributes\":{\"AWS_INSTANCE_IPV4\":\"10.0.0.1\",\"AWS_INSTANCE_PORT\":\"8080\"}}")
                .then().statusCode(200)
                .body("OperationId", notNullValue())
                .extract().jsonPath().getString("OperationId");

        call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200)
                .body("Operation.Status", equalTo("SUCCESS"))
                .body("Operation.Type", equalTo("REGISTER_INSTANCE"));
    }

    @Test
    @Order(5)
    void listInstances() {
        call("ListInstances", "{\"ServiceId\":\"" + serviceId + "\"}")
                .then().statusCode(200)
                .body("Instances", hasSize(1))
                .body("Instances[0].Id", equalTo(INSTANCE_ID))
                .body("Instances[0].Attributes.AWS_INSTANCE_IPV4", equalTo("10.0.0.1"));
    }

    @Test
    @Order(6)
    void discoverInstancesHealthy() {
        call("DiscoverInstances",
                "{\"NamespaceName\":\"floci-cm-ns\",\"ServiceName\":\"floci-cm-svc\",\"HealthStatus\":\"HEALTHY\"}")
                .then().statusCode(200)
                .body("Instances", hasSize(1))
                .body("Instances[0].InstanceId", equalTo(INSTANCE_ID))
                .body("Instances[0].HealthStatus", equalTo("HEALTHY"))
                .body("InstancesRevision", notNullValue());
    }

    @Test
    @Order(7)
    void discoverInstancesRevisionMatches() {
        long discovered = call("DiscoverInstances",
                "{\"NamespaceName\":\"floci-cm-ns\",\"ServiceName\":\"floci-cm-svc\",\"HealthStatus\":\"HEALTHY_OR_ELSE_ALL\"}")
                .then().statusCode(200).extract().jsonPath().getLong("InstancesRevision");

        call("DiscoverInstancesRevision",
                "{\"NamespaceName\":\"floci-cm-ns\",\"ServiceName\":\"floci-cm-svc\"}")
                .then().statusCode(200)
                .body("InstancesRevision", equalTo((int) discovered));
    }

    @Test
    @Order(8)
    void listOperationsFilteredByNamespace() {
        // AWS pages before it filters, so a match can sit behind an empty page when other tests made operations.
        String filters = "\"Filters\":[{\"Name\":\"NAMESPACE_ID\",\"Condition\":\"EQ\",\"Values\":[\"" + namespaceId + "\"]}]";
        List<String> statuses = new ArrayList<>();
        String nextToken = null;
        do {
            String token = nextToken == null ? "" : ",\"NextToken\":\"" + nextToken + "\"";
            JsonPath page = call("ListOperations", "{" + filters + token + "}")
                    .then().statusCode(200).extract().jsonPath();
            statuses.addAll(page.getList("Operations.Status", String.class));
            nextToken = page.getString("NextToken");
        } while (nextToken != null);

        assertThat(statuses, hasItem("SUCCESS"));
    }

    @Test
    @Order(9)
    void deleteServiceWhileInstancesRegisteredFails() {
        call("DeleteService", "{\"Id\":\"" + serviceId + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("ResourceInUse"));
    }

    @Test
    @Order(10)
    void deleteNamespaceWithServiceFails() {
        call("DeleteNamespace", "{\"Id\":\"" + namespaceId + "\"}")
                .then().statusCode(400)
                .body("__type", equalTo("ResourceInUse"));
    }

    @Test
    @Order(11)
    void teardown() {
        call("DeregisterInstance",
                "{\"ServiceId\":\"" + serviceId + "\",\"InstanceId\":\"" + INSTANCE_ID + "\"}")
                .then().statusCode(200).body("OperationId", notNullValue());

        call("DeleteService", "{\"Id\":\"" + serviceId + "\"}").then().statusCode(200);
        call("DeleteNamespace", "{\"Id\":\"" + namespaceId + "\"}")
                .then().statusCode(200).body("OperationId", notNullValue());
    }

    @Test
    @Order(12)
    void getMissingNamespaceReturnsNotFound() {
        call("GetNamespace", "{\"Id\":\"ns-doesnotexist00000\"}")
                .then().statusCode(404)
                .body("__type", equalTo("NamespaceNotFound"));
    }

    @Test
    @Order(13)
    void healthCheckCustomConfigAlwaysReadsBackFailureThresholdOne() {
        String operationId = call("CreateHttpNamespace", "{\"Name\":\"floci-cm-custom-health\"}")
                .then().statusCode(200)
                .extract().jsonPath().getString("OperationId");
        String customNamespaceId = call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200)
                .extract().jsonPath().getString("Operation.Targets.NAMESPACE");
        String emptyId = createCustomHealthService("empty", customNamespaceId, "{}");
        String thresholdId = createCustomHealthService("threshold", customNamespaceId, "{\"FailureThreshold\":3}");

        for (String id : List.of(emptyId, thresholdId)) {
            call("GetService", "{\"Id\":\"" + id + "\"}")
                    .then().statusCode(200)
                    .body("Service.HealthCheckCustomConfig.FailureThreshold", equalTo(1));
            call("DeleteService", "{\"Id\":\"" + id + "\"}").then().statusCode(200);
        }
        call("DeleteNamespace", "{\"Id\":\"" + customNamespaceId + "\"}").then().statusCode(200);
    }

    @Test
    void discoverInstancesPrefersTheInstancesMatchingOptionalParameters() {
        String nsId = createNamespace("CreateHttpNamespace", "{\"Name\":\"cm-optional-ns\"}");
        String svcId = call("CreateService", "{\"Name\":\"cm-optional-svc\",\"NamespaceId\":\"" + nsId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("Service.Id");
        Map<String, String> instances = Map.of(
                "blue-a", "{\"color\":\"blue\",\"az\":\"a\"}",
                "blue-b", "{\"color\":\"blue\",\"az\":\"b\"}",
                "green-c", "{\"color\":\"green\",\"az\":\"c\"}");
        instances.forEach((id, attributes) -> call("RegisterInstance", "{\"ServiceId\":\"" + svcId
                + "\",\"InstanceId\":\"" + id + "\",\"Attributes\":" + attributes + "}").then().statusCode(200));

        try {
            discoverOptional("{}", "{\"az\":\"a\"}").then().statusCode(200)
                    .body("Instances.InstanceId", containsInAnyOrder("blue-a"));
            discoverOptional("{\"color\":\"blue\"}", "{\"az\":\"b\"}").then().statusCode(200)
                    .body("Instances.InstanceId", containsInAnyOrder("blue-b"));
            discoverOptional("{\"color\":\"blue\"}", "{\"az\":\"c\"}").then().statusCode(200)
                    .body("Instances.InstanceId", containsInAnyOrder("blue-a", "blue-b"));
            discoverOptional("{\"color\":\"red\"}", "{\"az\":\"a\"}").then().statusCode(200)
                    .body("Instances", empty());
        } finally {
            instances.keySet().forEach(id -> call("DeregisterInstance",
                    "{\"ServiceId\":\"" + svcId + "\",\"InstanceId\":\"" + id + "\"}").then().statusCode(200));
            call("DeleteService", "{\"Id\":\"" + svcId + "\"}").then().statusCode(200);
            call("DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
        }
    }

    @Test
    void privateDnsNamespaceBacksARealPrivateHostedZone() {
        String nsId = createNamespace("CreatePrivateDnsNamespace",
                "{\"Name\":\"cm-private.example.com\",\"Vpc\":\"vpc-cm123456\"}");
        String zoneId = hostedZoneId(nsId);

        given().get("/2013-04-01/hostedzone/" + zoneId).then().statusCode(200)
                .body("GetHostedZoneResponse.HostedZone.Name", equalTo("cm-private.example.com."))
                .body("GetHostedZoneResponse.HostedZone.Config.PrivateZone", equalTo("true"))
                .body("GetHostedZoneResponse.VPCs.VPC.VPCId", equalTo("vpc-cm123456"));

        call("DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
        given().get("/2013-04-01/hostedzone/" + zoneId).then().statusCode(404)
                .body("ErrorResponse.Error.Code", equalTo("NoSuchHostedZone"));
    }

    @Test
    void publicDnsNamespaceBacksARealPublicHostedZone() {
        String nsId = createNamespace("CreatePublicDnsNamespace", "{\"Name\":\"cm-public.example.com\"}");
        String zoneId = hostedZoneId(nsId);

        given().get("/2013-04-01/hostedzone/" + zoneId).then().statusCode(200)
                .body("GetHostedZoneResponse.HostedZone.Name", equalTo("cm-public.example.com."))
                .body("GetHostedZoneResponse.HostedZone.Config.PrivateZone", equalTo("false"));

        call("DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
        given().get("/2013-04-01/hostedzone/" + zoneId).then().statusCode(404);
    }

    @Test
    void deleteNamespaceWithServicesKeepsNamespaceAndZone() {
        String nsId = createNamespace("CreatePrivateDnsNamespace",
                "{\"Name\":\"cm-inuse.example.com\",\"Vpc\":\"vpc-cm123456\"}");
        String zoneId = hostedZoneId(nsId);
        call("CreateService", "{\"Name\":\"s\",\"NamespaceId\":\"" + nsId + "\"}").then().statusCode(200);

        call("DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(400)
                .body("__type", equalTo("ResourceInUse"));

        call("GetNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
        given().get("/2013-04-01/hostedzone/" + zoneId).then().statusCode(200);
    }

    @Test
    void deleteNamespaceToleratesAZoneThatIsAlreadyGone() {
        String nsId = createNamespace("CreatePublicDnsNamespace", "{\"Name\":\"cm-nozone.example.com\"}");
        given().delete("/2013-04-01/hostedzone/" + hostedZoneId(nsId)).then().statusCode(200);

        call("DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
        call("GetNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(404)
                .body("__type", equalTo("NamespaceNotFound"));
    }

    @Test
    void deleteNamespaceWithUserRecordsInTheZoneKeepsTheNamespace() {
        String nsId = createNamespace("CreatePublicDnsNamespace", "{\"Name\":\"cm-records.example.com\"}");
        String zoneId = hostedZoneId(nsId);
        given().contentType("application/xml").body("""
                <ChangeResourceRecordSetsRequest xmlns="https://route53.amazonaws.com/doc/2013-04-01/">
                  <ChangeBatch><Changes><Change><Action>CREATE</Action><ResourceRecordSet>
                    <Name>www.cm-records.example.com</Name><Type>A</Type><TTL>60</TTL>
                    <ResourceRecords><ResourceRecord><Value>10.0.0.1</Value></ResourceRecord></ResourceRecords>
                  </ResourceRecordSet></Change></Changes></ChangeBatch>
                </ChangeResourceRecordSetsRequest>""")
                .post("/2013-04-01/hostedzone/" + zoneId + "/rrset").then().statusCode(200);

        call("DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(400)
                .body("__type", equalTo("HostedZoneNotEmpty"));
        call("GetNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
    }

    @Test
    void byIdOperationsAnswerOnlyInTheRegionOfTheResource() {
        String operationId = call("CreateHttpNamespace", "{\"Name\":\"cm-region-ns\"}")
                .then().statusCode(200).extract().jsonPath().getString("OperationId");
        String nsId = call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("Operation.Targets.NAMESPACE");
        String svcId = call("CreateService", "{\"Name\":\"cm-region-svc\",\"NamespaceId\":\"" + nsId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("Service.Id");

        callIn("eu-west-1", "GetNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(404)
                .body("__type", equalTo("NamespaceNotFound"));
        callIn("eu-west-1", "GetService", "{\"Id\":\"" + svcId + "\"}").then().statusCode(404)
                .body("__type", equalTo("ServiceNotFound"));
        callIn("eu-west-1", "GetOperation", "{\"OperationId\":\"" + operationId + "\"}").then().statusCode(404)
                .body("__type", equalTo("OperationNotFound"));
        callIn("eu-west-1", "DeleteService", "{\"Id\":\"" + svcId + "\"}").then().statusCode(404)
                .body("__type", equalTo("ServiceNotFound"));

        callIn("us-east-1", "GetNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200)
                .body("Namespace.Id", equalTo(nsId));
        callIn("us-east-1", "GetService", "{\"Id\":\"" + svcId + "\"}").then().statusCode(200)
                .body("Service.Id", equalTo(svcId));
        callIn("us-east-1", "GetOperation", "{\"OperationId\":\"" + operationId + "\"}").then().statusCode(200)
                .body("Operation.Id", equalTo(operationId));

        callIn("us-east-1", "DeleteService", "{\"Id\":\"" + svcId + "\"}").then().statusCode(200);
        callIn("us-east-1", "DeleteNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200);
    }

    private static Response discoverOptional(String queryParameters, String optionalParameters) {
        return call("DiscoverInstances", "{\"NamespaceName\":\"cm-optional-ns\",\"ServiceName\":\"cm-optional-svc\","
                + "\"QueryParameters\":" + queryParameters + ",\"OptionalParameters\":" + optionalParameters + "}");
    }

    private static String createNamespace(String action, String body) {
        String operationId = call(action, body).then().statusCode(200)
                .extract().jsonPath().getString("OperationId");
        return call("GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("Operation.Targets.NAMESPACE");
    }

    @SuppressWarnings("unchecked")
    private static String hostedZoneId(String nsId) {
        Map<String, Object> ns = call("GetNamespace", "{\"Id\":\"" + nsId + "\"}").then().statusCode(200)
                .extract().jsonPath().getMap("Namespace");
        Map<String, Object> props = (Map<String, Object>) ns.get("Properties");
        return (String) ((Map<String, Object>) props.get("DnsProperties")).get("HostedZoneId");
    }

    private static String createCustomHealthService(String name, String nsId, String healthCheckCustomConfig) {
        return call("CreateService", "{\"Name\":\"" + name + "\",\"NamespaceId\":\"" + nsId
                + "\",\"HealthCheckCustomConfig\":" + healthCheckCustomConfig + "}")
                .then().statusCode(200)
                .extract().jsonPath().getString("Service.Id");
    }
    @Test
    void instanceAndTagOperationsRejectForeignRegionsAndKeepTheOwnerState() {
        String region = "eu-west-1";
        String foreignRegion = "us-east-1";
        String name = "regional-" + UUID.randomUUID();
        String operationId = callIn(region, "CreateHttpNamespace", "{\"Name\":\"" + name + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("OperationId");
        String namespaceId = callIn(region, "GetOperation", "{\"OperationId\":\"" + operationId + "\"}")
                .then().statusCode(200).extract().jsonPath().getString("Operation.Targets.NAMESPACE");
        Response created = callIn(region, "CreateService", "{\"Name\":\"api\",\"NamespaceId\":\"" + namespaceId
                + "\",\"HealthCheckCustomConfig\":{\"FailureThreshold\":1}}");
        created.then().statusCode(200);
        String serviceId = created.jsonPath().getString("Service.Id");
        String serviceArn = created.jsonPath().getString("Service.Arn");
        String instance = "{\"ServiceId\":\"" + serviceId + "\",\"InstanceId\":\"owned\"}";
        String registration = "{\"ServiceId\":\"" + serviceId + "\",\"InstanceId\":\"owned\","
                + "\"Attributes\":{\"AWS_INSTANCE_IPV4\":\"10.0.0.7\"}}";
        callIn(region, "RegisterInstance", registration).then().statusCode(200);
        try {
            for (String action : List.of("GetInstance", "DeregisterInstance")) {
                callIn(foreignRegion, action, instance).then().statusCode(404)
                        .body("__type", equalTo("ServiceNotFound"));
            }
            callIn(foreignRegion, "RegisterInstance", registration).then().statusCode(404)
                    .body("__type", equalTo("ServiceNotFound"));
            callIn(foreignRegion, "ListInstances", "{\"ServiceId\":\"" + serviceId + "\"}")
                    .then().statusCode(404).body("__type", equalTo("ServiceNotFound"));
            callIn(region, "GetInstance", instance).then().statusCode(200)
                    .body("Instance.Attributes.AWS_INSTANCE_IPV4", equalTo("10.0.0.7"));
            callIn(region, "ListInstances", "{\"ServiceId\":\"" + serviceId + "\"}")
                    .then().statusCode(200).body("Instances", hasSize(1));
            String tagRequest = "{\"ResourceARN\":\"" + serviceArn
                    + "\",\"Tags\":[{\"Key\":\"owner\",\"Value\":\"original\"}]}";
            callIn(region, "TagResource", tagRequest).then().statusCode(200);
            callIn(foreignRegion, "TagResource", tagRequest).then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
            callIn(foreignRegion, "UntagResource", "{\"ResourceARN\":\"" + serviceArn
                    + "\",\"TagKeys\":[\"owner\"]}").then().statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
            callIn(foreignRegion, "ListTagsForResource", "{\"ResourceARN\":\"" + serviceArn + "\"}")
                    .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
            callIn(region, "ListTagsForResource", "{\"ResourceARN\":\"" + serviceArn + "\"}")
                    .then().statusCode(200).body("Tags", hasSize(1)).body("Tags[0].Value", equalTo("original"));
        } finally {
            callIn(region, "DeregisterInstance", instance).then().statusCode(200);
            callIn(region, "DeleteService", "{\"Id\":\"" + serviceId + "\"}").then().statusCode(200);
            callIn(region, "DeleteNamespace", "{\"Id\":\"" + namespaceId + "\"}").then().statusCode(200);
        }
    }

}
