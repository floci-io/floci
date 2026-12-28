package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.ConfigurationSetListManagementOptions;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactList;
import io.floci.aws.services.ses.model.ContactListOptions;
import io.floci.aws.services.ses.model.ListManagementOptions;
import io.floci.aws.services.ses.model.Tag;
import io.floci.aws.services.ses.model.Topic;
import io.floci.aws.services.ses.model.TopicPreference;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static io.floci.aws.core.common.SmithyValidationErrors.notNullWithoutValue;
import static io.floci.aws.services.ses.SesErrors.badRequest;

/**
 * Contact lists and contacts (the {@code contactListStore} + {@code contactStore}), extracted from
 * {@link SesService} as the fifth step of the store-based domain split.
 *
 * <p>New facet: a multi-store domain — one service owns both stores and the locks that serialize
 * them (contact create/update against contact-list deletion), collapsing two SesService constructor
 * arguments into one. It also owns the list-management contact behaviour used during a send
 * ({@link #getOrAutoCreateContact}, {@link #isListManagementOptedOut}, {@link #unsubscribeContact}),
 * including {@link #collectListManagementOptOuts}, which resolves a send's opted-out recipients
 * with the facade's address extractor injected as a callback.
 */
@ApplicationScoped
public class SesContactService implements SesTaggable {

    private static final Logger LOG = Logger.getLogger(SesContactService.class);

    private static final Set<String> SUBSCRIPTION_STATUSES = Set.of("OPT_IN", "OPT_OUT");
    private static final Set<String> CONTACT_DEFAULT_STATUSES = Set.of("INHERIT", "OPT_OUT");
    private static final Set<String> SUBSCRIPTION_MANAGEMENT_VALUES = Set.of("ENABLED", "DISABLED");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final int MAX_TOPICS_PER_LIST = 20;
    private static final int MAX_DISPLAY_NAME_LENGTH = 128;
    private static final int MAX_LIST_DESCRIPTION_LENGTH = 500;

    private final StorageBackend<String, ContactList> contactListStore;
    private final StorageBackend<String, Contact> contactStore;
    // Guards the one-list-per-account check-then-create so concurrent creates can't both pass.
    private final Object contactListCreateLock = new Object();
    // Serializes contact create/update against contact-list deletion so a concurrent delete
    // can't purge the list between validation and the write, leaving an orphaned contact.
    private final Object contactMutationLock = new Object();
    private final SesConfigurationSetService configSetService;
    private final Clock clock;

    @Inject
    public SesContactService(StorageFactory storageFactory, SesConfigurationSetService configSetService,
                             Clock clock) {
        this.contactListStore = storageFactory.create("ses", "ses-contact-lists.json",
                new TypeReference<Map<String, ContactList>>() {});
        this.contactStore = storageFactory.create("ses", "ses-contacts.json",
                new TypeReference<Map<String, Contact>>() {});
        this.configSetService = configSetService;
        this.clock = clock;
    }

    SesContactService(StorageBackend<String, ContactList> contactListStore,
                      StorageBackend<String, Contact> contactStore,
                      SesConfigurationSetService configSetService, Clock clock) {
        this.contactListStore = contactListStore;
        this.contactStore = contactStore;
        this.configSetService = configSetService;
        this.clock = clock;
    }

    // ─────────────────────────── Contact lists ───────────────────────────

    public ContactList createContactList(String name, String description, List<Topic> topics,
                                         List<Tag> tags, Map<String, String> attributesSchema, String region) {
        validateContactListShape(name, topics, attributesSchema);
        validateContactListConstraints(name, description, topics);
        SesTags.validate(tags);
        SesContactAttributes.validateSchema(attributesSchema);
        ContactList list = new ContactList(name);
        list.setDescription(description);
        list.setTopics(topics);
        list.setTags(tags);
        list.setAttributesSchema(attributesSchema);
        Instant now = Instant.now();
        list.setCreatedTimestamp(now);
        list.setLastUpdatedTimestamp(now);
        // AWS allows at most one contact list per account per region (verified against real AWS).
        // A duplicate name hits this same limit before any "already exists" check, so
        // AlreadyExistsException is never reachable for contact lists. Lock only the check-then-put
        // so concurrent calls can't both observe an empty region; building and logging stay outside.
        synchronized (contactListCreateLock) {
            if (!listContactLists(region).isEmpty()) {
                throw new AwsException("BadRequestException",
                        "A maximum of 1 Lists allowed per account.", 400);
            }
            contactListStore.put(contactListKey(region, name), list);
        }
        LOG.infov("Created SES contact list: {0} in region {1}", name, region);
        return list;
    }

    public ContactList getContactList(String name, String region) {
        return contactListStore.get(contactListKey(region, name))
                .orElseThrow(() -> contactListNotFound(name));
    }

    @Override
    public List<Tag> storedTags(String name, String region, String accountId) {
        return AccountAwareStorageBackend.readInAccount(contactListStore, accountId, contactListKey(region, name))
                .map(ContactList::getTags)
                .<List<Tag>>map(ArrayList::new)
                .orElse(List.of());
    }

    @Override
    public List<Tag> listTags(String name, String region) {
        ContactList list = contactListStore.get(contactListKey(region, name))
                .orElseThrow(() -> tagTargetNotFound(name));
        return new ArrayList<>(list.getTags());
    }

    /**
     * Merges the incoming tags into the stored list. The lookup and write share the mutation lock
     * used by deletion, so tagging can't resurrect a concurrently deleted list or overwrite a
     * concurrent mutation with a stale object.
     */
    @Override
    public void tag(String name, String region, List<Tag> newTags) {
        String key = contactListKey(region, name);
        synchronized (contactMutationLock) {
            ContactList list = contactListStore.get(key).orElseThrow(() -> tagTargetNotFound(name));
            list.setTags(SesTags.merge(list.getTags(), newTags));
            contactListStore.put(key, list);
        }
        LOG.infov("Tagged SES contact list: {0} in region {1} (+{2} tags)", name, region, newTags.size());
    }

