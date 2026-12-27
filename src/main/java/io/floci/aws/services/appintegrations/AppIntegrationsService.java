package io.floci.aws.services.appintegrations;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.TagHandler;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appintegrations.model.Application;
import io.floci.aws.services.appintegrations.model.DataIntegration;
import io.floci.aws.services.appintegrations.model.DataIntegrationAssociation;
import io.floci.aws.services.appintegrations.model.EventIntegration;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Amazon AppIntegrations (signing name {@code app-integrations}, API version 2020-07-29).
 * Event integrations are addressed by name, data integrations and applications by generated id; all accept
 * their own ARN wherever the API takes an identifier.
 */
@ApplicationScoped
public class AppIntegrationsService implements TagHandler {

    private static final Logger LOG = Logger.getLogger(AppIntegrationsService.class);

    static final String SERVICE = "app-integrations";
    private static final String EVENT_INTEGRATION_RESOURCE = "event-integration";
    private static final String DATA_INTEGRATION_RESOURCE = "data-integration";
    private static final String DATA_INTEGRATION_ASSOCIATION_RESOURCE = "data-integration-association";
    private static final String APPLICATION_RESOURCE = "application";
    static final String SERVICE_APPLICATION = "SERVICE";
    private static final String STANDARD_APPLICATION = "STANDARD";
    private static final String MCP_SERVER_APPLICATION = "MCP_SERVER";
    private static final String A2A_SERVER_APPLICATION = "A2A_SERVER";
    private static final int MAX_PAGE = 50;
    private static final int MAX_TOKEN_LENGTH = 1000;
    /** The optional members an application keeps as a request gives them. */
    private static final List<String> APPLICATION_SETTINGS = List.of("Description", "ApplicationSourceConfig",
            "Subscriptions", "Publications", "Permissions", "InitializationTimeout", "ApplicationConfig",
            "IframeConfig", "AuthConfig");

    private final StorageBackend<String, EventIntegration> eventIntegrations;
    private final StorageBackend<String, DataIntegration> dataIntegrations;
    private final StorageBackend<String, Application> applications;
    private final StorageBackend<String, DataIntegrationAssociation> dataIntegrationAssociations;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final Object applicationLock = new Object();
    private final Object dataIntegrationLock = new Object();

