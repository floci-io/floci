package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.TrustedKey;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The trusted condition keys of each service, as the vendored table generated from the block public access pages and
 * what AWS was measured to accept gives them.
 */
class PublicAccessTrustedKeysTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void s3TrustsTheKeysItsPageAndTheIamUserGuideName() {
        assertEquals(Set.of("aws:PrincipalArn", "aws:PrincipalAccount", "aws:PrincipalOrgID", "aws:SourceArn",
                "aws:SourceVpc", "aws:SourceVpce", "aws:SourceOwner", "aws:SourceAccount", "aws:userid", "aws:SourceIp",
                "s3:DataAccessPointArn", "s3:DataAccessPointAccount"), PublicAccessTrustedKeys.of("s3").keySet());
    }

    @Test
    void aKeyCarriesTheDataTypeAwsGivesIt() {
        Map<String, TrustedKey> lambda = PublicAccessTrustedKeys.of("lambda");
        assertTrue(lambda.get("lambda:SourceFunctionArn").holdsArn());
        assertTrue(lambda.get("aws:PrincipalIsAWSService").holdsBoolean());
        assertFalse(lambda.get("aws:PrincipalAccount").holdsArn());
        assertTrue(PublicAccessTrustedKeys.of("dsql").get("aws:SourceIp").holdsIpAddress());
        assertEquals("", PublicAccessTrustedKeys.of("s3").get("aws:SourceOwner").type());
    }

    @Test
    void onlyTheKeysAPageOrAMeasurementAllowsMayHoldAWildcardWithAFixedAccount() {
        Map<String, TrustedKey> s3 = PublicAccessTrustedKeys.of("s3");
        assertTrue(s3.get("s3:DataAccessPointArn").fixedAccount());
        assertTrue(s3.get("aws:PrincipalArn").fixedAccount());
        assertFalse(s3.get("aws:SourceArn").fixedAccount());
    }

    @Test
    void dsqlTrustsWhatItWasMeasuredToAcceptBeyondItsPage() {
        Map<String, TrustedKey> dsql = PublicAccessTrustedKeys.ofAnyCase("dsql");
        assertEquals(20, dsql.size());
        assertTrue(dsql.containsKey("aws:sourcevpcarn"));
        assertTrue(dsql.containsKey("aws:vpceorgpaths"));
        assertFalse(dsql.containsKey("aws:sourceowner"));
    }

    @Test
    void aServiceTheTableDoesNotListIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> PublicAccessTrustedKeys.of("sqs"));
    }

    @Test
    void aTableWithoutServicesOrKeysIsABuildDefect() {
        assertThrows(IllegalStateException.class, () -> new PublicAccessTrustedKeys(MAPPER.readTree("{}")));
        assertThrows(IllegalStateException.class,
                () -> new PublicAccessTrustedKeys(MAPPER.readTree("{\"services\":{\"s3\":{}}}")));
    }
}
