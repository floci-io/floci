package io.floci.aws.services.dlm;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Amazon Data Lifecycle Manager of the resources a request names: the tags it keeps on a lifecycle
 * policy, which the request-resources table's resource-tag keys for the type take as their values
 * ({@code aws:ResourceTag/<key>}). The table asks for nothing to be found: the tag routes name a policy by its ARN, and
 * the table fills no policy from the {@code PolicyId} the other routes give, which are checked on {@code *}.
 */
@ApplicationScoped
public class DlmStoredResourceArns implements StoredResourceArns {

    private final DlmService dlm;

    @Inject
    public DlmStoredResourceArns(DlmService dlm) {
        this.dlm = dlm;
    }

    @Override
    public String namespace() {
        return "dlm";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(dlm.storedTags(arn));
    }
}
