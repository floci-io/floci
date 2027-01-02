package io.floci.aws.services.efs;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.AccountPreferences;
import io.floci.aws.services.efs.model.BackupPolicy;
import io.floci.aws.services.efs.model.CreateAccessPointRequest;
import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.services.efs.model.CreateMountSessionRequest;
import io.floci.aws.services.efs.model.CreateMountTargetRequest;
import io.floci.aws.services.efs.model.CreateReplicationConfigurationRequest;
import io.floci.aws.services.efs.model.CreateTagsRequest;
import io.floci.aws.services.efs.model.DeleteTagsRequest;
import io.floci.aws.services.efs.model.DescribeAccessPointsResponse;
import io.floci.aws.services.efs.model.DescribeFileSystemsRequest;
import io.floci.aws.services.efs.model.DescribeFileSystemsResponse;
import io.floci.aws.services.efs.model.DescribeMountTargetSecurityGroupsResponse;
import io.floci.aws.services.efs.model.DescribeMountTargetsRequest;
import io.floci.aws.services.efs.model.DescribeMountTargetsResponse;
import io.floci.aws.services.efs.model.DescribeReplicationConfigurationsRequest;
import io.floci.aws.services.efs.model.DescribeReplicationConfigurationsResponse;
import io.floci.aws.services.efs.model.DestinationToCreate;
import io.floci.aws.services.efs.model.FileSystem;
import io.floci.aws.services.efs.model.FileSystemProtectionDescription;
import io.floci.aws.services.efs.model.FileSystemSize;
import io.floci.aws.services.efs.model.IpAddressType;
import io.floci.aws.services.efs.model.LifeCycleState;
import io.floci.aws.services.efs.model.LifecyclePolicy;
import io.floci.aws.services.efs.model.ListTagsForResourceResponse;
import io.floci.aws.services.efs.model.ModifyMountTargetSecurityGroupsRequest;
import io.floci.aws.services.efs.model.MountSession;
import io.floci.aws.services.efs.model.MountSessionEndpoint;
import io.floci.aws.services.efs.model.MountTarget;
import io.floci.aws.services.efs.model.PerformanceMode;
import io.floci.aws.services.efs.model.PutAccountPreferencesRequest;
import io.floci.aws.services.efs.model.ReplicationConfigurationDescription;
import io.floci.aws.services.efs.model.ReplicationDestination;
import io.floci.aws.services.efs.model.ReplicationOverwriteProtection;
import io.floci.aws.services.efs.model.ResourceIdPreference;
import io.floci.aws.services.efs.model.Tag;
import io.floci.aws.services.efs.model.TagResourceRequest;
import io.floci.aws.services.efs.model.UpdateFileSystemProtectionRequest;
import io.floci.aws.services.efs.model.UpdateFileSystemRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@ApplicationScoped
public class EfsService implements Resettable {

    private static final Logger LOG = Logger.getLogger(EfsService.class);
    private static final String EFS_ARN_SERVICE = "elasticfilesystem";
    private static final String LEGACY_VPC_ID = "vpc-12345678";
    private static final String DEFAULT_IPV4_ADDRESS = "10.0.0.10";
    private static final String DEFAULT_IPV6_ADDRESS = "2001:db8::10";
    /** An address reserved for documentation: Floci runs no NFS server for a mount session to reach. */
    private static final String SESSION_IPV4_ADDRESS = "192.0.2.10";
    private static final int SESSION_PORT = 443;
    private static final String LONG_ID = "LONG_ID";

    private final StorageBackend<String, FileSystem> fileSystemStore;
    private final StorageBackend<String, MountTarget> mountTargetStore;
    private final StorageBackend<String, AccessPointDescription> accessPointStore;
    private final StorageBackend<String, String> fileSystemPolicyStore;
    // The unique id each file system policy keeps each role or user it names by, by the ARN it names it with, as IAM
    // reads them when the policy is saved, under the policy's key.
    private final StorageBackend<String, Map<String, String>> fileSystemPolicyPrincipalStore;
    // Keeps the principals a file system policy names by unique id; none outside a running emulator.
    private IamService iamService;
    private final StorageBackend<String, BackupPolicy> backupPolicyStore;
    private final StorageBackend<String, List<LifecyclePolicy>> lifecycleConfigurationStore;
    private final StorageBackend<String, ReplicationConfigurationDescription> replicationStore;
    /** Replication configurations span two file systems, so changing one takes this lock before any file system's. */
    private final Object replicationLock = new Object();
    private final ConcurrentHashMap<String, Object> syncLocks = new ConcurrentHashMap<>();
    private final RegionResolver regionResolver;
    private final Ec2Service ec2Service;
    private final SignedMarkers pageMarkers = new SignedMarkers(128);

    private Object lockFor(String key) {
        return syncLocks.computeIfAbsent(key, k -> new Object());
    }

    @Inject
    public EfsService(StorageFactory storageFactory, RegionResolver regionResolver, Ec2Service ec2Service,
                      IamService iamService) {
        this(storageFactory, regionResolver, ec2Service);
        this.iamService = iamService;
    }

    public EfsService(StorageFactory storageFactory, RegionResolver regionResolver, Ec2Service ec2Service) {
        this.regionResolver = regionResolver;
        this.ec2Service = ec2Service;
        this.fileSystemStore = storageFactory.create("efs", "efs-filesystems.json",
                new TypeReference<Map<String, FileSystem>>() {});
        this.mountTargetStore = storageFactory.create("efs", "efs-mounttargets.json",
                new TypeReference<Map<String, MountTarget>>() {});
        this.accessPointStore = storageFactory.create("efs", "efs-accesspoints.json",
                new TypeReference<Map<String, AccessPointDescription>>() {});
        this.fileSystemPolicyStore = storageFactory.create("efs", "efs-policies.json",
                new TypeReference<Map<String, String>>() {});
        this.fileSystemPolicyPrincipalStore = storageFactory.create("efs", "efs-policy-principals.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.backupPolicyStore = storageFactory.create("efs", "efs-backuppolicies.json",
                new TypeReference<Map<String, BackupPolicy>>() {});
        this.lifecycleConfigurationStore = storageFactory.create("efs", "efs-lifecycle.json",
                new TypeReference<Map<String, List<LifecyclePolicy>>>() {});
        this.replicationStore = storageFactory.create("efs", "efs-replications.json",
                new TypeReference<Map<String, ReplicationConfigurationDescription>>() {});
    }

