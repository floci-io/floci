package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.cognito.model.TermsDocument;
import io.floci.aws.services.cognito.model.UserPoolClient;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The terms of use and privacy policy links of app clients, at most one document of each name per client. A
 * document is stored on its client, so it goes when the client or the user pool does.
 */
final class CognitoTermsDocuments {

    static final String TERMS_OF_USE = "terms-of-use";
    static final String PRIVACY_POLICY = "privacy-policy";
    static final String DEFAULT_LANGUAGE = "cognito:default";
    private static final int MAX_PAGE = 60;

    private final CognitoService service;
    private final Clock clock;

    CognitoTermsDocuments(CognitoService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    /** A document with the app client it belongs to. */
    record ClientTerms(String clientId, TermsDocument document) {
    }

    ClientTerms create(JsonNode request) {
        CognitoRequestShapes.check("CreateTerms", request);
        String clientId = JsonNodes.asText(request.path("ClientId"));
        String name = JsonNodes.asText(request.path("TermsName"));
        long now = clock.instant().getEpochSecond();
        return service.changeUserPoolClient(poolId(request), clientId, client -> {
            Map<String, String> links = links(request);
            requireNameFree(client, name, null);
            TermsDocument created = new TermsDocument(UUID.randomUUID().toString(), name,
                    JsonNodes.asText(request.path("TermsSource")), JsonNodes.asText(request.path("Enforcement")), links,
                    now, now);
            List<TermsDocument> documents = new ArrayList<>(client.getTermsDocuments());
            documents.add(created);
            client.setTermsDocuments(documents);
            return new ClientTerms(clientId, created);
        });
    }

    ClientTerms describe(JsonNode request) {
        CognitoRequestShapes.check("DescribeTerms", request);
        return find(poolId(request), JsonNodes.asText(request.path("TermsId")));
    }

    ClientTerms describeByClient(JsonNode request) {
        CognitoRequestShapes.check("DescribeTermsByClient", request);
        UserPoolClient client = service.describeUserPoolClient(poolId(request),
                JsonNodes.asText(request.path("ClientId")));
        return new ClientTerms(client.getClientId(),
                document(client, named(JsonNodes.asText(request.path("TermsName")))));
    }

    /**
     * Replaces the document's source, enforcement and links, and its name when the request gives one. AWS documents
     * the first three as optional, and refuses an update that leaves one out.
     */
    ClientTerms update(JsonNode request) {
        CognitoRequestShapes.check("UpdateTerms", request);
        for (String member : List.of("TermsSource", "Enforcement")) {
            if (!request.hasNonNull(member)) {
                throw invalid(member + " is required");
            }
        }
        String id = JsonNodes.asText(request.path("TermsId"));
        String clientId = find(poolId(request), id).clientId();
        return service.changeUserPoolClient(poolId(request), clientId, client -> {
            TermsDocument stored = document(client, identified(id));
            Map<String, String> links = links(request);
            String name = JsonNodes.asText(request.path("TermsName"), stored.termsName());
            requireNameFree(client, name, id);
            TermsDocument updated = new TermsDocument(id, name, JsonNodes.asText(request.path("TermsSource")),
                    JsonNodes.asText(request.path("Enforcement")), links, stored.creationDate(),
                    clock.instant().getEpochSecond());
            client.setTermsDocuments(client.getTermsDocuments().stream()
                    .map(document -> id.equals(document.termsId()) ? updated : document)
                    .toList());
            return new ClientTerms(clientId, updated);
        });
    }

    void delete(JsonNode request) {
        CognitoRequestShapes.check("DeleteTerms", request);
        String id = JsonNodes.asText(request.path("TermsId"));
        service.changeUserPoolClient(poolId(request), find(poolId(request), id).clientId(), client -> {
            TermsDocument deleted = document(client, identified(id));
            client.setTermsDocuments(client.getTermsDocuments().stream()
                    .filter(identified(id).negate())
                    .toList());
            return deleted;
        });
    }

    PaginatedResult<TermsDocument> list(JsonNode request) {
        CognitoRequestShapes.check("ListTerms", request);
        String poolId = poolId(request);
        List<TermsDocument> documents = service.listUserPoolClients(poolId).stream()
                .flatMap(client -> client.getTermsDocuments().stream())
                .toList();
        return Pagination.paginate(documents, TermsDocument::termsId,
                JsonNodes.asInt(request.path("MaxResults"), MAX_PAGE),
                JsonNodes.asText(request.path("NextToken"), null), service.poolPageScope("ListTerms", poolId),
                token -> invalid("Invalid pagination token provided"));
    }

    private ClientTerms find(String poolId, String termsId) {
        return service.listUserPoolClients(poolId).stream()
                .filter(client -> client.getTermsDocuments().stream().anyMatch(identified(termsId)))
                .findFirst()
                .map(client -> new ClientTerms(client.getClientId(), document(client, identified(termsId))))
                .orElseThrow(CognitoTermsDocuments::notFound);
    }

    private static TermsDocument document(UserPoolClient client, Predicate<TermsDocument> wanted) {
        return client.getTermsDocuments().stream().filter(wanted).findFirst()
                .orElseThrow(CognitoTermsDocuments::notFound);
    }

    private static Predicate<TermsDocument> named(String name) {
        return document -> document.termsName().equals(name);
    }

    private static Predicate<TermsDocument> identified(String termsId) {
        return document -> document.termsId().equals(termsId);
    }

    /** Refuses {@code name} when a document of the client other than {@code ownId} has it. */
    private static void requireNameFree(UserPoolClient client, String name, String ownId) {
        if (client.getTermsDocuments().stream().anyMatch(named(name).and(identified(ownId).negate()))) {
            throw new AwsException("TermsExistsException",
                    "Terms with name " + name + " already exists for Client " + client.getClientId() + ".", 400);
        }
    }

    private static Map<String, String> links(JsonNode request) {
        Map<String, String> links = new LinkedHashMap<>(JsonNodes.asTextMap(request.path("Links")));
        if (!links.containsKey(DEFAULT_LANGUAGE)) {
            throw invalid("'" + DEFAULT_LANGUAGE + "' entry is required");
        }
        return links;
    }

    private static String poolId(JsonNode request) {
        return JsonNodes.asText(request.path("UserPoolId"));
    }

    private static AwsException notFound() {
        return new AwsException("ResourceNotFoundException", "Terms does not exist.", 400);
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }
}
