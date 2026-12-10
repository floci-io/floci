package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Association;
import software.amazon.awssdk.services.ssm.model.AssociationDescription;
import software.amazon.awssdk.services.ssm.model.DocumentDescription;
import software.amazon.awssdk.services.ssm.model.DocumentIdentifier;
import software.amazon.awssdk.services.ssm.model.DocumentType;
import software.amazon.awssdk.services.ssm.model.SsmException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The AWS-managed {@code AWS-UpdateSSMAgent} document, which Terraform's {@code aws_ssm_association}
 * references by name without any application code creating it. An association resolved its document
 * through the caller's own document store, so a managed document answered {@code InvalidDocument} even
 * though the built-in documents were already readable through {@code GetDocument} and {@code ListDocuments}.
 *
 * <p>Running the document is a separate concern: Floci has no agent to update, so State Manager
 * execution fidelity is not modeled here and these tests stop at availability and association.
 */
@QuarkusTest
class SsmAwsManagedDocumentIntegrationTest {

    private static final String AGENT_DOCUMENT = "AWS-UpdateSSMAgent";
    private static final String SESSION_DOCUMENT = "AWS-StartSSHSession";

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private SsmClient ssm;

    @BeforeEach
    void connect() {
        ssm = AwsTestClients.create(SsmClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void disconnect() {
        // A CreateDocument that wrongly accepted the managed name would leave a document the rest of
        // this class could read back as though it were the AWS-owned one.
        try {
            ssm.deleteDocument(r -> r.name(AGENT_DOCUMENT));
        } catch (SsmException expected) {
            // Nothing was stored under that name, which is the point.
        } finally {
            ssm.close();
        }
    }

    @Test
    void managedAgentDocumentIsReadableWithAwsMetadata() throws Exception {
        DocumentDescription description = ssm.describeDocument(r -> r.name(AGENT_DOCUMENT)).document();

        assertEquals(AGENT_DOCUMENT, description.name());
        assertEquals("Amazon", description.owner());
        assertEquals("Command", description.documentTypeAsString());
        assertEquals("1", description.defaultVersion());

        JsonNode content = objectMapper.readTree(ssm.getDocument(r -> r.name(AGENT_DOCUMENT)
                .documentVersion(description.defaultVersion())).content());
        assertEquals("2.2", content.path("schemaVersion").asString());
        assertEquals("false", content.at("/parameters/allowDowngrade/default").asString());
        assertEquals("String", content.at("/parameters/version/type").asString());
        assertEquals("aws:updateSsmAgent", content.at("/mainSteps/0/action").asString());
        assertEquals("amazon-ssm-agent", content.at("/mainSteps/0/inputs/agentName").asString());
        assertEquals("{{ allowDowngrade }}", content.at("/mainSteps/0/inputs/allowDowngrade").asString());
        assertEquals("{{ version }}", content.at("/mainSteps/0/inputs/targetVersion").asString());
    }

    @Test
    void managedAgentDocumentIsDiscoverableAsAnAmazonCommandDocument() {
        List<DocumentIdentifier> documents = ssm.listDocuments(r -> r.filters(
                f -> f.key("Owner").values("Amazon"),
                f -> f.key("DocumentType").values("Command"))).documentIdentifiers();

        assertEquals(List.of(AGENT_DOCUMENT), documents.stream().map(DocumentIdentifier::name).toList());
        assertEquals("Amazon", documents.getFirst().owner());
        assertEquals("Command", documents.getFirst().documentTypeAsString());
    }

    @Test
    void associationTargetsTheManagedAgentDocumentByNameAndRoundTripsItsRequest() {
        String associationName = "agent-updates-" + UUID.randomUUID().toString().substring(0, 8);
        String associationId = ssm.createAssociation(r -> r.name(AGENT_DOCUMENT).associationName(associationName)
                .targets(t -> t.key("InstanceIds").values("*"))
                .scheduleExpression("rate(1 day)"))
                .associationDescription().associationId();
        try {
            AssociationDescription described = ssm.describeAssociation(r -> r.associationId(associationId))
                    .associationDescription();
            assertEquals(AGENT_DOCUMENT, described.name());
            assertEquals(associationName, described.associationName());
            assertEquals("rate(1 day)", described.scheduleExpression());
            assertEquals(List.of("InstanceIds"), described.targets().stream().map(t -> t.key()).toList());
            assertEquals(List.of(List.of("*")), described.targets().stream().map(t -> t.values()).toList());

            List<Association> listed = ssm.listAssociations(r -> r.associationFilterList(
                    f -> f.key("name").value(AGENT_DOCUMENT))).associations();
            assertTrue(listed.stream().anyMatch(a -> a.associationId().equals(associationId)),
                    "the association of the managed document was not listed under that document name");
        } finally {
            ssm.deleteAssociation(r -> r.associationId(associationId));
        }
    }

    /** The managed name stays reserved, so a customer document cannot shadow the AWS-owned one. */
    @Test
    void managedAgentDocumentNameCannotBeTakenByACustomDocument() {
        SsmException failure = assertThrows(SsmException.class,
                () -> ssm.createDocument(r -> r.name(AGENT_DOCUMENT).documentType(DocumentType.COMMAND)
                        .content("{\"schemaVersion\":\"2.2\",\"mainSteps\":[]}")));
        assertEquals("InvalidDocumentName", failure.awsErrorDetails().errorCode());
    }

    /**
     * A managed document reaches the association path only where it can run, so the built-in session
     * documents keep the answer they give today instead of becoming associable as a side effect.
     */
    @Test
    void managedSessionDocumentStaysOutsideTheAssociationPath() {
        SsmException failure = assertThrows(SsmException.class,
                () -> ssm.createAssociation(r -> r.name(SESSION_DOCUMENT)
                        .targets(t -> t.key("InstanceIds").values("i-0123456789abcdef0"))));
        assertEquals("InvalidDocument", failure.awsErrorDetails().errorCode());
    }
}
