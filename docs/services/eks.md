# EKS (Elastic Kubernetes Service)

**Protocol:** REST-JSON  
**Endpoint:** `http://localhost:4566/` (path-routed via JAX-RS)

EKS uses a standard REST API with JSON bodies: not the JSON 1.1 (`X-Amz-Target`) or Query protocol.

## Cluster request IAM conditions

With IAM enforcement enabled, `CreateCluster` evaluates `eks:authenticationMode`,
`eks:bootstrapClusterCreatorAdminPermissions`, `eks:endpointPrivateAccess`, and
`eks:endpointPublicAccess` from the request's `accessConfig` and `resourcesVpcConfig`, and
`eks:kubeApiServerConfig`, `eks:kubeControllerManagerConfig` and `eks:kubeSchedulerConfig` as `true`
where the request carries that control plane configuration.
The generated metadata also maps those keys for `UpdateClusterConfig`, except the
create-only bootstrap flag. Its extraction is covered by resolver tests, not an SDK update lifecycle.
The action-to-key mappings come from AWS's Service Reference and the request paths from
botocore. Omitted attributes remain absent from the IAM context; stored cluster settings
and service defaults do not supply missing request conditions. Generic request-tag
conditions continue to apply alongside these EKS-specific keys.

A `CreateCluster` body is checked against botocore's EKS request shapes, vendored by
`tools/aws/regen_eks_shapes.py`, before it is read. A boolean member given anything but a JSON
boolean or the text `true` or `false`, such as `"endpointPublicAccess": 1`, is refused with
`SerializationException`, so it cannot reach a cluster as `true` while its condition key carries
no value. A structure, list or map of the wrong kind is refused the same way. EKS's own wording
for this error has not been measured; Floci answers as the REST JSON services it was measured on do.

## Deletion waiters and IAM

After deleting an add-on or Fargate profile, a principal with resource-scoped describe
permission receives `ResourceNotFoundException` from its deletion waiter. Floci retains
only the deleted ARN for authorization, so unrelated resource grants and explicit denies
still return `AccessDeniedException`. This metadata follows the configured EKS storage mode;
it is cleared on resource recreation or cluster deletion and is not returned by describe
or list operations. Resource tags are not retained for post-deletion policy conditions.

## Supported Operations

| Operation | Description |
|---|---|
| `CreateCluster` | Create a new EKS cluster |
| `DescribeCluster` | Describe a cluster by name |
| `UpdateClusterVersion` | Move a cluster one Kubernetes minor version up |
| `UpdateClusterConfig` | Update a cluster's endpoint access, subnets and security groups, control plane egress mode, logging, authentication mode, upgrade policy, deletion protection or EKS Auto Mode |
| `ListClusters` | List cluster names with pagination (`maxResults` 1-100 and `nextToken`) |
| `DeleteCluster` | Delete a cluster |
| `CreateAccessEntry` | Create STANDARD, EC2_LINUX or EC2 (EKS Auto Mode) access-entry metadata |
| `DescribeAccessEntry` | Describe an access entry by IAM principal ARN |
| `UpdateAccessEntry` | Set a STANDARD access entry's `username` and `kubernetesGroups` |
| `ListAccessEntries` | List principal ARNs with pagination |
| `DeleteAccessEntry` | Delete access-entry metadata |
| `ListAccessPolicies` | List the access policies EKS offers, with pagination (`maxResults` 1-100 and `nextToken`) |
| `AssociateAccessPolicy` | Associate an EKS access policy and its cluster or namespace scope with a STANDARD or EC2 access entry |
| `ListAssociatedAccessPolicies` | List the access policies associated with an access entry, with pagination |
| `DisassociateAccessPolicy` | Remove an access policy from an access entry |
| `CreatePodIdentityAssociation` | Create a pod identity association between a service account and IAM role |
| `DescribePodIdentityAssociation` | Describe a pod identity association by association ID |
| `ListPodIdentityAssociations` | List pod identity associations in a cluster with optional filtering and pagination |
| `UpdatePodIdentityAssociation` | Update the IAM role, target role, or session tags for a pod identity association |
| `DeletePodIdentityAssociation` | Delete a pod identity association |
| `CreateAddon` | Create an addon for an EKS cluster |
| `DescribeAddon` | Describe an addon by cluster and addon name |
| `ListAddons` | List addon names installed in a cluster with pagination |
| `UpdateAddon` | Update addon configuration, version, or service account role |
| `ListUpdates` | List the ids of the updates made to a cluster, one add-on or one node group, oldest first, with pagination |
| `DescribeUpdate` | Describe an update for an addon, a node group or a cluster's configuration or version |
| `DeleteAddon` | Delete an addon from a cluster |
| `DescribeAddonVersions` | Describe supported addon versions by Kubernetes version or addon name |
| `CreateNodegroup` | Create node group metadata for a cluster |
| `DescribeNodegroup` | Describe a node group by cluster and name |
| `ListNodegroups` | List node group names for a cluster |
| `UpdateNodegroupVersion` | Move a node group to a Kubernetes version, AMI release or launch template version |
| `DeleteNodegroup` | Delete a node group |
| `CreateFargateProfile` | Create Fargate profile metadata for a cluster |
| `DescribeFargateProfile` | Describe a Fargate profile by cluster and name |
| `ListFargateProfiles` | List Fargate profile names for a cluster |
| `DeleteFargateProfile` | Delete a Fargate profile |
| `ListIdentityProviderConfigs` | List a cluster's identity provider configs, always empty since none can be associated |
| `TagResource` | Add tags to a cluster |
| `UntagResource` | Remove tags from a cluster |
| `ListTagsForResource` | List tags on a cluster |

## Access-entry management

`CreateCluster` accepts `accessConfig.authenticationMode` (`CONFIG_MAP`, `API_AND_CONFIG_MAP`, or `API`) and `bootstrapClusterCreatorAdminPermissions`. The API default is `CONFIG_MAP`; access-entry operations require an ACTIVE cluster created with `API` or `API_AND_CONFIG_MAP`.

The access-entry management operations support `STANDARD` (the default), `EC2_LINUX` and `EC2`. STANDARD accepts existing IAM users or roles, including principals in another account. EC2_LINUX requires a role in the cluster account and generates `system:node:{{EC2PrivateDNSName}}`; custom usernames and Kubernetes groups are not accepted for node entries. `EC2`, the type of EKS Auto Mode's node role, accepts roles only and generates `system:node:{{SessionName}}` in the `system:nodes` group; like AWS, it refuses Kubernetes groups, a username or an IAM user with AWS's messages, and access policies can be associated with it. When a cluster's EKS Auto Mode compute capability is turned on, by `CreateCluster` or `UpdateClusterConfig`, Floci makes the node role's `EC2` entry with `AmazonEKSAutoNodePolicy` on the cluster scope, as EKS does, unless the role already has an entry, IAM doesn't have the role, or the cluster's authentication mode is `CONFIG_MAP`. Tags supplied at creation are preserved. Repeating a create with the same client token and normalized parameters returns the existing entry. `UpdateAccessEntry` sets the `username` and the `kubernetesGroups` of a STANDARD entry together, as EKS does: a member the request omits goes back to its default, the generated username or no groups, rather than keeping its value, which is why Terraform's `aws_eks_access_entry` sends both on every update. `modifiedAt` moves while the entry's ARN, type, tags and access policies stay as they were. A new username is checked as on create. An EC2_LINUX or EC2 entry keeps its generated identity and refuses a member that would change it. Listing accepts `maxResults` from 1 to 100 and cluster-specific `nextToken` values.

