package io.floci.aws.services.lambda.launcher.kubernetes;

import io.floci.aws.core.common.EksTokens;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Mints EKS bearer tokens the way {@code aws eks get-token} does, signed by {@link EksTokens}, for the
 * credentials a kubeconfig's {@code exec} block resolves to, refreshed a minute before the 15 minutes a
 * token is good for, for clock-skew slack.
 *
 * <p>Lets the kubernetes Lambda executor reach a real EKS cluster without shelling out to
 * the AWS CLI or an exec-credential plugin process, keeping {@link KubernetesApiClient}
 * dependency-free (see its class javadoc for why that matters).
 *
 * <p>Only {@code eks get-token --cluster-name <name>} is recognized, as {@code aws eks
 * update-kubeconfig} actually generates it: {@code get-token} need not be the first two
 * arguments (a global {@code --region} always precedes it in a generated kubeconfig, and
 * {@code --output json} follows), so recognition scans for that pair anywhere in the args
 * list rather than requiring it at a fixed position. {@code --role}/{@code --role-arn}
 * (assume-role before minting, in either the subcommand's own long form or the abbreviated
 * form {@code update-kubeconfig --role-arn} actually writes) and {@code aws-iam-authenticator
 * token} are not supported and are rejected explicitly rather than silently mishandled.
 *
 * <p>Credentials are resolved from {@code AWS_ACCESS_KEY_ID}/{@code AWS_SECRET_ACCESS_KEY}/
 * {@code AWS_SESSION_TOKEN}, else the {@code AWS_PROFILE} (default {@code default}) section of
 * the shared credentials file ({@code AWS_SHARED_CREDENTIALS_FILE}, else {@code
 * ~/.aws/credentials}). Unlike plain env-var precedence, an {@code AWS_PROFILE} the kubeconfig
 * exec block's own {@code env} entries name explicitly (how {@code aws eks update-kubeconfig
 * --profile <p>} selects one) is honored ahead of static keys that merely happen to be ambient
 * in Floci's own process; only keys the exec block itself sets take precedence over that
 * profile. The SSO/IMDS/container-credentials/IRSA legs of the SDK's default chain are not
 * implemented.
 */
final class EksTokenMinter {

    /** Re-mint this long before the token's real validity would expire, for clock-skew slack. */
    private static final int REFRESH_MARGIN_SECONDS = 60;

    private EksTokenMinter() {
    }

    /**
     * Returns a caching token supplier if {@code exec} is a recognized {@code aws eks get-token}
     * invocation, or empty if it is some other exec/auth-provider plugin this class does not
     * handle. When the shape is recognized but a required piece (cluster name, region) is
     * missing or unsupported ({@code --role-arn}), throws immediately rather than returning
     * empty, so the caller gets a specific error instead of the generic "exec not supported" one.
     */
    static Optional<Supplier<String>> tokenSupplierIfRecognized(JsonNode exec) {
        if (!isAwsEksGetToken(exec)) {
            return Optional.empty();
        }
        Map<String, String> execEnv = execEnv(exec);
        UnaryOperator<String> env = name -> execEnv.getOrDefault(name, System.getenv(name));
        ExecArgs args = parseArgs(exec, env);
        return Optional.of(new CachingTokenSupplier(args.clusterName(), args.region(), execEnv));
    }

    /**
     * Kubeconfig lets an exec plugin declare extra environment variables under {@code exec.env}
     * (a list of {@code {name, value}} pairs). This is how {@code aws eks update-kubeconfig
     * --profile <p>} propagates the profile it was run with, since the exec plugin would
     * otherwise be a subprocess with no reason to inherit it. We don't spawn a subprocess, but
     * we still need to honor these entries ahead of Floci's own process environment, or a
     * profile-scoped kubeconfig silently resolves the wrong AWS identity.
     */
    private static Map<String, String> execEnv(JsonNode exec) {
        JsonNode envNode = exec.path("env");
        if (!envNode.isArray()) {
            return Map.of();
        }
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        for (JsonNode entry : envNode) {
            String name = JsonNodes.asText(entry.path("name"), null);
            String value = JsonNodes.asText(entry.path("value"), null);
            if (name != null && value != null) {
                result.put(name, value);
            }
        }
        return result;
    }

