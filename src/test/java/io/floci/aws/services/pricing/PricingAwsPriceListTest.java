package io.floci.aws.services.pricing;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code GetProducts} read from AWS's price list files, served from a local copy of AWS's own files: the offer
 * index; for AWSCodeDeploy, the version index and current region index, the current file for every Region and for
 * us-east-1, and the region index and us-east-1 file of the version before it; for AWSCloudMap, whose file for every
 * Region holds more products than a page, the version index and that file. The files are AWS's, byte for byte, from
 * {@code https://pricing.us-east-1.amazonaws.com} under the same paths. The server answers with an entity tag and
 * honors {@code If-None-Match}, and gives the offer index a {@code Cache-Control} max-age, as AWS's server does.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PricingAwsPriceListTest {

    private static final String FIXTURES = "pricing/aws-price-list";
    private static final String OFFER_INDEX = "/offers/v1.0/aws/index.json";
    private static final String SERVICE = "AWSCodeDeploy";
    private static final String CODEDEPLOY = "/offers/v1.0/aws/" + SERVICE;
    private static final String CURRENT_REGION_INDEX = CODEDEPLOY + "/current/region_index.json";
    private static final String CLOUDMAP = "AWSCloudMap";

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> servedInstead = new ConcurrentHashMap<>();
    private final Map<String, Integer> requests = new ConcurrentHashMap<>();
    /** The requests answered with a body, rather than 304 Not Modified, by path. */
    private final Map<String, Integer> bodies = new ConcurrentHashMap<>();
    /** Paths the server answers with headers and then no body until the test ends. */
    private final Set<String> stalled = ConcurrentHashMap.newKeySet();
    private final CountDownLatch testEnded = new CountDownLatch(1);
    private HttpServer server;
    private URI offerIndex;
    private PricingService pricing;

    @TempDir
    Path cache;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.merge(path, 1, Integer::sum);
            if (stalled.contains(path)) {
                exchange.sendResponseHeaders(200, 1);
                exchange.getResponseBody().flush();
                awaitTestEnd();
                exchange.close();
                return;
            }
            try (InputStream in = fixture(servedInstead.getOrDefault(path, path))) {
                byte[] body = in == null ? new byte[0] : in.readAllBytes();
                if (in != null) {
                    String etag = "\"" + Integer.toHexString(Arrays.hashCode(body)) + "\"";
                    exchange.getResponseHeaders().set("ETag", etag);
                    if (OFFER_INDEX.equals(path)) {
                        exchange.getResponseHeaders().set("Cache-Control", "max-age=3600");
                    }
                    if (etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
                        exchange.sendResponseHeaders(304, -1);
                        exchange.close();
                        return;
                    }
                    bodies.merge(path, 1, Integer::sum);
                }
                exchange.sendResponseHeaders(in == null ? 404 : 200, body.length == 0 ? -1 : body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
        });
        server.start();
        offerIndex = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + OFFER_INDEX);
        pricing = new PricingService(mapper, new PricingService.SnapshotLoader(null),
                new AwsPriceListFiles(mapper, offerIndex, cache));
    }

    @AfterEach
    void stopServer() {
        testEnded.countDown();
        server.stop(0);
    }

    @Test
    void anExactRegionCodeReadsTheFileTheRegionIndexNames() throws IOException {
        String file = currentRegionFile("us-east-1");

        List<JsonNode> items = items(pricing.getProducts(SERVICE,
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "US-EAST-1")), null, null, null));

        assertEquals(asItems(file), items);
        assertEquals(1, requests.get(file));
        assertNull(requests.get(currentFile(SERVICE)));
    }

    @Test
    void withoutAnExactRegionCodeTheCurrentFileForEveryRegionIsRead() throws IOException {
        JsonNode first = read(currentFile(SERVICE)).path("products").properties().iterator().next().getValue();
        String family = JsonNodes.asText(first.path("productFamily"));

        List<JsonNode> items = items(pricing.getProducts(SERVICE,
                List.of(new PricingService.FilterSpec("TERM_MATCH", "productFamily", family.toUpperCase(Locale.ROOT))),
                null, null, null));

        List<JsonNode> expected = asItems(currentFile(SERVICE)).stream()
                .filter(item -> family.equals(JsonNodes.asText(item.path("product").path("productFamily"))))
                .toList();
        assertFalse(expected.isEmpty());
        assertEquals(expected, items);
        assertEquals(1, requests.get(currentFile(SERVICE)));
    }

    @Test
    void filtersSelectProductsInTheOrderOfTheFile() throws IOException {
        List<JsonNode> all = asItems(currentFile(SERVICE));
        String last = JsonNodes.asText(all.getLast().path("product").path("attributes").path("regionCode"));
        String firstRegion = JsonNodes.asText(all.getFirst().path("product").path("attributes").path("regionCode"));

        List<JsonNode> items = items(pricing.getProducts(SERVICE,
                List.of(new PricingService.FilterSpec("ANY_OF", "regionCode", last + "," + firstRegion)),
                null, null, null));

        assertEquals(List.of(all.getFirst(), all.getLast()), items);
    }

    @Test
    void pagesStepThroughTheMatchesInTheOrderOfTheFile() throws IOException {
        List<JsonNode> all = asItems(currentFile(SERVICE));
        List<JsonNode> paged = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            ObjectNode response = pricing.getProducts(SERVICE, List.of(), null, token, 10);
            List<JsonNode> page = items(response);
            assertTrue(page.size() <= 10);
            paged.addAll(page);
            token = response.path("NextToken").isMissingNode() ? null : JsonNodes.asText(response.path("NextToken"));
            pages++;
        } while (token != null);

        assertEquals(all, paged);
        assertEquals((all.size() + 9) / 10, pages);
    }

    @Test
    void eachFileIsDownloadedOncePerVersion() throws IOException {
        List<PricingService.FilterSpec> usEast1 =
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1"));
        String current = currentRegionFile("us-east-1");
        pricing.getProducts(SERVICE, usEast1, null, null, null);
        pricing.getProducts(SERVICE, usEast1, null, null, null);
        assertEquals(1, requests.get(current));

        String previousVersion = previousVersion();
        servedInstead.put(CURRENT_REGION_INDEX, CODEDEPLOY + "/" + previousVersion + "/region_index.json");
        String previous = currentRegionFile("us-east-1");
        assertNotEquals(current, previous);
        List<JsonNode> items = items(pricing.getProducts(SERVICE, usEast1, null, null, null));
        pricing.getProducts(SERVICE, usEast1, null, null, null);

        assertEquals(asItems(previous), items);
        assertEquals(previousVersion, JsonNodes.asText(items.getFirst().path("version")));
        assertEquals(1, requests.get(previous));
        assertEquals(1, requests.get(current));
    }

    @Test
    void aServiceAwsPublishesNoPricesForIsAnInvalidServiceCode() {
        AwsException e = assertThrows(AwsException.class,
                () -> pricing.getProducts("FlociUnpublished", List.of(), null, null, null));

        assertEquals("InvalidParameterException", e.getErrorCode());
    }

    @Test
    void anIndexIsReusedWhileItsResponseSaysItIsFresh() {
        List<PricingService.FilterSpec> usEast1 =
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1"));

        pricing.getProducts(SERVICE, usEast1, null, null, null);
        pricing.getProducts(SERVICE, usEast1, null, null, null);

        assertEquals(1, requests.get(OFFER_INDEX));
    }

    @Test
    void anUnchangedIndexIsAskedForWithItsEntityTagAndNotDownloadedAgain() {
        List<PricingService.FilterSpec> usEast1 =
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1"));

        pricing.getProducts(SERVICE, usEast1, null, null, null);
        pricing.getProducts(SERVICE, usEast1, null, null, null);

        assertEquals(2, requests.get(CURRENT_REGION_INDEX));
        assertEquals(1, bodies.get(CURRENT_REGION_INDEX));
    }

    @Test
    void anIndexIsFreshForItsMaxAgeLessItsAge() {
        assertEquals(Duration.ofSeconds(30), AwsPriceListFiles.freshFor("max-age=30", null));
        assertEquals(Duration.ofSeconds(20), AwsPriceListFiles.freshFor("max-age=30", "10"));
        assertEquals(Duration.ZERO, AwsPriceListFiles.freshFor("max-age=30", "45"));
        assertEquals(Duration.ofSeconds(60), AwsPriceListFiles.freshFor("public, Max-Age=\"60\"", null));
        assertEquals(Duration.ZERO, AwsPriceListFiles.freshFor("no-cache, max-age=30", null));
        assertEquals(Duration.ZERO, AwsPriceListFiles.freshFor("max-age=30, no-store", null));
        assertEquals(Duration.ZERO, AwsPriceListFiles.freshFor(null, null));
        assertEquals(Duration.ZERO, AwsPriceListFiles.freshFor("max-age=soon", null));
        assertEquals(Duration.ofSeconds(2147483648L),
                AwsPriceListFiles.freshFor("max-age=99999999999999999999", null));
    }

    @Test
    void eachProductHandsOverEveryMatchInTheOrderOfTheFile() throws IOException {
        List<JsonNode> all = asItems(currentFile(SERVICE));
        String last = JsonNodes.asText(all.getLast().path("product").path("attributes").path("regionCode"));
        String firstRegion = JsonNodes.asText(all.getFirst().path("product").path("attributes").path("regionCode"));
        List<JsonNode> every = new ArrayList<>();
        List<JsonNode> matched = new ArrayList<>();

        pricing.eachProduct(SERVICE, List.of(), every::add);
        pricing.eachProduct(SERVICE,
                List.of(new PricingService.FilterSpec("ANY_OF", "regionCode", last + "," + firstRegion)), matched::add);

        assertEquals(all, every);
        assertEquals(List.of(all.getFirst(), all.getLast()), matched);
        assertEquals(1, requests.get(currentFile(SERVICE)));
    }

    @Test
    void eachProductReadsMoreThanAPage() throws IOException {
        List<JsonNode> every = new ArrayList<>();

        pricing.eachProduct(CLOUDMAP, List.of(), every::add);

        assertEquals(asItems(currentFile(CLOUDMAP)), every);
        assertTrue(every.size() > PricingRequestShapes.maxResults("GetProducts"));
    }

    @Test
    void eachProductWithAnExactRegionCodeReadsTheRegionsFile() throws IOException {
        List<JsonNode> every = new ArrayList<>();

        pricing.eachProduct(SERVICE,
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1")), every::add);

        assertEquals(asItems(currentRegionFile("us-east-1")), every);
    }

    @Test
    void theProductsVersionIsTheFileTheIndexNames() throws IOException {
        List<PricingService.FilterSpec> usEast1 =
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1"));
        String current = currentRegionFile("us-east-1");

        assertEquals(current, pricing.productsVersion(SERVICE, usEast1));
        assertEquals(currentFile(SERVICE), pricing.productsVersion(SERVICE, List.of()));

        servedInstead.put(CURRENT_REGION_INDEX, CODEDEPLOY + "/" + previousVersion() + "/region_index.json");
        String previous = pricing.productsVersion(SERVICE, usEast1);
        assertNotEquals(current, previous);
        assertTrue(previous.contains(previousVersion()), previous);
    }

    @Test
    void productsFromTheSnapshotHaveNoVersion() {
        PricingService snapshot = new PricingService(mapper, new PricingService.SnapshotLoader(null));

        assertNull(snapshot.productsVersion("AmazonEC2", List.of()));
    }

    @Test
    void withoutMaxResultsAPageHoldsTheMostTheOperationModels() throws IOException {
        List<JsonNode> all = asItems(currentFile(CLOUDMAP));
        int pageSize = PricingRequestShapes.maxResults("GetProducts");
        assertTrue(all.size() > pageSize);

        ObjectNode first = pricing.getProducts(CLOUDMAP, List.of(), null, null, null);
        ObjectNode second = pricing.getProducts(CLOUDMAP, List.of(), null,
                JsonNodes.asText(first.path("NextToken")), null);

        assertEquals(all.subList(0, pageSize), items(first));
        assertEquals(all.subList(pageSize, all.size()), items(second));
        assertTrue(second.path("NextToken").isMissingNode());
    }

    @Test
    void aTokenPastTheMatchesIsInvalid() throws IOException {
        String pastTheEnd = Base64Url.encode((asItems(currentFile(SERVICE)).size() + 1) + " " + currentFile(SERVICE));

        AwsException e = assertThrows(AwsException.class,
                () -> pricing.getProducts(SERVICE, List.of(), null, pastTheEnd, null));

        assertEquals("InvalidNextTokenException", e.getErrorCode());
    }

    @Test
    void aTokenNoPageWroteIsInvalid() {
        AwsException e = assertThrows(AwsException.class,
                () -> pricing.getProducts(SERVICE, List.of(), null, "not-a-token", null));

        assertEquals("InvalidNextTokenException", e.getErrorCode());
        assertEquals("NextToken is invalid. ", e.getMessage());
    }

    @Test
    void aTokenFromAVersionAwsHasReplacedHasExpired() throws IOException {
        String replacedFile = CODEDEPLOY + "/" + previousVersion() + "/index.json";
        assertNotEquals(currentFile(SERVICE), replacedFile);
        String replaced = Base64Url.encode("1 " + replacedFile);

        AwsException e = assertThrows(AwsException.class,
                () -> pricing.getProducts(SERVICE, List.of(), null, replaced, null));

        assertEquals("ExpiredNextTokenException", e.getErrorCode());
    }

    @Test
    void aDownloadThatStopsSendingFailsInsteadOfWaiting() throws IOException {
        String file = currentRegionFile("us-east-1");
        stalled.add(file);
        PricingService impatient = new PricingService(mapper, new PricingService.SnapshotLoader(null),
                new AwsPriceListFiles(mapper, offerIndex, cache, Duration.ofMillis(300)));

        AwsException e = assertThrows(AwsException.class, () -> impatient.getProducts(SERVICE,
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1")), null, null, null));

        assertEquals("InternalFailure", e.getErrorCode());
        assertEquals(1, requests.get(file));
        try (Stream<Path> left = Files.walk(cache)) {
            assertEquals(List.of(), left.filter(Files::isRegularFile).toList());
        }
    }

    @Test
    void aFailedReadOfAwsFilesIsAnInternalFailure() {
        servedInstead.put(CURRENT_REGION_INDEX, CODEDEPLOY + "/missing.json");

        AwsException e = assertThrows(AwsException.class, () -> pricing.getProducts(SERVICE,
                List.of(new PricingService.FilterSpec("TERM_MATCH", "regionCode", "us-east-1")), null, null, null));

        assertEquals("InternalFailure", e.getErrorCode());
        assertEquals(500, e.getHttpStatus());
    }

    /** The path of the file the served region index names for {@code region}. */
    private String currentRegionFile(String region) throws IOException {
        String regionIndex = servedInstead.getOrDefault(CURRENT_REGION_INDEX, CURRENT_REGION_INDEX);
        return JsonNodes.asText(read(regionIndex).path("regions").path(region).path("currentVersionUrl"));
    }

    /** The path of the service's current file for every Region, as its version index names it. */
    private String currentFile(String service) throws IOException {
        JsonNode versions = read("/offers/v1.0/aws/" + service + "/index.json");
        return JsonNodes.asText(versions.path("versions").path(JsonNodes.asText(versions.path("currentVersion")))
                .path("offerVersionUrl"));
    }

    private String previousVersion() throws IOException {
        JsonNode versions = read(CODEDEPLOY + "/index.json");
        String current = JsonNodes.asText(versions.path("currentVersion"));
        return versions.path("versions").propertyNames().stream()
                .filter(version -> version.compareTo(current) < 0)
                .max(String::compareTo)
                .orElseThrow();
    }

    /** The items {@code GetProducts} answers for every product of the file at {@code path}, in the file's order. */
    private List<JsonNode> asItems(String path) throws IOException {
        JsonNode file = read(path);
        List<JsonNode> items = new ArrayList<>();
        for (Map.Entry<String, JsonNode> product : file.path("products").properties()) {
            ObjectNode item = mapper.createObjectNode();
            item.set("product", product.getValue());
            item.set("serviceCode", file.path("offerCode"));
            ObjectNode terms = item.putObject("terms");
            for (Map.Entry<String, JsonNode> termType : file.path("terms").properties()) {
                JsonNode term = termType.getValue().path(product.getKey());
                if (!term.isMissingNode()) {
                    terms.set(termType.getKey(), term);
                }
            }
            item.set("version", file.path("version"));
            item.set("publicationDate", file.path("publicationDate"));
            items.add(item);
        }
        return items;
    }

    private List<JsonNode> items(ObjectNode response) {
        List<JsonNode> items = new ArrayList<>();
        for (JsonNode entry : response.path("PriceList")) {
            items.add(mapper.readTree(JsonNodes.asText(entry)));
        }
        return items;
    }

    private JsonNode read(String path) throws IOException {
        try (InputStream in = fixture(path)) {
            assertNotNull(in, path);
            return mapper.readTree(in);
        }
    }

    private void awaitTestEnd() {
        try {
            testEnded.await();
        } catch (InterruptedException expected) {
            // The server stops at the end of the test; a handler interrupted then has nothing left to answer.
            Thread.currentThread().interrupt();
        }
    }

    private static InputStream fixture(String path) {
        return PricingAwsPriceListTest.class.getClassLoader().getResourceAsStream(FIXTURES + path);
    }
}
