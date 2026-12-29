package io.floci.aws.services.amplifygen3;

import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplify.SiteServerProxy.Reply;
import io.floci.aws.services.amplify.SiteServerProxy.Unreachable;
import io.floci.aws.services.amplifygen3.Gen3PostgRest.Api;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Passes the requests for {@code /rest} on to the PostgREST of the branch, and answers in Amplify's words where they
 * are not PostgREST's (Amplify User Guide, "Data API errors").
 */
@ApplicationScoped
public class Gen3DataApi {

    /** The claims of a request that is signed, and so not of a user. */
    static final JsonNode SERVICE = AmplifyGen3Service.object().put("role", "service_role");

    private static final Logger LOG = Logger.getLogger(Gen3DataApi.class);
    /** Not PostgREST's to see, or, as {@code Range}, not used by Amplify. PostgREST would answer CORS on its own. */
    private static final Set<String> KEPT_BACK =
            Set.of("apikey", "authorization", "cookie", "origin", "range", "range-unit");
    /** The SQLSTATEs of a unique key, a foreign key and an exclusion constraint. */
    private static final Set<String> CONFLICTS = Set.of("23505", "23503", "23P01");
    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    private static final String DEADLOCK = "40P01";
    /** PostgREST's codes for a database it cannot reach, or whose schema it could not read yet. */
    private static final Set<String> NO_DATABASE = Set.of("PGRST000", "PGRST001", "PGRST002");

    private final Gen3Databases databases;
    private final Gen3BranchStore branches;
    private final SiteServerProxy proxy;
    private final ObjectMapper mapper;

    @Inject
    public Gen3DataApi(Gen3Databases databases, Gen3BranchStore branches, SiteServerProxy proxy, ObjectMapper mapper) {
        this.databases = databases;
        this.branches = branches;
        this.proxy = proxy;
        this.mapper = mapper;
    }

    /** What PostgREST answered, with the body read when it is an error, and that as JSON when it is some. */
    private record Answered(Reply reply, byte[] error, JsonNode problem) {

        String code() {
            return problem == null ? "" : problem.path("code").asString("");
        }
    }

    /**
     * Blocks while the database and the PostgREST of the branch start.
     *
     * @param call   the request, with the path after {@code /rest}
     * @param body   its whole body, or null for none
     * @param claims what it runs as: the claims of a user's token, {@link #SERVICE}, or null for {@code anon}
     */
    Response.ResponseBuilder answer(Gen3Branch branch, Call call, byte[] body, JsonNode claims) {
        Response.ResponseBuilder refusal = refusal(call);
        if (refusal != null) {
            return refusal;
        }
        BooleanSupplier wanted = () -> branches.inAnyAccount(branch.id()).isPresent();
        try {
            return response(ask(branch, wanted, call, body, claims), claims == SERVICE);
        } catch (SocketTimeoutException e) {
            LOG.warnv("The Data API of {0} did not answer in time", branch.arn());
            return error(504, "GATEWAY_TIMEOUT", "The backend did not answer in time.");
        } catch (IOException | SQLException | RuntimeException e) {
            LOG.warnv(e, "The Data API of {0} is not available", branch.arn());
            return error(503, "DB_UNAVAILABLE", "The database is not available.").header(HttpHeaders.RETRY_AFTER, 1);
        }
    }

    private static Response.ResponseBuilder refusal(Call call) {
        for (Map.Entry<String, String> header : call.headers()) {
            if (!header.getKey().equalsIgnoreCase("prefer")) {
                continue;
            }
            if (!header.getValue().chars().allMatch(character -> character >= ' ' && character <= '~')) {
                return error(400, "PREFER_NOT_ASCII", "The Prefer header can only have visible ASCII characters.");
            }
            for (String preference : header.getValue().split(",")) {
                String wanted = preference.strip().toLowerCase(Locale.ROOT);
                if (wanted.equals("count=planned") || wanted.equals("count=estimated")) {
                    return error(400, "COUNT_NOT_SUPPORTED", "Only an exact count is supported. Use count=exact.");
                }
            }
        }
        return null;
    }

    /** Asks again after a start when PostgREST, or its database, has stopped. Neither has run the request then. */
    private Answered ask(Gen3Branch branch, BooleanSupplier wanted, Call call, byte[] body, JsonNode claims)
            throws IOException, SQLException {
        Api api = databases.api(branch, wanted);
        Answered answered;
        try {
            answered = send(api, call, body, claims);
            if (!NO_DATABASE.contains(answered.code())) {
                return answered;
            }
        } catch (Unreachable e) {
            answered = null;
        }
        Api revived = databases.revived(branch, api, wanted);
        return answered != null && revived == api ? answered : send(revived, call, body, claims);
    }

    private Answered send(Api api, Call call, byte[] body, JsonNode claims) throws IOException {
        List<Map.Entry<String, String>> headers = new ArrayList<>(call.headers());
        headers.removeIf(header -> KEPT_BACK.contains(header.getKey().toLowerCase(Locale.ROOT)));
        if (claims != null) {
            headers.add(Map.entry(HttpHeaders.AUTHORIZATION, "Bearer " + api.token(claims)));
        }
        Reply reply = proxy.send(api.endpoint(), new Call(call.method(), call.host(), call.uri(), headers,
                body == null ? null : new ByteArrayInputStream(body), body == null ? -1 : body.length,
                call.timeout()));
        if (reply.status() < 400 || reply.body() == null) {
            return new Answered(reply, null, null);
        }
        try (reply) {
            byte[] error = reply.body().readAllBytes();
            return new Answered(reply, error, json(error));
        }
    }

    private JsonNode json(byte[] error) {
        try {
            return mapper.readTree(error);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static Response.ResponseBuilder response(Answered answered, boolean service) throws IOException {
        Reply reply = answered.reply();
        if (answered.error() == null) {
            return reply.toResponse();
        }
        String code = answered.code();
        // Only service_role may learn which constraint it was. The status of PostgREST is in more than the body.
        if (!service && (CONFLICTS.contains(code) || INSUFFICIENT_PRIVILEGE.equals(code)
                && answered.problem().path("message").asString("").contains("row-level security policy"))) {
            return error(409, "WRITE_CONFLICT", "The write conflicts with a constraint or a policy of the table.");
        }
        Response.ResponseBuilder response = new Reply(reply.status(), reply.headers(), answered.error().length, null,
                reply.exchange()).toResponse().entity(answered.error());
        if (DEADLOCK.equals(code)) {
            response.status(503).header(HttpHeaders.RETRY_AFTER, null).header(HttpHeaders.RETRY_AFTER, 1);
        } else if (NO_DATABASE.contains(code)) {
            response.header(HttpHeaders.RETRY_AFTER, null).header(HttpHeaders.RETRY_AFTER, 1);
        }
        return response;
    }

    /** An error in the form of PostgREST's. AWS documents the codes, and of the messages only those of a credential. */
    static Response.ResponseBuilder error(int status, String code, String message) {
        ObjectNode body = AmplifyGen3Service.object().put("code", code).put("message", message);
        body.putNull("details");
        body.putNull("hint");
        return Response.status(status).type(MediaType.APPLICATION_JSON_TYPE).entity(body.toString());
    }

    static Response.ResponseBuilder notFound(String path) {
        return error(404, "NOT_FOUND", "The backend has nothing at " + path + ".");
    }
}
