package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The resource-based policy of a Lambda layer version: AddLayerVersionPermission, RemoveLayerVersionPermission and
 * GetLayerVersionPolicy, through which a layer's owner grants other accounts, an organization or everyone
 * {@code lambda:GetLayerVersion} on one of its versions ("To use a layer in another account, the owner of that account
 * must grant your account permission in a resource-based policy", Lambda Developer Guide). The statements are kept
 * with the version, in the order they were added, and go with it when it is deleted.
 *
 * <p>The refusals are AWS's own, as its fidelity checks record them (aws/aws-emulator-evaluation-suite,
 * {@code behavioral/lambda/check_layer_permission_lifecycle.py} and its neighbours): a version that never had a policy
 * and one whose every statement was removed answer GetLayerVersionPolicy differently, a statement id already in the
 * policy is a conflict that leaves the revision as it was, and a revision id other than the policy's latest is refused
 * before anything changes.
 */
@ApplicationScoped
public class LambdaLayerPolicyService {

    private static final Logger LOG = Logger.getLogger(LambdaLayerPolicyService.class);

    /** The botocore model's constraints on the request members, which the service checks in member order. */
    private static final String STATEMENT_ID_PATTERN = "([a-zA-Z0-9-_]+)";
    private static final int STATEMENT_ID_MAX_LENGTH = 100;
    private static final String ACTION_PATTERN = "lambda:GetLayerVersion";
    private static final int ACTION_MAX_LENGTH = 22;
    private static final String PRINCIPAL_PATTERN = "\\d{12}|\\*|arn:(aws[a-zA-Z-]*):iam::\\d{12}:root";
    private static final String ORGANIZATION_ID_PATTERN = "o-[a-z0-9]{10,32}";
    private static final int ORGANIZATION_ID_MAX_LENGTH = 34;
    private static final Pattern ACCOUNT_ID = Pattern.compile("\\d{12}");
    /** The size a layer version's policy may reach, as AWS's PolicyLengthExceededException names it. */
    static final int POLICY_SIZE_LIMIT = 20480;

    private static final String NO_POLICY = "No policy is associated with the given resource.";
    private static final String STALE_REVISION = "The Revision Id provided does not match the latest Revision Id. "
            + "Call the GetLayerPolicy API to retrieve the latest Revision Id";