    @Override
    public void untag(String name, String region, List<String> tagKeys) {
        String key = contactListKey(region, name);
        synchronized (contactMutationLock) {
            ContactList list = contactListStore.get(key).orElseThrow(() -> tagTargetNotFound(name));
            Set<String> toRemove = new HashSet<>(tagKeys);
            // Copy-on-write: the stored list may be immutable, and unlocked readers iterate it.
            List<Tag> remaining = new ArrayList<>(list.getTags());
            remaining.removeIf(t -> toRemove.contains(t.key()));
            list.setTags(remaining);
            contactListStore.put(key, list);
        }
        LOG.infov("Untagged SES contact list: {0} in region {1} (-{2} keys)", name, region, tagKeys.size());
    }

    private static AwsException tagTargetNotFound(String name) {
        // The tag endpoints use AWS's "No ContactList present with name" wording
        // (probe-confirmed), unlike the CRUD "List with name: X doesn't exist."
        return new AwsException("NotFoundException",
                "No ContactList present with name: " + name, 404);
    }

    public PaginatedResult<ContactList> listContactLists(String region, SesListPaging paging, Integer pageSize,
                                                         String nextToken) {
        return paging.page(region, listContactLists(region), ContactList::getContactListName, pageSize,
                nextToken);
    }

    public List<ContactList> listContactLists(String region) {
        String prefix = "contactList::" + region + "::";
        return contactListStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(ContactList::getContactListName))
                .toList();
    }

    /**
     * Replaces the description and the topics: a {@code null} removes the stored value, as SES does. SES
     * refuses to drop a topic a configuration set uses ahead of the checks on the new topics, and a changed
     * {@code SubscriptionManagement} after them (probed 2026-12-24). A {@code null} schema keeps the stored
     * one instead, and an empty one removes it. The stored contacts are left as they are (probed 2026-12-25).
     */
    public ContactList updateContactList(String name, String description, List<Topic> topics,
                                         Map<String, String> attributesSchema, String region) {
        validateContactListShape(name, topics, attributesSchema);
        ContactList updated = new ContactList(name);
        updated.setTopics(topics);
        updated.setDescription(description == null || description.isEmpty() ? null : description);
        // The lock keeps tags and deletions made meanwhile; storing a new object instead of changing the
        // live one keeps a concurrent read or update from seeing half of this one.
        synchronized (contactMutationLock) {
            requireUsedTopicsKept(name, topics, configSetService.list(region));
            validateContactListConstraints(name, description, topics);
            String key = contactListKey(region, name);
            ContactList existing = contactListStore.get(key).orElseThrow(() -> contactListNotFound(name));
            keepSubscriptionManagement(existing, updated);
            SesContactAttributes.validateSchema(attributesSchema);
            updated.setAttributesSchema(attributesSchema == null ? existing.getAttributesSchema() : attributesSchema);
            updated.setTags(existing.getTags());
            updated.setCreatedTimestamp(existing.getCreatedTimestamp());
            updated.setLastUpdatedTimestamp(Instant.now());
            contactListStore.put(key, updated);
        }
        LOG.infov("Updated SES contact list: {0} in region {1}", name, region);
        return updated;
    }

    // The value is fixed when the topic is created; one the request leaves out keeps it.
    private static void keepSubscriptionManagement(ContactList existing, ContactList updated) {
        Map<String, String> stored = new HashMap<>();
        for (Topic topic : topicsOf(existing)) {
            stored.put(topic.getTopicName(), topic.effectiveSubscriptionManagement());
        }
        for (Topic topic : topicsOf(updated)) {
            String value = stored.get(topic.getTopicName());
            if (value == null) {
                continue;
            }
            if (topic.getSubscriptionManagement() != null && !topic.getSubscriptionManagement().equals(value)) {
                throw new AwsException("BadRequestException", "Topic: " + topic.getTopicName()
                        + " has SubscriptionManagement: " + value
                        + ", which cannot change after the topic is created", 400);
            }
            topic.setSubscriptionManagement(value);
        }
    }

    // ──────────────── Contact lists used by configuration sets ────────────────

    /**
     * Runs {@code action} while no contact list can be updated or deleted, so a configuration set is
     * never stored with a list or topic that is removed between the check and the write.
     */
    public <T> T withContactListsLocked(Supplier<T> action) {
        synchronized (contactMutationLock) {
            return action.get();
        }
    }

    /** The checks SES runs on the {@code ContactListOptions} of a configuration set (probed 2026-12-24). */
    public void requireUsableByConfigurationSet(ContactListOptions options, String region) {
        ConfigurationSetListManagementOptions list = options.getListManagementOptions();
        if ((options.getNoContactListOptions() == null) == (list == null)) {
            throw new AwsException("BadRequestException", "ContactListOptions must set exactly one of "
                    + "ListManagementOptions or NoContactListOptions.", 400);
        }
        if (list == null) {
            return;
        }
        String listName = list.getContactListName();
        String topicName = list.getTopicName();
        if (listName.isBlank()) {
            throw new AwsException("BadRequestException",
                    "The ContactListName must be specified in ListManagementOptions.", 400);
        }
        requireValidReference("ContactListName", listName);
        if (topicName != null) {
            if (topicName.isBlank()) {
                throw new AwsException("BadRequestException", "The TopicName in ListManagementOptions must "
                        + "not be empty. Omit TopicName to use no topic.", 400);
            }
            requireValidReference("TopicName", topicName);
        }
        ContactList stored = contactListStore.get(contactListKey(region, listName))
                .orElseThrow(() -> new AwsException("NotFoundException",
                        "ContactList <" + listName + "> doesn't exist", 404));
        if (topicName != null && defaultTopicStatus(stored, topicName) == null) {
            throw new AwsException("NotFoundException",
                    "Topic <" + topicName + "> doesn't exist in ContactList <" + listName + ">", 404);
        }
    }

    private static void requireValidReference(String member, String name) {
        if (!SesNames.isValid(name)) {
            throw new AwsException("BadRequestException", "Invalid " + member + ": only alphanumeric ASCII "
                    + "characters, '_', and '-' are allowed, with a maximum length of 64.", 400);
        }
    }

    private static void requireUsedTopicsKept(String listName, List<Topic> topics,
                                              List<ConfigurationSet> configurationSets) {
        Set<String> kept = new HashSet<>();
        if (topics != null) {
            topics.forEach(topic -> kept.add(topic.getTopicName()));
        }
        for (ConfigurationSet configurationSet : configurationSets) {
            ConfigurationSetListManagementOptions used = listUsedBy(configurationSet, listName);
            if (used != null && used.getTopicName() != null && !kept.contains(used.getTopicName())) {
                throw new AwsException("BadRequestException", "Topic <" + used.getTopicName() + "> of ContactList <"
                        + listName + "> is used by ConfigurationSet <" + configurationSet.getName()
                        + ">. Keep the topic in Topics, or set NoContactListOptions on each configuration set "
                        + "that uses it or point it at another topic, then try again.", 400);
            }
        }
    }

    private static void requireUnused(String listName, List<ConfigurationSet> configurationSets) {
        for (ConfigurationSet configurationSet : configurationSets) {
            if (listUsedBy(configurationSet, listName) != null) {
                throw new AwsException("BadRequestException", "ContactList <" + listName
                        + "> is used by ConfigurationSet <" + configurationSet.getName()
                        + ">. Set NoContactListOptions on each configuration set that uses this list, point it at "
                        + "another list, or delete those configuration sets, then try again.", 400);
            }
        }
    }

    private static ConfigurationSetListManagementOptions listUsedBy(ConfigurationSet configurationSet,
                                                                    String listName) {
        ContactListOptions options = configurationSet.getContactListOptions();
        ConfigurationSetListManagementOptions list = options == null ? null : options.getListManagementOptions();
        return list != null && listName.equals(list.getContactListName()) ? list : null;
    }

    public void deleteContactList(String name, String region) {
        String key = contactListKey(region, name);
        // Existence check, list delete, and contact purge all under the lock: concurrent deletes
        // can't both pass the check (one must 404), and a concurrent create/update can't slip a
        // contact in after the purge. Contacts are stored independently, so purging them here keeps
        // them from leaking into a same-named list recreated later (AWS deletes them with the list).
        String prefix = "contact::" + region + "::" + name + "::";
        synchronized (contactMutationLock) {
            if (contactListStore.get(key).isEmpty()) {
                throw contactListNotFound(name);
            }
            requireUnused(name, configSetService.list(region));
            contactListStore.delete(key);
            // Delete by the actual stored keys (not keys rebuilt from each value's EmailAddress),
            // so a persisted entry whose key and EmailAddress diverge is still purged.
            List<String> contactKeys = contactStore.keys().stream()
                    .filter(k -> k.startsWith(prefix))
                    .toList();
            for (String contactKey : contactKeys) {
                contactStore.delete(contactKey);
            }
        }
        LOG.infov("Deleted SES contact list: {0} in region {1}", name, region);
    }

    private static AwsException contactListNotFound(String name) {
        return new AwsException("NotFoundException",
                "List with name: " + name + " doesn't exist.", 404);
    }

    // SES V2 surfaces missing/invalid input as Smithy validation errors. Field paths and the
    // enum value order are taken verbatim from real AWS.
    private static String violation(String fieldPath, String constraint) {
        return "Value at '" + fieldPath + "' failed to satisfy constraint: " + constraint;
    }

    private static void validateContactListName(String name) {
        if (name == null) {
            throw SmithyValidationErrors.badRequest(notNullWithoutValue("contactListName"));
        }
        if (name.isBlank()) {
            throw new AwsException("BadRequestException", "ContactListName can't be blank.", 400);
        }
        if (!SesNames.isValid(name)) {
            throw new AwsException("BadRequestException",
                    "ContactListName can contain up to 64 characters. Only alphanumeric characters, "
                            + "underscores(_) and hyphens(-) are allowed.", 400);
        }
    }

    private static void validateDescription(String description) {
        if (description != null && description.length() > MAX_LIST_DESCRIPTION_LENGTH) {
            throw new AwsException("BadRequestException",
                    "List description can contain up to 500 characters.", 400);
        }
    }

    // Create/Update input is validated in the same two phases as real AWS (verified by probe). This is the
    // first, the protocol-layer (Smithy) one: null members and the enums, ahead of any service-level
    // constraint.
    private static void validateContactListShape(String name, List<Topic> topics,
                                                 Map<String, String> attributesSchema) {
        List<String> violations = new ArrayList<>();
        String firstViolation = name == null ? notNullWithoutValue("contactListName") : firstTopicViolation(topics);
        if (firstViolation != null) {
            violations.add(firstViolation);
        }
        violations.addAll(SesContactAttributes.schemaViolations(attributesSchema));
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.badRequest(violations);
        }
    }

    private static String firstTopicViolation(List<Topic> topics) {
        if (topics == null) {
            return null;
        }
        for (int i = 0; i < topics.size(); i++) {
            Topic t = topics.get(i);
            String member = "topics." + (i + 1) + ".member.";
            if (t.getTopicName() == null) {
                return notNullWithoutValue(member + "topicName");
            }
            if (t.getDisplayName() == null) {
                return notNullWithoutValue(member + "displayName");
            }
            if (t.getDefaultSubscriptionStatus() == null) {
                return notNullWithoutValue(member + "defaultSubscriptionStatus");
            }
            if (!SUBSCRIPTION_STATUSES.contains(t.getDefaultSubscriptionStatus())) {
                return violation(member + "defaultSubscriptionStatus",
                        "Member must satisfy enum value set: [OPT_OUT, OPT_IN]");
            }
            if (t.getSubscriptionManagement() != null
                    && !SUBSCRIPTION_MANAGEMENT_VALUES.contains(t.getSubscriptionManagement())) {
                return violation(member + "subscriptionManagement",
                        "Member must satisfy enum value set: [ENABLED, DISABLED]");
            }
        }
        return null;
    }

    // The second phase, the service-level constraints: ContactListName first, then topics, then description.
    private static void validateContactListConstraints(String name, String description, List<Topic> topics) {
        if (name.isBlank()) {
            throw new AwsException("BadRequestException", "ContactListName can't be blank.", 400);
        }
        if (!SesNames.isValid(name)) {
            throw new AwsException("BadRequestException",
                    "ContactListName can contain up to 64 characters. Only alphanumeric characters, "
                            + "underscores(_) and hyphens(-) are allowed.", 400);
        }
        if (topics != null) {
            if (topics.size() > MAX_TOPICS_PER_LIST) {
                throw new AwsException("BadRequestException",
                        "Maximum of <" + MAX_TOPICS_PER_LIST + "> topics allowed per ContactList", 400);
            }
            Set<String> seenNames = new HashSet<>();
            for (Topic t : topics) {
                if (t.getTopicName().isBlank()) {
                    throw new AwsException("BadRequestException", "TopicName can't be blank.", 400);
                }
                if (!SesNames.isValid(t.getTopicName())) {
                    throw new AwsException("BadRequestException",
                            "TopicName can contain up to 64 characters. Only alphanumeric characters, "
                                    + "underscores(_) and hyphens(-) are allowed.", 400);
                }
                if (t.getDisplayName().length() > MAX_DISPLAY_NAME_LENGTH) {
                    throw new AwsException("BadRequestException",
                            "Topic DisplayName can contain up to <" + MAX_DISPLAY_NAME_LENGTH
                                    + "> characters.", 400);
                }
                if (!seenNames.add(t.getTopicName())) {
                    throw new AwsException("BadRequestException",
                            "Duplicate topic names are not allowed within a List.", 400);
                }
            }
        }
        validateDescription(description);
    }

    private static String contactListKey(String region, String name) {
        // Validate in the key builder so Get/Update/Delete reject an invalid ContactListName with
        // the AWS validation error (400) rather than a 404, matching configSetKey. Verified
        // against real AWS: read/delete with an invalid name returns the same constraint message.
        validateContactListName(name);
        return "contactList::" + region + "::" + name;
    }

    // ─────────────────────────── Contacts ───────────────────────────

    public Contact createContact(String listName, String emailAddress, List<TopicPreference> topicPreferences,
                                 Boolean unsubscribeAll, String attributesData, String defaultSubscriptionStatus,
                                 String region) {
        validateContactInput(listName, emailAddress, topicPreferences, defaultSubscriptionStatus, region);
        Contact contact = new Contact(emailAddress);
        contact.setTopicPreferences(topicPreferences);
        contact.setUnsubscribeAll(unsubscribeAll != null && unsubscribeAll);
        contact.setAttributesData(attributesData);
        contact.setDefaultSubscriptionStatus(defaultSubscriptionStatus);
        Instant now = Instant.now(clock);
        contact.setCreatedTimestamp(now);
        contact.setLastUpdatedTimestamp(now);
        String key = contactKey(region, listName, emailAddress);
        // Re-check the list, duplicate, and put under the lock so a concurrent deleteContactList
        // can't purge the list between validation and the write (which would orphan this contact).
        synchronized (contactMutationLock) {
            ContactList list = getContactList(listName, region);
            SesContactAttributes.validateData(attributesData, listName, list.getAttributesSchema());
            if (contactStore.get(key).isPresent()) {
                throw new AwsException("AlreadyExistsException",
                        emailAddress + " already exists in List.", 400);
            }
            contactStore.put(key, contact);
        }
        LOG.infov("Created SES contact {0} in list {1} (region {2})", emailAddress, listName, region);
        return contact;
    }

    // Read operations return the resolved ContactList alongside the contact(s) so the controller
    // can render TopicDefaultPreferences without a second getContactList round-trip (which would
    // open a TOCTOU window where a concurrent delete turns a successful read into "List not found").
    public record ContactWithList(Contact contact, ContactList list) {
    }

    public record ContactsWithList(List<Contact> contacts, ContactList list) {
    }

    public ContactWithList getContact(String listName, String emailAddress, String region) {
        validateEmailAddress(emailAddress);
        ContactList list = getContactList(listName, region);
        Contact contact = contactStore.get(contactKey(region, listName, emailAddress))
                .orElseThrow(() -> contactNotFound(emailAddress));
        return new ContactWithList(contact, list);
    }

    public record ContactPage(PaginatedResult<Contact> contacts, ContactList list) {
    }

    /** A ListContacts {@code Filter}; each member is null when the request has none. */
    public record ContactFilter(String filteredStatus, TopicFilter topicFilter,
                                SesContactAttributeFilter attributeFilter) {

        public ContactFilter(String filteredStatus, TopicFilter topicFilter) {
            this(filteredStatus, topicFilter, null);
        }
    }

    public record TopicFilter(String topicName, boolean useDefaultIfPreferenceUnavailable) {
    }

    /**
     * SES checks the status enum, then the page size, then the filter's shape, then the token, the
     * list and last the topic. SES cuts the page before it filters, so its filtered pages come back
     * short or empty; Floci filters first and returns exact pages. The token is a position in the
     * list, not bound to the filter, so SES and Floci both take one across filters.
     *
     * <p>An {@code AttributeFilter} changes that: SES serves full pages in address order, looks the list
     * up before it reads the token, and binds the token to the filter. {@code AttributesToGet} is checked
     * after the page size and before the token, and may change from page to page.
     */
    public ContactPage listContacts(String listName, String region, SesListPaging paging, Integer pageSize,
                                    String nextToken, ContactFilter filter, List<String> attributesToGet) {
        SesContactAttributeFilter attributeFilter = filter == null ? null : filter.attributeFilter();
        List<String> violations = new ArrayList<>();
        if (filter != null && filter.filteredStatus() != null
                && !SUBSCRIPTION_STATUSES.contains(filter.filteredStatus())) {
            violations.add(violation("filter.filteredStatus",
                    "Member must satisfy enum value set: [OPT_OUT, OPT_IN]"));
        }
        if (attributeFilter != null) {
            violations.addAll(attributeFilter.violations());
        }
        violations.addAll(SesContactAttributes.namesToGetViolations(attributesToGet));
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.badRequest(violations);
        }
        // Validated here as well as in page() so the size error wins over the filter's shape.
        paging.pageSize(pageSize);
        if (attributeFilter != null) {
            if (filter.filteredStatus() != null || filter.topicFilter() != null) {
                throw badRequest("AttributeFilter can't be combined with FilteredStatus or TopicFilter.");
            }
            attributeFilter.validateShape();
        } else if (filter != null) {
            if (filter.filteredStatus() == null) {
                throw new AwsException("BadRequestException", "Invalid FilteredStatus <null>", 400);
            }
            if (filter.topicFilter() != null && (filter.topicFilter().topicName() == null
                    || filter.topicFilter().topicName().isBlank())) {
                throw new AwsException("BadRequestException", "TopicName can't be blank in TopicFilter.", 400);
            }
        }
        ContactList list = contactListStore.get(contactListKey(region, listName)).orElse(null);
        if (attributeFilter != null) {
            if (list == null) {
                throw contactListNotFound(listName);
            }
            attributeFilter.validateConditions(list);
        }
        if (list != null) {
            SesContactAttributes.validateNamesToGet(attributesToGet, listName, list.getAttributesSchema());
        }
        String topicName = filter == null || filter.topicFilter() == null ? null : filter.topicFilter().topicName();
        boolean topicFound = topicName == null || (list != null && defaultTopicStatus(list, topicName) != null);
        List<Contact> contacts = list == null || !topicFound ? List.of()
                : contactsOf(listName, region).stream().filter(c -> matchesFilter(c, list, filter)).toList();
        if (attributeFilter == null && paging.issuedWithScope(nextToken, region)) {
            throw badRequest("Invalid nextToken parameter.");
        }
        PaginatedResult<Contact> page = paging.page(region, attributeFilter == null ? "" : attributeFilter.identity(),
                contacts, Contact::getEmailAddress, pageSize, nextToken);
        if (list == null) {
            throw contactListNotFound(listName);
        }
        if (!topicFound) {
            throw new AwsException("NotFoundException",
                    "List: " + listName + " doesn't contain Topic: " + topicName, 404);
        }
        return new ContactPage(page, list);
    }

    // UnsubscribeAll is OPT_OUT for every topic. Without a topic it is the only thing a status
    // matches; with one, an explicit preference decides, and the topic default only when asked for.
    // The contact's own DefaultSubscriptionStatus plays no part, as the SES model documents.
    private boolean matchesFilter(Contact contact, ContactList list, ContactFilter filter) {
        if (filter == null) {
            return true;
        }
        if (filter.attributeFilter() != null) {
            return filter.attributeFilter().matches(contact, list);
        }
        TopicFilter topicFilter = filter.topicFilter();
        String status;
        if (contact.isUnsubscribeAll()) {
            status = "OPT_OUT";
        } else if (topicFilter == null) {
            status = "OPT_IN";
        } else if (explicitTopicStatus(contact, topicFilter.topicName()) != null) {
            status = explicitTopicStatus(contact, topicFilter.topicName());
        } else if (topicFilter.useDefaultIfPreferenceUnavailable()) {
            status = defaultTopicStatus(list, topicFilter.topicName());
        } else {
            return false;
        }
        return filter.filteredStatus().equals(status);
    }

    public ContactsWithList listContacts(String listName, String region) {
        ContactList list = getContactList(listName, region);
        return new ContactsWithList(contactsOf(listName, region), list);
    }

    private List<Contact> contactsOf(String listName, String region) {
        String prefix = "contact::" + region + "::" + listName + "::";
        return contactStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(Contact::getEmailAddress,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
    }

    public Contact updateContact(String listName, String emailAddress, List<TopicPreference> topicPreferences,
                                 boolean topicPreferencesPresent, Boolean unsubscribeAll, String attributesData,
                                 String defaultSubscriptionStatus, String region) {
        validateContactInput(listName, emailAddress, topicPreferences, defaultSubscriptionStatus, region);
        String key = contactKey(region, listName, emailAddress);
        Contact updated;
        // Re-check the list and read-modify-write under the lock so a concurrent deleteContactList
        // can't purge the contact/list between validation and the write (which would resurrect it).
        synchronized (contactMutationLock) {
            ContactList list = getContactList(listName, region);
            Contact existing = contactStore.get(key).orElseThrow(() -> contactNotFound(emailAddress));
            SesContactAttributes.validateData(attributesData, listName, list.getAttributesSchema());
            updated = new Contact(existing);
            // Verified against real AWS: TopicPreferences merge by topic name (omitting keeps existing);
            // AttributesData and UnsubscribeAll are replaced (omitting clears / resets them);
            // DefaultSubscriptionStatus is kept when omitted or null.
            if (topicPreferencesPresent) {
                updated.setTopicPreferences(mergeTopicPreferences(existing.getTopicPreferences(), topicPreferences));
            }
            if (defaultSubscriptionStatus != null) {
                updated.setDefaultSubscriptionStatus(defaultSubscriptionStatus);
            }
            updated.setUnsubscribeAll(unsubscribeAll != null && unsubscribeAll);
            updated.setAttributesData(attributesData);
            updated.setLastUpdatedTimestamp(Instant.now(clock));
            contactStore.put(key, updated);
        }
        LOG.infov("Updated SES contact {0} in list {1}", emailAddress, listName);
        return updated;
    }

    /**
     * Replaces a contact outright, as a contact-list import job's {@code PUT} action does. Probed
     * against real AWS: an imported record is the whole contact, so preferences, attributes, and
     * the unsubscribe flag it omits are cleared rather than merged, unlike
     * {@link #updateContact}, whose topic preferences merge by name. The {@code DefaultSubscriptionStatus}
     * is kept: SES documents no import field for it, and says nothing of what an import does to it.
     */
    public Contact replaceContact(String listName, String emailAddress, List<TopicPreference> topicPreferences,
                                  Boolean unsubscribeAll, String attributesData, String region) {
        validateContactInput(listName, emailAddress, topicPreferences, null, region);
        String key = contactKey(region, listName, emailAddress);
        Contact updated;
        // Same lock as create/update: a concurrent deleteContactList must not slip between the
        // validation and the write.
        synchronized (contactMutationLock) {
            ContactList list = getContactList(listName, region);
            Contact existing = contactStore.get(key).orElseThrow(() -> contactNotFound(emailAddress));
            SesContactAttributes.validateData(attributesData, listName, list.getAttributesSchema());
            updated = new Contact(existing);
            updated.setTopicPreferences(topicPreferences);
            updated.setUnsubscribeAll(unsubscribeAll != null && unsubscribeAll);
            updated.setAttributesData(attributesData);
            updated.setLastUpdatedTimestamp(Instant.now(clock));
            contactStore.put(key, updated);
        }
        LOG.infov("Replaced SES contact {0} in list {1}", emailAddress, listName);
        return updated;
    }

    public void deleteContact(String listName, String emailAddress, String region) {
        validateEmailAddress(emailAddress);
        String key = contactKey(region, listName, emailAddress);
        // List re-check + existence check + delete under the lock (matching create/update): a
        // concurrent deleteContactList then surfaces "list not found" rather than "contact not
        // found", and an updateContact can't put a just-deleted contact back (resurrecting it).
        synchronized (contactMutationLock) {
            getContactList(listName, region);
            if (contactStore.get(key).isEmpty()) {
                throw contactNotFound(emailAddress);
            }
            contactStore.delete(key);
        }
        LOG.infov("Deleted SES contact {0} in list {1}", emailAddress, listName);
    }

    /**
     * Derives {@code TopicDefaultPreferences}: each list topic the contact has not set an explicit
     * preference for, carrying that topic's default subscription status. A topic whose
     * {@code SubscriptionManagement} is {@code DISABLED} is left out. A contact whose own
     * {@code DefaultSubscriptionStatus} is {@code OPT_OUT} takes no topic default, so it has none.
     */
    public List<TopicPreference> deriveTopicDefaultPreferences(Contact contact, ContactList list) {
        if (contact.optsOutByDefault()) {
            return List.of();
        }
        Set<String> explicit = new HashSet<>();
        for (TopicPreference p : contact.getTopicPreferences()) {
            explicit.add(p.getTopicName());
        }
        List<TopicPreference> defaults = new ArrayList<>();
        for (Topic t : topicsOf(list)) {
            if (t.isSubscriptionManaged() && !explicit.contains(t.getTopicName())) {
                defaults.add(new TopicPreference(t.getTopicName(), t.getDefaultSubscriptionStatus()));
            }
        }
        return defaults;
    }

    /**
     * The contact's explicit preferences as SES returns them: without those for a topic whose
     * {@code SubscriptionManagement} is {@code DISABLED}, which stay stored and which a
     * {@code TopicFilter} still finds.
     */
    public List<TopicPreference> managedTopicPreferences(Contact contact, ContactList list) {
        return contact.getTopicPreferences().stream()
                .filter(preference -> isSubscriptionManaged(list, preference.getTopicName()))
                .toList();
    }

    private static boolean isSubscriptionManaged(ContactList list, String topicName) {
        return topicsOf(list).stream()
                .filter(topic -> topic.getTopicName().equals(topicName))
                .allMatch(Topic::isSubscriptionManaged);
    }

    private static List<Topic> topicsOf(ContactList list) {
        List<Topic> topics = list.getTopics();
        return topics == null ? List.of() : topics;
    }

    private static AwsException contactNotFound(String emailAddress) {
        return new AwsException("NotFoundException", emailAddress + " doesn't exist in List.", 404);
    }

    // Validation order verified against real AWS: protocol-layer (Smithy) topic-preference and
    // default-status checks first, reported together, then EmailAddress format, then contact-list
    // existence, then topic existence.
    private void validateContactInput(String listName, String emailAddress, List<TopicPreference> prefs,
                                      String defaultSubscriptionStatus, String region) {
        List<String> violations = new ArrayList<>();
        String topicPreferenceViolation = firstTopicPreferenceViolation(prefs);
        if (topicPreferenceViolation != null) {
            violations.add(topicPreferenceViolation);
        }
        if (defaultSubscriptionStatus != null && !CONTACT_DEFAULT_STATUSES.contains(defaultSubscriptionStatus)) {
            violations.add(violation("defaultSubscriptionStatus",
                    "Member must satisfy enum value set: [OPT_OUT, INHERIT]"));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.badRequest(violations);
        }
        validateEmailAddress(emailAddress);
        ContactList list = getContactList(listName, region);
        if (prefs != null && !prefs.isEmpty()) {
            Set<String> topicNames = new HashSet<>();
            for (Topic t : topicsOf(list)) {
                topicNames.add(t.getTopicName());
            }
            for (TopicPreference p : prefs) {
                if (!topicNames.contains(p.getTopicName())) {
                    throw new AwsException("BadRequestException",
                            "List: " + listName + " doesn't contain Topic: " + p.getTopicName(), 400);
                }
            }
        }
    }

    private static String firstTopicPreferenceViolation(List<TopicPreference> prefs) {
        if (prefs == null) {
            return null;
        }
        for (int i = 0; i < prefs.size(); i++) {
            TopicPreference p = prefs.get(i);
            String member = "topicPreferences." + (i + 1) + ".member.";
            if (p.getTopicName() == null) {
                return notNullWithoutValue(member + "topicName");
            }
            if (p.getSubscriptionStatus() == null) {
                return notNullWithoutValue(member + "subscriptionStatus");
            }
            if (!SUBSCRIPTION_STATUSES.contains(p.getSubscriptionStatus())) {
                return violation(member + "subscriptionStatus",
                        "Member must satisfy enum value set: [OPT_OUT, OPT_IN]");
            }
        }
        return null;
    }

    private static List<TopicPreference> mergeTopicPreferences(List<TopicPreference> existing,
                                                               List<TopicPreference> provided) {
        Map<String, TopicPreference> byTopic = new LinkedHashMap<>();
        if (existing != null) {
            for (TopicPreference p : existing) {
                byTopic.put(p.getTopicName(), p);
            }
        }
        if (provided != null) {
            for (TopicPreference p : provided) {
                byTopic.put(p.getTopicName(), p);
            }
        }
        return new ArrayList<>(byTopic.values());
    }

    private static void validateEmailAddress(String emailAddress) {
        // Verified against real AWS: a missing/null required member is a Smithy validation error,
        // an empty/blank value is "can't be blank", and only a non-blank malformed value is "invalid".
        if (emailAddress == null) {
            throw SmithyValidationErrors.badRequest(notNullWithoutValue("emailAddress"));
        }
        if (emailAddress.isBlank()) {
            throw new AwsException("BadRequestException", "EmailAddress can't be blank.", 400);
        }
        if (!EMAIL_PATTERN.matcher(emailAddress).matches()) {
            throw new AwsException("BadRequestException",
                    "EmailAddress <" + emailAddress + "> is invalid", 400);
        }
    }

    private static String contactKey(String region, String listName, String emailAddress) {
        return "contact::" + region + "::" + listName + "::" + emailAddress;
    }

    // ──────────────── List-management contact behaviour (used by the send path) ────────────────

    /**
     * Returns the contact for {@code email} in {@code list}, creating it automatically when absent —
     * AWS creates a contact on the list when {@code ListManagementOptions} names a recipient that is
     * not yet a contact. The auto-created contact has no explicit topic preferences (its effective
     * per-topic status derives from the list topic defaults) and is not unsubscribed. Creation runs
     * under {@code contactMutationLock} so a concurrent contact-list deletion can't orphan it.
     */
    public Contact getOrAutoCreateContact(ContactList list, String email, String region) {
        String key = contactKey(region, list.getContactListName(), email);
        Contact existing = contactStore.get(key).orElse(null);
        if (existing != null) {
            return existing;
        }
        synchronized (contactMutationLock) {
            Contact raced = contactStore.get(key).orElse(null);
            if (raced != null) {
                return raced;
            }
            // Re-check the list under the lock so a concurrent deleteContactList (which purges the
            // list and its contacts under the same lock) can't be followed by this creating an
            // orphaned contact for a list that no longer exists.
            getContactList(list.getContactListName(), region);
            Contact contact = new Contact(email);
            Instant now = Instant.now(clock);
            contact.setCreatedTimestamp(now);
            contact.setLastUpdatedTimestamp(now);
            contactStore.put(key, contact);
            LOG.infov("Auto-created SES contact {0} in list {1} on send (region {2})",
                    email, list.getContactListName(), region);
            return contact;
        }
    }

    /**
     * Whether a contact is opted out for a list-managed send. A contact with {@code UnsubscribeAll}
     * is opted out of everything. When no topic is given, so is one whose own
     * {@code DefaultSubscriptionStatus} is {@code OPT_OUT}. When a topic is given, an explicit preference
     * for it decides; absent one, the contact's {@code OPT_OUT} suppresses, and otherwise the topic's
     * {@code DefaultSubscriptionStatus} is used. This follows the SES model and was not probed at send time.
     */
    public boolean isListManagementOptedOut(Contact contact, ContactList list, String topicName) {
        if (contact.isUnsubscribeAll()) {
            return true;
        }
        if (topicName == null) {
            return contact.optsOutByDefault();
        }
        String explicit = explicitTopicStatus(contact, topicName);
        if (explicit != null) {
            return "OPT_OUT".equals(explicit);
        }
        return contact.optsOutByDefault() || "OPT_OUT".equals(defaultTopicStatus(list, topicName));
    }

    /**
     * What a contact's status for {@code topic} comes to: {@code UnsubscribeAll}, then its explicit
     * preference, then its own {@code DefaultSubscriptionStatus}, then the topic's default.
     */
    static String effectiveTopicStatus(Contact contact, Topic topic) {
        if (contact.isUnsubscribeAll()) {
            return "OPT_OUT";
        }
        String explicit = explicitTopicStatus(contact, topic.getTopicName());
        if (explicit != null) {
            return explicit;
        }
        return contact.optsOutByDefault() ? "OPT_OUT" : topic.getDefaultSubscriptionStatus();
    }

    private static String explicitTopicStatus(Contact contact, String topicName) {
        if (contact.getTopicPreferences() == null) {
            return null;
        }
        for (TopicPreference pref : contact.getTopicPreferences()) {
            if (topicName.equals(pref.getTopicName())) {
                return pref.getSubscriptionStatus();
            }
        }
        return null;
    }

    public String defaultTopicStatus(ContactList list, String topicName) {
        for (Topic topic : topicsOf(list)) {
            if (topicName.equals(topic.getTopicName())) {
                return topic.getDefaultSubscriptionStatus();
            }
        }
        return null;
    }

    /**
     * Applies a list-management unsubscribe (the action behind the {@code /_aws/ses/unsubscribe}
     * link): with a topic, sets that topic's preference to {@code OPT_OUT}; without a topic,
     * unsubscribes the contact from the whole list ({@code UnsubscribeAll}). The contact is created
     * if it does not exist yet, consistent with send-time auto-creation. Runs under
     * {@code contactMutationLock} so a concurrent contact-list deletion can't orphan it.
     */
    public void unsubscribeContact(String listName, String emailAddress, String topicName, String region) {
        validateEmailAddress(emailAddress);
        String effectiveTopic = (topicName == null || topicName.isBlank()) ? null : topicName;
        String key = contactKey(region, listName, emailAddress);
        synchronized (contactMutationLock) {
            ContactList list = getContactList(listName, region);
            if (effectiveTopic != null && defaultTopicStatus(list, effectiveTopic) == null) {
                throw new AwsException("BadRequestException",
                        "Topic " + effectiveTopic + " does not exist in contact list " + listName + ".", 400);
            }
            Contact contact = contactStore.get(key).map(Contact::new).orElseGet(() -> {
                Contact created = new Contact(emailAddress);
                created.setCreatedTimestamp(Instant.now(clock));
                return created;
            });
            if (effectiveTopic == null) {
                contact.setUnsubscribeAll(true);
            } else {
                setTopicPreference(contact, effectiveTopic, "OPT_OUT");
            }
            contact.setLastUpdatedTimestamp(Instant.now(clock));
            contactStore.put(key, contact);
        }
        LOG.infov("List-management unsubscribe: {0} from list {1} topic {2} (region {3})",
                emailAddress, listName, effectiveTopic == null ? "<all>" : effectiveTopic, region);
    }

    private static void setTopicPreference(Contact contact, String topicName, String status) {
        contact.setTopicPreferences(mergeTopicPreferences(contact.getTopicPreferences(),
                List.of(new TopicPreference(topicName, status))));
    }

    /**
     * False when the send names a topic whose {@code SubscriptionManagement} is {@code DISABLED}. An unknown
     * list is not refused here but by {@link #collectListManagementOptOuts}, after the message is checked.
     */
    public boolean managesSubscriptions(ListManagementOptions listManagement, String region) {
        return listManagement.topicName() == null
                || contactListStore.get(contactListKey(region, listManagement.contactListName()))
                        .map(list -> isSubscriptionManaged(list, listManagement.topicName()))
                        .orElse(true);
    }

    /**
     * Resolves the recipients suppressed by SES V2 {@code SendEmail} {@code ListManagementOptions}:
     * for each envelope recipient that is opted out of the named contact list (or the given topic),
     * marks the recipient with {@link SesRecipientEvents#REASON_LIST_OPT_OUT} so the shared send
     * path drops it from the relay and the event classifier publishes a Bounce event, matching AWS
     * ("SES will issue a bounce event for a message that is sent to an unsubscribed contact"). Returns an empty map when no
     * {@code ListManagementOptions} was supplied. The display-name stripping is the facade's shared
     * send helper, injected as {@code addressExtractor} so this service stays free of facade
     * dependencies. Throws when the contact list does not exist, so a
     * bad reference fails the whole send. A recipient that is not yet a contact is created
     * automatically (matching AWS), then evaluated like any other contact.
     */
    public Map<String, String> collectListManagementOptOuts(Collection<String> addresses,
                                                            ListManagementOptions listManagement, String region,
                                                            UnaryOperator<String> addressExtractor) {
        Objects.requireNonNull(addressExtractor, "addressExtractor is required");
        if (listManagement == null || listManagement.contactListName() == null
                || listManagement.contactListName().isBlank() || addresses == null || addresses.isEmpty()) {
            return Map.of();
        }
        ContactList list = getContactList(listManagement.contactListName(), region);
        String topicName = listManagement.topicName();
        String effectiveTopic = (topicName == null || topicName.isBlank()) ? null : topicName;
        // Fail fast on a topic that isn't defined on the list rather than silently skipping
        // suppression (a typo would otherwise send to everyone). AWS does not document this, so the
        // exact error is best-effort.
        if (effectiveTopic != null && defaultTopicStatus(list, effectiveTopic) == null) {
            throw new AwsException("BadRequestException",
                    "Topic " + effectiveTopic + " does not exist in contact list "
                            + list.getContactListName() + ".", 400);
        }
        // SES checks no subscription for such a topic, not even UnsubscribeAll.
        if (effectiveTopic != null && !isSubscriptionManaged(list, effectiveTopic)) {
            return Map.of();
        }
        Map<String, String> optOuts = new LinkedHashMap<>();
        for (String address : addresses) {
            if (address == null || address.isBlank() || optOuts.containsKey(address)) {
                continue;
            }
            String email = addressExtractor.apply(address);
            if (email == null || email.isBlank()) {
                continue;
            }
            Contact contact = getOrAutoCreateContact(list, email, region);
            if (isListManagementOptedOut(contact, list, effectiveTopic)) {
                optOuts.put(address, SesRecipientEvents.REASON_LIST_OPT_OUT);
            }
        }
        return optOuts;
    }
}
