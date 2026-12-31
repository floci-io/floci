package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ses.model.MultiRegionEndpoint;
import io.floci.aws.services.ses.model.Tag;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * SES v2 multi-region endpoints (global endpoints). An endpoint belongs to the Region it was created in and is ready
 * as soon as it is created. A send that names one by {@code EndpointId} runs in that Region ({@link #sendRegion}).
 */
@ApplicationScoped
public class SesMultiRegionEndpointService implements SesTaggable {

    private static final Logger LOG = Logger.getLogger(SesMultiRegionEndpointService.class);

    private static final String ID_CHARACTERS = "abcdefghijklmnopqrstuvwxyz0123456789";

    private final StorageBackend<String, MultiRegionEndpoint> endpointStore;
    private final Clock clock;
    private final SecureRandom random;
    // A create, delete or tag change reads the endpoint and then writes it, so two of them must not interleave.
    private final Object mutationLock = new Object();

    @Inject
    public SesMultiRegionEndpointService(StorageFactory storageFactory, Clock clock) {
        this(storageFactory.create("ses", "ses-multi-region-endpoints.json",
                new TypeReference<Map<String, MultiRegionEndpoint>>() {}), clock, new SecureRandom());
    }

    SesMultiRegionEndpointService(StorageBackend<String, MultiRegionEndpoint> endpointStore, Clock clock,
                                  SecureRandom random) {
        this.endpointStore = endpointStore;
        this.clock = clock;
        this.random = random;
    }

    public MultiRegionEndpoint create(String name, List<String> routeRegions, List<Tag> tags, String region) {
        if (routeRegions.size() != 1) {
            throw badRequest("Number of routes must be equal to 1.");
        }
        String secondary = routeRegions.getFirst();
        if (!AwsRegions.KNOWN_IDS.contains(secondary)
                || !AwsRegions.partitionFor(secondary).equals(AwsRegions.partitionFor(region))) {
            throw badRequest("Invalid secondary region " + secondary + ".");
        }
        if (secondary.equals(region)) {
            throw badRequest("The secondary region must be different from the primary region.");
        }
        SesTags.validate(tags);
        String key = key(region, name);
        MultiRegionEndpoint endpoint = new MultiRegionEndpoint(name, randomText(8) + "." + randomText(3), region,
                secondary, clock.instant(), tags);
        synchronized (mutationLock) {
            if (endpointStore.get(key).isPresent()) {
                throw new AwsException("AlreadyExistsException", "Endpoint already exists.", 400);
            }
            endpointStore.put(key, endpoint);
        }
        LOG.infov("Created SES multi-region endpoint {0} ({1}) from {2} to {3}", name, endpoint.endpointId(), region,
                secondary);
        return endpoint;
    }

    public MultiRegionEndpoint get(String name, String region) {
        // SES answers this read with no message, unlike the delete.
        return endpointStore.get(key(region, name))
                .orElseThrow(() -> new AwsException("NotFoundException", null, 404));
    }

    public PaginatedResult<MultiRegionEndpoint> list(String region, Integer pageSize, String nextToken) {
        String prefix = key(region, "");
        List<MultiRegionEndpoint> endpoints = endpointStore.scan(k -> k.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(MultiRegionEndpoint::endpointName))
                .toList();
        return SesListPaging.V2_LIST_MULTI_REGION_ENDPOINTS.page(region, endpoints,
                MultiRegionEndpoint::endpointName, pageSize, nextToken);
    }

    public void delete(String name, String region) {
        String key = key(region, name);
        synchronized (mutationLock) {
            if (endpointStore.get(key).isEmpty()) {
                throw endpointNotFound();
            }
            endpointStore.delete(key);
        }
        LOG.infov("Deleted SES multi-region endpoint {0} in region {1}", name, region);
    }

    /**
     * The Region a send naming {@code endpointId} runs in: the endpoint's primary one, whatever Region the request is
     * signed for, since an SDK signs such a send for every Region. SES shares the sends between the two Regions, and
     * Floci keeps to one so that a sent message is always found in the same place.
     */
    public String sendRegion(String endpointId) {
        return primaryRegion(endpointId).orElseThrow(SesMultiRegionEndpointService::endpointNotFound);
    }

    /** The primary Region of the account's endpoint {@code endpointId}, empty when it has none by that ID. */
    Optional<String> primaryRegion(String endpointId) {
        return endpointStore.scan(k -> true).stream()
                .filter(endpoint -> endpoint.endpointId().equals(endpointId))
                .map(MultiRegionEndpoint::primaryRegion)
                .findFirst();
    }

    @Override
    public List<Tag> storedTags(String name, String region, String accountId) {
        return AccountAwareStorageBackend.readInAccount(endpointStore, accountId, key(region, name))
                .map(MultiRegionEndpoint::tags)
                .orElse(List.of());
    }

    @Override
    public List<Tag> listTags(String name, String region) {
        return tagTarget(name, region).tags();
    }

    @Override
    public void tag(String name, String region, List<Tag> newTags) {
        changeTags(name, region, tags -> SesTags.merge(tags, newTags));
    }

    @Override
    public void untag(String name, String region, List<String> tagKeys) {
        Set<String> removed = Set.copyOf(tagKeys);
        changeTags(name, region, tags -> tags.stream().filter(tag -> !removed.contains(tag.key())).toList());
    }

    private void changeTags(String name, String region, UnaryOperator<List<Tag>> change) {
        synchronized (mutationLock) {
            MultiRegionEndpoint endpoint = tagTarget(name, region);
            endpointStore.put(key(region, name), endpoint.withTags(change.apply(endpoint.tags())));
        }
    }

    private MultiRegionEndpoint tagTarget(String name, String region) {
        return endpointStore.get(key(region, name)).orElseThrow(() -> new AwsException("NotFoundException",
                "No MultiRegionEndpoint present with name: " + name, 404));
    }

    private String randomText(int length) {
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            text.append(ID_CHARACTERS.charAt(random.nextInt(ID_CHARACTERS.length())));
        }
        return text.toString();
    }

    private static AwsException endpointNotFound() {
        return new AwsException("NotFoundException", "Endpoint does not exist.", 404);
    }

    private static AwsException badRequest(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }
}
