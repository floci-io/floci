package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks MemoryDB of the resources a request names: the tags it keeps on a cluster, a user, an ACL, a parameter
 * group or a subnet group, which the request-resources table's resource-tag keys for those types take as their values
 * ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class MemoryDbStoredResourceArns implements StoredResourceArns {

    private final MemoryDbService memoryDb;

    @Inject
    public MemoryDbStoredResourceArns(MemoryDbService memoryDb) {
        this.memoryDb = memoryDb;
    }

    @Override
    public String namespace() {
        return "memorydb";
    }

    /** A request names a cluster, a user or an ACL by the name its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the caller's cluster, user or ACL the ARN names, as {@code ListTags} reads them, under the monitor
     * MemoryDB's tag changes hold; none for an ARN of another account or Region, or one naming no resource it holds.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "memorydb")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(memoryDb.storedTags(arn));
    }
}
