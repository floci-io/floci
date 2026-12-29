package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkQueryRequestTest {

    private static SdkQueryRequest request(String service, String action, String input) {
        return SdkQueryRequest.of(SdkModels.service(service).orElseThrow(), action,
                JacksonConfig.jsonMapper().readTree(input));
    }

    private static void assertForm(List<String> expected, String service, String action, String input) {
        List<String> parameters = List.of(new String(request(service, action, input).body(), StandardCharsets.UTF_8)
                .split("&")).stream().map(each -> URLDecoder.decode(each, StandardCharsets.UTF_8)).toList();
        assertEquals(expected, parameters.subList(2, parameters.size()));
    }

    @Test
    void theFormNamesTheOperationAndTheApiVersion() {
        SdkQueryRequest request = request("rds", "startDBInstance", "{\"DbInstanceIdentifier\":\"a b&c\"}");

        assertEquals("Action=StartDBInstance&Version=2014-10-31&DBInstanceIdentifier=a%20b%26c",
                new String(request.body(), StandardCharsets.UTF_8));
        assertEquals(List.of("application/x-www-form-urlencoded; charset=utf-8"),
                request.headers().get("content-type"));
        assertEquals("rds", request.signingName());
        assertEquals("ses", request("ses", "sendEmail", "{}").signingName());
        assertEquals("ec2", request("ec2", "startInstances", "{}").signingName());
    }

    @Test
    void aListNumbersItsItemsUnderTheNameTheModelGivesThem() {
        assertForm(List.of("RoleName=r", "Tags.member.1.Key=a", "Tags.member.1.Value=1", "Tags.member.2.Key=b"),
                "iam", "tagRole", "{\"RoleName\":\"r\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"1\"},{\"Key\":\"b\"}]}");
        assertForm(List.of("DBSecurityGroups.DBSecurityGroupName.1=g"),
                "rds", "createDBInstance", "{\"DbSecurityGroups\":[\"g\"]}");
        assertForm(List.of("RoleName=r", "Tags="), "iam", "tagRole", "{\"RoleName\":\"r\",\"Tags\":[]}");
    }

    @Test
    void aMapNumbersItsEntriesUnderTheNamesTheModelGivesTheirKeysAndValues() {
        assertForm(List.of("Name=t", "Attributes.entry.1.key=DisplayName", "Attributes.entry.1.value=d"),
                "sns", "createTopic", "{\"Name\":\"t\",\"Attributes\":{\"DisplayName\":\"d\"}}");
        assertForm(List.of("MessageAttributes.entry.1.Name=a", "MessageAttributes.entry.1.Value.DataType=Binary",
                        "MessageAttributes.entry.1.Value.BinaryValue=YQ=="),
                "sns", "publish", "{\"MessageAttributes\":{\"a\":{\"DataType\":\"Binary\",\"BinaryValue\":\"a\"}}}");
    }

    @Test
    void anEc2RequestTakesItsWireNamesAndNumbersItsItemsDirectly() {
        assertForm(List.of("KeyName=k", "PublicKeyMaterial=a2V5", "TagSpecification.1.ResourceType=key-pair",
                        "TagSpecification.1.Tag.1.Key=n", "TagSpecification.1.Tag.1.Value=v"),
                "ec2", "importKeyPair", """
                        {"KeyName":"k","PublicKeyMaterial":"key",
                         "TagSpecifications":[{"ResourceType":"key-pair","Tags":[{"Key":"n","Value":"v"}]}]}""");
        assertForm(List.of("DryRun=true"), "ec2", "startInstances", "{\"DryRun\":true,\"InstanceIds\":[]}");
    }

    @Test
    void aScalarIsWrittenAsTextAndANullOrAnUnknownMemberIsLeftOut() {
        assertForm(List.of("StartTime=2026-01-01T00:00:00Z", "MinSize=1"), "autoscaling",
                "putScheduledUpdateGroupAction",
                "{\"StartTime\":\"2026-01-01T09:00:00+09:00\",\"MinSize\":1,\"MaxSize\":null,\"Nope\":1}");
    }

    @Test
    void onlyAnActionOfAQueryServiceIsWritten() {
        assertTrue(SdkQueryRequest.writes(SdkModels.service("sts").orElseThrow(), "assumeRole"));
        assertFalse(SdkQueryRequest.writes(SdkModels.service("sts").orElseThrow(), "nope"));
        assertFalse(SdkQueryRequest.writes(SdkModels.service("sqs").orElseThrow(), "sendMessage"));
    }
}
