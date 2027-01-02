package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The service condition keys each action takes that Floci reads from the request or from the resource it acts on,
 * and the request members that carry them, generated from the AWS Service Reference and pinned botocore by
 * {@code tools/aws/regen_request_condition_keys.py}.
 */
final class RequestConditionKeys {

    private static final JsonNode TABLE = VendoredResources.read("aws/request-condition-keys.json",
            "request condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("members").isObject() || document.path("members").isEmpty()) {
                    throw new IllegalStateException("Malformed request condition key table");
                }
                return document;
            });

    private RequestConditionKeys() {}

    /** The table's section {@code name} as the generator writes it; a missing node when it has none. */
    static JsonNode section(String name) {
        return TABLE.path(name);
    }

    /**
     * The operation of {@code namespace} botocore does not model whose request members the table reads, as
     * {@code <namespace>:<Operation>}, as its vendored source names it ({@code ec2-instance-connect:OpenTunnel}); null
     * for a namespace the table gives none.
     */
    static String parameterOperation(String namespace) {
        JsonNode operation = TABLE.path("parameterOperations").path(namespace);
        return operation.isString() ? JsonNodes.asText(operation) : null;
    }

    /**
     * The one operation of {@code namespace} AWS does not model that a vendored source says is authorized as an action,
     * as {@code <namespace>:<Operation>} ({@code airflow:CheckAuthorization}).
     *
     * @throws IllegalStateException where the table gives the namespace no such operation, or several
     */
    static String authorizedOperation(String namespace) {
        List<String> operations = new ArrayList<>();
        TABLE.path("operationActions").propertyNames().forEach(operation -> {
            if (operation.startsWith(namespace + ":")) {
                operations.add(operation);
            }
        });
        if (operations.size() != 1) {
            throw new IllegalStateException("The request condition key table gives " + namespace + " the authorized "
                    + "operations " + operations + ", not one");
        }
        return operations.getFirst();
    }

    /**
     * The request member of {@code operation}, one AWS does not model, whose key its vendored source says holds the
     * IAM Identity Center groups of the user: MWAA's {@code TeamNames}, for {@code airflow:TeamNames}.
     *
     * @throws IllegalStateException where the table gives the operation none
     */
    static String identityCenterGroups(String operation) {
        JsonNode member = TABLE.path("identityCenterGroups").path(operation);
        if (!member.isString()) {
            throw new IllegalStateException("The request condition key table gives " + operation + " no member "
                    + "holding the IAM Identity Center groups of the user");
        }
        return JsonNodes.asText(member);
    }

    /** The action {@code operation}, one AWS does not model, is authorized as ({@code airflow:CheckAuthorization}). */
    static String authorizedAs(String operation) {
        JsonNode action = TABLE.path("operationActions").path(operation);
        if (!action.isString()) {
            throw new IllegalArgumentException("No action is known for " + operation);
        }
        return JsonNodes.asText(action);
    }

    /**
     * {@code value} as the documentation writes it among the values {@code key} supports, letter case and underscores
     * aside: Airflow's {@code asset_alias} is the {@code AssetAlias} of {@code airflow:ResourceType}. As it is where
     * the key's values are not listed, or none is it.
     */
    static String supportedValue(String key, String value) {
        String plain = value.replace("_", "");
        for (JsonNode supported : TABLE.path("keyValues").path(key)) {
            String listed = JsonNodes.asText(supported);
            if (listed.replace("_", "").equalsIgnoreCase(plain)) {
                return listed;
            }
        }
        return value;
    }

    static boolean takes(String action, String key) {
        for (JsonNode taken : TABLE.path("actions").path(action)) {
            if (key.equals(JsonNodes.asText(taken))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The name the table gives a request's members under: its operation's, {@code <namespace>:<Operation>}, where the
     * table gives an operation AWS authorizes under another action's name apart, with the keys its own request carries,
     * none included (Bedrock's Converse, authorized as {@code bedrock:InvokeModel}, carries its guardrail and its tier
     * in its body, not InvokeModel's headers, and StartAsyncInvoke no tier at all); else its action's. A version
     * action's ({@link IamAuthorizedActions#isVersionedAction}) is its own, which the table reads from the requests of
     * the operations checked as it when they name a version: {@code s3:PutObjectVersionAcl}'s, PutObjectAcl's request
     * with its {@code s3:versionid}.
     */
    static String entry(String action, String operation) {
        return operation != null && !operation.equals(action) && TABLE.path("actions").has(operation)
                && !IamAuthorizedActions.isVersionedAction(action) ? operation : action;
    }

    /**
     * The values of the request member at {@code member} that leave its place in a format of members, and the
     * separator before it, out ({@code DRAFT}, of a guardrail's version); empty when none.
     */
    static Set<String> omitted(String entry, String member) {
        Set<String> values = new HashSet<>();
        TABLE.path("omittedPlaces").path(entry).path(member).forEach(value -> values.add(JsonNodes.asText(value)));
        return values;
    }

    /** The dotted paths of the request members that carry {@code key} for {@code action}; empty when none. */
    static List<String> members(String action, String key) {
        List<String> members = new ArrayList<>();
        TABLE.path("members").path(action).path(key).forEach(member -> members.add(JsonNodes.asText(member)));
        return members;
    }

    /**
     * The keys holding the pairs of a member of a request: {@code names} every pair's name, and {@code prefix} followed
     * by a pair's name its value.
     */
    record PairKeys(String names, String prefix) {}

    /**
     * The keys that hold the pairs a request for {@code action} gives a member, one whose variable each pair's name
     * fills and one taking every name ({@code kms:EncryptionContext:${EncryptionContextKey}} and
     * {@code kms:EncryptionContextKeys}, of an Encrypt's {@code EncryptionContext}); null when it carries none.
     */
    static PairKeys pairKeys(String action) {
        List<String> keys = requestKeys(action);
        for (String filled : keys) {
            int variable = filled.indexOf("${");
            List<String> members = members(action, filled);
            if (variable < 0 || members.stream()
                    .noneMatch(member -> member.contains(IamConditionContextResolver.FILLING_STEP))) {
                continue;
            }
            for (String names : keys) {
                if (!names.contains("${") && memberNames(names).isEmpty() && members(action, names).equals(members)) {
                    return new PairKeys(names, filled.substring(0, variable));
                }
            }
        }
        return null;
    }

    /**
     * The keys a request for {@code action} carries in its own members, or in the lines of a raw message one holds
     * ({@link #memberHeaders}: SendRawEmail's {@code ses:FeedbackAddress}, its message's {@code Return-Path}); empty
     * when none.
     */
    static List<String> requestKeys(String action) {
        List<String> keys = new ArrayList<>();
        TABLE.path("members").path(action).properties().forEach(key -> keys.add(key.getKey()));
        TABLE.path("memberHeaders").path(action).properties().forEach(key -> {
            if (!keys.contains(key.getKey())) {
                keys.add(key.getKey());
            }
        });
        return keys;
    }

    /**
     * The keys {@code action} takes that hold the caller's account, read from no member: the Service Authorization
     * Reference gives {@code kms:CallerAccount} as "based on the AWS account ID of the caller". Empty when none.
     */
    static List<String> callerAccountKeys(String action) {
        List<String> keys = new ArrayList<>();
        for (JsonNode key : TABLE.path("callerAccountKeys")) {
            if (takes(action, JsonNodes.asText(key))) {
                keys.add(JsonNodes.asText(key));
            }
        }
        return keys;
    }

    /**
     * The keys {@code action} takes that hold the value of a global key, each with that key, read from no member:
     * the EC2 user guide has "All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys".
     * Empty when none.
     */
    static Map<String, String> equatedKeys(String action) {
        Map<String, String> keys = new LinkedHashMap<>();
        TABLE.path("equatedKeys").properties().forEach(key -> {
            if (takes(action, key.getKey())) {
                keys.put(key.getKey(), JsonNodes.asText(key.getValue()));
            }
        });
        return keys;
    }

    /**
     * The keys {@code action} takes that hold what the resource it acts on is configured with, each with the stored
     * member it holds: the Service Authorization Reference gives {@code lambda:Resource/WebFunctionAuthType} as "the
     * auth type configured on the web function endpoint resource". Empty when none.
     */
    static Map<String, String> storedMembers(String action) {
        Map<String, String> members = new LinkedHashMap<>();
        TABLE.path("storedMembers").properties().forEach(entry -> {
            if (takes(action, entry.getKey())) {
                members.put(entry.getKey(), JsonNodes.asText(entry.getValue().path("member")));
            }
        });
        return members;
    }

    /**
     * The value each key {@code action} takes holds where its request gives none: the KMS developer guide gives
     * {@code kms:PolicyName} as {@code default} on a request without a PolicyName, and {@code kms:EncryptionAlgorithm}
     * as {@code SYMMETRIC_DEFAULT}, the algorithm an Encrypt without one and every data key operation uses. Empty when
     * none.
     */
    static Map<String, String> defaults(String action) {
        Map<String, String> defaults = new LinkedHashMap<>();
        TABLE.path("memberDefaults").path(action).properties()
                .forEach(entry -> defaults.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return defaults;
    }

    /**
     * The value each key {@code entry} takes holds on a request of one API, by key and by API, its protocol and API
     * version as {@link #memberApis} names one, whatever the request's members hold: the SES developer guide gives
     * {@code ses:ApiVersion} {@code 2} on "the SES actions of API version 2", whose client it names {@code sesv2}, so
     * a request of {@code rest-json/2019-09-27} holds it, and a published measurement on AWS has a request of the
     * {@code ses} client, {@code query/2010-12-01}, hold {@code 1}. Empty when none.
     */
    static Map<String, Map<String, String>> apiValues(String entry) {
        Map<String, Map<String, String>> values = new LinkedHashMap<>();
        TABLE.path("apiValues").path(entry).properties().forEach(key -> {
            Map<String, String> byApi = new LinkedHashMap<>();
            key.getValue().properties().forEach(api -> byApi.put(api.getKey(), JsonNodes.asText(api.getValue())));
            values.put(key.getKey(), byApi);
        });
        return values;
    }

    /**
     * The value each key {@code action} takes holds on a call an AWS service makes for a principal, and on no call of
     * the principal's own: the KMS developer guide says {@code kms:GrantIsForAWSResource} "only applies for Forward
     * access sessions", and its example allows the services integrated with AWS KMS with {@code true}. Empty when
     * none.
     */
    static Map<String, String> forwardedValues(String action) {
        Map<String, String> values = new LinkedHashMap<>();
        TABLE.path("forwardedValues").path(action).properties()
                .forEach(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return values;
    }

    /**
     * The keys {@code action} takes that the Service Reference lists on some of the resource types the action acts on,
     * neither on all of them nor on the action itself, each with those types: such a key is in the context of a check
     * on a resource of those types alone ({@code ec2:ModifyInstanceAttribute}'s {@code ec2:Attribute/InstanceType}, on
     * its instance and not on the security groups it names). Empty when the action takes no such key.
     */
    static Map<String, List<String>> keyResourceTypes(String action) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        TABLE.path("keyResourceTypes").path(action).properties().forEach(entry -> {
            List<String> types = new ArrayList<>();
            entry.getValue().forEach(type -> types.add(JsonNodes.asText(type)));
            keys.put(entry.getKey(), List.copyOf(types));
        });
        return keys;
    }

    /**
     * The resource types the Service Reference gives {@code action} a row for, where {@link #keyResourceTypes} gives it
     * keys: a resource of another type is one the reference does not tell the keys of ({@code apigateway:PUT}'s rows
     * name no {@code Method}, though PutMethod puts one). Empty for any other action.
     */
    static List<String> actionResourceTypes(String action) {
        List<String> types = new ArrayList<>();
        TABLE.path("actionResourceTypes").path(action).forEach(type -> types.add(JsonNodes.asText(type)));
        return List.copyOf(types);
    }

    /**
     * The value {@code key} takes for {@code action} for each value of its member that gives it one, the member's value
     * as the request is read ({@code true} for a boolean): the KMS developer guide's page on creating multi-Region
     * primary keys gives {@code kms:MultiRegionKeyType} on CreateKey as {@code PRIMARY} where its MultiRegion is true.
     * Empty when the key holds its member's value as it is.
     */
    static Map<String, String> memberValues(String action, String key) {
        Map<String, String> values = new LinkedHashMap<>();
        TABLE.path("memberValues").path(action).path(key).properties()
                .forEach(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return values;
    }

    /**
     * The name of the property {@code member} is, which {@code key} holds for {@code action} in place of the member's
     * value where the request carries it: AWS's managed policies compare {@code ec2:Attribute} on ModifyVpcAttribute to
     * {@code EnableDnsSupport}, the property whose {@code EnableDnsSupport.Value} the request sets. Null when the key
     * holds the member's value.
     */
    static String propertyName(String action, String key, String member) {
        JsonNode name = TABLE.path("propertyNames").path(action).path(key).path(member);
        return name.isMissingNode() ? null : JsonNodes.asText(name);
    }

    /**
     * The members {@code key} takes the names of where its request has them, of those its member holds:
     * {@code kms:GrantConstraintType}, the encryption context constraints of a grant, not its SourceArn. Empty when the
     * key takes every one.
     */
    static Set<String> memberNames(String key) {
        Set<String> names = new HashSet<>();
        TABLE.path("memberNames").path(key).forEach(name -> names.add(JsonNodes.asText(name)));
        return names;
    }

    /**
     * The start of the name {@code key} holds, given by its member as that name or as an ARN ending in it:
     * {@code alias/} for {@code kms:RequestAlias}, a key identifier that is an alias name or alias ARN. Null when the
     * key holds the member's value as it is.
     */
    static String namePrefix(String key) {
        JsonNode prefix = TABLE.path("namePrefixes").path(key);
        return prefix.isString() ? JsonNodes.asText(prefix) : null;
    }

    /**
     * The resource type of its namespace whose ARN's qualifier {@code key} holds: {@code statemachine} for
     * {@code states:StateMachineQualifier}, a state machine's version number or alias name. Null when the key holds
     * its members' values.
     */
    static String qualifiedType(String key) {
        JsonNode type = TABLE.path("qualifiers").path(key).path("type");
        return type.isString() ? JsonNodes.asText(type) : null;
    }

    /**
     * The members of {@code action}'s request that give {@code key}, a qualifier, the name they hold rather than an
     * ARN: the name of the alias a CreateStateMachineAlias request makes. Empty when none does.
     */
    static Set<String> qualifierNames(String action, String key) {
        Set<String> names = new HashSet<>();
        TABLE.path("qualifiers").path(key).path("names").path(action)
                .forEach(member -> names.add(JsonNodes.asText(member)));
        return names;
    }

    /**
     * The keys {@code action}, a part of an operation checked as several, takes whether the operation's parts are
     * checked on the same resource: {@code kms:ReEncryptOnSameKey} on {@code kms:ReEncryptFrom} and
     * {@code kms:ReEncryptTo}. Empty for an action taking none.
     */
    static List<String> sameResourceKeys(String action) {
        List<String> keys = new ArrayList<>();
        TABLE.path("sameResourceKeys").path(action).forEach(key -> keys.add(JsonNodes.asText(key)));
        return keys;
    }

    /**
     * The keys a request for {@code operation}, as {@code <namespace>:<Operation>}, checked as {@code action}, takes
     * from what its upload recorded when it was created rather than from its own request: {@code s3:UploadPart}'s and
     * {@code s3:CompleteMultipartUpload}'s encryption keys for {@code s3:PutObject}, as measured on AWS. Empty for an
     * operation or an action taking none, or a null one.
     */
    static List<String> uploadKeys(String operation, String action) {
        List<String> keys = new ArrayList<>();
        JsonNode entry = operation == null ? null : TABLE.path("uploadKeys").path(operation);
        if (entry != null && entry.path("action").isString() && JsonNodes.asText(entry.path("action")).equals(action)) {
            entry.path("keys").forEach(key -> keys.add(JsonNodes.asText(key)));
        }
        return keys;
    }

    /**
     * The operation entry, as {@code <namespace>:<Operation>}, that created the upload whose recorded keys a request
     * for {@code operation} takes ({@link #uploadKeys}): {@code s3:CreateMultipartUpload} for a part and a completion,
     * whose request's keys the table reads. Null for an operation taking none, and for a null operation.
     */
    static String upload(String operation) {
        JsonNode upload = operation == null ? null : TABLE.path("uploadKeys").path(operation).path("upload");
        return upload != null && upload.isString() ? JsonNodes.asText(upload) : null;
    }

    /**
     * The error AWS answers a request for {@code operation} naming an upload it does not hold before any policy reads
     * the upload's keys ({@link #uploadKeys}): {@code NoSuchUpload} for {@code s3:UploadPart}, as measured. Null where
     * none was measured, and for a null operation.
     */
    static String uploadNotHeld(String operation) {
        JsonNode error = operation == null ? null : TABLE.path("uploadKeys").path(operation).path("notHeld");
        return error != null && error.isString() ? JsonNodes.asText(error) : null;
    }

    /**
     * The protocol a request for {@code action} is read in, the one botocore gives the SDK client whose model gives its
     * members ({@code rest-xml}); null without one.
     */
    static String protocol(String action) {
        JsonNode protocol = TABLE.path("protocols").path(action);
        return protocol.isString() ? JsonNodes.asText(protocol) : null;
    }

    /**
     * The protocol a request for {@code action} of an API {@code reads} accepts ({@link RequestResources.Api#reads})
     * is read in: that of the API the table reads some of the action's members for alone ({@link #memberApis}),
     * where the request is of it (SES's SendEmail, v1's Query form and v2's JSON body); else {@link #protocol}.
     */
    static String protocol(String action, Predicate<String> reads) {
        for (Map.Entry<String, JsonNode> member : TABLE.path("memberApis").path(action).properties()) {
            for (JsonNode api : member.getValue()) {
                String text = JsonNodes.asText(api);
                int slash = text.indexOf('/');
                if (slash > 0 && reads.test(text)) {
                    return text.substring(0, slash);
                }
            }
        }
        return protocol(action);
    }

    /**
     * How each value of {@code key} is read where a vendored source reads it as an address: {@code addrSpec}, the bare
     * address a value names ({@code me@example.com} of {@code "Me" <me@example.com>}), or {@code displayName}, the
     * display name in front of it ({@code Me}); null for a key read as its members give it.
     */
    static String addressForm(String key) {
        JsonNode form = TABLE.path("addressForms").path(key);
        return form.isString() ? JsonNodes.asText(form) : null;
    }

    /**
     * The header lines of a raw message {@code action}'s {@code key} is read from where none of its members is in the
     * request, as a vendored source reads them (SES's SendRawEmail, its {@code From} where the request names no
     * {@code Source}); null for a key read from its members alone.
     *
     * @param in    the member carrying the message, as the request carries it ({@code RawMessage.Data})
     * @param names the lines, in the order they are read
     * @param every whether every instance of each line is read, each an address list; else the first instance of the
     *              first line the message has
     */
    record MemberHeaders(String in, List<String> names, boolean every) {
    }

    static MemberHeaders memberHeaders(String action, String key) {
        JsonNode read = TABLE.path("memberHeaders").path(action).path(key);
        if (!read.isObject()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        read.path("names").forEach(name -> names.add(JsonNodes.asText(name)));
        return new MemberHeaders(JsonNodes.asText(read.path("in")), List.copyOf(names),
                "every".equals(JsonNodes.asText(read.path("instances"))));
    }

    /** The members holding the raw message a key of {@code action} is read from ({@link #memberHeaders}). */
    static Set<String> headerMembers(String action) {
        Set<String> members = new HashSet<>();
        TABLE.path("memberHeaders").path(action).forEach(read -> members.add(JsonNodes.asText(read.path("in"))));
        return members;
    }

    /**
     * The list of a request for {@code action} whose entries AWS authorizes one by one ({@code Entries} of
     * {@code events:PutEvents}, whose response gives each entry's own refusal), so a key read from a field of each
     * entry ({@code Entries.*.Source}) holds one entry's value and each entry is checked with its own; null for an
     * action of no such list.
     */
    static String entryList(String action) {
        JsonNode list = TABLE.path("entryLists").path(action);
        return list.isString() ? JsonNodes.asText(list) : null;
    }

    /** Every API the table reads some member of {@code entry} for alone ({@link #memberApis}). */
    static Set<String> entryApis(String entry) {
        Set<String> apis = new HashSet<>();
        TABLE.path("memberApis").path(entry).forEach(member -> member.forEach(api -> apis.add(JsonNodes.asText(api))));
        return apis;
    }

    /**
     * The APIs a request of {@code entry} gives the member at {@code member} in, each its protocol and API version
     * ({@code rest-json/2018-11-29}), where another API serves the operation too and its request carries no such
     * member, or its page names the operation for no key of it: v2's {@code authorizerType}, on a CreateAuthorizer v1
     * serves too. Where one member of an entry is so limited, each other gives the APIs whose request has it. Empty for
     * an entry whose every member every API serving it has.
     */
    static List<String> memberApis(String entry, String member) {
        List<String> apis = new ArrayList<>();
        TABLE.path("memberApis").path(entry).path(member).forEach(api -> apis.add(JsonNodes.asText(api)));
        return apis;
    }

    /**
     * Each entry of {@code body}, the JSON body of a request of {@code action} whose entries AWS authorizes one by one
     * ({@link #entryList}), as a request of its own: the body with that entry as its only one, in the order of its
     * entries. Null for an action of no such list, whose body is not read, and for a body giving no list of entries.
     */
    static List<ObjectNode> entryRequests(String action, Supplier<JsonNode> body) {
        String list = entryList(action);
        if (list == null || !(body.get() instanceof ObjectNode request)
                || !(request.get(list) instanceof ArrayNode entries)) {
            return null;
        }
        List<ObjectNode> each = new ArrayList<>();
        for (JsonNode entry : entries) {
            ObjectNode alone = request.deepCopy();
            alone.putArray(list).add(entry.deepCopy());
            each.add(alone);
        }
        return each;
    }

    /** The botocore shape of the request member at {@code member} of {@code action}; null when the table has none. */
    static String shape(String action, String member) {
        JsonNode shape = TABLE.path("memberShapes").path(action).path(member);
        return shape.isString() ? JsonNodes.asText(shape) : null;
    }

    /**
     * The botocore type of the request member at {@code member} of {@code action} ({@code boolean}); null when the
     * table has none.
     */
    static String type(String action, String member) {
        JsonNode type = TABLE.path("memberTypes").path(action).path(member);
        return type.isString() ? JsonNodes.asText(type) : null;
    }

    /**
     * The resource {@code action}'s {@code key}, whose value is an ARN, is the ARN of, as the request resources table
     * spells one, where the request names it by a name or an id in the member the key is read from: the cluster ECS's
     * {@code cluster} names, the secret Secrets Manager's {@code SecretId} names. Null when the table gives none.
     */
    static RequestResourceMembers.Resource arnResource(String action, String key) {
        return ArnResources.RESOURCES.getOrDefault(action, Map.of()).get(key);
    }

    /**
     * The resource of another service {@code action}'s {@code key}, whose value is an ARN, is the ARN of, where the
     * request gives it by what that service finds it by: the Cloud Map namespace ECS's {@code ecs:namespace} holds the
     * ARN of, which a Service Connect configuration names by its name, and the KMS key S3's
     * {@code s3:x-amz-server-side-encryption-aws-kms-key-id} holds the ARN of, which a write names by its ID, an alias
     * or an ARN. Null when the table gives none.
     */
    static FoundResource foundResource(String action, String key) {
        return ArnResources.FOUND.getOrDefault(action, Map.of()).get(key);
    }

    /**
     * A resource of type {@code type} of the service of {@code namespace}, which that service finds by what a request
     * gives other than an ARN of that type ({@link StoredResourceArns#findNamedByOtherService}).
     */
    record FoundResource(String namespace, String type) {}

    /**
     * The resource {@code action}'s {@code key}, whose value is an ARN and whose member is a format of members, is the
     * ARN of, where the format's place {@link PlacedResource#place} gives it by its ID: the guardrail Bedrock's
     * {@code bedrock:GuardrailIdentifier} holds the ARN of, ahead of its version, which a request names by its ID or
     * its ARN. Null when the table gives none.
     */
    static PlacedResource placedResource(String action, String key) {
        return ArnResources.PLACED.getOrDefault(action, Map.of()).get(key);
    }

    /**
     * A resource of type {@code type} of {@code namespace}, the action's, whose ARN ends in the ID the place
     * {@code place} of a key's format of members holds ({@link RequestResources#idArn}).
     */
    record PlacedResource(String namespace, String type, String place) {}

    /**
     * The resource type of {@code action}'s namespace whose ARN the member {@code member} of {@code key} gives, where
     * the key holds the resource's name, its ARN's last variable: the partner event source EventBridge's
     * {@code events:source} holds the name of, which a CreateEventSource's {@code PartnerEventSourceArn} gives by its
     * ARN. Null when the table gives none.
     */
    static String arnName(String action, String key, String member) {
        return ArnNames.TYPES.getOrDefault(action, Map.of()).getOrDefault(key, Map.of()).get(member);
    }

    /**
     * The {@code arnNames} section, read once, each member one the table reads the key from, of a type the request
     * resources table gives the action's namespace.
     */
    private static final class ArnNames {

        private static final Map<String, Map<String, Map<String, String>>> TYPES = new LinkedHashMap<>();

        static {
            TABLE.path("arnNames").properties().forEach(action -> action.getValue().properties().forEach(key ->
                    key.getValue().properties().forEach(member -> {
                        String type = JsonNodes.asText(member.getValue());
                        String namespace = action.getKey().substring(0, action.getKey().indexOf(':'));
                        if (!members(action.getKey(), key.getKey()).contains(member.getKey())
                                || !RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of())
                                .containsKey(type)) {
                            throw new IllegalStateException("The request condition key table gives " + key.getKey()
                                    + " of " + action.getKey() + " the name of a " + type + " from " + member.getKey()
                                    + ", which the request resources table or the key's members do not give");
                        }
                        TYPES.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>())
                                .computeIfAbsent(key.getKey(), named -> new LinkedHashMap<>())
                                .put(member.getKey(), type);
                    })));
        }

        private ArnNames() {}
    }

    /**
     * The action an event a rule or subscriber forwards to a bus of {@code namespace} is checked as, as the table gives
     * it ({@code forwardedActions}): the EventBridge user guide's page on custom event bus actions checks "a forwarded
     * AWS service or partner event" as PutEvents, "unless a subscriber transformed it" ({@code serviceEvent}), and "any
     * other forwarded event" as PutRawEvents. Null where the table gives the namespace none.
     */
    static String forwardedAction(String namespace, boolean serviceEvent) {
        return JsonNodes.asText(TABLE.path("forwardedActions").path(namespace)
                .path(serviceEvent ? "serviceEvents" : "otherEvents"), null);
    }

    /**
     * Whether {@code subscriber}, a subscriber of a bus of {@code namespace} as its request gives it, transforms the
     * events it forwards, as the table gives it ({@code forwardedActions}): the EventBridge user guide's page on custom
     * event bus actions says "A subscriber transforms an event when its Transformer.Type is WITH_METADATA or JSONATA".
     * Null where the table gives the namespace no member that transforms an event.
     */
    static Boolean forwardedTransformed(String namespace, JsonNode subscriber) {
        JsonNode transformedBy = TABLE.path("forwardedActions").path(namespace).path("transformedBy");
        if (transformedBy.isMissingNode()) {
            return null;
        }
        JsonNode member = subscriber;
        for (String step : JsonNodes.asText(transformedBy.path("member")).split("\\.")) {
            member = member.path(step);
        }
        String value = member.isString() ? JsonNodes.asText(member) : null;
        for (JsonNode transforming : transformedBy.path("values")) {
            if (JsonNodes.asText(transforming).equals(value)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The keys {@code action} takes for an event a rule or subscriber forwards to a bus, beyond those its own request
     * carries: the EventBridge user guide's page on custom event bus actions gives {@code events:eventBusInvocation} as
     * {@code true} for a forwarded event, and {@code events:SystemMetadata/AwsSource} as the event's source, which the
     * event's PutEvents form carries as {@code events:source}. Empty when none.
     */
    static Map<String, Forwarded> forwarded(String action) {
        return ForwardedKeys.KEYS.getOrDefault(action, Map.of());
    }

    /**
     * What a forwarded event gives a key: {@code value}, or, where that is null, the values the event's form for
     * {@code action} carries for {@code key}.
     */
    record Forwarded(String value, String action, String key) {}

    /**
     * The {@code forwardedKeys} section, read once, each key one its action takes, each taken from another form one
     * that form's members carry.
     */
    private static final class ForwardedKeys {

        private static final Map<String, Map<String, Forwarded>> KEYS = new LinkedHashMap<>();

        static {
            TABLE.path("forwardedKeys").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                JsonNode entry = key.getValue();
                Forwarded forwarded = entry.has("value")
                        ? new Forwarded(JsonNodes.asText(entry.path("value")), null, null)
                        : new Forwarded(null, JsonNodes.asText(entry.path("action")),
                                JsonNodes.asText(entry.path("key")));
                if (!takes(action.getKey(), key.getKey())
                        || forwarded.value() == null && members(forwarded.action(), forwarded.key()).isEmpty()) {
                    throw new IllegalStateException("The request condition key table gives a forwarded "
                            + action.getKey() + " " + key.getKey() + ", which the action does not take or no member "
                            + "of its form carries");
                }
                KEYS.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(), forwarded);
            }));
        }

        private ForwardedKeys() {}
    }

    /**
     * The {@code arnKeyResources} section, read once, each entry as the request resources table reads a resource, as
     * the type of another service it names, or as a type and the place of a format holding its ID.
     */
    private static final class ArnResources {

        private static final Map<String, Map<String, RequestResourceMembers.Resource>> RESOURCES =
                new LinkedHashMap<>();
        private static final Map<String, Map<String, FoundResource>> FOUND = new LinkedHashMap<>();
        private static final Map<String, Map<String, PlacedResource>> PLACED = new LinkedHashMap<>();

        static {
            TABLE.path("arnKeyResources").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                if (!takesArns(key.getKey()) || members(action.getKey(), key.getKey()).size() != 1) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey()
                            + " of " + action.getKey() + " a resource, no key holding an ARN read from one member");
                }
                JsonNode entry = key.getValue();
                if (entry.has("place")) {
                    PlacedResource placed = new PlacedResource(action.getKey().substring(0,
                            action.getKey().indexOf(':')), JsonNodes.asText(entry.path("type")),
                            JsonNodes.asText(entry.path("place")));
                    String member = members(action.getKey(), key.getKey()).getFirst();
                    if (!RequestResourceMembers.table().formats().getOrDefault(placed.namespace(), Map.of())
                            .containsKey(placed.type()) || !member.contains("{" + placed.place() + "}")) {
                        throw new IllegalStateException("The request condition key table gives " + key.getKey()
                                + " of " + action.getKey() + " the resource type " + placed.type() + " in the place "
                                + placed.place() + ", which the request resources table or the key's member does not "
                                + "give");
                    }
                    PLACED.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(), placed);
                    return;
                }
                if (!entry.has("namespace")) {
                    RESOURCES.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>())
                            .put(key.getKey(), RequestResourceMembers.resourceOf(action.getKey(), entry));
                    return;
                }
                FoundResource found = new FoundResource(JsonNodes.asText(entry.path("namespace")),
                        JsonNodes.asText(entry.path("type")));
                if (!RequestResourceMembers.table().formats().getOrDefault(found.namespace(), Map.of())
                        .containsKey(found.type())) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey() + " of "
                            + action.getKey() + " the resource type " + found.type() + " of " + found.namespace()
                            + ", which the request resources table does not give");
                }
                FOUND.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(), found);
            }));
        }

        private ArnResources() {}
    }

    /**
     * What a request for {@code entry} carrying none of a key's members takes the key's value from, by key: the member
     * of the record of a resource it names the key holds, the value it holds where that record holds none of it, and
     * the resources the request may name it by. botocore documents a RestoreDBInstanceFromDBSnapshot leaving out its
     * {@code Engine} as taking "The same as source", the snapshot its {@code DBSnapshotIdentifier} names. Empty when
     * none.
     */
    static Map<String, Source> sources(String entry) {
        return SourceResources.SOURCES.getOrDefault(entry, Map.of());
    }

    /**
     * The member of a named resource's record a key holds, the value it holds where the record holds none of it (null
     * for none), and the resources a request may name the record by ({@link #sources}).
     */
    record Source(String member, String unset, List<RequestResourceMembers.Resource> resources) {}

    private static final class SourceResources {

        private static final Map<String, Map<String, Source>> SOURCES = new LinkedHashMap<>();

        static {
            TABLE.path("sourceMembers").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                JsonNode entry = key.getValue();
                List<RequestResourceMembers.Resource> resources = new ArrayList<>();
                entry.path("sources").forEach(resource ->
                        resources.add(RequestResourceMembers.resourceOf(action.getKey(), resource)));
                if (!takes(action.getKey(), key.getKey()) || resources.isEmpty()
                        || JsonNodes.asText(entry.path("member"), "").isEmpty()) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey() + " of "
                            + action.getKey() + " a source, no member of a resource the action takes the key from");
                }
                SOURCES.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(),
                        new Source(JsonNodes.asText(entry.path("member")), JsonNodes.asText(entry.path("unset"), null),
                                List.copyOf(resources)));
            }));
        }

        private SourceResources() {}
    }

    /** Whether the Service Reference gives {@code key} an ARN, or a list of them, as its value. */
    static boolean takesArns(String key) {
        for (JsonNode type : TABLE.path("keyTypes").path(key)) {
            String name = JsonNodes.asText(type);
            if ("ARN".equals(name) || "ArrayOfARN".equals(name)) {
                return true;
            }
        }
        return false;
    }
}
