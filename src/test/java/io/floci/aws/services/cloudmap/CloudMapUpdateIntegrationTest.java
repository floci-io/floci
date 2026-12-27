package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.CloudMapRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudMapUpdateIntegrationTest {

    private static final String A_AND_AAAA =
            "{'RoutingPolicy':'MULTIVALUE','DnsRecords':[{'Type':'A','TTL':60},{'Type':'AAAA','TTL':60}]}";

    private static final List<String> NAMESPACES = new ArrayList<>();
    private static final List<String> SERVICES = new ArrayList<>();

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteWhatTheTestCreated() {
        for (String id : SERVICES) {
            List<String> instances = call("ListInstances", "{'ServiceId':'" + id + "'}").path("Instances.Id");
            if (instances != null) {
                instances.forEach(instance -> call("DeregisterInstance",
                        "{'ServiceId':'" + id + "','InstanceId':'" + instance + "'}"));
            }
            call("DeleteService", "{'Id':'" + id + "'}");
        }
        NAMESPACES.forEach(id -> call("DeleteNamespace", "{'Id':'" + id + "'}"));
        SERVICES.clear();
        NAMESPACES.clear();
    }

    @Test
    void anHttpNamespaceTakesANewDescription() {
        String id = httpNamespace();

        operation(call("UpdateHttpNamespace", "{'Id':'" + id + "','Namespace':{'Description':'new'}}"))
                .body("Operation.Type", equalTo("UPDATE_NAMESPACE"))
                .body("Operation.Status", equalTo("SUCCESS"))
                .body("Operation.Targets.NAMESPACE", equalTo(id));

        namespace(id).body("Namespace.Description", equalTo("new"));
        rejected(call("UpdateHttpNamespace", "{'Id':'" + id + "','Namespace':{}}"), 400, "InvalidInput");
        rejected(call("UpdateHttpNamespace", "{'Id':'ns-missing','Namespace':{'Description':'x'}}"), 404,
                "NamespaceNotFound");
    }

    @Test
    void aDnsNamespaceUpdateChangesTheSoaOfItsHostedZone() {
        String id = privateNamespace();
        String zoneId = (String) dnsProperties(id).get("HostedZoneId");
        assertEquals(Map.of("TTL", 15), dnsProperties(id).get("SOA"));

        call("UpdatePrivateDnsNamespace", "{'Id':'" + id
                + "','Namespace':{'Properties':{'DnsProperties':{'SOA':{'TTL':77}}}}}").then().statusCode(200);

        namespace(id).body("Namespace.Description", equalTo("first"));
        assertEquals(Map.of("TTL", 77), dnsProperties(id).get("SOA"));
        given().get("/2013-04-01/hostedzone/" + zoneId + "/rrset").then().statusCode(200)
                .body(containsString("<TTL>77</TTL>"))
                .body("ListResourceRecordSetsResponse.ResourceRecordSets.ResourceRecordSet.size()", equalTo(2));

        call("UpdatePrivateDnsNamespace", "{'Id':'" + id + "','Namespace':{'Description':'second'}}")
                .then().statusCode(200);
        namespace(id).body("Namespace.Description", equalTo("second"));
        assertEquals(Map.of("TTL", 77), dnsProperties(id).get("SOA"));
    }

    @Test
    void aNamespaceUpdateTakesOnlyANamespaceOfItsType() {
        String update = "{'Id':'" + privateNamespace() + "','Namespace':{'Description':'x'}}";

        rejected(call("UpdatePublicDnsNamespace", update), 400, "InvalidInput");
        rejected(call("UpdateHttpNamespace", update), 400, "InvalidInput");
    }

    @Test
    void updateServiceChangesTtlsAndDeletesWhatTheRequestLeavesOut() {
        String id = service(privateNamespace(), "'Description':'old','DnsConfig':" + A_AND_AAAA
                + ",'HealthCheckConfig':{'Type':'HTTP','FailureThreshold':1}");

        operation(call("UpdateService", "{'Id':'" + id + "','Service':{'Description':'new',"
                + "'DnsConfig':{'DnsRecords':[{'Type':'AAAA','TTL':20,'Extra':1},{'Type':'A','TTL':10}]},"
                + "'HealthCheckConfig':{'Type':'HTTP','FailureThreshold':4,'Extra':1}}}"))
                .body("Operation.Type", equalTo("UPDATE_SERVICE"))
                .body("Operation.Targets.SERVICE", equalTo(id));
        getService(id).body("Service.Description", equalTo("new"))
                .body("Service.DnsConfig.RoutingPolicy", equalTo("MULTIVALUE"))
                .body("Service.DnsConfig.DnsRecords.find { it.Type == 'A' }.TTL", equalTo(10))
                .body("Service.DnsConfig.DnsRecords.find { it.Type == 'AAAA' }.TTL", equalTo(20))
                .body("Service.HealthCheckConfig.FailureThreshold", equalTo(4))
                .body(not(containsString("Extra")));

        call("UpdateService", "{'Id':'" + id + "','Service':{'DnsConfig':{'DnsRecords':[{'Type':'A','TTL':5}]}}}")
                .then().statusCode(200);
        getService(id).body("Service.Description", nullValue())
                .body("Service.HealthCheckConfig", nullValue())
                .body("Service.DnsConfig.DnsRecords", hasSize(1))
                .body("Service.DnsConfig.DnsRecords[0].TTL", equalTo(5));

        call("UpdateService", "{'Id':'" + id + "','Service':{}}").then().statusCode(200);
        getService(id).body("Service.DnsConfig.DnsRecords", hasSize(0));
    }

    @Test
    void updateServiceRejectsWhatCannotChangeAndKeepsTheService() {
        String id = service(privateNamespace(), "'Description':'kept','DnsConfig':" + A_AND_AAAA
                + ",'HealthCheckConfig':{'Type':'HTTP'}");
        String prefix = "{'Id':'" + id + "','Service':{'Description':'changed',";

        rejected(call("UpdateService", prefix + "'DnsConfig':{'DnsRecords':[{'Type':'SRV','TTL':5}]}}}"), 400,
                "InvalidInput");
        rejected(call("UpdateService", prefix + "'DnsConfig':{'DnsRecords':[{'Type':'A','TTL':5},"
                + "{'Type':'A','TTL':6}]}}}"), 400, "InvalidInput");
        rejected(call("UpdateService", prefix + "'DnsConfig':{'DnsRecords':[{'Type':'A','TTL':-1}]}}}"), 400,
                "InvalidInput");
        rejected(call("UpdateService", prefix + "'DnsConfig':{'DnsRecords':[{'Type':'A','TTL':5}]},"
                + "'HealthCheckConfig':{'Type':'TCP'}}}"), 400, "InvalidInput");
        getService(id).body("Service.Description", equalTo("kept"))
                .body("Service.DnsConfig.DnsRecords.TTL", equalTo(List.of(60, 60)));

        String custom = service(privateNamespace(), "'HealthCheckCustomConfig':{}");
        rejected(call("UpdateService", "{'Id':'" + custom + "','Service':{'HealthCheckConfig':{'Type':'TCP'}}}"), 400,
                "InvalidInput");
        String http = service(httpNamespace(), "'Description':'http'");
        rejected(call("UpdateService", "{'Id':'" + http + "','Service':{'Description':'x'}}"), 400, "InvalidInput");
        rejected(call("UpdateService", "{'Id':'srv-missing','Service':{}}"), 404, "ServiceNotFound");
    }

    @Test
    void serviceAttributesAreMergedListedAndDeleted() {
        String id = service(httpNamespace(), "'Description':'attributes'");
        String arn = getService(id).extract().path("Service.Arn");
        attributes(id).body("ServiceAttributes.ServiceArn", equalTo(arn))
                .body("ServiceAttributes.ResourceOwner", equalTo(arn.split(":")[4]))
                .body("ServiceAttributes.Attributes", anEmptyMap());

        call("UpdateServiceAttributes", "{'ServiceId':'" + id + "','Attributes':{'port':'80','weight':'1'}}")
                .then().statusCode(200);
        call("UpdateServiceAttributes", "{'ServiceId':'" + arn + "','Attributes':{'weight':'2'}}")
                .then().statusCode(200);
        attributes(arn).body("ServiceAttributes.Attributes.port", equalTo("80"))
                .body("ServiceAttributes.Attributes.weight", equalTo("2"));

        String more = IntStream.range(0, 29).mapToObj(i -> "'k" + i + "':'v'").collect(Collectors.joining(","));
        rejected(call("UpdateServiceAttributes", "{'ServiceId':'" + id + "','Attributes':{" + more + "}}"), 400,
                "ServiceAttributesLimitExceededException");
        rejected(call("UpdateServiceAttributes", "{'ServiceId':'" + id + "'}"), 400, "InvalidInput");

        call("DeleteServiceAttributes", "{'ServiceId':'" + id + "','Attributes':['port','absent']}")
                .then().statusCode(200);
        attributes(id).body("ServiceAttributes.Attributes.size()", equalTo(1));
        rejected(call("DeleteServiceAttributes", "{'ServiceId':'" + id + "','Attributes':[]}"), 400, "InvalidInput");
        rejected(call("GetServiceAttributes", "{'ServiceId':'srv-missing'}"), 404, "ServiceNotFound");
    }

    @Test
    void customHealthStatusDecidesWhichInstancesAreDiscovered() {
        String namespaceId = httpNamespace();
        String name = namespace(namespaceId).extract().path("Namespace.Name");
        String id = service(namespaceId, "'HealthCheckCustomConfig':{}");
        register(id, "up", "'AWS_INSTANCE_IPV4':'10.0.0.1'").then().statusCode(200);
        register(id, "down", "'AWS_INSTANCE_IPV4':'10.0.0.2','AWS_INIT_HEALTH_STATUS':'UNHEALTHY'")
                .then().statusCode(200);
        rejected(register(id, "bad", "'AWS_INIT_HEALTH_STATUS':'UNKNOWN'"), 400, "InvalidInput");
        discoveredHealthy(name, "up");

        setHealth(id, "up", "UNHEALTHY").then().statusCode(200);
        setHealth(id, "down", "HEALTHY").then().statusCode(200);
        discoveredHealthy(name, "down");
        call("GetInstancesHealthStatus", "{'ServiceId':'" + id + "'}").then().statusCode(200)
                .body("Status.up", equalTo("UNHEALTHY")).body("Status.down", equalTo("HEALTHY"));

        rejected(setHealth(id, "up", "UNKNOWN"), 400, "InvalidInput");
        rejected(setHealth(id, "missing", "HEALTHY"), 404, "InstanceNotFound");
        rejected(setHealth("srv-missing", "up", "HEALTHY"), 404, "ServiceNotFound");
        String plain = service(httpNamespace(), "'Description':'no check'");
        register(plain, "one", "'AWS_INSTANCE_IPV4':'10.0.0.3'").then().statusCode(200);
        rejected(setHealth(plain, "one", "UNHEALTHY"), 404, "CustomHealthNotFound");
    }

    @Test
    void anArnNamesANamespaceAndAServiceInEveryRequestThatTakesTheirId() {
        String namespaceId = httpNamespace();
        String namespaceArn = namespace(namespaceId).extract().path("Namespace.Arn");
        String serviceId = service(namespaceArn, "'Description':'by arn'");
        String serviceArn = getService(serviceId).body("Service.NamespaceId", equalTo(namespaceId))
                .extract().path("Service.Arn");

        register(serviceArn, "one", "'AWS_INSTANCE_IPV4':'10.0.0.4'").then().statusCode(200);
        call("ListInstances", "{'ServiceId':'" + serviceId + "'}").then().statusCode(200)
                .body("Instances", hasSize(1));
        call("GetInstance", "{'ServiceId':'" + serviceArn + "','InstanceId':'one'}").then().statusCode(200)
                .body("Instance.Id", equalTo("one"));
        String otherAccount = serviceArn.replace(serviceArn.split(":")[4], "999999999999");
        rejected(call("GetService", "{'Id':'" + otherAccount + "'}"), 404, "ServiceNotFound");

        call("DeregisterInstance", "{'ServiceId':'" + serviceArn + "','InstanceId':'one'}").then().statusCode(200);
        call("DeleteService", "{'Id':'" + serviceArn + "'}").then().statusCode(200);
        call("DeleteNamespace", "{'Id':'" + namespaceArn + "'}").then().statusCode(200);
        rejected(call("GetNamespace", "{'Id':'" + namespaceId + "'}"), 404, "NamespaceNotFound");
    }

    private static Response call(String action, String body) {
        return CloudMapRequests.call(action, body.replace('\'', '"'));
    }

    private static void rejected(Response response, int status, String code) {
        response.then().statusCode(status).body("__type", equalTo(code));
    }

    private static ValidatableResponse operation(Response response) {
        String id = response.then().statusCode(200).body("OperationId", notNullValue()).extract().path("OperationId");
        return call("GetOperation", "{'OperationId':'" + id + "'}").then().statusCode(200);
    }

    private static String httpNamespace() {
        return created(call("CreateHttpNamespace", "{'Name':'http-" + UUID.randomUUID() + "'}"));
    }

    private static String privateNamespace() {
        return created(call("CreatePrivateDnsNamespace", "{'Name':'n" + UUID.randomUUID()
                + ".test','Vpc':'vpc-12345678','Description':'first'}"));
    }

    private static String created(Response namespace) {
        String id = operation(namespace).extract().path("Operation.Targets.NAMESPACE");
        NAMESPACES.add(id);
        return id;
    }

    private static ValidatableResponse namespace(String id) {
        return call("GetNamespace", "{'Id':'" + id + "'}").then().statusCode(200);
    }

    /** Read as maps, since a JSON path can't name a member called Properties. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> dnsProperties(String id) {
        Map<String, Object> namespace = namespace(id).extract().jsonPath().getMap("Namespace");
        return (Map<String, Object>) ((Map<String, Object>) namespace.get("Properties")).get("DnsProperties");
    }

    private static String service(String namespaceId, String members) {
        String id = call("CreateService", "{'Name':'api','NamespaceId':'" + namespaceId + "'," + members + "}")
                .then().statusCode(200).extract().path("Service.Id");
        SERVICES.add(id);
        return id;
    }

    private static ValidatableResponse getService(String id) {
        return call("GetService", "{'Id':'" + id + "'}").then().statusCode(200);
    }

    private static ValidatableResponse attributes(String id) {
        return call("GetServiceAttributes", "{'ServiceId':'" + id + "'}").then().statusCode(200);
    }

    private static Response register(String serviceId, String instanceId, String attributes) {
        return call("RegisterInstance", "{'ServiceId':'" + serviceId + "','InstanceId':'" + instanceId
                + "','Attributes':{" + attributes + "}}");
    }

    private static Response setHealth(String serviceId, String instanceId, String status) {
        return call("UpdateInstanceCustomHealthStatus", "{'ServiceId':'" + serviceId + "','InstanceId':'"
                + instanceId + "','Status':'" + status + "'}");
    }

    private static void discoveredHealthy(String namespaceName, String instanceId) {
        call("DiscoverInstances", "{'NamespaceName':'" + namespaceName
                + "','ServiceName':'api','HealthStatus':'HEALTHY'}").then().statusCode(200)
                .body("Instances", hasSize(1)).body("Instances[0].InstanceId", equalTo(instanceId));
    }
}
