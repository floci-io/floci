# Application Auto Scaling

**Protocol:** JSON 1.1 (`X-Amz-Target: AnyScaleFrontendService.*`)
**Endpoint:** `POST http://localhost:4566/`
**Signing name:** `application-autoscaling`

Application Auto Scaling is the API behind `aws_appautoscaling_target` and
`aws_appautoscaling_policy`, and is what scales ECS services, MSK broker storage,
DynamoDB capacity, Lambda provisioned concurrency, and similar resources.

It is **not** the same service as [Auto Scaling](autoscaling.md), which scales EC2
Auto Scaling groups over the Query protocol under the `autoscaling` signing name.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `RegisterScalableTarget` | Registers or updates a scalable target and returns its ARN |
| `DescribeScalableTargets` | Lists scalable targets in a namespace, optionally filtered |
| `DeregisterScalableTarget` | Deregisters a target and deletes its policies and alarms |
| `PutScheduledAction` | Creates or updates a scheduled action on any registered target; only ECS `at()` actions execute |
| `DescribeScheduledActions` | Lists scheduled actions with filters and pagination |
| `DeleteScheduledAction` | Deletes a scheduled action and cancels its pending occurrence |
| `PutScalingPolicy` | Creates or updates a scaling policy and its CloudWatch alarms |
| `DescribeScalingPolicies` | Lists scaling policies in a namespace, optionally filtered |
| `DeleteScalingPolicy` | Deletes a scaling policy and its CloudWatch alarms |
| `GetPredictiveScalingForecast` | Returns the load and capacity forecast of a predictive scaling policy |
| `DescribeScalingActivities` | Lists recorded capacity-change events for a scalable target |
| `ListTagsForResource` | Returns the tags on a scalable target |
| `TagResource` | Adds or overwrites tags on a scalable target |
| `UntagResource` | Removes tags from a scalable target |
<!-- floci:actions:end -->

## Pagination

`DescribeScalableTargets` accepts `MaxResults` from 1 to 50 and defaults to 50.
`DescribeScalingPolicies` accepts any positive `MaxResults` and defaults to 10; a page still holds at most 10 policies.
`DescribeScheduledActions` accepts `MaxResults` from 1 to 50 and defaults to 50.
It filters by resource, dimension, and up to 50 action names. A dimension requires a resource ID.
When more results remain, pass the returned `NextToken` with the same operation,
region, and filters to retrieve the next page. An invalid token returns
`InvalidNextTokenException`; an out-of-range page size returns `ValidationException`.
Tokens expire when the emulator restarts.

## Identity

A scalable target is keyed by the triple **(ServiceNamespace, ResourceId,
ScalableDimension)**. There is no separate identifier. `RegisterScalableTarget` is an
upsert on that triple: parameters you omit are left unchanged, matching AWS.

A scaling policy is keyed by that same triple plus `PolicyName`.

Both `ServiceNamespace` and `ScalableDimension` are validated against the AWS enums; an
unknown value returns `ValidationException`.

## ARN formats

The two ARN families deliberately use different service names, mirroring AWS:

```
ScalableTargetARN  arn:aws:application-autoscaling:<region>:<account>:scalable-target/<id>
PolicyARN          arn:aws:autoscaling:<region>:<account>:scalingPolicy:<uuid>:resource/<namespace>/<resourceId>:policyName/<name>
```

`ScalableTargetARN` is the tagging identifier. The Terraform AWS provider reads it from
`DescribeScalableTargets` into the resource's `arn` attribute and then passes it to
`ListTagsForResource` on every read, so it is always populated.

Under IAM enforcement, a request naming a target by its triple is checked on that ARN, and a
`RegisterScalableTarget` registering a new one on `scalable-target/*`, as its id is not assigned yet.

## CloudWatch alarms

A `TargetTrackingScaling` policy creates a real pair of CloudWatch alarms, exactly as AWS
does on your behalf:

```
TargetTracking-<resourceId>-AlarmHigh-<uuid>
TargetTracking-<resourceId>-AlarmLow-<uuid>
```

They are visible through `DescribeAlarms` and are deleted when the policy is deleted or
its scalable target is deregistered, exactly as on AWS.

Each alarm watches the CloudWatch metric it scales on, as real AWS's alarms do:

- A `CustomizedMetricSpecification` passes the caller's `Namespace`, `MetricName`,
  `Dimensions`, `Statistic` (defaulting to `Average`) and `Unit` straight onto the
  alarms, so data published under the identity the policy named is what the alarms
  read.
