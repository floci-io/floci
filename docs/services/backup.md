# AWS Backup

**Protocol:** REST JSON  
**Endpoint:** `http://localhost:4566/`  
**Credential scope:** `backup`

## Supported Actions

### Backup Vaults

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateBackupVault` | `PUT` | `/backup-vaults/{backupVaultName}` | Create a backup vault |
| `DescribeBackupVault` | `GET` | `/backup-vaults/{backupVaultName}` | Describe a backup vault |
| `DeleteBackupVault` | `DELETE` | `/backup-vaults/{backupVaultName}` | Delete an empty backup vault, locked or not |
| `ListBackupVaults` | `GET` | `/backup-vaults/` | List all backup vaults; honours the `vaultType` filter |
| `CreateLogicallyAirGappedBackupVault` | `PUT` | `/logically-air-gapped-backup-vaults/{backupVaultName}` | Create a logically air-gapped vault, `AVAILABLE` at once; `DescribeBackupVault` reports its `VaultType`, `VaultState`, retention and a compliance lock whose `LockDate` is the creation date |

### Backup Vault Access Policy

| Action | Method | Path | Description |
|---|---|---|---|
| `PutBackupVaultAccessPolicy` | `PUT` | `/backup-vaults/{backupVaultName}/access-policy` | Attach a resource policy to a vault |
| `GetBackupVaultAccessPolicy` | `GET` | `/backup-vaults/{backupVaultName}/access-policy` | Read a vault's resource policy |
| `DeleteBackupVaultAccessPolicy` | `DELETE` | `/backup-vaults/{backupVaultName}/access-policy` | Remove a vault's resource policy |

With IAM enforcement enabled, the stored policy is the vault's resource-based policy: IAM evaluates it beside
the caller's own policies for a request on the vault, so an explicit `Deny` in it refuses the request. AWS
honours one cross-account grant in a vault policy, `backup:CopyIntoBackupVault`, and rejects every other
request from another account whatever the policy says. Floci does not refuse the others yet: a vault policy
that allows another account any action lets that account call it. See
[Resource-based policies](iam.md#resource-based-policies) for the rules.

### Backup Vault Notifications

| Action | Method | Path | Description |
|---|---|---|---|
| `PutBackupVaultNotifications` | `PUT` | `/backup-vaults/{backupVaultName}/notification-configuration` | Send vault events to an SNS topic |
| `GetBackupVaultNotifications` | `GET` | `/backup-vaults/{backupVaultName}/notification-configuration` | Read a vault's notification configuration |
| `DeleteBackupVaultNotifications` | `DELETE` | `/backup-vaults/{backupVaultName}/notification-configuration` | Remove a vault's notification configuration |

### Backup Vault Lock

| Action | Method | Path | Description |
|---|---|---|---|
| `PutBackupVaultLockConfiguration` | `PUT` | `/backup-vaults/{backupVaultName}/vault-lock` | Apply a governance or compliance lock |
| `DeleteBackupVaultLockConfiguration` | `DELETE` | `/backup-vaults/{backupVaultName}/vault-lock` | Remove a lock that is still changeable |

### Backup Plans

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateBackupPlan` | `PUT` | `/backup/plans/` | Create a backup plan with rules |
| `GetBackupPlan` | `GET` | `/backup/plans/{backupPlanId}/` | Get backup plan details |
| `UpdateBackupPlan` | `POST` | `/backup/plans/{backupPlanId}` | Update a backup plan |
| `DeleteBackupPlan` | `DELETE` | `/backup/plans/{backupPlanId}` | Delete a backup plan (fails if selections exist) |
| `ListBackupPlans` | `GET` | `/backup/plans/` | List all backup plans |

### Backup Selections

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateBackupSelection` | `PUT` | `/backup/plans/{backupPlanId}/selections/` | Assign resources to a backup plan |
| `GetBackupSelection` | `GET` | `/backup/plans/{backupPlanId}/selections/{selectionId}` | Get selection details |
| `DeleteBackupSelection` | `DELETE` | `/backup/plans/{backupPlanId}/selections/{selectionId}` | Remove a resource selection |
| `ListBackupSelections` | `GET` | `/backup/plans/{backupPlanId}/selections/` | List selections for a plan |

### Backup Jobs

| Action | Method | Path | Description |
|---|---|---|---|
| `StartBackupJob` | `PUT` | `/backup-jobs` | Start an on-demand backup job |
| `DescribeBackupJob` | `GET` | `/backup-jobs/{backupJobId}` | Get backup job status |
| `StopBackupJob` | `POST` | `/backup-jobs/{backupJobId}` | Stop a running backup job |
| `ListBackupJobs` | `GET` | `/backup-jobs/` | List backup jobs with optional filters |

### Recovery Points

| Action | Method | Path | Description |
|---|---|---|---|
| `DescribeRecoveryPoint` | `GET` | `/backup-vaults/{backupVaultName}/recovery-points/{recoveryPointArn}` | Describe a recovery point |
| `ListRecoveryPointsByBackupVault` | `GET` | `/backup-vaults/{backupVaultName}/recovery-points/` | List recovery points in a vault |
| `DeleteRecoveryPoint` | `DELETE` | `/backup-vaults/{backupVaultName}/recovery-points/{recoveryPointArn}` | Delete a recovery point |

### Audit Manager: Frameworks

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateFramework` | `POST` | `/audit/frameworks` | Create a framework of controls; deployed at once |
| `DescribeFramework` | `GET` | `/audit/frameworks/{frameworkName}` | Describe a framework and its controls as sent |
| `UpdateFramework` | `PUT` | `/audit/frameworks/{frameworkName}` | Replace the description or the controls sent |
| `DeleteFramework` | `DELETE` | `/audit/frameworks/{frameworkName}` | Delete a framework |
| `ListFrameworks` | `GET` | `/audit/frameworks` | List frameworks; pages with `MaxResults` and `NextToken` |

