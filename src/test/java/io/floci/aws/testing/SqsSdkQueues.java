package io.floci.aws.testing;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The queues a test creates through the AWS SDK. Close it to delete them and close their client. */
public final class SqsSdkQueues implements AutoCloseable {

    private final SqsClient client = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);
    private final List<String> urls = new ArrayList<>();

    /** The client the queues are created with, for the calls under test. */
    public SqsClient client() {
        return client;
    }

    /** Creates a queue and returns its URL. */
    public String create(String name, Map<QueueAttributeName, String> attributes) {
        String url = client.createQueue(r -> r.queueName(name).attributes(attributes)).queueUrl();
        urls.add(url);
        return url;
    }

    public String arn(String url) {
        return client.getQueueAttributes(r -> r.queueUrl(url).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    @Override
    public void close() {
        try {
            urls.forEach(url -> client.deleteQueue(r -> r.queueUrl(url)));
        } finally {
            client.close();
        }
    }
}
