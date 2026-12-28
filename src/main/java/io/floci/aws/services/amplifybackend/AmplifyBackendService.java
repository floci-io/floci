package io.floci.aws.services.amplifybackend;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.AmplifyService;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplifybackend.model.BackendProject;
import io.floci.aws.services.amplifybackend.model.BackendProject.BackendJob;
import io.floci.aws.services.amplifybackend.model.BackendProject.LoginCode;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Amplify Backend's environments, jobs, config and login codes. The environments are those of Amplify Hosting, which
 * both services list and change. A job is done when the call that starts it answers.
 *
 * <p>The refusals and answers follow what AWS answered in the checks of aws/aws-emulator-evaluation-suite.
 */
@ApplicationScoped
public class AmplifyBackendService implements Resettable {

    static final String SERVICE = "amplifybackend";

    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final String COMPLETED = "COMPLETED";
    /** The environment Amplify Studio starts an app with. */
    private static final String DEFAULT_ENVIRONMENT = "staging";
    private static final Pattern ENVIRONMENT_NAME = Pattern.compile("[a-z]{2,10}");
    private static final List<String> LOGIN_AUTH_CONFIG = List.of("aws_cognito_identity_pool_id", "aws_cognito_region",
            "aws_user_pools_id", "aws_user_pools_web_client_id");
    private static final Set<String> APP_NOT_THERE =
            Set.of("NotFoundException", AmplifyBackendRequestShapes.INVALID);
    private static final int MAX_PER_PAGE = 25;
    /** No source says how long a code can be used. */
    private static final Duration LOGIN_CODE_LIFETIME = Duration.ofHours(1);
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AmplifyService hosting;
    private final S3Service s3;
    private final AccountAwareStorageBackend<BackendProject> projects;
    private final Clock clock;

    @Inject
    public AmplifyBackendService(AmplifyService hosting, S3Service s3, StorageFactory storageFactory, Clock clock) {
        this(hosting, s3, storageFactory.create(SERVICE, "amplifybackend-projects.json",
                new TypeReference<Map<String, BackendProject>>() {}), clock);
    }

    AmplifyBackendService(AmplifyService hosting, S3Service s3, AccountAwareStorageBackend<BackendProject> projects,
                          Clock clock) {
        this.hosting = hosting;
        this.s3 = s3;
        this.projects = projects;
        this.clock = clock;
    }

    // ---------------------------------------------------------- environments

    public ObjectNode createBackend(JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("CreateBackend", body);
        String appId = body.path("appId").stringValue();
        String name = body.path("backendEnvironmentName").stringValue();
        synchronized (hosting.lock(region)) {
            App app = findApp(appId, region).orElseThrow(() ->
                    new AwsException("NotFoundException", "App " + appId + " not found.", 404));
            if (!ENVIRONMENT_NAME.matcher(name).matches()) {
                throw invalid("Environment name must be between 2 and 10 characters, and lowercase only.");
            }
            hosting.createBackendEnvironment(appId, MAPPER.createObjectNode().put("environmentName", name), region);
            return started(appId, name, finish(app, name, "CREATE_BACKEND", region));
        }
    }

