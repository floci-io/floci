package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.redshift.proxy.RedshiftRoleAccess;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpectrumS3ReaderTest {

    @Test
    void readsCsvRowsWithHeadersNullsAndTypes() {
        S3Service s3 = mock(S3Service.class);
        S3Object data = object("events/data.csv", ""
                + "id,name,active,amount,date\n"
                + "1,alice,true,12.50,2026-01-02\n"
                + "2,\\N,false,3.00,2026-01-03\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        when(s3.getObject("warehouse", "events/data.csv")).thenReturn(data);
        SpectrumExternalTable table = new SpectrumExternalTable("000000000000", "dev", "analytics", "events",
                List.of(
                        new SpectrumColumn("id", SpectrumColumn.Type.INTEGER),
                        new SpectrumColumn("name", SpectrumColumn.Type.VARCHAR),
                        new SpectrumColumn("active", SpectrumColumn.Type.BOOLEAN),
                        new SpectrumColumn("amount", SpectrumColumn.Type.DECIMAL),
                        new SpectrumColumn("date", SpectrumColumn.Type.DATE)),
                "s3://warehouse/events/", ',', '"', '\\', "\\N", 1);

        List<SpectrumRow> rows = new SpectrumS3Reader(s3, null).read(schema(), table).toList();

        assertEquals(List.of(
                new SpectrumRow(List.of("1", "alice", "true", "12.50", "2026-01-02")),
                new SpectrumRow(Arrays.asList("2", null, "false", "3.00", "2026-01-03"))), rows);
    }

    @Test
    void keepsEscapedQuotesInsideQuotedFieldsWithoutJoiningTheNextRecord() {
        S3Service s3 = mock(S3Service.class);
        S3Object data = object("events/data.csv", "\"a\\\"b\",c\nnext,row\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        when(s3.getObject("warehouse", "events/data.csv")).thenReturn(data);
        SpectrumExternalTable table = new SpectrumExternalTable("000000000000", "dev", "analytics", "events",
                List.of(new SpectrumColumn("first", SpectrumColumn.Type.VARCHAR),
                        new SpectrumColumn("second", SpectrumColumn.Type.VARCHAR)),
                "s3://warehouse/events/", ',', '"', '\\', "\\N", 0);

        List<SpectrumRow> rows = new SpectrumS3Reader(s3, null).read(schema(), table).toList();

        assertEquals(List.of(new SpectrumRow(List.of("a\"b", "c")),
                new SpectrumRow(List.of("next", "row"))), rows);
    }

    @Test
    void readsPrefixObjectsInSortedKeyOrder() {
        S3Service s3 = mock(S3Service.class);
        S3Object z = object("events/z.csv", "z\n");
        S3Object a = object("events/a.csv", "a\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(z, a), List.of(), false, null));
        when(s3.getObject("warehouse", "events/z.csv")).thenReturn(z);
        when(s3.getObject("warehouse", "events/a.csv")).thenReturn(a);
        SpectrumExternalTable table = table(SpectrumColumn.Type.VARCHAR);

        List<SpectrumRow> rows = new SpectrumS3Reader(s3, null).read(schema(), table).toList();

        assertEquals(List.of(new SpectrumRow(List.of("a")), new SpectrumRow(List.of("z"))), rows);
    }

    @Test
    void rejectsRowWidthAndTypeConversionErrors() {
        S3Service s3 = mock(S3Service.class);
        S3Object data = object("events/data.csv", "bad,extra\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        when(s3.getObject("warehouse", "events/data.csv")).thenReturn(data);
        SpectrumExternalTable table = new SpectrumExternalTable("000000000000", "dev", "analytics", "events",
                List.of(new SpectrumColumn("id", SpectrumColumn.Type.INTEGER)),
                "s3://warehouse/events/", ',', '"', '\\', "\\N", 0);

        assertThrows(SpectrumReadException.class, () -> new SpectrumS3Reader(s3, null).read(schema(), table).toList());
    }

    @Test
    void pagesThroughMoreThanOneThousandObjects() {
        S3Service s3 = mock(S3Service.class);
        S3Object first = object("events/000.csv", "1\n");
        S3Object second = object("events/001.csv", "2\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(first), List.of(), true, "page-2"));
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, "page-2", null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(second), List.of(), false, null));
        when(s3.getObject("warehouse", "events/000.csv")).thenReturn(first);
        when(s3.getObject("warehouse", "events/001.csv")).thenReturn(second);
        SpectrumExternalTable table = table(SpectrumColumn.Type.VARCHAR);

        List<SpectrumRow> rows = new SpectrumS3Reader(s3, null).read(schema(), table).toList();

        assertEquals(List.of(new SpectrumRow(List.of("1")), new SpectrumRow(List.of("2"))), rows);
    }

    @Test
    void mapsDeniedGetObjectToAuthorizationSqlState() {
        S3Service s3 = mock(S3Service.class);
        S3Object data = object("events/data.csv", "value\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        doThrow(new AwsException("AccessDenied", "Access Denied", 403))
                .when(s3).authorizeAnonymousGetObject("warehouse", "events/data.csv");
        SpectrumExternalTable table = table(SpectrumColumn.Type.VARCHAR);

        SpectrumReadException exception = assertThrows(SpectrumReadException.class,
                () -> new SpectrumS3Reader(s3, null).read(schema(), table).toList());

        assertEquals("42501", exception.sqlState());
    }

    @Test
    void deniesRoleGetObjectBeforeFetchingTheObject() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        S3Object data = object("events/data.csv", "value\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        IamService iam = iamWithRole();
        String role = "arn:aws:iam::000000000000:role/Reader";
        when(iam.resolvePrincipalContext(role)).thenReturn(CallerContext.of(List.of(policy(
                "s3:ListBucket", RedshiftRoleAccess.bucketArn(role, "warehouse")))));

        SpectrumReadException exception = assertThrows(SpectrumReadException.class,
                () -> new SpectrumS3Reader(s3, iam).read(session(role), schema(role), table(
                        SpectrumColumn.Type.VARCHAR)).toList());

        assertEquals("42501", exception.sqlState());
        verify(s3, never()).getObject("warehouse", "events/data.csv");
        verify(s3, never()).authorizeAnonymousGetObject("warehouse", "events/data.csv");
    }

    @Test
    void readsRowsWhenTheBoundRoleAllowsListingAndObjectReads() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        S3Object data = object("events/data.csv", "hello\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        when(s3.getObject("warehouse", "events/data.csv")).thenReturn(data);
        IamService iam = iamWithRole();
        String role = "arn:aws:iam::000000000000:role/Reader";
        when(iam.resolvePrincipalContext(role)).thenReturn(CallerContext.of(List.of(
                policy("s3:ListBucket", RedshiftRoleAccess.bucketArn(role, "warehouse")),
                policy("s3:GetObject", RedshiftRoleAccess.objectArn(role, "warehouse", "events/data.csv")))));

        List<SpectrumRow> rows = new SpectrumS3Reader(s3, iam)
                .read(session(role), schema(role), table(SpectrumColumn.Type.VARCHAR)).toList();

        assertEquals(List.of(new SpectrumRow(List.of("hello"))), rows);
        verify(s3, never()).authorizeAnonymousListBucket("warehouse");
        verify(s3, never()).authorizeAnonymousGetObject("warehouse", "events/data.csv");
    }

    @Test
    void deniesRoleListBucketBeforeListingObjects() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        IamService iam = iamWithRole();
        String role = "arn:aws:iam::000000000000:role/Reader";
        when(iam.resolvePrincipalContext(role)).thenReturn(CallerContext.of(List.of(policy(
                "s3:GetObject", RedshiftRoleAccess.objectArn(role, "warehouse", "events/data.csv")))));

        SpectrumReadException exception = assertThrows(SpectrumReadException.class,
                () -> new SpectrumS3Reader(s3, iam).read(session(role), schema(role), table(
                        SpectrumColumn.Type.VARCHAR)).toList());

        assertEquals("42501", exception.sqlState());
        verify(s3, never()).listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null);
    }

    private static SpectrumExternalSchema schema() {
        return new SpectrumExternalSchema("000000000000", "dev", "analytics", "s3://warehouse/root/", null);
    }

    private static SpectrumExternalSchema schema(String role) {
        return new SpectrumExternalSchema("000000000000", "dev", "analytics", "s3://warehouse/root/", role);
    }

    private static SpectrumSession session(String role) {
        return new SpectrumSession("000000000000", "cluster-1", "dev", List.of(role), false);
    }

    private static String policy(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\""
                + action + "\",\"Resource\":\"" + resource + "\"}]}";
    }

    private static SpectrumExternalTable table(SpectrumColumn.Type type) {
        return new SpectrumExternalTable("000000000000", "dev", "analytics", "events",
                List.of(new SpectrumColumn("value", type)), "s3://warehouse/events/", ',', '"', '\\', "\\N", 0);
    }

    private static S3Object object(String key, String content) {
        return new S3Object("warehouse", key, content.getBytes(StandardCharsets.UTF_8), "text/csv");
    }

    @Test
    void deniesReadsThatOnlyTheBucketPolicyForbids() {
        S3Service s3 = mock(S3Service.class);
        when(s3.checksAccess()).thenReturn(true);
        S3Object data = object("events/data.csv", "value\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        IamService iam = iamWithRole();
        String role = "arn:aws:iam::000000000000:role/Reader";
        when(iam.resolvePrincipalContext(role)).thenReturn(CallerContext.of(List.of(
                policy("s3:ListBucket", RedshiftRoleAccess.bucketArn(role, "warehouse")),
                policy("s3:GetObject", RedshiftRoleAccess.objectArn(role, "warehouse", "events/data.csv")))));
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .authorizeSignedGetObject(anyString(), anyString(), eq("warehouse"), eq("events/data.csv"));

        SpectrumReadException exception = assertThrows(SpectrumReadException.class,
                () -> new SpectrumS3Reader(s3, iam).read(session(role), schema(role), table(
                        SpectrumColumn.Type.VARCHAR)).toList());

        assertEquals("42501", exception.sqlState());
        verify(s3, never()).getObject("warehouse", "events/data.csv");
    }

    @Test
    void closingTheStreamReleasesTheRoleSession() {
        S3Service s3 = mock(S3Service.class);
        S3Object data = object("events/data.csv", "hello\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        when(s3.getObject("warehouse", "events/data.csv")).thenReturn(data);
        IamService iam = iamWithRole();
        String role = "arn:aws:iam::000000000000:role/Reader";

        try (Stream<SpectrumRow> rows = new SpectrumS3Reader(s3, iam)
                .read(session(role), schema(role), table(SpectrumColumn.Type.VARCHAR))) {
            assertEquals(1, rows.count());
        }

        verify(s3).authorizeSignedListBucket(anyString(), anyString(), eq("warehouse"), any());
        verify(s3).authorizeSignedGetObject(anyString(), anyString(), eq("warehouse"), eq("events/data.csv"));
        verify(iam).unregisterSession(eq("000000000000"), anyString());
    }

    @Test
    void releasesTheRoleSessionWhenListingIsDenied() {
        S3Service s3 = mock(S3Service.class);
        IamService iam = iamWithRole();
        String role = "arn:aws:iam::000000000000:role/Reader";
        doThrow(new AwsException("AccessDenied", "Access Denied", 403)).when(s3)
                .authorizeSignedListBucket(anyString(), anyString(), eq("warehouse"), any());

        assertThrows(SpectrumReadException.class, () -> new SpectrumS3Reader(s3, iam)
                .read(session(role), schema(role), table(SpectrumColumn.Type.VARCHAR)).toList());

        verify(iam).unregisterSession(eq("000000000000"), anyString());
    }

    @Test
    void readsThroughARoleChainWhoseFirstRoleIsAssociatedWithTheCluster() {
        String first = "arn:aws:iam::000000000000:role/Reader";
        String terminal = "arn:aws:iam::222222222222:role/Lake";
        String chain = first + "," + terminal;
        S3Service s3 = mock(S3Service.class);
        S3Object data = object("events/data.csv", "hello\n");
        when(s3.listObjectsWithPrefixes("warehouse", "events/", "", 1000, null, null))
                .thenReturn(new S3Service.ListObjectsResult(List.of(data), List.of(), false, null));
        when(s3.getObject("warehouse", "events/data.csv")).thenReturn(data);
        IamService iam = iamWithRole();
        IamRole lake = new IamRole();
        lake.setArn(terminal);
        lake.setAssumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(first));
        when(iam.findRole("222222222222", "Lake")).thenReturn(Optional.of(lake));
        when(iam.resolvePrincipalContext(first))
                .thenReturn(CallerContext.of(List.of(policy("sts:AssumeRole", terminal))));

        try (Stream<SpectrumRow> rows = new SpectrumS3Reader(s3, iam)
                .read(session(first), schema(chain), table(SpectrumColumn.Type.VARCHAR))) {
            assertEquals(List.of(new SpectrumRow(List.of("hello"))), rows.toList());
        }
        verify(iam).unregisterSession(eq("222222222222"), anyString());

        SpectrumReadException refused = assertThrows(SpectrumReadException.class, () -> new SpectrumS3Reader(s3, iam)
                .read(session(terminal), schema(chain), table(SpectrumColumn.Type.VARCHAR)));
        assertEquals("42501", refused.sqlState());
    }

    private static IamService iamWithRole() {
        IamService iam = iamMock();
        IamRole role = mock(IamRole.class);
        when(role.getArn()).thenReturn("arn:aws:iam::000000000000:role/Reader");
        when(role.getAssumeRolePolicyDocument()).thenReturn("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""");
        when(iam.findRole("000000000000", "Reader")).thenReturn(Optional.of(role));
        return iam;
    }

    /** A mock of IAM deciding a role's trust by the document the role holds, as IAM does keeping no principal's id. */
    private static IamService iamMock() {
        IamService iam = mock(IamService.class);
        when(iam.decidedTrustPolicy(any()))
                .thenAnswer(call -> call.<IamRole>getArgument(0).getAssumeRolePolicyDocument());
        return iam;
    }
}
