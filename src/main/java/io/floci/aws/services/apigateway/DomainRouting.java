package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigateway.model.BasePathMapping;
import io.floci.aws.services.apigateway.model.RoutingRule;
import io.floci.aws.services.apigateway.model.RoutingRule.Action;
import io.floci.aws.services.apigateway.model.RoutingRule.BasePaths;
import io.floci.aws.services.apigateway.model.RoutingRule.Condition;
import io.floci.aws.services.apigateway.model.RoutingRule.Header;
import io.floci.aws.services.apigateway.model.RoutingRule.Headers;
import io.floci.aws.services.apigateway.model.RoutingRule.InvokeApi;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

final class DomainRouting {
    private static final Set<String> RESERVED = Set.of("authorization", "connection", "content-encoding",
            "content-length", "content-location", "forwarded", "keep-alive", "origin", "proxy-authenticate",
            "proxy-authorization", "te", "trailers", "transfer-encoding", "upgrade", "via",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-restapi", "x-apigw-api-id");
    private static final String TOKEN = "[a-zA-Z0-9?!#$%&'.^_`|~-]+";

    private DomainRouting() {}

    static String mode(Object value, boolean v2) {
        if ("ROUTING_RULE_ONLY".equals(value)) return "ROUTING_RULE_ONLY";
        if ((v2 ? "API_MAPPING_ONLY" : "BASE_PATH_MAPPING_ONLY").equals(value)) return "BASE_PATH_MAPPING_ONLY";
        if ((v2 ? "ROUTING_RULE_THEN_API_MAPPING" : "ROUTING_RULE_THEN_BASE_PATH_MAPPING").equals(value)) {
            return "ROUTING_RULE_THEN_BASE_PATH_MAPPING";
        }
        throw invalid("Invalid routingMode");
    }

    static RoutingRule parse(String id, String arn, Map<String, Object> request) {
        if (request == null || !(request.get("priority") instanceof Integer priority)
                || priority < 1 || priority > 1_000_000) {
            throw invalid("Priority must be an integer between 1 and 1000000");
        }
        Map<?, ?> action = object(single(request.get("actions")));
        Map<?, ?> invoke = object(action.get("invokeApi"));
        if (action.size() != 1 || !(invoke.get("apiId") instanceof String api) || api.isBlank()
                || !(invoke.get("stage") instanceof String stage) || stage.isBlank()
                || (invoke.containsKey("stripBasePath") && !(invoke.get("stripBasePath") instanceof Boolean))) {
            throw invalid("Expected one invokeApi action with apiId and stage");
        }
        if (!(request.get("conditions") instanceof List<?> conditions) || conditions.size() > 3) {
            throw invalid("Expected at most three routing conditions");
        }
        List<Condition> parsed = new ArrayList<>();
        boolean hasPath = false;
        int headers = 0;
        for (Object item : conditions) {
            Map<?, ?> condition = object(item);
            if (condition.size() != 1) throw invalid("Expected one condition type");
            if (condition.containsKey("matchBasePaths") && !hasPath) {
                Object path = single(object(condition.get("matchBasePaths")).get("anyOf"));
                if (!(path instanceof String base) || base.length() >= 128
                        || !base.matches("[A-Za-z0-9$_.+!*'()/-]+")
                        || base.startsWith("/") || base.endsWith("/") || base.contains("//")) {
                    throw invalid("Invalid base path");
                }
                parsed.add(new Condition(new BasePaths(List.of(base)), null));
                hasPath = true;
            } else if (condition.containsKey("matchHeaders") && ++headers <= 2) {
                Map<?, ?> pair = object(single(object(condition.get("matchHeaders")).get("anyOf")));
                if (!(pair.get("header") instanceof String name) || !(pair.get("valueGlob") instanceof String glob)
                        || !validHeader(name, glob)) throw invalid("Invalid header condition");
                parsed.add(new Condition(null, new Headers(List.of(new Header(name, glob)))));
            } else {
                throw invalid("Expected at most one base path and two header conditions");
            }
        }
        InvokeApi target = new InvokeApi(api, stage, Boolean.TRUE.equals(invoke.get("stripBasePath")));
        return new RoutingRule(id, arn, priority, List.of(new Action(target)), List.copyOf(parsed));
    }

    private static Object single(Object value) {
        if (value instanceof List<?> items && items.size() == 1) return items.getFirst();
        throw invalid("Expected exactly one entry");
    }

    private static Map<?, ?> object(Object value) {
        if (value instanceof Map<?, ?> map) return map;
        throw invalid("Expected a routing rule object");
    }

    private static AwsException invalid(String reason) {
        return new AwsException("BadRequestException", reason, 400);
    }

    private static boolean validHeader(String name, String glob) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (name.length() >= 40 || !name.matches(TOKEN) || RESERVED.contains(lower)
                || lower.startsWith("access-control-") || lower.startsWith("apigw-")
                || lower.startsWith("x-amz-") || lower.startsWith("x-amzn-")) return false;
        if (glob.isEmpty() || glob.length() >= 128) return false;
        if (glob.equals("*")) return true;
        int start = glob.startsWith("*") ? 1 : 0;
        int end = glob.endsWith("*") ? glob.length() - 1 : glob.length();
        return (start == 0 || end == glob.length() || glob.length() < 40) && glob.substring(start, end).matches(TOKEN);
    }

    record Match(BasePathMapping target, String remainingPath) {}

    static Match match(RoutingRule rule, String path, Function<String, String> header) {
        String base = null;
        for (Condition condition : rule.conditions()) {
            if (condition.matchBasePaths() != null) {
                base = condition.matchBasePaths().anyOf().getFirst();
                if (!path.equals("/" + base) && !path.startsWith("/" + base + "/")) return null;
            } else {
                Header test = condition.matchHeaders().anyOf().getFirst();
                String value = header.apply(test.header());
                if (value == null || !matches(value, test.valueGlob())) return null;
            }
        }
        InvokeApi target = rule.actions().getFirst().invokeApi();
        BasePathMapping result = new BasePathMapping(null, target.apiId(), target.stage());
        result.setApiType("REST");
        // Unlike a mapping key, a rule's literal "(none)" is a real prefix.
        String remaining = target.stripBasePath() && base != null ? path.substring(base.length() + 1) : path;
        return new Match(result, remaining.isEmpty() ? "/" : remaining);
    }

    private static boolean matches(String value, String glob) {
        if (glob.equals("*")) return true;
        if (glob.startsWith("*")) {
            return glob.endsWith("*") ? value.contains(glob.substring(1, glob.length() - 1))
                    : value.endsWith(glob.substring(1));
        }
        return glob.endsWith("*") ? value.startsWith(glob.substring(0, glob.length() - 1)) : value.equals(glob);
    }
}
