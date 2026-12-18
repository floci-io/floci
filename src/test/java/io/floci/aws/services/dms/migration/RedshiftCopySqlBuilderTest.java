package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedshiftCopySqlBuilderTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void optionsRequireBucketNameAndApplyDefaults() {
        ObjectNode endpoint = MAPPER.createObjectNode().put("EndpointArn", "arn:aws:dms:us-east-1:000:endpoint:tgt");
        DmsEndpointResolver.EndpointException missing = assertThrows(DmsEndpointResolver.EndpointException.class,
                () -> RedshiftEndpointOptions.from(endpoint));
        assertTrue(missing.getMessage().contains("RedshiftSettings.BucketName"));

        endpoint.putObject("RedshiftSettings").put("BucketName", "dms-staging");
        RedshiftEndpointOptions defaults = RedshiftEndpointOptions.from(endpoint);
        assertEquals("dms-staging", defaults.bucketName());
        assertNull(defaults.bucketFolder());
        assertEquals(RedshiftEndpointOptions.DEFAULT_MAX_FILE_SIZE_KB * 1024L, defaults.maxFileSizeBytes());
        assertTrue(defaults.compressCsvFiles());
        assertFalse(defaults.emptyAsNull());
        assertFalse(defaults.truncateColumns());
        assertFalse(defaults.trimBlanks());
        assertFalse(defaults.acceptAnyDate());

        ObjectNode overflow = MAPPER.createObjectNode().put("EndpointArn", "arn:aws:dms:us-east-1:000:endpoint:tgt");
        overflow.putObject("RedshiftSettings")
                .put("BucketName", "dms-staging")
                .put("MaxFileSize", (Long.MAX_VALUE / 1024L) + 1L);
        DmsEndpointResolver.EndpointException tooBig = assertThrows(DmsEndpointResolver.EndpointException.class,
                () -> RedshiftEndpointOptions.from(overflow));
        assertTrue(tooBig.getMessage().contains("MaxFileSize"));
    }

    @Test
    void optionsReadRedshiftSettingsAndExtraConnectionAttributes() {
        ObjectNode endpoint = MAPPER.createObjectNode()
                .put("ServiceAccessRoleArn", "arn:aws:iam::000:role/endpoint-role")
                .put("ExtraConnectionAttributes", "foo=bar;compressCsvFiles=false;baz=1");
        ObjectNode settings = endpoint.putObject("RedshiftSettings");
        settings.put("BucketName", "stage-bucket")
                .put("BucketFolder", "/nested/folder/")
                .put("MaxFileSize", 512)
                .put("EmptyAsNull", true)
                .put("TruncateColumns", true)
                .put("TrimBlanks", true)
                .put("AcceptAnyDate", true)
                .put("DateFormat", "YYYY-MM-DD")
                .put("TimeFormat", "HH:MI:SS")
                .put("MapBooleanAsBoolean", true);

        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(endpoint);
        assertEquals("nested/folder", options.bucketFolder());
        assertEquals(512L * 1024L, options.maxFileSizeBytes());
        assertFalse(options.compressCsvFiles());
        assertEquals("arn:aws:iam::000:role/endpoint-role", options.serviceAccessRoleArn());
        assertTrue(options.emptyAsNull());
        assertTrue(options.truncateColumns());
        assertTrue(options.trimBlanks());
        assertTrue(options.acceptAnyDate());
        assertEquals("YYYY-MM-DD", options.dateFormat());
        assertEquals("HH:MI:SS", options.timeFormat());
        assertTrue(options.typeOptions().mapBooleanAsBoolean());
    }

    @Test
    void buildRendersCopyOptionsCredentialsAndEscapesQuotes() {
        ObjectNode endpoint = MAPPER.createObjectNode();
        endpoint.putObject("RedshiftSettings")
                .put("BucketName", "stage-bucket")
                .put("CompressCsvFiles", true)
                .put("EmptyAsNull", true)
                .put("TruncateColumns", true)
                .put("TrimBlanks", true)
                .put("AcceptAnyDate", true)
                .put("DateFormat", "YYYY'MM'DD")
                .put("TimeFormat", "auto");
        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(endpoint);
        RedshiftRoleAccess.RoleSession creds = new RedshiftRoleAccess.RoleSession(
                "ASIA123", "secret/key+1", "tok/en=2");

        String sql = RedshiftCopySqlBuilder.build("public", "orders", List.of("id", "note"),
                "stage-bucket", "dms/run/public/orders/LOAD00000001.csv.gz", options, creds);

        assertEquals("COPY \"public\".\"orders\" (\"id\", \"note\") "
                + "FROM 's3://stage-bucket/dms/run/public/orders/LOAD00000001.csv.gz' "
                + "CREDENTIALS 'aws_access_key_id=ASIA123;aws_secret_access_key=secret/key+1;token=tok/en=2' "
                + "CSV GZIP EMPTYASNULL TRUNCATECOLUMNS TRIMBLANKS ACCEPTANYDATE "
                + "DATEFORMAT 'YYYY''MM''DD' TIMEFORMAT 'auto'", sql);

        String redacted = RedshiftCopySqlBuilder.redact("error with secret/key+1 and tok/en=2", creds);
        assertEquals("error with *** and ***", redacted);
    }

    @Test
    void buildRejectsUnsafeBucketOrKeyAndOmitsGzipWhenDisabled() {
        ObjectNode endpoint = MAPPER.createObjectNode();
        endpoint.putObject("RedshiftSettings")
                .put("BucketName", "stage-bucket")
                .put("CompressCsvFiles", false);
        RedshiftEndpointOptions options = RedshiftEndpointOptions.from(endpoint);

        String sql = RedshiftCopySqlBuilder.build("sales", "items", List.of("id"),
                "stage-bucket", "dms/run/sales/items/LOAD00000001.csv", options, null);
        assertEquals("COPY \"sales\".\"items\" (\"id\") FROM 's3://stage-bucket/dms/run/sales/items/LOAD00000001.csv' CSV",
                sql);

        assertThrows(IllegalArgumentException.class, () -> RedshiftCopySqlBuilder.build(
                "sales", "items", List.of("id"), "stage-bucket", "bad key.csv", options, null));
    }
}
