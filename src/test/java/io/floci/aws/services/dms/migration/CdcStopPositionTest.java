package io.floci.aws.services.dms.migration;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CdcStopPositionTest {

    @Test
    void readsServerTimeAndCommitTimeAsUtc() {
        CdcStopPosition server = CdcStopPosition.parse("server_time:2018-02-09T12:12:12");
        CdcStopPosition commit = CdcStopPosition.parse("commit_time:2018-02-09T12:12:12");

        assertFalse(server.commitTime());
        assertTrue(commit.commitTime());
        assertEquals(Instant.parse("2018-02-09T12:12:12Z"), server.at());
        assertEquals(Instant.parse("2018-02-09T12:12:12Z"), commit.at());
    }

    @Test
    void aMissingPositionIsNoPosition() {
        assertNull(CdcStopPosition.parse(null));
        assertNull(CdcStopPosition.parse(" "));
    }

    @Test
    void refusesWhatIsNeitherKind() {
        assertThrows(IllegalArgumentException.class, () -> CdcStopPosition.parse("0/16B3748"));
        assertThrows(IllegalArgumentException.class, () -> CdcStopPosition.parse("server_time:yesterday"));
    }
}