Access policies are stored with the entries they belong to, and apply in the cluster under IAM enforcement (see [Access entries in the cluster](#access-entries-in-the-cluster)). `policyArn` must be an `arn:<partition>:eks::aws:cluster-access-policy/<name>` ARN in the cluster's partition. The policy name itself is not checked against AWS's list of access policies.

`ListAccessPolicies` returns the 39 access policies a recorded `ListAccessPolicies` answer from us-west-2 lists, in the same code-point order, with each ARN in the request Region's partition (`arn:aws-cn:eks::aws:cluster-access-policy/<name>` in China). The names are vendored in `src/main/resources/eks/access-policies.json`; a policy AWS adds later is listed once that file gains it. The scope `type` is `cluster` (no namespaces) or `namespace` (one or more names; wildcards such as `dev-*` are kept as given, and a repeated name is stored once). Associating a policy that is already associated replaces its scope and keeps its `associatedAt`. Only STANDARD and EC2 entries accept access policies, and deleting an entry removes its policies. Disassociating a policy the entry does not hold succeeds. `ListAccessEntries` accepts `associatedPolicyArn`.

The principal ARN in an access-entry path should be URL-encoded, as the SDKs and the CLI send it. Sent unencoded, a principal whose ARN ends in `/access-policies` (a role named `access-policies`) is read as the access-policies route of the shorter principal before it. A DELETE is a disassociate only when a cluster access policy ARN follows `access-policies`, so an entry with `access-policies` inside its IAM path can always be deleted.

Access entries use EKS storage and retain the IAM principal's stable ID internally. Cluster deletion removes its entries, and a cluster recreated with the same name does not inherit previous entries or pagination tokens.

A cluster created with `API` or `API_AND_CONFIG_MAP` and `bootstrapClusterCreatorAdminPermissions` on (the default) gets the access entry EKS makes for the IAM user or role that created it, as the EKS API reference describes the flag ("Specifies whether or not the cluster creator IAM principal was set as a cluster admin access entry during cluster creation time"): a `STANDARD` entry with the generated username, no Kubernetes groups, and `AmazonEKSClusterAdminPolicy` on the cluster scope. An `UpdateClusterConfig` that moves a `CONFIG_MAP` cluster to `API_AND_CONFIG_MAP` makes it then, as the user guide says ("only the access entry for the original cluster creator is automatically created upon enabling access entries"); the move on to `API` makes none, so an entry deleted in between stays deleted. The policy and its scope come from the vendored access policy permissions (`src/main/resources/aws/eks-access-policy-permissions.json`), which read them from the EKS best practices guide's section on the cluster creator. A cluster a CloudFormation stack creates has for its creator the IAM user or role whose request started the stack operation, a nested stack's being its parent's, as CloudFormation acts for that caller ("By default, CloudFormation uses a temporary session that it generates from your user credentials for stack operations"); Floci assumes no stack service role. A cluster created by a caller that is neither an IAM user nor a role, an account's root user say, gets no creator entry, nor one Cloud Control's `CreateResource` or a stack set's instance creates, and an entry the creator already has is kept as it is. The entry is for the creator as the cluster was created: EKS stores the principal's ID with an entry ("Even though you don't see the IAM principal's roleID or userID for an access entry, Amazon EKS stores it with the access entry"), so a user or role deleted and created again under the same ARN, which has a new ID, gets none.

`CreateAccessEntry` refuses a service-linked role, as the EKS user guide says ("You cannot create access entries where the principal ARN is a service linked role"). A service makes one for its own service-linked role: an Amazon Managed Service for Prometheus scraper of a cluster in `API` or `API_AND_CONFIG_MAP` mode gets a `STANDARD` entry for its role, deleted with the scraper (see [Scrapers](managed-prometheus.md#scrapers)). An entry stored before Floci kept the service's Kubernetes rules with it gets them when the scraper's collector starts again.

### Access entries in the cluster

A k3s API server Floci starts asks Floci's authorization webhook beside the node authorizer and RBAC (`authorization-mode=Node,RBAC,Webhook`). With [IAM enforcement](iam.md#iam-enforcement-mode) on, on a cluster whose authentication mode is `API` or `API_AND_CONFIG_MAP`, the token webhook authenticates an IAM user or role as the identity its `STANDARD` access entry names: the entry's username, with `{{SessionName}}` (the session name, `@` replaced by `-`) and `{{SessionNameRaw}}` rendered for a role session as the user guide describes, and the entry's Kubernetes groups. The uid and extra values are those of aws-iam-authenticator, the authenticator EKS runs (`arn`, `canonicalArn`, `sessionName`, `accessKeyId`, `principalId`), with one more of Floci's own naming the entry. A principal without an entry is not authenticated, nor one deleted and made again under the same ARN, whose unique ID differs, as the user guide says. The account's root user keeps the `system:masters` mapping on its own account's clusters, as IAM enforcement lets it through.

A cluster node started before its API server asked these webhooks authenticates every IAM user or role of the cluster's account as the `system:masters` identity, whatever its entries say. Where access entries decide who callers are (IAM enforcement on, authentication mode `API` or `API_AND_CONFIG_MAP`), Floci replaces such a node on its data volume when it restores the cluster after a restart, as it replaces a node started with other settings, so the cluster's workloads stay and its callers are the identities their entries name from then on.

The authorization webhook allows a request that an access policy associated with the caller's entry allows within its access scope: the whole cluster, or the namespaces it names, where `*` stands for any characters (`dev-*`, as the user guide's example has it). A policy's Kubernetes permissions are the ones the user guide's access policy permissions page lists, vendored in `src/main/resources/aws/eks-access-policy-permissions.json`, and read as RBAC reads a ClusterRole's rules. Several policies add up. A request no policy allows gets no opinion, so RBAC decides it, and the policies add up with what Role and ClusterRole bindings give the entry's username and groups. As in EKS, `kubectl auth can-i --list` shows the RBAC permissions alone, RBAC's privilege-escalation checks count only RBAC unless a policy allows `escalate` or `bind`, and a request impersonating a user or group (`--as`, `--as-group`) is decided by RBAC alone. A change to an entry or its policies applies to the next request the API server asks about; it keeps the webhook's answers for Kubernetes' default times (5 minutes for an allowed request, 30 seconds for another).

The entry Amazon Managed Service for Prometheus makes for a scraper's service-linked role has no access policy; it carries the access entry policy the Prometheus user guide prints (see [Managed Prometheus](managed-prometheus.md)), whose rules the webhook reads on the whole cluster in the same way.

A policy the permissions page describes in words only (such as `AmazonEKSAutoNodePolicy` and the compute, networking, block storage and load balancing policies) gives no permissions here, nor does a row the page limits to some named objects (`argocd-notifications-cm only`). Neither does a policy the page has no section for, such as the EMR, AWS Batch and SageMaker HyperPod ones `ListAccessPolicies` lists: those services' guides describe their policies in words, or give RBAC roles for a setup without access entries, rather than the policy's rules. A k3s container Floci started before this keeps its webhook configuration, with the compatibility behavior, until Floci creates it again.

### EC2 Linux worker authentication

IMDS instance-profile credentials authenticate through a matching `EC2_LINUX` entry as
`system:node:<private-DNS-name>`, or through an EKS Auto Mode node role's `EC2` entry as
`system:node:<instance-ID>` (its `{{SessionName}}`), with `system:bootstrappers` and `system:nodes` groups.
The webhook verifies the signed token, cluster account/region/incarnation, stored role ID,
running EC2 instance, and attached instance profile. Missing/deleted entries, recreated roles,
revoked sessions and terminated instances are rejected without falling back to administrator access.
The existing k3s webhook cache can retain a successful authentication for up to 30 seconds.

New cluster webhook configurations carry the target account, region and creation timestamp in the URL path.
Kubernetes client-go replaces server URL query parameters when sending TokenReview requests, so
worker scope must not depend on those parameters.
Recreate older local clusters before using worker authentication; a legacy unscoped webhook
rejects instance credentials. Obtain fresh IMDS credentials after upgrading so the session
includes the stable role ID.

!!! note "Authentication scope"
    Without IAM enforcement, or in `CONFIG_MAP` mode, non-worker IAM users and ordinary STS sessions retain the existing cluster-admin compatibility behavior on clusters of the account they act in; with it, STANDARD entries and their access policies apply as [Access entries in the cluster](#access-entries-in-the-cluster) describes. The aws-auth ConfigMap and automatic managed-node entries are not read. In `CONFIG_MAP` mode EKS gives `system:masters` to the cluster's creator and lets other principals in through that ConfigMap; as Floci does not read it, every principal of the account keeps cluster-admin there, rather than the creator alone and no way in for the others. Native AL2023 images, bootstrap RBAC/CSR approval, CNI and worker networking are separate requirements for registration and Ready.

```bash
aws --endpoint-url http://localhost:4566 eks create-cluster \
  --name local-nodes --role-arn arn:aws:iam::000000000000:role/cluster \
  --resources-vpc-config '{}' \
  --access-config authenticationMode=API,bootstrapClusterCreatorAdminPermissions=false
# The IAM role must already exist.
aws --endpoint-url http://localhost:4566 eks create-access-entry \
  --cluster-name local-nodes --principal-arn arn:aws:iam::000000000000:role/worker \
  --type EC2_LINUX
```

## Pod Identity Associations

Floci supports the EKS Pod Identity association management plane. You can map a Kubernetes `(namespace, serviceAccount)` pair directly to an IAM role without configuring OpenID Connect (OIDC) identity providers or mutating ServiceAccount annotations.

### Management Plane Operations

- **Creation**: `CreatePodIdentityAssociation` associates a Kubernetes service account in a specific namespace with an IAM role ARN. The referenced IAM role must exist in IAM. A cluster cannot have duplicate associations for the same `(namespace, serviceAccount)` pair (rejected with HTTP 409 `ResourceInUseException`). Requests support idempotency via `clientRequestToken`.
- **Retrieval**: `DescribePodIdentityAssociation` retrieves full association details by cluster name and association ID (`a-` followed by 17 alphanumeric characters).
- **Listing**: `ListPodIdentityAssociations` returns summaries of associations for a cluster, with optional filtering by `namespace` and `serviceAccount`, plus pagination using `maxResults` (1-100) and cluster-bound `nextToken`.
- **Updating**: `UpdatePodIdentityAssociation` modifies the associated `roleArn`, `targetRoleArn`, `disableSessionTags`, or `policy`.
- **Deletion**: `DeletePodIdentityAssociation` removes an association and returns its final metadata. Deleting an EKS cluster automatically purges all of its pod identity associations.

### Credential injection at admission

Floci registers a `MutatingWebhookConfiguration` in every real-mode cluster, scoped to pod `CREATE`. When a pod is created, Floci looks up an association matching the pod's namespace and its `spec.serviceAccountName`. A pod that matches nothing is admitted unchanged.

Injection happens only when the `eks-pod-identity-agent` addon is installed on the cluster, which is what real EKS requires too, or while [EKS Auto Mode](#eks-auto-mode-configuration) compute is on, as AWS pre-installs the agent on Auto Mode clusters. Install it with `CreateAddon` before expecting pods to be mutated. The webhook can't tell which node a pod will run on: in an Auto Mode cluster without the add-on, a pod placed on a node that doesn't run the agent built in (see [Credential endpoint](#credential-endpoint)) is given the URL, but nothing answers it there. So that a pod with IAM roles for service accounts keeps working on every node, a service account with an `eks.amazonaws.com/role-arn` annotation gets that mutation in a cluster that turned compute on after it was created and has no add-on; everywhere else Pod Identity takes precedence, as on AWS.

A matching pod is patched exactly the way real EKS patches it. Every init container and container gets:

| What | Value |
|---|---|
| `AWS_CONTAINER_CREDENTIALS_FULL_URI` | `http://169.254.170.23/v1/credentials` |
| `AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE` | `/var/run/secrets/pods.eks.amazonaws.com/serviceaccount/eks-pod-identity-token` |
| Volume mount | `/var/run/secrets/pods.eks.amazonaws.com/serviceaccount`, read-only, from volume `eks-pod-identity-token` |
| `AWS_ENDPOINT_URL` | Floci's endpoint, as a cluster container reaches it (Floci only) |
| `AWS_ENDPOINT_URL_STS` | The same endpoint (Floci only) |

The volume is a projected service account token with audience `pods.eks.amazonaws.com`, `expirationSeconds: 86400` and path `eks-pod-identity-token`. A name the pod already carries (a volume, a mount, or any of the environment variables) is left as the workload set it.

Real EKS sets neither endpoint variable. Floci adds them so the credentials it hands out are used against Floci, as every container Floci launches already is, instead of being sent to AWS, which rejects them. `AWS_ENDPOINT_URL_STS` is set beside the global variable because the AWS SDK for Go v2 builds the STS client of its web identity provider before it reads `AWS_ENDPOINT_URL`. A pod cannot resolve the Docker host name (`host.docker.internal` lives only in the cluster container's `/etc/hosts`) or, unless the cluster's pods resolve through Floci's embedded DNS (see [DNS resolution](#dns-resolution-and-route-53-private-hosted-zones)), Floci's hostname (k3s replaces a custom Docker network's loopback resolver `127.0.0.11` with a public one, so `localhost.floci.io` answers `127.0.0.1`), so the endpoint is the Docker host address when that is an IP address, as it is when Floci runs in a container. When the Docker host is configured as a name (`FLOCI_DOCKER_HOST_OVERRIDE`), a pod in a cluster whose k3s container hands its pods Floci's embedded DNS gets Floci's hostname (`FLOCI_HOSTNAME`, else `localhost.floci.io`), which that DNS answers, unless it names its own nameservers (`dnsPolicy: None`); any other pod gets no endpoint, and so does every pod when `FLOCI_HOSTNAME` is `localhost`, a `.localhost` name or a loopback address, which a pod resolves to itself. Whether a cluster's pods resolve through Floci's DNS is decided when its container starts or is adopted, as for the webhook URL below: after a Floci restart, pods admitted before the cluster is adopted, and those of a cluster adopted while Floci's DNS server was not up, get no endpoint. A container that sets `AWS_ENDPOINT_URL` itself gets no `AWS_ENDPOINT_URL_STS`, which would override its choice for STS. A container with any `envFrom` source gets no endpoint variable, because its values are unknown at admission and an injected `env` entry would take precedence over them; it still gets the credentials variables.

#### IAM roles for service accounts

The same webhook also makes the IAM roles for service accounts (IRSA) mutation, as the Amazon EKS pod identity webhook does. A pod that gets no Pod Identity mutation, because no association matches it or the agent addon is not installed, is checked for a service account annotated with `eks.amazonaws.com/role-arn`. The webhook is handed only the pod, so Floci keeps each cluster's service accounts, which it reads with `kubectl` in the cluster container every 10 seconds, in the background, and answers a pod from what it last read. A pod of a service account Floci has already read never waits on the node, however busy it is, so a slow `kubectl` does not leave it without its role's settings. A change to a service account reaches pods created after the next read, up to 10 seconds later. A pod of a service account Floci has not read yet, one created since the last read, waits for a read that starts then, within two seconds of the webhook's three; if that read takes longer the pod is left unchanged, with a warning. A read that fails is logged as a warning and keeps what the last one held. A cluster whose container is stopped or removed is not read, so it logs no such warning meanwhile. A service account that is missing or unannotated leaves the pod unchanged. Pod Identity takes precedence, as the upstream webhook's container credentials do, and the two mutations are never made together.

Every init container and container gets:

| What | Value |
|---|---|
| `AWS_ROLE_ARN` | The service account's `eks.amazonaws.com/role-arn` |
| `AWS_WEB_IDENTITY_TOKEN_FILE` | `/var/run/secrets/eks.amazonaws.com/serviceaccount/token` |
| `AWS_STS_REGIONAL_ENDPOINTS` | `regional`, unless the service account sets `eks.amazonaws.com/sts-regional-endpoints: "false"` |
| `AWS_DEFAULT_REGION`, `AWS_REGION` | The cluster's Region |
| Volume mount | `/var/run/secrets/eks.amazonaws.com/serviceaccount`, read-only, from volume `aws-iam-token` |
| `AWS_ENDPOINT_URL`, `AWS_ENDPOINT_URL_STS` | Floci's endpoint, under the rules above (Floci only) |

The volume is a projected service account token with path `token`, audience `sts.amazonaws.com`, and `expirationSeconds` 86400. Floci's STS exchanges a cluster's tokens for `sts.amazonaws.com` alone, so a service account whose `eks.amazonaws.com/audience` names another gets no mutation, with a warning, rather than a token it could not exchange. The service account's `eks.amazonaws.com/token-expiration` overrides the expiry and the pod's overrides that. A value that is not a whole number is ignored, and a shorter one than 600 seconds is raised to 600, the shortest the API server issues. Containers the pod names in its `eks.amazonaws.com/skip-containers` annotation, comma-separated, are left as they are. As upstream, a container that sets either `AWS_ROLE_ARN` or `AWS_WEB_IDENTITY_TOKEN_FILE` gets neither, one that sets either Region variable gets neither, and a volume or mount the pod already has under the name is kept. When that volume is not a projected service account token at path `token`, or a container mounts it elsewhere, the container gets no `AWS_ROLE_ARN` or `AWS_WEB_IDENTITY_TOKEN_FILE`, which would name a token it does not have. Like upstream, the webhook reads only `env` for values the container sets, so its entries take precedence over the same names an `envFrom` source holds. The region variables are what the SDK needs to call STS; the token is exchanged at Floci's STS as described under [IRSA](#irsa-iam-roles-for-service-accounts).

### Credential endpoint

On EKS the Pod Identity Agent answers on `169.254.170.23:80` on every node while the `eks-pod-identity-agent` add-on is installed. Floci makes that address answer in the cluster container while the add-on is stored, with NAT rules that send requests for it straight to Floci's credentials endpoint (`GET /v1/credentials`), so nothing is installed or run in the node. A `PREROUTING` rule takes the pod network's requests (the cluster's pod CIDR) and an `OUTPUT` rule the node's own, which is where `hostNetwork` pods' come from. The node's masquerade rule (flannel's) carries the answers back. Workloads reach this endpoint using the injected `AWS_CONTAINER_CREDENTIALS_FULL_URI` environment variable, passing their projected token in the `Authorization` header (`Authorization: <token>` or `Authorization: Bearer <token>`).

The rules follow the add-on, and on [EKS Auto Mode](#eks-auto-mode-configuration)'s nodes, which run the agent built in as AWS pre-installs it on Auto Mode clusters, compute:

- `CreateAddon` for `eks-pod-identity-agent` adds them, replacing any an earlier Floci left for the address.
- `DeleteAddon` removes them. With `preserve=true` they stay, since EKS leaves the agent running on the cluster then.
- When the cluster container starts or a Floci restart adopts it, Floci adds them while the add-on is stored and otherwise removes any it finds. So after a `DeleteAddon` with `preserve=true`, the address answers only until the next restart.
- A cluster node that carries Auto Mode's `eks.amazonaws.com/compute-type: auto` label has them without the add-on, and `UpdateClusterConfig` turning compute on adds them. Turning compute off leaves them until the node next starts or is adopted, as after a `DeleteAddon` with `preserve=true`, since the add-on store can't tell a preserved agent from none. A cluster that turned compute on later keeps its node as it was, so that node still follows the add-on.
- The cluster's node has them while [Auto Mode block storage](#storage-classes) is on, whatever the add-on, for the EBS CSI controller Floci runs there, which takes the cluster role's credentials from the address.

The cluster's worker nodes, EC2 instances tagged `kubernetes.io/cluster/<name>=owned` in the cluster's account and Region (as Auto Mode and managed node groups launch them), get the same rules in their own network namespace: whenever an instance's namespace comes up (at launch, when it starts again, after a reboot), and on every `CreateAddon` and `DeleteAddon` above for the ones running. A node Auto Mode launched (tagged `aws:ec2:managed-launch=eks-auto`) has them without the add-on. Their rules send requests to the address the instance reaches Floci at, Floci's address on the instance's VPC network when Floci is on it (as the instance's IMDS relay does), else the Docker host, and take requests from the cluster's pod CIDR. Floci puts them in from its network helper image (`floci.network.security-group-enforcement.helper-image`), in the instance's namespace or its firewall helper's, as it programs the instance's VPC routes, so the instance needn't be privileged; a worker's rules are put in in the background, so neither the cluster's node, an add-on call nor the instance's launch waits for them. As on AWS, security groups don't filter the node's requests to the Pod Identity address.

Each of these also retires the `socat` relay an older Floci ran for the address in the node, with its loopback address and its rule in the `FLOCI-LINK-LOCAL` chain, so the relay can't answer once the rules are removed.

The rules need `iptables` in the node, which the stock `rancher/k3s` image has, and they are only set up with `floci.services.eks.pod-identity-webhook` and TLS on (see below), since pods get the credentials URL only from the webhook. Floci's host name is resolved inside the node, from its `/etc/hosts` (where `host.docker.internal` lives on Linux) or else through DNS, first as it is and then under the search domains of the node's resolver.

The credentials endpoint performs the following validations:
1. Validates token format and extracts the issuer URL without verifying signatures yet.
2. Identifies the matching EKS cluster by comparing the token issuer URL to cluster OIDC issuer URLs.
3. Validates the token signature against the cluster OIDC public key, confirming the token is unexpired and carries audience `pods.eks.amazonaws.com`.
4. Extracts the subject claim (`system:serviceaccount:<namespace>:<serviceAccount>`) and looks up the pod identity association for the cluster, namespace, and service account.
5. Confirms the associated IAM role still exists under the ARN the association names. A role that was deleted, or recreated under another path, gets `400 AccessDeniedException` and no credentials.
6. Issues temporary session credentials (`ASIA...`) for the associated IAM role and returns them in standard AWS container credentials format (`AccessKeyId`, `SecretAccessKey`, `Token`, `AccountId`, `Expiration`).

#### TLS is required

Kubernetes only accepts an `https` `clientConfig.url` on a `MutatingWebhookConfiguration`, together with a `caBundle` the API server trusts. Floci serves HTTP with the default `floci.tls.enabled=false`, so the webhook is skipped with a warning in that case and pods start unmutated. Set `FLOCI_TLS_ENABLED=true` to get injection; the `caBundle` is then what `GET /_floci/ca.pem` serves: Floci's local CA, after the certificates in the `floci.tls.cert-path` file when Floci serves a certificate of your own.

The API server also checks that the certificate names the webhook URL's host, so the URL uses a host the certificate Floci serves names. When the cluster resolves through Floci's embedded DNS (`FLOCI_SERVICES_EKS_EMBEDDED_DNS`, with the cluster on a Docker network that reaches Floci's DNS server, as it does by default with Floci in a container), that is Floci's hostname: `FLOCI_HOSTNAME`, or `localhost.floci.io`, both of which the self-signed certificate covers. Otherwise it is the host other containers reach Floci on: `host.docker.internal` when Floci runs natively, which the self-signed certificate also covers, or Floci's container IP, which it does not. When the certificate does not name that host, as with a certificate of your own issued for other names, pod identity injection is not available: the webhook is skipped with a warning naming the host, and pods start unmutated. To get it, have the API server call Floci by a name the certificate covers: with embedded DNS, set `FLOCI_HOSTNAME` to that name; without it, point `FLOCI_DOCKER_HOST_OVERRIDE` at it. The self-signed certificate covers `FLOCI_HOSTNAME` too.

The webhook carries `failurePolicy: Ignore`, and Floci admits the pod unchanged on any internal error, so a webhook that cannot be registered or cannot be reached never prevents a pod from being created. Registration failures log a warning and leave the cluster running.

The manifest is written into the cluster's k3s server manifests directory (`/var/lib/rancher/k3s/server/manifests`) before the container starts, so k3s applies it as the API server comes up. Floci writes it again when it adopts the cluster's surviving container after a restart, so the URL and `caBundle` follow Floci's current address and certificate. An adopted node keeps the resolvers it was created with, so its URL names Floci's hostname only when the node was created with Floci's DNS server, at the address that server has now. The cluster's data volume keeps the manifest, and the webhook k3s registered from it, across restarts and replaced containers, so when the webhook is skipped Floci writes a manifest that holds no objects, and k3s deletes the webhook an earlier start registered.

## Addon management

Floci supports the EKS cluster addon management plane for AWS SDKs and Terraform (`aws_eks_addon` resource).

### Supported operations

- **Creation**: `CreateAddon` creates an addon on an ACTIVE cluster. Supported addons are `vpc-cni`, `coredns`, `kube-proxy`, `eks-pod-identity-agent`, `aws-ebs-csi-driver`, and `amazon-cloudwatch-observability`. If `addonVersion` is omitted, the default version compatible with the cluster Kubernetes version is resolved automatically. Referenced `serviceAccountRoleArn` must exist in IAM. Idempotency is supported via `clientRequestToken`.
- **Retrieval**: `DescribeAddon` returns the complete addon resource shape, including ARN, cluster name, version, status (`ACTIVE`; `CREATING` for `vpc-cni` until the node serves the ENIConfig kind), health issues, tags, service account role ARN, configuration values, pod identity associations, owner, and publisher.
- **Listing**: `ListAddons` lists installed addon names with pagination (`maxResults` and `nextToken`).
- **Updating**: `UpdateAddon` updates the addon version, configuration values, service account role ARN, or resolve-conflicts strategy. It returns an `Update` tracking object and updates the addon metadata.
- **Update tracking**: `DescribeUpdate` describes the status of an addon update (such as an in-place addon version update queried by Terraform).
- **Deletion**: `DeleteAddon` marks the addon as `DELETING` and removes it from the cluster. Deleting a cluster automatically cleans up all associated addons.
- **Pod Identity Agent**: while `eks-pod-identity-agent` is installed, `169.254.170.23:80` answers in the cluster container and on its worker nodes, as described under [Credential endpoint](#credential-endpoint). EKS Auto Mode's nodes answer without it.
- **VPC CNI custom networking**: while `vpc-cni` is installed, the `eniconfigs.crd.k8s.amazonaws.com` kind is installed in the cluster, as the add-on's manifest does on AWS, so a chart that creates `ENIConfig` objects applies. `CreateAddon` answers `CREATING` while the cluster has a node, and `DescribeAddon` moves the add-on to `ACTIVE` once the node serves the kind (a few seconds); `UpdateAddon` keeps it `CREATING` until then. If copying the manifest into the node failed, `DescribeAddon` tries again while the add-on is `CREATING`. `DeleteAddon` without `preserve` removes the kind again. A kind left by `preserve` is not kept when the node starts again.
- **Supported versions**: `DescribeAddonVersions` queries the addon version catalog with optional filtering by `addonName` and `kubernetesVersion`, supporting pagination. As in AWS, a `kubernetesVersion` filter also limits each version's `compatibilities` to that Kubernetes version. The catalog in `src/main/resources/eks/addon-versions.json` holds the parts of AWS's `DescribeAddonVersions` answer that Floci serves, for every Kubernetes version Floci can run; `make eks-addons-sync` regenerates it from `DescribeAddonVersions` with any AWS account's credentials.

### Metadata recording only

Addons in Floci are recorded metadata only. Creating or updating an addon does not install or reconcile Kubernetes DaemonSets, Deployments, or custom resources inside the cluster container. The effects inside it are the Pod Identity address of `eks-pod-identity-agent`, which Floci forwards itself rather than by running the agent, and the `ENIConfig` kind of `vpc-cni`.

## Cluster security group

When an EKS cluster is created with a VPC (either specified directly or resolved from subnets), Floci provisions a dedicated EC2 cluster security group and populates its ID in `cluster.resourcesVpcConfig.clusterSecurityGroupId` on both `CreateCluster` and `DescribeCluster` responses.

### Naming convention and description

The generated security group name follows the AWS pattern:

```
eks-cluster-sg-<cluster-name>-<suffix>
```

where `<suffix>` is an 8-character random hexadecimal string. The security group description is set to:

```
EKS created security group applied to ENI that is attached to EKS Control Plane master nodes, as well as any managed workloads.
```

### System tags

Floci tags the cluster security group with the standard AWS system tags:

- `Name`: `eks-cluster-sg-<cluster-name>-<suffix>`
- `kubernetes.io/cluster/<cluster-name>`: `owned`
- `aws:eks:cluster-name`: `<cluster-name>`

### Lifecycle management and rules

- **Creation**: The security group is created in the resolved cluster VPC when the cluster is created. Both real and mock clusters receive a security group. If a cluster is created without any VPC or subnets, `clusterSecurityGroupId` is omitted from the response. If a caller explicitly provides a `resourcesVpcConfig.vpcId` that does not exist in EC2, the request is rejected with `InvalidParameterException` (HTTP 400).
- **Deletion**: When the cluster is deleted via `DeleteCluster`, Floci deletes the associated cluster security group from EC2. If the security group was already removed out-of-band, the deletion succeeds idempotently without error.
- **Backfill**: Existing persisted clusters that were created before this feature receive an auto-generated cluster security group during startup backfill if their VPC is present.
- **Node network interface**: A node holding an address in the cluster's first subnet has a primary network interface there, at that address, and the node instance and its interface hold the cluster security group, as an EKS node's interface does. The AWS Load Balancer Controller reads the group there to open a target's ports. `DescribeInstances` and `DescribeNetworkInterfaces` report the interface (see [EC2 cluster node instances](ec2.md#cluster-node-instances)), and the group cannot be deleted while the node holds it. Deleting the cluster ends the node in EC2 as terminating it would, so the group goes with the cluster.
- **Rules**: In accordance with AWS EKS behavior, the cluster security group includes a self-referencing inbound rule allowing all traffic from members of the same security group to enable control plane and node communication, a self-referencing outbound rule for Elastic Fabric Adapter (EFA) traffic, and the standard EC2 outbound rule.

## Custom control-plane and node arguments (emulator affordance)

Floci allows callers to pass custom flags to k3s server components when creating an EKS cluster via resource tags. This is an emulator affordance with no direct AWS equivalent, intended for testing configurations that require custom kubelet or control plane flags in local environments.

### Tag formats

Custom arguments are supplied as tags in `CreateCluster`:

- Prefixed flag tag: `floci:kubelet-arg:<flag>=<value>` or `floci:kubelet-arg:<flag>` with tag value set to `<value>` (for example, `floci:kubelet-arg:max-pods` = `250`).
- Plural tag: `floci:kubelet-args` with tag value set to a JSON array of flag strings (for example, `["max-pods=250", "image-gc-high-threshold-percent=80"]`) or newline-separated lines.
- Singular tag: `floci:kubelet-arg` with tag value set to `<flag>=<value>`.

The supported component prefixes correspond to k3s server argument flags:
- `kubelet` (`--kubelet-arg`): worker node kubelet settings.
- `kube-apiserver` or `apiserver` (`--kube-apiserver-arg`): Kubernetes API server settings.
- `kube-controller-manager` or `controller-manager` (`--kube-controller-manager-arg`): controller manager settings.
- `kube-scheduler` or `scheduler` (`--kube-scheduler-arg`): scheduler settings.
- `kube-cloud-controller-manager` (`--kube-cloud-controller-manager-arg`): cloud controller manager settings.

### Common examples

- **Kubelet capacity**: `floci:kubelet-arg:max-pods=250` raises the pod ceiling on the local node.
- **Kubelet garbage collection**: `floci:kubelet-args` = `["image-gc-high-threshold-percent=70", "image-gc-low-threshold-percent=50"]`.
- **API server feature gates**: `floci:kube-apiserver-arg:feature-gates=CSIStorageCapacity=true`.
- **Controller manager single-node tuning**: `floci:kube-controller-manager-arg:leader-elect=false`.

### Collision rules and Floci-managed arguments

Floci manages a specific set of flags required for container networking, IAM authentication, audit logging, and topology emulation. Passing a conflicting value or modifier (such as `+=` or `-=`) for any of these flags causes `CreateCluster` to reject the request with `InvalidParameterException` (HTTP 400).

Floci manages the following 19 flags:
- Kubelet:
  - `provider-id`: manages EC2 worker node identity.
  - `node-labels`: manages topology zones, instance types, and nodegroup labels. Nodegroup labels merge directly into this managed argument rather than through the passthrough.
  - `system-reserved`: manages memory and CPU reservations.
  - `kube-reserved`: manages kubelet resource allocations.
  - `eviction-hard`: manages memory pressure thresholds.
  - `register-with-taints`: manages worker node taints configured on managed nodegroups.
- API server:
  - `authentication-token-webhook-config-file`: manages worker IAM authentication.
  - `authentication-token-webhook-version`: token webhook protocol version.
  - `authentication-token-webhook-cache-ttl`: webhook cache duration.
  - `authorization-webhook-config-file`: manages access policy authorization.
  - `authorization-webhook-version`: authorization webhook protocol version.
  - `service-account-issuer`: IRSA OIDC discovery issuer URL.
  - `service-account-key-file`: IRSA public signing key.
  - `service-account-signing-key-file`: IRSA private signing key.
  - `audit-policy-file`: EKS control plane audit policy.
  - `audit-log-path`: audit log destination.
  - `audit-log-maxage`: audit log retention days.
  - `audit-log-maxbackup`: audit log file rotation count.
  - `audit-log-maxsize`: audit log rotation size.

### Refused arguments

The following flags are refused outright because they conflict with the k3s embedded SQLite (kine) engine or bypass API server RBAC authorization. Floci sets the authorizers itself (`authorization-mode=Node,RBAC,Webhook`, see [Access entries in the cluster](#access-entries-in-the-cluster)):
- `storage-backend`
- `etcd-servers`
- `authorization-mode`
- `authorization-config`

### Error handling and tag stripping

- **Malformed arguments**: If an argument tag is blank, contains control characters, or cannot be parsed, Floci logs a warning and proceeds with cluster creation.
- **Tag privacy and immutability**: All `floci:*` tags are stripped from public responses and are not returned by `DescribeCluster` or `ListTagsForResource`. Modification via `TagResource` after creation is rejected with `ValidationException`.

## Encryption and logging configuration

EKS clusters support configuring KMS envelope encryption for secrets and control plane logging export.

### Encryption configuration

`CreateCluster` accepts an `encryptionConfig` array specifying the encryption provider for Kubernetes resources:

```json
{
  "encryptionConfig": [
    {
      "resources": ["secrets"],
      "provider": {
        "keyArn": "arn:aws:kms:us-east-1:000000000000:key/12345678-1234-1234-1234-123456789012"
      }
    }
  ]
}
```

- **Supported resources**: Only `["secrets"]` is supported by AWS EKS. Specifying any other resource or leaving resources empty causes `InvalidParameterException` (HTTP 400).
- **Provider**: `provider.keyArn` must be non-empty.
- **Cardinality**: AWS allows at most one encryption configuration entry. Specifying more than one causes `InvalidParameterException` (HTTP 400).
- **Omission**: When omitted at creation time, `encryptionConfig` is not populated and is omitted from `DescribeCluster` responses (null or omitted, no synthetic default).
- **Scope**: Floci stores and returns the encryption configuration faithfully. Envelope encryption of Secrets at the Kubernetes storage layer and KMS cryptographic operations are out of scope.

### Logging configuration

`CreateCluster` accepts control plane logging configuration in `logging.clusterLogging`:

```json
{
  "logging": {
    "clusterLogging": [
      {
        "types": ["api", "audit"],
        "enabled": true
      }
    ]
  }
}
```

- **Supported log types**: The valid EKS log types are `api`, `audit`, `authenticator`, `controllerManager`, and `scheduler`. Specifying an unrecognized type causes `InvalidParameterException` (HTTP 400).
- **Response normalization**: AWS EKS always returns the status of all five log types. Enabled types are returned first (`enabled: true`), followed by disabled types (`enabled: false`).
- **Changing logging later**: A logging change made through `UpdateClusterConfig` is stored and returned by `DescribeCluster`; it is read when a cluster's container is started or adopted, when the control plane log stream and audit follower are attached and the audit flags are given to the API server, so it does not change what a running cluster exports.
- **Subnets, security groups and egress**: `UpdateClusterConfig` applies a named `resourcesVpcConfig.subnetIds` (at least two distinct subnets, all in the cluster's VPC) or `securityGroupIds` (at most five) as a `VpcConfigUpdate`; naming both in one request is one `VpcConfigUpdate`, not refused. `controlPlaneEgressMode` is applied as a `ControlPlaneEgressUpdate`: Floci stores and returns it, but it does not change the emulated networking. Once `CUSTOMER_ROUTED`, it cannot return to `AWS_MANAGED`. Like EKS, a request making more than one of these (or an endpoint access change) is refused with `Only one type of update can be allowed.` `controlPlaneEgressMode` must be `AWS_MANAGED`, `CUSTOMER_ROUTED` or `CUSTOMER_ISOLATED` on create and update; `CreateCluster` keeps it, and `DescribeCluster` reports `AWS_MANAGED` when none was given. Resubmitting the stored subnets or security groups is recorded as an update, as EKS does.
- **ListUpdates**: lists a cluster's updates whatever its status. Naming both `nodegroupName` and `addonName` is refused with `Only one of nodegroupName, addonName and capabilityName can be specified.`, and an unknown node group or add-on is `ResourceNotFoundException` (`The requested resource does not exist.`). A cluster not held is `No cluster found for name: <name>.` (with the final period) on every operation.
- **Deletion protection**: `CreateCluster` and `UpdateClusterConfig` accept `deletionProtection`, which `DescribeCluster` returns; `DeleteCluster` is refused with `InvalidRequestException` while it is on.
- **Version updates**: `UpdateClusterVersion` moves a cluster to the next Kubernetes minor version. It answers with an `InProgress` `VersionUpdate` while the cluster is `UPDATING`; Floci pulls the k3s image of the new version, replaces the cluster's container on the same data volume, so the cluster's objects stay, and reports the update `Successful` and the cluster `ACTIVE` once the new API server answers. The API server does not answer during the swap, unlike on EKS. When the image cannot be pulled or the new container cannot be started, the old one is kept and the update is `Failed`; when the new container is not ready after 15 minutes, the update and the cluster are `FAILED`. A cluster with no container (mock mode, or no Docker daemon) is updated at once. Skipping a minor version, a version Floci has no k3s image for, and an update that would leave a node group more than three minor versions behind are refused, and so is a cluster whose container does not run the version it reports, as one created without a version, and an `image-template` without `%s`; the add-ons and node groups keep their versions, as on EKS. `force` is accepted and has nothing to override, as Floci runs no upgrade insights.
- **Node group version updates**: `UpdateNodegroupVersion` changes the `version`, `releaseVersion` and `launchTemplate` a node group reports. It answers with an `InProgress` `VersionUpdate` that is already `Successful` when it is next read. No node is replaced and no pod is drained: a cluster has one shared node, which runs the control plane's version from the cluster update on and keeps its labels, `eks.amazonaws.com/nodegroup-image` included, until its container is replaced. Without a `version` the node group moves to the newest release of the version it is on. A version newer than the cluster's or more than three behind it is refused, and so is going back further than the version before the cluster's, and a `releaseVersion` of another Kubernetes version (Bottlerocket releases do not name one). A node group created with a launch template can move to another version of that template; one with a custom AMI can only be updated so, to a template version that names an AMI, without `version` or `releaseVersion`, and one without a custom AMI cannot move to a template version that names one. `$Latest` and `$Default` are reported as the version number they stood for. `force` is accepted and has nothing to override. `ListUpdates` and `DescribeUpdate` find the update only with `nodegroupName`.
- **Refused updates**: `UpdateClusterConfig` moves the authentication mode one step forward only (`CONFIG_MAP`, `API_AND_CONFIG_MAP`, `API`), and refuses an endpoint or logging update that changes nothing, as EKS does.
- **Default logging**: When omitted or empty at creation time, Floci returns all five log types disabled in a single entry (`enabled: false`).
- **Backfill**: Existing persisted clusters created before this feature was introduced are automatically backfilled on startup with default disabled logging.
- **CloudWatch Logs delivery**:
  - When the `api` log type is enabled on a cluster, Floci creates the CloudWatch Logs log group `/aws/eks/<cluster-name>/cluster` and streams control plane container output to a log stream named `kube-apiserver-<hash>`, where `<hash>` is the first 32 characters of the container ID.
  - When the `audit` log type is enabled on a cluster, Floci configures k3s with the Amazon EKS control plane audit policy, writes audit logs to `/var/log/audit.log` inside the container, and streams audit records to a log stream named `kube-apiserver-audit-<hash>`. Audit records are available in CloudWatch Logs and are not echoed to the Floci console.
  - When both `api` and `audit` are enabled, both streams are created and populated under `/aws/eks/<cluster-name>/cluster`. When neither is enabled, no log group or streams are created.
- **Component streams deviation**: AWS EKS provisions separate log streams for each component (`kube-apiserver-*`, `kube-apiserver-audit-*`, `kube-controller-manager-*`, `kube-scheduler-*`, `authenticator-*`). Because Floci runs clusters on k3s, which embeds the Kubernetes API server, controller manager, and scheduler within a single process, control plane container logs are delivered to the single `kube-apiserver-<hash>` stream when `api` is enabled, and API server audit logs are delivered to `kube-apiserver-audit-<hash>` when `audit` is enabled. Other control plane log types (`authenticator`, `controllerManager`, `scheduler`) do not provision separate streams.
- **Authenticator logs**: Authenticator webhook authentication events are logged directly by Floci.

## Upgrade policy

`CreateCluster` accepts `upgradePolicy.supportType`, `STANDARD` or `EXTENDED`, and `CreateCluster` and
`DescribeCluster` return it. A cluster created without one reports `EXTENDED`, the policy AWS gives new clusters, and
so does a cluster Floci stored before it kept the policy, as AWS gave existing clusters extended support as well.
`UpdateClusterConfig` changes it, alone in its request as EKS requires, and answers with a `Successful`
`UpgradePolicyUpdate` whose `UpgradePolicy` parameter holds the policy as JSON, `{"supportType":"STANDARD"}`, as AWS
records it. Any other support type is refused with `InvalidParameterException`.

`STANDARD` is refused for a version past its end of standard support, as on AWS. Floci keeps the Amazon EKS
Kubernetes release calendar's end of standard support for each version it serves, and treats a newer version as in
standard support. Both refusals are `InvalidParameterException`:

- `CreateCluster`: "The requested Kubernetes version "1.30" is only supported under extended support. Please change
  the supportType to extended support to create the cluster."
- `UpdateClusterConfig`: "The Kubernetes version "1.30" is not in standard support. Please update the cluster to a
  version in standard support to change the supportType"

`EXTENDED` is accepted on any version. A cluster created without a version is treated as in standard support, since
the version AWS gives such a cluster is, although Floci reports 1.29 for it. Floci does not upgrade a `STANDARD`
cluster when its version reaches the end of standard support, and it records an update that names the policy the
cluster already has.

In CloudFormation, `AWS::EKS::Cluster` creates the cluster with its `UpgradePolicy` and updates it in place. A
template that drops `UpgradePolicy` returns the cluster to `EXTENDED`, and a stack rollback restores the policy. A
cluster a stack created before Floci kept the policy gets the one its template declares on the stack's next update.

## EKS Auto Mode configuration

`CreateCluster` accepts EKS Auto Mode's configuration, and `CreateCluster` and `DescribeCluster` return it as it
was given: `computeConfig` (`enabled`, `nodePools` and `nodeRoleArn`), `storageConfig.blockStorage.enabled` and
`kubernetesNetworkConfig.elasticLoadBalancing.enabled`.

```json
{
  "computeConfig": {
    "enabled": true,
    "nodePools": ["general-purpose", "system"],
    "nodeRoleArn": "arn:aws:iam::000000000000:role/AmazonEKSAutoNodeRole"
  },
  "storageConfig": {"blockStorage": {"enabled": true}},
  "kubernetesNetworkConfig": {"elasticLoadBalancing": {"enabled": true}}
}
```

As on AWS, the compute, block storage and load balancing capabilities are enabled together or not at all. A
request that enables some of them and not the others is refused with `InvalidParameterException` ("For EKS Auto
Mode, please ensure that all required configs, including computeConfig, kubernetesNetworkConfig, and
blockStorage are all either fully enabled or fully disabled."), and a capability the request leaves out counts
as not enabled. A `computeConfig` that names node pools without a `nodeRoleArn` is refused with
`InvalidParameterException` ("When Compute Config nodeRoleArn is null or empty, nodePool list cannot be
populated"), and one that names a `nodeRoleArn` without node pools with `InvalidParameterException` ("When
Compute Config nodeRoleArn is not null or empty, nodePool value(s) must be provided."). A `computeConfig` with
neither is accepted, as AWS accepts it for Auto Mode without its built-in node pools.

`UpdateClusterConfig` turns Auto Mode on or off for an existing cluster and changes its node pools, taking
`computeConfig`, `storageConfig` and `kubernetesNetworkConfig.elasticLoadBalancing` together as one update, which
it records as an `AutoModeUpdate`. A member the request leaves out keeps its stored value, and while compute stays
on, a `computeConfig` without `nodeRoleArn` keeps the cluster's role, which can't change while it is on. The
`kubernetesNetworkConfig` may also carry the cluster's current `ipFamily` and `serviceIpv4Cidr`, as the Terraform
AWS provider sends them; another value for either is refused, as Floci doesn't change them. A request that changes
nothing is refused with `InvalidRequestException` ("No changes needed for EKS Auto Mode configuration provided").

In CloudFormation, `AWS::EKS::Cluster` creates its cluster with `ComputeConfig`, `StorageConfig` and
`KubernetesNetworkConfig.ElasticLoadBalancing`, and an update changes them in place through `UpdateClusterConfig`:
a property the template drops is read as disabled, and a stack rollback puts the configuration before back.

With IAM enforcement on, `CreateCluster` checks `iam:PassRole` on the cluster role, passed to
`eks.amazonaws.com`, and not yet on the node role. AWS's Service Reference lists both `ec2.amazonaws.com` and
`eks.amazonaws.com` for the roles `CreateCluster` passes, and does not say which one the node role goes to.

Floci acts on the configuration as EKS does:

- **Compute.** Turning it on gives the node role its `EC2` access entry with `AmazonEKSAutoNodePolicy` (see
  [Access-entry management](#access-entry-management)). While it is on, the cluster has the `NodePool`
  (`karpenter.sh/v1`) and `NodeClass` (`eks.amazonaws.com/v1`) kinds, the `default` NodeClass (the node role's name,
  the cluster's subnets and security group) and the built-in `general-purpose` and `system` NodePools
  `computeConfig.nodePools` names, as Auto Mode makes them: on-demand c, m and r instances of generation 5 and later,
  `amd64` (`system` also `arm64`, with a `CriticalAddonsOnly` `NoSchedule` taint), expiring after 336 hours. A pool
  `UpdateClusterConfig` drops is removed. In a cluster created with Auto Mode compute, the cluster's node carries Auto
  Mode's `eks.amazonaws.com/compute-type: auto` label, so workloads that select Auto Mode nodes run on it. A cluster
  that turns compute on later keeps its node as it was, without the label, as Auto Mode leaves the nodes a cluster
  already has: a DaemonSet kept off Auto Mode nodes, such as the EBS CSI driver's node plugin, keeps running there. Pods
  it can't take get nodes of their own (see [Auto Mode nodes](#auto-mode-nodes)). As AWS pre-installs the EKS Pod
  Identity Agent on Auto Mode clusters, Pod Identity works without the `eks-pod-identity-agent` add-on while compute is
  on: pods are given the credentials URL, and Auto Mode's nodes answer on its address (see
  [Credential endpoint](#credential-endpoint)).
- **Block storage.** While it is on, claims of a StorageClass naming `ebs.csi.eks.amazonaws.com` get EC2 volumes
  from Auto Mode's EBS CSI driver, which Floci runs in the cluster's node (see [Storage classes](#storage-classes)).
- **Load balancing.** While it is on, Services get Network Load Balancers (see
  [Auto Mode load balancing for Services](#auto-mode-load-balancing-for-services)) and Ingresses Application Load
  Balancers (see [Auto Mode load balancing for Ingresses](#auto-mode-load-balancing-for-ingresses)).

[#8914](https://github.com/floci-io/floci/issues/8914) plans the rest.

### Auto Mode nodes

While compute is on, a pod the scheduler can't place on any node, the cluster's own included, gets one, as Auto Mode
launches nodes on AWS. Floci checks every 10 seconds.

- **Pool.** The pod goes to the first NodePool, by `weight` then name, with an instance type the pool's requirements
  allow, whose node the pod's `nodeSelector`, required node affinity and tolerations accept, and that fits its CPU and
  memory requests in what a node of the type offers pods: its CPU less the EKS AMI's kube reservation tiers, its
  memory less 11 MiB per pod plus 255 MiB and the 100 MiB eviction threshold, as Karpenter sizes it. A type whose node would take the pool's nodes, joined or joining, past its `limits` (`cpu`,
  `memory`, `nodes`) is left out, as AWS stopped at two 2-vCPU nodes for a pool limited to 4 vCPUs, so a pod such a
  pool can't take goes to the next pool, or waits. A requirement on a label Floci doesn't give its nodes (a GPU count, say) is left out. A pod one of
  the pool's schedulable nodes has room for, joined or still joining, waits for the scheduler instead. A joined
  node's room is its `status.allocatable` CPU, memory and pods less its pods' requests (sidecars included); one still
  joining has what its instance type offers pods and 110 pods. A cordoned node, one with a taint of its own the pod
  doesn't tolerate, or one with a pod that the pod's required anti-affinity on `kubernetes.io/hostname` keeps it
  apart from (either pod's, counting pods placed on it in the same pass) has none; anti-affinity on another topology
  key isn't modelled; a node in a zone the pod's zone spread constraint refuses has none either (see Zone spread); the taints a node carries while it starts (`node.kubernetes.io/not-ready` and the
  like) don't count in the 3 minutes after its launch, as Karpenter counts a starting node.
- **Zone spread.** A pod's `topologySpreadConstraints` on `topology.kubernetes.io/zone` that the scheduler enforces
  (`whenUnsatisfiable: DoNotSchedule`, the default) count the pods their `labelSelector` names in the pod's namespace,
  in each zone where a node the pod could run on is, as the scheduler counts them. A node in a zone where the pod would
  make that zone's count exceed the fewest by more than `maxSkew` has no room for it, and its new node goes to the
  zone of the pool's NodeClass that keeps within `maxSkew` with the fewest such pods, as Karpenter spreads them, so
  pods spread over zones get a node in each. `ScheduleAnyway` constraints, those on another key (`kubernetes.io/
  hostname` among them), `minDomains`, `matchLabelKeys` and the node affinity and taint policies aren't modelled.
- **Volumes.** A pod must also meet the required node affinity of each PersistentVolume bound to its claims (a generic
  ephemeral volume's claim is `<pod>-<volume>`), as Karpenter reads a bound volume's topology, so its node goes to the
  zone its volumes are in: an EBS volume's `topology.ebs.csi.eks.amazonaws.com/zone` (or the self-managed driver's
  `topology.ebs.csi.aws.com/zone`) is read as `topology.kubernetes.io/zone`, as Karpenter normalizes it. A volume pinned
  to a named node (`matchFields`, or a hostname a new node doesn't carry) gets the pod no new node. Consolidation counts
  a pod as fitting only on a node its volumes could be attached to. A claim not bound yet asks nothing; a
  StorageClass's `allowedTopologies` isn't modelled.
- **Instance.** One node a pool and pass (one a zone for pods that spread over zones), of the smallest type in the instance type catalog with at least 2 vCPUs
  whose architecture has a recommended image with a registering kubelet, and that fits all of the pool's waiting pods and the DaemonSet pods that would run on it (by their node selector,
  required node affinity and tolerations, against its labels and region), or else the largest of them. A node still joining has room for its
  DaemonSet pods taken too. AWS picked a 2-vCPU `c6a.large` for a pod of
  100m CPU. It is launched in a subnet of the pool's NodeClass, in the zone the pods ask for if they do, with its
  security groups, the instance
  profile `eks-<region>-<cluster>-<number>` (path `/eks/<region>/<cluster>/`) holding the NodeClass's role, and the
  tags Auto Mode sets (measured): `eks:eks-cluster-name` and `aws:eks:cluster-name`, `eks:kubernetes-node-pool-name`,
  `eks:kubernetes-node-class-name`, `kubernetes.io/cluster/<cluster>: owned` and `aws:ec2:managed-launch: eks-auto`.
  AWS's instance also carries its EC2 Fleet's and launch template's IDs, which Floci doesn't have.
- **Data volume.** Beside the image's root volume, the instance gets the NodeClass's `ephemeralStorage` as its data
  volume at `/dev/xvdb`, as Auto Mode's launch templates map it (measured): an encrypted gp3 volume of its `size`
  (rounded up to whole GiB), `iops` and `throughput` (80 GiB, 3000 and 125 when unset), with its `kmsKeyID` when
  given, deleted with the instance. The NodeClass kind refuses an `ephemeralStorage` outside Auto Mode's limits with
  the patterns, bounds and defaults of AWS's own NodeClass kind: a `size` of 1 to 59000Gi, 64000G, 58Ti or 64T, `iops`
  of 3000 to 80000 and `throughput` of 125 to 2000. Where Floci backs EBS volumes with block devices (see
  [EC2](ec2.md)), the node finds it as a block device before its user data runs, and formats and mounts it itself, as
  Auto Mode's own image does, so its containers, images and pod data take that volume's size rather than the host's
  disk.
- **Image.** The EKS optimized Amazon Linux 2023 image of the cluster's Kubernetes version and the node's
  architecture, the one a managed node group of that version runs. AWS runs its own EKS Auto Mode image, which Floci
  doesn't have. When the [image catalog](ec2.md) maps that image to one whose `kubeletRegistersNode` is on, pods
  really run on the node, and their logs, exec and port-forward work: the API server dials the kubelet directly (a
  cluster node started before it did, with Auto Mode compute on, is replaced on its data volume when Floci restores
  the cluster),
  the node's `certificateAuthority` carries both the cluster's CA and the client CA k3s signs the API server's
  kubelet certificate with (EKS's one CA signs both), and Floci approves the kubelet's
  `kubernetes.io/kubelet-serving` CertificateSigningRequest when it names only that node and its instance's ID,
  private DNS name or private address, as EKS approves it. Such a node offers its instance type's CPU and memory, as
  an Auto Mode node does: a guest shares the Docker host's kernel, so its kubelet sees the host's CPUs and memory,
  and the node's `NodeConfig` reserves the difference as `systemReserved` (Floci's own setting, read from the Docker
  host, less what nodeadm's CPU tiers take from the host's cores beyond the type's own; none when the host is no
  bigger than the type), with nodeadm's usual reservations on top. When the recommended AMI has no worker
  image whose kubelet registers a node, Auto Mode does not launch it for a pending pod. An Auto Mode instance
  already joined without a kubelet gets a synthetic Ready node that is cordoned and tainted
  `io.floci.eks/no-kubelet:NoSchedule` and offers zero allocatable pod slots, so the scheduler cannot put pods on it even if they tolerate every taint. Other joined
  instances without a kubelet keep the synthetic registration described in
  [Node metadata](#node-metadata-and-aws-outcome-alignment).
- **Node.** The instance joins the cluster through its EKS bootstrap user data (a nodeadm `NodeConfig`), as any
  instance does. Its `apiServerEndpoint` is the API server's address in the cluster's VPC (the cluster node's
  address in its subnet, port 6443), as an EKS private endpoint answers inside the VPC: the endpoint
  `DescribeCluster` returns is the one Floci publishes for clients outside it, which the instance can't reach. Its
  kubelet flags (`--node-labels`, `--register-with-taints`) register the node with its pool's labels and taints,
  so no pod the taints keep off lands there first; Floci's own Ready node for a joined instance honours those flags
  too. The labels are: `karpenter.sh/nodepool`,
  `eks.amazonaws.com/compute-type: auto`, `node.kubernetes.io/instance-type`, `karpenter.sh/capacity-type`, and the
  `eks.amazonaws.com/instance-*` category, generation, family, size, CPU and memory labels. The node is named by its
  instance ID (`i-0123456789abcdef0`), as are its `kubernetes.io/hostname` label, as AWS names Auto Mode's nodes; its
  `InternalDNS` and `Hostname` addresses keep the private DNS name (`ip-10-0-1-10.ec2.internal`). An image whose own
  kubelet registers the node is told so too: the `NodeConfig` turns on nodeadm's `InstanceIdNodeName` feature gate,
  and the node authenticates as `system:node:<instance-id>`.
- **Empty nodes.** A node that runs no workload (DaemonSet and static pods aside) and that no pending pod is counting
  on is removed once it has been empty for its pool's `disruption.consolidateAfter`, as Auto Mode's consolidation
  removes it: it is tainted `karpenter.sh/disrupted:NoSchedule`, as Karpenter marks a node it removes, and unless
  the scheduler bound a pod to it meanwhile, it is drained (`kubectl drain`, so a pod that tolerates the taint and
  arrived late is evicted, its disruption budget kept; on Floci's own Ready node, which has no kubelet to finish a
  pod's shutdown, evicted pods go at once), its node is taken out and its instance terminated. A node a removal
  that was called off or failed left with the taint, and that isn't being removed, has it taken off by the next pass. AWS removed an empty node within 90
  seconds. A pool whose `consolidateAfter` is `Never` keeps its nodes. Each pass removes no more of a pool's nodes
  than its disruption budgets that cover emptiness allow (a percentage is of its joined nodes, as Karpenter leaves
  out nodes not yet initialized), less its nodes already not Ready or being deleted (a percentage rounded up, 10% without a budget; one whose
  `reasons` leave out `Empty` doesn't count); a budget with a `schedule` is
  left out, as Floci doesn't model its window. How long a node has been empty is kept in memory, so a restart starts
  the wait again.
- **Underutilized nodes.** In a pool whose `disruption.consolidationPolicy` is `WhenEmptyOrUnderutilized` (the default,
  as on Karpenter) or `Balanced` (Auto Mode's built-in pools', read as `WhenEmptyOrUnderutilized`), a node whose
  workload pods have stayed the same for the pool's `consolidateAfter` is consolidated, as AWS consolidated it within
  about 90 seconds of a 30-second `consolidateAfter`. When its pods fit on the pool's other Ready nodes, it is tainted,
  drained and removed as an empty node is, and its pods are placed again there. Otherwise, when a smaller instance type
  the pool allows (fewer vCPUs, or as many and less memory) has room for every one of its pods, a node of that type is
  launched for them, and the old node goes once the new one is joined and Ready, as AWS launched the replacement first.
  As Karpenter does, the old node is tainted `karpenter.sh/disrupted:NoSchedule` before the launch, so no new pod lands
  on it meanwhile, and counts against its pool's budget until it goes; a pool replaces one node at a time. What it
  begins on is checked once, before the taint and the launch, as Karpenter validates a command once. Once the new node
  is Ready, a pod that can't be evicted (annotated `karpenter.sh/do-not-disrupt`, pinned to it, or covered by a
  PodDisruptionBudget that allows no disruption) holds the old node, still tainted, until a later pass can drain it, as
  it holds a node's termination on Karpenter. When the new node never joins or isn't Ready within 10 minutes (as
  Karpenter gives a replacement), the replacement is called off: the old node stays, uncordoned if a failed drain left
  it cordoned, and its taint is lifted, and the new node, empty, goes as an empty node does. One node of a pool a pass,
  a finished replacement among them, and only while no pod waits for room; a node removed earlier in the pass has no
  room for another's pods. A node stays while one of its pods is annotated `karpenter.sh/do-not-disrupt: "true"`, or
  pinned to named nodes, or covered by a PodDisruptionBudget that allows no disruption now (`status.disruptionsAllowed`
  0), as AWS kept it ("Pdb prevents pod evictions"). The budgets that cover `Underutilized` count as those covering
  `Empty` do for empty nodes, so a budget of `nodes: "0"` for that reason keeps underutilized nodes while empty ones
  still go. A `WhenEmpty` pool consolidates only empty nodes. How long a node's pods have stayed the same, and the
  replacements under way, are kept in memory.
- **Deleted pools.** The nodes of a NodePool that is deleted (or being deleted, held by its NodeClaims), or that
  `UpdateClusterConfig` drops, are tainted, drained and removed the same way, whatever they run, as Karpenter removes
  them. A pool being deleted launches nothing more. So is the node of a NodeClaim that is deleted (`kubectl delete
  nodeclaim`), as deleting a claim is how Karpenter removes a node; the claim goes once its instance has.
  The node of an Auto Mode instance that is terminated (one that registered while its instance was being
  terminated, say), by its provider ID, is deleted by the next pass, while EC2 keeps the instance, an hour as on AWS, with compute on or
  off.
- **NodeClaim.** Each node has a `NodeClaim` (`karpenter.sh/v1`), as on AWS: named after its pool with five
  characters (`general-purpose-kw46r`) no other instance's claim has, and found again by its `status.providerID`
  (`aws:///<zone>/<instance-id>`), as Karpenter matches a claim to its instance (an instance launched before by an
  older Floci keeps the `karpenter.sh/nodeclaim` tag that named its claim, which still does), owned by its NodePool and held by the `karpenter.sh/termination` finalizer,
  labelled as its node, with the pool's requirements (plus the chosen instance type, the pool and the NodeClass), its
  pods' requests, and the pool's `expireAfter` and `terminationGracePeriod` (336h and 24h0m0s when the pool doesn't
  say, as on AWS). Its status says `Launched` once the instance is up, then, once the node joins, `Registered`,
  `Initialized` and `Ready`
  (as the node's own Ready), with the node's name, capacity and allocatable, kept in step as they change. It goes
  with its instance, Karpenter's finalizer taken off (other finalizers stay). Once it has lived its `expireAfter`,
  counted from its creation, it is deleted, whatever the pool's disruption budgets, as AWS expired a `5m` pool's
  claims five minutes in, a `nodes: "0"` budget aside; its node then goes as a deleted claim's does, and its pods get
  another. No claim lives more than 21 days, Auto Mode's documented maximum node lifetime, which `expireAfter` can
  only shorten: a claim whose `expireAfter` is `Never`, or longer than that, still goes at 21 days. The NodePool kind
  refuses such a pool with the rules and messages AWS's NodePool kind has: an `expireAfter` of `Never` ("expireAfter
  may not be set to Never"), or an `expireAfter` and `terminationGracePeriod` that come to more than 21 days ("the sum
  of expireAfter and terminationGracePeriod may not exceed 21 days", with "(defaulted to 24h)" when the pool names no
  grace period), so the largest `expireAfter` with the default grace period is `480h`. A pool without an
  `expireAfter` is stored with `336h`, and one that isn't a duration or `Never` is refused by its pattern. A claim that couldn't be made is made
  on a later pass. Floci touches only the claims labelled `app.kubernetes.io/managed-by: eks`. `kubectl get
  nodeclaims` shows the type, capacity type, zone, node and readiness, as Karpenter's columns do.
- **Pool status.** Each pool's `status.resources` (`cpu`, `memory`, `pods`, `nodes`) and `status.nodes` say what its
  joined nodes have, the sum of their capacity, as AWS shows them. Its `status.conditions` are those Karpenter writes:
  `ValidationSucceeded`, `NodeClassReady` (`False` with `NodeClassNotFound` while the pool's NodeClass doesn't exist)
  and `Ready`, `True` when both are (else `False` with `UnhealthyDependents`), each with the pool's generation as its
  `observedGeneration` and keeping its `lastTransitionTime` while its status stays, so tools that read a NodePool's
  `Ready` condition, such as Argo CD's health check, see the pool ready. Floci doesn't run Karpenter's runtime
  validation, so `ValidationSucceeded` is always `True`, and it doesn't write `NodeRegistrationHealthy`. Conditions of
  other types on the pool stay as they are. The status is written only when it changes, against the pool's
  `resourceVersion` as Floci read it, so a pool changed in between is written on the next pass.
- **Removal.** Turning compute off terminates the cluster's Auto Mode instances and takes their nodes out of it.
  Deleting the cluster terminates them, waits up to a minute for them to finish terminating, as they hold the
  cluster security group deleted next (one that doesn't fails the delete, which can be retried), and deletes the
  instance profiles made for it.

Each node is a managed instance, as on AWS: its `Operator` names `eks.amazonaws.com`, and a plain
`DescribeInstances` or `DescribeInstanceStatus` leaves it out (see [EC2](ec2.md#managed-instances)).
A NodeClaim's requirements name only the instance type chosen, where AWS lists every type that would do. Auto Mode
consolidates by price, replacing a node with a cheaper one and moving pods to nodes of other pools too; Floci picks a
smaller type, as its catalog has no prices, and moves a node's pods only within its pool.

### Auto Mode load balancing for Services

While a cluster has the load balancing capability on (`kubernetesNetworkConfig.elasticLoadBalancing.enabled`), a
Service of type `LoadBalancer` whose `loadBalancerClass` is `eks.amazonaws.com/nlb` gets a Network Load Balancer in
one cluster subnet per Availability Zone. Role tags take precedence: `kubernetes.io/role/elb` selects public subnets
and `kubernetes.io/role/internal-elb` selects private subnets (tag value `1` or empty). If no cluster subnet has the
role tag for the load balancer's scheme, selection falls back to its route table: a route to an internet gateway
makes the subnet public; subnets with an applicable table and no such route are private. A subnet uses its explicitly
associated route table or the VPC main table.
The [AWS guide](https://docs.aws.amazon.com/eks/latest/userguide/auto-configure-nlb.html) describes role tags.

Subnet selection happens when a load balancer is created. Existing NLBs retain their subnets after an upgrade. A new
or recreated Service stays pending if no eligible subnet is found, and Floci retries selection on later reconciliation
passes after its tags or routes change.

```yaml
apiVersion: v1
kind: Service
metadata:
  name: web
  annotations:
    service.beta.kubernetes.io/aws-load-balancer-scheme: internet-facing   # internal when left out
spec:
  type: LoadBalancer
  loadBalancerClass: eks.amazonaws.com/nlb
  selector:
    app: web
  ports:
  - port: 80
    targetPort: 8080
```

Each TCP port gets a target group on the Service's NodePort, with the cluster's node registered by instance ID and a
TCP health check, and a listener on the Service port. Once the node is registered, the load balancer's DNS name is
written to the Service's `status.loadBalancer.ingress[0].hostname`. The load balancer, its listeners and target
groups are deleted with the Service, with the cluster, and when the cluster's load balancing is turned off. Floci
checks the cluster's Services every 10 seconds, and each check makes whatever a Service's ports are missing, so a
port added later gets its listener and a changed NodePort its target group. The load balancers and target groups carry
the tags Auto Mode sets, `eks:eks-cluster-name` and `service.eks.amazonaws.com/stack` (the only keys
`AmazonEKSLoadBalancingPolicy` lets it set), and Floci takes as its own only those it named for the Service.

UDP and SCTP ports get no listener, as Floci's load balancers serve TCP and HTTP only, and a Service with no TCP
NodePort, such as one with `allocateLoadBalancerNodePorts: false`, gets no load balancer.

On AWS, `eks.amazonaws.com/nlb` is the cluster's default class, so a Service that names no class gets one too. In
Floci it does once the cluster's node runs without k3s's own ServiceLB, which would otherwise answer it with the
node's address: a node started while load balancing is on, as one of a cluster created with it, runs without
ServiceLB. ServiceLB is a k3s server flag, so when `UpdateClusterConfig` turns load balancing on or off, Floci
replaces the cluster's node on the same data volume, to start without or with ServiceLB, and the cluster's pods
restart, as they do on AWS, where [turning it off](https://docs.aws.amazon.com/eks/latest/userguide/auto-disable.html)
terminates Auto Mode's instances. A restored node whose ServiceLB disagrees with the cluster is replaced the same way.
On a node without ServiceLB, a Service of no class with only UDP ports gets no load balancer, as Floci's load
balancers don't forward UDP. A Service of another class, such as the AWS Load Balancer Controller's
`service.k8s.aws/nlb`, is left to its controller.

### Auto Mode load balancing for Ingresses

While a cluster has the load balancing capability on, Floci installs the `IngressClassParams` kind
(`eks.amazonaws.com/v1`), as Auto Mode does, and an Ingress whose IngressClass names the `eks.amazonaws.com/alb`
controller, or that names no class while such a class is the default, gets an Application Load Balancer, as
[on AWS](https://docs.aws.amazon.com/eks/latest/userguide/auto-configure-alb.html). Auto Mode creates no
IngressClass; create one:

```yaml
apiVersion: eks.amazonaws.com/v1
kind: IngressClassParams
metadata:
  name: alb
spec:
  scheme: internet-facing        # internal when left out
---
apiVersion: networking.k8s.io/v1
kind: IngressClass
metadata:
  name: alb
spec:
  controller: eks.amazonaws.com/alb
  parameters:
    apiGroup: eks.amazonaws.com
    kind: IngressClassParams
    name: alb
```

- **Load balancer.** Named `k8s-<namespace>-<name>-<hash>`, with the scheme and subnets (`subnets.ids`) of the class's
  `IngressClassParams`, else the `alb.ingress.kubernetes.io/scheme` annotation and one cluster subnet per Availability
  Zone tagged `kubernetes.io/role/elb` for an internet-facing ALB or `kubernetes.io/role/internal-elb` for an internal
  ALB (tag value `1` or empty). When no cluster subnet carries that scheme's role tag, it uses the same route-table
  fallback as Services. As in ELBv2, it needs two subnets in two Availability Zones; an Ingress that can't have one is
  logged and the others are served. An Ingress whose class names `IngressClassParams` that aren't there is logged and
  its load balancer left as it is, as the Load Balancer Controller fails it: the annotations don't stand in for the
  class's settings.
- **Listener and rules.** An HTTP listener on port 80, whose default answers a fixed 404 (`text/plain`), or forwards
  to the Ingress's `defaultBackend`. Each path of each rule becomes a listener rule, in order: a `Prefix` path `/` is
  the path pattern `/*`, as AWS makes it, another `Prefix` path `/p` is `/p` and `/p/*`, and an `Exact` path is itself;
  a rule's `host` adds a host header condition. The rules are ordered as the AWS Load Balancer Controller orders them:
  the Ingress's rules as listed, and within each, `Exact` paths first, then `Prefix` paths longest first, then
  `ImplementationSpecific` ones as listed.
- **Target groups.** One per backend Service port, of the Ingress's target type: the class's
  `IngressClassParams.targetType`, else the `alb.ingress.kubernetes.io/target-type` annotation, else `ip`, Auto Mode's
  default. An `ip` group registers the Service's ready endpoints, from its EndpointSlices, at their pod addresses and
  ports, and follows them as pods come and go. An `instance` group sits on the Service's NodePort, with the cluster's
  node registered by instance ID. Each has an HTTP health check on the traffic port at the
  `alb.ingress.kubernetes.io/healthcheck-path` annotation's path (`/` by default), every 15 seconds with a 5 second
  timeout. A target group's type can't change, so an Ingress that changes type gets new groups and its old ones are
  deleted once its rules have moved.
- **Tags and status.** The tags Auto Mode sets: `eks:eks-cluster-name`, `ingress.eks.amazonaws.com/stack`
  (`<namespace>/<name>`) and `ingress.eks.amazonaws.com/resource`. Once the load balancer can serve (at once for
  target type `ip`, once the node is registered for `instance`), its DNS name is written to the Ingress's
  `status.loadBalancer.ingress[0].hostname`. Floci checks every 10 seconds, sets the rules again when the Ingress
  changes, and deletes the load balancer with the Ingress, with the cluster, and when load balancing is turned off.

Floci's load balancers reach pods only on the [VPC pod network](#vpc-pod-network)
(`FLOCI_SERVICES_EKS_VPC_POD_NETWORK=true`), where pods hold addresses of the node's VPC prefixes: only endpoints at
those addresses, or at the node's own (`hostNetwork` pods), are registered. What counts is the pod network the
running node was started with, so a node that holds prefixes but fell back to k3s's network, or leaves the pod
network to an external CNI, is treated as not on it. Elsewhere, an Ingress of target type `ip` is served as
`instance`, through its Services' NodePorts, which is logged once, and a route whose Service has no NodePort (a
`ClusterIP` Service) is left out with a warning. When the EndpointSlices can't be read, the `ip` target groups keep
their targets for that pass and the other Ingresses are served as usual. New pods are registered before gone ones
are deregistered, so a rollout never empties a group. Only HTTP on port 80 is
served: HTTPS listeners, certificates and the other `IngressClassParams` fields are kept but not applied.
Floci's load balancers share one address, so a TCP listener needs its local port to itself
([Elastic Load Balancing](elb.md)): while a `LoadBalancer` Service of the cluster serves TCP port 80, an Ingress's
ALB is made and its address written, but its listener serves no traffic until that Service's listener is gone.

## Node group inputs

`CreateNodegroup` accepts the full documented input set and stores every member, so `CreateNodegroup` and `DescribeNodegroup` both return exactly what was supplied.

### Scalar and collection inputs

`nodegroupName`, `nodeRole`, `subnets`, `version`, `releaseVersion`, `amiType`, `capacityType`, `diskSize`, `instanceTypes`, `scalingConfig`, `labels`, `tags`, and `clientRequestToken`. Several of these receive an AWS-shaped default when omitted: `capacityType` becomes `ON_DEMAND`, `amiType` becomes `AL2_x86_64`, `diskSize` becomes `20`, `instanceTypes` becomes `["t3.medium"]`, `version` is inherited from the cluster, and `releaseVersion` becomes the release of the recommended EKS optimized AMI for that version and AMI type, the `<patch version>-<build date>` value SSM publishes under its `recommended/release_version` (see [SSM](ssm.md#public-ami-parameters)). A node group whose launch template names a custom AMI reports that AMI id instead, as AWS does, and an AMI type the image catalog has no recommended AMI for, such as Bottlerocket or Windows, keeps `<version>-eks-1`.

### Structured inputs

`launchTemplate`, `remoteAccess`, `taints`, `updateConfig`, `nodeRepairConfig`, and `warmPoolConfig` are recorded as supplied and echoed back verbatim, including nested members:

```json
{
  "nodegroupName": "my-nodegroup",
  "nodeRole": "arn:aws:iam::000000000000:role/eks-node-role",
  "subnets": ["subnet-123"],
  "launchTemplate": {
    "id": "lt-0a1b2c3d4e5f60718",
    "version": "3"
  },
  "remoteAccess": {
    "ec2SshKey": "my-keypair",
    "sourceSecurityGroups": ["sg-0123456789abcdef0"]
  },
  "taints": [
    {"key": "dedicated", "value": "gpu", "effect": "NO_SCHEDULE"}
  ],
  "nodeRepairConfig": {"enabled": true},
  "warmPoolConfig": {"enabled": true, "minSize": 2, "poolState": "Stopped"}
}
```

- **Omission**: When a structured input is not supplied, it is omitted from `CreateNodegroup` and `DescribeNodegroup` responses rather than serialized as an explicit `null`. The exception is `updateConfig`, which receives the AWS default of `{"maxUnavailable": 1}`.
- **Validation**: When `launchTemplate` is supplied, Floci validates it against EC2. Requests must specify either `id` or `name`, but not both; supplying neither or both is rejected with `InvalidParameterException` (HTTP 400). The template and requested version (defaulting to the template's default version when omitted) must exist in EC2, otherwise the request is rejected with `InvalidParameterException` (HTTP 400). The other structured inputs (`remoteAccess`, `taints`, `nodeRepairConfig`, `warmPoolConfig`) are not validated against external resources.
- **No backfill**: Node groups created before this was supported genuinely had no launch template, taints, remote access, node repair config, or warm pool config, so there is nothing to reconstruct. They continue to omit those members, which is the correct answer for them.

### Launch template user data execution

When a node group specifies a `launchTemplate`, Floci resolves the launch template from EC2 (by ID or name, and version) and executes any provided user data inside the cluster's running k3s container. If the referenced launch template carries no user data, execution is skipped.

- **Execution target**: Floci runs one k3s container per cluster. Launch template user data executes inside this cluster container via `docker exec`.
- **Single-container mapping rule**:
  - The first node group specifying user data executes its scripts in the container.
  - Subsequent node groups on the same cluster with identical user data skip execution as a no-op.
  - Subsequent node groups on the same cluster with differing user data log a warning and skip execution without failing the node group.
- **Timing and tradeoffs**: User data runs post-start when `CreateNodegroup` is invoked. Because the k3s process is already running, bootstrap configurations requiring pre-kubelet drop-ins (such as `/etc/rancher/k3s/config.yaml`) cannot be reloaded dynamically without restarting the container.
- **Failure handling**: If any user data script exits with a non-zero status or times out (30-minute limit), the node group status is set to `CREATE_FAILED` and `health.issues` is populated with code `NodeCreationFailure`, the failure message, and the node group name in `resourceIds`.
- **Differences from EC2**: Scripts run inside the existing shared k3s container rather than an isolated VM instance. Other launch template settings (AMI, instance type, block device mappings, network interfaces) remain metadata-only and do not alter container provisioning.

### Nodegroup labels, taints and capacity type

When managed nodegroups are defined for a cluster, Floci applies their labels and taints to the Kubernetes worker node at startup via `--kubelet-arg` flags.

#### Applied labels
Floci configures `--kubelet-arg=node-labels=...` with the following entries:
- Standard topology labels: `topology.kubernetes.io/region` and `topology.kubernetes.io/zone`.
- Instance type: `node.kubernetes.io/instance-type` (sourced from the nodegroup's first configured instance type, or defaulting to `m5.large`).
- EKS system labels:
  - `eks.amazonaws.com/nodegroup=<nodegroupName>`
  - `eks.amazonaws.com/capacityType=<ON_DEMAND|SPOT|CAPACITY_BLOCK>` (defaults to `ON_DEMAND` when omitted)
  - `eks.amazonaws.com/nodegroup-image=<imageId>` (the launch template's AMI, else the recommended EKS optimized AMI for the node group's version and AMI type, as AWS labels a node with its AMI rather than its `releaseVersion`, else `ami-eks-k3s`)
- User-defined labels: all key-value pairs specified in the nodegroup's `labels` map, excluding reserved system keys (`topology.kubernetes.io/*`, `eks.amazonaws.com/*`, and `node.kubernetes.io/instance-type`).

#### Applied taints
Floci configures `--kubelet-arg=register-with-taints=...` using the taints specified on the nodegroup. Each taint is formatted as `key=value:effect` (or `key:effect` if value is omitted or empty). AWS taint effects are mapped to standard Kubernetes casing:
- `NO_SCHEDULE` maps to `NoSchedule`
- `NO_EXECUTE` maps to `NoExecute`
- `PREFER_NO_SCHEDULE` maps to `PreferNoSchedule`

#### Single shared node mapping
Floci runs one k3s container per cluster. The worker node reflects the metadata of the first active nodegroup (ordered by `createdAt` ascending, then `nodegroupName`). If additional nodegroups are created on the same cluster, Floci logs a warning that only the first nodegroup provides node metadata to the shared node.

#### Control plane

EKS runs no pod on a cluster's control plane: a cluster with no node leaves its pods `Pending`, and EKS Auto Mode
runs them on nodes of its own. Floci's k3s node is both the control plane and the node that stands in for nodes Floci
doesn't run. It carries the taint `node-role.kubernetes.io/control-plane:NoSchedule`, keeping user pods off, where
real nodes run them:

| Cluster | Node's control plane taint | User pods |
|---------|----------------------------|-----------|
| An active managed node group | No | Run on the node, which stands for the group's nodes |
| Auto Mode compute on, a node image whose kubelet registers its node for every architecture its NodePools launch for user pods | Yes | Get Auto Mode nodes and run there, as on EKS |
| Auto Mode compute on, any such architecture without a registering kubelet | No | Pods without a pool selector may run on the cluster node; pool-selected pods launch only for worker-capable architectures, or stay `Pending` |
| Neither (no node) | No, unless `FLOCI_SERVICES_EKS_CONTROL_PLANE_RUNS_PODS_WITHOUT_NODES=false` | Run on the node; with the setting `false`, stay `Pending`, as on EKS |

- A NodePool launches for user pods unless its taints keep pods off (`NoSchedule` or `NoExecute`): the built-in
  `system` pool's `CriticalAddonsOnly` taint keeps them off, so with the built-in pools only `general-purpose`'s
  `amd64` counts. A pool's architectures are those its `kubernetes.io/arch` requirement allows, both without one.
- Auto Mode considers only instance types whose architecture has a recommended Amazon Linux 2023 image of the cluster's Kubernetes version
  in the [image catalog](ec2.md) with `kubeletRegistersNode: true`. A pod restricted to workerless architectures
  stays `Pending` when it selects an Auto Mode pool. Floci's bundled catalog has no worker-capable EKS image,
  so Auto Mode launches no workers from it. The cluster node remains available for pods without a pool selector.
- Cluster-critical pods tolerate the taint and keep running there: k3s's CoreDNS and metrics-server, and Floci's Auto
  Mode EBS provisioner.
- A Fargate profile doesn't count as a node: Floci keeps Fargate profiles as metadata only.

Floci sets the taint when it starts the node, judging Auto Mode by the built-in pools the cluster names, as no
NodePool can be read yet. Auto Mode's pass then sets it by the NodePools it reads, so a pool added or changed later
moves it, writing the node only when its taint should change; a pass that can't read the NodePools leaves it as it is.
Floci also sets it when a node group is created or deleted, when Auto Mode compute is turned off, and each time it
finalizes the node (after a restore or a restart). Each decision and its write take a lock of the cluster's, so a node
group deleted and another created at once (as Terraform renames one) can't leave the taint of the state before. A
taint with that key added by hand is removed when the cluster's state says the node runs user pods.

#### Timing and post-start nodegroups
Kubelet flags are fixed when the cluster container starts. For nodegroups created while the cluster is already running, metadata is recorded in the EKS store and Floci logs an informational message that labels and taints are not applied to the running node. Surviving cluster containers are adopted as-is without rebuilding kubelet flags on restore.

#### Auto Scaling group

Each nodegroup has the Auto Scaling group that `DescribeNodegroup` names in `resources.autoScalingGroups`, in the nodegroup's account and Region. Its minimum, maximum and desired sizes are the nodegroup's `scalingConfig`, its subnets are the nodegroup's, and it is tagged `eks:cluster-name`, `eks:nodegroup-name`, `k8s.io/cluster-autoscaler/enabled=true` and `k8s.io/cluster-autoscaler/<cluster-name>=owned`. Its instance is the cluster's shared node, `InService` and `Healthy`. A node that registers after the nodegroup was created joins the group then.

- Attaching a target group to the group, with `AttachLoadBalancerTargetGroups` or as an `elbv2` traffic source with `AttachTrafficSources`, registers the node with it by instance id at once. Detaching it, or detaching the node with `DetachInstances`, deregisters the node, unless the group of another of the cluster's nodegroups still has that target group attached.
- Deleting the nodegroup deletes its group and deregisters the node the same way, and so does `DeleteAutoScalingGroup` on the group, which still needs `ForceDelete` while the group holds the node and terminates nothing. Deleting the cluster deletes the groups of its nodegroups. A group that cannot be deleted is logged, and the nodegroup or cluster is deleted all the same.
- Auto Scaling never launches, terminates, replaces or moves the group's instance. `TerminateInstanceInAutoScalingGroup`, `EnterStandby`, `ExitStandby`, `StartInstanceRefresh`, `AttachInstances`, and `SetInstanceHealth` with `Unhealthy`, are refused on the group with a `ValidationError` saying it is managed by EKS for a nodegroup. Its settings still change: `SetDesiredCapacity` and the sizes of `UpdateAutoScalingGroup` change only the capacity the group reports, and a `Healthy` status and scale-in protection are recorded.
- `DescribeNodegroup` keeps the `scalingConfig` the nodegroup was created with. AWS copies sizes changed on the group directly back into the nodegroup from time to time; Floci does not, and does not implement `UpdateNodegroupConfig` either.
- A nodegroup stored before Floci kept these groups gets its group when Floci's EKS service starts: at Floci's startup when clusters run in Docker, and in mock mode when Floci first uses EKS, at the latest with the first EKS request. The nodegroup records that its group was created, so this happens once: a group deleted through Auto Scaling is not created again.

Floci runs one node per cluster, so the groups of all of a cluster's nodegroups hold the same instance:

- `DescribeAutoScalingInstances` lists the node once for each nodegroup, with that nodegroup's group.
- An operation that acts on the group of an instance, such as `SetInstanceHealth`, acts on the first group it finds holding the node. Those that would change the node are refused, as above.
- The node stays registered with a target group as long as one of the groups holding it has that target group attached.

### Metadata only inputs

The remaining structured inputs are recorded as metadata:

- `remoteAccess` does not open SSH access, and the referenced key pair and security groups are not wired up.
- `nodeRepairConfig` starts no repair loop, and `warmPoolConfig` pre-initializes no instances.

The value of storing them is state fidelity: infrastructure tools read `DescribeNodegroup` back and compare it against their declared configuration. Dropping `launchTemplate` in particular made the OpenTofu AWS provider see a node group with no launch template where one was declared, which is a `ForceNew` difference and caused a destroy and recreate on every plan.

## Modes

### Mock mode (`mock: true`)

Cluster metadata is stored in-process. No Docker containers are started. The cluster transitions directly to `ACTIVE` on creation. Use this in CI or whenever you only need the EKS API shape, not a real Kubernetes API server.

### Real mode (`mock: false`, default)

Floci starts a **k3s** (`rancher/k3s`) container for each cluster. The k3s API server is exposed on a host port from the configured range (`6500-6599`). Once `/readyz` responds, the cluster transitions to `ACTIVE` and the CA certificate is extracted from the kubeconfig.

By default `describe-cluster` returns a **host-reachable** endpoint (`https://localhost:<hostPort>`); the k3s server certificate includes a `localhost` SAN, so it verifies against the CA in `cluster.certificateAuthority.data`. Set `endpoint-mode: network` to return the container DNS name (`https://floci-aws-eks-<name>:6443`) instead: reachable from other containers on the Docker network (the pre-#1118 behaviour). Set `endpoint-host` to advertise a hostname other than `localhost` in `host` mode, for example when `kubectl` runs on another machine; Floci adds it to the k3s certificate too. It takes a DNS name (letters, digits, hyphens and dots), a dotted IPv4 address, or an IPv6 address with or without brackets, without scheme, port or path; anything else stops Floci at startup with an error naming the setting, whenever EKS runs real clusters (even in `network` mode). The certificate is fixed when the k3s container is created, so when `endpoint-host` changes, Floci recreates a surviving container on its next restart (keeping its data volume and port). If that replacement fails, the old container is kept and keeps advertising the host its certificate carries. `network` mode ignores it when Floci runs in a container, and metadata-only clusters (mock mode, or no Docker daemon) do not use it. In `network` mode the endpoint falls back to the host-reachable form when Floci runs natively, since there is no container DNS name a host client could use.

#### Private endpoint

A cluster in a VPC (its node holds an address in one of its subnets) with `endpointPrivateAccess` answers at its
private endpoint, as on EKS: the host name `<id>.gr7.<region>.eks.amazonaws.com` (under the Region's
partition suffix), with the 32 hex characters of the cluster's OIDC issuer id, as EKS names an endpoint after its
issuer's id. Floci's embedded DNS resolves it to the node's address in its subnet while the cluster's private access is
on, for every client, as public DNS resolves a private endpoint's name on AWS ("resolved by public DNS servers to a
private IP address from the VPC", [cluster endpoint access](https://docs.aws.amazon.com/eks/latest/userguide/cluster-endpoint.html));
the API server answers on port 443 of that address, and its certificate names the host. So an instance or a pod in the
cluster's VPC, or in a VPC peered with it or attached to the same transit gateway whose route table routes to the
cluster's, or to a transit gateway peered with the cluster's VPC's whose route tables route to it (see [Traffic between peered VPCs](ec2.md#traffic-between-peered-vpcs) and
[Traffic through a transit gateway](ec2.md#traffic-through-a-transit-gateway)), reaches the API server by the endpoint's name
when it resolves names through Floci's embedded DNS, as the containers Floci launches do.

- **Which endpoint `describe-cluster` returns**: while private access is on, a caller in the cluster's VPC gets the
  private endpoint, `https://<id>.gr7.<region>.eks.amazonaws.com`, whether public access is on or off. Every other
  caller, a `kubectl` or Terraform on the Docker host among them, gets the endpoint published on the Docker host, as
  before, even with public access off: on AWS such a caller couldn't reach a private-only cluster at all, and a stack
  applied from the host keeps working. Floci tells the caller's VPC from the address its request comes from, as its
  DNS does: an instance's, a task's or a cluster node's address in its subnet. An EC2 instance in another VPC of
  the cluster's Region gets the private endpoint too while the routes Floci programmed carry its traffic to the node
  through a VPC peering connection or a transit gateway, both ways: the instance's most specific route to the node's
  address and the node's most specific route back to the instance's private address both go to the same active
  connection, or to the same transit gateway, which a route of the cluster's VPC goes to. Through a gateway, its
  route tables must carry both ways too, as its router runs them (none while an update reconfigures it): the table associated with the
  instance's VPC's attachment sends the node's address into the cluster's VPC's attachment, and the table associated
  with that attachment sends the instance's address back (so in a hub-and-spoke layout an EC2 instance in the hub
  VPC gets the private endpoints of the clusters in the spoke VPCs). An EC2 instance in a VPC of any Region gets it
  too through two [peered transit gateways](ec2.md#traffic-through-a-transit-gateway): its most specific route to the
  node goes to the gateway of its VPC, the node's back to the gateway of the cluster's VPC, the two have an
  `available` peering attachment, and both gateways' route tables, as their routers run them, carry the traffic over
  it both ways. With `floci.services.eks.report-endpoint-name` on, a cluster whose public endpoint Floci serves on
  port 443 gives every caller its endpoint's name instead (see
  [Public endpoint on port 443](#public-endpoint-on-port-443)). Both
  sides' routes are the ones their last programming reported it set (from the instance's subnet's route table, and
  from the tables of the cluster's subnets), not what the tables give them: a route the programming skipped, or kept
  as the guest's own, isn't among them. While one is being programmed again after a route table change, after it
  stops, reboots, exits or starts again, when that programming fails or its output can't be read, and for the node
  after a delete or a replacement, even one that failed, until it starts again, it is taken to hold none. Any other caller
  in a peered or attached VPC gets the published endpoint: one whose routes miss either way, an ECS task, in which Floci programs
  no routes, and a node of another EKS cluster, whose routes aren't looked up for this (a management cluster's
  Argo CD, running on its node, among them). The private endpoint's name resolves for it all the same: a node of
  another cluster given that name reaches the API server over the routes Floci programs in it. `CreateCluster` and
  `DeleteCluster` answer the same way. CloudFormation's `Endpoint` attribute is the published endpoint, since a
  stack's outputs are read from the host, except while every caller is given the endpoint's name (below).
- **When the cluster nodes don't resolve through Floci's DNS** (`floci.services.eks.embedded-dns: false`, or the
  embedded DNS server not reachable on the EKS Docker network), every caller gets the published endpoint, since the
  nodes and their pods couldn't resolve the private one. The check is the EKS network's: an ECS task or an instance
  on another Docker network, where the server isn't reachable, is given the private endpoint all the same.
- **When Floci can't tell the caller's VPC**, the caller gets the published endpoint:
  - a workload no VPC source claims: a Lambda function, a CodeBuild or Batch job in the VPC, or an instance whose
    start isn't confirmed yet;
  - every caller when the address its request arrives from is a relay's: Floci running natively on Linux bound to
    loopback, which containers reach through its bridge gateway relay; and Docker Desktop, whose containers reach the
    host through its gateway.
- **With TLS on** (`floci.tls.enabled`), the caller is the client that connected to Floci's TLS proxy, so the rules
  above apply as they do without TLS.
- **Changing access**: `UpdateClusterConfig` (or a stack update or its rollback) that turns private access on or off
  makes the name resolve, or stop resolving, at once, and the running node answer on port 443, or stop, within moments
  (a caller in the VPC is given the private endpoint from the update on, so its first requests may come before the node
  answers);
  a node whose API server hasn't answered yet applies the access when its setup runs.
- **Port 443 of the node**: on EKS the private endpoint has addresses of its own; on Floci it answers on the node's
  address, so while private access is on, port 443 of that address is the API server's, and a `LoadBalancer` Service
  that k3s's ServiceLB publishes on port 443 of the node isn't reached there.
- **Not checked**: the cluster security group's rules on port 443. A node started by an earlier Floci, whose
  certificate doesn't name the private endpoint, is replaced on Floci's next start while its private access is on;
  until then a client checking the certificate refuses it.

#### Public endpoint on port 443

With TLS on (`floci.tls.enabled`) and Floci's TLS proxy holding port 443 (`floci.tls.https-port`, 443 by default),
a cluster in a VPC with `endpointPublicAccess` on (the default) also answers at its endpoint's name from outside its
VPC, as EKS's public endpoint does: the proxy reads the server name of a TLS connection on port 443, without terminating
TLS, and passes a connection naming the cluster's endpoint to the cluster's API server, whose certificate names it.
Floci's embedded DNS then answers the name as EKS does with both kinds of access
([cluster endpoint access](https://docs.aws.amazon.com/eks/latest/userguide/cluster-endpoint.html)):

| Public access | Private access | Client in the cluster's VPC | Any other client |
|---|---|---|---|
| on | on | the node's address | Floci's address |
| on | off | Floci's address | Floci's address |
| off | on | the node's address | the node's address |

Floci's address is `floci.services.eks.endpoint-host` when that is an IP address (an A record, or AAAA for an IPv6
address): set it to the Docker host's address when clients can't reach Floci's own address, as a LAN asking Floci's
DNS through a published port can't. It also goes into the k3s certificate, as described above, and the host's port 443
must reach Floci's (publish it). Otherwise, with a host name or the default `localhost`, it is the address the query
reached Floci's DNS on, as Floci answers its own endpoint names. The client's VPC
is told from its address, as for resolver rules: an instance's, a task's or a cluster node's address in its subnet. A
client in the cluster's VPC that Floci can't tell that way (a Lambda function, or any other container that isn't an EC2
instance, an ECS task or a cluster node) is answered as outside the VPC: Floci's address, so it reaches the API server
through port 443, subject to `publicAccessCidrs` (the default lets it through). A
client in a VPC peered with the cluster's, or attached to the same transit gateway, is another client, as on AWS,
where public DNS answers it the public endpoint's addresses: it reaches the API server through Floci's port 443.

- **Public access CIDRs**: the proxy passes a connection only from a client whose address is in one of the cluster's
  `publicAccessCidrs` (all addresses by default), and closes any other at once, after its ClientHello, as EKS's
  public endpoint answers no client outside them. The address is the one the proxy accepts the connection from. A
  client on another machine reaching Floci through a port Docker publishes keeps its own address (Docker's NAT); a
  client on the Docker host itself connecting to the published port on `localhost`, and every client on Docker
  Desktop, arrives from Docker's gateway, so a list without that address refuses them. Every list lets a client
  through by a block of its own address family. As on EKS, the default is `0.0.0.0/0`, and `0.0.0.0/0` with `::/0`
  for an IPv6 cluster (`kubernetesNetworkConfig.ipFamily`), so `0.0.0.0/0` alone lets no IPv6 client through. An
  IPv6 cluster created before Floci stored this default keeps the `0.0.0.0/0` it stored, so it no longer lets IPv6
  clients through until its `publicAccessCidrs` is updated. With Floci's host name an IPv6 address, the endpoint's
  name answers only that address, so an IPv4 cluster, which on EKS has no IPv6 endpoint, lets no client through.
  Only port 443 checks them: the endpoint published on the Docker host's port (`describe-cluster`'s, above) answers
  every client, whatever `publicAccessCidrs` says.
- **Which nodes**: a node with an address in the cluster's VPC, whose certificate names the endpoint, as its label
  records. A node started by an earlier Floci, without the name, is not served here and its name isn't answered with
  Floci's address; it is replaced on Floci's next start while the cluster's public access is on (once the proxy has
  bound port 443, so never by a Floci that can't bind it), as it is while private access is on.
- **The endpoint every caller is given** (`floci.services.eks.report-endpoint-name`,
  `FLOCI_SERVICES_EKS_REPORT_ENDPOINT_NAME`, `false` by default): with it on, while port 443 serves a cluster's public
  endpoint (TLS on, the proxy holding port 443, public access on, the cluster in a VPC, and its node's certificate
  naming the endpoint, as every node a current Floci starts does), and while the cluster nodes resolve through
  Floci's DNS (as for the private endpoint, above), `DescribeCluster`, `CreateCluster`, `DeleteCluster` and
  CloudFormation's `Endpoint` give every caller `https://<id>.gr7.<region>.eks.amazonaws.com`, as EKS gives one
  endpoint to every caller, so a tool that reads the endpoint on one machine and hands it to another cluster (a hub's
  Argo CD or Istio secrets, written by Terraform on a workstation) hands over a name that answers there. A stack update or rollback that changes public
  access records the endpoint again once the change is made. A caller outside the cluster's VPC, the Docker host among
  them, then needs a resolver that asks Floci's DNS for the name, and Floci's DNS answering it with Floci's address,
  as in the table above: on a native Floci whose proxy listens on loopback only, a client asking over the Docker
  bridge isn't, so set `floci.services.eks.endpoint-host` to an address the proxy listens on. A `kubectl` or Terraform
  on a host that resolves through public DNS can't reach it, so the setting is off by default, and with it off every
  caller is given the endpoint the rules above give it. With public access off, without port 443, or without Floci's
  DNS on the cluster nodes, the setting changes nothing.
- **Load balancers**: a cluster's endpoint name goes to the cluster even when an HTTPS listener on port 443 would claim
  it by a host rule or certificate name, as DNS sends the name only to EKS.
- **Changing access**: `UpdateClusterConfig` (or a stack update or its rollback) that changes public access, private
  access or the public access CIDRs applies to the DNS answer at once, and to each new connection on port 443:
  turning public access off or narrowing the CIDRs closes no connection already passed to the API server (a
  `kubectl` watch, say), which stays until it closes.
- **Without the route** (TLS off, port 443 not held, or `floci.tls.https-port` set to another port), the name answers
  as in [Private endpoint](#private-endpoint): the node's address for every client while private access is on, and no
  answer from Floci otherwise. The same holds where the proxy doesn't listen on the address the answer would give: a
  Floci running natively on its default `quarkus.http.host` (`127.0.0.1`) holds port 443 on loopback only, so a container
  asking Floci's DNS on the Docker bridge, or an `endpoint-host` address the proxy isn't bound to, gets the private answer.
- **`describe-cluster`** still returns the endpoints described above: this section only makes the endpoint's name
  reachable from outside the VPC.

#### Connecting with `kubectl` (native AWS workflow)

The standard AWS flow works end to end:

```bash
aws eks update-kubeconfig --name my-cluster
kubectl get nodes
```

`aws eks update-kubeconfig` wires `aws eks get-token` into the kubeconfig as an exec credential. The bearer token contains a SigV4-presigned STS `GetCallerIdentity` request. Floci validates its signature and 15-minute token lifetime matching `aws-iam-authenticator` rather than the presigned expiry, then verifies the signed `x-k8s-aws-id` header against the cluster-specific `/_floci/eks/clusters/<cluster-name>/token-webhook` endpoint before resolving the caller identity. Instance-profile sessions require an EC2_LINUX or EC2 access entry as described above; non-worker callers retain the `system:masters` mapping (bound to `cluster-admin`), unless their access entries apply (see [Access entries in the cluster](#access-entries-in-the-cluster)). A caller gets it only on clusters of the account it acts in: a long-term access key's own account, an assumed role's account, whichever account assumed it, or for a session without a role the account it belongs to, the caller's for `GetSessionToken` and the customer's for `GetDelegatedAccessToken`. So a default-account key is refused on another account's cluster, and on the older unscoped webhook path only the default account's callers get it. The usual way to reach another account's cluster is to assume a role of that account. This keeps accounts apart as the rest of Floci does, which is [not a security boundary](../configuration/multi-account.md#long-term-iam-credentials) between clients that do not trust each other. No `aws-iam-authenticator` is required.

Create an IAM access key before using EKS authentication. The public local-development pair `test`/`test` and the seeded deployer's key, whose secret `floci` is public whatever access key ID it was seeded under, are deliberately rejected because the webhook grants cluster-admin access.

Temporary IAM credentials must include their `AWS_SESSION_TOKEN` when signing the token.

This webhook is enabled by default (`iam-auth-webhook: true`). Set it to `false` to start k3s without it (in which case `aws eks get-token` tokens are rejected with `401`).

!!! note "Webhook reachability & networking"
    The k3s API server must be able to reach Floci's webhook URL. When Floci runs natively, k3s containers reach it via `host.docker.internal`; when Floci runs in a container (`floci start`), Floci and the k3s containers share a Docker network. The k3s network is taken from `FLOCI_SERVICES_EKS_DOCKER_NETWORK` if set, otherwise the global `FLOCI_DOCKER_NETWORK`, otherwise the network Floci is itself attached to (auto-detected), so no EKS-specific network configuration is required in the standard compose setup.

    The webhook kubeconfig is copied into the k3s container via the Docker API (not bind-mounted), so the token-webhook works the same in native and Docker-in-Docker modes with **no host-path / `host-persistent-path` configuration**.

!!! note "Docker socket required"
    Real mode starts privileged Docker containers. Mount the Docker socket and set the Docker network so containers can reach each other.

```yaml
services:
  floci:
    image: floci/floci:latest
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    ports:
      - "4566:4566"
    environment:
      FLOCI_SERVICES_EKS_DOCKER_NETWORK: my_project_default
```

!!! note "No port mapping needed for k3s ports"
    k3s containers bind their API server port (6500-6599) directly on the host via Docker: no `ports:` entry is required in `docker-compose.yml`. See [Ports Reference](../configuration/ports.md#ports-65006599-eks-real-mode) for the full explanation.

#### A node that stops by itself comes back

On EKS the control plane comes back by itself. While Floci runs, a cluster's k3s container that exits without
Floci stopping it, k3s crashing say, is adopted again as a Floci restart adopts it, and the devices of the EBS
volumes attached to its node are made again, as a stopped container loses them. Once its API server answers, what
Floci sets up in the node is made again too, as after a Floci restart: the link-local metadata and Pod Identity
addresses, the VPC routes and the audit log follower, and the node is finalized (its joined instances' nodes and
its Auto Mode label). A container started again outside Floci meanwhile (`docker start`) gets the same. A node that
exits more than 3 times within 10 minutes is left stopped, with an error in Floci's log.

#### Clusters survive a restart

With a [storage mode](../configuration/storage.md) other than the default `memory`, clusters recorded in
`eks-clusters.json` are **re-latched to their k3s containers when Floci starts**:

- A surviving container (for example after a Docker Desktop / daemon reboot) is adopted and
  started in place, keeping its published API server port and data volume: deployments come
  back as they were.
- A missing container, or a survivor that cannot be adopted, is recreated on the API server port
  the cluster's endpoint names, so existing kubeconfigs stay valid. Only when that port is in use
  (by another process, another container or another cluster), or it is outside the configured
  range, does the cluster move to the first free port, which changes its endpoint; Floci logs a
  warning when a port in use moves it. A `network` mode endpoint names the container itself, so it
  stays the same whatever host port the container gets.
  Its named k3s data volume (`floci-aws-eks-<name>`; for a
  [non-default account](../configuration/multi-account.md), `floci-aws-eks-<account>.<name>`) is
  reused if it survived; volumes follow the global prune policy
  (`FLOCI_STORAGE_PRUNE_VOLUMES_ON_DELETE`, default `false`), so they are retained when the
  container is stopped or the cluster deleted, except in `memory` storage mode.
- A non-default-account cluster created before account-qualified naming keeps its historical
  `floci-eks-<name>` container and volume: restoration adopts the surviving container when its
  `io.floci.account` label matches the owning account, so pre-upgrade workloads are not
  orphaned.
- Cluster names are unique only within a Region of an account, so a cluster outside the default
  Region, or one sharing its name with a cluster in another Region, puts its Region first in its
  container and volume names: `floci-aws-eks-<region>.<name>`, or
  `floci-aws-eks-<region>.<account>.<name>` for a non-default account. A cluster in the default
  Region keeps the unqualified name, and so does any cluster created before Region qualification:
  its record moves to a Region-scoped key on startup, but its container and volume keep their names.

A restored cluster reports `CREATING` until its API server answers again, then returns to
`ACTIVE` with a freshly extracted certificate authority. If the container cannot be brought
back (for example Docker is unavailable), the cluster is marked `FAILED` instead of appearing
`ACTIVE` while unreachable.

#### Cluster node capacity

Floci runs one k3s container per cluster. Before a node group exists, its node uses the
`m5.large` entry in the EC2 instance type catalog. Creating the first node group selects the
group's first `instanceTypes` entry. If that changes the type, Floci recreates the container,
keeps its named k3s data volume, and reuses its published API port so existing kubeconfigs stay
valid. Later node groups share this node and cannot change its type. An unknown type falls back to
`m5.large` with a warning. The synthesized EC2 instance reports the selected type.
First-group selection is serialized per cluster. If the replacement fails, Floci recreates the
previous node, marks that node group `CREATE_FAILED`, and keeps its data volume. If recovery also
fails, the cluster becomes `FAILED` instead of waiting indefinitely for readiness.
Groups remain `CREATING` while launch-template user data runs. Later groups wait for the first
group's result before accepting its node type as the shared capacity. A group whose first node is
replaced also remains `CREATING` until the replacement's API server answers, as EKS keeps a node
group `CREATING` until its nodes are up, while the cluster stays `ACTIVE`; groups created in that
window wait for the same node.

The container receives a hard CPU quota equal to the selected type's vCPUs and a memory limit
equal to its catalog memory plus 10% headroom (at least 128 MiB). Both are capped by Docker's host
capacity. Memory is capped at 80% of the Docker host's memory so other processes can continue to
run. `floci.services.eks.max-memory-mib` and `floci.services.eks.max-vcpus` provide optional lower
ceilings; zero means no extra ceiling. Their environment variables are `FLOCI_SERVICES_EKS_MAX_MEMORY_MIB`
and `FLOCI_SERVICES_EKS_MAX_VCPUS`.

Those ceilings can only lower the node. To give a workload more room locally than its node group
asks for on AWS, set `floci.services.eks.node-instance-type` (`FLOCI_SERVICES_EKS_NODE_INSTANCE_TYPE`)
to a catalog type such as `t2.2xlarge`. The node container's memory and CPU and its kubelet
reservations are then sized from that type (k3s `maxPods` does not change), while
`DescribeNodegroup`, the node's `node.kubernetes.io/instance-type` label and the synthesized EC2
instance keep the requested type, so the same Terraform plans no changes. The two ceilings still apply on top. A type absent from the catalog is ignored with a
warning. Changing the setting recreates a surviving node on the next start, keeping its data volume.
This setting is Floci-only; it has no AWS equivalent.

The same calculation sets kubelet's `kube-reserved`, `system-reserved`, and `eviction-hard` flags.
The EKS AMI reserves `255 + 11 * maxPods` MiB and a tiered CPU fraction for kubelet and the
container runtime. Floci derives `maxPods` from the catalog's primary network card and IPv4
addresses per interface. Its `system-reserved` memory holds the container headroom, and its CPU
reservation excludes the Docker host CPUs outside the container quota. Its absolute
`memory.available` threshold includes the difference between Docker host memory and the container
limit, plus a 100 MiB eviction buffer. This is necessary because kubelet in the nested container
can report host memory while the kernel enforces the smaller cgroup limit.
The EKS node filesystem eviction defaults remain at 10% available space and 5% free inodes.
The pod-density calculation uses EKS managed node group caps of 110 pods up to 30 vCPUs and
250 pods above 30 vCPUs; it does not change k3s `maxPods`.

If Docker cannot report host capacity, or the host is too small to leave 256 MiB for pods after
reservations, Floci warns and launches the cluster without the derived limits or kubelet arguments.
This preserves startup on small hosts. An explicit memory or CPU ceiling remains a hard bound even
when Docker host information is unavailable; in that case Floci cannot calculate kubelet arguments.
When an explicit memory ceiling is smaller than the default reservation budget, Floci reduces the
memory reservations to leave some room for pods and warns that they no longer match the EKS AMI
amount.

The reservation formulas follow the [EKS AMI nodeadm source](https://github.com/awslabs/amazon-eks-ami/blob/main/nodeadm/internal/kubelet/config.go) and [AWS's node memory calculation](https://docs.aws.amazon.com/batch/latest/userguide/memory-cpu-batch-eks.html).
On restore, a surviving container whose capacity label differs from the current calculation is
recreated against the retained data volume, reusing its published API port. Floci keeps the old
container until the replacement starts and restarts it if replacement fails. This also upgrades
containers started before resource limits were available. If Docker cannot remove the stopped
backup after a successful replacement, the new node keeps running and cluster deletion retries
the backup cleanup after stopping the live node. If cleanup still fails, deletion reports the
error and can be retried before the data volume is removed. Backup container names put the
`capacity-backup.` marker before the account-qualified cluster name, for example
`floci-aws-eks-capacity-backup.demo` for the default account and
`floci-aws-eks-capacity-backup.999999999999.demo` for another account. The configured Docker resource
namespace applies to backups too. This keeps backup names outside both accounts' live-container
namespaces without changing existing cluster container names or data volumes.
Cleanup only targets this backup namespace; it does not look up old suffix-form names, which can
identify another account's live cluster. Verify ownership before manually removing leftover stopped
backups after upgrading.

#### Cluster node naming, provider ID, and topology labels

In real mode, cluster nodes are named after their backing EC2 instance's private DNS name using AWS resource-based naming. Real EKS nodes take their Kubernetes name from the instance's private DNS name (`system:node:{{EC2PrivateDNSName}}`). Under resource-based naming, this hostname includes the domain: `i-<instance-id>.ec2.internal` in `us-east-1`, or `i-<instance-id>.<region>.compute.internal` in other regions. Floci implements resource-based naming by deriving the instance ID and domain deterministically from the cluster identity, passing `--node-name=<privateDnsName>` to k3s before startup, and assigning the same `PrivateDnsName` to the synthetic EC2 node instance. This keeps the node name stable across container restarts and recreations, and ensures agreement between Kubernetes node queries and EC2 `DescribeInstances`.

Cluster nodes also carry a Kubernetes `spec.providerID` matching the AWS format:

```text
aws:///<availability-zone>/<instance-id>
```

For example, `aws:///us-east-1a/i-0123456789abcdef0`. Floci derives this identifier deterministically before container startup and passes `--kubelet-arg=provider-id=<providerId>` to k3s.

Cluster nodes also carry standard Kubernetes topology labels:

- `topology.kubernetes.io/zone`
- `topology.kubernetes.io/region`

Floci derives the availability zone from the cluster region (for example, `<region>a` for `us-east-1`, yielding `us-east-1a`), rather than from node group subnets as real EKS does. The zone matches the availability zone in the node's `spec.providerID` and synthetic EC2 node instance. These labels enable topology-aware scheduling and allow controllers such as the AWS EBS CSI driver to discover the node's availability zone.

The node name, the instance ID in `spec.providerID`, and the synthetic EC2 instance (`InstanceId` and `PrivateDnsName`) all describe the same instance. This enables controllers that reconcile nodes against EC2 (such as CSI drivers) to look up the node instance via `DescribeInstances`.

#### Storage classes

Stock Amazon EKS clusters historically define a default `gp2` StorageClass pointing to the legacy in-tree `kubernetes.io/aws-ebs` plugin, but run no active storage provisioner without the EBS CSI driver. Unqualified PersistentVolumeClaims remain `Pending` on EKS because nothing can provision them. Floci matches this behavior by disabling k3s's bundled `local-path` provisioner and StorageClass, preventing unqualified claims from silently binding to the node filesystem.

Callers requiring dynamic volume provisioning can install a driver (such as the `aws-ebs-csi-driver` addon) and define their desired StorageClass. As on an EKS node, the cluster node's mounts are shared, so a driver's node plugin can mount volumes under `/var/lib/kubelet` with `Bidirectional` propagation.

An [EKS Auto Mode](https://docs.aws.amazon.com/eks/latest/userguide/automode.html) cluster with block storage enabled (`storageConfig.blockStorage.enabled`) backs the claims of a StorageClass whose provisioner is `ebs.csi.eks.amazonaws.com` with EC2 volumes, as Auto Mode's EBS capability does. Floci runs Auto Mode's EBS CSI driver for it: the upstream [aws-ebs-csi-driver](https://github.com/kubernetes-sigs/aws-ebs-csi-driver) built under Auto Mode's driver name, which Floci builds the first time a cluster turns block storage on (about three minutes on a cold host, up to 30 at most; claims stay `Pending` meanwhile, as on AWS while the capability starts), or the image `FLOCI_SERVICES_EKS_BLOCK_STORAGE_DRIVER_IMAGE` names. While block storage is enabled:

- The cluster has the `ebs.csi.eks.amazonaws.com` CSIDriver, as AWS installs it (measured).
- The driver runs in the cluster's node, in a containerd namespace of its own (`floci`), so, as on AWS, Kubernetes sees no pods for it; its controller holds AWS's leases in `kube-system`. A volume is created through Floci's EC2 API, attached to the node as a block device (the first at `/dev/xvdaa`), formatted (`ext4` by default) and mounted for the pod. Resizing a claim resizes the volume online, and deleting a claim deletes it. A start that fails (the node not registered yet, say) is tried again with a growing wait, eight times in all, and containerd starts a driver container whose process exits again, as the kubelet would a pod's.
- Volumes carry Auto Mode's `eks.amazonaws.com/compute-type: auto` topology, so, as on AWS, only Auto Mode's nodes take them. The driver's node part, which mounts them and gives the node that topology, runs on the cluster's node. A cluster that turned Auto Mode on after it was created keeps a node Floci doesn't treat as an Auto Mode node: there the volumes and the node leave that topology out, so that node takes the cluster's claims too, without being relabelled. On AWS such a node takes no Auto Mode volume; Floci keeps it working because it is the cluster's only node until a node pool launches one.
- Turning block storage off stops the driver and revokes its token. Volumes it made stay: a pod still using one can't unmount it and stays `Terminating`, and deleting a claim leaves its PersistentVolume `Released` and its EC2 volume in place, until block storage is turned on again or the volume is deleted with the EC2 API. What AWS does with such volumes isn't measured. Deleting the cluster ends its node's attachments, as terminating a node does on AWS, so its volumes become `available`.
- Auto Mode's worker nodes, the EC2 instances Floci launches for its node pools from an image whose own kubelet registers the node, run the node part too, once their node is `Ready`: the driver's image is imported into the instance and the node part started in its containerd, as on the cluster's node. As on AWS it reads the instance from the instance metadata service, so a volume is attached to the worker's own EC2 instance. A worker that stops and starts again, or reboots, gets the node part again; one that is terminated takes it along. Workers Floci registers itself, without a kubelet of their own, run no node part, so a pod with such a claim placed on one stays `ContainerCreating`.
- Volumes carry the tags AWS's driver gives them: `eks:eks-cluster-name`, `ebs.csi.eks.amazonaws.com/cluster`, `KubernetesCluster`, `kubernetes.io/cluster/<cluster>`, `Name`, `CSIVolumeName` and the claim's `kubernetes.io/created-for/...` names. StorageClass parameters (`type`, `iops`, `throughput`, `encrypted`, `kmsKeyId`) are the upstream driver's.
- The controller acts as the cluster role, as on AWS, where `AmazonEKSBlockStoragePolicy` is attached to it: it takes that role's credentials from the [Pod Identity address](#credential-endpoint), `169.254.170.23`, which the cluster's node then answers whatever the add-on, with a token Floci gives it each time it starts the driver. Floci itself keeps the token in memory only, never in its stored records or API responses, and revokes it when block storage is turned off or the cluster stops. In the node it is a file only root can read (`/var/lib/floci/ebs-csi/controller-token`), which the controller reads, so root on the node can read it; AWS, whose controller runs off the cluster, doesn't allow that. With IAM enforcement on, the cluster role needs the EC2 permissions that policy grants.

Clusters that had block storage before Floci ran the driver keep the volumes Floci made from the node's disk then: when the driver starts, Floci relabels them for the local-path provisioner that made them (`FLOCI_SERVICES_EKS_BLOCK_STORAGE_PROVISIONER_IMAGE`, now registered as `floci.io/auto-mode-local-path`), which keeps serving them and deletes them with their claims; new claims get EC2 volumes. That provisioner has no counterpart on AWS.

As on AWS, the cluster gets no StorageClass; create one naming the provisioner:

```yaml
apiVersion: storage.k8s.io/v1
kind: StorageClass
metadata:
  name: auto-ebs-sc
provisioner: ebs.csi.eks.amazonaws.com
volumeBindingMode: WaitForFirstConsumer
```

For local testing workflows that rely on automatic volume binding without a CSI driver, set `floci.services.eks.default-storage-class: true` (or `FLOCI_SERVICES_EKS_DEFAULT_STORAGE_CLASS=true`) to retain k3s's bundled `local-path` provisioner and default StorageClass.

## Joining EC2 instances as cluster nodes

Floci allows EC2 instances to join an EKS cluster as Kubernetes worker nodes. Launching an instance via `RunInstances` with user data targeting a cluster records its join and, by default, registers a matching Kubernetes node.

### Join mechanisms

Supported user data formats include:
- Amazon Linux 2 `/etc/eks/bootstrap.sh <cluster-name>` commands (plain text, base64, or gzipped base64).
- Amazon Linux 2023 `nodeadm` YAML documents or MIME multipart payloads (`NodeConfig` containing `spec.cluster.name`).

On AWS, EC2 does not fail instance launches if a target cluster is missing. Floci mirrors this: if the target cluster does not exist or node registration fails, Floci logs a warning and allows the launch to proceed.

### Node metadata and AWS outcome alignment

For simulated workers, Floci registers a Kubernetes `Node` matching AWS conventions:
- **Node name**: Uses the instance's private DNS name (`privateDnsName`), matching AWS EKS conventions.
- **Provider ID**: Set to `spec.providerID: aws:///<availability-zone>/<instance-id>`.
- **Labels & Status**: Includes topology and instance-type labels, ready status, internal IP, and catalog capacity.
- **Heartbeat**: Every 10 seconds, as a kubelet does, Floci renews the node's Lease in `kube-node-lease` (owned by
  the node, 40 seconds long) while its instance is running, and posts Ready again if the node lifecycle controller
  marked it not Ready (as while Floci was down). Without it, the controller would mark the node `Unknown` once its
  `node-monitor-grace-period` had passed since it was registered (40 seconds up to Kubernetes 1.31, 50 from 1.32),
  taint it `node.kubernetes.io/unreachable` and evict its pods 5 minutes later. A node whose
  instance is stopped isn't renewed, so it goes not Ready, as a stopped instance's node does on EKS.
- **EC2 persistence**: The instance remains an authentic EC2 instance reported by `DescribeInstances`.

### Guest kubelet registration

For custom images that run kubelet, set `kubeletRegistersNode: true` in the
[EC2 image catalog](ec2.md#external-image-catalog). Floci then leaves Node creation,
capacity, allocatable resources and readiness to the guest kubelet, on both initial
join and replay. Join tracking, persisted instance IDs and registration listeners
still run. The image and bootstrap configuration remain responsible for starting
and authenticating kubelet and providing worker networking.

The capability is opt-in per image, including its aliases. A systemd runtime alone
does not enable it; omitted or false values keep the simulated behavior. Such an image
launches only when the operator sets `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true`,
since its kubelet needs a privileged instance container (see
[EC2: Instance Execution Model](ec2.md#instance-execution-model)).

### Differences and limitations

- For simulated workers, Floci registers the `Node` directly in the control plane with matching provider ID, labels, and ready status.
- Node cleanup on termination is handled in part two; an instance can belong to at most one cluster at a time.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EKS_ENABLED` | `true` | Enable the EKS service |
| `FLOCI_SERVICES_EKS_MOCK` | `false` | Metadata-only mode (no Docker) |
| `FLOCI_SERVICES_EKS_MAX_MEMORY_MIB` | `0` | Optional k3s container memory ceiling in MiB |
| `FLOCI_SERVICES_EKS_MAX_VCPUS` | `0` | Optional k3s container vCPU ceiling |
| `FLOCI_SERVICES_EKS_NODE_INSTANCE_TYPE` | *(unset)* | Catalog instance type the k3s node container is sized from; the API keeps the node group's type |
| `FLOCI_SERVICES_EKS_DEFAULT_IMAGE` | `rancher/k3s:v1.36.0-k3s1` | k3s Docker image fallback |
| `FLOCI_SERVICES_EKS_IMAGE_TEMPLATE` | *(unset)* | Format string for custom k3s images (e.g. `myregistry.io/k3s:v%s`), taking cluster version |
| `FLOCI_SERVICES_EKS_API_SERVER_BASE_PORT` | `6500` | First port in the k3s API server range |
| `FLOCI_SERVICES_EKS_API_SERVER_MAX_PORT` | `6599` | Last port in the k3s API server range |
| `FLOCI_SERVICES_EKS_DATA_PATH` | `./data/eks` | Host bind-mount root for cluster data |
| `FLOCI_SERVICES_EKS_DOCKER_NETWORK` | *(unset)* | Docker network for k3s containers (falls back to the global `FLOCI_DOCKER_NETWORK`, then Floci's own network) |
| `FLOCI_SERVICES_EKS_KEEP_RUNNING_ON_SHUTDOWN` | `false` | Leave k3s containers running after Floci stops |
| `FLOCI_SERVICES_EKS_CONTROL_PLANE_RUNS_PODS_WITHOUT_NODES` | `true` | Run user pods on the k3s node of a cluster with no managed node group and no Auto Mode compute; `false` leaves them `Pending`, as EKS does (see [Control plane](#control-plane)) |
| `FLOCI_SERVICES_EKS_ENDPOINT_MODE` | `host` | `describe-cluster` endpoint: `host` (`localhost:<hostPort>`) or `network` (container DNS) |
| `FLOCI_SERVICES_EKS_ENDPOINT_HOST` | _(unset)_ | Hostname or IP address `host` mode advertises instead of `localhost`, for clients on other machines. Added to the k3s certificate as a SAN when the cluster's container is created |
| `FLOCI_SERVICES_EKS_IAM_AUTH_WEBHOOK` | `true` | Wire a token-auth webhook into k3s so `aws eks get-token` works |
| `FLOCI_SERVICES_EKS_ECR_REGISTRY_MIRROR` | `true` | Inject a containerd `registries.yaml` so pods can pull images pushed to [Floci ECR](ecr.md) |
| `FLOCI_SERVICES_EKS_DISABLE_CNI` | `false` | Start k3s without bundled flannel, network policy, and kube-proxy so an external CNI can take over |
| `FLOCI_SERVICES_EKS_DEFAULT_STORAGE_CLASS` | `false` | Retain k3s bundled local-path provisioner and default StorageClass (default false matches EKS with no default class) |
| `FLOCI_SERVICES_EKS_BLOCK_STORAGE_DRIVER_IMAGE` | `floci/eks-auto-mode-ebs-csi:local` | EKS Auto Mode's EBS CSI driver (`ebs.csi.eks.amazonaws.com`); Floci builds the default from the upstream driver's source, and pulls any other image, which must be named by a tag, not a digest |
| `FLOCI_SERVICES_EKS_BLOCK_STORAGE_PROVISIONER_IMAGE` | `rancher/local-path-provisioner:v0.0.35` | Provisioner that keeps serving the EKS Auto Mode volumes Floci made from the node's disk before it ran the driver |
| `FLOCI_SERVICES_EKS_BLOCK_STORAGE_HELPER_IMAGE` | `rancher/mirrored-library-busybox:1.37.0` | Helper pod image of that provisioner |
| `FLOCI_SERVICES_EKS_IRSA_SIGNING_KEY` | `true` | Pass the cluster OIDC signing key to k3s so in-cluster projected service account tokens can assume IAM roles via Floci STS |
| `FLOCI_SERVICES_EKS_POD_IDENTITY_WEBHOOK` | `true` | Register a mutating admission webhook that injects pod identity credentials. Needs `FLOCI_TLS_ENABLED=true` |
| `FLOCI_SERVICES_EKS_IMDS` | `false` | Enable link-local IMDS (`169.254.169.254`) proxy in cluster containers |
| `FLOCI_SERVICES_EKS_EMBEDDED_DNS` | `true` | Inject Floci's embedded DNS server into cluster containers for Route 53 private hosted zones and internal name resolution |
| `FLOCI_SERVICES_EKS_VPC_ROUTE_PROGRAMMING` | `true` | Program emulated VPC route table entries into k3s cluster containers |
| `FLOCI_SERVICES_EKS_VPC_POD_NETWORK` | `false` | Give pods addresses from IPv4 `/28` prefixes of the node's subnet, listed on its network interface, as the VPC CNI's prefix delegation does (see [VPC pod network](#vpc-pod-network)) |
| `FLOCI_SERVICES_EKS_VPC_POD_PREFIXES` | `2` | How many `/28` prefixes a node holds with `FLOCI_SERVICES_EKS_VPC_POD_NETWORK` |

### VPC pod network

With `FLOCI_SERVICES_EKS_VPC_POD_NETWORK=true`, pods get addresses from the cluster's VPC, as the Amazon VPC CNI plugin
gives them with prefix delegation, instead of k3s's own pod network. A node holding an address in a Docker-backed subnet
leases IPv4 `/28` prefixes of that subnet, and its pods take their addresses from them. The node's interface lists the
prefixes in `ipv4PrefixSet`, on `DescribeInstances` and `DescribeNetworkInterfaces`, where the AWS Load Balancer
Controller finds the interface behind a pod address, so a target group with `TargetType ip` reaches the pods: Floci's
health checks and load balancers dial the pod addresses on the VPC's Docker network, as other instances in the VPC do.

- **Count**: `FLOCI_SERVICES_EKS_VPC_POD_PREFIXES`, two by default: under the VPC CNI's default `WARM_PREFIX_TARGET` of
  one, which keeps one prefix wholly free, a node running pods holds two. With the setting on, Floci refuses to start
  unless the count is between 1 and 16. A subnet without enough free `/28` blocks leaves the node the ones it could
  lease, with a warning.
- **Placement**: prefixes are taken from the top of the subnet down, clear of the subnet's last address, which AWS
  reserves, and of every address an instance, interface, gateway, endpoint or container already holds. A container Floci
  joins to the VPC's network without an address of its own, Floci itself or a node holding no subnet address, takes the
  lowest address of the VPC's range that nothing leases or holds, so it never lands in a prefix. When Docker cannot say
  which addresses its containers hold, no prefix is leased or re-reserved, with a warning.
- **Held addresses**: a prefix's sixteen addresses count as held, so no instance or interface gets one, and
  `DescribeSubnets` leaves them out of `AvailableIpAddressCount`.
- **Lifecycle**: the node keeps its prefixes across a restart, re-reserving them as it re-reserves its address, and
  leases new ones only for those another holder took meanwhile. An adopted node keeps the prefixes it was started with
  and leases no others; a container that replaces it later leases the ones it lacks. Deleting the cluster, or a first
  start that falls back to the bridge network, gives them back.
- **On the node**: k3s starts without flannel and its network policy controller (the VPC CNI enforces no network
  policy unless it is enabled), with the VPC's range as its cluster CIDR. A bridge, `cni0`, hands out the prefixes'
  addresses, keeping the first host address of each for itself as the pods' gateway, so a prefix gives thirteen pods
  their addresses. The node answers ARP for them on the VPC network, as the VPC delivers a prefix's traffic to the
  interface it is delegated to, and traffic from a prefix leaving the VPC takes the node's address, as the VPC CNI's
  SNAT gives it. Inside the VPC, pods keep their own addresses both ways.
- **Out of addresses**: pods beyond what the prefixes hold stay in `ContainerCreating`, as on EKS when a node runs out
  of addresses. `FLOCI_SERVICES_EKS_VPC_POD_PREFIXES` gives the node more.
- **Link-local endpoints**: the rules that send pods' requests for IMDS (with `FLOCI_SERVICES_EKS_IMDS_POD_NETWORK`) and
  for the Pod Identity address to Floci match the prefixes instead of `10.42.0.0/16`.
- **Changing the setting**: a node started with another pod network, or with prefixes it no longer holds all of, is
  replaced on its data volume when Floci starts, as one with another capacity is. A node on k3s's network is replaced
  only when its replacement would run the VPC's, so one that fell back stays as it is until its subnet has a free `/28`.
  A replacement that fails leaves the node running as it was, with the prefixes it was started with.
- **Falls back to k3s's network** when `FLOCI_SERVICES_EKS_DISABLE_CNI` leaves the pod network to an external CNI, or
  when the node holds no address or prefix in a Docker-backed subnet; a warning says which. On Docker Desktop for macOS
  and Windows, as with any container address, the host cannot dial pod addresses; containers and Floci in a container
  can.

### Kubernetes versions and network configuration

Floci supports standard AWS EKS Kubernetes versions (`1.xx`, 1.28 and above). Known releases are mapped to stable pinned k3s images, while newer or unpinned versions dynamically resolve to upstream k3s release images (`rancher/k3s:v<version>.0-k3s1`):

- `1.28` (`rancher/k3s:v1.28.15-k3s1`)
- `1.29` (`rancher/k3s:v1.29.14-k3s1`, default version metadata)
- `1.30` (`rancher/k3s:v1.30.10-k3s1`)
- `1.31` (`rancher/k3s:v1.31.5-k3s1`)
- `1.32` (`rancher/k3s:v1.32.2-k3s1`)
- `1.33` (`rancher/k3s:v1.33.1-k3s1`)
- `1.34` (`rancher/k3s:v1.34.1-k3s1`)
- `1.35` (`rancher/k3s:v1.35.0-k3s1`)
- `1.36` (`rancher/k3s:v1.36.0-k3s1`)
- `1.37` (`rancher/k3s:v1.37.0-k3s1`)
- `1.38+` (dynamically resolved to `rancher/k3s:v<version>.0-k3s1`)

When `--version` is omitted, the cluster version defaults to `1.29` and the container image resolution uses `FLOCI_SERVICES_EKS_DEFAULT_IMAGE` (`rancher/k3s:v1.36.0-k3s1` by default). When a version is explicitly requested, it maps to the corresponding pinned image or template.

You can specify standard EKS `version` and `kubernetesNetworkConfig.serviceIpv4Cidr` when creating a cluster:

```bash
aws --endpoint-url http://localhost:4566 eks create-cluster \
  --name my-cluster \
  --role-arn arn:aws:iam::000000000000:role/eks-role \
  --version 1.31 \
  --kubernetes-network-config serviceIpv4Cidr=172.20.0.0/16
```

Floci validates that `serviceIpv4Cidr` falls within RFC 1918 private address ranges (`10.0.0.0/8`, `172.16.0.0/12`, or `192.168.0.0/16`), has a prefix length between `/12` and `/24`, and does not overlap with the VPC CIDR. When omitted, Floci defaults `serviceIpv4Cidr` to `10.100.0.0/16` (or `172.20.0.0/16` if `10.100.0.0/16` overlaps with the VPC). Internal pod CIDR (`--cluster-cidr`) defaults to `10.42.0.0/16` to avoid collisions with Docker bridge networks.

### VPC route table programming

When a cluster is created in a VPC (`resourcesVpcConfig.vpcId` is specified) and `floci.services.eks.vpc-route-programming` is enabled (`true` by default), Floci inspects the VPC route tables and programs matching routes into the k3s cluster container's network namespace, with the same script as an EC2 instance's ([Routes inside instances](ec2.md#routes-inside-instances)): from a short-lived container of the network helper image, with Floci's own routing protocol (`proto 252`).

- **Association rules**:
  - If the cluster specifies `subnetIds`, Floci resolves the route table explicitly associated with each subnet. Subnets without an explicit association fall back to the VPC main route table. Route tables associated only with other subnets in the VPC are ignored.
  - If the cluster specifies no subnets, the VPC main route table is used.
- **Programmable route targets**:
  - **Instance targets** (`InstanceId`): Resolved to the EC2 container bridge IP or private IP address on the shared Docker network.
  - **Network interface targets** (`NetworkInterfaceId`): Resolved to the ENI private IP address.
  - **VPC peering connection targets** (`VpcPeeringConnectionId`): Through the connection's router, over IP-in-IP, while the connection is active ([Traffic between peered VPCs](ec2.md#traffic-between-peered-vpcs)); left out otherwise.
  - **Transit gateway targets** (`TransitGatewayId`): Through the gateway's router, over IP-in-IP, while the gateway has one on the cluster's VPC's network ([Traffic through a transit gateway](ec2.md#traffic-through-a-transit-gateway)); left out otherwise.
- **Ignored and out-of-scope targets**:
  - The default route (`0.0.0.0/0`) is never overridden, preserving the container's external network reachability and Docker bridge routing.
  - Internet gateways (`igw-*`) and NAT gateways (`nat-*`) are out of scope because Docker networking already handles outbound traffic.
  - Prefix lists are recorded in route table metadata but not programmed into the container kernel routing table.
  - A link-local route (`169.254.0.0/16`), or one whose destination covers an address the cluster container reaches Floci at (the Docker host, the service endpoint's host, as the container resolves them, and Floci's embedded DNS server when the container resolves through it) or its default gateway, is never programmed: it would send the container's metadata and AWS requests, credentials among them, through another instance, which a route table can never do on AWS. A name that doesn't resolve in the container fails closed: Floci's routes are deleted and none is set.
- **Lifecycle and dynamic updates**:
  - Routes are programmed when a cluster starts or is restored after a restart.
  - An event-driven listener updates active clusters dynamically whenever routes or associations change via `CreateRoute`, `ReplaceRoute`, `DeleteRoute`, `AssociateRouteTable`, or `DisassociateRouteTable`, and when a peering connection a route goes to is accepted or deleted.
- **Fault tolerance**:
  - Route programming reconciles: each run brings the container to the routes due then, deleting Floci's routes that no longer are. A destination the container already routes otherwise is left as is and logged.
  - Routes an earlier Floci version set (listed in the container's `/run/floci-vpc-routes.txt`) are deleted on the first run, and the list with them.
  - If the routes can't be programmed, Floci logs a warning and the cluster proceeds to `ACTIVE` without failing creation.

### Pulling images from Floci ECR

Images pushed to the [Floci ECR registry](ecr.md) use `localhost`-based repository URIs
(for example `000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo:tag`). Inside a k3s
cluster that hostname would resolve to the k3s container itself, and containerd insists
on HTTPS for anything it doesn't recognize as loopback: so, out of the box, k3s cannot
pull from the registry even though `docker push` from the host works.

Floci solves this at cluster creation: each new k3s container gets a generated
`/etc/rancher/k3s/registries.yaml` that mirrors every repository hostname the cluster
can pull: the cluster's own account and the default account, across every region of the
cluster's partition, plus the path-style
`localhost:<port>` form used by `FLOCI_SERVICES_ECR_URI_STYLE=path`, to Floci's
in-network data plane. The same image
reference then works for the host-side push and the in-cluster pull, with no retagging
and no manual containerd configuration:

```bash
aws ecr create-repository --repository-name my-repo
docker build -t 000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo:v1 .
docker push 000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo:v1

aws eks create-cluster --name demo ...
helm install my-app ./chart \
  --set image.repository=000000000000.dkr.ecr.us-east-1.localhost:4566/my-repo \
  --set image.tag=v1
```

The same two accounts' registry hosts as AWS names them,
`<account>.dkr.ecr.<region>.amazonaws.com` (`amazonaws.com.cn` in the China regions), are
mirrored too, so a chart written for EKS that names its own account's images that way pulls
them from Floci unchanged:

```bash
helm install my-app ./chart \
  --set image.repository=000000000000.dkr.ecr.us-east-1.amazonaws.com/my-repo \
  --set image.tag=v1
```

containerd still tries AWS itself last, so an image Floci does not hold is looked for there,
as it would be without the mirror.

Requirements and limits:

- The k3s container must reach Floci's Docker-network address. Set the global
  `FLOCI_DOCKER_NETWORK` as in the standard `docker-compose.yml` or the
  EKS service network variable.
- Only Floci-mintable hostnames and the two accounts' AWS registry hosts are mirrored;
  public registries (docker.io, ghcr.io, …) and other accounts' AWS registries, such as the
  ones EKS add-on images come from, are never touched.
- Mirrored hostnames carry the port the repository URIs advertise, which is the host port
  when Floci's container publishes `4566` on another one (see [ECR](ecr.md#docker-compose-port-mapping)).
- Repository URIs using a non-default `registryId` (account) are not covered.
- A node keeps the mirror set it was started with. When Floci starts, a surviving node whose
  `registries.yaml` differs from the one Floci gives it now, such as one created before a mirror
  entry was added, is replaced on its data volume, as one with another capacity is, and the
  replacement gets the current set. It is not replaced while the registry is unavailable, since the
  replacement would get no mirror either, nor to take its mirror away when
  `FLOCI_SERVICES_EKS_ECR_REGISTRY_MIRROR` is off.

### DNS resolution and Route 53 private hosted zones

By default, Floci injects its embedded DNS server into each cluster container (`FLOCI_SERVICES_EKS_EMBEDDED_DNS=true`). Cluster containers and CoreDNS forward to Floci's embedded resolver on port 53, enabling resolution of Route 53 private hosted zone records, internal hostnames, and records managed by `external-dns`. Set `FLOCI_SERVICES_EKS_EMBEDDED_DNS=false` to use standard Docker network DNS instead.

Pods resolve through CoreDNS, which forwards to the resolver file k3s hands its pods. Floci writes that file to `/etc/rancher/k3s/floci-resolv.conf` in the cluster container, naming only its embedded DNS server, and starts k3s with `--resolv-conf` pointing at it. With Floci in a container, it does so only when the cluster joins Floci's own Docker network, the default when neither `FLOCI_SERVICES_EKS_DOCKER_NETWORK` nor `FLOCI_DOCKER_NETWORK` names another: Docker isolates user-defined networks from each other, so on another network the pods keep k3s's resolver rather than one they cannot reach. Otherwise k3s reads the container's `/etc/resolv.conf`, which on a user-defined Docker network names only Docker's `127.0.0.11`; k3s refuses that loopback address and writes a file naming a public resolver, which never sees Floci's names. The public fallback resolvers (`FLOCI_DNS_CONTAINER_FALLBACK_SERVERS`) stay out of the file, because CoreDNS picks among its upstreams at random and a public one would answer some lookups of Floci's names; Floci forwards every name it does not hold itself. A cluster that sets the kubelet's resolver file itself, with the `floci:kubelet-arg:resolv-conf` tag, keeps its own file.

### Registry host configuration (pull-through caches and custom mirrors)

On standard EKS (such as AL2023), node registry host configuration is provided through the node
group's launch template user data, which writes containerd
[`hosts.toml`](https://github.com/containerd/containerd/blob/main/docs/hosts.md) configurations
under `/etc/containerd/certs.d/<host>/hosts.toml`.

Floci links `/etc/containerd/certs.d` to k3s's containerd certs directory
(`/var/lib/rancher/k3s/agent/etc/containerd/certs.d`) inside the cluster container before it
starts. Standard launch template user data works unchanged: pull-through cache endpoints, custom
request headers, and TLS settings take effect immediately, and the files persist across cluster
container restarts in the cluster's named data volume.

Example node group launch template user data configuring a pull-through cache with an auth header
wrapped in MIME multipart for managed node groups:

```bash
MIME-Version: 1.0
Content-Type: multipart/mixed; boundary="==MYBOUNDARY=="

--==MYBOUNDARY==
Content-Type: text/x-shellscript; charset="us-ascii"

#!/bin/sh
mkdir -p /etc/containerd/certs.d/my-registry.internal:5000
cat << 'EOF' > /etc/containerd/certs.d/my-registry.internal:5000/hosts.toml
server = "https://my-registry.internal:5000"

[host."https://cache.internal:5000"]
  capabilities = ["pull", "resolve"]
  [host."https://cache.internal:5000".header]
    Authorization = "Bearer <token>"
EOF

--==MYBOUNDARY==--
```

### Mock mode (CI / tests)

Use `FLOCI_SERVICES_EKS_MOCK=true` when you only need the API shape:

```yaml
# docker-compose.yml: CI / test environment
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_SERVICES_EKS_MOCK: "true"
```

## Instance Metadata Service (IMDS)
The cluster container is registered as a synthesized EC2 instance node (image `ami-eks-k3s`) regardless of whether IMDS is enabled, making it visible to the EC2 service (`DescribeInstances`, `DescribeInstanceStatus`, volume attachments, tagging). Its instance type is the node group's type, which also sizes the container unless `floci.services.eks.node-instance-type` is set.

When IMDS is enabled (`FLOCI_SERVICES_EKS_IMDS=true`), each k3s cluster container exposes the AWS Instance Metadata Service on the link-local address `169.254.169.254:80`. Inside the container, NAT rules send metadata requests to Floci's IMDS server (see below).

Both IMDSv1 and IMDSv2 (`PUT /latest/api/token`) are supported. The cluster container is registered as a synthesized EC2 instance node associated with the cluster's IAM role:

```bash
# IMDSv2: obtain token
TOKEN=$(curl -s -X PUT "http://169.254.169.254/latest/api/token" \
  -H "x-aws-ec2-metadata-token-ttl-seconds: 21600")

# Read node instance ID
curl -s -H "x-aws-ec2-metadata-token: $TOKEN" \
  http://169.254.169.254/latest/meta-data/instance-id
```

### Reachability and network namespaces

NAT rules in the k3s container's network namespace (the node network namespace) send `169.254.169.254:80` straight to Floci's metadata service, as they send the EKS Pod Identity address to its credentials endpoint. No relay process runs in the node, so nothing is installed there: a stock `rancher/k3s` image, which has `iptables` but no package manager, answers IMDS too.

- **Reachable from node network namespace:** An `OUTPUT` rule takes the node's own requests. Workloads configured with `hostNetwork: true` share the node network namespace and can reach `169.254.169.254:80`. This allows local testing of host-network security policies, intrusion-detection rules, and credential exfiltration defenses.
- **Default isolation for ordinary pods:** By default, pods running in separate pod network namespaces cannot reach `169.254.169.254`: a `FORWARD` rule refuses their requests, so that they don't leave the node for the network the Docker host is on, where a Docker host on EC2 can answer them with its own metadata. This preserves node credential isolation for multi-tenant or untrusted workloads.
- **Opt-in pod network routing:** When `floci.services.eks.imds-pod-network=true` is set alongside `floci.services.eks.imds=true`, a `PREROUTING` rule at the head of the chain takes requests from the pod CIDR (`10.42.0.0/16`) for `169.254.169.254:80` too, and the node's masquerade rule (flannel's) carries the answers back. This enables standard AWS SDK credential resolution inside ordinary pods without requiring `hostNetwork: true`.
- **Nodes an older Floci set up:** the rules and the `socat` relay an older Floci left for the address, on the node's loopback, are removed when the node starts or is adopted.

### Configuration

IMDS is disabled by default (`floci.services.eks.imds=false`). Set `FLOCI_SERVICES_EKS_IMDS=true` to add the forward inside the k3s container.

Pod network reachability is also disabled by default (`floci.services.eks.imds-pod-network=false`) to maintain pod isolation. Set `FLOCI_SERVICES_EKS_IMDS_POD_NETWORK=true` together with `FLOCI_SERVICES_EKS_IMDS=true` to forward pod traffic too.

A failure to configure the forward (for example on a custom image without `iptables`) logs a warning and allows cluster startup to continue.

### Hop limits

EC2 metadata options store `HttpPutResponseHopLimit`, but Floci's metadata service sets no TTL on the packets of its answers, so a hop limit is recorded on the instance metadata options model but not enforced.

## IRSA (IAM Roles for Service Accounts)

Every cluster gets an OIDC identity provider, so the full IRSA flow (trust policy, service-account token, `sts:AssumeRoleWithWebIdentity`) works end to end without mocked or hardcoded tokens.

`CreateCluster` generates an RSA-2048 signing keypair and an AWS-shaped issuer URL, returned by `DescribeCluster`:

```json
{
  "cluster": {
    "name": "my-cluster",
    "identity": { "oidc": { "issuer": "https://oidc.eks.us-east-1.amazonaws.com/id/3F8A…" } }
  }
}
```

The issuer URL is a faithful string for building trust policies, but it is not fetched: Floci's STS resolves the signing key in-process. The private key is held in storage separate from the cluster model and is never returned by any API.

With TLS and `FLOCI_DNS_SPOOF_AWS_ENDPOINTS=true`, the issuer host resolves to Floci and the generated server certificate names it (`oidc.eks.<region>.amazonaws.com`, under each region's own partition suffix), so a client that verifies the hostname, such as Terraform's `tls_certificate` data source reading the issuer's certificate thumbprint, completes the handshake.

### Service-account tokens

Floci supports two ways to obtain IRSA service account tokens:

#### 1. In-cluster projected tokens (real k3s mode)

In real mode (`mock: false`), Floci starts a k3s container for the cluster. When IRSA signing key support is enabled (`FLOCI_SERVICES_EKS_IRSA_SIGNING_KEY=true`, default `true`), Floci exports the cluster RSA keypair to `/etc/rancher/k3s/sa-signing-key.pem` and `/etc/rancher/k3s/sa-public-key.pem` with restrictive filesystem permissions (`0600`) before k3s starts.

The k3s API server is configured with:
- `--kube-apiserver-arg=service-account-signing-key-file=/etc/rancher/k3s/sa-signing-key.pem`
- `--kube-apiserver-arg=service-account-key-file=/etc/rancher/k3s/sa-public-key.pem`
- `--kube-apiserver-arg=service-account-issuer=<cluster-oidc-issuer>`
- `--kube-apiserver-arg=service-account-issuer=https://kubernetes.default.svc.cluster.local`
- `--kube-apiserver-arg=api-audiences=https://kubernetes.default.svc.cluster.local,sts.amazonaws.com`

With `floci.services.eks.pod-identity-webhook` and TLS on, annotating the service account with `eks.amazonaws.com/role-arn` is enough: the admission webhook injects the token and the variables, as described under [IAM roles for service accounts](#iam-roles-for-service-accounts). A pod can also project the token itself, using Kubernetes standard projected volumes:

```yaml
apiVersion: v1
kind: Pod
metadata:
  name: irsa-workload
  namespace: default
spec:
  serviceAccountName: my-service-account
  containers:
  - name: workload
    image: my-workload:latest
    env:
    - name: AWS_ROLE_ARN
      value: arn:aws:iam::000000000000:role/my-irsa-role
    - name: AWS_WEB_IDENTITY_TOKEN_FILE
      value: /var/run/secrets/eks.amazonaws.com/serviceaccount/token
    volumeMounts:
    - mountPath: /var/run/secrets/eks.amazonaws.com/serviceaccount
      name: aws-iam-token
      readOnly: true
  volumes:
  - name: aws-iam-token
    projected:
      sources:
      - serviceAccountToken:
          path: token
          expirationSeconds: 86400
          audience: sts.amazonaws.com
```

Tokens projected with audience `sts.amazonaws.com` are signed by k3s using the cluster key and advertise the cluster issuer URL. When the AWS SDK inside the container calls `sts:AssumeRoleWithWebIdentity`, Floci verifies the signature against the cluster public key and checks the trust policy conditions. In-cluster components that do not specify an audience receive tokens with both the in-cluster audience and STS audience, allowing normal Kubernetes operation without disruption.

#### 2. Minting a service-account token via HTTP (mock mode & out-of-cluster testing)

For local development harnesses running outside Kubernetes or when using mock mode (`FLOCI_SERVICES_EKS_MOCK=true`), tokens can be requested directly from Floci via HTTP. Signing happens server-side, so the private key never leaves Floci:

```bash
curl -sX POST http://localhost:4566/_floci/eks/clusters/my-cluster/oidc-token \
  -H 'Content-Type: application/json' \
  -d '{"namespace":"my-namespace","serviceAccount":"my-service-account"}'
```

```json
{
  "token": "eyJhbGciOiJSUzI1NiIs…",
  "issuer": "https://oidc.eks.us-east-1.amazonaws.com/id/3F8A…",
  "subject": "system:serviceaccount:my-namespace:my-service-account",
  "audience": "sts.amazonaws.com"
}
```

`audience` (default `sts.amazonaws.com`) and `expirySeconds` (default 24h, max 7d) are optional. This is Floci plumbing under `_floci/…`, not an AWS API.

Cluster names are unique only within a Region of an account. When clusters with the same name exist in more than one Region, add `?region=<region>` to choose one, for example `…/clusters/my-cluster/oidc-token?region=eu-west-1`. Without it, the request's Region is used, and then the account's only cluster of that name. The discovery and key routes below take the same parameter.

### Trust policy

Note that the OIDC provider ARN and the condition keys use the issuer with the scheme stripped `oidc.eks.<region>.amazonaws.com/id/<id>`, which is how the AWS console, `eksctl`, and Terraform all render it.

```json
{
  "Version": "2012-10-17",
  "Statement": [{
    "Effect": "Allow",
    "Principal": {
      "Federated": "arn:aws:iam::000000000000:oidc-provider/<oidcProvider>"
    },
    "Action": "sts:AssumeRoleWithWebIdentity",
    "Condition": {
      "StringEquals": {
        "<oidcProvider>:sub": "system:serviceaccount:<namespace>:<serviceAccount>",
        "<oidcProvider>:aud": "sts.amazonaws.com"
      }
    }
  }]
}
```

### What STS validates

When `sts:AssumeRoleWithWebIdentity` receives a token whose `iss` names an issuer Floci hosts, it enforces all of:

- the RS256 signature, against that cluster's public key
- `iss` matches the cluster's issuer exactly
- `aud` contains `sts.amazonaws.com`
- `exp` / `nbf`, with 60s of clock-skew tolerance
- the role's trust policy: `Principal.Federated` and the `Condition` block, comparing `oidc:sub` / `oidc:aud` / `sts:RoleSessionName` with exact, case-sensitive equality

The response then carries the token's real claims in `SubjectFromWebIdentityToken`, `Provider`, and `Audience`. Failures return `InvalidIdentityToken` (400) for a bad token, `ExpiredTokenException` (400) for an expired one, or `AccessDenied` (403) when the trust policy does not permit the subject.

With IAM enforcement off, a token whose issuer Floci does not host is treated as opaque and accepted. With it on, such a token is verified against the issuer's published keys when the role's account registered the issuer as an OIDC provider, and refused otherwise (see [STS](sts.md#issuers-registered-in-iam)). Validation is automatic for Floci-issued tokens and requires no configuration flag.

### OIDC discovery endpoints

Served for fidelity and debugging, nothing in the IRSA flow dereferences them:

| Route | Description |
|---|---|
| `GET /_floci/eks/clusters/<name>/oidc/.well-known/openid-configuration` | OIDC discovery document |
| `GET /_floci/eks/clusters/<name>/oidc/keys` | JWKS containing the cluster's public key |

These live under `_floci/…` rather than at the AWS-shaped issuer path, which Floci's embedded DNS does not resolve and which would collide with S3's path-style routing.

Both take an optional `?region=<region>` query parameter. Cluster names are unique only within a Region of an account, so without it the request's Region is used, and then the account's only cluster of that name. The discovery document's `jwks_uri` always names the cluster's Region.

## ARN Format

```
arn:aws:eks:<region>:<accountId>:cluster/<clusterName>
```

Node groups use:

```
arn:aws:eks:<region>:<accountId>:nodegroup/<clusterName>/<nodegroupName>/<id>
```

Fargate profiles use:

```
arn:aws:eks:<region>:<accountId>:fargateprofile/<clusterName>/<fargateProfileName>/<id>
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

# Create a cluster
aws eks create-cluster \
  --name my-cluster \
  --role-arn arn:aws:iam::000000000000:role/eks-role \
  --resources-vpc-config subnetIds=[],securityGroupIds=[] \
  --kubernetes-version 1.29

# Describe the cluster
aws eks describe-cluster --name my-cluster

# List clusters
aws eks list-clusters

# Create a node group
curl -s -X POST "$AWS_ENDPOINT_URL/clusters/my-cluster/node-groups" \
  -H "Content-Type: application/json" \
  -d '{
    "nodegroupName": "my-nodegroup",
    "nodeRole": "arn:aws:iam::000000000000:role/eks-node-role",
    "subnets": ["subnet-123", "subnet-456"],
    "instanceTypes": ["t3.medium"],
    "scalingConfig": {
      "minSize": 1,
      "maxSize": 3,
      "desiredSize": 1
    }
  }'

# Describe the node group
curl -s "$AWS_ENDPOINT_URL/clusters/my-cluster/node-groups/my-nodegroup"

# List node groups
curl -s "$AWS_ENDPOINT_URL/clusters/my-cluster/node-groups"

# Delete the node group
curl -s -X DELETE "$AWS_ENDPOINT_URL/clusters/my-cluster/node-groups/my-nodegroup"

# Create a Fargate profile
curl -s -X POST "$AWS_ENDPOINT_URL/clusters/my-cluster/fargate-profiles" \
  -H "Content-Type: application/json" \
  -d '{
    "fargateProfileName": "my-fargate-profile",
    "podExecutionRoleArn": "arn:aws:iam::000000000000:role/eks-fargate-role",
    "subnets": ["subnet-123", "subnet-456"],
    "selectors": [
      {
        "namespace": "default",
        "labels": {
          "app": "api"
        }
      }
    ],
    "tags": {
      "env": "dev"
    }
  }'

# Describe the Fargate profile
curl -s "$AWS_ENDPOINT_URL/clusters/my-cluster/fargate-profiles/my-fargate-profile"

# List Fargate profiles
curl -s "$AWS_ENDPOINT_URL/clusters/my-cluster/fargate-profiles"

# Delete the Fargate profile
curl -s -X DELETE "$AWS_ENDPOINT_URL/clusters/my-cluster/fargate-profiles/my-fargate-profile"

# Tag a cluster
aws eks tag-resource \
  --resource-arn arn:aws:eks:us-east-1:000000000000:cluster/my-cluster \
  --tags env=dev,team=platform

# Delete a cluster
aws eks delete-cluster --name my-cluster
```

## Java SDK Example

```java
EksClient eks = EksClient.builder()
    .endpointOverride(URI.create("http://localhost:4566"))
    .region(Region.US_EAST_1)
    .credentialsProvider(StaticCredentialsProvider.create(
        AwsBasicCredentials.create("test", "test")))
    .build();

// Create cluster
CreateClusterResponse created = eks.createCluster(r -> r
    .name("my-cluster")
    .roleArn("arn:aws:iam::000000000000:role/eks-role")
    .resourcesVpcConfig(v -> v
        .subnetIds(List.of())
        .securityGroupIds(List.of()))
    .version("1.29")
    .tags(Map.of("env", "dev")));

// Describe cluster
DescribeClusterResponse described = eks.describeCluster(r -> r
    .name("my-cluster"));

System.out.println(described.cluster().status()); // ACTIVE

// List clusters
List<String> names = eks.listClusters(r -> {}).clusters();

// Node group and Fargate profile support are currently exposed through the REST paths.

// Tag resource
eks.tagResource(r -> r
    .resourceArn(created.cluster().arn())
    .tags(Map.of("team", "platform")));

// Delete cluster
eks.deleteCluster(r -> r.name("my-cluster"));
```

## Not Implemented

The following EKS features are not yet supported:

- `UpdateClusterVersion` back to the previous Kubernetes version (a rollback), and its `rollbackConfig`
- `UpdateClusterConfig` members other than `resourcesVpcConfig`, `logging`, `accessConfig.authenticationMode`, `upgradePolicy`, `deletionProtection` and the EKS Auto Mode members
- `UpdateNodegroupConfig`
- Associating identity provider configs: `ListIdentityProviderConfigs` is always empty
