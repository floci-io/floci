package io.floci.aws.services.dynamodb.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** What a table is being restored from. {@code sourceBackupArn} is null for a point-in-time restore. */
@RegisterForReflection
public record RestoreSummary(String sourceBackupArn, String sourceTableArn, Instant restoreDateTime) {}
