package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ModelRegistryTest {

    @Test
    void bindsFindsRenamesAndForgetsModels() {
        ModelRegistry registry = new ModelRegistry(AccountAwareStorageBackend.inMemory("000000000000"));
        SpectrumSession session = new SpectrumSession("000000000000", "c1", "dev", List.of(), false);
        ModelBinding model = new ModelBinding("000000000000", "c1", "dev", "public", "churn",
                "predict_churn", List.of("integer"), "double precision", "ep-1", "model-a.tar.gz",
                "arn:aws:iam::000000000000:role/ml", 10, "admin", "2026-12-23 00:00:00");

        registry.bind(model);
        assertEquals(model, registry.findModel(session, "public", "churn").orElseThrow());
        assertEquals(model, registry.findByFunction(session, "public", "predict_churn", List.of("integer"))
                .orElseThrow());
        assertTrue(registry.hasModelFunctionNamed(session, "predict_churn", List.of("integer")));

        registry.renameDatabase("000000000000", "c1", "dev", "analytics", List.of());
        SpectrumSession renamed = new SpectrumSession("000000000000", "c1", "analytics", List.of(), false);
        assertTrue(registry.findModel(session, "public", "churn").isEmpty());
        ModelBinding renamedModel = registry.findModel(renamed, "public", "churn").orElseThrow();
        assertEquals("analytics", renamedModel.databaseName());
        assertEquals("model-a.tar.gz", renamedModel.endpointModelName());

        registry.unbindModel(model.withDatabaseName("analytics"));
        assertTrue(registry.findModel(renamed, "public", "churn").isEmpty());

        registry.bind(model);
        registry.removeCluster("000000000000", "c1");
        assertTrue(registry.list("000000000000", "c1", "dev").isEmpty());
    }
}
