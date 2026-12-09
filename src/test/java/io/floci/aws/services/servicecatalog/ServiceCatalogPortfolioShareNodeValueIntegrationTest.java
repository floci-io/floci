package io.floci.aws.services.servicecatalog;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.servicecatalog.model.DescribePortfolioSharesResponse;
import software.amazon.awssdk.services.servicecatalog.model.PortfolioShareDetail;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code OrganizationNode.Value} on the portfolio-share operations. The model gives
 * {@code OrganizationNodeValue} a pattern of five forms: an account id, an organization id, an
 * organizational unit id, and the ARN of an organization or of an organizational unit. A value in none
 * of them used to become the share's store key, and so the {@code PrincipalId} of a share AWS would
 * never have created.
 */
@QuarkusTest
class ServiceCatalogPortfolioShareNodeValueIntegrationTest extends ServiceCatalogPaginationTestSupport {

    private static final String ORGANIZATION_ID = "o-" + "a".repeat(32);
    private static final String LONGEST_UNIT_ARN = "arn:aws:organizations::111122223333:ou/" + ORGANIZATION_ID
            + "/ou-" + "b".repeat(32) + "-" + "c".repeat(32);

    @Override
    protected List<String> storeNames() {
        return List.of("portfolios", "shares");
    }

    static Stream<String> valuesOutsideTheModeledPattern() {
        return Stream.of(
                "not-an-organizational-node",
                "ou-999999",
                "ou-root",
                "",
                "x".repeat(5000),
                "o-abc",
                "O-ABCDEFGHIJ",
                "12345678901",
                "1234567890123",
                "arn:aws:organizations::111122223333:organization/o-abcdefghij" + "x".repeat(5000),
                "arn:aws:organizations::111122223333:organization/o-abcdefghij/ou-abcd-12345678",
                "arn:aws:organizations::111122223333:account/o-abcdefghij/444455556666",
                "arn:aws:iam::111122223333:ou/o-abcdefghij/ou-abcd-12345678",
                "arn:not-a-partition:organizations::111122223333:organization/o-abcdefghij",
                " o-abcdefghij");
    }

    @ParameterizedTest
    @MethodSource("valuesOutsideTheModeledPattern")
    void createRejectsAValueOutsideTheModeledPatternAndStoresNothing(String value) {
        String portfolioId = portfolio("node-value-create");
        invalid(() -> client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value(value))));
        assertTrue(client.describePortfolioShares(request -> request.portfolioId(portfolioId))
                .portfolioShareDetails().isEmpty());
    }

    @Test
    void createRejectsATypeWithNoValue() {
        String portfolioId = portfolio("node-value-absent");
        invalid(() -> client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATION"))));
    }

    @Test
    void updateAndDeleteRejectAValueOutsideTheModeledPattern() {
        String portfolioId = portfolio("node-value-update");
        invalid(() -> client.updatePortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-999999"))));
        invalid(() -> client.deletePortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-999999"))));
    }

    /** The model types the value as a string, so the digits of an account id sent as a JSON number are not one. */
    @Test
    void aValueSentAsAJsonNumberIsRejected() {
        String portfolioId = portfolio("node-value-number");
        for (String action : List.of("CreatePortfolioShare", "UpdatePortfolioShare", "DeletePortfolioShare")) {
            raw(action, "{\"PortfolioId\":\"" + portfolioId
                    + "\",\"OrganizationNode\":{\"Type\":\"ACCOUNT\",\"Value\":123456789012}}", 400);
        }
        assertTrue(client.describePortfolioShares(request -> request.portfolioId(portfolioId))
                .portfolioShareDetails().isEmpty());
    }

    /**
     * A share stored before the value was checked sits under a key the pattern refuses. Its delete has to
     * find it all the same, or the portfolio it belongs to can never be deleted.
     */
    @Test
    void aShareStoredUnderAnUnmodeledValueCanStillBeDeletedAndFreesItsPortfolio() {
        String portfolioId = portfolio("node-value-stored");
        ObjectNode share = JsonNodeFactory.instance.objectNode().put("PortfolioId", portfolioId)
                .put("PortfolioShareToken", "share-stored").put("Status", "COMPLETED");
        share.putObject("OrganizationNode").put("Type", "ORGANIZATIONAL_UNIT").put("Value", "ou-999999");
        stores.getLast().putForAccount(ACCOUNT, portfolioId + "|ORGANIZATIONAL_UNIT:ou-999999", share);
        assertEquals(List.of("ou-999999"), principals(
                client.describePortfolioShares(request -> request.portfolioId(portfolioId))));

        invalid(() -> client.deletePortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-888888"))));
        invalid(() -> client.updatePortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-999999"))));
        client.deletePortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-999999")));
        client.deletePortfolio(request -> request.id(portfolioId));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "123456789012",
        "o-abcdefghij",
        "ou-abcd-12345678",
        "arn:aws:organizations::111122223333:organization/o-abcdefghij",
        "arn:aws:organizations::111122223333:ou/o-abcdefghij/ou-abcd-12345678",
        "arn:aws-us-gov:organizations::111122223333:organization/o-abcdefghij",
        "arn:aws-cn:organizations::111122223333:ou/o-abcdefghij/ou-abcd-12345678"
    })
    void everyModeledFormIsSharedListedAndDeleted(String value) {
        String portfolioId = portfolio("node-value-forms");
        client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value(value)));
        assertEquals(List.of(value), principals(
                client.describePortfolioShares(request -> request.portfolioId(portfolioId))));
        client.deletePortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value(value)));
        assertTrue(client.describePortfolioShares(request -> request.portfolioId(portfolioId))
                .portfolioShareDetails().isEmpty());
    }

    /** The cursor is the share's type and value, so the longest value the pattern takes bounds the token. */
    @Test
    void theLongestAcceptedValueMintsATokenTheListingTakesBack() {
        String portfolioId = portfolio("node-value-token");
        client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value(LONGEST_UNIT_ARN)));
        client.createPortfolioShare(request -> request.portfolioId(portfolioId)
                .organizationNode(node -> node.type("ORGANIZATIONAL_UNIT").value("ou-zzzz-12345678")));

        DescribePortfolioSharesResponse first = client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).pageSize(1));
        assertEquals(List.of(LONGEST_UNIT_ARN), principals(first));
        assertNotNull(first.nextPageToken());
        assertTrue(first.nextPageToken().length() <= 2024);

        DescribePortfolioSharesResponse rest = client.describePortfolioShares(
                request -> request.portfolioId(portfolioId).pageSize(1).pageToken(first.nextPageToken()));
        assertEquals(List.of("ou-zzzz-12345678"), principals(rest));
        assertNull(rest.nextPageToken());
    }

    private String portfolio(String displayName) {
        return client.createPortfolio(request -> request.displayName(displayName).providerName("test"))
                .portfolioDetail().id();
    }

    private List<String> principals(DescribePortfolioSharesResponse response) {
        return response.portfolioShareDetails().stream().map(PortfolioShareDetail::principalId).toList();
    }
}
