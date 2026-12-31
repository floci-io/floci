package io.floci.aws.services.dynamodb.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * Consecutive changes of a table, packed as compressed JSON. Their item keys are packed apart, so that a restore reads
 * only the blocks it needs.
 *
 * @param lastSequence the sequence of its newest change
 * @param lastTime the latest time of its changes, which a clock set back can give to another than the newest
 * @param itemBytes the size DynamoDB counts for the items its changes replaced
 * @param packedKeys the key of each item it has changes of
 */
@RegisterForReflection
public record PointInTimeBlock(long lastSequence, Instant lastTime, long itemBytes, byte[] packed, byte[] packedKeys) {}
