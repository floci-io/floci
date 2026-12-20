package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stored record's Region is the one its ARN names. A record whose ARN is missing or does not parse, which no create
 * path stores, names none: it is of no Region, where it used to be of every Region that asked.
 */
class Route53ResolverRecordRegionTest {

    private static final String ACCOUNT = "000000000000";
    private static final List<String> REGIONS = List.of("us-east-1", "eu-west-1");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "", "not-an-arn", "arn:aws:route53resolver:eu-west-1:000000000000",
            "arn:aws:route53resolver::000000000000:resolver-rule/rslvr-rr-broken"})
    void aRuleWhoseArnNamesNoRegionIsOfNoRegion(String arn) {
        InMemoryStorage<String, ObjectNode> rules = new InMemoryStorage<>();
        InMemoryStorage<String, ObjectNode> domainLists = new InMemoryStorage<>();
        Route53ResolverService service = new Route53ResolverService(domainLists, new InMemoryStorage<>(), rules,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                objectMapper);
        String healthyId = service.createResolverRule(objectMapper.createObjectNode().put("RuleType", "SYSTEM")
                .put("DomainName", "example.com"), "eu-west-1", ACCOUNT).get("Id").asString();
        rules.put("rslvr-rr-broken", record("rslvr-rr-broken", arn));
        domainLists.put("rslvr-fdl-broken", record("rslvr-fdl-broken", arn));

        for (String region : REGIONS) {
            List<String> listed = service.listResolverRules(null, null, null, region).get("ResolverRules")
                    .valueStream().map(rule -> rule.get("Id").asString()).toList();
            assertEquals("eu-west-1".equals(region) ? List.of(healthyId) : List.of(), listed, region);
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                    () -> service.getResolverRule("rslvr-rr-broken", region)).getErrorCode(), region);
            assertTrue(service.resolverRuleIn(ACCOUNT, region, "rslvr-rr-broken").isEmpty(), region);
            assertTrue(service.listCustomFirewallDomainLists(region).isEmpty(), region);
        }
    }

    private ObjectNode record(String id, String arn) {
        ObjectNode record = objectMapper.createObjectNode().put("Id", id).put("OwnerId", ACCOUNT);
        if (arn != null) {
            record.put("Arn", arn);
        }
        return record;
    }
}
