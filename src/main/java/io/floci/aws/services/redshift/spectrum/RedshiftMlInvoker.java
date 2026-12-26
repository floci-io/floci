package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.sagemaker.SageMakerModelErrorException;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Invocation;
import io.floci.aws.services.sagemaker.SageMakerRuntimeInvoker.Reply;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    private static final String REDSHIFT_PRINCIPAL = ServicePrincipals.of("redshift");
    private static final String INVOKE_ACTION = "sagemaker:InvokeEndpoint";
    private static final String TARGET_MODEL_KEY = "sagemaker:TargetModel";
    private static final String INVOCATION_ERROR = "XX000";
    private static final String NOT_AUTHORIZED = "42501";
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
        for (List<String> batch : batches(model, rows)) {
            results.addAll(call(model, session.accountId(), region, batch));
        }
        return results;
    }

    /** Splits the encoded rows into the batches the limits allow; a row over the size limit goes alone. */
    private static List<List<String>> batches(ModelBinding model, List<List<String>> rows) {
        List<List<String>> batches = new ArrayList<>();
        List<String> batch = new ArrayList<>();
        long bytes = 0;
        for (List<String> row : rows) {
            String line = RedshiftMlPayloads.encode(model, row);
            long size = line.getBytes(StandardCharsets.UTF_8).length;
            // the lines of a batch are joined by a newline
            if (!batch.isEmpty() && (batch.size() >= model.maxBatchRows()
                    || bytes + 1 + size > MAX_PAYLOAD_BYTES)) {
                batches.add(batch);
                batch = new ArrayList<>();
                bytes = 0;
            }
            bytes += batch.isEmpty() ? size : size + 1;
            batch.add(line);
        }
        if (!batch.isEmpty()) {
            batches.add(batch);
        }
        return batches;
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
        Optional<String> refusal = authorizer.refusal(model.iamRoleArn(), accountId, REDSHIFT_PRINCIPAL, null,
                List.of());
        if (refusal.isPresent()) {
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
        if (!config.services().iam().enforcementEnabled()) {
            return;
        }
        String endpointArn = new AwsArnUtils.Arn(regionResolver.partitionForRegion(region), "sagemaker", region,
                accountId, "endpoint/" + model.endpointName()).toString();
        Map<String, List<String>> conditionKeys = model.endpointModelName() == null ? Map.of()
                : Map.of(TARGET_MODEL_KEY, List.of(model.endpointModelName()));
        refusal = roleAccess.refusal(model.iamRoleArn(), INVOKE_ACTION, endpointArn, region, conditionKeys);
        if (refusal.isPresent()) {
            throw new SpectrumSqlException(NOT_AUTHORIZED, refusal.get());
        }
    }
}
