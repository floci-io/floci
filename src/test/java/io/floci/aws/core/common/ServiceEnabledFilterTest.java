package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.s3.S3Controller;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A request to S3 switched off is refused before S3 sees it, and still names a request ID in S3's shape, 16 uppercase
 * letters and digits.
 */
class ServiceEnabledFilterTest {

    private static final String S3_REQUEST_ID = "[0-9ABCDEFGHJKMNPQRSTVWXYZ]{16}";

    @Test
    void aRefusalOfDisabledS3NamesAnS3ShapedRequestId() {
        ServiceConfigAccess services = mock(ServiceConfigAccess.class);
        when(services.isEnabled("s3")).thenReturn(false);
        ServiceEnabledFilter filter = new ServiceEnabledFilter(services,
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);

        filter.filter(ctx);

        ArgumentCaptor<Response> refused = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(refused.capture());
        assertThat(refused.getValue().getStatus(), equalTo(400));
        XmlPath body = XmlPath.from((String) refused.getValue().getEntity());
        assertThat(body.getString("ErrorResponse.Error.Code"), equalTo("ServiceNotAvailableException"));
        assertThat(body.getString("ErrorResponse.RequestId"), matchesPattern(S3_REQUEST_ID));
    }

    @Test
    void performanceInsightsCanBeDisabledWithoutDisablingRds() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().rds().enabled()).thenReturn(true);
        ResolvedServiceCatalog catalog = new ResolvedServiceCatalog(config);
        ServiceEnabledFilter filter = new ServiceEnabledFilter(new ServiceConfigAccess(catalog, config), catalog);
        ContainerRequestContext piRequest = mock(ContainerRequestContext.class);
        ServiceDescriptor pi = catalog.matchTarget("PerformanceInsightsv20180227.GetResourceMetadata")
                .orElseThrow().descriptor();
        when(piRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_JSON_1_1, pi, "GetResourceMetadata",
                        "PerformanceInsightsv20180227.GetResourceMetadata"));
        ContainerRequestContext rdsRequest = mock(ContainerRequestContext.class);
        ServiceDescriptor rds = catalog.byExternalKey("rds").orElseThrow();
        when(rdsRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, rds, "DescribeDBInstances", null));

        filter.filter(piRequest);
        filter.filter(rdsRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
        verify(piRequest).abortWith(response.capture());
        assertEquals("ServiceNotAvailableException", response.getValue().getHeaderString("X-Amzn-Errortype"));
        verify(rdsRequest, never()).abortWith(any());
    }
}
