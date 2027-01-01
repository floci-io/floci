package io.floci.aws.services.sagemaker;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class SageMakerTestImages {
    static final String ECR_IMAGE = "000000000000.dkr.ecr.us-east-1.amazonaws.com/model:1";
    static final String LOCAL_IMAGE = "localhost:5000/model:1";

    private SageMakerTestImages() {
    }

    static EcrRegistryManager registry() {
        EcrRegistryManager registry = mock(EcrRegistryManager.class);
        when(registry.rewriteImageUri(anyString())).thenAnswer(call -> call.getArgument(0));
        when(registry.rewriteImageUri(ECR_IMAGE)).thenReturn(LOCAL_IMAGE);
        return registry;
    }
}