    @Override
    public void clear() {
        fileSystemStore.clear();
        mountTargetStore.clear();
        accessPointStore.clear();
        fileSystemPolicyStore.clear();
        fileSystemPolicyPrincipalStore.clear();
        backupPolicyStore.clear();
        lifecycleConfigurationStore.clear();
        replicationStore.clear();
        syncLocks.clear();
    }

    // --- File Systems ---

    public FileSystem createFileSystem(CreateFileSystemRequest request, String region) {
        String token = request.getCreationToken() != null ? request.getCreationToken() : UUID.randomUUID().toString();

        synchronized (lockFor(region + "::create::" + token)) {
        for (FileSystem existing : fileSystemStore.scan(k -> k.startsWith(region + "::"))) {
            if (token.equals(existing.getCreationToken())) {
                throw EfsException.fileSystemAlreadyExists(existing.getCreationToken(), existing.getFileSystemId());
            }
        }

        String fsId = "fs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        String regionKey = regionKey(region, fsId);
        
        FileSystem fs = new FileSystem();
        fs.setFileSystemId(fsId);
        fs.setCreationToken(token);
        fs.setCreationTime(Instant.now().getEpochSecond());
        fs.setLifeCycleState(LifeCycleState.available.name());
        fs.setFileSystemArn(regionResolver.buildArn("elasticfilesystem", region, "file-system/" + fsId));
        fs.setOwnerId(regionResolver.getAccountId());
        fs.setNumberOfMountTargets(0);
        fs.setPerformanceMode(request.getPerformanceMode() != null ? request.getPerformanceMode().name() : "generalPurpose");
        fs.setThroughputMode(request.getThroughputMode() != null ? request.getThroughputMode().name() : "bursting");
        if ("PROVISIONED".equalsIgnoreCase(fs.getThroughputMode()) && request.getProvisionedThroughputInMibps() != null) {
            fs.setProvisionedThroughputInMibps(request.getProvisionedThroughputInMibps());
        }
        fs.setEncrypted(request.getEncrypted() != null ? request.getEncrypted() : false);
        fs.setKmsKeyId(request.getKmsKeyId());
        if (request.getAvailabilityZoneName() != null) {
            fs.setAvailabilityZoneName(request.getAvailabilityZoneName());
            fs.setAvailabilityZoneId(AvailabilityZoneIds.forZoneName(region, request.getAvailabilityZoneName()));
        }
        
        if (request.getTags() != null) {
            fs.setTags(new ArrayList<>(request.getTags()));
        } else {
            fs.setTags(new ArrayList<>());
        }

        FileSystemSize size = new FileSystemSize();
        size.setValue(0L);
        size.setValueInIA(0L);
        size.setValueInStandard(0L);
        fs.setSizeInBytes(size);

        // "Replication overwrite protection is ENABLED by default" -- the file system is
        // writeable and cannot be a replication destination until something disables it.
        fs.setFileSystemProtection(protection(ReplicationOverwriteProtection.ENABLED));

        fileSystemStore.put(regionKey, fs);
        
        BackupPolicy bp = new BackupPolicy();
        bp.setStatus(request.getBackup() != null && !request.getBackup() ? "DISABLED" : "ENABLED");
        backupPolicyStore.put(regionKey, bp);
        
        return fs;
        }
    }

    public DescribeFileSystemsResponse describeFileSystems(String region, DescribeFileSystemsRequest request) {
        List<FileSystem> results = fileSystemStore.scan(k -> k.startsWith(region + "::")).stream()
            .filter(fs -> request.getFileSystemId() == null
                    || request.getFileSystemId().equals(fs.getFileSystemId()))
            .filter(fs -> request.getCreationToken() == null
                    || request.getCreationToken().equals(fs.getCreationToken()))
            .map(fs -> {
                if (fs.getTags() != null) {
                    fs.getTags().stream().filter(t -> "Name".equals(t.getKey())).findFirst().ifPresent(tag -> {
                        fs.setName(tag.getValue());
                    });
                }
                return withDefaultProtection(fs);
            })
            .sorted(Comparator.comparing(FileSystem::getFileSystemId))
            .collect(Collectors.toList());

        if (results.isEmpty() && request.getFileSystemId() != null) {
            throw EfsException.fileSystemNotFound(request.getFileSystemId());
        }

        int maxItems = request.getMaxItems() != null ? request.getMaxItems() : 100;
        int startIndex = 0;
        if (request.getMarker() != null && !request.getMarker().isEmpty()) {
            for (int i = 0; i < results.size(); i++) {
                if (results.get(i).getFileSystemId().equals(request.getMarker())) {
                    startIndex = i + 1;
                    break;
                }
            }
        }
        
        List<FileSystem> paginated = new ArrayList<>();
        String nextMarker = null;
        for (int i = startIndex; i < results.size(); i++) {
            if (paginated.size() >= maxItems) {
                nextMarker = results.get(i - 1).getFileSystemId();
                break;
            }
            paginated.add(results.get(i));
        }

        DescribeFileSystemsResponse response = new DescribeFileSystemsResponse();
        response.setFileSystems(paginated);
        response.setMarker(request.getMarker());
        response.setNextMarker(nextMarker);
        return response;
    }

    /** The Region's stored file system of the id; empty for one EFS holds none of. */
    public Optional<FileSystem> findFileSystem(String region, String fileSystemId) {
        return fileSystemId == null ? Optional.empty() : fileSystemStore.get(regionKey(region, fileSystemId));
    }

    /** The Region's stored mount target of the id; empty for one EFS holds none of. */
    public Optional<MountTarget> findMountTarget(String region, String mountTargetId) {
        return mountTargetId == null ? Optional.empty() : mountTargetStore.get(regionKey(region, mountTargetId));
    }

    /** The Region's stored access point of the id; empty for one EFS holds none of. */
    public Optional<AccessPointDescription> findAccessPoint(String region, String accessPointId) {
        return accessPointId == null ? Optional.empty() : accessPointStore.get(regionKey(region, accessPointId));
    }

    /** Looks up the exact ARN in its owning account, including outside a request. */
    public Optional<AccessPointDescription> findAccessPointByArn(String accessPointArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(accessPointArn);
        return AccountAwareStorageBackend.readInAccount(
                        accessPointStore, arn.accountId(), regionKey(arn.region(), arn.resourceId()))
                .filter(point -> accessPointArn.equals(point.getAccessPointArn()));
    }

