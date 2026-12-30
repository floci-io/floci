package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;

/** {@link SpectrumRoleChainScenario} where S3 checks the signature of every request, the transfer's included. */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftSpectrumRoleChainIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    SpectrumRoleChainScenario scenario;

    @Test
    void coldLoadReadsAsTheLastRoleAndKeepsScratchInTheClustersAccount() {
        scenario.coldLoadReadsAsTheLastRoleAndKeepsScratchInTheClustersAccount(endpoint.getPort(), cleanup);
    }

    @Test
    void aRoleOfTheClustersAccountReadsAndWritesScratchAsItself() {
        scenario.aRoleOfTheClustersAccountReadsAndWritesScratchAsItself(endpoint.getPort(), cleanup);
    }

    @ParameterizedTest
    @EnumSource(SpectrumRoleChainScenario.Held.class)
    void aRevokeStopsTheNextQueryOfHeldRows(SpectrumRoleChainScenario.Held held) {
        scenario.aRevokeStopsTheNextQueryOfHeldRows(endpoint.getPort(), cleanup, held);
    }
}
