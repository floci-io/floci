package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JsonNodes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Validates and caches REST Lambda authorizer policies, then evaluates each requested method. */
@ApplicationScoped
public class RestLambdaAuthorizer {
    private final ObjectMapper objectMapper;
    private final AuthorizerPolicyEvaluator policyEvaluator;
    private final AuthorizerResultCache<CacheKey, Result> cache;

    @Inject
    public RestLambdaAuthorizer(ObjectMapper objectMapper, AuthorizerPolicyEvaluator policyEvaluator) {
        this(objectMapper, policyEvaluator, Clock.systemUTC());
    }

    RestLambdaAuthorizer(ObjectMapper objectMapper, AuthorizerPolicyEvaluator policyEvaluator, Clock clock) {
        this.objectMapper = objectMapper;
        this.policyEvaluator = policyEvaluator;
        this.cache = new AuthorizerResultCache<>(clock);
    }

    record CacheKey(StageScope scope, String deploymentId, String authorizerId, String uri,
                    String type, String identitySource, int ttlSeconds, List<String> identityValues)
            implements AuthorizerResultCache.Key {
        CacheKey {
            identityValues = List.copyOf(identityValues);
        }
    }

    /**
     * What a Lambda authorizer returned. {@code usageIdentifierKey} is the API key a REST API whose
     * {@code apiKeySource} is {@code AUTHORIZER} meters and checks the request with; null when the
     * authorizer returned none.
     */
    record Result(String principalId, String policyDocument, Map<String, Object> context,
                  String usageIdentifierKey) {
        Result {
            context = Map.copyOf(context);
        }

        Result(String principalId, String policyDocument, Map<String, Object> context) {
            this(principalId, policyDocument, context, null);
        }
    }

    Result parse(byte[] payload) throws IOException {
        JsonNode output = objectMapper.readTree(payload);
        if (output == null || !output.isObject() || !output.path("principalId").isString()
                || JsonNodes.asText(output.path("principalId")).isEmpty()) {
            throw new IllegalArgumentException("Authorizer must return a nonempty principalId");
        }
        JsonNode policy = output.path("policyDocument");
        AuthorizerPolicyEvaluator.validate(policy);
        JsonNode usageIdentifierKey = output.path("usageIdentifierKey");
        return new Result(JsonNodes.asText(output.path("principalId")), policy.toString(), parseContext(output.get("context")),
                usageIdentifierKey.isString() ? JsonNodes.asText(usageIdentifierKey) : null);
    }

    private Map<String, Object> parseContext(JsonNode context) {
        if (context == null) {
            return Map.of();
        }
        if (!context.isObject()) {
            throw new IllegalArgumentException("Authorizer context must be an object");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> property : context.properties()) {
            JsonNode value = property.getValue();
            if (!value.isString() && !value.isNumber() && !value.isBoolean()) {
                throw new IllegalArgumentException("Authorizer context must contain scalar values");
            }
            values.put(property.getKey(), objectMapper.convertValue(value, Object.class));
        }
        return values;
    }

    boolean permits(Result result, String methodArn, Map<String, List<String>> conditions) {
        return policyEvaluator.permits(result.policyDocument(), methodArn, conditions);
    }

    Result get(CacheKey key) {
        return cache.get(key);
    }

    AuthorizerResultCache.Invocation<Result> beginInvocation(CacheKey key) {
        return cache.beginInvocation(key);
    }

    void flush(StageScope scope) {
        cache.flush(scope);
    }
}
