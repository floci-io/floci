package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;

/** Exercises cross-stack imports at each export storage write during an update or rollback. */
@Timeout(60)
class CloudFormationExportsDuringUpdateTest {

    private static final String TYPE = "AWS::Test::Resource";

    private final class WatchedExports extends InMemoryStorage<String, String> {
        private boolean failAfterAttemptedWrite;
        private boolean failBeforeRestore;

        @Override
        public void put(String key, String value) {
            if (failBeforeRestore && "second".equals(value)) {
                throw new IllegalStateException("Failed before restoring the previous export");
            }
            super.put(key, value);
            afterExportWrite.run();
            if (failAfterAttemptedWrite && "third".equals(value)) {
                throw new IllegalStateException("Failed after writing the attempted export");
            }
        }

        @Override
        public void delete(String key) {
            super.delete(key);
            afterExportWrite.run();
        }
    }

    private static final class TestProvisioner implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String value = ctx.resolveOptional(properties, "Value");
            if ("refused".equals(value)) {
                throw new IllegalStateException("refused");
            }
            resource.setPhysicalId(resource.getLogicalId());
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }

    private Runnable afterExportWrite = () -> { };
    private final WatchedExports exportStore = new WatchedExports();
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory("000000000000")
            .withStore("cloudformation-exports.json", exportStore);
    private CloudFormationService service = newService();

    private CloudFormationService newService() {
        return CloudFormationServiceFixture.create(new CfnResourceDispatcher(JacksonConfig.jsonMapper(),
                new CloudFormationResourceRegistry(List.of(new TestProvisioner())), null, null),
                mock(S3Service.class), Clock.systemUTC(), storage);
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    @ParameterizedTest
    @CsvSource({
            "changed, false, UPDATE_COMPLETE, third",
            "refused, false, UPDATE_ROLLBACK_COMPLETE, second",
            "first, true, UPDATE_ROLLBACK_COMPLETE, second"
    })
    void retainedExportResolvesDuringUpdateAndRollback(String resourceValue, boolean failExportWrite,
            String expectedStatus, String expectedOtherExport) throws Exception {
        CloudFormationServiceFixture.deploy(service, "exporter", "CREATE", exporter("first", "second", "second"));
        CloudFormationServiceFixture.deploy(service, "importer", "CREATE", importer(0));
        List<String> importerStatuses = Collections.synchronizedList(new ArrayList<>());
        exportStore.failAfterAttemptedWrite = failExportWrite;
        afterExportWrite = () -> {
            try {
                CloudFormationServiceFixture.deploy(service, "importer", "UPDATE", importer(importerStatuses.size() + 1));
                importerStatuses.add(CloudFormationServiceFixture.stack(service, "importer").getStatus());
            } catch (Exception failure) {
                importerStatuses.add(failure.toString());
            }
        };

        CloudFormationServiceFixture.deploy(service, "exporter", "UPDATE", exporter(resourceValue, "third", "third"));

        assertEquals(expectedStatus, CloudFormationServiceFixture.stack(service, "exporter").getStatus());
        assertFalse(importerStatuses.isEmpty());
        assertEquals(Set.of("UPDATE_COMPLETE"), Set.copyOf(importerStatuses));
        assertEquals(Set.of("shared", expectedOtherExport), service.listExports("us-east-1").keySet());
        assertEquals(Set.of("same", expectedOtherExport), Set.copyOf(exportStore.scan(key -> true)));
    }

    @Test
    void restartReadsRestoredExportWhenItsRollbackWriteFailed() throws Exception {
        CloudFormationServiceFixture.deploy(service, "exporter", "CREATE", exporter("first", "public-value", "second"));
        exportStore.failAfterAttemptedWrite = true;
        exportStore.failBeforeRestore = true;
        CloudFormationServiceFixture.deploy(service, "exporter", "UPDATE", exporter("first", "public-value", "third"));
        assertEquals("UPDATE_ROLLBACK_FAILED", CloudFormationServiceFixture.stack(service, "exporter").getStatus());
        assertEquals("second", service.listExports("us-east-1").get("public-value").value());
        assertEquals(Set.of("same", "third"), Set.copyOf(exportStore.scan(key -> true)));

        service.stop();
        service = newService();
        service.loadPersistedState();
        String reader = """
                {"Resources": {"User": {"Type": "%s"}},
                 "Outputs": {"Read": {"Value": {"Fn::ImportValue": "public-value"}}}}
                """.formatted(TYPE);
        CloudFormationServiceFixture.deploy(service, "reader", "CREATE", reader);
        assertEquals("second", CloudFormationServiceFixture.stack(service, "reader").outputsSnapshot().get("Read"));

        exportStore.failBeforeRestore = false;
        service.continueUpdateRollback("exporter", List.of(), false, "us-east-1").get(30, TimeUnit.SECONDS);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CloudFormationServiceFixture.stack(service, "exporter").getStatus());
        assertEquals(Set.of("same", "second"), Set.copyOf(exportStore.scan(key -> true)));
    }

    private static String exporter(String value, String otherExportName, String otherExportValue) {
        return """
                {"Resources": {"Owner": {"Type": "%s", "Properties": {"Value": "%s"}}},
                 "Outputs": {"Other": {"Value": "%s", "Export": {"Name": "%s"}},
                             "Shared": {"Value": "same", "Export": {"Name": "shared"}}}}
                """.formatted(TYPE, value, otherExportValue, otherExportName);
    }

    private static String importer(int revision) {
        return """
                {"Resources": {"User": {"Type": "%s", "Properties": {
                    "Revision": "%d", "Value": {"Fn::ImportValue": "shared"}}}}}
                """.formatted(TYPE, revision);
    }
}
