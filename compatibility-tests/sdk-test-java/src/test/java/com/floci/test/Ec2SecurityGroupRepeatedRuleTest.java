package com.floci.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.IpPermission;
import software.amazon.awssdk.services.ec2.model.IpRange;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Ec2SecurityGroupRepeatedRuleTest {

    @Test
    @DisplayName("AuthorizeSecurityGroupIngress refuses a rule repeated in one request as InvalidParameterValue")
    void repeatedRuleIsAMalformedRequestNotADuplicate() {
        try (Ec2Client ec2 = TestFixtures.ec2Client()) {
            String groupId = ec2.createSecurityGroup(r -> r
                    .groupName("repeated-rule-" + UUID.randomUUID())
                    .description("repeated rule")).groupId();
            try {
                IpPermission twoRanges = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .ipRanges(IpRange.builder().cidrIp("10.0.1.0/24").build(),
                                IpRange.builder().cidrIp("10.0.1.0/24").build())
                        .build();
                IpPermission oneRange = IpPermission.builder().ipProtocol("tcp").fromPort(443).toPort(443)
                        .ipRanges(IpRange.builder().cidrIp("10.0.2.0/24").build())
                        .build();

                Ec2Exception sameEntry = assertThrows(Ec2Exception.class,
                        () -> ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(twoRanges)));
                Ec2Exception twoEntries = assertThrows(Ec2Exception.class,
                        () -> ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId)
                                .ipPermissions(oneRange, oneRange)));
                for (Ec2Exception error : new Ec2Exception[] {sameEntry, twoEntries}) {
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.awsErrorDetails().errorCode()).isEqualTo("InvalidParameterValue");
                    assertThat(error.awsErrorDetails().errorMessage())
                            .isEqualTo("The same permission must not appear multiple times");
                }

                ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(oneRange));
                Ec2Exception existing = assertThrows(Ec2Exception.class,
                        () -> ec2.authorizeSecurityGroupIngress(r -> r.groupId(groupId).ipPermissions(oneRange)));
                assertThat(existing.awsErrorDetails().errorCode()).isEqualTo("InvalidPermission.Duplicate");
            } finally {
                ec2.deleteSecurityGroup(r -> r.groupId(groupId));
            }
        }
    }
}
