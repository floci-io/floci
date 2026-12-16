package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftDataColumnMetadataTest {

    static {
        Driver.load();
    }

    private final ObjectMapper om = JacksonConfig.jsonMapper();

    @Test
    void emitsEveryColumnMetadataFieldForEachColumn() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = JdbcConnections.open(url, "sa", "");
             Statement st = c.createStatement()) {
            st.execute("create table t (id int not null, name varchar(50))");
            try (ResultSet rs = st.executeQuery("select id as id, name as name from t")) {
                ArrayNode columns = RedshiftDataColumnMetadata.toColumnMetadata(om, rs.getMetaData());
                assertEquals(2, columns.size());
                JsonNode id = columns.get(0);
                assertEquals("ID", id.get("name").asString().toUpperCase());
                assertTrue(id.has("label"));
                assertTrue(id.has("typeName"));
                assertTrue(id.has("nullable"));
                assertTrue(id.has("length"));
                assertTrue(id.has("precision"));
                assertTrue(id.has("scale"));
                assertTrue(id.has("isCaseSensitive"));
                assertTrue(id.has("isCurrency"));
                assertTrue(id.has("isSigned"));
                assertTrue(id.has("schemaName"));
                assertTrue(id.has("tableName"));
                assertTrue(id.has("columnDefault"));
            }
        }
    }
}
