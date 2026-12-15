package io.floci.aws.services.athena;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ZonedTimestampTypesTest {

    /** The names floci-duck's own tests pin for the same zones. */
    private static final Map<String, String> ALIASES = Map.of(
            "Asia/Tokyo", "tstz_Asia_sTokyo",
            "UTC", "tstz_UTC",
            "America/Argentina/Buenos_Aires", "tstz_America_sArgentina_sBuenos__Aires",
            "America/Port-au-Prince", "tstz_America_sPort_mau_mPrince",
            "Etc/GMT+9", "tstz_Etc_sGMT_p9",
            "Etc/GMT-14", "tstz_Etc_sGMT_m14",
            "+09:00", "tstz__p09_c00",
            "-05:45", "tstz__m05_c45",
            "a.b c", "tstz_a_x2eb_x20c");

    @Test
    void aZoneIsNamedWithItsLettersAndDigitsKeptAndEveryOtherByteEscaped() {
        ALIASES.forEach((zone, alias) -> assertEquals(alias, ZonedTimestampTypes.aliasFor(zone), zone));
    }

    @Test
    void aNameGivesItsZoneBack() {
        ALIASES.forEach((zone, alias) -> assertEquals(zone, ZonedTimestampTypes.zoneOf(alias), alias));
    }

    @Test
    void aNameIsReadWhateverTheCaseOfItsPrefixAndEscapes() {
        assertEquals("ASIA/TOKYO", ZonedTimestampTypes.zoneOf("TSTZ_ASIA_STOKYO"));
        assertEquals("a.b", ZonedTimestampTypes.zoneOf("tstz_a_X2Eb"));
    }

    @Test
    void anyOtherTypeNamesNoZone() {
        for (String type : List.of("TIMESTAMP WITH TIME ZONE", "VARCHAR", "tstz_", "tstz", "tstz_Asia_", "tstz_Asia_zTokyo",
                "tstz_a_x2", "tstz_a_xzz", "tstz_a_x2fb", "tstz_a_x41", "tstz_a_x5fb", "tstz_Asia/Tokyo",
                "tstz_Asia_sTokyo[]", "")) {
            assertNull(ZonedTimestampTypes.zoneOf(type), type);
        }
        assertNull(ZonedTimestampTypes.zoneOf(null));
    }
}
