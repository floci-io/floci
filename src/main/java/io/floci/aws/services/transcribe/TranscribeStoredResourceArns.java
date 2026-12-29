package io.floci.aws.services.transcribe;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks Transcribe of the resources a request names: the tags Transcribe holds on a transcription job, a
 * vocabulary, a medical vocabulary or a vocabulary filter, which an {@code aws:ResourceTag} condition reads.
 */
@ApplicationScoped
public class TranscribeStoredResourceArns implements StoredResourceArns {

    private final TranscribeService transcribe;

    @Inject
    public TranscribeStoredResourceArns(TranscribeService transcribe) {
        this.transcribe = transcribe;
    }

    @Override
    public String namespace() {
        return "transcribe";
    }

    /** Transcribe stores no resource a request names but by its ARN or its format's variables. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return transcribe.storedTags(arn);
    }
}
