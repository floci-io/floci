package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.services.redshift.spectrum.FederatedPostgresTypes.MappedColumn;
import io.floci.aws.services.redshift.spectrum.FederatedPostgresTypes.SourceColumn;
import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;

class FederatedPostgresTypesTest {

    private static MappedColumn map(String name, String typeName, String formattedType) {
        return FederatedPostgresTypes.map(new SourceColumn(name, typeName, "b", "N", formattedType, true));
    }

    @Test
    void mapsNativeScalarAndTemporalTypes() {
        assertThat(map("c1", "int2", "smallint").redshiftType(), equalTo("SMALLINT"));
        assertThat(map("c2", "int4", "integer").redshiftType(), equalTo("INTEGER"));
        assertThat(map("c3", "int8", "bigint").redshiftType(), equalTo("BIGINT"));
        assertThat(map("c4", "bool", "boolean").redshiftType(), equalTo("BOOLEAN"));
        assertThat(map("c5", "float4", "real").redshiftType(), equalTo("REAL"));
        assertThat(map("c6", "float8", "double precision").redshiftType(), equalTo("DOUBLE PRECISION"));
        assertThat(map("c7", "date", "date").redshiftType(), equalTo("DATE"));
        assertThat(map("c8", "timestamp", "timestamp without time zone").redshiftType(), equalTo("TIMESTAMP"));
        assertThat(map("c9", "timestamptz", "timestamp with time zone").redshiftType(), equalTo("TIMESTAMPTZ"));
        assertThat(map("c10", "bytea", "bytea").redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(map("c10", "bytea", "bytea").readAsText(), equalTo(true));
        assertThat(map("c10", "bytea", "bytea").selectExpression(), equalTo("\"c10\"::text"));
    }

    @Test
    void mapsNumericWithValidPrecisionToDecimalAndBareOrWideNumericToVarchar() {
        MappedColumn dec = map("price", "numeric", "numeric(12,2)");
        assertThat(dec.redshiftType(), equalTo("DECIMAL(12,2)"));
        assertThat(dec.readAsText(), equalTo(false));
        assertThat(dec.selectExpression(), equalTo("\"price\""));

        MappedColumn bare = map("amount", "numeric", "numeric");
        assertThat(bare.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(bare.readAsText(), equalTo(true));
        assertThat(bare.selectExpression(), equalTo("\"amount\"::text"));

        MappedColumn tooWide = map("huge", "numeric", "numeric(50,4)");
        assertThat(tooWide.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(tooWide.readAsText(), equalTo(true));
    }

    @Test
    void mapsCharacterAndVarcharLengthsWithinRedshiftLimits() {
        MappedColumn ch = map("code", "bpchar", "character(4)");
        assertThat(ch.redshiftType(), equalTo("CHAR(4)"));
        assertThat(ch.readAsText(), equalTo(false));

        MappedColumn vc = map("name", "varchar", "character varying(120)");
        assertThat(vc.redshiftType(), equalTo("VARCHAR(120)"));
        assertThat(vc.readAsText(), equalTo(false));

        MappedColumn unbounded = map("notes", "varchar", "character varying");
        assertThat(unbounded.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(unbounded.readAsText(), equalTo(true));

        MappedColumn text = map("body", "text", "text");
        assertThat(text.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(text.readAsText(), equalTo(true));
    }

    @Test
    void mapsJsonUuidIntervalArraysAndEnumsToVarchar65535AsText() {
        for (String typeName : new String[]{"json", "jsonb", "uuid", "interval", "time", "timetz",
                "inet", "cidr", "macaddr", "money", "xml", "oid"}) {
            MappedColumn mapped = map("col", typeName, typeName);
            assertThat(typeName, mapped.redshiftType(), equalTo("VARCHAR(65535)"));
            assertThat(typeName, mapped.readAsText(), equalTo(true));
            assertThat(typeName, mapped.selectExpression(), equalTo("\"col\"::text"));
        }

        MappedColumn arrayCol = FederatedPostgresTypes.map(
                new SourceColumn("tags", "_text", "b", "A", "text[]", true));
        assertThat(arrayCol.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(arrayCol.readAsText(), equalTo(true));

        MappedColumn enumCol = FederatedPostgresTypes.map(
                new SourceColumn("status", "order_status", "e", "E", "order_status", false));
        assertThat(enumCol.redshiftType(), equalTo("VARCHAR(65535)"));
        assertThat(enumCol.readAsText(), equalTo(true));
        assertThat(enumCol.nullable(), equalTo(false));
    }
}
