package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Each resource a tagging API write names is checked for the tagging permission of the service that owns it, and for
 * nothing where the table gives its type no action.
 */
class ResourceGroupsTaggingAuthorizerTest {

    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261220/us-east-1/tagging/"
            + "aws4_request, SignedHeaders=host, Signature=0";
    private static final String CLUSTER = "arn:aws:ecs:us-east-1:000000000000:cluster/c1";
    private static final IamEnforcementFilter.CallerRefusal REFUSED = new IamEnforcementFilter.CallerRefusal(
            "arn:aws:iam::000000000000:user/u", "because no identity-based policy allows the action",
            "User: arn:aws:iam::000000000000:user/u is not authorized to perform: ecs:TagResource on resource: "
                    + CLUSTER);

    private IamEnforcementFilter filter;
    private ResourceGroupsTaggingAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        filter = mock(IamEnforcementFilter.class);
        when(filter.checksCaller(AUTHORIZATION)).thenReturn(true);
        when(filter.entryRefusal(eq(AUTHORIZATION), anyString(), anyString(), any())).thenReturn(Optional.empty());
        authorizer = new ResourceGroupsTaggingAuthorizer(filter);
    }

    /** The check of a TagResources request, which the filter has matched to its operation. */
    private ResourceGroupsTaggingService.ArnAuthorizer tagging(Map<String, String> tags) {
        when(filter.servedOperation()).thenReturn(Optional.of("tag:TagResources"));
        return authorizer.forTagging(AUTHORIZATION, tags);
    }

    /** The check of an UntagResources request, which the filter has matched to its operation. */
    private ResourceGroupsTaggingService.ArnAuthorizer untagging(List<String> keys) {
        when(filter.servedOperation()).thenReturn(Optional.of("tag:UntagResources"));
        return authorizer.forUntagging(AUTHORIZATION, keys);
    }

    @Test
    void aClusterIsCheckedForEcsTagResourceWithTheTagsItWrites() {
        assertEquals(Optional.empty(), tagging(Map.of("team", "a")).refusal(CLUSTER));
        verify(filter).entryRefusal(AUTHORIZATION, "ecs:TagResource", CLUSTER,
                Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")));
    }

    @Test
    void aRefusedActionIsTheArnsAccessDeniedWithIamsSentence() {
        when(filter.entryRefusal(AUTHORIZATION, "ecs:UntagResource", CLUSTER, Map.of("aws:TagKeys", List.of("team"))))
                .thenReturn(Optional.of(REFUSED));

        AwsException refused = untagging(List.of("team")).refusal(CLUSTER).orElseThrow();

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals(REFUSED.message(), refused.getMessage());
    }

    /**
     * A resource the table gives no action for needs only the operation's own action, which the filter has checked: a
     * queue and a Glue connection, whose tagging actions no vendored source says tag or untag it, a bucket, a log
     * group and an API Gateway REST API, whose service's pages do not give the side of each of their actions in a form
     * the sources read, one of a namespace the table does not have, and an S3 object.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:sqs:us-east-1:000000000000:q1",
            "arn:aws:glue:us-east-1:000000000000:connection/c1", "arn:aws:s3:::my-bucket",
            "arn:aws:logs:us-east-1:000000000000:log-group:g1", "arn:aws:apigateway:us-east-1::/apis/a1",
            "arn:aws:nosuchservice:us-east-1:000000000000:thing/t1", "arn:aws:s3:::my-bucket/key.txt"})
    void aResourceTheTableHasNoActionForIsNotRefused(String arn) {
        when(filter.entryRefusal(eq(AUTHORIZATION), anyString(), anyString(), any())).thenReturn(Optional.of(REFUSED));

        assertEquals(Optional.empty(), tagging(Map.of("k", "v")).refusal(arn));
        assertEquals(Optional.empty(), untagging(List.of("k")).refusal(arn));
        verify(filter, never()).entryRefusal(anyString(), anyString(), anyString(), any());
    }

    /** A caller IAM does not evaluate, as with enforcement off, is not checked for any resource. */
    @Test
    void aCallerIamDoesNotEvaluateIsNotChecked() {
        when(filter.checksCaller(AUTHORIZATION)).thenReturn(false);

        ResourceGroupsTaggingService.ArnAuthorizer unchecked = tagging(Map.of("k", "v"));

        assertTrue(unchecked.refusal("arn:aws:nosuchservice:us-east-1:000000000000:thing/t1").isEmpty());
        assertTrue(unchecked.refusal(CLUSTER).isEmpty());
        verify(filter, never()).entryRefusal(anyString(), anyString(), anyString(), any());
    }

    /** A write the filter matched to no operation has no sides to check: it fails, rather than checking nothing. */
    @Test
    void aWriteTheFilterMatchedToNoOperationIsAFailureNotAnUncheckedWrite() {
        when(filter.servedOperation()).thenReturn(Optional.empty());

        assertThrows(IllegalStateException.class, () -> authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")));
        assertThrows(IllegalStateException.class, () -> authorizer.forUntagging(AUTHORIZATION, List.of("k")));
    }

    /** The sides come from the operation the filter matched the request to, not from the method that was called. */
    @Test
    void theSidesAreTheMatchedOperationsOwn() {
        when(filter.servedOperation()).thenReturn(Optional.of("tag:UntagResources"));

        authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(CLUSTER);

        verify(filter).entryRefusal(eq(AUTHORIZATION), eq("ecs:UntagResource"), eq(CLUSTER), any());
        verify(filter, never()).entryRefusal(eq(AUTHORIZATION), eq("ecs:TagResource"), anyString(), any());
    }
}
