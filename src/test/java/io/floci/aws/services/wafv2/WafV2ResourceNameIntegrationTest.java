package io.floci.aws.services.wafv2;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.WafV2Requests.waf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class WafV2ResourceNameIntegrationTest {

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static ValidatableResponse createIpSet(String name) {
        return waf("CreateIPSet", "{\"Name\":\"" + name + "\",\"Scope\":\"REGIONAL\",\"IPAddressVersion\":\"IPV4\","
                + "\"Addresses\":[\"192.0.2.0/24\"]}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"my ip set", "repro!name", "repro.ipset", "repro/ipset"})
    void aNameOutsideTheEntityNamePatternIsRefused(String name) {
        createIpSet(name)
                .statusCode(400)
                .body("__type", containsString("WAFInvalidParameterException"))
                .body("Field", equalTo("IP_SET"));
    }

    @Test
    void aNameLongerThanTheLimitIsRefused() {
        createIpSet("a".repeat(129))
                .statusCode(400)
                .body("__type", containsString("WAFInvalidParameterException"));
    }

    @ParameterizedTest
    @CsvSource({"GetWebACL,WEB_ACL", "UpdateIPSet,IP_SET", "DeleteRegexPatternSet,REGEX_PATTERN_SET",
            "CreateRuleGroup,RULE_GROUP"})
    void everyOperationTakingANameRefusesAnIllegalOne(String operation, String field) {
        waf(operation, "{\"Name\":\"repro!name\",\"Scope\":\"REGIONAL\",\"Id\":\"none\"}")
                .statusCode(400)
                .body("__type", containsString("WAFInvalidParameterException"))
                .body("Field", equalTo(field));
    }

    @Test
    void aLegalNameIsAccepted() {
        createIpSet("repro_legal-NAME9").statusCode(200);
    }
}
