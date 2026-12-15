package io.floci.aws.services.lakeformation.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;
@RegisterForReflection
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RemoveLFTagsFromResourceResponse {
    private List<LFTagError> failures;

    public List<LFTagError> getFailures() {
        return failures;
    }

    public void setFailures(List<LFTagError> failures) {
        this.failures = failures;
    }
}
