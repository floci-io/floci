package io.floci.aws.services.route53;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * Route 53 refuses a request whose XML is cut off, and changes nothing. Each body lacks only its closing root tag, so
 * every member in it could be read before the parse error.
 */
@QuarkusTest
class Route53CutOffXmlBodyIntegrationTest {

    private static final String API = "/2013-04-01/";
    private static final String HEALTH_CHECK = "<%1$sHealthCheckRequest><CallerReference>%2$s</CallerReference>"
            + "<HealthCheckConfig><Type>TCP</Type><IPAddress>192.0.2.1</IPAddress><Port>%3$d</Port></HealthCheckConfig>"
            + "</%1$sHealthCheckRequest>";

    /** Every operation that takes an XML body refuses one that is cut off before it looks for what the request names. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "delegationset, CreateReusableDelegationSetRequest",
            "hostedzone, CreateHostedZoneRequest",
            "hostedzone/Z0, UpdateHostedZoneCommentRequest",
            "hostedzone/Z0/associatevpc, AssociateVPCWithHostedZoneRequest",
            "hostedzone/Z0/disassociatevpc, DisassociateVPCFromHostedZoneRequest",
            "hostedzone/Z0/authorizevpcassociation, CreateVPCAssociationAuthorizationRequest",
            "hostedzone/Z0/deauthorizevpcassociation, DeleteVPCAssociationAuthorizationRequest",
            "hostedzone/Z0/rrset, ChangeResourceRecordSetsRequest",
            "healthcheck, CreateHealthCheckRequest",
            "healthcheck/none, UpdateHealthCheckRequest",
            "cidrcollection, CreateCidrCollectionRequest",
            "cidrcollection/none, ChangeCidrCollectionRequest",
            "tags/hostedzone, ListTagsForResourcesRequest",
            "tags/hostedzone/Z0, ChangeTagsForResourceRequest"})
    void aCutOffBodyIsRefused(String path, String root) {
        assertRefused(post(path, "<" + root + "><Name>cut-off.example.</Name>"
                + "<CallerReference>cut-off</CallerReference>"));
    }

    @Test
    void aCutOffCreateMakesNoHostedZone() {
        String name = "cut-off-" + UUID.randomUUID() + ".example.";
        assertRefused(post("hostedzone", "<CreateHostedZoneRequest><Name>" + name + "</Name><CallerReference>" + name
                + "</CallerReference>"));
        given().queryParam("dnsname", name).get(API + "hostedzonesbyname").then().statusCode(200)
                .body(not(containsString("<Name>" + name + "</Name>")));
    }

    @Test
    void aCutOffRequestKeepsTheHostedZonesComment() {
        String name = "cut-off-" + UUID.randomUUID() + ".example.";
        Response created = post("hostedzone", "<CreateHostedZoneRequest><Name>" + name + "</Name><CallerReference>"
                + name + "</CallerReference><HostedZoneConfig><Comment>original</Comment></HostedZoneConfig>"
                + "</CreateHostedZoneRequest>");
        created.then().statusCode(201);
        String zone = created.xmlPath().getString("CreateHostedZoneResponse.HostedZone.Id").replace("/hostedzone/", "");

        assertRefused(post("hostedzone/" + zone, "<UpdateHostedZoneCommentRequest><Comment>changed</Comment>"));

        given().get(API + "hostedzone/" + zone).then().statusCode(200)
                .body(containsString("<Comment>original</Comment>"));
    }

    @Test
    void aCutOffRequestLeavesTheHealthCheckAsItWas() {
        String reference = UUID.randomUUID().toString();
        String cut = HEALTH_CHECK.formatted("Create", reference, 80);
        assertRefused(post("healthcheck", cutOff(cut)));

        Response created = post("healthcheck", cut);
        created.then().statusCode(201);
        String id = created.xmlPath().getString("CreateHealthCheckResponse.HealthCheck.Id");
        assertRefused(post("healthcheck/" + id, cutOff(HEALTH_CHECK.formatted("Update", reference, 81))));

        given().get(API + "healthcheck/" + id).then().statusCode(200).body(containsString("<Port>80</Port>"));
    }

    private static Response post(String path, String body) {
        return given().contentType("application/xml").body(body).post(API + path);
    }

    private static void assertRefused(Response response) {
        response.then().statusCode(400).body(containsString("<Code>InvalidInput</Code>"));
    }

    private static String cutOff(String xml) {
        return xml.substring(0, xml.lastIndexOf("</"));
    }
}
