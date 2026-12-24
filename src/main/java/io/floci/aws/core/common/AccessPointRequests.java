package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a request made through an access point is checked on, from the request resource table's
 * {@code accessPoints} (tools/aws/regen_iam_request_resources.py, from the user guide's pages on access points and
 * botocore). The user guide says "both the access point and the underlying bucket [...] must permit the request", so
 * such a request is checked on each resource it names and, before each of a type its operation's action acts on an
 * access point type in place of, on that type's resource through the access point (an object's, "ARNs for objects
 * accessed through an access point"), every check with the condition keys of the access point.
 */
public final class AccessPointRequests {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{(\\w+)}");

    private AccessPointRequests() {
    }

    /** Whether a request of {@code operation}, {@code <namespace>:<Operation>}, may be made through an access point. */
    public static boolean servedThrough(String operation) {
        RequestResourceMembers.AccessPoints points = pointsOf(operation);
        return points != null && points.operations().containsKey(operation);
    }

    /**
     * The resources a request of {@code operation} made through the access point {@code accessPoint} is checked on:
     * each of {@code resources}, after it, for one of a type the operation pairs with an access point type, its
     * resource through the access point. {@code resources} itself for a request made through none, of an operation
     * pairing no type, or through an access point whose ARN is not of its namespace's access point type.
     */
    public static List<String> through(String operation, List<String> resources, String accessPoint) {
        return through(operation, null, resources, accessPoint);
    }

    /**
     * {@link #through(String, List, String)} for a check of {@code action} a request of {@code operation} makes: a
     * resource of a type the operation pairs with no access point type is paired as the operations served through an
     * access point and authorized as {@code action} pair it, where they all pair its type with one access point type.
     * The {@code s3:ListBucket} a read of a missing key is told apart by is so checked on the access point the read is
     * made through, as a listing through it is.
     */
    public static List<String> through(String operation, String action, List<String> resources,
                                       String accessPoint) {
        RequestResourceMembers.AccessPoints points = accessPoint == null ? null : pointsOf(operation);
        Map<String, String> paired = points == null ? null : pairedFor(points, operation, action);
        String namespace = operation == null ? null : operation.substring(0, operation.indexOf(':'));
        Map<String, RequestResourceMembers.ArnFormat> formats = namespace == null ? Map.of()
                : RequestResourceMembers.table().formats().getOrDefault(namespace, Map.of());
        RequestResourceMembers.ArnFormat own = points == null ? null : formats.get(points.type());
        if (paired == null || paired.isEmpty() || own == null || !own.pattern().matcher(accessPoint).matches()) {
            return resources;
        }
        List<String> checked = new ArrayList<>();
        for (String resource : resources) {
            String type = IamConditionContextResolver.resourceType(namespace, resource);
            String pointType = type == null ? null : paired.get(type);
            String throughPoint = pointType == null ? null
                    : filled(formats.get(pointType), own, accessPoint, formats.get(type), resource);
            if (throughPoint != null) {
                checked.add(throughPoint);
            }
            checked.add(resource);
        }
        return List.copyOf(checked);
    }