    private final LambdaLayerService layerService;
    private final LambdaLayerStore layerStore;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public LambdaLayerPolicyService(LambdaLayerService layerService, LambdaLayerStore layerStore,
                                    RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.layerService = layerService;
        this.layerStore = layerStore;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    /** A statement added to a version's policy, as JSON, and the policy's new revision. */
    public record Added(String statement, String revisionId) {
    }

    /** A version's policy, as JSON, and its revision. */
    public record Policy(String policy, String revisionId) {
    }

    public Added addLayerVersionPermission(String region, String layerName, long versionNumber,
                                           Map<String, Object> request, String revisionId) {
        String statementId = text(request, "StatementId");
        String action = text(request, "Action");
        String principal = text(request, "Principal");
        String organizationId = text(request, "OrganizationId");
        List<String> violations = new ArrayList<>();
        violation(violations, "statementId", statementId, STATEMENT_ID_PATTERN, STATEMENT_ID_MAX_LENGTH, true);
        violation(violations, "action", action, ACTION_PATTERN, ACTION_MAX_LENGTH, true);
        violation(violations, "principal", principal, PRINCIPAL_PATTERN, Integer.MAX_VALUE, true);
        violation(violations, "organizationId", organizationId, ORGANIZATION_ID_PATTERN,
                ORGANIZATION_ID_MAX_LENGTH, false);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
        if (organizationId != null && !"*".equals(principal)) {
            throw new AwsException("InvalidParameterValueException",
                    "If organization id is specified then principal should be *", 400);
        }
        LambdaLayerVersion found = version(region, layerName, versionNumber);
        synchronized (lock(found)) {
            LambdaLayerVersion version = version(region, layerName, versionNumber);
            requireRevision(version, revisionId);
            List<Map<String, Object>> statements = version.getPolicy() == null ? new ArrayList<>()
                    : new ArrayList<>(version.getPolicy());
            if (statements.stream().anyMatch(statement -> statementId.equals(statement.get("Sid")))) {
                throw new AwsException("ResourceConflictException", "The statement id (" + statementId
                        + ") provided already exists. Please provide a new statement id, or remove the existing "
                        + "statement.", 409);
            }
            Map<String, Object> statement = statement(version, statementId, action, principal, organizationId);
            statements.add(statement);
            int size = json(document(statements)).length();
            if (size > POLICY_SIZE_LIMIT) {
                throw new AwsException("PolicyLengthExceededException", "The final policy size (" + size
                        + ") is bigger than the limit (" + POLICY_SIZE_LIMIT + ").", 400);
            }
            version.setPolicy(statements);
            version.setPolicyRevisionId(UUID.randomUUID().toString());
            save(version);
            LOG.infov("Added permission {0} to layer version {1}", statementId, version.getLayerVersionArn());
            return new Added(json(statement), version.getPolicyRevisionId());
        }
    }

    /** The version's policy and the revision it was written with, read under the lock its writers hold. */
    public Policy getLayerVersionPolicy(String region, String layerName, long versionNumber) {
        LambdaLayerVersion found = version(region, layerName, versionNumber);
        synchronized (lock(found)) {
            LambdaLayerVersion version = version(region, layerName, versionNumber);
            if (version.getPolicy() == null) {
                throw new AwsException("ResourceNotFoundException", NO_POLICY, 404);
            }
            if (version.getPolicy().isEmpty()) {
                throw new AwsException("ResourceNotFoundException",
                        "Layer version " + version.getLayerVersionArn() + " does not have any resource policy.", 404);
            }
            return new Policy(json(document(version.getPolicy())), version.getPolicyRevisionId());
        }
    }

    public void removeLayerVersionPermission(String region, String layerName, long versionNumber, String statementId,
                                             String revisionId) {
        LambdaLayerVersion found = version(region, layerName, versionNumber);
        synchronized (lock(found)) {
            LambdaLayerVersion version = version(region, layerName, versionNumber);
            if (version.getPolicy() == null || version.getPolicy().isEmpty()) {
                throw new AwsException("ResourceNotFoundException", NO_POLICY, 404);
            }
            requireRevision(version, revisionId);
            List<Map<String, Object>> statements = new ArrayList<>(version.getPolicy());
            if (!statements.removeIf(statement -> Objects.equals(statementId, statement.get("Sid")))) {
                throw new AwsException("ResourceNotFoundException", NO_POLICY, 404);
            }
            version.setPolicy(statements);
            version.setPolicyRevisionId(UUID.randomUUID().toString());
            save(version);
            LOG.infov("Removed permission {0} from layer version {1}", statementId, version.getLayerVersionArn());
        }
    }

    /**
     * The statements of the policy of the layer version {@code layerVersionArn} names, in the account and Region the
     * ARN names; empty for a version with none, or none stored.
     */
    public List<Map<String, Object>> policyStatements(String layerVersionArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(layerVersionArn);
        String[] parts = arn.resource().split(":");
        if (parts.length != 3 || !"layer".equals(parts[0])) {
            return List.of();
        }
        long number;
        try {
            number = Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            return List.of();
        }
        return layerStore.getForAccount(arn.accountId(), arn.region(), parts[1], number)
                .map(LambdaLayerVersion::getPolicy)
                .orElse(List.of());
    }

    /** The caller's layer version the name or ARN and the number select, refused as AWS refuses a missing one. */
    private LambdaLayerVersion version(String region, String layerName, long versionNumber) {
        try {
            return layerService.getLayerVersion(region, layerName, versionNumber);
        } catch (AwsException e) {
            if (!"ResourceNotFoundException".equals(e.getErrorCode())) {
                throw e;
            }
            String layerArn = AwsArnUtils.looksLikeArn(layerName) ? layerName
                    : AwsArnUtils.Arn.of("lambda", region, regionResolver.getAccountId(), "layer:" + layerName)
                            .toString();
            throw new AwsException("ResourceNotFoundException",
                    "Layer version " + layerArn + ":" + versionNumber + " does not exist.", 404);
        }
    }

    private static void requireRevision(LambdaLayerVersion version, String revisionId) {
        if (revisionId != null && !revisionId.equals(version.getPolicyRevisionId())) {
            throw new AwsException("PreconditionFailedException", STALE_REVISION, 412);
        }
    }

    private Map<String, Object> statement(LambdaLayerVersion version, String statementId, String action,
                                          String principal, String organizationId) {
        Map<String, Object> statement = new LinkedHashMap<>();
        statement.put("Sid", statementId);
        statement.put("Effect", "Allow");
        statement.put("Principal", principal(principal, AwsArnUtils.parse(version.getLayerVersionArn()).region()));
        statement.put("Action", action);
        statement.put("Resource", version.getLayerVersionArn());
        if (organizationId != null) {
            statement.put("Condition", Map.of("StringEquals",
                    Map.of(IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ORG_ID), organizationId)));
        }
        return statement;
    }

    /**
     * The statement's Principal as AWS writes it: an account as that account's root ARN, an ARN as itself, both under
     * {@code AWS}, and {@code *} as given.
     */
    private Object principal(String principal, String region) {
        if (ACCOUNT_ID.matcher(principal).matches()) {
            String partition = regionResolver.partitionForRegion(region);
            return Map.of("AWS", AwsArnUtils.Arn.global(partition, "iam", principal, "root").toString());
        }
        return "*".equals(principal) ? principal : Map.of("AWS", principal);
    }

    private static Map<String, Object> document(List<Map<String, Object>> statements) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("Version", "2012-10-17");
        document.put("Id", "default");
        document.put("Statement", statements);
        return document;
    }

    private void save(LambdaLayerVersion version) {
        layerStore.save(AwsArnUtils.parse(version.getLayerVersionArn()).region(), version);
    }

    /**
     * The version's lock, which its deletion holds too ({@link LambdaLayerService#versionLock}): each change re-reads
     * the version under it, so a version deleted meanwhile is refused as missing rather than saved back.
     */
    private Object lock(LambdaLayerVersion version) {
        return layerService.versionLock(version.getLayerVersionArn());
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize the layer version policy", e);
        }
    }

    private static String text(Map<String, Object> request, String member) {
        Object value = request == null ? null : request.get(member);
        return value instanceof String s ? s : null;
    }

    private static void violation(List<String> violations, String path, String value, String pattern, int maxLength,
                                  boolean required) {
        if (value == null) {
            if (required) {
                violations.add(SmithyValidationErrors.notNull(path));
            }
            return;
        }
        if (value.length() > maxLength) {
            violations.add(SmithyValidationErrors.lengthOutOfRange(path, value, 1, maxLength));
        }
        if (!Pattern.compile(pattern).matcher(value).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, value, pattern));
        }
    }
}
