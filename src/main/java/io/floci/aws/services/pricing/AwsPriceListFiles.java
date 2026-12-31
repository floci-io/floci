package io.floci.aws.services.pricing;

import io.floci.aws.core.common.JsonNodes;
import org.jboss.logging.Logger;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.node.ObjectNode;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * AWS's public price list files, which {@link PricingService} reads {@code GetProducts} from when
 * {@code floci.services.pricing.aws-price-list} is on.
 * <p>
 * The offer index lists every service AWS publishes prices for, with the index of the service's versions and the index
 * of its current files per Region. A file lists the offer's products under their SKUs, then its terms under their type
 * and their product's SKU. Each file is downloaded once into the configured directory, and downloaded again when its
 * index names another version. An index is reused while AWS's response says it is fresh, and is otherwise checked
 * with its entity tag, so an unchanged index is not downloaded again.
 *
 * @see <a href="https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/using-the-aws-price-list-bulk-api.html">AWS Price List Bulk API</a>
 * @see <a href="https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/reading-service-price-list-file-for-services.html">Reading the service price list file</a>
 */
final class AwsPriceListFiles {

    private static final Logger LOG = Logger.getLogger(AwsPriceListFiles.class);
    /** The longest a response stays fresh: RFC 9111 has a cache take any larger delta-seconds as 2^31. */
    private static final long MAX_DELTA_SECONDS = 2147483648L;

    private final ObjectMapper mapper;
    /** Reads one value of a file at a time, leaving the rest of the file to the parser. */
    private final ObjectReader values;
    private final URI offerIndex;
    private final Path root;
    /** How long a connection may take to open, and a read to wait for the next bytes, before the read fails. */
    private final int timeoutMillis;
    private final Map<Path, Object> downloads = new ConcurrentHashMap<>();
    private final Map<URI, Index> indexes = new ConcurrentHashMap<>();

    AwsPriceListFiles(ObjectMapper mapper, URI offerIndex, Path root) {
        this(mapper, offerIndex, root, Duration.ofSeconds(10));
    }

    AwsPriceListFiles(ObjectMapper mapper, URI offerIndex, Path root, Duration timeout) {
        this.mapper = mapper;
        this.values = mapper.reader().without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.offerIndex = offerIndex;
        this.root = root.toAbsolutePath().normalize();
        this.timeoutMillis = Math.toIntExact(timeout.toMillis());
    }

    /**
     * The products a page holds: the matches from {@code start} on, at most {@code limit} of them, in the order the
     * file lists them. {@code more} says whether another match follows them, and {@code matched} counts the matches
     * read, every one of them when there is no more.
     */
    record Page(List<JsonNode> items, boolean more, int matched) {
    }

    /** An index as last read, with its entity tag and the {@link System#nanoTime} it stops being fresh at. */
    private record Index(JsonNode body, String etag, long freshUntil) {
    }

    /**
     * The address of the service's current file, as its index names it: the file for {@code region}, or the file for
     * every Region when it is null. Empty when the index names no file for the Region, and null when AWS publishes no
     * prices for the service. Each version of a file has its own address.
     */
    String currentFile(String serviceCode, String region) throws IOException {
        JsonNode offer = readJson(offerIndex).path("offers").path(serviceCode);
        if (!offer.isObject()) {
            return null;
        }
        if (region == null) {
            String versionIndex = JsonNodes.asText(offer.path("versionIndexUrl"), null);
            JsonNode versions = versionIndex == null ? null : readJson(offerIndex.resolve(versionIndex));
            return versions == null ? "" : JsonNodes.asText(versions.path("versions")
                    .path(JsonNodes.asText(versions.path("currentVersion"), "")).path("offerVersionUrl"), "");
        }
        String regionIndex = JsonNodes.asText(offer.path("currentRegionIndexUrl"), null);
        return regionIndex == null ? "" : JsonNodes.asText(
                readJson(offerIndex.resolve(regionIndex)).path("regions").path(region).path("currentVersionUrl"), "");
    }

    /**
     * The page of the products in {@code file}, the address {@link #currentFile} gave for the service and Region,
     * that {@code matches} accepts, as price list items: each product with its terms of each type, and the offer's
     * service code, version and publication date.
     */
    Page products(String serviceCode, String region, String file, Predicate<JsonNode> matches, int start, int limit)
            throws IOException {
        if (file.isEmpty()) {
            return new Page(List.of(), false, 0);
        }
        return read(localCopy(copyPath(serviceCode, region), offerIndex.resolve(file)), matches, start, limit);
    }

