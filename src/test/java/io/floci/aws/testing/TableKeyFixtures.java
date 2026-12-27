package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ResourceArnBuilder;
import jakarta.enterprise.inject.Instance;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A DynamoDB table under a customer managed KMS key, as the stored records of DynamoDB and KMS give it to a check of
 * the request a DynamoDB read has DynamoDB make to KMS as its caller ({@link #READ_HELD_USE}), in account
 * {@value #ACCOUNT} and {@code us-east-1}. The member the table's record holds its key in, and the manager the request
 * is made for, are the generated table's.
 */
public final class TableKeyFixtures {

    public static final String ACCOUNT = "111122223333";
    public static final String TABLE = "arn:aws:dynamodb:us-east-1:" + ACCOUNT + ":table/orders";
    public static final String KEY = "arn:aws:kms:us-east-1:" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab";
    /** The request a {@code GetItem} has DynamoDB make to KMS on its table's key, as the generated table gives it. */
    public static final IamAuthorizedActions.HeldUse READ_HELD_USE =
            IamAuthorizedActions.heldUses("dynamodb:GetItem").getFirst();

    private TableKeyFixtures() {
    }

    /** DynamoDB's stored records: {@link #TABLE} under {@link #KEY} where {@code keyed}, else under no key. */
    public static StoredResourceArns tables(boolean keyed) {
        StoredResourceArns tables = mock(StoredResourceArns.class);
        when(tables.namespace()).thenReturn("dynamodb");
        if (keyed) {
            when(tables.recordedValues(TABLE, List.of(READ_HELD_USE.held())))
                    .thenReturn(Map.of(READ_HELD_USE.held(), List.of(KEY)));
        }
        return tables;
    }

    /** KMS's stored records: {@link #KEY}, of the manager the request is made for, which KMS uses or not. */
    public static StoredResourceArns keys(boolean usable) {
        StoredResourceArns keys = mock(StoredResourceArns.class);
        when(keys.namespace()).thenReturn("kms");
        when(keys.findInAccount("key", List.of(KEY), ACCOUNT, "us-east-1")).thenReturn(Optional.of(KEY));
        when(keys.recorded(KEY, READ_HELD_USE.managerMember())).thenReturn(Optional.of(READ_HELD_USE.manager()));
        when(keys.usable(KEY)).thenReturn(usable);
        return keys;
    }

    /** A builder finding resources in {@code tables} and {@code keys}. */
    @SuppressWarnings("unchecked")
    public static ResourceArnBuilder builder(StoredResourceArns tables, StoredResourceArns keys) {
        Instance<StoredResourceArns> stored = mock(Instance.class);
        when(stored.iterator()).thenAnswer(call -> List.of(tables, keys).iterator());
        return new ResourceArnBuilder(JacksonConfig.jsonMapper(), stored);
    }
}
