package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class ApplicationAutoScalingServiceTest {

    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "ecs";
    private static final String RESOURCE_ID = "service/my-cluster/my-service";
    private static final String DIMENSION = "ecs:service:DesiredCount";

    private ApplicationAutoScalingService service;
    private final IamService iamService = mock(IamService.class);
    private CloudWatchMetricsService cloudWatch;

    /** Alarm names currently registered in the stubbed CloudWatch. */
    private final Set<String> alarmsInCloudWatch = new LinkedHashSet<>();

    /** Alarm objects currently registered in the stubbed CloudWatch, in creation order. */
    private final List<MetricAlarm> createdAlarms = new ArrayList<>();

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = new RegionResolver(REGION, "000000000000");
        alarmsInCloudWatch.clear();
        createdAlarms.clear();

        cloudWatch = mock(CloudWatchMetricsService.class);
        doAnswer(invocation -> {
            MetricAlarm alarm = invocation.getArgument(0);
            alarm.setAlarmArn("arn:aws:cloudwatch:" + REGION + ":000000000000:alarm:" + alarm.getAlarmName());
            alarmsInCloudWatch.add(alarm.getAlarmName());
            createdAlarms.add(alarm);
            return null;
        }).when(cloudWatch).putMetricAlarm(any(MetricAlarm.class), anyString());
        doAnswer(invocation -> {
            alarmsInCloudWatch.removeAll(invocation.<List<String>>getArgument(0));
            return null;
        }).when(cloudWatch).deleteAlarms(any(), anyString());

        service = new ApplicationAutoScalingService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), regionResolver, cloudWatch, mock(EcsCapacityAdjuster.class), iamService);
    }

    private ScalableTarget register() {
        return service.registerScalableTarget(NAMESPACE, RESOURCE_ID, DIMENSION, 1, 10,
                null, null, Map.of("Environment", "dev"), REGION);
    }

    /**
     * A new target needs both bounds: with neither it is refused naming the minimum, with only the minimum naming
     * the maximum, and a refused registration stores nothing.
     */
    @Test
    void aNewTargetWithoutItsBoundsIsRefusedNamingTheMissingOne() {
        AwsException neither = assertThrows(AwsException.class, () -> service.registerScalableTarget(
                NAMESPACE, RESOURCE_ID, DIMENSION, null, null, null, null, null, REGION));
        assertEquals("ValidationException", neither.getErrorCode());
        assertEquals("Minimum capacity must be specified", neither.getMessage());

        AwsException minOnly = assertThrows(AwsException.class, () -> service.registerScalableTarget(
                NAMESPACE, RESOURCE_ID, DIMENSION, 1, null, null, null, null, REGION));
        assertEquals("ValidationException", minOnly.getErrorCode());
        assertEquals("Maximum capacity must be specified", minOnly.getMessage());
        assertTrue(service.describeScalableTargets(NAMESPACE, null, null, REGION).isEmpty());

        service.registerScalableTarget(NAMESPACE, RESOURCE_ID, DIMENSION, 1, 6, null, null, null, REGION);
        ScalableTarget stored = service.describeScalableTargets(NAMESPACE, null, null, REGION).get(0);
        assertEquals(1, stored.getMinCapacity());
        assertEquals(6, stored.getMaxCapacity());
    }

    /**
     * IAM's tag lookup reads the tags held on the scalable target whose ARN it is given, in that ARN's Region, as
     * tagging and an update's tags leave them; nothing for another Region's ARN or an unknown target's.
     */
    @Test
    void storedTagsAreTheTagsOfTheScalableTargetTheArnNames() {
        String arn = register().getScalableTargetArn();
        service.tagResource(arn, Map.of("team", "data"), REGION);
        service.untagResource(arn, List.of("Environment"), REGION);

        assertEquals(Map.of("team", "data"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(":" + REGION + ":", ":eu-west-1:")));
        assertEquals(Map.of(), service.storedTags(arn + "0"));
        assertEquals(Map.of(), service.storedTags("arn:aws:s3:::bucket"));
    }

    /**
     * A target stored before storage was account-aware is read in place for the default account, its ECS resource id
     * slashes and all, and never migrated; another account's ARN reads nothing.
     */
    @Test
    void storedTagsReadsAPreMultiAccountTargetOfTheDefaultAccountInPlace() {
        InMemoryStorage<String, ScalableTarget> raw = new InMemoryStorage<>();
        ApplicationAutoScalingService legacy = new ApplicationAutoScalingService(
                new AccountAwareStorageBackend<>(raw, null, "000000000000"), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"),
                cloudWatch, mock(EcsCapacityAdjuster.class), mock(IamService.class));
        String arn = "arn:aws:application-autoscaling:" + REGION + ":000000000000:scalable-target/0123456789abcdef";
        ScalableTarget target = new ScalableTarget();
        target.setServiceNamespace(NAMESPACE);
        target.setResourceId(RESOURCE_ID);
        target.setScalableDimension(DIMENSION);
        target.setScalableTargetArn(arn);
        target.setTags(Map.of("team", "data"));
        String key = REGION + "::" + NAMESPACE + "::" + DIMENSION + "::" + RESOURCE_ID;
        raw.put(key, target);

        assertEquals(Map.of("team", "data"), legacy.storedTags(arn));
        assertEquals(Map.of(), legacy.storedTags(arn.replace(":000000000000:", ":111122223333:")));
        assertTrue(raw.get(key).isPresent());
    }

    private TargetTrackingConfiguration targetTracking(double value, String metricType, String resourceLabel) {
        TargetTrackingConfiguration config = new TargetTrackingConfiguration();
        config.setTargetValue(value);
        PredefinedMetricSpecification spec = new PredefinedMetricSpecification();
        spec.setPredefinedMetricType(metricType);
        spec.setResourceLabel(resourceLabel);
        config.setPredefinedMetricSpecification(spec);
        return config;
    }

    /**
     * Every namespace but Amazon EMR's is scaled through a service-linked role of its own, which
     * Application Auto Scaling's ARN reference names, its principal the namespace in front of
     * Application Auto Scaling's, and IAM's role table mints under the same name. A namespace AWS
     * adds a role for and the reference misses would leave its targets with no role at all, so the
     * reference is held to every namespace the service takes. EMR's principal has a row in the
     * table, from AWS's emulator, but no role in the reference.
     */
    @Test
    void everyNamespaceButEmrsHasItsServiceLinkedRoleInTheArnReference() {
        List<String> missing = new ArrayList<>();
        for (String namespace : ApplicationAutoScalingService.SERVICE_NAMESPACES) {
            String principal = namespace + ".application-autoscaling.amazonaws.com";
            Optional<String> role = ServiceLinkedRoles.arnReferenceRole(principal);
            boolean tableAgrees = role.isEmpty() || role.equals(ServiceLinkedRoles.roleName(principal));
            if (role.isEmpty() != "elasticmapreduce".equals(namespace) || !tableAgrees) {
                missing.add(namespace + " -> " + role.orElse("none"));
            }
        }
        assertTrue(missing.isEmpty(), String.join("\n", missing));
    }

    @Test
    void aTargetReportsItsNamespacesServiceLinkedRoleFromTheRoleTable() {
        ScalableTarget target = service.registerScalableTarget("sagemaker",
                "endpoint/my-endpoint/variant/my-variant",
                "sagemaker:variant:DesiredInstanceCount", 1, 10, null, null, Map.of(), REGION);

        assertEquals("arn:aws:iam::000000000000:role/aws-service-role/"
                + "sagemaker.application-autoscaling.amazonaws.com/"
                + "AWSServiceRoleForApplicationAutoScaling_SageMakerEndpoint",
                target.getRoleArn());
    }

    /**
     * AWS scales a namespace that has a service-linked role through that role whatever RoleARN the
     * request names: a DynamoDB target registered with a customer role, or with a role that does
     * not exist, reports the DynamoDB service-linked role. An update naming another role leaves it
     * too.
     */
    @Test
    void aRoleTheRequestNamesIsIgnoredWhereTheNamespaceHasAServiceLinkedRole() {
        String linked = "arn:aws:iam::000000000000:role/aws-service-role/"
                + "dynamodb.application-autoscaling.amazonaws.com/AWSServiceRoleForApplicationAutoScaling_DynamoDBTable";
        ScalableTarget target = service.registerScalableTarget("dynamodb", "table/my-table",
                "dynamodb:table:ReadCapacityUnits", 1, 10, "arn:aws:iam::000000000000:role/custom", null, Map.of(),
                REGION);
        assertEquals(linked, target.getRoleArn());

        ScalableTarget updated = service.registerScalableTarget("dynamodb", "table/my-table",
                "dynamodb:table:ReadCapacityUnits", null, null, "arn:aws:iam::000000000000:role/absent", null, null,
                REGION);
        assertEquals(linked, updated.getRoleArn());
    }

    /**
     * Amazon EMR has no service-linked role here, so its target takes the role the request names,
     * which the API Reference says is "required for services that do not support service-linked
     * roles (such as Amazon EMR)", and an update naming another role takes that one.
     */
    @Test
    void anEmrTargetTakesTheRoleTheRequestNamesAndRequiresOne() {
        String resource = "instancegroup/j-2EEZNYKUA1NTV/ig-1791Y4E1L8YI0";
        String dimension = "elasticmapreduce:instancegroup:InstanceCount";
        AwsException missing = assertThrows(AwsException.class, () -> service.registerScalableTarget(
                "elasticmapreduce", resource, dimension, 1, 10, null, null, Map.of(), REGION));
        assertEquals("ValidationException", missing.getErrorCode());
        assertEquals(400, missing.getHttpStatus());
        assertTrue(service.describeScalableTargets("elasticmapreduce", null, null, REGION).isEmpty());

        String role = "arn:aws:iam::000000000000:role/EMR_AutoScaling_DefaultRole";
        assertEquals(role, service.registerScalableTarget("elasticmapreduce", resource, dimension, 1, 10, role,
                null, Map.of(), REGION).getRoleArn());
        String other = "arn:aws:iam::000000000000:role/MyEMRAutoScalingRole";
        assertEquals(other, service.registerScalableTarget("elasticmapreduce", resource, dimension, null, null,
                other, null, null, REGION).getRoleArn());
    }

    @Test
    void anEmrTargetRefusesABlankRoleAndKeepsTheOneItHas() {
        String resource = "instancegroup/j-2EEZNYKUA1NTV/ig-1791Y4E1L8YI0";
        String dimension = "elasticmapreduce:instancegroup:InstanceCount";
        assertThrows(AwsException.class, () -> service.registerScalableTarget(
                "elasticmapreduce", resource, dimension, 1, 10, " ", null, Map.of(), REGION));
        assertTrue(service.describeScalableTargets("elasticmapreduce", null, null, REGION).isEmpty());

        String role = "arn:aws:iam::000000000000:role/EMR_AutoScaling_DefaultRole";
        service.registerScalableTarget("elasticmapreduce", resource, dimension, 1, 10, role, null, Map.of(), REGION);
        AwsException blank = assertThrows(AwsException.class, () -> service.registerScalableTarget(
                "elasticmapreduce", resource, dimension, 2, null, "", null, null, REGION));
        assertEquals("Role ARN must be specified", blank.getMessage());
        ScalableTarget kept = service.describeScalableTargets("elasticmapreduce", null, null, REGION).get(0);
        assertEquals(role, kept.getRoleArn());
        assertEquals(1, kept.getMinCapacity());
    }

    @Test
    void everyRegisterOfALinkedNamespaceMakesItsRoleAndEmrsMakesNone() {
        String table = "dynamodb.application-autoscaling.amazonaws.com";
        service.registerScalableTarget("dynamodb", "table/role", "dynamodb:table:ReadCapacityUnits", 1, 10,
                null, null, Map.of(), REGION);
        service.registerScalableTarget("dynamodb", "table/role", "dynamodb:table:ReadCapacityUnits", null, 12,
                null, null, null, REGION);
        verify(iamService, times(2)).ensureServiceLinkedRole(table, null, null);

        service.registerScalableTarget("elasticmapreduce", "instancegroup/j-2EEZNYKUA1NTV/ig-1791Y4E1L8YI0",
                "elasticmapreduce:instancegroup:InstanceCount", 1, 10,
                "arn:aws:iam::000000000000:role/EMR_AutoScaling_DefaultRole", null, Map.of(), REGION);
        verifyNoMoreInteractions(iamService);
    }

    @Test
    void aRefusedRegisterMakesNoRole() {
        assertThrows(AwsException.class, () -> service.registerScalableTarget("dynamodb", "table/refused",
                "dynamodb:table:ReadCapacityUnits", 1, null, null, null, Map.of(), REGION));
        verifyNoInteractions(iamService);
    }

    @Test
    void registerCreatesTargetWithArnAndServiceLinkedRole() {
        ScalableTarget target = register();

        assertTrue(target.getScalableTargetArn()
                .matches("^arn:aws:application-autoscaling:us-east-1:000000000000:scalable-target/[a-zA-Z0-9-]+$"),
                "ARN must satisfy the AWS pattern, got: " + target.getScalableTargetArn());
        assertEquals("arn:aws:iam::000000000000:role/aws-service-role/"
                + "ecs.application-autoscaling.amazonaws.com/AWSServiceRoleForApplicationAutoScaling_ECSService",
                target.getRoleArn());
        assertEquals(1, target.getMinCapacity());
        assertEquals(10, target.getMaxCapacity());
    }

    @Test
    void registerRequiresCapacityOnlyForNewTargets() {
        assertThrows(AwsException.class, () -> service.registerScalableTarget(
                NAMESPACE, RESOURCE_ID, DIMENSION, null, null, null, null, null, REGION));
    }

    @Test
    void registerIsUpsertOnTheTripleAndLeavesUnsuppliedFieldsUnchanged() {
        String originalArn = register().getScalableTargetArn();

        ScalableTarget updated = service.registerScalableTarget(
                NAMESPACE, RESOURCE_ID, DIMENSION, null, 40, null, null, null, REGION);

        assertEquals(originalArn, updated.getScalableTargetArn(), "upsert must not mint a new ARN");
        assertEquals(40, updated.getMaxCapacity());
        assertEquals(1, updated.getMinCapacity(), "unsupplied min capacity must be preserved");
        assertEquals(1, service.describeScalableTargets(NAMESPACE, null, null, REGION).size());
    }

    @Test
    void describeFiltersByResourceIdAndDimension() {
        register();
        service.registerScalableTarget(NAMESPACE, "service/other/other", DIMENSION, 1, 5,
                null, null, null, REGION);

        assertEquals(2, service.describeScalableTargets(NAMESPACE, null, null, REGION).size());
        assertEquals(1, service.describeScalableTargets(NAMESPACE, List.of(RESOURCE_ID), DIMENSION, REGION).size());
        assertEquals(0, service.describeScalableTargets("kafka", null, null, REGION).size());
    }

    @Test
    void describeScalableTargetsHonorsMaxResultsAndNextToken() {
        service.registerScalableTarget(NAMESPACE, "service/a/one", DIMENSION, 1, 10,
                null, null, Map.of(), REGION);
        service.registerScalableTarget(NAMESPACE, "service/a/two", DIMENSION, 1, 10,
                null, null, Map.of(), REGION);

        PaginatedResult<ScalableTarget> first = service.describeScalableTargets(
                NAMESPACE, null, null, 1, null, REGION);

        assertEquals(1, first.items().size());
        assertNotNull(first.nextToken());

        service.deregisterScalableTarget(NAMESPACE, first.items().getFirst().getResourceId(), DIMENSION, REGION);
        PaginatedResult<ScalableTarget> second = service.describeScalableTargets(
                NAMESPACE, null, null, 1, first.nextToken(), REGION);

        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertTrue(!first.items().getFirst().getResourceId()
                .equals(second.items().getFirst().getResourceId()));
    }

    @Test
    void describeScalingPoliciesHonorsMaxResultsAndNextToken() {
        register();
        service.putScalingPolicy("policy-a", "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                null, null, REGION);
        service.putScalingPolicy("policy-b", "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                null, null, REGION);

        PaginatedResult<ScalingPolicy> first = service.describeScalingPolicies(
                NAMESPACE, RESOURCE_ID, DIMENSION, null, 1, null, REGION);

        assertEquals(1, first.items().size());
        assertNotNull(first.nextToken());

        service.deleteScalingPolicy(first.items().getFirst().getPolicyName(), NAMESPACE, RESOURCE_ID, DIMENSION, REGION);
        PaginatedResult<ScalingPolicy> second = service.describeScalingPolicies(
                NAMESPACE, RESOURCE_ID, DIMENSION, null, 1, first.nextToken(), REGION);

        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
        assertTrue(!first.items().getFirst().getPolicyName()
                .equals(second.items().getFirst().getPolicyName()));
    }

    @Test
    void describePaginationValidatesPageSizeAndToken() {
        register();

        assertThrows(AwsException.class, () -> service.describeScalableTargets(
                NAMESPACE, null, null, 0, null, REGION));
        assertThrows(AwsException.class, () -> service.describeScalableTargets(
                NAMESPACE, null, null, 51, null, REGION));
        assertThrows(AwsException.class, () -> service.describeScalableTargets(
                NAMESPACE, null, null, null, "", REGION));
    }

    @Test
    void targetTokensDistinguishFilterListsWithCommas() {
        String dimension = "custom-resource:ResourceType:Property";
        for (String id : List.of("a, b", "x")) {
            service.registerScalableTarget("custom-resource", id, dimension, 1, 10, null, null, null, REGION);
        }
        String token = service.describeScalableTargets("custom-resource", List.of("a, b", "x"),
                null, 1, null, REGION).nextToken();
        assertNotNull(token);
        assertEquals("x", service.describeScalableTargets("custom-resource", List.of("x", "a, b"),
                null, 1, token, REGION).items().getFirst().getResourceId());

        assertInvalidToken(() -> service.describeScalableTargets("custom-resource", List.of("a", "b", "x"),
                null, 1, token, REGION));
    }

    @Test
    void policyTokensDistinguishFilterListsWithCommas() {
        register();
        for (String name : List.of("a, b", "x")) {
            service.putScalingPolicy(name, "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION, null, null, REGION);
        }
        String token = service.describeScalingPolicies(NAMESPACE, RESOURCE_ID, DIMENSION,
                List.of("a, b", "x"), 1, null, REGION).nextToken();
        assertNotNull(token);
        assertEquals("x", service.describeScalingPolicies(NAMESPACE, RESOURCE_ID, DIMENSION,
                List.of("x", "a, b"), 1, token, REGION).items().getFirst().getPolicyName());

        assertInvalidToken(() -> service.describeScalingPolicies(NAMESPACE, RESOURCE_ID, DIMENSION,
                List.of("a", "b", "x"), 1, token, REGION));
    }

    @Test
    void targetTokensRejectEditedCursors() {
        register();
        service.registerScalableTarget(NAMESPACE, "service/z/last", DIMENSION, 1, 10, null, null, null, REGION);
        String token = service.describeScalableTargets(NAMESPACE, null, null, 1, null, REGION).nextToken();
        assertNotNull(token);

        assertInvalidToken(() -> service.describeScalableTargets(NAMESPACE, null, null, 1, editedToken(token), REGION));
        assertInvalidToken(() -> service.describeScalingPolicies(NAMESPACE, null, null, null, 1, token, REGION));
    }

    @Test
    void policyTokensRejectEditedCursors() {
        register();
        for (String name : List.of("first", "last")) {
            service.putScalingPolicy(name, "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION, null, null, REGION);
        }
        String token = service.describeScalingPolicies(NAMESPACE, null, null, null, 1, null, REGION).nextToken();
        assertNotNull(token);

        assertInvalidToken(() -> service.describeScalingPolicies(
                NAMESPACE, null, null, null, 1, editedToken(token), REGION));
        assertInvalidToken(() -> service.describeScalableTargets(NAMESPACE, null, null, 1, token, REGION));
    }

    @Test
    void malformedTokensUseTheModeledErrorCode() {
        for (String token : List.of("", "not!base64")) {
            assertInvalidToken(() -> service.describeScalableTargets(NAMESPACE, null, null, 1, token, REGION));
            assertInvalidToken(() -> service.describeScalingPolicies(NAMESPACE, null, null, null, 1, token, REGION));
        }
    }

    @Test
    void scalingPolicyPageSizeDefaultsToTen() {
        register();
        for (int index = 0; index < 11; index++) {
            service.putScalingPolicy("policy-" + index, "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                    null, null, REGION);
        }
        PaginatedResult<ScalingPolicy> first = service.describeScalingPolicies(
                NAMESPACE, null, null, null, null, null, REGION);
        assertEquals(10, first.items().size());
        assertNotNull(first.nextToken());
        PaginatedResult<ScalingPolicy> second = service.describeScalingPolicies(
                NAMESPACE, null, null, null, null, first.nextToken(), REGION);
        assertEquals(1, second.items().size());
        assertNull(second.nextToken());
    }

    @Test
    void scalingPolicyPagesStayAtTenForLargerLimits() {
        register();
        for (int index = 0; index < 11; index++) {
            service.putScalingPolicy("policy-" + index, "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                    null, null, REGION);
        }
        for (int size : List.of(11, 50, 1000, Integer.MAX_VALUE)) {
            PaginatedResult<ScalingPolicy> first = service.describeScalingPolicies(
                    NAMESPACE, null, null, null, size, null, REGION);
            assertEquals(10, first.items().size());
            assertNotNull(first.nextToken());
            PaginatedResult<ScalingPolicy> second = service.describeScalingPolicies(
                    NAMESPACE, null, null, null, size, first.nextToken(), REGION);
            assertEquals(1, second.items().size());
            assertNull(second.nextToken());
        }
        AwsException error = assertThrows(AwsException.class,
                () -> service.describeScalingPolicies(NAMESPACE, null, null, null, 0, null, REGION));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void maxResultsIsRefusedOrHeldToEachOperationsMaximum() {
        register();
        for (int size : List.of(0, 51)) {
            assertEquals("MaxResults must be between 1 and 50.", assertThrows(AwsException.class,
                    () -> service.describeScalableTargets(NAMESPACE, null, null, size, null, REGION)).getMessage());
            assertEquals("MaxResults must be between 1 and 50.", assertThrows(AwsException.class,
                    () -> service.describeScheduledActions(NAMESPACE, null, null, null, size, null, REGION))
                    .getMessage());
        }
        assertEquals("MaxResults must be at least 1.", assertThrows(AwsException.class,
                () -> service.describeScalingPolicies(NAMESPACE, null, null, null, 0, null, REGION)).getMessage());
        assertEquals(1, service.describeScalableTargets(NAMESPACE, null, null, 50, null, REGION).items().size());
        assertEquals(0, service.describeScalingPolicies(NAMESPACE, null, null, null, 51, null, REGION)
                .items().size());
    }

    private static String editedToken(String token) {
        String decoded = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
        return Base64.getUrlEncoder().withoutPadding().encodeToString((decoded + "edited").getBytes(StandardCharsets.UTF_8));
    }

    private static void assertInvalidToken(Executable request) {
        AwsException error = assertThrows(AwsException.class, request);
        assertEquals("InvalidNextTokenException", error.getErrorCode());
    }

    @Test
    void describeRejectsDimensionWithoutResourceId() {
        register();
        assertThrows(AwsException.class,
                () -> service.describeScalableTargets(NAMESPACE, null, DIMENSION, REGION));
    }

    @Test
    void invalidNamespaceAndDimensionAreRejected() {
        AwsException namespace = assertThrows(AwsException.class, () -> service.registerScalableTarget(
                "bogus", RESOURCE_ID, DIMENSION, 1, 2, null, null, null, REGION));
        assertEquals("ValidationException", namespace.getErrorCode());

        AwsException dimension = assertThrows(AwsException.class, () -> service.registerScalableTarget(
                NAMESPACE, RESOURCE_ID, "ecs:service:Bogus", 1, 2, null, null, null, REGION));
        assertEquals("ValidationException", dimension.getErrorCode());
    }

    @Test
    void putScalingPolicyRequiresRegisteredTarget() {
        AwsException e = assertThrows(AwsException.class, () -> service.putScalingPolicy(
                "p", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(50.0, "ECSServiceAverageCPUUtilization", null), null, REGION));
        assertEquals("ObjectNotFoundException", e.getErrorCode());
    }

    @Test
    void policyArnUsesAutoscalingServiceNameNotApplicationAutoscaling() {
        register();
        ScalingPolicy policy = service.putScalingPolicy("cpu", "TargetTrackingScaling",
                NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        assertTrue(policy.getPolicyArn().startsWith("arn:aws:autoscaling:us-east-1:000000000000:scalingPolicy:"),
                "policy ARN must use the autoscaling service name, got: " + policy.getPolicyArn());
        assertTrue(policy.getPolicyArn().contains(":resource/ecs/" + RESOURCE_ID + ":policyName/cpu"),
                "policy ARN must embed the resource path and policy name, got: " + policy.getPolicyArn());
    }

    @Test
    void targetTrackingConfigurationRoundTripsEveryField() {
        register();
        service.putScalingPolicy("alb", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                withCooldowns(targetTracking(1000.0, "ALBRequestCountPerTarget", "app/lb/abc/targetgroup/tg/def")),
                null, REGION);

        TargetTrackingConfiguration stored = service
                .describeScalingPolicies(NAMESPACE, RESOURCE_ID, DIMENSION, null, REGION)
                .get(0)
                .getTargetTrackingConfiguration();

        assertEquals(1000.0, stored.getTargetValue());
        assertEquals("ALBRequestCountPerTarget", stored.getPredefinedMetricSpecification().getPredefinedMetricType());
        assertEquals("app/lb/abc/targetgroup/tg/def",
                stored.getPredefinedMetricSpecification().getResourceLabel());
        assertEquals(240, stored.getScaleInCooldown());
        assertEquals(60, stored.getScaleOutCooldown());
    }

    @Test
    void unsuppliedOptionalsStayNullSoTerraformSeesNoInventedValues() {
        register();
        service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        TargetTrackingConfiguration stored = service
                .describeScalingPolicies(NAMESPACE, RESOURCE_ID, DIMENSION, null, REGION)
                .get(0)
                .getTargetTrackingConfiguration();

        assertNull(stored.getScaleInCooldown());
        assertNull(stored.getScaleOutCooldown());
        assertNull(stored.getDisableScaleIn());
        assertNull(stored.getPredefinedMetricSpecification().getResourceLabel());
    }

    @Test
    void targetTrackingPolicyCreatesRealCloudWatchAlarms() {
        register();
        ScalingPolicy policy = service.putScalingPolicy("cpu", "TargetTrackingScaling",
                NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        assertEquals(2, policy.getAlarms().size());
        assertEquals(2, alarmsInCloudWatch.size(),
                "alarms must be registered in CloudWatch, not merely synthesized");
        assertTrue(policy.getAlarms().get(0).getAlarmName().startsWith("TargetTracking-" + RESOURCE_ID));
        assertNotNull(policy.getAlarms().get(0).getAlarmArn());
    }

    @Test
    void aPolicyThatStopsTrackingATargetLeavesNoAlarms() {
        register();
        service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        ScalingPolicy policy = service.putScalingPolicy("cpu", "StepScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                null, null, REGION);

        assertTrue(policy.getAlarms().isEmpty());
        assertTrue(alarmsInCloudWatch.isEmpty());
    }

    @Test
    void customizedMetricAlarmsWatchTheMetricIdentityTheCallerGave() {
        register();
        TargetTrackingConfiguration config = new TargetTrackingConfiguration();
        config.setTargetValue(10.0d);
        config.setCustomizedMetricSpecification(Map.of(
                "Namespace", "App/Workers",
                "MetricName", "JobsPerTask",
                "Statistic", "Maximum",
                "Unit", "Count",
                "Dimensions", List.of(
                        Map.of("Name", "ServiceName", "Value", "web"),
                        Map.of("Name", "Queue", "Value", "jobs"))));
        service.putScalingPolicy("custom", "TargetTrackingScaling",
                NAMESPACE, RESOURCE_ID, DIMENSION, config, null, REGION);

        assertEquals(2, createdAlarms.size());
        for (MetricAlarm alarm : createdAlarms) {
            assertEquals("App/Workers", alarm.getNamespace(), "the caller's namespace must reach the alarm");
            assertEquals("JobsPerTask", alarm.getMetricName(), "the caller's metric name must reach the alarm");
            assertEquals("Maximum", alarm.getStatistic(), "the caller's statistic must reach the alarm");
            assertEquals("Count", alarm.getUnit(), "the caller's unit must reach the alarm");
            assertEquals(List.of(new Dimension("ServiceName", "web"), new Dimension("Queue", "jobs")),
                    alarm.getDimensions(), "the caller's dimensions must reach the alarm");
        }
    }

    @Test
    void customizedMetricWithoutAStatisticKeepsTheAlarmDefaultAverage() {
        register();
        TargetTrackingConfiguration config = new TargetTrackingConfiguration();
        config.setTargetValue(10.0d);
        config.setCustomizedMetricSpecification(Map.of(
                "Namespace", "App/Workers",
                "MetricName", "JobsPerTask"));
        service.putScalingPolicy("custom", "TargetTrackingScaling",
                NAMESPACE, RESOURCE_ID, DIMENSION, config, null, REGION);

        assertEquals("Average", createdAlarms.get(0).getStatistic());
        assertNull(createdAlarms.get(0).getUnit());
    }

    @Test
    void ecsCpuPredefinedAlarmsWatchTheRealAwsEcsMetricIdentity() {
        register();
        service.putScalingPolicy("cpu", "TargetTrackingScaling",
                NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        for (MetricAlarm alarm : createdAlarms) {
            assertEquals("AWS/ECS", alarm.getNamespace());
            assertEquals("CPUUtilization", alarm.getMetricName(),
                    "the alarm must watch the metric ECS publishes, not the policy type name");
            assertEquals(List.of(new Dimension("ClusterName", "my-cluster"), new Dimension("ServiceName", "my-service")),
                    alarm.getDimensions());
            assertEquals("Average", alarm.getStatistic());
        }
    }

    @Test
    void ecsMemoryPredefinedAlarmsWatchTheRealAwsEcsMetricIdentity() {
        register();
        service.putScalingPolicy("memory", "TargetTrackingScaling",
                NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(70.0, "ECSServiceAverageMemoryUtilization", null), null, REGION);

        for (MetricAlarm alarm : createdAlarms) {
            assertEquals("AWS/ECS", alarm.getNamespace());
            assertEquals("MemoryUtilization", alarm.getMetricName(),
                    "the alarm must watch the metric ECS publishes, not the policy type name");
            assertEquals(List.of(new Dimension("ClusterName", "my-cluster"), new Dimension("ServiceName", "my-service")),
                    alarm.getDimensions());
        }
    }

    @Test
    void albPredefinedAlarmsWatchThePerTargetMetricInsideTheResourceLabel() {
        register();
        service.putScalingPolicy("alb", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(1000.0, "ALBRequestCountPerTarget", "app/my-lb/abc123/targetgroup/my-tg/def456"),
                null, REGION);

        for (MetricAlarm alarm : createdAlarms) {
            assertEquals("AWS/ApplicationELB", alarm.getNamespace());
            assertEquals("RequestCountPerTarget", alarm.getMetricName());
            assertEquals(List.of(
                    new Dimension("LoadBalancer", "app/my-lb/abc123"),
                    new Dimension("TargetGroup", "targetgroup/my-tg/def456")),
                    alarm.getDimensions());
            assertEquals("Sum", alarm.getStatistic(),
                    "RequestCountPerTarget's only valid CloudWatch statistic is Sum");
        }
    }

    @Test
    void deregisterCascadesToPoliciesAndAlarms() {
        register();
        service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        service.deregisterScalableTarget(NAMESPACE, RESOURCE_ID, DIMENSION, REGION);

        assertEquals(0, service.describeScalableTargets(NAMESPACE, null, null, REGION).size());
        assertEquals(0, service.describeScalingPolicies(NAMESPACE, null, null, null, REGION).size(),
                "policies must be deleted with their scalable target");
        assertEquals(0, alarmsInCloudWatch.size(),
                "alarms owned by deleted policies must be removed");
    }

    @Test
    void deregisterUnknownTargetThrowsObjectNotFound() {
        AwsException e = assertThrows(AwsException.class,
                () -> service.deregisterScalableTarget(NAMESPACE, RESOURCE_ID, DIMENSION, REGION));
        assertEquals("ObjectNotFoundException", e.getErrorCode());
    }

    /**
     * CloudWatch refuses a whole DeleteAlarms request that names an alarm a composite alarm still
     * names, so the cleanup deletes the policy's alarms one by one and only the named one stays.
     */
    @Test
    void policyCleanupKeepsOnlyTheAlarmACompositeAlarmNames() {
        register();
        ScalingPolicy policy = service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID,
                DIMENSION, targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);
        String referenced = policy.getAlarms().getFirst().getAlarmName();
        doAnswer(invocation -> {
            List<String> names = invocation.getArgument(0);
            if (names.contains(referenced)) {
                throw new AwsException("ValidationError",
                        "Cannot delete " + referenced + " as there are composite alarm(s) depending on it.", 400);
            }
            alarmsInCloudWatch.removeAll(names);
            return null;
        }).when(cloudWatch).deleteAlarms(any(), anyString());

        service.deleteScalingPolicy("cpu", NAMESPACE, RESOURCE_ID, DIMENSION, REGION);

        assertEquals(0, service.describeScalingPolicies(NAMESPACE, null, null, null, REGION).size());
        assertEquals(Set.of(referenced), alarmsInCloudWatch);
    }

    @Test
    void deleteScalingPolicyRemovesItsAlarms() {
        register();
        service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        service.deleteScalingPolicy("cpu", NAMESPACE, RESOURCE_ID, DIMENSION, REGION);

        assertEquals(0, service.describeScalingPolicies(NAMESPACE, null, null, null, REGION).size());
        assertEquals(0, alarmsInCloudWatch.size());
    }

    @Test
    void replacingATargetTrackingPolicyDoesNotLeakAlarms() {
        register();
        service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(65.0, "ECSServiceAverageCPUUtilization", null), null, REGION);
        service.putScalingPolicy("cpu", "TargetTrackingScaling", NAMESPACE, RESOURCE_ID, DIMENSION,
                targetTracking(80.0, "ECSServiceAverageCPUUtilization", null), null, REGION);

        assertEquals(1, service.describeScalingPolicies(NAMESPACE, null, null, null, REGION).size());
        assertEquals(2, alarmsInCloudWatch.size(),
                "the superseded policy's alarms must be replaced, not accumulated");
    }

    @Test
    void tagLifecycleIsDrivenByTheScalableTargetArn() {
        ScalableTarget target = register();
        String arn = target.getScalableTargetArn();

        assertEquals(Map.of("Environment", "dev"), service.listTagsForResource(arn, REGION));

        service.tagResource(arn, Map.of("Team", "platform"), REGION);
        assertEquals(2, service.listTagsForResource(arn, REGION).size());

        service.untagResource(arn, List.of("Environment"), REGION);
        assertEquals(Map.of("Team", "platform"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void listedTagsCannotBeMutatedThroughTheReturnedMap() {
        String arn = register().getScalableTargetArn();

        Map<String, String> listed = service.listTagsForResource(arn, REGION);

        assertThrows(UnsupportedOperationException.class, () -> listed.put("Sneaky", "yes"),
                "tags must not be mutable through the map handed back to callers");
        assertEquals(Map.of("Environment", "dev"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void tagsOnUnknownArnThrowResourceNotFound() {
        AwsException e = assertThrows(AwsException.class, () -> service.listTagsForResource(
                "arn:aws:application-autoscaling:us-east-1:000000000000:scalable-target/missing", REGION));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    @Test
    void targetsAreIsolatedByRegion() {
        register();
        assertEquals(1, service.describeScalableTargets(NAMESPACE, null, null, REGION).size());
        assertEquals(0, service.describeScalableTargets(NAMESPACE, null, null, "eu-west-1").size());
    }

    /** IAM finds a target's ARN, which ends in the id it was registered with, by the three members naming it. */
    @Test
    void aTargetIsFoundByItsNamespaceResourceAndDimension() {
        String arn = register().getScalableTargetArn();
        assertEquals("application-autoscaling", service.namespace());
        assertEquals(Optional.of(arn), service.find("ScalableTarget", List.of(NAMESPACE, RESOURCE_ID, DIMENSION), REGION));
        assertEquals(Optional.empty(), service.find("ScalableTarget",
                List.of(NAMESPACE, RESOURCE_ID, "ecs:service:Other"), REGION));
        assertEquals(Optional.empty(), service.find("ScalableTarget", List.of(NAMESPACE, RESOURCE_ID, DIMENSION),
                "eu-west-1"));
        assertEquals(Optional.empty(), service.find("ScalableTarget", List.of(RESOURCE_ID), REGION));
        assertEquals(Optional.empty(), service.find("other", List.of(NAMESPACE, RESOURCE_ID, DIMENSION), REGION));
    }

    /** The refusals other services answer with when they register a target or a policy for a caller. */
    @Test
    void theSharedChecksRefuseAsRegisteringATargetAndNamingAPolicyDo() {
        AwsException neither = assertThrows(AwsException.class,
                () -> ApplicationAutoScalingService.requireCapacityBounds(null, null));
        assertEquals("Minimum capacity must be specified", neither.getMessage());
        AwsException noMaximum = assertThrows(AwsException.class,
                () -> ApplicationAutoScalingService.requireCapacityBounds(1, null));
        assertEquals("Maximum capacity must be specified", noMaximum.getMessage());
        ApplicationAutoScalingService.requireCapacityBounds(1, 2);

        for (String blank : new String[] {null, "", "  "}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> ApplicationAutoScalingService.requirePolicyName(blank));
            assertEquals("PolicyName is required.", refused.getMessage());
            assertThrows(AwsException.class, () -> service.deleteScalingPolicy(blank, NAMESPACE, RESOURCE_ID,
                    DIMENSION, REGION));
        }
        ApplicationAutoScalingService.requirePolicyName("p");
    }

    private TargetTrackingConfiguration withCooldowns(TargetTrackingConfiguration config) {
        config.setScaleInCooldown(240);
        config.setScaleOutCooldown(60);
        return config;
    }
}
