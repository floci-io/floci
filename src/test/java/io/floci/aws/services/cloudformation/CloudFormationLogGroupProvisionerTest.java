package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.LogGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression for the "Persisted Name Mode Is Lost" review finding on #1965: a log group persisted
 * by a floci version before FlociLogGroupNameMode existed has no recorded mode, so the fix must
 * infer explicit vs. generated from the physical id's shape rather than default to one or the other.
 */
class CloudFormationLogGroupProvisionerTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String STACK_NAME = "test-stack";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private CloudWatchLogsService logsService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        logsService = mock(CloudWatchLogsService.class);
        // Naming the service is enough: the fixture wires LogsCfnProvisioner from it, the way CDI
        // does. Testing through the dispatcher rather than the provisioner directly also covers the
        // plumbing that carries existingPhysicalId and existingAttributes into ProvisionContext.
        provisioner = CfnProvisionerFixture.builder()
                .objectMapper(mapper)
                .logs(logsService)
                .build();
    }

    @Test
    void legacyGeneratedNameWithNoRecordedMode_reconcilesInPlace() {
        // A physical id matching the exact <stackName>-<logicalId>-<12 hex chars> shape must have
        // been auto-generated, even with no recorded mode, so it should be reconciled, not replaced.
        String legacyGeneratedName = STACK_NAME + "-LogGroup-abc123def456";
        LogGroup group = new LogGroup();
        group.setLogGroupName(legacyGeneratedName);
        when(logsService.describeLogGroups(legacyGeneratedName, REGION)).thenReturn(List.of(group));

        StackResource result = provision("{}", legacyGeneratedName, Map.of());

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertEquals(legacyGeneratedName, result.getPhysicalId());
        verify(logsService, never()).createLogGroup(eq(legacyGeneratedName), isNull(), anyMap(), eq(REGION));
        verify(logsService, never()).deleteLogGroup(legacyGeneratedName, REGION);
        verify(logsService).deleteRetentionPolicy(legacyGeneratedName, REGION);
    }

    private StackResource provision(String propertiesJson, String existingPhysicalId,
                                    Map<String, String> existingAttributes) {
        return provisioner.provision("LogGroup", "AWS::Logs::LogGroup", props(propertiesJson), engine(),
                REGION, ACCOUNT_ID, STACK_NAME, existingPhysicalId, existingAttributes);
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine(
                ACCOUNT_ID, REGION, STACK_NAME, "stack/id",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    private JsonNode props(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
