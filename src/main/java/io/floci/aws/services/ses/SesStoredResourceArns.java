package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks SES of the resources a request names: the tags it keeps on an identity, a configuration set, a
 * template, a contact list, a custom verification email template, a dedicated IP pool or a tenant, which the
 * request-resources table's resource-tag keys for those types take as their values ({@code aws:ResourceTag/<key>}).
 */
@ApplicationScoped
public class SesStoredResourceArns implements StoredResourceArns {

    private final SesService ses;

    @Inject
    public SesStoredResourceArns(SesService ses) {
        this.ses = ses;
    }

    @Override
    public String namespace() {
        return "ses";
    }

    /**
     * The caller's tenant a request names by its name alone, whose ARN ends in the id SES minted for it
     * ({@code tenant/<name>/<id>}); any other resource a request names by the name its ARN ends in, so nothing to find.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "tenant".equals(type) && names.size() == 1 ? ses.tenantArn(names.getFirst(), region) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "ses")) {
            return Map.of();
        }
        return StoredResourceArns.withEmptyValues(ses.storedTags(arn));
    }
}
