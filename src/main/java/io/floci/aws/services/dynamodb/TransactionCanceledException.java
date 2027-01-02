package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;

import java.util.List;

public class TransactionCanceledException extends AwsException {

    static final String CONDITION_FAILED = "ConditionalCheckFailed";

    public record CancellationReason(String code, JsonNode item, String message) {
        public CancellationReason(String code, JsonNode item) {
            this(code, item, null);
        }

        boolean isFailedCondition() {
            return CONDITION_FAILED.equals(code);
        }
    }

    private final List<CancellationReason> cancellationReasons;
    private final List<DynamoDbKeyCharge> charges;

    public TransactionCanceledException(List<CancellationReason> cancellationReasons) {
        this(cancellationReasons, List.of());
    }

    /** {@code charges} are what the cancelled transaction counts for Contributor Insights. */
    TransactionCanceledException(List<CancellationReason> cancellationReasons, List<DynamoDbKeyCharge> charges) {
        super("TransactionCanceledException",
                "Transaction cancelled, please refer cancellation reasons for specific reasons [" +
                        cancellationReasons.stream()
                                .map(r -> r.code().isEmpty() ? "None" : r.code())
                                .reduce((a, b) -> a + ", " + b).orElse("") + "]",
                400);
        this.cancellationReasons = cancellationReasons;
        this.charges = charges;
    }

    List<DynamoDbKeyCharge> charges() {
        return charges;
    }

    public List<CancellationReason> getCancellationReasons() {
        return cancellationReasons;
    }
}
