package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class ApiGatewayRoutingRuleIntegrationTest {
    private static final String DOMAIN = "rules.example.internal";
    private static final String RULES = "/v2/domainnames/" + DOMAIN + "/routingrules";
    private static final String ASSOCIATIONS = "/domainnameaccessassociations";

    @Test
    void privateApiDisablesOnlyItsDefaultEndpoint() {
        String api = given().contentType(ContentType.JSON)
                .body("""
                        {"name":"disabled","disableExecuteApiEndpoint":true,"endpointConfiguration":{"types":["PRIVATE"]}}
                        """)
                .post("/restapis").then().statusCode(201).extract().path("id");
        try {
            given().get("/restapis/" + api).then().body("disableExecuteApiEndpoint", equalTo(true));
            given().get("/execute-api/" + api + "/prod/items").then().statusCode(403);
            given().contentType(ContentType.JSON)
                    .body("""
                            {"patchOperations":[{"op":"replace","path":"/disableExecuteApiEndpoint","value":"false"}]}
                            """)
                    .patch("/restapis/" + api).then().statusCode(200).body("disableExecuteApiEndpoint", equalTo(false));
        } finally {
            given().delete("/restapis/" + api);
        }
    }

    @Test
    void privateRulesRouteInPriorityOrderAndStripOnlyTheSelectedPath() {
        ExtractableResponse<Response> domain = given().contentType(ContentType.JSON)
                .body("""
                        {"domainName":"%s","certificateArn":"arn:aws:acm:us-east-1:000000000000:certificate/abc",
                         "endpointConfiguration":{"types":["PRIVATE"]},"routingMode":"ROUTING_RULE_ONLY"}
                        """.formatted(DOMAIN))
                .post("/domainnames").then().statusCode(201).extract();
        String id = domain.path("domainNameId");
        String arn = domain.path("domainNameArn");
        try {
            Map<String, String> association = Map.of("domainNameArn", arn, "accessAssociationSourceType", "VPCE",
                    "accessAssociationSource", "vpce-123");
            String link = given().contentType(ContentType.JSON).body(association).post(ASSOCIATIONS)
                    .then().statusCode(201).extract().path("domainNameAccessAssociationArn");
            given().get(ASSOCIATIONS).then().body("item.find { it.domainNameArn == '" + arn + "' }.accessAssociationSource",
                    equalTo("vpce-123"));
            String first = deploy("first");
            String second = deploy("second");
            try {
                String fallback = rule(second, 200, false);
                String preferred = rule(first, 100, true);
                String ruleId = given().queryParam("domainNameId", id).contentType(ContentType.JSON).body(fallback)
                        .post(RULES).then().statusCode(201).body("routingRuleArn", notNullValue()).extract().path("routingRuleId");
                String winner = given().queryParam("domainNameId", id).contentType(ContentType.JSON).body(preferred)
                        .post(RULES).then().statusCode(201).extract().path("routingRuleId");
                given().queryParam("domainNameId", id).get(RULES).then().body("routingRules.priority", equalTo(List.of(100, 200)));
                String token = given().queryParam("domainNameId", id).queryParam("maxResults", 1)
                        .get(RULES).then().statusCode(200).body("routingRules.routingRuleId", equalTo(List.of(winner)))
                        .extract().path("nextToken");
                given().queryParam("domainNameId", id).queryParam("nextToken", token).get(RULES)
                        .then().statusCode(200).body("routingRules.routingRuleId", equalTo(List.of(ruleId)));
                given().queryParam("domainNameId", id).contentType(ContentType.JSON).body(preferred)
                        .put(RULES + "/" + ruleId).then().statusCode(409);
                given().queryParam("domainNameId", id).get(RULES + "/" + ruleId)
                        .then().statusCode(200).body("priority", equalTo(200));
                given().header("Host", DOMAIN).header("X-Version", "beta-2").get("/shop/items")
                        .then().statusCode(200).body("target", equalTo("first"));
                given().header("Host", DOMAIN).get("/shop/items").then().statusCode(200).body("target", equalTo("second"));
                given().header("Host", DOMAIN).get("/shopping/items").then().statusCode(403);
                given().queryParam("domainNameId", id).contentType(ContentType.JSON).body(rule(second, 50, false))
                        .put(RULES + "/" + ruleId).then().statusCode(200).body("routingRuleId", equalTo(ruleId));
                given().header("Host", DOMAIN).header("X-Version", "beta-2").get("/shop/items")
                        .then().statusCode(200).body("target", equalTo("second"));
                given().queryParam("domainNameId", "wrong").delete(RULES + "/" + winner).then().statusCode(404);
                given().queryParam("domainNameId", id).delete(RULES + "/" + winner).then().statusCode(204);
                given().queryParam("domainNameId", id).delete(RULES + "/" + ruleId).then().statusCode(204);
                given().delete(ASSOCIATIONS + "/{arn}", link).then().statusCode(202);
            } finally {
                given().delete("/restapis/" + first);
                given().delete("/restapis/" + second);
            }
        } finally {
            given().queryParam("domainNameId", id).delete("/domainnames/" + DOMAIN);
        }
    }

    private static String rule(String api, int priority, boolean beta) {
        String header = beta ? """
                ,{"matchHeaders":{"anyOf":[{"header":"x-version","valueGlob":"beta-*"}]}}
                """ : "";
        return """
                {"priority":%d,"conditions":[{"matchBasePaths":{"anyOf":["shop"]}}%s],
                 "actions":[{"invokeApi":{"apiId":"%s","stage":"prod","stripBasePath":true}}]}
                """.formatted(priority, header, api);
    }

    @Test
    void regionalDomainSupportsCatchAllRulesAndFallsBackToMappingsInMixedMode() {
        String host = "mixed.example.com";
        String domain = "/v2/domainnames/" + host;
        String rules = domain + "/routingrules";
        String api = deploy("public", "REGIONAL");
        try {
            given().contentType(ContentType.JSON).body("""
                    {"domainName":"mixed.example.com","domainNameConfigurations":[{"endpointType":"REGIONAL"}],
                     "routingMode":"ROUTING_RULE_THEN_API_MAPPING"}
                    """).post("/v2/domainnames").then().statusCode(201)
                    .body("routingMode", equalTo("ROUTING_RULE_THEN_API_MAPPING"));
            given().contentType(ContentType.JSON).body(Map.of("basePath", "old", "restApiId", api, "stage", "prod"))
                    .post("/domainnames/" + host + "/basepathmappings").then().statusCode(201);
            String ruleId = given().contentType(ContentType.JSON).body(rule(api, 100, false))
                    .post(rules).then().statusCode(201).extract().path("routingRuleId");
            given().header("Host", host).get("/shop/items").then().statusCode(200).body("target", equalTo("public"));
            given().header("Host", host).get("/old/items").then().statusCode(200).body("target", equalTo("public"));
            given().contentType(ContentType.JSON).body(Map.of("routingMode", "ROUTING_RULE_ONLY"))
                    .patch(domain).then().statusCode(200).body("routingMode", equalTo("ROUTING_RULE_ONLY"));
            given().header("Host", host).get("/old/items").then().statusCode(403);
            given().contentType(ContentType.JSON).body("""
                    {"priority":1,"conditions":[],"actions":[{"invokeApi":{"apiId":"%s","stage":"prod"}}]}
                    """.formatted(api)).put(rules + "/" + ruleId).then().statusCode(200);
            given().header("Host", host).get("/items").then().statusCode(200).body("target", equalTo("public"));
        } finally {
            given().delete(domain);
            given().delete("/restapis/" + api);
        }
    }

    private static String deploy(String name) {
        return deploy(name, "PRIVATE");
    }

    private static String deploy(String name, String type) {
        ExtractableResponse<Response> api = given().contentType(ContentType.JSON).body("""
                {"name":"%s","disableExecuteApiEndpoint":true,"endpointConfiguration":{"types":["%s"]}}
                """.formatted(name, type)).post("/restapis").then().statusCode(201).extract();
        String id = api.path("id");
        String resources = "/restapis/" + id + "/resources/";
        String resource = given().contentType(ContentType.JSON).body(Map.of("pathPart", "items"))
                .post(resources + api.path("rootResourceId")).then().statusCode(201).extract().path("id");
        String method = resources + resource + "/methods/GET";
        given().contentType(ContentType.JSON).body(Map.of("authorizationType", "NONE")).put(method).then().statusCode(201);
        given().contentType(ContentType.JSON).body("{}").put(method + "/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("type", "MOCK", "requestTemplates",
                Map.of("application/json", "{\"statusCode\":200}"))).put(method + "/integration").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("responseTemplates",
                Map.of("application/json", "{\"target\":\"" + name + "\"}")))
                .put(method + "/integration/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON).body(Map.of("stageName", "prod"))
                .post("/restapis/" + id + "/deployments").then().statusCode(201);
        return id;
    }
}
