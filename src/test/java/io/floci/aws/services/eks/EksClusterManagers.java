package io.floci.aws.services.eks;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.storage.StorageBackend;
import org.mockito.Mockito;

import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Cluster managers for tests that leave some collaborators out. Each one left out is null, the
 * archive retry backoff is the default, and the Floci endpoint is {@link EksTestEndpoints#dockerHostEndpoint()}.
 */
final class EksClusterManagers {

    private EksClusterManagers() {
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, null, null, null, null);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer, null, null, null);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksOidcService oidcService) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer, oidcService, null, null);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksOidcService oidcService,
                                    FlociCertificateAuthority certificateAuthority) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer, oidcService,
                certificateAuthority, null);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksOidcService oidcService,
                                    ContainerLogStreamer logStreamer) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer, oidcService,
                null, logStreamer);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksOidcService oidcService,
                                    FlociCertificateAuthority certificateAuthority,
                                    ContainerLogStreamer logStreamer) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer,
                oidcService, certificateAuthority, logStreamer, (StorageBackend<String, Nodegroup>) null);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksOidcService oidcService,
                                    FlociCertificateAuthority certificateAuthority,
                                    ContainerLogStreamer logStreamer,
                                    StorageBackend<String, Nodegroup> nodeGroupStorage) {
        return create(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer,
                oidcService, certificateAuthority, logStreamer, nodeGroupStorage,
                RetryingTarCopier.DEFAULT_BACKOFF_MS);
    }

    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksOidcService oidcService,
                                    FlociCertificateAuthority certificateAuthority,
                                    ContainerLogStreamer logStreamer,
                                    StorageBackend<String, Nodegroup> nodeGroupStorage,
                                    long archiveRetryBackoffMillis) {
        return new EksClusterManager(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer,
                oidcService, certificateAuthority, logStreamer, nodeGroupStorage,
                archiveRetryBackoffMillis, new Ec2ImageCatalog(), EksTestEndpoints.dockerHostEndpoint());
    }

    /** As the factory above with a metadata server; with the block storage driver's credentials store. */
    static EksClusterManager create(ContainerBuilder containerBuilder,
                                    ContainerLifecycleManager lifecycleManager,
                                    ContainerDetector containerDetector,
                                    PortAllocator portAllocator,
                                    DockerHostResolver dockerHostResolver,
                                    EcrRegistryManager ecrRegistryManager,
                                    EmulatorConfig config,
                                    RegionResolver regionResolver,
                                    Ec2MetadataServer metadataServer,
                                    EksBlockStorageCredentials blockStorageCredentials) {
        return new EksClusterManager(containerBuilder, lifecycleManager, containerDetector, portAllocator,
                dockerHostResolver, ecrRegistryManager, config, regionResolver, metadataServer,
                null, null, null, null, RetryingTarCopier.DEFAULT_BACKOFF_MS, new Ec2ImageCatalog(),
                EksTestEndpoints.dockerHostEndpoint(), blockStorageCredentials, null);
    }

    /**
     * A spied cluster manager on mocks whose cluster starts in the container {@code containerId}, with the mocks a
     * test stubs further: the EKS config has the default image, the API server port range, no Docker network, host
     * endpoints and VPC route programming on; the Docker client answers with deep stubs.
     */
    record Mocked(EksClusterManager manager, EmulatorConfig config, EmulatorConfig.EksServiceConfig eks,
                  ContainerBuilder containerBuilder, ContainerLifecycleManager lifecycleManager,
                  PortAllocator portAllocator, DockerClient dockerClient) {
    }

    static Mocked mocked(String containerId, DockerHostResolver dockerHostResolver) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.EksServiceConfig eks = mock(EmulatorConfig.EksServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(config.storage()).thenReturn(mock(EmulatorConfig.StorageConfig.class));
        when(services.eks()).thenReturn(eks);
        when(eks.defaultImage()).thenReturn("rancher/k3s:v1.30.0-k3s1");
        when(eks.apiServerBasePort()).thenReturn(6440);
        when(eks.apiServerMaxPort()).thenReturn(6499);
        when(eks.dockerNetwork()).thenReturn(Optional.empty());
        when(eks.endpointMode()).thenReturn("host");
        when(eks.vpcRouteProgramming()).thenReturn(true);

        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));
        PortAllocator portAllocator = mock(PortAllocator.class);
        when(portAllocator.allocate(6440, 6499)).thenReturn(6443);
        DockerClient dockerClient = mock(DockerClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(lifecycleManager.create(any())).thenReturn(containerId);
        when(lifecycleManager.startCreated(any(), any())).thenReturn(new ContainerInfo(containerId, Map.of()));

        EksClusterManager manager = Mockito.spy(create(containerBuilder, lifecycleManager,
                mock(ContainerDetector.class), portAllocator, dockerHostResolver, mock(EcrRegistryManager.class),
                config, mock(RegionResolver.class)));
        return new Mocked(manager, config, eks, containerBuilder, lifecycleManager, portAllocator, dockerClient);
    }
}