### Audit Manager: Report Plans

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateReportPlan` | `POST` | `/audit/report-plans` | Create a report plan; deployed at once |
| `DescribeReportPlan` | `GET` | `/audit/report-plans/{reportPlanName}` | Describe a report plan with AWS's defaults |
| `UpdateReportPlan` | `PUT` | `/audit/report-plans/{reportPlanName}` | Replace the description, delivery channel or report setting sent |
| `DeleteReportPlan` | `DELETE` | `/audit/report-plans/{reportPlanName}` | Delete a report plan |
| `ListReportPlans` | `GET` | `/audit/report-plans` | List report plans; pages with `MaxResults` and `NextToken` |

### Restore Testing

| Action | Method | Path | Description |
|---|---|---|---|
| `CreateRestoreTestingPlan` | `PUT` | `/restore-testing/plans` | Create a restore testing plan; stored, never run |
| `GetRestoreTestingPlan` | `GET` | `/restore-testing/plans/{planName}` | Get a plan with AWS's defaults |
| `UpdateRestoreTestingPlan` | `PUT` | `/restore-testing/plans/{planName}` | Replace the members sent |
| `DeleteRestoreTestingPlan` | `DELETE` | `/restore-testing/plans/{planName}` | Delete a plan |
| `ListRestoreTestingPlans` | `GET` | `/restore-testing/plans` | List plans; pages with `MaxResults` and `NextToken` |
| `CreateRestoreTestingSelection` | `PUT` | `/restore-testing/plans/{planName}/selections` | Choose the resources of one type a plan restores |
| `GetRestoreTestingSelection` | `GET` | `/restore-testing/plans/{planName}/selections/{selectionName}` | Get a selection |
| `UpdateRestoreTestingSelection` | `PUT` | `/restore-testing/plans/{planName}/selections/{selectionName}` | Replace the members sent |
| `DeleteRestoreTestingSelection` | `DELETE` | `/restore-testing/plans/{planName}/selections/{selectionName}` | Delete a selection |
| `ListRestoreTestingSelections` | `GET` | `/restore-testing/plans/{planName}/selections` | List a plan's selections; pages with `MaxResults` and `NextToken` |

### Region Settings

| Action | Method | Path | Description |
|---|---|---|---|
| `DescribeRegionSettings` | `GET` | `/account-settings` | Which resource types Backup protects and manages in the Region |
| `UpdateRegionSettings` | `PUT` | `/account-settings` | Turn resource types on or off |

### Tagging

| Action | Method | Path | Description |
|---|---|---|---|
| `ListTags` | `GET` | `/tags/{resourceArn}` | List tags on a vault, backup plan, framework, report plan or restore testing plan |
| `TagResource` | `POST` | `/tags/{resourceArn}` | Add tags to a vault, backup plan, framework, report plan or restore testing plan |
| `UntagResource` | `POST` | `/untag/{resourceArn}` | Remove tags from a vault, backup plan, framework, report plan or restore testing plan |

A successful `TagResource` or `UntagResource` answers `200` with an empty body on every Backup
resource, as AWS was probed to. AWS also sends `Content-Type: application/json` with that empty
body; Floci sends none, which the SDKs do not read.

#### Tag request checks

`TagResource` and `UntagResource` check the request the same way on a vault, a backup plan, a
framework and a report plan, as AWS was probed to on each of them, before any tag is stored;
nothing in a refused request is stored. A member of the wrong JSON type is refused first with
`SerializationException`: a number or a boolean as a tag value or key answers `NUMBER_VALUE can
not be converted to a String` (`TRUE_VALUE`, `FALSE_VALUE`), an object `Start of structure or map
found where not expected.`, a list `Start of list found where not expected`, a scalar `Tags`
`Expected map or null` and a scalar `TagKeyList` `Expected list or null`. Floci sends these in
its `{"__type":...,"message":...}` body; AWS's has `Message` alone. The rest are answered in the
`{"Code":...,"Context":null,"Message":...,"Type":null}` body AWS gives them:

| Condition | Error | Message | `Code` |
|---|---|---|---|
| `TagResource` with no `Tags`, or `"Tags":null` | `MissingParameterValueException` | `Tags is null` | `ERROR_4903` |
| `TagResource` with a null tag value | `InvalidParameterValueException` | `Invalid tag value, tag values must be non-null` | `ERROR_3028` |
| `TagResource` with `"Tags":{}` | `InvalidParameterValueException` | `At least one tag must be specified` | `ERROR_3903` |
| `UntagResource` with no `TagKeyList`, or `"TagKeyList":null` | `MissingParameterValueException` | `Tags is null` | `ERROR_4905` |
| `UntagResource` with a null tag key | `InvalidParameterValueException` | `Invalid tag key, tag keys must be non-null` | `ERROR_3027` |
| `UntagResource` with `"TagKeyList":[]` | `InvalidParameterValueException` | `At least one tag must be specified` | `ERROR_3908` |

These are checked before the ARN is looked up, so a malformed request on an ARN that names
nothing gets one of these answers rather than `ResourceNotFoundException` (inferred: AWS was
probed on resources that exist).

### Other

| Action | Method | Path | Description |
|---|---|---|---|
| `GetSupportedResourceTypes` | `GET` | `/supported-resource-types` | List resource types supported for backup |

## Plan Tags

`CreateBackupPlan` stores `BackupPlanTags`. `TagResource`, `ListTags` and `UntagResource`
accept the plan ARN returned at creation. Adding tags merges keys, an existing key's value
is replaced, and removing absent keys is harmless. Tags survive plan updates and are stored
with the plan in persistent modes. Plans stored before tag support start with an empty tag map.

## Job Lifecycle

Backup jobs transition through states automatically after `StartBackupJob`:

```
CREATED → RUNNING (after ~1 s) → COMPLETED (after job-completion-delay-seconds)
```

When a job reaches `COMPLETED`:
- A recovery point is created in the target vault
- The vault's `NumberOfRecoveryPoints` counter is incremented
- `StopBackupJob` on a `CREATED` or `RUNNING` job transitions it to `ABORTING → ABORTED`

The completion delay is configurable:

```bash
FLOCI_SERVICES_BACKUP_JOB_COMPLETION_DELAY_SECONDS=3
```

Use a shorter delay (e.g. `1`) in test environments to speed up job-completion assertions.

On startup, persisted `CREATED`, `RUNNING` and `ABORTING` jobs resume in their owning
account and original region. Existing completion deadlines are retained; older jobs without
one use their creation time plus the configured delay. A `CREATED` job whose start window
has elapsed becomes `EXPIRED`. Terminal jobs are not restarted and cannot be stopped.

Completion writes a stable recovery point before marking the job `COMPLETED`. Recovery
after an interrupted completion reuses that point without changing its original creation
date, and reconciles the vault count only on this retry path. A new point increments the
count without scanning the recovery-point store. Completion and recovery-point deletion
share the vault monitor so retention checks, deletion and count updates stay consistent.

New jobs persist the vault's internal `FlociVaultId` before scheduling.
Completion requires the original vault ARN and captured id, so deleting and recreating a
vault with the same name and ARN, even within one second, fails the old job without writing
a point or notifying the replacement. Legacy jobs without `FlociVaultId` accept only a vault
no newer than the job; historical dates cannot prove that a same-second vault is the original
incarnation. Recovery never
fills a missing job id from the currently resolved vault. The internal identity field stays
in persisted JSON but is omitted from `DescribeBackupJob` and `ListBackupJobs` responses.
Successful resumed completions use the existing SNS notification path and event filter;
publish failures do not undo the job or recovery point.

## Supported Resource Types

`GetSupportedResourceTypes` returns the 19 resource types of AWS's recorded answer, the ones
`DescribeRegionSettings` starts with opted in:

`Aurora`, `CloudFormation`, `DSQL`, `DocumentDB`, `DynamoDB`, `EBS`, `EC2`, `EFS`, `EKS`, `FSx`, `Neptune`, `RDS`,
`Redshift`, `Redshift Serverless`, `S3`, `SAP HANA on Amazon EC2`, `Storage Gateway`, `Timestream`, `VirtualMachine`

Actual backup is simulated — no data is read from or written to the referenced resources.

## Constraints

- **DeleteBackupVault** returns `InvalidRequestException` (400) if the vault contains recovery points.
- **DeleteBackupPlan** returns `InvalidRequestException` (400) if the plan has active selections.
- **CreateBackupVault** returns `AlreadyExistsException` (400) on duplicate vault names within the same region.
- **Vault Lock has two modes, and `ChangeableForDays` selects them -- in the direction
  that reads backwards.** *Present* means **compliance** mode: `LockDate` is set that many
  days ahead, the lock can still be changed or deleted before it, and on and after it both
  `PutBackupVaultLockConfiguration` and `DeleteBackupVaultLockConfiguration` return
  `InvalidRequestException` (400). *Absent* means **governance** mode: no `LockDate` is
  set and the lock can be changed or removed at any time. `ChangeableForDays` below 3 is
  rejected, matching AWS's 72-hour cooling-off period; retention days below 1 are rejected.
- **A lock does not stop the vault being deleted.** It protects the recovery points, so an
  empty vault can be deleted even under a compliance lock. The non-empty rule above is the
  one that refuses.
- **What the lock actually enforces, in both directions.**
  `DeleteRecoveryPoint` returns `InvalidRequestException` (400) for a recovery point younger
  than `MinRetentionDays` while the vault is locked, and `StartBackupJob` returns
  `InvalidParameterValueException` (400) when the lifecycle's `DeleteAfterDays` falls outside
  `[MinRetentionDays, MaxRetentionDays]`, **including when the lifecycle is omitted and the
  lock sets a maximum** -- retaining indefinitely is the largest retention there is, so it
  exceeds every finite ceiling, and waving it through would leave the ceiling bypassable by
  dropping one member. An absent lifecycle under a minimum-only lock is accepted, because a
  floor is satisfied by indefinite retention. That scoping is Floci's reading rather than a
  quotation: the reference states the rule for a lifecycle outside the window and does not
  spell out the absent case. Both are the documented purpose of the lock: it
  "prevents the deletion of recovery points before their retention periods expire", and
  "backup jobs will fail if the lifecycle policy of the backup plan is outside the vault
  lock's retention period". **Governance mode enforces here exactly as compliance mode
  does.** On real AWS a principal holding `backup:DisableGovernanceRetention` can override a
  governance lock; Floci does not model that permission, so it does not grant the override.
  That is stricter than AWS for that one privileged caller and identical for every other.
- **The Vault Lock day limits are per field, because AWS documents them per field.**
  `ChangeableForDays` must be 3 or greater and at most 36,500. `MaxRetentionDays` is at
  most 36,500. `MinRetentionDays` has a documented minimum of 1 day and **no documented
  maximum**, so Floci applies none: bounding it would risk refusing a value real AWS
  accepts. `MaxRetentionDays` below `MinRetentionDays` is rejected when both are
  supplied.
- **PutBackupVaultNotifications** rejects any `BackupVaultEvents` value outside the
  documented set with `InvalidParameterValueException` (400), rather than storing it. All
  30 documented values are accepted, including the ones AWS marks deprecated.
- **A missing parameter and an empty one are different errors.**
  `PutBackupVaultNotifications` returns `MissingParameterValueException` (400) when
  `SNSTopicArn` or `BackupVaultEvents` is absent, which is the error AWS lists in that
  operation's Errors section, and `InvalidParameterValueException` (400) when one is
  present but unusable (`"SNSTopicArn": ""`, or `"BackupVaultEvents": []`). An SDK maps
  the two onto different typed exceptions. The reference names the absent case; the
  present-but-unusable one is Floci's reading, not a quotation.
- **`PutBackupVaultAccessPolicy` accepts a request that omits `Policy`.** AWS documents
  `Policy` as `Required: No`, so refusing one would fail a call real AWS accepts. What
  AWS then stores is **not documented, and we have not measured it**; Floci **clears**
  the stored policy, so a subsequent `GetBackupVaultAccessPolicy` returns
  `ResourceNotFoundException` (400). That is a deliberate choice rather than an observed
  AWS behaviour: it leaves the vault carrying exactly the policy the request carried,
  instead of retaining one the caller did not send. A `Policy` that is present but empty
  is a different case and is rejected with `InvalidParameterValueException` (400).
- **`Policy` must be a JSON object.** A document that does not parse, or parses to
  something other than an object, is rejected with `InvalidParameterValueException` (400)
  rather than stored. Syntax only: Floci does not evaluate what the document grants.
- **`SNSTopicArn` must be a JSON string.** A number or boolean is rejected with
  `InvalidParameterValueException` (400) rather than coerced, so a request carrying
  `"SNSTopicArn": 123` fails instead of storing the topic `"123"`.
- Deleting an access policy or notification configuration that was never set is a no-op,
  so a destroy re-run does not fail.
- **A vault's policy and notification configuration are keyed per vault, not per vault
  name**, so a vault carries only the configuration applied to it. Reusing a deleted vault's
  name therefore starts clean, and cleaning up a deleted vault cannot reach a configuration
  belonging to a later vault of the same name. Deleting a vault removes both, dependents
  first: the three stores have no transaction between them, and that order keeps any
  observable intermediate state a vault without configuration rather than a configuration
  without a vault.
- The access policy and notification configuration are **not** returned by
  `DescribeBackupVault`, matching AWS: each is reachable only through its own `Get`
  operation. The lock fields (`Locked`, `LockDate`, `MinRetentionDays`,
  `MaxRetentionDays`) are on the vault, also matching AWS. A standard vault reports
  `VaultType` `BACKUP_VAULT` in `DescribeBackupVault` and `ListBackupVaults`.
- **`ListBackupJobs` narrows on its four time bounds.** `createdAfter`, `createdBefore`,
  `completeAfter` and `completeBefore` (the wire names; the SDK members are `byCreatedAfter` and so
  on) are applied before the page is cut, and a `NextToken` is bound to the window it was issued for.
  Each bound includes its own endpoint, so a bound set to a job's own creation or completion instant
  still returns that job. AWS names the four filters without saying whether the edge belongs to the
  window; the inclusive reading is the one EMR Containers takes for the same pair of bounds. A job that
  has not finished has no `CompletionDate`, so a request bounded by completion leaves it out rather
  than reading the absence as an instant. AWS describes the completion bounds as a date in Unix format
  and UTC, and the creation bounds as a date without a stated format; Floci accepts epoch seconds and
  ISO 8601, which is what the SDK sends, and returns `InvalidParameterValueException` (400) for
  anything else. `byParentJobId` and `byMessageCategory` are not applied, because Floci records no
  parent job and no message category for a job, and `byAccountId` narrows nothing, because a listing
  already reaches only the caller's jobs.

## Restore Testing and Region Settings

Restore testing plans and selections are stored, never run: no schedule fires, no recovery point is picked and nothing
is restored, so `LastExecutionTime`, `ScheduleStatus` and `LastScheduleStatusUpdateTime` are always null. The answers
follow AWS's recorded ones (`wire/backup` in `aws/aws-emulator-evaluation-suite`).

- A plan's ARN is `arn:aws:backup:{region}:{account}:restore-testing-plan:{name}-{uuid}`. AWS's defaults are filled in:
  `StartWindowHours` 24, `ScheduleExpressionTimezone` `Etc/UTC`, `SelectionWindowDays` 30 and `ExcludeVaults` `[]`.
- A selection's defaults are `ProtectedResourceArns` `["*"]`, empty `StringEquals` and `StringNotEquals`, empty
  `RestoreMetadataOverrides` and `ValidationWindowHours` 0.
- Refusals carry `{"Code":...,"Message":...}` with AWS's `ERROR_RT_...` code and wording, for names, the schedule and
  its timezone, windows, vault and resource ARNs, tag values, resource types and conditions. A member AWS's model
  requires or enumerates is refused with a `ValidationException`. These were probed in `us-east-1` on 2026-12-23.
- `ScheduleExpression` takes any `cron(...)`, as AWS does: `cron(99 99 ? * * *)` is accepted and `at(...)` refused.
- An update keeps every member left out, those of `RecoveryPointSelection` included. `ProtectedResourceConditions` is
  replaced whole: a list left out of it is emptied.
- An integer member drops a fraction (`7.5` is stored as `7`), and one too large for an integer is refused with the
  member's range.
- `TagResource` on a plan refuses a value over 256 characters with `ERROR_3030`, where a create answers `ERROR_RT_0040`.
- Creating a plan again under the same name and `CreatorRequestId` answers the first one. Any other create under a
  name in use is refused.
- A plan that still holds selections is not deleted: `InvalidRequestException`, `ERROR_RT_7000`. Deleting a plan that
  does not exist, or a selection its plan does not hold, answers `204`.
- `RestoreMetadataOverrides` keys are checked for `EC2` only. The keys AWS allows for other types are not known here, so
  theirs are stored as sent.
- Floci's reading, not checked on AWS: a repeated create answers the first plan even when the rest of the request
  differs, a selection's `CreatorRequestId` works as a plan's does, and which refusal comes first when a request breaks
  several rules.
- IAM checks a request that names a plan against the ARN the plan is stored under, and an `aws:ResourceTag` condition
  reads the plan's tags.
- `DescribeRegionSettings` starts with the 19 resource types of AWS's recorded answer opted in, `DynamoDB` and `EFS`
  managed in full, and `ResourceTypeOptInIncremental` null. Some accounts also answer five `BackupExternal-*` types;
  `UpdateRegionSettings` takes those, and they are answered once set. It keeps the types left out and refuses unknown
  ones. The settings are kept per account and Region, and no backup job consults them.
- `GetRestoreTestingInferredMetadata` is not served.

## Frameworks and Report Plans

Backup Audit Manager frameworks and report plans are stored, never evaluated or run: no control
is checked against a resource and no report is produced. The answers and refusals below were
probed against AWS; anything marked (inferred) was not.

**Deployment.** AWS deploys a framework or report plan in the background: Describe answers
`CREATE_IN_PROGRESS`, `UPDATE_IN_PROGRESS` or `DELETE_IN_PROGRESS` for 5 to 30 seconds, and a
change meanwhile is refused with `ConflictException`. Floci deploys at once, as it does vaults:
Describe and List answer `DeploymentStatus` `COMPLETED`, a framework's `FrameworkStatus` is
`ACTIVE`, and no change is refused as in progress. On an account that records nothing in AWS
Config, AWS settles a framework at `FAILED` and `INACTIVE`; Floci answers the state of an
account that records the resources its controls govern. Clients that poll Describe until a
terminal state, such as the Terraform provider, see it on the first poll.

### Frameworks

- `CreateFramework` answers `FrameworkName` and `FrameworkArn`,
  `arn:aws:backup:{region}:{account}:framework:{name}-{uuid}`. `FrameworkTags` are stored with it.
- `DescribeFramework` answers the controls as sent: `ControlInputParameters` is `[]` when none
  were sent, `ControlScope` is null when none was sent, and a member a sent scope leaves out is
  null. `IdempotencyToken` is always null, as on AWS, even for a framework created with one.
- AWS scopes the controls that report on resources to a list of resource types when the scope
  sent names none (no scope, `{}`, or tags only); Floci does the same, keeping the IDs and tags
  sent:
    - `BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN`, `BACKUP_RESOURCES_PROTECTED_BY_BACKUP_VAULT_LOCK`,
      `BACKUP_LAST_RECOVERY_POINT_CREATED`, `BACKUP_RESOURCES_PROTECTED_BY_CROSS_REGION` and
      `BACKUP_RESOURCES_PROTECTED_BY_CROSS_ACCOUNT`: `RDS`, `S3`, `Aurora`, `EFS`, `EC2`,
      `Storage Gateway`, `EBS`, `DynamoDB`, `FSx`, `VirtualMachine`.
    - `RESTORE_TIME_FOR_RESOURCES_MEET_TARGET`: the same without `Storage Gateway` and
      `VirtualMachine`.
    - The other controls keep the scope as sent. Only the absent scope was probed for the
      controls other than `BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN`; that `{}` and tags-only
      scopes get the types too is (inferred) for them.
- A control's parameters are kept in the order sent. AWS answered the parameters of some
  controls in another order; the order carries no meaning, and the Terraform provider reads them
  as a set.
- `ListFrameworks` answers `CreationTime`, `DeploymentStatus`, `FrameworkArn`,
  `FrameworkDescription`, `FrameworkName` and `NumberOfControls`, in name order (the order AWS
  answered in every probe). `MaxResults` runs from 1 to 1000, the default; `NextToken` is null on
  the last page.
- `UpdateFramework` replaces the description and the controls it sends and keeps what it leaves
  out. It answers `CreationTime`, `FrameworkArn` and `FrameworkName`.
- `DeleteFramework` answers 200 with an empty body.
- A create that repeats an `IdempotencyToken` with the same name and exactly the same controls
  answers the existing framework. With another name, or controls that differ in anything,
  even the order of a scope's resource types, it is refused as a duplicate. Which members besides
  the name and controls count is (inferred).
- Two frameworks cannot hold the same controls: a create, or an update of another framework,
  with the controls of an existing one is refused. The order of the controls and of a scope's
  resource types does not matter; that the order of a control's parameters and of a scope's
  resource IDs does not matter either is (inferred). Scope tags compare key by key, so
  `{"a=b":"c"}` and `{"a":"b=c"}` are different scopes.
- IAM checks `DescribeFramework`, `UpdateFramework` and `DeleteFramework` against the ARN the
  framework of that name is stored under, so a statement naming the exact ARN applies and an
  `aws:ResourceTag` condition reads the framework's tags. The same holds for report plans.

### Report plans

- `CreateReportPlan` answers `ReportPlanName`, `ReportPlanArn`
  (`arn:aws:backup:{region}:{account}:report-plan:{name}-{uuid}`) and `CreationTime`.
  `ReportPlanTags` are stored with it.
- `DescribeReportPlan` answers AWS's defaults: `Formats` `["CSV"]` when none (or `[]`) were
  sent, `S3KeyPrefix` null when not sent, `Accounts`, `FrameworkArns`, `OrganizationUnits` and
  `Regions` `[]` when not sent, `NumberOfFrameworks` the number of `FrameworkArns`, `ReportTiming`
  `{ReportFrequencyHours: 24, ReportStartHour: 0}`, and null `LastAttemptedExecutionTime` and
  `LastSuccessfulExecutionTime`.
- `ListReportPlans` answers each plan as Describe does, except that `Accounts`, `FrameworkArns`,
  `OrganizationUnits` and `Regions` are always null, as AWS answers them in a list; it keeps
  `NumberOfFrameworks`. Plans come in name order; `MaxResults` runs from 1 to 1000.
- `UpdateReportPlan` replaces each of the description, the delivery channel and the report
  setting it sends, whole, and keeps what it leaves out: a channel sent without `S3KeyPrefix`
  clears it, and a setting sent without `Regions` clears them. The template cannot change.
- `DeleteReportPlan` answers 200 with an empty body.
- A create that repeats an `IdempotencyToken` with the same name answers the existing plan
  (AWS answers a new `CreationTime` in that reply; Floci answers the stored one). With another
  name it is refused. Whether other members are compared is (inferred).
- `Regions` `["*"]` covers every Region, as AWS documents; `*` beside a Region is refused.
- Not checked, as on AWS: whether the S3 bucket exists, and whether a framework ARN in
  `FrameworkArns` names a framework. Not checked by Floci (inferred): the values in `Accounts`
  and `OrganizationUnits`.

### Refusals

Every refusal is a 400 with the error type in `X-Amzn-ErrorType` and AWS's body,
`{"Code":null,"Context":null,"Message":"...","Type":null}`; an `AlreadyExistsException` adds
`Arn` and `CreatorRequestId`, both null. AWS appends
`:http://internal.amazon.com/coral/com.amazonaws.services.cryo/` to the header's type; Floci
sends the type alone, which is what the SDKs read.

