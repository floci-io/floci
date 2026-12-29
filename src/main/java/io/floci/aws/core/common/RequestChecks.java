package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a JSON request needs from IAM, read as the enforcement filter reads the same request made directly, for a call
 * that is not an HTTP request of its own: a state machine's task to its integrated service, made as the role the task
 * runs as. That is the operation's action on each resource it names ({@link RequestResources#ofBody}), or on
 * {@code *} when it names none, as the filter falls back to, with the tags it carries where the action takes them;
 * {@code iam:PassRole} on each role it passes ({@link PassedRoles}), with {@code iam:PassedToService}; and the
 * service's tagging action on what it creates, for each set of tags it carries ({@link TagOnCreate}). An operation AWS
 * authorizes by actions its request's parts each take is checked as each of them instead ({@link #partChecks}), and
 * each action the operation needs beside its own as the request sets it is checked too ({@link #companionChecks}). A
 * Resource Groups Tagging API write is also checked, for each resource it names, as its handler checks it
 * ({@link #taggingApiChecks}). A regeneration of any of those tables moves the call and the direct request together.
 */
public final class RequestChecks {

    /**
     * The Resource Groups Tagging API's writes, with the sides of each resource's tagging each needs and the members of
     * its request naming the resources and the tags, as the generated per-entry rows give them
     * ({@link IamAuthorizedActions#taggingWrites}), the rows the writes' handler reads the sides from.
     */
    static final Map<String, List<IamAuthorizedActions.TaggingWrite>> TAGGING_API_WRITES =
            IamAuthorizedActions.taggingWrites();

    /**
     * One action on one resource, with the condition keys the request gives it, and the part of the request it checks
     * ({@link RequestResources.Target#element}), a DynamoDB transaction's item or a PartiQL statement, whose own keys
     * only its service's reader reads; null for a check of the request itself. A check of {@code anyAction} is one of
     * several actions any one of which will do ({@link TagOnCreate.Tagging#anyTagging}): the request passes them where
     * every check of any one of those actions passes, as every other check must.
     */
    public record Check(String action, String resource, Map<String, List<String>> context, JsonNode part,
                        boolean anyAction) {

        public Check(String action, String resource, Map<String, List<String>> context) {
            this(action, resource, context, null, false);
        }

        public Check(String action, String resource, Map<String, List<String>> context, JsonNode part) {
            this(action, resource, context, part, false);
        }
    }

    private RequestChecks() {
    }

    /**
     * The checks a JSON request for {@code operation}, as {@code <namespace>:<Operation>}, needs in the partition,
     * Region and account given, {@code stored} finding what it names by name ({@link StoredResourceArns}); none for an
     * operation the request-resource table does not read. A role given by name is the account's of that name.
     */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored) {
        return of(operation, body, partition, region, accountId, stored, null);
    }

    /**
     * {@link #of(String, JsonNode, String, String, String, StoredResourceArns)}, {@code roles} finding the roles the
     * request passes as a direct request's are found; without it a role given by name is the account's of that name.
     */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored, PassedRoleLookups roles) {
        return of(operation, SentRequest.json(body), partition, region, accountId, stored, roles);
    }

    /**
     * {@link #of(String, JsonNode, String, String, String, StoredResourceArns, PassedRoleLookups)}, for a JSON request
     * or a Query request's form ({@link SentRequest}), the form read as the filter reads the same request made
     * directly: each tag of a CreateTopic's numbered {@code Tags} needs {@code sns:TagResource}, and a role an
     * attribute of its {@code Attributes} map names {@code iam:PassRole}.
     */
    public static List<Check> of(String operation, SentRequest request, String partition, String region,
                                 String accountId, StoredResourceArns stored, PassedRoleLookups roles) {
        if (!RequestResources.reads(operation)) {
            return List.of();
        }
        int colon = operation.indexOf(':');
        String action = IamAuthorizedActions.actionFor(operation.substring(0, colon), operation.substring(colon + 1));
        List<String> named = RequestResources.actsOnNoResource(operation) ? List.of()
                : RequestResources.ofRequest(operation, request, partition, region, accountId, stored);
        // A request naming none of its resources is checked on *, as the filter checks it.
        List<String> resources = named.isEmpty() ? List.of("*") : named;
        Optional<TagOnCreate.Tagging> tagging = request.form().isEmpty()
                ? TagOnCreate.ofBody(operation, request.body()) : TagOnCreate.ofForm(operation, request.form());
        // The operation's own action takes the tags where the table says it does, once for each reading of them.
        List<Map<String, List<String>>> contexts = tagging.filter(TagOnCreate.Tagging::requestTags)
                .map(TagOnCreate::requestTagContexts).filter(found -> !found.isEmpty()).orElse(List.of(Map.of()));
        List<Check> checks = new ArrayList<>();
        if (RequestResources.checkedByParts(operation)) {
            checks.addAll(partChecks(operation, action, request, contexts, partition, region, accountId, stored));
        } else {
            for (String resource : resources) {
                contexts.forEach(context -> checks.add(new Check(action, resource, Map.copyOf(context))));
            }
        }
        checks.addAll(passedRoles(operation, request, partition, region, accountId, roles));
        // Where any one of the tagging actions will do, each one's checks say so, as the filter decides them.
        boolean anyTagging = tagging.filter(TagOnCreate.Tagging::anyTagging).isPresent();
        for (String tagAction : tagging.map(TagOnCreate.Tagging::actions).orElse(List.of())) {
            tagChecks(operation, request, tagging.get(), tagAction, tagging.get().checked(), resources, partition,
                    region, accountId, stored).forEach(check -> checks.add(new Check(check.action(), check.resource(),
                    check.context(), check.part(), anyTagging)));
        }
        // A member AWS checks a tagging action of its own for is checked for that action alone, as the filter does.
        for (TagOnCreate.Scoped scoped : tagging.map(TagOnCreate.Tagging::scoped).orElse(List.of())) {
            checks.addAll(tagChecks(operation, request, tagging.get(), scoped.action(), scoped.sets(), resources,
                    partition, region, accountId, stored));
        }
        checks.addAll(companionChecks(operation, request, contexts, resources, partition, region, accountId));
        checks.addAll(taggingApiChecks(operation, request));
        return List.copyOf(checks);
    }

    /** Whether {@code operation} is a Resource Groups Tagging API write, which {@link #taggingApiChecks} checks. */
    public static boolean taggingApiWrite(String operation) {
        return TAGGING_API_WRITES.containsKey(operation);
    }

    /**
     * The checks a Resource Groups Tagging API write needs on each resource it names, beside its own action on
     * {@code *}, as its handler makes them: the actions the authorized-actions table gives the operation on each entry,
     * chosen by the resource's type from the tagging API action table
     * ({@link IamAuthorizedActions.PerEntry#byResourceType}, {@link TaggingApiActions}), with the keys the request
     * gives it, {@code aws:RequestTag/<key>} and {@code aws:TagKeys} for the tags it writes or {@code aws:TagKeys} for
     * the keys it removes. The table names the members of the request holding each
     * ({@link IamAuthorizedActions.TaggingWrite}). A resource the tables give no action for has no check beside the
     * write's own. Where the handler answers a refused resource in its entry of {@code FailedResourcesMap} and writes
     * the others, a call checked so is refused whole: no service calls the tagging API as a role yet, and the refusal
     * never lets through what the direct request would refuse.
     */
    private static List<Check> taggingApiChecks(String operation, SentRequest request) {
        List<Check> checks = new ArrayList<>();
        for (IamAuthorizedActions.TaggingWrite write : TAGGING_API_WRITES.getOrDefault(operation, List.of())) {
            // Read as the handler reads them (TaggingApiMembers); a member it would answer as missing names nothing.
            Map<String, String> tags = TaggingApiMembers.tagsOrNull(member(request, write.tags()));
            List<String> tagKeys = TaggingApiMembers.stringsOrNull(member(request, write.tagKeys()));
            List<String> arns = TaggingApiMembers.stringsOrNull(member(request, write.resources()));
            for (String arn : arns == null ? List.<String>of() : arns) {
                TaggingApiActions.needed(arn, write.side()).forEach(needed -> checks.add(new Check(needed.action(),
                        arn, Map.copyOf(needed.conditions(tags == null ? Map.of() : tags,
                                tagKeys == null ? List.of() : tagKeys)))));
            }
        }
        return checks;
    }

    /** The member of the request's body the table names, null where the table names none or the request has no body. */
    private static JsonNode member(SentRequest request, String name) {
        return name == null || request.body() == null ? null : request.body().get(name);
    }

    /**
     * The checks of an operation AWS authorizes by actions its request's parts each take, as the filter makes them:
     * each part's action on what it names ({@link RequestResources#targetsOfBody}), KMS's ReEncrypt as
     * {@code kms:ReEncryptFrom} on its source key and {@code kms:ReEncryptTo} on its destination key, each of a
     * DynamoDB transaction's items as the action of its kind on its table, and each PartiQL statement as the action of
     * its verb on what it names, that part carried for its own keys. A request naming nothing of any is checked as the
     * operation's own action on {@code *}, with each action the table checks on the same resources
     * ({@link RequestResources#checkedWith}). The operation's own action, where it is one of those, is checked with
     * {@code contexts}, the keys its request's tags give it. A part taking a key of whether the parts are checked on
     * the same resource ({@code kms:ReEncryptOnSameKey}) has it from the resources of all of them.
     */
    private static List<Check> partChecks(String operation, String action, SentRequest request,
                                          List<Map<String, List<String>>> contexts, String partition, String region,
                                          String accountId, StoredResourceArns stored) {
        List<RequestResources.Target> targets = RequestResources.targetsOf(operation, request, partition, region,
                accountId, stored);
        if (targets.isEmpty()) {
            targets = RequestResources.checkedWith(operation, action).stream()
                    .map(checked -> new RequestResources.Target(checked, List.of("*"), null)).toList();
        }
        List<List<String>> partResources = targets.stream().map(RequestResources.Target::resources).toList();
        List<Check> checks = new ArrayList<>();
        for (RequestResources.Target target : targets) {
            boolean ownAction = target.action().equals(action) && target.element() == null;
            List<Map<String, List<String>>> partContexts = IamConditionContextResolver.withSameResourceKeys(
                    ownAction ? contexts : List.of(Map.of()), target.action(), partResources);
            for (String resource : target.resources()) {
                partContexts.forEach(context -> checks.add(new Check(target.action(), resource, Map.copyOf(context),
                        target.element())));
            }
        }
        return checks;
    }

    /**
     * The checks of each action the generated table gives the operation beside its own ({@link
     * IamAuthorizedActions.Companion}), as the filter makes them for the same request: one
     * the table gives every request of the operation ({@code cloudwatch:ListMetrics} beside a QueryMetrics), and one a
     * member calls for where the request names it, or gives it one of the companion's values at a path into it:
     * a CreateSecret naming {@code AddReplicaRegions} needs {@code secretsmanager:ReplicateSecretToRegions}. Each is
     * checked on what the operation is checked on, those of its own types among them, or that the operation creates,
     * where it takes types of its own, and what the request names at its paths where it reads them, or where a key
     * reads its resource ({@link IamAuthorizedActions.Companion#keyResource}), none being none to check; with
     * {@code contexts}, the keys the request's tags give the operation's own action. One the table checks
     * on {@code *} is so checked, with the keys the request gives it, and one checked in the Region a value names
     * ({@link IamAuthorizedActions.Companion#regions}) on the operation's resource of its types in that Region, with
     * them too: a CreateEmailIdentity replicating a parent identity's signing key needs
     * {@code ses:ReplicateEmailIdentityDkimSigningKey} on the parent. A member sent in a header, a query parameter or a
     * label of a URI is none the request sets, and a value only a copy's source or the caller carries is none either,
     * nor is one a resource's record holds ({@link IamAuthorizedActions.Companion#held}), or what a companion's own
     * service asks another for on what one holds ({@link IamAuthorizedActions.Companion#forwarded}), which only the
     * filter reads. A companion that another action may stand in for ({@link IamAuthorizedActions.Companion#or}) gives
     * a check of each, any one of which will do.
     */
    private static List<Check> companionChecks(String operation, SentRequest request,
                                               List<Map<String, List<String>>> contexts, List<String> resources,
                                               String partition, String region, String accountId) {
        List<Check> checks = new ArrayList<>();
        for (IamAuthorizedActions.Companion companion : IamAuthorizedActions.companions(operation)) {
            if (companion.keyResource() != null) {
                for (String resource : IamConditionContextResolver.placedResourceArns(operation,
                        companion.keyResource(), request::values, partition, region, accountId)) {
                    contexts.forEach(context -> checks.add(new Check(companion.action(), resource,
                            Map.copyOf(context))));
                }
                continue;
            }
            if (companion.member() == null && !companion.always() || companion.source() || companion.copied()
                    || companion.held() != null || !setIn(operation, companion, request)) {
                continue;
            }
            Map<String, List<String>> keys = new LinkedHashMap<>();
            companion.keys().forEach((key, given) -> {
                List<String> values = given.valuesFor(request::values, region);
                if (!values.isEmpty()) {
                    keys.put(key, values);
                }
            });
            boolean oneOf = !companion.or().isEmpty();
            List<String> actions = new ArrayList<>(List.of(companion.action()));
            actions.addAll(companion.or());
            if (companion.anyResource()) {
                actions.forEach(action -> checks.add(new Check(action, "*", Map.copyOf(keys), null, oneOf)));
                continue;
            }
            if (companion.checkedInRegions()) {
                List<String> own = RequestResources.ofTypes(operation, companion.types(), resources, request,
                        partition, region, accountId);
                for (String where : companion.regionsNamed(request.values(companion.member()))) {
                    for (String resource : RequestResources.inRegion(own, where, partition)) {
                        contexts.forEach(context -> {
                            Map<String, List<String>> keyed = new HashMap<>(context);
                            keyed.putAll(keys);
                            checks.add(new Check(companion.action(), resource, Map.copyOf(keyed)));
                        });
                    }
                }
                continue;
            }
            List<String> on = !companion.on().isEmpty()
                    ? RequestResources.namedIn(companion.action(), companion.types(), companion.on(), request)
                    : companion.types().isEmpty() ? resources
                    : RequestResources.ofTypes(operation, companion.types(), resources, request, partition,
                            region, accountId);
            for (String resource : on) {
                contexts.forEach(context -> actions.forEach(action ->
                        checks.add(new Check(action, resource, Map.copyOf(context), null, oneOf))));
            }
        }
        return checks;
    }

    /**
     * Whether {@code request} sets what {@code companion} is needed for, as the filter reads a request; a member sent
     * in a header is no member of it.
     */
    private static boolean setIn(String operation, IamAuthorizedActions.Companion companion, SentRequest request) {
        if (companion.always()) {
            return true;
        }
        if (!companion.memberTypes().isEmpty()) {
            return !RequestResources.namedIn(operation, companion.memberTypes(), List.of(companion.member()), request)
                    .isEmpty();
        }
        return companion.readsPath() ? companion.givenIn(request.values(companion.member()))
                : !companion.values().isEmpty() ? companion.setTo(request.values(companion.member()))
                : request.names(companion.member());
    }

    /**
     * The action whose keys the request's members carry {@code check}, one of those {@link #of} gives a request for
     * {@code operation}, is given, as the filter gives them: the operation's own action its own, as each action the
     * operation needs beside it on what it acts on is, each action a request checked by parts takes as a whole its
     * own, and one checked on {@code *} beside the operation its own. Empty for a part's check, a passed role's and a
     * tagging action's, which have the keys their check gives them.
     */
    public static Optional<String> requestKeysOf(String operation, Check check) {
        if (check.part() != null) {
            return Optional.empty();
        }
        int colon = operation.indexOf(':');
        String action = IamAuthorizedActions.actionFor(operation.substring(0, colon), operation.substring(colon + 1));
        if (check.action().equals(action) || RequestResources.checkedByParts(operation) && RequestResourceMembers
                .table().checkedAs().getOrDefault(operation, Map.of()).containsKey(check.action())) {
            return Optional.of(check.action());
        }
        return IamAuthorizedActions.companions(operation).stream()
                .filter(companion -> companion.action().equals(check.action()))
                .findFirst()
                .map(companion -> companion.anyResource() ? check.action() : action);
    }

    /** {@code tagAction} for each of {@code sets}, on the resources each goes to. */
    private static List<Check> tagChecks(String operation, SentRequest request, TagOnCreate.Tagging tagging,
                                         String tagAction, List<TagOnCreate.TagSet> sets, List<String> resources,
                                         String partition, String region, String accountId,
                                         StoredResourceArns stored) {
        // As the filter places it: one the tags need as the tagging operation needs it, where that operation would.
        String through = tagging.through().get(tagAction);
        List<String> created = RequestResources.created(operation, through == null ? tagAction : null, request,
                partition, region, accountId);
        List<Check> checks = new ArrayList<>();
        for (TagOnCreate.TagCheck check : TagOnCreate.checks(tagging, operation, tagAction, sets, created, resources,
                partition, region, accountId, stored)) {
            (through == null ? check.resources() : RequestResources.taggedThrough(through, check.resources(),
                    partition, region, accountId)).forEach(resource -> checks.add(new Check(tagAction, resource,
                    Map.copyOf(check.context()))));
        }
        return checks;
    }

    /**
     * The {@code iam:PassedToService} a role handed over by a caller allowed {@code actions} is decided with: the
     * service every role the requests authorized as those actions pass goes to ({@link PassedRoles}), or none when
     * they pass none, go to more than one or AWS does not name where one goes.
     */
    public static Map<String, List<String>> passedToContext(Collection<String> actions) {
        Set<String> services = new HashSet<>();
        for (String action : actions) {
            services.addAll(PassedRoles.passedToServices(action));
        }
        return services.size() != 1 || services.contains(null) ? Map.of()
                : Map.of(PassedRoles.passedToServiceKey(), List.copyOf(services));
    }

    /**
     * {@code iam:PassRole} on each role a request for {@code operation} passes (the table is keyed by operation,
     * as the Service Reference lists it, not by the action it is authorized as), with {@code iam:PassedToService} where AWS names the service ({@link PassedRoles}), the
     * roles found by {@code roles} in the partition, Region and account given; without it a role given by name is the
     * account's of that name and a resource holding roles holds none.
     */
    private static List<Check> passedRoles(String operation, SentRequest request, String partition, String region,
                                           String accountId, PassedRoleLookups roles) {
        PassedRoleLookups lookups = roles != null ? roles : new PassedRoleLookups(null, List.of());
        List<Check> checks = new ArrayList<>();
        for (PassedRoles.PassedRole passed : PassedRoles.ofRequest(operation, request,
                lookups.in(partition, accountId, region))) {
            checks.add(new Check(PassedRoles.action(), passed.roleArn(), passed.passedToService() == null ? Map.of()
                    : Map.of(PassedRoles.passedToServiceKey(), List.of(passed.passedToService()))));
        }
        return checks;
    }
}
