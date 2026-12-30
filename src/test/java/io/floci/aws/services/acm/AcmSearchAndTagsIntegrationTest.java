package io.floci.aws.services.acm;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;

/** {@code SearchCertificates}, {@code ListCertificateDomainValidations} and the generic tag operations over HTTP. */
@QuarkusTest
class AcmSearchAndTagsIntegrationTest {

    private final String domain = "search-" + UUID.randomUUID() + ".example.com";
    private String certificateArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void requestCertificate() {
        certificateArn = call("RequestCertificate", """
                {"DomainName":"%1$s","SubjectAlternativeNames":["www.%1$s","api.%1$s"],"ValidationMethod":"DNS"}
                """.formatted(domain)).statusCode(200).extract().path("CertificateArn");
    }

    @AfterEach
    void deleteCertificate() {
        call("DeleteCertificate", "{\"CertificateArn\":\"" + certificateArn + "\"}").statusCode(200);
    }

    @Test
    void searchFindsAnIssuedCertificateByItsName() {
        call("SearchCertificates", """
                {"FilterStatement":{"And":[
                  {"Filter":{"X509AttributeFilter":{"SubjectAlternativeName":{"DnsName":{
                    "Value":"api.%s","ComparisonOperator":"EQUALS"}}}}},
                  {"Filter":{"AcmCertificateMetadataFilter":{"Status":"ISSUED"}}}]}}""".formatted(domain))
                .statusCode(200)
                .body("Results", hasSize(1))
                .body("NextToken", nullValue())
                .body("Results[0].CertificateArn", equalTo(certificateArn))
                .body("Results[0].X509Attributes.Subject.CommonName", equalTo(domain))
                .body("Results[0].X509Attributes.SubjectAlternativeNames", hasSize(3))
                .body("Results[0].CertificateMetadata.AcmCertificateMetadata.Type", equalTo("AMAZON_ISSUED"));
    }

    @Test
    void domainValidationsAreListedInPages() {
        String request = "{\"CertificateArn\":\"" + certificateArn + "\",\"MaxItems\":2";
        String token = call("ListCertificateDomainValidations", request + "}")
                .statusCode(200)
                .body("DomainValidationSummaryList.DomainName", equalTo(List.of("api." + domain, domain)))
                .body("DomainValidationSummaryList[0].ActiveValidationConfiguration.ValidationStatus",
                        equalTo("SUCCESS"))
                .body("DomainValidationSummaryList[0].ActiveValidationConfiguration.ValidationChallenge"
                        + ".DnsValidationChallenge.ResourceRecord.Name", matchesPattern("_[0-9a-f]{32}\\.api\\..*"))
                .extract().path("NextToken");
        call("ListCertificateDomainValidations", request + ",\"NextToken\":\"" + token + "\"}")
                .statusCode(200)
                .body("DomainValidationSummaryList.DomainName", equalTo(List.of("www." + domain)))
                .body("NextToken", nullValue());

        call("ListCertificateDomainValidations", request + ",\"NextToken\":\"not-a-token\"}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Invalid next token."));
        String missing = certificateArn.substring(0, certificateArn.lastIndexOf('/') + 1) + UUID.randomUUID();
        call("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + missing + "\"}")
                .statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("Could not find certificate " + missing + "."));
    }

    @Test
    void aCertificateIsNotTaggedThroughTheGenericOperations() {
        refuseCertificate("TagResource", ",\"Tags\":[{\"Key\":\"env\",\"Value\":\"test\"}]", "AddTagsToCertificate");
        refuseCertificate("UntagResource", ",\"TagKeys\":[\"env\"]", "RemoveTagsFromCertificate");
        refuseCertificate("ListTagsForResource", "", "ListTagsForCertificate");
        call("ListTagsForCertificate", "{\"CertificateArn\":\"" + certificateArn + "\"}")
                .statusCode(200)
                .body("Tags", hasSize(0));
    }

    @Test
    void aResourceThatIsNotThereIsNotFound() {
        String endpoint = "arn:aws:acm:us-east-1:000000000000:acme-endpoint/" + UUID.randomUUID();
        call("ListTagsForResource", "{\"ResourceArn\":\"" + endpoint + "\"}")
                .statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("Could not find acme-endpoint " + endpoint + "."));
        call("ListTagsForResource", "{\"ResourceArn\":\"not-a-valid-arn-at-all\"}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value of the input at 'resourceArn' failed to "
                        + "satisfy constraint: Member must satisfy regular expression pattern: "
                        + "arn:[\\w+=/,.@-]+:acm:[\\w+=/,.@-]*:[0-9]+:[\\w+=,.@-]+(/[\\w+=,.@-]+)*"));
    }

    private void refuseCertificate(String operation, String members, String certificateOperation) {
        call(operation, "{\"ResourceArn\":\"" + certificateArn + "\"" + members + "}")
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo(operation + " only supports non-certificate resource types. Resource "
                        + certificateArn + " is a certificate resource. Use " + certificateOperation
                        + " API instead."));
    }

    private static ValidatableResponse call(String operation, String body) {
        return given().header("X-Amz-Target", "CertificateManager." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }
}
