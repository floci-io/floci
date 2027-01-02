# BCM Pricing Calculator (`bcm-pricing-calculator:*`)

**Protocol:** AWS JSON 1.0
**Header:** `X-Amz-Target: AWSBCMPricingCalculator.<Action>`
**Endpoint prefix:** `bcm-pricing-calculator`

Floci emulates the workload-estimate path of the in-console AWS Pricing Calculator. Usage lines are priced from Floci's bundled AWS Pricing snapshots, so estimates stay deterministic and require no external network access.

## Supported operations

| Operation | Notes |
|---|---|
| `CreateWorkloadEstimate` | Creates an account-scoped workload estimate and honors `clientToken` idempotency |
| `GetWorkloadEstimate` | Returns the estimate status, rate metadata, currency, and total cost |
| `ListWorkloadEstimates` | Lists the account's estimates, the latest first, filtered by name, status, creation and expiration date |
| `UpdateWorkloadEstimate` | Changes the name and the expiration date |
| `DeleteWorkloadEstimate` | Idempotent; also removes the estimate's usage lines |
| `BatchCreateWorkloadEstimateUsage` | Adds 1 to 25 usage lines and recalculates the estimate total |
| `BatchUpdateWorkloadEstimateUsage` | Changes the amount or group of 1 to 25 usage lines and recalculates the estimate total |
| `BatchDeleteWorkloadEstimateUsage` | Removes 1 to 25 usage lines and recalculates the estimate total |
| `ListWorkloadEstimateUsage` | Lists an estimate's usage lines, filtered by their attributes and those of their historical usage |
| `GetPreferences` | Returns the rate types selected for management, member and standalone accounts |
| `UpdatePreferences` | Changes the selections the request gives and keeps the others |
| `TagResource` | Adds tags to a workload estimate |
| `UntagResource` | Removes tags from a workload estimate |
| `ListTagsForResource` | Lists the tags of a workload estimate |

Bill scenarios and bill estimates are not implemented.

## Pricing behavior

`BatchCreateWorkloadEstimateUsage` resolves each usage line by `serviceCode`, `usageType`, and, when supplied, `operation`. The matching On-Demand price dimension from the Pricing service snapshot determines the unit and USD rate. The usage amount is multiplied by that rate and the estimate total is recalculated synchronously.

Floci currently models `BEFORE_DISCOUNTS` with the bundled public On-Demand rates. The AWS API also accepts `AFTER_DISCOUNTS` and `AFTER_DISCOUNTS_AND_COMMITMENTS`; these values are preserved on the estimate, but Floci does not have account-specific negotiated rates or purchase commitments to alter the calculated amount.

The rate type preferences are stored for each account and returned. They do not limit the rate types an estimate can be created with. An account that never updated them has `BEFORE_DISCOUNTS` for its member accounts.

## Validation and lifecycle

- Requests are checked against the types, lengths, patterns and enum values of AWS's API model. A violation returns `ValidationException` with AWS's wording and the member in `fieldList`.
- An estimate that does not exist returns `ResourceNotFoundException` with status 404 from the estimate and usage operations, and 400 from the tag operations, as AWS does.
- `clientToken` supports AWS idempotency semantics on `CreateWorkloadEstimate`. Reusing a token with conflicting create parameters returns `ConflictException`.
- A usage line that Floci has no price for is returned in `errors` and not stored.
- An estimate expires 13 months after it is created. Floci keeps it after that date.
- The monthly and per-estimate quotas are not enforced.
- A successful local calculation is stored as `VALID`; Floci performs the calculation synchronously rather than exposing a temporary `UPDATING` state.
- Currency is `USD`.
- Deleting an already-absent valid identifier succeeds, matching the idempotent delete contract.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_BCM_PRICING_CALCULATOR_ENABLED` | `true` | Enable or disable the service |

## Example

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

estimate_id=$(aws bcm-pricing-calculator create-workload-estimate \
  --name example-estimate \
  --rate-type BEFORE_DISCOUNTS \
  --client-token example-create \
  --query id --output text)

aws bcm-pricing-calculator batch-create-workload-estimate-usage \
  --workload-estimate-id "$estimate_id" \
  --client-token example-usage \
  --usage '[{"serviceCode":"AmazonEC2","usageType":"BoxUsage:t3.micro","operation":"","key":"ec2a","usageAccountId":"000000000000","amount":730}]'

aws bcm-pricing-calculator get-workload-estimate --identifier "$estimate_id"
aws bcm-pricing-calculator list-workload-estimate-usage --workload-estimate-id "$estimate_id"
aws bcm-pricing-calculator delete-workload-estimate --identifier "$estimate_id"
```
