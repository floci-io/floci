package io.floci.aws.services.ses;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.services.ses.SesV2Requests.DESTINATION;
import static io.floci.aws.services.ses.SesV2Requests.assertRefused;
import static io.floci.aws.services.ses.SesV2Requests.authFor;
import static io.floci.aws.services.ses.SesV2Requests.post;
import static io.floci.aws.services.ses.SesV2Requests.v2;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** The multi-region endpoint operations over HTTP, and a send through an endpoint of another Region. */
@QuarkusTest
class SesMultiRegionEndpointV2IntegrationTest {

    private static final String ENDPOINTS = "/v2/email/multi-region-endpoints";
    private static final String PRIMARY = "eu-west-1";
    private static final String AUTH = authFor(PRIMARY);
    /** How an SDK signs a send that names an endpoint: SigV4a, for every Region. */
    private static final String SIGV4A_AUTH = "AWS4-ECDSA-P256-SHA256 Credential=AKID/20260101/ses/aws4_request, "
            + "SignedHeaders=host;x-amz-region-set, Signature=00";

    @Test
    void lifecycleAnswersAsSesDoes() {
        String name = "mre-lifecycle";
        String endpointId = create(name);
        try {
            v2(AUTH).when().get(ENDPOINTS + "/" + name).then().statusCode(200)
                    .body("EndpointName", equalTo(name))
                    .body("EndpointId", equalTo(endpointId))
                    .body("Status", equalTo("READY"))
                    .body("Routes.Region", equalTo(List.of("us-east-1", PRIMARY)))
                    .body("CreatedTimestamp", instanceOf(Number.class))
                    .body("LastUpdatedTimestamp", instanceOf(Number.class))
                    .body("$", not(hasKey("Regions")));
            v2(AUTH).when().get(ENDPOINTS + "?PageSize=1000").then().statusCode(200)
                    .body("MultiRegionEndpoints.EndpointName", hasItem(name))
                    .body("MultiRegionEndpoints.find { it.EndpointName == '" + name + "' }.Regions",
                            equalTo(List.of("us-east-1", PRIMARY)))
                    .body("NextToken", nullValue());
            post(AUTH, ENDPOINTS, body(name, "eu-central-1")).statusCode(400)
                    .header("x-amzn-ErrorType", equalTo("AlreadyExistsException"))
                    .body("message", equalTo("Endpoint already exists."));
            v2().when().get(ENDPOINTS + "/" + name).then().statusCode(404);
        } finally {
            delete(name);
        }
        v2(AUTH).when().get(ENDPOINTS + "/" + name).then().statusCode(404)
                .header("x-amzn-ErrorType", equalTo("NotFoundException")).body("message", nullValue());
        v2(AUTH).when().delete(ENDPOINTS + "/" + name).then().statusCode(404)
                .body("message", equalTo("Endpoint does not exist."));
    }

    @Test
    void requestsTheModelRefusesAreBadRequests() {
        assertRefused(post(AUTH, ENDPOINTS, body("not a name", "us-east-1")), "1 validation error detected: Value "
                + "'not a name' at 'endpointName' failed to satisfy constraint: Member must satisfy regular "
                + "expression pattern: ^[\\w\\-_]+$");
        assertRefused(post(AUTH, ENDPOINTS, "{\"EndpointName\":\"mre-none\"}"), "1 validation error detected: Value "
                + "null at 'details' failed to satisfy constraint: Member must not be null");
        assertRefused(post(AUTH, ENDPOINTS, "{\"EndpointName\":\"mre-none\",\"Details\":{\"RoutesDetails\":["
                + "{\"Region\":\"" + PRIMARY + "\"},{\"Region\":\"us-east-1\"}]}}"),
                "Number of routes must be equal to 1.");
        assertRefused(v2(AUTH).when().get(ENDPOINTS + "?PageSize=0").then(), "1 validation error detected: Value "
                + "'0' at 'pageSize' failed to satisfy constraint: Member must have value greater than or equal to 1");
    }

