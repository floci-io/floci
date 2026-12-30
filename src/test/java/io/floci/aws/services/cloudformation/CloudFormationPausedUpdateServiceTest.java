package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update with rollback disabled fails on a resource whose provisioner keeps the failed attempt, with the snapshot
 * that undoes it, for the rollback.
 */
class CloudFormationPausedUpdateServiceTest {

    private static final String REGION = "us-east-1";
    private static final String STACK = "paused";
    private static final String TYPE = "AWS::SSM::Parameter";
    private static final String SNAPSHOT = "__FlociPausedUpdateTestSnapshot";
    /** A value that is written and then refused. */
    private static final String REFUSED = "refused";

    private final Map<String, String> values = new HashMap<>();
    private final CloudFormationService service = CloudFormationServiceFixture.create(new KeepsFailedAttempts());
    private int failingUndos;
    /** Whether an update first undoes the one before it, as that of an SES identity does, and fails right after. */
    private boolean failsOnceRecovered;

    private final class KeepsFailedAttempts implements CfnResourceProvisioner {
        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String id = resource.getLogicalId();
            if (failsOnceRecovered && resource.getAttributes().containsKey(SNAPSHOT)) {
                rollbackUpdate(resource);
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
                throw new IllegalStateException("Not now");
            }
            if (ctx.isUpdate()) {
                resource.getAttributes().put(SNAPSHOT, values.get(id));
            }
            values.put(id, ctx.resolveOptional(properties, "Value"));
            if (REFUSED.equals(values.get(id))) {
                throw new IllegalStateException("Not a value");
            }
            resource.setPhysicalId(id);
        }

        @Override
        public boolean retainsFailedUpdateState(StackResource resource) {
            return resource.getAttributes().containsKey(SNAPSHOT)
                    || resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            if (failingUndos > 0) {
                failingUndos--;
                throw new IllegalStateException("Not now");
            }
            values.put(resource.getLogicalId(), resource.getAttributes().remove(SNAPSHOT));
            return true;
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            values.remove(physicalId);
        }
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    /** One whose undo fails keeps the attempt, and the rollback tries again. */
    @ParameterizedTest
    @CsvSource({"0, stable", "1, refused"})
    void whatFailedIsPutBackWhenTheUpdatePauses(int failing, String paused) throws Exception {
        deploy("CREATE", "stable");
        failingUndos = failing;
        deploy("UPDATE", REFUSED);

        assertEquals("UPDATE_FAILED", stack().getStatus());
        assertEquals("UPDATE_FAILED", stack().getResources().get("Held").getStatus());
        assertEquals("Not a value", stack().getResources().get("Held").getStatusReason());
        assertEquals(paused, values.get("Held"));

        rollBack("UPDATE_ROLLBACK_COMPLETE");
        assertEquals("stable", values.get("Held"));
    }

    @Test
    void aRollbackAlsoUndoesTheEarlierUpdateOfWhatTheSecondFailedOn() throws Exception {
        pauseWithTheFirstValue();
        deploy("UPDATE", REFUSED);
        assertEquals("first", values.get("Held"));

        rollBack("UPDATE_ROLLBACK_COMPLETE");
        assertEquals("stable", values.get("Held"));
    }

    @Test
    void aRollbackTakesWhatTheSecondUpdateHadPutBackItself() throws Exception {
        pauseWithTheFirstValue();
        failsOnceRecovered = true;
        deploy("UPDATE", "second");
        assertEquals("UPDATE_FAILED", stack().getResources().get("Held").getStatus());

        rollBack("UPDATE_ROLLBACK_COMPLETE");
        assertEquals("stable", values.get("Held"));
    }

    /** The attempt that is still there would only take it back to the state between both updates. */
    @Test
    void aRollbackReportsWhatTheSecondFailedOnWhenThatIsNotUndone() throws Exception {
        pauseWithTheFirstValue();
        failingUndos = 1;
        deploy("UPDATE", REFUSED);

        rollBack("UPDATE_ROLLBACK_FAILED");
        assertEquals("UPDATE_FAILED", stack().getResources().get("Held").getStatus());
        assertEquals(REFUSED, values.get("Held"));
    }

    private void pauseWithTheFirstValue() throws Exception {
        deploy("CREATE", "stable");
        deploy("UPDATE", "first", ", \"Later\": {\"Type\": \"" + TYPE + "\", \"DependsOn\": \"Held\", "
                + "\"Properties\": {\"Value\": \"" + REFUSED + "\"}}");
        assertEquals("UPDATE_FAILED", stack().getStatus());
        assertEquals("first", values.get("Held"));
    }

    private void deploy(String type, String value) throws Exception {
        deploy(type, value, "");
    }

    private void deploy(String type, String value, String more) throws Exception {
        String changeSet = "to-" + value;
        service.createChangeSet(STACK, changeSet, type, """
                {"Resources": {"Held": {"Type": "%s", "Properties": {"Value": "%s"}}%s}}
                """.formatted(TYPE, value, more), null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSetWithToken(STACK, changeSet, REGION, null, null, true).get(30, TimeUnit.SECONDS);
    }

    private void rollBack(String ended) {
        service.rollbackStack(STACK, false, REGION, null);
        await().atMost(Duration.ofSeconds(30)).until(() -> ended.equals(stack().getStatus()));
    }

    private Stack stack() {
        return CloudFormationServiceFixture.stack(service, STACK);
    }
}
