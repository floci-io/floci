package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.securityhub.model.SecurityHubActionTarget;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** The custom action targets of an account in a Region. */
@ApplicationScoped
public class ActionTargetService implements Resettable {

    /** "Can contain up to 20 alphanumeric characters" and "Can contain up to 20 characters" (API Reference). */
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9]{1,20}");
    private static final int MAX_NAME_LENGTH = 20;
    private static final int MAX_TARGETS = 50;

    private final AccountAwareStorageBackend<SecurityHubActionTarget> targets;
    private final SecurityHubService securityHubService;
    private final RegionResolver regionResolver;

    @Inject
    public ActionTargetService(StorageFactory storageFactory, SecurityHubService securityHubService,
                               RegionResolver regionResolver) {
        this.targets = storageFactory.create("securityhub", "securityhub-action-targets.json",
                new TypeReference<Map<String, SecurityHubActionTarget>>() {});
        this.securityHubService = securityHubService;
        this.regionResolver = regionResolver;
    }

    public synchronized String create(String region, JsonNode request) {
        securityHubService.requireSubscribed(region);
        SecurityHubRequestShapes.check("CreateActionTarget", request);
        String id = JsonNodes.asText(request.path("Id"));
        String name = JsonNodes.asText(request.path("Name"));
        if (!ID.matcher(id).matches()) {
            throw SecurityHubService.invalid("Id must contain up to 20 alphanumeric characters.");
        }
        checkName(name);
        String arn = prefix(region) + id;
        if (targets.get(arn).isPresent()) {
            throw SecurityHubService.conflict("Action with Id: " + id + " already exists");
        }
        if (inRegion(region).size() >= MAX_TARGETS) {
            throw SecurityHubService.limitExceeded("An account can have at most " + MAX_TARGETS
                    + " custom actions in a Region.");
        }
        targets.put(arn, new SecurityHubActionTarget(arn, name, JsonNodes.asText(request.path("Description"))));
        return arn;
    }

    /** All the targets, or those of the ARNs named; one that does not exist is left out. */
    public PaginatedResult<SecurityHubActionTarget> describe(String region, JsonNode request) {
        securityHubService.requireSubscribed(region);
        SecurityHubRequestShapes.check("DescribeActionTargets", request);
        Set<String> arns = new TreeSet<>(JsonNodes.asTexts(request.path("ActionTargetArns")));
        List<SecurityHubActionTarget> found = inRegion(region).stream()
                .filter(target -> arns.isEmpty() || arns.contains(target.arn())).toList();
        return SecurityHubPages.page(found, SecurityHubActionTarget::arn, request,
                "DescribeActionTargets:" + prefix(region) + ":" + String.join(",", arns));
    }

    public synchronized void update(String region, String arn, JsonNode request) {
        SecurityHubRequestShapes.check("UpdateActionTarget", request);
        SecurityHubActionTarget target = require(region, arn);
        String name = JsonNodes.asText(request.path("Name"), target.name());
        checkName(name);
        targets.put(arn, new SecurityHubActionTarget(arn, name,
                JsonNodes.asText(request.path("Description"), target.description())));
    }

    public synchronized void delete(String region, String arn) {
        require(region, arn);
        targets.delete(arn);
    }

    @Override
    public void clear() {
        targets.clear();
    }

    private SecurityHubActionTarget require(String region, String arn) {
        securityHubService.requireSubscribed(region);
        if (!arn.startsWith(prefix(region))) {
            throw unknown(arn);
        }
        return targets.get(arn).orElseThrow(() -> unknown(arn));
    }

    private static AwsException unknown(String arn) {
        return SecurityHubService.notFound("Given Arn: " + arn + " does not exist");
    }

    private List<SecurityHubActionTarget> inRegion(String region) {
        return targets.scanForAccount(regionResolver.getAccountId(), arn -> arn.startsWith(prefix(region))).stream()
                .sorted(Comparator.comparing(SecurityHubActionTarget::arn)).toList();
    }

    private String prefix(String region) {
        return regionResolver.buildArn("securityhub", region, "action/custom/");
    }

    private static void checkName(String name) {
        if (name.length() > MAX_NAME_LENGTH) {
            throw SecurityHubService.invalid("Name must contain up to " + MAX_NAME_LENGTH + " characters.");
        }
    }
}