    @Test
    void tagsAreReadAndChangedByArn() {
        String name = "mre-tags";
        String arn = "arn:aws:ses:" + PRIMARY + ":000000000000:multi-region-endpoint/" + name;
        create(name);
        try {
            post(AUTH, "/v2/email/tags", "{\"ResourceArn\":\"" + arn
                    + "\",\"Tags\":[{\"Key\":\"env\",\"Value\":\"dev\"}]}").statusCode(200);
            v2(AUTH).when().delete("/v2/email/tags?ResourceArn=" + arn + "&TagKeys=team").then().statusCode(200);
            v2(AUTH).when().get("/v2/email/tags?ResourceArn=" + arn).then().statusCode(200)
                    .body("Tags.Key", equalTo(List.of("env")));
        } finally {
            delete(name);
        }
    }

    @Test
    void sendNamingAnEndpointRunsInItsPrimaryRegion() {
        String name = "mre-send";
        String sender = "mre-sender@floci.test";
        String endpointId = create(name);
        try {
            post(AUTH, "/v2/email/identities", "{\"EmailIdentity\":\"" + sender + "\"}").statusCode(200);
            String mail = "\"FromEmailAddress\":\"" + sender + "\"," + DESTINATION
                    + ",\"Content\":{\"Simple\":{\"Subject\":{\"Data\":\"s\"},\"Body\":{\"Text\":{\"Data\":\"b\"}}}}";
            String bulk = "\"FromEmailAddress\":\"" + sender + "\",\"DefaultContent\":{\"Template\":{"
                    + "\"TemplateContent\":{\"Subject\":\"s\",\"Text\":\"b\"},\"TemplateData\":\"{}\"}},"
                    + "\"BulkEmailEntries\":[{" + DESTINATION + "}]";

            // The sender is verified in the endpoint's Region alone, not in the one the request resolves to.
            everyRegion().body("{" + mail + "}").when().post("/v2/email/outbound-emails").then().statusCode(400)
                    .header("x-amzn-ErrorType", equalTo("MessageRejected"));
            everyRegion().body("{\"EndpointId\":\"" + endpointId + "\"," + mail + "}")
                    .when().post("/v2/email/outbound-emails").then().statusCode(200)
                    .body("MessageId", notNullValue());
            everyRegion().body("{\"EndpointId\":\"" + endpointId + "\"," + bulk + "}")
                    .when().post("/v2/email/outbound-bulk-emails").then().statusCode(200)
                    .body("BulkEmailEntryResults[0].Status", equalTo("SUCCESS"));
            // An escaped member name is the same member.
            String escaped = "\"Endpoint" + (char) 92 + "u0049d\":\"" + endpointId + "\",";
            everyRegion().body("{" + escaped + mail + "}")
                    .when().post("/v2/email/outbound-emails").then().statusCode(200);
            everyRegion().body("{" + escaped + bulk + "}")
                    .when().post("/v2/email/outbound-bulk-emails").then().statusCode(200)
                    .body("BulkEmailEntryResults[0].Status", equalTo("SUCCESS"));
            everyRegion().body("{\"EndpointId\":\"abcdef12.g3h\"," + mail + "}")
                    .when().post("/v2/email/outbound-emails").then().statusCode(404)
                    .header("x-amzn-ErrorType", equalTo("NotFoundException"));
            everyRegion().body("{\"EndpointId\":7," + mail + "}")
                    .when().post("/v2/email/outbound-emails").then().statusCode(400)
                    .header("x-amzn-ErrorType", equalTo("SerializationException"));
        } finally {
            v2(AUTH).when().delete("/v2/email/identities/" + sender);
            delete(name);
        }
    }

    private static RequestSpecification everyRegion() {
        return v2(SIGV4A_AUTH).header("X-Amz-Region-Set", "*");
    }

    private static String create(String name) {
        return post(AUTH, ENDPOINTS, body(name, "us-east-1")).statusCode(200)
                .body("Status", equalTo("CREATING")).extract().path("EndpointId");
    }

    private static void delete(String name) {
        v2(AUTH).when().delete(ENDPOINTS + "/" + name).then().statusCode(200)
                .body("$", hasKey("Status")).body("Status", nullValue());
    }

    private static String body(String name, String secondary) {
        return "{\"EndpointName\":\"" + name + "\",\"Details\":{\"RoutesDetails\":[{\"Region\":\"" + secondary
                + "\"}]},\"Tags\":[{\"Key\":\"team\",\"Value\":\"floci\"}]}";
    }
}
