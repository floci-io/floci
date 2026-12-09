package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.WaitConditionCfnProvisioner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What {@link WaitConditionCfnProvisioner} does before any wait: the handle's URL and the checks on the properties. */
class WaitConditionCfnProvisionerTest {

    private static final String STACK_ID = "arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/1";
    private static final String HANDLE_PREFIX = "http://floci:4566/_floci/cfn-waitcondition/";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final WaitConditionSignals signals = new WaitConditionSignals();
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.customResourceResponseBaseUrl()).thenReturn("http://floci:4566");
        provisioner = CfnProvisionerFixture.builder()
                .objectMapper(mapper)
                .waitConditionSignals(signals)
                .reachableEndpoint(endpoint)
                .config(mock(EmulatorConfig.class))
                .build();
    }

    @Test
    void aHandleAnOlderFlociStubbedGetsAUrlAndAnUpdateKeepsIt() {
        StackResource migrated = provision("Handle", WaitConditionCfnProvisioner.HANDLE_TYPE, null,
                "Handle-6ffdf3d9", Map.of("Arn", "arn:aws:stub:::Handle"));

        assertEquals("CREATE_COMPLETE", migrated.getStatus());
        assertTrue(migrated.getPhysicalId().startsWith(HANDLE_PREFIX), migrated.getPhysicalId());
        assertEquals(migrated.getPhysicalId(), migrated.getAttributes().get("Id"));
        assertFalse(migrated.getAttributes().containsKey("Arn"));

        StackResource updated = provision("Handle", WaitConditionCfnProvisioner.HANDLE_TYPE, null,
                migrated.getPhysicalId(), migrated.getAttributes());
        assertEquals(migrated.getPhysicalId(), updated.getPhysicalId());
    }

    @Test
    void anUpdateThatMovedAWaitConditionToANewHandleRollsBackToTheOldOneAndItsData() {
        String token = signals.createHandle("000000000000", STACK_ID + "/Second");
        signals.signal(token, mapper.createObjectNode().put("Status", "SUCCESS").put("UniqueId", "update")
                .put("Data", "v2"));
        ObjectNode props = mapper.createObjectNode().put("Handle", HANDLE_PREFIX + token).put("Timeout", "900");

        StackResource updated = provision("Wait", WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE, props,
                STACK_ID + "/Handle", Map.of("Id", STACK_ID + "/Handle", "Data", "{\"create\":\"v1\"}"));
        assertEquals(STACK_ID + "/Second", updated.getPhysicalId());
        assertEquals("{\"update\":\"v2\"}", updated.getAttributes().get("Data"));

        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(STACK_ID + "/Handle", updated.getPhysicalId());
        assertEquals(Map.of("Id", STACK_ID + "/Handle", "Data", "{\"create\":\"v1\"}"), updated.getAttributes());
    }

    @Test
    void aStubHandleAnUpdateGaveAUrlGetsItsStubIdBackOnRollback() {
        StackResource migrated = provision("Handle", WaitConditionCfnProvisioner.HANDLE_TYPE, null,
                "Handle-6ffdf3d9", Map.of());
        String token = WaitConditionSignals.tokenOf(migrated.getPhysicalId()).orElseThrow();
        assertTrue(migrated.getAttributes().containsKey(CfnRollback.WAIT_CONDITION_UPDATE_SNAPSHOT_ATTR));

        assertTrue(provisioner.rollbackUpdate(migrated));
        assertEquals("Handle-6ffdf3d9", migrated.getPhysicalId());
        assertEquals(Map.of(), migrated.getAttributes());
        assertEquals(Optional.empty(), signals.handleId(token));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'abc' | 1 | Timeout must be a number of seconds from 0 to 43200.",
        "'43201' | 1 | Timeout must be a number of seconds from 0 to 43200.",
        "'-1' | 1 | Timeout must be a number of seconds from 0 to 43200.",
        "'60' | 0 | Count must be at least 1."
    })
    void aWaitConditionFailsBeforeWaitingOnATimeoutOrCountOutsideTheDocumentedLimits(String timeout, int count,
                                                                                     String reason) {
        ObjectNode props = mapper.createObjectNode().put("Handle", HANDLE_PREFIX + "unknown")
                .put("Timeout", timeout).put("Count", count);

        StackResource wait = provision("Wait", WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE, props, null, Map.of());

        assertEquals("CREATE_FAILED", wait.getStatus());
        assertEquals(reason, wait.getStatusReason());
    }

    @Test
    void aWaitConditionWithoutAHandleCompletesAtOnceAndSaysWhy() {
        StackResource wait = provision("Wait", WaitConditionCfnProvisioner.WAIT_CONDITION_TYPE, null, null, Map.of());

        assertEquals("CREATE_COMPLETE", wait.getStatus());
        assertEquals(STACK_ID + "/Wait", wait.getPhysicalId());
        assertEquals(WaitConditionCfnProvisioner.NO_SIGNALS_REASON, wait.getStatusReason());
    }

    private StackResource provision(String logicalId, String type, ObjectNode props, String physicalId,
                                    Map<String, String> attributes) {
        return provisioner.provision(logicalId, type, props, engine(), "us-east-1", "000000000000", "my-stack",
                physicalId, attributes);
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack",
                STACK_ID, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }
}
