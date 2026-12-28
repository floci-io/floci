package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.amplify.BuildContainers;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.s3.S3Service;

import java.time.Clock;

import static org.mockito.Mockito.mock;

/** Gen 3's own service on in-memory storage, for the tests of other packages. */
public final class AmplifyGen3TestService {

    private AmplifyGen3TestService() {
    }

    public static AmplifyGen3Service create(String account, String region, CloudWatchLogsService logs, Clock clock) {
        return new AmplifyGen3Service(AccountAwareStorageBackend.inMemory(account),
                new Gen3DeploymentStore(AccountAwareStorageBackend.inMemory(account),
                        AccountAwareStorageBackend.inMemory(account), mock(S3Service.class),
                        mock(BuildContainers.class), mock(Gen3Servers.class)), logs,
                new RegionResolver(region, account), clock);
    }
}
