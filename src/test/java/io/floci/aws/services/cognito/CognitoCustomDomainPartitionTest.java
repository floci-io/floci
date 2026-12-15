package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * User pool custom domains are not available in AWS GovCloud (US), the AWS European Sovereign
 * Cloud or the China Regions, so one cannot be created or configured there, while a prefix domain
 * works in every partition.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoCustomDomainPartitionTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CUSTOM_DOMAIN = "auth.example.com";
    private static final Map<String, Object> CUSTOM =
            Map.of("CertificateArn", "arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/abc");

    private final AcmService acmService = mock(AcmService.class);

    private CognitoService serviceIn(String region) {
        CognitoCertificateStubs.everyCertificateIsIssued(acmService);
        return new CognitoService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                "http://localhost:4566", new RegionResolver(region, ACCOUNT), null, acmService, null, null, null);
    }

    private static String createPool(CognitoService service, String region) {
        return service.createUserPool(Map.of("PoolName", "domain-pool"), region).getId();
    }

    private static void assertRefused(AwsException error, String region) {
        assertEquals("InvalidParameterException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertThat(error.getMessage(),
                containsString("not available in partition " + AwsRegions.partitionFor(region)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-gov-west-1", "us-gov-east-1", "eusc-de-east-1", "cn-north-1", "cn-northwest-1"})
    void aCustomDomainIsRefusedInGovCloudEuscAndChina(String region) {
        CognitoService service = serviceIn(region);
        String poolId = createPool(service, region);

        AwsException error = assertThrows(AwsException.class,
                () -> service.createUserPoolDomain(CUSTOM_DOMAIN, poolId, CUSTOM, null));

        assertRefused(error, region);
        assertTrue(service.findCustomDomain(CUSTOM_DOMAIN).isEmpty());
        // Refused before the certificate is looked at.
        verifyNoInteractions(acmService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-gov-west-1", "us-gov-east-1", "eusc-de-east-1", "cn-north-1"})
    void aPrefixDomainCannotBeGivenACustomDomainConfigInGovCloudEuscOrChina(String region) {
        CognitoService service = serviceIn(region);
        String poolId = createPool(service, region);
        service.createUserPoolDomain("only-prefix", poolId, null, null);

        AwsException error = assertThrows(AwsException.class,
                () -> service.updateUserPoolDomain("only-prefix", poolId, CUSTOM, null));

        assertRefused(error, region);
        verifyNoInteractions(acmService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1", "us-gov-east-1", "eusc-de-east-1", "cn-north-1"})
    void aPrefixDomainIsAcceptedAndUpdatedInEveryPartition(String region) {
        CognitoService service = serviceIn(region);
        String poolId = createPool(service, region);

        UserPoolDomain created = service.createUserPoolDomain("my-prefix", poolId, null, 1);
        assertFalse(created.isCustomDomain());

        UserPoolDomain updated = service.updateUserPoolDomain("my-prefix", poolId, null, 2);
        assertEquals(2, updated.getManagedLoginVersion());
    }

    @Test
    void aCustomDomainIsAcceptedInTheCommercialPartition() {
        CognitoService service = serviceIn("us-east-1");
        String poolId = createPool(service, "us-east-1");

        UserPoolDomain created = service.createUserPoolDomain(CUSTOM_DOMAIN, poolId, CUSTOM, null);
        assertTrue(created.isCustomDomain());
        assertThat(created.getCloudFrontDistribution(), matchesPattern("d[0-9a-f]{13}\\.cloudfront\\.net"));

        Map<String, Object> replacement =
                Map.of("CertificateArn", "arn:aws:acm:us-east-1:" + ACCOUNT + ":certificate/def");
        UserPoolDomain updated = service.updateUserPoolDomain(CUSTOM_DOMAIN, poolId, replacement, null);
        assertEquals(replacement.get("CertificateArn"), updated.getCertificateArn());
    }

    /**
     * The certificate of a custom domain lives in the global Region of the pool's partition, wherever
     * in the partition the pool is: us-east-1 in aws, us-iso-east-1 in aws-iso, the one partition
     * besides the commercial one where Floci serves custom domains and CloudFront's Region differs
     * from us-east-1.
     */
    @ParameterizedTest
    @CsvSource({
            "us-east-1,     arn:aws:acm:us-east-1:000000000000:certificate/abc,         us-east-1",
            "eu-west-1,     arn:aws:acm:us-east-1:000000000000:certificate/abc,         us-east-1",
            "us-iso-east-1, arn:aws-iso:acm:us-iso-east-1:000000000000:certificate/abc, us-iso-east-1",
            "us-iso-west-1, arn:aws-iso:acm:us-iso-east-1:000000000000:certificate/abc, us-iso-east-1"})
    void aCertificateInThePartitionsGlobalRegionIsAccepted(String region, String certificateArn, String globalRegion) {
        CognitoService service = serviceIn(region);
        when(acmService.describeCertificate(certificateArn, globalRegion))
                .thenReturn(CognitoCertificateStubs.issuedCertificate(certificateArn));
        String poolId = createPool(service, region);

        UserPoolDomain created = service.createUserPoolDomain(
                CUSTOM_DOMAIN, poolId, Map.of("CertificateArn", certificateArn), null);

        assertEquals(certificateArn, created.getCertificateArn());
        verify(acmService).addInUseBy(eq(certificateArn), anyString(), eq(globalRegion));
    }

    @ParameterizedTest
    @CsvSource({
            "us-east-1,     arn:aws:acm:us-west-2:000000000000:certificate/abc",
            "eu-west-1,     arn:aws:acm:eu-west-1:000000000000:certificate/abc",
            "us-iso-east-1, arn:aws-iso:acm:us-iso-west-1:000000000000:certificate/abc",
            "us-iso-west-1, arn:aws-iso:acm:us-iso-west-1:000000000000:certificate/abc",
            "us-iso-east-1, arn:aws-iso:acm:us-east-1:000000000000:certificate/abc"})
    void aCertificateOutsideThePartitionsGlobalRegionIsRefused(String region, String certificateArn) {
        CognitoService service = serviceIn(region);
        String poolId = createPool(service, region);

        AwsException error = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                CUSTOM_DOMAIN, poolId, Map.of("CertificateArn", certificateArn), null));

        assertEquals("InvalidParameterException", error.getErrorCode());
        assertThat(error.getMessage(), containsString("isn't in us-east-1 region"));
        assertTrue(service.findCustomDomain(CUSTOM_DOMAIN).isEmpty());
        verify(acmService, never()).describeCertificate(anyString(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws-cn:acm:us-east-1:000000000000:certificate/abc",
            "arn:aws:acm:us-east-1:111111111111:certificate/abc"})
    void aCertificateFromAnotherPartitionOrAccountIsRefused(String certificateArn) {
        CognitoService service = serviceIn("us-east-1");
        String poolId = createPool(service, "us-east-1");

        AwsException error = assertThrows(AwsException.class, () -> service.createUserPoolDomain(
                CUSTOM_DOMAIN, poolId, Map.of("CertificateArn", certificateArn), null));

        assertEquals("InvalidParameterException", error.getErrorCode());
        assertThat(error.getMessage(), containsString("SSL certificate doesn't exist"));
        assertTrue(service.findCustomDomain(CUSTOM_DOMAIN).isEmpty());
    }
}
