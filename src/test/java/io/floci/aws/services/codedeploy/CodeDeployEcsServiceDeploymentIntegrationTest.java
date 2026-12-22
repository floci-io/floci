package io.floci.aws.services.codedeploy;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * A blue/green deployment of an ECS service that uses the {@code CODE_DEPLOY} deployment controller
 * starts the replacement task set's tasks, and moves the service onto them. The service's first task
 * set is started by the service scheduler, so only a deployment after it shows the task set a deployment
 * creates running tasks of its own.
 */
@QuarkusTest
class CodeDeployEcsServiceDeploymentIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String ELBV2_CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final String ECS = "AmazonEC2ContainerServiceV20141113.";
    private static final String CLUSTER = "bg2-cluster";
    private static final String SERVICE = "bg2-service";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theReplacementTaskSetRunsItsTasksAndTheServiceMovesOntoThem() {
        String blueTargetGroup = createTargetGroup("bg2-blue-tg");
        String greenTargetGroup = createTargetGroup("bg2-green-tg");
        String listenerArn = createListener(blueTargetGroup);

        ecs("CreateCluster", "{\"clusterName\":\"" + CLUSTER + "\"}");
        registerTaskDefinition("nginx:1");
        registerTaskDefinition("nginx:2");
        ecs("CreateService", """
                {"cluster":"%s","serviceName":"%s","taskDefinition":"bg2-task:1","desiredCount":2,
                 "launchType":"FARGATE",
                 "networkConfiguration":{"awsvpcConfiguration":{"subnets":["%s"]}},
                 "loadBalancers":[{"targetGroupArn":"%s","containerName":"app","containerPort":80}],
                 "deploymentController":{"type":"CODE_DEPLOY"}}
                """.formatted(CLUSTER, SERVICE, Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"),
                blueTargetGroup));
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                describeService().then().body("services[0].runningCount", equalTo(2)));

        createDeploymentGroup(listenerArn);

        deployAndAwait("bg2-task:2");
        assertListenerForwardsTo(listenerArn, greenTargetGroup);
        deployAndAwait("bg2-task:1");
        assertListenerForwardsTo(listenerArn, blueTargetGroup);
    }

    private static void deployAndAwait(String taskDefinition) {
        String deploymentId = deploy(taskDefinition);
        CodeDeployTestWaits.awaitTerminal(deploymentId, Duration.ofSeconds(60))
                .then().body("deploymentInfo.status", equalTo("Succeeded"));
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                describeService().then()
                        .body("services[0].taskDefinition", endsWith(taskDefinition))
                        .body("services[0].taskSets", hasSize(1))
                        .body("services[0].taskSets[0].status", equalTo("PRIMARY"))
                        .body("services[0].taskSets[0].taskDefinition", endsWith(taskDefinition))
                        .body("services[0].taskSets[0].computedDesiredCount", equalTo(2))
                        .body("services[0].taskSets[0].runningCount", equalTo(2))
                        .body("services[0].taskSets[0].stabilityStatus", equalTo("STEADY_STATE"))
                        .body("services[0].runningCount", equalTo(2)));
    }

    private static void assertListenerForwardsTo(String listenerArn, String targetGroupArn) {
        given()
                .contentType(ELBV2_CONTENT_TYPE)
                .formParam("Action", "DescribeRules")
                .formParam("Version", "2015-12-01")
                .formParam("ListenerArn", listenerArn)
                .when().post("/")
                .then().statusCode(200)
                .body("DescribeRulesResponse.DescribeRulesResult.Rules.member.Actions.member.TargetGroupArn",
                        equalTo(targetGroupArn));
    }

    private static void createDeploymentGroup(String listenerArn) {
        call("CodeDeploy_20141006.CreateApplication", """
                {"applicationName":"bg2-app","computePlatform":"ECS"}
                """);
        call("CodeDeploy_20141006.CreateDeploymentGroup", """
                {"applicationName":"bg2-app","deploymentGroupName":"bg2-dg",
                 "deploymentConfigName":"CodeDeployDefault.ECSAllAtOnce",
                 "serviceRoleArn":"arn:aws:iam::000000000000:role/codedeploy-role",
                 "computePlatform":"ECS",
                 "deploymentStyle":{"deploymentType":"BLUE_GREEN","deploymentOption":"WITH_TRAFFIC_CONTROL"},
                 "ecsServices":[{"clusterName":"%s","serviceName":"%s"}],
                 "loadBalancerInfo":{"targetGroupPairInfoList":[{
                   "targetGroups":[{"name":"bg2-blue-tg"},{"name":"bg2-green-tg"}],
                   "prodTrafficRoute":{"listenerArns":["%s"]}}]}}
                """.formatted(CLUSTER, SERVICE, listenerArn));
    }

    private static String deploy(String taskDefinition) {
        String appSpec = """
                {"version":0.0,"Resources":[{"TargetService":{"Type":"AWS::ECS::Service","Properties":{
                  "TaskDefinition":"%s",
                  "LoadBalancerInfo":{"ContainerName":"app","ContainerPort":80}}}}]}
                """.formatted(taskDefinition).replace("\"", "\\\"").replace("\n", "\\n");
        return call("CodeDeploy_20141006.CreateDeployment", """
                {"applicationName":"bg2-app","deploymentGroupName":"bg2-dg",
                 "revision":{"revisionType":"AppSpecContent","appSpecContent":{"content":"%s"}}}
                """.formatted(appSpec)).path("deploymentId");
    }

    private static Response describeService() {
        return ecs("DescribeServices", "{\"cluster\":\"" + CLUSTER + "\",\"services\":[\"" + SERVICE + "\"]}");
    }

    private static void registerTaskDefinition(String image) {
        ecs("RegisterTaskDefinition", """
                {"family":"bg2-task","containerDefinitions":[{"name":"app","image":"%s","memory":128,
                 "portMappings":[{"containerPort":80}]}]}
                """.formatted(image));
    }

    private static Response ecs(String action, String body) {
        return call(ECS + action, body);
    }

    private static Response call(String target, String body) {
        return given().contentType(CONTENT_TYPE).header("X-Amz-Target", target).body(body)
                .when().post("/")
                .then().statusCode(200)
                .extract().response();
    }

    private static String createTargetGroup(String name) {
        return given()
                .contentType(ELBV2_CONTENT_TYPE)
                .formParam("Action", "CreateTargetGroup")
                .formParam("Version", "2015-12-01")
                .formParam("Name", name)
                .formParam("Protocol", "HTTP")
                .formParam("Port", "80")
                .formParam("VpcId", "vpc-00000001")
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateTargetGroupResponse.CreateTargetGroupResult.TargetGroups.member.TargetGroupArn");
    }

    private static String createListener(String targetGroupArn) {
        String loadBalancerArn = given()
                .contentType(ELBV2_CONTENT_TYPE)
                .formParam("Action", "CreateLoadBalancer")
                .formParam("Version", "2015-12-01")
                .formParam("Name", "bg2-alb")
                .formParam("Type", "application")
                .formParam("Subnets.member.1", Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000"))
                .formParam("Subnets.member.2", Ec2Service.defaultSubnetId("us-east-1", "b", "000000000000"))
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.LoadBalancerArn");
        return given()
                .contentType(ELBV2_CONTENT_TYPE)
                .formParam("Action", "CreateListener")
                .formParam("Version", "2015-12-01")
                .formParam("LoadBalancerArn", loadBalancerArn)
                .formParam("Protocol", "HTTP")
                .formParam("Port", "18081")
                .formParam("DefaultActions.member.1.Type", "forward")
                .formParam("DefaultActions.member.1.TargetGroupArn", targetGroupArn)
                .when().post("/")
                .then().statusCode(200)
                .extract().path("CreateListenerResponse.CreateListenerResult.Listeners.member.ListenerArn");
    }
}
