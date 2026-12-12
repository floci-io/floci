package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testing.ParkingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;

class IamAttachmentRollbackConcurrencyTest {

    private final ParkingStore<IamUser> users = new ParkingStore<>();
    private final IamService iam = new IamService(users, new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
            new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver("us-east-1", "000000000000"), false);

    @Test
    void ordinaryAttachWaitsForRestoreAndCountsTheAttachmentOnce() throws Exception {
        String arn = createAttachedPolicy();
        Runnable restore = iam.detachUserPolicyWithRollback("principal", arn, iam.getUser("principal").getUserId());
        users.parkNextRead();

        assertOperationWaitsForParkedStore(users, restore, () -> iam.attachUserPolicy("principal", arn));

        assertEquals(List.of(arn), iam.getUser("principal").getAttachedPolicyArns());
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
        restore.run();
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
    }

    @Test
    void restoreWaitsForOrdinaryAttachAndCountsTheAttachmentOnce() throws Exception {
        String arn = createAttachedPolicy();
        Runnable restore = iam.detachUserPolicyWithRollback("principal", arn, iam.getUser("principal").getUserId());
        users.parkNextRead();

        assertOperationWaitsForParkedStore(users, () -> iam.attachUserPolicy("principal", arn), restore);

        assertEquals(List.of(arn), iam.getUser("principal").getAttachedPolicyArns());
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
    }

    @Test
    void ordinaryDetachWaitsForRestoreAndRemovesItsCount() throws Exception {
        String arn = createAttachedPolicy();
        Runnable restore = iam.detachUserPolicyWithRollback("principal", arn, iam.getUser("principal").getUserId());
        users.parkNextWrite();

        assertOperationWaitsForParkedStore(users, restore, () -> iam.detachUserPolicy("principal", arn));

        assertEquals(List.of(), iam.getUser("principal").getAttachedPolicyArns());
        assertEquals(0, iam.getPolicy(arn).getAttachmentCount());
    }

    private String createAttachedPolicy() {
        iam.createUser("principal", "/", null);
        String arn = iam.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, new HashMap<>()).getArn();
        iam.attachUserPolicy("principal", arn);
        assertEquals(1, iam.getPolicy(arn).getAttachmentCount());
        return arn;
    }
}
