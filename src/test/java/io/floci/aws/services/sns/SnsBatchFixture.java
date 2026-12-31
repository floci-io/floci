package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.SqsServiceFactory;
import io.floci.aws.services.sqs.model.Message;
import io.floci.core.storage.InMemoryStorage;

import java.util.List;
import java.util.Map;

final class SnsBatchFixture {

    static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String BASE_URL = "http://localhost:4566";

    final SnsService snsService;
    private final SqsService sqsService;

    SnsBatchFixture() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        sqsService = SqsServiceFactory.createInMemory(BASE_URL, regionResolver);
        snsService = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, sqsService, null);
    }

    String topicWithRawQueue(String name) {
        sqsService.createQueue(name + "-queue", Map.of(), REGION);
        String topicArn = snsService.createTopic(name + "-topic", Map.of(), null, REGION).getTopicArn();
        snsService.subscribe(topicArn, "sqs", "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + name + "-queue",
                REGION, Map.of("RawMessageDelivery", "true"));
        return topicArn;
    }

    List<Message> receive(String name) {
        return sqsService.receiveMessage(BASE_URL + "/" + ACCOUNT + "/" + name + "-queue", 10, 30, 0, REGION);
    }
}
