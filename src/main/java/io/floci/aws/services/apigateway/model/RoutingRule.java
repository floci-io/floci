package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
public record RoutingRule(String routingRuleId, String routingRuleArn, int priority,
                          List<Action> actions, List<Condition> conditions) {
    @RegisterForReflection
    public record Action(InvokeApi invokeApi) {}

    @RegisterForReflection
    public record InvokeApi(String apiId, String stage, boolean stripBasePath) {}

    @RegisterForReflection
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Condition(BasePaths matchBasePaths, Headers matchHeaders) {}

    @RegisterForReflection
    public record BasePaths(List<String> anyOf) {}

    @RegisterForReflection
    public record Headers(List<Header> anyOf) {}

    @RegisterForReflection
    public record Header(String header, String valueGlob) {}
}
