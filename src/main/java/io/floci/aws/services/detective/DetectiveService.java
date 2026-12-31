package io.floci.aws.services.detective;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.detective.model.DetectiveMember;
import io.floci.aws.services.detective.model.DetectiveState;
import io.floci.aws.services.organizations.OrganizationsService;
import io.floci.aws.services.organizations.model.Organization;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@ApplicationScoped
public class DetectiveService implements Resettable {
    private static final int MAX_MEMBERS = 1200;
    private static final String ACCEPTED_BUT_DISABLED = "ACCEPTED_BUT_DISABLED";
    private static final String ENABLED = "ENABLED";
    /** The limit the API reference gives for a behavior graph's tags. */
    private static final int MAX_TAGS = 50;
    private static final String RESERVED_TAG_PREFIX = "aws:";
    /** The ID every graph had before each got its own, still the one of a graph stored then. */
    private static final String FIRST_GRAPH_ID = "00000000000000000000000000000001";

    private final AccountAwareStorageBackend<DetectiveState> states;
    private final RegionResolver regionResolver;
    private final OrganizationsService organizationsService;
    private final Clock clock;

    @Inject
    public DetectiveService(StorageFactory storageFactory, RegionResolver regionResolver,
                            OrganizationsService organizationsService, Clock clock) {
        this(storageFactory.create("detective", "detective-state.json",
                new TypeReference<Map<String, DetectiveState>>() {}), regionResolver, organizationsService, clock);
    }

    DetectiveService(AccountAwareStorageBackend<DetectiveState> states, RegionResolver regionResolver,
                     OrganizationsService organizationsService, Clock clock) {
        this.states = states;
        this.regionResolver = regionResolver;
        this.organizationsService = organizationsService;
        this.clock = clock;
    }

    public DetectiveState state(String region) {
        return states.get(region).orElseGet(DetectiveState::new);
    }

    public String graphArn(String region) {
        return graphArn(region, state(region));
    }

    /**
     * Creates the account's behavior graph in {@code region}, or returns the one it has, since an account
     * administers one per Region. {@code tags} are those of a new graph.
     */
    public synchronized String createGraph(String region, Map<String, String> tags) {
        DetectiveState state = state(region);
        if (!state.isGraph()) {
            openGraph(state);
            state.setTags(new LinkedHashMap<>(tags));
            states.put(region, state);
        }
        return graphArn(region, state);
    }

    /**
     * Deletes the graph with its members, tags and settings. The account stays the organization's Detective
     * administrator if it is.
     */
    public synchronized void deleteGraph(String region, String graphArn) {
        DetectiveState state = state(region);
        if (!isGraph(region, state, graphArn)) {
            // Detective gives this refusal no message.
            throw new AwsException("ResourceNotFoundException", null, 404);
        }
        DetectiveState disabled = new DetectiveState();
        disabled.setAdminAccountId(state.getAdminAccountId());
        states.put(region, disabled);
    }

    public Map<String, String> listTags(String region, String graphArn) {
        return new LinkedHashMap<>(requireGraph(region, graphArn).getTags());
    }

    public synchronized void tagGraph(String region, String graphArn, Map<String, String> tags) {
        DetectiveState state = requireGraph(region, graphArn);
        Map<String, String> merged = new LinkedHashMap<>(state.getTags());
        merged.putAll(tags);
        if (merged.size() > MAX_TAGS) {
            throw new AwsException("ValidationException",
                    "A behavior graph can have at most " + MAX_TAGS + " tags.", 400);
        }
        state.setTags(merged);
        states.put(region, state);
    }

    public synchronized void untagGraph(String region, String graphArn, List<String> tagKeys) {
        DetectiveState state = requireGraph(region, graphArn);
        Map<String, String> kept = new LinkedHashMap<>(state.getTags());
        tagKeys.forEach(kept::remove);
        state.setTags(kept);
        states.put(region, state);
    }

    /** Refuses a tag key AWS keeps for itself, before the request is checked against its model. */
    static void rejectReservedKeys(JsonNode tags) {
        for (String key : tags.propertyNames()) {
            if (key.regionMatches(true, 0, RESERVED_TAG_PREFIX, 0, RESERVED_TAG_PREFIX.length())) {
                throw new AwsException("BadRequestException", "Invalid tag key. Customers cannot set tag keys "
                        + "starting with aws: (case insensitive)", 400);
            }
        }
    }

