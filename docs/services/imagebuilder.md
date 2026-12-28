# EC2 Image Builder

EC2 Image Builder (`imagebuilder`, REST JSON, API version `2019-12-02`) stores infrastructure configurations and resource tags per account and Region.

Configuration key: `floci.services.imagebuilder.enabled` (default `true`, environment variable `FLOCI_SERVICES_IMAGEBUILDER_ENABLED`).

## Supported Operations

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateInfrastructureConfiguration` | - |
| `GetInfrastructureConfiguration` | - |
| `ListInfrastructureConfigurations` | - |
| `UpdateInfrastructureConfiguration` | - |
| `DeleteInfrastructureConfiguration` | - |
| `CreateImage` | - |
| `StartImagePipelineExecution` | - |
| `ListTagsForResource` | - |
| `TagResource` | - |
| `UntagResource` | - |
<!-- floci:actions:end -->

## Notes

- Infrastructure configuration ARNs normalize `name` (lowercase, spaces and underscores replaced with `-`) while keeping the original `name` spelling on the stored record: `arn:<partition>:imagebuilder:<region>:<account>:infrastructure-configuration/<normalized-name>`.
- `CreateInfrastructureConfiguration` and `UpdateInfrastructureConfiguration` require `clientToken` and enforce idempotency: retrying with the same token and identical parameters returns the original response, while reusing a token with different parameters or after the resource is deleted fails with `IdempotentParameterMismatchException`.
- `dryRun: true` validates all parameters first and then returns `DryRunOperationException` (`412`) without modifying state.
- Missing required fields return `InvalidRequestException` (`400`), and invalid values (including invalid `name` pattern, empty `description`, `maxResults` outside `1..100`, unknown filter names, and bad `nextToken`) return `InvalidParameterValueException` (`400`).
- `ListInfrastructureConfigurations` defaults `maxResults` to `25` (max `100`), supports case-sensitive `name` filters with `*` wildcards, and includes `placement` in each summary.
- `GetInfrastructureConfiguration` returns `ResourceNotFoundException` (`404`) for an unknown ARN (matching what Terraform expects when detecting deleted resources).
- `TagResource`, `UntagResource`, and `ListTagsForResource` are served through the shared `/tags/{resourceArn}` endpoint; tag and untag return `204` with an empty body.
- Image builds are not yet supported: `CreateImage` and `StartImagePipelineExecution` fail with `UnsupportedOperation` (`400`).
