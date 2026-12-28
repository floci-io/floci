package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createTopic;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.setTopicPolicy;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.hamcrest.Matchers.equalTo;

/** With IAM enforcement on, a group tells only the topics its service-linked role may publish to. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class AutoScalingNotificationsEnforcementIntegrationTest {

    private static final String ACCOUNT = "434343434352";
    private static final String OTHER_ACCOUNT = "434343434353";
    private static final String SCALING = auth(ACCOUNT, "autoscaling");

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aTopicOfAnotherAccountNeedsAPolicyThatLetsTheRoleIn() {
        String name = uniqueName("notify");
        int port = endpoint.getPort();
        query(port, SCALING, "CreateLaunchConfiguration", "LaunchConfigurationName", name,
                "ImageId", "ami-12345678", "InstanceType", "t3.micro").statusCode(200);
        cleanup.register(() -> query(port, SCALING, "DeleteLaunchConfiguration", "LaunchConfigurationName", name));
        query(port, SCALING, "CreateAutoScalingGroup", "AutoScalingGroupName", name, "LaunchConfigurationName", name,
                "MinSize", "0", "MaxSize", "0", "AvailabilityZones.member.1", "us-east-1a").statusCode(200);
        cleanup.register(() -> query(port, SCALING, "DeleteAutoScalingGroup", "AutoScalingGroupName", name,
                "ForceDelete", "true"));
        String own = createTopic(cleanup, port, auth(ACCOUNT, "sns"), name);
        String others = createTopic(cleanup, port, auth(OTHER_ACCOUNT, "sns"), name);

        put(name, own).statusCode(200);
        put(name, others).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"))
                .body("ErrorResponse.Error.Message", equalTo("Invalid TopicARN: " + others));

        setTopicPolicy(port, auth(OTHER_ACCOUNT, "sns"), others, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sns:Publish","Resource":"%s",
                "Principal":{"AWS":"arn:aws:iam::%s:role/aws-service-role/autoscaling.amazonaws.com/%s"}}]}"""
                .formatted(others, ACCOUNT, "AWSServiceRoleForAutoScaling"));
        put(name, others).statusCode(200);
    }

    private ValidatableResponse put(String group, String topicArn) {
        return query(endpoint.getPort(), SCALING, "PutNotificationConfiguration", "AutoScalingGroupName", group,
                "TopicARN", topicArn, "NotificationTypes.member.1", "autoscaling:EC2_INSTANCE_LAUNCH");
    }
}
