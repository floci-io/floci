package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker;
import io.floci.aws.services.sagemaker.SageMakerService;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftMlInvokerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/ml";
    private static final String ENDPOINT_ARN = "arn:aws:sagemaker:eu-west-1:000000000000:endpoint/churn";
    private static final String SUPER = "pg_catalog.super";
    private static final SpectrumSession SESSION = new SpectrumSession(ACCOUNT, ACCOUNT + ":cluster-1", "dev",
            List.of(), false);

    private Map<String, List<String>> resourceContext = Map.of();

    private FakeSageMakerContainer container;
    private EndpointResource endpoint;
    private SageMakerService sageMaker;
    private ServiceRoleAuthorizer authorizer;
    private RoleResourceAccessAuthorizer roleAccess;
    private EmulatorConfig config;
    private RedshiftMlInvoker invoker;

    @BeforeEach
    void setUp() throws IOException {
        container = FakeSageMakerContainer.start();
        endpoint = container.endpoint("churn");
        sageMaker = mock(SageMakerService.class);
        when(sageMaker.endpoint(any(), any(), any())).thenReturn(Optional.empty());
        when(sageMaker.endpoint(ACCOUNT, REGION, "churn")).thenReturn(Optional.of(endpoint));
        authorizer = mock(ServiceRoleAuthorizer.class);
        when(authorizer.refusal(anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(Optional.empty());
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.refusal(anyString(), anyString(), anyString(), any(), any())).thenReturn(Optional.empty());
        when(roleAccess.requestRefusalAs(anyString(), any(SentRequest.class), anyString(), anyString(), anyString(),
                any())).thenAnswer(call -> {
            RoleResourceAccessAuthorizer.CheckDecision decision = call.getArgument(5);
            return RequestChecks.of(call.<String>getArgument(0), call.<SentRequest>getArgument(1),
                            call.getArgument(2), call.getArgument(3), call.getArgument(4), null, null).stream()
                    .map(check -> {
                        Map<String, List<String>> context = new LinkedHashMap<>(check.context());
                        context.putAll(resourceContext);
                        return decision.refusal(check, context);
                    })
                    .flatMap(Optional::stream).findFirst();
        });
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getDefaultRegion()).thenReturn("us-east-1");
        when(regions.partitionForRegion(anyString())).thenReturn("aws");
        invoker = new RedshiftMlInvoker(new SageMakerRuntimeInvoker(sageMaker), authorizer, roleAccess, config,
                regions);
    }

    @AfterEach
    void stopContainer() {
        container.close();
    }

    private static ModelBinding binding(List<String> arguments, String returns, int maxBatchRows,
                                        String targetModel) {
        return new ModelBinding(ACCOUNT, SESSION.clusterKey(), "dev", "public", "churn_model", "predict_churn",
                arguments, returns, "churn", targetModel, ROLE, maxBatchRows, "awsuser", "2026-12-26T00:00:00Z");
    }

    private static ModelBinding scalar(String returns) {
        return binding(List.of("character varying", "integer"), returns, Integer.MAX_VALUE, null);
    }

    private static List<List<String>> rows(String[]... rows) {
        return Arrays.stream(rows).map(Arrays::asList).toList();
    }

    private static List<List<String>> column(String... values) {
        return Arrays.stream(values).map(Arrays::asList).toList();
    }

    private List<String> invoke(ModelBinding binding, List<List<String>> rows) {
        return invoker.invoke(binding, SESSION, REGION, rows);
    }

    private SpectrumSqlException failure(ModelBinding binding, List<List<String>> rows) {
        return assertThrows(SpectrumSqlException.class, () -> invoke(binding, rows));
    }

    private String header(String name) {
        return container.firstHeader(name);
    }

    @Test
    void scalarRowsTravelAsCsvAndResultsKeepTheirOrder() {
        container.respond("3\n1\n2\n");

        List<String> results = invoke(scalar("integer"),
                rows(new String[] {"a", "1"}, new String[] {"b", "2"}, new String[] {"c", "3"}));

        assertThat(results, equalTo(List.of("3", "1", "2")));
        assertThat(container.requests(), equalTo(List.of("a,1\nb,2\nc,3")));
        assertThat(header("Content-Type"), equalTo("text/csv"));
        assertThat(header("Accept"), equalTo("text/csv"));
    }

    @Test
    void csvSendsNullAsAnEmptyFieldAndQuotesASeparator() {
        container.respond("1\r\n2");

        List<String> results = invoke(scalar("integer"),
                rows(new String[] {null, null}, new String[] {"a,\"b\"\nc", "2"}));

        assertThat(results, equalTo(List.of("1", "2")));
        assertThat(container.requests(), equalTo(List.of(",\n\"a,\"\"b\"\"\nc\",2")));
    }

    @Test
    void csvResultsAreReadAsTheReturnType() {
        container.respond("1.0\n");
        assertThat(invoke(scalar("bigint"), rows(new String[] {"a", "1"})), equalTo(List.of("1")));
        container.respond("1.5e-3");
        assertThat(invoke(scalar("double precision"), rows(new String[] {"a", "1"})), equalTo(List.of("0.0015")));
        container.respond("nan");
        assertThat(invoke(scalar("real"), rows(new String[] {"a", "1"})), equalTo(List.of("NaN")));
        container.respond("-inf");
        assertThat(invoke(scalar("real"), rows(new String[] {"a", "1"})), equalTo(List.of("-Infinity")));
        container.respond("12.50");
        assertThat(invoke(scalar("numeric(10,2)"), rows(new String[] {"a", "1"})), equalTo(List.of("12.50")));
        container.respond("True");
        assertThat(invoke(scalar("boolean"), rows(new String[] {"a", "1"})), equalTo(List.of("true")));
        container.respond("will churn, soon");
        assertThat(invoke(scalar("character varying(20)"), rows(new String[] {"a", "1"})),
                equalTo(List.of("will churn, soon")));
    }

    @Test
    void anEmptyCsvResultIsNullExceptForACharacterType() {
        container.respond("\n5\n\n");
        List<List<String>> three = rows(new String[] {"a", "1"}, new String[] {"b", "2"}, new String[] {"c", "3"});

        assertThat(invoke(scalar("integer"), three), equalTo(Arrays.asList(null, "5", null)));
        assertThat(invoke(scalar("character varying"), three), equalTo(List.of("", "5", "")));
    }

    @Test
    void aCsvResultThatDoesNotFitTheReturnTypeFailsNamingTheEndpoint() {
        container.respond("yes");
        SpectrumSqlException text = failure(scalar("integer"), rows(new String[] {"a", "1"}));
        assertThat(text.sqlState(), equalTo("22P02"));
        assertThat(text.getMessage(), containsString("churn"));

        container.respond("1.5");
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
        container.respond("40000");
        assertThat(failure(scalar("smallint"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
    }

    @Test
    void superWithOneRowPerBatchTravelsAsJson() {
        container.respond(body -> "{\n  \"generated\": 1.10,\n  \"echo\": " + body + "\n}");

        List<String> results = invoke(binding(List.of(SUPER), SUPER, 1, null),
                column("{\"inputs\": \"hi\"}", null));

        assertThat(container.requests(), equalTo(List.of("{\"inputs\":\"hi\"}", "null")));
        assertThat(results, equalTo(List.of("{\"generated\":1.10,\"echo\":{\"inputs\":\"hi\"}}",
                "{\"generated\":1.10,\"echo\":null}")));
        assertThat(header("Content-Type"), equalTo("application/json"));
        assertThat(header("Accept"), equalTo("application/json"));
    }

    @Test
    void superWithSeveralRowsPerBatchTravelsAsJsonLines() {
        container.respond(body -> body + "\n");

        List<String> results = invoke(binding(List.of(SUPER), SUPER, 2, null),
                column("{\"a\": 1}", null, "[1, 2]"));

        assertThat(container.requests(), equalTo(List.of("{\"a\":1}\nnull", "[1,2]")));
        assertThat(results, equalTo(Arrays.asList("{\"a\":1}", null, "[1,2]")));
        assertThat(header("Content-Type"), equalTo("application/jsonlines"));
        assertThat(header("Accept"), equalTo("application/jsonlines"));
    }

    @Test
    void scalarArgumentsWithASuperResultSendCsvAndAcceptJsonLines() {
        container.respond("{\"score\":0.5}");

        List<String> results = invoke(scalar(SUPER), rows(new String[] {"a", "1"}));

        assertThat(results, equalTo(List.of("{\"score\":0.5}")));
        assertThat(header("Content-Type"), equalTo("text/csv"));
        assertThat(header("Accept"), equalTo("application/jsonlines"));
    }

    @Test
    void aSuperResultThatIsNotJsonFails() {
        container.respond("oops");
        assertThat(failure(binding(List.of(SUPER), SUPER, 1, null), column("1")).sqlState(), equalTo("XX000"));
        container.respond("");
        assertThat(failure(binding(List.of(SUPER), SUPER, 1, null), column("1")).sqlState(), equalTo("XX000"));
    }

    @Test
    void splitsRowsIntoBatchesOfAtMostMaxBatchRows() {
        container.respond(body -> body);

        List<String> results = invoke(binding(List.of("integer"), "integer", 2, null), column("1", "2", "3"));

        assertThat(container.requests(), equalTo(List.of("1\n2", "3")));
        assertThat(results, equalTo(List.of("1", "2", "3")));
    }

    @Test
    void splitsRowsIntoBatchesOfAtMostThePayloadLimit() {
        container.respond(body -> body.lines().map(line -> "1").reduce((left, right) -> left + "\n" + right).orElse(""));
        String half = "x".repeat(3 * 1024 * 1024);
        String justUnderHalf = "x".repeat(3 * 1024 * 1024 - 1);

        // two halves and the newline between them are one byte over the limit; the next pair fits it exactly
        List<String> results = invoke(binding(List.of("character varying"), "integer", Integer.MAX_VALUE, null),
                column(half, half, justUnderHalf));

        assertThat(results, equalTo(List.of("1", "1", "1")));
        assertThat(container.requests().stream().map(String::length).toList(),
                equalTo(List.of(3 * 1024 * 1024, 6 * 1024 * 1024)));
    }

    @Test
    void noRowsMakeNoCall() {
        assertThat(invoke(scalar("integer"), List.of()), empty());
        assertThat(container.requests(), empty());
    }

    @Test
    void aResultCountOtherThanTheRowCountFails() {
        container.respond("1\n2\n3");
        SpectrumSqlException error = failure(scalar("integer"),
                rows(new String[] {"a", "1"}, new String[] {"b", "2"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("returned 3 results for 2 rows"));
    }

    @Test
    void aNewlineTerminatedCsvResponseOneRowShortFails() {
        container.respond("5\n");

        SpectrumSqlException error = failure(binding(List.of("integer"), "integer", Integer.MAX_VALUE, null),
                column(null, "1"));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("returned 1 results for 2 rows"));
    }

    @Test
    void anEmptyCsvResponseToOneRowIsNull() {
        container.respond("");
        assertThat(invoke(scalar("integer"), rows(new String[] {"a", "1"})), equalTo(Arrays.asList((String) null)));
        container.respond("\n");
        assertThat(invoke(scalar("integer"), rows(new String[] {"a", "1"})), equalTo(Arrays.asList((String) null)));
    }

    @Test
    void dateAndTimestampResultsAreReadFromTheirIsoForm() {
        container.respond("2026-12-26");
        assertThat(invoke(scalar("date"), rows(new String[] {"a", "1"})), equalTo(List.of("2026-12-26")));
        container.respond("2026-12-26T10:11:12.5");
        assertThat(invoke(scalar("timestamp"), rows(new String[] {"a", "1"})),
                equalTo(List.of("2026-12-26 10:11:12.5")));
    }

    @Test
    void anExponentFarBeyondTheTypeFailsWithoutBeingExpanded() {
        container.respond("1e999999999");
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
        container.respond("1e-1000000");
        assertThat(failure(scalar("numeric"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
    }

    @Test
    void aLongContainerErrorIsCutInTheSqlError() {
        container.respond("x".repeat(100_000));
        container.status(500);
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).getMessage().length(), lessThan(2_000));
        container.status(400);
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).getMessage().length(), lessThan(2_000));
    }

    @Test
    void aRowOfTheWrongWidthFailsBeforeAnyCall() {
        assertThat(failure(scalar("integer"), column("a")).sqlState(), equalTo("XX000"));
        assertThat(container.requests(), empty());
    }

    @Test
    void aMultiModelEndpointGetsTheModelNameAsItsTargetModel() {
        invoke(binding(List.of("integer"), "integer", 1, "company_a/model.tar.gz"), column("1"));

        assertThat(header("X-Amzn-SageMaker-Target-Model"), equalTo("company_a/model.tar.gz"));
        verify(roleAccess).refusal(ROLE, "sagemaker:InvokeEndpoint", ENDPOINT_ARN, REGION,
                Map.of("sagemaker:TargetModel", List.of("company_a/model.tar.gz")));
    }

    @Test
    void theEndpointResourceTagsReachTheRoleCheck() {
        resourceContext = Map.of("aws:ResourceTag/env", List.of("prod"));

        invoke(scalar("integer"), rows(new String[] {"a", "1"}));

        verify(roleAccess).refusal(ROLE, "sagemaker:InvokeEndpoint", ENDPOINT_ARN, REGION,
                Map.of("aws:ResourceTag/env", List.of("prod")));
    }

    @Test
    void theEndpointResourceTagsAndTargetModelReachTheRoleCheckTogether() {
        resourceContext = Map.of("aws:ResourceTag/env", List.of("prod"));

        invoke(binding(List.of("integer"), "integer", 1, "company_a/model.tar.gz"), column("1"));

        verify(roleAccess).refusal(ROLE, "sagemaker:InvokeEndpoint", ENDPOINT_ARN, REGION,
                Map.of("aws:ResourceTag/env", List.of("prod"),
                        "sagemaker:TargetModel", List.of("company_a/model.tar.gz")));
    }

    @Test
    void theRoleMustTrustRedshiftAndBeAllowedToInvokeTheEndpoint() {
        invoke(scalar("integer"), rows(new String[] {"a", "1"}));

        verify(authorizer).refusal(ROLE, ACCOUNT, "redshift.amazonaws.com", null, List.of());
        verify(roleAccess).refusal(ROLE, "sagemaker:InvokeEndpoint", ENDPOINT_ARN, REGION, Map.of());
        assertThat(container.requests(), hasSize(1));
    }

    @Test
    void aRoleRedshiftCannotAssumeIsRefused() {
        when(authorizer.refusal(anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(Optional.of("no trust"));

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("42501"));
        assertThat(error.getMessage(), equalTo("no trust"));
        assertThat(container.requests(), empty());
    }

    @Test
    void aRoleNotAllowedToInvokeTheEndpointIsRefused() {
        when(roleAccess.refusal(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Optional.of("denied"));

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("42501"));
        assertThat(error.getMessage(), equalTo("denied"));
        assertThat(container.requests(), empty());
    }

    @Test
    void theRolesPoliciesAreNotReadWhenIamIsNotEnforced() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        invoke(scalar("integer"), rows(new String[] {"a", "1"}));

        verify(roleAccess, never()).requestRefusalAs(anyString(), any(SentRequest.class), anyString(), anyString(),
                anyString(), any());
        verify(roleAccess, never()).refusal(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    void anEndpointThatIsNotInServiceFails() {
        endpoint.endpointStatus = "Creating";

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("Endpoint churn is not InService."));
    }

    @Test
    void anEndpointOfAnotherRegionIsNotFound() {
        SpectrumSqlException error = assertThrows(SpectrumSqlException.class, () -> invoker.invoke(
                scalar("integer"), SESSION, null, rows(new String[] {"a", "1"})));

        assertThat(error.getMessage(), containsString("not found"));
        verify(sageMaker).endpoint(ACCOUNT, "us-east-1", "churn");
    }

    @Test
    void aModelErrorFailsWithTheContainersMessage() {
        container.status(500);
        container.respond("model exploded");

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("model exploded"));
    }

    @Test
    void aContainerClientErrorFailsRatherThanBeingReadAsAResult() {
        container.status(415);
        container.respond("7");

        SpectrumSqlException error = failure(scalar("character varying"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("415"));
    }
}
