package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acm.AcmClient;
import software.amazon.awssdk.services.acm.model.ResourceInUseException;
import software.amazon.awssdk.services.acm.model.ValidationMethod;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.EndpointType;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.DomainNameConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An ACM certificate a custom domain name serves is in use: ACM lists the domain in
 * {@code InUseBy} and refuses {@code DeleteCertificate} until the domain stops serving it.
 */
@QuarkusTest
class ApiGatewayDomainAcmCertificateIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private AcmClient acm;
    private ApiGatewayClient apigateway;
    private ApiGatewayV2Client apigatewayV2;
    private final List<String> domains = new ArrayList<>();
    private final List<String> certificates = new ArrayList<>();

    @BeforeEach
    void createClients() {
        acm = AwsTestClients.create(AcmClient.builder(), ACCOUNT, Region.US_EAST_1);
        // UpdateDomainName is a PATCH, which the URL connection client cannot send.
        apigateway = AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, Region.US_EAST_1,
                Apache5HttpClient.builder());
        apigatewayV2 = AwsTestClients.create(ApiGatewayV2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void cleanUp() {
        for (String domain : domains) {
            try {
                apigateway.deleteDomainName(b -> b.domainName(domain));
            } catch (RuntimeException expected) {
                // The test already deleted it.
            }
        }
        for (String certificateArn : certificates) {
            try {
                acm.deleteCertificate(b -> b.certificateArn(certificateArn));
            } catch (RuntimeException expected) {
                // The test already deleted it.
            }
        }
        acm.close();
        apigateway.close();
        apigatewayV2.close();
    }

    @Test
    void edgeDomainHoldsItsCertificateUntilTheDomainIsDeleted() {
        String domain = domainName("edge");
        String certificateArn = requestCertificate(domain);
        apigateway.createDomainName(b -> b.domainName(domain).certificateArn(certificateArn)
                .endpointConfiguration(c -> c.types(EndpointType.EDGE)));

        assertHeldBy(certificateArn, domain);

        apigateway.deleteDomainName(b -> b.domainName(domain));
        assertThat(acm.describeCertificate(b -> b.certificateArn(certificateArn)).certificate().inUseBy(), empty());
        acm.deleteCertificate(b -> b.certificateArn(certificateArn));
    }

    @Test
    void regionalDomainReleasesItsCertificateWhenItSwitchesToAnother() {
        String domain = domainName("regional");
        String first = requestCertificate(domain);
        String second = requestCertificate(domain);
        apigateway.createDomainName(b -> b.domainName(domain).regionalCertificateArn(first)
                .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));

        assertHeldBy(first, domain);

        apigateway.updateDomainName(b -> b.domainName(domain).patchOperations(
                p -> p.op(Op.REPLACE).path("/regionalCertificateArn").value(second)));

        acm.deleteCertificate(b -> b.certificateArn(first));
        assertHeldBy(second, domain);
    }

    @Test
    void domainMovedToEdgeReleasesItsRegionalCertificate() {
        String domain = domainName("migrate");
        String regional = requestCertificate(domain);
        String edge = requestCertificate(domain);
        apigateway.createDomainName(b -> b.domainName(domain).regionalCertificateArn(regional)
                .endpointConfiguration(c -> c.types(EndpointType.REGIONAL)));

        apigateway.updateDomainName(b -> b.domainName(domain).patchOperations(
                p -> p.op(Op.REPLACE).path("/endpointConfiguration/types/REGIONAL").value("EDGE"),
                p -> p.op(Op.REPLACE).path("/certificateArn").value(edge)));

        acm.deleteCertificate(b -> b.certificateArn(regional));
        assertHeldBy(edge, domain);
    }

    @Test
    void v2DomainHoldsItsCertificateUntilTheDomainIsDeleted() {
        String domain = domainName("v2");
        String certificateArn = requestCertificate(domain);
        apigatewayV2.createDomainName(b -> b.domainName(domain).domainNameConfigurations(
                DomainNameConfiguration.builder().certificateArn(certificateArn)
                        .endpointType("REGIONAL").securityPolicy("TLS_1_2").build()));

        assertHeldBy(certificateArn, domain);

        apigatewayV2.deleteDomainName(b -> b.domainName(domain));
        acm.deleteCertificate(b -> b.certificateArn(certificateArn));
    }

    private void assertHeldBy(String certificateArn, String domain) {
        assertThat(acm.describeCertificate(b -> b.certificateArn(certificateArn)).certificate().inUseBy(),
                contains("arn:aws:apigateway:us-east-1::/domainnames/" + domain));
        assertThrows(ResourceInUseException.class,
                () -> acm.deleteCertificate(b -> b.certificateArn(certificateArn)));
    }

    private String domainName(String kind) {
        String domain = kind + "-" + UUID.randomUUID().toString().substring(0, 8) + ".apigw-acm-it.example.com";
        domains.add(domain);
        return domain;
    }

    private String requestCertificate(String domain) {
        String certificateArn = acm.requestCertificate(b -> b.domainName(domain)
                .validationMethod(ValidationMethod.DNS)).certificateArn();
        certificates.add(certificateArn);
        return certificateArn;
    }
}
