package io.floci.aws.services.dms.migration;

import io.floci.aws.services.dms.migration.MySqlBinlogPosition.StartPoint;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MySqlBinlogPositionTest {

    @Test
    void parsesAndFormatsFileAndOffset() {
        MySqlBinlogPosition pos = MySqlBinlogPosition.parse("mysql-bin-changelog.000024:373");
        assertEquals("mysql-bin-changelog.000024", pos.file());
        assertEquals(373L, pos.position());
        assertEquals("mysql-bin-changelog.000024:373", pos.format());
    }

    @Test
    void rejectsMalformedPositions() {
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse(null));
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse(""));
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse("mysql-bin.000001"));
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse("mysql-bin.000001:abc"));
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse("mysql-bin.000001:-1"));
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse("mysql-bin.000001:4:extra"));
        assertThrows(IllegalArgumentException.class, () -> MySqlBinlogPosition.parse("mysql bin.000001:4"));
    }

    @Test
    void parsesAllThreeStartPositionFormats() {
        StartPoint direct = MySqlBinlogPosition.parseStartPosition("mysql-bin-changelog.000024:373");
        assertEquals(new MySqlBinlogPosition("mysql-bin-changelog.000024", 373L), direct.position());
        assertNull(direct.startTime());

        String checkpoint = "checkpoint:V1#27#mysql-bin-changelog.157832:1975:-1:2002:677883278264080:"
                + "mysql-bin-changelog.157832:1876#0#0#*#0#93";
        StartPoint fromCheckpoint = MySqlBinlogPosition.parseStartPosition(checkpoint);
        assertEquals(new MySqlBinlogPosition("mysql-bin-changelog.157832", 1975L), fromCheckpoint.position());
        assertNull(fromCheckpoint.startTime());

        StartPoint fromTimestamp = MySqlBinlogPosition.parseStartPosition("2018-03-08T12:12:12");
        assertNull(fromTimestamp.position());
        assertEquals(Instant.parse("2018-03-08T12:12:12Z"), fromTimestamp.startTime());

        StartPoint fromZulu = MySqlBinlogPosition.parseStartPosition("2018-03-08T12:12:12Z");
        assertNull(fromZulu.position());
        assertEquals(Instant.parse("2018-03-08T12:12:12Z"), fromZulu.startTime());
    }

    @Test
    void ordersPositionsNumericallyAcrossFileRollover() {
        assertTrue(MySqlBinlogPosition.isBefore("mysql-bin.000003:100", "mysql-bin.000003:200"));
        assertFalse(MySqlBinlogPosition.isBefore("mysql-bin.000003:200", "mysql-bin.000003:200"));
        assertFalse(MySqlBinlogPosition.isBefore("mysql-bin.000003:201", "mysql-bin.000003:200"));
        assertTrue(MySqlBinlogPosition.isBefore("mysql-bin.000009:999", "mysql-bin.000010:4"));
        assertTrue(MySqlBinlogPosition.isBefore("mysql-bin.999999:999", "mysql-bin.1000000:4"));
        assertFalse(MySqlBinlogPosition.isBefore("mysql-bin.1000000:4", "mysql-bin.999999:999"));
    }

    @Test
    void parsesTruncateWithEscapedBackticks() {
        assertEquals(new DmsMigrationRun.TableName("shop", "odd`name"),
                MySqlBinlogChangeSource.parseTruncate("TRUNCATE TABLE `shop`.`odd``name`;", "other"));
        assertEquals(new DmsMigrationRun.TableName("shop", "odd`name"),
                MySqlBinlogChangeSource.parseTruncate("TRUNCATE `odd``name`", "shop"));
        assertEquals(new DmsMigrationRun.TableName("my`db", "orders"),
                MySqlBinlogChangeSource.parseTruncate("TRUNCATE TABLE `my``db`.`orders`", "shop"));
    }
}
