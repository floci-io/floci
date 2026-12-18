package io.floci.aws.services.docdb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.elasticache.ElastiCacheMemcachedService;
import io.floci.aws.services.elasticache.ElastiCacheQueryHandler;
import io.floci.aws.services.elasticache.ElastiCacheServerlessQueryHandler;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import io.floci.aws.services.neptune.NeptuneQueryHandler;
import io.floci.aws.services.neptune.NeptuneService;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The RDS family's unpaged list describes omit {@code Marker} when there is no next page, as RDS does (#7900): the
 * model leaves {@code Marker} optional on every one of these responses.
 */
class RdsFamilyListMarkerTest {

    static Stream<Arguments> unpagedListDescribes() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.defaultAvailabilityZone()).thenReturn("us-east-1a");
        DocDbQueryHandler docDb = new DocDbQueryHandler(mock(DocDbService.class), config);
        NeptuneQueryHandler neptune = new NeptuneQueryHandler(mock(NeptuneService.class), config);
        ElastiCacheQueryHandler elastiCache = new ElastiCacheQueryHandler(mock(SigV4Validator.class),
                mock(ElastiCacheService.class), mock(ElastiCacheMemcachedService.class), mock(RegionResolver.class),
                mock(ElastiCacheServerlessQueryHandler.class));
        Function<String, Response> docDbCall = action -> docDb.handle(action, new MultivaluedHashMap<>());
        Function<String, Response> neptuneCall = action -> neptune.handle(action, new MultivaluedHashMap<>());
        Function<String, Response> elastiCacheCall =
                action -> elastiCache.handle(action, new MultivaluedHashMap<>(), "us-east-1");
        return Stream.of(
                Arguments.of("DocumentDB", "DescribeDBClusters", docDbCall),
                Arguments.of("DocumentDB", "DescribeDBInstances", docDbCall),
                Arguments.of("Neptune", "DescribeDBClusters", neptuneCall),
                Arguments.of("Neptune", "DescribeDBInstances", neptuneCall),
                Arguments.of("ElastiCache", "DescribeReplicationGroups", elastiCacheCall),
                Arguments.of("ElastiCache", "DescribeUsers", elastiCacheCall),
                Arguments.of("ElastiCache", "DescribeCacheClusters", elastiCacheCall));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("unpagedListDescribes")
    void anUnpagedListOmitsMarker(String handler, String action, Function<String, Response> call) {
        Response response = call.apply(action);

        assertEquals(200, response.getStatus(), (String) response.getEntity());
        assertFalse(((String) response.getEntity()).contains("<Marker"), "A list with no next page must omit Marker");
    }
}
