package io.floci.aws.services.route53;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.route53.model.CidrCollection;
import io.floci.aws.services.route53.model.CidrRoutingConfig;
import io.floci.core.storage.StorageBackend;
import tools.jackson.core.type.TypeReference;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * The CIDR collections IP-based record sets route by. {@link Route53Service} calls it under its own lock, since a
 * collection and the record sets naming it are checked against each other.
 */
final class CidrCollections {

    static final String PUT = "PUT";
    /** The changes one request may make: AWS refuses more, although its model allows 1000. */
    static final int MAX_CHANGES = 100;
    private static final int PAGE_SIZE = 100;
    /** AWS refuses a longer token, although its model allows 1024 characters. */
    private static final int MAX_TOKEN_LENGTH = 256;
    /** The longest prefixes a block may have; a zero bit block is the default location. */
    private static final int MAX_IPV4_PREFIX = 24;
    private static final int MAX_IPV6_PREFIX = 48;

    /** A change of the blocks of one location. */
    record Change(String locationName, String action, List<String> blocks) {
    }

    /** A block and the location holding it. */
    record Block(String block, String locationName) {
    }

    private final StorageBackend<String, CidrCollection> collections;
    private final RegionResolver regions;
    private final SignedMarkers tokens = new SignedMarkers(MAX_TOKEN_LENGTH);

    CidrCollections(StorageFactory factory, RegionResolver regions) {
        this.collections = factory.create("route53", "route53-cidr-collections.json",
                new TypeReference<Map<String, CidrCollection>>() {});
        this.regions = regions;
    }

    /** Creates the collection, or answers the one an earlier request with the same name and reference created. */
    CidrCollection create(String name, String callerReference) {
        Optional<CidrCollection> existing = collections.scan(id -> true).stream()
                .filter(collection -> name.equals(collection.name())).findFirst();
        if (existing.isPresent()) {
            if (!existing.get().callerReference().equals(callerReference)) {
                throw new AwsException("CidrCollectionAlreadyExistsException", null, 400);
            }
            return existing.get();
        }
        String id = UUID.randomUUID().toString();
        String arn = regions.buildGlobalArn("route53", "", "cidrcollection/" + id);
        CidrCollection collection = new CidrCollection(id, arn, name, callerReference, 1, Map.of());
        collections.put(id, collection);
        return collection;
    }

    /** Makes every change or none, against {@code expectedVersion} when the request names one. */
    void change(String id, Long expectedVersion, List<Change> changes) {
        List<Change> checked = changes.stream()
                .map(change -> new Change(change.locationName(), change.action(),
                        change.blocks().stream().map(CidrCollections::canonicalBlock).toList()))
                .toList();
        CidrCollection collection = require(id);
        if (expectedVersion != null && expectedVersion != collection.version()) {
            throw new AwsException("CidrCollectionVersionMismatchException", null, 409);
        }
        Map<String, String> locations = new HashMap<>(collection.locationsByBlock());
        for (Change change : checked) {
            for (String block : change.blocks()) {
                if (!PUT.equals(change.action())) {
                    locations.remove(block, change.locationName());
                } else if (!change.locationName().equals(
                        locations.computeIfAbsent(block, added -> change.locationName()))) {
                    throw new AwsException("CidrBlockInUseException", null, 400);
                }
            }
        }
        collections.put(id, collection.withBlocks(locations));
    }

    /** Deletes a collection that holds no location and, as {@code routed} says, no record set names. */
    void delete(String id, boolean routed) {
        CidrCollection collection = require(id);
        if (routed || !collection.locationsByBlock().isEmpty()) {
            throw new AwsException("CidrCollectionInUseException", null, 400);
        }
        collections.delete(id);
    }

    CidrCollection require(String id) {
        return collections.get(id)
                .orElseThrow(() -> new AwsException("NoSuchCidrCollectionException", null, 404));
    }

    PaginatedResult<CidrCollection> list(String maxResults, String token) {
        return page(collections.scan(id -> true), CidrCollection::id, maxResults, token, "collections");
    }

    PaginatedResult<String> locations(String id, String maxResults, String token) {
        List<String> names = require(id).locationsByBlock().values().stream().distinct().toList();
        return page(names, Function.identity(), maxResults, token, "locations:" + id);
    }

    /** The blocks of the collection, or of its {@code locationName} when one is given. */
    PaginatedResult<Block> blocks(String id, String locationName, String maxResults, String token) {
        List<Block> blocks = require(id).locationsByBlock().entrySet().stream()
                .filter(held -> locationName == null || locationName.equals(held.getValue()))
                .map(held -> new Block(held.getKey(), held.getValue()))
                .toList();
        return page(blocks, block -> block.locationName() + " " + block.block(), maxResults, token,
                "blocks:" + id + ":" + (locationName == null ? "" : locationName));
    }

    /** Whether {@code routing} names a location of an existing collection, or the default location of one. */
    boolean holds(CidrRoutingConfig routing) {
        return collections.get(routing.collectionId())
                .filter(collection -> CidrRoutingConfig.DEFAULT_LOCATION.equals(routing.locationName())
                        || collection.locationsByBlock().containsValue(routing.locationName()))
                .isPresent();
    }

    private <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursorOf, String maxResults, String token,
                                        String list) {
        int limit = pageSize(maxResults);
        if (token != null) {
            Route53RequestShapes.requireMember("ListCidrCollections", "NextToken", token);
            Route53RequestShapes.requireLength("nextToken", token, MAX_TOKEN_LENGTH);
        }
        return Pagination.slice(items.stream().sorted(Comparator.comparing(cursorOf)).toList(), cursorOf, limit, token,
                tokens, regions.getAccountId() + ":" + list + ":", refused -> Route53RequestShapes.invalidInput(null));
    }

    private static int pageSize(String maxResults) {
        if (maxResults == null) {
            return PAGE_SIZE;
        }
        BigInteger requested;
        try {
            requested = new BigInteger(maxResults);
        } catch (NumberFormatException e) {
            throw Route53RequestShapes.invalidInput("Max items must be a positive integer.");
        }
        if (requested.signum() <= 0) {
            throw Route53RequestShapes.invalidInput("Max items must be a positive integer.");
        }
        return requested.min(BigInteger.valueOf(PAGE_SIZE)).intValueExact();
    }

    /** The block in canonical form, refused when its prefix is not one Route 53 takes or it has host bits set. */
    private static String canonicalBlock(String cidr) {
        int slash = cidr.lastIndexOf('/');
        String canonical = CidrCanonicalizer.canonicalize(cidr).orElse(null);
        if (canonical == null) {
            throw invalidBlock(cidr);
        }
        String prefix = canonical.substring(canonical.lastIndexOf('/') + 1);
        boolean ipv6 = canonical.indexOf(':') >= 0;
        String address = canonical.substring(0, canonical.lastIndexOf('/'));
        boolean sameNetwork = ipv6 ? CidrCanonicalizer.sameAddress(address, cidr.substring(0, slash))
                : canonical.equals(cidr);
        int length = Integer.parseInt(prefix);
        if (!sameNetwork || !prefix.equals(cidr.substring(slash + 1)) || length < 1
                || length > (ipv6 ? MAX_IPV6_PREFIX : MAX_IPV4_PREFIX)) {
            throw invalidBlock(cidr);
        }
        return canonical;
    }

    private static AwsException invalidBlock(String cidr) {
        return Route53RequestShapes.invalidInput("Invalid CIDR Prefix: " + cidr);
    }
}
