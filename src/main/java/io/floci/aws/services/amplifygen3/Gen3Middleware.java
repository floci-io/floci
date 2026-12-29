package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.vertx.core.MultiMap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a middleware decided about a request, which its answer has in headers. The headers are those of the emulator AWS
 * publishes with its adapters.
 *
 * @param answers whether the middleware's own answer is the visitor's
 * @param uri     the path and query to go on with, or null for the request's own
 * @param method  the method to go on with, or null for the request's own
 */
record Gen3Middleware(boolean answers, String uri, String method, List<Change> request, List<Change> response) {

    /** Passes a request on as it came. */
    static final Gen3Middleware NONE = new Gen3Middleware(false, null, null, List.of(), List.of());

    private static final String PREFIX = "x-amplify-middleware-";
    private static final Pattern CHANGE = Pattern.compile(PREFIX
            + "(req|res)-(\\d{1,9})-header-(set|append|remove)-(.+)");

    /** @param value null when the header is removed */
    record Change(int number, String name, String value) {
    }

    static Gen3Middleware of(Reply reply) {
        String result = null;
        String uri = null;
        String method = null;
        List<Change> request = new ArrayList<>();
        List<Change> response = new ArrayList<>();
        for (Map.Entry<String, String> header : reply.headers()) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            Matcher change = CHANGE.matcher(name);
            if (change.matches()) {
                // AWS's emulator takes "append" as "set": only a cookie of the answer comes beside those there.
                (change.group(1).equals("req") ? request : response).add(new Change(Integer.parseInt(change.group(2)),
                        change.group(4),
                        change.group(3).equals("remove") ? null : header.getValue()));
            } else if (name.equals(PREFIX + "result")) {
                result = header.getValue();
            } else if (name.equals(PREFIX + "req-uri")) {
                uri = header.getValue();
            } else if (name.equals(PREFIX + "req-method")) {
                method = header.getValue();
            }
        }
        if (!"modifiedRequest".equals(result)) {
            return "earlyResponse".equals(result) ? new Gen3Middleware(true, null, null, List.of(), List.of()) : NONE;
        }
        request.sort(Comparator.comparingInt(Change::number));
        response.sort(Comparator.comparingInt(Change::number));
        return new Gen3Middleware(false, uri, method, request, response);
    }

    static boolean isOwn(String header) {
        return header.toLowerCase(Locale.ROOT).startsWith(PREFIX);
    }

    /** The headers of a request after the changes, each of which takes the place of the header it names. */
    List<Map.Entry<String, String>> changed(List<Map.Entry<String, String>> headers) {
        MultiMap changed = MultiMap.caseInsensitiveMultiMap();
        headers.forEach(header -> changed.add(header.getKey(), header.getValue()));
        for (Change change : request) {
            changed.remove(change.name());
            if (change.value() != null) {
                changed.add(change.name(), change.value());
            }
        }
        return changed.entries();
    }
}
