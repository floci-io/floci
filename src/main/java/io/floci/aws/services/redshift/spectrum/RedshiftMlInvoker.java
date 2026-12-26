package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.sagemaker.SageMakerModelErrorException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Calls the SageMaker endpoint behind a Redshift ML remote-inference model with batches of argument rows, in the
 * formats {@link RedshiftMlPayloads} describes.
 *
 * <p>Rows go in and results come back as the text PostgreSQL holds the values as, one result per row in the order of
 * the rows. A batch holds at most the model's {@code MAX_BATCH_ROWS} rows and the bytes one InvokeEndpoint request
 * may carry. The endpoint is one of the cluster's account and Region, as Redshift requires, and the model's role must
 * be allowed to invoke it when IAM enforcement is on.
 */
@ApplicationScoped
public class RedshiftMlInvoker {

    private static final String INVOKE_ACTION = "sagemaker:InvokeEndpoint";
    private static final String INVOCATION_ERROR = "XX000";
    private static final int MAX_PAYLOAD_BYTES = 6 * 1024 * 1024;
    private static final int MAX_ERROR_CHARS = 1_000;

    private final SageMakerRuntimeInvoker runtime;
    private final ServiceRoleAuthorizer authorizer;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;

    @Inject
    public RedshiftMlInvoker(SageMakerRuntimeInvoker runtime, ServiceRoleAuthorizer authorizer,
                             RoleResourceAccessAuthorizer roleAccess, EmulatorConfig config,
                             RegionResolver regionResolver) {
        this.runtime = runtime;
        this.authorizer = authorizer;
        this.roleAccess = roleAccess;
        this.config = config;
        this.regionResolver = regionResolver;
    }

    /**
     * Runs the model on every row and returns one result per row, in order, each as the text of the value or null for
     * SQL NULL.
     *
     * @param clusterRegion the Region of the cluster; null where the cluster is not one Floci knows, which leaves the
     *                      default Region
     * @param rows the argument rows as PostgreSQL prints them, each with one text (or null) per argument
     */
    public List<String> invoke(ModelBinding model, SpectrumSession session, String clusterRegion,
                               List<List<String>> rows) {
        String region = clusterRegion != null ? clusterRegion : regionResolver.getDefaultRegion();
        requireAuthorized(model, session.accountId(), region);
        List<String> results = new ArrayList<>(rows.size());
        List<List<String>> batches = ExternalInvocationSupport.batches(
                rows,
                row -> RedshiftMlPayloads.encode(model, row),
                line -> line.getBytes(StandardCharsets.UTF_8).length,
                model.maxBatchRows(), MAX_PAYLOAD_BYTES, 0, 1);
        for (List<String> batch : batches) {
            results.addAll(call(model, session.accountId(), region, batch));
        }
        return results;
    }

    private List<String> call(ModelBinding model, String accountId, String region, List<String> batch) {
        Invocation invocation = new Invocation(RedshiftMlPayloads.contentType(model),
                RedshiftMlPayloads.accept(model), model.endpointModelName(),
                String.join("\n", batch).getBytes(StandardCharsets.UTF_8));
        Reply reply;
        try {
            reply = runtime.invoke(accountId, region, model.endpointName(), invocation);
        } catch (AwsException | SageMakerModelErrorException e) {
            throw new SpectrumSqlException(INVOCATION_ERROR, "Cannot invoke the SageMaker endpoint "
                    + model.endpointName() + ": " + shortened(e.getMessage()));
        }
        String body = new String(reply.body(), StandardCharsets.UTF_8);
        if (reply.statusCode() < 200 || reply.statusCode() >= 300) {
            throw new SpectrumSqlException(INVOCATION_ERROR, "The SageMaker endpoint " + model.endpointName()
                    + " answered with status " + reply.statusCode() + ": " + shortened(body));
        }
        List<String> results = RedshiftMlPayloads.decode(model, body);
        if (results.size() != batch.size()) {
            throw new SpectrumSqlException(INVOCATION_ERROR, "The SageMaker endpoint " + model.endpointName()
                    + " returned " + results.size() + " results for " + batch.size() + " rows");
        }
        return results;
    }

    /** A container may answer an error with a whole page, too long for a SQL error message. */
    private static String shortened(String message) {
        return message.length() <= MAX_ERROR_CHARS ? message : message.substring(0, MAX_ERROR_CHARS) + "...";
    }

    private void requireAuthorized(ModelBinding model, String accountId, String region) {
        SentRequest request = SentRequest.json(JsonNodeFactory.instance.objectNode()
                .put("EndpointName", model.endpointName()));
        ExternalInvocationSupport.requireAuthorized(authorizer, config, model.iamRoleArn(), accountId,
                () -> roleAccess.requestRefusalAs(INVOKE_ACTION, request,
                        regionResolver.partitionForRegion(region), region, accountId,
                        (check, context) -> roleAccess.refusal(model.iamRoleArn(), check.action(), check.resource(),
                                region, model.endpointModelName() == null ? context
                                        : IamConditionContextResolver.withHeader(context, check.action(),
                                                SageMakerRuntimeInvoker.TARGET_MODEL_HEADER,
                                                model.endpointModelName()))));
    }
}
