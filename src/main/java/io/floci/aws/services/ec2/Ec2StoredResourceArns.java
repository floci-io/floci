package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.DescribedRecords;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PlannedResources;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Finds the EC2 resource a request names by a member it finds the resource by, in the records holding what the member
 * names ({@code findRecords}), the resource a record it holds gives in the member the request-resources table names,
 * and reads the tags of the resource an ARN names.
 */
@ApplicationScoped
public class Ec2StoredResourceArns implements StoredResourceArns {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder().build();

    private final Ec2Service ec2;
    private final RegionResolver regionResolver;
    private final Instance<Ec2QueryHandler> queryHandler;
    private final Instance<Ec2LaunchTemplateSelections> selections;

    /** Reads what EC2 holds, and asks no handler what a request makes ({@link #planned}). */
    public Ec2StoredResourceArns(Ec2Service ec2, RegionResolver regionResolver) {
        this(ec2, regionResolver, null, null);
    }

    @Inject
    public Ec2StoredResourceArns(Ec2Service ec2, RegionResolver regionResolver, Instance<Ec2QueryHandler> queryHandler,
                                 Instance<Ec2LaunchTemplateSelections> selections) {
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
        this.queryHandler = queryHandler;
        this.selections = selections;
    }

    @Override
    public String namespace() {
        return "ec2";
    }

    @Override
    public Map<String, String> storedTags(String resource) {
        if (!AwsArnUtils.isArn(resource)) {
            return Map.of();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String[] parts = arn.resource().split("/", 2);
        if (!"ec2".equals(arn.service()) || parts.length != 2 || parts[1].isEmpty()
                || resource.contains("*") || resource.contains("?")) {
            return Map.of();
        }
        String account = arn.accountId().isEmpty() ? regionResolver.getAccountId() : arn.accountId();
        String region = arn.region().isEmpty() ? regionResolver.getRegion() : arn.region();
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : ec2.heldTags(account, region, IamConditionContextResolver.resourceType(namespace(), resource),
                parts[1])) {
            tags.put(tag.getKey(), tag.getValue() == null ? "" : tag.getValue());
        }
        return tags;
    }

    /**
     * The ARN of the resource the caller's record named by {@code value} gives in its {@code described} member, filled
     * by the structure key the request-resources table reads from that member of an EC2 type's record (a peering
     * connection's {@code AccepterVpcInfo}, by {@code ec2:AccepterVpc}: the accepter VPC, in its own Region and
     * account), as EC2 holds the record of that type for the caller ({@link Ec2Service#heldResources}, a read that
     * writes nothing). Empty when no type's key reads that member, the caller holds no such record, as for a
     * connection the caller does not see from the Region, which the handler refuses, or the structure leaves out a
     * field the ARN needs.
     */
    @Override
    public Optional<String> described(String member, String value, String described, JsonNode request,
                                      String region) {
        return RequestResources.describedArn(namespace(), described,
                type -> ec2.heldResources(region, type, List.of(value)).get(value), region, ec2.callerAccountId(),
                regionResolver::partitionForRegion);
    }

