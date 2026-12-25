package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.LambdaCrossAccountOperations.Operation;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static io.floci.aws.services.lambda.LambdaRestFixtures.lambda;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A read of a function, its aliases, versions or configuration given a full or partial ARN naming another account
 * is answered from that account's function, as the Lambda guide lists what a function's policy can grant another
 * account; a function missing there is not found, whatever the caller's account holds under the
 * name; and a name, or an ARN of the caller's own account, reads the caller's function as before. Each read is
 * told apart by data its function holds in each account.
 */
@QuarkusTest
class LambdaForeignArnReadIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "444455556666";
    private static final String CALLER = "777788889999";
    // The retry attempts and reserved concurrency LambdaCrossAccountOperations.createFunction gives each account's
    // function for its count, which tell the reads apart.
    private static final Map<String, Integer> RETRIES = Map.of(OWNER, 1, CALLER, 2);
    private static final Map<String, Integer> RESERVED = Map.of(OWNER, 4, CALLER, 5);

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** A read, by its path under the function, and which account the data it answers with came from. */
    record Read(String operation, String path, Function<Response, String> account) {
        @Override
        public String toString() {
            return operation;
        }
    }

    static List<Read> reads() {
        return List.of(
                new Read("ListAliases", "/2015-03-31/functions/{f}/aliases",
                        response -> accountOf(response.path("Aliases[0].AliasArn"))),
                new Read("ListVersionsByFunction", "/2015-03-31/functions/{f}/versions",
                        response -> accountOf(response.path("Versions.find { it.Version == '1' }.FunctionArn"))),
                new Read("GetAlias", "/2015-03-31/functions/{f}/aliases/live",
                        response -> accountOf(response.path("AliasArn"))),
                new Read("GetFunctionConcurrency", "/2019-09-30/functions/{f}/concurrency",
                        response -> keyOf(RESERVED, response.path("ReservedConcurrentExecutions"))),
                new Read("GetPolicy", "/2015-03-31/functions/{f}/policy",
                        response -> accountOf(JsonPath.from(response.<String>path("Policy"))
                                .getString("Statement[0].Resource"))),
                new Read("GetFunctionEventInvokeConfig", "/2019-09-25/functions/{f}/event-invoke-config",
                        response -> keyOf(RETRIES, response.path("MaximumRetryAttempts"))),
                new Read("ListFunctionEventInvokeConfigs", "/2019-09-25/functions/{f}/event-invoke-config/list",
                        response -> keyOf(RETRIES,
                                response.path("FunctionEventInvokeConfigs[0].MaximumRetryAttempts"))),
                new Read("GetFunctionUrlConfig", "/2021-10-31/functions/{f}/url",
                        response -> accountOf(response.path("FunctionArn"))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reads")
    void aFullOrPartialArnOfAnotherAccountReadsThatAccountsFunction(Read read) {
        String name = "foreign-" + suffix();

        assertReadsTheFunctionOf(OWNER, read, name, arn(OWNER, name), OWNER + ":function:" + name);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reads")
    void aFunctionMissingInTheAccountTheArnNamesIsNotFound(Read read) {
        String name = "absent-" + suffix();
        createFunction(CALLER, name);

        get(CALLER, read, arn(OWNER, name)).then()
                .statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    /** The same of every operation the Lambda guide says another account can be granted, writes included. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("io.floci.aws.services.lambda.LambdaCrossAccountOperations#operations")
    void anOperationOnAFunctionMissingInTheAccountItsArnNamesLeavesTheCallersAlone(Operation operation) {
        String name = "absent-" + suffix();
        createFunction(CALLER, name);
        String before = LambdaCrossAccountOperations.state(CALLER, arn(CALLER, name));

        operation.call(CALLER, arn(OWNER, name)).then()
                .statusCode(404).body("__type", equalTo("ResourceNotFoundException"));

        assertEquals(before, LambdaCrossAccountOperations.state(CALLER, arn(CALLER, name)));
    }

    /**
     * An ARN naming another Region is refused before anything is read, rather than read in the request's Region in
     * the account it names, where the owner has a function of that name.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("reads")
    void anArnOfAnotherAccountInAnotherRegionIsRefusedBeforeTheRead(Read read) {
        String name = "region-" + suffix();
        createFunction(OWNER, name);
        createFunction(CALLER, name);
        String otherRegion = "arn:aws:lambda:us-west-2:" + OWNER + ":function:" + name;

        get(CALLER, read, otherRegion).then()
                .statusCode(400).body("__type", equalTo("InvalidParameterValueException"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("reads")
    void aNameOrAnArnOfTheCallersAccountReadsTheCallersFunction(Read read) {
        String name = "own-" + suffix();

        assertReadsTheFunctionOf(CALLER, read, name, name, arn(CALLER, name), CALLER + ":function:" + name);
    }

    /** A function without a durable execution answers too, so only the owner's function being there tells the two. */
    @Test
    void theDurableExecutionsListedAreThoseOfTheFunctionTheArnNames() {
        String name = "durable-" + suffix();
        String path = "/2025-12-01/functions/{f}/durable-executions";
        createFunction(CALLER, name);
        lambda(CALLER).get(path, arn(OWNER, name)).then()
                .statusCode(404).body("__type", equalTo("ResourceNotFoundException"));

        createFunction(OWNER, name);

        for (String functionName : List.of(arn(OWNER, name), OWNER + ":function:" + name)) {
            lambda(CALLER).get(path, functionName).then().statusCode(200).body("DurableExecutions.size()", equalTo(0));
        }
    }

    /** Both accounts have a function of this name; each way to write it answers with the expected account's. */
    private void assertReadsTheFunctionOf(String account, Read read, String name, String... functionNames) {
        createFunction(OWNER, name);
        createFunction(CALLER, name);

        for (String functionName : functionNames) {
            Response response = get(CALLER, read, functionName);
            assertEquals(200, response.statusCode(), functionName + ": " + response.asString());
            assertEquals(account, read.account().apply(response), functionName);
        }
    }

    private static Response get(String account, Read read, String functionName) {
        return lambda(account).get(read.path(), functionName);
    }

    /** The function every operation is tried on, with the policy and URL the reads here answer with too. */
    private void createFunction(String account, String name) {
        LambdaCrossAccountOperations.createFunction(cleanup, account, name, RETRIES.get(account));
        lambda(account).body("""
                {"StatementId":"read","Action":"lambda:GetFunction","Principal":"%s"}""".formatted(account))
                .post("/2015-03-31/functions/{f}/policy", name).then().statusCode(201);
        lambda(account).body("{\"AuthType\":\"NONE\"}")
                .post("/2021-10-31/functions/{f}/url", name).then().statusCode(201);
    }

    private static String arn(String account, String name) {
        return "arn:aws:lambda:" + REGION + ":" + account + ":function:" + name;
    }

    private static String accountOf(String arn) {
        return arn == null ? null : arn.split(":")[4];
    }

    private static String keyOf(Map<String, Integer> byAccount, Object value) {
        return byAccount.entrySet().stream().filter(entry -> entry.getValue().equals(value))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
