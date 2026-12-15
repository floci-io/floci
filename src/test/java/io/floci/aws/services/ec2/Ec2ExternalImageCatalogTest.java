package io.floci.aws.services.ec2;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Ec2ExternalImageCatalogTest {
    @TempDir
    Path directory;

    @Test
    void externalCatalogSelectsLocalSystemdImageWithoutChangingBundledCatalog() throws Exception {
        Path catalog = directory.resolve("images.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-worker
                    aliases: [ami-worker-alias]
                    dockerImage: example/worker:1
                    name: local-worker
                    description: local worker
                    architecture: arm64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: systemd
                """);
        Ec2ImageCatalog external = new Ec2ImageCatalog(catalog);
        assertEquals("example/worker:1", external.findByIdOrAlias("ami-worker-alias").orElseThrow().dockerImage);
        assertEquals("systemd", external.findByIdOrAlias("ami-local-worker").orElseThrow().guestRuntime);
        assertEquals("example/base:1", external.defaultDockerImage());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-amazonlinux2023").isPresent());
        assertTrue(new Ec2ImageCatalog().findByIdOrAlias("ami-local-worker").isEmpty());
    }

    @Test
    void i386CatalogImageLaunchesOnTheLinux386Platform() throws Exception {
        Path catalog = directory.resolve("i386.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-local-i386
                    dockerImage: i386/alpine:3
                    name: local-i386
                    description: local i386
                    architecture: i386
                    creationDate: 2025-11-05T00:00:00.000Z
                """);
        AmiImageResolver resolver = new AmiImageResolver(new Ec2ImageCatalog(catalog));
        assertEquals("linux/386", resolver.resolveImage("ami-local-i386").dockerPlatform());
    }

    // Catches: an image that boots systemd or runs a kubelet passing as one an unprivileged container can run.
    @Test
    void systemdAndKubeletImagesNeedAPrivilegedInstance() throws Exception {
        Path catalog = directory.resolve("privilege.yaml");
        Files.writeString(catalog, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-systemd
                    aliases: [ami-systemd-alias]
                    dockerImage: example/systemd:1
                    name: systemd
                    description: systemd guest
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    guestRuntime: systemd
                  - imageId: ami-kubelet
                    dockerImage: example/kubelet:1
                    name: kubelet
                    description: kubelet without systemd
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    kubeletRegistersNode: true
                  - imageId: ami-minimal
                    dockerImage: example/minimal:1
                    name: minimal
                    description: minimal guest
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                    kubeletRegistersNode: false
                """);
        AmiImageResolver resolver = new AmiImageResolver(new Ec2ImageCatalog(catalog));

        assertTrue(resolver.needsPrivilegedInstance("ami-systemd"));
        assertTrue(resolver.needsPrivilegedInstance("ami-systemd-alias"));
        assertTrue(resolver.needsPrivilegedInstance("ami-kubelet"));
        assertFalse(resolver.needsPrivilegedInstance("ami-minimal"));
        // An unknown id launches the catalog's minimal default image.
        assertFalse(resolver.needsPrivilegedInstance("ami-0123456789abcdef0"));
        assertFalse(resolver.needsPrivilegedInstance(null));
    }

    @Test
    void kubeletRegistrationIsAnExplicitImageCapability() {
        Ec2ImageCatalog catalog = new Ec2ImageCatalog(Path.of("src/test/resources/ec2/kubelet-image-catalog.yaml"));
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-worker").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.TRUE, catalog.findByIdOrAlias("ami-kubelet-alias").orElseThrow().kubeletRegistersNode);
        assertNull(catalog.findByIdOrAlias("ami-systemd-guest").orElseThrow().kubeletRegistersNode);
        assertEquals(Boolean.FALSE, catalog.findByIdOrAlias("ami-simulated-worker").orElseThrow().kubeletRegistersNode);
        assertTrue(new Ec2ImageCatalog().images().stream().noneMatch(image -> Boolean.TRUE.equals(image.kubeletRegistersNode)));
    }

    @Test
    void missingOrInvalidFileFailsInsteadOfSilentlyUsingBundledImages() throws Exception {
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(directory.resolve("missing.yaml")).images());
        Path invalid = directory.resolve("invalid.yaml");
        Files.writeString(invalid, "images: [not-valid");
        assertThrows(IllegalStateException.class, () -> new Ec2ImageCatalog(invalid).images());
    }

    @Test
    void overlayReplacesKnownEntriesAndAppendsNewOnes() throws Exception {
        Path base = directory.resolve("base.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-built
                    aliases: [ami-built-alias]
                    dockerImage: example/built:1
                    name: built
                    description: built image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                  - imageId: ami-untouched
                    dockerImage: example/untouched:1
                    name: untouched
                    description: untouched image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path overlay = directory.resolve("overlay.yaml");
        Files.writeString(overlay, """
                images:
                  - imageId: ami-built
                    dockerImage: example/local:2
                    name: locally-built
                    description: local rebuild
                    architecture: arm64
                    creationDate: '2026-01-01T00:00:00.000Z'
                  - imageId: ami-added
                    dockerImage: example/added:1
                    name: added
                    description: added image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);

        Ec2ImageCatalog catalog = new Ec2ImageCatalog(base, overlay);

        assertEquals(List.of("ami-built", "ami-untouched", "ami-added"),
                catalog.images().stream().map(image -> image.imageId).toList());
        Ec2ImageCatalog.CatalogImage rebuilt = catalog.findByIdOrAlias("ami-built").orElseThrow();
        assertEquals("example/local:2", rebuilt.dockerImage);
        assertEquals("locally-built", rebuilt.name);
        assertEquals("arm64", rebuilt.architecture);
        assertTrue(catalog.findByIdOrAlias("ami-built-alias").isEmpty(), "a replaced entry loses the base aliases");
        assertEquals("example/added:1", catalog.findByIdOrAlias("ami-added").orElseThrow().dockerImage);
        assertEquals("example/untouched:1", catalog.findByIdOrAlias("ami-untouched").orElseThrow().dockerImage);
        assertEquals("example/base:1", catalog.defaultDockerImage(), "an overlay without a default keeps the base one");
    }

    @Test
    void overlayAddsOneImageToTheBundledCatalogWithoutRecopyingIt() throws Exception {
        Path overlay = directory.resolve("one-image.yaml");
        Files.writeString(overlay, """
                defaultDockerImage: example/default:2
                images:
                  - imageId: ami-mine
                    dockerImage: example/mine:1
                    name: mine
                    description: my image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);

        Ec2ImageCatalog catalog = new Ec2ImageCatalog(null, overlay);

        assertEquals("example/mine:1", catalog.findByIdOrAlias("ami-mine").orElseThrow().dockerImage);
        assertTrue(catalog.findByIdOrAlias("ami-amazonlinux2023").isPresent(), "the bundled entries stay");
        assertEquals("example/default:2", catalog.defaultDockerImage());
    }

    @Test
    void overlayThatCollidesWithTheCatalogItOverlaysFailsOnFirstUse() throws Exception {
        Path base = directory.resolve("colliding-base.yaml");
        Files.writeString(base, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-built
                    aliases: [ami-shared]
                    dockerImage: example/built:1
                    name: built
                    description: built image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path colliding = directory.resolve("colliding.yaml");
        Files.writeString(colliding, """
                images:
                  - imageId: ami-shared
                    dockerImage: example/other:1
                    name: other
                    description: other image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);
        Path incomplete = directory.resolve("incomplete.yaml");
        Files.writeString(incomplete, """
                images:
                  - imageId: ami-without-a-docker-image
                    name: incomplete
                    description: incomplete image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);

        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(base, colliding).images());
        assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(base, incomplete).images());

        Path defaultOnly = directory.resolve("default-only.yaml");
        Files.writeString(defaultOnly, "defaultDockerImage: example/default:9\n");
        assertEquals("example/default:9", new Ec2ImageCatalog(base, defaultOnly).defaultDockerImage());
        assertEquals(1, new Ec2ImageCatalog(base, defaultOnly).images().size());
    }

    @Test
    void idRepeatedWithinOneFileFailsInsteadOfLettingTheMergeChoose() throws Exception {
        Path duplicatedBase = directory.resolve("repeated-base.yaml");
        Files.writeString(duplicatedBase, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-twice
                    dockerImage: example/first:1
                    name: first
                    description: first image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                  - imageId: ami-twice
                    dockerImage: example/second:1
                    name: second
                    description: second image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path cleanBase = directory.resolve("clean-base.yaml");
        Files.writeString(cleanBase, """
                defaultDockerImage: example/base:1
                images:
                  - imageId: ami-clean
                    dockerImage: example/clean:1
                    name: clean
                    description: clean image
                    architecture: x86_64
                    creationDate: '2025-11-05T00:00:00.000Z'
                """);
        Path duplicatedOverlay = directory.resolve("repeated-overlay.yaml");
        Files.writeString(duplicatedOverlay, """
                images:
                  - imageId: ami-added
                    dockerImage: example/first-added:1
                    name: first-added
                    description: first added image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                  - imageId: ami-added
                    dockerImage: example/second-added:1
                    name: second-added
                    description: second added image
                    architecture: x86_64
                    creationDate: '2026-01-01T00:00:00.000Z'
                """);
        Path defaultOnly = directory.resolve("default-only-over-overlay.yaml");
        Files.writeString(defaultOnly, "defaultDockerImage: example/default:9\n");

        IllegalStateException baseError = assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(duplicatedBase, defaultOnly).images());
        assertTrue(baseError.getMessage().contains("ami-twice"), baseError.getMessage());
        IllegalStateException overlayError = assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(cleanBase, duplicatedOverlay).images());
        assertTrue(overlayError.getMessage().contains("ami-added"), overlayError.getMessage());
        assertTrue(assertThrows(IllegalStateException.class,
                () -> new Ec2ImageCatalog(duplicatedBase).images()).getMessage().contains("ami-twice"));
    }
}
