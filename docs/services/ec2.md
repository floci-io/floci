# EC2

**Protocol:** EC2 Query (XML) — `POST http://localhost:4566/` with `Action=` parameter

A request acting on a network interface carries its `ec2:Vpc` and `ec2:Subnet` (as ARNs),
`ec2:AvailabilityZone` and `ec2:NetworkInterfaceID`, read from the interface Floci holds:
stored, held by an instance as its primary interface, or owned by a VPC endpoint, NAT
gateway or Instance Connect endpoint. Which keys a resource type takes, and the member of
its botocore shape each comes from, are generated from the Service Reference and botocore
(`resourceKeys` in `iam-request-resources.json`). In a `CreateTags` or `DeleteTags` batch
every interface is checked against its own keys and tags before any tag changes; another
interface's VPC or tags cannot authorize it. Authorization reads do not create default resources.

A request acting on an instance, volume, snapshot, VPC, subnet, security group, route table,
network ACL, internet gateway, DHCP options set, launch template, Capacity Reservation,
key pair, transit gateway or transit gateway route table carries the same generated keys, read
from the record Floci holds for it: `StopInstances` on an instance carries its `ec2:InstanceType`,
`CreateSnapshot` on a volume its `ec2:VolumeSize` and `ec2:Encrypted`, and
`AuthorizeSecurityGroupIngress` on a group its `ec2:Vpc`. A key whose member Floci's record
does not hold (a volume's `ec2:AvailabilityZoneId`) stays absent. The read changes nothing
Floci holds. A transit gateway attachment is read from either side of it, a peering's from
either gateway's account and a VPC attachment from the shared gateway's owner too, and carries its
`ec2:transitGatewayAttachmentId`. A key pair is read by its name, which its ARN names it by, so a launch
naming one carries its `ec2:KeyPairName` and its tags. Floci serves no placement group or Reserved
Instance, so their keys (`ec2:PlacementGroupName`, `ec2:PlacementGroupStrategy`,
`ec2:ReservedInstancesOfferingType`) stay absent.

A request acting on a VPC peering connection carries its `ec2:AccepterVpc` and
`ec2:RequesterVpc` as the ARNs of the two VPCs it joins, each in its own Region and account,
so a cross-account or cross-Region peering can be scoped by either side.
`CreateVpcPeeringConnection` takes them for the connection from its request: `PeerVpcId`,
`PeerOwnerId` and `PeerRegion` for the accepter, `VpcId` for the requester, the caller's
account and the request's Region where the request leaves the peer's out. An accepter VPC
Floci holds is in the account holding it, as the connection records it, whatever
`PeerOwnerId` claims.

With IAM enforcement enabled, `CreateTags` and `DeleteTags` check every VPC endpoint ID
against its endpoint ARN before changing any batch member. botocore gives no `vpce-` example,
so the generated request resource table takes the prefix from the response examples of the
EC2 API reference's `CreateVpcEndpoint` page, which `tools/aws/fetch_ec2_id_examples.py`
copies, matched to botocore's output shapes.

## Instance IAM authorization

With IAM enforcement enabled, modeled instance-list operations, including `StartInstances`, `StopInstances`, `TerminateInstances`, and `RebootInstances`, authorize each requested instance ARN before changing any instance state.
Policies can scope access to an exact instance ARN or use stored tags through `ec2:ResourceTag/<key>` and `aws:ResourceTag/<key>`.
Creation-time `CreateNetworkInterface` tags also populate the regional IAM tag index.
Later `CreateTags` and `DeleteTags` keep the ENI response and authorization tags in sync,
and deleting the interface removes its indexed tags.
A batch containing an unauthorized instance is denied in full, including when another instance in that batch is allowed.
These checks also apply in EC2 mock mode.
Target members and resource-tag condition keys come from generated AWS model and Service Reference data.
Every EC2 action carries `ec2:Region`, the Region the request is made in, as `aws:RequestedRegion` does, so a policy can restrict EC2 to a Region with either key, as the [EC2 User Guide's example](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ExamplePolicies_EC2.html#iam-example-region) does.
Malformed percent escapes in a form body are rejected with a client error before authorization uses any partially decoded parameters.
See the [AWS EC2 authorization reference](https://docs.aws.amazon.com/service-authorization/latest/reference/list_ec2.html) for supported resource types and condition keys.

## Elastic IP IAM authorization

With IAM enforcement enabled, `AssociateAddress` authorizes the requested allocation and
instance or network interface against their individual ARNs and stored ownership tags.
Every supplied target needs a grant, and an explicit deny on any target rejects the request
before association. `ReleaseAddress` also resolves the allocation named by `AllocationId`,
so policies can scope release to that allocation or its stored tags.

## Instance Execution Model

`RunInstances` launches a **real Docker container** for each instance. By default, the container is kept alive with `tail -f /dev/null` so any base image works regardless of its default CMD. Catalog entries that opt into the `systemd` guest runtime start `/sbin/init` instead, with the Docker mounts needed for a systemd-based cloud-image guest. Those guests also get the Docker host's `/lib/modules/<KernelVersion>` (the running kernel's directory only, so the guest's own package manager keeps a writable `/lib/modules`) read-only, so `modprobe` finds modules the shared kernel already has (for example `br_netfilter`, which Kubernetes node setup loads). The mount is read-only, but it is not a boundary for a privileged guest: one can remount that directory read-write and load any module built for the shared kernel (see the warning below). On Docker Desktop or OrbStack, that directory is the Linux VM's, which may not hold modules matching the kernel that VM is running. If `/lib/modules/<KernelVersion>` does not exist on the Docker daemon's host, Docker creates an empty root-owned directory there and `modprobe` still fails. The bind is read-only, so a guest that installs the `linux-modules` package for the host's exact kernel version cannot write into it.

An instance container runs unprivileged, with Docker's default capabilities: guest code cannot change the host's network, load kernel modules or open the host's devices. `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` runs instance containers privileged when security-group enforcement is off; with enforcement on, an instance joins a Floci-protected network namespace and stays unprivileged either way. Privileged guest code controls the Docker host, so turn the setting on only for workloads you would run on that host yourself. An image whose catalog entry boots systemd (`guestRuntime: systemd`, such as `ami-ubuntu2404-cloud`) or registers a kubelet (`kubeletRegistersNode: true`) needs it: without it, `RunInstances` refuses the image with `UnsupportedOperation` (HTTP 400). The same setting covers a systemd guest under security-group enforcement, which gets the host's cgroup tree read-write. Docker fixes a container's privilege when it creates it, so an instance whose container was created privileged by an earlier Floci keeps that privilege through stops, starts and restarts until it is terminated.

!!! warning "Systemd guests can load modules into the host kernel"
    An instance container runs privileged only when `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES` is on and `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED` is off; with enforcement on, the container joins a Floci-protected network namespace unprivileged, without Docker's `CAP_SYS_MODULE`, and a launch whose namespace cannot be created fails rather than falling back to privileged. A privileged systemd guest with the host's `/lib/modules/<KernelVersion>` mounted can `modprobe` any module that tree holds. The module loads into the **shared** kernel of the Docker host (or Docker Desktop / OrbStack VM), not into the guest. User data or an AMI that loads modules therefore changes the machine Floci runs on. Run systemd catalog images only with user data you would run on that host yourself, and prefer a disposable VM or CI runner for untrusted workloads.

Floci masks systemd's getty units to prevent accidental disruption of the Docker host's virtual consoles.
It also mounts `/dev/null` read-only over `/dev/console` and `/dev/tty0` through `/dev/tty63`.
Pseudo-terminals remain available for SSH. Privileged guest processes can undo the masks.
Docker applies the mounts when it creates the container. Recreate existing systemd instances to apply the change.

A systemd guest gets a private cgroup namespace, as kind runs its nodes, so its systemd owns its own cgroup subtree and two guests running Kubernetes nodes do not share (and tear down) each other's `kubepods.slice`. Under security-group enforcement the guest runs unprivileged, and Docker mounts an unprivileged container's private cgroupfs read-only; there the guest keeps the host's cgroup namespace and a read-write bind of `/sys/fs/cgroup`, so it boots, but its cgroups are shared with the host and with other such guests. The private namespace was measured on OrbStack (cgroup v2); cgroup v1 hosts are untested. Floci's link-local IMDS proxy, which it starts in the guest with `docker exec`, moves itself into the leaf cgroup `/sys/fs/cgroup/floci` first: an exec'd process lands in the root of the guest's cgroup namespace, and cgroup v2 will not enable controllers in a cgroup that holds processes, so a proxy left there kept kubelet (cgroupfs driver) from creating `kubepods.slice`. Processes your own user data or SSM commands leave running in the background are not moved.

| EC2 state | Docker operation |
|---|---|
| `pending → running` | Container created and started |
| `running → stopping → stopped` | `docker stop` (30 s timeout, then SIGKILL) |
| `stopped → pending → running` | `docker start` |
| `running → shutting-down → terminated` | `docker rm -f` |
| Reboot | `docker restart` |

A guest that shuts itself down (`shutdown -h now` or `poweroff` under the `systemd` guest runtime) exits its container. Floci then applies the instance's `InstanceInitiatedShutdownBehavior`, from `RunInstances`, its launch template or `ModifyInstanceAttribute`: `stop` (the default) moves it to `stopped`, and `terminate` to `terminated`, deleting its `DeleteOnTermination` volumes as `TerminateInstances` does. Either way `DescribeInstances` reports the state reason `Client.InstanceInitiatedShutdown`, until the instance is started again. An instance launched through CloudFormation, Auto Scaling or `CreateFleet` always stops, whatever shutdown behavior it was given. A reboot, or Floci stopping its containers when it shuts down, is not a guest shutdown. An instance whose container kept running across a Floci restart is watched again once it is next started.

Terminated instances remain queryable for 1 hour (matching real EC2 tombstone behavior) before being pruned. A sweep that runs every minute removes the expired ones, with their tags, for every account.

Every state change the container manager makes in the background is written to the store as it happens, so a Floci process that is killed or restarted never restores a record stuck in a transitional state. On startup Floci settles any it still finds:

| Stored state | Settled as |
|---|---|
| `shutting-down` | The termination is finished and the container removed: `terminated` |
| `pending`, no container recorded | The launch is treated as failed: `terminated` |
| `pending`, container running | `running` |
| `pending`, container not running or not reachable | The container is stopped and kept so the instance can be started again: `stopped` |
| `stopping` | The container is stopped: `stopped` |
| `terminated`, recorded without a time | The retention clock starts at this startup |

A record is settled as `stopped` only once Docker confirms that its container stopped or is gone. When Docker cannot confirm it (it is unreachable, for one), the record keeps its state and the next start tries again, and an instance that cannot be settled is named in an error in the log. The releases of a termination (port forwards, firewall rules, addresses) are independent of the container removal, so one that fails neither skips it nor keeps the instance from terminating. The sweep that removes expired instances carries on past one that cannot be removed and reports the failure when it ends.

## Instance Resource Limits

By default, Docker containers launched for EC2 instances are bounded to the CPU and memory limits defined in the instance type catalog (`src/main/resources/ec2/instance-type-catalog.yaml`).

- **CPU limit**: Each vCPU corresponds to 1024 CPU units (Docker nanoCPUs = `vcpu * 1_000_000_000`). If the host machine has fewer physical cores than requested, Floci clamps execution to available host CPUs and warns (since Docker refuses a nanoCPUs value exceeding the host CPU count).
- **Memory limit**: Container memory is bounded to the exact MiB value specified for the instance type in the catalog.
- **Types outside the full catalog**: Docker CPU and memory limits are not applied when the full catalog lacks a type. When opted in, Standard On-Demand admission requires a known default vCPU count, as described below.
- **Configuration knob**: To disable container resource limits (for example, running a large instance type on a developer machine with limited resources), set `floci.services.ec2.instance-resource-limits: false` (or environment variable `FLOCI_SERVICES_EC2_INSTANCE_RESOURCE_LIMITS=false`).

The full catalog includes `r5.large` with 2 vCPUs, 16 GiB of memory, x86_64 processors,
EBS-only storage, and one network card supporting 3 interfaces and 10 IPv4 addresses per
interface, following the [AWS R5 specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/mo.html).
`DescribeInstanceTypes` and `DescribeInstanceTypeOfferings` use this same entry.

The catalog includes the `large` and `xlarge` sizes of the memory-optimized Graviton2
families R6g and R6gd. The `large` sizes have 2 vCPUs and 16 GiB of memory. The `xlarge` sizes have 4 vCPUs and
32 GiB. Both R6g sizes use EBS only. Each R6gd size has one local NVMe SSD,
118 GB for `r6gd.large` and 237 GB for `r6gd.xlarge`. Spot price history excludes
both Windows product descriptions for Graviton types. See the [AWS memory optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/mo.html).

`DescribeInstanceTypes` accepts the `instance-type` filter with exact names
such as `r6gd.large` or wildcard patterns such as `r6gd.*`. If you also supply
explicit instance types, only those matching the filter are returned.

`current-generation` and `burstable-performance-supported` each accept
`true` or `false`. Use both to select, for example, current-generation types
that support burstable performance.

Use `network-info.ipv4-addresses-per-interface` to match the maximum number of
private IPv4 addresses per network interface. Use `network-info.encryption-in-transit-supported`
to match whether a type automatically encrypts traffic between instances. For example,
`i4i.large` matches a capacity of `10` and encryption support of `true`.

Use `network-info.maximum-network-cards` to select types by the number of physical
network cards. For example, `c8gn.48xlarge` reports two cards and `p4d.24xlarge`
reports four in `NetworkInfo.MaximumNetworkCards`.

Use `network-info.maximum-network-interfaces` to filter on the instance-wide
limit returned in `NetworkInfo.MaximumNetworkInterfaces`. For example,
`c8gn.48xlarge` supports 24 network interfaces across its two cards, 12 per card.

`DescribeInstanceTypes` accepts `vcpu-info.default-vcpus` and `memory-info.size-in-mib`
to select instance types by their default vCPU count and memory size in MiB.
For example, `r6gd.xlarge` matches a request for 4 vCPUs and 32768 MiB.

`processor-info.supported-architecture` matches any architecture an instance
type supports. For example, `t2.small` matches both `i386` and `x86_64`.

Use `supported-usage-class` to select types by the purchase options listed in
`SupportedUsageClasses`. For example, `t3.small` matches `spot` and `on-demand`.

`DescribeInstanceTypes` accepts `instance-storage-supported` to select types with
or without local disks and `instance-storage-info.total-size-in-gb` to select
types by total local disk capacity. EBS-only types omit `InstanceStorageInfo`.

Use `instance-storage-info.disk.count`, `instance-storage-info.disk.size-in-gb`,
and `instance-storage-info.disk.type` to filter by the count, individual size in
GB, and medium of the reported disks. For example, `m5d.4xlarge` has two
300 GB SSDs and matches a disk size of `300` and a total size of `600`.

The `instance-storage-info.nvme-support` filter matches the NVMe support
reported in `InstanceStorageInfo`. For example, `m5d.large` matches `required`.
EBS-only types have no instance store and do not match this filter.

The catalog also includes `i4i.large`: 2 vCPUs, 16 GiB of memory, Intel x86_64
processors, 468 GB of local NVMe SSD storage, and one network card supporting
3 interfaces and 10 IPv4 addresses per interface, following the
[AWS storage optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/so.html).
Both describe APIs and the existing container resource limits use this entry.

The catalog also includes the M5 general purpose types `m5.xlarge`, `m5.2xlarge`, `m5.4xlarge`, `m5.8xlarge`, `m5.12xlarge`, `m5.16xlarge`, `m5.24xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS gp instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the T3 and T3a burstable general purpose types `t3.large`, `t3.xlarge`, `t3.2xlarge`, `t3a.micro`, `t3a.small`, `t3a.medium`, `t3a.large`, `t3a.xlarge`, `t3a.2xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS gp instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the C4, C5 and C6i compute optimized types `c5.large`, `c5.xlarge`, `c5.2xlarge`, `c5.4xlarge`, `c5.9xlarge`, `c5.12xlarge`, `c5.18xlarge`, `c5.24xlarge`, `c4.large`, `c6i.large`, `c6i.xlarge`, `c6i.2xlarge`, `c6i.4xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS co instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/co.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the M5d and M6i general purpose types `m5d.large`, `m5d.xlarge`, `m5d.2xlarge`, `m5d.4xlarge`, `m6i.large`, `m6i.xlarge`, `m6i.2xlarge`, `m6i.4xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS gp instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html),
as checked on 2026-11-14. They were not captured from the API.

The catalog also includes the storage optimized, GPU and accelerated computing types `i3.large`, `i4i.metal`, `g4dn.2xlarge`, `p4d.24xlarge`.
`DescribeInstanceTypes`, `DescribeInstanceTypeOfferings` and the container resource
limits use these entries. Their vCPU, memory, local storage, network-card and IPv4
values come from the
[AWS so instance type specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/so.html),
as checked on 2026-11-14. The accelerated computing types follow the [AWS accelerated computing specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/ac.html). They were not captured from the API.

### Processor manufacturer metadata

`DescribeInstanceTypes` includes `ProcessorInfo.Manufacturer` for the bundled
instance types. For Graviton, T2, T3, M5, R5 and `t3a.nano`, the values were
captured from AWS in `us-east-1` on 2026-11-04: `AWS` for Graviton, `Intel` for
T2, T3, M5 and R5, and `AMD` for `t3a.nano`.

For these R6g and R6gd sizes, the catalog reports `AWS`. For `i4i.large`,
it reports `Intel`. Both values come from the instance specifications linked above.

The catalog stores these values explicitly; architecture alone
cannot distinguish Intel from AMD. See the AWS
[ProcessorInfo API](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ProcessorInfo.html).

### AMD and Intel instance-type metadata

The catalog includes virtual sizes of M7a, M8a, M7i, M8i, C7a and C7i,
including 24xlarge and 48xlarge. CPU, memory, x86_64 architecture, AMD/Intel
manufacturer and network metadata were captured from AWS `DescribeInstanceTypes`
in us-east-1 on 2026-11-17. The AWS SDK regression fixture is
`src/test/resources/ec2/x86-instance-types.csv`. Only sizes present in that
capture are included; for example, there is no `m7i.medium`.

These entries support architecture-compatible AMI selection and the existing
synthetic offerings. They do not establish vendor-specific hardware performance,
real AWS capacity or regional availability. The Docker host supplies actual CPU
execution; a catalog entry does not turn an ARM guest into an x86 guest.

### Graviton instance-type metadata

The full catalog includes the virtual sizes of `c6g`, `c6gn`, `c7g`, `c8g`,
`m6g`, `m7g` and `m8g`: medium, large, xlarge, 2xlarge, 4xlarge, 8xlarge,
12xlarge and 16xlarge, plus 24xlarge and 48xlarge for C8g/M8g.
`DescribeInstanceTypes` and the emulator's `DescribeInstanceTypeOfferings` use
these same entries. Catalog consumers also use their ARM64 architecture and
CPU/memory capacity for launch validation and container resource limits.

The virtual sizes of `c8gn`, medium through 48xlarge, come from AWS's
[compute optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/co.html)
rather than that capture, with the interfaces of each network card from the
[ENA queues table](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ena-queues.html):
`c8gn.48xlarge` has two network cards of 12 network interfaces each. Their fixture is
`src/test/resources/ec2/c8gn-instance-types.csv`.

`RunInstances` refuses an AMI whose architecture the instance type cannot run, as
AWS does. An `x86_64` AMI on `m6g.large` answers `InvalidParameterValue` with
`The architecture 'arm64' of the specified instance type does not match the
architecture 'x86_64' of the specified AMI.`, so a Graviton type needs an `arm64` AMI.

The values were captured from AWS `DescribeInstanceTypes` in `us-east-1` on
2026-11-04, including each size's network-card/interface limits and each family's
generation and encryption-in-transit flags. The capture reports C6gn as previous
generation. All these sizes are EBS-only. See the AWS
[compute-optimized specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/co.html)
and [general-purpose specifications](https://docs.aws.amazon.com/ec2/latest/instancetypes/gp.html).

This is a bounded metadata catalog, not a live regional-availability feed.
Offerings retain Floci's synthetic region/availability-zone behavior; a catalog
entry does not establish that AWS offers the type in every region or zone.

## GPU instance types

On AWS, `InstanceType` *is* the hardware: `g5.xlarge` provisions a machine that physically has one A10G. Floci has one host with whatever cards it has, so a GPU instance type is served by attaching a local device to the instance's container. That substitution is off by default, and the `RunInstances` request is unchanged either way.

How many GPUs each type carries is a property of AWS, so it ships with Floci in `src/main/resources/ec2/instance-type-gpus.yaml`: the NVIDIA GPU sizes of the `g2`, `g3`, `g3s`, `g4dn`, `g5`, `g6`, `g6e`, `gr6`, `p2`, `p3`, `p3dn`, `p4d`, `p4de`, `p5`, `p5e`, `p5en` and `p6-b200` families. This table changes no API response; `DescribeInstanceTypes` is unaffected. Configuration covers only the local decision of which of this machine's devices may be handed out, with the same settings as [SageMaker training](sagemaker.md#gpu-backed-training):

```yaml
floci:
  services:
    ec2:
      gpu:
        enabled: true
        mode: cdi            # cdi | device-ids | count
        devices:
          - nvidia.com/gpu=GPU-0e1f2a3b
```

| Setting | Meaning |
| --- | --- |
| `enabled` | Off by default. While off, every instance container is CPU-only, exactly as before, whatever its type. |
| `mode` | How the request reaches the daemon. `cdi` names [Container Device Interface](https://github.com/cncf-tags/container-device-interface) devices, `device-ids` uses daemon device ids, and `count` asks for a number and lets the daemon choose. |
| `devices` | The devices Floci may use, for `cdi` and `device-ids`, each one device, given to one instance at a time: a device listed twice counts once, and `all` or a CDI name ending `=all` is refused. Name every device the same way, all by index or all by GPU UUID: Floci cannot ask the host which index goes with which UUID, so a list that mixes them could name one card twice and is refused. For the same reason a list does not mix whole cards with slices of cards (`MIG-` UUIDs), and an index written two ways (`0` and `00`) is refused as one device listed twice. Unset allows none, so a shared machine does not hand over every GPU by default. Ignored by `count`. |

`mode` defaults to `cdi` because daemons differ: Podman resolves only CDI and will accept a count request while attaching no device ([containers/podman#22645](https://github.com/containers/podman/issues/22645)). Floci does not detect this: against Podman, `count` or `device-ids` can start an instance with no GPU. Choosing CDI means a misconfiguration fails the launch rather than quietly running on CPU. Use `count` or `device-ids` against Docker only.

With the feature on, `RunInstances` refuses the request before any instance exists, rather than launching an instance without the GPU it asked for, when:

- the instance type belongs to an accelerated family (`g*`, `gr*`, `p*`, `inf*`, `trn*`) but the table does not list it: `Unsupported`. AMD (`g4ad`), fractional GPU (`g6f`, `gr6f`) and Arm (`g5g`) types are among these, as are all Inferentia and Trainium types, which Floci has no device for; this matches SageMaker's `ml.inf*` and `ml.trn*`. The Arm types are left out because RunInstances can check an AMI's architecture only against the full instance type catalog, which does not list them.
- fewer devices are allowed than the instance type needs, `cdi` or `device-ids` is selected with no `devices` configured, or `devices` lists an all-devices selector or names its devices in more than one way: `InsufficientInstanceCapacity`
- in `cdi` or `device-ids` mode, too few of the allowed devices are free because other instances hold them (see below): `InsufficientInstanceCapacity`
- no Docker daemon is reachable: `InsufficientInstanceCapacity`. An ordinary instance still runs as metadata only in that case, but a GPU instance would run without its GPU. A daemon lost during the launch fails the GPU instance (it ends `terminated`) for the same reason.

In mock mode (`floci.services.ec2.mock`) no instance has a container, so the GPU settings are not consulted at all.

The device is part of the instance's container, so it stays with the instance through `StopInstances`, `StartInstances` and `RebootInstances`. Docker cannot change it afterwards, so with the feature on, `ModifyInstanceAttribute` refuses an `InstanceType` change that would change the instance's GPU count (a CPU type to a GPU type, a GPU type to a CPU type, or one GPU count to another) with `UnsupportedOperation`; launch a new instance of the type instead. A change between sizes with the same count, such as `g5.xlarge` to `g5.2xlarge`, is allowed, and keeps the container's CPU and memory limits as they were, as for any type change. Each instance of a launch with `MaxCount` above one is its own container with its own device request.

In `cdi` and `device-ids` modes each device goes to one instance at a time. A launch takes the first devices in `devices` that no other instance holds, in the order they are listed, so two one-GPU instances get different cards. The devices are the host's, so instances of every account and region draw on the same list, and the devices each instance holds are stored with it, so they stay held across a Floci restart.

When too few are free, `RunInstances` refuses the launch with `InsufficientInstanceCapacity` before any instance exists, saying how many the type needs, how many are free, and that other instances hold the rest; terminate one of them or add devices. A launch of several instances gives each its own devices. Free devices do not change how many instances a launch starts, which is the number a launch of any other type would start; when they run short of that number it launches fewer, never fewer than `MinCount`, as AWS does when capacity runs short.

An instance holds its devices from `RunInstances` until its container is gone, not just until it is `terminated`:

- A stopped instance keeps them, since its container keeps the request.
- They are still held while the instance is `shutting-down`, so a launch made straight after `TerminateInstances` can be refused until the instance reaches `terminated`.
- If Docker refuses to remove the container, or cannot be asked, the terminated instance keeps its devices. Each later GPU launch tries the removal again, and its record is kept past the hour after which terminated instances are removed, until the container is gone. A launch that fails frees its devices the same way.

A GPU instance stored with no devices recorded, because it was launched before Floci recorded them or in `count` mode, is asked of its container the first time a launch needs to know. The devices the container was created with are recorded on the instance, whether it is running or stopped. When the container cannot say, because it was given its GPUs by count or the daemon cannot be reached, Floci does not guess: any free device may be that instance's, so no device is given out while its container exists, and every launch that needs one is refused with `InsufficientInstanceCapacity`, naming the instance to terminate. The same goes for an instance recorded with a device `devices` no longer names, and for a `count` mode instance whose container could not be removed when it was terminated.

In `count` mode the daemon picks the devices, so Floci cannot know which an instance holds and reserves nothing: two instances can be given the same card there and contend for its memory.

The allowlist chooses what is requested, not what a guest can reach: with `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES` on and security-group enforcement off, an instance container runs privileged, and a privileged container can open every device node on the host.

Any glibc-based AMI works, which is every catalog image but `ami-alpine`, because the NVIDIA container runtime injects the driver: `nvidia-smi` and the driver libraries appear in the guest alongside the device, whichever `mode` requested it. A workload that needs the CUDA toolkit itself can run on a CUDA image, mapped to an AMI id with an [image catalog overlay](#external-image-catalog):

```yaml
images:
  - imageId: ami-cuda
    dockerImage: docker.io/nvidia/cuda:12.8.1-base-ubuntu24.04
    name: cuda-12.8-ubuntu24.04
    description: CUDA base image for GPU instances
    architecture: x86_64
    creationDate: '2026-01-01T00:00:00.000Z'
```

Only the GPU is added. CPU and memory limits follow [Instance Resource Limits](#instance-resource-limits) as before, and apply only to types the full instance type catalog lists.

## Standard On-Demand admission

Quota admission is opt-in. Set `FLOCI_SERVICES_EC2_ENFORCE_VCPU_QUOTAS=true` to
check `RunInstances` and `StartInstances` against the applied Standard On-Demand
quota (`L-1216C47A`) for the caller's account and region. The flag defaults to
`false`, including mock mode. Disabled admission does not refuse a type merely
because its default vCPU count is absent from the snapshot.

`FLOCI_SERVICES_SERVICEQUOTAS_STANDARD_ON_DEMAND_VCPUS` supplies the applied value
(default `5`). Service Quotas reports this value independently of admission.
With admission enabled, a launch batch can return fewer than `MaxCount` when at
least `MinCount` fits, otherwise it returns `VcpuLimitExceeded`. A refused start
leaves stopped instances unchanged. Types in the Standard bucket require a
known default vCPU count; the separate CPU-only snapshot supplements the full
instance metadata catalog without inventing memory sizes or regional availability.

Only current `running` Standard On-Demand instances count. Pending, stopping,
stopped, shutting-down and terminated instances do not reserve capacity. Spot
and dedicated-host instances do not consume this bucket. RunInstances retains
direct or inherited launch-template Spot selection; explicit request market
options override the template. Requests for Spot through the other supported
launch APIs retain that provenance too.

These are checks of running usage at request admission, not a reservation ledger
or an eventual running ceiling. Accepted pending operations can complete after
other work consumes capacity, and changing a running instance's type is not
covered by the Run/Start checks. Admission does not change guest cleanup,
restart, user-data, public-address or CloudFormation lifecycle behavior.

## AMI to Docker Image Mapping

Floci resolves AMI IDs to Docker images from the EC2 image catalog at
`src/main/resources/ec2/image-catalog.yaml`. The same catalog stores the
fallback Docker image, per-AMI Docker image mappings, and `DescribeImages`
metadata.

| AMI ID | Aliases | Docker image |
|---|---|---|
| `ami-0abcdef1234567890` | `ami-amazonlinux2` | `public.ecr.aws/amazonlinux/amazonlinux:2` |
| `ami-0abcdef1234567891` | `ami-amazonlinux2023` | `public.ecr.aws/amazonlinux/amazonlinux:2023` |
| `ami-amazonlinux2023-arm64` | | `public.ecr.aws/amazonlinux/amazonlinux:2023` |
| `ami-0abcdef1234567892` | `ami-ubuntu2004` | `public.ecr.aws/docker/library/ubuntu:20.04` |
| `ami-ubuntu2204` | | `public.ecr.aws/docker/library/ubuntu:22.04` |
| `ami-ubuntu2404-arm64` | `ami-ubuntu2404` | `public.ecr.aws/docker/library/ubuntu:24.04` |
| `ami-ubuntu2404-amd64` | | `public.ecr.aws/docker/library/ubuntu:24.04` |
| `ami-ubuntu2604-arm64` | | `public.ecr.aws/docker/library/ubuntu:26.04` |
| `ami-ubuntu2604-amd64` | | `public.ecr.aws/docker/library/ubuntu:26.04` |
| `ami-ubuntu2404-cloud-arm64` | `ami-ubuntu2404-cloud` | `floci/ami-ubuntu:24.04-arm64` |
| `ami-debian12` | | `public.ecr.aws/docker/library/debian:12` |
| `ami-alpine` | | `public.ecr.aws/docker/library/alpine:latest` |
| `ami-0abcdef1234567893` | | `public.ecr.aws/amazonlinux/amazonlinux:2023` |
| `ami-opensuse-leap160` | | `registry.opensuse.org/opensuse/leap:16.0` |
| `ami-sles15sp4-byos` | | `registry.suse.com/bci/bci-base:15.4` |
| `ami-sles15sp5-byos` | | `registry.suse.com/bci/bci-base:15.5` |
| `ami-sles15sp6-byos` | | `registry.suse.com/bci/bci-base:15.6` |
| `ami-sles15sp7-byos` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles12sp5-byos` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles-sap15sp5` | | `registry.suse.com/bci/bci-base:15.5` |
| `ami-smlm-server51-x86-64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-smlm-server51-arm64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-smlm-proxy51-x86-64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-smlm-proxy51-arm64` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles12sp5` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles15sp5` | | `registry.suse.com/bci/bci-base:15.5` |
| `ami-sles15sp6` | | `registry.suse.com/bci/bci-base:15.6` |
| `ami-sles15sp7` | | `registry.suse.com/bci/bci-base:15.7` |
| `ami-sles160` | | `registry.suse.com/bci/bci-base:16.0` |
| `ami-rocky9` | | `quay.io/rockylinux/rockylinux:9.6` |
| `ami-rocky10` | | `quay.io/rockylinux/rockylinux:10.0` |
| `ami-rhel8` | | `registry.access.redhat.com/ubi8/ubi:8.10` |
| `ami-rhel9` | | `registry.access.redhat.com/ubi9/ubi:9.5` |

Any unrecognized AMI ID (including real AWS AMI IDs like `ami-0abc12345678`) falls back to the catalog `defaultDockerImage` (`public.ecr.aws/amazonlinux/amazonlinux:2023` by default).

The Ubuntu entries belong to Canonical's account, `099720109477`, with the `amazon` image owner alias AWS gives
verified publishers, so `DescribeImages` finds them with `Owners=099720109477` or `Owners=amazon`, as the Amazon Linux
entries are found with `Owners=amazon`. The SUSE and Red Hat entries carry the `amazon` alias too, and the SUSE
Marketplace listings `aws-marketplace`. An entry that names its owner account but no alias, as the Rocky Linux
entries do, has none, so `Owners=amazon` leaves it out.

### Cloud-image-derived AMI guests

The `ami-ubuntu2404-cloud` entry is an experimental Ubuntu 24.04 guest image built from Canonical cloud-image artifacts, not from the Docker-library `ubuntu:24.04` image. It is intended for EC2 workflows that need packages such as `systemd` and `cloud-init` to match a real Ubuntu cloud image more closely.

This mode is opt-in by AMI selection. The image boots systemd, so it also needs
`FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` (see
[Instance Execution Model](#instance-execution-model)); without it, `RunInstances`
refuses it with `UnsupportedOperation`. Existing catalog entries, including `ami-ubuntu2404`, keep their current
Docker-library image mapping and default `tail -f /dev/null` container
lifecycle. The cloud-image-derived entry is a separate AMI ID and alias, so
`DescribeImages` can advertise it while existing callers continue to get the
old behavior unless they choose `ami-ubuntu2404-cloud-arm64` or the
`ami-ubuntu2404-cloud` alias.

The Java metadata-driven builder lives at `io.floci.aws.tools.ami.AmiImageTool`. Its recipe is checked in at `docker/ec2/ami-images/image-build-metadata.yaml`, and generated context/provenance defaults to `target/ami-images/<image-id>/`.

```bash
./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="plan --image-id ubuntu-24.04-arm64"

./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="generate --image-id ubuntu-24.04-arm64"

./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="build --image-id ubuntu-24.04-arm64"

./mvnw -q -DskipTests compile exec:java \
  -Dexec.mainClass=io.floci.aws.tools.ami.AmiImageTool \
  -Dexec.args="smoke --image-id ubuntu-24.04-arm64"
```

## SSH Key Injection

If `KeyName` is specified at launch, Floci looks up the stored key pair's public key (generated by `CreateKeyPair` or supplied to `ImportKeyPair`) and copies it into `/root/.ssh/authorized_keys` inside the container at boot. It then attempts to start `sshd` if present, except in a `systemd` guest, whose init starts `sshd` from the image's own unit as on EC2. As an AMI's init does on every boot, Floci starts `sshd` again each time the container comes back up: after `StartInstances`, `RebootInstances`, and the restart Floci gives a running instance whose container stopped while Floci was down. The SSH port (container port 22) is mapped to a host port from the configured range (default 2200–2299), only as widely as Floci's own API is reachable (see [Published Port Address](../configuration/docker.md#published-port-address)).

Key pairs created with `CreateKeyPair` return real RSA or ED25519 private key material (see [Key Pairs](#key-pairs)), and the matching public key is injected at launch, so either a created or an imported key pair works for SSH.

When the image lacks `sshd` or `scp`, Floci first installs OpenSSH with the image's package manager, from a shell that clears `LD_LIBRARY_PATH`, `PYTHONPATH` and `PYTHONHOME` as the IMDS proxy's helper shells do.

## Security Group Port Publishing

With `FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED=true`, Floci prepares a separate Linux network namespace and an nftables default-deny policy before starting each Docker-backed instance. It checks new managed connections against both the sender's egress rules and the receiver's ingress rules, using emulated ENI addresses and security-group membership before translating to Docker addresses. Established replies use connection tracking. This filters packets but does not emulate VPC routing, NACLs, NAT gateways, or peering. Rootless Docker and Windows containers are unsupported.

The namespace belongs to a helper container per instance, which a Docker daemon or host restart stops along with the instance. Floci starts a stopped helper again with its default-deny policy, then installs the instance's policy, and only then starts the instance. It does this for every instance on startup, before the emulator reports ready, and on `StartInstances`. An instance whose helper or policy cannot be restored never runs without it: on startup it ends `stopped`, and `StartInstances` fails and leaves it `stopped`, so it can be started again.

An ENI's IPv6 addresses are part of its identity too. A rule naming an IPv6 range matches a managed peer on any IPv6 address its ENI holds, and admits that peer's traffic only on its helper's Docker IPv6 address, never on its IPv4 one. On a Docker network without IPv6 the helper has no IPv6 address, so such a rule has nothing to match. `AssignIpv6Addresses` and `UnassignIpv6Addresses` update the ENI's firewall identity at once.

Security-group permissions on a host-published port use the source visible inside Docker, and Docker can replace the original client address (Docker Desktop shows every host client as its gateway). So while enforcement is enabled, host-published access counts as traffic from outside the VPC: Floci publishes an application port only when an ingress rule opens it to every address, `0.0.0.0/0` or `::/0`, since such a rule admits a client whatever address it arrives with. A client's family is still seen on the host, so a port only `0.0.0.0/0` opens is published on the host's IPv4 addresses, one only `::/0` opens on its IPv6 addresses, and one both open on every address. While Floci publishes its container ports on loopback (see [Published Port Address](../configuration/docker.md#published-port-address)), a port is published on `127.0.0.1` instead, or on `::1` when only `::/0` opens it. The socat sidecar described below dials the instance through its protected namespace, on the instance's IPv4 address, or on its Docker IPv6 address when only `::/0` opens the port; on a Docker network without IPv6 such a port is not published. A port that only a narrower CIDR, a prefix list or a referenced group opens stays reachable on the direct container path, where the firewall sees the peer's own ENI identity. Authorizing a world-open rule after launch publishes the port. Revoking the last world-open rule closes the host listener. If egress permits TCP to every address and port in the address family the relay uses to reach the guest, revocation also closes existing connections immediately. With narrower egress, established connections can finish until the instance stops or terminates. SSH is published directly by the protected namespace.

When enforcement is disabled, an instance's security groups can open a TCP port to any CIDR source and Floci publishes that port on the host so you can reach the app from `localhost`. For each opened port Floci starts a small `alpine/socat` sidecar container that binds an allocated host port (default range 30000–30999, on the address described in [Published Port Address](../configuration/docker.md#published-port-address)) and forwards it to the instance container's IP, with `TCP_NODELAY` on both sockets so a request the client sends as two small writes is not held for the first write's delayed ACK (about 40 ms per round trip otherwise). The listen socket also takes a `backlog` of 4096 (socat's default is 5), so a burst of connections is queued rather than silently dropped from a full accept queue; the kernel caps the backlog at `net.core.somaxconn`. This works both for rules present at launch and for rules added later with `authorize-security-group-ingress`; revoking the rule removes the forward. The mapping (`app port -> host port`) is written to the logs:

```
Published EC2 instance i-0abc... app port 80 on host port 30000 (socat -> 172.17.0.3:80)
```

Notes and limitations:

- The app inside the instance must listen on `0.0.0.0` (not `127.0.0.1`) for the forward to reach it.
- Only CIDR-sourced TCP rules are published. A port opened only to a referenced security group (or via a prefix list) is not published, matching AWS: those grant reachability from the referenced group's private IPs, not from the host. With enforcement disabled the source CIDR value itself is not enforced, so a CIDR-sourced port is reachable whether the rule is `0.0.0.0/0` or narrower; with it enabled only a rule open to every address publishes the port, as described above.
- Ports are aggregated across all of the instance's security groups, SSH (22) is never re-forwarded, and any single rule whose port span exceeds `max-published-ports-per-instance` (default 20) is skipped so an allow-all range cannot spawn thousands of sidecars. The total published per instance is capped at the same limit.
- Stopping an instance tears down its forwards; starting it again does not automatically restore them (re-run `authorize-security-group-ingress`, or recreate the instance).
- When Floci restarts, each running instance's forwards are brought in line with its current rules: a forward a rule no longer opens, or that enforcement no longer allows, is removed, and one the rules now open is published.
- Set `publish-security-group-ports: false` (`FLOCI_SERVICES_EC2_PUBLISH_SECURITY_GROUP_PORTS=false`) to publish no application port; with enforcement disabled, that keeps security groups as metadata only.

## UserData

`UserData` must be base64-encoded in the request (matching the AWS wire format). Floci decodes it, copies the script into `/var/lib/user-data.sh` inside the container, and executes the script directly after SSH key injection so the script shebang selects the interpreter. Its stdout and stderr are appended to `/var/log/cloud-init-output.log` in the guest, as cloud-init does, while Floci keeps the last 2048 bytes for its own log line. If the guest cannot create that file (no `tee`, or `/var/log` is not writable), the script still runs and its output stays in Floci's log.

EC2 containers receive `AWS_EC2_METADATA_SERVICE_ENDPOINT` for IMDS and `AWS_ENDPOINT_URL` for AWS service API calls back to Floci.

CloudFormation `AWS::EC2::VPCCidrBlock` associates a secondary IPv4 `CidrBlock` or an Amazon-provided IPv6 block with the VPC, with the checks of `AssociateVpcCidrBlock`, so a subnet that depends on it can use the IPv4 block. `Ref` and `Fn::GetAtt Id` return the association ID. The IPAM and BYOIP properties are ignored: a resource that names its block only through them gets an association without a block, as the API call does in Floci. `Fn::GetAtt Ipv6CidrBlocks` and `CidrBlockAssociations` of an `AWS::EC2::VPC` return the blocks the VPC has when the stack provisions the resource that reads them, so a new or changed resource needs a `DependsOn` on the `VPCCidrBlock` to see its block. An update that associates a block also updates the unchanged resources that read these attributes, which its change set does not list. Outputs are resolved after every resource. An update that removes a `VPCCidrBlock` disassociates its block last, so the outputs and the resources that read it show the block until the next update.

CloudFormation `AWS::EC2::Subnet` takes its `Ipv6CidrBlock` and `AssignIpv6AddressOnCreation`. The block has to be inside an IPv6 block of the VPC, and `AssignIpv6AddressOnCreation` needs a block, as in `CreateSubnet` and `ModifySubnetAttribute`. An update adds, changes and removes the block of a dual-stack subnet in place; one that changes or removes the block of an IPv6-only subnet replaces the subnet. A change set reports a changed `Ipv6CidrBlock` as `Conditional`. `Fn::GetAtt Ipv6CidrBlocks` returns the block, as a list.

CloudFormation `AWS::EC2::VPCEndpoint` resolves `IpAddressType` on create and update, including parameter references. Omission, a selected `AWS::NoValue` branch, or `not-specified` uses the default `ipv4`; an explicitly empty value is rejected. Updates retain the existing replacement behavior; synthetic interfaces remain IPv4-only.

CloudFormation `AWS::EC2::LaunchTemplate` stores `LaunchTemplateData.MetadataOptions`, and `AWS::EC2::Instance` launches with its own `MetadataOptions` over those of the launch template it names, as `RunInstances` merges them, so CDK's `requireImdsv2` sets `HttpTokens=required`. A block or member of the wrong type, such as `HttpTokens: [required]`, fails the resource with CloudFormation's type error, a member given as an empty or padded string fails an instance with `InvalidParameterValue` (a launch template stores it unchecked, as `CreateLaunchTemplate` does, and the instances launched from it fail), and `AWS::NoValue` leaves a member or the whole block out. A stack update checks the options before it changes anything, applies changed ones in place, returns options it no longer declares to their defaults, and puts them back if the stack update rolls back. An update that kept the instance and changed no EC2 setting, such as one that only declares the options the instance already has, rolls back in full. When the same update also changed the instance's type, security groups, user data or tags, which have no in-place rollback, the options still go back but the stack ends `UPDATE_ROLLBACK_FAILED` for the instance ("Rollback is not implemented"). The options handling includes an update that changes or drops the instance's `LaunchTemplate` (another template or version, as `Fn::GetAtt LatestVersionNumber` gives after the template changes): AWS replaces the instance then, as `LaunchTemplate` is a replacement property, but Floci keeps it and applies what the new template declares, unless the `ImageId` or `KeyName` the template supplies changed, which replaces it. A change set still previews a literal `LaunchTemplate` change as a replacement.

An `AWS::EC2::Instance` that declares no `IamInstanceProfile` launches with the profile of the launch template it names, as `RunInstances` does, and its own `IamInstanceProfile` wins when it declares one. A template profile that IAM does not know fails the instance with `InvalidParameterValue`. A stack update that moves the instance to a template version naming another profile, or none, changes or removes the instance's profile in place, the same way it applies the version's `MetadataOptions`, and a stack rollback puts the previous profile back, whether the instance declared it or its launch template did.

## Instance Metadata Service (IMDS)

Floci runs an IMDS-compatible HTTP server on port `9169` of the host. Each launched container receives the environment variable `AWS_EC2_METADATA_SERVICE_ENDPOINT` pointing to this server.

The server is never reachable from anywhere Floci's API is not. With `floci.services.ec2.imds-host`
(`FLOCI_SERVICES_EC2_IMDS_HOST`) unset it follows `quarkus.http.host`: when the API listens on a wildcard
address (`0.0.0.0`, as the Floci image sets), so does IMDS; otherwise IMDS listens on the API's host plus only
the addresses Floci's metadata relays forward to. Natively that is the `docker0` bridge address, the same
listener switch as the embedded DNS server's (`floci.dns.bridge-listener-enabled`), and
`floci.docker.host-override` (`FLOCI_DOCKER_HOST_OVERRIDE`) when it is an IP address of this host (one outside
loopback, unless it is the API's host or the bridge address, needs
`floci.security.allow-unsafe-network-exposure`); in a container it is
Floci's address on each Docker network it is on, opened when Floci joins a network (an EC2 VPC's among them)
and closed when it leaves. When Docker cannot tell which networks Floci is on, IMDS keeps the listeners it has,
opens the API's host, and reads the networks again after 1 s, doubling up to 30 s, until a read succeeds.
Set `imds-host` to listen on one address instead; one outside loopback needs
`floci.security.allow-unsafe-network-exposure`, as the API's does. With `floci.dns.bridge-listener-enabled=false`
and the API on loopback, IMDS natively listens on loopback only, so the containers Floci launches cannot reach it.
An API on `::` listens on every IPv6 address as well as every IPv4 one, and so does IMDS.

IMDS answers a request only for the instance its source address is registered to: the address Floci gave the
instance's container, helper namespace or relay. A source registered to no instance gets no token from
`PUT /latest/api/token` and no metadata, even with a token another source obtained, so a token is honoured only from
the source registered to the instance it was issued for. Such a source gets 404; the text explaining why goes only to
a source on loopback, on a Docker `bridge` network or on a network Floci made, and any other source gets an empty 404.

Inside each launched container, the link-local address `169.254.169.254` is a proxy to this
server. The helper shells that install and start the proxy clear `LD_LIBRARY_PATH`,
`PYTHONPATH` and `PYTHONHOME` before running system tools, so an application's library search
path and Python installation do not reach the package manager, `socat` and `curl`. The
container's configured environment and the application's processes keep these variables. The
proxy is ready once an IMDSv2 token request with a 60-second TTL succeeds and that token reads the
instance ID. The check bypasses any HTTP proxy the image configures, a failed or empty token
response does not fall back to a tokenless request, and the check passes on an instance that
requires tokens.

For EC2 guests, a NAT rule routes link-local port `80` to the IMDS relay on port `42169`, leaving
the guest's wildcard port `80` available. An unprivileged instance container has no capability to
add the link-local address or that rule, so a short-lived container of the network helper image
(`FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_HELPER_IMAGE`) joins the instance's network namespace
with `CAP_NET_ADMIN`, adds both when they are missing (with `nft`, or `iptables` where `nft`
cannot), and exits. The instance itself runs only the `socat` relay, installing `socat` and `curl`
when its image lacks them. If the helper adds the address but neither tool can add the rule, the
relay listens on link-local port `80` itself, as Floci's older relay did, which can conflict with a
guest server binding `0.0.0.0:80`. If the helper cannot add the address, for example because its
image cannot be built or pulled, the instance runs without IMDS and Floci logs a warning. A
privileged instance container sets all of this up itself, as before. Under security-group
enforcement, the instance's own helper container sets up the address, the rule and the relay, with
the same port `80` fallback.

`iam/info` returns the ARN and ID that IAM holds for the attached profile, and 404 when that
profile is missing, has no role or does not match the attached ARN. An EKS cluster node, whose
profile Floci synthesizes, reports the synthesized ARN and a stable ID instead while IAM holds no
such profile.

Both IMDSv1 (no token) and IMDSv2 (token-based) flows are supported:

```bash
# IMDSv2 — get a token first
TOKEN=$(curl -s -X PUT "http://169.254.169.254/latest/api/token" \
  -H "x-aws-ec2-metadata-token-ttl-seconds: 21600")

# Then use the token for metadata requests
curl -s -H "x-aws-ec2-metadata-token: $TOKEN" \
  http://169.254.169.254/latest/meta-data/instance-id
```

As on AWS, the token TTL must be an integer from 1 to 21600 seconds, or the `PUT` returns `400`. A metadata request that presents an unknown or expired token returns `401`, which tells the SDK to fetch a new token. A token is valid only on the instance that requested it: presenting it from another instance returns `401`. A request without a token header uses IMDSv1 unless the instance's `HttpTokens` is `required`; then, as on AWS, a `GET` or `HEAD` returns `401` and no metadata, for every path. `HttpTokens` comes from `RunInstances` (directly or through its launch template), from an EC2 Fleet's launch template, from Auto Scaling (a launch configuration's `MetadataOptions`, or a launch template given directly or through a mixed instances policy), or later from `ModifyInstanceMetadataOptions`. EKS cluster nodes always accept IMDSv1: `ModifyInstanceMetadataOptions` refuses them with `OperationNotPermitted`, as their stop, start, reboot and terminate actions are refused.

User data is returned as the original base64-decoded bytes, without decompressing gzip content or converting binary data to text. Older records without the original encoding, or records with malformed saved encoding, use their saved UTF-8 text. The response uses `application/octet-stream`, matching the [AWS user-data retrieval contract](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instancedata-data-retrieval.html). Missing or empty data returns `404`; whitespace is preserved. Script execution retains its separate bounded gzip decoding.

### Supported IMDS endpoints

| Endpoint | Returns |
|---|---|
| `GET /latest/meta-data/instance-id` | Instance ID |
| `GET /latest/meta-data/ami-id` | Image ID |
| `GET /latest/meta-data/instance-type` | Instance type |
| `GET /latest/meta-data/local-ipv4` | Private IP |
| `GET /latest/meta-data/public-ipv4` | Public IP — the container IP where that is routable from the host, `127.0.0.1` otherwise |
| `GET /latest/meta-data/public-hostname` | Public hostname |
| `GET /latest/meta-data/local-hostname` | Private DNS name |
| `GET /latest/meta-data/hostname` | Private DNS name |
| `GET /latest/meta-data/mac` | MAC address of first ENI |
| `GET /latest/meta-data/block-device-mapping[/]` | `ami`, `ebs1` and on, `root`: one `ebsN` for each EBS volume other than the root attached when the instance launched or last started; a volume attached or detached since changes the list at the next start. An instance Floci doesn't launch or start through EC2 (an EKS cluster node or an EMR node), and one stored before Floci recorded the list until its next start, lists `ami` and `root` only |
| `GET /latest/meta-data/block-device-mapping/{entry}` | The entry's device: `ami` and `ebsN` without `/dev/` (`xvda`, `sdf`), `root` with it (`/dev/xvda`) |
| `GET /latest/meta-data/network/interfaces/macs[/]` | MAC addresses of the instance's current attached interfaces |
| `GET /latest/meta-data/network/interfaces/macs/{mac}[/]` | Available fields for that attached interface |
| `GET /latest/meta-data/network/interfaces/macs/{mac}/{field}` | IPv4 interface identity, addresses, security groups, subnet and VPC CIDRs |
| `GET /latest/meta-data/security-groups` | Security group names |
| `GET /latest/meta-data/placement/availability-zone` | AZ |
| `GET /latest/meta-data/placement/availability-zone-id` | AZ ID (for example `use1-az1`), the same ID `DescribeSubnets` reports for the zone |
| `GET /latest/meta-data/placement/region` | Region |
| `GET /latest/meta-data/iam/info` | IAM instance profile info |
| `GET /latest/meta-data/iam/security-credentials/` | Role name list |
| `GET /latest/meta-data/iam/security-credentials/{role}` | Temporary credentials |
| `GET /latest/meta-data/identity-credentials/ec2/info` | Instance identity role info (`Code`, `LastUpdated`, `AccountId`) |
| `GET /latest/meta-data/identity-credentials/ec2/security-credentials/ec2-instance` | Instance identity role credentials |
| `GET /latest/user-data` | Original user-data bytes, including compressed content |
| `GET /latest/dynamic/instance-identity/document` | [EC2 instance identity document](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-identity-documents.html) with the instance launch time in `pendingTime`. Floci uses the cluster creation time for synthetic EMR nodes, including nodes added later. Billing and product codes, kernel ID and RAM disk ID are `null`. |

Network-interface metadata follows the registered instance's account and region,
including primary and secondary addresses already represented in EC2 state.
Detaching an interface removes it from this view. Unknown or unattached MACs and
unavailable fields return `404`; IMDSv2 token requirements and instance isolation
apply to every path. The modeled interfaces use network card zero. The existing
IPv6 fields remain available for interfaces with IPv6 state. Delegated prefixes
and public-address association metadata are not supplied by this view. These
endpoints read existing state; they do not create guest interfaces or allocate
addresses, and do not imply full VPC CNI compatibility.

IAM credentials are served when the instance has an `IamInstanceProfile.Arn` that resolves to an existing instance profile with one role in the profile's account. The role list uses the role name, which can differ from the profile name. Missing profiles, missing roles, and requests for another role return `404`.

Instance identity credentials are served for every instance, with or without an instance profile, under `identity-credentials/ec2/`, with directory listings at each level. They are a session of the instance identity role, `arn:<partition>:sts::<account>:assumed-role/aws:ec2-instance/<instance-id>` to `GetCallerIdentity`, where `<account>` is the account that launched the instance. As on AWS, no identity policy applies to that role, so with IAM enforcement on they are granted nothing beyond what needs no permission, such as `sts:GetCallerIdentity`. They follow the same lifetime, refresh and revocation rules as role credentials. The SSM Agent requests them first when it registers.

Each registered instance receives its own temporary IAM session. Credentials last one hour and refresh on retrieval during the final five minutes; the previous generation remains valid until expiration. Role credentials fetched with an IMDSv2 token and without one are different sessions, and CloudTrail records each with the version that delivered it (`ec2RoleDelivery`). Floci revokes tracked sessions when the instance is unregistered or IMDS shuts down, and discards persisted EC2 sessions when Floci restarts. Restored guests obtain fresh credentials after metadata registration is rebuilt.

Guests with an instance profile receive endpoint and region settings without Floci's static `test` credentials, allowing the standard SDK credential chain to reach IMDS. Guests without an instance profile retain the existing local `test` credential environment. Custom images can still override the SDK chain with their own credentials. This does not add EKS access-entry authorization or change Floci's global IAM enforcement configuration.

### IMDS and SSM managed instances

IMDS only knows about containers that Floci itself launched through `RunInstances`. That launch is what installs the link-local `169.254.169.254` proxy inside the container and maps the container's IP to its instance record. A restarted container (`StopInstances` then `StartInstances`) has a new network namespace, so once the instance is `running` `StartInstances` sets the proxy up again. An instance under security-group enforcement keeps its helper container's namespace; `StartInstances` attempts to migrate an older TCP/80 listener before starting the workload.

Registering a container with SSM is independent of this: an SSM agent that calls `UpdateInstanceInformation` becomes a managed instance, but that does not create an EC2 instance record, does not install the IMDS proxy, and does not register the container with IMDS. From such a container, `curl http://169.254.169.254/...` fails outright (no proxy), and a request sent straight to the host IMDS port returns `404` with a message explaining that no EC2 instance is registered for the source IP. Floci also logs a warning when an SSM agent registers from a container that is not backed by a Floci EC2 instance.

To get a container that both answers IMDS (including instance profile credentials) and executes `SendCommand` directly, launch it with `RunInstances` first, then register that same container's SSM agent as a managed instance. Do not register an arbitrary or pre-existing container directly with SSM and expect IMDS to work. See [SSM](ssm.md#run-command-execution) for the SendCommand side of this.

### Cluster Node Instances

When an EKS cluster is running, its synthesized node instance is registered and visible through the EC2 service:

- **Visibility**: Exposed via `DescribeInstances` and `DescribeInstanceStatus` with its synthesized instance ID (`i-...`), type (`m5.large`), running state, VPC, subnet, launch time, and cluster tags (`Name`, `kubernetes.io/cluster/<cluster-name>=owned`, `eks:cluster-name=<cluster-name>`). It can be queried by ID, filtered, or listed with other instances.
- **Network interface**: A node holding an address in its subnet has a primary network interface there, at that address, holding the cluster security group, as an EKS node's interface does. With the [EKS VPC pod network](eks.md#vpc-pod-network) on, the interface also lists the node's IPv4 `/28` prefixes in `ipv4PrefixSet`, whose addresses its pods hold. A node whose subnet is not Docker-backed, or that got no address in it, has none. `DescribeInstances` reports the interface and the group with the instance, and `DescribeNetworkInterfaces` lists the interface as it lists an instance's launch-created one, with the same filters. Its ids derive from the cluster, so they survive a restart. The cluster security group cannot be deleted while the node holds it.
- **Changes stored through EC2**: An action such as `ModifyInstanceAttribute` stores EC2's copy of the node. The copy keeps what the action changed, while the node's address, subnet and interfaces follow its cluster, which may replace the node. Deleting the cluster ends the node as terminating it would: the copy is dropped, and volumes attached to the node are detached, or deleted when their `DeleteOnTermination` is set.
- **Operations**: Supports volume attachments (`AttachVolume`, `DetachVolume`), instance attribute inspection and modification, and resource tagging (`CreateTags`, `DeleteTags`, `DescribeTags`), its network interface's tags included.
- **Lifecycle protection**: Lifecycle actions that would mutate or delete the node through EC2 (`TerminateInstances`, `StopInstances`, `StartInstances`, `RebootInstances`), `ModifyInstanceMetadataOptions`, which the node's IMDS would not see, and `ModifyNetworkInterfaceAttribute`, `AssignIpv6Addresses` and `UnassignIpv6Addresses` on its network interface are rejected with `OperationNotPermitted` (HTTP 400) as a Floci emulation limitation because the instance directly represents the underlying k3s cluster container. In real AWS, cluster node instances in an Auto Scaling group can be terminated or stopped and are subsequently replaced by the ASG. In Floci, the node instance lifecycle is managed solely through the EKS cluster lifecycle.

### Managed instances

An instance a service provider runs for the account, such as an [EKS Auto Mode node](eks.md#auto-mode-nodes), is a
managed instance, as on AWS. Its `operator` says so: `managed` is `true`, `principal` names the service
(`eks.amazonaws.com`), and `hiddenByDefault` is `true`. Every other instance has an `operator` too, with `managed` and
`hiddenByDefault` `false` and no principal, as AWS writes it. `RunInstances`, `DescribeInstances` and each `DescribeInstanceStatus` item carry it.

- **Hidden from lists and filters.** A `DescribeInstances` or `DescribeInstanceStatus` call that lists or filters
  instances leaves it out, unless it sets `IncludeManagedResources` to `true`. A value that isn't a boolean is refused
  with `InvalidParameterValue`.
- **Named by ID, it is returned.** A call naming it in `InstanceId` returns it whatever `IncludeManagedResources` says.
- **Filters.** `operator.managed` (`true` or `false`) and `operator.principal` select by its operator.

Floci doesn't have the account's managed resource visibility setting (`ModifyManagedResourceVisibility`): managed
instances are always hidden by default. It doesn't refuse `TerminateInstances` on a managed instance either. AWS
doesn't let the account terminate one, but documents no error code for it.

## Default Resources

Floci seeds the following resources on first use in each region so Terraform, the AWS CLI, and SDK clients work out of the box without any setup:

| Resource | ID | Details |
|---|---|---|
| Default VPC | `vpc-<17 hex>` | CIDR `172.31.0.0/16`; derived from the region, stable across restarts |
| Default Subnet (AZ a) | `subnet-<17 hex>` | CIDR `172.31.0.0/20`; derived from the region and zone |
| Default Subnet (AZ b) | `subnet-<17 hex>` | CIDR `172.31.16.0/20`; derived from the region and zone |
| Default Subnet (AZ c) | `subnet-<17 hex>` | CIDR `172.31.32.0/20`; derived from the region and zone |
| Default Security Group | `sg-<17 hex>` | `groupName=default`, all-traffic egress; derived from the region |
| Default Internet Gateway | `igw-<17 hex>` | Attached to default VPC; derived from the region |
| Main Route Table | `rtb-<17 hex>` | Associated with default VPC; derived from the region |
| Default Network ACL | `acl-<17 hex>` | Allow-all, associated with the default subnets; derived from the region |

The exact ids are region-derived (a hash of the region, plus the zone or subnet where there is more than one) and differ between regions; discover the real ids through the Describe APIs rather than hard-coding them.

## Supported Actions

Where an action reads `Filter.N`, every filter is joined with an AND and the values of one filter
with an OR, as the [Filter](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_Filter.html)
reference describes. A name given twice counts as two filters, so `tag-key` with `Env` and
`tag-key` with `Team` find only the resources that carry both tag keys, and two `vpc-id` filters
naming different VPCs find nothing.

### Instances

| Action | Description |
|--------|-------------|
| RunInstances | Creates one or more local EC2 instances, starting Docker-backed runtime when not in mock mode. Security groups come from `SecurityGroupId.N` or, as Terraform sends them with an interface spec, from the primary interface's `NetworkInterface.1.SecurityGroupId.N`. `SecurityGroupId.N` beside any `NetworkInterface.N` is `InvalidParameterCombination`, whether or not the interface names groups. A launch without groups uses the default security group of its subnet's VPC. Each `TagSpecification` tags the resource type it names: `instance` the instances, `volume` the EBS volumes the launch creates and `network-interface` the interfaces it creates. A launch template's tags for each of those types apply too, a request tag replacing the template's tag of the same key. A rejected tag fails the launch before anything is created. A retry with the same `ClientToken` and the same request returns the first call's reservation, its instances as they are now, and launches nothing; the same token with any other parameter, compared as sent (a launch template by name and version, not its contents), fails with `IdempotentParameterMismatch`. `Placement.AvailabilityZone` without a subnet launches in that zone's default subnet. With a `SubnetId` or `Placement.AvailabilityZone` the token is zonal, so another Availability Zone launches there. `DryRun` does not use a token up, and a call that fails does not record it. |
| CreateFleet | Creates an instant local fleet from launch-template configurations and on-demand or spot overrides. DryRun returns the AWS-compatible `DryRunOperation` error without launching instances. An override's `SubnetId` naming several subnets separated by commas is not yet split: the fleet takes it as one subnet ID, though IAM checks the request on each subnet it names. |
| DescribeInstances | Lists or returns stored EC2 instances. The `network-interface.attachment.status` filter matches an instance when one of its network interface attachments has a requested status. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. A filter name the API reference does not list for DescribeInstances (`tag:<key>` is listed, and `tag-value` is taken too, as AWS takes it) is `InvalidParameterValue` ("The filter '<name>' is invalid"), and that is reported after the `InstanceId` and `MaxResults` combination but before a `MaxResults` below 5. |
| TerminateInstances | Terminates instances and updates their stored lifecycle state. |
| StartInstances | Starts stopped instances and their local runtime when applicable. |
| StopInstances | Stops running instances and updates their stored lifecycle state. An instance id AWS wouldn't form is refused with `InvalidInstanceID.Malformed`, a dry run included, as AWS refuses it (measured). |
| RebootInstances | Reboots instances through the local EC2 service model. |
| DescribeInstanceStatus | Returns status records for stored instances. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| GetConsoleOutput | Returns a console log carrying the guest's SSH host keys between the `-----BEGIN SSH HOST KEY KEYS-----` and `-----END SSH HOST KEY KEYS-----` markers cloud-init prints, read from the running instance container. An instance that is not running, or whose container cannot be read, returns an empty log, as a just-launched one does on AWS. An instance in another region is `InvalidInstanceID.NotFound`. `DryRun=true` returns `DryRunOperation` before the instance is looked up, as on AWS. |
| DescribeInstanceCreditSpecifications | Returns the CPU credit option of burstable performance instances. A named instance id reports the option the instance acquired at launch, either the explicit `CreditSpecification.CpuCredits` or the family default, `standard` for t2 and `unlimited` for t3, t3a and t4g. An id that is not a burstable performance instance reports `standard`, and only an unknown id is an error. Naming no id returns the instances on the unlimited option, including one that kept `unlimited` after a resize onto a non-burstable type. `Filter.N` supports the modeled `instance-id` and narrows whichever set the request selected. `MaxResults` accepts 5 through 1000 and cannot be combined with instance ids. `DryRun=true` returns `DryRunOperation`. |
| DescribeInstanceAttribute | Returns a supported attribute for an instance. `ebsOptimized` reports what `RunInstances` (or its launch template) set; instances launched by CloudFormation, Auto Scaling or Fleet report `false`. `DryRun=true` is answered with `DryRunOperation` once `InstanceId` and `Attribute` are given, before anything is looked up, as AWS answers it. |
| ModifyInstanceAttribute | Updates supported mutable attributes for an instance. `UserData.Value` (base64) needs the instance stopped, as on AWS, and answers `IncorrectInstanceState` otherwise. A group or `SourceDestCheck` change on an instance with more than one network interface answers `InvalidInstanceID` ("There are multiple interfaces attached to instance..."), as on AWS; change each interface with `ModifyNetworkInterfaceAttribute` instead. A request naming more than one attribute (by `Attribute` or by the members setting them) answers `InvalidParameterCombination` ("You can specify only one attribute at a time.") and changes none, as AWS takes "only one attribute at a time". `DryRun=true` naming an instance is answered with `DryRunOperation` once the request is well formed, before the instance is looked up, as AWS answers it (measured), so an instance that doesn't exist, or a type change for a running one, which AWS's real call refuses, gets it too (Floci's real call still changes a running instance's type); one naming no instance, or changing block device mappings, still runs the real call's checks first (not measured). |
| ModifyInstanceMetadataOptions | Updates an instance's IMDS options, changing only the fields the request names. An EKS cluster node is refused with `OperationNotPermitted`. |

### VPCs

| Action | Description |
|--------|-------------|
| CreateVpc | Creates a VPC with the requested CIDR block. `InstanceTenancy` accepts `default` or `dedicated`; `host` is rejected with `InvalidParameterValue`, as on AWS. `DryRun=true` is answered with `DryRunOperation` and creates nothing. A tag specification error keeps its own error; the CIDR block and the tenancy are checked only without `DryRun`. |
| DescribeVpcs | Lists or returns stored VPCs. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteVpc | Deletes a VPC from the local EC2 store, together with its default security group and rules, main route table and default network ACL. Docker network cleanup waits for an in-flight creation and prevents queued attaches from recreating the deleted network. Fails with `DependencyViolation` while the VPC still has a subnet, a security group, route table or network ACL other than those defaults, a VPC endpoint, an attached internet gateway or egress-only internet gateway, a transit gateway attachment, an Elastic Load Balancing v2 load balancer, or anything still holding a network interface in one of its subnets: an instance that is not terminated, a NAT gateway that is not deleted or failed, a standalone network interface, an interface endpoint, or a Lambda function or published version configured in the VPC. `DryRun=true` naming a well-formed id is answered with `DryRunOperation` before the VPC is looked up, as AWS answers it (measured), so one that doesn't exist or still has dependencies gets it too, and nothing is deleted. |
| ModifyVpcAttribute | Updates supported VPC attributes. `EnableDnsSupport` and `EnableDnsHostnames` in one request answer `InvalidParameterCombination` and change neither: "You cannot modify the DNS resolution and DNS hostnames attributes in the same request." |
| DescribeVpcAttribute | Returns a supported VPC attribute. `DryRun=true` is answered with `DryRunOperation` once `VpcId` and `Attribute` are given, before anything is looked up, as AWS answers it. |
| CreateDhcpOptions | Creates a DHCP options set with the supplied configurations and optional tags. |
| DescribeDhcpOptions | Lists DHCP options sets by ID or filters, with paginated results. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| AssociateDhcpOptions | Associates an options set with a VPC; `default` leaves the VPC with no DHCP options. |
| DeleteDhcpOptions | Deletes an unassociated DHCP options set. |
| DescribeVpcEndpointServices | Lists common AWS interface endpoint services, and S3 and DynamoDB (gateway and interface), in every availability zone, named per partition (see [Partitions](../configuration/partitions.md)). A `ServiceName` filter is echoed back as asked. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. The account's own endpoint services are listed too, to that account only. |
| CreateVpcEndpoint | Creates a VPC endpoint record, including its `PolicyDocument` and the per-subnet IPv4 and IPv6 addresses named by `SubnetConfiguration.N`. `IpAddressType` defaults to `ipv4`. Interface and gateway address types are stored as metadata. Synthesized endpoint interfaces still carry IPv4 only; IPv6 networking is not emulated. An `Ipv4` value outside the named subnet's CIDR, or among the first four or the last address AWS reserves in it, is rejected with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` once the VPC and every route table, subnet and security group the request names pass the checks the real call makes, as AWS answers it after refusing an unknown VPC or route table, and nothing is created. A retry with the same `ClientToken` returns the endpoint the first call created, while that endpoint exists, and the response echoes the token; the same token with another VPC, service, endpoint type, address type, private DNS setting, policy, route table, subnet, security group, subnet configuration or `TagSpecification` tag set fails with `IdempotentParameterMismatch` (changes made later with `ModifyVpcEndpoint` or `CreateTags` do not count). Once the endpoint is deleted its token can create a new one. `DnsOptions`, `ServiceRegion`, `ResourceConfigurationArn` and `ServiceNetworkArn` are not read, so a difference in them is not a mismatch. |
| DescribeVpcEndpoints | Lists or returns stored VPC endpoints, including their IP address type. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| ModifyVpcEndpoint | Associates or disassociates route tables, subnets and security groups, sets or resets the endpoint policy, and updates stored `IpAddressType` metadata. Omitting the type preserves its current value; malformed types are rejected before changes are applied. `SubnetConfiguration.N` replaces the addresses pinned for a subnet, under the same address validation as CreateVpcEndpoint. `DnsOptions` is accepted and ignored. `DryRun=true` is answered with `DryRunOperation` once the endpoint and every ID the request adds pass the checks the real call makes, as AWS answers it after refusing an unknown endpoint, and nothing changes. |
| DeleteVpcEndpoints | Deletes VPC endpoint records. An endpoint that does not exist is listed under `unsuccessful` with `InvalidVpcEndpoint.NotFound` and the message `user <account> does not own a resource <id>`, naming the caller's account, while the others named are deleted, as AWS answers it. A request without an endpoint ID fails with `InvalidParameter` (`vpc_endpoint_id is a required member`), dry run or not, as AWS answers it. `DryRun=true` is answered with `DryRunOperation` before any endpoint is looked up, as AWS answers it: an unknown or malformed one still gets it, and the endpoints stay. |
| CreateVpcEndpointServiceConfiguration | Creates a PrivateLink endpoint service backed by existing network or gateway load balancers, `Available` at once, with `ClientToken` replay and `vpc-endpoint-service` tags. `AcceptanceRequired` defaults to `true`. A `PrivateDnsName` is reported `pendingVerification`; no verification runs. |
| DescribeVpcEndpointServiceConfigurations | Lists the account's endpoint services in the region, filtered by `service-id`, `service-name`, `service-state`, `supported-ip-address-types` or tags, with pagination. |
| ModifyVpcEndpointServiceConfiguration | Changes acceptance, private DNS name, load balancers, IP address types and supported regions. |
| DeleteVpcEndpointServiceConfigurations | Deletes endpoint services and their tags, listing unknown IDs under `unsuccessful`. |
| DescribeVpcEndpointServicePermissions | Lists the principals recorded as allowed on an endpoint service. |
| ModifyVpcEndpointServicePermissions | Records or removes allowed principals (`*`, or an account root, user, role or organizational unit ARN). They are not enforced. |
| DescribeVpnGateways | Validates filters and returns empty discovery results; explicit IDs return not-found errors. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| CreateDefaultVpc | Creates or returns the default VPC for the region. |
| AssociateVpcCidrBlock | Adds a secondary CIDR block association to a VPC. |
| DisassociateVpcCidrBlock | Removes a secondary CIDR block association from a VPC. |

`DescribeVpnGateways` provides discovery compatibility when no resources exist; virtual
private gateway lifecycles are not modelled.

Endpoint services are configuration only: no traffic is forwarded, other accounts cannot discover
them, endpoint connections (`DescribeVpcEndpointConnections`, `AcceptVpcEndpointConnections`,
`RejectVpcEndpointConnections`) are not served, and deleting a load balancer an endpoint service uses is
not refused.

With IAM enforcement on, an `available` gateway endpoint for S3 or DynamoDB routes the requests of the instances in
the subnets of its route tables: such a request carries the endpoint's condition keys (`aws:SourceVpce`,
`aws:SourceVpc` and the rest) instead of `aws:SourceIp`, and the endpoint's `PolicyDocument` decides beside the
caller's policies. See [VPC gateway endpoints](iam.md#vpc-gateway-endpoints).

### Subnets

| Action | Description |
|--------|-------------|
| CreateSubnet | Creates a subnet in a VPC. `DryRun=true` is answered with `DryRunOperation` and creates nothing. A tag specification error or a missing `VpcId` or VPC keeps its own error; the CIDR block, zone, IPv6 block and overlap with other subnets are checked only without `DryRun`. |
| DescribeSubnets | Lists or returns stored subnets. The `default-for-az` filter and its `defaultForAz` alias select default or non-default subnets; values are ORed and separate filters are ANDed. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteSubnet | Deletes a subnet from the local EC2 store. Fails with `DependencyViolation` while the subnet still has a transit gateway attachment, an Elastic Load Balancing v2 load balancer, or anything holding a network interface in it: an instance that is not terminated, a NAT gateway that is not deleted or failed, a standalone network interface, an interface endpoint, or a Lambda function or published version whose `VpcConfig` names the subnet. `DryRun=true` naming a well-formed id is answered with `DryRunOperation` before the subnet is looked up, as AWS answers it (measured), so one that doesn't exist or is in use gets it too. |
| ModifySubnetAttribute | Updates supported subnet attributes. |

### Security Groups

New security groups in a VPC with an IPv6 CIDR block include the default `::/0` outbound rule alongside `0.0.0.0/0`. Associating the first IPv6 CIDR block also adds IPv6 outbound access to existing groups whose outbound permissions still consist only of the original IPv4 rule; groups with customized outbound permissions retain them. Both `DescribeSecurityGroups` and `DescribeSecurityGroupRules` expose the added rules.

| Action | Description |
|--------|-------------|
| CreateSecurityGroup | Creates a security group in a VPC, the default VPC when `VpcId` is absent or empty. `DryRun=true` is answered with `DryRunOperation` and creates nothing. A tag specification error or a missing `GroupName`, `GroupDescription` or VPC keeps its own error; a taken group name is checked only without `DryRun`. |
| DescribeSecurityGroups | Lists or returns stored security groups. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteSecurityGroup | Deletes a group and its rules by ID, or by name within the account and region's default VPC. Name lookup reports `VPCIdNotSpecified` when no default VPC exists. Default groups cannot be deleted. Existing network-interface, active-instance and other same-VPC group references report `DependencyViolation`; self-references do not prevent deletion. `DryRun` reports `DryRunOperation` without deleting the group or rules. Blank or malformed boolean values are rejected before deletion. |
| AuthorizeSecurityGroupIngress | Adds inbound permissions. Sources may be IPv4 ranges, IPv6 ranges, or another security group (`UserIdGroupPairs`, sent on the wire as `Groups`); prefix list sources are not stored. One rule is stored per source, each carrying its own description. |
| AuthorizeSecurityGroupEgress | Adds outbound permissions, with the same source types as the inbound call. |
| RevokeSecurityGroupIngress | Removes inbound permissions. Matches on protocol and port range only, so it removes every permission on that port regardless of source. Protocol numbers and names match each other (`6` is `tcp`), and an all-traffic (`-1`) permission matches whatever ports the request names, as on AWS (Terraform revokes the default egress rule as `-1` with ports `0`). `DryRun=true` is answered with `DryRunOperation` once the group exists, before its rules are matched, as AWS answers it (measured). |
| RevokeSecurityGroupEgress | Removes outbound permissions, matched the same way as the inbound call. `DryRun=true` naming a well-formed id is answered with `DryRunOperation` before the group is looked up, as AWS answers it (measured). |
| GetSecurityGroupsForVpc | Lists the security groups belonging to one VPC, with the same filters as the describe call. `DryRun=true` is answered with `DryRunOperation` once the VPC is found, as AWS looks it up first. |
| DescribeSecurityGroupRules | Lists stored security group rules. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| ModifySecurityGroupRules | Applies only the nested `SecurityGroupRule.Description` field; other rule fields are ignored. Updates both rule and group views. Every rule must belong to the requested group before any update is applied. |
| UpdateSecurityGroupRuleDescriptionsIngress | Updates descriptions on matching inbound security group rules. |
| UpdateSecurityGroupRuleDescriptionsEgress | Updates descriptions on matching outbound security group rules. |

### Key Pairs

`ImportKeyPair` takes the key types and formats AWS documents: an RSA or ED25519 key as an OpenSSH
public key line, and an RSA key also as an RFC 4716 file or as base64 DER, bare or in PEM armour.
AWS lists 1024, 2048 and 4096 bits as the supported RSA lengths but imports others too, such as
8192 bits; Floci takes any length from 1024 to 16384 bits, the range OpenSSH reads, which also
covers ssh-keygen's default of 3072. A DSA, ECDSA, security-key or certificate key, a key line
whose blob is incomplete, has bytes after its key or declares another type, and material holding
more than one key line are refused with `InvalidKey.Format`. The key is stored as one OpenSSH line,
which is what `RunInstances` copies into `authorized_keys`. `CreateKeyPair` and `ImportKeyPair`
take a `KeyName` of up to 255 ASCII characters with no leading or trailing space; a missing or
blank one is `MissingParameter`, and they answer any other with `InvalidParameterValue`. Either
action refuses a name that a key pair in the account and region already has with
`InvalidKeyPair.Duplicate`, and of two that ask for a free name at the same moment, one stores its
key pair and the other gets that error.

`DescribeKeyPairs` returns each key pair's `keyType` and `createTime`. It filters by `key-pair-id`,
`key-name`, `fingerprint`, `tag-key` and `tag:<key>`, as AWS documents, and also by `key-type`,
which AWS does not document; `*` and `?` are wildcards. Filters are ANDed, a repeated name
included, and the values of one filter are ORed. Any other filter name is `InvalidParameterValue`.
It omits the public key unless `IncludePublicKey=true`, read as `true` or `false` in any case and
as `false` when empty or blank; any other value is `InvalidParameterValue`. When requested, it
returns the OpenSSH public key with the key-pair name as its comment, whatever comment the key was
imported with; a name holding a control character, such as a line break, is left off. It never
returns private key material.

A key pair saved by an earlier version of Floci is described from what it stored. It has no
`createTime`, and its `keyType` is read from the stored public key, created or imported, and is
`rsa` for a created key pair saved before Floci kept its public key; it is left out when imported
material would not import now or cannot be read. Its imported material is kept as it was given,
and is what `RunInstances` copies into `authorized_keys`. Material that is not exactly one whole OpenSSH public key is described without
one: PEM, DER or RFC 4716 text, material of more than one line, a line whose blob lacks a field its
type requires (such as an `ssh-rsa` blob with no modulus), has bytes after its key or declares a
different type than the line names, and a key of any type but `ssh-rsa`, `ssh-ed25519`,
`ecdsa-sha2-nistp256`, `ecdsa-sha2-nistp384`, `ecdsa-sha2-nistp521`, `sk-ssh-ed25519@openssh.com`
and `sk-ecdsa-sha2-nistp256@openssh.com`.

| Action | Description |
|--------|-------------|
| CreateKeyPair | Creates an RSA or ED25519 key pair and returns its private key as PEM or as a PuTTY `.ppk` file, with `key-pair` tags from `TagSpecification` returned in `tagSet`. |
| DescribeKeyPairs | Lists or returns stored key pairs. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteKeyPair | Deletes a key pair from the local EC2 store. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| ImportKeyPair | Imports a public key as a local key pair, with `key-pair` tags from `TagSpecification` returned in `tagSet`. `DryRun=true` is answered with `DryRunOperation` and changes nothing once the tags are valid; as on AWS, base64 material that isn't a key is answered `DryRunOperation`. A request without `PublicKeyMaterial`, or with material that isn't base64, is still refused. |

`CreateKeyPair` creates a 2048-bit RSA key unless `KeyType=ed25519` asks for an ED25519 key, and
returns its private key as PEM unless `KeyFormat=ppk` asks for a PuTTY key file, in the forms AWS
returns: the PKCS#1 `BEGIN RSA PRIVATE KEY` block for an RSA key, OpenSSH's own
`BEGIN OPENSSH PRIVATE KEY` format for an ED25519 key, and for `ppk` PuTTY's version 2 format,
unencrypted, with the key pair's name as its comment. The fingerprint follows the key's type rather
than its format: the SHA-1 of the DER private key for RSA, as colon-separated hex, and the base64
SHA-256 of the public key for ED25519, with the `=` padding that `ssh-keygen -l` leaves off. Any other
`KeyType` or `KeyFormat` is `InvalidParameterValue`, and nothing is created. `DryRun=true` is answered
with `DryRunOperation` before any of these checks, and creates nothing either.

### AMIs

| Action | Description |
|--------|-------------|
| DescribeImages | Returns AMI metadata known to the local EC2 service. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| CreateImage | Captures an instance as a new AMI. Reboots the source unless `NoReboot=true`; a request without a `Name`, or with one another image holds, is refused before the reboot, so the instance keeps running. If another `CreateImage`, `RegisterImage` or `CopyImage` takes the name after that check, `CreateImage` itself still fails with `InvalidAMIName.Duplicate`, after the reboot. Applies `image` and `snapshot` tags from `TagSpecification` to the AMI and its new snapshots. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `InstanceId` and `Name` are given and the tags are valid; as on AWS, the instance isn't looked up first. |
| RegisterImage | Registers an AMI from supplied metadata and block device mappings, with `image` tags from `TagSpecification`. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `Name` is given; as on AWS, nothing else is checked first. |
| CopyImage | Copies an AMI from `SourceRegion` into the request's region as a new AMI the caller owns, applying `image` and `snapshot` tags from `TagSpecification` to the copy and its new snapshots. By default the source's tags are not copied. With `CopyImageTags=true` the copy also gets the caller's tags on the source AMI's own id, without its `aws:` system tags; tags put on a catalog alias such as `ami-amazonlinux2` stay behind. When a `TagSpecification` tag has the same key as a copied one, Floci keeps the `TagSpecification` value, and the copied and specified tags together may not exceed 50 (`TagLimitExceeded`, and nothing is created). `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `Name`, `SourceImageId` and `SourceRegion` are given; as on AWS, the source image isn't looked up first. |
| DeregisterImage | Deregisters an AMI. Its snapshots are kept unless `DeleteAssociatedSnapshots=true`, and a snapshot another AMI still uses is kept either way. |

Every resource EC2 creates is owned by the account the request resolves to, the same account
[STS](sts.md) reports for those credentials, and that account is what `ownerId` and the resource ARN
carry. So `DescribeImages` with `--owners <your account id>` matches the AMIs that account
registered, and `--owners self` resolves to the same account. This is what lets a Terraform
`aws_ami` data source pin `owners` to the account under test instead of the emulator's default
`000000000000`. The `amazon` and `aws-marketplace` aliases still resolve to the AWS-owned accounts
that publish those images.

`DescribeImages` reports where an AMI came from. An AMI made by `CreateImage` reports the instance
it captured as `SourceInstanceId`, and the AMI that instance was launched from, with its region, as
`SourceImageId` and `SourceImageRegion`. An AMI made by `CopyImage` reports the AMI it copied and
that AMI's region, and no instance. Each names its immediate source by AMI ID, even when the
instance was launched, or the copy requested, with a catalog alias such as `ami-amazonlinux2`, and
keeps naming it after the source is deregistered. AMIs made by `RegisterImage`, catalog AMIs and
AMIs saved by an earlier Floci version report none. The `source-image-id`, `source-image-region` and
`source-instance-id` filters match these fields, and `source-image-id` also takes a catalog alias,
as `image-id` does.

### Tags

| Action | Description |
|--------|-------------|
| CreateTags | Adds tags to supported EC2 resources. |
| DeleteTags | Removes tags from supported EC2 resources. |
| DescribeTags | Lists tags stored for EC2 resources. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |

Tags are regional, like the resources they label: `DescribeTags` lists only the tags of resources
in the request's region, and a tag set in one region is not visible from another. Each result
carries the resource's `resourceType` (`image`, `volume`, `snapshot`, `network-acl`,
`vpc-peering-connection` and `spot-instances-request` included). Tags given when a volume or a
VPC peering connection is created are listed like any other tag, and `DescribeVolumes`,
`DescribeSnapshots` and `DescribeSpotInstanceRequests` show later `CreateTags` and `DeleteTags`
changes. Each side of a VPC peering connection sees the tags set in its own account and region.
A resource's tags go with it: deleting a volume, a snapshot or a peering connection, or the
removal of a terminated instance, removes its tags. On upgrade, tags stored by an older Floci
version are moved under their resource's region at startup. Tags on a catalog AMI move to the
default region, and tags on an EKS node instance move to the node's region once the node is
restored; any other tag whose resource no longer exists is dropped.

`CreateTags` and `DeleteTags` require at least one resource id (`MissingParameter`) and reject an
id that is not a known EC2 resource prefix followed by 8 or more hex digits or, for fleets, a UUID
(`InvalidID`). `CreateTags` also
checks each resource exists in the request's region and answers with that type's own error
(`InvalidVpcID.NotFound`, `InvalidInstanceID.NotFound`, ...); a well-formed id of a type Floci does
not model is tagged as given. A resource takes at most 50 user tags (`TagLimitExceeded`; tags with
the `aws:` prefix do not count), keys up to 128 and values up to 256 Unicode characters
(`InvalidParameterValue`). A request that fails changes no resource's tags.

`DescribeTags` takes the `key`, `value`, `resource-id`, `resource-type` and `tag:<key>` filters.
`tag:Owner` with the value `TeamA` is the same as a `key` filter of `Owner` and a `value` filter
of `TeamA`, so it lists that one tag. Filter values take the `*` and `?` wildcards, the values of
one filter are ORed, and separate filters, including two with the same name, are ANDed. An
unknown filter name is ignored. `MaxResults` (5 to 1000, `InvalidMaxResults` otherwise) pages the
result with `NextToken`, which is absent on the last page; the AWS SDK paginators work as is.
Results are ordered by resource id, so pages stay stable while no tags change.

Public tag mutations reject keys beginning with `aws:` regardless of ASCII case.
An empty `DeleteTags` tag list removes user tags and preserves AWS-managed tags.
CloudFormation tag updates and rollbacks likewise leave AWS-managed tags intact.
Instance and security-group templates validate desired tags before changing resource properties
or deleting old tags. Volume and Spot request creation also reject reserved keys before allocation.
Nested launch-template tags follow AWS's case-sensitive check: `aws:` is rejected with
`InvalidTagKey.Malformed`, while `AWS:` and mixed-case prefixes can be stored in template versions.

### Internet Gateways

| Action | Description |
|--------|-------------|
| CreateInternetGateway | Creates an internet gateway. |
| DescribeInternetGateways | Lists or returns stored internet gateways. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteInternetGateway | Deletes an internet gateway. Fails with `DependencyViolation` while the gateway is still attached to a VPC; detach it first. `DryRun=true` is answered with `DryRunOperation` once the id is well formed, before the gateway is looked up, as AWS answers it (measured), so one that doesn't exist or is attached gets it too. |
| AttachInternetGateway | Attaches an internet gateway to a VPC. `DryRun=true` naming well-formed ids is answered with `DryRunOperation` before the gateway and the VPC are looked up, as AWS answers it (measured), so a gateway attached already or a VPC that doesn't exist gets it too. |
| DetachInternetGateway | Detaches an internet gateway from a VPC. |
| CreateEgressOnlyInternetGateway | Creates an egress-only internet gateway attached to an existing VPC (`InvalidVpcID.NotFound` otherwise). Tags are validated before the gateway is created, so a rejected tag leaves nothing behind. A retry with the same `ClientToken` returns the gateway the first call created, unchanged; the same token with a different `VpcId` or different `TagSpecification` tags fails with `IdempotentParameterMismatch`. `DryRun=true` is answered with `DryRunOperation` once the tags are valid, before the VPC is looked up, as AWS answers it: an unknown or empty `VpcId` still gets it, and nothing is created. |
| DescribeEgressOnlyInternetGateways | Lists stored egress-only internet gateways, filtered by ID and by the `egress-only-internet-gateway-id`, `attachment.vpc-id`, `attachment.state` and tag filters. An unknown ID returns an empty set, as AWS does. `MaxResults` (5 to 255) pages the results, ordered by ID, with `NextToken`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteEgressOnlyInternetGateway | Deletes an egress-only internet gateway; an unknown ID fails with `InvalidGatewayID.NotFound`. Routes that targeted it stay in their route tables with state `blackhole`. `DryRun=true` is answered with `DryRunOperation` before the gateway is looked up, as AWS answers it: an unknown one still gets it, and the gateway stays. |

### Route Tables

| Action | Description |
|--------|-------------|
| CreateRouteTable | Creates a route table in a VPC. |
| DescribeRouteTables | Lists or returns stored route tables. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DeleteRouteTable | Deletes a route table from the local EC2 store. |
| AssociateRouteTable | Associates a route table with a subnet. |
| DisassociateRouteTable | Removes a route table association. |
| CreateRoute | Adds a route to a route table. Accepts `InstanceId`, `NetworkInterfaceId`, `VpcPeeringConnectionId` and `TransitGatewayId` as targets (alongside `GatewayId`/`NatGatewayId`/`EgressOnlyInternetGatewayId`) and reports them back on `DescribeRouteTables`, which filters on `route.transit-gateway-id`. A route takes one target: an instance, a network interface, a peering connection, an egress-only internet gateway, a transit gateway, or a target Floci doesn't model (`VpcEndpointId`, `CarrierGatewayId`, `LocalGatewayId`, `CoreNetworkArn`, `OdbNetworkArn`) with another target is refused with `InvalidParameterCombination`, in AWS's wording; `GatewayId` with `NatGatewayId` alone is still accepted, as it was before (AWS refuses it). A transit gateway is accepted only while it has an `available` attachment in the route table's VPC; any other id, unknown, not attached to the VPC or with its attachment deleted, gets `InvalidTransitGatewayID.NotFound`, and a blank one `InvalidTransitGatewayID.Malformed`, as on AWS. A route to a transit gateway is `active` while that attachment is available and a `blackhole` once it is deleted, the route kept. |
| ReplaceRoute | Replaces the target of an existing route, accepting `InstanceId`, `NetworkInterfaceId`, `VpcPeeringConnectionId` and `TransitGatewayId`, the transit gateway checked as `CreateRoute` checks it, after a dry run's `DryRunOperation`. Outside a dry run, a request naming no target, or several (`LocalTarget` and the targets it can't set counted), gets `MissingParameter` or `InvalidParameterCombination` in AWS's wording; a target it can't set (`VpcEndpointId`, `CarrierGatewayId`, `LocalGatewayId`, `CoreNetworkArn`, `OdbNetworkArn`, `EgressOnlyInternetGatewayId`), named alone, gets `UnsupportedOperation`, a dry run included. |
| DeleteRoute | Removes a route from a route table. Refuses the route to the VPC CIDR that `CreateRouteTable` seeds with `InvalidParameterValue`, and reports a destination with no route as `InvalidRoute.NotFound`. `DryRun=true` is answered with `DryRunOperation` once the request names a well-formed table id and one destination, before the table is looked up, as AWS answers it (measured): a route the table doesn't hold, or the local one, gets it too. |

#### Routes inside instances

With `floci.services.ec2.vpc-route-programming` on (`FLOCI_SERVICES_EC2_VPC_ROUTE_PROGRAMMING`, `true` by default), a running instance gets the routes of its subnet's route table (the table associated with the subnet, or the VPC's main table) whose target is an instance (`InstanceId`), a network interface (`NetworkInterfaceId`) or a VPC peering connection (`VpcPeeringConnectionId`, see [Traffic between peered VPCs](#traffic-between-peered-vpcs)), in its network namespace, as an EKS cluster's server container does ([EKS: VPC route table programming](eks.md#vpc-route-table-programming)):

- **When**: at launch, before user data runs; when the instance starts again or reboots; when Floci restarts; when an instance of the VPC, which a route may go through, starts, stops or terminates, or a network interface is attached or detached; when a peering connection a route goes to is accepted or deleted; and whenever `CreateRoute`, `ReplaceRoute`, `DeleteRoute`, `AssociateRouteTable` or `DisassociateRouteTable` changes a table of its VPC. A route the table no longer has is removed.
- **How**: a short-lived container of the network helper image (`floci.network.security-group-enforcement.helper-image`) joins the instance's namespace, or its firewall helper's when security groups are enforced, with `CAP_NET_ADMIN`, and runs `ip route replace <destination> via <target address> proto 252`. Nothing is needed from the instance's image. Floci's routes carry protocol 252, so routes the guest sets itself are left alone.
- **Through a target that can't take the traffic**: a route whose target instance is pending, stopping, stopped or terminated, or whose network interface is detached or gone, is programmed as a blackhole (`ip route replace <destination> blackhole proto 252`), as AWS keeps it: the traffic is dropped, not sent around a stopped firewall or NAT instance by another route. It goes through the instance's address again once it runs.
- **Floci's own addresses**: a route whose destination covers an address the instance reaches Floci at (its metadata endpoint, its AWS endpoint, as the instance resolves their names) or its default gateway, or that is link-local, is never programmed: it would send the instance's metadata and AWS requests, role credentials among them, elsewhere. If one of those names doesn't resolve in the instance, Floci's routes through a gateway are removed and no route is set; its blackholes, which only drop traffic, are kept.
- **Each program reconciles**: it reads the instance's routes as they are then and brings its namespace to them. Instances of a VPC that has had no route to an instance, a network interface or a peering connection since Floci started are left alone.
- **Not programmed**: the default route (`0.0.0.0/0`), which stays the instance's way out through Docker; routes to internet, NAT and egress-only gateways, which Docker's networking already covers; a route whose target is the instance itself; and transit gateways (no transit gateway forwards packets yet) and prefix lists, which are kept as route table data only.

### VPC Peering Connections

| Action | Description |
|--------|-------------|
| CreateVpcPeeringConnection | Creates a peering connection between the local VPC and a peer VPC, in status `pending-acceptance`. `DryRun=true` is answered with `DryRunOperation` before either VPC is looked up, as AWS answers it: an unknown or malformed VPC, the same VPC twice, or an unknown Region still gets it, and nothing is created. |
| AcceptVpcPeeringConnection | Transitions a `pending-acceptance` connection to `active`, and gives it a router ([Traffic between peered VPCs](#traffic-between-peered-vpcs)). `DryRun=true` is answered with `DryRunOperation` once the connection is one the caller could accept, as AWS answers it after refusing an unknown connection, and it stays `pending-acceptance`. |
| DescribeVpcPeeringConnections | Lists or returns stored peering connections. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| ModifyVpcPeeringConnectionOptions | Sets `allow_remote_vpc_dns_resolution` independently per side. `DryRun=true` is answered with `DryRunOperation` before the connection is looked up, as AWS answers it: an unknown or malformed connection still gets it, and nothing changes. |
| DeleteVpcPeeringConnection | Deletes a peering connection from the local EC2 store, and removes its router. `DryRun=true` is answered with `DryRunOperation` once the connection is one the caller sees, as AWS answers it after refusing an unknown connection, and it stays. |

Real AWS never auto-accepts a connection, same-account or not: every `CreateVpcPeeringConnection`
starts `pending-acceptance` and stays there until an explicit `AcceptVpcPeeringConnection`. The
`auto_accept` convenience on Terraform's `aws_vpc_peering_connection` and
`aws_vpc_peering_connection_accepter` resources is implemented by the *provider*, which simply
issues that second call itself — so this emulator does not special-case same-account peers.

A connection is stored keyed by its id alone, not `region::id` like every other EC2 resource here.
It is meaningfully addressable from both the requester's and the accepter's side, which can be a
different region (`peer_region`/`accepter_region`); region-scoped storage would leave the accepter's
`AcceptVpcPeeringConnection`/`DescribeVpcPeeringConnections` calls unable to find a connection
created under the requester's region key. `RejectVpcPeeringConnection` is not implemented — no
Gruntwork VPC-peering example exercises it (they use `auto_accept`, not manual rejection).

The accepter VPC named by `PeerVpcId` may belong to another account or region and not be modelled
in this store at all (a cross-account or "external" peer). Its `cidrBlock` is reported only when
that VPC happens to exist locally; the request still succeeds either way, and no CIDR is fabricated.

A connection's storage entry lives under whichever account's request created it, but lookups
(`AcceptVpcPeeringConnection`, `DescribeVpcPeeringConnections`, `ModifyVpcPeeringConnectionOptions`,
`DeleteVpcPeeringConnection`) resolve it across every account's partition, the same pattern used for
RAM-shared IPAM resources. `AcceptVpcPeeringConnection` additionally enforces that the caller is the
connection's accepter — reporting a connection it cannot see as absent, not as a permission error,
matching how AWS itself responds.

#### Traffic between peered VPCs

With VPC networks (`floci.services.ec2.vpc-networks.enabled`) and `floci.services.ec2.vpc-route-programming` on, an `active` peering connection carries traffic between its two VPCs, across accounts and Regions alike, as every VPC is a network of one Docker daemon:

- **The router**: accepting a connection starts a router for it, a container of the network helper image (`floci.network.security-group-enforcement.helper-image`) with `CAP_NET_ADMIN`, named after the connection and joined to both VPCs' Docker networks, at an address no instance of either VPC is given. Deleting the connection removes it. A restarted Floci adopts the routers of the connections still active, at the same addresses, and removes the others.
- **Routes**: a route to the connection goes, in each instance and EKS cluster container of a subnet whose table has it ([Routes inside instances](#routes-inside-instances)), to the router's address on its VPC's network, through an IP-in-IP device (`flp` and the router's address in hex) that carries the container's own address. The router forwards only from one VPC's tunnel to the other's, and only between the two VPCs' CIDR blocks: no transitive peering, no edge-to-edge routing, and a VPC whose table has no route back gets no reply, as on AWS. Nothing is translated, so each side sees the other's own addresses.
- **Without a router**: while a connection is pending, or once it is deleted, a route to it is a blackhole in an instance, and left out in an EKS cluster container.
- **Why IP-in-IP**: Docker drops a frame bound for a container of another network, even one addressed to the router, and masquerades a VPC's traffic leaving its network, so a plain routed hop would neither arrive nor keep its source. Through the tunnels every packet on a VPC's network is between two addresses of that network, which Docker leaves alone. The Docker host needs the `ipip` kernel module, which Linux loads when the first tunnel is made.
- **Not routed**: a connection whose VPCs' CIDR blocks overlap, or one of whose VPCs has a Docker network with another CIDR block than it declares (another network had it; Floci logs the substitution); a VPC's secondary CIDR blocks; IPv6. Instances under security group enforcement aren't supported yet: their firewall would check the tunnel's packets, which come from the router's address, against their security groups, so their routes to a connection are blackholes, and logged; traffic from the peer VPC toward them is dropped too.
- **Not checked**: the router forwards a packet from the VPC's block whichever subnet sent it, so a guest that sets up its own tunnel to the router reaches the peer without its table's route, as a guest that sets a source address of another instance is not stopped either.

### Network ACLs

| Action | Description |
|--------|-------------|
| CreateNetworkAcl | Creates a network ACL in a VPC, with `network-acl` tags from `TagSpecification`. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `VpcId` is given; as on AWS, the VPC isn't looked up first. |
| DescribeNetworkAcls | Lists or returns stored network ACLs. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DeleteNetworkAcl | Deletes a network ACL from the local EC2 store. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once the network ACL is found, as AWS looks it up first (the default ACL included); AWS refuses an unknown or malformed one as `InvalidNetworkAclId.Malformed`, where Floci keeps `InvalidNetworkAclID.NotFound`. |
| CreateNetworkAclEntry | Adds an entry to a network ACL. The entry keeps whichever of `CidrBlock` or `Ipv6CidrBlock` was supplied, and `DescribeNetworkAcls` returns it under the same name. `IcmpTypeCode` is kept for ICMP (`1`) and ICMPv6 (`58`) entries only. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once the members its model requires are given and its numbers parse; as on AWS, the network ACL isn't looked up and the rule number's range and the CIDR block aren't checked first. |
| ReplaceNetworkAclEntry | Replaces an entry in a network ACL, including its `CidrBlock` or `Ipv6CidrBlock` and, for ICMP and ICMPv6 entries, its `IcmpTypeCode`. `DryRun=true` is answered with `DryRunOperation` and changes nothing, as `CreateNetworkAclEntry`'s. |
| DeleteNetworkAclEntry | Removes an entry from a network ACL. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once the network ACL is found, as AWS looks it up first; AWS refuses an unknown or malformed one as `InvalidNetworkAclId.Malformed`, where Floci keeps `InvalidNetworkAclID.NotFound`. |
| ReplaceNetworkAclAssociation | Replaces the network ACL associated with a subnet. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once both IDs are given; as on AWS, neither is looked up first. |

### Prefix Lists

| Action | Description |
|--------|-------------|
| DescribePrefixLists | Returns prefix lists known to the local EC2 service. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| CreateManagedPrefixList | Creates a customer-managed prefix list with its initial entries. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its required members are given and its numbers parse; as on AWS, the address family and entries aren't checked first. |
| DescribeManagedPrefixLists | Lists customer-managed and AWS-managed prefix lists. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| GetManagedPrefixListEntries | Returns the entries of a prefix list, optionally at an earlier version. `DryRun=true` is answered with `DryRunOperation` once `PrefixListId` is given, before anything is looked up, as AWS answers it. |
| ModifyManagedPrefixList | Adds or removes entries, renames the list, or raises its entry limit. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `PrefixListId` is given and its numbers parse; as on AWS, the prefix list isn't looked up first. |
| DeleteManagedPrefixList | Deletes a customer-managed prefix list. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `PrefixListId` is given; as on AWS, the prefix list isn't looked up first. |

Two AWS-managed prefix lists exist in every region without being created —
`com.amazonaws.<region>.s3` (`pl-63a5400a`) and `com.amazonaws.<region>.dynamodb`
(`pl-02cd2c6b`) — matching the gateway endpoint services on AWS. Every region of the
commercial `aws` partition also has `com.amazonaws.global.cloudfront.origin-facing`
(`pl-3b927c52`), holding the CloudFront origin-facing ranges published in
`ip-ranges.json`; like on AWS, it is absent from the China and GovCloud partitions. These
lists are owned by `AWS`, read-only, and served by both `DescribePrefixLists` and
`DescribeManagedPrefixLists`; modifying or deleting one returns `UnsupportedOperation`.

Additional regional AWS-managed lists can be supplied through
`FLOCI_SERVICES_EC2_MANAGED_PREFIX_LIST_CATALOG_PATH`. Set it to a readable JSON
file inside the Floci container, for example:

```json
{
  "eu-west-1": [{
    "prefixListId": "pl-0123456789abcdef0",
    "prefixListName": "example-managed-service",
    "weight": 6,
    "cidrs": ["192.0.2.0/24"]
  }]
}
```

The file is read once when EC2 starts. Each entry needs a unique ID and name
within its region and at least one IPv4 CIDR. An optional positive `weight` sets
its published rule quota weight; catalogs without it use 1 for compatibility.
The weight is not the CIDR count and is not returned by `DescribeManagedPrefixLists`.
CIDRs are normalized to network
blocks; repeated or equivalent blocks within one list are rejected. Entries
cannot replace the built-in lists. Invalid or unreadable files prevent startup
when EC2 is enabled; disabled EC2 does not read the catalog. Configured lists
have the same AWS ownership, read-only behavior, security-group reference
validation and describe/entry responses as the built-in lists. Both configured
and built-in CIDRs participate in security-group policy evaluation and firewall
rules when enforcement is enabled. They are available across accounts in their
configured region. Leaving the setting unset keeps the built-in catalog.

A customer-managed list may not take a name AWS reserves for its own: `com.amazonaws.`,
`com.amazon.` or `com.aws.`, each including the trailing dot. `CreateManagedPrefixList`
rejects those with `InvalidParameterValue`; a name that merely resembles one, such as
`com.amazonaws-internal`, is allowed.

Entries are versioned. A prefix list starts at version 1, and each `ModifyManagedPrefixList`
that adds or removes entries stores a new version and bumps the counter, so
`GetManagedPrefixListEntries` can serve an earlier `TargetVersion`. Renaming the list or
changing `MaxEntries` does not create a version. Passing `CurrentVersion` makes the
modification conditional: a stale value returns `PrefixListVersionMismatch`. Removals are applied before
additions, so one call can replace an entry's description by removing and re-adding the CIDR.

Creation is synchronous: a new list is returned as `create-complete` rather than passing
through `create-in-progress`, since nothing about it is slow locally.

A security group rule can take a prefix list as its source instead of a CIDR. Pass it as
`IpPermissions.N.PrefixListIds.M.PrefixListId`, optionally with a `Description`; AWS emits one rule
per source, so a permission naming both CIDRs and prefix lists expands to a rule for each. The
resulting rule carries `prefixListId` in place of `cidrIpv4`, and `DescribeSecurityGroups` nests
the reference under the permission as `prefixListIds`. Authorizing against a list that does not
exist returns `InvalidPrefixListID.NotFound`, so a typo cannot leave a rule pointing at nothing.

### Security group rule quota

`AuthorizeSecurityGroupIngress` and `AuthorizeSecurityGroupEgress` enforce the VPC
`L-0EA8095F` quota, default 60. Inbound and outbound rules, and IPv4 and IPv6
sources, have separate counts. A CIDR uses one slot; a security group reference
uses one slot in each address family. A customer-managed prefix list uses its
`MaxEntries`, and an AWS-managed list uses its published weight: S3 and DynamoDB
use 1, and CloudFront origin-facing uses 55. A prefix list reference consumes its
weight in both address family pools. Floci checks the entire request
before storing any of its rules and returns `RulesPerSecurityGroupLimitExceeded`
if either address family would exceed its limit. The default outbound allow-all
rule uses one IPv4 slot.

Increasing a customer-managed list's `MaxEntries` also checks every security group
that references it. The resize leaves the list unchanged if a group would exceed
its rule quota. Remove security group references before deleting a customer-managed
list; otherwise deletion fails with `DependencyViolation`.

Set `FLOCI_SERVICES_SERVICEQUOTAS_RULES_PER_SECURITY_GROUP` to a positive integer
to change the applied limit for both directions. Set
`FLOCI_SERVICES_EC2_ENFORCE_SECURITY_GROUP_RULE_QUOTA=false` to disable admission
checks for local setups that intentionally exceed that limit.

### Transit Gateways

| Action | Description |
|--------|-------------|
| CreateTransitGateway | Creates a transit gateway, applying AWS's option defaults and minting its default route table. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its options parse; as on AWS, their values (an Amazon side ASN out of range) aren't checked first. |
| DescribeTransitGateways | Lists or returns stored transit gateways. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| ModifyTransitGateway | Updates a transit gateway's description, options and CIDR blocks. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayId` is given and its options parse; as on AWS, the gateway isn't looked up first. |
| DeleteTransitGateway | Deletes a transit gateway and the default route table created with it. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |

With VPC route programming on, a transit gateway routes packets between its attached VPCs
([Traffic through a transit gateway](#traffic-through-a-transit-gateway)); otherwise it is metadata
only, and the value is in ids that later resources can reference and describes that round-trip so
plans converge.

DescribeTransitGateways also returns a gateway owned by another account once that account has shared
the gateway ARN through AWS RAM and the caller has accepted the invitation. A pending invitation does
not grant access, and a gateway belonging to an unrelated account stays invisible, with an explicit
id reported as `InvalidTransitGatewayID.NotFound`. Mutations of the gateway itself remain owner-only:
`ModifyTransitGateway`, `DeleteTransitGateway`, gateway route table operations and tagging still
report a shared gateway as not found when the caller does not own it.

Options left out of `CreateTransitGateway` take the same defaults AWS applies — `amazonSideAsn`
64512, `dnsSupport`, `vpnEcmpSupport`, `defaultRouteTableAssociation` and
`defaultRouteTablePropagation` enabled, and `autoAcceptSharedAttachments`,
`securityGroupReferencingSupport` and `multicastSupport` disabled. `transitGatewayCidrBlocks` is
omitted from the response entirely when no blocks are set, rather than sent empty.

Creating a gateway with either default-route-table option enabled also creates the route table
AWS creates, and reports its id as `associationDefaultRouteTableId` and
`propagationDefaultRouteTableId`. Both name the same table. Disabling both leaves the ids absent.
Attachments and further route tables have their own actions, described below.

State is reported settled rather than transitional: AWS returns a new gateway as `pending` and
reaches `available` roughly a minute later, and reports `deleting` before `deleted`. Nothing here
is slow, so callers see `available` and `deleted` immediately. `ModifyTransitGateway` and
`DeleteTransitGateway` echo the gateway without its `tagSet`, matching AWS; `CreateTransitGateway`
and `DescribeTransitGateways` include it.

The transit gateway describe actions, and `SearchTransitGatewayRoutes`, refuse `MaxResults` outside 5 to 1000: above 1000 is
`InvalidParameterValue`, 1 to 4 is `InvalidMaxResults` ("Expecting a value greater than or equal
to 5."), and zero or a negative value is `InvalidParameter`. A filter name the action does not
model is refused with `InvalidParameterValue`. Deleting a gateway again answers it in state
`deleted`, and `DescribeTransitGateways` by id still returns a deleted gateway with that state,
while the unfiltered list no longer carries it. A peering attachment naming a same-account peer
gateway that does not exist is refused, and the requester of a peering cannot accept it.

### Transit Gateway VPC Attachments

| Action | Description |
|--------|-------------|
| CreateTransitGatewayVpcAttachment | Attaches a VPC to a transit gateway through one subnet per availability zone. As on AWS, a missing `SubnetIds`, `TransitGatewayId` or `VpcId` is refused first (`MissingParameter`, naming each, in AWS's words: "The request must include the SubnetIds parameter. ..." for one, "The request must include the following parameters: ..." for several), then a subnet that doesn't exist, a malformed id among them (`InvalidSubnetID.NotFound`), before the gateway and the VPC are looked up. `DryRun=true` is answered with `DryRunOperation` and changes nothing after every check the real call makes, as AWS looks the subnets up before it answers. |
| DescribeTransitGatewayVpcAttachments | Lists or returns VPC attachments with their subnets and options. Filters are `state`, `tag-key`, `tag-value`, `transit-gateway-attachment-id`, `transit-gateway-id` and `vpc-id`; any other filter name is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DescribeTransitGatewayAttachments | Returns the same attachments in the resource-agnostic shape, including the route table association. Filters by `resource-owner-id` and `transit-gateway-owner-id`, so a gateway's owner can find the attachments one account made to it, and by `association.state` and `association.transit-gateway-route-table-id` (an attachment still pending acceptance has no association and matches neither). `association.transit-gateway-policy-table-id` is accepted and matches no attachment, since Floci has no policy tables. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DescribeTransitGatewayConnects | Always returns an empty list, since Connect attachments cannot be created yet; requested ids are still validated. `DryRun=true` is answered with `DryRunOperation` before that validation. |
| ModifyTransitGatewayVpcAttachment | Adds or removes attachment subnets and updates its options. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayAttachmentId` is given; as on AWS, the attachment isn't looked up first. |
| DeleteTransitGatewayVpcAttachment | Deletes a VPC attachment. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayAttachmentId` is given; as on AWS, the attachment isn't looked up first. |
| AcceptTransitGatewayVpcAttachment | The gateway's owner accepts another account's VPC attachment waiting in `pendingAcceptance`; it becomes `available`, takes up the gateway's default association and propagation, and carries traffic. `DryRun=true` is answered with `DryRunOperation` once the id is well formed, before the attachment is looked up, and accepts nothing. |
| RejectTransitGatewayVpcAttachment | The gateway's owner rejects another account's VPC attachment waiting in `pendingAcceptance`; it becomes `rejected` and never carries traffic. `DryRun=true` is answered as for accept. |

An attachment's option defaults are its own rather than the gateway's: `dnsSupport` and
`securityGroupReferencingSupport` enabled, `ipv6Support` and `applianceModeSupport` disabled. Note
that `securityGroupReferencingSupport` is enabled here while a transit gateway defaults it to
disabled.

The attachment is associated with the gateway's default route table only when the gateway carries
`defaultRouteTableAssociation` enabled; a gateway created without it produces an attachment with no
association. That association is reported by `DescribeTransitGatewayAttachments` alone — the
VPC-specific describe does not carry it, and the resource-agnostic one carries neither the subnets
nor the options in exchange.

`CreateTransitGatewayVpcAttachment` also accepts a gateway shared through an accepted AWS RAM
share: the consumer supplies its own VPC and subnets, and the attachment is stored in the consumer's
account. A pending share still reports `InvalidTransitGatewayID.NotFound`. As on AWS, such an
attachment waits in `pendingAcceptance` for the gateway's owner unless the gateway has
`AutoAcceptSharedAttachments` enabled (it defaults to `disable`); an attachment of the owner's own
VPC is `available` at once. A pending attachment has no association or propagation and carries no
traffic: until it is `available` it can't be modified, and the owner can't associate it, propagate it
or route to it (`IncorrectState`). Only the gateway's owner accepts or rejects it, and only while it is pending: anyone else,
the VPC's owner included, gets `InvalidTransitGatewayAttachmentID.NotFound`, and an attachment in any
other state `IncorrectState`. The VPC's owner can delete a pending attachment. A rejected one stays
describable, cannot be modified or deleted, and holds nothing: the VPC can be attached again and the
gateway deleted. AWS stops showing a rejected attachment after 2 hours; Floci keeps it, as it keeps
deleted attachments. The owner sees the attachments other accounts made to its gateways in both
describes, with its own tags rather than theirs, tags them in its own account, and `DeleteTransitGateway` counts attachments
from every account so it cannot delete a gateway that still has a consumer's attachment.

Subnets must belong to the VPC being attached and no two may share an availability zone; one from
another VPC is reported as `InvalidSubnetID.NotFound` rather than as a mismatch. A VPC can be
attached to a given gateway once, so a second attempt returns `DuplicateTransitGatewayAttachment`.
Removing every subnet returns `InsufficientSubnetsException`, and a gateway with a live attachment
cannot be deleted — `IncorrectState`, naming the attachments.

As with the gateway itself, state is reported settled rather than transitional, and the echoes are
trimmed the way AWS trims them: modify omits the `tagSet`, and delete omits both the `tagSet` and
the subnets. `Ipv6Support` is accepted without checking that the subnets carry IPv6 CIDRs, which
real AWS rejects; Floci does not model subnet IPv6 allocation.

### Transit Gateway Peering Attachments

| Action | Description |
|--------|-------------|
| CreateTransitGatewayPeeringAttachment | Requests a peering between a local transit gateway and a peer one, pending acceptance. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its four required members are given and `TransitGatewayId` is well formed; as on AWS, the gateways aren't looked up first. |
| DescribeTransitGatewayPeeringAttachments | Lists or returns peering attachments, from either side's region. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| AcceptTransitGatewayPeeringAttachment | Accepts a pending peering attachment from the accepter's region. `DryRun=true` is answered with `DryRunOperation` before the attachment is looked up, and accepts nothing. |
| DeleteTransitGatewayPeeringAttachment | Deletes a peering attachment from either side. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayAttachmentId` is given; as on AWS, the attachment isn't looked up first. |

The requester's gateway must exist; the peer gateway is recorded as given and not resolved, since
it may belong to an account this emulator cannot see. One attachment id serves both sides, so a
cross-region peering is visible from both regions, and the `transit-gateway-id` filter matches
either side's gateway. Creation reports `pendingAcceptance` (AWS passes through
`initiatingRequest` first), accepting moves it to `available`, and accepting anything but a pending
attachment returns `IncorrectState`. Across accounts, only the peer account can see the attachment
from its side and accept it, and accepting checks that the peer gateway exists in the accepter's
account and region, returning `InvalidTransitGatewayID.NotFound` otherwise. Each account keeps its
own tags on the attachment. A pending peering does not stop the peer gateway's owner deleting it;
that rejects the peering instead. Peering attachments do not yet appear in
`DescribeTransitGatewayAttachments`.

An `available` peering attachment is associated on each side with a route table of that side's
gateway (`AssociateTransitGatewayRouteTable`, from that side's account and region; one table per
side, refused with `Resource.AlreadyAssociated` for a second, and with `IncorrectState` while the
attachment isn't available), and is the target of static routes there (`CreateTransitGatewayRoute`,
`ReplaceTransitGatewayRoute`). Both report resource type `peering` and, as the resource, the other
side's gateway. A request naming a gateway under another account than the gateway's owner isn't
found from that gateway's tables (`InvalidTransitGatewayAttachmentID.NotFound`). Accepting
associates a peering attachment with no table: each side associates it itself (whether AWS
associates it with a default table is unmeasured). Nothing propagates over a peering, so
`EnableTransitGatewayRouteTablePropagation` doesn't find a peering attachment. Deleting it takes
away both sides' associations and turns both sides' routes to it into blackholes, as for a deleted
VPC attachment. How it carries traffic: see [Traffic through a transit
gateway](#traffic-through-a-transit-gateway).

### Transit Gateway Route Tables

| Action | Description |
|--------|-------------|
| CreateTransitGatewayRouteTable | Creates a route table on a transit gateway. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayId` is given and well formed; as on AWS, the gateway isn't looked up first. |
| DescribeTransitGatewayRouteTables | Lists or returns stored transit gateway route tables. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DeleteTransitGatewayRouteTable | Deletes a route table, along with its propagations and static routes. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` is given; as on AWS, the route table isn't looked up first. |
| AssociateTransitGatewayRouteTable | Associates an attachment with a route table: a VPC attachment, or a peering attachment on the table's gateway's side. `DryRun=true` is answered with `DryRunOperation` and associates nothing. |
| DisassociateTransitGatewayRouteTable | Removes an attachment's association. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once both IDs are given; as on AWS, neither is looked up first. |
| GetTransitGatewayRouteTableAssociations | Lists the attachments associated with a route table. `DryRun=true` is answered with `DryRunOperation` once `TransitGatewayRouteTableId` is given, before anything is looked up, as AWS answers it. |
| EnableTransitGatewayRouteTablePropagation | Propagates an attachment's routes into a route table. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` is given; as on AWS, the route table and attachment aren't looked up first. |
| DisableTransitGatewayRouteTablePropagation | Stops an attachment propagating into a route table. `DryRun=true` is answered with `DryRunOperation` and leaves the propagation enabled. |
| GetTransitGatewayRouteTablePropagations | Lists the propagations into a route table. `DryRun=true` is answered with `DryRunOperation` once `TransitGatewayRouteTableId` is given, before anything is looked up, as AWS answers it. |
| CreateTransitGatewayRoute | Adds a static or blackhole route to a route table, to a VPC attachment or a peering attachment of the table's gateway. `DryRun=true` is answered with `DryRunOperation` and writes no route. |
| DeleteTransitGatewayRoute | Removes a static route. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` and `DestinationCidrBlock` are given; as on AWS, neither is checked first. |
| ReplaceTransitGatewayRoute | Points an existing route at a different target, or writes it if absent. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `TransitGatewayRouteTableId` and `DestinationCidrBlock` are given; as on AWS, neither is checked first. |
| SearchTransitGatewayRoutes | Returns a route table's routes, static and propagated, filtered. `MaxResults` outside 5 to 1000 is refused as for the describe actions. `DryRun=true` is answered with `DryRunOperation` once `TransitGatewayRouteTableId` and a filter are given, before anything is looked up, as AWS answers it. |
| ExportTransitGatewayRoutes | Reports the S3 object a route-table export would be written to. `DryRun=true` is answered with `DryRunOperation`. |

A route table asked for by name is never a default one; only the table a gateway mints for itself
carries `defaultAssociationRouteTable` or `defaultPropagationRouteTable`. Deleting a route table is
refused with `IncorrectState` while it is a gateway's default association table, and again while
attachments are still associated with it; the two cases carry different messages. Once it does go,
its propagations and static routes go with it.

An attachment is associated with exactly one route table at a time, so associating a second time
returns `Resource.AlreadyAssociated` rather than moving it — disassociate first. Association is
recorded on the attachment itself, which is why `GetTransitGatewayRouteTableAssociations` reports
the attachment's VPC as the associated resource.

A VPC attachment is propagated into the gateway's default propagation route table on creation when the gateway has `DefaultRouteTablePropagation` enabled, and leaves it when the attachment is deleted.

Propagation is separate: one attachment may propagate into several route tables. Enabling twice
returns `TransitGatewayRouteTablePropagation.Duplicate`. Unlike association, which reports
`associating` and `disassociating`, propagation reports the settled `enabled` or `disabled` at
once — that is what the live API does rather than a shortcut taken here.

`ReplaceTransitGatewayRoute` is an upsert rather than an update: replacing a destination the table
has never held writes it instead of reporting it missing, which is what the live API does. The
target moves as a unit, so a route turned into a blackhole keeps no attachment and one pointed back
at an attachment regains all of its fields.

`SearchTransitGatewayRoutes` serves both kinds of route. Static routes are stored as written; a
blackhole is a static route in the `blackhole` state rather than a type of its own, and carries no
attachment. Propagated routes are derived when searched, from each enabled propagation joined to
the attached VPC's CIDR blocks, so a VPC's CIDRs changing cannot leave a stale route behind. A
route table's own listings drop the route table id that the mutating calls include, matching AWS.

The owner of a gateway shared through AWS RAM sees a consumer's attachment in its own route tables:
the association and propagation its creation made (`GetTransitGatewayRouteTableAssociations`,
`GetTransitGatewayRouteTablePropagations`, and the propagated route in `SearchTransitGatewayRoutes`).
The owner can disassociate, associate, disable or enable them and route to the attachment; the
consumer's account keeps storing the attachment and its propagations. A consumer deleting its
attachment ends its propagations and static routes in the owner's tables too.

Route table ids follow the live API's own inconsistency: an id that does not exist is
`InvalidRouteTableID.NotFound`, while one of the wrong shape is `InvalidRouteTableId.Malformed`.

`ExportTransitGatewayRoutes` validates the route table and requires `S3Bucket`, then returns the `s3://` object key the export would occupy. No object is written and nothing is uploaded — the value is a caller that needs the call to succeed and the key to look right, not a readable export.

#### Traffic through a transit gateway

With `floci.services.ec2.vpc-route-programming` on and VPC networks enabled, a transit gateway with two or more VPC attachments carries traffic between them, the same way a [peering connection](#traffic-between-peered-vpcs) does, and to the VPCs of a gateway it is peered with.

- **The router**: a gateway gets one router, a container of the network helper image named after the gateway and joined to the Docker network of every VPC with an `available` attachment, at an address no instance of that VPC is given. Attaching, detaching, associating, propagating and changing a static route bring it up to date; a gateway left with neither two attachments to route between nor one and a peering has none. A restarted Floci adopts the routers of the gateways still attached, and removes the others.
- **Routes in the VPCs**: a VPC route to the gateway goes, in each instance and EKS cluster container of a subnet whose table has it, to the router's address on that VPC's network, through the same IP-in-IP device a route to a peering connection takes. While the gateway has no available attachment in the VPC the route is a `blackhole`, as `DescribeRouteTables` shows it.
- **Route tables**: what comes out of an attachment's tunnel is routed by the route table it is associated with, and only that one: its static routes, into the named attachment's tunnel or dropped for a blackhole, and the CIDR block of each attachment propagating into it. The longest prefix wins, and a static route beats a propagated one to the same destination. A tunnel reaches its own VPC's CIDR block only, so a static route to an attachment goes into its tunnel for the part of its destination that block covers (unless a more specific route of the table covering the block takes it, as on AWS), and drops the rest (a `0.0.0.0/0` route to an attachment reaches that VPC's block alone; an appliance VPC forwarding on to the internet isn't modelled). An attachment with no association routes nothing. The router forwards from one tunnel to another only, from the sending attachment's block, and translates nothing, so security groups see the sender's own address. A tunnel takes in only the packets that reach the router's address on its own VPC's network (for a peering, on the link), so a workload can't pass its traffic off as another attachment's by addressing it to the router on another network or nesting it in its own tunnel.
- **Across accounts**: a consumer's attachment to a gateway shared through AWS RAM is routed like the owner's own, by the owner's route table it is associated with.
- **Peered gateways**: an `available` [peering attachment](#transit-gateway-peering-attachments) links the two gateways' routers, in any accounts and Regions, through a Docker network of its own (internal to the daemon, on a free `/29` of `169.254.0.0/17`, link-local addresses no VPC can have), which both routers join, the requester's at the block's second address and the accepter's at its third, with an IP-in-IP tunnel between them. A static route to the peering attachment sends into that tunnel, whatever its destination, and what comes out of it on the other side is routed by the route table that side associated the attachment with, into that gateway's VPC attachments only: not on over another peering, nor back (the same on AWS is unmeasured). With no association on a side, nothing arriving there is routed. Nothing propagates over a peering. A gateway with one VPC attachment and a peering gets a router too. Accepting and deleting the attachment, and associating it or routing to it on either side, bring the routers up to date; once it is deleted, its network is removed, and a restarted Floci removes the networks of peering attachments deleted meanwhile.
- **Not modelled**: the Availability Zones of an attachment's subnets (an attachment reaches its whole VPC, whichever subnets it names), appliance mode, Connect, VPN and Direct Connect attachments, and multicast. A VPC route `0.0.0.0/0` to the gateway isn't programmed, as no default route of a VPC is: the default route is a container's way to Floci and the internet, so a VPC that reaches the gateway only through its default route reaches nothing through it; give it a route to each block it reaches. As for peering: an attachment whose VPC's CIDR block overlaps one routed already, or whose VPC has a Docker network with another block than it declares, is left out and logged (the attachments the router routes already keep their place, so a new overlapping one waits; after a restart, those are the ones whose networks the router is on); a VPC's secondary CIDR blocks, IPv6, and instances under security group enforcement aren't routed.

### NAT Gateways

| Action | Description |
|--------|-------------|
| CreateNatGateway | Creates a NAT gateway record. A retry with the same `ClientToken` returns the gateway the first call created, while that gateway exists, and the response echoes the token; the same token with another subnet, Elastic IP, connectivity type, private address, secondary address or `TagSpecification` tag set fails with `IdempotentParameterMismatch` (tags added later with `CreateTags` do not count). Once the gateway is deleted its token can create a new one. `DryRun=true` creates nothing. For a zonal gateway it is answered with `DryRunOperation` once the subnet and every Elastic IP the request names exist, as AWS answers it: an unknown subnet or Elastic IP keeps its error, but the rest of the request is not checked (an Elastic IP on a private gateway, a secondary address count, a private address outside the subnet). For a regional gateway the whole request is checked first, so a parameter it cannot take, such as `SubnetId`, `ConnectivityType=private` or a secondary address count, a zone without an `AllocationId`, and an unknown VPC or Elastic IP keep their error (not measured on AWS); a VPC with no internet gateway or an Elastic IP in use, which make the real call's gateway `failed`, get `DryRunOperation`. |
| DescribeNatGateways | Lists or returns stored NAT gateways. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DeleteNatGateway | Deletes the gateway. `DescribeRouteTables` shows routes to it as `blackhole` until you replace or delete them. Each route keeps its destination and gateway ID. `DryRun=true` is answered with `DryRunOperation` before the gateway is looked up, as AWS answers it: an unknown one still gets it, and the gateway stays. |

Floci also accepts a NAT gateway ID that does not exist in `CreateRoute` and `ReplaceRoute`.
`DescribeRouteTables` reports those routes as `blackhole`, including routes loaded from storage.

A NAT gateway is zonal unless the request says `AvailabilityMode=regional`: it sits in the subnet it was
created in. A regional gateway names a `VpcId` instead of a subnet and serves the whole VPC:

- Without `AvailabilityZoneAddresses` it is automatic (`autoProvisionZones` and `autoScalingIps` are
  `enabled`). It has one Elastic IP of its own in every Availability Zone the VPC has a subnet in, gains
  one with the first subnet of another zone and gives it up with the last. AWS takes up to 60 minutes to
  do so; Floci does it at once. It never adds an address for load. `DescribeAddresses` shows these
  addresses with `serviceManaged` `rnat`, and they go with the gateway.
- With `AvailabilityZoneAddresses` it holds the Elastic IPs listed for each zone and does not follow the
  subnets.
- `routeTableId` is a route table of its own, with a default route to the VPC's internet gateway. Routes
  can be added to it. It cannot be associated with a subnet, `DeleteRouteTable` refuses it with
  `DependencyViolation`, and `DeleteNatGateway` deletes it.
- A VPC with no internet gateway attached gets a gateway in state `failed` with `Gateway.NotAttached`.
- `ConnectivityType=private`, `SubnetId`, `AllocationId`, `PrivateIpAddress` and the secondary address
  parameters fail with `InvalidParameterCombination`.
- An address reports its zone, and no `networkInterfaceId`, `privateIp` or `isPrimary`: the gateway has
  no interface in the VPC.
- The addresses of an existing gateway cannot be changed: `AssociateNatGatewayAddress` and
  `DisassociateNatGatewayAddress` are not implemented, and a stack update that changes
  `AvailabilityZoneAddresses` fails.

`PrivateIpAddress` gives the gateway's interface that address instead of the next free one, on
`CreateNatGateway` and on `AWS::EC2::NatGateway`, and `DescribeNetworkInterfaces` and
`DescribeAddresses` report the same address. It follows the `RunInstances` rules: an address outside
the subnet's CIDR, or one of the five AWS reserves, fails with `InvalidParameterValue`, and one that
an instance, network interface, NAT gateway or interface endpoint already holds fails with
`InvalidIPAddress.InUse`.

Secondary addresses sit on the gateway's one interface and are listed after the primary address in
`natGatewayAddressSet`, with `isPrimary` `false`. On a public gateway each `SecondaryAllocationIds`
Elastic IP is paired with the `SecondaryPrivateIpAddresses` entry at the same position, or with the
next free address, and is held like the primary one: `DescribeAddresses` shows it associated, another
gateway given it is created `failed`, `ReleaseAddress` refuses it, and `DeleteNatGateway` hands it
back. A private gateway takes the listed `SecondaryPrivateIpAddresses` plus
`SecondaryPrivateIpAddressCount` more free addresses. Listed addresses follow the `PrivateIpAddress`
rules. `SecondaryPrivateIpAddressCount` on a public gateway, or a secondary Elastic IP on a private
one, fails with `InvalidParameterCombination`, and a count outside 1 to 31 with
`InvalidParameterValue`. `AssociateNatGatewayAddress`, `DisassociateNatGatewayAddress`,
`AssignPrivateNatGatewayAddress` and `UnassignPrivateNatGatewayAddress` are not implemented. An
`AWS::EC2::NatGateway` whose secondary addresses change is still updated in place, as on AWS: it
keeps its id, a secondary the template still names keeps its address, a dropped Elastic IP is handed
back, and a new address that is already held fails the update and leaves the gateway as it was.

### EC2 Instance Connect Endpoints

| Action | Description |
|--------|-------------|
| CreateInstanceConnectEndpoint | Creates an endpoint in a subnet, `create-complete` at once, with a private address from the subnet. An unspecified `IpAddressType` follows the subnet's address families (both IPv4 and IPv6 is `dualstack`, IPv6 only is `ipv6`, otherwise `ipv4`), as on AWS. |
| DescribeInstanceConnectEndpoints | Lists endpoints; filters `instance-connect-endpoint-id`, `state`, `vpc-id`, `subnet-id`, `tag:<key>`, `tag-key`, `tag-value`. |
| DeleteInstanceConnectEndpoint | Deletes an endpoint and answers with it in `delete-in-progress`. |

A repeated `ClientToken` returns the endpoint the first call created (`IdempotentParameterMismatch` when reused with another subnet, security group set, `IpAddressType`, `PreserveClientIp` or tag set; tags added later with `CreateTags` do not count). While an endpoint exists, `DeleteSubnet` on its subnet and `DeleteVpc` on its VPC fail with `DependencyViolation`, as on AWS. The interface ID in an endpoint's `networkInterfaceIdSet` resolves in `DescribeNetworkInterfaces` while the endpoint exists: a requester-managed `ec2_instance_connect_endpoint` interface carrying the endpoint's private address, subnet, VPC and security groups. An unknown filter name is `InvalidParameterValue` even when no endpoint exists. `DescribeInstanceConnectEndpoints` pages by `MaxResults`/`NextToken` in endpoint ID order (`MaxResults` outside 1-50 is `InvalidMaxResults`), and `publicDnsNames` carries the `ipv4` names, plus `dualstack` names (`<id>-dualstack` and `<id>-fips-dualstack`), as AWS gives the `dualstack` member to `ipv4` endpoints too. AWS publishes no pattern for the dualstack hostname, so that pattern is Floci's own; it stays under `*.localhost.floci.io` so TLS and DNS keep working. The endpoint's tunnel is real: see [EC2 Instance Connect](ec2-instance-connect.md#instance-connect-endpoint-tunnels).

### Capacity Reservations

| Action | Description |
|--------|-------------|
| CreateCapacityReservation | Reserves EC2 instance capacity in a specific Availability Zone. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once its required members are given and its numbers and dates parse; as on AWS, the instance type, count and Availability Zone aren't checked first. |
| DescribeCapacityReservations | Lists or returns stored Capacity Reservations. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| GetCapacityReservationUsage | Returns the state, instance type, total and available capacity, and the owner's current instance count for an unshared reservation. The single owner entry fits on one page. Shared and interruptible reservation usage are outside Floci's current capacity model. |
| ModifyCapacityReservation | Updates `InstanceCount`, `EndDate`, `EndDateType` or `InstanceMatchCriteria` in place. `DryRun=true` is answered with `DryRunOperation` and changes nothing. |
| CancelCapacityReservation | Marks a Capacity Reservation `cancelled` and its available count `0`, matching real AWS's retain-but-cancel behaviour rather than deleting the record. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `CapacityReservationId` is given; as on AWS, the reservation isn't looked up first. |

`InstanceType`, `InstancePlatform` and `InstanceCount` are required, matching the AWS API, and
one of `AvailabilityZone` or `AvailabilityZoneId` must be given; a request missing any of
these is rejected with `MissingParameter`. `InstanceCount` must be greater than `0` on create
and on modify, otherwise `InvalidParameterValue`. A dry run of `CreateCapacityReservation`
checks only that the three are given and that its numbers and dates parse: as on AWS, a missing
Availability Zone or a count of `0` is answered with `DryRunOperation`. `InstanceMatchCriteria` defaults to `open`,
`Tenancy` defaults to `default` and `EndDateType` defaults to `unlimited`. Creation is
synchronous: the reservation comes back `active` on the create response rather than passing
through `payment-pending`/`assessing`. `DescribeCapacityReservations` supports the
`availability-zone`, `end-date-type`, `instance-match-criteria`, `instance-platform`,
`instance-type`, `state` and `tenancy` filters alongside the shared `tag:`, `tag-key` and
`tag-value` filters.
Future-dated requests store a `scheduled` reservation with `StartDate`,
`DeliveryPreference: incremental` and `CommitmentInfo`. `StartDate` must be 5 to 120
days ahead and requires `CommitmentDuration` (1 to 200000000 seconds). Scheduled
capacity cannot satisfy instance launches. The existing capacity reconciliation
activates it when its start time is reached. Repeating a `ClientToken` returns the
same reservation; changed reservation parameters, including creation tags, are rejected.
Creation tags are persisted with the reservation and are not reapplied on replay, so
later `CreateTags` edits survive a retry. Tag order does not change request identity.
Future-dated requests require explicit `InstanceMatchCriteria: targeted`, at least
32 vCPUs in total using the instance-type catalog, and an instance type in the C, G,
I, M, R, T, U or X families. Omitted or `open` matching is rejected before publication.
Activation does not adopt existing running instances; launches must explicitly target
the reservation. Immediate reservations retain their existing open-matching behavior.

Assessment and incremental delivery are modeled synchronously, without AWS capacity
assessment or billing. Cancellation retains Floci's immediate cancellation behavior;
cancellation quotes and charges are not modeled.

On-demand launches consume matching open reservation capacity unless their preference is
`none`. RunInstances also honors an explicit reservation target, including one supplied by
its launch template. `capacity-reservations-only` requires matching reservation capacity and
never falls back to On-Demand capacity when launching or restarting. It can accompany an
explicit reservation target; without one, only matching open reservations are eligible.
A matching targeted reservation with too few available slots returns
`ReservationCapacityExceeded` on launch or restart.
CreateFleet and AutoScaling retain the template's preference and target;
CloudFormation launch templates preserve the same declaration. Creating an open reservation
adopts matching, unassociated running instances with an `open` preference. DescribeInstances
reports the acquired reservation. Stop, termination,
cancellation and expiration release membership; a restart acquires capacity using the
instance's retained launch preference and target. A failed membership write reports an error;
subsequent access reconciles released membership from persisted instance state.

Membership and available counts publish in one atomic storage batch. Older snapshots without
membership remain readable.

`CapacityReservationResourceGroupArn` targets the members of an existing capacity pool
in the caller's account and region. Only members with matching instance type, platform,
Availability Zone and tenancy are eligible. Both open and targeted member reservations
can supply capacity. The default permits On-Demand fallback when the group has no
matching available capacity; `capacity-reservations-only` forbids that fallback at launch
and restart. A group target cannot accompany a reservation ID, `none`, or a Spot request.
DescribeInstances retains the group target separately from the acquired reservation ID.
Running group-targeted instances can acquire newly added matching members or move to
another matching member after cancellation or expiration. Existing membership survives
group deletion until the instance releases its reservation.


Capacity reservation zone IDs must be among those returned by `DescribeAvailabilityZones`.

### Dedicated Hosts

| Action | Description |
|--------|-------------|
| AllocateHosts | Allocates `Quantity` (default `1`) Dedicated Hosts, `available` immediately, with `dedicated-host` tags from `TagSpecification`. |
| DescribeHosts | Lists or returns stored hosts, including the instances placed on each. |
| ModifyHosts | Updates `AutoPlacement`, `HostRecovery`, `HostMaintenance`, `InstanceType` or `InstanceFamily`. |
| ReleaseHosts | Marks hosts `released`; they stay visible in `DescribeHosts`, as on AWS. |

`AvailabilityZone` and exactly one of `InstanceType` or `InstanceFamily` are required.
`AutoPlacement` and `HostRecovery` default to `off` and `HostMaintenance` to `on`.
`DescribeHosts` with an unknown id fails with `InvalidHostID.NotFound`. `ModifyHosts` and
`ReleaseHosts` report each host separately: an unknown or already released host, or a host
still carrying instances on release, goes to `unsuccessful` instead of failing the call.
`RunInstances` accepts `Placement.HostId` and `Placement.Tenancy`; naming a host defaults the
tenancy to `host` and, without a subnet, the zone to the host's. `hostProperties` reports a
fixed socket/core/vCPU shape rather than one derived from the instance family.

### Elastic IPs

| Action | Description |
|--------|-------------|
| AllocateAddress | Allocates an Elastic IP address record. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: it allocates and tags nothing; only a tag specification Floci refuses is refused first. |
| DescribeAddresses | Lists or returns stored Elastic IP address records. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DescribeAddressesAttribute | Returns allocation ID and public IP attributes for Elastic IP addresses. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| AssociateAddress | Associates an Elastic IP address with a resource. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown address or target still gets it, and nothing moves. |
| DisassociateAddress | Removes an Elastic IP address association. `DryRun=true` is answered with `DryRunOperation` and leaves the address associated. |
| ReleaseAddress | Releases an Elastic IP address record. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown address or one in use still gets it, and the address stays. |

`AllocateAddress` and `DescribeAddresses` return `PublicIpv4Pool` and `NetworkBorderGroup`.
Omitted values default to `amazon` and the request Region, including for older persisted
allocations without these fields. Explicit values survive association, disassociation and
restart. `DescribeAddresses` also supports the `network-border-group` filter. These values
are stored as metadata; Floci does not allocate real BYOIP addresses or route by border group.
See [AllocateAddress](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_AllocateAddress.html)
and [Elastic IP allocation](https://docs.aws.amazon.com/vpc/latest/userguide/WorkWithEIPs.html).

`ReleaseAddress` automatically disassociates an instance's Elastic IP only in the default VPC.
In a nondefault VPC it returns `InvalidIPAddress.InUse` without changing the association;
call `DisassociateAddress` first, as specified by the
[EC2 API reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_ReleaseAddress.html).
Associating an Elastic IP with an instance that already has one on the same private address
disassociates the earlier address, which stays allocated, as the
[AssociateAddress reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_AssociateAddress.html)
describes. That is the primary private address unless `PrivateIpAddress` names a secondary
address of the instance's primary interface, so an address on a secondary private address
leaves the primary one, and the instance's public address, in place. For an existing instance,
any other `PrivateIpAddress` fails with `InvalidParameterValue` and changes no association. The
exception is container mode without AWS-faithful private addresses: the instance reports its Docker
bridge address there, so any value means its primary address.

`AssociateAddress` accepts `NetworkInterfaceId` for a detached interface or an instance's
primary interface. A detached interface records the association on its selected private
address; omitting `PrivateIpAddress` selects the primary address. Supplying both
`InstanceId` and `NetworkInterfaceId`, a missing interface, or a private address the
interface does not own fails before changing an existing association. Association to a
nonprimary attached interface or a service-managed interface, including NAT gateway
and VPC endpoint interfaces, is not implemented and returns `Unsupported`.

Deleting an interface, including deletion on instance termination, disassociates its
Elastic IP without releasing the allocation. Concurrent `AssociateAddress` and
`DeleteNetworkInterface` requests cannot leave an association pointing to a deleted
interface. A retained interface keeps its association after termination; release still
follows that interface's VPC rules.

AllocateAddress draws Elastic IPs from `203.0.113.0/24`, a range reserved for documentation that
no host answers on, in every mode, so a client never reaches someone else's host through one. An
allocation never takes an address the account's other Elastic IPs or instances already hold; once
all 254 are taken, AllocateAddress fails with `AddressLimitExceeded`. Elastic IPs allocated by an
earlier Floci version keep their `54.x.x.x` address until released. Associating an Elastic IP with an
instance that has a container re-points it at the address the instance is actually reachable on
(the same value DescribeInstances reports), and so does associating one with a mock instance's
primary private address under `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES=fixed`, where it becomes
the configured address. This is a deliberate deviation from AWS, where an EIP's public IP is fixed
from allocation: without it, `aws_eip.x.public_ip` hands every caller a dead address. The
allocation ID, association ID and domain are unaffected, and disassociating restores the
allocated address.

### Availability Zones & Regions

| Action | Description |
|--------|-------------|
| DescribeAvailabilityZones | Returns the configured local availability zones. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DescribeRegions | Returns the regions known to the local EC2 service, narrowed by `RegionName` and the `endpoint`, `opt-in-status` and `region-name` filters. `DryRun=true` is answered with `DryRunOperation`. |
| DescribeAccountAttributes | Returns local account-level EC2 attributes. `DryRun=true` is answered with `DryRunOperation`. |

The modeled zones are standard Availability Zones. Each reports `NetworkBorderGroup` as its
Region, such as `eu-west-1`. Local Zones and Wavelength Zones are not modeled.

A zone id has AWS's shape, a short region prefix and `-az<n>`: `use1-az1` in `us-east-1`, `apne1-az1`
in `ap-northeast-1`, `usgw1-az1` in `us-gov-west-1`. On AWS the pairing of a zone name with a zone id
differs per account; Floci always pairs zone `a` with `az1`, `b` with `az2`, and so on. Subnets, VPC
flow-log records and EFS mount targets report the same id for the same zone. The ISO and EUSC
regions, for which AWS publishes no zone id, keep the whole region as the prefix
(`us-iso-east-1-az1`).

### Instance Types

| Action | Description |
|--------|-------------|
| DescribeInstanceTypes | Returns instance type metadata known to the local EC2 service, including `burstablePerformanceSupported` for the T families. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| DescribeInstanceTypeOfferings | Returns instance type offerings for the requested location filters. An `instance-type` filter value may hold `*` and `?` wildcards, such as `t3.*`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |

### Launch Templates

| Action | Description |
|--------|-------------|
| CreateLaunchTemplate | Creates a launch template with an initial version. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `LaunchTemplateName` is given and the tags and numbers are valid; as on AWS, the template data and the name aren't checked further first. |
| CreateLaunchTemplateVersion | Creates a new launch template version, optionally from a source version. `DryRun=true` is answered with `DryRunOperation` and changes nothing after every check the real call makes: an unknown template keeps the real call's error, as AWS refuses it on a dry run. |
| DescribeLaunchTemplates | Lists or returns stored launch templates. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DescribeLaunchTemplateVersions | Lists versions stored for a launch template. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| ModifyLaunchTemplate | Updates launch template metadata such as the default version. |
| DeleteLaunchTemplate | Deletes a launch template and its versions. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| DeleteLaunchTemplateVersions | Deletes up to 200 numbered versions by template ID or name, with separate success and error items. The default version is retained, and `DryRun` leaves all versions unchanged. |

Launch templates store versioned launch data. New template versions can be created from an existing source version, and `ModifyLaunchTemplate` updates the default version used by later launches.

With IAM enforcement enabled, `DeleteLaunchTemplate`, `CreateLaunchTemplateVersion`,
`DeleteLaunchTemplateVersions`, and `ModifyLaunchTemplate` resolve a `LaunchTemplateName`
selector in the caller's account and request region before evaluating the template's
ID-based ARN. Exact-resource grants and explicit denies apply to both name and ID selectors.
The request retains that resolved ID, so deleting and recreating a template under the same
name cannot redirect an authorized mutation to the replacement. `CreateLaunchTemplate`
authorizes a new template's ARN and preserves the duplicate-name error for an existing name.

Deleting versions updates `$Latest` to the highest surviving version. New versions receive numbers
above every previously issued version, including deleted versions, and the counter survives restart.

`ModifyLaunchTemplate` honors `DryRun` for requests by template ID or name. A valid
dry run returns `DryRunOperation` with HTTP 412 and leaves the default version,
latest version, and stored launch data unchanged.
Exactly one of `LaunchTemplateId` and `LaunchTemplateName` is required, including
on a dry run; missing or conflicting selectors fail before any state changes.

#### Launch template data members

These members of `RequestLaunchTemplateData` are stored and read back unchanged by
`DescribeLaunchTemplateVersions`:

`ImageId`, `InstanceType`, `KeyName`, `UserData`, `KernelId`, `RamDiskId`, `SecurityGroupIds`,
`IamInstanceProfile`, `BlockDeviceMappings`, `NetworkInterfaces`, `TagSpecifications`,
`MetadataOptions`, `Monitoring`, `Placement`, `CpuOptions`, `CreditSpecification`,
`EnclaveOptions`, `HibernationOptions`, `MaintenanceOptions`, `PrivateDnsNameOptions`,
`CapacityReservationSpecification`, `InstanceMarketOptions`, `InstanceRequirements`,
`EbsOptimized`, `DisableApiTermination`, `DisableApiStop`,
`InstanceInitiatedShutdownBehavior`.

`InstanceRequirements` carries every member of the service model's
`InstanceRequirementsRequest`, including the nested `BaselinePerformanceFactors.Cpu.References`.
Within `NetworkInterfaces`, `ConnectionTrackingSpecification` is stored and read back with all
three of its timeout members.

At launch, `RunInstances` and `CreateFleet` apply the template's `BlockDeviceMappings` under the
request's, a `CreateFleet` override's own, field by field: a request entry for a `DeviceName` the
template maps, spelled `xvdf` or `/dev/xvdf`, changes only the members it sets, and the rest keep
the template's values; devices only one side maps apply as given. A request entry that makes the device something else, an EBS
volume (`Ebs`), an instance store volume (`VirtualName`) or nothing (`NoDevice`), replaces the
template's choice for it, an `Ebs` block still merging member by member into the template's. An
Auto Scaling group launching from a template or a launch configuration gets its mappings the same
way. In CloudFormation, an `AWS::EC2::Instance` launches with its own `BlockDeviceMappings` merged
over those of the launch template it names, and an `AWS::AutoScaling::LaunchConfiguration` stores
its own, while an `AWS::EC2::LaunchTemplate` stores none. A mapping naming a `VolumeType` AWS doesn't know, or one not in
lower case (`GP3A`), fails with `UnknownVolumeType`, though `CreateVolume` takes a type in any case.
`RunInstances` also refuses, with `InvalidParameterCombination`, an io1, io2 or io2a mapping without
`Iops`, and a gp2, st1, sc1, standard or untyped mapping with it, as on AWS (measured with dry-run
launches); gp3 and gp3a take `Iops` or not, and the launch checks no IOPS range. After that, a mapping
with `Throughput` whose type isn't gp3 or gp3a, or that names none, fails with
`InvalidBlockDeviceMapping` ("throughput cannot be specified with the volumeType of device '/dev/sdf'",
naming the device as the mapping writes it), as on AWS (measured). Both checks apply to each device as
the launch makes it, a request entry merged member by member into the template's entry for the same
device, as AWS checks it (measured): an entry changing a template's gp3 device with `Iops` to gp2 is
refused, one changing it to io1 launches with the template's `Iops`, and an entry adding `Throughput`
to a template's gp2 device is refused. `CreateFleet`, Auto Scaling and CloudFormation
(`AWS::EC2::Instance`) launches don't get the `Iops` and `Throughput` checks yet. A mapping with `NoDevice` set creates no device, so it is not checked. Template
versions are not checked when they are stored, so a template with such a mapping is accepted by
`CreateLaunchTemplate` and fails at launch, as on AWS.

The launch's mappings then apply over the AMI's own block device mapping the same way, and the
launch creates one EBS volume for each device left, attached at that device:

- The instance's root device is the AMI's `RootDeviceName`, which the AMI's entry for it may spell
  `xvda` or `/dev/xvda`. An AMI that maps no root device gets an 8 GiB root volume. A launch entry
  for a device the AMI maps applies to it whether it is spelled `xvdf` or `/dev/xvdf`. `NoDevice`
  keeps any other device the AMI maps from being created, and an entry naming a `VirtualName`, an
  instance store volume, takes the device over, so neither leaves an EBS volume there. The root
  is always created: an entry setting either on it leaves the AMI's root as the AMI maps it. An
  AMI entry with no `Ebs` member, such as an instance store volume, creates nothing.
- The catalog's images are rooted at `/dev/xvda`, including some AWS publishes with a
  `/dev/sda1` root, such as Ubuntu and Windows, so on them an entry for `/dev/sda1` adds a data
  volume rather than resizing the root.
- A volume from a snapshot takes the snapshot's size unless its entry names a larger one. A smaller
  size fails with `InvalidBlockDeviceMapping` ("Volume of size 8GB is smaller than snapshot
  'snap-...', expect size>= 16GB"), and a snapshot that does not exist fails with
  `InvalidSnapshot.NotFound`. An entry naming neither a size nor a snapshot gets 8 GiB. A data
  volume made from a snapshot that holds data ([Snapshot data](#snapshot-data)) gets that data before
  its first attach, while the instance starts; one made from a snapshot that holds none, and the
  root, start empty.
- The root takes the AMI root's `VolumeType`, else `gp3`; other devices default to `gp2`, as
  `CreateVolume` does. `Iops` applies only to `gp3`, `gp3a`, `io1`, `io2` and `io2a` volumes and
  `Throughput` only to `gp3` and `gp3a`, the types `CreateVolume` takes them for. A request entry that changes a template device's type keeps the template's `Iops` and
  `Throughput`: a type that takes them gets them (a gp3 device's `Iops` stay on it as io1), one that
  doesn't is refused by `RunInstances` (above), and a launch that doesn't check them drops them. A `gp3` or `gp3a` volume gets AWS's baseline for whichever of the two it leaves out, 3000
  IOPS and 125 MiB/s, and a `gp2` volume its baseline IOPS for its size, as `CreateVolume` and
  `ModifyVolume` give them; an `st1`, `sc1` or `standard` volume reports neither, as on AWS
  (measured). A volume is encrypted when
  its entry or its snapshot says so, or when encryption by default is on.
- `DeleteOnTermination` defaults to `true` for every device a launch creates. When the instance
  terminates, the volumes whose
  attachment says `true` are deleted, the root included, unless another instance still has them
  attached; the rest are detached. That holds as well for an instance that ends `terminated`
  because its container never started: its volumes are settled the next time an EBS volume call
  reads them, `DescribeVolumes` or a call naming one of them. A root kept this way holds no data
  when the instance had a container, whose own file system was the root.
- An entry without a `DeviceName` fails with `InvalidBlockDeviceMapping` ("Missing device name"),
  as do a device name `AttachVolume` would refuse ("Invalid device name ...") and a device the
  request or the template names twice ("/dev/sdh is being assigned to multiple times."), whether or
  not a launch template is used. `CreateFleet` checks the device names before answering `DryRun`.
- Nothing of a refused launch is kept: no instance, volume or network interface. A launch undone
  after its instances exist, an instant `CreateFleet` whose later launch fails or a `RunInstances`
  whose capacity reservation another launch took in the meantime, deletes every volume it created,
  those with `DeleteOnTermination` false included. Auto Scaling and CloudFormation undo instances
  they launched by terminating them, so there the volumes termination keeps stay.

`DescribeInstances` lists every EBS volume attached to the instance in `BlockDeviceMappings`, root
device first: those its launch created and any attached since, each with its own
`DeleteOnTermination`; a terminated instance lists none.

Both blocks are validated by `CreateLaunchTemplate` and `CreateLaunchTemplateVersion` before
anything is stored. An `InstanceRequirements` block must carry `VCpuCount` and `MemoryMiB`, each
with its `Min`, which the service model declares required; a request missing either fails with
`MissingParameter`. A connection tracking timeout outside the range its member documents fails
with `InvalidParameterValue`: `TcpEstablishedTimeout` runs from 60 to 432000 seconds,
`UdpTimeout` from 30 to 60, and `UdpStreamTimeout` from 60 to 180.

Three combinations the service model documents in prose rather than in its constraints are
rejected with `InvalidParameterCombination`:

- `InstanceRequirements` and `InstanceType` together. A launch template selects instance types by
  attribute or by name, not by both.
- `AllowedInstanceTypes` and `ExcludedInstanceTypes` together inside `InstanceRequirements`.
- `SpotMaxPricePercentageOverLowestPrice` and `MaxSpotPriceAsPercentageOfOptimalOnDemandPrice`
  together inside `InstanceRequirements`.

`CreateLaunchTemplateVersion` applies these three to the merged version as well as to the request
it received, because the merged data is what the version stores. A version that names only
`InstanceType` against a source version carrying `InstanceRequirements` is therefore rejected: the
merge inherits the requirements block and cannot express its removal. Omitting `SourceVersion`
starts from empty data and is how a template moves between the two selection modes.

Two behaviours worth calling out, because they are what Terraform reads back:

- **`IamInstanceProfile` keeps the form it was given.** A profile submitted as `Name` reads back as
  `Name`, not rewritten to `Arn`. At launch time, Floci resolves that name against IAM in the
  caller's account and preserves the profile's full path in its ARN. A name missing from that
  account is rejected with `InvalidParameterValue`. This also applies to direct `RunInstances`
  requests and `CreateFleet` launches, so `aws_launch_template.iam_instance_profile.name` converges.
- **`NetworkInterfaces` stays a `NetworkInterfaces` block.** Its `Groups` are not hoisted into
  top-level `SecurityGroupIds`; on AWS the two are mutually exclusive. A launch from the template
  resolves its security groups from whichever of the two is populated. `RunInstances` and
  `CreateFleet` launches take their subnet and `AssociatePublicIpAddress` from the interface at
  device index 0; when that interface names no subnet, `CreateFleet` still uses the first
  interface that does. A `RunInstances` launch whose template interface at device index 0 names
  an existing `NetworkInterfaceId` launches on that interface, in its subnet, as a request
  naming it would. Auto Scaling launches take only its `AssociatePublicIpAddress`, since the
  group's `VPCZoneIdentifier` places them. Network interfaces, on the `RunInstances` request or
  in its launch template, cannot be combined with an instance-level `SubnetId`
  (`InvalidParameterCombination`); place the subnet on the primary network interface instead.

#### Launch template versions

For a specified template, `DescribeLaunchTemplateVersions` returns all stored versions in
ascending numeric order by default. `LaunchTemplateVersion.N` selects explicit version numbers,
`$Latest`, or `$Default`; the legacy `Versions.N` spelling is also accepted. Without an explicit
version list, `MinVersion` is exclusive and `MaxVersion` inclusive. Explicit versions take
precedence over the range. Filtering, pagination, and listing across all templates are unchanged.

`CreateLaunchTemplateVersion` accepts two members outside `LaunchTemplateData` itself:

- **`SourceVersion` controls inheritance, and omitting it means no inheritance.** A request that
  names a source version — including `$Latest` or `$Default` — layers its own fields onto that
  version's data, so only the fields it restates change. A request that omits `SourceVersion`
  entirely does **not** fall back to the latest version: the new version starts from an empty
  `LaunchTemplateData`, populated only by whatever fields the request itself supplies. This matches
  the AWS-documented behavior; it does not merge onto any prior version.
- **`VersionDescription` is stored and read back by `DescribeLaunchTemplateVersions`.** It is a
  version-level field on `LaunchTemplateVersion`, not a member of `RequestLaunchTemplateData` /
  `ResponseLaunchTemplateData`, so it is tracked per version alongside `VersionNumber` and
  `CreateTime` rather than inside the launch template data payload. `CreateLaunchTemplate` accepts
  the same field for the initial version it creates.

Members the service model declares that are accepted and ignored rather than stored:
`LicenseSpecifications`, `ElasticGpuSpecifications`, `ElasticInferenceAccelerators`,
`NetworkPerformanceOptions`, `Operator`, `SecondaryInterfaces` and
`SecurityGroups` (security groups by name, where resolving names to IDs would need lookup machinery,
including ambiguity handling across VPCs, that no other EC2 action here has either; `RunInstances`
itself only accepts `SecurityGroupId`). Within `NetworkInterfaces`, the IPv4/IPv6 address and
prefix lists, `EnaSrdSpecification`, `PrimaryIpv6` and `EnaQueueCount` are likewise ignored.

### IAM Instance Profiles

| Action | Description |
|--------|-------------|
| DescribeIamInstanceProfileAssociations | Lists IAM instance profile associations known to the local EC2 service. |
| AssociateIamInstanceProfile | Attaches a profile, named by `IamInstanceProfile.Arn` or `IamInstanceProfile.Name`, to an instance that has none; a second association answers `IncorrectState`. |
| ReplaceIamInstanceProfileAssociation | Swaps the profile behind an existing association id; an unknown id answers `InvalidAssociationID.NotFound`. |
| DisassociateIamInstanceProfile | Detaches the profile behind an association id. |

Launches and association changes resolve both names and ARNs against IAM in the
caller's account. Unknown profiles and foreign-account ARNs fail with
`InvalidParameterValue` before allocation or association changes. A RunInstances launch
that names both a profile name and an ARN, directly or through its launch template, and a
CreateFleet launch through such a template, fail with `InvalidParameterCombination`;
association replacement uses the ARN when both are provided. Launch templates reject
malformed profile ARNs at creation with `InvalidIamInstanceProfileArn.Malformed` but, as
on AWS, store a name and ARN pair as given; the pair fails when something uses the
template, and Auto Scaling refuses a group over it.
EC2 stores and returns IAM's profile ID, including for launch-template, EC2 Fleet and
Auto Scaling instances. Persisted instances from older versions omit the unknown ID until the
profile is reassociated; looking up the ARN could misidentify a deleted and recreated
profile.

### Network Interfaces

| Action | Description |
|--------|-------------|
| CreateNetworkInterface | Creates a standalone elastic network interface (ENI) in a subnet, unattached. `Ipv6Addresses` names IPv6 addresses inside one of the subnet's IPv6 blocks; `Ipv6AddressCount` draws that many from the subnet. Left out, the subnet's `AssignIpv6AddressOnCreation` gives the interface one address; an explicit `0` overrides it. Create and describe responses also expose the first assigned IPv6 address as `ipv6Address`, omitting it when the interface has none. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown subnet or security group still gets it, and nothing is created or leased; a missing `SubnetId` is refused first. |
| DescribeNetworkInterfaceAttribute | Reads one of `attachment`, `description`, `groupSet`, `sourceDestCheck` or `associatePublicIpAddress` without changing attachments. When `RunInstances` creates a primary interface, it retains the description from the request or the selected launch template. Public IPv4 assignment reflects the primary interface's launch setting, including the subnet default. |
| DescribeNetworkInterfaces | Lists network interfaces, including primary interfaces for EC2 instances and EKS nodes, standalone ENIs created with `CreateNetworkInterface`, and ENIs for interface VPC endpoints. The attachment filters are `attachment.attachment-id`, `attachment.attach-time`, `attachment.delete-on-termination`, `attachment.device-index`, `attachment.instance-id`, `attachment.instance-owner-id`, and `attachment.status`. Each matches the corresponding field in the response. An interface without an attachment cannot match any of these filters. `DryRun=true` is answered with `DryRunOperation` before any id is looked up, so a well-formed id that names nothing still gets it. |
| AttachNetworkInterface | Attaches an available standalone ENI to a running or stopped instance at a device index. An interface a service holds, such as an ECS `awsvpc` task's, is refused; Floci answers with `InvalidNetworkInterface.InUse`, the code it uses for any interface in use (AWS documents the refusal but no error code). `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown instance, an interface in use or a taken index still gets it, and nothing is attached; a missing `NetworkInterfaceId`, `InstanceId` or `DeviceIndex` is refused first. |
| DetachNetworkInterface | Detaches a standalone ENI by attachment ID, returning it to `available`. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown attachment still gets it; a missing `AttachmentId` is refused first. |
| AssignIpv6Addresses | Gives a standalone ENI or an instance's launch-created interface the named IPv6 addresses (`Ipv6Addresses.N`) or a count drawn from its subnet (`Ipv6AddressCount`); one of the two is required. `assignedIpv6Addresses` lists only the addresses the call added. An address outside the subnet's IPv6 blocks answers `InvalidParameterValue`, one another interface holds `InvalidIPAddress.InUse`. Prefix delegation (`Ipv6Prefix`, `Ipv6PrefixCount`) answers `UnsupportedOperation`. |
| UnassignIpv6Addresses | Removes the named IPv6 addresses (`Ipv6Addresses.N`) from an interface; `unassignedIpv6Addresses` lists only the ones it held. `Ipv6Prefix` answers `UnsupportedOperation`. |
| ModifyNetworkInterfaceAttribute | Changes a standalone ENI or an instance's launch-created interface: its security groups (`SecurityGroupId.N`), `Description`, `SourceDestCheck`, or its attachment's `DeleteOnTermination`. On an instance's primary interface the groups and the check are the instance's too. With security-group enforcement on, a group change reaches the interface's firewall before it is stored. The members Floci does not apply (`EnablePrimaryIpv6`, `EnaSrdSpecification`, `ConnectionTrackingSpecification`, `AssociatePublicIpAddress`, `AssociatedSubnetIds`, and the attachment's `DefaultEnaQueueCount` and `EnaQueueCount`) answer `UnsupportedOperation` rather than `true` with nothing changed. |
| DeleteNetworkInterface | Deletes a standalone ENI. Fails while the ENI is still attached, matching AWS. `DryRun=true` is answered with `DryRunOperation` before any resource is looked up, as AWS answers it: an unknown or attached interface still gets it, and the interface stays; a missing `NetworkInterfaceId` is refused first. |
| CreateNetworkInterfacePermission | The interface's owner grants another account `INSTANCE-ATTACH` over it. `EIP-ASSOCIATE` and `AwsService` are `UnsupportedOperation`. |
| DescribeNetworkInterfacePermissions | The permissions granted over the caller's interfaces, by `NetworkInterfacePermissionId.N` and the five `network-interface-permission.*` filters; `MaxResults` 5-255, default 50. |

An interface VPC endpoint has one ENI per selected subnet. `DescribeVpcEndpoints` returns those ENI IDs, and `DescribeNetworkInterfaces` reports `requesterManaged=true` for each one. This command lists interface VPC endpoint ENIs in the current region.

```bash
aws --endpoint-url http://localhost:4566 ec2 describe-network-interfaces \
  --filters Name=requester-managed,Values=true Name=interface-type,Values=vpc_endpoint \
  --query 'NetworkInterfaces[].NetworkInterfaceId'
```

A standalone ENI created via `CreateNetworkInterface` can also be handed to `RunInstances` as an instance's primary interface (`NetworkInterface.1.NetworkInterfaceId` / `NetworkInterface.1.DeviceIndex`) instead of letting the instance create its own implicit one, the pattern Terraform's `aws_instance` resource uses for `network_interface { network_interface_id = ... }`. AWS only allows this for a single instance per launch call; `RunInstances` rejects it otherwise with `InvalidParameterCombination`. An interface a service holds, such as an ECS `awsvpc` task's, is refused too, since AWS does not allow launching with a requester-managed interface; Floci answers with `InvalidNetworkInterface.InUse`, the code it uses for any interface in use (AWS documents no error code for this).

AWS takes one attribute per `ModifyNetworkInterfaceAttribute` call; Floci applies every attribute a call names. A route table's `CreateRoute` with a `NetworkInterfaceId` target is accepted but not recorded, since `Route` does not yet model an ENI target; a subsequent `plan` against such a route may show drift.

#### Network interface permissions

`CreateNetworkInterfacePermission` lets the account that owns an interface grant another account
`INSTANCE-ATTACH` over it, which `DescribeNetworkInterfacePermissions` lists to the owner. Only the
owner can grant: another account's interface is `InvalidNetworkInterfaceID.NotFound`, as it is to
every other action of that account.

Floci accepts any ordinary 12-digit AWS account ID as an `INSTANCE-ATTACH` grantee.
This is a Floci compatibility choice: AWS requires an AWS-authorized grantee account,
so an ordinary account accepted here can be rejected by AWS with `OperationNotPermitted`.

A repeated grant of the same permission to the same account answers the grant already in place.
AWS documents no duplicate error for it; this is Floci's choice. Grants are kept on the interface,
so they go when it is deleted. `DeleteNetworkInterfacePermission` is not served.

#### Interface and VPC endpoint IAM resources

Resource-tag conditions use every concrete EC2 resource ARN's stored tags, including when a request
from another service names an EC2 ARN. The lookup follows the ARN's account and Region; an omitted
account, as on an image ARN, uses the caller's account.
An untagged resource does not inherit another resource's tags. Wildcard resources retain their
existing request context. Generated tag prefixes and per-target checks remain in effect.


With IAM enforcement enabled, the generated request-resource catalog checks interface and VPC
endpoint operations on their resource ARNs. Creating an interface also names its subnet and security
groups; creating an endpoint also names its VPC, subnets, security groups and route tables.
`ModifyVpcEndpoint` includes both added and removed resources. Tag requests recognize the interface
ID prefix supplied by the pinned botocore model. Endpoint, attachment and endpoint-service IDs
without a model-backed prefix remain checked on `*`.

`DetachNetworkInterface` resolves the attachment's instance and interface in the caller's account
and Region, then checks both resources. An attachment that cannot be resolved uses the caller's
`instance/*` and `network-interface/*` resources for authorization before the service reports it
missing. `DescribeNetworkInterfaces` and `DescribeNetworkInterfacePermissions` remain checked on
`*`. These authorization checks do not establish cross-account guest-network attachment support.

### Volumes

| Action | Description |
|--------|-------------|
| CreateVolume | Creates an EBS volume record. A request with neither `Size` nor `SnapshotId` fails with `MissingParameter` ("The request must contain the parameter size/snapshot"), a dry run included, and a zone name the Region can't have with `InvalidZone.NotFound` ("The zone 'us-east-1zz' does not exist."), a dry run included (measured); a negative `Size` fails with `InvalidParameterValue`, then a volume type CreateVolume does not know with `UnknownVolumeType` ("Unsupported volume type 'gp9' for volume creation."; type names match ignoring case, as on AWS), and a size outside the volume type's range with `InvalidParameterValue`: at least 1 GiB for `gp2`, `gp3`, `gp3a` and `standard`, 4 GiB for `io1`, `io2` and `io2a` and 125 GiB for `st1` and `sc1`, and at most 16384 GiB for `gp2`, `io1`, `st1` and `sc1`, 65536 GiB for `gp3`, `gp3a`, `io2` and `io2a` and 1024 GiB for `standard` (`Size=0` without a snapshot included; with one, `0` counts as unset). `Iops` for a type that takes none fails with `InvalidParameterCombination` ("The parameter iops is not supported for gp2 volumes."), as does an `io1`, `io2` or `io2a` volume without it ("The parameter iops must be specified for io1 volumes."), both before the size range; after it, IOPS outside the type's range (100 up to 64000 for `io1`, 256000 for `io2` and `io2a`, 80000 for `gp3` and `gp3a`) or over its IOPS per GiB of the volume's size (50 for `io1`, 1000 for `io2` and `io2a`, 500 for `gp3` and `gp3a`, waived for `gp3` at exactly its 3000 baseline and for `gp3a` from 1000 to 3000) fail with `InvalidParameterValue`, then `Throughput` for a type other than `gp3` and `gp3a` with `InvalidParameterCombination`, and `Throughput` over 2000 MiB/s, or over 0.25 MiB/s per IOPS counting at least 3000 IOPS, with `InvalidParameterValue`. A negative `Iops` or `Throughput` fails as a negative `Size` does, before an unknown type. Each of these was measured by dry run. A `gp3` or `gp3a` volume asking less than 3000 IOPS or 125 MiB/s, or naming neither, is made with 3000 IOPS and 125 MiB/s, as AWS raises rather than refuses them (measured with real calls). A `gp2` volume is made with its baseline as its IOPS, 3 per GiB of its size, at least 100 and at most 16000, as `DescribeVolumes` reports a gp2 volume's baseline. A volume stored before Floci gave its type this baseline gets it when Floci starts. With `SnapshotId`, the volume takes the snapshot's size unless `Size` names a larger one (a smaller `Size` is raised to the snapshot's, as AWS does, rather than refused), the range, and the IOPS and throughput checks, applying to the size the volume gets once the snapshot is found (8 GiB from a snapshot `RegisterImage` recorded without a size), and is encrypted when the snapshot is; `Encrypted=false` for an encrypted snapshot fails with `InvalidParameterCombination` and makes no volume; a dry run of it is answered with `DryRunOperation`, as AWS answers it (measured). A snapshot the Region does not hold fails with `InvalidSnapshot.NotFound` ("Snapshot does not exist"), a dry run included. A volume from a snapshot that holds data is `creating` until the data is copied into it, then `available` ([Snapshot data](#snapshot-data)); a snapshot still `pending`, or in `error`, fails with `IncorrectState`. |
| DescribeVolumes | Lists or returns stored EBS volume records. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. Filters narrow by `volume-id`, `status`, `volume-type`, `availability-zone`, `encrypted`, `snapshot-id`, `size`, `multi-attach-enabled`, the `attachment.*` fields and tags; the other documented names (`create-time`, `attachment.attach-time`, `fast-restored`, `availability-zone-id`, `operator.*`) are accepted but match every volume, and an undocumented name fails with `InvalidParameterValue`. |
| DescribeVolumeStatus | Reports healthy local EBS volumes with passing I/O checks. The `io-performance` check returns `normal` for attached `gp3`, `io1` and `io2` volumes and `not-applicable` otherwise. Supports volume IDs and status filters. Omitting `MaxResults` returns all matches. An explicit page size must be at least 5, is capped at 1,000, and cannot be combined with volume IDs. Events, actions, attachment-level performance and initialization state for volumes created from snapshots are not reported. |
| DeleteVolume | Deletes an EBS volume record. A volume id AWS wouldn't form is refused as malformed (`InvalidParameterValue`), a dry run included. `DryRun=true` is answered with `DryRunOperation` once the volume exists, attached or not, as AWS answers it (measured). |
| ModifyVolume | Modifies size, type, IOPS, throughput, or multi-attach settings of an EBS volume record. The volume it would make is checked as CreateVolume checks a new one, at the target size and type, with CreateVolume's errors: a negative `Iops` or `Throughput`, an unknown type (`UnknownVolumeType`), a smaller size ("New size cannot be smaller than existing size", `Size` 0 included), `Iops` for a type that takes none or none for io1, io2 and io2a, the IOPS range and IOPS per GiB, the size range, and the `Throughput` checks, in that order (IOPS before size, unlike CreateVolume). A volume keeping its type keeps its IOPS and throughput, which are checked at the new size; a volume changing type gets only what the request names (a gp3 or gp3a target gets at least 3000 IOPS and 125 MiB/s, and a gp2 volume its baseline IOPS at its new size, as CreateVolume gives them). Each refusal was measured with real calls; AWS's dry run checks none of them, while Floci's dry run refuses what the real call refuses. |
| DescribeVolumesModifications | Reports the current modification state for EBS volumes, filterable by volume ID and state. |
| AttachVolume | Attaches a volume to an instance at the requested device; returns the attachment in `attaching` state. A volume still `creating` from a snapshot is accepted, a dry run included, as AWS accepts it; Floci answers once the snapshot's data is in the volume, so the instance never sees the device without it. A volume in `error` fails with `IncorrectState`. `DryRun=true` is answered with `DryRunOperation` once the volume and the instance exist, before the volume's and the device's use are checked, as AWS answers it (measured). |
| DetachVolume | Detaches a volume from an instance, optionally forced; returns the attachment in `detaching` state. |

An encrypted volume reports the KMS key it was created with as `kmsKeyId` in `CreateVolume` and `DescribeVolumes`: the `KmsKeyId` of the `CreateVolume` request or of the launch's block device mapping (a launch template's included), or else the region's default EBS key as `GetEbsDefaultKmsKeyId` reported it then (`alias/aws/ebs` until `ModifyEbsDefaultKmsKeyId` sets another). As on AWS, the volume reports the key's ARN however it was named (a key id, key ARN, alias name or alias ARN, the AWS-managed `alias/aws/ebs` included), resolved through Floci's KMS in the volume's account and Region. A key KMS doesn't know is kept as given; AWS fails such a volume later, when the key cannot be used. A volume that is not encrypted has no key. AWS refuses a `KmsKeyId` without `Encrypted=true`, even with encryption by default on; Floci accepts it, and the volume keeps the key only when encryption by default, or for a launch volume an encrypted snapshot, makes it encrypted. A launch volume encrypted only by its snapshot and naming no key gets the region's default key, where AWS keeps the snapshot's: snapshots record no key. Volumes stored before Floci kept keys report none.

When `floci.services.ec2.volume-block-devices` is enabled (the default), attached EBS volumes are backed by real Linux loop devices inside running instance containers and synthesized EKS cluster node containers:
- **Storage mechanism**: Backing sparse raw image files are allocated in Floci storage under `floci-aws-ec2-volumes` (named volume or host path). A privileged helper container (`floci-aws-ec2-volume-helper`, running `floci.services.ec2.volume-helper-image`, default `floci/ec2-volume-helper:local`, which Floci builds itself from `alpine:3.21` with `zstd` added, as it builds its network helper; if that build fails, offline for example, the helper runs `alpine:3.21` alone, with a warning, so volumes work and snapshots hold no data; any other image is used as it is) manages Linux loop devices via `losetup`. Floci creates this helper with Docker's `none` network mode. When Floci finds a helper left by an earlier run on another network mode, it replaces the helper before using it. Normal shutdown removes the helper; the backing files stay in storage. The next volume operation creates a new helper. When EC2 keeps its records in memory (`FLOCI_STORAGE_MODE=memory`, or EC2's own mode), no later start can find the volumes and snapshots again, so the shutdown also deletes the backing files and the snapshots' data of those in its records, but for volumes an instance still running holds. It deletes nothing that it neither has a record of nor wrote itself, such as what an earlier run with persistent records left, and nothing that the records of its [seed files](../configuration/shared-core.md#memory-seed-files) name: those stay for the next run that reads the files, also after a reset, and when such a volume or snapshot is deleted. A reset (`POST /_floci/state/reset`) deletes the backing files and the snapshots' data of the volumes and snapshots in its records the same way, whatever the storage mode, so several Flocis on one Docker host can keep theirs in the same volume. What a run with its records in memory left when it was killed, or under an earlier version of Floci, is in no record, and no Floci deletes it; once no Floci, a stopped one included, keeps volumes or snapshots in the Docker volume `floci-aws-ec2-volumes`, `docker volume rm floci-aws-ec2-volumes` does. Shutting down releases the loop devices of the volumes in its records, except those of volumes attached to an instance whose container is still running, such as an EKS node or cluster container left running with `FLOCI_SERVICES_EKS_KEEP_RUNNING_ON_SHUTDOWN` ([EKS: Clusters survive a restart](eks.md#clusters-survive-a-restart)): a loop device released while the instance has it mounted would go on its next unmount, leaving its device node with nothing behind it, so it stays bound and the restarted Floci reuses it. A container whose state Docker cannot tell counts as running, and a shutdown that could not list the attachments keeps every loop device. A reset releases them too. A loop device detached while it was in use, as an earlier release's shutdown did, is not protected: it is still released on its instance's next unmount, and Floci logs a warning naming the loop device, the volume and the instance when it restores such a device. When upgrading from such a release with instances or EKS clusters kept running, stop them before the upgrade, so their loop devices are released and the new release binds new ones. A volume that loses its device after such an upgrade gets a new loop device when Floci restarts once more.
- **Target device nodes**: Inside target instance containers, the corresponding device node is created at the requested path (for example `/dev/xvdf` or `/dev/sdf`) using `mknod` or a symlink to the loop device, matching the exact size specified during volume creation. Target containers can format filesystems (such as ext4 or xfs), mount them, and persist data across detach and reattach. The data volumes a launch creates from its block device mappings have their device nodes by the time the instance is running, before its UserData runs.
- **Restart reconciliation**: When an instance container stops and starts, or when Floci restarts, attached volume device nodes are automatically restored inside the target container. Backing raw files remain preserved across reboots in persistent storage.
- **Metadata-only tracking**: Disabling `floci.services.ec2.volume-block-devices`, EC2 mock mode, unavailable Docker, or a missing or stopped target container retains metadata-only attachment without failing the API call. Stopped instances have their device nodes restored when started. Once physical attachment is attempted, helper, loop-device, or guest device-creation failures return `InternalError` without recording a successful attachment; partial guest devices and loop devices allocated by the failed attempt are cleaned up on a best-effort basis so attachment can be retried. Reused loop devices are retained on failure. Insufficient privileges can cause these failures. Restart reconciliation logs device-restoration failures and keeps the existing attachment records for a later retry.
- **Platform requirements**: Requires a Linux Docker environment (native Linux Docker daemon, or Colima / Docker Desktop with a Linux virtual machine). The guest opens the device node only from a privileged instance container, which needs `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` with security-group enforcement off; in an unprivileged container the node is created, but Docker's device rules refuse to open it.
- **Unmodeled aspects**: Multi-attach is tracked at metadata level only. Automated filesystem formatting (volumes start unformatted like real EBS block devices) and volume encryption at the block layer are not modeled. Root volume backing is logical (container rootfs); when `DeleteOnTermination` is enabled, termination removes its metadata and tags without invoking a raw block-device helper. Failed-launch rollback also skips that helper when deleting a logical root that termination preserved. Data volumes still use their backing-storage cleanup; `ModifyVolume` updates recorded root volume metadata without modifying container storage, while EBS data volume size increases expand the underlying raw backing file and refresh any attached loop device. Volume type, IOPS, and throughput changes remain recorded metadata without altering device characteristics.

Validation matches AWS behavior:
- Unknown volumes are rejected with `InvalidVolume.NotFound`.
- Decreasing volume size is rejected with `InvalidParameterValue`.
- Unsupported parameters (such as `Throughput` on non-gp3 volumes or `Iops` on non-provisioned IOPS volume types) are rejected with `InvalidParameterCombination`.
- When querying `DescribeVolumesModifications` with an explicit volume ID for an unmodified volume, the request fails with `InvalidVolumeModification.NotFound`. Listing or filtering without explicit IDs returns only modified volumes.

### Snapshots

| Action | Description |
|--------|-------------|
| DescribeSnapshots | Lists or returns stored snapshots, filterable by id and owner. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. A filter name that is not one of AWS's snapshot filters (`tag:<key>`, `tag-key` and `tag-value` included) is `InvalidParameterValue`. |
| CreateSnapshot | Snapshots a volume. The snapshot takes the volume's size and encryption, is owned by the caller and accepts `snapshot` tags from `TagSpecification`. |
| DeleteSnapshot | Deletes a snapshot, its tags and its data. A snapshot a registered AMI still uses fails with `InvalidSnapshot.InUse`. A `pending` snapshot can be deleted. |
| CopySnapshot | Copies a snapshot, with its data, from `SourceRegion` into the request's region as a new snapshot the caller owns. A source still `pending` is accepted, a dry run included, as AWS accepts it: the copy is `pending` until the source's data is in, then gets it, or ends in `error` with the source if the source's copy fails. A source in `error` fails with `IncorrectState`. |

`CreateSnapshot` answers `pending`, as AWS does. A snapshot that holds data stays `pending`, at `0%` progress, until the volume's data is copied, and is then `completed` at `100%` ([Snapshot data](#snapshot-data)); one that holds none is `completed` on the first poll. A copy reports `vol-ffffffff` as its volume, stays encrypted when its source is, and is encrypted when `Encrypted=true` or the destination region's encryption by default says so. The source's tags are not copied. All three actions honor `DryRun`: a request the real call would refuse keeps that error, and one that would succeed returns `DryRunOperation` and changes nothing.

#### Snapshot data

With volume block devices on (see [Volumes](#volumes)), a snapshot keeps a copy of its volume's data, and a volume made from it, by `CreateVolume` or by a launch's block device mapping, starts with that data:

- **Taking a snapshot**: `CreateSnapshot` answers at once and copies the volume's backing file into `snapshots/<snapshot id>.raw.zst` in the same storage in the background, compressed with zstd (level 3, every core), so unused space, all zeros, costs next to nothing. The copy reads the whole volume and is not frozen in time: what an instance writes to the volume while it runs may or may not be in the snapshot, so stop writing, or unmount, first for a consistent one. `CreateSnapshot` pins the volume's file with a hard link before it answers, so deleting the volume afterwards does not take the data away; where the storage allows no hard link, the snapshot is in `error` at once, rather than read later from a file a delete may have taken. A volume in `error` fails with `IncorrectState`; one still `creating` from a snapshot is accepted (a dry run measured on AWS), and its snapshot takes the data of the snapshot it is being made from. A copy that fails leaves the snapshot in `error`, with the reason as its `StateMessage`. A volume never attached since it was created has only zeros, and so has its snapshot.
- **Making a volume from one**: `CreateVolume` answers `creating` and writes the snapshot's data back into the volume's backing file in the background, as a sparse file grown to the volume's size, then reports it `available`; a copy that fails leaves it in `error`, and so does a `ModifyVolume` that grew it while it was `creating` if its file cannot then be grown. The snapshot's file is pinned the same way, so deleting the snapshot afterwards does not affect the volume; where the storage allows no hard link, the file is kept until the copy has read it. A volume a launch makes from a snapshot has the snapshot's file pinned by the launch and gets its data while the instance starts, before its block device is created, or at an `AttachVolume` to another instance if it was detached before then; a `ModifyVolume` that grows it before then grows its file once the data is in. A `CreateVolume` (a dry run included, as measured on AWS) or a launch naming a snapshot still `pending`, or in `error`, fails with `IncorrectState`.
- **Copying and deleting**: `CopySnapshot` gives the copy the same data, as a hard link where the storage allows one, since a snapshot's data never changes; where it allows none it copies the file, and a `DeleteSnapshot` of the source meanwhile does not wait for the copy. `DeleteSnapshot`, and `DeregisterImage` with `DeleteAssociatedSnapshots=true`, delete it. A reset deletes the data of this Floci's own snapshots, as it does its volumes' ([Volumes](#volumes) says what stays), and cuts short the copies started before it: one still queued does not run, and one running records nothing once it ends. A `CopySnapshot` of a completed snapshot that a reset meets after the data is written, but before the copy is recorded, keeps that data, and the next reset deletes it. One still copying its file, where the storage allows no link, is cut short too: the reset removes the helper container the copy runs in, `CopySnapshot` fails with `InternalError`, and what was written is deleted by this reset or the next.
- **Restarts**: a snapshot still `pending` when Floci stops is in `error` after the restart, as the volume may have changed since it was taken. A volume still `creating` starts its copy again, as the snapshot does not change; if Docker does not answer at the restart, the copy fails and the volume is in `error`, while its snapshot keeps the data.
- **Snapshots without data**: a snapshot taken without volume block devices (mock mode, `floci.services.ec2.volume-block-devices` off, Docker unavailable), with a helper image that has no `zstd` (Floci logs a warning once), of an instance's root volume, whose data is the container's own file system, or by `CreateImage`, and every snapshot stored before snapshots held data, holds none: it is `completed` at once, and a volume made from it gets its size and encryption but starts empty. A snapshot that holds data needs `zstd` in the helper to be restored: a volume made from it with a helper image without it ends in `error`.
- **Not modeled**: snapshots are full copies, not incremental ones sharing blocks with the volume's earlier snapshots, and not point-in-time (see above); `CreateImage` takes metadata-only snapshots.

### Flow Logs

| Action | Description |
|--------|-------------|
| CreateFlowLogs | Creates flow logs for the given resources; returns one flow log id per resource. A `vpc-flow-log` `TagSpecification` tags each one, and `DescribeFlowLogs` returns the tags. `DestinationOptions` (`FileFormat`, `HiveCompatiblePartitions`, `PerHourPartition`) are stored and returned by `DescribeFlowLogs`; an `s3` flow log created without them reports `plain-text`, `false`, `false`, and a `cloud-watch-logs` flow log omits the element. A partition flag that is not a boolean is refused. A request naming a VPC, subnet, network interface, transit gateway or transit gateway attachment that does not exist is refused whole (`InvalidVpcId.NotFound`, `InvalidSubnetId.NotFound`, `InvalidNetworkInterfaceId.NotFound`, `InvalidTransitGatewayID.NotFound`, `InvalidTransitGatewayAttachmentID.NotFound`), dry run or not, and nothing is created, as AWS answers it. `DryRun=true` is answered with `DryRunOperation` once the request is one Floci would carry out, and nothing is created. |
| DescribeFlowLogs | Lists stored flow logs, optionally by id, with every filter AWS documents (`deliver-log-status`, `flow-log-id`, `log-destination-type`, `log-group-name`, `resource-id`, `traffic-type`, `tag:<key>`, `tag-key`). An unknown filter is refused with `InvalidParameterValue`. `MaxResults` (1 to 1000) and `NextToken` page the result; without `MaxResults` every match comes in one response, and a token of another listing is refused with `InvalidParameterValue`. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| DeleteFlowLogs | Deletes the named flow logs. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |

For `AWS::EC2::FlowLog`, set `LogGroupName` to the log group name or a `Ref` to
an `AWS::Logs::LogGroup`. You can also set `LogDestination` to the group's ARN.
Floci infers `cloud-watch-logs` for either form. Updating only tags keeps the
same flow log ID. Changing or removing the group requires replacement, which
Floci currently reports as a `ValidationError`.

### Spot Instances

| Action | Description |
|--------|-------------|
| RequestSpotInstances | Requests spot instances from a launch specification; returns the created spot instance requests. |
| DescribeSpotInstanceRequests | Lists spot instance requests, optionally filtered by id. `DryRun=true` is answered with `DryRunOperation` before any ID or filter is checked, as AWS answers it. |
| CancelSpotInstanceRequests | Cancels the named spot instance requests, returning each id with its new state. |
| DescribeSpotPriceHistory | Returns synthetic spot price history for known instance types across modeled availability zones. |

`RequestSpotInstances` preserves the original base64 user data in the Spot request
and launched instance. Binary and gzip payloads remain intact when described or
retrieved through IMDS; script execution uses the same bounded decoder as
`RunInstances`. Invalid base64, oversized payloads and malformed gzip return
`InvalidParameterValue` before launch. Older stored Spot requests without the
original encoding return base64 derived from their saved UTF-8 text.

Spot prices returned by `DescribeSpotPriceHistory` are synthetic and derived deterministically from instance type specifications: `((vcpu * 0.0016) + (memoryGiB * 0.0012)) * (1.0 + (azOffset * 0.03))`, formatted to six decimal places. They bear no relation to real AWS spot prices and are intended for testing cost-aware schedulers rather than spend estimation. Supported filters are `availability-zone`, `availability-zone-id`, `instance-type`, `product-description`, `spot-price`, and `timestamp`. Pagination is supported via `MaxResults` and `NextToken`.

### VPN Gateways

| Action | Description |
|--------|-------------|
| DescribeVpnGateways | Returns an empty gateway set (no stored gateways). |

### Customer Gateways

| Action | Description |
|--------|-------------|
| CreateCustomerGateway | Creates an `ipsec.1` customer gateway, `available` at once, from `IpAddress` (or the deprecated `PublicIp`), `BgpAsn` or `BgpAsnExtended`, `CertificateArn` and `DeviceName`; a `customer-gateway` `TagSpecification` tags it, and one for another resource type is refused with `InvalidParameterValue`. A blank `CertificateArn` is treated as absent. With neither ASN given, `BgpAsn` is 65000. An identical request returns the existing gateway, unless that gateway is deleted. A `BgpAsn` below 1 is refused with `InvalidParameterValue`. |
| DescribeCustomerGateways | Lists the region's customer gateways, deleted ones included, or the named ones, with `certificatePinning` `false`, filtered by `bgp-asn`, `customer-gateway-id`, `ip-address`, `state`, `type`, `tag:<key>` and `tag-key`. |
| DeleteCustomerGateway | Moves a customer gateway to the `deleted` state and removes its tags. Describe still answers it, without tags, and deleting it again succeeds. `CreateTags` on its id answers `InvalidCustomerGatewayID.NotFound`. |

A gateway returns `bgpAsn` or `bgpAsnExtended`, whichever it was created with, never both. VPN
connections are not modelled, so deleting a customer gateway is never refused. AWS drops a deleted
gateway from Describe after a while; Floci keeps it until the emulator is reset.

### Client VPN

| Action | Description |
|--------|-------------|
| CreateClientVpnEndpoint | Creates an endpoint; a `client-vpn-endpoint` `TagSpecification` tags it. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ServerCertificateArn`, `Authentication` and `ConnectionLogOptions.Enabled` are given; as on AWS, the certificate, VPC and client CIDR block aren't checked first. |
| DescribeClientVpnEndpoints | Lists endpoints, or the ones `ClientVpnEndpointId.N` names. `DryRun=true` is answered with `DryRunOperation`. |
| ModifyClientVpnEndpoint | Changes the members the request gives. `DryRun=true` is answered with `DryRunOperation` and changes nothing. |
| DeleteClientVpnEndpoint | Deletes an endpoint with no associated target networks. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| AssociateClientVpnTargetNetwork | Associates a subnet and adds the route to its VPC through it. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ClientVpnEndpointId` is given; as on AWS, the endpoint and subnet aren't looked up first. |
| DescribeClientVpnTargetNetworks | Lists an endpoint's associations. `DryRun=true` is answered with `DryRunOperation`. |
| DisassociateClientVpnTargetNetwork | Removes an association and the routes through its subnet. `DryRun=true` checks the endpoint and the association first, so an unknown one is refused as for the real call, and is otherwise answered with `DryRunOperation` and disassociates nothing. |
| ApplySecurityGroupsToClientVpnTargetNetwork | Sets the security groups the endpoint applies in its VPC. `DryRun=true` is answered with `DryRunOperation` before the endpoint is looked up, and applies nothing. |
| AuthorizeClientVpnIngress | Adds an authorization rule for a network, for one group or all. `DryRun=true` is answered with `DryRunOperation` and adds no rule. |
| DescribeClientVpnAuthorizationRules | Lists an endpoint's authorization rules. `DryRun=true` is answered with `DryRunOperation`. |
| RevokeClientVpnIngress | Removes an authorization rule. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ClientVpnEndpointId` and `TargetNetworkCidr` are given; as on AWS, the rule isn't looked up first. |
| CreateClientVpnRoute | Adds a route through an associated subnet. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `ClientVpnEndpointId` and `DestinationCidrBlock` are given; as on AWS, the endpoint and subnet aren't looked up first. |
| DescribeClientVpnRoutes | Lists an endpoint's routes, the ones associations added included. `DryRun=true` is answered with `DryRunOperation`. |
| DeleteClientVpnRoute | Removes a route the endpoint was given. `DryRun=true` is answered with `DryRunOperation` and deletes nothing. |
| ExportClientVpnClientConfiguration | Returns the OpenVPN client configuration for the endpoint. `DryRun=true` looks the endpoint up first, so an unknown one is refused as for the real call, and is otherwise answered with `DryRunOperation`. |

Client VPN is a configuration registry: no VPN server runs, so clients cannot connect. An endpoint
is `pending-associate` until a subnet is associated, then `available`, and its DNS name is
`*.cvpn-endpoint-<id>.prod.clientvpn.<region>.<dns suffix>`. Defaults are AWS's: `udp` on port 443,
a 24-hour session timeout, the self-service portal disabled, and, for a VPC given without security
groups, the VPC's default security group.

- Associations settle as `associated`, authorization rules and routes as `active`, at once; the
  operation's response carries the transitional status AWS answers with (`associating`,
  `authorizing`, `creating`).
- An association needs a subnet of the endpoint's VPC, one per Availability Zone. It adds a
  `Default Route` to the VPC's CIDR through the subnet (`origin` `associate`, `type` `Nat`), which
  goes with the association. An endpoint created without a VPC takes the first subnet's VPC and its
  default security group.
- An association pins its subnet and VPC, as the network interface AWS places in the subnet does:
  `DeleteSubnet` and `DeleteVpc` answer `DependencyViolation` until it is disassociated.
- An endpoint with associated target networks cannot be deleted (`IncorrectState`).
- Security groups named on create, modify or `ApplySecurityGroupsToClientVpnTargetNetwork` must
  exist (`InvalidGroup.NotFound`) and be in the endpoint's VPC.
- Authorization rules and routes compare networks, not spellings: `10.0.0.9/16` is the same network
  as `10.0.0.0/16`, so it is a duplicate on create and matches on revoke or delete.
- The describe operations take AWS's filters, with `*` and `?` wildcards: `endpoint-id`,
  `transport-protocol`, `tag-key` and `tag:<key>` for endpoints; `association-id`,
  `target-network-id` and `vpc-id` for target networks; `description`, `destination-cidr` and
  `group-id` for authorization rules; `destination-cidr`, `origin` and `target-subnet` for routes.
  Any other filter is `InvalidParameterValue` ("The filter '<name>' is invalid").
- An endpoint with the self-service portal enabled reports `selfServicePortalUrl`,
  `https://self-service.clientvpn.<dns suffix>/endpoints/<id>`.
- The exported configuration names the endpoint's address, port and transport, carries the server
  certificate's chain from ACM as its `<ca>`, and verifies the certificate's domain name, as AWS's
  does. A server certificate ACM does not hold leaves those two parts out.
- An unknown endpoint id is `InvalidClientVpnEndpointId.NotFound` ("Endpoint `<id>` does not
  exist"), and a malformed one `InvalidParameterValue` ("ClientVpnEndpointId you provided is not
  valid").

### EBS Encryption Defaults

| Action | Description |
|--------|-------------|
| EnableEbsEncryptionByDefault | Turns on default encryption for new volumes in the region. |
| DisableEbsEncryptionByDefault | Turns default encryption back off. |
| GetEbsEncryptionByDefault | Reports whether default encryption is on. `DryRun=true` is answered with `DryRunOperation`. |
| ModifyEbsDefaultKmsKeyId | Sets the KMS key an encrypted volume gets when it names none. |
| GetEbsDefaultKmsKeyId | Reports the current default KMS key. `DryRun=true` is answered with `DryRunOperation`. |
| ResetEbsDefaultKmsKeyId | Restores the AWS-managed default key. |

These are account-level settings scoped per region, not per volume, and nothing here encrypts anything — no volume's stored bytes change. LZA's SecurityStack drives them through its `Custom::EnableEbsEncryptionByDefault` Lambda, which calls enable plus `ModifyEbsDefaultKmsKeyId` on create and disable on delete, then reads the state back with the two `Get` calls.

An account that has never set a key reports `alias/aws/ebs`, the AWS-managed EBS key every account starts with, rather than an empty value — the module runner fails hard on a missing `KmsKeyId`, so the fallback is what keeps it running. `ResetEbsDefaultKmsKeyId` returns to that same alias. `ModifyEbsDefaultKmsKeyId` requires `KmsKeyId` and rejects a blank one with `MissingParameter`; the key is stored as given and is not checked against KMS.

### AMI Block Public Access

| Action | Description |
|--------|-------------|
| EnableImageBlockPublicAccess | Sets the region's AMI sharing block to `block-new-sharing`. |
| DisableImageBlockPublicAccess | Returns the region to `unblocked`. |
| GetImageBlockPublicAccessState | Reads the region's current state and manager. |

This is an account-level setting scoped per region. A region that was never configured reports `unblocked`. Enable accepts only `block-new-sharing`; callers use Disable to return to `unblocked`. Get reports `managedBy` as `account` because Floci has no declarative-policy layer.

All three actions support `DryRun`. A successful dry run returns `DryRunOperation` and does not change the stored state. Enable validates `ImageBlockPublicAccessState` before checking `DryRun`, so missing and invalid values keep their normal errors. The state applies immediately, and existing public AMIs remain public.

### Snapshot Block Public Access

| Action | Description |
|--------|-------------|
| EnableSnapshotBlockPublicAccess | Sets the region's snapshot sharing block to `block-all-sharing` or `block-new-sharing`. |
| DisableSnapshotBlockPublicAccess | Returns the region to `unblocked`. |
| GetSnapshotBlockPublicAccessState | Reads the region's current state. |

This is an account-level setting scoped per region, not a resource, so there is no id and nothing to tag. A region that was never configured reads back `unblocked`. `EnableSnapshotBlockPublicAccess` accepts only `block-all-sharing` and `block-new-sharing`, and rejects `unblocked` with `InvalidParameterValue` the way AWS does: disabling goes through `DisableSnapshotBlockPublicAccess`, which returns the resulting `unblocked` rather than the prior state. A missing `State` is rejected with `MissingParameter`.

Only `GetSnapshotBlockPublicAccessState` returns `managedBy`, and it always reports `account` because Floci has no declarative-policy layer that could take the setting over. Nothing here changes snapshot permissions: no snapshot's `createVolumePermission` is rewritten when the block goes on or off.

All three actions honor `DryRun`. A request that would otherwise succeed returns `DryRunOperation` with HTTP 412 and leaves the stored state untouched. `EnableSnapshotBlockPublicAccess` validates `State` first, so an invalid or missing `State` is still rejected on its own error even when `DryRun=true` is set.

### IPAM

| Action | Description |
|--------|-------------|
| EnableIpamOrganizationAdminAccount | Delegates IPAM administration to a member account. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `DelegatedAdminAccountId` is given, as AWS answers it. |
| DisableIpamOrganizationAdminAccount | Removes the IPAM delegated administrator. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `DelegatedAdminAccountId` is given, as AWS answers it. |
| CreateIpam | Creates an IPAM with its default private and public scopes. |
| DescribeIpams | Lists or returns stored IPAMs. |
| ModifyIpam | Updates an IPAM's description, tier, metered account and operating regions. |
| DeleteIpam | Deletes an IPAM and, leniently, the pools that belong to it. |
| CreateIpamPool | Creates a pool under a scope, optionally sourced from a parent pool. An `ipam-pool` `TagSpecification` tags it. |
| DescribeIpamPools | Lists or returns stored pools. |
| ModifyIpamPool | Updates a pool's description, auto-import flag and netmask-length bounds. |
| DeleteIpamPool | Deletes a pool. |
| ProvisionIpamPoolCidr | Provisions a CIDR onto a pool, validated against its source pool. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `IpamPoolId` is given; as on AWS, the pool isn't looked up first. |
| GetIpamPoolCidrs | Returns a pool's provisioned CIDRs. `DryRun=true` is answered with `DryRunOperation` once `IpamPoolId` is given, before anything is looked up, as AWS answers it. |
| AllocateIpamPoolCidr | Allocates a CIDR from a pool, by explicit CIDR or by netmask length. An `ipam-pool-allocation` `TagSpecification` tags the allocation. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `IpamPoolId` is given and `NetmaskLength` parses; as on AWS, the pool isn't looked up first. |
| ReleaseIpamPoolAllocation | Releases an allocation, returning its space to the pool. `DryRun=true` is answered with `DryRunOperation` and changes nothing, once `IpamPoolId`, `Cidr` and `IpamPoolAllocationId` are given; as on AWS, the allocation isn't looked up first. |
| GetIpamPoolAllocations | Returns a pool's live allocations. `DryRun=true` is answered with `DryRunOperation` once `IpamPoolId` is given, before anything is looked up, as AWS answers it. |
| AssociateIpamByoasn | Associates a BYOASN with a CIDR. |
| DisassociateIpamByoasn | Removes a BYOASN association. |
| DescribeIpamByoasn | Lists BYOASN associations in the region. |

This is what LZA needs end to end: the Organization stage delegates the IPAM admin through `Custom::EnableIpamOrganizationAdminAccount`, the Network stages build the IPAM and pool hierarchy through CloudFormation, and the `get-ipam-subnet-cidr` custom-resource Lambda allocates subnet CIDRs from pools at Deploy time.

Allocation is real rather than recorded. `AllocateIpamPoolCidr` by netmask length hands out the first free block that fits, skipping both live allocations and any space already provisioned onward to child pools, and reports `InsufficientCidrBlocks` when nothing fits. An explicit `Cidr` must fall inside a provisioned CIDR and must not overlap an existing allocation. `ProvisionIpamPoolCidr` on a pool with a source pool requires the CIDR to sit inside one of the parent's provisioned CIDRs. Releasing an allocation returns its space, so the next allocation of the same size reuses it.

Pool and allocation tags are kept with the other EC2 tags, in the pool's own region even when an IPAM action is called from another region, so `CreateTags`, `DeleteTags` and `DescribeTags` in the pool's region work on them. `DescribeIpamPools` returns a pool's tags and its `tag:<key>` and `tag-key` filters match them; `AllocateIpamPoolCidr` and `GetIpamPoolAllocations` return an allocation's. Releasing an allocation removes its tags, and deleting a pool, directly or through `DeleteIpam`, removes the pool's tags and those of the allocations it still held. Tags are per account, as for every EC2 resource: the tags another account gives an allocation it makes from a shared pool stay in that account, so the owner's `GetIpamPoolAllocations` does not show them. The allocation records that account as its `resourceOwner`, and releasing the allocation or deleting its pool removes its tags both there and in the pool owner's account.

`CreateIpam`, `CreateIpamPool`, `ProvisionIpamPoolCidr` and `AllocateIpamPoolCidr` honour `ClientToken` — the four IPAM operations that model it. A replay returns what the first call produced rather than creating a second resource: the same pool, the same provisioned CIDR, the same allocation id and CIDR, with pool consumption unchanged. This matters most on `AllocateIpamPoolCidr`, which LZA's `get-ipam-subnet-cidr` Lambda retries; without it each retry would burn another distinct CIDR out of the pool. Parameter differences on a replay are ignored rather than rejected as `IdempotentParameterMismatch`, and the token is not echoed in the response, matching the AWS output shapes. A token is scoped to the account that used it.

Pool lookups deliberately fall back to an id-only scan across accounts, so a RAM-shared pool resolves from a workload account and region. That fallback covers reads and allocation only: `AllocateIpamPoolCidr` from an account that does not own the pool succeeds and writes the allocation back to the owner's partition rather than forking a copy into the caller's. Mutations of the pool itself — `ModifyIpamPool`, `DeleteIpamPool`, `ProvisionIpamPoolCidr` — are owner-only, as are `ModifyIpam` and `DeleteIpam`, and a non-owner gets `InvalidIpamPoolId.NotFound` or `InvalidIpamId.NotFound`, which is what AWS returns for a resource you cannot act on. `ReleaseIpamPoolAllocation` stays on the cross-account path and does not check which account made the allocation.

The delegated administrator is stored organization-wide rather than per account, so every member account reads the same value and delegating a second, different account conflicts with `InvalidParameterValue` no matter which account asks.

Omitting a required identifier is a modeled `MissingParameter` rather than a not-found: this covers `IpamPoolId` on every pool operation, and `IpamScopeId` on `CreateIpamPool`. A `CreateIpamPool` naming a scope no IPAM owns is rejected with `InvalidIpamScopeId.NotFound` instead of storing a pool with a null `ipamId`.

State is reported settled rather than transitional, as elsewhere in this service: IPAMs and pools come back `create-complete` immediately and `delete-complete` on deletion, with no intermediate states. `DeleteIpam` cascades to the IPAM's pools, which real AWS requires `--cascade` to do. BYOASN associations are stored and echoed but nothing validates the ASN or advertises it.

## Configuration

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_EC2_IMDS_PORT` | `9169` | Host port for the IMDS server |
| `FLOCI_SERVICES_EC2_IMDS_HOST` | unset (follows the API) | The one address the IMDS server listens on; unset, the API's host, or every address when that is a wildcard, plus the relay targets (see [IMDS](#instance-metadata-service-imds)). Outside loopback it needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE` |
| `FLOCI_SERVICES_EC2_SSH_PORT_RANGE_START` | `2200` | Start of SSH host port range |
| `FLOCI_SERVICES_EC2_SSH_PORT_RANGE_END` | `2299` | End of SSH host port range |
| `FLOCI_SERVICES_EC2_PUBLISH_SECURITY_GROUP_PORTS` | `true` | Publish security-group TCP ingress ports on the host via socat sidecars |
| `FLOCI_SERVICES_EC2_APP_PORT_RANGE_START` | `30000` | Start of the host-port range for published app ports |
| `FLOCI_SERVICES_EC2_APP_PORT_RANGE_END` | `30999` | End of the host-port range for published app ports |
| `FLOCI_SERVICES_EC2_MAX_PUBLISHED_PORTS_PER_INSTANCE` | `20` | Max published ports per instance; also the widest single-rule span published |
| `FLOCI_SERVICES_EC2_VOLUME_HELPER_IMAGE` | `floci/ec2-volume-helper:local` | Image of the helper container that manages volume devices. Floci builds the default itself; an image without zstd keeps EBS snapshots without data |
| `FLOCI_SERVICES_EC2_SOCAT_IMAGE` | `alpine/socat:1.8.1.3` | Image used for the port-forwarding sidecar |
| `FLOCI_SERVICES_EC2_MOCK` | `false` | Skip Docker; instances jump directly to final state (useful for tests) |
| `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` | `none` | Automatic public IPv4 address of a mock instance: `none`, `documentation` (from `203.0.113.0/24`, which routes nowhere) or `fixed` (see below). Instances with containers always report their reachable address (see [Public IPv4 addresses](#public-ipv4-addresses)) |
| `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS` | `127.0.0.1` | The address every mock instance due one gets when `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` is `fixed`, for example this host's own address; an Elastic IP associated with its primary private address shows it too |
| `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES` | `false` | Run instance containers privileged when security groups are not enforced, and launch images that boot systemd or register a kubelet (see [Instance Execution Model](#instance-execution-model)). Privileged guest code controls the Docker host |
| `FLOCI_SERVICES_EC2_GPU_ENABLED` | `false` | Attach local GPUs to the containers of GPU instance types (see [GPU instance types](#gpu-instance-types)) |
| `FLOCI_SERVICES_EC2_GPU_MODE` | `cdi` | How the GPU request reaches the daemon: `cdi`, `device-ids` or `count` |
| `FLOCI_SERVICES_EC2_GPU_DEVICES` | unset | Comma-separated devices Floci may hand out in `cdi` and `device-ids` modes; unset allows none |
| `FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP` | `false` | Report the CFN/subnet-allocated private IP instead of the container bridge IP; routing and IMDS are unaffected |
| `FLOCI_SERVICES_EC2_CONTAINER_IPS_ROUTABLE` | auto-detect | Whether an instance's container IP is reachable from the machines consuming Floci's API (Terraform, Terratest, your shell). When it is, DescribeInstances and DescribeAddresses report the container IP, so port 22 really is port 22; when it is not, they report `127.0.0.1` and reachability goes through the published high host ports. Detected by a throwaway TCP connect; set explicitly when Floci itself runs as a container |
| `FLOCI_SERVICES_EC2_PUBLIC_IP_FROM_SERVICE_NETWORK` | `false` | When Floci itself runs as a container, report an instance's address on Floci's own Docker network as its public IP, so clients on that network (an orchestrator, a worker running Ansible) reach the guest's real ports, port 22 included |
| `FLOCI_SERVICES_EC2_RECONCILE_CONTAINERS_ON_STARTUP` | `true` | On startup, remove instance containers this Floci left on the daemon whose record did not survive the restart or came back terminated; stopped instances are never swept, nor are those of [another data directory](../configuration/docker.md#several-data-directories-on-one-port) |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED` | `true` | Back each VPC with a real Docker network (see [VPC Docker networks](#vpc-docker-networks)) |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_FALLBACK_POOL` | `10.240.0.0/12` | RFC 1918 pool that substituted CIDRs are drawn from |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_FALLBACK_PREFIX_LENGTH` | `16` | Prefix length of each block handed out of that pool |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_RECONCILE_ON_STARTUP` | `true` | Remove VPC networks left behind by a previous run of this same emulator. Whatever its value, the network a previous run created for a VPC that still exists is kept, and goes when that VPC is deleted. One with an instance of [another data directory](../configuration/docker.md#several-data-directories-on-one-port) is kept too |
| `FLOCI_SERVICES_EC2_VPC_NETWORKS_DRIVER` | `bridge` | Docker network driver used for VPC networks |

## VPC Docker networks

Each VPC is backed by a real Docker network, created lazily when the first instance in that VPC
launches. An instance's reported private IP is then an address its container actually holds, drawn
from the subnet CIDR the caller declared, not a plausible-looking number. Instances in the same
VPC reach each other at those addresses; instances in different VPCs sit on different bridges.

Inside such an instance its own host name, the container's, leads to that private address alone, so a
program that tells its peers the address of its own name (`hostname -i`, Java's
`InetAddress.getLocalHost()`) gives them one they can reach. Docker's hosts file also gives that name
the container's address on the default bridge. A short-lived container of the network helper image
removes that line at launch, before user data runs, and just after each start or reboot, and leaves
every other line as it is. If that fails, the instance runs anyway and Floci logs a warning. Under security-group
enforcement an instance is not on the VPC's Docker network, so there its name still leads to its
Docker address.

`CreateVpc` and `CreateSubnet` record declarations without contacting Docker. CIDR collision
checks and fallback address planning run when a consumer first needs an effective address or
network attachment. This keeps management calls responsive even when the Docker daemon is slow.
For overlapping VPC CIDRs, the first VPC whose addresses are needed keeps the declared range;
later VPCs use the fallback pool. Within one emulator run, allocated addresses remain on the
same effective range.

When Floci runs in Docker, deleting a VPC disconnects Floci's own container before removing
the VPC network. Other endpoints are not forcibly disconnected: removal retries while they
drain, up to five attempts two seconds apart. After successful removal, a new VPC can reuse
the CIDR without colliding with a network left behind by that deletion.

When EC2 is enabled, Floci initializes its service, restores persisted state, and seeds the
configured region's default resources during startup. Other account and region scopes seed on
first access. Docker reconciliation can lengthen startup, and Docker-backed instance launches
still depend on daemon responsiveness.

One network per **VPC**, not per subnet: subnets inside a VPC route to each other in AWS, so a
network per subnet would manufacture a partition AWS does not have. Per-subnet addressing is kept
anyway: the network's IPAM pool is the whole VPC CIDR and each subnet allocates static addresses
out of its own slice of it.

An address a subnet picks on its own is never one that an instance, network interface or NAT
gateway of the account in the subnet already holds. Each account's VPC has a network of its own,
the default VPC included, whose id every account shares: a network for any account but the
default one carries the account in its name. As two accounts' default VPCs declare the same
`172.31.0.0/16`, the second one's network takes a range from `fallback-pool`, as overlapping
CIDRs do.

The declared CIDR is used verbatim whenever it can be. It cannot be when it is absent, malformed,
outside RFC 1918, or already claimed on the Docker daemon, including by another Floci VPC, since
two VPCs may legally declare the same CIDR in AWS but one daemon cannot route two identical
ranges. Only then is an equivalent block taken from `fallback-pool`, and the substitution is
**logged at WARN**: a reported private IP that does not mean what the caller declared is either
true or it is in the log.

Limits worth knowing before reading a passing test as evidence:

- **Security groups and NACLs are not enforced by this.** Within one Docker network every
  container reaches every other on every port.
- **Between-VPC isolation is the daemon's, not Floci's.** It comes from Docker's own
  `DOCKER-ISOLATION-STAGE` rules. OrbStack does not apply them: measured on OrbStack 29.4.0,
  two containers on separate networks reach each other in both directions, `--internal` included.
  On such a host the VPC boundary is an addressing boundary only.
- **On Docker Desktop for macOS and Windows container addresses do not answer from the host.**
  The address is real and reachable container-to-container, but a host-side client cannot dial
  it. This is why SSH keeps its published host port.

Set `FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED=false` to go back to synthesised private addresses
and the shared default bridge. It is also off whenever `mock` is on.

Synthesised addresses come from the subnet's own CIDR block, skipping the first four addresses
and the last one as AWS reserves them, and skipping every address a persisted instance, network
interface or NAT gateway in the subnet still holds, so a restart does not hand one out twice. A
subnet with no free address left fails the request with `InsufficientFreeAddressesInSubnet`.

`RunInstances` with `PrivateIpAddress`, or `NetworkInterface.1.PrivateIpAddress` (the shape
Terraform's `aws_instance` sends for `private_ip` with a `subnet_id`), gives the instance and its
primary network interface that address instead of the next free one. So does the
`NetworkInterface.1.PrivateIpAddresses` entry marked `Primary`, the shape the AWS CLI sends for
`--private-ip-address` together with `--associate-public-ip-address` or the secondary-address
options, and the `PrivateIpAddress` of a launch template's primary interface. Secondary addresses,
from `PrivateIpAddresses` entries not marked `Primary` or from `SecondaryPrivateIpAddressCount`, are
not applied. An address outside the subnet's CIDR, or one of the five AWS reserves, fails with
`InvalidParameterValue`, and one that an instance, network interface, NAT gateway or interface
endpoint already holds fails with `InvalidIPAddress.InUse`. In a Docker-backed default subnet, whose
network every account shares, that includes an address another account's instance, network interface
or NAT gateway holds. As on AWS it applies only to a single instance that creates its own primary
interface: with more than one instance, or with `NetworkInterface.1.NetworkInterfaceId`, the call
fails with `InvalidParameterCombination`, and so does a top-level `PrivateIpAddress` sent with
network interfaces, from the request or the launch template. In a Docker-backed subnet the container
joins the VPC network at that address. In a subnet whose CIDR was substituted the address lies
outside the network's range, so the container cannot hold it, and the instance reports its bridge
address unless `FLOCI_SERVICES_EC2_AWS_FAITHFUL_PRIVATE_IP` is true, as for a synthesised address.

`CreateSubnet` derives `AvailableIpAddressCount` from the IPv4 CIDR, excluding the
five AWS-reserved addresses. `DescribeSubnets` subtracts addresses currently held
by instances, network interfaces, NAT gateways and interface endpoints. ASG
scale-out uses this count when selecting among subnets in the same zone.

## Requirements

EC2 requires the Docker socket to be accessible (same as Lambda, ECS, and other container services):

```yaml
services:
  floci:
    image: floci/floci:latest
    ports:
      - "4566:4566"
      - "9169:9169"   # IMDS — expose if containers need to reach it externally
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

The IMDS port (`9169`) only needs to be published if you are running EC2 containers outside the default Docker bridge network.

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Import an SSH key pair for injection at launch
aws ec2 import-key-pair \
  --key-name my-key \
  --public-key-material fileb://~/.ssh/id_rsa.pub \
  --endpoint-url $AWS_ENDPOINT_URL

# Launch a real Docker container instance with UserData
aws ec2 run-instances \
  --image-id ami-amazonlinux2023 \
  --instance-type t2.micro \
  --min-count 1 \
  --max-count 1 \
  --key-name my-key \
  --user-data '#!/bin/bash
yum install -y nginx
systemctl start nginx' \
  --endpoint-url $AWS_ENDPOINT_URL

# Launch with an IAM instance profile (credentials served via IMDS)
aws ec2 run-instances \
  --image-id ami-amazonlinux2023 \
  --instance-type t2.micro \
  --min-count 1 \
  --max-count 1 \
  --iam-instance-profile Arn=arn:aws:iam::000000000000:instance-profile/my-app-role \
  --endpoint-url $AWS_ENDPOINT_URL

# Describe running instances
aws ec2 describe-instances \
  --filters "Name=instance-state-name,Values=running" \
  --endpoint-url $AWS_ENDPOINT_URL

# Stop and start an instance
aws ec2 stop-instances --instance-ids i-XXXXX --endpoint-url $AWS_ENDPOINT_URL
aws ec2 start-instances --instance-ids i-XXXXX --endpoint-url $AWS_ENDPOINT_URL

# Terminate an instance
aws ec2 terminate-instances --instance-ids i-XXXXX --endpoint-url $AWS_ENDPOINT_URL

# Create a VPC and subnet
aws ec2 create-vpc --cidr-block 10.0.0.0/16 --endpoint-url $AWS_ENDPOINT_URL
aws ec2 create-subnet --vpc-id vpc-XXXXX --cidr-block 10.0.1.0/24 --endpoint-url $AWS_ENDPOINT_URL

# Create and configure a security group
aws ec2 create-security-group \
  --group-name my-sg \
  --description "My security group" \
  --vpc-id vpc-XXXXX \
  --endpoint-url $AWS_ENDPOINT_URL

aws ec2 authorize-security-group-ingress \
  --group-id sg-XXXXX \
  --protocol tcp \
  --port 22 \
  --cidr 0.0.0.0/0 \
  --endpoint-url $AWS_ENDPOINT_URL

# Allocate and associate an Elastic IP
aws ec2 allocate-address --domain vpc --endpoint-url $AWS_ENDPOINT_URL
aws ec2 associate-address \
  --allocation-id eipalloc-XXXXX \
  --instance-id i-XXXXX \
  --endpoint-url $AWS_ENDPOINT_URL
```

## Notes

- `DescribeImages` returns AMIs from the EC2 image catalog, including common AMIs and Floci-native AMI IDs.
- Security group rules are not enforced as a firewall (Docker bridge networking handles routing), but TCP ingress rules opened to a CIDR source are published on the host via socat sidecars so the instance's app is reachable from `localhost` — see [Security Group Port Publishing](#security-group-port-publishing).
- The IMDS server identifies which instance is calling via IMDSv2 tokens (mapped at token issuance time) or by the container's bridge IP for IMDSv1.

### External image catalog

Set `FLOCI_SERVICES_EC2_IMAGE_CATALOG_PATH` (`floci.services.ec2.image-catalog-path`)
to a readable YAML file to replace the bundled image catalog for a Floci process.
The file uses the same schema as `src/main/resources/ec2/image-catalog.yaml` and must
include every image that process should expose. Missing or invalid files fail on first
catalog use; leaving the setting unset preserves the bundled catalog. Containerized
Floci needs the file mounted at the configured container path.

To change or add a few entries without re-copying the whole catalog, set
`FLOCI_SERVICES_EC2_IMAGE_CATALOG_OVERLAY_PATH`
(`floci.services.ec2.image-catalog-overlay-path`) to a YAML file in the same schema.
Each of its entries replaces the entry of the catalog beneath it that has the same
`imageId`, whole, aliases included; an entry whose `imageId` that catalog does not have
is added, and its `defaultDockerImage` becomes the default only when the overlay states
one. The merged catalog is then validated as one, so an overlay entry whose id or alias
another entry already carries fails on first catalog use instead of shadowing it, and an id
repeated within a single file fails the same way rather than letting the merge choose an
entry. The overlay applies whether the catalog beneath it is the bundled one or a file named
by `image-catalog-path`.

For an image whose guest kubelet registers its own EKS Node, set
`kubeletRegistersNode: true` on that image entry. This is explicit image capability
metadata, independent of `guestRuntime`: systemd guests do not necessarily run
kubelet. For example, a locally built worker can use:

```yaml
defaultDockerImage: example/base:1
images:
  - imageId: ami-kubelet-worker
    aliases: [ami-kubelet-alias]
    dockerImage: example/kubelet-worker:1
    name: kubelet-worker
    description: Linux guest with kubelet and cluster bootstrap support
    architecture: arm64
    creationDate: '2026-01-01T00:00:00.000Z'
    guestRuntime: systemd
    kubeletRegistersNode: true
```

With this capability, Floci tracks the instance's cluster join and notifies join
listeners, but does not create a synthetic Kubernetes Node or patch its capacity,
allocatable resources or Ready condition. The same rule applies when joined nodes
are replayed after cluster recreation or process restart. Both the image ID and its
aliases use the capability. Keep the configured catalog available across restarts.
Omitting the field, setting it to `false`, or using an unknown image ID preserves
simulated Node registration. No bundled image opts in automatically.

Each launch reads an image entry's `dockerImage` tag again and starts the instance
from the image it names locally then, pulling it only when it is missing. A worker
image rebuilt and tagged under the same name is what the next instance runs; one
already running keeps the image it started from.

A kubelet needs a privileged instance container, so an image with this capability
launches only with `FLOCI_SERVICES_EC2_ALLOW_PRIVILEGED_INSTANCES=true` (see
[Instance Execution Model](#instance-execution-model)); without it, `RunInstances`
refuses it with `UnsupportedOperation`.

This setting does not install, start or authenticate kubelet, or set up worker
networking. The image and its bootstrap configuration must do that. If kubelet
fails to join, Floci will not synthesize a Ready Node to hide the failure.

### Public IPv4 addresses

Whether an instance has an automatic public IPv4 address is decided by the same rule with and
without containers. Only the address itself depends on the mode. With a container, it is the
container's reachable address: its own IP when Floci's clients can route to it, otherwise
`127.0.0.1` with the DNS name `localhost`. In mock mode there is no container to reach, so
`FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESSES` chooses:

- `none` (the default): no automatic address. DescribeInstances shows no `ipAddress` or `dnsName`
  unless an Elastic IP is associated. The launch still records whether it asked for one, so
  switching the setting takes effect at the instance's next start.
- `documentation`: an address from `203.0.113.0/24`, a range reserved for documentation that no
  host answers on, as Lightsail and EMR use. Instances get addresses distinct from each other and
  from the account's Elastic IPs while any are free (none once all are taken), and a restart gets
  a different one.
- `fixed`: `FLOCI_SERVICES_EC2_MOCK_PUBLIC_ADDRESS` (default `127.0.0.1`, DNS name `localhost`)
  for every instance, so a tool that connects to the public address reaches a host you choose. An
  Elastic IP associated with the primary private address shows that address too.

For an address that reaches the instance itself, run it with a container (`FLOCI_SERVICES_EC2_MOCK`
`false`). Elastic IPs come from `203.0.113.0/24` in both modes (see [Elastic IPs](#elastic-ips)).

- An instance applies `MapPublicIpOnLaunch` unless the primary launch interface explicitly sets
  `AssociatePublicIpAddress`. Direct launches, EC2 Fleet launches and Auto Scaling launch
  templates preserve both `true` and `false` overrides.
- As the
  [InstanceNetworkInterfaceSpecification reference](https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_InstanceNetworkInterfaceSpecification.html)
  specifies, only an interface the launch creates gets an automatic address. An instance launched
  on an existing network interface has none.
- The address appears when the instance reaches `running` and remains stable while it runs. A
  stop or termination releases it, and a restart assigns a new one (the same one again under
  `fixed`); the private address does not change. As the
  [EC2 User Guide](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/using-instance-addressing.html#concepts-public-addresses)
  describes, a released address is not replaced while a second network interface is attached.
- An Elastic IP associated with the instance's primary private address takes the place of the
  automatic address and is kept across a stop. Disassociating it from a running instance assigns
  a new automatic address when the rule above allows one.
- An Elastic IP that a retained interface carries becomes the public address of the next instance
  launched on that interface, although DescribeAddresses does not report that instance as its
  `InstanceId`.

Under `none` the rule still runs, but a mock instance has only the Elastic IP, if any, to show.
Otherwise a mock instance's address appears whether DescribeInstances or DescribeInstanceStatus
observes the launch first. A terminated mock instance has no public address, and stopping it does not bring it
back.

### IPv6 launch metadata and interface creation

An implicit primary interface launched into a subnet with `AssignIpv6AddressOnCreation` and an associated IPv6 block receives one address through the shared collision-aware allocator. `DescribeInstances` and IMDS report the primary address and per-interface IPv6 addresses, subnet blocks and VPC blocks. These metadata changes do not enable guest IPv6 routing.

`CreateNetworkInterface` rejects `Ipv6AddressCount` combined with explicit IPv6 addresses or prefixes. `DescribeNetworkInterfaces` supports the `ipv6-addresses.ipv6-address` filter. Attached and supplied primary interfaces retain their subnet and VPC IPv6 metadata.
