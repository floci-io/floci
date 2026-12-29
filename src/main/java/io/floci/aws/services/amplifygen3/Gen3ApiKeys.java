package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Branch.Key;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.ObjectNode;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The publishable keys of the branches. The first deployment to a branch makes one, and later ones use it until it is
 * revoked or a deployment asks for a new one (Amplify User Guide, "API keys and roles").
 */
@ApplicationScoped
public class Gen3ApiKeys {

    /** What the AWS CLI's key of a local backend starts with. AWS does not document the rest. */
    private static final String PREFIX = "hpk_v1.";
    private static final int KEY_BYTES = 32;
    // Amplify User Guide, "Service quotas".
    private static final int MAX_ACTIVE = 5;
    private static final String KEY_VARIABLE = "AMPLIFY_BACKEND_PUBLISHABLE_KEY";
    private static final String BRANCH_VARIABLE = "AMPLIFY_BACKEND_BRANCH_ARN";
    private static final String URL_VARIABLE = "AMPLIFY_BACKEND_URL";
    private static final String PUBLIC_URL_VARIABLE = "AMPLIFY_BACKEND_PUBLIC_URL";
    /** Where the environment's site is served. No deployment to {@code preview} has it. */
    static final String APP_VARIABLE = "AMPLIFY_APP_URL";

    private final AmplifyGen3Service gen3;
    private final Gen3BranchStore store;
    private final Gen3Aliases aliases;
    private final Gen3BackendHost host;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Inject
    public Gen3ApiKeys(AmplifyGen3Service gen3, Gen3BranchStore store, Gen3Aliases aliases, Gen3BackendHost host,
                       Clock clock) {
        this.gen3 = gen3;
        this.store = store;
        this.aliases = aliases;
        this.host = host;
        this.clock = clock;
    }

    public Key get(String branchArn, String id, String region) {
        AmplifyGen3RequestShapes.check("GetApiKey", identified(branchArn, id));
        return require(require(branchArn, region), id);
    }

    public PaginatedResult<Key> list(String branchArn, String status, Integer maxResults, String nextToken,
                                     String region) {
        ObjectNode request = AmplifyGen3Service.object();
        put(request, "BranchArn", branchArn);
        put(request, "Status", status);
        AmplifyGen3RequestShapes.check("ListApiKeys", AmplifyGen3Service.paged(request, maxResults, nextToken));
        List<Key> keys = require(branchArn, region).keys().stream()
                .filter(key -> status == null || status.equals(key.status())).toList();
        return AmplifyGen3Service.page(keys, key -> "%019d-%s".formatted(EpochSeconds.toMillis(key.createdAt()),
                key.id()), maxResults, nextToken);
    }

    /** Revokes a key for good. One that is revoked already stays as it is. */
    public Key revoke(String branchArn, String id, String region) {
        AmplifyGen3RequestShapes.check("RevokeApiKey", identified(branchArn, id));
        synchronized (gen3.lock()) {
            Gen3Branch branch = require(branchArn, region);
            Key key = require(branch, id);
            if (!key.active()) {
                return key;
            }
            Key revoked = key.revoked(now());
            store.put(branch.withKeys(branch.keys().stream().map(kept -> kept.id().equals(id) ? revoked : kept)
                    .toList()));
            return revoked;
        }
    }

    /**
     * {@code deployment} with the publishable key of its branch and the variables of the backend. The key is made
     * when the branch has no current one or the deployment asks for a new one. Called with the service's lock.
     *
     * @throws Gen3Builder.BuildException when a variable of the environment has the name of one of the backend, or
     *                                    the branch has as many active keys as it can have
     */
    Gen3Deployment bound(Gen3Deployment deployment, Gen3Branch used) throws Gen3Builder.BuildException {
        Gen3Branch branch = store.current(used).orElseThrow(() ->
                new IllegalStateException("The branch " + used.name() + " was deleted."));
        Gen3Environment environment = gen3.requireEnvironment(deployment.appName(), deployment.environmentName(),
                deployment.region());
        boolean named = !Gen3Settings.PREVIEW.equals(environment.type());
        Set<String> conflicting = new TreeSet<>(Set.of(KEY_VARIABLE, BRANCH_VARIABLE, URL_VARIABLE,
                PUBLIC_URL_VARIABLE));
        if (named) {
            conflicting.add(APP_VARIABLE);
        }
        conflicting.removeIf(name -> !deployment.variables().containsKey(name)
                || "BACKEND".equals(deployment.variables().get(name).scope()));
        if (!conflicting.isEmpty()) {
            throw new Gen3Builder.BuildException("BINDING_RESOLUTION_FAILED",
                    "Customer env vars conflict with binding env vars: " + String.join(", ", conflicting) + ".", null);
        }
        Key key = branch.keys().isEmpty() ? null : branch.keys().getLast();
        if (key == null || !key.active() || deployment.backend().newKey()) {
            key = make(branch);
        }
        Map<String, Variable> variables = new TreeMap<>(deployment.variables());
        variables.put(KEY_VARIABLE, plain(key.value()));
        variables.put(BRANCH_VARIABLE, plain(branch.arn()));
        variables.put(URL_VARIABLE, plain(host.url(branch)));
        variables.put(PUBLIC_URL_VARIABLE, plain(host.url(branch)));
        if (named) {
            variables.put(APP_VARIABLE, plain("https://" + aliases.hostOf(deployment, environment)));
        }
        return deployment.withKey(key.id(), variables);
    }

    private static Variable plain(String value) {
        return new Variable(value, "PLAINTEXT", "ALL", null);
    }

    private Key make(Gen3Branch branch) throws Gen3Builder.BuildException {
        if (branch.keys().stream().filter(Key::active).count() >= MAX_ACTIVE) {
            throw new Gen3Builder.BuildException("PUBLISHABLE_KEY_LIMIT_EXCEEDED", "Branch '" + branch.name()
                    + "' has " + MAX_ACTIVE + " active publishable keys, the most it can have. Revoke one first.",
                    null);
        }
        byte[] secret = new byte[KEY_BYTES];
        random.nextBytes(secret);
        double now = now();
        Key made = new Key(UUID.randomUUID().toString(),
                PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(secret), Key.ACTIVE, now, now);
        List<Key> keys = new ArrayList<>(branch.keys());
        keys.add(made);
        store.put(branch.withKeys(keys));
        return made;
    }

    private Gen3Branch require(String branchArn, String region) {
        return store.byArn(region, branchArn).orElseThrow(() ->
                AmplifyGen3Service.notFound("Branch '" + branchArn + "' not found"));
    }

    private static Key require(Gen3Branch branch, String id) {
        return branch.keys().stream().filter(key -> key.id().equals(id)).findFirst().orElseThrow(() ->
                AmplifyGen3Service.notFound("API key with id '" + id + "' not found"));
    }

    private static ObjectNode identified(String branchArn, String id) {
        ObjectNode request = AmplifyGen3Service.object();
        put(request, "BranchArn", branchArn);
        return request.put("ApiKeyId", id);
    }

    private static void put(ObjectNode request, String name, String value) {
        if (value != null) {
            request.put(name, value);
        }
    }

    private double now() {
        return EpochSeconds.fromInstant(clock.instant());
    }
}
