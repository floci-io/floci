package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.S3Uri;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CopyStatementParserTest {

    @Test
    void remainingCopyOptionsAreAcceptedTogether() {
        assertNotNull(copyFrom("COPY t FROM 's3://b/k' IGNOREBLANKLINES ROUNDEC IGNOREALLERRORS"));
        assertNotNull(copyFrom("COPY t FROM 's3://b/k' CSV IGNOREBLANKLINES ROUNDEC MAXERROR 2"));
        assertNotNull(copyFrom("COPY t FROM 's3://b/k' JSON 'auto' IGNOREALLERRORS"));
    }

    @Test
    void ignoreAllErrorsCannotBeCombinedWithMaxErrorOrRepeated() {
        assertNull(copyFrom("COPY t FROM 's3://b/k' IGNOREALLERRORS MAXERROR 0"));
        assertNull(copyFrom("COPY t FROM 's3://b/k' MAXERROR 2 IGNOREALLERRORS"));
        for (String option : List.of("IGNOREALLERRORS", "IGNOREBLANKLINES", "ROUNDEC")) {
            assertNull(copyFrom("COPY t FROM 's3://b/k' " + option + " " + option));
            assertNull(copyFrom("COPY t FROM 's3://b/k' " + option + "suffix"));
        }
    }

    @Test
    void copyAndUnloadAcceptDefaultIamRole() {
        CopyStatementParser.S3CopyFrom copy = assertInstanceOf(CopyStatementParser.S3CopyFrom.class,
                CopyStatementParser.parse("COPY people FROM 's3://bucket/data' IAM_ROLE default CSV"));
        assertNull(copy.iamRoleArn());
        assertTrue(copy.defaultIamRoleRequested());
        CopyStatementParser.S3Unload unload = assertInstanceOf(CopyStatementParser.S3Unload.class,
                CopyStatementParser.parse("UNLOAD ('SELECT 1') TO 's3://bucket/out/' IAM_ROLE DEFAULT CSV"));
        assertNull(unload.iamRoleArn());
        assertTrue(unload.defaultIamRoleRequested());
        assertNull(CopyStatementParser.parse("COPY people FROM 's3://bucket/data' IAM_ROLE defaultRole"));
        assertNull(CopyStatementParser.parse("COPY people FROM 's3://bucket/data' IAM_ROLE default IAM_ROLE default"));
    }

    /** parse() returns S3Statement now; every COPY test wants the S3CopyFrom view. */
    private static CopyStatementParser.S3CopyFrom copyFrom(String sql) {
        CopyStatementParser.S3Statement s = CopyStatementParser.parse(sql);
        return (CopyStatementParser.S3CopyFrom) s;
    }

    @Test
    void hashTemporaryTableIsQuotedInBackendCopyAndMetadataLookup() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY #Staging (id) FROM 's3://b/#key' CSV");
        assertNotNull(c);
        assertEquals("\"#staging\"", c.targetTable());
        assertEquals(List.of("id"), c.columns());
        assertEquals("#key", c.keyOrPrefix());
        assertEquals("COPY \"#staging\" (id) FROM STDIN WITH (FORMAT csv, DELIMITER ',')",
                S3CopySimulator.copyBackendSql(c));
        assertTrue(S3CopySimulator.columnInfoQuery(c).contains("to_regclass(E'\"#staging\"')"));
    }

    @Test
    void preservesOrdinaryAndExplicitlyQuotedCopyTargets() {
        assertEquals("public.stage", copyFrom("COPY public.stage FROM 's3://b/k'").targetTable());
        assertEquals("\"#Stage\"", copyFrom("COPY \"#Stage\" FROM 's3://b/k'").targetTable());
        assertNull(copyFrom("COPY public.#stage FROM 's3://b/k'"));
    }

    @Test
    void parsesMinimalCopyFromKey() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY sales FROM 's3://warehouse/data/sales.txt'");
        assertEquals("sales", c.targetTable());
        assertEquals(List.of(), c.columns());
        assertEquals("warehouse", c.bucket());
        assertEquals("data/sales.txt", c.keyOrPrefix());
        assertEquals("|", c.delimiter());
        assertEquals(0, c.headerLines());
        assertFalse(c.gzip());
        assertFalse(c.csv());
        assertNull(c.nullAs());
    }

    @Test
    void parsesColumnsOptionsAndPrefix() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY public.events (id, ts, note) FROM 's3://bkt/evt/' "
                        + "GZIP DELIMITER ',' IGNOREHEADER 2 NULL AS '\\\\N' FORMAT AS CSV");
        assertEquals("public.events", c.targetTable());
        assertEquals(List.of("id", "ts", "note"), c.columns());
        assertEquals("bkt", c.bucket());
        assertEquals("evt/", c.keyOrPrefix());
        assertTrue(c.gzip());
        assertTrue(c.csv());
        assertEquals(",", c.delimiter());
        assertEquals(2, c.headerLines());
        assertEquals("\\N", c.nullAs());
    }

    @Test
    void defaultsDelimiterToCommaForCsvAndTreatsHeaderKeywordAsOneLine() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' CSV HEADER");
        assertEquals(",", c.delimiter());
        assertEquals(1, c.headerLines());
    }

    @Test
    void decodesTabDelimiterToken() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' DELIMITER '\\\\t'");
        assertEquals("\t", c.delimiter());
    }

    @Test
    void bucketOnlyPathGivesEmptyPrefix() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://only-bucket'");
        assertEquals("only-bucket", c.bucket());
        assertEquals("", c.keyOrPrefix());
    }

    @Test
    void stripsLeadingComments() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "-- load nightly\n/* batch */ COPY t FROM 's3://b/k'");
        assertEquals("t", c.targetTable());
    }

    @Test
    void parsesIamRoleOnCopy() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' IAM_ROLE 'arn:aws:iam::000000000000:role/CopyRole'");
        assertEquals("arn:aws:iam::000000000000:role/CopyRole", c.iamRoleArn());
    }

    @Test
    void parsesIamRoleCombinedWithOtherOptions() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' IAM_ROLE 'arn:aws:iam::000000000000:role/CopyRole' "
                        + "GZIP DELIMITER ','");
        assertEquals("arn:aws:iam::000000000000:role/CopyRole", c.iamRoleArn());
        assertTrue(c.gzip());
        assertEquals(",", c.delimiter());
    }

    @Test
    void copyWithoutIamRoleLeavesItNull() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k'");
        assertNull(c.iamRoleArn());
        assertFalse(c.defaultIamRoleRequested());
    }

    @Test
    void quotedDefaultRemainsLiteralRegardlessOfClusterDefault() {
        for (String defaultRole : new String[]{null, "arn:aws:iam::111111111111:role/copy"}) {
            for (String authorization : List.of("IAM_ROLE 'default'", "IAM_ROLE \"default\"",
                    "CREDENTIALS 'aws_iam_role=default'")) {
                CopyStatementParser.S3Statement copy = CopyStatementParser.parse(
                        "COPY people FROM 's3://bucket/data' " + authorization, defaultRole);
                CopyStatementParser.S3Statement unload = CopyStatementParser.parse(
                        "UNLOAD ('SELECT 1') TO 's3://bucket/out/' " + authorization, defaultRole);
                assertNotNull(copy);
                assertNotNull(unload);
                assertEquals("default", copy.iamRoleArn());
                assertEquals("default", unload.iamRoleArn());
                assertFalse(copy.defaultIamRoleRequested());
                assertFalse(unload.defaultIamRoleRequested());
            }
        }
    }

    @Test
    void defaultIamRoleResolvesWithoutChangingCopyOptionsOrExplicitRoles() {
        String role = "arn:aws:iam::111111111111:role/copy";
        CopyStatementParser.S3CopyFrom copy = assertInstanceOf(CopyStatementParser.S3CopyFrom.class,
                CopyStatementParser.parse("COPY t FROM 's3://b/k' IAM_ROLE default CSV GZIP TRUNCATECOLUMNS", role));
        assertEquals(role, copy.iamRoleArn());
        assertTrue(copy.defaultIamRoleRequested());
        assertTrue(copy.csv());
        assertTrue(copy.gzip());
        assertTrue(copy.transforms().truncateColumns());
        CopyStatementParser.S3CopyFrom explicit = assertInstanceOf(CopyStatementParser.S3CopyFrom.class,
                CopyStatementParser.parse("COPY t FROM 's3://b/k' IAM_ROLE 'other-role'", role));
        assertEquals("other-role", explicit.iamRoleArn());
        assertFalse(explicit.defaultIamRoleRequested());
        assertNull(CopyStatementParser.parse("SELECT 1", role));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' IAM_ROLE default ACCESS_KEY_ID 'x' "
                + "SECRET_ACCESS_KEY 'y'", role));
    }

    @Test
    void defaultIamRoleResolvesWithoutChangingUnloadOptions() {
        String role = "arn:aws:iam::111111111111:role/unload";
        CopyStatementParser.S3Unload unload = assertInstanceOf(CopyStatementParser.S3Unload.class,
                CopyStatementParser.parse("UNLOAD ('SELECT 1') TO 's3://b/k' IAM_ROLE default CSV GZIP HEADER MANIFEST", role));
        assertEquals(role, unload.iamRoleArn());
        assertTrue(unload.defaultIamRoleRequested());
        assertEquals("SELECT 1", unload.selectQuery());
        assertTrue(unload.csv());
        assertTrue(unload.gzip());
        assertTrue(unload.header());
        assertTrue(unload.manifest());
    }

    @Test
    void parsesIamRoleOnUnload() {
        CopyStatementParser.S3Unload u = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/p' IAM_ROLE 'arn:aws:iam::000000000000:role/UnloadRole'");
        assertEquals("arn:aws:iam::000000000000:role/UnloadRole", u.iamRoleArn());
    }

    @Test
    void unloadWithoutIamRoleLeavesItNull() {
        CopyStatementParser.S3Unload u = (CopyStatementParser.S3Unload) CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/p'");
        assertNull(u.iamRoleArn());
    }

    @Test
    void rejectsInjectionInTableName() {
        assertNull(CopyStatementParser.parse("COPY t; DROP TABLE u; FROM 's3://b/k'"));
        assertNull(CopyStatementParser.parse("COPY (SELECT 1) FROM 's3://b/k'"));
    }

    @Test
    void rejectsInjectionInColumnList() {
        assertNull(CopyStatementParser.parse("COPY t (id, x) FROM STDIN) --) FROM 's3://b/k'"));
        assertNull(CopyStatementParser.parse("COPY t (id, ts::text) FROM 's3://b/k'"));
    }

    @Test
    void returnsNullForNonCopyAndForCopyWithoutS3() {
        assertNull(CopyStatementParser.parse("SELECT 1"));
        assertNull(CopyStatementParser.parse("CREATE TABLE t (id int) DISTKEY (id)"));
        assertNull(CopyStatementParser.parse("COPY t FROM STDIN"));
        assertNull(CopyStatementParser.parse("COPY t TO 's3://b/k'"));
        assertNull(CopyStatementParser.parse(null));
        assertNull(CopyStatementParser.parse("   "));
    }

    @Test
    void quotedIdentifiersSurvive() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY \"My Schema\".\"Tab\" (\"col one\") FROM 's3://b/k'");
        assertEquals("\"My Schema\".\"Tab\"", c.targetTable());
        assertEquals(List.of("\"col one\""), c.columns());
    }

    @Test
    void explicitDelimiterOverridesCsvDefault() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' CSV DELIMITER '\t'");
        assertEquals("\t", c.delimiter());
        assertTrue(c.csv());
    }

    @Test
    void returnsNullForUnsupportedClauses() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' FORMAT AS AVRO 'auto'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' FIXEDWIDTH 'a:1,b:2'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' GZIP ESCAPE"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' EXPLICIT_IDS"));
    }


    @Test
    void returnsNullWhenAStatementFollowsTheCopy() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k'; DROP TABLE staging"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' GZIP; SELECT 1"));
    }

    @Test
    void toleratesALoneTrailingSemicolon() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' GZIP;");
        assertTrue(c.gzip());
    }

    @Test
    void aQuotedKeywordInAnOptionValueDoesNotChangeParsing() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' NULL AS 'csv' DELIMITER ';'");
        assertFalse(c.csv());
        assertEquals(";", c.delimiter());
        assertEquals("csv", c.nullAs());
    }

    @Test
    void rejectsTyposInOptionKeywords() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DELIMETER ','"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' GZIPP"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' HEADERR"));
    }

    @Test
    void rejectsLeftoverOrUnknownTokens() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' GZIP EXTRA_TOKEN"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' SOME_UNKNOWN_OPTION"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' CSV FOO"));
    }

    @Test
    void rejectsDuplicateOrConflictingOptions() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' GZIP GZIP"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' CSV FORMAT CSV"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DELIMITER ',' DELIMITER '\t'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' HEADER IGNOREHEADER 2"));
    }

    @Test
    void parsesEscapedSingleQuoteInDelimiter() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' DELIMITER ''''");
        assertEquals("'", c.delimiter());
    }

    private static CopyStatementParser.S3Unload unload(String sql) {
        return (CopyStatementParser.S3Unload) CopyStatementParser.parse(sql);
    }

    @Test
    void parsesMinimalUnload() {
        CopyStatementParser.S3Unload u = unload(
                "UNLOAD ('select id, name from sales') TO 's3://warehouse/out/'");
        assertEquals("select id, name from sales", u.selectQuery());
        assertEquals("warehouse", u.bucket());
        assertEquals("out/", u.prefix());
        assertEquals("|", u.delimiter());
        assertFalse(u.csv());
        assertFalse(u.gzip());
        assertFalse(u.header());
        assertFalse(u.manifest());
        assertFalse(u.allowOverwrite());
        assertTrue(u.parallel());
        assertEquals(0L, u.maxFileSizeBytes());
        assertNull(u.nullAs());
    }

    @Test
    void parsesUnloadOptions() {
        CopyStatementParser.S3Unload u = unload(
                "UNLOAD ('select * from t') TO 's3://b/p/' "
                        + "FORMAT AS CSV DELIMITER ',' HEADER GZIP ADDQUOTES MANIFEST "
                        + "ALLOWOVERWRITE PARALLEL OFF NULL AS 'nil' MAXFILESIZE 5 MB");
        assertTrue(u.csv());
        assertEquals(",", u.delimiter());
        assertTrue(u.header());
        assertTrue(u.gzip());
        assertTrue(u.addQuotes());
        assertTrue(u.manifest());
        assertTrue(u.allowOverwrite());
        assertFalse(u.parallel());
        assertEquals("nil", u.nullAs());
        assertEquals(5L * 1024 * 1024, u.maxFileSizeBytes());
    }

    @Test
    void unloadDefaultsCsvDelimiterToComma() {
        assertEquals(",", unload("UNLOAD ('select 1') TO 's3://b/p/' CSV").delimiter());
    }

    @Test
    void unloadParsesMaxFileSizeUnits() {
        assertEquals(10L * 1024 * 1024, unload("UNLOAD ('select 1') TO 's3://b/p/' MAXFILESIZE 10 MB").maxFileSizeBytes());
        assertEquals(1024L * 1024 * 1024 / 8, unload("UNLOAD ('select 1') TO 's3://b/p/' MAXFILESIZE 0.125 GB").maxFileSizeBytes());
        assertEquals(4096L, unload("UNLOAD ('select 1') TO 's3://b/p/' MAXFILESIZE 4096").maxFileSizeBytes());
    }

    @Test
    void unloadRejectsMaxFileSizeAboveTheBufferingCeiling() {
        // The simulator buffers a file at a time, so a per-file size it cannot hold fails open.
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' MAXFILESIZE 2 GB"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' MAXFILESIZE 500 MB"));
    }

    @Test
    void unloadUnescapesDoubledSingleQuotesInSelect() {
        assertEquals("select 'x' from t",
                unload("UNLOAD ('select ''x'' from t') TO 's3://b/p/'").selectQuery());
    }

    @Test
    void unloadAcceptsWithCteSelect() {
        assertNotNull(unload("UNLOAD ('with c as (select 1) select * from c') TO 's3://b/p/'"));
    }

    @Test
    void unloadRejectsSubqueryBreakoutAttempts() {
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1) TO PROGRAM ''id'' --') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1; drop table t') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select $$x$$') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1)') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('delete from t') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1 /* c */') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select E''breakout''') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select U&''breakout''') TO 's3://b/p/'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select \\1') TO 's3://b/p/'"));
    }

    @Test
    void unloadAcceptsParquetFormatsAndRejectsTextOptions() {
        for (String format : List.of("PARQUET", "FORMAT PARQUET", "FORMAT AS PARQUET", "format as parquet")) {
            CopyStatementParser.S3Unload spec = unload("UNLOAD ('select 1') TO 's3://b/p/' "
                    + format + " MANIFEST ALLOWOVERWRITE PARALLEL OFF EXTENSION 'pq'");
            assertNotNull(spec);
            assertTrue(spec.parquet());
            assertTrue(spec.manifest());
            assertFalse(spec.parallel());
            assertEquals("pq", spec.extension());
        }
        for (String option : List.of("CSV", "FORMAT CSV", "GZIP", "HEADER", "ADDQUOTES", "ESCAPE",
                "DELIMITER ','", "NULL AS 'nil'", "PARQUET")) {
            assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' PARQUET " + option), option);
        }
        assertFalse(unload("UNLOAD ('select 1') TO 's3://b/p/' EXTENSION 'parquet'").parquet());
    }

    @Test
    void unloadRejectsUnsupportedOptions() {
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' ENCRYPTED"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' MASTER_SYMMETRIC_KEY 'k'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' KMS_KEY_ID 'k'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' ZSTD"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' PARTITION BY (dt)"));
    }

    @Test
    void unloadRejectsDuplicateOptionsAndUnknownTokens() {
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' GZIP GZIP"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' FOO"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/'; SELECT 1"));
    }

    @Test
    void unloadQuotedKeywordInValueDoesNotFlipParsing() {
        CopyStatementParser.S3Unload u = unload("UNLOAD ('select 1') TO 's3://b/p/' NULL AS 'csv'");
        assertFalse(u.csv());
        assertEquals("csv", u.nullAs());
    }

    @Test
    void copyAcceptsAndIgnoresRegion() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' REGION 'eu-west-1'");
        assertNotNull(c);
        assertNull(c.iamRoleArn());
    }

    @Test
    void copyMapsCredentialsIamRoleToIamRoleArn() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' CREDENTIALS 'aws_iam_role=arn:aws:iam::000000000000:role/r'");
        assertEquals("arn:aws:iam::000000000000:role/r", c.iamRoleArn());
    }

    @Test
    void copyAcceptsKeyCredentialsWithoutRole() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY 'test' SESSION_TOKEN 'test'");
        assertNotNull(c);
        assertNull(c.iamRoleArn());
    }

    @Test
    void copyAcceptsKeyCredentialsInsideCredentialsString() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' CREDENTIALS 'aws_access_key_id=test;aws_secret_access_key=test'");
        assertNotNull(c);
        assertNull(c.iamRoleArn());
    }

    @Test
    void copyKeepsTheKeysAndTokenOfACredentialsString() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' CREDENTIALS "
                + "'aws_access_key_id=ASIAEXAMPLE;aws_secret_access_key=s3cr3t/+x;token=tok/+en=='");

        assertEquals("ASIAEXAMPLE", c.accessKeys().accessKeyId());
        assertEquals("s3cr3t/+x", c.accessKeys().secretAccessKey());
        assertEquals("tok/+en==", c.accessKeys().sessionToken());
    }

    @Test
    void copyKeepsTheKeysOfSeparateClauses() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' ACCESS_KEY_ID 'AKIAEXAMPLE' SECRET_ACCESS_KEY 'secret'");

        assertEquals("AKIAEXAMPLE", c.accessKeys().accessKeyId());
        assertEquals("secret", c.accessKeys().secretAccessKey());
        assertNull(c.accessKeys().sessionToken());
    }

    @Test
    void copyWithoutKeysHasNoAccessKeys() {
        assertNull(copyFrom("COPY t FROM 's3://b/k' IAM_ROLE 'arn:aws:iam::000000000000:role/r'").accessKeys());
    }

    @Test
    void accessKeysStringFormHidesTheSecretAndToken() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' CREDENTIALS "
                + "'aws_access_key_id=ASIAEXAMPLE;aws_secret_access_key=s3cr3t;token=tok'");

        String text = c.toString();
        assertTrue(text.contains("ASIAEXAMPLE"));
        assertFalse(text.contains("s3cr3t"));
        assertFalse(text.contains("tok'") || text.contains("token=tok"));
    }

    @Test
    void copyRejectsConflictingOrIncompleteAuthorization() {
        assertNull(CopyStatementParser.parse(
                "COPY t FROM 's3://b/k' IAM_ROLE 'arn:aws:iam::000000000000:role/r' "
                        + "CREDENTIALS 'aws_iam_role=arn:aws:iam::000000000000:role/r2'"));
        assertNull(CopyStatementParser.parse(
                "COPY t FROM 's3://b/k' IAM_ROLE 'arn:aws:iam::000000000000:role/r' "
                        + "ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY 'test'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCESS_KEY_ID 'test'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCESS_KEY_ID '' SECRET_ACCESS_KEY ''"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY ' '"));
        assertNull(CopyStatementParser.parse(
                "COPY t FROM 's3://b/k' ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY 'test' SESSION_TOKEN ''"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' IAM_ROLE ''"));
        assertNull(CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' ACCESS_KEY_ID '' SECRET_ACCESS_KEY ''"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' SESSION_TOKEN 'test'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' REGION 'a' REGION 'b'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' CREDENTIALS 'aws_access_key_id=test'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' CREDENTIALS 'something_else=1'"));
    }

    @Test
    void copyStillRejectsEncryptionClauses() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ENCRYPTED"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MASTER_SYMMETRIC_KEY 'k'"));
    }

    @Test
    void unloadAcceptsRegionAndCredentials() {
        CopyStatementParser.S3Unload u = unload(
                "UNLOAD ('select 1') TO 's3://b/out/' REGION 'us-east-1' "
                        + "CREDENTIALS 'aws_iam_role=arn:aws:iam::000000000000:role/r'");
        assertEquals("arn:aws:iam::000000000000:role/r", u.iamRoleArn());
        assertNotNull(unload("UNLOAD ('select 1') TO 's3://b/out/' ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY 'test'"));
    }

    @Test
    void unloadParsesExtensionVerbatim() {
        CopyStatementParser.S3Unload u = unload(
                "UNLOAD ('select 1') TO 's3://b/out/' EXTENSION '.csv'");
        assertEquals(".csv", u.extension());
        assertNull(unload("UNLOAD ('select 1') TO 's3://b/out/'").extension());
    }

    @Test
    void unloadRejectsUnsafeOrRepeatedExtension() {
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' EXTENSION ''"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' EXTENSION 'a/b'"));
        assertNull(CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' EXTENSION '.a' EXTENSION '.b'"));
    }

    @Test
    void copyParsesFieldContentOptions() {
        CopyStatementParser.S3CopyFrom c = copyFrom(
                "COPY t FROM 's3://b/k' EMPTYASNULL BLANKSASNULL REMOVEQUOTES ACCEPTINVCHARS AS '#'");
        assertTrue(c.transforms().emptyAsNull());
        assertTrue(c.transforms().blanksAsNull());
        assertTrue(c.transforms().removeQuotes());
        assertEquals('#', c.transforms().invalidCharReplacement());
    }

    @Test
    void copyParsesTruncateColumns() {
        assertTrue(copyFrom("COPY t FROM 's3://b/k' TRUNCATECOLUMNS").transforms().truncateColumns());
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' TRUNCATECOLUMNS TRUNCATECOLUMNS"));
        assertNull(CopyStatementParser.parse(
                "COPY t FROM 's3://b/k' FORMAT AS JSON 'auto' TRUNCATECOLUMNS"));
    }

    @Test
    void copyParsesDateAndTimeFormats() {
        CopyStatementParser.CopyTransforms transforms = copyFrom(
                "COPY t FROM 's3://b/k' DATEFORMAT AS 'MM/DD/YYYY' TIMEFORMAT 'epochsecs'").transforms();

        assertEquals("MM/DD/YYYY", transforms.dateFormat().spec());
        assertEquals("epochsecs", transforms.timeFormat().spec());
        assertTrue(transforms.temporal());
        assertFalse(transforms.acceptAnyDate());
    }

    @Test
    void autoDateFormatsAreAcceptedButConvertNothing() {
        CopyStatementParser.CopyTransforms transforms =
                copyFrom("COPY t FROM 's3://b/k' DATEFORMAT 'auto' TIMEFORMAT 'auto'").transforms();

        assertFalse(transforms.temporal());
        assertFalse(transforms.fieldLevel());
    }

    @Test
    void acceptAnyDateFallsBackToTheIsoForm() {
        CopyStatementParser.CopyTransforms transforms =
                copyFrom("COPY t FROM 's3://b/k' ACCEPTANYDATE").transforms();

        assertTrue(transforms.acceptAnyDate());
        assertEquals("YYYY-MM-DD[ HH:MI:SS]", transforms.dateFormat().spec());
        assertEquals("YYYY-MM-DD[ HH:MI:SS]", transforms.timeFormat().spec());
    }

    @Test
    void copyParsesMaxError() {
        CopyStatementParser.CopyTransforms tolerant =
                copyFrom("COPY t FROM 's3://b/k' MAXERROR AS 10").transforms();

        assertEquals(10, tolerant.maxError());
        assertTrue(tolerant.toleratesErrors());
        assertFalse(tolerant.fieldLevel());
        assertEquals(100_000, copyFrom("COPY t FROM 's3://b/k' MAXERROR 100000").transforms().maxError());
        assertTrue(copyFrom("COPY t FROM 's3://b/k' FORMAT AS JSON 'auto' MAXERROR 5").transforms()
                .toleratesErrors());
    }

    @Test
    void aMaxErrorOfZeroOrOneFailsAtTheFirstErrorAsWithoutTheOption() {
        for (String count : new String[] {"0", "1"}) {
            CopyStatementParser.CopyTransforms transforms =
                    copyFrom("COPY t FROM 's3://b/k' MAXERROR " + count).transforms();

            assertFalse(transforms.toleratesErrors(), count);
        }
        assertEquals(0, copyFrom("COPY t FROM 's3://b/k'").transforms().maxError());
    }

    @Test
    void copyRejectsAMaxErrorOutOfRangeOrRepeated() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR 100001"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR 5 MAXERROR 6"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR -1"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR AS"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR abc"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' MAXERROR 1234567890"));
    }

    @Test
    void maxErrorReadsLeadingZerosAndFollowsAnyClauseOrder() {
        assertEquals(7, copyFrom("COPY t FROM 's3://b/k' MAXERROR 007").transforms().maxError());

        CopyStatementParser.S3CopyFrom before = copyFrom("COPY t FROM 's3://b/k' MAXERROR 5 GZIP IGNOREHEADER 1");
        CopyStatementParser.S3CopyFrom after = copyFrom("COPY t FROM 's3://b/k' GZIP IGNOREHEADER 1 MAXERROR 5");

        assertEquals(5, before.transforms().maxError());
        assertEquals(5, after.transforms().maxError());
        assertTrue(before.gzip() && after.gzip());
        assertEquals(1, after.headerLines());
    }

    @Test
    void copyParsesFillRecord() {
        CopyStatementParser.CopyTransforms transforms =
                copyFrom("COPY t FROM 's3://b/k' CSV FILLRECORD EMPTYASNULL").transforms();

        assertTrue(transforms.fillRecord());
        assertTrue(transforms.fieldLevel());
        assertTrue(transforms.needsColumnTypes());
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' FILLRECORD FILLRECORD"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' FORMAT AS JSON 'auto' FILLRECORD"));
        assertFalse(copyFrom("COPY t FROM 's3://b/k'").transforms().fillRecord());
    }

    @Test
    void copyRejectsInvalidDateFormatOptions() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DATEFORMAT 'nonsense'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' TIMEFORMAT 'YYYY-MM-DD HH:MI:SS TZ'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DATEFORMAT 'epochsecs'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DATEFORMAT 'MM/DD/YYYY' DATEFORMAT 'auto'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCEPTANYDATE ACCEPTANYDATE"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DATEFORMAT 'MM/DD/YYYY'  FORMAT AS JSON 'auto'"));
    }

    @Test
    void acceptInvCharsDefaultsToQuestionMark() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' ACCEPTINVCHARS");
        assertEquals('?', c.transforms().invalidCharReplacement());
        assertEquals(CopyStatementParser.CopyTransforms.NONE, copyFrom("COPY t FROM 's3://b/k'").transforms());
    }

    @Test
    void acceptInvCharsReplacementCannotBeFramingSyntax() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCEPTINVCHARS AS '|'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCEPTINVCHARS AS '\\'"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' CSV ACCEPTINVCHARS AS '\"'"));
        assertNotNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' ACCEPTINVCHARS AS '#'"));
    }

    @Test
    void copyRejectsInvalidTransformCombinations() {
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' CSV REMOVEQUOTES"));
        assertNull(CopyStatementParser.parse(
                "COPY t FROM 's3://b/k' FORMAT AS JSON 'auto' EMPTYASNULL"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' DELIMITER 'é' EMPTYASNULL"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' EMPTYASNULL EMPTYASNULL"));
    }

    @Test
    void unloadParsesEscapeOnlyWhenFramingStaysText() {
        assertTrue(unload("UNLOAD ('select 1') TO 's3://b/out/' ESCAPE").escape());
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' CSV ESCAPE"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' ADDQUOTES ESCAPE"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' HEADER ESCAPE"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' ESCAPE ESCAPE"));
    }

    @Test
    void unloadParsesCleanPathAndFailsOpenWhenItCouldBeUnsafe() {
        assertTrue(unload("UNLOAD ('select 1') TO 's3://b/out/' CLEANPATH").cleanPath());
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' CLEANPATH ALLOWOVERWRITE"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/' CLEANPATH"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' CLEANPATH CLEANPATH"));
    }

    @Test
    void unloadParsesServerSideEncryptionOptions() {
        CopyStatementParser.S3Unload kms = unload(
                "UNLOAD ('select 1') TO 's3://b/out/' ENCRYPTED KMS_KEY_ID 'key-1'");
        assertTrue(kms.encrypted());
        assertEquals("key-1", kms.sseKmsKeyId());

        CopyStatementParser.S3Unload reversed = unload(
                "UNLOAD ('select 1') TO 's3://b/out/' KMS_KEY_ID 'key-2' ENCRYPTED");
        assertEquals("key-2", reversed.sseKmsKeyId());

        CopyStatementParser.S3Unload auto = unload("UNLOAD ('select 1') TO 's3://b/out/' ENCRYPTED AUTO");
        assertTrue(auto.encrypted());
        assertNull(auto.sseKmsKeyId());
        assertFalse(unload("UNLOAD ('select 1') TO 's3://b/out/'").encrypted());
    }

    @Test
    void unloadEncryptionFailsOpenWhenItWouldNeedClientSideKeys() {
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' ENCRYPTED"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' KMS_KEY_ID 'k'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' ENCRYPTED KMS_KEY_ID '  '"));
        assertNull(CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' ENCRYPTED AUTO KMS_KEY_ID 'k'"));
        assertNull(CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' ENCRYPTED MASTER_SYMMETRIC_KEY 'k'"));
    }

    @Test
    void unloadRejectsConflictingAuthorization() {
        assertNull(CopyStatementParser.parse(
                "UNLOAD ('select 1') TO 's3://b/out/' IAM_ROLE 'arn:aws:iam::000000000000:role/r' "
                        + "ACCESS_KEY_ID 'test' SECRET_ACCESS_KEY 'test'"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/out/' REGION 'a' REGION 'b'"));
    }

    @Test
    void parseCopy_jsonAuto_explicitColumns() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY users (id, name) FROM 's3://mybucket/users.json' "
                + "IAM_ROLE 'arn:aws:iam::123456789012:role/RedshiftRole' "
                + "FORMAT AS JSON 'auto'");
        assertEquals("users", c.targetTable());
        assertEquals(List.of("id", "name"), c.columns());
        assertEquals("mybucket", c.bucket());
        assertEquals("users.json", c.keyOrPrefix());
        assertTrue(c.jsonAuto());
        assertFalse(c.manifest());
    }

    @Test
    void parseCopy_jsonAuto_variations() {
        CopyStatementParser.S3CopyFrom c1 = copyFrom("COPY tbl FROM 's3://b/data.json' JSON 'auto'");
        assertTrue(c1.jsonAuto());
        assertFalse(c1.jsonAutoIgnoreCase());

        CopyStatementParser.S3CopyFrom c2 = copyFrom("COPY tbl FROM 's3://b/data.json' JSON AS 'auto'");
        assertTrue(c2.jsonAuto());
        assertFalse(c2.jsonAutoIgnoreCase());

        CopyStatementParser.S3CopyFrom c3 = copyFrom("COPY tbl FROM 's3://b/data.json' FORMAT JSON 'auto'");
        assertTrue(c3.jsonAuto());
        assertFalse(c3.jsonAutoIgnoreCase());

        CopyStatementParser.S3CopyFrom c4 = copyFrom("COPY tbl FROM 's3://b/data.json' JSON 'auto ignorecase'");
        assertTrue(c4.jsonAuto());
        assertTrue(c4.jsonAutoIgnoreCase());

        CopyStatementParser.S3CopyFrom c5 = copyFrom("COPY tbl FROM 's3://b/data.json' FORMAT AS JSON 'auto ignorecase'");
        assertTrue(c5.jsonAuto());
        assertTrue(c5.jsonAutoIgnoreCase());
    }

    @Test
    void parseCopy_rejectsNullAsWithJson() {
        String copy = "COPY t (id, name) FROM 's3://b/data.json' ";
        assertNull(CopyStatementParser.parse(copy + "FORMAT AS JSON 'auto' NULL AS 'N/A'"));
        assertNull(CopyStatementParser.parse(copy + "NULL AS '' FORMAT AS JSON 'auto ignorecase'"));
        assertEquals("N/A", copyFrom(copy + "CSV NULL AS 'N/A'").nullAs());
    }

    @Test
    void parseCopy_manifest_gzip() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY sales FROM 's3://mybucket/manifest.json' "
                + "IAM_ROLE 'arn:aws:iam::123456789012:role/RedshiftRole' "
                + "MANIFEST GZIP CSV");
        assertTrue(c.manifest());
        assertTrue(c.gzip());
        assertTrue(c.csv());
        assertFalse(c.jsonAuto());
    }

    @Test
    void parseCopy_jsonAutoAndManifest() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY tbl FROM 's3://b/manifest' "
                + "MANIFEST FORMAT AS JSON 'auto'");
        assertTrue(c.manifest());
        assertTrue(c.jsonAuto());
    }

    @Test
    void parseCopy_jsonPathsFile() {
        for (String format : List.of("JSON", "JSON AS", "FORMAT JSON", "FORMAT AS JSON", "format as json")) {
            CopyStatementParser.S3CopyFrom c = copyFrom("COPY tbl FROM 's3://b/k' IAM_ROLE 'arn:aws:iam::000000000000:role/r' "
                    + format + " 's3://other/dir/paths.json' GZIP;");
            assertTrue(c.jsonAuto(), format);
            assertEquals(new S3Uri("other", "dir/paths.json"), c.jsonPaths(), format);
            assertTrue(c.gzip(), format);
            assertEquals(c.jsonPaths(), CopyJobRunner.forObject(c, "k/1").jsonPaths(), format);
        }
        assertNull(copyFrom("COPY tbl FROM 's3://b/k' JSON 'auto'").jsonPaths());
        CopyStatementParser.S3CopyFrom spaced = copyFrom("COPY tbl FROM 's3://b/k' JSON 's3://other/column paths.json' GZIP");
        assertEquals(new S3Uri("other", "column paths.json"), spaced.jsonPaths());
        assertTrue(spaced.gzip());
        CopyStatementParser.S3CopyFrom quoted = copyFrom("COPY tbl FROM 's3://b/k' JSON 's3://other/ana''s \"new\" paths.json' GZIP");
        assertEquals(new S3Uri("other", "ana's \"new\" paths.json"), quoted.jsonPaths());
        assertTrue(quoted.gzip());
    }

    @Test
    void parseCopy_rejectsJsonPathsWithoutAKeyOrNextToAnotherFormat() {
        for (String options : List.of("JSON 's3://b'", "JSON 's3://b/'", "JSON 's3:///p'", "JSON 's3://b/p\"",
                "JSON \"s3://b/p'", "JSON 'paths.json'", "JSON",
                "JSON 's3://b/p' CSV", "JSON 'auto' JSON 's3://b/p'", "PARQUET JSON 's3://b/p'",
                "JSON 's3://b/p' NULL AS 'x'", "JSON 's3://b/p' REMOVEQUOTES")) {
            assertNull(CopyStatementParser.parse("COPY tbl FROM 's3://b/k' " + options), options);
        }
    }

    @Test
    void parseCopy_rejectsAvro() {
        assertNull(CopyStatementParser.parse("COPY tbl FROM 's3://b/k' AVRO 'auto'"));
    }

    @Test
    void parseCopy_acceptsParquetFormatsWithManifestAndRejectsTextOptions() {
        for (String format : List.of("PARQUET", "FORMAT PARQUET", "FORMAT AS PARQUET", "format as parquet")) {
            CopyStatementParser.S3CopyFrom spec = copyFrom(
                    "COPY tbl FROM 's3://b/prefix/' " + format + " MANIFEST COMPUPDATE OFF STATUPDATE OFF");
            assertTrue(spec.parquet(), format);
            assertTrue(spec.manifest(), format);
        }
        for (String option : List.of("CSV", "GZIP", "JSON 'auto'", "HEADER", "IGNOREHEADER 1",
                "DELIMITER ','", "NULL AS 'nil'", "BLANKSASNULL", "EMPTYASNULL", "TRUNCATECOLUMNS",
                "MAXERROR 5", "REGION 'us-east-1'", "PARQUET")) {
            assertNull(CopyStatementParser.parse("COPY tbl FROM 's3://b/k' FORMAT AS PARQUET " + option), option);
        }
    }

    @Test
    void parseUnload_acceptsTheSparkRedshiftConnectorStatement() {
        CopyStatementParser.S3Unload unload = unload(
                "UNLOAD ('SELECT * FROM (SELECT * FROM \"public\".\"orders_in\" AS \"RCQ_ALIAS\")') "
                        + "TO 's3://bucket/tmp/run/0b1c/' WITH CREDENTIALS "
                        + "'aws_access_key_id=ASIAEXAMPLE;aws_secret_access_key=s3cr3t+/x;token=tok/+en' "
                        + "FORMAT AS PARQUET  MANIFEST");

        assertEquals("SELECT * FROM (SELECT * FROM \"public\".\"orders_in\" AS \"RCQ_ALIAS\") AS \"floci_derived_1\"",
                unload.selectQuery());
        assertEquals("bucket", unload.bucket());
        assertEquals("tmp/run/0b1c/", unload.prefix());
        assertTrue(unload.parquet());
        assertTrue(unload.manifest());
        assertEquals("ASIAEXAMPLE", unload.accessKeys().accessKeyId());
        assertEquals("tok/+en", unload.accessKeys().sessionToken());
    }

    @Test
    void parseCopy_acceptsTheSparkRedshiftConnectorStatement() {
        CopyStatementParser.S3CopyFrom copy = copyFrom(
                "COPY \"public\".\"orders_out\" (\"id\",\"amount\",\"doubled\") "
                        + "FROM 's3://bucket/tmp/run/1a2b/manifest.json' "
                        + "CREDENTIALS 'aws_access_key_id=ASIAEXAMPLE;aws_secret_access_key=s3cr3t;token=tok' "
                        + "FORMAT AS CSV NULL AS '@NULL@' manifest ");

        assertTrue(copy.csv());
        assertTrue(copy.manifest());
        assertEquals("@NULL@", copy.nullAs());
        assertEquals(3, copy.columns().size());
        assertEquals("ASIAEXAMPLE", copy.accessKeys().accessKeyId());
    }

    @Test
    void withCredentialsIsTheOptionalLeadingFormOfCredentials() {
        CopyStatementParser.S3CopyFrom copy = copyFrom("COPY t FROM 's3://b/k' WITH CREDENTIALS "
                + "'aws_access_key_id=AKIAEXAMPLE;aws_secret_access_key=secret' CSV");
        assertEquals("AKIAEXAMPLE", copy.accessKeys().accessKeyId());
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' WITH CSV"));
        assertNull(CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' WITH"));
    }

    @Test
    void parseUnload_capturesAccessKeyCredentials() {
        CopyStatementParser.S3Unload inline = unload(
                "UNLOAD ('select 1') TO 's3://b/p/' CREDENTIALS "
                        + "'aws_access_key_id=AKIAEXAMPLE;aws_secret_access_key=secret;token=tok' FORMAT PARQUET");
        assertNotNull(inline.accessKeys());
        assertEquals("AKIAEXAMPLE", inline.accessKeys().accessKeyId());
        assertEquals("secret", inline.accessKeys().secretAccessKey());
        assertEquals("tok", inline.accessKeys().sessionToken());
        assertTrue(inline.parquet());

        CopyStatementParser.S3Unload separate = unload(
                "UNLOAD ('select 1') TO 's3://b/p/' ACCESS_KEY_ID 'AKIA2' SECRET_ACCESS_KEY 'sec2' "
                        + "SESSION_TOKEN 'tok2'");
        assertNotNull(separate.accessKeys());
        assertEquals("AKIA2", separate.accessKeys().accessKeyId());
        assertEquals("sec2", separate.accessKeys().secretAccessKey());
        assertEquals("tok2", separate.accessKeys().sessionToken());
    }

    @Test
    void parsesCompupdateAndStatupdateOptions() {
        for (String comp : List.of("COMPUPDATE", "COMPUPDATE PRESET", "COMPUPDATE ON", "COMPUPDATE OFF", "COMPUPDATE TRUE", "COMPUPDATE FALSE")) {
            CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' " + comp);
            assertNotNull(c);
            assertEquals("t", c.targetTable());
        }
        for (String stat : List.of("STATUPDATE", "STATUPDATE ON", "STATUPDATE OFF", "STATUPDATE TRUE", "STATUPDATE FALSE")) {
            CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' " + stat);
            assertNotNull(c);
            assertEquals("t", c.targetTable());
        }
        CopyStatementParser.S3CopyFrom both = copyFrom(
                "COPY t FROM 's3://b/k' COMPUPDATE ON STATUPDATE OFF");
        assertNotNull(both);
        assertEquals("t", both.targetTable());

        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' COMPUPDATE ON COMPUPDATE OFF"));
        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' STATUPDATE ON STATUPDATE OFF"));
    }

    @Test
    void parsesTrimblanksOption() {
        CopyStatementParser.S3CopyFrom c = copyFrom("COPY t FROM 's3://b/k' TRIMBLANKS");
        assertNotNull(c);
        assertTrue(c.transforms().trimBlanks());
        assertTrue(c.transforms().fieldLevel());
        assertTrue(c.transforms().needsColumnTypes());

        CopyStatementParser.S3CopyFrom without = copyFrom("COPY t FROM 's3://b/k'");
        assertNotNull(without);
        assertFalse(without.transforms().trimBlanks());

        assertNull(CopyStatementParser.parse("COPY t FROM 's3://b/k' TRIMBLANKS TRIMBLANKS"));
    }

    @Test
    void parsesChainedIamRolesInIamRoleAndCredentialsForCopyAndUnload() {
        String chain = "arn:aws:iam::000000000000:role/First,arn:aws:iam::000000000972:role/Second";

        CopyStatementParser.S3CopyFrom copyIamRole = copyFrom(
                "COPY t FROM 's3://b/k' IAM_ROLE '" + chain + "'");
        assertEquals(chain, copyIamRole.iamRoleArn());

        CopyStatementParser.S3CopyFrom copyCredentials = copyFrom(
                "COPY t FROM 's3://b/k' CREDENTIALS 'aws_iam_role=" + chain + "'");
        assertEquals(chain, copyCredentials.iamRoleArn());

        CopyStatementParser.S3CopyFrom copyTrimmedOuter = copyFrom(
                "COPY t FROM 's3://b/k' CREDENTIALS 'aws_iam_role= " + chain + " '");
        assertEquals(chain, copyTrimmedOuter.iamRoleArn());

        CopyStatementParser.S3Unload unloadIamRole = assertInstanceOf(CopyStatementParser.S3Unload.class,
                CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' IAM_ROLE '" + chain + "'"));
        assertEquals(chain, unloadIamRole.iamRoleArn());

        CopyStatementParser.S3Unload unloadCredentials = assertInstanceOf(CopyStatementParser.S3Unload.class,
                CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' CREDENTIALS 'aws_iam_role="
                        + chain + "'"));
        assertEquals(chain, unloadCredentials.iamRoleArn());
    }

    @Test
    void preservesInternalWhitespaceInCredentialsRoleChainSoRoleChainParseRejectsIt() {
        String spacedChain = "arn:aws:iam::000000000000:role/First, arn:aws:iam::000000000972:role/Second";

        CopyStatementParser.S3CopyFrom copy = copyFrom(
                "COPY t FROM 's3://b/k' CREDENTIALS 'aws_iam_role=" + spacedChain + "'");
        assertEquals(spacedChain, copy.iamRoleArn());
        S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(copy.iamRoleArn()));
        assertEquals("42501", error.sqlState());

        CopyStatementParser.S3Unload unload = assertInstanceOf(CopyStatementParser.S3Unload.class,
                CopyStatementParser.parse("UNLOAD ('select 1') TO 's3://b/p/' CREDENTIALS 'aws_iam_role="
                        + spacedChain + "'"));
        assertEquals(spacedChain, unload.iamRoleArn());
        S3CopySimulator.S3TransferException unloadError = assertThrows(S3CopySimulator.S3TransferException.class,
                () -> RedshiftRoleAccess.RoleChain.parse(unload.iamRoleArn()));
        assertEquals("42501", unloadError.sqlState());
    }
}

