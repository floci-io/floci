package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.services.efs.model.CreateReplicationConfigurationRequest;
import io.floci.aws.services.efs.model.DescribeReplicationConfigurationsRequest;
import io.floci.aws.services.efs.model.DescribeReplicationConfigurationsResponse;
import io.floci.aws.services.efs.model.DestinationToCreate;
import io.floci.aws.services.efs.model.FileSystem;
import io.floci.aws.services.efs.model.ReplicationConfigurationDescription;
import io.floci.aws.services.efs.model.ReplicationOverwriteProtection;
import io.floci.aws.services.efs.model.UpdateFileSystemProtectionRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A replication configuration: one source, one destination, and the destination's overwrite protection through it. */
class EfsReplicationServiceTest {

    private static final String REGION = "us-west-2";
    private static final String ACCOUNT = "000000000000";

    private EfsService service;

    @BeforeEach
    void setUp() {
        service = new EfsService(new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT),
                EfsTestSubnets.ec2WithEverySubnet(REGION));
    }

    private String fileSystem(String region) {
        return service.createFileSystem(new CreateFileSystemRequest(), region).getFileSystemId();
    }

    private void protect(String region, String fileSystemId, ReplicationOverwriteProtection value) {
        UpdateFileSystemProtectionRequest request = new UpdateFileSystemProtectionRequest();
        request.setReplicationOverwriteProtection(value);
        service.updateFileSystemProtection(region, fileSystemId, request);
    }

    private ReplicationOverwriteProtection protectionOf(String region, String fileSystemId) {
        return service.getFileSystem(region, fileSystemId).getFileSystemProtection().getReplicationOverwriteProtection();
    }

    private static CreateReplicationConfigurationRequest toExisting(String region, String fileSystemId) {
        DestinationToCreate destination = new DestinationToCreate();
        destination.setRegion(region);
        destination.setFileSystemId(fileSystemId);
        CreateReplicationConfigurationRequest request = new CreateReplicationConfigurationRequest();
        request.setDestinations(List.of(destination));
        return request;
    }

    private static DescribeReplicationConfigurationsRequest describing(String fileSystemId) {
        DescribeReplicationConfigurationsRequest request = new DescribeReplicationConfigurationsRequest();
        request.setFileSystemId(fileSystemId);
        return request;
    }

    @Test
    void replicatingToAnExistingFileSystemMakesItTheReplicatingDestination() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);

        ReplicationConfigurationDescription created = service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));

        assertEquals(source, created.getSourceFileSystemId());
        assertEquals(REGION, created.getSourceFileSystemRegion());
        assertEquals(service.getFileSystem(REGION, source).getFileSystemArn(), created.getSourceFileSystemArn());
        assertEquals(ACCOUNT, created.getSourceFileSystemOwnerId());
        assertEquals(1, created.getDestinations().size());
        assertEquals(target, created.getDestinations().getFirst().getFileSystemId());
        assertEquals(REGION, created.getDestinations().getFirst().getRegion());
        assertEquals("ENABLED", created.getDestinations().getFirst().getStatus());
        assertNotNull(created.getDestinations().getFirst().getLastReplicatedTimestamp());
        assertEquals(ReplicationOverwriteProtection.REPLICATING, protectionOf(REGION, target));
        assertEquals(ReplicationOverwriteProtection.ENABLED, protectionOf(REGION, source));
    }

    @Test
    void theConfigurationIsFoundThroughTheSourceAndThroughTheDestination() {
        String source = fileSystem(REGION);
        String target = fileSystem("us-east-1");
        protect("us-east-1", target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting("us-east-1", target));

        assertEquals(source, service.describeReplicationConfigurations(REGION, describing(source))
                .getReplications().getFirst().getSourceFileSystemId());
        assertEquals(source, service.describeReplicationConfigurations("us-east-1", describing(target))
                .getReplications().getFirst().getSourceFileSystemId());
        assertEquals(1, service.describeReplicationConfigurations(REGION, new DescribeReplicationConfigurationsRequest())
                .getReplications().size());
        assertEquals(1, service.describeReplicationConfigurations("us-east-1", new DescribeReplicationConfigurationsRequest())
                .getReplications().size());
        assertTrue(service.describeReplicationConfigurations("eu-west-1", new DescribeReplicationConfigurationsRequest())
                .getReplications().isEmpty());
    }

    @Test
    void aFileSystemWithoutAConfigurationIsReportedAsSuchAndAMissingOneAsMissing() {
        String lone = fileSystem(REGION);

        assertEquals("ReplicationNotFound", assertThrows(AwsException.class,
                () -> service.describeReplicationConfigurations(REGION, describing(lone))).getErrorCode());
        assertEquals("FileSystemNotFound", assertThrows(AwsException.class,
                () -> service.describeReplicationConfigurations(REGION, describing("fs-0123456789abcdef0"))).getErrorCode());
        assertEquals("ReplicationNotFound", assertThrows(AwsException.class,
                () -> service.deleteReplicationConfiguration(REGION, lone)).getErrorCode());
    }

    @Test
    void aDestinationWithItsProtectionOnIsRefused() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);

        AwsException refused = assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, source, toExisting(REGION, target)));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(ReplicationOverwriteProtection.ENABLED, protectionOf(REGION, target));
        assertTrue(service.describeReplicationConfigurations(REGION, new DescribeReplicationConfigurationsRequest())
                .getReplications().isEmpty());
    }

    @Test
    void aFileSystemIsPartOfOneConfigurationOnly() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        String other = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        protect(REGION, other, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));

        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, source, toExisting(REGION, other))).getErrorCode());
        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, other, toExisting(REGION, target))).getErrorCode());
    }

    @Test
    void anEncryptedSourceNeedsAnEncryptedDestination() {
        CreateFileSystemRequest encrypted = new CreateFileSystemRequest();
        encrypted.setEncrypted(true);
        String source = service.createFileSystem(encrypted, REGION).getFileSystemId();
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);

        assertEquals("ConflictException", assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, source, toExisting(REGION, target))).getErrorCode());
    }

    @Test
    void aMissingSourceOrDestinationIsRefusedAndAFileSystemIsNotItsOwnDestination() {
        String source = fileSystem(REGION);

        assertEquals("FileSystemNotFound", assertThrows(AwsException.class, () -> service.createReplicationConfiguration(
                REGION, "fs-0123456789abcdef0", toExisting(REGION, source))).getErrorCode());
        assertEquals("FileSystemNotFound", assertThrows(AwsException.class, () -> service.createReplicationConfiguration(
                REGION, source, toExisting(REGION, "fs-0123456789abcdef0"))).getErrorCode());
        protect(REGION, source, ReplicationOverwriteProtection.DISABLED);
        assertEquals("BadRequest", assertThrows(AwsException.class, () -> service.createReplicationConfiguration(
                REGION, source, toExisting(REGION, source))).getErrorCode());
        assertEquals("BadRequest", assertThrows(AwsException.class, () -> service.createReplicationConfiguration(
                REGION, source, new CreateReplicationConfigurationRequest())).getErrorCode());
    }

    @Test
    void withoutADestinationFileSystemANewOneIsCreatedInTheRegionAndReplicating() {
        String source = fileSystem(REGION);
        DestinationToCreate destination = new DestinationToCreate();
        destination.setRegion("eu-west-1");
        CreateReplicationConfigurationRequest request = new CreateReplicationConfigurationRequest();
        request.setDestinations(List.of(destination));

        ReplicationConfigurationDescription created = service.createReplicationConfiguration(REGION, source, request);

        String newId = created.getDestinations().getFirst().getFileSystemId();
        assertNotEquals(source, newId);
        assertEquals("eu-west-1", created.getDestinations().getFirst().getRegion());
        FileSystem made = service.getFileSystem("eu-west-1", newId);
        assertEquals("available", made.getLifeCycleState());
        assertEquals(ReplicationOverwriteProtection.REPLICATING, protectionOf("eu-west-1", newId));
    }

    @Test
    void anArnNamesTheDestinationAsAnIdDoes() {
        String source = fileSystem(REGION);
        String target = fileSystem("us-east-1");
        protect("us-east-1", target, ReplicationOverwriteProtection.DISABLED);
        String arn = service.getFileSystem("us-east-1", target).getFileSystemArn();

        ReplicationConfigurationDescription created = service.createReplicationConfiguration(REGION, source, toExisting(null, arn));

        assertEquals(target, created.getDestinations().getFirst().getFileSystemId());
        assertEquals("us-east-1", created.getDestinations().getFirst().getRegion());
    }

    @Test
    void deletingTheConfigurationReEnablesTheDestinationsProtectionAndEndsTheLookup() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));

        service.deleteReplicationConfiguration(REGION, source);

        assertEquals(ReplicationOverwriteProtection.ENABLED, protectionOf(REGION, target));
        assertEquals("ReplicationNotFound", assertThrows(AwsException.class,
                () -> service.describeReplicationConfigurations(REGION, describing(target))).getErrorCode());
        // both are free to be part of a configuration again
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));
    }

    @Test
    void deletingAFileSystemEndsTheConfigurationItIsPartOf() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));

        service.deleteFileSystem(REGION, source);

        assertEquals(ReplicationOverwriteProtection.ENABLED, protectionOf(REGION, target));
        assertEquals("ReplicationNotFound", assertThrows(AwsException.class,
                () -> service.describeReplicationConfigurations(REGION, describing(target))).getErrorCode());
    }

    @Test
    void theListIsPagedByMaxResults() {
        for (int i = 0; i < 3; i++) {
            String source = fileSystem(REGION);
            String target = fileSystem(REGION);
            protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
            service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));
        }
        DescribeReplicationConfigurationsRequest request = new DescribeReplicationConfigurationsRequest();
        request.setMaxResults(2);

        DescribeReplicationConfigurationsResponse first = service.describeReplicationConfigurations(REGION, request);
        request.setNextToken(first.getNextToken());
        DescribeReplicationConfigurationsResponse second = service.describeReplicationConfigurations(REGION, request);

        assertEquals(2, first.getReplications().size());
        assertNotNull(first.getNextToken());
        assertEquals(1, second.getReplications().size());
        assertNull(second.getNextToken());
    }

    @Test
    void aPageTokenStillWorksWhenTheLastSourceOfItsPageWasDeleted() {
        for (int i = 0; i < 3; i++) {
            String source = fileSystem(REGION);
            String target = fileSystem(REGION);
            protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
            service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));
        }
        DescribeReplicationConfigurationsRequest request = new DescribeReplicationConfigurationsRequest();
        request.setMaxResults(2);
        DescribeReplicationConfigurationsResponse first = service.describeReplicationConfigurations(REGION, request);
        service.deleteReplicationConfiguration(REGION, first.getReplications().get(1).getSourceFileSystemId());

        request.setNextToken(first.getNextToken());
        DescribeReplicationConfigurationsResponse second = service.describeReplicationConfigurations(REGION, request);

        assertEquals(1, second.getReplications().size());
        assertNull(second.getNextToken());
    }

    @Test
    void aMaxResultsBelowOneIsRefused() {
        DescribeReplicationConfigurationsRequest request = new DescribeReplicationConfigurationsRequest();
        request.setMaxResults(0);

        assertThrows(AwsException.class, () -> service.describeReplicationConfigurations(REGION, request));
    }

    @Test
    void aNullDestinationIsABadRequestNotAServerError() {
        String source = fileSystem(REGION);
        CreateReplicationConfigurationRequest request = new CreateReplicationConfigurationRequest();
        request.setDestinations(Collections.singletonList(null));

        assertEquals("BadRequest", assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, source, request)).getErrorCode());
    }

    @Test
    void theProtectionOfAReplicatingDestinationCannotBeChanged() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));

        AwsException refused = assertThrows(AwsException.class,
                () -> protect(REGION, target, ReplicationOverwriteProtection.ENABLED));
        assertEquals("ReplicationAlreadyExists", refused.getErrorCode());
        assertEquals(409, refused.getHttpStatus());
        assertEquals(ReplicationOverwriteProtection.REPLICATING, protectionOf(REGION, target));
    }

    private static String arn(String account, String region, String fileSystemId) {
        return "arn:aws:elasticfilesystem:" + region + ":" + account + ":file-system/" + fileSystemId;
    }

    @Test
    void aFileSystemArnOfThisAccountAndRegionNamesTheFileSystemInCreateDescribeAndDelete() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        String sourceArn = arn(ACCOUNT, REGION, source);

        service.createReplicationConfiguration(REGION, sourceArn, toExisting(REGION, target));

        assertEquals(source, service.describeReplicationConfigurations(REGION, describing(sourceArn))
                .getReplications().getFirst().getSourceFileSystemId());
        service.deleteReplicationConfiguration(REGION, sourceArn);
        assertTrue(service.describeReplicationConfigurations(REGION, new DescribeReplicationConfigurationsRequest())
                .getReplications().isEmpty());
    }

    @Test
    void aFileSystemArnOfAnotherAccountOrRegionIsNotFoundWhateverItsId() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));
        String foreignAccount = arn("999999999999", REGION, source);
        String foreignRegion = arn(ACCOUNT, "eu-west-1", source);

        for (String foreign : List.of(foreignAccount, foreignRegion)) {
            assertEquals("FileSystemNotFound", assertThrows(AwsException.class,
                    () -> service.describeReplicationConfigurations(REGION, describing(foreign))).getErrorCode());
            assertEquals("FileSystemNotFound", assertThrows(AwsException.class,
                    () -> service.deleteReplicationConfiguration(REGION, foreign)).getErrorCode());
            assertEquals("FileSystemNotFound", assertThrows(AwsException.class,
                    () -> service.createReplicationConfiguration(REGION, foreign, toExisting(REGION, target)))
                    .getErrorCode());
        }
        assertEquals(1, service.describeReplicationConfigurations(REGION, new DescribeReplicationConfigurationsRequest())
                .getReplications().size());
    }

    @Test
    void aDestinationArnOfAnotherAccountIsNotFound() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        String foreign = "arn:aws:elasticfilesystem:" + REGION + ":999999999999:file-system/" + target;

        assertEquals("FileSystemNotFound", assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, source, toExisting(REGION, foreign))).getErrorCode());
    }

    @Test
    void aNewDestinationIsEncryptedWithTheDefaultKeyOfItsRegionUnlessTheRequestNamesOne() {
        String source = fileSystem(REGION);
        DestinationToCreate wanted = new DestinationToCreate();
        wanted.setRegion("eu-west-1");
        CreateReplicationConfigurationRequest request = new CreateReplicationConfigurationRequest();
        request.setDestinations(List.of(wanted));

        ReplicationConfigurationDescription created = service.createReplicationConfiguration(REGION, source, request);

        FileSystem destination = service.getFileSystem("eu-west-1", created.getDestinations().getFirst().getFileSystemId());
        assertTrue(Boolean.TRUE.equals(destination.getEncrypted()));
    }

    @Test
    void anAvailabilityZoneOfAnotherRegionIsRefusedForANewDestination() {
        String source = fileSystem(REGION);
        DestinationToCreate wanted = new DestinationToCreate();
        wanted.setRegion("eu-west-1");
        wanted.setAvailabilityZoneName("us-east-1a");
        CreateReplicationConfigurationRequest request = new CreateReplicationConfigurationRequest();
        request.setDestinations(List.of(wanted));

        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> service.createReplicationConfiguration(REGION, source, request)).getErrorCode());
    }

    @Test
    void aReplicationIsDescribedByTheArnOfItsSource() {
        String source = fileSystem(REGION);
        String target = fileSystem(REGION);
        protect(REGION, target, ReplicationOverwriteProtection.DISABLED);
        service.createReplicationConfiguration(REGION, source, toExisting(REGION, target));

        DescribeReplicationConfigurationsResponse described = service.describeReplicationConfigurations(REGION,
                describing(service.getFileSystem(REGION, source).getFileSystemArn()));

        assertEquals(1, described.getReplications().size());
    }
}
