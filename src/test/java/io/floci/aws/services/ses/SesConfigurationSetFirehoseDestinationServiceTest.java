package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ses.SesServiceAccess.DeliveryAccess;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EventDestination;
import io.floci.aws.services.ses.model.KinesisFirehoseDestination;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The role and stream of a Firehose event destination are checked when it is set; messages and order were probed. */
class SesConfigurationSetFirehoseDestinationServiceTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String CS = "events";
    private static final String ROLE = "arn:aws:iam::000000000000:role/ses-firehose";
    private static final String STREAM = "arn:aws:firehose:us-east-1:000000000000:deliverystream/ses-events";

    private SesEventPublisher publisher;
    private SesConfigurationSetService service;

    @BeforeEach
    void setUp() {
        publisher = mock(SesEventPublisher.class);
        service = new SesConfigurationSetService(new InMemoryStorage<>(), publisher,
                new RegionResolver(REGION, ACCOUNT_ID));
        ConfigurationSet configurationSet = new ConfigurationSet();
        configurationSet.setName(CS);
        service.create(configurationSet, REGION);
    }

    @Test
    void aRoleSesMayUseOnAStreamThatExistsIsStored() {
        answer(DeliveryAccess.USABLE);

        service.createEventDestination(CS, "to-firehose", destination(), ACCOUNT_ID, REGION, false);

        assertEquals(STREAM, service.getEventDestinations(CS, REGION).get(0).getKinesisFirehoseDestination()
                .getDeliveryStreamArn());
    }

    @Test
    void eachWayTheRoleOrStreamIsUnusableHasItsOwnMessage() {
        assertRefused(DeliveryAccess.CANNOT_ASSUME, "Could not assume IAM role <" + ROLE + ">.");
        assertRefused(DeliveryAccess.CANNOT_ACCESS,
                "Could not access Kinesis Firehose Stream <" + STREAM + "> using IAM role <" + ROLE + ">");
        assertRefused(DeliveryAccess.NOT_FOUND, "Kinesis Firehose Stream <" + STREAM + "> not found.");
    }

    @Test
    void anUpdateOntoAnUnusableRoleKeepsTheStoredDestination() {
        answer(DeliveryAccess.USABLE);
        service.createEventDestination(CS, "to-firehose", destination(), ACCOUNT_ID, REGION, false);
        answer(DeliveryAccess.CANNOT_ASSUME);

        assertThrows(AwsException.class, () -> service.updateEventDestination(CS, "to-firehose", destination(),
                ACCOUNT_ID, REGION, false));

        assertEquals(1, service.getEventDestinations(CS, REGION).size());
    }

    @Test
    void v2AnswersTheRefusalAsABadRequest() {
        answer(DeliveryAccess.CANNOT_ASSUME);

        AwsException v1 = assertThrows(AwsException.class,
                () -> service.createEventDestination(CS, "to-firehose", destination(), ACCOUNT_ID, REGION, true));
        AwsException v2 = SesV2Json.remapV1Exception(v1);

        assertEquals("BadRequestException", v2.getErrorCode());
        assertEquals("Could not assume IAM role <" + ROLE + ">.", v2.getMessage());
    }

    private void answer(DeliveryAccess access) {
        when(publisher.eventDestinationStreamAccess(ROLE, STREAM, CS, ACCOUNT_ID, REGION)).thenReturn(access);
    }

    private void assertRefused(DeliveryAccess access, String message) {
        answer(access);
        for (boolean v2 : new boolean[] {false, true}) {
            AwsException e = assertThrows(AwsException.class, () -> service.createEventDestination(CS, "to-firehose",
                    destination(), ACCOUNT_ID, REGION, v2));
            assertEquals("InvalidFirehoseDestination", e.getErrorCode());
            assertEquals(400, e.getHttpStatus());
            assertEquals(message, e.getMessage());
        }
        assertEquals(List.of(), service.getEventDestinations(CS, REGION));
    }

    private static EventDestination destination() {
        EventDestination destination = new EventDestination();
        destination.setEnabled(true);
        destination.setMatchingEventTypes(List.of("SEND"));
        KinesisFirehoseDestination firehose = new KinesisFirehoseDestination();
        firehose.setIamRoleArn(ROLE);
        firehose.setDeliveryStreamArn(STREAM);
        destination.setKinesisFirehoseDestination(firehose);
        return destination;
    }
}
