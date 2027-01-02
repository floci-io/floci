# Elastic Load Balancing v2

**Protocol:** Query (XML) — `POST http://localhost:4566/` with `Action=` parameter

Floci supports Application Load Balancers (ALB) and Network Load Balancers (NLB) through the ELBv2 management API. The control plane is AWS SDK / CLI / Terraform compatible. HTTP, HTTPS, and TCP listeners can forward to registered instance and IP targets using the target's reachable local address.

> Classic (v1) Elastic Load Balancing is a **different API** served from the same endpoint host —
> see [ELB Classic (v1)](elb-classic.md). Requests are routed by their `Version` parameter:
> `2015-12-01` here, `2012-06-01` there.

## Supported Actions

### Load Balancers

| Action | Description |
|--------|-------------|
| CreateLoadBalancer | Creates an ALB or NLB in active state with persisted attributes and tags. |
| DescribeLoadBalancers | Lists or returns stored load balancers. |
| DeleteLoadBalancer | Deletes a load balancer and stops its listener sockets. |
| ModifyLoadBalancerAttributes | Updates persisted load balancer attributes. |
| DescribeLoadBalancerAttributes | Returns attributes stored for a load balancer. |
| DescribeCapacityReservation | Returns the stored capacity reservation fields for a load balancer. |
| SetSecurityGroups | Replaces the security groups associated with a load balancer. |
| SetSubnets | Replaces the subnets associated with a load balancer. |
| SetIpAddressType | Updates the IP address type stored for a load balancer. |

### Target Groups

| Action | Description |
|--------|-------------|
| CreateTargetGroup | Creates a target group with protocol, port, health check, and target-type settings. |
| DescribeTargetGroups | Lists or returns stored target groups. |
| ModifyTargetGroup | Updates mutable target group settings. |
| DeleteTargetGroup | Deletes an unused target group. |
| ModifyTargetGroupAttributes | Updates persisted target group attributes. |
| DescribeTargetGroupAttributes | Returns attributes stored for a target group. |

### Targets

| Action | Description |
|--------|-------------|
| RegisterTargets | Registers targets with a target group. |
| DeregisterTargets | Deregisters targets from a target group; each drains for the group's deregistration delay first. |
| DescribeTargetHealth | Returns target health records maintained by Floci. |

### Listeners

HTTPS listeners require a default certificate. Supply one when creating a listener or changing an HTTP listener to HTTPS; an omitted certificate list on an existing HTTPS listener keeps its default.

Listener responses carry the listener's default certificate in `Certificates`, and omit the
member when the listener has none. The certificate list `AddListenerCertificates` builds is
read through `DescribeListenerCertificates` rather than through a listener response, as the
reference describes.

Creating an HTTPS or TLS listener without `SslPolicy` selects `ELBSecurityPolicy-2016-08`,
matching AWS's default for API, CLI and CloudFormation creation. An explicit policy
is preserved, and omitting the policy on subsequent modifications retains its current
value. These policies remain present in create, describe and modify responses;
listeners with no policy, such as HTTP listeners, omit `SslPolicy`.

Changing HTTPS to HTTP or TLS to TCP removes the SSL policy and certificate configuration.
Changing HTTP to HTTPS or TCP to TLS requires an explicit SSL policy and default certificate;
missing either rejects the modification without changing the listener. Changing other
properties without changing protocol retains the existing security settings.

Gateway Load Balancer listeners require omitted `Port` and `Protocol` fields on both create and modify requests. Their portless control-plane configuration does not provide GENEVE packet forwarding.

| Action | Description |
|--------|-------------|
| CreateListener | Creates a listener and its non-deletable default rule. |
| DescribeListeners | Lists or returns stored listeners. |
| ModifyListener | Updates a listener's configuration and default actions. |
| ModifyListenerAttributes | Updates persisted listener attributes. |
| DescribeListenerAttributes | Returns attributes stored for a listener. |
| DeleteListener | Deletes a listener and stops its socket. |
| AddListenerCertificates | Adds certificates to a listener. |
| RemoveListenerCertificates | Removes certificates from a listener. |
| DescribeListenerCertificates | Lists certificates associated with a listener. |

### Rules

| Action | Description |
|--------|-------------|
| CreateRule | Creates a non-default listener rule with conditions, actions, and priority. |
| DescribeRules | Lists or returns listener rules. |
| ModifyRule | Updates a listener rule's conditions and actions. |
| DeleteRule | Deletes a non-default listener rule. |
| SetRulePriorities | Atomically updates rule priorities after validating uniqueness. |

### Tags

| Action | Description |
|--------|-------------|
| AddTags | Adds tags to supported ELBv2 resources. |
| RemoveTags | Removes tags from supported ELBv2 resources. |
| DescribeTags | Returns tags for supported ELBv2 resources. |

### Metadata

| Action | Description |
|--------|-------------|
| DescribeSSLPolicies | Returns Floci's pre-seeded standard SSL policy list. |
| DescribeAccountLimits | Returns standard default ELBv2 account limits. |

## Behavior Notes

- `DescribeLoadBalancers`, `DescribeTargetGroups`, `DescribeListeners` and `DescribeRules` split
  results by `PageSize` (1 to 400) and resume from `Marker`, answering a `NextMarker` while more
  remain. Without `PageSize` they return every match. `DescribeAccountLimits` and
  `DescribeListenerCertificates` return their complete results without a `NextMarker`.
- HTTP and HTTPS target groups use their configured protocol for both application requests
  and WebSocket upgrades. An HTTPS target requires a TLS handshake; a failed handshake
  never falls back to plaintext. Backend certificates may be self-signed or expired, as on
  AWS ALB. This trust setting applies only to the target clients and health checks.
- Backend connection and TLS handshake errors return 502 for HTTP requests and WebSocket
  upgrades. Connection and handshake timeouts use ten-second deadlines and return 504.
- HTTP and HTTPS health checks use their own configured protocol and port, independently
  of the target's application protocol. HTTPS health checks require a TLS handshake,
  preserve the configured success-code matcher, and do not follow redirects.
- One health-check deadline covers connection, TLS handshake and response headers.
  Partial bytes do not renew it. Expiry closes the probe and counts toward `Target.Timeout`.
- Health probes connect directly without JVM proxy settings. A timed-out lookup keeps
  its target and shared worker slot until the underlying work actually exits. This bounds
  background work even when name resolution ignores interruption.
