package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.testing.MutableClock;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Amplify's own services on in-memory storage, for the tests of other packages. */
public record AmplifyTestServices(AmplifyService amplify, AmplifyDomainService domains) {

    /** What lets every service act on every resource. */
    public static ServiceCallAuthorizer allowing() {
        ServiceCallAuthorizer authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Decision.ALLOW);
        return authorizer;
    }

    /** ACM with a record to validate each name by. */
    public static AcmService acm() {
        AcmService acm = mock(AcmService.class);
        when(acm.dnsValidationRecord(anyString())).thenAnswer(call ->
                new ResourceRecord("_abc." + call.getArgument(0) + ".", "CNAME", "_def.acm-validations.aws."));
        return acm;
    }

    /** Route 53 on in-memory storage. */
    public static Route53Service route53(String account, RegionResolver regions) {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(account));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(account);
        when(config.services().route53().defaultNameserver1()).thenReturn(Optional.empty());
        when(config.services().route53().defaultNameserver2()).thenReturn(Optional.empty());
        when(config.services().route53().defaultNameserver3()).thenReturn(Optional.empty());
        when(config.services().route53().defaultNameserver4()).thenReturn(Optional.empty());
        return new Route53Service(storage, config, regions, mock(Ec2Service.class));
    }

    /** @param validationWait the seconds ACM takes to validate a certificate, negative for never */
    public static AmplifyTestServices create(String account, String region, int validationWait) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudfront().domainSuffix()).thenReturn(Optional.empty());
        AcmService acm = acm();
        RegionResolver regions = new RegionResolver(region, account);
        Route53Service route53 = route53(account, regions);
        AmplifyDomainStore store = new AmplifyDomainStore(AccountAwareStorageBackend.inMemory(account),
                host -> false, route53, validationWait, new MutableClock());
        AmplifyService amplify = new AmplifyService(AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account),
                new AmplifyJobStore(AccountAwareStorageBackend.inMemory(account), mock(S3Service.class), regions,
                        mock(AmplifyBuilder.class), mock(AmplifyCompute.class)),
                new AmplifyVisits(), store, regions, mock(TlsCertificateManager.class), mock(WafV2Service.class),
                mock(RoleCredentials.class));
        return new AmplifyTestServices(amplify, new AmplifyDomainService(amplify, store, acm, regions, config));
    }
}
