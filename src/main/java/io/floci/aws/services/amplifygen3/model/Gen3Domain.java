package io.floci.aws.services.amplifygen3.model;

import io.floci.aws.core.common.AwsArnUtils;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A custom domain of an app.
 *
 * @param target     the host the domain's routing record leads to
 * @param root       whether the domain is a zone's own name, so its routing record is an alias and no CNAME
 * @param validation the record that proves the domain to ACM, or null when ACM refuses a certificate at once
 * @param challenge  the value of the TXT record that proves its owner, or null when the domain is used nowhere else
 * @param zone       the hosted zone Amplify writes the records to, or null when the caller manages them
 * @param issued     whether the certificate is there, which it stays when its record is removed
 * @param failure    why it failed, or null
 * @param since      when Amplify began to look for the records
 */
@RegisterForReflection
public record Gen3Domain(String accountId, String region, String appName, String domainName, String arn,
                         String management, Routing routing, String target, boolean root, Validation validation,
                         String challenge, Zone zone, String status, boolean issued, Failure failure, double since,
                         double createdAt, double updatedAt, Map<String, String> tags) {

    public static final String ROUTE_53 = "ROUTE_53";
    public static final String NS_DELEGATION = "NS_DELEGATION";

    public static final String CREATING = "CREATING";
    public static final String PENDING_NS_DELEGATION = "PENDING_NS_DELEGATION";
    public static final String PENDING_CERTIFICATE_VALIDATION = "PENDING_CERTIFICATE_VALIDATION";
    public static final String PENDING_OWNERSHIP_VALIDATION = "PENDING_OWNERSHIP_VALIDATION";
    public static final String PENDING_DNS_VALIDATION = "PENDING_DNS_VALIDATION";
    public static final String ACTIVE = "ACTIVE";
    public static final String CREATE_FAILED = "CREATE_FAILED";

    /** To an alias, or else a redirect to {@code targetUrl} with the status code {@code redirectStatus}. */
    @RegisterForReflection
    public record Routing(String aliasArn, String targetUrl, Integer redirectStatus) {
    }

    @RegisterForReflection
    public record Validation(String name, String target) {
    }

    /** @param routed whether the routing record in it is Amplify's */
    @RegisterForReflection
    public record Zone(String id, List<String> nameServers, boolean routed) {
    }

    /** @param code the API's reason code, or null when none of them says it */
    @RegisterForReflection
    public record Failure(String code, String message) {
    }

    /** What the ARN of a domain names: {@code app/<app>/domain/<domain>}. */
    public record Named(String region, String app, String domain) {

        /** Empty for what is no ARN of a domain, which names nothing. */
        public static Optional<Named> find(String arn) {
            if (!AwsArnUtils.isArnFor(arn, "amplifygen3")) {
                return Optional.empty();
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            String[] path = parsed.resource().split("/");
            return path.length == 4 && "app".equals(path[0]) && "domain".equals(path[2])
                    ? Optional.of(new Named(parsed.region(), path[1], path[3])) : Optional.empty();
        }
    }

    /** Whether nothing is waited for any more. */
    public boolean settled() {
        return ACTIVE.equals(status) || CREATE_FAILED.equals(status);
    }

    public Gen3Domain withStatus(String newStatus, boolean nowIssued, Failure reason) {
        return new Gen3Domain(accountId, region, appName, domainName, arn, management, routing, target, root,
                validation, challenge, zone, newStatus, nowIssued, reason, since, createdAt, updatedAt, tags);
    }

    public Gen3Domain withZone(Zone written) {
        return new Gen3Domain(accountId, region, appName, domainName, arn, management, routing, target, root,
                validation, challenge, written, status, issued, failure, since, createdAt, updatedAt, tags);
    }

    public Gen3Domain withRouting(Routing changed, double now) {
        return new Gen3Domain(accountId, region, appName, domainName, arn, management, changed, target, root,
                validation, challenge, zone, status, issued, failure, since, createdAt, now, tags);
    }

    /** Looks for the records again, with the time that takes from {@code now} on. */
    public Gen3Domain retried(double now) {
        return new Gen3Domain(accountId, region, appName, domainName, arn, management, routing, target, root,
                validation, challenge, zone, CREATING, issued, null, now, createdAt, now, tags);
    }

    public Gen3Domain withTags(Map<String, String> changed) {
        return new Gen3Domain(accountId, region, appName, domainName, arn, management, routing, target, root,
                validation, challenge, zone, status, issued, failure, since, createdAt, updatedAt, changed);
    }
}
