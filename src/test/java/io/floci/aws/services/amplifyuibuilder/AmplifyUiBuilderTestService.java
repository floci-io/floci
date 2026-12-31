package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;

import java.time.Clock;

/** UI Builder's own service on in-memory storage, for the tests of other packages. */
public final class AmplifyUiBuilderTestService {

    private AmplifyUiBuilderTestService() {
    }

    public static AmplifyUiBuilderService create(String account, String region, Clock clock) {
        return new AmplifyUiBuilderService(AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), new RegionResolver(region, account), clock);
    }
}
