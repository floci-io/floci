# AWS Marketplace

Floci emulates AWS Marketplace APIs under the shared `aws-marketplace` SigV4 signing scope.

## Supported operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `BatchDescribeEntities` | Describes up to 20 catalog entities in one request |
| `CancelChangeSet` | Cancels a change set while it is preparing or applying |
| `DeleteResourcePolicy` | Deletes an entity resource policy |
| `DescribeAssessment` | Returns an assessment and control results |
| `DescribeChangeSet` | Returns change set status and change details |
| `DescribeEntity` | Returns the current entity revision |
| `GetResourcePolicy` | Returns an entity resource policy |
| `ListAssessments` | Lists Marketplace Catalog assessments |
| `ListChangeSets` | Lists change sets with pagination |
| `ListEntities` | Lists catalog entities by entity type |
| `ListTagsForResource` | Lists tags on a Marketplace Catalog resource or a data subscription |
| `PutResourcePolicy` | Creates or replaces an entity resource policy |
| `StartAssessment` | Runs a seller testing framework against a product |
| `StartChangeSet` | Starts an idempotent Marketplace Catalog change set |
| `TagResource` | Adds or replaces tags on a Marketplace Catalog resource or a data subscription |
| `UntagResource` | Removes tag keys from a Marketplace Catalog resource or a data subscription |
| `AcceptAgreementCancellationRequest` | Accepts an agreement cancellation request |
| `AcceptAgreementPaymentRequest` | Accepts an agreement payment request |
| `AcceptAgreementRequest` | Accepts an agreement request |
| `BatchCreateBillingAdjustmentRequest` | Creates billing adjustment requests in a batch |
| `CancelAgreement` | Cancels an agreement |
| `CancelAgreementCancellationRequest` | Cancels an agreement cancellation request |
| `CancelAgreementPaymentRequest` | Cancels an agreement payment request |
| `CancelAgreementRequest` | Cancels a request pending approval or approved without a resulting agreement |
| `CreateAgreementRequest` | Creates an agreement request |
| `DescribeAgreement` | Describes an agreement |
| `GetAgreementCancellationRequest` | Gets an agreement cancellation request |
| `GetAgreementContacts` | Gets the acceptor contact for an active agreement when available |
| `GetAgreementEntitlements` | Gets entitlements for an agreement |
| `GetAgreementPaymentRequest` | Gets an agreement payment request |
| `GetAgreementRequest` | Gets request details, status, and charges |
| `GetAgreementRequestTerms` | Lists the terms proposed in a request |
| `GetAgreementTerms` | Gets accepted agreement terms |
| `GetBillingAdjustmentRequest` | Gets a billing adjustment request |
| `ListAgreementCancellationRequests` | Lists agreement cancellation requests |
| `ListAgreementCharges` | Lists agreement charges |
| `ListAgreementInvoiceLineItems` | Lists agreement invoice line items |
| `ListAgreementPaymentRequests` | Lists agreement payment requests |
| `ListAgreementRequests` | Lists agreement requests by catalog, status, or resource ID |
| `ListBillingAdjustmentRequests` | Lists billing adjustment requests |
| `RejectAgreementCancellationRequest` | Rejects an agreement cancellation request |
| `RejectAgreementPaymentRequest` | Rejects an agreement payment request |
| `SearchAgreements` | Searches agreements |
| `SendAgreementCancellationRequest` | Sends an agreement cancellation request |
| `SendAgreementPaymentRequest` | Sends an agreement payment request |
| `UpdatePurchaseOrders` | Updates purchase orders for an agreement |
| `GetEntitlements` | Lists the entitlements of a Marketplace product |
| `PutDeploymentParameter` | Creates or updates an AWS Marketplace deployment parameter |
| `StartDeploymentConfigurationJob` | Publishes the fulfillment URL of a Data as a Service product |
| `ListDeploymentConfigurationJobs` | Lists the publishing jobs of a product, newest first |
| `GetDeploymentConfigurationJob` | Returns the status and result of a publishing job |
| `GetDeploymentConfiguration` | Returns the active fulfillment URL of a product |
| `GetBuyerDashboard` | Returns an embeddable AWS Marketplace buyer dashboard URL |
| `CreateDataSubscription` | Subscribes an S3 bucket to a seller dataset after a test write |
| `GetDataSubscription` | Returns a data subscription, a deleted one included |
| `ListDataSubscriptions` | Lists the active data subscriptions with pagination |
| `DeleteDataSubscription` | Deletes a data subscription |
| `BatchMeterUsage` | Submits a batch of Marketplace usage records |
| `MeterUsage` | Submits metered usage for a Marketplace product |
| `RegisterUsage` | Registers container product usage and returns a signed token |
| `ResolveCustomer` | Resolves a Marketplace registration token to customer identity |
| `BatchGetOffer` | Returns up to 25 offers, listing the IDs that fail under `errors` |
| `BatchGetProduct` | Returns up to 25 products, listing the IDs that fail under `errors` |
| `GetListing` | Returns full buyer-facing listing details |
| `GetOffer` | Returns an offer and its associated product information |
| `GetOfferSet` | Returns an offer set and its associated offers and products |
| `GetOfferTerms` | Returns the terms attached to an offer with pagination |
| `GetPrincipalOffer` | Returns a principal offer |
| `GetPrincipalOfferTerms` | Returns the terms of a principal offer with pagination |
| `GetProduct` | Returns Marketplace product details |
| `ListFulfillmentOptions` | Lists fulfillment options available for a product |
| `ListListingAttributes` | Lists the attributes of a listing by type, such as its trust center |
| `ListPurchaseOptions` | Lists buyer purchase options with filtering and pagination |
| `SearchFacets` | Returns paginated facet values for matching listings |
| `SearchListings` | Searches listings with filtering, sorting, and pagination |
<!-- floci:actions:end -->

