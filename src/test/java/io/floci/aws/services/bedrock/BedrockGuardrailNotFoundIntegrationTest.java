package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateGuardrailResponse;
import software.amazon.awssdk.services.bedrock.model.ResourceNotFoundException;

import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.MINIMAL_WORD_POLICY;
import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.applyGuardrailPolicy;
import static io.floci.aws.services.bedrock.BedrockEnforcedGuardrailFixtures.createGuardrail;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The messages Bedrock answers a missing guardrail with, as aws-emulator-evaluation-suite records them. */
@QuarkusTest
class BedrockGuardrailNotFoundIntegrationTest {

    private static final String ACCOUNT = "741623800047";
    private static final String UNKNOWN = "qz7missingguard";
    private static final String GUARDRAIL_MISSING = "This guardrail does not exist.";
    private static final String VERSION_MISSING = "This guardrail version does not exist.";
    private static final String ENFORCED_MISSING = "The guardrail provided in the request does not exist.";
    private static final String TAGGED_MISSING = "Guardrail not found";

    private static BedrockClient bedrock() {
        return AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    private static String missing(Executable call) {
        return assertThrows(ResourceNotFoundException.class, call).awsErrorDetails().errorMessage();
    }

    /** The ARN of a guardrail that existed and was deleted. */
    private static String deletedArn(BedrockClient client) {
        CreateGuardrailResponse guardrail = createGuardrail(client);
        client.deleteGuardrail(request -> request.guardrailIdentifier(guardrail.guardrailId()));
        return guardrail.guardrailArn();
    }

    /**
     * get-guardrail-identifier-length-edge, update-guardrail-name-length-edge,
     * create-guardrail-version-description-length-edge, create-guardrail-version-unknown-guardrail-rejected and
     * list-guardrails-by-arn-of-deleted-guardrail-rejected
     */
    @Test
    void anUnknownGuardrailIsAnsweredThatItDoesNotExist() {
        try (BedrockClient client = bedrock()) {
            assertEquals(GUARDRAIL_MISSING,
                    missing(() -> client.getGuardrail(request -> request.guardrailIdentifier(UNKNOWN))));
            assertEquals(GUARDRAIL_MISSING, missing(() -> client.updateGuardrail(request -> request
                    .guardrailIdentifier(UNKNOWN).name("renamed").blockedInputMessaging("b")
                    .blockedOutputsMessaging("b").wordPolicyConfig(MINIMAL_WORD_POLICY))));
            assertEquals(GUARDRAIL_MISSING,
                    missing(() -> client.createGuardrailVersion(request -> request.guardrailIdentifier(UNKNOWN))));
            String arn = deletedArn(client);
            assertEquals(GUARDRAIL_MISSING,
                    missing(() -> client.createGuardrailVersion(request -> request.guardrailIdentifier(arn))));
            assertEquals(GUARDRAIL_MISSING,
                    missing(() -> client.listGuardrails(request -> request.guardrailIdentifier(arn))));
        }
    }

    /** delete-guardrail-identifier-and-version-pattern-edges and delete-guardrail-unpublished-version-rejected */
    @Test
    void aMissingVersionIsNamedOnlyWhenDeletingIt() {
        try (BedrockClient client = bedrock()) {
            assertEquals(GUARDRAIL_MISSING,
                    missing(() -> client.deleteGuardrail(request -> request.guardrailIdentifier(UNKNOWN))));
            assertEquals(VERSION_MISSING, missing(() -> client.deleteGuardrail(request -> request
                    .guardrailIdentifier(UNKNOWN).guardrailVersion("1"))));
            String id = createGuardrail(client).guardrailId();
            assertEquals(VERSION_MISSING, missing(() -> client.deleteGuardrail(request -> request
                    .guardrailIdentifier(id).guardrailVersion("1"))));
            assertEquals(GUARDRAIL_MISSING, missing(() -> client.getGuardrail(request -> request
                    .guardrailIdentifier(id).guardrailVersion("1"))));
            client.deleteGuardrail(request -> request.guardrailIdentifier(id));
            assertEquals(GUARDRAIL_MISSING,
                    missing(() -> client.getGuardrail(request -> request.guardrailIdentifier(id))));
        }
    }

    /** enforced-guardrail-configuration-unknown-guardrail-rejected */
    @Test
    void anEnforcedConfigurationNamingAMissingGuardrailIsRefused() {
        try (BedrockClient client = bedrock()) {
            CreateGuardrailResponse guardrail = createGuardrail(client);
            String otherAccount = guardrail.guardrailArn().replace(":" + ACCOUNT + ":", ":111111111111:");
            for (String identifier : new String[]{UNKNOWN, guardrail.guardrailId(), otherAccount}) {
                assertEquals(ENFORCED_MISSING, missing(() -> client.putEnforcedGuardrailConfiguration(request -> request
                        .guardrailInferenceConfig(config -> config.guardrailIdentifier(identifier).guardrailVersion("1")))));
            }
        }
    }

    /** resource-policy-of-deleted-guardrail-not-found-rejected and get-resource-policy-arn-length */
    @Test
    void aResourcePolicyOfADeletedGuardrailIsAnsweredThatItDoesNotExist() {
        try (BedrockClient client = bedrock()) {
            String arn = deletedArn(client);
            assertEquals(GUARDRAIL_MISSING, missing(() -> client.getResourcePolicy(request -> request.resourceArn(arn))));
            assertEquals(GUARDRAIL_MISSING, missing(() -> client.putResourcePolicy(request -> request.resourceArn(arn)
                    .resourcePolicy(applyGuardrailPolicy(ACCOUNT, arn)))));
        }
    }

    /** guardrail-and-tag-error-paths */
    @Test
    void taggingAMissingGuardrailIsAnsweredThatItIsNotFound() {
        try (BedrockClient client = bedrock()) {
            String arn = deletedArn(client);
            assertEquals(TAGGED_MISSING, missing(() -> client.listTagsForResource(request -> request.resourceARN(arn))));
            assertEquals(TAGGED_MISSING, missing(() -> client.tagResource(request -> request.resourceARN(arn)
                    .tags(tag -> tag.key("k").value("v")))));
            assertEquals(TAGGED_MISSING,
                    missing(() -> client.untagResource(request -> request.resourceARN(arn).tagKeys("k"))));
        }
    }
}
