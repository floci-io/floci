package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.HandlerRequest;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides the call a resource handler makes to the service behind its resource. Cloud Control makes it with the
 * request's {@code RoleArn}, or with "a temporary session created using your AWS user credentials" when the request
 * names none (API reference, {@code CreateResource}), so the role's policies or the caller's have to allow it on the
 * resource, as they would the same request made directly ({@link RoleResourceAccessAuthorizer#requestRefusalAs}).
 *
 * <p>Only the calls {@link CloudControlHandlerRequests} gives are decided. The schema of a type lists every permission
 * its handler may need, so refusing a request for lacking one of the others would refuse some that AWS serves.
 *
 * <p>Only active with IAM enforcement on.
 */
@ApplicationScoped
class CloudControlHandlerAuthorizer {

    private static final Logger LOG = Logger.getLogger(CloudControlHandlerAuthorizer.class);
    /** The service that assumes a request's role: Cloud Control runs CloudFormation's handlers. */
    private static final String SERVICE = "cloudformation";
    private static final String LIST_MEMBER = "[]";
    /** Where a schema holds its properties, which its pointers start with and a resource's model does not have. */
    private static final String SCHEMA_PROPERTIES = "/properties";

    private final IamEnforcementFilter enforcement;
    private final ServiceRoleAuthorizer serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final CfnResourceDispatcher provisioner;

    @Inject
    CloudControlHandlerAuthorizer(IamEnforcementFilter enforcement, ServiceRoleAuthorizer serviceRoles,
                                  RoleResourceAccessAuthorizer roleAccess, CfnResourceDispatcher provisioner) {
        this.enforcement = enforcement;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.provisioner = provisioner;
    }

    /**
     * A handler's call that was refused.
     *
     * @param request what the handler called
     * @param message the access denied message of the service it called
     */
    record Refusal(HandlerRequest request, String message) {
    }

    /** What decides a create before its handler runs. */
    @FunctionalInterface
    interface CreateAuthorization {

        /** Why the create handler's call for {@code desiredState} is refused, or empty when it is not. */
        Optional<Refusal> refusal(JsonNode desiredState);

        /** The desired state to decide and to create. */
        default JsonNode named(JsonNode desiredState) {
            return desiredState;
        }
    }

    /**
     * Refuses a request whose {@code roleArn} CloudFormation cannot assume, before its handler runs. A request naming
     * no role passes.
     *
     * @throws AwsException as {@code AccessDeniedException}
     */
    void requireAssumable(String roleArn, String accountId) {
        if (roleArn == null || roleArn.isBlank()) {
            return;
        }
        serviceRoles.refusal(roleArn, accountId, ServicePrincipals.of(SERVICE), null, List.of()).ifPresent(reason -> {
            LOG.infov("IAM enforcement DENY: Cloud Control request: {0}", reason);
            throw new AwsException("AccessDeniedException", "Unable to assume role " + roleArn + ": the role is "
                    + "either invalid or does not grant CloudFormation permission to assume it", 400);
        });
    }

    /**
     * Decides the creates of a request, whose generated name is one its check and its handler share.
     *
     * @param roleArn the request's role, or null when it names none
     */
    CreateAuthorization creates(String typeName, String roleArn, String region, String accountId) {
        return new CreateAuthorization() {
            @Override
            public JsonNode named(JsonNode desiredState) {
                return withGeneratedName(typeName, desiredState);
            }

            @Override
            public Optional<Refusal> refusal(JsonNode desiredState) {
                return createRefusal(typeName, desiredState, roleArn, region, accountId);
            }
        };
    }

    /** {@code desiredState} with the name it leaves out generated, or as it is with enforcement off. */
    private JsonNode withGeneratedName(String typeName, JsonNode desiredState) {
        HandlerRequest request = CloudControlHandlerRequests.of(typeName, Handler.CREATE).orElse(null);
        if (!enforcement.enforces() || request == null || !desiredState.isObject()) {
            return desiredState;
        }
        ObjectNode named = ((ObjectNode) desiredState).deepCopy();
        for (String property : request.generated()) {
            if (isBlank(JsonNodes.asText(desiredState.path(property), null))) {
                named.put(property, provisioner.generateStandaloneName(typeName, desiredState));
            }
        }
        return named;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Why the create handler's call for {@code desiredState} is refused, or empty when it is not. */
    private Optional<Refusal> createRefusal(String typeName, JsonNode desiredState, String roleArn, String region,
                                            String accountId) {
        return refusal(typeName, Handler.CREATE, desiredState, roleArn, region, accountId, request -> {
            Map<String, String> values = new HashMap<>();
            for (String property : request.members().values()) {
                String value = JsonNodes.asText(desiredState.path(property), null);
                // A required name the request leaves out is one no policy names, and the handler refuses the request.
                values.put(property, isBlank(value) ? provisioner.generateStandaloneName(typeName, desiredState)
                        : value);
            }
            return values;
        });
    }

    /**
     * Why the call {@code handler} makes for the resource {@code identifier} names is refused, or empty when it is not.
     *
     * @param model the properties the resource was created with, or null when they are not known. They give the
     *              identifier's other properties where {@code identifier} is one of them alone.
     */
    Optional<Refusal> refusal(String typeName, Handler handler, String identifier, JsonNode model, String roleArn,
                              String region, String accountId) {
        return refusal(typeName, handler, null, roleArn, region, accountId,
                request -> identified(request.identifier(), identifier, model));
    }

    /** The value of each property of the primary identifier; one that nothing gives is left out. */
    private static Map<String, String> identified(List<String> properties, String identifier, JsonNode model) {
        Map<String, String> values = new HashMap<>();
        for (String property : properties) {
            String value = model == null ? null : JsonNodes.asText(model.path(property), null);
            if (value != null && !value.isBlank()) {
                values.put(property, value);
            }
        }
        // The model tells a composite identifier from a name that has the separator in it, as a log stream's may.
        String[] parts = identifier.split("\\|", -1);
        if (parts.length == properties.size() && agree(properties, parts, values)) {
            for (int i = 0; i < parts.length; i++) {
                values.put(properties.get(i), parts[i]);
            }
            return values;
        }
        List<String> missing = properties.stream().filter(property -> !values.containsKey(property)).toList();
        if (missing.size() == 1) {
            values.put(missing.getFirst(), identifier);
        }
        return values;
    }

    /** Whether {@code parts} give each property in {@code values} the value it has there. */
    private static boolean agree(List<String> properties, String[] parts, Map<String, String> values) {
        for (int i = 0; i < parts.length; i++) {
            String value = values.get(properties.get(i));
            if (value != null && !value.equals(parts[i])) {
                return false;
            }
        }
        return true;
    }

    /** The tags {@code desiredState} gives the resource, in the property its schema names, as a list or as a map. */
    private static Map<String, String> tags(String typeName, JsonNode desiredState) {
        String property = CfnHandlerPermissions.tagging(typeName).map(CfnHandlerPermissions.Tagging::property)
                .orElse(null);
        if (property == null) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode given = desiredState.at(property.substring(SCHEMA_PROPERTIES.length()));
        if (given.isObject()) {
            given.properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue(), "")));
        } else {
            for (JsonNode tag : given) {
                String key = JsonNodes.asText(tag.path("Key"), null);
                if (key != null) {
                    tags.put(key, JsonNodes.asText(tag.path("Value"), ""));
                }
            }
        }
        return tags;
    }

    /** The values a request's properties take. */
    @FunctionalInterface
    private interface PropertyValues {
        Map<String, String> of(HandlerRequest request);
    }

    /**
     * {@code desiredState} is what a create makes, whose tags and other values the call's condition keys read, or null
     * for a handler given the identifier alone.
     */
    private Optional<Refusal> refusal(String typeName, Handler handler, JsonNode desiredState, String roleArn,
                                      String region, String accountId, PropertyValues values) {
        if (!enforcement.enforces()) {
            return Optional.empty();
        }
        HandlerRequest request = CloudControlHandlerRequests.of(typeName, handler).orElse(null);
        if (request == null) {
            return Optional.empty();
        }
        ObjectNode body = body(request, values.of(request));
        if (desiredState != null) {
            request.conditions().forEach((member, property) -> {
                if (desiredState.hasNonNull(property)) {
                    body.set(member, desiredState.get(property));
                }
            });
        }
        SentRequest sent = SentRequest.json(body);
        Map<String, List<String>> tagKeys = desiredState == null
                || IamConditionContextResolver.taggingActions(request.call()).isEmpty() ? Map.of()
                : IamConditionContextResolver.requestTagKeys(tags(typeName, desiredState));
        boolean asRole = roleArn != null && !roleArn.isBlank();
        Optional<String> refused = roleAccess.requestRefusalAs(request.call(), sent, AwsRegions.partitionFor(region),
                region, accountId, (check, context) -> {
                    Map<String, List<String>> keys = new HashMap<>(context);
                    keys.putAll(tagKeys);
                    return asRole ? roleAccess.refusal(roleArn, check.action(), check.resource(), region, keys)
                            : enforcement.serviceRequestRefusal(check.action(), check.resource(), keys);
                }, asRole ? roleAccess.heldDecision(roleArn) : HeldDecision.unlessUnusable(held ->
                        enforcement.serviceRequestRefusal(held.use().action(), held.target(), held.context())));
        refused.ifPresent(message -> LOG.infov("IAM enforcement DENY: Cloud Control {0} handler of {1}: {2}",
                handler, typeName, message));
        return refused.map(message -> new Refusal(request, message));
    }

    private static ObjectNode body(HandlerRequest request, Map<String, String> values) {
        ObjectNode body = JacksonConfig.jsonMapper().createObjectNode();
        request.members().forEach((member, property) -> {
            String value = values.get(property);
            if (value == null) {
                return;
            }
            if (member.endsWith(LIST_MEMBER)) {
                body.putArray(member.substring(0, member.length() - LIST_MEMBER.length())).add(value);
            } else {
                body.put(member, value);
            }
        });
        return body;
    }
}
