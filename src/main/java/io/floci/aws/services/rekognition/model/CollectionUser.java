package io.floci.aws.services.rekognition.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A user of a face collection. The faces associated with it name it in their {@code UserId}. */
@RegisterForReflection
public record CollectionUser(String id, String status) {

    /** The user exists, and no face was ever associated with it. */
    public static final String CREATED = "CREATED";
    /** Every association and disassociation asked for is complete. */
    public static final String ACTIVE = "ACTIVE";
}
