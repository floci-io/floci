package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.testing.S3IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** S3 checks the signature of every request, the transfer's included. */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class RedshiftSpectrumRoleChainIntegrationTest extends RedshiftSpectrumRoleChainTestSupport {
}
