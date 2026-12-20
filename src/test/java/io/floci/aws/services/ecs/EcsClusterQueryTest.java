package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.ecs.model.ContainerInstance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EcsClusterQueryTest {

    private static ContainerInstance instance(String architecture, String instanceType) {
        ContainerInstance instance = new ContainerInstance();
        instance.setEc2InstanceId("i-abcd1234");
        instance.setAgentConnected(true);
        instance.setRegisteredAt(Instant.parse("2018-01-15T10:00:00Z"));
        instance.setVersionInfo(Map.of("agentVersion", "1.14.4"));
        instance.setAttributes(List.of(
                new Attribute("ecs.cpu-architecture", architecture, null, null),
                new Attribute("ecs.instance-type", instanceType, null, null),
                new Attribute("ecs.availability-zone", "us-east-1a", null, null),
                new Attribute("stack", null, null, null)));
        return instance;
    }

    private static ContainerInstance withInstanceId(String instanceId) {
        ContainerInstance instance = instance("arm64", "m7g.large");
        instance.setEc2InstanceId(instanceId);
        return instance;
    }

    @Test
    void attributeEqualityMatchesTheInstanceWithThatValue() {
        EcsClusterQuery query = EcsClusterQuery.parse("attribute:ecs.cpu-architecture == arm64");

        assertTrue(query.matches(instance("arm64", "m7g.large")));
        assertFalse(query.matches(instance("x86_64", "m7i.large")));
    }

    @Test
    void documentedAttributeExamplesMatch() {
        ContainerInstance graviton = instance("arm64", "g2.2xlarge");

        assertTrue(EcsClusterQuery.parse("attribute:ecs.instance-type == t2.small")
                .matches(instance("x86_64", "t2.small")));
        assertTrue(EcsClusterQuery.parse("attribute:ecs.availability-zone in [us-east-1a, us-east-1b]")
                .matches(graviton));
        assertTrue(EcsClusterQuery.parse(
                "attribute:ecs.instance-type =~ g2.* and attribute:ecs.availability-zone != us-east-1d")
                .matches(graviton));
        assertFalse(EcsClusterQuery.parse(
                "attribute:ecs.instance-type =~ g2.* and attribute:ecs.availability-zone != us-east-1d")
                .matches(instance("arm64", "m7g.large")));
    }

    @Test
    void documentedInstanceIdExampleAcceptsQuotedLiterals() {
        EcsClusterQuery query = EcsClusterQuery.parse("ec2InstanceId in ['i-abcd1234', 'i-wxyz7890']");

        assertTrue(query.matches(instance("arm64", "m7g.large")));
        assertFalse(query.matches(withInstanceId("i-00000000")));
    }

    @Test
    void regexOperandsKeepJavaEscapesAndCharacterClasses() {
        ContainerInstance instance = withInstanceId("i-1234");

        assertTrue(EcsClusterQuery.parse("ec2InstanceId =~ 'i-\\d+'").matches(instance));
        assertTrue(EcsClusterQuery.parse("ec2InstanceId =~ i-[0-9]+").matches(instance));
        assertFalse(EcsClusterQuery.parse("ec2InstanceId !~ i-[0-9]+").matches(instance));
        assertTrue(EcsClusterQuery.parse(
                "ec2InstanceId =~ 'i-\\d+' and attribute:ecs.instance-type =~ m7g[.]large").matches(instance));
        assertFalse(EcsClusterQuery.parse("ec2InstanceId =~ 'i-\\d+'").matches(instance("arm64", "m7g.large")));
    }

    @Test
    void wordOperatorsListsPatternsAndExistenceCombine() {
        ContainerInstance graviton = instance("arm64", "m7g.large");

        assertTrue(EcsClusterQuery.parse("attribute:ecs.cpu-architecture equals arm64").matches(graviton));
        assertTrue(EcsClusterQuery.parse("attribute:ecs.cpu-architecture != x86_64").matches(graviton));
        assertTrue(EcsClusterQuery.parse("attribute:ecs.instance-type in [m7g.large, c7g.large]").matches(graviton));
        assertTrue(EcsClusterQuery.parse("attribute:ecs.instance-type not_in [t3.micro]").matches(graviton));
        assertTrue(EcsClusterQuery.parse("attribute:ecs.instance-type =~ m7g.*").matches(graviton));
        assertTrue(EcsClusterQuery.parse("attribute:stack exists").matches(graviton));
        assertTrue(EcsClusterQuery.parse("attribute:zone !exists").matches(graviton));
        assertTrue(EcsClusterQuery.parse("ec2InstanceId == i-abcd1234").matches(graviton));
        assertTrue(EcsClusterQuery.parse(
                "(attribute:ecs.cpu-architecture == x86_64 or attribute:ecs.instance-type == m7g.large)"
                        + " and not attribute:ecs.instance-type == t3.micro").matches(graviton));
    }

    @Test
    void runningTasksCountComparesAgainstTheTasksOnTheInstance() {
        EcsClusterQuery query = EcsClusterQuery.parse("runningTasksCount == 1");

        assertTrue(query.matches(instance("arm64", "m7g.large"), 1, List.of()));
        assertFalse(query.matches(instance("arm64", "m7g.large"), 0, List.of()));
        assertTrue(EcsClusterQuery.parse("runningTasksCount >= 1 and runningTasksCount < 2")
                .matches(instance("arm64", "m7g.large"), 1, List.of()));
    }

    @Test
    void taskGroupSelectsInstancesHostingThatGroup() {
        ContainerInstance instance = instance("arm64", "m7g.large");

        assertTrue(EcsClusterQuery.parse("task:group == service:production").matches(instance, 1,
                List.of("service:production")));
        assertFalse(EcsClusterQuery.parse("task:group == service:production").matches(instance, 1,
                List.of("service:staging")));
        assertTrue(EcsClusterQuery.parse("not(task:group == database)").matches(instance, 0, List.of()));
        assertFalse(EcsClusterQuery.parse("not(task:group == database)").matches(instance, 1,
                List.of("database")));
    }

    @Test
    void agentVersionAndRegistrationDateCompareAsVersionsAndDates() {
        ContainerInstance instance = instance("arm64", "m7g.large");

        assertTrue(EcsClusterQuery.parse("agentVersion < 1.14.5").matches(instance));
        assertFalse(EcsClusterQuery.parse("agentVersion >= 1.14.5").matches(instance));
        assertTrue(EcsClusterQuery.parse("registeredAt < 2018-02-13").matches(instance));
        assertFalse(EcsClusterQuery.parse("registeredAt > 2018-01-15T10:00:00Z").matches(instance));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "attribute:ecs.cpu-architecture", "attribute:ecs.cpu-architecture == )",
            "attribute:ecs.cpu-architecture == 'arm64", "attribute:ecs.cpu-architecture > arm64",
            "attribute:ecs.instance-type in []", "attribute:ecs.instance-type in [a,]",
            "ec2InstanceId in ['i-abcd1234'", "runningTasksCount == many", "agentVersion < version",
            "registeredAt < not-a-date", "task:group", "unknownSubject == x",
            "attribute:ecs.cpu-architecture == arm64 and", "(attribute:ecs.cpu-architecture == arm64",
            "attribute:ecs.cpu-architecture == arm64)", "attribute:ecs.cpu-architecture =~ [a-"})
    void anExpressionOutsideTheSupportedLanguageIsRefused(String expression) {
        AwsException error = assertThrows(AwsException.class, () -> EcsClusterQuery.parse(expression));

        assertEquals("InvalidParameterException", error.getErrorCode());
    }
}
