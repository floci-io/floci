package io.floci.aws.services.opensearch.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A Reserved Instance offering: one instance type for a term under a payment option.
 *
 * @param instanceType in the spelling of the store, {@code m5.large.search}
 * @param duration the term in seconds
 * @param fixedPrice the upfront fee of one instance
 * @param hourlyCharge the recurring charge of one instance
 */
@RegisterForReflection
public record ReservedInstanceOffering(String id, String instanceType, int duration, double fixedPrice,
                                       String paymentOption, double hourlyCharge) {

    public static final String NO_UPFRONT = "NO_UPFRONT";
    public static final String PARTIAL_UPFRONT = "PARTIAL_UPFRONT";
    public static final String ALL_UPFRONT = "ALL_UPFRONT";
    public static final String CURRENCY = "USD";
}
