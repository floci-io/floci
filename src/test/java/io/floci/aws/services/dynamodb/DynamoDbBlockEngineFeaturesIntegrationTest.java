package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.DynamoDbBlockEngineIntegrationTest.BlockEngineProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Nested;

/**
 * The integration tests of DynamoDB, answered by the {@code v2} engine. They share one emulator, so they cost little.
 * CI runs these classes with the default engine, so without this one nothing would notice what only works with
 * {@code v1}. A test with injected fields needs a class of its own, because Quarkus injects nothing into a nested one.
 */
@QuarkusTest
@TestProfile(DynamoDbBlockEngineFeaturesIntegrationTest.FeaturesProfile.class)
class DynamoDbBlockEngineFeaturesIntegrationTest {

    @Nested
    class AccessPath extends DynamoDbAccessPathIntegrationTest {
    }

    @Nested
    class AccountIsolation extends DynamoDbAccountIsolationIntegrationTest {
    }

    @Nested
    class AddDeleteOperand extends DynamoDbAddDeleteOperandIntegrationTest {
    }

    @Nested
    class AttributeOrder extends DynamoDbAttributeOrderIntegrationTest {
    }

    @Nested
    class Backup extends DynamoDbBackupIntegrationTest {
    }

    @Nested
    class BatchCount extends DynamoDbBatchCountIntegrationTest {
    }

    @Nested
    class BatchWriteLimit extends DynamoDbBatchWriteLimitIntegrationTest {
    }

    @Nested
    class BulkOperationSdk extends DynamoDbBulkOperationSdkIntegrationTest {
    }

    @Nested
    class Cbor extends DynamoDbCborIntegrationTest {
    }

    @Nested
    class ClientRequestToken extends DynamoDbClientRequestTokenIntegrationTest {
    }

    @Nested
    class CompositeSortKeyQuery extends DynamoDbCompositeSortKeyQueryIntegrationTest {
    }

    @Nested
    class Concurrency extends DynamoDbConcurrencyIntegrationTest {
    }

    @Nested
    class ConditionalOperator extends DynamoDbConditionalOperatorIntegrationTest {
    }

    @Nested
    class ConsumedCapacity extends DynamoDbConsumedCapacityIntegrationTest {
    }

    @Nested
    class Export extends DynamoDbExportIntegrationTest {
    }

    @Nested
    class ExpressionFunctions extends DynamoDbExpressionFunctionsIntegrationTest {
    }

    @Nested
    class FilterExpression extends DynamoDbFilterExpressionIntegrationTest {
    }

    @Nested
    class GlobalTable extends DynamoDbGlobalTableIntegrationTest {
    }

    @Nested
    class GsiRead extends DynamoDbGsiReadIntegrationTest {
    }

    @Nested
    class Import extends DynamoDbImportIntegrationTest {
    }

    @Nested
    class IndexTieOrder extends DynamoDbIndexTieOrderIntegrationTest {
    }

    @Nested
    class InsightRuleReport extends DynamoDbInsightRuleReportIntegrationTest {
    }

    @Nested
    class ItemCollectionMetrics extends DynamoDbItemCollectionMetricsIntegrationTest {
    }

    @Nested
    class KeyRequest extends DynamoDbKeyRequestIntegrationTest {
    }

    @Nested
    class KeySize extends DynamoDbKeySizeIntegrationTest {
    }

    @Nested
    class LegacyExpected extends DynamoDbLegacyExpectedIntegrationTest {
    }

    @Nested
    class LegacyFilterValidation extends DynamoDbLegacyFilterValidationIntegrationTest {
    }

    @Nested
    class Legacy extends DynamoDbLegacyIntegrationTest {
    }

    @Nested
    class LimitBoundaryPagination extends DynamoDbLimitBoundaryPaginationIntegrationTest {
    }

    @Nested
    class LocalIndexFetch extends DynamoDbLocalIndexFetchIntegrationTest {
    }

    @Nested
    class MalformedAttributeValue extends DynamoDbMalformedAttributeValueIntegrationTest {
    }

