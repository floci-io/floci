package io.floci.aws.services.acm;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** With {@code validation-wait-seconds: -1} (the shipped default is 0), a requested public certificate stays pending. */
@QuarkusTest
@TestProfile(AcmPendingProfile.class)
class AcmPendingValidationIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static ValidatableResponse acm(String action, String body) {
        return given()
            .header("X-Amz-Target", "CertificateManager." + action)
            .contentType("application/x-amz-json-1.1")
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static String request(String domain, String extra) {
        return acm("RequestCertificate", "{\"DomainName\":\"" + domain + "\"" + extra + "}")
            .statusCode(200).extract().jsonPath().getString("CertificateArn");
    }

    @Test
    void aRequestedCertificateIsPendingAndHasSignedNothing() {
        String arn = request("pending-it.example.com", ",\"ValidationMethod\":\"DNS\"");

        acm("DescribeCertificate", "{\"CertificateArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("Certificate.Status", equalTo("PENDING_VALIDATION"))
            .body("Certificate.Type", equalTo("AMAZON_ISSUED"))
            .body("Certificate.Serial", nullValue())
            .body("Certificate.NotBefore", nullValue())
            .body("Certificate.NotAfter", nullValue())
            .body("Certificate.Options.CertificateTransparencyLoggingPreference", equalTo("ENABLED"))
            .body("Certificate.DomainValidationOptions[0].ValidationStatus", equalTo("PENDING_VALIDATION"))
            .body("Certificate.DomainValidationOptions[0].ResourceRecord.Type", equalTo("CNAME"));

        acm("ListCertificates", "{\"CertificateStatuses\":[\"PENDING_VALIDATION\"]}")
            .statusCode(200).body("CertificateSummaryList.CertificateArn", hasItem(arn));
        acm("ListCertificates", "{\"CertificateStatuses\":[\"ISSUED\"]}")
            .statusCode(200).body("CertificateSummaryList.CertificateArn", not(hasItem(arn)));
    }

    @Test
    void getCertificateOnAPendingCertificateIsInProgress() {
        String arn = request("get-pending-it.example.com", "");
        String account = arn.split(":")[4];

        acm("GetCertificate", "{\"CertificateArn\":\"" + arn + "\"}")
            .statusCode(400)
            .body("__type", equalTo("RequestInProgressException"))
            .body("message", equalTo("Certificate " + arn + " in account " + account + " not yet issued"));
    }

    @Test
    void updateCertificateOptionsOnAPendingCertificateIsInvalidState() {
        String arn = request("update-pending-it.example.com", ",\"ValidationMethod\":\"EMAIL\"");

        acm("UpdateCertificateOptions", "{\"CertificateArn\":\"" + arn
                + "\",\"Options\":{\"CertificateTransparencyLoggingPreference\":\"DISABLED\"}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidStateException"))
            .body("message", equalTo("The selected certificate is not Issued and/or Valid."));
        acm("UpdateCertificateOptions", "{\"CertificateArn\":\"" + arn + "\",\"Options\":{\"ValidationMethod\":\"DNS\"}}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Certificate is not issued"));
        acm("DescribeCertificate", "{\"CertificateArn\":\"" + arn + "\"}")
            .body("Certificate.Options.CertificateTransparencyLoggingPreference", equalTo("ENABLED"))
            .body("Certificate.DomainValidationOptions[0].ValidationMethod", equalTo("EMAIL"));
    }

    @Test
    void updateCertificateOptionsRepeatingTheSameExportValueIsNotAnExportChange() {
        String arn = request("update-pending-export-it.example.com",
            ",\"ValidationMethod\":\"EMAIL\",\"Options\":{\"Export\":\"ENABLED\"}");
        acm("DescribeCertificate", "{\"CertificateArn\":\"" + arn + "\"}")
            .body("Certificate.Options.Export", equalTo("ENABLED"));

        acm("UpdateCertificateOptions", "{\"CertificateArn\":\"" + arn
                + "\",\"Options\":{\"Export\":\"ENABLED\"}}")
            .statusCode(400)
            .body("__type", equalTo("InvalidStateException"))
            .body("message", equalTo("The selected certificate is not Issued and/or Valid."));
    }

    @Test
    void listCertificateDomainValidationsReportsEachNameAndPages() {
        String arn = request("lcdv-it.example.com", ",\"SubjectAlternativeNames\":[\"*.lcdv-it.example.com\",\"www.lcdv-it.example.com\"]");

        acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("DomainValidationSummaryList.DomainName", containsInAnyOrder(
                "lcdv-it.example.com", "*.lcdv-it.example.com", "www.lcdv-it.example.com"))
            .body("DomainValidationSummaryList[0].ActiveValidationConfiguration.ValidationStatus",
                equalTo("PENDING_VALIDATION"))
            .body("DomainValidationSummaryList[0].ActiveValidationConfiguration.ValidationChallenge"
                + ".DnsValidationChallenge.ResourceRecord.Type", equalTo("CNAME"));

        String token = acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\",\"MaxItems\":2}")
            .statusCode(200).extract().jsonPath().getString("NextToken");
        acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\",\"NextToken\":\"" + token + "\"}")
            .statusCode(200).body("DomainValidationSummaryList.size()", equalTo(1))
            .body("NextToken", nullValue());
    }

    @Test
    void searchCertificatesFiltersByArnAndStatusAndSeesDeletion() {
        String arn = request("search-it.example.com", ",\"ValidationMethod\":\"DNS\"");

        acm("SearchCertificates", "{\"FilterStatement\":{\"Filter\":{\"CertificateArn\":\"" + arn + "\"}}}")
            .statusCode(200)
            .body("Results.size()", equalTo(1))
            .body("Results[0].CertificateMetadata.AcmCertificateMetadata.Status", equalTo("PENDING_VALIDATION"))
            .body("Results[0].CertificateMetadata.AcmCertificateMetadata.Type", equalTo("AMAZON_ISSUED"))
            .body("Results[0].CertificateMetadata.AcmCertificateMetadata.ValidationMethod", equalTo("DNS"));
        acm("SearchCertificates", "{\"FilterStatement\":{\"And\":[{\"Filter\":{\"CertificateArn\":\"" + arn
                + "\"}},{\"Filter\":{\"AcmCertificateMetadataFilter\":{\"Status\":\"ISSUED\"}}}]}}")
            .statusCode(200).body("Results.size()", equalTo(0));

        acm("DeleteCertificate", "{\"CertificateArn\":\"" + arn + "\"}").statusCode(200);
        acm("SearchCertificates", "{\"FilterStatement\":{\"Filter\":{\"CertificateArn\":\"" + arn + "\"}}}")
            .statusCode(200).body("Results.size()", equalTo(0));
        acm("DescribeCertificate", "{\"CertificateArn\":\"" + arn + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo("Could not find certificate " + arn + "."));
    }

    @Test
    void searchCertificatesRefusesAFilterItDoesNotUnderstand() {
        acm("SearchCertificates", "{\"FilterStatement\":{\"Filter\":{\"X509AttributeFilter\":{}}}}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void searchCertificatesRefusesAFilterStatementThatIsNotAnObject() {
        acm("SearchCertificates", "{\"FilterStatement\":[]}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
        acm("SearchCertificates", "{\"FilterStatement\":\"nope\"}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void listCertificateDomainValidationsRefusesAnUnknownToken() {
        String arn = request("token-it.example.com", "");

        acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\",\"NextToken\":\"nope\"}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Invalid next token."));
    }

    @Test
    void searchCertificatesRefusesAUnionThatIsNotExactlyOneMember() {
        acm("SearchCertificates", "{\"FilterStatement\":{\"And\":[],\"Or\":[]}}")
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Each CertificateFilterStatement must contain exactly one member. "
                + "A CertificateFilterStatement in your request contains the members [And, Or]."));
        acm("SearchCertificates", "{\"FilterStatement\":{}}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
        acm("SearchCertificates", "{\"FilterStatement\":{\"And\":[]}}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
        acm("SearchCertificates", "{\"FilterStatement\":{\"Filter\":{\"CertificateArn\":\"a\","
                + "\"AcmCertificateMetadataFilter\":{\"Status\":\"ISSUED\"}}}}")
            .statusCode(400).body("message", equalTo("Each CertificateFilter must contain exactly one member. "
                + "A CertificateFilter in your request contains the members [CertificateArn, AcmCertificateMetadataFilter]."));
        acm("SearchCertificates", "{\"FilterStatement\":{\"Filter\":{\"AcmCertificateMetadataFilter\":"
                + "{\"Status\":\"ISSUED\",\"Type\":\"IMPORTED\"}}}}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void searchCertificatesBoundsMaxResults() {
        for (String bad : new String[] {"0", "-1", "501"}) {
            acm("SearchCertificates", "{\"MaxResults\":" + bad + "}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
        }
        acm("SearchCertificates", "{\"MaxResults\":500}").statusCode(200);
    }

    @Test
    void listCertificateDomainValidationsBoundsMaxItems() {
        String arn = request("lcdv-bounds-it.example.com", "");
        for (String bad : new String[] {"0", "-1", "1001"}) {
            acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\",\"MaxItems\":" + bad + "}")
                .statusCode(400).body("__type", equalTo("ValidationException"));
        }
        acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\",\"MaxItems\":1000}")
            .statusCode(200);
    }

    private static String both(String first, String second) {
        return "{\"FilterStatement\":{\"Or\":["
            + "{\"Filter\":{\"CertificateArn\":\"" + first + "\"}},"
            + "{\"Filter\":{\"CertificateArn\":\"" + second + "\"}}]}";
    }

    @Test
    void searchCertificatesSortsByCreationAndDescendingReversesIt() {
        String first = request("sort-a-it.example.com", "");
        String second = request("sort-b-it.example.com", "");

        List<String> ascending = acm("SearchCertificates", both(first, second) + ",\"SortBy\":\"CREATED_AT\"}")
            .statusCode(200).extract().jsonPath().getList("Results.CertificateArn");
        List<String> descending = acm("SearchCertificates",
                both(first, second) + ",\"SortBy\":\"CREATED_AT\",\"SortOrder\":\"DESCENDING\"}")
            .statusCode(200).extract().jsonPath().getList("Results.CertificateArn");

        assertEquals(2, ascending.size());
        assertEquals(ascending.reversed(), descending);
    }

    @Test
    void searchCertificatesPagesThroughEveryCertificateOnce() {
        String first = request("page-a-it.example.com", "");
        String second = request("page-b-it.example.com", "");
        String third = request("page-c-it.example.com", "");
        String filter = "{\"FilterStatement\":{\"Or\":["
            + "{\"Filter\":{\"CertificateArn\":\"" + first + "\"}},"
            + "{\"Filter\":{\"CertificateArn\":\"" + second + "\"}},"
            + "{\"Filter\":{\"CertificateArn\":\"" + third + "\"}}]},\"MaxResults\":1";

        List<String> seen = new ArrayList<>();
        String token = null;
        do {
            JsonPath page = acm("SearchCertificates", filter + (token == null ? "}" : ",\"NextToken\":\"" + token + "\"}"))
                .statusCode(200).extract().jsonPath();
            seen.addAll(page.getList("Results.CertificateArn"));
            token = page.getString("NextToken");
        } while (token != null && seen.size() < 10);

        assertEquals(3, seen.size());
        assertEquals(3, new HashSet<>(seen).size());
    }

    @Test
    void searchCertificatesRefusesASortFieldAcmDoesNotHave() {
        acm("SearchCertificates", "{\"SortBy\":\"CERTIFICATE_ARN\"}")
            .statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void searchCertificatesReportsTheExportOption() {
        String arn = request("export-it.example.com", ",\"Options\":{\"Export\":\"ENABLED\"}");

        acm("SearchCertificates", "{\"FilterStatement\":{\"Filter\":{\"CertificateArn\":\"" + arn + "\"}}}")
            .statusCode(200)
            .body("Results[0].CertificateMetadata.AcmCertificateMetadata.ExportOption", equalTo("ENABLED"));
    }

    @Test
    void listCertificateDomainValidationsReturnsEveryEmailAddress() {
        String arn = request("emails-it.example.com", ",\"ValidationMethod\":\"EMAIL\"");

        acm("ListCertificateDomainValidations", "{\"CertificateArn\":\"" + arn + "\"}")
            .statusCode(200)
            .body("DomainValidationSummaryList[0].ActiveValidationConfiguration.ValidationChallenge"
                + ".EmailValidationChallenge.ValidationEmails.size()", equalTo(5));
    }
}
