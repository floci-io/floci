package io.floci.aws.services.cloudwatch.metrics.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * One DescribeAlarmHistory entry; {@code sequence} orders entries and {@code timestamp} is epoch milliseconds. An
 * entry about a PromQL alarm's contributor carries the contributor's id and attributes, which are null otherwise.
 */
@RegisterForReflection
public record AlarmHistoryItem(long sequence, String alarmName, String alarmType, long timestamp,
                               String historyItemType, String historySummary, String historyData,
                               String alarmContributorId, Map<String, String> alarmContributorAttributes) {

    public AlarmHistoryItem(long sequence, String alarmName, String alarmType, long timestamp,
                            String historyItemType, String historySummary, String historyData) {
        this(sequence, alarmName, alarmType, timestamp, historyItemType, historySummary, historyData, null, null);
    }
}
