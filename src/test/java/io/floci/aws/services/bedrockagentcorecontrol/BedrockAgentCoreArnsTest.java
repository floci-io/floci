package io.floci.aws.services.bedrockagentcorecontrol;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class BedrockAgentCoreArnsTest {

    @Test
    void resourceDropsTheQualifier() {
        assertEquals("runtime/test-AbCdEfGhIj",
                BedrockAgentCoreArns.resource("arn:aws:bedrock-agentcore:us-east-1:123456789012:runtime/test-AbCdEfGhIj:7"));
    }

    @Test
    void resourceWithoutAQualifierIsKeptWhole() {
        assertEquals("memory/m-1",
                BedrockAgentCoreArns.resource("arn:aws-us-gov:bedrock-agentcore:us-gov-west-1:123456789012:memory/m-1"));
    }

    @Test
    void resourceIsNullForAnythingThatIsNotAnArn() {
        assertNull(BedrockAgentCoreArns.resource(null));
        assertNull(BedrockAgentCoreArns.resource("runtime/test-AbCdEfGhIj"));
        assertNull(BedrockAgentCoreArns.resource("arn:aws:bedrock-agentcore:us-east-1"));
    }

    @Test
    void namedReadsTheAccountRegionAndIdOfAResourceOfTheKindAsked() {
        assertEquals(Optional.of(new BedrockAgentCoreArns.NamedResource("123456789012", "eu-west-1", "rt-AbCdEfGhIj")),
                BedrockAgentCoreArns.named("arn:aws:bedrock-agentcore:eu-west-1:123456789012:runtime/rt-AbCdEfGhIj",
                        "runtime"));
        assertEquals(Optional.of(new BedrockAgentCoreArns.NamedResource("123456789012", "us-east-1", "h-1")),
                BedrockAgentCoreArns.named("arn:aws:bedrock-agentcore:us-east-1:123456789012:harness/h-1", "harness"));
    }

    @Test
    void namedIsEmptyForAnotherKindAnotherServiceOrNoArn() {
        assertEquals(Optional.empty(), BedrockAgentCoreArns.named(
                "arn:aws:bedrock-agentcore:us-east-1:123456789012:harness/h-1", "runtime"));
        assertEquals(Optional.empty(), BedrockAgentCoreArns.named(
                "arn:aws:bedrock:us-east-1:123456789012:runtime/rt-1", "runtime"));
        assertEquals(Optional.empty(), BedrockAgentCoreArns.named("runtime/rt-1", "runtime"));
        assertEquals(Optional.empty(), BedrockAgentCoreArns.named(null, "runtime"));
    }
}
