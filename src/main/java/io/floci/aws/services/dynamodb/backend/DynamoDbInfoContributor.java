package io.floci.aws.services.dynamodb.backend;

import io.floci.aws.lifecycle.InfoContributor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;

/** Reports the selected DynamoDB engine in {@code /_floci/info} as {@code dynamodb_backend}. */
@ApplicationScoped
public class DynamoDbInfoContributor implements InfoContributor {

    private final DynamoDbBackendSelector selector;

    @Inject
    public DynamoDbInfoContributor(DynamoDbBackendSelector selector) {
        this.selector = selector;
    }

    @Override
    public Section section() {
        return Section.IDENTITY;
    }

    @Override
    public void contribute(Map<String, Object> body) {
        body.put("dynamodb_backend", selector.selected());
    }
}
