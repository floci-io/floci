package io.floci.aws.services.iot;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;

/**
 * A CreateTopicRule or ReplaceTopicRule request sends its {@code TopicRulePayload} as the whole body, botocore's
 * {@code payload}, and Floci also takes it wrapped under {@code topicRulePayload}. This unwraps that form once the
 * request's signature is checked, which hashes the body as sent, and before IAM reads the body, so IAM checks the roles
 * of the rule the handler makes ({@code actions[].republish.roleArn} and the others) whichever form the caller sends.
 */
@Provider
@Priority(Priorities.AUTHORIZATION)
public class IotTopicRulePayloadFilter implements ContainerRequestFilter {

    private static final String WRAPPER = "topicRulePayload";
    private static final Set<String> TOPIC_RULE_METHODS = Set.of("createTopicRule", "createTopicRulePost",
            "replaceTopicRule");

    private final ResourceInfo resourceInfo;
    private final ObjectMapper objectMapper;

    @Inject
    public IotTopicRulePayloadFilter(@Context ResourceInfo resourceInfo, ObjectMapper objectMapper) {
        this.resourceInfo = resourceInfo;
        this.objectMapper = objectMapper;
    }

    @Override
    public void filter(ContainerRequestContext ctx) throws IOException {
        if (!IotController.class.equals(resourceInfo.getResourceClass()) || resourceInfo.getResourceMethod() == null
                || !TOPIC_RULE_METHODS.contains(resourceInfo.getResourceMethod().getName())) {
            return;
        }
        InputStream in = ctx.getEntityStream();
        if (in == null) {
            return;
        }
        byte[] body = in.readAllBytes();
        ctx.setEntityStream(new ByteArrayInputStream(unwrapped(body)));
    }

    /** The payload a body wraps under {@code topicRulePayload}, or the body as it is; a malformed one is left as sent. */
    byte[] unwrapped(byte[] body) {
        try {
            JsonNode request = objectMapper.readTree(body);
            return request != null && request.isObject() && request.has(WRAPPER)
                    ? objectMapper.writeValueAsBytes(request.get(WRAPPER)) : body;
        } catch (JacksonException ignored) {
            // Safe: the handler reads the same bytes and refuses a malformed body with InvalidRequestException.
            return body;
        }
    }
}
