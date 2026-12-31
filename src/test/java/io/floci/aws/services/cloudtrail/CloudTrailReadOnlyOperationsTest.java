package io.floci.aws.services.cloudtrail;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which CloudTrail operations are read-only, as the vendored table generated from the service reference gives them. */
class CloudTrailReadOnlyOperationsTest {

    @Test
    void anOperationIsReadOnlyWhenItChangesNothing() {
        assertTrue(CloudTrailReadOnlyOperations.isReadOnly("DescribeTrails"));
        assertTrue(CloudTrailReadOnlyOperations.isReadOnly("LookupEvents"));
        assertTrue(CloudTrailReadOnlyOperations.isReadOnly("SearchSampleQueries"));
        assertFalse(CloudTrailReadOnlyOperations.isReadOnly("StopLogging"));
        assertFalse(CloudTrailReadOnlyOperations.isReadOnly("AddTags"));
        assertFalse(CloudTrailReadOnlyOperations.isReadOnly("StartQuery"));
    }

    @Test
    void anOperationTheFileDoesNotListIsNotReadOnly() {
        assertFalse(CloudTrailReadOnlyOperations.isReadOnly("GetSomethingNew"));
        assertFalse(CloudTrailReadOnlyOperations.isReadOnly(null));
    }

    @Test
    void aFileWithoutOperationsOrFlagsIsRefused() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        assertThrows(IllegalStateException.class,
                () -> CloudTrailReadOnlyOperations.parse(mapper.createObjectNode()));
        assertThrows(IllegalStateException.class, () -> CloudTrailReadOnlyOperations.parse(
                mapper.readTree("{\"readOnly\":{\"GetTrail\":\"true\"}}")));
    }
}
