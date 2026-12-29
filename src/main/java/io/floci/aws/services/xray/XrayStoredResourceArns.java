package io.floci.aws.services.xray;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks X-Ray of the resources a request names: the ARN of a group named by its name, and the tags
 * X-Ray holds on a group or a sampling rule, which an {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class XrayStoredResourceArns implements StoredResourceArns {

    private final XrayService xray;
    private final XrayGroupService groups;

    @Inject
    public XrayStoredResourceArns(XrayService xray, XrayGroupService groups) {
        this.xray = xray;
        this.groups = groups;
    }

    @Override
    public String namespace() {
        return XrayService.SERVICE;
    }

    /** A group's ARN ends in an ID the request does not name. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "group".equals(type) && !names.isEmpty() ? groups.storedArn(names.getFirst(), region) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(xray.storedTags(arn));
    }
}
