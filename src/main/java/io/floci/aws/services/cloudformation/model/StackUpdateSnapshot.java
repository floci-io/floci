package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * A stack's state from before an update, which the rollback of that update restores. A rollback
 * that fails keeps it on the stack, so ContinueUpdateRollback can run the rollback again after the
 * update that took it has returned, or after a restart.
 *
 * @param tags prior tags, or null when a legacy snapshot did not capture them
 * @param storedByFailedUpdate true when the failed update stored this snapshot for a retry
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record StackUpdateSnapshot(
        String templateBody,
        String originalTemplateBody,
        Map<String, String> parameters,
        Map<String, String> resolvedParameters,
        Map<String, String> outputs,
        Map<String, String> exports,
        Map<String, String> outputExportNames,
        Map<String, StackResource> resources,
        Map<String, String> tags,
        boolean storedByFailedUpdate) {

    public StackUpdateSnapshot(String templateBody, String originalTemplateBody,
                               Map<String, String> parameters, Map<String, String> resolvedParameters,
                               Map<String, String> outputs, Map<String, String> exports,
                               Map<String, String> outputExportNames, Map<String, StackResource> resources,
                               Map<String, String> tags) {
        this(templateBody, originalTemplateBody, parameters, resolvedParameters, outputs, exports,
                outputExportNames, resources, tags, false);
    }

    public StackUpdateSnapshot(String templateBody, String originalTemplateBody,
                               Map<String, String> parameters, Map<String, String> resolvedParameters,
                               Map<String, String> outputs, Map<String, String> exports,
                               Map<String, String> outputExportNames, Map<String, StackResource> resources) {
        this(templateBody, originalTemplateBody, parameters, resolvedParameters, outputs, exports,
                outputExportNames, resources, null, false);
    }

    public StackUpdateSnapshot storedByTheFailedUpdate() {
        return new StackUpdateSnapshot(templateBody, originalTemplateBody, parameters, resolvedParameters,
                outputs, exports, outputExportNames, resources, tags, true);
    }

    /** The parameter values the template was deployed with: the resolved ones, else the raw ones of an older stack. */
    public Map<String, String> deployedParameters() {
        return resolvedParameters.isEmpty() ? parameters : resolvedParameters;
    }
}
