package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.AddLayerVersionPermissionRequest;
import software.amazon.awssdk.services.lambda.model.AddLayerVersionPermissionResponse;
import software.amazon.awssdk.services.lambda.model.GetLayerVersionPolicyResponse;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.PublishLayerVersionResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.services.lambda.LambdaLayerFixtures.publishLayerVersion;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A layer version's resource-based policy, as AWS's own fidelity checks record it (aws/aws-emulator-evaluation-suite,
 * {@code behavioral/lambda/check_layer_permission_lifecycle.py},
 * {@code check_layer_permission_revisionid_precondition.py},
 * {@code check_add_layer_version_permission_organization_id_requires_wildcard_principal_rejected.py},
 * {@code check_add_layer_permission_policy_length_exceeded.py}, and the CloudFormation
 * {@code check_deploy_lambda_layerversionpermission_principal_malformed_rejected.py}): each refusal's code and
 * message, and the statement as AWS writes it.
 */
@QuarkusTest
class LambdaLayerVersionPermissionIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aPermissionIsAddedReadAndRemovedAsAwsAnswersEachStep() throws Exception {
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda);
            String name = name(layer);
            long version = layer.version();

            refused("ResourceNotFoundException", "No policy is associated with the given resource.",
                    () -> lambda.getLayerVersionPolicy(r -> r.layerName(name).versionNumber(version)));

            AddLayerVersionPermissionResponse added = grant(lambda, name, version, "share", ACCOUNT, r -> { });
            JsonNode statement = JSON.readTree(added.statement());
            assertEquals("share", statement.get("Sid").asString());
            assertEquals("Allow", statement.get("Effect").asString());
            assertEquals("arn:aws:iam::" + ACCOUNT + ":root", statement.get("Principal").get("AWS").asString());
            assertEquals("lambda:GetLayerVersion", statement.get("Action").asString());
            assertEquals(layer.layerVersionArn(), statement.get("Resource").asString());

            GetLayerVersionPolicyResponse policy = lambda.getLayerVersionPolicy(r -> r.layerName(name)
                    .versionNumber(version));
            assertEquals("share", JSON.readTree(policy.policy()).get("Statement").get(0).get("Sid").asString());
            assertEquals(added.revisionId(), policy.revisionId());

            // A statement id already in the policy is a conflict, and leaves the revision as it was.
            refused("ResourceConflictException", "The statement id (share) provided already exists. Please provide a "
                    + "new statement id, or remove the existing statement.",
                    () -> grant(lambda, name, version, "share", ACCOUNT, r -> { }));
            assertEquals(added.revisionId(), lambda.getLayerVersionPolicy(r -> r.layerName(name)
                    .versionNumber(version)).revisionId());

            lambda.removeLayerVersionPermission(r -> r.layerName(name).versionNumber(version).statementId("share")
                    .revisionId(added.revisionId()));
            refused("ResourceNotFoundException", "Layer version " + layer.layerVersionArn()
                            + " does not have any resource policy.",
                    () -> lambda.getLayerVersionPolicy(r -> r.layerName(name).versionNumber(version)));
            refused("ResourceNotFoundException", "No policy is associated with the given resource.",
                    () -> lambda.removeLayerVersionPermission(r -> r.layerName(name).versionNumber(version)
                            .statementId("share")));
            // The freed statement id can be added again.
            assertEquals("share", JSON.readTree(grant(lambda, name, version, "share", ACCOUNT, r -> { })
                    .statement()).get("Sid").asString());
        }
    }

    @Test
    void aRevisionIdOtherThanThePoliciesLatestIsRefusedBeforeAnythingChanges() throws Exception {
        String stale = "The Revision Id provided does not match the latest Revision Id. Call the GetLayerPolicy "
                + "API to retrieve the latest Revision Id";
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda);
            String name = name(layer);
            long version = layer.version();
            String first = grant(lambda, name, version, "first", ACCOUNT, r -> { }).revisionId();

            refused("PreconditionFailedException", stale, () -> grant(lambda, name, version, "second", ACCOUNT,
                    r -> r.revisionId("00000000-0000-0000-0000-000000000000")));
            String second = grant(lambda, name, version, "second", ACCOUNT, r -> r.revisionId(first)).revisionId();
            assertNotEquals(first, second);

            refused("PreconditionFailedException", stale, () -> lambda.removeLayerVersionPermission(r -> r
                    .layerName(name).versionNumber(version).statementId("first").revisionId(first)));
            assertEquals(2, statements(lambda, name, version).size());
            lambda.removeLayerVersionPermission(r -> r.layerName(name).versionNumber(version).statementId("first")
                    .revisionId(second));
            assertEquals("second", statements(lambda, name, version).get(0).get("Sid").asString());
        }
    }

    @Test
    void anOrganizationIsGrantedOnlyToEveryPrincipal() throws Exception {
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda);
            String name = name(layer);
            long version = layer.version();

            refused("InvalidParameterValueException", "If organization id is specified then principal should be *",
                    () -> grant(lambda, name, version, "org-account", ACCOUNT,
                            r -> r.organizationId("o-abcdefghij")));
            JsonNode statement = JSON.readTree(grant(lambda, name, version, "org", "*",
                    r -> r.organizationId("o-abcdefghij")).statement());
            assertEquals("*", statement.get("Principal").asString());
            assertEquals("o-abcdefghij",
                    statement.get("Condition").get("StringEquals").get("aws:PrincipalOrgID").asString());
            assertEquals(1, statements(lambda, name, version).size());
        }
    }

    @Test
    void aPrincipalOutsideTheModelsPatternIsAValidationError() throws Exception {
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda);
            refused("ValidationException", "1 validation error detected: Value 'not-an-account' at 'principal' "
                            + "failed to satisfy constraint: Member must satisfy regular expression pattern: "
                            + "\\d{12}|\\*|arn:(aws[a-zA-Z-]*):iam::\\d{12}:root",
                    () -> grant(lambda, name(layer), layer.version(), "bad", "not-an-account", r -> { }));
        }
    }

    @Test
    void aVersionThatDoesNotExistIsNamedByItsArn() throws Exception {
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda);
            String missing = layer.layerArn() + ":" + (layer.version() + 7);
            refused("ResourceNotFoundException", "Layer version " + missing + " does not exist.",
                    () -> lambda.getLayerVersionPolicy(r -> r.layerName(name(layer))
                            .versionNumber(layer.version() + 7)));
        }
    }

    @Test
    void aPolicyGrowingPastItsLimitIsRefusedAndKeepsWhatItHad() throws Exception {
        try (LambdaClient lambda = client()) {
            PublishLayerVersionResponse layer = publish(lambda);
            String name = name(layer);
            long version = layer.version();
            int added = 0;
            LambdaException refused = null;
            while (refused == null && added < 500) {
                String id = "statement-" + added;
                try {
                    grant(lambda, name, version, id, ACCOUNT, r -> { });
                    added++;
                } catch (LambdaException e) {
                    refused = e;
                }
            }
            assertEquals("PolicyLengthExceededException", refused.awsErrorDetails().errorCode());
            String message = refused.awsErrorDetails().errorMessage();
            assertTrue(message.startsWith("The final policy size (")
                    && message.endsWith(") is bigger than the limit (20480)."), message);
            assertEquals(added, statements(lambda, name, version).size());
        }
    }

    private LambdaClient client() {
        return AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1, endpoint);
    }

    private PublishLayerVersionResponse publish(LambdaClient lambda) throws Exception {
        return publishLayerVersion(lambda, "layer-policy-" + UUID.randomUUID().toString().substring(0, 8), ACCOUNT,
                Region.US_EAST_1, endpoint, cleanup);
    }

    private static String name(PublishLayerVersionResponse layer) {
        return layer.layerArn().substring(layer.layerArn().lastIndexOf(':') + 1);
    }

    private static AddLayerVersionPermissionResponse grant(
            LambdaClient lambda, String name, long version, String statementId, String principal,
            Consumer<AddLayerVersionPermissionRequest.Builder> more) {
        return lambda.addLayerVersionPermission(r -> {
            r.layerName(name).versionNumber(version).statementId(statementId).action("lambda:GetLayerVersion")
                    .principal(principal);
            more.accept(r);
        });
    }

    private static JsonNode statements(LambdaClient lambda, String name, long version) throws Exception {
        return JSON.readTree(lambda.getLayerVersionPolicy(r -> r.layerName(name).versionNumber(version)).policy())
                .get("Statement");
    }

    private static void refused(String code, String message, Runnable call) {
        LambdaException e = assertThrows(LambdaException.class, call::run);
        assertEquals(code, e.awsErrorDetails().errorCode());
        assertEquals(message, e.awsErrorDetails().errorMessage());
    }
}
