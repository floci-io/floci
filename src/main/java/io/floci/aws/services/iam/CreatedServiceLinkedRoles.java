package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * The service-linked roles an operation has its service create as the caller when the account has none yet, as the
 * generated table gives them ({@link IamAuthorizedActions#createdRoles}): the DynamoDB developer guide's example
 * policies allow {@code iam:CreateServiceLinkedRole} on the role beside the operation's own action, and "When you
 * enable Contributor Insights ..., CloudWatch Contributor Insights for DynamoDB creates the service-linked role for
 * you", as Kinesis Data Streams for DynamoDB does when streaming is enabled.
 */
@ApplicationScoped
public class CreatedServiceLinkedRoles {

    private static final Logger LOG = Logger.getLogger(CreatedServiceLinkedRoles.class);

    private final IamService iamService;
    private final IamEnforcementFilter iamEnforcement;

    @Inject
    public CreatedServiceLinkedRoles(IamService iamService, IamEnforcementFilter iamEnforcement) {
        this.iamService = iamService;
        this.iamEnforcement = iamEnforcement;
    }

    /**
     * Whether the caller of the current request may have the service of {@code operation}, as
     * {@code <namespace>:<Operation>}, create each service-linked role {@code request} would have it create, the ones
     * the account has none of yet ({@link IamEnforcementFilter#createdRoleRefusal}): empty when it may, or nothing is
     * due, else the refusal's message for the first it may not. Asked before the operation runs, so a refused caller
     * has neither the role nor what the operation does made.
     */
    public Optional<String> refusal(String operation, JsonNode request) {
        return firstRefusal(iamService, operation, request, iamEnforcement::createdRoleRefusal);
    }

    /**
     * The refusal {@code decision} gives the first role {@code request} has {@code operation} create that the account
     * lacks ({@link #due}), each given with the ARN IAM holds it under once made, or nothing when it refuses none: the
     * one walk a direct request's caller ({@link #refusal}) and a role or caller a service sends the request as
     * ({@link RoleResourceAccessAuthorizer#requestRefusal}) are decided by.
     */
    public static Optional<String> firstRefusal(IamService iamService, String operation, JsonNode request,
                                                BiFunction<IamAuthorizedActions.CreatedRole, String,
                                                        Optional<String>> decision) {
        for (IamAuthorizedActions.CreatedRole created : due(iamService, operation, request)) {
            Optional<String> refusal = decision.apply(created, iamService.serviceLinkedRoleArn(created.principal()));
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    /**
     * Has the service of {@code operation} create each service-linked role {@code request} has it create that the
     * account has none of yet, once the operation has succeeded and {@link #refusal} allowed it. Two first calls at
     * once make one role between them, as {@link IamService#ensureServiceLinkedRole} makes it.
     */
    public void create(String operation, JsonNode request) {
        for (IamAuthorizedActions.CreatedRole created : due(iamService, operation, request)) {
            IamRole role = iamService.ensureServiceLinkedRole(created.principal(), null, null);
            LOG.infov("{0} created the service-linked role {1}", operation, role.getArn());
        }
    }

    /**
     * The roles {@code request} has {@code operation} create, by the values it holds and the member it gives one
     * ({@link IamAuthorizedActions.CreatedRole#member}), that the account lacks, as
     * {@code iamService} holds its roles: the ones a caller of the operation, or a role a service makes it as, needs
     * {@code iam:CreateServiceLinkedRole} for.
     */
    public static List<IamAuthorizedActions.CreatedRole> due(IamService iamService, String operation,
                                                             JsonNode request) {
        return IamAuthorizedActions.createdRoles(operation).stream()
                .filter(created -> holds(request, created.when()) && gives(request, created.member()))
                .filter(created -> iamService.serviceLinkedRole(created.principal()).isEmpty())
                .toList();
    }

    private static boolean holds(JsonNode request, Map<String, String> when) {
        return when.entrySet().stream().allMatch(member -> request != null
                && member.getValue().equals(JsonNodes.asText(request.path(member.getKey()), null)));
    }

    /** Whether {@code request} gives {@code member} a value that is not blank, as a companion reads it; any if null. */
    private static boolean gives(JsonNode request, String member) {
        return member == null || request != null && SentRequest.json(request).values(member).stream()
                .anyMatch(value -> value != null && !value.isBlank());
    }
}
