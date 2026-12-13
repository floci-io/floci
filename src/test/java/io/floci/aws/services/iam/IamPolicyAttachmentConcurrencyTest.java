package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.ThreadStates.awaitBlockedOrTerminated;
import static org.junit.jupiter.api.Assertions.*;

class IamPolicyAttachmentConcurrencyTest {
    private final ParkingStore<IamUser> users = new ParkingStore<>();
    private final ParkingStore<IamGroup> groups = new ParkingStore<>();
    private final ParkingStore<IamRole> roles = new ParkingStore<>();
    private final IamService iam = new IamService(users, groups, roles, new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver("us-east-1", "000000000000"), false);
    private String arn;

    enum Kind { USER, GROUP, ROLE }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void detachCannotFinishBeforeAttachmentCountIsStored(Kind kind) throws Exception {
        create(kind);
        overlapAttachment(kind, () -> {
            detach(kind);
            return null;
        });
        assertEquals(List.of(), attachments(kind));
        assertEquals(0, iam.getPolicy(arn).getAttachmentCount());
        iam.deletePolicy(arn);
        assertEquals("NoSuchEntity", assertThrows(AwsException.class, () -> iam.getPolicy(arn)).getErrorCode());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void deletionCannotRemoveAPolicyWhileAttachmentIsBeingStored(Kind kind) throws Exception {
        create(kind);
        AwsException failure = overlapAttachment(kind, () -> {
            try {
                iam.deletePolicy(arn);
                return null;
            } catch (AwsException expected) {
                return expected;
            }
        });
        assertNotNull(failure, "deletion must observe the completed attachment");
        assertEquals("DeleteConflict", failure.getErrorCode());
        assertEquals(List.of(arn), attachments(kind));
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
        attach(kind);
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount(), "duplicate attachment remains a no-op");
    }

    private void create(Kind kind) {
        switch (kind) {
            case USER -> iam.createUser("principal", "/", null);
            case GROUP -> iam.createGroup("principal", "/");
            case ROLE -> iam.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        }
        arn = iam.createPolicy("policy", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn();
    }

    private <T> T overlapAttachment(Kind kind, Callable<T> operation) throws Exception {
        ParkingStore<?> store = switch (kind) {
            case USER -> users;
            case GROUP -> groups;
            case ROLE -> roles;
        };
        store.parkNextWrite();
        FutureTask<Void> attach = new FutureTask<>(() -> {
            attach(kind);
            return null;
        });
        FutureTask<T> other = new FutureTask<>(operation);
        Thread attaching = new Thread(attach, "iam-attaching");
        Thread competing = new Thread(other, "iam-attachment-competitor");
        try {
            attaching.start();
            assertTrue(store.awaitParked(), "attachment reached the principal write before its count update");
            competing.start();
            awaitBlockedOrTerminated(competing, Duration.ofSeconds(5), "competing IAM mutation");
            store.release();
            attach.get(5, TimeUnit.SECONDS);
            return other.get(5, TimeUnit.SECONDS);
        } finally {
            store.release();
            attaching.interrupt();
            competing.interrupt();
            attaching.join(5000);
            competing.join(5000);
            assertFalse(attaching.isAlive() || competing.isAlive(), "owned mutation threads stopped");
        }
    }

    private void attach(Kind kind) {
        switch (kind) {
            case USER -> iam.attachUserPolicy("principal", arn);
            case GROUP -> iam.attachGroupPolicy("principal", arn);
            case ROLE -> iam.attachRolePolicy("principal", arn);
        }
    }

    private void detach(Kind kind) {
        switch (kind) {
            case USER -> iam.detachUserPolicy("principal", arn);
            case GROUP -> iam.detachGroupPolicy("principal", arn);
            case ROLE -> iam.detachRolePolicy("principal", arn);
        }
    }

    private List<String> attachments(Kind kind) {
        return switch (kind) {
            case USER -> iam.getUser("principal").getAttachedPolicyArns();
            case GROUP -> iam.getGroup("principal").getAttachedPolicyArns();
            case ROLE -> iam.getRole("principal").getAttachedPolicyArns();
        };
    }
}
