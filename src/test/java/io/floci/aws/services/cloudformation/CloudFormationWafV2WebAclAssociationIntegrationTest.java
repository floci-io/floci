package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.WafV2Requests.waf;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * AWS::WAFv2::WebACLAssociation through a stack: Ref is {@code ResourceArn|WebACLArn}, switching the
 * ACL replaces the association without the cleanup of the old pair disassociating the resource,
 * and deleting the stack disassociates it. Every assertion reads WAFv2 back, not only the stack.
 */
@QuarkusTest
class CloudFormationWafV2WebAclAssociationIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void associationFollowsTheTemplateAcrossReplacementAndStackDelete() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-assoc-" + suffix;

        cfn("CreateStack", stackName, template(suffix, "AclA"));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String created = describeStack(stackName)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .extract().asString();
        String poolArn = output(created, "PoolArn");
        String aclAArn = output(created, "AclAArn");
        String aclBArn = output(created, "AclBArn");

        assertEquals(poolArn + "|" + aclAArn, output(created, "AssocRef"));
        webAclForResource(poolArn).body("WebACL.ARN", equalTo(aclAArn));

        cfn("UpdateStack", stackName, template(suffix, "AclB"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        String updated = describeStack(stackName)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("ROLLBACK")))
            .extract().asString();

        assertEquals(poolArn + "|" + aclBArn, output(updated, "AssocRef"));
        // The cleanup deleted the old pair, which must not have disassociated the pool from AclB.
        webAclForResource(poolArn).body("WebACL.ARN", equalTo(aclBArn));
        resourcesForWebAcl(aclAArn).body("ResourceArns", empty());
        resourcesForWebAcl(aclBArn).body("ResourceArns", contains(poolArn));

        cfn("DeleteStack", stackName, null);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);

        webAclForResource(poolArn).body("WebACL", nullValue());
        waf("ListWebACLs", "{\"Scope\":\"REGIONAL\"}")
            .statusCode(200)
            .body("WebACLs.ARN", not(hasItem(aclAArn)))
            .body("WebACLs.ARN", not(hasItem(aclBArn)));
    }

    /** The replaced ACL goes after the association has left it, so it never outlives the update holding the IP set. */
    @Test
    void renamedAssociatedAclLeavesNothingThatBlocksTheStackDelete() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-rename-" + suffix;

        cfn("CreateStack", stackName, renameTemplate(suffix, "acl-" + suffix, "ips-" + suffix));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String created = describeStack(stackName).extract().asString();

        cfn("UpdateStack", stackName, renameTemplate(suffix, "acl-v2-" + suffix, "ips-" + suffix));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        String updated = describeStack(stackName).extract().asString();

        CfnStackWaits.deleteStack(stackName, CFN_AUTH);

        webAcls().body("WebACLs.ARN", not(hasItem(output(created, "AclArn"))))
            .body("WebACLs.ARN", not(hasItem(output(updated, "AclArn"))));
        ipSets().body("IPSets.ARN", not(hasItem(output(created, "IpSetArn"))));
    }

    @Test
    void renamingAnAssociatedAclAndItsIpSetTogetherRemovesBothPredecessors() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "cfn-wafv2-rename-both-" + suffix;

        cfn("CreateStack", stackName, renameTemplate(suffix, "acl-both-" + suffix, "ips-both-" + suffix));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String created = describeStack(stackName).extract().asString();

        cfn("UpdateStack", stackName, renameTemplate(suffix, "acl-both-v2-" + suffix, "ips-both-v2-" + suffix));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        String updated = describeStack(stackName)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("ROLLBACK")))
            .extract().asString();

        webAcls().body("WebACLs.ARN", not(hasItem(output(created, "AclArn"))))
            .body("WebACLs.ARN", hasItem(output(updated, "AclArn")));
        ipSets().body("IPSets.ARN", not(hasItem(output(created, "IpSetArn"))))
            .body("IPSets.ARN", hasItem(output(updated, "IpSetArn")));
        webAclForResource(output(updated, "PoolArn")).body("WebACL.ARN", equalTo(output(updated, "AclArn")));

        CfnStackWaits.deleteStack(stackName, CFN_AUTH);

        webAcls().body("WebACLs.ARN", not(hasItem(output(updated, "AclArn"))));
        ipSets().body("IPSets.ARN", not(hasItem(output(updated, "IpSetArn"))));
    }

    private static String renameTemplate(String suffix, String aclName, String ipSetName) {
        return """
                {
                  "Resources": {
                    "Pool": {
                      "Type": "AWS::Cognito::UserPool",
                      "Properties": {"UserPoolName": "cfn-rename-pool-%1$s"}
                    },
                    "IpSet": {
                      "Type": "AWS::WAFv2::IPSet",
                      "Properties": {
                        "Name": "%3$s",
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
                    },
                    "Assoc": {
                      "Type": "AWS::WAFv2::WebACLAssociation",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Pool", "Arn"]},
                        "WebACLArn": {"Fn::GetAtt": ["Acl", "Arn"]}
                      }
                    }
                  },
                  "Outputs": {
                    "PoolArn": {"Value": {"Fn::GetAtt": ["Pool", "Arn"]}},
                    "AclArn": {"Value": {"Fn::GetAtt": ["Acl", "Arn"]}},
                    "IpSetArn": {"Value": {"Fn::GetAtt": ["IpSet", "Arn"]}}
                  }
                }
                """.formatted(suffix, aclName, ipSetName);
    }

    private ValidatableResponse webAcls() {
        return waf("ListWebACLs", "{\"Scope\":\"REGIONAL\"}").statusCode(200);
    }

    private ValidatableResponse ipSets() {
        return waf("ListIPSets", "{\"Scope\":\"REGIONAL\"}").statusCode(200);
    }

    private static String template(String suffix, String associatedAcl) {
        return """
                {
                  "Resources": {
                    "Pool": {
                      "Type": "AWS::Cognito::UserPool",
                      "Properties": {"UserPoolName": "cfn-assoc-pool-%1$s"}
                    },
                    "AclA": {
                      "Type": "AWS::WAFv2::WebACL",
                      "Properties": {
                        "Name": "cfn-assoc-a-%1$s",
                        "Scope": "REGIONAL",
                        "DefaultAction": {"Allow": {}},
                        "VisibilityConfig": {
                          "SampledRequestsEnabled": false,
                          "CloudWatchMetricsEnabled": false,
                          "MetricName": "cfn-assoc-a-%1$s"
                        }
                      }
                    },
                    "AclB": {
                      "Type": "AWS::WAFv2::WebACL",
                      "Properties": {
                        "Name": "cfn-assoc-b-%1$s",
                        "Scope": "REGIONAL",
                        "DefaultAction": {"Block": {}},
                        "VisibilityConfig": {
                          "SampledRequestsEnabled": false,
                          "CloudWatchMetricsEnabled": false,
                          "MetricName": "cfn-assoc-b-%1$s"
                        }
                      }
                    },
                    "Assoc": {
                      "Type": "AWS::WAFv2::WebACLAssociation",
                      "Properties": {
                        "ResourceArn": {"Fn::GetAtt": ["Pool", "Arn"]},
                        "WebACLArn": {"Fn::GetAtt": ["%2$s", "Arn"]}
                      }
                    }
                  },
                  "Outputs": {
                    "AssocRef": {"Value": {"Ref": "Assoc"}},
                    "PoolArn": {"Value": {"Fn::GetAtt": ["Pool", "Arn"]}},
                    "AclAArn": {"Value": {"Fn::GetAtt": ["AclA", "Arn"]}},
                    "AclBArn": {"Value": {"Fn::GetAtt": ["AclB", "Arn"]}}
                  }
                }
                """.formatted(suffix, associatedAcl);
    }

    private static String output(String describeXml, String key) {
        return XmlPath.from(describeXml).getString("DescribeStacksResponse.DescribeStacksResult.Stacks.member"
                + ".Outputs.member.find { it.OutputKey == '" + key + "' }.OutputValue");
    }

    private void cfn(String action, String stackName, String template) {
        RequestSpecification request = CfnRequests.cfn(action, stackName).header("Authorization", CFN_AUTH);
        if (template != null) {
            request.formParam("TemplateBody", template);
        }
        request.when().post("/").then().statusCode(200);
    }

    private ValidatableResponse describeStack(String stackName) {
        return CfnRequests.cfn("DescribeStacks", stackName)
            .header("Authorization", CFN_AUTH)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private ValidatableResponse webAclForResource(String resourceArn) {
        return waf("GetWebACLForResource", "{\"ResourceArn\":\"" + resourceArn + "\"}").statusCode(200);
    }

    private ValidatableResponse resourcesForWebAcl(String webAclArn) {
        return waf("ListResourcesForWebACL",
                "{\"WebACLArn\":\"" + webAclArn + "\",\"ResourceType\":\"COGNITO_USER_POOL\"}").statusCode(200);
    }
}
