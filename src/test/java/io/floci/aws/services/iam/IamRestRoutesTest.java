package io.floci.aws.services.iam;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamRestRoutesTest {

    private static final String ROUTES = """
            {"models": {
               "svc": {"credentialScope": "svc", "operations": {
                 "ListThings": {"method": "GET", "requestUri": "/things/"},
                 "GetThing": {"method": "GET", "requestUri": "/things/{ThingName}"},
                 "GetThingPolicy": {"method": "GET", "requestUri": "/things/policy"},
                 "GetThingVersion": {"method": "GET", "requestUri": "/things/{ThingName}:{Version}"},
                 "GetPart": {"method": "GET", "requestUri": "/things/{ThingName}/parts/{PartPath+}"},
                 "ListParts": {"method": "GET", "requestUri": "/things/{ThingName}/parts/list"},
                 "UpdateThing": {"method": "POST", "requestUri": "/things/{ThingName}"},
                 "TagThing": {"method": "POST", "requestUri": "/things/{ThingName}?tagging"},
                 "ListVersions": {"method": "GET", "requestUri": "/versions"},
                 "ListVersionsV2": {"method": "GET", "requestUri": "/versions?list-type=2"},
                 "ValidateThing": {"method": "GET", "requestUri": "/from.data/validation"},
                 "GetRoot": {"method": "GET", "requestUri": "/"}
               }}
             }}""";

    @ParameterizedTest
    @ValueSource(strings = {"controltower", "signer"})
    void sharedTagAlternativesCarryMemberLocations(String scope) {
        IamRestRoutes vendored = IamRestRoutes.vendored();
        Map<String, String> operations = Map.of("POST", "TagResource", "GET", "ListTagsForResource",
                "DELETE", "UntagResource");
        operations.forEach((method, operation) -> {
            IamRestRoutes.Match bare = vendored.match(scope, method, "/tags/", null).orElseThrow();
            assertEquals(operation, bare.operation());
            assertEquals(Map.of(), bare.labels());
            assertEquals(Map.of("resourceArn", "POST".equals(method) ? "body" : "?resourceArn"), bare.located());
            IamRestRoutes.Match path = vendored.match(scope, method, "/tags/arn%3Aresource%2Fitem", null).orElseThrow();
            assertEquals(operation, path.operation());
            assertEquals(Map.of("resourceArn", "arn:resource/item"), path.labels());
            assertEquals(Map.of(), path.located());
        });
    }

    /**
     * API Gateway v1 tags with a PUT on {@code /tags/{resource_arn}}, a label spanning the slashes of an ARN sent
     * unencoded, and the shared tags controller's bare path tags with a POST naming the ARN in its body: that
     * alternative is matched by its own method, never the operation's.
     */
    @Test
    void anAlternativeIsMatchedByItsOwnMethod() {
        IamRestRoutes vendored = IamRestRoutes.vendored();
        IamRestRoutes.Match bare = vendored.match("apigateway", "POST", "/tags", null).orElseThrow();
        assertEquals("TagResource", bare.operation());
        assertEquals(Map.of("resourceArn", "body"), bare.located());
        assertEquals(Optional.empty(), vendored.operation("apigateway", "PUT", "/tags", null));
        assertEquals(Optional.of("TagResource"),
                vendored.operation("apigateway", "PUT", "/tags/arn:aws:apigateway:us-east-1::/restapis/abc", null));
        assertEquals(Optional.of("GetTags"), vendored.operation("apigateway", "GET", "/tags", null));
        assertEquals(Optional.of("TagResource"), vendored.operation("apigateway", "POST",
                "/v2/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Fapis%2Fabc", null));

        IamRestRoutes own = routes(ROUTES.replace("\"requestUri\": \"/things/{ThingName}?tagging\"",
                "\"requestUri\": \"/things/{ThingName}?tagging\", \"alternatives\": [{\"method\": \"PUT\", "
                        + "\"requestUri\": \"/tagging\", \"located\": {\"ThingName\": \"body\"}}]"));
        assertEquals(Optional.of("TagThing"), own.operation("svc", "PUT", "/tagging", null));
        assertEquals(Optional.empty(), own.operation("svc", "POST", "/tagging", null));
    }

    /**
     * A literal of a route matches a character outside RFC 3986's unreserved set percent-encoded too, as the Jobs data
     * plane's {@code /jobs/$next} may be sent {@code /jobs/%24next}, which the router decodes to it.
     */
    @Test
    void aLiteralMatchesItsReservedCharactersPercentEncoded() {
        IamRestRoutes next = routes(ROUTES.replace("\"GetRoot\":",
                "\"StartNext\": {\"method\": \"PUT\", \"requestUri\": \"/things/{ThingName}/jobs/$next\"}, "
                        + "\"GetRoot\":"));
        for (String path : List.of("/things/web/jobs/$next", "/things/web/jobs/%24next")) {
            IamRestRoutes.Match match = next.match("svc", "PUT", path, null).orElseThrow();
            assertEquals("StartNext", match.operation());
            assertEquals(Map.of("ThingName", "web"), match.labels());
        }
        assertEquals(Optional.empty(), next.match("svc", "PUT", "/things/web/jobs/%2524next", null));
        assertEquals(Optional.empty(), next.match("svc", "PUT", "/things/web/jobs/next", null));
    }

    @Test
    void anAlternativeOfNoKnownMethodIsRejected() {
        String alternative = ROUTES.replace("\"requestUri\": \"/things/\"",
                "\"requestUri\": \"/things/\", \"alternatives\": [{\"method\": \"FETCH\", \"requestUri\": \"/other\", "
                        + "\"located\": {\"member\": \"body\"}}]");
        assertThrows(IllegalStateException.class, () -> routes(alternative));
    }

    @Test
    void malformedAlternativeMemberSourceIsRejected() {
        String alternative = ROUTES.replace("\"requestUri\": \"/things/\"",
                "\"requestUri\": \"/things/\", \"alternatives\": [{\"requestUri\": \"/other\", "
                        + "\"located\": {\"member\": \"header\"}}]");
        assertThrows(IllegalStateException.class, () -> routes(alternative));
    }

    /**
     * A route may say where it locates members, as S3 Tables' Iceberg REST endpoint names its table bucket as its
     * {@code {prefix}}: in a label of its own path, in its query, or at a position of its JSON body, as a rename names
     * its table's ({@code body.source.name}). A label its path does not hold, or a body position with no key, is
     * refused.
     */
    @Test
    void aRouteLocatesMembersInALabelOfItsOwnPathOrInItsQuery() {
        String getThing = "\"GetThing\": {\"method\": \"GET\", \"requestUri\": \"/things/{ThingName}\"";
        IamRestRoutes located = routes(ROUTES.replace(getThing,
                getThing + ", \"located\": {\"name\": \"{ThingName}\", \"owner\": \"?owner\", "
                        + "\"group\": \"body.thing.group\"}"));
        assertEquals(Map.of("name", "{ThingName}", "owner", "?owner", "group", "body.thing.group"),
                located.match("svc", "GET", "/things/web", null).orElseThrow().located());
        assertEquals(Map.of(), routes.match("svc", "GET", "/things/web", null).orElseThrow().located());

        assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace(getThing,
                getThing + ", \"located\": {\"name\": \"{Other}\"}")));
        for (String position : List.of("body.", "body..group", "bodything")) {
            assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace(getThing,
                    getThing + ", \"located\": {\"group\": \"" + position + "\"}")), position);
        }
        assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace(getThing,
                getThing + ", \"located\": \"{ThingName}\"")));
    }

    /**
     * A route may list the actions every request of it needs besides its operation's, each with the resource types it
     * acts on, as S3 Tables' Iceberg loadTable needs {@code s3tables:GetTableData} on a table; a route listing none
     * needs none. A list that is not one of actions with their types is refused.
     */
    @Test
    void aRouteListsTheActionsEveryRequestOfItNeedsBesidesItsOperations() {
        String getThing = "\"GetThing\": {\"method\": \"GET\", \"requestUri\": \"/things/{ThingName}\"";
        IamRestRoutes listed = routes(ROUTES.replace(getThing,
                getThing + ", \"companions\": [{\"action\": \"svc:GetPart\", \"types\": [\"part\"]}]"));
        assertEquals(List.of(IamAuthorizedActions.Companion.onEveryRequest("svc:GetPart", List.of("part"))),
                listed.match("svc", "GET", "/things/web", null).orElseThrow().companions());
        assertEquals(List.of(), routes.match("svc", "GET", "/things/web", null).orElseThrow().companions());

        for (String companions : List.of("[]", "\"svc:GetPart\"", "[\"svc:GetPart\"]", "[{}]",
                "[{\"action\": \"GetPart\", \"types\": [\"part\"]}]", "[{\"action\": \"svc:GetPart\"}]",
                "[{\"action\": \"svc:GetPart\", \"types\": []}]")) {
            assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace(getThing,
                    getThing + ", \"companions\": " + companions)), companions);
        }
    }

    private final IamRestRoutes routes = routes(ROUTES);

    /**
     * A model AWS documents outside botocore routes another API's requests, which carry none of the operation's
     * members: each of its routes, Glue's Iceberg REST endpoint's among the vendored ones, says so, and a botocore
     * model's does not.
     */
    @Test
    void aDocumentedModelsRoutesTakeRequestsCarryingNoMembers() {
        IamRestRoutes documented = routes(ROUTES.replace("\"svc\": {\"credentialScope\": \"svc\",",
                "\"svc\": {\"credentialScope\": \"svc\", \"documented\": {\"page\": \"https://docs.example/svc\"},"));
        assertTrue(documented.documents("svc"));
        assertTrue(documented.match("svc", "GET", "/things/web", null).orElseThrow().documented());
        assertFalse(routes.documents("svc"));
        assertFalse(routes.match("svc", "GET", "/things/web", null).orElseThrow().documented());

        IamRestRoutes vendored = IamRestRoutes.vendored();
        assertTrue(vendored.match("glue", "POST", "/iceberg/v1/catalogs/:/namespaces/db/tables/t", null)
                .orElseThrow().documented());
        assertFalse(vendored.match("lambda", "GET", "/2015-03-31/functions/fn", null).orElseThrow().documented());

        assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace("\"svc\": {\"credentialScope\": \"svc\",",
                "\"svc\": {\"credentialScope\": \"svc\", \"documented\": \"a page\",")));
    }

    /**
     * A documented model's routes may spell the value a label carries otherwise than the member it locates there holds
     * it: Glue's Iceberg REST endpoint spells a catalog ID's {@code /} as {@code :}, the {@code :} after an account it
     * leads with as it is, and a request naming no catalog ID as {@code :}, which carries no value at all.
     */
    @Test
    void aDocumentedModelsLabelIsReadAsItsMemberHoldsIt() {
        IamRestRoutes vendored = IamRestRoutes.vendored();
        String tables = "/namespaces/db/tables/t";
        assertEquals(Map.of("namespace", "db", "table", "t"),
                vendored.match("glue", "GET", "/iceberg/v1/catalogs/:" + tables, null).orElseThrow().labels());
        assertEquals("s3tablescatalog/bucket", vendored.match("glue", "GET",
                "/iceberg/v1/catalogs/s3tablescatalog:bucket" + tables, null).orElseThrow().labels().get("catalog"));
        assertEquals("123456789012:rmscatalog1/db1", vendored.match("glue", "GET",
                "/iceberg/v1/catalogs/123456789012:rmscatalog1:db1" + tables, null).orElseThrow().labels()
                .get("catalog"));
        assertEquals("111122223333", vendored.match("glue", "GET", "/iceberg/v1/catalogs/111122223333" + tables, null)
                .orElseThrow().labels().get("catalog"));
        // A model spelling none gives its labels as the path does.
        assertEquals(Map.of("ThingName", "a.b~c"), routes.match("svc", "GET", "/things/a.b~c", null).orElseThrow()
                .labels());

        String spelled = "\"svc\": {\"credentialScope\": \"svc\", "
                + "\"documented\": {\"page\": \"https://docs.example/svc\", \"spelled\": %s},";
        IamRestRoutes swapped = routes(ROUTES.replace("\"svc\": {\"credentialScope\": \"svc\",",
                spelled.formatted("{\"ThingName\": {\"absent\": \"-\", \"path\": {\".\": \"~\", \"~\": \".\"}}}")));
        assertEquals(Map.of("ThingName", "a~b.c"), swapped.match("svc", "GET", "/things/a.b~c", null).orElseThrow()
                .labels());
        assertEquals(Map.of(), swapped.match("svc", "GET", "/things/-", null).orElseThrow().labels());
        for (String invalid : List.of("[]", "{\"name\": {\"path\": {}}}",
                "{\"name\": {\"absent\": \"\", \"path\": {}}}",
                "{\"name\": {\"absent\": \":\", \"path\": {\"/\": \"::\"}}}",
                "{\"name\": {\"absent\": \":\", \"path\": {\"/\": \":\", \".\": \":\"}}}")) {
            assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace(
                    "\"svc\": {\"credentialScope\": \"svc\",", spelled.formatted(invalid))), invalid);
        }
    }

    /**
     * A documented model's block says how a request its routes take is refused, as its definition answers a 403:
     * Glue's Iceberg REST endpoint in Apache Iceberg's error, held in {@code error}. A model whose block says nothing
     * refuses in its protocol's own error.
     */
    @Test
    void aDocumentedModelsBlockGivesHowItsRequestsAreRefused() {
        IamRestRoutes refusing = routes(ROUTES.replace("\"svc\": {\"credentialScope\": \"svc\",",
                "\"svc\": {\"credentialScope\": \"svc\", \"documented\": {\"page\": \"https://docs.example/svc\", "
                        + "\"accessDenied\": {\"status\": 403, \"errorWrapperMember\": \"error\"}},"));
        assertEquals(Optional.of(new DocumentedAccessDenied(403, "error")), refusing.documentedAccessDenied("svc"));
        IamRestRoutes silent = routes(ROUTES.replace("\"svc\": {\"credentialScope\": \"svc\",",
                "\"svc\": {\"credentialScope\": \"svc\", \"documented\": {\"page\": \"https://docs.example/svc\"},"));
        assertEquals(Optional.empty(), silent.documentedAccessDenied("svc"));

        assertEquals(Optional.of(new DocumentedAccessDenied(403, "error")),
                IamRestRoutes.vendored().documentedAccessDenied("glue-iceberg-rest"));

        for (String invalid : List.of("{\"status\": 200, \"errorWrapperMember\": \"error\"}",
                "{\"status\": 403, \"errorWrapperMember\": \"\"}", "{\"status\": \"403\", \"errorWrapperMember\": \"error\"}")) {
            assertThrows(IllegalStateException.class, () -> routes(ROUTES.replace(
                    "\"svc\": {\"credentialScope\": \"svc\",", "\"svc\": {\"credentialScope\": \"svc\", \"documented\": "
                            + "{\"page\": \"https://docs.example/svc\", \"accessDenied\": " + invalid + "},")));
        }
    }

    @Test
    void routeDataIsBundledWithTheApplicationRatherThanOnlyWithTests() throws Exception {
        URL application = IamActionRegistry.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader resources = new URLClassLoader(new URL[]{application}, null);
                InputStream data = resources.getResourceAsStream("aws/rest-routes.json")) {
            assertNotNull(data, "Runtime IAM authorization needs the generated routes in the application artifact");
        }
    }

    @Test
    void denialStatusComesFromTheModelAndFallsBackWhenMissing() {
        IamRestRoutes modelled = routes(ROUTES.replace("\"credentialScope\": \"svc\"", "\"credentialScope\": \"svc\", \"accessDeniedStatus\": 402"));
        assertEquals(402, modelled.accessDeniedStatus("svc", 403));
        assertEquals(403, modelled.accessDeniedStatus("other", 403));
        assertEquals(400, modelled.accessDeniedStatus("unknown", 400));
        assertEquals(403, modelled.accessDeniedStatus(null, 403));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"401\"", "401.5", "399", "600", "null", "{}"})
    void invalidModelledDenialStatusesAreRejected(String status) {
        String document = ROUTES.replace("\"credentialScope\": \"svc\"", "\"credentialScope\": \"svc\", \"accessDeniedStatus\": " + status);
        assertThrows(IllegalStateException.class, () -> routes(document));
    }

    @Test
    void modelsSharingAScopeEachRefuseWithTheirOwnDenialStatus() {
        IamRestRoutes modelled = routes("""
                {"models": {
                   "svc": {"credentialScope": "svc", "accessDeniedStatus": 401,
                           "operations": {"GetOne": {"method": "GET", "requestUri": "/one"}}},
                   "svc-storage": {"credentialScope": "svc", "accessDeniedStatus": 403,
                           "operations": {"GetTwo": {"method": "GET", "requestUri": "/two"}}},
                   "svc-media": {"credentialScope": "svc",
                           "operations": {"GetThree": {"method": "GET", "requestUri": "/three"}}}
                 }}""");
        assertEquals(401, deniedStatus(modelled, "/one"));
        assertEquals(403, deniedStatus(modelled, "/two"));
        // A model declaring none, and a request no route takes, are refused as the model named as the scope refuses.
        assertEquals(401, deniedStatus(modelled, "/three"));
        assertEquals(401, modelled.accessDeniedStatus("svc", 400));
    }

    private static int deniedStatus(IamRestRoutes routes, String path) {
        return routes.accessDeniedStatus("svc", routes.match("svc", "GET", path, null).orElseThrow(), 400);
    }

    @Test
    void aRouteOfAnOlderApiVersionIsMatchedWithThatVersion() {
        IamRestRoutes versioned = routes("""
                {"models": {
                   "svc": {"credentialScope": "svc", "apiVersion": "2015-03-31",
                           "olderVersions": {"2014-11-11": {"operations": {
                               "AddSource": {"method": "POST", "requestUri": "/2014-11-13/sources/"},
                               "GetThing": {"method": "GET", "requestUri": "/2014-11-13/things/{Name}"}}}},
                           "operations": {"GetThing": {"method": "GET", "requestUri": "/2015-03-31/things/{Name}"}}}
                 }}""");
        IamRestRoutes.Match older = versioned.match("svc", "GET", "/2014-11-13/things/web", null).orElseThrow();
        assertEquals("GetThing", older.operation());
        assertEquals("svc", older.model());
        assertEquals("2014-11-11", older.apiVersion());
        assertEquals("svc@2014-11-11", older.modelKey());
        assertEquals(Map.of("Name", "web"), older.labels());
        IamRestRoutes.Match latest = versioned.match("svc", "GET", "/2015-03-31/things/web", null).orElseThrow();
        assertEquals("GetThing", latest.operation());
        assertEquals("2015-03-31", latest.apiVersion());
        assertEquals("svc", latest.modelKey());
        assertEquals(Optional.of("AddSource"), versioned.operation("svc", "POST", "/2014-11-13/sources", null));
    }

    /**
     * The vendored routes of an older API version an SDK built on it still sends: Lambda's 2014-11-11 function routes
     * under {@code /2014-11-13/} and CloudFront's 2014-05-31 ones, each matched with its version. Lambda's latest
     * still serves InvokeAsync on the 2014-11-11 route, so a request on it is the latest's.
     */
    @Test
    void theVendoredRoutesOfOlderApiVersionsAreMatchedWithTheirVersion() {
        IamRestRoutes vendored = IamRestRoutes.vendored();
        IamRestRoutes.Match function = vendored.match("lambda", "GET", "/2014-11-13/functions/web", null).orElseThrow();
        assertEquals("GetFunction", function.operation());
        assertEquals("2014-11-11", function.apiVersion());
        assertEquals("lambda@2014-11-11", function.modelKey());
        assertEquals(Map.of("FunctionName", "web"), function.labels());
        assertEquals("2015-03-31", vendored.match("lambda", "GET", "/2015-03-31/functions/web", null).orElseThrow()
                .apiVersion());
        IamRestRoutes.Match source = vendored.match("lambda", "POST", "/2014-11-13/event-source-mappings/", null)
                .orElseThrow();
        assertEquals("AddEventSource", source.operation());
        assertEquals("lambda@2014-11-11", source.modelKey());
        IamRestRoutes.Match invoke = vendored.match("lambda", "POST", "/2014-11-13/functions/web/invoke-async/", null)
                .orElseThrow();
        assertEquals("InvokeAsync", invoke.operation());
        assertEquals("lambda", invoke.modelKey());
        IamRestRoutes.Match distribution = vendored.match("cloudfront", "GET", "/2014-05-31/distribution/E1", null)
                .orElseThrow();
        assertEquals("GetDistribution", distribution.operation());
        assertEquals("2014-05-31", distribution.apiVersion());
        assertEquals(Map.of("Id", "E1"), distribution.labels());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "{\"2014-11-11\": {}}", "{\"2014-11-11\": {\"operations\": {}}}"})
    void malformedOlderApiVersionsAreRejected(String older) {
        String document = ROUTES.replace("\"credentialScope\": \"svc\"",
                "\"credentialScope\": \"svc\", \"olderVersions\": " + older);
        assertThrows(IllegalStateException.class, () -> routes(document));
    }

    @Test
    void aLiteralSegmentOutranksALabel() {
        assertEquals(Optional.of("GetThingPolicy"), get("/things/policy"));
        assertEquals(Optional.of("GetThing"), get("/things/web"));
    }

    @Test
    void aSegmentMixingALiteralAndALabelOutranksALabel() {
        assertEquals(Optional.of("GetThingVersion"), get("/things/web:3"));
    }

    /**
     * The values the path holds are read under the names the route gives its labels, so that a
     * service which names a resource in the path reads the resource from it. A label holding an
     * ARN spans the slashes the ARN holds, so the route names it with a {@code +}.
     */
    @Test
    void theValuesThePathHoldsAreReadUnderTheNamesItsLabelsCarry() {
        IamRestRoutes table = routes(ROUTES.replace("\"/things/{ThingName}\"", "\"/keys/{KeyIdentifier+}\"")
                .replace("\"GetThing\"", "\"GetKey\""));
        assertEquals(Map.of("KeyIdentifier", "arn:aws:service:region:account:key/abc"),
                table.match("svc", "GET", "/keys/arn:aws:service:region:account:key/abc", null)
                        .map(IamRestRoutes.Match::labels).orElse(Map.of()));
        assertEquals(Map.of(), table.match("svc", "GET", "/things/web", null)
                .map(IamRestRoutes.Match::labels).orElse(Map.of()));
    }

    /** A greedy label takes the rest of the path, one segment or more, and ranks below a literal there. */
    @Test
    void aGreedyLabelTakesTheRestOfThePath() {
        assertEquals(Optional.of("GetPart"), get("/things/web/parts/a/b/c"));
        assertEquals(Optional.of("GetPart"), get("/things/web/parts/a"));
        assertEquals(Optional.of("ListParts"), get("/things/web/parts/list"));
        assertEquals(Optional.empty(), get("/things/web/parts"));
    }

    /** A query the route names must be on the request, with the value it gives, if any. */
    @Test
    void aQueryTheRouteNamesMustBeOnTheRequest() {
        assertEquals(Optional.of("TagThing"), routes.operation("svc", "POST", "/things/web", query("tagging", "")));
        assertEquals(Optional.of("UpdateThing"), routes.operation("svc", "POST", "/things/web", query("other", "")));
        assertEquals(Optional.of("UpdateThing"), routes.operation("svc", "POST", "/things/web", null));
        assertEquals(Optional.of("ListVersionsV2"), routes.operation("svc", "GET", "/versions",
                query("list-type", "2")));
        assertEquals(Optional.of("ListVersions"), routes.operation("svc", "GET", "/versions",
                query("list-type", "1")));
    }

    /**
     * Operations sharing a route are told apart by what botocore requires their request to carry: S3's UploadPart, on
     * {@code PUT /{Bucket}/{Key+}} with PutObject, requires {@code partNumber} and {@code uploadId}, and CopyObject the
     * {@code x-amz-copy-source} header. The route requiring more wins when the request carries it all, a header is
     * matched whatever its case and only with a value, as S3 runs a request whose {@code x-amz-copy-source} is empty
     * as the plain write, and with no headers known a route requiring one cannot be told to match.
     */
    @Test
    void operationsSharingARouteAreToldApartByWhatTheirRequestMustCarry() {
        IamRestRoutes table = routes("""
                {"models": {"objects": {"credentialScope": "obj", "operations": {
                  "PutObject": {"method": "PUT", "requestUri": "/{Bucket}/{Key+}"},
                  "CopyObject": {"method": "PUT", "requestUri": "/{Bucket}/{Key+}",
                                 "requires": {"headers": ["x-amz-copy-source"]}},
                  "UploadPart": {"method": "PUT", "requestUri": "/{Bucket}/{Key+}",
                                 "requires": {"query": ["partNumber", "uploadId"]}},
                  "UploadPartCopy": {"method": "PUT", "requestUri": "/{Bucket}/{Key+}",
                                     "requires": {"query": ["partNumber", "uploadId"], "headers": ["x-amz-copy-source"]}}
                }}}}""");
        MultivaluedMap<String, String> part = query("partNumber", "1");
        part.add("uploadId", "u");
        MultivaluedMap<String, String> copy = new MultivaluedHashMap<>();
        copy.add("X-Amz-Copy-Source", "b/k");
        MultivaluedMap<String, String> none = new MultivaluedHashMap<>();
        assertEquals(Optional.of("PutObject"), operation(table, null, none));
        assertEquals(Optional.of("CopyObject"), operation(table, null, copy));
        assertEquals(Optional.of("UploadPart"), operation(table, part, none));
        assertEquals(Optional.of("UploadPartCopy"), operation(table, part, copy));
        // One of the two query parameters is not enough, and without headers a copy is read as the plain write.
        assertEquals(Optional.of("PutObject"), operation(table, query("partNumber", "1"), none));
        assertEquals(Optional.of("PutObject"), table.operation("obj", "PUT", "/b/k", null));
        MultivaluedMap<String, String> empty = new MultivaluedHashMap<>();
        empty.add("x-amz-copy-source", "");
        assertEquals(Optional.of("PutObject"), operation(table, null, empty));
        assertEquals(Optional.of("UploadPart"), operation(table, part, empty));
        assertEquals(Optional.of("objects"), table.match("obj", "PUT", "/b/k", null, false, copy)
                .map(IamRestRoutes.Match::model));
    }

    /** A deprecated operation yields to the current one of the same route and conditions. */
    @Test
    void aDeprecatedOperationYieldsToTheCurrentOneOfItsRoute() {
        IamRestRoutes table = routes("""
                {"models": {"objects": {"credentialScope": "obj", "operations": {
                  "GetBucketLifecycle": {"method": "GET", "requestUri": "/{Bucket}?lifecycle", "deprecated": true},
                  "GetBucketLifecycleConfiguration": {"method": "GET", "requestUri": "/{Bucket}?lifecycle"}
                }}}}""");
        assertEquals(Optional.of("GetBucketLifecycleConfiguration"),
                table.operation("obj", "GET", "/b", query("lifecycle", "")));
    }

    private static Optional<String> operation(IamRestRoutes table, MultivaluedMap<String, String> query,
                                              MultivaluedMap<String, String> headers) {
        return table.match("obj", "PUT", "/b/k", query, false, headers).map(IamRestRoutes.Match::operation);
    }

    /** A trailing slash is dropped, as the router drops it, and an encoded slash stays inside its label. */
    @Test
    void aPathIsReadAsTheRouterMatchedIt() {
        assertEquals(Optional.of("ListThings"), get("/things"));
        assertEquals(Optional.of("ListThings"), get("/things/"));
        assertEquals(Optional.of("GetThing"), get("/things/web%2Fpart"));
        assertEquals(Optional.of("GetRoot"), get("/"));
    }

    /**
     * A path a route filter moved under an internal prefix, given without it, was matched decoded, so a label's value
     * may hold the slashes its encoding hid: when the path matches no route with each label taking one segment, its
     * labels take the segments their values span. A route that matches with one segment a label still wins, and an
     * ordinary path's labels never span.
     */
    @Test
    void aPathMovedUnderAPrefixMayHoldTheSlashesItsLabelsWereDecodedTo() {
        assertEquals(Optional.of("GetThing"), routes.operation("svc", "GET", "/things/web/part", null, true));
        assertEquals(Optional.empty(), routes.operation("svc", "GET", "/things/web/part", null, false));
        assertEquals(Map.of("ThingName", "a/b", "PartPath", "c"),
                routes.match("svc", "GET", "/things/a/b/parts/c", null, true)
                        .map(IamRestRoutes.Match::labels).orElse(Map.of()));
        assertEquals(Optional.of("ListParts"), routes.operation("svc", "GET", "/things/web/parts/list", null, true));
    }

    /**
     * A literal segment matches itself alone, a dot in it no other character, and may end in a matrix parameter,
     * which RESTEasy keeps in the path it matched.
     */
    @Test
    void aLiteralSegmentKeepsItsMatrixParameters() {
        assertEquals(Optional.of("ValidateThing"), get("/from.data/validation"));
        assertEquals(Optional.of("ValidateThing"), get("/from.data;ignored=yes/validation;ignored=yes"));
        assertEquals(Optional.empty(), get("/fromXdata/validation"));
        assertEquals(Optional.empty(), get("/from.data%3Bignored/validation"));
    }

    @Test
    void aRequestOfAnotherMethodOrScopeMatchesNothing() {
        assertEquals(Optional.empty(), routes.operation("svc", "DELETE", "/things/web", null));
        assertEquals(Optional.empty(), routes.operation("other", "GET", "/things/web", null));
        assertEquals(Optional.empty(), get("/nothing"));
    }

    /**
     * The vendored routes load, a model routed under the scope it signs with: S3 and S3 Control under the s3 scope, a
     * route several operations share told apart by what each requires.
     */
    @Test
    void theVendoredRoutesAreRead() {
        assertEquals(Optional.of("GetFunction"),
                IamRestRoutes.vendored().operation("lambda", "GET", "/2015-03-31/functions/fn", null));
        assertEquals(Optional.of("ListNetworkConnectors"),
                IamRestRoutes.vendored().operation("lambda", "GET", "/2026-04-04/network-connectors", null));
        assertEquals(Optional.of("DescribeDomain"),
                IamRestRoutes.vendored().operation("es", "GET", "/2021-01-01/opensearch/domain/logs", null));
        assertEquals(Optional.of("DescribeElasticsearchDomain"),
                IamRestRoutes.vendored().operation("es", "GET", "/2015-01-01/es/domain/logs", null));
        assertEquals(Optional.of("ListObjects"), IamRestRoutes.vendored().operation("s3", "GET", "/bucket", null));
        MultivaluedMap<String, String> upload = new MultivaluedHashMap<>();
        upload.add("uploadId", "u");
        assertEquals(Optional.of("ListParts"), IamRestRoutes.vendored().operation("s3", "GET", "/bucket/key", upload));
        assertEquals(Optional.of("GetPublicAccessBlock"), IamRestRoutes.vendored()
                .match("s3", "GET", "/v20180820/configuration/publicAccessBlock", null)
                .filter(match -> "s3control".equals(match.model())).map(IamRestRoutes.Match::operation));
    }

    /**
     * The Bedrock user guide lists the Responses API's routes under {@code /openai/v1} on the bedrock-runtime endpoint
     * and says "Retrieving, canceling, and deleting a stored response authorize bedrock:GetInvoke,
     * bedrock:CancelInvoke, and bedrock:DeleteInvoke respectively": each stored-response route is that operation, under
     * the bedrock scope its endpoint signs with, as a documented route. Creating a response is authorized as no
     * operation of its own, and matches none.
     */
    @Test
    void theResponsesApisStoredResponseRoutesAreTheActionsTheGuideAuthorizesThemAs() {
        IamRestRoutes vendored = IamRestRoutes.vendored();
        assertEquals(Optional.of("GetInvoke"), vendored.operation("bedrock", "GET", "/openai/v1/responses/resp_1", null));
        assertEquals(Optional.of("CancelInvoke"),
                vendored.operation("bedrock", "POST", "/openai/v1/responses/resp_1/cancel", null));
        assertEquals(Optional.of("DeleteInvoke"),
                vendored.operation("bedrock", "DELETE", "/openai/v1/responses/resp_1", null));
        assertTrue(vendored.match("bedrock", "GET", "/openai/v1/responses/resp_1", null).orElseThrow().documented());
        assertEquals(Optional.empty(), vendored.operation("bedrock", "POST", "/openai/v1/responses", null));
    }

    /**
     * The Claude Managed Agents API reference gives its routes under {@code /anthropic/v1} on the bedrock endpoint and
     * authorizes each "as its own IAM action, named bedrock:VerbAnthropicNoun": each route is the action the Service
     * Authorization Reference describes as what it does, under the bedrock scope, as a documented route locating its
     * labels and the {@code anthropic-workspace-id} header naming the request's project. A tag route is the shared
     * tagging action the security page's table gives it, whatever type it is on, each locating its {@code {id}} under
     * a member of its own route.
     */
    @Test
    void theManagedAgentsRoutesAreTheActionsTheReferenceDescribes() {
        IamRestRoutes vendored = IamRestRoutes.vendored();
        assertEquals(Optional.of("GetAnthropicAgent"),
                vendored.operation("bedrock", "GET", "/anthropic/v1/agents/agent_1", null));
        assertEquals(Optional.of("CreateAnthropicAgent"),
                vendored.operation("bedrock", "POST", "/anthropic/v1/agents", null));
        assertEquals(Optional.of("ListAnthropicAgents"),
                vendored.operation("bedrock", "GET", "/anthropic/v1/agents", null));
        assertEquals(Optional.of("GetAnthropicSessionEvents"),
                vendored.operation("bedrock", "GET", "/anthropic/v1/sessions/sesn_1/events", null));
        assertEquals(Optional.of("GetAnthropicSessionEventsWithResponseStream"),
                vendored.operation("bedrock", "GET", "/anthropic/v1/sessions/sesn_1/events/stream", null));
        assertEquals(Optional.of("GetAnthropicSessionThreadEventsWithResponseStream"), vendored.operation("bedrock",
                "GET", "/anthropic/v1/sessions/sesn_1/threads/thrd_1/stream", null));
        assertEquals(Optional.of("CreateAnthropicSessionAttachment"),
                vendored.operation("bedrock", "POST", "/anthropic/v1/sessions/sesn_1/bedrock/attachment", null));
        assertEquals(Optional.of("RedactAnthropicMemoryVersion"), vendored.operation("bedrock", "POST",
                "/anthropic/v1/memory_stores/memstore_1/memory_versions/memver_1/redact", null));
        assertEquals(Optional.of("PutAnthropicEncryptionConfiguration"),
                vendored.operation("bedrock", "PUT", "/anthropic/v1/bedrock/encryption_configuration", null));
        IamRestRoutes.Match agent = vendored.match("bedrock", "GET", "/anthropic/v1/agents/agent_1", null)
                .orElseThrow();
        assertTrue(agent.documented());
        assertEquals(Map.of("anthropic_workspace_id", "^anthropic-workspace-id", "id", "{id}"), agent.located());
        assertEquals(Optional.of("TagResource"),
                vendored.operation("bedrock", "POST", "/anthropic/v1/agents/agent_1/tags", null));
        assertEquals(Optional.of("UntagResource"),
                vendored.operation("bedrock", "POST", "/anthropic/v1/memory_stores/memstore_1/untag", null));
        assertEquals(Optional.of("ListTagsForResource"),
                vendored.operation("bedrock", "GET", "/anthropic/v1/sessions/sesn_1/tags", null));
        IamRestRoutes.Match agentTags = vendored.match("bedrock", "POST", "/anthropic/v1/agents/agent_1/tags", null)
                .orElseThrow();
        assertTrue(agentTags.documented());
        assertEquals(Map.of("anthropic_workspace_id", "^anthropic-workspace-id", "agents_id", "{id}"),
                agentTags.located());
        IamRestRoutes.Match sessionTags = vendored.match("bedrock", "POST", "/anthropic/v1/sessions/sesn_1/tags", null)
                .orElseThrow();
        assertEquals(Map.of("anthropic_workspace_id", "^anthropic-workspace-id", "sessions_id", "{id}"),
                sessionTags.located());
        assertEquals(Map.of("id", "sesn_1"), sessionTags.labels());
    }

    /**
     * A request two operations' routes take alike, none outranking the other, is ambiguous: one naming two of S3's
     * sub-resources. One a route requiring more takes over one requiring less is not.
     */
    @Test
    void aRequestTwoOperationsRoutesTakeAlikeIsAmbiguous() {
        MultivaluedMap<String, String> both = new MultivaluedHashMap<>();
        both.add("cors", "");
        both.add("policy", "");
        assertTrue(IamRestRoutes.vendored().ambiguous("s3", "PUT", "/bucket", both, false, null));
        MultivaluedMap<String, String> one = new MultivaluedHashMap<>();
        one.add("cors", "");
        assertFalse(IamRestRoutes.vendored().ambiguous("s3", "PUT", "/bucket", one, false, null));
        MultivaluedMap<String, String> part = new MultivaluedHashMap<>();
        part.add("partNumber", "1");
        part.add("uploadId", "u");
        assertFalse(IamRestRoutes.vendored().ambiguous("s3", "PUT", "/bucket/key", part, false, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{\"models\":[]}", "{\"models\":{}}"})
    void missingRouteDataFailsRatherThanProvidingAnEmptyAuthorizationTable(String document) {
        assertThrows(IllegalStateException.class, () -> routes(document));
    }

    @Test
    void aMalformedFileFailsToLoad() {
        for (String bad : List.of("{\"models\": {\"svc\": {\"credentialScope\": \"svc\", \"operations\": {}}}}",
                "{\"models\": {\"svc\": {\"operations\": {}}}}",
                "{\"models\": {\"svc\": {\"credentialScope\": \"svc\"}}}",
                "{\"models\": {\"svc\": {\"credentialScope\": \"svc\", \"operations\": "
                        + "{\"Op\": {\"requestUri\": \"/op\"}}}}}",
                "{\"models\": {\"svc\": {\"credentialScope\": \"svc\", \"operations\": "
                        + "{\"Op\": {\"method\": \"INVALID\", \"requestUri\": \"/op\"}}}}}",
                "{\"models\": {\"svc\": {\"credentialScope\": \"svc\", \"operations\": "
                        + "{\"Op\": {\"method\": \"GET\", \"requestUri\": \"op\"}}}}}")) {
            assertThrows(IllegalStateException.class, () -> routes(bad), bad);
        }
    }

    private Optional<String> get(String path) {
        return routes.operation("svc", "GET", path, null);
    }

    private static MultivaluedMap<String, String> query(String name, String value) {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add(name, value);
        return query;
    }

    private static IamRestRoutes routes(String json) {
        try {
            return IamRestRoutes.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