| Condition | Error | Message |
|---|---|---|
| No `FrameworkName` | `MissingParameterValueException` | `A framework name is required.` |
| A name that does not start with a letter or has characters other than letters, digits and `_` | `InvalidParameterValueException` | `Invalid framework name {name}. Framework names must be between 1 and 256 characters, start with a letter (A-Z and a-z), and consist only of letters, numbers (0-9), and underscores (_). Type a valid framework name.` (report plans: `report plan` in place of `framework`) |
| No controls, or `[]` | `MissingParameterValueException` | `A framework must have at least one control. Create a control.` |
| A control name AWS does not offer | `InvalidParameterValueException` | `You can't create the framework control {control} because it is unsupported.` |
| A parameter with no name, or one the control does not take | `InvalidParameterValueException` | `Parameter name-value pair must be either both empty or both non-empty in control {control}.` |
| `requiredRetentionDays` or `requiredFrequencyValue` not an integer | `InvalidParameterValueException` | `Parameter {parameter} in control {control} must be an integer.` |
| `requiredRetentionDays` below 1 | `InvalidParameterValueException` | `Parameter requiredRetentionDays in control {control} must be a positive integer.` (probed with -1; 0 is (inferred)) |
| `requiredFrequencyUnit` other than `hours` or `days` | `InvalidParameterValueException` | `Invalid parameter requiredFrequencyUnit in control {control}. Received {value} but expected one of [hours, days].` |
| `maxRestoreTime` not an integer | `InvalidParameterValueException` | `Parameter name-value pair must be either both empty or both non-empty in control maxRestoreTime.` (AWS names the parameter here) |
| A resource type in a scope other than the ten listed above, letter case included | `InvalidParameterValueException` | `Invalid compliance resource type {type} in control {control}.` |
| `RESOURCES_IN_LOGICALLY_AIR_GAPPED_VAULT` with no scope, or a scope that names no resource types | `InvalidParameterValueException` | `Invalid control scope {scope}. The control scope must include one or more resource types with or without a single tag key/value pair, or a combination of one resource type and one resource ID. Choose a valid control scope.`, the scope printed as `null` or as `ControlScope(complianceResourceIds=..., complianceResourceTypes=..., tags=...)` (`[]` for a scope sent with no types is (inferred)) |
| A framework name already used, the controls of another framework, or a reused token with another request | `AlreadyExistsException` | `A framework with these controls and configurations already exists in this account {account}. To create new framework {name}, change the number or scope of the controls.` |
| No `ReportPlanName` | `MissingParameterValueException` | `A report plan name is required.` |
| No `ReportDeliveryChannel` | `MissingParameterValueException` | `A report delivery channel is required.` |
| No `S3BucketName` in the channel | `MissingParameterValueException` | `An S3 bucket name is required.` |
| No `ReportSetting` | `MissingParameterValueException` | `A report setting is required.` |
| No `ReportTemplate` in the setting | `MissingParameterValueException` | `A report template is required.` |
| A template AWS does not offer | `InvalidParameterValueException` | `Invalid report template {template}. Supported report templates are RESOURCE_COMPLIANCE_REPORT, CONTROL_COMPLIANCE_REPORT, BACKUP_JOB_REPORT, COPY_JOB_REPORT, RESTORE_JOB_REPORT, RECOVERY_POINTS_REPORT, SCAN_JOB_REPORT. Type a valid report template.` |
| A format other than `CSV` and `JSON` | `InvalidParameterValueException` | `Invalid delivery format {format}. Choose one or both of the valid formats, JSON and/or CSV.` |
| A Region that is not an AWS Region, or `*` beside a Region | `InvalidParameterValueException` | `Invalid parameter Regions in this request.` |
| A compliance template (`RESOURCE_COMPLIANCE_REPORT`, `CONTROL_COMPLIANCE_REPORT`) without `FrameworkArns`, or with `[]` | `InvalidParameterValueException` | `A collection of framework ARNs is required.` |
| A compliance template with a value that is not a Backup framework ARN | `InvalidParameterValueException` | `Invalid framework ARN {value}. Make sure framework ARN is valid and try again.` |
| A job template with `FrameworkArns` | `InvalidParameterValueException` | `Invalid report coverage [{arn}, ...] for selected template {template}. Remove it and try again.` |
| An update that changes the template | `InvalidParameterValueException` | `A report plan template cannot be updated` |
| A report plan name already used | `AlreadyExistsException` | `Report plan with name {name} already exists in account {account} .` |
| A reused token with another report plan name | `InvalidParameterValueException` | `Idempotent token {token} has already been used in account {account}. Use a unique idempotent token.` |
| A name that names nothing | `ResourceNotFoundException` | `Framework {name} not found in account {account}.` or `Report plan {name} not found in account {account}.` |
| `ListTags`, `TagResource` or `UntagResource` on a framework or report plan ARN that names nothing | `ResourceNotFoundException` | `Cannot find resource`, with `Code` `ERROR_2902` |
| `ListReportPlans` `MaxResults` outside 1 to 1000 | `InvalidParameterValueException` | `Invalid max results {n}. Max results must be between 1 and 1,000 (inclusive). Choose a valid max results.` |
| A `NextToken` the list did not issue | `InvalidParameterValueException` | `Malformed Next Token` |

