package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A DynamoDB task calls DynamoDB as the role the task acts as, the state machine's, so what the operation reads and
 * writes in Amazon S3 as its caller (an import's source, an export's files) is decided for that role.
 */
class AslExecutorDynamoDbTaskRoleTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/task-role";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbJsonHandler dynamoDb;
    private AslExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        dynamoDb = mock(DynamoDbJsonHandler.class);
        when(dynamoDb.handleAsRole(anyString(), any(), anyString(), anyString()))
                .thenAnswer(call -> Response.ok(mapper.createObjectNode()).build());
        when(dynamoDb.handle(anyString(), any(), anyString()))
                .thenAnswer(call -> Response.ok(mapper.createObjectNode()).build());
        executor = AslExecutorFixture.builder().objectMapper(mapper).dynamoDbJsonHandler(dynamoDb).build();
    }

    @Test
    void anSdkTaskCallsDynamoDbAsTheStateMachinesRole() throws Exception {
        Execution execution = run(ROLE, "arn:aws:states:::aws-sdk:dynamodb:importTable",
                "{\"InputFormat\":\"CSV\"}");

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        verify(dynamoDb).handleAsRole(eq("ImportTable"), any(JsonNode.class), eq(REGION), eq(ROLE));
        verify(dynamoDb, never()).handle(anyString(), any(), anyString());
    }

    @Test
    void anOptimizedTaskCallsDynamoDbAsTheStateMachinesRole() throws Exception {
        Execution execution = run(ROLE, "arn:aws:states:::dynamodb:getItem",
                "{\"TableName\":\"orders\",\"Key\":{\"id\":{\"S\":\"1\"}}}");

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        verify(dynamoDb).handleAsRole(eq("GetItem"), any(JsonNode.class), eq(REGION), eq(ROLE));
    }

    /** A state machine without a role calls DynamoDB as it did, with no role to decide what it reads. */
    @Test
    void aStateMachineWithoutARoleCallsDynamoDbAsBefore() throws Exception {
        Execution execution = run(null, "arn:aws:states:::aws-sdk:dynamodb:importTable", "{\"InputFormat\":\"CSV\"}");

        assertEquals("SUCCEEDED", execution.getStatus(), execution.getCause());
        verify(dynamoDb).handle(eq("ImportTable"), any(JsonNode.class), eq(REGION));
        verify(dynamoDb, never()).handleAsRole(anyString(), any(), anyString(), anyString());
    }

    private Execution run(String roleArn, String resource, String parameters) {
        StateMachine stateMachine = new StateMachine();
        stateMachine.setName("tables");
        stateMachine.setStateMachineArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":stateMachine:tables");
        stateMachine.setRoleArn(roleArn);
        stateMachine.setDefinition("""
                {"StartAt":"Call","States":{"Call":{"Type":"Task","Resource":"%s","Parameters":%s,"End":true}}}
                """.formatted(resource, parameters));
        Execution execution = new Execution();
        execution.setName("tables-execution");
        execution.setExecutionArn("arn:aws:states:" + REGION + ":" + ACCOUNT + ":execution:tables:tables-execution");
        execution.setStateMachineArn(stateMachine.getStateMachineArn());
        execution.setInput("{}");
        executor.executeSync(stateMachine, execution, new ArrayList<>(), (updated, events) -> { });
        return execution;
    }
}