- `ECSServiceAverageCPUUtilization` maps onto the documented AWS/ECS service-level
  metric: `CPUUtilization` with the `ClusterName`/`ServiceName` dimensions taken from
  the resource ID, and `ECSServiceAverageMemoryUtilization` maps to `MemoryUtilization`
  the same way.
- `ALBRequestCountPerTarget` maps onto AWS/ApplicationELB `RequestCountPerTarget` with
  the `LoadBalancer`/`TargetGroup` dimensions encoded in the policy's `ResourceLabel`.
  The alarm reads the `Sum` statistic, the only valid one for that metric on CloudWatch
  (its data points are already the per-minute average across the group's targets).
- Any other predefined type keeps the service namespace's CloudWatch namespace under the
  type's own name, since that type's metric identity is not one Floci derives; push the
  metric under that name to exercise such a policy.

For `ecs` targets, the alarm is created with the same `ClusterName`/`ServiceName`
dimensions real AWS attaches to the metric, so a metric you push with
`cloudwatch:PutMetricData` using those dimensions is what the control loop below
evaluates against.

## Control loop (ECS services and EMR instance groups)

A background evaluator (ticking every ~10s) evaluates every CloudWatch alarm with
metric-math configuration, the two alarms above, and any hand-created alarm behind a
`StepScaling` policy, since AWS does not auto-create alarms for those, against the
metric data pushed via `PutMetricData`, transitioning `StateValue` the same way real
CloudWatch does, over the last `EvaluationPeriods` **complete** periods (the still-forming
current period is never counted, matching real CloudWatch). While an alarm is in `ALARM`,
its policy fires on every tick, not only the first transition. A scale-out blocked by
cooldown on one tick is retried on a later one instead of being dropped. For
`ScalableDimension=ecs:service:DesiredCount`, Floci calls the ECS `UpdateService` action
to actually change `desiredCount`, and for `elasticmapreduce:instancegroup:InstanceCount`,
the dimension of the targets an EMR cluster's automatic scaling policies register (see
[EMR](emr.md)), the EMR `ModifyInstanceGroups` action, both respecting
`MinCapacity`/`MaxCapacity` and `SuspendedState`.

- `TargetTrackingScaling` computes the new capacity as
  `ceil(current * metricValue / TargetValue)`. `DisableScaleIn` suppresses the scale-in
  direction only; the alarm still transitions.
- `StepScaling` resolves the matching `StepAdjustment` by comparing
  `metricValue - Threshold` against each step's interval bounds, then applies
  `AdjustmentType` (`ChangeInCapacity`, `PercentChangeInCapacity` with
  `MinAdjustmentMagnitude`, or `ExactCapacity`). As the user guide has it, "If the
  metric value is above the breach threshold, the lower bound is inclusive and the upper
  bound is exclusive. If the metric value is below the breach threshold, the lower bound
  is exclusive and the upper bound is inclusive"; a value right at the threshold is on the
  side the alarm's comparison breaches. A `PercentChangeInCapacity` that is not a whole
  number is rounded as the guide lists: toward zero, except that a change between 0 and 1
  is 1 and one between 0 and -1 is -1.
- **Cooldown** (`ScaleInCooldown`/`ScaleOutCooldown` for target tracking, `Cooldown` for
  step scaling) defaults to AWS's documented 300s ECS default when unset, not `0`. Per
  AWS's own cooldown semantics, a target tracking scale-out blocked by cooldown still
  proceeds immediately if the newly computed capacity is *larger* than what the last
  scale-out already applied. For step scaling, "the capacity added by the initiating
  scale-out activity is calculated as part of the desired capacity for the next scale-out
  activity": while the cooldown lasts, the step counts from the capacity the scale-out
  that started it counted from, so the same step again adds nothing and a larger one only
  the difference, as in the guide's example, where a step of 2 and then one of 3 add 2
  and then 1.
  Cooldown exists to stop flapping on small repeated moves, not to cap a sustained
  breach's climb toward `MaxCapacity`. Scale-in has no such carve-out and is simply
  blocked for the full cooldown window, same as AWS. An EMR instance group's policies,
  one per automatic scaling rule, also wait for the cooldown of whichever rule last
  resized the group, as [EMR](emr.md) describes; one held back changes nothing.
