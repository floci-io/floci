package io.floci.aws.services.scheduler.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** EventBridge Scheduler {@code Target.KinesisParameters}. */
@RegisterForReflection
public class KinesisParameters {

    private String partitionKey;

    public KinesisParameters() {}

    public KinesisParameters(String partitionKey) {
        this.partitionKey = partitionKey;
    }

    public String getPartitionKey() { return partitionKey; }
    public void setPartitionKey(String partitionKey) { this.partitionKey = partitionKey; }
}
