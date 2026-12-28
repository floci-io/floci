# EC2 Image Builder

EC2 Image Builder (`imagebuilder`, REST JSON, API version `2019-12-02`) stores infrastructure configurations, components and resource tags per account and Region.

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
| `CreateComponent` | - |
| `GetComponent` | - |
| `ListComponents` | - |
| `ListComponentBuildVersions` | - |
| `DeleteComponent` | - |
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
- A component's document comes from `data`, or from an S3 object in Floci named by `uri`. It is checked as AWS checks it (schema version, phases, unique phase and step names, actions for the platform, declared parameters), but its steps are never run.
- Creating a component name and version again adds a build. A create that repeats the latest build fails with `ResourceAlreadyExistsException`; tags are not compared. Whether AWS compares `kmsKeyId` is not known, and Floci does not.
- `GetComponent` takes a build ARN, a version ARN, or one with trailing wildcards such as `1.x.x`, which names the latest match.
- There are no Amazon, shared or Marketplace components: `ListComponents` answers those owners with an empty list. `ImportComponent` and component policies are not supported.
- `TagResource`, `UntagResource`, and `ListTagsForResource` are served through the shared `/tags/{resourceArn}` endpoint.
- Image builds are not yet supported: `CreateImage` and `StartImagePipelineExecution` fail with `UnsupportedOperation` (`400`).
