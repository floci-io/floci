package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.ClusterNotFoundException;
import software.amazon.awssdk.services.redshift.model.CreateUsageLimitResponse;
import software.amazon.awssdk.services.redshift.model.InvalidUsageLimitException;
import software.amazon.awssdk.services.redshift.model.ModifyUsageLimitResponse;
import software.amazon.awssdk.services.redshift.model.Tag;
import software.amazon.awssdk.services.redshift.model.UsageLimit;
import software.amazon.awssdk.services.redshift.model.UsageLimitAlreadyExistsException;
import software.amazon.awssdk.services.redshift.model.UsageLimitBreachAction;
import software.amazon.awssdk.services.redshift.model.UsageLimitFeatureType;
import software.amazon.awssdk.services.redshift.model.UsageLimitLimitType;
import software.amazon.awssdk.services.redshift.model.UsageLimitNotFoundException;
import software.amazon.awssdk.services.redshift.model.UsageLimitPeriod;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Usage limits of a provisioned Redshift cluster, through the AWS SDK for Java v2. */
@DisplayName("Redshift usage limits")
class RedshiftUsageLimitTest {

    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String CLUSTER = "limit-c-" + UUID.randomUUID().toString().substring(0, 8);

    private static RedshiftClient owner;
    private static RedshiftClient other;

    @BeforeAll
    static void setUp() {
        owner = TestFixtures.redshiftClient(OWNER);
        other = TestFixtures.redshiftClient(OTHER);
        owner.createCluster(r -> r.clusterIdentifier(CLUSTER).nodeType("dc2.large")
                .masterUsername("admin").masterUserPassword("Secret123"));
    }

    @AfterAll
    static void cleanup() {
        try {
            owner.deleteCluster(r -> r.clusterIdentifier(CLUSTER).skipFinalClusterSnapshot(true));
        } catch (ClusterNotFoundException expected) {
            // Setup failed before creating the cluster, so there is nothing to delete.
        } finally {
            owner.close();
            other.close();
        }
    }

    @Test
    @DisplayName("create, describe, modify and delete a usage limit")
    void lifecycle() {
        CreateUsageLimitResponse created = owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER)
                .featureType(UsageLimitFeatureType.SPECTRUM).limitType(UsageLimitLimitType.DATA_SCANNED)
                .amount(10L).tags(Tag.builder().key("team").value("data").build()));
        String id = created.usageLimitId();

        assertThat(id).isNotBlank();
        assertThat(created.clusterIdentifier()).isEqualTo(CLUSTER);
        assertThat(created.featureType()).isEqualTo(UsageLimitFeatureType.SPECTRUM);
        assertThat(created.limitType()).isEqualTo(UsageLimitLimitType.DATA_SCANNED);
        assertThat(created.amount()).isEqualTo(10L);
        assertThat(created.period()).isEqualTo(UsageLimitPeriod.MONTHLY);
        assertThat(created.breachAction()).isEqualTo(UsageLimitBreachAction.LOG);
        assertThat(created.tags()).containsExactly(Tag.builder().key("team").value("data").build());

        assertThat(owner.describeUsageLimits(r -> r.clusterIdentifier(CLUSTER)
                .featureType(UsageLimitFeatureType.SPECTRUM)).usageLimits())
                .extracting(UsageLimit::usageLimitId).containsExactly(id);
        assertThat(owner.describeUsageLimits(r -> r.clusterIdentifier(CLUSTER)
                .featureType(UsageLimitFeatureType.CONCURRENCY_SCALING)).usageLimits()).isEmpty();
        assertThat(owner.describeUsageLimits(r -> r.clusterIdentifier(CLUSTER).tagKeys("team")).usageLimits())
                .extracting(UsageLimit::usageLimitId).containsExactly(id);

        ModifyUsageLimitResponse modified = owner.modifyUsageLimit(r -> r.usageLimitId(id).amount(25L)
                .breachAction(UsageLimitBreachAction.DISABLE));
        assertThat(modified.amount()).isEqualTo(25L);
        assertThat(modified.breachAction()).isEqualTo(UsageLimitBreachAction.DISABLE);
        assertThat(modified.period()).isEqualTo(UsageLimitPeriod.MONTHLY);

        owner.deleteUsageLimit(r -> r.usageLimitId(id));
        assertThat(owner.describeUsageLimits(r -> r.usageLimitId(id)).usageLimits()).isEmpty();
        assertThatThrownBy(() -> owner.deleteUsageLimit(r -> r.usageLimitId(id)))
                .isInstanceOf(UsageLimitNotFoundException.class);
    }

    @Test
    @DisplayName("an identical limit, a change into one, a mismatched limit type and an unknown cluster are refused")
    void faults() {
        String id = owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER)
                .featureType(UsageLimitFeatureType.CONCURRENCY_SCALING).limitType(UsageLimitLimitType.TIME)
                .amount(60L).period(UsageLimitPeriod.WEEKLY)).usageLimitId();
        try {
            assertThatThrownBy(() -> owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER)
                    .featureType(UsageLimitFeatureType.CONCURRENCY_SCALING).limitType(UsageLimitLimitType.TIME)
                    .amount(60L).period(UsageLimitPeriod.WEEKLY)))
                    .isInstanceOf(UsageLimitAlreadyExistsException.class);
            assertThatThrownBy(() -> owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER)
                    .featureType(UsageLimitFeatureType.CONCURRENCY_SCALING)
                    .limitType(UsageLimitLimitType.DATA_SCANNED).amount(60L)))
                    .isInstanceOf(InvalidUsageLimitException.class);
            String other = owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER)
                    .featureType(UsageLimitFeatureType.CONCURRENCY_SCALING).limitType(UsageLimitLimitType.TIME)
                    .amount(90L).period(UsageLimitPeriod.WEEKLY)).usageLimitId();
            try {
                assertThatThrownBy(() -> owner.modifyUsageLimit(r -> r.usageLimitId(other).amount(60L)))
                        .isInstanceOf(InvalidUsageLimitException.class);
            } finally {
                owner.deleteUsageLimit(r -> r.usageLimitId(other));
            }
            assertThatThrownBy(() -> owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER + "-absent")
                    .featureType(UsageLimitFeatureType.SPECTRUM).limitType(UsageLimitLimitType.DATA_SCANNED)
                    .amount(10L)))
                    .isInstanceOf(ClusterNotFoundException.class);
        } finally {
            owner.deleteUsageLimit(r -> r.usageLimitId(id));
        }
    }

    @Test
    @DisplayName("another account does not see, modify or delete the limit")
    void limitsAreAccountScoped() {
        String id = owner.createUsageLimit(r -> r.clusterIdentifier(CLUSTER)
                .featureType(UsageLimitFeatureType.SPECTRUM).limitType(UsageLimitLimitType.DATA_SCANNED)
                .amount(5L).period(UsageLimitPeriod.DAILY)).usageLimitId();
        try {
            assertThat(other.describeUsageLimits(r -> r.usageLimitId(id)).usageLimits()).isEmpty();
            assertThatThrownBy(() -> other.modifyUsageLimit(r -> r.usageLimitId(id).amount(1L)))
                    .isInstanceOf(UsageLimitNotFoundException.class);
            assertThatThrownBy(() -> other.deleteUsageLimit(r -> r.usageLimitId(id)))
                    .isInstanceOf(UsageLimitNotFoundException.class);
        } finally {
            owner.deleteUsageLimit(r -> r.usageLimitId(id));
        }
    }
}
