package io.floci.aws.services.lambda.launcher.kubernetes;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class LambdaPodSpecFactoryTest {

    @Mock
    EmulatorConfig config;
    private LambdaPodSpecFactory factory;

    private EmulatorConfig.LambdaServiceConfig.KubernetesExecutor kubernetes;
    private EmulatorConfig.TlsConfig tls;

    @BeforeEach
    void setUp() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        kubernetes = mock(EmulatorConfig.LambdaServiceConfig.KubernetesExecutor.class);
        tls = mock(EmulatorConfig.TlsConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.kubernetes()).thenReturn(kubernetes);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(false);
        when(kubernetes.initImage()).thenReturn("busybox:1.36");
        when(kubernetes.labels()).thenReturn(Optional.empty());
        when(kubernetes.nodeSelector()).thenReturn(Optional.empty());
        when(kubernetes.tolerations()).thenReturn(Optional.empty());
        factory = new LambdaPodSpecFactory(config);
    }

    private JsonNode buildZipPod() {
        return factory.buildPod("floci-lambda-my-fn-abc12345", "my-fn",
                "public.ecr.aws/lambda/python:3.12",
                List.of("AWS_LAMBDA_RUNTIME_API=10.0.0.5:9200", "_HANDLER=index.handler"),
                "http://10.0.0.5:4566/awslambda-us-east-1-tasks/snapshots/000000000000/my-fn",
                List.of(), false, "index.handler", null, 256, Optional.empty());
    }

    private static JsonNode spec(JsonNode pod) {
        return pod.path("spec");
    }

    private static List<JsonNode> elements(JsonNode array) {
        ArrayList<JsonNode> list = new ArrayList<>();
        array.forEach(list::add);
        return list;
    }

    private static List<String> texts(JsonNode array) {
        return elements(array).stream().map(JsonNode::asString).toList();
    }

    private static Map<String, String> stringMap(JsonNode object) {
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        object.properties().iterator().forEachRemaining(entry -> map.put(entry.getKey(), entry.getValue().asString()));
        return map;
    }

    @Test
    void zipFunctionPodHasInitContainerTaskVolumeAndEnv() {
        JsonNode spec = spec(buildZipPod());

        assertThat(spec.path("restartPolicy").asString()).isEqualTo("Never");
        assertThat(spec.path("terminationGracePeriodSeconds").asLong()).isEqualTo(5L);
        List<JsonNode> initContainers = elements(spec.path("initContainers"));
        assertThat(initContainers).hasSize(1);

        JsonNode init = initContainers.getFirst();
        assertThat(init.path("image").asString()).isEqualTo("busybox:1.36");
        assertThat(texts(init.path("command")).get(2))
                .contains("wget -q -O /tmp/code.zip")
                .contains("unzip -oq /tmp/code.zip -d /var/task")
                .doesNotContain("--no-check-certificate");
        assertThat(elements(init.path("volumeMounts")))
                .extracting(n -> n.path("name").asString(), n -> n.path("mountPath").asString())
                .containsExactly(tuple("task", "/var/task"));

        JsonNode runtime = elements(spec.path("containers")).getFirst();
        assertThat(runtime.path("name").asString()).isEqualTo("runtime");
        assertThat(texts(runtime.path("args"))).containsExactly("index.handler");
        assertThat(runtime.path("resources").path("limits").path("memory").asString()).isEqualTo("256Mi");
        assertThat(runtime.path("resources").path("requests").path("memory").asString()).isEqualTo("256Mi");
        assertThat(elements(runtime.path("volumeMounts")))
                .extracting(n -> n.path("name").asString(), n -> n.path("mountPath").asString())
                .contains(tuple("task", "/var/task"));
        assertThat(elements(runtime.path("env")))
                .extracting(n -> n.path("name").asString(), n -> n.path("value").asString())
                .contains(tuple("AWS_LAMBDA_RUNTIME_API", "10.0.0.5:9200"));

        assertThat(elements(spec.path("volumes"))).extracting(n -> n.path("name").asString())
                .containsExactly("task");
    }

    @Test
    void standardLabelsAreApplied() {
        Map<String, String> labels = stringMap(buildZipPod().path("metadata").path("labels"));
        assertThat(labels)
                .containsEntry("app.kubernetes.io/managed-by", "floci")
                .containsEntry("floci.io/service", "lambda")
                .containsEntry("floci.io/function-name", "my-fn");
    }

    @Test
    void userLabelsAreParsedAndApplied() {
        when(kubernetes.labels()).thenReturn(Optional.of(
                List.of("team=platform", "floci.io/env=ci", "empty-ok=")));
        Map<String, String> labels = stringMap(buildZipPod().path("metadata").path("labels"));
        assertThat(labels)
                .containsEntry("team", "platform")
                .containsEntry("floci.io/env", "ci")
                .containsEntry("empty-ok", "");
    }

    @Test
    void invalidUserLabelsAreDroppedNotSanitized() {
        // '=' in a value and spaces in a key are rejected by the API server, so
        // such entries must never reach the pod spec.
        when(kubernetes.labels()).thenReturn(Optional.of(
                List.of("malformed", "a=b=c", "bad key=x", "team=platform")));
        Map<String, String> labels = stringMap(buildZipPod().path("metadata").path("labels"));
        assertThat(labels)
                .containsEntry("team", "platform")
                .doesNotContainKeys("malformed", "a", "bad key");
    }

    @Test
    void podHasNoNodeSelectorOrTolerationsByDefault() {
        JsonNode spec = spec(buildZipPod());
        assertThat(spec.has("nodeSelector")).isFalse();
        assertThat(spec.has("tolerations")).isFalse();
    }

    @Test
    void nodeSelectorIsParsed() {
        when(kubernetes.nodeSelector()).thenReturn(Optional.of(
                List.of("workload-type=backend", " kubernetes.io/arch = amd64 ")));
        assertThat(stringMap(spec(buildZipPod()).path("nodeSelector")))
                .containsExactly(Map.entry("workload-type", "backend"),
                        Map.entry("kubernetes.io/arch", "amd64"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad key=x", "a=b=c", "Kubernetes.io/arch=amd64", "=x", "no-equals"})
    void invalidNodeSelectorEntryFailsTheColdStart(String invalid) {
        // Dropping a selector term would widen where the pod may run, so it fails instead.
        when(kubernetes.nodeSelector()).thenReturn(Optional.of(List.of("workload-type=backend", invalid)));
        assertThatThrownBy(this::buildZipPod)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'" + invalid + "'")
                .hasMessageContaining("FLOCI_SERVICES_LAMBDA_KUBERNETES_NODE_SELECTOR");
    }

    @Test
    void repeatedNodeSelectorKeyKeepsTheLastValue() {
        when(kubernetes.nodeSelector()).thenReturn(Optional.of(
                List.of("workload-type=backend", "workload-type=gpu")));
        assertThat(stringMap(spec(buildZipPod()).path("nodeSelector")))
                .containsExactly(Map.entry("workload-type", "gpu"));
    }

    @Test
    void labelKeyPrefixIsLimitedTo253Characters() {
        String longestPrefix = "a".repeat(253);
        String overlongPrefix = "a".repeat(254);
        when(kubernetes.labels()).thenReturn(Optional.of(
                List.of(longestPrefix + "/ok=x", overlongPrefix + "/too-long=x")));
        when(kubernetes.tolerations()).thenReturn(Optional.of(
                List.of(longestPrefix + "/ok:NoSchedule", overlongPrefix + "/too-long:NoSchedule")));
        JsonNode pod = buildZipPod();
        assertThat(stringMap(pod.path("metadata").path("labels")))
                .containsKey(longestPrefix + "/ok")
                .doesNotContainKey(overlongPrefix + "/too-long");
        assertThat(elements(spec(pod).path("tolerations")))
                .extracting(n -> n.path("key").asString())
                .containsExactly(longestPrefix + "/ok");
    }

    @Test
    void nodeSelectorKeyWithOverlongPrefixFailsTheColdStart() {
        String entry = "a".repeat(254) + "/too-long=x";
        when(kubernetes.nodeSelector()).thenReturn(Optional.of(List.of(entry)));
        assertThatThrownBy(this::buildZipPod)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'" + entry + "'");
    }

    @Test
    void tolerationsAreWrittenAsTheToleratedTaint() {
        when(kubernetes.tolerations()).thenReturn(Optional.of(
                List.of("workload-type=backend:NoSchedule", "dedicated:NoExecute", "example.com/spot")));
        assertThat(elements(spec(buildZipPod()).path("tolerations")))
                .extracting(n -> n.path("key").asString(), n -> n.path("operator").asString(),
                        n -> n.path("value").asString(null), n -> n.path("effect").asString(null))
                .containsExactly(
                        tuple("workload-type", "Equal", "backend", "NoSchedule"),
                        tuple("dedicated", "Exists", null, "NoExecute"),
                        tuple("example.com/spot", "Exists", null, null));
    }

    @Test
    void invalidTolerationsAreDropped() {
        // The API server rejects an unknown effect or a key with spaces, so such
        // entries must never reach the pod spec.
        when(kubernetes.tolerations()).thenReturn(Optional.of(
                List.of("a=b:Sometimes", "bad key:NoSchedule", "=x:NoSchedule", "team=a=b", "spot:NoSchedule")));
        assertThat(elements(spec(buildZipPod()).path("tolerations")))
                .extracting(n -> n.path("key").asString())
                .containsExactly("spot");
    }

    @Test
    void layersAreDownloadedInOrderIntoOpt() {
        ObjectNode pod = factory.buildPod("floci-lambda-my-fn-abc12345", "my-fn",
                "public.ecr.aws/lambda/nodejs:20",
                List.of(),
                "http://10.0.0.5:4566/awslambda-us-east-1-tasks/snapshots/000000000000/my-fn",
                List.of("http://10.0.0.5:4566/b/layers/1", "http://10.0.0.5:4566/b/layers/2"),
                false, "index.handler", null, 128, Optional.empty());

        JsonNode spec = spec(pod);
        assertThat(elements(spec.path("volumes"))).extracting(n -> n.path("name").asString()).contains("opt");
        assertThat(elements(elements(spec.path("containers")).getFirst().path("volumeMounts")))
                .extracting(n -> n.path("name").asString(), n -> n.path("mountPath").asString())
                .contains(tuple("opt", "/opt"));
        JsonNode init = elements(spec.path("initContainers")).getFirst();
        assertThat(elements(init.path("volumeMounts")))
                .extracting(n -> n.path("name").asString(), n -> n.path("mountPath").asString())
                .contains(tuple("opt", "/opt"));

        assertThat(texts(init.path("command")).get(2))
                .contains("unzip -oq /tmp/layer0.zip -d /opt")
                .containsSubsequence(
                        "wget -q -O /tmp/layer0.zip 'http://10.0.0.5:4566/b/layers/1'",
                        "wget -q -O /tmp/layer1.zip 'http://10.0.0.5:4566/b/layers/2'");
    }

    @Test
    void providedRuntimeInstallsDelegateIntoVarRuntime() {
        // The provided.* entrypoint execs /var/runtime/bootstrap with no /var/task
        // fallback, so the init container installs a delegate and restores exec bits.
        ObjectNode pod = factory.buildPod("floci-lambda-custom-abc12345", "custom",
                "public.ecr.aws/lambda/provided:al2023",
                List.of(),
                "http://10.0.0.5:4566/awslambda-us-east-1-tasks/snapshots/000000000000/custom",
                List.of("http://10.0.0.5:4566/b/layers/1"), true, "bootstrap", null, 128, Optional.empty());

        JsonNode spec = spec(pod);
        assertThat(elements(spec.path("volumes"))).extracting(n -> n.path("name").asString()).contains("runtime");
        assertThat(elements(elements(spec.path("containers")).getFirst().path("volumeMounts")))
                .extracting(n -> n.path("name").asString(), n -> n.path("mountPath").asString())
                .containsExactly(tuple("task", "/var/task"), tuple("opt", "/opt"), tuple("runtime", "/var/runtime"));
        JsonNode init = elements(spec.path("initContainers")).getFirst();
        assertThat(elements(init.path("volumeMounts")))
                .extracting(n -> n.path("name").asString(), n -> n.path("mountPath").asString())
                .containsExactly(tuple("task", "/var/task"), tuple("opt", "/opt"), tuple("runtime", "/var/runtime"));
        assertThat(texts(init.path("command")).get(2))
                .contains("exec /var/task/bootstrap \"$@\"")
                .contains("exec /opt/bootstrap \"$@\"")
                .contains("chmod +x /var/task/bootstrap")
                .contains("chmod +x /opt/bootstrap")
                .contains("chmod +x /var/runtime/bootstrap");
    }

    @Test
    void nonProvidedRuntimeDoesNotMaskVarRuntime() {
        // Masking /var/runtime on a normal runtime would delete the runtime interface client.
        assertThat(elements(spec(buildZipPod()).path("volumes")))
                .extracting(n -> n.path("name").asString())
                .doesNotContain("runtime");
    }

    @Test
    void managedLabelsCannotBeOverriddenByUserLabels() {
        when(kubernetes.labels()).thenReturn(Optional.of(
                List.of("app.kubernetes.io/managed-by=evil", "floci.io/service=other")));
        Map<String, String> labels = stringMap(buildZipPod().path("metadata").path("labels"));
        assertThat(labels)
                .containsEntry("app.kubernetes.io/managed-by", "floci")
                .containsEntry("floci.io/service", "lambda");
    }

    @Test
    void dollarSignsInEnvValuesAreEscapedForKubernetesExpansion() {
        ObjectNode pod = factory.buildPod("floci-lambda-my-fn-abc12345", "my-fn",
                "public.ecr.aws/lambda/python:3.12",
                List.of("SECRET=pa$$word", "TEMPLATE=$(HOME)/x"),
                "http://10.0.0.5:4566/b/k", List.of(), false, "h", null, 128, Optional.empty());
        assertThat(elements(elements(spec(pod).path("containers")).getFirst().path("env")))
                .extracting(n -> n.path("name").asString(), n -> n.path("value").asString())
                .contains(
                        tuple("SECRET", "pa$$$$word"),
                        tuple("TEMPLATE", "$$(HOME)/x"));
    }

    @Test
    void tlsMountsTheCaBundleAndStillDownloadsWithPlainWget() {
        // Downloads stay plain HTTP even in TLS mode (busybox wget cannot TLS-handshake
        // with Floci); the CA bundle mount is for HTTPS calls made from inside the function.
        when(tls.enabled()).thenReturn(true);
        ObjectNode pod = factory.buildPod("floci-lambda-my-fn-abc12345", "my-fn",
                "public.ecr.aws/lambda/python:3.12",
                List.of(),
                "http://10.0.0.5:4566/awslambda-us-east-1-tasks/snapshots/000000000000/my-fn",
                List.of(), false, "index.handler", null, 128,
                Optional.of(KubernetesPodLauncher.CA_CONFIG_MAP_NAME));

        JsonNode spec = spec(pod);
        assertThat(elements(spec.path("volumes"))).anySatisfy(volume -> {
            assertThat(volume.path("name").asString()).isEqualTo("floci-ca");
            assertThat(volume.path("configMap").path("name").asString())
                    .isEqualTo(KubernetesPodLauncher.CA_CONFIG_MAP_NAME);
        });
        assertThat(elements(elements(spec.path("containers")).getFirst().path("volumeMounts")))
                .anySatisfy(volumeMount -> {
                    assertThat(volumeMount.path("name").asString()).isEqualTo("floci-ca");
                    assertThat(volumeMount.path("mountPath").asString()).isEqualTo("/etc/floci-ca-bundle.pem");
                    assertThat(volumeMount.path("subPath").asString())
                            .isEqualTo(KubernetesPodLauncher.CA_CONFIG_MAP_KEY);
                });
        assertThat(texts(elements(spec.path("initContainers")).getFirst().path("command")).get(2))
                .contains("wget -q")
                .doesNotContain("--no-check-certificate");
    }

    @Test
    void dollarSignsInCommandAndArgsAreEscapedForKubernetesExpansion() {
        ObjectNode pod = factory.buildPod("floci-lambda-img-abc12345", "img",
                "123456789012.dkr.ecr.us-east-1.amazonaws.com/my-image:latest",
                List.of(), null, List.of(), false, null,
                new LambdaPodSpecFactory.ImageConfig(
                        List.of("/entry.sh"), List.of("run('$(AWS_REGION)')", "pa$$word"), "/work"),
                512, Optional.empty());
        assertThat(texts(elements(spec(pod).path("containers")).getFirst().path("args")))
                .containsExactly("run('$$(AWS_REGION)')", "pa$$$$word");
    }

    @Test
    void imagePackageTypeHasNoInitContainerAndMapsImageConfig() {
        ObjectNode pod = factory.buildPod("floci-lambda-img-abc12345", "img",
                "123456789012.dkr.ecr.us-east-1.amazonaws.com/my-image:latest",
                List.of(), null, List.of(), false, null,
                new LambdaPodSpecFactory.ImageConfig(
                        List.of("/entry.sh"), List.of("arg1", "arg2"), "/work"),
                512, Optional.empty());

        JsonNode spec = spec(pod);
        assertThat(elements(spec.path("initContainers"))).isEmpty();
        assertThat(elements(spec.path("volumes"))).isEmpty();

        JsonNode runtime = elements(spec.path("containers")).getFirst();
        assertThat(texts(runtime.path("command"))).containsExactly("/entry.sh");
        assertThat(texts(runtime.path("args"))).containsExactly("arg1", "arg2");
        assertThat(runtime.path("workingDir").asString()).isEqualTo("/work");
    }

    @Test
    void envEntriesSplitOnFirstEquals() {
        ObjectNode pod = factory.buildPod("floci-lambda-my-fn-abc12345", "my-fn",
                "public.ecr.aws/lambda/python:3.12",
                List.of("KEY=a=b", "EMPTY="),
                "http://10.0.0.5:4566/b/k", List.of(), false, "h", null, 128, Optional.empty());
        assertThat(elements(elements(spec(pod).path("containers")).getFirst().path("env")))
                .extracting(n -> n.path("name").asString(), n -> n.path("value").asString())
                .contains(
                        tuple("KEY", "a=b"),
                        tuple("EMPTY", ""));
    }

    @Test
    void envEntriesWithEmptyNamesAreDropped() {
        // The API server rejects a pod whose env var has an empty name.
        ObjectNode pod = factory.buildPod("floci-lambda-my-fn-abc12345", "my-fn",
                "public.ecr.aws/lambda/python:3.12",
                List.of("=oops", "KEY=1"),
                "http://10.0.0.5:4566/b/k", List.of(), false, "h", null, 128, Optional.empty());
        assertThat(elements(elements(spec(pod).path("containers")).getFirst().path("env")))
                .extracting(n -> n.path("name").asString())
                .containsExactly("KEY");
    }

    @Test
    void podNameIsDnsSafeAndClamped() {
        String name = LambdaPodSpecFactory.podName("My_Function.With.Dots", "abc12345");
        assertThat(name).isEqualTo("floci-lambda-my-function-with-dots-abc12345");
        assertThat(name).hasSizeLessThanOrEqualTo(63);

        String longName = LambdaPodSpecFactory.podName("a".repeat(100), "abc12345");
        assertThat(longName)
                .hasSizeLessThanOrEqualTo(63)
                .endsWith("-abc12345")
                .matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?");

        assertThat(LambdaPodSpecFactory.podName("_foo", "abc12345"))
                .isEqualTo("floci-lambda-foo-abc12345");
        assertThat(LambdaPodSpecFactory.podName("___", "abc12345"))
                .isEqualTo("floci-lambda-fn-abc12345");
    }

    @Test
    void labelValueSanitization() {
        assertThat(LambdaPodSpecFactory.sanitizeLabelValue("fn:name")).isEqualTo("fn-name");
        assertThat(LambdaPodSpecFactory.sanitizeLabelValue("-fn-")).isEqualTo("fn");
        assertThat(LambdaPodSpecFactory.sanitizeLabelValue("x".repeat(100))).hasSizeLessThanOrEqualTo(63);
    }
}
