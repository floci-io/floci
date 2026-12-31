package io.floci.aws.services.textract;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** What IAM asks Textract of the resources a request names: the tags of an adapter, for {@code aws:ResourceTag}. */
@ApplicationScoped
public class TextractStoredResourceArns implements StoredResourceArns {

    private final AdapterService adapters;

    @Inject
    public TextractStoredResourceArns(AdapterService adapters) {
        this.adapters = adapters;
    }

    @Override
    public String namespace() {
        return "textract";
    }

    /** A request names an adapter by its ID or its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(adapters.storedTags(arn));
    }
}
