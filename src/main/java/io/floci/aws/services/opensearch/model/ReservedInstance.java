package io.floci.aws.services.opensearch.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A reservation an account bought in a Region. It keeps the offering as it was bought, as AWS bills the term at the
 * prices of the purchase.
 *
 * @param startTime when the reservation was bought, in epoch milliseconds
 */
@RegisterForReflection
public record ReservedInstance(String id, String name, ReservedInstanceOffering offering, int instanceCount,
                               long startTime) {

    public static final String ACTIVE = "active";
    public static final String RETIRED = "retired";

    /** The state at {@code now}, in epoch milliseconds: a reservation is retired once its term is over. */
    public String stateAt(long now) {
        return now < startTime + offering.duration() * 1000L ? ACTIVE : RETIRED;
    }
}
