package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import tools.jackson.databind.ObjectMapper;

import static org.mockito.Mockito.mock;

/** Shared in-memory handler fixture for CloudWatch Logs tests. */
final class CloudWatchLogsHandlerTestSupport {

    static final String REGION = "us-east-1";
    static final String ACCOUNT = "000000000000";
    static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private CloudWatchLogsHandlerTestSupport() {
    }

    static Fixture create() {
        return create(new InMemoryStorage<>());
    }

    static Fixture create(StorageBackend<String, LogGroup> groupStore) {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        CloudWatchLogsService service = new CloudWatchLogsService(
                groupStore,
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                10_000,
                resolver
        );
        CloudWatchLogsHandler handler = new CloudWatchLogsHandler(
                service,
                new CloudWatchLogsCrossAccountService(
                        new InMemoryStorage<>(), new InMemoryStorage<>(), resolver, MAPPER),
                new CloudWatchLogsMetricFilterService(service, mock(CloudWatchMetricsService.class), resolver),
                MAPPER
        );
        return new Fixture(service, handler, MAPPER);
    }

    record Fixture(CloudWatchLogsService service, CloudWatchLogsHandler handler, ObjectMapper mapper) {
    }
}
