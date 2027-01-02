package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * What {@link PassedRoles} looks up to find the roles a request passes, in one account and Region: the roles IAM holds
 * and the instance profiles holding them, and what the services owning a resource that names roles answer
 * ({@link PassedRoleLookup}). A request made directly and a call made on a caller's behalf (a state machine's task)
 * look them up alike.
 */
@ApplicationScoped
public class PassedRoleLookups {

    private final IamService iamService;
    private final Iterable<PassedRoleLookup> services;

    @Inject
    public PassedRoleLookups(IamService iamService, Instance<PassedRoleLookup> services) {
        this(iamService, (Iterable<PassedRoleLookup>) services);
    }

    /**
     * Whether the passed-roles table reads a role a request of {@code operation} passes from an OpenAPI definition it
     * imports: API Gateway's ImportRestApi, PutRestApi, ImportApi and ReimportApi, whose integrations and authorizers
     * name the roles.
     */
    public static boolean importsOpenApi(String operation) {
        List<PassedRoleMembers.Member> members = PassedRoleMembers.of(operation);
        return members != null && members.stream().anyMatch(member -> member.openApi() != null);
    }

    /**
     * @param iamService the roles and instance profiles IAM holds; without it IAM holds none
     * @param services   the services that answer for a resource of theirs; without them none answers
     */
    public PassedRoleLookups(IamService iamService, Iterable<PassedRoleLookup> services) {
        this.iamService = iamService;
        this.services = services;
    }

    /** What is looked up for a request made in {@code accountId} and {@code region}, in {@code partition}. */
    PassedRoles.Lookups in(String partition, String accountId, String region) {
        return new PassedRoles.Lookups() {
            @Override
            public List<String> instanceProfileRoleArns(String profileName, String profileArn) {
                return PassedRoleLookups.this.instanceProfileRoleArns(accountId, profileName, profileArn);
            }

            @Override
            public List<String> taskDefinitionRoles(String kind, String reference) {
                List<String> roles = new ArrayList<>();
                for (PassedRoleLookup lookup : services()) {
                    roles.addAll(lookup.taskDefinitionRoles(kind, reference, region));
                }
                return roles;
            }

            @Override
            public Optional<String> runbook(String name, String version) {
                return firstFound(lookup -> lookup.runbook(name, version, region));
            }

            @Override
            public Optional<String> held(String operation, String resource, String member) {
                return firstFound(lookup -> lookup.held(operation, resource, member, region));
            }

            @Override
            public Optional<String> launchTemplateInstanceProfile(String templateId, String templateName,
                                                                  String version) {
                return firstFound(lookup -> lookup.launchTemplateInstanceProfile(templateId, templateName, version,
                        region));
            }

            @Override
            public Optional<String> launchConfigurationInstanceProfile(String instanceId) {
                return firstFound(lookup -> lookup.launchConfigurationInstanceProfile(instanceId, region));
            }

            @Override
            public Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId,
                                                                   String templateName, String version) {
                return firstFound(lookup -> lookup.instanceRefreshInstanceProfile(groupName, templateId, templateName,
                        version, region));
            }

            @Override
            public String roleArn(String roleName) {
                return AwsArnUtils.Arn.global(partition, "iam", accountId,
                        "role/" + (roleName.startsWith("/") ? roleName.substring(1) : roleName)).toString();
            }

            @Override
            public String accountId() {
                return accountId;
            }

            @Override
            public String partition() {
                return partition;
            }

            @Override
            public Optional<String> heldRoleArn(String roleName) {
                if (iamService == null) {
                    return Optional.empty();
                }
                // A role's name holds no slash, so one prefixed with its path names the role of that name and path.
                int name = roleName.lastIndexOf('/');
                return iamService.findRole(accountId, roleName.substring(name + 1))
                        .filter(role -> name < 0 || roleName.substring(0, name + 1).equals(role.getPath()))
                        .map(IamRole::getArn);
            }

            @Override
            public List<String> openApiDefinitions(String operation, String body) {
                for (PassedRoleLookup lookup : services) {
                    List<String> definitions = lookup.openApiDefinitions(operation, body, region);
                    if (!definitions.isEmpty()) {
                        return definitions;
                    }
                }
                return List.of();
            }
        };
    }

    private Iterable<PassedRoleLookup> services() {
        return services == null ? List.of() : services;
    }

    /** The first answer a {@link PassedRoleLookup} gives, each answering only for what its service owns. */
    private Optional<String> firstFound(Function<PassedRoleLookup, Optional<String>> question) {
        for (PassedRoleLookup lookup : services()) {
            Optional<String> answer = question.apply(lookup);
            if (answer.isPresent()) {
                return answer;
            }
        }
        return Optional.empty();
    }

    /** The ARNs of the roles the instance profile, named by {@code name} or {@code arn}, holds. */
    private List<String> instanceProfileRoleArns(String accountId, String name, String arn) {
        if (iamService == null) {
            return List.of();
        }
        return IamService.instanceProfileNamed(iamService, accountId, arn != null ? arn : name)
                .map(profile -> profile.getRoleNames().stream()
                        .flatMap(roleName -> iamService.findRole(accountId, roleName).stream())
                        .map(IamRole::getArn)
                        .toList())
                .orElse(List.of());
    }
}
