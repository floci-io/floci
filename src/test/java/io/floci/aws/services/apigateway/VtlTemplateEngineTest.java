package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class VtlTemplateEngineTest {

    @Inject
    VtlTemplateEngine engine;

    private VtlTemplateEngine.VtlContext ctx(String body) {
        return new VtlTemplateEngine.VtlContext(
                body,
                Map.of("Content-Type", "application/json", "Authorization", "Bearer xyz"),
                Map.of("limit", "10"),
                Map.of("proxy", "users/123"),
                "prod",
                "POST",
                "/users",
                "req-123",
                "000000000000",
                Map.of(),
                Map.of()
        );
    }

    @Test
    void passthrough_nullTemplate() {
        String result = engine.evaluate(null, ctx("{\"key\":\"value\"}")).body();
        assertEquals("{\"key\":\"value\"}", result);
    }

    @Test
    void passthrough_emptyTemplate() {
        String result = engine.evaluate("", ctx("{\"key\":\"value\"}")).body();
        assertEquals("{\"key\":\"value\"}", result);
    }

    @Test
    void inputBody() {
        String result = engine.evaluate("$input.body()", ctx("{\"key\":\"value\"}")).body();
        assertEquals("{\"key\":\"value\"}", result);
    }

    @Test
    void inputJson_root() {
        String result = engine.evaluate("$input.json('$')", ctx("{\"name\":\"Alice\",\"age\":30}")).body();
        // Should return the full body as JSON
        assertTrue(result.contains("Alice"));
        assertTrue(result.contains("30"));
    }

    @Test
    void inputJson_nested() {
        String result = engine.evaluate("$input.json('$.name')", ctx("{\"name\":\"Bob\"}")).body();
        assertEquals("\"Bob\"", result);
    }

    @Test
    void parsedMapAndCollectionMethodsInResponseTemplate() {
        String template = "#set($parsed = $util.parseJson($input.body))"
                + "#if($parsed.headers)$parsed.headers.isEmpty()|$parsed.headers.size()|"
                + "#foreach($entry in $parsed.headers.entrySet())$entry.getKey()=$entry.getValue()#end|"
                + "$parsed.items.isEmpty()|$parsed.items.size()|#foreach($item in $parsed.items)$item#end#end";

        String result = engine.evaluate(template, ctx("{\"headers\":{\"x-test\":\"yes\"},\"items\":[\"a\",\"b\"]}"))
                .body().trim();

        assertEquals("false|1|x-test=yes|false|2|ab", result);
    }

    @Test
    void inputPath() {
        String result = engine.evaluate("$input.path('$.name')", ctx("{\"name\":\"Carol\"}")).body();
        assertEquals("Carol", result);
    }

    @Test
    void inputParams() {
        String result = engine.evaluate("$input.params().querystring.limit", ctx("{}")).body();
        assertEquals("10", result);
    }

    @Test
    void utilEscapeJavaScript_singleQuotes() {
        String body = "{\"msg\":\"hello 'world'\"}";
        String result = engine.evaluate("$util.escapeJavaScript($input.body())", ctx(body)).body();
        assertTrue(result.contains("\\'world\\'"), "Single quotes should be escaped: " + result);
    }

    @Test
    void utilEscapeJavaScript_doubleQuotes() {
        String result = engine.evaluate("$util.escapeJavaScript('he said \"hi\"')", ctx("{}")).body();
        assertEquals("he said \\\"hi\\\"", result);
    }

    @Test
    void utilEscapeJavaScript_forwardSlash() {
        String result = engine.evaluate("$util.escapeJavaScript('a/b/c')", ctx("{}")).body();
        assertEquals("a\\/b\\/c", result);
    }

    @Test
    void utilEscapeJavaScript_controlChars() {
        // Test backspace, form feed
        VtlTemplateEngine.UtilVariable util = new VtlTemplateEngine.UtilVariable(JacksonConfig.jsonMapper());
        String result = util.escapeJavaScript("a\bb\fc");
        assertEquals("a\\bb\\fc", result);
    }

    @Test
    void utilEscapeJavaScript_unicode() {
        VtlTemplateEngine.UtilVariable util = new VtlTemplateEngine.UtilVariable(JacksonConfig.jsonMapper());
        String result = util.escapeJavaScript("café");
        assertEquals("caf\\u00e9", result);
    }

    @Test
    void utilEscapeJavaScript_backslash() {
        VtlTemplateEngine.UtilVariable util = new VtlTemplateEngine.UtilVariable(JacksonConfig.jsonMapper());
        String result = util.escapeJavaScript("a\\b");
        assertEquals("a\\\\b", result);
    }

    @Test
    void utilEscapeJavaScript_newlineTabCr() {
        VtlTemplateEngine.UtilVariable util = new VtlTemplateEngine.UtilVariable(JacksonConfig.jsonMapper());
        String result = util.escapeJavaScript("a\nb\tc\rd");
        assertEquals("a\\nb\\tc\\rd", result);
    }

    @Test
    void utilUrlEncodeDecode() {
        String result = engine.evaluate("$util.urlEncode('hello world')", ctx("{}")).body();
        assertEquals("hello+world", result);

        String decoded = engine.evaluate("$util.urlDecode('hello+world')", ctx("{}")).body();
        assertEquals("hello world", decoded);
    }

    @Test
    void utilBase64EncodeDecode() {
        String encoded = engine.evaluate("$util.base64Encode('test data')", ctx("{}")).body();
        assertEquals("dGVzdCBkYXRh", encoded);

        String decoded = engine.evaluate("$util.base64Decode('dGVzdCBkYXRh')", ctx("{}")).body();
        assertEquals("test data", decoded);
    }

    @Test
    void contextVariables() {
        String result = engine.evaluate(
                "$context.stage:$context.httpMethod:$context.resourcePath:$context.requestId",
                ctx("{}")).body();
        assertEquals("prod:POST:/users:req-123", result);
    }

    @Test
    void contextIdentity() {
        String result = engine.evaluate("$context.identity.sourceIp", ctx("{}")).body();
        assertEquals("127.0.0.1", result);
    }

    @Test
    void contextAuthorizer() {
        VtlTemplateEngine.VtlContext authorizerCtx = new VtlTemplateEngine.VtlContext(
                "{}", Map.of(), Map.of(), Map.of(), "prod", "POST", "/users",
                "req-123", "000000000000", Map.of(),
                Map.of(
                        "principalId", "test-user",
                        "key_id", "KEY-123",
                        "numberKey", "1",
                        "booleanKey", "true",
                        "identity", "{\"tenant\":\"t-9\"}"));
        String template = "#set($identity = $util.parseJson($context.authorizer.identity))"
                + "#set($numberIsString = $context.authorizer.numberKey == \"1\")"
                + "#set($booleanIsString = $context.authorizer.booleanKey == \"true\")"
                + "$context.authorizer.principalId|$context.authorizer.key_id|$identity.tenant"
                + "|$numberIsString|$booleanIsString";

        assertEquals("test-user|KEY-123|t-9|true|true", engine.evaluate(template, authorizerCtx).body());
    }

    @Test
    void contextErrorForGatewayResponses() {
        VtlTemplateEngine.VtlContext errorCtx = new VtlTemplateEngine.VtlContext(
                null, Map.of(), Map.of(), Map.of(), "prod", "GET", "/users",
                "req-123", "000000000000", Map.of(), null,
                Map.of("path", "/prod/users",
                        "error", Map.of("message", "Missing Authentication Token",
                                "messageString", "\"Missing Authentication Token\"",
                                "responseType", "MISSING_AUTHENTICATION_TOKEN",
                                "validationErrorString", "")));
        String template = "{\"message\":$context.error.messageString,"
                + "\"raw\":\"$context.error.message\",\"type\":\"$context.error.responseType\","
                + "\"path\":\"$context.path\",\"stage\":\"$context.stage\"}";

        assertEquals("{\"message\":\"Missing Authentication Token\",\"raw\":\"Missing Authentication Token\","
                + "\"type\":\"MISSING_AUTHENTICATION_TOKEN\",\"path\":\"/prod/users\",\"stage\":\"prod\"}",
                engine.evaluate(template, errorCtx).body());
        // Outside a gateway response $context.error is simply absent.
        assertEquals("$context.error", engine.evaluate("$context.error", ctx("{}")).body());
    }

    @Test
    void stageVariables() {
        VtlTemplateEngine.VtlContext svCtx = new VtlTemplateEngine.VtlContext(
                "{}", Map.of(), Map.of(), Map.of(), "prod", "GET", "/",
                "req-1", "000000000000", Map.of("tableName", "my-table"), Map.of());
        String result = engine.evaluate("$stageVariables.tableName", svCtx).body();
        assertEquals("my-table", result);
    }

    @Test
    void sfnRequestTemplate() {
        String template = """
                {"stateMachineArn": "arn:aws:states:us-east-1:000:sm:test", "input": "$util.escapeJavaScript($input.json('$'))"}""";
        String body = "{\"id\":\"123\",\"message\":\"hello\"}";
        String result = engine.evaluate(template, ctx(body)).body();

        assertTrue(result.contains("arn:aws:states:us-east-1:000:sm:test"));
        assertTrue(result.contains("\\\"id\\\""));
        assertTrue(result.contains("\\\"123\\\""));

        // Verify it's valid JSON when we unescape the input field
        assertDoesNotThrow(() -> JacksonConfig.jsonMapper().readTree(result));
    }

    @Test
    void velocityDirectives_set() {
        String template = """
                #set($body = $input.path('$'))
                {"value": "$body.name"}""";
        String result = engine.evaluate(template, ctx("{\"name\":\"Dave\"}")).body().trim();
        assertTrue(result.contains("Dave"));
    }

    @Test
    void inputJson_arrayIndex() {
        String body = "{\"items\":[{\"id\":\"first\"},{\"id\":\"second\"}]}";
        String result = engine.evaluate("$input.json('$.items[0].id')", ctx(body)).body();
        assertEquals("\"first\"", result);
    }

    @Test
    void inputJson_arrayIndexNested() {
        String body = "{\"data\":[[[\"deep\"]]]}";
        String result = engine.evaluate("$input.json('$.data[0][0][0]')", ctx(body)).body();
        assertEquals("\"deep\"", result);
    }

    @Test
    void inputPath_arrayIndex() {
        String body = "{\"users\":[{\"name\":\"Eve\"},{\"name\":\"Frank\"}]}";
        String result = engine.evaluate("$input.path('$.users[1].name')", ctx(body)).body();
        assertEquals("Frank", result);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            $['user-id']                | "u1"
            $.user-id                   | "u1"
            $['address']['zip code']    | 1000
            $.items[*].id               | ["a","b"]
            $.items[?(@.qty > 1)].id    | ["b"]
            $..qty                      | [1,5]
            $.items[-1].id              | "b"
            $.items[0:1]                | [{"id":"a","qty":1}]
            $.items[?(@.qty > 9)]       | []
            items[1].id                 | "b"
            $.missing                   | null
            $.missing.child             | null
            $.items[9].id               | null
            $.missing[*].id             | null
            $.items[0                   | null
            $.items[abc]                | null
            $.none.first()              | null
            $.none.last()               | null
            $.items.length(1)           | null
            """)
    void inputJson_evaluatesJsonPath(String path, String expected) {
        String body = """
                {"user-id":"u1","address":{"zip code":1000},"none":[],
                "items":[{"id":"a","qty":1},{"id":"b","qty":5}]}""";
        String result = engine.evaluate("$input.json(\"" + path + "\")", ctx(body)).body();
        assertEquals(expected, result);
    }

    @Test
    void inputJson_arrayBody() {
        String result = engine.evaluate("$input.json('$[1].id') $input.json('$[*].id')",
                ctx("[{\"id\":\"a\"},{\"id\":\"b\"}]")).body();
        assertEquals("\"b\" [\"a\",\"b\"]", result);
    }

    @Test
    void inputJson_bodyThatIsNotJson() {
        String result = engine.evaluate("$input.json('$.name')", ctx("plain text")).body();
        assertEquals("plain text", result);
    }

    @Test
    void inputPath_evaluatesJsonPath() {
        String body = """
                {"user-id":"u1","items":[{"id":"a","qty":1},{"id":"b","qty":5}]}""";
        String template = "$input.path(\"$['user-id']\") $input.path('$.items[*].id').size()"
                + "#foreach($item in $input.path('$.items[?(@.qty > 1)]')) $item.id#end";
        String result = engine.evaluate(template, ctx(body)).body();
        assertEquals("u1 2 b", result);
    }

    @Test
    void nullBody() {
        String result = engine.evaluate("$input.body()", ctx(null)).body();
        assertEquals("", result);
    }

    // ──────────── Velocity directives: #foreach ────────────

    @Test
    void foreach_iterateArray() {
        String body = "{\"names\":[\"Alice\",\"Bob\",\"Carol\"]}";
        String template = "#set($names = $input.path('$.names'))\n"
                + "[#foreach($name in $names)\"$name\"#if($foreach.hasNext),#end#end]";
        String result = engine.evaluate(template, ctx(body)).body().trim();
        assertEquals("[\"Alice\",\"Bob\",\"Carol\"]", result);
    }

    @Test
    void foreach_buildJsonArray() {
        // Common APIGW pattern: transform a list of items
        String body = "{\"items\":[{\"id\":\"1\",\"val\":\"a\"},{\"id\":\"2\",\"val\":\"b\"}]}";
        String template = "#set($items = $input.path('$.items'))\n"
                + "{\"results\": [#foreach($item in $items)"
                + "{\"key\": \"$item.id\"}#if($foreach.hasNext),#end"
                + "#end]}";
        String result = engine.evaluate(template, ctx(body)).body().trim();
        assertDoesNotThrow(() -> JacksonConfig.jsonMapper().readTree(result));
        JsonNode node = assertDoesNotThrow(() -> JacksonConfig.jsonMapper().readTree(result));
        assertEquals(2, node.path("results").size());
        assertEquals("1", node.path("results").get(0).path("key").asString());
    }

    // ──────────── Velocity directives: #if / #else ────────────

    @Test
    void if_conditionalOutput() {
        String body = "{\"type\":\"premium\"}";
        String template = "#set($type = $input.path('$.type'))\n"
                + "#if($type == 'premium')PREMIUM#else STANDARD#end";
        String result = engine.evaluate(template, ctx(body)).body().trim();
        assertEquals("PREMIUM", result);
    }

    @Test
    void if_elseBranch() {
        String body = "{\"type\":\"basic\"}";
        String template = "#set($type = $input.path('$.type'))\n"
                + "#if($type == 'premium')PREMIUM#else STANDARD#end";
        String result = engine.evaluate(template, ctx(body)).body().trim();
        assertEquals("STANDARD", result);
    }

    @Test
    void if_nullCheck() {
        // Common pattern: check if a field exists
        String body = "{\"name\":\"test\"}";
        String template = "#set($desc = $input.path('$.description'))\n"
                + "#if($desc && $desc != '')HAS_DESC#else NO_DESC#end";
        String result = engine.evaluate(template, ctx(body)).body().trim();
        assertEquals("NO_DESC", result);
    }

    // ──────────── Complex real-world template patterns ────────────

    @Test
    void realWorld_sqsSendMessage() {
        // Common pattern: APIGW → SQS SendMessage with body as message
        String body = "{\"orderId\":\"123\",\"amount\":99.95}";
        String template = """
                {"QueueUrl": "http://localhost:4566/000000000000/my-queue", "MessageBody": "$util.escapeJavaScript($input.json('$'))"}""";
        String result = engine.evaluate(template, ctx(body)).body();
        assertDoesNotThrow(() -> JacksonConfig.jsonMapper().readTree(result));
        JsonNode node = assertDoesNotThrow(() -> JacksonConfig.jsonMapper().readTree(result));
        assertEquals("http://localhost:4566/000000000000/my-queue", node.path("QueueUrl").asString());
        // MessageBody should be the escaped JSON string
        assertTrue(node.path("MessageBody").asString().contains("orderId"));
    }

    @Test
    void realWorld_dynamoDbQueryWithParams() {
        // Pattern: use query string params in a DynamoDB query
        VtlTemplateEngine.VtlContext queryCtx = new VtlTemplateEngine.VtlContext(
                "{}", Map.of(), Map.of("userId", "user-42", "status", "active"),
                Map.of(), "prod", "GET", "/items",
                "req-456", "000000000000", Map.of("tableName", "orders"), Map.of());
        String template = """
                {"TableName": "$stageVariables.tableName", "KeyConditionExpression": "pk = :pk", "ExpressionAttributeValues": {":pk": {"S": "$input.params().querystring.userId"}}}""";
        String result = engine.evaluate(template, queryCtx).body();
        JsonNode node = assertDoesNotThrow(() -> JacksonConfig.jsonMapper().readTree(result));
        assertEquals("orders", node.path("TableName").asString());
        assertEquals("user-42", node.path("ExpressionAttributeValues").path(":pk").path("S").asString());
    }

    // ──────────── Multi-value params and headers ────────────

    @Test
    void inputParams_headerAccess() {
        String result = engine.evaluate("$input.params().header.Authorization", ctx("{}")).body();
        assertEquals("Bearer xyz", result);
    }

    @Test
    void inputParams_pathAccess() {
        String result = engine.evaluate("$input.params().path.proxy", ctx("{}")).body();
        assertEquals("users/123", result);
    }

    @Test
    void inputParams_allTypes() {
        // Access all three param types in one template
        String template = "$input.params().querystring.limit|$input.params().path.proxy|$input.params().header.get('Content-Type')";
        String result = engine.evaluate(template, ctx("{}")).body();
        assertEquals("10|users/123|application/json", result);
    }

    @Test
    void inputParams_headerKeySet() {
        String template = "#foreach($header in $input.params().header.keySet())"
                + "$header=$input.params().header.get($header)#if($foreach.hasNext),#end#end";
        String result = engine.evaluate(template, ctx("{}")).body();

        assertEquals(Set.of("Content-Type=application/json", "Authorization=Bearer xyz"),
                Set.of(result.split(",")));
    }

    // ──────────── $util.parseJson in templates ────────────

    // ──────────── $input.params('name') shorthand ────────────

    @Test
    void inputParams_shorthand_querystring() {
        String result = engine.evaluate("$input.params('limit')", ctx("{}")).body();
        assertEquals("10", result);
    }

    @Test
    void inputParams_shorthand_path() {
        String result = engine.evaluate("$input.params('proxy')", ctx("{}")).body();
        assertEquals("users/123", result);
    }

    @Test
    void inputParams_shorthand_header() {
        String result = engine.evaluate("$input.params('Authorization')", ctx("{}")).body();
        assertEquals("Bearer xyz", result);
    }

    @Test
    void inputParams_shorthand_notFound() {
        String result = engine.evaluate("$input.params('nonexistent')", ctx("{}")).body();
        assertEquals("", result);
    }

    @Test
    void inputParams_shorthand_pathPrecedence() {
        // AWS searches path, query string, and headers in that order.
        VtlTemplateEngine.VtlContext overlapCtx = new VtlTemplateEngine.VtlContext(
                "{}", Map.of("shared", "header-val"),
                Map.of("shared", "query-val"),
                Map.of("shared", "path-val"),
                "prod", "GET", "/", "req-1", "000000000000", Map.of(), Map.of());
        String result = engine.evaluate("$input.params('shared')", overlapCtx).body();
        assertEquals("path-val", result);
    }

    @Test
    void inputParams_shorthand_preservesAnEmptyPathValue() {
        VtlTemplateEngine.VtlContext context = new VtlTemplateEngine.VtlContext(
                "{}", Map.of("id", "header-id"), Map.of("id", "query-id"), Map.of("id", ""),
                "prod", "GET", "/items/{id}", "req-123", "000000000000", Map.of(), Map.of());

        assertEquals("", engine.evaluate("$input.params('id')", context).body());
    }

    @Test
    void inputParams_shorthand_fallsBackToQueryThenHeaderThenEmpty() {
        VtlTemplateEngine.VtlContext context = new VtlTemplateEngine.VtlContext(
                "{}", Map.of("id", "header-id", "empty", "header-empty", "headerOnly", "header-value"),
                Map.of("id", "query-id", "empty", ""), null,
                "prod", "GET", "/items", "req-123", "000000000000", Map.of(), Map.of());

        assertEquals("query-id||header-value|", engine.evaluate(
                "$input.params('id')|$input.params('empty')|$input.params('headerOnly')|$input.params('missing')",
                context).body());
    }

    @Test
    void utilParseJson_navigateResult() {
        String template = "#set($parsed = $util.parseJson('{\"a\":{\"b\":\"deep\"}}'))\n$parsed.a.b";
        String result = engine.evaluate(template, ctx("{}")).body().trim();
        assertEquals("deep", result);
    }

    @Test
    void utilParseJson_withArray() {
        String template = "#set($parsed = $util.parseJson('[1,2,3]'))\n$parsed.size()";
        String result = engine.evaluate(template, ctx("{}")).body().trim();
        assertEquals("3", result);
    }

    // ──────────── $context.responseOverride ────────────

    @Test
    void responseOverride_status() {
        String template = "#set($context.responseOverride.status = 404)\nnot found";
        VtlTemplateEngine.EvaluateResult result = engine.evaluate(template, ctx("{}"));
        assertEquals(404, result.statusOverride());
        assertTrue(result.body().contains("not found"));
    }

    @Test
    void responseOverride_header() {
        String template = "#set($context.responseOverride.header[\"Content-Type\"] = \"application/problem+json\")\nerror";
        VtlTemplateEngine.EvaluateResult result = engine.evaluate(template, ctx("{}"));
        assertEquals("application/problem+json", result.headerOverrides().get("Content-Type"));
    }

    @Test
    void responseOverride_statusAndHeader() {
        String template = """
                #set($context.responseOverride.status = 500)
                #set($context.responseOverride.header["X-Error"] = "internal")
                body""";
        VtlTemplateEngine.EvaluateResult result = engine.evaluate(template, ctx("{}"));
        assertEquals(500, result.statusOverride());
        assertEquals("internal", result.headerOverrides().get("X-Error"));
    }

    @Test
    void responseOverride_notSet_returnsNulls() {
        VtlTemplateEngine.EvaluateResult result = engine.evaluate("hello", ctx("{}"));
        assertNull(result.statusOverride());
        assertTrue(result.headerOverrides().isEmpty());
    }

    // ────────── Sandbox: reflection escapes must be blocked ──────────

    @Test
    void security_getClassLoaderIsNotReachable() {
        // When SecureUberspector blocks a method call, Velocity (in non-strict mode, the default
        // here) renders the literal, unresolved reference text instead of throwing or evaluating
        // it. Getting the raw template text back verbatim (rather than an actual ClassLoader
        // instance's toString, e.g. "...ClassLoader@<hash>") proves the call was blocked. Note
        // this literal text still contains the substring "ClassLoader" (it's the method name), so
        // a plain assertFalse(result.contains("ClassLoader")) would wrongly fail here.
        String template = "$util.getClass().getClassLoader()";
        String result = engine.evaluate(template, ctx("{}")).body();
        assertEquals(template, result,
                "expected getClassLoader() to be blocked by SecureUberspector and rendered as an "
                        + "unresolved literal reference, but got: " + result);
    }

    @Test
    void security_classForNameIsNotReachable() {
        String result = engine.evaluate(
                "$util.getClass().forName('java.lang.System').getName()", ctx("{}")).body();
        assertNotEquals("java.lang.System", result,
                "expected Class.forName(...) to be blocked by SecureUberspector, but it resolved: " + result);
    }

    @Test
    void security_runtimeClassIsNotLoadableByName() {
        String result = engine.evaluate(
                "$util.getClass().forName('java.lang.Runtime').getName()", ctx("{}")).body();
        assertNotEquals("java.lang.Runtime", result,
                "expected Class.forName('java.lang.Runtime') to be blocked, but it resolved: " + result);
    }

    @Test
    void security_processBuilderClassIsNotLoadableByName() {
        String result = engine.evaluate(
                "$util.getClass().forName('java.lang.ProcessBuilder').getName()", ctx("{}")).body();
        assertNotEquals("java.lang.ProcessBuilder", result,
                "expected Class.forName('java.lang.ProcessBuilder') to be blocked, but it resolved: " + result);
    }

    @Test
    void security_getClassStillPermitsGetName() {
        // getName() on a Class receiver must remain permitted (SecureUberspector's one exception),
        // so ordinary reflection-free VTL idioms relying on it (if any) keep working.
        String result = engine.evaluate("$util.getClass().getName()", ctx("{}")).body();
        assertTrue(result.contains("UtilVariable"), "expected getName() on Class to still work, got: " + result);
    }

    // ────────── Sandbox: runaway loop and output limits ──────────

    @Test
    void security_foreachLoopCountIsBounded() {
        // 50,000 requested iterations, each writing a single character. With no cap this renders
        // 50,000 characters; the configured default (ApiGatewayServiceConfig.vtlMaxLoops = 10000)
        // must cap the loop well before that.
        String template = "#foreach($i in [1..50000])x#end";
        String result = engine.evaluate(template, ctx("{}")).body();
        assertEquals(10000, result.length(),
                "expected #foreach to be capped at the configured vtlMaxLoops, but rendered " + result.length()
                        + " characters");
    }

    @Test
    void security_outputSizeIsBounded() {
        // 21 doublings of a 2-character seed produce roughly 4 million characters, comfortably
        // over the default 1,048,576-character output cap, in only 21 loop iterations (well under
        // the 10,000-iteration loop cap), so this exercises the output limit specifically.
        String template = "#set($s = \"xy\")#foreach($i in [1..21])#set($s = \"$s$s\")#end$s";
        assertThrows(RuntimeException.class, () -> engine.evaluate(template, ctx("{}")),
                "expected output exceeding the configured vtlMaxOutputChars to throw");
    }
}
