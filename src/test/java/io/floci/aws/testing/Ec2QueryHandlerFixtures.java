package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.ec2.Ec2BlockPublicAccessService;
import io.floci.aws.services.ec2.Ec2EbsEncryptionService;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2QueryHandler;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.FlowLogService;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * EC2 Query requests sent straight to an {@link Ec2QueryHandler} in {@link #REGION}, for unit tests
 * that check what a call answers without HTTP. The handler's other services are mocks.
 */
public final class Ec2QueryHandlerFixtures {

    public static final String REGION = "us-east-1";

    private Ec2QueryHandlerFixtures() {
    }

    /** A handler over {@code service} for {@link #REGION} and {@link Ec2ServiceFixtures#ACCOUNT}. */
    public static Ec2QueryHandler queryHandler(Ec2Service service) {
        return new Ec2QueryHandler(service, mock(EmulatorConfig.class), mock(FlowLogService.class),
                mock(Ec2EbsEncryptionService.class), mock(Ec2BlockPublicAccessService.class),
                mock(Ec2IpamService.class), new RegionResolver(REGION, Ec2ServiceFixtures.ACCOUNT));
    }

    /** Sends {@code action} with {@code params}, given as name and value pairs, and returns the answer. */
    public static Response send(Ec2QueryHandler handler, String action, String... params) {
        return sendIn(REGION, handler, action, params);
    }

    /** As {@link #send}, in {@code region}. */
    public static Response sendIn(String region, Ec2QueryHandler handler, String action, String... params) {
        MultivaluedMap<String, String> form = new MultivaluedHashMap<>();
        for (int i = 0; i < params.length; i += 2) {
            form.add(params[i], params[i + 1]);
        }
        return handler.handle(action, form, region);
    }

    /** As {@link #send}, asserting that the call succeeds, and returns the response body. */
    public static String ok(Ec2QueryHandler handler, String action, String... params) {
        return okIn(REGION, handler, action, params);
    }

    /** As {@link #ok}, in {@code region}. */
    public static String okIn(String region, Ec2QueryHandler handler, String action, String... params) {
        Response response = sendIn(region, handler, action, params);
        String body = String.valueOf(response.getEntity());
        assertEquals(200, response.getStatus(), action + ": " + body);
        return body;
    }

    /** Asserts that {@code response} is a dry run's {@code DryRunOperation}: the request would have succeeded. */
    public static void assertDryRunOperation(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(412, response.getStatus(), body);
        assertEquals("DryRunOperation", XmlParser.extractFirst(body, "Code", null), body);
    }

    /** Creates an EBS volume through the Query handler and returns its ID. */
    public static String createVolume(Ec2QueryHandler handler, String zone, String volumeType, int size) {
        List<String> params = new ArrayList<>(List.of("AvailabilityZone", zone, "VolumeType", volumeType,
                "Size", Integer.toString(size)));
        if (volumeType.toLowerCase(Locale.ROOT).startsWith("io")) {
            params.addAll(List.of("Iops", "100"));
        }
        return volumeId(send(handler, "CreateVolume", params.toArray(String[]::new)));
    }

    public static List<String> sorted(String... ids) {
        return Arrays.stream(ids).sorted().toList();
    }

    /** The ids of the volumes DescribeVolumes lists in the handler's Region, sorted. */
    public static List<String> describedVolumeIds(Ec2QueryHandler handler) {
        return XmlParser.extractAll(ok(handler, "DescribeVolumes"), "volumeId").stream().sorted().toList();
    }

    /** The id of the volume a successful CreateVolume {@code response} made. */
    public static String volumeId(Response response) {
        String body = String.valueOf(response.getEntity());
        assertEquals(200, response.getStatus(), body);
        return XmlParser.extractFirst(body, "volumeId", null);
    }

    /** Asserts that {@code response} is a 400 error with {@code code} and {@code message}. */
    public static void assertError(Response response, String code, String message) {
        String body = String.valueOf(response.getEntity());
        assertEquals(400, response.getStatus(), body);
        assertEquals(code, XmlParser.extractFirst(body, "Code", null), body);
        assertEquals(message, XmlParser.extractFirst(body, "Message", null), body);
    }

    /**
     * Asserts that creates racing with one {@code ClientToken} make one resource: in each of {@code rounds} rounds, on
     * a new service, eight threads send the same create at once, all get the same id, and only that id is described.
     *
     * @param create       given the round's handler, sets up what the create needs and returns the call the threads
     *                     make, which answers with the id of the resource; it sends the token itself
     * @param describedIds the ids of the resources the handler describes
     */
    public static void assertConcurrentCreatesMakeOne(int rounds, Function<Ec2QueryHandler, Supplier<String>> create,
                                                      Function<Ec2QueryHandler, List<String>> describedIds)
            throws InterruptedException {
        for (int round = 0; round < rounds; round++) {
            Ec2QueryHandler racing = queryHandler(Ec2ServiceFixtures.mockModeService());
            Supplier<String> call = create.apply(racing);

            StartGate.Results<String> results = StartGate.runConcurrently(8, index -> call.get());

            assertEquals(List.of(), results.errors(), "round " + round);
            Set<String> distinct = Set.copyOf(results.values());
            assertEquals(1, distinct.size(), "round " + round + ": " + distinct);
            assertEquals(List.copyOf(distinct), describedIds.apply(racing), "round " + round);
        }
    }
}
