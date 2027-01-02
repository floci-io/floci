package io.floci.aws.services.rds;

import io.floci.aws.core.common.DescribedRecords;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RecordMembers;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.docdb.DocDbQueryHandler;
import io.floci.aws.services.docdb.DocDbService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The RDS ARN namespace is shared by RDS and DocumentDB: the resources each holds, and the records the
 * request-resources table reads the condition keys of one from, as the service owning it describes it.
 */
@ApplicationScoped
public class RdsStoredResourceArns implements StoredResourceArns {
    private static final String DB_INSTANCE = "db";

    private final RdsService rds;
    private final DocDbService documentDb;
    private final Instance<RdsQueryHandler> handler;
    private final Instance<DocDbQueryHandler> documentHandler;

    @Inject
    public RdsStoredResourceArns(RdsService rds, DocDbService documentDb, Instance<RdsQueryHandler> handler,
                                 Instance<DocDbQueryHandler> documentHandler) {
        this.rds = rds;
        this.documentDb = documentDb;
        this.handler = handler;
        this.documentHandler = documentHandler;
    }

    @Override
    public String namespace() {
        return "rds";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return rds.findStoredArn(type, names, region);
    }

    /**
     * As {@link #find}, and the DB instance a request names by its resource ID, the one member the table finds a DB
     * instance by (a point-in-time restore's {@code SourceDbiResourceId}, read where the request leaves its identifier
     * out), as RDS holds it for the caller; none for a resource ID it holds no instance of.
     */
    @Override
    public Optional<String> findByMembers(String type, List<String> members, List<String> names, String region) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedInstanceArnByResourceId(names.getFirst(), region) : Optional.empty();
        }
        return find(type, names, region);
    }

    /**
     * As {@link #recordedValues}, and for the DB instance found by its resource ID, what the one RDS holds of that ID
     * recorded: the live instance's description, or what the automated backup kept of it in the Region holds, the one
     * retained after its deletion even where a live instance of the same name holds its ARN now.
     */
    @Override
    public Map<String, List<String>> foundRecordedValues(String arn, String type, List<String> members,
                                                         List<String> names, String region,
                                                         Collection<String> recorded) {
        if (DB_INSTANCE.equals(type)) {
            return names.size() == 1 ? rds.storedRecordArnByResourceId(names.getFirst(), region)
                    .map(held -> recordedValues(held, recorded)).orElse(Map.of()) : Map.of();
        }
        return recordedValues(arn, recorded);
    }

    /**
     * The resources a request's {@code member} names through the records RDS lists of it ({@code throughRecords}): the
     * ARN each record {@code value} names holds in its member the table gives, as RDS's handler answers the listing
     * operation the table gives for it (DescribeExportTasks' {@code SourceArn} for an {@code ExportTaskIdentifier}).
     * None for a member the table resolves nothing through, or a value naming no record, which the handler refuses.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        Optional<DescribedRecords.Through> through = DescribedRecords.through(namespace(), member);
        if (through.isEmpty() || handler == null) {
            return List.of();
        }
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        request.putSingle(member, value);
        Response response = handler.get().handle(through.get().operation(), request, region);
        if (response.getStatus() >= 300 || response.getEntity() == null) {
            return List.of();
        }
        return DescribedRecords.listed(through.get(), RdsQueryHandler.CLIENT, response.getEntity().toString()).stream()
                .map(record -> RecordMembers.scalar(record, through.get().arn()))
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * The record RDS or DocumentDB, whose ARNs are of the same namespace, holds of the resource {@code arn} names, as
     * the listing operation of its type reports it ({@link DescribedRecords#record}): the type the one whose generated
     * ARN format the ARN fits, the record the one the service that owns it keeps under that exact ARN in the ARN's
     * account and Region, as its Describe writes it. A cluster's is written under its monitor, which a member's
     * creation holds while it adds itself. Empty for an ARN of no type, or of a type either holds no record of.
     */
    @Override
    public Optional<Object> heldRecord(String arn) {
        String type = IamConditionContextResolver.resourceType(namespace(), arn);
        if (type == null || handler == null) {
            return Optional.empty();
        }
        return written(type, arn).flatMap(written -> DescribedRecords.record(namespace(), type, written.client(),
                written.xml(), written.stored())).map(Object.class::cast);
    }

    /**
     * What the service owning the resource {@code arn} names writes of its record in its Describe, with its client and
     * the record it stores: for an automated backup, the DB instance it was kept of as a point-in-time restore from it
     * reads it ({@link RdsService#storedBackupInstance}), whose properties the backup holds, none where RDS holds no
     * such instance.
     */
    private Optional<Written> written(String type, String arn) {
        RdsQueryHandler relational = handler.get();
        return switch (type) {
            case "snapshot" -> rds.storedSnapshot(arn)
                    .map(snapshot -> relational(relational.dbSnapshotXml(snapshot), snapshot));
            case "auto-backup" -> rds.storedInstanceAutomatedBackup(arn)
                    .map(backup -> relational(relational.instanceAutomatedBackupXml(backup),
                            rds.storedBackupInstance(arn).map(Object.class::cast).orElse(Map.of())));
            case "deployment" -> rds.storedBlueGreenDeployment(arn).map(deployment -> relational(
                    RdsQueryHandler.listedBlueGreenDeploymentXml(deployment), deployment));
            case "db" -> one(arn, documentDb.storedInstance(arn)
                            .map(instance -> document(documentHandler.get().instanceXml(instance), instance)),
                    rds.storedInstance(arn).map(instance -> relational(relational.dbInstanceXml(instance), instance)));
            case "cluster" -> one(arn, documentDb.storedCluster(arn)
                            .map(cluster -> document(documentHandler.get().clusterXml(cluster), cluster)),
                    rds.storedCluster(arn).map(cluster -> {
                        synchronized (cluster) {
                            return relational(relational.dbClusterXml(cluster), RecordMembers.tree(cluster));
                        }
                    }));
            case "cluster-snapshot" -> one(arn, documentDb.storedClusterSnapshot(arn)
                            .map(snapshot -> document(documentHandler.get().snapshotXml(snapshot), snapshot)),
                    rds.storedClusterSnapshot(arn)
                            .map(snapshot -> relational(relational.dbClusterSnapshotXml(snapshot), snapshot)));
            default -> Optional.empty();
        };
    }

    private static Written relational(String xml, Object stored) {
        return new Written(RdsQueryHandler.CLIENT, xml, stored);
    }

    private static Written document(String xml, Object stored) {
        return new Written(DocDbQueryHandler.CLIENT, xml, stored);
    }

    /**
     * The record of the one of DocumentDB and RDS holding the ARN; refused where both hold it, which a create naming an
     * identifier the other holds is refused for.
     */
    private static Optional<Written> one(String arn, Optional<Written> document, Optional<Written> relational) {
        if (document.isPresent() && relational.isPresent()) {
            throw new IllegalStateException("Both DocumentDB and RDS hold " + arn);
        }
        return document.or(() -> relational);
    }

    /** A record as the service of {@code client} writes it in its Describe, and as it stores it. */
    private record Written(String client, String xml, Object stored) {
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        // Match Query dispatch precedence, including an owner's empty tag set after untagging.
        return documentDb.storedResourceTags(arn)
                .orElseGet(() -> rds.storedTags(arn));
    }
}
