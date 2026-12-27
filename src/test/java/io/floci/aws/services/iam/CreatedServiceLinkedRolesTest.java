package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.model.IamRole;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CreatedServiceLinkedRolesTest {

    private static final String UPDATE = "dynamodb:UpdateContributorInsights";
    private static final String ENABLE_STREAMING = "dynamodb:EnableKinesisStreamingDestination";
    private static final String ROLE_ARN = "arn:aws:iam::111122223333:role/aws-service-role/"
            + "contributorinsights.dynamodb.amazonaws.com/AWSServiceRoleForDynamoDBCloudWatchContributorInsights";

    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter iamEnforcement = mock(IamEnforcementFilter.class);
    private final CreatedServiceLinkedRoles roles = new CreatedServiceLinkedRoles(iamService, iamEnforcement);
    private final IamAuthorizedActions.CreatedRole insights = IamAuthorizedActions.createdRoles(UPDATE).getFirst();

    @Test
    void aRoleTheAccountHasAlreadyAsksNothingOfTheCallerAndIsNotMadeAgain() {
        when(iamService.serviceLinkedRole(insights.principal())).thenReturn(Optional.of(new IamRole()));

        assertEquals(Optional.empty(), roles.refusal(UPDATE, insights("ENABLE")));
        roles.create(UPDATE, insights("ENABLE"));

        verify(iamEnforcement, never()).createdRoleRefusal(any(), anyString());
        verify(iamService, never()).ensureServiceLinkedRole(anyString(), any(), any());
    }

    @Test
    void aRoleTheAccountLacksIsDecidedAsTheCallerAndMadeWhenAsked() {
        lacking(insights);
        when(iamEnforcement.createdRoleRefusal(insights, ROLE_ARN)).thenReturn(Optional.empty());
        IamRole made = new IamRole();
        made.setArn(ROLE_ARN);
        when(iamService.ensureServiceLinkedRole(insights.principal(), null, null)).thenReturn(made);

        assertEquals(Optional.empty(), roles.refusal(UPDATE, insights("ENABLE")));
        verify(iamService, never()).ensureServiceLinkedRole(anyString(), any(), any());

        roles.create(UPDATE, insights("ENABLE"));
        verify(iamService).ensureServiceLinkedRole(insights.principal(), null, null);
    }

    @Test
    void aRoleTheCallerMayNotHaveMadeGivesTheRefusal() {
        lacking(insights);
        when(iamEnforcement.createdRoleRefusal(insights, ROLE_ARN)).thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), roles.refusal(UPDATE, insights("ENABLE")));
        verify(iamService, never()).ensureServiceLinkedRole(anyString(), any(), any());
    }

    /** "When you enable Contributor Insights": a disable, or an update naming no action, creates no role. */
    @Test
    void aRequestNotHoldingWhatCreatesTheRoleAsksNothingAndMakesNothing() {
        lacking(insights);

        assertEquals(Optional.empty(), roles.refusal(UPDATE, insights("DISABLE")));
        assertEquals(Optional.empty(), roles.refusal(UPDATE, json("{\"TableName\":\"orders\"}")));
        assertEquals(Optional.empty(), roles.refusal(UPDATE, null));
        roles.create(UPDATE, insights("DISABLE"));

        verify(iamEnforcement, never()).createdRoleRefusal(any(), anyString());
        verify(iamService, never()).ensureServiceLinkedRole(anyString(), any(), any());
    }

    /** An operation named for what creates its role creates it whatever its request holds. */
    @Test
    void anOperationNamedForWhatCreatesItsRoleAsksForItWhateverItsRequestHolds() {
        IamAuthorizedActions.CreatedRole streaming = IamAuthorizedActions.createdRoles(ENABLE_STREAMING).getFirst();
        lacking(streaming);
        when(iamEnforcement.createdRoleRefusal(streaming, ROLE_ARN)).thenReturn(Optional.of("refused"));

        assertEquals(Optional.of("refused"), roles.refusal(ENABLE_STREAMING, json("{\"TableName\":\"orders\"}")));
    }

    @Test
    void anOperationCreatingNoRoleAsksNothing() {
        assertEquals(List.of(), IamAuthorizedActions.createdRoles("dynamodb:DescribeContributorInsights"));

        assertEquals(Optional.empty(), roles.refusal("dynamodb:DescribeContributorInsights", insights("ENABLE")));

        verify(iamService, never()).serviceLinkedRole(anyString());
        verify(iamEnforcement, never()).createdRoleRefusal(any(), anyString());
    }

    private void lacking(IamAuthorizedActions.CreatedRole created) {
        when(iamService.serviceLinkedRole(created.principal())).thenReturn(Optional.empty());
        when(iamService.serviceLinkedRoleArn(created.principal())).thenReturn(ROLE_ARN);
    }

    private static JsonNode insights(String action) {
        return json("{\"TableName\":\"orders\",\"ContributorInsightsAction\":\"" + action + "\"}");
    }

    private static JsonNode json(String body) {
        return JacksonConfig.jsonMapper().readTree(body);
    }
}
