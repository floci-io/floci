package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.amplify.model.App;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The latest visits to the sites of each app, for its access logs. They are kept in memory only: AWS delivers access
 * logs on a best-effort basis too (Amplify Hosting User Guide, "Access logs").
 */
@ApplicationScoped
public class AmplifyVisits {

    static final int MAX_PER_APP = 10_000;

    private final Map<AppLife, Deque<Visited>> visits = new ConcurrentHashMap<>();

    /** One app from its creation to its deletion: a later app can have the same pinned id. */
    private record AppLife(String accountId, String appArn, double createTime) {
        static AppLife of(App app) {
            return new AppLife(AwsArnUtils.parse(app.getAppArn()).accountId(), app.getAppArn(), app.getCreateTime());
        }
    }

    /**
     * One answered request.
     *
     * @param label     the host's label for the branch, in lower case
     * @param host      the host without its port, as it was sent
     * @param query     the query as it was sent, or null for none
     * @param bytes     the length of the body that was sent
     * @param seconds   how long the answer took
     * @param requestId names the request, unique to it
     */
    record Visited(Instant at, String clientIp, int clientPort, String method, String label, String host, String path,
                   String query, int status, String referer, String userAgent, String forwardedFor, String scheme,
                   String httpVersion, String contentType, long bytes, double seconds, String requestId) {
    }

    void add(App app, Visited visited) {
        visits.compute(AppLife.of(app), (life, before) -> {
            Deque<Visited> kept = before == null ? new ArrayDeque<>() : before;
            if (kept.size() == MAX_PER_APP) {
                kept.removeFirst();
            }
            kept.addLast(visited);
            return kept;
        });
    }

    /** The visits from {@code start} to {@code end}, both included, to the branch {@code label} names or to all. */
    List<Visited> between(App app, Optional<String> label, Instant start, Instant end) {
        List<Visited> all = new ArrayList<>();
        visits.computeIfPresent(AppLife.of(app), (life, kept) -> {
            all.addAll(kept);
            return kept;
        });
        return all.stream()
                .filter(visited -> label.isEmpty() || label.get().equals(visited.label()))
                .filter(visited -> !visited.at().isBefore(start) && !visited.at().isAfter(end))
                .toList();
    }

    void deleteOfApp(App app) {
        visits.remove(AppLife.of(app));
    }

    void deleteOfAccount(String accountId) {
        visits.keySet().removeIf(life -> life.accountId().equals(accountId));
    }

    void clear() {
        visits.clear();
    }
}
