package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.HandlerRequest;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.TagChange;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.TaggingRequest;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CloudFormationServiceRole;
import io.floci.aws.services.cloudformation.provisioners.ApiGatewayRoutingRuleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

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
public class CloudControlHandlerAuthorizer {

    private static final Logger LOG = Logger.getLogger(CloudControlHandlerAuthorizer.class);
    private static final String LIST_MEMBER = "[]";
    /** Where a schema holds its properties, which its pointers start with and a resource's model does not have. */
    private static final String SCHEMA_PROPERTIES = "/properties";

    private final IamEnforcementFilter enforcement;
    /** A request's role, which CloudFormation assumes: Cloud Control runs its handlers. */
    private final CloudFormationServiceRole serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final CfnResourceDispatcher provisioner;

    @Inject
    CloudControlHandlerAuthorizer(IamEnforcementFilter enforcement, CloudFormationServiceRole serviceRoles,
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
    public record Refusal(HandlerRequest request, String message) {
    }

    /** Who a handler's call is made as, whose policies decide it: the request's role, or its caller. */
    public interface HandlerPrincipal {

        /** Why {@code action} on {@code resource}, with the condition keys {@code keys}, is refused, or empty. */
        Optional<String> refusal(String action, String resource, Map<String, List<String>> keys);

        /** How a request the call has its service make to another, on what the resource's record holds, is decided. */
        HeldDecision held();
    }

    /** {@code roleArn}, which the handler's call is made as in {@code region}. */
    public HandlerPrincipal role(String roleArn, String region) {
        return new HandlerPrincipal() {
            @Override
            public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
                return roleAccess.refusal(roleArn, action, resource, region, keys);
            }

            @Override
            public HeldDecision held() {
                return roleAccess.heldDecision(roleArn);
            }
        };
    }

