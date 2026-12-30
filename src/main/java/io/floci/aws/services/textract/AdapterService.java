package io.floci.aws.services.textract;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.textract.model.Adapter;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The adapters of Amazon Textract, with their tags. No version of an adapter is ever trained. */
@ApplicationScoped
public class AdapterService {

    private static final Logger LOG = Logger.getLogger(AdapterService.class);
    private static final int MAX_ADAPTERS = 10;
    private static final int MAX_TAGS = 50;
    private static final int ID_LENGTH = 12;
    private static final String RESOURCE_PREFIX = "/adapters/";
    /** The one feature type adapters are made for. */
    private static final Set<String> SUPPORTED_FEATURE_TYPES = Set.of("QUERIES");

    private final StorageBackend<String, Adapter> adapters;
    private final RegionResolver regionResolver;
    private final SignedMarkers markers = new SignedMarkers();
    private final Clock clock;

    @Inject
    public AdapterService(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this.adapters = storageFactory.create("textract", "textract-adapters.json",
                new TypeReference<Map<String, Adapter>>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    /** Creates an adapter, or returns the one {@code token} already created from the same request. */
    synchronized Adapter create(Adapter.Creation request, String token, String region) {
        List<Adapter> held = inRegion(region);
        if (token != null) {
            for (Adapter adapter : held) {
                if (token.equals(adapter.clientRequestToken())) {
                    if (adapter.creation().equals(request)) {
                        return adapter;
                    }
                    throw new AwsException("ValidationException",
                            "ClientRequestToken already sent with different parameters.", 400);
                }
            }
        }
        // AWS takes the type twice.
        if (!SUPPORTED_FEATURE_TYPES.equals(new HashSet<>(request.featureTypes()))) {
            throw TextractRequestShapes.invalidParameters();
        }
        requireNameUnused(request.name(), held);
        if (held.size() >= MAX_ADAPTERS) {
            throw quotaExceeded("An account can have at most " + MAX_ADAPTERS + " adapters in a Region.");
        }
        String id = UUID.randomUUID().toString().replace("-", "").substring(0, ID_LENGTH);
        Adapter adapter = new Adapter(id, regionResolver.buildArn("textract", region, RESOURCE_PREFIX + id),
                request.name(), request.description(), request.autoUpdate() == null ? "DISABLED" : request.autoUpdate(),
                request.featureTypes(), clock.instant(), merged(Map.of(), request.tags()), token, request);
        adapters.put(key(region, id), adapter);
        LOG.infov("Created Textract adapter {0}", adapter.arn());
        return adapter;
    }

    Adapter get(String id, String region) {
        return adapters.get(key(region, id)).orElseThrow(() ->
                new AwsException("ResourceNotFoundException", "Adapter Id not found.", 400));
    }

    synchronized Adapter update(String id, String name, String description, String autoUpdate, String region) {
        Adapter adapter = get(id, region);
        if (name == null && description == null && autoUpdate == null) {
            throw TextractRequestShapes.invalidParameters();
        }
        if (name != null && !name.equals(adapter.name())) {
            requireNameUnused(name, inRegion(region));
        }
        Adapter updated = adapter.updated(name, description, autoUpdate);
        adapters.put(key(region, id), updated);
        return updated;
    }

    synchronized void delete(String id, String region) {
        Adapter adapter = get(id, region);
        adapters.delete(key(region, id));
        LOG.infov("Deleted Textract adapter {0}", adapter.arn());
    }

    /** The adapters created after {@code after} and before {@code before}, each of which may be null. */
    PaginatedResult<Adapter> list(Instant after, Instant before, Integer maxResults, String nextToken, String region) {
        if (after != null && before != null && after.isAfter(before)) {
            throw new AwsException("ValidationException", "Request has invalid time range.", 400);
        }
        List<Adapter> matching = inRegion(region).stream()
                .filter(adapter -> after == null || adapter.createdAt().isAfter(after))
                .filter(adapter -> before == null || adapter.createdAt().isBefore(before))
                .toList();
        return Pagination.slice(matching, Adapter::id, maxResults == null ? MAX_ADAPTERS : maxResults, nextToken,
                markers, "textract:ListAdapters:" + regionResolver.getAccountId() + ":" + region + ":" + after + ":"
                        + before, token -> TextractRequestShapes.invalidParameters());
    }

    synchronized void tag(String arn, Map<String, String> tags, String region) {
        Adapter adapter = tagged(arn, region);
        adapters.put(key(region, adapter.id()), adapter.withTags(merged(adapter.tags(), tags)));
    }

    synchronized void untag(String arn, List<String> keys, String region) {
        Adapter adapter = tagged(arn, region);
        Map<String, String> left = new LinkedHashMap<>(adapter.tags());
        keys.forEach(left::remove);
        adapters.put(key(region, adapter.id()), adapter.withTags(left));
    }

    Map<String, String> tags(String arn, String region) {
        return tagged(arn, region).tags();
    }

    /** The tags of the caller's adapter {@code arn} names, empty when there is none. */
    Map<String, String> storedTags(String arn) {
        Adapter adapter = AwsArnUtils.regionIfArn(arn).map(region -> find(arn, region)).orElse(null);
        return adapter == null ? Map.of() : adapter.tags();
    }

    private Adapter tagged(String arn, String region) {
        if (!AwsArnUtils.isArnFor(arn, "textract")) {
            throw TextractRequestShapes.invalidParameters();
        }
        Adapter adapter = find(arn, region);
        if (adapter == null) {
            // Unlike the adapter operations, AWS ends this message without a full stop.
            throw new AwsException("ResourceNotFoundException", "Adapter Id not found", 400);
        }
        return adapter;
    }

    private Adapter find(String arn, String region) {
        if (!AwsArnUtils.isArnFor(arn, "textract")) {
            return null;
        }
        String resource = AwsArnUtils.parse(arn).resource();
        return resource.startsWith(RESOURCE_PREFIX)
                ? adapters.get(key(region, resource.substring(RESOURCE_PREFIX.length())))
                        .filter(adapter -> adapter.arn().equals(arn)).orElse(null)
                : null;
    }

    private static void requireNameUnused(String name, List<Adapter> held) {
        if (held.stream().anyMatch(adapter -> adapter.name().equals(name))) {
            throw new AwsException("ConflictException", "Adapter name already exists.", 400);
        }
    }

    private List<Adapter> inRegion(String region) {
        return adapters.scan(stored -> stored.startsWith(key(region, "")));
    }

    private static Map<String, String> merged(Map<String, String> held, Map<String, String> added) {
        Map<String, String> tags = new LinkedHashMap<>(held);
        tags.putAll(added);
        if (tags.size() > MAX_TAGS) {
            throw quotaExceeded("A resource can have at most " + MAX_TAGS + " tags.");
        }
        return tags;
    }

    private static AwsException quotaExceeded(String message) {
        return new AwsException("ServiceQuotaExceededException", message, 400);
    }

    private static String key(String region, String id) {
        return region + "::" + id;
    }
}
