#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/iam-request-resources.json from AWS's Service Reference and botocore.

Under IAM enforcement every request is checked against the resources it acts on. A request whose
resources are not read is checked on `*`, so a grant scoped to a resource is refused and a deny scoped
to one never applies. This file gives,
for each operation of the namespaces it reads, the resources its request names, and `RequestResources`
builds their ARNs from the request. It comes from two sources, each answering what the other cannot:

- AWS's Service Reference, which lists the resource types each action acts on and the ARN formats
  of each type, but not which request member names a resource:

      https://servicereference.us-east-1.amazonaws.com/            (the index of services)
      https://servicereference.us-east-1.amazonaws.com/v1/<svc>/<svc>.json

- botocore's model of each SDK client the reference lists the operation for (Apache-2.0,
  https://github.com/boto/botocore, the pinned release), which gives the request's members.

Where botocore gives no identifier example, tools/aws/fetch_ec2_id_examples.py copies examples
from the EC2 API reference. Their XML paths are matched to modeled response members or shapes
to derive prefixes, without a handwritten prefix-to-resource mapping.

An operation is checked as its own action, or as the action of another name the reference gives it
(`regen_iam_authorized_actions.py` vendors that mapping). For each resource type that action acts
on, the request names a resource when one of its top-level members holds a string or a list of
strings, or, for an ARN, a member of a structure or of each element of a list of structures does
(`SetRulePriorities`' `RulePriorities[].RuleArn`), and:

- holds the resource's ARN: its name ends in `Arn` or `Arns`, or it is an Identifier, or is named with no kind after
  the type (DetectModerationLabels' `ProjectVersion`), whose modeled pattern only accepts an ARN, or, in a structure,
  its documentation says it is "The Amazon Resource Name (ARN) of the" resource (a Batch job queue's
  `computeEnvironmentOrder[].computeEnvironment`). Any of the action's types may be the one it holds (`ResourceArn`
  holds whatever the action acts on, `RuleArn` a `listener-rule/app`),
  and a value names a resource of a type when it matches the type's ARN format, so an ARN of
  something the action does not act on is not checked.
- fills one of the variables of the type's ARN format: its stem (the name lowercased, `Arn`, `Name`,
  `Id`, `Identifier`, `Config`, `Input`, `List` and a plural dropped) is the variable's, ends with it or is the end of it, four
  letters at least (`AutoScalingGroupName` fills `${GroupFriendlyName}`, `GroupId` fills
  `${SecurityGroupId}`), and it is a name for a name and an id for an id (an `Identifier` either), a member named
  with no kind taking the kind of the botocore shape it or each element of its list holds (RunInstances'
  `SecurityGroups` holds `SecurityGroupName`s, so fills no `${SecurityGroupId}`), and is not named for a more
  qualified variable of another type (`SecurityGroups` fills no resource group's `${GroupName}`),
  or the member is a bare `Name`, `Id` or `Identifier`, the variable is named after the type and the
  operation is about the type, its name past the verb the type's (`DescribeTargetGroups`, but not
  `StartExecution` for a state machine, whose `name` is the execution's), and no member holds its ARN,
  or, when no member does either, a string or list member whose botocore shape is named after the type (Parameter
  Store's `GetParametersByPath` names a hierarchy by a `Path` holding a `PSParameterName`, as `GetParameterHistory`
  names a parameter by its `Name`, and Glue's `BatchDeleteTable` its tables by `TablesToDelete`, a
  `BatchDeleteTableNameList`).
  Of several members that could fill a variable, one naming the type before the variable wins over a
  bare one: the snapshot `RestoreFromClusterSnapshot` restores has the cluster its
  `SnapshotClusterIdentifier` names, not the `ClusterIdentifier` of the cluster it creates, and the
  tenant `GetInvalidationForDistributionTenant` reads has its `DistributionTenantId`, not the
  invalidation's `Id`.
  The variables nothing fills are left open as `*`: a resource the request creates has the id its
  service mints, so `CreateTargetGroup` names `targetgroup/<Name>/*`.
- names neither, but the type is the one the operation is named after (`CreateCapacityReservation`
  and `capacity-reservation`): the request creates one, every variable open.

A member whose botocore shape is an account id (a string of pattern `[0-9]{12}`), in a request's body or where a
REST request locates it, its path or its query, gives the account of the types the request names by their
variables: ECR's `registryId` selects the registry its handler acts in, so `repository/<name>` is that account's,
and CodeArtifact's `domain-owner` the account of the domain and what is in it. On a non-create, a bare string
member also takes that role when the same service types that member as an account id in another request. Redshift
Serverless's `ownerAccount` names the snapshot's owner this way, but on a create it names the account
of a resource the new one is made in. A top-level member whose name ends in `Account` gives the account
of each type whose botocore structure has a member of that same name: Redshift's `Snapshot` has an
`OwnerAccount` and its `Cluster` has none, so `RestoreFromClusterSnapshot`'s names the snapshot's
owner, while the restored cluster stays the caller's. A member whose shape's pattern takes an ARN before
the name (`(arn:...:event-bus/)?<name>`) may give the ARN of the type of that name instead, whose one
variable it is then read as, in the ARN's account and Region: EventBridge's `EventBusName`. So may a
field of each element of a list of structures, each element's resource in the account and Region of
the ARN it gives: `PutEvents`' `Entries[].EventBusName`. A format whose account the reference names
`${AccountId}` rather than `${Account}` (DataSync's) is read as every other format's account.

A batch the reference checks as the action of another operation of its namespace, whose request the rules read no
resource from, names in each element of its one list of structures holding the members that operation's resources are
read from what that operation's request names (`with_batch_entries`): Marketplace's `BatchDescribeEntities`, checked as
`DescribeEntity`, an entity for each `EntityRequestList[]` element's `Catalog` and `EntityId`, fields of one element
filling one resource together. Each element of a list holding a structure named after a type names that type's resource
by the structure's bare `Identifier` or `Id`, the format's one id variable (`with_entry_identifiers`): StartChangeSet's
`ChangeSet[].Entity.Identifier`.

An operation that creates a type its action does not act on names the new resource from the ARN of the
parent it acts on, when the child's ARN format is the parent's with its resource type word replaced and
one id appended (`CreateListener` acts on a load balancer and makes `listener/app/<lb>/<id>/*`); the
tagging action a create's tags need is checked on it, as AWS checks it on the resource being tagged. A create
that names another resource beside the one it makes, the pipeline a webhook connects to or the namespace a
service is made in, marks the one it makes `made`, of a type, or with an ARN format's leading resource word,
related to its name past the verb, so its tags are checked there alone. A type the Service Authorization Reference
stars as required in a create's own row (`required_types`) that the request names nothing of is one it makes too
(`with_required_made`): `CreateFleet` requires `instance*` and launches its instances, and `CreateFlowLogs`, read
through its targets, requires `vpc-flow-log*`, which none of them is. A create whose request
carries tags, whose action acts on other types alone, makes the resource of the type it is named after when the
request names every variable of it, a field of a top-level structure included (`makes`): Glue's `CreateConnection`
acts on its connection type and the catalog, and its tags go on `connection/<ConnectionInput.Name>`. A variable its
service mints, which no request names, stays open there as in every resource a create makes: EFS's
`CreateAccessPoint` acts on its file system, and its tags go on `access-point/*`.

A type of no variables of its own, the account's one (Glue's `catalog`), is named by every request, so it is no
alternative to the unnamed type a create makes: `CreateDatabase` is checked on it and on the database its
`DatabaseInput.Name` names. One whose format lies within another type's the action acts on is not the account's one
but one resource of that other type, of a fixed name, named only by a request naming it: Redshift Serverless's
`expressConfiguration`, `workgroup/express/express-default`, is a workgroup, and `GetCredentials` is checked on the
workgroup its `workgroupName` names, not on that one too.

An optional member holding the ARN of a type whose format has no variable of its own, Security Hub's `HubArn` and
`hub/default`, also names that type when the request leaves it out: there is one such resource in the caller's
account and Region, the one the service acts on then (`DescribeHub`).

A type nothing names is not checked: an action lists the optional resources its requests may use
(`RunInstances` lists `elastic-gpu`), and checking one a request does not name would refuse a grant
that covers what it does name. An operation whose action acts on no resource type, or whose request
names none, is checked on `*`, as AWS checks it.

A REST request (`rest-json`) carries members in its path and its query as well as its body: a label of its path,
`{DomainName}`, and a parameter of its query, `?arn`, are members as its body's are, under their botocore names, and
the file records where each is (`located`), which the reader lays over the body from the path the request was routed
by and its query. A member the clients of an operation carry in different places is recorded under each client
(`locatedApart`: S3's CreateBucket carries its `Bucket` as `{Bucket}`, S3 Control's as `{name}`), the request's
vendored route telling its client. A REST-XML request's body is not read, so an operation naming what it acts on there
by a shape named as the type and `Key` (S3's DeleteObjects, `Delete.Objects[].Key`) is recorded `unread`, and the
reader leaves it to its service, as checked on the rest of its request it would be checked on none of what it names.
A namespace read this way also takes the operations of each botocore model whose REST routes are read under it
(`regen_rest_routes.model_names`) that the reference lists for none of its clients, each checked as the action of its
own name with that action's resource types when the reference has that action, and left out when it does not: the
reference lists one client's operations per namespace, and OpenSearch Service's are the `es` client's alone, while the
`opensearch` client's are named after `es` actions.

Every operation of every namespace the Service Reference has (`NAMESPACES`) is read, whether Floci serves it or not, so
a service Floci adds finds its data here, and `NOT_COVERED` are the namespaces that are not read yet, each with its
reason; `RequestResourceNamespacesIntegrationTest` fails for a served namespace in neither.
A namespace whose client speaks the EC2 protocol (`reads_by_id`) has its id lists read by id, each of its types whose
ids botocore gives a prefix (EC2's instances, network resources, images, snapshots and volumes): a resource ARN's
variable names its list member, with the request's list of whatever resources it acts on (`Resources`) as a fallback.
A list a type's variable names is the request's targets only when the request names nothing else the action acts on.
Botocore supplies its serialized EC2 Query name (including queryName and capitalization), and the id prefix botocore
gives each type, in its documentation ("the instance ID (for example, i-0123456789abcdef0)") or its examples
(`"GroupId": "sg-903004f8"`), distinguishes them. Cited EC2 API examples supply a missing VPC endpoint prefix. Each
generated
`targets` entry preserves the request's order and duplicates, including a wildcard for each unsupported id; only
resolved ARNs use the corresponding target's condition context. Every other request of those namespaces is read by
the ordinary rules, its EC2 Query wire names (`ec2Query`) from botocore, step by step for a path into a list of
structures (`NetworkInterfaces[].Groups[]` is sent as `NetworkInterface.N.SecurityGroupId.N`). A Query request's lists
whose members botocore names (`locationName`) are sent under that name, not `member`, and `queryLists` gives it for
each list the rules read through (GetClusterCredentials' `DbGroups[]` is sent as `DbGroups.DbGroup.N`, so
`{"DbGroups": "DbGroup"}`). `separated` gives each string member a resource fills from that botocore documents as
holding several values separated by commas (`SEPARATED_RE`), with that separator: a fleet override's `SubnetId`,
"Separate multiple subnet IDs using commas", names each subnet it lists. `resourceTagKeys` gives every type of the
namespaces read its Service Reference resource-tag condition keys (`aws:ResourceTag/`, `secretsmanager:ResourceTag/`),
the prefix of those naming a tag its service applies itself (`SUPPLIED_TAG_SOURCES`: `ssm:resourceTag/` on a session),
and those of the format a vendored page gives a key for a resource's own tag (`TAG_KEY_FORMAT_SOURCES`: DMS's
`dms:rep-tag/` on a replication instance, the format given as `tagKeyFormats`, which the reader checks such a key
against), which the condition resolver fills with the tags the type's service holds on the resource an ARN names;
`containerTagKeys` gives a type each key a vendored page on tagging says grants permissions to the data in a resource
by its tags (`TYPED_TAG_KEY_SOURCES`) that the reference lists on another type whose resource path its own continues,
with that type's format in its variables, filled with the tags of the resource it lies in (an S3 object's
`s3:BucketTag/` holds its bucket's tags, the guide saying the key grants "permissions to specific data in buckets");
`containerKeys` gives a type each key a vendored page says holds the resource containing the one an action operates
on (`CONTAINER_KEY_SOURCES`: Elastic Beanstalk's `elasticbeanstalk:InApplication`, "Specifies the application that
contains the resource that the action operates on"), with the type of that resource, whose format's variables the
type's has, which the condition resolver fills from the ARN the action acts on;
and, for every namespace read, `resourceKeys` the type's other condition keys that name a member of its botocore shape
(`ec2:Vpc` a network interface's `VpcId`, `ec2:VolumeSize` a volume's `Size` after the type's own name,
`ram:ResourceShareName` a resource share's `name`), which its service answers from the resource it holds, as an ARN
where the reference types the key as one; an ARN key no member names is the one member botocore documents as the
ARN of the resource type the key names, holding that ARN (`ecs:cluster`, "the ARN of an Amazon ECS cluster", a service
deployment's `clusterArn`, "The ARN of the cluster that hosts the service"). An ARN key named as another type with a
word before it names the structure of the type's shape that begins with the key's
name, whose members fill that type's ARN (`ec2:AccepterVpc` a peering connection's `AccepterVpcInfo`, its `VpcId`,
`Region` and owning account), or, where no structure does, the member holding that type's id (`ec2:ParentSnapshot` a
volume's `SnapshotId`), the type's own id excepted. A key its namespace's `ALIAS_KEY_SOURCES` row gives as one of a
few aliases or an account's ID (`ec2:Owner`, "(amazon, aws-marketplace, or an AWS account ID)") also names, as its
`alias`, the member documented as holding one of those aliases (an image's `ImageOwnerAlias`), read before the member
holding the account's ID. A namespace `RECORD_KEY_SOURCES`
grants gives its types' keys at the member its vendored key source names (an EKS access entry's `eks:username`, its
`username`; a KMS key's `kms:MultiRegionKeyType`, its `KeyMetadata`'s `MultiRegionConfiguration.MultiRegionKeyType`),
the record's value as it stands, each of a list, with the `partitions` its source limits the key to
(`ssm:DocumentType`, a document's `DocumentType`); one `ASSOCIATION_KEY_SOURCES` grants gives the keys holding what is
associated with the resource at the member of the list its service answers for it (a KMS or Payment Cryptography
key's `ResourceAliases`, ListAliases' `Aliases.AliasName`), with `identityPoliciesOnly` where the source says identity
policies alone read it. `recordShapes` gives the botocore shape of a type's record and the member holding its id
(`record_shapes`), by which what a handler reports it makes or uses is typed and named; `dryRuns` the operations
making or using a type whose request botocore gives a `DryRun`, the only ones a handler is asked so (`dry_runs`).
`madeResourceKeys` gives a create the keys the reference lists on the resource it makes, read from its request: the
request parameter that AWS's own
sample of the operation (`SAMPLE_SOURCES`) answers with in that structure's member, and the parameter named as another
member of it with the same word before it (`PeerRegion` beside `PeerVpcId` and `PeerOwnerId`).
Beyond the members' names, botocore's shapes and documentation say what a member names, and the rule reads them:
- a member whose documentation names the type, word for word ("The name of the pipeline to start"), fills its
  variable when it is the kind the variable is (a name, an id), and is found by the type's service otherwise
  (`find`: "The name of the stream processor" for its `${StreamprocessorId}`), the id open when it finds none;
  a type whose format holds no id, filled from a member holding its name, is found by its service too by the optional
  member named as that one but as an id, whose documentation calls it an ID, when the request leaves the name out
  (`with_id_beside_name`: Elastic Beanstalk's `EnvironmentId`, "The ID of the environment to terminate");
  one whose documentation's head noun is an ARN ("The Amazon Resource Name (ARN) to which you want to add the tag")
  holds an ARN, as does a member documented with "This value is an Amazon Resource Name (ARN).", one documented as
  the ARN of a type the action acts on by the same sentence naming it (`CreateTokenWithIAM`'s `clientId`, "This value
  is an application ARN that has OAuth grants configured", the ARN of that type alone), and one whose name ends in
  `ArnList`;
- a field of a top-level structure is a member too (`Budget.BudgetName`, `pipeline.name`, a bare field taking the
  structure's name), and so is a field of each element of a list or value of a map of structures named after a type
  (`PutEvents`' `Entries[].EventBusName`); a nested field named as an optional top-level member filling the same
  variable fills it only when that member is absent or null (Cloud Map's `DnsConfig.NamespaceId`), and one
  documented as naming another type the action acts on names only that one (RunInstances' `Placement.GroupId`, "The
  ID of the placement group that the instance is in", is no security group's); a member documented as given on each
  element of a top-level list of structures instead ("If you specify a network interface, you must specify any
  security groups as part of the network interface instead of using this parameter") is read there too, at the field
  of its name or holding its shape (RunInstances' `NetworkInterfaces[].Groups[]` and `NetworkInterfaces[].SubnetId`);
  and each structure of a top-level list whose structures hold a list documented as overriding a thing's parameters
  ("Any parameters that you specify override the same parameters in the launch template") gives the fields of its
  structures and of each override and its structures (CreateFleet's `LaunchTemplateConfigs[].LaunchTemplateSpecification
  .LaunchTemplateId`, `LaunchTemplateConfigs[].Overrides[].SubnetId` and `.Placement.GroupName`), and so does each
  structure of a list documented as given instead of such a list ("If you specify LaunchSpecifications, you can't
  specify LaunchTemplateConfigs"), its fields, its structures' and each structure of its lists'; both also one step
  inside a top-level structure (RequestSpotFleet's `SpotFleetRequestConfig`). A launch's field names a type by its
  documentation too, as a launch's own member does (`LaunchSpecifications[].KeyName`, "The name of the key pair"), and
  each of a launch's fields named as a type's variable names one of its own (a spot fleet's subnets);
- the id a create answers beside another type's ARN is that type's (`RunJobFlow`: `JobFlowId`, `ClusterArn`), an
  account id member fills a type's `AccountId`, a member qualified by the type's name fills it first
  (`SnapshotClusterIdentifier` for a snapshot), and a variable the reference names `ResourceId` is the type's own
  id; a type whose one variable is `ResourceId`, in a REST request, is found by its path's labels and the member
  named after it (a QuickSight user);
- an ARN member whose pattern takes another service's ARNs names none of the action's resources;
- the type a non-create is about, which its action does not act on, reaches the acted-on types through their
  service (`through`: a CodeBuild build id, its project), and so does a `ResourceId` naming whatever the action acts
  on (an EMR cluster or Studio its tag calls name);
- a member whose enum values the word that sets two types' formats apart abbreviates picks the type, its
  documented default picking one for a request leaving it out (Elastic Load Balancing v2's `Type`);
- two types whose formats differ by one variable an optional member fills are marked so the one without it
  applies when the member is absent or names its service's default (`whenDefault`, `unlessDefault`: a rule on the
  default event bus has no bus in its ARN), and a resource filling a variable from an optional member no other
  reads, beside another, is named only when the request gives it (`GetClusterCredentials`' `DbName`);
- where two clients' requests of one operation name different resources, each is read apart and its own apply
  only to requests of its `endpoint` prefix (EventBridge's `events` and EventBridge V2's `eventsv2`), or to every
  request where they share one; a client takes the type its ARN patterns name of two it names by the same members,
  a versioned twin (`event-busv2`) for one they do not;
- every row names the APIs it is read for (`apis`), each a protocol botocore gives a client of the operation with
  its API version: one only some of the clients read names theirs, so clients sharing an endpoint prefix are still
  told apart by the API a request reached them by (SES v1's `SourceArn` is `query/2010-12-01`, which no SES v2
  request is), and every other row names every client's;
- a variable no member fills is `fixed` to the one value of an enum named after it that the operation's name gives
  (CodePipeline's `CreateCustomActionType` makes an action type whose `ActionOwner` is `Custom`);
- a variable whose stem no member's matches is filled by the one path label a REST route puts after the literal
  segment the type's format puts before that variable, or after that segment qualified by the variable's first word
  (AppSync's `apiId` in `/v1/apis/{apiId}` fills `apis/${GraphQLAPIId}`, and `sourceApiIdentifier` in
  `/v1/sourceApis/{sourceApiIdentifier}` a merged API association's `apis/${SourceGraphQLAPIId}`);
- a type named only by an optional member documented as holding what the operation is about ("the cluster to which
  the instance group belongs") is named, when the request leaves that member out, through each member naming what
  the operation is about (`ModifyInstanceGroups`' `InstanceGroups[].InstanceGroupId`);
- a type of two variables is named by the member whose documentation spells it as its format does ("The family and
  revision (family:revision) or full ARN of the task definition to run"), or lists it among the forms it takes
  ("definition-name, definition-name:revision, or the Amazon Resource Name (ARN)"), which its service finds as its
  handler resolves it (`find`), each element of a list, rather than the type of one variable its name alone fills
  (a Batch job definition, whose revision's format extends it); such a member, "or full ARN" coming after something
  else, holds no ARN alone;
- a member documented as a name or an ARN of another type than the one whose variable it fills ("The short name or
  full Amazon Resource Name (ARN) of the cluster", "The Amazon Resource Name (ARN) or short name of the cluster",
  "the cluster name or ARN": an ECS service's `cluster`) may give that type's ARN (`arnOf`), as a pattern taking
  one does;
- a list element's id field beside a field of its stem holding the target's type, an enum whose one value is a
  type the action acts on, fills that type's last variable no member fills (ECS's `PutAttributes`:
  `attributes[].targetId`, beside `targetType`, on the container instance it names);
- a member whose documentation says its service uses its default for a request leaving it out ("If you do not
  specify a cluster, the default cluster is assumed") names that default then (`defaults`), when it fills the one
  variable of that type's format, rather than naming nothing;
- a member the vendored API reference of its namespace (`MEMBER_SOURCES`) says a request may leave out, acting then on a
  default of the type it fills ("If you omit projectIdentifier or specify default, this includes permission on the
  default project for your account"), names for such a request the resource whose variable holds the value the page says
  leaving it out stands for (`fixed`, `when`), unless the vendored user guide says the operation's API needs no resource
  of that type (`unrequired`): it says so of every Bedrock Runtime operation the API reference gives a default project
  for ("The Converse, Invoke, and Chat Completions APIs don't require a project resource"), so none is checked on
  `project/default`; and a member it says names the resources the action the operation is checked as denies inference on
  ("To deny all inference access to resources that you specify in the modelId field, ..."), names the action's types no
  other member names through it (`through`), which the reader asks the service for: the model or inference profile a
  Converse's `modelId` gives; and a member the vendored user guide says a request gives the ARN or ID of what it reads
  in ("specify the Amazon Resource Name (ARN) or ID of the inference profile in the inferenceProfileIdentifier field")
  names the same way the action's types no other member names: the inference profile, system-defined or an application
  one, GetInferenceProfile reads.
A URI or query member can carry the same name-or-ARN alternative as a body member. An integer shape
whose name matches an otherwise unfilled ARN variable (optionally ending in `Number`) supplies that variable, and a
label of a REST path holding an integer fills a variable as a string member does, whatever its shape is named
(AppConfig's `DeploymentNumber`, an `Integer` in `.../deployments/{DeploymentNumber}`, fills `${DeploymentNumber}`).
`integerVariables` records these numeric identifiers so the reader canonicalizes leading zeroes even when the
request gives the whole ARN; string identifiers retain their spelling. `withoutLeadingSlash` records the variables a
member fills without one leading `/`, where the member's botocore documentation gives an example ARN of the type
whose variable holds an id it lists with that `/` (SSM's `SettingId`: the example
`arn:aws:ssm:us-east-1:111122223333:servicesetting/ssm/parameter-store/high-throughput-enabled` and the id
`/ssm/parameter-store/high-throughput-enabled`). `lowercasedVariables` records the variables whose member's botocore
documentation says the value is stored as a lowercase string (RDS's `DBSubnetGroupName`), which a request's name fills
in lower case, as the service finds the resource it stored; a whole ARN a request gives keeps its spelling.
`suffixedFormats` records each type botocore documents an ARN of with a suffix its format leaves out, for a policy to
name it by in every action on the type but the ones it lists (a CloudWatch Logs log group's `:*`), with those actions.
`headerArns` records the ARN members a header of the request's raw message stands in for when the request leaves the
member out, as the member's botocore documentation says (SES's SendRawEmail: "Instead of using this parameter, you can
use the X-header X-SES-SOURCE-ARN in the raw message of the email"; v2's SendEmail: "For Raw emails, the
FromEmailAddressIdentityArn value overrides the X-SES-SOURCE-ARN and X-SES-FROM-ARN headers"), with the blob the
documentation names the raw message (`RawMessage.Data`, `Content.Raw.Data`); the reader takes each header's first
instance. `keyResources` records the resources a vendored source names by the value of a condition key the request
carries, read as the request condition keys table reads the key, where none of the request's ARN members naming the
resource instead gives one, its header included, for the place the value is read from (`key_resources`): the AWS
emulator checks SES's v1 sends on `identity/<ses:FromAddress>`, botocore's `SourceArn` covers "the email address
specified in the Source parameter", and SendRawEmail's `FromArn` the From line the key is read from without one.
What a request names, this file alone says. A service only looks up what it holds where an entry asks it to
(`StoredResourceArns`): the resource the members a `find` gives name, the ones a `through` member reaches, the
resource its handler uses for a member left out (Athena's `primary` workgroup, EventBridge's `default` bus, ECS's
`default` cluster), and the user whose key signs a request (`signer`). No service says what an operation acts on.

`MEASURED` holds what AWS checks where neither botocore nor the Service Reference says it, and nothing else. It
is the only part of the file stated by hand, and an entry is admitted only with evidence from AWS
itself (a policy probe against real AWS published in a Floci pull request, AWS's AccessDenied message recorded
verbatim, or AWS's documentation saying it in so many words, quoted), for resource types the reference does not
list for the action, giving what the rules do not already give, and linking to its evidence; the generator refuses
an entry that breaks any of the last three, and review the first. Analogy, the request's shape and what a Floci
handler does are not evidence: what they give belongs in a rule. DynamoDB's `ListTables` (`table/*`) and Step
Functions' `SendTask*` (the token's activity or state machine) are its entries.
An operation whose service asks another service, as the caller, to act on a resource one of the operation's own
holds is also checked as that request (`forwarded`): its action, on the resource botocore's record of the
operation's type holds in the member named after the action's namespace and the variable of the type the action
acts on (a Redshift snapshot's `KmsKeyId`: `kms` and `key/${KeyId}`), which the reader asks the type's service for
and then the action's service to find, with `aws:ViaAWSService` and, where the Service Reference lists the
namespace's `ViaService` key for the action, that key naming the operation's endpoint. Which operations do this,
neither botocore nor the Service Reference says, so `MEASURED` states it, its evidence cited and the action not
one the reference lists for the operation, which a rule would read instead: a Redshift or
Redshift Serverless restore asks KMS to decrypt with the snapshot's key. `forwardedActions` records what the
reference gives each such action, the type it acts on, that type's ARN format and the `ViaService` key, which
`--verify` checks against AWS.
A namespace whose requests have its service ask, as the caller, for what the record of their resource holds, as a
request through an S3 Object Lambda access point either invokes the function the access point's configuration names
for the operation or is delegated to its supporting access point, is read from the vendored pages saying so
(`RECORD_FORWARDED_SOURCES`, `recordForwarded`): the record is the output botocore gives of the operation authorized
on the namespace's type that holds a member matching each resource the pages' example policy grants under
`aws:CalledVia`, and the operations a forwarded request is for are those the record's list in the same element names.
Floci stores no Object Lambda access point, so nothing reads it yet.
An operation whose request carries a statement its service runs against another service as the caller (Athena's
`StartQueryExecution`, whose DDL statements Athena runs against the Glue Data Catalog with the caller's identity) is
also checked, when its service runs the statement, as the requests that statement makes (`statements`). Neither
botocore nor the Service Reference says which those are, so they come from a third source, granted for this one
table and no other: the page of AWS's documentation that gives each statement's permissions, which its own script
vendors as it stands (`STATEMENT_SOURCES`). Each action of a statement's example policy acts on each resource of the
same policy statement whose type the Service Reference gives the action, the type whose format the example ARN
matches, its variables filled from what the page says the example's names stand for (`database`, `table`) and
open where the example has a wildcard. `statementActions` records the types the reference gives each such action,
which `--verify` checks against AWS, as it checks the vendored page against the live one.
A service that runs a statement against another service as a role its caller names, rather than as the caller
(Redshift, whose external schema's statements it runs against the AWS Glue Data Catalog as the schema's role), is given
the examples the page of its guide gives, each statement as written with the requests its example policy allows
(`roleStatements`), from the page its own script vendors as it stands (`ROLE_STATEMENT_SOURCES`). The requests are read
as a statement source's are, each variable filled with the name the example gives it, for the service to read the
statements with its own parser and pair the example's names with those of the statement it runs.
An operation AWS authorizes as the HTTP method of its request, on the resource its path names, is checked so. API
Gateway's developer guide says it of its management API ("The API-managing Action expression has the format
apigateway:action, where action is one of the following API Gateway actions: GET, POST, PUT, DELETE, PATCH", and "API
Gateway resources have the following ARN format: arn:aws:apigateway:region::resource-path-specifier") and lists each
resource's ARN in its ARN reference. Neither botocore nor the Service Reference says which resource a route acts on,
and the reference gives an HTTP API's `Stage` where a REST API's differs, so they come from another source, granted for
that namespace alone: those pages, which their own script vendors as they stand (`PATH_SOURCES`). A route checked as
its method acts on the resource whose format, of the reference's types or the guide's rows, is its own path, its labels
filling its variables, and on the guide's ARN format with that path where no published path is (`routed_resources`):
every published path a route matches is that route's own, the `/v2` of an HTTP or WebSocket API's left out.
`pathFormats` records the formats of those the reference gives no type, which `--check` derives again from the vendored
pages and botocore, and `--verify` checks the vendored pages against the live ones.
Where a KMS operation acts on several resources, or on one its request leaves out, which neither botocore nor the
Service Reference says, they come from one more source, granted for that namespace alone: the developer guide's
permissions table, the API reference pages it links to and the guide's key identifiers, which their own script vendors
as they stand (`PERMISSION_SOURCES`). Each resource a row of the table lists is checked as the action it names, of the
type it names by its name, on the member the rules read that type from or holding the botocore shape the service's
records hold the type's variable in, the one documented as used for what the row says where it says it, and else
through the record of another resource the row lists (`permission_resources`): ReEncrypt as `kms:ReEncryptFrom` on its
`SourceKeyId` and `kms:ReEncryptTo` on its `DestinationKeyId`, UpdateAlias also on the key its alias points at now. An
operation the table checks as several actions records them (`actions`, each with the types the reference gives it) and
each resource the one it is checked as (`action`); an action on no resource is checked on `*`. A parameter whose API
reference says KMS reads its resource out of another's metadata names it through that one when the request leaves it
out (`with_from_metadata`: Decrypt's `KeyId`, `CiphertextBlob`), an operation a row's description says needs its action
on two keys, of a request naming one and a Region, is checked on that key in both Regions (`with_both_regions`:
UpdatePrimaryRegion's `KeyId`, also in its `PrimaryRegion`), and a type the key identifiers give a name of that is
another identifier's ARN's resource is named by that resource whole (`named_resources`, `partialArn`: `alias/<name>`).
DynamoDB's developer guide is granted the same way, its PartiQL page and its transactions page vendored by their own
script: each item of a transaction is checked as the action the transactions page gives its kind, on the table its
`TableName` names (`item_resources`: `TransactItems[].Put.TableName` as `dynamodb:PutItem`), and each PartiQL
statement as the action the PartiQL page gives its verb, on the table or index it names, which the reader asks the
service's parser for (`statement_resources`, `statement`, `verb`, `names`); an operation checked so records the
actions (`actions`) and is checked on each element of a list apart. A top-level map keyed by a shape named after a type,
held by a member named as the type's one variable elsewhere, names that type by its keys (`with_map_keys`:
BatchGetItem's `RequestItems{}`).
IAM's user guide and API reference are granted the same way, its identifiers page and the API reference page of each
operation vendored by their own script. A type the identifiers write with a name and its path
(`user/{user-name-with-path}`) is named by a create by the name its request gives after the path it gives, as the
identifiers say the API's creates take one (`with_paths`, `path`: CreateUser's `UserName` after its `Path`), and by
any other operation by its name, the reader asking the service for the ARN it holds under it, path included. An
operation whose API reference says the caller needs permission on its old and its new name also names the resource
under the name and the path its request moves it to (`with_renames`, `renames`: UpdateGroup's `NewGroupName` and
`NewPath`); one whose API reference says it acts on the user who signs it names that user when its request leaves out
the member that would name another (`with_signing_user`, `signer`: GetUser with no `UserName`, ChangePassword always),
which the reader asks the service that holds the signing key for; a member whose API reference says its value is the
resource's ARN names the resource by it (`with_same_as_arn`: TagMFADevice's `SerialNumber`); and a type the format of a
member's identifier names is named through that member (`with_formats`: GetServiceLinkedRoleDeletionStatus's
`DeletionTaskId`, the role the task deleted).
Which types an action always acts on, which neither botocore nor the Service Reference says, comes from one more
source, granted for Identity Store and EC2: their pages of the Service Authorization Reference, whose actions table
marks each required type with an asterisk, which its own script vendors as it stands (`REQUIRED_TYPE_SOURCE`). A
required type no member names is named through the id of the resource the request names, whose botocore record holds it
(`with_record_through`: DeleteGroupMembership's group and user, through its `MembershipId`), or found by the members
of a lookup returning its id, each way the request may give them apart (`with_lookup_find`: GetUserId's user, by its
`IdentityStoreId` and its `AlternateIdentifier`'s `ExternalId` or `UniqueAttribute`), which the reader asks the
service for. An action whose table rows split it into scenarios, one for each shape its request may take (EC2's
`RunInstances`, `SCENARIO: EC2-VPC-EBS` and the others), requires the types each scenario stars; each of those the
operation does not make is one the service uses for the request (`with_used`, `used`: a launch's root volume, the
network interface it makes, its VPC's default security group where it names none), which the reader asks the service
for as its handler applies the request, the service answering none where the request's shape uses none.
A qualified type the reference gives an action, one whose format is another type's and one more `:${...}` (Lambda's
`function alias` and `function version`), which no member fills alone, is named by that type's member and the
request's one member documented as naming the qualified types ("The version number or alias name"): Lambda's
`GetProvisionedConcurrencyConfig` acts on the function's alias or version its `Qualifier` names. A member whose botocore pattern spells a
type's resource word and takes its ARN without the leading parts, `123456789012:function:my-function`, names the type
by such a partial ARN too (`partialArn`), which the reader completes in the request's partition. An account id member
beside an ARN member of the same name (`SourceAccount` beside `SourceArn`) is that ARN's resource's account. A record
field named after the end of a type's name (a MicroVM's `imageArn`, of its `microvmImage`) reaches that type through
the record's id, which a request may give as the thing's identifier (`microvmIdentifier` for `microvmId`), and an
operation documented as acting on a thing "in a <type>" ("a callback operation in a durable execution") reaches that
type through the thing's id. Clients of one namespace serving one endpoint keep every type an ARN member of theirs
may name, each ARN read by its format, since a request cannot tell them apart.
A type's ARN given with a qualifier, one more `:<name>` past its format, is checked without one where the
metadata says the qualifier names nothing of its own (`unqualified`): the reference gives Step Functions'
`statemachinealias` and `statemachineversion` formats as the state machine's and one more `:${...}`, and no action
acts on them, and botocore documents Parameter Store's `Name` as `"name:version"` or `"name:label"`, a selector the
reference gives no type; and the Lambda guide says a request names a version or alias by its ARN in `FunctionName` or by
`Qualifier`, so a `Qualifier` past a name giving one names nothing more.
A value filling a variable named `...WithoutLeadingSlash` is read as a Parameter Store
name, without the whitespace around it and one leading `/`: a parameter's ARN is `parameter/<name>`, whether or not
its name starts with a slash. A type whose botocore ARN shape (`<Type>Arn`) takes one more path segment past its
format, which ends in a name, has an id its service mints after the name (`mintedIds`): EventBridge's connections
and API destinations, whose stored ARN the reader asks the service for, or else checks with that id open. A type
whose ARN is all an id its service mints is named by the members its service finds it by (`find`): those botocore
documents as its key ("Scalable targets are uniquely identified by the combination of resource ID, scalable
dimension, and namespace"), or else a name of it where no request of the namespace gives the id (a Redshift
Serverless namespace by its `namespaceName`), and the reader asks the service for the ARN they find, or else checks
the ARN with its id open, as for a create. An id of a nested record also finds the containing resource and the
resource ids held beside it: a NetworkInterface's Attachment holds AttachmentId beside InstanceId. Each selected
reference type is found by that id, with the same typed caller fallback when no stored record exists. A member
naming a resource the reference gives no type, whose botocore
record holds it beside members named after types the action acts on, names those through it (`through`): a Data
API session's `SessionData` holds its `SessionId` beside the `ClusterIdentifier` or `WorkgroupName` it runs on, and
the reader asks the service for the ARN of the caller's resource at the other end, or else names none. A member
whose botocore shape takes an alias as well as the type's ARN, named for the type with a word before it
(`IncomingKeyIdentifier`), names a resource of the type, which its service resolves. A type named by its variables takes one no member fills from the ARN of another type the action acts
on whose format is that variable alone, given by the one top-level ARN member named after that type: a permission
set an IAM Identity Center create makes has the id of the instance its `InstanceArn` names.

The Service Reference is live rather than a pinned dependency, so a fresh generation is not
byte-identical. The two gates split along the sources:

- `--check` is offline and needs the pinned botocore. The file must be well-formed, and every
  operation's resources must be exactly what the rules give from botocore for the resource types and
  ARN formats the file records, so a hand-edited entry fails.
  Its namespaces, the reasons it gives for those it does not read, and its other namespaces must be
  the generator's, so a namespace taken out of `NAMESPACES` without the file regenerated fails.
- `--verify` is online and stdlib-only. Every operation must still be checked as the action, on the
  resource types, the file records, and every type must still have its ARN format; every forwarded
  action must still act on the type, of the format and with the `ViaService` key, the file records,
  and still be missing from what the reference lists for its operations. An operation AWS
  has added is reported without failing: until the next sync it is checked on `*`, where it was
  before this file existed.

Run from anywhere in the repo:
    python3 tools/aws/regen_iam_request_resources.py           # rewrite the vendored file in place
    python3 tools/aws/regen_iam_request_resources.py --check   # offline: resources match botocore
    python3 tools/aws/regen_iam_request_resources.py --verify  # online: actions and types match AWS
    python3 tools/aws/regen_iam_request_resources.py --source-dir <dir>  # read saved <svc>.json files
"""
from __future__ import annotations

import argparse
import functools
import json
import re
import sys
from collections.abc import Callable, Iterable, Iterator
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

import fetch_apigateway_arn_formats
import fetch_apigateway_tag_inheritance
import fetch_athena_glue_ddl_permissions
import fetch_backup_arn_formats
import fetch_bedrock_runtime_required_actions
import fetch_cli_examples
import fetch_cloudwatch_dataset_events
import fetch_codeartifact_permissions
import fetch_dms_arn_formats
import fetch_dms_tag_keys
import fetch_dynamodb_permissions
import fetch_eks_access_entry_principals
import fetch_elasticbeanstalk_conditions
import fetch_eks_conditions
import fetch_ec2_conditions
import fetch_ec2_id_examples
import fetch_ec2_request_samples
import fetch_glue_catalog_arns
import fetch_iam_identifiers
import fetch_kms_api_permissions
import fetch_kms_conditions
import fetch_lambda_permissions
import fetch_mwaa_airflow_roles
import fetch_payment_cryptography_conditions
import fetch_pi_iam
import fetch_ram_conditions
import fetch_rds_cluster_group_permissions
import fetch_rds_conditions
import fetch_redshift_glue_catalog_policies
import fetch_required_resource_types
import fetch_resource_explorer_permissions
import fetch_s3_access_points
import fetch_s3express_access_points
import fetch_s3_multi_region_access_points
import fetch_s3_object_lambda
import fetch_s3_tag_inheritance
import fetch_s3_typed_tag_keys
import fetch_secretsmanager_cross_account_replication
import fetch_secretsmanager_required_permissions
import fetch_ses_address_conditions
import fetch_ses_override_permissions
import fetch_ses_sending_conditions
import fetch_smithy_required_actions
import fetch_dynamodb_cross_account_operations
import fetch_kinesis_cross_account_actions
import fetch_lambda_cross_account_actions
import fetch_sns_topic_policy_actions
import fetch_sqs_owner_accounts
import fetch_sqs_redrive_permissions
import fetch_ssm_conditions
import fetch_ssm_session_permissions
import fetch_sso_conditions
import fetch_verifiedpermissions_alias_permissions
import regen_iam_passed_network_connectors
from fetch_bedrock_managed_agents_routes import single
from regen_iam_authorized_actions import (ROUTES as ROUTES_FILE, authorized_actions, fetch_references,
                                          load_s3_required, route_methods, s3_query_parameters, s3_version_choices,
                                          vendored_sections)
from regen_iam_passed_roles import (
    NAMESPACE_RE,
    OPERATION_RE,
    _shown,
    load_models,
    namespace_of,
    namespace_problems,
    rest_operations,
)
from regen_partitions import load_model as load_json_file
from regen_partitions import resolve_botocore_data
from regen_query_services import VERSION_MARK, client_of, latest_model_dir
from regen_rest_routes import ROUTED_LABEL_RE
from regen_rest_routes import catalog_id_members
from regen_rest_routes import routed_located
from regen_rest_routes import routed_models
from regen_rest_routes import routed_routes
from regen_rest_routes import routed_sources
from regen_rest_routes import scopes as rest_scopes
from served_namespaces import reference_namespaces
from request_shapes import load_model as load_service_model
from request_shapes import reached, referred
from vendored_sources import member_lines

REPO_ROOT = Path(__file__).resolve().parents[2]
# The botocore models whose routes tell a request's operation apart.
REST_CLIENTS = routed_models()
OUTPUT = REPO_ROOT / "src/main/resources/aws/iam-request-resources.json"
DIMENSION_SOURCES = {"pi": fetch_pi_iam.OUTPUT}
DIMENSION_FETCHERS = {"pi": fetch_pi_iam}

# ---------------------------------------------------------------------------------------------------------------------
# MEASURED: what AWS was measured to check where neither botocore nor the Service Reference says it.
#
# This is the only place in the generator that states an operation's resources by hand, and it is closed to
# everything but measured AWS behaviour. An entry is admitted only when ALL of these hold:
#
#   1. From AWS. Its evidence is AWS itself: a policy probe run against real AWS with real credentials, published
#      with its cases and results in a Floci pull request, an AWS response recorded verbatim (an AccessDenied
#      message naming the resource AWS checked), or AWS's documentation (a user guide, an API reference) saying it
#      in so many words, the sentence quoted. An analogy with another operation, a reading of the request's shape
#      and what a Floci handler does are NOT evidence: a fact one of those gives belongs in a rule, which reads it
#      from botocore or the Service Reference for every operation.
#   2. Absent from the metadata. The Service Reference lists none of the entry's resource types for the
#      operation's action, so no rule can read them; an entry for a type the reference lists is refused.
#   3. Needed. The rules do not already give the entry's resources; an entry they give is refused, so one a later
#      rule, a botocore bump or a reference update makes redundant is taken out rather than kept.
#   4. Cited. Its evidence names where the measurement is, with at least one https:// link to it.
#
# An entry may instead name another action AWS checks the caller for, as the request the operation's service makes
# as the caller (`{"action", "of"}`), on what botocore's record of the operation's type `of` holds in the member
# named after the action's namespace and the variable of the type the action acts on; everything else is read: the
# type and ARN format the reference gives the action, that member, the operation's endpoint prefix, and the
# namespace's `ViaService` key where the reference lists it for the action. Rules 1 and 4 hold for it as for any
# entry; for 2, the reference does not list the action among the operation's authorized actions, and for 3, the
# action acts on one resource type with an ARN format, `of` is a type the operation's action acts on, and botocore's
# record of it has the member (`check_forwarded`, `forwarded_actions`, `forwarded_for`).
#
# The generator enforces 2 to 4 (`measured_resources`); review enforces 1. Never add an entry to make a check pass,
# to keep Floci's existing behaviour, or because a handler acts on a resource: find what AWS does first, or leave the
# operation to the rules. Floci services never state what an operation acts on either (`StoredResourceArns` only
# looks up what a service holds), so this table is the whole of the hand-stated part of the file.
# ---------------------------------------------------------------------------------------------------------------------
_SEND_TASK_EVIDENCE = (
    "real AWS probes in https://github.com/floci-io/floci/pull/7277 (boto3 against us-east-1 on 2026-11-02, a fresh "
    "assumed role per case holding only the policy under test) authorize an activity's task token on its activity and "
    "a .waitForTaskToken integration's on its unqualified state machine, a grant on a version ARN failing and a deny "
    "on one not applying; AWS's recorded denial of SendTaskSuccess for such a token names 'on resource: "
    "<stateMachineArn>' (https://github.com/aws/aws-emulator/blob/main/issues/things-that-do-not-work/"
    "20261109T171600Z-stepfunctions-step-functions-the-accessdeniedexception-for-states-sendtasksuccess-names.md); "
    "the Service Reference lists no resource type for the action, and the token is resolved by the service (find)")
_SNAPSHOT_KEY_EVIDENCE = (
    "the Redshift Management Guide, 'Sharing a snapshot' "
    "(https://docs.aws.amazon.com/redshift/latest/mgmt/working-with-snapshot-share-snapshot.html): 'When you provide "
    "access to an encrypted snapshot, Redshift requires that the AWS KMS customer managed key used to create the "
    "snapshot is shared with the account or accounts performing the restore. If the key isn't shared, attempting to "
    "restore the snapshot results in an access-denied error', the key policy naming the restoring account and "
    "allowing 'the kms:Decrypt action'; and 'Authorizing use of an AWS KMS customer managed key with Amazon Redshift "
    "(Provisioned) and Amazon Redshift Serverless' "
    "(https://docs.aws.amazon.com/redshift/latest/mgmt/authorizing-kms-customer-managed-key.html): 'To create and use "
    "an Amazon Redshift provisioned cluster or an Amazon Redshift Serverless resource that is encrypted with a "
    "customer managed key, a user must have permission to call the following operations on the customer managed key', "
    "kms:Decrypt among them; the Service Reference lists no KMS action for either restore")
MEASURED: dict[str, tuple[list[dict], str]] = {
    "dsql:ListClusters": (
        [{"type": "Cluster", "fill": {}}],
        "AWS's AccessDenied message recorded verbatim in https://github.com/floci-io/floci/pull/6328 (Aurora DSQL, "
        "eu-west-1, 2026-10-23): a session policy denying dsql:CreateCluster and dsql:ListClusters refused both "
        "'... on resource: arn:aws:dsql:eu-west-1:<account>:cluster/* with an explicit deny in a session policy'; the "
        "Service Reference lists no resource type for ListClusters"),
    "appconfig:StartConfigurationSession": (
        [{"type": "application", "fill": {}, "find": ["ApplicationIdentifier"]}],
        "AWS's own fidelity check, verified against two sandboxed AWS accounts "
        "(https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/appconfigdata/"
        "check_start_session_missing_permission_access_denied.py): a principal with no AppConfig permissions is refused "
        "StartConfigurationSession with 'User: <session> is not authorized to perform: "
        "appconfig:StartConfigurationSession on resource: arn:aws:appconfig:<region>:<account>:application/<app_id>', "
        "the application its ApplicationIdentifier names, which botocore documents as 'The application ID or the "
        "application name', so AppConfig finds it by either; the Service Reference lists only configuration for the "
        "action"),
    "eks:CreateCluster": (
        [{"type": "cluster", "fill": {"ClusterName": "name"}}],
        "the Amazon EKS User Guide, 'Amazon EKS identity-based policy examples', 'Create a Kubernetes cluster on the "
        "AWS Cloud' (https://docs.aws.amazon.com/eks/latest/userguide/security-iam-id-based-policy-examples.html): "
        "'This example policy includes the minimum permissions required to create an Amazon EKS cluster named "
        "my-cluster in the us-west-2 AWS Region', its statement allowing 'eks:CreateCluster' on "
        "'arn:aws:eks:us-west-2:111122223333:cluster/my-cluster', and 'If you see a warning that says The actions in "
        "your policy do not support resource-level permissions and require you to choose All resources in the AWS "
        "Management Console, it can be safely ignored'; the Service Reference lists no resource type for the action"),
    "dynamodb:ListTables": (
        [{"type": "table", "fill": {}}],
        "real AWS probes in https://github.com/floci-io/floci/pull/7336 (27 policy cases with real AWS STS role "
        "sessions) accept an allow and enforce a deny on arn:<partition>:dynamodb:<region>:<account>:table/*, the "
        "literal table/* (table/? matches it, table/ does not), whatever TableName or ExclusiveStartTableName the "
        "request gives; AWS's recorded denial names 'on resource: arn:aws:dynamodb:<region>:<acct>:table/*' "
        "(https://github.com/aws/aws-emulator/blob/main/issues/things-that-do-not-work/"
        "20261024T015148Z-dynamodb-does-not-enforce-iam-listtables-succeeds-for.md); the Service Reference lists no "
        "resource type for the action"),
    "es:ListDomainNames": (
        [{"type": "domain", "fill": {}}],
        "real AWS probes in https://github.com/floci-io/floci/issues/9039 (OpenSearch, us-east-1, 2026-11-19, an "
        "assumed role per case): with no permissions the call is refused '... is not authorized to perform: "
        "es:ListDomainNames on resource: arn:aws:es:us-east-1:<account>:domain/* because no identity-based policy "
        "allows the es:ListDomainNames action', and a role whose one statement allows the action on domain/* alone "
        "is allowed it; the Service Reference lists no resource type for the action"),
    "s3tables:ListTableBuckets": (
        [{"type": "TableBucket", "fill": {}}],
        "real AWS probes in https://github.com/floci-io/floci/issues/9039 (S3 Tables, us-east-1, 2026-11-19, an "
        "assumed role per case): with no permissions the call is refused '... is not authorized to perform: "
        "s3tables:ListTableBuckets on resource: arn:aws:s3tables:us-east-1:<account>:bucket/* because no "
        "identity-based policy allows the s3tables:ListTableBuckets action', and a role whose one statement allows "
        "the action on bucket/* alone is allowed it; the Service Reference lists no resource type for the action"),
    "eks:ListClusters": (
        [{"type": "cluster", "fill": {}}],
        "real AWS probes in https://github.com/floci-io/floci/issues/9039 (Amazon EKS, us-east-1, 2026-11-19, an "
        "assumed role per case): with no permissions the call is refused '... is not authorized to perform: "
        "eks:ListClusters on resource: arn:aws:eks:us-east-1:<account>:cluster/* because no identity-based policy "
        "allows the eks:ListClusters action', and a role whose one statement allows the action on cluster/* alone "
        "is allowed it; the Service Reference lists no resource type for the action"),
    **{f"states:{operation}": ([{"type": kind, "fill": {}, "find": ["taskToken"]} for kind in ("activity", "statemachine")],
                               _SEND_TASK_EVIDENCE)
       for operation in ("SendTaskSuccess", "SendTaskFailure", "SendTaskHeartbeat")},
    **{operation: ([{"action": "kms:Decrypt", "of": "snapshot"}], _SNAPSHOT_KEY_EVIDENCE)
       for operation in ("redshift:RestoreFromClusterSnapshot", "redshift-serverless:RestoreFromSnapshot")},
}

# ---------------------------------------------------------------------------------------------------------------------
# STATEMENT_SOURCES: the statements an operation's request carries that its service runs against another service as
# the caller, and the vendored page each one's permissions come from.
#
# This is one of the file's sources besides botocore and the Service Reference (`PATH_SOURCES`,
# `PERMISSION_SOURCES` and `REQUIRED_TYPE_SOURCE` are the others),
# granted for Athena's DDL statements alone: it is not a place for any other table. Its file is written by its own
# script from AWS's documentation, unchanged
# (tools/aws/fetch_athena_glue_ddl_permissions.py, with a prompt beside the file for rebuilding it when the page's
# layout changes), and the generator only reads it (`statement_requests`): nothing about a statement is stated here.
# ---------------------------------------------------------------------------------------------------------------------
STATEMENT_SOURCES: dict[str, Path] = {
    "athena:StartQueryExecution": REPO_ROOT / "tools/aws/sources/athena-glue-ddl-permissions.json",
}
# ---------------------------------------------------------------------------------------------------------------------
# ROLE_STATEMENT_SOURCES: the statements a service runs against another service as a role its caller names, and the
# vendored page whose examples give each the policy it needs.
#
# Redshift runs the statements of an external schema against the AWS Glue Data Catalog as the schema's role, and its
# guide says the role's policy decides what it may do there: "If you use AWS Glue for your data catalog, you can apply
# fine-grained access control to the AWS Glue Data Catalog with your IAM policy." Its file is written by its own script
# from the Amazon Redshift Database Developer Guide, unchanged (tools/aws/fetch_redshift_glue_catalog_policies.py), and
# the generator only reads it (`role_statement_requests`): each example's statements stay as the page writes them, for
# the service's own parser to read, and nothing about a statement is stated here.
# ---------------------------------------------------------------------------------------------------------------------
ROLE_STATEMENT_SOURCES: dict[str, Path] = {
    "redshift": fetch_redshift_glue_catalog_policies.OUTPUT,
}
ROLE_STATEMENT_FETCHERS = {
    "redshift": fetch_redshift_glue_catalog_policies,
}
# What a row's sentence says when its policy names partition actions a table without partitions does not need.
UNPARTITIONED_RE = re.compile(r"does not have partitions, do not include partition actions", re.I)

# ---------------------------------------------------------------------------------------------------------------------
# PATH_SOURCES: the namespaces whose management calls AWS authorizes as the HTTP method of the request, on the resource
# its path names, and the vendored pages that say so.
#
# Granted for API Gateway alone, whose developer guide says it ("The API-managing Action expression has the format
# apigateway:action, where action is one of the following API Gateway actions: GET, POST, PUT, DELETE, PATCH", and
# "API Gateway resources have the following ARN format: arn:aws:apigateway:region::resource-path-specifier") and lists
# each resource's ARN in its ARN reference. Its file is written by its own script from those pages, unchanged
# (tools/aws/fetch_apigateway_arn_formats.py), and the generator only reads it (`routed_resources`): nothing about a
# route is stated here.
# ---------------------------------------------------------------------------------------------------------------------
PATH_SOURCES: dict[str, Path] = {
    "apigateway": REPO_ROOT / "tools/aws/sources/apigateway-arn-formats.json",
}

# ---------------------------------------------------------------------------------------------------------------------
# RESOURCE_POLICY_SOURCES: the namespaces whose documentation says what a resource policy of theirs grants, and the
# vendored sources that say so. Each gives the actions a policy grants another account on the resource it is attached
# to (`actions`), with the sentence saying such a grant lets that account act on the resource (`grants`), and the
# actions a policy may name that the Service Reference does not list (`policyOnly`), each with what was recorded of it.
# One whose documentation lists API operations rather than actions gives those (`operations`), each granted as the action
# it is authorized as (`granted_in_its_account`).
#
# Granted for SNS. Its developer guide lists the actions a topic policy grants ("Amazon SNS supports the actions shown
# in the following table") and says what a grant to another account gives it ("After this statement is added, the AWS
# account 1111-2222-3333 will have permission to publish messages to the topic" of 444455556666), so a request of one
# of those actions naming another account's topic acts on that topic, which `with_in_its_account` reads in the account
# its ARN names. AWS's emulator of SNS gives the actions a policy statement of SNS may name as the operations of its
# model and one action beyond them, which no operation has ("Recorded evidence: a topic access policy whose statement
# allows `SNS:Subscribe`, `SNS:Receive` and `SNS:GetTopicAttributes` is accepted and takes effect on the topic's
# authorization decisions"), which `policy_actions` adds to the namespace's actions, acting on no type, as the source
# names none. tools/aws/fetch_sns_topic_policy_actions.py vendors both. Each file is written by its own script from its
# sources, unchanged, and the generator only reads it: nothing about an action is stated here.
#
# Granted for Lambda. Its developer guide lists the operations a function's policy grants ("The following Lambda API
# actions support resource-based policies") and says whom such a policy grants them to ("With resource-based permissions
# policies, you can grant other AWS accounts, users, organizations, and AWS services access to your Lambda Event
# Functions"). tools/aws/fetch_lambda_cross_account_actions.py vendors both.
#
# Granted for DynamoDB. Its developer guide gives, for each API operation, whether it has cross-account support, in
# tables of rows "| Data Plane - Tables/indexes APIs | Resource-based policy support | Cross-account support |", and
# says a table ARN names another account's table ("The table name parameter in the DynamoDB data plane and control plane
# APIs accept complete Amazon Resource Name (ARN) of the table to support cross-account operations"). The operations a
# row gives cross-account support are its `operations`. tools/aws/fetch_dynamodb_cross_account_operations.py vendors
# every row and both sentences.
#
# Granted for Kinesis. Its developer guide lists the actions a resource-based policy can share ("Kinesis Data Streams
# actions that can be shared"), each with the stream or the consumer it acts on, and says a cross-account action names
# that resource by its ARN ("To perform a cross-account action, you must specify the stream ARN for data stream access,
# the queue ARN for queue access, and the consumer ARN for registered consumer access"). The table's actions are its
# `actions`. tools/aws/fetch_kinesis_cross_account_actions.py vendors every row and both sentences.
# ---------------------------------------------------------------------------------------------------------------------
RESOURCE_POLICY_SOURCES: dict[str, Path] = {
    "dynamodb": fetch_dynamodb_cross_account_operations.OUTPUT,
    "kinesis": fetch_kinesis_cross_account_actions.OUTPUT,
    "lambda": fetch_lambda_cross_account_actions.OUTPUT,
    "sns": fetch_sns_topic_policy_actions.OUTPUT,
}
RESOURCE_POLICY_FETCHERS = {
    "dynamodb": fetch_dynamodb_cross_account_operations,
    "kinesis": fetch_kinesis_cross_account_actions,
    "lambda": fetch_lambda_cross_account_actions,
    "sns": fetch_sns_topic_policy_actions,
}

# ---------------------------------------------------------------------------------------------------------------------
# PERMISSION_SOURCES: the namespaces whose documentation says which resources an operation's actions are each checked
# on where a request names several, and where the service reads a resource the request leaves out, and the vendored
# pages that say so.
#
# Granted for KMS and DynamoDB. KMS's developer guide's permissions table says it ("kms:ReEncryptFrom on the KMS key
# used to decrypt", "kms:ReEncryptTo on the KMS key used to encrypt"; UpdateAlias "on three resources: The alias, The
# currently associated KMS key, The newly associated KMS key"), its API reference says Decrypt's key may come from its
# ciphertext ("AWS KMS can get the KMS key from metadata that it adds to the symmetric ciphertext blob"), and its key
# identifiers give an alias name as the alias ARN's resource ("alias/<alias-name>");
# tools/aws/fetch_kms_api_permissions.py vendors those pages and `permission_resources`, `with_from_metadata` and
# `named_resources` read them. DynamoDB's
# developer guide gives the action each PartiQL statement's verb and each transaction item's kind is checked as ("To
# read items using PartiQL for DynamoDB, you must have dynamodb:PartiQLSelect permission on the table or index";
# "Permissions for Put, Update, Delete, and Get actions are governed by the permissions used for the underlying
# PutItem, UpdateItem, DeleteItem, and GetItem operations"), the scope of each action a bulk put items operation
# needs ("dynamodb:BulkPutItems | The target table") and the actions a restore needs on its target table ("DynamoDB
# read and write permissions on the target table are necessary for restore functionality", under example policies
# allowing them); tools/aws/fetch_dynamodb_permissions.py vendors those pages and `item_resources`,
# `statement_resources`, `action_table_resources` and `policy_note_resources` read them. And granted for IAM: its
# identifiers give each
# type's ARN with a name and its path ("arn:aws:iam::account:user/user-name-with-path"; "If you use the IAM API or AWS
# Command Line Interface (AWS CLI) to create IAM resources, you can add an optional path") and its API reference what
# an operation acts on where its request does not say ("If you do not specify a user name, IAM determines the user name
# implicitly based on the AWS access key ID used to sign the request to this operation"; "must have permission to
# change the role group with the old name and the new name"); tools/aws/fetch_iam_identifiers.py vendors those pages
# and `with_paths`, `with_renames`, `with_signing_user`, `with_same_as_arn` and `with_formats` read them. For SSM,
# the Session Manager guide and API examples identify the EC2 target and implicit shell document. CodeArtifact's user
# guide gives the permissions CopyPackageVersions is checked as, each on a repository its request names ("The user
# calling copy-package-versions must have the ReadFromRepository permission on the source repository and the
# CopyPackageVersions permission on the destination repository"), and the ARN of a package with no namespace ("The ARN
# for an npm package without a scope has the empty string for the namespace field": `package/my_domain/my_repo/npm//
# react`); tools/aws/fetch_codeartifact_permissions.py vendors those pages and `caller_permission_resources` and
# `with_empty_variables` read them. Amazon SQS's developer guide groups, in its steps to configure a dead-letter queue
# redrive's minimum permissions, the actions of each queue ("Permissions for the DLQ (source queue):
# sqs:StartMessageMoveTask, ..., sqs:ReceiveMessage, sqs:DeleteMessage, sqs:GetQueueAttributes", "Permissions for
# destination queue: sqs:SendMessage"), which place the actions the Service Reference lists an operation as authorized
# by; tools/aws/fetch_sqs_redrive_permissions.py vendors the page and `group_permission_resources` reads it. AWS
# Secrets Manager's API reference gives each operation's required permissions ("Required permissions:
# secretsmanager:ValidateResourcePolicy and secretsmanager:PutResourcePolicy");
# tools/aws/fetch_secretsmanager_required_permissions.py vendors the page of each operation the Service Reference lists
# as authorized by another of its actions, and `required_permission_resources` reads what each always needs. AWS
# Lambda's developer guide gives what adding a layer to a function needs ("Make sure that you have permission to call
# the GetLayerVersion API on the layer version"), and what using a customer-managed runtime needs, each action with its
# resource and the requests it is checked on ("lambda:AssociateRuntimeVersion - Lets the caller set a function to a
# specific runtime version ... The resource is the runtime version ARN"; "PutRuntimeManagementConfig, to set a
# function to a specific runtime version"); tools/aws/fetch_lambda_permissions.py vendors both pages and
# `api_permission_resources` checks each action, where the Service Reference lists it as authorizing an operation
# (CreateFunction, UpdateFunctionConfiguration; PutRuntimeManagementConfig) the page checks it on, on each value of the
# request's member holding botocore's ARN shape for the type (`LayerVersionArn`, `Layers`; `RuntimeVersionArn`). Its
# page on fine-tuning policies lists the actions a version or alias ARN restricts, where the Service Reference gives the
# function alone ("Invoke (Permission: lambda:InvokeFunction)": "Function version", "Function alias"); the same script
# vendors the table and `qualified_resources` reads it. The
# Aurora User Guide's IAM page for database cluster groups gives what each group action is authorized against
# ("rds:CreateDBClusterGroup * (the group doesn't exist yet)"), where the
# Service Reference lists cluster-group for the create and a group's ARN holds a resource ID its service mints;
# tools/aws/fetch_rds_cluster_group_permissions.py vendors the page's table and `authorized_against_resources` checks
# an action its row authorizes against `*` alone there. The Verified Permissions User Guide's page on controlling access
# to policy store aliases gives what a request naming its policy store by an alias is authorized as ("Amazon Verified
# Permissions authorizes verifiedpermissions:GetPolicyStoreAlias against the policy store alias and the requested
# operation against the associated policy store"); tools/aws/fetch_verifiedpermissions_alias_permissions.py vendors the
# sentence and `alias_resources` checks that action through the member on each operation whose request has it. The AWS
# Resource Explorer API reference gives each operation's minimum permissions, each action with its resource ("Action:
# resource-explorer-2:GetView Resource: the ARN of each view you want to retrieve");
# tools/aws/fetch_resource_explorer_permissions.py vendors each operation's list and `minimum_permission_resources`
# checks an action beside the operation's own on each ARN of the type the words name its request gives. Each
# file is written by its own script from the pages, unchanged, and the generator only reads it: nothing about an
# operation is stated here.
# ---------------------------------------------------------------------------------------------------------------------
PERMISSION_SOURCES: dict[str, Path] = {
    "codeartifact": REPO_ROOT / "tools/aws/sources/codeartifact-permissions.json",
    "kms": REPO_ROOT / "tools/aws/sources/kms-api-permissions.json",
    "dynamodb": REPO_ROOT / "tools/aws/sources/dynamodb-permissions.json",
    "iam": REPO_ROOT / "tools/aws/sources/iam-identifiers.json",
    "ssm": REPO_ROOT / "tools/aws/sources/ssm-session-permissions.json",
    "sqs": REPO_ROOT / "tools/aws/sources/sqs-redrive-permissions.json",
    "secretsmanager": REPO_ROOT / "tools/aws/sources/secretsmanager-required-permissions.json",
    "lambda": REPO_ROOT / "tools/aws/sources/lambda-permissions.json",
    "rds": REPO_ROOT / "tools/aws/sources/rds-cluster-group-permissions.json",
    "verifiedpermissions": REPO_ROOT / "tools/aws/sources/verifiedpermissions-alias-permissions.json",
    "resource-explorer-2": REPO_ROOT / "tools/aws/sources/resource-explorer-permissions.json",
}
# STEP_SOURCES: the namespaces whose vendored guide gives, for an operation whose request names two resources of one type,
# the one its own action is needed on, or the one it makes ("To associate a replica, the primary-account owner needs
# secretsmanager:AssociateCrossAccountReplica ... on the primary secret"; "To create the replica secret, the
# replica-account owner needs secretsmanager:CreateSecret"), so a member botocore documents as the ARN of the other
# ("The ARN of the replica secret in the other account") names nothing the action is checked on (`other_step_members`).
# Granted for Secrets Manager, whose cross-account replication names a primary secret and its replica in two accounts
# (tools/aws/fetch_secretsmanager_cross_account_replication.py). Every other namespace's rows are unchanged.
STEP_SOURCES: dict[str, Path] = {
    "secretsmanager": fetch_secretsmanager_cross_account_replication.OUTPUT,
}
STEP_FETCHERS = {
    "secretsmanager": fetch_secretsmanager_cross_account_replication,
}
# The script that writes each namespace's permission source, whose pages `verify_sources` reads it against.
PERMISSION_FETCHERS = {
    "codeartifact": fetch_codeartifact_permissions,
    "kms": fetch_kms_api_permissions,
    "dynamodb": fetch_dynamodb_permissions,
    "iam": fetch_iam_identifiers,
    "ssm": fetch_ssm_session_permissions,
    "sqs": fetch_sqs_redrive_permissions,
    "secretsmanager": fetch_secretsmanager_required_permissions,
    "lambda": fetch_lambda_permissions,
    "rds": fetch_rds_cluster_group_permissions,
    "verifiedpermissions": fetch_verifiedpermissions_alias_permissions,
    "resource-explorer-2": fetch_resource_explorer_permissions,
}

# ---------------------------------------------------------------------------------------------------------------------
# ARN_FORMAT_SOURCES: the namespaces whose Service Reference formats have a wildcard where the resource or the account
# goes, and the vendored pages that say what goes there.
#
# Granted for DMS and AWS Backup. DMS's User Guide gives the syntax of a DMS ARN ("An ARN for an AWS DMS resource uses
# the following syntax: arn:aws:dms:region:account number:resourcetype:resourcename"; "resourcename is the resource name
# assigned to the AWS DMS resource"), where the Service Reference ends each DMS format in a wildcard
# (`arn:${Partition}:dms:${Region}:${Account}:endpoint:*`), which no ARN a request names matches as written.
# tools/aws/fetch_dms_arn_formats.py vendors the page, pairs its syntax with each such format by its resource type and
# writes the format with the page's placeholder where the wildcard was; `arn_formats` takes those formats as they stand,
# each checked to differ from the Service Reference's only there. AWS Backup's Developer Guide gives each kind of
# recovery point's ARN with the account, or nothing, where the Service Reference's recovery point format has a wildcard
# (`arn:${Partition}:${Vendor}:${Region}:*:${ResourceType}:${RecoveryPointId}`); tools/aws/fetch_backup_arn_formats.py
# vendors that table and writes the format with the account variable there, and each row as a format of its own
# (`alternateFormats`), which `alternate_formats` takes where the type's format does not fit it already: an EBS
# snapshot's `snapshot/${RecoveryPointId}`, no colon between its type and id. Nothing about a format is stated here.
# ---------------------------------------------------------------------------------------------------------------------
ARN_FORMAT_SOURCES: dict[str, Path] = {
    "backup": REPO_ROOT / "tools/aws/sources/backup-arn-formats.json",
    "dms": REPO_ROOT / "tools/aws/sources/dms-arn-formats.json",
}
# A source may also record what AWS answers each of the namespace's creates with (`creates`), from AWS's recorded
# exchanges and botocore's examples: the ARN of what a create makes ending in a member of the request, or in a value no
# member gives, which `with_recorded_mints` leaves open, as the rule for a variable a create's response answers does.
# The script that writes each namespace's ARN format source, whose pages `verify_sources` reads it against.
ARN_FORMAT_FETCHERS = {
    "backup": fetch_backup_arn_formats,
    "dms": fetch_dms_arn_formats,
}

# ---------------------------------------------------------------------------------------------------------------------
# CATALOG_SOURCES: the namespaces whose requests name the catalog of nested catalogs a resource is in, and the vendored
# pages that say how its ARN names that catalog.
#
# Granted for AWS Glue. Its Developer Guide gives each Data Catalog resource's ARN with an example, a database and a
# table of a nested catalog under the catalog's path (`catalog/s3tablescatalog/amzn-s3-demo-bucket1`,
# `database/s3tablescatalog/amzn-s3-demo-bucket1/nsdb1`); its page on the Iceberg REST endpoint styles a catalog ID
# (`accountId:catalog1/catalog2`, and `accountID` for an account's default catalog); and its page on adding databases
# and tables to the S3 Tables catalog passes one to the AWS CLI
# (`--catalog-id "account-id:s3tablescatalog/my-catalog"`).
# tools/aws/fetch_glue_catalog_arns.py vendors them as they stand; `catalog_reading` joins them to botocore's requests
# and the Service Reference's formats, and `with_catalog` gives the rows it reads a `catalog`. Nothing about a catalog
# is stated here.
# ---------------------------------------------------------------------------------------------------------------------
CATALOG_SOURCES: dict[str, Path] = {
    "glue": fetch_glue_catalog_arns.OUTPUT,
}
# The script that writes each namespace's catalog source, whose pages `verify_sources` reads it against.
CATALOG_FETCHERS = {
    "glue": fetch_glue_catalog_arns,
}

# TAG_INHERITANCE_SOURCES: the namespaces whose resources inherit the tags of a parent, and the vendored page that says
# which parents. Granted for API Gateway and S3. API Gateway's Developer Guide says that in its V1 API "child resources
# inherit the tags that are set on parent resources", naming RestApi, DomainName and UsagePlan as the parents, and that
# a resource's own tag "takes precedence"; tools/aws/fetch_apigateway_tag_inheritance.py vendors those sentences. The
# S3 User Guide says "you can control access to S3 resources based on the bucket's tags", its example conditioning
# s3:GetObject on an object on aws:ResourceTag; tools/aws/fetch_s3_tag_inheritance.py vendors it, naming no type, the
# parent being the type the example's object lies in (`example_parents`), and its pages on access points say a request
# made via an access point ARN reads the access point's tags (`access_point_tag_parents`). `tag_parents` gives each
# type whose resource path continues a parent's that parent (`tagParents`). Nothing about a parent is stated here.
TAG_INHERITANCE_SOURCES: dict[str, Path] = {
    "apigateway": REPO_ROOT / "tools/aws/sources/apigateway-tag-inheritance.json",
    "s3": REPO_ROOT / "tools/aws/sources/s3-tag-inheritance.json",
}
TAG_INHERITANCE_FETCHERS = {
    "apigateway": fetch_apigateway_tag_inheritance,
    "s3": fetch_s3_tag_inheritance,
}

# TYPED_TAG_KEY_SOURCES: the vendored pages saying a key grants permissions to the data in, or via, a resource by that
# resource's tags. Each page of the S3 user guide on tagging a kind of resource gives such a key a bullet opening "Use
# this condition key to grant permissions to specific data in buckets using tags" (`s3:BucketTag/`), "in table
# buckets" (`s3tables:TableBucketTag/`, which "acts on the tags applied to the table bucket that contains that table"),
# "in vector buckets" or "via access points"; tools/aws/fetch_s3_typed_tag_keys.py vendors every such bullet the guide's
# pages on tagging give. `held_tag_keys` gives each key the tags of the type the reference lists it on that the others
# lie in. Nothing about a key is stated here.
TYPED_TAG_KEY_SOURCES: dict[str, Path] = {
    "s3": fetch_s3_typed_tag_keys.OUTPUT,
}
TYPED_TAG_KEY_FETCHERS = {
    "s3": fetch_s3_typed_tag_keys,
}

# TAG_KEY_FORMAT_SOURCES: the namespaces that name a key for a resource's own tag after neither the tag key alone nor
# one of their types, and the vendored page that gives the format such a key takes. Granted for DMS. Its User Guide says
# "The tag keys are prefixed with "dms", the resource type, and the "tag" prefix", listing the format
# `dms:{resource type}-tag/{tag key}={tag value}`, and that such a key "matches a resource with the given tag", while
# "the tag prefix is "req"" for a key limiting the tags a request applies; the Service Reference lists each key of the
# format on the one type it is for (`dms:rep-tag/${TagKey}` on a replication instance). tools/aws/fetch_dms_tag_keys.py
# vendors the page, and `formatted_tag_keys` takes the format as it stands. Nothing about a key is stated here.
TAG_KEY_FORMAT_SOURCES: dict[str, Path] = {
    "dms": REPO_ROOT / "tools/aws/sources/dms-tag-keys.json",
}
TAG_KEY_FORMAT_FETCHERS = {
    "dms": fetch_dms_tag_keys,
}

# ATTACHED_TAG_KEY_SOURCES: the namespaces whose vendored key rows say which keys hold the tags attached to a kind of
# resource. Granted for RDS, whose Service Authorization Reference rows read "Filters access by the tag attached to a DB
# parameter group" (`rds:pg-tag/${TagKey}`), and "by the set of tag keys and values that can be used to tag a resource"
# for the one of a request's tags (`rds:req-tag/`), which is none (tools/aws/fetch_rds_conditions.py). The Service
# Reference lists each on the one type whose tags it holds. Nothing about a key is stated here.
ATTACHED_TAG_KEY_SOURCES: dict[str, Path] = {
    "rds": fetch_rds_conditions.OUTPUT,
}

# Fetched API response examples supplement the identifier prefixes in botocore.
ID_EXAMPLE_SOURCES = {"ec2": fetch_ec2_id_examples.OUTPUT}
ID_EXAMPLE_FETCHERS = {"ec2": fetch_ec2_id_examples}

# CLI_EXAMPLE_SOURCES: the namespaces whose requests and answers the AWS CLI's examples and botocore's API reference
# examples show (tools/aws/fetch_cli_examples.py), read where no row reads a member or names a type yet
# (`with_examples`). Granted for RDS, whose members botocore names after no type (CreateBlueGreenDeployment's
# `Source`, an `arn:aws:rds:us-east-1:123456789012:db:my-db-instance` in one example and an
# `arn:aws:rds:us-east-1:123456789012:cluster:my-aurora-mysql-cluster` in another) or after several
# (`GlobalClusterIdentifier`, which CreateGlobalCluster's example answers as the name in
# `arn:aws:rds::123456789012:global-cluster:myglobalcluster`). Nothing about a member is stated here.
CLI_EXAMPLE_SOURCES: dict[str, Path] = {
    "rds": fetch_cli_examples.OUTPUT,
}
CLI_EXAMPLE_FETCHERS = {
    "rds": fetch_cli_examples,
}

# ---------------------------------------------------------------------------------------------------------------------
# RECORD_KEY_SOURCES: namespaces not read by id (`reads_by_id`) whose resource types' condition keys are read from the
# record their service holds for the resource (`resource_keys`), each at the member the namespace's vendored key source
# names for it (the file, its list of entries, and the field of an entry naming the member), which must be a member of
# the type's botocore record, or of a structure the record holds, holding a scalar or a list of scalars, the record's
# value taken as it stands. The record is the structure named after the type, or where botocore names none so, the one
# structure an operation's output reaches holding every member the source names for the type's keys (`record_of`).
# Granted for EKS, whose access entry the Service Reference gives `eks:accessEntryType`, `eks:clusterName`,
# `eks:kubernetesGroups`, `eks:principalArn` and `eks:username`, and whose Service Authorization Reference rows name
# their members (tools/aws/fetch_eks_conditions.py: "the access entry type" is its `type`); and for KMS, whose key the
# Service Reference gives `kms:KeyOrigin`, `kms:KeySpec`, `kms:KeyUsage`, `kms:MultiRegion` and
# `kms:MultiRegionKeyType`, each of whose rows names the property of the key it holds "on any operation that is
# authorized for a KMS key" (tools/aws/fetch_kms_conditions.py: "the KeySpec property of the AWS KMS key"), all held
# by botocore's `KeyMetadata`; and for SSM, whose document the Service Reference gives `ssm:DocumentCategories` and
# `ssm:DocumentType`, whose rows name what of "a document" each holds (tools/aws/fetch_ssm_conditions.py: "a specific
# document type"), held by botocore's `DocumentDescription`, the one record holding both, which an automation
# definition's `ssm:DocumentType` is read from too; and for RDS, whose DB instance the Service Reference gives
# `rds:DatabaseClass`, `rds:DatabaseEngine`, `rds:DatabaseName`, `rds:MultiAz`, `rds:Piops`, `rds:StorageEncrypted` and
# `rds:StorageSize`, whose rows name what of it each holds (tools/aws/fetch_rds_conditions.py: "the type of DB instance
# class"), held by botocore's `DBInstance`. Its source also gives the value of an instance holding none (`unset`:
# "To indicate a DB instance that does not have PIOPS enabled, specify 0"), and says a request naming the value itself
# is read first (`requestFirst`): the class a ModifyDBInstance asks for, not the one the instance has. And for IAM
# Identity Center, whose instance, application, permission set and trusted token issuer the Service Reference gives
# `sso:PrimaryRegion`, and whose application `sso:ApplicationAccount`, each the member botocore names as the key
# (tools/aws/fetch_sso_conditions.py), the first of "the IAM Identity Center instance" (`holder`): an instance's own
# `PrimaryRegion`, and that of the instance the ARN of each other type names.
# Every other namespace's rows are unchanged.
# ---------------------------------------------------------------------------------------------------------------------
RECORD_KEY_SOURCES = {"eks": (fetch_eks_conditions.OUTPUT, "keys", "member"),
                      "kms": (fetch_kms_conditions.OUTPUT, "properties", "property"),
                      "rds": (fetch_rds_conditions.OUTPUT, "storedKeys", "member"),
                      "ssm": (fetch_ssm_conditions.OUTPUT, "documentKeys", "member"),
                      "sso": (fetch_sso_conditions.OUTPUT, "keys", "member")}
# ---------------------------------------------------------------------------------------------------------------------
# SUPPLIED_TAG_SOURCES: namespaces whose vendored source gives the tags the service itself applies to a resource, which
# takes no other: the file and the path of its list of tags in it. The Service Reference lists each as a key naming that
# one tag, so a type listing them has their prefix as a stored-tag key (`resourceTagKeys`), its service answering those
# tags alone. Granted for SSM, whose user guide says Session Manager applies `aws:ssmmessages:target-id` and
# `aws:ssmmessages:session-id` to a session and "doesn't support custom tags" (tools/aws/fetch_ssm_conditions.py).
# ---------------------------------------------------------------------------------------------------------------------
SUPPLIED_TAG_SOURCES = {"ssm": (fetch_ssm_conditions.OUTPUT, ("sessionTags", "tags"))}
# ---------------------------------------------------------------------------------------------------------------------
# ASSOCIATION_KEY_SOURCES: namespaces whose resource types have keys holding the things of a kind associated with the
# resource (`associated_keys`), each read from the namespace's vendored source (the file and its list of entries): the
# kind's plural as the key's row names it, the kind, and what of each the key holds, as the key's section of the guide
# says a policy names it by. The key's value, on a type, is that member of the entries of the one list an operation
# answers whose request holds a member named as the type and botocore documents as listing "only <plural> that are
# associated with the specified" resource, or as the one "for which you want to list all <plural>". Granted for KMS,
# whose key the Service Reference gives `kms:ResourceAliases`, whose row reads "based on aliases associated with the
# AWS KMS key" and whose section of the guide "use an alias name" (tools/aws/fetch_kms_conditions.py), which ListAliases
# answers for its `KeyId`, "Lists only aliases that are associated with the specified KMS key", in its `Aliases`'
# `AliasName`; and for Payment Cryptography, whose key and alias the Service Reference give
# `payment-cryptography:ResourceAliases`, whose row reads "aliases associated with a key" and whose user guide says
# "you specify the alias name" (tools/aws/fetch_payment_cryptography_conditions.py), which ListAliases answers for its
# `KeyArn`, "The keyARN for which you want to list all aliases", in its `Aliases`' `AliasName`. Its alias type, whose
# ARN names no key, has no such list, so it holds no such key.
# ---------------------------------------------------------------------------------------------------------------------
ASSOCIATION_KEY_SOURCES = {"kms": (fetch_kms_conditions.OUTPUT, "associations"),
                           "payment-cryptography": (fetch_payment_cryptography_conditions.OUTPUT, "associations")}
# ---------------------------------------------------------------------------------------------------------------------
# ABAC_KEY_SOURCES: namespaces whose vendored source gives, in a table, the policy type each global key on a resource's
# tags is read in, and the operations it applies to: the file, its list of rows, and the operations its rows name as
# those acting on the namespace's resource. A stored-tag key (`resourceTagKeys`) a row gives identity policies alone
# there is one the resource's own policy is evaluated without (`identityPolicyTagKeys`). Granted for KMS, whose guide's
# page on ABAC gives `aws:ResourceTag` "IAM policy only" on "KMS key resource operations"
# (tools/aws/fetch_kms_conditions.py), and says "In AWS KMS, the aws:ResourceTag/tag-key condition key is supported only
# in IAM policies. It isn't supported in key policies".
# ---------------------------------------------------------------------------------------------------------------------
ABAC_KEY_SOURCES = {"kms": (fetch_kms_conditions.OUTPUT, "abac", "KMS key resource operations")}
# The policy types a record, association or ABAC key source gives a key on the operations acting on its resource
# (`policyType`, the KMS developer guide's table of each key, or its ABAC page's table of them): read by the resource's
# own policy and by identity policies, or by identity policies alone ("IAM policies only", or "IAM policy only" on the
# ABAC page: `kms:ResourceAliases` and `aws:ResourceTag`, which the resource's policy, a KMS key policy, does not read:
# `policy_scope`).
BOTH_POLICIES_RE = re.compile(r"^Key polic(?:y|ies) and IAM policies$")
IDENTITY_POLICIES_RE = re.compile(r"^IAM polic(?:y|ies) only$")
# A member documented as an account's id: "The ID of the Amazon Web Services account that owns the VPC."
ACCOUNT_ID_DOC_RE = re.compile(r"^the id of the (?:amazon web services |aws )?account\b")

# ---------------------------------------------------------------------------------------------------------------------
# SAMPLE_SOURCES: AWS's own sample requests of a namespace's operations, each with the response AWS gave to it, which
# say what a create's request parameter becomes in the record it makes where botocore does not
# (`CreateVpcPeeringConnection`'s `PeerVpcId`, documented only as "The ID of the VPC with which you are creating the
# VPC peering connection", comes back as its `accepterVpcInfo`'s `vpcId`). Granted for EC2's API reference pages alone
# (tools/aws/fetch_ec2_request_samples.py's `PAGES`). Its file is written by its own script from those pages,
# unchanged, and the generator only reads it (`made_resource_keys`): nothing about a parameter is stated here.
# ---------------------------------------------------------------------------------------------------------------------
SAMPLE_SOURCES = {"ec2": fetch_ec2_request_samples.OUTPUT}
SAMPLE_FETCHERS = {"ec2": fetch_ec2_request_samples}

# ---------------------------------------------------------------------------------------------------------------------
# INHERITED_PARAMETER_SOURCES: namespaces whose requests may name a thing whose parameters a request takes where it
# gives none of its own, as the member naming it is documented ("Any additional parameters that you specify for the new
# instance overwrite the corresponding parameters included in the launch template", RunInstances' `LaunchTemplate`;
# `inherits_for`), each with its vendored source of the keys a request using such a thing gives the resources it is
# checked on (`inherited_keys`). The corresponding parameters are the members of the request named as members of the
# thing's data, the structure its create's request holds them in (`CreateLaunchTemplate`'s `LaunchTemplateData`).
# Granted for EC2, whose Service Authorization Reference rows say `ec2:LaunchTemplate` holds "the ARN of a launch
# template" and `ec2:IsLaunchTemplateResource` "whether users are able to override resources that are specified in the
# launch template" (tools/aws/fetch_ec2_conditions.py). The same file gives each action whose page row says the
# resources a thing specifies are checked under another action's statement (CreateFleet's "To specify resource-level
# permissions for resources specified in a launch template, you must include the resources in the RunInstances action
# statement"; `inherited_as`). Its file is written by its own script from that page, unchanged, and the generator only
# reads it. Every other namespace's rows are unchanged.
# ---------------------------------------------------------------------------------------------------------------------
INHERITED_PARAMETER_SOURCES = {"ec2": fetch_ec2_conditions.OUTPUT}
# ---------------------------------------------------------------------------------------------------------------------
# ALIAS_KEY_SOURCES: namespaces whose vendored source of condition key rows gives keys holding one of a few aliases, or
# an account's ID where the resource has none (`aliases`), each such key of a resource type then holding the alias its
# shape's member documented as holding one of them gives (`_alias_member`), and the account's ID where that member is
# empty. Granted for EC2, whose Service Authorization Reference row says `ec2:Owner` "Filters access by the owner of
# the resource (amazon, aws-marketplace, or an AWS account ID)" (tools/aws/fetch_ec2_conditions.py), which an image
# holds in `ImageOwnerAlias` ("The owner alias (amazon | aws-backup-vault | aws-marketplace)") and `OwnerId`. Every
# other namespace's keys are unchanged.
# ---------------------------------------------------------------------------------------------------------------------
ALIAS_KEY_SOURCES = {"ec2": fetch_ec2_conditions.OUTPUT}
# ---------------------------------------------------------------------------------------------------------------------
# ROW_KEY_SOURCES: vendored sources of condition key rows saying what a key no member is named as holds, each key, of
# the namespace its name gives, then holding the member of the type's shape botocore documents as that
# (`described_keys`, `_described_member`), or one of a few values the row gives, the member whose enum holds them all
# (`valued_keys`, `_valued_member`). Granted for EC2, whose Service Authorization Reference rows say `ec2:VolumeSize`
# "Filters access by the size of the volume, in GiB", which a volume holds in `Size` ("The size of the volume, in
# GiBs"), and `ec2:PlacementGroupStrategy` "Filters access by the instance placement strategy used by the placement
# group (cluster, spread, or partition)", a placement group's `Strategy` (tools/aws/fetch_ec2_conditions.py), and for
# RAM, whose row says `ram:ResourceShareName` "Filters access by a resource share with the specified name", a resource
# share's `name` ("The name of the resource share") (tools/aws/fetch_ram_conditions.py). Every other namespace's keys
# are unchanged.
# ---------------------------------------------------------------------------------------------------------------------
ROW_KEY_SOURCES = (fetch_ec2_conditions.OUTPUT, fetch_ram_conditions.OUTPUT)
INHERITED_PARAMETER_FETCHERS = {"ec2": fetch_ec2_conditions}
# A request member's documentation saying the request takes the parameters of the thing it names where it gives none.
INHERITS_RE = re.compile(r"\boverwrite the corresponding parameters included in the (?P<thing>[a-z]+(?: [a-z]+)*)\.")
# A member's documentation saying the structure holding it names a thing whose parameters each of the member's
# structures overrides ("Any parameters that you specify override the same parameters in the launch template", the
# `Overrides` of each of CreateFleet's `LaunchTemplateConfigs[]`).
OVERRIDES_RE = re.compile(r"\bany parameters that you specify override the same parameters in the "
                          r"(?P<thing>[a-z]+(?: [a-z]+)*)\.")
# A member of a request, as botocore names it.
_MEMBER_NAME_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*")

# ---------------------------------------------------------------------------------------------------------------------
# REQUIRED_TYPE_SOURCE: which resource types each action of a granted namespace always acts on, as its page of the
# Service Authorization Reference marks them ("Resource types (*required)": DeleteGroupMembership's `Group*`,
# `GroupMembership*`, `Identitystore*` and `User*`), which neither botocore nor the Service Reference says.
#
# Granted for Identity Store and EC2 (tools/aws/fetch_required_resource_types.py's `PAGES`). Its file is written by
# its own script from those pages, unchanged, and the generator only reads it (`required_types`, `scenario_types`): a
# required type no member names is one the service finds from what it holds, through the record of the resource the
# request names (`with_record_through`) or by the members a lookup names it by (`with_lookup_find`), and one a
# scenario of the action requires that the operation does not make is one the service uses for the request
# (`with_used`: RunInstances' `SCENARIO: EC2-VPC-EBS` and the others). Nothing about an action is stated here.
# ---------------------------------------------------------------------------------------------------------------------
REQUIRED_TYPE_SOURCE = fetch_required_resource_types.OUTPUT
# A resource a permissions row's list names, after the action it is checked as when it names one: "kms:ReEncryptFrom
# on the KMS key used to decrypt", "The alias (in an IAM policy)"; an action checked on no resource names none ("in an
# IAM policy in the replica Region").
PERMISSION_ITEM_RE = re.compile(r"^(?:(?P<action>[a-z0-9-]+:[A-Za-z0-9]+)\s+)?(?P<rest>.*)$")
NAMED_RESOURCE_RE = re.compile(r"^(?:on\s+)?the\s+(?P<phrase>.+?)(?:\s*\([^)]*\))?\s*$", re.I)
# What a resource is used for, as the row says ("the KMS key used to decrypt") and botocore's member documents it ("the
# KMS key that KMS will use to decrypt the ciphertext").
USED_TO_RE = re.compile(r"\buse(?:d)? to (?P<verb>[a-z]+)\b")
# The member a resource left out is read from, as a parameter's sentence names it ("from metadata that it adds to the
# symmetric ciphertext blob").
FROM_METADATA_RE = re.compile(r"\bcan get the (?P<thing>[A-Za-z ]+?) from metadata that it adds to the "
                              r"(?P<phrase>[A-Za-z ]+?)\.?$")
# The two resources a caller needs one action on, as the row's description says ("the caller needs
# kms:UpdatePrimaryRegion permission on both the multi-Region primary key that will become a replica key and the
# multi-Region replica key that will become the primary key").
BOTH_RESOURCES_RE = re.compile(r"\bneeds (?P<action>[a-z0-9-]+:[A-Za-z0-9]+) permission on both the (?P<first>.+?) and "
                               r"the (?P<second>.+?)\.?$")
# What the route of an operation is checked as, where it is not the operation's own name: the authorized-actions file
# `regen_iam_authorized_actions.py` writes, whose `authorizedByMethod` and `authorizedByModel` IamAuthorizedActions
# reads.
AUTHORIZED_ACTIONS = REPO_ROOT / "src/main/resources/aws/iam-authorized-actions.json"
# The generated table of the roles each operation passes to a service (`make iam-passed-roles-sync`), read as it
# stands, as AUTHORIZED_ACTIONS is: a member it gives as a role the operation passes holds an IAM role's ARN, which
# `iam:PassRole` is checked on, so no resource of the operation's action is read from it (`without_passed_roles`).
PASSED_ROLES = REPO_ROOT / "src/main/resources/aws/iam-passed-roles.json"
# The generated tables of the tagging actions a create needs (`make iam-tag-on-create-sync`) and of the Lambda network
# connectors an operation passes (`make iam-passed-network-connectors-sync`), read as they stand for the actions they
# check, which `unread_actions` leaves out.
TAG_ON_CREATE = REPO_ROOT / "src/main/resources/aws/iam-tag-on-create.json"
PASSED_NETWORK_CONNECTORS = REPO_ROOT / "src/main/resources/aws/iam-passed-network-connectors.json"
# The actions AWS's Smithy API models say each operation requires (tools/aws/fetch_smithy_required_actions.py), which
# mark the actions `unread_actions` gives that a model requires, when unknown.
SMITHY_REQUIRED = REPO_ROOT / "tools/aws/sources/smithy-required-actions.json"
# The sections of the authorized-actions table giving an operation actions beside the one it is checked as, by
# namespace and then operation (`authorizedByModel` by model between them), and those giving every operation of a
# namespace one (the bearer token a request authenticates with).
OPERATION_SECTIONS = ("authorizedActions", "spellings", "versioned", "companions", "perEntry", "preconditions",
                      "returnedOnlyIf", "conditionallyRequired", "governanceBypass", "missingObject", "settingHeaders",
                      "forwarded", "neededOn", "copySource")
NAMESPACE_SECTIONS = ("authTokens", "bearerTokens", "packageEndpoints")
# The ARN format the guide gives a namespace's resources, the path naming one after its empty account.
RESOURCE_PATH_FORMAT_RE = re.compile(r"arn:aws:(?P<namespace>[a-z0-9-]+):\{region}::\{resource-path-specifier}")
# A label of a route's path, `{restapi_id}`, or one taking the rest of it, `{resource_arn+}`.
ROUTE_LABEL_RE = re.compile(r"\{(?P<label>[^{}+]+)\+?}")
# A segment of an ARN format's resource path that is one variable and nothing else.
ONE_VARIABLE_SEGMENT_RE = re.compile(r"\$\{(?P<variable>\w+)}")
# The guide's variables for the partition, Region and account, which the Service Reference writes as its own.
GUIDE_VARIABLES = {"partition": "Partition", "region": "Region", "account-id": "Account"}

# Namespaces whose resources are not read yet, and why.
NOT_COVERED: dict[str, str] = {
    "autoscaling": "not read yet: a group's ARN, `autoScalingGroup:${GroupId}:autoScalingGroupName/${GroupFriendlyName}`, "
                   "carries an id Auto Scaling mints before its name, and no rule fills `GroupFriendlyName` from the "
                   "`AutoScalingGroupName` its requests give, the format's own label before it, while the rule naming a "
                   "variable after the type fills `GroupId` from `PlacementGroup`",
    "cloudhsm": "not read yet: its ARN formats end in ${CloudHsmClusterInstanceName} and "
                "${CloudHsmBackupInstanceName}, names, while its requests give ClusterId and BackupId, ids, which the "
                "rules do not fill a name from, so nearly every operation's resource would be left open",
    "codedeploy": "not read yet: the Service Reference gives an on-premises instance's ARN as "
                  "`instance:${InstanceName}`, while the CodeDeploy permissions reference gives "
                  "arn:aws:codedeploy:region:account-id:instance/instance-ID and AWS's GetOnPremisesInstance example "
                  "answers instance/<name>_<id>, an id the service mints after the name; reading it needs that format "
                  "corrected",
    "execute-api": "its requests are calls to an API: an @connections call is authorized as "
                   "execute-api:ManageConnections on the call's own ARN, which iam-authorized-actions.json gives "
                   "(executeApiInvocation), and the Service Reference gives its three operations no action",
    "servicecatalog": "not read yet: CreatePortfolioShare, UpdatePortfolioShare and DeletePortfolioShare give in "
                      "AccountId the account a portfolio is shared with, which the rule reads as the portfolio's; a "
                      "portfolio or product imported from another account keeps its owner's account in its ARN while "
                      "requests name it by its id alone",
    "ssmmessages": "channel routes authorise agent and client resources directly rather than through generated request mappings",
    "swf": "not read yet: the Service Reference gives a domain's ARN no Region, `swf::<account>:/domain/<name>`, "
           "while the SWF Developer Guide gives it as arn:aws:swf:Region:AccountID:/domain/DomainName, as Floci mints "
           "it; reading it needs that format corrected",
}

# The namespaces read: every one the Service Reference has (`reference_namespaces`), served by Floci or not, so what a
# service's requests name is there when Floci adds the service, but those `NOT_COVERED` names, each with why.
NAMESPACES = tuple(namespace for namespace in reference_namespaces() if namespace not in NOT_COVERED)


# The variables of an ARN format the account, partition and Region fill.
KNOWN_VARIABLES = {"Partition", "Region", "Account"}

# An ARN format's account given as `${AccountId}`, the account `${Account}` gives in every other format.
ACCOUNT_ID_SLOT_RE = re.compile(r"^(arn:[^:]*:[^:]*:[^:]*:)\$\{AccountId}:")
VARIABLE_RE = re.compile(r"\$\{(\w+)}")
# A field of each of a list's structures, `List[].Field`.
ENTRY_FIELD_PATH_RE = re.compile(r"\w+\[]\.\w+")
# A literal prefix an id shape's pattern begins one of its alternatives with: `i-` in `(^i-(\w{8}|\w{17})$)`.
ID_PREFIX_RE = re.compile(r"\^([a-z][a-z0-9]*-)")
# An API a request reaching an operation is one of: a protocol botocore gives a client's model and its API version.
API_RE = re.compile(r"[a-z0-9-]+/\d{4}-\d{2}-\d{2}")
# A resource-tag condition key the reference gives a type, named after the tag key it compares, which it writes as the
# variable `${TagKey}` or as `tag-key`, as the IAM User Guide writes `aws:ResourceTag/tag-key` ("There is one context
# key for each tag key-value pair"): Secrets Manager's `secretsmanager:ResourceTag/tag-key`. SSM spells the word
# `resourceTag`; condition key names are not case-sensitive.
RESOURCE_TAG_KEY_RE = re.compile(r"(?P<prefix>[a-z0-9-]+:(?i:ResourceTag)/)(?:\$\{TagKey}|tag-key)")
# A tag condition key, its placeholder for the tag's key written as the variable `${TagKey}` or as `tag-key`, by the
# start of its name.
TAG_KEY_PREFIX_RE = re.compile(r"(?P<prefix>.+/)(?:\$\{TagKey}|tag-key)")
# A placeholder in a condition key's name for a part the policy names, the reference writing it as a variable
# (`aws:ResourceTag/${TagKey}`) or in angle brackets (`s3:ExistingObjectTag/<key>`).
POLICY_KEY_PLACEHOLDER_RE = re.compile(r"\$\{[A-Za-z]+}|<[A-Za-z-]+>")
# A type's id with the example botocore documents it by: "the instance ID (for example, i-0123456789abcdef0)".
ID_EXAMPLE_RE = re.compile(r"\b([a-z][a-z ]*?) ID \(for example, ([a-z0-9]+-)[0-9a-f]{8,}\)")
# An id one of botocore's request or response examples gives a member: "GroupId": "sg-903004f8".
EXAMPLE_ID_RE = re.compile(r"^([a-z0-9]+-)[0-9a-f]{8,17}$")
# A sentence of botocore's documentation stating the members that key a type: "<things> are uniquely identified by the
# combination of <parts>".
UNIQUE_KEY_RE = re.compile(r"(?P<things>[A-Za-z][A-Za-z ]*?) (?:are|is) uniquely identified by (?:the )?combination of "
                           r"(?P<parts>[A-Za-z ,]+?)(?:,? which\b|\.|$)")
# One more `:${...}` past a format: what a type of the reference qualifies another's ARN by.
QUALIFIER_RE = re.compile(r":\$\{\w+}")
# A member documented as naming a version or an alias, the words a type's qualified types add to its name, and what
# follows: Lambda's `Qualifier`, "Specify a version or alias to invoke a published version of the function", "The
# version number or alias name", "The alias name", "The function version to filter executions by".
DOC_QUALIFIER = (r"^(?:specify )?(?:a |an |the )?(?:[a-z]+ )?(?P<first>{words})(?: number| name)?"
                 r"(?: or (?:a |an |the )?(?P<second>{words})(?: number| name)?)?(?P<rest>(?: .*)?)$")
# An operation documented as acting on a thing of its service's own inside a resource of a type: "Sends a successful
# completion response for a callback operation in a durable execution".
DOC_THING_IN_RE = re.compile(r"\bfor an? (?P<thing>[a-z][a-z -]*?) in an? (?P<phrase>[a-z][a-z -]*?)(?:[.,;]|$)")
# A string pattern that takes an alias, `alias/...`, as one of its alternatives.
ALIAS_PATTERN_RE = re.compile(r"(?:^|[|(])\^?alias/")
# A member documented as always carrying a prefix: Verified Permissions' `aliasName`, "The alias name must always be
# prefixed with <code>policy-store-alias/</code>."
DOC_PREFIXED_RE = re.compile(r"\bmust always be prefixed with <code>(?P<prefix>[^<]+)</code>")
# The namespaces whose botocore documentation of a member always carrying a prefix (DOC_PREFIXED_RE) is read as that
# member giving its type's resource part, the prefix being what the type's ARN gives ahead of its one variable
# (`prefixed_members`), which the reader completes to the ARN as it does a partial ARN.
PREFIXED_NAME_NAMESPACES = ("verifiedpermissions",)
# A format's resource that is a word and one variable (`connection/${ConnectionName}`), and the two path segments of
# its own an ARN pattern takes past that word when its service mints an id after the name (`\\/[...]+\\/[...]+$`).
MINTED_WORD_RE = re.compile(r"^([A-Za-z][A-Za-z0-9-]*)/\$\{\w+}$")
MINTED_TAIL = r"\\/(?:\[[^\]]*\][+*]|\([^()]*\)[+*]?)\\/(?:\[[^\]]*\][+*]|\([^()]*\)[+*]?)\$?$"
# A create's member documented as the name its service follows with characters it mints: "Secrets Manager automatically
# adds a hyphen and six random characters after the secret name at the end of the ARN".
DOC_MINTED_SUFFIX_RE = re.compile(r"\badds an? (?P<separator>hyphen|dash|underscore|period) and (?P<count>\w+) random "
                                  r"characters after the (?P<word>[a-z][a-z -]*?) name at the end of the arn\b")
SEPARATORS = {"hyphen": "-", "dash": "-", "underscore": "_", "period": "."}
COUNTS = {"one": 1, "two": 2, "three": 3, "four": 4, "five": 5, "six": 6, "seven": 7, "eight": 8, "nine": 9, "ten": 10}
STEM_SUFFIX_RE = re.compile(r"(arns|arn|names|name|identifiers|identifier|ids|id|config|input|list|s)$")
# A bare member that names the resource of the type its operation acts on.
BARE = {"name", "names", "id", "ids", "identifier", "identifiers"}
# The patterns botocore gives a string shape that holds an account id.
ACCOUNT_ID_PATTERNS = {"[0-9]{12}", "^[0-9]{12}$", r"\d{12}", r"^\d{12}$"}
# The verbs an operation that creates the resource it is named after starts with.
CREATING_RE = re.compile(r"^(Create|Run|Allocate|Register|Put|Import|Copy|Request|Start|Add|Enable)")
# An operation's verb: what follows is what it acts on.
SUBJECT_RE = re.compile(r"^[A-Z][a-z]+")
# The protocols whose requests RequestResources reads: form parameters or a JSON or CBOR body.
READ_PROTOCOLS = {"json", "query", "ec2", "smithy-rpc-v2-cbor", "rest-json"}
# Protocols whose requests are read for the members a request carries in its path, query and headers alone:
# RequestResources reads those the same way whatever the protocol, while a REST-XML body is not one it reads.
LOCATED_ONLY_PROTOCOLS = {"rest-xml"}
BODY_LOCATIONS = (None, "")
# Where a REST request carries a member outside its body, as the file writes it: a label of its path, `{Name}`, a
# parameter of its query, `?name`, or a header, `^Name` (SageMaker Runtime's InvokeEndpoint names the inference
# component it invokes in `X-Amzn-SageMaker-Inference-Component`). A label may hold a hyphen, as API Gateway v2's
# `/v2/tags/{resource-arn}` does.
LOCATED_RE = re.compile(r"^(\{[A-Za-z0-9_-]+\}|\?[A-Za-z0-9_.-]+|\^[A-Za-z0-9-]+)$")


@functools.lru_cache(maxsize=1 << 18)
def stem(name: str) -> str:
    """The name lowercased, without what is not a letter or digit, and without a trailing `Arn`,
    `Name`, `Id`, `Identifier`, `Config`, `Input`, `List` or plural, twice over (`TargetGroupArns` is `targetgroup`,
    `DistributionConfig` is `distribution`, Glue's `DatabaseInput` is `database` and `ConnectionNameList`
    `connection`)."""
    value = re.sub(r"[^a-z0-9]", "", name.lower())
    for _ in range(2):
        value = STEM_SUFFIX_RE.sub("", value)
    return value


def without_named_by_own_arn(resources: list[dict]) -> list[dict]:
    """`resources` without a type filled from the ARN of a resource of another type where a member named as the type
    gives its own ARN: Cloud Directory's UpgradePublishedSchema names the published schema by its `PublishedSchemaArn`,
    not by the name of the schema its `DevelopmentSchemaArn` gives. A member that takes a name as well as an ARN (ECS's
    StopTask, its `task`) is not named as one, so the type is still filled from it."""
    own = {(stem(resource["arn"]), kind) for resource in resources if resource.get("arn", "").endswith(("Arn", "ARN"))
           for kind in resource["types"] if stem(resource["arn"]) == stem(kind)}
    return [resource for resource in resources
            if not (resource.get("arnOf") and not resource.get("made")
                    and resource["type"] not in resource["arnOf"].values()
                    and (stem(resource["type"]), resource["type"]) in own)]


def related(a: str, b: str) -> bool:
    """Whether two stems name the same thing: equal, or one ends with the other, four letters at least."""
    return a == b or (min(len(a), len(b)) >= 4 and (a.endswith(b) or b.endswith(a)))


# --------------------------------------------------------------------------- #
# The Service Reference
# --------------------------------------------------------------------------- #
def action_mapping(documents: list[dict]) -> dict[str, dict[str, str]]:
    """The action each operation is checked as where it is not its own name, as the authorized-actions file gives it
    (`regen_iam_authorized_actions.authorized_actions`), an operation the S3 user guide gives a version choice taking
    its action without a version, whose types are the same, and one several clients share its namesake client's
    (`namesake_by_model`, and the S3 user guide's for S3's requests)."""
    page = load_s3_required()
    models = json.loads(ROUTES_FILE.read_text(encoding="utf-8"))["models"] if ROUTES_FILE.exists() else {}
    query = s3_query_parameters() if any(document.get("Name") == "s3" for document in documents) else None
    mapped = authorized_actions(documents, page, models, query)
    sections = vendored_sections(documents, page, models, query, mapped)
    for namespace, operations in sections["versioned"].items():
        for operation, choice in operations.items():
            mapped.setdefault(namespace, {}).setdefault(operation, choice["without"])
    # One whose request names the version in its body takes the same types (DeleteObjects, s3:DeleteObject's), though
    # no query tells which action a request needs.
    if query is not None:
        types = {action["Name"]: sorted(resource["Name"] for resource in action.get("Resources") or [])
                 for document in documents if document.get("Name") == "s3" for action in document.get("Actions", [])}
        for operation, choice in s3_version_choices(page).items():
            without, with_ = (choice[side].split(":", 1)[1] for side in ("without", "with"))
            if types.get(without) != types.get(with_):
                raise ValueError(f"s3:{operation}: the S3 user guide's {choice['without']} and {choice['with']} act on "
                                 f"different types, so neither's stand for the other's")
            mapped.setdefault("s3", {}).setdefault(operation, choice["without"])
    for namespace, clients in sections["authorizedByModel"].items():
        for operation, action in clients.get(namespace, {}).items():
            mapped.setdefault(namespace, {}).setdefault(operation, action)
    return mapped


def checked_actions(documents: list[dict]) -> dict[str, dict]:
    """Each operation of each namespace, as `<namespace>:<Operation>`, with the action Floci checks it
    as, that action's resource types (null when the namespace has no action of that name) and the
    operation's SDK clients. An operation the reference authorizes as its own name under another namespace is that
    namespace's (`authorized_actions`): the Jobs data plane's StartCommandExecution, listed under `iotjobsdata`, is
    `iot:StartCommandExecution`, read from the `iot-jobs-data` client's requests. Listed under both, as OpenSearch
    Service's `opensearch` operations are under `es`, it is one operation of both namespaces' clients."""
    mapped = action_mapping(documents)
    actions = {document["Name"]: {action["Name"].lower(): action for action in document.get("Actions", [])}
               for document in documents}
    found = {}
    for document in documents:
        listed_under = document["Name"]
        for operation in document.get("Operations", []):
            name = operation["Name"]
            namespace, action_name = mapped.get(listed_under, {}).get(name, f"{listed_under}:{name}").split(":", 1)
            if namespace != listed_under and action_name != name:
                raise ValueError(f"{listed_under}:{name} is authorized as {namespace}:{action_name}, another name in "
                                 f"another namespace")
            action = actions.get(namespace, {}).get(action_name.lower())
            clients = sorted({sdk["Name"] for sdk in operation.get("SDK", []) if sdk.get("Package") == "Boto3"})
            entry = found.get(f"{namespace}:{name}")
            if entry is not None:
                found[f"{namespace}:{name}"] = {**entry, "clients": sorted(set(entry["clients"]) | set(clients))}
                continue
            found[f"{namespace}:{name}"] = {
                "action": f"{namespace}:{action['Name']}" if action else f"{namespace}:{action_name}",
                "types": None if action is None else [resource["Name"] for resource in action.get("Resources") or []],
                "clients": clients,
            }
    return found


@functools.cache
def typed_tag_prefixes() -> dict[str, tuple[str, ...]]:
    """The start of the name of each key the vendored pages on tagging give (`TYPED_TAG_KEY_SOURCES`), by namespace."""
    found: dict[str, list[str]] = {}
    for path in TYPED_TAG_KEY_SOURCES.values():
        for entry in json.loads(path.read_text(encoding="utf-8"))["keys"]:
            found.setdefault(entry["prefix"].split(":", 1)[0], []).append(entry["prefix"])
    return {namespace: tuple(prefixes) for namespace, prefixes in sorted(found.items())}


def _tag_key_prefix(key: str) -> str | None:
    """The start of a tag condition key's name, before its placeholder (`TAG_KEY_PREFIX_RE`); None for a key of no
    tag."""
    found = TAG_KEY_PREFIX_RE.fullmatch(key)
    return found.group("prefix") if found else None


def held_tag_keys(document: dict) -> dict[str, str]:
    """Each key of the document's namespace a vendored page on tagging says grants permissions to the data in, or via, a
    resource by its tags (`typed_tag_prefixes`), by the start of its name in lower case, condition key names not being
    case-sensitive, with the type whose tags it holds: of the types the Service Reference lists it on, the one another's
    resource path continues (`parent_format`), the data in it, or the one type it is listed on. S3 Tables'
    `s3tables:TableBucketTag/`, listed on `TableBucket` and `Table`, holds the table bucket's, the page saying it "acts
    on the tags applied to the table bucket that contains that table". A key listed on types of which none, or several,
    another lies in is refused."""
    resources = document.get("Resources", [])
    formats = {resource["Name"]: (resource.get("ARNFormats") or [None])[0] for resource in resources}
    held = {}
    for prefix in typed_tag_prefixes().get(document["Name"], ()):
        listed = [resource["Name"] for resource in resources if prefix.lower()
                  in {(_tag_key_prefix(key) or "").lower() for key in resource.get("ConditionKeys", [])}]
        holding = [kind for kind in listed if formats[kind] is not None and any(
            other != kind and formats[other] is not None and parent_format(formats[kind], formats[other]) is not None
            for other in listed)]
        if len(holding) == 1 or not holding and len(listed) == 1:
            held[prefix.lower()] = (holding or listed)[0]
        elif listed:
            raise ValueError(f"the Service Reference lists {prefix} on {listed}, of which {holding or 'none'} other "
                             f"types lie in, not one whose tags it holds")
    return held


def typed_tag_keys(held: dict[str, str], keys: list[str]) -> dict[str, str]:
    """The keys among `keys` whose tags `held` (`held_tag_keys`) gives, each by the start of its name as `keys` spell
    it, with the type whose tags it holds."""
    prefixes = (_tag_key_prefix(key) for key in keys)
    return {prefix: held[prefix.lower()] for prefix in prefixes if prefix is not None and prefix.lower() in held}


def tag_key_format(namespace: str) -> dict[str, str] | None:
    """The format the namespace's vendored source (`TAG_KEY_FORMAT_SOURCES`) gives a key for a resource's own tag: the
    part before the resource type (`prefix`), the part after it (`suffix`), and the word the source names in that place
    in a key limiting the tags of a request (`request`); None for a namespace it is not granted. A source giving another
    namespace's format is refused."""
    path = TAG_KEY_FORMAT_SOURCES.get(namespace)
    if path is None:
        return None
    source = json.loads(path.read_text(encoding="utf-8"))
    if source.get("namespace") != namespace or source.get("prefix") != f"{namespace}:":
        raise ValueError(f"{path.name} gives the key format of {source.get('namespace')}, not of {namespace}: run "
                         f"{source['_source']['fetcher']}")
    return {"prefix": source["prefix"], "suffix": source["suffix"], "request": source["request"]["type"]}


def tag_key_formats(formats: dict[str, dict[str, str]]) -> dict[str, dict[str, str]]:
    """The format of a key for a resource's own tag (`tag_key_format`) of each namespace read that has a vendored
    source of it, which the reader checks such a key in `resourceTagKeys` against."""
    return {namespace: tag_key_format(namespace) for namespace in sorted(TAG_KEY_FORMAT_SOURCES) if namespace in formats}


def in_tag_key_format(prefix: str, written: dict[str, str] | None) -> bool:
    """Whether the prefix of a key is in the format `written` (`tag_key_format`), a resource type between its two
    parts, other than the word naming the tags of a request: `dms:rep-tag/`, and not `dms:req-tag/`."""
    if written is None:
        return False
    match = re.fullmatch(rf"{re.escape(written['prefix'])}(?P<type>[a-z][a-z0-9-]*){re.escape(written['suffix'])}",
                         prefix)
    return match is not None and match.group("type") != written["request"]


def formatted_tag_keys(namespace: str, keys: list[str]) -> set[str]:
    """The prefixes of the keys among `keys` in the format the namespace's vendored source gives a key for a resource's
    own tag (`in_tag_key_format`), each named after the tag key it compares: `dms:rep-tag/` of
    `dms:rep-tag/${TagKey}`, which the DMS User Guide says "matches a resource with the given tag"."""
    written = tag_key_format(namespace)
    if written is None:
        return set()
    tails = (re.fullmatch(r"(?P<prefix>.+/)(?:\$\{TagKey}|tag-key)", key) for key in keys)
    return {tail.group("prefix") for tail in tails
            if tail is not None and in_tag_key_format(tail.group("prefix"), written)}


def attached_tag_prefixes(namespace: str) -> frozenset[str]:
    """The start of the name of each key the namespace's vendored rows (`ATTACHED_TAG_KEY_SOURCES`) say holds the tags
    attached to a kind of resource; none for a namespace not granted."""
    path = ATTACHED_TAG_KEY_SOURCES.get(namespace)
    return frozenset() if path is None else frozenset(
        entry["prefix"] for entry in json.loads(path.read_text(encoding="utf-8"))["tagKeys"])


def attached_tag_keys(namespace: str, keys: list[str]) -> set[str]:
    """The prefixes of the keys among `keys` the namespace's vendored rows give the tags attached to a kind of resource
    (`attached_tag_prefixes`), each named after the tag key it compares: `rds:pg-tag/` of `rds:pg-tag/${TagKey}`."""
    tails = (re.fullmatch(r"(?P<prefix>.+/)(?:\$\{TagKey}|tag-key)", key) for key in keys)
    return {tail.group("prefix") for tail in tails if tail is not None} & attached_tag_prefixes(namespace)


def supplied_tag_keys(namespace: str, keys: list[str]) -> set[str]:
    """The prefix of each key among `keys` on a tag the namespace's `SUPPLIED_TAG_SOURCES` says its service applies
    itself: `ssm:resourceTag/` of `ssm:resourceTag/aws:ssmmessages:session-id`."""
    if namespace not in SUPPLIED_TAG_SOURCES:
        return set()
    path, places = SUPPLIED_TAG_SOURCES[namespace]
    tags = json.loads(path.read_text(encoding="utf-8"))
    for place in places:
        tags = tags[place]
    return {tag["key"].removesuffix(tag["tag"]) for tag in tags if tag["key"] in keys}


def resource_tag_keys(documents: list[dict], formats: dict[str, dict[str, str]]) -> dict[str, dict[str, list[str]]]:
    """Stored-tag key prefixes for every resource type of the namespaces read that has an ARN format (`formats`), as
    the Service Reference gives each type's resource-tag condition keys: one key per tag the resource holds, named
    after its tag key (`RESOURCE_TAG_KEY_RE`), one a vendored page on tagging gives its own tags (`typed_tag_keys`),
    one a vendored row gives the tags attached to it (`attached_tag_keys`), or in the format a vendored page
    gives (`formatted_tag_keys`), each of those for the one type the reference lists it on: a key of the format listed
    on two types is refused, the format naming one resource type. A key naming one tag key of its own is not a prefix,
    unless a vendored page says the service supplies that tag (`supplied_tag_keys`), nor one naming another type, whose
    tags `container_tag_keys` reads."""
    result = {}
    for document in documents:
        namespace = document["Name"]
        if namespace not in formats:
            continue
        types = {}
        listed: dict[str, list[str]] = {}
        attached: dict[str, list[str]] = {}
        held = held_tag_keys(document)
        for resource in document.get("Resources", []):
            kind = resource["Name"]
            if kind not in formats[namespace]:
                continue
            keys = resource.get("ConditionKeys", [])
            prefixes = {match.group("prefix") for match in map(RESOURCE_TAG_KEY_RE.fullmatch, keys) if match}
            prefixes |= supplied_tag_keys(namespace, keys)
            # A key whose row says it holds the tags attached to a kind of resource: a parameter group's `rds:pg-tag/`.
            for prefix in attached_tag_keys(namespace, keys):
                attached.setdefault(prefix, []).append(kind)
                prefixes.add(prefix)
            # A key a vendored page on tagging gives the tags of this type: the bucket's own `s3:BucketTag/${TagKey}`.
            prefixes |= {prefix for prefix, named in typed_tag_keys(held, keys).items() if named == kind}
            # DMS names the type in a format its User Guide gives: a replication instance's `dms:rep-tag/${TagKey}`.
            for prefix in formatted_tag_keys(namespace, keys):
                listed.setdefault(prefix, []).append(kind)
                prefixes.add(prefix)
            types[kind] = sorted(prefixes)
        shared = {prefix: kinds for prefix, kinds in sorted(listed.items()) if len(kinds) > 1}
        if shared:
            raise ValueError(f"the Service Reference lists {namespace}'s keys {shared} on several types, where "
                             f"{TAG_KEY_FORMAT_SOURCES[namespace].name}'s format names one resource type in a key")
        shared = {prefix: kinds for prefix, kinds in sorted(attached.items()) if len(kinds) > 1}
        if shared:
            raise ValueError(f"the Service Reference lists {namespace}'s keys {shared} on several types, where "
                             f"{ATTACHED_TAG_KEY_SOURCES[namespace].name} gives each the tags of one kind of resource")
        types = {kind: keys for kind, keys in types.items() if keys}
        if types:
            result[namespace] = dict(sorted(types.items()))
    return dict(sorted(result.items()))


def container_tag_keys(documents: list[dict],
                       formats: dict[str, dict[str, str]]) -> dict[str, dict[str, dict[str, dict[str, str]]]]:
    """Each type the Service Reference gives a key a vendored page on tagging gives the tags of another type of its
    namespace (`typed_tag_keys`) whose resource path its own continues, the key's prefix with that type and the type's
    format in the variables of its own (`parent_format`), which an ARN of the type fills: the tags of the resource it
    lies in. An S3 Tables table's `s3tables:TableBucketTag/` is its table bucket's, as the User Guide says the key "acts
    on the tags applied to the table bucket that contains that table", while `aws:ResourceTag` is the table's own; an S3
    object's `s3:BucketTag/` is its bucket's. A key naming a type the type's resource does not lie in, as an S3 access
    point's object does not lie in a bucket's path, is not read."""
    def keyed(document: dict, kinds: dict[str, str]):
        held = held_tag_keys(document)

        def keys(kind: str, listed: list[str]) -> dict[str, dict[str, str]]:
            found = {}
            for prefix, named in typed_tag_keys(held, listed).items():
                arn = None if named == kind or named not in kinds else parent_format(kinds[named], kinds[kind])
                if arn is not None:
                    found[prefix] = {"type": named, "arn": arn}
            return found
        return keys
    return keyed_types(documents, formats, keyed)


def keyed_types(documents: list[dict], formats: dict[str, dict[str, str]], keyed) -> dict[str, dict[str, dict]]:
    """Each type of each namespace with an ARN format, with what `keyed(document, kinds)`, given the namespace's
    document and its formats, reads from the condition keys the Service Reference lists for it, by key: the loop
    `container_tag_keys` and `container_keys` share. A type or namespace given none is left out."""
    result: dict[str, dict[str, dict]] = {}
    for document in documents:
        kinds = formats.get(document["Name"], {})
        keys_of = keyed(document, kinds) if kinds else None
        types: dict[str, dict] = {}
        for resource in document.get("Resources", []) if keys_of else []:
            if resource["Name"] in kinds:
                found = keys_of(resource["Name"], resource.get("ConditionKeys", []))
                if found:
                    types.setdefault(resource["Name"], {}).update(found)
        if types:
            result[document["Name"]] = {kind: dict(sorted(keys.items())) for kind, keys in sorted(types.items())}
    return dict(sorted(result.items()))


# ---------------------------------------------------------------------------------------------------------------------
# CONTAINER_KEY_SOURCES: namespaces whose vendored source gives a condition key holding the resource that contains the
# one an action operates on, with the kind of that resource in words (`container_keys`). Granted for Elastic Beanstalk,
# whose developer guide says `InApplication` "Specifies the application that contains the resource that the action
# operates on" (tools/aws/fetch_elasticbeanstalk_conditions.py). Its file is written by its own script from that page,
# unchanged, and the generator only reads it.
# ---------------------------------------------------------------------------------------------------------------------
CONTAINER_KEY_SOURCES = {"elasticbeanstalk": fetch_elasticbeanstalk_conditions.OUTPUT}
CONTAINER_KEY_FETCHERS = {"elasticbeanstalk": fetch_elasticbeanstalk_conditions}


def held_container_keys(namespace: str) -> dict[str, dict]:
    """The keys the namespace's `CONTAINER_KEY_SOURCES` source gives, by name, each with the kind of resource it holds;
    none for a namespace with no such source. A description its fetcher no longer reads as such is refused."""
    source = CONTAINER_KEY_SOURCES.get(namespace)
    if source is None:
        return {}
    held = {entry["key"]: entry for entry in json.loads(source.read_text(encoding="utf-8"))["containers"]}
    for key, entry in held.items():
        if not CONTAINER_KEY_FETCHERS[namespace].CONTAINER_RE.match(entry["description"]):
            raise ValueError(f"{source.name} describes {key} as {entry['description']!r}, which names no resource "
                             f"containing another")
    return held


def container_key(namespace: str, kind: str, key: str, formats: dict[str, str]) -> dict[str, str] | None:
    """What a key `held_container_keys` gives holds for a resource of the type: the type of the namespace the kind's
    words name (`named_by_word`), other than its own, and that type's format, every variable of which the type's own
    format has; None where no one type is named or the type's format lacks a variable of its."""
    entry = held_container_keys(namespace).get(key)
    container = named_by_word(entry["kind"], formats) if entry and kind in formats else None
    if container is None or container == kind \
            or not set(VARIABLE_RE.findall(formats[container])) <= set(VARIABLE_RE.findall(formats[kind])):
        return None
    return {"type": container, "arn": formats[container]}


def container_keys(documents: list[dict], formats: dict[str, dict[str, str]]) -> dict[str, dict[str, dict[str, dict]]]:
    """Each type the Service Reference gives a key a `CONTAINER_KEY_SOURCES` source says holds the resource of a kind
    containing the one the action operates on, the key with the type of that kind and its format (`container_key`):
    the key's value is the ARN of the resource the type's lies in, that format filled with the values the resource's
    ARN gives its variables. Elastic Beanstalk's environment, `environment/${ApplicationName}/${EnvironmentName}`, has
    `elasticbeanstalk:InApplication`, its application's `application/${ApplicationName}`. A type listing such a key that
    no type contains so is refused."""
    def keyed(document: dict, kinds: dict[str, str]):
        namespace = document["Name"]
        held = held_container_keys(namespace)

        def keys(kind: str, listed: list[str]) -> dict[str, dict]:
            found = {}
            for key in [key for key in listed if key in held]:
                found[key] = container_key(namespace, kind, key, kinds)
                if found[key] is None:
                    raise ValueError(f"the Service Reference gives {namespace}'s {kind} {key}, the "
                                     f"{held[key]['kind']} containing it, which no other type whose variables its "
                                     f"format has is")
            return found
        return keys
    return keyed_types(documents, formats, keyed)


SCALAR_SHAPES = ("string", "boolean", "integer", "long")


def resource_keys(documents: list[dict], data: Path, namespaces: dict[str, list[str]]) -> dict[str, dict[str, dict]]:
    """The condition keys the Service Reference gives each resource type of the namespaces read that name a member of
    the type's botocore shape (`network-interface` is `NetworkInterface`): a key named as a member
    (`ec2:NetworkInterfaceID` its `NetworkInterfaceId`), either after the shape's own name (`ec2:VolumeSize` a
    `Volume`'s `Size`), holding a scalar. Each is `{"member": <member>}`, with `"arn": <type>` where the reference types
    the key as an ARN and the namespace has a type named as the key; an ARN key with no such type is left out, as are
    keys with a variable and keys no member names, but an ARN key naming a type of the namespace, where one scalar
    member is documented as the ARN of that type, which is that member, the ARN it holds being the key's
    (`_documented_member`: `ecs:cluster` a service deployment's `clusterArn`, "The ARN of the cluster that hosts the
    service"), or else as its ID, which is that member with the type's ARN (`ec2:Vpc` a subnet's `VpcId`, "The ID of
    the VPC the subnet is in", taking a `vpc` ARN); a key the namespace's `ALIAS_KEY_SOURCES` row gives an AWS account's
    ID as the owner of the resource, the one member documented as the ID of an account (`_account_member`: `ec2:Owner`
    an image's `OwnerId`, "The ID of the Amazon Web Services account that owns the image"); and (`structure_key`) an
    ARN key named as another type with a word before it is the structure member that fills that type's ARN, with
    `"fill"` its members by the variable each fills, or, where the shape has no such structure, the member holding that
    type's id (`ec2:ParentSnapshot` a volume's `SnapshotId`). A key the namespace's `ALIAS_KEY_SOURCES` gives as one of
    a few aliases or an account's ID also has `"alias"`, the member documented as holding one of those aliases
    (`_alias_member`), read first. A key no member names may name a field of a structure the shape holds
    (`_member_held`), its `"member"` then `Structure.Field` (`ec2:Tenancy`, an instance's `Placement.Tenancy`). The
    type's service holds the member's value for the resource a request names, which is the key's value."""
    result = {}
    for document in documents:
        namespace = document["Name"]
        if namespace not in namespaces:
            continue
        key_types = {key["Name"]: key.get("Types", []) for key in document.get("ConditionKeys", [])}
        shapes = {}
        outputs: set[str] = set()
        operations = {}
        for key, model in load_models(data, set(namespaces[namespace])).items():
            # A resource's keys are what its service holds for it now, which its client's latest API version gives.
            if key == client_of(key):
                shapes.update(model["shapes"])
                outputs |= output_structures(model)
                operations.update(model.get("operations", {}))
        formats = {resource["Name"]: resource["ARNFormats"][0] for resource in document.get("Resources", [])
                   if resource.get("ARNFormats")}
        by_shape_name = {_shape_name(kind).lower(): kind for kind in formats}
        aliased = alias_keys(namespace)
        accounts = account_keys(namespace)
        rows = {"described": described_keys(namespace), "valued": valued_keys(namespace)}
        found = {}
        for resource in document.get("Resources", []):
            # A namespace whose record source gives its keys reads those alone; any other reads what botocore names.
            keys = recorded_keys(namespace, resource["Name"], resource.get("ConditionKeys", []), shapes, outputs,
                                 formats) \
                if namespace in RECORD_KEY_SOURCES \
                else inferred_keys(namespace, resource, shapes, key_types, by_shape_name, formats, aliased, accounts,
                                   rows)
            if namespace in ASSOCIATION_KEY_SOURCES:
                associated = associated_keys(namespace, resource["Name"], resource.get("ConditionKeys", []), shapes,
                                             operations)
                for key, spec in associated.items():
                    if keys.setdefault(key, spec) != spec:
                        raise ValueError(f"{key} on {namespace}'s {resource['Name']} is read as {keys[key]} and as "
                                         f"{spec}, not one way")
            if keys:
                found[resource["Name"]] = dict(sorted(keys.items()))
        if unheld := unheld_associations(namespace, document, found):
            path = ASSOCIATION_KEY_SOURCES[namespace][0]
            raise ValueError(f"botocore answers no list for a request of only what is associated with the specified "
                             f"resource of a type {namespace} lists {', '.join(unheld)} on, which {path.name} names")
        if found:
            result[namespace] = dict(sorted(found.items()))
    return dict(sorted(result.items()))


def record_shapes(formats: dict[str, dict[str, str]], data: Path, namespaces: dict[str, list[str]],
                  keys: dict[str, dict[str, dict]]) -> dict[str, dict[str, dict]]:
    """For each resource type whose record the table reads keys from (`keys`, `resource_keys`), what a service's record
    of it is: `{"shape", "id"}`, the botocore shape the type names (`_shape_name`: `network-interface` is
    `NetworkInterface`), a structure of its client's latest API version, and its scalar member holding the resource's
    id, which its key named as the one variable of its ARN format past the partition, Region and account reads
    (`ec2:SecurityGroupID`, a security group's `GroupId`, for the format's `${SecurityGroupId}`). What a handler makes
    or uses is of the type whose shape its record is, and named by that member. A type of no such shape, or whose
    format has no single own variable, or no key named as it reading a member of the shape, has none."""
    result: dict[str, dict[str, dict]] = {}
    for namespace in sorted(keys):
        if namespace not in namespaces:
            continue
        shapes: dict = {}
        for key, model in load_models(data, set(namespaces[namespace])).items():
            if key == client_of(key):
                shapes.update(model["shapes"])
        found = {}
        for kind, kind_keys in keys[namespace].items():
            shape = shapes.get(_shape_name(kind), {})
            own = [variable for variable in VARIABLE_RE.findall(formats.get(namespace, {}).get(kind, ""))
                   if variable not in ("Partition", "Region", "Account")]
            if shape.get("type") != "structure" or len(own) != 1:
                continue
            named = [spec["member"] for key, spec in kind_keys.items()
                     if key.split(":", 1)[1].lower() == own[0].lower() and set(spec) == {"member"}]
            member = shape.get("members", {}).get(named[0]) if len(named) == 1 else None
            if member is None or shapes.get(member["shape"], {}).get("type") not in SCALAR_SHAPES:
                continue
            found[kind] = {"shape": _shape_name(kind), "id": named[0]}
        if found:
            result[namespace] = dict(sorted(found.items()))
    return dict(sorted(result.items()))


def dry_runs(operations: dict[str, dict], namespaces: dict[str, list[str]], data: Path) -> list[str]:
    """The operations that make or use a type (`made`, `used`) whose request botocore gives a top-level `DryRun`
    boolean: those a handler can serve as a dry run, which checks everything the request is refused for and stores
    nothing, so it can tell what the request would make and use. A request of any other operation is never served so
    for its authorization: it would make what it makes (EC2's `AllocateHosts`)."""
    found = []
    by_namespace: dict[str, list[str]] = {}
    for operation, entry in operations.items():
        if any(resource.get("made") or resource.get("used") for resource in entry.get("resources", [])):
            by_namespace.setdefault(operation.split(":", 1)[0], []).append(operation)
    for namespace, candidates in sorted(by_namespace.items()):
        if namespace not in namespaces:
            continue
        models = load_models(data, set(namespaces[namespace]))
        for operation in candidates:
            name = operation.split(":", 1)[1]
            for model in models.values():
                spec = model["operations"].get(name)
                if spec is None or "input" not in spec:
                    continue
                member = model["shapes"][spec["input"]["shape"]].get("members", {}).get("DryRun")
                if member is not None and model["shapes"].get(member["shape"], {}).get("type") == "boolean":
                    found.append(operation)
                    break
    return sorted(found)


def _valid_dry_runs(listed: object, operations: dict) -> bool:
    """Whether `dryRuns` is a sorted list of operations that make or use a type."""
    return isinstance(listed, list) and listed == sorted(set(listed)) and all(
        isinstance(operation, str) and any(resource.get("made") or resource.get("used")
                                           for resource in operations.get(operation, {}).get("resources", []))
        for operation in listed)


def _valid_record_shapes(shapes: object, resource_keys_document: dict) -> bool:
    """Whether `recordShapes` gives, for types the table reads keys of, sorted, the shape each type names and the member
    one of its keys reads as its id."""
    if not isinstance(shapes, dict) or list(shapes) != sorted(shapes):
        return False
    for namespace, kinds in shapes.items():
        if not isinstance(kinds, dict) or not kinds or list(kinds) != sorted(kinds):
            return False
        for kind, spec in kinds.items():
            held = resource_keys_document.get(namespace, {}).get(kind, {})
            if not isinstance(spec, dict) or set(spec) != {"shape", "id"} or spec["shape"] != _shape_name(kind) \
                    or not any(key_spec == {"member": spec["id"]} for key_spec in held.values()):
                return False
    return True


def inferred_keys(namespace: str, resource: dict, shapes: dict, key_types: dict[str, list[str]],
                  by_shape_name: dict[str, str], formats: dict[str, str], aliased: dict[str, list[str]],
                  accounts: frozenset[str] = frozenset(), rows: dict[str, dict] | None = None) -> dict:
    """The keys of `resource`, a resource type of `namespace`'s Service Reference document, that botocore's shape of
    the type names a member of (`resource_keys`), by key; empty where botocore has no such structure. A key typed as
    an ARN that no member is named as is the member botocore documents as the ARN of the type the key names, or as its
    ID, from which the ARN is made (`_documented_member`); one of `accounts` is the member documented as the ID of an
    account (`_account_member`). Any other key no member or field is named as is, where its row says what it holds
    (`rows["described"]`), the member documented as that of the type (`_described_member`), and where its row gives a
    few values (`rows["valued"]`), the member, or field of a structure the shape holds, whose enum holds them all
    (`_valued_member`)."""
    rows = rows or {"described": {}, "valued": {}}
    shape_name = _shape_name(resource["Name"])
    shape = shapes.get(shape_name)
    if not shape or shape.get("type") != "structure":
        return {}
    members = {name.lower(): (name, spec["shape"]) for name, spec in shape.get("members", {}).items()}
    keys = {}
    for key in resource.get("ConditionKeys", []):
        if not key.startswith(namespace + ":") or "${" in key:
            continue
        named = key.split(":", 1)[1].lower()
        member = _member_named(named, members)
        held = _documented_member(named, shape, shapes, by_shape_name, ARN_HEAD_RE) \
            if member is None and "ARN" in key_types.get(key, []) else None
        if held is not None:
            keys[key] = {"member": held}
            continue
        if member is None and "ARN" in key_types.get(key, []):
            held = _documented_member(named, shape, shapes, by_shape_name, ID_HEAD_RE)
            member = (held, shape["members"][held]["shape"]) if held is not None else None
        if member is None and key in accounts:
            member = _account_member(shape, shapes)
        if member is None and "ARN" in key_types.get(key, []):
            structured = structure_key(named, shape, shapes, by_shape_name, formats, resource["Name"])
            if structured is not None:
                keys[key] = structured
            continue
        if member is None and "ARN" not in key_types.get(key, []):
            member = _member_held(named, shape, shapes)
        if member is None and "ARN" not in key_types.get(key, []) and key in rows["described"]:
            member = _described_member(rows["described"][key], resource["Name"], shape, shapes)
        if member is None and "ARN" not in key_types.get(key, []) and key in rows["valued"]:
            member = _valued_member(rows["valued"][key], shape, shapes)
        if member is None or shapes.get(member[1], {}).get("type") not in SCALAR_SHAPES:
            continue
        spec = {"member": member[0]}
        if "ARN" in key_types.get(key, []):
            if named not in by_shape_name:
                continue
            spec["arn"] = by_shape_name[named]
        alias = _alias_member(shape, shapes, aliased[key], member[0]) if key in aliased else None
        if alias is not None and "arn" not in spec:
            spec["alias"] = alias
        keys[key] = spec
    return keys


def account_keys(namespace: str) -> frozenset[str]:
    """The keys of `namespace` whose row, as its `ALIAS_KEY_SOURCES` file gives it, says the key is the owner of the
    resource and holds an AWS account's ID (`ec2:Owner`, "the owner of the resource (amazon, aws-marketplace, or an AWS
    account ID)"), and not the owner of another (`ec2:VpceServiceOwner`, "the service owner of the VPC endpoint service
    (...)", which a VPC endpoint's `OwnerId`, the endpoint's own, is not); empty for a namespace with no such file."""
    if namespace not in ALIAS_KEY_SOURCES:
        return frozenset()
    rows = json.loads(ALIAS_KEY_SOURCES[namespace].read_text(encoding="utf-8"))["keys"]
    return frozenset(row["key"] for row in rows if ACCOUNT_VALUE_RE.search(row.get("row", "")))


# A row giving its key as the owner of the resource, an AWS account's ID among its values.
ACCOUNT_VALUE_RE = re.compile(r"\bby the owner of the resource \([^)]*\ban AWS account ID\)")


def alias_keys(namespace: str) -> dict[str, list[str]]:
    """The aliases each key of `namespace` holds where the resource has one, by key, as its `ALIAS_KEY_SOURCES` file
    gives them (`ec2:Owner`: `amazon`, `aws-marketplace`); empty for a namespace with no such file."""
    if namespace not in ALIAS_KEY_SOURCES:
        return {}
    rows = json.loads(ALIAS_KEY_SOURCES[namespace].read_text(encoding="utf-8"))["keys"]
    return {row["key"]: row["aliases"] for row in rows if "aliases" in row}


def _alias_member(shape: dict, shapes: dict, aliases: list[str], member: str) -> str | None:
    """The one string member of `shape`, `member` aside, whose documentation gives one of `aliases` as a value
    (`<code>amazon</code>`: an image's `ImageOwnerAlias`, "The owner alias (amazon | aws-backup-vault |
    aws-marketplace)"); None for none, or for more than one."""
    found = [name for name, spec in shape.get("members", {}).items()
             if name != member and shapes.get(spec["shape"], {}).get("type") == "string"
             and any(f"<code>{alias}</code>" in spec.get("documentation", "") for alias in aliases)]
    return found[0] if len(found) == 1 else None


def _member_held(named: str, shape: dict, shapes: dict) -> tuple[str, str] | None:
    """The field of a structure the type's shape holds that a key's lowered name names where no member of the shape
    does (`ec2:Tenancy`, an `Instance`'s `Placement.Tenancy`), as `_member_named` reads it, as `Structure.Field` with
    the field's shape. None for no such field, for fields of more than one structure, or where a member of the shape
    ends as the key is named, which the key may name instead (a Capacity Reservation's `TotalInstanceCount`, not its
    `InterruptibleCapacityAllocation.InstanceCount`, for `ec2:InstanceCount`). A key named as a field after the name of
    the structure holding it or of the type's shape (`ec2:CpuOptionsAmdSevSnp`, `ec2:InstanceBandwidthWeighting`) is
    not read: no page says the name is made so."""
    own = shape.get("members", {})
    if any(name.lower().endswith(named) for name in own):
        return None
    found = []
    for name, spec in own.items():
        held = shapes.get(spec["shape"], {})
        if held.get("type") != "structure":
            continue
        fields = {field.lower(): (field, inner["shape"]) for field, inner in held.get("members", {}).items()}
        match = _member_named(named, fields)
        if match is not None:
            found.append((f"{name}.{match[0]}", match[1]))
    return found[0] if len(found) == 1 else None


def _member_named(named: str, members: dict[str, tuple[str, str]]) -> tuple[str, str] | None:
    """The member, of `members` by lowered name, that a lowered name names; None for none."""
    return members.get(named)


def _documented_member(named: str, shape: dict, shapes: dict, by_shape_name: dict[str, str],
                       head_re: re.Pattern) -> str | None:
    """The one scalar member of `shape` that botocore documents as what `head_re` names, the ARN or the ID, of the
    resource type a key typed as an ARN names by its name (`by_shape_name`), where no member is named as the key: one
    whose documentation's head is that and what it is of, past a "for" clause or a clause of its own, ends with the
    type's words (`ecs:cluster`, a service deployment's `clusterArn`, "The ARN of the cluster that hosts the service";
    `ec2:PlacementGroup`, a Capacity Reservation's `PlacementGroupArn`, "The Amazon Resource Name (ARN) of the cluster
    placement group in which the Capacity Reservation was created"; `ec2:Vpc`, a subnet's `VpcId`, "The ID of the VPC
    the subnet is in"); None for none, or for more than one."""
    kind = by_shape_name.get(named)
    if kind is None:
        return None
    words = kind.replace("-", " ")

    def reads(head: str, of: str) -> bool:
        of = OF_CLAUSE_RE.split(of, maxsplit=1)[0]
        return bool(head_re.search(head)) and (of == words or of.endswith(" " + words))

    found = _one_documented(shape, shapes, reads)
    return found[0] if found is not None else None


def _account_member(shape: dict, shapes: dict) -> tuple[str, str] | None:
    """The one scalar member of `shape` that botocore documents as the ID of an account, with its shape: an image's
    `OwnerId`, "The ID of the Amazon Web Services account that owns the image"; None for none, or for more than one."""
    return _one_documented(shape, shapes,
                           lambda head, of: bool(ID_HEAD_RE.search(head) and re.search(r"(?:^| )account$", of)))


def _one_documented(shape: dict, shapes: dict, reads: Callable[[str, str], bool]) -> tuple[str, str] | None:
    """The one scalar member of `shape`, with its shape, whose documentation's head and what that is of (`doc_head`,
    empty for nothing) `reads` takes; None for none, or for more than one."""
    found = []
    for name, spec in shape.get("members", {}).items():
        if shapes.get(spec["shape"], {}).get("type") not in SCALAR_SHAPES:
            continue
        head, of = doc_head(_lead(spec.get("documentation")))
        if reads(head, of or ""):
            found.append((name, spec["shape"]))
    return found[0] if len(found) == 1 else None


# The head of a member's documentation naming an ARN: "the ARN", "the Amazon Resource Name (ARN)".
ARN_HEAD_RE = re.compile(r"(?:^| )\(?arn\)?$")
# The head of a member's documentation naming an ID: "the ID".
ID_HEAD_RE = re.compile(r"(?:^| )id$")
# Where what a documentation's head is of ends: a "for" clause ("the VPC for the network ACL"), or a clause of its own
# beginning with its subject ("the VPC the subnet is in").
OF_CLAUSE_RE = re.compile(r" (?:for|the) ")


def _key_rows(namespace: str) -> list[dict]:
    """The rows of `namespace`'s keys the `ROW_KEY_SOURCES` files give, by the namespace each key's name begins with."""
    return [row for path in ROW_KEY_SOURCES for row in json.loads(path.read_text(encoding="utf-8"))["keys"]
            if row["key"].startswith(namespace + ":")]


def described_keys(namespace: str) -> dict[str, str]:
    """What each key of `namespace` holds, by key, as its `ROW_KEY_SOURCES` row says, lowercased, with its article:
    "the size of the volume, in gib" for `ec2:VolumeSize`'s "Filters access by the size of the volume, in GiB", "the
    name of the resource share" for `ram:ResourceShareName`'s "Filters access by a resource share with the specified
    name"; empty for a namespace with no such row."""
    rows = _key_rows(namespace)
    described = {row["key"]: f"the {row['describes']}".lower() for row in rows if "describes" in row}
    described.update({row["key"]: f"the {row['specified']} of the {row['thing']}".lower()
                      for row in rows if "specified" in row})
    return described


def valued_keys(namespace: str) -> dict[str, list[str]]:
    """The values each key of `namespace` holds one of, by key, as its `ROW_KEY_SOURCES` row gives them in parentheses
    (`ec2:PlacementGroupStrategy`: `cluster`, `spread`, `partition`); empty for a namespace with no such row."""
    return {row["key"]: row["values"] for row in _key_rows(namespace) if "values" in row}


def _described_member(described: str, kind: str, shape: dict, shapes: dict) -> tuple[str, str] | None:
    """The one scalar member of `shape`, the shape of the resource type `kind`, with its shape, that botocore documents
    as what a key's row says the key holds of the type (`described_keys`): the row ends with the type's words, past a
    unit ("the size of the volume, in gib"), and the member's documentation has the row's head, of the type ("The size
    of the volume, in GiBs", a volume's `Size`), of nothing ("The throughput that the volume supports", its
    `Throughput`, for "the throughput of the volume"), or of what the row's head is of, by the abbreviation both give
    it in parentheses ("The number of I/O operations per second (IOPS)", its `Iops`, for "the number of input/output
    operations per second (IOPS) provisioned for the volume"). None for a row of another type, for no such member, or
    for more than one."""
    words = kind.replace("-", " ")
    described = UNIT_RE.sub("", described)
    if not re.search(rf" (?:the|an?) {re.escape(words)}$", described):
        return None
    head, of = doc_head(described)
    abbreviations = set(ABBREVIATION_RE.findall(of or ""))

    def reads(member_head: str, member_of: str) -> bool:
        if member_head != head:
            return False
        held = OF_CLAUSE_RE.split(UNIT_RE.sub("", member_of), maxsplit=1)[0]
        return not member_of or held == words or bool(abbreviations & set(ABBREVIATION_RE.findall(member_of)))

    return _one_documented(shape, shapes, reads)


# A unit after what a row or a member's documentation says is held: ", in gib", ", in mib/s".
UNIT_RE = re.compile(r", in [^ ,]+$")
# An abbreviation a row or a member's documentation gives in parentheses: "(iops)".
ABBREVIATION_RE = re.compile(r"\(([a-z0-9]+)\)")


def _valued_member(values: list[str], shape: dict, shapes: dict) -> tuple[str, str] | None:
    """The one string member of `shape`, or field of a structure it holds as `Structure.Field`, with its shape, whose
    botocore enum holds every one of `values`, those a key's row gives it (`valued_keys`): a placement group's
    `Strategy`, of `cluster`, `spread` and `partition`, an instance's `MetadataOptions.HttpTokens`, of `optional` and
    `required`; None for no such member or field, or for more than one, a member and a field alike."""
    candidates = []
    for name, spec in shape.get("members", {}).items():
        candidates.append((name, spec["shape"]))
        held = shapes.get(spec["shape"], {})
        if held.get("type") == "structure":
            candidates += [(f"{name}.{field}", inner["shape"]) for field, inner in held.get("members", {}).items()]
    found = [(name, kind) for name, kind in candidates if set(values) <= set(shapes.get(kind, {}).get("enum", []))]
    return found[0] if len(found) == 1 else None


def recorded_keys(namespace: str, kind: str, condition_keys: list[str], shapes: dict, outputs: set[str],
                  formats: dict[str, str]) -> dict[str, dict]:
    """The keys of a resource type of a `RECORD_KEY_SOURCES` namespace its vendored key source names a member for,
    where the type's botocore record (`record_of`) holds that member, or a structure it holds does, holding a scalar
    or a list of scalars, each `{"member": <member>}` by key, a structure's member as `<structure>.<member>`; the
    record's value of that member is the key's, as it stands. A key its source gives as of the resource of another type
    (`held_by`) is read from that type's record, with `"of"` that type and its format, which the type's ARN fills: IAM
    Identity Center's application's `sso:PrimaryRegion`, the `PrimaryRegion` of its instance. A key its source limits to
    some partitions has them, as `"partitions"` (`ssm:DocumentType`, "Only available in" three), one its source gives a
    value on a record holding none has it as `"unset"` (`rds:Piops`, 0), and one a request's own value goes before has
    `"requestFirst"`. A type its source names keys for with no such record is refused, and so is a key of another
    type with none, so a botocore model that drops a member, or gives a second record holding them all another way,
    loses none of its keys unseen."""
    path, entries, field = RECORD_KEY_SOURCES[namespace]
    given = {entry["key"]: entry for entry in json.loads(path.read_text(encoding="utf-8"))[entries]}
    # A key its source reads otherwise names no member here: EKS's `eks:kubeApiServerConfig`, whether a request has
    # the member of its name, which no record holds.
    named = {key: entry[field] for key, entry in given.items() if field in entry}
    wanted = [key for key in condition_keys if key in named]
    holders = {key: held_by(namespace, kind, given[key], formats, path) for key in wanted}
    own = [key for key in wanted if holders[key] is None]
    record = record_of(kind, [named[key] for key in own], shapes, outputs, list(named.values()))
    if record is None and own:
        raise ValueError(f"botocore holds no one record of {namespace}'s {kind} holding "
                         f"{', '.join(named[key] for key in own)}, which "
                         f"{RECORD_KEY_SOURCES[namespace][0].name} names for {', '.join(own)}")
    keys = {}
    for key in wanted:
        holder = holders[key]
        held_in = record if holder is None \
            else record_of(holder, [named[key]], shapes, outputs, list(named.values()))
        if held_in is None:
            raise ValueError(f"botocore holds no one record of {namespace}'s {holder} holding {named[key]}, which "
                             f"{path.name} names for {key}, of the {given[key]['holder']}")
        member = member_path(held_in, named[key], shapes)
        if member is None:
            continue
        held = shapes[member[1]]
        if held.get("type") == "list":
            held = shapes.get(held["member"]["shape"], {})
        if held.get("type") in SCALAR_SHAPES:
            limited = {"partitions": given[key]["partitions"]} if "partitions" in given[key] else {}
            read = {name: given[key][name] for name in ("unset", "requestFirst") if name in given[key]}
            of = {"of": {"type": holder, "arn": formats[holder]}} if holder is not None else {}
            keys[key] = {"member": member[0], **of, **policy_scope(given[key], path), **limited, **read}
    return dict(sorted(keys.items()))


def held_by(namespace: str, kind: str, entry: dict, formats: dict[str, str], source: Path) -> str | None:
    """The type of the namespace, other than `kind`, whose resource holds the key a record key source's `entry` gives:
    the one type the words it gives the key as of name (`holder`, `_phrase_names`: "IAM Identity Center instance" an
    `Instance`), every variable of whose format the kind's format has, so the kind's ARN names the resource of that
    type it lies in. None for a key of the kind's own resource, or one its source gives as of nothing. A key of words
    naming no type or several, or of a type a variable of whose format the kind's lacks, is refused."""
    if "holder" not in entry:
        return None
    named = [other for other in formats if _phrase_names(entry["holder"], other, formats)]
    if len(named) != 1:
        raise ValueError(f"{source.name} gives {entry['key']} of the {entry['holder']}, which names "
                         f"{named or 'no type'} of {namespace}, not one")
    if named[0] == kind:
        return None
    if not names_the_holder(formats[kind], formats[named[0]]):
        raise ValueError(f"{source.name} gives {entry['key']} of the {entry['holder']}, a {named[0]}, whose format "
                         f"has a variable {namespace}'s {kind} lacks")
    return named[0]


def names_the_holder(kind_format: str, holder_format: str) -> bool:
    """Whether an ARN of `kind_format` names the resource of `holder_format` it lies in: every variable of the holder's
    format is one of its own."""
    return set(VARIABLE_RE.findall(holder_format)) <= set(VARIABLE_RE.findall(kind_format))


def _valid_holder(spec: dict, kind: str, formats: dict[str, str]) -> bool:
    """Whether a resource key's `of` is another type of the namespace and its format, every variable of which the
    type's own format has, on a key of a plain member (`held_by`)."""
    holder = spec["of"]
    return isinstance(holder, dict) and set(holder) == {"type", "arn"} and holder["type"] in formats \
        and holder["type"] != kind and holder["arn"] == formats[holder["type"]] \
        and names_the_holder(formats[kind], holder["arn"]) \
        and not {"alias", "arn", "fill"} & set(spec)


def _valid_partitions(partitions: object) -> bool:
    """Whether `partitions` is one or more partition names, each once."""
    return isinstance(partitions, list) and bool(partitions) and len(set(map(str, partitions))) == len(partitions) \
        and all(isinstance(name, str) and re.fullmatch(r"aws(?:-[a-z]+)*", name) for name in partitions)


def policy_scope(entry: dict, source: Path) -> dict:
    """`{"identityPoliciesOnly": True}` for a key its vendored entry gives "IAM policies only" on the operations acting
    on its resource, which the resource's own policy does not read; nothing for one both read, or one its entry gives
    no policy type. Another policy type is refused, so a page reworded changes no key's reading unseen."""
    policy = entry.get("policyType")
    if policy is None or BOTH_POLICIES_RE.match(policy):
        return {}
    if IDENTITY_POLICIES_RE.match(policy):
        return {"identityPoliciesOnly": True}
    raise ValueError(f"{source.name} gives {entry['key']} the policy type {policy!r}, which names neither both "
                     f"policies nor identity policies alone")


def identity_policy_tag_keys(tag_keys: dict[str, dict[str, list[str]]]) -> dict[str, dict[str, list[str]]]:
    """The stored-tag key prefixes (`tag_keys`, `resourceTagKeys`) of each type of an `ABAC_KEY_SOURCES` namespace that
    its vendored source gives identity policies alone on the operations acting on its resource, which the resource's own
    policy is evaluated without: KMS's key's `aws:ResourceTag/`, "IAM policy only" on "KMS key resource operations". A
    row is read for the prefix its key names (`aws:ResourceTag` the prefix `aws:ResourceTag/`), a row of a key no type
    has a prefix of left aside (`aws:TagKeys`, of the request); one giving such a key other operations, or a policy type
    `policy_scope` does not read, is refused, so a page reworded changes no key's reading unseen."""
    result = {}
    for namespace, (path, entries, resource_operations) in sorted(ABAC_KEY_SOURCES.items()):
        rows = json.loads(path.read_text(encoding="utf-8"))[entries]
        kinds = tag_keys.get(namespace, {})
        identity = set()
        for row in rows:
            prefix = row["key"] + "/"
            if not any(prefix in prefixes for prefixes in kinds.values()):
                continue
            if row["operations"] != [resource_operations]:
                raise ValueError(f"{path.name} gives {row['key']} on {row['operations']}, not on "
                                 f"{resource_operations!r}: its wording changed")
            if policy_scope(row, path):
                identity.add(prefix)
        found = {kind: sorted(identity & set(prefixes)) for kind, prefixes in sorted(kinds.items())}
        found = {kind: prefixes for kind, prefixes in found.items() if prefixes}
        if found:
            result[namespace] = found
    return result


def associated_keys(namespace: str, kind: str, condition_keys: list[str], shapes: dict,
                    operations: dict) -> dict[str, dict]:
    """The keys of the resource type `kind` of an `ASSOCIATION_KEY_SOURCES` namespace its vendored source says hold
    the things of a kind associated with the resource, each `{"member": "<list>.<member>"}` by key: the member named as
    the kind and what of each the key holds (`AliasName`), of the entries of the one list an operation answers whose
    request holds a member named as the type, with `Id`, `Arn` or `Identifier` after it, that botocore documents as
    listing "only <plural> that are associated with the specified" resource (KMS' ListAliases' `Aliases`, for its
    `KeyId`), or as the one "for which you want to list all <plural>" (Payment Cryptography's, for its `KeyArn`). A type
    no such operation lists them for holds no such key (a Payment Cryptography alias, whose ARN names no key); one more
    than one does is refused, and so is a key no type the namespace lists it on holds (`unheld_associations`), so a
    botocore model that drops or doubles the listing loses no key unseen."""
    if namespace not in ASSOCIATION_KEY_SOURCES:
        return {}
    path, entries = ASSOCIATION_KEY_SOURCES[namespace]
    keys = {}
    for entry in json.loads(path.read_text(encoding="utf-8"))[entries]:
        if entry["key"] not in condition_keys:
            continue
        member = entry["kind"].title() + entry["held"].title()
        listing = re.compile(rf"\b(?:only {re.escape(entry['plural'])} that are associated with the specified|"
                             rf"for which you want to list all {re.escape(entry['plural'])})\b")
        naming = re.compile(rf"^{re.escape(_shape_name(kind))}(?:Id|Arn|Identifier)$")
        found = []
        for name, operation in sorted(operations.items()):
            request = shapes.get(operation.get("input", {}).get("shape"), {})
            if not any(naming.match(named) and listing.search(_lead(spec.get("documentation")))
                       for named, spec in request.get("members", {}).items()):
                continue
            answer = shapes.get(operation.get("output", {}).get("shape"), {})
            for listed, spec in answer.get("members", {}).items():
                held = shapes.get(spec["shape"], {})
                if held.get("type") == "list" \
                        and member in shapes.get(held["member"]["shape"], {}).get("members", {}):
                    found.append(f"{listed}.{member}")
        if not found:
            continue
        if len(found) != 1:
            raise ValueError(f"botocore answers {len(found)} lists of {member} for a request of only "
                             f"{entry['plural']} associated with the specified {kind}, not one, which "
                             f"{path.name} names for {entry['key']}")
        keys[entry["key"]] = {"member": found[0], **policy_scope(entry, path)}
    return keys


def unheld_associations(namespace: str, document: dict, found: dict[str, dict]) -> list[str]:
    """The keys of an `ASSOCIATION_KEY_SOURCES` namespace's source that a resource type of the namespace lists and none
    holds (`associated_keys`): a listing botocore no longer documents as of any type it is listed on."""
    if namespace not in ASSOCIATION_KEY_SOURCES:
        return []
    path, entries = ASSOCIATION_KEY_SOURCES[namespace]
    listed = {key for resource in document.get("Resources", []) for key in resource.get("ConditionKeys", [])}
    held = {key for keys in found.values() for key in keys}
    return sorted(entry["key"] for entry in json.loads(path.read_text(encoding="utf-8"))[entries]
                  if entry["key"] in listed and entry["key"] not in held)


def record_of(kind: str, members: list[str], shapes: dict, outputs: set[str],
              every: list[str] | None = None) -> dict | None:
    """Botocore's record of a resource type: the structure named after the type (EKS' `AccessEntry`), or where botocore
    names none so, the one structure an operation's output reaches holding each of `members`, itself or in a
    structure it holds (KMS' `KeyMetadata`, its `KeySpec` and its `MultiRegionConfiguration`'s `MultiRegionKeyType`).
    A structure holding another of them as a member, as an operation's answer does, is not one. Where several hold them
    all, the one of those holding `every` member the namespace's source names (SSM's
    `DocumentDescription`, which alone holds a document's `CategoryEnum` beside its `DocumentType`), where any does.
    Several left are one record where each holds every member of one of them, of the same shape (`common_record`: IAM
    Identity Center's `InstanceMetadata`, every member of which `DescribeInstanceResponse` holds as well), and that
    one is the record. None when there is no such structure, or when those left are records of different things."""
    named = shapes.get(_shape_name(kind))
    if named is not None and named.get("type") == "structure":
        return named
    if not members:
        return None
    holding = [name for name in sorted(outputs)
               if all(member_path(shapes[name], member, shapes) is not None for member in members)]
    # An operation's answer holding the record as a member is not the record.
    holding = [name for name in holding
               if not any(spec["shape"] in holding for spec in shapes[name].get("members", {}).values())]
    if len(holding) > 1 and every:
        holding = [name for name in holding
                   if all(member_path(shapes[name], member, shapes) is not None for member in every)] or holding
    common = common_record(holding, shapes)
    return shapes[common] if common is not None else None


def common_record(names: list[str], shapes: dict) -> str | None:
    """Of the structures `names`, one every member of which, of the same shape, each of the others holds too, so each
    is that record, as it is or with more beside it (an operation's answer adding to the record it describes). Several
    such hold the same members, so any of them is the record, and the first is taken. None where none is held so by
    all, the structures being records of different things."""
    held = {name: {member: spec["shape"] for member, spec in shapes[name].get("members", {}).items()}
            for name in names}
    common = [name for name in names
              if all(held[name].items() <= held[other].items() for other in names)]
    return common[0] if common else None


def member_path(record: dict, member: str, shapes: dict) -> tuple[str, str] | None:
    """Where the structure `record` holds `member`: its own member of that name, or else the one structure it holds
    with a member of that name, as `<structure>.<member>`, with the shape of the member; None where it holds none, or
    more than one structure does."""
    own = record.get("members", {}).get(member)
    if own is not None:
        return member, own["shape"]
    nested = [(f"{name}.{member}", shapes[spec["shape"]]["members"][member]["shape"])
              for name, spec in record.get("members", {}).items()
              if shapes.get(spec["shape"], {}).get("type") == "structure"
              and member in shapes[spec["shape"]].get("members", {})]
    return nested[0] if len(nested) == 1 else None


def output_structures(model: dict) -> set[str]:
    """Each structure an operation's output reaches in the model, through its members, lists and maps."""
    shapes = model["shapes"]
    outputs = [operation["output"]["shape"] for operation in model.get("operations", {}).values()
               if "output" in operation]
    return {name for name in reached(outputs, lambda name: referred(shapes[name]) if name in shapes else [])
            if shapes.get(name, {}).get("type") == "structure"}


def _valid_inherited_keys(inherited: object, formats: dict[str, dict[str, str]]) -> bool:
    """Whether `inherited` is, by namespace and supported type, each key's value (`arn` or `specified`) and the
    namespace's supported types it is given to (`inherited_keys`)."""
    return isinstance(inherited, dict) and all(
        namespace in INHERITED_PARAMETER_SOURCES and isinstance(kinds, dict) and all(
            kind in formats.get(namespace, {}) and isinstance(keys, dict) and keys and list(keys) == sorted(keys)
            and all(re.fullmatch(rf"{re.escape(namespace)}:[A-Za-z0-9]+", key) and isinstance(spec, dict)
                    and set(spec) == {"value", "types"} and spec["value"] in ("arn", "specified")
                    and _string_list(spec["types"]) and spec["types"] == sorted(set(spec["types"]))
                    and all(held in formats.get(namespace, {}) for held in spec["types"])
                    for key, spec in keys.items())
            for kind, keys in kinds.items())
        for namespace, kinds in inherited.items())


def _valid_inherits(inherits: object, types: list[str]) -> bool:
    """Whether `inherits` is a member naming a thing of a type the operation acts on, the paths of the members under it
    the thing is named by, and the request's top-level members the thing gives where the request does not
    (`inherits_for`)."""
    if not isinstance(inherits, dict) or set(inherits) != {"member", "type", "names", "members"}:
        return False
    member, names, members = inherits["member"], inherits["names"], inherits["members"]
    return (isinstance(member, str) and _MEMBER_NAME_RE.fullmatch(member) is not None
            and isinstance(inherits["type"], str) and inherits["type"] in types
            and _string_list(names) and names and len(set(names)) == len(names)
            and all(name.startswith(member + ".") and _MEMBER_NAME_RE.fullmatch(name[len(member) + 1:])
                    for name in names)
            and _string_list(members) and len(members) > 1 and members == sorted(set(members))
            and member not in members and all(_MEMBER_NAME_RE.fullmatch(name) for name in members))


def _string_list(values: object) -> bool:
    """Whether `values` is a list of strings alone, which can then be sorted and counted."""
    return isinstance(values, list) and all(isinstance(value, str) for value in values)


def _valid_made_keys(made_keys: object, operations: dict, resource_keys_document: dict) -> bool:
    """Whether `madeResourceKeys` gives, for each create of a namespace with samples (`SAMPLE_SOURCES`), structure keys
    of a type it makes, sorted, each with that key's ARN type and parameters for variables its `fill` gives."""
    if not isinstance(made_keys, dict):
        return False
    for operation, keys in made_keys.items():
        namespace = operation.split(":", 1)[0]
        if namespace not in SAMPLE_SOURCES or operation not in operations or not isinstance(keys, dict) or not keys \
                or list(keys) != sorted(keys):
            return False
        for key, spec in keys.items():
            if not isinstance(spec, dict) or set(spec) != {"type", "arn", "query"} \
                    or not isinstance(spec["type"], str) or not isinstance(spec["query"], dict):
                return False
            stored = resource_keys_document.get(namespace, {}).get(spec["type"], {}).get(key, {})
            if "fill" not in stored or spec["arn"] != stored.get("arn") or not all(
                    isinstance(parameter, str) and variable in stored["fill"]
                    for variable, parameter in spec["query"].items()):
                return False
            if not any(resource.get("made") and resource.get("type") == spec["type"]
                       for resource in operations[operation].get("resources", [])):
                return False
    return True


def _fills_format(fill: object, format_: str) -> bool:
    """Whether `fill` gives a member for every variable of an ARN format but its partition."""
    return isinstance(fill, dict) and all(isinstance(member, str) for member in fill.values()) and set(fill) == {
        variable for variable in VARIABLE_RE.findall(format_) if variable != "Partition"}


def structure_key(named: str, shape: dict, shapes: dict, by_shape_name: dict[str, str],
                  formats: dict[str, str], own: str) -> dict | None:
    """The reading of an ARN key, its name lowered (`acceptervpc`), that names another type of the namespace with a word
    before it (the `vpc` type, the longest type whose shape name ends it): `{"member", "arn", "fill"}`, the one structure
    member of the type's botocore shape `shape` whose name begins with the key's (`AccepterVpcInfo`), and its string
    members filling the other type's ARN, by variable: the type's own variables from the member named as each, the
    Region from the one member named as a Region, and the account from the one documented as an account's id
    (`ACCOUNT_ID_DOC_RE`). Where no member begins with the key's name, `{"member", "arn"}`, the string member named as
    the other type's id (`ec2:ParentSnapshot` a volume's `SnapshotId`), unless that type is `own`, the type the shape is
    of, whose id member is its own (a snapshot's `SnapshotId` is no parent snapshot of it). None when the name ends in
    no other type, or neither reading has one member."""
    named_types = [name for name in by_shape_name if named.endswith(name) and named != name]
    if not named_types:
        return None
    named_type = max(named_types, key=len)
    kind = by_shape_name[named_type]
    structures = [(name, spec["shape"]) for name, spec in shape.get("members", {}).items()
                  if name.lower().startswith(named) and shapes.get(spec["shape"], {}).get("type") == "structure"]
    if not structures and kind != own:
        ids = [name for name, spec in shape.get("members", {}).items()
               if name.lower() == named_type + "id" and shapes.get(spec["shape"], {}).get("type") == "string"]
        return {"member": ids[0], "arn": kind} if len(ids) == 1 else None
    if len(structures) != 1:
        return None
    member, structure = structures[0]
    fields = {name: spec for name, spec in shapes[structure].get("members", {}).items()
              if shapes.get(spec["shape"], {}).get("type") == "string"}
    fill = {}
    for variable in VARIABLE_RE.findall(formats.get(kind, "")):
        if variable == "Partition":
            continue
        if variable == "Region":
            found = [name for name in fields if name.lower().endswith("region")]
        elif variable == "Account":
            found = [name for name, spec in fields.items()
                     if ACCOUNT_ID_DOC_RE.match(_lead_text(spec.get("documentation")))]
        else:
            found = [name for name in fields if name.lower() == variable.lower()]
        if len(found) != 1:
            return None
        fill[variable] = found[0]
    return {"member": member, "arn": kind, "fill": dict(sorted(fill.items()))}


def made_resource_keys(documents: list[dict], data: Path, namespaces: dict[str, list[str]],
                       keys: dict[str, dict[str, dict]], operations: dict[str, dict]) -> dict[str, dict[str, dict]]:
    """For each create of a namespace with AWS's own samples (`SAMPLE_SOURCES`), the structure keys (`keys`, from
    `structure_key`) of the resource it makes (`made`) that the reference lists on that resource for its action, read
    from its request: `{"type", "arn", "query"}`, the made type, the key's ARN type, and the EC2 Query parameter
    filling each variable (`sample_fill`). A variable no parameter fills is the request's own Region or account."""
    result: dict[str, dict[str, dict]] = {}
    for document in documents:
        namespace = document["Name"]
        if namespace not in SAMPLE_SOURCES or namespace not in namespaces:
            continue
        source = json.loads(SAMPLE_SOURCES[namespace].read_text(encoding="utf-8"))
        actions = {action["Name"]: action for action in document.get("Actions", [])}
        models = load_models(data, set(namespaces[namespace]))
        for name, granted in sorted(source.get("operations", {}).items()):
            operation = f"{namespace}:{name}"
            listed = {resource["Name"]: set(resource.get("ConditionKeys") or [])
                      for resource in actions.get(name, {}).get("Resources", [])}
            found = {}
            for kind in [resource["type"] for resource in operations.get(operation, {}).get("resources", [])
                         if resource.get("made")]:
                for key, spec in keys.get(namespace, {}).get(kind, {}).items():
                    if "fill" not in spec or key not in listed.get(kind, set()):
                        continue
                    query = sample_fill(models, name, kind, spec, granted.get("samples", []))
                    if query is not None:
                        found[key] = {"type": kind, "arn": spec["arn"], "query": query}
            if found:
                result[operation] = dict(sorted(found.items()))
    return dict(sorted(result.items()))


def sample_fill(models: dict[str, dict], operation: str, kind: str, spec: dict, samples: list[dict]) -> dict | None:
    """The EC2 Query parameters of `operation`'s request filling the variables of a structure key of the type `kind`
    it makes (`spec`'s `fill`): each the parameter AWS's samples answer with, in the made record's structure member, by
    the same value (`PeerVpcId=vpc-a1b2c3d4` and `accepterVpcInfo`'s `vpcId`), every one of them the member it fills
    behind the same word, if any (`Peer`), and behind that word the parameter named as another member of the structure
    (`PeerRegion`). None when the samples join no parameter, the words differ, or a variable of the type's own (the
    `VpcId`) has no parameter."""
    for model in models.values():
        spec_op = model["operations"].get(operation)
        if spec_op is None or "input" not in spec_op or "output" not in spec_op or "ec2" not in _protocols(model):
            continue
        shapes = model["shapes"]
        request = shapes[spec_op["input"]["shape"]].get("members", {})
        wire = {name: member.get("queryName", member.get("locationName", name)[:1].upper()
                                 + member.get("locationName", name)[1:])
                for name, member in request.items()
                if shapes[member["shape"]].get("type") in SCALAR_SHAPES}
        record = [name for name, member in shapes[spec_op["output"]["shape"]].get("members", {}).items()
                  if member["shape"] == _shape_name(kind)]
        if len(record) != 1:
            return None
        record_member = shapes[spec_op["output"]["shape"]]["members"][record[0]]
        structure_member = shapes[_shape_name(kind)].get("members", {}).get(spec["member"])
        if structure_member is None:
            return None
        structure = shapes[structure_member["shape"]].get("members", {})
        path = [record_member.get("locationName", record[0]), structure_member.get("locationName", spec["member"])]
        joined: dict[str, str] = {}
        for field in spec["fill"].values():
            located = path + [structure.get(field, {}).get("locationName", field)]
            for sample in samples:
                values = [leaf["value"] for leaf in sample.get("response", []) if leaf.get("path") == located]
                named = sorted({member for member, query in wire.items() for value in values
                                if sample.get("request", {}).get(query) == value})
                if len(named) == 1:
                    if joined.get(field, named[0]) != named[0]:
                        return None
                    joined[field] = named[0]
        if not joined or any(not member.endswith(field) for field, member in joined.items()):
            return None
        words = {member[:-len(field)] for field, member in joined.items()}
        if len(words) != 1:
            return None
        word = next(iter(words))
        query = {}
        for variable, field in spec["fill"].items():
            member = joined.get(field) or (word + field if word + field in wire else None)
            if member is not None:
                query[variable] = wire[member]
            elif variable not in KNOWN_VARIABLES:
                return None
        return dict(sorted(query.items()))
    return None


def _shape_name(kind: str) -> str:
    """The botocore shape a resource type of the reference names: `network-interface` is `NetworkInterface`."""
    return "".join(part[:1].upper() + part[1:] for part in kind.split("-"))


def policy_actions(documents: list[dict], namespaces: set[str]) -> dict[str, dict[str, list[str]]]:
    """For each namespace the file reads, each action the Service Reference lists, with the resource types it acts on:
    what a resource policy of the namespace may name as an action and what each acts on. S3 refuses a bucket policy
    naming an action it does not define ("Policy has invalid action") and one whose action acts on no resource of its
    statement ("Action does not apply to any resource(s) in statement"), as PutBucketPolicy answered on AWS. A type the
    reference gives no ARN format (`ivs`'s Stage-Logging-Configuration) is one no policy can name a resource of, so it
    is not listed. A namespace's vendored source of the actions its policies alone name (`RESOURCE_POLICY_SOURCES`)
    adds each of them, acting on no type; one the Service Reference lists, or a source of another namespace's actions,
    fails the generation, the source no longer saying what the Service Reference does not."""
    found = {}
    for document in sorted(documents, key=lambda document: document["Name"]):
        if document["Name"] in namespaces:
            named = {resource["Name"] for resource in document.get("Resources", []) if resource.get("ARNFormats")}
            found[document["Name"]] = {
                action["Name"]: sorted({resource["Name"] for resource in action.get("Resources") or []} & named)
                for action in sorted(document.get("Actions", []), key=lambda action: action["Name"])}
    for namespace, path in sorted(RESOURCE_POLICY_SOURCES.items()):
        if namespace not in found:
            continue
        source = resource_policy_source(namespace, path)
        for each in source.get("policyOnly", []):
            if each["action"] in found[namespace]:
                raise ValueError(f"{path.name} gives {namespace}:{each['action']} as an action no operation has, "
                                 "which the Service Reference lists: run its fetcher")
            found[namespace][each["action"]] = []
        found[namespace] = dict(sorted(found[namespace].items()))
    return found


def resource_policy_source(namespace: str, path: Path) -> dict:
    """The namespace's vendored source of what its resource policies grant (`RESOURCE_POLICY_SOURCES`); one giving the
    actions of another namespace fails the generation."""
    source = json.loads(path.read_text(encoding="utf-8"))
    if source.get("namespace") != namespace:
        raise ValueError(f"{path.name} gives the actions of {source.get('namespace')}, not of {namespace}")
    return source


def granted_in_its_account(operations: dict[str, dict]) -> dict[str, frozenset[str]]:
    """The actions a resource policy of a namespace grants another account on the resource it is attached to, each with
    the types such a resource is of. The namespace's vendored source (`RESOURCE_POLICY_SOURCES`) lists the actions, or
    the operations authorized as them, as each one's entry of `operations` gives it: the Lambda guide lists Invoke, which
    is authorized as lambda:InvokeFunction, as InvokeWithResponseStream is. The types are each type an entry of those
    actions acts on that its request names by itself (`named_alone`)."""
    granted = {}
    for namespace, path in sorted(RESOURCE_POLICY_SOURCES.items()):
        source = resource_policy_source(namespace, path)
        actions = {f"{namespace}:{action}" for action in source.get("actions", [])} \
            | {operations[operation]["action"] for name in source.get("operations", [])
               if (operation := f"{namespace}:{name}") in operations}
        entries = [entry for entry in operations.values() if entry and entry.get("action") in actions]
        attached = frozenset(kind for entry in entries for kind in named_alone(entry))
        granted.update(dict.fromkeys(actions, attached))
    return granted


def named_alone(entry: dict) -> set[str]:
    """The types the entry's action acts on that its request names by members filling the type's format, or by an ARN
    member naming that type alone. Lambda's GetFunction names a function so; TagResource's `Resource`, an ARN of a
    function or of any of eight other types, says of none that a function's policy is attached to it."""
    by_arn: dict[str, set[str]] = {}
    found = set()
    for resource in entry.get("resources") or []:
        if "arn" in resource:
            by_arn.setdefault(resource["arn"], set()).update(resource.get("types") or [])
        elif resource.get("fill"):
            found.add(resource["type"])
    return (found | {kind for kinds in by_arn.values() if len(kinds) == 1 for kind in kinds}) \
        & set(entry.get("types") or [])


def with_in_its_account(entry: dict | None, granted: dict[str, frozenset[str]]) -> dict | None:
    """The operation's entry, each resource its request names by an ARN, by members filling the format or through a
    member its service resolves (`through`), of a type a resource policy is attached to, read in the account its ARN
    names (`inItsAccount`), where the action is one such a policy grants another account (`granted_in_its_account`):
    the request acts on that resource, and the caller's own of that name is no resource it names. DynamoDB's GetRecords
    names its stream through `ShardIterator`, which reads that stream in its account. An ARN member naming such a type
    or others is read apart as each, the others being the caller's of that name too. Every other resource, and every
    operation of another action, is as it was."""
    if not entry or entry.get("action") not in granted:
        return entry
    found = []
    for resource in entry.get("resources") or []:
        types = resource.get("types") or [] if "arn" in resource or "through" in resource \
            else [resource["type"]] if resource.get("fill") else []
        attached = [kind for kind in types if kind in granted[entry["action"]]]
        others = [kind for kind in types if kind not in attached]
        if not attached:
            found.append(resource)
        elif others:
            found += [{**resource, "types": attached, "inItsAccount": True}, {**resource, "types": others}]
        else:
            found.append({**resource, "inItsAccount": True})
    return {**entry, "resources": found}


def policy_condition_keys(documents: list[dict], namespaces: set[str]) -> dict[str, dict[str, list]]:
    """For each namespace the file reads, the condition keys the Service Reference lists for it: by name (`keys`), and,
    for one whose name holds a placeholder for a part the policy names (`s3:ExistingObjectTag/<key>`,
    `codebuild:environment.environmentVariables/${name}.value`), as the parts of its name around its placeholders, each
    placeholder standing for any nonempty text (`variable`: `["s3:ExistingObjectTag/", ""]`). S3 refuses a
    bucket policy comparing an s3: key it does not define ("Policy has an invalid condition key"), as PutBucketPolicy
    answered on AWS. A key whose name, its placeholders aside, still holds a placeholder's brackets fails the
    generation, its placeholder being one of another spelling."""
    found = {}
    for document in sorted(documents, key=lambda document: document["Name"]):
        if document["Name"] not in namespaces:
            continue
        keys, variable = set(), set()
        for key in document.get("ConditionKeys", []):
            if re.search(r"[$<>{}]", POLICY_KEY_PLACEHOLDER_RE.sub("", key["Name"])):
                raise ValueError(f"the Service Reference lists {key['Name']} for {document['Name']}, a condition key "
                                 f"with a placeholder of another spelling")
            if POLICY_KEY_PLACEHOLDER_RE.search(key["Name"]):
                variable.add(tuple(POLICY_KEY_PLACEHOLDER_RE.split(key["Name"])))
            else:
                keys.add(key["Name"])
        found[document["Name"]] = {"keys": sorted(keys), "variable": [list(parts) for parts in sorted(variable)]}
    return found


def arn_formats(documents: list[dict], namespaces: set[str]) -> dict[str, dict[str, str]]:
    """Each resource type of the namespaces given, as its first ARN format, its account `${Account}` where the
    reference names it `${AccountId}` (DataSync's, IAM Identity Center's applications), and, in a namespace granted
    an ARN format source (`ARN_FORMAT_SOURCES`), the vendored format of a type whose format has a wildcard."""
    formats = {}
    for document in documents:
        if document["Name"] in namespaces:
            formats[document["Name"]] = dict(sorted(
                (resource["Name"], ACCOUNT_ID_SLOT_RE.sub(r"\1${Account}:", resource["ARNFormats"][0]))
                for resource in document.get("Resources", []) if resource.get("ARNFormats")))
    for namespace, path in sorted(ARN_FORMAT_SOURCES.items()):
        if namespace in formats:
            formats[namespace] = with_vendored_formats(namespace, formats[namespace],
                                                       json.loads(path.read_text(encoding="utf-8")))
    return dict(sorted(formats.items()))


def with_vendored_formats(namespace: str, formats: dict[str, str], source: dict) -> dict[str, str]:
    """`formats` with each vendored format of the namespace's ARN format source (its `arnFormats`) in place of the
    Service Reference's: one that is not the reference's with a variable for each of its wildcards, and nothing else
    changed, is refused, the source being one the reference no longer agrees with."""
    vendored = source.get("arnFormats", {})
    for kind, written in sorted(vendored.items()):
        listed = formats.get(kind, "")
        each = re.compile("".join(r"\$\{\w+}" if part == "*" else re.escape(part)
                                  for part in re.split(r"(\*)", listed)))
        if "*" not in listed or each.fullmatch(written) is None:
            raise ValueError(f"{ARN_FORMAT_SOURCES[namespace].name} gives {namespace}'s {kind} the format {written}, "
                             f"not the Service Reference's {listed or 'none'} with a variable for each wildcard: run "
                             f"{source['_source']['fetcher']}")
    return {kind: vendored.get(kind, written) for kind, written in formats.items()}


# What each ARN format variable matches, as the reader matches it (`RequestResourceMembers.pattern`): the partition one
# or more characters but a colon, the Region and the account none or more of them, any other variable one or more of
# any character. A variable is `(colon, least)`: whether it takes a colon and the fewest characters it takes.
FORMAT_VARIABLE_CLASSES = {"Partition": (False, 1), "Region": (False, 0), "Account": (False, 0)}
ANY_VARIABLE_CLASS = (True, 1)


def _format_steps(format_: str) -> list:
    """The format as the steps its pattern takes: each literal character, and each variable as its class."""
    steps: list = []
    at = 0
    for variable in VARIABLE_RE.finditer(format_):
        steps += format_[at:variable.start()]
        steps.append(FORMAT_VARIABLE_CLASSES.get(variable.group(1), ANY_VARIABLE_CLASS))
        at = variable.end()
    return steps + list(format_[at:])


def _format_states(steps: list, states: frozenset[int], character: str | None) -> frozenset[int]:
    """The positions in `steps` the pattern may be at after reading `character` from `states`, each position taken past
    the variables that may match nothing; `character` None takes the starting states only that far."""
    moved: set[int] = set()
    for at in states:
        if character is None:
            moved.add(at)
        elif at < len(steps):
            step = steps[at]
            if isinstance(step, str):
                if step == character:
                    moved.add(at + 1)
            elif step[0] or character != ":":
                # A variable takes the character and either ends there or stays at `at` to take more.
                moved.update((at, at + 1))
    reached = set(moved)
    for at in sorted(moved):
        while at < len(steps) and not isinstance(steps[at], str) and steps[at][1] == 0:
            at += 1
            reached.add(at)
    return frozenset(reached)


def format_within(inner: str, outer: str) -> bool:
    """Whether every ARN `inner`'s pattern matches, `outer`'s matches too, the formats read as the reader reads them:
    an endpoint group's `accelerator/${ResourceId}/listener/${ListenerId}/endpoint-group/${EndpointGroupId}` lies within
    its accelerator's `accelerator/${ResourceId}`, the accelerator's id taking any character."""
    if not format_pattern(outer).fullmatch(format_sample(inner)):
        return False
    steps_in, steps_out = _format_steps(inner), _format_steps(outer)
    # Every character either format writes, a colon, and one standing for any other.
    alphabet = set(VARIABLE_RE.sub("", inner + outer)) | {":", "\0"}
    start = (_format_states(steps_in, frozenset({0}), None), _format_states(steps_out, frozenset({0}), None))
    seen, pending = {start}, [start]
    while pending:
        states_in, states_out = pending.pop()
        if len(steps_in) in states_in and len(steps_out) not in states_out:
            return False
        for character in alphabet:
            reached_in = _format_states(steps_in, states_in, character)
            if reached_in:
                reached = (reached_in, _format_states(steps_out, states_out, character))
                if reached not in seen:
                    seen.add(reached)
                    pending.append(reached)
    return True


def format_pattern(format_: str, own: str | None = None) -> re.Pattern:
    """The format's pattern as the reader builds it (`RequestResourceMembers.pattern`), a variable taking a line break
    too, as the reader's does. The variable `own`, where given, is captured as `value`."""
    parts, at = [], 0
    for variable in VARIABLE_RE.finditer(format_):
        colon, least = FORMAT_VARIABLE_CLASSES.get(variable.group(1), ANY_VARIABLE_CLASS)
        taken = ("." if colon else "[^:]") + ("+" if least else "*")
        parts += [re.escape(format_[at:variable.start()]), f"(?P<value>{taken})" if variable.group(1) == own else taken]
        at = variable.end()
    return re.compile("".join(parts) + re.escape(format_[at:]), re.S)


def format_sample(format_: str) -> str:
    """An ARN the format's pattern matches, each variable one character but a colon."""
    return VARIABLE_RE.sub("x", format_)


def alternate_formats(formats: dict[str, dict[str, str]]) -> dict[str, dict[str, list[str]]]:
    """Each type an ARN format source gives formats of its own for (`alternateFormats`), with those its format from
    the Service Reference does not fit already, in the namespaces the file reads: an ARN fitting any of them is of the
    type, as one fitting its format is (an AWS Backup recovery point that is an EBS snapshot,
    `arn:${Partition}:ec2:${Region}::snapshot/...`). A format of a type the namespace does not have, or not an ARN's,
    is refused, the source being one the reference no longer agrees with."""
    alternates: dict[str, dict[str, list[str]]] = {}
    for namespace, path in sorted(ARN_FORMAT_SOURCES.items()):
        if namespace not in formats:
            continue
        source = json.loads(path.read_text(encoding="utf-8"))
        for kind, written in sorted(source.get("alternateFormats", {}).items()):
            listed = formats.get(namespace, {}).get(kind)
            if listed is None or not all(format_.startswith("arn:${Partition}:") for format_ in written):
                raise ValueError(f"{path.name} gives {namespace}'s {kind} the formats {written}, of no type of its "
                                 f"with an ARN format or not an ARN's: run {source['_source']['fetcher']}")
            kept = sorted(format_ for format_ in set(written) if not format_within(format_, listed))
            if kept:
                alternates.setdefault(namespace, {})[kind] = kept
    return alternates


def _format_tokens(format_: str) -> list[str]:
    """A format's resource part, past its account, as its literal runs and its variables, in order."""
    return [token for token in re.split(r"(\$\{\w+})", format_.split(":", 5)[5]) if token]


def parent_format(parent: str, child: str) -> str | None:
    """The parent's format in the child's variable names, when the child's resource path continues the parent's past a
    `/`, each variable of the parent's standing where one of the child's does (a REST API's method,
    `/restapis/${RestApiId}/resources/...`, continues its REST API's `/restapis/${RestApiId}`); None otherwise, or when
    the two are of another service or Region."""
    if parent.split(":", 5)[:4] != child.split(":", 5)[:4]:
        return None
    above, below = _format_tokens(parent), _format_tokens(child)
    if len(above) >= len(below) or not below[len(above)].startswith("/"):
        return None
    names = {}
    for token, under in zip(above, below):
        if VARIABLE_RE.fullmatch(token) and VARIABLE_RE.fullmatch(under):
            names[token] = under
        elif token != under:
            return None
    head, resource = parent.split(":", 5)[:5], "".join(names.get(token, token) for token in above)
    return ":".join(head + [resource])


def tag_parents(formats: dict[str, dict[str, str]],
                path_formats: dict[str, dict[str, str]]) -> dict[str, dict[str, dict[str, str]]]:
    """Each type of a namespace with a tag inheritance source (`TAG_INHERITANCE_SOURCES`) whose resource path continues
    that of a parent the source names, or of the one its example's resource lies in when it names none
    (`example_parents`), with the parent and the parent's format in the type's variable names, which an ARN of the type
    fills: an API Gateway method's tags are its REST API's, `arn:${Partition}:apigateway:${Region}::
    /restapis/${RestApiId}`. A parent the namespace has no type of, or a type under two parents, is refused, the
    source being one the reference no longer agrees with."""
    parents: dict[str, dict[str, dict[str, str]]] = {}
    for namespace, path in sorted(TAG_INHERITANCE_SOURCES.items()):
        if namespace not in formats:
            continue
        source = json.loads(path.read_text(encoding="utf-8"))
        kinds = {**formats.get(namespace, {}), **path_formats.get(namespace, {})}
        named = ([parent["type"] for parent in source.get("parents", []) if "type" in parent]
                 or example_parents(source, kinds)) + access_point_tag_parents(namespace, kinds)
        if not named or not set(named) <= set(kinds):
            raise ValueError(f"{path.name} names {namespace}'s parents {named}, not types of its with an ARN format: "
                             f"run {source['_source']['fetcher']}")
        for kind, written in sorted(kinds.items()):
            under = {parent: parent_format(kinds[parent], written) for parent in named if parent != kind}
            under = {parent: arn for parent, arn in under.items() if arn is not None}
            if len(under) > 1:
                raise ValueError(f"{namespace}'s {kind} continues the paths of {sorted(under)}, two parents "
                                 f"{path.name} names: run {source['_source']['fetcher']}")
            for parent, arn in under.items():
                parents.setdefault(namespace, {})[kind] = {"type": parent, "arn": arn}
    return parents


def access_point_tag_parents(namespace: str, kinds: dict[str, str]) -> list[str]:
    """The types whose tags the vendored pages on the namespace's access points (`ACCESS_POINT_SOURCES`) say a resource
    key covers on a request made via an ARN of one: "The aws:ResourceTag condition key can only be used for S3 actions
    performed via an access point ARN [...] and covers the underlying access point tags only", the type of the format
    the naming page introduces as such ("Access point ARNs", `vendored_format_type`). A sentence naming no one such
    type, or tags of another thing than it, is refused."""
    path = ACCESS_POINT_SOURCES.get(namespace)
    if path is None:
        return []
    vendored = json.loads(path.read_text(encoding="utf-8"))
    typed = {format_thing(row): vendored_format_type(row["format"], kinds)[0] for row in vendored["formats"]
             if format_thing(row) is not None}
    found = []
    for row in vendored.get("resourceTags", []):
        via = [(thing, kind) for thing, kind in typed.items() if row["via"].lower() == thing.lower() + " arn"]
        if len(via) != 1 or row["covers"].lower() != via[0][0].lower():
            raise ValueError(f"{path.name} says {row['key']} covers the tags of {row['covers']!r} via {row['via']!r}, "
                             f"not those of one type of {namespace}'s: run {vendored['_source']['fetcher']}")
        found.append(via[0][1])
    return found


def example_parents(source: dict, kinds: dict[str, str]) -> list[str]:
    """The parent of a tag inheritance source naming none: the one type the resource of its example lies in. Of the
    types whose formats the example's ARN fits, the one no other's lies within (`format_within`), the narrowest, is the
    resource's, and the parent is the one type whose resource path that type's continues (`parent_format`): the S3 User
    Guide's `arn:aws:s3:::aws-s3-demo/*`, conditioned on `aws:ResourceTag`, fits a bucket's format and an object's, is
    an object, and lies in a bucket. An example fitting no one type, or lying in none or several, is refused."""
    resource = source.get("objectExample", {}).get("resource", "")
    fitting = [kind for kind, written in kinds.items() if format_pattern(written).fullmatch(resource)]
    narrowest = [kind for kind in fitting if not any(
        other != kind and format_within(kinds[other], kinds[kind]) for other in fitting)]
    within = [parent for parent in kinds if len(narrowest) == 1 and parent != narrowest[0]
              and parent_format(kinds[parent], kinds[narrowest[0]]) is not None]
    if len(within) != 1:
        raise ValueError(f"{source.get('_source', {}).get('fetcher')} gives no type and its example's resource "
                         f"{resource!r} is {narrowest or 'no type'} lying in {within or 'none'}, not one parent")
    return within


def narrower_formats(formats: dict[str, dict[str, str]], path_formats: dict[str, dict[str, str]],
                     alternates: dict[str, dict[str, list[str]]] | None = None) -> dict[str, dict[str, list[str]]]:
    """Each namespace's types, with the types of its own whose formats lie within theirs and not the other way
    (`format_within`): an ARN of such a type fits the wider format too, and is the narrower type's, an endpoint group's
    ARN under its accelerator's. The reader takes an ARN a member names as the type it fits only when no narrower type
    the resource does not read fits it as well. Read from the formats as they stand, route types' and a type's
    alternate formats among them: a type lies within another when each of its formats lies within one of the other's."""
    narrower: dict[str, dict[str, list[str]]] = {}
    alternates = alternates or {}
    for namespace in sorted(set(formats) | set(path_formats)):
        kinds = {kind: [written, *alternates.get(namespace, {}).get(kind, [])] for kind, written in
                 {**formats.get(namespace, {}), **path_formats.get(namespace, {})}.items()}

        def within(inner: list[str], outer: list[str]) -> bool:
            return all(any(format_within(narrow, wide) for wide in outer) for narrow in inner)

        for outer, wide in sorted(kinds.items()):
            inner = sorted(kind for kind, narrow in kinds.items()
                           if kind != outer and within(narrow, wide) and not within(wide, narrow))
            if inner:
                narrower.setdefault(namespace, {})[outer] = inner
    return narrower


# --------------------------------------------------------------------------- #
# botocore
# --------------------------------------------------------------------------- #
def _protocols(model: dict) -> set[str]:
    metadata = model["metadata"]
    return set(metadata.get("protocols") or [metadata.get("protocol")])


def told_apart(models: dict[str, dict], operation: str) -> dict[str, dict]:
    """The models, by `load_models`' key, a request of the operation is read by: an older API version of a client only
    where no newer version of the client has the operation. Floci serves a request of every version by the handler
    of the client's latest, which reads what the newest version having the operation reads, whatever version the
    request names: an EC2 `DeleteKeyPair` declaring 2014-09-01 still deletes the key its `KeyPairId` names, and an
    EventBridge 2014-02-03 `DeleteRule` is read as the latest reads one naming no event bus. An operation only older
    versions have (Lambda's 2014-11-11 `AddEventSource`) is read as the newest of them reads it."""
    kept = set()
    taken: set[str] = set()
    for key in sorted(models, key=lambda key: (client_of(key), key != client_of(key),
                                              [-int(part) for part in key.partition(VERSION_MARK)[2].split("-")
                                               if part])):
        has = operation in models[key].get("operations", {})
        if has and client_of(key) in taken:
            continue
        if has:
            taken.add(client_of(key))
        kept.add(key)
    return {key: model for key, model in models.items() if key in kept}


def with_absent_arn(resources: list[dict], formats: dict[str, str], optional: set[str]) -> list[dict]:
    """Adds, for an optional top-level member holding the ARN of a type, that type for a request leaving the member
    out. A type whose format has no variable of its own (Security Hub's `hub/default`) has one resource in the caller's
    account and Region, the one its service acts on then (`DescribeHub` with no `HubArn`). Any other is the one its
    service uses for a request naming none (`default`), which the reader asks the service for, and none when it has
    none: Resource Explorer's `Search` with no `ViewArn` searches with the Region's default view. A format ending in a
    wildcard (Identity Store's `membership/*`) names every resource of its type, not one, so a request leaving the
    member out names none of them."""
    named = {resource["type"] for resource in resources if "type" in resource}
    added = []
    for resource in resources:
        member = resource.get("arn")
        if "types" not in resource or member not in optional:
            continue
        for kind in resource["types"]:
            variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
            if kind in formats and "*" in VARIABLE_RE.sub("", formats[kind]):
                continue
            if kind in formats and kind not in named and related(stem(member), stem(kind)):
                added.append({"type": kind, "fill": {}, "when": {member: [None]}} if not variables
                             else {"type": kind, "fill": {}, "when": {member: [None]}, "default": True})
                named.add(kind)
    return resources + added


def map_fields(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The fields of each value of a top-level map of structures, or of each element of a list of them, in the
    operation's request body that hold a string and end as an id, a name or an identifier, by their path,
    `Name{}.Field` or `Name[].Field`, each with the field's name: `PutEvents`' `Entries[].EventBusName`."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            if member.get("location") not in BODY_LOCATIONS or shape["type"] not in ("map", "list"):
                continue
            value = model["shapes"][shape["value" if shape["type"] == "map" else "member"]["shape"]]
            marker = "{}" if shape["type"] == "map" else "[]"
            for field, nested in value.get("members", {}).items() if value["type"] == "structure" else ():
                if kind_of(field) and model["shapes"][nested["shape"]]["type"] == "string":
                    found.setdefault(f"{name}{marker}.{field}", field)
    return found


def held_fields(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The fields of each structure that each value of a map of structures, or each element of a list of them,
    holds in the operation's request body, top-level or inside its structures and their elements, and the fields of
    each value or element itself of such a map or list inside them, that hold a string and end as an id, a name or an
    identifier, by their path, each with the field's name: RunInstances' `BlockDeviceMappings[].Ebs.SnapshotId`, the
    snapshot each mapping's volume is made from, a spot fleet's
    `SpotFleetRequestConfig.LaunchSpecifications[].BlockDeviceMappings[].Ebs.SnapshotId`, and the subnet of each
    destination of each of CreateApplicationStatusCheck's paths, `HealthCheckPaths[].Destinations[].SubnetId`. The
    fields of each element of a top-level list are `map_fields`'."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        shapes = model["shapes"]

        def walk(path: str, shape_name: str, held: bool, seen: frozenset[str]) -> None:
            shape = shapes[shape_name]
            if shape_name in seen:
                return
            seen = seen | {shape_name}
            if shape["type"] in ("list", "map"):
                marker = "{}" if shape["type"] == "map" else "[]"
                element = shape["value" if shape["type"] == "map" else "member"]["shape"]
                if shapes[element]["type"] == "structure":
                    for field, nested in shapes[element].get("members", {}).items():
                        # A top-level list's own fields are map_fields'; one inside the request is read here.
                        if "." in path and kind_of(field) and shapes[nested["shape"]]["type"] == "string":
                            found.setdefault(f"{path}{marker}.{field}", field)
                        walk(f"{path}{marker}.{field}", nested["shape"], True, seen | {element})
                return
            if shape["type"] != "structure":
                return
            for field, nested in shape.get("members", {}).items():
                if held and kind_of(field) and shapes[nested["shape"]]["type"] == "string":
                    found.setdefault(f"{path}.{field}", field)
                walk(f"{path}.{field}", nested["shape"], False, seen)

        for name, member in shapes[spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") in BODY_LOCATIONS:
                walk(name, member["shape"], False, frozenset())
    return found


def with_map_fields(resources: list[dict], types: list[str], formats: dict[str, str],
                    fields: dict[str, str]) -> list[dict]:
    """The resources, and a type the action acts on whose format has one variable of its own and that no resource
    names by its variables, named by each field of each value of a map of structures named after it, one resource
    for each field and value: FIS's `CreateExperimentTemplate` acts on each action its `actions` map names by
    `actionId`, and DMS's `CreateMigrationProject` on the data provider of each of its source and its target
    descriptors. Given the fields `held_fields` reads, after those of the values themselves, a type every other row
    leaves unnamed, made and unused is named the same way: RunInstances acts on the snapshot each of its block device
    mappings names, and CreateApplicationStatusCheck on the subnet of each path's source and of each of its
    destinations."""
    named = {resource["type"] for resource in resources if "type" in resource}
    added = []
    for kind in types:
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        if kind in named or kind not in formats or len(variables) != 1:
            continue
        added += [{"type": kind, "fill": {variables[0]: path}} for path, field in sorted(fields.items())
                  if stem(field) == stem(kind) and compatible(field, variables[0])]
    return resources + added


def with_absent_account(resources: list[dict], formats: dict[str, str], accounts: list[str],
                        optional: set[str]) -> list[dict]:
    """The resources, a type whose format has no variable of its own applying only to a request that leaves out its
    one account id member, when that member is optional and fills a variable of another type: a request naming an
    account acts on that resource, and one naming none on the caller's own account. Account Management's `AccountId`
    names a member account of the caller's organization (`accountInOrganization`), and a request without it acts on
    the caller's `account`."""
    if len(accounts) != 1 or accounts[0] not in optional:
        return resources
    member = accounts[0]
    if not any(member in {path.removesuffix("[]") for path in resource.get("fill", {}).values()}
               for resource in resources):
        return resources
    return [dict(resource, when={member: [None]}) if resource.get("fill") == {} and "when" not in resource
            and not [v for v in VARIABLE_RE.findall(formats.get(resource["type"], "")) if v not in KNOWN_VARIABLES]
            else resource for resource in resources]


# --------------------------------------------------------------------------- #
# What botocore's documentation and shapes say a member names
# --------------------------------------------------------------------------- #
# Words that end a type's name in a member's documentation: "The name of the pipeline to start".
DOC_STOP = {"to", "that", "you", "for", "which", "created", "from", "in", "of", "about", "whose", "with", "on",
            "belonging", "being", "the", "a", "an", "is", "are", "and", "or", "by", "used", "will", "should", "can", ""}
# "The name of the pipeline", "Specifies the name or the CloudTrail ARN of the trail", "The ID of the delivery", "The URL of
# the queue".
DOC_NAMES_RE = re.compile(r"^(?:specifies )?(?:the |a |an )?(?:unique )?(?:name|id|identifier|url)"
                          r"(?: or (?:the )?(?:[a-z]+ )?arn)? (?:of|for) (?:the |a |an )?(?P<phrase>.+)$")
# "A list of service-generated unique DB Instance Ids belonging to the DB Cluster".
DOC_LIST_RE = re.compile(r"^(?:a |the )?(?:list of )?(?:service-generated |unique )*(?P<phrase>[a-z][a-z0-9 -]*?) "
                         r"(?:ids|names|identifiers)\b")
# The service an ARN pattern names: `arn:aws(-[\w]+)*:iam::[0-9]{12}:role/.*` is IAM's.
# A member's documentation saying it holds another thing: "the cluster to which the instance group belongs".
SUBJECT_HOLDER_RE = re.compile(r"\bto which the (?P<subject>[a-z][a-z ]*?) belongs\b")
PATTERN_SERVICE_RE = re.compile(r"^\^?\(?arn:[^:]*:\(?([a-z0-9-]+)\)?:")


def _lead(documentation: str | None) -> str:
    """A member's documentation, lowercased, up to its first sentence's end."""
    text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", documentation or "")).strip().lower()
    return re.split(r"(?<=[a-z0-9)])\.(?:\s|$)", text, maxsplit=1)[0]


def doc_head(lead: str) -> tuple[str, str | None]:
    """The documentation's head noun phrase and what it is of: ("the arn", "the trail, event data store, ...") for
    "Specifies the ARN of the trail, event data store, dashboard, or channel"; a list's head is what it lists ("a list
    of trail, event data store, dashboard, or channel arns" before "whose tags will be listed")."""
    rest = re.sub(r" (?:of|for)$", "", re.split(r" (?:to|from|whose|that|which|in which|with|associated) ", lead,
                                               maxsplit=1)[0])
    match = re.match(r"^(.*?)(?: (?:of|for|identifying) (?:the |a |an )?(.*))?$", rest)
    head, of = match.group(1).strip(), (match.group(2) or None)
    if re.search(r"(?:^|\s)list$", head) and of:
        return f"{head} of {of}", None
    return head, of


def doc_kind(lead: str) -> str | None:
    """Whether the documentation says the member is a name, an id or a URL; None when it says none of them."""
    head, _ = doc_head(lead)
    if re.search(r"\bname(?: or (?:the )?(?:\w+ )?arn)?$", head):
        return "name"
    if re.search(r"\b(?:id|identifier|ids|identifiers)(?: or (?:the )?(?:\w+ )?arn)?$", head):
        return "id"
    if re.search(r"\burl$", head):
        return "url"
    return None


CAMEL_WORD_RE = re.compile(r"[A-Z][a-z0-9]*")


def spelled(kind: str, arn: str) -> str | None:
    """How documentation spells a resource of two variables joined by a colon after its type's word, each variable
    without the words it shares with its type's name and then its kind, or its kind alone where nothing else is left:
    `(family:revision)` for a task definition, `task-definition/${TaskDefinitionFamilyName}:${TaskDefinitionRevision
    Number}`, and `(name:revision)` for a Batch job definition revision, `job-definition/${JobDefinitionName}:${Revision}`;
    None for any other format."""
    match = re.fullmatch(r"[A-Za-z][A-Za-z0-9-]*/\$\{(\w+)}:\$\{(\w+)}", _resource(arn))
    if not match:
        return None
    own = CAMEL_WORD_RE.findall("".join(part.capitalize() for part in kind.split("-")))
    words = []
    for variable in match.groups():
        parts = CAMEL_WORD_RE.findall(variable)
        shared = 0
        while shared < min(len(parts), len(own)) and parts[shared] == own[shared]:
            shared += 1
        rest = "".join(parts[shared:])
        words.append((re.sub(r"(?:Name|Number|Id|Identifier)$", "", rest) or rest).lower())
    return f"({words[0]}:{words[1]})" if all(words) else None


def doc_names(lead: str, kind: str, formats: dict[str, str]) -> bool:
    """Whether a member's documentation says it names a resource of the type, by the type's name or its format's
    leading resource word, word for word and followed by a word that ends it: "The name of the stream processor you
    want to delete" names a `streamprocessor`, "The ID of the pipeline execution" no `pipeline`. A hyphenated word
    before it qualifies it: "The URL of a dead-letter queue" names a `queue`."""
    word = RESOURCE_PART_RE.match(formats.get(kind, ""))
    targets = {re.sub(r"[^a-z0-9]", "", kind.lower())} | ({re.sub(r"[^a-z0-9]", "", word.group(1).lower())} if word else set())
    for regex in (DOC_NAMES_RE, DOC_LIST_RE):
        match = regex.match(lead)
        if not match:
            continue
        words = re.split(r"[\s,;()]+", match.group("phrase"))
        starts = [0, 1] if len(words) > 1 and "-" in words[0] else [0]
        for start in starts:
            joined = ""
            for index, piece in enumerate(words[start:start + 4], start):
                joined += re.sub(r"[^a-z0-9]", "", piece)
                if joined in targets:
                    return regex is DOC_LIST_RE or re.sub(r"[^a-z0-9]", "", words[index + 1] if index + 1 < len(words) else "") in DOC_STOP
                if not any(target.startswith(joined) for target in targets):
                    break
    return False


def _specified(regex: re.Pattern, texts: list[str], kinds: list[str], formats: dict[str, str]) -> list[str]:
    """The types of `kinds` a sentence `regex` finds in any of a member's documentation `texts` says it specifies."""
    return [kind for kind in kinds if any(doc_names("the name of the " + said.group("thing"), kind, formats)
                                          for text in texts for said in regex.finditer(text))]


def with_specified(resources: list[dict], operation: str, types: list[str], formats: dict[str, str],
                   models: dict[str, dict]) -> list[dict]:
    """The resources, each top-level member whose documentation says which of the types it names it takes by a name or
    an ARN and which by an ARN alone (`SPECIFIED_BY_NAME_RE`, `SPECIFIED_BY_ARN_RE`) read as it says, in place of what
    it is read as naming of those types otherwise: one taken by a name fills its type's one variable, a name or that
    type's own ARN, or else its service finds it by the member; those taken by an ARN alone are read from it as one.
    DocumentDB's RestoreDBClusterFromSnapshot `SnapshotIdentifier` names a `cluster-snapshot` either way and a
    `snapshot` by its ARN alone. Each model's documentation of the member is read, those of RDS, DocumentDB and Neptune
    alike."""
    name = operation.split(":", 1)[1]
    kinds = [kind for kind in types if kind in formats]
    for path, fact in sorted(documented_members(models, name).items()):
        if fact["nested"]:
            continue
        texts = [_lead_text(member.get("documentation")) for model in models.values()
                 if _reading(model) == "all" and "input" in model["operations"].get(name, {})
                 for member in [model["shapes"][model["operations"][name]["input"]["shape"]]
                                .get("members", {}).get(path)] if member]
        by_name = _specified(SPECIFIED_BY_NAME_RE, texts, kinds, formats)
        by_arn = [kind for kind in _specified(SPECIFIED_BY_ARN_RE, texts, kinds, formats) if kind not in by_name]
        if not by_name and not by_arn:
            continue
        member = fact["path"]
        resources = [resource for resource in resources if resource.get("type") not in by_name + by_arn
                     or member not in set(resource.get("fill", {}).values()) | set(resource.get("find", []))]
        for kind in by_name:
            variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
            resources.append({"type": kind, "fill": {variables[0]: member}} if len(variables) == 1
                             else {"type": kind, "fill": {}, "find": [member]})
        if by_arn:
            resources.append({"types": by_arn, "arn": member})
    return resources


def names_another_type(lead: str, kind: str, kinds: list[str], formats: dict[str, str]) -> bool:
    """Whether a member's documentation names a type of `kinds` other than `kind`, and not `kind` (`doc_names`): "The ID
    of the placement group that the instance is in" names a `placement-group`, so not a `security-group`."""
    return not doc_names(lead, kind, formats) and any(doc_names(lead, other, formats)
                                                      for other in kinds if other != kind)


def _without_service_name(lead: str, model: dict) -> str:
    """A documentation lead without the model's own service name before the word it qualifies, as botocore's metadata
    spells it: "the url of the amazon sqs queue to delete" reads "the url of the queue to delete"."""
    for name in (model["metadata"].get("serviceFullName"), model["metadata"].get("serviceAbbreviation")):
        if name:
            lead = re.sub(r"\b" + re.escape(name.lower()) + r" (?=[a-z])", "", lead)
    return lead


# A list holding what an operation leaves out, by its name or its documentation: CreateSnapshots'
# `InstanceSpecification.ExcludeDataVolumeIds`, "The IDs of the data (non-root) volumes to exclude from the
# multi-volume snapshot set".
EXCLUDED_NAME_RE = re.compile(r"^exclu", re.IGNORECASE)
EXCLUDED_DOC_RE = re.compile(r"\b(?:to exclude|excluded? from)\b")


def names_left_out(path: str, lead: str) -> bool:
    """Whether a list member holds what its operation leaves out, as its name or its documentation's lead says."""
    return bool(EXCLUDED_NAME_RE.match(path.split(".")[-1]) or EXCLUDED_DOC_RE.search(lead))


def holds_arns(element: dict, lead: str) -> bool:
    """Whether each value of a list member is an ARN, as its element's pattern or its documentation's head says, which
    no name or id variable takes: DSQL's `multiRegionProperties.clusters`, "The Amazon Resource Names (ARNs) of the
    clusters"."""
    return bool(re.match(r"^\^?\(?arn:", element.get("pattern") or "")
                or re.search(r"\b(?:arns?|amazon resource names?)\b", doc_head(lead)[0]))


# A member's documentation saying its value is an ARN, "This value is an Amazon Resource Name (ARN).", "Use the Amazon
# Resource Name (ARN) for the identifier" (FailoverGlobalCluster's `TargetDbClusterIdentifier`), "The Amazon Resource
# Name (ARN) to use as the primary cluster of the global database" (CreateGlobalCluster's `SourceDBClusterIdentifier`),
# or the ARN of a thing it names: `CreateTokenWithIAM`'s `clientId`, "This value is an application ARN that has OAuth
# grants configured".
ARN_VALUE_RE = re.compile(r"(?:^|\. )this value is an? (?:amazon resource name \(arn\)\."
                          r"|(?P<thing>[a-z][a-z0-9-]*(?: [a-z][a-z0-9-]*){0,3}) arn(?: that\b| which\b|\.|$))"
                          r"|(?:^|\. )use the (?:amazon resource name \(arn\)|arn) for the identifier\b"
                          r"|^the (?:amazon resource name \(arn\)|arn) to use as\b")


# A member's documentation saying the things it names it takes by their name or their ARN, and those it takes only by
# their ARN: DocumentDB's RestoreDBClusterFromSnapshot `SnapshotIdentifier`, "You can use either the name or the Amazon
# Resource Name (ARN) to specify a cluster snapshot. However, you can use only the ARN to specify a snapshot."
SPECIFIED_BY_NAME_RE = re.compile(r"\byou can use either the name or the (?:amazon resource name \(arn\)|arn) to "
                                  r"specify (?:a |an )?(?P<thing>[a-z][a-z0-9 -]*?)\.")
SPECIFIED_BY_ARN_RE = re.compile(r"\byou can use only the (?:amazon resource name \(arn\)|arn) to specify "
                                 r"(?:a |an )?(?P<thing>[a-z][a-z0-9 -]*?)\.")
# An operation's documentation saying which member it names what it acts on by, or that thing's ARN: "Deletes
# automated backups using the DbClusterResourceId value of the source DB cluster or the Amazon Resource Name (ARN) of
# the automated backups" (RDS's DeleteDBClusterAutomatedBackup).
USING_VALUE_RE = re.compile(r"^[A-Z][a-z]+ (?P<thing>[a-z][a-z ]*?) using the (?P<member>[A-Za-z0-9]+) value of the "
                            r"(?P<source>[A-Za-z][A-Za-z ]*?) or the Amazon Resource Name \(ARN\) of the (?P=thing)$")
# A member's documentation saying it names a thing by the resource ID of what the thing is of: "The resource ID of the
# DB cluster that is the source of the automated backup" (RDS's DescribeDBClusterAutomatedBackups), "The resource ID
# of the DB cluster group whose automated backups you want to delete" (DeleteDBClusterGroupAutomatedBackup).
SOURCE_RESOURCE_ID_RE = re.compile(r"^the resource id of the (?P<source>[a-z][a-z ]*?) (?:that is the source of the "
                                   r"(?P<thing>[a-z][a-z ]*?)|whose (?P<owned>[a-z][a-z ]*?) you want to [a-z]+)$")


# A member's documentation saying the thing it names by its name lies in what another member of the request names:
# "The branch must belong to the DB cluster that you specify in DBClusterIdentifier" (RDS's DeleteBranch), "Specify
# either the Amazon Resource Name (ARN) of the branch, or the name of the branch together with DBClusterIdentifier"
# (DescribeBranches), which says the member takes the thing's ARN too.
NAMED_WITHIN_RE = re.compile(r"(?:^|\. )(?:the (?P<thing>[a-z][a-z ]*?) must belong to the (?P<owner>[a-z][a-z ]*?) "
                             r"that you specify in (?P<within>[a-z0-9]+)|specify either the "
                             r"(?:amazon resource name \(arn\)|arn) of the (?P<named>[a-z][a-z ]*?), or the name of "
                             r"the (?P=named) together with (?P<with>[a-z0-9]+))\.")
# A member's documentation saying it names the thing an operation makes as it acts on another: "The DB cluster snapshot
# identifier of the new DB cluster snapshot created when SkipFinalSnapshot is disabled" (RDS's DeleteDBCluster).
NEW_ONE_RE = re.compile(r"^the (?P<thing>[a-z][a-z ]*?) identifier of the new (?P=thing) created when [a-z]+ is "
                        r"[a-z ]+$")


def with_named_within(resources: list[dict], operation: str, types: list[str], formats: dict[str, str],
                      models: dict[str, dict]) -> list[dict]:
    """The resources, and a type the action acts on that a member of the request names by its name within what another
    member names (`NAMED_WITHIN_RE`), a type a resource fills from that member, which the documentation names where it
    says what it is: its service finds it by the two members, and the member is read as its ARN too where its
    documentation says it is a name or an ARN of it (`_documented_name_or_arn`) or takes its ARN. RDS's DeleteBranch
    finds its `branch` by `DBClusterIdentifier` and `BranchName`, "The name or Amazon Resource Name (ARN) of the branch
    to delete. The branch must belong to the DB cluster that you specify in DBClusterIdentifier"; a branch's format
    holds no name to fill."""
    name = operation.split(":", 1)[1]
    kinds = [kind for kind in types if kind in formats]
    filling = {member: resource["type"] for resource in resources
               if resource.get("type") and not {"find", "when", "unless", "made"} & set(resource)
               for member in resource.get("fill", {}).values()}
    added: list[dict] = []
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        request = model["shapes"][spec["input"]["shape"]].get("members", {})
        spelled = {member.lower(): member for member in request}
        for member, shape in request.items():
            said = NAMED_WITHIN_RE.search(_lead_text(shape.get("documentation")))
            if said is None:
                continue
            within = spelled.get(said.group("within") or said.group("with"))
            thing = said.group("thing") or said.group("named")
            owner = filling.get(within)
            things = [kind for kind in kinds if _phrase_names(thing, kind, formats)]
            if len(things) != 1 or owner is None or within == member or said.group("owner") is not None \
                    and not _phrase_names(said.group("owner"), owner, formats):
                continue
            added.append({"type": things[0], "fill": {}, "find": [within, member]})
            either = _documented_name_or_arn(shape.get("documentation"))
            if said.group("named") or either and _phrase_names(either.replace("-", " "), things[0], formats):
                added.append({"types": things, "arn": member})
    return resources + [resource for at, resource in enumerate(added) if resource not in resources + added[:at]]


def with_new_one(resources: list[dict], operation: str, types: list[str], formats: dict[str, str],
                 models: dict[str, dict]) -> list[dict]:
    """The resources, and a type the action acts on that a member of the request names as the new one the operation
    makes as it acts on another (`NEW_ONE_RE`), filling its one variable, a name, from that member: RDS's
    DeleteDBCluster makes the `cluster-snapshot` its `FinalDBSnapshotIdentifier` names, "The DB cluster snapshot
    identifier of the new DB cluster snapshot created when SkipFinalSnapshot is disabled"."""
    name = operation.split(":", 1)[1]
    kinds = [kind for kind in types if kind in formats]
    added: list[dict] = []
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        for member, shape in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            said = NEW_ONE_RE.match(_lead(shape.get("documentation")))
            things = [kind for kind in kinds if said and _phrase_names(said.group("thing"), kind, formats)]
            if len(things) != 1:
                continue
            own = [variable for variable in VARIABLE_RE.findall(formats[things[0]])
                   if variable not in KNOWN_VARIABLES]
            if len(own) == 1 and kind_of(own[0]) == "name":
                added.append({"type": things[0], "fill": {own[0]: member}, "made": True})
    return resources + [resource for at, resource in enumerate(added) if resource not in resources + added[:at]]


def _phrase_names(phrase: str, kind: str, formats: dict[str, str]) -> bool:
    """Whether a phrase of a documentation names the type: its last words are the type's name or its format's leading
    resource word, a plural read as its singular. "db cluster snapshot" names a `cluster-snapshot`, "db cluster" a
    `cluster`."""
    word = RESOURCE_PART_RE.match(formats.get(kind, ""))
    targets = {stem(kind)} | ({stem(word.group(1))} if word else set())
    words = phrase.split()
    return any(stem("".join(words[start:])) in targets for start in range(len(words)))


def _named_by_words(thing: str, kinds: list[str], formats: dict[str, str]) -> list[str]:
    """The types of `kinds` whose format's own variable `thing` names: its words, a plural read as its singular, the
    variable's last words (`named_words`). "automated backups" names a `cluster-auto-backup`, whose format's
    `${DbClusterAutomatedBackupId}` ends with them, and no `cluster`, whose `${DbClusterInstanceName}` does not."""
    said = stem(thing.replace(" ", ""))
    found = []
    for kind in kinds:
        own = [variable for variable in VARIABLE_RE.findall(formats[kind]) if variable not in KNOWN_VARIABLES]
        words = named_words(own[0]) if len(own) == 1 else []
        if any("".join(words[start:]) == said for start in range(len(words))):
            found.append(kind)
    return found


def with_source_resource_ids(resources: list[dict], operation: str, types: list[str], formats: dict[str, str],
                             models: dict[str, dict]) -> list[dict]:
    """The resources, and the type the action acts on that botocore says a member of the request names by a resource
    ID, which its service finds it by: the type whose own variable names the thing (`_named_by_words`) the operation's
    documentation says it acts on by the member's value or by the thing's ARN (`USING_VALUE_RE`), which the member is
    then read as too, or that the member's documentation says it names by the resource ID of what the thing is of
    (`SOURCE_RESOURCE_ID_RE`). RDS's DeleteDBClusterAutomatedBackup finds its `cluster-auto-backup` by
    `DbClusterResourceId`, or reads that member as the backup's ARN; DescribeDBClusterAutomatedBackups finds it by the
    same member, "The resource ID of the DB cluster that is the source of the automated backup"."""
    name = operation.split(":", 1)[1]
    kinds = [kind for kind in types if kind in formats]
    added: list[dict] = []
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        request = model["shapes"][spec["input"]["shape"]].get("members", {})
        text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", spec.get("documentation") or "")).strip()
        said = USING_VALUE_RE.match(re.split(r"(?<=[A-Za-z0-9)])\.(?:\s|$)", text, maxsplit=1)[0])
        named = _named_by_words(said.group("thing"), kinds, formats) if said else []
        if len(named) == 1 and said.group("member") in request:
            added += [{"type": named[0], "fill": {}, "find": [said.group("member")]},
                      {"types": named, "arn": said.group("member")}]
        for member, shape in request.items():
            of = SOURCE_RESOURCE_ID_RE.match(_lead(shape.get("documentation")))
            named = _named_by_words(of.group("thing") or of.group("owned"), kinds, formats) if of else []
            if len(named) == 1:
                added.append({"type": named[0], "fill": {}, "find": [member]})
    return resources + [resource for at, resource in enumerate(added) if resource not in resources + added[:at]]


def arn_value_sentence(text: str) -> tuple[bool, str | None]:
    """Whether a member's documentation says its value is an Amazon Resource Name, of no thing it names, and the thing
    it says its value is the ARN of, word for word ("application" for "This value is an application ARN that has OAuth
    grants configured"); (False, None) where it says neither."""
    found = ARN_VALUE_RE.search(text)
    if found is None:
        return False, None
    return found.group("thing") is None, found.group("thing")


def documented_members(models: dict[str, dict], operation: str) -> dict[str, dict]:
    """The request's members holding a string or a list of strings, top-level, fields of a top-level structure and
    of a structure it holds, and those a launch takes from each structure of a top-level list overriding a thing's parameters
    (`overriding_fields`), each with its documentation's lead, without its service's own name
    (`_without_service_name`), its pattern and whether it is nested, by name or `Name.Field`."""
    found: dict[str, dict] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            shape = model["shapes"][member["shape"]]
            entries = [(name, member, shape)]
            launches = []
            if shape["type"] == "structure" and member.get("location") in BODY_LOCATIONS:
                entries += [(f"{name}.{field}", nested, model["shapes"][nested["shape"]])
                            for field, nested in shape.get("members", {}).items()]
                # And a field of a structure it holds naming a resource by its name or id, not its ARN: the
                # Capacity Reservation RunInstances' `CapacityReservationSpecification.CapacityReservationTarget
                # .CapacityReservationId` names, and those CreateFleet's `ReservedCapacityOptions
                # .CapacityReservationTarget.CapacityReservationIds` do.
                entries += [(f"{name}.{field}.{inner}", held, model["shapes"][held["shape"]])
                            for field, nested in shape.get("members", {}).items()
                            if model["shapes"][nested["shape"]]["type"] == "structure"
                            for inner, held in model["shapes"][nested["shape"]].get("members", {}).items()
                            if not re.search(r"arns?$", inner, re.IGNORECASE)]
                for field, nested in shape.get("members", {}).items():
                    launches += overriding_fields(model, f"{name}.{field}", model["shapes"][nested["shape"]])
                    launches += launches_instead(model, f"{name}.", shape, field)
            if member.get("location") in BODY_LOCATIONS:
                launches += overriding_fields(model, name, shape)
                launches += launches_instead(model, "", model["shapes"][spec["input"]["shape"]], name)
            launched = {path for path, _, _ in launches}
            for path, item, item_shape in entries + launches:
                strings = _strings(model, item_shape)
                if strings is None:
                    continue
                element = model["shapes"][item_shape["member"]["shape"]] if item_shape["type"] == "list" else item_shape
                lead = _without_service_name(_lead(item.get("documentation") or item_shape.get("documentation")), model)
                # A list inside a structure that structure holds names one resource for each of its values
                # (CreateFleet's reserved Capacity Reservations), and so does one inside a top-level structure
                # (ImportInstance's `LaunchSpecification.GroupIds`), unless it holds what the operation leaves out
                # (CreateSnapshots' `InstanceSpecification.ExcludeDataVolumeIds`) or ARNs, read apart from names and
                # ids.
                deep = path.count(".") == 2 and path not in launched
                one_down = path.count(".") == 1 and path not in launched and not names_left_out(path, lead) \
                    and not holds_arns(element, lead)
                if "." in path and strings and not deep and not one_down:
                    continue
                text = _lead_text(item.get("documentation") or item_shape.get("documentation"))
                arn_value, arn_value_of = arn_value_sentence(text)
                found.setdefault(path, {"path": path + strings, "nested": "." in path, "launch": path in launched,
                                        "deep": deep,
                                        "lead": lead,
                                        "text": text,
                                        "arnValue": arn_value,
                                        "arnValueOf": arn_value_of,
                                        "pattern": element.get("pattern") or ""})
    return found


# A list of structures documented as given instead of another, RequestSpotFleet's `LaunchSpecifications`: "If you
# specify LaunchSpecifications, you can't specify LaunchTemplateConfigs".
INSTEAD_OF_RE = r"\bif you specify {own}, you can(?:'|no)t specify {other}\b"


def launches_instead(model: dict, prefix: str, structure: dict, field: str) -> list[tuple[str, dict, dict]]:
    """The fields each launch takes from each structure of the list `field` of `structure`, under `prefix`, documented
    as given instead of a sibling list whose structures the request launches from (`overriding_fields`,
    `INSTEAD_OF_RE`):
    the fields of each structure (RequestSpotFleet's `SpotFleetRequestConfig.LaunchSpecifications[].ImageId`), of its
    structures (`.Placement.GroupName`) and of each structure each of its lists holds (`.SecurityGroups[].GroupId`),
    each with its botocore member and shape; none for any other list."""
    shapes = model["shapes"]
    members = structure.get("members", {})
    shape = shapes[members[field]["shape"]]
    element = shapes[shape["member"]["shape"]] if shape["type"] == "list" else None
    if element is None or element["type"] != "structure":
        return []
    text = _lead_text(members[field].get("documentation"))
    if not any(re.search(INSTEAD_OF_RE.format(own=re.escape(field.lower()), other=re.escape(other.lower())), text)
               and overriding_fields(model, prefix + other, shapes[ref["shape"]])
               for other, ref in members.items() if other != field):
        return []

    def leaves(path: str, inner: dict) -> list[tuple[str, dict, dict]]:
        return [(f"{path}.{name}", ref, shapes[ref["shape"]]) for name, ref in inner.get("members", {}).items()]

    found = leaves(f"{prefix}{field}[]", element)
    for name, ref in element.get("members", {}).items():
        inner = shapes[ref["shape"]]
        if inner["type"] == "structure":
            found += leaves(f"{prefix}{field}[].{name}", inner)
        elif inner["type"] == "list" and shapes[inner["member"]["shape"]]["type"] == "structure":
            found += leaves(f"{prefix}{field}[].{name}[]", shapes[inner["member"]["shape"]])
    return found


def overriding_fields(model: dict, name: str, shape: dict) -> list[tuple[str, dict, dict]]:
    """The fields of each structure of a top-level list whose structures name a thing and hold a list overriding its
    parameters (`OVERRIDES_RE`), each launch the request makes taking the thing's parameters but those an override
    gives: the fields of each of the structure's structures (`LaunchTemplateConfigs[].LaunchTemplateSpecification
    .LaunchTemplateId`), and of each structure the overriding list holds and of its structures
    (`LaunchTemplateConfigs[].Overrides[].SubnetId`, `LaunchTemplateConfigs[].Overrides[].Placement.GroupName`), each
    with its botocore member and shape; none for any other member."""
    shapes = model["shapes"]
    element = shapes[shape["member"]["shape"]] if shape["type"] == "list" else None
    if element is None or element["type"] != "structure":
        return []
    fields = element.get("members", {})
    if not any(OVERRIDES_RE.search(_lead_text(ref.get("documentation"))) for ref in fields.values()):
        return []

    def leaves(prefix: str, structure: dict) -> list[tuple[str, dict, dict]]:
        return [(f"{prefix}.{field}", ref, shapes[ref["shape"]]) for field, ref in structure.get("members", {}).items()]

    found: list[tuple[str, dict, dict]] = []
    for field, ref in fields.items():
        inner = shapes[ref["shape"]]
        overriding = OVERRIDES_RE.search(_lead_text(ref.get("documentation")))
        if overriding and inner["type"] == "list" and shapes[inner["member"]["shape"]]["type"] == "structure":
            override = shapes[inner["member"]["shape"]]
            found += leaves(f"{name}[].{field}[]", override)
            found += [leaf for nested, nested_ref in override.get("members", {}).items()
                      if shapes[nested_ref["shape"]]["type"] == "structure"
                      for leaf in leaves(f"{name}[].{field}[].{nested}", shapes[nested_ref["shape"]])]
        elif inner["type"] == "structure":
            found += leaves(f"{name}[].{field}", inner)
    return found


def _route_path(spec: dict) -> list[str]:
    """The segments of a REST operation's route, its query string left out."""
    return spec["http"]["requestUri"].split("?", 1)[0].strip("/").split("/")


def _path_members(model: dict, spec: dict) -> dict[str, str]:
    """The member a REST operation's request carries under each label of its path, by label."""
    return {member.get("locationName", name): name
            for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items()
            if member.get("location") == "uri"}


def uri_labels(models: dict[str, dict], operation: str) -> list[str]:
    """The members a REST request's path carries, in the order its path gives them."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "http" not in spec:
            continue
        by_label = _path_members(model, spec)
        return [by_label[label] for label in re.findall(r"\{(\w+)\+?}", spec["http"]["requestUri"]) if label in by_label]
    return []


def query_members(models: dict[str, dict], operation: str) -> list[str]:
    """The members a REST request's query string carries, in the order its model gives them."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "http" not in spec:
            continue
        return [name for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items()
                if member.get("location") == "querystring"]
    return []


def created_aliases(models: dict[str, dict]) -> dict[str, str]:
    """The id a create answers beside the ARN of another type, by their stems: `RunJobFlow` answers `JobFlowId` and
    `ClusterArn`, so a job flow's id is a cluster's."""
    aliases: dict[str, str] = {}
    for model in models.values():
        for name, spec in model["operations"].items():
            if not CREATING_RE.match(name) or "output" not in spec:
                continue
            subject = stem(CREATING_RE.sub("", name))
            answered = model["shapes"][spec["output"]["shape"]].get("members", {})
            ids = [m for m in answered if re.search(r"id$", m, re.IGNORECASE) and stem(m) and related(stem(m), subject)]
            arns = [m for m in answered if re.search(r"arn$", m, re.IGNORECASE) and stem(m) and not related(stem(m), subject)]
            if len(ids) == 1 and len(arns) == 1:
                aliases[stem(ids[0])] = stem(arns[0])
    return aliases


# A member botocore documents as one the service does not take: RequestSpotInstances' `LaunchSpecification
# .SecurityGroups`, "Not supported.", beside its `SecurityGroupIds`, and Kinesis's `StreamId`, "Not Implemented.
# Reserved for future use".
UNSUPPORTED_RE = re.compile(r"(?:not supported|not implemented|reserved for future use)\b")


def with_documented(operation: str, types: list[str], formats: dict[str, str], models: dict[str, dict],
                    resources: list[dict]) -> list[dict]:
    """The resources, completed from what botocore's shapes and documentation say each member names.

    - A member whose documentation's head noun is an ARN of a type the action acts on (or of whatever it acts on)
      holds one: Redshift's `ResourceName`, 'The Amazon Resource Name (ARN) to which you want to add the tag'; not
      one documented as a name, an id or a spelled form or that ARN ('The family and revision (family:revision) or
      full ARN of the task definition').
    - A type of two variables no member fills is found by its service (`find`) by the one member whose
      documentation spells it as its format does, `(family:revision)` for a task definition, each element of a list.
    - An ARN member whose pattern takes another service's ARNs (a role's, a bucket's, a key's, CUR's billing view),
      or whose documentation gives it as the ARN of another type of the service (a `CreateExport`'s
      `Export.ExportArn`, "for this export"), names none of the action's resources, unless named after one of them.
    - A type with one variable left to fill takes the one member that names it: a field of a top-level structure
      named for it (`Budget.BudgetName`, `pipeline.name`), a member whose documentation names the type and says it
      is a name or an id as the variable is ("The name of the pipeline to start"), an id a create answers beside the
      type's ARN (`JobFlowId`, beside `RunJobFlow`'s `ClusterArn`), or an account id member for an `AccountId`. One
      whose documentation names the type but is the other kind (a stream processor's name for its id variable) is
      found by the type's service by that member (`find`), the id open when it finds none; on a create, no
      documentation fills a variable of another or no kind.
    - A field of a structure named as a top-level member filling the same variable fills it only when that member
      is absent or null (Cloud Map's `DnsConfig.NamespaceId`).
    - A bare id of the type a non-create operation is about, which its action does not act on, names the types the
      action acts on through their service (`through`): a CodeBuild build id, its project.
    - A member documented as one its service does not take (`UNSUPPORTED_RE`) names nothing: RequestSpotInstances'
      `LaunchSpecification.SecurityGroups`, "Not supported.", leaves its `SecurityGroupIds` the one member read."""
    name = operation.split(":", 1)[1]
    made = stem(CREATING_RE.sub("", name)) if CREATING_RE.match(name) else None
    # A create makes a type of its namespace: `AddTags` makes no tag, `RegisterUser` a user.
    creating = made is not None and any(related(made, stem(kind)) or related(made, stem(word.group(1)))
                                        for kind in formats for word in [RESOURCE_PART_RE.match(formats[kind])] if word)
    facts = documented_members(models, name)
    accounts = account_members(models, name)
    aliases = created_aliases(models)
    kinds = [kind for kind in types if kind in formats]
    resources = [dict(resource) for resource in resources]
    held = {resource["arn"] for resource in resources if "arn" in resource}
    documented_arns = set()
    for path, fact in sorted(facts.items()):
        if fact["nested"] or fact["path"] in held or not kinds or re.search(r"arn(s|list)?$", path, re.IGNORECASE):
            continue
        if fact["arnValue"]:
            resources.insert(0, {"types": kinds, "arn": fact["path"]})
            documented_arns.add(fact["path"])
            continue
        named = [kind for kind in kinds if fact["arnValueOf"]
                 and doc_names("the name of the " + fact["arnValueOf"], kind, formats)]
        if named:
            resources.insert(0, {"types": named, "arn": fact["path"]})
            documented_arns.add(fact["path"])
            continue
        head, of = doc_head(fact["lead"])
        if re.search(r"(?:arns?|amazon resource names? \(arns?\))$", head) \
                and not re.search(r"(?:\b(?:name|id|identifier)s?|\)) or\b", head) and (
                (of is None and stem(path).startswith("resource"))
                or (of is not None and any(doc_names("the name of the " + part.strip(), kind, formats)
                                           for part in re.split(r",| or ", of) for kind in kinds))):
            resources.insert(0, {"types": kinds, "arn": fact["path"]})
            if " identifying " in fact["lead"]:
                documented_arns.add(fact["path"])
    # A member documented as an ARN cannot also fill a name variable of that same target.
    resources = [resource for resource in resources if not resource.get("fill")
                 or not set(resource["fill"].values()) <= documented_arns]
    services = {formats[kind].split(":")[2] for kind in kinds}
    def foreign(path: str) -> bool:
        fact = facts.get(path.removesuffix("[]"))
        service = PATTERN_SERVICE_RE.match(fact["pattern"]) if fact else None
        return service is not None and service.group(1) not in services
    # An ARN member its documentation gives as the ARN of another type of the service, one the action does not act
    # on, holds that resource's: a `CreateExport`'s `Export.ExportArn`, "the ARN for this export", is the export's.
    # A member named after a type the action acts on keeps it, its name saying more than a shared shape's
    # documentation (OpenSearch's `applicationArn`, documented as "the ARN of the domain").
    others = [kind for kind in formats if kind not in kinds]

    def of_another_type(path: str) -> bool:
        fact = facts.get(path.removesuffix("[]"))
        member = stem(path.removesuffix("[]").split(".")[-1])
        if member and any(related(member, stem(kind)) for kind in kinds):
            return False
        head, of = doc_head(fact["lead"]) if fact else ("", None)
        if of is None or not re.search(r"(?:arns?|amazon resource names? \(arns?\))$", head):
            return False
        parts = [re.sub(r"^(?:this|that|its) ", "", part.strip()) for part in re.split(r",| or ", of)]
        return not any(doc_names("the name of the " + part, kind, formats) for part in parts for kind in kinds) \
            and any(doc_names("the name of the " + part, kind, formats) for part in parts for kind in others)
    resources = [resource for resource in resources
                 if "arn" not in resource or not (foreign(resource["arn"]) or of_another_type(resource["arn"]))]
    used = {path.removesuffix("[]") for resource in resources for path in resource.get("fill", {}).values()}
    for kind in kinds:
        variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
        # A type an ARN member of the request already holds is named there (`UpdateAccelerator`'s `AcceleratorArn`,
        # whose `Name` is the new name).
        if any("arn" in resource and "." not in resource["arn"] and kind in resource["types"]
               and (stem(resource["arn"]) in ("", "resource") or related(stem(resource["arn"]), stem(kind)))
               for resource in resources):
            continue
        current = next((resource for resource in resources if resource.get("type") == kind
                        and not {"find", "when", "unless"} & set(resource)), None)
        opened = current is not None and current.get("fill") == {} and "made" not in current
        fill = dict(current["fill"]) if current else {}
        unfilled = [v for v in variables if v not in fill]
        # An optional id and name documented as mutually exclusive selectors name the same stored resource, the two
        # members of the request or fields of one structure of it, the one each element of a list holds included.
        # Keep the id path, and resolve the name only when that id is absent (EC2 launch templates): a create's too,
        # where the type is not the one it makes (RunInstances' `LaunchTemplate.LaunchTemplateName`).
        selecting = (not creating or not related(made, stem(kind))) and len(variables) == 1 \
            and kind_of(variables[0]) == "id"
        if selecting and not unfilled:
            resources += exclusive_name_find(models, name, kind, formats, facts, fill[variables[0]])
        if len(unfilled) != 1:
            continue
        variable = unfilled[0]
        kind_stem = stem(kind)
        candidates = []
        for path, fact in sorted(facts.items()):
            if path in used or re.search(r"arns?$", path, re.IGNORECASE) or UNSUPPORTED_RE.match(fact["lead"]) \
                    or any(resource.get("through") == fact["path"] for resource in resources):
                continue
            field = path.split(".")[-1]
            effective = stem(path.split(".")[0] if fact["nested"] and field.lower() in BARE else field)
            aliased = aliases.get(effective, effective)
            if fact["nested"]:
                # A field documented as naming another type the action acts on names that one, not a type whose
                # name only ends as the field's does: RunInstances' `Placement.GroupId`, "The ID of the placement
                # group that the instance is in", is no security group's.
                # One two structures deep names a resource the request uses, not the one it makes, by its own name,
                # not its structure's (Glue's `CatalogInput.FederatedCatalog.Identifier` is no Glue catalog's), and
                # is read against every type of the namespace: ImportInstance's `LaunchSpecification.Placement
                # .GroupId` is a placement group's, though ImportInstance acts on none.
                if fact["deep"] and (creating and related(made, kind_stem) or field.lower() in BARE
                                     or names_another_type(fact["lead"], kind, list(formats), formats)):
                    continue
                if aliased and (related(aliased, stem(variable)) or related(aliased, kind_stem)) \
                        and compatible(field, variable) and not names_another_type(fact["lead"], kind, kinds, formats):
                    candidates.append(("fill", fact["path"]))
                # A launch's field is a parameter of the launch, documented as a launch's own member is: a spot
                # fleet's `LaunchSpecifications[].KeyName`, "The name of the key pair", as RunInstances' `KeyName`.
                elif fact["launch"] and doc_names(fact["lead"], kind, formats) and compatible(field, variable):
                    candidates.append(("fill", fact["path"]))
            elif doc_names(fact["lead"], kind, formats):
                said = doc_kind(fact["lead"]) or kind_of(field)
                # "Identifier" can mean a name; an explicitly named member cannot fill a generated id.
                if kind_of(field) == "name" and re.search(r"\bidentifiers?$", doc_head(fact["lead"])[0]):
                    said = "name"
                if (compatible(said, variable) or (kind_of(variable) == "identifier" and not creating)) \
                        and not (creating and not kind_of(variable)) \
                        and not (creating and said != kind_of(variable) and kind_of(variable) != "identifier"):
                    candidates.append(("fill", fact["path"]))
                elif len(variables) == 1 and not fact["path"].endswith("[]"):
                    # A create asking for "A name for" its new resource does not select an existing id.
                    if creating and made == stem(kind) and fact["lead"].startswith("a name for "):
                        continue
                    candidates.append(("find", fact["path"]))
            elif aliased != effective and related(aliased, kind_stem) and compatible(field, variable):
                candidates.append(("fill", fact["path"]))
            elif variable == "AccountId" and path in accounts:
                candidates.append(("fill", fact["path"]))
        # Each launch's field named as the variable names a resource of the type the launch uses: a spot fleet's
        # subnet in each launch specification, in each of its network interfaces and in each template's override.
        exact = [path for how, path in candidates if how == "fill" and facts[path.removesuffix("[]")]["launch"]
                 and path.removesuffix("[]").split(".")[-1] == variable]
        if current is None and len(candidates) > 1 and len(exact) == len(candidates):
            for path in exact:
                resources.append({"type": kind, "fill": {variable: path}})
                if selecting:
                    resources += exclusive_name_find(models, name, kind, formats, facts, path)
            continue
        if len(candidates) != 1:
            continue
        how, path = candidates[0]
        if how == "find":
            if current is None or opened:
                resources = [resource for resource in resources if resource is not current]
                resources.append({"type": kind, "fill": {}, "find": [path]})
            continue
        fill[variable] = path
        if current is not None:
            current["fill"] = dict(sorted(fill.items()))
        else:
            resources.append({"type": kind, "fill": dict(sorted(fill.items()))})
        if selecting:
            resources += exclusive_name_find(models, name, kind, formats, facts, path)
    # A type of two variables is named by the one member whose documentation spells it as its format does, which its
    # service finds as its handler resolves it, each element of a list: ECS's `taskDefinition`, "The family and revision
    # (family:revision) or full ARN of the task definition to run", Batch's DeregisterJobDefinition `jobDefinition`,
    # "The name and revision (name:revision) or full Amazon Resource Name (ARN) of the job definition to deregister",
    # and its SubmitJob `jobDefinition`, "one of definition-name, definition-name:revision, or the Amazon Resource Name
    # (ARN) for the job definition, with or without the revision". Such a member names that type whole, not the type
    # of one variable its name alone names (Batch's job-definition, whose format the revision's extends: "the request
    # ARN includes the revision"); a member of another name filling the type keeps it.
    for kind in kinds:
        form = spelled(kind, formats[kind])
        if form is None:
            continue
        listed = re.compile(r"(?<![a-z0-9-])(?:[a-z0-9]+-)?" + re.escape(form[1:-1]).replace(":", r":(?:[a-z0-9]+-)?")
                            + r"(?![a-z0-9])")
        spelling = [fact["path"] for path, fact in sorted(facts.items())
                    if not fact["nested"] and (form in fact["lead"] or listed.search(fact.get("text", "")))]
        if len(spelling) != 1 or any(resource.get("type") == kind and (
                "find" in resource or set(resource.get("fill", {}).values()) - set(spelling))
                for resource in resources):
            continue
        base = formats[kind].rsplit(":", 1)[0]
        resources = [resource for resource in resources if resource.get("type") != kind and not (
            formats.get(resource.get("type", "")) == base and resource.get("fill")
            and set(resource["fill"].values()) <= set(spelling) and not {"when", "unless"} & set(resource))]
        resources.append({"type": kind, "fill": {}, "find": spelling})
    # A nested field filling a variable an optional top-level member of its name fills too is read when that member
    # is absent.
    optional = optional_members(models, name)
    for path, fact in sorted(facts.items()):
        field = path.split(".")[-1]
        if not fact["nested"] or field not in facts or facts[field]["nested"] or field not in optional \
                or re.search(r"arns?$", field, re.IGNORECASE):
            continue
        for resource in list(resources):
            if "fill" not in resource or {"when", "unless", "find"} & set(resource):
                continue
            filled = [v for v, p in resource["fill"].items() if p == facts[field]["path"]]
            if len(filled) == 1 and fact["path"] not in resource["fill"].values():
                fallback = {key: value for key, value in resource.items() if key != "fill"}
                fallback["fill"] = dict(resource["fill"], **{filled[0]: fact["path"]})
                fallback["when"] = {field: [None]}
                resource["unless"] = {field: [None]}
                resources.insert(resources.index(resource) + 1, fallback)
    # A type whose one variable is the reference's `ResourceId` placeholder, in a REST request, is found by its
    # service by the labels of its path up to the member named after it, and that member: a QuickSight user by its
    # account, namespace and name, a group a membership is in by its own, not the member's. A member holding its ARN
    # names it there, not by a name to find (an embed URL's `UserArn`).
    labels = uri_labels(models, name)
    for kind in kinds:
        if [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES] != ["ResourceId"] or not labels:
            continue
        if any(resource.get("type") == kind and resource.get("fill") for resource in resources):
            continue
        finding = [resource for resource in resources if resource.get("type") == kind and "find" in resource]
        named = [path for path, fact in facts.items() if not fact["nested"] and path not in labels
                 and stem(path) and related(stem(path), stem(kind)) and not path.endswith("[]")
                 and not re.search(r"arns?$", path, re.IGNORECASE)]
        member = finding[0]["find"][-1] if finding else (named[0] if len(named) == 1 else None)
        about_it = related(made, stem(kind)) if made is not None else related(stem(SUBJECT_RE.sub("", name)), stem(kind))
        if member is None or not (finding or about_it):
            continue
        resources = [resource for resource in resources if not (resource.get("type") == kind and "find" in resource)
                     and not (resource.get("type") == kind and resource.get("fill") == {})]
        # The labels before the member's own scope it; those after it name something inside it (a group's member).
        scope = labels[:labels.index(member)] if member in labels else labels
        resources.append({"type": kind, "fill": {}, "find": [label for label in scope if label != member] + [member]})
    # A type whose format ends in an id its service mints, which no member fills, in a REST request whose path labels
    # (or, with none, query string members) end in a member naming the type by its name, documented so or holding a
    # botocore shape named so (`TableName`, documented as "The table name."), is found by its service by those
    # members: an S3 Tables table by its table bucket's ARN, its namespace and its name, in
    # `/tables/{tableBucketARN}/{namespace}/{name}`. A member among them holding an ARN holds another type's, which
    # scopes this one; an optional member holding this type's own ARN names it instead when the request gives it
    # (`GetTable`'s `tableArn`).
    located = labels or query_members(models, name)
    held_shapes = member_shapes(models, name)
    for kind in kinds:
        variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
        if creating or len(variables) < 2 or kind_of(variables[-1]) != "id" or not located:
            continue
        if any(resource.get("type") == kind and "find" in resource for resource in resources):
            continue
        named = [member for member in located if member in facts and not facts[member]["nested"] and (
            (doc_kind(facts[member]["lead"]) == "name" and doc_names(facts[member]["lead"], kind, formats))
            or (kind_of(held_shapes.get(member, "")) == "name" and stem(held_shapes[member]) == stem(kind)))]
        if len(named) != 1:
            continue
        scope = located[:located.index(named[0]) + 1]
        own = [resource["arn"] for resource in resources if "arn" in resource and resource["arn"] not in scope
               and kind in resource["types"] and related(stem(resource["arn"]), stem(kind))]
        optional = optional_members(models, name)
        if own and not all(member in optional for member in own):
            continue
        resources = [resource for resource in resources if resource.get("type") != kind
                     and not ("arn" in resource and resource["arn"] in scope)]
        found = {"type": kind, "fill": {}, "find": scope}
        if own:
            found["when"] = {member: [None] for member in own}
        resources.append(found)
    # A type a `PRINCIPAL_SOURCES` page names by the principal whose ARN it includes is found by its service by the
    # path labels up to the member holding that ARN (an EKS access entry by its cluster's name and its
    # `principalArn`); the member holds the principal's ARN, not one of the type's. The variables the rules filled
    # from those labels stay filled for a request naming an entry its service holds none of (the cluster's name), so
    # a policy on one cluster's entries reaches the handler, which answers that the entry is not found.
    for entry in principal_entries(models, operation):
        kind, member = entry["type"], entry["member"]
        if creating or kind not in kinds or member not in labels:
            continue
        find = labels[:labels.index(member) + 1]
        fill = {variable: path for resource in resources if resource.get("type") == kind
                for variable, path in (resource.get("fill") or {}).items() if path in find}
        resources = [resource for resource in resources if resource.get("type") != kind
                     and resource.get("arn") != member]
        resources.append({"type": kind, "fill": fill, "find": find})
    # A `ResourceId` a non-create's request gives names whatever the action acts on, which its service finds it as
    # (an EMR cluster or Studio its tag calls name), and another member then scopes the call rather than names one.
    one = [kind for kind in kinds if len([v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]) == 1]
    if not creating and "ResourceId" in facts and len(one) >= 2 \
            and not any("arn" in resource or "find" in resource for resource in resources):
        resources = [resource for resource in resources if resource.get("type") not in one]
        resources.append({"types": one, "through": "ResourceId"})
    subject = stem(SUBJECT_RE.sub("", name))
    about = [kind for kind in formats if kind not in kinds and related(subject, stem(kind))]
    if about and kinds and not creating and not any(resource.get("type") in kinds and resource.get("fill")
                                                    for resource in resources):
        bare = [fact["path"] for path, fact in sorted(facts.items()) if not fact["nested"] and path.lower() in BARE]
        if len(bare) == 1:
            resources.append({"types": kinds, "through": bare[0]})
    return resources


def route_segments(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The members the operation's REST request carries as a path label, each with the literal segment its route puts
    before it: AppSync's `apiId` in `/v1/apis/{apiId}/datasources` follows `apis`."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "http" not in spec:
            continue
        segments = _route_path(spec)
        before = {match.group(1): segments[index - 1] for index, segment in enumerate(segments)
                  if index and "{" not in segments[index - 1] and (match := re.fullmatch(r"\{(\w+)\+?}", segment))}
        for label, name in _path_members(model, spec).items():
            if label in before:
                found[name] = before[label]
    return found


def spelled_variables(models: dict[str, dict], operation: str, formats: dict[str, str]) -> dict[str, str]:
    """The member filling each variable of an ARN format of the namespace whose resource path the operation's REST
    route spells out, segment for segment: a path of two words or more, each followed by one variable, each literal
    segment of the route the format's word or its plural, each label in a variable's place and of the variable's kind
    (`compatible`), the route adding only literal segments before or after. AppConfig's `GetConfiguration`,
    `/applications/{Application}/environments/{Environment}/configurations/{Configuration}`, spells the
    `configuration` type's `application/${ApplicationId}/environment/${EnvironmentId}/configuration/
    ${ConfigurationProfileId}`, so its `Configuration` fills `${ConfigurationProfileId}`. None for a variable two
    formats the route spells fill with different members."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "http" not in spec:
            continue
        segments = _route_path(spec)
        labelled = _path_members(model, spec)
        for arn_format in sorted(set(formats.values())):
            parts = arn_format.split(":", 5)
            template = [part for part in parts[5].split("/") if part] if len(parts) == 6 else []
            if len(template) < 4 or len(template) % 2 or not all(
                    ("$" not in word) and ONE_VARIABLE_SEGMENT_RE.fullmatch(variable)
                    for word, variable in zip(template[::2], template[1::2])):
                continue
            for start in range(len(segments) - len(template) + 1):
                if any(_route_label(segment) for segment in segments[:start] + segments[start + len(template):]):
                    continue
                pairs = _spelled_pairs(segments[start:start + len(template)], template, labelled)
                for variable, member in (pairs or {}).items():
                    found.setdefault(variable, set()).add(member)
    return {variable: next(iter(by)) for variable, by in sorted(found.items()) if len(by) == 1}


def _spelled_pairs(segments: list[str], template: list[str], labelled: dict[str, str]) -> dict[str, str] | None:
    """The member each label of a route's segments puts in a variable's place of a format's resource path, when the
    segments spell that path (`spelled_variables`); None when they do not."""
    pairs: dict[str, str] = {}
    for segment, part in zip(segments, template):
        label = _route_label(segment)
        variable = ONE_VARIABLE_SEGMENT_RE.fullmatch(part)
        if label is not None and variable is not None and label in labelled \
                and compatible(labelled[label], variable.group("variable")):
            pairs[variable.group("variable")] = labelled[label]
        elif label is not None or "$" in part or segment.lower() not in _spellings(part.lower()):
            return None
    return pairs or None


def routed_resource(models: dict[str, dict], operation: str, types: list[str],
                    formats: dict[str, str]) -> list[dict] | None:
    """The one of the action's types whose ARN format is the operation's REST route up to a trailing `/*`, literal for
    literal, each variable the label in its place of the same name, or None where no format is. Of several it is the
    one the route follows furthest: the reference gives Amplify Backend's `GetBackendAuth` the types `backend`,
    `/backend/${AppId}/*`, `auth`, `/backend/${AppId}/auth/*`, and `environment`, `/backend/${AppId}/environments/*`,
    and its route, `/backend/{appId}/auth/{backendEnvironmentName}/details`, is under the `auth` one alone."""
    found: dict[str, tuple[int, dict[str, str]]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "http" not in spec:
            continue
        segments = _route_path(spec)
        labelled = _path_members(model, spec)
        for kind in types:
            template = _format_path(formats.get(kind, "")) or []
            if len(template) < 2 or template[-1] != "*" or len(template) - 1 > len(segments):
                continue
            fill: dict[str, str] = {}
            for part, segment in zip(template[:-1], segments):
                variable = ONE_VARIABLE_SEGMENT_RE.fullmatch(part)
                member = labelled.get(_route_label(segment) or "")
                if variable is not None and member is not None and member.lower() == variable.group("variable").lower():
                    fill[variable.group("variable")] = member
                elif part != segment:
                    break
            else:
                found[kind] = (len(template), fill)
    furthest = max((length for length, _ in found.values()), default=0)
    kinds = [kind for kind, (length, _) in found.items() if length == furthest]
    return [{"type": kinds[0], "fill": found[kinds[0]][1]}] if len(kinds) == 1 else None


def _spellings(word: str) -> set[str]:
    """A format's literal word as a route may write it: itself, or its plural (`s`, `es`, or `ies` for a `y`)."""
    return {word, word + "s", word + "es"} | ({word[:-1] + "ies"} if word.endswith("y") else set())


def _aligned_label(variable: str, arn_format: str, eligible: dict[str, str],
                   routed: dict[str, str] | None) -> str | None:
    """The one path label that fills a variable its stem alone does not reach, its route putting before it the literal
    segment the type's ARN format puts before the variable, and its stem ending the variable's: AppSync's `apiId`,
    after `apis` in `/v1/apis/{apiId}`, fills `apis/${GraphQLAPIId}`, where `api` is too short a stem to match
    `graphqlapi` alone. The route's segment may qualify the format's with the variable's first word, the label then
    named as that qualified segment is: `sourceApiIdentifier`, after `sourceApis` in
    `/v1/sourceApis/{sourceApiIdentifier}/mergedApiAssociations/{associationId}`, fills
    `apis/${SourceGraphQLAPIId}/mergedApiAssociations/${Associationid}`."""
    segment = re.search(r"(?:^|[:/])([A-Za-z0-9_-]+)/\$\{" + re.escape(variable) + r"}", arn_format)
    if segment is None or not routed:
        return None
    word = segment.group(1)

    def aligns(member: str) -> bool:
        before = routed.get(member)
        if before is None or not stem(member):
            return False
        if before == word:
            return stem(variable).endswith(stem(member))
        qualifier = before[:-len(word)].lower() if before.lower().endswith(word.lower()) else ""
        return bool(qualifier) and stem(variable).startswith(qualifier) and stem(member) == stem(before) \
            and stem(variable).endswith(stem(word))
    aligned = [member for member in eligible if aligns(member)]
    return aligned[0] if len(aligned) == 1 else None


def path_labels(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The bare members (`BARE`) the operation's REST request carries as a path label after a segment naming
    something, each with that segment stemmed, a plural in `ies` read as its `y`: FIS's `id` in
    `/safetyLevers/{id}/state` is `safetylever`, Route 53's `Id` in `/trafficpolicies/{Id}/versions` is
    `trafficpolicy`."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "http" not in spec:
            continue
        segments = _route_path(spec)
        labelled = {match.group(1): stem(re.sub(r"ies$", "y", segments[index - 1]))
                    for index, segment in enumerate(segments) if index and "{" not in segments[index - 1]
                    and (match := re.fullmatch(r"\{(\w+)\+?}", segment))}
        for label, name in _path_members(model, spec).items():
            if name.lower() in BARE and label in labelled:
                found[name] = labelled[label]
    return found


def optional_members(models: dict[str, dict], operation: str) -> set[str]:
    """The top-level members of the operation's request that hold a string and that it may leave out."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        root = model["shapes"][spec["input"]["shape"]]
        required = set(root.get("required", []))
        for name, member in root.get("members", {}).items():
            if name not in required and model["shapes"][member["shape"]].get("type") == "string":
                found.add(name)
    return found


def exclusive_name_find(models: dict[str, dict], operation: str, kind: str, formats: dict[str, str],
                        facts: dict[str, dict], selector: str) -> list[dict]:
    """The type, found by its service by the one member documented as its name given instead of `selector`, the id
    filling it (`exclusive_siblings`), when the request leaves that id out; none where no one member is."""
    siblings = exclusive_siblings(models, operation, selector)
    names = [path for path, fact in facts.items()
             if path in siblings and not fact["path"].endswith("[]")
             and doc_kind(fact["lead"]) == "name" and doc_names(fact["lead"], kind, formats)]
    return [{"type": kind, "fill": {}, "find": names, "when": {selector: [None]}}] if len(names) == 1 else []


def exclusive_siblings(models: dict[str, dict], operation: str, selector: str) -> set[str]:
    """The members of the operation's request beside `selector`, an optional member holding a string, in the same
    structure, documented as given instead of it: "You must specify either the launch template ID or the launch
    template name, but not both", or naming it ("You must specify the `LaunchTemplateName` or the `LaunchTemplateId`,
    but not both"); by their paths as `selector` spells its own (`LaunchTemplateConfigs[].LaunchTemplateSpecification
    .LaunchTemplateName`). None where `selector` is required, or holds no string."""
    found: set[str] = set()
    steps = selector.split(".")
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        shapes = model["shapes"]
        structure = shapes[spec["input"]["shape"]]
        for step in steps[:-1]:
            ref = structure.get("members", {}).get(step.removesuffix("[]"))
            shape = shapes[ref["shape"]] if ref else {}
            if step.endswith("[]") and shape.get("type") == "list":
                shape = shapes[shape["member"]["shape"]]
            structure = shape
        field = steps[-1]
        members = structure.get("members", {})
        if field not in members or field in structure.get("required", []) \
                or shapes[members[field]["shape"]].get("type") != "string":
            continue
        prefix = ".".join(steps[:-1])
        for other, ref in members.items():
            text = _lead_text(ref.get("documentation"))
            if other != field and other not in structure.get("required", []) \
                    and shapes[ref["shape"]].get("type") == "string" and "but not both" in text \
                    and ("either" in text or field.lower() in text):
                found.add(f"{prefix}.{other}" if prefix else other)
    return found


def _reading(model: dict) -> str | None:
    """How a model's requests are read: "all" of their members, only the "located" ones, or None, not at all."""
    protocols = _protocols(model)
    if READ_PROTOCOLS & protocols:
        return "all"
    return "located" if LOCATED_ONLY_PROTOCOLS & protocols else None


def request_members(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The top-level members of the operation's request that hold a string (`Name`) or a list of
    strings (`Name[]`), by name, a label of its path holding an integer, which names what the path names as a string
    label does (AppConfig's `DeploymentNumber` in `.../deployments/{DeploymentNumber}`), and the ARN members one level
    inside one (`Name.FieldArn`, `Name[].FieldArn`), or two inside a structure (`Name.Field.FieldArn`, Glue's
    `CatalogInput.TargetRedshiftCatalog.CatalogArn`), by that path, as the vendored path reads them;
    empty for a request this file does not read."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        reading = _reading(model)
        if spec is None or "input" not in spec or reading is None:
            continue
        root = model["shapes"][spec["input"]["shape"]]
        for name, member in root.get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            if reading == "located" and member.get("location") in BODY_LOCATIONS:
                continue
            shape = model["shapes"][member["shape"]]
            if _strings(model, shape) is not None:
                found.setdefault(name, name + _strings(model, shape))
            elif _integer_label(model, member):
                found.setdefault(name, name)
            for path in _nested_arns(model, name, shape):
                found.setdefault(path.removesuffix("[]"), path)
    return found


def alias_members(models: dict[str, dict], operation: str) -> set[str]:
    """The top-level members of the operation's request whose botocore shape takes an alias of a resource as well as
    its ARN (Payment Cryptography's `KeyArnOrKeyAliasType`, `...:(key/...|alias/...)$|^alias/...`): its service
    resolves such a value to the resource the alias points at, so a member named for a type with a word before it
    (`IncomingKeyIdentifier`) names a resource of that type."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            if shape.get("type") == "string" and ALIAS_PATTERN_RE.search(shape.get("pattern") or ""):
                found.add(name)
    return found


def member_shapes(models: dict[str, dict], operation: str, elements: bool = False) -> dict[str, str]:
    """The botocore shape each top-level member of the operation's request holds, by member name, across the request's
    clients. With `elements`, a list's is the shape each of its elements holds: RunInstances' `SecurityGroups` holds
    `SecurityGroupName`s."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            listed = elements and shape["type"] == "list"
            found.setdefault(name, shape["member"]["shape"] if listed else member["shape"])
    return found


def enum_members(models: dict[str, dict], operation: str) -> dict[str, set[str]]:
    """The top-level string members of the operation's request that this file reads, with the values their enum
    lists; a member with no enum is left out."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        reading = _reading(model)
        if spec is None or "input" not in spec or reading is None:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            if reading == "located" and member.get("location") in BODY_LOCATIONS:
                continue
            values = model["shapes"][member["shape"]].get("enum")
            if values:
                found.setdefault(name, set()).update(values)
    return found


def picked_by_enum(operation: str, types: list[str], formats: dict[str, str], members: dict[str, str],
                   enums: dict[str, set[str]], models: dict[str, dict] | None = None, arn_members: set[str] | None = None,
                   labels: dict[str, str] | None = None) -> list[dict] | None:
    """The resources of a request a member of which picks the type: one whose enum lists two or more of the action's
    types, a value naming a type when it matches it ignoring case and hyphens (Route 53's tag calls name a
    `ResourceType` of `healthcheck` or `hostedzone`, SSM's a `Document` or a `ManagedInstance`), or when the word that
    sets those types' formats apart abbreviates it, its letters in order from the first (Elastic Load Balancing v2's
    `Type` of `application`, `network` or `gateway`, for `loadbalancer/app/`, `/net/` and `/gwy/`). A type is picked
    too by a request leaving the member out when its documentation gives that value as the default ("The default is
    application."). Each type is filled from the member naming whatever the action acts on (`ResourceId`), whatever
    kind of value the type's one variable is, or as the rule fills it; None when no member picks a type, or no member
    names the resource."""
    def abbreviates(word: str, value: str) -> bool:
        if len(word) < 3 or not value.lower().startswith(word[0]):
            return False
        rest = iter(value.lower())
        return all(letter in rest for letter in word)
    def word(kind: str) -> str | None:
        parts = _resource(formats[kind]).split("/")
        return parts[1] if len(parts) > 2 and "$" not in parts[1] else None
    for picker, values in sorted(enums.items()):
        picks: dict[str, list] = {}
        for kind in types:
            if kind not in formats:
                continue
            matched = [value for value in sorted(values) if _enum_key(value) == _enum_key(kind)]
            if not matched and word(kind):
                matched = [value for value in sorted(values) if abbreviates(word(kind), value)]
                matched = matched if len(matched) == 1 else []
            if matched:
                picks[kind] = matched
        if len(picks) < 2:
            continue
        default = _documented_default(models or {}, operation.split(":", 1)[1], picker)
        picked = []
        for kind, picked_values in picks.items():
            variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
            named = [member for member in members if member != picker and stem(member) == "resource"
                     and len(variables) == 1]
            if named:
                member = min(named, key=lambda m: (members[m].endswith("[]"), len(m), m))
                fill = {variables[0]: members[member]}
            else:
                own = [r_ for r_ in resources_for(operation, [kind], formats, members, arn_members, labels)
                       if r_.get("type") == kind and r_.get("fill")]
                if not own:
                    return None
                fill = own[0]["fill"]
            defaulted = default is not None and any(_enum_key(default) == _enum_key(v) for v in picked_values)
            when = list(picked_values) + ([None] if defaulted else [])
            picked.append({"type": kind, "fill": fill, "when": {picker: when}})
        return picked
    return None


def _enum_key(value: str) -> str:
    """An enum value or a resource type as the two are compared: lowercased, without hyphens."""
    return value.lower().replace("-", "")


def _documented_default(models: dict[str, dict], operation: str, member: str) -> str | None:
    """The value a member's documentation gives as its default: "The default is application." gives `application`."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        found = model["shapes"][spec["input"]["shape"]].get("members", {}).get(member)
        if found:
            match = re.search(r"the default is ([a-z0-9_-]+)", _lead_text(found.get("documentation")))
            if match:
                return match.group(1)
    return None


def _lead_text(documentation: str | None) -> str:
    return re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", documentation or "")).strip().lower()


def string_patterns(models: dict[str, dict], operation: str) -> dict[str, set[str | None]]:
    """Patterns of each top-level string member, including list elements, across the request's clients."""
    found: dict[str, set[str | None]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        reading = _reading(model)
        if spec is None or "input" not in spec or reading is None:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            if reading == "located" and member.get("location") in BODY_LOCATIONS:
                continue
            shape = model["shapes"][member["shape"]]
            if _strings(model, shape) is None:
                continue
            element = model["shapes"][shape["member"]["shape"]] if shape["type"] == "list" else shape
            found.setdefault(name, set()).add(element.get("pattern"))
    return found


def pattern_arn_members(patterns: dict[str, set[str | None]], types: list[str]) -> set[str]:
    """The members whose botocore pattern takes only an ARN (`string_patterns`) and that hold one: an identifier, a
    member named for whatever the action acts on (`Resource`, as CloudFront's tagging calls do), and one named as a
    type the action acts on, with no kind and not as an ARN (DetectModerationLabels' `ProjectVersion`, which "Expects
    the ProjectVersionArn as a value"); another such member names a resource of a type of its own. A member named as
    an ARN (`ClusterArn`) holds one by its name already."""
    named = {stem(kind) for kind in types}
    return {member for member, values in patterns.items()
            if (kind_of(member) == "identifier" or stem(member) in ("", "resource")
                or (not kind_of(member) and stem(member) in named
                    and not re.search(r"arn(s|list)?$", member, re.IGNORECASE)))
            and values and all(only_arn(value) for value in values)}



# A member's documentation saying, whole, that it is the ARN of a thing it names before the word: S3 Control's `Mrap`,
# "The Multi-Region Access Point ARN."
NAMED_ARN_RE = re.compile(r"(?:the )?(?P<thing>[a-z0-9][a-z0-9 -]*?) arn")


def documented_arn_members(models: dict[str, dict], operation: str, types: list[str],
                           formats: dict[str, str]) -> set[str]:
    """The top-level members of the operation's request, of a client whose requests are read (`_reading`), whose whole
    documentation is the ARN of a thing it names as a type the action acts on (`NAMED_ARN_RE`, `doc_names`): S3
    Control's `GetMultiRegionAccessPointRoutes`' `Mrap`, "The Multi-Region Access Point ARN.", whose pattern is none
    of an ARN's alone and whose name says no ARN."""
    found = set()
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) is None:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            text = _lead_text(member.get("documentation")).removesuffix(".")
            said = NAMED_ARN_RE.fullmatch(text)
            if said and any(doc_names(f"the name of the {said['thing']}", kind, formats)
                            for kind in types if kind in formats):
                found.add(name)
    return found

def only_arn(pattern: str | None) -> bool:
    """A required ARN prefix, with no top-level alternative that could instead name another value; a pattern one group
    encloses whole is read inside it (DetectModerationLabels' `ProjectVersion`, `(^arn:...$)`)."""
    if pattern and _enclosed(pattern):
        return only_arn(pattern[1:-1])
    if not pattern or not re.match(r"^\^?arn:", pattern):
        return False
    return not any(char == "|" and depth == 0 for _, char, depth in _group_depths(pattern))


def _enclosed(pattern: str) -> bool:
    """Whether the pattern is one group whole: its first `(` closes at its last character."""
    if not pattern.startswith("(") or not pattern.endswith(")"):
        return False
    closing = next((index for index, char, depth in _group_depths(pattern) if char == ")" and depth == 0), None)
    return closing == len(pattern) - 1


def _group_depths(pattern: str) -> Iterator[tuple[int, str, int]]:
    """Each character of a regular expression outside an escape and a character class, with its index and the depth
    of the groups it sits in once read: a `(` opens one and a `)` closes one."""
    depth = 0
    in_class = False
    escaped = False
    for index, char in enumerate(pattern):
        if escaped:
            escaped = False
        elif char == "\\":
            escaped = True
        elif in_class:
            in_class = char != "]"
        elif char == "[":
            in_class = True
        else:
            depth += (char == "(") - (char == ")")
            yield index, char, depth


def located_members(models: dict[str, dict], operation: str) -> tuple[dict[str, str], dict[str, dict[str, str]]]:
    """The members of a REST request that its path, its query or its headers carry, holding a string, by name, with
    where: `{Label}` for a label of its path, `?name` for a parameter of its query, `^Name` for a header. The reader
    lays them over the request's body under their names, so a resource reads them as it reads a member of the body.

    A member every client of the operation locates alike is in the first map; one its clients locate apart, or some
    locate and another's read body carries, is in the second, under each client locating it, whose vendored route tells
    a request's client (`locatedApart`: S3's CreateBucket carries its `Bucket` as `{Bucket}`, S3 Control's as
    `{name}`), an older API version of a client under `<client>@<apiVersion>`; a request of another client is read
    from its body. One located apart by a client whose routes are not vendored is refused, as no
    request would say where it is."""
    per_client: dict[str, dict[str, str]] = {}
    in_body: dict[str, set[str]] = {}
    for client, model in sorted(models.items()):
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        locating = bool(({"rest-json"} | LOCATED_ONLY_PROTOCOLS) & _protocols(model))
        found: dict[str, str] = {}
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            where = _located(member)
            if where is None and _reading(model) == "all" and member.get("location") in BODY_LOCATIONS:
                in_body.setdefault(name, set()).add(client)
            shape = model["shapes"][member["shape"]]
            if not locating or where is None or (_strings(model, shape) != "" and shape["type"] not in ("integer", "long")):
                continue
            found[name] = where
        if locating:
            per_client[client] = found
    shared: dict[str, str] = {}
    apart: dict[str, dict[str, str]] = {}
    for name in sorted({name for found in per_client.values() for name in found}):
        places = {client: found[name] for client, found in per_client.items() if name in found}
        if len(set(places.values())) == 1 and not in_body.get(name):
            shared[name] = next(iter(places.values()))
            continue
        unrouted = sorted(client for client in places if client_of(client) not in REST_CLIENTS)
        if unrouted:
            raise ValueError(f"{operation}'s {name} is located apart by {', '.join(sorted(places))}, and "
                             f"{', '.join(unrouted)} has no vendored routes to tell its requests apart")
        for client, where in places.items():
            apart.setdefault(client, {})[name] = where
    return shared, {client: dict(sorted(found.items())) for client, found in sorted(apart.items())}


def _located(member: dict) -> str | None:
    """Where a REST request carries a member outside its body, as `located_members` writes it; None for its body or
    the map of headers a prefix names (`headers`)."""
    if member.get("location") == "uri":
        return "{" + member.get("locationName", "") + "}"
    if member.get("location") == "querystring":
        return "?" + member.get("locationName", "")
    if member.get("location") == "header":
        return "^" + member.get("locationName", "")
    return None


def _strings(model: dict, shape: dict) -> str | None:
    """How a path reads a shape that holds a string (``) or a list of strings (`[]`); None for another."""
    if shape["type"] == "string":
        return ""
    if shape["type"] == "list" and model["shapes"][shape["member"]["shape"]]["type"] == "string":
        return "[]"
    return None


DOCUMENTED_ARN_RE = re.compile(r"^the (?:amazon resource name \(arn\)|arn) of (?:the|a|an) ")


def _documented_arn(member: dict, shape: dict) -> bool:
    """Whether a member's documentation says it holds an ARN: "The Amazon Resource Name (ARN) of the compute
    environment" (a Batch job queue's `computeEnvironmentOrder[].computeEnvironment`)."""
    return bool(DOCUMENTED_ARN_RE.match(_lead(member.get("documentation") or shape.get("documentation"))))


def _nested_arns(model: dict, name: str, shape: dict) -> list[str]:
    """The members ending in `Arn` or `Arns`, or documented as holding an ARN (`_documented_arn`), of a structure, or of
    a list's structures, holding a string or a list of strings, as `Name.Field` or `Name[].Field`, and those ending in
    `Arn` or `Arns` holding a string of a structure's structures, as `Name.Structure.Field` (MSK's
    `Provisioned.ConfigurationInfo.Arn`); and those ending in `Arn` or `Arns` of the structures of each value of a map,
    or of a structure inside them, as `Name{}.Field` or `Name{}.Structure.Field` (a QuickSight data set's
    `PhysicalTableMap{}.S3Source.DataSourceArn`)."""
    if shape["type"] == "map":
        value = model["shapes"][shape["value"]["shape"]]
        if value["type"] != "structure":
            return []
        found = []
        for field, member in value.get("members", {}).items():
            inner = model["shapes"][member["shape"]]
            if re.search(r"arns?$", field, re.IGNORECASE) and _strings(model, inner) == "":
                found.append(f"{name}{{}}.{field}")
            elif inner["type"] == "structure":
                found += [f"{name}{{}}.{field}.{sub}" for sub, nested in inner.get("members", {}).items()
                          if re.search(r"arns?$", sub, re.IGNORECASE) and _strings(model, model["shapes"][nested["shape"]]) == ""]
        return found
    element = model["shapes"][shape["member"]["shape"]] if shape["type"] == "list" else shape
    if element["type"] != "structure":
        return []
    prefix = name + ("[]." if shape["type"] == "list" else ".")
    found = [prefix + field + _strings(model, model["shapes"][member["shape"]])
             for field, member in element.get("members", {}).items()
             if (re.search(r"arns?$", field, re.IGNORECASE)
                 or _documented_arn(member, model["shapes"][member["shape"]]))
             and _strings(model, model["shapes"][member["shape"]]) is not None]
    if shape["type"] == "structure":
        for field, member in element.get("members", {}).items():
            inner = model["shapes"][member["shape"]]
            if inner["type"] == "structure":
                found += [f"{name}.{field}.{sub}" for sub, nested in inner.get("members", {}).items()
                          if re.search(r"arns?$", sub, re.IGNORECASE)
                          and _strings(model, model["shapes"][nested["shape"]]) == ""]
    return found


# ---------------------------------------------------------------------------------------------------------------------
# PRINCIPAL_SOURCES: a namespace's pages saying a resource type is named within its parent by the one principal whose
# ARN it includes, and which member of the type's data type holds that ARN: EKS's access entry, "An access entry
# includes the Amazon Resource Name (ARN) of one, and only one, existing IAM principal. An IAM principal can't be
# included in more than one access entry.", its `principalArn` "The ARN of the IAM principal for the access entry."
# (tools/aws/fetch_eks_access_entry_principals.py). Its file is written by its own script from those pages,
# unchanged, and the generator only reads it (`principal_entries`).
# ---------------------------------------------------------------------------------------------------------------------
PRINCIPAL_SOURCES = {"eks": fetch_eks_access_entry_principals.OUTPUT}
PRINCIPAL_FETCHERS = {"eks": fetch_eks_access_entry_principals}


# ---------------------------------------------------------------------------------------------------------------------
# VALUE_SOURCES: a namespace's pages giving the values of a variable of a resource type's ARN no member of a request
# names, beside a policy with the ARN they go in, and saying a caller has one or more of them, each its policies allow:
# Amazon MWAA's Airflow roles, "Specify the Admin, Op, User, Viewer or the Public role in {airflow-role}", of the
# `rbac-role` that CreateWebLoginToken and InvokeRestApi act on (tools/aws/fetch_mwaa_airflow_roles.py). Its file is
# written by its own script from those pages, unchanged, and the generator only reads it (`with_one_of`).
# ---------------------------------------------------------------------------------------------------------------------
VALUE_SOURCES = {"airflow": fetch_mwaa_airflow_roles.OUTPUT}
VALUE_FETCHERS = {"airflow": fetch_mwaa_airflow_roles}


def with_one_of(operation: str, action: str, resources: list[dict], types: list[str], formats: dict[str, str],
                models: dict[str, dict]) -> list[dict]:
    """The resources, and the one the namespace's `VALUE_SOURCES` give the action, checked on the ARN of each value its
    pages give and allowed where one of them is (`oneOf`): `{"type": "rbac-role", "fill": {"EnvironmentName": "Name"},
    "oneOf": {"RoleName": ["Admin", ...]}}`. The type is the action's whose format the policy's ARN has, the variable
    the one the placeholder stands at, and each other variable is filled by the member the rules read the namespace's
    type of that one variable from (an environment's `Name`)."""
    namespace = namespace_of(operation)
    source = VALUE_SOURCES.get(namespace)
    if source is None:
        return resources
    document = json.loads(source.read_text(encoding="utf-8"))
    entries = [entry for entry in document["entries"] if action in entry["actions"]]
    if not entries:
        return resources
    if not VALUE_FETCHERS[namespace].ONE_OR_MORE_RE.search(document["oneOrMore"]):
        raise ValueError(f"{operation}: the vendored sentence no longer gives a caller one or more of the values")
    rows = []
    for entry in entries:
        for kind in types:
            match = _format_pattern(formats[kind]).fullmatch(entry["resource"])
            own = {variable: value for variable, value in (match.groupdict() if match else {}).items()
                   if variable not in KNOWN_VARIABLES}
            held = [variable for variable, value in own.items() if value == entry["placeholder"]]
            if len(held) != 1:
                continue
            fill = {}
            for variable in own.keys() - set(held):
                named = [row["fill"] for other, arn_format in formats.items()
                         if set(VARIABLE_RE.findall(arn_format)) - KNOWN_VARIABLES == {variable}
                         for row in read_resources(operation, [other], formats, models)
                         if set(row) == {"type", "fill"} and set(row["fill"]) == {variable}]
                if len(named) != 1:
                    raise ValueError(f"{operation}: {len(named)} members name the {variable} of its {kind}, not one")
                fill.update(named[0])
            row = {"type": kind, "fill": dict(sorted(fill.items())), "oneOf": {held[0]: entry["values"]}}
            if row not in rows:
                rows.append(row)
    if len(rows) != 1 or any(rows[0]["type"] in _kinds(resource) for resource in resources):
        raise ValueError(f"{operation}: the vendored policies on {action} give {rows}, not one resource of a type its "
                         f"action acts on that nothing else names")
    return resources + rows


def principal_entries(models: dict[str, dict], operation: str) -> list[dict]:
    """The entries of the operation's namespace's `PRINCIPAL_SOURCES` whose member the request gives at its top level
    holding the shape botocore gives that member of the entry's data type."""
    namespace, name = operation.split(":", 1)
    source = PRINCIPAL_SOURCES.get(namespace)
    if source is None:
        return []
    request = _request_shapes(models, name)
    entries = []
    for entry in json.loads(source.read_text(encoding="utf-8"))["entries"]:
        if not PRINCIPAL_FETCHERS[namespace].ONE_PRINCIPAL_RE.search(entry["sentence"]):
            raise ValueError(f"{operation}: the vendored sentence no longer gives a resource one principal's ARN")
        held = {member["shape"] for model in models.values()
                for field, member in model["shapes"].get(entry["shape"], {}).get("members", {}).items()
                if field == entry["member"]}
        if not held:
            raise ValueError(f"{operation}: botocore's {entry['shape']} holds no {entry['member']}")
        if request.get(entry["member"]) in held:
            entries.append(entry)
    return entries


# The API reference explicitly identifies the owner of the queue named by GetQueueUrl.
OWNER_ACCOUNT_SOURCES = {"sqs": REPO_ROOT / "tools/aws/sources/sqs-owner-accounts.json"}
OWNER_ACCOUNT_FETCHERS = {"sqs": fetch_sqs_owner_accounts}


def owner_account_members(models: dict[str, dict], operation: str) -> set[str]:
    namespace, name = operation.split(":", 1)
    source = OWNER_ACCOUNT_SOURCES.get(namespace)
    if source is None:
        return set()
    members = set()
    for row in json.loads(source.read_text(encoding="utf-8"))["owners"]:
        if row["operation"] != name:
            continue
        parameter = row["parameter"]
        if not OWNER_ACCOUNT_FETCHERS[namespace].OWNER_RE.match(row["sentence"]):
            raise ValueError(f"{operation}: vendored sentence does not identify the queue owner")
        shape = _request_shapes(models, name).get(parameter)
        if shape is None or not any(model["shapes"].get(shape, {}).get("type") == "string"
                                    for model in models.values()):
            raise ValueError(f"{operation}: vendored owner parameter {parameter} is not a modeled string")
        members.add(parameter)
    return members


def account_members(models: dict[str, dict], operation: str) -> list[str]:
    """The top-level members of the operation's request whose shape is an account id, by name, carried in its body or
    where a REST request locates it, its path or its query (CodeArtifact's `domain-owner`); not one naming the
    account of another record of the service, by that record's shape name (CloudFormation's
    `StackInstanceAccount`, the account of a `StackInstance`, not of the stack set it belongs to)."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        account_names = {name for other in model["operations"].values() if "input" in other
                         for name, member in model["shapes"][other["input"]["shape"]].get("members", {}).items()
                         if (member.get("location") in BODY_LOCATIONS or _located(member) is not None)
                         and model["shapes"][member["shape"]].get("pattern") in ACCOUNT_ID_PATTERNS | {r"(\d{12})"}
                         and model["shapes"][member["shape"]]["type"] == "string"}
        request = model["shapes"][spec["input"]["shape"]].get("members", {})
        for name, member in request.items():
            shape = model["shapes"][member["shape"]]
            # An account id beside an ARN of the same name, Lambda's `SourceAccount` beside its `SourceArn`, is the
            # account of the resource that ARN names, not of one the request acts on.
            if name.endswith("Account") and name.removesuffix("Account") + "Arn" in request:
                continue
            qualifier = re.match(r"^(\w+?)Account(?:Id)?$", name[:1].upper() + name[1:])
            of_another = qualifier is not None \
                and model["shapes"].get(qualifier.group(1), {}).get("type") == "structure"
            if (member.get("location") in BODY_LOCATIONS or _located(member) is not None) and shape["type"] == "string" \
                    and not of_another \
                    and (shape.get("pattern") in ACCOUNT_ID_PATTERNS
                         or (name in account_names and not CREATING_RE.match(operation))):
                found.add(name)
    return sorted(found)


# A pattern that takes an ARN of a type before a name: `(arn:...:event-bus\/)?<name>`, the type's word captured.
NAME_OR_ARN_RE = re.compile(r"^\(arn:[^)]*:([A-Za-z][A-Za-z0-9-]*)\\?/\)\?")
# Documentation saying a member is a name or an ARN of a type: "The short name or full Amazon Resource Name (ARN) of
# the cluster", the type's phrase captured.
DOC_NAME_OR_ARN_RE = re.compile(r"^(?:the |a |an )?(?:short )?name or (?:the )?(?:full )?"
                                r"(?:arn|amazon resource name \(arn\)) ?(?:of |for )?(?:the |a |an )?(?P<phrase>.+)$")
# The same in the other order: "The Amazon Resource Name (ARN) or short name of the cluster".
DOC_ARN_OR_NAME_RE = re.compile(r"^(?:the |a |an )?(?:full )?(?:arn|amazon resource name \(arn\)) or (?:the )?(?:short )?"
                                r"name (?:of|for) (?:the |a |an )?(?P<phrase>.+)$")
# Or naming the type before them, anywhere in the documentation: "This can either be the cluster name or ARN".
DOC_TYPE_NAME_OR_ARN_RE = re.compile(r"\bthe (?P<phrase>[a-z][a-z -]*?) name or (?:the )?(?:full )?"
                                     r"(?:arn|amazon resource name \(arn\))\b")
# Or listing the two, the thing the member names leading its documentation: "The web function to retrieve. You can
# specify either of the following: The function name, for example my-function. The function ARN."
DOC_EITHER_NAME_OR_ARN_RE = re.compile(r"\byou can specify either of the following: (?:the )?[a-z][a-z -]*? name\b"
                                       r".*\bthe [a-z][a-z -]*? arn\b")
DOC_LEAD_THING_RE = re.compile(r"^(?:the |a |an )?(?P<phrase>[a-z][a-z -]*)")
# Or saying after the name it leads with that the member takes the ARN too: "The name of the table to describe. You can
# also provide the Amazon Resource Name (ARN) of the table in this parameter."
DOC_ALSO_ARN_RE = re.compile(r"\byou can also provide the (?:arn|amazon resource name \(arn\)) of (?:the |a |an )?"
                             r"(?P<phrase>[a-z][a-z -]*?) in this parameter\b")


def name_or_arn_members(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The top-level members of the operation's request whose shape's pattern takes an ARN before a name, by name,
    and the fields of each element of a list of structures whose shape's does, as `Name[].Field`, each with the
    resource type word of that ARN."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            shape = model["shapes"][member["shape"]]
            word = _name_or_arn(shape)
            if word:
                found.setdefault(name, word)
            element = model["shapes"][shape["member"]["shape"]] if shape["type"] == "list" else {}
            if element.get("type") == "structure":
                for field, nested in element.get("members", {}).items():
                    word = _name_or_arn(model["shapes"][nested["shape"]])
                    if word:
                        found.setdefault(f"{name}[].{field}", word)
    return found


def documented_name_or_arn_members(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The top-level string members of the operation's request whose documentation says it is a name or an ARN of a
    type ("The short name or full Amazon Resource Name (ARN) of the cluster"), by name, each with the resource type
    word of that ARN."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            body = member.get("location") in BODY_LOCATIONS
            word = _documented_name_or_arn(member.get("documentation"), located=not body) \
                if (body or _located(member) is not None) and model["shapes"][member["shape"]]["type"] == "string" \
                else None
            if word:
                found.setdefault(name, word)
    return found


def _documented_name_or_arn(documentation: str | None, located: bool = False) -> str | None:
    """The resource type word of the ARN a member's documentation says it holds instead of a name: `cluster` for "The
    short name or full Amazon Resource Name (ARN) of the cluster that hosts the service", or with its `of` left out
    ("(ARN)the cluster"), the two the other way round ("The Amazon Resource Name (ARN) or short name of the
    cluster"), the type before them ("This can either be the cluster name or ARN"), or the ARN given after the name
    ("You can also provide the Amazon Resource Name (ARN) of the table in this parameter"); for a member a REST request
    carries in its path or query, those, or the two listed after the thing the documentation leads with ("The web
    function to retrieve. You can specify either of the following: The function name ... The function ARN" names a
    `web-function`); None for any other."""
    lead = _lead(documentation)
    if located and DOC_EITHER_NAME_OR_ARN_RE.search(_lead_text(documentation)):
        match = DOC_LEAD_THING_RE.match(lead)
    else:
        match = DOC_NAME_OR_ARN_RE.match(lead) or DOC_ARN_OR_NAME_RE.match(lead) \
            or DOC_TYPE_NAME_OR_ARN_RE.search(_lead_text(documentation)) \
            or DOC_ALSO_ARN_RE.search(_lead_text(documentation))
    if not match:
        return None
    words = []
    for word in match.group("phrase").split():
        if word in DOC_STOP:
            break
        words.append(word)
    return "-".join(words) or None


def _name_or_arn(shape: dict) -> str | None:
    """The resource type word of the ARN a string shape's pattern takes before a name; None for another shape."""
    if shape["type"] != "string":
        return None
    pattern = shape.get("pattern") or ""
    match = NAME_OR_ARN_RE.match(pattern)
    if match:
        return match.group(1)
    alternative = re.fullmatch(r"\(arn:.*:([A-Za-z][A-Za-z0-9-]*)[:/](.+)\)\|(.+)", pattern)
    if alternative and alternative.group(2) == alternative.group(3):
        return alternative.group(1)
    return None


def named_by(word: str, formats: dict[str, str]) -> str | None:
    """The type whose ARN format's resource is the word and one variable (`event-bus/${EventBusName}`)."""
    found = [kind for kind, arn in formats.items()
             if re.fullmatch(r"arn:\$\{Partition}:[^:]*:[^:]*:[^:]*:" + re.escape(word) + r"[:/]\$\{\w+}", arn)]
    return found[0] if len(found) == 1 else None


def named_alone_by(word: str, variable: str, formats: dict[str, str]) -> str | None:
    """The one type whose ARN format's resource is a word and `variable` alone, the word leading the words of `word`:
    `table` (`table/${TableName}`) for a member filling `TableName` documented as "The name or Amazon Resource Name
    (ARN) of the table containing the vector index", whose phrase goes on past the type."""
    alone = re.compile(r"arn:\$\{Partition}:[^:]*:[^:]*:[^:]*:(?P<word>[\w-]+)[:/]\$\{" + re.escape(variable) + "}")
    found = [kind for kind, arn in formats.items()
             for match in [alone.fullmatch(arn)] if match and f"{word}-".startswith(match["word"] + "-")]
    return found[0] if len(found) == 1 else None


def with_arn_of(resources: list[dict], formats: dict[str, str], members: dict[str, str],
                documented: dict[str, str] | None = None) -> list[dict]:
    """The resources, each a type named by its variables reading a member that may give an ARN of a type instead of
    its name, as that type's one variable: one whose pattern takes it, or one whose documentation says so of another
    type than the resource's (an ECS service's `cluster`), an ARN of its own type naming it already. Documentation
    whose phrase names no type's word whole names the one type whose ARN is the variable the member fills alone and
    whose word leads the phrase (`named_alone_by`)."""
    found = []
    for resource in resources:
        read = {path.removesuffix("[]") for path in resource.get("fill", {}).values()} | set(resource.get("when", {})) \
            | set(resource.get("unless", {}))
        filled = {}
        for variable, path in resource.get("fill", {}).items():
            filled.setdefault(path.removesuffix("[]"), []).append(variable)
        arn_of = {member: named_by(members[member], formats) for member in sorted(read) if member in members}
        arn_of |= {member: kind for member in sorted(read) if member in (documented or {}) and member not in arn_of
                   for kind in [named_by(documented[member], formats) or (
                       named_alone_by(documented[member], filled[member][0], formats)
                       if len(filled.get(member, [])) == 1 else None)] if kind != resource.get("type")}
        arn_of = {member: kind for member, kind in arn_of.items() if kind is not None}
        found.append(dict(resource, arnOf={**resource.get("arnOf", {}), **arn_of})
                     if "fill" in resource and "default" not in resource and arn_of else resource)
    return found


def with_parent_ids(resources: list[dict], formats: dict[str, str], types: list[str],
                    members: dict[str, str]) -> list[dict]:
    """The resources, each a type named by its variables taking one no member fills from the ARN of another type the
    action acts on whose format is that variable alone, given by the one top-level ARN member named after that type:
    a permission set made in an instance, `permissionSet/${InstanceId}/${PermissionSetId}`, has the id of the
    instance the request's InstanceArn names, `instance/${InstanceId}`, and its own id open."""
    found = []
    for resource in resources:
        if "fill" not in resource or "find" in resource:
            found.append(resource)
            continue
        fill, arn_of = dict(resource["fill"]), dict(resource.get("arnOf", {}))
        for parent in types:
            variables = [v for v in VARIABLE_RE.findall(formats.get(parent, "")) if v not in KNOWN_VARIABLES]
            if parent == resource["type"] or len(variables) != 1 or variables[0] in fill \
                    or variables[0] not in VARIABLE_RE.findall(formats[resource["type"]]) \
                    or not ONE_VARIABLE_RE.match(_resource(formats[parent])):
                continue
            held = [member for member, path in members.items() if path == member and not re.search(r"[.\[]", member)
                    and re.search(r"arn$", member, re.IGNORECASE) and related(stem(member), stem(parent))]
            if len(held) == 1:
                fill[variables[0]] = held[0]
                arn_of[held[0]] = parent
        found.append(dict(resource, fill=dict(sorted(fill.items())), arnOf=arn_of) if fill != resource["fill"]
                     else resource)
    return found


def region_members(models: dict[str, dict], operation: str) -> list[str]:
    """The top-level string members of the operation's request named as a Region (`AuthorizedAwsRegion`), by name."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        found.update(name for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items()
                     if member.get("location") in BODY_LOCATIONS and re.search(r"region$", name, re.IGNORECASE)
                     and model["shapes"][member["shape"]]["type"] == "string")
    return sorted(found)


def with_account_variables(resources: list[dict], formats: dict[str, str], accounts: list[str],
                           regions: list[str]) -> list[dict]:
    """The resources, each a type named by its variables whose format names an account or a Region of its own beside
    the ARN's (Config's `aggregation-authorization/${AggregatorAccount}/${AggregatorRegion}`), taking that account
    from the request's one account id member and that Region from its one Region member; the ARN's own account then
    stays the caller's (`with_account`)."""
    found = []
    for resource in resources:
        if "fill" not in resource or "default" in resource:
            found.append(resource)
            continue
        fill = dict(resource["fill"])
        for variable in VARIABLE_RE.findall(formats.get(resource["type"], "")):
            if variable in fill:
                continue
            if variable != "Account" and variable.endswith("Account") and len(accounts) == 1:
                fill[variable] = accounts[0]
            elif variable != "Region" and variable.endswith("Region") and len(regions) == 1:
                fill[variable] = regions[0]
        found.append(dict(resource, fill=dict(sorted(fill.items()))) if fill != resource["fill"] else resource)
    return found


def with_account(resources: list[dict], formats: dict[str, str], accounts: list[str]) -> list[dict]:
    """The resources, each a type named by its variables taking its account from the request's one account id
    member, when it has exactly one and the type's format has an account, unless the resource applies only when that
    member is absent or the member fills one of the type's own variables, the account of something its ARN names."""
    if len(accounts) != 1:
        return resources
    return [dict(resource, account=accounts[0]) if "fill" in resource and "default" not in resource
            and "${Account}" in formats.get(resource["type"], "")
            and accounts[0] not in resource["fill"].values()
            and resource.get("when", {}).get(accounts[0]) != [None] else resource for resource in resources]


CHANGE_LIST_RE = re.compile(r"^(?P<base>.+?)(?:ToAdd|ToRemove)$")


def with_change_lists(resources: list[dict], types: list[str], formats: dict[str, str],
                      members: dict[str, str]) -> list[dict]:
    """The resources and, for each type the action acts on that no resource names yet and whose format has one
    variable of its own, one read from each list of the request named after the type with `ToAdd` or `ToRemove`
    (ElastiCache's ModifyUserGroup `UserIdsToAdd` and `UserIdsToRemove`), the resources the request adds or removes."""
    named = {kind for resource in resources for kind in _kinds(resource)}
    added = []
    for kind in types:
        if kind in named or kind not in formats:
            continue
        variables = [variable for variable in VARIABLE_RE.findall(formats[kind]) if variable not in KNOWN_VARIABLES]
        if len(variables) != 1:
            continue
        for member, path in sorted(members.items()):
            change = CHANGE_LIST_RE.match(member)
            if change and path.endswith("[]") and related(stem(change.group("base")), stem(kind)):
                added.append({"type": kind, "fill": {variables[0]: path}})
    return resources + added



def entry_identifiers(models: dict[str, dict], operation: str, types: list[str]) -> dict[str, str]:
    """By type, the bare `Identifier` or `Id` of the structure named after the type that each element of a top-level
    list of structures of the operation's request holds, as `List[].Structure.Identifier`: Marketplace's StartChangeSet
    names the entity each change acts on in `ChangeSet[].Entity.Identifier`. A type two such members name is left
    out."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        shapes = model["shapes"]
        for name, member in shapes[spec["input"]["shape"]].get("members", {}).items():
            listed = shapes[member["shape"]]
            if member.get("location") not in BODY_LOCATIONS or listed["type"] != "list":
                continue
            element = shapes[listed["member"]["shape"]]
            for field, ref in element.get("members", {}).items():
                inner = shapes[ref["shape"]]
                kinds = [kind for kind in types if stem(field) == stem(kind)]
                if inner["type"] != "structure" or len(kinds) != 1:
                    continue
                for bare in ("Identifier", "Id"):
                    nested = inner.get("members", {}).get(bare)
                    if nested is not None and shapes[nested["shape"]]["type"] == "string":
                        found.setdefault(kinds[0], set()).add(f"{name}[].{field}.{bare}")
    return {kind: next(iter(paths)) for kind, paths in sorted(found.items()) if len(paths) == 1}


def with_entry_identifiers(resources: list[dict], formats: dict[str, str], identifiers: dict[str, str]) -> list[dict]:
    """The resources, each of a type an element of a request's list names by the `Identifier` of a structure named
    after the type (`entry_identifiers`) filling the one variable of its format that is an id from it, where no member
    fills that variable yet; a type no resource names yet is named by it alone. StartChangeSet's entity, of
    `${Catalog}/${EntityType}/${ResourceId}`, is the one its catalog and each change's `Entity.Identifier` name. A type
    whose format has other than one id variable is left as it is."""
    found = list(resources)
    for kind, path in identifiers.items():
        ids = [variable for variable in VARIABLE_RE.findall(formats.get(kind, ""))
               if variable not in KNOWN_VARIABLES and kind_of(variable) == "id"]
        rows = [index for index, resource in enumerate(found) if resource.get("type") == kind and "fill" in resource]
        if len(ids) != 1 or any(ids[0] in found[index]["fill"] for index in rows):
            continue
        if not rows:
            found.append({"type": kind, "fill": {ids[0]: path}})
        for index in rows:
            found[index] = dict(found[index], fill={**found[index]["fill"], ids[0]: path})
    return found


def with_batch_entries(resources: list[dict], operation: str, action: str, types: list[str],
                       formats: dict[str, str], models: dict[str, dict]) -> list[dict]:
    """The resources of an operation checked as the action of another operation of its namespace
    (`regen_iam_authorized_actions` vendors the mapping: Marketplace's BatchDescribeEntities as
    `aws-marketplace:DescribeEntity`), where the rules read none from its request and each element of its one top-level
    list of structures holding every member the rules read that operation's resources from holds it under the same
    name: each element names what that operation's request names, by those members of it. BatchDescribeEntities'
    `EntityRequestList[].Catalog` and `EntityRequestList[].EntityId` name one entity each, as DescribeEntity's `Catalog`
    and `EntityId` name one. Only that operation's resources read from top-level members alone are taken. Refused for
    a resource whose variables two fields of an element fill, of a request of another protocol than JSON, whose
    elements the reader does not read one at a time."""
    if resources or action == operation or namespace_of(action) != namespace_of(operation):
        return resources
    single = action.split(":", 1)[1]
    if not any("input" in model["operations"].get(single, {}) for model in models.values()):
        return resources
    rows = [row for row in read_resources(action, types, formats, told_apart(models, single))
            if set(row) == {"type", "fill"} and row["fill"]
            and all(re.fullmatch(r"\w+", member) for member in row["fill"].values())]
    wanted = {member for row in rows for member in row["fill"].values()}
    if not wanted:
        return resources
    name = operation.split(":", 1)[1]
    lists: set[str] = set()
    protocols: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec:
            continue
        shapes = model["shapes"]
        for member, ref in shapes[spec["input"]["shape"]].get("members", {}).items():
            listed = shapes[ref["shape"]]
            if ref.get("location") not in BODY_LOCATIONS or listed["type"] != "list":
                continue
            fields = shapes[listed["member"]["shape"]].get("members", {})
            if all(field in fields and shapes[fields[field]["shape"]]["type"] == "string" for field in wanted):
                lists.add(member)
                protocols |= _protocols(model)
    if len(lists) != 1:
        return resources
    listed = next(iter(lists))
    if any(len(row["fill"]) > 1 for row in rows) and not protocols <= JSON_PROTOCOLS:
        raise ValueError(f"{operation}: each element of {listed} names a resource by several of its fields, which "
                         f"the reader reads one element at a time of a JSON request alone, not of "
                         f"{sorted(protocols - JSON_PROTOCOLS)}")
    return [{"type": row["type"], "fill": {variable: f"{listed}[].{member}"
                                           for variable, member in row["fill"].items()}} for row in rows]

def record_reached(models: dict[str, dict], operation: str, types: list[str]) -> dict[str, dict[str, list[str]]]:
    """Each top-level member of the request holding the id of one type the action acts on, named after the type, that
    the type's botocore record (a structure named after it) holds, with that type and the other types the action acts
    on the record names beside it, by an id field named after the type, or one of a structure it holds: Identity
    Store's `GroupMembership` holds its `MembershipId` beside the `GroupId` and the `MemberId.UserId` of the group and
    the user it links."""
    found: dict[str, dict[str, set[str]]] = {}
    for member, owner, kind, _field, _documentation in _record_fields(models, operation, types):
        found.setdefault(member, {}).setdefault(owner, set()).add(kind)
    return {member: {owner: sorted(kinds) for owner, kinds in sorted(by_owner.items())}
            for member, by_owner in sorted(found.items())}


def _record_fields(models: dict[str, dict], operation: str,
                  types: list[str]) -> list[tuple[str, str, str, str, str | None]]:
    """`record_reached`'s fields, each `(member, owner, kind, field, documentation)`: the record's own field naming the
    other type, itself or the structure holding the type's id, and that field's botocore documentation."""
    request = _request_shapes(models, operation)
    found: list[tuple[str, str, str, str, str | None]] = []
    for model in models.values():
        shapes = model["shapes"]
        for shape_name, shape in shapes.items():
            owners = [kind for kind in types if stem(shape_name) == stem(kind)]
            if shape.get("type") != "structure" or len(owners) != 1:
                continue
            fields = shape.get("members", {})
            for member in request:
                if member not in fields or kind_of(member) != "id" or not related(stem(member), stem(owners[0])) \
                        or shapes[fields[member]["shape"]].get("type") != "string":
                    continue
                for field, spec in fields.items():
                    held = shapes[spec["shape"]]
                    names = [field] if held.get("type") == "string" else [
                        inner for inner, inner_spec in held.get("members", {}).items()
                        if shapes[inner_spec["shape"]].get("type") == "string"] if held.get("type") == "structure" \
                        else []
                    for kind in sorted({kind for name in names if name != member and kind_of(name) == "id"
                                        for kind in types if kind != owners[0] and stem(name) == stem(kind)}):
                        link = (member, owners[0], kind, field, spec.get("documentation"))
                        if link not in found:
                            found.append(link)
    return found


def record_described(models: dict[str, dict], operation: str, resources: list[dict],
                     types: list[str]) -> list[dict]:
    """The resources, a type named through a member (`with_record_through`) whose record gives it in more than one of
    its fields taking `"described"`, the one field of them whose own words the operation's botocore documentation
    names: the words that field's documentation leads with past those every such field's leads with, "accepter vpc"
    of `AccepterVpcInfo` ("Information about the accepter VPC") beside "requester vpc" of `RequesterVpcInfo`, which
    AcceptVpcPeeringConnection's names alone ("you must accept the VPC peering connection in the Region of the accepter
    VPC"). Its service answers the resource that field of the record gives. A type the record gives in one field, or
    whose fields the documentation names none or more than one of, stays named through the member, by every field of
    the record naming it."""
    said = " ".join(_lead_text(model["operations"][operation].get("documentation"))
                    for model in models.values() if operation in model["operations"])
    fields: dict[tuple[str, str], dict[str, str | None]] = {}
    for member, _owner, kind, field, documentation in _record_fields(models, operation, types):
        fields.setdefault((member, kind), {})[field] = documentation
    result: list[dict] = []
    for resource in resources:
        if "through" not in resource or "described" in resource or "types" not in resource:
            result.append(resource)
            continue
        by_field: dict[str | None, list[str]] = {}
        for kind in resource["types"]:
            by_field.setdefault(_told_apart(fields.get((resource["through"], kind), {}), said), []).append(kind)
        result += [{**resource, "types": kinds} if field is None else {**resource, "types": kinds, "described": field}
                   for field, kinds in by_field.items()]
    return result


def _told_apart(fields: dict[str, str | None], said: str) -> str | None:
    """Of a record's fields giving one type, the one whose own words `said` names alone: the words its documentation
    leads with past those all of theirs lead with. None for a type one field gives, or where `said` names none of the
    fields' own words, or more than one."""
    if len(fields) < 2:
        return None
    leads = {field: _lead(documentation).split() for field, documentation in fields.items()}
    common = 0
    while all(len(words) > common for words in leads.values()) \
            and len({words[common] for words in leads.values()}) == 1:
        common += 1
    named = [field for field, words in leads.items()
             if words[common:] and re.search(rf"(?<![\w-]){re.escape(' '.join(words[common:]))}(?![\w-])", said)]
    return named[0] if len(named) == 1 else None


def with_record_through(resources: list[dict], formats: dict[str, str], reached: dict[str, dict[str, list[str]]],
                        required: set[str]) -> list[dict]:
    """The resources and, for each member filling the one variable of a type whose record names other types the action
    acts on (`record_reached`), those of them the action requires (`required_types`) that no resource names yet, named
    through that member: the reader asks the service for the ARNs of the resources the caller's record of that id
    names (the group and the user of the membership `DeleteGroupMembership`'s `MembershipId` names)."""
    named = {kind for resource in resources for kind in _kinds(resource)}
    added = []
    for member, by_owner in reached.items():
        for owner, kinds in by_owner.items():
            variables = [v for v in VARIABLE_RE.findall(formats.get(owner, "")) if v not in KNOWN_VARIABLES]
            filled = any(resource.get("type") == owner and resource.get("fill") == {variables[0]: member}
                         for resource in resources) if len(variables) == 1 else False
            left = [kind for kind in kinds if kind in required and kind not in named and kind in formats]
            if filled and left:
                added.append({"types": left, "through": member})
                named.update(left)
    return resources + added


def _key_paths(shapes: dict, shape_name: str, prefix: str, depth: int = 0) -> list[list[str]] | None:
    """The string paths of a request member a lookup reads, one list for each way the request may give it: a string's
    own path; each member of a union's apart, as the request gives one (Identity Store's `AlternateIdentifier`, an
    `ExternalId` or a `UniqueAttribute`); every member of another structure together; a document as itself. None for a
    list, a map or anything else."""
    shape = shapes[shape_name]
    if shape.get("type") == "string" or shape.get("document"):
        return [[prefix]]
    if shape.get("type") != "structure" or depth > 2:
        return None
    parts = []
    for name, spec in shape.get("members", {}).items():
        paths = _key_paths(shapes, spec["shape"], f"{prefix}.{name}", depth + 1)
        if paths is None:
            return None
        parts.append(paths)
    if shape.get("union"):
        return [path for paths in parts for path in paths]
    combined = [[]]
    for paths in parts:
        combined = [done + path for done in combined for path in paths]
    return combined


def lookup_keys(models: dict[str, dict], operation: str) -> dict[str, list[list[str]]]:
    """Each top-level id member of the operation's response that its request does not hold, which the operation looks
    up, with the paths of the request it is looked up by (`_key_paths`), one list for each way the request may give
    them: Identity Store's `GetGroupId` returns the `GroupId` of the group its `IdentityStoreId` and
    `AlternateIdentifier` name. None for a request holding a list or a map."""
    found: dict[str, list[list[str]]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "output" not in spec or _reading(model) != "all":
            continue
        shapes = model["shapes"]
        request = shapes[spec["input"]["shape"]].get("members", {})
        combined = [[]]
        for name, member in request.items():
            paths = _key_paths(shapes, member["shape"], name)
            if paths is None:
                return {}
            combined = [done + path for done in combined for path in paths]
        for name, member in shapes[spec["output"]["shape"]].get("members", {}).items():
            if name not in request and kind_of(name) == "id" and shapes[member["shape"]].get("type") == "string" \
                    and combined != [[]]:
                found.setdefault(name, combined)
    return found


def _string_id(name: str, ref: dict, shapes: dict) -> bool:
    """Whether the member `name`, of the shape `ref` refers to, holds an id as a string."""
    return kind_of(name) == "id" and shapes[ref["shape"]].get("type") == "string"


def _record_links(fields: dict, request: dict, shapes: dict, own: str) -> list[str]:
    """The string ids a record holds beside its own (`own`) that the request does not hold: what the record links."""
    return [name for name, ref in fields.items() if name not in request and name != own
            and _string_id(name, ref, shapes)]


def _found_by_one_member(found: dict[str, set[str]]) -> dict[str, list[list[str]]]:
    """Each id field `found` holds with the request members naming the records that hold it, looked up by that member
    alone where one member names them all; none where two do, the records not saying which one the field is."""
    return {name: [[next(iter(by))]] for name, by in sorted(found.items()) if len(by) == 1}


def record_lookup_keys(models: dict[str, dict], operation: str) -> dict[str, list[list[str]]]:
    """Each id field of a structure at the top of the operation's response that holds, by the same name, a string id
    member at the top of its request naming that structure, the record that member names, which the request does not
    hold, looked up by that member alone: EC2's `DisassociateIamInstanceProfile` answers the
    `IamInstanceProfileAssociation` its `AssociationId` names, which holds the `InstanceId` of the instance the
    association links. Not a record holding the request's id of another resource, the one a create makes
    (`CreateDelegateMacVolumeOwnershipTask`'s `MacModificationTask`, holding its `InstanceId`), and none for a field
    two such records hold."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or "output" not in spec or _reading(model) != "all":
            continue
        shapes = model["shapes"]
        request = shapes[spec["input"]["shape"]].get("members", {})
        for member in shapes[spec["output"]["shape"]].get("members", {}).values():
            fields = shapes[member["shape"]].get("members", {}) \
                if shapes[member["shape"]].get("type") == "structure" else {}
            named = [name for name, field in fields.items() if name in request
                     and related(stem(name), stem(member["shape"]))
                     and _string_id(name, field, shapes) and _string_id(name, request[name], shapes)]
            if len(named) != 1:
                continue
            for name in _record_links(fields, request, shapes, named[0]):
                found.setdefault(name, set()).add(named[0])
    return _found_by_one_member(found)


def prefixed_record_keys(models: dict[str, dict], operation: str) -> dict[str, list[list[str]]]:
    """Each id field of the record a string id member of the operation's request names by its bare name beside the id
    of the type the record is of, a structure named as that type and the member's name together that holds both
    (`<Prefix>Id` and `<Prefix><Base>Id` for the request's `<Prefix>Id` and `<Base>Id`), which the request does not
    hold, looked up by that member alone: EC2's `ReplaceNetworkAclAssociation` names its new network ACL by
    `NetworkAclId` and the association it replaces by `AssociationId`, the `NetworkAclAssociation` holding its
    `NetworkAclAssociationId` beside the `SubnetId` of the subnet it links. None for a field two such records hold."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        shapes = model["shapes"]
        request = shapes[spec["input"]["shape"]].get("members", {})
        ids = [name for name, ref in request.items() if name.endswith("Id") and _string_id(name, ref, shapes)]
        for member in ids:
            for prefix in {name.removesuffix("Id") for name in ids if name != member}:
                record = shapes.get(prefix + member.removesuffix("Id"), {})
                fields = record.get("members", {}) if record.get("type") == "structure" else {}
                if prefix + member not in fields or prefix + "Id" not in fields:
                    continue
                for name in _record_links(fields, request, shapes, prefix + member):
                    found.setdefault(name, set()).add(member)
    return _found_by_one_member(found)


# A request or response member holding a token, not a page's: `ConfigurationToken`, not `NextToken`.
TOKEN_RE = re.compile(r"(?<!Next)Token$")


def _with_answered(resources: list[dict], operation: str, types: list[str], models: dict[str, dict],
                   answers: Callable[[str, str, str], bool], carries: Callable[[str], bool]) -> list[dict]:
    """The resources, or, for an operation whose request names none of the types its action acts on, those types
    named through the one required string member of its request that `carries` one, of a shape another operation of
    its service `answers` at the top of its response."""
    if resources or not types:
        return resources
    name = operation.split(":", 1)[1]
    found = []
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec:
            continue
        shapes = model["shapes"]
        request = shapes[spec["input"]["shape"]]
        answered = [(other, member, ref["shape"]) for other, other_spec in model["operations"].items()
                    if other != name and "output" in other_spec
                    for member, ref in shapes[other_spec["output"]["shape"]].get("members", {}).items()]
        found += [member for member, ref in request.get("members", {}).items()
                  if member in request.get("required", []) and carries(member)
                  and shapes[ref["shape"]].get("type") == "string"
                  and any(shape == ref["shape"] and answers(other, answer, member)
                          for other, answer, shape in answered)]
    found = sorted(set(found))
    return [{"types": sorted(types), "through": found[0]}] if len(found) == 1 else resources


def with_answered_token(resources: list[dict], operation: str, types: list[str],
                        models: dict[str, dict]) -> list[dict]:
    """The resources, or, for an operation whose request names none of the types its action acts on, those types
    named through the one required token of its request, a string member named `...Token` but no page's `NextToken`,
    whose botocore shape a create of its service answers at the top of its response as a token too, the record that
    create made: the reader asks the service for the resources the caller's record of that token names. AppConfig Data's `GetLatestConfiguration` sends the `ConfigurationToken` its
    `StartConfigurationSession` answers as `InitialConfigurationToken`, a `Token`, for the session it started on a
    configuration."""
    return _with_answered(resources, operation, types, models,
                          lambda other, answer, member: bool(CREATING_RE.match(other) and TOKEN_RE.search(answer)),
                          lambda member: bool(TOKEN_RE.search(member)))


def with_answered_iterator(resources: list[dict], operation: str, types: list[str],
                           models: dict[str, dict]) -> list[dict]:
    """The resources, or, for an operation whose request names none of the types its action acts on, those types
    named through the one required string member named `...Iterator` that another operation of its service answers
    at the top of its response under the same name and shape: the reader asks the service for the resource the
    iterator reads. DynamoDB Streams' `GetRecords` sends the `ShardIterator` its `GetShardIterator` answers. A type
    the request may name by an ARN it leaves out (`with_absent_arn`) is then the iterator's, not one its service has a
    default of, and is the iterator's beside an ARN the request gives too, which need not be of the one it reads:
    Kinesis's `GetRecords` reads the stream of its `ShardIterator` whatever its `StreamARN` names."""
    absent = [resource for resource in resources if resource.get("default")]
    kinds = [resource["type"] for resource in absent]
    read = _with_answered([] if absent else resources, operation, kinds or types, models,
                          lambda other, answer, member: answer == member,
                          lambda member: member.endswith("Iterator"))
    if not absent or not read:
        return resources if absent else read
    return [{"types": [resource["type"]], "through": read[0]["through"]}
            if resource.get("default") else resource for resource in resources]


def with_lookup_find(resources: list[dict], types: list[str], formats: dict[str, str],
                     keys: dict[str, list[list[str]]], required: set[str], operation: str | None = None) -> list[dict]:
    """The resources and, for each type the action requires (`required_types`) that no resource names yet whose format
    has one variable of its own the operation looks up (`lookup_keys`, `record_lookup_keys`, `prefixed_record_keys`),
    that type found by the members the request looks it up by, once for each way it may give them:
    `GetGroupMembershipId` finds the membership of its `GroupId` and `MemberId.UserId` in its `IdentityStoreId`. A row
    the operation's passed role is read into, which `without_passed_roles` drops, names no type: EC2's
    `ReplaceIamInstanceProfileAssociation` `IamInstanceProfile.Arn`, the profile passed, is no `instance`."""
    named = {kind for resource in (without_passed_roles(resources, operation) if operation else resources)
             for kind in _kinds(resource)}
    added = []
    for kind in types:
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        if kind not in required or kind in named or len(variables) != 1 or variables[0] not in keys:
            continue
        added.extend({"type": kind, "fill": {}, "find": paths} for paths in keys[variables[0]])
    return resources + added


def with_type_named_members(resources: list[dict], types: list[str], formats: dict[str, str],
                            members: dict[str, str], subject: str | None = None) -> list[dict]:
    """The resources, a type of one variable of its own read from the one top-level member of the request that names
    that variable: named after the type and ending in the variable's name (MemoryDB's `MultiRegionClusterName`, of its
    `multiregioncluster`, `multiregioncluster/${ClusterName}`), or, for the type the operation is about (`subject`,
    its name past the verb), a name or id with a word of its own that the variable's name ends in (SageMaker's
    `JobName`, of `DescribeInferenceRecommendationsJob`'s `${InferenceRecommendationsJobName}`). It is read where no
    resource names the type yet (DeleteCluster's `ClusterName`, of its `cluster`), where a resource leaves its id open
    (CreateInferenceRecommendationsJob's job), and instead of a member named after something else where one fills it
    (CreateCluster's `ClusterName`, the new regional cluster, which the multi-Region cluster's `${ClusterName}` would
    otherwise take). Where another type the action acts on has a variable of that name, the member names this type only
    when that one has a member named after it too: SSM's `InstanceId` may name an `instance` or a `managed-instance`,
    and names neither alone."""
    named_kinds = {kind for resource in resources for kind in _kinds(resource)}
    found = [dict(resource) for resource in resources]

    def own_members(kind: str, variable: str) -> list[str]:
        return [member for member, path in members.items() if path == member
                and ((stem(member) == stem(kind) and member.endswith(variable))
                     or (subject == stem(kind) and stem(member) and kind_of(member) in ("name", "id")
                         and member != variable and variable.endswith(member)))]

    for kind in types:
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        if len(variables) != 1:
            continue
        variable = variables[0]
        own = own_members(kind, variable)
        sharing = [other for other in types if other != kind
                   and variable in VARIABLE_RE.findall(formats.get(other, ""))]
        if len(own) != 1 or any(len(own_members(other, variable)) != 1 for other in sharing):
            continue
        if kind not in named_kinds:
            found.append({"type": kind, "fill": {variable: own[0]}})
            continue
        for resource in found:
            fill = resource.get("fill")
            if resource.get("type") != kind or fill is None or {"find", "when", "unless", "default"} & set(resource):
                continue
            if fill == {} or (list(fill) == [variable] and fill[variable] != own[0] and "." not in fill[variable]
                              and stem(fill[variable].removesuffix("[]")) != stem(kind)):
                resource["fill"] = {variable: own[0]}
    return found


def structure_name_fields(models: dict[str, dict], operation: str, types: list[str]) -> dict[str, str]:
    """By type, the `name` field of the operation's request's top-level structure member named after the type
    (PutConfigurationRecorder's `ConfigurationRecorder.name`), the name the structure gives the resource; a type with
    no such structure, or two, is left out."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            if member.get("location") not in BODY_LOCATIONS or shape["type"] != "structure":
                continue
            fields = [field for field, inner in shape.get("members", {}).items()
                      if field.lower() == "name" and model["shapes"][inner["shape"]]["type"] == "string"]
            for kind in types:
                if stem(name) == stem(kind) and len(fields) == 1:
                    found.setdefault(kind, set()).add(f"{name}.{fields[0]}")
    return {kind: next(iter(paths)) for kind, paths in sorted(found.items()) if len(paths) == 1}


def with_structure_names(resources: list[dict], formats: dict[str, str], names: dict[str, str]) -> list[dict]:
    """The resources of a type the request names but fills no variable of, whose format has one variable that is a
    name (`configuration-recorder/${RecorderName}/${RecorderId}`), taking it from the request's structure named after
    the type."""
    found = []
    for resource in resources:
        kind = resource.get("type")
        variables = [variable for variable in VARIABLE_RE.findall(formats.get(kind, "")) if variable.endswith("Name")
                     and variable not in KNOWN_VARIABLES] if isinstance(kind, str) else []
        if "fill" in resource and not resource["fill"] and kind in names and len(variables) == 1:
            found.append(dict(resource, fill={variables[0]: names[kind]}))
        else:
            found.append(resource)
    return found


def nested_type_selectors(models: dict[str, dict], operation: str, types: list[str]) -> dict[str, dict[str, str]]:
    """By type, the members selecting it in a structure named after the type that a top-level structure of the
    operation's request holds, the one ending `Name` and the one ending `Arn` named after the type too, each by its
    kind: SES v2 `SendEmail` names its template in `Content.Template.TemplateName` or `Content.Template.TemplateArn`.
    A type two such structures name is left out."""
    found: dict[str, set[tuple[str, str]]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            if member.get("location") not in BODY_LOCATIONS or shape["type"] != "structure":
                continue
            for field, ref in shape.get("members", {}).items():
                inner = model["shapes"][ref["shape"]]
                kinds = [kind for kind in types if stem(field) == stem(kind)]
                if inner["type"] != "structure" or len(kinds) != 1:
                    continue
                selectors = tuple(sorted((suffix, f"{name}.{field}.{sub}")
                                         for sub, nested in inner.get("members", {}).items()
                                         for suffix in ("Name", "Arn")
                                         if sub == field + suffix
                                         and model["shapes"][nested["shape"]]["type"] == "string"))
                if selectors:
                    found.setdefault(kinds[0], set()).add(selectors)
    return {kind: dict(next(iter(paths))) for kind, paths in sorted(found.items()) if len(paths) == 1}


def with_nested_type_selectors(resources: list[dict], types: list[str], formats: dict[str, str],
                               selectors: dict[str, dict[str, str]]) -> list[dict]:
    """The resources, and each type `nested_type_selectors` finds selected in a nested structure: its ARN from the
    member ending `Arn`, and its format's one name variable filled from the member ending `Name`."""
    found = list(resources)
    for kind, paths in selectors.items():
        variables = [variable for variable in VARIABLE_RE.findall(formats.get(kind, "")) if variable.endswith("Name")
                     and variable not in KNOWN_VARIABLES]
        entries = []
        if "Arn" in paths:
            entries.append({"types": types, "arn": paths["Arn"]})
        if "Name" in paths and len(variables) == 1:
            entries.append({"type": kind, "fill": {variables[0]: paths["Name"]}})
        found += [entry for entry in entries if entry not in found]
    return found


def structure_account_members(models: dict[str, dict], operation: str, types: list[str]) -> dict[str, str]:
    """The top-level members of the operation's request whose name ends in `Account`, by the type whose botocore
    structure (the one named after the type, `Snapshot` for `snapshot`) has a member of that same name; a type
    whose structure has two of them, or none, is left out."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        accounts = [name for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items()
                    if member.get("location") in BODY_LOCATIONS and re.search(r"account$", name, re.IGNORECASE)
                    and model["shapes"][member["shape"]]["type"] == "string"]
        if not accounts:
            continue
        for kind in types:
            structures = [shape for name, shape in model["shapes"].items()
                          if shape.get("type") == "structure" and stem(name) == stem(kind)]
            for shape in structures:
                found.setdefault(kind, set()).update(name for name in accounts if name in shape.get("members", {}))
    return {kind: next(iter(names)) for kind, names in sorted(found.items()) if len(names) == 1}


@functools.lru_cache(maxsize=None)
def _catalog_source(path: str) -> dict:
    return json.loads(Path(path).read_text(encoding="utf-8"))


def catalog_reading(namespace: str, formats: dict[str, str], models: dict[str, dict]) -> dict | None:
    """How the namespace's requests name the catalog a resource is in, from its catalog source (`CATALOG_SOURCES`): the
    shape of the member of botocore's request the AWS CLI's commands pass a catalog ID to (`catalog_id_members`), the
    variable a nested catalog's path goes before and the types it does in (`catalog_placement`), and the types an
    account alone names; none for a namespace granted no source. Commands passing it to members of two shapes are
    refused."""
    path = CATALOG_SOURCES.get(namespace)
    if path is None:
        return None
    source = _catalog_source(str(path))
    operations = sorted({operation for model in models.values() for operation in model["operations"]})
    named = catalog_id_members(source, operations, lambda operation: _request_shapes(models, operation), path.name)
    shapes = {_request_shapes(models, operation)[member] for operation, member in named.items()}
    if len(shapes) != 1:
        raise ValueError(f"{path.name} passes a catalog ID to members of the shapes {sorted(shapes)}, not one")
    variable, nested, accounts = catalog_placement(tuple(row["example"] for row in source["arns"]),
                                                   tuple(sorted(formats.items())), path.name)
    return {"shape": shapes.pop(), "variable": variable, "nested": nested, "accounts": accounts}


def _catalog_pattern(written: str, nested: str | None = None, under: str = "") -> re.Pattern:
    """A format as a pattern of the ARNs it gives: its partition, Region and account each anything but a colon, and
    its own variables anything, or, with `nested`, that variable `under` a path and a name after it and each other one
    a name, which holds no slash."""
    parts = []
    for piece in re.split(r"(\$\{\w+})", written):
        variable = VARIABLE_RE.fullmatch(piece)
        if variable is None:
            parts.append(re.escape(piece))
        elif variable.group(1) in KNOWN_VARIABLES:
            parts.append("[^:]+")
        elif nested is None:
            parts.append("(.+)")
        else:
            parts.append(re.escape(under) + "/[^/]+" if variable.group(1) == nested else "[^/]+")
    return re.compile("".join(parts))


@functools.lru_cache(maxsize=None)
def catalog_placement(examples: tuple[str, ...], formats: tuple, where: str) -> tuple[str, tuple[str, ...],
                                                                                    tuple[str, ...]]:
    """Where a nested catalog's path goes in the namespace's ARNs, from the source's examples: the variable an example
    of a resource of one type has the path of a catalog before, which another example gives as the ARN of a type of
    one variable, that variable the path (`catalog/<path>`, and `database/<path>/<db>`, `table/<path>/<db>/<t>`); the
    types of those examples; and the types of no variable of their own an example gives the ARN of, which an account
    alone names. A catalog of the type it is under is no resource under it, and a type whose resources an example puts
    under another's holds no catalog (a database's `nscatalog/dbcatalog/schemadb` is no catalog's path). Examples
    placing paths before more than one variable, or none, are refused."""
    kinds = dict(formats)
    own = {kind: [name for name in VARIABLE_RE.findall(written) if name not in KNOWN_VARIABLES]
           for kind, written in kinds.items()}
    catalogs = {(kind, matched.group(1)) for kind, written in kinds.items() if len(own[kind]) == 1
                for example in examples for matched in [_catalog_pattern(written).fullmatch(example)] if matched}
    while True:
        placed = {(kind, variable) for catalog, under in catalogs for kind, written in kinds.items()
                  if kind != catalog for variable in own[kind] for example in examples
                  if _catalog_pattern(written, variable, under).fullmatch(example)}
        held = {(catalog, under) for catalog, under in catalogs if catalog not in {kind for kind, _ in placed}}
        if held == catalogs:
            break
        catalogs = held
    variables = {variable for _, variable in placed}
    if len(variables) != 1:
        raise ValueError(f"{where} places a nested catalog's path before the variables {sorted(variables)}, not one")
    accounts = tuple(sorted(kind for kind, written in kinds.items() if not own[kind]
                            and any(_catalog_pattern(written).fullmatch(example) for example in examples)))
    return variables.pop(), tuple(sorted({kind for kind, _ in placed})), accounts


# The keys of a row a catalog member does not read with: each reads the resource otherwise.
CATALOG_UNREAD = ("find", "account", "path", "renames", "default", "partialArn")


def with_catalog(resources: list[dict], reading: dict | None, shapes: dict[str, str]) -> list[dict]:
    """The resources, each of a type a nested catalog's path goes in (`catalog_reading`) filling the variable it goes
    before, and each of a type an account alone names filling none, reading the catalog it is in from the request's
    top-level member of the shape the AWS CLI passes a catalog ID to (`catalog`: that member, and the variable); as
    they are where the request has no such member or the namespace no catalog source. A request with two is refused."""
    if reading is None:
        return resources
    members = [member for member, shape in shapes.items() if shape == reading["shape"]]
    if len(members) > 1:
        raise ValueError(f"a request names a catalog in each of {members}")
    if not members:
        return resources
    read = []
    for resource in resources:
        if "fill" not in resource or set(resource) & set(CATALOG_UNREAD):
            read.append(resource)
        elif resource["type"] in reading["nested"] and reading["variable"] in resource["fill"]:
            read.append(dict(resource, catalog={"member": members[0], "variable": reading["variable"]}))
        elif resource["type"] in reading["accounts"] and not resource["fill"]:
            read.append(dict(resource, catalog={"member": members[0]}))
        else:
            read.append(resource)
    return read


def with_structure_account(resources: list[dict], formats: dict[str, str], accounts: dict[str, str]) -> list[dict]:
    """The resources, each a type named by its variables and given no account yet taking the one the request's
    member of its structure's name gives, when the type's format has an account."""
    return [dict(resource, account=accounts[resource["type"]]) if "fill" in resource and "account" not in resource
            and resource["type"] in accounts and "${Account}" in formats.get(resource["type"], "") else resource
            for resource in resources]


def _kinds(resource: dict) -> list[str]:
    """The resource types a resource names, as the strings they are: the types it acts on, or the one it names."""
    named: list = list(resource.get("types") or [resource.get("type")])
    return [kind for kind in named if isinstance(kind, str)]


@functools.lru_cache(maxsize=1 << 18)
def kind_of(name: str) -> str:
    """Whether a name ends as a name, an id, or an identifier (which is either), a URL, or none of them."""
    lower = name.lower()
    if re.search(r"identifiers?$", lower):
        return "identifier"
    if re.search(r"names?$", lower):
        return "name"
    if re.search(r"ids?$", lower):
        return "id"
    if re.search(r"urls?$", lower):
        return "url"
    return ""


def compatible(member: str, variable: str) -> bool:
    """Whether a member can fill a variable: a name fills a name, an id an id, an identifier either."""
    member_kind, variable_kind = kind_of(member), kind_of(variable)
    return not member_kind or not variable_kind or member_kind == variable_kind or member_kind == "identifier"


def declared_shapes(models: dict[str, dict]) -> set[str]:
    """The name of every shape botocore's models of the clients declare."""
    return {shape for model in models.values() for shape in model.get("shapes", {})}


def another_part(shape: str | None, variable: str, declared: set[str]) -> str | None:
    """The other part of a thing than a variable whose name says no kind (`kind_of`) a member holding botocore's
    `shape` holds, by its word: where the models declare a shape named as the thing and the variable's last word,
    beside the member's own, named as the thing and another one word. S3 Control declares `MultiRegionAccessPointAlias`
    beside the `MultiRegionAccessPointName` a `GetMultiRegionAccessPoint`'s `Name` holds, its `Name`, and the
    `MultiRegionAccessPointId` a `GetMultiRegionAccessPointRoutes`' `Mrap` holds, its `Id`, so neither fills a
    Multi-Region Access Point's `${AccessPointAlias}`; Lambda's `Name` holds the `Alias` its `${Alias}` is, the one
    shape so named. None where the member holds no other part."""
    words = CAMEL_WORD_RE.findall(variable)
    if not shape or not words or kind_of(variable):
        return None
    for named in sorted(declared):
        if named == shape or not named.endswith(variable):
            continue
        thing = named[:-len(words[-1])]
        rest = shape[len(thing):] if thing and shape.startswith(thing) else ""
        if CAMEL_WORD_RE.fullmatch(rest) and rest != words[-1]:
            return rest
    return None


def resources_for(operation: str, types: list[str], formats: dict[str, str], members: dict[str, str],
                  arn_members: set[str] | None = None, labels: dict[str, str] | None = None,
                  shapes: dict[str, str] | None = None, aliased: set[str] | None = None,
                  foreign: set[str] | None = None, routed: dict[str, str] | None = None,
                  elements: dict[str, str] | None = None, spelled: dict[str, str] | None = None,
                  declared: set[str] | None = None) -> list[dict]:
    """The resources the rule finds the operation's request naming, as vendored entries. `labels` gives the path
    segment before each bare member a REST request carries as a path label, stemmed (`path_labels`), `shapes` the
    botocore shape each member holds (`member_shapes`), `foreign` the members holding another service's ARN
    (`foreign_arn_members`), which name nothing of the namespace, `routed` the literal segment a REST route puts
    before each path label (`route_segments`), `elements` the shape each member or each element of its list
    holds (`member_shapes` with `elements`), whose kind a member named with none takes, `spelled` the member
    filling each variable of a format the request's route spells out (`spelled_variables`), and `declared` the shapes
    the models declare (`declared_shapes`), by which a member holding another part of a thing fills no variable
    (`another_part`)."""
    members = {member: path for member, path in members.items() if member not in (foreign or set())}
    name = operation.split(":", 1)[1]
    created = stem(CREATING_RE.sub("", name)) if CREATING_RE.match(name) else None
    subject = stem(SUBJECT_RE.sub("", name))
    arns = {member: path for member, path in members.items() if re.search(r"arn(s|list)?$", member, re.IGNORECASE)
            or member in (arn_members or set())}
    names = {member: path for member, path in members.items() if member not in arns}
    by_arn: dict[str, list[str]] = {}
    filled: dict[str, dict[str, str]] = {}
    finding: dict[str, str] = {}
    used: dict[str, str] = {}
    complete: dict[str, bool] = {}
    # A type named exactly as what the operation makes is the one it makes, so another only ending with that name is
    # not: PutObject makes an `object`, not an `accesspointobject`.
    exactly_created = created is not None and any(
        created in (stem(kind), stem(word.group(1)) if (word := RESOURCE_PART_RE.match(formats[kind])) else stem(kind))
        for kind in types if kind in formats)
    for kind in types:
        if kind not in formats:
            continue
        kind_stem = stem(kind)
        # A type is also named by its format's leading resource word: `rule-on-default-event-bus` is a `rule`.
        word = RESOURCE_PART_RE.match(formats[kind])
        word_stem = stem(word.group(1)) if word else kind_stem
        for member in sorted(arns):
            by_arn.setdefault(member, []).append(kind)
        # A top-level ARN member named for the type, or for whatever the action acts on, holds it, and a bare
        # name then names something else.
        held = [member for member in arns if "." not in member and (stem(member) in ("", "resource")
                or (stem(member) == kind_stem if member in (arn_members or set())
                    else related(stem(member), kind_stem) or kind_stem.startswith(stem(member))))]
        variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
        # A create makes its own type, so a member holding whatever the action acts on does not hold that one:
        # `CreateResourceShare`'s `resourceArns` are what the share it makes holds.
        creates_it = created is not None and (created in (kind_stem, word_stem) if exactly_created
                                              else related(created, kind_stem) or related(created, word_stem))
        holding = [member for member in held if not (creates_it and stem(member) in ("", "resource"))]
        # Its bare name then names what it makes, when the type's variables say they are a name or an id: a share's
        # `${ResourcePath}`, which RAM mints, takes no name.
        naming = holding if all(kind_of(v) for v in variables) else held
        # A bare `Name` or `Id` names the type the operation is about, or the one the path segment before it
        # names: `UpdateSafetyLeverState`'s `id`, in `/safetyLevers/{id}/state`, is the lever's.
        bare = set() if naming else set(names) if related(subject, kind_stem) or related(subject, word_stem) \
            else {member for member, segment in (labels or {}).items() if related(segment, kind_stem)}
        # A member fills the resource's own variables before the account its ARN is in, which a request gives
        # through an account member alone: Account Management's `AccountId` is the member account an
        # `account/o-${OrganizationId}/${MemberAccountId}` names, not its management account.
        slot = ACCOUNT_SLOT_RE.match(formats[kind])
        in_slot = slot.group(1) if slot else None
        fill: dict[str, str] = {}
        for variable in sorted(variables, key=lambda v: (v == in_slot, kind_of(v) == "", v)):
            # Reserve a top-level member, a string or a list, naming a more qualified variable for that type. A
            # cluster parameter group cannot also fill the instance parameter group's shorter ParameterGroupName
            # variable, nor RunInstances' `SecurityGroups`, a security group's, a resource group's `GroupName`.
            qualified = {v for other in types if other != kind for v in VARIABLE_RE.findall(formats.get(other, ""))
                         if stem(variable) and v not in KNOWN_VARIABLES and stem(v) != stem(variable)
                         and stem(v).endswith(stem(variable))}
            # A member whose name says no kind takes the kind of the shape it or each element of its list holds:
            # RunInstances' `SecurityGroups` holds `SecurityGroupName`s, which fill no `${SecurityGroupId}`.
            eligible = {m: p for m, p in names.items() if m not in fill.values()
                        and not ("." not in p
                                 and any(stem(m).endswith(stem(v)) and compatible(m, v) for v in qualified))
                        and (kind_of(m) or compatible((elements or {}).get(m, ""), variable))
                        and not another_part((elements or {}).get(m), variable, declared or set())}
            choice = _filling(variable, kind_stem, len(variables), eligible,
                              bare=bare, aliased=aliased, word_stem=word_stem,
                              shapes=shapes if not held else None)
            if choice is None:
                choice = _aligned_label(variable, formats[kind], eligible, routed)
            if choice is None and (spelled or {}).get(variable) in names \
                    and spelled[variable] not in fill.values():
                choice = spelled[variable]
            if choice is not None:
                fill[variable] = choice
                used[kind] = choice
            elif len(variables) == 1:
                # A member that would fill the type's one variable but holds its name or id instead finds it by its
                # service: a `GetMultiRegionAccessPoint`'s `Name`, not its `${AccessPointAlias}`.
                other = {m: p for m, p in names.items() if m not in eligible
                         and (kind_of(m) or compatible((elements or {}).get(m, ""), variable))
                         and kind_of(another_part((elements or {}).get(m), variable, declared or set()) or "")}
                found = _filling(variable, kind_stem, 1, other, bare=bare, aliased=aliased, word_stem=word_stem,
                                 shapes=shapes if not held else None) if other else None
                if found is not None and not names[found].endswith("[]"):
                    finding[kind] = names[found]
        fill = {variable: names[member] for variable, member in fill.items()}
        if len([path for path in fill.values() if path.endswith("[]")]) > 1:
            fill = {variable: path for variable, path in fill.items() if not path.endswith("[]")}
        if fill or (not holding and (not variables or creates_it)):
            filled[kind] = fill
            complete[kind] = len(fill) == len(variables)
    # Types named only through the same members are alternatives the request picks one of: the one it names in
    # full, or none when that is not one type, rather than checking every one. Types of one format are not
    # alternatives but one resource, the ARN being the same whichever it is: AppConfig's `hostedconfigurationversion`
    # is `application/${ApplicationId}/configurationprofile/${ConfigurationProfileId}`, as its `configurationprofile`.
    by_members: dict[tuple, list[str]] = {}
    for kind, fill in filled.items():
        by_members.setdefault(tuple(sorted(set(fill.values()))), []).append(kind)
    kept = []
    for kinds in by_members.values():
        if len(kinds) == 1 or not by_members_key_is_empty(kinds, filled):
            full = [kind for kind in kinds if complete[kind]]
            kept += kinds if len(kinds) == 1 else (full if len({formats[kind] for kind in full}) == 1 else [])
        else:
            # A type of no variables of its own is the account's one, which every request names, never an
            # alternative to a create's own type: Glue's `catalog` beside the database `CreateDatabase` makes.
            kept += [kind for kind in kinds if not [v for v in VARIABLE_RE.findall(formats[kind])
                                                     if v not in KNOWN_VARIABLES]]
    # Unless its format lies within another type's the action acts on: then it is one resource of that type, of a
    # fixed name, which a request names only by naming it as that type. Redshift Serverless's `expressConfiguration`,
    # `workgroup/express/express-default`, is a workgroup, and `GetCredentials` names the one its `workgroupName` does.
    kept = [kind for kind in kept if [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
            or not any(other != kind and other in formats and format_within(formats[kind], formats[other])
                       for other in types)]
    specs = [{"types": kinds, "arn": arns[member]} for member, kinds in sorted(by_arn.items())]
    finds = [{"type": kind, "fill": {}, "find": [path]} for kind, path in finding.items() if kind not in filled]
    return specs + [{"type": kind, "fill": dict(sorted(filled[kind].items()))} for kind in types if kind in kept] + \
        finds + also_filled(types, members, filled, kept, used, aliased or set(), shapes)


RESOURCE_PART_RE = re.compile(r"^arn:\$\{Partition}:[^:]*:[^:]*:[^:]*:([A-Za-z][A-Za-z0-9-]*)(.*)$")
# An ARN format whose account is a variable of its own, captured: `arn:${Partition}:account::${ManagementAccountId}:`.
ACCOUNT_SLOT_RE = re.compile(r"^arn:\$\{Partition}:[^:]*:[^:]*:\$\{(\w+)}:")


def recorded_creates(namespace: str) -> dict[str, dict]:
    """What the namespace's ARN format source records AWS answering each of its creates with (`creates`), or none."""
    path = ARN_FORMAT_SOURCES.get(namespace)
    return _recorded_creates(str(path)) if path is not None else {}


@functools.lru_cache(maxsize=None)
def _recorded_creates(path: str) -> dict[str, dict]:
    return json.loads(Path(path).read_text(encoding="utf-8")).get("creates", {})


def with_recorded_mints(resources: list[dict], operation: str) -> list[dict]:
    """The resources, or the ones a create's tags are checked on (`makes`), the type a create makes left open, every
    variable of it, where its namespace's ARN format source records AWS answering that create with the type's ARN
    ending in a value no member of the request gives: its service mints it, so it stays open whatever member a rule
    would fill it from, as a variable a create's response answers does (DMS's `CreateReplicationInstance`, `rep:*`,
    though its request names the instance it makes, and the task whose tags `CreateReplicationTask` checks)."""
    namespace, name = operation.split(":", 1)
    entry = recorded_creates(namespace).get(name)
    if entry is None or entry.get("arn") != "minted":
        return resources
    return [dict(resource, fill={}) if resource.get("type") == entry["type"] and resource.get("fill")
            and not {"find", "when", "unless", "default"} & set(resource) else resource for resource in resources]


@functools.lru_cache(maxsize=None)
def _passed_role_members(path: str) -> dict[str, frozenset[str]]:
    operations = json.loads(Path(path).read_text(encoding="utf-8")).get("operations", {})
    return {operation: frozenset(role["member"] for role in entry.get("roles", []))
            for operation, entry in operations.items()}


def without_passed_roles(resources: list[dict], operation: str) -> list[dict]:
    """The resources, or the ones a create's tags are checked on (`makes`), but those read as an ARN from a member the
    passed-roles table gives as a role the operation passes (PASSED_ROLES): the member holds an IAM role's ARN, which
    `iam:PassRole` is checked on, not the action, whatever type the rule for an ARN member gives it (AWS Backup's
    `StartRestoreJob` `IamRoleArn`: a role whose path holds a colon fits the recovery point's format)."""
    roles = _passed_role_members(str(PASSED_ROLES)).get(operation, frozenset())
    return [resource for resource in resources if resource.get("arn") not in roles] if roles else resources


def with_made(resources: list[dict], operation: str, formats: dict[str, str],
              models: dict[str, dict] | None = None) -> list[dict]:
    """The resources, those a create makes marked `made` when it names others too (the pipeline a webhook connects to,
    the namespace a service is created in), so that its tags are checked on what it makes alone: of a type, or with an
    ARN format's leading resource word, related to the operation's name past its verb, or with its sole resource
    variable named after that operation's subject (`db:${DbInstanceName}`). A member that may hold an ARN of several
    types is made only when every one of them is: one that may name the parent too (a subscriber's `EventBusArn`) names
    a resource the create does not make, and a resource the request names by its ARN, or through another member
    (`through`), or the service's default a row stands for, exists already, so it makes none of those (a passed role's
    row, which `without_passed_roles` drops later, is judged by its types as before): Glue's CreateCatalog does not make
    the Redshift catalog its `CatalogInput.TargetRedshiftCatalog.CatalogArn` links it to. Where the namespace has a type
    named as the operation is past its verb, that type, and any type whose format's leading resource word is that name,
    is what it makes: MemoryDB's CreateCluster makes a `cluster`, not the `multiregioncluster` it may join, whose name
    merely ends in the same word. An operation named with a version past its subject that names no type so is read
    without it: MSK's CreateClusterV2 makes a `cluster`, as CreateCluster does. An operation of another verb makes
    the type its name past that verb names in whole where its response answers the type's sole id and its request
    does not give it (`minted_subject`): Batch's SubmitJob makes a `job`."""
    name = operation.split(":", 1)[1]
    if CREATING_RE.match(name):
        subject = CREATING_RE.sub("", name)
    else:
        minted = minted_subject(name, formats, models or {})
        # A request filling the type's id from a member of another name (`gatewayIdentifier`) names one that exists.
        if minted is None or any(minted[1] == resource.get("type") and minted[2] in resource.get("fill", {})
                                 for resource in resources):
            return resources
        subject = minted[0]
    # A role the request passes is no resource of the operation's (`without_passed_roles` drops its row later): its row
    # is judged by its types, as any row was, so what a create beside a passed role marks is unchanged.
    roles = _passed_role_members(str(PASSED_ROLES)).get(operation, frozenset())
    marked = _with_made(resources, subject, formats, roles)
    unversioned = re.sub(r"(?<=[a-z])V[0-9]+$", "", subject)
    if marked is resources and unversioned != subject:
        return _with_made(resources, unversioned, formats, roles)
    return marked


def kinds_named(subject: str, formats: dict[str, str]) -> set[str]:
    """The types whose whole name is `subject`, letter case and every mark but a letter or digit aside: Batch's
    `service-job` for SubmitServiceJob's `ServiceJob`."""
    named = re.sub(r"[^a-z0-9]", "", subject.lower())
    return {kind for kind in formats if re.sub(r"[^a-z0-9]", "", kind.lower()) == named}


def minted_subject(name: str, formats: dict[str, str], models: dict[str, dict]) -> tuple[str, str, str] | None:
    """What an operation of no create verb names past its leading verb, with the type and the variable, where that is
    the whole name of a type whose ARN format has one variable of its own, an id, which the operation's response
    answers as a string and its request has no member of that name for, in its case or another: Batch's SubmitJob
    answers `jobId`, a `job`'s `${JobId}`, and SubmitServiceJob a `service-job`'s, so each makes the one its name
    gives. None for any other operation."""
    verb = re.match(r"[A-Z][a-z]+", name)
    if verb is None or verb.end() == len(name):
        return None
    subject = name[verb.end():]
    whole = kinds_named(subject, formats)
    for kind in (kind for kind in formats if kind in whole):
        variables = set(VARIABLE_RE.findall(formats[kind])) - KNOWN_VARIABLES
        if len(variables) != 1:
            continue
        variable = next(iter(variables))
        if kind_of(variable) != "id":
            continue
        for model in models.values():
            spec = model["operations"].get(name, {})
            if "input" not in spec or "output" not in spec:
                continue
            inputs = {member.lower() for member in model["shapes"][spec["input"]["shape"]].get("members", {})}
            outputs = model["shapes"][spec["output"]["shape"]].get("members", {})
            answered = [member for member in outputs if member.lower() == variable.lower()]
            if variable.lower() not in inputs and len(answered) == 1 \
                    and model["shapes"][outputs[answered[0]]["shape"]]["type"] == "string":
                return subject, kind, variable
    return None


def _with_made(resources: list[dict], subject: str, formats: dict[str, str], roles: frozenset[str]) -> list[dict]:
    """`with_made` for the operation's subject, what its name gives past its verb; the resources themselves where none
    or all of them are made."""
    created = stem(subject)
    # A type's whole name says what it is before its stem does, which drops a trailing word: SageMaker's CreateEndpoint
    # makes an `endpoint`, not the `endpoint-config` whose stem is `endpoint` too.
    named = re.sub(r"[^a-z0-9]", "", subject.lower())
    whole = kinds_named(subject, formats)
    exact = whole or {kind for kind in formats if stem(kind) == created}

    def is_created(kind: str) -> bool:
        word = RESOURCE_PART_RE.match(formats.get(kind, ""))
        if whole:
            return kind in whole or (word is not None and re.sub(r"[^a-z0-9]", "", word.group(1).lower()) == named)
        if exact:
            return kind in exact or (word is not None and stem(word.group(1)) == created)
        variables = [variable for variable in VARIABLE_RE.findall(formats.get(kind, ""))
                     if variable not in KNOWN_VARIABLES]
        return (related(created, stem(kind)) or (word is not None and related(created, stem(word.group(1))))
                or len(variables) == 1 and stem(variables[0]) == created)

    def makes(resource: dict) -> bool:
        if "default" in resource or "through" in resource or "arn" in resource and resource["arn"] not in roles:
            return False
        return all(is_created(kind) for kind in _kinds(resource))

    made = [makes(resource) for resource in resources]
    if all(made) or not any(made):
        return resources
    return [dict(resource, made=True) if is_made else resource
            for resource, is_made in zip(resources, made, strict=True)]


def with_documented_creation(resources: list[dict], operation: str, types: list[str],
                             formats: dict[str, str], models: dict[str, dict]) -> list[dict]:
    """A create whose name differs from its type can name it in the operation's opening sentence:
    AllocateAddress 'Allocates an Elastic IP address'. Require that direct object and the type's sole
    ARN id as a string in the response, absent from the request. Pool ids echoed in the response and
    types mentioned later in the documentation do not identify a newly created resource."""
    name = operation.split(":", 1)[1]
    verb = CREATING_RE.match(name)
    if not verb:
        return resources
    named = {kind for resource in resources for kind in _kinds(resource)}
    added = []
    for kind in types:
        variables = set(VARIABLE_RE.findall(formats.get(kind, ""))) - KNOWN_VARIABLES
        if kind in named or len(variables) != 1:
            continue
        variable = next(iter(variables))
        if kind_of(variable) != "id":
            continue
        phrase = r"[ -]+".join(re.escape(word) for word in re.split(r"[ -]+", kind.lower()))
        opening = rf"^{verb.group().lower()}s? (?:a |an |the )?{phrase}\b"
        for model in models.values():
            spec = model["operations"].get(name, {})
            if "input" not in spec or "output" not in spec or not re.match(opening, _lead(spec.get("documentation"))):
                continue
            inputs = model["shapes"][spec["input"]["shape"]].get("members", {})
            outputs = model["shapes"][spec["output"]["shape"]].get("members", {})
            if variable not in inputs and variable in outputs \
                    and model["shapes"][outputs[variable]["shape"]]["type"] == "string":
                added.append({"type": kind, "fill": {}, "made": True})
                break
    return resources + added


def child_id(child: str, parent: str) -> str | None:
    """The variable a child type's ARN format adds to its parent's: the parent's with its leading resource type word
    replaced and one id appended (`listener/app/.../${ListenerId}` for `loadbalancer/app/...`), or the parent's whole
    with a word of its own and one id appended (`bucket/${TableBucketName}/table/${TableID}` for
    `bucket/${TableBucketName}`); None for any other."""
    child_match, parent_match = RESOURCE_PART_RE.match(child), RESOURCE_PART_RE.match(parent)
    if child_match is None or parent_match is None:
        return None
    nested = r"[/:][A-Za-z][A-Za-z0-9-]*" if child_match.group(1) == parent_match.group(1) else ""
    appended = re.fullmatch(re.escape(parent_match.group(2)) + nested + r"[/:]\$\{(\w+)}", child_match.group(2))
    return appended.group(1) if appended else None


def creates_for(operation: str, types: list[str], formats: dict[str, str], members: dict[str, str]) -> list[dict]:
    """The resources a create of a type its action does not act on makes, named from the ARN of the parent it acts
    on: `CreateListener` acts on a load balancer and makes a listener under it, its id open."""
    name = operation.split(":", 1)[1]
    if not CREATING_RE.match(name):
        return []
    created = stem(CREATING_RE.sub("", name))
    arns = sorted(member for member in members if "." not in member and re.search(r"arns?$", member, re.IGNORECASE))
    found = []
    for child in sorted(formats):
        if child in types:
            continue
        for parent in types:
            appended = child_id(formats[child], formats.get(parent, ""))
            if appended is None or not related(stem(appended), created):
                continue
            for member in arns:
                if stem(member) in ("", "resource") or related(stem(member), stem(parent)) \
                        or stem(parent).startswith(stem(member)):
                    found.append({"type": child, "parent": parent, "arn": members[member]})
    return found


def makes_for(operation: str, types: list[str], formats: dict[str, str], members: dict[str, str],
              arn_members: set[str] | None = None, labels: dict[str, str] | None = None,
              aliased: set[str] | None = None, models: dict[str, dict] | None = None,
              action: str | None = None) -> list[dict]:
    """The resource a create whose action acts on no resource type makes: of the one type of its namespace named as
    the operation is past its verb, or else related to that name, named as the rule names a type an action acts on,
    its variables nothing fills open. AWS checks the tagging action a create's tags need on the resource being
    tagged, so they are checked there (`CreateView` makes `view/<ViewName>/*`, `CreateSink` `sink/*`), and the create
    itself stays checked on `*`. So is the resource a create whose request carries tags makes when its action acts
    on other types alone and the request names it in full, a field of a top-level structure included (`ConnectionInput.Name`
    for the connection Glue's `CreateConnection` makes, whose action acts on its connection type and catalog), the
    create itself staying checked on those. A variable the create's response answers and its request carries no
    member of that name is one the service mints, so it stays open whatever member a rule would fill it from: Transfer
    Family's `ImportCertificate` answers the `CertificateId` of the certificate its `Certificate` holds. A create whose
    name names no one type makes the one the name of the action the Service Reference authorizes it as names:
    CloudFront's `CreateDistributionWithTags`, authorized as `cloudfront:CreateDistribution`, makes a `distribution`."""
    name = operation.split(":", 1)[1]
    if not CREATING_RE.match(name):
        return made_as_answered(operation, types, formats, models)
    create = operation
    kinds = made_kinds(name, formats)
    if (len(kinds) != 1 and action is not None and namespace_of(action) == namespace_of(operation)
            and CREATING_RE.match(action.split(":", 1)[1])):
        create = action
        kinds = made_kinds(action.split(":", 1)[1], formats)
    if len(kinds) != 1:
        return []
    if types:
        made = made_by_a_create_of_other_types(operation, types, formats, kinds[0], members, arn_members, labels,
                                               aliased, models)
    else:
        made = [resource for resource in resources_for(create, kinds, formats, members, arn_members, labels,
                                                       aliased=aliased)
                if resource.get("type") == kinds[0]][:1]
    minted = minted_by_the_create(models, name)
    return [{**resource, "fill": {variable: member for variable, member in resource["fill"].items()
                                  if variable not in minted}}
            if minted & set(resource.get("fill", {})) else resource for resource in made]


# A guide row's type, `<resource> (<heading>)`, as `routed_resources` names those of the guide's ARN tables.
GUIDE_ROW_RE = re.compile(r"^(?P<kind>.+) (?P<heading>\([^()]+\))$")


def routed_makes(operation: str, types: list[str], routed: list[dict], formats: dict[str, str],
                 models: dict[str, dict], action: str | None) -> list[dict]:
    """What a create whose routes AWS authorizes as their method (`routed_resources`) makes, read for each route and
    each client apart: `makes_for` over the model of each client whose model has every member the route reads
    (`has_members`, as `with_read_apis` gives a row its APIs), with its own form of each type, the guide row under the
    heading of the route's own resource where it gives one, and the variables the route fills taken from it. Each row
    names the APIs it is read for: v1's `CreateDomainName` names its domain in `domainName`, v2's in `DomainName`. API
    Gateway's v1 `CreateStage` acts on a REST API's `Stages (REST API resources)` and makes its `Stage (REST API
    resources)`, `/restapis/${ApiId}/stages/${StageName}`; v2's acts on an HTTP API's `Stages` and makes its `Stage`,
    `/apis/${ApiId}/stages/${StageName}`."""
    name = operation.split(":", 1)[1]
    having = sorted(client for client, model in models.items() if name in model["operations"]) or sorted(models)
    rows: list[dict] = []
    readers: list[set[str]] = []
    for route in routed:
        heading = GUIDE_ROW_RE.match(route.get("type", ""))
        own = {} if heading is None else {
            match.group("kind"): kind for kind in formats
            if (match := GUIDE_ROW_RE.match(kind)) and match.group("heading") == heading.group("heading")}
        for client in [client for client in having if has_members(models[client], name, route)] or having:
            reading = {client: models[client]}
            made = makes_for(operation, types, {**formats, **{kind: formats[form] for kind, form in own.items()}},
                             request_members(reading, name),
                             pattern_arn_members(string_patterns(reading, name), types), path_labels(reading, name),
                             alias_members(reading, name), reading, action)
            for resource in made:
                kind = own.get(resource["type"], resource["type"])
                variables = {v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES}
                given = {variable: member for variable, member in route["fill"].items() if variable in variables}
                row = {**resource, "type": kind, "fill": dict(sorted({**resource["fill"], **given}.items()))}
                if row not in rows:
                    rows.append(row)
                    readers.append(set())
                readers[rows.index(row)].add(client)
    return [{**row, "apis": apis_of(models, sorted(named))} for row, named in zip(rows, readers, strict=True)]


def made_kinds(name: str, formats: dict[str, str]) -> list[str]:
    """The types of its namespace a create's name names past its verb: the one named so, or else those related. Of
    several named so, a type and the collection of them (API Gateway's `Stage` and `Stages`), the one whose name is the
    create's past its verb is the one it makes one of."""
    noun = CREATING_RE.sub("", name)
    created = stem(noun)
    kinds = [kind for kind in formats if stem(kind) == created] \
        or [kind for kind in formats if related(created, stem(kind))]
    exact = [kind for kind in kinds if kind == noun]
    return exact if len(kinds) > 1 and exact else kinds


def minted_as_its_own_id(models: dict[str, dict] | None, operation: str, kind: str, variables: list[str]) -> set[str]:
    """The id variable named after the type a create makes that its response answers as the bare `Id` or
    `Identifier` of the structure it answers named after that type, its request carrying no member of that name: one
    its service mints. AppConfig's `CreateEnvironment` answers an `Environment` whose `Id` is the new environment's
    `EnvironmentId`."""
    requested = set(member_shapes(models or {}, operation))
    found: set[str] = set()
    for model in (models or {}).values():
        spec = model["operations"].get(operation)
        if spec is None or "output" not in spec or stem(spec["output"]["shape"]) != stem(kind):
            continue
        answered = model["shapes"][spec["output"]["shape"]].get("members", {})
        if any(bare in answered and bare not in requested for bare in ("Id", "Identifier")):
            found |= {variable for variable in variables if stem(variable) == stem(kind) and kind_of(variable) == "id"}
    return found


def minted_as_the_types_id(models: dict[str, dict] | None, operation: str, kind: str,
                           variables: list[str]) -> set[str]:
    """The one id variable of the type a create makes, whatever its format names it, when the create's response answers
    the id named after that type as a top-level member its request carries none of: one its service mints.
    Marketplace's `StartChangeSet` answers the `ChangeSetId` of the change set whose ARN ends in `${ResourceId}`."""
    ids = [variable for variable in variables if kind_of(variable) == "id"]
    if len(ids) != 1:
        return set()
    return set(ids) if any(stem(member) == stem(kind) and kind_of(member) == "id"
                           for member in minted_by_the_create(models, operation)) else set()


def made_as_answered(operation: str, types: list[str], formats: dict[str, str],
                     models: dict[str, dict] | None) -> list[dict]:
    """The resource an operation not named as a create makes, when its action acts on no type, its request carries
    tags and its response answers, in a structure named after one type of its namespace, that type's ARN: every
    variable of it open, as its service mints them. CodeGuru Reviewer's `AssociateRepository` answers the
    `RepositoryAssociation` whose `AssociationArn` is the association it makes."""
    name = operation.split(":", 1)[1]
    if types or not models or not any(stem(member) == "tag" for member in member_shapes(models, name)):
        return []
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "output" not in spec:
            continue
        for answered in model["shapes"][spec["output"]["shape"]].get("members", {}).values():
            shape = model["shapes"].get(answered["shape"], {})
            if shape.get("type") != "structure":
                continue
            found |= {kind for kind in formats for field in shape.get("members", {})
                      if re.search(r"Arn$", field) and stem(field) == stem(kind)
                      and related(stem(answered["shape"]), stem(kind))}
    return [{"type": found.pop(), "fill": {}}] if len(found) == 1 else []


def minted_by_the_create(models: dict[str, dict] | None, operation: str) -> set[str]:
    """The top-level members a create's response answers that its request carries none of, across its clients: the
    ids its service mints (`ImportHostKey` answers a `HostKeyId`, its request carrying the key's `HostKeyBody`)."""
    answered: set[str] = set()
    for model in (models or {}).values():
        spec = model["operations"].get(operation)
        if spec is not None and "output" in spec:
            answered |= set(model["shapes"][spec["output"]["shape"]].get("members", {}))
    return answered - set(member_shapes(models or {}, operation))


def made_by_a_create_of_other_types(operation: str, types: list[str], formats: dict[str, str], kind: str,
                                    members: dict[str, str], arn_members: set[str] | None,
                                    labels: dict[str, str] | None, aliased: set[str] | None,
                                    models: dict[str, dict] | None) -> list[dict]:
    """The resource of the type a create whose action acts on other types alone makes, when its request carries tags
    (a top-level member named `Tags`, `TagList` or the like) and names every variable of it but those its service
    mints (`minted_by_the_create`), which no request can name, as the rules name a type an action acts on and from the
    fields of a top-level structure its documentation reads; none otherwise. EFS's `CreateAccessPoint` names its file
    system alone, and the `AccessPointId` of the access point it makes is one EFS answers."""
    name = operation.split(":", 1)[1]
    created = stem(CREATING_RE.sub("", name))
    # A type related to the create's name is the one it makes, unless the request names it by a member of its own,
    # as a resource the create joins: MemoryDB's CreateCluster names the multi-Region cluster it may join by its
    # `MultiRegionClusterName` and makes a `cluster`; RAM's CreatePermission names no customer managed permission and
    # makes that one.
    joined = {other for other in types if stem(kind) == created and stem(other) != created
              and any(path == member and stem(member) == stem(other) for member, path in members.items())}
    if kind in types or any(related(created, stem(other)) for other in types if other not in joined) or not models:
        return []
    shapes = member_shapes(models, name)
    # A member carries tags when it is named so, or holds botocore's tag list under a name of its own: Marketplace's
    # `ChangeSetTags` holds a `TagList`.
    if not any(stem(member) == "tag" or stem(shape) == "tag" for member, shape in shapes.items()):
        return []
    found = with_documented(operation, [kind], formats, models,
                            resources_for(operation, [kind], formats, members, arn_members, labels, shapes, aliased))
    variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
    named = (set(variables) - minted_by_the_create(models, name) - minted_as_its_own_id(models, name, kind, variables)
             - minted_as_the_types_id(models, name, kind, variables))
    return [resource for resource in found if resource.get("type") == kind and variables
            and set(resource.get("fill", {})) | (set(variables) - named) == set(variables)
            and set(resource) == {"type", "fill"}][:1]


def by_members_key_is_empty(kinds: list[str], filled: dict[str, dict[str, str]]) -> bool:
    """Whether the types are named by no member at all: each a create's own type, all ids minted."""
    return all(not filled[kind] for kind in kinds)


# The prefix of a variable whose value its service writes into an ARN encoded, after the botocore shape it holds.
ENCODED_VARIABLE = "Encoded"


def _filling(variable: str, kind_stem: str, variables: int, names: dict[str, str], bare: set[str],
             aliased: set[str] | None = None, word_stem: str | None = None,
             shapes: dict[str, str] | None = None) -> str | None:
    """The member that fills the variable: one of a compatible kind whose stem relates to the variable's,
    or, for the variable named after the type or a type's only one, a member named after the type, or a
    bare `Name` or `Id` among those `bare` gives, of a compatible kind, or else a string or list member whose
    botocore shape is named after the type, of a compatible kind (Parameter Store's `Path` and
    `GetParameterHistory`'s `Name` hold a `PSParameterName`, Glue's `TablesToDelete` a `BatchDeleteTableNameList`, S3's
    `Key` an `ObjectKey`, a shape named as the type and `Key`);
    the closest of them, one qualified by the type's own name first (a snapshot's `SnapshotClusterIdentifier` before `ClusterIdentifier`), and a string before a list. A variable the
    reference names `ResourceId` is the type's own id (`ingestion/${ResourceId}`). A variable the reference names
    `Encoded` and a botocore shape's name holds the one top-level string member of that shape, which the reader
    encodes as its service encodes it in its ARNs (CodeArtifact's `${EncodedPackageGroupPattern}`, the
    `PackageGroupPattern` its `packageGroup` holds)."""
    if variable.startswith(ENCODED_VARIABLE) and shapes is not None:
        held = [member for member, shape in sorted(shapes.items())
                if shape == variable[len(ENCODED_VARIABLE):] and member in names and not names[member].endswith("[]")]
        return held[0] if len(held) == 1 else None
    # A `ResourceId` variable is filled by a member named so (CreateOpsMetadata's, `opsmetadata/${ResourceId}`) before
    # one named after the type; a bare `Id` is not, being whatever the operation is about.
    if stem(variable) == "resource" and variable in names and not names[variable].endswith("[]"):
        return variable
    variable_stem = kind_stem if stem(variable) == "resource" else stem(variable)
    candidates = [member for member in names
                  if stem(member) and related(stem(member), variable_stem) and compatible(member, variable)]
    if not candidates and (related(variable_stem, kind_stem) or variables == 1):
        candidates = [member for member in names if compatible(member, variable)
                      and ((member in bare and member.lower() in BARE)
                           or (stem(member) and (related(stem(member), kind_stem)
                                                 or (member in (aliased or set())
                                                     and names_type(member, kind_stem)))))]
    elif not candidates and word_stem and related(variable_stem, word_stem):
        # A variable named after the format's leading word (`rule/${EventBusName}/${RuleName}`'s `RuleName`) takes a
        # bare `Name` or `Id` of the operation that is about the type, and no member named after another type.
        candidates = [member for member in names if compatible(member, variable)
                      and member in bare and member.lower() in BARE]
    if not candidates and (related(variable_stem, kind_stem) or variables == 1):
        # A list names the type when its own list shape is named for the type's names (`BatchDeleteTableNameList`),
        # not when it holds a name's shape.
        candidates = [member for member in names if member in (shapes or {})
                      and (not names[member].endswith("[]") or shapes[member].endswith("List"))
                      and "." not in member and stem(shapes[member])
                      and (related(stem(shapes[member]), kind_stem) or stem(shapes[member]) == kind_stem + "key")
                      and compatible(shapes[member], variable) and compatible(member, variable)]
    if not candidates:
        return None
    # A member naming the type before the variable (`SnapshotClusterIdentifier` for the snapshot's `ClusterName`,
    # `DistributionTenantId` for the tenant's `Id`), or qualified by the type's own name, wins over a bare one, which
    # names something else.
    return min(candidates, key=lambda member: (not (stem(member) == kind_stem + variable_stem
                                                    or (stem(member).startswith(kind_stem) and stem(member) != kind_stem)),
                                                stem(member) != variable_stem, names[member].endswith("[]"),
                                                len(member), member))


def also_filled(types: list[str], members: dict[str, str], filled: dict[str, dict[str, str]],
                kept: list[str], used: dict[str, str], aliased: set[str],
                shapes: dict[str, str] | None = None) -> list[dict]:
    """The resources a request names besides the one it fills a type with, when it names several of that type and
    acts on each of them.

    <p>A re-encryption decrypts under the key its path names and encrypts under the key its body names, so both are
    acted on and both are checked. A member that names a resource of the type, with a word before it saying which of
    them it is, fills the type's variable as well, when botocore's shape for it takes an alias as well as the type's
    ARN, which the service resolves (Payment Cryptography's `KeyArnOrKeyAliasType`). Paired Add/Remove ID lists
    of the same modeled shape also name separate resources, including the resources being removed."""
    found = []
    for kind in types:
        if kind not in kept or kind not in filled or not filled[kind]:
            continue
        kind_stem = stem(kind)
        variable = next(iter(filled[kind]))
        for member in sorted(members):
            if used.get(kind) == member:
                continue
            # Two qualified ids of the same modeled id shape name separate resources: IPv4 and IPv6 IPAM pools.
            selected = used.get(kind, "")
            sibling_id = (len(filled[kind]) == 1 and kind_of(variable) == "id"
                          and kind_of(member) == "id" and kind_of(selected) == "id"
                          and stem(member) != stem(variable) and stem(selected) != stem(variable)
                          and stem(member).endswith(stem(variable)) and stem(selected).endswith(stem(variable))
                          and (shapes or {}).get(member) == (shapes or {}).get(selected)
                          and stem((shapes or {}).get(member, "")) == stem(variable))
            paired_lists = (len(filled[kind]) == 1 and members[member].endswith("[]")
                            and members.get(selected, "").endswith("[]")
                            and {member.removesuffix("s"), selected.removesuffix("s")}
                            == {"Add" + variable, "Remove" + variable}
                            and (shapes or {}).get(member) is not None
                            and shapes[member] == shapes.get(selected))
            if not sibling_id and not paired_lists and (member not in aliased or not names_type(member, kind_stem)):
                continue
            if not compatible(member, variable):
                continue
            found.append({"type": kind, "fill": {variable: members[member]}})
    return found


def names_type(member: str, kind_stem: str) -> bool:
    """Whether the member names a resource of the type, with a word before it saying which of them it is: an
    `IncomingKeyIdentifier` names a key, and so does an `OutgoingKeyIdentifier`.

    <p>Only a member that identifies a resource does: a list of tag keys is no key, however its name ends."""
    member_stem = stem(member)
    return kind_of(member) == "identifier" and member_stem != kind_stem and member_stem.endswith(kind_stem)


# --------------------------------------------------------------------------- #
# The vendored document
# --------------------------------------------------------------------------- #
def load_examples(data: Path, clients: set[str]) -> dict[str, dict]:
    """Each client's botocore `examples-1.json`, the requests and responses its API reference shows, for the clients
    that have one."""
    examples = {}
    for client in sorted(clients):
        if not (data / client).is_dir():
            continue
        directory = latest_model_dir(data, client)
        for name in ("examples-1.json", "examples-1.json.gz"):
            if (directory / name).is_file():
                examples[client] = load_json_file(directory / name)
                break
    return examples


def _example_ids(model: dict, shape_name: str, value: object, found: list[tuple[str, str]]) -> None:
    """The ids an example's value gives, each with the string shape botocore declares for its member: the
    `SecurityGroupId` a `GroupId` holds, or each of a `GroupIds` list."""
    shape = model["shapes"].get(shape_name, {})
    if isinstance(value, dict) and shape.get("type") == "structure":
        members = shape.get("members", {})
        for name, item in value.items():
            if name in members:
                _example_ids(model, members[name]["shape"], item, found)
    elif isinstance(value, list) and shape.get("type") == "list":
        for item in value:
            _example_ids(model, shape["member"]["shape"], item, found)
    elif isinstance(value, str) and shape.get("type") == "string":
        match = EXAMPLE_ID_RE.match(value)
        if match:
            found.append((shape_name, match.group(1)))


def id_prefixes(models: dict[str, dict], kinds: tuple[str, ...],
                examples: dict[str, dict] | None = None) -> dict[str, str]:
    """The prefix botocore gives each type's ids, for the types given: in its documentation, "the instance ID (for
    example, i-0123456789abcdef0)", and in its examples, the ids of the members whose shape names the type
    (`"GroupId": "sg-903004f8"`, a `SecurityGroupId`). The prefix given most wins; a type with none has none."""
    counts: dict[str, dict[str, int]] = {}

    def count(named: str, prefix: str) -> None:
        kind = next((kind for kind in kinds if stem(kind) == stem(named)), None)
        if kind:
            counts.setdefault(kind, {}).setdefault(prefix, 0)
            counts[kind][prefix] += 1

    for model in models.values():
        for shape in model["shapes"].values():
            for member in shape.get("members", {}).values():
                documentation = member.get("documentation") or ""
                if "for example, " not in documentation:
                    continue
                text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", documentation))
                for named, prefix in ID_EXAMPLE_RE.findall(text):
                    count(named.split()[-1], prefix)
    for client, document in sorted((examples or {}).items()):
        model = models.get(client)
        if model is None:
            continue
        for operation, shown in sorted(document.get("examples", {}).items()):
            spec = model["operations"].get(operation, {})
            for example in shown:
                found: list[tuple[str, str]] = []
                for part in ("input", "output"):
                    if part in spec and isinstance(example.get(part), dict):
                        _example_ids(model, spec[part]["shape"], example[part], found)
                for shape_name, prefix in found:
                    count(shape_name, prefix)
    return {kind: max(found, key=found.get) for kind, found in sorted(counts.items())}


def reference_id_prefixes(models: dict[str, dict], kinds: tuple[str, ...], source: dict) -> dict[str, str]:
    """Match copied response paths to modeled members or shapes, then read each ID's prefix.

    EC2 response IDs often use the generic String shape: the model's VpcEndpointId
    member still names the type, while its locationName matches the copied XML path.
    """
    found: dict[str, str] = {}
    model = models.get(source["namespace"])
    if model is None:
        return found
    for operation, record in source["operations"].items():
        output = model["operations"].get(operation, {}).get("output", {}).get("shape")
        if output is None:
            raise ValueError(f"{operation} has no modeled output for its reference examples")
        for example in record["examples"]:
            shape_name = output
            member_name = None
            for part in example["path"]:
                shape = model["shapes"].get(shape_name, {})
                if shape.get("type") == "structure":
                    matches = [(name, member["shape"]) for name, member in shape.get("members", {}).items()
                               if member.get("locationName", name) == part]
                    member_name, shape_name = matches[0] if len(matches) == 1 else (None, None)
                elif shape.get("type") == "list" and part == shape["member"].get("locationName", "item"):
                    shape_name = shape["member"]["shape"]
                else:
                    shape_name = None
                if shape_name is None:
                    raise ValueError(f"{operation} reference path {example['path']} is not in botocore")
            if model["shapes"].get(shape_name, {}).get("type") != "string":
                raise ValueError(f"{operation} reference ID {example['path']} is not a string")
            match = EXAMPLE_ID_RE.fullmatch(example["value"])
            if not match:
                raise ValueError(f"{operation} reference value is not an identifier: {example['value']}")
            kind = next((kind for kind in kinds if stem(kind) in {
                stem(shape_name), stem(member_name or "")}), None)
            if kind:
                prefix = match.group(1)
                if kind in found and found[kind] != prefix:
                    raise ValueError(f"conflicting reference prefixes for {kind}")
                found[kind] = prefix
    return found


@dataclass(frozen=True)
class IdPrefixes:
    prefixes: dict[str, str]
    typed: frozenset[str]


def documented_id_prefixes(namespace: str, models: dict[str, dict], kinds: tuple[str, ...],
                           examples: dict[str, dict] | None = None) -> IdPrefixes | None:
    """One prefix map of the namespace's types `kinds`, retaining which types botocore supports for typed-list
    readers."""
    known = namespace_id_prefixes(namespace, models, kinds, examples)
    if known is None:
        return None
    typed = frozenset(known)
    path = ID_EXAMPLE_SOURCES.get(namespace)
    if path is None:
        return IdPrefixes(known, typed)
    source = json.loads(path.read_text(encoding="utf-8"))
    for kind, prefix in reference_id_prefixes(models, kinds, source).items():
        if kind in known and known[kind] != prefix:
            raise ValueError(f"botocore and API reference prefixes disagree for {kind}")
        known[kind] = prefix
    return IdPrefixes(known, typed)


def namespace_id_prefixes(namespace: str, models: dict[str, dict], kinds: tuple[str, ...],
                          examples: dict[str, dict] | None = None) -> dict[str, str] | None:
    """`id_prefixes` of the namespace's types `kinds`, for a namespace read by id (`reads_by_id`); None for any
    other."""
    if not reads_by_id(models):
        return None
    return id_prefixes(models, kinds, examples)


def reads_by_id(models: dict[str, dict]) -> bool:
    """Whether a namespace, by its clients' models, has its id lists read by the prefix botocore gives each type's ids
    (`id_prefixes`): one whose client speaks the EC2 protocol, whose model gives its ids no pattern to tell them apart
    by (`patterned_id_prefixes`), and whose ids its documentation and examples give with their prefix ("the instance
    ID (for example, i-0123456789abcdef0)"). ResourceArnBuilder and the condition resolver resolve each with its stored
    tags; an id of a type with no prefix keeps a wildcard entry."""
    return any("ec2" in _protocols(model) for model in models.values())


def patterned_id_prefixes(models: dict[str, dict], formats: dict[str, str],
                          acted: dict[str, list[str]]) -> dict[str, str]:
    """The literal prefix that tells the ids of types with one ARN variable apart, by type, from the operations of a
    namespace, each with the types the reference lets it act on (`acted`): the pattern of the member named as the
    variable anchors it. SSM's `managed-instance` is `managed-instance/${InstanceId}`, and `DeregisterManagedInstance`,
    which acts on it alone, takes an `InstanceId` beginning `mi-`. Its `instance` is `instance/${InstanceId}`, too, and
    every operation on one acts on both, taking `i-` and `mi-`, so it has the one the other type does not. A type left
    with several is refused, never guessed; one whose members anchor none is not read by id."""
    variables = {}
    for kind, arn in formats.items():
        named = set(VARIABLE_RE.findall(arn)) - KNOWN_VARIABLES
        if len(named) == 1:
            variables[kind] = named.pop()
    alone: dict[str, set[str]] = {}
    shared: dict[str, set[str]] = {}
    for operation, types in acted.items():
        shapes = _request_shapes(models, operation.split(":", 1)[1])
        for variable in {variables[kind] for kind in types if kind in variables} & set(shapes):
            kinds = [kind for kind in types if variables.get(kind) == variable]
            for kind in kinds:
                (alone if len(kinds) == 1 else shared).setdefault(kind, set()).update(
                    anchored_prefixes(models, shapes[variable]))
    result = {}
    for kind, several in shared.items():
        prefixes = alone.get(kind) or several - set().union(
            *(own for other, own in alone.items() if variables[other] == variables[kind]))
        if len(prefixes) > 1:
            raise ValueError(f"{kind}: model id patterns have no unambiguous prefix")
        if prefixes:
            result[kind] = next(iter(prefixes))
    return result


def anchored_prefixes(models: dict[str, dict], shape: str) -> set[str]:
    """The literal prefixes the pattern of a shape begins its alternatives with (`ID_PREFIX_RE`)."""
    return {prefix for model in models.values()
            for prefix in ID_PREFIX_RE.findall(model["shapes"].get(shape, {}).get("pattern", ""))}


def type_id_prefixes(namespaces: dict[str, list[str]], formats: dict[str, dict[str, str]], acted: dict[str, list[str]],
                     data: Path) -> dict[str, dict[str, str] | IdPrefixes]:
    """The id prefixes of each namespace's types, by namespace: `documented_id_prefixes` of one read by id
    (`reads_by_id`), `patterned_id_prefixes` of any other."""
    found: dict[str, dict[str, str] | IdPrefixes] = {}
    by_namespace: dict[str, dict[str, list[str]]] = {}
    for operation, types in acted.items():
        by_namespace.setdefault(namespace_of(operation), {})[operation] = types
    for namespace, clients in namespaces.items():
        models = load_models(data, set(clients))
        if reads_by_id(models):
            found[namespace] = documented_id_prefixes(namespace, models, tuple(sorted(formats.get(namespace, {}))),
                                                      load_examples(data, set(clients)))
        else:
            found[namespace] = patterned_id_prefixes(models, formats.get(namespace, {}), by_namespace.get(namespace, {}))
    return found


def id_targets(operation: str, types: list[str], formats: dict[str, str], models: dict[str, dict],
               known: dict[str, str] | IdPrefixes) -> dict | None:
    """An id list, in model and EC2 Query spelling, with the discriminator of each type of a namespace read by id
    (`reads_by_id`), the prefix botocore gives its ids (`id_prefixes`): the list a type's ARN variable names, when the
    request names nothing else the action acts on, or else the request's list of whatever resources it acts on
    (`Resources`, of the tagging calls). None when the request has neither, and the ordinary rules read it. A prefix
    only the vendored API reference examples give (`documented_id_prefixes`) reads the tagging calls' generic list,
    never a typed list. In any other namespace the types are those whose ids have a prefix (`patterned_id_prefixes`),
    and a list of
    their ids stands beside what else the request names (`SendCommand`'s `InstanceIds`, beside its document).
    `known` holds the prefixes of the namespace's types (`type_id_prefixes`)."""
    if isinstance(known, IdPrefixes):
        typed = known.typed
        known = known.prefixes
    else:
        typed = frozenset(known)
    found = None
    for model in models.values():
        spec = model["operations"].get(operation.split(":", 1)[1], {})
        if "input" not in spec or not ({"ec2", "json"} & set(_protocols(model))):
            continue
        members = model["shapes"][spec["input"]["shape"]].get("members", {})
        variables = {variable for kind in typed if kind in types and kind in formats
                     for variable in set(VARIABLE_RE.findall(formats[kind])) - KNOWN_VARIABLES}
        candidates = [name for name, member in members.items()
                      if _strings(model, model["shapes"][member["shape"]]) == "[]"
                      and name.lower().removesuffix("s") in {variable.lower() for variable in variables}]
        if len(candidates) > 1:
            # Lists of several types (a VPC endpoint's `RouteTableIds` and `SecurityGroupIds`) name more than one
            # thing the action acts on, which the ordinary rules read.
            continue
        listed = [name for name, member in members.items() if stem(name) == "resource"
                  and _strings(model, model["shapes"][member["shape"]]) == "[]"]
        member_name = candidates[0] if candidates else listed[0] if len(listed) == 1 else None
        member = members.get(member_name) if member_name else None
        if member is None or _strings(model, model["shapes"][member["shape"]]) != "[]":
            continue
        prefixes = {kind: prefix for kind, prefix in known.items()
                    if kind in types and kind in formats and (not candidates or kind in typed)}
        if candidates:
            # A list a type's ARN variable names holds that type's ids alone, and it is all the request acts on only
            # when the request names nothing else the action acts on: a launch's `SecurityGroupIds` sit beside its
            # image, subnet and key pair, so they are not its targets.
            listed_as = member_name.lower().removesuffix("s")
            prefixes = {kind: prefix for kind, prefix in prefixes.items()
                        if listed_as in {variable.lower() for variable in VARIABLE_RE.findall(formats[kind])}}
            others = {kind for resource in by_client(operation, models,
                                                      lambda read: read_resources(operation, types, formats, read),
                                                      formats)
                      for kind in _kinds(resource)} - set(prefixes)
            if others and "ec2" in _protocols(model):
                continue
        if not prefixes:
            continue
        for kind in prefixes:
            variables = set(VARIABLE_RE.findall(formats[kind])) - KNOWN_VARIABLES
            if len(variables) != 1:
                raise ValueError(f"{operation}: id target {kind} must have exactly one ARN variable")
        location = member.get("locationName", member_name)
        query = member.get("queryName", location[:1].upper() + location[1:])
        target = {"member": member_name + "[]", "query": query, "prefixes": prefixes}
        if found is not None and found != target:
            raise ValueError(f"{operation}: clients disagree on the id target's serialization")
        found = target
    return found


def ec2_query_members(operation: str, models: dict[str, dict], named: set[str],
                      paths: set[str] | None = None) -> dict[str, str]:
    """Wire names for the EC2 members the rules read: each top-level member of `named`, and each path of `paths` into
    a structure or a list of them, step by step, as `Step.Step`. EC2 lists use Name.N, unlike Query's Name.member.N,
    and locationName/queryName can rename a member at any depth: RunInstances' `NetworkInterfaces[].Groups[]` is sent
    as `NetworkInterface.N.SecurityGroupId.N`, so `NetworkInterface.SecurityGroupId`. The reader takes a top-level
    member a path of which is given a wire name by the given paths alone, so each other path into it is given its own,
    the same as the path: RequestSpotInstances' `LaunchSpecification.ImageId`, beside its
    `LaunchSpecification.BlockDeviceMappings[].Ebs.SnapshotId`."""
    result = {}
    for model in models.values():
        spec = model["operations"].get(operation.split(":", 1)[1], {})
        if "ec2" not in _protocols(model) or "input" not in spec:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            suffix = _strings(model, shape)
            if name not in named or suffix is None:
                continue
            wire = _ec2_wire_name(name, member)
            if suffix or wire != name:
                _put_wire(result, operation, name + suffix, wire)
        wires = {path: _ec2_wire_path(model, model["shapes"][spec["input"]["shape"]], path)
                 for path in sorted(paths or ())}
        for path, wire in wires.items():
            if wire is not None and ("[]" in path or wire != path.replace("[]", "")):
                _put_wire(result, operation, path, wire)
        renamed = {_top_member(path) for path in result if "." in path}
        for path, wire in wires.items():
            if wire is not None and _top_member(path) in renamed:
                _put_wire(result, operation, path, wire)
    return result


def _top_member(path: str) -> str:
    """The top-level member a path into the request starts from: `LaunchSpecification` for
    `LaunchSpecification.ImageId`, `NetworkInterfaces` for `NetworkInterfaces[].SubnetId`."""
    return path.split(".", 1)[0].removesuffix("[]")


def _ec2_wire_name(name: str, member: dict) -> str:
    """The name EC2's Query protocol sends a member under: its queryName, or its locationName capitalized."""
    location = member.get("locationName", name)
    return member.get("queryName", location[:1].upper() + location[1:])


def _ec2_wire_path(model: dict, shape: dict, path: str) -> str | None:
    """The wire names of the steps of a path into a structure or a list of them, ending at a string or a list of
    strings, joined by `.`; None for a path that is not one of the request's."""
    walked = _walked(model, shape, path)
    if walked is None:
        return None
    name, _, held = walked[-1]
    return ".".join(_ec2_wire_name(step, member) for step, member, _ in walked) \
        if _strings(model, held) == path.split(".")[-1][len(name):] else None


def _walked(model: dict, shape: dict, path: str) -> list[tuple[str, dict, dict]] | None:
    """Each step of a path into a structure or a list of them, its name, botocore member and the shape it holds, each
    step but the last holding a structure, or a list of them where the step ends in `[]`; None for a path that is not
    one of the request's."""
    steps = path.split(".")
    walked = []
    for index, step in enumerate(steps):
        name = step.removesuffix("[]")
        member = shape.get("members", {}).get(name)
        if member is None:
            return None
        held = model["shapes"][member["shape"]]
        walked.append((name, member, held))
        if index == len(steps) - 1:
            return walked
        if step.endswith("[]") != (held["type"] == "list"):
            return None
        shape = model["shapes"][held["member"]["shape"]] if held["type"] == "list" else held
        if shape["type"] != "structure":
            return None
    return None


# A string member's documentation saying the request gives several values in it separated by commas: a spot fleet's
# `SubnetId`, "To specify multiple subnets, separate them using commas", and a fleet override's, "Separate multiple
# subnet IDs using commas".
SEPARATED_RE = re.compile(r"\bseparate (?:them|multiple [a-z ]+?) using commas\b")


def separated_members(operation: str, models: dict[str, dict], resources: list[dict]) -> dict[str, str]:
    """The members filling a variable of the operation's resources that hold a string botocore documents as giving
    several values separated by commas (`SEPARATED_RE`), by their path, each with that separator: RequestSpotFleet's
    `SpotFleetRequestConfig.LaunchSpecifications[].SubnetId`, each of whose subnets the request launches into."""
    paths = {path for resource in resources for path in (resource.get("fill") or {}).values()}
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation.split(":", 1)[1], {})
        if "input" not in spec:
            continue
        for path in sorted(paths):
            walked = _walked(model, model["shapes"][spec["input"]["shape"]], path)
            if walked is not None and not path.endswith("[]") and walked[-1][2]["type"] == "string" \
                    and SEPARATED_RE.search(_lead_text(walked[-1][1].get("documentation"))):
                found[path] = ","
    return found


def _put_wire(result: dict[str, str], operation: str, path: str, wire: str) -> None:
    if path in result and result[path] != wire:
        raise ValueError(f"{operation}: clients disagree on {path}'s EC2 Query name")
    result[path] = wire


# A path into a structure or a list of them, any deep: `Name.Field`, `Name[].Field`, `Name[].Field[]`.
NESTED_PATH_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\[])?(?:\.[A-Za-z][A-Za-z0-9_]*(?:\[])?)+")


def _paths(value: object) -> set[str]:
    """The paths into a structure or a list of them an operation's resources read: every key and string they hold
    that is one, `Name.Field`, `Name[].Field` or `Name[].Field[]`, any deep."""
    if isinstance(value, dict):
        return set().union(*(_paths(key) | _paths(item) for key, item in value.items())) if value else set()
    if isinstance(value, list):
        return set().union(*(_paths(item) for item in value)) if value else set()
    return {value} if isinstance(value, str) and NESTED_PATH_RE.fullmatch(value) else set()


# A list a Query request sends its members of under botocore's name for them (`queryLists`), by its path past the
# lists before it, and that name.
QUERY_LIST_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:(?:\[])?\.[A-Za-z][A-Za-z0-9_]*)*")
NAME_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*")
# A member path holding a list (`Name[]`, `Name[].Field[]`), as a resource's fill, find, ARN, condition or default
# names it.
LIST_PATH_RE = re.compile(r"[A-Za-z][A-Za-z0-9_]*(?:\[]|\{})?(?:\.[A-Za-z][A-Za-z0-9_]*(?:\[]|\{})?)*")


def _list_paths(value: object) -> set[str]:
    """The member paths through a list an operation's resources read: every key and string they hold that is one and
    names a list on its way, `Name[]`, `Name[].Field` or `Name.Field[]`, any deep."""
    if isinstance(value, dict):
        return set().union(*(_list_paths(key) | _list_paths(item) for key, item in value.items())) if value else set()
    if isinstance(value, list):
        return set().union(*(_list_paths(item) for item in value)) if value else set()
    return {value} if isinstance(value, str) and "[]" in value and LIST_PATH_RE.fullmatch(value) else set()


def query_list_members(operation: str, models: dict[str, dict], paths: set[str]) -> dict[str, str]:
    """The name botocore gives the members of each list a path of `paths` passes through, by the list's path, for a
    Query request, where an SDK sends a list's members under that name (its shape's member's `locationName`) rather
    than `member`: GetClusterCredentials' `DbGroups[]` as `DbGroups.DbGroup.N`, so `{"DbGroups": "DbGroup"}`, and
    CreateReplicationGroup's `NodeGroupConfiguration[].ReplicaOutpostArns[]` as
    `NodeGroupConfiguration.NodeGroupConfiguration.N.ReplicaOutpostArns.OutpostArn.N`. Nothing for a request of
    another protocol, a list whose members are sent as `member`, or a flattened one."""
    result: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation.split(":", 1)[1], {})
        if "query" not in _protocols(model) or "input" not in spec:
            continue
        for path in sorted(paths):
            shape = model["shapes"][spec["input"]["shape"]]
            steps: list[str] = []
            for step in path.split("."):
                matched = _PATH_STEP_RE.match(step)
                structure = matched is not None and shape.get("type") == "structure"
                member = shape.get("members", {}).get(matched.group(1)) if structure else None
                if member is None:
                    break
                steps.append(matched.group(1))
                shape = model["shapes"][member["shape"]]
                if matched.group(2) == "[]" and shape.get("type") == "list":
                    name = shape["member"].get("locationName")
                    if name is not None and name != "member" and not shape.get("flattened"):
                        result[".".join(steps)] = name
                    steps[-1] += "[]"
                    shape = model["shapes"][shape["member"]["shape"]]
                elif matched.group(2):
                    break
    return dict(sorted(result.items()))


def entry_for(operation: str, upstream: dict, formats: dict[str, str], models: dict[str, dict],
              known: dict[str, str] | IdPrefixes, forwarded: dict[str, dict] | None = None,
              routed: list[dict] | None = None) -> dict:
    """What the file says for one operation, `known` being the id prefixes of its namespace's types
    (`type_id_prefixes`), `forwarded` what the file records of each action a `MEASURED` entry names, and `routed` the
    resources its routes name where AWS authorizes them as their method (`routed_resources`), which are then its
    resources. `upstream` gives, for a namespace with vendored permissions, the resource types of the actions they may
    name (`actions`)."""
    types = upstream["types"] or []
    members = request_members(models, operation.split(":", 1)[1])
    patterns = string_patterns(models, operation.split(":", 1)[1])
    arn_members = pattern_arn_members(patterns, types)
    targets = id_targets(operation, types, formats, models, known)
    prefixes = known if isinstance(known, dict) else {}
    if targets is not None and reads_by_id(models):
        # What a target-read create makes is read as every create's is: the types its targets read are named.
        made = with_required_made([{"types": sorted(targets["prefixes"])}], operation,
                                  required_types(upstream["action"], types))[1:]
        return {"action": upstream["action"], "types": types, "resources": made, "targets": targets}
    actions = None
    if routed is not None:
        resources = routed
    else:
        resources = by_client(operation, models, lambda read: read_resources(operation, types, formats, read), formats)
        resources = with_examples(resources, operation, types, formats, models)
        resources = with_source_resource_ids(resources, operation, types, formats, models)
        resources = with_batch_entries(resources, operation, upstream["action"], types, formats, models)
        resources = with_documented_creation(resources, operation, types, formats, models)
        resources = with_made(resources, operation, formats, models)
        resources = with_named_within(resources, operation, types, formats, models)
        resources = with_new_one(resources, operation, types, formats, models)
        resources = with_recorded_mints(resources, operation)
        resources = with_answered_token(resources, operation, types, models)
        resources = with_answered_iterator(resources, operation, types, models)
        required = required_types(upstream["action"], types)
        if required:
            name = operation.split(":", 1)[1]
            resources = with_record_through(resources, formats, record_reached(models, name, types), required)
            resources = record_described(models, name, resources, types)
            resources = with_lookup_find(resources, types, formats,
                                         {**prefixed_record_keys(models, name), **record_lookup_keys(models, name),
                                          **lookup_keys(models, name)}, required, operation)
        source = load_permission_source(namespace_of(operation))
        known = {upstream["action"]: types, **(upstream.get("actions") or {})}
        if source is not None and "permissions" in source:
            name = operation.split(":", 1)[1]
            row = next((found for found in source["permissions"] if found["operation"] == name), None)
            resources, actions = permission_resources(operation, upstream["action"], resources, row, known, formats,
                                                      models)
            resources = with_from_metadata(resources, operation,
                                           [found for found in source["fromMetadata"] if found["operation"] == name],
                                           models)
            resources = with_both_regions(resources, operation, upstream["action"], row, types, models)
            named = named_resources(source["identifiers"], formats)
            resources = [dict(resource, partialArn=True) if resource.get("type") in named
                         and len(resource.get("fill") or {}) == 1 else resource for resource in resources]
        if source is not None and "callerPermissions" in source:
            resources, actions = caller_permission_resources(operation, resources, source["callerPermissions"], known,
                                                             formats, models)
        if source is not None and "groups" in source:
            # --check, which reads no Service Reference, takes the actions the file records for the operation.
            authorized = set(upstream.get("authorized") or known)
            # The resources a description names, for a request naming nothing the rules read, are the group's to pick
            # from, never read on their own.
            described = [] if resources else described_resources(models, operation, types, formats)
            grouped, actions = group_permission_resources(operation, upstream["action"], resources + described,
                                                          source, known, authorized)
            resources = grouped if actions is not None else resources
        if source is not None and "required" in source:
            # --check, which reads no Service Reference, takes the actions the file records for the operation.
            authorized = set(upstream.get("authorized") or known)
            resources, actions = required_permission_resources(operation, upstream["action"], resources, source,
                                                               known, authorized)
        if source is not None and "minimumPermissions" in source:
            # --check, which reads no Service Reference, takes the actions the file records for the operation.
            authorized = set(upstream.get("authorized") or known)
            resources, actions = minimum_permission_resources(operation, upstream["action"], resources, source,
                                                              known, authorized, models)
        if source is not None and "apiPermissions" in source:
            # --check, which reads no Service Reference, takes the actions the file records for the operation.
            authorized = set(upstream.get("authorized") or known)
            resources, actions = api_permission_resources(operation, upstream["action"], resources, source, known,
                                                          authorized, models)
        for key, reading in (("actionTable", action_table_resources), ("policyNotes", policy_note_resources)):
            if source is None or key not in source:
                continue
            # --check, which reads no Service Reference, takes the actions the file records for the operation.
            authorized = set(upstream.get("authorized") or known)
            resources, read = reading(operation, upstream["action"], resources, source, known, authorized, formats,
                                      models)
            if read is not None:
                if actions is not None:
                    raise ValueError(f"{operation}: checked as {sorted(actions)} already, and as its {key}'s actions "
                                     f"too")
                actions = read
        if source is not None and "qualifiedResources" in source:
            resources = qualified_resources(operation, upstream["action"], resources, source, formats, members,
                                            models)
        clauses = documented_clauses(models, operation.split(":", 1)[1])
        if clauses:
            if actions is not None:
                raise ValueError(f"{operation}: checked as {sorted(actions)} already, and as its botocore "
                                 f"documentation's actions too")
            # --check, which reads no Service Reference, takes the actions the file records for the operation.
            authorized = set(upstream.get("authorized") or known)
            resources, actions = documented_clause_resources(operation, upstream["action"], resources, clauses, known,
                                                             authorized, formats, models)
        # --check, which reads no Service Reference, takes the actions the file records for the operation.
        named_after = member_named_actions(models, operation, set(upstream.get("authorized") or known))
        if named_after:
            resources, actions = member_named_resources(operation, upstream["action"], resources, actions,
                                                        named_after, known, formats, models)
        if source is not None and "authorizedAgainst" in source:
            resources = authorized_against_resources(upstream["action"], resources, source["authorizedAgainst"])
        if source is not None and "aliases" in source:
            if actions is not None:
                raise ValueError(f"{operation}: checked as {sorted(actions)} already, and as an alias's action too")
            resources, actions = alias_resources(operation, upstream["action"], resources, source["aliases"], known,
                                                 models)
        if source is not None and "arnExamples" in source:
            resources = with_empty_variables(resources, source["arnExamples"], formats)
        omitted = member_sentences(operation, "omitted")
        unrequired = member_sentences(operation, "unrequired")
        if omitted or unrequired:
            resources = with_omitted_values(operation, resources, omitted, unrequired, types)
        specified = member_sentences(operation, "specified")
        if specified:
            resources = with_specified_resources(operation, upstream["action"], resources, types, formats, specified,
                                                 models)
        identified = member_sentences(operation, "identified")
        if identified:
            resources = with_identified_resources(operation, resources, types, formats, identified, models)
        if source is not None and "partiql" in source:
            each = item_resources(operation, item_actions(source, namespace_of(operation)), known, formats, models) \
                or statement_resources(operation, source, known, formats, models)
            if each:
                resources = each
                actions = {action: known[action] for action in dict.fromkeys(row["action"] for row in each)}
        if source is not None and "arns" in source:
            name = operation.split(":", 1)[1]

            def of_operation(key: str) -> list[dict]:
                return [found for found in source[key] if found["operation"] == name]

            resources = with_paths(resources, operation, source["arns"], formats, models)
            resources = with_renames(resources, operation, of_operation("bothNames"), source["arns"], formats, models)
            resources = with_signing_user(resources, operation, types, of_operation("signingUser"), models)
            resources = with_same_as_arn(resources, operation, types, of_operation("sameAsArn"), formats, models)
            resources = with_formats(resources, operation, types, of_operation("formats"), models)
        if namespace_of(operation) == "ssm" and source is not None:
            resources = session_permissions(resources, operation, source, types, formats, models, prefixes)
        resources = with_node_ids(resources, operation, types, prefixes, models)
        resources = with_one_of(operation, upstream["action"], resources, types, formats, models)
    uses = MEASURED.get(operation, (None, ""))[0]
    # An entry naming only another action AWS checks gives the operation no resources of its own.
    if uses is not None and not (uses and all("action" in use for use in uses)):
        resources = measured_resources(operation, types, formats, resources)
    resources = without_passed_roles(resources, operation)
    resources = without_named_by_own_arn(resources)
    resources = with_required_made(resources, operation, required_types(upstream["action"], types), models)
    resources = with_used(resources, scenario_types(upstream["action"], types)
                          | defined_types(models, operation.split(":", 1)[1], types, resources))
    # Last, so a type the create makes, or a scenario uses, keeps that row: CreateImage makes the snapshots of its
    # instance's volumes whatever snapshot a mapping names.
    resources = with_map_fields(resources, types, formats, held_fields(models, operation.split(":", 1)[1]))
    entry = {"action": upstream["action"], "types": types, **({"actions": actions} if actions else {}),
             "resources": resources}
    unread = body_only_identifiers(types, formats, resources, models, operation.split(":", 1)[1])
    if unread:
        entry["unread"] = unread
    if targets is not None:
        entry["targets"] = targets
    creates = creates_for(operation, types, formats, members)
    if creates:
        entry["creates"] = creates
    makes = without_passed_roles(with_recorded_mints(routed_makes(
        operation, types, routed, formats, models, upstream["action"]) if routed is not None else makes_for(
        operation, types, formats, members, arn_members, path_labels(models, operation.split(":", 1)[1]),
        alias_members(models, operation.split(":", 1)[1]), models, upstream["action"]), operation), operation)
    if makes:
        entry["makes"] = makes
    named = _named(resources) | _named(creates) | _named(makes)
    query_members = ec2_query_members(operation, models, named, _paths(resources) | _paths(creates) | _paths(makes))
    if query_members:
        entry["ec2Query"] = query_members
    separated = separated_members(operation, models, resources)
    if separated:
        entry["separated"] = separated
    query_lists = query_list_members(operation, models, _list_paths(resources) | _list_paths(creates)
                                     | _list_paths(makes))
    if query_lists:
        entry["queryLists"] = query_lists
    shared, apart = located_members(models, operation.split(":", 1)[1])
    located = {member: where for member, where in shared.items() if member in named}
    if located:
        entry["located"] = located
    located_apart = {client: kept for client, found in apart.items()
                     if (kept := {member: where for member, where in found.items() if member in named})}
    if located_apart:
        entry["locatedApart"] = located_apart
    if operation in measured_actions():
        entry["forwarded"] = forwarded_for(operation, types, models, forwarded or {})
    inherits = inherits_for(operation, types, resources, models)
    if inherits:
        entry["inherits"] = inherits
    return wire_named(entry, models, operation.split(":", 1)[1])


def inherits_for(operation: str, types: list[str], resources: list[dict], models: dict[str, dict]) -> dict | None:
    """The thing a member of the operation's request names whose parameters the request takes where it gives none of
    its own (`INHERITS_RE`), in a namespace `INHERITED_PARAMETER_SOURCES` grants: the member, the type the thing is,
    which the action acts on and a resource fills from a member the thing is named by, the paths of those members (its
    id, its name and its version), and the request's top-level members named as the thing's data's
    (`inherited_members`). None where the request has no such member."""
    namespace, name = operation.split(":", 1)
    if namespace not in INHERITED_PARAMETER_SOURCES:
        return None
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec:
            continue
        shapes = model["shapes"]
        request = shapes[spec["input"]["shape"]].get("members", {})
        for member, ref in request.items():
            found = INHERITS_RE.search(_lead_text(ref.get("documentation")))
            shape = shapes[ref["shape"]]
            if found is None or shape.get("type") != "structure":
                continue
            kind = found.group("thing").replace(" ", "-")
            names = [f"{member}.{field}" for field in shape.get("members", {})]
            members = inherited_members(model, kind, set(request) - {member})
            if kind in types and members and any(
                    resource.get("type") == kind and set(resource.get("fill", {}).values()) & set(names)
                    for resource in resources):
                return {"member": member, "type": kind, "names": names, "members": members}
    return None


def inherited_members(model: dict, kind: str, request: set[str]) -> list[str]:
    """The members of `request` named as members of the data a thing of the type holds: of the structures the request
    of the type's create holds (`CreateLaunchTemplate`'s), the one sharing the most names with `request`
    (`LaunchTemplateData`), where it shares more than one."""
    create = model["operations"].get("Create" + "".join(word.capitalize() for word in kind.split("-")))
    if create is None or "input" not in create:
        return []
    shapes = model["shapes"]
    top = shapes[create["input"]["shape"]]
    candidates = [top] + [shapes[ref["shape"]] for ref in top.get("members", {}).values()
                          if shapes[ref["shape"]].get("type") == "structure"]
    shared = max((sorted(request & set(shape.get("members", {}))) for shape in candidates), key=len)
    return shared if len(shared) > 1 else []


def inherited_keys(documents: list[dict], operations: dict[str, dict]) -> dict[str, dict[str, dict]]:
    """The keys a request using a thing whose parameters it takes (an operation's `inherits`) gives the resources it is
    checked on, by namespace and the thing's type, from the namespace's vendored source
    (`INHERITED_PARAMETER_SOURCES`): a key whose row says it holds "the ARN of a <thing>" is `arn`, the thing's ARN; one
    whose row says it holds whether users are able to override resources "specified in the <thing>" is `specified`,
    true on a resource the thing gives the request, or the request makes, and false on one the request names itself.
    Each with the resource types the Service Reference gives the key."""
    things = {(namespace_of(operation), entry["inherits"]["type"])
              for operation, entry in operations.items() if "inherits" in entry}
    found: dict[str, dict[str, dict]] = {}
    for document in documents:
        namespace = document["Name"]
        if namespace not in INHERITED_PARAMETER_SOURCES:
            continue
        rows = json.loads(INHERITED_PARAMETER_SOURCES[namespace].read_text(encoding="utf-8"))["keys"]
        held = {resource["Name"]: set(resource.get("ConditionKeys", [])) for resource in document.get("Resources", [])}
        for kind in sorted(kind for of, kind in things if of == namespace):
            words = kind.replace("-", " ")
            keys = {}
            for row in rows:
                value = "arn" if row.get("arnOf") == words else "specified" if row.get("specifiedIn") == words else None
                holders = sorted(name for name, keys_held in held.items() if row["key"] in keys_held)
                if value and holders:
                    keys[row["key"]] = {"value": value, "types": holders}
            if keys:
                found.setdefault(namespace, {})[kind] = dict(sorted(keys.items()))
    return found


def inherited_as(documents: list[dict], operations: dict[str, dict]) -> dict[str, dict]:
    """The action each operation is checked as on the resources each of its launches takes from a thing its request
    names, with the thing's type, from its namespace's vendored source (`INHERITED_PARAMETER_SOURCES`' `actions`:
    CreateFleet's "you must include the resources in the RunInstances action statement"): where the operation's action
    acts on the thing's type, the action named is one the Service Reference lists and does not give among the
    operation's AuthorizedActions, and the file's operation of that name takes the parameters of a thing of the type
    (its `inherits`), whose resources read those such a thing gives. With them, as `uses`, the types that action's
    rows read as used (`with_used`) that the same source lists among the resources such a thing specifies
    (`specified`: "the resources specified in a launch template: ... volumes, key pairs, network interfaces, and
    security groups"), each named as its type with spaces for hyphens and an "s", on which each launch is checked as
    that action too: none where the source lists none."""
    authorized = authorized_by(documents)
    found: dict[str, dict] = {}
    for document in documents:
        namespace = document["Name"]
        if namespace not in INHERITED_PARAMETER_SOURCES:
            continue
        listed = {f"{namespace}:{action['Name']}" for action in document.get("Actions", [])}
        source = json.loads(INHERITED_PARAMETER_SOURCES[namespace].read_text(encoding="utf-8"))
        for row in source.get("actions", []):
            own, checked = f"{namespace}:{row['action']}", f"{namespace}:{row['checkedAs']}"
            kind = row["thing"].replace(" ", "-")
            if checked not in listed or operations.get(checked, {}).get("inherits", {}).get("type") != kind:
                continue
            named = {resource for listing in source.get("specified", []) if listing["thing"] == row["thing"]
                     for resource in listing["resources"]}
            uses = sorted({resource["type"] for resource in operations[checked].get("resources", [])
                           if resource.get("used") and f"{resource['type'].replace('-', ' ')}s" in named})
            for operation, entry in operations.items():
                if entry["action"] == own and kind in entry["types"] \
                        and checked not in authorized.get(operation, set()):
                    found[operation] = {"action": checked, "type": kind, **({"uses": uses} if uses else {})}
    return dict(sorted(found.items()))


def _valid_inherited_as(inherited: object, operations: dict[str, dict]) -> bool:
    """Whether `inherited` gives operations of the file each an action of their namespace, the file's operation of
    that name taking the parameters of a thing of the type, which the operation acts on, and, where it gives `uses`,
    types sorted and apart that the action's rows read as used (`inherited_as`)."""
    def takes(action: str, kind: str) -> bool:
        entry = operations.get(action)
        return isinstance(entry, dict) and isinstance(entry.get("inherits"), dict) and entry["inherits"].get(
            "type") == kind

    def used(action: str, kinds: object) -> bool:
        resources = operations.get(action, {}).get("resources", [])
        return isinstance(kinds, list) and bool(kinds) and kinds == sorted(set(kinds)) and all(
            any(isinstance(resource, dict) and resource.get("used") and resource.get("type") == kind
                for resource in resources) for kind in kinds)

    return isinstance(inherited, dict) and list(inherited) == sorted(inherited) and all(
        isinstance(operations.get(operation), dict) and isinstance(operations[operation].get("types"), list)
        and namespace_of(operation) in INHERITED_PARAMETER_SOURCES
        and isinstance(spec, dict) and set(spec) - {"uses"} == {"action", "type"}
        and isinstance(spec["action"], str) and OPERATION_RE.match(spec["action"]) is not None
        and namespace_of(spec["action"]) == namespace_of(operation)
        and isinstance(spec["type"], str) and spec["type"] in operations[operation]["types"]
        and takes(spec["action"], spec["type"])
        and ("uses" not in spec or used(spec["action"], spec["uses"]))
        for operation, spec in inherited.items())


JSON_PROTOCOLS = frozenset({"json", "rest-json"})
_PATH_STEP_RE = re.compile(r"^([A-Za-z][A-Za-z0-9_]*)((?:\[]|\{})?)$")


def wire_path(path: str, models: dict[str, dict], operation: str) -> str:
    """The body member path as a JSON request carries it, each member by its botocore `locationName` where one renames
    it (MSK's `Name` is `name` on the wire, `ConfigurationInfo.Arn` is `configurationInfo.arn`), which is what its
    handler reads; unchanged where any client of the operation is not JSON, the clients disagree, or the path is not
    one of body members (a member its path or query locates keeps its botocore name, as `located` names it)."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        protocols = set(model["metadata"].get("protocols") or [model["metadata"].get("protocol")])
        if not protocols <= JSON_PROTOCOLS:
            return path
        shape = model["shapes"][spec["input"]["shape"]]
        steps = []
        for index, step in enumerate(path.split(".")):
            matched = _PATH_STEP_RE.match(step)
            member = shape.get("members", {}).get(matched.group(1)) if matched and shape.get("type") == "structure" \
                else None
            if member is None or index == 0 and member.get("location") is not None:
                return path
            steps.append(member.get("locationName", matched.group(1)) + matched.group(2))
            shape = model["shapes"][member["shape"]]
            if matched.group(2) == "[]" and shape.get("type") == "list":
                shape = model["shapes"][shape["member"]["shape"]]
            elif matched.group(2) == "{}" and shape.get("type") == "map":
                shape = model["shapes"][shape["value"]["shape"]]
            elif matched.group(2):
                return path
        found.add(".".join(steps))
    return found.pop() if len(found) == 1 else path


def wire_named(entry: dict, models: dict[str, dict], operation: str) -> dict:
    """The entry with each body member path it reads named as a JSON request carries it (`wire_path`): a resource's ARN,
    `through`, account, statement, path, fills and finds, the members its conditions, defaults and `arnOf` name (not
    `fixed`, which names ARN variables), and the entry's creates, makes, forwarded uses and unread members. A
    request is read as it is sent, so a member read by its botocore name where the wire renames it would never be
    found, and a body naming both would be checked on one and handled on the other."""
    def wire(path):
        return wire_path(path, models, operation) if isinstance(path, str) else path

    def keyed(names):
        return {wire(key): value for key, value in names.items()} if isinstance(names, dict) else names

    def resource(row: dict) -> dict:
        row = dict(row)
        for key in ("arn", "through", "account", "statement", "path"):
            if key in row:
                row[key] = wire(row[key])
        if isinstance(row.get("fill"), dict):
            row["fill"] = {variable: wire(member) for variable, member in row["fill"].items()}
        if isinstance(row.get("find"), list):
            row["find"] = [wire(member) for member in row["find"]]
        for key in ("when", "unless", "whenDefault", "unlessDefault", "arnOf", "defaults"):
            if key in row:
                row[key] = keyed(row[key])
        return row

    entry = dict(entry, resources=[resource(row) for row in entry["resources"]])
    for key in ("creates", "makes"):
        if key in entry:
            entry[key] = [resource(row) for row in entry[key]]
    if "forwarded" in entry:
        entry["forwarded"] = [dict(use, member=wire(use["member"])) for use in entry["forwarded"]]
    if "unread" in entry:
        entry["unread"] = [wire(member) for member in entry["unread"]]
    return entry


def body_only_identifiers(types: list[str], formats: dict[str, str], resources: list[dict], models: dict[str, dict],
                          name: str) -> list[str]:
    """The members of a request whose body the reader does not read (`LOCATED_ONLY_PROTOCOLS`) that name what a type
    of the action acts on, by a shape named as the type and `Key`, where the members it does read leave the type's own
    variable open: S3's DeleteObjects names each object it deletes in `Delete.Objects[].Key`, an `ObjectKey`. Read on
    the rest of its request, such an operation would be checked on what it names in none of its body (`unread`)."""
    found: list[str] = []
    for model in (model for _, model in sorted(models.items())):
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec or _reading(model) != "located":
            continue
        for kind in types:
            variables = [variable for variable in VARIABLE_RE.findall(formats.get(kind, ""))
                         if variable not in KNOWN_VARIABLES and stem(variable) == stem(kind)]
            if not variables or any(set(variables) <= set(resource.get("fill", {})) for resource in resources
                                    if kind in _kinds(resource)):
                continue
            for path, shape in _body_members(model, spec["input"]["shape"]):
                if stem(shape) == stem(kind) + "key" and path not in found:
                    found.append(path)
    return found


def _body_members(model: dict, shape_name: str, prefix: str = "", depth: int = 0) -> list[tuple[str, str]]:
    """The members of a request's body, at any depth up to five, as `Outer.List[].Member` paths, with the shape each
    holds."""
    shape = model["shapes"][shape_name]
    found: list[tuple[str, str]] = []
    if depth > 4:
        return found
    if shape["type"] == "structure":
        for member, ref in shape.get("members", {}).items():
            if ref.get("location") in ("uri", "querystring", "header", "headers"):
                continue
            found.append((prefix + member, ref["shape"]))
            found += _body_members(model, ref["shape"], prefix + member + ".", depth + 1)
    elif shape["type"] == "list":
        found += _body_members(model, shape["member"]["shape"], prefix.removesuffix(".") + "[].", depth + 1)
    return found


def measured_resources(operation: str, types: list[str], formats: dict[str, str], derived: list[dict]) -> list[dict]:
    """The resources `MEASURED` gives the operation, refused unless its admission rules hold: its evidence links to
    the measurement, the Service Reference lists none of its types for the action, each has an ARN format, and the
    rules, which gave `derived`, do not already give them."""
    resources = [resource for resource in MEASURED[operation][0] if "action" not in resource]
    evidence = MEASURED[operation][1]
    kinds = {kind for resource in resources for kind in _kinds(resource)}
    if "https://" not in evidence:
        raise ValueError(f"MEASURED gives {operation} with no link to the measurement of AWS it rests on")
    listed = sorted(kinds & set(types))
    if listed:
        raise ValueError(f"MEASURED gives {operation} {listed}, which the Service Reference lists for its action: "
                         f"the rules read those, so a measurement of them belongs in a rule")
    unknown = sorted(kinds - set(formats))
    if unknown:
        raise ValueError(f"MEASURED gives {operation} {unknown}, which have no ARN format in the Service Reference")
    if derived == resources:
        raise ValueError(f"MEASURED gives {operation} what the rules already give: take it out")
    return resources


def measured_actions() -> dict[str, tuple[list[dict], str]]:
    """The `MEASURED` entries naming another action AWS checks the caller for, by operation, with their evidence."""
    return {operation: ([use for use in uses if "action" in use], evidence)
            for operation, (uses, evidence) in MEASURED.items() if any("action" in use for use in uses)}


def forwarded_actions(documents: list[dict]) -> dict[str, dict]:
    """For each action a `MEASURED` entry names, what the Service Reference gives it: the one resource type it acts
    on, that type's ARN format, and its namespace's `ViaService` condition key where the reference lists that for the
    action."""
    by_name = {document["Name"]: document for document in documents}
    found: dict[str, dict] = {}
    for action in sorted({use["action"] for uses, _ in measured_actions().values() for use in uses}):
        namespace, name = action.split(":", 1)
        document = by_name.get(namespace, {})
        listed = next((entry for entry in document.get("Actions", []) if entry["Name"] == name), None)
        if listed is None:
            raise ValueError(f"MEASURED names {action}, which the Service Reference does not list")
        kinds = [resource["Name"] for resource in listed.get("Resources") or []]
        formats = arn_formats([document], {namespace}).get(namespace, {})
        if len(kinds) != 1 or kinds[0] not in formats \
                or len(set(VARIABLE_RE.findall(formats[kinds[0]])) - KNOWN_VARIABLES) != 1:
            raise ValueError(f"MEASURED names {action}, which acts on {kinds}, not one resource type whose ARN format "
                             f"has one variable of its own")
        entry = {"type": kinds[0], "format": formats[kinds[0]]}
        if f"{namespace}:ViaService" in (listed.get("ActionConditionKeys") or []):
            entry["viaService"] = f"{namespace}:ViaService"
        found[action] = entry
    return found


def authorized_by(documents: list[dict]) -> dict[str, set[str]]:
    """The actions the Service Reference lists each operation as authorized by, as `<namespace>:<Operation>`."""
    return {f"{document['Name']}:{operation['Name']}": {f"{action['Service']}:{action['Name']}"
                                                         for action in operation.get("AuthorizedActions") or []}
            for document in documents for operation in document.get("Operations", [])}


def check_forwarded(authorized: dict[str, set[str]]) -> None:
    """The rules for a `MEASURED` entry naming another action that do not need botocore: it links to its evidence,
    and names no action the
    Service Reference lists for its operation, which a rule would read instead."""
    for operation, (uses, evidence) in sorted(measured_actions().items()):
        if "https://" not in evidence:
            raise ValueError(f"MEASURED gives {operation} with no link to the evidence of AWS it rests on")
        listed = sorted({use["action"] for use in uses} & authorized.get(operation, set()))
        if listed:
            raise ValueError(f"MEASURED gives {operation} {listed}, which the Service Reference lists for it: "
                             f"a rule reads those, so take it out")


def record_member(models: dict[str, dict], kind: str, word: str) -> str | None:
    """The member named `word`, whatever its case, of botocore's record of the type: the structure named after it
    (Redshift's and Redshift Serverless' `Snapshot`, `KmsKeyId` and `kmsKeyId`)."""
    record = re.sub(r"[^a-z0-9]", "", kind.lower())
    for model in models.values():
        for name, shape in model["shapes"].items():
            if shape.get("type") == "structure" and name.lower() == record:
                member = next((member for member in shape.get("members", {}) if member.lower() == word.lower()), None)
                if member is not None:
                    return member
    return None


def forwarded_for(operation: str, types: list[str], models: dict[str, dict], actions: dict[str, dict]) -> list[dict]:
    """What the operation's service asks another to do as the caller (`MEASURED`): each action, on the resource
    botocore's record of `of` holds in the member named after the action's namespace and the variable of the format
    of the type it acts on (`kms` and `${KeyId}`, a snapshot's `KmsKeyId`), sent from the operation's endpoint prefix."""
    uses, _ = measured_actions()[operation]
    prefixes = {model.get("metadata", {}).get("endpointPrefix") for model in models.values()}
    if len(prefixes) != 1 or None in prefixes:
        raise ValueError(f"MEASURED gives {operation}, whose clients have no one endpoint prefix")
    endpoint = next(iter(prefixes))
    found = []
    for use in uses:
        action = actions.get(use["action"])
        if action is None:
            raise ValueError(f"MEASURED gives {operation} {use['action']}, for which the file records no type")
        if use["of"] not in types:
            raise ValueError(f"MEASURED gives {operation} {use['action']} on what a {use['of']} holds, no type its "
                             f"action acts on")
        variable = next(iter(set(VARIABLE_RE.findall(action["format"])) - KNOWN_VARIABLES))
        member = record_member(models, use["of"], namespace_of(use["action"]) + variable)
        if member is None:
            raise ValueError(f"MEASURED gives {operation} {use['action']} on what a {use['of']} holds, which "
                             f"botocore's record of it has no {namespace_of(use['action'])}{variable} member for")
        found.append({"action": use["action"], "of": use["of"], "member": member, "endpoint": endpoint})
    return found


def load_statement_sources() -> dict[str, dict]:
    """Each operation's vendored statement source (`STATEMENT_SOURCES`)."""
    return {operation: json.loads(path.read_text(encoding="utf-8")) for operation, path in STATEMENT_SOURCES.items()}


def load_role_statement_sources() -> dict[str, dict]:
    """Each service's vendored role statement source (`ROLE_STATEMENT_SOURCES`)."""
    return {namespace: json.loads(path.read_text(encoding="utf-8"))
            for namespace, path in ROLE_STATEMENT_SOURCES.items()}


def source_actions(sources: dict[str, dict], role_sources: dict[str, dict] | None = None) -> list[str]:
    """Every action the statement sources' policies name, and the role statement sources' examples'."""
    return sorted({action for source in sources.values() for row in source["statements"].values()
                   for statement in row["policy"] for action in statement["Action"]}
                  | {action for source in (role_sources or {}).values() for example in source["examples"]
                     for statement in example["policy"] for action in statement["actions"]})


def statement_actions(documents: list[dict], sources: dict[str, dict],
                      role_sources: dict[str, dict] | None = None) -> dict[str, list[str]]:
    """For each action the statement sources name, the resource types the Service Reference gives it."""
    by_name = {document["Name"]: document for document in documents}
    found: dict[str, list[str]] = {}
    for action in source_actions(sources, role_sources):
        namespace, name = action.split(":", 1)
        listed = next((entry for entry in by_name.get(namespace, {}).get("Actions", []) if entry["Name"] == name),
                      None)
        if listed is None:
            raise ValueError(f"a statement source names {action}, which the Service Reference does not list")
        found[action] = sorted(resource["Name"] for resource in listed.get("Resources") or [])
    return found


def example_type(arn: str, formats: dict[str, str], statement: str) -> tuple[str, dict[str, str]]:
    """The one resource type whose ARN format an example ARN matches, and the value it gives each variable of its own."""
    matches = []
    for kind, arn_format in formats.items():
        variables = VARIABLE_RE.findall(arn_format)
        pieces = VARIABLE_RE.split(arn_format)[::2]
        match = re.fullmatch("([^:/]+)".join(re.escape(piece) for piece in pieces), arn)
        if match:
            matches.append((kind, {variable: match.group(index + 1) for index, variable in enumerate(variables)
                                   if variable not in KNOWN_VARIABLES}))
    if len(matches) != 1:
        raise ValueError(f"the policy the page gives {statement} names {arn}, which is "
                         f"{'no' if not matches else 'more than one'} resource type's ARN format")
    return matches[0]


def statement_requests(source: dict, actions: dict[str, list[str]],
                       formats: dict[str, dict[str, str]]) -> dict[str, list[dict]]:
    """The requests each statement of a vendored source makes: each action of its example policy, on each resource of
    the same policy statement of a type the Service Reference gives the action (`actions`), as the type whose format
    the example ARN matches, its variables filled from what the page says the example's names stand for and open
    where the example has a wildcard. An action whose name says it is a partition action is marked `partitioned` in a
    statement whose sentence says a table without partitions does not need those."""
    examples = source["examples"]
    found: dict[str, list[dict]] = {}
    for statement, row in source["statements"].items():
        unpartitioned = UNPARTITIONED_RE.search(row["text"]) is not None
        requests: dict[str, list[dict]] = {}
        for policy_statement in row["policy"]:
            for action in policy_statement["Action"]:
                namespace = namespace_of(action)
                resources = requests.setdefault(action, [])
                for arn in policy_statement["Resource"]:
                    kind, values = example_type(arn, formats.get(namespace, {}), statement)
                    if kind not in actions[action]:
                        continue
                    fill = {}
                    for variable, value in values.items():
                        if value == "*":
                            continue
                        if value not in examples:
                            raise ValueError(f"the policy the page gives {statement} names {arn}, whose {value} the "
                                             f"page does not say stands for anything")
                        fill[variable] = examples[value]
                    resource = {"type": kind, "fill": dict(sorted(fill.items()))}
                    if resource not in resources:
                        resources.append(resource)
        entries = []
        for action, resources in requests.items():
            if not resources:
                raise ValueError(f"the policy the page gives {statement} grants {action} on no resource of a type "
                                 f"the Service Reference gives it")
            entry = {"action": action, "resources": resources}
            if unpartitioned and "Partition" in action.split(":", 1)[1]:
                entry["partitioned"] = True
            entries.append(entry)
        found[statement] = entries
    return found


def statements_for(sources: dict[str, dict], actions: dict[str, list[str]],
                   formats: dict[str, dict[str, str]]) -> dict[str, dict[str, list[dict]]]:
    """Each operation's statements and the requests each makes (`statements`)."""
    return {operation: statement_requests(source, actions, formats) for operation, source in sorted(sources.items())}


def role_statement_requests(namespace: str, source: dict, actions: dict[str, list[str]],
                            formats: dict[str, dict[str, str]]) -> list[dict]:
    """The examples of a vendored role statement source, each its statements as the page writes them and the requests
    its policy allows: each action on each resource of the same policy statement of a type the Service Reference gives
    the action (`actions`), as the type whose format the example ARN matches, each variable filled with the name the
    example gives it and open where the example has a wildcard, as a statement source's are read."""
    found = []
    for example in source["examples"]:
        label = f"{namespace}'s example {example['query']!r}"
        requests: dict[str, list[dict]] = {}
        for policy_statement in example["policy"]:
            for action in policy_statement["actions"]:
                resources = requests.setdefault(action, [])
                for arn in policy_statement["resources"]:
                    kind, values = example_type(arn, formats.get(namespace_of(action), {}), label)
                    if kind not in actions[action]:
                        continue
                    resource = {"type": kind, "fill": {variable: value for variable, value in sorted(values.items())
                                                       if value != "*"}}
                    if resource not in resources:
                        resources.append(resource)
        for action, resources in requests.items():
            if not resources:
                raise ValueError(f"the policy the page gives {label} grants {action} on no resource of a type the "
                                 f"Service Reference gives it")
        found.append({"statements": example["statements"],
                      "requests": [{"action": action, "resources": resources}
                                   for action, resources in requests.items()]})
    return found


def role_statements_for(sources: dict[str, dict], actions: dict[str, list[str]],
                        formats: dict[str, dict[str, str]]) -> dict[str, list[dict]]:
    """Each service's examples of the statements it runs as a role and the requests each allows (`roleStatements`)."""
    return {namespace: role_statement_requests(namespace, source, actions, formats)
            for namespace, source in sorted(sources.items())}


def load_path_sources() -> dict[str, dict]:
    """Each namespace's vendored path source (`PATH_SOURCES`)."""
    return {namespace: json.loads(path.read_text(encoding="utf-8")) for namespace, path in PATH_SOURCES.items()}


def load_route_actions(source: Path = AUTHORIZED_ACTIONS) -> dict[str, dict]:
    """What the authorized-actions file checks a route of an operation as, beside the operation's own action: each
    namespace's operations authorized by method (`byMethod`), and its actions by namespace and client (`byModel`)."""
    document = json.loads(source.read_text(encoding="utf-8"))
    return {"byMethod": {namespace: set(names) for namespace, names in document.get("authorizedByMethod", {}).items()},
            "byModel": document.get("authorizedByModel", {})}


def guide_formats(namespace: str, source: dict) -> dict[str, str]:
    """Each row of the vendored ARN reference naming a resource of the namespace, as `<resource> (<heading>)`, its ARN
    spelled as the Service Reference spells a format: the reference gives a REST API's `Stage` and an HTTP API's under
    two headings, and execute-api's ARNs beside API Gateway's."""
    formats: dict[str, str] = {}
    for table in source["tables"]:
        for row in table["rows"]:
            parts = row["arn"].split(":", 5)
            if len(parts) == 6 and parts[2] == namespace:
                formats[f"{row['resource']} ({table['heading']})"] = re.sub(
                    r"\{([^{}]+)}",
                    lambda match: "${" + GUIDE_VARIABLES.get(match.group(1), _words(match.group(1))) + "}", row["arn"])
    return dict(sorted(formats.items()))


def _words(name: str) -> str:
    """A label's or a variable's words run together, each capitalized: `stage-name` and `stage_name` are `StageName`."""
    return "".join(word[:1].upper() + word[1:] for word in re.split(r"[-_]", name) if word)


def _route_label(segment: str) -> str | None:
    match = ROUTE_LABEL_RE.fullmatch(segment)
    return match.group("label") if match else None


def _format_path(arn: str) -> list[str] | None:
    """The segments of an ARN format's resource when it is a path; None for another."""
    parts = arn.split(":", 5)
    return [segment for segment in parts[5].split("/") if segment] if len(parts) == 6 and parts[5].startswith("/") \
        else None


def _dropped(segments: list[str], arn: str) -> int | None:
    """How many leading segments of a route's path a format's resource path leaves out, the rest being that path: a
    literal for each literal and one variable for each label. None when it is not, or a segment it leaves out is a
    label."""
    template = _format_path(arn)
    if not template:
        return None
    dropped = len(segments) - len(template)
    if dropped < 0 or any(_route_label(segment) for segment in segments[:dropped]):
        return None
    for segment, part in zip(segments[dropped:], template):
        if _route_label(segment) is not None:
            if not ONE_VARIABLE_SEGMENT_RE.fullmatch(part):
                return None
        elif segment != part:
            return None
    return dropped


def routed_resources(namespace: str, operations: dict[str, dict], formats: dict[str, str], source: dict,
                     models: dict[str, dict], actions: dict[str, dict]) -> tuple[dict[str, list[dict]], dict[str, str]]:
    """The resource each route of the namespace's operations names where AWS authorizes it as its HTTP method
    (`PATH_SOURCES`), by operation, and the ARN formats of those the Service Reference gives no type, by name.

    A route is authorized as its method when it is checked as `<namespace>:<METHOD>`: as its client's action
    (`authorizedByModel`), as an operation authorized by method (`authorizedByMethod`), or as the action the reference
    gives the operation. It acts on the resource whose format, of the reference's types or the guide's rows, is its own
    path: a literal for each literal, one variable for each label, each label's member filling its variable, the
    leading segments every published path of its client leaves out (API Gateway v2's `/v2`) left out. A reference type
    comes before a guide row of the same path, whose name is `<resource> (<heading>)`. A route no published path
    matches acts on the guide's ARN format with its own path as the resource path (named `<path>
    (resource-path-specifier)`), unless a label's member holds the ARN of what it acts on (`...Arn`), which the rules
    read then, as for an operation whose routes are not authorized by method."""
    verbs = set(source["action"]["actions"])
    guide = guide_formats(namespace, source)
    published = sorted(formats.items()) + sorted(guide.items())
    routes = []
    for operation, upstream in sorted(operations.items()):
        name = operation.split(":", 1)[1]
        by_method = set()
        for client, model in sorted(models.items()):
            spec = model["operations"].get(name)
            if spec is None or "http" not in spec:
                continue
            method = spec["http"]["method"].upper()
            action = actions["byModel"].get(namespace, {}).get(client_of(client), {}).get(name) or (
                f"{namespace}:{method}" if name in actions["byMethod"].get(namespace, set()) else upstream["action"])
            routed = method in verbs and action == f"{namespace}:{method}"
            by_method.add(routed)
            if not routed:
                continue
            members = {member.get("locationName", member_name): member_name for member_name, member in
                       (model["shapes"][spec["input"]["shape"]].get("members", {}) if "input" in spec else {}).items()
                       if member.get("location") == "uri"}
            path = [segment for segment in spec["http"]["requestUri"].split("?", 1)[0].split("/") if segment]
            routes.append((operation, client, path, members))
        if len(by_method) > 1:
            raise ValueError(f"{operation} is authorized as its method on one client's route and not another's")
    matched: dict[int, tuple[int, str, str]] = {}
    prefixes: dict[str, set[tuple[str, ...]]] = {}
    for index, (operation, client, path, _) in enumerate(routes):
        found = [(dropped, kind, arn) for kind, arn in published if (dropped := _dropped(path, arn)) is not None]
        if not found:
            continue
        least = min(dropped for dropped, _, _ in found)
        best = [(kind, arn) for dropped, kind, arn in found if dropped == least]
        if len({"${Account}" in arn for _, arn in best}) > 1:
            raise ValueError(f"{operation}'s route {'/'.join(path)} is a path the reference and the guide give with an "
                             f"account and without one: {sorted(kind for kind, _ in best)}")
        chosen = [entry for entry in best if entry[0] in formats] or best
        if len({arn for _, arn in chosen}) > 1:
            raise ValueError(f"{operation}'s route {'/'.join(path)} is the path of several formats: "
                             f"{sorted(kind for kind, _ in chosen)}")
        matched[index] = (least, *chosen[0])
        prefixes.setdefault(client, set()).add(tuple(path[:least]))
    for client, left in sorted(prefixes.items()):
        if len(left) > 1:
            raise ValueError(f"{namespace}'s published paths leave out different leading segments of {client}'s "
                             f"routes: {sorted(left)}")
    resources: dict[str, list[dict]] = {}
    arns: dict[str, str] = {}
    unrouted: set[str] = set()
    for index, (operation, client, path, members) in enumerate(routes):
        if index in matched:
            least, kind, arn = matched[index]
            template = _format_path(arn)
        else:
            left = next(iter(prefixes.get(client, {()})))
            least = len(left) if tuple(path[:len(left)]) == left else 0
            labels = [label for segment in path[least:] if (label := _route_label(segment))]
            if any(re.search(r"Arns?$", members.get(label, "")) for label in labels):
                unrouted.add(operation)
                continue
            match = RESOURCE_PATH_FORMAT_RE.fullmatch(source["resource"]["format"])
            if match is None or match.group("namespace") != namespace:
                raise ValueError(f"the guide gives {namespace}'s resources no ARN format of a resource path: "
                                 f"{source['resource']['format']}")
            template = [("${" + _words(label) + "}") if (label := _route_label(segment)) else segment
                        for segment in path[least:]]
            kind = "/" + "/".join(path[least:]) + " (resource-path-specifier)"
            arn = f"arn:${{Partition}}:{namespace}:${{Region}}::/" + "/".join(template)
            if len(set(template)) != len(template):
                raise ValueError(f"{operation}'s route {'/'.join(path)} gives two labels one variable")
        fill: dict[str, str] = {}
        for segment, part in zip(path[least:], template):
            label = _route_label(segment)
            if label is None:
                continue
            if label not in members:
                raise ValueError(f"{operation}'s route {'/'.join(path)} has a label {label} no member is carried in")
            fill[ONE_VARIABLE_SEGMENT_RE.fullmatch(part).group("variable")] = members[label]
        arns[kind] = arn
        resource = {"type": kind, "fill": fill}
        if resource not in resources.setdefault(operation, []):
            resources[operation].append(resource)
    for operation in unrouted:
        resources.pop(operation, None)
    used = {resource["type"] for named in resources.values() for resource in named}
    needed = {kind: arns[kind] for kind in sorted(used) if kind not in formats}
    return dict(sorted(resources.items())), needed


def namespace_routed(operations: dict[str, dict], formats: dict[str, dict[str, str]], namespaces: dict[str, list[str]],
                     data: Path) -> tuple[dict[str, list[dict]], dict[str, dict[str, str]]]:
    """`routed_resources` for each namespace with a path source the file reads: the resources by operation, and the
    formats they need beside the reference's, by namespace."""
    resources: dict[str, list[dict]] = {}
    needed: dict[str, dict[str, str]] = {}
    sources = load_path_sources()
    actions = load_route_actions() if sources else {}
    for namespace, source in sorted(sources.items()):
        if namespace not in namespaces:
            continue
        found, kinds = routed_resources(namespace, {operation: value for operation, value in operations.items()
                                                    if namespace_of(operation) == namespace},
                                        formats.get(namespace, {}), source,
                                        load_models(data, set(namespaces[namespace])), actions)
        resources.update(found)
        if kinds:
            needed[namespace] = kinds
    return resources, needed


_REQUIRED_TYPES: dict | None = None


def required_types(action: str, types: list[str]) -> set[str]:
    """The resource types the vendored Service Authorization Reference (`REQUIRED_TYPE_SOURCE`) marks the action as
    requiring, each one of `types`, the Service Reference's; empty for an action of a namespace it is not granted."""
    global _REQUIRED_TYPES
    if _REQUIRED_TYPES is None:
        _REQUIRED_TYPES = json.loads(REQUIRED_TYPE_SOURCE.read_text(encoding="utf-8"))["namespaces"]
    namespace, name = action.split(":", 1)
    cells = _REQUIRED_TYPES.get(namespace, {}).get("actions", {}).get(name, [])
    required = {cell.removesuffix("*") for cell in cells if cell.endswith("*")}
    if required - set(types):
        raise ValueError(f"{action}: the Service Authorization Reference requires {sorted(required - set(types))}, "
                         f"which the Service Reference does not give it")
    return required


def scenario_types(action: str, types: list[str]) -> set[str]:
    """The resource types the vendored Service Authorization Reference (`REQUIRED_TYPE_SOURCE`) marks required in one
    of the action's scenarios, each one of `types`, the Service Reference's; empty for an action it gives none."""
    global _REQUIRED_TYPES
    if _REQUIRED_TYPES is None:
        _REQUIRED_TYPES = json.loads(REQUIRED_TYPE_SOURCE.read_text(encoding="utf-8"))["namespaces"]
    namespace, name = action.split(":", 1)
    scenarios = _REQUIRED_TYPES.get(namespace, {}).get("scenarios", {}).get(name, {})
    required = {cell.removesuffix("*") for cells in scenarios.values() for cell in cells if cell.endswith("*")}
    if required - set(types):
        raise ValueError(f"{action}: a scenario of the Service Authorization Reference requires "
                         f"{sorted(required - set(types))}, which the Service Reference does not give it")
    return required


def with_required_made(resources: list[dict], operation: str, required: set[str],
                       models: dict[str, dict] | None = None) -> list[dict]:
    """The resources and, for a create (`CREATING_RE`), each type the vendored Service Authorization Reference marks
    the action as requiring (`required_types`) that no row of the operation names or makes, as one it makes: what a
    create needs and its request names nothing of is what it creates. CreateFleet requires an `instance`, which its
    request names none of, as it launches its instances; CreateImage a `snapshot`, which it makes of each of the
    instance's volumes. An operation read through its targets (`id_targets`) names the types they read: CreateFlowLogs
    requires a `vpc-flow-log`, which it makes for each of the VPCs, subnets or interfaces it names. A row naming
    what the new resource may be made from (`names_source`) names none it makes: CreateIpamPool requires an `ipam-pool`
    whether or not its request gives a `SourceIpamPoolId`, "The ID of the source IPAM pool. Use this option to create a
    pool within an existing pool" (https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateIpamPool.html)."""
    name = operation.split(":", 1)[1]
    if not CREATING_RE.match(name):
        return resources
    sources = [names_source(resource, name, models or {}) for resource in resources]
    named = {kind for resource, source in zip(resources, sources) if not source for kind in _kinds(resource)}
    return [{key: value for key, value in resource.items() if key != "made"} if source and required - named
            else resource for resource, source in zip(resources, sources)] \
        + [{"type": kind, "fill": {}, "made": True} for kind in sorted(required - named)]


def names_source(resource: dict, name: str, models: dict[str, dict]) -> bool:
    """Whether a member that the request of the operation of that name may leave out names the resource, while its
    answer gives another by the variable of the type's ARN: CreateIpamPool takes a `SourceIpamPoolId` and answers the
    `IpamPoolId` of the pool it made."""
    answered = {member for model in models.values() if "output" in model["operations"].get(name, {})
                for shape in reached([model["operations"][name]["output"]["shape"]],
                                     lambda shape, shapes=model["shapes"]: referred(shapes[shape]))
                for member in model["shapes"][shape].get("members", {})}
    optional = optional_members(models, name)
    return any(member != variable and member in optional and variable in answered
               for variable, member in resource.get("fill", {}).items())


# A list of structures documented as defining things of a type a launch attaches: a fleet override's
# `BlockDeviceMappings`, "The block device mappings, which define the EBS volumes and instance store volumes to attach to
# the instance at launch".
DEFINES_RE = re.compile(r"\bwhich defines? the (?P<things>[^.]*?) to attach to\b")


def defined_types(models: dict[str, dict], operation: str, types: list[str], resources: list[dict]) -> set[str]:
    """The types the action acts on, that no resource of the operation names, which a list of structures of its request
    is documented as defining for its launch to attach (`DEFINES_RE`), at any depth: CreateFleet's
    `LaunchTemplateConfigs[].Overrides[].BlockDeviceMappings` define `volume`s. Whether a request defines any, which
    its shape decides, is its service's to say as it applies the request (`with_used`)."""
    named = {kind for resource in resources for kind in _kinds(resource)}
    found: set[str] = set()

    def walk(model: dict, shape_name: str, seen: frozenset) -> None:
        if shape_name in seen:
            return
        for member in model["shapes"][shape_name].get("members", {}).values():
            shape = model["shapes"][member["shape"]]
            element = model["shapes"][shape["member"]["shape"]] if shape["type"] == "list" else shape
            if shape["type"] == "list" and element["type"] == "structure":
                text = _lead_text(member.get("documentation") or shape.get("documentation"))
                defined = DEFINES_RE.search(text)
                if defined is not None:
                    # The things are named in the plural: "the EBS volumes and instance store volumes".
                    found.update({word[:-1] for word in defined.group("things").split() if word.endswith("s")}
                                 & set(types))
            if element["type"] == "structure":
                walk(model, shape["member"]["shape"] if shape["type"] == "list" else member["shape"],
                     seen | {shape_name})

    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is not None and "input" in spec and _reading(model) == "all":
            walk(model, spec["input"]["shape"], frozenset())
    return found - named


def with_used(resources: list[dict], required: set[str]) -> list[dict]:
    """The resources and, for each type a scenario of the action requires (`scenario_types`) that the operation does
    not make, that type as its service uses it (`used`). The types a request requires then depend on its shape, which
    the service applying it knows: the reader asks it for the resources of the type the request uses, as it applies
    the request, and takes none where it gives none. RunInstances requires a security group, which is the VPC's
    default for a launch naming none, the network interface it makes and, from an EBS-backed image, the volume; and
    the types a list of the request is documented as defining for its launch (`defined_types`): the volumes a fleet's
    overrides define."""
    made = {kind for resource in resources if resource.get("made") for kind in _kinds(resource)}
    return resources + [{"type": kind, "fill": {}, "used": True} for kind in sorted(required - made)]


def load_permission_source(namespace: str) -> dict | None:
    """The namespace's vendored permission source (`PERMISSION_SOURCES`), or None for a namespace it is not granted."""
    path = PERMISSION_SOURCES.get(namespace)
    return None if path is None else json.loads(path.read_text(encoding="utf-8"))


def _named_kind(operation: str, phrase: str, kinds: list[str]) -> str:
    """The one of `kinds` a vendored phrase names by its name, a word of it ("KMS key used to decrypt" names `key`)."""
    words = {word.lower() for word in re.findall(r"[A-Za-z]+", phrase)}
    named = [kind for kind in kinds if kind.lower() in words]
    if len(named) != 1:
        raise ValueError(f"{operation}: the vendored permissions name '{phrase}', which names {named or 'none'} of the "
                         f"types {kinds} the Service Reference gives its action")
    return named[0]


def _request_shapes(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The botocore shape each top-level member of the operation's request holds, in the request's order."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec and "input" in spec:
            for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
                found.setdefault(name, member["shape"])
    return found


def _member_paths(models: dict[str, dict], operation: str, member: str) -> list[str]:
    """The paths of the operation's request holding a string member of that name, in the request's order: at its top
    level, or in a structure or each of a list's structures it holds, two levels down at most (`filter.policyStoreId`,
    `requests[].policyStoreId`)."""
    found: list[str] = []

    def walk(shapes: dict, shape_name: str, prefix: str, depth: int) -> None:
        for name, held in shapes[shape_name].get("members", {}).items():
            shape = shapes[held["shape"]]
            if name == member and shape.get("type") == "string":
                path = prefix + name
                if path not in found:
                    found.append(path)
            elif depth < 2 and shape.get("type") == "structure":
                walk(shapes, held["shape"], f"{prefix}{name}.", depth + 1)
            elif depth < 2 and shape.get("type") == "list" and shapes[shape["member"]["shape"]].get("type") == "structure":
                walk(shapes, shape["member"]["shape"], f"{prefix}{name}[].", depth + 1)

    for model in models.values():
        spec = model["operations"].get(operation)
        if spec and "input" in spec:
            walk(model["shapes"], spec["input"]["shape"], "", 0)
    return found


def _held_shapes(models: dict[str, dict], member: str) -> set[str]:
    """The botocore shapes the service's structures hold a member of that name in (KMS's `KeyId`, a `KeyIdType`)."""
    return {held["shape"] for model in models.values() for shape in model["shapes"].values()
            if shape.get("type") == "structure" for name, held in shape.get("members", {}).items() if name == member}


def session_permissions(resources: list[dict], operation: str, source: dict, types: list[str],
                        formats: dict[str, str], models: dict[str, dict], prefixes: dict[str, str]) -> list[dict]:
    """Join the EC2 CLI and policy examples to the scalar API member the two sample requests share. The member names
    the node by its id, whose prefix says its type (`prefixes`, `patterned_id_prefixes`): the guide tells a managed
    node's apart from an EC2 instance's by it, and the reference lets the action act on each type given one."""
    requests = source.get("sessionRequests", {})
    if requests.keys() != fetch_ssm_session_permissions.API_PAGES.keys():
        raise ValueError("SSM Session Manager evidence is missing an API sample request")
    name = operation.split(":", 1)[1]
    if name not in requests:
        return resources

    # The reader handles EC2 IDs. The guide distinguishes hybrid IDs and the ECS command has a composite target.
    distinguished = re.search(r'distinguished from Amazon EC2 instances with the prefix "(?P<node>[a-z]+-)"\. '
                              r'Amazon EC2 instance IDs use the prefix "(?P<instance>[a-z]+-)"\.',
                              source.get("managedNodePrefixes", ""))
    if distinguished is None \
            or not re.search(r"--target ecs:<[^>]+>_<[^>]+>_<[^>]+>", source.get("ecsCommand", "")):
        raise ValueError(f"{operation}: the SSM guide no longer distinguishes EC2, hybrid and ECS targets")
    cli = re.fullmatch(r"aws ssm ([a-z-]+)\s+--([a-z-]+) (i-[A-Za-z0-9]+)",
                       source.get("defaultCommand", "").replace("\\\n", ""))
    if cli is None:
        raise ValueError(f"{operation}: the SSM default shell command must name only an EC2 target")
    start = "".join(word.title() for word in cli[1].split("-"))
    if start not in requests:
        raise ValueError(f"{operation}: the SSM default shell command has no API sample")
    candidates = [member for member, value in requests[start].items() if member.lower() == cli[2]
                  and value == cli[3]]
    if len(candidates) != 1:
        raise ValueError(f"{operation}: the SSM CLI target does not match its API sample")
    target = candidates[0]
    target_shape = _request_shapes(models, start).get(target)
    sample_target = requests[name].get(target)
    if not target_shape or _request_shapes(models, name).get(target) != target_shape \
            or any(model["shapes"].get(target_shape, {}).get("type") != "string" for model in models.values()) \
            or target in optional_members(models, name) \
            or not isinstance(sample_target, str) or not re.fullmatch(r"i-[A-Za-z0-9]+", sample_target):
        raise ValueError(f"{operation}: the SSM API sample has no EC2 target of the shared scalar shape")

    action = f"ssm:{start}"
    arns = {arn for statement in source.get("defaultPolicy", {}).get("Statement", [])
            if statement.get("Effect") == "Allow" and set(statement.get("Action", [])) == {action}
            and "Condition" not in statement for arn in statement.get("Resource", [])}
    instances = [example_type(arn, formats, action)[0] for arn in arns
                 if re.fullmatch(r"arn:[^:]+:ec2:[^:]+:[0-9]{12}:instance/[^:/]+", arn)]
    if len(instances) != 1 or instances[0] not in types:
        raise ValueError(f"{operation}: the SSM policy example has no single EC2 type allowed by the reference")
    nodes = {kind: prefix for kind, prefix in prefixes.items() if kind in types}
    if nodes.get(instances[0]) != distinguished["instance"] \
            or sorted(nodes.values()) != sorted({distinguished["instance"], distinguished["node"]}):
        raise ValueError(f"{operation}: the id prefixes of the types the reference gives are not the guide's")
    target_rule = node_rule(target, nodes)
    if name != start:
        return [*resources, target_rule]
    return [*with_session_default(resources, operation, source, types, formats, models, requests[name], arns),
            target_rule]


def with_node_ids(resources: list[dict], operation: str, types: list[str], prefixes: dict[str, str],
                  models: dict[str, dict]) -> list[dict]:
    """The resources, each member naming one resource by an id whose shape takes the ids of several types the action
    acts on read by that id: `CreateAssociation`'s `InstanceId`, an EC2 instance's or a managed node's, and each
    `CreateAssociationBatch` entry's, which a row of one of the types fills. The value's prefix says which (`prefixes`,
    `patterned_id_prefixes`), so the row gives each type's: the reader renders the ARN of the type whose prefix the
    value begins with, by its format."""
    name = operation.split(":", 1)[1]

    def node(path: str, shape: str | None) -> dict | None:
        anchored = anchored_prefixes(models, shape) if shape else set()
        kinds = {kind: prefix for kind, prefix in prefixes.items() if prefix in anchored}
        if len(kinds) < 2 or not set(kinds) <= set(types):
            return None
        return node_rule(path, kinds)

    read = []
    for resource in resources:
        filled = list(resource.get("fill", {}).values())
        found = node(filled[0], _shape_name_at(models, name, filled[0])) \
            if set(resource) <= {"type", "fill", "apis"} and len(filled) == 1 else None
        if found is not None and resource["type"] in found["types"]:
            read.append({**found, **({"apis": resource["apis"]} if "apis" in resource else {})})
        else:
            read.append(resource)
    paths = {resource.get("through") for resource in read}
    return read + [found for member, shape in _request_shapes(models, name).items()
                   if member not in paths and (found := node(member, shape)) is not None]


def node_rule(through: str, kinds: dict[str, str]) -> dict:
    """The row of a member naming a resource of one of several types by an id the types' prefixes tell apart (`kinds`,
    each type's prefix): the reader renders the ARN of the type whose prefix the member's value begins with."""
    return {"types": sorted(kinds), "through": through, "prefixes": dict(sorted(kinds.items()))}


def _shape_name_at(models: dict[str, dict], operation: str, path: str) -> str | None:
    """The name of the botocore shape a member path of the operation's request holds (`Entries[].InstanceId`, each
    `Entries` element's; a path ending in `[]`, its list's element), by the first of the request's clients holding it,
    as `_walked` walks it; None for one holding none."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if not spec or "input" not in spec:
            continue
        walked = _walked(model, model["shapes"][spec["input"]["shape"]], path)
        if walked:
            _, member, held = walked[-1]
            if not path.endswith("[]"):
                return member["shape"]
            if held["type"] == "list":
                return held["member"]["shape"]
    return None


def with_session_default(resources: list[dict], operation: str, source: dict, types: list[str],
                         formats: dict[str, str], models: dict[str, dict], request: dict[str, object],
                         arns: set[str]) -> list[dict]:
    """Mark the omitted document member whose account-owned default appears in the policy example."""
    default = re.search(r"called ([A-Za-z0-9_-]+)\. This is the default session document\.",
                        source.get("defaultDescription", ""))
    if default is None or "default session document when a user starts a session by using an AWS CLI command" \
            not in source.get("defaultUse", "") or "must specify the default session document in the IAM policy" \
            not in source.get("defaultPermission", ""):
        raise ValueError(f"{operation}: the SSM guide no longer identifies a required default document")
    documents = [example_type(arn, formats, operation) for arn in arns
                 if re.fullmatch(r"arn:[^:]+:ssm:[^:]+:[0-9]{12}:document/" + re.escape(default[1]), arn)]
    if len(documents) != 1 or documents[0][0] not in types:
        raise ValueError(f"{operation}: the SSM policy example has no account-owned default document")
    kind, variables = documents[0]
    optional = optional_members(models, operation.split(":", 1)[1])
    defaulted = {member: kind for resource in resources if resource.get("type") == kind
                 for variable, member in resource.get("fill", {}).items()
                 if variable in variables and member in optional and member not in request}
    with_defaults = with_documented_defaults(resources, formats, defaulted)
    if len(defaulted) != 1 or with_defaults == resources:
        raise ValueError(f"{operation}: the default document does not match an omitted request member")
    return with_defaults


def caller_permission_resources(operation: str, resources: list[dict], rows: list[dict], known: dict[str, list[str]],
                                formats: dict[str, str], models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose namespace's vendored permissions give a sentence naming each permission its
    caller needs and the resource of its request each is on, and those permissions, each with the types the Service
    Reference gives it (`known`); the resources as they are and none for another operation. A resource the sentence
    names by a word before its type ("the destination repository") is the type's resource the rules read, its own
    variable, the one named after the type, filled from the request member those words name (`destinationRepository`)
    beside what the rules fill its others from: CopyPackageVersions is checked as `codeartifact:ReadFromRepository` on
    its `sourceRepository` and as `codeartifact:CopyPackageVersions` on its `destinationRepository`, in its `domain`.
    They replace what the rules read, as an operation checked as several actions is checked on those alone."""
    name = operation.split(":", 1)[1]
    row = next((found for found in rows if found["operation"] == name), None)
    if row is None:
        return resources, None
    members = member_shapes(models, name)
    found = []
    for permission in row["permissions"]:
        action = permission["action"]
        words = permission["resource"].split()
        kind = next((kind for kind in known.get(action, []) if stem(kind) == stem(words[-1])), None)
        if kind is None:
            raise ValueError(f"{operation}: the vendored permissions check {action} on the {permission['resource']}, "
                             f"no type the Service Reference gives that action")
        member = words[0] + "".join(word.capitalize() for word in words[1:])
        own = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES and stem(v) == stem(kind)]
        base = next((resource for resource in resources if resource.get("type") == kind
                     and len(own) == 1 and own[0] in resource.get("fill", {})), None)
        if member not in members or base is None:
            raise ValueError(f"{operation}: the vendored permissions name the {permission['resource']}, which no "
                             f"member {member} of its request and no resource the rules read of {kind} fills")
        found.append({**base, "fill": {**base["fill"], own[0]: member}, "action": action})
    return found, {permission["action"]: known[permission["action"]] for permission in row["permissions"]}


def authorized_against_resources(checked_as: str, resources: list[dict], rows: list[dict]) -> list[dict]:
    """The resources of an operation whose action the namespace's vendored table of what each action is authorized
    against (`authorizedAgainst`) authorizes against `*` alone (`on`), which are then none, so it is checked on `*`, as
    the Aurora User Guide has "rds:CreateDBClusterGroup * (the group doesn't exist yet)"; the resources as they are for
    any other action, whose row the rules already read."""
    if any(row.get("on") == "*" and checked_as in row["actions"] for row in rows):
        return []
    return resources


def alias_resources(operation: str, checked_as: str, resources: list[dict], aliases: list[dict],
                    known: dict[str, list[str]], models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose request names a resource by a member that may give an alias of it
    instead, and its actions, as the namespace's vendored permissions say such a request is authorized (`aliases`:
    "You can use a policy store alias to reference a policy store in any operation that accepts a policyStoreId field
    as input. When you do, Amazon Verified Permissions authorizes verifiedpermissions:GetPolicyStoreAlias against the
    policy store alias and the requested operation against the associated policy store."): the operation's own action
    on what the rules read, the resource the member names among it, which its service finds through the alias, and
    the alias's action on the alias, named `through` each path of the request holding the member, at its top level
    or in a structure or each of a list's structures it holds (`_member_paths`: BatchGetPolicy's
    `requests[].policyStoreId`), which its service answers with the alias such a value names and nothing for any
    other value, so a request naming the resource by its own id is checked as its own action alone. The alias and the
    resource are each the type the Service Reference names by the sentence's words joined by hyphens. An action the
    Service Reference gives no type of, which is checked on `*` (ListPolicyStoreAliases), is checked so with the
    alias's action beside it. The resources as they are and no actions for an operation whose request has no such
    member."""
    found = [(row, paths) for row in aliases
             if (paths := _member_paths(models, operation.split(":", 1)[1], row["member"]))]
    if not found:
        return resources, None
    if len(found) > 1:
        raise ValueError(f"{operation}: the vendored permissions name {len(found)} members of its request that may "
                         f"give an alias")
    row, paths = found[0]
    alias, kind = (row[key].replace(" ", "-") for key in ("alias", "resource"))
    if known.get(row["action"]) != [alias]:
        raise ValueError(f"{operation}: the vendored permissions authorize {row['action']} against the "
                         f"{row['alias']}, which is not the one type the Service Reference gives that action")
    if kind in known[checked_as] and not any(kind in _kinds(resource)
                                             and set(paths) & set((resource.get("fill") or {}).values())
                                             for resource in resources):
        raise ValueError(f"{operation}: the vendored permissions say {row['member']} names the {row['resource']}, "
                         f"which the rules read no {kind} from")
    return ([{**resource, "action": checked_as} for resource in resources]
            + [{"types": [alias], "through": path, "action": row["action"]} for path in paths],
            {checked_as: known[checked_as], row["action"]: known[row["action"]]})


def check_authorized_against(documents: list[dict], covered: dict[str, dict]) -> None:
    """Fails when a namespace's vendored table of what each action is authorized against (`authorizedAgainst`) names
    an action the Service Reference does not list, or authorizes against `*` alone an action no operation the file
    reads is checked as."""
    listed = {f"{document['Name']}:{action['Name']}" for document in documents
              for action in document.get("Actions", [])}
    checked = {value["action"] for value in covered.values()}
    problems = []
    for namespace in sorted(PERMISSION_SOURCES):
        source = load_permission_source(namespace)
        for row in (source or {}).get("authorizedAgainst", []):
            problems += [f"{PERMISSION_SOURCES[namespace].name} names {action}, which the Service Reference does not "
                         f"list" for action in row["actions"] if action not in listed]
            if row.get("on") == "*":
                problems += [f"{PERMISSION_SOURCES[namespace].name} authorizes {action} against *, which no operation "
                             f"the file reads is checked as" for action in row["actions"] if action not in checked]
    if problems:
        raise ValueError("; ".join(problems))


def described_resources(models: dict[str, dict], operation: str, types: list[str],
                        formats: dict[str, str]) -> list[dict]:
    """The resources of `types` a request names through a member naming a thing of its service's own, read from the
    description botocore gives of that thing where an operation answers with it: a member of the description, beside
    the request's member, holding the ARN of a resource of the type, as its documentation says ("The ARN of the queue
    that contains the messages to be moved to another queue", the `SourceArn` of an SQS message move task, whose
    `TaskHandle` CancelMessageMoveTask names it by). Each is `{"types", "through": the request's member, "described":
    the description's member}`, whose service answers what the thing it names records there. They are no reading of
    the request on their own: a reading naming a resource by its words picks among them (`group_permission_resources`,
    the source queue by `SourceArn`)."""
    found: list[dict] = []
    for model in models.values():
        spec = model["operations"].get(operation.split(":", 1)[1])
        if spec is None or "input" not in spec:
            continue
        request = model["shapes"][spec["input"]["shape"]].get("members", {})
        for member, described, kinds in _described_members(model, formats):
            on = [kind for kind in types if kind in kinds]
            if member in request and model["shapes"][request[member]["shape"]]["type"] == "string" and on:
                resource = {"types": on, "through": member, "described": described}
                if resource not in found:
                    found.append(resource)
    return found


def _described_members(model: dict, formats: dict[str, str]) -> list[tuple[str, str, list[str]]]:
    """Each string member of a structure an operation answers with, the `<Name>Arn` member beside it holding the ARN
    of a resource, and the types its documentation names: `(TaskHandle, SourceArn, [queue])`. Read only for a request
    naming nothing the rules read, so not kept per model."""
    answered = reached((spec["output"]["shape"] for spec in model["operations"].values() if "output" in spec),
                       lambda name: referred(model["shapes"][name]))
    found: list[tuple[str, str, list[str]]] = []
    for name in sorted(answered):
        fields = model["shapes"][name].get("members", {}) if model["shapes"][name]["type"] == "structure" else {}
        strings = [field for field, spec in fields.items() if model["shapes"][spec["shape"]]["type"] == "string"]
        for described in strings:
            head, of = doc_head(_lead(fields[described].get("documentation")))
            if not described.endswith("Arn") or not of or not re.search(r"(?:^| )arn$", head):
                continue
            kinds = sorted(kind for kind in formats if doc_names("the name of the " + of, kind, formats))
            if kinds:
                # A member holding an ARN itself names its resource, not a thing described.
                found += [(member, described, kinds) for member in strings
                          if member != described and not member.endswith("Arn")]
    return found


def group_permission_resources(operation: str, checked_as: str, resources: list[dict], source: dict,
                               known: dict[str, list[str]], authorized: set[str]) -> tuple[list[dict], dict | None]:
    """The resources of an operation the Service Reference lists as authorized by actions beside the one it is
    checked as (`authorized`), each on the resource its namespace's vendored permissions group it under (`groups`:
    "Permissions for the DLQ (source queue): sqs:StartMessageMoveTask, ..., sqs:ReceiveMessage, sqs:DeleteMessage,
    sqs:GetQueueAttributes", "Permissions for destination queue: sqs:SendMessage"), and those actions, each with the
    types the Service Reference gives it (`known`); the resources as they are and none for an operation authorized by
    its own action alone or by one no group lists. A group names its resource by a type of its actions and the words
    before it, which name the member of the request the rules read that resource from, as the generator's names go
    (`stem`): the source queue is StartMessageMoveTask's and ListMessageMoveTasks' SourceArn, the destination queue
    StartMessageMoveTask's DestinationArn, as CodeArtifact's caller permissions name the destination repository by
    `destinationRepository`. The operation's own action comes first, the others in the groups' order. They replace
    what the rules read, as an operation checked as several actions is checked on those alone. A resource the request
    names through a thing's description (`described_resources`) is named by the description's member: the source
    queue of the task CancelMessageMoveTask names by its `TaskHandle` is the task's `SourceArn`. An operation whose
    request has no member a group's words name keeps the rules' reading."""
    if checked_as not in authorized or authorized == {checked_as}:
        return resources, None
    listed: dict[str, str] = {}
    for group in source["groups"]:
        for action in group["actions"]:
            if listed.setdefault(action, group["resource"]) != group["resource"]:
                raise ValueError(f"{operation}: the vendored permissions group {action} under the {listed[action]} "
                                 f"and the {group['resource']}")
    if not authorized <= set(listed):
        return resources, None
    order = [checked_as] + [action for action in listed if action in authorized and action != checked_as]

    def member_of(resource: dict) -> str | None:
        fill = resource.get("fill") or {}
        return resource.get("arn") or resource.get("described") or (next(iter(fill.values())) if len(fill) == 1
                                                                       else None)

    based = []
    for action in order:
        if action not in known:
            raise ValueError(f"{operation}: the vendored permissions check {action}, which the Service Reference does "
                             f"not have")
        words = listed[action].split()
        kind = next((kind for kind in known[action] if stem(kind) == stem(words[-1])), None)
        if kind is None:
            raise ValueError(f"{operation}: the vendored permissions group {action} under the {listed[action]}, no "
                             f"type the Service Reference gives that action")
        named = stem("".join(words[:-1]))
        base = [resource for resource in resources if kind in _kinds(resource)
                and (member := member_of(resource)) is not None and stem(member) == named]
        if not base:
            return resources, None
        based.append((action, base))
    rows = [{**resource, "action": action} for action, base in based for resource in base]
    return rows, {action: known[action] for action in order}


def required_permission_resources(operation: str, checked_as: str, resources: list[dict], source: dict,
                                  known: dict[str, list[str]],
                                  authorized: set[str]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose namespace's vendored API reference says it always needs actions beside the
    one it is checked as (`required`: "Required permissions: secretsmanager:ValidateResourcePolicy and
    secretsmanager:PutResourcePolicy"), and those actions, each with the types the Service Reference gives it
    (`known`): each action on the resources the rules read for the operation, its own first, every one of them an
    action the reference lists the operation as authorized by (`authorized`). A clause saying what an action is needed
    for or on ("for each secret", "on the primary secret") is not one of these. The resources as they are and none for
    an operation the page gives nothing beside its own action, or whose request the rules read no resource of."""
    name = operation.split(":", 1)[1]
    entry = next((found for found in source["required"] if found["operation"] == name), None)
    always = [] if entry is None else [found["action"] for found in entry["permissions"] if set(found) == {"action"}]
    if checked_as not in always or set(always) == {checked_as} or not resources:
        return resources, None
    if not set(always) <= authorized:
        raise ValueError(f"{operation}: the vendored required permissions give {sorted(set(always) - authorized)}, "
                         f"which the Service Reference does not list the operation as authorized by")
    order = [checked_as] + [action for action in always if action != checked_as]
    for action in order:
        if action not in known or not all(set(_kinds(resource)) & set(known[action]) for resource in resources):
            raise ValueError(f"{operation}: the vendored required permissions check {action}, which the Service "
                             f"Reference does not give the types of what the request names")
    return ([{**resource, "action": action} for action in order for resource in resources],
            {action: known[action] for action in order})


def _arn_shape_paths(models: dict[str, dict], operation: str, kind: str) -> list[str]:
    """The top-level members of the operation's request holding botocore's ARN shape for the type (`<Type>Arn`, as
    `minted_types` reads it), or a list of it, as `Name` or `Name[]`: CreateFunction's `Layers`, a `LayerList` of
    `LayerVersionArn`, as `Layers[]` for a `layerVersion`."""
    arn_shape = re.sub(r"[^a-z0-9]", "", kind.lower()) + "arn"
    found: list[str] = []
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            if member["shape"].lower() == arn_shape and shape["type"] == "string":
                path = name
            elif shape["type"] == "list" and shape["member"]["shape"].lower() == arn_shape \
                    and model["shapes"][shape["member"]["shape"]]["type"] == "string":
                path = name + "[]"
            else:
                continue
            if path not in found:
                found.append(path)
    return found


def _qualified_kinds(operation: str, action: str, source: dict | None = None) -> set[str]:
    """The types the operation's namespace's vendored guide restricts an operation checked as the action to by a version
    or alias (`qualifiedResources`): those of each row listing the operation, as `api_permission_resources` reads
    `operations`, or naming the action as an operation's permission (Invoke's `lambda:InvokeFunction`, which
    InvokeWithResponseStream is checked as too)."""
    namespace, name = operation.split(":", 1)
    source = load_permission_source(namespace) if source is None else source
    return {said.lower() for row in (source or {}).get("qualifiedResources", [])
            if any(listed["operation"] == name or ("action" in listed and listed["action"] == action)
                   for listed in row["operations"])
            for said in row["resources"]}


def qualified_resources(operation: str, checked_as: str, resources: list[dict], source: dict, formats: dict[str, str],
                        members: dict[str, str], models: dict[str, dict]) -> list[dict]:
    """The resources of an operation checked as an action the namespace's vendored guide restricts to a version or alias
    (`qualifiedResources`, by the operation a row lists or the permission it names, `_qualified_kinds`), named by the
    request's member documented as naming them, as an action the Service Reference gives them is (`with_qualifier`:
    Lambda's `Qualifier`, "Specify a version or alias to invoke a published version of the function"): the rules'
    function, named only when the request leaves that member out, then each type the row lists, named only when the
    request gives it. An action the guide says Lambda authorizes "against the function ARN from the request"
    (`requestFunctionArn`, "A policy that grants a qualified ARN matches only requests that use a qualified function
    name") is read by the member the guide names a version or alias by (`qualifiedBy`'s `qualifier`), where its request
    has one of that name: ListDurableExecutionJobs' `Qualifier`, whose botocore documentation, "Return only the jobs
    that you started for this function version", opens with no version or alias. Any other action is read by the
    member botocore documents the way `with_qualifier` reads it, its first sentence opening with the version or alias
    (ListDurableExecutionsByFunction's "The function version to filter executions by"). The resources as they are for
    any other operation, and for a request with no such member. The members must be the two the
    guide names a version or alias by (`qualifiedBy`), which `unqualified_types` reads. Deviation: a malformed
    `Qualifier` (`a b`) names a version or alias here too, which nothing in the table can tell from a valid one, where
    Lambda refuses it with 400 before authorizing (docs/services/lambda.md)."""
    kinds = sorted(_qualified_kinds(operation, checked_as, source))
    said = source.get("qualifiedBy")
    name = operation.split(":", 1)[1]
    on_request = {action for statement in source.get("requestFunctionArn", []) for action in statement["actions"]}
    named_by = said["qualifier"] if said is not None and checked_as in on_request else None
    qualified = with_qualifier([], kinds, formats, members, models, name, named_by) if kinds else []
    if not qualified:
        return resources
    arn_of = qualified[0]["arnOf"]
    named = [resource for resource in resources if resource.get("type") in arn_of.values()
             and resource.get("fill") == {member: member for member in arn_of}
             and "when" not in resource and "unless" not in resource]
    if len(named) != 1:
        raise ValueError(f"{operation}: the vendored guide restricts it to {kinds}, beside {len(named)} unconditioned "
                         f"rows of the {sorted(set(arn_of.values()))} its request names, not one")
    qualifiers = {member for row in qualified for member in row["fill"].values() if member not in arn_of}
    if len(qualifiers) != 1:
        raise ValueError(f"{operation}: the vendored guide restricts it to {kinds}, named by {sorted(qualifiers)}, "
                         f"not one member")
    if said is not None and (sorted(arn_of), sorted(qualifiers)) != ([said["named"]], [said["qualifier"]]):
        raise ValueError(f"{operation}: botocore names the {kinds} by {sorted(arn_of)} or {sorted(qualifiers)}, the "
                         f"vendored guide by {said['named']} or {said['qualifier']}")
    unnamed = {qualifiers.pop(): [None]}
    apis = {"apis": named[0]["apis"]} if "apis" in named[0] else {}
    partial = {"partialArn": True} if named[0].get("partialArn") else {}
    unqualified = {**{key: value for key, value in named[0].items() if key != "apis"}, "when": unnamed, **apis}
    return ([unqualified if resource is named[0] else resource for resource in resources]
            + [{**row, **partial, "unless": unnamed, **apis} for row in qualified])


def api_permission_resources(operation: str, checked_as: str, resources: list[dict], source: dict,
                             known: dict[str, list[str]], authorized: set[str],
                             models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation the Service Reference lists as authorized by an action beside the one it is
    checked as (`authorized`) whose namespace's vendored guide asks for permission to call that action's API on a
    resource (`apiPermissions`: "Make sure that you have permission to call the GetLayerVersion API on the layer
    version"; "The resource is the runtime version ARN", on the requests the page names), and those actions, each with
    the types the Service Reference gives it (`known`): the rules' reading as the operation's own action, first, then
    that action on each value of the request's member holding botocore's ARN shape for the type the words name, as the
    generator's names go (`stem`, `_arn_shape_paths`), or the one type whose name's words end with them ("the alias"
    of a `runtimeAlias`). CreateFunction and UpdateFunctionConfiguration are checked as `lambda:GetLayerVersion` on
    each layer version their `Layers` give, and a request giving none is not checked as it; PutRuntimeManagementConfig
    as `lambda:AssociateRuntimeVersion` on the runtime version its `RuntimeVersionArn` gives. An action the guide checks
    on named requests (`operations`) is read for those alone. The resources as they are and none for an operation
    authorized by its own action alone, by none the guide names for it, or whose request holds no such member; an
    operation the rules read nothing of is still checked as that action on what the member gives."""
    if checked_as not in authorized or authorized == {checked_as}:
        return resources, None
    name = operation.split(":", 1)[1]
    extra: list[tuple[str, str, list[str]]] = []
    for permission in source["apiPermissions"]:
        action = permission["action"]
        if action == checked_as or action not in authorized or name not in permission.get("operations", [name]):
            continue
        words = permission["on"].split()
        kinds = [kind for kind in known.get(action, []) if stem(kind) == stem("".join(words))] \
            or [kind for kind in known.get(action, []) if _name_words(kind)[-len(words):] == words]
        if len(kinds) != 1:
            raise ValueError(f"{operation}: the vendored permissions check {action} on the {permission['on']}, "
                             f"{'no' if not kinds else 'more than one'} type the Service Reference gives that action")
        kind = kinds[0]
        paths = _arn_shape_paths(models, name, kind)
        if paths:
            extra.append((action, kind, paths))
    if not extra:
        return resources, None
    rows = [{**resource, "action": checked_as} for resource in resources]
    rows += [{"types": [kind], "arn": path, "action": action} for action, kind, paths in extra for path in paths]
    return rows, {checked_as: known[checked_as], **{action: known[action] for action, _, _ in extra}}


# The sentence a vendored table of the IAM actions a feature needs opens with, naming the feature as the operation
# starting it is named past its verb: "Bulk put items requires the following IAM actions." (StartBulkPutItems).
ACTION_TABLE_LEAD_RE = re.compile(r"^(?P<feature>[A-Z][a-z]*(?: [a-z]+)*) requires the following IAM actions\.$")
# A vendored scope naming a resource of a type by words ending in the type's name: "The target table".
SCOPE_WORDS_RE = re.compile(r"^[Tt]he (?P<words>[a-z]+(?: [a-z]+)*)$")
# A note under a vendored example policy saying an operation needs permissions beside its own on a resource of its
# request: "DynamoDB RestoreTableFromBackup permissions are necessary on the source backup, and DynamoDB read and write
# permissions on the target table are necessary for restore functionality."
POLICY_NOTE_RE = re.compile(r"^(?:[A-Z]\w* )?(?P<operation>[A-Z][A-Za-z0-9]+) permissions are necessary on the "
                            r"[a-z]+(?: [a-z]+)*, and (?:[A-Z]\w* )?[a-z]+(?: [a-z]+)* permissions on "
                            r"(?P<scope>the [a-z]+(?: [a-z]+)*) are necessary\b")


def _scoped_resource(operation: str, action: str, scope: str, known: dict[str, list[str]], formats: dict[str, str],
                     models: dict[str, dict]) -> dict:
    """The resource a vendored scope gives an action: the resource part of the ARN format of a type the Service
    Reference gives the action, each variable `*` (`bulk-operation/*`), as that type left open; or words ending in the
    name of such a type ("The target table") as the resource of it the request names, its one own variable filled from
    the member named by the words before the type's name and that variable (`TargetTableName`), or, for a request
    holding no such member, the one resource of the type the rules read (StartBulkPutItems' `TableName`). A scope
    naming no such type, or a request naming none of it or several, fails the generation."""
    kinds = [kind for kind in known.get(action, []) if kind in formats]
    for kind in kinds:
        if VARIABLE_RE.sub("*", _resource(formats[kind])) == scope:
            return {"type": kind, "fill": {}}
    words = SCOPE_WORDS_RE.match(scope)
    said = words.group("words").split() if words else []
    named = [kind for kind in kinds if said[-len(_name_words(kind)):] == _name_words(kind)]
    if len(named) != 1:
        raise ValueError(f"{operation}: the vendored scope '{scope}' of {action} names {named or 'none'} of the types "
                         f"the Service Reference gives that action, not one")
    kind = named[0]
    own = [variable for variable in VARIABLE_RE.findall(formats[kind]) if variable not in KNOWN_VARIABLES]
    name = operation.split(":", 1)[1]
    qualified = said[:-len(_name_words(kind))] + (_name_words(own[0]) if len(own) == 1 else [])
    members = [member for member in member_shapes(models, name) if _name_words(member) == qualified]
    if len(own) == 1 and len(members) == 1:
        return {"type": kind, "fill": {own[0]: members[0]}}
    rows = [row for row in read_resources(operation, [kind], formats, models)
            if set(row) == {"type", "fill"} and row["type"] == kind]
    if members or len(rows) != 1:
        raise ValueError(f"{operation}: the vendored scope '{scope}' of {action} names the {kind} its request names in "
                         f"{len(members) if members else len(rows)} ways, not one")
    return rows[0]


def action_table_resources(operation: str, checked_as: str, resources: list[dict], source: dict,
                           known: dict[str, list[str]], authorized: set[str], formats: dict[str, str],
                           models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation the Service Reference lists as authorized by actions beside its own (`authorized`),
    each a row of its namespace's vendored table of the IAM actions a feature needs (`actionTable`: "Bulk put items
    requires the following IAM actions."), the operation named as the feature past its verb, and those actions, each
    with the types the Service Reference gives it (`known`), in the table's order: each on its row's scope
    (`_scoped_resource`). StartBulkPutItems is checked as `dynamodb:StartBulkOperation` on any bulk operation
    (`bulk-operation/*`) and as `dynamodb:BulkPutItems` on the table its `TableName` names ("The target table"). Its
    own action, a row of no such table, is not checked. A row's description saying more of the check ("The start call
    also evaluates the target table's tags and resource-based policy") needs nothing more: the start call's check of
    `dynamodb:BulkPutItems` on the target table is evaluated with that table's tags and policy, while the action is
    checked on its own scope alone, which the Service Reference gives no condition key. The resources as they are and
    none for any other operation; an operation named otherwise, or whose own action acts on what its request names,
    fails the generation."""
    table = source["actionTable"]
    rows = {row["action"]: row for row in table["rows"]}
    others = [action for action in rows if action in authorized and action != checked_as]
    if checked_as in rows or not others or set(others) != authorized - {checked_as}:
        return resources, None
    lead = ACTION_TABLE_LEAD_RE.match(table["lead"])
    feature = "".join(word.capitalize() for word in lead.group("feature").split()) if lead else ""
    name = operation.split(":", 1)[1]
    if not feature or not name.endswith(feature) or name == feature or resources:
        raise ValueError(f"{operation}: the Service Reference authorizes it by the actions of the vendored table "
                         f"'{table['lead']}', which names no such operation, or one acting on what its request names")
    return ([{**_scoped_resource(operation, action, rows[action]["scope"], known, formats, models), "action": action}
             for action in others], {action: known[action] for action in others})


def policy_note_resources(operation: str, checked_as: str, resources: list[dict], source: dict,
                          known: dict[str, list[str]], authorized: set[str], formats: dict[str, str],
                          models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation a note under its namespace's vendored example policies says needs permissions
    beside its own on a resource of its request (`policyNotes`, `POLICY_NOTE_RE`), and its actions: its own action on
    what the rules read, then each action the policy the note is under allows beside those the sentence leading it
    names, which the Service Reference lists the operation as authorized by (`authorized`), on the note's scope
    (`_scoped_resource`). RestoreTableFromBackup and RestoreTableToPointInTime are checked as `dynamodb:PutItem`,
    `UpdateItem`, `DeleteItem`, `GetItem`, `Query`, `Scan` and `BatchWriteItem` on the table their `TargetTableName`
    names ("DynamoDB read and write permissions on the target table", under policies allowing `CreateBackup` and
    `RestoreTableFromBackup`, or `RestoreTableFromBackup` and `DescribeBackup`, with those seven), in the order the
    first such policy allows them, which does not change what it allows. The resources as they are and none for an
    operation no note names; notes giving it other actions or scopes, or an action the reference does not list it as
    authorized by, fail the generation."""
    namespace, name = operation.split(":", 1)
    said: dict[tuple[frozenset[str], str], tuple[str, ...]] = {}
    for example in source["policyNotes"]["examples"]:
        led = {code if ":" in code else f"{namespace}:{code}" for code in example["lead"]["code"]}
        allowed = tuple(dict.fromkeys(action for statement in example["statements"] if statement["effect"] == "Allow"
                                      for action in statement["actions"] if action not in led))
        for note in example["notes"]:
            if (match := POLICY_NOTE_RE.match(note["text"])) and match.group("operation") == name:
                said.setdefault((frozenset(allowed), match.group("scope")), allowed)
    if not said:
        return resources, None
    if len(said) != 1:
        raise ValueError(f"{operation}: the vendored example policies' notes give it "
                         f"{[(sorted(actions), scope) for actions, scope in said]}, not one set of actions on one "
                         f"resource")
    (_, scope), allowed = next(iter(said.items()))
    if not allowed or checked_as in allowed or not set(allowed) <= authorized:
        raise ValueError(f"{operation}: the vendored example policies' notes give it {list(allowed)}, beside its own "
                         f"action, not all of which the Service Reference lists it as authorized by")
    rows = [{**resource, "action": checked_as} for resource in resources]
    rows += [{**_scoped_resource(operation, action, scope, known, formats, models), "action": action}
             for action in allowed]
    return rows, {checked_as: known[checked_as], **{action: known[action] for action in allowed}}


# The words an API reference gives the resource of an action an operation needs, naming ARNs of a type its request
# gives: "the ARN of each view you want to retrieve".
ARNS_OF_RE = re.compile(r"^the ARN of (?:each|every) (?P<thing>[a-z]+(?: [a-z]+)*?) (?:you|that|which|to)\b", re.I)


def minimum_permission_resources(operation: str, checked_as: str, resources: list[dict], source: dict,
                                 known: dict[str, list[str]], authorized: set[str],
                                 models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose namespace's vendored API reference lists its minimum permissions, each
    action with the words its page gives its resource (`minimumPermissions`), and its actions: the rules' reading as
    the operation's own action, first, then each action beside it that the Service Reference lists the operation as
    authorized by (`authorized`) and whose words name the ARN of each thing of a type the Service Reference gives that
    action, on each ARN the request's member of those ARNs gives, a top-level member named after the type
    (`ViewArns`, a list, or `<Type>Arn`): BatchGetView is checked as resource-explorer-2:GetView on each view its
    `ViewArns` gives ("Resource: the ARN of each view you want to retrieve"). The resources as they are and none for an
    operation listed with nothing else of its namespace, or whose words name no ARNs of such a member."""
    if checked_as not in authorized or authorized == {checked_as}:
        return resources, None
    name = operation.split(":", 1)[1]
    row = next((found for found in source["minimumPermissions"] if found["operation"] == name), None)
    if row is None:
        return resources, None
    shapes = member_shapes(models, name)
    extra: list[tuple[str, str, str]] = []
    for permission in row["permissions"]:
        action = permission["action"]
        words = ARNS_OF_RE.match(permission["resource"])
        if action == checked_as or action not in authorized or words is None:
            continue
        kinds = [kind for kind in known.get(action, []) if stem(kind) == stem(words.group("thing"))]
        if len(kinds) != 1:
            raise ValueError(f"{operation}: the vendored minimum permissions check {action} on {words.group(0)!r}, no "
                             f"type the Service Reference gives that action")
        paths = []
        for member, shape in shapes.items():
            held = next((model["shapes"][shape] for model in models.values() if shape in model["shapes"]), None)
            if held is None or stem(member) != stem(kinds[0]):
                continue
            if member.endswith("Arns") and held["type"] == "list":
                paths.append(member + "[]")
            elif member.endswith("Arn") and held["type"] == "string":
                paths.append(member)
        if len(paths) != 1:
            raise ValueError(f"{operation}: the vendored minimum permissions check {action} on {words.group(0)!r}, "
                             f"which {len(paths)} members of its request hold")
        extra.append((action, kinds[0], paths[0]))
    if not extra:
        return resources, None
    rows = [{**resource, "action": checked_as} for resource in resources]
    rows += [{"types": [kind], "arn": path, "action": action} for action, kind, path in extra]
    return rows, {checked_as: known[checked_as], **{action: known[action] for action, _, _ in extra}}



# A clause of botocore's documentation of an operation saying its request needs an action beside the one it is checked
# as when it sets a member, in each wording botocore gives one, as GetClusterCredentials': "If the DbGroups parameter
# is specified, the IAM policy must allow the redshift:JoinGroup action with access to the listed dbgroups." and "In
# addition, if the AutoCreate parameter is set to True, then the policy must include the redshift:CreateClusterUser
# permission."
DOCUMENTED_CLAUSES = (
    re.compile(r"If the (?P<member>\w+) parameter is specified, the IAM policy must allow the "
               r"(?P<action>[a-z0-9-]+:\w+) action with access to the listed (?P<words>[a-z]+(?: [a-z]+)*)\."),
    re.compile(r"[Ii]f the (?P<member>\w+) parameter is set to (?P<value>\w+), then the policy must include the "
               r"(?P<action>[a-z0-9-]+:\w+) permission\."),
)


def documented_clauses(models: dict[str, dict], operation: str) -> list[dict]:
    """The clauses (`DOCUMENTED_CLAUSES`) botocore's documentation of the operation gives, each once, with its member,
    its action and the words naming the resources it is on or the value the member is set to, read from the
    documentation's text with its markup taken out."""
    found: list[dict] = []
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None:
            continue
        text = re.sub(r"\s+([,.])", r"\1", re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", spec.get("documentation", ""))))
        for pattern in DOCUMENTED_CLAUSES:
            for match in pattern.finditer(text):
                clause = {key: value for key, value in match.groupdict().items() if value is not None}
                if clause not in found:
                    found.append(clause)
    return found


def _input_member(models: dict[str, dict], operation: str, member: str) -> dict | None:
    """The shape of the top-level member of the operation's request of that name, as botocore models it; None for a
    request without one."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        reference = model["shapes"][spec["input"]["shape"]].get("members", {}).get(member)
        if reference is not None:
            return model["shapes"][reference["shape"]]
    return None


def documented_clause_resources(operation: str, checked_as: str, resources: list[dict], clauses: list[dict],
                                known: dict[str, list[str]], authorized: set[str], formats: dict[str, str],
                                models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose botocore documentation names an action its request needs beside the one it
    is checked as when it sets a member (`documented_clauses`), and those actions, each with the types the Service
    Reference gives it (`known`), every one an action the reference lists the operation as authorized by
    (`authorized`). Each resource the rules read is checked as the operation's own action. An action on "the listed"
    resources of a type is checked on each of them, the type's own variable, the one named after it, filled from the
    member, and each other from the member the rules fill the same variable from: GetClusterCredentials is checked as
    redshift:JoinGroup on `dbgroup:<ClusterIdentifier>/<each of DbGroups>`, and on none where it gives no DbGroups.
    An action needed when the member is set to a value is checked, then, on the resources the rules read of the types
    the reference gives it, the value as a request sends it (a boolean's `true`): redshift:CreateClusterUser on the
    `dbuser` when `AutoCreate` is true. A clause on a member the request does not have, of an action the reference
    does not list for the operation, or that places the action on no resource the rules can read, is refused."""
    if not clauses:
        return resources, None
    name = operation.split(":", 1)[1]
    paths = request_members(models, name)
    found = [{**resource, "action": checked_as} for resource in resources]
    actions = {checked_as: known[checked_as]}
    for clause in clauses:
        action, member = clause["action"], clause["member"]
        shape = _input_member(models, name, member)
        if action not in authorized or action not in known or shape is None:
            raise ValueError(f"{operation}: botocore's documentation needs {action} when {member} is set, which the "
                             f"Service Reference does not list it as authorized by or its request does not have")
        if "words" in clause:
            kind = next((kind for kind in known[action] if stem(kind) == stem(clause["words"])), None)
            variables = [] if kind is None else [variable for variable in VARIABLE_RE.findall(formats.get(kind, ""))
                                                 if variable not in KNOWN_VARIABLES]
            own = [variable for variable in variables if stem(variable) == stem(kind)]
            fill = {variable: paths.get(member) if variable in own
                    else next((resource["fill"][variable] for resource in resources
                               if variable in (resource.get("fill") or {})), None) for variable in variables}
            if kind is None or len(own) != 1 or None in fill.values():
                raise ValueError(f"{operation}: botocore's documentation needs {action} on the listed "
                                 f"{clause['words']}, of no type the Service Reference gives it whose variables the "
                                 f"request's {member} and the rules fill")
            # Named only where the request gives the member, as the clause says ("If the DbGroups parameter is
            # specified"): beside a variable another member fills, one it leaves out would be read as any.
            found.append({"type": kind, "fill": fill, "unless": {paths[member]: [None]}, "action": action})
        else:
            value = clause["value"].lower() if shape["type"] == "boolean" else clause["value"]
            named = [resource for resource in resources if set(_kinds(resource)) & set(known[action])]
            if not named:
                raise ValueError(f"{operation}: botocore's documentation needs {action} when {member} is {value}, "
                                 f"on no resource the rules read of the types the Service Reference gives it")
            found += [{**resource, "when": {**(resource.get("when") or {}), member: [value]}, "action": action}
                      for resource in named]
        actions[action] = known[action]
    return found, actions


def _request_member_paths(models: dict[str, dict], operation: str) -> dict[str, str]:
    """Each member of the operation's request, at any depth of structures and of lists of them, by its path
    (`Name.Field`, `Name[].Field`), with its name."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec:
            continue
        pending = [(spec["input"]["shape"], "", frozenset({spec["input"]["shape"]}))]
        while pending:
            shape_name, prefix, seen = pending.pop()
            for name, member in model["shapes"][shape_name].get("members", {}).items():
                path = f"{prefix}.{name}" if prefix else name
                found.setdefault(path, name)
                inner = model["shapes"][member["shape"]]
                if inner["type"] == "structure" and member["shape"] not in seen:
                    pending.append((member["shape"], path, seen | {member["shape"]}))
                elif inner["type"] == "list" and inner["member"]["shape"] not in seen \
                        and model["shapes"][inner["member"]["shape"]]["type"] == "structure":
                    pending.append((inner["member"]["shape"], path + "[]", seen | {inner["member"]["shape"]}))
    return found


def member_named_actions(models: dict[str, dict], operation: str, authorized: set[str]) -> dict[str, list[str]]:
    """Each action of the operation's namespace the Service Reference lists it as authorized by (`authorized`), beside
    its own, with the paths of the members of its request named after it, at any depth: by the action's name
    (CreateScheduledAction's `TargetAction.PauseCluster`, for redshift:PauseCluster), or by its name past the
    operation's (UpdateMemory's `...recordExpirySpecification`, for UpdateMemoryRecordExpirySpecification). The
    member is what the request asks the action of: it is given where the request asks it."""
    namespace, name = operation.split(":", 1)
    paths = _request_member_paths(models, name)
    found: dict[str, list[str]] = {}
    for action in sorted(authorized):
        if namespace_of(action) != namespace or action.split(":", 1)[1] == name:
            continue
        own = action.split(":", 1)[1]
        names = {own.lower()} | ({own[len(name):].lower()} if own.startswith(name) and own != name else set())
        named = sorted(path for path, last in paths.items() if last.lower() in names)
        if named:
            found[action] = named
    return found


# The keys of a resource naming a member of the request, by path, as a resource of the operation a member's
# structure is the request of is read under that member: those whose values are paths, and those whose keys are.
_VALUE_PATHS = ("fill",)
_KEY_PATHS = ("when", "unless", "arnOf", "defaults")


def _rerooted(resource: dict, under: str, paths: dict[str, str]) -> dict | None:
    """The resource with each member path it reads read under the member `under`, where the member holds the request
    the resource was read of; None for a resource reading a member the member's structure does not have (`paths`,
    the request's), or reading the request otherwise than by its fill, find, ARN and conditions."""
    if set(resource) - {"type", "types", "fill", "find", "arn", "when", "unless", "arnOf", "defaults", "made",
                        "apis"}:
        return None

    def moved(path: str) -> str | None:
        full = f"{under}.{path}"
        return full if re.sub(r"(\[]|\{})$", "", full) in paths else None

    found = {key: value for key, value in resource.items() if key != "apis"}
    for key in _VALUE_PATHS:
        if key in found:
            found[key] = {variable: moved(member) for variable, member in found[key].items()}
            if None in found[key].values():
                return None
    for key in _KEY_PATHS:
        if key in found:
            found[key] = {moved(member): value for member, value in found[key].items()}
            if None in found[key]:
                return None
    if "find" in found:
        found["find"] = [moved(member) for member in found["find"]]
        if None in found["find"]:
            return None
    if "arn" in found:
        found["arn"] = moved(found["arn"])
        if found["arn"] is None:
            return None
    return found


def member_named_resources(operation: str, checked_as: str, resources: list[dict], actions: dict | None,
                           named: dict[str, list[str]], known: dict[str, list[str]], formats: dict[str, str],
                           models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose request has a member named after an action the Service Reference lists it
    as authorized by (`member_named_actions`), and the actions it is checked as: that action on what the member names,
    the member holding the request of the operation of the action's name, read as that operation's is under the
    member (CreateScheduledAction's `TargetAction.PauseCluster`, a PauseCluster request, checked as
    redshift:PauseCluster on `cluster:<TargetAction.PauseCluster.ClusterIdentifier>`), so where the request gives the
    member alone. Each resource of the operation is checked as its own action, beside any actions `actions` gives it
    already. A member of an action of no operation, or of whose resources it names none, gives nothing."""
    name = operation.split(":", 1)[1]
    paths = _request_member_paths(models, name)
    found = resources if actions is not None else [{**resource, "action": checked_as} for resource in resources]
    checked = dict(actions or {checked_as: known[checked_as]})
    for action, members in named.items():
        own = action.split(":", 1)[1]
        if action not in known or not any(own in model["operations"] for model in models.values()):
            continue
        # Only the resources are taken here, and without prefixes an id list is read as one of them, not as `targets`.
        read = entry_for(action, {"action": action, "types": known[action]}, formats, models, {})["resources"]
        rerooted = [moved for member in members for resource in read
                    if (moved := _rerooted(resource, member, paths)) is not None]
        if rerooted:
            found = found + [{**resource, "action": action} for resource in rerooted]
            checked[action] = known[action]
    return (found, checked) if set(checked) != {checked_as} else (resources, actions)

def verify_group_actions(vendored: dict, documents: list[dict]) -> list[str]:
    """An operation checked as the actions a namespace's vendored groups place whose actions the Service Reference no
    longer lists as the ones it is authorized by."""
    authorized = authorized_by(documents)
    untrue = []
    for operation, entry in sorted(vendored["operations"].items()):
        source = load_permission_source(namespace_of(operation)) if "actions" in entry else None
        if source is None or "groups" not in source or set(entry["actions"]) == authorized.get(operation, set()):
            continue
        untrue.append(f"AWS lists {sorted(authorized.get(operation, set()))} as the actions {operation} is authorized "
                      f"by, not {sorted(entry['actions'])} as the vendored groups place")
    return untrue


ACTION_NAME_RE = re.compile(r"^[a-z0-9-]+:[A-Za-z0-9]+(-[A-Za-z0-9]+)*$")


def _actions_in(value: object) -> set[str]:
    """Every action a part of a generated table names, as a value or a key, at any depth."""
    if isinstance(value, str):
        return {value} if ACTION_NAME_RE.match(value) else set()
    if isinstance(value, dict):
        return {key for key in value if ACTION_NAME_RE.match(key)} | {
            action for held in value.values() for action in _actions_in(held)}
    if isinstance(value, list):
        return {action for held in value for action in _actions_in(held)}
    return set()


def unread_tables() -> tuple[dict, dict, dict, dict, dict[str, dict[str, list[str]]]]:
    """What `unread_actions` reads beside the reference: the generated authorized-actions, tag-on-create and
    passed-connectors tables, the vendored Smithy required actions, and the methods of each operation's routes, as the
    authorized-actions table reads them (`route_methods`)."""
    authorized_table = json.loads(AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))
    return (authorized_table, json.loads(TAG_ON_CREATE.read_text(encoding="utf-8")),
            json.loads(PASSED_NETWORK_CONNECTORS.read_text(encoding="utf-8")),
            json.loads(SMITHY_REQUIRED.read_text(encoding="utf-8")),
            route_methods(json.loads(ROUTES_FILE.read_text(encoding="utf-8")),
                          authorized_table.get("scopeNamespaces")))


def unread_actions(documents: list[dict], operations: dict[str, dict], authorized_table: dict,
                   tag_on_create: dict, connectors: dict, smithy: dict,
                   methods: dict[str, dict[str, list[str]]], *,
                   response: dict[str, dict[str, dict]]) -> dict[str, dict[str, str]]:
    """Each operation's actions that the Service Reference lists it as authorized by, of its own namespace, that no
    generated table checks: not the action it is checked as (the method of one of its routes, `methods`, for one
    authorized by it), not one a
    section of the authorized-actions table gives it (`OPERATION_SECTIONS`) or its namespace (`NAMESPACE_SECTIONS`),
    not one this file checks it as (`actions`), not one the reference marks as tagging only, which the tag-on-create
    table reads, nor one that table checks the operation as, and not the network connector the passed-connectors
    table checks, or an action checked against a response item. No source the generators read says when such an action is
    needed: botocore names no member after it and its documentation no clause for it, and no vendored page gives a
    sentence for it. A listed action may be needed only for some requests, be another way to grant the call, or not
    be needed at all, so none is checked by default; each is read as soon as a source says when, by the generators'
    next run. Each is `required` where AWS's Smithy model of the operation requires it (`smithy`), which rules out
    the other meanings but still says not when, and `listed` otherwise. Only operations this file reads are
    listed."""
    covered: dict[str, set[str]] = {}
    for section in OPERATION_SECTIONS:
        for namespace, by_operation in authorized_table.get(section, {}).items():
            for operation, held in by_operation.items():
                covered.setdefault(f"{namespace}:{operation}", set()).update(_actions_in(held))
    for namespace, by_model in authorized_table.get("authorizedByModel", {}).items():
        for by_operation in by_model.values():
            for operation, action in by_operation.items():
                covered.setdefault(f"{namespace}:{operation}", set()).add(action)
    for namespace, listed in authorized_table.get("authorizedByMethod", {}).items():
        for operation in listed:
            covered.setdefault(f"{namespace}:{operation}", set()).update(
                f"{namespace}:{method}" for method in methods.get(namespace, {}).get(operation, []))
    by_namespace = {namespace: _actions_in(held) for section in NAMESPACE_SECTIONS
                    for namespace, held in authorized_table.get(section, {}).items()}
    for operation, entry in connectors.get("operations", {}).items():
        if "connectors" in entry:
            covered.setdefault(operation, set()).add(":".join(regen_iam_passed_network_connectors.ACTION))
    for operation, entry in tag_on_create.get("operations", {}).items():
        covered.setdefault(operation, set()).update(entry.get("tagging", []))
    for operation, selected in response.items():
        covered.setdefault(operation, set()).update(entry["action"] for entry in selected.values())
    tagging = {f"{document.get('Name')}:{action.get('Name')}" for document in documents
               for action in document.get("Actions") or []
               if ((action.get("Annotations") or {}).get("Properties") or {}).get("IsTaggingOnly") is True}
    required = smithy.get("requiredActions", {})
    found: dict[str, dict[str, str]] = {}
    for operation, listed in sorted(authorized_by(documents).items()):
        entry = operations.get(operation)
        if entry is None:
            continue
        namespace = namespace_of(operation)
        skipped = covered.get(operation, set()) | by_namespace.get(namespace, set()) | set(entry.get("actions", {}))
        unread = sorted(action for action in listed if namespace_of(action) == namespace
                        and action != entry["action"] and action not in skipped and action not in tagging)
        if unread:
            found[operation] = {action: "required" if action in required.get(operation, []) else "listed"
                                for action in unread}
    return found


def verify_api_actions(vendored: dict, documents: list[dict]) -> list[str]:
    """An operation checked as an action its namespace's vendored guide asks permission to call the API of
    (`apiPermissions`) that the Service Reference no longer lists among the actions it is authorized by."""
    authorized = authorized_by(documents)
    untrue = []
    for operation, entry in sorted(vendored["operations"].items()):
        source = load_permission_source(namespace_of(operation)) if "actions" in entry else None
        if source is None or "apiPermissions" not in source:
            continue
        asked = {permission["action"] for permission in source["apiPermissions"]}
        dropped = sorted(action for action in entry["actions"]
                         if action in asked and action not in authorized.get(operation, set()))
        if dropped:
            untrue.append(f"AWS no longer lists {', '.join(dropped)} among the actions {operation} is authorized by, "
                          f"as the file checks it")
    return untrue


def with_empty_variables(resources: list[dict], examples: list[dict], formats: dict[str, str]) -> list[dict]:
    """The resources, each filling a variable from an optional member, named only when the request gives it
    (`unless`), followed, where the vendored pages give an example ARN of its type with that variable empty, by the
    same resource with the variable empty for a request leaving the member out (`fixed`, `when`): "The ARN for an npm
    package without a scope has the empty string for the namespace field", `package/my_domain/my_repo/npm//react`,
    so a CodeArtifact package request with no `namespace` names its package with an empty namespace."""
    empty: dict[str, set[str]] = {}
    for example in examples:
        for kind, arn_format in formats.items():
            match = _format_pattern(arn_format).fullmatch(example["arn"])
            if match:
                empty.setdefault(kind, set()).update(v for v, value in match.groupdict().items() if value == "")
    found = []
    for resource in resources:
        found.append(resource)
        for variable in sorted(empty.get(resource.get("type", ""), set())):
            member = (resource.get("fill") or {}).get(variable)
            if member is not None and resource.get("unless") == {member: [None]}:
                found.append(_left_out(resource, variable, ""))
    return found


def _left_out(resource: dict, variable: str, value: str) -> dict:
    """The resource for a request leaving out the member filling its variable, the variable holding `value` instead
    (`fixed`), named only then (`when`)."""
    member = resource["fill"][variable]
    return {**{key: kept for key, kept in resource.items() if key not in ("fill", "unless")},
            "fill": {key: path for key, path in resource["fill"].items() if key != variable},
            "fixed": {**resource.get("fixed", {}), variable: value}, "when": {member: [None]}}


@dataclass(frozen=True)
class ExampleEvidence:
    """What a namespace's vendored examples show (`example_evidence`): the types whose ARNs each member or field holds
    (`arns`), by its name; the member filling the one variable of each type's ARN (`fills`, by type, the variable by
    member); the members each type is found by (`finds`, by type); and the types each member reaches through the
    resource it names, with that resource's type (`throughs`, by member)."""
    arns: dict[str, frozenset[str]]
    fills: dict[str, dict[str, str]]
    finds: dict[str, frozenset[str]]
    throughs: dict[str, frozenset[tuple[str, str]]]


_EXAMPLE_EVIDENCE: dict[str, ExampleEvidence] = {}


def _example_records(value: object) -> Iterator[dict]:
    """Each JSON object of an answer, at any depth."""
    if isinstance(value, dict):
        yield value
        for held in value.values():
            yield from _example_records(held)
    elif isinstance(value, list):
        for held in value:
            yield from _example_records(held)


def _example_arn(value: object, formats: dict[str, str]) -> list[tuple[str, dict[str, str]]]:
    """Each type of the formats an example value is an ARN of, with the values of its own variables, each of them
    given."""
    if not isinstance(value, str) or not value.startswith("arn:"):
        return []
    found = []
    for kind, arn_format in sorted(formats.items()):
        matched = _format_pattern(arn_format).fullmatch(value)
        if matched and all(matched.groupdict().values()):
            found.append((kind, matched.groupdict()))
    return found


def _arn_field_kinds(field: str, formats: dict[str, str]) -> list[str]:
    """The types a field is named as the ARN of: `TenantDatabaseARN`, a `tenant-database`'s."""
    return [kind for kind in sorted(formats)
            if re.search(r"arns?$", field, re.IGNORECASE) and stem(field) == stem(kind)]


def example_evidence(namespace: str, formats: dict[str, str]) -> ExampleEvidence | None:
    """What the namespace's vendored examples (`CLI_EXAMPLE_SOURCES`) show, None for a namespace they are not granted.
    A member or a field holds ARNs of each type its values are ARNs of, a request's member and an answer's field of one
    name alike: DescribePendingMaintenanceActions' `ResourceIdentifier` holds a `db` in the request of botocore's
    example and a `cluster` in the answer of the CLI's. A field of an answered object holding an ARN of a type whose
    format has one variable of its own fills that variable where its value is the ARN's: `GlobalClusterIdentifier`
    beside `GlobalClusterArn`. And a member of the request whose value the object holding the ARN holds in a field of
    the member's name, which is none of the ARN's variables, finds the resource: ModifyDBProxyEndpoint's
    `DBProxyEndpointName`, beside the `prx-endpoint-0123a01b12345c0ab` of its endpoint's ARN. An object holding no ARN
    is of a type whose one variable of its own it holds a field of the name of, and such a member finds that type too:
    DeleteDBShardGroup's `DBShardGroupIdentifier`, beside the `DBShardGroupResourceId` of a shard group's
    `${DbShardGroupResourceId}`. A field named as the ARN of a type (`_arn_field_kinds`) holds that type's alone, and
    the object holding it is of that type whatever its example's value is: the RDS guide's `TenantDatabaseARN` of
    `arn:aws:rds:us-east-1:123456789012:db:my-cdb-inst:pdb-test` is a tenant database's, which its
    `DBInstanceIdentifier` and `TenantDBName` find. A member finding a resource names or identifies it (`kind_of`): the
    `Engine` a create's answer gives back finds nothing. A field filling two variables, or a type filled by two fields,
    fills nothing. And a member naming the resource an object is of, by filling or finding it, reaches each other type
    the object names or identifies in a field named after it (`related`) through that resource: DeleteDataGroup's
    `DataGroupIdentifier` names a data group whose object holds the `DBClusterIdentifier` of its cluster. Only an object
    whose ARN's field is named after its type (`related`) is that type's own, which what it holds finds or reaches
    through: a data group's restore window holds the ARN of one of its automated backups, which the data group's
    identifier does not find."""
    path = CLI_EXAMPLE_SOURCES.get(namespace)
    if path is None:
        return None
    if namespace in _EXAMPLE_EVIDENCE:
        return _EXAMPLE_EVIDENCE[namespace]
    examples = json.loads(path.read_text(encoding="utf-8"))["namespaces"][namespace]["examples"]
    arns: dict[str, set[str]] = {}
    fills: dict[str, dict[str, set[str]]] = {}
    finds: dict[str, set[str]] = {}
    throughs: dict[str, set[tuple[str, str]]] = {}
    for example in examples:
        request = example["request"]
        for member, given in request.items():
            for value in given if isinstance(given, list) else [given]:
                for kind, _ in _example_arn(value, formats):
                    arns.setdefault(member, set()).add(kind)
        def finding(record: dict, kind: str, variables: dict[str, str]) -> None:
            naming = set()
            for member, held in record.items():
                if kind_of(member) and request.get(member) == held:
                    if held not in variables.values():
                        finds.setdefault(kind, set()).add(member)
                    naming.add(member)
            for member, given in request.items():
                if kind_of(member) in ("id", "identifier") and given in variables.values() and given not in (
                        variables.get(known) for known in KNOWN_VARIABLES):
                    naming.add(member)
            for member in naming:
                for other, held in record.items():
                    if other in naming or not isinstance(held, str) or kind_of(other) not in ("id", "identifier",
                                                                                            "name"):
                        continue
                    for reached in formats:
                        if reached != kind and stem(other) and related(stem(other), stem(reached)):
                            throughs.setdefault(member, set()).add((kind, reached))

        for record in _example_records(example["response"]):
            held_arn = False
            for field, value in record.items():
                named = _arn_field_kinds(field, formats)
                fitted = [(kind, variables) for kind, variables in _example_arn(value, formats)
                          if not named or kind in named]
                if named and not fitted and isinstance(value, str):
                    fitted = [(named[0], {})] if len(named) == 1 else []
                for kind, variables in fitted:
                    held_arn = True
                    if variables:
                        arns.setdefault(field, set()).add(kind)
                    own = [variable for variable in variables if variable not in KNOWN_VARIABLES]
                    for other, held in record.items():
                        if other != field and isinstance(held, str) and len(own) == 1 and held == variables[own[0]]:
                            fills.setdefault(kind, {}).setdefault(other, set()).add(own[0])
                    # Only the type's own object, its ARN's field named after it, is found by what it holds: a data
                    # group's restore window holds the ARN of one of its backups beside the data group's identifier.
                    if named or stem(field) and related(stem(field), stem(kind)):
                        finding(record, kind, variables)
            if held_arn:
                continue
            for kind, arn_format in sorted(formats.items()):
                own = [variable for variable in VARIABLE_RE.findall(arn_format) if variable not in KNOWN_VARIABLES]
                fields = [field for field in record if len(own) == 1 and field.lower() == own[0].lower()
                          and isinstance(record[field], str)]
                if fields:
                    finding(record, kind, {own[0]: record[fields[0]]})
    filled = {}
    for kind, by_member in fills.items():
        single = {member: next(iter(variables)) for member, variables in by_member.items() if len(variables) == 1}
        if len(single) == 1:
            filled[kind] = single
    _EXAMPLE_EVIDENCE[namespace] = ExampleEvidence(
        {member: frozenset(kinds) for member, kinds in arns.items()}, filled,
        {kind: frozenset(members) for kind, members in finds.items()},
        {member: frozenset(reached) for member, reached in throughs.items()})
    return _EXAMPLE_EVIDENCE[namespace]


def _named_members(resource: dict) -> set[str]:
    """The members a resource reads: the one holding its ARN, those filling its variables, those its service finds it
    by, and the one it is named through."""
    named = set((resource.get("fill") or {}).values()) | set(resource.get("find") or [])
    named.update(resource[key] for key in ("arn", "through") if isinstance(resource.get(key), str))
    return named


def with_examples(resources: list[dict], operation: str, types: list[str], formats: dict[str, str],
                  models: dict[str, dict]) -> list[dict]:
    """The resources, each top-level member of the request no resource reads read as the namespace's examples show
    (`example_evidence`): one holding ARNs of types the action acts on holds them (CreateBlueGreenDeployment's
    `Source`, a `db` or a `cluster`); and a type no resource names yet is filled by the one member the examples show
    filling its one variable (FailoverGlobalCluster's `GlobalClusterIdentifier`, its `global-cluster`), or else found
    by the members they show finding it, one of them read by no other resource (ModifyDBProxyEndpoint's
    `DBProxyEndpointName`, its `proxy-endpoint`; DeleteTenantDatabase's `DBInstanceIdentifier`, its instance's too, and
    `TenantDBName`, its `tenant-database`), or else
    named through the member they show naming a resource of a type the action does not act on that names it
    (ModifyDataGroup's `DataGroupIdentifier`, its data group's `cluster`): the reader asks the service for the ARN of
    the caller's resource at the other end."""
    evidence = example_evidence(namespace_of(operation), formats)
    if evidence is None:
        return resources
    top = [member for member, path in request_members(models, operation.split(":", 1)[1]).items() if path == member]
    read = set().union(*(_named_members(resource) for resource in resources))

    # An ARN member of several types names the one it is named after, as `with_documented` takes it: FailoverGlobal
    # Cluster's `TargetDbClusterIdentifier` its `cluster`, leaving its `global-cluster` to be named.
    def naming(resource: dict) -> list[str]:
        kinds = _kinds(resource)
        if "arn" not in resource or len(kinds) < 2 or "." in resource["arn"]:
            return kinds
        held = stem(resource["arn"])
        return [kind for kind in kinds if held in ("", "resource") or related(held, stem(kind))]
    named = {kind for resource in resources for kind in naming(resource)}
    added = []
    for member in top:
        kinds = sorted(evidence.arns.get(member, frozenset()) & set(types))
        if kinds and member not in read:
            added.append({"types": kinds, "arn": member})
            read.add(member)
            named.update(kinds)
    for kind in types:
        if kind in named or kind not in formats:
            continue
        own = [variable for variable in VARIABLE_RE.findall(formats[kind]) if variable not in KNOWN_VARIABLES]
        filling = [member for member in top if member not in read
                   and len(own) == 1 and evidence.fills.get(kind, {}).get(member) == own[0]]
        # A member another resource reads may find this one beside a member of its own: a tenant database's
        # `DBInstanceIdentifier`, its instance's too, with its `TenantDBName`.
        finding = sorted(member for member in top if member in evidence.finds.get(kind, ()))
        if all(member in read for member in finding):
            finding = []
        if len(filling) == 1:
            added.append({"type": kind, "fill": {own[0]: filling[0]}})
        elif not filling and finding:
            added.append({"type": kind, "fill": {}, "find": finding})
    through: dict[str, list[str]] = {}
    named.update(kind for resource in added for kind in _kinds(resource))
    for kind in types:
        reaching = [member for member in top if member not in read and any(
            reached == kind and of not in types for of, reached in evidence.throughs.get(member, ()))]
        if kind not in named and len(reaching) == 1:
            through.setdefault(reaching[0], []).append(kind)
    added += [{"types": sorted(kinds), "through": member} for member, kinds in sorted(through.items())]
    return resources + added


# The namespaces whose API reference says, beside what an operation requires permission for, what a member of its
# request names: Bedrock Runtime's Converse page, what a request leaving a member out acts on ("If you omit
# projectIdentifier or specify default, this includes permission on the default project for your account",
# `omitted`), and which member names the resources the actions it is checked as deny inference on ("To deny all
# inference access to resources that you specify in the modelId field, you need to deny access to the
# bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions", `specified`); and the user guide's page on
# inference, which of the APIs the operations are need no resource of a type ("The Converse, Invoke, and Chat
# Completions APIs don't require a project resource", `unrequired`), and its page on viewing an inference profile,
# which member a GetInferenceProfile request names the profile in by its ARN or ID ("specify the Amazon Resource Name
# (ARN) or ID of the inference profile in the inferenceProfileIdentifier field", `identified`).
# tools/aws/fetch_bedrock_runtime_required_actions.py vendors each sentence with what it names, and
# `with_omitted_values`, `with_specified_resources` and `with_identified_resources` read them.
MEMBER_SOURCES = {"bedrock": fetch_bedrock_runtime_required_actions.OUTPUT}
MEMBER_FETCHERS = {"bedrock": fetch_bedrock_runtime_required_actions}


def member_sentences(operation: str, kind: str) -> list[dict]:
    """The sentences of a kind (`omitted`, `specified`, `unrequired`, `identified`) the operation's namespace's vendored
    pages give on a member of its request (`MEMBER_SOURCES`), each read again in the wording its fetcher takes: what it
    says must be what the file records, the operation too where the sentence names it."""
    namespace, name = operation.split(":", 1)
    return [row for row in vendored_sentences(namespace, kind) if row["operation"] == name]


def vendored_sentences(namespace: str, kind: str) -> list[dict]:
    """Every sentence of a kind the namespace's vendored pages give (`MEMBER_SOURCES`), each read again in the wording
    its fetcher takes: what it says must be what the file records, the operation too where the sentence names it."""
    source = MEMBER_SOURCES.get(namespace)
    if source is None:
        return []
    found = json.loads(source.read_text(encoding="utf-8")).get(kind, [])
    fetcher = MEMBER_FETCHERS[namespace]
    for row in found:
        said = fetcher.SENTENCES[kind](row["sentence"])
        if said is None or said != {key: value for key, value in row.items()
                                    if key not in fetcher.ROW_KEYS or key in said}:
            raise ValueError(f"{namespace}: the vendored sentence '{row['sentence']}' does not say what the file "
                             f"records of {row.get('member', row.get('type', kind))}")
    return found


def with_specified_resources(operation: str, checked_as: str, resources: list[dict], types: list[str],
                             formats: dict[str, str], specified: list[dict],
                             models: dict[str, dict]) -> list[dict]:
    """The resources, and the types the action the operation is checked as acts on that no resource names yet, named
    through the member the vendored API reference says names the resources that action denies inference on ("To deny
    all inference access to resources that you specify in the modelId field, you need to deny access to the
    bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions"), which the reader asks the service for:
    the foundation model or inference profile a Converse's `modelId` gives, and the models a profile reaches. A type
    of no variables of its own, the account's one, which every request names otherwise (Glue's `catalog`), is then
    one of those too, named only when the member names it: a Converse naming a foundation model is not checked on
    the account's `marketplace/model-endpoint/all-access`, so a grant of that model covers it. A sentence naming a
    member the request does not have, or actions other than the one the operation is checked as, is refused."""
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    for row in specified:
        if row["member"] not in members or checked_as not in row["actions"]:
            raise ValueError(f"{operation}: the vendored API reference says {row['member']} names what "
                             f"{' and '.join(row['actions'])} deny, but the request has no such member or is checked "
                             f"as {checked_as}")
    if not specified:
        return resources
    found = [resource for resource in resources
             if not (set(resource) == {"type", "fill"} and not resource["fill"] and resource["type"] in types
                     and not [v for v in VARIABLE_RE.findall(formats[resource["type"]]) if v not in KNOWN_VARIABLES])]
    return _through_unnamed(found, specified, types, formats)


def with_identified_resources(operation: str, resources: list[dict], types: list[str], formats: dict[str, str],
                              identified: list[dict], models: dict[str, dict]) -> list[dict]:
    """The resources, and the types the operation's action acts on that no resource names yet, named through the member
    the vendored user guide says a request specifies the ARN or ID of what it reads in ("To get information about an
    inference profile, send a GetInferenceProfile request with an Amazon Bedrock control plane endpoint and specify
    the Amazon Resource Name (ARN) or ID of the inference profile in the inferenceProfileIdentifier field"), which
    the reader asks the service for: the profile it holds of that ARN or ID, a system-defined or an application one,
    each of a type of its own whose ARNs share the member. A sentence naming a member the request does not have is
    refused."""
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    for row in identified:
        if row["member"] not in members:
            raise ValueError(f"{operation}: the vendored user guide says a request names what it reads in "
                             f"{row['member']}, but the request has no such member")
    return _through_unnamed(list(resources), identified, types, formats)


def _through_unnamed(found: list[dict], rows: list[dict], types: list[str], formats: dict[str, str]) -> list[dict]:
    """The resources, and the types the action acts on that none of them names, named through each row's member."""
    for row in rows:
        kinds = [kind for kind in types if kind in formats and not any(kind in _kinds(resource) for resource in found)]
        if kinds:
            found.append({"types": kinds, "through": row["member"]})
    return found


# The kinds of sentence the vendored user guide gives on inference profiles, read by `inference_routes`.
PROFILE_KINDS = ("kinds", "prefixes", "associated", "restricted", "evaluated", "keyed", "carried", "sourced", "set",
                 "listed", "patterns")
PLACEHOLDER_RE = re.compile(r"\b[A-Z]+(?:-[A-Z]+)*\b")


def placeholder_format(arn: str) -> str:
    """An ARN the user guide writes with each part a policy fills in capitals (`arn:aws:bedrock:REGION:ACCOUNT:
    inference-profile/global.MODEL-NAME`), as a format whose variables are named after them (`${Region}`,
    `${Account}`, `${ModelName}`)."""
    return PLACEHOLDER_RE.sub(lambda part: "${" + "".join(word.title() for word in part.group().split("-")) + "}", arn)


def braced_format(arn: str) -> str | None:
    """An ARN the user guide writes with its Region and account as braced placeholders (`arn:aws:bedrock:{region}:
    {account-id}:project/default`) as a format with those parts the format's `${Region}` and `${Account}`; None for one
    with a placeholder anywhere else."""
    parts = arn.split(":", 5)
    if len(parts) != 6:
        return None
    for at, variable in ((3, "${Region}"), (4, "${Account}")):
        if re.fullmatch(r"\{[a-z][a-z-]*\}", parts[at]):
            parts[at] = variable
    written = ":".join(parts)
    return None if "{" in written.replace("${", "") else written


def named_format(arn_format: str, partition: str, name: str) -> str | None:
    """The type's format with its partition `partition` and the one variable of its resource part `name` (an inference
    profile's `${ResourceId}` the profile's ID); None for a format whose resource part has another number of them."""
    head, _, resource = arn_format.rpartition(":")
    if len(VARIABLE_RE.findall(resource)) != 1 or "${Partition}" not in head:
        return None
    return head.replace("${Partition}", partition) + ":" + VARIABLE_RE.sub(lambda _: name, resource)


def format_type(arn_format: str, kinds: dict[str, str]) -> str | None:
    """The one type of the namespace whose format's pattern an ARN of `arn_format` matches; None for none, or more."""
    sample = format_sample(arn_format)
    found = [kind for kind, written in kinds.items() if format_pattern(written).fullmatch(sample)]
    return found[0] if len(found) == 1 else None


def answer_path(models: dict[str, dict], operation: str, shape: str) -> str | None:
    """The one member of the operation's answer holding values of the botocore shape `shape`, itself or in the
    structures it holds, each element of a list taken for the list (GetInferenceProfile's `models.modelArn`); None
    where it holds none, or more than one."""
    found = []
    for model in models.values():
        spec = model.get("operations", {}).get(operation)
        if spec is None or "output" not in spec:
            continue
        pending = [("", spec["output"]["shape"], 0)]
        while pending:
            prefix, name, depth = pending.pop()
            held = model["shapes"].get(name, {})
            if held.get("type") == "list":
                pending.append((prefix, held["member"]["shape"], depth))
            elif held.get("type") == "structure" and depth < 4:
                for member, member_spec in held.get("members", {}).items():
                    path = f"{prefix}.{member}" if prefix else member
                    if member_spec["shape"] == shape:
                        found.append(path)
                    else:
                        pending.append((path, member_spec["shape"], depth + 1))
    found = sorted(set(found))
    return found[0] if len(found) == 1 else None


def inference_routes(formats: dict[str, dict[str, str]], operations: dict[str, dict], data: Path,
                     namespaces: dict[str, list[str]]) -> dict[str, dict]:
    """What a request using an inference profile is checked on besides the profile, from the vendored user guide's
    pages on inference profiles (`PROFILE_KINDS`), for each operation of a namespace whose request names the profile
    through the member its API reference says names what inference actions deny (`specified`): by each type of
    profile the member may name, the routes from it, each to resources of one type, checked with the keys the route
    gives the profile's ARN.
    The prerequisites page says a policy granting an inference profile "must also specify the foundation model in each
    Region associated with it", of either kind of profile it names ("System-defined inference profiles begin with
    inference-profile and application inference profiles begin with application-inference-profile"), and that the
    models invoked through a profile are limited with `bedrock:InferenceProfileArn`: each type routes to the models
    its record lists (`listed`), the one member of the answer to the request the guide names a profile's ARN or ID in
    (`identified`: GetInferenceProfile's `models.modelArn`) holding ARNs of the model's type.
    The geographic and global pages say what a request using a cross-Region profile, a system-defined one ("Cross
    Region (system-defined) inference profiles"), is evaluated on: a geographic profile's "foundation model in each
    candidate destination Region", the models "listed in the geographic profile", whose evaluations "carry the
    destination Regions", in the key the global page says the service sets to `unspecified` "rather than the actual
    destination AWS Region" (`regionKey`); a global profile's "foundation model in the source Region, and the
    Region-agnostic global foundation model ARN", the ARNs its list of patterns gives (`from`, `to`), the one with no
    Region carrying `unspecified` (`regionless`). The profile's own evaluation "carries the source Region and doesn't
    include" the key, as a request using none does. A cross-Region profile of a model whose page says what a request
    naming it also needs routes there too, checked as the action the page names (`needed_routes`). A namespace the
    file does not read routes nothing. A sentence naming a type the namespace does not have, a pattern of no one type,
    or any two sentences disagreeing, is refused."""
    found: dict[str, dict] = {}
    for namespace in sorted(MEMBER_SOURCES):
        rows = {kind: vendored_sentences(namespace, kind) for kind in PROFILE_KINDS}
        if not rows["associated"] or namespace not in formats:
            continue
        kinds = formats[namespace]

        def one(kind: str, among: list[dict] | None = None) -> dict:
            given = rows[kind] if among is None else among
            if len(given) != 1:
                raise ValueError(f"{namespace}: the vendored user guide gives {len(given)} {kind} sentences on "
                                 f"inference profiles where one was read, not one: its pages changed")
            return given[0]

        def refuse(said: str) -> ValueError:
            return ValueError(f"{namespace}: the vendored user guide's pages on inference profiles {said}")

        prefixes = one("prefixes")
        typed = {prefixes["first"].lower(): prefixes["firstType"], prefixes["second"].lower(): prefixes["secondType"]}
        cross = typed.get(one("kinds")["kind"])
        associated, restricted = one("associated"), one("restricted")
        words = associated["reached"]
        reached = words.replace(" ", "-")
        if cross is None or not set(typed.values()) <= set(kinds) or reached not in kinds:
            raise refuse(f"name {sorted(typed.values())}, {cross} and {reached}, not types of the namespace")
        if restricted["reached"] != words:
            raise refuse(f"limit a {restricted['reached']} with {restricted['key']}, not the {words} a profile routes to")
        key, setting = restricted["key"], one("set")
        record = [row for row in vendored_sentences(namespace, "identified")
                  if set(typed.values()) <= set(operations.get(f"{namespace}:{row['operation']}", {}).get("types", []))]
        path = answer_path(load_models(data, set(namespaces.get(namespace, []))), one("identified", record)["operation"],
                           _shape_name(reached) + "Arn")
        if path is None:
            raise refuse(f"route to the {words} a profile's record lists, which no one member of its answer holds")
        routes = {kind: [{"listed": path, "type": reached, "keys": [key]}] for kind in sorted(typed.values())}
        by_page: dict[str, dict[str, list[dict]]] = {}
        for kind in PROFILE_KINDS:
            for row in rows[kind]:
                by_page.setdefault(row["page"], {}).setdefault(kind, []).append(row)
        for page, said in sorted(by_page.items()):
            if "evaluated" not in said:
                continue
            evaluated, keyed, sourced = (one(kind, said.get(kind, [])) for kind in ("evaluated", "keyed", "sourced"))
            carried = one("carried", said.get("carried", []))
            if (evaluated["source"], keyed["reached"], keyed["key"], sourced["key"]) != (words, words, key, key) \
                    or keyed["named"] != sourced["named"] or sourced["region"] != "source":
                raise refuse(f"say on {page} that a request using a profile is evaluated otherwise than on the {words} "
                             f"its record lists, with {key}, the profile's own in the source Region without it")
            if "destination" in evaluated:
                listed = one("listed", said.get("listed", []))
                if (evaluated["destination"], listed["reached"], carried["reached"]) != (words, words, words) \
                        or listed["profile"] != evaluated["profile"].lower() or carried.get("regions") != "destination" \
                        or setting["region"] != "destination":
                    raise refuse(f"say on {page} that a {evaluated['profile']} profile's {words} evaluations carry "
                                 f"something other than the destination Region of the {words} it lists")
                routes[cross][0]["regionKey"] = setting["key"]
                continue
            patterns = [(placeholder_format(row["arn"]), row) for row in said.get("patterns", [])]
            profile = [written for written, _ in patterns if format_type(written, kinds) == cross]
            to = [(written, row) for written, row in patterns if format_type(written, kinds) == reached]
            source = [written for written, row in to if row["where"] == "the source AWS Region"]
            agnostic = [written for written, row in to if row["arn"].startswith(evaluated["arn"].removesuffix("..."))]
            if (evaluated["agnostic"], carried["reached"]) != (words, f"global {words}") or len(profile) != 1 \
                    or len(to) != 2 or len(source) != 1 or len(agnostic) != 1 or source == agnostic \
                    or (evaluated["key"], evaluated["value"], carried.get("value")) \
                    != (setting["key"], setting["value"], setting["value"]) \
                    or not set(VARIABLE_RE.findall(source[0] + agnostic[0])) <= set(VARIABLE_RE.findall(profile[0])):
                raise refuse(f"give on {page} the ARNs of a {evaluated['profile']} profile and of the {words} it "
                             f"routes to other than as one pattern of each, the one of no Region carrying "
                             f"{setting['value']}")
            routes[cross].append({"from": profile[0], "to": [source[0], agnostic[0]], "type": reached,
                                  "keys": [key], "regionKey": setting["key"], "regionless": setting["value"]})
        needed = needed_routes(namespace, cross, kinds, namespaces, data)
        for operation, entry in sorted(operations.items()):
            if namespace_of(operation) != namespace:
                continue
            members = {row["member"] for row in member_sentences(operation, "specified")}
            for resource in entry.get("resources", []):
                held = {kind: list(routes[kind]) for kind in resource.get("types", []) if kind in routes}
                if resource.get("through") in members and held:
                    if cross in held:
                        held[cross] += [route for clients, route in needed if operation.split(":", 1)[1] in clients]
                    found[operation] = {"through": resource["through"], "types": held}
    return found


# ---------------------------------------------------------------------------------------------------------------------
# ACCESS_POINT_SOURCES: namespaces whose requests may be made through an access point, each with the vendored pages of
# its user guide on access points, read by `access_points`: S3's (tools/aws/fetch_s3_access_points.py) and those on
# access points for directory buckets for S3 Express One Zone (tools/aws/fetch_s3express_access_points.py).
# ---------------------------------------------------------------------------------------------------------------------
ACCESS_POINT_SOURCES = {"s3": fetch_s3_access_points.OUTPUT, "s3express": fetch_s3express_access_points.OUTPUT}
# The script that writes each namespace's source, whose pages `verify_sources` reads it against.
ACCESS_POINT_FETCHERS = {"s3": fetch_s3_access_points, "s3express": fetch_s3express_access_points}
# botocore's documentation of the member an operation takes an access point in, in its bucket's place: "When you use
# this action with an access point for general purpose buckets, you must provide the alias of the access point in place
# of the bucket name or specify the access point ARN".
ACCESS_POINT_MEMBER_RE = re.compile(r"\bWhen you use this (?:action|API operation|operation) with an access point\b"
                                    r"[^.]*?\bprovide the alias of the access point in place of the bucket name\b")
# botocore's documentation of what an access point's member holds by whether another was specified for it: "If
# VpcConfiguration is specified for this access point, then NetworkOrigin is VPC, [...]. Otherwise, NetworkOrigin is
# Internet".
SPECIFIED_RE = re.compile(r"\bIf (?P<specified>[A-Za-z]+) is specified for this access point, then (?P<member>[A-Za-z]+)"
                          r" is (?P<then>[A-Za-z]+)\b[^.]*\.\s*Otherwise, (?P=member) is (?P<otherwise>[A-Za-z]+)\b")
# botocore's documentation of the member of an access point's record that confines the connections it allows: "If
# this field is specified, this access point will only allow connections from the specified VPC ID."
CONFINED_RE = re.compile(r"\bthis access point will only allow connections from the specified (?P<what>[^.]+)\.")
# A part of an ARN format: a literal, a vendored `{placeholder}` or a reference `${Variable}`.
ARN_PART_RE = re.compile(r"[:/]")
# The heading of a column of the vendored table of operations compatible with access points: "Access point attached to
# an S3 bucket", "Access point attached to an FSx for ONTAP or FSx for OpenZFS volume".
ATTACHED_RE = re.compile(r"^Access point attached to an? (?P<attached>.+)$")
# A cell of that table saying its operation is supported, alone or before a note: "Supported", "Supported. For
# supported source and destination combinations, see [...]".
SUPPORTED_RE = re.compile(r"^Supported(?:\.(?: |$)|$)")


def format_thing(row: dict) -> str | None:
    """What a vendored access point format is the ARN of, in the singular: the thing an example ARN is introduced as an
    ARN of ("Following is an example of an access point ARN"), or the things a format is introduced as ARNs of
    ("Access point ARNs use the following format"); None for a format introduced otherwise ("ARNs for objects accessed
    through an access point")."""
    if "thing" in row:
        return row["thing"]
    return row["things"][:-len(" ARNs")] if row["things"].endswith(" ARNs") else None


def vendored_format_types(format_: str, kinds: dict[str, str]) -> list[tuple[str, dict[str, str]]]:
    """Each type of `kinds` whose reference format is the vendored `format_`, the user guide's `{placeholder}`s
    standing where the reference has a variable and its `aws` where the reference has `${Partition}` (the second part
    of every ARN), with each placeholder's variable. A part made of placeholders and literals stands where the
    reference has one variable and fills none: a directory bucket access point's `{myaccesspoint}--{zoneID}--xa-s3`,
    its name. An empty part stands where the reference has `${Region}`, which the reader matches empty
    (`FORMAT_VARIABLE_CLASSES`): a Multi-Region Access Point's `arn:aws:s3::{account-id}:accesspoint/
    {MultiRegionAccessPoint_alias}` is an `accesspoint`'s format with no Region, as it is a
    `multiregionaccesspoint`'s."""
    parts = ARN_PART_RE.split(format_)
    found = []
    for kind, reference in kinds.items():
        referenced = ARN_PART_RE.split(reference)
        if len(referenced) != len(parts) or ARN_PART_RE.findall(reference) != ARN_PART_RE.findall(format_):
            continue
        variables = {}
        for index, (part, other) in enumerate(zip(parts, referenced)):
            placeholder = re.fullmatch(r"\{([A-Za-z_-]+)\}", part)
            variable = re.fullmatch(r"\$\{(\w+)\}", other)
            if placeholder and variable:
                variables[placeholder.group(1)] = variable.group(1)
            elif variable and "{" in part and re.fullmatch(r"(?:\{[A-Za-z-]+\}|[A-Za-z0-9-]+)+", part):
                continue
            elif not part and other == "${Region}":
                continue
            elif part != other and not (index == 1 and other == "${Partition}" and part == "aws"):
                break
        else:
            found.append((kind, variables))
    return found


def vendored_format_type(format_: str, kinds: dict[str, str]) -> tuple[str, dict[str, str]]:
    """The one type of `kinds` whose reference format is the vendored `format_` (`vendored_format_types`), with each
    placeholder's variable. A format of no type, or of several, is refused."""
    found = vendored_format_types(format_, kinds)
    if len(found) != 1:
        raise ValueError(f"the vendored access point format {format_} is the format of {len(found)} types, not one")
    return found[0]


def access_point_underlying(vendored: dict, kinds: dict[str, str], namespace: str) -> tuple[list[str], str]:
    """Each thing the vendored pages say may underlie an access point ("the underlying bucket or Amazon FSx file
    system"), and the one of them that is a type of the namespace, whose resource a request through an access point
    attached to one is checked on as well. Pages giving no such type, or several, are refused."""
    underlying = sorted({thing for row in vendored["permit"] for thing in row["underlying"]})
    typed = [thing for thing in underlying if thing in kinds]
    if len(typed) != 1:
        raise ValueError(f"{namespace}: the vendored pages on access points say {underlying} underlie one, of which "
                         f"{typed} are types of the namespace, not one")
    return underlying, typed[0]


def access_point_attached(vendored: dict, operations: dict[str, dict], namespace: str,
                          kinds: dict[str, str]) -> dict[str, list[str]]:
    """By what an access point is attached to, as each column of the vendored table of operations compatible with
    access points names it (`ATTACHED_RE`), the operations of the request resource table its cells say are supported
    (`SUPPORTED_RE`); a page listing the operations an access point takes, under no column, gives those of one attached
    to the one type its pages say may underlie one (`access_point_underlying`), as the page on access points for
    directory buckets lists "the following S3 data operations". A column named otherwise is refused."""
    found = {}
    for row in vendored["operations"]:
        if "column" not in row:
            held = found.setdefault(access_point_underlying(vendored, kinds, namespace)[1], [])
            operation = f"{namespace}:{row['operation']}"
            if operation in operations:
                held.append(operation)
            continue
        named = ATTACHED_RE.match(row["column"])
        if named is None:
            raise ValueError(f"{namespace}: the vendored table of operations compatible with access points has the "
                             f"column {row['column']!r}, not one of an access point attached to a thing")
        held = found.setdefault(named.group("attached"), [])
        operation = f"{namespace}:{row['operation']}"
        if SUPPORTED_RE.match(row["said"]) and operation in operations:
            held.append(operation)
    return {attached: sorted(held) for attached, held in sorted(found.items())}


def access_point_operations(models: dict[str, dict], vendored: dict, operations: dict[str, dict], namespace: str,
                            kinds: dict[str, str]) -> set[str]:
    """The operations of the namespace a request may make through an access point attached to the type its pages say
    may underlie one (`access_point_underlying`): those botocore documents a member of as taking the access point in
    the bucket's place (`ACCESS_POINT_MEMBER_RE`), and those the vendored table of operations compatible with access
    points gives supported in its one column of an access point attached to that type (`access_point_attached`). Each
    read where the request resource table reads it."""
    _, typed = access_point_underlying(vendored, kinds, namespace)
    attached = access_point_attached(vendored, operations, namespace, kinds)
    columns = [name for name in attached if name == typed or name.endswith(" " + typed)]
    if len(columns) != 1:
        raise ValueError(f"{namespace}: the vendored table of operations compatible with access points gives "
                         f"{columns}, not one column of an access point attached to a {typed}")
    found = set(attached[columns[0]])
    for model in models.values():
        shapes = model["shapes"]
        for name, operation in model.get("operations", {}).items():
            request = shapes.get(operation.get("input", {}).get("shape"), {})
            if any(ACCESS_POINT_MEMBER_RE.search(re.sub(r"<[^>]+>", " ", member.get("documentation", "")))
                   for member in request.get("members", {}).values()):
                found.add(f"{namespace}:{name}")
    return {operation for operation in found if operation in operations}


def access_point_keys(vendored: dict, typed: dict[str, str], own: str, variables: dict[str, str],
                      models: dict[str, dict], namespace: str) -> dict[str, dict]:
    """What each condition key the vendored policies page defines holds for a request made through an access point,
    by what the page says it matches on: an ARN of the type whose format the pages introduce as such ("an access point
    ARN" of "Access point ARNs", "the Amazon resource name (ARN) of an access point" of "an example of an access point
    ARN", `format_thing`) is `{"arn": <type>}`; a placeholder of the access point's own format, its words in what the
    key matches on and in what the page says the format encodes ("the account ID of the owner of an access point", "the
    AWS account ID of the access point's owner" of `{account-id}`), or a part of an ARN the IAM user guide's page on
    ARNs defines (`defined`, "account-id: The ID of the AWS account that owns the resource"), is
    `{"variable": <variable>}`;
    values it names as "either <one> or <other>", every value of an enum a member of a record botocore answers holds,
    that member, `{"member": <member>}`. A key read as none of them, or as several, is refused."""
    encoded = [part.lower() for row in vendored.get("encodes", []) for part in row["encoded"]]
    defined = {row["placeholder"] for row in vendored.get("defined", [])}
    keys = {}
    for row in vendored["keys"]:
        matches = row["matches"]
        specs = []
        for thing, kind in typed.items():
            said = re.escape(thing)
            if re.fullmatch(rf"(?:an? |the )?{said} ARN|(?:the )?Amazon resource name \(ARN\) of (?:an? |the )?{said}",
                            matches, re.IGNORECASE):
                specs.append({"arn": kind})
        for placeholder, variable in variables.items():
            words = placeholder.replace("-", " ")
            if words in matches.lower() and (any(words in part for part in encoded) or placeholder in defined):
                specs.append({"variable": variable})
        either = re.search(r"\beither (?P<values>.+)$", matches)
        if either is not None:
            values = set(re.split(r",\s*|\s+or\s+", either.group("values").strip()))
            members = set()
            for model in models.values():
                shapes = model["shapes"]
                for name in output_structures(model):
                    for member, spec in shapes.get(name, {}).get("members", {}).items():
                        if set(shapes.get(spec["shape"], {}).get("enum", [])) == values:
                            members.add(member)
            specs += [{"member": member} for member in sorted(members)]
        if len(specs) != 1:
            raise ValueError(f"{namespace}: the vendored policies page says {row['key']} matches on {matches!r}, read "
                             f"as {specs}, not one thing an access point holds")
        keys[row["key"]] = specs[0]
    return dict(sorted(keys.items()))


def access_point_made(keys: dict[str, dict], models: dict[str, dict], operations: dict[str, dict], own: str,
                      namespace: str) -> dict[str, dict]:
    """What a key `access_point_keys` reads from a member of the access point's record holds for an operation making
    the access point, where botocore documents that member as holding one value if another member "is specified for
    this access point" and another otherwise (`SPECIFIED_RE`): by key, `{"specified": <member>, "then": <value>,
    "otherwise": <value>}`, for each operation the request resource table gives the access point's own type whose
    request has the member specified. A member documented two ways is refused."""
    made: dict[str, dict] = {}
    for key, spec in keys.items():
        if "member" not in spec:
            continue
        said = set()
        for model in models.values():
            shapes = model["shapes"]
            for name in output_structures(model):
                held = shapes.get(name, {}).get("members", {}).get(spec["member"])
                found = held and SPECIFIED_RE.search(re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ",
                                                                                 held.get("documentation", ""))))
                if found and found.group("member") == spec["member"]:
                    said.add((found.group("specified"), found.group("then"), found.group("otherwise")))
        if len(said) > 1:
            raise ValueError(f"{namespace}: botocore documents {spec['member']} as holding {sorted(said)}")
        if not said:
            continue
        specified, then, otherwise = next(iter(said))
        for model in models.values():
            shapes = model["shapes"]
            for name, operation in model.get("operations", {}).items():
                request = shapes.get(operation.get("input", {}).get("shape"), {})
                qualified = f"{namespace}:{name}"
                if specified in request.get("members", {}) and own in operations.get(qualified, {}).get("types", []):
                    made.setdefault(qualified, {})[key] = {"specified": specified, "then": then,
                                                           "otherwise": otherwise}
    return dict(sorted(made.items()))


def access_point_confined(models: dict[str, dict], namespace: str) -> list[str]:
    """The members of a record botocore answers for an access point, each by its path of member names from an
    operation's output, that botocore
    documents as confining the connections the access point allows to those from what the member specifies
    (`CONFINED_RE`): `VpcConfiguration.VpcId`, "this access point will only allow connections from the specified VPC
    ID". A member reached by two paths is refused."""
    found = set()

    def walk(shapes: dict, shape: str, path: list[str], seen: set[str]) -> None:
        for member, spec in shapes.get(shape, {}).get("members", {}).items():
            documentation = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", spec.get("documentation", "")))
            if CONFINED_RE.search(documentation):
                found.add(".".join(path + [member]))
            if spec["shape"] not in seen and shapes.get(spec["shape"], {}).get("type") == "structure":
                walk(shapes, spec["shape"], path + [member], seen | {spec["shape"]})

    for model in models.values():
        for operation in model.get("operations", {}).values():
            if "output" in operation:
                walk(model["shapes"], operation["output"]["shape"], [], {operation["output"]["shape"]})
    if len({path.rsplit(".", 1)[-1] for path in found}) != len(found):
        raise ValueError(f"{namespace}: botocore documents {sorted(found)} as confining an access point's connections")
    return sorted(found)


def access_points(formats: dict[str, dict[str, str]], operations: dict[str, dict], data: Path,
                  namespaces: dict[str, list[str]]) -> dict[str, dict]:
    """What a request made through an access point is checked on, by namespace, from its user guide's vendored pages
    on access points (`ACCESS_POINT_SOURCES`) and botocore. The pages say "both the access point and the underlying
    bucket [...] must permit the request", give the format of "Access point ARNs" and of "ARNs for objects accessed
    through an access point", each the format of one of the namespace's types (`vendored_format_type`), the one the
    other's extends the access point's own (`type`), and say what each condition key matches on
    (`access_point_keys`, `access_point_made`), and botocore which member of its record confines the connections
    it allows (`confined`, `access_point_confined`). The request of each operation one may be made through
    (`access_point_operations`) is checked on the resources it names and, for each named one of a type the
    operation's action also acts on an access point type in place of, on that type's resource through the access
    point (`operations`: by operation, the access point type of each such type the request names, which is none for
    an operation whose action acts on no access point type). Each thing the pages say may underlie one is kept
    (`underlying`), and by each thing their table of compatible operations gives one attached to, the operations it
    gives supported (`attached`), whether Floci serves it or not."""
    found = {}
    for namespace, source in sorted(ACCESS_POINT_SOURCES.items()):
        if namespace not in namespaces or namespace not in formats:
            continue
        vendored = json.loads(source.read_text(encoding="utf-8"))
        kinds = formats[namespace]
        typed, called, variables_of = {}, {}, {}
        for row in vendored["formats"]:
            kind, variables = vendored_format_type(row["format"], kinds)
            typed[row.get("things", row.get("thing"))] = kind
            if format_thing(row) is not None:
                called[format_thing(row)] = kind
            variables_of[kind] = variables
        owns = [kind for kind in variables_of
                if all(kinds[other].startswith(kinds[kind] + "/") for other in variables_of if other != kind)]
        if len(owns) != 1 or len(set(typed.values())) != len(typed):
            raise ValueError(f"{namespace}: the vendored access point formats give {sorted(typed.values())}, of which "
                             f"{owns} every other extends, not one")
        own = owns[0]
        models = load_models(data, set(namespaces[namespace]))
        through = {}
        for operation in sorted(access_point_operations(models, vendored, operations, namespace, kinds)):
            types = operations[operation].get("types", [])
            points = [kind for kind in types if kind in variables_of]
            named = [kind for kind in types if kind not in variables_of]
            if len(points) > 1 or points and len(named) != 1:
                raise ValueError(f"{namespace}: {operation} acts on {types}, which pair no one type it names with one "
                                 f"access point type")
            through[operation] = {named[0]: points[0]} if points else {}
        keys = access_point_keys(vendored, called, own, variables_of[own], models, namespace)
        found[namespace] = {"type": own, "operations": through,
                            "underlying": access_point_underlying(vendored, kinds, namespace)[0],
                            "attached": access_point_attached(vendored, operations, namespace, kinds), "keys": keys,
                            "made": access_point_made(keys, models, operations, own, namespace),
                            "confined": access_point_confined(models, namespace)}
    return found



# ---------------------------------------------------------------------------------------------------------------------
# MULTI_REGION_ACCESS_POINT_SOURCES: namespaces whose requests may be made through a Multi-Region Access Point, each
# with the vendored pages of its user guide on them, read by `multi_region_access_points`: S3's
# (tools/aws/fetch_s3_multi_region_access_points.py).
# ---------------------------------------------------------------------------------------------------------------------
MULTI_REGION_ACCESS_POINT_SOURCES = {"s3": fetch_s3_multi_region_access_points.OUTPUT}
# The script that writes each namespace's source, whose pages `verify_sources` reads it against.
MULTI_REGION_ACCESS_POINT_FETCHERS = {"s3": fetch_s3_multi_region_access_points}
# A policy the vendored permissions page says must permit a request made through one, of a thing it underlies: "The
# underlying bucket policy (where the request is routed to)".
UNDERLYING_POLICY_RE = re.compile(r"^The underlying (?P<thing>.+?) policy\b")


def placeholders_blank(format_: str) -> str:
    """A vendored format, or an example of one, with each `{placeholder}` the user guide puts in it left blank."""
    return re.sub(r"\{[^}]*\}", "{}", format_)


def multi_region_access_points(formats: dict[str, dict[str, str]], operations: dict[str, dict], data: Path,
                               namespaces: dict[str, list[str]], points: dict[str, dict]) -> dict[str, dict]:
    """What a request made through a Multi-Region Access Point is checked on, by namespace, from its user guide's
    vendored pages on them (`MULTI_REGION_ACCESS_POINT_SOURCES`) and botocore. The pages give the operations that
    "can accept Multi-Region Access Point ARNs", and botocore an operation documented, as the copy page is, to take one
    "only as a destination" (`copies`: S3's CopyObject, whose request names the destination where the others name
    their resource). They give the format of "Multi-Region Access Point ARNs" and of "ARNs for objects that are
    accessed through a Multi-Region Access Point", each the format of the one type of the namespace those operations'
    actions act on that it fills (`vendored_format_types`: an empty Region standing for the reference's `${Region}`),
    the one every other extends the Multi-Region Access Point's own (`type`). The request of each such operation is
    checked, as one through an access point is, on the resources it names and, for each named one of a type its
    action also acts on an access point type in place of, on that type's resource through the Multi-Region Access
    Point (`operations`). The pages say "the underlying bucket policy (where the request is routed to)" must permit
    the request, of the one type of the namespace a policy is the underlying policy of, which they say "evaluates
    only the bucket policy of the bucket that the Multi-Region Access Point routes the request to" (`underlying`).
    Each condition key their example policies compare holds what it does for a request through an access point of the
    namespace (`points`), an ARN of the own type, the one their example fits, or a variable its format has (`keys`).
    An operation the request resources table does not read, a format of no such type or of several, and a key held
    otherwise are refused, as are control plane operations the table does not read."""
    found = {}
    for namespace, source in sorted(MULTI_REGION_ACCESS_POINT_SOURCES.items()):
        if namespace not in namespaces or namespace not in formats:
            continue
        vendored = json.loads(source.read_text(encoding="utf-8"))
        kinds = formats[namespace]
        claims = {fetch_s3_multi_region_access_points.COPY_RE.fullmatch(row["sentence"]).group("claim")
                  for row in vendored["copy"]}
        copies = set()
        for model in load_models(data, set(namespaces[namespace])).values():
            for name, operation in model.get("operations", {}).items():
                said = [fetch_s3_multi_region_access_points.COPY_RE.fullmatch(sentence)
                        for sentence in fetch_s3_access_points.sentences(operation.get("documentation", ""))]
                if any(match and match.group("claim") in claims for match in said):
                    copies.add(f"{namespace}:{name}")
        listed = {f"{namespace}:{row['operation']}" for row in vendored["operations"]} | copies
        control = {f"{namespace}:{row['operation']}" for row in vendored["control"]}
        unread = sorted(operation for operation in listed | control if operation not in operations)
        if unread:
            raise ValueError(f"{namespace}: the vendored pages on Multi-Region Access Points give {unread}, which the "
                             f"request resources table does not read")
        acted = {kind for operation in listed for kind in operations[operation].get("types", [])}
        typed, variables_of = {}, {}
        for row in vendored["formats"]:
            fills = [(kind, variables) for kind, variables in vendored_format_types(row["format"], kinds)
                     if kind in acted]
            if len(fills) != 1:
                raise ValueError(f"{namespace}: the vendored Multi-Region Access Point format {row['format']} is the "
                                 f"format of {[kind for kind, _ in fills]} of the types its operations act on, not one")
            typed[placeholders_blank(row["format"])], variables_of[fills[0][0]] = fills[0]
        owns = [format_ for format_ in typed
                if all(other.startswith(format_ + "/") for other in typed if other != format_)]
        if len(owns) != 1 or len(set(typed.values())) != len(typed):
            raise ValueError(f"{namespace}: the vendored Multi-Region Access Point formats give "
                             f"{sorted(typed.values())}, of which {owns} every other extends, not one")
        own = typed[owns[0]]
        through = {}
        for operation in sorted(listed):
            types = operations[operation].get("types", [])
            pointed = [kind for kind in types if kind in variables_of]
            named = [kind for kind in types if kind not in variables_of]
            if len(pointed) > 1 or pointed and len(named) != 1:
                raise ValueError(f"{namespace}: {operation} acts on {types}, which pair no one type it names with one "
                                 f"Multi-Region Access Point type")
            through[operation] = {named[0]: pointed[0]} if pointed else {}
        underlying = sorted({match.group("thing") for row in vendored["permit"] for policy in row["policies"]
                             if (match := UNDERLYING_POLICY_RE.match(policy)) and match.group("thing") in kinds})
        routed = {fetch_s3_multi_region_access_points.ROUTED_RE.fullmatch(row["sentence"]).group("thing")
                  for row in vendored["routed"]}
        if len(underlying) != 1 or routed != set(underlying):
            raise ValueError(f"{namespace}: the vendored permissions page gives {underlying} as the types whose "
                             f"underlying policy must permit a request, and {sorted(routed)} as those whose policy "
                             f"it is evaluated on, not one")
        held = points.get(namespace, {}).get("keys", {})
        keys = {}
        for row in vendored["conditions"]:
            spec = held.get(row["key"], {})
            if not (spec.get("arn") == own and placeholders_blank(row["value"]) == owns[0]
                    or spec.get("variable") in variables_of[own].values()):
                raise ValueError(f"{namespace}: the vendored pages compare {row['key']} with {row['value']}, which a "
                                 f"request through an access point holds as {spec}, no ARN of {own} the example fits "
                                 f"or variable of its format")
            keys[row["key"]] = spec
        found[namespace] = {"type": own, "operations": through, "copies": sorted(copies), "underlying": underlying[0],
                            "keys": dict(sorted(keys.items()))}
    return found

def needed_routes(namespace: str, cross: str, kinds: dict[str, str], namespaces: dict[str, list[str]],
                  data: Path) -> list[tuple[set[str], dict]]:
    """What a request naming a model's cross-Region inference profile also needs, from each model page's note the
    vendored user guide gives (`needed`): GPT-5.5's names us.openai.gpt-5.5 and global.openai.gpt-5.5 on
    bedrock-runtime, then "Your IAM identity also needs bedrock:InvokeModel on your account's default project
    (arn:aws:bedrock:{region}:{account-id}:project/default) in addition to the inference profile.".
    Each profile routes to the project, checked as the action the note names (`action`) whatever action the
    operation is checked as, by each operation of the botocore client the note's endpoint is: the note names an
    endpoint, not an API, so a ConverseStream, checked as bedrock:InvokeModelWithResponseStream, needs it too. The
    profile's ARN is its type's format in the project's partition, a GovCloud profile with the GovCloud project the
    note gives beside it. A route gives no keys. An endpoint that is no client of the namespace, a project ARN of no
    one type, or a GovCloud profile without its project, is refused."""
    found = []
    for row in vendored_sentences(namespace, "needed"):
        def refuse(said: str) -> ValueError:
            return ValueError(f"{namespace}: the vendored user guide's {row['page']} {said}")

        if row["endpoint"] not in namespaces.get(namespace, []):
            raise refuse(f"names {row['endpoint']}, no botocore client of the namespace")
        clients = set(load_models(data, {row["endpoint"]}).get(row["endpoint"], {}).get("operations", {}))
        pairs = [(row["profile"], row["project"]), (row["other"], row["project"])]
        if ("govProfile" in row) != ("govProject" in row):
            raise refuse("gives a GovCloud profile or project without the other")
        if "govProfile" in row:
            pairs.append((row["govProfile"], row["govProject"]))
        for profile, project in pairs:
            to = braced_format(project)
            from_ = named_format(kinds[cross], project.split(":", 2)[1], profile)
            reached = format_type(to, kinds) if to else None
            if reached is None or from_ is None or format_type(from_, kinds) != cross:
                raise refuse(f"routes {profile} to {project}, not a profile of type {cross} to a resource of one "
                             f"type of the namespace")
            found.append((clients, {"from": from_, "to": [to], "type": reached, "action": row["action"]}))
    return found


def with_omitted_values(operation: str, resources: list[dict], omitted: list[dict], unrequired: list[dict],
                        types: list[str]) -> list[dict]:
    """The resources, each of a type the vendored API reference says a request leaving out the member filling its
    variable acts on the default of, followed by the same resource with the variable the value the page says leaving
    it out stands for, for a request leaving it out (`fixed`, `when`): "If you omit projectIdentifier or specify
    default, this includes permission on the default project for your account". Only a resource the member alone
    fills, or named only when the request gives it (`unless`), is read so; a sentence naming a member no such resource
    of its type is filled from is refused.
    The user guide says which APIs need no resource of a type at all (`unrequired`): "The Converse, Invoke, and Chat
    Completions APIs don't require a project resource", so a Converse naming no project acts on none, and one naming
    a project is still checked on it, as its member fills it. A type the operation's action does not act on is
    refused there."""
    unneeded = {row["type"] for row in unrequired}
    if unneeded - set(types):
        raise ValueError(f"{operation}: the vendored user guide says it needs no {sorted(unneeded - set(types))} "
                         f"resource, a type its action does not act on")
    omitted = [row for row in omitted if row["type"] not in unneeded]
    found = []
    read = set()
    for resource in resources:
        found.append(resource)
        fill = resource.get("fill") or {}
        for at, row in enumerate(omitted):
            variables = [variable for variable, member in fill.items() if member == row["member"]]
            if (resource.get("type") == row["type"] and len(variables) == 1
                    and (len(fill) == 1 or resource.get("unless") == {row["member"]: [None]})
                    and not {"when", "find", "default", "defaults"} & set(resource)):
                found.append(_left_out(resource, variables[0], row["value"]))
                read.add(at)
    for at, row in enumerate(omitted):
        if at not in read:
            raise ValueError(f"{operation}: the vendored API reference says a request leaving out {row['member']} "
                             f"acts on the default {row['type']}, but the rules read no {row['type']} the member "
                             f"alone names")
    return found


def _format_pattern(arn_format: str) -> re.Pattern:
    """A pattern an ARN of the format matches, each variable of its own a named group of anything but `/`, empty
    included, and the partition, Region and account any value of theirs."""
    pattern = ""
    for part in re.split(r"(\$\{[A-Za-z0-9]+\})", arn_format):
        variable = re.fullmatch(r"\$\{([A-Za-z0-9]+)\}", part)
        if variable is None:
            pattern += re.escape(part)
        elif variable.group(1) in KNOWN_VARIABLES:
            pattern += "[^:]*"
        else:
            pattern += f"(?P<{variable.group(1)}>[^/]*)"
    return re.compile(pattern)


def permission_resources(operation: str, checked_as: str, resources: list[dict], row: dict | None,
                         known: dict[str, list[str]], formats: dict[str, str],
                         models: dict[str, dict]) -> tuple[list[dict], dict | None]:
    """The resources of an operation whose namespace's vendored permissions (`PERMISSION_SOURCES`) list those its
    actions are each checked on, and those actions when the list names others than `checked_as`, the one the operation
    is checked as otherwise, each with the
    resource types the Service Reference gives it (`known`); the resources as they are and none when its row lists
    none. Each item of the row's list is a resource of the type it names by its name, checked as the action it names
    or else the row's one action, or no resource when it names none ("kms:CreateKey in an IAM policy in the replica
    Region": that action on `*`). The members that may name a type are those the rules read it from and those holding
    the botocore shape the service's records hold the type's variable in (`TargetKeyId`, `SourceKeyId` and
    `DestinationKeyId` hold the `KeyIdType` of a key's `KeyId`): an item saying what its resource is used for takes the
    member botocore documents as used for that, or for its re- form ("the KMS key used to decrypt", ReEncrypt's
    `SourceKeyId`, "the KMS key that KMS will use to decrypt the ciphertext"; "used to encrypt", its
    `DestinationKeyId`, "the KMS key that is used to reencrypt the data"), any other the next of them in the request's
    order, and one no member is left for is reached through the member of another of the row's resources whose botocore
    record holds a member of such a shape (UpdateAlias's currently associated key, through its `AliasName`:
    `AliasListEntry` holds `AliasName` and `TargetKeyId`), which the reader asks the service for. They replace what the
    rules read of the types the list names; an operation checked as several actions is checked on its list's resources
    alone, each as its action (`action`)."""
    if row is None or not row["items"]:
        return resources, None
    name = operation.split(":", 1)[1]
    items = []
    for item in row["items"]:
        match = PERMISSION_ITEM_RE.match(item)
        action = match.group("action") or (row["actions"][0] if len(row["actions"]) == 1 else None)
        if action not in known:
            raise ValueError(f"{operation}: the vendored permissions check '{item}' as {action}, which the Service "
                             f"Reference does not have")
        named = NAMED_RESOURCE_RE.match(match.group("rest"))
        phrase = named.group("phrase") if named else None
        items.append((action, None if phrase is None else _named_kind(operation, phrase, known[action]), phrase))
    actions = list(dict.fromkeys([*row["actions"], *(action for action, _, _ in items)]))
    several = set(actions) != {checked_as}
    shapes = _request_shapes(models, name)
    docs = {member: _lead(_member_documentation(models, name, member)) for member in shapes}
    named_kinds = {kind for _, kind, _ in items if kind}
    taken: list[str] = []
    rows: list[dict] = []
    for action, kind, phrase in items:
        if kind is None:
            continue
        variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
        held = _held_shapes(models, variables[0]) if len(variables) == 1 else set()
        candidates = list(dict.fromkeys(
            [path for resource in resources if resource.get("type") == kind and len(resource.get("fill") or {}) == 1
             for path in resource["fill"].values()]
            + [member for member, shape in shapes.items() if shape in held]))
        free = [member for member in candidates if member not in taken]
        used = USED_TO_RE.search(phrase.lower())
        if used:
            verb = used.group("verb")
            free = [member for member in free if (found := USED_TO_RE.search(docs[member]))
                    and found.group("verb") in (verb, "re" + verb)]
            if len(free) != 1:
                raise ValueError(f"{operation}: the vendored permissions name '{phrase}', which {len(free)} members "
                                 f"of the request are documented as used for")
        resource: dict | None = None
        if free:
            taken.append(free[0])
            resource = {"type": kind, "fill": {variables[0]: free[0]}}
        else:
            # Reached through another resource of the row whose record holds the type: an alias's key.
            inputs = {spec["input"]["shape"] for model in models.values() for spec in model["operations"].values()
                      if "input" in spec}
            for other in rows:
                member = next(iter(other.get("fill", {}).values()), None)
                if other.get("type") != kind and member and any(
                        record_name not in inputs and record.get("type") == "structure"
                        and member in record.get("members", {})
                        and any(held_member["shape"] in held for held_member in record["members"].values())
                        for model in models.values() for record_name, record in model["shapes"].items()):
                    resource = {"types": [kind], "through": member}
                    break
        if resource is None:
            raise ValueError(f"{operation}: the vendored permissions name '{phrase}', which no member of the request "
                             f"names or reaches")
        rows.append(dict(resource, action=action) if several else resource)
    if not several:
        return [resource for resource in resources if not set(_kinds(resource)) & named_kinds] + rows, None
    return rows, {action: known[action] for action in actions}


def with_from_metadata(resources: list[dict], operation: str, sentences: list[dict],
                       models: dict[str, dict]) -> list[dict]:
    """The resources, and the type a member names that the vendored permissions (`PERMISSION_SOURCES`) say its service
    gets from metadata another member holds when the request leaves it out ("If you used a symmetric encryption KMS
    key, AWS KMS can get the KMS key from metadata that it adds to the symmetric ciphertext blob", of Decrypt's
    `KeyId` and ReEncrypt's `SourceKeyId`), named then through that other member, the member the sentence's last words
    name (`CiphertextBlob`), which the reader asks the service for. A resource checked as an action of its own keeps
    it."""
    name = operation.split(":", 1)[1]
    given = list(_request_shapes(models, name))
    found = list(resources)
    for sentence in sentences:
        match = FROM_METADATA_RE.search(sentence["sentence"])
        words = match.group("phrase").split() if match else []
        holder = next((joined for start in range(len(words))
                       if (joined := "".join(word[:1].upper() + word[1:] for word in words[start:])) in given), None)
        if holder is None or sentence["parameter"] not in given:
            raise ValueError(f"{operation}: the vendored sentence of its {sentence['parameter']} names no member of "
                             f"the request a resource is read from: '{sentence['sentence']}'")
        for resource in resources:
            fill = resource.get("fill") or {}
            if list(fill.values()) != [sentence["parameter"]] or "type" not in resource:
                continue
            _named_kind(operation, match.group("thing"), [resource["type"]])
            through = {"types": [resource["type"]], "through": holder, "when": {sentence["parameter"]: [None]}}
            found.append(dict(through, action=resource["action"]) if "action" in resource else through)
    return found


def with_both_regions(resources: list[dict], operation: str, checked_as: str, row: dict | None, types: list[str],
                      models: dict[str, dict]) -> list[dict]:
    """The resources, and the second of two of one type the vendored permissions (`PERMISSION_SOURCES`) say, in their
    row's description, the caller needs the operation's action on ("the caller needs kms:UpdatePrimaryRegion permission
    on both the multi-Region primary key that will become a replica key and the multi-Region replica key that will
    become the primary key"), of a request naming one of them and a Region: the resource that one names in the Region
    its one Region member gives (`region`, UpdatePrimaryRegion's `PrimaryRegion`), as the two are one key in two
    Regions. A sentence whose request does not name them so is refused."""
    for sentence in row["description"] if row else []:
        match = BOTH_RESOURCES_RE.search(sentence)
        if match is None:
            continue
        kinds = {_named_kind(operation, match.group(phrase), types) for phrase in ("first", "second")}
        named = [resource for resource in resources if resource.get("type") in kinds and resource.get("fill")]
        regions = region_members(models, operation.split(":", 1)[1])
        if match.group("action") != checked_as or len(kinds) != 1 or len(named) != 1 or len(regions) != 1:
            raise ValueError(f"{operation}: the vendored permissions say '{sentence}', but the request names "
                             f"{len(named)} of them and {len(regions)} Regions")
        resources = resources + [dict(named[0], region=regions[0])]
    return resources


def named_resources(identifiers: list[dict], formats: dict[str, str]) -> set[str]:
    """The types the vendored permissions (`PERMISSION_SOURCES`) give an identifier of that is another's ARN's resource
    ("alias/{alias-name}", the resource of "arn:{partition}:kms:{region}:{account-id}:alias/{alias-name}"): a type
    whose format's resource is that identifier's literal and one variable (`alias/${Alias}`). A member naming one gives
    that resource whole, `alias/ExampleAlias`, which the reader completes as the ARN (`partialArn`), not the
    variable's value alone."""
    arns = [identifier["format"] for identifier in identifiers if identifier["format"].startswith("arn:")]
    found: set[str] = set()
    for identifier in identifiers:
        name = identifier["format"]
        literal = name.split("{", 1)[0]
        if not literal or name.startswith("arn:") or not any(arn.split(":", 5)[5:] == [name] for arn in arns):
            continue
        found |= {kind for kind, arn in formats.items() if ONE_VARIABLE_RE.match(_resource(arn))
                  and _resource(arn).split("${", 1)[0] == literal}
    return found


def with_map_keys(resources: list[dict], types: list[str], formats: dict[str, str], models: dict[str, dict],
                  operation: str) -> list[dict]:
    """The resources, and a type no rule names that a top-level map of the request names by its keys: one whose botocore
    key shape is named after the type and is a shape the service's structures hold a member named as the type's one
    variable in (DynamoDB's BatchGetItem `RequestItems`, a `BatchGetRequestMap` keyed by `TableArn`, the shape
    `Put.TableName` holds), each key filling that variable (`RequestItems{}`). A key of a shape any string takes
    (EMR's `EnvironmentVariables`, keyed by `XmlStringMaxLen256`) names nothing."""
    named = {kind for resource in resources for kind in _kinds(resource)}
    found = list(resources)
    for kind in types:
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        if kind in named or len(variables) != 1:
            continue
        held = _held_shapes(models, variables[0])
        for model in models.values():
            spec = model["operations"].get(operation)
            if spec is None or "input" not in spec:
                continue
            for member, value in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
                shape = model["shapes"][value["shape"]]
                row = {"type": kind, "fill": {variables[0]: f"{member}{{}}"}}
                key = shape.get("key", {}).get("shape", "")
                if shape.get("type") == "map" and key in held and related(stem(key), stem(kind)) and row not in found:
                    found.append(row)
            break
    return found


def item_actions(source: dict, namespace: str) -> dict[str, str]:
    """The action each kind of a transaction's item is checked as, as the vendored transactions page pairs them, each
    sentence naming the kinds and then, in the same order, their operations or actions ("Permissions for Put, Update,
    Delete, and Get actions are governed by the permissions used for the underlying PutItem, UpdateItem, DeleteItem, and
    GetItem operations"; "For the ConditionCheck action, you can use the dynamodb:ConditionCheckItem permission")."""
    found: dict[str, str] = {}
    for sentence in source.get("transactions", {}).get("sentences", []):
        codes = sentence["code"]
        if not codes or len(codes) % 2:
            raise ValueError(f"the vendored transactions sentence '{sentence['text']}' pairs no kinds with actions")
        half = len(codes) // 2
        for kind, action in zip(codes[:half], codes[half:]):
            found[kind] = action if ":" in action else f"{namespace}:{action}"
    return found


def item_resources(operation: str, kinds: dict[str, str], known: dict[str, list[str]], formats: dict[str, str],
                   models: dict[str, dict]) -> list[dict]:
    """The resources of a transaction, each item checked as the action the vendored page gives its kind (`kinds`), on
    the resource of each type that action acts on whose one variable a member of that name in the item fills: a
    TransactWriteItems' `TransactItems[].Put.TableName` as `dynamodb:PutItem`, its `TransactItems[].ConditionCheck.
    TableName` as `dynamodb:ConditionCheckItem`. The request's items are the elements of a top-level list whose botocore
    structure holds members named as those kinds. None for a request of no such list."""
    name = operation.split(":", 1)[1]
    rows: list[dict] = []
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec:
            continue
        for member, held in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            listed = model["shapes"][held["shape"]]
            element = model["shapes"].get(listed.get("member", {}).get("shape", ""), {})
            if listed.get("type") != "list" or element.get("type") != "structure":
                continue
            for kind, item in element.get("members", {}).items():
                action = kinds.get(kind)
                fields = model["shapes"][item["shape"]].get("members", {})
                for type_ in (known.get(action) or []) if action else []:
                    variables = [v for v in VARIABLE_RE.findall(formats.get(type_, "")) if v not in KNOWN_VARIABLES]
                    if len(variables) == 1 and variables[0] in fields:
                        row = {"type": type_, "fill": {variables[0]: f"{member}[].{kind}.{variables[0]}"},
                               "action": action}
                        if row not in rows:
                            rows.append(row)
        break
    return rows


def statement_resources(operation: str, source: dict, known: dict[str, list[str]], formats: dict[str, str],
                        models: dict[str, dict]) -> list[dict]:
    """The resources of a request carrying statements in the language the vendored PartiQL page names, each checked as
    the action the page gives its verb, on the types of its "table or index" the action acts on (`statement`, `verb`):
    the reader asks the service for each statement's verb and the names of what it acts on, as its parser reads them,
    and checks it as the action named after that verb (`dynamodb:PartiQLSelect` for a SELECT). The statements are the
    request's members, top-level or a field of each element of a top-level list, holding the botocore shape named as
    that language and `Statement` (`PartiQLStatement`: ExecuteStatement's `Statement`, BatchExecuteStatement's
    `Statements[].Statement`). Each variable of those types takes the name the service gives what the statement acts on
    by the variable's stem (`names`: a table's `TableName` its `table`, an index's `IndexName` its `index`). None for a
    request carrying none."""
    name = operation.split(":", 1)[1]
    items = source.get("partiql", {}).get("items", [])
    languages = {match.group(1) for item in items if (match := re.search(r"\busing (\w+) for\b", item["text"]))}
    if len(languages) != 1:
        raise ValueError(f"the vendored PartiQL page names {sorted(languages)} as its language, not one")
    shape_name = languages.pop() + "Statement"
    paths: list[str] = []
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec:
            continue
        for member, held in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if held["shape"] == shape_name:
                paths.append(member)
            listed = model["shapes"][held["shape"]]
            element = model["shapes"].get(listed.get("member", {}).get("shape", ""), {})
            if listed.get("type") == "list":
                paths += [f"{member}[].{field}" for field, value in element.get("members", {}).items()
                          if value["shape"] == shape_name]
        break
    rows: list[dict] = []
    for path in paths:
        for item in items:
            action = next((code for code in item["code"] if ":" in code), None)
            words = re.search(r"\bon the ([a-z ]+?)\.?$", item["text"])
            if action not in known or words is None or not action.split(":", 1)[1].startswith(shape_name[:-9]):
                raise ValueError(f"{operation}: the vendored PartiQL permission '{item['text']}' names no action of "
                                 f"the namespace on its resources")
            named = set(re.findall(r"[a-z]+", words.group(1)))
            kinds = [kind for kind in known[action] if kind in named and kind in formats]
            names = {variable: stem(variable) for kind in kinds for variable in VARIABLE_RE.findall(formats[kind])
                     if variable not in KNOWN_VARIABLES}
            rows.append({"types": kinds, "statement": path,
                         "verb": action.split(":", 1)[1][len(shape_name) - 9:].upper(), "names": names,
                         "action": action})
    return rows


def _name_words(phrase: str) -> list[str]:
    """The words of a phrase or a member's name, lowercased, a name split where its case changes (`UserName`: `user`,
    `name`; `VirtualMFADeviceName`: `virtual`, `mfa`, `device`, `name`)."""
    return [word.lower() for word in re.findall(r"[A-Z]+(?![a-z])|[A-Z]?[a-z0-9]+", phrase)]


def path_types(arns: dict, formats: dict[str, str]) -> dict[str, tuple[list[str], str]]:
    """The types whose ARN the vendored identifiers write with a name and its path, each with the words of that name and
    the word naming the path: a type whose format's resource is a literal and one variable, as a line of the
    identifiers' syntax of its namespace writes it with a variable ending `-with-path` ("arn:aws:iam::{account}:user/
    {user-name-with-path}", the type `user` of `user/${UserNameWithPath}`: `user`, `name` and `path`)."""
    found: dict[str, tuple[list[str], str]] = {}
    for line in arns.get("syntax", []):
        parts = line.split(":", 5)
        match = re.fullmatch(r"(?P<literal>[^{]*)\{(?P<name>[a-z0-9-]+)-with-(?P<path>[a-z]+)}", parts[5]) \
            if len(parts) == 6 else None
        if match is None:
            continue
        for kind, arn in formats.items():
            resource = _resource(arn)
            if arn.split(":")[2] == parts[2] and ONE_VARIABLE_RE.match(resource) \
                    and resource.split("${", 1)[0] == match.group("literal"):
                found[kind] = (match.group("name").split("-"), match.group("path"))
    return found


def _named_member(words: list[str], members: list[str]) -> str | None:
    """The one member whose name holds every word given (`user`, `name`: `UserName`; `virtual`, `device`, `name`:
    `VirtualMFADeviceName`, beside its `mfa`) and is not named after another (`New...`)."""
    named = [member for member in members
             if set(words) <= set(_name_words(member)) and "new" not in _name_words(member)]
    return named[0] if len(named) == 1 else None


def with_paths(resources: list[dict], operation: str, arns: dict, formats: dict[str, str],
               models: dict[str, dict]) -> list[dict]:
    """The resources, a type the vendored identifiers write with a name and its path (`path_types`) taking both from
    a request giving its path, as the identifiers say the API's creates do ("If you use the IAM API or AWS Command Line
    Interface (AWS CLI) to create IAM resources, you can add an optional path"): its variable is the name the member
    holding every word of the name gives (`UserName`), after the path the member named as the path gives (`Path`,
    `path`), and is never looked up, the resource being one the request makes. CreateUser's `UserName` and `Path` name
    `user/<path><name>`."""
    if not any(re.search(r"\bcreate\b.*\bpath\b", sentence) for sentence in arns.get("paths", [])):
        return resources
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    kinds = path_types(arns, formats)
    found = []
    for resource in resources:
        kind = resource.get("type")
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        if kind not in kinds or len(variables) != 1 or "fill" not in resource \
                or {"find", "default", "when", "unless"} & set(resource):
            found.append(resource)
            continue
        words, path = kinds[kind]
        path_member = path[:1].upper() + path[1:]
        name = _named_member(words, members)
        if path_member not in members or name is None:
            found.append(resource)
            continue
        found.append(dict(resource, fill={variables[0]: name}, path=path_member))
    return found


def with_renames(resources: list[dict], operation: str, sentences: list[dict], arns: dict, formats: dict[str, str],
                 models: dict[str, dict]) -> list[dict]:
    """The resources, and the one an operation renames or moves, as its vendored API reference says the caller needs
    permission on both ("must have permission to change the role group with the old name and the new name"; "on both
    the source object and the target object"): of a type the identifiers write with a name and its path, it is the
    resource its request names by the member filling that type's variable (`renames`, UpdateGroup's `GroupName`), with
    the name the member of that name after `New` gives (`NewGroupName`) and the path the one named as the path after
    `New` does (`NewPath`), each where the request gives it, and the resource's own otherwise."""
    if not sentences:
        return resources
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    kinds = path_types(arns, formats)
    found = list(resources)
    for resource in resources:
        kind = resource.get("type")
        fill = resource.get("fill") or {}
        if kind not in kinds or len(fill) != 1 or set(resource) - {"type", "fill"}:
            continue
        (variable, member), = fill.items()
        renamed, moved = "New" + member, "New" + kinds[kind][1][:1].upper() + kinds[kind][1][1:]
        if renamed not in members or moved not in members:
            raise ValueError(f"{operation}: its vendored API reference says it renames its {kind}, which its request "
                             f"gives no {renamed} and {moved} of")
        found.append({"type": kind, "fill": {variable: renamed}, "path": moved, "renames": member})
    if found == resources:
        raise ValueError(f"{operation}: its vendored API reference says it renames a resource its request names no "
                         f"type of the identifiers' with a path of")
    return found


def with_signing_user(resources: list[dict], operation: str, types: list[str], sentences: list[dict],
                      models: dict[str, dict]) -> list[dict]:
    """The resources, and the user who signs the request, which the reader asks the service holding the key it is
    signed with for (`signer`), as the operation's vendored API reference says it acts on ("If you do not specify a user
    name, IAM determines the user name implicitly based on the AWS access key ID used to sign the request to this
    operation"; "If this value is not specified, then the operation assumes the user whose credentials are used to
    call the operation"; "Changes the password of the IAM user who is calling this operation"): `when` the request
    leaves out the member the sentence is of, or that its words name (`UserName`, "user name"), and always where they
    name none. The type is the one of the action's the sentences name by a word of theirs."""
    if not sentences:
        return resources
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    named: set[str | None] = set()
    kinds: set[str] = set()
    for sentence in sentences:
        words = re.findall(r"[A-Za-z]+", sentence["sentence"])
        member = sentence["parameter"] if sentence["parameter"] in members else next(
            (joined for start in range(len(words)) for end in range(start + 1, min(start + 3, len(words)) + 1)
             if (joined := "".join(word[:1].upper() + word[1:] for word in words[start:end])) in members), None)
        named.add(member)
        kinds |= {kind for kind in types if kind in set(_name_words(sentence["sentence"]))}
    if len(named) != 1 or len(kinds) != 1:
        raise ValueError(f"{operation}: its vendored API reference says it acts on the user signing it, when the "
                         f"request leaves out {sorted(named, key=str)}, of the types {sorted(kinds)}, not one of each")
    member = named.pop()
    return resources + [{"types": [kinds.pop()], "signer": True, **({"when": {member: [None]}} if member else {})}]


def with_same_as_arn(resources: list[dict], operation: str, types: list[str], sentences: list[dict],
                     formats: dict[str, str], models: dict[str, dict]) -> list[dict]:
    """The resources, and those a member names whose vendored API reference says its value is the resource's ARN ("For
    virtual MFA devices, the serial number is the same as the ARN", of TagMFADevice's `SerialNumber`), of each type the
    action acts on, each ARN read by its format."""
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    found = list(resources)
    for sentence in sentences:
        if sentence["parameter"] not in members:
            raise ValueError(f"{operation}: its vendored API reference says {sentence['parameter']} holds an ARN, "
                             f"which its request has no member of")
        row = {"types": [kind for kind in types if kind in formats], "arn": sentence["parameter"]}
        if row["types"] and row not in found:
            found.append(row)
    return found


def with_formats(resources: list[dict], operation: str, types: list[str], sentences: list[dict],
                 models: dict[str, dict]) -> list[dict]:
    """The resources, and the type a member's vendored API reference gives the format of its identifier in, whose
    variables are named by words a type the action acts on is named by ("This identifier is returned by the
    DeleteServiceLinkedRole operation in the format task/aws-service-role/<service-principal-name>/<role-name>/
    <task-uuid>", of GetServiceLinkedRoleDeletionStatus's `DeletionTaskId`, naming its `role`), named through that
    member, which the reader asks the service for, where the rules read no resource of that type."""
    members = list(_request_shapes(models, operation.split(":", 1)[1]))
    found = list(resources)
    for sentence in sentences:
        given = re.search(r"\bin the format (?P<format>\S+)", sentence["sentence"])
        placeholders = {word for name in re.findall(r"<([a-z-]+)>", given.group("format") if given else "")
                        for word in name.split("-")}
        kinds = [kind for kind in types if kind in placeholders
                 and not any(kind in _kinds(resource) for resource in resources)]
        if sentence["parameter"] in members and kinds:
            found.append({"types": kinds, "through": sentence["parameter"]})
    return found


def foreign_arn_members(models: dict[str, dict], operation: str, formats: dict[str, str]) -> set[str]:
    """The top-level members of the operation's request whose botocore pattern is the ARN of a service other than the
    namespace's (Route 53 Resolver's CreateOutpostResolver `OutpostArn`, `^arn:aws([a-z-]+)?:outposts:...`): they hold
    no resource of the namespace, whatever their name shares with one of its types, so the rules read the request
    without them."""
    services = {fmt.split(":")[2] for fmt in formats.values()}
    return {member for member, patterns in string_patterns(models, operation).items()
            if any(pattern and (service := PATTERN_SERVICE_RE.match(pattern)) and service.group(1) not in services
                   for pattern in patterns)}


# A step's words for the one resource its operation makes: "create the replica secret".
MADE_BY_STEP_RE = re.compile(r"^create the (?P<made>[a-z]+(?: [a-z]+)*)$")
# botocore's documentation of a member naming one of the resources a step tells apart.
STEP_MEMBER_RE = re.compile(r"^the arn(?: or name)? of (?:the|a) (?:[a-z]+-[a-z]+ )?(?P<named>[a-z]+ [a-z]+)\b")


def other_step_members(models: dict[str, dict], operation: str) -> set[str]:
    """The top-level members of the operation's request botocore documents as the ARN of another resource than the one
    the namespace's vendored guide needs the operation's own action on, or says it makes (`STEP_SOURCES`): the
    `CrossAccountReplicaARN` of a request on the primary secret, the `CrossAccountPrimaryARN` of one creating the
    replica. None for an operation no step of the guide begins with."""
    namespace, name = operation.split(":", 1)
    source = STEP_SOURCES.get(namespace)
    steps = _step_source(source)["steps"] if source is not None else []
    found = set()
    for step in (step for step in steps if step["needs"][0]["action"] == operation):
        made = MADE_BY_STEP_RE.match(step["does"])
        acted_on = step["needs"][0].get("on") or (made.group("made") if made else None)
        for model in models.values():
            request = (model["operations"].get(name) or {}).get("input")
            members = model["shapes"][request["shape"]].get("members", {}) if request and acted_on else {}
            found |= {member for member, spec in members.items()
                      if (named := STEP_MEMBER_RE.match(_lead_text(spec.get("documentation"))))
                      and named.group("named") != acted_on}
    return found


@functools.lru_cache(maxsize=None)
def _step_source(path: Path) -> dict:
    """The vendored guide's steps, read once."""
    return json.loads(path.read_text(encoding="utf-8"))


def without_open_beside_arn(resources: list[dict], formats: dict[str, str], required: set[str],
                            arn_members: set[str]) -> list[dict]:
    """The resources but those a required ARN of the same type already names. A row whose members fill some of a
    format's variables and not the last, the one naming the resource itself, names every resource of the type under
    those: WAF's `Scope` beside a GetSampledRequests' `WebAclArn` would be every web ACL of that scope, and Performance
    Insights' `ServiceType` beside a TagResource's `ResourceARN` every report of that service. The ARN is the
    resource's own when it can be no other type's and its member is named as the type's ARN or the request's resource's,
    or as the type where it takes only an ARN (`arn_members`: Partner Central's `dataSubscriptionIdentifier`); an ARN
    of another thing (Connect's `AssociatedResourceArn`, MSK's `ClusterArn` of a topic), and a member that may hold a
    name instead (AppConfig's `ExtensionIdentifier`), leave the row as it is."""
    def words(name: str) -> str:
        return re.sub(r"[^a-z0-9]", "", name.lower())

    named = {kind for resource in resources if len(resource.get("types", [])) == 1
             for kind in resource["types"] if resource.get("arn") in required
             and (words(resource["arn"]) in (words(kind) + "arn", "resourcearn")
                  or (resource["arn"] in arn_members and stem(resource["arn"]) == stem(kind)))}
    return [resource for resource in resources
            if resource.get("type") not in named or not resource.get("fill")
            or resource.keys() - {"type", "fill", "account"}
            or VARIABLE_RE.findall(formats[resource["type"]])[-1] in resource["fill"]]


def read_resources(operation: str, types: list[str], formats: dict[str, str], models: dict[str, dict]) -> list[dict]:
    """The resources the rules read from the request of the clients given."""
    name = operation.split(":", 1)[1]
    members = request_members(models, name)
    patterns = string_patterns(models, name)
    arn_members = pattern_arn_members(patterns, types) | documented_arn_members(models, name, types, formats)
    labels = path_labels(models, name)
    resources = picked_by_enum(operation, types, formats, members, enum_members(models, name), models, arn_members, labels)
    if resources is None:
        resources = routed_resource(models, name, types, formats)
    if resources is None:
        resources = with_through(with_found(with_parent_ids(resources_for(operation, types, formats, members,
                                                                          arn_members, labels,
                                                                          member_shapes(models, name),
                                                                          alias_members(models, name),
                                                                          foreign_arn_members(models, name, formats)
                                                                          | other_step_members(models, operation),
                                                                          route_segments(models, name),
                                                                          member_shapes(models, name, elements=True),
                                                                          {**spelled_variables(models, name, formats),
                                                                           **example_bindings(namespace_of(operation), formats)[0]},
                                                                          declared_shapes(models)),
                                                            formats, types, members),
                                            types, formats, members, found_keys(models, formats),
                                            requested_members(models)),
                                 types, members, through_members(models, formats))
        resources = with_documented(operation, types, formats, models, resources)
        resources = with_specified(resources, operation, types, formats, models)
    resources = with_nested_record_find(resources, types, formats, members, models)
    resources = with_find_scope(resources, models, name, formats)
    resources = with_typed_targets(resources, formats, typed_target_fields(models, name))
    resources = with_integer_members(resources, formats, models, name)
    resources = with_minted_names(operation, resources, formats, models)
    resources = with_id_beside_name(resources, formats, models, name)
    optional = optional_members(models, name)
    resources = with_absent_arn(resources, formats, optional)
    resources = with_absent_account(resources, formats, account_members(models, name), optional)
    resources = with_map_fields(resources, types, formats, map_fields(models, name))
    resources = with_instead_fields(resources, instead_fields(models, name))
    owner_accounts = owner_account_members(models, operation)
    accounts = sorted(set(account_members(models, name)) | owner_accounts)
    resources = with_account_variables(resources, formats, accounts, region_members(models, name))
    resources = with_account(resources, formats, accounts)
    resources = [dict(resource, accountOnly=True)
                 if resource.get("account") in owner_accounts and resource.get("fill") and not resource.get("find")
                 else resource for resource in resources]
    resources = with_structure_account(resources, formats, structure_account_members(models, name, types))
    resources = with_catalog(resources, catalog_reading(operation.split(":", 1)[0], formats, models),
                             _request_shapes(models, name))
    resources = with_structure_names(resources, formats, structure_name_fields(models, name, types))
    resources = with_nested_type_selectors(resources, types, formats, nested_type_selectors(models, name, types))
    resources = with_change_lists(resources, types, formats, members)
    resources = with_entry_identifiers(resources, formats, entry_identifiers(models, name, types))
    resources = with_type_named_members(resources, types, formats, members, stem(SUBJECT_RE.sub("", name)))
    resources = with_arn_of(resources, formats, name_or_arn_members(models, name),
                            documented_name_or_arn_members(models, name))
    resources = with_default_pairs(resources, formats, optional)
    resources = with_enum_named(operation, resources, formats, models)
    resources = with_subject_through(operation, resources, members, map_fields(models, name), optional, models)
    resources = with_documented_defaults(resources, formats, defaulted_members(models, name))
    resources = with_optional_qualifier(resources, optional, answered_members(models, name))
    resources = with_qualifier(resources, types, formats, members, models, name)
    resources = with_partial_arns(resources, partial_arn_members(models, name, formats))
    resources = with_partial_arns(resources, prefixed_members(models, operation, formats))
    resources = with_map_keys(resources, types, formats, models, name)
    # A nested member (`ConfigurationRecorder.arn`) may be left out where the structure holding it is not.
    given = {member for member in members if "." not in member} - optional
    resources = without_open_beside_arn(resources, formats, given, arn_members)
    # Two rules naming the same resource the same way name it once.
    return [resource for index, resource in enumerate(resources) if resource not in resources[:index]]


# A top-level member's documentation saying a request with a structure of a list gives it there instead: RunInstances'
# `SecurityGroupIds`, "If you specify a network interface, you must specify any security groups as part of the network
# interface instead of using this parameter."
INSTEAD_RE = re.compile(r"if you specify an? (?P<noun>[a-z ]+?), you must specify any [a-z ]+? as part of the "
                        r"(?P=noun) instead of using this parameter")


def instead_fields(models: dict[str, dict], operation: str) -> dict[str, list[str]]:
    """The top-level members of the operation's request holding a string or a list of strings whose documentation
    says a request with an element of a top-level list of structures gives them in it instead (`INSTEAD_RE`), by their
    path, each with the field of those elements that does, by its path: the one of the member's name, or holding the
    shape the member, or each element of its list, holds. RunInstances' `SecurityGroupIds[]` is given as
    `NetworkInterfaces[].Groups[]`, both of `SecurityGroupId`, and its `SubnetId` as `NetworkInterfaces[].SubnetId`."""
    found: dict[str, list[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        members = model["shapes"][spec["input"]["shape"]].get("members", {})
        for name, member in members.items():
            shape = model["shapes"][member["shape"]]
            strings = _strings(model, shape)
            said = INSTEAD_RE.search(_lead_text(member.get("documentation")))
            if strings is None or said is None:
                continue
            held = shape["member"]["shape"] if strings else member["shape"]
            for listed, outer in members.items():
                elements = model["shapes"][outer["shape"]]
                element = model["shapes"][elements["member"]["shape"]] if elements["type"] == "list" else {}
                if element.get("type") != "structure" or stem(listed) != stem(said.group("noun").replace(" ", "")):
                    continue
                for field, inner in element.get("members", {}).items():
                    inner_shape = model["shapes"][inner["shape"]]
                    if _strings(model, inner_shape) == strings and (field == name or held == (
                            inner_shape["member"]["shape"] if strings else inner["shape"])):
                        found.setdefault(name + strings, []).append(f"{listed}[].{field}{strings}")
    return found


def with_instead_fields(resources: list[dict], fields: dict[str, list[str]]) -> list[dict]:
    """The resources, and for one filling its one variable from a top-level member a request with an element of a list
    of structures gives in it instead (`instead_fields`), the same resource filled from that element's field:
    RunInstances' security groups by `NetworkInterfaces[].Groups` and its subnet by `NetworkInterfaces[].SubnetId`."""
    added = []
    for resource in resources:
        fill = resource.get("fill", {})
        if "type" in resource and len(fill) == 1 and not set(resource) - {"type", "fill"}:
            (variable, path), = fill.items()
            added += [{"type": resource["type"], "fill": {variable: field}} for field in fields.get(path, [])]
    return resources + [resource for index, resource in enumerate(added)
                        if resource not in resources and resource not in added[:index]]


def typed_target_fields(models: dict[str, dict], operation: str) -> dict[str, list[str]]:
    """The id fields of each element of a top-level list of structures in the operation's request beside a field of
    the same stem holding the target's type, an enum (`attributes[].targetId` beside `targetType`), by their path, each
    with that enum's values."""
    found: dict[str, list[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            element = model["shapes"][shape["member"]["shape"]] if shape["type"] == "list" else {}
            fields = element.get("members", {}) if element.get("type") == "structure" else {}
            for field, nested in fields.items():
                kind = fields.get(field[:-2] + "Type") if field.endswith("Id") else None
                enum = model["shapes"][kind["shape"]].get("enum") if kind else None
                if enum and model["shapes"][nested["shape"]]["type"] == "string":
                    found.setdefault(f"{name}[].{field}", list(enum))
    return found


def with_typed_targets(resources: list[dict], formats: dict[str, str], typed: dict[str, list[str]]) -> list[dict]:
    """The resources, a type named by its variables taking the last one no member fills from each element's id field
    whose target type enum has that type alone: ECS's `PutAttributes` attaches each attribute to the container
    instance its `targetId` names, its `targetType` being `container-instance`."""
    found = []
    for resource in resources:
        fill = resource.get("fill")
        variables = [v for v in VARIABLE_RE.findall(formats.get(resource.get("type"), "")) if v not in KNOWN_VARIABLES]
        paths = [path for path, kinds in typed.items() if kinds == [resource.get("type")]]
        if fill is None or "find" in resource or not variables or variables[-1] in fill or len(paths) != 1 \
                or any("[]" in path for path in fill.values()):
            found.append(resource)
            continue
        found.append(dict(resource, fill=dict(sorted({**fill, variables[-1]: paths[0]}.items()))))
    return found


def integer_members(models: dict[str, dict], operation: str) -> dict[str, str]:
    """Unambiguous integer request members keyed by their shape name without a trailing Number."""
    candidates: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation, {})
        if "input" not in spec or _reading(model) is None:
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            shape = model["shapes"][member["shape"]]
            if shape["type"] not in ("integer", "long"):
                continue
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            variable = member["shape"].removesuffix("Number")
            candidates.setdefault(variable, set()).add(name)
    return {variable: next(iter(names)) for variable, names in candidates.items() if len(names) == 1}


def _integer_label(model: dict, member: dict) -> bool:
    """Whether a request member is a label of its path holding an integer."""
    return member.get("location") == "uri" and model["shapes"][member["shape"]]["type"] in ("integer", "long")


def integer_labels(models: dict[str, dict], operation: str) -> set[str]:
    """The labels of the operation's request path that hold an integer, which `request_members` gives as members."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(operation, {})
        if "input" not in spec or _reading(model) is None:
            continue
        found |= {name for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items()
                  if _integer_label(model, member)}
    return found


def with_integer_members(resources: list[dict], formats: dict[str, str], models: dict[str, dict],
                         operation: str) -> list[dict]:
    """Fill an otherwise unnamed ARN variable from the integer shape bearing its name."""
    members = integer_members(models, operation)
    result = []
    for resource in resources:
        if "fill" not in resource or resource.get("find"):
            result.append(resource)
            continue
        variables = set(VARIABLE_RE.findall(formats[resource["type"]])) - KNOWN_VARIABLES
        fill = dict(resource["fill"])
        for variable in sorted(variables & members.keys()):
            fill.setdefault(variable, members[variable])
        result.append(dict(resource, fill=dict(sorted(fill.items()))))
    return result


def with_minted_names(operation: str, resources: list[dict], formats: dict[str, str],
                      models: dict[str, dict]) -> list[dict]:
    """The resources, the type a create makes named by the member its documentation gives as the name its service
    follows with characters it mints (`CreateSecret`'s `Name`, of the secret), its one variable filled from it."""
    name = operation.split(":", 1)[1]
    said = [found for model in models.values() for found in documented_minted_suffixes(model, name)]
    found = []
    for resource in resources:
        kind = resource.get("type")
        named = [member for word, _, member in said if kind is not None and named_by_word(word, formats) == kind]
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind or "", "")) if v not in KNOWN_VARIABLES]
        if len(named) == 1 and len(variables) == 1 and resource.get("fill") == {} \
                and not {"find", "when", "unless", "default"} & set(resource):
            resource = dict(resource, fill={variables[0]: named[0]})
        found.append(resource)
    return found



def _optional_strings_beside(models: dict[str, dict], operation: str, member: str):
    """Each optional top-level string member of the operation's request beside `member`, an optional top-level string
    member, with both their documentations: `(other, its documentation, member's documentation)`, from each client
    whose protocol the rules read."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        shapes = model["shapes"]
        root = shapes[spec["input"]["shape"]]
        members = root.get("members", {})
        required = set(root.get("required", []))
        if member not in members or member in required or shapes[members[member]["shape"]].get("type") != "string":
            continue
        for other, ref in members.items():
            if other != member and other not in required and shapes[ref["shape"]].get("type") == "string":
                yield other, ref.get("documentation"), members[member].get("documentation")


def ids_beside(models: dict[str, dict], operation: str, member: str) -> list[str]:
    """The optional top-level string members of the operation's request named as `member`, an optional top-level
    string member holding a name, is but as an id, whose documentation calls them an ID: Elastic Beanstalk's
    `EnvironmentId` beside `EnvironmentName`, "The ID of the environment to terminate"; none documented as anything
    else, Kinesis's `StreamId` beside `StreamName`, "Not Implemented. Reserved for future use"."""
    return sorted({other for other, documentation, _ in _optional_strings_beside(models, operation, member)
                   if kind_of(other) == "id" and stem(other) == stem(member)
                   and re.search(r"\b(?:id|identifier)\b", _lead_text(documentation))})


def ids_documented_beside(models: dict[str, dict], operation: str, member: str) -> list[str]:
    """The optional top-level string members of the operation's request whose documentation calls them an ID of what
    the documentation of `member`, an optional top-level string member holding a name, says it is of, word for word:
    RDS's `SourceDbiResourceId`, "The resource ID of the source DB instance from which to restore", beside
    `SourceDBInstanceIdentifier`, "The identifier of the source DB instance from which to restore"
    (`RestoreDBInstanceToPointInTime`). None where `member`'s documentation names nothing it is of."""
    found: set[str] = set()
    for other, documentation, named in _optional_strings_beside(models, operation, member):
        head, of = doc_head(_lead(documentation))
        _, its = doc_head(_lead(named))
        if its and of == its and kind_of(other) == "id" and re.search(r"\b(?:id|identifier)$", head):
            found.add(other)
    return sorted(found)


def with_id_beside_name(resources: list[dict], formats: dict[str, str], models: dict[str, dict],
                        operation: str) -> list[dict]:
    """The resources, a type whose format holds no id, named by a top-level member holding its name, found too by its
    service by the one member beside it that names it by its id (`ids_beside`) when the request leaves the name out:
    Elastic Beanstalk's `TerminateEnvironment` names its `environment/${ApplicationName}/${EnvironmentName}` by
    `EnvironmentName`, or by `EnvironmentId`, "The ID of the environment to terminate. Condition: You must specify
    either this or an EnvironmentName, or both"; or by the one its documentation says is an ID of what the name's names
    (`ids_documented_beside`): RDS's `RestoreDBInstanceToPointInTime` names its source `db:${DbInstanceName}` by
    `SourceDBInstanceIdentifier`, or by `SourceDbiResourceId`, "The resource ID of the source DB instance from which to
    restore". Not on a create, nor for a row read only when its member is given."""
    added = []
    for resource in resources:
        kind = resource.get("type")
        if kind is None or not resource.get("fill") or {"find", "when", "unless", "made"} & set(resource):
            continue
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        if any(kind_of(variable) == "id" for variable in variables):
            continue
        word = RESOURCE_PART_RE.match(formats[kind])
        stems = {stem(kind)} | ({stem(word.group(1))} if word else set())
        for variable, path in sorted(resource["fill"].items()):
            if kind_of(variable) != "name" or not re.fullmatch(r"\w+", path):
                continue
            ids = sorted({given for given in ids_beside(models, operation, path)
                          if any(related(stem(given), known) for known in stems)}
                         | set(ids_documented_beside(models, operation, path)))
            if len(ids) == 1:
                added.append({"type": kind, "fill": {}, "find": ids, "when": {path: [None]}})
    return resources + [resource for resource in added if resource not in resources]


def with_enum_named(operation: str, resources: list[dict], formats: dict[str, str],
                    models: dict[str, dict]) -> list[dict]:
    """The resources, a variable no member fills of a type named by its variables `fixed` to the one value of an enum
    named after the variable that the operation's name gives as a word: CodePipeline's `CreateCustomActionType` names
    an `actiontype:${Owner}/${Category}/${Provider}/${Version}` whose `ActionOwner` enum lists `AWS`, `ThirdParty`
    and `Custom`, the owner of the custom action types it makes."""
    name = operation.split(":", 1)[1]
    found = []
    for resource in resources:
        if not resource.get("fill") or "find" in resource or "default" in resource:
            found.append(resource)
            continue
        unfilled = set(VARIABLE_RE.findall(formats[resource["type"]])) - KNOWN_VARIABLES - set(resource["fill"])
        fixed = {}
        for variable in sorted(unfilled):
            values = {value for model in models.values() for shape_name, shape in model["shapes"].items()
                      if shape.get("enum") and shape_name.lower().endswith(variable.lower()) for value in shape["enum"]}
            given = sorted(value for value in values
                           if value[:1].isupper() and re.search(rf"{re.escape(value)}(?=[A-Z]|$)", name))
            if len(given) == 1:
                fixed[variable] = given[0]
        found.append(dict(resource, fixed=fixed) if fixed else resource)
    return found


def with_subject_through(operation: str, resources: list[dict], members: dict[str, str], fields: dict[str, str],
                         optional: set[str], models: dict[str, dict]) -> list[dict]:
    """The resources, and a type the request names only by an optional member documented as holding what the operation
    is about (its name past the verb), "the cluster to which the instance group belongs", also named, when the request
    leaves that member out, through each member naming what the operation is about: `ModifyInstanceGroups` names its
    cluster by its `ClusterId`, or else through each `InstanceGroups[].InstanceGroupId`, the cluster the service finds
    the group in."""
    name = operation.split(":", 1)[1]
    verb = SUBJECT_RE.match(name)
    subject = stem(name[verb.end():]) if verb else ""
    if not subject:
        return resources
    found = list(resources)
    for resource in resources:
        fill = resource.get("fill")
        if not fill or set(resource) - {"type", "fill", "arnOf"} or len(set(fill.values())) != 1:
            continue
        member = next(iter(fill.values()))
        held = SUBJECT_HOLDER_RE.search(_lead(_member_documentation(models, name, member)))
        if member not in optional or not held or stem(held.group("subject")) != subject:
            continue
        for path in sorted(set(members.values()) | set(fields)):
            if path != member and stem(path.split(".")[-1].removesuffix("[]")) == subject:
                found.append({"types": [resource["type"]], "through": path, "when": {member: [None]}})
    return found


def _member_documentation(models: dict[str, dict], operation: str, member: str) -> str | None:
    """The documentation of a top-level member of the operation's request, from the first client that has it."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec and "input" in spec:
            found = model["shapes"][spec["input"]["shape"]].get("members", {}).get(member)
            if found:
                return found.get("documentation")
    return None


def pattern_words(pattern: str) -> set[str]:
    """The resource type words an ARN pattern names after its account: `...:([0-9]{12}):(event-busv2|subscriber)\\/`
    gives `event-busv2` and `subscriber`."""
    words: set[str] = set()
    for match in re.finditer(r"\{12\}\)?\??:", pattern):
        rest = pattern[match.end():].lstrip("(")
        depth, text = 0, ""
        for char in rest:
            if char == "(":
                depth += 1
            elif char == ")":
                if depth == 0:
                    break
                depth -= 1
            elif char == "/" and depth == 0:
                break
            text += char
        depth, part, parts = 0, "", []
        for char in text:
            depth += char == "("
            depth -= char == ")"
            if char == "|" and depth == 0:
                parts.append(part)
                part = ""
            else:
                part += char
        parts.append(part)
        words |= {found.group(0) for found in (re.match(r"[a-z][a-z0-9-]*", item) for item in parts) if found}
    # A pattern whose account is optional, `([0-9]{12}|)`, gives each type word in an alternative of its own, as
    # `:word/` or `:(one|two)/`: Bedrock's taggable ARNs, `...:([0-9]{12}|)((:(custom-model|...)/...)|(:guardrail/...))`.
    for account in re.finditer(r"\{12\}\|\)", pattern):
        for found in re.finditer(r":\(?([a-z][a-z0-9-]*(?:\|[a-z][a-z0-9-]*)*)\)?\\?/", pattern[account.end():]):
            words |= set(found.group(1).split("|"))
    return words


def client_words(model: dict) -> set[str]:
    """The resource type words a client's ARN patterns name."""
    return set().union(*(pattern_words(shape.get("pattern") or "") for shape in model["shapes"].values()
                         if shape.get("type") == "string"))


def by_client(operation: str, models: dict[str, dict], read, formats: dict[str, str] | None = None) -> list[dict]:
    """The resources read from every client of the namespace whose model has the operation, each read apart when
    they disagree: a resource every client names stays as it is, and one only some name applies to the requests of
    their endpoint prefix (EventBridge's `events` and EventBridge V2's `eventsv2`), or to every request where the
    clients share one (Elastic Load Balancing's classic and v2 APIs). Where a client's ARN patterns name one of two
    types its request names by the same members, that client's request names that one: EventBridge V2's
    `CreateEventBus` makes an `event-busv2`."""
    name = operation.split(":", 1)[1]
    clients = sorted(client for client, model in models.items()
                     if "input" in model["operations"].get(name, {}) and _reading(model))
    merged = read(models)
    if len(clients) < 2:
        return merged
    apart = {client: read({client: models[client]}) for client in clients}
    if all(apart[client] == apart[clients[0]] for client in clients):
        return merged
    prefixes = {client: models[client]["metadata"].get("endpointPrefix") for client in clients}
    shared = len(set(prefixes.values())) < len(clients)
    # Clients serving one endpoint cannot be told apart by a request, so an ARN member of theirs keeps every type the
    # action acts on, each ARN read by its format: Lambda's `lambda` and `lambda-microvms` both tag on
    # `/2017-03-31/tags/{Resource}`.
    for client in clients:
        apart[client] = narrowed(apart[client], client_words(models[client]), models[client], name, formats,
                                 arn_types=not shared)
    resources: list[dict] = []
    readers: list[set[str]] = []
    for client in clients:
        for resource in apart[client]:
            everywhere = all(resource in apart[other] for other in clients)
            tagged = resource if everywhere or shared else dict(resource, endpoint=prefixes[client])
            if tagged not in resources:
                resources.append(tagged)
                readers.append(set())
            readers[resources.index(tagged)].add(client)
    # A row some of the clients read applies to the requests of their APIs alone; the rest, every client's, are read
    # for every API of the operation (`with_read_apis`).
    return [resource if named == set(clients) else dict(resource, apis=apis_of(models, sorted(named)))
            for resource, named in zip(resources, readers, strict=True)]


def apis_of(models: dict[str, dict], clients: list[str]) -> list[str]:
    """The APIs of the clients, each a protocol botocore gives the client's model with its API version
    (`query/2010-12-01` for SES v1, `rest-json/2019-09-27` for SES v2), which a request reaching the operation is
    one of: a row read for some of an operation's clients applies to the requests of their APIs alone."""
    return sorted({f"{protocol}/{models[client]['metadata']['apiVersion']}" for client in clients
                   for protocol in models[client]["metadata"].get("protocols")
                   or [models[client]["metadata"]["protocol"]]})


def with_apis(resources: list[dict], apis: list[str]) -> list[dict]:
    """The resources, each not yet read for some APIs read for `apis`."""
    return [resource if "apis" in resource else dict(resource, apis=apis) for resource in resources]


def with_read_apis(entry: dict, operation: str, models: dict[str, dict]) -> dict:
    """The entry, each of its rows naming the APIs it is read for: one only some clients read was given theirs
    (`by_client`), and every other row is read for every API of the clients whose model has the operation and each
    member path the row reads (API Gateway v1's `restApiId` rows are its own, v2's `ApiId` rows v2's), or of the
    namespace's clients where none does."""
    name = operation.split(":", 1)[1]
    clients = sorted(client for client, model in models.items() if name in model["operations"]) or sorted(models)
    return {**entry, "resources": [
        with_apis([resource], apis_of(models, [client for client in clients
                                               if has_members(models[client], name, resource)] or clients))[0]
        for resource in entry["resources"]]}


def _row_paths(resource: dict) -> set[str]:
    """The member paths a row reads its resource from: its ARN's, each variable's, and those it finds it by."""
    return ({resource["arn"]} if "arn" in resource else set()) | set(resource.get("fill", {}).values()) \
        | set(resource.get("find", []))


def has_members(model: dict, operation: str, resource: dict) -> bool:
    """Whether the model's input of the operation has each member path the row reads its resource from: its ARN's, a
    variable's, or one it finds the resource by (`find`), step by step through lists (`[]`) and maps (`{}`)."""
    paths = _row_paths(resource)
    spec = model["operations"].get(operation, {})
    if not paths:
        return True
    return "input" in spec and all(_has_path(model, spec["input"]["shape"], path) for path in paths)


def _has_path(model: dict, shape_name: str, path: str) -> bool:
    shape = model["shapes"][shape_name]
    for step in path.split("."):
        match = re.fullmatch(r"(?P<name>[A-Za-z0-9_]+)(?P<into>(?:\[]|\{})*)", step)
        if match is None or shape.get("type") != "structure" or match["name"] not in shape.get("members", {}):
            return False
        shape = model["shapes"][shape["members"][match["name"]]["shape"]]
        for into in re.findall(r"\[]|\{}", match["into"]):
            kind, inner = ("list", "member") if into == "[]" else ("map", "value")
            if shape.get("type") != kind:
                return False
            shape = model["shapes"][shape[inner]["shape"]]
    return True


def narrowed(resources: list[dict], words: set[str], model: dict, operation: str,
             formats: dict[str, str] | None = None, arn_types: bool = True) -> list[dict]:
    """A client's resources, each ARN member's types narrowed to those its own pattern names, by the type's name or its
    ARN's resource word (`event-source-mapping` for `eventSourceMapping`), unless `arn_types` is false, and a type its
    patterns never name read as its versioned twin they do (`event-bus` as `event-busv2`, EventBridge V2's own), when
    that twin's format has the variables it fills."""
    def word(kind: str) -> str:
        match = RESOURCE_PART_RE.match((formats or {}).get(kind, ""))
        return match.group(1) if match else ""
    twins = {kind: twin for kind in (formats or {}) for twin in (formats or {})
             if word(kind) and word(kind) not in words and word(twin) in words
             and re.fullmatch(r"v\d+", word(twin)[len(word(kind)):] if word(twin).startswith(word(kind)) else "")}
    resources = [dict(resource, type=twins[resource["type"]]) if resource.get("type") in twins
                 and set(resource.get("fill", {})) <= set(VARIABLE_RE.findall(formats[twins[resource["type"]]]))
                 else resource for resource in resources]
    spec = model["operations"].get(operation, {})
    root = model["shapes"][spec["input"]["shape"]] if "input" in spec else {"members": {}}
    found = []
    for resource in resources:
        if arn_types and "arn" in resource and "." not in resource["arn"]:
            member = root.get("members", {}).get(resource["arn"].removesuffix("[]"))
            shape = model["shapes"][member["shape"]] if member else {}
            element = model["shapes"][shape["member"]["shape"]] if shape.get("type") == "list" else shape
            own = pattern_words(element.get("pattern") or "")
            kinds = [kind for kind in resource["types"] if kind in own or (word(kind) and word(kind) in own)]
            found.append(dict(resource, types=kinds) if kinds and kinds != resource["types"] else resource)
        else:
            found.append(resource)
    return found


def with_default_pairs(resources: list[dict], formats: dict[str, str], optional: set[str]) -> list[dict]:
    """The resources, two types whose formats differ by one variable an optional member fills (EventBridge's
    `rule/${RuleName}` and `rule/${EventBusName}/${RuleName}`) marked so the one without it applies when the member
    is absent or names its service's default (`whenDefault`), and the other otherwise (`unlessDefault`): a rule on
    the default event bus has no bus in its ARN."""
    found = [dict(resource) for resource in resources]
    for longer in found:
        for shorter in found:
            if "fill" not in longer or "fill" not in shorter or longer is shorter or "type" not in longer \
                    or "type" not in shorter:
                continue
            extra = set(longer["fill"]) - set(shorter["fill"])
            if len(extra) != 1:
                continue
            variable = extra.pop()
            member = longer["fill"][variable]
            if member not in optional or shorter["fill"] != {k: v for k, v in longer["fill"].items() if k != variable}:
                continue
            if _resource(formats[shorter["type"]]).replace("${" + variable + "}/", "") != \
                    _resource(formats[longer["type"]]).replace("${" + variable + "}/", "") \
                    or "${" + variable + "}" in formats[shorter["type"]]:
                continue
            # The type whose default it is: the one the member may give the ARN of, or else whose format is the
            # variable alone.
            kind = longer.get("arnOf", {}).get(member) or named_by_variable(variable, formats)
            if kind is None:
                continue
            shorter["whenDefault"] = {member: kind}
            longer["unlessDefault"] = {member: kind}
            # The resource on the default is in the account and Region of an ARN the member gives, as the other is.
            if member in longer.get("arnOf", {}):
                shorter["arnOf"] = {**shorter.get("arnOf", {}), member: longer["arnOf"][member]}
    return found


def named_by_variable(variable: str, formats: dict[str, str]) -> str | None:
    """The one type whose format's resource is a word and the variable alone (`event-bus/${EventBusName}`)."""
    found = [kind for kind, arn in formats.items() if re.fullmatch(r"[A-Za-z][A-Za-z0-9-]*/\$\{" + variable + "}", _resource(arn))]
    return found[0] if len(found) == 1 else None


# Documentation saying what a service uses for a member a request leaves out: "If you do not specify a cluster, the
# default cluster is assumed", "If you don't specify a cluster, default is used", or, naming the type after
# `default`, "If you omit this, the default schedule group is used", "If you omit this, the default event bus is
# displayed", "If you omit this, EventBridge Scheduler assumes that the schedule is associated with the default group";
# a create naming what it makes so, "If you don't specify a name for your cluster, you create a cluster that's named
# default"; and a service's default named its primary one, "If a workgroup is not specified, the saved queries for the
# primary workgroup are returned".
DOC_DEFAULT_RE = re.compile(r"\bif you do(?: not|n't) specify an? ([a-z][a-z -]*?), (?:the )?default(?: [a-z -]+?)? is "
                            r"(?:assumed|used)\b"
                            r"|\bif you omit this(?: value)?, (?:the default ([a-z][a-z -]*?) is "
                            r"(?:assumed|used|displayed)\b"
                            r"|[a-z0-9 -]+? assumes (?:that )?the [a-z -]+? is associated (?:with|to) the default "
                            r"([a-z][a-z -]*?)(?:[.,;]|$))"
                            r"|\bif you do(?: not|n't) specify a name for your ([a-z][a-z -]*?), you create an? "
                            r"[a-z -]+? that's named default\b"
                            r"|\bif an? ([a-z][a-z -]*?) is not specified, [^.]*?\bthe primary \5\b")


def defaulted_members(models: dict[str, dict], operation: str) -> dict[str, str]:
    """The optional top-level members of the operation's request, strings or lists of them, and the optional members
    of the elements of a top-level list of structures, whose documentation says its service uses its default of a
    type for a request leaving them out, by their path, each with the word it names that type by: ECS's `cluster`,
    "If you do not specify a cluster, the default cluster is assumed"; EventBridge Scheduler's `GroupName`, "If you
    omit this, the default schedule group is used"; an EventBridge PutEvents entry's `Entries[].EventBusName`, "If
    you omit this, the default event bus is used"."""
    found: dict[str, str] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or _reading(model) != "all":
            continue
        shape = model["shapes"][spec["input"]["shape"]]
        members = [(name, member, shape) for name, member in shape.get("members", {}).items()]
        for name, member in shape.get("members", {}).items():
            held = model["shapes"][member["shape"]]
            element = model["shapes"][held["member"]["shape"]] if held.get("type") == "list" else {}
            if element.get("type") == "structure":
                members += [(f"{name}[].{inner}", spec, element) for inner, spec in element.get("members", {}).items()]
        for path, member, within in members:
            strings = _strings(model, model["shapes"][member["shape"]])
            said = DOC_DEFAULT_RE.search(_lead_text(member.get("documentation")))
            if path.rsplit(".", 1)[-1] not in within.get("required", []) and strings is not None and said:
                found.setdefault(path + strings, next(word for word in said.groups() if word).replace(" ", "-"))
    return found


def with_documented_defaults(resources: list[dict], formats: dict[str, str], defaulted: dict[str, str]) -> list[dict]:
    """The resources, each variable of a type named by its variables filled from a member whose documentation says its
    service uses its default for a request leaving it out marked so (`defaults`), when the variable is the one of a
    type whose format is that variable alone named by the word the documentation uses: a service's
    `service/${ClusterName}/${ServiceName}` is on the default cluster, `cluster/${ClusterName}`, for a request with
    no `cluster`. The reader asks the type's service for that default. A resource of a pair that already applies by
    whether the member names the default (`whenDefault`, `unlessDefault`: a rule on the default event bus or on
    another) is left as it is, the pair's other resource being the one a request leaving it out names."""
    found = []
    for resource in resources:
        defaults = {}
        for variable, path in resource.get("fill", {}).items():
            kind = named_by_variable(variable, formats)
            if path in defaulted and kind is not None and related(stem(defaulted[path]), stem(kind)):
                defaults[path] = kind
        found.append(dict(resource, defaults=dict(sorted(defaults.items()))) if defaults and "type" in resource
                     and not {"when", "unless", "find", "default", "whenDefault", "unlessDefault"} & set(resource)
                     else resource)
    return found


def answered_members(models: dict[str, dict], name: str) -> set[str]:
    """The string members of an operation's request that its response answers under the same name and of the same
    shape, at its top or in a structure there: Amplify's StartJob takes a `jobId` and answers a `jobSummary` with
    one."""
    found: set[str] = set()
    for model in models.values():
        spec = model["operations"].get(name, {})
        if "input" not in spec or "output" not in spec:
            continue
        shapes = model["shapes"]
        answer = shapes[spec["output"]["shape"]].get("members", {})
        answered = {(member, held["shape"]) for member, held in answer.items()}
        for held in answer.values():
            answered |= {(member, inner["shape"]) for member, inner in shapes[held["shape"]].get("members", {}).items()}
        found |= {member for member, held in shapes[spec["input"]["shape"]].get("members", {}).items()
                  if (member, held["shape"]) in answered and shapes[held["shape"]].get("type") == "string"}
    return found


def with_optional_qualifier(resources: list[dict], optional: set[str],
                            answered: set[str] | frozenset[str] = frozenset()) -> list[dict]:
    """The resources, one filling a variable from an optional member no other resource reads, beside another it
    fills from a member that is, named only when the request gives that member: Redshift's `GetClusterCredentials`
    checks the database it names only 'If the DbName parameter is specified'. A member naming its service's default
    when left out (`defaults`) names one then. Where the operation acts on that resource alone, the variable is the id
    named after its type and the response answers the member (`answered`, `answered_members`), a request leaving it out
    acts on one its service makes, its id open: an Amplify StartJob without a `jobId` starts a new job of the branch,
    `jobs/*`."""
    read = [path for resource in resources for path in resource.get("fill", {}).values()]
    found = []
    for resource in resources:
        fill = resource.get("fill", {})
        own = [path for path in fill.values() if path in optional and read.count(path) == 1
               and path not in resource.get("defaults", {})]
        if len(fill) >= 2 and len(own) == 1 and len(own) < len(fill) \
                and not {"when", "unless", "find", "whenDefault", "unlessDefault"} & set(resource):
            variable = next(variable for variable, path in fill.items() if path == own[0])
            if len(resources) == 1 and own[0] in answered and variable.endswith("Id") \
                    and stem(variable[:-2]) == stem(resource.get("type", "")):
                found.append(dict(resource, fill={variable: path for variable, path in fill.items() if path != own[0]},
                                  when={own[0]: [None]}))
            resource = dict(resource, unless={own[0]: [None]})
        found.append(resource)
    return found


def qualified_kinds(formats: dict[str, str]) -> dict[str, dict[str, str]]:
    """Each type the reference gives qualified types of, by type: those whose format is the type's and one more
    `:${<variable>}`, each by the word its name adds to the type's. Lambda's `function alias`,
    `function:${FunctionName}:${Alias}`, adds `alias`, and `function version` adds `version`."""
    found: dict[str, dict[str, str]] = {}
    for kind, arn in formats.items():
        for other, extended in formats.items():
            if other != kind and extended.startswith(arn) and QUALIFIER_RE.fullmatch(extended[len(arn):]) \
                    and other.lower().startswith(kind.lower()):
                found.setdefault(kind, {})[other.lower()[len(kind):].strip()] = other
    return found


def _carried_strings(models: dict[str, dict], operation: str) -> Iterator[tuple[str, dict]]:
    """Each top-level string member of the operation's request, with its member, that a request carries in its body or
    located, in a protocol the reader reads."""
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            if model["shapes"][member["shape"]]["type"] == "string":
                yield name, member


def qualifier_members(models: dict[str, dict], operation: str, words: set[str]) -> list[str]:
    """The top-level members of the operation's request documented as naming one of a type's qualified types, by the
    words those add to the type's name, each of them: Lambda's `Qualifier`, "The version number or alias name"."""
    found: list[str] = []
    for name, member in _carried_strings(models, operation):
        lead = re.match(DOC_QUALIFIER.format(words="|".join(sorted(map(re.escape, words)))),
                        _lead(member.get("documentation")))
        if not lead or name in found:
            continue
        given = {word for word in (lead.group("first"), lead.group("second")) if word}
        # One naming another of those words after its own names something else of that kind: `CreateAlias`'s
        # `FunctionVersion`, "The function version that the alias invokes", is what the alias points to, and
        # `ListAliases`'s, "Specify a function version to only list aliases that invoke that version", filters.
        if not any(re.search(r"\b" + re.escape(word) + r"(?:e?s)?\b", lead.group("rest")) for word in words - given):
            found.append(name)
    return found


def request_string_members(models: dict[str, dict], operation: str, names: set[str]) -> list[str]:
    """The top-level string members of the operation's request named one of `names`, that a request carries as
    `qualifier_members` reads a member (`_carried_strings`)."""
    found: list[str] = []
    for name, _member in _carried_strings(models, operation):
        if name in names and name not in found:
            found.append(name)
    return found


def with_qualifier(resources: list[dict], types: list[str], formats: dict[str, str], members: dict[str, str],
                   models: dict[str, dict], operation: str, named_by: str | None = None) -> list[dict]:
    """The resources, and each qualified type the action acts on (`qualified_kinds`) that no resource names, named by
    its type's variable and the request's one member documented as naming the qualified types (`qualifier_members`)
    for its own, or the member `named_by` where a vendored source names it (`request_string_members`), the type's
    member giving its name or its ARN: `GetProvisionedConcurrencyConfig` acts on the function's alias or version its
    `Qualifier` names. An action acting on the type alone is checked on it as its members name it."""
    found = list(resources)
    for kind, qualified in qualified_kinds(formats).items():
        variables = [v for v in VARIABLE_RE.findall(formats[kind]) if v not in KNOWN_VARIABLES]
        named = qualifier_members(models, operation, set(qualified)) if named_by is None \
            else request_string_members(models, operation, {named_by})
        if len(variables) != 1 or len(named) != 1 or members.get(variables[0]) != variables[0]:
            continue
        variable, qualifier = variables[0], named[0]
        for other in qualified.values():
            own = [v for v in VARIABLE_RE.findall(formats[other]) if v not in KNOWN_VARIABLES and v != variable]
            if other in types and len(own) == 1 and not any(resource.get("type") == other for resource in found):
                # The type's member may give the type's own ARN, whose name fills the variable.
                found.append({"type": other, "fill": {variable: variable, own[0]: qualifier}, "arnOf": {variable: kind}})
    return found


def partial_arn_members(models: dict[str, dict], operation: str, formats: dict[str, str]) -> dict[str, set[str]]:
    """The top-level members of the operation's request whose botocore pattern takes an ARN of a type with its leading
    parts left out, its account and resource (`123456789012:function:my-function`), each with those types: the pattern
    spells the type's resource word and takes such a tail. Lambda's `FunctionName` takes "Partial ARN -
    123456789012:function:my-function"."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(operation)
        if spec is None or "input" not in spec or not READ_PROTOCOLS & _protocols(model):
            continue
        for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            if member.get("location") not in BODY_LOCATIONS and _located(member) is None:
                continue
            pattern = model["shapes"][member["shape"]].get("pattern")
            if not pattern:
                continue
            for kind, arn in formats.items():
                word = RESOURCE_PART_RE.match(arn)
                if not word or word.group(1) + ":" not in pattern:
                    continue
                tail = "123456789012:" + VARIABLE_RE.sub("x", arn.split(":", 5)[5])  # partition-literal: a sample
                try:
                    if re.fullmatch(pattern, tail):
                        found.setdefault(name, set()).add(kind)
                except re.error:
                    continue
    return found


def prefixed_members(models: dict[str, dict], operation: str, formats: dict[str, str]) -> dict[str, set[str]]:
    """The top-level members of the operation's request whose botocore documentation says they always carry a prefix
    (DOC_PREFIXED_RE) that is a type's resource part ahead of its one variable, each with those types: Verified
    Permissions' `aliasName`, "The alias name must always be prefixed with policy-store-alias/", gives a policy store
    alias, `policy-store-alias/${AliasName}`, as its ARN does. None for a namespace not in PREFIXED_NAME_NAMESPACES."""
    namespace, name = operation.split(":", 1)
    if namespace not in PREFIXED_NAME_NAMESPACES:
        return {}
    found: dict[str, set[str]] = {}
    for model in models.values():
        spec = model["operations"].get(name)
        if spec is None or "input" not in spec:
            continue
        for member, held in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
            prefixes = {match["prefix"] for match in DOC_PREFIXED_RE.finditer(held.get("documentation") or "")}
            for kind, arn in formats.items():
                resource = arn.split(":", 5)[5]
                if any(VARIABLE_RE.fullmatch(resource[len(prefix):]) for prefix in prefixes
                       if resource.startswith(prefix)):
                    found.setdefault(member, set()).add(kind)
    return found


def with_partial_arns(resources: list[dict], partial: dict[str, set[str]]) -> list[dict]:
    """The resources, each a type named by a member that may give its ARN with the leading parts left out
    (`partial_arn_members`) marked so: the reader completes such a value in the request's partition, and in its
    Region where the value leaves that out too."""
    return [dict(resource, partialArn=True) if "type" in resource and any(
        resource["type"] in partial.get(path, set()) for path in resource.get("fill", {}).values()) else resource
        for resource in resources]


def _named(value: object) -> set[str]:
    """The member names an operation's resources read: every key and string they hold, each up to its first `[` or
    `.`, a superset that keeps `located` to the members something reads."""
    if isinstance(value, dict):
        return set().union(*(_named(key) | _named(item) for key, item in value.items())) if value else set()
    if isinstance(value, list):
        return set().union(*(_named(item) for item in value)) if value else set()
    return {re.split(r"[\[{.]", value, maxsplit=1)[0]} if isinstance(value, str) else set()


def with_found(resources: list[dict], types: list[str], formats: dict[str, str], members: dict[str, str],
               keys: dict[str, list[str]], requested: set[str]) -> list[dict]:
    """The resources, a type whose ARN is all an id its service mints named instead by the members its service finds
    it by, when the request has them all, rather than by any it fills:
    - the members botocore documents as its key (`found_keys`: a scalable target by its `ServiceNamespace`,
      `ResourceId` and `ScalableDimension`, its own id being one Application Auto Scaling assigns);
    - or else a name of it, a member named after the type or its format's resource word and ending as a name, where
      the format's one variable is an id no request of the namespace gives (`requested`, every member of its requests),
      which the service mints: a Redshift Serverless namespace, `namespace/${NamespaceId}`, by its `namespaceName`; a
      VPC endpoint, `managedvpcendpoint/${EndpointAccessId}`, by its `endpointName`. Where some request gives the id,
      as Cognito's `IdentityPoolId`, a name beside it is a new name, not the resource's."""
    by_kind = {}
    for kind in types:
        variables = [v for v in VARIABLE_RE.findall(formats.get(kind, "")) if v not in KNOWN_VARIABLES]
        key = keys.get(kind)
        if key and all(members.get(member) == member for member in key):
            by_kind[kind] = key
        elif len(variables) == 1 and kind_of(variables[0]) == "id" and kind not in keys:
            word = RESOURCE_PART_RE.match(formats[kind])
            stems = {stem(kind)} | ({stem(word.group(1))} if word else set())
            if any(kind_of(given) in ("id", "identifier") and (given.lower() == variables[0].lower()
                   or (stem(variables[0]) == "resource" and stem(given)
                       and any(related(stem(given), known) for known in stems))) for given in requested):
                continue
            named = sorted(member for member, path in members.items() if path == member and kind_of(member) == "name"
                           and any(related(stem(member), known) for known in stems))
            if len(named) == 1:
                by_kind[kind] = named
    # A type botocore documents a key of is named by that key alone, never by a member filling its id, which is not one
    # a request gives: a request lacking a member of its key names none.
    found = [resource for resource in resources if resource.get("type") not in by_kind and resource.get("type") not in keys]
    return found + [{"type": kind, "fill": {}, "find": list(by)} for kind, by in by_kind.items()]


def with_nested_record_find(resources: list[dict], types: list[str], formats: dict[str, str],
                            members: dict[str, str], models: dict[str, dict]) -> list[dict]:
    """An id of a nested record linking two reference types selects both resource endpoints.

    A NetworkInterface holds an Attachment whose AttachmentId and InstanceId identify its attachment and the
    instance at its other end. Only a record named exactly after a reference type, holding its own id, supplies
    this relationship; request wrappers and unrelated sibling fields do not. Existing explicit selectors win.
    """
    candidates: dict[str, set[str]] = {}
    for model in models.values():
        shapes = model["shapes"]
        for shape_name, shape in shapes.items():
            parents = [kind for kind in types if stem(shape_name) == stem(kind)]
            fields = shape.get("members", {}) if shape.get("type") == "structure" else {}
            if not parents or not any(kind_of(field) == "id" and stem(field) == stem(shape_name)
                                      for field in fields):
                continue
            for child_name, spec in fields.items():
                child = shapes[spec["shape"]]
                nested = child.get("members", {}) if child.get("type") == "structure" else {}
                for key, key_spec in nested.items():
                    if members.get(key) != key or kind_of(key) != "id" or stem(key) != stem(child_name) \
                            or shapes[key_spec["shape"]]["type"] != "string" \
                            or any(stem(key) == stem(kind) for kind in formats):
                        continue
                    reached = set(parents) | {kind for field, field_spec in nested.items()
                                              if field != key and kind_of(field) == "id"
                                              and shapes[field_spec["shape"]]["type"] == "string"
                                              for kind in types if stem(field) == stem(kind)}
                    if len(reached) < 2:
                        continue
                    for kind in reached:
                        candidates.setdefault(kind, set()).add(key)
    selected = {kind for resource in resources for kind in resource.get("types", [resource.get("type")])}
    return resources + [{"type": kind, "fill": {}, "find": sorted(keys)}
                        for kind, keys in sorted(candidates.items()) if kind not in selected and len(keys) == 1]


def with_find_scope(resources: list[dict], models: dict[str, dict], operation: str,
                    formats: dict[str, str]) -> list[dict]:
    """A found name is scoped by a request member its record says is associated with that resource."""
    members = request_members(models, operation)
    found = []
    for resource in resources:
        if "find" not in resource:
            found.append(resource)
            continue
        scope = set()
        for model in models.values():
            for shape_name, shape in model["shapes"].items():
                fields = shape.get("members", {}) if shape.get("type") == "structure" else {}
                if not stem(shape_name).endswith(stem(resource["type"])) \
                        or any(stem(member) == stem(shape_name) for member in resource["find"]) \
                        or not all(member in fields for member in resource["find"]):
                    continue
                for member, spec in fields.items():
                    associated = re.search(r"\bassociated with (?:this|the) (.+)$", _lead(spec.get("documentation")))
                    if member in members and member not in resource["find"] and associated \
                            and stem(member) and stem(shape_name).startswith(stem(member)) \
                            and stem(shape_name) != stem(member) \
                            and doc_names("the name of the " + associated.group(1), resource["type"], formats):
                        scope.add(member)
        scoped = dict(resource, find=sorted(scope) + resource["find"])
        if scope and len(resource["find"]) == 1 and resource["find"][0] in optional_members(models, operation):
            absent = {resource["find"][0]: [None]}
            found.append(dict(scoped, unless=absent))
            # With no child name, the handler uses its default child of the explicitly named parent.
            found.append(dict(resource, find=sorted(scope), when=absent))
        else:
            found.append(scoped)
    return found


def requested_members(models: dict[str, dict]) -> set[str]:
    """Every top-level member of every request of the clients given."""
    return {member for model in models.values() for spec in model["operations"].values() if "input" in spec
            for member in model["shapes"][spec["input"]["shape"]].get("members", {})}


def found_keys(models: dict[str, dict], formats: dict[str, str]) -> dict[str, list[str]]:
    """The members botocore documents as a type's key, by type: "Scalable targets are uniquely identified by the
    combination of resource ID, scalable dimension, and namespace" (Application Auto Scaling's
    `RegisterScalableTarget`) keys a `ScalableTarget` by `ServiceNamespace`, `ResourceId` and `ScalableDimension`, the
    members of the documenting request each part names, in the request's order."""
    found: dict[str, list[str]] = {}
    for model in models.values():
        found.update({kind: list(key) for kind, key in _found_keys(model, formats).items()})
    return found


def per_model(read):
    """`read(model, formats)`, a reading of one model alone, kept for the models read last: a namespace's operations
    read the same models in turn (EC2's eight API versions for each of its operations). A model is held while its
    reading is, so its `id` names no other."""
    held: dict[tuple, tuple[dict, object]] = {}

    @functools.wraps(read)
    def cached(model: dict, formats: dict[str, str]):
        key = (id(model), tuple(sorted(formats.items())))
        if key not in held:
            held[key] = (model, read(model, formats))
            while len(held) > 64:
                del held[next(iter(held))]
        return held[key][1]
    return cached


@per_model
def _found_keys(model: dict, formats: dict[str, str]) -> dict[str, list[str]]:
    found: dict[str, list[str]] = {}
    for operation, spec in model["operations"].items():
        text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", spec.get("documentation") or ""))
        match = UNIQUE_KEY_RE.search(text)
        if not match or "input" not in spec:
            continue
        kinds = [kind for kind in formats if stem(kind) == stem(match.group("things"))]
        request = list(model["shapes"][spec["input"]["shape"]].get("members", {}))
        parts = [re.sub(r"[^a-z0-9]", "", part.lower())
                 for part in re.split(r",\s*(?:and\s+)?|\s+and\s+", match.group("parts")) if part.strip()]
        key = [member for member in request if any(member.lower().endswith(part) for part in parts)]
        if len(kinds) == 1 and len(key) == len(parts):
            found[kinds[0]] = key
    return found


def with_through(resources: list[dict], types: list[str], members: dict[str, str],
                 reached: dict[str, list[str]]) -> list[dict]:
    """The resources, and the types the action acts on that each member of the request naming a resource of its
    service's own reaches (`through_members`), named through that member: the reader asks the service for the ARN of
    the caller's resource at the other end."""
    through = []
    for member, kinds in sorted(reached.items()):
        on = [kind for kind in types if kind in kinds]
        # The request may name the thing by its identifier where its record holds its id: a MicroVM's
        # `microvmIdentifier` and the `microvmId` its record holds.
        given = member if members.get(member) == member else next(
            (other for other, path in sorted(members.items()) if path == other and stem(other) == stem(member)
             and kind_of(other) in ("id", "identifier")), None)
        if on and given and not any(resource.get("through") == given for resource in through):
            through.append({"types": on, "through": given})
    return resources + through


def through_members(models: dict[str, dict], formats: dict[str, str]) -> dict[str, list[str]]:
    """The members naming a resource of their service's own that the reference gives no type, each with the types the
    resource runs on or is in: botocore's record of it, a structure named after it that holds the member, holds members
    named after those types. A Data API session's `SessionData` holds its `SessionId` beside the `ClusterIdentifier`
    or `WorkgroupName` of the cluster or the serverless workgroup it runs on, so a request naming a session alone
    reaches that one."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        for member, kinds in _through_members(model, formats).items():
            found.setdefault(member, set()).update(kinds)
    for member, kinds in documented_through(models, formats).items():
        found.setdefault(member, set()).update(kinds)
    return {member: sorted(kinds) for member, kinds in sorted(found.items())}


@per_model
def _through_members(model: dict, formats: dict[str, str]) -> dict[str, set[str]]:
    stems = {stem(kind): kind for kind in formats}
    found: dict[str, set[str]] = {}
    for shape_name, shape in model["shapes"].items():
        fields = shape.get("members", {}) if shape.get("type") == "structure" else {}
        for member in fields:
            thing = stem(member)
            if not member.endswith("Id") or not thing or not shape_name.lower().startswith(thing) \
                    or any(related(thing, known) for known in stems):
                continue
            # A field named after a type, or after the end of one's name: a MicroVM's `imageArn` beside its
            # `microvmId` names the `microvmImage` it runs.
            kinds = {kind for field in fields if field != member and stem(field)
                     for known, kind in stems.items() if related(stem(field), known)}
            if kinds:
                found.setdefault(member, set()).update(kinds)
        source = fields.get("SourceArn")
        if source is not None:
            head, of = doc_head(_lead(source.get("documentation")))
            if of and re.search(r"(?:arn|amazon resource name \(arn\))$", head):
                kinds = {kind for kind in formats for phrase in re.split(r",| or ", of)
                         if doc_names("the name of the " + phrase.strip(), kind, formats)}
                for member in fields:
                    if kinds and kind_of(member) == "identifier" and stem(member) == stem(shape_name):
                        found.setdefault(member, set()).update(kinds)
    return found


def documented_through(models: dict[str, dict], formats: dict[str, str]) -> dict[str, set[str]]:
    """The members naming a thing of their service's own the reference gives no type, each with the type an operation
    taking it is documented as acting on it in: "Sends a successful completion response for a callback operation in a
    durable execution" (`SendDurableExecutionCallbackSuccess`), whose request names the callback by its
    `CallbackId`."""
    found: dict[str, set[str]] = {}
    for model in models.values():
        for member, kinds in _documented_through(model, formats).items():
            found.setdefault(member, set()).update(kinds)
    return found


@per_model
def _documented_through(model: dict, formats: dict[str, str]) -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for spec in model["operations"].values():
        if "input" not in spec:
            continue
        documented = DOC_THING_IN_RE.search(_lead(spec.get("documentation")))
        kinds = [kind for kind in formats if documented and kind.lower() == documented.group("phrase")]
        if len(kinds) != 1:
            continue
        thing = re.sub(r"[^a-z0-9]", "", documented.group("thing"))
        for member in model["shapes"][spec["input"]["shape"]].get("members", {}):
            if kind_of(member) in ("id", "identifier") and stem(member) and thing.startswith(stem(member)) \
                    and not any(related(stem(member), stem(kind)) for kind in formats):
                found.setdefault(member, set()).add(kinds[0])
    return found


def routed_actions(read: set[str] | None = None, sources: dict[str, dict] | None = None) -> set[str]:
    """The actions the routes of each endpoint a fetcher vendors from the page documenting them
    (`regen_rest_routes.ROUTED`) are authorized as (`routed_routes`): those of the namespaces `read` names, or all of
    them."""
    return {action for source in (routed_sources() if sources is None else sources).values()
            for action, _ in routed_routes(source) if read is None or namespace_of(action) in read}


def routed_members(sources: dict[str, dict] | None = None) -> dict[str, set[str]]:
    """The members the routes of each action `routed_actions` gives locate (`routed_located`), by the action: all a row
    `routed_operations` gives it may read."""
    found: dict[str, set[str]] = {}
    for source in (routed_sources() if sources is None else sources).values():
        for action, routes in routed_routes(source):
            found.setdefault(action, set()).update(member for located in routed_located(source, routes)
                                                   for member in located)
    return found


def routed_operations(formats: dict[str, dict[str, str]], acted: dict[str, list[str]], read: set[str],
                      sources: dict[str, dict] | None = None) -> dict[str, dict]:
    """The resources of each operation of an endpoint whose routes a fetcher vendors from the page documenting them
    (`regen_rest_routes.ROUTED`), which no botocore model has: the operation named after the action each route is
    authorized as, checked on the one resource of the type the page says the routes are authorized on that the page
    says the endpoint takes, by the ID filling that type's one variable of its own. Amazon Bedrock's Responses API
    authorizes its stored-response routes "each on the project", the account's default one, the only one it takes
    ("The OpenAI-Project header is accepted only as default"). An endpoint whose page names the header a request
    names its project in is read as `project_routed` reads each route of an action (`routed_routes`), each where it
    locates its members (`routed_located`); one naming neither a project header nor a type its routes are authorized
    on, as `labelled_routed` reads the routes of each action. Only an action of a namespace the file reads (`read`)
    is. An action the Service Reference gives other types than that one (`acted`), a type whose format has no or
    several variables of its own, or an action of several routes on an endpoint naming a type and no project fails
    the generation."""
    found = {}
    for name, source in sorted((routed_sources() if sources is None else sources).items()):
        authorized = source["authorized"]
        for action, routes in routed_routes(source):
            namespace = namespace_of(action)
            if namespace not in read:
                continue
            if "header" in source.get("project", {}):
                found[action] = {"action": action, "types": acted.get(action), "resources": [
                    resource for route, located in zip(routes, routed_located(source, routes))
                    for resource in project_routed(name, source, action, route, located, len(routes) > 1,
                                                   formats.get(namespace, {}), acted.get(action))]}
                continue
            if "on" not in authorized:
                found[action] = labelled_routed(name, action, routes, routed_located(source, routes),
                                                formats.get(namespace, {}), acted.get(action))
                continue
            if len(routes) != 1:
                raise ValueError(f"{name}: its page authorizes {len(routes)} routes as {action}, on an endpoint "
                                 f"naming no project")
            route = routes[0]
            kind = authorized["on"]
            arn = formats.get(namespace, {}).get(kind)
            own = [variable for variable in re.findall(r"\$\{([A-Za-z0-9]+)\}", arn or "")
                   if variable not in KNOWN_VARIABLES]
            if acted.get(action) != [kind] or len(own) != 1:
                raise ValueError(f"{name}: its page authorizes {route['method']} {route['path']} as {action} on the "
                                 f"{kind}, which the Service Reference gives the types {acted.get(action)}, or whose "
                                 f"format {arn!r} has no one variable of its own")
            found[action] = {"action": action, "types": [kind],
                             "resources": [{"type": kind, "fill": {}, "fixed": {own[0]: source[kind]["id"]}}]}
    return found


def labelled_routed(name: str, action: str, routes: list[dict], located: list[dict[str, str]],
                    formats: dict[str, str], types: list[str] | None) -> dict:
    """The resources of an action of an endpoint whose page names no type its routes are authorized on: the
    Prometheus-compatible APIs of Amazon Managed Service for Prometheus, each of whose actions the Service Reference
    gives the workspace alone. Each route is on the one type the Service Reference gives the action (`types`), whose
    own variable names the collection a label of the route's path follows, which that label fills from the member the
    route locates it as (`located`): `/workspaces/{workspaceId}/api/v1/query` is on the workspace whose `WorkspaceId`
    is `workspaceId`, as `project_routed` reads a route's first label. An action given no or several types, a type
    whose format has not one variable of its own, or a route naming no one label after that collection fails the
    generation."""
    kind = types[0] if types and len(types) == 1 else None
    arn = formats.get(kind) if kind else None
    own = [variable for variable in re.findall(r"\$\{([A-Za-z0-9]+)\}", arn or "") if variable not in KNOWN_VARIABLES]
    if arn is None or len(own) != 1:
        raise ValueError(f"{name}: its routes are authorized as {action}, which the Service Reference gives the types "
                         f"{types}, not one whose format has one variable of its own")
    resources = []
    named = named_words(own[0])
    for route, members in zip(routes, located):
        segments = route["path"].split("/")
        fills = [member for at, segment in enumerate(segments)
                 if at and ROUTED_LABEL_RE.fullmatch(segment) and named == single(segments[at - 1]).split("_")
                 for member, where in members.items() if where == segment]
        if len(fills) != 1:
            raise ValueError(f"{name}: {route['method']} {route['path']} is authorized as {action} on the {kind}, and "
                             f"names no one label after the collection its {own[0]} names")
        resource = {"type": kind, "fill": {own[0]: fills[0]}}
        if resource not in resources:
            resources.append(resource)
    return {"action": action, "types": [kind], "resources": resources}


def project_variable(arn: str, project: str) -> str | None:
    """The variable a format has where the project type's format (`project`) has its own: `ProjectId` of
    `...:project/${ProjectId}/anthropic-agent/${AgentId}`, `ResourceId` of `...:project/${ResourceId}`; none for a
    format outside a project."""
    prefix = project[:project.index("${", project.index(":${Account}:") + len(":${Account}:"))]
    found = re.match(r"\$\{([A-Za-z0-9]+)\}(?:/|$)", arn[len(prefix):]) if arn.startswith(prefix) else None
    return found.group(1) if found else None


def named_words(variable: str) -> list[str]:
    """The words of a variable naming a resource by its ID: `memory`, `store` of `MemoryStoreId`."""
    return [word.lower() for word in re.findall(r"[A-Z][a-z0-9]*", variable.removesuffix("Id"))]


def project_routed(name: str, source: dict, action: str, route: dict, located: dict[str, str], several: bool,
                   formats: dict[str, str], types: list[str] | None) -> list[dict]:
    """The resources of a route of an endpoint whose page names the header a request names its project in, as an ID or
    the project's ARN, and the default project's ID it is on without one (`project`), and says what each operation is
    authorized on (`naming.on`): Claude Managed Agents' "An operation on a resource is authorized on that resource's
    ARN. The list operations are authorized on the project ARN, and the creates on project-arn/anthropic-type/*." Of
    the types the Service Reference gives the action (`types`) in a project, the route's is the one whose own variable
    names the collection the path's first label follows, which that label fills; for a create of no label, the one the
    path's last segment names, with its own variable `on.creates`; and for another route of no label, the action's one
    type when it has no variable of its own: a list's project (`on.lists`), a project's encryption configuration. The
    project fills the variable each format has where the project's has its own. A label fills its variable from the
    member the route locates it as (`located`); of one of an action's `several` routes, whose label each locates as a
    member of its own (Claude Managed Agents' tag routes, `agents_id`), the resources are read only where the request
    gives that member, so a request of one route is not checked on the type of another. A route no or several types
    are left for, or one of several that names no label, fails the generation."""
    on = source["naming"]["on"]
    lists = on["lists"]
    header = source["project"]["header"]
    member = header.replace("-", "_")
    segments = route["path"].removeprefix(source["endpoint"]["path"]).strip("/").split("/")
    labels = [at for at, segment in enumerate(segments) if ROUTED_LABEL_RE.fullmatch(segment)]
    verb = re.match(r"[A-Z][a-z]+", action.split(":", 1)[1]).group(0)
    inside = {kind: project_variable(formats[kind], formats[lists]) for kind in types or [] if kind in formats}
    own = {kind: [variable for variable in re.findall(r"\$\{([A-Za-z0-9]+)\}", formats[kind])
                  if variable not in KNOWN_VARIABLES and variable != project_of]
           for kind, project_of in inside.items() if project_of}

    def naming(segment: str) -> list[str]:
        return [kind for kind, variables in own.items()
                if len(variables) == 1 and named_words(variables[0]) == single(segment).split("_")]

    fill: dict[str, str] = {}
    fixed: dict[str, str] = {}
    given = [named for named, where in located.items() if labels and where == segments[labels[0]]]
    if several and len(given) != 1:
        raise ValueError(f"{name}: its page authorizes {route['method']} {route['path']} as {action}, one of its "
                         f"routes, which locates no label of its own")
    if labels:
        kinds = naming(segments[labels[0] - 1]) if labels[0] else []
        if len(kinds) == 1:
            fill = {own[kinds[0]][0]: given[0]}
    elif verb == "Create":
        kinds = naming(segments[-1])
        if len(kinds) == 1:
            fixed = {own[kinds[0]][0]: on["creates"]}
    else:
        kinds = [kind for kind, variables in own.items() if not variables and types == [kind]]
    if len(kinds) != 1:
        raise ValueError(f"{name}: its page authorizes {route['method']} {route['path']} as {action}, which the "
                         f"Service Reference gives the types {types}, {len(kinds)} of them in a project the route "
                         f"names, not one")
    kind = kinds[0]
    variable = inside[kind]
    alone = {given[0]: [None]} if several else {}
    return [
        {"type": kind, "fill": fill, "fixed": {variable: source["project"]["default"]["id"], **fixed},
         "when": {member: [None]}, **({"unless": alone} if alone else {})},
        {"type": kind, "fill": dict(sorted({variable: member, **fill}.items())), "arnOf": {member: lists},
         **({"fixed": fixed} if fixed else {}), "unless": dict(sorted({member: [None], **alone}.items()))},
    ]


def with_routed(entry: dict | None, routed: dict) -> dict:
    """An operation's entry with the resources a fetcher vendors for its action after its own, the routes'
    (`routed_operations`) or the dataset's (`dataset_operations`), where botocore models the operation too: the shared
    tagging actions Claude Managed Agents' tag routes are authorized as, whose rows each read only a member of their
    own route, or CloudWatch's PutMetricData sent to the OTLP endpoint. The two giving the action other types fails
    the generation."""
    if entry is None:
        return routed
    if entry["types"] != routed["types"]:
        raise ValueError(f"{routed['action']}: botocore's operation acts on {entry['types']}, the vendored source of "
                         f"its action on {routed['types']}")
    return {**entry, "resources": entry.get("resources", []) + routed["resources"]}


def with_rest_operations(upstream: dict[str, dict], documents: list[dict], given: dict[str, set[str]],
                         scopes: dict[str, str]) -> dict[str, dict]:
    """`upstream` with the operations of the models whose REST routes are read (`regen_rest_routes.model_names`), each given
    as its operation names and read under the namespace `scopes` gives it: an operation the reference lists gets the
    model among its clients, and one it lists for none of them is checked as the action of its own name, or the one the
    reference maps it to, with that action's resource types, when the reference has that action; one it does not have is
    left out, so `--verify` reports a vendored one as no longer listed. The reference lists the operations of one client
    of a namespace: OpenSearch Service's are the `es` client's alone, while the `opensearch` client's are named after
    `es` actions all the same."""
    mapped = action_mapping(documents)
    actions = {document["Name"]: {action["Name"].lower(): action for action in document.get("Actions", [])}
               for document in documents}
    found = dict(upstream)
    for client, names in sorted(given.items()):
        namespace = scopes[client]
        for name in sorted(names):
            operation = f"{namespace}:{name}"
            if operation in found:
                if client not in found[operation]["clients"]:
                    found[operation] = {**found[operation], "clients": sorted(found[operation]["clients"] + [client])}
                continue
            action_name = mapped.get(namespace, {}).get(name, operation).split(":", 1)[1]
            action = actions.get(namespace, {}).get(action_name.lower())
            if action is None:
                continue
            found[operation] = {
                "action": f"{namespace}:{action['Name']}",
                "types": [resource["Name"] for resource in action.get("Resources") or []],
                "clients": [client],
            }
    return found


@functools.cache
def dimension_source(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def example_bindings(namespace: str, formats: dict[str, str]) -> tuple[dict[str, str], set[str]]:
    """Fill ARN variables by matching the example policy ARN against the guide's example request."""
    source = DIMENSION_SOURCES.get(namespace)
    if source is None:
        return {}, set()
    example = dimension_source(source)["arnExample"]
    captured = [match.groupdict() for arn in set(formats.values())
                if (match := _format_pattern(arn).fullmatch(example["arn"]))]
    if len(captured) != 1:
        raise ValueError(f"{namespace}: the example ARN does not match exactly one published format")
    bindings = {}
    lower = set()
    for variable, value in captured[0].items():
        members = [(name, given) for name, given in example["request"].items()
                   if given == value or given.lower() == value]
        if len(members) != 1:
            raise ValueError(f"{namespace}: the example request does not fill {variable} unambiguously")
        name, given = members[0]
        bindings[variable] = name
        if given != value:
            lower.add(variable)
    return bindings, lower


def request_shape_at(model: dict, operation: str, path: list[str]) -> dict:
    """The botocore shape at a path in the operation's request, with '*' selecting a list element."""
    shapes = model["shapes"]
    shape = shapes[model["operations"][operation]["input"]["shape"]]
    for part in path:
        shape = shapes[shape["member"]["shape"] if part == "*" else shape["members"][part]["shape"]]
    return shape


def response_actions(documents: list[dict], namespaces: dict[str, list[str]], data: Path) -> dict:
    """By operation, each value its response selector takes, with the action the Service Reference authorizes for it and
    the condition key evaluated on each item: the guide's selector, checked against the model and the reference."""
    found = {}
    for document in documents:
        namespace = document["Name"]
        path = DIMENSION_SOURCES.get(namespace)
        if namespace not in namespaces or path is None:
            continue
        source = dimension_source(path)
        selection = source["discovery"]
        name, member, values = (selection[key] for key in ("operation", "member", "actions"))
        operations = {row["Name"]: row for row in document.get("Operations", [])}
        listed = {action["Name"]: f"{action['Service']}:{action['Name']}"
                  for action in operations[name]["AuthorizedActions"] if action["Service"] == namespace}
        actions = {action["Name"]: action.get("ActionConditionKeys") or [] for action in document["Actions"]}
        key = source["condition"]
        models = told_apart(load_models(data, set(namespaces[namespace])), name)
        if (not models or name in values or not set(values) <= listed.keys()
                or any(key not in actions.get(action, ()) for action in values)
                or any(set(request_shape_at(model, name, [member, "*"]).get("enum", [])) != set(values)
                       for model in models.values())):
            raise ValueError(f"{namespace}:{name}: the documented selector differs from the model or reference")
        found[f"{namespace}:{name}"] = {value: {"action": listed[value], "keys": [key]} for value in sorted(values)}
    return dict(sorted(found.items()))


def dimension_rules(namespaces: dict[str, list[str]], data: Path) -> tuple[dict, dict]:
    """Build request readers and dimension group memberships from the vendored AWS API pages."""
    groups, rules = {}, {}
    for namespace, path in DIMENSION_SOURCES.items():
        if namespace not in namespaces:
            continue
        source = dimension_source(path)
        dimensions, details = source["dimensions"], source["details"]
        groups[namespace] = dimensions["membersByGroup"]
        models = load_models(data, set(namespaces[namespace]))
        for name, rows in source["reads"].items():
            entries = []
            wanted = []
            for row in rows:
                place = row["at"]
                if row["type"] == "keys":
                    entries.append({"at": place, "keys": True})
                    wanted.append((place, "map"))
                else:
                    group, select = dimensions["group"], dimensions["select"]
                    entries.append({"at": place, "group": group, "select": select, "groups": namespace})
                    wanted.extend([([*place, group], "string"), ([*place, select, "*"], "string")])
            chosen = told_apart(models, name)
            if not chosen or any(request_shape_at(model, name, member)["type"] != kind
                                 for model in chosen.values() for member, kind in wanted):
                raise ValueError(f"{namespace}:{name}: the documented condition members differ from botocore")
            rules[f"{namespace}:{name}"] = {source["condition"]: entries}
        detail_groups = {name: {alias: names[0] for alias in names} for name, names in details["dimensions"].items()}
        name, group, select = (details[key] for key in ("operation", "group", "select"))
        chosen = told_apart(models, name)
        if not detail_groups or not chosen or any(
                request_shape_at(model, name, [group])["type"] != "string"
                or request_shape_at(model, name, [select, "*"])["type"] != "string" for model in chosen.values()):
            raise ValueError(f"{namespace}:{name}: the documented details selection differs from botocore")
        rules[f"{namespace}:{name}"] = {source["condition"]: [
            {"at": [], "group": group, "select": select, "aliases": detail_groups}]}
    return groups, dict(sorted(rules.items()))


# What the CloudWatch user guide says acts on an account's Dataset (`dataset_operations`), as its fetcher writes it.
DATASET_SOURCE = fetch_cloudwatch_dataset_events.OUTPUT


def dataset_events() -> dict:
    """What the CloudWatch user guide says acts on an account's Dataset, as `fetch_cloudwatch_dataset_events.py`
    vendors it."""
    return json.loads(DATASET_SOURCE.read_text(encoding="utf-8"))


def dataset_event_operations(source: dict | None = None) -> set[str]:
    """The operations whose events CloudTrail logs on a Dataset, by the namespace of the action the guide says sending
    metrics needs: those `dataset_operations` may give a row read for every request."""
    source = dataset_events() if source is None else source
    namespace = namespace_of(source["endpoint"]["action"])
    return {f"{namespace}:{event['event']}" for event in source["events"]
            if event["resourceType"].rsplit("::", 1)[-1].lower() == "dataset"}


def dataset_rows(namespaces: dict[str, list[str]], formats: dict[str, dict[str, str]], acted: dict[str, list[str]],
                 data: Path) -> dict[str, dict]:
    """`dataset_operations` for the file, of the operations of the namespace the guide's OTLP endpoint is authorized
    under that botocore models, and those the authorized-actions file checks as an action of their own: none when the
    file does not read that namespace."""
    events = dataset_events()
    namespace = namespace_of(events["endpoint"]["action"])
    if namespace not in namespaces:
        return {}
    modeled = {f"{namespace}:{name}" for model in load_models(data, set(namespaces[namespace])).values()
               for name in model.get("operations", {})}
    checked = {f"{scope}:{operation}": action for scope, mapped in json.loads(
        AUTHORIZED_ACTIONS.read_text(encoding="utf-8"))["authorizedActions"].items()
               for operation, action in mapped.items()}
    return dataset_operations(formats, acted, modeled, checked, events)


def dataset_operations(formats: dict[str, dict[str, str]], acted: dict[str, list[str]], modeled: set[str],
                       checked: dict[str, str], source: dict | None = None) -> dict[str, dict]:
    """The rows of each operation the CloudWatch user guide says acts on an account's Dataset, read after the ones
    botocore gives it (`with_routed`), by operation, each with its action and types. The guide's table of CloudWatch
    data events gives the data resource type CloudTrail logs each under: "PutMetricData (metrics sent through the
    OpenTelemetry Protocol (OTLP) endpoint)", QueryMetrics, GetSeries and GetLabels on `AWS::CloudWatch::Dataset`, the
    classic PutMetricData on `AWS::CloudWatch::Metric`. An event on a resource type the action it is checked as
    (`checked`, the authorized-actions file's, its own name otherwise) acts on, by its name (`dataset`), is checked on
    that type's resource the guide says is the only one ("The default dataset is the only supported dataset"), its one
    variable read from the format the guide gives its ARN against the type's (`dataset/default`) and the guide's example
    event of metrics sent through the OTLP endpoint checked to record that resource. An event sent through the OTLP
    endpoint is read only for a request of the path the guide gives that endpoint (`route`), so the classic
    PutMetricData, a request of another path, is checked as it is otherwise. An event whose type the action acts on none
    of (the classic ones on a Metric, a type the reference does not give) is left as it is, as is one neither botocore
    models (`modeled`) nor the authorized-actions file names (the profile operations, which no table serves); a type
    whose format has other than one variable of its own, a dataset the formats do not agree on, or an event sent through
    another endpoint than the one the guide gives fails the generation."""
    source = dataset_events() if source is None else source
    endpoint = source["endpoint"]
    namespace = namespace_of(endpoint["action"])
    found = {}
    for event in source["events"]:
        operation = f"{namespace}:{event['event']}"
        action = checked.get(operation, operation)
        kind = event["resourceType"].rsplit("::", 1)[-1].lower()
        if kind not in acted.get(action, []) or (operation not in modeled and operation not in checked):
            continue
        arn_format = formats.get(namespace, {}).get(kind, "")
        own = [variable for variable in VARIABLE_RE.findall(arn_format) if variable not in KNOWN_VARIABLES]
        if len(own) != 1:
            raise ValueError(f"{operation}: the CloudWatch user guide logs it on {event['resourceType']}, whose type "
                             f"{kind!r} has the format {arn_format!r}, not one variable of its own")
        # The guide's format with its placeholders left empty, which the type's format reads as any partition, Region
        # and account.
        read = _format_pattern(arn_format).fullmatch(re.sub(r"\{[a-z-]+}", "", source["dataset"]["arnFormat"]))
        recorded = [_format_pattern(arn_format).fullmatch(resource["ARN"])
                    for resource in source["example"]["resources"] if resource["type"] == event["resourceType"]]
        if read is None or read.group(own[0]) != source["dataset"]["id"] or len(recorded) != 1 \
                or recorded[0] is None or recorded[0].group(own[0]) != source["dataset"]["id"]:
            raise ValueError(f"{operation}: the CloudWatch user guide's dataset {source['dataset']['id']!r}, the "
                             f"format it gives its ARN, {source['dataset']['arnFormat']!r}, and its example event "
                             f"do not agree on one {kind} of the format {arn_format!r}")
        row = {"type": kind, "fill": {}, "fixed": {own[0]: source["dataset"]["id"]}}
        if "through" in event:
            if event["sent"] != endpoint["sent"] or endpoint["action"] != action:
                raise ValueError(f"{operation}: the CloudWatch user guide logs {event['sent']} sent through the "
                                 f"{event['through']} on {event['resourceType']}, which is not the endpoint it gives "
                                 f"sending {endpoint['sent']}, as {endpoint['action']}")
            row["route"] = endpoint["path"]
        rows = found.setdefault(operation, {"action": action, "types": acted[action], "resources": []})["resources"]
        if row not in rows:
            rows.append(row)
    return found


def with_dataset_operations(upstream: dict[str, dict], dataset: dict[str, dict]) -> dict[str, dict]:
    """`upstream` with `dataset`, the rows `dataset_rows` gives against the reference as it is now, for each operation
    the reference lists under no name of its own (QueryMetrics, GetSeries and GetLabels, which no SDK sends): checked
    as the action the authorized-actions file gives it, with the resource types the reference gives that action now, so
    `--verify` reports a type AWS no longer gives it, and one whose action no longer acts on a Dataset as no longer
    listed. An operation the reference lists keeps what it gives."""
    return {**{operation: {"action": entry["action"], "types": entry["types"], "clients": []}
               for operation, entry in dataset.items()}, **upstream}


def build(documents: list[dict], provenance: str, data: Path, botocore: str) -> dict:
    scopes = rest_scopes(data)
    upstream = with_rest_operations(checked_actions(documents), documents, rest_operations(data, scopes, NAMESPACES),
                                    scopes)
    covered = {operation: value for operation, value in upstream.items() if reads(operation)}
    _check_overrides(covered)
    read_namespaces = set(NAMESPACES)
    namespaces = {namespace: sorted({client for operation, value in covered.items()
                                     if namespace_of(operation) == namespace for client in value["clients"]})
                  for namespace in sorted(read_namespaces)}
    formats = arn_formats(documents, read_namespaces)
    minted = minted_types(formats, namespaces, data)
    suffixes = minted_suffixes(formats, namespaces, data)
    authorized = authorized_by(documents)
    check_forwarded(authorized)
    check_authorized_against(documents, covered)
    forwarded = forwarded_actions(documents)
    sources = load_statement_sources()
    role_sources = load_role_statement_sources()
    statement_types = statement_actions(documents, sources, role_sources)
    routed, path_formats = namespace_routed(covered, formats, namespaces, data)
    # The actions a namespace's vendored permissions may name, with their resource types.
    permission_actions = {document["Name"]: {f"{document['Name']}:{action['Name']}":
                                             [resource["Name"] for resource in action.get("Resources") or []]
                                             for action in document.get("Actions", [])}
                          for document in documents}
    operations = {}
    prefixes = type_id_prefixes(namespaces, formats, {operation: value["types"] or []
                                                      for operation, value in covered.items()}, data)
    for operation, value in sorted(covered.items()):
        models = told_apart(load_models(data, set(namespaces[namespace_of(operation)])), operation.split(":", 1)[1])
        if namespace_of(operation) in PERMISSION_SOURCES and namespace_of(operation) in permission_actions \
                or documented_clauses(models, operation.split(":", 1)[1]) \
                or member_named_actions(models, operation, authorized.get(operation, set())):
            value = {**value, "actions": permission_actions.get(namespace_of(operation), {}),
                     "authorized": sorted(authorized.get(operation, set()))}
        operations[operation] = with_read_apis(entry_for(
            operation, value, {**formats.get(namespace_of(operation), {}), **path_formats.get(namespace_of(operation), {})},
            models, prefixes[namespace_of(operation)], forwarded, routed.get(operation)), operation, models)
    acted = {f"{document['Name']}:{action['Name']}": [resource["Name"] for resource in action.get("Resources") or []]
             for document in documents for action in document.get("Actions", [])}
    endpoints = routed_operations(formats, acted, set(namespaces))
    operations = dict(sorted({**operations, **{action: with_routed(operations.get(action), entry)
                                               for action, entry in endpoints.items()}}.items()))
    dataset = dataset_rows(namespaces, formats, acted, data)
    operations = dict(sorted({**operations, **{operation: with_routed(operations.get(operation), entry)
                                               for operation, entry in dataset.items()}}.items()))
    granted = granted_in_its_account(operations)
    operations = {operation: with_in_its_account(entry, granted) for operation, entry in operations.items()}
    unqualified = unqualified_types(formats, operations, namespaces, data)
    alternates = alternate_formats(formats)
    listed_actions = policy_actions(documents, read_namespaces)
    keys = resource_keys(documents, data, namespaces)
    tag_keys = resource_tag_keys(documents, formats)
    points = access_points(formats, operations, data, namespaces)
    regions = multi_region_access_points(formats, operations, data, namespaces, points)
    response = response_actions(documents, namespaces, data)
    dimension_groups, condition_values = dimension_rules(namespaces, data)
    return {
        "_source": {
            "generator": "tools/aws/regen_iam_request_resources.py",
            "reference": provenance,
            "botocore": botocore,
            "retrieved": datetime.now(timezone.utc).strftime("%Y-%m-%d"),
            "note": "make iam-request-resources-check re-derives every operation's resources from botocore; "
                    "make iam-request-resources-verify checks every action, type and format against AWS.",
        },
        "namespaces": namespaces,
        "notCovered": dict(sorted(NOT_COVERED.items())),
        "otherNamespaces": sorted(namespace for namespace in _with_resource_types(documents)
                                  if namespace not in NAMESPACES and namespace not in NOT_COVERED),
        "arnFormats": formats,
        "pathFormats": path_formats,
        "policyActions": listed_actions,
        "policyConditionKeys": policy_condition_keys(documents, read_namespaces),
        "resourceTagKeys": tag_keys,
        "identityPolicyTagKeys": identity_policy_tag_keys(tag_keys),
        "tagKeyFormats": tag_key_formats(formats),
        "containerTagKeys": container_tag_keys(documents, formats),
        "containerKeys": container_keys(documents, formats),
        "resourceKeys": keys,
        "recordShapes": record_shapes(formats, data, namespaces, keys),
        "dryRuns": dry_runs(operations, namespaces, data),
        "madeResourceKeys": made_resource_keys(documents, data, namespaces, keys, operations),
        "inheritedKeys": inherited_keys(documents, operations),
        "inheritedAs": inherited_as(documents, operations),
        "routes": inference_routes(formats, operations, data, namespaces),
        "accessPoints": points,
        "multiRegionAccessPoints": regions,
        "recordForwarded": record_forwarded(documents, operations, namespaces, data, points),
        "unqualified": unqualified,
        "mintedIds": minted,
        "mintedSuffixes": suffixes,
        "integerVariables": integer_variables(operations, namespaces, data),
        "withoutLeadingSlash": without_leading_slash(operations, namespaces, data, formats),
        "lowercasedVariables": lowercased_variables(operations, namespaces, data, formats),
        "headerArns": header_arns(operations, namespaces, data),
        "keyResources": key_resources(operations, namespaces, data, formats),
        "alternateFormats": alternates,
        "narrowerFormats": narrower_formats(formats, path_formats, alternates),
        "suffixedFormats": suffixed_formats(namespaces, data, formats, listed_actions),
        "tagParents": tag_parents(formats, path_formats),
        "forwardedActions": forwarded,
        "statementActions": statement_types,
        "statements": statements_for(sources, statement_types, formats),
        "roleStatements": role_statements_for(role_sources, statement_types, formats),
        "responseActions": response,
        "conditionValueGroups": dimension_groups,
        "conditionValues": condition_values,
        "operations": operations,
        "unreadActions": unread_actions(documents, operations, *unread_tables(), response=response),
    }


# RECORD_FORWARDED_SOURCES: namespaces whose requests have their service ask, as the caller, for what the record of the
# resource they act on holds, each with the vendored pages saying so, read by `record_forwarded`: S3 Object Lambda's
# (tools/aws/fetch_s3_object_lambda.py).
RECORD_FORWARDED_SOURCES = {"s3-object-lambda": fetch_s3_object_lambda.OUTPUT}
RECORD_FORWARDED_FETCHERS = {"s3-object-lambda": fetch_s3_object_lambda}


def output_members(model: dict, shape: str, path: str = "", seen: tuple[str, ...] = ()) -> Iterator[tuple[str, dict]]:
    """Each member of the shape, at any depth, with its path (`Configuration.TransformationConfigurations[].Actions`)
    and its shape, a list's element after `[]`."""
    node = model["shapes"][shape]
    if shape in seen:
        return
    if node.get("type") == "list":
        element = node["member"]["shape"]
        yield path + "[]", model["shapes"][element]
        yield from output_members(model, element, path + "[]", seen + (shape,))
    elif node.get("type") == "structure":
        for name, member in node.get("members", {}).items():
            at = f"{path}.{name}" if path else name
            yield at, model["shapes"][member["shape"]]
            if model["shapes"][member["shape"]].get("type") in ("structure", "list"):
                yield from output_members(model, member["shape"], at, seen + (shape,))


def record_forwarded(documents: list[dict], operations: dict[str, dict], namespaces: dict[str, list[str]],
                     data: Path, points: dict[str, dict]) -> dict[str, dict]:
    """What a request of a namespace in `RECORD_FORWARDED_SOURCES` has its service ask, as the caller, for what the
    record of the one type the namespace's actions act on (`of`) holds, by operation. The vendored security page says
    "When you make a request to an Object Lambda Access Point, S3 either invokes Lambda on your behalf, or it delegates
    the request to the supporting access point, depending upon the S3 Object Lambda configuration", and the policies
    page grants each of those requests in a statement conditioned on `aws:CalledVia` naming one service, the
    namespace's (`calledVia`). A request made to one is an operation of the namespace whose own, of the service its
    requests are delegated to, may be made through an access point (`points`, the table's `accessPoints`): the use
    page says "Making requests through Amazon S3 Object Lambda Access Points works the same as making requests through
    other access points", and S3's WriteGetObjectResponse, the function's answer, is made to none.
    The record is the output of the one operation the Service Reference authorizes as an
    action on that type whose botocore output has, for each such statement, one member whose pattern the statement's
    resource matches
    (`record`, `<client>:<operation>`: S3 Control's GetAccessPointConfigurationForObjectLambda, its
    `Configuration.SupportingAccessPoint` and each transformation's `ContentTransformation.AwsLambda.FunctionArn`). A
    statement on a resource of the service the operations are requests of names what the request is delegated through
    (`delegated`, the operation's own request on it); one on another service's resource names actions the service asks
    on it (`forwarded`: each action, the one type the reference gives it and the member), only for the operations the
    list of enum values in the same element of the record names, all of them operations of the namespace (`for`: a
    transformation's `Actions`), the request being delegated for any other. A statement conditioned on another
    service than the others, a resource no member or several match, an action the reference does not list or of
    another namespace than its resource's, and a forwarded member with no one such list fail rather than dropping a
    request."""
    by_name = {document["Name"]: document for document in documents}
    listed = {(sdk["Name"], operation["Name"]): {f"{action['Service']}:{action['Name']}"
                                                 for action in operation.get("AuthorizedActions") or []}
              for document in documents for operation in document.get("Operations", [])
              for sdk in operation.get("SDK") or []}
    acts = {f"{document['Name']}:{action['Name']}": [resource["Name"] for resource in action.get("Resources") or []]
            for document in documents for action in document.get("Actions", [])}
    found = {}
    for namespace, source in sorted(RECORD_FORWARDED_SOURCES.items()):
        own = sorted(operation for operation in operations if namespace_of(operation) == namespace)
        if namespace not in by_name or not own:
            continue
        vendored = json.loads(source.read_text(encoding="utf-8"))
        services = {tuple(statement["calledVia"]) for statement in vendored["calledVia"]}
        if not vendored.get("delegation") or len(services) != 1 or len(next(iter(services))) != 1:
            raise ValueError(f"{source} gives no sentence on what {namespace}'s requests ask as the caller, or its "
                             f"statements condition aws:CalledVia on {sorted(services)}, not one service")
        called_via = next(iter(services))[0]
        kinds = {kind for action in by_name[namespace]["Actions"] for kind in acts[f"{namespace}:{action['Name']}"]}
        if len(kinds) != 1:
            raise ValueError(f"{namespace}'s actions act on {sorted(kinds)}, not one type whose record holds what "
                             f"its requests ask for")
        of = next(iter(kinds))
        clients = set(namespaces.get(namespace, []))
        prefixes = {model["metadata"]["endpointPrefix"] for model in load_models(data, clients).values()}
        records = []
        for (client, name), actions in sorted(listed.items()):
            if not actions or any(acts.get(action) != [of] for action in actions):
                continue
            model = load_models(data, {client}).get(client)
            output = ((model or {}).get("operations", {}).get(name) or {}).get("output")
            if output is None:
                continue
            members = list(output_members(model, output["shape"]))
            matched = [[path for path, shape in members if shape.get("type") == "string" and shape.get("pattern")
                        and re.fullmatch(shape["pattern"], statement["resource"])]
                       for statement in vendored["calledVia"]]
            if all(len(paths) == 1 for paths in matched):
                records.append((f"{client}:{name}", members, [paths[0] for paths in matched]))
        if len(records) != 1:
            raise ValueError(f"{[record for record, _, _ in records]} are the operations authorized on {of} whose "
                             f"output holds one member for each resource {source} names, not one")
        record, members, held = records[0]
        delegating = {statement["resource"].split(":")[2] for statement in vendored["calledVia"]} & prefixes
        if len(delegating) != 1:
            raise ValueError(f"{source} delegates {namespace}'s requests to {sorted(delegating)}, not one service")
        through = {f"{namespace}:{operation.split(':', 1)[1]}"
                   for operation in points.get(next(iter(delegating)), {}).get("operations", {})}
        own = [operation for operation in own if operation in through]
        delegated, uses = None, []
        for statement, member in zip(vendored["calledVia"], held):
            service = statement["resource"].split(":")[2]
            if service in prefixes:
                if any(namespace_of(action) != service for action in statement["actions"]) or delegated:
                    raise ValueError(f"{source} delegates through {statement['resource']} with "
                                     f"{statement['actions']}, not one statement of its own service's actions")
                delegated = member
                continue
            within = member.rsplit("[]", 1)[0] + "[]" if "[]" in member else None
            lists = [path for path, shape in members if within and path.startswith(within + ".")
                     and path.endswith("[]") and shape.get("enum")
                     and {f"{namespace}:{value}" for value in shape["enum"]} <= set(own)]
            if len(lists) != 1:
                raise ValueError(f"{record}'s {member} is in no one list of {namespace}'s operations naming those it "
                                 f"is used for: {lists}")
            for action in statement["actions"]:
                if namespace_of(action) != service or len(acts.get(action, [])) != 1:
                    raise ValueError(f"{source} has {namespace}'s service ask {action} on {statement['resource']}, "
                                     f"no action the Service Reference lists on one type of that service")
                enum = members[[path for path, _ in members].index(lists[0])][1]["enum"]
                uses.append(({f"{namespace}:{value}" for value in enum},
                             {"action": action, "type": acts[action][0], "member": member,
                              "for": lists[0].removesuffix("[]")}))
        for operation in own:
            entry = {"of": of, "record": record, "calledVia": called_via}
            applying = [use for named, use in uses if operation in named]
            if applying:
                entry["forwarded"] = applying
            if delegated:
                entry["delegated"] = delegated
            found[operation] = entry
    return found


def integer_variables(operations: dict[str, dict], namespaces: dict[str, list[str]],
                      data: Path) -> dict[str, dict[str, list[str]]]:
    """ARN variables filled by integer shapes, also normalized when a request supplies the whole ARN."""
    found: dict[str, dict[str, set[str]]] = {}
    loaded: dict[str, dict[str, dict]] = {}
    for operation, entry in operations.items():
        if not any(resource.get("fill") for resource in entry["resources"]):
            continue
        namespace, name = operation.split(":", 1)
        if namespace not in loaded:
            loaded[namespace] = load_models(data, set(namespaces[namespace]))
        members = integer_members(loaded[namespace], name)
        labels = integer_labels(loaded[namespace], name)
        for resource in entry["resources"]:
            for variable, member in resource.get("fill", {}).items():
                if members.get(variable) == member or member in labels:
                    types = found.setdefault(namespace, {})
                    types.setdefault(resource["type"], set()).add(variable)
    result = {}
    for namespace, types in sorted(found.items()):
        result[namespace] = {kind: sorted(variables) for kind, variables in sorted(types.items())}
    return result


# The wording botocore gives a member whose value a service stores in lower case.
LOWERCASED_RE = re.compile(r"\bstored as a lowercase string\b")

# An ARN a member's botocore documentation gives as an example.
EXAMPLE_ARN_RE = re.compile(r"\barn:[^\s\"'<>,;()]+")


def without_leading_slash(operations: dict[str, dict], namespaces: dict[str, list[str]], data: Path,
                          formats: dict[str, dict[str, str]]) -> dict[str, dict[str, list[str]]]:
    """The ARN variables of each type a member fills without one leading `/`: those whose member's botocore
    documentation gives an example ARN of the type, its variable holding an id the documentation lists with one
    leading `/` more. SSM's `UpdateServiceSetting` documents `SettingId` with the example
    `arn:aws:ssm:us-east-1:111122223333:servicesetting/ssm/parameter-store/high-throughput-enabled` and lists the id
    `/ssm/parameter-store/high-throughput-enabled`, so `/ssm/x` fills `servicesetting/${ResourceId}` as `ssm/x`."""
    found: dict[str, dict[str, set[str]]] = {}
    loaded: dict[str, dict[str, dict]] = {}
    for operation, entry in operations.items():
        namespace, name = operation.split(":", 1)
        for resource in entry["resources"]:
            arn = formats.get(namespace, {}).get(resource.get("type", ""))
            for variable, member in resource.get("fill", {}).items():
                if arn is None or variable in KNOWN_VARIABLES or not re.fullmatch(r"\w+", member):
                    continue
                if namespace not in loaded:
                    loaded[namespace] = load_models(data, set(namespaces[namespace]))
                if _slashed(_member_documentation(loaded[namespace], name, member) or "", arn, variable):
                    found.setdefault(namespace, {}).setdefault(resource["type"], set()).add(variable)
    return {namespace: {kind: sorted(variables) for kind, variables in sorted(types.items())}
            for namespace, types in sorted(found.items())}


# The wording botocore gives an ARN member a header of the request's raw message stands in for, the member winning:
# SES's SendRawEmail `SourceArn`, "Instead of using this parameter, you can use the X-header X-SES-SOURCE-ARN in the
# raw message of the email. If you use both the SourceArn parameter and the corresponding X-header, Amazon SES uses
# the value of the SourceArn parameter."
HEADER_ARN_RE = re.compile(r"\bInstead of using this parameter, you can use the X-header (?P<header>[A-Za-z0-9-]+) "
                           r"in the raw message of the email\. If you use both the (?P<member>\w+) parameter and the "
                           r"corresponding X-header, Amazon SES uses the value of the (?P=member) parameter\.")
# The wording botocore gives an ARN member several headers of the request's raw message stand in for, the member
# overriding them: SES v2's SendEmail `FromEmailAddressIdentityArn`, "For Raw emails, the FromEmailAddressIdentityArn
# value overrides the X-SES-SOURCE-ARN and X-SES-FROM-ARN headers specified in raw email message content."
HEADERS_OVERRIDDEN_RE = re.compile(r"\bFor Raw emails, the (?P<member>\w+) value overrides the (?P<headers>[A-Za-z0-9-]+"
                                   r"(?:, [A-Za-z0-9-]+)*,? and [A-Za-z0-9-]+) headers specified in raw email message "
                                   r"content\.")
# The wording botocore gives the blob holding the raw message those headers are in: v1 SendRawEmail's
# `RawMessage.Data`, "you can include X-headers in the raw message", and v2 SendEmail's `Content.Raw.Data`, "The raw
# email message".
RAW_MESSAGE_RE = re.compile(r"\b[Tt]he raw (?:email )?message\b")


def _raw_message_members(models: dict[str, dict], operation: str) -> list[str]:
    """The paths of the operation's request, two levels down at most, of the blobs whose botocore documentation names
    them the raw message (`RAW_MESSAGE_RE`)."""
    found: list[str] = []

    def walk(shapes: dict, shape_name: str, prefix: str, depth: int) -> None:
        for name, held in shapes[shape_name].get("members", {}).items():
            text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", held.get("documentation") or ""))
            if shapes[held["shape"]].get("type") == "blob":
                if RAW_MESSAGE_RE.search(text) and prefix + name not in found:
                    found.append(prefix + name)
            elif depth < 2 and shapes[held["shape"]].get("type") == "structure":
                walk(shapes, held["shape"], f"{prefix}{name}.", depth + 1)

    for model in models.values():
        spec = model["operations"].get(operation)
        if spec and "input" in spec:
            walk(model["shapes"], spec["input"]["shape"], "", 0)
    return found


def header_arns(operations: dict[str, dict], namespaces: dict[str, list[str]],
                data: Path) -> dict[str, list[dict[str, str]]]:
    """By operation, each top-level member an ARN is read from that a header of the request's raw message stands in
    for when the request leaves the member out, as the member's botocore documentation says (`HEADER_ARN_RE`, or
    several headers `HEADERS_OVERRIDDEN_RE`): the member, the header, and the member holding the raw message, the blob
    whose documentation names it so (`RAW_MESSAGE_RE`). SES's SendRawEmail reads `X-SES-SOURCE-ARN` for `SourceArn`,
    `X-SES-FROM-ARN` for `FromArn` and `X-SES-RETURN-PATH-ARN` for `ReturnPathArn`, from `RawMessage.Data`; v2's
    SendEmail reads `X-SES-SOURCE-ARN` and `X-SES-FROM-ARN` for `FromEmailAddressIdentityArn`, from `Content.Raw.Data`.
    An operation whose request holds no such blob, or several, fails the generation: the header could not be read."""
    found: dict[str, list[dict[str, str]]] = {}
    loaded: dict[str, dict[str, dict]] = {}
    for operation, entry in sorted(operations.items()):
        namespace, name = operation.split(":", 1)
        for member in [resource["arn"] for resource in entry["resources"]
                       if re.fullmatch(r"\w+", resource.get("arn", ""))]:
            if namespace not in loaded:
                loaded[namespace] = load_models(data, set(namespaces[namespace]))
            text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", _member_documentation(
                loaded[namespace], name, member) or ""))
            headers = [match.group("header") for match in HEADER_ARN_RE.finditer(text)
                       if match.group("member") == member]
            headers += [header for match in HEADERS_OVERRIDDEN_RE.finditer(text) if match.group("member") == member
                        for header in re.split(r",? and |, ", match.group("headers"))]
            if not headers:
                continue
            raw = _raw_message_members(loaded[namespace], name)
            if len(raw) != 1:
                raise ValueError(f"{operation}'s {member} stands for the headers {headers} of a raw message, which "
                                 f"{len(raw)} members of its request hold, not one")
            for header in headers:
                spec = {"member": member, "header": header, "in": raw[0]}
                if spec not in found.setdefault(operation, []):
                    found[operation].append(spec)
    return found


# The wording botocore gives an ARN member naming the identity whose sending authorization policy covers an address
# another member of the request carries, or a line of its raw message: SES's SendEmail `SourceArn`, "the ARN of the
# identity that is associated with the sending authorization policy that permits you to send for the email address
# specified in the Source parameter", its `ReturnPathArn`, "... that permits you to use the email address specified in
# the ReturnPath parameter", and SendRawEmail's `FromArn`, "... that permits you to specify a particular "From" address
# in the header of the raw email".
ADDRESS_MEMBER_RE = re.compile(r"\bpermits you to (?:send for|use) the email address specified in the "
                               r"(?P<member>\w+) parameter\.")
ADDRESS_HEADER_RE = re.compile(r"\bpermits you to specify a particular \"(?P<header>[A-Za-z0-9-]+)\" address in "
                               r"the header of the raw email\.")
# The vendored sources naming a resource by the value of a condition key a request carries (`identity`), each in the
# botocore model of its own SDK client (`MODEL`): the AWS emulator checks an SES v1 send on
# `identity_arn(region, &send.from_address)`, the identity of its `ses:FromAddress`, and the SES developer guide has a
# policy on the email-sending actions restrict "the identities that a user is allowed to send from" by naming them,
# the identity of a v2 SendEmail's `FromEmailAddress`, which that key is read from, where a measurement on AWS refuses
# each v2 SendEmail naming no identity ARN on an identity.
KEY_RESOURCE_SOURCES = (fetch_ses_sending_conditions, fetch_ses_address_conditions)


def key_resources(operations: dict[str, dict], namespaces: dict[str, list[str]], data: Path,
                  formats: dict[str, dict[str, str]]) -> dict[str, list[dict]]:
    """By operation, the resources a vendored source names by the value of a condition key its request carries
    (`KEY_RESOURCE_SOURCES`): the type, the one variable of its format the value fills, the key, the API the source
    reads the key for, and the ARN members of the request naming the resource the value is covered by instead, each
    with the place of the value it covers: those whose botocore documentation names a member the source reads the key
    from (`ADDRESS_MEMBER_RE`), covering the value read from that member or the header lines standing in for it, or a
    line of the raw message it reads it from (`ADDRESS_HEADER_RE`), covering the value only where it is read from that
    line (`^<line>`), the request carrying none of the key's members. SES's v1 sends are checked on the identity of
    their From address, `identity/<ses:FromAddress>`, unless they name a `SourceArn`, "for the email address specified
    in the Source parameter", or, SendRawEmail naming no Source, a `FromArn`, "a particular "From" address in the
    header of the raw email"; their `ReturnPathArn` covers the ReturnPath, which gives no From address. A v2 SendEmail
    is checked on the identity of its `FromEmailAddress` unless it names a `FromEmailAddressIdentityArn`, "the email
    address specified in the FromEmailAddress parameter". A source reads the key in its own client's model: its entries
    of another client's requests are not its. The reader takes an ARN member's X-header as the member
    (`headerArns`). A send a vendored source says is checked alike with one of those on what its request uses is checked
    so too (`alike_key_resources`)."""
    found: dict[str, list[dict]] = {}
    read_from: dict[tuple[str, str, str], set[str]] = {}
    for source in KEY_RESOURCE_SOURCES:
        document = json.loads(source.OUTPUT.read_text(encoding="utf-8"))
        named = document["identity"]
        namespace = named["key"].split(":", 1)[0]
        arn = formats.get(namespace, {}).get(named["type"])
        variables = [] if arn is None else [variable for variable in re.findall(r"\$\{(\w+)\}", arn)
                                            if variable not in KNOWN_VARIABLES]
        if len(variables) != 1:
            raise ValueError(f"{source.__name__} names a {namespace} {named['type']} by {named['key']}, a type whose "
                             f"format has {len(variables)} variables of its own, not one")
        model = load_service_model(data, source.MODEL)
        api = f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}"
        client = Path(source.MODEL).parts[0]
        read = next((entry["request"] for entry in document["keys"]
                     if entry["key"] == named["key"] and entry.get("client", client) == client), None)
        if read is None:
            raise ValueError(f"{source.__name__} names a resource by {named['key']}, which it reads from no request")
        models = load_models(data, set(namespaces.get(namespace, [])))
        for name, given in sorted(read.items()):
            operation = f"{namespace}:{name}"
            if operation not in operations:
                raise ValueError(f"{source.__name__} reads {named['key']} for {operation}, which the file reads not")
            members = {path.split(".", 1)[0] for path in given.get("paths", [])}
            headers = set(given.get("headers", {}).get("names", []))
            read_from[(operation, api, named["key"])] = members
            found.setdefault(operation, []).append({"type": named["type"], "variable": variables[0],
                                                    "key": named["key"],
                                                    "unless": _covering(operations, models, operation, members,
                                                                        headers),
                                                    "apis": [api]})
    alike_key_resources(found, read_from, operations, namespaces, data)
    return with_key_defaults(dict(sorted(found.items())), operations, data, formats)


def _covering(operations: dict[str, dict], models: dict[str, dict], operation: str, members: set[str],
              headers: set[str]) -> list[dict]:
    """The ARN members of the operation's request naming the resource a key's value names instead, each with the place
    of the value it covers (`key_resources`): those whose botocore documentation names one of `members`, the members
    the key is read from (`ADDRESS_MEMBER_RE`), or one of `headers`, the raw message's lines it is read from where they
    stand in for them (`ADDRESS_HEADER_RE`, `^<line>`)."""
    name = operation.split(":", 1)[1]
    unless = set()
    for resource in operations[operation]["resources"]:
        member = resource.get("arn", "")
        if not re.fullmatch(r"\w+", member):
            continue
        text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", _member_documentation(models, name, member) or ""))
        unless.update((member, match.group("member")) for match in ADDRESS_MEMBER_RE.finditer(text)
                      if match.group("member") in members)
        unless.update((member, "^" + match.group("header")) for match in ADDRESS_HEADER_RE.finditer(text)
                      if match.group("header") in headers)
    return [{"member": member, "covers": covers} for member, covers in sorted(unless)]


def _described(member: dict) -> tuple[str, str]:
    """A request member's shape and the text of its botocore documentation, markup and runs of space aside."""
    text = re.sub(r"<[^>]+>", " ", member.get("documentation", ""))
    return member.get("shape", ""), re.sub(r"\s+", " ", text).strip()


# The vendored sentences naming sends each checked alike on what its request uses, with the resource types they name:
# the SES developer guide's page on configuration overrides, "Permission to send the email, such as ses:SendEmail or
# ses:SendBulkEmail on the identity and configuration set that the request uses."
ALIKE_SOURCES = (fetch_ses_override_permissions,)


def alike_key_resources(found: dict[str, list[dict]], read_from: dict[tuple[str, str, str], set[str]],
                        operations: dict[str, dict], namespaces: dict[str, list[str]], data: Path) -> None:
    """Gives each operation authorized as an action a vendored source says is checked alike with others on what its
    request uses (`ALIKE_SOURCES`: the actions and the resource types the source names), for each API another of those
    actions' operations is checked on a resource of such a type a key's value names in (`key_resources`), where it is
    checked on none of that type for the API, that resource: the same type, variable and key, the key read as that
    operation reads it (`readAs`), and the ARN members of its own request naming the resource instead (`_covering`).
    Its request has to carry each member the key is read from in the other's, with the same shape and documentation
    (`_described`), so the key holds the same thing of both: SES's v2 SendBulkEmail is checked on the identity of its FromEmailAddress,
    "The email address to use as the "From" address for the email", unless it names a FromEmailAddressIdentityArn,
    as its v2 SendEmail is. An operation of no such API's model is not given one there."""
    for source in ALIKE_SOURCES:
        document = json.loads(source.OUTPUT.read_text(encoding="utf-8"))
        for requirement in document["requirements"]:
            given = [(operation, spec) for operation, specs in sorted(found.items()) for spec in specs
                     if operations[operation]["action"] in requirement["own"] and spec["type"] in requirement["on"]]
            for operation in sorted(name for name, entry in operations.items()
                                    if entry["action"] in requirement["own"]):
                namespace, name = operation.split(":", 1)
                models = load_models(data, set(namespaces.get(namespace, [])))
                for other, spec in given:
                    if operations[other]["action"] == operations[operation]["action"]:
                        continue
                    for api in spec["apis"]:
                        model = next((model for model in models.values() if
                                      f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}" == api),
                                     None)
                        own = _request_members(model, operation)
                        if not own or any(each["type"] == spec["type"] and api in each["apis"]
                                          for each in found.get(operation, [])):
                            continue
                        theirs = _request_members(model, other)
                        members = read_from[(other, api, spec["key"])]
                        unlike = sorted(member for member in members
                                        if member not in own or _described(own[member]) != _described(theirs[member]))
                        if unlike:
                            raise ValueError(f"{source.__name__} says {operations[operation]['action']} is checked "
                                             f"alike with {operations[other]['action']} on the {spec['type']} its "
                                             f"request uses, but its {api} request carries no {', '.join(unlike)} "
                                             f"as {other}'s does")
                        found.setdefault(operation, []).append({
                            "type": spec["type"], "variable": spec["variable"], "key": spec["key"], "readAs": other,
                            "unless": _covering(operations, models, operation, members, set()), "apis": [api]})


# The vendored sources naming what a request's sending identity uses by default where the request leaves a member out
# (`defaults`): the SES developer guide's transactional email page, whose v2 SendEmail "omits ConfigurationSetName, so
# SES uses the sending identity's default configuration set", which its policy lists "because SES checks permission
# for it on every send"; and where the source says that default applies to all that is sent from the identity
# (`applied`: the configuration sets page, "A default configuration set automatically applies its rules to all messages
# that you send from the email identity associated with that configuration set"), every send checked on the identity
# a key's value names (`KEY_RESOURCE_SOURCES`), the actions of Mail Manager's role among them ("allow ses:SendEmail and
# ses:SendRawEmail for the sending identity. Include the configuration-set resource when the sending identity uses a
# default configuration set").
DEFAULT_SOURCES = (fetch_ses_address_conditions,)


def with_key_defaults(keyed: dict[str, list[dict]], operations: dict[str, dict], data: Path,
                      formats: dict[str, dict[str, str]]) -> dict[str, list[dict]]:
    """The resources a key's value names (`key_resources`), each that a vendored source says a send from it uses what it
    records by default where the request leaves a member out (`DEFAULT_SOURCES`) with that default (`defaults`): the
    type, as the identity records it in the member of the description botocore answers with (`described`:
    GetEmailIdentity's `ConfigurationSetName`), for a request giving none of that member (`when`). The sends are the
    source's own (the transactional page's v2 SendEmail, of the source's API), or, where the source says the default
    applies to all that is sent from the identity (`applied`), each the identity the source names (`identity`) is
    named by its key's value on, whose request has the member in each API it is read for and whose operation acts on
    the type: SES's v1 sends, checked on the identity of their From address, and its v2 SendEmail. The source's own
    send, and each action it names whose policy has to include the default, has to be one."""
    requests: dict[str, dict] = {}
    for source in KEY_RESOURCE_SOURCES:
        model = load_service_model(data, source.MODEL)
        requests[f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}"] = model
    for source in DEFAULT_SOURCES:
        document = json.loads(source.OUTPUT.read_text(encoding="utf-8"))
        named = document["identity"]
        namespace = named["key"].split(":", 1)[0]
        model = load_service_model(data, source.MODEL)
        client = Path(source.MODEL).parts[0]
        api = f"{model['metadata']['protocol']}/{model['metadata']['apiVersion']}"
        answered = {member for spec in model["operations"].values() if "output" in spec
                    for member in model["shapes"][spec["output"]["shape"]].get("members", {})}
        for default in document.get("defaults", []):
            operation = f"{namespace}:{default['operation']}"
            everywhere = any(each["type"] == default["type"] and "actions" not in each
                             for each in document.get("applied", []))
            reached: set[tuple[str, str]] = set()
            for name, specs in keyed.items():
                for spec in specs:
                    if spec["type"] != named["type"] or spec["key"] != named["key"] \
                            or not everywhere and (name != operation or api not in spec["apis"]) \
                            or default["type"] not in operations.get(name, {}).get("types", []) \
                            or not all(default["member"] in _request_members(requests.get(given), name)
                                       for given in spec["apis"]):
                        continue
                    spec.setdefault("defaults", []).append({"type": default["type"], "described": default["member"],
                                                            "when": {default["member"]: [None]}})
                    reached.update((name, given) for given in spec["apis"])
            if default["client"] != client or (operation, api) not in reached or default["member"] not in answered \
                    or default["type"] not in formats.get(namespace, {}):
                raise ValueError(f"{source.__name__} says {operation} uses its identity's default {default['type']} "
                                 f"where it gives no {default['member']}, which is not a member of the {client} "
                                 f"request of a send checked on the identity a key names, a member botocore answers "
                                 f"with, and a type the operation acts on")
            for each in document.get("applied", []):
                actions = {operations[name]["action"] for name, _ in reached}
                missing = [action for action in each.get("actions", []) if action not in actions]
                if each["type"] == default["type"] and missing:
                    raise ValueError(f"{source.__name__} says {', '.join(missing)} has to be granted the identity's "
                                     f"default {default['type']}, which no send checked on the identity a key names "
                                     f"uses")
    return keyed


def _request_members(model: dict | None, operation: str) -> dict:
    """The members of the operation's request in the model, none where the model has no such request."""
    spec = (model or {}).get("operations", {}).get(operation.split(":", 1)[1], {})
    return model["shapes"][spec["input"]["shape"]].get("members", {}) if "input" in spec else {}


def lowercased_variables(operations: dict[str, dict], namespaces: dict[str, list[str]], data: Path,
                         formats: dict[str, dict[str, str]]) -> dict[str, dict[str, list[str]]]:
    """The ARN variables of each type a member fills in lower case: those whose member's botocore documentation says
    the value "is stored as a lowercase string", as RDS's `CreateDBSubnetGroup` does of `DBSubnetGroupName`, so a
    request naming `PROD` names the group stored as `prod`, or the guide's example ARN gives a lowercase value."""
    found: dict[str, dict[str, set[str]]] = {}
    loaded: dict[str, dict[str, dict]] = {}
    for operation, entry in operations.items():
        namespace, name = operation.split(":", 1)
        for resource in entry["resources"]:
            arn = formats.get(namespace, {}).get(resource.get("type", ""))
            for variable, member in resource.get("fill", {}).items():
                if arn is None or variable in KNOWN_VARIABLES or not re.fullmatch(r"\w+", member):
                    continue
                if namespace not in loaded:
                    loaded[namespace] = load_models(data, set(namespaces[namespace]))
                text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", " ", _member_documentation(
                    loaded[namespace], name, member) or ""))
                bindings, lower = example_bindings(namespace, formats[namespace])
                if (variable in lower and bindings[variable] == member) or LOWERCASED_RE.search(text):
                    found.setdefault(namespace, {}).setdefault(resource["type"], set()).add(variable)
    return {namespace: {kind: sorted(variables) for kind, variables in sorted(types.items())}
            for namespace, types in sorted(found.items())}


# A member's documentation of an ARN with a suffix its type's format leaves out, saying which actions a policy names it
# by that ARN for: CloudWatch Logs' `LogGroup.arn`.
SUFFIXED_ARN = "This version of the ARN includes a trailing "
SUFFIXED_ARN_RE = re.compile(
    r"^The Amazon Resource Name \(ARN\) of the (?P<type>[a-z][a-z ]*)\. "
    + SUFFIXED_ARN + r"(?P<suffix>\S+) after the (?P=type) name\. Use this version to refer to the ARN in IAM policies "
    r"when specifying permissions for most API actions\. The exception is when specifying permissions for "
    r"(?P<except>\w+(?:, \w+)*,? and \w+)\. ")


def suffixed_formats(namespaces: dict[str, list[str]], data: Path, formats: dict[str, dict[str, str]],
                     actions: dict[str, dict[str, list[str]]]) -> dict[str, dict[str, dict]]:
    """Each type an ARN of which botocore documents with a suffix its format leaves out, "to refer to the ARN in IAM
    policies when specifying permissions for most API actions" (CloudWatch Logs' `LogGroup.arn`, `:*`): the suffix,
    the pattern botocore's shape of the format's one variable (`LogGroupName`) gives the name the suffix follows, and
    every action the Service Reference gives the type but those the documentation excepts. A documentation of such an
    ARN read as none, or naming a type or an action the reference does not have, is refused."""
    found: dict[str, dict[str, dict]] = {}
    for namespace, prefixes in sorted(namespaces.items()):
        for model in load_models(data, set(prefixes)).values():
            for name, shape in model["shapes"].items():
                for member, spec in (shape.get("members") or {}).items():
                    if SUFFIXED_ARN not in spec.get("documentation", ""):
                        continue
                    text = re.sub(r"\s+", " ", re.sub(r"<[^>]+>", "", spec["documentation"])).strip()
                    said = SUFFIXED_ARN_RE.match(text)
                    kind = said and said["type"].replace(" ", "-")
                    excepted = set(re.findall(r"\w+", said["except"])) - {"and"} if said else set()
                    listed = {action for action, types in actions.get(namespace, {}).items() if kind in types}
                    named = [variable for variable in VARIABLE_RE.findall(formats.get(namespace, {}).get(kind, ""))
                             if variable not in KNOWN_VARIABLES]
                    pattern = model["shapes"].get(named[0], {}).get("pattern") if len(named) == 1 else None
                    if said is None or pattern is None or not excepted <= listed:
                        raise ValueError(f"botocore documents {namespace}'s {name}.{member} as an ARN with a suffix, "
                                         f"but its type or the actions it excepts are not in the Service Reference: "
                                         f"{text[:400]}")
                    entry = {"suffix": said["suffix"], "name": pattern, "actions": sorted(listed - excepted)}
                    if found.setdefault(namespace, {}).setdefault(kind, entry) != entry:
                        raise ValueError(f"botocore documents two suffixes of the ARN of {namespace}'s {kind}")
    return found


def _slashed(documentation: str, arn_format: str, variable: str) -> bool:
    """Whether the documentation gives an example ARN of the format whose variable holds an id it lists with one
    leading `/` more."""
    text = re.sub(r"<[^>]+>", " ", documentation)
    listed = {word.rstrip(".,;:") for word in text.split()}
    parts, at = [], 0
    for found in VARIABLE_RE.finditer(arn_format):
        parts.append(re.escape(arn_format[at:found.start()]))
        parts.append("(?P<value>.+)" if found.group(1) == variable else "[^:]*")
        at = found.end()
    pattern = re.compile("".join(parts) + re.escape(arn_format[at:]))
    for example in EXAMPLE_ARN_RE.findall(text):
        match = pattern.fullmatch(example.rstrip(".,;:"))
        if match and not match["value"].startswith("/") and "/" + match["value"] in listed:
            return True
    return False


def unqualified_types(formats: dict[str, dict[str, str]], operations: dict[str, dict],
                      namespaces: dict[str, list[str]], data: Path) -> dict[str, list[str]]:
    """The types of each namespace whose ARN a request may give with a qualifier, one more `:<name>` past its format,
    and whose service checks it without one:
    - the reference gives types whose formats are the type's and one more `:${...}`, and no action acts on any of them:
      Step Functions' `statemachinealias` and `statemachineversion`, `stateMachine:${StateMachineName}:${...}`, which
      no action acts on, while `DescribeStateMachineAlias` and `StartExecution` act on the `statemachine`;
    - botocore documents a member that fills the type as taking `"<member>": "name:<selector>"`, a selector the
      reference gives no type: Parameter Store's `GetParameter` `Name` ("To query by parameter version, use \"Name\":
      \"name:version\""), the parameter being what is checked;
    - the namespace's vendored guide says a request names a version or alias by its ARN in one member or by a value in
      another (`qualifiedBy`), so a value of the second past one the first gives names nothing more: the version and
      alias its table restricts actions to (`qualifiedResources`), Lambda's `function version` and `function alias`
      ("users can specify a version or alias by passing a version ARN or alias ARN in the GetFunction FunctionName
      parameter, or by setting a value in the GetFunction Qualifier parameter")."""
    acted: dict[str, set[str]] = {}
    for operation, entry in operations.items():
        acted.setdefault(namespace_of(operation), set()).update(entry["types"])
    found: dict[str, set[str]] = {}
    for namespace, kinds in formats.items():
        for kind, arn in kinds.items():
            longer = [other for other, extended in kinds.items()
                      if other != kind and extended.startswith(arn) and QUALIFIER_RE.fullmatch(extended[len(arn):])]
            if longer and not set(longer) & acted.get(namespace, set()):
                found.setdefault(namespace, set()).add(kind)
    loaded: dict[str, dict[str, dict]] = {}
    for operation, entry in operations.items():
        namespace, name = namespace_of(operation), operation.split(":", 1)[1]
        filled = [(resource["type"], path) for resource in entry["resources"] if "type" in resource
                  for path in resource.get("fill", {}).values() if "." not in path and "[" not in path]
        if not filled:
            continue
        if namespace not in loaded:
            loaded[namespace] = load_models(data, set(namespaces.get(namespace, [])))
        models = loaded[namespace]
        for kind, path in filled:
            text = re.sub(r"<[^>]+>", "", _member_documentation(models, name, path) or "")
            if re.search(r'"' + re.escape(path) + r'":\s*"name:\w+"', text):
                found.setdefault(namespace, set()).add(kind)
    for namespace in sorted(set(PERMISSION_SOURCES) & set(formats)):
        source = load_permission_source(namespace) or {}
        if "qualifiedBy" in source:
            listed = {said.lower() for row in source.get("qualifiedResources", []) for said in row["resources"]}
            # Only a version or alias: a type the table lists whose format is no other's and one more `:${...}` would
            # cut every ARN of it that a request gives with a qualifier.
            qualified = {kind.lower() for kinds in qualified_kinds(formats[namespace]).values()
                         for kind in kinds.values()}
            if not listed <= qualified:
                raise ValueError(f"the vendored {namespace} guide lists {sorted(listed - qualified)} as a version or "
                                 f"alias, which the reference gives as no type's qualified type")
            found.setdefault(namespace, set()).update(listed)
    return {namespace: sorted(kinds) for namespace, kinds in sorted(found.items())}


def minted_types(formats: dict[str, dict[str, str]], namespaces: dict[str, list[str]],
                 data: Path) -> dict[str, list[str]]:
    """The types of each namespace whose service follows the one variable their format ends in with an id it mints,
    which the format leaves out and a request naming one by its name does not give: botocore's ARN shape for the type
    (`<Type>Arn`) takes one more path segment past the format's, two each of its own (EventBridge's `ConnectionArn`
    ends in `connection\\/[...]+\\/[...]+`, the format in `connection/${ConnectionName}`)."""
    found: dict[str, list[str]] = {}
    for namespace in sorted(formats):
        shapes = {name.lower(): shape["pattern"]
                  for model in load_models(data, set(namespaces.get(namespace, []))).values()
                  for name, shape in model["shapes"].items() if shape.get("type") == "string" and shape.get("pattern")}
        for kind, arn in sorted(formats[namespace].items()):
            word = MINTED_WORD_RE.match(_resource(arn))
            pattern = shapes.get(re.sub(r"[^a-z0-9]", "", kind.lower()) + "arn")
            if word and pattern and re.search(re.escape(word.group(1)) + MINTED_TAIL, pattern):
                found.setdefault(namespace, []).append(kind)
    return found


def minted_suffixes(formats: dict[str, dict[str, str]], namespaces: dict[str, list[str]],
                    data: Path) -> dict[str, dict[str, str]]:
    """The types of each namespace whose service follows the name their one variable takes with characters it mints,
    which a request naming one by its name does not give, each with those characters as IAM matches them, one `?`
    each after the separator: botocore documents a create's name member so ("Secrets Manager automatically adds a
    hyphen and six random characters after the secret name at the end of the ARN": `-??????`)."""
    found: dict[str, dict[str, str]] = {}
    for namespace in sorted(formats):
        for model in load_models(data, set(namespaces.get(namespace, []))).values():
            for operation in model["operations"]:
                for said in documented_minted_suffixes(model, operation):
                    kind = named_by_word(said[0], formats[namespace])
                    if kind is not None:
                        found.setdefault(namespace, {})[kind] = said[1]
    return {namespace: dict(sorted(kinds.items())) for namespace, kinds in sorted(found.items())}


def documented_minted_suffixes(model: dict, operation: str) -> list[tuple[str, str, str]]:
    """The members of a create's request documented as the name its service follows with characters it mints, each as
    the type's word the documentation names, the characters as IAM matches them and the member: `("secret", "-??????",
    "Name")` for Secrets Manager's `CreateSecret`."""
    spec = model["operations"].get(operation)
    if spec is None or "input" not in spec or not CREATING_RE.match(operation):
        return []
    found = []
    for name, member in model["shapes"][spec["input"]["shape"]].get("members", {}).items():
        said = DOC_MINTED_SUFFIX_RE.search(_lead_text(member.get("documentation")))
        count = COUNTS.get(said.group("count")) if said else None
        if said and count:
            found.append((said.group("word").replace(" ", "-"), SEPARATORS[said.group("separator")] + "?" * count, name))
    return found


def named_by_word(word: str, formats: dict[str, str]) -> str | None:
    """The one type whose format's resource is the word and one variable, after a `/` or a `:`
    (`secret:${SecretId}`)."""
    found = [kind for kind, arn in formats.items()
             if re.fullmatch(re.escape(word) + r"[/:]\$\{\w+}", _resource(arn), re.IGNORECASE)]
    return found[0] if len(found) == 1 else None


def _resource(arn_format: str) -> str:
    """The resource part of an ARN format, past its fifth colon."""
    return arn_format.split(":", 5)[5]


def _with_resource_types(documents: list[dict]) -> set[str]:
    """The namespaces with an action that acts on a resource type."""
    return {document["Name"] for document in documents
            if any(action.get("Resources") for action in document.get("Actions", []))}


def reads(operation: str) -> bool:
    """Every operation of a namespace in `NAMESPACES` is read, whole."""
    return namespace_of(operation) in NAMESPACES


def stale_namespaces(document: dict) -> list[str]:
    """Where the file's namespaces part from `NAMESPACES` and `NOT_COVERED` (`namespace_problems`)."""
    return namespace_problems(document, reads, NAMESPACES, NOT_COVERED)


def _check_overrides(covered: dict[str, dict]) -> None:
    """Every operation `MEASURED` gives is one the file reads, and no namespace is in two places."""
    stale = [f"MEASURED gives {operation}, which the file does not read" for operation in MEASURED
             if operation not in covered]
    stale += [f"{namespace} is in both NAMESPACES and NOT_COVERED"
              for namespace in sorted(set(NAMESPACES) & set(NOT_COVERED))]
    if stale:
        raise ValueError("; ".join(stale))


def render(document: dict) -> str:
    """The document with one operation to a line."""
    lines = ["{"]
    for key in ("_source", "namespaces", "notCovered", "otherNamespaces", "arnFormats", "pathFormats",
                "policyActions", "policyConditionKeys",
                "resourceTagKeys", "identityPolicyTagKeys", "tagKeyFormats", "containerTagKeys", "containerKeys",
                "resourceKeys", "recordShapes", "dryRuns", "madeResourceKeys", "inheritedKeys", "inheritedAs",
                "routes",
                "accessPoints",
                "multiRegionAccessPoints", "recordForwarded",
                "unqualified",
                "mintedIds", "mintedSuffixes",
                "integerVariables", "withoutLeadingSlash", "lowercasedVariables", "headerArns", "keyResources",
                "alternateFormats", "narrowerFormats", "suffixedFormats", "tagParents",
                "forwardedActions",
                "statementActions", "statements", "roleStatements", "responseActions", "conditionValueGroups",
                "conditionValues"):
        lines.append(f'  "{key}": {json.dumps(document[key])},')
    lines.append('  "operations": {')
    lines += member_lines(document["operations"], "    ")
    lines.append("  }," if "unreadActions" in document else "  }")
    if "unreadActions" in document:
        lines.append('  "unreadActions": {')
        lines += member_lines(document["unreadActions"], "    ")
        lines.append("  }")
    lines.append("}")
    return "\n".join(lines) + "\n"


# --------------------------------------------------------------------------- #
# Gates
# --------------------------------------------------------------------------- #
PATH_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*(\[])?$")
# A list of structures read below may be a field of a top-level structure, one step before it: RequestSpotFleet's
# `SpotFleetRequestConfig.LaunchSpecifications[].ImageId`; a list of strings there is still none.
IN_STRUCTURE = r"(?:[A-Za-z][A-Za-z0-9_]*\.(?=[A-Za-z][A-Za-z0-9_]*\[]\.))?"
# A member a service finds a resource by: one list, a value at any depth of structures
# (`AlternateIdentifier.ExternalId.Id`), or one at any depth of each of a list's structures
# (`LaunchTemplateConfigs[].LaunchTemplateSpecification.LaunchTemplateName`).
FIND_PATH_RE = re.compile(r"^" + IN_STRUCTURE
                          + r"[A-Za-z][A-Za-z0-9_]*(\[](\.[A-Za-z][A-Za-z0-9_]*)*|(\.[A-Za-z][A-Za-z0-9_]*)*)$")
# A member a resource is named `when` or `unless` it has a value by: a value at any depth of structures, or one of
# each of a list's structures, which holds for each of them apart beside a find by that list.
WHEN_PATH_RE = re.compile(r"^" + IN_STRUCTURE
                          + r"[A-Za-z][A-Za-z0-9_]*(\[](\.[A-Za-z][A-Za-z0-9_]*)+|(\.[A-Za-z][A-Za-z0-9_]*)*)$")
# A top-level list of values a resource is named `unless` the request gives none of (`Name[]`, only `[None]`, only
# for `unless`).
LISTED_WHEN_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]*\[]$")


def _member_path(marks: str) -> str:
    """A pattern of a path of members at any depth, each step a name followed by what `marks` matches."""
    step = r"[A-Za-z][A-Za-z0-9_]*" + marks
    return rf"^{step}(\.{step})*$"


# A member of a request's body at any depth, as `body_only_identifiers` writes it: `Delete.Objects[].Key`.
BODY_PATH_RE = re.compile(_member_path(r"(\[])?"))
# A member filling a variable, or holding an ARN, is one at any depth, as the reader walks it: past structures, each
# element of a list (`[]`) and each value of a map (`{}`), one value for each
# (`LaunchTemplateConfigs[].Overrides[].Placement.GroupName`,
# `computationModelDataBinding{}.list[].assetProperty.assetId`); a map's keys where the path ends in it (`Name{}`).
FILL_PATH_RE = re.compile(_member_path(r"(\[]|\{})?"))
ARN_PATH_RE = FILL_PATH_RE
# A format's resource that is a literal and one variable, at its end.
ONE_VARIABLE_RE = re.compile(r"^[^$]*\$\{\w+}$")
# The keys a resource found by members does not take: it is read no other way.
FOUND_ONLY = {"arnOf", "fixed"}


def _policy_tables_problems(document: dict, formats: dict[str, dict[str, str]]) -> list[str]:
    """Problems of the actions and condition keys a resource policy of each namespace the file reads may name
    (`policyActions`, `policyConditionKeys`): an action of an unusable name, or acting on a type the namespace has no
    ARN format for, and a key or the start of one outside its namespace's names."""
    actions = document.get("policyActions")
    keys = document.get("policyConditionKeys")
    namespaces = set(document["namespaces"])
    if not isinstance(actions, dict) or set(actions) != namespaces:
        return ["policyActions is not the actions of each namespace the file reads"]
    if not isinstance(keys, dict) or set(keys) != namespaces:
        return ["policyConditionKeys is not the condition keys of each namespace the file reads"]
    problems = []
    for namespace, listed in actions.items():
        if not isinstance(listed, dict) or list(listed) != sorted(listed):
            problems.append(f"policyActions of {namespace} is not a sorted map of actions")
            continue
        for action, types in listed.items():
            if not re.fullmatch(r"[A-Za-z][A-Za-z0-9]*(-[A-Za-z0-9]+)*", action) or not isinstance(types, list) \
                    or types != sorted(set(types)) or set(types) - set(formats.get(namespace, {})):
                problems.append(f"policyActions gives {namespace}:{action} acting on {types!r}, not sorted types "
                                f"{namespace} has an ARN format for")
    for namespace, named in keys.items():
        if not isinstance(named, dict) or set(named) != {"keys", "variable"} \
                or not isinstance(named["keys"], list) or named["keys"] != sorted(set(named["keys"])) \
                or not all(isinstance(key, str) and re.fullmatch(r"[^\s$<>{}:]+:[^\s$<>{}]+", key)
                           for key in named["keys"]) \
                or not isinstance(named["variable"], list) or named["variable"] != sorted(named["variable"]) \
                or not all(isinstance(parts, list) and len(parts) >= 2
                           and all(isinstance(part, str) and not re.search(r"[\s$<>{}]", part) for part in parts)
                           and ":" in "".join(parts) for parts in named["variable"]):
            problems.append(f"policyConditionKeys of {namespace} is not its sorted keys and the sorted parts of each "
                            f"key with a placeholder around its placeholders")
    return problems


def validate(document: dict) -> list[str]:
    """Problems that make the vendored file unusable, rather than out of date."""
    namespaces = document.get("namespaces")
    operations = document.get("operations")
    formats = document.get("arnFormats")
    if not isinstance(namespaces, dict) or not namespaces:
        return ["namespaces is missing or empty"]
    if not isinstance(operations, dict) or not operations:
        return ["operations is missing or empty"]
    problems: list[str] = []
    # The members the routes of an endpoint whose page gives no API version locate, by the action they are authorized
    # as: a row of theirs is read for every request (`_routed_row`).
    versionless = {**{operation: set() for operation in dataset_event_operations()}, **routed_members()}
    if not isinstance(formats, dict) or set(formats) - set(namespaces) or not all(
            isinstance(types, dict) and all(isinstance(arn, str) and arn.startswith("arn:${Partition}:")
                                            for arn in types.values()) for types in formats.values()):
        return ["arnFormats is not an ARN format for each resource type of namespaces the file reads"]
    path_formats = document.get("pathFormats")
    if not isinstance(path_formats, dict) or set(path_formats) - (set(namespaces) & set(PATH_SOURCES)) or not all(
            isinstance(kinds, dict) and kinds and all(
                isinstance(kind, str) and kind not in formats.get(namespace, {}) and isinstance(arn, str)
                and arn.startswith(f"arn:${{Partition}}:{namespace}:") for kind, arn in kinds.items())
            for namespace, kinds in path_formats.items()):
        return ["pathFormats is not an ARN format for each route type, of no reference type's name, of namespaces the "
                "file reads routes of by their method"]
    problems.extend(_policy_tables_problems(document, formats))
    # A route type is a resource type as the reference's are, wherever the file names one.
    formats = {namespace: {**formats.get(namespace, {}), **path_formats.get(namespace, {})}
               for namespace in sorted(set(formats) | set(path_formats))}
    if list(operations) != sorted(operations):
        problems.append("operations is not sorted")
    unread = document.get("unreadActions", {})
    if not isinstance(unread, dict) or list(unread) != sorted(unread) or not all(
            operation in operations and isinstance(actions, dict) and actions and list(actions) == sorted(actions)
            and set(actions.values()) <= {"required", "listed"}
            and all(isinstance(action, str) and ACTION_NAME_RE.match(action)
                    and namespace_of(action) == namespace_of(operation) and action != operations[operation]["action"]
                    and action not in operations[operation].get("actions", {}) for action in actions)
            for operation, actions in unread.items()):
        problems.append("unreadActions is not, for operations the file reads in order, the sorted actions of their "
                        "namespace beside the ones they are checked as, each required or listed")
    headers = document.get("headerArns", {})
    if not isinstance(headers, dict) or not all(
            operation in operations and isinstance(specs, list) and specs and all(
                isinstance(spec, dict) and set(spec) == {"member", "header", "in"}
                and any(resource.get("arn") == spec["member"] for resource in operations[operation]["resources"])
                and re.fullmatch(r"[A-Za-z0-9-]+", str(spec["header"]))
                and re.fullmatch(r"\w+(?:\.\w+)*", str(spec["in"])) for spec in specs)
            for operation, specs in headers.items()):
        problems.append("headerArns is not, by operation the file reads, the ARN members a raw message's header "
                        "stands in for, each with the header and the member holding the message")
    keyed = document.get("keyResources", {})
    if not isinstance(keyed, dict) or not all(
            operation in operations and isinstance(specs, list) and specs and all(
                isinstance(spec, dict) and set(spec) - {"defaults", "readAs"} == {"type", "variable", "key", "unless",
                                                                                   "apis"}
                and ("readAs" not in spec or spec["readAs"] in operations and spec["readAs"] != operation)
                and spec["type"] in document.get("arnFormats", {}).get(namespace_of(operation), {})
                and f"${{{spec['variable']}}}" in document["arnFormats"][namespace_of(operation)][spec["type"]]
                and re.fullmatch(r"[\w-]+:\w+", str(spec["key"]))
                and isinstance(spec["unless"], list) and all(
                    isinstance(unless, dict) and set(unless) == {"member", "covers"}
                    and re.fullmatch(r"\^?[\w-]+", str(unless["covers"]))
                    and any(resource.get("arn") == unless["member"] for resource in operations[operation]["resources"])
                    for unless in spec["unless"])
                and isinstance(spec["apis"], list) and spec["apis"]
                and isinstance(spec.get("defaults", []), list) and ("defaults" not in spec or spec["defaults"]) and all(
                    isinstance(default, dict) and set(default) == {"type", "described", "when"}
                    and default["type"] in operations[operation].get("types", [])
                    and default["type"] in document["arnFormats"][namespace_of(operation)]
                    and isinstance(default["described"], str) and FILL_PATH_RE.match(default["described"])
                    and isinstance(default["when"], dict) and default["when"] and all(
                        isinstance(member, str) and FILL_PATH_RE.match(member) and values == [None]
                        for member, values in default["when"].items())
                    for default in spec.get("defaults", [])) for spec in specs)
            for operation, specs in keyed.items()):
        problems.append("keyResources is not, by operation the file reads, the resources a condition key's value "
                        "names, each with its type, the variable it fills, the key, the operation it is read as, "
                        "where another, the ARN members naming the "
                        "resource instead with the place of the value each covers, the APIs it is read for, and what "
                        "it records by default that a request leaving a member out uses, of a type the operation acts "
                        "on")
    for section in ("integerVariables", "withoutLeadingSlash", "lowercasedVariables"):
        named = document.get(section, {})
        if not isinstance(named, dict):
            return [f"{section} is not an object"]
        for namespace, types in named.items():
            if namespace not in formats or not isinstance(types, dict):
                return [f"{section} has no resource formats for {namespace}"]
            for kind, variables in types.items():
                available = set(VARIABLE_RE.findall(formats[namespace].get(kind, ""))) - KNOWN_VARIABLES
                if not isinstance(variables, list) or not variables or not all(
                        isinstance(variable, str) and variable in available for variable in variables):
                    return [f"{section} names no ARN variables for {namespace}:{kind}"]
                if variables != sorted(set(variables)):
                    return [f"{section} repeats or misorders variables for {namespace}:{kind}"]
    suffixed = document.get("suffixedFormats", {})
    if not isinstance(suffixed, dict) or any(
            not isinstance(entry, dict) or set(entry) != {"suffix", "name", "actions"}
            or kind not in formats.get(namespace, {})
            or any(not isinstance(entry[key], str) or not entry[key] for key in ("suffix", "name"))
            or not isinstance(entry["actions"], list) or not entry["actions"]
            or any(kind not in document.get("policyActions", {}).get(namespace, {}).get(action, [])
                   for action in entry["actions"])
            for namespace, types in suffixed.items() for kind, entry in types.items()):
        problems.append("suffixedFormats is not, by namespace and type with an ARN format, a suffix, the "
                        "pattern of the name before it and the actions on the type a policy names its ARN with it for")
    tag_formats = document.get("tagKeyFormats", {})
    if not isinstance(tag_formats, dict) or any(
            namespace not in formats or not isinstance(written, dict) or set(written) != {"prefix", "suffix", "request"}
            or written["prefix"] != f"{namespace}:" or not isinstance(written["suffix"], str)
            or not re.fullmatch(r"-[a-z]+/", written["suffix"]) or not isinstance(written["request"], str)
            or not re.fullmatch(r"[a-z]+", written["request"]) for namespace, written in tag_formats.items()):
        problems.append("tagKeyFormats is not the part of a key for a resource's tag before and after its resource "
                        "type, and the word naming a request's tags there, of supported namespaces")
        tag_formats = {}
    tag_keys = document.get("resourceTagKeys", {})
    typed = {namespace: {prefix.lower() for prefix in prefixes} for namespace, prefixes in typed_tag_prefixes().items()}
    if not isinstance(tag_keys, dict) or any(
            not isinstance(kinds, dict) or any(kind not in formats.get(namespace, {})
                or not isinstance(keys, list) or not all(isinstance(key, str) for key in keys) or keys != sorted(set(keys))
                or any(not isinstance(key, str) or (not re.fullmatch(r"[a-z0-9-]+:(?i:ResourceTag)/", key)
                    and key not in attached_tag_prefixes(namespace) and key.lower() not in typed.get(namespace, set())
                    and not in_tag_key_format(key, tag_formats.get(namespace)))
                    for key in keys)
                for kind, keys in kinds.items())
            # A key a vendored page on tagging gives holds the tags of one type.
            or any(sum(key.lower() == prefix for keys in kinds.values() for key in keys) > 1
                   for prefix in typed.get(namespace, set()))
            for namespace, kinds in tag_keys.items()):
        problems.append("resourceTagKeys is not stored-tag prefixes for supported resource types, a vendored tagging "
                        "key held by one")
        tag_keys = {}
    identity_tag_keys = document.get("identityPolicyTagKeys", {})
    if not isinstance(identity_tag_keys, dict) or any(
            namespace not in ABAC_KEY_SOURCES or not isinstance(kinds, dict) or not kinds or any(
                not isinstance(keys, list) or not keys or keys != sorted(set(keys))
                or any(key not in tag_keys.get(namespace, {}).get(kind, []) for key in keys)
                for kind, keys in kinds.items()) for namespace, kinds in identity_tag_keys.items()):
        problems.append("identityPolicyTagKeys is not stored-tag prefixes of the resourceTagKeys of namespaces with an "
                        "ABAC key source")
    container_keys = document.get("containerTagKeys", {})
    if not isinstance(container_keys, dict) or any(
            not isinstance(kinds, dict) or any(
                kind not in formats.get(namespace, {}) or not isinstance(keys, dict) or not keys
                or list(keys) != sorted(keys) or any(
                    not isinstance(spec, dict) or set(spec) != {"type", "arn"}
                    or spec["type"] not in formats.get(namespace, {}) or spec["type"] == kind
                    or key.lower() not in typed.get(namespace, set())
                    # The key is the one resourceTagKeys gives the type whose tags it holds.
                    or key not in tag_keys.get(namespace, {}).get(spec["type"], [])
                    or spec["arn"] != parent_format(formats[namespace][spec["type"]], formats[namespace][kind])
                    for key, spec in keys.items())
                for kind, keys in kinds.items()) for namespace, kinds in container_keys.items()):
        problems.append("containerTagKeys is not the prefixes of vendored tagging keys of a type a supported type lies "
                        "in, each among that type's resourceTagKeys")
    held_containers = document.get("containerKeys", {})
    if not isinstance(held_containers, dict) or any(
            not isinstance(kinds, dict) or any(
                kind not in formats.get(namespace, {}) or not isinstance(keys, dict) or not keys
                or list(keys) != sorted(keys) or any(
                    key not in document.get("policyConditionKeys", {}).get(namespace, {}).get("keys", [])
                    or spec != container_key(namespace, kind, key, formats[namespace])
                    for key, spec in keys.items())
                for kind, keys in kinds.items()) for namespace, kinds in held_containers.items()):
        problems.append("containerKeys is not the keys a vendored source says hold the resource containing a type's, "
                        "each with the type of that resource its format has the variables of")
    resource_keys_document = document.get("resourceKeys", {})
    if not isinstance(resource_keys_document, dict) or any(
            not isinstance(kinds, dict) or any(
                kind not in formats.get(namespace, {}) or not isinstance(keys, dict) or not keys
                or list(keys) != sorted(keys) or any(
                    not re.fullmatch(rf"{re.escape(namespace)}:[A-Za-z0-9]+", key) or not isinstance(spec, dict)
                    or set(spec) - {"member", "alias", "arn", "fill", "identityPoliciesOnly", "partitions", "unset",
                                    "requestFirst", "of"}
                    or "of" in spec and not _valid_holder(spec, kind, formats.get(namespace, {}))
                    or not isinstance(spec.get("unset", "0"), str) or not spec.get("unset", "0")
                    or spec.get("requestFirst", True) is not True
                    or not _valid_partitions(spec.get("partitions", ["aws"]))
                    or not isinstance(spec.get("member"), str)
                    or "alias" in spec and (not isinstance(spec["alias"], str) or "arn" in spec)
                    or spec.get("identityPoliciesOnly", True) is not True
                    or ("arn" in spec and spec["arn"] not in formats.get(namespace, {}))
                    or ("fill" in spec and ("arn" not in spec
                                            or not _fills_format(spec["fill"], formats[namespace][spec["arn"]])))
                    for key, spec in keys.items())
                for kind, keys in kinds.items())
            for namespace, kinds in resource_keys_document.items()):
        problems.append("resourceKeys is not member-named condition keys of supported resource types")
    if not _valid_dry_runs(document.get("dryRuns", []), document.get("operations", {})):
        problems.append("dryRuns is not the operations making or using a type whose request has a DryRun")
    if not _valid_record_shapes(document.get("recordShapes", {}), resource_keys_document):
        problems.append("recordShapes is not the botocore shape and id member of types the table reads keys of")
    if not _valid_made_keys(document.get("madeResourceKeys", {}), document.get("operations", {}),
                            resource_keys_document):
        problems.append("madeResourceKeys is not structure keys of the resources creates make")
    if not _valid_inherited_keys(document.get("inheritedKeys", {}), formats):
        problems.append("inheritedKeys is not the ARN and override keys of a type a request takes parameters from")
    if not _valid_inherited_as(document.get("inheritedAs", {}), document.get("operations", {})):
        problems.append("inheritedAs is not the action operations are checked as on what their launches take from a "
                        "thing, of a type they act on and the action takes the parameters of")
    unqualified = document.get("unqualified")
    if not isinstance(unqualified, dict) or not all(
            isinstance(kinds, list) and kinds and all(isinstance(kind, str) and kind in formats.get(namespace, {})
                                                      for kind in kinds) for namespace, kinds in unqualified.items()):
        problems.append("unqualified is not resource types with an ARN format of each namespace the file reads")
    minted = document.get("mintedIds")
    if not isinstance(minted, dict) or not all(
            isinstance(kinds, list) and kinds and all(isinstance(kind, str) and kind in formats.get(namespace, {})
                                                      and ONE_VARIABLE_RE.match(_resource(formats[namespace][kind]))
                                                      for kind in kinds) for namespace, kinds in minted.items()):
        problems.append("mintedIds is not resource types of each namespace the file reads whose ARN format ends in "
                        "its one variable")
    suffixes = document.get("mintedSuffixes")
    if not isinstance(suffixes, dict) or not all(
            isinstance(kinds, dict) and kinds and all(
                isinstance(kind, str) and kind in formats.get(namespace, {})
                and ONE_VARIABLE_RE.match(_resource(formats[namespace][kind]))
                and isinstance(suffix, str) and re.fullmatch(r"[-_.]\?+", suffix) for kind, suffix in kinds.items())
            for namespace, kinds in suffixes.items()):
        problems.append("mintedSuffixes is not resource types of each namespace the file reads whose ARN format ends "
                        "in its one variable, each with a separator and the characters its service mints")
    if not isinstance(document.get("otherNamespaces"), list) or not all(
            isinstance(n, str) and NAMESPACE_RE.match(n) for n in document["otherNamespaces"]):
        problems.append("otherNamespaces is not a list of namespaces")
    if not isinstance(document.get("notCovered"), dict) or not all(
            isinstance(reason, str) and reason for reason in document["notCovered"].values()):
        problems.append("notCovered does not give each a reason")
    recorded_actions = document.get("forwardedActions")
    if not isinstance(recorded_actions, dict) or not all(
            isinstance(action, str) and OPERATION_RE.match(action) and isinstance(facts, dict)
            and {"type", "format"} <= set(facts) <= {"type", "format", "viaService"}
            and isinstance(facts["type"], str) and isinstance(facts["format"], str)
            and facts["format"].startswith(f"arn:${{Partition}}:{namespace_of(action)}:")
            and len(set(VARIABLE_RE.findall(facts["format"])) - KNOWN_VARIABLES) == 1
            and facts.get("viaService", f"{namespace_of(action)}:ViaService") == f"{namespace_of(action)}:ViaService"
            for action, facts in recorded_actions.items()):
        problems.append("forwardedActions is not each forwarded action's type, its ARN format of one variable and its "
                        "namespace's ViaService key")
        recorded_actions = {}
    problems += _statement_problems(document.get("statementActions"), document.get("statements"), operations, formats)
    problems += _role_statement_problems(document.get("statementActions"), document.get("roleStatements"), formats)
    problems += _response_action_problems(document.get("responseActions", {}), operations)
    for operation, entry in operations.items():
        namespace = namespace_of(operation)
        if not OPERATION_RE.match(operation) or namespace not in namespaces:
            problems.append(f"{operation!r} is not an operation of a namespace the file reads")
            continue
        if not isinstance(entry, dict) or not {"action", "types", "resources"} <= set(entry) <= {
                "action", "types", "actions", "resources", "creates", "makes", "located", "locatedApart", "targets",
                "forwarded", "ec2Query", "queryLists", "unread", "inherits", "separated"}:
            problems.append(f"{operation} is not an action, its types and its resources")
            continue
        if not isinstance(entry["action"], str) or not OPERATION_RE.match(entry["action"]) \
                or namespace_of(entry["action"]) != namespace:
            problems.append(f"{operation} is checked as no action of its namespace")
        types = entry["types"]
        if not isinstance(types, list) or not all(isinstance(kind, str) for kind in types):
            problems.append(f"{operation} has no list of resource types")
            continue
        if "inherits" in entry and not _valid_inherits(entry["inherits"], types):
            problems.append(f"{operation} takes the parameters of {entry['inherits']!r}, no thing of a type it acts on "
                            f"named by members of its request")
        # Which operations are checked as several actions --check reads again from what says so, a namespace's
        # vendored permissions or botocore's documentation of the operation (`documented_clauses`); here only the
        # shape.
        several = entry.get("actions")
        if several is not None and (not isinstance(several, dict) or not several or not all(
                isinstance(action, str) and OPERATION_RE.match(action) and namespace_of(action) == namespace
                and isinstance(kinds, list)
                and all(isinstance(kind, str) and kind in formats.get(namespace, {}) for kind in kinds)
                for action, kinds in several.items())):
            problems.append(f"{operation} is checked as {several!r}, which are not several actions of its namespace, "
                            f"with their resource types")
            continue
        shared = isinstance(entry["resources"], list) and any(isinstance(row, dict) and "apis" in row
                                                              for row in entry["resources"])
        for resource in entry["resources"] if isinstance(entry["resources"], list) else [None]:
            # A resource of an operation checked as several actions is checked as one of them, on that one's types.
            acting = set(types)
            if several is not None:
                if not isinstance(resource, dict) or resource.get("action") not in several:
                    problems.append(f"{operation} names {resource!r} as none of the actions it is checked as")
                    continue
                acting = set(several[resource["action"]])
                resource = {key: value for key, value in resource.items() if key != "action"}
            # A measured entry may name a type the reference omits for the action; MEASURED's admission checks
            # (see `measured_resources`) say when it may.
            measured = set(_kinds(resource)) if isinstance(resource, dict) and operation in MEASURED else set()
            # A route authorized by its method names the type of its path, which its action may not list (`--check`
            # says whether it is the one its path is).
            routed = set(formats.get(namespace, {})) if namespace in PATH_SOURCES else set()
            allowed = acting | measured | routed
            # A version or alias the namespace's vendored guide restricts the action to is a type the reference may
            # omit for it (`--check` says whether the row is the one `qualified_resources` reads).
            if isinstance(resource, dict) and not set(_kinds(resource)) <= allowed:
                allowed |= _qualified_kinds(operation, entry["action"])
            # A row of the vendored routes of an endpoint whose page gives no API version names none; every other
            # row does, botocore's own beside them (an action the routes share with botocore's operation) too.
            problems += [] if _routed_row(resource, versionless.get(operation), shared) else _apis_problems(operation,
                                                                                                           resource)
            if isinstance(resource, dict):
                resource = {key: value for key, value in resource.items() if key != "apis"}
            problems += _resource_problems(operation, resource, allowed, formats.get(namespace, {}))
        for created in entry.get("creates", []) if isinstance(entry.get("creates", []), list) else [None]:
            problems += _created_problems(operation, created, set(types), formats.get(namespace, {}))
        for made in entry.get("makes", []) if isinstance(entry.get("makes", []), list) else [None]:
            if not isinstance(made, dict) or not {"type", "fill"} <= set(made) <= {"type", "fill", "apis"} \
                    or made.get("type") in types:
                problems.append(f"{operation} makes {made!r}, which is no type's variables of a create acting on "
                                "none or on other types alone")
            else:
                problems += _apis_problems(operation, made) if "apis" in made else []
                made = {key: value for key, value in made.items() if key != "apis"}
                problems += _resource_problems(operation, made, {made["type"]}, formats.get(namespace, {}))
        targets = entry.get("targets")
        if targets is not None:
            if not isinstance(targets, dict) or set(targets) != {"member", "query", "prefixes"}:
                problems.append(f"{operation} has malformed id targets")
            elif not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*\[\]", str(targets["member"])) \
                    or not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*", str(targets["query"])) \
                    or not isinstance(targets["prefixes"], dict) or not targets["prefixes"]:
                problems.append(f"{operation} has no list member, Query name or id prefixes")
            else:
                prefixes = targets["prefixes"]
                for kind, prefix in prefixes.items():
                    arn = formats.get(namespace, {}).get(kind, "")
                    if kind not in types or not arn or len(set(VARIABLE_RE.findall(arn)) - KNOWN_VARIABLES) != 1 \
                            or not isinstance(prefix, str) or not prefix:
                        problems.append(f"{operation} has an invalid id target type or prefix: {kind}")
                values = [p for p in prefixes.values() if isinstance(p, str)]
                if any(a.startswith(b) for i, a in enumerate(values) for j, b in enumerate(values) if i != j):
                    problems.append(f"{operation} has ambiguous id prefixes")
        query_members = entry.get("ec2Query")
        if query_members is not None and (namespace != "ec2" or not isinstance(query_members, dict)
                or not query_members or not all(isinstance(member, str)
                    and re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\[\])?(\.[A-Za-z][A-Za-z0-9_]*(\[\])?)*", member)
                    and isinstance(wire, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)*", wire)
                    and wire.count(".") == member.count(".")
                    for member, wire in query_members.items())):
            problems.append(f"{operation} has invalid EC2 Query member names")
        separated = entry.get("separated")
        rows = entry["resources"] if isinstance(entry["resources"], list) else []
        filled = {path for resource in rows if isinstance(resource, dict) and isinstance(resource.get("fill"), dict)
                  for path in resource["fill"].values() if isinstance(path, str)}
        if separated is not None and (not isinstance(separated, dict) or not separated or not all(
                path in filled and separator == "," for path, separator in separated.items())):
            problems.append(f"{operation} has invalid separated members")
        query_lists = entry.get("queryLists")
        if query_lists is not None and (namespace == "ec2" or not isinstance(query_lists, dict) or not query_lists
                                        or not all(isinstance(path, str) and isinstance(name, str)
                                                   and QUERY_LIST_RE.fullmatch(path) and NAME_RE.fullmatch(name)
                                                   for path, name in query_lists.items())):
            problems.append(f"{operation} has invalid Query list member names")
        located = entry.get("located", {})
        if not isinstance(located, dict) or not located and "located" in entry or not all(
                isinstance(member, str) and PATH_RE.match(member) and isinstance(where, str) and LOCATED_RE.match(where)
                for member, where in located.items()):
            problems.append(f"{operation} does not give each member it locates a label of its path, a parameter of "
                            f"its query or a header")
        apart = entry.get("locatedApart", {})
        if not isinstance(apart, dict) or not apart and "locatedApart" in entry or not all(
                client_of(client) in REST_CLIENTS and re.fullmatch(r"[a-z0-9][a-z0-9-]*(@\d{4}-\d{2}-\d{2})?", client)
                and isinstance(found, dict) and found and all(
                    isinstance(member, str) and PATH_RE.match(member) and isinstance(where, str)
                    and LOCATED_RE.match(where) for member, where in found.items())
                for client, found in apart.items()):
            problems.append(f"{operation} does not give each member it locates apart, under a client whose routes are "
                            f"vendored, a label of its path, a parameter of its query or a header")
        unread = entry.get("unread", [])
        if not isinstance(unread, list) or not unread and "unread" in entry or not all(
                isinstance(member, str) and BODY_PATH_RE.match(member) for member in unread):
            problems.append(f"{operation} does not give each body member it leaves unread as a path")
        forwarded = entry.get("forwarded", [])
        if not isinstance(forwarded, list) or not forwarded and "forwarded" in entry or not all(
                isinstance(use, dict) and set(use) == {"action", "of", "member", "endpoint"}
                and use["action"] in recorded_actions and use["of"] in types and use["of"] in formats.get(namespace, {})
                and isinstance(use["member"], str) and PATH_RE.match(use["member"]) and not use["member"].endswith("[]")
                and isinstance(use["endpoint"], str) and use["endpoint"]
                for use in forwarded):
            problems.append(f"{operation} forwards no recorded action on a member of one of its types' records, from an "
                            f"endpoint prefix")
    return problems


# The keys of a row `routed_operations` gives.
ROUTED_ROW = {"type", "fill", "fixed", "when", "unless", "arnOf", "route"}


def _routed_row(resource: object, members: set[str] | None, shared: bool) -> bool:
    """Whether a row is one the vendored routes of its action give (`routed_operations`), which names no API version:
    a row of their keys alone, reading only members those routes locate (`members`, from `routed_members`), and at
    least one of them where botocore's rows share the action (`shared`), whose own each read a member of theirs."""
    if members is None or not isinstance(resource, dict) or not set(resource) <= ROUTED_ROW:
        return False
    read: set[str] = set()
    for key in ("fill", "when", "unless", "arnOf"):
        value = resource.get(key, {})
        named = list(value.values()) if key == "fill" and isinstance(value, dict) else value
        if not isinstance(value, dict) or not all(isinstance(member, str) for member in named):
            return False
        read.update(named)
    return read <= members and bool(read or not shared)


def _apis_problems(operation: str, resource: object) -> list[str]:
    """A row that names no APIs it is read for, each a protocol and an API version, sorted and once each."""
    apis = resource.get("apis") if isinstance(resource, dict) else None
    if not isinstance(apis, list) or not apis or apis != sorted(set(apis)) \
            or not all(isinstance(api, str) and API_RE.fullmatch(api) for api in apis):
        return [f"{operation} reads {resource!r} for no protocol and API version it names (`apis`)"]
    return []


def _resource_problems(operation: str, resource: object, types: set[str], formats: dict[str, str]) -> list[str]:
    if isinstance(resource, dict) and "statement" in resource:
        kinds = _kinds(resource)
        names = resource.get("names")
        if set(resource) != {"types", "statement", "verb", "names"} or not kinds or not isinstance(names, dict) \
                or set(names) != {v for kind in kinds for v in VARIABLE_RE.findall(formats.get(kind, ""))
                                  if v not in KNOWN_VARIABLES} or not all(
                isinstance(word, str) and re.fullmatch(r"[a-z0-9]+", word) for word in names.values()) or not all(
                kind in types and kind in formats for kind in kinds) or not isinstance(resource["statement"], str) \
                or not FILL_PATH_RE.match(resource["statement"]) or not re.fullmatch(r"[A-Z]+", str(resource["verb"])):
            return [f"{operation} names {resource!r}, which is no statement member, verb and types its action acts on"]
        return []
    if isinstance(resource, dict) and "signer" in resource:
        kinds = _kinds(resource)
        if not {"types", "signer"} <= set(resource) <= {"types", "signer", "when"} or resource["signer"] is not True \
                or len(kinds) != 1 or not all(kind in types and kind in formats for kind in kinds):
            return [f"{operation} names {resource!r}, which is no type its action acts on signed for"]
        return _conditions_problems(operation, kinds, resource)
    if not isinstance(resource, dict) or not ({"types", "arn"} <= set(resource) <= {"types", "arn", "made", "endpoint",
                                                                                    "inItsAccount"}
                                              or {"types", "through"} <= set(resource) <= {"types", "through", "when",
                                                                                            "endpoint", "described",
                                                                                            "prefixes", "inItsAccount"}
                                              or {"type", "fill"} <= set(resource) <= {"type", "fill", "when", "unless", "arnOf", "account", "accountOnly",
                                                                                       "fixed", "made", "find", "endpoint",
                                                                                       "default", "whenDefault", "unlessDefault",
                                                                                       "defaults", "partialArn", "path",
                                                                                       "renames", "catalog", "used",
                                                                                       "route", "oneOf", "region",
                                                                                       "inItsAccount"}):
        return [f"{operation} names {resource!r}, which is neither an ARN member nor a type's variables"]
    if "prefixes" in resource and (not isinstance(resource["prefixes"], dict)
                                   or set(resource["prefixes"]) != set(resource["types"]) or "described" in resource
                                   or not all(isinstance(prefix, str) and prefix
                                              for prefix in resource["prefixes"].values())):
        return [f"{operation} names {resource!r} by an id, with no prefix for each of its types"]
    if "inItsAccount" in resource and (resource["inItsAccount"] is not True
                                       or not (resource.get("arn") or resource.get("fill") or resource.get("through"))):
        return [f"{operation} names {resource!r} in its account, not true beside an ARN member, filled variables or a "
                "member it is named through"]
    if "route" in resource and (not isinstance(resource["route"], str)
                                or not re.fullmatch(r"(/[a-z0-9_]+)+", resource["route"])
                                or resource.get("fill") != {} or not resource.get("fixed")):
        return [f"{operation} names {resource!r} with a route, which is not a path beside a fixed resource"]
    if "accountOnly" in resource and (resource["accountOnly"] is not True or not resource.get("account")
                                       or not resource.get("fill") or resource.get("find")):
        return [f"{operation} names {resource!r} with accountOnly, not true beside an account and filled variables"]
    if "region" in resource and (not isinstance(resource["region"], str) or not PATH_RE.match(resource["region"])
                                 or not resource.get("fill") or resource.get("find")
                                 or "${Region}" not in formats.get(resource["type"], "")):
        return [f"{operation} names {resource!r} in a region, which is no member beside filled variables of a type "
                f"whose format has a Region"]
    for key in ("whenDefault", "unlessDefault"):
        pair = resource.get(key)
        if key in resource and (not isinstance(pair, dict) or len(pair) != 1
                                or not all(isinstance(m, str) and PATH_RE.match(m) and k in formats for m, k in pair.items())
                                or (key == "unlessDefault" and next(iter(pair)) not in resource["fill"].values())
                                or ("whenDefault" in resource and "unlessDefault" in resource)):
            return [f"{operation} names {resource!r} {key} no member and type of a default, or both"]
    if "default" in resource and (resource["default"] is not True or resource["fill"] or not resource.get("when")
                                  or set(resource) - {"type", "fill", "when", "default", "endpoint"}):
        return [f"{operation} names {resource!r} as its service's default, which is not for a request naming none"]
    if "used" in resource and (resource["used"] is not True or resource["fill"]
                               or set(resource) - {"type", "fill", "used", "endpoint"}):
        return [f"{operation} names {resource!r} as one its service uses, which is not for its type alone"]
    if "endpoint" in resource and not (isinstance(resource["endpoint"], str) and resource["endpoint"]):
        return [f"{operation} serves {resource!r} on {resource['endpoint']!r}, which is no endpoint prefix"]
    if resource.get("made", True) is not True:
        return [f"{operation} marks {resource!r} made by {resource['made']!r}, which is not true"]
    named = resource.get("types") or [resource.get("type")]
    kinds = _kinds(resource)
    if len(kinds) != len(named) or not all(kind in types and kind in formats for kind in kinds):
        return [f"{operation} names {named}, not resource types its action acts on with an ARN format"]
    if "arn" in resource:
        if not isinstance(resource["arn"], str) or not ARN_PATH_RE.match(resource["arn"]):
            return [f"{operation} reads an ARN at {resource['arn']!r}, which is no member"]
        return []
    if "through" in resource:
        through = resource["through"]
        if not isinstance(through, str) or not FILL_PATH_RE.match(through):
            return [f"{operation} names {kinds} through {through!r}, which is no member"]
        described = resource.get("described")
        if "described" in resource and (not isinstance(described, str) or not FILL_PATH_RE.match(described)):
            return [f"{operation} reads {kinds} from {described!r} of what {through} names, which is no member"]
        return _conditions_problems(operation, kinds, resource)
    fill = resource["fill"]
    find = resource.get("find", [])
    # A found type's fill names it only where its service finds none, each variable from a member it is found by.
    if not isinstance(find, list) or ("find" in resource and (
            not find or (fill and not (isinstance(fill, dict) and set(map(str, fill.values())) <= set(find)))
            or set(resource) & FOUND_ONLY)) \
            or not all(isinstance(path, str) and FIND_PATH_RE.match(path)
                       and ("[]" not in path or len(find) == 1) for path in find):
        return [f"{operation} finds {kinds[0]} by {find!r}, which are no members of one value each or one list, or "
                f"beside a fill of other members or members reading it otherwise"]
    variables = set(VARIABLE_RE.findall(formats[kinds[0]])) - KNOWN_VARIABLES
    if not isinstance(fill, dict) or set(fill) - variables or not all(
            isinstance(path, str) and FILL_PATH_RE.match(path) for path in fill.values()):
        return [f"{operation} fills {fill!r}, which are no variables of {kinds[0]}'s ARN by members"]
    listed = [path for path in fill.values() if "[]" in path or "{}" in path]
    # Fields of each of one list's structures fill several variables, one resource for each structure, which
    # RequestResources reads alone (BatchDescribeEntities' `EntityRequestList[].Catalog` and `[].EntityId`).
    entries = {path.split("[]", 1)[0] for path in listed if ENTRY_FIELD_PATH_RE.fullmatch(path)}
    if len(listed) > 1 and (len(entries) != 1 or not all(ENTRY_FIELD_PATH_RE.fullmatch(path) for path in listed)):
        return [f"{operation} fills {kinds[0]} from more than one list"]
    fixed = resource.get("fixed", {})
    if not isinstance(fixed, dict) or set(fixed) - variables or set(fixed) & set(fill) or not all(
            isinstance(value, str) for value in fixed.values()):
        return [f"{operation} fixes {fixed!r}, which are no variables of {kinds[0]}'s ARN no member fills, or no values"]
    one_of = resource.get("oneOf", {})
    if "oneOf" in resource and (set(resource) != {"type", "fill", "oneOf"} or not isinstance(one_of, dict)
                                or len(one_of) != 1 or set(one_of) | set(fill) != variables or set(one_of) & set(fill)
                                or not all(isinstance(values, list) and values and len(set(values)) == len(values)
                                           and all(isinstance(value, str) and value for value in values)
                                           for values in one_of.values())):
        return [f"{operation} takes one of {one_of!r}, which are no values of the variable of {kinds[0]}'s ARN no "
                f"member fills"]
    problems = _conditions_problems(operation, kinds, resource)
    if problems:
        return problems
    arn_of = resource.get("arnOf", {})
    if not isinstance(arn_of, dict) or not all(
            _read_as_one(path, fill) and isinstance(kind, str)
            and len(set(VARIABLE_RE.findall(formats.get(kind, ""))) - KNOWN_VARIABLES) == 1
            and formats[kind].endswith("}") for path, kind in arn_of.items()):
        return [f"{operation} reads {arn_of!r} as ARNs of types, which are no members or types of one variable"]
    defaults = resource.get("defaults", {})
    if not isinstance(defaults, dict) or ("defaults" in resource and not defaults) or not all(
            isinstance(kind, str) and kind in formats and variable in fill and fill[variable] == path
            and ONE_VARIABLE_RE.match(_resource(formats[kind])) and _resource(formats[kind]).endswith("${" + variable + "}")
            for path, kind in defaults.items()
            for variable in [next((v for v, p in fill.items() if p == path), "")]):
        return [f"{operation} names {defaults!r} as defaults of types, which are no members filling a variable that is "
                f"such a type's alone"]
    account = resource.get("account")
    if account is not None and (not isinstance(account, str) or not PATH_RE.match(account) or account.endswith("[]")
                                or "${Account}" not in formats[kinds[0]]):
        return [f"{operation} takes {kinds[0]}'s account from {account!r}, which is no member or no account of its ARN"]
    for key in ("path", "renames"):
        if key in resource and (not isinstance(resource[key], str) or not PATH_RE.match(resource[key])
                                or resource[key].endswith("[]") or len(fill) != 1
                                or set(resource) & {"find", "default", "when", "unless", "partialArn"}):
            return [f"{operation} reads {kinds[0]}'s {key} from {resource[key]!r}, which is no member beside the one "
                    f"filling its variable"]
    if "renames" in resource and "path" not in resource:
        return [f"{operation} renames {kinds[0]} with no member naming its path"]
    catalog = resource.get("catalog")
    if catalog is not None and (not isinstance(catalog, dict) or not set(catalog) <= {"member", "variable"}
                                or not isinstance(catalog.get("member"), str) or not PATH_RE.match(catalog["member"])
                                or catalog["member"].endswith("[]") or "${Account}" not in formats[kinds[0]]
                                or set(resource) & set(CATALOG_UNREAD)
                                or ("variable" in catalog) != bool(fill)
                                or ("variable" in catalog and catalog["variable"] not in fill)):
        return [f"{operation} reads the catalog {kinds[0]} is in from {catalog!r}, which is no member and a variable "
                f"it fills, or no member for a type it fills none of, or beside members reading it otherwise"]
    if resource.get("partialArn", True) is not True or ("partialArn" in resource and not fill):
        return [f"{operation} reads {kinds[0]} from a partial ARN {resource.get('partialArn')!r}, which is not true for a "
                f"type filled by its members"]
    return []


def _conditions_problems(operation: str, kinds: list[str], resource: dict) -> list[str]:
    """What is wrong with the members' values a resource is named `when` or `unless` the request gives."""
    find = resource.get("find") if isinstance(resource.get("find"), list) else []
    for key in ("when", "unless"):
        when = resource.get(key, {})
        if not isinstance(when, dict) or not all(
                key == "unless" and isinstance(path, str) and LISTED_WHEN_RE.match(path) and values == [None]
                or isinstance(path, str) and WHEN_PATH_RE.match(path) and isinstance(values, list)
                and values and all(value is None or isinstance(value, str) for value in values)
                and ("[]" not in path or len(find) == 1 and isinstance(find[0], str)
                     and find[0].startswith(path.split("[]", 1)[0] + "[]."))
                for path, values in when.items()):
            return [f"{operation} names {kinds[0]} {key} {when!r}, which is no member's values"]
    return []


def _read_as_one(path: object, fill: dict) -> bool:
    """Whether a member gives one value as it is read: one that is no list, top-level or a field of a structure, or a
    field of each element of a list of structures that fills a variable, one value for each element."""
    if not isinstance(path, str):
        return False
    if "[]." in path or "{}." in path:
        return bool(FILL_PATH_RE.match(path)) and path in fill.values()
    return bool(FILL_PATH_RE.match(path)) and not path.endswith("[]")


def _statement_problems(actions: object, statements: object, operations: dict,
                        formats: dict[str, dict[str, str]]) -> list[str]:
    """Whether `statementActions` gives each action resource types and `statements` gives each operation's statements
    as requests of those actions on resources of those types, each variable filled from a word or left open."""
    actions = {} if actions is None else actions
    statements = {} if statements is None else statements
    if not isinstance(actions, dict) or not all(
            isinstance(action, str) and OPERATION_RE.match(action) and isinstance(types, list) and types == sorted(types)
            and all(isinstance(kind, str) for kind in types) for action, types in actions.items()):
        return ["statementActions is not each statement action's resource types"]
    if not isinstance(statements, dict):
        return ["statements is not each operation's statements"]
    problems = []
    for operation, by_statement in statements.items():
        if operation not in operations or not isinstance(by_statement, dict) or not by_statement:
            problems.append(f"statements gives {operation!r}, no operation of the file, or no statement of it")
            continue
        for statement, requests in by_statement.items():
            if not isinstance(requests, list) or not requests or not all(
                    _statement_request_ok(request, actions, formats) for request in requests):
                problems.append(f"statements gives {operation} {statement!r} something other than requests of "
                                f"statementActions on resources of the types they act on")
    return problems


def _role_statement_problems(actions: object, role_statements: object,
                             formats: dict[str, dict[str, str]]) -> list[str]:
    """Whether `roleStatements` gives each service's examples as their statements, each a statement as its page writes
    it, and requests of `statementActions` on resources of the types they act on, each variable filled from a name or
    left open."""
    actions = {} if actions is None else actions
    role_statements = {} if role_statements is None else role_statements
    if not isinstance(role_statements, dict) or not isinstance(actions, dict):
        return ["roleStatements is not each service's examples"]
    problems = []
    for namespace, examples in role_statements.items():
        if not isinstance(examples, list) or not examples or not all(
                isinstance(example, dict) and set(example) == {"statements", "requests"}
                and isinstance(example["statements"], list) and example["statements"]
                and all(isinstance(statement, str) and statement for statement in example["statements"])
                and isinstance(example["requests"], list) and example["requests"]
                and all(_statement_request_ok(request, actions, formats) and "partitioned" not in request
                        for request in example["requests"])
                for example in examples):
            problems.append(f"roleStatements gives {namespace!r} something other than examples of statements and "
                            f"requests of statementActions on resources of the types they act on")
    return problems


def _statement_request_ok(request: object, actions: dict, formats: dict[str, dict[str, str]]) -> bool:
    if not isinstance(request, dict) or not {"action", "resources"} <= set(request) <= {"action", "resources",
                                                                                     "partitioned"}:
        return False
    if request["action"] not in actions or request.get("partitioned", True) is not True:
        return False
    namespace = namespace_of(request["action"])
    return isinstance(request["resources"], list) and bool(request["resources"]) and all(
        isinstance(resource, dict) and set(resource) == {"type", "fill"}
        and resource["type"] in actions[request["action"]] and resource["type"] in formats.get(namespace, {})
        and isinstance(resource["fill"], dict) and all(
            variable in set(VARIABLE_RE.findall(formats[namespace][resource["type"]])) - KNOWN_VARIABLES
            and isinstance(word, str) and word for variable, word in resource["fill"].items())
        for resource in request["resources"])


def _response_action_problems(selections: object, operations: dict[str, dict]) -> list[str]:
    """What is wrong with `responseActions`: each operation's selector values, each with another action of its
    namespace and the condition keys of that namespace evaluated on each item."""
    if not isinstance(selections, dict):
        return ["responseActions is not a map of operations"]
    problems = []
    for operation, selected in selections.items():
        prefix = namespace_of(operation) + ":"
        if operation not in operations or not isinstance(selected, dict) or not selected:
            problems.append(f"responseActions gives {operation} no selected actions, or is not an operation's")
            continue
        for value, entry in selected.items():
            action = entry.get("action") if isinstance(entry, dict) else None
            keys = entry.get("keys") if isinstance(entry, dict) else None
            if (action not in operations or action == operation or not action.startswith(prefix)
                    or not isinstance(keys, list) or not keys
                    or not all(isinstance(key, str) and key.startswith(prefix) for key in keys)):
                problems.append(f"responseActions gives {value!r} of {operation} no action and condition keys of its "
                                f"namespace")
    return problems


def _created_problems(operation: str, created: object, types: set[str], formats: dict[str, str]) -> list[str]:
    if not isinstance(created, dict) or set(created) != {"type", "parent", "arn"} or not isinstance(created["arn"], str) \
            or not PATH_RE.match(created["arn"]):
        return [f"{operation} creates {created!r}, which is no type made under a parent's ARN member"]
    if created["parent"] not in types or created["type"] not in formats or created["parent"] not in formats \
            or child_id(formats[created["type"]], formats[created["parent"]]) is None:
        return [f"{operation} creates a {created['type']} under a {created['parent']}, no parent of it its action acts on"]
    return []


def derive(document: dict, data: Path) -> list[str]:
    """Where the resources the file gives differ from what botocore gives for its types and formats."""
    problems: list[str] = []
    groups, values = dimension_rules(document["namespaces"], data)
    if document.get("conditionValueGroups", {}) != groups or document.get("conditionValues", {}) != values:
        problems.append("condition value readers differ from the vendored AWS API reference")
    integers = integer_variables(document["operations"], document["namespaces"], data)
    if document.get("integerVariables", {}) != integers:
        problems.append(f"integerVariables differ from botocore: expected {json.dumps(integers)}")
    slashed = without_leading_slash(document["operations"], document["namespaces"], data, document["arnFormats"])
    if document.get("withoutLeadingSlash", {}) != slashed:
        problems.append(f"withoutLeadingSlash differs from botocore: expected {json.dumps(slashed)}")
    lowered = lowercased_variables(document["operations"], document["namespaces"], data, document["arnFormats"])
    if document.get("lowercasedVariables", {}) != lowered:
        problems.append(f"lowercasedVariables differs from botocore: expected {json.dumps(lowered)}")
    headers = header_arns(document["operations"], document["namespaces"], data)
    if document.get("headerArns", {}) != headers:
        problems.append(f"headerArns differ from botocore: expected {json.dumps(headers)}")
    try:
        keyed = key_resources(document["operations"], document["namespaces"], data, document["arnFormats"])
    except ValueError as e:
        return problems + [str(e)]
    if document.get("keyResources", {}) != keyed:
        problems.append(f"keyResources differ from the vendored sources and botocore: expected {json.dumps(keyed)}")
    try:
        suffixed = suffixed_formats(document["namespaces"], data, document["arnFormats"], document["policyActions"])
    except ValueError as e:
        return problems + [str(e)]
    if document.get("suffixedFormats", {}) != suffixed:
        problems.append(f"suffixedFormats differ from botocore: expected {json.dumps(suffixed)}")
    dry = dry_runs(document["operations"], document["namespaces"], data)
    if document.get("dryRuns", []) != dry:
        problems.append(f"dryRuns differ from botocore: expected {json.dumps(dry)}")
    shaped = record_shapes(document["arnFormats"], data, document["namespaces"], document.get("resourceKeys", {}))
    if document.get("recordShapes", {}) != shaped:
        problems.append(f"recordShapes differ from botocore: expected {json.dumps(shaped)}")
    alternates = alternate_formats(document["arnFormats"])
    if document.get("alternateFormats", {}) != alternates:
        problems.append(f"alternateFormats differ from the ARN format sources: expected {json.dumps(alternates)}")
    parents = tag_parents(document["arnFormats"], document.get("pathFormats", {}))
    if document.get("tagParents", {}) != parents:
        problems.append(f"tagParents differ from the tag inheritance sources: expected {json.dumps(parents)}")
    written = tag_key_formats(document["arnFormats"])
    if document.get("tagKeyFormats", {}) != written:
        problems.append(f"tagKeyFormats differ from the tag key format sources: expected {json.dumps(written)}")
    identity = identity_policy_tag_keys(document.get("resourceTagKeys", {}))
    if document.get("identityPolicyTagKeys", {}) != identity:
        problems.append(f"identityPolicyTagKeys differ from the ABAC key sources: expected {json.dumps(identity)}")
    narrower = narrower_formats(document["arnFormats"], document.get("pathFormats", {}), alternates)
    if document.get("narrowerFormats", {}) != narrower:
        problems.append(f"narrowerFormats differ from the formats: expected {json.dumps(narrower)}")
    unqualified = unqualified_types(document["arnFormats"], document["operations"], document["namespaces"], data)
    if document["unqualified"] != unqualified:
        problems.append(f"the file checks {json.dumps(document['unqualified'])} without a qualifier, the reference "
                        f"and botocore give {json.dumps(unqualified)}")
    minted = minted_types(document["arnFormats"], document["namespaces"], data)
    if document["mintedIds"] != minted:
        problems.append(f"the file gives {json.dumps(document['mintedIds'])} a minted id, botocore's ARN patterns "
                        f"give {json.dumps(minted)}")
    suffixes = minted_suffixes(document["arnFormats"], document["namespaces"], data)
    if document.get("mintedSuffixes") != suffixes:
        problems.append(f"the file gives {json.dumps(document.get('mintedSuffixes'))} a minted suffix, botocore's "
                        f"documentation gives {json.dumps(suffixes)}")
    named = sorted({use["action"] for uses, _ in measured_actions().values() for use in uses})
    if sorted(document["forwardedActions"]) != named:
        problems.append(f"the file records {sorted(document['forwardedActions'])} as forwarded actions, MEASURED "
                        f"names {named}")
    sources = load_statement_sources()
    role_sources = load_role_statement_sources()
    if sorted(document["statementActions"]) != source_actions(sources, role_sources):
        problems.append(f"the file records {sorted(document['statementActions'])} as statement actions, the "
                        f"statement sources name {source_actions(sources, role_sources)}")
    else:
        try:
            statements = statements_for(sources, document["statementActions"], document["arnFormats"])
            role_statements = role_statements_for(role_sources, document["statementActions"], document["arnFormats"])
        except ValueError as e:
            problems.append(str(e))
        else:
            if document["statements"] != statements:
                problems.append(f"the file's statements differ from what its sources give: expected "
                                f"{json.dumps(statements)}")
            if document.get("roleStatements") != role_statements:
                problems.append(f"the file's role statements differ from what their sources give: expected "
                                f"{json.dumps(role_statements)}")
    try:
        routed, path_formats = namespace_routed(
            {operation: {"action": entry["action"], "types": entry["types"]}
             for operation, entry in document["operations"].items()},
            document["arnFormats"], document["namespaces"], data)
    except ValueError as e:
        return problems + [str(e)]
    if document.get("pathFormats", {}) != path_formats:
        problems.append(f"the file gives {json.dumps(document.get('pathFormats', {}))} as route types, the path "
                        f"sources and botocore give {json.dumps(path_formats)}")
    try:
        prefixes = type_id_prefixes(document["namespaces"], document["arnFormats"], {
            operation: entry["types"] for operation, entry in document["operations"].items()}, data)
    except ValueError as e:
        return problems + [str(e)]
    authorized = routed_actions(set(document["namespaces"]))
    if authorized - set(document["operations"]):
        return problems + [f"the file has no {operation}, which the vendored routes of its endpoint authorize"
                           for operation in sorted(authorized - set(document["operations"]))]
    try:
        routes_read = routed_operations(document["arnFormats"], {entry["action"]: entry["types"]
                                                                 for entry in document["operations"].values()},
                                        set(document["namespaces"]))
        dataset = dataset_rows(document["namespaces"], document["arnFormats"],
                               {entry["action"]: entry["types"] for entry in document["operations"].values()}, data)
        granted = granted_in_its_account(document["operations"])
    except ValueError as e:
        return problems + [str(e)]
    for operation, entry in document["operations"].items():
        namespace = namespace_of(operation)
        models = told_apart(load_models(data, set(document["namespaces"][namespace])), operation.split(":", 1)[1])
        if operation in routes_read and not any(operation.split(":", 1)[1] in model.get("operations", {})
                                                for model in models.values()):
            routed_entry = with_in_its_account(routes_read[operation], granted)
            if routed_entry != entry:
                problems.append(f"{operation}: the file gives {json.dumps(entry)}, the vendored routes of its "
                                f"endpoint give {json.dumps(routed_entry)}")
            continue
        expected = with_read_apis(entry_for(
            operation, {"action": entry["action"], "types": entry["types"],
                        **({"actions": entry["actions"]} if "actions" in entry else {})},
            {**document["arnFormats"].get(namespace, {}), **path_formats.get(namespace, {})}, models,
            prefixes[namespace], document["forwardedActions"], routed.get(operation)), operation, models)
        try:
            for read in (routes_read, dataset):
                expected = with_routed(expected, read[operation]) if operation in read else expected
        except ValueError as e:
            problems.append(str(e))
            continue
        expected = with_in_its_account(expected, granted)
        if expected != entry:
            problems.append(f"{operation}: the file has {json.dumps(entry)}, botocore gives {json.dumps(expected)}")
    try:
        routes = inference_routes(document["arnFormats"], document["operations"], data, document["namespaces"])
    except ValueError as e:
        return problems + [str(e)]
    if document.get("routes", {}) != routes:
        problems.append(f"the file gives {json.dumps(document.get('routes', {}))} as the routes of a request using an "
                        f"inference profile, the vendored user guide and botocore give {json.dumps(routes)}")
    try:
        points = access_points(document["arnFormats"], document["operations"], data, document["namespaces"])
    except ValueError as e:
        return problems + [str(e)]
    if document.get("accessPoints", {}) != points:
        problems.append(f"the file gives {json.dumps(document.get('accessPoints', {}))} as what a request through an "
                        f"access point is checked on, the vendored user guide and botocore give {json.dumps(points)}")
    try:
        regions = multi_region_access_points(document["arnFormats"], document["operations"], data,
                                             document["namespaces"], points)
    except ValueError as e:
        return problems + [str(e)]
    if document.get("multiRegionAccessPoints", {}) != regions:
        problems.append(f"the file gives {json.dumps(document.get('multiRegionAccessPoints', {}))} as what a request "
                        f"through a Multi-Region Access Point is checked on, the vendored user guide and botocore give "
                        f"{json.dumps(regions)}")
    return problems


def verify_route_keys(vendored: dict, documents: list[dict]) -> list[str]:
    """Each key a route of the file gives the resources a request using an inference profile reaches (`routes`) that
    the Service Reference no longer lists among the condition keys of the action the operation is checked as, and
    each action a route is checked as of its own that it no longer lists, or lists acting on no resource of the type
    the route reaches."""
    listed = {f"{document['Name']}:{action['Name']}": set(action.get("ActionConditionKeys") or [])
              for document in documents for action in document.get("Actions", [])}
    acted = {f"{document['Name']}:{action['Name']}": {resource["Name"] for resource in action.get("Resources") or []}
             for document in documents for action in document.get("Actions", [])}
    untrue = []
    for operation, entry in vendored.get("routes", {}).items():
        action = vendored["operations"].get(operation, {}).get("action")
        for kind, routes in entry["types"].items():
            for key in sorted({key for route in routes for key in route.get("keys", [])} - listed.get(action, set())):
                untrue.append(f"{operation}: a request using a {kind} gives {key}, which AWS no longer lists for "
                              f"{action}")
            for own, type_ in sorted({(route["action"], route["type"]) for route in routes if "action" in route}):
                if type_ not in acted.get(own, set()):
                    untrue.append(f"{operation}: a route from the type {kind} is checked as {own} on a {type_}, "
                                  f"which AWS no longer lists {own} acting on")
    return untrue


def verify_forwarded(vendored: dict, documents: list[dict]) -> list[str]:
    """What the file records of forwarded actions and AWS no longer gives: each action's type, format and `ViaService`
    key, and its absence from what the reference lists for the operations forwarding it."""
    untrue: list[str] = []
    try:
        actual = forwarded_actions(documents)
    except ValueError as e:
        return [str(e)]
    for action, facts in vendored.get("forwardedActions", {}).items():
        if actual.get(action) != facts:
            untrue.append(f"AWS gives {action} {json.dumps(actual.get(action))}, not {json.dumps(facts)}")
    authorized = authorized_by(documents)
    for operation, entry in vendored["operations"].items():
        listed = sorted({use["action"] for use in entry.get("forwarded", [])} & authorized.get(operation, set()))
        if listed:
            untrue.append(f"AWS now lists {listed} for {operation}: a rule reads those, so MEASURED should not "
                          f"give them")
    return untrue


def verify_statements(vendored: dict, documents: list[dict]) -> list[str]:
    """What the file records of statement actions and AWS no longer gives, and a vendored page AWS has changed."""
    sources = load_statement_sources()
    role_sources = load_role_statement_sources()
    try:
        actual = statement_actions(documents, sources, role_sources)
    except ValueError as e:
        return [str(e)]
    untrue = [f"AWS gives {action} the resource types {actual.get(action)}, not {types}"
              for action, types in vendored.get("statementActions", {}).items() if actual.get(action) != types]
    for operation, source in sorted(sources.items()):
        try:
            changed = fetch_athena_glue_ddl_permissions.stale(source, fetch_athena_glue_ddl_permissions.fetch_url(
                source["_source"]["page"]))
        except (OSError, ValueError) as e:
            raise OSError(f"could not read {source['_source']['page']} ({e})") from e
        if changed:
            untrue.append(f"{source['_source']['page']} no longer gives what {STATEMENT_SOURCES[operation].name} "
                          f"holds for {operation}: run {source['_source']['fetcher']}")
    return untrue


def verify_path_sources() -> list[str]:
    """A vendored path source whose pages AWS has changed."""
    untrue: list[str] = []
    for namespace, source in sorted(load_path_sources().items()):
        pages = source["_source"]["pages"]
        try:
            changed = fetch_apigateway_arn_formats.stale(
                source, *(fetch_apigateway_arn_formats.fetch_url(page) for page in pages))
        except (OSError, ValueError) as e:
            raise OSError(f"could not read {' and '.join(pages)} ({e})") from e
        if changed:
            untrue.append(f"{' and '.join(pages)} no longer give what {PATH_SOURCES[namespace].name} holds for "
                          f"{namespace}: run {source['_source']['fetcher']}")
    return untrue


def verify_sources(sources: dict[str, Path], fetchers: dict) -> list[str]:
    """A vendored source whose pages AWS has changed. A fetcher's `fetch_all` gives its pages in the order its `stale`
    takes them, or by URL, which its `stale` takes whole (`vendored_sources`); a source names its pages as `pages`, or
    as its `page` and those it `also` reads."""
    untrue: list[str] = []
    for namespace, path in sorted(sources.items()):
        source = json.loads(path.read_text(encoding="utf-8"))
        fetcher = fetchers[namespace]
        named = source["_source"].get("pages") or [source["_source"]["page"], *source["_source"].get("also", [])]
        try:
            pages = fetcher.fetch_all()
            changed = fetcher.stale(source, pages) if isinstance(pages, dict) else fetcher.stale(source, *pages)
        except (OSError, ValueError) as e:
            raise OSError(f"could not read {' and '.join(named)} ({e})") from e
        if changed:
            untrue.append(f"{' and '.join(named)} and the pages they link to no longer give what "
                          f"{path.name} holds for {namespace}: run {source['_source']['fetcher']}")
    return untrue


def verify_smithy_source() -> list[str]:
    """The vendored Smithy required actions (`SMITHY_REQUIRED`) when AWS's models now say otherwise."""
    source = json.loads(SMITHY_REQUIRED.read_text(encoding="utf-8"))
    try:
        changed = fetch_smithy_required_actions.stale(source, *fetch_smithy_required_actions.fetch_all())
    except (OSError, ValueError) as e:
        raise OSError(f"could not read {source['_source']['repository']} ({e})") from e
    return [f"{source['_source']['repository']} no longer gives what {SMITHY_REQUIRED.name} holds: run "
            f"{source['_source']['fetcher']}"] if changed else []


def verify_required_type_source() -> list[str]:
    """The vendored required types (`REQUIRED_TYPE_SOURCE`) when the pages they come from now say otherwise."""
    source = json.loads(REQUIRED_TYPE_SOURCE.read_text(encoding="utf-8"))
    try:
        changed = fetch_required_resource_types.stale(source, *fetch_required_resource_types.fetch_all())
    except (OSError, ValueError) as e:
        raise OSError(f"could not read {' and '.join(source['_source']['pages'])} ({e})") from e
    return [f"{' and '.join(source['_source']['pages'])} no longer give what {REQUIRED_TYPE_SOURCE.name} holds: run "
            f"{source['_source']['fetcher']}"] if changed else []


def verify_permission_actions(vendored: dict, documents: list[dict]) -> list[str]:
    """An operation checked as several actions whose actions the Service Reference no longer gives those types."""
    actions = {f"{document['Name']}:{action['Name']}": [resource["Name"] for resource in action.get("Resources") or []]
               for document in documents for action in document.get("Actions", [])}
    return [f"AWS gives {action} the resource types {actions.get(action)}, not {kinds} as {operation} records"
            for operation, entry in sorted(vendored["operations"].items())
            for action, kinds in (entry.get("actions") or {}).items() if actions.get(action) != kinds]


def verify_against(vendored: dict, upstream: dict[str, dict], formats: dict[str, dict[str, str]]) -> tuple[list[str], list[str]]:
    """What the file claims and AWS does not, and the operations AWS has added since."""
    untrue: list[str] = []
    for operation, entry in vendored["operations"].items():
        actual = upstream.get(operation)
        if actual is None:
            untrue.append(f"AWS no longer lists {operation}")
        elif actual["action"] != entry["action"]:
            untrue.append(f"AWS checks {operation} as {actual['action']}, not {entry['action']}")
        elif (actual["types"] or []) != entry["types"]:
            untrue.append(f"AWS gives {entry['action']} the resource types {actual['types']}, not {entry['types']}")
        elif not set(actual["clients"]) <= set(vendored["namespaces"][namespace_of(operation)]):
            untrue.append(f"AWS lists {operation} for {actual['clients']}, which the file does not read")
    for namespace, types in vendored["arnFormats"].items():
        changed = sorted(kind for kind, arn in types.items() if formats.get(namespace, {}).get(kind) != arn)
        if changed:
            untrue.append(f"AWS no longer gives {namespace}'s {', '.join(changed)} the ARN format the file does")
    # A namespace AWS has added is not in the file at all, so only those it says it leaves out are passed over.
    left_out = vendored.get("notCovered", {})
    added = sorted(operation for operation in upstream
                   if namespace_of(operation) not in left_out and operation not in vendored["operations"])
    return untrue, added


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="offline: resources match the pinned botocore")
    parser.add_argument("--verify", action="store_true", help="online: actions, types and formats match AWS")
    parser.add_argument("--source-dir", type=Path, default=None,
                        help="read saved <service>.json reference files instead of fetching them")
    parser.add_argument("--botocore-data", type=Path, default=None, help="botocore data directory")
    parser.add_argument("--output", type=Path, default=OUTPUT, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)

    if args.check or args.verify:
        if not args.output.exists():
            print(f"error: {args.output} does not exist", file=sys.stderr)
            return 1
        try:
            document = json.loads(args.output.read_text(encoding="utf-8"))
        except (OSError, ValueError) as e:
            print(f"error: {_shown(args.output)} could not be read ({e})", file=sys.stderr)
            return 1
        problems = validate(document)
        if not problems and args.check:
            data, _ = resolve_botocore_data(args.botocore_data)
            problems = stale_namespaces(document) + derive(document, data)
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        if problems:
            return 1
        entries = len(document["operations"])
        if args.check:
            print(f"{_shown(args.output)} matches botocore ({entries} operations over "
                  f"{len(document['namespaces'])} namespaces)")
            return 0
        try:
            documents, provenance = fetch_references(args.source_dir)
            listed = checked_actions(documents)
            scopes = rest_scopes(resolve_botocore_data(args.botocore_data)[0])
            upstream = with_rest_operations(listed, documents, {
                client: {operation.split(":", 1)[1] for operation in document["operations"]
                         if namespace_of(operation) == namespace and operation not in listed}
                for client, namespace in scopes.items() if client in document["namespaces"].get(namespace, [])}, scopes)
            formats = arn_formats(documents, set(document["namespaces"]))
            acted = {f"{reference['Name']}:{action['Name']}": [kind["Name"] for kind in action.get("Resources") or []]
                     for reference in documents for action in reference.get("Actions", [])}
            upstream = with_dataset_operations(upstream, dataset_rows(document["namespaces"], formats, acted,
                                                                      resolve_botocore_data(args.botocore_data)[0]))
        except (OSError, ValueError) as e:
            print(f"error: could not read the Service Reference ({e})", file=sys.stderr)
            return 2
        untrue, added = verify_against(document, upstream, formats)
        if document.get("resourceTagKeys", {}) != resource_tag_keys(documents, formats):
            untrue.append("resourceTagKeys differ from AWS Service Reference")
        if document.get("containerTagKeys", {}) != container_tag_keys(documents, formats):
            untrue.append("containerTagKeys differ from AWS Service Reference")
        try:
            if document.get("containerKeys", {}) != container_keys(documents, formats):
                untrue.append("containerKeys differ from AWS Service Reference and the vendored key sources")
        except ValueError as e:
            untrue.append(str(e))
        botocore_data = resolve_botocore_data(args.botocore_data)[0]
        if document.get("responseActions", {}) != response_actions(documents, document["namespaces"], botocore_data):
            untrue.append("responseActions differ from AWS Service Reference and botocore")
        upstream_keys = resource_keys(documents, botocore_data, document["namespaces"])
        if document.get("resourceKeys", {}) != upstream_keys:
            untrue.append("resourceKeys differ from AWS Service Reference and botocore")
        if document.get("recordShapes", {}) != record_shapes(formats, botocore_data, document["namespaces"],
                                                             upstream_keys):
            untrue.append("recordShapes differ from AWS Service Reference and botocore")
        if document.get("madeResourceKeys", {}) != made_resource_keys(documents, botocore_data, document["namespaces"],
                                                                      upstream_keys, document["operations"]):
            untrue.append("madeResourceKeys differ from AWS Service Reference, botocore and AWS's samples")
        if document.get("inheritedKeys", {}) != inherited_keys(documents, document["operations"]):
            untrue.append("inheritedKeys differ from AWS Service Reference and the vendored key rows")
        if document.get("inheritedAs", {}) != inherited_as(documents, document["operations"]):
            untrue.append("inheritedAs differs from AWS Service Reference and the vendored action rows")
        if document.get("policyActions") != policy_actions(documents, set(document["namespaces"])):
            untrue.append("policyActions differ from AWS Service Reference")
        try:
            if document.get("policyConditionKeys") != policy_condition_keys(documents, set(document["namespaces"])):
                untrue.append("policyConditionKeys differ from AWS Service Reference")
        except ValueError as e:
            untrue.append(str(e))
        untrue += verify_route_keys(document, documents)
        untrue += verify_forwarded(document, documents)
        try:
            if document.get("recordForwarded", {}) != record_forwarded(documents, document["operations"],
                                                                        document["namespaces"], botocore_data,
                                                                        document.get("accessPoints", {})):
                untrue.append("recordForwarded differs from AWS Service Reference, botocore and the vendored pages")
        except ValueError as e:
            untrue.append(str(e))
        untrue += verify_permission_actions(document, documents)
        untrue += verify_group_actions(document, documents)
        untrue += verify_api_actions(document, documents)
        if document.get("unreadActions") != unread_actions(documents, document["operations"], *unread_tables(),
                                                           response=document.get("responseActions", {})):
            untrue.append("unreadActions differ from AWS Service Reference and the generated tables")
        try:
            untrue += verify_statements(document, documents)
            untrue += verify_path_sources()
            untrue += verify_sources({**PERMISSION_SOURCES, **ID_EXAMPLE_SOURCES, **ARN_FORMAT_SOURCES,
                                      **TAG_INHERITANCE_SOURCES, **CATALOG_SOURCES},
                                     {**PERMISSION_FETCHERS, **ID_EXAMPLE_FETCHERS, **ARN_FORMAT_FETCHERS,
                                      **TAG_INHERITANCE_FETCHERS, **CATALOG_FETCHERS})
            # A call of its own: Secrets Manager has a permission source too.
            untrue += verify_sources(STEP_SOURCES, STEP_FETCHERS)
            # Keyed by namespace like the sources above, and EC2 has both, so verified apart.
            untrue += verify_sources(SAMPLE_SOURCES, SAMPLE_FETCHERS)
            # A call of its own: DMS has an ARN format source too, which one dict of both would lose.
            untrue += verify_sources(TAG_KEY_FORMAT_SOURCES, TAG_KEY_FORMAT_FETCHERS)
            # A call of its own: RDS has a permission source too.
            untrue += verify_sources(CLI_EXAMPLE_SOURCES, CLI_EXAMPLE_FETCHERS)
            # A call of its own: S3 has a tag inheritance source too.
            untrue += verify_sources(TYPED_TAG_KEY_SOURCES, TYPED_TAG_KEY_FETCHERS)
            # A call of its own: SSM has a permission source too.
            untrue += verify_sources({"ssm": fetch_ssm_conditions.OUTPUT}, {"ssm": fetch_ssm_conditions})
            untrue += verify_sources({"sso": fetch_sso_conditions.OUTPUT}, {"sso": fetch_sso_conditions})
            # EC2's rows are verified with its inherited parameters below.
            untrue += verify_sources({"ram": fetch_ram_conditions.OUTPUT}, {"ram": fetch_ram_conditions})
            # KMS's association source is verified with its other pages (kms-request-shapes-verify).
            untrue += verify_sources({"payment-cryptography": fetch_payment_cryptography_conditions.OUTPUT},
                                     {"payment-cryptography": fetch_payment_cryptography_conditions})
            # A call of its own: RDS has a permission source too.
            untrue += verify_sources(ATTACHED_TAG_KEY_SOURCES, {"rds": fetch_rds_conditions})
            # A call of its own: S3 has a tag inheritance source too.
            untrue += verify_sources(ACCESS_POINT_SOURCES, ACCESS_POINT_FETCHERS)
            untrue += verify_sources(MULTI_REGION_ACCESS_POINT_SOURCES, MULTI_REGION_ACCESS_POINT_FETCHERS)
            untrue += verify_sources(RECORD_FORWARDED_SOURCES, RECORD_FORWARDED_FETCHERS)
            untrue += verify_sources(OWNER_ACCOUNT_SOURCES, OWNER_ACCOUNT_FETCHERS)
            untrue += verify_sources(PRINCIPAL_SOURCES, PRINCIPAL_FETCHERS)
            untrue += verify_sources(VALUE_SOURCES, VALUE_FETCHERS)
            untrue += verify_sources(CONTAINER_KEY_SOURCES, CONTAINER_KEY_FETCHERS)
            untrue += verify_sources(MEMBER_SOURCES, MEMBER_FETCHERS)
            untrue += verify_sources(DIMENSION_SOURCES, DIMENSION_FETCHERS)
            untrue += verify_sources(RESOURCE_POLICY_SOURCES, RESOURCE_POLICY_FETCHERS)
            untrue += verify_sources(ROLE_STATEMENT_SOURCES, ROLE_STATEMENT_FETCHERS)
            # EC2 has sample and ARN format sources too, so verified apart.
            untrue += verify_sources(INHERITED_PARAMETER_SOURCES, INHERITED_PARAMETER_FETCHERS)
            # Under the namespace of the action the source says sending to its endpoint needs.
            served = namespace_of(dataset_events()["endpoint"]["action"])
            untrue += verify_sources({served: DATASET_SOURCE}, {served: fetch_cloudwatch_dataset_events})
            untrue += verify_required_type_source()
            untrue += verify_smithy_source()
        except OSError as e:
            print(f"error: {e}", file=sys.stderr)
            return 2
        for claim in untrue:
            print(f"error: {claim}", file=sys.stderr)
        if untrue:
            print(f"error: {len(untrue)} vendored claim(s) do not hold upstream.", file=sys.stderr)
            return 1
        if added:
            print(f"{_shown(args.output)}: all {entries} operations verified. AWS has since added "
                  f"{len(added)}, so the file is incomplete but not wrong (run without --verify to refresh): "
                  f"{', '.join(added[:10])}{'...' if len(added) > 10 else ''}")
        else:
            print(f"{_shown(args.output)}: all {entries} operations verified against {provenance}, "
                  f"nothing added upstream.")
        return 0

    data, botocore = resolve_botocore_data(args.botocore_data)
    try:
        documents, provenance = fetch_references(args.source_dir)
        document = build(documents, provenance, data, botocore)
    except (OSError, ValueError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    problems = validate(document)
    for problem in problems:
        print(f"error: {problem}", file=sys.stderr)
    if problems:
        return 1
    args.output.write_text(render(document), encoding="utf-8")
    print(f"wrote {_shown(args.output)} ({len(document['operations'])} operations over "
          f"{len(document['namespaces'])} namespaces, from {provenance})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