    /**
     * What EC2 holds for the caller under the id the ARN {@code resource} names, in the ARN's Region, the caller's
     * where it names none, as its handlers find it ({@link Ec2Service#heldResources}, a read that writes nothing): the
     * record the request-resources table reads the keys of its type from. The type is the one whose generated ARN
     * format the ARN fits, and the id the one variable of that format past its partition, Region and account. Empty
     * for an ARN of another account, whose resources the caller's handlers do not find, an id left open, an ARN of no
     * type, or a resource EC2 holds no record of.
     */
    @Override
    public Optional<Object> heldRecord(String resource) {
        if (!AwsArnUtils.isArn(resource) || resource.contains("*") || resource.contains("?")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        String type = IamConditionContextResolver.resourceType(namespace(), resource);
        Optional<String> id = type == null ? Optional.empty() : RequestResources.idOf(namespace(), type, resource);
        if (id.isEmpty() || !arn.accountId().isEmpty() && !arn.accountId().equals(regionResolver.getAccountId())) {
            return Optional.empty();
        }
        String region = arn.region().isEmpty() ? regionResolver.getRegion() : arn.region();
        return Optional.ofNullable(ec2.heldResources(region, type, List.of(id.get())).get(id.get()));
    }

    /** The account holding EC2's resource of {@code type} under {@code id} ({@link Ec2Service#heldAccount}). */
    @Override
    public Optional<String> heldAccount(String type, String id, String region) {
        return ec2.heldAccount(region, type, id);
    }

    /** None: EC2 finds a resource by the member the table names it by ({@link #findByMembers}). */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The ARN of the caller's resource of {@code type} a request names by the one member {@code members} gives, as the
     * table writes its path, holding the one value {@code names} gives: the one resource the records holding what the
     * member names give the id of ({@code findRecords}), each listing served by EC2's handler
     * ({@link Ec2QueryHandler#handle}) with the value as its request's entry where it takes one, and of every record
     * otherwise. A launch template's name reads the template the launch then takes
     * ({@link Ec2Service#describeLaunchTemplates}). Empty for another number of members or values, a member the table
     * gives no records of, a listing the handler refuses, no such resource, or more than one.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        if (queryHandler == null || members.size() != 1 || names.size() != 1) {
            return Optional.empty();
        }
        String value = names.getFirst();
        Set<String> ids = new LinkedHashSet<>();
        for (DescribedRecords.Finding finding : DescribedRecords.findings(namespace(), type, members.getFirst())) {
            MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
            if (finding.request() != null) {
                request.putSingle(finding.request(), value);
            }
            Response response = queryHandler.get().handle(finding.operation(), request, region);
            if (response.getStatus() < 300 && response.getEntity() != null) {
                ids.addAll(DescribedRecords.found(finding, Ec2QueryHandler.CLIENT, response.getEntity().toString(),
                        value));
            }
        }
        return ids.size() == 1 ? RequestResources.arnOf(namespace(), type, ids.iterator().next(),
                regionResolver.partitionForRegion(region), region, regionResolver.getAccountId()) : Optional.empty();
    }

    /**
     * Of the data of the version of the launch template a launch names, what the launch takes beside its own
     * parameters, as EC2's handler reads the request and applies it
     * ({@link Ec2QueryHandler#runInstancesTemplateTaken}).
     */
    @Override
    public Optional<JsonNode> parameters(String type, Map<String, String> names, Map<String, String> request,
                                         String region) {
        if (queryHandler == null) {
            return Optional.empty();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        return queryHandler.get().runInstancesTemplateTaken(sent, region).map(MAPPER::valueToTree);
    }

    /**
     * What a request makes and uses, as EC2's handler says while serving it as a dry run
     * ({@link Ec2QueryHandler#handle} of the action the request names, with its own parameters and {@code DryRun}),
     * once for the request: each record it would store and each it holds that it would use, and each launch a fleet
     * makes from a launch template it names ({@link PlannedResources}). The dry run checks everything the request is
     * refused for and stores nothing, and it pins what the request then takes (the subnet a launch naming none is
     * placed in, the version of a launch template, the EBS defaults its volumes get), so the request makes what its
     * authorization read. Nothing for a request of another action than {@code operation}, which is no check of what
     * it makes.
     */
    @Override
    public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
        String action = request.get("Action");
        if (queryHandler == null || action == null
                || !operation.substring(operation.indexOf(':') + 1).equals(action)) {
            return PlannedResources.Plan.NONE;
        }
        Supplier<PlannedResources.Plan> dryRun = () -> {
            MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
            request.forEach(sent::putSingle);
            sent.putSingle("DryRun", "true");
            return PlannedResources.capture(() -> queryHandler.get().handle(action, sent, region));
        };
        try {
            return selections.get().plan(regionResolver.getAccountId(), region, request, dryRun);
        } catch (ContextNotActiveException expected) {
            return dryRun.get();
        }
    }
}