- Backend TLS uses the runtime's supported protocols and ciphers. Floci does not reproduce
  AWS ALB's backend security-policy selection from the frontend listener policy.
- ALB listeners share the emulator's network address, unless load balancers have
  [addresses in a VPC](#addresses-in-a-vpc). Stored subnet and security-group
  associations do not create a load-balancer VPC network boundary or enforce frontend
  ingress and backend egress rules. These listeners cannot yet reproduce NAT allowlisting failures.
- TCP listeners relay bytes bidirectionally without parsing HTTP or terminating TLS. TLS passthrough requires a TCP listener, with certificates configured at the target, not at the listener. Targets are selected per connection using round-robin among healthy targets, falling back to registered targets when none are healthy. The default TCP idle timeout is 350 seconds, configurable via the `tcp.idle_timeout.seconds` listener attribute (60 to 6000 seconds).
- TCP listeners require a dedicated local port on Floci's address. Floci shares its address across load balancers, so a second listener on an in-use TCP port registers successfully and logs a warning, but serves no traffic there until the listener holding the port is deleted or moved, and ports reserved by Floci remain unavailable. With [addresses in a VPC](#addresses-in-a-vpc), every TCP listener is also served at its load balancer's own addresses, where neither limit applies. For TLS termination, use an NLB TLS listener at a VPC node address.
- Floci's address serves HTTP, HTTPS and TCP listeners only. An NLB `TLS` listener takes no port on Floci's address. A `UDP`, `TCP_UDP`, `QUIC`, `TCP_QUIC` or `GENEVE` listener is registered and described as usual but serves no traffic, on Floci's address or at its load balancer's own addresses, and takes no port. For example, an NLB `TLS:443` listener and an ALB `HTTPS:443` listener can coexist, and the ALB serves the port. Changing a TCP listener to TLS releases its port.
- An asynchronous socket-bind failure retains the admitted listeners and retries while they
  remain configured. Retry delays grow from 100 milliseconds to five seconds; a successful
  bind resets the delay. Deleting the last listener or stopping Floci cancels its retry.
  An external process holding the port must still release it before Floci can serve traffic.
- HTTPS listeners terminate TLS using the configured ACM or IAM server certificates, with SNI certificate selection. When several load balancers share one local HTTPS port, clients must send SNI to identify the certificate they need; a connection without SNI cannot identify a particular load balancer before the TLS handshake.
- With TLS enabled, Floci's TLS proxy holds `floci.tls.https-port` (443 by default) for AWS API calls and CloudFormation `cfn-response` callbacks. While an HTTPS listener is on that port, the proxy reads the ClientHello's SNI without terminating TLS; otherwise it hands each connection to Floci on its first bytes. Floci's own endpoint names, including `localhost.floci.io` and configured API and callback hosts, take precedence over ALB claims. This includes the exact hostname in `floci.services.iot.endpoint-address` regardless of its configured port or DNS suffix. Under Floci's endpoint DNS suffixes, the proxy routes to an ALB only for its generated DNS name. For other names it also accepts an ALB certificate hostname or a hostname declared by a `host-header` rule. Connections without SNI and unclaimed names go to Floci.
- The proxy can assemble the first TLS record across TCP segments. A ClientHello split across multiple TLS records goes to Floci. A proxied connection stays with the listener selected from its ClientHello, even if that listener loses the SNI claim or the TLS session exposes no requested SNI after resumption. Requests on the connection return `502` if the selected listener is removed and the connection remains open. A resumed handshake whose ClientHello omits SNI goes to Floci at the proxy.
- Targets behind an ALB on the AWS-HTTPS port see the client's address in `X-Forwarded-For`, not the proxy's. HTTP and TCP listeners on that port serve no traffic. Set `floci.tls.https-port=0` to give them the port.
- ACM certificates must be issued before attaching them. Reimporting an attached ACM certificate refreshes subsequent full TLS handshakes; existing connections keep their negotiated certificate. Reload does not invalidate TLS session caches: a resumed session can retain its previously authenticated certificate after replacement or removal until the session expires or is invalidated. ACM deletion and revocation are refused while a listener still references the certificate.
- Certificate replacement keeps the previous key material available to new handshakes while the replacement loads. A failed reload leaves the previous certificate active.
- Unusable saved listeners are retained for correction and logged individually so other saved listeners can start.
- HTTP or HTTPS listeners sharing a local port must use the same protocol. Requests select a load balancer by its DNS name, a hostname declared by its rules, or a certificate hostname; ambiguous hostnames return 502. TCP never serves a port alongside either protocol; see the TCP note above.
- Load balancer, target group, listener, rule, and tag state is persisted through Floci storage and rebuilt on service startup.
- Load balancers are created in `active` state.
- `CreateLoadBalancer` is idempotent, as AWS documents it: repeating the call with the same name, type, scheme, IP address type, subnets, security groups and tags returns the existing load balancer, and changing any of them returns `DuplicateLoadBalancerName` with the message `A load balancer with the same name '<name>' exists, but with different settings`.
- `CreateLoadBalancer` takes `Subnets` or `SubnetMappings`; specifying both is rejected with `ValidationError`. Application Load Balancers use the regional zone policy described below: by default, two distinct ordinary AZs are required in every region. Empty subnet requests remain invalid. Requests below the minimum return `ValidationError`: `At least two subnets in two different Availability Zones must be specified` (or `At least one subnet must be specified` when single-zone operation is enabled). Subnet-count checks precede lookup, and rejected requests create no load balancer. CloudFormation uses the same service validation; an update that keeps the balancer and omits subnets preserves its current subnets.
- `SetSubnets` uses the same regional policy for `Subnets` and `SubnetMappings`. Specifying both, an empty request, or a request below the effective AZ minimum is rejected before mutation. Repeated zones return `InvalidConfigurationRequest`: `A load balancer cannot be attached to multiple subnets in the same Availability Zone`. With no subnets, NLB and GWLB return `ValidationError`: `At least one subnet must be specified`. AWS does not document the one-subnet ALB update error; Floci uses the create error and order. Each selected subnet must belong to the load balancer's VPC. Network Load Balancers may use one subnet. The AWS requirement that a Gateway Load Balancer retain every existing subnet is not currently enforced.
- A Query list is read at every number the request gives, past a gap and in the bare `Subnets.N` spelling too, so IAM checks each subnet, security group, resource and tag a request acts on. A member numbered 0 is refused with `MalformedInput`, and a tag without a `Key`, a target without an `Id` or an action without a `Type` with `ValidationError`. With IAM enforcement on, `elasticloadbalancing:Subnet` holds each of `Subnets` or the `SubnetId` of each of `SubnetMappings` (see [IAM](iam.md)).
- EC2 refuses deletion of subnets and VPCs still referenced by load balancers with `DependencyViolation`. These account- and region-scoped dependencies follow persisted load balancer state; changing subnets or deleting the load balancer releases its old references. A CloudFormation update that names other subnets in `Subnets` or `SubnetMappings` moves the load balancer the way `SetSubnets` does, and a rolled-back update moves it back. An independent target group does not prevent subnet or VPC deletion.
- HTTP listener sockets are preserved when listener actions change and are restarted only when socket-level settings such as port change.
- In CloudFormation, `Fn::GetAtt` returns a target group's `LoadBalancerArns` as a list. The list is read when the stack creates or updates the target group, so a stack that creates the group and its listener together gets an empty list, and a listener added or removed later shows only after the next update of the group itself.
- Gateway listeners require `Protocol` and `Port` to be omitted on create and modify. Their control-plane response reports `GENEVE` without a port. CloudFormation preserves omitted gateway listener settings on create and update; other load balancer types retain their existing `HTTP` and port 80 defaults.
- Instance targets are resolved through EC2 instance private addresses so local load balancer traffic can reach containers. An instance port that an ECS task on that container instance publishes resolves to the task's container instead, which is how an ECS service in `bridge` or `host` network mode serves an `instance` target group (see [ECS](ecs.md)).
- Target health starts in `initial` state with reason `Elb.RegistrationInProgress` and is updated by Floci's health checker when monitoring is active.
- A newly registered non-Lambda Application Load Balancer target (HTTP/HTTPS target group) becomes healthy after its first successful check. Network and Gateway target groups retain `HealthyThresholdCount` for initial admission. The threshold applies to every group when recovering from `unhealthy`.
- Lambda target groups default to disabled health checks. A registered Lambda target with checks disabled reports `unavailable` and `Target.HealthCheckDisabled`. Checks may be enabled or disabled for Lambda groups; enabled checks currently report `healthy` without invoking the function. Disabling checks for any non-Lambda target group fails with `InvalidConfigurationRequest` before changing its settings. The message names the target type, for example `Health check enabled must be true for target groups with target type 'ip'`.
- Health checks probe the target group's `HealthCheckPort` when it is a port number, and each target's own port when it is `traffic-port` (the default).
- `CreateTargetGroup` and `ModifyTargetGroup` accept `HealthCheckIntervalSeconds` from 5 to 300 seconds.
  If you omit it from `ModifyTargetGroup`, the target group keeps its current interval.
- For faster local readiness tests, set
  `floci.services.elbv2.max-health-check-interval-millis`, for example `100`.
  Zero, the default, preserves each target group's requested interval. A positive
  value caps the scheduled probe interval without changing settings returned by
  the API, probe timeouts, or healthy and unhealthy thresholds. This local
  extension deliberately accelerates health transitions and does not reproduce
  AWS wall-clock timing. When ELBv2 is enabled, negative values are rejected during startup,
  before persisted listeners or health checks are restored, including on an empty store.
- `HealthCheckProtocol` defaults to `HTTP` for `HTTP` and `HTTPS` target groups and for target type `alb`, and to `TCP` for every other protocol, as for Network and Gateway Load Balancers. A health check uses `HTTP`, `HTTPS` or `TCP`. `TCP` is refused for `HTTP` and `HTTPS` target groups and for target type `alb`. `GENEVE`, `TLS`, `UDP`, `TCP_UDP`, `QUIC` and `TCP_QUIC` are refused for every target group. Each refusal is a `ValidationError` naming the protocols the target group takes, such as `Health check protocol 'TCP' must be one of 'HTTP, HTTPS'`, from `CreateTargetGroup` and `ModifyTargetGroup` alike, and changes nothing.
- A `TCP` check has no `HealthCheckPath` or `Matcher`. Naming either for one, the default `TCP` check included, is refused with `InvalidConfigurationRequest` (`Health check paths are not supported for TCP health checks`, and the same for matchers). Moving a `TCP` check to `HTTP` or `HTTPS` takes both, or `ModifyTargetGroup` answers `ValidationError` `Path and return code are required for layer 7 health checks.`. Moving a check to `TCP` drops its path and matcher.
- For a target group with `ProtocolVersion: GRPC`, ELBv2 stores and returns `Matcher.GrpcCode`, which defaults to `12`, and `HealthCheckPath` defaults to `/AWS.ALB/healthcheck`. See [HTTP/2 and gRPC](#http2-and-grpc) for the traffic.
- A target group with `ProtocolVersion` `HTTP2` or `GRPC` works with HTTPS listeners only. `CreateListener`, `ModifyListener`, `CreateRule` and `ModifyRule` refuse to forward to one from an HTTP listener with `InvalidLoadBalancerAction`: `Listener protocol 'HTTP' is not supported with a target group with the protocol-version 'GRPC'`. Changing an HTTPS listener to HTTP is refused the same way while its default actions or one of its rules forward to such a target group.
- Each `CreateListener` automatically creates an immutable default rule (`priority=default`, `isDefault=true`). This rule cannot be deleted; use `ModifyListener` to change its action.
- `PathPatternConfig.RegexValues` supports regex conditions in `CreateRule`, `ModifyRule`, `DescribeRules`, and CloudFormation `ListenerRule`. Each expression is 1 to 128 characters; a condition accepts either glob `Values` or `RegexValues`. Rules containing path regexes allow at most three match evaluations per condition and five across the rule. Expressions match the whole request path, excluding its query string, and multiple expressions are ORed. Matching uses RE2/J with bounded, linear-time execution. Lookarounds, backreferences, atomic groups, possessive quantifiers, recursion, subroutines, and Unicode character classes are rejected. Escaped or quoted literal text remains valid. Existing `Values` glob matching is unchanged.
- Mixed glob and regex values, invalid regex syntax, and excess per-rule match values return AWS's `ValidationError` messages. The syntax error does not echo the submitted pattern.
- Rule priorities are unique per listener: `CreateRule` and `SetRulePriorities` only reject a priority held by another rule on the same listener. `SetRulePriorities` is atomic: all priority assignments are validated before any change is committed.
- `DeleteTargetGroup` is rejected with `ResourceInUse` while the target group is referenced by any listener or rule.
- HTTPS and TLS certificate ARNs must refer to existing IAM server certificates or ACM certificates. `CreateListener`, `ModifyListener` and `AddListenerCertificates` reject a blank or unknown ARN with `CertificateNotFound`. When `ModifyListener` changes the protocol to HTTPS or TLS, it checks any inherited certificate ARNs too. HTTPS and TLS listeners also need a default certificate: `CreateListener` and `ModifyListener` reject an absent or empty effective certificate list with `InvalidConfigurationRequest`. A referenced IAM server certificate cannot be deleted: `DeleteServerCertificate` returns `DeleteConflict` until the certificate is removed from the listener. Writes recording a new IAM certificate reference hold IAM's certificate lock, so the certificate cannot be deleted between the check and the write. A refused change preserves the listener's previous port, protocol, policy and certificates.
- `RemoveListenerCertificates` refuses removal of an HTTPS or TLS listener's default certificate with `OperationNotPermitted` (400) and preserves the certificate list. Use `ModifyListener` to replace the default certificate. Additional certificates can still be removed. A default certificate the certificate list holds as well is refused too: the published sentence, that you cannot remove the default certificate for a listener, names no exception for that case, so the refusal is Floci's reading.
- A listener's default certificate is one certificate. `CreateListener` and `ModifyListener` refuse a `Certificates` list naming more than one with `ValidationError` (400), the reference saying of that member on both operations that you must provide exactly one certificate. No published sentence gives the code a longer list is answered with, so the code is Floci's reading.
- The certificate list is kept apart from the default certificate. A listener created through the API starts with an empty certificate list, and `AddListenerCertificates` adds to it, taking more than one certificate in a call: the API member reads as one certificate per call, while the Application Load Balancers guide adds three in one call of its own, and the guide's example is what Floci takes. `ModifyListener` replaces the default certificate and leaves the certificate list standing, so a default that was added to the list keeps serving SNI after it is replaced. `AddListenerCertificates` answers with the certificate list the add leaves behind rather than with the certificates the call named.
- `DescribeListenerCertificates` names the default certificate with `IsDefault` true and each certificate in the certificate list with `IsDefault` false, so a certificate that is both appears twice. A listener's own `Certificates` member is its default certificate alone and carries no `IsDefault`, which is where the reference puts that member.
- A load balancer's listeners share a certificate quota of 25, counting the certificates in their certificate lists and not their default certificates, which is the published Application Load Balancer quota and the number `DescribeAccountLimits` reports. `AddListenerCertificates` refuses the certificate that would pass it with `TooManyCertificates` (400). A TLS listener on a Network Load Balancer is held to the same ceiling, which is Floci's reading rather than a published number of its own.
- `DeleteRule` is rejected with `OperationNotPermitted` for the default rule.
- `DescribeSSLPolicies` returns a pre-seeded list of standard AWS SSL policies (`ELBSecurityPolicy-*`).
- `DescribeAccountLimits` returns standard default limits (e.g., 50 load balancers per region, 100 target groups, etc.).
- Responses from HTTP targets preserve repeated header values, including multiple `Set-Cookie` headers. This also applies when a target rejects a WebSocket upgrade. A Lambda target does the same for each name in `multiValueHeaders` when its target group has `lambda.multi_value_headers.enabled` set to `true`.
- A Lambda target group's `lambda.multi_value_headers.enabled` attribute (default `false`) picks one format for the event and the response. Disabled, the event carries `headers` and `queryStringParameters` with the last value the client sent for a repeated name, and the response headers are read from `headers`. Enabled, the event carries `multiValueHeaders` and `multiValueQueryStringParameters` with every value, and the response headers are read from `multiValueHeaders`. The response field of the other format is ignored: the guide says which field a function must use and not what happens to the other, so dropping it is Floci's reading. `ModifyTargetGroupAttributes` refuses any value of the attribute other than `true` or `false` with `ValidationError` (400), as `ModifyLoadBalancerAttributes` does for its boolean attributes.
- Duration-based ALB target stickiness is applied for instance and IP targets when
  `stickiness.enabled=true` and `stickiness.type=lb_cookie` (the default type). Requests
  without a usable cookie select a target normally; subsequent requests carrying the
  cookie return to that target while it remains eligible. Deregistered or unhealthy
  targets are replaced using the existing health-aware selection, including fail-open
  behavior when every target is unhealthy.
- Sticky responses include opaque, authenticated `AWSALB` and `AWSALBCORS` cookies, without
  replacing application cookies. `AWSALBCORS` takes precedence and has
  `SameSite=None; Secure`. Both cookies use `Expires` seven days in the future; the
  configured `stickiness.lb_cookie.duration_seconds` (default 86400, range 1 to 604800)
  separately limits the age of a target binding. Each response renews the binding.
  Restarting Floci invalidates existing bindings. Application-cookie stickiness,
  weighted target-group affinity, and NLB stickiness are not implemented. Cookie
  stickiness is not applied with target-group cross-zone balancing disabled or `weighted_random` routing.
- `routing.http.preserve_host_header.enabled` (default `false`) controls Host normalization for HTTP,
  WebSocket and Lambda targets. By default the client host is retained: listener ports 80 and 443
  remove an incoming port; other listener ports are appended only when the client supplied none.
  An absolute HTTP(S) request target supplies the authority instead of the Host header. When enabled,
  the original Host headers are preserved, including repeated values. These are the
  [ALB Host header rules](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/edit-load-balancer-attributes.html#host-header-preservation);
  the backend address is never substituted for the client authority.
- `routing.http.xff_header_processing.mode` (default `append`) controls `X-Forwarded-For` for HTTP, WebSocket and Lambda targets. `append` adds the client address to any value the client sent, `preserve` forwards the client's header unchanged, and `remove` drops it. `routing.http.xff_client_port.enabled` (default `false`) adds the client port as `ip:port` or `[ipv6]:port`, in `append` mode only. `ModifyLoadBalancerAttributes` answers `InvalidConfigurationRequest` for any other value of either attribute.
- `X-Forwarded-Proto` and `X-Forwarded-Port` are always set from the client's connection to the listener, replacing any value the client sent.
- `RegisterTargets` and `DeregisterTargets` run one at a time per target group and give it a new list of registrations, so overlapping calls keep every target each of them accepted, and a forwarded request or `DescribeTargetHealth` beside them reads one whole list. A list an earlier version persisted with a missing entry in it is read back without that entry, instead of failing every call that reads the group.
- `RegisterTargets` rejects link-local and cloud instance-metadata addresses (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`) with `InvalidTarget`, and the load balancer and its health checks refuse to connect to them. Loopback and private addresses stay reachable so a load balancer can front a neighbouring container.
- `DeregisterTargets` drains each registered target for its group's `deregistration_delay.timeout_seconds` (default 300, 0 to 3600). While it drains, `DescribeTargetHealth` reports it as `draining` with reason `Target.DeregistrationInProgress` and the description `Target deregistration is in progress`, and the load balancer sends it no new requests or connections, while the ones already open to it run on. When the delay runs out the target leaves the group: an unfiltered `DescribeTargetHealth` no longer lists it, one that names it answers `unused` with `Target.NotRegistered`, and the load balancer closes what is still open to it. An HTTP request with no response yet answers `502`, and a response, WebSocket or TCP connection still open is cut. AWS finishes a deregistration early when nothing is open to the target but keeps reporting `draining` until the delay ends, so Floci reports `draining` for the whole delay. `ModifyTargetGroupAttributes` refuses a `deregistration_delay.timeout_seconds` that is not a whole number from 0 to 3600 with `ValidationError` (400).
- A Network Load Balancer cuts its open TCP and TLS connections at the end of the delay only with `deregistration_delay.connection_termination.enabled`, which `DescribeTargetGroupAttributes` reports as `false` for TCP and TLS target groups and `true` for UDP and TCP_UDP ones, as AWS does. NLB TLS listeners at VPC addresses relay traffic, so their tunnels are cut too; Floci has no UDP data plane, so UDP connections are not cut. `ModifyTargetGroupAttributes` refuses a value of that attribute other than `true` or `false` with `ValidationError` (400).
- A delay of `0`, and every Lambda target, leaves the group at once. `RegisterTargets` on a draining target registers it again and leaves what is open to it running; on AWS an IP target must wait out its delay before it can be registered again. Idle pooled connections to a drained target carry no request and are not closed. Deleting a target group ends the drains of its targets at once and refuses new requests. It closes what is open to them only when the group would close connections at termination: an Application Load Balancer always, and a Network Load Balancer with `deregistration_delay.connection_termination.enabled`. Deleting a TCP or TLS group without that attribute leaves its open connections running. With persistent storage a draining target stays draining across a restart, and a delay that ran out while Floci was stopped ends as it starts.
- Requests forwarded to a target carry `X-Amzn-Trace-Id`. A request without the header gets a new `Root` field, a request with a `Root` field gets a new `Self` field, and an existing `Self` field is updated. Other fields are kept. Above 7 KB of request headers the header is rewritten to a new `Root` field. Floci does not send these traces to X-Ray.

## Forwarding and network-security boundaries

An accepted NLB, listener, or target-group declaration confirms control-plane storage.
It does not establish that the declared transport is implemented. ELBv2 supports local
HTTP, HTTPS, and TCP listener sockets. NLB TLS listeners require dedicated VPC addresses.

| Declared listener protocol | Local forwarding behavior | Target types and transport |
|---|---|---|
| `HTTP` | Parses and forwards HTTP requests; supports WebSocket upgrades. | `instance` resolves an EC2 private address; `ip` uses the registered address. The target-group protocol selects HTTP or HTTPS to the backend. `lambda` invokes the registered function with an ALB event. |
| `HTTPS` | Terminates TLS with an ACM or IAM certificate, then handles HTTP as above. Clients can also use [HTTP/2 and gRPC](#http2-and-grpc). | Same targets and backend protocol selection as HTTP. |
| `TCP` | Relays bytes bidirectionally without HTTP parsing or TLS termination (enabling TLS pass-through to the target). Requires a dedicated local port on Floci's address. | `instance` resolves an EC2 private address; `ip` uses the registered address. Selected round-robin per connection. |
| `TLS` | An NLB terminates TLS only at its [addresses in a VPC](#addresses-in-a-vpc), using the listener's ACM or IAM certificate. | Decrypted bytes go to `instance` or `ip` targets: as plain bytes in a TCP target group, over a new TLS connection in a TLS target group, whose target certificates are not validated. |
| `UDP`, `TCP_UDP` | Stored declarations do not create UDP sockets or UDP forwarding. | Datagram targets are unsupported. |
| Gateway `GENEVE` | Portless control-plane metadata only. | No GENEVE packet forwarding. |

`alb` target-type declarations do not implement NLB-to-ALB chaining. Use the HTTP, HTTPS,
TCP or TLS rows for local routing. Do not use a successful registration alone as evidence of
UDP or NLB target-type compatibility. Unsupported transports are not consistently rejected by
the management API: clients can instead see failed TLS handshakes or timeouts on the listener
socket.

### HTTP/2 and gRPC

An HTTPS listener offers HTTP/2 and HTTP/1.1 with ALPN. The `routing.http2.enabled` load balancer attribute (default
`true`) turns HTTP/2 off when it is `false`. An HTTP listener speaks HTTP/1.x only, as on AWS: it answers a cleartext
HTTP/2 connection with 505 and does not upgrade to `h2c`.

Load balancers that share a port in Floci can also share an HTTP/2 connection. A request on one for a load balancer with
`routing.http2.enabled` set to `false` gets a 421, so that the client sends it over another connection. This includes
connections opened before the attribute changed.

The target group's `ProtocolVersion` picks the protocol its targets get. Each combination follows
[the AWS table](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-target-groups.html#target-group-protocol-version),
and one it lists as an error gets a 464 response:

| Client request | `HTTP1` targets | `HTTP2` targets | `GRPC` targets |
|---|---|---|---|
| HTTP/1.1 | Forwarded | 464 | 464 |
| HTTP/2 | Forwarded as HTTP/1.1 | Forwarded | Forwarded when it is a `POST`, else 464 |
| gRPC | 464 | Forwarded | Forwarded |

- Targets of an `HTTP` target group get HTTP/2 without TLS, from the first byte (prior knowledge). Targets of an `HTTPS`
  target group must negotiate `h2` with ALPN.
- Unary, client streaming, server streaming and bidirectional streaming calls work. Response trailers, such as
  `grpc-status`, reach the client, and a call the client cancels is cancelled at the target.
- Rules, fixed responses and redirects work as for HTTP/1.1.
- When a target resets a stream before its response starts, the client gets a 502. After that, only the client's stream
  is reset.
- Not implemented: request trailers, the `routing.http2.rst_stream_error_forwarding.enabled` attribute (stored only), and
  the end of a connection after 10,000 requests. `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE=false` applies to HTTP/1.1
  targets only.

### Health checks

For non-Lambda targets, the checker probes `HealthCheckPort`, or the target's traffic
port when configured as `traffic-port`. With `HealthCheckProtocol=TCP` it opens a
connection and passes once the target accepts it; `HealthCheckPath` and the matcher are
not used. Otherwise it sends an HTTP or HTTPS GET to `HealthCheckPath`, and
`HealthCheckProtocol` selects TLS independently of the target's application protocol.
A target group with `ProtocolVersion` `HTTP2` gets that GET over HTTP/2. One with `GRPC` gets a
gRPC call with an empty message, and `Matcher.GrpcCode` is compared with the `grpc-status` it returns.
The response-code matcher (HTTP and HTTPS checks) and healthy/unhealthy thresholds
affect target health.
Lambda targets are not actively probed. In ELBv2 mock mode, sockets
and active monitoring are disabled. While a target group has a `healthy` target, the
proxy routes only to its `healthy` targets, so a newly registered target in `initial`
state gets no requests until its first health check passes. When no target is
`healthy`, the proxy fails open to every registered target, including `initial` ones
and those in a group with health checks disabled, so a successful request alone does
not prove that a health check passed.

### Security groups and PrivateLink

Load-balancer security-group IDs are stored and returned by `CreateLoadBalancer`,
`DescribeLoadBalancers`, and `SetSecurityGroups`. The ELBv2 proxy and health checker do
not evaluate security-group ingress or egress rules, target security-group references,
network ACLs, or VPC/subnet routing. An `internal` scheme does not create a private
network boundary on the host. These declarations do not isolate reachable targets.

`EnforceSecurityGroupInboundRulesOnPrivateLinkTraffic` is not handled by
`SetSecurityGroups`, is not returned as an enforcement setting, and does not filter
traffic. PrivateLink endpoint declarations do not add a separate ELBv2 ingress path
or apply the AWS client-IP-based filtering contract. On AWS, security groups filter
both client and target traffic, and the PrivateLink setting controls inbound-rule
application; see [NLB security groups](https://docs.aws.amazon.com/elasticloadbalancing/latest/network/load-balancer-security-groups.html).

No allowed/denied traffic checks are claimed for these unimplemented controls.
Use host firewalls, Docker network isolation, and published-port restrictions to
control access to the emulator. Test AWS security-group and PrivateLink enforcement
against AWS when that behavior is part of the application contract.

## Access Logs

An Application Load Balancer whose `access_logs.s3.enabled` attribute is `true`, with a bucket in
`access_logs.s3.bucket`, delivers its [access logs](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/enable-access-logging.html)
to that bucket. The attributes can be set with `ModifyLoadBalancerAttributes` or a CloudFormation
template's `LoadBalancerAttributes`.

Turning them on without a bucket fails with `ValidationError` (`The key 'access_logs.s3.bucket' must
set in order to enable access logs`), and so does a prefix that starts with `AWSLogs` (`The value of
'access_logs.s3.prefix' cannot start with 'AWSLogs'`). A value other than `true` or `false` for
`access_logs.s3.enabled` fails with `ValidationError` as well.

When the attributes change, the load balancer writes `ELBAccessLogTestFile` to
`[prefix/]AWSLogs/[account-id]/` in the bucket, as AWS does. When that fails, the call fails with
`InvalidConfigurationRequest` (`Access Denied for bucket: [bucket]. Please check S3bucket permission`)
and the attributes stay as they were; a stack rolls back. The bucket must exist and must not use
SSE-KMS as its default encryption. With IAM enforcement on, its bucket policy must also let
`logdelivery.elasticloadbalancing.amazonaws.com`, or in a Region available before August 2022 that
Region's Elastic Load Balancing account, call `s3:PutObject` on the log keys. With
`FLOCI_SERVICES_ELBV2_ACCESS_LOGS_ENABLED=false` the attributes are stored without the test file
and nothing is delivered.

Entries are delivered every `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` (60 by default)
and when Floci shuts down. AWS publishes a file every 5 minutes. Each file is gzip-compressed and
holds the entries of one load balancer node for one 5-minute interval, under AWS's key layout:

```
[prefix/]AWSLogs/[account-id]/elasticloadbalancing/[region]/yyyy/mm/dd/
[account-id]_elasticloadbalancing_[region]_app.[name].[id]_[end-time]_[ip-address]_[random-string].log.gz
```

Each line follows the [access log entry format](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-access-logs.html#access-log-entry-format),
so Athena tables and log parsers written for ALB access logs read it as they would AWS's. HTTPS
listeners record the TLS protocol, the cipher by its OpenSSL name, the SNI name and the certificate
presented. Lambda targets record the guide's `Lambda*` error reasons. A reset of the emulator drops the
entries still waiting for delivery.

Differences from AWS:

- The processing times measure Floci's own proxy, and the node address is the load balancer's
  [address in a VPC](#addresses-in-a-vpc) when it has one, else the address the request reached. A
  load balancer with addresses in several subnets logs every request under its first node's
  address, in that node's file, and its client field holds the relay's address, as
  `X-Forwarded-For` does.
- A request Floci cannot parse as HTTP, or an HTTP/1.1 request whose client disconnects before the
  response, leaves no entry. AWS logs both, the second with status 460. An HTTP/2 request the client
  cancels before the response is logged with status 460.
- The `classification` and `classification_reason` fields, the transform fields and the HTTP/2
  `RST_STREAM` error codes are always `-`.
- The bucket's Region is not checked.
- At most 100,000 entries of one load balancer wait for the next delivery: later ones are dropped,
  with a warning in Floci's log, until it runs.
- Floci does not deliver Network Load Balancer access logs, including for TLS listeners. Their attributes are checked and get the test file as an Application Load
  Balancer's do. Connection logs (`connection_logs.s3.*`) are stored but not delivered.

## ARN Format

```
arn:aws:elasticloadbalancing:{region}:{account-id}:loadbalancer/app/{name}/{hex16}
arn:aws:elasticloadbalancing:{region}:{account-id}:targetgroup/{name}/{hex16}
arn:aws:elasticloadbalancing:{region}:{account-id}:listener/app/{lb-name}/{lb-id}/{hex16}
arn:aws:elasticloadbalancing:{region}:{account-id}:listener-rule/app/{lb-name}/{lb-id}/{listener-id}/{hex16}
```

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

# Create a load balancer on two of the default VPC's subnets
aws elbv2 create-load-balancer \
  --name my-alb \
  --type application \
  --scheme internet-facing \
  --subnets subnet-8068005281bb3dc6a subnet-c8ba5d8ce63635cea

# Create a target group
aws elbv2 create-target-group \
  --name my-targets \
  --protocol HTTP \
  --port 80 \
  --target-type instance

# Register targets
aws elbv2 register-targets \
  --target-group-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123 \
  --targets Id=i-00000000001,Port=8080

# Create a listener with a default forward action
aws elbv2 create-listener \
  --load-balancer-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/my-alb/abc123 \
  --protocol HTTP \
  --port 80 \
  --default-actions Type=forward,TargetGroupArn=arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123

# Add a path-based routing rule
aws elbv2 create-rule \
  --listener-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/my-alb/abc123/def456 \
  --priority 10 \
  --conditions Field=path-pattern,Values='/api/*' \
  --actions Type=forward,TargetGroupArn=arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123

# Describe load balancers
aws elbv2 describe-load-balancers

# Describe target health
aws elbv2 describe-target-health \
  --target-group-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123

# Tag a resource
aws elbv2 add-tags \
  --resource-arns arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/my-alb/abc123 \
  --tags Key=env,Value=dev

# Clean up
aws elbv2 delete-listener \
  --listener-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/my-alb/abc123/def456
aws elbv2 delete-load-balancer \
  --load-balancer-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/my-alb/abc123
aws elbv2 delete-target-group \
  --target-group-arn arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/my-targets/abc123
```

## Configuration

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELBV2_ENABLED` | `true` | Enable or disable the ELBv2 service |
| `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE` | `true` | Reuse backend HTTP/1.x connections for ordinary HTTP forwarding. Set to `false` to open a fresh connection per request. |
| `FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE_TIMEOUT_SECONDS` | `60` | Default timeout for unused backend HTTP connections in the pool, in seconds. Non-negative; `0` disables expiry. An HTTP/1.x target's `Keep-Alive: timeout=...` overrides this value. |
| `FLOCI_SERVICES_ELBV2_ADDRESSES_IN_VPC` | `false` | Give each Application and Network Load Balancer an address in each of its subnets, serving every listener, and resolve its DNS name to them. See [Addresses in a VPC](#addresses-in-a-vpc). |
| `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_ENABLED` | `true` | Deliver the access logs of Application Load Balancers whose `access_logs.s3.*` attributes enable them. See [Access Logs](#access-logs). |
| `FLOCI_SERVICES_ELBV2_ACCESS_LOGS_FLUSH_INTERVAL_SECONDS` | `60` | How often waiting access log entries are delivered to their buckets |

### Backend connection reuse

Ordinary HTTP forwarding reuses backend HTTP/1.x connections by default. For local
targets that cannot reliably serve multiple requests on one connection, set
`FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE=false` before starting Floci. This applies
to ordinary requests to HTTP and HTTPS targets of `HTTP1` target groups, independently
of client-to-listener keep-alive. Targets of `HTTP2` and `GRPC` groups always share
HTTP/2 connections, WebSocket upgrades keep their dedicated connection, and TCP
forwarding is unaffected.

To expire unused pooled connections sooner, set
`FLOCI_SERVICES_ELBV2_BACKEND_KEEP_ALIVE_TIMEOUT_SECONDS` below the target's idle
deadline. The default remains 60 seconds, matching the existing Vert.x client
default. This is the Vert.x keep-alive timeout, for
[HTTP/1.x](https://vertx.io/docs/4.5.35/apidocs/io/vertx/core/http/HttpClientOptions.html#setKeepAliveTimeout-int-) and
[HTTP/2](https://vertx.io/docs/4.5.35/apidocs/io/vertx/core/http/HttpClientOptions.html#setHttp2KeepAliveTimeout-int-) connections,
not a request timeout or a maximum connection age: it does not interrupt an active
response. Vert.x honors an HTTP/1.x target's advertised `Keep-Alive` timeout in preference to
this default. Choose consistent target settings, or disable reuse if a fresh
connection is required for every request. The pool's periodic cleanup can delay
physical closure of an unused connection. When reuse is off, this setting still expires
HTTP/2 connections. It is separate from the ALB `idle_timeout.timeout_seconds` attribute.

These are local transport controls, not AWS load-balancer attributes. Disabling
reuse is a mitigation, not evidence of an AWS compatibility defect. A target that
closes its connection while a request is outstanding can still produce a 502,
as described in [AWS's ALB troubleshooting guide](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-troubleshooting.html#http-502-issues).
Floci does not retry forwarded requests when the target's outcome is uncertain,
including a POST whose body the target consumed before closing.

## Listener Ports

Listener sockets bind on the Floci host. Expose any listener ports you need in Docker Compose when Floci itself runs in a container, similar to RDS and ElastiCache proxy ports.

### Two load balancers on the same port

In AWS each load balancer has its own DNS name and addresses, so two of them can both listen on
port 80 and never interact: the network picks the load balancer, and a `host-header` rule only picks
a rule inside one listener. Floci serves every load balancer from a single socket per port, so the
Host header has to carry both decisions. A template that puts a public and an internal load balancer
on port 80 is correct for AWS and stays accepted here, but the request has to name the one it wants.

A listener is chosen in this order:

1. The Host header equals a load balancer's own DNS name (`{name}-{id}.elb.localhost.floci.io`).
2. Exactly one listener on the port has a rule whose `host-header` condition matches the Host
   header. This uses the same matching as the rule evaluation that follows, so it is
   case-insensitive, ignores the port, and applies AWS's wildcards: `*` matches 0 or more
   characters and `?` matches exactly 1, which means `*.example.com` claims `test.example.com`
   but not `example.com`. `HostHeaderConfig.RegexValues` is not supported, by rule evaluation or
   by selection, so a load balancer that names itself only through a regex cannot be selected
   this way.
3. Only one listener is on the port, in which case it answers any Host header.

If none of those resolve, and in particular when two load balancers declare the same hostname or
neither declares any, the request answers `502 No listener for host`. Floci logs a warning naming
both load balancers the first time a second one takes a port, because the targets behind them stay
healthy and nothing else reports the collision.

Giving each load balancer a `host-header` rule for the hostname it serves is usually enough, and it
is the same configuration AWS needs. Moving one load balancer to a different listener port also
works, at the cost of a Floci-only difference from the deployed template. With
[addresses in a VPC](#addresses-in-a-vpc), clients in the VPC reach each load balancer at its own
addresses, where none of this is needed.

## Addresses in a VPC

With `FLOCI_SERVICES_ELBV2_ADDRESSES_IN_VPC=true`, each Application and Network Load Balancer gets
addresses of its own in its VPC, as on AWS, instead of sharing Floci's address:

- Elastic Load Balancing "creates a load balancer node in each zone that you specify", and a load
  balancer "has one IP address per enabled Availability Zone" (Elastic Load Balancing user guides).
  Floci serves a node in each of the load balancer's subnets, at an address EC2 leases from that
  subnet. A `SetSubnets` that leaves a subnet removes its node, and a node in a subnet the load
  balancer keeps stays at its address.
- A relay container at each address listens on every listener port of the load balancer and
  forwards each connection to a socket of that listener's own on Floci, at Floci's address on the
  Docker network the relay shares with it. The socket listens on a port Docker doesn't publish, so
  a `FLOCI_DOCKER_HOST_OVERRIDE` host doesn't lead to it; the override, or the host alias, is used
  only when Floci isn't on that network. The socket serves the
  listener alone, so two load balancers can both listen on 443, or any other port, a TCP listener
  needs no port of its own, and a listener on a port Floci holds itself (its own port, or 443 with
  TLS on) is served too. An HTTPS listener terminates TLS there with its own certificates, and a
  request needs no SNI server name or Host header to reach its load balancer.
- An NLB TLS listener with a default certificate terminates TLS at these addresses. Each listener
  selects a certificate from its own list using SNI and forwards the decrypted stream without
  parsing HTTP. A target in a TCP target group receives plain bytes. For a TLS target group, Floci
  opens a TLS connection to the target and, as "The load balancer does not validate these
  certificates" (Network Load Balancer user guide), accepts a self-signed or expired certificate.
  When that handshake fails, the client's connection closes and nothing is sent in plain text.
  A TCP listener still passes encrypted traffic through unchanged. Floci stores `AlpnPolicy` but
  does not negotiate ALPN.
- Floci's DNS server answers the load balancer's DNS name with the addresses of its nodes, and a
  node's own name, `<zone>.<name>` (the user guides' `az.name-id.elb.region.amazonaws.com`), with
  that node's address. A public hosted zone's Route 53 alias record that points at the load
  balancer resolves to them too, a Network Load Balancer's included, when the alias's name is
  outside Floci's own suffixes; under them, the alias gets Floci's answer, as
  [Route 53](route53.md#public-authoritative-dns) describes, and the nodes are reached through the
  load balancer's own DNS name. The answers live 60 seconds, as "The DNS entry also specifies the
  time-to-live (TTL) of 60 seconds" (Elastic Load Balancing User Guide). The addresses are private
  IPv4 addresses whatever the `Scheme` and `IpAddressType`. A load balancer without listeners has
  its addresses all the same, and refuses connections at them.
- A restart of Floci serves each node again at the address it had. While a relay holds an address,
  `DeleteSubnet` and `DeleteVpc` refuse to remove its subnet and VPC. Deleting the load balancer
  removes its relays; one Docker does not confirm removed stays, holding its address, until Floci
  stops or restarts. A state reset removes the relays and closes the listeners' own sockets. A node whose subnet has no address to give is logged and left unserved until
  the next change to the load balancer, or a restart, serves it.
- Adding, deleting or moving a listener, or changing it between TCP, TLS, HTTP and HTTPS, replaces the
  load balancer's relays at the same addresses, which ends the connections open through them on its
  other listeners.
- A relay is on the VPC's network and on Floci's Docker network (`FLOCI_DOCKER_NETWORK`,
  else Floci's own), and reaches Floci there. Floci sees the relay as the client, so an Application
  Load Balancer's `X-Forwarded-For` carries the relay's address rather than the client's.
- A relay gets the routes of its subnet's route table, as an EC2 instance does (with
  `FLOCI_SERVICES_EC2_VPC_ROUTE_PROGRAMMING`, on by default), and again whenever a route or an
  association of its VPC changes, or a peering connection's or a transit gateway's router does. A
  client in a peered VPC, or in one behind a transit gateway, reaches the nodes: their replies go
  back through that router.

The addresses are on the VPC's Docker network, so the containers Floci runs in that VPC (EC2
instances, ECS tasks, Lambda functions, EKS pods) reach them, and so does a host whose container
addresses are routable, such as Linux. They resolve the name through Floci's DNS server. A client
that cannot reach the addresses, such as one on a Docker Desktop host, still uses the listener ports
on Floci's address, as described above.

The setting needs Docker-backed VPC networks (`FLOCI_SERVICES_EC2_VPC_NETWORKS_ENABLED`, on by
default) and does nothing in mock mode. The relays run EC2's socat image
(`FLOCI_SERVICES_EC2_SOCAT_IMAGE`). A Gateway Load Balancer gets no addresses, as its GENEVE
listeners carry no traffic. A load balancer's security groups do not filter traffic to its
addresses.

## Application Load Balancer zone policy

One Floci instance serves multiple regions. The ALB policy uses each request's
region, including CloudFormation provisioning, rather than the server's default region.
By default, ordinary ALB subnets require two distinct Availability Zones in every
region, including Osaka (`ap-northeast-3`). Empty subnet lists remain invalid.
Each selected subnet must belong to a different AZ, even when a single AZ is allowed.
This applies to CreateLoadBalancer and SetSubnets; NLB and GWLB rules are unchanged.
Local Zone and Outpost-specific placement is not implemented by this setting.

To override this rule globally, set
`FLOCI_SERVICES_ELBV2_ALB_ZONE_RULE=allow-single-zone`.
The default is `aws`. Individual regions can override the global setting in YAML:

```yaml
floci:
  services:
    elbv2:
      alb-zone-rule: allow-single-zone
      alb-zone-rule-by-region:
        us-east-1: aws
        ap-northeast-3: aws
```

Precedence is per-region setting, global setting, then AWS behavior.
A per-region `aws` entry restores AWS behavior even when the global rule is overridden.
These explicit overrides intentionally change local compatibility; they do not
change the AWS API shape or require a separate Floci process for each region.

CloudFormation rollback can restore a saved legacy ALB subnet list with repeated Availability Zones. This internal snapshot path still checks subnet existence, the zone minimum, and VPC membership; new API and stack-update requests continue to reject repeated zones.
