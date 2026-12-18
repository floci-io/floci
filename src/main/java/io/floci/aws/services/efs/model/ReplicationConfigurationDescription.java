package io.floci.aws.services.efs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

import java.util.List;

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public class ReplicationConfigurationDescription {

    private String sourceFileSystemId;
    private String sourceFileSystemRegion;
    private String sourceFileSystemArn;
    private String originalSourceFileSystemArn;
    private Long creationTime;
    private List<ReplicationDestination> destinations;
    private String sourceFileSystemOwnerId;

    public String getSourceFileSystemId() {
        return sourceFileSystemId;
    }

    public void setSourceFileSystemId(String sourceFileSystemId) {
        this.sourceFileSystemId = sourceFileSystemId;
    }

    public String getSourceFileSystemRegion() {
        return sourceFileSystemRegion;
    }

    public void setSourceFileSystemRegion(String sourceFileSystemRegion) {
        this.sourceFileSystemRegion = sourceFileSystemRegion;
    }

    public String getSourceFileSystemArn() {
        return sourceFileSystemArn;
    }

    public void setSourceFileSystemArn(String sourceFileSystemArn) {
        this.sourceFileSystemArn = sourceFileSystemArn;
    }

    public String getOriginalSourceFileSystemArn() {
        return originalSourceFileSystemArn;
    }

    public void setOriginalSourceFileSystemArn(String originalSourceFileSystemArn) {
        this.originalSourceFileSystemArn = originalSourceFileSystemArn;
    }

    public Long getCreationTime() {
        return creationTime;
    }

    public void setCreationTime(Long creationTime) {
        this.creationTime = creationTime;
    }

    public List<ReplicationDestination> getDestinations() {
        return destinations;
    }

    public void setDestinations(List<ReplicationDestination> destinations) {
        this.destinations = destinations;
    }

    public String getSourceFileSystemOwnerId() {
        return sourceFileSystemOwnerId;
    }

    public void setSourceFileSystemOwnerId(String sourceFileSystemOwnerId) {
        this.sourceFileSystemOwnerId = sourceFileSystemOwnerId;
    }
}
