package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** IAM enforcement alone decides every request, {@code floci.services.s3.enforce-auth} being off. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RedshiftSpectrumRoleChainIamOnlyIntegrationTest extends RedshiftSpectrumRoleChainTestSupport {
}
