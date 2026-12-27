package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Database;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.vertx.core.Vertx;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.LONGEST_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.MALFORMED_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.NAMES;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TABLE;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.TOO_LONG_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.VIEW_PATTERN;
import static io.floci.aws.services.athena.AthenaTableMetadataFixtures.relayedRefusal;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** ListTableMetadata over a real Glue catalog. */
class AthenaTableMetadataServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private AthenaJsonHandler handler;

    @BeforeEach
    void setUp() {
        StorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        GlueService glue = new GlueService(storage, new GlueSchemaRegistryService(storage, regions), regions,
                new ResourceGroupsTaggingService(null), new KmsService(storage, regions));
        glue.createDatabase(new Database("sales"));
        for (String name : NAMES) {
            Table table = new Table();
            table.setName(name);
            glue.createTable("sales", table);
        }
        AthenaService athena = new AthenaService(storage, mock(FlociDuckClient.class), glue, mock(S3Service.class),
                AthenaTestConfigs.realQueries(), mock(Vertx.class), mock(GlueViewDdlBuilder.class), regions,
                mock(AthenaIcebergStatements.class), mock(IamEnforcementFilter.class));
        handler = new AthenaJsonHandler(athena, mock(AthenaNamedQueryService.class), MAPPER);
    }

    @Test
    void anExpressionNarrowsTheListing() throws Exception {
        assertEquals(List.of(VIEW), tableNames(VIEW_PATTERN));
        assertEquals(List.of(TABLE), tableNames(LONGEST_PATTERN));
        assertEquals(List.of(TABLE), tableNames(TABLE));
        assertEquals(List.of(), tableNames("absent"));
    }

    @Test
    void anEmptyOrAbsentExpressionListsEveryTable() throws Exception {
        assertEquals(NAMES, tableNames(""));
        assertEquals(NAMES, tableNames(null));
    }

    @Test
    void anExpressionOver256CharactersIsRefused() {
        AwsException refused = assertThrows(AwsException.class, () -> tableNames(TOO_LONG_PATTERN));

        assertEquals("InvalidRequestException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void aMalformedExpressionRelaysGluesRefusal() {
        AwsException refused = assertThrows(AwsException.class, () -> tableNames(MALFORMED_PATTERN));

        assertEquals("MetadataException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertThat(refused.getMessage(), relayedRefusal());
    }

    private List<String> tableNames(String expression) throws Exception {
        ObjectNode request = MAPPER.createObjectNode()
                .put("CatalogName", AthenaService.DEFAULT_CATALOG).put("DatabaseName", "sales");
        if (expression != null) {
            request.put("Expression", expression);
        }
        try (Response response = handler.handle("ListTableMetadata", request, REGION)) {
            return MAPPER.valueToTree(response.getEntity()).path("TableMetadataList").valueStream()
                    .map(table -> table.path("Name").stringValue()).toList();
        }
    }
}
