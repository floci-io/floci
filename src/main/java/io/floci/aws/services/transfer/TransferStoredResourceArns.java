package io.floci.aws.services.transfer;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Transfer Family of the resources a request names: the tags it keeps on a server or a user, which the
 * request-resources table's resource-tag keys for those types take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class TransferStoredResourceArns implements StoredResourceArns {

    private final TransferService transfer;

    @Inject
    public TransferStoredResourceArns(TransferService transfer) {
        this.transfer = transfer;
    }

    @Override
    public String namespace() {
        return "transfer";
    }

    /** A request names a server or a user by the IDs its ARN is built from: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "transfer")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(transfer.heldTags(arn));
    }

    /** A server or a user held without tags is held too, so a copy the tagging store kept of its tags is not its own. */
    @Override
    public Optional<Boolean> holds(String arn) {
        return Optional.of(AwsArnUtils.isArnFor(arn, "transfer") && transfer.holds(arn));
    }
}
