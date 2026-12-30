package io.floci.aws.services.efs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public class DescribeReplicationConfigurationsResponse {

    private List<ReplicationConfigurationDescription> replications;
    private String nextToken;

    public List<ReplicationConfigurationDescription> getReplications() {
        return replications;
    }

    public void setReplications(List<ReplicationConfigurationDescription> replications) {
        this.replications = replications;
    }

    public String getNextToken() {
        return nextToken;
    }

    public void setNextToken(String nextToken) {
        this.nextToken = nextToken;
    }
}
