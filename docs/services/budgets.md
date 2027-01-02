# AWS Budgets

**Protocol:** JSON 1.1 (`X-Amz-Target: AWSBudgetServiceGateway.*`)

**Signing name:** `budgets`

Floci emulates the complete AWS Budgets management API surface, including budgets, notifications, subscribers, budget actions, action history, performance history, and resource tags. State is persisted locally and isolated by AWS account.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateBudget` | - |
| `CreateBudgetAction` | - |
| `CreateNotification` | - |
| `CreateSubscriber` | - |
| `DeleteBudget` | - |
| `DeleteBudgetAction` | - |
| `DeleteNotification` | - |
| `DeleteSubscriber` | - |
| `DescribeBudget` | - |
| `DescribeBudgetAction` | - |
| `DescribeBudgetActionHistories` | - |
| `DescribeBudgetActionsForAccount` | - |
| `DescribeBudgetActionsForBudget` | - |
| `DescribeBudgetNotificationsForAccount` | - |
| `DescribeBudgetPerformanceHistory` | - |
| `DescribeBudgetSpend` | - |
| `DescribeBudgetSpendForPrincipal` | - |
| `DescribeBudgets` | - |
| `DescribeNotificationsForBudget` | - |
| `DescribeSubscribersForNotification` | - |
| `ExecuteBudgetAction` | - |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
| `UpdateBudget` | - |
| `UpdateBudgetAction` | - |
| `UpdateNotification` | - |
| `UpdateSubscriber` | - |
<!-- floci:actions:end -->

## Behavior

Budgets support the AWS budget types and time units, fixed or planned limits, legacy or expression-based filters, notifications and subscribers, and account-scoped listing. Budget actions support IAM, SCP, and SSM definition shapes, approval models, execution status transitions, history, and tags.

Pagination uses the operation-specific AWS limits. `DescribeBudgets` and `DescribeBudgetNotificationsForAccount` allow up to 1000 results, while notification, subscriber, action, action-history, and performance-history listings use their documented lower limits.

`DescribeBudgetPerformanceHistory` returns deterministic local history metadata. Floci does not manufacture provider billing usage, forecasts, or provider-side failures that do not arise from local state.

### Spend by principal

`DescribeBudgetSpend` and `DescribeBudgetSpendForPrincipal` work on `COST` budgets that use the `PublicOnDemandCost` or `EstimatedContractedCost` metric, and `DescribeBudget` and `DescribeBudgets` add a `SpendSummary` to those budgets. Floci has no billing usage, so:

- A budget without `BudgetLimitDimensions` has one row, its total, taken from the `ActualSpend` stored with the budget: `0` unless the request that created or updated the budget gave one.
- Grouping by principal gives no rows and filtering by principal leaves a total of `0`, since no principal has spend, and `LastUsageTime` is never returned.
- `DescribeBudgetSpendForPrincipal` returns one item with zero spend for each budget whose `SpendAttributions` is the principal's type. A budget without `SpendAttributions` is not listed.

The current period follows the calendar in UTC (day, month, quarter or year), cut to the budget's own start and end, and its `End` is the start of the next period. A `CUSTOM` budget has one period, its `TimePeriod`.

## AWS-compatible failures

Floci validates account IDs, budget names, budget/filter unions, spend attributions and limit dimensions, tags, notification thresholds, subscriber quotas, action definitions, role ownership, action identifiers, and pagination. Deterministic failures use modeled AWS errors such as `InvalidParameterException`, `NotFoundException`, `DuplicateRecordException`, `CreationLimitExceededException`, `ServiceQuotaExceededException`, and `InvalidNextTokenException`.

See the [AWS Budgets API Reference](https://docs.aws.amazon.com/aws-cost-management/latest/APIReference/API_Operations_AWS_Budgets.html).

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_BUDGETS_ENABLED` | `true` | Enable or disable AWS Budgets |
