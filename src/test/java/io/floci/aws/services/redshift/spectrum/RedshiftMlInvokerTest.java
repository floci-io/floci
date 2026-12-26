package io.floci.aws.services.redshift.spectrum;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker;
import io.floci.aws.services.sagemaker.SageMakerService;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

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

    private final List<String> requests = new ArrayList<>();
    private final List<Headers> requestHeaders = new ArrayList<>();
    private int status = 200;
    private UnaryOperator<String> model = body -> "1";

    private HttpServer container;
    private EndpointResource endpoint;
    private SageMakerService sageMaker;
    private ServiceRoleAuthorizer authorizer;
    private RoleResourceAccessAuthorizer roleAccess;
    private EmulatorConfig config;
    private RedshiftMlInvoker invoker;

    @BeforeEach
    void setUp() throws IOException {
        container = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        container.createContext("/invocations", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(request);
            requestHeaders.add(exchange.getRequestHeaders());
            byte[] body = model.apply(request).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        container.start();
        endpoint = new EndpointResource();
        endpoint.endpointName = "churn";
        endpoint.endpointStatus = "InService";
        endpoint.invokeHost = "127.0.0.1";
        endpoint.invokePort = container.getAddress().getPort();
        sageMaker = mock(SageMakerService.class);
        when(sageMaker.endpoint(any(), any(), any())).thenReturn(Optional.empty());
        when(sageMaker.endpoint(ACCOUNT, REGION, "churn")).thenReturn(Optional.of(endpoint));
        authorizer = mock(ServiceRoleAuthorizer.class);
        when(authorizer.refusal(anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(Optional.empty());
        roleAccess = mock(RoleResourceAccessAuthorizer.class);
        when(roleAccess.refusal(anyString(), anyString(), anyString(), any(), any())).thenReturn(Optional.empty());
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
        container.stop(0);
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
        return requestHeaders.getFirst().getFirst(name);
    }

    @Test
    void scalarRowsTravelAsCsvAndResultsKeepTheirOrder() {
        model = body -> "3\n1\n2\n";

        List<String> results = invoke(scalar("integer"),
                rows(new String[] {"a", "1"}, new String[] {"b", "2"}, new String[] {"c", "3"}));

        assertThat(results, equalTo(List.of("3", "1", "2")));
        assertThat(requests, equalTo(List.of("a,1\nb,2\nc,3")));
        assertThat(header("Content-Type"), equalTo("text/csv"));
        assertThat(header("Accept"), equalTo("text/csv"));
    }

    @Test
    void csvSendsNullAsAnEmptyFieldAndQuotesASeparator() {
        model = body -> "1\r\n2";

        List<String> results = invoke(scalar("integer"),
                rows(new String[] {null, null}, new String[] {"a,\"b\"\nc", "2"}));

        assertThat(results, equalTo(List.of("1", "2")));
        assertThat(requests, equalTo(List.of(",\n\"a,\"\"b\"\"\nc\",2")));
    }

    @Test
    void csvResultsAreReadAsTheReturnType() {
        model = body -> "1.0\n";
        assertThat(invoke(scalar("bigint"), rows(new String[] {"a", "1"})), equalTo(List.of("1")));
        model = body -> "1.5e-3";
        assertThat(invoke(scalar("double precision"), rows(new String[] {"a", "1"})), equalTo(List.of("0.0015")));
        model = body -> "nan";
        assertThat(invoke(scalar("real"), rows(new String[] {"a", "1"})), equalTo(List.of("NaN")));
        model = body -> "-inf";
        assertThat(invoke(scalar("real"), rows(new String[] {"a", "1"})), equalTo(List.of("-Infinity")));
        model = body -> "12.50";
        assertThat(invoke(scalar("numeric(10,2)"), rows(new String[] {"a", "1"})), equalTo(List.of("12.50")));
        model = body -> "True";
        assertThat(invoke(scalar("boolean"), rows(new String[] {"a", "1"})), equalTo(List.of("true")));
        model = body -> "will churn, soon";
        assertThat(invoke(scalar("character varying(20)"), rows(new String[] {"a", "1"})),
                equalTo(List.of("will churn, soon")));
    }

    @Test
    void anEmptyCsvResultIsNullExceptForACharacterType() {
        model = body -> "\n5\n\n";
        List<List<String>> three = rows(new String[] {"a", "1"}, new String[] {"b", "2"}, new String[] {"c", "3"});

        assertThat(invoke(scalar("integer"), three), equalTo(Arrays.asList(null, "5", null)));
        assertThat(invoke(scalar("character varying"), three), equalTo(List.of("", "5", "")));
    }

    @Test
    void aCsvResultThatDoesNotFitTheReturnTypeFailsNamingTheEndpoint() {
        model = body -> "yes";
        SpectrumSqlException text = failure(scalar("integer"), rows(new String[] {"a", "1"}));
        assertThat(text.sqlState(), equalTo("22P02"));
        assertThat(text.getMessage(), containsString("churn"));

        model = body -> "1.5";
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
        model = body -> "40000";
        assertThat(failure(scalar("smallint"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
    }

    @Test
    void superWithOneRowPerBatchTravelsAsJson() {
        model = body -> "{\n  \"generated\": 1.10,\n  \"echo\": " + body + "\n}";

        List<String> results = invoke(binding(List.of(SUPER), SUPER, 1, null),
                column("{\"inputs\": \"hi\"}", null));

        assertThat(requests, equalTo(List.of("{\"inputs\":\"hi\"}", "null")));
        assertThat(results, equalTo(List.of("{\"generated\":1.10,\"echo\":{\"inputs\":\"hi\"}}",
                "{\"generated\":1.10,\"echo\":null}")));
        assertThat(header("Content-Type"), equalTo("application/json"));
        assertThat(header("Accept"), equalTo("application/json"));
    }

    @Test
    void superWithSeveralRowsPerBatchTravelsAsJsonLines() {
        model = body -> body + "\n";

        List<String> results = invoke(binding(List.of(SUPER), SUPER, 2, null),
                column("{\"a\": 1}", null, "[1, 2]"));

        assertThat(requests, equalTo(List.of("{\"a\":1}\nnull", "[1,2]")));
        assertThat(results, equalTo(Arrays.asList("{\"a\":1}", null, "[1,2]")));
        assertThat(header("Content-Type"), equalTo("application/jsonlines"));
        assertThat(header("Accept"), equalTo("application/jsonlines"));
    }

    @Test
    void scalarArgumentsWithASuperResultSendCsvAndAcceptJsonLines() {
        model = body -> "{\"score\":0.5}";

        List<String> results = invoke(scalar(SUPER), rows(new String[] {"a", "1"}));

        assertThat(results, equalTo(List.of("{\"score\":0.5}")));
        assertThat(header("Content-Type"), equalTo("text/csv"));
        assertThat(header("Accept"), equalTo("application/jsonlines"));
    }

    @Test
    void aSuperResultThatIsNotJsonFails() {
        model = body -> "oops";
        assertThat(failure(binding(List.of(SUPER), SUPER, 1, null), column("1")).sqlState(), equalTo("XX000"));
        model = body -> "";
        assertThat(failure(binding(List.of(SUPER), SUPER, 1, null), column("1")).sqlState(), equalTo("XX000"));
    }

    @Test
    void splitsRowsIntoBatchesOfAtMostMaxBatchRows() {
        model = body -> body;

        List<String> results = invoke(binding(List.of("integer"), "integer", 2, null), column("1", "2", "3"));

        assertThat(requests, equalTo(List.of("1\n2", "3")));
        assertThat(results, equalTo(List.of("1", "2", "3")));
    }

    @Test
    void splitsRowsIntoBatchesOfAtMostThePayloadLimit() {
        model = body -> body.lines().map(line -> "1").reduce((left, right) -> left + "\n" + right).orElse("");
        String half = "x".repeat(3 * 1024 * 1024);
        String justUnderHalf = "x".repeat(3 * 1024 * 1024 - 1);

        // two halves and the newline between them are one byte over the limit; the next pair fits it exactly
        List<String> results = invoke(binding(List.of("character varying"), "integer", Integer.MAX_VALUE, null),
                column(half, half, justUnderHalf));

        assertThat(results, equalTo(List.of("1", "1", "1")));
        assertThat(requests.stream().map(String::length).toList(),
                equalTo(List.of(3 * 1024 * 1024, 6 * 1024 * 1024)));
    }

    @Test
    void noRowsMakeNoCall() {
        assertThat(invoke(scalar("integer"), List.of()), empty());
        assertThat(requests, empty());
    }

    @Test
    void aResultCountOtherThanTheRowCountFails() {
        model = body -> "1\n2\n3";
        SpectrumSqlException error = failure(scalar("integer"),
                rows(new String[] {"a", "1"}, new String[] {"b", "2"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("returned 3 results for 2 rows"));
    }

    @Test
    void aNewlineTerminatedCsvResponseOneRowShortFails() {
        model = body -> "5\n";

        SpectrumSqlException error = failure(binding(List.of("integer"), "integer", Integer.MAX_VALUE, null),
                column(null, "1"));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("returned 1 results for 2 rows"));
    }

    @Test
    void anEmptyCsvResponseToOneRowIsNull() {
        model = body -> "";
        assertThat(invoke(scalar("integer"), rows(new String[] {"a", "1"})), equalTo(Arrays.asList((String) null)));
        model = body -> "\n";
        assertThat(invoke(scalar("integer"), rows(new String[] {"a", "1"})), equalTo(Arrays.asList((String) null)));
    }

    @Test
    void dateAndTimestampResultsAreReadFromTheirIsoForm() {
        model = body -> "2026-12-26";
        assertThat(invoke(scalar("date"), rows(new String[] {"a", "1"})), equalTo(List.of("2026-12-26")));
        model = body -> "2026-12-26T10:11:12.5";
        assertThat(invoke(scalar("timestamp"), rows(new String[] {"a", "1"})),
                equalTo(List.of("2026-12-26 10:11:12.5")));
    }

    @Test
    void anExponentFarBeyondTheTypeFailsWithoutBeingExpanded() {
        model = body -> "1e999999999";
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
        model = body -> "1e-1000000";
        assertThat(failure(scalar("numeric"), rows(new String[] {"a", "1"})).sqlState(), equalTo("22P02"));
    }

    @Test
    void aLongContainerErrorIsCutInTheSqlError() {
        model = body -> "x".repeat(100_000);
        status = 500;
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).getMessage().length(), lessThan(2_000));
        status = 400;
        assertThat(failure(scalar("integer"), rows(new String[] {"a", "1"})).getMessage().length(), lessThan(2_000));
    }

    @Test
    void aRowOfTheWrongWidthFailsBeforeAnyCall() {
        assertThat(failure(scalar("integer"), column("a")).sqlState(), equalTo("XX000"));
        assertThat(requests, empty());
    }

    @Test
    void aMultiModelEndpointGetsTheModelNameAsItsTargetModel() {
        invoke(binding(List.of("integer"), "integer", 1, "company_a/model.tar.gz"), column("1"));

        assertThat(header("X-Amzn-SageMaker-Target-Model"), equalTo("company_a/model.tar.gz"));
        verify(roleAccess).refusal(ROLE, "sagemaker:InvokeEndpoint", ENDPOINT_ARN, REGION,
                Map.of("sagemaker:TargetModel", List.of("company_a/model.tar.gz")));
    }

    @Test
    void theRoleMustTrustRedshiftAndBeAllowedToInvokeTheEndpoint() {
        invoke(scalar("integer"), rows(new String[] {"a", "1"}));

        verify(authorizer).refusal(ROLE, ACCOUNT, "redshift.amazonaws.com", null, List.of());
        verify(roleAccess).refusal(ROLE, "sagemaker:InvokeEndpoint", ENDPOINT_ARN, REGION, Map.of());
        assertThat(requests, hasSize(1));
    }

    @Test
    void aRoleRedshiftCannotAssumeIsRefused() {
        when(authorizer.refusal(anyString(), anyString(), anyString(), any(), anyList()))
                .thenReturn(Optional.of("no trust"));

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("42501"));
        assertThat(error.getMessage(), equalTo("no trust"));
        assertThat(requests, empty());
    }

    @Test
    void aRoleNotAllowedToInvokeTheEndpointIsRefused() {
        when(roleAccess.refusal(anyString(), anyString(), anyString(), any(), any()))
                .thenReturn(Optional.of("denied"));

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("42501"));
        assertThat(error.getMessage(), equalTo("denied"));
        assertThat(requests, empty());
    }

    @Test
    void theRolesPoliciesAreNotReadWhenIamIsNotEnforced() {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        invoke(scalar("integer"), rows(new String[] {"a", "1"}));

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
        status = 500;
        model = body -> "model exploded";

        SpectrumSqlException error = failure(scalar("integer"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("model exploded"));
    }

    @Test
    void aContainerClientErrorFailsRatherThanBeingReadAsAResult() {
        status = 415;
        model = body -> "7";

        SpectrumSqlException error = failure(scalar("character varying"), rows(new String[] {"a", "1"}));

        assertThat(error.sqlState(), equalTo("XX000"));
        assertThat(error.getMessage(), containsString("415"));
    }
}
