package io.floci.aws.services.cloudfront;

import io.floci.aws.services.cloudfront.model.CloudFrontFunction;
import io.floci.aws.services.cloudfront.model.ConnectionGroup;
import io.floci.aws.services.cloudfront.model.ContinuousDeploymentPolicy;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionTenant;
import io.floci.core.xml.XmlParser;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CloudFrontControllerTest {

    private static final String NEGATIVE_MIN_TTL = "The parameter MinTTL is not within allowed range.";
    private static final String TTL_ORDER = "MinTTL, MaxTTL and DefaultTTL should follow order MinTTL less than or"
            + " equal to DefaultTTL less than or equal to MaxTTL";

    @ParameterizedTest
    @ValueSource(strings = {"", "<Key/>"})
    void malformedTagsAreRejectedBeforeKeyValueStoreCreationOrTagMutation(String key) {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        String tags = "<Tags><Items><Tag><Key>team</Key><Value>blue</Value></Tag><Tag>"
                + key + "<Value>invalid</Value></Tag></Items></Tags>";
        try (Response create = controller.createKeyValueStore(
                "<CreateKeyValueStoreRequest><Name>invalid-tags</Name>" + tags + "</CreateKeyValueStoreRequest>");
             Response tag = controller.tagging("Tag", "arn:aws:cloudfront::000000000000:key-value-store/store", tags)) {
            for (Response response : List.of(create, tag)) {
                assertEquals(400, response.getStatus());
                assertEquals("InvalidTagging", XmlParser.extractFirst((String) response.getEntity(), "Code", null));
            }
            verifyNoInteractions(service);
        }
    }

    @Test
    void listDistributionsStopsAtTheExactEndOfASecondPage() {
        CloudFrontService service = mock(CloudFrontService.class);
        Distribution first = distribution("A");
        Distribution second = distribution("B");
        Distribution third = distribution("C");
        Distribution fourth = distribution("D");
        when(service.listDistributions(null, 3))
                .thenReturn(List.of(first, second, third));
        when(service.listDistributions("B", 3))
                .thenReturn(List.of(third, fourth));
        when(service.listDistributions(null, Integer.MAX_VALUE))
                .thenReturn(List.of(first, second, third, fourth));

        CloudFrontController controller = new CloudFrontController(service);

        try (Response firstPage = controller.listDistributions(null, 2);
             Response secondPage = controller.listDistributions("B", 2)) {
            String firstXml = (String) firstPage.getEntity();
            String secondXml = (String) secondPage.getEntity();

            assertTrue(firstXml.startsWith("<DistributionList "));
            assertEquals("true", XmlParser.extractFirst(firstXml, "IsTruncated", null));
            assertEquals("B", XmlParser.extractFirst(firstXml, "NextMarker", null));
            assertEquals("4", XmlParser.extractFirst(firstXml, "Quantity", null));

            assertTrue(secondXml.startsWith("<DistributionList "));
            assertEquals("false", XmlParser.extractFirst(secondXml, "IsTruncated", null));
            assertTrue(XmlParser.extractAll(secondXml, "NextMarker").isEmpty());
            assertEquals("4", XmlParser.extractFirst(secondXml, "Quantity", null));
            assertEquals(List.of("C", "D"), XmlParser.extractAll(secondXml, "Id"));
        }
    }

    @Test
    void listFunctionsHonorsMaxItemsAndMarker() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontFunction first = function("alpha");
        CloudFrontFunction second = function("beta");
        CloudFrontFunction third = function("gamma");
        CloudFrontFunction fourth = function("omega");
        when(service.arn(anyString())).thenAnswer(call -> "arn:aws:cloudfront::000000000000:" + call.getArgument(0));
        when(service.listFunctions(null, null, 3))
                .thenReturn(List.of(first, second, third));
        when(service.listFunctions(null, "beta", 3))
                .thenReturn(List.of(third, fourth));

        CloudFrontController controller = new CloudFrontController(service);

        try (Response firstPage = controller.listFunctions(null, null, 2);
             Response secondPage = controller.listFunctions(null, "beta", 2)) {
            String firstXml = (String) firstPage.getEntity();
            String secondXml = (String) secondPage.getEntity();

            assertEquals("beta", XmlParser.extractFirst(firstXml, "NextMarker", null));
            assertEquals(List.of("alpha", "beta"), XmlParser.extractAll(firstXml, "Name"));

            assertTrue(XmlParser.extractAll(secondXml, "NextMarker").isEmpty());
            assertEquals(List.of("gamma", "omega"), XmlParser.extractAll(secondXml, "Name"));
        }
    }

    @Test
    void getFunctionReturnsTheDecodedFunctionCode() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        byte[] code = "function handler(event) { return event.request; }"
                .getBytes(StandardCharsets.UTF_8);
        CloudFrontFunction fn = function("routing");
        fn.setFunctionCode(Base64.getEncoder().encodeToString(code));
        fn.setEtag("etag-code");
        when(service.describeFunction("routing", "DEVELOPMENT")).thenReturn(fn);

        try (Response response = controller.getFunction("routing", "DEVELOPMENT")) {
            assertEquals(200, response.getStatus());
            assertEquals("application/octet-stream", response.getHeaderString("Content-Type"));
            assertEquals("etag-code", response.getHeaderString("ETag"));
            assertArrayEquals(code, (byte[]) response.getEntity());
        }
    }

    @Test
    void getFunctionReturnsAnEmptyBodyWhenTheCodeIsMissing() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        CloudFrontFunction fn = function("routing");
        fn.setEtag("etag-empty");
        when(service.describeFunction("routing", null)).thenReturn(fn);

        try (Response response = controller.getFunction("routing", null)) {
            assertEquals(200, response.getStatus());
            assertArrayEquals(new byte[0], (byte[]) response.getEntity());
        }
    }

    @Test
    void getFunctionServesAPlainTextCodePersistedByAnOlderFlociVersion() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        String legacyCode = "function handler(event) { return event.request; }";
        CloudFrontFunction fn = function("routing");
        fn.setFunctionCode(legacyCode);
        when(service.describeFunction("routing", null)).thenReturn(fn);

        try (Response response = controller.getFunction("routing", null)) {
            assertEquals(200, response.getStatus());
            assertArrayEquals(legacyCode.getBytes(StandardCharsets.UTF_8), (byte[]) response.getEntity());
        }
    }

    @Test
    void continuousDeploymentPolicyQuantityReportsTheAccountTotal() {
        CloudFrontService service = mock(CloudFrontService.class);
        ContinuousDeploymentPolicy first = continuousDeploymentPolicy("A");
        ContinuousDeploymentPolicy second = continuousDeploymentPolicy("B");
        when(service.listContinuousDeploymentPolicies(null, 2))
                .thenReturn(List.of(first, second));
        when(service.listContinuousDeploymentPolicies(null, Integer.MAX_VALUE))
                .thenReturn(List.of(first, second));
        when(service.listContinuousDeploymentPolicies("A", 2))
                .thenReturn(List.of(second));

        CloudFrontController controller = new CloudFrontController(service);

        try (Response firstPage = controller.listContinuousDeploymentPolicies(null, 1);
             Response secondPage = controller.listContinuousDeploymentPolicies("A", 1)) {
            String firstXml = (String) firstPage.getEntity();
            String secondXml = (String) secondPage.getEntity();

            assertEquals("2", XmlParser.extractFirst(firstXml, "Quantity", null));
            assertEquals("A", XmlParser.extractFirst(firstXml, "NextMarker", null));
            assertEquals("2", XmlParser.extractFirst(secondXml, "Quantity", null));
            assertTrue(XmlParser.extractAll(secondXml, "NextMarker").isEmpty());
        }
    }

    @Test
    void distributionConfigRoundTripsLambdaAndCloudFrontFunctionAssociations() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("""
                <LambdaFunctionAssociations><Quantity>1</Quantity><Items><LambdaFunctionAssociation>
                  <LambdaFunctionARN>arn:aws:lambda:us-east-1:000000000000:function:edge-fn:1</LambdaFunctionARN>
                  <EventType>viewer-request</EventType>
                  <IncludeBody>false</IncludeBody>
                </LambdaFunctionAssociation></Items></LambdaFunctionAssociations>
                <FunctionAssociations><Quantity>1</Quantity><Items><FunctionAssociation>
                  <FunctionARN>arn:aws:cloudfront::000000000000:function/cf-fn</FunctionARN>
                  <EventType>viewer-response</EventType>
                </FunctionAssociation></Items></FunctionAssociations>
                """);

        createDistribution(service, controller, "dist-1", body);

        try (Response cfg = controller.getDistributionConfig("dist-1")) {
            String xml = (String) cfg.getEntity();

            List<Map<String, String>> lambda =
                    XmlParser.extractGroups(xml, "LambdaFunctionAssociation");
            assertEquals(1, lambda.size());
            assertEquals("arn:aws:lambda:us-east-1:000000000000:function:edge-fn:1",
                    lambda.get(0).get("LambdaFunctionARN"));
            assertEquals("viewer-request", lambda.get(0).get("EventType"));
            assertEquals("false", lambda.get(0).get("IncludeBody"));

            List<Map<String, String>> fn =
                    XmlParser.extractGroups(xml, "FunctionAssociation");
            assertEquals(1, fn.size());
            assertEquals("arn:aws:cloudfront::000000000000:function/cf-fn",
                    fn.get(0).get("FunctionARN"));
            assertEquals("viewer-response", fn.get(0).get("EventType"));
        }
    }

    @Test
    void defaultCacheBehaviorEchoesTrustedSignersSoTheAwsProviderDoesNotSegfault() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("");

        createDistribution(service, controller, "dist-ts", body);

        // The Terraform AWS provider reads DefaultCacheBehavior.TrustedSigners.Items with no nil
        // guard, so an omitted object segfaults it on read-back. AWS always echoes the disabled form.
        try (Response dist = controller.getDistribution("dist-ts")) {
            String xml = (String) dist.getEntity();
            int ts = xml.indexOf("<TrustedSigners>");
            assertTrue(ts >= 0, "DefaultCacheBehavior must echo a TrustedSigners object");
            String block = xml.substring(ts, xml.indexOf("</TrustedSigners>", ts));
            assertTrue(block.contains("<Enabled>false</Enabled>"), "TrustedSigners.Enabled=false");
            assertTrue(block.contains("<Quantity>0</Quantity>"), "TrustedSigners.Quantity=0");
        }
    }

    @Test
    void defaultCacheBehaviorEchoesCachedMethodsWithoutDuplicatingAllowedMethods() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        // AWS nests CachedMethods inside AllowedMethods. A parser that doesn't scope Method
        // elements to the right block folds the CachedMethods items into AllowedMethods too,
        // producing duplicates (["GET","HEAD","GET","HEAD","OPTIONS"]) and dropping CachedMethods.
        String body = distributionConfigBody("").replace(
                """
                <AllowedMethods><Quantity>2</Quantity><Items>
                      <Method>GET</Method><Method>HEAD</Method></Items></AllowedMethods>""",
                """
                <AllowedMethods><Quantity>3</Quantity><Items>
                      <Method>GET</Method><Method>HEAD</Method><Method>OPTIONS</Method></Items>
                      <CachedMethods><Quantity>2</Quantity><Items>
                        <Method>GET</Method><Method>HEAD</Method></Items></CachedMethods>
                    </AllowedMethods>""");

        createDistribution(service, controller, "dist-cm", body);

        try (Response dist = controller.getDistribution("dist-cm")) {
            String xml = (String) dist.getEntity();
            int start = xml.indexOf("<AllowedMethods>");
            int end = xml.indexOf("</AllowedMethods>") + "</AllowedMethods>".length();
            String block = xml.substring(start, end);

            int cachedStart = block.indexOf("<CachedMethods>");
            assertTrue(cachedStart >= 0, "AllowedMethods must echo a nested CachedMethods object");
            String outer = block.substring(0, cachedStart);
            String cached = block.substring(cachedStart);

            assertEquals(List.of("GET", "HEAD", "OPTIONS"), XmlParser.extractAll(outer, "Method"),
                    "AllowedMethods.Items must not include CachedMethods entries");
            assertEquals(List.of("GET", "HEAD"), XmlParser.extractAll(cached, "Method"));
        }
    }

    @Test
    void orderedCacheBehaviorRoundTripsLambdaFunctionAssociations() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("").replace("</DefaultCacheBehavior>", """
                </DefaultCacheBehavior>
                <CacheBehaviors><Quantity>1</Quantity><Items><CacheBehavior>
                  <PathPattern>/api/*</PathPattern>
                  <TargetOriginId>o1</TargetOriginId>
                  <ViewerProtocolPolicy>https-only</ViewerProtocolPolicy>
                  <AllowedMethods><Quantity>2</Quantity><Items>
                    <Method>GET</Method><Method>HEAD</Method></Items></AllowedMethods>
                  <LambdaFunctionAssociations><Quantity>1</Quantity><Items><LambdaFunctionAssociation>
                    <LambdaFunctionARN>arn:aws:lambda:us-east-1:000000000000:function:api-fn:7</LambdaFunctionARN>
                    <EventType>origin-request</EventType>
                    <IncludeBody>true</IncludeBody>
                  </LambdaFunctionAssociation></Items></LambdaFunctionAssociations>
                </CacheBehavior></Items></CacheBehaviors>
                """);

        createDistribution(service, controller, "dist-2", body);

        try (Response cfg = controller.getDistributionConfig("dist-2")) {
            String xml = (String) cfg.getEntity();
            List<Map<String, String>> lambda =
                    XmlParser.extractGroups(xml, "LambdaFunctionAssociation");
            assertEquals(1, lambda.size());
            assertEquals("origin-request", lambda.get(0).get("EventType"));
            assertEquals("true", lambda.get(0).get("IncludeBody"));
        }
    }

    @Test
    void orderedCacheBehaviorRoundTripsRealtimeLogConfigArn() {
        // A hand-written parser copy-pasted for CacheBehavior once silently dropped
        // RealtimeLogConfigArn, since only the DefaultCacheBehavior copy captured it.
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("").replace("</DefaultCacheBehavior>", """
                </DefaultCacheBehavior>
                <CacheBehaviors><Quantity>1</Quantity><Items><CacheBehavior>
                  <PathPattern>/api/*</PathPattern>
                  <TargetOriginId>o1</TargetOriginId>
                  <ViewerProtocolPolicy>https-only</ViewerProtocolPolicy>
                  <RealtimeLogConfigArn>arn:aws:cloudfront::000000000000:realtime-log-config/rtlc-1</RealtimeLogConfigArn>
                </CacheBehavior></Items></CacheBehaviors>
                """);

        createDistribution(service, controller, "dist-3", body);

        try (Response cfg = controller.getDistributionConfig("dist-3")) {
            String xml = (String) cfg.getEntity();
            int start = xml.indexOf("<CacheBehaviors>");
            String cacheBehaviorsBlock = xml.substring(start);
            assertEquals(
                    "arn:aws:cloudfront::000000000000:realtime-log-config/rtlc-1",
                    XmlParser.extractFirst(cacheBehaviorsBlock, "RealtimeLogConfigArn", null));
        }
    }

    @Test
    void invalidLambdaFunctionAssociationEventTypeIsRejected() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("""
                <LambdaFunctionAssociations><Quantity>1</Quantity><Items><LambdaFunctionAssociation>
                  <LambdaFunctionARN>arn:aws:lambda:us-east-1:000000000000:function:edge-fn:1</LambdaFunctionARN>
                  <EventType>not-an-event</EventType>
                </LambdaFunctionAssociation></Items></LambdaFunctionAssociations>
                """);

        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(400, created.getStatus());
            assertTrue(((String) created.getEntity()).contains("InvalidArgument"));
        }
    }

    @Test
    void lambdaFunctionAssociationsQuantityMismatchIsRejected() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("""
                <LambdaFunctionAssociations><Quantity>2</Quantity><Items><LambdaFunctionAssociation>
                  <LambdaFunctionARN>arn:aws:lambda:us-east-1:000000000000:function:edge-fn:1</LambdaFunctionARN>
                  <EventType>viewer-request</EventType>
                </LambdaFunctionAssociation></Items></LambdaFunctionAssociations>
                """);

        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(400, created.getStatus());
            assertTrue(((String) created.getEntity()).contains("InconsistentQuantities"));
        }
    }
    @Test
    void customOriginConfigEchoesOriginSslProtocolsSoTheAwsProviderDoesNotSegfault() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        // A custom origin whose request omits OriginSslProtocols, as the aws provider sends for a
        // minimal distribution. The provider flattens CustomOriginConfig.OriginSslProtocols.Items with
        // no nil guard, so an omitted object segfaults it on read-back. AWS always echoes the object.
        String body = distributionConfigBody("");

        createDistribution(service, controller, "dist-ssl", body);

        try (Response dist = controller.getDistribution("dist-ssl")) {
            String xml = (String) dist.getEntity();
            int start = xml.indexOf("<OriginSslProtocols>");
            assertTrue(start >= 0, "CustomOriginConfig must echo an OriginSslProtocols object");
            String block = xml.substring(start, xml.indexOf("</OriginSslProtocols>", start));
            assertTrue(block.contains("<SslProtocol>"),
                    "OriginSslProtocols must list at least one protocol");
        }
    }

    @Test
    void customOriginConfigRoundTripsSubmittedOriginSslProtocols() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("").replace(
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>",
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy>"
                        + "<OriginSslProtocols><Quantity>2</Quantity><Items>"
                        + "<SslProtocol>TLSv1.1</SslProtocol><SslProtocol>TLSv1.2</SslProtocol>"
                        + "</Items></OriginSslProtocols></CustomOriginConfig>");

        createDistribution(service, controller, "dist-ssl2", body);

        try (Response cfg = controller.getDistributionConfig("dist-ssl2")) {
            String xml = (String) cfg.getEntity();
            int start = xml.indexOf("<OriginSslProtocols>");
            assertTrue(start >= 0);
            String block = xml.substring(start, xml.indexOf("</OriginSslProtocols>", start));
            assertTrue(block.contains("<SslProtocol>TLSv1.1</SslProtocol>"), "echoes TLSv1.1");
            assertTrue(block.contains("<SslProtocol>TLSv1.2</SslProtocol>"), "echoes TLSv1.2");
        }
    }

    @Test
    void originSslProtocolsQuantityMismatchIsRejected() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("").replace(
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>",
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy>"
                        + "<OriginSslProtocols><Quantity>2</Quantity><Items>"
                        + "<SslProtocol>TLSv1.2</SslProtocol>"
                        + "</Items></OriginSslProtocols></CustomOriginConfig>");

        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(400, created.getStatus());
            assertTrue(((String) created.getEntity()).contains("InconsistentQuantities"));
        }
    }

    @Test
    void nonNumericOriginReadTimeoutIsRejected() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("").replace(
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>",
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy>"
                        + "<OriginReadTimeout>fast</OriginReadTimeout></CustomOriginConfig>");

        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(400, created.getStatus());
            assertTrue(((String) created.getEntity()).contains("InvalidOriginReadTimeout"));
        }
    }

    @Test
    void nonNumericConnectionTimeoutIsRejected() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("").replace(
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>",
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>"
                        + "<ConnectionTimeout>fast</ConnectionTimeout>");

        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(400, created.getStatus());
            assertTrue(((String) created.getEntity()).contains("InvalidArgument"));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            NEGATIVE_MIN_TTL + "|<MinTTL>-1</MinTTL><DefaultTTL>0</DefaultTTL><MaxTTL>3600</MaxTTL>",
            NEGATIVE_MIN_TTL + "|<MinTTL> -3000000000 </MinTTL>",
            NEGATIVE_MIN_TTL + "|<MinTTL>-1</MinTTL><DefaultTTL>50</DefaultTTL><MaxTTL>10</MaxTTL>",
            TTL_ORDER + "|<MinTTL>3600</MinTTL><DefaultTTL>86400</DefaultTTL><MaxTTL>60</MaxTTL>",
            TTL_ORDER + "|<MinTTL>100</MinTTL><DefaultTTL>50</DefaultTTL><MaxTTL>1000</MaxTTL>",
            TTL_ORDER + "|<MinTTL>100</MinTTL><DefaultTTL>5000</DefaultTTL><MaxTTL>1000</MaxTTL>",
            TTL_ORDER + "|<MinTTL>200</MinTTL><MaxTTL>100</MaxTTL>"})
    void cachePolicyTtlsThatAreNotAllowedAreRejected(String message, String ttls) {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        String body = "<CachePolicyConfig><Name>ttl-policy</Name>" + ttls + "</CachePolicyConfig>";

        try (Response created = controller.createCachePolicy(body);
             Response updated = controller.updateCachePolicy("policy-1", "etag-1", body)) {
            for (Response response : List.of(created, updated)) {
                String xml = (String) response.getEntity();
                assertEquals(400, response.getStatus(), xml);
                assertEquals("InvalidArgument", XmlParser.extractFirst(xml, "Code", null));
                assertEquals(message, XmlParser.extractFirst(xml, "Message", null));
            }
        }
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @CsvSource({
            "ErrorCode must be a non-negative integer, <ErrorCode>missing</ErrorCode>",
            "ErrorCode must be a non-negative integer, <ErrorCode/>",
            "ErrorCode must be a non-negative integer, <ErrorCode>-1</ErrorCode>",
            "ErrorCode must be a non-negative integer, <ErrorCode>99999999999</ErrorCode>",
            "ErrorCachingMinTTL must be a non-negative integer, <ErrorCode>404</ErrorCode>"
                    + "<ErrorCachingMinTTL>soon</ErrorCachingMinTTL>",
            "ErrorCachingMinTTL must be a non-negative integer, <ErrorCode>404</ErrorCode>"
                    + "<ErrorCachingMinTTL>1.5</ErrorCachingMinTTL>",
            "ErrorCachingMinTTL is not within allowed range, <ErrorCode>404</ErrorCode>"
                    + "<ErrorCachingMinTTL>-1</ErrorCachingMinTTL>",
            "ErrorCachingMinTTL is not within allowed range, <ErrorCode>404</ErrorCode>"
                    + "<ErrorCachingMinTTL> -3000000000 </ErrorCachingMinTTL>"})
    void customErrorResponseNumberThatIsNotAllowedIsRejected(String problem, String members) {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.add("WithTags", "");
        UriInfo withTags = mock(UriInfo.class);
        when(withTags.getQueryParameters()).thenReturn(query);
        String body = customErrorResponseBody(members);

        try (Response created = controller.createDistribution(withoutQueryParameters(), body);
             Response createdWithTags = controller.createDistribution(withTags,
                     "<DistributionConfigWithTags>" + body + "</DistributionConfigWithTags>");
             Response updated = controller.updateDistribution("dist-1", "etag-1", body)) {
            for (Response response : List.of(created, createdWithTags, updated)) {
                String xml = (String) response.getEntity();
                assertEquals(400, response.getStatus(), xml);
                assertEquals("InvalidArgument", XmlParser.extractFirst(xml, "Code", null));
                assertEquals("The parameter " + problem + ".",
                        XmlParser.extractFirst(xml, "Message", null));
            }
        }
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @CsvSource({
            "0, ''",
            "0, <ErrorCachingMinTTL/>",
            "0, <ErrorCachingMinTTL>0</ErrorCachingMinTTL>",
            "15, <ErrorCachingMinTTL> 15 </ErrorCachingMinTTL>",
            "3000000000, <ErrorCachingMinTTL>3000000000</ErrorCachingMinTTL>"})
    void customErrorResponseWithAnOptionalOrLongCachingTtlIsAccepted(String expected, String ttl) {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        createDistribution(service, controller, "dist-ttl",
                customErrorResponseBody("<ErrorCode> 404 </ErrorCode>" + ttl));

        try (Response config = controller.getDistributionConfig("dist-ttl")) {
            String xml = (String) config.getEntity();
            assertEquals("404", XmlParser.extractFirst(xml, "ErrorCode", null));
            assertEquals(expected, XmlParser.extractFirst(xml, "ErrorCachingMinTTL", null));
        }
    }

    private static String customErrorResponseBody(String members) {
        return distributionConfigBody("").replace("</DefaultCacheBehavior>", "</DefaultCacheBehavior>"
                + "<CustomErrorResponses><Quantity>1</Quantity><Items><CustomErrorResponse>" + members
                + "</CustomErrorResponse></Items></CustomErrorResponses>");
    }

    @Test
    void responseCompletionTimeoutAtLeastOriginReadTimeoutIsAccepted() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        when(service.createDistribution(any(), any())).thenReturn(distribution("dist-rct"));

        String body = distributionConfigBody("").replace(
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>",
                "<OriginProtocolPolicy>https-only</OriginProtocolPolicy>"
                        + "<OriginReadTimeout>60</OriginReadTimeout></CustomOriginConfig>"
                        + "<ResponseCompletionTimeout>60</ResponseCompletionTimeout>");

        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(201, created.getStatus());
        }
    }

    @Test
    void defaultCacheBehaviorRoundTripsForwardedValues() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody(
                "<ForwardedValues><QueryString>true</QueryString>"
                        + "<Cookies><Forward>all</Forward></Cookies></ForwardedValues>");

        createDistribution(service, controller, "dist-fv", body);

        try (Response dist = controller.getDistribution("dist-fv")) {
            String xml = (String) dist.getEntity();
            int start = xml.indexOf("<ForwardedValues>");
            assertTrue(start >= 0, "DefaultCacheBehavior must echo a ForwardedValues object");
            String block = xml.substring(start, xml.indexOf("</ForwardedValues>", start));
            assertTrue(block.contains("<QueryString>true</QueryString>"), "echoes QueryString");
            assertTrue(block.contains("<Forward>all</Forward>"), "echoes Cookies.Forward");
        }
    }

    @Test
    void defaultCacheBehaviorRoundTripsAnExplicitZeroDefaultTtl() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        // default_ttl = 0 with forwarded_values is the usual "do not cache". Treating 0 as "unset"
        // drops it from the read-back, so the provider sees the attribute disappear and diffs forever.
        String body = distributionConfigBody(
                "<MinTTL>0</MinTTL><DefaultTTL>0</DefaultTTL><MaxTTL>0</MaxTTL>"
                        + "<ForwardedValues><QueryString>false</QueryString>"
                        + "<Cookies><Forward>none</Forward></Cookies></ForwardedValues>");

        createDistribution(service, controller, "dist-ttl0", body);

        try (Response dist = controller.getDistribution("dist-ttl0")) {
            String xml = (String) dist.getEntity();
            assertTrue(xml.contains("<MinTTL>0</MinTTL>"), "echoes an explicit MinTTL of 0");
            assertTrue(xml.contains("<DefaultTTL>0</DefaultTTL>"), "echoes an explicit DefaultTTL of 0");
            assertTrue(xml.contains("<MaxTTL>0</MaxTTL>"), "echoes an explicit MaxTTL of 0");
        }
    }

    @Test
    void defaultCacheBehaviorOmitsTtlsTheClientNeverSubmitted() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody(
                "<ForwardedValues><QueryString>false</QueryString>"
                        + "<Cookies><Forward>none</Forward></Cookies></ForwardedValues>");

        createDistribution(service, controller, "dist-ttlabsent", body);

        try (Response dist = controller.getDistribution("dist-ttlabsent")) {
            String xml = (String) dist.getEntity();
            assertFalse(xml.contains("<DefaultTTL>"), "an unsubmitted DefaultTTL stays absent");
            assertFalse(xml.contains("<MaxTTL>"), "an unsubmitted MaxTTL stays absent");
        }
    }

    @Test
    void forwardedValuesRoundTripsHeadersQueryStringCacheKeysAndWhitelistedCookies() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        // Headers, QueryStringCacheKeys and Cookies.WhitelistedNames are Quantity/Items pairs. Echoing
        // a bare Quantity 0 loses them, so the provider reads the lists back empty and diffs each plan.
        String body = distributionConfigBody(
                "<ForwardedValues><QueryString>true</QueryString>"
                        + "<Cookies><Forward>whitelist</Forward>"
                        + "<WhitelistedNames><Quantity>2</Quantity><Items>"
                        + "<Name>session</Name><Name>tracking</Name></Items></WhitelistedNames>"
                        + "</Cookies>"
                        + "<Headers><Quantity>2</Quantity><Items>"
                        + "<Name>Origin</Name><Name>Accept</Name></Items></Headers>"
                        + "<QueryStringCacheKeys><Quantity>1</Quantity><Items>"
                        + "<Name>page</Name></Items></QueryStringCacheKeys>"
                        + "</ForwardedValues>");

        createDistribution(service, controller, "dist-fvnames", body);

        try (Response dist = controller.getDistribution("dist-fvnames")) {
            String xml = (String) dist.getEntity();
            int start = xml.indexOf("<ForwardedValues>");
            assertTrue(start >= 0);
            String block = xml.substring(start, xml.indexOf("</ForwardedValues>", start));

            String cookies = block.substring(
                    block.indexOf("<Cookies>"), block.indexOf("</Cookies>"));
            assertEquals(List.of("session", "tracking"), XmlParser.extractAll(cookies, "Name"),
                    "whitelisted cookie names round-trip inside Cookies");

            String headers = block.substring(
                    block.indexOf("<Headers>"), block.indexOf("</Headers>"));
            assertEquals(List.of("Origin", "Accept"), XmlParser.extractAll(headers, "Name"),
                    "forwarded headers round-trip");
            assertTrue(headers.contains("<Quantity>2</Quantity>"), "Headers.Quantity matches");

            String keys = block.substring(
                    block.indexOf("<QueryStringCacheKeys>"), block.indexOf("</QueryStringCacheKeys>"));
            assertEquals(List.of("page"), XmlParser.extractAll(keys, "Name"),
                    "query string cache keys round-trip");
        }
    }


    @Test
    void customOriginConfigRoundTripsTimeoutsAndSslProtocols() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = """
                <DistributionConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <CallerReference>ref-timeouts</CallerReference>
                  <Enabled>true</Enabled>
                  <Comment>probe</Comment>
                  <Origins><Quantity>1</Quantity><Items><Origin>
                    <Id>o1</Id><DomainName>example.com</DomainName>
                    <CustomOriginConfig>
                      <HTTPPort>80</HTTPPort><HTTPSPort>443</HTTPSPort>
                      <OriginProtocolPolicy>https-only</OriginProtocolPolicy>
                      <OriginKeepaliveTimeout>45</OriginKeepaliveTimeout>
                      <OriginReadTimeout>60</OriginReadTimeout>
                      <OriginSslProtocols><Quantity>2</Quantity><Items>
                        <SslProtocol>TLSv1.1</SslProtocol><SslProtocol>TLSv1.2</SslProtocol>
                      </Items></OriginSslProtocols>
                    </CustomOriginConfig>
                    <ResponseCompletionTimeout>90</ResponseCompletionTimeout>
                  </Origin></Items></Origins>
                  <DefaultCacheBehavior>
                    <TargetOriginId>o1</TargetOriginId>
                    <ViewerProtocolPolicy>redirect-to-https</ViewerProtocolPolicy>
                    <AllowedMethods><Quantity>2</Quantity><Items>
                      <Method>GET</Method><Method>HEAD</Method></Items></AllowedMethods>
                  </DefaultCacheBehavior>
                </DistributionConfig>
                """;

        createDistribution(service, controller, "dist-timeouts", body);

        try (Response cfg = controller.getDistributionConfig("dist-timeouts")) {
            String xml = (String) cfg.getEntity();

            assertEquals("45", XmlParser.extractFirst(xml, "OriginKeepaliveTimeout", null));
            assertEquals("60", XmlParser.extractFirst(xml, "OriginReadTimeout", null));
            assertEquals("90", XmlParser.extractFirst(xml, "ResponseCompletionTimeout", null));
            assertEquals(List.of("TLSv1.1", "TLSv1.2"), XmlParser.extractAll(xml, "SslProtocol"));
        }
    }

    @Test
    void customOriginConfigDefaultsTimeoutsWhenUnspecified() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);

        String body = distributionConfigBody("");

        createDistribution(service, controller, "dist-defaults", body);

        try (Response cfg = controller.getDistributionConfig("dist-defaults")) {
            String xml = (String) cfg.getEntity();

            assertEquals("5", XmlParser.extractFirst(xml, "OriginKeepaliveTimeout", null));
            assertEquals("30", XmlParser.extractFirst(xml, "OriginReadTimeout", null));
            assertEquals("0", XmlParser.extractFirst(xml, "ResponseCompletionTimeout", null));
            assertEquals(List.of("TLSv1.2"), XmlParser.extractAll(xml, "SslProtocol"));
        }
    }

    /** Creates a distribution from a request body, stored under {@code id} for later reads. */
    private static Distribution createDistribution(CloudFrontService service, CloudFrontController controller,
                                                   String id, String body) {
        ArgumentCaptor<Distribution> captor = ArgumentCaptor.forClass(Distribution.class);
        when(service.createDistribution(captor.capture(), any())).thenAnswer(call -> {
            Distribution distribution = call.getArgument(0);
            distribution.setId(id);
            distribution.setEtag("etag-" + id);
            return distribution;
        });
        try (Response created = controller.createDistribution(withoutQueryParameters(), body)) {
            assertEquals(201, created.getStatus());
        }
        when(service.getDistribution(id)).thenReturn(captor.getValue());
        return captor.getValue();
    }

    private static String distributionConfigBody(String defaultCacheBehaviorExtra) {
        return """
                <DistributionConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <CallerReference>ref-1</CallerReference>
                  <Enabled>true</Enabled>
                  <Comment>probe</Comment>
                  <Origins><Quantity>1</Quantity><Items><Origin>
                    <Id>o1</Id><DomainName>example.com</DomainName>
                    <CustomOriginConfig><HTTPPort>80</HTTPPort><HTTPSPort>443</HTTPSPort>
                      <OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>
                  </Origin></Items></Origins>
                  <DefaultCacheBehavior>
                    <TargetOriginId>o1</TargetOriginId>
                    <ViewerProtocolPolicy>redirect-to-https</ViewerProtocolPolicy>
                    <AllowedMethods><Quantity>2</Quantity><Items>
                      <Method>GET</Method><Method>HEAD</Method></Items></AllowedMethods>
                    %s
                  </DefaultCacheBehavior>
                </DistributionConfig>
                """.formatted(defaultCacheBehaviorExtra);
    }

    @Test
    void listDistributionsByConnectionModeSetsTheTruncationMembers() {
        CloudFrontService service = mock(CloudFrontService.class);
        Distribution first = distribution("A");
        Distribution second = distribution("B");
        Distribution third = distribution("C");
        Distribution fourth = distribution("D");
        when(service.listDistributionsByConnectionMode("direct", null, 3))
                .thenReturn(List.of(first, second, third));
        when(service.listDistributionsByConnectionMode("direct", "B", 3))
                .thenReturn(List.of(third, fourth));
        when(service.listDistributionsByConnectionMode("direct", null, Integer.MAX_VALUE))
                .thenReturn(List.of(first, second, third, fourth));

        CloudFrontController controller = new CloudFrontController(service);

        try (Response firstPage = controller.listDistributionsByConnectionMode("direct", null, 2);
             Response secondPage = controller.listDistributionsByConnectionMode("direct", "B", 2)) {
            String firstXml = (String) firstPage.getEntity();
            String secondXml = (String) secondPage.getEntity();

            assertEquals("true", XmlParser.extractFirst(firstXml, "IsTruncated", null));
            assertEquals("B", XmlParser.extractFirst(firstXml, "NextMarker", null));
            assertEquals("4", XmlParser.extractFirst(firstXml, "Quantity", null));
            assertEquals(List.of("A", "B"), XmlParser.extractAll(firstXml, "Id"));

            assertEquals("false", XmlParser.extractFirst(secondXml, "IsTruncated", null));
            assertTrue(XmlParser.extractAll(secondXml, "NextMarker").isEmpty());
            assertEquals("4", XmlParser.extractFirst(secondXml, "Quantity", null));
            assertEquals(List.of("C", "D"), XmlParser.extractAll(secondXml, "Id"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "tenant-only"})
    void listedSummaryCarriesTheSameBehaviorsAndErrorResponsesAsTheConfig(String connectionMode) {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        createListedDistribution(service, controller, connectionMode, """
                <CacheBehaviors><Quantity>1</Quantity><Items><CacheBehavior>
                  <PathPattern>/api/*</PathPattern>
                  <TargetOriginId>o1</TargetOriginId>
                  <ViewerProtocolPolicy>https-only</ViewerProtocolPolicy>
                </CacheBehavior></Items></CacheBehaviors>
                <CustomErrorResponses><Quantity>1</Quantity><Items><CustomErrorResponse>
                  <ErrorCode>404</ErrorCode>
                  <ResponsePagePath>/index.html</ResponsePagePath>
                  <ResponseCode>200</ResponseCode>
                  <ErrorCachingMinTTL>15</ErrorCachingMinTTL>
                </CustomErrorResponse></Items></CustomErrorResponses>
                """);

        try (Response config = controller.getDistributionConfig("dist-listed");
             Response all = controller.listDistributions(null, 100);
             Response byMode = controller.listDistributionsByConnectionMode(connectionMode, null, 100)) {
            String configXml = (String) config.getEntity();
            assertEquals("/api/*", XmlParser.extractFirst(configXml, "PathPattern", null));
            assertEquals("404", XmlParser.extractFirst(configXml, "ErrorCode", null));

            for (Response listed : List.of(all, byMode)) {
                String listXml = (String) listed.getEntity();
                for (String member : List.of("DefaultCacheBehavior", "CacheBehaviors", "CustomErrorResponses")) {
                    assertEquals(XmlParser.extractElementTree(configXml, member),
                            XmlParser.extractElementTree(listXml, member), member);
                }
            }
        }
    }

    @Test
    void listedSummaryReportsNoBehaviorsOrErrorResponsesAsQuantityZero() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        createListedDistribution(service, controller, "direct", "");

        try (Response listed = controller.listDistributions(null, 100)) {
            String listXml = (String) listed.getEntity();
            assertTrue(listXml.contains("<CacheBehaviors><Quantity>0</Quantity></CacheBehaviors>"), listXml);
            assertTrue(listXml.contains("<CustomErrorResponses><Quantity>0</Quantity></CustomErrorResponses>"),
                    listXml);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"direct", "tenant-only"})
    void onlyADirectDistributionReportsItsStagingFlag(String connectionMode) {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        createListedDistribution(service, controller, connectionMode, "<Staging>true</Staging>");
        boolean direct = "direct".equals(connectionMode);

        try (Response config = controller.getDistributionConfig("dist-listed");
             Response all = controller.listDistributions(null, 100);
             Response byMode = controller.listDistributionsByConnectionMode(connectionMode, null, 100)) {
            assertEquals(direct ? List.of("true") : List.of(),
                    XmlParser.extractAll((String) config.getEntity(), "Staging"));
            for (Response listed : List.of(all, byMode)) {
                assertEquals(List.of(String.valueOf(direct)),
                        XmlParser.extractAll((String) listed.getEntity(), "Staging"));
            }
        }
    }

    /** Creates {@code dist-listed} and has both list operations return it. */
    private static void createListedDistribution(CloudFrontService service, CloudFrontController controller,
                                                 String connectionMode, String configMembers) {
        String body = distributionConfigBody("").replace("</DefaultCacheBehavior>", "</DefaultCacheBehavior>"
                + configMembers + "<ConnectionMode>" + connectionMode + "</ConnectionMode>");
        List<Distribution> distributions =
                List.of(createDistribution(service, controller, "dist-listed", body));
        when(service.listDistributions(any(), anyInt())).thenReturn(distributions);
        when(service.listDistributionsByConnectionMode(any(), any(), anyInt())).thenReturn(distributions);
    }

    @Test
    void listConnectionGroupsStopsAtTheExactEndOfASecondPage() {
        CloudFrontService service = mock(CloudFrontService.class);
        ConnectionGroup alpha = connectionGroup("alpha");
        ConnectionGroup beta = connectionGroup("beta");
        ConnectionGroup gamma = connectionGroup("gamma");
        when(service.listConnectionGroups(null, 3, null)).thenReturn(List.of(alpha, beta, gamma));
        when(service.listConnectionGroups("beta", 3, null)).thenReturn(List.of(gamma));
        when(service.listConnectionGroups("gamma", 3, null)).thenReturn(List.of());

        CloudFrontController controller = new CloudFrontController(service);

        try (Response firstPage = controller.listConnectionGroups(listConnectionGroupsBody(null, 2));
             Response secondPage = controller.listConnectionGroups(listConnectionGroupsBody("beta", 2));
             Response lastPage = controller.listConnectionGroups(listConnectionGroupsBody("gamma", 2))) {
            String firstXml = (String) firstPage.getEntity();
            String secondXml = (String) secondPage.getEntity();
            String lastXml = (String) lastPage.getEntity();

            assertEquals(List.of("alpha", "beta"), XmlParser.extractAll(firstXml, "Name"));
            assertEquals("beta", XmlParser.extractFirst(firstXml, "NextMarker", null));

            assertEquals(List.of("gamma"), XmlParser.extractAll(secondXml, "Name"));
            assertTrue(XmlParser.extractAll(secondXml, "NextMarker").isEmpty(),
                    "the final page carries no next marker");

            assertTrue(XmlParser.extractAll(lastXml, "Name").isEmpty(),
                    "a marker past the last group answers an empty page");
            assertTrue(XmlParser.extractAll(lastXml, "NextMarker").isEmpty());
        }
    }

    @Test
    void listDistributionTenantsStopsAtTheExactEndOfASecondPage() {
        CloudFrontService service = mock(CloudFrontService.class);
        DistributionTenant alpha = tenant("alpha");
        DistributionTenant beta = tenant("beta");
        DistributionTenant gamma = tenant("gamma");
        when(service.listDistributionTenants(null, 3, null, null)).thenReturn(List.of(alpha, beta, gamma));
        when(service.listDistributionTenants("beta", 3, null, null)).thenReturn(List.of(gamma));

        CloudFrontController controller = new CloudFrontController(service);

        try (Response firstPage = controller.listDistributionTenants(listTenantsBody(null, 2));
             Response secondPage = controller.listDistributionTenants(listTenantsBody("beta", 2))) {
            String firstXml = (String) firstPage.getEntity();
            String secondXml = (String) secondPage.getEntity();

            assertEquals(List.of("alpha", "beta"), XmlParser.extractAll(firstXml, "Name"));
            assertEquals("beta", XmlParser.extractFirst(firstXml, "NextMarker", null));
            assertEquals(List.of("gamma"), XmlParser.extractAll(secondXml, "Name"));
            assertTrue(XmlParser.extractAll(secondXml, "NextMarker").isEmpty(),
                    "the final page carries no next marker");
        }
    }

    private static String listTenantsBody(String marker, int maxItems) {
        return """
                <ListDistributionTenantsRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  %s<MaxItems>%d</MaxItems>
                </ListDistributionTenantsRequest>
                """.formatted(marker == null ? "" : "<Marker>" + marker + "</Marker>", maxItems);
    }

    private static DistributionTenant tenant(String name) {
        DistributionTenant tenant = new DistributionTenant();
        tenant.setName(name);
        tenant.setDomains(List.of(name + ".example.com"));
        tenant.setEnabled(true);
        tenant.setCreatedTime(Instant.EPOCH);
        tenant.setLastModifiedTime(Instant.EPOCH);
        return tenant;
    }

    private static String listConnectionGroupsBody(String marker, int maxItems) {
        return """
                <ListConnectionGroupsRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  %s<MaxItems>%d</MaxItems>
                </ListConnectionGroupsRequest>
                """.formatted(marker == null ? "" : "<Marker>" + marker + "</Marker>", maxItems);
    }

    private static ConnectionGroup connectionGroup(String name) {
        ConnectionGroup group = new ConnectionGroup();
        group.setName(name);
        group.setEnabled(true);
        group.setIpv6Enabled(true);
        group.setIsDefault(false);
        return group;
    }

    private static Distribution distribution(String id) {
        Distribution distribution = new Distribution();
        distribution.setId(id);
        return distribution;
    }

    private static CloudFrontFunction function(String name) {
        CloudFrontFunction function = new CloudFrontFunction();
        function.setName(name);
        return function;
    }

    private static ContinuousDeploymentPolicy continuousDeploymentPolicy(String id) {
        ContinuousDeploymentPolicy policy = new ContinuousDeploymentPolicy();
        policy.setId(id);
        return policy;
    }

    private static UriInfo withoutQueryParameters() {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        return uriInfo;
    }

}
