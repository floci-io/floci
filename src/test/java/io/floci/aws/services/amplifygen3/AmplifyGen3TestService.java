package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.amplify.AmplifyDomainStore;
import io.floci.aws.services.amplify.AmplifyTestServices;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.amplify.DomainDns;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dsql.DsqlService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.route53.Route53Service;
import io.floci.aws.services.s3.S3Service;

import java.time.Clock;

import static org.mockito.Mockito.mock;

/** Gen 3's own services on in-memory storage. */
public record AmplifyGen3TestService(AmplifyGen3Service gen3, Gen3Domains domains, Gen3DeploymentStore deployments,
                                     Gen3DomainStore store, AccountAwareStorageBackend<Gen3Domain> stored,
                                     Route53Service route53, AmplifyDomainStore hosting, AcmService acm,
                                     Gen3AccessStore access, Gen3ConnectStore connect,
                                     Gen3GitConnections git) {

    public static AmplifyGen3Service create(String account, String region, CloudWatchLogsService logs, Clock clock) {
        return create(account, region, logs, clock, 0).gen3();
    }

    /** @param validationWait the seconds the wait for records Floci cannot see takes, negative for never */
    public static AmplifyGen3TestService create(String account, String region, CloudWatchLogsService logs, Clock clock,
                                                int validationWait) {
        RegionResolver regions = new RegionResolver(region, account);
        Route53Service route53 = AmplifyTestServices.route53(account, regions);
        AcmService acm = AmplifyTestServices.acm();
        Gen3DeploymentStore deployments = new Gen3DeploymentStore(AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), AccountAwareStorageBackend.inMemory(account),
                mock(Gen3BranchStore.class), mock(S3Service.class), mock(BuildContainers.class),
                mock(Gen3Servers.class));
        AccountAwareStorageBackend<Gen3Domain> stored = AccountAwareStorageBackend.inMemory(account);
        Gen3DomainStore store = new Gen3DomainStore(stored, deployments, new DomainDns(route53, validationWait, clock),
                clock);
        Gen3AccessStore access = new Gen3AccessStore(AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account));
        Gen3ConnectStore connect = new Gen3ConnectStore(AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), AccountAwareStorageBackend.inMemory(account));
        Gen3GitConnections git = mock(Gen3GitConnections.class);
        AmplifyGen3Service gen3 = new AmplifyGen3Service(AccountAwareStorageBackend.inMemory(account), deployments,
                store, access, connect, git, logs, regions, clock);
        AmplifyDomainStore hosting = mock(AmplifyDomainStore.class);
        return new AmplifyGen3TestService(gen3, new Gen3Domains(gen3, deployments, store, hosting, acm,
                mock(TlsCertificateManager.class), regions, JacksonConfig.jsonMapper()), deployments, store, stored,
                route53, hosting, acm, access, connect, git);
    }

    /** Creates the app {@code shop} with a production and a preview environment. */
    public static void createShop(AmplifyGen3Service gen3, String region) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":"
                + "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/site\"}}";
        gen3.createApp(JacksonConfig.jsonMapper().readTree("{\"AppName\":\"shop\","
                + "\"DefaultEnvironmentsConfiguration\":[" + environment.formatted("PRODUCTION") + ","
                + environment.formatted("PREVIEW") + "]}"), region);
    }

    /** The integrations of these services, with the resources they look for in the ones given. */
    public Gen3Integrations integrations(S3Service s3, DsqlService dsql, BedrockService bedrock,
                                         RegionResolver regions, Clock clock) {
        return new Gen3Integrations(gen3, connect, s3, dsql, bedrock, regions, JacksonConfig.jsonMapper(), clock);
    }

    public Gen3NetworkConnectors connectors(Ec2Service ec2, ServiceRoleAuthorizer roles, RegionResolver regions,
                                            Clock clock) {
        return new Gen3NetworkConnectors(gen3, connect, ec2, roles, regions, JacksonConfig.jsonMapper(), clock);
    }
}
