package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RdsFamilyQuerySupportTest {

    private static final String INSTANCE = "arn:aws:rds:us-east-1:000000000000:db:i1";

    @Test
    void inCluster_emptyFilterMatchesEveryInstanceEvenOneOutsideAnyCluster() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of()));
        assertTrue(RdsFamilyQuerySupport.inCluster(null, INSTANCE, List.of()));
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, null));
    }

    @Test
    void inCluster_matchesAnIdentifierWithoutRegardToCase() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("C1")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("c2")));
    }

    @Test
    void inCluster_matchesAClusterArnByItsIdentifier() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:rds:us-east-1:000000000000:cluster:c1")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:rds:us-east-1:000000000000:cluster:c2")));
    }

    @Test
    void inCluster_anInstanceOutsideAnyClusterMatchesNoNamedCluster() {
        assertFalse(RdsFamilyQuerySupport.inCluster(null, INSTANCE, List.of("c1")));
        assertFalse(RdsFamilyQuerySupport.inCluster(" ", INSTANCE, List.of("c1")));
    }

    @Test
    void inCluster_valuesAreAlternatives() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c2", INSTANCE, List.of("c1", "c2")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c3", INSTANCE, List.of("c1", "c2")));
    }

    @Test
    void inCluster_aDbInstanceArnIsNotAClusterName() {
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:rds:us-east-1:000000000000:db:c1")));
    }

    @Test
    void inCluster_aClusterArnOfAnotherRegionOrAccountNamesAnotherCluster() {
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:rds:eu-west-1:000000000000:cluster:c1")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:rds:us-east-1:111111111111:cluster:c1")));
    }

    @Test
    void inCluster_matchesTheClusterArnOfDocumentDbAndNeptune() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:docdb:us-east-1:000000000000:cluster:c1")));
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", INSTANCE, List.of("arn:aws:neptune:us-east-1:000000000000:cluster:c1")));
    }
}
