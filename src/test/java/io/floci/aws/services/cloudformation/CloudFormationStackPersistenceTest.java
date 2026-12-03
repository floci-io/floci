package io.floci.aws.services.cloudformation;

import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.services.cloudformation.model.ChangeSet;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies the CloudFormation stack model graph survives a restart by round-tripping it through a
 * fresh {@link PersistentStorage} instance (criteria #10, #11). Mirrors {@code RulePersistenceTest}.
 */
class CloudFormationStackPersistenceTest {

    @TempDir
    Path tempDir;

    private static final String KEY = "000000000000/my-stack:us-east-1";
    private static final String STACK_POLICY =
            "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"Update:*\",\"Principal\":\"*\",\"Resource\":\"*\"}]}";
    private static final String PENDING_POLICY =
            "{\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"Update:*\",\"Principal\":\"*\",\"Resource\":\"*\"}]}";

    @Test
    void stackGraphPersistsAcrossInstances() {
        Path filePath = tempDir.resolve("cloudformation-stacks.json");

        Stack stack = new Stack();
        stack.setStackId("arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/abc123");
        stack.setStackName("my-stack");
        stack.setRegion("us-east-1");
        stack.setStatus("CREATE_COMPLETE");
        stack.setTemplateBody("{\"Resources\":{}}");
        stack.getParameters().put("Env", "prod");
        stack.getOutputs().put("BucketArn", "arn:aws:s3:::my-bucket");
        stack.getExports().put("MyExport", "exported-value");
        stack.getTags().put("team", "platform");
        stack.setStackPolicyBody(STACK_POLICY);

        StackResource resource = new StackResource();
        resource.setLogicalId("MyBucket");
        resource.setPhysicalId("my-bucket");
        resource.setResourceType("AWS::S3::Bucket");
        resource.setStatus("CREATE_COMPLETE");
        resource.getAttributes().put("Arn", "arn:aws:s3:::my-bucket");
        stack.getResources().put("MyBucket", resource);

        StackEvent event = new StackEvent();
        event.setStackName("my-stack");
        event.setLogicalResourceId("MyBucket");
        event.setResourceStatus("CREATE_COMPLETE");
        stack.getEvents().add(event);

        ChangeSet changeSet = new ChangeSet();
        changeSet.setChangeSetName("initial-create");
        changeSet.setStackName("my-stack");
        changeSet.setStatus("CREATE_COMPLETE");
        changeSet.setStackPolicyBody(PENDING_POLICY);
        changeSet.setTemplateBody("submitted template");
        changeSet.setIncludedTemplateBody("template with the S3 snippet");
        stack.getChangeSets().put("initial-create", changeSet);

        PersistentStorage<String, Stack> writer = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        writer.put(KEY, stack);

        // Fresh instance + load() simulates a Floci restart reading the same file
        PersistentStorage<String, Stack> reader = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        reader.load();

        Optional<Stack> loadedOpt = reader.get(KEY);
        assertTrue(loadedOpt.isPresent(), "Stack should survive a fresh PersistentStorage + load()");
        Stack loaded = loadedOpt.get();

        assertEquals("my-stack", loaded.getStackName());
        assertEquals("us-east-1", loaded.getRegion());
        assertEquals("CREATE_COMPLETE", loaded.getStatus());
        assertEquals("arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/abc123", loaded.getStackId());
        assertNotNull(loaded.getCreationTime(), "Instant fields must round-trip");
        assertEquals("prod", loaded.getParameters().get("Env"));
        assertEquals("arn:aws:s3:::my-bucket", loaded.getOutputs().get("BucketArn"));
        assertEquals("exported-value", loaded.getExports().get("MyExport"));
        assertEquals("platform", loaded.getTags().get("team"));
        assertEquals(STACK_POLICY, loaded.getStackPolicyBody());

        StackResource loadedResource = loaded.getResources().get("MyBucket");
        assertNotNull(loadedResource, "Nested stack resources must round-trip");
        assertEquals("my-bucket", loadedResource.getPhysicalId());
        assertEquals("AWS::S3::Bucket", loadedResource.getResourceType());
        assertEquals("CREATE_COMPLETE", loadedResource.getStatus());
        assertEquals("arn:aws:s3:::my-bucket", loadedResource.getAttributes().get("Arn"));

        assertEquals(1, loaded.getEvents().size());
        assertEquals("CREATE_COMPLETE", loaded.getEvents().get(0).getResourceStatus());
        ChangeSet pending = loaded.getChangeSets().get("initial-create");
        assertNotNull(pending);
        assertEquals("CREATE_COMPLETE", pending.getStatus());
        assertEquals(PENDING_POLICY, pending.getStackPolicyBody());
        assertEquals("submitted template", pending.getTemplateBody());
        assertEquals("template with the S3 snippet", pending.templateForExecution());
    }

    @Test
    void ignoresUnknownPropertiesOnLoad() throws Exception {
        // A persisted file may contain fields a newer/older Floci version does not recognize.
        // Loading must not fail (forward/backward compatibility).
        Path filePath = tempDir.resolve("cloudformation-stacks.json");
        String legacyJson = """
                {
                  "%s" : {
                    "stackName" : "legacy-stack",
                    "region" : "us-east-1",
                    "status" : "CREATE_COMPLETE",
                    "fieldFromFutureVersion" : "whatever",
                    "changeSets" : {
                      "preview" : {
                        "templateBody" : "legacy template"
                      }
                    }
                  }
                }
                """.formatted(KEY);
        Files.writeString(filePath, legacyJson);

        PersistentStorage<String, Stack> store = new PersistentStorage<>(
                filePath, new TypeReference<Map<String, Stack>>() {});
        store.load();

        Optional<Stack> loaded = store.get(KEY);
        assertTrue(loaded.isPresent(), "Stacks with unknown extra fields should still load");
        assertEquals("legacy template", loaded.get().getChangeSets().get("preview").templateForExecution());
        assertEquals("legacy-stack", loaded.get().getStackName());
        assertEquals("CREATE_COMPLETE", loaded.get().getStatus());
    }
}
