package io.floci.aws.services.account.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The multi-party approval configuration of a management account.
 *
 * @param organizationId          the organization it protects: it ends with it
 * @param teamArn                 the approval team in effect, or null while multi-party approval is not enabled
 * @param protectedActionsVersion the version of protected actions in effect, or null with it
 * @param request                 the last request that changed the configuration
 */
@RegisterForReflection
public record MpaConfiguration(String organizationId, String teamArn, String protectedActionsVersion,
                               MpaConfigurationRequest request) {
}
