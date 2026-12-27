package io.floci.aws.services.amplify;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CsvFields;
import io.floci.aws.services.amplify.AmplifyService.HostedApp;
import io.floci.aws.services.amplify.AmplifyVisits.Visited;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Writes the access logs of an app as a CSV file. Its columns are those of CloudFront's standard logs, whose Athena
 * table the Amplify Hosting User Guide has readers load the file with ("Analyzing access logs").
 */
@ApplicationScoped
public class AmplifyAccessLogs {

    private static final List<String> COLUMNS = List.of("date", "time", "x-edge-location", "sc-bytes", "c-ip",
            "cs-method", "cs(Host)", "cs-uri-stem", "sc-status", "cs(Referer)", "cs(User-Agent)", "cs-uri-query",
            "cs(Cookie)", "x-edge-result-type", "x-edge-request-id", "x-host-header", "cs-protocol", "cs-bytes",
            "time-taken", "x-forwarded-for", "ssl-protocol", "ssl-cipher", "x-edge-response-result-type",
            "cs-protocol-version", "fle-status", "fle-encrypted-fields", "c-port", "time-to-first-byte",
            "x-edge-detailed-result-type", "sc-content-type", "sc-content-len", "sc-range-start", "sc-range-end");
    /** What CloudFront writes for a field without a value. */
    private static final String NONE = "-";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    // Amplify Hosting User Guide, "Access logs": a request is limited to a two week period.
    private static final Duration LONGEST = Duration.ofDays(14);
    // No source gives how long the URL lasts; it is open for an hour, as those of a job's files are.
    private static final Duration URL_EXPIRY = Duration.ofHours(1);
    /** The end of the year 9999, the last a timestamp of the API can name. */
    private static final long MAX_EPOCH_SECONDS = 253_402_300_799L;

    private final AmplifyService amplify;
    private final AmplifyVisits visits;
    private final AmplifyJobStore store;
    private final PreSignedUrlGenerator urls;
    private final Clock clock;
    private final String baseUrl;

    @Inject
    public AmplifyAccessLogs(AmplifyService amplify, AmplifyVisits visits, AmplifyJobStore store,
                             PreSignedUrlGenerator urls, EmulatorConfig config) {
        // The clock the visits are recorded by, which the injected one need not be.
        this(amplify, visits, store, urls, Clock.systemUTC(), config.effectiveBaseUrl());
    }

    AmplifyAccessLogs(AmplifyService amplify, AmplifyVisits visits, AmplifyJobStore store, PreSignedUrlGenerator urls,
                      Clock clock, String baseUrl) {
        this.amplify = amplify;
        this.visits = visits;
        this.store = store;
        this.urls = urls;
        this.clock = clock;
        this.baseUrl = baseUrl;
    }

    /** Writes the logs of a domain for a range of time, and returns the presigned URL of the file. */
    public String generate(String appId, JsonNode body, String region) {
        AmplifyRequestShapes.check("GenerateAccessLogs", List.of("appId", "domainName"),
                AmplifyService.identified(body).put("appId", appId));
        App app = amplify.requireApp(appId, region);
        Optional<String> label = label(app, body.path("domainName").stringValue(""));
        Instant end = time(body, "endTime", clock.instant());
        Instant start = time(body, "startTime", end.minus(LONGEST));
        if (start.isAfter(end)) {
            throw badRequest("The startTime must not be after the endTime.");
        }
        if (Duration.between(start, end).compareTo(LONGEST) > 0) {
            throw badRequest("The time range of access logs is limited to two weeks.");
        }
        String csv = Stream.concat(Stream.of(COLUMNS), visits.between(app, label, start, end).stream()
                        .map(AmplifyAccessLogs::fields))
                .map(line -> line.stream().map(CsvFields::escape).collect(Collectors.joining(",")))
                .collect(Collectors.joining("\n", "", "\n"));
        AmplifyJobStore.StoredFile file;
        synchronized (amplify.lock(region)) {
            // DeleteApp deletes the files under this lock, so none is written for an app that is gone.
            amplify.requireApp(appId, region);
            file = store.storeAccessLogs(region, appId, csv.getBytes(StandardCharsets.UTF_8));
        }
        return urls.generatePresignedUrl(baseUrl, file.bucket(), file.key(), "GET", (int) URL_EXPIRY.toSeconds(),
                region);
    }

    /** The label of the branch whose host {@code domain} is, or empty for the app's default domain. */
    private Optional<String> label(App app, String domain) {
        String host = domain.endsWith(".") ? domain.substring(0, domain.length() - 1) : domain;
        if (host.equalsIgnoreCase(app.getDefaultDomain())) {
            return Optional.empty();
        }
        return Optional.of(amplify.hostedApp(host)
                .filter(hosted -> hosted.app().getAppArn().equals(app.getAppArn()))
                .filter(hosted -> amplify.hostedBranch(hosted).isPresent())
                .map(HostedApp::label)
                .orElseThrow(() -> new AwsException("NotFoundException", "Domain " + domain + " not found.", 404)));
    }

    private static List<String> fields(Visited visited) {
        // Nothing is cached, so every answer that is no error is a miss.
        String result = visited.status() >= 400 ? "Error" : "Miss";
        String seconds = String.format(Locale.ROOT, "%.3f", visited.seconds());
        String bytes = String.valueOf(visited.bytes());
        return List.of(DATE.format(visited.at()), TIME.format(visited.at()), NONE, bytes, visited.clientIp(),
                visited.method(), visited.host(), visited.path(), String.valueOf(visited.status()),
                orNone(visited.referer()), orNone(visited.userAgent()), orNone(visited.query()), NONE, result,
                visited.requestId(), visited.host(), visited.scheme(), NONE, seconds, orNone(visited.forwardedFor()),
                NONE, NONE, result, visited.httpVersion(), NONE, NONE, String.valueOf(visited.clientPort()), seconds,
                result, orNone(visited.contentType()), bytes, NONE, NONE);
    }

    private static String orNone(String value) {
        return value == null || value.isEmpty() ? NONE : value;
    }

    private static Instant time(JsonNode body, String member, Instant otherwise) {
        JsonNode time = body.path(member);
        if (time.isMissingNode() || time.isNull()) {
            return otherwise;
        }
        if (!time.isNumber() || !(Math.abs(time.doubleValue()) <= MAX_EPOCH_SECONDS)) {
            throw badRequest("The " + member + " must be a timestamp in seconds.");
        }
        return Instant.ofEpochMilli(Math.round(time.doubleValue() * 1000));
    }

    private static AwsException badRequest(String message) {
        return new AwsException(AmplifyRequestShapes.BAD_REQUEST, message, 400);
    }
}
