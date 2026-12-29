package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amplify.RepositoryClone;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.File;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.Folder;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException.Kind;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.Listed;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.Repository;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3GitConnection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The GitHub and GitLab accounts that are connected to an AWS account in a Region, and what Amplify reads with them.
 * Floci is no app at either provider, so the page an authorization leads to takes an access token.
 */
@ApplicationScoped
public class Gen3GitConnections {

    /** Where the page is. No S3 bucket can have the name of its first segment. */
    static final String PATH = "/_floci/amplifygen3/git-connections";
    /** AWS CLI, {@code aws amplifygen3 app edit}: "it expires in 10 minutes". */
    private static final Duration AUTHORIZATION_TIME = Duration.ofMinutes(10);
    private static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int PER_PAGE = 50;
    /** The number of the page, and the size all pages of the list have. */
    private static final Pattern NEXT_TOKEN = Pattern.compile("([1-9]\\d{0,6})-([1-9]\\d?)");
    private static final Pattern GITHUB_URL = Pattern.compile("https://github\\.com/(([^/?#]+)/[^/?#]+?)(?:\\.git)?");
    private static final Pattern GITLAB_URL =
            Pattern.compile("https://gitlab\\.com/([^/?#]+(?:/[^/?#]+)*/[^/?#]+?)(?:\\.git)?");
    private static final Logger LOG = Logger.getLogger(Gen3GitConnections.class);

    private final AccountAwareStorageBackend<Gen3GitConnection> connections;
    private final Map<String, Gen3GitProvider> providers;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Authorization> begun = new ConcurrentHashMap<>();

    /** An authorization that waits for its token. */
    record Authorization(String accountId, String region, String provider, String redirectUrl, Instant expires) {
    }

    @Inject
    public Gen3GitConnections(StorageFactory storageFactory, Gen3GitClient client, EmulatorConfig config,
                              RegionResolver regionResolver, Clock clock) {
        this(storageFactory.create(AmplifyGen3Service.SERVICE, "amplifygen3-git-connections.json",
                        new TypeReference<Map<String, Gen3GitConnection>>() {}),
                Map.of(Gen3GitConnection.GITHUB, new Gen3GitHub(client, "https://api.github.com"),
                        Gen3GitConnection.GITLAB, new Gen3GitLab(client, "https://gitlab.com/api/v4")),
                config, regionResolver, clock);
    }

