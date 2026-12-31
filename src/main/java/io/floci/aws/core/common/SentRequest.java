package io.floci.aws.core.common;

import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A request a service sends another as a role, not an HTTP request of its own (an API Gateway integration's call, a
 * Scheduler target's, a state machine's task): a JSON request's body, or a Query request's form, each parameter's first
 * value as a Query handler reads it. The tables read it as the enforcement filter reads the same request made
 * directly, from its form where it has one and from its body otherwise.
 *
 * @param body the JSON body, or null for a Query request
 * @param form the Query form, or empty for a JSON request
 * @param endpoint the endpoint prefix of the service it is sent to, or null where the sender does not say
 */
public record SentRequest(JsonNode body, Map<String, String> form, String endpoint) {

    public SentRequest {
        form = Map.copyOf(form);
    }

    public SentRequest(JsonNode body, Map<String, String> form) {
        this(body, form, null);
    }

    /** A JSON request of {@code body}. */
    public static SentRequest json(JsonNode body) {
        return new SentRequest(body, Map.of());
    }

    /** This request, sent to the service of the endpoint prefix {@code endpoint}. */
    public SentRequest sentTo(String endpoint) {
        return new SentRequest(body, form, endpoint);
    }

    /** A Query request of {@code params}, each parameter's first value. */
    public static SentRequest form(MultivaluedMap<String, String> params) {
        Map<String, String> form = new LinkedHashMap<>();
        params.forEach((name, values) -> {
            if (values != null && !values.isEmpty() && values.getFirst() != null) {
                form.put(name, values.getFirst());
            }
        });
        return new SentRequest(null, form);
    }

    /**
     * The values the request gives the member at {@code member}, a path into it: a form's parameter, or a list's
     * members, as the filter reads a Query request's ({@link IamConditionContextResolver#formValues}), or a body's. A
     * query parameter, a header or a label of a URI, as the tables spell one, is no member of either, so it gives none.
     */
    public List<String> values(String member) {
        return form.isEmpty() ? IamConditionContextResolver.bodyValues(member, body)
                : IamConditionContextResolver.formValues(form, member);
    }

    /**
     * This request with only its members of the top-level names {@code members}, as one reading those alone sees it: a
     * form's parameters under them included ({@code RawMessage.Data} under {@code RawMessage}), a body's members whole.
     */
    public SentRequest only(Collection<String> members) {
        if (body == null) {
            Map<String, String> kept = new LinkedHashMap<>();
            form.forEach((name, value) -> {
                int dot = name.indexOf('.');
                if (members.contains(dot < 0 ? name : name.substring(0, dot))) {
                    kept.put(name, value);
                }
            });
            return new SentRequest(null, kept, endpoint);
        }
        ObjectNode kept = JsonNodeFactory.instance.objectNode();
        for (String member : members) {
            if (body.isObject() && body.has(member)) {
                kept.set(member, body.get(member));
            }
        }
        return json(kept).sentTo(endpoint);
    }

    /** Whether the request names {@code member}, as the filter asks it: a form's parameter, or a body's member. */
    public boolean names(String member) {
        return form.containsKey(member) || body != null && body.has(member);
    }
}