    @Inject
    public AppIntegrationsService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this.eventIntegrations = storageFactory.create("appintegrations",
                "appintegrations-event-integrations.json",
                new TypeReference<Map<String, EventIntegration>>() {});
        this.dataIntegrations = storageFactory.create("appintegrations",
                "appintegrations-data-integrations.json",
                new TypeReference<Map<String, DataIntegration>>() {});
        this.applications = storageFactory.create("appintegrations", "appintegrations-applications.json",
                new TypeReference<Map<String, Application>>() {});
        this.dataIntegrationAssociations = storageFactory.create("appintegrations",
                "appintegrations-data-integration-associations.json",
                new TypeReference<Map<String, DataIntegrationAssociation>>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public EventIntegration createEventIntegration(String name, String description, JsonNode eventFilter,
                                                   String eventBridgeBus, Map<String, String> tags,
                                                   String region) {
        requireMember(name, "Name");
        requireMember(eventBridgeBus, "EventBridgeBus");
        if (eventFilter == null || !eventFilter.isObject()
                || eventFilter.get("Source") == null || eventFilter.get("Source").isNull()) {
            throw new AwsException("InvalidRequestException", "EventFilter.Source is required", 400);
        }
        if (eventIntegrations.get(key(region, name)).isPresent()) {
            throw new AwsException("DuplicateResourceException",
                    "An event integration named " + name + " already exists.", 409);
        }

        EventIntegration integration = new EventIntegration();
        integration.setName(name);
        integration.setDescription(description);
        integration.setEventIntegrationArn(
                regionResolver.buildArn(SERVICE, region, EVENT_INTEGRATION_RESOURCE + "/" + name));
        integration.setEventBridgeBus(eventBridgeBus);
        integration.setEventFilterSource(JsonNodes.asText(eventFilter.get("Source")));
        integration.setTags(tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>());
        integration.setAccountId(regionResolver.getAccountId());

        eventIntegrations.put(key(region, name), integration);
        LOG.infov("Created AppIntegrations event integration: {0}", name);
        return integration;
    }

    public EventIntegration getEventIntegration(String name, String region) {
        String resolved = resolveIdentifier(name, EVENT_INTEGRATION_RESOURCE);
        return eventIntegrations.get(key(region, resolved))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Event integration " + name + " does not exist.", 404));
    }

    /**
     * {@code Description} is the only updatable member. An absent member leaves the stored
     * value alone, which is how AWS treats an optional member the caller did not send.
     */
    public EventIntegration updateEventIntegration(String name, Optional<String> description, String region) {
        EventIntegration integration = getEventIntegration(name, region);
        description.ifPresent(integration::setDescription);
        eventIntegrations.put(key(region, integration.getName()), integration);
        return integration;
    }

    public void deleteEventIntegration(String name, String region) {
        EventIntegration integration = getEventIntegration(name, region);
        eventIntegrations.delete(key(region, integration.getName()));
        LOG.infov("Deleted AppIntegrations event integration: {0}", integration.getName());
    }

    public List<EventIntegration> listEventIntegrations(String region) {
        String prefix = region + "::";
        return eventIntegrations.scan(k -> k.startsWith(prefix));
    }

    public DataIntegration createDataIntegration(String name, String description, String kmsKey,
                                                 String sourceUri, JsonNode scheduleConfig,
                                                 JsonNode fileConfiguration, JsonNode objectConfiguration,
                                                 Map<String, String> tags, String region) {
        requireMember(name, "Name");
        requireMember(kmsKey, "KmsKey");
        for (DataIntegration existing : listDataIntegrations(region)) {
            if (name.equals(existing.getName())) {
                throw new AwsException("DuplicateResourceException",
                        "A data integration named " + name + " already exists.", 409);
            }
        }

        String id = UUID.randomUUID().toString();
        DataIntegration integration = new DataIntegration();
        integration.setId(id);
        integration.setArn(regionResolver.buildArn(SERVICE, region, DATA_INTEGRATION_RESOURCE + "/" + id));
        integration.setName(name);
        integration.setDescription(description);
        integration.setKmsKey(kmsKey);
        integration.setSourceUri(sourceUri);
        integration.setScheduleConfiguration(scheduleConfig);
        integration.setFileConfiguration(fileConfiguration);
        integration.setObjectConfiguration(objectConfiguration);
        integration.setTags(tags != null ? new LinkedHashMap<>(tags) : new LinkedHashMap<>());
        integration.setAccountId(regionResolver.getAccountId());

        dataIntegrations.put(key(region, id), integration);
        LOG.infov("Created AppIntegrations data integration: {0}", id);
        return integration;
    }

    public DataIntegration getDataIntegration(String identifier, String region) {
        String id = resolveIdentifier(identifier, DATA_INTEGRATION_RESOURCE);
        return dataIntegrations.get(key(region, id))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Data integration " + identifier + " does not exist.", 404));
    }

    public DataIntegration updateDataIntegration(String identifier, Optional<String> name,
                                                 Optional<String> description, String region) {
        DataIntegration integration = getDataIntegration(identifier, region);
        name.ifPresent(integration::setName);
        description.ifPresent(integration::setDescription);
        dataIntegrations.put(key(region, integration.getId()), integration);
        return integration;
    }

    public void deleteDataIntegration(String identifier, String region) {
        synchronized (dataIntegrationLock) {
            DataIntegration integration = getDataIntegration(identifier, region);
            if (!associationsOf(integration, region).isEmpty()) {
                throw new AwsException("InvalidRequestException",
                        "Data integration " + integration.getId() + " has associations and cannot be deleted.", 400);
            }
            dataIntegrations.delete(key(region, integration.getId()));
            LOG.infov("Deleted AppIntegrations data integration: {0}", integration.getId());
        }
    }

    public List<DataIntegration> listDataIntegrations(String region) {
        String prefix = region + "::";
        return dataIntegrations.scan(k -> k.startsWith(prefix));
    }

    /** Associates a client with a data integration, which takes one association in its lifetime. */
    public DataIntegrationAssociation createDataIntegrationAssociation(String identifier, ObjectNode request,
                                                                       String region) {
        request.put("DataIntegrationIdentifier", identifier);
        AppIntegrationsRequestShapes.check("CreateDataIntegrationAssociation", request);
        synchronized (dataIntegrationLock) {
            DataIntegration integration = getDataIntegration(identifier, region);
            List<DataIntegrationAssociation> existing = associationsOf(integration, region);
            if (!existing.isEmpty()) {
                if (repeats(request, existing.getFirst().getCreationRequest())) {
                    return existing.getFirst();
                }
                throw new AwsException("InvalidRequestException",
                        "Data integration " + integration.getId() + " has already been associated.", 400);
            }
            DataIntegrationAssociation association = new DataIntegrationAssociation();
            association.setId(UUID.randomUUID().toString());
            association.setArn(regionResolver.buildArn(SERVICE, region,
                    DATA_INTEGRATION_ASSOCIATION_RESOURCE + "/" + integration.getId() + "/" + association.getId()));
            association.setDataIntegrationId(integration.getId());
            association.setDataIntegrationArn(integration.getArn());
            association.setClientId(textOrNull(request, "ClientId"));
            association.setDestinationUri(textOrNull(request, "DestinationURI"));
            association.setExecutionConfiguration(request.get("ExecutionConfiguration"));
            association.setCreationRequest(request);
            dataIntegrationAssociations.put(key(region, association.getId()), association);
            return association;
        }
    }

    public PaginatedResult<DataIntegrationAssociation> listDataIntegrationAssociations(String identifier,
                                                                                       ObjectNode request,
                                                                                       String region) {
        request.put("DataIntegrationIdentifier", identifier);
        AppIntegrationsRequestShapes.check("ListDataIntegrationAssociations", request);
        DataIntegration integration = getDataIntegration(identifier, region);
        return page(associationsOf(integration, region), DataIntegrationAssociation::getId, request,
                "ListDataIntegrationAssociations:" + integration.getId());
    }

    public void updateDataIntegrationAssociation(String identifier, String associationId, ObjectNode request,
                                                 String region) {
        request.put("DataIntegrationIdentifier", identifier);
        request.put("DataIntegrationAssociationIdentifier", associationId);
        AppIntegrationsRequestShapes.check("UpdateDataIntegrationAssociation", request);
        synchronized (dataIntegrationLock) {
            DataIntegration integration = getDataIntegration(identifier, region);
            DataIntegrationAssociation association = associationsOf(integration, region).stream()
                    .filter(held -> associationId.equals(held.getId()) || associationId.equals(held.getArn()))
                    .findFirst()
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                            "Data integration association " + associationId + " does not exist.", 404));
            association.setExecutionConfiguration(request.get("ExecutionConfiguration"));
            dataIntegrationAssociations.put(key(region, association.getId()), association);
        }
    }

    private List<DataIntegrationAssociation> associationsOf(DataIntegration integration, String region) {
        String prefix = region + "::";
        return dataIntegrationAssociations.scan(k -> k.startsWith(prefix)).stream()
                .filter(association -> integration.getId().equals(association.getDataIntegrationId()))
                .toList();
    }

    public Application createApplication(ObjectNode request, String region) {
        AppIntegrationsRequestShapes.check("CreateApplication", request);
        String type = applicationType(request, STANDARD_APPLICATION);
        checkAuthConfig(type, request.path("AuthConfig"));
        String name = textOrNull(request, "Name");
        synchronized (applicationLock) {
            for (Application existing : applicationsIn(region)) {
                if (repeats(request, existing.getCreationRequest())) {
                    return existing;
                }
                if (request.hasNonNull("ClientToken")
                        && request.get("ClientToken").equals(existing.getCreationRequest().get("ClientToken"))) {
                    throw new AwsException("InvalidRequestException",
                            "The ClientToken was already used to create an application with other parameters.", 400);
                }
            }
            if (findApplication(name, region).isPresent()) {
                throw applicationNameTaken("DuplicateResourceException", name);
            }
            Application application = new Application();
            application.setId(UUID.randomUUID().toString());
            application.setArn(regionResolver.buildArn(SERVICE, region,
                    APPLICATION_RESOURCE + "/" + application.getId()));
            application.setName(name);
            application.setNamespace(textOrNull(request, "Namespace"));
            application.setApplicationType(type);
            application.setSettings(mergedSettings(JsonNodeFactory.instance.objectNode(), request));
            application.setCreationRequest(request);
            Instant now = clock.instant();
            application.setCreatedTime(now);
            application.setLastModifiedTime(now);
            application.setLastModifiedRegion(region);
            request.path("Tags").properties()
                    .forEach(tag -> application.getTags().put(tag.getKey(), JsonNodes.asText(tag.getValue())));
            applications.put(key(region, application.getId()), application);
            LOG.infov("Created AppIntegrations application: {0}", application.getId());
            return application;
        }
    }

    /** A name in use, which the model reports as another error on an update than on a create. */
    private static AwsException applicationNameTaken(String errorCode, String name) {
        return new AwsException(errorCode, "An application named " + name + " already exists.", 409);
    }

    public Application getApplication(String identifier, String region) {
        AppIntegrationsRequestShapes.check("GetApplication",
                JsonNodeFactory.instance.objectNode().put("Arn", identifier));
        return requireApplication(identifier, region);
    }

    public PaginatedResult<Application> listApplications(ObjectNode request, String region) {
        AppIntegrationsRequestShapes.check("ListApplications", request);
        String type = textOrNull(request, "ApplicationType");
        List<Application> listed = applicationsIn(region).stream()
                .filter(application -> type == null || type.equals(application.getApplicationType()))
                .toList();
        return page(listed, Application::getId, request,
                "ListApplications:" + region + ":" + (type == null ? "" : type));
    }

    /** Changes the members the request has; the namespace, and an MCP server's access URL, are fixed at creation. */
    public void updateApplication(String identifier, ObjectNode request, String region) {
        request.put("Arn", identifier);
        AppIntegrationsRequestShapes.check("UpdateApplication", request);
        synchronized (applicationLock) {
            Application application = requireApplication(identifier, region);
            String name = textOrNull(request, "Name");
            if (name != null && applicationsIn(region).stream().anyMatch(other ->
                    name.equals(other.getName()) && !application.getId().equals(other.getId()))) {
                throw applicationNameTaken("ConflictException", name);
            }
            String type = applicationType(request, application.getApplicationType());
            ObjectNode settings = mergedSettings((ObjectNode) application.getSettings(), request);
            checkAuthConfig(type, settings.path("AuthConfig"));
            if (MCP_SERVER_APPLICATION.equals(application.getApplicationType())
                    && !accessUrl(settings).equals(accessUrl(application.getSettings()))) {
                throw new AwsException("UnsupportedOperationException",
                        "The access URL of an MCP_SERVER application cannot be changed.", 400);
            }
            if (name != null) {
                application.setName(name);
            }
            application.setApplicationType(type);
            application.setSettings(settings);
            application.setLastModifiedTime(clock.instant());
            application.setLastModifiedRegion(region);
            applications.put(key(region, application.getId()), application);
        }
    }

    public void deleteApplication(String identifier, ObjectNode request, String region) {
        request.put("Arn", identifier);
        AppIntegrationsRequestShapes.check("DeleteApplication", request);
        synchronized (applicationLock) {
            Application application = requireApplication(identifier, region);
            applications.delete(key(region, application.getId()));
            LOG.infov("Deleted AppIntegrations application: {0}", application.getId());
        }
    }

    public void requireApplicationForAssociations(String identifier, ObjectNode request, String region) {
        request.put("ApplicationId", identifier);
        AppIntegrationsRequestShapes.check("ListApplicationAssociations", request);
        Application application = requireApplication(identifier, region);
        page(List.<Application>of(), Application::getId, request,
                "ListApplicationAssociations:" + application.getId());
    }

    /** The ARN of the caller's application of the name in the Region; empty when it holds none. */
    public Optional<String> findApplication(String name, String region) {
        return applicationsIn(region).stream()
                .filter(application -> name.equals(application.getName()))
                .map(Application::getArn)
                .findFirst();
    }

    private List<Application> applicationsIn(String region) {
        String prefix = region + "::";
        return applications.scan(k -> k.startsWith(prefix));
    }

    /** The application of an id or ARN, either with the version suffix the model allows after it. */
    private Application requireApplication(String identifier, String region) {
        String resource = identifier.substring(identifier.lastIndexOf('/') + 1);
        int version = resource.indexOf(':');
        String unversioned = version < 0 || resource.equals(identifier) && AwsArnUtils.looksLikeArn(identifier)
                ? identifier : identifier.substring(0, identifier.length() - resource.length() + version);
        return applications.get(key(region, resolveIdentifier(unversioned, APPLICATION_RESOURCE)))
                .filter(application -> !AwsArnUtils.looksLikeArn(unversioned)
                        || unversioned.equals(application.getArn()))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Application " + identifier + " does not exist.", 404));
    }

    /** The type a request asks for, by {@code ApplicationType} or by the {@code IsService} it replaced. */
    private static String applicationType(JsonNode request, String unspecified) {
        if (request.hasNonNull("ApplicationType")) {
            return textOrNull(request, "ApplicationType");
        }
        if (!request.hasNonNull("IsService")) {
            return unspecified;
        }
        if (request.get("IsService").booleanValue()) {
            return SERVICE_APPLICATION;
        }
        return SERVICE_APPLICATION.equals(unspecified) ? STANDARD_APPLICATION : unspecified;
    }

    /** The rules the API reference states for {@code AuthConfig}, none of which the model carries. */
    private static void checkAuthConfig(String applicationType, JsonNode authConfig) {
        String authType = textOrNull(authConfig, "AuthType");
        boolean storedCredential = authConfig.hasNonNull("CredentialProviderIdentifier");
        String audience = textOrNull(authConfig, "AudienceOverride");
        String problem = null;
        if (authType == null && A2A_SERVER_APPLICATION.equals(applicationType)) {
            problem = "AuthType is required for an A2A_SERVER application.";
        } else if ("API_KEY".equals(authType) && !storedCredential) {
            problem = "CredentialProviderIdentifier is required when AuthType is API_KEY.";
        } else if ("CONNECT_JWT".equals(authType) && storedCredential) {
            problem = "CredentialProviderIdentifier cannot be specified when AuthType is CONNECT_JWT.";
        } else if (audience != null && !"CONNECT_JWT".equals(authType)) {
            problem = "AudienceOverride can be specified only when AuthType is CONNECT_JWT.";
        } else if (audience != null && audience.contains(
                "connect.amazonaws.com")) { // partition-literal: the text AWS refuses
            problem = "AudienceOverride cannot contain connect.amazonaws.com."; // partition-literal: the text AWS refuses
        }
        if (problem != null) {
            throw new AwsException("InvalidRequestException", problem, 400);
        }
    }

    private static ObjectNode mergedSettings(ObjectNode current, JsonNode request) {
        ObjectNode settings = current.deepCopy();
        for (String member : APPLICATION_SETTINGS) {
            if (request.hasNonNull(member)) {
                settings.set(member, request.get(member));
            }
        }
        return settings;
    }

    private static JsonNode accessUrl(JsonNode settings) {
        return settings.path("ApplicationSourceConfig").path("ExternalUrlConfig").path("AccessUrl");
    }

    /** Whether a create is a retry of an earlier one: the same request, under the same {@code ClientToken}. */
    private static boolean repeats(JsonNode request, JsonNode earlier) {
        return request.hasNonNull("ClientToken") && request.equals(earlier);
    }

    private static <T> PaginatedResult<T> page(List<T> all, Function<T, String> cursorOf, JsonNode request,
                                               String listing) {
        Integer maxResults = request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : null;
        List<T> sorted = all.stream().sorted(Comparator.comparing(cursorOf)).toList();
        return Pagination.paginate(sorted, cursorOf, maxResults, textOrNull(request, "NextToken"), MAX_PAGE,
                MAX_PAGE, MAX_TOKEN_LENGTH, "InvalidRequestException", SERVICE + ":" + listing);
    }

    private static String textOrNull(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asText(node.get(member)) : null;
    }

    @Override
    public String serviceKey() {
        return SERVICE;
    }

    /** AppIntegrations models no {@code responseCode} on either tag write, so both answer 200. */
    @Override
    public int tagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public int untagResourceSuccessStatus() {
        return 200;
    }

    @Override
    public Map<String, String> listTags(String region, String arn) {
        Map<String, String> tags = tagsOf(findByArn(arn, region));
        return tags != null ? tags : Map.of();
    }

    @Override
    public void tagResource(String region, String arn, Map<String, String> tags) {
        Object resource = findByArn(arn, region);
        if (tagsOf(resource) == null) {
            setTags(resource, new LinkedHashMap<>());
        }
        tagsOf(resource).putAll(tags);
        store(region, resource);
    }

    @Override
    public void untagResource(String region, String arn, List<String> tagKeys) {
        Object resource = findByArn(arn, region);
        Map<String, String> tags = tagsOf(resource);
        if (tags != null && tagKeys != null) {
            tagKeys.forEach(tags::remove);
        }
        store(region, resource);
    }

    /**
     * The ARN of the caller's data integration of the name in the Region; empty when it holds none.
     */
    public Optional<String> findDataIntegration(String name, String region) {
        return listDataIntegrations(region).stream()
                .filter(integration -> name.equals(integration.getName()))
                .map(DataIntegration::getArn)
                .findFirst();
    }

    /**
     * The tags AppIntegrations holds on the application, event or data integration, or data integration association
     * the ARN names, read in place in the ARN's account and Region, a pre-multi-account entry of the default account included, so reading them leaves the store
     * as it is; empty for any other ARN, one that is not the integration's own (another partition's) included, as
     * {@code findByArn} answers, or an integration it does not hold.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, SERVICE)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] resource = parsed.resource().split("/", 2);
        if (resource.length != 2) {
            return Map.of();
        }
        String key = key(parsed.region(), resource[1]);
        Optional<Map<String, String>> tags = switch (resource[0]) {
            case EVENT_INTEGRATION_RESOURCE -> AccountAwareStorageBackend
                    .readInAccount(eventIntegrations, parsed.accountId(), key)
                    .filter(event -> arn.equals(event.getEventIntegrationArn())).map(EventIntegration::getTags);
            case DATA_INTEGRATION_RESOURCE -> AccountAwareStorageBackend
                    .readInAccount(dataIntegrations, parsed.accountId(), key)
                    .filter(data -> arn.equals(data.getArn())).map(DataIntegration::getTags);
            case APPLICATION_RESOURCE -> AccountAwareStorageBackend
                    .readInAccount(applications, parsed.accountId(), key)
                    .filter(application -> arn.equals(application.getArn())).map(Application::getTags);
            case DATA_INTEGRATION_ASSOCIATION_RESOURCE -> AccountAwareStorageBackend
                    .readInAccount(dataIntegrationAssociations, parsed.accountId(),
                            key(parsed.region(), resource[1].substring(resource[1].indexOf('/') + 1)))
                    .filter(association -> arn.equals(association.getArn())).map(DataIntegrationAssociation::getTags);
            default -> Optional.empty();
        };
        return tags.<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    private Object findByArn(String arn, String region) {
        String prefix = region + "::";
        for (EventIntegration event : eventIntegrations.scan(k -> k.startsWith(prefix))) {
            if (arn.equals(event.getEventIntegrationArn())) {
                return event;
            }
        }
        for (DataIntegration data : dataIntegrations.scan(k -> k.startsWith(prefix))) {
            if (arn.equals(data.getArn())) {
                return data;
            }
        }
        for (Application application : applicationsIn(region)) {
            if (arn.equals(application.getArn())) {
                return application;
            }
        }
        for (DataIntegrationAssociation association : dataIntegrationAssociations.scan(k -> k.startsWith(prefix))) {
            if (arn.equals(association.getArn())) {
                return association;
            }
        }
        throw new AwsException("ResourceNotFoundException", "Resource " + arn + " does not exist.", 404);
    }

    private Map<String, String> tagsOf(Object resource) {
        return switch (resource) {
            case EventIntegration event -> event.getTags();
            case Application application -> application.getTags();
            case DataIntegrationAssociation association -> association.getTags();
            default -> ((DataIntegration) resource).getTags();
        };
    }

    private void setTags(Object resource, Map<String, String> tags) {
        if (resource instanceof EventIntegration event) {
            event.setTags(tags);
        } else if (resource instanceof Application application) {
            application.setTags(tags);
        } else if (resource instanceof DataIntegrationAssociation association) {
            association.setTags(tags);
        } else {
            ((DataIntegration) resource).setTags(tags);
        }
    }

    private void store(String region, Object resource) {
        if (resource instanceof EventIntegration event) {
            eventIntegrations.put(key(region, event.getName()), event);
        } else if (resource instanceof Application application) {
            applications.put(key(region, application.getId()), application);
        } else if (resource instanceof DataIntegrationAssociation association) {
            dataIntegrationAssociations.put(key(region, association.getId()), association);
        } else {
            DataIntegration data = (DataIntegration) resource;
            dataIntegrations.put(key(region, data.getId()), data);
        }
    }

    /**
     * Both the bare identifier and the resource's own ARN are accepted, as AWS does.
     * An ARN naming a different AppIntegrations resource type is rejected rather than
     * silently resolving against the wrong store.
     */
    private String resolveIdentifier(String identifier, String expectedResourceType) {
        if (identifier == null || identifier.isBlank()) {
            throw new AwsException("InvalidRequestException", "Identifier is required", 400);
        }
        if (!AwsArnUtils.looksLikeArn(identifier)) {
            return identifier;
        }
        String resource;
        try {
            resource = AwsArnUtils.parse(identifier).resource();
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidRequestException", "Invalid ARN: " + identifier, 400);
        }
        int slash = resource.indexOf('/');
        if (slash < 0 || slash == resource.length() - 1
                || !expectedResourceType.equals(resource.substring(0, slash))) {
            throw new AwsException("InvalidRequestException", "Invalid ARN: " + identifier, 400);
        }
        return resource.substring(slash + 1);
    }

    private void requireMember(String value, String member) {
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidRequestException", member + " is required", 400);
        }
    }

    private String key(String region, String identifier) {
        return region + "::" + identifier;
    }
}
