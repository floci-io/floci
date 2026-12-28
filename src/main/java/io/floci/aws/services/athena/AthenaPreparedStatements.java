package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.athena.model.PreparedStatement;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The prepared statements of each workgroup, kept per account and Region. {@link AthenaService} checks the workgroup
 * and holds it in place while one is written, so a statement is never stored for a deleted workgroup.
 */
@ApplicationScoped
public class AthenaPreparedStatements {

    /** https://docs.aws.amazon.com/athena/latest/ug/querying-with-prepared-statements-querying.html */
    static final int MAX_PER_WORKGROUP = 1000;

    private final StorageBackend<String, PreparedStatement> statements;
    private final RegionResolver regionResolver;
    private final Clock clock;

    @Inject
    public AthenaPreparedStatements(StorageFactory storageFactory, RegionResolver regionResolver, Clock clock) {
        this.statements = storageFactory.create("athena", "athena-prepared-statements.json", new TypeReference<>() {});
        this.regionResolver = regionResolver;
        this.clock = clock;
    }

    public synchronized void create(String region, String workGroup, String name, String query, String description) {
        if (find(region, workGroup, name).isPresent()) {
            // The message ends in a space on AWS too.
            throw AthenaErrors.invalidInput(
                    "Prepared Statement " + name + " already exists in WorkGroup " + workGroup + " ");
        }
        if (inWorkGroup(region, workGroup).size() >= MAX_PER_WORKGROUP) {
            throw AthenaErrors.invalidInput("Cannot create prepared statement " + name + ". The number of prepared "
                    + "statements in this workgroup exceeds the limit of " + MAX_PER_WORKGROUP + ".");
        }
        store(region, workGroup, name, query, description);
    }

    /** Runs {@code PREPARE}: creates the statement, or gives the one of that name the new query. */
    public synchronized void prepare(String region, String workGroup, String name, String query) {
        PreparedStatement previous = find(region, workGroup, name).orElse(null);
        if (previous == null) {
            create(region, workGroup, name, query, null);
        } else {
            store(region, workGroup, name, query, previous.description());
        }
    }

    /** Replaces the query of a statement, and its description when {@code description} is given. */
    public synchronized void update(String region, String workGroup, String name, String query, String description) {
        // The message ends in a space on AWS too.
        PreparedStatement previous = find(region, workGroup, name).orElseThrow(() -> notFound(
                "Prepared Statement " + name + " does not exist in WorkGroup " + workGroup + " "));
        store(region, workGroup, name, query, description == null ? previous.description() : description);
    }

    public synchronized void delete(String region, String workGroup, String name) {
        if (find(region, workGroup, name).isEmpty()) {
            throw notFound("PreparedStatement " + name + " was not found in WorkGroup " + workGroup);
        }
        statements.delete(key(region, workGroup, name));
    }

    /** Deletes every statement of a workgroup that is being deleted. */
    synchronized void deleteAll(String region, String workGroup) {
        for (PreparedStatement statement : inWorkGroup(region, workGroup)) {
            statements.delete(key(region, workGroup, statement.statementName()));
        }
    }

    public Optional<PreparedStatement> find(String region, String workGroup, String name) {
        return statements.get(key(region, workGroup, name));
    }

    public PreparedStatement get(String region, String workGroup, String name) {
        return find(region, workGroup, name).orElseThrow(() -> notFound("No Prepared Statement with statement name "
                + name + " exists in WorkGroup " + workGroup));
    }

    public Map<String, Object> batchGet(String region, String workGroup, List<String> names) {
        List<PreparedStatement> found = new ArrayList<>();
        List<Map<String, String>> unprocessed = new ArrayList<>();
        for (String name : names) {
            find(region, workGroup, name).ifPresentOrElse(found::add,
                    () -> unprocessed.add(Map.of("StatementName", name, "ErrorCode", "STATEMENTNAME_NOT_FOUND",
                            "ErrorMessage", "PreparedStatement " + name + " was not found")));
        }
        return Map.of("PreparedStatements", found, "UnprocessedPreparedStatementNames", unprocessed);
    }

    /** A page of the workgroup's statements in name order, each as its name and the time it last changed. */
    public Map<String, Object> list(String region, String workGroup, Integer maxResults, String nextToken) {
        int limit = maxResults == null ? AthenaService.DEFAULT_PAGE_SIZE : maxResults;
        PaginatedResult<PreparedStatement> page = Pagination.paginate(inWorkGroup(region, workGroup),
                PreparedStatement::statementName, limit, nextToken,
                "ListPreparedStatements:" + regionResolver.getAccountId() + ":" + region + ":" + workGroup,
                token -> AthenaErrors.invalidInput("The nextPageToken is malformed: " + token));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("PreparedStatements", page.items().stream()
                .map(statement -> new PreparedStatement(statement.statementName(), null, null, null,
                        statement.lastModifiedTime()))
                .toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    private void store(String region, String workGroup, String name, String query, String description) {
        statements.put(key(region, workGroup, name),
                new PreparedStatement(name, query, workGroup, description, clock.instant()));
    }

    private List<PreparedStatement> inWorkGroup(String region, String workGroup) {
        String prefix = key(region, workGroup, "");
        return statements.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(PreparedStatement::statementName))
                .toList();
    }

    /** Neither a Region nor a workgroup's name holds a colon, so no two statements share a key. */
    private static String key(String region, String workGroup, String name) {
        return region + ":" + workGroup + ":" + name;
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 400);
    }
}
