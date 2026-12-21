package io.floci.aws.services.elasticache;

/** Fired once {@code DeleteReplicationGroup} has removed the replication group whose ARN is {@code arn}. */
public record ReplicationGroupDeleted(String arn) {}