    static boolean isAwsEksGetToken(JsonNode exec) {
        String command = JsonNodes.asText(exec.path("command"), "");
        if (command.isBlank()) {
            return false;
        }
        Path fileName = Path.of(command).getFileName();
        String commandName = fileName == null ? command : fileName.toString();
        if (!"aws".equals(commandName)) { // partition-literal: kubeconfig exec command
            return false;
        }
        return findSubcommandIndex(exec.path("args")) >= 0;
    }

    /**
     * Finds {@code "eks", "get-token"} as a consecutive pair anywhere in {@code args}, not just
     * at the front. {@code aws eks update-kubeconfig} always generates {@code --region <region>
     * eks get-token --cluster-name <name> --output json}, i.e. a global option ahead of the
     * subcommand (confirmed against the AWS CLI's own {@code update_kubeconfig.py}), so a
     * strictly-positional check would reject every kubeconfig that tool actually produces.
     */
    private static int findSubcommandIndex(JsonNode args) {
        if (!args.isArray()) {
            return -1;
        }
        for (int i = 0; i + 1 < args.size(); i++) {
            if ("eks".equals(JsonNodes.asText(args.get(i))) && "get-token".equals(JsonNodes.asText(args.get(i + 1)))) {
                return i;
            }
        }
        return -1;
    }

    record ExecArgs(String clusterName, String region) {
    }

    /**
     * Assumes {@link #isAwsEksGetToken(JsonNode)} already returned true for {@code exec}.
     * {@code env} is injected (rather than reading {@link System#getenv(String)} directly) so
     * the region fallback is deterministically testable regardless of the host's own environment.
     */
    static ExecArgs parseArgs(JsonNode exec, UnaryOperator<String> env) {
        JsonNode args = exec.path("args");
        int subcommandIndex = findSubcommandIndex(args);
        String clusterName = null;
        String region = null;
        for (int i = 0; i < args.size(); i++) {
            if (i == subcommandIndex || i == subcommandIndex + 1) {
                continue;
            }
            String arg = JsonNodes.asText(args.get(i));
            if (isRoleOption(arg)) {
                throw new IllegalStateException(
                        "kubeconfig exec plugin 'aws eks get-token --role-arn' is not supported: the "
                                + "kubernetes Lambda executor only mints a token for its own resolved "
                                + "credentials, not an assumed role. Point --cluster-name at credentials "
                                + "that already have cluster access.");
            }
            if (("--cluster-name".equals(arg) || "--region".equals(arg)) && i + 1 < args.size()) {
                String value = JsonNodes.asText(args.get(++i));
                if ("--cluster-name".equals(arg)) {
                    clusterName = value;
                } else {
                    region = value;
                }
            }
        }
        if (clusterName == null || clusterName.isBlank()) {
            throw new IllegalStateException(
                    "kubeconfig exec plugin 'aws eks get-token' has no --cluster-name argument");
        }
        if (region == null || region.isBlank()) {
            region = env.apply("AWS_REGION");
        }
        if (region == null || region.isBlank()) {
            region = env.apply("AWS_DEFAULT_REGION");
        }
        if (region == null || region.isBlank()) {
            throw new IllegalStateException(
                    "kubeconfig exec plugin 'aws eks get-token --cluster-name " + clusterName
                            + "' has no region: pass --region, or set AWS_REGION/AWS_DEFAULT_REGION.");
        }
        return new ExecArgs(clusterName, region);
    }

