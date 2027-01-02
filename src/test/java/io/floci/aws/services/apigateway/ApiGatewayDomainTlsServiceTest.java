package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.CustomDomain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * The contract between CreateDomainName and the TLS certificate manager: the exact domain name
 * is handed over once, after the domain is stored and with no service lock held, and never for a
 * request AWS would reject. Later operations on the domain do not register anything again.
 */
class ApiGatewayDomainTlsServiceTest {

    private static final String REGION = "us-east-1";
    private static final String CERTIFICATE_ARN = "arn:aws:acm:us-east-1:000000000000:certificate/abc";

    private TlsCertificateManager certificateManager;
    private ApiGatewayService service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        certificateManager = mock(TlsCertificateManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudfront().domainSuffix()).thenReturn(Optional.empty());
        service = new ApiGatewayService(storageFactory, config, certificateManager,
                new RegionResolver(REGION, "000000000000"));
    }

    private static Map<String, Object> regional(String domain) {
        return Map.of("domainName", domain, "regionalCertificateArn", CERTIFICATE_ARN,
                "endpointConfiguration", Map.of("types", List.of("REGIONAL")));
    }

    @Test
    void createHandsTheExactDomainNameOverOnce() {
        service.createDomainName(REGION, regional("api.dev.localhost.floci.io"));

        verify(certificateManager).ensureHost("api.dev.localhost.floci.io");
        verifyNoMoreInteractions(certificateManager);
    }

    @Test
    void wildcardDomainIsHandedOverAsApiGatewaySpellsIt() {
        service.createDomainName(REGION, regional("*.dev.localhost.floci.io"));

        verify(certificateManager).ensureHost("*.dev.localhost.floci.io");
    }

    @Test
    void edgeDomainIsHandedOverToo() {
        service.createDomainName(REGION, Map.of("domainName", "edge.dev.localhost.floci.io",
                "certificateArn", CERTIFICATE_ARN, "endpointConfiguration", Map.of("types", List.of("EDGE"))));

        verify(certificateManager).ensureHost("edge.dev.localhost.floci.io");
    }

    @Test
    void domainIsStoredBeforeTheCertificateIsExtended() {
        doAnswer(invocation -> {
            assertNotNull(service.getDomainName(REGION, "api.dev.localhost.floci.io"),
                    "GetDomainName must already find the domain while the certificate reloads");
            return null;
        }).when(certificateManager).ensureHost(anyString());

        service.createDomainName(REGION, regional("api.dev.localhost.floci.io"));

        verify(certificateManager).ensureHost("api.dev.localhost.floci.io");
    }

    @Test
    void duplicateNameIsRejectedBeforeTheHook() {
        service.createDomainName(REGION, regional("api.dev.localhost.floci.io"));

        AwsException failure = assertThrows(AwsException.class,
                () -> service.createDomainName("eu-west-1", regional("api.dev.localhost.floci.io")));

        assertEquals("BadRequestException", failure.getErrorCode());
        verify(certificateManager).ensureHost("api.dev.localhost.floci.io");
        verifyNoMoreInteractions(certificateManager);
    }

    @Test
    void privateDomainWithCertificateCanBeReadBack() {
        String name = "api.example.internal";
        service.createDomainName(REGION, Map.of(
                "domainName", name, "certificateArn", CERTIFICATE_ARN, "securityPolicy", "TLS_1_2",
                "endpointConfiguration", Map.of("types", List.of("PRIVATE"))));

        CustomDomain stored = service.getDomainName(REGION, name);
        assertEquals("PRIVATE", stored.getEndpointConfigurationType());
        assertEquals(CERTIFICATE_ARN, stored.getCertificateArn());
        assertEquals("TLS_1_2", stored.getSecurityPolicy());
        assertNotNull(stored.getDomainNameId());
        assertEquals("arn:aws:apigateway:us-east-1:000000000000:/domainnames/" + name + "+" + stored.getDomainNameId(),
                service.domainNameArn(REGION, stored));
        assertNull(service.findDomainByHost(name));
        assertNull(service.findDomainByHost(name + ".regional.local"));
        verify(certificateManager).ensureHost(name);
    }

    @Test
    void privateHostResolvesOnlyWhileAnAssociationExistsAndNeverThroughARegionalAlias() {
        String name = "associated.example.internal";
        CustomDomain domain = service.createDomainName(REGION, Map.of(
                "domainName", name, "certificateArn", CERTIFICATE_ARN,
                "endpointConfiguration", Map.of("types", List.of("PRIVATE"))));
        String arn = service.domainNameArn(REGION, domain);
        Map<String, Object> input = Map.of("accessAssociationSourceType", "VPCE",
                "domainNameArn", arn, "accessAssociationSource", "vpce-abc123");
        assertNull(service.findDomainByHost(name));
        String link = service.createAccessAssociation(REGION, input).domainNameAccessAssociationArn();
        assertEquals(name, service.findDomainByHost(name).domainName());
        assertNull(service.findDomainByHost(name + ".regional.local"));
        assertEquals(409, assertThrows(AwsException.class, () -> service.createAccessAssociation(REGION, input))
                .getHttpStatus());
        assertThrows(AwsException.class, () -> service.deleteAccessAssociation(REGION, link, arn + "wrong"));
        assertNotNull(service.findDomainByHost(name));
        service.deleteAccessAssociation(REGION, link, arn);
        assertNull(service.findDomainByHost(name));
    }

    @Test
    void stalePrivateDomainIdCannotReadPatchOrDeleteItsReplacement() {
        String name = "private.example.internal";
        Map<String, Object> request = Map.<String, Object>of("domainName", name, "certificateArn", CERTIFICATE_ARN,
                "endpointConfiguration", Map.of("types", List.of("PRIVATE")));
        String oldId = service.createDomainName(REGION, request).getDomainNameId();
        service.deleteDomainName(REGION, name, oldId);
        String currentId = service.createDomainName(REGION, request).getDomainNameId();

        assertThrows(AwsException.class, () -> service.getDomainName(REGION, name, oldId));
        assertThrows(AwsException.class, () -> service.updateDomainName(REGION, name, oldId,
                List.of(Map.of("op", "replace", "path", "/certificateArn", "value", CERTIFICATE_ARN + "2"))));
        assertThrows(AwsException.class, () -> service.deleteDomainName(REGION, name, oldId));
        assertEquals(CERTIFICATE_ARN, service.getDomainName(REGION, name, currentId).getCertificateArn());
    }

    @Test
    void privateMappingPreventsChangingTargetToRegional() {
        String name = "private.example.internal";
        Map<String, Object> endpoint = Map.of("types", List.of("PRIVATE"));
        service.createDomainName(REGION, Map.of("domainName", name, "certificateArn", CERTIFICATE_ARN,
                "endpointConfiguration", endpoint));
        String api = service.createRestApi(REGION, Map.of("name", "target", "endpointConfiguration", endpoint)).getId();
        service.createDeployment(REGION, api, Map.of("stageName", "prod"));
        service.createBasePathMapping(REGION, name, Map.of("restApiId", api, "stage", "prod"));
        assertThrows(AwsException.class, () -> service.updateRestApi(REGION, api, List.of(Map.of(
                "op", "replace", "path", "/endpointConfiguration/types/PRIVATE", "value", "REGIONAL"))));
        assertEquals("PRIVATE", service.getRestApi(REGION, api).getEndpointConfiguration().getTypes().getFirst().name());
    }

    @Test
    void mappingOnlyDomainsRejectRulesAndRulesOnlyDomainsRejectMappings() {
        String name = "mode.example.com";
        service.createDomainName(REGION, regional(name));
        String api = service.createRestApi(REGION, Map.of("name", "target")).getId();
        service.createDeployment(REGION, api, Map.of("stageName", "prod"));
        Map<String, Object> rule = Map.of("priority", 1, "conditions", List.of(),
                "actions", List.of(Map.of("invokeApi", Map.of("apiId", api, "stage", "prod"))));
        assertThrows(AwsException.class, () -> service.putRoutingRule(REGION, name, null, null, rule));
        service.updateV2DomainName(REGION, name, Map.of("routingMode", "ROUTING_RULE_ONLY"));
        assertThrows(AwsException.class, () -> service.createBasePathMapping(REGION, name,
                Map.of("restApiId", api, "stage", "prod")));
        assertThrows(AwsException.class, () -> service.createApiMapping(REGION, name, "items", api, "prod"));
    }

    @Test
    void privateDomainWithoutCertificateIsRejectedBeforeTheHook() {
        assertThrows(AwsException.class, () -> service.createDomainName(REGION, Map.of(
                "domainName", "private.dev.localhost.floci.io",
                "endpointConfiguration", Map.of("types", List.of("PRIVATE")))));

        verifyNoInteractions(certificateManager);
    }

    @Test
    void laterOperationsOnTheDomainRegisterNothingAgain() {
        service.createDomainName(REGION, regional("api.dev.localhost.floci.io"));

        service.updateDomainName(REGION, "api.dev.localhost.floci.io",
                List.of(Map.of("op", "replace", "path", "/securityPolicy", "value", "TLS_1_0")));
        service.getDomainName(REGION, "api.dev.localhost.floci.io");
        service.deleteDomainName(REGION, "api.dev.localhost.floci.io");

        verify(certificateManager).ensureHost("api.dev.localhost.floci.io");
        verifyNoMoreInteractions(certificateManager);
    }

    /**
     * The reissue blocks until the HTTPS listener has switched certificates. A second create that
     * arrives meanwhile must not queue behind it, so the hook runs outside the uniqueness lock.
     */
    @Test
    void noServiceLockIsHeldWhileTheCertificateReloads() throws Exception {
        AtomicBoolean nested = new AtomicBoolean();
        Thread[] concurrent = new Thread[1];
        doAnswer(invocation -> {
            if (nested.compareAndSet(false, true)) {
                concurrent[0] = new Thread(() -> service.createDomainName(REGION, regional("other.dev.localhost.floci.io")));
                concurrent[0].start();
                concurrent[0].join(5000);
                assertFalse(concurrent[0].isAlive(), "a create must not wait for another create's TLS reload");
            }
            return null;
        }).when(certificateManager).ensureHost(anyString());

        service.createDomainName(REGION, regional("api.dev.localhost.floci.io"));

        verify(certificateManager).ensureHost("api.dev.localhost.floci.io");
        verify(certificateManager).ensureHost("other.dev.localhost.floci.io");
        assertNotNull(service.getDomainName(REGION, "other.dev.localhost.floci.io"));
    }
}
