package io.floci.aws.services.transcribe;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceFiles;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class VocabularyServiceFixture {

    private VocabularyServiceFixture() {
    }

    static VocabularyService service(StorageFactory storage, RegionResolver regions) {
        return service(storage, regions, mock(S3Service.class));
    }

    static VocabularyService service(StorageFactory storage, RegionResolver regions, S3Service s3) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.empty());
        return new VocabularyService(storage, regions, s3, mock(ServiceFiles.class),
                Clock.fixed(Instant.parse("2026-12-15T10:00:00.250Z"), ZoneOffset.UTC), config);
    }
}
