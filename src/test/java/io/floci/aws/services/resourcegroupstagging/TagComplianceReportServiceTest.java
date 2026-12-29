package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.aws.services.resourcegroupstagging.TagPolicyService.CheckedResource;
import io.floci.aws.services.resourcegroupstagging.model.ComplianceReport;
import io.floci.aws.services.resourcegroupstagging.model.TagCompliance;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TagComplianceReportServiceTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String KEY = "AwsTagPolicies/o-example/2026-12-01T21:45:24Z/report.csv";

    private final OrganizationsService organizations = mock(OrganizationsService.class);
    private final TagPolicyService tagPolicies = mock(TagPolicyService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final Organization organization = new Organization();
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-01T21:45:24.900Z"));
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private TagComplianceReportService service;

    @BeforeEach
    void setUp() {
        organization.setId("o-example");
        when(organizations.describeOrganization(ACCOUNT)).thenReturn(organization);
        when(s3.ownsBucket("reports")).thenReturn(true);
        when(s3.findBucketRegion("reports")).thenReturn(Optional.of(REGION));
        when(s3.ownsBucket("abroad")).thenReturn(true);
        when(s3.findBucketRegion("abroad")).thenReturn(Optional.of("eu-west-1"));
        when(s3.findBucketRegion("theirs")).thenReturn(Optional.of(REGION));
        service = service();
    }

    @Test
    void eachResourceHasALine() {
        when(tagPolicies.checkedResources(ACCOUNT)).thenReturn(List.of(
                resource("sqs:queue", "arn:1", List.of(), List.of(), List.of()),
                resource("ec2:instance", "arn:2", List.of("cost", "COST"), List.of("Cost"), List.of()),
                resource("s3:bucket", "arn:3", List.of(), List.of(), List.of("Owner"))));
        start("reports");

        ArgumentCaptor<byte[]> written = ArgumentCaptor.captor();
        verify(s3).putObject(eq("reports"), eq(KEY), written.capture(), eq("text/csv"), eq(Map.of()));
        assertEquals("""
                AccountId,Region,ResourceType,ComplianceStatus,NoncompliantKeys,KeysWithNoncompliantValues,ResourceARN
                111122223333,us-east-1,sqs:queue,TRUE,,,arn:1
                111122223333,us-east-1,ec2:instance,FALSE,"cost,COST",Cost,arn:2
                111122223333,us-east-1,s3:bucket,FALSE,,,arn:3
                """, new String(written.getValue(), StandardCharsets.UTF_8));
    }

    @Test
    void theLastReportIsKeptForNinetyDaysAndAcrossARestart() {
        assertEquals(Optional.empty(), service.last(REGION));
        start("reports");
        clock.advance(Duration.ofDays(89));
        assertEquals("s3://reports/" + KEY, service().last(REGION).map(ComplianceReport::s3Location).orElseThrow());
        clock.advance(Duration.ofDays(2));
        assertEquals(Optional.empty(), service.last(REGION));
    }

    @Test
    void aReportOfAnEarlierOrganizationIsNotThisOnes() {
        start("reports");
        organization.setId("o-later");
        assertEquals(Optional.empty(), service.last(REGION));
    }

    @Test
    void aBucketThatIsNotTheAccountsInTheRegionIsRefused() {
        for (String bucket : List.of("abroad", "theirs", "missing")) {
            AwsException refused = assertThrows(AwsException.class, () -> start(bucket));
            assertEquals("InvalidParameterException", refused.getErrorCode());
        }
        verify(s3, never()).putObject(anyString(), anyString(), any(), anyString(), any());
        assertEquals(Optional.empty(), service.last(REGION));
    }

    @Test
    void aFileS3RefusesFailsTheReport() {
        when(s3.putObject(anyString(), anyString(), any(), anyString(), any()))
                .thenThrow(new AwsException("AccessDenied", "Access Denied", 403));
        start("reports");
        assertEquals("Access Denied", service.last(REGION).map(ComplianceReport::errorMessage).orElseThrow());
    }

    private TagComplianceReportService service() {
        return new TagComplianceReportService(storage, organizations, tagPolicies, s3,
                new RegionResolver(REGION, ACCOUNT), clock);
    }

    private void start(String bucket) {
        service.start(JacksonConfig.jsonMapper().createObjectNode().put("S3Bucket", bucket), REGION);
    }

    private static CheckedResource resource(String type, String arn, List<String> keys, List<String> values,
                                            List<String> missing) {
        return new CheckedResource(ACCOUNT, REGION, type, arn, Set.of(), new TagCompliance(keys, values, missing));
    }
}
