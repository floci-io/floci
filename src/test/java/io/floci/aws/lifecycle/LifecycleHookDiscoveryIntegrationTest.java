package io.floci.aws.lifecycle;

import io.floci.core.lifecycle.BannerContributor;
import io.floci.core.lifecycle.HttpStartedHook;
import io.floci.core.lifecycle.ShutdownHook;
import io.floci.core.lifecycle.StartupHook;
import io.quarkus.test.junit.QuarkusTest;
import io.smallrye.config.ConfigMapping;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.enterprise.inject.spi.BeanManager;
import jakarta.enterprise.inject.spi.InjectionPoint;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Annotation;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Checks the lifecycle hooks CDI really discovers, which {@code EmulatorLifecycleTest} cannot: it hands the
 * lifecycle mocked {@link Instance}s, so a hook bean that went missing, or one that would create its service ahead
 * of the storage load, would not fail it.
 */
@QuarkusTest
class LifecycleHookDiscoveryIntegrationTest {

    @Inject
    @Any
    Instance<StartupHook> startupHooks;

    @Inject
    @Any
    Instance<ShutdownHook> shutdownHooks;

    @Inject
    @Any
    Instance<HttpStartedHook> httpStartedHooks;

    @Inject
    @Any
    Instance<BannerContributor> bannerContributors;

    @Inject
    BeanManager beanManager;

    @Test
    void discoversEveryStartupHook() {
        assertEquals(sorted(List.of(
                "AppSync schemas",
                "Amazon MQ runtime",
                "CloudWatch metric key index",
                "CodeArtifact root package groups",
                "DMS replication tasks",
                "DocumentDB runtime",
                "DynamoDB Streams pollers",
                "DynamoDB backend",
                "EC2 metadata server",
                "EC2 runtime",
                "ECS runtime",
                "ECS task-role credentials server",
                "ELB runtime",
                "ELBv2 runtime",
                "ElastiCache Memcached runtime",
                "ElastiCache runtime",
                "IAM Identity Center legacy roles",
                "IAM orphaned sessions",
                "Kinesis Analytics runtime",
                "Kinesis pollers",
                "Lambda durable executions",
                "MSK broker relays",
                "MSK runtime",
                "MWAA runtime",
                "MemoryDB runtime",
                "Neptune runtime",
                "OpenSearch runtime",
                "Pipes pollers",
                "PostgreSQL load sampling",
                "RDS integration loads",
                "RDS integration replication",
                "RDS runtime",
                "Redshift zero-ETL consumer",
                "S3 key paths",
                "S3 version history",
                "SQS pollers",
                "SageMaker runtime",
                "Step Functions abandoned executions",
                "Timestream InfluxDB runtime")),
                names(startupHooks, StartupHook::startupHookName));
    }

    @Test
    void discoversEveryShutdownHook() {
        assertEquals(sorted(List.of(
                "Amplify Gen 3 access logs",
                "Application Load Balancer access logs",
                "DocDB container",
                "DynamoDB Streams poller",
                "DynamoDB backend",
                "EC2 metadata server",
                "ECR registry",
                "ECS task-role credentials server",
                "ElastiCache Memcached container",
                "ElastiCache container",
                "ElastiCache proxy",
                "Flink",
                "Floci UI",
                "Kinesis poller",
                "MemoryDB container",
                "MemoryDB proxy",
                "Neptune container",
                "Neptune proxy",
                "OpenSearch runtime",
                "PostgreSQL load sampling",
                "RDS container",
                "RDS instance starts",
                "RDS proxy",
                "RabbitMQ",
                "Redshift zero-ETL consumer",
                "S3 Vectors server access logs",
                "S3 server access logs")),
                names(shutdownHooks, ShutdownHook::shutdownHookName));
    }

    @Test
    void discoversEveryPostHttpHookAndBannerContributor() {
        assertEquals(List.of("EKS clusters"), names(httpStartedHooks, HttpStartedHook::httpStartedHookName));
        assertEquals(List.of("IAM enforcement"), names(bannerContributors, BannerContributor::bannerContributorName));
    }

    /**
     * The lifecycle reads every startup and post-HTTP hook's order before the first step, which creates the hook
     * bean. That creates nothing else only if each of its dependencies arrives as a client proxy (a normal-scoped
     * bean, created on first call), as configuration, or behind a lazy {@link Instance} or {@link Provider}.
     */
    @Test
    void creatingAStartupOrPostHttpHookCreatesNoServiceAheadOfItsStep() {
        List<String> eager = new ArrayList<>();
        for (Class<?> hookType : List.of(StartupHook.class, HttpStartedHook.class)) {
            for (Bean<?> hook : beanManager.getBeans(hookType, Any.Literal.INSTANCE)) {
                for (InjectionPoint point : hook.getInjectionPoints()) {
                    if (!createdLazily(point)) {
                        eager.add(hook.getBeanClass().getSimpleName() + " -> " + point.getType().getTypeName());
                    }
                }
            }
        }
        assertEquals(List.of(), eager, "hook dependencies that are created with the hook rather than at its step");
    }

    private boolean createdLazily(InjectionPoint point) {
        Class<?> raw = rawType(point.getType());
        if (raw == Instance.class || raw == Provider.class || raw.isAnnotationPresent(ConfigMapping.class)) {
            return true;
        }
        Bean<?> dependency = beanManager.resolve(beanManager.getBeans(point.getType(),
                point.getQualifiers().toArray(new Annotation[0])));
        return dependency != null && beanManager.isNormalScope(dependency.getScope());
    }

    private static Class<?> rawType(Type type) {
        if (type instanceof ParameterizedType parameterized) {
            return (Class<?>) parameterized.getRawType();
        }
        return (Class<?>) type;
    }

    private static <T> List<String> names(Instance<T> hooks, Function<T, String> name) {
        return sorted(StreamSupport.stream(hooks.spliterator(), false).map(name).toList());
    }

    private static List<String> sorted(List<String> names) {
        return names.stream().sorted().toList();
    }
}
