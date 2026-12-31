package io.floci.aws.services.datasync;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.datasync.DataSyncS3Transfer.Bucket;
import io.floci.aws.services.datasync.DataSyncS3Transfer.Job;
import io.floci.aws.services.datasync.DataSyncS3Transfer.PhaseOutcome;
import io.floci.aws.services.datasync.model.DataSyncTransferCounters;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** What the end of a transfer verifies when the destination changed after the copy. */
class DataSyncS3TransferTest {

    private final S3Service s3 = Mockito.mock(S3Service.class);
    private final DataSyncBucketAccess access = Mockito.mock(DataSyncBucketAccess.class);
    private final DataSyncS3Transfer transfer = new DataSyncS3Transfer(s3, access);

    @BeforeEach
    void allowEverything() {
        when(access.roleRefusal(any(), any(), any())).thenReturn(Optional.empty());
        when(access.refusal(any(), any(), any(), any())).thenReturn(Optional.empty());
        when(s3.listObjects("source", "", null, -1)).thenReturn(List.of(object("a", "1"), object("b", "2")));
        when(s3.listObjects("destination", "", null, -1)).thenReturn(List.of(object("a", "1"), object("b", "changed")));
    }

    private static S3Object object(String key, String eTag) {
        S3Object object = new S3Object();
        object.setKey(key);
        object.setSize(1);
        object.setETag(eTag);
        return object;
    }

    private PhaseOutcome verify(String mode, Set<String> transferred) {
        Job job = new Job("task", "000000000000", "us-east-1", bucket("source"), bucket("destination"),
                JacksonConfig.jsonMapper().createObjectNode().put("VerifyMode", mode), DataSyncFilter.of(null),
                DataSyncFilter.of(null), false);
        return transfer.verify(job, DataSyncTransferCounters.NONE, transferred);
    }

    private static Bucket bucket(String name) {
        return new Bucket("arn:aws:s3:::" + name, name, "", "arn:aws:iam::000000000000:role/datasync", "STANDARD");
    }

    @Test
    void onlyFilesTransferredComparesWhatWasTransferred() {
        PhaseOutcome intact = verify("ONLY_FILES_TRANSFERRED", Set.of("a"));

        assertTrue(intact.complete());
        assertEquals(1, intact.counters().filesVerified());
        assertFalse(verify("ONLY_FILES_TRANSFERRED", Set.of("a", "b")).complete());
    }

    @Test
    void pointInTimeConsistentComparesEverything() {
        PhaseOutcome outcome = verify("POINT_IN_TIME_CONSISTENT", Set.of("a"));

        assertFalse(outcome.complete());
        assertEquals(2, outcome.counters().filesVerified());
    }

    @Test
    void noneComparesNothing() {
        assertTrue(verify("NONE", Set.of("b")).complete());
    }
}