    /**
     * The access point {@code resource} names, of its namespace's access point type, where the resource is of that
     * type or one an operation pairs as an access point type (an object's through it); null for any other resource.
     */
    public static String accessPointOf(String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return null;
        }
        String namespace = AwsArnUtils.parse(resource).service();
        RequestResourceMembers.AccessPoints points = RequestResourceMembers.table().accessPoints().get(namespace);
        if (points == null) {
            return null;
        }
        Set<String> pointTypes = new HashSet<>();
        pointTypes.add(points.type());
        points.operations().values().forEach(paired -> pointTypes.addAll(paired.values()));
        String type = IamConditionContextResolver.resourceType(namespace, resource);
        if (type == null || !pointTypes.contains(type)) {
            return null;
        }
        Map<String, RequestResourceMembers.ArnFormat> formats = RequestResourceMembers.table().formats()
                .get(namespace);
        RequestResourceMembers.ArnFormat own = formats.get(points.type());
        return type.equals(points.type()) ? resource : filled(own, formats.get(type), resource, null, null);
    }

    /**
     * The condition keys of the access point {@code accessPoint} a request of {@code operation} is checked with, as
     * the table gives each: its ARN, the value its ARN gives a variable, and the member of its record
     * {@code recorded} reads, which for an operation making the access point is what the table gives by whether its
     * request {@code specifies} a member. Empty for an ARN of no namespace the table gives access points.
     */
    public static Map<String, List<String>> keys(String operation, String accessPoint,
                                                 BiFunction<String, Collection<String>, Map<String, List<String>>>
                                                         recorded, Predicate<String> specifies) {
        if (!AwsArnUtils.isArn(accessPoint)) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(accessPoint);
        RequestResourceMembers.AccessPoints points = RequestResourceMembers.table().accessPoints().get(arn.service());
        if (points == null) {
            return Map.of();
        }
        RequestResourceMembers.ArnFormat own = RequestResourceMembers.table().formats().get(arn.service())
                .get(points.type());
        List<String> members = points.keys().values().stream()
                .map(RequestResourceMembers.AccessPointKey::member).filter(Objects::nonNull).toList();
        Map<String, List<String>> held = members.isEmpty() ? Map.of() : recorded.apply(accessPoint, members);
        Map<String, RequestResourceMembers.MadeAccessPointKey> made = points.made().getOrDefault(operation, Map.of());
        Map<String, List<String>> keys = new LinkedHashMap<>();
        points.keys().forEach((key, spec) -> {
            List<String> values;
            if (spec.arn() != null) {
                values = List.of(accessPoint);
            } else if (spec.variable() != null) {
                String value = variable(own, accessPoint, spec.variable());
                values = value == null ? List.of() : List.of(value);
            } else if (made.containsKey(key)) {
                RequestResourceMembers.MadeAccessPointKey making = made.get(key);
                values = List.of(specifies.test(making.specified()) ? making.then() : making.otherwise());
            } else {
                values = held == null ? List.of() : held.getOrDefault(spec.member(), List.of());
            }
            if (!values.isEmpty()) {
                keys.put(key, values);
            }
        });
        return keys;
    }

    /**
     * Whether the access point {@code accessPoint} allows a connection made from the VPC {@code vpc}, null for one
     * from none: where the table gives members of its record that confine the connections it allows ("this access
     * point will only allow connections from the specified VPC ID"), only one from what each that {@code recorded}
     * reads a value in specifies.
     */
    public static boolean allows(String accessPoint, String vpc,
                                 BiFunction<String, Collection<String>, Map<String, List<String>>> recorded) {
        if (!AwsArnUtils.isArn(accessPoint)) {
            return true;
        }
        RequestResourceMembers.AccessPoints points = RequestResourceMembers.table().accessPoints()
                .get(AwsArnUtils.parse(accessPoint).service());
        if (points == null || points.confined().isEmpty()) {
            return true;
        }
        return recorded.apply(accessPoint, points.confined()).values().stream()
                .allMatch(values -> vpc != null && values.contains(vpc));
    }

    /**
     * The access point type each resource type is paired with for a check of {@code action} by {@code operation}: the
     * operation's own pairs, then, for a type it pairs none, the one type every operation authorized as
     * {@code action} that pairs it pairs it with.
     */
    private static Map<String, String> pairedFor(RequestResourceMembers.AccessPoints points, String operation,
                                                 String action) {
        Map<String, String> own = points.operations().getOrDefault(operation, Map.of());
        if (action == null) {
            return own;
        }
        Map<String, Set<String>> byAction = new HashMap<>();
        points.operations().forEach((served, pairs) -> {
            int colon = served.indexOf(':');
            String servedAs = IamAuthorizedActions.actionFor(served.substring(0, colon), served.substring(colon + 1));
            if (action.equals(servedAs)) {
                pairs.forEach((type, pointType) -> byAction.computeIfAbsent(type, k -> new HashSet<>()).add(pointType));
            }
        });
        Map<String, String> paired = new HashMap<>();
        byAction.forEach((type, pointTypes) -> {
            if (pointTypes.size() == 1) {
                paired.put(type, pointTypes.iterator().next());
            }
        });
        paired.putAll(own);
        return paired;
    }

    private static RequestResourceMembers.AccessPoints pointsOf(String operation) {
        int colon = operation == null ? -1 : operation.indexOf(':');
        return colon < 0 ? null : RequestResourceMembers.table().accessPoints().get(operation.substring(0, colon));
    }

    /**
     * {@code format} filled with the variables {@code first} gives the ARN {@code firstArn}, its partition, Region
     * and account among them, then those {@code second} gives {@code secondArn}; null where one stays unfilled.
     */
    private static String filled(RequestResourceMembers.ArnFormat format, RequestResourceMembers.ArnFormat first,
                                 String firstArn, RequestResourceMembers.ArnFormat second, String secondArn) {
        if (format == null) {
            return null;
        }
        Matcher each = VARIABLE.matcher(format.format());
        StringBuilder arn = new StringBuilder();
        while (each.find()) {
            String value = variable(first, firstArn, each.group(1));
            if (value == null && second != null) {
                value = variable(second, secondArn, each.group(1));
            }
            if (value == null) {
                return null;
            }
            each.appendReplacement(arn, Matcher.quoteReplacement(value));
        }
        return each.appendTail(arn).toString();
    }

    /**
     * The value the ARN {@code arn} of the format {@code format} gives {@code variable}: its partition, Region or
     * account where the format holds the variable in that part, else the one its resource holds; null where it gives
     * none.
     */
    private static String variable(RequestResourceMembers.ArnFormat format, String arn, String variable) {
        if (format == null || arn == null || !format.pattern().matcher(arn).matches()) {
            return null;
        }
        AwsArnUtils.Arn written = AwsArnUtils.parse(format.format());
        AwsArnUtils.Arn given = AwsArnUtils.parse(arn);
        int part = List.of(written.partition(), written.service(), written.region(), written.accountId())
                .indexOf("${" + variable + "}");
        if (part >= 0) {
            return List.of(given.partition(), given.service(), given.region(), given.accountId()).get(part);
        }
        return format.variable(arn, variable);
    }
}
