package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code TestState} over the real service and executor, with the answers AWS gives the same requests. */
class StepFunctionsTestStateTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String INVOKE = """
            {"Type":"Task","Resource":"arn:aws:states:::lambda:invoke",
             "Parameters":{"FunctionName":"charge","Payload.$":"$"},
             "Catch":[{"ErrorEquals":["Lambda.Unknown"],"ResultPath":"$.failure","Next":"Compensate"}],
             "Next":"Receipt"}""";
    private static final String GET_ITEM = """
            {"Type":"Task","Resource":"arn:aws:states:::dynamodb:getItem",
             "Parameters":{"TableName":"ledger","Key":{"id":{"S.$":"$.id"}}},
             "ResultSelector":{"ref.$":"$.Item.id.S"},"ResultPath":"$.row","Next":"Summarise"}""";
    private static final String MAP = """
            {"Type":"Map","ItemsPath":"$.orders","MaxConcurrency":2,
             "ItemSelector":{"ref.$":"$$.Map.Item.Value.ref","pos.$":"$$.Map.Item.Index"},
             "ItemProcessor":{"ProcessorConfig":{"Mode":"INLINE"},"StartAt":"Charge","States":{
               "Charge":{"Type":"Pass","End":true}}},
             "ToleratedFailureCount":1,"ResultPath":"$.settled",
             "Catch":[{"ErrorEquals":["States.TaskFailed"],"ResultPath":"$.mapError","Next":"Compensate"}],
             "Next":"Receipt"}""";
    private static final String ORDERS = "{\"orders\": [{\"ref\": \"r1\"}, {\"ref\": \"r2\"}, {\"ref\": \"r3\"}]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private StepFunctionsService service;

    @BeforeEach
    void setUp() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        service = new StepFunctionsService(storage, new RegionResolver(REGION, ACCOUNT),
                AslExecutorFixture.builder().build(), mapper, mock(SfnMockLoader.class),
                mock(StepFunctionsEventPublisher.class), mock(KmsService.class),
                mock(StepFunctionsKeyAuthorizer.class));
    }

    @Test
    void aPassStateShowsEachStepOfItsProcessing() {
        ObjectNode request = request("""
                {"Type":"Pass","InputPath":"$.payload","Parameters":{"data":1},"ResultPath":"$.result",
                 "OutputPath":"$.result.data","Next":"Another State"}""", "{\"payload\": {\"foo\": \"bar\"}}");

        assertAnswer(request, """
                {"output":"1","nextState":"Another State","status":"SUCCEEDED"}""");

        assertAnswer(request.put("inspectionLevel", "DEBUG"), """
                {"output":"1","inspectionData":{
                   "input":"{\\"payload\\": {\\"foo\\": \\"bar\\"}}",
                   "afterInputPath":"{\\"foo\\":\\"bar\\"}",
                   "afterParameters":"{\\"data\\":1}",
                   "afterResultSelector":"{\\"data\\":1}",
                   "afterResultPath":"{\\"payload\\":{\\"foo\\":\\"bar\\"},\\"result\\":{\\"data\\":1}}"},
                 "nextState":"Another State","status":"SUCCEEDED"}""");
    }

    @Test
    void aChoiceStateAnswersWithTheBranchItTakes() {
        String choice = """
                {"Type":"Choice","Choices":[{"Variable":"$.n","NumericGreaterThan":10,"Next":"Big"}],
                 "Default":"Small"}""";
        assertAnswer(debug(choice, "{\"n\": 42}"), """
                {"inspectionData":{"afterInputPath":"{\\"n\\": 42}","input":"{\\"n\\": 42}"},
                 "nextState":"Big","output":"{\\"n\\": 42}","status":"SUCCEEDED"}""");
        assertAnswer(debug(choice, "{\"m\": 1}"), """
                {"cause":"Invalid path '$.n': The choice state's condition path references an invalid value.",
                 "error":"States.Runtime","status":"FAILED",
                 "inspectionData":{"afterInputPath":"{\\"m\\": 1}","input":"{\\"m\\": 1}"}}""");
    }

    @Test
    void aNamedStateRunsInItsStateMachinesQueryLanguage() {
        String machine = """
                {"QueryLanguage":"JSONata","StartAt":"Prepare","States":{
                  "Prepare":{"Type":"Pass","Next":"Report"},
                  "Report":{"Type":"Succeed","Output":"{% $boolean($states.context.Execution.Input.x) %}"}}}""";
        assertAnswer(request(machine, "{\"x\": 1}").put("stateName", "Report"), """
                {"output":"true","status":"SUCCEEDED"}""");
        assertRefused(request(machine, "{}").put("stateName", "report"), "ValidationException",
                "State not found in definition");
        assertRefused(request(machine, "{}").put("stateName", ""), "ValidationException",
                "1 validation error detected: Value at 'stateName' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1");
    }

    @Test
    void aStateInsideAMapReadsItsInputAsTheItem() {
        String machine = "{\"StartAt\":\"M\",\"States\":{\"M\":" + MAP
                .replace("\"Next\":\"Compensate\"", "\"Next\":\"M\"")
                .replace("\"Next\":\"Receipt\"", "\"End\":true").replace("{\"Type\":\"Pass\",\"End\":true}",
                        "{\"Type\":\"Pass\",\"Parameters\":{\"i.$\":\"$$.Map.Item.Index\","
                                + "\"v.$\":\"$$.Map.Item.Value\"},\"End\":true}") + "}}";
        assertAnswer(request(machine, "{\"a\":1}").put("stateName", "Charge"), """
                {"output":"{\\"i\\":0,\\"v\\":{\\"a\\":1}}","status":"SUCCEEDED"}""");
    }

    @Test
    void aMockedTaskKeepsTheTextOfItsResult() {
        assertAnswer(mocked(request(INVOKE, "{\"basket\": 2}"),
                "{\"StatusCode\": 200, \"Payload\": \"{}\"}"), """
                {"nextState":"Receipt","output":"{\\"StatusCode\\": 200, \\"Payload\\": \\"{}\\"}",
                 "status":"SUCCEEDED"}""");
        assertAnswer(mocked(debug(GET_ITEM, "{\"id\": \"a7\"}"), "{\"Item\": {\"id\": {\"S\": \"a7\"}}}"), """
                {"inspectionData":{"input":"{\\"id\\": \\"a7\\"}","afterInputPath":"{\\"id\\": \\"a7\\"}",
                   "afterParameters":"{\\"TableName\\":\\"ledger\\",\\"Key\\":{\\"id\\":{\\"S\\":\\"a7\\"}}}",
                   "result":"{\\"Item\\": {\\"id\\": {\\"S\\": \\"a7\\"}}}",
                   "afterResultSelector":"{\\"ref\\":\\"a7\\"}",
                   "afterResultPath":"{\\"id\\":\\"a7\\",\\"row\\":{\\"ref\\":\\"a7\\"}}"},
                 "nextState":"Summarise","output":"{\\"id\\":\\"a7\\",\\"row\\":{\\"ref\\":\\"a7\\"}}",
                 "status":"SUCCEEDED"}""");
    }

    @Test
    void aMockedErrorMeetsTheCatcher() {
        ObjectNode request = request(INVOKE, "{\"basket\": 2}");
        failing(request, "Lambda.Unknown", "it raised");
        assertAnswer(request, """
                {"cause":"it raised","error":"Lambda.Unknown","nextState":"Compensate","status":"CAUGHT_ERROR",
                 "output":"{\\"basket\\":2,\\"failure\\":{\\"Error\\":\\"Lambda.Unknown\\",\\"Cause\\":\\"it rai\
                sed\\"}}"}""");
    }

    @ParameterizedTest
    @CsvSource({"0,3", "1,6", "3,10", "4,"})
    void aMockedErrorAnswersWithTheBackoffOfTheNextRetry(int retries, Integer backoff) {
        ObjectNode request = debug("""
                {"Type":"Task","Resource":"arn:aws:states:::dynamodb:getItem","Parameters":{},
                 "Retry":[{"ErrorEquals":["Ledger.Busy"],"IntervalSeconds":3,"MaxAttempts":4,"BackoffRate":2,
                           "MaxDelaySeconds":10}],"End":true}""", "{}");
        failing(request, "Ledger.Busy", "rebalancing").putObject("stateConfiguration")
                .put("retrierRetryCount", retries);

        JsonNode answer = service.testState(request, REGION);

        assertEquals(backoff == null ? "FAILED" : "RETRIABLE", answer.path("status").asString());
        assertEquals(mapper.readTree(backoff == null ? "{\"retryIndex\":0}"
                : "{\"retryIndex\":0,\"retryBackoffIntervalSeconds\":" + backoff + "}"),
                answer.path("inspectionData").path("errorDetails"));
        assertFalse(answer.has("output"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "lambda:invoke          | {\"Payload\":{\"a\":1}}  | STRICT  | Field 'Payload' must be a string",
            "dynamodb:getItem       | {\"Item\":\"a7\"}        | PRESENT | Field 'Item' must be an object",
            "glue:startJobRun.sync  | {\"JobRun\":\"jr_7\"}    | STRICT  | Field 'JobRun' must be an object",
            "athena:startQueryExecution.sync | {\"QueryExecution\":\"q\"} | STRICT  |"
                    + " Field 'QueryExecution' must be an object",
            "elasticmapreduce:addStep.sync | {\"Step\":\"s-1\"} | PRESENT | Field 'Step' must be an object",
            "states:startExecution.sync:2 | {\"Status\":\"SUCCEEDED\"} | STRICT | Field 'ExecutionArn' is required"})
    void aMockedResultIsCheckedAgainstTheResponseOfTheApi(String resource, String result, String mode,
                                                          String problem) {
        ObjectNode request = mocked(request("{\"Type\":\"Task\",\"Resource\":\"arn:aws:states:::" + resource
                + "\",\"Parameters\":{},\"End\":true}", "{}"), result);
        ((ObjectNode) request.get("mock")).put("fieldValidationMode", mode);
        assertRefused(request, "ValidationException", "Mock result schema validation error: " + problem);

        ((ObjectNode) request.get("mock")).put("fieldValidationMode", "NONE");
        assertEquals("SUCCEEDED", service.testState(request, REGION).path("status").asString());
    }

    @Test
    void aMockedResultMayHoldFieldsTheModelDoesNotHave() {
        String startJob = "{\"Type\":\"Task\",\"Resource\":\"arn:aws:states:::glue:startJobRun.sync\","
                + "\"Parameters\":{},\"End\":true}";
        assertEquals("SUCCEEDED",
                service.testState(mocked(request(startJob, "{}"), "{\"JobRunId\": 7}"), REGION)
                        .path("status").asString());
    }

    @Test
    void aMockedMapShowsItsItemsWithoutRunningThem() {
        assertAnswer(mocked(debug(MAP, ORDERS), "[{\"paid\": 1}, {\"paid\": 2}, {\"paid\": 3}]"), """
                {"inspectionData":{
                   "input":"{\\"orders\\": [{\\"ref\\": \\"r1\\"}, {\\"ref\\": \\"r2\\"}, {\\"ref\\": \\"r3\\"}]}",
                   "afterInputPath":"{\\"orders\\": [{\\"ref\\": \\"r1\\"}, {\\"ref\\": \\"r2\\"}, {\\"ref\\"\
                : \\"r3\\"}]}",
                   "afterItemsPath":"[{\\"ref\\":\\"r1\\"}, {\\"ref\\":\\"r2\\"}, {\\"ref\\":\\"r3\\"}]",
                   "maxConcurrency":2,"toleratedFailureCount":1,
                   "afterItemSelector":"[{\\"ref\\":\\"r1\\",\\"pos\\":0}, {\\"ref\\":\\"r2\\",\\"pos\\":1}\
                , {\\"ref\\":\\"r3\\",\\"pos\\":2}]",
                   "afterResultSelector":"[{\\"paid\\": 1}, {\\"paid\\": 2}, {\\"paid\\": 3}]",
                   "afterResultPath":"{\\"orders\\":[{\\"ref\\":\\"r1\\"},{\\"ref\\":\\"r2\\"},{\\"ref\\":\\"r\
                3\\"}],\\"settled\\":[{\\"paid\\":1},{\\"paid\\":2},{\\"paid\\":3}]}"},
                 "output":"{\\"orders\\":[{\\"ref\\":\\"r1\\"},{\\"ref\\":\\"r2\\"},{\\"ref\\":\\"r3\\"}],\\"set\
                tled\\":[{\\"paid\\":1},{\\"paid\\":2},{\\"paid\\":3}]}",
                 "nextState":"Receipt","status":"SUCCEEDED"}""");
        assertRefused(mocked(request(MAP, ORDERS), "[{}]"), "ValidationException",
                "Input array does not equal the mocked result array's size");
        assertRefused(request(MAP, ORDERS), "InvalidDefinition",
                "TestState API does not support Map or Parallel states. Supported state types include: "
                        + "[Task, Wait, Pass, Succeed, Fail, Choice]");
    }

    @Test
    void aMockedMapFailsOnceMoreIterationsFailThanItTolerates() {
        ObjectNode request = failing(request(MAP, ORDERS), "States.TaskFailed", "it raised");
        assertEquals("CAUGHT_ERROR", service.testState(request, REGION).path("status").asString());
        ObjectNode configuration = request.putObject("stateConfiguration").put("errorCausedByState", "Charge")
                .put("mapIterationFailureCount", 2);
        assertAnswer(request, """
                {"cause":"The specified tolerated failure threshold was exceeded",
                 "error":"States.ExceedToleratedFailureThreshold","status":"FAILED"}""");
        configuration.put("mapIterationFailureCount", 4);
        assertRefused(request, "ValidationException",
                "Map iteration failure count must be less than or equal to the number of Map iterations");
        configuration.put("errorCausedByState", "Receipt");
        assertRefused(request, "ValidationException",
                "The ErrorCausedByState specified was not found in the state definition");
    }

    @Test
    void aCatcherOfTaskFailuresDoesNotTakeAFailedExpression() {
        JsonNode answer = service.testState(request("""
                {"QueryLanguage":"JSONata","Type":"Task","Resource":"arn:aws:states:::lambda:invoke",
                 "Arguments":{"FunctionName":"charge","Payload":"{% $states.input.absent %}"},
                 "Catch":[{"ErrorEquals":["States.TaskFailed"],"Next":"Compensate"}],"Next":"Receipt"}""", "{}")
                .put("roleArn", "arn:aws:iam::000000000000:role/r"), REGION);
        assertEquals("FAILED", answer.path("status").asString());
        assertEquals("States.QueryEvaluationError", answer.path("error").asString());
    }

    @Test
    void aBatchShowsTheItemsAnItemSelectorMadeAsText() {
        String batched = distributed("""
                "ItemsPath":"$.rows","ItemSelector":{"at.$":"$$.Map.Item.Index"},
                "ItemBatcher":{"MaxItemsPerBatch":2}""");
        JsonNode data = service.testState(mocked(debug(batched, "{\"rows\":[1,2,3]}"), "[{}, {}]"), REGION)
                .path("inspectionData");
        assertEquals("[{\"Items\":[\"{\\\"at\\\":0}\",\"{\\\"at\\\":1}\"]}, {\"Items\":[\"{\\\"at\\\":2}\"]}]",
                data.path("afterItemBatcher").asString());
    }

    @Test
    void aMapReadsTheReaderDataOfTheTest() {
        String reading = distributed("""
                "ItemReader":{"Resource":"arn:aws:states:::s3:getObject",
                  "ReaderConfig":{"InputType":"JSON","ItemsPointer":"/data/rows"},
                  "Parameters":{"Bucket":"none","Key":"k"}}""");
        ObjectNode request = mocked(debug(reading, "{}"), "[{}, {}]");
        request.putObject("stateConfiguration").put("mapItemReaderData",
                "{\"data\": {\"rows\": [{\"n\": 1}, {\"n\": 2}]}}");
        assertAnswer(request, """
                {"inspectionData":{"input":"{}","afterInputPath":"{}","maxConcurrency":0,
                   "afterItemsPointer":"[{\\"n\\":1},{\\"n\\":2}]","afterResultSelector":"[{}, {}]",
                   "afterResultPath":"[{}, {}]"},"output":"[{}, {}]","status":"SUCCEEDED"}""");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ToleratedFailurePercentagePath | 101      | ToleratedFailurePercentage must be between 0 and 100.",
            "MaxConcurrencyPath             | -1       | MaxConcurrency cannot be negative but was: -1",
            "ToleratedFailureCountPath      | \"some\" | The ToleratedFailureCountPath field refers to value \"some\""
                    + " which is not a valid integer: $.v"})
    void aMapFieldReadOutOfItsRangeFailsTheState(String field, String value, String cause) {
        JsonNode answer = service.testState(mocked(debug(distributed("\"ItemsPath\":\"$.rows\",\"" + field
                + "\":\"$.v\""), "{\"rows\":[],\"v\":" + value + "}"), "[]"), REGION);
        assertEquals("States.Runtime", answer.path("error").asString());
        assertEquals(cause, answer.path("cause").asString());
        assertFalse(answer.path("inspectionData").has("afterItemsPath"));
    }

    @Test
    void aMockedParallelTakesOneResultForEachBranch() {
        String parallel = """
                {"Type":"Parallel","Branches":[
                   {"StartAt":"A","States":{"A":{"Type":"Pass","End":true}}},
                   {"StartAt":"B","States":{"B":{"Type":"Pass","End":true}}}],
                 "ResultPath":"$.legs","Next":"Receipt"}""";
        assertAnswer(mocked(request(parallel, "{\"t\": 1}"), "[1, 2]"), """
                {"nextState":"Receipt","output":"{\\"t\\":1,\\"legs\\":[1,2]}","status":"SUCCEEDED"}""");
        assertRefused(mocked(request(parallel, "{}"), "[1]"), "ValidationException",
                "Mocked result must contain the same number of items as number of Parallel branches.");
    }

    @Test
    void variablesAreReadAndAssigned() {
        ObjectNode request = debug("""
                {"Type":"Pass","Parameters":{"sum.$":"States.MathAdd($a, 1)"},"Assign":{"b.$":"$.sum"},"End":true}""",
                "{}").put("variables", "{\"a\": 1}");
        JsonNode answer = service.testState(request, REGION);
        assertEquals("{\"sum\":2}", answer.path("output").asString());
        assertEquals("{\"a\":1,\"b\":2}", answer.path("inspectionData").path("variables").asString());

        assertRefused(request.put("variables", "{\"1bad\": 1}"), "ValidationException",
                "Invalid variable name '1bad': the variable name contains invalid characters.");
        assertRefused(request.put("variables", "[]"), "ValidationException",
                "The value of 'variables' must be a valid JSON object.");
        assertRefused(request.put("variables", "{"), "ValidationException",
                "The value of 'variables' is not valid JSON.");
    }

    @Test
    void theContextOfAMockedTestIsRead() {
        ObjectNode request = request("""
                {"Type":"Task","Resource":"arn:aws:states:::lambda:invoke","ResultSelector":{"t.$":"$$.Task.Token"},
                 "Next":"Receipt"}""", "{}").put("context", "{\"Task\": {\"Token\": \"tok\"}}");
        assertRefused(request.deepCopy().put("roleArn", "arn:aws:iam::000000000000:role/r"), "ValidationException",
                "TestState does not support context when a mock is not specified.");
        assertEquals("{\"t\":\"tok\"}", service.testState(mocked(request, "{}"), REGION).path("output").asString());
    }

    @Test
    void whatAMockDoesNotGoWithIsRefused() {
        assertRefused(request(INVOKE, "{}"), "ValidationException",
                "RoleArn must be specified when testing a Task state");
        assertRefused(mocked(request("{\"Type\":\"Succeed\"}", "{}"), "{}"), "ValidationException",
                "State type 'Succeed' is not supported when a mock is specified");
        assertRefused(mocked(request(INVOKE, "{}"), "{}").put("revealSecrets", true), "ValidationException",
                "TestState does not support RevealSecrets when a mock is specified.");
        ObjectNode both = mocked(request(INVOKE, "{}"), "{}");
        ((ObjectNode) both.get("mock")).putObject("errorOutput").put("error", "E");
        assertRefused(both, "ValidationException",
                "A test mock should have only one of the following fields: [result, errorOutput].");
        ObjectNode job = request(INVOKE.replace("lambda:invoke", "glue:startJobRun.sync"), "{}")
                .put("roleArn", "arn:aws:iam::000000000000:role/r");
        assertTrue(assertThrows(AwsException.class, () -> service.testState(job, REGION)).getMessage()
                .contains("requires a mock"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{ not json | The state definition must be valid JSON",
            "{\"End\":true} | Missing required field: 'Type'",
            "{\"Type\":\"Succeed\",\"Assign\":{}} | Invalid State Machine Definition: 'SCHEMA_VALIDATION_FAILED: "
                    + "Field 'Assign' is not supported at /States/StateName'",
            "{\"Type\":\"Pass\",\"Resource\":\"r\"} | Invalid State Machine Definition: 'SCHEMA_VALIDATION_FAILED: "
                    + "Field 'Resource' is not supported at /States/StateName'"})
    void anInvalidDefinitionIsRefused(String definition, String message) {
        assertRefused(request(definition, "{}"), "InvalidDefinition", message);
    }

    @Test
    void theRequestIsCheckedAsAwsWordsIt() {
        String pass = "{\"Type\":\"Pass\"}";
        assertRefused(request(pass, "this-is-not-json"), "InvalidExecutionInput",
                "Invalid State Machine Execution Input: 'Unrecognized token 'this': was expecting (JSON String, "
                        + "Number, Array, Object or token 'null', 'true' or 'false')'");
        assertRefused(request(pass, "{}").put("inspectionLevel", "ALL"), "ValidationException",
                "1 validation error detected: Value 'ALL' at 'inspectionLevel' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [TRACE, INFO, DEBUG]");
        assertRefused(request(pass, "{}").put("roleArn", "invalid"), "InvalidArn", "Invalid Role Arn: 'invalid'");
        assertRefused(request(pass, "\"" + "é".repeat(131_072) + "\""), "ValidationException",
                "1 validation error detected: Value at 'input' failed to satisfy constraint: "
                        + "Member must have size less than or equal to 262144 bytes in UTF-8 encoding");
        assertEquals("SUCCEEDED", service.testState(request(pass, "\"" + "é".repeat(131_071) + "\""), REGION)
                .path("status").asString());
    }

    private static String distributed(String fields) {
        return "{\"Type\":\"Map\"," + fields + ",\"ItemProcessor\":{\"ProcessorConfig\":{\"Mode\":\"DISTRIBUTED\","
                + "\"ExecutionType\":\"EXPRESS\"},\"StartAt\":\"T\",\"States\":{"
                + "\"T\":{\"Type\":\"Pass\",\"End\":true}}},"
                + "\"End\":true}";
    }

    private ObjectNode request(String definition, String input) {
        return mapper.createObjectNode().put("definition", definition).put("input", input);
    }

    private ObjectNode debug(String definition, String input) {
        return request(definition, input).put("inspectionLevel", "DEBUG");
    }

    private static ObjectNode mocked(ObjectNode request, String result) {
        request.putObject("mock").put("result", result);
        return request;
    }

    private static ObjectNode failing(ObjectNode request, String error, String cause) {
        request.putObject("mock").putObject("errorOutput").put("error", error).put("cause", cause);
        return request;
    }

    private void assertAnswer(ObjectNode request, String expected) {
        assertEquals(mapper.readTree(expected), mapper.readTree(service.testState(request, REGION).toString()));
    }

    private void assertRefused(ObjectNode request, String code, String message) {
        AwsException refusal = assertThrows(AwsException.class, () -> service.testState(request, REGION));
        assertEquals(message, refusal.getMessage());
        assertEquals(code, refusal.getErrorCode());
    }
}