- When `TreatMissingData=breaching` reaches `ALARM` with no populated datapoint actually
  breaching (only missing periods pushed it there), the policy still fires: target
  tracking nudges capacity by one unit in the alarm's own direction (the only substitute
  that's guaranteed not to reverse direction), and step scaling resolves the step at
  `delta=0` (right at the alarm's own threshold).
- `TreatMissingData=ignore` keeps the alarm's current state rather than transitioning it,
  but if that current state is already `ALARM`, a deferred action still retries. "ignore"
  only means "don't let this gap change my state," not "stop trying to act."
- Every capacity change is recorded and visible through `DescribeScalingActivities`.
- No metric data pushed for the alarm's window means `INSUFFICIENT_DATA` and no action.
  Floci does not synthesize ECS CPU/memory metrics itself, so an operator (or a compat
  test) has to push them to exercise the loop, the same way a real CloudWatch agent
  would against real AWS.
- Scalable dimensions other than `ecs:service:DesiredCount` and
  `elasticmapreduce:instancegroup:InstanceCount` (MSK broker storage,
  DynamoDB capacity, Lambda provisioned concurrency, ...) remain stored but inert, as
  described below.

## Scheduled scaling

`PutScheduledAction` validates and stores `at()`, `rate()` and `cron()` schedules, an IANA
`Timezone`, and `StartTime`/`EndTime` for any registered target. Only `at(yyyy-MM-ddTHH:mm:ss)`
actions on `ecs:service:DesiredCount` execute; other stored actions are described but never fire.

A new action requires a schedule and a nonempty
`ScalableTargetAction` with `MinCapacity`, `MaxCapacity`, or both. Updating an action
preserves omitted whole fields. Supplying `ScalableTargetAction` replaces its configured
bounds, so a minimum-only update removes any previously configured maximum.

When due, an action changes its configured bounds and preserves the target's other bound.
Desired count is clamped into the resulting range. An in-range count stays unchanged.
Every successful occurrence records a `Successful` scaling activity, including unchanged
bounds. Failed attempts record a `Failed` activity with the error message.
A conflicting effective range fails without changing the target.

Completed actions remain visible. An explicit future schedule rearms an action while
preserving its ARN and creation time. A capacity-only update does not rearm it.
Deleting an action cancels it. Deregistering a target removes its actions.
`ScheduledScalingSuspended` skips due occurrences independently of dynamic suspension
and cooldowns. Resuming does not replay missed actions.

The worker runs every `floci.services.applicationautoscaling.scheduled-action-interval-seconds`
seconds, default `1`. The environment variable is
`FLOCI_SERVICES_APPLICATIONAUTOSCALING_SCHEDULED_ACTION_INTERVAL_SECONDS`.
Past schedules are accepted and retained inactive. Floci compares the deadline with the
current whole second: the current second is eligible, earlier seconds are inactive.
This cutoff approximates AWS timing. It does not model an AWS scheduling grace period.

Pending future actions survive restart in persistent, hybrid, and WAL modes. On startup,
overdue pending actions are skipped. Claimed and terminal occurrences are never replayed.
Execution claims are stored before effects. If ECS fails after bounds are stored, the new
bounds remain and that occurrence fails without retry. Stores do not share a transaction,
so execution has no exactly-once guarantee across crashes. Hybrid durability depends on
flush. The scheduler drains before lifecycle storage flush and reset.

Scheduled action ARNs use the `autoscaling` service and this resource path:
`scheduledAction:<uuid>:resource/ecs/service/<cluster>/<service>:scheduledActionName/<name>`.

## Service-linked roles

Every namespace but `elasticmapreduce` is scaled through a service-linked role of its own, and a
scalable target reports that role's ARN as its `RoleARN`:

```
arn:aws:iam::<account>:role/aws-service-role/<namespace>.application-autoscaling.amazonaws.com/AWSServiceRoleForApplicationAutoScaling_<Suffix>
```

Which namespaces have one, and the role's name, come from the "Service-linked role ARN reference"
of the Application Auto Scaling User Guide, and its principal is the namespace in front of
Application Auto Scaling's own, as "the service name and the service principal share the same
prefix". As on AWS, a `RoleARN` the request names is ignored for these
namespaces: a target registered or updated with a customer role, or with a role that does not
exist, still reports the service-linked role. Every register of such a target, an update included,
also creates that role in IAM when the account has none, as AWS does "if the role does not exist
already", so `GetRole` answers for the ARN the target reports.

The reference lists no role for Amazon EMR, so an `elasticmapreduce` target takes the `RoleARN` the
request names, which the API Reference says "is required for services that do not support
service-linked roles (such as Amazon EMR)". IAM still creates
`AWSServiceRoleForApplicationAutoScaling_EMRInstanceGroup` for
`elasticmapreduce.application-autoscaling.amazonaws.com` on `CreateServiceLinkedRole`, the name AWS's
emulator gives that principal, but a target does not use it. Registering a new EMR target without one is a
`ValidationException`, "Role ARN must be specified". AWS documents no wording for that refusal,
so the message is Floci's own reading.

## Limitations

- **Only `ecs:service:DesiredCount` is driven by the control loop above.** Every other
  scalable dimension (MSK broker storage, DynamoDB capacity, Lambda provisioned
  concurrency, EC2 Spot Fleet, ...) is stored and described faithfully, but nothing
  evaluates its policies or adjusts its capacity. This matches the existing behavior of
  EC2 Auto Scaling's `PutScalingPolicy` in Floci for those dimensions. The control plane
  is faithful for all dimensions; the control loop is only emulated for ECS.
- Scheduled scaling stores `at()`, `rate()` and `cron()` schedules, `Timezone` and
  `StartTime`/`EndTime` on every dimension, but only `at()` actions on
  `ecs:service:DesiredCount` fire. Cron and rate expressions are checked by field shape,
  not by full range or step arithmetic.
- **`PredictiveScaling` policies forecast but don't scale.** `ForecastAndScale` changes no
  capacity. AWS doesn't publish how it forecasts, so the values of
  `GetPredictiveScalingForecast` are Floci's own, made from the load metric's CloudWatch data at
  each request rather than every 6 hours. An hour's load is the mean of the same hour one and
  two weeks before, or of the same hour of the earlier days until there are two weeks of data.
  As on AWS, a forecast reaches 48 hours ahead and needs 24 hours of data; with less, it has no
  values. Its capacity is the load divided by 60 times the target, which keeps each task near
  the target every minute; AWS's own capacity values can differ. A load metric given as a math
  expression has no values, and Floci publishes no `AWS/ECS` utilization itself, so that data
  has to be put. The load is the metric's hourly `Sum`, so it counts every task only when each
  task puts its own value.
- `PutScalingPolicy` and CloudFormation check `PredictiveScalingPolicyConfiguration`. The
  model's constraints answer AWS's validation message; the rules the API reference only
  describes (one metric specification, a metric pair or a load and a scaling metric,
  `MaxCapacityBuffer` only with `IncreaseMaxCapacity`, one query of each metric that returns
  data, the configuration only and always with the `PredictiveScaling` type) answer a
  `ValidationException` in Floci's own words. A member left out is not returned with its
  default, as AWS does not say whether it returns one.
- **The evaluation range's exact width is an approximation.** Alarm evaluation follows
  CloudWatch's documented precedence: a wider "evaluation range" than
  `Period × EvaluationPeriods` is queried, and whenever enough *real* datapoints exist within
  it the alarm is evaluated on those and `TreatMissingData` is ignored entirely; the setting
  fills in only what real data cannot cover. The premature-transition rule is implemented too,
  so a breach that has aged past `DatapointsToAlarm` with only missing periods after it reaches
  `ALARM`, while a breach at the very end of the window does not. AWS does not publish how wide
  the range is (only that it varies with period length and metric resolution), so Floci uses
  `EvaluationPeriods + 2`, which reproduces the single worked example in AWS's documentation.
  Both published example tables are transcribed as tests in
  `AlarmEvaluatorMissingDataTablesTest`.
- **Scale-out cooldown rarely blocks a repeated scale-out in practice.** Its "proceed if
  larger than the last applied capacity" carve-out (see above) is almost always satisfied
  when nothing external has changed capacity, because both capacity formulas grow
  monotonically with `current`. This matches AWS's documented intent for scale-out to add
  capacity "as fast as it can," so cooldown's practical effect for this control loop is
  mostly to gate scale-*in*, and to eventually halt scale-out once `MaxCapacity` is
  reached (via the ordinary no-op-when-unchanged check, not the cooldown check itself).

## Terraform

Point the `appautoscaling` endpoint at Floci:

```hcl
provider "aws" {
  endpoints {
    appautoscaling = "http://localhost:4566"
  }
}
```

`aws_appautoscaling_target` and `aws_appautoscaling_policy` support create, read, update,
and delete, and converge to a clean plan.
