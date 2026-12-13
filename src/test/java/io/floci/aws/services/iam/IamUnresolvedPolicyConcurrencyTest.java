package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IamUnresolvedPolicyConcurrencyTest {

    private static final String ARN = "arn:aws:iam::000000000000:policy/legacy";
    private final ParkingStore<IamUser> users = new ParkingStore<>();
    private final ParkingStore<IamGroup> groups = new ParkingStore<>();
    private final ParkingStore<IamRole> roles = new ParkingStore<>();
    private final IamService iam = new IamService(users, groups, roles, new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver("us-east-1", "000000000000"), false);

    enum Kind { USER, GROUP, ROLE }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void explicitAttachWaitsForPolicyCreationAndActivatesExactlyOnce(Kind kind) throws Exception {
        seedUnresolved(kind);
        ParkingStore<?> store = store(kind);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store, this::createPolicy, () -> attach(kind));

        assertEquals(List.of(ARN), attachments(kind));
        assertEquals(List.of(), unresolved(kind));
        assertEquals(List.of(ARN), visiblePolicies(kind));
        assertEquals(1, iam.getPolicy(ARN).getAttachmentCount());
        attach(kind);
        assertEquals(1, iam.getPolicy(ARN).getAttachmentCount());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void detachWaitsForPolicyCreationAndRemovesTheInertReference(Kind kind) throws Exception {
        seedUnresolved(kind);
        ParkingStore<?> store = store(kind);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store, this::createPolicy, () -> detach(kind));

        assertDetached(kind);
        assertEquals(0, iam.getPolicy(ARN).getAttachmentCount());
        iam.deletePolicy(ARN);
        assertEquals("NoSuchEntity", assertThrows(AwsException.class, () -> iam.getPolicy(ARN)).getErrorCode());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void policyCreationWaitsForDetachAndDoesNotRestoreTheReference(Kind kind) throws Exception {
        seedUnresolved(kind);
        ParkingStore<?> store = store(kind);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store, () -> detach(kind), this::createPolicy);

        assertDetached(kind);
        assertEquals(0, iam.getPolicy(ARN).getAttachmentCount());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void duplicateCreationWaitsForMarkerPersistenceAndCannotActivateTheReference(Kind kind) throws Exception {
        seedUnresolved(kind);
        ParkingStore<?> store = store(kind);
        store.parkNextWrite();

        assertOperationWaitsForParkedStore(store, this::createPolicy,
                () -> assertEquals("EntityAlreadyExists",
                        assertThrows(AwsException.class, this::createPolicy).getErrorCode()));

        assertEquals(List.of(ARN), attachments(kind));
        assertEquals(List.of(ARN), unresolved(kind));
        assertEquals(List.of(), visiblePolicies(kind));
        assertEquals(0, iam.getPolicy(ARN).getAttachmentCount());
    }

    private void seedUnresolved(Kind kind) {
        switch (kind) {
            case USER -> iam.createUser("principal", "/", null);
            case GROUP -> iam.createGroup("principal", "/");
            case ROLE -> iam.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        }
        attachments(kind).add(ARN);
    }

    private void createPolicy() {
        assertEquals(ARN, iam.createPolicy("legacy", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn());
    }

    private void attach(Kind kind) {
        switch (kind) {
            case USER -> iam.attachUserPolicy("principal", ARN);
            case GROUP -> iam.attachGroupPolicy("principal", ARN);
            case ROLE -> iam.attachRolePolicy("principal", ARN);
        }
    }

    private void detach(Kind kind) {
        switch (kind) {
            case USER -> iam.detachUserPolicy("principal", ARN);
            case GROUP -> iam.detachGroupPolicy("principal", ARN);
            case ROLE -> iam.detachRolePolicy("principal", ARN);
        }
    }

    private ParkingStore<?> store(Kind kind) {
        return switch (kind) {
            case USER -> users;
            case GROUP -> groups;
            case ROLE -> roles;
        };
    }

    private List<String> attachments(Kind kind) {
        return switch (kind) {
            case USER -> iam.getUser("principal").getAttachedPolicyArns();
            case GROUP -> iam.getGroup("principal").getAttachedPolicyArns();
            case ROLE -> iam.getRole("principal").getAttachedPolicyArns();
        };
    }

    private List<String> unresolved(Kind kind) {
        return switch (kind) {
            case USER -> iam.getUser("principal").getUnresolvedPolicyArns();
            case GROUP -> iam.getGroup("principal").getUnresolvedPolicyArns();
            case ROLE -> iam.getRole("principal").getUnresolvedPolicyArns();
        };
    }

    private List<String> visiblePolicies(Kind kind) {
        List<IamPolicy> policies = switch (kind) {
            case USER -> iam.listAttachedUserPolicies("principal", null);
            case GROUP -> iam.listAttachedGroupPolicies("principal", null);
            case ROLE -> iam.listAttachedRolePolicies("principal", null);
        };
        return policies.stream().map(IamPolicy::getArn).toList();
    }

    private void assertDetached(Kind kind) {
        assertEquals(List.of(), attachments(kind));
        assertEquals(List.of(), unresolved(kind));
        assertEquals(List.of(), visiblePolicies(kind));
    }
}
