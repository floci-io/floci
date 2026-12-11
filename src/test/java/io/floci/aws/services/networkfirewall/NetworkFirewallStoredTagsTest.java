package io.floci.aws.services.networkfirewall;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The tags IAM reads of the firewall, firewall policy or rule group an ARN names, for an aws:ResourceTag condition. */
class NetworkFirewallStoredTagsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String FOREIGN = "111111111111";
    private static final String DATA = "[{\"Key\":\"team\",\"Value\":\"data\"}]";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<ObjectNode> firewalls = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final NetworkFirewallService service = new NetworkFirewallService(mapper,
            AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT), firewalls,
            AccountAwareStorageBackend.inMemory(ACCOUNT));

    /**
     * A stateless or stateful rule group, a firewall policy or a firewall answers the tags Network Firewall keeps on
     * it, a tag without a value as "", in the account the ARN names; another account, Region or partition holding
     * none, a resource kind it keeps no tags on, another service's ARN or no ARN answers none.
     */
    @Test
    void iamReadsTheTagsOfTheFirewallPolicyOrRuleGroupItsArnNames() {
        String stateless = ruleGroup("edge", "STATELESS", DATA);
        String stateful = ruleGroup("core", "STATEFUL",
                "[{\"Key\":\"team\",\"Value\":\"web\"},{\"Key\":\"owner\",\"Value\":\"\"}]");
        String policy = policy("[{\"Key\":\"team\",\"Value\":\"ops\"}]");
        String firewall = firewall("edge", policy, ",\"Tags\":" + DATA);
        String untagged = firewall("bare", policy, "");

        assertEquals(Map.of("team", "data"), service.storedTags(stateless));
        assertEquals(Map.of("team", "web", "owner", ""), service.storedTags(stateful));
        assertEquals(Map.of("team", "ops"), service.storedTags(policy));
        assertEquals(Map.of("team", "data"), service.storedTags(firewall));
        assertEquals(Map.of(), service.storedTags(untagged));

        String foreign = firewall.replace(ACCOUNT, FOREIGN);
        assertEquals(Map.of(), service.storedTags(foreign));
        ObjectNode held = mapper.createObjectNode().put("FirewallArn", foreign).put("FirewallName", "edge");
        held.putArray("Tags").addObject().put("Key", "team").put("Value", "partner");
        firewalls.putForAccount(FOREIGN, foreign, held);
        assertEquals(Map.of("team", "partner"), service.storedTags(foreign));
        assertEquals(Map.of("team", "data"), service.storedTags(firewall));

        assertEquals(Map.of(), service.storedTags(firewall.replace(REGION, "us-west-2")));
        assertEquals(Map.of(), service.storedTags(firewall.replace("arn:aws:", "arn:aws-cn:")));
        assertEquals(Map.of(), service.storedTags(firewall.replace(":firewall/", ":tls-configuration/")));
        assertEquals(Map.of(), service.storedTags("arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":firewall/edge"));
        assertEquals(Map.of(), service.storedTags("firewall/edge"));
    }

    private String ruleGroup(String name, String type, String tags) {
        return JsonNodes.asText(service.createRuleGroup(mapper.readTree("{\"RuleGroupName\":\"" + name + "\","
                + "\"Type\":\"" + type + "\",\"Capacity\":10,\"Tags\":" + tags + "}"), REGION, ACCOUNT)
                .path("RuleGroupResponse").path("RuleGroupArn"));
    }

    private String policy(String tags) {
        return JsonNodes.asText(service.createFirewallPolicy(mapper.readTree("{\"FirewallPolicyName\":\"base\","
                + "\"FirewallPolicy\":{\"StatelessDefaultActions\":[\"aws:pass\"],"
                + "\"StatelessFragmentDefaultActions\":[\"aws:pass\"]},\"Tags\":" + tags + "}"), REGION, ACCOUNT)
                .path("FirewallPolicyResponse").path("FirewallPolicyArn"));
    }

    private String firewall(String name, String policy, String rest) {
        return JsonNodes.asText(service.createFirewall(mapper.readTree("{\"FirewallName\":\"" + name + "\","
                + "\"FirewallPolicyArn\":\"" + policy + "\",\"VpcId\":\"vpc-1\"" + rest + "}"), REGION, ACCOUNT)
                .path("Firewall").path("FirewallArn"));
    }
}
