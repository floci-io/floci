# AWS Control Catalog

Floci emulates the AWS Control Catalog REST JSON surface used by governance workflows.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `GetControl` | Returns catalog metadata for a supported control (`POST /get-control`) |
| `ListControls` | Lists global controls with filtering and pagination (`POST /list-controls`) |
| `ListControlMappings` | Lists what the controls map to, by control, common control or type (`POST /list-control-mappings`) |
| `ListDomains` | Lists the domains of the catalog (`POST /domains`) |
| `ListObjectives` | Lists the objectives, all or those of one domain (`POST /objectives`) |
| `ListCommonControls` | Lists the common controls, all or those of one objective (`POST /common-controls`) |
<!-- floci:actions:end -->

`ListDomains`, `ListObjectives` and `ListCommonControls` return AWS's catalog, the same in every account: 13 domains, 54 objectives and 222 common controls, with AWS's identifiers, names and descriptions, copied from [answers recorded with AWS](https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/controlcatalog). `ObjectiveFilter` takes one domain and `CommonControlFilter` one objective; several are a `ValidationException`, and an unknown one gives an empty list. A page holds up to 100 items, which is also the size when `maxResults` is left out.

`ListControls` and `GetControl` return 1,314 of AWS's controls from the same source: those implemented by an AWS Config rule or a Security Hub control, and five proactive ones. Floci adds five preventive resource control policy (RCP) controls, and `GetControl` also knows `AWS-GR_RESTRICT_ROOT_USER` and `AWS-GR_RESTRICT_ROOT_USER_ACCESS_KEYS`. The names and descriptions of these seven are Floci's. `GetControl` accepts a Control Tower ARN ending in a control's alias, such as `AWS-GR_ENCRYPTED_VOLUMES`, and an unknown control is a `ResourceNotFoundException`.

AWS's Regions and parameters are known for 20 controls. For any other AWS Config or Security Hub control, `GetControl` gives the Region of the request as the deployable one, and leaves `Parameters` out when the control takes some.

`ListControlMappings` returns what a control maps to, and filters by control, common control and mapping type. AWS publishes only part of this data, so Floci's answers are incomplete:

- 20 controls have all their mappings: frameworks, common controls and related controls.
- Other Security Hub controls have only their `CRI-Profile-v2.2` items, where the [Security Hub user guide](https://docs.aws.amazon.com/securityhub/latest/userguide/securityhub-controls-reference.html) gives any.
- All other controls return an empty list, although AWS may have mappings for them.

The implementation distinguishes service control policies, resource control policies, and AWS Config rule controls because callers use `Implementation.Type` to choose valid recovery operations. In particular, AWS Control Tower does not support `ResetEnabledControl` for controls implemented with SCPs.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_CONTROLCATALOG_ENABLED` | `true` | Enable or disable Control Catalog |

See the [AWS Control Catalog API Reference](https://docs.aws.amazon.com/controlcatalog/latest/APIReference/Welcome.html).
