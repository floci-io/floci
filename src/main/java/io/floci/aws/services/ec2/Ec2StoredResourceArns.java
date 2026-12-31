package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PlannedResources;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Resolves EC2 names, attachments, and IAM instance profile and network ACL associations, the resource a record it
 * holds gives in the member the request-resources table names, and reads the tags of the resource an ARN names.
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
        String id = parts[1];
        if ("key-pair".equals(parts[0])) {
            // A key pair's ARN names it by its name; its tags are kept under its id.
            Optional<String> keyPairId = ec2.keyPairId(account, region, id);
            if (keyPairId.isEmpty()) {
                return Map.of();
            }
            id = keyPairId.get();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        for (Tag tag : ec2.resourceTags(account, region, id)) {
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

    @Override
    public Optional<String> findByMembers(String type, List<String> names, String region) {
        if (("instance".equals(type) || "network-interface".equals(type)) && names.size() == 1) {
            return ec2.networkInterfaceAttachmentArns(region, names.getFirst()).stream()
                    .filter(arn -> AwsArnUtils.parse(arn).resource().startsWith(type + "/"))
                    .findFirst();
        }
        return find(type, names, region);
    }

    /**
     * As {@link #findByMembers(String, List, String)}, and the instance an IAM instance profile association links,
     * which ReplaceIamInstanceProfileAssociation and DisassociateIamInstanceProfile name by its {@code AssociationId},
     * and the subnet a network ACL association links, which ReplaceNetworkAclAssociation names so, as EC2 holds each
     * for the caller; none for an association it does not hold, which the handler refuses.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        boolean association = List.of("AssociationId").equals(members) && names.size() == 1;
        if (association && "instance".equals(type)) {
            return ec2.iamInstanceProfileAssociationInstanceArn(region, names.getFirst());
        }
        if (association && "subnet".equals(type)) {
            return ec2.networkAclAssociationSubnetArn(region, names.getFirst());
        }
        return findByMembers(type, names, region);
    }

    /**
     * Of the data of the version of a launch template a launch names by its id, its name and its version, what the
     * launch takes beside its own parameters ({@link Ec2LaunchTemplateInputs#taken}), as RunInstances applies it.
     */
    @Override
    public Optional<JsonNode> parameters(String type, Map<String, String> names, Map<String, String> request,
                                         String region) {
        if (!"launch-template".equals(type)) {
            return Optional.empty();
        }
        MultivaluedMap<String, String> sent = new MultivaluedHashMap<>();
        request.forEach(sent::putSingle);
        return ec2.heldLaunchTemplateData(region, names.get("LaunchTemplateId"), names.get("LaunchTemplateName"),
                names.get("Version")).map(data -> MAPPER.valueToTree(Ec2LaunchTemplateInputs.taken(data, sent)));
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

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return "launch-template".equals(type) && names.size() == 1
                ? ec2.findLaunchTemplateArn(region, names.getFirst()) : Optional.empty();
    }
}
