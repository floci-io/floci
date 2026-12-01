package io.floci.aws.services.ses;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Storage for custom verification email templates (the {@code cvetStore}), extracted from
 * {@link SesService} as the third step of the store-based domain split.
 *
 * <p>This owns only the persistence and the concurrency guard. The cross-domain parts stay in the
 * {@link SesService} facade, which orchestrates them: {@code validateCustomVerificationTemplate}
 * (its "From must be a verified identity" check reaches the Identity domain) runs in the facade
 * before create/update delegate here, and {@code sendCustomVerificationEmail} stays in the facade
 * and only reads a template through {@link #find}. This is the facade-as-coordinator model:
 * a domain used by the send path is not turned into a cross-service dependency.
 */
@ApplicationScoped
public class SesCvetService implements SesTaggable {

    private static final Logger LOG = Logger.getLogger(SesCvetService.class);

    private final StorageBackend<String, CustomVerificationEmailTemplate> cvetStore;
    // Serializes custom-verification-template create/update/delete check-then-write so concurrent
    // creates for the same name can't both succeed and an update can't resurrect a concurrently
    // deleted template.
    private final Object cvetMutationLock = new Object();

    @Inject
    public SesCvetService(StorageFactory storageFactory) {
        this.cvetStore = storageFactory.create("ses", "ses-custom-verification-templates.json",
                new TypeReference<Map<String, CustomVerificationEmailTemplate>>() {});
    }

    SesCvetService(StorageBackend<String, CustomVerificationEmailTemplate> cvetStore) {
        this.cvetStore = cvetStore;
    }

    public void createCustomVerificationEmailTemplate(CustomVerificationEmailTemplate template, String region) {
        SesTags.validate(template.getTags());
        String key = cvetKey(region, template.getTemplateName());
        // Lock only the check-then-put so concurrent creates for the same name can't both observe
        // the key as absent; the facade's validation and this logging stay outside the lock.
        synchronized (cvetMutationLock) {
            if (cvetStore.get(key).isPresent()) {
                // v1-native code (verified: CustomVerificationEmailTemplateAlreadyExists / 400);
                // remapV1Exception translates it to AlreadyExistsException / 400 for the v2 boundary.
                throw new AwsException("CustomVerificationEmailTemplateAlreadyExists",
                        "Custom verification email template <" + template.getTemplateName() + "> already exists", 400);
            }
            cvetStore.put(key, template);
        }
        LOG.infov("Created custom verification email template {0} in region {1}",
                template.getTemplateName(), region);
    }

    public CustomVerificationEmailTemplate getCustomVerificationEmailTemplate(String templateName, String region) {
        return cvetStore.get(cvetKey(region, templateName)).orElseThrow(SesCvetService::cvetNotFound);
    }

    public PaginatedResult<CustomVerificationEmailTemplate> listCustomVerificationEmailTemplates(
            String region, SesListPaging paging, Integer pageSize, String nextToken) {
        return paging.page(region, listCustomVerificationEmailTemplates(region),
                CustomVerificationEmailTemplate::getTemplateName, pageSize, nextToken);
    }

    /** By name; SES's own order could not be observed, since creating one needs a verified sender. */
    public List<CustomVerificationEmailTemplate> listCustomVerificationEmailTemplates(String region) {
        String prefix = "cvet::" + region + "::";
        return cvetStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(CustomVerificationEmailTemplate::getTemplateName,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
    }

    /**
     * The v2 update: the template given replaces the stored one, which keeps only its tags. The v1
     * update is {@link #patchCustomVerificationEmailTemplate}.
     */
    public void replaceCustomVerificationEmailTemplate(CustomVerificationEmailTemplate template, String region) {
        String key = cvetKey(region, template.getTemplateName());
        // Guard the existence check and the put together so a concurrent delete can't slip between
        // them and have the update resurrect the just-deleted template.
        synchronized (cvetMutationLock) {
            CustomVerificationEmailTemplate existing = cvetStore.get(key)
                    .orElseThrow(SesCvetService::cvetNotFound);
            // The update request has no Tags member — preserve the stored ones (copied, so the
            // two objects never share a list instance).
            template.setTags(new ArrayList<>(existing.getTags()));
            cvetStore.put(key, template);
        }
        LOG.infov("Updated custom verification email template {0} in region {1}",
                template.getTemplateName(), region);
    }

    /**
     * The v1 update (probed): a member left out keeps its stored value, and an empty subject clears
     * the stored one, so the template then reads back without it. The content follows the subject.
     * An empty sender or redirection URL was not probed and is treated as left out, which keeps the
     * template sendable.
     */
    public void patchCustomVerificationEmailTemplate(CustomVerificationEmailTemplate changes, String region) {
        String key = cvetKey(region, changes.getTemplateName());
        synchronized (cvetMutationLock) {
            CustomVerificationEmailTemplate existing = cvetStore.get(key)
                    .orElseThrow(SesCvetService::cvetNotFound);
            CustomVerificationEmailTemplate patched = new CustomVerificationEmailTemplate();
            patched.setTemplateName(existing.getTemplateName());
            patched.setFromEmailAddress(kept(changes.getFromEmailAddress(), existing.getFromEmailAddress()));
            patched.setTemplateSubject(cleared(changes.getTemplateSubject(), existing.getTemplateSubject()));
            patched.setTemplateContent(cleared(changes.getTemplateContent(), existing.getTemplateContent()));
            patched.setSuccessRedirectionURL(
                    kept(changes.getSuccessRedirectionURL(), existing.getSuccessRedirectionURL()));
            patched.setFailureRedirectionURL(
                    kept(changes.getFailureRedirectionURL(), existing.getFailureRedirectionURL()));
            patched.setTags(new ArrayList<>(existing.getTags()));
            cvetStore.put(key, patched);
        }
        LOG.infov("Updated custom verification email template {0} in region {1}",
                changes.getTemplateName(), region);
    }

    private static String kept(String change, String stored) {
        return change == null || change.isEmpty() ? stored : change;
    }

    private static String cleared(String change, String stored) {
        if (change == null) {
            return stored;
        }
        return change.isEmpty() ? null : change;
    }

    /**
     * Reports whether the template existed instead of throwing, because the two protocols disagree
     * (probed): v1 answers 200 for an unknown name, v2 answers 404.
     */
    public boolean deleteCustomVerificationEmailTemplate(String templateName, String region) {
        String key = cvetKey(region, templateName);
        // Guard the check-then-delete on the same lock as create/update so the three mutations
        // serialize against each other.
        synchronized (cvetMutationLock) {
            if (cvetStore.get(key).isEmpty()) {
                return false;
            }
            cvetStore.delete(key);
        }
        LOG.infov("Deleted custom verification email template {0} in region {1}", templateName, region);
        return true;
    }

    /**
     * Looks up a template without throwing, so the facade's {@code sendCustomVerificationEmail} can
     * raise its own send-specific "does not exist" message rather than the CRUD one.
     */
    public Optional<CustomVerificationEmailTemplate> find(String templateName, String region) {
        return cvetStore.get(cvetKey(region, templateName));
    }

    @Override
    public List<Tag> storedTags(String templateName, String region, String accountId) {
        return AccountAwareStorageBackend.readInAccount(cvetStore, accountId, cvetKey(region, templateName))
                .map(CustomVerificationEmailTemplate::getTags)
                .<List<Tag>>map(ArrayList::new)
                .orElse(List.of());
    }

    @Override
    public List<Tag> listTags(String templateName, String region) {
        CustomVerificationEmailTemplate template = cvetStore.get(cvetKey(region, templateName))
                .orElseThrow(() -> tagTargetNotFound(templateName));
        return new ArrayList<>(template.getTags());
    }

    /**
     * Merges the incoming tags into the stored template. The lookup and write share the mutation
     * lock so a concurrent update can't be overwritten with a stale object and a concurrent delete
     * can't be resurrected.
     */
    @Override
    public void tag(String templateName, String region, List<Tag> newTags) {
        String key = cvetKey(region, templateName);
        synchronized (cvetMutationLock) {
            CustomVerificationEmailTemplate template = cvetStore.get(key)
                    .orElseThrow(() -> tagTargetNotFound(templateName));
            template.setTags(SesTags.merge(template.getTags(), newTags));
            cvetStore.put(key, template);
        }
        LOG.infov("Tagged custom verification email template {0} in region {1} (+{2} tags)",
                templateName, region, newTags.size());
    }

    @Override
    public void untag(String templateName, String region, List<String> tagKeys) {
        String key = cvetKey(region, templateName);
        synchronized (cvetMutationLock) {
            CustomVerificationEmailTemplate template = cvetStore.get(key)
                    .orElseThrow(() -> tagTargetNotFound(templateName));
            Set<String> toRemove = new HashSet<>(tagKeys);
            // Copy-on-write: the stored list may be immutable, and unlocked readers iterate it.
            List<Tag> remaining = new ArrayList<>(template.getTags());
            remaining.removeIf(t -> toRemove.contains(t.key()));
            template.setTags(remaining);
            cvetStore.put(key, template);
        }
        LOG.infov("Untagged custom verification email template {0} in region {1} (-{2} keys)",
                templateName, region, tagKeys.size());
    }

    private static AwsException tagTargetNotFound(String templateName) {
        // The v2 tag endpoints use AWS's "No CustomVerificationEmailTemplate present with name"
        // wording (probe-confirmed), not the v1-native CRUD message above.
        return new AwsException("NotFoundException",
                "No CustomVerificationEmailTemplate present with name: " + templateName, 404);
    }

    private static AwsException cvetNotFound() {
        // v1-native code and message (probed: a fixed sentence that does not name the template).
        // The v2 controller restates it as NotFoundException / 404 in the v2 wording.
        return new AwsException("CustomVerificationEmailTemplateDoesNotExist",
                "Provided custom verification email template name does not exist.", 400);
    }

    private static String cvetKey(String region, String templateName) {
        return "cvet::" + region + "::" + templateName;
    }
}
