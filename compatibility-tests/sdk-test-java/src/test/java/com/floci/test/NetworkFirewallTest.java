package com.floci.test;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.networkfirewall.NetworkFirewallClient;
import software.amazon.awssdk.services.networkfirewall.model.InvalidRequestException;
import software.amazon.awssdk.services.networkfirewall.model.RuleGroupType;
import software.amazon.awssdk.services.networkfirewall.model.Tag;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class NetworkFirewallTest {

    @Test
    void tagListAndUntagRuleGroup() {
        assumeFalse(TestFixtures.isRealAws(), "Creates a rule group with a fixed name");
        try (NetworkFirewallClient client = TestFixtures.networkFirewallClient()) {
            String arn = client.createRuleGroup(request -> request
                    .ruleGroupName("sdk-tagged-rule-group").type(RuleGroupType.STATEFUL).capacity(100)
                    .ruleGroup(group -> group.rulesSource(source -> source.rulesString("pass ip any any")))
                    .tags(Tag.builder().key("a").value("1").build()))
                    .ruleGroupResponse().ruleGroupArn();
            try {
                client.tagResource(request -> request.resourceArn(arn)
                        .tags(Tag.builder().key("a").value("2").build(), Tag.builder().key("b").value("3").build()));
                List<Tag> tags = client.listTagsForResource(request -> request.resourceArn(arn)).tags();
                assertThat(tags).extracting(Tag::key, Tag::value)
                        .containsExactlyInAnyOrder(tuple("a", "2"),
                                tuple("b", "3"));

                client.untagResource(request -> request.resourceArn(arn).tagKeys("a"));
                assertThat(client.listTagsForResource(request -> request.resourceArn(arn)).tags())
                        .extracting(Tag::key).containsExactly("b");

                assertThatThrownBy(() -> client.listTagsForResource(request -> request
                        .resourceArn("arn:aws:s3:::not-a-firewall-resource")))
                        .isInstanceOf(InvalidRequestException.class);
            } finally {
                client.deleteRuleGroup(request -> request.ruleGroupArn(arn));
            }
        }
    }
}