    /**
     * {@code aws eks get-token}'s own flag is {@code --role-arn}, but {@code aws eks
     * update-kubeconfig --role-arn <arn>} writes the abbreviated {@code --role} into the
     * kubeconfig it generates (confirmed against the AWS CLI source). More generally, AWS CLI's
     * argument parser accepts any unambiguous prefix of a long option, and {@code role-arn} is
     * the only {@code get-token} option starting with "role", so {@code --role-a} and
     * {@code --role-ar} are just as valid to a real invocation as {@code --role} itself. Matching
     * only the one abbreviation actually seen in generated output, rather than the full prefix
     * range, would leave the others free to silently mint a token with ambient or profile
     * credentials instead of the requested role: a wrong-identity bug, not a merely
     * unsupported-shape one. So every prefix from {@code --role} through {@code --role-arn},
     * with or without a {@code --flag=value} suffix, is rejected explicitly.
     */
    private static boolean isRoleOption(String arg) {
        String name = arg.split("=", 2)[0];
        return name.length() >= "--role".length() && "--role-arn".startsWith(name);
    }

    private static final class CachingTokenSupplier implements Supplier<String> {
        private final String clusterName;
        private final String region;
        private final Map<String, String> execEnv;
        private String token;
        private Instant expiresAt = Instant.EPOCH;

        private CachingTokenSupplier(String clusterName, String region, Map<String, String> execEnv) {
            this.clusterName = clusterName;
            this.region = region;
            this.execEnv = execEnv;
        }

        @Override
        public synchronized String get() {
            Instant now = Instant.now();
            if (token == null || !now.isBefore(expiresAt.minusSeconds(REFRESH_MARGIN_SECONDS))) {
                token = mint(clusterName, region, execEnv);
                expiresAt = now.plusSeconds(EksTokens.VALIDITY_SECONDS);
            }
            return token;
        }
    }

    private static String mint(String clusterName, String region, Map<String, String> execEnv) {
        return mint(clusterName, region, resolveCredentials(execEnv, System::getenv), Clock.systemUTC());
    }

    /** Package-visible so the signing math is testable with fixed credentials, no env/file I/O. */
    static String mint(String clusterName, String region, AwsCredentials credentials) {
        return mint(clusterName, region, credentials, Clock.systemUTC());
    }

    /**
     * Package-visible so the signing math is testable against a fixed, independently-verifiable
     * timestamp: with a real clock, X-Amz-Date changes every call, so the resulting signature
     * can only ever be checked for shape, never against a hard-coded expected value.
     */
    static String mint(String clusterName, String region, AwsCredentials credentials, Clock clock) {
        return EksTokens.mint(clusterName, region, credentials.accessKeyId(), credentials.secretAccessKey(),
                credentials.sessionToken(), clock.instant());
    }

    record AwsCredentials(String accessKeyId, String secretAccessKey, String sessionToken) {
    }

    /**
     * {@code execEnv} (the kubeconfig exec block's own {@code env} entries, not merged with
     * Floci's process environment) is consulted as a unit before falling back to plain env-var
     * precedence. {@code aws eks update-kubeconfig --profile <p>} selects a profile by writing
     * exactly {@code AWS_PROFILE} into exec.env, a specific instruction for this resolution; if
     * static keys that merely happen to be ambient in Floci's own process were allowed to
     * outrank it (as flat "env vars beat profile" precedence would normally do), a profile-scoped
     * kubeconfig would silently authenticate as the wrong principal instead of failing loudly or
     * using the profile it named.
     */
    static AwsCredentials resolveCredentials(Map<String, String> execEnv, UnaryOperator<String> ambientEnv) {
        UnaryOperator<String> env = name -> execEnv.getOrDefault(name, ambientEnv.apply(name));

        if (hasPairedKeys("exec.env", execEnv.get("AWS_ACCESS_KEY_ID"), execEnv.get("AWS_SECRET_ACCESS_KEY"))) {
            // The session token must come from exec.env too, not the merged (execEnv-or-ambient)
            // lookup: a session token is only valid for the specific access/secret key pair STS
            // issued it alongside, so pairing exec.env's static keys with an unrelated session
            // token that merely happens to be ambient in Floci's own process would sign with a
            // key/token combination STS never issued together, and reject the request.
            return new AwsCredentials(execEnv.get("AWS_ACCESS_KEY_ID"), execEnv.get("AWS_SECRET_ACCESS_KEY"),
                    execEnv.get("AWS_SESSION_TOKEN"));
        }
        if (execEnv.containsKey("AWS_PROFILE")) {
            return resolveFromSharedCredentialsFile(env, execEnv.get("AWS_PROFILE"));
        }

        // execEnv has neither key at this point (the check above already rejected exactly one
        // being present), so these are necessarily ambient-sourced; the session token must be
        // too, for the same reason as the exec.env branch above.
        String accessKeyId = ambientEnv.apply("AWS_ACCESS_KEY_ID");
        String secretAccessKey = ambientEnv.apply("AWS_SECRET_ACCESS_KEY");
        if (hasPairedKeys("the environment", accessKeyId, secretAccessKey)) {
            return new AwsCredentials(accessKeyId, secretAccessKey, ambientEnv.apply("AWS_SESSION_TOKEN"));
        }
        return resolveFromSharedCredentialsFile(env, env.apply("AWS_PROFILE"));
    }

