package io.floci.aws.services.bcmpricingcalculator.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The rate types an account selected for each kind of account, null for a kind it selected none for. */
@RegisterForReflection
public record RateTypePreferences(List<String> managementAccount, List<String> memberAccount,
                                  List<String> standaloneAccount) {

    /** What an account that never updated its preferences has. */
    public static final RateTypePreferences DEFAULT =
            new RateTypePreferences(null, List.of("BEFORE_DISCOUNTS"), null);

    /** These preferences with the selections {@code update} gives in place of the ones held. */
    public RateTypePreferences updatedWith(RateTypePreferences update) {
        return new RateTypePreferences(
                update.managementAccount == null ? managementAccount : update.managementAccount,
                update.memberAccount == null ? memberAccount : update.memberAccount,
                update.standaloneAccount == null ? standaloneAccount : update.standaloneAccount);
    }
}
