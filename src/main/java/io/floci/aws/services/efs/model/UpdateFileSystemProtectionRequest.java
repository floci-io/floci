package io.floci.aws.services.efs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

@JsonNaming(PropertyNamingStrategies.UpperCamelCaseStrategy.class)
@RegisterForReflection
public class UpdateFileSystemProtectionRequest {

    private ReplicationOverwriteProtection replicationOverwriteProtection;

    public ReplicationOverwriteProtection getReplicationOverwriteProtection() {
        return replicationOverwriteProtection;
    }

    public void setReplicationOverwriteProtection(
            ReplicationOverwriteProtection replicationOverwriteProtection) {
        this.replicationOverwriteProtection = replicationOverwriteProtection;
    }
}