## Marketplace Catalog

Catalog change sets use AWS states (`PREPARING`, `APPLYING`, `SUCCEEDED`, and `CANCELLED`). Floci applies supported entity mutations locally when a change set is observed and persists entities, change sets, tags, resource policies, and assessments through `StorageFactory`, isolated by AWS account.

`StartAssessment` runs the seller testing frameworks. As on AWS, a check doesn't call your product: it looks for a successful call the account made for the product's code in the last 90 days.

| Framework | Passes when |
|---|---|
| `SaaSResolveCustomerSellerTesting` | `ResolveCustomer` was called |
| `SaaSEntitlementSellerTesting` | `GetEntitlements` was called |
| `SaaSMeteringSellerTesting` | `BatchMeterUsage` sent a record for each `ExternallyMetered` dimension, and none in the last 24 hours for a dimension the product doesn't have |
| `AMIMeteringSellerTesting`, `ContainerCustomMeteringSellerTesting` | the same, with `MeterUsage` |
| `ContainerHourlyMeteringSellerTesting` | `RegisterUsage` was called |
| `SelfAttestedSellerTesting` | every control you report is `PASS`; a control you leave out keeps its last result |

The product's code is `Description.ProductCode` or `ProductCode` in its details, or its entity ID when they give none. Its dimensions come from `AddDimensions`, `UpdateDimensions` and `RestrictDimensions` changes.

### Known deviations

