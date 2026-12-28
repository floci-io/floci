package io.floci.aws.services.imagebuilder;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

@QuarkusTest
class ImageBuilderComponentIntegrationTest {

    private static final String DOCUMENT =
            "{\"schemaVersion\":1.0,\"phases\":[{\"name\":\"test\",\"steps\":[{\"name\":\"Hello\","
                    + "\"action\":\"ExecuteBash\",\"inputs\":{\"commands\":[\"echo hi\"]}}]}]}";

    private static RequestSpecification signed(String service) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261228/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=deadbeef");
    }

    private static RequestSpecification json(String body) {
        return signed("imagebuilder").contentType(ContentType.JSON).body(body);
    }

    private static String request(String name, String source) {
        return "{\"name\":\"" + name + "\",\"semanticVersion\":\"1.0.0\",\"platform\":\"Linux\",\"clientToken\":\""
                + name + "\",\"tags\":{\"team\":\"a\"}," + source + "}";
    }

    @Test
    void aComponentFromAnS3ObjectIsReadTaggedListedAndDeleted() {
        signed("s3").when().put("/ib-component-bucket").then().statusCode(200);
        signed("s3").body(DOCUMENT).when().put("/ib-component-bucket/component.json").then().statusCode(200);
        String arn = json(request("Http_Component", "\"uri\":\"s3://ib-component-bucket/component.json\""))
                .when().put("/CreateComponent")
                .then().statusCode(200)
                .body("componentBuildVersionArn", endsWith(":component/http-component/1.0.0/1"))
                .extract().path("componentBuildVersionArn");
        String versionArn = arn.substring(0, arn.lastIndexOf('/'));

        String tags = "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
        json("{\"tags\":{\"added\":\"1\"}}").urlEncodingEnabled(false).when().post(tags).then().statusCode(204);
        signed("imagebuilder").urlEncodingEnabled(false).queryParam("tagKeys", "team").when().delete(tags)
                .then().statusCode(204);

        signed("imagebuilder").queryParam("componentBuildVersionArn", versionArn).when().get("/GetComponent")
                .then().statusCode(200)
                .body("component.arn", equalTo(arn))
                .body("component.data", equalTo(DOCUMENT))
                .body("component.type", equalTo("TEST"))
                .body("component.tags", equalTo(Map.of("added", "1")));
        json("{\"filters\":[{\"name\":\"name\",\"values\":[\"Http_*\"]}]}").when().post("/ListComponents")
                .then().statusCode(200).body("componentVersionList.arn", contains(versionArn));
        json("{\"componentVersionArn\":\"" + versionArn + "\"}").when().post("/ListComponentBuildVersions")
                .then().statusCode(200).body("componentSummaryList", hasSize(1));

        signed("imagebuilder").queryParam("componentBuildVersionArn", arn).when().delete("/DeleteComponent")
                .then().statusCode(200).body("componentBuildVersionArn", equalTo(arn));
        signed("imagebuilder").queryParam("componentBuildVersionArn", arn).when().get("/GetComponent")
                .then().statusCode(404).header("X-Amzn-Errortype", equalTo("ResourceNotFoundException"));
    }

    @Test
    void anErrorCarriesItsStatusAndType() {
        json(request("dry", "\"dryRun\":true,\"data\":" + quoted())).when().put("/CreateComponent")
                .then().statusCode(412).header("X-Amzn-Errortype", equalTo("DryRunOperationException"));
        signed("imagebuilder").when().get("/GetComponent")
                .then().statusCode(400).header("X-Amzn-Errortype", equalTo("InvalidRequestException"));
    }

    private static String quoted() {
        return "\"" + DOCUMENT.replace("\"", "\\\"") + "\"";
    }
}
