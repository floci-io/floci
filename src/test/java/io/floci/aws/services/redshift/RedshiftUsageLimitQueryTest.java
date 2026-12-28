package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** The usage limit actions on the Query wire: the members a request carries and the XML an SDK reads back. */
class RedshiftUsageLimitQueryTest {

    private RedshiftQueryHandler handler;

    @BeforeEach
    void setUp() {
        RedshiftUsageLimitFixture fixture = new RedshiftUsageLimitFixture();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        handler = new RedshiftQueryHandler(fixture.redshift(), new RedshiftCredentialBroker(), config,
                mock(RedshiftIamDbUserResolver.class), fixture.regionResolver(), null, null, null, null,
                fixture.service());
    }

    private static MultivaluedMap<String, String> createParams(String featureType, String limitType, String amount) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add("ClusterIdentifier", "analytics");
        params.add("FeatureType", featureType);
        params.add("LimitType", limitType);
        params.add("Amount", amount);
        return params;
    }

    private static MultivaluedMap<String, String> params(String name, String value) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.add(name, value);
        return params;
    }

    private static String body(Response response) {
        return String.valueOf(response.getEntity());
    }

    private String create(MultivaluedMap<String, String> params) {
        return XmlParser.extractFirst(body(handler.handle("CreateUsageLimit", params)), "UsageLimitId", null);
    }

    private String errorCode(String action, MultivaluedMap<String, String> params) {
        return assertThrows(AwsException.class, () -> handler.handle(action, params)).getErrorCode();
    }

    @Test
    void createReturnsTheLimitMembersDirectlyInTheResult() {
        MultivaluedMap<String, String> params = createParams("concurrency-scaling", "time", "60");
        params.add("Period", "weekly");
        params.add("BreachAction", "emit-metric");
        params.add("Tags.Tag.1.Key", "team");
        params.add("Tags.Tag.1.Value", "data");

        String xml = body(handler.handle("CreateUsageLimit", params));

        assertEquals("CreateUsageLimitResponse", XmlParser.rootElementName(xml));
        assertEquals(List.of("UsageLimitId", "ClusterIdentifier", "FeatureType", "LimitType", "Amount", "Period",
                "BreachAction", "Tags"), XmlParser.childElementNames(xml, "CreateUsageLimitResult"));
        assertEquals("analytics", XmlParser.extractFirst(xml, "ClusterIdentifier", null));
        assertEquals("concurrency-scaling", XmlParser.extractFirst(xml, "FeatureType", null));
        assertEquals("time", XmlParser.extractFirst(xml, "LimitType", null));
        assertEquals("60", XmlParser.extractFirst(xml, "Amount", null));
        assertEquals("weekly", XmlParser.extractFirst(xml, "Period", null));
        assertEquals("emit-metric", XmlParser.extractFirst(xml, "BreachAction", null));
        assertEquals(Map.of("team", "data"), XmlParser.extractPairs(xml, "Tag", "Key", "Value"));
    }

    @Test
    void createDefaultsThePeriodAndBreachActionAndReturnsAnEmptyTagList() {
        String xml = body(handler.handle("CreateUsageLimit", createParams("spectrum", "data-scanned", "10")));

        assertEquals("monthly", XmlParser.extractFirst(xml, "Period", null));
        assertEquals("log", XmlParser.extractFirst(xml, "BreachAction", null));
        assertTrue(XmlParser.childElementNames(xml, "Tags").isEmpty(), xml);
    }

    @Test
    void createRefusesAMissingOrMalformedMember() {
        for (String required : List.of("ClusterIdentifier", "FeatureType", "LimitType", "Amount")) {
            MultivaluedMap<String, String> params = createParams("spectrum", "data-scanned", "10");
            params.remove(required);

            assertEquals("InvalidParameterValue", errorCode("CreateUsageLimit", params), required);
        }
        assertEquals("InvalidParameterValue",
                errorCode("CreateUsageLimit", createParams("spectrum", "data-scanned", "ten")));
        assertEquals("InvalidUsageLimit",
                errorCode("CreateUsageLimit", createParams("spectrum", "time", "10")));
        assertEquals("InvalidUsageLimit",
                errorCode("CreateUsageLimit", createParams("spectrum", "data-scanned", "0")));
    }

    @Test
    void describeListsTheLimitsAsMembersAndFiltersThem() {
        MultivaluedMap<String, String> tagged = createParams("spectrum", "data-scanned", "10");
        tagged.add("Tags.Tag.1.Key", "team");
        tagged.add("Tags.Tag.1.Value", "data");
        String spectrum = create(tagged);
        String scaling = create(createParams("concurrency-scaling", "time", "60"));

        String all = body(handler.handle("DescribeUsageLimits", new MultivaluedHashMap<>()));
        assertEquals("DescribeUsageLimitsResponse", XmlParser.rootElementName(all));
        assertEquals(List.of("member", "member"), XmlParser.childElementNames(all, "UsageLimits"));
        assertEquals(List.of("UsageLimits"), XmlParser.childElementNames(all, "DescribeUsageLimitsResult"));

        assertEquals(List.of(scaling), XmlParser.extractAll(
                body(handler.handle("DescribeUsageLimits", params("UsageLimitId", scaling))), "UsageLimitId"));
        MultivaluedMap<String, String> byFeature = params("ClusterIdentifier", "analytics");
        byFeature.add("FeatureType", "spectrum");
        assertEquals(List.of(spectrum), XmlParser.extractAll(
                body(handler.handle("DescribeUsageLimits", byFeature)), "UsageLimitId"));
        assertEquals(List.of(spectrum), XmlParser.extractAll(
                body(handler.handle("DescribeUsageLimits", params("TagKeys.TagKey.1", "team"))), "UsageLimitId"));
        assertEquals(List.of(spectrum), XmlParser.extractAll(
                body(handler.handle("DescribeUsageLimits", params("TagValues.TagValue.1", "data"))),
                "UsageLimitId"));
        assertEquals("InvalidParameterValue", errorCode("DescribeUsageLimits", params("MaxRecords", "5")));
    }

    @Test
    void describeReturnsAMarkerOnlyWhileMorePagesRemain() {
        for (int amount = 1; amount <= 21; amount++) {
            create(createParams("spectrum", "data-scanned", String.valueOf(amount)));
        }

        String first = body(handler.handle("DescribeUsageLimits", params("MaxRecords", "20")));
        String marker = XmlParser.extractFirst(first, "Marker", null);
        MultivaluedMap<String, String> next = params("MaxRecords", "20");
        next.add("Marker", marker);
        String second = body(handler.handle("DescribeUsageLimits", next));

        assertEquals(20, XmlParser.extractAll(first, "UsageLimitId").size());
        assertEquals(1, XmlParser.extractAll(second, "UsageLimitId").size());
        assertFalse(XmlParser.childElementNames(second, "DescribeUsageLimitsResult").contains("Marker"), second);
    }

    @Test
    void modifyReturnsTheChangedLimitAndDeleteRemovesIt() {
        String id = create(createParams("spectrum", "data-scanned", "10"));
        MultivaluedMap<String, String> modify = params("UsageLimitId", id);
        modify.add("Amount", "25");
        modify.add("BreachAction", "disable");

        String xml = body(handler.handle("ModifyUsageLimit", modify));

        assertEquals(List.of("UsageLimitId", "ClusterIdentifier", "FeatureType", "LimitType", "Amount", "Period",
                "BreachAction", "Tags"), XmlParser.childElementNames(xml, "ModifyUsageLimitResult"));
        assertEquals("25", XmlParser.extractFirst(xml, "Amount", null));
        assertEquals("disable", XmlParser.extractFirst(xml, "BreachAction", null));
        assertEquals("InvalidParameterValue", errorCode("ModifyUsageLimit", new MultivaluedHashMap<>()));

        assertEquals(200, handler.handle("DeleteUsageLimit", params("UsageLimitId", id)).getStatus());
        assertEquals("UsageLimitNotFound", errorCode("DeleteUsageLimit", params("UsageLimitId", id)));
        assertEquals("UsageLimitNotFound", errorCode("ModifyUsageLimit", modify));
        assertEquals("InvalidParameterValue", errorCode("DeleteUsageLimit", new MultivaluedHashMap<>()));
    }
}
