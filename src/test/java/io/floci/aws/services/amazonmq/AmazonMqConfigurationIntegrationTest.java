package io.floci.aws.services.amazonmq;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesRegex;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class AmazonMqConfigurationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String CONFIGURATIONS = "/v1/configurations";
    private static final String MISSING = "c-00000000-0000-0000-0000-000000000000";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = TestAccounts.randomId();

    @Test
    void aConfigurationGoesThroughItsLifeAsRecordedWithAws() {
        String id = create("{\"engineType\": \"ACTIVEMQ\", \"name\": \"orders\"}")
                .body("id", matchesRegex("c-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
                .body("latestRevision.revision", equalTo(1))
                .body("latestRevision.isInvalid", equalTo(false))
                .body("authenticationStrategy", equalTo("simple"))
                .extract().path("id");
        mq().get(CONFIGURATIONS + "/" + id).then().statusCode(200)
                .body("arn", equalTo("arn:aws:mq:us-east-1:" + account + ":configuration:" + id))
                .body("engineType", equalTo("ActiveMQ"))
                .body("engineVersion", equalTo("5.19"))
                .body("latestRevision.description", equalTo("Auto-generated default for orders on ActiveMQ 5.19"))
                .body("tags", equalTo(Map.of()));

        String declaration = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<broker xmlns=\"http://activemq.apache.org/schema/core\">\n";
        update(id, declaration + "  <plugins>\n  </plugins>\n</broker>\n", "second revision").statusCode(200)
                .body("latestRevision.revision", equalTo(2))
                .body("latestRevision.description", equalTo("second revision"))
                .body("warnings", equalTo(List.of()));
        mq().get(CONFIGURATIONS + "/" + id + "/revisions/2").then().statusCode(200)
                .body("configurationId", equalTo(id))
                .body("description", equalTo("second revision"))
                .body("data", equalTo(encoded(declaration + "  <plugins/>\n</broker>\n")));
        update(id, "<broker><managementContext/></broker>", null).statusCode(200)
                .body("warnings", equalTo(List.of(Map.of("elementName", "managementContext",
                        "reason", "DISALLOWED_ELEMENT_REMOVED"))));
        mq().get(CONFIGURATIONS + "/" + id + "/revisions").then().statusCode(200)
                .body("configurationId", equalTo(id))
                .body("revisions.revision", contains(1, 2, 3))
                .body("revisions[2]", not(hasKey("description")))
                .body("maxResults", equalTo(20));

        mq().delete(CONFIGURATIONS + "/" + id).then().statusCode(200).body("configurationId", equalTo(id));
        mq().get(CONFIGURATIONS + "/" + id).then().statusCode(404)
                .body("message", equalTo("Configuration ID [" + id + "] can't be found. Make sure it exists."))
                .body("errorAttribute", equalTo("configuration-id"));
        mq().get(CONFIGURATIONS).then().statusCode(200).body("configurations", equalTo(List.of()));
        update(id, "<broker/>", null).statusCode(409)
                .body("message", equalTo("Concurrent update to Configuration [" + id
                        + "]. Retry to create a new revision."));
    }

    @Test
    void aRabbitMqConfigurationKeepsItsDataAndRefusesWhatDoesNotParse() {
        String id = create("{\"engineType\": \"RabbitMQ\", \"engineVersion\": \"3.13\", \"name\": \"rabbit\"}")
                .extract().path("id");
        String defaults = mq().get(CONFIGURATIONS + "/" + id + "/revisions/1").then().statusCode(200)
                .extract().path("data");
        // The data AWS recorded for the first revision of a RabbitMQ 3.13 configuration.
        assertEquals("""
                # Management header is set to true to enable Content-Type-Options, Frame-Options, and HSTS headers by default
                secure.management.http.headers.enabled = true
                # Default RabbitMQ delivery acknowledgement timeout is 30 minutes
                consumer_timeout = 1800000
                """, new String(Base64.getDecoder().decode(defaults), StandardCharsets.UTF_8));
        update(id, "<?xml version=\"1.0\"?><broker/>\n", null).statusCode(400)
                .body("message", equalTo("The specified configuration data could not be parsed for reason "
                        + "[invalid token at line 1]. Check your syntax."))
                .body("errorAttribute", equalTo("data"));
        update(id, "consumer_timeout = 3600000\n", "raise consumer timeout").statusCode(200)
                .body("latestRevision.revision", equalTo(2));
        mq().get(CONFIGURATIONS + "/" + id + "/revisions/2").then().statusCode(200)
                .body("data", equalTo(encoded("consumer_timeout = 3600000\n")));
        mq().get(CONFIGURATIONS + "/" + id + "/revisions/3").then().statusCode(404)
                .body("message", equalTo("Revision [3] of configuration [" + id
                        + "] can't be found. Make sure it exists."))
                .body("errorAttribute", equalTo("configuration-revision"));
    }

    @Test
    void anInvalidRequestCreatesNothing() {
        assertCreateRefused("{\"engineType\": \"NOTAREALENGINE\", \"name\": \"orders\"}", "engineType",
                "Broker engine type [NOTAREALENGINE] is invalid. Valid values are: [ACTIVEMQ, RABBITMQ]");
        assertCreateRefused("{\"engineType\": \"RABBITMQ\", \"engineVersion\": \"3.99\", \"name\": \"orders\"}",
                "engineVersion", "Broker engine version [3.99] is invalid for broker engine type [RABBITMQ]. "
                        + "Valid values: [4.3, 4.2, 3.13].");
        assertCreateRefused("{\"engineType\": \"ACTIVEMQ\", \"name\": \"or ders!\"}", "name",
                "Make sure your Configuration name only contains valid characters.");
        assertCreateRefused("{\"engineType\": \"ACTIVEMQ\", \"name\": \"orders\", "
                        + "\"authenticationStrategy\": \"KERBEROS\"}", "authenticationStrategy",
                "Authentication strategy [KERBEROS] is invalid. Valid values: [simple, ldap, config_managed]");
        assertCreateRefused("{\"engineType\": \"ACTIVEMQ\", \"name\": 5}", "name",
                "The value of [name] must be a string.");
        assertCreateRefused("{\"engineType\": \"ACTIVEMQ\", \"name\": \"orders\", \"tags\": {\"a\": 1}}", "tags",
                "The value of [tags] must map tag keys to strings.");
        mq().get(CONFIGURATIONS).then().statusCode(200).body("configurations", equalTo(List.of()));
        update(MISSING, "<broker/>", null).statusCode(404).body("message", equalTo("Configuration ID [" + MISSING
                + "] could not be found. Check the ID and try again."));
        mq().delete(CONFIGURATIONS + "/" + MISSING).then().statusCode(404);
    }

    @Test
    void aPageFollowsAConfigurationDeletedSinceTheLastOne() {
        for (int i = 0; i < 6; i++) {
            create("{\"engineType\": \"RABBITMQ\", \"name\": \"paged\"}");
        }
        List<String> all = mq().get(CONFIGURATIONS).then().statusCode(200).extract().path("configurations.id");
        String token = mq().queryParam("maxResults", 5).get(CONFIGURATIONS).then().statusCode(200)
                .body("configurations.id", equalTo(all.subList(0, 5))).extract().path("nextToken");
        mq().delete(CONFIGURATIONS + "/" + all.get(4)).then().statusCode(200);
        mq().queryParam("maxResults", 5).queryParam("nextToken", token).get(CONFIGURATIONS).then().statusCode(200)
                .body("configurations.id", equalTo(all.subList(5, 6)));
    }

    @Test
    void listsArePagedAndTheirTokensBelongToTheirList() {
        String id = null;
        for (int i = 0; i < 6; i++) {
            id = create("{\"engineType\": \"RABBITMQ\", \"name\": \"same-name\"}").extract().path("id");
        }
        String token = mq().queryParam("maxResults", 5).get(CONFIGURATIONS).then().statusCode(200)
                .body("configurations", hasSize(5)).body("maxResults", equalTo(5)).extract().path("nextToken");
        mq().queryParam("maxResults", 5).queryParam("nextToken", token).get(CONFIGURATIONS).then().statusCode(200)
                .body("configurations", hasSize(1)).body("nextToken", nullValue());
        mq().queryParam("nextToken", token).get(CONFIGURATIONS + "/" + id + "/revisions").then().statusCode(400)
                .body("message", equalTo("Invalid next token [" + token
                        + "]. Make sure you copied the token correctly."))
                .body("errorAttribute", equalTo("nextToken"));
        for (String outside : List.of("4", "101")) {
            mq().queryParam("maxResults", outside).get(CONFIGURATIONS).then().statusCode(400)
                    .body("message", equalTo("Max results value [" + outside
                            + "] must be between [5] and [100]."));
        }
        mq().queryParam("maxResults", "many").get(CONFIGURATIONS).then().statusCode(400);
        given().header("Authorization", auth(account, "eu-west-1", "mq")).get(CONFIGURATIONS + "/" + id)
                .then().statusCode(404);
    }

    @Test
    void aConfigurationIsTaggedUntilItIsDeleted() {
        String arn = create("{\"engineType\": \"ACTIVEMQ\", \"name\": \"tagged\", \"tags\": {\"stage\": \"test\"}}")
                .extract().path("arn");
        String id = arn.substring(arn.lastIndexOf(':') + 1);
        tag(arn, "{\"tags\": {\"team\": \"data\", \"stage\": \"live\"}}").statusCode(204);
        assertTags(arn, Map.of("team", "data", "stage", "live"));
        mq().queryParam("tagKeys", "team").delete("/v1/tags/{arn}", arn).then().statusCode(204);
        assertTags(arn, Map.of("stage", "live"));
        mq().delete("/v1/tags/{arn}", arn).then().statusCode(400);
        tag(arn, "{\"tags\": {\"team\": 1}}").statusCode(400);
        mq().get(CONFIGURATIONS + "/" + id).then().body("tags", equalTo(Map.of("stage", "live")));

        tag(arn.replace(id, MISSING), "{\"tags\": {\"k\": \"v\"}}").statusCode(404)
                .body("message", equalTo("Resource was not found"));
        tag(arn.replace(account, TestAccounts.randomId()), "{\"tags\": {\"k\": \"v\"}}").statusCode(404);

        mq().delete(CONFIGURATIONS + "/" + id).then().statusCode(200);
        String gone = "The resource name (ARN) [" + arn + "] does not exist";
        tag(arn, "{\"tags\": {\"late\": \"added\"}}").statusCode(400).body("message", equalTo(gone));
        mq().queryParam("tagKeys", "stage").delete("/v1/tags/{arn}", arn).then().statusCode(400)
                .body("message", equalTo(gone));
        assertTags(arn, Map.of());
    }

    @Test
    void aBrokerHoldsItsConfigurationAndTakesTags() {
        String id = create("{\"engineType\": \"RABBITMQ\", \"engineVersion\": \"3.13\", \"name\": \"held\"}")
                .extract().path("id");
        update(id, "heartbeat = 120", null).statusCode(200);
        String activeMq = create("{\"engineType\": \"ACTIVEMQ\", \"name\": \"other-engine\"}").extract().path("id");
        createBroker("{\"id\": \"" + MISSING + "\"}").statusCode(400)
                .body("message", equalTo("Configuration ID [" + MISSING + "] can't be found. Make sure it exists."));
        createBroker("{\"id\": \"" + activeMq + "\"}").statusCode(400);
        createBroker("{\"id\": \"" + id + "\", \"revision\": 9}").statusCode(400);
        mq().get("/v1/brokers").then().statusCode(200).body("brokerSummaries", equalTo(List.of()));

        ValidatableResponse created = createBroker("{\"id\": \"" + id + "\"}").statusCode(200);
        String brokerId = created.extract().path("brokerId");
        String brokerArn = created.extract().path("brokerArn");
        mq().get("/v1/brokers/" + brokerId).then().statusCode(200)
                .body("configurations.current", equalTo(Map.of("id", id, "revision", 2)));
        mq().delete(CONFIGURATIONS + "/" + id).then().statusCode(409);
        mq().get(CONFIGURATIONS + "/" + id).then().statusCode(200);

        tag(brokerArn, "{\"tags\": {\"team\": \"data\"}}").statusCode(204);
        mq().get("/v1/brokers/" + brokerId).then().body("tags", equalTo(Map.of("team", "data")));
        mq().queryParam("tagKeys", "team").delete("/v1/tags/{arn}", brokerArn).then().statusCode(204);
        assertTags(brokerArn, Map.of());

        mq().delete("/v1/brokers/" + brokerId).then().statusCode(200);
        mq().delete(CONFIGURATIONS + "/" + id).then().statusCode(200);
        tag(brokerArn, "{\"tags\": {\"team\": \"data\"}}").statusCode(404);
    }

    private RequestSpecification mq() {
        return given().header("Authorization", auth(account, REGION, "mq")).contentType("application/json");
    }

    private ValidatableResponse create(String body) {
        ValidatableResponse created = mq().body(body).post(CONFIGURATIONS).then().statusCode(200);
        String id = created.extract().path("id");
        cleanup.register(() -> mq().delete(CONFIGURATIONS + "/" + id));
        return created;
    }

    private void assertCreateRefused(String body, String attribute, String message) {
        mq().body(body).post(CONFIGURATIONS).then().statusCode(400)
                .body("message", equalTo(message))
                .body("errorAttribute", equalTo(attribute));
    }

    private ValidatableResponse update(String id, String data, String description) {
        String described = description == null ? "" : ", \"description\": \"" + description + "\"";
        return mq().body("{\"data\": \"" + encoded(data) + "\"" + described + "}")
                .put(CONFIGURATIONS + "/" + id).then();
    }

    private ValidatableResponse createBroker(String configuration) {
        ValidatableResponse created = mq().body("""
                {"brokerName": "holder", "engineType": "RABBITMQ", "engineVersion": "3.13",
                 "deploymentMode": "SINGLE_INSTANCE", "hostInstanceType": "mq.m5.large", "publiclyAccessible": false,
                 "configuration": %s, "users": [{"username": "admin", "password": "AdminPass123"}]}
                """.formatted(configuration)).post("/v1/brokers").then();
        String brokerId = created.extract().path("brokerId");
        if (brokerId != null) {
            cleanup.register(() -> mq().delete("/v1/brokers/" + brokerId));
        }
        return created;
    }

    private ValidatableResponse tag(String arn, String body) {
        return mq().body(body).post("/v1/tags/{arn}", arn).then();
    }

    private void assertTags(String arn, Map<String, String> expected) {
        mq().get("/v1/tags/{arn}", arn).then().statusCode(200).body("tags", equalTo(expected));
    }

    private static String encoded(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