    /**
     * Hands each product in {@code file} that {@code matches} accepts to {@code each}, as the items {@link #products}
     * pages, in the order the file lists them. The file is read twice from start to end, first for where each SKU's
     * terms are and then for the products, and a match's terms are read from where they are. Memory holds the terms'
     * positions rather than the products, and a caller that needs every match reads the file once instead of once per
     * page.
     */
    void eachProduct(String serviceCode, String region, String file, Predicate<JsonNode> matches,
                     Consumer<JsonNode> each) throws IOException {
        if (file.isEmpty()) {
            return;
        }
        Path copy = localCopy(copyPath(serviceCode, region), offerIndex.resolve(file));
        try (FileChannel channel = FileChannel.open(copy, StandardOpenOption.READ)) {
            Map<String, JsonNode> header = new LinkedHashMap<>();
            List<String> termTypes = new ArrayList<>();
            Map<String, long[]> termsAt = new HashMap<>();
            try (JsonParser parser = values.createParser(fromStart(channel))) {
                expect(parser.nextToken(), JsonToken.START_OBJECT, copy);
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String member = parser.currentName();
                    JsonToken value = parser.nextToken();
                    if ("terms".equals(member) && value == JsonToken.START_OBJECT) {
                        locateTerms(parser, termTypes, termsAt);
                    } else if (value.isScalarValue()) {
                        header.put(member, values.readTree(parser));
                    } else {
                        parser.skipChildren();
                    }
                }
            }
            try (JsonParser parser = values.createParser(fromStart(channel))) {
                expect(parser.nextToken(), JsonToken.START_OBJECT, copy);
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String member = parser.currentName();
                    if (parser.nextToken() != JsonToken.START_OBJECT || !"products".equals(member)) {
                        parser.skipChildren();
                        continue;
                    }
                    while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                        String sku = parser.currentName();
                        parser.nextToken();
                        JsonNode product = values.readTree(parser);
                        if (matches.test(product)) {
                            each.accept(item(header, product, termsAt(channel, termTypes, termsAt.get(sku))));
                        }
                    }
                    break;
                }
            }
        }
    }

    /** Where the local copy of the service's file for {@code region}, or for every Region when it is null, is kept. */
    private Path copyPath(String serviceCode, String region) throws IOException {
        Path copy = root.resolve(serviceCode).resolve((region == null ? serviceCode : region) + ".json").normalize();
        if (!copy.startsWith(root)) {
            throw new IOException("price list file outside " + root + ": " + copy);
        }
        return copy;
    }

    /**
     * The index at {@code uri}. An index read before is reused while its response said it is fresh, and is otherwise
     * asked for again with its entity tag, so an unchanged one comes back as 304 Not Modified, without a body.
     */
    private JsonNode readJson(URI uri) throws IOException {
        Index known = indexes.get(uri);
        long now = System.nanoTime();
        if (known != null && known.freshUntil() - now > 0) {
            return known.body();
        }
        HttpURLConnection connection = connect(uri);
        if (known != null && known.etag() != null) {
            connection.setRequestProperty("If-None-Match", known.etag());
        }
        int status = connection.getResponseCode();
        long freshUntil = now + freshFor(connection.getHeaderField("Cache-Control"), connection.getHeaderField("Age"))
                .toNanos();
        if (status == HttpURLConnection.HTTP_NOT_MODIFIED && known != null) {
            connection.disconnect();
            indexes.put(uri, new Index(known.body(), known.etag(), freshUntil));
            return known.body();
        }
        try (InputStream body = bodyOf(uri, connection, status)) {
            JsonNode index = mapper.readTree(body);
            indexes.put(uri, new Index(index, connection.getHeaderField("ETag"), freshUntil));
            return index;
        }
    }

    /**
     * How long a response stays fresh, as RFC 9111 has a cache reckon it: its {@code Cache-Control} max-age less its
     * {@code Age}. Not at all when it gives no max-age, or says {@code no-cache} or {@code no-store}.
     */
    static Duration freshFor(String cacheControl, String age) {
        long maxAge = 0;
        if (cacheControl != null) {
            for (String directive : cacheControl.split(",")) {
                String name = directive.trim().toLowerCase(Locale.ROOT);
                if (name.startsWith("no-cache") || name.equals("no-store")) {
                    return Duration.ZERO;
                }
                if (name.startsWith("max-age=")) {
                    maxAge = deltaSeconds(name.substring("max-age=".length()));
                }
            }
        }
        return Duration.ofSeconds(Math.max(0, maxAge - deltaSeconds(age == null ? "" : age)));
    }

    /** A delta-seconds value, 0 when it is not one, and at most {@link #MAX_DELTA_SECONDS}. */
    private static long deltaSeconds(String value) {
        String digits = value.replace("\"", "").trim();
        if (digits.isEmpty() || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return 0;
        }
        return digits.length() > 10 ? MAX_DELTA_SECONDS : Math.min(Long.parseLong(digits), MAX_DELTA_SECONDS);
    }

    /** The body at {@code uri}, failing when the server answers anything but 200 or stops sending. */
    private InputStream open(URI uri) throws IOException {
        HttpURLConnection connection = connect(uri);
        return bodyOf(uri, connection, connection.getResponseCode());
    }

    /** A connection to {@code uri} that fails when it takes too long to open, or stops sending. */
    private HttpURLConnection connect(URI uri) throws IOException {
        if (!(uri.toURL().openConnection() instanceof HttpURLConnection connection)) {
            throw new IOException("not an HTTP address: " + uri);
        }
        connection.setConnectTimeout(timeoutMillis);
        connection.setReadTimeout(timeoutMillis);
        return connection;
    }

    private static InputStream bodyOf(URI uri, HttpURLConnection connection, int status) throws IOException {
        if (status != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new IOException(uri + " answered " + status);
        }
        return connection.getInputStream();
    }

    /** The local copy of the file at {@code source}, downloaded when the copy is missing or holds another file. */
    private Path localCopy(Path file, URI source) throws IOException {
        Path stamp = file.resolveSibling(file.getFileName() + ".source");
        synchronized (downloads.computeIfAbsent(file, ignored -> new Object())) {
            if (Files.isRegularFile(file) && Files.isRegularFile(stamp)
                    && Files.readString(stamp, StandardCharsets.UTF_8).equals(source.toString())) {
                return file;
            }
            Files.createDirectories(file.getParent());
            Path part = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".part");
            try {
                LOG.infov("Downloading AWS price list file {0}", source);
                try (InputStream body = open(source)) {
                    Files.copy(body, part, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                Files.writeString(stamp, source.toString(), StandardCharsets.UTF_8);
            } finally {
                Files.deleteIfExists(part);
            }
            return file;
        }
    }

    private Page read(Path file, Predicate<JsonNode> matches, int start, int limit) throws IOException {
        Map<String, JsonNode> header = new LinkedHashMap<>();
        Map<String, JsonNode> products = new LinkedHashMap<>();
        Map<String, Map<String, JsonNode>> terms = new LinkedHashMap<>();
        int matched = 0;
        boolean more = false;
        boolean productsRead = false;
        boolean termsBeforeProducts = false;
        try (InputStream in = Files.newInputStream(file); JsonParser parser = values.createParser(in)) {
            expect(parser.nextToken(), JsonToken.START_OBJECT, file);
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String member = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("products".equals(member) && value == JsonToken.START_OBJECT) {
                    while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                        String sku = parser.currentName();
                        parser.nextToken();
                        if (more) {
                            parser.skipChildren();
                            continue;
                        }
                        JsonNode product = values.readTree(parser);
                        if (matches.test(product)) {
                            if (matched >= start && matched - start < limit) {
                                products.put(sku, product);
                            } else if (matched - start >= limit) {
                                more = true;
                            }
                            matched++;
                        }
                    }
                    productsRead = true;
                } else if ("terms".equals(member) && value == JsonToken.START_OBJECT) {
                    if (productsRead) {
                        readTerms(parser, products, terms);
                    } else {
                        termsBeforeProducts = true;
                        parser.skipChildren();
                    }
                } else if (value.isScalarValue()) {
                    header.put(member, values.readTree(parser));
                } else {
                    parser.skipChildren();
                }
            }
        }
        if (termsBeforeProducts && !products.isEmpty()) {
            try (InputStream in = Files.newInputStream(file); JsonParser parser = values.createParser(in)) {
                expect(parser.nextToken(), JsonToken.START_OBJECT, file);
                while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                    String member = parser.currentName();
                    if (parser.nextToken() == JsonToken.START_OBJECT && "terms".equals(member)) {
                        readTerms(parser, products, terms);
                    } else {
                        parser.skipChildren();
                    }
                }
            }
        }
        List<JsonNode> items = new ArrayList<>();
        for (Map.Entry<String, JsonNode> product : products.entrySet()) {
            items.add(item(header, product.getValue(), terms.getOrDefault(product.getKey(), Map.of())));
        }
        return new Page(items, more, matched);
    }

    /** A price list item: the product with its terms of each type, and the offer's service code, version and date. */
    private ObjectNode item(Map<String, JsonNode> header, JsonNode product, Map<String, JsonNode> terms) {
        ObjectNode item = mapper.createObjectNode();
        item.set("product", product);
        item.set("serviceCode", header.get("offerCode"));
        ObjectNode itemTerms = item.putObject("terms");
        terms.forEach(itemTerms::set);
        item.set("version", header.get("version"));
        item.set("publicationDate", header.get("publicationDate"));
        return item;
    }

    /**
     * Notes where each SKU's terms of each type are in the file: for the type at index {@code t} of
     * {@code termTypes}, the terms object starts at byte {@code at[2t]} and ends before byte {@code at[2t + 1]}, both
     * 0 when the SKU has no terms of the type.
     */
    private static void locateTerms(JsonParser parser, List<String> termTypes, Map<String, long[]> termsAt) {
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String termType = parser.currentName();
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                parser.skipChildren();
                continue;
            }
            int type = termTypes.size();
            termTypes.add(termType);
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String sku = parser.currentName();
                JsonToken value = parser.nextToken();
                long start = parser.currentTokenLocation().getByteOffset();
                parser.skipChildren();
                if (value != JsonToken.START_OBJECT) {
                    continue;
                }
                long[] at = termsAt.get(sku);
                if (at == null || at.length < 2 * type + 2) {
                    at = at == null ? new long[2 * type + 2] : Arrays.copyOf(at, 2 * type + 2);
                    termsAt.put(sku, at);
                }
                at[2 * type] = start;
                at[2 * type + 1] = parser.currentTokenLocation().getByteOffset() + 1;
            }
        }
    }

    /** The SKU's terms, by type, read from where {@link #locateTerms} found them. */
    private Map<String, JsonNode> termsAt(FileChannel channel, List<String> termTypes, long[] at) throws IOException {
        Map<String, JsonNode> terms = new LinkedHashMap<>();
        for (int type = 0; at != null && 2 * type < at.length; type++) {
            long start = at[2 * type];
            long end = at[2 * type + 1];
            if (end <= start) {
                continue;
            }
            ByteBuffer bytes = ByteBuffer.allocate(Math.toIntExact(end - start));
            while (bytes.hasRemaining()) {
                if (channel.read(bytes, start + bytes.position()) < 0) {
                    throw new EOFException("price list file ends inside the terms at byte " + start);
                }
            }
            terms.put(termTypes.get(type), values.readTree(bytes.array()));
        }
        return terms;
    }

    /** The file's bytes from the start, read at their positions, so the channel is neither moved nor closed. */
    private static InputStream fromStart(FileChannel channel) {
        return new InputStream() {
            private long position;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                int read = channel.read(ByteBuffer.wrap(bytes, offset, length), position);
                if (read > 0) {
                    position += read;
                }
                return read;
            }
        };
    }

    /** Reads the terms of the products in {@code products}, by product SKU and then term type. */
    private void readTerms(JsonParser parser, Map<String, JsonNode> products,
                           Map<String, Map<String, JsonNode>> terms) {
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String termType = parser.currentName();
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                parser.skipChildren();
                continue;
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String sku = parser.currentName();
                parser.nextToken();
                if (products.containsKey(sku)) {
                    terms.computeIfAbsent(sku, ignored -> new LinkedHashMap<>()).put(termType, values.readTree(parser));
                } else {
                    parser.skipChildren();
                }
            }
        }
    }

    private static void expect(JsonToken actual, JsonToken expected, Path file) throws IOException {
        if (actual != expected) {
            throw new IOException(file + " is not a price list file: found " + actual + ", expected " + expected);
        }
    }
}
