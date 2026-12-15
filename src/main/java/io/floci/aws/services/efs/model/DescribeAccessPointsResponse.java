package io.floci.aws.services.efs.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public class DescribeAccessPointsResponse {
    private List<AccessPointDescription> accessPoints;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String nextToken;
    public List<AccessPointDescription> getAccessPoints() { return accessPoints; }
    public void setAccessPoints(List<AccessPointDescription> accessPoints) { this.accessPoints = accessPoints; }
    public String getNextToken() { return nextToken; }
    public void setNextToken(String nextToken) { this.nextToken = nextToken; }
}
