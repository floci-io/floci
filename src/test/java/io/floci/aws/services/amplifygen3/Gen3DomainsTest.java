package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.amplify.model.DomainAssociation;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.Gen3Site.Redirect;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class Gen3DomainsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String ALIAS = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/production"
            + "/alias/production";
    private static final String TO_ALIAS = "{\"alias\":{\"AliasArn\":\"" + ALIAS + "\"}}";
    private static final String REDIRECT = "{\"redirect\":{\"TargetUrl\":\"%s\",\"StatusCode\":\"HTTP_%d\"}}";
    private static final String WWW = "www.site.test";
    private static final int NEVER = -1;

    private final MutableClock clock = new MutableClock();
    private AmplifyGen3TestService services;
    private Gen3Domains domains;

    @BeforeEach
    void createTheApp() {
        waiting(NEVER);
    }

    /** Starts over with the wait for records Floci cannot see at {@code seconds}. */
    private void waiting(int seconds) {
        services = AmplifyGen3TestService.create(ACCOUNT, REGION, mock(CloudWatchLogsService.class), clock, seconds);
        domains = services.domains();
        app("shop");
        services.deployments().putAlias(new Gen3Alias(ACCOUNT, REGION, "shop", "production", "production", ALIAS,
                "shop.amplify.app", "d1", "ALL_AT_ONCE", null, 0, 0, null));
    }

    @Test
    void amplifyWritesTheRecordsOfARoute53Domain() {
        String zone = zone("site.test");

        Gen3Domain created = create(WWW, "ROUTE_53", TO_ALIAS);

        assertEquals("CREATING", created.status());
        assertEquals("arn:aws:amplifygen3:us-east-1:000000000000:app/shop/domain/www.site.test", created.arn());
        assertEquals(List.of("CNAME _abc.www.site.test.", "CNAME www.site.test."), names(zone));
        assertEquals("ACTIVE", status(WWW));
        assertEquals(ALIAS, hosted(WWW).alias().arn());

        domains.delete("shop", WWW, REGION);

        assertEquals(List.of("CNAME _abc.www.site.test."), names(zone));
        assertTrue(services.store().serving(WWW).isEmpty());
        assertEquals("ResourceNotFoundException", refused(() -> domains.get("shop", WWW, REGION)));
    }

    @Test
    void zonesOwnNameHasAnAliasRecord() {
        String zone = zone("site.test");

        create("site.test", "ROUTE_53", TO_ALIAS);

        assertEquals(List.of("A site.test.", "CNAME _abc.site.test."), names(zone));
        assertEquals("ACTIVE", status("site.test"));
    }

    @Test
    void recordAmplifyDidNotCreateFailsTheDomainAndStays() {
        String zone = zone("site.test");
        record(zone, "CNAME", WWW, "shop.amplify.app.");

        create(WWW, "ROUTE_53", TO_ALIAS);

        Gen3Domain failed = domains.get("shop", WWW, REGION);
        assertEquals("CREATE_FAILED", failed.status());
        assertNull(failed.failure().code());
        assertTrue(failed.issued());
        domains.delete("shop", WWW, REGION);
        assertEquals(List.of("CNAME _abc.www.site.test.", "CNAME www.site.test."), names(zone));
    }

    @Test
    void updateWritesTheRecordsOfAFailedDomainOnceTheNameIsFree() {
        String zone = zone("site.test");
        record(zone, "CNAME", WWW, "old.test.");
        create(WWW, "ROUTE_53", TO_ALIAS);
        assertEquals("CREATE_FAILED", status(WWW));

        change(zone, "DELETE", "CNAME", WWW, "old.test.");
        domains.update("shop", WWW, json("{}"), REGION);

        assertEquals("ACTIVE", status(WWW));
        domains.delete("shop", WWW, REGION);
        assertEquals(List.of("CNAME _abc.www.site.test."), names(zone));
    }

    @Test
    void domainWithoutAPublicZoneIsRefusedForRoute53() {
        assertEquals("ValidationException", refused(() -> create(WWW, "ROUTE_53", TO_ALIAS)));
    }

    @Test
    void manualDomainWaitsForTheRecordsOfItsOwner() {
        String zone = zone("site.test");
        create(WWW, "MANUAL", TO_ALIAS);
        assertEquals("PENDING_CERTIFICATE_VALIDATION", status(WWW));

        record(zone, "CNAME", "_abc.www.site.test", "_def.acm-validations.aws.");
        assertEquals("PENDING_DNS_VALIDATION", status(WWW));
        assertTrue(services.store().serving(WWW).isEmpty());

        record(zone, "CNAME", WWW, "shop.amplify.app.");
        assertEquals("ACTIVE", status(WWW));
        assertTrue(services.store().serving(WWW).isPresent());
    }

    @Test
    void waitingFailsAfter72HoursAndAnUpdateStartsItAgain() {
        create(WWW, "MANUAL", TO_ALIAS);
        clock.advance(Duration.ofHours(72).minusSeconds(1));
        assertEquals("PENDING_CERTIFICATE_VALIDATION", status(WWW));
        clock.advance(Duration.ofSeconds(1));

        Gen3Domain failed = domains.get("shop", WWW, REGION);
        assertEquals("CREATE_FAILED", failed.status());
        assertEquals("CERTIFICATE_VALIDATION_TIMEOUT", failed.failure().code());

        domains.update("shop", WWW, json("{\"Routing\":" + TO_ALIAS + "}"), REGION);
        assertEquals("PENDING_CERTIFICATE_VALIDATION", status(WWW));
    }

    @Test
    void recordsFlociCannotSeeAreThereAfterTheWait() {
        waiting(60);
        create(WWW, "MANUAL", TO_ALIAS);
        assertEquals("PENDING_CERTIFICATE_VALIDATION", status(WWW));

        clock.advance(Duration.ofSeconds(60));

        assertEquals("ACTIVE", status(WWW));
    }

    @Test
    void waitLongerThanTheTimeoutFailsHoweverLateItIsRead() {
        waiting((int) Duration.ofHours(73).toSeconds());
        create(WWW, "NS_DELEGATION", TO_ALIAS);

        clock.advance(Duration.ofHours(100));

        assertEquals("NS_DELEGATION_TIMEOUT", domains.get("shop", WWW, REGION).failure().code());
    }

    @Test
    void delegatedDomainWaitsForItsNameServersInTheZoneAbove() {
        String parent = zone("site.test");
        Gen3Domain created = create(WWW, "NS_DELEGATION", TO_ALIAS);
        assertEquals(4, created.zone().nameServers().size());
        assertTrue(created.root());
        assertEquals("PENDING_NS_DELEGATION", status(WWW));

        record(parent, "NS", WWW, "ns.elsewhere.test.");
        assertEquals("PENDING_NS_DELEGATION", status(WWW));
        change(parent, "UPSERT", "NS", WWW, created.zone().nameServers().toArray(String[]::new));
        assertEquals("ACTIVE", status(WWW));
        assertEquals(List.of("A www.site.test.", "CNAME _abc.www.site.test."), names(created.zone().id()));

        domains.delete("shop", WWW, REGION);
        assertEquals(created.zone().id(), create(WWW, "NS_DELEGATION", TO_ALIAS).zone().id());
    }

    @Test
    void caaRecordsHaveToAllowAmazon() {
        String zone = zone("site.test");
        record(zone, "CAA", "site.test", "0 issue \"other.test\"");
        create(WWW, "ROUTE_53", TO_ALIAS);
        assertEquals("CAA_RECORD_BLOCKED", domains.get("shop", WWW, REGION).failure().code());

        // One for wildcards does not matter, as a domain has none.
        change(zone, "UPSERT", "CAA", "site.test", "0 issue \"amazon.com\"", "0 issuewild \"other.test\"");
        domains.update("shop", WWW, json("{}"), REGION);

        assertEquals("ACTIVE", status(WWW));
        assertEquals("CERTIFICATE_ISSUANCE_FAILED", failureOfReviewed());
    }

    /** ACM holds the name back for a review, so there is no record to validate it by. */
    private String failureOfReviewed() {
        assertNull(create("www.example.com", "MANUAL", TO_ALIAS).validation());
        return domains.get("shop", "www.example.com", REGION).failure().code();
    }

    @Test
    void domainInUseElsewhereNeedsProofOfItsOwner() {
        String zone = zone("site.test");
        services.stored().putForAccount(OTHER_ACCOUNT, REGION + "/other/" + WWW, elsewhere());

        Gen3Domain created = create(WWW, "MANUAL", TO_ALIAS);
        assertNotNull(created.challenge());
        record(zone, "CNAME", "_abc.www.site.test", "_def.acm-validations.aws.");
        record(zone, "CNAME", WWW, "shop.amplify.app.");
        assertEquals("PENDING_OWNERSHIP_VALIDATION", status(WWW));

        record(zone, "TXT", "_amplify-challenge.www.site.test", '"' + created.challenge() + '"');
        assertEquals("ACTIVE", status(WWW));
        assertEquals("shop", services.store().serving(WWW).orElseThrow().appName());
    }

    @Test
    void waitIsNoProofOfTheOwnerOfADomainInUseElsewhere() {
        waiting(0);
        services.stored().putForAccount(OTHER_ACCOUNT, REGION + "/other/" + WWW, elsewhere());

        create(WWW, "MANUAL", TO_ALIAS);

        assertEquals("PENDING_OWNERSHIP_VALIDATION", status(WWW));
        assertEquals("other", services.store().serving(WWW).orElseThrow().appName());
        clock.advance(Duration.ofHours(72));
        assertEquals("OWNERSHIP_VALIDATION_TIMEOUT", domains.get("shop", WWW, REGION).failure().code());
    }

    @Test
    void refusalOfAcmLeavesNoHostedZone() {
        when(services.acm().dnsValidationRecord(WWW)).thenThrow(new AwsException("ValidationException", "no", 400));

        assertEquals("ValidationException", refused(() -> create(WWW, "NS_DELEGATION", TO_ALIAS)));
    }

    @Test
    void accountsOwnDomainHasToBeRemovedFirst() {
        app("blog");
        create(WWW, "MANUAL", TO_ALIAS);
        String redirect = REDIRECT.formatted("https://site.test", 301);
        assertEquals("ConflictException", refused(() -> create("blog", WWW, "MANUAL", redirect)));

        when(services.hosting().ofHost("a.site.test")).thenReturn(List.of(new DomainAssociation(ACCOUNT, REGION, "d1",
                "arn", "site.test", false, null, null, null, null, null, "target", List.of(), List.of(), 0, false,
                null)));
        assertEquals("ConflictException", refused(() -> create("a.site.test", "MANUAL", TO_ALIAS)));
    }

    @Test
    void redirectsKeepThePathForATargetThatIsAHost() {
        waiting(0);
        create("site.test", "MANUAL", REDIRECT.formatted("https://www.site.test/", 308));
        assertEquals("ACTIVE", status("site.test"));

        Redirect redirect = hosted("site.test").redirect();

        assertEquals(308, redirect.status());
        assertEquals("https://www.site.test/a%20b?c=d", redirect.location("/a%20b", "c=d"));
        assertEquals("https://www.site.test/", redirect.location("/", null));
        assertEquals("https://www.site.test/new", new Redirect(301, "https://www.site.test/new").location("/a", "b"));
        for (String target : List.of("https://SITE.test/x", "https://site.test:443", "https:///x")) {
            assertEquals("ValidationException", refused(() -> domains.update("shop", "site.test",
                    json("{\"Routing\":" + REDIRECT.formatted(target, 301) + "}"), REGION)), target);
        }
    }

    @Test
    void routingNeedsAnAliasOfTheApp() {
        app("blog");
        assertEquals("ResourceNotFoundException", refused(() -> create("blog", WWW, "MANUAL", TO_ALIAS)));
        assertEquals("ResourceNotFoundException", refused(() -> create(WWW, "MANUAL",
                TO_ALIAS.replace("alias/production", "alias/other"))));
    }

    @Test
    void aliasThatIsGoneFailsAWaitingDomainAndLeavesAnActiveOneEmpty() {
        waiting(60);
        create(WWW, "MANUAL", TO_ALIAS);
        clock.advance(Duration.ofSeconds(60));
        assertEquals("ACTIVE", status(WWW));
        create("late.site.test", "MANUAL", TO_ALIAS);
        services.deployments().deleteAlias(services.deployments().aliasOfArn(ALIAS).orElseThrow());
        clock.advance(Duration.ofSeconds(60));

        assertEquals("ALIAS_NOT_FOUND", domains.get("shop", "late.site.test", REGION).failure().code());
        assertEquals("ACTIVE", status(WWW));
        assertEquals(new Hosted(null, null, null), hosted(WWW));
    }

    @Test
    void appHasUpTo100DomainsWhichGoWithIt() {
        String zone = zone("site.test");
        for (int i = 0; i < 100; i++) {
            create("d" + i + ".site.test", i == 0 ? "ROUTE_53" : "MANUAL", TO_ALIAS);
        }
        assertEquals("ServiceQuotaExceededException", refused(() -> create(WWW, "MANUAL", TO_ALIAS)));
        PaginatedResult<Gen3Domain> page = domains.list("shop", null, null, REGION);
        assertEquals(50, page.items().size());
        assertEquals(50, domains.list(50, page.nextToken(), REGION).items().size());

        services.gen3().deleteApp("shop", REGION);

        assertEquals(List.of("CNAME _abc.d0.site.test."), names(zone));
        assertTrue(domains.list(null, null, REGION).items().isEmpty());
    }

    @Test
    void domainHasTags() {
        Gen3Domain created = create(WWW, "MANUAL", TO_ALIAS);
        services.gen3().tagResource(REGION, created.arn(), Map.of("a", "1", "b", "2"));
        services.gen3().untagResource(REGION, created.arn(), List.of("a"));
        assertEquals(Map.of("b", "2"), services.gen3().listTags(REGION, created.arn()));
        assertFalse(services.gen3().getApp("shop", REGION).tags().containsKey("b"));
    }

    // --------------------------------------------------------------- helpers

    private void app(String name) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":"
                + "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/site\"}}";
        services.gen3().createApp(json("{\"AppName\":\"" + name + "\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
    }

    private Gen3Domain create(String name, String management, String routing) {
        return create("shop", name, management, routing);
    }

    private Gen3Domain create(String app, String name, String management, String routing) {
        return domains.create(app, json("{\"DomainName\":\"" + name + "\",\"DnsManagementType\":\"" + management
                + "\",\"Routing\":" + routing + "}"), REGION);
    }

    /** Another account's domain, which its records do not lead to. */
    private static Gen3Domain elsewhere() {
        return new Gen3Domain(OTHER_ACCOUNT, REGION, "other", WWW, "arn:aws:amplifygen3:us-east-1:" + OTHER_ACCOUNT
                + ":app/other/domain/" + WWW, "MANUAL", new Gen3Domain.Routing(null, "https://other.test", 301),
                "other.amplify.app", false, null, null, null, Gen3Domain.ACTIVE, true, null, 0, 0, 0, Map.of());
    }

    private String status(String name) {
        return domains.get("shop", name, REGION).status();
    }

    private Hosted hosted(String host) {
        Gen3Site site = new Gen3Site(services.gen3(), null, services.deployments(), services.store(), null, () -> 0);
        return site.hosted(host + ":4566").orElseThrow();
    }

    private String zone(String name) {
        HostedZone zone = services.route53().createHostedZone(name, name, null, null).zone();
        return zone.getId();
    }

    private void record(String zone, String type, String name, String... values) {
        change(zone, "CREATE", type, name, values);
    }

    private void change(String zone, String action, String type, String name, String... values) {
        ResourceRecordSet record = new ResourceRecordSet();
        record.setName(name);
        record.setType(type);
        record.setTtl(60L);
        record.setRecords(Arrays.stream(values).map(ResourceRecord::new).toList());
        services.route53().changeResourceRecordSets(zone, List.of(Map.of("action", action, "rrs", record)), null);
    }

    /** What the zone has besides the records every zone starts with. */
    private List<String> names(String zone) {
        return services.route53().listResourceRecordSets(zone, null, null, Integer.MAX_VALUE).stream()
                .map(record -> record.getType() + " " + record.getName())
                .filter(name -> !name.startsWith("NS ") && !name.startsWith("SOA ")).sorted().toList();
    }

    /** The error of {@code call}, which must leave the domains and the hosted zones as they are. */
    private String refused(Executable call) {
        List<Object> before = state();
        String code = assertThrows(AwsException.class, call).getErrorCode();
        assertEquals(before, state());
        return code;
    }

    private List<Object> state() {
        List<Object> state = new ArrayList<>(services.stored().scanAllAccounts());
        for (HostedZone zone : services.route53().listHostedZones(null, Integer.MAX_VALUE)) {
            state.add(zone.getId());
            state.add(names(zone.getId()));
        }
        return state;
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
