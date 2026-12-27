# AWS Control Catalog

Floci emulates the AWS Control Catalog REST JSON surface used by governance workflows.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `GetControl` | Returns catalog metadata for a supported control (`POST /get-control`) |
| `ListControls` | Lists global controls with filtering and pagination (`POST /list-controls`) |
| `ListDomains` | Lists the domains of the catalog (`POST /domains`) |
| `ListObjectives` | Lists the objectives, all or those of one domain (`POST /objectives`) |
| `ListCommonControls` | Lists the common controls, all or those of one objective (`POST /common-controls`) |
<!-- floci:actions:end -->

`ListDomains`, `ListObjectives` and `ListCommonControls` return AWS's catalog, the same in every account: 13 domains, 54 objectives and 222 common controls, with AWS's identifiers, names and descriptions, copied from [answers recorded with AWS](https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/controlcatalog). `ObjectiveFilter` takes one domain and `CommonControlFilter` one objective; several are a `ValidationException`, and an unknown one gives an empty list. A page holds up to 100 items, which is also the size when `maxResults` is left out.

`ListControlMappings` is not served, because AWS does not publish the mappings of the controls listed here.

`GetControl` validates the control ARN and returns `ResourceNotFoundException` for a well-formed control ARN that is not in the local catalog. The local catalog includes the preventive RCP controls and legacy Control Tower controls required by Cloud Launchpad Enterprise governance recovery.

The implementation distinguishes service control policies, resource control policies, and AWS Config rule controls because callers use `Implementation.Type` to choose valid recovery operations. In particular, AWS Control Tower does not support `ResetEnabledControl` for controls implemented with SCPs.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CONTROLCATALOG_ENABLED` | `true` | Enable or disable Control Catalog |

See the [AWS Control Catalog API Reference](https://docs.aws.amazon.com/controlcatalog/latest/APIReference/Welcome.html).
