package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks BCM Data Exports of the resources a request names: the tags it keeps on an export, which the
 * request-resources table's resource-tag keys for that type take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class BcmDataExportsStoredResourceArns implements StoredResourceArns {

    private final BcmDataExportsService exports;

    @Inject
    public BcmDataExportsStoredResourceArns(BcmDataExportsService exports) {
        this.exports = exports;
    }

    @Override
    public String namespace() {
        return "bcm-data-exports";
    }

    /** A request names an export by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "bcm-data-exports")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(exports.storedTags(arn));
    }
}