- AWS doesn't publish the control IDs or error codes of the seller testing frameworks. Floci names each automatic control after the operation it looks for, and accepts any control ID in `SelfAttestedSellerTesting`, whose input is `"PASS"` or `"FAIL"`, alone or as `ControlAssessmentResult` in an object. A control listed without an input keeps its last result, or is `NOT_EXECUTED` when it has none. `Controls` has no effect on the other frameworks.
- An assessment has its result as soon as it starts, and has no `ExpiresAt`, whose period AWS doesn't document.
- `ContainerHourlyMeteringSellerTesting` doesn't check that `RegisterUsage` came within 6 hours of the container's launch.
- `ResolveCustomer` answers for one product of the account, so with several products only that one passes `SaaSResolveCustomerSellerTesting`.
- `ListEntities` rejects the `EntityTypeFilters` and `EntityTypeSort` request members with a `ValidationException`. AWS accepts these entity-type-specific filter and sort documents; Floci only supports the generic `FilterList` and `Sort` members.
- Change sets do not progress asynchronously. A change set stays in `PREPARING` until it is next observed through `DescribeChangeSet` or `ListChangeSets`, at which point Floci applies it and moves it straight to `SUCCEEDED` in the same call. The `APPLYING` state is never returned, and change sets never reach `FAILED`; `CancelChangeSet` only succeeds while a change set is still unobserved.
- The Marketplace Catalog API is served only in `us-east-1`, matching the single AWS endpoint. Requests signed for any other region are rejected with a `ValidationException` instead of being routed to a regional endpoint.

## Marketplace Agreement

Agreement request acceptance persists the resulting agreement and exposes it through subsequent read and search operations. State is isolated by AWS account through `StorageFactory`.

The API is served in the regions AWS publishes an endpoint for: `us-east-1`, `us-iso-east-1`, `us-isob-east-1`, `us-isof-south-1` and `eusc-de-east-1`. Requests signed for any other region are rejected with a `ValidationException`.

### Known deviations

- New agreement requests start in `DRAFT`. Floci does not run approval workflows. Cancellation requires a stored request in `PENDING_APPROVAL` or in `APPROVED` without a resulting agreement.
- `GetAgreementRequestTerms` resolves term IDs from the offer or the supplied configuration. If neither identifies the type, Floci keeps the original term ID, which SDKs may treat as an unknown union member.
- Floci quotes new requests with fixed or configured upfront prices in one currency. It omits `chargeSummary` for incomplete or unsupported pricing, including usage-based charges and amendments.
- Accepted agreements use a local 365-day duration instead of deriving the end time from requested terms.
- `PartyType` is validated for AWS-compatible values but does not otherwise change which locally stored agreements match.

## Marketplace Entitlement

AWS exposes this service as read-only: `GetEntitlements` is the only public operation. Floci therefore does not add a non-AWS mutation endpoint. Entitlement records are loaded from the shared `StorageFactory` backend (`marketplace-entitlements.json` in persistent mode), so tests and local environments can pre-seed AWS-shaped entitlement state while preserving account isolation.

`GetEntitlements` is served in the regions AWS publishes an endpoint for: `us-east-1`, `cn-northwest-1` and `eusc-de-east-1`. Requests signed for any other region are rejected with an `InvalidParameterException`.


## Marketplace Deployment

Deployment parameters, deployment configurations and idempotency records are persisted through `StorageFactory` and isolated by AWS account.

`StartDeploymentConfigurationJob` answers `IN_PROGRESS`, and the job has `SUCCEEDED` by the next read. Its configuration is then the active one for the product and delivery option.

### Known deviations

- AWS fails a job whose fulfillment URL it cannot reach. Floci checks the URL's form and never calls it, so no job fails.
- `GetDeploymentConfiguration` answers the account that published the configuration. On AWS, buyers entitled to the product can read it too.
- A product ID is checked for its form, not looked up in the catalog.

## Marketplace Reporting

Marketplace Reporting validates buyer dashboard requests and returns account-scoped local embed URLs for supported dashboard identifiers.

A data subscription names a seller dataset, a bucket and a customer managed key, both in the caller's account and in the
same Region. Creating one writes `AWSDataSubscriptions/access-check.json` to the bucket, encrypted with the key; a bucket
or key that can't be used is an `S3AccessException` or a `KmsKeyAccessException`, and nothing is created. A dataset has one
active subscription per bucket and up to 100 in all. A deleted subscription leaves the list and can still be read.
Requests are checked against constraints generated from botocore's model, and `tagResource`, `untagResource` and
`listTagsForResource` serve a subscription's tags.

