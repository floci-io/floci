package io.floci.aws.services.ec2;

import io.floci.aws.services.eks.EksPodNetworkRouting;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The link-local forward policy lets one rewritten connection through: one whose original destination is the Pod
 * Identity address's port 80, which only an EKS node's forward rewrites. That holds only while no other NAT rule Floci
 * writes rewrites a link-local destination on the way in, where its connections would be forwarded. This pins every
 * place that writes a NAT rewrite, so a new one is looked at before it can widen what the forward policy lets through.
 */
class SecurityGroupForwardRewriteInventoryTest {

    private static final Path MAIN = Path.of("src/main/java");
    /** A NAT rewrite, in nftables or iptables syntax. */
    private static final Pattern REWRITE = Pattern.compile("dnat to |-j DNAT|-j REDIRECT|redirect to ");

    /**
     * The sources that write a NAT rewrite. A new one fails this test until it is added here, once its rewrites are
     * known to be local (an {@code OUTPUT} or {@code output} hook, or a destination the namespace holds) or to leave
     * link-local destinations alone.
     */
    private static final Set<String> REWRITERS = Set.of(
            "io/floci/aws/services/ec2/Ec2MetadataProxy.java",
            "io/floci/aws/services/ecs/container/EcsServiceConnectProxy.java",
            "io/floci/aws/services/eks/EksPodNetworkRouting.java");

    @Test
    void everyNatRewriteFlociWritesIsKnown() throws IOException {
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (Files.readAllLines(file).stream().anyMatch(line -> !comment(line) && REWRITE.matcher(line).find())) {
                    found.add(MAIN.relativize(file).toString().replace('\\', '/'));
                }
            }
        }

        assertEquals(new TreeSet<>(REWRITERS), found);
    }

    /** The instance metadata redirect and Service Connect's aliases rewrite only what the namespace itself sends. */
    @Test
    void theMetadataAndServiceConnectRewritesAreLocal() throws IOException {
        for (String source : List.of("io/floci/aws/services/ec2/Ec2MetadataProxy.java",
                "io/floci/aws/services/ecs/container/EcsServiceConnectProxy.java")) {
            String text = Files.readString(MAIN.resolve(source));
            assertFalse(text.contains("PREROUTING") || text.contains("prerouting"), source);
        }
    }

    /**
     * An EKS node's rewrites of what arrives: the link-local instance metadata address, in the cluster's own node,
     * and the Pod Identity address, which a worker's forward rewrites in its firewall helper's namespace. Each is that
     * address's port 80 over TCP, so the forward policy's exception takes no other link-local connection.
     */
    @Test
    void anEksNodesIncomingRewritesAreTheMetadataAndPodIdentityAddresses() {
        String podIdentity = String.join("\n",
                EksPodNetworkRouting.buildPodIdentityForwardCommand("10.42.0.0/16", "172.17.0.1", 4566));
        String metadata = String.join("\n",
                EksPodNetworkRouting.buildImdsForwardCommand("10.42.0.0/16", true, "172.17.0.1", 9169));

        assertEquals(List.of("-d 169.254.170.23/32 -p tcp --dport 80"), incomingRewrites(podIdentity));
        assertEquals(List.of("-d 169.254.169.254/32 -p tcp --dport 80"), incomingRewrites(metadata));
    }

    /** The match of each {@code PREROUTING} DNAT rule {@code command} adds. */
    private static List<String> incomingRewrites(String command) {
        Matcher rule = Pattern.compile("-I PREROUTING 1 (?:! -i \\S+ )?-s \\S+ (-d \\S+ -p tcp --dport \\d+) -j DNAT")
                .matcher(command);
        return rule.results().map(match -> match.group(1)).toList();
    }

    private static boolean comment(String line) {
        String text = line.strip();
        return text.startsWith("*") || text.startsWith("/*") || text.startsWith("//");
    }
}
