package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks API Gateway of the resources a request names: the tags it keeps on a REST API, a stage, a custom domain
 * name, an API key, a usage plan or a VPC link, and on an HTTP or WebSocket API and its stages, which the
 * request-resources table's resource-tag keys for those types take as their values ({@code aws:ResourceTag/<key>}).
 * A V1 resource that holds no tags of its own also has its parent's, which the table gives ({@code tagParents}).
 */
@ApplicationScoped
public class ApiGatewayStoredResourceArns implements StoredResourceArns {

    private final ApiGatewayService restApis;
    private final ApiGatewayV2Service apis;

    @Inject
    public ApiGatewayStoredResourceArns(ApiGatewayService restApis, ApiGatewayV2Service apis) {
        this.restApis = restApis;
        this.apis = apis;
    }

    @Override
    public String namespace() {
        return "apigateway";
    }

    /** A request names an API Gateway resource by the path its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * {@inheritDoc}
     *
     * <p>The tags of the REST API's kinds of resource, or failing them, of the HTTP and WebSocket APIs', both of which
     * name a VPC link {@code /vpclinks/<id>}, each holding its own.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        Map<String, String> tags = restApis.storedTags(arn);
        return StoredResourceArns.withEmptyValues(tags.isEmpty() ? apis.storedTags(arn) : tags);
    }
}