    public FileSystem getFileSystem(String region, String fileSystemId) {
        FileSystem fs = fileSystemStore.get(regionKey(region, fileSystemId)).orElse(null);
        if (fs == null) {
            throw EfsException.fileSystemNotFound(fileSystemId);
        }
        return withDefaultProtection(fs);
    }

    private static FileSystemProtectionDescription protection(ReplicationOverwriteProtection value) {
        FileSystemProtectionDescription description = new FileSystemProtectionDescription();
        description.setReplicationOverwriteProtection(value);
        return description;
    }

    /**
     * AWS always reports a protection status; there is no such thing as a file system
     * without one. Applied on read as well as on create so that file systems already in
     * a persisted store -- written before protection was modelled -- describe the same
     * as one created today, rather than omitting the field.
     */
    private static FileSystem withDefaultProtection(FileSystem fs) {
        if (fs.getFileSystemProtection() == null) {
            fs.setFileSystemProtection(protection(ReplicationOverwriteProtection.ENABLED));
        }
        return fs;
    }

    public FileSystemProtectionDescription updateFileSystemProtection(
            String region, String fileSystemId, UpdateFileSystemProtectionRequest request) {
        // the replication lock first: a configuration reads and sets the destination's protection under it
        synchronized (replicationLock) {
            FileSystem fs = getFileSystem(region, fileSystemId);
            if (request != null && request.getReplicationOverwriteProtection() != null) {
                boolean destination = findReplication(region, fileSystemId)
                        .filter(c -> c.getDestinations().stream()
                                .anyMatch(d -> region.equals(d.getRegion()) && fileSystemId.equals(d.getFileSystemId())))
                        .isPresent();
                if (destination) {
                    throw EfsException.replicationAlreadyExists("The replication overwrite protection of file system "
                            + fileSystemId + " cannot be changed while it is a replication destination.");
                }
                setProtection(region, fileSystemId, request.getReplicationOverwriteProtection());
                return getFileSystem(region, fileSystemId).getFileSystemProtection();
            }
            return fs.getFileSystemProtection();
        }
    }

