package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.redshift.proxy.RedshiftRoleCaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RedshiftExternalCallAuthorizerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "eu-west-1";
    private static final String ROLE = "arn:aws:iam::111111111111:role/udf";
    private static final String FUNCTION_ARN = "arn:aws:lambda:eu-west-1:111111111111:function:sum";
    private static final String ACTION = "lambda:InvokeFunction";
    private static final String REDSHIFT_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"redshift.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";
    private static final String EC2_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    private IamService iamService;
    private RoleResourceAccessAuthorizer roleAccess;
    private EmulatorConfig config;
    private RedshiftExternalCallAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        iamService = mock(IamService.class);
        holdRole(REDSHIFT_TRUST);
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.resourceRefusal(anyString(), anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        authorizer = new RedshiftExternalCallAuthorizer(iamService, roleAccess, config);
    }

    private void holdRole(String trust) {
        IamRole role = mock(IamRole.class);
        when(role.getArn()).thenReturn(ROLE);
        when(role.getAssumeRolePolicyDocument()).thenReturn(trust);
        when(iamService.findRole(ACCOUNT, "udf")).thenReturn(Optional.of(role));
    }

    private void invoke(String iamRole, List<String> associated) {
        authorizer.requireAuthorized(iamRole, new RedshiftRoleCaller(ACCOUNT, associated), ACTION, FUNCTION_ARN, REGION,
                header -> null);
    }

    private SpectrumSqlException refusal(String iamRole, List<String> associated) {
        SpectrumSqlException refused = assertThrows(SpectrumSqlException.class, () -> invoke(iamRole, associated));
        assertThat(refused.getMessage(), refused.sqlState(), equalTo("42501"));
        return refused;
    }

    @Test
    void theLastRoleIsAskedForTheActionOnTheResourceCalled() {
        invoke(ROLE, List.of(ROLE));

        verify(roleAccess).resourceRefusal(ROLE, ACTION, FUNCTION_ARN, REGION, Map.of());
    }

    @Test
    void aKeyTheGeneratedTableReadsFromAHeaderOfTheCallIsGivenWithTheResource() {
        String endpoint = "arn:aws:sagemaker:eu-west-1:111111111111:endpoint/churn";

        authorizer.requireAuthorized(ROLE, new RedshiftRoleCaller(ACCOUNT, List.of(ROLE)), "sagemaker:InvokeEndpoint",
                endpoint, REGION, Map.of("X-Amzn-SageMaker-Target-Model", "model-a.tar.gz")::get);

        verify(roleAccess).resourceRefusal(ROLE, "sagemaker:InvokeEndpoint", endpoint, REGION,
                Map.of("sagemaker:TargetModel", List.of("model-a.tar.gz")));
    }

    @Test
    void aCallTheRoleMayNotMakeIsRefusedWithWhatRefusedIt() {
        when(roleAccess.resourceRefusal(ROLE, ACTION, FUNCTION_ARN, REGION, Map.of()))
                .thenReturn(Optional.of("not authorized to perform lambda:InvokeFunction"));

        assertThat(refusal(ROLE, List.of(ROLE)).getMessage(),
                containsString("not authorized to perform lambda:InvokeFunction"));
    }

    @Test
    void aRoleTheClusterDoesNotHaveIsRefusedBeforeTheCallIsDecided() {
        assertThat(refusal(ROLE, List.of()).getMessage(), containsString("not associated"));
        verifyNoInteractions(roleAccess);
    }

    @Test
    void aFirstRoleOfAnotherAccountIsRefusedAsCopyRefusesIt() {
        String other = "arn:aws:iam::222222222222:role/udf";

        assertThat(refusal(other, List.of(other)).getMessage(), containsString("cross-account"));
        verifyNoInteractions(roleAccess);
    }

    @Test
    void aRoleNotTrustingRedshiftIsRefused() {
        holdRole(EC2_TRUST);

        assertThat(refusal(ROLE, List.of(ROLE)).getMessage(), containsString("trust policy does not allow"));
        verifyNoInteractions(roleAccess);
    }

    @Test
    void aMalformedChainIsRefused() {
        for (String chain : List.of(ROLE + ", " + ROLE, ROLE + ",", ROLE + ",arn:aws:iam::111111111111:user/u")) {
            refusal(chain, List.of(ROLE));
        }
        verifyNoInteractions(roleAccess);
    }

    @Test
    void nothingIsCheckedWithEnforcementOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        invoke("not-a-role", List.of());

        verifyNoInteractions(roleAccess);
    }
}
