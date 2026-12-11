package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamActionRegistry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A request is signed under its client's signing name and routed under its endpoint prefix, and neither is always an
 * IAM namespace: the IoT data plane signs {@code iotdata} while its actions are {@code iot:}. IAM action rules, ARN
 * building and condition keys are keyed by the namespace, and a name that is none resolves to no action, which the
 * enforcement filter treats as ALLOW, so the name is moved to the namespace the Service Reference lists its client's
 * operations under before enforcement runs.
 */
@QuarkusTest
class CredentialScopeNamespaceTest {

    @Inject
    ResolvedServiceCatalog catalog;

    @Inject
    IamActionRegistry actionRegistry;

    @Test
    void theIotDataPlanesSigningNamesAreAuthorizedUnderTheirNamespaces() {
        assertEquals("iot", catalog.canonicalCredentialScope("iotdata"));
        assertEquals("iotjobsdata", catalog.canonicalCredentialScope("iot-jobs-data"));
    }

    @Test
    void aSigningNameThatIsNoNamespaceIsAuthorizedUnderItsClientsNamespace() {
        assertEquals("cloudwatch", catalog.canonicalCredentialScope("monitoring"));
        assertEquals("sso", catalog.canonicalCredentialScope("awsssoportal"));
        assertEquals("tag", catalog.canonicalCredentialScope("tagging"));
        assertEquals("cloudformation", catalog.canonicalCredentialScope("cloudcontrolapi"));
    }

    @Test
    void anEndpointPrefixOrClientNameThatIsNoNamespaceIsAuthorizedUnderItsClientsNamespace() {
        // EventBridge V2 signs events but is routed under its endpoint prefix, eventsv2; the Payment Cryptography
        // data plane's client is payment-cryptography-data.
        assertEquals("events", catalog.canonicalCredentialScope("eventsv2"));
        assertEquals("payment-cryptography", catalog.canonicalCredentialScope("payment-cryptography-data"));
    }

    @Test
    void aNamespaceIsNeverMoved() {
        // S3 signs a directory bucket's requests s3express, an IAM namespace of its own.
        for (String namespace : List.of("s3express", "s3", "ses", "bedrock", "logs", "dynamodb", "iot")) {
            assertEquals(namespace, catalog.canonicalCredentialScope(namespace));
        }
    }

    @Test
    void aNameTheReferenceDoesNotKnowIsLeftAlone() {
        assertEquals("no-such-service", catalog.canonicalCredentialScope("no-such-service"));
    }

    @Test
    void everyScopeTheCatalogMovesIsMovedFromANameThatIsNoNamespaceOntoOne() {
        catalog.all().stream()
                .flatMap(descriptor -> descriptor.credentialScopes().stream())
                .distinct()
                .filter(scope -> !scope.equals(catalog.canonicalCredentialScope(scope)))
                .forEach(scope -> {
                    assertFalse(AwsServiceNamespaces.isPublished(scope), scope + " is a namespace, yet moved");
                    assertTrue(AwsServiceNamespaces.isPublished(catalog.canonicalCredentialScope(scope)),
                            scope + " is moved onto " + catalog.canonicalCredentialScope(scope) + ", no namespace");
                });
    }

    @Test
    void anIotDataPlaneRouteResolvesAsItsIotActionUnderTheNamespaceOnly() {
        ContainerRequestContext publish = request("POST", "/topics/sensors");

        assertEquals("iot:Publish", actionRegistry.resolve(catalog.canonicalCredentialScope("iotdata"), publish));
        assertNull(actionRegistry.resolve("iotdata", publish));
    }

    @Test
    void theJobsDataPlanesRouteResolvesAsItsOwnActionAndTheControlPlanesAsIots() {
        ContainerRequestContext describe = request("GET", "/things/sensor-1/jobs/job-1");

        assertEquals("iotjobsdata:DescribeJobExecution",
                actionRegistry.resolve(catalog.canonicalCredentialScope("iot-jobs-data"), describe));
        assertEquals("iot:DescribeJobExecution", actionRegistry.resolve("iot", describe));
    }

    /**
     * The Jobs data plane's StartCommandExecution is {@code iot:StartCommandExecution} (the Service Authorization
     * Reference's IoT Jobs DataPlane page maps the operation to that action): its route stays the jobs plane's, while
     * the operation is iot's, whose request resources are the command and the thing its request names.
     */
    @Test
    void theJobsDataPlanesStartCommandExecutionIsIotsOperationOnItsOwnRoute() {
        ContainerRequestContext start = request("POST", "/command-executions");

        assertEquals("iot:StartCommandExecution", actionRegistry.resolve("iotjobsdata", start));
        assertEquals("iot:StartCommandExecution",
                actionRegistry.operationForRoute("iotjobsdata", "iot:StartCommandExecution", start));
        assertEquals("iot-jobs-data", IamActionRegistry.routeMembers("iot:StartCommandExecution", start).model());
        assertTrue(RequestResources.reads("iot:StartCommandExecution"));
        // Signed for the control plane, the same request lists command executions.
        assertEquals("iot:ListCommandExecutions", actionRegistry.resolve("iot", start));
    }

    private static ContainerRequestContext request(String method, String path) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn(path);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:4566" + path));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost:4566/"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getMethod()).thenReturn(method);
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getHeaderString("X-Amz-Target")).thenReturn(null);
        return ctx;
    }
}
