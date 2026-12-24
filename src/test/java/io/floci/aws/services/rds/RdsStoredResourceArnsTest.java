package io.floci.aws.services.rds;

import io.floci.aws.services.docdb.DocDbService;
import io.floci.aws.services.docdb.model.DocDbInstance;
import io.floci.aws.services.rds.export.RdsExportTaskService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RdsStoredResourceArnsTest {
    @Test
    void anUntaggedOwnerDoesNotBorrowTagsFromALegacyArnCollision() {
        String arn = "arn:aws:rds:us-east-1:000000000000:cluster:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, mock(RdsExportTaskService.class));
        when(rds.storedTags(arn)).thenReturn(Map.of("Owner", "rds"));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.of(Map.of()));
        assertEquals(Map.of(), lookup.storedTags(arn));
        when(docdb.storedResourceTags(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of("Owner", "rds"), lookup.storedTags(arn));
    }

    @Test
    void aDocumentDbInstanceIsRecordedAsTheServiceThatOwnsItDescribesIt() {
        String arn = "arn:aws:rds:us-east-1:000000000000:db:shared";
        RdsService rds = mock(RdsService.class);
        DocDbService docdb = mock(DocDbService.class);
        RdsStoredResourceArns lookup = new RdsStoredResourceArns(rds, docdb, mock(RdsExportTaskService.class));
        DocDbInstance instance = new DocDbInstance();
        instance.setDbInstanceClass("db.r5.large");
        when(docdb.storedInstance(arn)).thenReturn(Optional.of(instance));
        when(docdb.storageEncrypted(instance)).thenReturn(true);
        List<String> members = List.of("DBInstanceClass", "Engine", "MultiAZ", "StorageEncrypted", "Iops");
        assertEquals(Map.of("DBInstanceClass", List.of("db.r5.large"), "Engine", List.of("docdb"),
                "MultiAZ", List.of("false"), "StorageEncrypted", List.of("true")), lookup.recordedValues(arn, members));
        when(docdb.storedInstance(arn)).thenReturn(Optional.empty());
        when(rds.storedInstance(arn)).thenReturn(Optional.empty());
        assertEquals(Map.of(), lookup.recordedValues(arn, members));
    }
}
