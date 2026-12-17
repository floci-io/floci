package io.floci.aws.services.elasticache;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.CacheEngineVersion;
import software.amazon.awssdk.services.elasticache.model.DescribeCacheEngineVersionsResponse;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ElastiCacheEngineVersionsIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @Test
    void filtersReachTheServiceAndVersionsDecode() {
        try (ElastiCacheClient client = client()) {
            List<CacheEngineVersion> memcached = client.describeCacheEngineVersions(r -> r
                    .engine("memcached").engineVersion("1.6.17")).cacheEngineVersions();
            assertEquals(1, memcached.size());
            assertEquals("memcached1.6", memcached.get(0).cacheParameterGroupFamily());

            List<CacheEngineVersion> defaults = client.describeCacheEngineVersions(r -> r
                    .engine("redis").cacheParameterGroupFamily("redis6.x").defaultOnly(true)).cacheEngineVersions();
            assertEquals(List.of("6.2"), defaults.stream().map(CacheEngineVersion::engineVersion).toList());

            assertEquals(List.of("6.2"), client.describeCacheEngineVersions(r -> r
                    .engine("redis").engineVersion("6.2").defaultOnly(true)).cacheEngineVersions()
                    .stream().map(CacheEngineVersion::engineVersion).toList());
            assertEquals(List.of("8.1"), client.describeCacheEngineVersions(r -> r
                    .engine("valkey").defaultOnly(true)).cacheEngineVersions()
                    .stream().map(CacheEngineVersion::engineVersion).toList());
            assertTrue(client.describeCacheEngineVersions(r -> r
                    .engine("redis").engineVersion("6.0").defaultOnly(true)).cacheEngineVersions().isEmpty());
        }
    }

    @Test
    void defaultOnlyGivesOneVersionPerEngineInPlainStringOrder() {
        try (ElastiCacheClient client = client()) {
            List<CacheEngineVersion> redis = client.describeCacheEngineVersions(r -> r
                    .engine("redis").defaultOnly(true)).cacheEngineVersions();
            assertEquals(List.of("7.1"), redis.stream().map(CacheEngineVersion::engineVersion).toList());
            assertEquals("redis version 7.1", redis.get(0).cacheEngineVersionDescription());
            assertEquals("redis", redis.get(0).cacheEngineDescription());

            List<String> memcached = client.describeCacheEngineVersions(r -> r.engine("memcached"))
                    .cacheEngineVersions().stream().map(CacheEngineVersion::engineVersion).toList();
            assertTrue(memcached.indexOf("1.6.12") < memcached.indexOf("1.6.6"), memcached.toString());
        }
    }

    @Test
    void aMarkerPagesTheCatalogue() {
        try (ElastiCacheClient client = client()) {
            DescribeCacheEngineVersionsResponse first = client.describeCacheEngineVersions(r -> r.maxRecords(20));
            assertEquals(20, first.cacheEngineVersions().size());
            assertNotNull(first.marker());
            DescribeCacheEngineVersionsResponse second = client.describeCacheEngineVersions(r -> r
                    .maxRecords(20).marker(first.marker()));
            assertTrue(!second.cacheEngineVersions().isEmpty());
            assertNull(second.marker());
        }
    }

    private ElastiCacheClient client() {
        return AwsTestClients.create(ElastiCacheClient.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }
}
