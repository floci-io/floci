package io.floci.aws.services.acm;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.CertificateStatus;
import software.amazon.awssdk.services.acm.model.ListCertificateDomainValidationsResponse;
import software.amazon.awssdk.services.acm.model.ResourceNotFoundException;
import software.amazon.awssdk.services.acm.model.SearchCertificatesResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The wire behaviour of {@link AcmPendingValidationIntegrationTest}, seen through the AWS SDK client. */
@QuarkusTest
@TestProfile(AcmPendingValidationSdkIntegrationTest.PendingProfile.class)
class AcmPendingValidationSdkIntegrationTest {

    public static class PendingProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.acm.validation-wait-seconds", "-1");
        }
    }

    private static AcmClient client() {
        return AwsTestClients.create(AcmClient.builder(), "test", Region.US_EAST_1);
    }

    @Test
    void listCertificateDomainValidationsReportsEachNameAndPages() {
        try (AcmClient client = client()) {
            String arn = client.requestCertificate(r -> r.domainName("sdk-lcdv.example.com")
                .subjectAlternativeNames("www.sdk-lcdv.example.com", "api.sdk-lcdv.example.com")).certificateArn();

            ListCertificateDomainValidationsResponse all =
                client.listCertificateDomainValidations(r -> r.certificateArn(arn));
            assertEquals(3, all.domainValidationSummaryList().size());
            assertEquals("PENDING_VALIDATION", all.domainValidationSummaryList().get(0)
                .activeValidationConfiguration().validationStatusAsString());

            ListCertificateDomainValidationsResponse page =
                client.listCertificateDomainValidations(r -> r.certificateArn(arn).maxItems(2));
            assertEquals(2, page.domainValidationSummaryList().size());
            ListCertificateDomainValidationsResponse rest = client.listCertificateDomainValidations(
                r -> r.certificateArn(arn).nextToken(page.nextToken()));
            assertEquals(1, rest.domainValidationSummaryList().size());
            assertNull(rest.nextToken());
        }
    }

    @Test
    void searchCertificatesFiltersByArnAndStatusAndSeesDeletion() {
        try (AcmClient client = client()) {
            String arn = client.requestCertificate(r -> r.domainName("sdk-search.example.com")).certificateArn();

            SearchCertificatesResponse found = client.searchCertificates(r -> r.filterStatement(f -> f
                .filter(x -> x.certificateArn(arn))));
            assertEquals(1, found.results().size());
            assertEquals(CertificateStatus.PENDING_VALIDATION,
                found.results().get(0).certificateMetadata().acmCertificateMetadata().status());

            SearchCertificatesResponse issued = client.searchCertificates(r -> r.filterStatement(f -> f
                .and(a -> a.filter(x -> x.certificateArn(arn)),
                     a -> a.filter(x -> x.acmCertificateMetadataFilter(m -> m.status("ISSUED"))))));
            assertTrue(issued.results().isEmpty());

            client.deleteCertificate(r -> r.certificateArn(arn));
            assertTrue(client.searchCertificates(r -> r.filterStatement(f -> f
                .filter(x -> x.certificateArn(arn)))).results().isEmpty());
        }
    }

    @Test
    void describeCertificateOfADeletedCertificateIsResourceNotFound() {
        try (AcmClient client = client()) {
            String arn = client.requestCertificate(r -> r.domainName("sdk-gone.example.com")).certificateArn();
            client.deleteCertificate(r -> r.certificateArn(arn));

            ResourceNotFoundException e = assertThrows(ResourceNotFoundException.class,
                () -> client.describeCertificate(r -> r.certificateArn(arn)));
            assertEquals(400, e.statusCode());
            assertEquals("Could not find certificate " + arn + ".", e.awsErrorDetails().errorMessage());
        }
    }
}
