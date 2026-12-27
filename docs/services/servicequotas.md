# Service Quotas

**Protocol:** JSON 1.1 (`X-Amz-Target: ServiceQuotasV20190624.*`)
**Endpoint:** `POST http://localhost:4566/`
**Signing name:** `servicequotas`

Floci answers Service Quotas lookups from a generated in-memory catalog. Every service code
resolves to a quota list: a curated set with real AWS quota codes where tooling depends on
them — CodeBuild's `L-2DC20C30` ("Concurrently running builds") and Lambda's `L-B99A9384`
("Concurrent executions") — plus a deterministic generic set for any other service code.
Unmodeled values are deliberately generous so local pipelines that gate on quota headroom, such
as AWS Landing Zone Accelerator, never stall on a limit the emulator does not enforce. The
Organizations `Maximum number of accounts` quota uses AWS quota code `L-E619E033` and a local value
of 50. VPC's `L-FE5A380F` ("NAT gateways per Availability Zone", 5) and `L-2AEEBF1A` ("Rules per
network ACL", 20) carry their AWS default values. VPC's `L-0EA8095F` ("Inbound or outbound
rules per security group") has an AWS default of 60 and a configurable applied value.
EC2's `L-1216C47A` ("Running On-Demand Standard (A, C, D, H, I, M, R, T, Z)
instances") reports a configurable applied value through `GetServiceQuota` and
`ListServiceQuotas`. Set `FLOCI_SERVICES_SERVICEQUOTAS_STANDARD_ON_DEMAND_VCPUS` to
change that value for all local accounts and regions. Use a nonnegative integer;
negative values prevent Floci from starting, even when Service Quotas is disabled.
It defaults to 5. The AWS
default read actions always return 5. EC2 can use this applied value for opt-in
Standard On-Demand launch/start admission for each account and region; see [EC2 admission](ec2.md#standard-on-demand-admission).

All other applied quotas and AWS default quotas return the same catalog data.
`RequestServiceQuotaIncrease` is accepted and validated, records the request, and lets you read
it back with `GetRequestedServiceQuotaChange` or list it with
`ListRequestedServiceQuotaChangeHistoryByQuota`, but it does not change any quota value. See
Limitations.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `ListServiceQuotas` | Lists the quotas for a service code; generated quotas for unknown codes |
| `GetServiceQuota` | Returns one quota by service and quota code, else `NoSuchResourceException` |
| `GetAWSDefaultServiceQuota` | Returns the catalog default, independent of the configured applied EC2 value |
| `ListAWSDefaultServiceQuotas` | Lists catalog defaults, independent of the configured applied EC2 value |
| `RequestServiceQuotaIncrease` | Validates and stores an increase request as `PENDING`; a second open request for the same quota is refused with `ResourceAlreadyExistsException` |
| `GetRequestedServiceQuotaChange` | Returns a stored request by id, else `NoSuchResourceException` |
| `ListRequestedServiceQuotaChangeHistoryByQuota` | Lists the stored requests for a service/quota pair, newest first |
| `ListServices` | Lists the available services with their codes and names, supports pagination via MaxResults and NextToken |
| `ListRequestedServiceQuotaChangeHistory` | Lists the stored requests of the Region, newest first, filtered by service, status and level |
| `CreateSupportCase` | Gives a pending request a case ID and the status `CASE_OPENED` |
| `ListTagsForResource` | Lists a quota's tags |
| `TagResource` | Adds tags to a quota, up to fifty |
| `UntagResource` | Removes tags from a quota by key |
| `AssociateServiceQuotaTemplate` | Applies the template to accounts created from now on |
| `DisassociateServiceQuotaTemplate` | Stops applying the template and keeps its requests |
| `GetAssociationForServiceQuotaTemplate` | Returns `ASSOCIATED` or `DISASSOCIATED` |
| `PutServiceQuotaIncreaseRequestIntoTemplate` | Adds a request to the template, or replaces its value; ten at most |
| `GetServiceQuotaIncreaseRequestFromTemplate` | Returns one request of the template |
| `DeleteServiceQuotaIncreaseRequestFromTemplate` | Removes a request from the template |
| `ListServiceQuotaIncreaseRequestsInTemplate` | Lists the template's requests, filtered by service and Region |
| `StartAutoManagement` | Stores the Automatic Management settings of the account and Region |
| `UpdateAutoManagement` | Changes the settings a request has; an empty exclusion list clears it |
| `StopAutoManagement` | Removes the settings |
| `GetAutoManagementConfiguration` | Returns the settings, or the status `DISABLED` |
| `StartQuotaUtilizationReport` | Creates a report, kept for fifteen minutes |
| `GetQuotaUtilizationReport` | Returns a completed report without quotas |
<!-- floci:actions:end -->

## Quota request templates

A template holds up to ten quota increases. While it is associated with the organization, each account created with
`CreateAccount` gets its requests, in the Region each one names; `ListRequestedServiceQuotaChangeHistory` in the
new account lists them. Disassociating keeps the requests.

The template operations answer in `us-east-1`, to the management account, once trusted access for
`servicequotas.amazonaws.com` is enabled in Organizations. Associating also needs an organization with all features.

## Limitations

- **Quota increase requests are persisted per region, but `Status` never advances.** A
  successful `RequestServiceQuotaIncrease` is stored under its own id and can be read back with
  `GetRequestedServiceQuotaChange` or listed with `ListRequestedServiceQuotaChangeHistoryByQuota`
  in the region that created it. Because a request stays `PENDING`, a second
  `RequestServiceQuotaIncrease` for the same quota in the same region is refused with
  `ResourceAlreadyExistsException`, matching AWS's one-open-request-per-quota rule. Nothing
  processes a request, however, so it stays `PENDING` and
  never reaches `APPROVED` or `DENIED`; only `CreateSupportCase` moves it, to `CASE_OPENED`. `PENDING` is what real AWS returns on
  creation, so a caller that reads the creation response sees faithful data; a caller that polls
  for completion will wait forever.
- **Unknown service codes generate a quota catalog rather than failing.** This is deliberate, so
  the code has to be well-formed to be trusted: `ServiceCode` is validated against the modeled
  `[a-zA-Z][a-zA-Z0-9-]{1,63}` (max 63 characters) and a malformed one is rejected with
  `IllegalArgumentException` instead of returning invented quotas.
- **A requested increase does not change the quota.** `GetServiceQuota` continues to return
  configured applied value or catalog value after a successful increase request. Increase
  requests do not update local configuration or enforce capacity limits.
- **A support case is an ID.** `CreateSupportCase` gives a pending request a `CaseId` and the status
  `CASE_OPENED`; there is no Support service to read the case from. `SupportCaseAllowed` in an increase
  request is accepted and ignored.
- **No quota usage is measured.** Automatic Management settings are stored, but nothing is notified or
  adjusted, and a utilization report completes with no quotas in it.
- **Every quota can be tagged.** AWS tags only quotas with an applied value; Floci reports every quota as
  applied.

## Configuration

| Environment variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_SERVICEQUOTAS_ENABLED` | `true` | Enables the service |
| `FLOCI_SERVICES_SERVICEQUOTAS_STANDARD_ON_DEMAND_VCPUS` | `5` | Applied EC2 Standard On-Demand vCPU quota reported per local account and region; used by opt-in EC2 admission |
| `FLOCI_SERVICES_SERVICEQUOTAS_RULES_PER_SECURITY_GROUP` | `60` | Applied VPC rule quota for each security group, used by EC2 ingress and egress admission; must be positive |

## Example

```bash
aws --endpoint-url http://localhost:4566 service-quotas list-service-quotas \
  --service-code codebuild

aws --endpoint-url http://localhost:4566 service-quotas get-service-quota \
  --service-code codebuild --quota-code L-2DC20C30
```
