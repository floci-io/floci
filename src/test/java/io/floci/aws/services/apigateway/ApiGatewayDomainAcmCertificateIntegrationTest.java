package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.parsing.Parser;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/**
 * An ACM certificate a custom domain name serves is in use: ACM lists the domain in
 * {@code InUseBy} and refuses {@code DeleteCertificate} until the domain stops using it.
 */
@QuarkusTest
class ApiGatewayDomainAcmCertificateIntegrationTest {

    private static final String ACM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260227/us-east-1/acm/aws4_request";
    private static final String JSON_11 = "application/x-amz-json-1.1";

    @Test
    void edgeDomainHoldsItsCertificateUntilTheDomainIsDeleted() {
        String domain = domainName("edge");
        String certificateArn = requestCertificate(domain);
        given().contentType(ContentType.JSON)
                .body("""
                        {"domainName":"%s","certificateArn":"%s","endpointConfiguration":{"types":["EDGE"]}}
                        """.formatted(domain, certificateArn))
            .when().post("/domainnames").then().statusCode(201);

        assertHeldBy(certificateArn, domain);

        given().when().delete("/domainnames/" + domain).then().statusCode(202);
        acm("DescribeCertificate", certificateArn).statusCode(200).body("Certificate.InUseBy", empty());
        acm("DeleteCertificate", certificateArn).statusCode(200);
    }

    @Test
    void regionalDomainReleasesItsCertificateWhenItSwitchesToAnother() {
        String domain = domainName("regional");
        String first = requestCertificate(domain);
        String second = requestCertificate(domain);
        given().contentType(ContentType.JSON)
                .body("""
                        {"domainName":"%s","regionalCertificateArn":"%s","endpointConfiguration":{"types":["REGIONAL"]}}
                        """.formatted(domain, first))
            .when().post("/domainnames").then().statusCode(201);

        assertHeldBy(first, domain);

        given().contentType(ContentType.JSON)
                .body("""
                        {"patchOperations":[{"op":"replace","path":"/regionalCertificateArn","value":"%s"}]}
                        """.formatted(second))
            .when().patch("/domainnames/" + domain).then().statusCode(200);

        acm("DeleteCertificate", first).statusCode(200);
        assertHeldBy(second, domain);

        given().when().delete("/domainnames/" + domain).then().statusCode(202);
        acm("DeleteCertificate", second).statusCode(200);
    }

    @Test
    void v2DomainHoldsItsCertificateUntilTheDomainIsDeleted() {
        String domain = domainName("v2");
        String certificateArn = requestCertificate(domain);
        given().contentType(ContentType.JSON)
                .body("""
                        {"domainName":"%s","domainNameConfigurations":[
                            {"certificateArn":"%s","endpointType":"REGIONAL","securityPolicy":"TLS_1_2"}]}
                        """.formatted(domain, certificateArn))
            .when().post("/v2/domainnames").then().statusCode(201);

        assertHeldBy(certificateArn, domain);

        given().when().delete("/v2/domainnames/" + domain).then().statusCode(204);
        acm("DeleteCertificate", certificateArn).statusCode(200);
    }

    private static void assertHeldBy(String certificateArn, String domain) {
        acm("DescribeCertificate", certificateArn)
            .statusCode(200)
            .body("Certificate.InUseBy", contains("arn:aws:apigateway:us-east-1::/domainnames/" + domain));
        acm("DeleteCertificate", certificateArn)
            .statusCode(400)
            .body("__type", equalTo("ResourceInUseException"));
    }

    private static String domainName(String kind) {
        return kind + "-" + UUID.randomUUID().toString().substring(0, 8) + ".apigw-acm-it.example.com";
    }

    private static String requestCertificate(String domain) {
        return acmRequest("RequestCertificate",
                "{\"DomainName\": \"" + domain + "\", \"ValidationMethod\": \"DNS\"}")
            .statusCode(200)
            .extract().path("CertificateArn");
    }

    private static ValidatableResponse acm(String target, String certificateArn) {
        return acmRequest(target, "{\"CertificateArn\": \"" + certificateArn + "\"}");
    }

    private static ValidatableResponse acmRequest(String target, String body) {
        return given().header("Authorization", ACM_AUTH)
                .header("X-Amz-Target", "CertificateManager." + target)
                .contentType(JSON_11)
                .config(RestAssured.config().encoderConfig(
                        EncoderConfig.encoderConfig().encodeContentTypeAs(JSON_11, ContentType.TEXT)))
                .body(body)
            .when().post("/").then().using().defaultParser(Parser.JSON);
    }
}
