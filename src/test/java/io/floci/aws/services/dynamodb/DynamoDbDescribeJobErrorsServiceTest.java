package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.ImportTableDescription;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DynamoDbDescribeJobErrorsServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ID = "01700000000000-0a1b2c3d";

    private final DynamoDbService service = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
            new RegionResolver(REGION, ACCOUNT), null, null, DynamoDbService.TableStateWindows.NONE);

    private static String arn(String service, String region, String account, String resource) {
        return "arn:aws:" + service + ":" + region + ":" + account + ":" + resource;
    }

    private static void assertRefused(Consumer<String> describe, String jobArn, String code, String message) {
        AwsException e = assertThrows(AwsException.class, () -> describe.accept(jobArn), jobArn);
        assertEquals(code, e.getErrorCode(), jobArn);
        assertEquals(message, e.getMessage(), jobArn);
    }

    private static void assertArnErrors(Consumer<String> describe, String kind, String otherKind, String label) {
        String job = "table/Table/" + kind + "/" + ID;
        assertRefused(describe, arn("dynamodb", "eu-west-1", ACCOUNT, job), label + "NotFoundException",
                label + " not found: Invalid " + kind + " arn");
        for (String account : new String[] {"111122223333", ""}) {
            for (String resource : new String[] {job, "table/Table", "table/Table/" + kind + "/abc"}) {
                assertRefused(describe, arn("dynamodb", REGION, account, resource), "AccessDeniedException",
                        "Access is denied");
            }
        }
        for (String malformed : new String[] {null, "", "abc", arn("dynamodb", REGION, ACCOUNT, "table/Table"),
                arn("dynamodb", REGION, ACCOUNT, "table/Table/" + otherKind + "/" + ID),
                arn("dynamodb", REGION, ACCOUNT, job + "/x"), arn("dynamodb", REGION, ACCOUNT, "table/ab/" + kind + "/" + ID),
                arn("dynamodb", REGION, ACCOUNT, "table/Table/" + kind + "/ab"), arn("", REGION, ACCOUNT, job)}) {
            assertRefused(describe, malformed, "ValidationException", "Invalid " + label + " ARN");
        }
        for (String invalid : new String[] {arn("dynamodb", REGION, ACCOUNT, "table/Table/" + kind + "/abc"),
                arn("dynamodb", REGION, ACCOUNT, "table/Table/" + kind + "/01700000000000-zzzzzzzz"),
                arn("dynamodb", "eu-west-1", ACCOUNT, "table/Table/" + kind + "/abc"),
                arn("s3", REGION, ACCOUNT, job),
                arn("dynamodb", REGION, ACCOUNT, job).replace("arn:aws:", "arn:aws-cn:")}) {
            assertRefused(describe, invalid, "ValidationException", "Invalid Request: " + label + " ARN is invalid.");
        }
    }

    @Test
    void describeExport_unusableArn_answersTheErrorOfItsFault() {
        assertArnErrors(service::describeExport, "export", "import", "Export");
    }

    @Test
    void describeImport_unusableArn_answersTheErrorOfItsFault() {
        assertArnErrors(service::describeImport, "import", "export", "Import");
    }

    @Test
    void startImport_namesTheImportByItsStartTime() {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_123L), ZoneOffset.UTC);
        S3Service s3 = mock(S3Service.class);
        when(s3.getBucketOwnerAccountId("bucket")).thenReturn(ACCOUNT);
        when(s3.listObjects("bucket", "", null, Integer.MAX_VALUE)).thenReturn(List.of());
        DynamoDbService timed = new DynamoDbService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), null, null, s3, JacksonConfig.jsonMapper(), 0, 0, 0, clock);
        TableDefinition table = timed.createTable("Table", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);

        ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
        request.putObject("S3BucketSource").put("S3Bucket", "bucket");

        ImportTableDescription started = timed.startImport(request, table, REGION,
                DynamoDbCallerAccess.Caller.UNCHECKED);

        assertTrue(started.getImportArn().contains("/import/01700000000123-"), started.getImportArn());
        assertEquals(1_700_000_000L, started.getStartTime());
        // The import runs in the background, where one that throws would fail whatever test is waiting beside this.
        await().until(() -> !"IN_PROGRESS".equals(timed.describeImport(started.getImportArn()).getImportStatus()));
        assertEquals("S3NoSuchKey", timed.describeImport(started.getImportArn()).getFailureCode());
    }
}
