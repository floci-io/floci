package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.services.appsync.GraphqlSidecarClient.DenyField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlanResult;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedDirective;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedField;
import io.floci.aws.services.appsync.model.AuthenticationType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Precomputes which {@code (typeName, fieldName)} coordinates a query must have redacted
 * before it reaches the (AWS-agnostic) GraphQL sidecar's {@code /v1/execute}, what used to be
 * live per-field checks made during in-process execution, back when execution happened in
 * Floci's own process (issue #2917). Takes the {@link PlanResult} from {@code
 * GraphqlSidecarClient#plan} (the caller fetches it once and reuses it for the subscription
 * check too) and hands its fields to {@link AppSyncAuthRequirements} for the actual "what does
 * {@code @aws_auth} mean" interpretation.
 */
@ApplicationScoped
public class SidecarFieldAuthorizationPlanner {

    private final IamAuthValidator iamAuthValidator;

    @Inject
    public SidecarFieldAuthorizationPlanner(IamAuthValidator iamAuthValidator) {
        this.iamAuthValidator = iamAuthValidator;
    }

    /**
     * Refuses a caller under {@code AWS_IAM} authorization whose policies allow it neither the whole API nor any field
     * they are checked on that {@code plan} asks for, before anything is run; {@code plan} is null for an API with no
     * schema to plan with. A caller allowed some of them only is answered null for the others
     * ({@link #planDenyFields}).
     */
    public void requirePermission(PlanResult plan, AppSyncAuthContext auth) {
        if (auth == null || auth.graphqlApi() == null || auth.authenticationType() != AuthenticationType.AWS_IAM
                || !iamAuthValidator.isDenied(auth.accessKeyId(), IamAuthValidator.requestArn(auth.region(),
                        auth.accountId(), auth.graphqlApi().getApiId()))) {
            return;
        }
        if (plan == null || plan.fields().stream().filter(checkedByPolicies(plan))
                .noneMatch(field -> allowedByPolicies(field, auth))) {
            throw AppSyncAuth.permissionDenied();
        }
    }

    private boolean allowedByPolicies(PlannedField field, AppSyncAuthContext auth) {
        return !iamAuthValidator.isDenied(auth.accessKeyId(), IamAuthValidator.fieldArn(auth.region(),
                auth.accountId(), auth.graphqlApi().getApiId(), field.typeName(), field.fieldName()));
    }

    /**
     * The fields of {@code plan} that policies are checked on, those of the operation's root type, so a policy allowing
     * {@code types/Query/fields/posts} allows what {@code posts} returns. The plan lists fields from the operation down,
     * so its first is on the root type, whatever name the schema gives that.
     */
    private static Predicate<PlannedField> checkedByPolicies(PlanResult plan) {
        String rootType = plan.fields().isEmpty() ? null : plan.fields().getFirst().typeName();
        return field -> field.typeName().equals(rootType);
    }

    /** Empty when nothing needs redacting (including when {@code auth} carries no API context, same as the live path). */
    public List<DenyField> planDenyFields(PlanResult plan, AppSyncAuthContext auth) {
        return planDenyFields(plan, auth, field -> allowedByPolicies(field, auth));
    }

    /** Service-role calls use the same directive checks with their own IAM principal evaluator. */
    public List<DenyField> planDenyFields(PlanResult plan, AppSyncAuthContext auth,
                                        Predicate<PlannedField> iamPermission) {
        if (auth == null || auth.graphqlApi() == null) {
            return List.of();
        }
        Predicate<PlannedField> permitted = checkedByPolicies(plan).negate().or(iamPermission);
        List<DenyField> denied = new ArrayList<>();
        for (PlannedField field : plan.fields()) {
            if (isDenied(field, auth, permitted)) {
                denied.add(new DenyField(field.typeName(), field.fieldName(),
                        AppSyncAuth.FIELD_UNAUTHORIZED_TYPE,
                        AppSyncAuth.fieldUnauthorizedMessage(field.fieldName(), field.typeName())));
            }
        }
        return denied;
    }

    private boolean isDenied(PlannedField field, AppSyncAuthContext auth, Predicate<PlannedField> iamPermission) {
        if (isDeniedField(field, auth)) {
            return true;
        }
        if (!modeAllowed(field, auth)) {
            return true;
        }
        return auth.authenticationType() == AuthenticationType.AWS_IAM && !iamPermission.test(field);
    }

    private boolean isDeniedField(PlannedField field, AppSyncAuthContext auth) {
        Set<String> denied = auth.deniedFields();
        if (denied.isEmpty()) {
            return false;
        }
        if (denied.contains(field.typeName() + "." + field.fieldName())) {
            return true;
        }
        String arn = IamAuthValidator.fieldArn(
                auth.region(), auth.accountId(), auth.graphqlApi().getApiId(), field.typeName(), field.fieldName());
        return denied.contains(arn);
    }

    private boolean modeAllowed(PlannedField field, AppSyncAuthContext auth) {
        List<AppSyncAuthRequirements.AuthRequirement> requirements =
                AppSyncAuthRequirements.requirementsFrom(toDirectiveUse(field.directives()), auth.graphqlApi());
        if (requirements.isEmpty()) {
            requirements =
                    AppSyncAuthRequirements.requirementsFrom(toDirectiveUse(field.typeDirectives()), auth.graphqlApi());
        }
        if (requirements.isEmpty()) {
            return auth.authenticationType() == auth.graphqlApi().getAuthenticationType();
        }
        for (AppSyncAuthRequirements.AuthRequirement requirement : requirements) {
            if (requirement.mode() == auth.authenticationType()
                    && AppSyncAuthRequirements.groupsAllowed(requirement, auth)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<AppSyncAuthRequirements.DirectiveUse> toDirectiveUse(List<PlannedDirective> directives) {
        List<AppSyncAuthRequirements.DirectiveUse> uses = new ArrayList<>();
        for (PlannedDirective directive : directives) {
            List<String> groups = List.of();
            if (directive.args() instanceof Map<?, ?> args) {
                Object raw = args.get("cognito_groups");
                if (raw instanceof List<?> list) {
                    groups = list.stream().map(String::valueOf).toList();
                }
            }
            uses.add(new AppSyncAuthRequirements.DirectiveUse(directive.name(), groups));
        }
        return uses;
    }
}