    @Nested
    class MapKeyOrder extends DynamoDbMapKeyOrderIntegrationTest {
    }

    @Nested
    class PartiQLConsumedCapacity extends DynamoDbPartiQLConsumedCapacityIntegrationTest {
    }

    @Nested
    class PartiQLDocumentedSyntax extends DynamoDbPartiQLDocumentedSyntaxIntegrationTest {
    }

    @Nested
    class PartiQLEdgeCase extends DynamoDbPartiQLEdgeCaseIntegrationTest {
    }

    @Nested
    class PartiQLFromFirstUpdate extends DynamoDbPartiQLFromFirstUpdateIntegrationTest {
    }

    @Nested
    class PartiQLInsertKeyName extends DynamoDbPartiQLInsertKeyNameIntegrationTest {
    }

    @Nested
    class PartiQL extends DynamoDbPartiQLIntegrationTest {
    }

    @Nested
    class PartiQLKeyReads extends DynamoDbPartiQLKeyReadsIntegrationTest {
    }

    @Nested
    class PartiQLKeyword extends DynamoDbPartiQLKeywordIntegrationTest {
    }

    @Nested
    class PartiQLLimit extends DynamoDbPartiQLLimitIntegrationTest {
    }

    @Nested
    class PartiQLNameOperand extends DynamoDbPartiQLNameOperandIntegrationTest {
    }

    @Nested
    class PartiQLNumberLiteral extends DynamoDbPartiQLNumberLiteralIntegrationTest {
    }

    @Nested
    class PartiQLSelectList extends DynamoDbPartiQLSelectListIntegrationTest {
    }

    @Nested
    class PartiQLTuple extends DynamoDbPartiQLTupleIntegrationTest {
    }

    @Nested
    class PointInTimeRecovery extends DynamoDbPointInTimeRecoveryIntegrationTest {
    }

    @Nested
    class Projection extends DynamoDbProjectionIntegrationTest {
    }

    @Nested
    class QueryStartKey extends DynamoDbQueryStartKeyIntegrationTest {
    }

    @Nested
    class ReplicaAutoScaling extends DynamoDbReplicaAutoScalingIntegrationTest {
    }

    @Nested
    class ReplicaAutoScalingSdk extends DynamoDbReplicaAutoScalingSdkIntegrationTest {
    }

    @Nested
    class ScanOrder extends DynamoDbScanOrderIntegrationTest {
    }

    @Nested
    class ScanReadCapacity extends DynamoDbScanReadCapacityIntegrationTest {
    }

    @Nested
    class SetOrder extends DynamoDbSetOrderIntegrationTest {
    }

    @Nested
    class StreamsAtTimestamp extends DynamoDbStreamsAtTimestampIntegrationTest {
    }

    @Nested
    class StreamsRecordSize extends DynamoDbStreamsRecordSizeIntegrationTest {
    }

    @Nested
    class StreamsUpdateItemEventName extends DynamoDbStreamsUpdateItemEventNameIntegrationTest {
    }

    @Nested
    class TableArn extends DynamoDbTableArnIntegrationTest {
    }

    @Nested
    class TableSettings extends DynamoDbTableSettingsIntegrationTest {
    }

    @Nested
    class TagResourcePartition extends DynamoDbTagResourcePartitionIntegrationTest {
    }

    @Nested
    class UpdatePath extends DynamoDbUpdatePathIntegrationTest {
    }

    @Nested
    class UpdateTableStream extends DynamoDbUpdateTableStreamIntegrationTest {
    }

    @Nested
    class VectorBilledSize extends DynamoDbVectorBilledSizeIntegrationTest {
    }

    @Nested
    class VectorSearch extends DynamoDbVectorSearchIntegrationTest {
    }

    @Nested
    class VectorSearchResults extends DynamoDbVectorSearchResultsIntegrationTest {
    }

    /** An emulator of its own: {@link DynamoDbIntegrationTest} finds its table in the first 100 of ListTables. */
    public static final class FeaturesProfile extends BlockEngineProfile {
    }
}
