package io.floci.aws.services.cloudformation;

import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A stack operation acts for the IAM user or role whose request started it, as CloudFormation does ("By default,
 * CloudFormation uses a temporary session that it generates from your user credentials for stack operations"), so an
 * EKS cluster it creates, in the stack or in a nested one, has that caller for its creator.
 */
class CloudFormationStackCallerTest {

    private static final String REGION = "us-east-1";
    private static final String DEPLOYER = "arn:aws:iam::000000000000:role/deployer";
    private static final String CLUSTER = """
            Resources:
              Cluster:
                Type: AWS::EKS::Cluster
                Properties: {Name: %s, RoleArn: 'arn:aws:iam::000000000000:role/eks'}
            """;

    private final EksService eks = mock(EksService.class);
    private final S3Service s3 = mock(S3Service.class);
    private final CloudFormationService service = CloudFormationServiceFixture.create(
            CfnProvisionerFixture.builder().eks(eks).s3(s3).waitConditionSignals(new WaitConditionSignals()).build(),
            s3, Clock.systemUTC(), new InMemoryStorageFactory("000000000000"));

    @BeforeEach
    void createdClusters() {
        when(eks.createClusterFor(any(CreateClusterRequest.class), any())).thenAnswer(call -> {
            CreateClusterRequest request = call.getArgument(0);
            Cluster cluster = new Cluster();
            cluster.setName(request.getName());
            cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/" + request.getName());
            return cluster;
        });
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    // Catches: a cluster a stack creates recorded with no creator, as the stack's work runs after its request, which
    // leaves the caller without the access entry EKS gives a cluster's creator.
    @Test
    void aClusterTheStackCreatesHasTheOperationsCallerForItsCreator() throws Exception {
        service.createChangeSet("caller", "create", "CREATE", CLUSTER.formatted("prod"), null, Map.of(), List.of(),
                Map.of(), REGION);

        service.executeChangeSetWithToken("caller", "create", REGION, null, DEPLOYER, false).get(10, TimeUnit.SECONDS);

        assertEquals("CREATE_COMPLETE", service.describeStacks("caller", REGION).getFirst().getStatus());
        assertEquals(DEPLOYER, service.describeStacks("caller", REGION).getFirst().getCallerPrincipalArn());
        verify(eks).createClusterFor(argThat(request -> "prod".equals(request.getName())), eq(DEPLOYER));
    }

    // Catches: a nested stack's cluster created with no creator, the child having no request of its own.
    @Test
    void aNestedStackActsForItsParentsCaller() throws Exception {
        when(s3.getObject("templates", "child.yaml")).thenReturn(new S3Object("templates", "child.yaml",
                CLUSTER.formatted("nested").getBytes(StandardCharsets.UTF_8), "application/yaml"));
        service.createChangeSet("parent", "create", "CREATE", """
                Resources:
                  Child:
                    Type: AWS::CloudFormation::Stack
                    Properties: {TemplateURL: 'http://localhost/templates/child.yaml'}
                """, null, Map.of(), List.of(), Map.of(), REGION);

        service.executeChangeSetWithToken("parent", "create", REGION, null, DEPLOYER, false).get(10, TimeUnit.SECONDS);

        assertEquals("CREATE_COMPLETE", service.describeStacks("parent", REGION).getFirst().getStatus());
        verify(eks).createClusterFor(argThat(request -> "nested".equals(request.getName())), eq(DEPLOYER));
    }

    @Test
    void anOperationNoUserOrRoleStartedActsForNoCaller() throws Exception {
        service.createChangeSet("internal", "create", "CREATE", CLUSTER.formatted("internal"), null, Map.of(),
                List.of(), Map.of(), REGION);

        service.executeChangeSet("internal", "create", REGION).get(10, TimeUnit.SECONDS);

        assertNull(service.describeStacks("internal", REGION).getFirst().getCallerPrincipalArn());
        verify(eks).createClusterFor(argThat(request -> "internal".equals(request.getName())), isNull());
    }
}
