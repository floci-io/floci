package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerRequests.Account;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * How Cloud Control reports a resource handler's call that was refused, as AWS's emulator of Cloud Control API words
 * it: the sentence a handler states about the call it was making, the sentence a read handler states about a denied
 * call and the envelope a synchronous refusal carries a handler's verdict in, the rendering of the SDK client a
 * handler relays a refusal of, and the handler error code, error and status each path reports a denied call under;
 * and, as AWS's evaluation suite records it, the refusal of a role CloudFormation cannot assume.
 *
 * <p>Every sentence is the {@code refusals} of the vendored {@code aws/cloudcontrol-handler-requests.json}, generated
 * by {@code tools/aws/regen_cloudcontrol_handler_requests.py} from what
 * {@code tools/aws/fetch_cloudcontrol_handler_calls.py} reads of the emulator and the suite, each place named as its
 * source names it. A missing or malformed file is a build defect, so loading fails.
 */
public final class CloudControlHandlerRefusals {

    private record Wording(String downstreamFailure, String deniedCall, String handlerFailure, String relayed,
                           int deniedCallStatus, int relayedAttempts, String createCode, String failedCallCode,
                           String readCode, String readError, int readStatus, String listingCode, String listingError,
                           int listingStatus, boolean mintedSession, Unassumable unassumableRole) {
    }

    private record Unassumable(String error, int status, String message) {
    }

    private static final class Holder {
        static final Wording WORDING = VendoredResources.read(CloudControlHandlerRequests.RESOURCE_NAME,
                "Cloud Control handler refusals", CloudControlHandlerRefusals::vendored);
    }

    private CloudControlHandlerRefusals() {
    }

    /** The handler error code a create's denied call fails its request under. */
    static String createCode() {
        return Holder.WORDING.createCode();
    }

    /** The handler error code a denied call fails its request under on every path but a create's. */
    static String failedCallCode() {
        return Holder.WORDING.failedCallCode();
    }

    /** The sentence a handler states about the call {@code call}, as {@code <namespace>:<Operation>}, that failed. */
    static String failedCall(String call) {
        return worded(Holder.WORDING.downstreamFailure(), Map.of("operation", call.substring(call.indexOf(':') + 1)));
    }

    /**
     * What a create reports its handler's denied call {@code call} with: the called service's refusal {@code reason}
     * in the rendering of the SDK client {@code client} the handler relays, or, where it relays none, the handler's own
     * sentence about the call.
     */
    static String deniedCreate(String call, String client, String reason) {
        Wording wording = Holder.WORDING;
        if (client == null) {
            return failedCall(call);
        }
        return relayed(reason, client, wording.deniedCallStatus());
    }

    /**
     * What a read of {@code typeName} answers its handler's denied call {@code call} with: the handler's sentence about
     * the call, in the envelope of a synchronous handler verdict, under the read's handler error code, error and
     * status.
     */
    static AwsException deniedRead(String typeName, String call) {
        Wording wording = Holder.WORDING;
        return new AwsException(wording.readError(), verdict(typeName,
                worded(wording.deniedCall(), Map.of("call", call)), wording.readCode()), wording.readStatus());
    }

    /**
     * What a listing of {@code typeName} answers its handler's denied call {@code call} with: the called service's
     * refusal {@code reason} in the account {@code account} the handler gives of it, or, where it gives none, the
     * handler's own sentence about the call, in the envelope of a synchronous handler verdict, under the listing's
     * handler error code, error and status.
     */
    static AwsException deniedListing(String typeName, String call, Account account, String reason) {
        Wording wording = Holder.WORDING;
        String detail = account == null ? failedCall(call) : relayed(reason, account.client(), account.status());
        return new AwsException(wording.listingError(), verdict(typeName, detail, wording.listingCode()),
                wording.listingStatus());
    }

    /** What a request on the {@code typeName} resource {@code identifier}, which does not exist, is refused with. */
    static AwsException notFound(String typeName, String identifier) {
        return new AwsException("ResourceNotFoundException", verdict(typeName, "Resource of type '" + typeName
                + "' with identifier '" + identifier + "' was not found.", "NotFound"), 400);
    }

    /**
     * The name of the session a request's role makes its handler's calls under, minted for the request as its token
     * is, or empty where the emulator names none.
     */
    static Optional<String> sessionName() {
        return Holder.WORDING.mintedSession() ? Optional.of(UUID.randomUUID().toString()) : Optional.empty();
    }

    /** What a request naming the role {@code roleArn}, which CloudFormation cannot assume, is refused with. */
    static AwsException unassumableRole(String roleArn) {
        Unassumable refusal = Holder.WORDING.unassumableRole();
        return new AwsException(refusal.error(), worded(refusal.message(), Map.of("role_ARN", roleArn)),
                refusal.status());
    }

    private static String relayed(String reason, String client, int status) {
        return worded(Holder.WORDING.relayed(), Map.of("reason", reason, "service", client,
                "status", Integer.toString(status), "request_id", UUID.randomUUID().toString(),
                "attempts", Integer.toString(Holder.WORDING.relayedAttempts())));
    }

    private static String verdict(String typeName, String detail, String handlerErrorCode) {
        return worded(Holder.WORDING.handlerFailure(), Map.of("type_name", typeName, "detail", detail,
                "handler_error_code", handlerErrorCode, "request_token", UUID.randomUUID().toString()));
    }

    static Wording vendored(InputStream in) {
        JsonNode refusals = JacksonConfig.jsonMapper().readTree(in).path("refusals");
        JsonNode unassumable = refusals.path("unassumableRole");
        return new Wording(text(refusals, "downstreamFailure"), text(refusals, "deniedCall"),
                text(refusals, "handlerFailure"), text(refusals, "relayed"), number(refusals, "deniedCallStatus"),
                number(refusals, "relayedAttempts"), text(refusals, "createCode"), text(refusals, "failedCallCode"),
                text(refusals, "readCode"), text(refusals, "readError"), number(refusals, "readStatus"),
                text(refusals, "listingCode"), text(refusals, "listingError"), number(refusals, "listingStatus"),
                flag(refusals, "mintedSession"), new Unassumable(text(unassumable, "error"), number(unassumable, "status"),
                        text(unassumable, "message")));
    }

    private static String worded(String template, Map<String, String> values) {
        return VendoredResources.worded(CloudControlHandlerRequests.RESOURCE_NAME, template, values);
    }

    private static String text(JsonNode refusals, String field) {
        return VendoredResources.text(CloudControlHandlerRequests.RESOURCE_NAME, refusals, field);
    }

    private static boolean flag(JsonNode refusals, String field) {
        return VendoredResources.flag(CloudControlHandlerRequests.RESOURCE_NAME, refusals, field);
    }

    private static int number(JsonNode refusals, String field) {
        return VendoredResources.number(CloudControlHandlerRequests.RESOURCE_NAME, refusals, field);
    }
}
