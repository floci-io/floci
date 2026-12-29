package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/**
 * The access control of an environment, which is there while it is on.
 *
 * @param conditions the claims of which a visitor needs one, or null to let in everyone who signs in
 */
@RegisterForReflection
public record Gen3AccessControl(String region, String appName, String environmentName, String scope,
                                List<Condition> conditions, double enabledAt, double updatedAt) {

    public static final String ALL_DEPLOYMENTS = "ALL_DEPLOYMENTS";
    public static final String ENABLED = "ENABLED";
    public static final String ENABLING = "ENABLING";
    public static final String UPDATING = "UPDATING";

    @RegisterForReflection
    public record Condition(String key, String operator, String value) {

        public static final String EQUALS = "EQUALS";

        public boolean matches(String claim) {
            return switch (operator) {
                case "CONTAINS" -> claim.contains(value);
                case "BEGINS_WITH" -> claim.startsWith(value);
                case "ENDS_WITH" -> claim.endsWith(value);
                default -> claim.equals(value);
            };
        }
    }

    public Gen3AccessControl with(String newScope, List<Condition> newConditions, double now) {
        return new Gen3AccessControl(region, appName, environmentName, newScope, newConditions, enabledAt, now);
    }
}