### Known deviations

- Floci has no seller data, so a data subscription delivers nothing after the access check file, and
  `deliveryCompleteness` stays absent.
- A destination's bucket policy and key policy are not checked for the delivery principal.
- AWS limits `GetBuyerDashboard` to an AWS Organizations management account or a delegated administrator registered for procurement insights. Floci does not currently enforce that Organizations-role prerequisite.

## Marketplace Metering

Metering records and idempotency state are persisted through `StorageFactory`, isolated by AWS account and region. `RegisterUsage` produces locally signed PS256 JWTs with an emulator-generated RSA key.

## Marketplace Discovery

Marketplace Discovery reads the shared Marketplace Catalog entity backend and exposes listing, offer, purchase-option, facet, filtering, sorting, and pagination behavior across the supported Discovery regions.

`ListListingAttributes` returns the trust center a product's `TrustCenter` names, as a `trustCenterSource`. The other attribute types have no results: Floci holds no case studies or specializations, and does not read a provider's trust center.

A principal offer is a `PrincipalOffer` entity of the catalog. `GetPrincipalOfferTerms` returns the `Terms` of its details as they are stored.

The operations that validate `locale` (`BatchGetOffer`, `BatchGetProduct`, `GetPrincipalOffer`, `GetPrincipalOfferTerms` and `ListListingAttributes`) refuse an unsupported one that has no English fallback. The content is always the stored one, returned as `en-US`.

## IAM

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), each Catalog, Deployment, Discovery and Reporting
request is checked as the action AWS checks for its operation, on the resources it names, from the generated tables: a
change set by its catalog and id, an entity by its catalog and id (under the ARN the catalog minted it with, its entity
type included), a deployment configuration by its catalog, product and delivery option, a deployment parameter under the product its path gives, a listing, an offer, an offer set or a
product by its id, and a dashboard, a data subscription or a resource policy's entity by the ARN the request gives. An `aws:ResourceTag`
condition reads the tags Floci holds on a catalog entity, a change set, a deployment configuration, a deployment parameter or a data subscription. A `StartChangeSet`
change of type `AddDeliveryOptions` passes the role each AMI source in its details names (`AmiSource.AccessRoleArn`,
"used by AWS Marketplace to access the provided AMI") to AWS Marketplace, so it also needs `iam:PassRole` on that role,
whether the change gives its details as `DetailsDocument` or as the `Details` string. A `StartChangeSet` is checked
once for each of its changes with `catalog:ChangeType` holding that change's `ChangeType`, as the Catalog API's
access control page limits the action "to one or multiple change types", so every change's type must be allowed.

A `BatchDescribeEntities`, which the API reference says "uses the same IAM permission action as DescribeEntity API",
is checked as `aws-marketplace:DescribeEntity` on each entity it lists, by that entry's catalog and id, under the ARN
the catalog minted it with, and Discovery's `BatchGetProduct` and `BatchGetOffer` as `aws-marketplace:GetProduct` and
`aws-marketplace:GetOffer` on each product and offer they list. A `StartChangeSet` is checked on the entity each
change's `Entity.Identifier` names in the request's catalog, under the ARN the catalog minted it with, as the Catalog
API's access control page scopes it to a seller product; a change naming no entity, one creating it, is checked on any
entity of its catalog, whether it is the only change or one beside others naming theirs. The tags it carries in
`ChangeSetTags` are checked for `aws-marketplace:TagResource` on the change set it makes, `<Catalog>/ChangeSet/*`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_MARKETPLACE_ENABLED` | `true` | Enable or disable AWS Marketplace emulation |

See the [AWS Marketplace API Reference](https://docs.aws.amazon.com/marketplace/latest/APIReference/).
