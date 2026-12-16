package io.floci.aws.services.lakeformation.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;
@RegisterForReflection
@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ColumnWildcard {
    private List<String> excludedColumnNames;

    public List<String> getExcludedColumnNames() {
        return excludedColumnNames;
    }

    public void setExcludedColumnNames(List<String> excludedColumnNames) {
        this.excludedColumnNames = excludedColumnNames;
    }
}
