package io.floci.aws.services.ssm;

import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.aws.services.ssm.session.SsmSessionService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * IAM's lookups of what Systems Manager holds, for the {@code ssm} namespace: the resources a request names, the tags
 * of a parameter, document, association or session, and what a document records.
 */
@ApplicationScoped
public class SsmStoredResourceArns implements StoredResourceArns {

    private static final String DOCUMENT_TYPE = "DocumentType";

    private final SsmService ssm;
    private final SsmSessionService sessions;

    @Inject
    public SsmStoredResourceArns(SsmService ssm, SsmSessionService sessions) {
        this.ssm = ssm;
        this.sessions = sessions;
    }

    @Override
    public String namespace() {
        return "ssm";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return ssm.find(type, names, region);
    }

    @Override
    public Optional<String> findDefault(String type, String region) {
        return ssm.findDefault(type, region);
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return ssm.through(member, value, region);
    }

    @Override
    public boolean reachedInItsAccount(String arn, String accountId) {
        return ssm.reachedInItsAccount(arn, accountId);
    }

    /** The tags held on the resource {@code arn} names; a session's are those Session Manager applied to it. */
    @Override
    public Map<String, String> storedTags(String arn) {
        Map<String, String> session = ssm.resourceArn(arn).map(sessions::storedTags).orElse(Map.of());
        return session.isEmpty() ? ssm.storedTags(arn) : session;
    }

    /**
     * What the document {@code arn} names, or the one an automation definition of that name runs, records in each of
     * {@code members}, as botocore names those members of a {@code DocumentDescription}: its {@code DocumentType}. No
     * document Floci holds records a {@code CategoryEnum}: the user guide says "Categories are only supported for
     * documents owned by Amazon", and Floci has no category for the Amazon documents it serves.
     */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        if (!members.contains(DOCUMENT_TYPE)) {
            return Map.of();
        }
        return ssm.storedDocument(arn).map(SsmDocument::getDocumentType)
                .map(type -> Map.of(DOCUMENT_TYPE, List.of(type)))
                .orElse(Map.of());
    }
}
