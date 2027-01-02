package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.model.BasePathMapping;
import io.floci.aws.services.apigateway.model.CustomDomain;
import io.floci.aws.services.apigateway.model.RoutingRule;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ApiGatewayRoutingRuleServiceTest {
    private static final Map<String, Object> ACTION = Map.of("invokeApi",
            Map.of("apiId", "a123", "stage", "prod", "stripBasePath", false));

    private static RoutingRule rule(int priority, List<?> conditions) {
        return DomainRouting.parse("abc", "arn", Map.of(
                "priority", priority, "conditions", conditions, "actions", List.of(ACTION)));
    }

    private static Map<String, Object> header(String name, String glob) {
        return Map.of("matchHeaders", Map.of("anyOf", List.of(Map.of("header", name, "valueGlob", glob))));
    }

    @Test
    void twoHeaderConditionsAndOneBasePathMustAllMatch() {
        RoutingRule rule = rule(1, List.of(header("X-Env", "*green*"), header("X-Team", "*blue"),
                Map.of("matchBasePaths", Map.of("anyOf", List.of("Shop/books")))));
        Map<String, String> headers = Map.of("X-Env", "env-green-v2", "X-Team", "team-blue");
        DomainRouting.Match match = DomainRouting.match(rule, "/Shop/books/7", headers::get);
        assertEquals("/Shop/books/7", match.remainingPath());
        BasePathMapping target = match.target();
        assertEquals("(none)", target.getBasePath());
        assertEquals("a123", target.getRestApiId());
        assertEquals("prod", target.getStage());
        assertNull(DomainRouting.match(rule, "/shop/books/7", headers::get));
        assertNull(DomainRouting.match(rule, "/Shop/bookstore", headers::get));
        assertNull(DomainRouting.match(rule, "/Shop/books", key -> "green"));
        assertNull(DomainRouting.match(rule, "/Shop/books", key -> null));
    }

    @Test
    void starsAreLiteralAndBasePathsMustBeShorterThan128Characters() {
        RoutingRule starred = rule(1, List.of(Map.of("matchBasePaths", Map.of("anyOf", List.of("a*b")))));
        assertNotNull(DomainRouting.match(starred, "/a*b/items", key -> null));
        assertNull(DomainRouting.match(starred, "/abc/items", key -> null));
        assertThrows(AwsException.class, () -> rule(1,
                List.of(Map.of("matchBasePaths", Map.of("anyOf", List.of("a".repeat(128)))))));
    }

    @Test
    void stripsLiteralNonePath() {
        RoutingRule rule = DomainRouting.parse("id", "arn", Map.of("priority", 1,
                "conditions", List.of(Map.of("matchBasePaths", Map.of("anyOf", List.of("(none)")))),
                "actions", List.of(Map.of("invokeApi", Map.of("apiId", "api", "stage", "prod", "stripBasePath", true)))));
        assertEquals("/items", DomainRouting.match(rule, "/(none)/items", key -> null).remainingPath());
    }

    @Test
    void reservedHeadersAreRefusedRegardlessOfCase() {
        for (String name : List.of("X-Forwarded-For", "x-forwarded-host", "X-Forwarded-Proto", "x-restAPI", "x-apigw-api-id")) {
            assertThrows(AwsException.class, () -> rule(1, List.of(header(name, "abc"))), name);
        }
    }

    @Test
    void invalidActionsConditionsAndPrioritiesAreRejected() {
        assertThrows(AwsException.class, () -> rule(0, List.of()));
        assertThrows(AwsException.class, () -> rule(1_000_001, List.of()));
        assertThrows(AwsException.class, () -> rule(1, List.of(header("Authorization", "*"))));
        assertThrows(AwsException.class, () -> rule(1, List.of(header("X-Version", "v*1"))));
        assertThrows(AwsException.class, () -> rule(1, List.of(header("X-A", "a"), header("X-B", "b"), header("X-C", "c"))));
        Map<String, Object> path = Map.of("matchBasePaths", Map.of("anyOf", List.of("abc")));
        assertThrows(AwsException.class, () -> rule(1, List.of(path, path)));
        assertThrows(AwsException.class, () -> DomainRouting.parse("id", "arn", Map.of(
                "priority", 1, "conditions", List.of(), "actions", List.of(ACTION, ACTION))));
    }

    @Test
    void storedDomainsRoundTripWithRulesAndOldRecordsKeepMappingOnlyMode() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CustomDomain domain = mapper.readValue("{\"domainName\":\"old.example.com\"}", CustomDomain.class);
        assertEquals("BASE_PATH_MAPPING_ONLY", domain.getRoutingMode());
        assertEquals(List.of(), domain.getRoutingRules());
        assertEquals(List.of(), domain.getAccessAssociations());
        domain.setRoutingRules(List.of(rule(1_000_000, List.of())));
        CustomDomain copy = mapper.readValue(mapper.writeValueAsString(domain), CustomDomain.class);
        assertEquals(domain.getRoutingRules(), copy.getRoutingRules());
        assertNotNull(DomainRouting.match(copy.getRoutingRules().getFirst(), "/", key -> null));
    }
}
