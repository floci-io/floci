package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamViaServiceContextTest {

    @Test
    void directCallerHasFalseWithoutMutatingInput() {
        Map<String, List<String>> input = Map.of("aws:SourceIp", List.of("127.0.0.1"));
        Map<String, List<String>> result = IamConditionContextResolver.withGlobalContext(
                input, "arn:aws:iam::000000000000:user/example", "us-east-1", "000000000000", "000000000000");
        assertEquals(List.of("false"), result.get("aws:ViaAWSService"));
        assertEquals(input.get("aws:SourceIp"), result.get("aws:SourceIp"));
        assertFalse(input.containsKey("aws:ViaAWSService"));
    }

    @Test
    void explicitForwardedContextIsPreserved() {
        Map<String, List<String>> result = IamConditionContextResolver.withGlobalContext(
                Map.of("aws:ViaAWSService", List.of("true")),
                "arn:aws:s3:::example", "us-east-1", "000000000000", "000000000000");
        assertEquals(List.of("true"), result.get("aws:ViaAWSService"));
    }

    @Test
    void theConnectionKeysAreTheRequestersButThoseTheGuideRedactsOnACallThroughAService() {
        Map<String, String> headerKeys = Map.of("aws:referer", "https://www.example.com/page.html");
        Map<String, List<String>> direct = new HashMap<>(Map.of("aws:ViaAWSService", List.of("false")));
        IamConditionContextResolver.putConnectionKeys(direct, new RequestConnection("192.0.2.10", true, headerKeys));
        assertEquals(List.of("192.0.2.10"), direct.get("aws:SourceIp"));
        assertEquals(List.of("true"), direct.get("aws:SecureTransport"));
        assertEquals(List.of("https://www.example.com/page.html"), direct.get("aws:referer"));

        Map<String, List<String>> plain = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(plain, new RequestConnection(null, false, Map.of()));
        assertEquals(Map.of("aws:SecureTransport", List.of("false")), plain);

        // The guide redacts aws:SourceIp, a network key, from a call a service makes, and no other key here.
        assertTrue(IamGlobalConditionKeys.redactedOnServiceCalls("aws:SourceIp"));
        Map<String, List<String>> forwarded = new HashMap<>(Map.of("aws:ViaAWSService", List.of("true")));
        IamConditionContextResolver.putConnectionKeys(forwarded, new RequestConnection("192.0.2.10", true, headerKeys));
        assertFalse(forwarded.containsKey("aws:SourceIp"));
        assertEquals(List.of("true"), forwarded.get("aws:SecureTransport"));
        assertEquals(List.of("https://www.example.com/page.html"), forwarded.get("aws:referer"));

        Map<String, List<String>> offRequest = new HashMap<>();
        IamConditionContextResolver.putConnectionKeys(offRequest, null);
        assertTrue(offRequest.isEmpty());

        Map<String, List<String>> given = new HashMap<>(Map.of("aws:SourceIp", List.of("198.51.100.7")));
        IamConditionContextResolver.putConnectionKeys(given, new RequestConnection("192.0.2.10", false, Map.of()));
        assertEquals(List.of("198.51.100.7"), given.get("aws:SourceIp"));
    }

    @Test
    void aCallCarriesTheValuesTheGuideGivesADirectOrAForwardedOne() {
        assertEquals("false", IamGlobalConditionKeys.directCallValues().get("aws:ViaAWSService"));
        assertEquals("true", IamGlobalConditionKeys.forwardedCallValues().get("aws:ViaAWSService"));
        Map<String, List<String>> direct = IamConditionContextResolver.withGlobalContext(
                Map.of(), "arn:aws:iam::000000000000:user/example", "us-east-1", "000000000000", "000000000000");
        IamGlobalConditionKeys.directCallValues().forEach(
                (key, value) -> assertEquals(List.of(value), direct.get(key)));

        Map<String, List<String>> forwarded = new HashMap<>();
        IamConditionContextResolver.putForwardedCallValues(forwarded);
        IamConditionContextResolver.putDirectCallValues(forwarded);
        IamGlobalConditionKeys.forwardedCallValues().forEach(
                (key, value) -> assertEquals(List.of(value), forwarded.get(key)));
    }

    @Test
    void servicePrincipalIsNotAForwardAccessSession() {
        Map<String, List<String>> result = IamConditionContextResolver.serviceCallContext(
                "sns.amazonaws.com", "arn:aws:lambda:us-east-1:000000000000:function:example",
                "000000000000", "arn:aws:sns:us-east-1:000000000000:example", "000000000000");
        assertEquals(List.of("true"), result.get("aws:PrincipalIsAWSService"));
        assertEquals(List.of("false"), result.get("aws:ViaAWSService"));
    }
}
