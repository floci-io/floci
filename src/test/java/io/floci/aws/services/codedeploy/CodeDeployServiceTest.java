package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.codedeploy.model.OnPremisesInstance;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.ssm.SsmCommandService;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CodeDeployServiceTest {

    private static final Map<String, Object> SERVER_REVISION =
            Map.of("revisionType", "AppSpecContent", "appSpecContent", Map.of("content", "os: linux"));
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/CodeDeployRole";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    private LambdaService lambdaService;
    private SsmCommandService ssmCommandService;
    private Ec2Service ec2Service;
    private CodeDeployService service;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        ssmCommandService = mock(SsmCommandService.class);
        ec2Service = mock(Ec2Service.class);
        service = newService(Duration.ofHours(1));
    }

    private CodeDeployService newService(Duration hookCallbackTimeout) {
        return newService(hookCallbackTimeout, Clock.systemUTC());
    }

    private CodeDeployService newService(Duration hookCallbackTimeout, Clock clock) {
        CodeDeployService svc = new CodeDeployService(lambdaService, mock(EcsService.class),
                mock(ElbV2Service.class), ssmCommandService, ec2Service, JacksonConfig.jsonMapper(),
                new RegionResolver(REGION, ACCOUNT_ID), null, hookCallbackTimeout, clock);
        svc.initializeStorage();
        return svc;
    }

    @Test
    void applicationAndConfigurationUseTheDeploymentClock() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        CodeDeployService target = newService(Duration.ofHours(1), clock);
        double created = EpochSeconds.fromInstant(clock.instant());

        assertEquals(created, target.createApplication(REGION, "clock-app", "Server", null).getCreateTime());
        assertEquals(created, target.createDeploymentConfig(REGION, "clock-config",
                Map.of("type", "HOST_COUNT", "value", 1), "Server", null, null).getCreateTime());
    }

    @Test
    void aDeploymentRecordsItsRevisionOnAnApplicationAndGroupRenamedWhileItStarts() {
        CodeDeployService target = deployWhile(changed -> {
            changed.updateApplication(REGION, "racing-app", "renamed-app");
            changed.updateDeploymentGroup(REGION, "renamed-app", "group", "renamed-group", null, null, null);
        });

        assertEquals(List.of("renamed-group"), target.groupsTargeting(REGION, "renamed-app",
                target.getApplicationRevision(REGION, "renamed-app", SERVER_REVISION)));
    }

    @Test
    void aDeploymentRecordsNoRevisionForAnApplicationDeletedWhileItStarts() {
        CodeDeployService target = deployWhile(changed -> changed.deleteApplication(REGION, "racing-app"));

        target.createApplication(REGION, "racing-app", "Server", null);
        assertEquals("RevisionDoesNotExistException", assertThrows(AwsException.class,
                () -> target.getApplicationRevision(REGION, "racing-app", SERVER_REVISION)).getErrorCode());
    }

    /** Makes {@code change} when the deployment first reads the clock, which is after it looked its group up. */
    private CodeDeployService deployWhile(Consumer<CodeDeployService> change) {
        AtomicReference<Runnable> pending = new AtomicReference<>();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> {
            Runnable due = pending.getAndSet(null);
            if (due != null) {
                due.run();
            }
            return Instant.parse("2026-01-01T00:00:00Z");
        });
        CodeDeployService target = newService(Duration.ofHours(1), clock);
        target.createApplication(REGION, "racing-app", "Server", null);
        target.createDeploymentGroup(REGION, "racing-app", "group", null, ROLE_ARN, null, null);
        pending.set(() -> change.accept(target));
        target.createDeployment(REGION, "racing-app", "group", null, SERVER_REVISION, null);
        assertNull(pending.get());
        return target;
    }

    @Test
    void listDeploymentsBoundsTheCreationTimeOnEitherSide() {
        MutableClock clock = new MutableClock();
        CodeDeployService clocked = newService(Duration.ofHours(1), clock);
        clocked.createApplication(REGION, "range-app", "Server", null);
        clocked.createDeploymentGroup(REGION, "range-app", "group", null, ROLE_ARN, null, null);
        Map<String, Object> revision = Map.of("appSpecContent", Map.of("content", "os: linux"));
        Instant firstWindow = clock.instant();
        String first = clocked.createDeployment(REGION, "range-app", "group", null, revision, null);
        clock.advance(Duration.ofHours(2));
        Instant secondWindow = clock.instant();
        String second = clocked.createDeployment(REGION, "range-app", "group", null, revision, null);
        Instant between = firstWindow.plus(Duration.ofHours(1));

        assertEquals(List.of(first), clocked.listDeployments(REGION, "range-app", "group", List.of(),
                firstWindow.minusSeconds(60), between));
        assertEquals(List.of(second), clocked.listDeployments(REGION, "range-app", "group", List.of(),
                between, null));
        assertEquals(List.of(first), clocked.listDeployments(REGION, "range-app", "group", List.of(),
                null, between));
        assertEquals(Set.of(first, second), Set.copyOf(clocked.listDeployments(REGION, "range-app", "group",
                List.of(), null, secondWindow.plusSeconds(60))));
    }

    @Test
    void deletingAnApplicationDropsItsTags() {
        String arn = service.applicationArn(REGION, "tagged-app");
        service.createApplication(REGION, "tagged-app", "Server", List.of(Map.of("Key", "team", "Value", "core")));

        service.deleteApplication(REGION, "tagged-app");
        service.createApplication(REGION, "tagged-app", "Server", null);

        assertEquals(List.of(), service.listTagsForResource(arn));
    }

    @Test
    void deletingAnApplicationDeletesItsDeploymentGroupsAndTheirTags() {
        String groupArn = service.deploymentGroupArn(REGION, "grouped-app", "group");
        service.createApplication(REGION, "grouped-app", "Server", null);
        service.createDeploymentGroup(REGION, "grouped-app", "group", null, ROLE_ARN, Map.of(),
                List.of(Map.of("Key", "team", "Value", "core")));

        service.deleteApplication(REGION, "grouped-app");
        service.createApplication(REGION, "grouped-app", "Server", null);

        assertEquals(List.of(), service.listDeploymentGroups(REGION, "grouped-app"));
        assertEquals(List.of(), service.listTagsForResource(groupArn));
    }

    @Test
    void replacingDeploymentGroupSettingsClearsWhatTheNewSettingsLeaveOut() {
        service.createApplication(REGION, "replaced-app", "Server", null);
        String id = service.createDeploymentGroup(REGION, "replaced-app", "group", "CodeDeployDefault.AllAtOnce",
                ROLE_ARN, Map.of("ec2TagFilters", List.of(Map.of("Key", "role", "Type", "KEY_ONLY")),
                        "autoRollbackConfiguration", Map.of("enabled", true),
                        "terminationHookEnabled", true), null).getDeploymentGroupId();

        DeploymentGroup group = service.replaceDeploymentGroupSettings(REGION, "replaced-app", "group", null,
                "arn:aws:iam::000000000000:role/other", Map.of("deploymentStyle", Map.of("deploymentType", "IN_PLACE")));

        assertEquals(id, group.getDeploymentGroupId());
        assertEquals("CodeDeployDefault.OneAtATime", group.getDeploymentConfigName());
        assertEquals("arn:aws:iam::000000000000:role/other", group.getServiceRoleArn());
        assertEquals(Map.of("deploymentType", "IN_PLACE"), group.getDeploymentStyle());
        assertNull(group.getEc2TagFilters());
        assertNull(group.getAutoRollbackConfiguration());
        assertNull(group.getTerminationHookEnabled());
    }

    @Test
    void deploymentGroupAutoScalingGroupNamesReadBackAsObjects() {
        service.createApplication(REGION, "asg-app", "Server", null);
        DeploymentGroup group = service.createDeploymentGroup(REGION, "asg-app", "group", null, ROLE_ARN,
                Map.of("autoScalingGroups", List.of("web-asg")), null);

        assertEquals(List.of(Map.of("name", "web-asg")), group.getAutoScalingGroups());
    }

    @Test
    void createApplicationValidatesTheNameAndComputePlatformAsCodeDeployDoes() {
        assertEquals("ApplicationNameRequiredException", assertThrows(AwsException.class,
                () -> service.createApplication(REGION, null, null, null)).getErrorCode());
        assertEquals("ApplicationNameRequiredException", assertThrows(AwsException.class,
                () -> service.createApplication(REGION, "", null, null)).getErrorCode());
        assertEquals("InvalidApplicationNameException", assertThrows(AwsException.class,
                () -> service.createApplication(REGION, "a".repeat(101), null, null)).getErrorCode());
        assertEquals("InvalidApplicationNameException", assertThrows(AwsException.class,
                () -> service.createApplication(REGION, "has space", null, null)).getErrorCode());
        assertEquals("InvalidComputePlatformException", assertThrows(AwsException.class,
                () -> service.createApplication(REGION, "bad-platform", "Windows", null)).getErrorCode());

        for (String platform : List.of("Server", "Lambda", "ECS", "Kubernetes")) {
            assertEquals(platform, service.createApplication(REGION, "app-" + platform, platform, null)
                    .getComputePlatform());
        }
        assertEquals(100, service.createApplication(REGION, "a".repeat(100), null, null)
                .getApplicationName().length());
    }

    @Test
    void onPremisesRegistrationRefusesALiveNameAndKeepsTheFirstRecord() {
        OnPremisesInstance first = service.registerOnPremisesInstance(REGION, "dup-host", null, null);
        service.addTagsToOnPremisesInstances(REGION, List.of("dup-host"),
                List.of(Map.of("Key", "k", "Value", "v")));

        assertRefused("InstanceNameAlreadyRegisteredException",
                "The on-premises instance name is already registered: dup-host",
                () -> service.registerOnPremisesInstance(REGION, "dup-host", null, null));

        OnPremisesInstance kept = service.getOnPremisesInstance(REGION, "dup-host");
        assertEquals(first.getInstanceArn(), kept.getInstanceArn());
        assertEquals(1, kept.getTags().size());
    }

    @Test
    void onPremisesRegistrationUsesTheDeploymentClock() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        CodeDeployService target = newService(Duration.ofHours(1), clock);
        double registered = EpochSeconds.fromInstant(clock.instant());
        assertEquals(registered, target.registerOnPremisesInstance(REGION, "clock-host", null, null)
                .getRegisterTime());
    }

    @Test
    void serverDeploymentCreationAndCompletionUseTheDeploymentClock() {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        CodeDeployService target = newService(Duration.ofHours(1), clock);
        double created = EpochSeconds.fromInstant(clock.instant());

        target.registerOnPremisesInstance(REGION, "clock-deployment-host", null, null);
        when(ssmCommandService.isInstanceRegistered("clock-deployment-host", REGION)).thenReturn(true);
        when(ssmCommandService.sendCommandToInstance(eq("clock-deployment-host"),
                anyString(), anyMap(), eq(60), eq(REGION))).thenReturn("clock-command");
        when(ssmCommandService.getCommandInvocationStatus("clock-command", "clock-deployment-host", REGION))
                .thenReturn("Success");
        String id = createServerDeployment(target, "clock-deployment", "clock-group", 60);
        await().atMost(Duration.ofSeconds(5)).until(() ->
                "Succeeded".equals(target.getDeployment(REGION, id).getStatus())
                        && target.getDeployment(REGION, id).getCompleteTime() != null);
        Deployment deployment = target.getDeployment(REGION, id);

        assertEquals(created, deployment.getCreateTime());
        assertEquals(created, deployment.getStartTime());
        assertEquals(created, deployment.getCompleteTime());
    }

    @Test
    void tagChangesRacingDeregisterFailWithAwsErrorNeverNullPointer() throws Exception {
        List<Map<String, String>> tag = List.of(Map.of("Key", "k", "Value", "v"));
        AtomicReference<Throwable> unexpected = new AtomicReference<>();
        Thread churn = Thread.ofPlatform().start(() -> {
            for (int i = 0; i < 20000; i++) {
                service.registerOnPremisesInstance(REGION, "racing-host", null, null);
                service.deregisterOnPremisesInstance(REGION, "racing-host");
            }
        });
        while (churn.isAlive()) {
            try {
                service.addTagsToOnPremisesInstances(REGION, List.of("racing-host"), tag);
                service.removeTagsFromOnPremisesInstances(REGION, List.of("racing-host"), tag);
            } catch (AwsException expected) {
                // not registered at that instant: the AWS error is the correct answer
            } catch (Throwable t) {
                unexpected.compareAndSet(null, t);
                break;
            }
        }
        churn.join();
        assertNull(unexpected.get());
    }

    @Test
    void onPremisesTagFilterTypesMatchOnlyRequestedTags() {
        for (String name : List.of("red-team", "blue-team", "red-env", "untagged")) {
            service.registerOnPremisesInstance(REGION, name, null, null);
        }
        service.addTagsToOnPremisesInstances(REGION, List.of("red-team"),
                List.of(Map.of("Key", "team", "Value", "red")));
        service.addTagsToOnPremisesInstances(REGION, List.of("blue-team"),
                List.of(Map.of("Key", "team", "Value", "blue")));
        service.addTagsToOnPremisesInstances(REGION, List.of("red-env"),
                List.of(Map.of("Key", "env", "Value", "red")));

        assertEquals(Set.of("red-team", "red-env"), Set.copyOf(service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Value", "red", "Type", "VALUE_ONLY")))));
        assertEquals(Set.of("red-team", "red-env"), Set.copyOf(service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Key", "ignored", "Value", "red", "Type", "VALUE_ONLY")))));
        assertEquals(Set.of("red-team", "blue-team"), Set.copyOf(service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Key", "team", "Value", "ignored", "Type", "KEY_ONLY")))));
        assertEquals(List.of("red-team"), service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Key", "team", "Value", "red", "Type", "KEY_AND_VALUE"))));
        assertEquals(List.of(), service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Key", "team", "Type", "KEY_AND_VALUE"))));
        assertEquals(List.of(), service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Value", "red", "Type", "KEY_AND_VALUE"))));
        assertEquals(List.of("red-team"), service.listOnPremisesInstances(REGION, null,
                List.of(Map.of("Key", "team", "Value", "red"))));
    }

    @Test
    void keylessUntypedOnPremisesFilterStillSelectsRegisteredDeploymentTargets() {
        service.registerOnPremisesInstance(REGION, "matching-onprem", null, null);
        service.registerOnPremisesInstance(REGION, "untagged-onprem", null, null);
        service.addTagsToOnPremisesInstances(REGION, List.of("matching-onprem"),
                List.of(Map.of("Key", "team", "Value", "red")));
        service.createApplication(REGION, "keyless-filter-app", "Server", null);
        service.createDeploymentGroup(REGION, "keyless-filter-app", "group", null, ROLE_ARN,
                Map.of("onPremisesInstanceTagFilters", List.of(Map.of("Value", "red"))), null);

        String deploymentId = service.createDeployment(REGION, "keyless-filter-app", "group", null,
                Map.of("appSpecContent", Map.of("content", "os: linux")), null);

        assertEquals(Set.of("matching-onprem", "untagged-onprem"),
                Set.copyOf(service.listDeploymentTargets(REGION, deploymentId)));
    }

    @Test
    void listDeploymentTargetsFiltersBeforePagingAndScopesTheToken() throws Exception {
        List<String> names = IntStream.rangeClosed(0, 100).mapToObj(i -> "node-%03d".formatted(i)).toList();
        names.forEach(name -> service.registerOnPremisesInstance(REGION, name, null, null));
        service.createApplication(REGION, "targets", "Server", null);
        service.createDeploymentGroup(REGION, "targets", "group", null, ROLE_ARN, null, null);
        String id = service.createDeployment(REGION, "targets", "group", null, SERVER_REVISION, null);
        assertEquals("Succeeded", awaitTerminal(id, Duration.ofSeconds(5)).getStatus());

        Map<String, List<String>> filters = Map.of("TargetStatus", List.of("Failed", "Succeeded"));
        JsonNode first = listTargets(id, filters, null);
        assertEquals(JSON.valueToTree(names.subList(0, 100)), first.get("targetIds"));
        assertEquals(first, listTargets(id, Map.of("TargetStatus", List.of("Succeeded", "Failed")), null));
        assertTrue(first.hasNonNull("nextToken"));
        String token = first.get("nextToken").stringValue();
        assertEquals(JSON.valueToTree(Map.of("targetIds", names.subList(100, 101))),
                listTargets(id, filters, token));
        assertEquals(JSON.valueToTree(Map.of("targetIds", List.of())),
                listTargets(id, Map.of("TargetStatus", List.of("Failed")), null));

        assertEquals("SerializationException", listTargets(id, Map.of("TargetStatus", "Failed"), null)
                .path("__type").stringValue());
        String other = service.createDeployment(REGION, "targets", "group", null, SERVER_REVISION, null);
        assertRefused("InvalidNextTokenException", "Invalid nextToken.", () -> listTargets(other, filters, token));
        assertRefused("InvalidNextTokenException", "Invalid nextToken.",
                () -> listTargets(id, Map.of("TargetStatus", List.of("Succeeded")), token));
    }

    @Test
    void listDeploymentTargetsChecksTheDeploymentBeforeTheTokenAndFilters() {
        assertRefused("DeploymentIdRequiredException", "At least one deployment ID must be specified.",
                () -> listTargets(null, Map.of(), "broken"));
        assertRefused("DeploymentDoesNotExistException", "The deployment missing could not be found",
                () -> listTargets("missing", Map.of("Bad", List.of("Bad")), "broken"));
        service.createApplication(REGION, "empty", "Server", null);
        service.createDeploymentGroup(REGION, "empty", "group", null, ROLE_ARN, null, null);
        String id = service.createDeployment(REGION, "empty", "group", null, SERVER_REVISION, null);
        assertRefused("InvalidNextTokenException", "Invalid nextToken.", () -> listTargets(id, Map.of(), "broken"));
        assertRefused("InvalidTargetFilterNameException", "The target filter name is invalid.",
                () -> listTargets(id, Map.of("Status", List.of("Succeeded")), null));
        assertRefused("InvalidInstanceStatusException", "The specified instance status does not exist.",
                () -> listTargets(id, Map.of("TargetStatus", List.of("Bad")), null));
        assertRefused("InvalidInstanceTypeException",
                "An invalid instance type was specified for instances in a blue/green deployment. "
                        + "Valid values include \"Blue\" for an original environment and \"Green\" for a replacement environment.",
                () -> listTargets(id, Map.of("ServerInstanceLabel", List.of("Red")), null));
        assertRefused("InvalidDeploymentInstanceTypeException",
                "An instance type was specified for an in-place deployment. "
                        + "Instance types are supported for blue/green deployments only.",
                () -> listTargets(id, Map.of("ServerInstanceLabel", List.of("Green")), null));
    }

    private JsonNode listTargets(String id, Map<String, ?> filters, String token) throws Exception {
        CodeDeployJsonHandler handler = new CodeDeployJsonHandler(service, JSON);
        JsonNode request = JSON.createObjectNode().put("deploymentId", id).put("nextToken", token)
                .set("targetFilters", JSON.valueToTree(filters));
        return JSON.valueToTree(handler.handle("ListDeploymentTargets", request, REGION).getEntity());
    }

    @Test
    void deploymentGroupMatchesAnyOnPremisesTagFilterWithoutChangingListFiltering() {
        for (String name : List.of("team-only", "role-only", "both", "neither")) {
            service.registerOnPremisesInstance(REGION, name, null, null);
        }
        service.addTagsToOnPremisesInstances(REGION, List.of("team-only", "both"),
                List.of(Map.of("Key", "team", "Value", "red")));
        service.addTagsToOnPremisesInstances(REGION, List.of("role-only", "both"),
                List.of(Map.of("Key", "role", "Value", "web")));
        List<Map<String, String>> filters = List.of(
                Map.of("Key", "team", "Value", "red", "Type", "KEY_AND_VALUE"),
                Map.of("Key", "role", "Value", "web", "Type", "KEY_AND_VALUE"));

        assertEquals(Set.of("both"), Set.copyOf(service.listOnPremisesInstances(REGION, null, filters)));
        service.createApplication(REGION, "any-filter-app", "Server", null);
        service.createDeploymentGroup(REGION, "any-filter-app", "group", null, ROLE_ARN,
                Map.of("onPremisesInstanceTagFilters", filters), null);

        String deploymentId = service.createDeployment(REGION, "any-filter-app", "group", null,
                Map.of("appSpecContent", Map.of("content", "os: linux")), null);

        assertEquals(Set.of("team-only", "role-only", "both"),
                Set.copyOf(service.listDeploymentTargets(REGION, deploymentId)));
    }

    @Test
    void ec2DeploymentGroupMatchesAnyKeyAndValueFilter() {
        stubEc2Instances();

        assertEquals(Set.of("i-team", "i-role", "i-both"), ec2DeploymentTargets("ec2-any-app", List.of(
                Map.of("Key", "team", "Value", "red", "Type", "KEY_AND_VALUE"),
                Map.of("Key", "role", "Value", "web", "Type", "KEY_AND_VALUE"))));
    }

    @Test
    void ec2DeploymentGroupHonorsKeyOnlyAndValueOnlyFilters() {
        stubEc2Instances();

        assertEquals(Set.of("i-team", "i-both", "i-team-blue"),
                ec2DeploymentTargets("ec2-key-only-app", List.of(
                        Map.of("Key", "team", "Value", "ignored", "Type", "KEY_ONLY"))));
        assertEquals(Set.of("i-role", "i-both", "i-env-web"),
                ec2DeploymentTargets("ec2-value-only-app", List.of(
                        Map.of("Key", "ignored", "Value", "web", "Type", "VALUE_ONLY"))));
        assertEquals(Set.of("i-role", "i-both"),
                ec2DeploymentTargets("ec2-default-type-app", List.of(Map.of("Key", "role", "Value", "web"))));
    }

    @Test
    void ec2DeploymentGroupDoesNotPassNullInstanceIdsToDescribeInstances() {
        stubEc2Instances();
        ec2DeploymentTargets("ec2-lookup-app", List.of(Map.of("Key", "team", "Value", "red")));

        verify(ec2Service).describeInstances(eq(REGION), eq(List.of()), eq(Map.of()));
    }

    private Set<String> ec2DeploymentTargets(String appName, List<Map<String, String>> filters) {
        service.createApplication(REGION, appName, "Server", null);
        service.createDeploymentGroup(REGION, appName, "group", null, ROLE_ARN,
                Map.of("ec2TagFilters", filters), null);
        String deploymentId = service.createDeployment(REGION, appName, "group", null,
                Map.of("appSpecContent", Map.of("content", "os: linux")), null);
        return Set.copyOf(service.listDeploymentTargets(REGION, deploymentId));
    }

    private void stubEc2Instances() {
        Reservation reservation = new Reservation();
        reservation.setInstances(List.of(
                ec2Instance("i-team", new Tag("team", "red")),
                ec2Instance("i-role", new Tag("role", "web")),
                ec2Instance("i-both", new Tag("team", "red"), new Tag("role", "web")),
                ec2Instance("i-team-blue", new Tag("team", "blue")),
                ec2Instance("i-env-web", new Tag("env", "web")),
                ec2Instance("i-neither", new Tag("env", "qa"))));
        when(ec2Service.describeInstances(eq(REGION), anyList(), anyMap()))
                .thenReturn(List.of(reservation));
    }

    private Instance ec2Instance(String id, Tag... tags) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setTags(List.of(tags));
        return instance;
    }

    // ---- Server platform (SSM) hooks ---------------------------------------------------

    @Test
    void missingSsmInstanceFailsHook() {
        service.registerOnPremisesInstance(REGION, "instance-1", "arn:aws:sts::000000000000:session/s",
                "arn:aws:iam::000000000000:user/u");
        when(ssmCommandService.isInstanceRegistered("instance-1", REGION)).thenReturn(false);

        String deploymentId = createServerDeployment("app-missing-ssm", "group-missing-ssm", 30);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HEALTH_CONSTRAINTS", deployment.getErrorInformation().get("code"));
        Map<String, Object> event = instanceTargetEvent(deploymentId, "instance-1", "ApplicationStart");
        assertEquals("Failed", event.get("status"));
        Map<String, String> diagnostics = diagnosticsOf(event);
        assertEquals("UnknownError", diagnostics.get("errorCode"));
        assertEquals("CodeDeploy agent was not able to receive the lifecycle event. Check the CodeDeploy agent "
                        + "logs on your host and make sure the agent is running and can connect to the CodeDeploy server.",
                diagnostics.get("message"));
    }

    @Test
    void ssmCommandFailureFailsHook() {
        service.registerOnPremisesInstance(REGION, "instance-1", "arn:aws:sts::000000000000:session/s",
                "arn:aws:iam::000000000000:user/u");
        when(ssmCommandService.isInstanceRegistered("instance-1", REGION)).thenReturn(true);
        when(ssmCommandService.sendCommandToInstance(eq("instance-1"), anyString(), any(), eq(30), eq(REGION)))
                .thenReturn("cmd-1");
        when(ssmCommandService.getCommandInvocationStatus("cmd-1", "instance-1", REGION)).thenReturn("Failed");

        String deploymentId = createServerDeployment("app-ssm-failure", "group-ssm-failure", 30);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HEALTH_CONSTRAINTS", deployment.getErrorInformation().get("code"));
        Map<String, Object> event = instanceTargetEvent(deploymentId, "instance-1", "ApplicationStart");
        assertEquals("Failed", event.get("status"));
        Map<String, String> diagnostics = diagnosticsOf(event);
        assertEquals("ScriptFailed", diagnostics.get("errorCode"));
        assertEquals("Script at specified location: scripts/start_server.sh failed with SSM command status Failed",
                diagnostics.get("message"));
    }

    @Test
    void ssmScriptTimeoutFailsHook() {
        service.registerOnPremisesInstance(REGION, "instance-1", "arn:aws:sts::000000000000:session/s",
                "arn:aws:iam::000000000000:user/u");
        when(ssmCommandService.isInstanceRegistered("instance-1", REGION)).thenReturn(true);
        when(ssmCommandService.sendCommandToInstance(eq("instance-1"), anyString(), any(), eq(1), eq(REGION)))
                .thenReturn("cmd-timeout");
        when(ssmCommandService.getCommandInvocationStatus("cmd-timeout", "instance-1", REGION))
                .thenReturn("InProgress");

        String deploymentId = createServerDeployment("app-ssm-timeout", "group-ssm-timeout", 1);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        Map<String, Object> event = instanceTargetEvent(deploymentId, "instance-1", "ApplicationStart");
        Map<String, String> diagnostics = diagnosticsOf(event);
        assertEquals("ScriptTimedOut", diagnostics.get("errorCode"));
        assertEquals("Script at specified location: scripts/start_server.sh failed to complete in 1 seconds",
                diagnostics.get("message"));
    }

    @Test
    void ssmScriptRunningPastThirtySecondsWithinDeclaredTimeoutSucceeds() {
        MutableClock clock = new MutableClock();
        CodeDeployService clockedService = newService(Duration.ofHours(1), clock);
        clockedService.registerOnPremisesInstance(REGION, "instance-1", "arn:aws:sts::000000000000:session/s",
                "arn:aws:iam::000000000000:user/u");
        when(ssmCommandService.isInstanceRegistered("instance-1", REGION)).thenReturn(true);
        when(ssmCommandService.sendCommandToInstance(eq("instance-1"), anyString(), any(), eq(300), eq(REGION)))
                .thenReturn("cmd-long");
        AtomicInteger polls = new AtomicInteger();
        when(ssmCommandService.getCommandInvocationStatus("cmd-long", "instance-1", REGION))
                .thenAnswer(invocation -> {
                    clock.advance(Duration.ofSeconds(20));
                    return polls.incrementAndGet() < 3 ? "InProgress" : "Success";
                });

        String deploymentId = createServerDeployment(clockedService, "app-ssm-long", "group-ssm-long", 300);

        Deployment deployment = awaitTerminal(clockedService, deploymentId, Duration.ofSeconds(5));

        assertEquals("Succeeded", deployment.getStatus());
    }

    // ---- Lambda platform hooks ----------------------------------------------------------

    @Test
    void lambdaHookInvocationFailureMarksHookFailed() {
        createLambdaAppAndGroup("app-invoke-fail", "group-invoke-fail");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenThrow(new RuntimeException("function not found"));

        String deploymentId = createLambdaDeployment("app-invoke-fail", "group-invoke-fail", "beforeHook", null);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HOOK_EXECUTION_FAILURE", deployment.getErrorInformation().get("code"));
        Map<String, Object> event = lambdaTargetEvent(deploymentId, "BeforeAllowTraffic");
        assertEquals("Failed", event.get("status"));
        Map<String, String> diagnostics = diagnosticsOf(event);
        assertEquals("UnknownError", diagnostics.get("errorCode"));
        assertEquals("Lambda function beforeHook could not be invoked: function not found",
                diagnostics.get("message"));
    }

    @Test
    void lambdaHookFunctionErrorMarksHookFailed() {
        createLambdaAppAndGroup("app-function-error", "group-function-error");
        InvokeResult erroring = new InvokeResult(200, "Unhandled", new byte[0], null, "req-1");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(erroring);

        String deploymentId = createLambdaDeployment("app-function-error", "group-function-error", "beforeHook", null);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HOOK_EXECUTION_FAILURE", deployment.getErrorInformation().get("code"));
        Map<String, Object> event = lambdaTargetEvent(deploymentId, "BeforeAllowTraffic");
        assertEquals("Failed", event.get("status"));
        Map<String, String> diagnostics = diagnosticsOf(event);
        assertEquals("UnknownError", diagnostics.get("errorCode"));
        assertEquals("Lambda function beforeHook returned a function error: Unhandled",
                diagnostics.get("message"));
    }

    @Test
    void explicitSuccessfulCallbackMarksHookSucceeded() {
        createLambdaAppAndGroup("app-explicit-success", "group-explicit-success");
        InvokeResult cleanInvoke = new InvokeResult(200, null, new byte[0], null, "req-2");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    byte[] payload = invocation.getArgument(2);
                    service.putLifecycleEventHookExecutionStatus("ignored", executionIdFrom(payload), "Succeeded");
                    return cleanInvoke;
                });

        String deploymentId = createLambdaDeployment("app-explicit-success", "group-explicit-success", "beforeHook", null);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Succeeded", deployment.getStatus());
    }

    @Test
    void lambdaHookCallbackTimeoutFailsHook() {
        CodeDeployService shortTimeoutService = newService(Duration.ofSeconds(1));
        shortTimeoutService.createApplication(REGION, "app-hook-timeout", "Lambda", null);
        shortTimeoutService.createDeploymentGroup(REGION, "app-hook-timeout", "group-hook-timeout",
                "CodeDeployDefault.LambdaAllAtOnce", ROLE_ARN, null, null);
        InvokeResult cleanInvoke = new InvokeResult(200, null, new byte[0], null, "req-3");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(cleanInvoke);

        String deploymentId = shortTimeoutService.createDeployment(REGION, "app-hook-timeout",
                "group-hook-timeout", null, lambdaRevision("beforeHook", null), "no callback ever arrives");

        Deployment deployment = awaitTerminal(shortTimeoutService, deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HOOK_EXECUTION_FAILURE", deployment.getErrorInformation().get("code"));
        Map<String, Object> event = lambdaTargetEvent(shortTimeoutService, deploymentId, "BeforeAllowTraffic");
        assertEquals("Failed", event.get("status"));
        Map<String, String> diagnostics = diagnosticsOf(event);
        assertEquals("UnknownError", diagnostics.get("errorCode"));
        assertEquals("Lambda function beforeHook did not call PutLifecycleEventHookExecutionStatus within 1 seconds",
                diagnostics.get("message"));
    }

    @Test
    void stopDeploymentDuringHookWaitEndsAsStopped() {
        createLambdaAppAndGroup("app-stop-during-wait", "group-stop-during-wait");
        InvokeResult cleanInvoke = new InvokeResult(200, null, new byte[0], null, "req-6");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(cleanInvoke);

        String deploymentId = createLambdaDeployment("app-stop-during-wait", "group-stop-during-wait",
                "beforeHook", null);

        // Wait until the hook has actually been invoked so the stop lands during the callback wait.
        await().atMost(Duration.ofSeconds(2)).untilAsserted(() ->
                verify(lambdaService).invoke(eq(REGION), eq("beforeHook"), any(byte[].class), any()));
        service.stopDeployment(REGION, deploymentId);

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Stopped", deployment.getStatus());
        Map<String, Object> event = lambdaTargetEvent(deploymentId, "BeforeAllowTraffic");
        assertEquals("Skipped", event.get("status"));
    }

    @Test
    void failedDeploymentPublishesStatusOnlyAfterCompletionMetadata() {
        AtomicReference<String> id = new AtomicReference<>();
        AtomicBoolean observedIncompleteFailure = new AtomicBoolean();
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> {
            String deploymentId = id.get();
            if (deploymentId != null) {
                Deployment deployment = service.getDeployment(REGION, deploymentId);
                if ("Failed".equals(deployment.getStatus())
                        && (deployment.getCompleteTime() == null || deployment.getErrorInformation() == null)) {
                    observedIncompleteFailure.set(true);
                }
            }
            return Instant.parse("2026-01-01T00:00:00Z");
        });
        service = newService(Duration.ofHours(1), clock);
        createLambdaAppAndGroup("app-publish", "group-publish");
        InvokeResult cleanInvoke = new InvokeResult(200, null, new byte[0], null, "req-publish");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    byte[] payload = invocation.getArgument(2);
                    id.set(JSON.readTree(payload).get("DeploymentId").asString());
                    service.putLifecycleEventHookExecutionStatus("ignored", executionIdFrom(payload), "Failed");
                    return cleanInvoke;
                });

        String deploymentId = createLambdaDeployment("app-publish", "group-publish", "beforeHook", null);
        // Read status before error metadata to acquire the worker's terminal publication.
        // The clock flag also lets the old, broken publication fail before metadata is visible.
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            Deployment observed = service.getDeployment(REGION, deploymentId);
            return observedIncompleteFailure.get()
                    || ("Failed".equals(observed.getStatus()) && observed.getErrorInformation() != null);
        });

        assertFalse(observedIncompleteFailure.get(), "Failed status was published before its completion metadata");
        Deployment deployment = service.getDeployment(REGION, deploymentId);
        assertEquals("Failed", deployment.getStatus());
        assertNotNull(deployment.getCompleteTime());
        assertEquals("HOOK_EXECUTION_FAILURE", deployment.getErrorInformation().get("code"));
    }

    @Test
    void failedBeforeAllowTrafficHookPreventsTrafficShift() {
        createLambdaAppAndGroup("app-no-progress", "group-no-progress");
        InvokeResult cleanInvoke = new InvokeResult(200, null, new byte[0], null, "req-4");
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    byte[] payload = invocation.getArgument(2);
                    service.putLifecycleEventHookExecutionStatus("ignored", executionIdFrom(payload), "Failed");
                    return cleanInvoke;
                });

        String deploymentId = createLambdaDeployment("app-no-progress", "group-no-progress", "beforeHook", "afterHook");

        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));

        assertEquals("Failed", deployment.getStatus());
        assertEquals("HOOK_EXECUTION_FAILURE", deployment.getErrorInformation().get("code"));
        Map<String, Object> beforeAllowTrafficEvent = lambdaTargetEvent(deploymentId, "BeforeAllowTraffic");
        assertEquals("Failed", beforeAllowTrafficEvent.get("status"));
        assertEquals("Lambda function beforeHook reported that lifecycle event BeforeAllowTraffic failed",
                diagnosticsOf(beforeAllowTrafficEvent).get("message"));
        verify(lambdaService, never()).invoke(eq(REGION), eq("afterHook"), any(byte[].class), any());
        verify(lambdaService, never()).updateAlias(anyString(), anyString(), anyString(), anyString(), any(), any());
        List<String> recordedEvents = lambdaTargetEvents(deploymentId).stream()
                .map(e -> (String) e.get("lifecycleEventName"))
                .toList();
        assertTrue(recordedEvents.contains("BeforeAllowTraffic"));
        assertFalse(recordedEvents.contains("AllowTraffic"), "AllowTraffic must not run after a failed hook");
        assertFalse(recordedEvents.contains("AfterAllowTraffic"), "AfterAllowTraffic must not run after a failed hook");
    }

    @Test
    void lateLifecycleCallbackAfterDeploymentTerminalIsNoOp() {
        createLambdaAppAndGroup("app-late-callback", "group-late-callback");
        InvokeResult cleanInvoke = new InvokeResult(200, null, new byte[0], null, "req-5");
        AtomicReference<String> capturedExecutionId = new AtomicReference<>();
        when(lambdaService.invoke(eq(REGION), eq("beforeHook"), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenAnswer(invocation -> {
                    byte[] payload = invocation.getArgument(2);
                    String executionId = executionIdFrom(payload);
                    capturedExecutionId.set(executionId);
                    service.putLifecycleEventHookExecutionStatus("ignored", executionId, "Succeeded");
                    return cleanInvoke;
                });

        String deploymentId = createLambdaDeployment("app-late-callback", "group-late-callback", "beforeHook", null);
        Deployment deployment = awaitTerminal(deploymentId, Duration.ofSeconds(5));
        assertEquals("Succeeded", deployment.getStatus());

        service.putLifecycleEventHookExecutionStatus("ignored", capturedExecutionId.get(), "Failed");

        assertEquals("Succeeded", service.getDeployment(REGION, deploymentId).getStatus());
    }

    // ---- Helpers --------------------------------------------------------------------------

    private String createServerDeployment(String appName, String groupName, int timeoutSeconds) {
        return createServerDeployment(service, appName, groupName, timeoutSeconds);
    }

    private String createServerDeployment(CodeDeployService target, String appName, String groupName,
                                          int timeoutSeconds) {
        target.createApplication(REGION, appName, "Server", null);
        target.createDeploymentGroup(REGION, appName, groupName, "CodeDeployDefault.AllAtOnce", ROLE_ARN, null, null);
        String appSpec = """
                os: linux
                hooks:
                  ApplicationStart:
                    - location: scripts/start_server.sh
                      timeout: %d
                """.formatted(timeoutSeconds);
        Map<String, Object> revision = Map.of("revisionType", "AppSpecContent",
                "appSpecContent", Map.of("content", appSpec));
        return target.createDeployment(REGION, appName, groupName, null, revision, "server hook test");
    }

    private void createLambdaAppAndGroup(String appName, String groupName) {
        service.createApplication(REGION, appName, "Lambda", null);
        service.createDeploymentGroup(REGION, appName, groupName,
                "CodeDeployDefault.LambdaAllAtOnce", ROLE_ARN, null, null);
    }

    private String createLambdaDeployment(String appName, String groupName, String beforeHook, String afterHook) {
        return service.createDeployment(REGION, appName, groupName, null,
                lambdaRevision(beforeHook, afterHook), "lambda hook test");
    }

    private Map<String, Object> lambdaRevision(String beforeHook, String afterHook) {
        StringBuilder hooks = new StringBuilder("[");
        if (beforeHook != null) {
            hooks.append("{\"BeforeAllowTraffic\":\"").append(beforeHook).append("\"}");
        }
        if (afterHook != null) {
            if (hooks.length() > 1) {
                hooks.append(",");
            }
            hooks.append("{\"AfterAllowTraffic\":\"").append(afterHook).append("\"}");
        }
        hooks.append("]");
        String content = """
                {
                  "version": "0.0",
                  "Resources": [
                    {"myFunc": {"Type": "AWS::Lambda::Function", "Properties": {
                      "Name": "myFunc", "Alias": "live", "CurrentVersion": "1", "TargetVersion": "2"
                    }}}
                  ],
                  "Hooks": %s
                }
                """.formatted(hooks);
        return Map.of("revisionType", "AppSpecContent", "appSpecContent", Map.of("content", content));
    }

    private static String executionIdFrom(byte[] payload) {
        try {
            JsonNode node = JSON.readTree(payload);
            return node.get("LifecycleEventHookExecutionId").asString();
        } catch (Exception e) {
            throw new IllegalStateException("Could not parse hook payload", e);
        }
    }

    private Deployment awaitTerminal(String deploymentId, Duration atMost) {
        return awaitTerminal(service, deploymentId, atMost);
    }

    private Deployment awaitTerminal(CodeDeployService target, String deploymentId, Duration atMost) {
        await().atMost(atMost).pollInterval(Duration.ofMillis(25)).until(() ->
                isTerminal(target.getDeployment(REGION, deploymentId).getStatus()));
        return target.getDeployment(REGION, deploymentId);
    }

    private boolean isTerminal(String status) {
        return "Succeeded".equals(status) || "Failed".equals(status) || "Stopped".equals(status);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> instanceTargetEvent(String deploymentId, String targetId, String eventName) {
        Map<String, Object> target = service.batchGetDeploymentTargets(REGION, deploymentId, List.of(targetId)).get(0);
        Map<String, Object> instanceTarget = (Map<String, Object>) target.get("instanceTarget");
        List<Map<String, Object>> events = (List<Map<String, Object>>) instanceTarget.get("lifecycleEvents");
        return events.stream()
                .filter(e -> eventName.equals(e.get("lifecycleEventName")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No lifecycle event named " + eventName));
    }

    private Map<String, Object> lambdaTargetEvent(String deploymentId, String eventName) {
        return lambdaTargetEvent(service, deploymentId, eventName);
    }

    private Map<String, Object> lambdaTargetEvent(CodeDeployService target, String deploymentId, String eventName) {
        return lambdaTargetEvents(target, deploymentId).stream()
                .filter(e -> eventName.equals(e.get("lifecycleEventName")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No lifecycle event named " + eventName));
    }

    private List<Map<String, Object>> lambdaTargetEvents(String deploymentId) {
        return lambdaTargetEvents(service, deploymentId);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> lambdaTargetEvents(CodeDeployService target, String deploymentId) {
        Map<String, Object> targetMap = target.batchGetDeploymentTargets(REGION, deploymentId, List.of()).get(0);
        Map<String, Object> lambdaTarget = (Map<String, Object>) targetMap.get("lambdaTarget");
        return (List<Map<String, Object>>) lambdaTarget.get("lifecycleEvents");
    }

    @Test
    void listDeploymentGroupsWithoutApplicationNameThrowsApplicationNameRequired() {
        AwsException missing = assertThrows(AwsException.class,
                () -> service.listDeploymentGroups("us-east-1", null));
        assertEquals("ApplicationNameRequiredException", missing.getErrorCode());
        assertEquals(400, missing.getHttpStatus());
        AwsException empty = assertThrows(AwsException.class,
                () -> service.listDeploymentGroups("us-east-1", ""));
        assertEquals("ApplicationNameRequiredException", empty.getErrorCode());
    }

    @Test
    void listDeploymentGroupsWithWhitespaceApplicationNameThrowsInvalidApplicationName() {
        AwsException blank = assertThrows(AwsException.class,
                () -> service.listDeploymentGroups("us-east-1", " "));
        assertEquals("InvalidApplicationNameException", blank.getErrorCode());
        assertEquals(400, blank.getHttpStatus());
    }

    @Test
    void listDeploymentGroupsForUnknownApplicationStillThrowsDoesNotExist() {
        AwsException unknown = assertThrows(AwsException.class,
                () -> service.listDeploymentGroups("us-east-1", "nope"));
        assertEquals("ApplicationDoesNotExistException", unknown.getErrorCode());
    }

    @Test
    void applicationErrorsUseAwsMessages() {
        service.createApplication(REGION, "app-a", "Server", null);
        service.createApplication(REGION, "app-b", "Lambda", null);
        assertRefused("ApplicationAlreadyExistsException", "app-a already exists.",
                () -> service.createApplication(REGION, "app-a", "Server", null));
        assertRefused("ApplicationAlreadyExistsException",
                "The application name: app-b you want to update to already exist",
                () -> service.updateApplication(REGION, "app-a", "app-b"));
        assertRefused("ApplicationDoesNotExistException", "No application found for name: ghost",
                () -> service.getApplication(REGION, "ghost"));
        assertRefused("ApplicationDoesNotExistException", "No application found for name: ghost",
                () -> service.updateApplication(REGION, "ghost", "x"));
    }

    @Test
    void renameMovesApplicationAndDeleteIsIdempotent() {
        service.createApplication(REGION, "old-app", "Server", null);
        service.updateApplication(REGION, "old-app", "new-app");
        assertEquals("Server", service.getApplication(REGION, "new-app").getComputePlatform());
        assertRefused("ApplicationDoesNotExistException", "No application found for name: old-app",
                () -> service.getApplication(REGION, "old-app"));
        service.deleteApplication(REGION, "new-app");
        service.deleteApplication(REGION, "new-app");
        assertFalse(service.listApplications(REGION).contains("new-app"));
    }

    @Test
    void deploymentGroupErrorsUseAwsMessages() {
        service.createApplication(REGION, "dg-app", "Server", null);
        service.createDeploymentGroup(REGION, "dg-app", "g1", null, ROLE_ARN, Map.of(), null);
        assertRefused("DeploymentGroupAlreadyExistsException",
                "An Deployment Group with the name g1 already exists for this application.",
                () -> service.createDeploymentGroup(REGION, "dg-app", "g1", null, ROLE_ARN, Map.of(), null));
        assertRefused("DeploymentGroupDoesNotExistException", "No Deployment Group found for name: nogroup",
                () -> service.getDeploymentGroup(REGION, "dg-app", "nogroup"));
        assertRefused("DeploymentGroupDoesNotExistException", "No Deployment Group found for name: nogroup",
                () -> service.createDeployment(REGION, "dg-app", "nogroup", null, Map.of(), null));
        service.deleteDeploymentGroup(REGION, "dg-app", "nogroup");
    }

    @Test
    void createDeploymentGroupRejectsUnknownDeploymentConfigAndCreatesNothing() {
        service.createApplication(REGION, "cfg-app", "Server", null);
        assertRefused("DeploymentConfigDoesNotExistException", "No deployment configuration found for name: nocfg",
                () -> service.createDeploymentGroup(REGION, "cfg-app", "g", "nocfg", ROLE_ARN, Map.of(), null));
        assertTrue(service.listDeploymentGroups(REGION, "cfg-app").isEmpty());
        service.createDeploymentGroup(REGION, "cfg-app", "g", "CodeDeployDefault.AllAtOnce", ROLE_ARN, Map.of(), null);
        assertEquals("CodeDeployDefault.AllAtOnce",
                service.getDeploymentGroup(REGION, "cfg-app", "g").getDeploymentConfigName());
    }

    @Test
    void deploymentConfigErrorsUseAwsMessages() {
        service.createDeploymentConfig(REGION, "cfg", Map.of("type", "HOST_COUNT", "value", 1), "Server", null, null);
        assertRefused("DeploymentConfigAlreadyExistsException", "cfg already exists.",
                () -> service.createDeploymentConfig(REGION, "cfg", Map.of("type", "HOST_COUNT", "value", 42),
                        "Server", null, null));
        assertEquals(1, service.getDeploymentConfig(REGION, "cfg").getMinimumHealthyHosts().get("value"));
        assertRefused("InvalidOperationException", "Can not delete a predefined deployment configuration",
                () -> service.deleteDeploymentConfig(REGION, "CodeDeployDefault.OneAtATime"));
        assertEquals("CodeDeployDefault.OneAtATime",
                service.getDeploymentConfig(REGION, "CodeDeployDefault.OneAtATime").getDeploymentConfigName());
        assertTrue(service.listDeploymentConfigs(REGION).contains("CodeDeployDefault.OneAtATime"));
        service.deleteDeploymentConfig(REGION, "cfg");
        service.deleteDeploymentConfig(REGION, "cfg");
        assertRefused("DeploymentConfigDoesNotExistException", "No deployment configuration found for name: cfg",
                () -> service.getDeploymentConfig(REGION, "cfg"));
    }

    @Test
    void updateDeploymentGroupRejectsUnknownConfigAndDeleteSurvivesMissingApplication() {
        service.createApplication(REGION, "upd-app", "Server", null);
        service.createDeploymentGroup(REGION, "upd-app", "g", null, ROLE_ARN, Map.of(), null);
        assertRefused("DeploymentConfigDoesNotExistException", "No deployment configuration found for name: nocfg",
                () -> service.updateDeploymentGroup(REGION, "upd-app", "g", null, "nocfg", null, Map.of()));
        assertEquals("CodeDeployDefault.OneAtATime",
                service.getDeploymentGroup(REGION, "upd-app", "g").getDeploymentConfigName());
        service.deleteApplication(REGION, "upd-app");
        service.deleteDeploymentGroup(REGION, "upd-app", "g");
    }

    @Test
    void getDeploymentUnknownIdUsesAwsMessage() {
        assertRefused("DeploymentDoesNotExistException", "The deployment d-NOPE could not be found",
                () -> service.getDeployment(REGION, "d-NOPE"));
    }

    @Test
    void deregisterOnPremisesInstanceRemovesRecordAndIsRepeatable() {
        service.registerOnPremisesInstance(REGION, "host-1", null, "arn:aws:iam::000000000000:user/u");
        service.deregisterOnPremisesInstance(REGION, "host-1");
        assertRefused("InstanceNotRegisteredException", "The requested host does not exist. Host: host-1",
                () -> service.getOnPremisesInstance(REGION, "host-1"));
        assertTrue(service.listOnPremisesInstances(REGION, null, null).isEmpty());
        service.deregisterOnPremisesInstance(REGION, "host-1");
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.deregisterOnPremisesInstance(REGION, ""));
    }

    @Test
    void getOnPremisesInstanceWithEmptyNameAnswersInstanceNameRequired() {
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.getOnPremisesInstance(REGION, ""));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.getOnPremisesInstance(REGION, "  "));
    }

    @Test
    void deregisterOnPremisesInstanceRefusesMalformedAndReservedNames() {
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.deregisterOnPremisesInstance(REGION, "  "));
        assertRefused("InvalidInstanceNameException", "Host name cannot start with \"i-\"",
                () -> service.deregisterOnPremisesInstance(REGION, "i-1234567890abcdef0"));
        assertRefused("InvalidInstanceNameException", "Host name cannot start with \"i-\"",
                () -> service.deregisterOnPremisesInstance(REGION, "I-ABC"));
        assertRefused("InvalidInstanceNameException", "Instance name contains invalid characters.",
                () -> service.deregisterOnPremisesInstance(REGION, "bad name!"));
        service.deregisterOnPremisesInstance(REGION, "never-registered");
        assertRefused("InvalidInstanceNameException", "Host name cannot start with \"i-\"",
                () -> service.registerOnPremisesInstance(REGION, "i-abc", null, "arn:aws:iam::000000000000:user/u"));
        assertRefused("InvalidInstanceNameException", "Host name cannot start with \"i-\"",
                () -> service.getOnPremisesInstance(REGION, "i-abc"));
        assertRefused("InvalidInstanceNameException", "Instance name contains invalid characters.",
                () -> service.batchGetOnPremisesInstances(REGION, List.of("ok", "bad name")));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.registerOnPremisesInstance(REGION, null, null, "arn:aws:iam::000000000000:user/u"));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.batchGetOnPremisesInstances(REGION, List.of()));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.batchGetOnPremisesInstances(REGION, List.of("ok", " ")));
        assertRefused("BatchLimitExceededException", "BatchGet size limit is 100",
                () -> service.batchGetOnPremisesInstances(REGION,
                        IntStream.range(0, 101).mapToObj(i -> "h" + i).toList()));
    }

    @Test
    void onPremisesTagOpsRefuseMalformedAndReservedNames() {
        List<Map<String, String>> tags = List.of(Map.of("Key", "k", "Value", "v"));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.addTagsToOnPremisesInstances(REGION, List.of(" "), tags));
        assertRefused("InvalidInstanceNameException", "Host name cannot start with \"i-\"",
                () -> service.addTagsToOnPremisesInstances(REGION, List.of("i-123"), tags));
        assertRefused("InvalidInstanceNameException", "Instance name contains invalid characters.",
                () -> service.removeTagsFromOnPremisesInstances(REGION, List.of("bad name"), tags));
    }

    @Test
    void onPremisesTagOpsRefuseAnEmptyNameList() {
        List<Map<String, String>> tags = List.of(Map.of("Key", "k", "Value", "v"));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.addTagsToOnPremisesInstances(REGION, List.of(), tags));
        assertRefused("InstanceNameRequiredException", "Instance name is missing",
                () -> service.removeTagsFromOnPremisesInstances(REGION, List.of(), tags));
    }

    @Test
    void onPremisesBatchGetOmitsUnknownAndTagOpsUseHostNotRegisteredMessage() {
        service.registerOnPremisesInstance(REGION, "h1", null, "arn:aws:iam::000000000000:user/u");
        assertEquals(List.of("h1"), service.batchGetOnPremisesInstances(REGION, List.of("h1", "gone")).stream()
                .map(i -> i.getInstanceName()).toList());
        assertRefused("InstanceNotRegisteredException", "Host gone is not registered",
                () -> service.addTagsToOnPremisesInstances(REGION, List.of("h1", "gone"),
                        List.of(Map.of("Key", "k", "Value", "v"))));
        assertTrue(service.getOnPremisesInstance(REGION, "h1").getTags().isEmpty());
        assertRefused("InstanceNotRegisteredException", "Host gone is not registered",
                () -> service.removeTagsFromOnPremisesInstances(REGION, List.of("gone"),
                        List.of(Map.of("Key", "k"))));
    }

    @Test
    void reRegisteringAfterDeregisterMintsNewArnAndNoTags() {
        String first = service.registerOnPremisesInstance(REGION, "h2", null, "arn:aws:iam::000000000000:user/u")
                .getInstanceArn();
        service.addTagsToOnPremisesInstances(REGION, List.of("h2"), List.of(Map.of("Key", "k", "Value", "v")));
        service.deregisterOnPremisesInstance(REGION, "h2");
        OnPremisesInstance reborn = service.registerOnPremisesInstance(REGION, "h2", null, "arn:aws:iam::000000000000:user/u");
        assertTrue(reborn.getInstanceArn().contains(":instance/h2_"));
        assertFalse(first.equals(reborn.getInstanceArn()));
        assertTrue(reborn.getTags().isEmpty());
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> diagnosticsOf(Map<String, Object> event) {
        return (Map<String, String>) event.get("diagnostics");
    }
}