    public FileSystem updateFileSystem(String region, String fileSystemId, UpdateFileSystemRequest request) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            FileSystem fs = getFileSystem(region, fileSystemId);
            if (request.getThroughputMode() != null) {
                String mode = request.getThroughputMode().name();
                fs.setThroughputMode(mode);
                if (!"PROVISIONED".equalsIgnoreCase(mode)) {
                    fs.setProvisionedThroughputInMibps(null);
                }
            }
            if (request.getProvisionedThroughputInMibps() != null) {
                if (!"PROVISIONED".equalsIgnoreCase(fs.getThroughputMode())) {
                    throw EfsException.badRequest("ProvisionedThroughputInMibps is only valid with PROVISIONED throughput mode.");
                }
                fs.setProvisionedThroughputInMibps(request.getProvisionedThroughputInMibps());
            }
        fileSystemStore.put(regionKey(region, fileSystemId), fs);
        return fs;
        }
    }

    public void deleteFileSystem(String region, String fileSystemId) {
        // the replication lock is taken before any file system's, as a replication configuration changing two of them takes it
        synchronized (replicationLock) {
            deleteFileSystemLocked(region, fileSystemId);
        }
    }

    private void deleteFileSystemLocked(String region, String fileSystemId) {
        String key = regionKey(region, fileSystemId);
        synchronized (lockFor(key)) {
            if (fileSystemStore.get(key).isEmpty()) {
                throw EfsException.fileSystemNotFound(fileSystemId);
            }

        DescribeMountTargetsRequest descReq = new DescribeMountTargetsRequest();
        descReq.setFileSystemId(fileSystemId);
        List<MountTarget> mountTargets = describeMountTargets(region, descReq).getMountTargets();
        if (!mountTargets.isEmpty()) {
            throw EfsException.fileSystemInUse(fileSystemId);
        }

        // Clean up access points
        List<AccessPointDescription> accessPoints = describeAccessPoints(region, fileSystemId, null);
        for (AccessPointDescription ap : accessPoints) {
            accessPointStore.delete(regionKey(region, ap.getAccessPointId()));
        }

        // A replication configuration the file system is part of ends with it; a destination that stays is writeable again
        findReplication(region, fileSystemId).ifPresent(this::endReplication);

        // Clean up policies
        fileSystemPolicyStore.delete(key);
        fileSystemPolicyPrincipalStore.delete(key);
        backupPolicyStore.delete(key);
        lifecycleConfigurationStore.delete(key);

        fileSystemStore.delete(key);
        }
    }

    // --- Tags ---

    public void createTags(String region, String fileSystemId, CreateTagsRequest request) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            FileSystem fs = getFileSystem(region, fileSystemId);
            List<Tag> existing = fs.getTags();
            if (request.getTags() != null) {
                for (Tag newTag : request.getTags()) {
                    existing.removeIf(t -> t.getKey().equals(newTag.getKey()));
                    existing.add(newTag);
                }
            }
            fileSystemStore.put(regionKey(region, fileSystemId), fs);
        }
    }

    public void deleteTags(String region, String fileSystemId, DeleteTagsRequest request) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            FileSystem fs = getFileSystem(region, fileSystemId);
            if (request.getTagKeys() != null) {
                fs.getTags().removeIf(t -> request.getTagKeys().contains(t.getKey()));
            }
            fileSystemStore.put(regionKey(region, fileSystemId), fs);
        }
    }
    
    public void tagResource(String region, TagResourceRequest request) {
        synchronized (lockFor(regionKey(region, request.getResourceId()))) {
            List<Tag> existing = getResourceTags(region, request.getResourceId());
            if (request.getTags() != null) {
                for (Tag newTag : request.getTags()) {
                    existing.removeIf(t -> t.getKey().equals(newTag.getKey()));
                    existing.add(newTag);
                }
            }
            saveResourceTags(region, request.getResourceId(), existing);
        }
    }

    public void untagResource(String region, String resourceId, List<String> tagKeys) {
        synchronized (lockFor(regionKey(region, resourceId))) {
            List<Tag> existing = getResourceTags(region, resourceId);
            if (tagKeys != null) {
                existing.removeIf(t -> tagKeys.contains(t.getKey()));
            }
            saveResourceTags(region, resourceId, existing);
        }
    }

    public ListTagsForResourceResponse listTagsForResource(String region, String resourceId,
                                                           Integer maxResults, String nextToken) {
        String scope = "efs:tags:" + regionResolver.getAccountId() + ":" + region + ":" + resourceId;
        PaginatedResult<Tag> page = page(getResourceTags(region, resourceId), Tag::getKey,
                maxResults, nextToken, scope);
        ListTagsForResourceResponse res = new ListTagsForResourceResponse();
        res.setTags(page.items());
        res.setNextToken(page.nextToken());
        return res;
    }

    /**
     * The tags of the caller's file system or access point of the id, as a copy taken under the lock its tag changes
     * hold, so a concurrent change is seen whole or not at all; empty when EFS holds no such resource in the Region or
     * the one it holds has another ARN than {@code arn}. The resource is found before its lock is taken, so an id or a
     * Region EFS holds nothing of leaves no lock behind.
     */
    public Map<String, String> storedTags(String region, String resourceId, String arn) {
        if (tagsOf(region, resourceId, arn) == null) {
            return Map.of();
        }
        synchronized (lockFor(regionKey(region, resourceId))) {
            List<Tag> tags = tagsOf(region, resourceId, arn);
            Map<String, String> found = new LinkedHashMap<>();
            for (Tag tag : tags == null ? List.<Tag>of() : tags) {
                if (tag.getKey() != null) {
                    found.put(tag.getKey(), tag.getValue());
                }
            }
            return found;
        }
    }

    /** The stored tag list of the file system or access point of the id and ARN; null for none EFS holds. */
    private List<Tag> tagsOf(String region, String resourceId, String arn) {
        if (resourceId.startsWith("fs-")) {
            return findFileSystem(region, resourceId).filter(fs -> arn.equals(fs.getFileSystemArn()))
                    .map(FileSystem::getTags).orElse(null);
        }
        if (resourceId.startsWith("fsap-")) {
            return findAccessPoint(region, resourceId).filter(ap -> arn.equals(ap.getAccessPointArn()))
                    .map(AccessPointDescription::getTags).orElse(null);
        }
        return null;
    }

    private List<Tag> getResourceTags(String region, String resourceId) {
        if (resourceId.startsWith("fs-")) {
            return getFileSystem(region, resourceId).getTags();
        } else if (resourceId.startsWith("fsap-")) {
            AccessPointDescription ap = accessPointStore.get(regionKey(region, resourceId)).orElse(null);
            if (ap == null) throw EfsException.accessPointNotFound(resourceId);
            if (ap.getTags() == null) ap.setTags(new ArrayList<>());
            return ap.getTags();
        } else if (resourceId.startsWith("fsmt-")) {
            MountTarget mt = mountTargetStore.get(regionKey(region, resourceId)).orElse(null);
            if (mt == null) throw EfsException.mountTargetNotFound(resourceId);
            // Mount targets don't natively have tags in the emulator currently, so we'll just ignore for now or return empty.
            return new ArrayList<>();
        }
        throw EfsException.badRequest("Invalid resource ID: " + resourceId);
    }

    private void saveResourceTags(String region, String resourceId, List<Tag> tags) {
        if (resourceId.startsWith("fs-")) {
            FileSystem fs = getFileSystem(region, resourceId);
            fs.setTags(tags);
            fileSystemStore.put(regionKey(region, resourceId), fs);
        } else if (resourceId.startsWith("fsap-")) {
            AccessPointDescription ap = accessPointStore.get(regionKey(region, resourceId)).orElse(null);
            if (ap != null) {
                ap.setTags(tags);
                accessPointStore.put(regionKey(region, resourceId), ap);
            }
        }
    }

    // --- Replication ---

    public ReplicationConfigurationDescription createReplicationConfiguration(
            String region, String sourceFileSystemIdOrArn, CreateReplicationConfigurationRequest request) {
        String sourceFileSystemId = localFileSystemId(region, sourceFileSystemIdOrArn);
        List<DestinationToCreate> destinations = request == null ? null : request.getDestinations();
        if (destinations == null || destinations.size() != 1 || destinations.getFirst() == null) {
            throw EfsException.badRequest("Destinations must hold exactly one destination: a replication configuration has one.");
        }
        DestinationToCreate wanted = destinations.getFirst();
        synchronized (replicationLock) {
            FileSystem source = getFileSystem(region, sourceFileSystemId);
            if (!LifeCycleState.available.name().equals(source.getLifeCycleState())) {
                throw EfsException.incorrectLifeCycleState(sourceFileSystemId, source.getLifeCycleState());
            }
            if (findReplication(region, sourceFileSystemId).isPresent()) {
                throw EfsException.conflict("File system " + sourceFileSystemId
                        + " is already part of a replication configuration.");
            }
            String destinationRegion = wanted.getRegion() != null ? wanted.getRegion() : region;
            String destinationId = wanted.getFileSystemId() == null ? null : fileSystemIdOf(wanted.getFileSystemId());
            if (destinationId != null && AwsArnUtils.isArnFor(wanted.getFileSystemId(), EFS_ARN_SERVICE)) {
                AwsArnUtils.Arn destinationArn = AwsArnUtils.parse(wanted.getFileSystemId());
                if (!regionResolver.getAccountId().equals(destinationArn.accountId())) {
                    throw EfsException.fileSystemNotFound(wanted.getFileSystemId());
                }
                destinationRegion = AwsArnUtils.regionOrDefault(wanted.getFileSystemId(), destinationRegion);
            }
            FileSystem destination;
            if (destinationId == null) {
                if (wanted.getAvailabilityZoneName() != null
                        && !wanted.getAvailabilityZoneName().startsWith(destinationRegion)) {
                    throw EfsException.validation("Availability Zone " + wanted.getAvailabilityZoneName()
                            + " is not in Region " + destinationRegion + ".");
                }
                // EFS creates a new destination encrypted, with its Region's default key unless the request names one
                CreateFileSystemRequest created = new CreateFileSystemRequest();
                created.setEncrypted(true);
                created.setKmsKeyId(wanted.getKmsKeyId());
                created.setAvailabilityZoneName(wanted.getAvailabilityZoneName());
                destination = createFileSystem(created, destinationRegion);
            } else {
                destination = getFileSystem(destinationRegion, destinationId);
                if (destinationId.equals(sourceFileSystemId) && destinationRegion.equals(region)) {
                    throw EfsException.badRequest("A file system cannot be its own replication destination.");
                }
                if (!LifeCycleState.available.name().equals(destination.getLifeCycleState())) {
                    throw EfsException.incorrectLifeCycleState(destinationId, destination.getLifeCycleState());
                }
                if (findReplication(destinationRegion, destinationId).isPresent()) {
                    throw EfsException.conflict("File system " + destinationId
                            + " is already part of a replication configuration.");
                }
                // AWS refuses a destination that still has its replication overwrite protection on
                if (destination.getFileSystemProtection() == null
                        || destination.getFileSystemProtection().getReplicationOverwriteProtection()
                                != ReplicationOverwriteProtection.DISABLED) {
                    throw EfsException.validation("The replication overwrite protection of file system " + destinationId
                            + " must be disabled for it to be a replication destination.");
                }
                if (Boolean.TRUE.equals(source.getEncrypted()) && !Boolean.TRUE.equals(destination.getEncrypted())) {
                    throw EfsException.conflict("The source file system is encrypted, and destination file system "
                            + destinationId + " is not.");
                }
            }
            setProtection(destinationRegion, destination.getFileSystemId(), ReplicationOverwriteProtection.REPLICATING);

            long now = Instant.now().getEpochSecond();
            ReplicationDestination target = new ReplicationDestination();
            target.setStatus("ENABLED");
            target.setFileSystemId(destination.getFileSystemId());
            target.setRegion(destinationRegion);
            target.setLastReplicatedTimestamp(now);
            target.setOwnerId(regionResolver.getAccountId());
            target.setRoleArn(wanted.getRoleArn());
            ReplicationConfigurationDescription config = new ReplicationConfigurationDescription();
            config.setSourceFileSystemId(sourceFileSystemId);
            config.setSourceFileSystemRegion(region);
            config.setSourceFileSystemArn(source.getFileSystemArn());
            config.setOriginalSourceFileSystemArn(source.getFileSystemArn());
            config.setCreationTime(now);
            config.setSourceFileSystemOwnerId(regionResolver.getAccountId());
            config.setDestinations(new ArrayList<>(List.of(target)));
            replicationStore.put(regionKey(region, sourceFileSystemId), config);
            return config;
        }
    }

    public DescribeReplicationConfigurationsResponse describeReplicationConfigurations(
            String region, DescribeReplicationConfigurationsRequest request) {
        List<ReplicationConfigurationDescription> found;
        synchronized (replicationLock) {
            if (request.getFileSystemId() != null) {
                String fileSystemId = localFileSystemId(region, request.getFileSystemId());
                getFileSystem(region, fileSystemId);
                found = findReplication(region, fileSystemId).map(List::of).orElseThrow(
                        () -> EfsException.replicationNotFound(fileSystemId));
            } else {
                found = replicationStore.scan(k -> true).stream()
                        .filter(c -> region.equals(c.getSourceFileSystemRegion())
                                || c.getDestinations().stream().anyMatch(d -> region.equals(d.getRegion())))
                        .sorted(Comparator.comparing(ReplicationConfigurationDescription::getSourceFileSystemId))
                        .collect(Collectors.toList());
            }
        }
        String scope = "efs:replications:" + regionResolver.getAccountId() + ":" + region;
        PaginatedResult<ReplicationConfigurationDescription> page = page(found,
                ReplicationConfigurationDescription::getSourceFileSystemId,
                request.getMaxResults(), request.getNextToken(), scope);
        DescribeReplicationConfigurationsResponse response = new DescribeReplicationConfigurationsResponse();
        response.setReplications(page.items());
        response.setNextToken(page.nextToken());
        return response;
    }

    public void deleteReplicationConfiguration(String region, String sourceFileSystemId) {
        String fileSystemId = localFileSystemId(region, sourceFileSystemId);
        synchronized (replicationLock) {
            getFileSystem(region, fileSystemId);
            ReplicationConfigurationDescription config = findReplication(region, fileSystemId)
                    .orElseThrow(() -> EfsException.replicationNotFound(fileSystemId));
            endReplication(config);
        }
    }

    /** The configuration the file system is the source or a destination of, as a file system is part of only one. */
    private Optional<ReplicationConfigurationDescription> findReplication(String region, String fileSystemId) {
        return replicationStore.scan(k -> true).stream()
                .filter(c -> (region.equals(c.getSourceFileSystemRegion()) && fileSystemId.equals(c.getSourceFileSystemId()))
                        || c.getDestinations().stream()
                                .anyMatch(d -> region.equals(d.getRegion()) && fileSystemId.equals(d.getFileSystemId())))
                .findFirst();
    }

    /** Ends the replication: the destination is writeable again, with its replication overwrite protection re-enabled. */
    private void endReplication(ReplicationConfigurationDescription config) {
        replicationStore.delete(regionKey(config.getSourceFileSystemRegion(), config.getSourceFileSystemId()));
        for (ReplicationDestination destination : config.getDestinations()) {
            if (fileSystemStore.get(regionKey(destination.getRegion(), destination.getFileSystemId())).isPresent()) {
                setProtection(destination.getRegion(), destination.getFileSystemId(), ReplicationOverwriteProtection.ENABLED);
            }
        }
    }

    private void setProtection(String region, String fileSystemId, ReplicationOverwriteProtection value) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            FileSystem fs = getFileSystem(region, fileSystemId);
            fs.setFileSystemProtection(protection(value));
            fileSystemStore.put(regionKey(region, fileSystemId), fs);
        }
    }

    /**
     * The id of a file system given as an id or as an ARN of this account and the request's Region. An ARN of
     * another account or Region names no file system here, whatever its id.
     */
    private String localFileSystemId(String region, String idOrArn) {
        if (!AwsArnUtils.isArnFor(idOrArn, EFS_ARN_SERVICE, "file-system")) {
            return idOrArn;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(idOrArn);
        if (!regionResolver.getAccountId().equals(arn.accountId()) || !region.equals(arn.region())) {
            throw EfsException.fileSystemNotFound(idOrArn);
        }
        return arn.resourceId();
    }

    /** A file system id given as an id or as an ARN, as it is: the caller checks where it is. */
    private static String fileSystemIdOf(String idOrArn) {
        return AwsArnUtils.isArnFor(idOrArn, EFS_ARN_SERVICE, "file-system")
                ? AwsArnUtils.parse(idOrArn).resourceId() : idOrArn;
    }

    // --- Mount Targets ---

    public MountTarget createMountTarget(CreateMountTargetRequest request, String region) {
        if (request.getSubnetId() == null || request.getSubnetId().isBlank()) {
            throw EfsException.badRequest("SubnetId is required.");
        }
        IpAddressType addressType = request.getIpAddressType() != null
                ? request.getIpAddressType() : IpAddressType.IPV4_ONLY;
        if (addressType == IpAddressType.IPV6_ONLY && request.getIpAddress() != null) {
            throw EfsException.badRequest("IpAddress cannot be specified when IpAddressType is IPV6_ONLY.");
        }
        if (addressType == IpAddressType.IPV4_ONLY && request.getIpv6Address() != null) {
            throw EfsException.badRequest("Ipv6Address cannot be specified when IpAddressType is IPV4_ONLY.");
        }
        // the file system is what the request addresses: a missing one is reported before anything about the subnet
        getFileSystem(region, request.getFileSystemId());
        // a mount target lives in the zone and VPC of its subnet, and a subnet EC2 does not hold is refused as AWS does
        Subnet subnet;
        try {
            subnet = ec2Service.requireSubnet(region, request.getSubnetId());
        } catch (AwsException e) {
            throw "InvalidSubnetID.NotFound".equals(e.getErrorCode()) ? EfsException.subnetNotFound(request.getSubnetId()) : e;
        }
        synchronized (lockFor(regionKey(region, request.getFileSystemId()))) {
            FileSystem fs = getFileSystem(region, request.getFileSystemId());
            if (fs.getAvailabilityZoneName() != null && !fs.getAvailabilityZoneName().equals(subnet.getAvailabilityZone())) {
                throw EfsException.availabilityZonesMismatch("The subnet is in " + subnet.getAvailabilityZone()
                        + ", and the One Zone file system is in " + fs.getAvailabilityZoneName() + ".");
            }

            for (MountTarget existing : mountTargetStore.scan(k -> k.startsWith(region + "::"))) {
                if (existing.getFileSystemId().equals(request.getFileSystemId())) {
                    if (existing.getSubnetId().equals(request.getSubnetId())) {
                        throw EfsException.mountTargetConflict("Mount target already exists in this subnet");
                    }
                    // a target stored before the VPC and zone were read from the subnet carries made-up ones, which prove nothing
                    boolean readFromSubnet = existing.getVpcId() != null && !LEGACY_VPC_ID.equals(existing.getVpcId());
                    if (readFromSubnet && !existing.getVpcId().equals(subnet.getVpcId())) {
                        throw EfsException.mountTargetConflict("The mount targets of a file system must all be in the same VPC");
                    }
                    if (readFromSubnet && subnet.getAvailabilityZone() != null
                            && subnet.getAvailabilityZone().equals(existing.getAvailabilityZoneName())) {
                        throw EfsException.mountTargetConflict("Mount target already exists in this Availability Zone");
                    }
                }
            }
            
            String mtId = "fsmt-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        
            MountTarget mt = new MountTarget();
            mt.setMountTargetId(mtId);
            mt.setFileSystemId(request.getFileSystemId());
            mt.setSubnetId(request.getSubnetId());
            if (addressType != IpAddressType.IPV6_ONLY) {
                mt.setIpAddress(request.getIpAddress() != null ? request.getIpAddress() : DEFAULT_IPV4_ADDRESS);
            }
            if (addressType != IpAddressType.IPV4_ONLY) {
                mt.setIpv6Address(request.getIpv6Address() != null ? request.getIpv6Address() : DEFAULT_IPV6_ADDRESS);
            }
            mt.setIpAddressType(request.getIpAddressType());
            mt.setLifeCycleState(LifeCycleState.available);
            mt.setVpcId(subnet.getVpcId());
            mt.setAvailabilityZoneName(subnet.getAvailabilityZone());
            mt.setAvailabilityZoneId(subnet.getAvailabilityZoneId());
        mt.setNetworkInterfaceId("eni-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17));
        if (request.getSecurityGroups() != null) {
            mt.setSecurityGroups(new ArrayList<>(request.getSecurityGroups()));
        } else {
            mt.setSecurityGroups(new ArrayList<>());
        }

        fs.setNumberOfMountTargets(fs.getNumberOfMountTargets() + 1);
        fileSystemStore.put(regionKey(region, fs.getFileSystemId()), fs);
        
        mountTargetStore.put(regionKey(region, mtId), mt);
        return mt;
        }
    }

    public DescribeMountTargetsResponse describeMountTargets(String region, DescribeMountTargetsRequest request) {
        if (request.getFileSystemId() == null && request.getMountTargetId() == null && request.getAccessPointId() == null) {
            throw EfsException.badRequest("One of FileSystemId, MountTargetId, or AccessPointId must be specified.");
        }
        
        List<MountTarget> results = mountTargetStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(mt -> request.getFileSystemId() == null || mt.getFileSystemId().equals(request.getFileSystemId()))
                .filter(mt -> request.getMountTargetId() == null || mt.getMountTargetId().equals(request.getMountTargetId()))
                .sorted(Comparator.comparing(MountTarget::getMountTargetId))
                .collect(Collectors.toList());
                
        // If accessPointId is specified, we would need to filter by access point file system ID, 
        // but EFS AccessPoints resolve to a FileSystemId first.
        if (request.getAccessPointId() != null) {
            AccessPointDescription ap = accessPointStore.get(regionKey(region, request.getAccessPointId())).orElse(null);
            if (ap != null) {
                results = results.stream().filter(mt -> mt.getFileSystemId().equals(ap.getFileSystemId())).collect(Collectors.toList());
            } else {
                results = new ArrayList<>();
            }
        }
        
        int maxItems = request.getMaxItems() != null ? request.getMaxItems() : 1000;
        int startIndex = 0;
        if (request.getMarker() != null && !request.getMarker().isEmpty()) {
            for (int i = 0; i < results.size(); i++) {
                if (results.get(i).getMountTargetId().equals(request.getMarker())) {
                    startIndex = i + 1;
                    break;
                }
            }
        }
        
        List<MountTarget> paginated = new ArrayList<>();
        String nextMarker = null;
        for (int i = startIndex; i < results.size(); i++) {
            if (paginated.size() >= maxItems) {
                nextMarker = results.get(i - 1).getMountTargetId();
                break;
            }
            paginated.add(results.get(i));
        }

        DescribeMountTargetsResponse response = new DescribeMountTargetsResponse();
        response.setMountTargets(paginated);
        response.setMarker(request.getMarker());
        response.setNextMarker(nextMarker);
        return response;
    }

    public void deleteMountTarget(String region, String mountTargetId) {
        String key = regionKey(region, mountTargetId);
        synchronized (lockFor(key)) {
            MountTarget mt = mountTargetStore.get(key).orElse(null);
            if (mt == null) {
                throw EfsException.mountTargetNotFound(mountTargetId);
            }
            
            try {
                synchronized (lockFor(regionKey(region, mt.getFileSystemId()))) {
                    FileSystem fs = getFileSystem(region, mt.getFileSystemId());
                    fs.setNumberOfMountTargets(Math.max(0, fs.getNumberOfMountTargets() - 1));
                    fileSystemStore.put(regionKey(region, fs.getFileSystemId()), fs);
                    mountTargetStore.delete(key);
                }
            } catch (EfsException e) {
                LOG.debug("File system " + mt.getFileSystemId() + " already deleted, skipping parent count update during mount target deletion");
                mountTargetStore.delete(key);
            }
        }
    }

    public DescribeMountTargetSecurityGroupsResponse describeMountTargetSecurityGroups(String region, String mountTargetId) {
        MountTarget mt = mountTargetStore.get(regionKey(region, mountTargetId)).orElse(null);
        if (mt == null) {
            throw EfsException.mountTargetNotFound(mountTargetId);
        }
        DescribeMountTargetSecurityGroupsResponse res = new DescribeMountTargetSecurityGroupsResponse();
        res.setSecurityGroups(mt.getSecurityGroups());
        return res;
    }

    public void modifyMountTargetSecurityGroups(String region, String mountTargetId, ModifyMountTargetSecurityGroupsRequest request) {
        synchronized (lockFor(regionKey(region, mountTargetId))) {
            MountTarget mt = mountTargetStore.get(regionKey(region, mountTargetId)).orElse(null);
            if (mt == null) {
                throw EfsException.mountTargetNotFound(mountTargetId);
            }
            if (request.getSecurityGroups() != null) {
                mt.setSecurityGroups(new ArrayList<>(request.getSecurityGroups()));
            }
            mountTargetStore.put(regionKey(region, mountTargetId), mt);
        }
    }

    // --- Access Points ---

    public AccessPointDescription createAccessPoint(String region, CreateAccessPointRequest request) {
        String token = request.getClientToken() != null ? request.getClientToken() : UUID.randomUUID().toString();
        synchronized (lockFor(regionKey(region, "ap-token::" + token))) {
            synchronized (lockFor(regionKey(region, request.getFileSystemId()))) {
                // Validate file system exists
                getFileSystem(region, request.getFileSystemId());

                for (AccessPointDescription existing : accessPointStore.scan(k -> k.startsWith(region + "::"))) {
                    if (token.equals(existing.getClientToken())) {
                        throw EfsException.accessPointAlreadyExists(existing.getClientToken(), existing.getAccessPointId());
                    }
                }

        String apId = "fsap-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17);
        
        AccessPointDescription ap = new AccessPointDescription();
        ap.setAccessPointId(apId);
        ap.setAccessPointArn(regionResolver.buildArn("elasticfilesystem", region, "access-point/" + apId));
        ap.setClientToken(token);
        ap.setFileSystemId(request.getFileSystemId());
        ap.setPosixUser(request.getPosixUser());
        ap.setRootDirectory(request.getRootDirectory());
        if (request.getTags() != null) {
            ap.setTags(new ArrayList<>(request.getTags()));
            ap.getTags().stream().filter(t -> "Name".equals(t.getKey())).findFirst().ifPresent(tag -> {
                ap.setName(tag.getValue());
            });
        }
        ap.setLifeCycleState(LifeCycleState.available);
        ap.setOwnerId(regionResolver.getAccountId());
        
        accessPointStore.put(regionKey(region, apId), ap);
        return ap;
            }
        }
    }

    public List<AccessPointDescription> describeAccessPoints(String region, String fileSystemId, String accessPointId) {
        return accessPointStore.scan(k -> k.startsWith(region + "::")).stream()
                .filter(ap -> fileSystemId == null || ap.getFileSystemId().equals(fileSystemId))
                .filter(ap -> accessPointId == null || ap.getAccessPointId().equals(accessPointId))
                .map(ap -> {
                    if (ap.getTags() != null) {
                        ap.getTags().stream().filter(t -> "Name".equals(t.getKey())).findFirst().ifPresent(tag -> {
                            ap.setName(tag.getValue());
                        });
                    }
                    return ap;
                })
                .collect(Collectors.toList());
    }

    public DescribeAccessPointsResponse describeAccessPointsPage(String region, String fileSystemId,
                                                                 String accessPointId, Integer maxResults,
                                                                 String nextToken) {
        String scope = "efs:access-points:" + regionResolver.getAccountId() + ":" + region
                + ":" + fileSystemId + ":" + accessPointId;
        PaginatedResult<AccessPointDescription> page = page(
                describeAccessPoints(region, fileSystemId, accessPointId), AccessPointDescription::getAccessPointId,
                maxResults, nextToken, scope);
        DescribeAccessPointsResponse res = new DescribeAccessPointsResponse();
        res.setAccessPoints(page.items());
        res.setNextToken(page.nextToken());
        return res;
    }

    public void deleteAccessPoint(String region, String accessPointId) {
        String key = regionKey(region, accessPointId);
        AccessPointDescription ap = accessPointStore.get(key).orElse(null);
        if (ap == null) {
            throw EfsException.accessPointNotFound(accessPointId);
        }
        accessPointStore.delete(key);
    }

    // --- Policies ---

    /** Puts the file system's policy and returns it as it is shown. */
    public String putFileSystemPolicy(String region, String fileSystemId, String policy) {
        String key = regionKey(region, fileSystemId);
        synchronized (lockFor(key)) {
            getFileSystem(region, fileSystemId); // check exists
            fileSystemPolicyStore.put(key, policy);
            Map<String, String> kept = iamService == null || policy == null ? Map.of()
                    : iamService.keptPolicyPrincipals(policy);
            if (kept.isEmpty()) {
                fileSystemPolicyPrincipalStore.delete(key);
            } else {
                fileSystemPolicyPrincipalStore.put(key, kept);
            }
            return policyAsKept(key, policy);
        }
    }

    public String getFileSystemPolicy(String region, String fileSystemId) {
        getFileSystem(region, fileSystemId);
        String key = regionKey(region, fileSystemId);
        String policy = fileSystemPolicyStore.get(key).orElse(null);
        if (policy == null) {
            throw EfsException.policyNotFound(fileSystemId);
        }
        return policyAsKept(key, policy);
    }

    /** Package-private for tests: the IAM that keeps the principals a file system policy names by unique id. */
    void useIamService(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * {@code policy}, stored under {@code key}, as it is shown, by the ids it keeps: a role or user deleted since by
     * its unique id, as the IAM User Guide says "the principal ID appears in resource-based policies".
     */
    private String policyAsKept(String key, String policy) {
        return iamService == null || policy == null ? policy
                : iamService.resourcePolicyAsKept(policy, fileSystemPolicyPrincipalStore.get(key).orElse(null));
    }

    public void deleteFileSystemPolicy(String region, String fileSystemId) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            getFileSystem(region, fileSystemId);
            fileSystemPolicyStore.delete(regionKey(region, fileSystemId));
            fileSystemPolicyPrincipalStore.delete(regionKey(region, fileSystemId));
        }
    }

    public void putBackupPolicy(String region, String fileSystemId, BackupPolicy policy) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            getFileSystem(region, fileSystemId);
            backupPolicyStore.put(regionKey(region, fileSystemId), policy);
        }
    }

    public BackupPolicy getBackupPolicy(String region, String fileSystemId) {
        getFileSystem(region, fileSystemId);
        BackupPolicy policy = backupPolicyStore.get(regionKey(region, fileSystemId)).orElse(null);
        if (policy == null) {
            policy = new BackupPolicy();
            policy.setStatus("DISABLED");
        }
        return policy;
    }

    public void putLifecycleConfiguration(String region, String fileSystemId, List<LifecyclePolicy> policies) {
        synchronized (lockFor(regionKey(region, fileSystemId))) {
            getFileSystem(region, fileSystemId);
            lifecycleConfigurationStore.put(regionKey(region, fileSystemId), new ArrayList<>(policies));
        }
    }

    public List<LifecyclePolicy> getLifecycleConfiguration(String region, String fileSystemId) {
        getFileSystem(region, fileSystemId);
        List<LifecyclePolicy> policies = lifecycleConfigurationStore.get(regionKey(region, fileSystemId)).orElse(null);
        return policies == null ? new ArrayList<>() : policies;
    }

    // --- Mount Sessions ---

    /**
     * An endpoint to mount the file system through from outside its VPC: in the preferred zone when the Region has it
     * and the file system isn't kept in another one, or else in the file system's zone or the Region's first.
     */
    public MountSession createMountSession(String region, String fileSystemIdOrArn, CreateMountSessionRequest request) {
        String fileSystemId = localFileSystemId(region, fileSystemIdOrArn);
        String preferred = request == null ? null : request.preferredAvailabilityZoneId();
        String origin = request == null ? null : request.networkOrigin();
        if (origin != null && !"AWS_NETWORK".equals(origin)) {
            throw EfsException.badRequest("EXTERNAL_NETWORK".equals(origin)
                    ? "Mount sessions from an external network are not supported."
                    : notInEnum("networkOrigin", origin, "AWS_NETWORK", "EXTERNAL_NETWORK"));
        }
        if (preferred != null && AvailabilityZoneIds.indexOf(region, preferred) < 1) {
            throw EfsException.badRequest("PreferredAvailabilityZoneId must be an Availability Zone of " + region + ".");
        }
        FileSystem fs = getFileSystem(region, fileSystemId);
        if (!LifeCycleState.available.name().equals(fs.getLifeCycleState())) {
            throw EfsException.incorrectLifeCycleState(fileSystemId, fs.getLifeCycleState());
        }
        if (PerformanceMode.maxIO.name().equals(fs.getPerformanceMode())) {
            throw EfsException.badRequest("File system " + fileSystemId
                    + " uses the Max I/O performance mode, which mount sessions do not support.");
        }
        MountSessionEndpoint endpoint = new MountSessionEndpoint(sessionZoneId(region, fs, preferred),
                SESSION_IPV4_ADDRESS, DEFAULT_IPV6_ADDRESS, SESSION_PORT, UUID.randomUUID().toString(),
                Instant.now().getEpochSecond());
        return new MountSession(fileSystemId, preferred, List.of(endpoint));
    }

    private static String sessionZoneId(String region, FileSystem fs, String preferred) {
        if (fs.getAvailabilityZoneName() != null) {
            return AvailabilityZoneIds.forZoneName(region, fs.getAvailabilityZoneName());
        }
        List<String> zoneIds = Ec2Service.modelledAvailabilityZones(region).stream()
                .map(zone -> AvailabilityZoneIds.forZoneName(region, zone))
                .toList();
        return zoneIds.contains(preferred) ? preferred : zoneIds.getFirst();
    }

    // --- Account Preferences ---

    public AccountPreferences describeAccountPreferences(Integer maxResults, String nextToken) {
        ResourceIdPreference preference = new ResourceIdPreference(LONG_ID, List.of("FILE_SYSTEM", "MOUNT_TARGET"));
        String scope = "efs:account-preferences:" + regionResolver.getAccountId();
        page(List.of(preference), ResourceIdPreference::resourceIdType, maxResults, nextToken, scope);
        return new AccountPreferences(preference);
    }

    /** Takes only long IDs, which every account already has: EFS has refused short ones since October 2021. */
    public AccountPreferences putAccountPreferences(PutAccountPreferencesRequest request) {
        String type = request == null ? null : request.resourceIdType();
        if (!LONG_ID.equals(type)) {
            throw EfsException.badRequest("SHORT_ID".equals(type)
                    ? "The short 8 character resource ID format is no longer available."
                    : notInEnum("resourceIdType", type, LONG_ID, "SHORT_ID"));
        }
        return describeAccountPreferences(null, null);
    }

    private static String notInEnum(String path, String value, String... allowed) {
        return SmithyValidationErrors.message(List.of(value == null ? SmithyValidationErrors.notNull(path)
                : SmithyValidationErrors.notInEnum(value, path, List.of(allowed))));
    }

    private <T> PaginatedResult<T> page(List<T> items, Function<T, String> cursorOf,
                                        Integer maxResults, String nextToken, String scope) {
        if (maxResults != null && maxResults < 1) {
            throw EfsException.badRequest("MaxResults must be at least 1.");
        }
        if (nextToken != null && (nextToken.isEmpty() || nextToken.length() > 128)) {
            throw EfsException.badRequest("NextToken must be between 1 and 128 characters.");
        }
        int limit = maxResults == null ? 100 : maxResults;
        return Pagination.slice(items, cursorOf, limit, nextToken, pageMarkers, scope,
                token -> EfsException.badRequest("Invalid NextToken."));
    }

    private String regionKey(String region, String id) {
        return region + "::" + id;
    }
}
