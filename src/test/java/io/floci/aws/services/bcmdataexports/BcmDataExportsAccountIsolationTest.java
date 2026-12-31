package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.bcmdataexports.model.DataQuery;
import io.floci.aws.services.bcmdataexports.model.DestinationConfiguration;
import io.floci.aws.services.bcmdataexports.model.Export;
import io.floci.aws.services.bcmdataexports.model.ExportExecution;
import io.floci.aws.services.bcmdataexports.model.RefreshCadence;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Pure unit test that simulates two distinct accounts owning BCM exports and
 * asserts {@link BcmDataExportsService#listAllExportsByAccount} surfaces both
 * — necessary for the daily emission scheduler to emit for accounts other
 * than the default.
 */
class BcmDataExportsAccountIsolationTest {

    @Test
    void listAllExportsByAccount_returnsEntriesFromEveryAccount() {
        InMemoryStorage<String, Export> rawExports = new InMemoryStorage<>();
        InMemoryStorage<String, ExportExecution> rawExecutions = new InMemoryStorage<>();
        AccountAwareStorageBackend<Export> exportStore =
                new AccountAwareStorageBackend<>(rawExports, null, "000000000000");
        AccountAwareStorageBackend<ExportExecution> executionStore =
                new AccountAwareStorageBackend<>(rawExecutions, null, "000000000000");

        exportStore.putForAccount("111111111111",
                "arn:aws:bcm-data-exports:us-east-1:111111111111:export/alpha",
                exportNamed("alpha", "111111111111"));
        exportStore.putForAccount("222222222222",
                "arn:aws:bcm-data-exports:us-east-1:222222222222:export/bravo",
                exportNamed("bravo", "222222222222"));

        BcmDataExportsService service = new BcmDataExportsService(exportStore, executionStore,
                new RegionResolver("us-east-1", "000000000000"));

        Map<String, List<Export>> grouped = service.listAllExportsByAccount();
        assertThat(grouped, hasKey("111111111111"));
        assertThat(grouped, hasKey("222222222222"));
        assertThat(grouped.get("111111111111").stream().map(Export::getName).toList(),
                containsInAnyOrder("alpha"));
        assertThat(grouped.get("222222222222").stream().map(Export::getName).toList(),
                containsInAnyOrder("bravo"));
    }

    @Test
    void recordExecution_landsInRequestedAccountPartition() {
        InMemoryStorage<String, Export> rawExports = new InMemoryStorage<>();
        InMemoryStorage<String, ExportExecution> rawExecutions = new InMemoryStorage<>();
        AccountAwareStorageBackend<Export> exportStore =
                new AccountAwareStorageBackend<>(rawExports, null, "000000000000");
        AccountAwareStorageBackend<ExportExecution> executionStore =
                new AccountAwareStorageBackend<>(rawExecutions, null, "000000000000");

        BcmDataExportsService service = new BcmDataExportsService(exportStore, executionStore,
                new RegionResolver("us-east-1", "000000000000"));

        ExportExecution exec = service.recordExecution("777777777777",
                "arn:aws:bcm-data-exports:us-east-1:777777777777:export/x", "SCHEDULE");

        // Looking up via the same account should find it.
        ExportExecution roundtrip = executionStore.getForAccount("777777777777",
                "arn:aws:bcm-data-exports:us-east-1:777777777777:export/x::"
                        + exec.getExecutionId()).orElseThrow();
        assertThat(roundtrip.getCreatedBy(), equalTo("SCHEDULE"));
    }

    /** The export's ARN and its owner name the one account the create ran in, not the deployment default. */
    @Test
    void createExport_mintsTheArnInTheAccountThatOwnsTheExport() {
        AccountAwareStorageBackend<Export> exportStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111");
        AccountAwareStorageBackend<ExportExecution> executionStore =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, "111111111111");
        RegionResolver resolver = spy(new RegionResolver("us-east-1", "111111111111"));
        when(resolver.getAccountId()).thenReturn("222222222222");
        BcmDataExportsService service = new BcmDataExportsService(exportStore, executionStore, resolver);

        Export created = service.createExport(validExport("alpha"), null, "us-east-1");

        AwsArnUtils.Arn arn = AwsArnUtils.parse(created.getExportArn());
        assertThat(arn.accountId(), equalTo("222222222222"));
        assertThat(created.getOwnerAccountId(), equalTo(arn.accountId()));
        assertThat(arn.region(), equalTo("us-east-1"));
        assertThat(arn.resource(), equalTo("export/alpha"));
    }

    private static Export validExport(String name) {
        DataQuery query = new DataQuery();
        query.setQueryStatement("SELECT 1");
        DestinationConfiguration.S3Destination s3 = new DestinationConfiguration.S3Destination();
        s3.setS3Bucket("exports-bucket");
        s3.setS3Region("us-east-1");
        DestinationConfiguration destination = new DestinationConfiguration();
        destination.setS3Destination(s3);
        RefreshCadence cadence = new RefreshCadence();
        cadence.setFrequency("SYNCHRONOUS");
        Export export = new Export();
        export.setName(name);
        export.setDataQuery(query);
        export.setDestinationConfigurations(destination);
        export.setRefreshCadence(cadence);
        return export;
    }

    private static Export exportNamed(String name, String ownerAccountId) {
        Export e = new Export();
        e.setName(name);
        e.setExportArn("arn:aws:bcm-data-exports:us-east-1:" + ownerAccountId + ":export/" + name);
        e.setOwnerAccountId(ownerAccountId);
        return e;
    }
}
