package io.floci.aws.services.ssm;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2ImageCatalog;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterStringFilter;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AWS seeds AMI id lookup parameters under {@code /aws/service/} in every account with no
 * setup, and Terraform modules read them unconditionally, so a read of one of the documented
 * names must resolve here too.
 */
class SsmServicePublicAmiParameterTest {

    private static final String REGION = "eu-west-1";
    private static final String AL2023_DEFAULT =
            "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64";
    private static final String AL2023_ARM64_DEFAULT =
            "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64";
    private static final String AL2023_ARM64_MINIMAL =
            "/aws/service/ami-amazon-linux-latest/al2023-ami-minimal-kernel-default-arm64";
    private static final String AL2023_ARM64_KERNEL_6_1 =
            "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-6.1-arm64";
    private static final String AMZN2_DEFAULT =
            "/aws/service/ami-amazon-linux-latest/amzn2-ami-hvm-x86_64-gp2";
    private static final String ECS_AL2023_RECOMMENDED =
            "/aws/service/ecs/optimized-ami/amazon-linux-2023/recommended";

    private SsmService ssmService;

    @BeforeEach
    void setUp() {
        ssmService = new SsmService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                5, new RegionResolver(REGION, "000000000000"), new Ec2ImageCatalog(), null);
    }

    @Test
    void resolvesTheDocumentedAl2023DefaultFromTheImageCatalog() {
        Parameter param = ssmService.getParameter(AL2023_DEFAULT, REGION);

        assertEquals("ami-0abcdef1234567891", param.getValue());
        assertEquals("String", param.getType());
        assertEquals(1, param.getVersion());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + AL2023_DEFAULT, param.getArn());
        assertEquals(Instant.parse("2023-03-15T00:00:00.000Z"), param.getLastModifiedDate());
    }

    @Test
    void resolvesTheDocumentedAl2023Arm64DefaultFromTheImageCatalog() {
        Parameter param = ssmService.getParameter(AL2023_ARM64_DEFAULT, REGION);

        assertEquals("ami-amazonlinux2023-arm64", param.getValue());
        assertEquals("String", param.getType());
        assertEquals(1, param.getVersion());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + AL2023_ARM64_DEFAULT, param.getArn());
        assertEquals(Instant.parse("2023-03-15T00:00:00.000Z"), param.getLastModifiedDate());
    }

    @Test
    void resolvesAllDocumentedAl2023Arm64VariantsFromTheImageCatalog() {
        for (String paramName : List.of(AL2023_ARM64_DEFAULT, AL2023_ARM64_MINIMAL, AL2023_ARM64_KERNEL_6_1)) {
            Parameter param = ssmService.getParameter(paramName, REGION);
            assertEquals("ami-amazonlinux2023-arm64", param.getValue(), paramName);
        }
    }

    @Test
    void resolvesTheDocumentedAmzn2DefaultFromTheImageCatalog() {
        assertEquals("ami-0abcdef1234567890", ssmService.getParameter(AMZN2_DEFAULT, REGION).getValue());
    }

    @Test
    void resolvesEcsOptimizedAl2023ImageIdAndRecommendedMetadata() throws Exception {
        Parameter imageId = ssmService.getParameter(ECS_AL2023_RECOMMENDED + "/image_id", REGION);
        Parameter metadata = ssmService.getParameter(ECS_AL2023_RECOMMENDED, REGION);
        JsonNode value = JacksonConfig.jsonMapper().readTree(metadata.getValue());

        assertEquals("ami-0abcdef1234567891", imageId.getValue());
        assertEquals("String", metadata.getType());
        assertEquals(1, value.path("schema_version").asInt());
        assertEquals(imageId.getValue(), value.path("image_id").asString());
        assertEquals("Amazon Linux 2023", value.path("os").asString());
        assertEquals("al2023-ami-2023.0.20230315.0-kernel-6.1-x86_64", value.path("image_name").asString());
        assertEquals("unknown", value.path("ecs_agent_version").asString());
        assertEquals("unknown", value.path("ecs_runtime_version").asString());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + ECS_AL2023_RECOMMENDED, metadata.getArn());
        List<String> names = ssmService.getParametersByPath(
                "/aws/service/ecs/optimized-ami/amazon-linux-2023", true, REGION)
                .stream().map(Parameter::getName).toList();
        assertEquals(14, names.size());
        assertTrue(names.contains(ECS_AL2023_RECOMMENDED));
        assertTrue(names.contains(ECS_AL2023_RECOMMENDED + "/image_id"));
        assertEquals(2, ssmService.getParameters(
                List.of(ECS_AL2023_RECOMMENDED, ECS_AL2023_RECOMMENDED + "/image_id"), false, REGION).size());
    }

    @Test
    void resolvesEcsOptimizedAl2023SubparametersForBothArchitectures() throws Exception {
        String arm64Recommended =
                "/aws/service/ecs/optimized-ami/amazon-linux-2023/arm64/recommended";
        for (String recommended : List.of(ECS_AL2023_RECOMMENDED, arm64Recommended)) {
            JsonNode metadata = JacksonConfig.jsonMapper().readTree(ssmService.getParameter(recommended, REGION).getValue());
            for (String field : List.of("schema_version", "image_name", "image_id", "os",
                    "ecs_agent_version", "ecs_runtime_version")) {
                Parameter subparameter = ssmService.getParameter(recommended + "/" + field, REGION);
                assertEquals(metadata.path(field).asString(), subparameter.getValue(), subparameter.getName());
            }
            assertEquals(6, ssmService.getParametersByPath(recommended, false, REGION).size());
        }
    }

    @Test
    void resolvesCanonicalUbuntuServerParametersByVersionAndCodename() {
        String base = "/aws/service/canonical/ubuntu/server/";
        for (String release : List.of("24.04", "noble")) {
            assertEquals("ami-ubuntu2404-amd64", ssmService.getParameter(
                    base + release + "/stable/current/amd64/hvm/ebs-gp3/ami-id", REGION).getValue(), release);
            assertEquals("ami-ubuntu2404-arm64", ssmService.getParameter(
                    base + release + "/stable/current/arm64/hvm/ebs-gp3/ami-id", REGION).getValue(), release);
        }
        for (String release : List.of("26.04", "resolute")) {
            assertEquals("ami-ubuntu2604-amd64", ssmService.getParameter(
                    base + release + "/stable/current/amd64/hvm/ebs-gp3/ami-id", REGION).getValue(), release);
            assertEquals("ami-ubuntu2604-arm64", ssmService.getParameter(
                    base + release + "/stable/current/arm64/hvm/ebs-gp3/ami-id", REGION).getValue(), release);
        }
        for (String release : List.of("22.04", "jammy")) {
            assertEquals("ami-ubuntu2204", ssmService.getParameter(
                    base + release + "/stable/current/amd64/hvm/ebs-gp2/ami-id", REGION).getValue(), release);
        }
        for (String release : List.of("20.04", "focal")) {
            assertEquals("ami-0abcdef1234567892", ssmService.getParameter(
                    base + release + "/stable/current/amd64/hvm/ebs-gp2/ami-id", REGION).getValue(), release);
        }
        assertEquals(2, ssmService.getParametersByPath(base + "24.04/stable/current", true, REGION).size());
        // Canonical publishes 24.04 on gp3 only; the gp2 name stays absent rather than aliased.
        assertThrows(AwsException.class, () -> ssmService.getParameter(
                base + "24.04/stable/current/amd64/hvm/ebs-gp2/ami-id", REGION));
    }

    @Test
    void resolvesAPublicParameterByItsArnForAnEcsSecret() {
        String arn = ssmService.getParameter(AL2023_DEFAULT, REGION).getArn();

        assertEquals("ami-0abcdef1234567891", ssmService.getParameter(arn, REGION).getValue());
    }

    @Test
    void getParametersAnswersPublicNamesAlongsideStoredOnes() {
        ssmService.putParameter("/app/ami", "ami-custom", "String", null, false, REGION);

        List<Parameter> params = ssmService.getParameters(
                List.of("/app/ami", AL2023_DEFAULT, "/app/missing"), false, REGION);

        assertEquals(List.of("/app/ami", AL2023_DEFAULT), params.stream().map(Parameter::getName).toList());
    }

    @Test
    void getParametersByPathListsThePublicFamily() {
        List<Parameter> params = ssmService.getParametersByPath(
                "/aws/service/ami-amazon-linux-latest", false, REGION);

        List<String> names = params.stream().map(Parameter::getName).toList();
        assertTrue(names.contains(AL2023_DEFAULT), names.toString());
        assertTrue(names.contains(AL2023_ARM64_DEFAULT), names.toString());
        assertTrue(names.contains(AMZN2_DEFAULT), names.toString());
        assertEquals(9, names.size());
        assertTrue(ssmService.getParametersByPath("/aws/service", false, REGION).isEmpty());
        assertEquals(85, ssmService.getParametersByPath("/aws/service", true, REGION).size());
    }

    @Test
    void appliesPathTypeFiltersToPublicParameters() {
        assertEquals(85, ssmService.getParametersByPath("/aws/service", true,
                List.of(new ParameterStringFilter("Type", null, List.of("String"))), REGION).size());
        assertTrue(ssmService.getParametersByPath("/aws/service", true,
                List.of(new ParameterStringFilter("Type", null, List.of("StringList"))), REGION).isEmpty());
    }

    @Test
    void excludesPublicParametersFromKeyIdFilteredPaths() {
        assertTrue(ssmService.getParametersByPath("/aws/service", true,
                List.of(new ParameterStringFilter("KeyId", null, List.of("alias/aws/ssm"))), REGION).isEmpty());
    }

    @Test
    void excludesPublicParametersFromLabelFilteredPaths() {
        assertTrue(ssmService.getParametersByPath("/aws/service", true,
                List.of(new ParameterStringFilter("Label", null, List.of("release"))), REGION).isEmpty());
    }

    @Test
    void resolvesEksOptimizedAmiParametersAcrossArchitecturesAndVersions() {
        String x86Param = "/aws/service/eks/optimized-ami/1.31/amazon-linux-2023/x86_64/standard/recommended/image_id";
        Parameter x86 = ssmService.getParameter(x86Param, REGION);
        assertEquals("ami-0abcdef1234567891", x86.getValue());
        assertEquals("String", x86.getType());
        assertEquals(1, x86.getVersion());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + x86Param, x86.getArn());

        String arm64Param = "/aws/service/eks/optimized-ami/1.31/amazon-linux-2023/arm64/standard/recommended/image_id";
        Parameter arm64 = ssmService.getParameter(arm64Param, REGION);
        assertEquals("ami-amazonlinux2023-arm64", arm64.getValue());
        assertEquals("String", arm64.getType());
        assertEquals(1, arm64.getVersion());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + arm64Param, arm64.getArn());

        String al2Param132 = "/aws/service/eks/optimized-ami/1.32/amazon-linux-2/recommended/image_id";
        Parameter al2 = ssmService.getParameter(al2Param132, REGION);
        assertEquals("ami-0abcdef1234567890", al2.getValue());
        assertEquals("String", al2.getType());
        assertEquals(1, al2.getVersion());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + al2Param132, al2.getArn());

        String al2023Param136 = "/aws/service/eks/optimized-ami/1.36/amazon-linux-2023/x86_64/standard/recommended/image_id";
        Parameter al2023 = ssmService.getParameter(al2023Param136, REGION);
        assertEquals("ami-0abcdef1234567891", al2023.getValue());
        assertEquals("String", al2023.getType());
        assertEquals(1, al2023.getVersion());
        assertEquals("arn:aws:ssm:eu-west-1::parameter" + al2023Param136, al2023.getArn());

        String al2023Param137 = "/aws/service/eks/optimized-ami/1.37/amazon-linux-2023/x86_64/standard/recommended/image_id";
        assertEquals("ami-0abcdef1234567891", ssmService.getParameter(al2023Param137, REGION).getValue());
    }

    @Test
    void aCustomCatalogReleaseVersionForAKubernetesVersionFlociDoesNotRunIsNotFound(@TempDir Path dir)
            throws IOException {
        String unsupported = "/aws/service/eks/optimized-ami/1.27/amazon-linux-2023/x86_64/standard/recommended/release_version";
        Path catalog = Files.writeString(dir.resolve("catalog.yaml"), """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-custom
                    publicParameterNames:
                      - %s
                    dockerImage: example/base:1
                    name: custom
                    description: Custom image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """.formatted(unsupported));
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        Mockito.when(config.services().ec2().imageCatalogPath()).thenReturn(Optional.of(catalog.toString()));
        SsmService service = new SsmService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                5, new RegionResolver(REGION, "000000000000"), new Ec2ImageCatalog(config), null);

        AwsException ex = assertThrows(AwsException.class, () -> service.getParameter(unsupported, REGION));
        assertEquals("ParameterNotFound", ex.getErrorCode());
        assertEquals(List.of(), service.getParametersByPath("/aws/service", true, REGION));
    }

    @Test
    void unseededEksOptimizedAmiVersionThrowsParameterNotFound() {
        String unseededVersion = "/aws/service/eks/optimized-ami/1.27/amazon-linux-2023/x86_64/standard/recommended/image_id";
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getParameter(unseededVersion, REGION));
        assertEquals("ParameterNotFound", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());

        String al2Deprecated133 = "/aws/service/eks/optimized-ami/1.33/amazon-linux-2/recommended/image_id";
        AwsException exAl2_133 = assertThrows(AwsException.class, () -> ssmService.getParameter(al2Deprecated133, REGION));
        assertEquals("ParameterNotFound", exAl2_133.getErrorCode());
        assertEquals(400, exAl2_133.getHttpStatus());

        String al2Deprecated136 = "/aws/service/eks/optimized-ami/1.36/amazon-linux-2/recommended/image_id";
        AwsException exAl2_136 = assertThrows(AwsException.class, () -> ssmService.getParameter(al2Deprecated136, REGION));
        assertEquals("ParameterNotFound", exAl2_136.getErrorCode());
        assertEquals(400, exAl2_136.getHttpStatus());

        String unseededFutureVersion = "/aws/service/eks/optimized-ami/1.38/amazon-linux-2023/x86_64/standard/recommended/image_id";
        AwsException exFuture = assertThrows(AwsException.class, () -> ssmService.getParameter(unseededFutureVersion, REGION));
        assertEquals("ParameterNotFound", exFuture.getErrorCode());
        assertEquals(400, exFuture.getHttpStatus());

        String unseededArch = "/aws/service/eks/optimized-ami/1.31/amazon-linux-2023/s390x/standard/recommended/image_id";
        AwsException ex2 = assertThrows(AwsException.class, () -> ssmService.getParameter(unseededArch, REGION));
        assertEquals("ParameterNotFound", ex2.getErrorCode());
        assertEquals(400, ex2.getHttpStatus());
    }

    @Test
    void ancestorQueriesFollowTheSamePathRules() {
        List<String> recursive = ssmService.getParametersByPath("/aws", true, REGION)
                .stream().map(Parameter::getName).toList();

        assertTrue(recursive.contains(AL2023_DEFAULT), recursive.toString());
        assertTrue(ssmService.getParametersByPath("/aws", false, REGION).isEmpty());
        assertTrue(ssmService.getParametersByPath("/aws/service", false, REGION).isEmpty());
        assertTrue(ssmService.getParametersByPath("/aws/service", true, REGION)
                .stream().map(Parameter::getName).toList().contains(AMZN2_DEFAULT));
    }

    @Test
    void putParameterRejectsTheReservedPrefixesSoPublicNamesCannotBeShadowed() {
        for (String name : List.of(AL2023_DEFAULT, "/aws/custom", "aws/custom", "/AWS/custom",
                "/ssm/custom", "SSM/x", "/aws", "ssm")) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    ssmService.putParameter(name, "ami-mine", "String", null, true, REGION), name);
            assertEquals("ValidationException", ex.getErrorCode(), name);
            assertEquals(400, ex.getHttpStatus(), name);
        }
        assertEquals("ami-0abcdef1234567891", ssmService.getParameter(AL2023_DEFAULT, REGION).getValue());
        // Only the aws and ssm path segments are reserved. CloudFormation names an
        // AWS::SSM::Parameter after its stack, so a stack called ssm-auto-stack must still work.
        for (String name : List.of("/awesome/param", "awsfoo", "ssm-thing", "ssm-auto-stack-Param-ABC")) {
            assertEquals(1, ssmService.putParameter(name, "ok", "String", null, false, REGION), name);
        }
    }

    @Test
    void publicParametersAreNotTheAccountsOwn() {
        ssmService.getParameter(AL2023_DEFAULT, REGION);

        assertTrue(ssmService.describeParameters(REGION).isEmpty());
        assertThrows(AwsException.class, () -> ssmService.getParameterHistory(AL2023_DEFAULT, REGION));
    }

    @Test
    void anUnknownNameUnderTheSamePrefixStillFails() {
        AwsException ex = assertThrows(AwsException.class, () -> ssmService.getParameter(
                "/aws/service/ami-amazon-linux-latest/no-such-variant-x86_64", REGION));
        assertEquals("ParameterNotFound", ex.getErrorCode());
    }

    @Test
    void anUnrelatedUnknownNameStillFails() {
        AwsException ex = assertThrows(AwsException.class, () ->
                ssmService.getParameter("/app/does-not-exist", REGION));
        assertEquals("ParameterNotFound", ex.getErrorCode());
    }

    @Test
    void withoutACatalogNothingIsSeeded() {
        SsmService bare = new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), 5);

        assertThrows(AwsException.class, () -> bare.getParameter(AL2023_DEFAULT, REGION));
    }
}
