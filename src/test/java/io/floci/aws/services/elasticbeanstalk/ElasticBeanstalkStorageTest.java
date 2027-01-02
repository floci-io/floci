package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.s3.S3Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A source bundle goes when the service role may delete it, whichever account its bucket is in. */
class ElasticBeanstalkStorageTest {

    private static final String ROLE = "arn:aws:iam::111111111111:role/beanstalk";
    private static final String OBJECT = "arn:aws:s3:::sources/v1.zip";

    private final S3Service s3 = mock(S3Service.class);
    private final RoleResourceAccessAuthorizer access = mock(RoleResourceAccessAuthorizer.class);
    private ElasticBeanstalkStorage storage;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(s3.bucketExists("sources")).thenReturn(true);
        when(s3.getBucketOwnerAccountId("sources")).thenReturn("222222222222");
        when(s3.bucketPartition("sources")).thenReturn("aws");
        when(s3.findBucketRegion("sources")).thenReturn(Optional.of("us-east-1"));
        storage = new ElasticBeanstalkStorage(s3, access, config, new RegionResolver("us-east-1", "111111111111"));
    }

    @Test
    void aBundleInAnotherAccountsBucketIsDeletedWhenTheRoleMay() {
        when(access.resourceRefusal(eq(ROLE), anyString(), eq(OBJECT), eq("us-east-1"))).thenReturn(Optional.empty());
        storage.deleteSourceBundle(ROLE, "sources", "v1.zip");
        verify(s3).deleteObject("sources", "v1.zip");
    }

    @Test
    void aBundleTheRoleMayNotDeleteStays() {
        when(access.resourceRefusal(eq(ROLE), anyString(), eq(OBJECT), eq("us-east-1")))
                .thenReturn(Optional.of("not authorized"));
        storage.deleteSourceBundle(ROLE, "sources", "v1.zip");
        verify(s3, never()).deleteObject(any(), any());
    }

    @Test
    void aBundleInNoBucketIsLeftAlone() {
        storage.deleteSourceBundle(ROLE, "absent", "v1.zip");
        verify(s3, never()).deleteObject(any(), any());
    }
}
