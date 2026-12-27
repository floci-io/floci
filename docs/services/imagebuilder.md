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

- Infrastructure configuration ARNs use the lowercase-normalized `name`, scoped to the request's account, Region, and partition: `arn:<partition>:imagebuilder:<region>:<account>:infrastructure-configuration/<normalized-name>`.
- `CreateInfrastructureConfiguration` and `UpdateInfrastructureConfiguration` require `clientToken` and enforce idempotency: retrying with the same token and identical parameters returns the original response, while reusing a token with different parameters fails with `IdempotentParameterMismatchException`.
- `GetInfrastructureConfiguration` returns `ResourceNotFoundException` (`404`) for an unknown ARN (matching what Terraform expects when detecting deleted resources).
- `TagResource`, `UntagResource`, and `ListTagsForResource` are served through the shared `/tags/{resourceArn}` endpoint.
- Image builds are not yet supported: `CreateImage` and `StartImagePipelineExecution` fail with `UnsupportedOperation` (`400`).
