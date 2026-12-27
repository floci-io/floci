package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class ModelRegistry extends SchemaBindingRegistry<ModelBinding> {
    @Inject
    public ModelRegistry(StorageFactory storageFactory) {
        super(storageFactory.<ModelBinding>create("redshift", "redshift-ml-models.json",
                new TypeReference<>() { }), ModelBinding::withDatabaseName);
    }

    ModelRegistry(AccountAwareStorageBackend<ModelBinding> bindings) {
        super(bindings, ModelBinding::withDatabaseName);
    }

    public Optional<ModelBinding> findModel(SpectrumSession session, String schemaName, String modelName) {
        return find(session.accountId(), session.clusterKey(), session.databaseName(),
                ModelBinding.modelKey(schemaName, modelName));
    }

    public Optional<ModelBinding> findByFunction(SpectrumSession session, String schemaName,
                                                 String functionName, List<String> argumentTypes) {
        return findByFunctionSignature(session,
                ExternalFunctionBinding.nameOf(schemaName, functionName, argumentTypes));
    }

    /** The model whose prediction function has the {@link ModelBinding#functionSignatureKey} {@code signature}. */
    public Optional<ModelBinding> findByFunctionSignature(SpectrumSession session, String signature) {
        return list(session.accountId(), session.clusterKey(), session.databaseName()).stream()
                .filter(binding -> binding.functionSignatureKey().equals(signature))
                .findFirst();
    }

    public boolean hasModelFunctionNamed(SpectrumSession session, String functionName, List<String> argumentTypes) {
        return list(session.accountId(), session.clusterKey(), session.databaseName()).stream()
                .anyMatch(binding -> binding.functionName().equals(functionName)
                        && binding.argumentTypes().equals(argumentTypes));
    }

    public List<ModelBinding> modelsInSchema(SpectrumSession session, String schemaName) {
        return list(session.accountId(), session.clusterKey(), session.databaseName()).stream()
                .filter(binding -> binding.schemaName().equals(schemaName))
                .toList();
    }

    public boolean hasModelsInSchema(SpectrumSession session, String schemaName) {
        return list(session.accountId(), session.clusterKey(), session.databaseName()).stream()
                .anyMatch(binding -> binding.schemaName().equals(schemaName));
    }

    public void unbindModel(ModelBinding binding) {
        unbind(binding.accountId(), binding.clusterKey(), binding.databaseName(), binding.bindingName());
    }
}
