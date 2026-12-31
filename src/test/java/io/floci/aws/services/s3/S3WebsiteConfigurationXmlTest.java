package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.s3.model.WebsiteRoutingRule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The refusals are the ones recorded from S3 in aws-emulator-evaluation-suite, {@code wire/s3/website-*.json}, except
 * the {@code 4xx} error code, the {@code Unknown} elements inside a {@code Redirect} and the deeply nested body, which
 * were not recorded.
 */
class S3WebsiteConfigurationXmlTest {

    private static final String INDEX = "<IndexDocument><Suffix>index.html</Suffix></IndexDocument>";

    @Test
    void routingRulesRoundTripInOrderWithEveryMember() {
        String body = document(INDEX + "<ErrorDocument><Key>error.html</Key></ErrorDocument><RoutingRules>"
                + "<RoutingRule><Condition><KeyPrefixEquals>docs/</KeyPrefixEquals></Condition>"
                + "<Redirect><ReplaceKeyPrefixWith>documents/</ReplaceKeyPrefixWith></Redirect></RoutingRule>"
                + "<RoutingRule><Condition><KeyPrefixEquals>a/</KeyPrefixEquals>"
                + "<HttpErrorCodeReturnedEquals>404</HttpErrorCodeReturnedEquals></Condition>"
                + "<Redirect><Protocol>https</Protocol><HostName>example.org</HostName>"
                + "<ReplaceKeyWith>missing.html</ReplaceKeyWith><HttpRedirectCode>302</HttpRedirectCode></Redirect>"
                + "</RoutingRule><RoutingRule><Redirect></Redirect></RoutingRule></RoutingRules>");

        WebsiteConfiguration parsed = S3WebsiteConfigurationXml.parse(body);

        assertEquals(List.of(
                new WebsiteRoutingRule(new WebsiteRoutingRule.Condition("docs/", null),
                        new WebsiteRoutingRule.Redirect(null, null, "documents/", null, null)),
                new WebsiteRoutingRule(new WebsiteRoutingRule.Condition("a/", "404"),
                        new WebsiteRoutingRule.Redirect("https", "example.org", null, "missing.html", "302")),
                new WebsiteRoutingRule(null, new WebsiteRoutingRule.Redirect(null, null, null, null, null))),
                parsed.getRoutingRules());
        assertTrue(S3WebsiteConfigurationXml.toXml(parsed).endsWith(body), S3WebsiteConfigurationXml.toXml(parsed));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <Condition></Condition><Redirect><HostName>a.com</HostName></Redirect> | Condition cannot be empty. To redirect all requests without a condition, the condition element shouldn't be present.
            <Condition><HttpErrorCodeReturnedEquals>200</HttpErrorCodeReturnedEquals></Condition><Redirect/> | The provided HTTP error code (200) is not valid. Valid codes are 4XX or 5XX.
            <Condition><HttpErrorCodeReturnedEquals>418</HttpErrorCodeReturnedEquals></Condition><Redirect/> | The provided HTTP error code (418) is not valid. Valid codes are 4XX or 5XX.
            <Condition><HttpErrorCodeReturnedEquals>506</HttpErrorCodeReturnedEquals></Condition><Redirect/> | The provided HTTP error code (506) is not valid. Valid codes are 4XX or 5XX.
            <Condition><HttpErrorCodeReturnedEquals/></Condition><Redirect/> | The provided HTTP error code (0) is not valid. Valid codes are 4XX or 5XX.
            <Redirect><HostName></HostName></Redirect> | The HostName cannot be blank. To redirect within the same domain, the element should not be present.
            <Redirect><HostName>www example.com</HostName></Redirect> | The HostName cannot contain spaces.
            <Redirect><Protocol>HTTPS</Protocol></Redirect> | Invalid protocol, protocol can be http or https. If not defined the protocol will be selected automatically.
            <Redirect><Protocol>ftp</Protocol><HttpRedirectCode>200</HttpRedirectCode></Redirect> | Invalid protocol, protocol can be http or https. If not defined the protocol will be selected automatically.
            <Redirect><ReplaceKeyWith>a</ReplaceKeyWith><ReplaceKeyPrefixWith>b</ReplaceKeyPrefixWith><HttpRedirectCode>200</HttpRedirectCode></Redirect> | You can only define ReplaceKeyPrefix or ReplaceKey but not both.
            <Redirect><HttpRedirectCode>300</HttpRedirectCode></Redirect> | The provided HTTP redirect code (300) is not valid. Valid codes are 3XX except 300.
            <Redirect><HttpRedirectCode>306</HttpRedirectCode></Redirect> | The provided HTTP redirect code (306) is not valid. Valid codes are 3XX except 300.
            """)
    void ruleWithAnInvalidValueIsRefused(String rule, String message) {
        AwsException refusal = refusalOf(INDEX + "<RoutingRules><RoutingRule>" + rule + "</RoutingRule></RoutingRules>");

        assertEquals("InvalidRequest", refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            INDEX + "<RoutingRules></RoutingRules>",
            INDEX + "<RoutingRules><RoutingRule><Condition><KeyPrefixEquals>a/</KeyPrefixEquals></Condition>"
                    + "</RoutingRule></RoutingRules>",
            INDEX + "<RoutingRules><RoutingRule><Condition><HttpErrorCodeReturnedEquals>200"
                    + "</HttpErrorCodeReturnedEquals></Condition><Redirect/></RoutingRule><RoutingRule><Condition>"
                    + "<KeyPrefixEquals>x/</KeyPrefixEquals></Condition></RoutingRule></RoutingRules>",
            INDEX + "<RoutingRules><RoutingRule><Redirect><Unknown>x</Unknown></Redirect></RoutingRule></RoutingRules>",
            INDEX + "<RoutingRules><RoutingRule><Redirect><HostName>example.com<Unknown/></HostName></Redirect>"
                    + "</RoutingRule></RoutingRules>",
            INDEX + "<ErrorDocument></ErrorDocument>",
            INDEX + "<IndexPage>x</IndexPage>",
            INDEX + "<RoutingRules><RoutingRule><Redirect><HttpRedirectCode>3xx</HttpRedirectCode></Redirect>"
                    + "</RoutingRule></RoutingRules>",
            INDEX + "<RoutingRules><RoutingRule><Condition><HttpErrorCodeReturnedEquals>4xx"
                    + "</HttpErrorCodeReturnedEquals></Condition><Redirect/></RoutingRule></RoutingRules>",
            "<RedirectAllRequestsTo></RedirectAllRequestsTo>",
            "<RedirectAllRequestsTo><Protocol>https</Protocol></RedirectAllRequestsTo>",
            "<RedirectAllRequestsTo><HostName>example.com</HostName></RedirectAllRequestsTo><RoutingRules/>"
    })
    void bodyOutsideTheSchemaIsMalformed(String content) {
        assertEquals("MalformedXML", refusalOf(content).getErrorCode());
    }

    @Test
    void redirectAllWithAnEmptyHostNameIsAnInvalidRequest() {
        AwsException refusal = refusalOf("<RedirectAllRequestsTo><HostName></HostName></RedirectAllRequestsTo>");

        assertEquals("InvalidRequest", refusal.getErrorCode());
        assertEquals("A host name must be provided to redirect all requests (e.g. \"example.com\").",
                refusal.getMessage());
    }

    @Test
    void deeplyNestedBodyIsMalformed() {
        assertEquals("MalformedXML", refusalOf("<a>".repeat(100_000) + "</a>".repeat(100_000)).getErrorCode());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <ErrorDocument><Key>error.html</Key></ErrorDocument> | A value for IndexDocument Suffix must be provided if RedirectAllRequestsTo is empty | IndexDocument | null
            <RoutingRules><RoutingRule><Redirect><HttpRedirectCode>200</HttpRedirectCode></Redirect></RoutingRule></RoutingRules> | A value for IndexDocument Suffix must be provided if RedirectAllRequestsTo is empty | IndexDocument | null
            <IndexDocument><Suffix>dir/index.html</Suffix></IndexDocument> | The IndexDocument Suffix is not well formed | IndexDocument | dir/index.html
            <IndexDocument><Suffix></Suffix></IndexDocument> | The IndexDocument Suffix is not well formed | IndexDocument | ''
            <RedirectAllRequestsTo><HostName>a.com</HostName></RedirectAllRequestsTo><IndexDocument><Suffix>i</Suffix></IndexDocument> | RedirectAllRequestsTo cannot be provided in conjunction with other Routing Rules. | RedirectAllRequestsTo | not null
            """)
    void documentsThatDoNotFitTogetherAreInvalidArguments(String content, String message, String argument,
                                                          String value) {
        AwsException refusal = refusalOf(content);

        assertEquals("InvalidArgument", refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
        assertEquals(argument, refusal.getExtendedData().get("ArgumentName"));
        assertEquals(value, refusal.getExtendedData().get("ArgumentValue"));
    }

    @Test
    void atMostFiftyRulesAreAccepted() {
        String rule = "<RoutingRule><Redirect><HostName>example.com</HostName></Redirect></RoutingRule>";

        WebsiteConfiguration atLimit = S3WebsiteConfigurationXml.parse(
                document(INDEX + "<RoutingRules>" + rule.repeat(50) + "</RoutingRules>"));
        AwsException aboveLimit = refusalOf(INDEX + "<RoutingRules>" + rule.repeat(51) + "</RoutingRules>");

        assertEquals(50, atLimit.getRoutingRules().size());
        assertEquals("InvalidRequest", aboveLimit.getErrorCode());
        assertEquals("51 routing rules provided, the number of routing rules in a website configuration is limited"
                + " to 50.", aboveLimit.getMessage());
    }

    private static AwsException refusalOf(String content) {
        return assertThrows(AwsException.class, () -> S3WebsiteConfigurationXml.parse(document(content)));
    }

    private static String document(String content) {
        return "<WebsiteConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" + content
                + "</WebsiteConfiguration>";
    }
}