    public synchronized void enableAdmin(String region, String callerAccountId, String accountId) {
        requireAccountId(accountId);
        Organization organization = organizationsService.describeOrganization(callerAccountId);
        if (!callerAccountId.equals(organization.getMasterAccountId())) {
            throw new AwsException("AccessDeniedException",
                    "Only the organization management account can designate the Detective administrator account.", 403);
        }
        boolean accountInOrganization = organizationsService.listAccounts(callerAccountId).stream()
                .anyMatch(account -> accountId.equals(account.getId()));
        if (!accountInOrganization) {
            throw new AwsException("ValidationException",
                    "AccountId must identify an account in the organization.", 400);
        }
        DetectiveState management = state(region);
        if (management.getAdminAccountId() != null && !management.getAdminAccountId().equals(accountId)) {
            throw new AwsException("ConflictException",
                    "A different Detective administrator account is already configured.", 409);
        }
        management.setAdminAccountId(accountId);
        states.put(region, management);

        DetectiveState delegated = states.getForAccount(accountId, region).orElseGet(DetectiveState::new);
        delegated.setAdminAccountId(accountId);
        if (!delegated.isGraph()) {
            openGraph(delegated);
        }
        states.putForAccount(accountId, region, delegated);
    }

    public synchronized void updateOrganizationConfiguration(String region, String graphArn, Boolean autoEnable) {
        DetectiveState state = requireGraph(region, graphArn);
        if (autoEnable != null) {
            state.setAutoEnable(autoEnable);
            states.put(region, state);
        }
    }

    public synchronized DetectiveMember createMember(String region, String graphArn,
                                                      String accountId, String emailAddress) {
        DetectiveState state = requireGraph(region, graphArn);
        requireAccountId(accountId);
        if (state.getMembers().containsKey(accountId)) {
            throw new AwsException("ConflictException",
                    "The account is already a member of the behavior graph.", 409);
        }
        if (state.getMembers().size() >= MAX_MEMBERS) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The behavior graph member quota has been exceeded.", 402);
        }
        DetectiveMember member = new DetectiveMember(accountId, emailAddress, ACCEPTED_BUT_DISABLED);
        state.getMembers().put(accountId, member);
        states.put(region, state);
        return member;
    }

    public synchronized void validateCreateMembers(String region, String graphArn, List<String> accountIds) {
        DetectiveState state = requireGraph(region, graphArn);
        int newMembers = 0;
        Set<String> seen = new HashSet<>();
        for (String accountId : accountIds) {
            requireAccountId(accountId);
            if (seen.add(accountId) && !state.getMembers().containsKey(accountId)) {
                newMembers++;
            }
        }
        if (state.getMembers().size() + newMembers > MAX_MEMBERS) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The behavior graph member quota has been exceeded.", 402);
        }
    }

    public synchronized DetectiveMember startMonitoring(String region, String accountId, String graphArn) {
        DetectiveState state = requireGraph(region, graphArn);
        requireAccountId(accountId);
        DetectiveMember member = state.getMembers().get(accountId);
        if (member == null) {
            throw new AwsException("ResourceNotFoundException", "Member account not found.", 404);
        }
        if (ENABLED.equals(member.getStatus())) {
            throw new AwsException("ConflictException",
                    "The member account is already contributing data to the behavior graph.", 409);
        }
        if (!ACCEPTED_BUT_DISABLED.equals(member.getStatus())) {
            throw new AwsException("ConflictException",
                    "The member account is not in a state that can start monitoring.", 409);
        }
        member.setStatus(ENABLED);
        states.put(region, state);
        return member;
    }

    public List<DetectiveMember> listMembers(String region, String graphArn) {
        return requireGraph(region, graphArn).getMembers().values().stream()
                .sorted(Comparator.comparing(DetectiveMember::getAccountId))
                .toList();
    }

    @Override
    public void clear() {
        states.clear();
    }

    /** The state of the graph {@code graphArn} names, which is the account's own in {@code region}. */
    public DetectiveState requireGraph(String region, String graphArn) {
        DetectiveState state = state(region);
        if (!isGraph(region, state, graphArn)) {
            throw new AwsException("ResourceNotFoundException", "Graph not found", 404);
        }
        return state;
    }

    private boolean isGraph(String region, DetectiveState state, String graphArn) {
        return state.isGraph() && graphArn(region, state).equals(graphArn);
    }

    private void openGraph(DetectiveState state) {
        state.setGraph(true);
        state.setGraphId(UUID.randomUUID().toString().replace("-", ""));
        state.setCreatedTime(clock.instant());
    }

    private String graphArn(String region, DetectiveState state) {
        String graphId = state.getGraphId() == null ? FIRST_GRAPH_ID : state.getGraphId();
        return AwsArnUtils.Arn.of("detective", region, regionResolver.getAccountId(), "graph:" + graphId).toString();
    }

    private static void requireAccountId(String accountId) {
        if (accountId == null || !accountId.matches("\\d{12}")) {
            throw new AwsException("ValidationException", "AccountId must be a 12 digit account ID.", 400);
        }
    }
}