    /**
     * {@code roleArn} as {@link #role}, acting as its session {@code sessionName}, which a refusal of its call names
     * as the caller.
     */
    public HandlerPrincipal session(String roleArn, String region, String sessionName) {
        HandlerPrincipal role = role(roleArn, region);
        String sessionArn = RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + sessionName;
        return new HandlerPrincipal() {
            @Override
            public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
                return role.refusal(action, resource, keys)
                        .map(message -> AccessDeniedMessages.withCaller(message, sessionArn));
            }

            @Override
            public HeldDecision held() {
                return role.held();
            }
        };
    }

    /** Whether IAM enforcement is on, so a handler's call is decided. */
    public boolean enforces() {
        return enforcement.enforces();
    }

    /**
     * The caller of the current request, with a temporary session from its credentials, decided on any thread after
     * the request was answered, as a call the service whose endpoint is {@code endpoint} makes for it
     * ({@link IamEnforcementFilter#keyedRequestCheck}). Asked on the request's thread.
     */
    public HandlerPrincipal deferredCaller(String endpoint) {
        IamEnforcementFilter.KeyedRequestCheck check = enforcement.keyedRequestCheck();
        return new HandlerPrincipal() {
            @Override
            public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
                return check.refusal(endpoint, action, resource, keys);
            }

            @Override
            public HeldDecision held() {
                return HeldDecision.unlessUnusable(held -> check.refusal(endpoint, held.use().action(), held.target(),
                        held.context()));
            }
        };
    }

    /**
     * The request's role, as the session Cloud Control makes its handler's calls under
     * ({@link CloudControlHandlerRefusals#sessionName}), or its caller on the request's thread where it names none.
     */
    private HandlerPrincipal principal(String roleArn, String region) {
        if (roleArn != null && !roleArn.isBlank()) {
            return CloudControlHandlerRefusals.sessionName()
                    .map(session -> session(roleArn, region, session))
                    .orElseGet(() -> role(roleArn, region));
        }
        return new HandlerPrincipal() {
            @Override
            public Optional<String> refusal(String action, String resource, Map<String, List<String>> keys) {
                return enforcement.serviceRequestRefusal(action, resource, keys);
            }

            @Override
            public HeldDecision held() {
                return HeldDecision.unlessUnusable(held ->
                        enforcement.serviceRequestRefusal(held.use().action(), held.target(), held.context()));
            }
        };
    }

    /** What decides an update before its handler runs. */
    @FunctionalInterface
    interface UpdateAuthorization {

        /**
         * Why a call the update handler makes to take a resource from {@code before} to {@code after} is refused, or
         * empty when none is; {@code model} is the properties the resource is known by.
         */
        Optional<Refusal> refusal(JsonNode model, JsonNode before, JsonNode after);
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
     * Refuses a request whose {@code roleArn} CloudFormation cannot assume, before its handler runs, as AWS's
     * evaluation suite records it ({@link CloudControlHandlerRefusals#unassumableRole}). A request naming no role
     * passes.
     *
     * @throws AwsException as the refusal the suite records
     */
    void requireAssumable(String roleArn, String accountId) {
        if (roleArn == null || roleArn.isBlank()) {
            return;
        }
        serviceRoles.refusal(roleArn, accountId).ifPresent(reason -> {
            LOG.infov("IAM enforcement DENY: Cloud Control request: {0}", reason);
            throw CloudControlHandlerRefusals.unassumableRole(roleArn);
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
                return createRefusal(typeName, desiredState, principal(roleArn, region), region, accountId,
                        () -> provisioner.generateStandaloneName(typeName, desiredState));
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

    /**
     * Whether the create handler's call for {@code desiredState} names its resource by a name the properties leave out,
     * one the handler generates.
     */
    public static boolean leavesNameOut(String typeName, JsonNode desiredState) {
        return CloudControlHandlerRequests.of(typeName, Handler.CREATE).stream()
                .flatMap(request -> request.members().values().stream())
                .anyMatch(property -> isBlank(JsonNodes.asText(desiredState.path(property), null)));
    }

    /**
     * Why the create handler's call for {@code desiredState} is refused as {@code principal}, or empty. A name it
     * leaves out is {@code generatedName}'s.
     */
    public Optional<Refusal> createRefusal(String typeName, JsonNode desiredState, HandlerPrincipal principal,
                                           String region, String accountId, Supplier<String> generatedName) {
        return refusal(typeName, Handler.CREATE, desiredState, principal, region, accountId, request -> {
            Map<String, String> values = new HashMap<>();
            for (String property : request.members().values()) {
                String value = JsonNodes.asText(desiredState.path(property), null);
                // A required name the request leaves out is one no policy names, and the handler refuses the request.
                values.put(property, isBlank(value) ? generatedName.get() : value);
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
        return refusal(typeName, handler, identifier, model, principal(roleArn, region), region, accountId);
    }

    /**
     * Why a call the update handler makes to take the resource {@code identifier} names from {@code before} to
     * {@code after} is refused, or empty: its own call, then those changing the resource's tags, in the order a
     * stack's update decides them.
     *
     * @param model as for {@link #refusal}
     */
    Optional<Refusal> updateRefusal(String typeName, String identifier, JsonNode model, JsonNode before,
                                    JsonNode after, String roleArn, String region, String accountId) {
        HandlerPrincipal principal = principal(roleArn, region);
        return refusal(typeName, Handler.UPDATE, identifier, model, principal, region, accountId)
                .or(() -> taggingRefusal(typeName, identifier, model, before, after, principal, region, accountId));
    }

    /** As above, decided as {@code principal}. */
    public Optional<Refusal> refusal(String typeName, Handler handler, String identifier, JsonNode model,
                                     HandlerPrincipal principal, String region, String accountId) {
        return refusal(typeName, handler, null, principal, region, accountId,
                request -> identified(request.identifier(), identifier, model));
    }

    /**
     * Why {@code roleArn}, or the caller when it is null, may not make the call the list handler of {@code typeName}
     * makes, or empty: the handler is called with the request's resource model ({@code ResourceModel}), so a member is
     * given by the property of the model it reads, and one the model leaves out is left out of the request.
     */
    Optional<Refusal> listingRefusal(String typeName, JsonNode resourceModel, String roleArn, String region,
                                     String accountId) {
        return refusal(typeName, Handler.LIST, null, principal(roleArn, region), region, accountId,
                request -> modelled(request.identifier(), resourceModel));
    }

    /**
     * Why a call an update of the resource {@code identifier} names makes to change its tags, from those
     * {@code before} gives to those {@code after} gives, is refused, or empty: the call for the tags it adds or gives
     * another value, with them as the request's tags, then the one for the keys it no longer declares, with them as
     * its tag keys, as AWS's emulator of CloudFormation makes them ({@code tag_delta}'s {@code added}, then its
     * {@code removed}). Each is the one {@link CloudControlHandlerRequests#tagging} gives, and a side it gives none for
     * is not decided.
     *
     * @param model the properties the resource was created with, or null; as for {@link #refusal}
     */
    public Optional<Refusal> taggingRefusal(String typeName, String identifier, JsonNode model, JsonNode before,
                                            JsonNode after, HandlerPrincipal principal, String region,
                                            String accountId) {
        if (!enforcement.enforces() || before == null || after == null) {
            return Optional.empty();
        }
        Map<String, String> was = tags(typeName, before);
        Map<String, String> now = tags(typeName, after);
        Map<String, String> added = new LinkedHashMap<>();
        now.forEach((key, value) -> {
            if (!value.equals(was.get(key))) {
                added.put(key, value);
            }
        });
        List<String> removed = was.keySet().stream().filter(key -> !now.containsKey(key)).toList();
        Optional<Refusal> refused = added.isEmpty() ? Optional.empty()
                : taggingRefusal(typeName, TagChange.TAG, identifier, model,
                        IamConditionContextResolver.requestTagKeys(added), principal, region, accountId);
        if (refused.isPresent() || removed.isEmpty()) {
            return refused;
        }
        return taggingRefusal(typeName, TagChange.UNTAG, identifier, model,
                IamConditionContextResolver.removedTagKeys(removed), principal, region, accountId);
    }

    private Optional<Refusal> taggingRefusal(String typeName, TagChange change, String identifier, JsonNode model,
                                             Map<String, List<String>> tagKeys, HandlerPrincipal principal,
                                             String region, String accountId) {
        TaggingRequest tagging = CloudControlHandlerRequests.tagging(typeName, change).orElse(null);
        if (tagging == null) {
            return Optional.empty();
        }
        HandlerRequest request = tagging.request();
        Map<String, String> values = identified(request.identifier(), identifier, model);
        ObjectNode body = body(request, values);
        String namespace = request.call().substring(0, request.call().indexOf(':'));
        tagging.arns().forEach((member, arn) -> {
            Map<String, String> filling = new HashMap<>();
            arn.fill().forEach((variable, property) -> {
                String value = values.get(property);
                if (value != null) {
                    filling.put(variable, value);
                }
            });
            RequestResources.namedArn(namespace, arn.type(), filling, AwsRegions.partitionFor(region), region,
                    accountId).ifPresent(built -> body.put(member, built));
        });
        return decide(typeName, "update " + change, request, body, tagKeys, principal, region, accountId);
    }

    /**
     * The properties of a {@code typeName} resource the decision of {@code handler}'s call reads, by name: those giving
     * the members naming its resource and the condition keys it sets, those of its primary identifier, and the one its
     * tags are in.
     */
    public static Set<String> decidingProperties(String typeName, Handler handler) {
        Set<String> properties = new LinkedHashSet<>();
        CloudControlHandlerRequests.of(typeName, handler).ifPresent(request -> {
            properties.addAll(request.members().values());
            properties.addAll(request.conditions().values());
            properties.addAll(request.identifier());
        });
        CfnHandlerPermissions.tagging(typeName).map(CfnHandlerPermissions.Tagging::property)
                .filter(property -> property.startsWith(SCHEMA_PROPERTIES + "/"))
                .map(property -> property.substring(SCHEMA_PROPERTIES.length() + 1).split("/", 2)[0])
                .ifPresent(properties::add);
        return properties;
    }

    /** The value of each property of the primary identifier; one that nothing gives is left out. */
    private static Map<String, String> identified(List<String> properties, String identifier, JsonNode model) {
        Map<String, String> values = modelled(properties, model);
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

    /** The value {@code model} gives each of {@code properties}, where it gives one. */
    private static Map<String, String> modelled(List<String> properties, JsonNode model) {
        Map<String, String> values = new HashMap<>();
        for (String property : properties) {
            String value = model == null ? null : JsonNodes.asText(model.path(property), null);
            if (value != null && !value.isBlank()) {
                values.put(property, value);
            }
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
    private Optional<Refusal> refusal(String typeName, Handler handler, JsonNode desiredState,
                                      HandlerPrincipal principal, String region, String accountId,
                                      PropertyValues values) {
        if (!enforcement.enforces()) {
            return Optional.empty();
        }
        HandlerRequest request = CloudControlHandlerRequests.of(typeName, handler).orElse(null);
        if (request == null) {
            return Optional.empty();
        }
        ObjectNode body = body(request, values.of(request));
        if (ApiGatewayRoutingRuleCfnProvisioner.TYPE.equals(typeName)) {
            ApiGatewayRoutingRuleCfnProvisioner.requestMembers(region,
                    JsonNodes.asText(body.path("DomainNameArn"), null),
                    JsonNodes.asText(body.path("RoutingRuleArn"), null)).forEach(body::put);
        }
        if (desiredState != null) {
            request.conditions().forEach((member, property) -> {
                if (desiredState.hasNonNull(property)) {
                    body.set(member, desiredState.get(property));
                }
            });
        }
        Map<String, List<String>> tagKeys = desiredState == null
                || IamConditionContextResolver.taggingActions(request.call()).isEmpty() ? Map.of()
                : IamConditionContextResolver.requestTagKeys(tags(typeName, desiredState));
        return decide(typeName, handler, request, body, tagKeys, principal, region, accountId);
    }

    /** Why the call {@code request} makes with {@code body} and the tag keys {@code tagKeys} is refused, or empty. */
    private Optional<Refusal> decide(String typeName, Object handler, HandlerRequest request, ObjectNode body,
                                     Map<String, List<String>> tagKeys, HandlerPrincipal principal, String region,
                                     String accountId) {
        SentRequest sent = SentRequest.json(body);
        Optional<String> refused = roleAccess.requestRefusalAs(request.call(), sent, AwsRegions.partitionFor(region),
                region, accountId, (check, context) -> {
                    Map<String, List<String>> keys = new HashMap<>(context);
                    keys.putAll(tagKeys);
                    return principal.refusal(check.action(), check.resource(), keys);
                }, principal.held());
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
