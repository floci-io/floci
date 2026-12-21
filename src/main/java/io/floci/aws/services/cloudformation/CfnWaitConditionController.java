package io.floci.aws.services.cloudformation;

import jakarta.inject.Inject;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * Receives the signals PUT to a wait condition handle's URL.
 *
 * <p>Stands in for the presigned Amazon S3 URL AWS gives a {@code AWS::CloudFormation::WaitConditionHandle}: the
 * request is a PUT whose body is the signal JSON, with an empty or no Content-Type (User Guide, "Create wait
 * conditions in a CloudFormation template"), and {@link WaitConditionSignals} hands the signal to the wait condition.
 * It is served under {@code /_floci}, which no S3 bucket can be named, so it shadows no path-style object key.
 */
@Path("/_floci/cfn-waitcondition")
public class CfnWaitConditionController {

    private static final Logger LOG = Logger.getLogger(CfnWaitConditionController.class);

    private final WaitConditionSignals signals;
    private final ObjectMapper objectMapper;

    @Inject
    public CfnWaitConditionController(WaitConditionSignals signals, ObjectMapper objectMapper) {
        this.signals = signals;
        this.objectMapper = objectMapper;
    }

    @PUT
    @Path("/{token}")
    public Response receive(@PathParam("token") String token, String body) {
        try {
            signals.signal(token, objectMapper.readTree(body == null ? "" : body));
        } catch (JacksonException e) {
            LOG.warnv("Ignoring a wait condition signal that is not JSON: {0}", e.getMessage());
        }
        // An S3 presigned PUT answers 200 with an empty body, and the signal is read from what was stored.
        return Response.ok().build();
    }
}
