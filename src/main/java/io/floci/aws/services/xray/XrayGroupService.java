package io.floci.aws.services.xray;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.xray.model.XrayGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The groups of traces an account keeps in a Region. AWS serves a {@code Default} group in every Region, the one every
 * trace belongs to. It is stored only once its insights have been changed.
 */
@ApplicationScoped
public class XrayGroupService {

    private static final Logger LOG = Logger.getLogger(XrayGroupService.class);
    private static final String DEFAULT_NAME = "Default";
    private static final String RESOURCE_TYPE = "group";
    private static final int MAX_GROUPS = 25;

    private final AccountAwareStorageBackend<XrayGroup> groups;

    @Inject
    public XrayGroupService(StorageFactory storageFactory) {
        this(storageFactory.create(XrayService.SERVICE, "xray-groups.json",
                new TypeReference<Map<String, XrayGroup>>() {}));
    }

    XrayGroupService(AccountAwareStorageBackend<XrayGroup> groups) {
        this.groups = groups;
    }

    /** The groups of a Region, the {@code Default} one first and the others by name. */
    List<XrayGroup> list(String region) {
        List<XrayGroup> all = new ArrayList<>(created(region));
        all.sort(Comparator.comparing(XrayGroup::name));
        all.addFirst(defaultGroup(region));
        return all;
    }

    synchronized XrayGroup create(JsonNode request, String region) {
        XrayRequestShapes.check("CreateGroup", request);
        String name = JsonNodes.asText(request.path("GroupName"));
        List<XrayGroup> created = created(region);
        if (DEFAULT_NAME.equals(name) || groups.get(XrayService.storageKey(region, name)).isPresent()) {
            throw XrayService.validation(name + " already exists");
        }
        if (created.size() >= MAX_GROUPS) {
            throw XrayService.validation("An account can have at most " + MAX_GROUPS + " groups in a Region");
        }
        Map<String, String> tags = request.hasNonNull("Tags") ? XrayService.tags(request.path("Tags")) : Map.of();
        if (tags.size() > XrayService.MAX_TAGS) {
            throw XrayService.validation("The resultant tag set must not have more than " + XrayService.MAX_TAGS
                    + " user tags.");
        }
        String id = UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        XrayGroup group = changed(new XrayGroup(name, arn(region, name + "/" + id), null, false, false, tags), request);
        groups.put(XrayService.storageKey(region, name), group);
        LOG.infov("Created X-Ray group {0}", group.arn());
        return group;
    }

    XrayGroup get(JsonNode request, String region) {
        XrayRequestShapes.check("GetGroup", request);
        return named(request, region);
    }

    synchronized XrayGroup update(JsonNode request, String region) {
        XrayRequestShapes.check("UpdateGroup", request);
        XrayGroup group = named(request, region);
        if (DEFAULT_NAME.equals(group.name()) && request.hasNonNull("FilterExpression")) {
            throw XrayService.validation("The filter expression of the " + DEFAULT_NAME + " group cannot be changed");
        }
        XrayGroup updated = changed(group, request);
        groups.put(XrayService.storageKey(region, group.name()), updated);
        return updated;
    }

    synchronized void delete(JsonNode request, String region) {
        XrayRequestShapes.check("DeleteGroup", request);
        XrayGroup group = named(request, region);
        if (DEFAULT_NAME.equals(group.name())) {
            throw XrayService.validation("The " + DEFAULT_NAME + " group cannot be deleted");
        }
        groups.delete(XrayService.storageKey(region, group.name()));
        LOG.infov("Deleted X-Ray group {0}", group.arn());
    }

    /** Whether a trace belongs to the group {@code request} names. Every trace does when it names none. */
    Predicate<XrayFilterExpression.Facts> membership(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GroupName"), null);
        String arn = JsonNodes.asText(request.path("GroupARN"), null);
        return name == null && arn == null ? facts -> true : membership(ofReads(name, arn, region));
    }

    /** Whether a trace belongs to the group of this name or, for {@code byArn}, of this ARN. */
    Predicate<XrayFilterExpression.Facts> membership(String identifier, boolean byArn, String region) {
        return membership(ofReads(byArn ? null : identifier, byArn ? identifier : null, region));
    }

    private static Predicate<XrayFilterExpression.Facts> membership(XrayGroup group) {
        return XrayFilterExpression.compile(group.filterExpression());
    }

