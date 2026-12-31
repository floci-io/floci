package io.floci.aws.services.cloudformation.provisioners;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnRollbackPolicyTest {

    @Test
    void replayMatchesThePolicyTable() {
        assertTrue(CfnRollbackPolicy.replays("AWS::CloudWatch::Alarm"));
        assertTrue(CfnRollbackPolicy.replays("AWS::Config::ConfigRule"));
        assertTrue(CfnRollbackPolicy.replays("AWS::AutoScaling::ScalingPolicy"));
        assertTrue(CfnRollbackPolicy.replays("AWS::SSO::Instance"));
        assertFalse(CfnRollbackPolicy.replays("AWS::ApiGateway::Account"));
        assertFalse(CfnRollbackPolicy.replays("AWS::SQS::QueuePolicy"));
        assertFalse(CfnRollbackPolicy.replays("AWS::Lambda::Function"));
        assertFalse(CfnRollbackPolicy.replays("Custom::Anything"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "AWS::SQS::Queue\treplay\t",
            "AWS::SQS::Queue\tunknown",
            "AWS::SQS::Queue\tnone:   ",
            "AWS::SQS::Queue\tunchecked:",
            "AWS::SQS::Queue\treplay:reason",
            "AWS::SQS::Queue\town:reason",
            "AWS::SQS::Queue\treplay\nAWS::SQS::Queue\town"
    })
    void parseRejectsMalformedRows(String input) {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> CfnRollbackPolicy.parse(input.lines().toList()));
        assertTrue(error.getMessage().contains("AWS::SQS::Queue"), error.getMessage());
    }
}
