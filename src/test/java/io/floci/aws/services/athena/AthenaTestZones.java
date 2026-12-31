package io.floci.aws.services.athena;

import java.time.ZoneId;
import java.util.List;

/** The zones the Athena tests name to go past the number floci-duck has casts between. */
final class AthenaTestZones {

    /** One zone more than {@link TrinoSqlCompatibility#CASTABLE_ZONE_TYPES}, the first of Europe's by name. */
    static final List<String> MORE_THAN_HAVE_CASTS = ZoneId.getAvailableZoneIds().stream()
            .filter(zone -> zone.startsWith("Europe/")).sorted()
            .limit(TrinoSqlCompatibility.CASTABLE_ZONE_TYPES + 1).toList();

    private AthenaTestZones() {
    }
}
