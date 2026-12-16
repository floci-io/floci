package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EcrRegistryWarmup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UpdateStack must leave an unchanged resource alone, whatever its type.
 *
 * <p>The update engine skips resources outside the change set. Re-provisioning an unchanged
 * resource could collide with its existing name (rolling the stack back), or quietly mint a new
 * physical id, orphaning everything that referenced the old one.
 * Each case here builds a stack holding one resource plus a throwaway queue, updates only the
 * queue, and asserts both that the stack reached UPDATE_COMPLETE and that the untouched resource
 * kept its physical id.
 *
 * <p>Regression cover for "CloudFormation update recreates unchanged named resources"
 * (floci-io/floci#2134).
 *
 * <p>The other side of the same loop is covered too: a resource the update adds is created, not
 * updated, so it reports CREATE_* events and status like AWS does.
 */
@QuarkusTest
class CfnUnchangedResourceUpdateIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260808/us-west-2/cloudformation/aws4_request";
    private static final String SQS_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260808/us-west-2/sqs/aws4_request";

    private static String stackWith(String namedResourceJson, String queueName) {
        return """
                {
                  "Resources": {
                    %s,
                    "ChurnQueue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s"}
                    }
                  }
                }
                """.formatted(namedResourceJson, queueName);
    }

    /**
     * Pulls the PhysicalResourceId of one logical resource out of a DescribeStackResources body.
     * The member ordering is not guaranteed, so pick the member by its LogicalResourceId rather
     * than by position.
     */
    private static String physicalIdOf(String describeBody, String logicalId) {
        return XmlParser.extractGroups(describeBody, "member").stream()
                .filter(member -> logicalId.equals(member.get("LogicalResourceId")))
                .map(member -> member.get("PhysicalResourceId"))
                .findFirst()
                .orElse(null);
    }

    private String namedPhysicalId(String stackName) {
        String body = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStackResources").formParam("StackName", stackName)
            .when().post("/").then().statusCode(200)
            .extract().body().asString();
        return physicalIdOf(body, "Named");
    }

    private String queueAttribute(String queueUrl, String attributeName) {
        String body = given()
                .header("Authorization", SQS_AUTH)
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "GetQueueAttributes")
                .formParam("QueueUrl", queueUrl)
                .formParam("AttributeName.1", attributeName)
            .when().post("/").then().statusCode(200)
                .extract().body().asString();
        return XmlParser.extractPairs(body, "Attribute", "Name", "Value").get(attributeName);
    }

    private void deleteStack(String stackName) {
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DeleteStack").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stackName, CFN_AUTH);
    }

    /**
     * Creates the stack, updates it with only the churn queue renamed, then asserts both that the
     * update completed and that the untouched resource kept its physical id. The second assertion
     * is the load-bearing one: a provisioner that re-creates the resource under a fresh id can
     * still report UPDATE_COMPLETE while silently orphaning whatever referenced the old id.
     */
    private void assertUnchangedResourceSurvivesUpdate(String label, String namedResourceJson) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-" + label + "-" + suffix;
        String body = namedResourceJson.replace("SUFFIX", suffix);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", stackWith(body, "probe-q-a-" + suffix))
        .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        String before = namedPhysicalId(stackName);
        assertNotNull(before, "no PhysicalResourceId for Named after create");

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", stackWith(body, "probe-q-b-" + suffix))
        .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("ROLLBACK")));

        assertEquals(before, namedPhysicalId(stackName),
                label + ": unchanged resource was re-created under a new physical id");
    }

    private static final String EC2_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260808/us-west-2/ec2/aws4_request";

    /** Runs create-then-update and hands back the Named physical id before and after. */
    private String[] createThenUpdate(String label, String createBody, String updateBody) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-" + label + "-" + suffix;

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", stackWith(createBody.replace("SUFFIX", suffix), "probe-q-a-" + suffix))
        .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        String before = namedPhysicalId(stackName);
        assertNotNull(before, "no PhysicalResourceId for Named after create");

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", stackWith(updateBody.replace("SUFFIX", suffix), "probe-q-b-" + suffix))
        .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
            .body(not(containsString("ROLLBACK")));

        return new String[] {before, namedPhysicalId(stackName)};
    }

    private static final String SG_WITH_INGRESS = """
            "Named": {
              "Type": "AWS::EC2::SecurityGroup",
              "Properties": {
                "GroupName": "probe-sg-SUFFIX",
                "GroupDescription": "probe DESCRIPTION",
                "SecurityGroupIngress": [
                  {"IpProtocol": "tcp", "FromPort": 22, "ToPort": 22, "CidrIp": "10.0.0.0/8"}
                ]
              }
            }""";

    /**
     * A group can carry rules from standalone AWS::EC2::SecurityGroupIngress resources as well as
     * its own inline ones. Reconciling the inline set by clearing the group first would revoke
     * those too, so a stack update unrelated to them would silently close their ports.
     */
    @Test
    void anUpdateLeavesRulesOwnedByStandaloneResourcesAlone() {
        String body = """
                "Named": {
                  "Type": "AWS::EC2::SecurityGroup",
                  "Properties": {
                    "GroupName": "probe-sg-mixed-SUFFIX",
                    "GroupDescription": "probe mixed",
                    "SecurityGroupIngress": [
                      {"IpProtocol": "tcp", "FromPort": 22, "ToPort": 22, "CidrIp": "10.0.0.0/8"}
                    ]
                  }
                },
                "ExtraRule": {
                  "Type": "AWS::EC2::SecurityGroupIngress",
                  "Properties": {
                    "GroupId": {"Ref": "Named"},
                    "IpProtocol": "tcp",
                    "FromPort": 8080,
                    "ToPort": 8080,
                    "CidrIp": "10.9.0.0/16"
                  }
                }""";
        String[] ids = createThenUpdate("sg-mixed", body, body);
        assertEquals(ids[0], ids[1], "unchanged security group was re-created under a new physical id");

        String described = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", EC2_AUTH)
                .formParam("Action", "DescribeSecurityGroups").formParam("GroupId.1", ids[1])
            .when().post("/").then().statusCode(200)
            .extract().body().asString();

        assertEquals(1, described.split("<fromPort>22</fromPort>", -1).length - 1,
                "inline rule should appear exactly once after an update");
        assertEquals(1, described.split("<fromPort>8080</fromPort>", -1).length - 1,
                "the standalone resource's rule was revoked by the inline reconciliation");
    }

    /**
     * AuthorizeSecurityGroupIngress appends without a duplicate check, so re-running provision on a
     * reused group stacks another copy of every inline rule on each update. Retaining the group id
     * is not enough on its own: the group has to still describe the rules the template declares,
     * once each.
     */
    @Test
    void securityGroupInlineRulesAreNotDuplicatedByAnUpdate() {
        String body = SG_WITH_INGRESS.replace("DESCRIPTION", "stable");
        String[] ids = createThenUpdate("sg-rules", body, body);
        assertEquals(ids[0], ids[1], "unchanged security group was re-created under a new physical id");

        String described = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", EC2_AUTH)
                .formParam("Action", "DescribeSecurityGroups").formParam("GroupId.1", ids[1])
            .when().post("/").then().statusCode(200)
            .extract().body().asString();

        int occurrences = described.split("<fromPort>22</fromPort>", -1).length - 1;
        assertEquals(1, occurrences,
                "inline ingress rule appears " + occurrences + " times after one update; "
                        + "provision re-authorized it on the reused group");
    }

    /**
     * EC2 stores a rule CIDR in canonical form, so a template spelling it with host bits set
     * ("10.0.0.5/8") no longer matches the stored "10.0.0.0/8" verbatim. The update has to see the
     * rule as present rather than re-authorize it, which EC2 now rejects as a duplicate.
     */
    @Test
    void aNonCanonicalInlineCidrSurvivesAnUnchangedUpdate() {
        String body = SG_WITH_INGRESS.replace("DESCRIPTION", "noncanonical")
                .replace("probe-sg-SUFFIX", "probe-sg-nc-SUFFIX")
                .replace("\"10.0.0.0/8\"", "\"10.0.0.5/8\"");
        // A tag added in the update makes the group changed, so the update reaches the rule comparison.
        String updated = body.replace("\"SecurityGroupIngress\": [",
                "\"Tags\": [{\"Key\": \"t\", \"Value\": \"v\"}], \"SecurityGroupIngress\": [");
        String[] ids = createThenUpdate("sg-noncanonical", body, updated);
        assertEquals(ids[0], ids[1], "unchanged security group was re-created under a new physical id");

        String described = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", EC2_AUTH)
                .formParam("Action", "DescribeSecurityGroups").formParam("GroupId.1", ids[1])
            .when().post("/").then().statusCode(200)
            .extract().body().asString();
        assertEquals(1, described.split("<cidrIp>10.0.0.0/8</cidrIp>", -1).length - 1, described);
    }

    /**
     * A rule naming its peer through SourceSecurityGroupName is the case the CidrIp rules above
     * cannot reach. Ec2Service resolves the name to a group id as it records the rule, while the
     * declaration the template hands back on the next update still carries only the name, so
     * comparing the two forms directly finds no match and re-authorizes the rule every time.
     *
     * <p>DependsOn is load-bearing: the peer has to exist when the rule is first authorized, or
     * the stored pair keeps the unresolved name and both sides agree for the wrong reason.
     */
    @Test
    void aRuleNamingItsPeerByNameIsNotDuplicatedByAnUpdate() {
        String body = """
                "Peer": {
                  "Type": "AWS::EC2::SecurityGroup",
                  "Properties": {
                    "GroupName": "probe-sg-peer-SUFFIX",
                    "GroupDescription": "probe peer"
                  }
                },
                "Named": {
                  "Type": "AWS::EC2::SecurityGroup",
                  "DependsOn": "Peer",
                  "Properties": {
                    "GroupName": "probe-sg-byname-SUFFIX",
                    "GroupDescription": "probe by name",
                    "SecurityGroupIngress": [
                      {"IpProtocol": "tcp", "FromPort": 5432, "ToPort": 5432,
                       "SourceSecurityGroupName": "probe-sg-peer-SUFFIX"}
                    ]
                  }
                }""";
        String[] ids = createThenUpdate("sg-byname", body, body);
        assertEquals(ids[0], ids[1], "unchanged security group was re-created under a new physical id");

        String described = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", EC2_AUTH)
                .formParam("Action", "DescribeSecurityGroups").formParam("GroupId.1", ids[1])
            .when().post("/").then().statusCode(200)
            .extract().body().asString();

        int occurrences = described.split("<fromPort>5432</fromPort>", -1).length - 1;
        assertEquals(1, occurrences,
                "name-based ingress rule appears " + occurrences + " times after one update; "
                        + "the stored peer is keyed by id and the declared one by name");
    }

    @Test
    void logGroup() {
        assertUnchangedResourceSurvivesUpdate("loggroup", """
                "Named": {
                  "Type": "AWS::Logs::LogGroup",
                  "Properties": {"LogGroupName": "/probe/log-SUFFIX"}
                }""");
    }

    @Test
    void snsTopic() {
        assertUnchangedResourceSurvivesUpdate("sns", """
                "Named": {
                  "Type": "AWS::SNS::Topic",
                  "Properties": {"TopicName": "probe-topic-SUFFIX"}
                }""");
    }

    @Test
    void sqsQueue() {
        assertUnchangedResourceSurvivesUpdate("sqs", """
                "Named": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {"QueueName": "probe-queue-SUFFIX"}
                }""");
    }

    @Test
    void updatesAResourceWhenItsReferencedQueueIsReplaced() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-sqs-redrive-" + suffix;
        String oldDeadLetterName = "probe-dlq-old-" + suffix;
        String newDeadLetterName = "probe-dlq-new-" + suffix;
        String mainQueueName = "probe-main-" + suffix;
        String initialTemplate = redriveTemplate(oldDeadLetterName, mainQueueName);
        String updatedTemplate = redriveTemplate(newDeadLetterName, mainQueueName);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", initialTemplate)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        String beforeXml = given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResources").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).extract().body().asString();
        String oldDeadLetterUrl = physicalIdOf(beforeXml, "DeadLetterQueue");
        String mainQueueUrl = physicalIdOf(beforeXml, "MainQueue");
        String oldDeadLetterArn = queueAttribute(oldDeadLetterUrl, "QueueArn");
        assertTrue(queueAttribute(mainQueueUrl, "RedrivePolicy").contains(oldDeadLetterArn));

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", updatedTemplate)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"));

        String afterXml = given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStackResources").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).extract().body().asString();
        String newDeadLetterUrl = physicalIdOf(afterXml, "DeadLetterQueue");
        String newDeadLetterArn = queueAttribute(newDeadLetterUrl, "QueueArn");
        assertNotEquals(oldDeadLetterArn, newDeadLetterArn);
        assertTrue(queueAttribute(mainQueueUrl, "RedrivePolicy").contains(newDeadLetterArn));

        deleteStack(stackName);
    }

    @Test
    void changeSetIncludesDependentQueueWhenReferencedQueueIsReplaced() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-sqs-cs-" + suffix;
        String changeSetName = "cs-" + suffix;
        String oldDeadLetterName = "probe-dlq-old-" + suffix;
        String newDeadLetterName = "probe-dlq-new-" + suffix;
        String mainQueueName = "probe-main-" + suffix;
        String initialTemplate = redriveTemplate(oldDeadLetterName, mainQueueName);
        String updatedTemplate = redriveTemplate(newDeadLetterName, mainQueueName);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", initialTemplate)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", changeSetName)
            .formParam("ChangeSetType", "UPDATE")
            .formParam("TemplateBody", updatedTemplate)
        .when().post("/").then().statusCode(200);

        String describeXml = given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeChangeSet").formParam("StackName", stackName)
            .formParam("ChangeSetName", changeSetName)
        .when().post("/").then().statusCode(200).extract().body().asString();

        assertTrue(describeXml.contains("<LogicalResourceId>DeadLetterQueue</LogicalResourceId>"));
        assertTrue(describeXml.contains("<LogicalResourceId>MainQueue</LogicalResourceId>"));
        assertTrue(describeXml.contains("<Replacement>True</Replacement>"));

        deleteStack(stackName);
    }

    @Test
    void unchangedBucketRetainsCorsWhenReferencedLogGroupUpdatesInPlace() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-s3-cors-" + suffix;
        String bucketName = "probe-bucket-cors-" + suffix;
        String logGroupName = "/cfn/log-group-" + suffix;
        String initialTemplate = """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {"LogGroupName": "%s", "RetentionInDays": 7}
                    },
                    "Bucket": {
                      "Type": "AWS::S3::Bucket",
                      "Properties": {
                        "BucketName": "%s",
                        "Tags": [{"Key": "LogGroupRef", "Value": {"Ref": "LogGroup"}}]
                      }
                    }
                  }
                }
                """.formatted(logGroupName, bucketName);
        String updatedTemplate = """
                {
                  "Resources": {
                    "LogGroup": {
                      "Type": "AWS::Logs::LogGroup",
                      "Properties": {"LogGroupName": "%s", "RetentionInDays": 14}
                    },
                    "Bucket": {
                      "Type": "AWS::S3::Bucket",
                      "Properties": {
                        "BucketName": "%s",
                        "Tags": [{"Key": "LogGroupRef", "Value": {"Ref": "LogGroup"}}]
                      }
                    }
                  }
                }
                """.formatted(logGroupName, bucketName);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", initialTemplate)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        String corsXml = """
                <CORSConfiguration xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                  <CORSRule>
                    <AllowedOrigin>http://example.com</AllowedOrigin>
                    <AllowedMethod>GET</AllowedMethod>
                  </CORSRule>
                </CORSConfiguration>
                """;
        given().contentType("application/xml").body(corsXml)
        .when().put("/" + bucketName + "?cors")
        .then().statusCode(200);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", updatedTemplate)
        .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
        .when().post("/").then().statusCode(200).body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"));

        given()
        .when().get("/" + bucketName + "?cors")
        .then().statusCode(200)
            .body(containsString("http://example.com"));

        deleteStack(stackName);
    }

    private static String redriveTemplate(String deadLetterQueueName, String mainQueueName) {
        return """
                {
                  "Resources": {
                    "DeadLetterQueue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s"}
                    },
                    "MainQueue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {
                        "QueueName": "%s",
                        "RedrivePolicy": {
                          "deadLetterTargetArn": {"Fn::GetAtt": ["DeadLetterQueue", "Arn"]},
                          "maxReceiveCount": 3
                        }
                      }
                    }
                  }
                }
                """.formatted(deadLetterQueueName, mainQueueName);
    }

    @Test
    void ecrRepository() {
        EcrRegistryWarmup.warm();
        assertUnchangedResourceSurvivesUpdate("ecr", """
                "Named": {
                  "Type": "AWS::ECR::Repository",
                  "Properties": {"RepositoryName": "probe-repo-SUFFIX"}
                }""");
    }

    @Test
    void kmsAlias() {
        assertUnchangedResourceSurvivesUpdate("kms", """
                "Key": {"Type": "AWS::KMS::Key", "Properties": {}},
                "Named": {
                  "Type": "AWS::KMS::Alias",
                  "Properties": {"AliasName": "alias/probe-SUFFIX", "TargetKeyId": {"Ref": "Key"}}
                }""");
    }

    @Test
    void kinesisStream() {
        assertUnchangedResourceSurvivesUpdate("kinesis", """
                "Named": {
                  "Type": "AWS::Kinesis::Stream",
                  "Properties": {"Name": "probe-stream-SUFFIX", "ShardCount": 1}
                }""");
    }

    @Test
    void securityGroup() {
        assertUnchangedResourceSurvivesUpdate("sg", """
                "Vpc": {
                  "Type": "AWS::EC2::VPC",
                  "Properties": {"CidrBlock": "10.99.0.0/16"}
                },
                "Named": {
                  "Type": "AWS::EC2::SecurityGroup",
                  "Properties": {
                    "GroupName": "probe-sg-SUFFIX",
                    "GroupDescription": "probe",
                    "VpcId": {"Ref": "Vpc"}
                  }
                }""");
    }

    @Test
    void vpc() {
        assertUnchangedResourceSurvivesUpdate("vpc", """
                "Named": {
                  "Type": "AWS::EC2::VPC",
                  "Properties": {"CidrBlock": "10.98.0.0/16"}
                }""");
    }

    @Test
    void s3Bucket() {
        assertUnchangedResourceSurvivesUpdate("s3", """
                "Named": {
                  "Type": "AWS::S3::Bucket",
                  "Properties": {"BucketName": "probe-bucket-SUFFIX"}
                }""");
    }

    @Test
    void outputsOnlyUpdate_skipsUnchangedResources() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-outputs-only-" + suffix;
        String queueName = "probe-q-" + suffix;
        String initialTemplate = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s"}
                    }
                  }
                }
                """.formatted(queueName);
        String updatedTemplate = """
                {
                  "Resources": {
                    "Queue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s"}
                    }
                  },
                  "Outputs": {
                    "QueueArn": {"Value": "static-output"}
                  }
                }
                """.formatted(queueName);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "CreateStack").formParam("StackName", stackName)
                .formParam("TemplateBody", initialTemplate)
                .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
                .when().post("/").then().statusCode(200)
                .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "UpdateStack").formParam("StackName", stackName)
                .formParam("TemplateBody", updatedTemplate)
                .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
                .when().post("/").then().statusCode(200)
                .body(containsString("<StackStatus>UPDATE_COMPLETE</StackStatus>"))
                .body(containsString("<OutputKey>QueueArn</OutputKey>"));

        // Queue was unchanged, so it should have only CREATE_IN_PROGRESS / CREATE_COMPLETE events,
        // never UPDATE_IN_PROGRESS or UPDATE_COMPLETE.
        String events = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStackEvents").formParam("StackName", stackName)
                .when().post("/").then().statusCode(200)
                .extract().body().asString();
        List<String> queueStatuses = XmlParser.extractGroups(events, "member").stream()
                .filter(member -> "Queue".equals(member.get("LogicalResourceId")))
                .map(member -> member.get("ResourceStatus"))
                .toList();
        assertTrue(queueStatuses.contains("CREATE_COMPLETE"));
        assertFalse(queueStatuses.contains("UPDATE_IN_PROGRESS"));
        assertFalse(queueStatuses.contains("UPDATE_COMPLETE"));

        deleteStack(stackName);
    }

    /**
     * A resource an update adds is created, not updated: AWS reports only CREATE_IN_PROGRESS and
     * CREATE_COMPLETE for it, and DescribeStackResource shows it CREATE_COMPLETE.
     */
    @Test
    void anUpdateThatAddsAQueueReportsOnlyCreateEventsForIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-added-queue-" + suffix;
        String added = """
                "Added": {
                  "Type": "AWS::SQS::Queue",
                  "Properties": {"QueueName": "probe-added-%s"}
                }""".formatted(suffix);

        createStack(stackName, queueStackWith("probe-kept-" + suffix, null));
        updateStack(stackName, queueStackWith("probe-kept-" + suffix, added));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName, CFN_AUTH).status());

        assertEquals(List.of("CREATE_IN_PROGRESS", "CREATE_COMPLETE"),
                resourceStatusesOldestFirst(stackName, "Added"));
        assertEquals("CREATE_COMPLETE", describedResourceStatus(stackName, "Added"));

        deleteStack(stackName);
    }

    /**
     * An added resource that fails reports CREATE_FAILED, as AWS does, and the update still rolls
     * back over the live stack. A nested stack with no TemplateURL is the resource that fails.
     */
    @Test
    void anUpdateThatAddsAFailingResourceReportsCreateFailedAndRollsBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-added-broken-" + suffix;
        String added = """
                "Broken": {"Type": "AWS::CloudFormation::Stack", "Properties": {}}""";

        createStack(stackName, queueStackWith("probe-kept-" + suffix, null));
        updateStack(stackName, queueStackWith("probe-kept-" + suffix, added));
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName, CFN_AUTH);
        assertEquals("UPDATE_ROLLBACK_COMPLETE", state.status(), state.reason());

        List<String> statuses = resourceStatusesOldestFirst(stackName, "Broken");
        assertEquals(List.of("CREATE_IN_PROGRESS", "CREATE_FAILED"), statuses.subList(0, 2), statuses.toString());
        assertTrue(statuses.stream().noneMatch(status -> status.startsWith("UPDATE_")), statuses.toString());

        deleteStack(stackName);
    }

    /** A nested stack an update adds is created too, so the parent reports CREATE_* for it. */
    @Test
    void anUpdateThatAddsANestedStackReportsCreateEventsForIt() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-added-nested-" + suffix;
        String bucket = "probe-added-nested-" + suffix;
        String childTemplate = """
                {
                  "Resources": {
                    "ChildQueue": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "probe-child-%s"}
                    }
                  }
                }
                """.formatted(suffix);
        given().when().put("/" + bucket).then().statusCode(200);
        given().contentType("application/json").body(childTemplate)
            .when().put("/" + bucket + "/child.json").then().statusCode(200);
        String added = """
                "Child": {
                  "Type": "AWS::CloudFormation::Stack",
                  "Properties": {"TemplateURL": "http://localhost/%s/child.json"}
                }""".formatted(bucket);

        createStack(stackName, queueStackWith("probe-kept-" + suffix, null));
        updateStack(stackName, queueStackWith("probe-kept-" + suffix, added));
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stackName, CFN_AUTH);
        assertEquals("UPDATE_COMPLETE", state.status(), state.reason());

        assertEquals(List.of("CREATE_IN_PROGRESS", "CREATE_COMPLETE"),
                resourceStatusesOldestFirst(stackName, "Child"));
        assertEquals("CREATE_COMPLETE", describedResourceStatus(stackName, "Child"));

        deleteStack(stackName);
    }

    /** A stack of one queue, plus the resource an update adds when {@code addedResourceJson} is set. */
    private static String queueStackWith(String queueName, String addedResourceJson) {
        return """
                {
                  "Resources": {
                    "Kept": {
                      "Type": "AWS::SQS::Queue",
                      "Properties": {"QueueName": "%s"}
                    }%s
                  }
                }
                """.formatted(queueName, addedResourceJson == null ? "" : ",\n" + addedResourceJson);
    }

    private void createStack(String stackName, String templateBody) {
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", templateBody)
        .when().post("/").then().statusCode(200);
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stackName, CFN_AUTH).status());
    }

    private void updateStack(String stackName, String templateBody) {
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
            .formParam("Action", "UpdateStack").formParam("StackName", stackName)
            .formParam("TemplateBody", templateBody)
        .when().post("/").then().statusCode(200);
    }

    /** DescribeStackEvents lists the newest event first; this returns one resource's statuses oldest first. */
    private List<String> resourceStatusesOldestFirst(String stackName, String logicalId) {
        String body = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStackEvents").formParam("StackName", stackName)
            .when().post("/").then().statusCode(200)
            .extract().body().asString();
        List<String> statuses = new ArrayList<>(XmlParser.extractGroups(body, "member").stream()
                .filter(member -> logicalId.equals(member.get("LogicalResourceId")))
                .map(member -> member.get("ResourceStatus"))
                .toList());
        Collections.reverse(statuses);
        return statuses;
    }

    private String describedResourceStatus(String stackName, String logicalId) {
        String body = given()
                .contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStackResource").formParam("StackName", stackName)
                .formParam("LogicalResourceId", logicalId)
            .when().post("/").then().statusCode(200)
            .extract().body().asString();
        return XmlParser.extractFirst(body, "ResourceStatus", null);
    }

    @Test
    void createChangeSet_updateRestApiAndUserPoolRename_reportsReplacementFalse() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackName = "probe-cs-rename-" + suffix;
        String changeSetName = "cs-rename-" + suffix;

        String initialTemplate = """
                {
                  "Resources": {
                    "Api": {
                      "Type": "AWS::ApiGateway::RestApi",
                      "Properties": {"Name": "api-initial-%s"}
                    },
                    "Pool": {
                      "Type": "AWS::Cognito::UserPool",
                      "Properties": {"UserPoolName": "pool-initial-%s"}
                    }
                  }
                }
                """.formatted(suffix, suffix);

        String updatedTemplate = """
                {
                  "Resources": {
                    "Api": {
                      "Type": "AWS::ApiGateway::RestApi",
                      "Properties": {"Name": "api-renamed-%s"}
                    },
                    "Pool": {
                      "Type": "AWS::Cognito::UserPool",
                      "Properties": {"UserPoolName": "pool-renamed-%s"}
                    }
                  }
                }
                """.formatted(suffix, suffix);

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "CreateStack").formParam("StackName", stackName)
                .formParam("TemplateBody", initialTemplate)
                .when().post("/").then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", CFN_AUTH);
        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeStacks").formParam("StackName", stackName)
                .when().post("/").then().statusCode(200)
                .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));

        given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "CreateChangeSet")
                .formParam("StackName", stackName)
                .formParam("ChangeSetName", changeSetName)
                .formParam("ChangeSetType", "UPDATE")
                .formParam("TemplateBody", updatedTemplate)
                .when().post("/").then().statusCode(200);

        String desc = given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                .formParam("Action", "DescribeChangeSet")
                .formParam("StackName", stackName)
                .formParam("ChangeSetName", changeSetName)
                .when().post("/").then().statusCode(200)
                .extract().body().asString();

        List<Map<String, String>> members = XmlParser.extractGroups(desc, "ResourceChange");
        Map<String, String> apiChange = members.stream()
                .filter(m -> "Api".equals(m.get("LogicalResourceId")))
                .findFirst()
                .orElseThrow();
        assertEquals("Modify", apiChange.get("Action"));
        assertEquals("False", apiChange.get("Replacement"));

        Map<String, String> poolChange = members.stream()
                .filter(m -> "Pool".equals(m.get("LogicalResourceId")))
                .findFirst()
                .orElseThrow();
        assertEquals("Modify", poolChange.get("Action"));
        assertEquals("False", poolChange.get("Replacement"));

        deleteStack(stackName);
    }
}
