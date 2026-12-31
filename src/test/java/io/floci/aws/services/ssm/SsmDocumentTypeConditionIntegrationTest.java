package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.DocumentType;
import software.amazon.awssdk.services.ssm.model.InvalidDocumentException;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A request on a document is checked with the type of the document stored, as the Systems Manager user guide's policies
 * for Session Manager preferences and approval policies need on every operation of one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmDocumentTypeConditionIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String COMMAND = "{\"schemaVersion\":\"2.2\",\"description\":\"d\",\"mainSteps\":[{"
            + "\"action\":\"aws:runShellScript\",\"name\":\"s\",\"inputs\":{\"runCommand\":[\"echo %s\"]}}]}";
    private static final String SESSION = "{\"schemaVersion\":\"1.0\",\"sessionType\":\"Standard_Stream\","
            + "\"description\":\"%s\"}";
    private static final String AWS_SESSION_DOCUMENT = "AWS-StartSSHSession";
    private static final String AWS_COMMAND_DOCUMENT = "AWS-UpdateSSMAgent";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void everyOperationOnADocumentIsCheckedWithItsType() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String session = "type-session-" + suffix;
        String command = "type-command-" + suffix;
        try (SsmClient root = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1);
                SsmClient user = user("ssm-type-" + suffix, Region.US_EAST_1,
                        "{\"StringEquals\":{\"ssm:DocumentType\":\"Session\"}}")) {
            root.createDocument(r -> r.name(command).documentType(DocumentType.COMMAND)
                    .content(COMMAND.formatted("one")));
            cleanup.register(() -> delete(command, Region.US_EAST_1));
            cleanup.register(() -> delete(session, Region.US_EAST_1));

            assertDoesNotThrow(() -> user.createDocument(r -> r.name(session).documentType(DocumentType.SESSION)
                    .content(SESSION.formatted("one"))));
            assertEquals(session, user.getDocument(r -> r.name(session)).name());
            assertEquals(session, user.describeDocument(r -> r.name(session)).document().name());
            assertDoesNotThrow(() -> user.updateDocument(r -> r.name(session).documentVersion("$LATEST")
                    .content(SESSION.formatted("two"))));
            assertDoesNotThrow(() -> user.deleteDocument(r -> r.name(session)));

            assertDenied(() -> user.getDocument(r -> r.name(command)));
            assertDenied(() -> user.describeDocument(r -> r.name(command)));
            assertDenied(() -> user.updateDocument(r -> r.name(command).documentVersion("$LATEST")
                    .content(COMMAND.formatted("two"))));
            assertDenied(() -> user.deleteDocument(r -> r.name(command)));
        }
    }

    @Test
    void anAwsOwnedDocumentHasItsTypeAndNoCategory() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (SsmClient typed = user("ssm-aws-type-" + suffix, Region.US_EAST_1,
                        "{\"StringEquals\":{\"ssm:DocumentType\":\"Session\"}}");
                SsmClient categorized = user("ssm-category-" + suffix, Region.US_EAST_1,
                        "{\"ForAnyValue:StringLike\":{\"ssm:DocumentCategories\":\"*\"}}")) {
            assertEquals(AWS_SESSION_DOCUMENT, typed.getDocument(r -> r.name(AWS_SESSION_DOCUMENT)).name());
            assertDenied(() -> typed.getDocument(r -> r.name(AWS_COMMAND_DOCUMENT)));
            assertDenied(() -> categorized.getDocument(r -> r.name(AWS_SESSION_DOCUMENT)));
        }
    }

    @Test
    void theTypeIsNotReadInAPartitionAwsDoesNotOfferItIn() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String document = "type-iso-" + suffix;
        cleanup.register(() -> delete(document, Region.US_ISO_EAST_1));
        try (SsmClient typed = user("ssm-iso-type-" + suffix, Region.US_ISO_EAST_1,
                        "{\"StringEquals\":{\"ssm:DocumentType\":\"Session\"}}");
                SsmClient untyped = user("ssm-iso-null-" + suffix, Region.US_ISO_EAST_1,
                        "{\"Null\":{\"ssm:DocumentType\":\"true\"}}")) {
            assertDenied(() -> typed.createDocument(r -> r.name(document).documentType(DocumentType.SESSION)
                    .content(SESSION.formatted("one"))));
            assertDoesNotThrow(() -> untyped.createDocument(r -> r.name(document).documentType(DocumentType.SESSION)
                    .content(SESSION.formatted("one"))));
            assertDenied(() -> typed.getDocument(r -> r.name(document)));
            assertDoesNotThrow(() -> untyped.deleteDocument(r -> r.name(document)));
        }
    }

    /** A user allowed every document operation the tests make, on any document, where {@code condition} holds. */
    private SsmClient user(String name, Region region, String condition) {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), name);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), name, "p", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["ssm:CreateDocument",
                  "ssm:UpdateDocument","ssm:GetDocument","ssm:DescribeDocument","ssm:DeleteDocument"],
                  "Resource":"*","Condition":%s}]}""".formatted(condition));
        return AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(), region);
    }

    /** Removes {@code document} where the test ended before deleting it. */
    private static void delete(String document, Region region) {
        try (SsmClient root = AwsTestClients.create(SsmClient.builder(), ACCOUNT, region)) {
            root.deleteDocument(r -> r.name(document));
        } catch (InvalidDocumentException ignored) {
            // The test deleted it.
        }
    }

    private static void assertDenied(Runnable call) {
        SsmException error = assertThrows(SsmException.class, call::run);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
    }
}