    Gen3GitConnections(AccountAwareStorageBackend<Gen3GitConnection> connections,
                       Map<String, Gen3GitProvider> providers, EmulatorConfig config, RegionResolver regionResolver,
                       Clock clock) {
        this.connections = connections;
        this.providers = providers;
        this.config = config;
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    // ----------------------------------------------------------- connecting

    /** The URL of the page that connects an account. */
    public String startAuthorization(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("StartAuthorizationFlow", request);
        String redirectUrl = request.get("RedirectUrl").stringValue();
        if (!isConsolePage(redirectUrl, region)) {
            throw Gen3Settings.invalid("RedirectUrl must be an https URL of the AWS Management Console.");
        }
        Instant now = clock.instant();
        begun.values().removeIf(authorization -> !authorization.expires().isAfter(now));
        String state = UUID.randomUUID().toString();
        begun.put(state, new Authorization(regionResolver.getAccountId(), region,
                request.get("Provider").stringValue(), redirectUrl, now.plus(AUTHORIZATION_TIME)));
        return config.effectiveBaseUrl() + PATH + "?state=" + state;
    }

    private static boolean isConsolePage(String url, String region) {
        try {
            URI uri = new URI(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && AwsRegionFacts.consoleHost(AwsRegions.partitionFor(region))
                    .filter(console -> isWithin(uri.getHost().toLowerCase(Locale.ROOT), console)).isPresent();
        } catch (URISyntaxException e) {
            LOG.debugv("The page to return to after an authorization is no URL: {0}", e.getMessage());
            return false;
        }
    }

    private static boolean isWithin(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    /** The authorization of {@code state} as long as it can be completed. */
    Optional<Authorization> authorization(String state) {
        return Optional.ofNullable(state).map(begun::get)
                .filter(authorization -> authorization.expires().isAfter(clock.instant()));
    }

    /**
     * Connects the account {@code token} is of, or {@code organization} when that is not blank, and completes the
     * authorization. Answers nothing when it was completed meanwhile. One that is connected again keeps its webhook.
     */
    Optional<Gen3GitConnection> connect(String state, Authorization authorization, String token, String organization)
            throws GitProviderException {
        Gen3GitProvider provider = providers.get(authorization.provider());
        String user = provider.user(token);
        boolean own = organization == null || organization.isBlank() || organization.strip().equalsIgnoreCase(user);
        String owner = own ? user : provider.organization(organization.strip(), token);
        if (owner.isEmpty()) {
            throw new GitProviderException(Kind.FAILED, "The provider did not name the account.");
        }
        if (!begun.remove(state, authorization)) {
            return Optional.empty();
        }
        return Optional.of(RequestScopes.callAs(authorization.accountId(), authorization.region(), () -> {
            String key = key(authorization.region(), authorization.provider(), owner);
            // Connected twice at once, an account still has one webhook.
            synchronized (connections) {
                Optional<Gen3GitConnection> before = connections.get(key).filter(found -> found.webhook() != null);
                Gen3GitConnection connection = new Gen3GitConnection(authorization.region(),
                        authorization.provider(), owner, !own, token,
                        before.map(Gen3GitConnection::webhook).orElseGet(this::secret),
                        before.map(Gen3GitConnection::secret).orElseGet(this::secret));
                connections.put(key, connection);
                return connection;
            }
        }));
    }

    private String secret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64Url.encode(bytes);
    }

    /** Where the provider delivers the events of the connection's repositories to. */
    String payloadUrl(Gen3GitConnection connection) {
        return config.effectiveBaseUrl() + Gen3GitWebhookController.PATH + "?t=" + connection.webhook();
    }

    /** The connection of a payload URL, with the account it is of. */
    Optional<AccountEntry<Gen3GitConnection>> ofWebhook(String webhook) {
        return webhook == null ? Optional.empty() : connections.scanAllAccountEntries(key -> true).stream()
                .filter(entry -> webhook.equals(entry.value().webhook())).findFirst();
    }

    public PaginatedResult<Gen3GitConnection> list(Integer maxResults, String nextToken, String region) {
        AmplifyGen3RequestShapes.check("ListGitConnections",
                AmplifyGen3Service.paged(AmplifyGen3Service.object(), maxResults, nextToken));
        return AmplifyGen3Service.page(connections.scan(key -> key.startsWith(region + "/")),
                connection -> connection.provider() + "/" + connection.owner(), maxResults, nextToken);
    }

    public void delete(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("DeleteGitConnection", request);
        connections.delete(key(region, request.get("Provider").stringValue(), request.get("Owner").stringValue()));
    }

    void clear() {
        connections.clear();
        begun.clear();
    }

    // -------------------------------------------------------------- reading

    public PaginatedResult<Repository> repositories(ObjectNode request, Integer maxResults, String nextToken,
                                                    String region) {
        AmplifyGen3RequestShapes.check("ListRepositories",
                AmplifyGen3Service.paged(request, maxResults, nextToken));
        Gen3GitConnection connection = require(request, region);
        return page(maxResults, nextToken, (page, size) -> provider(connection).repositories(connection, page, size));
    }

    public PaginatedResult<String> branches(ObjectNode request, Integer maxResults, String nextToken,
                                            String region) {
        AmplifyGen3RequestShapes.check("ListGitBranches", AmplifyGen3Service.paged(request, maxResults, nextToken));
        String repository = repository(request);
        Gen3GitConnection connection = require(request, region);
        return page(maxResults, nextToken,
                (page, size) -> provider(connection).branches(connection, repository, page, size));
    }

    public File file(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("GetFile", request);
        String path = path(request, "FilePath");
        File file = read(request, region, path, (connection, repository, branch) ->
                provider(connection).file(connection, repository, path, branch, MAX_FILE_BYTES));
        if (file.content() == null) {
            throw Gen3Settings.invalid("The file '" + path + "' is larger than 1 MiB.");
        }
        return file;
    }

    public Folder folder(JsonNode request, String region) {
        AmplifyGen3RequestShapes.check("GetFolder", request);
        String path = path(request, "FolderPath");
        return read(request, region, path, (connection, repository, branch) ->
                provider(connection).folder(connection, repository, path, branch));
    }

    private interface Reading<T> {
        T read(Gen3GitConnection connection, String repository, String branch) throws GitProviderException;
    }

    /** The providers answer the same for a path that is not there and for a repository they keep from the account. */
    private <T> T read(JsonNode request, String region, String path, Reading<T> reading) {
        String repository = repository(request);
        String branch = request.get("Branch").stringValue();
        Gen3GitConnection connection = require(request, region);
        try {
            return reading.read(connection, repository, branch);
        } catch (GitProviderException e) {
            if (e.kind() != Kind.REFUSED) {
                throw refusal(e);
            }
        }
        try {
            provider(connection).checkRepository(connection, repository);
        } catch (GitProviderException e) {
            throw refusal(e);
        }
        throw Gen3Settings.invalid("There is no '" + path + "' of this kind on the branch '" + branch + "'.");
    }

    private interface Listing<T> {
        Listed<T> list(int page, int size) throws GitProviderException;
    }

    private static <T> PaginatedResult<T> page(Integer maxResults, String nextToken, Listing<T> listing) {
        int size = maxResults == null ? PER_PAGE : maxResults;
        int page = 1;
        if (nextToken != null) {
            Matcher token = NEXT_TOKEN.matcher(nextToken);
            if (!token.matches() || Integer.parseInt(token.group(2)) != size) {
                throw Gen3Settings.invalid("NextToken is not one of this list with the same MaxResults.");
            }
            page = Integer.parseInt(token.group(1));
        }
        try {
            Listed<T> listed = listing.list(page, size);
            return new PaginatedResult<>(listed.items(), listed.more() ? (page + 1) + "-" + size : null);
        } catch (GitProviderException e) {
            throw refusal(e);
        }
    }

    private static AwsException refusal(GitProviderException e) {
        return switch (e.kind()) {
            case REFUSED -> disconnected("The Git provider refused the access: " + e.getMessage());
            case LIMITED -> new AwsException("ThrottlingException", e.getMessage(), 429);
            case FAILED -> new AwsException("InternalServerException", e.getMessage(), 500);
        };
    }

    private static AwsException disconnected(String message) {
        return new AwsException("GitConnectionDisconnectedException", message, 409);
    }

    /** The path of the repository, which goes into that of a request to the provider. */
    private static String repository(JsonNode request) {
        String path = request.get("RepositoryPath").stringValue();
        int segments = segments(path, "RepositoryPath");
        if (segments < 2 || segments > 2 && Gen3GitConnection.GITHUB.equals(request.get("Provider").stringValue())) {
            throw Gen3Settings.invalid("RepositoryPath '" + path + "' does not name a repository.");
        }
        return path;
    }

    /** A path in the repository, without the slashes around it. */
    private static String path(JsonNode request, String member) {
        String path = request.get(member).stringValue().replaceAll("^/+|/+$", "");
        if (!path.isEmpty()) {
            segments(path, member);
        } else if ("FilePath".equals(member)) {
            throw Gen3Settings.invalid("FilePath does not name a file.");
        }
        return path;
    }

    private static int segments(String path, String member) {
        List<String> segments = Arrays.asList(path.split("/", -1));
        if (segments.contains("") || segments.contains(".") || segments.contains("..")) {
            throw Gen3Settings.invalid(member + " '" + path + "' is not a path from the root on.");
        }
        return segments.size();
    }

    private Gen3GitProvider provider(Gen3GitConnection connection) {
        return providers.get(connection.provider());
    }

    private Gen3GitConnection require(JsonNode request, String region) {
        String provider = request.get("Provider").stringValue();
        String owner = request.get("Owner").stringValue();
        return connections.get(key(region, provider, owner)).orElseThrow(() ->
                disconnected("There is no " + provider + " connection for the account '" + owner + "'."));
    }

    private static String key(String region, String provider, String owner) {
        return region + "/" + provider + "/" + owner.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------ repositories of apps

    /**
     * Refuses a repository the connected account of its owner cannot read. One of an account that is not connected is
     * let through, where AWS refuses it, so that an app can have a public repository without a token.
     */
    void checkSource(JsonNode source, String region) {
        for (JsonNode repository : source) {
            Optional<Connected> connected = connected(repository.path("RepositoryUrl").stringValue(null),
                    repository.path("Owner").stringValue(null), region);
            if (connected.isEmpty()) {
                continue;
            }
            Gen3GitConnection connection = connected.get().connection();
            try {
                provider(connection).checkRepository(connection, connected.get().repository());
            } catch (GitProviderException e) {
                if (e.kind() == Kind.REFUSED) {
                    throw new AwsException("AccessDeniedException", "The repository "
                            + repository.get("RepositoryUrl").stringValue()
                            + " does not exist or we do not have permissions to access it.", 403);
                }
                throw refusal(e);
            }
        }
    }

    /** The repository in the source of an app when it is {@code path} and read with {@code connection}. */
    Optional<GitSource> source(JsonNode source, Gen3GitConnection connection, String path, String branch) {
        return source.valueStream()
                .map(connected -> new GitSource(branch, connected.path("RepositoryUrl").stringValue(null),
                        connected.path("Owner").stringValue(null)))
                .filter(git -> connected(git.repositoryUrl(), git.owner(), connection.region())
                        .filter(found -> found.connection().equals(connection)
                                && found.repository().equalsIgnoreCase(path)).isPresent()).findFirst();
    }

    /** The message of a commit. A failure fails the delivery, since the message can say not to deploy the commit. */
    String commitMessage(Gen3GitConnection connection, String repository, String commit) {
        try {
            return provider(connection).commitMessage(connection, repository, commit);
        } catch (GitProviderException e) {
            throw refusal(e);
        }
    }

    /** The reference a provider keeps the commits of a pull request under. Null for a branch or a tag. */
    String headOf(GitSource git) {
        if (git.pullRequest() == null) {
            return null;
        }
        return "refs/" + (GITLAB_URL.matcher(git.repositoryUrl()).matches() ? "merge-requests/" : "pull/")
                + git.pullRequest() + "/head";
    }

    /** What Git signs in to the repository of a deployment with. Empty when its owner is not connected. */
    Map<String, String> login(GitSource git, String region) {
        return connected(git.repositoryUrl(), git.owner(), region)
                .map(connected -> RepositoryClone.login(git.repositoryUrl(), connected.connection().token()))
                .orElse(Map.of());
    }

    private record Connected(Gen3GitConnection connection, String repository) {
    }

    /** A token is only for the provider it is of, over HTTPS. */
    private Optional<Connected> connected(String url, String owner, String region) {
        if (url == null) {
            return Optional.empty();
        }
        Matcher github = GITHUB_URL.matcher(url);
        if (github.matches()) {
            return connections.get(key(region, Gen3GitConnection.GITHUB, github.group(2)))
                    .map(connection -> new Connected(connection, github.group(1)));
        }
        Matcher gitlab = GITLAB_URL.matcher(url);
        return owner == null || !gitlab.matches() ? Optional.empty()
                : connections.get(key(region, Gen3GitConnection.GITLAB, owner))
                .map(connection -> new Connected(connection, gitlab.group(1)));
    }
}
