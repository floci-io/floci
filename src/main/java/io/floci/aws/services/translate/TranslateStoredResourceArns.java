package io.floci.aws.services.translate;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Translate of the resources a request names: the ARN of a terminology, and its tags, which an
 * {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class TranslateStoredResourceArns implements StoredResourceArns {

    private final TerminologyService terminologies;

    @Inject
    public TranslateStoredResourceArns(TerminologyService terminologies) {
        this.terminologies = terminologies;
    }

    @Override
    public String namespace() {
        return "translate";
    }

    /**
     * {@inheritDoc}
     *
     * <p>A terminology's ARN ends in {@code /LATEST}, which the name a request gives leaves out.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "terminology".equals(type) && names.size() == 1
                ? Optional.of(terminologies.arn(names.getFirst(), region)) : Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return StoredResourceArns.withEmptyValues(terminologies.storedTags(arn));
    }
}
