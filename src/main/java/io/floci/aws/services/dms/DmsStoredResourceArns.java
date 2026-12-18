package io.floci.aws.services.dms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks DMS of the resources a request names: the tags it keeps on an endpoint, a replication instance, a
 * replication task, a certificate or a replication subnet group, which the request-resources table's resource-tag keys for those types
 * take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class DmsStoredResourceArns implements StoredResourceArns {

    private static final String SUBNET_GROUP = "subgrp:";

    private final DmsService dms;

    @Inject
    public DmsStoredResourceArns(DmsService dms) {
        this.dms = dms;
    }

    @Override
    public String namespace() {
        return "dms";
    }

    /**
     * The caller's endpoint, replication instance, replication task, replication config, certificate or replication
     * subnet group a request names by its identifier or its ARN, as DMS stores it: an endpoint's, an instance's, a
     * task's, a replication config's or a certificate's ARN ends in the id DMS minted, not in the identifier a request may name it by.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return names.size() == 1 ? dms.storedArn(type, names.getFirst(), region) : Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A replication instance whose create leaves its subnet group out goes into the account's {@code default}
     * replication subnet group, as DMS places it, so that group is the one a request naming none acts on.
     */
    @Override
    public Optional<String> findImplicitDefault(String type, String region) {
        return "ReplicationSubnetGroup".equals(type) ? Optional.of(dms.defaultSubnetGroupArn(region))
                : Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>A subnet group's ARN ends in its identifier as DMS stores it, in lower case ("This value is stored as a
     * lowercase string"), so an ARN naming one in another case, as a request's identifier fills it, is that ARN.
     */
    @Override
    public Optional<String> resolveStoredArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "dms")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String resource = parsed.resource();
        String stored = resource.toLowerCase(Locale.ROOT);
        if (!resource.startsWith(SUBNET_GROUP) || stored.equals(resource)) {
            return Optional.empty();
        }
        return Optional.of(new AwsArnUtils.Arn(parsed.partition(), parsed.service(), parsed.region(),
                parsed.accountId(), stored).toString());
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "dms")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(dms.storedTags(arn));
    }
}
