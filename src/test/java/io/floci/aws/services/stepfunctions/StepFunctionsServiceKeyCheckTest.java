package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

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
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** When StepFunctionsService checks a caller on a customer managed key, and on which. */
class StepFunctionsServiceKeyCheckTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DEFINITION = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Succeed\"}}}";
    private static final String NEW_DEFINITION =
            "{\"StartAt\":\"New\",\"States\":{\"New\":{\"Type\":\"Succeed\"}}}";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/sfn";
    private static final String MACHINE = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:orders";
    private static final String KEY_ID = "5d8f2c1e-0000-4000-8000-000000000001";
    private static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/" + KEY_ID;
    private static final String OTHER_KEY = "arn:aws:kms:us-east-1:" + ACCOUNT
            + ":key/5d8f2c1e-0000-4000-8000-000000000002";

    private final AccountAwareStorageBackend<StateMachine> stateMachines = AccountAwareStorageBackend.inMemory(ACCOUNT);
    private final KmsService kms = mock(KmsService.class);
    private final List<String> checked = new ArrayList<>();
    private StepFunctionsService service;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        doReturn(stateMachines).when(factory).create(eq("stepfunctions"), eq("sfn-state-machines.json"), any());
        for (String key : List.of(KEY, OTHER_KEY)) {
            when(kms.findKeyArnOfAccount(key, ACCOUNT, REGION)).thenReturn(Optional.of(key));
        }
        for (String name : List.of(KEY_ID, "alias/orders")) {
            when(kms.findKeyArnOfAccount(name, ACCOUNT, REGION)).thenReturn(Optional.of(KEY));
        }
        service = new StepFunctionsService(factory, new RegionResolver(REGION, ACCOUNT), null,
                JacksonConfig.jsonMapper(), mock(SfnMockLoader.class), mock(StepFunctionsEventPublisher.class), kms);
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

    private static JsonNode encryptedWith(String key) {
        return JacksonConfig.jsonMapper().createObjectNode().put("type", "CUSTOMER_MANAGED_KMS_KEY")
                .put("kmsKeyId", key);
    }
}