    /**
     * True if both keys are present, false if both are absent, and throws if exactly one is:
     * matching botocore's own env-credential provider, which raises {@code PartialCredentialsError}
     * for a lone access key or secret key rather than treating it as "absent, fall through to the
     * next provider." Silently falling through here (e.g. to a profile named alongside a broken
     * key pair) would mint a token under a different identity than whatever the caller actually
     * intended to supply.
     */
    private static boolean hasPairedKeys(String source, String accessKeyId, String secretAccessKey) {
        boolean hasAccessKeyId = accessKeyId != null && !accessKeyId.isBlank();
        boolean hasSecretAccessKey = secretAccessKey != null && !secretAccessKey.isBlank();
        if (hasAccessKeyId != hasSecretAccessKey) {
            throw new IllegalStateException(
                    "Partial AWS credentials in " + source + ": "
                            + (hasAccessKeyId ? "AWS_ACCESS_KEY_ID is set but AWS_SECRET_ACCESS_KEY is not"
                                    : "AWS_SECRET_ACCESS_KEY is set but AWS_ACCESS_KEY_ID is not")
                            + ". Set both, or neither.");
        }
        return hasAccessKeyId;
    }

    private static AwsCredentials resolveFromSharedCredentialsFile(UnaryOperator<String> env, String profileEnv) {
        String pathValue = env.apply("AWS_SHARED_CREDENTIALS_FILE");
        Path path = (pathValue != null && !pathValue.isBlank())
                ? Path.of(pathValue)
                : Path.of(System.getProperty("user.home"), ".aws", "credentials");
        if (!Files.exists(path)) {
            throw new IllegalStateException(
                    "Could not resolve AWS credentials to mint an EKS token: no AWS_ACCESS_KEY_ID/"
                            + "AWS_SECRET_ACCESS_KEY in the environment and no shared credentials file at "
                            + path + ". Set AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY, or "
                            + "AWS_SHARED_CREDENTIALS_FILE.");
        }
        String profile = (profileEnv == null || profileEnv.isBlank()) ? "default" : profileEnv;
        Map<String, String> section = readIniSection(path, profile);
        String accessKeyId = section.get("aws_access_key_id");
        String secretAccessKey = section.get("aws_secret_access_key");
        if (accessKeyId == null || secretAccessKey == null) {
            throw new IllegalStateException(
                    "AWS credentials profile '" + profile + "' in " + path
                            + " has no aws_access_key_id/aws_secret_access_key");
        }
        return new AwsCredentials(accessKeyId, secretAccessKey, section.get("aws_session_token"));
    }

    private static Map<String, String> readIniSection(Path path, String profile) {
        String target = "[" + profile + "]";
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        try {
            boolean inSection = false;
            for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = raw.strip();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) {
                    continue;
                }
                if (line.startsWith("[") && line.endsWith("]")) {
                    inSection = line.equals(target);
                    continue;
                }
                if (!inSection) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq > 0) {
                    result.put(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Could not read AWS credentials file " + path + ": " + e.getMessage(), e);
        }
        if (result.isEmpty()) {
            throw new IllegalStateException("AWS credentials profile '" + profile + "' not found in " + path);
        }
        return result;
    }
}
