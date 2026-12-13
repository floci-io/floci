package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.StepFunctionsKeyAuthorizer.RoleUse;
import io.floci.aws.services.stepfunctions.model.Activity;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** When StepFunctionsService checks a caller on a customer managed key, and on which. */
class StepFunctionsServiceKeyCheckTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEFINITION = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Succeed\"}}}";
    private static final String NEW_DEFINITION =
            "{\"StartAt\":\"New\",\"States\":{\"New\":{\"Type\":\"Succeed\"}}}";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/sfn";
    private static final String OTHER_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/other";
    private static final String MACHINE = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:orders";
    private static final String KEY_ID = "5d8f2c1e-0000-4000-8000-000000000001";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/" + KEY_ID;
    private static final String OTHER_KEY = "arn:aws:kms:us-east-1:" + ACCOUNT
            + ":key/5d8f2c1e-0000-4000-8000-000000000002";

    private final AccountAwareStorageBackend<StateMachine> stateMachines = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<Execution> executions = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final AccountAwareStorageBackend<Activity> activities = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final KmsService kms = mock(KmsService.class);
    private final StepFunctionsKeyAuthorizer authorizer = mock(StepFunctionsKeyAuthorizer.class);
    private final AslExecutor executor = mock(AslExecutor.class);
    private final List<String> checked = new ArrayList<>();
    private StepFunctionsService service;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(stateMachines).when(factory).create(eq("stepfunctions"), eq("sfn-state-machines.json"), any());
        doReturn(executions).when(factory).create(eq("stepfunctions"), eq("sfn-executions.json"), any());
        doReturn(activities).when(factory).create(eq("stepfunctions"), eq("sfn-activities.json"), any());
        for (String key : List.of(KEY, OTHER_KEY)) {
            when(kms.findKeyArnOfAccount(key, ACCOUNT, REGION)).thenReturn(Optional.of(key));
        }
        for (String name : List.of(KEY_ID, "alias/orders")) {
            when(kms.findKeyArnOfAccount(name, ACCOUNT, REGION)).thenReturn(Optional.of(KEY));
        }
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), executor,
                JacksonConfig.jsonMapper(), mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class), kms,
                authorizer);
    }

    /** Callback tokens and activity queues wait on the service's lock, so no policy is evaluated under it. */
    @Test
    void theCallerIsCheckedOutsideTheServicesLock() {
        create(KEY, this::checkUnlocked);
        service.updateStateMachine(MACHINE, update(NEW_DEFINITION, null), this::checkUnlocked);
        service.updateStateMachine(MACHINE, update(null, OTHER_KEY), this::checkUnlocked);

        assertEquals(List.of(KEY, KEY, OTHER_KEY), checked);
    }

    /** An update naming no key is checked on the one it leaves, though another update changed it during the check. */
    @Test
    void anUpdateIsCheckedAgainOnAKeyChangedMeanwhile() {
        create(KEY, key -> { });

        service.updateStateMachine(MACHINE, update(NEW_DEFINITION, null), key -> {
            checked.add(key.keyId());
            if (checked.size() == 1) {
                service.updateStateMachine(MACHINE, update(null, OTHER_KEY));
            }
        });

        assertEquals(List.of(KEY, OTHER_KEY), checked);
        assertEquals(NEW_DEFINITION, service.describeStateMachine(MACHINE).getDefinition());

        AwsException refused = new AwsException("KmsAccessDeniedException", "refused", 400);
        assertEquals(refused, assertThrows(AwsException.class, () -> service.updateStateMachine(MACHINE,
                update(DEFINITION, null), key -> {
                    throw refused;
                })));
        assertEquals(NEW_DEFINITION, service.describeStateMachine(MACHINE).getDefinition());
    }

    /** A state machine stored before its key was named by ARN is still the one an identical create asks for. */
    @ParameterizedTest
    @ValueSource(strings = {KEY_ID, "alias/orders", KEY})
    void anIdenticalCreateFindsAStateMachineStoredWithAnotherNameOfItsKey(String stored) {
        create(KEY, key -> { });
        StateMachine earlier = stateMachines.get(MACHINE).orElseThrow();
        earlier.setEncryptionConfiguration(encryptedWith(stored));
        stateMachines.put(MACHINE, earlier);

        for (String requested : List.of(KEY_ID, "alias/orders", KEY)) {
            assertEquals(earlier.getRevisionId(), create(requested, key -> { }).getRevisionId());
        }
        assertEquals("StateMachineAlreadyExists", assertThrows(AwsException.class,
                () -> create(OTHER_KEY, key -> { })).getErrorCode());
    }

    /** The role is checked on the key of the state machine before the execution is recorded, outside any lock. */
    @Test
    void anExecutionWhoseRoleMayNotUseTheKeyIsNotRecorded() {
        create(KEY, key -> { });
        AwsException refused = new AwsException("KmsAccessDeniedException", "refused", 400);
        doAnswer(call -> {
            checkUnlocked(call.getArgument(2));
            throw refused;
        }).when(authorizer).authorizeRole(ROLE, RoleUse.STANDARD, new EncryptionKey(KEY, MACHINE));

        assertEquals(refused, assertThrows(AwsException.class,
                () -> service.startExecution(MACHINE, "first", "{}", REGION)));

        assertEquals(List.of(KEY), checked);
        assertEquals(List.of(), service.listExecutions(MACHINE));
    }

    /** A role checked on an activity's key schedules nothing under another one it was made again with meanwhile. */
    @Test
    void aTaskIsCheckedAgainOnTheKeyOfAnActivityMadeAgainMeanwhile() {
        String activity = createActivity(KEY);
        doAnswer(call -> {
            checkUnlocked(call.getArgument(2));
            if (checked.size() == 1) {
                service.deleteActivity(activity);
                createActivity(OTHER_KEY);
            }
            return null;
        }).when(authorizer).authorizeRole(eq(ROLE), eq(RoleUse.ACTIVITY_TASK), any());
        service.registerPendingToken("token", ACCOUNT, activity);

        service.enqueueActivityTask(activity, "token", "{}", ROLE);

        assertEquals(List.of(KEY, OTHER_KEY), checked);
        assertEquals("token", service.getActivityTask(activity, "worker").getTaskToken());
    }

    /** A task scheduled while no activity had the ARN was checked on no key, so it is not one of the new activity's. */
    @Test
    void aTaskScheduledForNoActivityDoesNotReachOneMadeUnderAKey() {
        String activity = createActivity(KEY);
        service.deleteActivity(activity);
        for (String token : List.of("unchecked", "checked")) {
            service.registerPendingToken(token, ACCOUNT, activity);
        }
        service.enqueueActivityTask(activity, "unchecked", "{}", ROLE);
        verify(authorizer, never()).authorizeRole(any(), any(), any());

        createActivity(KEY);
        service.enqueueActivityTask(activity, "checked", "{}", ROLE);

        verify(authorizer).authorizeRole(ROLE, RoleUse.ACTIVITY_TASK, new EncryptionKey(KEY, activity));
        assertEquals("checked", service.getActivityTask(activity, "worker").getTaskToken());
    }

    /**
     * A running execution asks for its data key again as it started: as the same role, on the same key, once each reuse
     * period of that key, whatever the state machine is updated to meanwhile.
     */
    @Test
    void aRunningExecutionAsksForItsDataKeyAgainAsItStarted() {
        service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of(), null, null,
                encryptedWith(KEY).put("kmsDataKeyReusePeriodSeconds", 120), false, null, key -> { });
        service.startExecution(MACHINE, "first", "{}", REGION);
        DataKeyRenewal dataKey = startedDataKey();
        service.updateStateMachine(MACHINE, new StepFunctionsService.UpdateStateMachineRequest(null, OTHER_ROLE, null,
                false, null, false, encryptedWith(OTHER_KEY), true, false, null));

        dataKey.request().run();

        assertEquals(Duration.ofSeconds(120), dataKey.reusePeriod());
        EncryptionKey started = new EncryptionKey(KEY, MACHINE);
        verify(authorizer, times(2)).authorizeRole(ROLE, RoleUse.STANDARD, started);
        verify(authorizer, times(2)).requireUsable("StartExecution", started);
    }

    /** The guide: "The value can range from 60-900 seconds. Default is 300 seconds." */
    @Test
    void aKeyNamingNoReusePeriodIsAskedForAgainAfterFiveMinutes() {
        create(KEY, key -> { });
        service.startExecution(MACHINE, "first", "{}", REGION);

        assertEquals(Duration.ofSeconds(300), startedDataKey().reusePeriod());
    }

    @Test
    void anExecutionUnderAnAwsOwnedKeyAsksForNoDataKey() {
        service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of(), null, null, null, false,
                null, key -> { });
        service.startExecution(MACHINE, "first", "{}", REGION);

        assertEquals(DataKeyRenewal.NONE, startedDataKey());
    }

    /** KMS refusing an activity's key schedules nothing, as the role refusing it does. */
    @Test
    void aTaskUnderAKeyKmsRefusesIsNotScheduled() {
        String activity = createActivity(KEY);
        EncryptionKey activityKey = new EncryptionKey(KEY, activity);
        AwsException disabled = new AwsException("KmsInvalidStateException", "disabled", 400);
        doThrow(disabled).when(authorizer).requireUsable("ScheduleActivityTask", activityKey);
        service.registerPendingToken("token", ACCOUNT, activity);

        assertEquals(disabled, assertThrows(AwsException.class,
                () -> service.enqueueActivityTask(activity, "token", "{}", ROLE)));
        verify(authorizer).authorizeRole(ROLE, RoleUse.ACTIVITY_TASK, activityKey);
    }

    /** A repeated start returns the running execution, and a conflicting one is told so, whatever the role may do. */
    @Test
    void aRepeatedStartIsAnsweredThoughTheRoleLostTheKey() {
        create(KEY, key -> { });
        Execution started = service.startExecution(MACHINE, "first", "{}", REGION);
        doThrow(new AwsException("KmsAccessDeniedException", "refused", 400))
                .when(authorizer).authorizeRole(any(), any(), any());

        assertEquals(started.getExecutionArn(),
                service.startExecution(MACHINE, "first", "{}", REGION).getExecutionArn());
        assertEquals("ExecutionAlreadyExists", assertThrows(AwsException.class,
                () -> service.startExecution(MACHINE, "first", "{\"other\":1}", REGION)).getErrorCode());
        assertEquals("KmsAccessDeniedException", assertThrows(AwsException.class,
                () -> service.startExecution(MACHINE, "second", "{}", REGION)).getErrorCode());
    }

    @ParameterizedTest
    @EnumSource(RoleUse.class)
    void theTableGivesEachUseOfAKeyItsActions(RoleUse use) {
        assertFalse(IamAuthorizedActions.executionRole("states", use.kind()).isEmpty());
    }

    private String createActivity(String key) {
        return service.createActivity("work", REGION, Map.of(), encryptedWith(key), checkedKey -> { })
                .getActivityArn();
    }

    private void checkUnlocked(EncryptionKey key) {
        assertFalse(Thread.holdsLock(service), "the check runs under the service's lock");
        checked.add(key.keyId());
    }

    private StateMachine create(String key, Consumer<EncryptionKey> keyCheck) {
        return service.createStateMachine("orders", DEFINITION, ROLE, "STANDARD", REGION, Map.of(), null, null,
                encryptedWith(key), false, null, keyCheck).stateMachine();
    }

    private static StepFunctionsService.UpdateStateMachineRequest update(String definition, String key) {
        return new StepFunctionsService.UpdateStateMachineRequest(definition, definition == null ? ROLE : null,
                null, false, null, false, key == null ? null : encryptedWith(key), key != null, false, null);
    }

    private DataKeyRenewal startedDataKey() {
        ArgumentCaptor<DataKeyRenewal> dataKey = ArgumentCaptor.forClass(DataKeyRenewal.class);
        verify(executor).executeAsync(any(), any(), any(), any(), dataKey.capture(), any());
        return dataKey.getValue();
    }

    private static ObjectNode encryptedWith(String key) {
        return JacksonConfig.jsonMapper().createObjectNode().put("type", "CUSTOMER_MANAGED_KMS_KEY")
                .put("kmsKeyId", key);
    }
}
