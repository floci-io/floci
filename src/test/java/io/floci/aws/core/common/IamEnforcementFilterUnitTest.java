package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for the static helper that reads the bucket and key of a denied S3 request's resource
 * for its CloudTrail event. Full HTTP-level coverage (filter → emit → log file) lives in
 * the SDK compatibility suite where SigV4 signing is available.
 */
class IamEnforcementFilterUnitTest {

    private static final String MTLS_DOMAIN = "arn:aws:apigateway:us-east-1::/domainnames/mtls.example.com";
    private static final String PLAIN_DOMAIN = "arn:aws:apigateway:us-east-1::/domainnames/plain.example.com";
    private static final String PORTAL = "arn:aws:apigateway:us-east-1:123456789012:/portals/p1";
    private static final String PRODUCT = "arn:aws:apigateway:us-east-1:123456789012:/portalproducts/pp1";
    private static final String CLUSTER = "arn:aws:rds:eu-west-1:123456789012:cluster:c1";
    private static final String DEPLOYMENT = "arn:aws:rds:eu-west-1:123456789012:deployment:bgd-1";
    private static final String DB = "arn:aws:rds:eu-west-1:123456789012:db:blue";

    /** API Gateway as it would keep a domain holding mutual TLS settings and a portal including a product. */
    private static final StoredResourceArns RECORDS = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "apigateway";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
            if (MTLS_DOMAIN.equals(arn)) {
                return Map.of("mutualTlsAuthentication", List.of("{\"truststoreUri\":\"s3://b/k\"}"));
            }
            return PORTAL.equals(arn) ? Map.of("includedPortalProductArns", List.of(PRODUCT, PLAIN_DOMAIN)) : Map.of();
        }
    };
    /**
     * RDS as it would keep a cluster holding two DB instances, named by their identifiers, and a blue/green deployment
     * made from a DB instance.
     */
    private static final StoredResourceArns CLUSTERS = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "rds";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
            if (DEPLOYMENT.equals(arn)) {
                return Map.of("Source", List.of(DB));
            }
            return CLUSTER.equals(arn) ? Map.of("DBClusterMembers.DBInstanceIdentifier", List.of("i1", "i2"))
                    : Map.of();
        }
    };
    private static final Function<String, StoredResourceArns> SERVICES =
            namespace -> "apigateway".equals(namespace) ? RECORDS : "rds".equals(namespace) ? CLUSTERS : null;

    // --- heldBy ---

    @Test
    void aCompanionARecordCallsForIsCheckedOnTheResourcesWhoseRecordHoldsTheMember() {
        IamAuthorizedActions.Companion removal = companion("apigateway:DeleteDomainName",
                "apigateway:RemoveCertificateFromDomain");
        assertEquals(List.of(MTLS_DOMAIN),
                IamEnforcementFilter.heldBy(removal, List.of(MTLS_DOMAIN, PLAIN_DOMAIN, "*"), SERVICES));
        assertEquals(List.of(), IamEnforcementFilter.heldBy(removal, List.of(MTLS_DOMAIN), namespace -> null));
    }

    @Test
    void aCompanionARecordCallsForWithTypesIsCheckedOnWhatTheRecordHoldsOfThem() {
        IamAuthorizedActions.Companion products = companion("apigateway:PublishPortal",
                "apigateway:GetPortalProduct");
        assertEquals(List.of(PRODUCT), IamEnforcementFilter.heldBy(products, List.of(PORTAL), SERVICES));
        assertEquals(List.of(), IamEnforcementFilter.heldBy(products, List.of(MTLS_DOMAIN), SERVICES));
    }

    @Test
    void aCompanionARecordCallsForByIdentifiersIsCheckedOnTheResourcesTheyNameInTheHoldersRegionAndAccount() {
        IamAuthorizedActions.Companion instances = companion("rds:DeleteDBCluster", "rds:DeleteDBInstance");
        assertEquals("DeleteDBInstances", instances.member());
        assertEquals(List.of("arn:aws:rds:eu-west-1:123456789012:db:i1", "arn:aws:rds:eu-west-1:123456789012:db:i2"),
                IamEnforcementFilter.heldBy(instances, List.of(CLUSTER), SERVICES));
    }

    @Test
    void aCompanionNeededOnAnyResourceIsCalledForWhereTheRecordHoldsAResourceOfItsTypes() {
        IamAuthorizedActions.Companion modify = companion("rds:SwitchoverBlueGreenDeployment", "rds:ModifyDBInstance");
        assertTrue(modify.anyResource());
        assertEquals("Source", modify.held());
        assertEquals(List.of(DB), IamEnforcementFilter.heldBy(modify, List.of(DEPLOYMENT), SERVICES));
        // A deployment made from a DB instance calls for no action on a cluster.
        IamAuthorizedActions.Companion cluster = companion("rds:SwitchoverBlueGreenDeployment",
                "rds:ModifyDBCluster");
        assertEquals(List.of(), IamEnforcementFilter.heldBy(cluster, List.of(DEPLOYMENT), SERVICES));
    }

    private static IamAuthorizedActions.Companion companion(String operation, String action) {
        return IamAuthorizedActions.companions(operation).stream()
                .filter(companion -> companion.action().equals(action)).findFirst().orElseThrow();
    }

    // --- parseS3Resource ---

    @Test
    void parseObjectArn_splitsBucketAndKey() {
        assertArrayEquals(new String[] { "audit-source", "documents/hello.txt" },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::audit-source/documents/hello.txt"));
    }

    @Test
    void parseBucketArn_returnsBucketWithNullKey() {
        assertArrayEquals(new String[] { "audit-source", null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::audit-source"));
    }

    @Test
    void parseBucketArnWithTrailingSlash_returnsBucketWithNullKey() {
        assertArrayEquals(new String[] { "audit-source", null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::audit-source/"));
    }

    @Test
    void parseKeyWithSlashes_keepsFullPath() {
        assertArrayEquals(new String[] { "b", "a/b/c.txt" },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::b/a/b/c.txt"));
    }

    @Test
    void parseObjectArn_acceptsEveryPartition() {
        assertArrayEquals(new String[] { "audit-source", "documents/hello.txt" },
                IamEnforcementFilter.parseS3Resource("arn:aws-cn:s3:::audit-source/documents/hello.txt"));
        assertArrayEquals(new String[] { "audit-source", null },
                IamEnforcementFilter.parseS3Resource("arn:aws-us-gov:s3:::audit-source"));
        assertArrayEquals(new String[] { "b", "k" },
                IamEnforcementFilter.parseS3Resource("arn:aws-iso-b:s3:::b/k"));
    }

    @Test
    void parseStarArn_returnsNulls() {
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::*"));
    }

    @Test
    void parseEmptyArn_returnsNulls() {
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource("arn:aws:s3:::"));
    }

    @Test
    void parseNonS3Arn_returnsNulls() {
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource("arn:aws:lambda:us-east-1:000000000000:function:foo"));
        assertArrayEquals(new String[] { null, null },
                IamEnforcementFilter.parseS3Resource(null));
    }
}
