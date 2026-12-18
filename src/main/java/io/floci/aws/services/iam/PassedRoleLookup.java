package io.floci.aws.services.iam;

import java.util.List;
import java.util.Optional;

/**
 * Looks up what a stored resource holds that the {@code iam:PassRole} check of a request needs, for
 * the operations that pass a role the request does not name itself: an ECS task started from a task
 * definition runs with the definition's roles, a self-managed StackSet that names no
 * administration role uses the default one, an Auto Scaling group launches its instances with
 * the instance profile of its launch template, or of the instance its launch configuration was made from,
 * a Service Catalog constraint update names no type, which says whether it sets a launch role, and an automation
 * passes the role its Automation runbook's {@code assumeRole} gives.
 *
 * <p>Implemented by the services that own those resources, each answering for its own and leaving
 * the default for the rest; consumed lazily by {@code IamEnforcementFilter} via
 * {@code Instance<PassedRoleLookup>} so IAM never depends on them directly. Lookups are made in the
 * request's account.</p>
 */
public interface PassedRoleLookup {

    /**
     * The task role and the task execution role of the ECS task definition {@code reference} names in
     * {@code region}, a family, a {@code family:revision} or an ARN, as the definition stores them;
     * empty when there is no such definition or it names neither.
     */
    default List<String> taskDefinitionRoles(String kind, String reference, String region) {
        return List.of();
    }

    /**
     * The content, JSON or YAML, of the Automation runbook {@code name} (its name or ARN) at {@code version} (its
     * default for null) in {@code region}, as the service holding it stores it; empty when it holds no such runbook.
     */
    default Optional<String> runbook(String name, String version, String region) {
        return Optional.empty();
    }

    /**
     * What the member {@code member} of the resource a request for {@code operation} names {@code resource} holds in
     * {@code region}, as a Service Catalog constraint holds its type and a StackSet its permission model; empty when
     * there is no such resource of the service's, or it holds nothing there.
     */
    default Optional<String> held(String operation, String resource, String member, String region) {
        return Optional.empty();
    }

    /**
     * The instance profile, by its ARN or else its name, of the launch template version an Auto Scaling
     * group launches from when it names the template {@code templateId} or {@code templateName} and
     * {@code version} in {@code region}; empty when there is no such template or version, or it names
     * no instance profile.
     */
    default Optional<String> launchTemplateInstanceProfile(String templateId, String templateName, String version,
                                                           String region) {
        return Optional.empty();
    }

    /**
     * The instance profile, by its ARN, that a launch configuration made from the EC2 instance
     * {@code instanceId} in {@code region} takes from it; empty when there is no such instance or it has none.
     */
    default Optional<String> launchConfigurationInstanceProfile(String instanceId, String region) {
        return Optional.empty();
    }

    /**
     * The instance profile, by its ARN or else its name, of the launch template version the group
     * {@code groupName} in {@code region} launches from once an instance refresh applies a desired
     * configuration naming {@code templateId}, {@code templateName} and {@code version}, each as the
     * request gives it or null; empty when there is no such group, it then launches from no launch
     * template, or that version names no instance profile.
     */
    default Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId, String templateName,
                                                            String version, String region) {
        return Optional.empty();
    }

    /**
     * The OpenAPI definitions a request for {@code operation} in {@code region} can import from its {@code body}, as
     * its service takes them from it, each as the service reads it before it reads the roles it names; empty for an
     * operation whose service says nothing of how, whose definition is then read where the table locates it.
     */
    default List<String> openApiDefinitions(String operation, String body, String region) {
        return List.of();
    }
}
