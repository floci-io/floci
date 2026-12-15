package io.floci.aws.services.xray;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks X-Ray of the resources a request names: the tags X-Ray holds on a sampling rule, which an
 * {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class XrayStoredResourceArns implements StoredResourceArns {

    private final XrayService xray;

    @Inject
    public XrayStoredResourceArns(XrayService xray) {
        this.xray = xray;
    }

    @Override
    public String namespace() {
        return XrayService.SERVICE;
    }

    /** X-Ray stores no resource a request names but by its ARN or its format's variables. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(xray.storedTags(arn));
    }
}
