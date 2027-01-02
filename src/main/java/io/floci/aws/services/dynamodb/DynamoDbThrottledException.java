package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * A request refused because a partition key has no capacity left.
 *
 * <p>The billing mode of the table decides the exception, also for a hot index, and with it the name of the member
 * that lists the reasons. Measured on AWS on 2026-12-30: the guide names only ThrottlingException for an index. The
 * messages are those of {@code tools/aws/sources/dynamodb-throttling.json}. Two of them came without the last period.
 */
final class DynamoDbThrottledException extends AwsException {

    private static final String PROVISIONED_TABLE = "The level of configured provisioned throughput for the table was "
            + "exceeded. Consider increasing your provisioning level with the UpdateTable API.";
    private static final String PROVISIONED_INDEX = "The level of configured provisioned throughput for one or more "
            + "global secondary indexes of the table was exceeded. Consider increasing your provisioning level for the "
            + "under-provisioned global secondary indexes with the UpdateTable API";
    private static final String ON_DEMAND_TABLE = "Throughput exceeds the current capacity of your table or index. "
            + "DynamoDB is automatically scaling your table or index so please try again shortly. If exceptions persist, "
            + "check if you have a hot key: "
            + "https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/bp-partition-key-design.html";
    private static final String ON_DEMAND_INDEX = "Throughput exceeds the current capacity for one or more global "
            + "secondary indexes. DynamoDB is automatically scaling your index so please try again shortly.";

    /** A key without units, or for a write an index that blocks its table. {@code indexName} is null for a table key. */
    record HotKey(TableDefinition table, String indexName, boolean write) {

        private Map<String, String> reason() {
            String reason = (indexName == null ? "Table" : "Index") + (write ? "Write" : "Read")
                    + "KeyRangeThroughputExceeded";
            return Map.of("reason", reason, "resource", DynamoDbKeyUsage.arn(table, indexName));
        }

        private boolean onDemand() {
            return "PAY_PER_REQUEST".equals(table.getBillingMode());
        }
    }

    private final List<HotKey> hotKeys;
    private final List<DynamoDbKeyCharge> charges;
    private final String cancellationCode;

    private DynamoDbThrottledException(String code, String message, String reasonsMember, List<HotKey> hotKeys,
                                       List<DynamoDbKeyCharge> charges, String cancellationCode) {
        super(code, message, 400,
                Map.of(reasonsMember, hotKeys.stream().map(HotKey::reason).distinct().toList()));
        this.hotKeys = hotKeys;
        this.charges = charges;
        this.cancellationCode = cancellationCode;
    }

    /**
     * Lists each reason once, those of tables first, then those of on-demand tables. The first one decides the exception
     * and the message. AWS answered a batch over tables of both billing modes with ThrottlingException on 2026-12-30.
     *
     * @param charges all that was refused, also for keys that have units left
     */
    static DynamoDbThrottledException of(List<HotKey> hotKeys, List<DynamoDbKeyCharge> charges) {
        List<HotKey> ordered = hotKeys.stream().sorted(Comparator.comparing((HotKey hot) -> hot.indexName() != null)
                .thenComparing(hot -> !hot.onDemand())).toList();
        HotKey first = ordered.getFirst();
        // A read of a hot index key got the message of a table, measured on an on-demand table. Assumed for provisioned.
        boolean tableMessage = first.indexName() == null || !first.write();
        if (first.onDemand()) {
            return new DynamoDbThrottledException("ThrottlingException", tableMessage ? ON_DEMAND_TABLE : ON_DEMAND_INDEX,
                    "throttlingReasons", ordered, charges, "ThrottlingError");
        }
        return new DynamoDbThrottledException("ProvisionedThroughputExceededException",
                tableMessage ? PROVISIONED_TABLE : PROVISIONED_INDEX, "ThrottlingReasons", ordered, charges,
                "ProvisionedThroughputExceeded");
    }

    /** A batch that is refused completely names the reasons of all its items. */
    DynamoDbThrottledException and(DynamoDbThrottledException other) {
        return of(Stream.concat(hotKeys.stream(), other.hotKeys.stream()).toList(),
                Stream.concat(charges.stream(), other.charges.stream()).toList());
    }

    List<DynamoDbKeyCharge> charges() {
        return charges;
    }

    /** The refusal as the reason of one member of a transaction that another member cancels. */
    TransactionCanceledException.CancellationReason cancellationReason() {
        return new TransactionCanceledException.CancellationReason(cancellationCode, null, getMessage());
    }
}
