package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.HandlerPrincipal;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.Refusal;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Decides the call a stack resource's handler makes, as the principal the stack's operation acts as: "CloudFormation
 * uses the role's credentials to make calls on your behalf" ({@code RoleARN}), and with none, "a temporary session
 * that's generated from your user credentials". The call is the one AWS says each handler makes
 * ({@link CloudControlHandlerAuthorizer}, as Cloud Control decides it); a type or a handler it gives none for is not
 * decided. A refusal is reported as CloudFormation reports it ({@link CfnHandlerRefusals}). Before a resource is
 * created or updated, the roles its properties hand to its service are decided as the principal the stack acts as
 * ({@link #passRoleRefusal}).
 */
@ApplicationScoped
public class StackHandlerAuthorizer {

    private static final Logger LOG = Logger.getLogger(StackHandlerAuthorizer.class);

    /**
     * The resource attribute holding the values of its type's primary identifier the stack provisioned it with, as
     * JSON: its delete handler is decided with them, as its other identifier properties are not in its physical id.
     */
    public static final String MODEL_ATTR = "__FlociHandlerModel";

    /** The same, of the resource an update replaced, until the update's cleanup deletes it. */
    public static final String REPLACED_MODEL_ATTR = "__FlociReplacedHandlerModel";

    /**
     * The resource attribute marking a resource whose update in place failed, which the stack put back as it was: its
     * rollback still calls its update handler, "the rollback's own property restore" AWS's evaluation suite records as
     * an {@code UPDATE_COMPLETE} of the resource after its {@code UPDATE_FAILED}.
     */
    public static final String FAILED_UPDATE_ATTR = "__FlociFailedHandlerUpdate";

    private final CloudControlHandlerAuthorizer handlers;

    @Inject
    public StackHandlerAuthorizer(CloudControlHandlerAuthorizer handlers) {
        this.handlers = handlers;
    }

    /** Who a stack operation's handlers make their calls as, given the role in force for it. */
    @FunctionalInterface
    public interface Acting {

        /** The role {@code roleArn}, or the operation's caller where it is null; null for no one. */
        HandlerPrincipal principal(String roleArn);
    }

    /**
     * Who the stack operation the current request asks for acts as, decided on any thread after it was answered: the
     * request's caller is captured now, so it is asked on the request's thread. A role's session is the one
     * CloudFormation makes its calls under ({@link CfnHandlerRefusals#sessionName}), which a refusal names. With IAM
     * enforcement off no one is, and nothing is decided.
     */
    public Acting acting(String region) {
        if (!handlers.enforces()) {
            return roleArn -> null;
        }
        HandlerPrincipal caller = new Caller(handlers.deferredCaller(CloudFormationServiceRole.SERVICE));
        return roleArn -> roleArn == null || roleArn.isBlank() ? caller : session(roleArn, region);
    }

    /** The operation's caller, which a stack operation naming no role acts as. */
    private record Caller(HandlerPrincipal principal) implements HandlerPrincipal {

        @Override
        public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
            return principal.refusal(action, resource, keys);
        }

        @Override
        public HeldDecision held() {
            return principal.held();
        }
    }

    /**
     * Why {@code principal} may not hand the resource of {@code typeName} whose resolved properties are
     * {@code properties} the roles they name, before a call of {@code handler}, as CloudFormation reports it, or
     * empty: each role they name is decided with the vendored action, as AWS's emulator decides it, where it decides
     * it ({@link CfnHandlerRefusals#passesRoles}). The service the roles go to is the one every call the handler
     * makes that passes a role names, from the passed role table ({@link RequestChecks#passedToContext}).
     */
    public Optional<String> passRoleRefusal(String typeName, Handler handler, JsonNode properties,
                                            HandlerPrincipal principal) {
        if (principal == null || properties == null
                || !CfnHandlerRefusals.passesRoles(handler, principal instanceof Caller)) {
            return Optional.empty();
        }
        List<String> roles = CfnHandlerRefusals.passedRoles(properties);
        if (roles.isEmpty()) {
            return Optional.empty();
        }
        Map<String, List<String>> keys = CfnHandlerPermissions.of(typeName, handler)
                .map(RequestChecks::passedToContext).orElse(Map.of());
        for (String role : roles) {
            Optional<String> refused = principal.refusal(CfnHandlerRefusals.passRoleAction(), role, keys);
            if (refused.isPresent()) {
                LOG.infov("IAM enforcement DENY: {0} handler of {1} passing {2}: {3}", handler, typeName, role,
                        refused.get());
                return refused.map(message -> CfnHandlerRefusals.passRoleReason(typeName, message));
            }
        }
        return Optional.empty();
    }

    private HandlerPrincipal session(String roleArn, String region) {
        return handlers.session(roleArn, region, CfnHandlerRefusals.sessionName());
    }

    /**
     * Why {@code principal} may not make the call the create handler of {@code typeName} makes for {@code properties},
     * as CloudFormation reports it, or empty. A name the properties leave out is {@code generatedName}'s.
     */
    public Optional<String> createRefusal(String typeName, JsonNode properties, HandlerPrincipal principal,
                                          String region, String accountId, Supplier<String> generatedName) {
        return handlers.createRefusal(typeName, properties, principal, region, accountId, generatedName)
                .map(StackHandlerAuthorizer::reason);
    }

    /**
     * Why {@code principal} may not make the call {@code handler} of {@code typeName} makes on the resource
     * {@code identifier} names, whose properties are {@code model}, as CloudFormation reports it, or empty.
     */
    public Optional<String> refusal(String typeName, Handler handler, String identifier, JsonNode model,
                                    HandlerPrincipal principal, String region, String accountId) {
        return handlers.refusal(typeName, handler, identifier, model, principal, region, accountId)
                .map(StackHandlerAuthorizer::reason);
    }

    /**
     * Why {@code principal} may not make a call the update of the resource {@code identifier} names makes to change its
     * tags, from those {@code before} gives to those {@code after} gives, as CloudFormation reports it, or empty
     * ({@link CloudControlHandlerAuthorizer#taggingRefusal}).
     */
    public Optional<String> taggingRefusal(String typeName, String identifier, JsonNode model, JsonNode before,
                                           JsonNode after, HandlerPrincipal principal, String region,
                                           String accountId) {
        return handlers.taggingRefusal(typeName, identifier, model, before, after, principal, region, accountId)
                .map(StackHandlerAuthorizer::reason);
    }

    /** Whether AWS says which call a handler of {@code typeName} makes, so a stack decides it. */
    public static boolean decides(String typeName) {
        for (Handler handler : Handler.values()) {
            if (CloudControlHandlerRequests.of(typeName, handler).isPresent()) {
                return true;
            }
        }
        return false;
    }

    /**
     * The values of {@code typeName}'s primary identifier {@code desired}, a resource's resolved properties, gives, as
     * JSON, or null when it gives none.
     */
    public static String model(String typeName, JsonNode desired) {
        ObjectNode model = JacksonConfig.jsonMapper().createObjectNode();
        for (Handler handler : Handler.values()) {
            CloudControlHandlerRequests.of(typeName, handler).ifPresent(request -> request.identifier().forEach(
                    property -> {
                        JsonNode value = desired.path(property);
                        if (value.isString() && !value.stringValue().isBlank()) {
                            model.set(property, value);
                        }
                    }));
        }
        return model.isEmpty() ? null : model.toString();
    }

    /** The model {@code attributes} hold under {@code attribute}, or null when they hold none or not as JSON. */
    public static JsonNode model(Map<String, String> attributes, String attribute) {
        String model = attributes == null ? null : attributes.get(attribute);
        if (model == null) {
            return null;
        }
        try {
            return JacksonConfig.jsonMapper().readTree(model);
        } catch (JacksonException ignored) {
            return null;
        }
    }

    /**
     * Decides the create of the stack resource {@code logicalId}, of {@code typeName}, whose resolved properties are
     * {@code desired}: before it is provisioned, where they name what it makes, and otherwise when the provisioner
     * generates its name, as {@code finalName} gives the name the resource gets from it.
     */
    public CreateCheck create(String typeName, String logicalId, JsonNode desired, HandlerPrincipal principal,
                              String region, String accountId, UnaryOperator<String> finalName) {
        return new CreateCheck(typeName, logicalId, desired, principal, region, accountId, finalName);
    }

    /** The decision of one stack resource's create; see {@link #create}. It runs on the thread provisioning it. */
    public final class CreateCheck {

        private final String typeName;
        private final String logicalId;
        private final JsonNode desired;
        private final HandlerPrincipal principal;
        private final String region;
        private final String accountId;
        private final UnaryOperator<String> finalName;
        private final boolean namesGenerated;
        private Optional<String> refusal = Optional.empty();
        private boolean decided;

        private CreateCheck(String typeName, String logicalId, JsonNode desired, HandlerPrincipal principal,
                            String region, String accountId, UnaryOperator<String> finalName) {
            this.typeName = typeName;
            this.logicalId = logicalId;
            this.desired = desired;
            this.principal = principal;
            this.region = region;
            this.accountId = accountId;
            this.finalName = finalName;
            this.namesGenerated = CloudControlHandlerAuthorizer.leavesNameOut(typeName, desired);
        }

        /** The refusal decided before the provision, where the properties name what the create makes, or empty. */
        public Optional<String> beforeProvision() {
            return namesGenerated ? Optional.empty() : decide(null);
        }

        /**
         * Told each name the provisioner generates, with the logical id it is for: the first of this resource's decides
         * the create, and a refusal is thrown, so the provisioner makes no call with it.
         */
        public void generated(String forLogicalId, String name) {
            if (!namesGenerated || !logicalId.equals(forLogicalId)) {
                return;
            }
            if (!decided) {
                decide(finalName.apply(name));
            }
            refusal.ifPresent(reason -> {
                throw new IllegalStateException(reason);
            });
        }

        /** The refusal decided, before the provision or at the name it generated, or empty. */
        public Optional<String> refusal() {
            return refusal;
        }

        private Optional<String> decide(String name) {
            decided = true;
            refusal = createRefusal(typeName, desired, principal, region, accountId, () -> name);
            return refusal;
        }
    }

    private static String reason(Refusal refusal) {
        String call = refusal.request().call();
        int colon = call.indexOf(':');
        return CfnHandlerRefusals.reason(IamAuthorizedActions.scopesOf(call.substring(0, colon)),
                call.substring(colon + 1), refusal.message());
    }
}
