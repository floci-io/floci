package io.floci.aws.services.lambda;

import io.floci.aws.testing.PartitionCleanup;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.floci.aws.services.lambda.LambdaRestFixtures.lambda;

/**
 * The operations the Lambda guide lists as what a function's resource-based policy can grant another account ("The
 * following Lambda API actions support resource-based policies"), each as a request on a function: all of them but
 * {@code Invoke}, {@code GetFunction} and {@code ListAliases}, which {@link LambdaCrossAccountInvokeIntegrationTest}
 * tests. tools/aws/test_regen_iam_request_resources.py reads the names here, so one the guide adds has to be added.
 */
final class LambdaCrossAccountOperations {

    static final String FUNCTION = "/2015-03-31/functions/{f}";
    private static final String CONCURRENCY = "/2017-10-31/functions/{f}/concurrency";
    static final String EVENT_INVOKE = "/2019-09-25/functions/{f}/event-invoke-config";
    private static final String PROVISIONED = "/2019-09-30/functions/{f}/provisioned-concurrency";
    private static final String TAGS = "/2017-03-31/tags/{f}";
    private static final Map<String, String> VERSION = Map.of("Qualifier", "1");

    private LambdaCrossAccountOperations() {
    }

    /** An operation: its request on a function, and the version its action is checked on, or null for the function. */
    record Operation(String name, String method, String path, Map<String, String> query, String body) {

        boolean reads() {
            return "GET".equals(method);
        }

        String qualifier() {
            return query.get("Qualifier");
        }

        Response call(String accessKeyId, String function) {
            RequestSpecification request = lambda(accessKeyId).queryParams(query);
            return (body == null ? request : request.body(body)).request(method, path, function);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    static List<Operation> operations() {
        return List.of(
                new Operation("CreateAlias", "POST", FUNCTION + "/aliases", Map.of(),
                        "{\"Name\":\"next\",\"FunctionVersion\":\"1\"}"),
                new Operation("DeleteAlias", "DELETE", FUNCTION + "/aliases/live", Map.of(), null),
                new Operation("DeleteFunction", "DELETE", FUNCTION, Map.of(), null),
                new Operation("DeleteFunctionConcurrency", "DELETE", CONCURRENCY, Map.of(), null),
                new Operation("DeleteFunctionEventInvokeConfig", "DELETE", EVENT_INVOKE, Map.of(), null),
                new Operation("DeleteProvisionedConcurrencyConfig", "DELETE", PROVISIONED, VERSION, null),
                new Operation("GetAlias", "GET", FUNCTION + "/aliases/live", Map.of(), null),
                new Operation("GetFunctionConcurrency", "GET", "/2019-09-30/functions/{f}/concurrency", Map.of(), null),
                new Operation("GetFunctionConfiguration", "GET", FUNCTION + "/configuration", Map.of(), null),
                new Operation("GetFunctionEventInvokeConfig", "GET", EVENT_INVOKE, Map.of(), null),
                new Operation("GetPolicy", "GET", FUNCTION + "/policy", Map.of(), null),
                new Operation("GetProvisionedConcurrencyConfig", "GET", PROVISIONED, VERSION, null),
                new Operation("ListFunctionEventInvokeConfigs", "GET", EVENT_INVOKE + "/list", Map.of(), null),
                new Operation("ListProvisionedConcurrencyConfigs", "GET", PROVISIONED, Map.of("List", "ALL"), null),
                new Operation("ListTags", "GET", TAGS, Map.of(), null),
                new Operation("ListVersionsByFunction", "GET", FUNCTION + "/versions", Map.of(), null),
                new Operation("PublishVersion", "POST", FUNCTION + "/versions", Map.of(), "{}"),
                new Operation("PutFunctionConcurrency", "PUT", CONCURRENCY, Map.of(),
                        "{\"ReservedConcurrentExecutions\":7}"),
                new Operation("PutFunctionEventInvokeConfig", "PUT", EVENT_INVOKE, Map.of(),
                        "{\"MaximumRetryAttempts\":0}"),
                new Operation("PutProvisionedConcurrencyConfig", "PUT", PROVISIONED, VERSION,
                        "{\"ProvisionedConcurrentExecutions\":3}"),
                new Operation("TagResource", "POST", TAGS, Map.of(), "{\"Tags\":{\"added\":\"yes\"}}"),
                new Operation("UntagResource", "DELETE", TAGS, Map.of("tagKeys", "owner"), null),
                new Operation("UpdateAlias", "PUT", FUNCTION + "/aliases/live", Map.of(),
                        "{\"Description\":\"changed\"}"),
                new Operation("UpdateFunctionCode", "PUT", FUNCTION + "/code", Map.of(),
                        "{\"ZipFile\":\"" + zip() + "\"}"),
                new Operation("UpdateFunctionEventInvokeConfig", "POST", EVENT_INVOKE, Map.of(),
                        "{\"MaximumRetryAttempts\":0}"));
    }

    /**
     * Creates the function {@code name} of {@code account} with everything an operation reads or changes: version 1,
     * a configuration no version has yet, the alias {@code live}, and its concurrency, event-invoke and provisioned
     * configurations and a tag, {@code count} and the account telling each account's apart. Its ARN.
     */
    static String createFunction(PartitionCleanup cleanup, String account, String name, int count) {
        String arn = LambdaRestFixtures.createFunction(cleanup, account, name);
        LambdaRestFixtures.publishVersionAndAlias(account, name, "live");
        lambda(account).body("{\"Description\":\"of " + account + "\"}").put(FUNCTION + "/configuration", name)
                .then().statusCode(200);
        lambda(account).body("{\"ReservedConcurrentExecutions\":" + (count + 3) + "}").put(CONCURRENCY, name)
                .then().statusCode(200);
        lambda(account).body("{\"MaximumRetryAttempts\":" + count + "}").put(EVENT_INVOKE, name)
                .then().statusCode(200);
        lambda(account).queryParams(VERSION).body("{\"ProvisionedConcurrentExecutions\":" + count + "}")
                .put(PROVISIONED, name).then().statusCode(202);
        lambda(account).body("{\"Tags\":{\"owner\":\"" + account + "\"}}").post(TAGS, arn).then().statusCode(204);
        return arn;
    }

    /** What each read answers the function's own account with, so a change to anything of it shows. */
    static String state(String account, String arn) {
        StringBuilder state = new StringBuilder();
        operations().stream().filter(Operation::reads)
                .forEach(read -> state.append(read).append(answer(read.call(account, arn))).append('\n'));
        return state.append(answer(lambda(account).get(FUNCTION + "/aliases", arn))).toString();
    }

    /** An answer's body, without how far the allocation of a provisioned configuration has come. */
    static String answer(Response response) {
        return response.asString().replaceAll("\"Status(Reason)?\":\"[^\"]*\"", "");
    }

    private static String zip() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("index.js"));
            zip.write("exports.handler = async () => 'changed';".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
}