    public ObjectNode deleteBackend(String appId, String name, String region) {
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            hosting.deleteBackendEnvironment(appId, name, region);
            return started(appId, name, finish(app, name, "DELETE_BACKEND", region));
        }
    }

    public ObjectNode removeAllBackends(String appId, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("RemoveAllBackends", request(body, appId));
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            for (String name : hosting.backendEnvironmentNames(appId, region)) {
                hosting.deleteBackendEnvironment(appId, name, region);
            }
            BackendJob job = finish(app, null, "REMOVE_ALL_BACKENDS", region);
            if (body.path("cleanAmplifyApp").asBoolean(false)) {
                hosting.deleteApp(appId, region);
                projects.delete(key(region, appId));
            }
            return started(appId, null, job);
        }
    }

    public ObjectNode getBackend(String appId, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("GetBackend", request(body, appId));
        App app = requireApp(appId, region);
        ObjectNode answer = MAPPER.createObjectNode().put("appId", appId).put("appName", app.getName());
        String name = body.path("backendEnvironmentName").stringValue(null);
        if (name != null) {
            answer.put("backendEnvironmentName",
                    hosting.getBackendEnvironment(appId, name, region).getEnvironmentName());
        }
        ArrayNode names = answer.putArray("backendEnvironmentList");
        hosting.backendEnvironmentNames(appId, region).forEach(names::add);
        return answer;
    }

    // ---------------------------------------------------------------- config

    public ObjectNode createConfig(String appId, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("CreateBackendConfig", request(body, appId));
        String managerAppId = body.path("backendManagerAppId").stringValue(null);
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            // AWS answers an environment here, which its Amplify CLI then asks for the job with.
            String name = hosting.backendEnvironmentNames(appId, region).stream().findFirst()
                    .orElse(DEFAULT_ENVIRONMENT);
            change(app, region, project -> project.withConfig(managerAppId, project.loginAuthConfig()));
            return started(appId, name, finish(app, name, "CREATE_BACKEND_CONFIG", region));
        }
    }

    public ObjectNode updateConfig(String appId, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("UpdateBackendConfig", request(body, appId));
        Map<String, String> login = loginAuthConfig(body.path("loginAuthConfig"));
        BackendProject project;
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            project = change(app, region, current -> login == null ? current
                    : current.withConfig(current.backendManagerAppId(), login));
        }
        ObjectNode answer = MAPPER.createObjectNode().put("appId", appId);
        if (project.backendManagerAppId() != null) {
            answer.put("backendManagerAppId", project.backendManagerAppId());
        }
        if (project.loginAuthConfig() != null) {
            answer.set("loginAuthConfig", MAPPER.valueToTree(project.loginAuthConfig()));
        }
        return answer;
    }

    public ObjectNode removeConfig(String appId, String region) {
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            change(app, region, project -> project.withConfig(null, null));
        }
        return MAPPER.createObjectNode();
    }

    /** The settings {@code sent} holds, or null when it is not there. AWS refuses an incomplete one before the app. */
    private static Map<String, String> loginAuthConfig(JsonNode sent) {
        if (sent.isMissingNode() || sent.isNull()) {
            return null;
        }
        Map<String, String> login = new LinkedHashMap<>();
        for (String member : LOGIN_AUTH_CONFIG) {
            String value = sent.path(member).stringValue("");
            if (value.isBlank()) {
                throw invalid("invalid loginAuthConfig.");
            }
            login.put(member, value);
        }
        return login;
    }

    // ----------------------------------------------------------- login codes

    public ObjectNode createToken(String appId, String region) {
        LoginCode code = new LoginCode(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                clock.instant().plus(LOGIN_CODE_LIFETIME).getEpochSecond());
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            change(app, region, project -> {
                List<LoginCode> codes = new ArrayList<>(project.loginCodes());
                codes.removeIf(this::isExpired);
                codes.add(code);
                return project.withLoginCodes(codes);
            });
        }
        return token(appId, code, Long.toString(code.expiresAt()));
    }

    /** The code of a session, which AWS answers with an empty {@code ttl}. */
    public ObjectNode getToken(String appId, String sessionId, String region) {
        return project(requireApp(appId, region), region).loginCodes().stream()
                .filter(code -> code.sessionId().equals(sessionId) && !isExpired(code))
                .findFirst()
                .map(code -> token(appId, code, ""))
                .orElseThrow(() -> new AwsException(NOT_FOUND, "Login code not found", 404));
    }

    /** Succeeds for a session that does not exist too, as AWS does. */
    public ObjectNode deleteToken(String appId, String sessionId, String region) {
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            change(app, region, project -> project.withLoginCodes(project.loginCodes().stream()
                    .filter(code -> !code.sessionId().equals(sessionId))
                    .toList()));
        }
        return MAPPER.createObjectNode().put("isSuccess", true);
    }

    private boolean isExpired(LoginCode code) {
        return code.expiresAt() <= clock.instant().getEpochSecond();
    }

    private static ObjectNode token(String appId, LoginCode code, String ttl) {
        return MAPPER.createObjectNode().put("appId", appId).put("challengeCode", code.challengeCode())
                .put("sessionId", code.sessionId()).put("ttl", ttl);
    }

    // ------------------------------------------------------------------ jobs

    public ObjectNode getJob(String appId, String name, String jobId, String region) {
        return described(appId, name, requireJob(project(requireApp(appId, region), region), name, jobId));
    }

    /** Writes the {@code operation} and {@code status} it is sent. The model names no values for them. */
    public ObjectNode updateJob(String appId, String name, String jobId, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("UpdateBackendJob",
                request(body, appId).put("backendEnvironmentName", name).put("jobId", jobId));
        synchronized (hosting.lock(region)) {
            App app = requireApp(appId, region);
            BackendJob job = requireJob(project(app, region), name, jobId);
            BackendJob updated = new BackendJob(jobId, job.environmentName(),
                    body.path("operation").stringValue(job.operation()), body.path("status").stringValue(job.status()),
                    job.createTime(), now());
            change(app, region, project -> project.withJobs(project.jobs().stream()
                    .map(each -> each.jobId().equals(jobId) ? updated : each)
                    .toList()));
            return described(appId, name, updated);
        }
    }

    public ObjectNode listJobs(String appId, String name, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check("ListBackendJobs", request(body, appId).put("backendEnvironmentName", name));
        Function<BackendJob, String> cursor = job -> job.createTime() + job.jobId();
        List<BackendJob> found = project(requireApp(appId, region), region).jobs().stream()
                .filter(job -> isOf(job, name) && asks(body, "jobId", job.jobId())
                        && asks(body, "operation", job.operation()) && asks(body, "status", job.status()))
                .sorted(Comparator.comparing(cursor))
                .toList();
        String token = body.path("nextToken").stringValue("");
        PaginatedResult<BackendJob> page = Pagination.paginate(found, cursor,
                body.path("maxResults").asInt(MAX_PER_PAGE), token.isEmpty() ? null : token,
                "jobs/" + region + "/" + appId + "/" + name, sent -> invalid("Invalid nextToken"));
        ObjectNode answer = MAPPER.createObjectNode();
        ArrayNode jobs = answer.putArray("jobs");
        page.items().forEach(job -> jobs.add(described(appId, name, job)));
        if (page.nextToken() != null) {
            answer.put("nextToken", page.nextToken());
        }
        return answer;
    }

    private static boolean asks(JsonNode body, String member, String value) {
        String asked = body.path(member).stringValue(null);
        return asked == null || asked.equals(value);
    }

    private static boolean isOf(BackendJob job, String environmentName) {
        return job.environmentName() == null || job.environmentName().equals(environmentName);
    }

    private static BackendJob requireJob(BackendProject project, String name, String jobId) {
        return project.jobs().stream()
                .filter(job -> job.jobId().equals(jobId) && isOf(job, name))
                .findFirst()
                .orElseThrow(() -> new AwsException(NOT_FOUND,
                        "Unable to find matching job with provided parameters.", 404));
    }

    /** Stores the job of a change that is done. Called holding Hosting's lock. */
    private BackendJob finish(App app, String environmentName, String operation, String region) {
        String now = now();
        BackendJob job = new BackendJob(UUID.randomUUID().toString(), environmentName, operation, COMPLETED, now, now);
        change(app, region, project -> project.withJob(job));
        return job;
    }

    /** What the call that started {@code job} answers. AWS leaves the {@code operation} out of it. */
    private static ObjectNode started(String appId, String environmentName, BackendJob job) {
        ObjectNode answer = MAPPER.createObjectNode().put("appId", appId);
        if (environmentName != null) {
            answer.put("backendEnvironmentName", environmentName);
        }
        return answer.put("jobId", job.jobId()).put("status", job.status());
    }

    private static ObjectNode described(String appId, String environmentName, BackendJob job) {
        return started(appId, environmentName, job).put("operation", job.operation())
                .put("createTime", job.createTime()).put("updateTime", job.updateTime());
    }

    // ------------------------------------------------- auth, storage and API

    /** Nothing makes these resources, as AWS refuses it through its API, so a read of one finds none. */
    public ObjectNode getResource(String operation, String appId, String name, JsonNode body, String region) {
        AmplifyBackendRequestShapes.check(operation, request(body, appId).put("backendEnvironmentName", name));
        requireApp(appId, region);
        throw new AwsException(NOT_FOUND, switch (operation) {
            case "GetBackendAuth" -> "Amplify auth parameters file not found.";
            case "GetBackendStorage" -> "Given Storage resource not found in amplify-meta.json";
            // No source has the text for an API.
            default -> "Given API resource not found in amplify-meta.json";
        }, 404);
    }

    /** Answers every bucket at once: the request takes no page size, and no source has the one AWS uses. */
    public ObjectNode listS3Buckets(JsonNode body) {
        AmplifyBackendRequestShapes.check("ListS3Buckets", body);
        ObjectNode answer = MAPPER.createObjectNode();
        ArrayNode buckets = answer.putArray("buckets");
        for (Bucket bucket : s3.listBuckets()) {
            buckets.addObject().put("name", bucket.getName())
                    .put("creationDate", TIME.format(bucket.getCreationDate()));
        }
        return answer;
    }

    // --------------------------------------------------------------- storage

    @Override
    public void clear() {
        projects.clear();
    }

    private Optional<App> findApp(String appId, String region) {
        try {
            return Optional.of(hosting.getApp(appId, region));
        } catch (AwsException e) {
            // AWS answers an id that cannot be one as it does an app that is not there.
            if (APP_NOT_THERE.contains(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private App requireApp(String appId, String region) {
        return findApp(appId, region).orElseThrow(() -> invalid("Invalid appId passed."));
    }

    private BackendProject project(App app, String region) {
        return projects.get(key(region, app.getAppId()))
                .filter(project -> project.appCreateTime() == app.getCreateTime())
                .orElseGet(() -> BackendProject.of(app.getCreateTime()));
    }

    /** Stores what {@code change} makes of the app's project. Called holding Hosting's lock. */
    private BackendProject change(App app, String region, UnaryOperator<BackendProject> change) {
        String key = key(region, app.getAppId());
        if (projects.get(key).isEmpty()) {
            removeProjectsOfDeletedApps(region);
        }
        BackendProject changed = change.apply(project(app, region));
        projects.put(key, changed);
        return changed;
    }

    /** Amplify Hosting deletes an app without telling this service, so its project is removed for the next new one. */
    private void removeProjectsOfDeletedApps(String region) {
        String prefix = region + "/";
        for (String key : List.copyOf(projects.keys())) {
            if (key.startsWith(prefix) && findApp(key.substring(prefix.length()), region).isEmpty()) {
                projects.delete(key);
            }
        }
    }

    private static String key(String region, String appId) {
        return region + "/" + appId;
    }

    private static ObjectNode request(JsonNode body, String appId) {
        return ((ObjectNode) body).deepCopy().put("appId", appId);
    }

    private String now() {
        return TIME.format(clock.instant());
    }

    static AwsException invalid(String message) {
        return new AwsException(AmplifyBackendRequestShapes.INVALID, message, 400);
    }
}
