package io.floci.aws.testing;

import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;

import static io.restassured.RestAssured.given;

public final class WafV2Requests {
    private WafV2Requests() {}

    public static ValidatableResponse waf(String action, String body) {
        return send(request(action, body));
    }

    /** As above, signed for {@code region}, so the call runs there. */
    public static ValidatableResponse waf(String action, String region, String body) {
        return send(request(action, body).header("Authorization", EnforcementFixtures.auth("AKID", region, "wafv2")));
    }

    /** As the first, sent as {@code caller}, a request that is signed. */
    public static ValidatableResponse waf(RequestSpecification caller, String action, String body) {
        return send(request(caller, action, body));
    }

    public static ValidatableResponse listIpSets() {
        return waf("ListIPSets", "{\"Scope\":\"REGIONAL\"}").statusCode(200);
    }

    /** The {@code IpSet} and {@code Acl} template resources, where the ACL's one rule blocks the IP set. */
    public static String ipSetAndBlockingWebAclResources(String ipSetName, String webAclName) {
        return """
                "IpSet": {
                  "Type": "AWS::WAFv2::IPSet",
                  "Properties": {
                    "Name": "%1$s",
                    "Scope": "REGIONAL",
                    "IPAddressVersion": "IPV4",
                    "Addresses": ["192.0.2.1/32"]
                  }
                },
                "Acl": {
                  "Type": "AWS::WAFv2::WebACL",
                  "Properties": {
                    "Name": "%2$s",
                    "Scope": "REGIONAL",
                    "DefaultAction": {"Allow": {}},
                    "VisibilityConfig": {
                      "SampledRequestsEnabled": false,
                      "CloudWatchMetricsEnabled": false,
                      "MetricName": "%2$s"
                    },
                    "Rules": [{
                      "Name": "blocked",
                      "Priority": 0,
                      "Action": {"Block": {}},
                      "Statement": {"IPSetReferenceStatement": {"Arn": {"Fn::GetAtt": ["IpSet", "Arn"]}}},
                      "VisibilityConfig": {
                        "SampledRequestsEnabled": false,
                        "CloudWatchMetricsEnabled": false,
                        "MetricName": "blocked"
                      }
                    }]
                  }
                }""".formatted(ipSetName, webAclName);
    }

    private static RequestSpecification request(String action, String body) {
        return request(given(), action, body);
    }

    private static RequestSpecification request(RequestSpecification caller, String action, String body) {
        return caller
            .contentType("application/x-amz-json-1.1")
            .header("X-Amz-Target", "AWSWAF_20190729." + action)
            .body(body);
    }

    private static ValidatableResponse send(RequestSpecification request) {
        return request
        .when()
            .post("/")
        .then();
    }
}