`ListFrameworks` with `MaxResults` below 1 answers `ValidationException`, `1 validation error
detected: Value '0' at 'maxResults' failed to satisfy constraint: Member must have value greater
than or equal to 1`, in the `{"__type":...,"message":...}` body Floci gives validation errors
(AWS's body has `message` alone); above 1000 the bound is (inferred) from the AWS model.

A member of the wrong JSON type is refused before anything else is checked, as AWS's REST JSON
deserializer refuses it, with `SerializationException`: a number or a boolean where a string goes
answers `NUMBER_VALUE can not be converted to a String` (`TRUE_VALUE`, `FALSE_VALUE`), a scalar
where a list goes `Expected list or null`, an object there `Start of structure or map found where
not expected.`, and a scalar where a structure goes `Expected null`. Floci sends these in its
`{"__type":...,"message":...}` body; AWS's has `Message` alone.

`TagResource` and `UntagResource` check `Tags` and `TagKeyList` the same way, on frameworks and
report plans as on vaults and backup plans; see [Tag request checks](#tag-request-checks).

A JSON `null` inside a list or a tag map gets past that check, as on AWS, and is refused like a
bad value, on create and on update:

| Where the null is | Refusal (`InvalidParameterValueException`) |
|-------------------|---------------------------------------------|
| `Regions` | `Invalid parameter Regions in this request.` |
| `Formats` | `Invalid delivery format null. Choose one or both of the valid formats, JSON and/or CSV.` |
| `ComplianceResourceTypes` | `Invalid compliance resource type null in control {control}.` |
| `ComplianceResourceIds` | `Invalid control scope ControlScope(complianceResourceIds=[null], ...). The control scope can include one or more resource types, a single tag key/value pair, or a combination of one resource type and one resource ID. Choose a valid control scope.` |
| A `FrameworkTags` or `ReportPlanTags` value | `Invalid tags for framework {name} on account {account}. Learn more (https://docs.aws.amazon.com/general/latest/gr/aws_tagging.html).` (`report plan` for a report plan) |

For a null in `FrameworkArns`, `FrameworkControls`, `ControlInputParameters` or a scope's `Tags`,
AWS answered `500` `InternalFailure` with `{"message":null}`. Floci refuses these with the client
error it gives a bad value there instead: `Invalid framework ARN null. ...`, `You can't create the
framework control null because it is unsupported.`, `Parameter name-value pair must be either
both empty or both non-empty in control {control}.`, and the `ComplianceResourceIds` message
above. For a null in `Accounts` or `OrganizationUnits`, AWS answered `AccessDeniedException` to an
account outside an organization, as it does for any value there. Floci refuses it with `Invalid
parameter Accounts in this request.` (`OrganizationUnits`), by analogy with `Regions` (inferred).

Where Floci differs or does not check:

- An update whose `ReportSetting` has no `ReportTemplate` is refused with the create's
  `A report template is required.`; in the probe AWS answered `AccessDeniedException`
  `Insufficient privileges to perform this action.`
- AWS's message gives names 1 to 256 characters, but it accepted a 257-character framework name,
  so Floci checks the grammar only. That report plan names are not limited either is (inferred).
  AWS then refuses that name on Describe, Update and Delete with `ValidationException` (`Member
  must have length less than or equal to 256`), so such a framework cannot be deleted; Floci
  serves it like any other.
- Values of parameters other than the four in the table are not checked (inferred). The resource
  types a scope may name are the ten that `BACKUP_RESOURCES_PROTECTED_BY_BACKUP_PLAN` accepted of
  every type `GetSupportedResourceTypes` answers; that no control accepts another is (inferred).
  Which of them each control accepts is not checked (AWS refuses `EBS` for
  `BACKUP_RECOVERY_POINT_ENCRYPTED` with `Invalid compliance resource type EBS in control
  BACKUP_RECOVERY_POINT_ENCRYPTED.`).
- When a scope names all ten resource types, AWS answers them in its own default order; Floci
  answers them in the order sent, as AWS does for fewer.

## Configuration

| Property | Env var | Default | Description |
|---|---|---|---|
| `floci.services.backup.enabled` | `FLOCI_SERVICES_BACKUP_ENABLED` | `true` | Enable / disable the service |
| `floci.services.backup.job-completion-delay-seconds` | `FLOCI_SERVICES_BACKUP_JOB_COMPLETION_DELAY_SECONDS` | `3` | Seconds from job start until `COMPLETED` |

## Not Yet Supported

- **Notification delivery, beyond `BACKUP_JOB_COMPLETED`.** When a backup job completes in a
  vault whose `BackupVaultEvents` include `BACKUP_JOB_COMPLETED`, Floci publishes one message to
  the configured `SNSTopicArn` with AWS's documented subject (`Notification from AWS Backup`), body
  (recovery point, resource and job ID) and message attributes (`EventType`, `State`, `AccountId`,
  `Id`, `StartTime`), so subscription filter policies on those attributes match. That is the only
  event delivered. Every other event --
  including `BACKUP_JOB_STARTED`, `BACKUP_JOB_SUCCESSFUL`, `BACKUP_JOB_FAILED` and all
  `RESTORE_JOB_*` and `COPY_JOB_*` events -- is stored and reported by
  `GetBackupVaultNotifications` but never published. A failed publish (for example, a topic that does not
  exist) is logged and dropped without affecting the job.
- Restore jobs (`StartRestoreJob`, `DescribeRestoreJob`, `ListRestoreJobs`)
- Copy jobs (`StartCopyJob`, `DescribeCopyJob`, `ListCopyJobs`)
- Report jobs (`StartReportJob`, `DescribeReportJob`, `ListReportJobs`): report plans are
  stored, but no report is produced or delivered
- Evaluating framework controls or compliance: frameworks are stored, never evaluated
- Legal holds
- Pagination tokens on list operations other than `ListBackupVaults` and `ListBackupPlans`

`ListBackupVaults` accepts `maxResults` from 1 to 1000 and returns `NextToken` when
more vaults remain. Pass it as `nextToken` with the same region and `vaultType`
filter to continue. Floci uses vault-name order and a page size of 1000 when the
size is omitted; AWS does not document a default order or page size.

`ListBackupPlans` also accepts `maxResults` from 1 to 1000. Floci uses plan-ID
order and defaults to 1000; AWS does not document a default order or page size.
Continue with `nextToken` in the same account and region, keeping `includeDeleted`
unchanged. Region and deletion-date filters apply before paging. Final pages omit
`NextToken`, and deleting or renaming the cursor plan does not skip the next plan.
`includeDeleted` defaults to false. When true, retained records include their
`DeletionDate`. Deleting a plan retains its listing metadata in the configured
storage backend. Deleted plans remain unavailable to Get, Update, tags and new
selections, and are omitted from default listings. Plans with active selections
cannot be deleted.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a backup vault
aws backup create-backup-vault \
  --backup-vault-name my-vault \
  --backup-vault-tags env=dev

# Describe the vault
aws backup describe-backup-vault \
  --backup-vault-name my-vault

# Create a backup plan
aws backup create-backup-plan \
  --backup-plan '{
    "BackupPlanName": "daily-backup",
    "Rules": [{
      "RuleName": "daily",
      "TargetBackupVaultName": "my-vault",
      "ScheduleExpression": "cron(0 12 * * ? *)",
      "StartWindowMinutes": 60,
      "CompletionWindowMinutes": 120
    }]
  }'

# Assign resources to the plan
aws backup create-backup-selection \
  --backup-plan-id <plan-id> \
  --backup-selection '{
    "SelectionName": "my-tables",
    "IamRoleArn": "arn:aws:iam::000000000000:role/backup-role",
    "Resources": ["arn:aws:dynamodb:us-east-1:000000000000:table/my-table"]
  }'

# Start an on-demand backup job
aws backup start-backup-job \
  --backup-vault-name my-vault \
  --resource-arn arn:aws:dynamodb:us-east-1:000000000000:table/my-table \
  --iam-role-arn arn:aws:iam::000000000000:role/backup-role

# Poll job status
aws backup describe-backup-job --backup-job-id <job-id>

# List recovery points
aws backup list-recovery-points-by-backup-vault \
  --backup-vault-name my-vault

# Tag a vault
aws backup tag-resource \
  --resource-arn arn:aws:backup:us-east-1:000000000000:backup-vault:my-vault \
  --tags team=platform

# List tags
aws backup list-tags \
  --resource-arn arn:aws:backup:us-east-1:000000000000:backup-vault:my-vault

# Untag a vault
aws backup untag-resource \
  --resource-arn arn:aws:backup:us-east-1:000000000000:backup-vault:my-vault \
  --tag-key-list team
```
