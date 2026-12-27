package io.floci.aws.services.scheduler.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** EventBridge Scheduler {@code Target.SageMakerPipelineParameters}. */
@RegisterForReflection
public record SageMakerPipelineParameters(List<Parameter> pipelineParameterList) {

    @RegisterForReflection
    public record Parameter(String name, String value) {
    }
}