    /** The created group {@code arn} names. The {@code Default} group takes no tags. */
    Optional<XrayGroup> tagged(String arn, String region) {
        return created(region).stream().filter(group -> group.arn().equals(arn)).findFirst();
    }

    synchronized void setTags(String arn, Map<String, String> added, List<String> removed, String region) {
        XrayGroup group = tagged(arn, region).orElseThrow(() -> XrayService.validation("Group not found"));
        Map<String, String> tags = new LinkedHashMap<>(group.tags());
        tags.putAll(added);
        removed.forEach(tags::remove);
        XrayService.requireTagsWithinLimit(tags, "group");
        groups.put(XrayService.storageKey(region, group.name()), group.withTags(tags));
    }

    /** The tags of the group {@code arn} names in the account it names, empty when there is none. */
    Map<String, String> storedTags(AwsArnUtils.Arn arn) {
        String nameAndId = arn.resourceAfterType();
        int id = nameAndId.lastIndexOf('/');
        if (!RESOURCE_TYPE.equals(arn.resourceType()) || id < 0) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(groups, arn.accountId(),
                        XrayService.storageKey(arn.region(), nameAndId.substring(0, id)))
                .filter(group -> group.arn().equals(arn.toString())).map(XrayGroup::tags).orElse(Map.of());
    }

    /** The ARN of the caller's group of this name. */
    Optional<String> storedArn(String name, String region) {
        return DEFAULT_NAME.equals(name) ? Optional.of(defaultGroup(region).arn())
                : groups.get(XrayService.storageKey(region, name)).map(XrayGroup::arn);
    }

    private XrayGroup named(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GroupName"), null);
        String arn = JsonNodes.asText(request.path("GroupARN"), null);
        if (name == null && arn == null) {
            throw XrayService.validation("GroupName or GroupARN is required");
        }
        return find(name, arn, region).orElseThrow(() -> XrayService.validation("Group not found"));
    }

    /** The group a read of traces names, which AWS words its refusal of otherwise than the group operations do. */
    private XrayGroup ofReads(String name, String arn, String region) {
        return find(name, arn, region).orElseThrow(() -> XrayService.validation("Group not found."));
    }

    private Optional<XrayGroup> find(String name, String arn, String region) {
        if (name != null && arn != null) {
            throw XrayService.validation("Provide either GroupName or GroupARN");
        }
        if (arn != null && (!AwsArnUtils.isArnFor(arn, XrayService.SERVICE)
                || !RESOURCE_TYPE.equals(AwsArnUtils.parse(arn).resourceType()))) {
            throw XrayService.validation("Invalid GroupARN");
        }
        return list(region).stream()
                .filter(group -> arn == null ? group.name().equals(name) : group.arn().equals(arn))
                .findFirst();
    }

    private List<XrayGroup> created(String region) {
        return groups.scan(key -> key.startsWith(XrayService.storageKey(region, ""))).stream()
                .filter(group -> !DEFAULT_NAME.equals(group.name())).toList();
    }

    private XrayGroup defaultGroup(String region) {
        // Unlike a created group's, its ARN ends in no generated ID.
        return groups.get(XrayService.storageKey(region, DEFAULT_NAME)).orElseGet(() ->
                new XrayGroup(DEFAULT_NAME, arn(region, DEFAULT_NAME), null, false, false, Map.of()));
    }

    private static XrayGroup changed(XrayGroup group, JsonNode request) {
        JsonNode insights = request.path("InsightsConfiguration");
        boolean enabled = JsonNodes.asBoolean(insights.path("InsightsEnabled"), group.insightsEnabled());
        boolean notifications = JsonNodes.asBoolean(insights.path("NotificationsEnabled"),
                enabled && group.notificationsEnabled());
        if (notifications && !enabled) {
            throw XrayService.validation("Notifications can be enabled for Insights enabled group only");
        }
        return new XrayGroup(group.name(), group.arn(),
                JsonNodes.asText(request.path("FilterExpression"), group.filterExpression()), enabled, notifications,
                group.tags());
    }

    private String arn(String region, String name) {
        return AwsArnUtils.Arn.of(XrayService.SERVICE, region, groups.accountId(), RESOURCE_TYPE + "/" + name)
                .toString();
    }
}
