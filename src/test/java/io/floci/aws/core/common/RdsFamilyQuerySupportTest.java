package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RdsFamilyQuerySupportTest {

    @Test
    void inCluster_emptyFilterMatchesEveryInstanceEvenOneOutsideAnyCluster() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", List.of()));
        assertTrue(RdsFamilyQuerySupport.inCluster(null, List.of()));
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", null));
    }

    @Test
    void inCluster_matchesAnIdentifierWithoutRegardToCase() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", List.of("C1")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", List.of("c2")));
    }

    @Test
    void inCluster_matchesAClusterArnByItsIdentifier() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c1", List.of("arn:aws:rds:us-east-1:000000000000:cluster:c1")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", List.of("arn:aws:rds:us-east-1:000000000000:cluster:c2")));
    }

    @Test
    void inCluster_anInstanceOutsideAnyClusterMatchesNoNamedCluster() {
        assertFalse(RdsFamilyQuerySupport.inCluster(null, List.of("c1")));
        assertFalse(RdsFamilyQuerySupport.inCluster(" ", List.of("c1")));
    }

    @Test
    void inCluster_valuesAreAlternatives() {
        assertTrue(RdsFamilyQuerySupport.inCluster("c2", List.of("c1", "c2")));
        assertFalse(RdsFamilyQuerySupport.inCluster("c3", List.of("c1", "c2")));
    }

    @Test
    void inCluster_aDbInstanceArnIsNotAClusterName() {
        assertFalse(RdsFamilyQuerySupport.inCluster("c1", List.of("arn:aws:rds:us-east-1:000000000000:db:c1")));
    }
}
