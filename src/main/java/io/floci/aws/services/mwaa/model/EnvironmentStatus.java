package io.floci.aws.services.mwaa.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public enum EnvironmentStatus {
    CREATING, PENDING, AVAILABLE, UPDATING, CREATING_SNAPSHOT, ROLLING_BACK, DELETING, DELETED, CREATE_FAILED, UPDATE_FAILED, UNAVAILABLE, MAINTENANCE
}
