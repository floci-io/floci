Guidance for AI coding agents working in the Floci repository.

This file defines repository-specific operating rules for autonomous or semi-autonomous coding agents. Follow these instructions unless a maintainer explicitly tells you otherwise.

---

## Project Overview

Floci is a Java-based local AWS emulator built on Quarkus.

Its goal is full AWS SDK and AWS CLI compatibility through real AWS wire protocols, not convenience APIs or simplified abstractions.

Floci acts as an open-source alternative to LocalStack Community.

- Port: 4566
- Stack:
  - Java 25
  - Quarkus 3.40.1
  - JUnit 5
  - RestAssured
  - Jackson
  - Docker integrations for Lambda, RDS, and ElastiCache

---

## First Principles

When making changes, follow these priorities:

1. Preserve AWS protocol compatibility
2. Match AWS SDK and CLI behavior
3. Reuse existing Floci patterns
4. Prefer correctness over convenience
5. Keep changes narrow and testable

Critical rules:

- Do not introduce custom endpoint shapes
- Do not change request or response formats for convenience
- Do not perform broad refactors unless the task explicitly requires them
- Keep behavior aligned with AWS expectations and existing Floci conventions

---

## Architecture

Floci follows a layered design:

- **Controller / Handler**
  - Parses AWS protocol input
  - Produces AWS-compatible responses

- **Service**
  - Contains business logic
  - Throws `AwsException`

- **Model**
  - Domain objects

### Core Infrastructure

- `EmulatorConfig`
- `ServiceRegistry`
- `StorageBackend` + `StorageFactory`: storage from floci-core (`io.floci.core.storage`); `io.floci.aws.core.storage.StorageFactory` is the facade services inject, with AWS account and Region scoping
- Docker container labels: floci-core's `FlociLabels` (`io.floci.core.docker`)
- `XmlBuilder` + `XmlParser`: from floci-core (`io.floci.core.xml`)
- `AwsJson11Controller`
- `AwsQueryController`
- `AwsException` + `AwsExceptionMapper`
- `EmulatorLifecycle`
- `StartupHook`, `ShutdownHook`, `HttpStartedHook`, `BannerContributor`: from floci-core (`io.floci.core.lifecycle`)
- `LifecycleSequence`, `ContainerTeardowns`: from floci-core; the order `EmulatorLifecycle` starts and stops in

---

## Shared Code (floci-core)

Every Floci emulator builds on [floci-core](https://github.com/floci-io/floci-core). Code that is not specific
to AWS (storage, Docker containers, host ports, DNS, TLS, configuration keys, init hooks, XML and JSON setup)
belongs there; wire formats, error codes, ARNs and service catalogs stay here. Before you write or change such
code, also when it is a private helper inside a service, look for it in floci-core:

1. **It is in the version of `floci-core.version` in `pom.xml`.** Use it. What only this emulator needs goes in a
   thin wrapper or subclass, not in a copy.
2. **It is only on floci-core's `main` or in a pull request there.** It cannot be used yet. Keep the local class,
   fix bugs in floci-core first, and add the class to [#12918](https://github.com/floci-io/floci/issues/12918).
3. **It is not in floci-core, and another emulator needs it or has a copy.** Write it here so that it can move, and
   add it to [floci-core#48](https://github.com/floci-io/floci-core/issues/48), or open an issue there when it
   needs a discussion.

In cases 2 and 3, add a `Shared code:` paragraph that links the issue to the class Javadoc:

```java
/**
 * Hands out host ports from a range.
 *
 * <p>Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci/issues/12918">#12918</a>.
 */
```

After an update of `floci-core.version`, `grep -rn "Shared code:" src/main/java` lists the copies to check. A pull
request that replaces one deletes it with the tests that floci-core already has.

## Package Layout

- `io.floci.aws.config`
- `io.floci.aws.core.common`
- `io.floci.aws.core.storage`: AWS account and Region scoping over floci-core's backends
- `io.floci.aws.lifecycle`
- `io.floci.aws.services.<service>`

Typical service structure:

- `services/<svc>/`
  - `*Controller.java` (REST JSON / REST XML services, via JAX-RS)
  - `*QueryHandler.java` (AWS Query/XML protocol services)
  - `*JsonHandler.java` (AWS JSON 1.1 protocol services)
  - `*Service.java`
  - `model/`

The entry-point class name depends on the service's AWS protocol (see "AWS Protocol
Rules" below); `Controller` is not universal.

Rule:
Copy an existing service pattern before introducing a new one.

---

## AWS Protocol Rules

Floci must implement real AWS wire protocols.

| Protocol | Services | Request Format | Response Format | Implementation |
|----------|----------|----------------|-----------------|----------------|
| Query | SQS, SNS, IAM, STS, RDS, ElastiCache, CloudFormation, CloudWatch Metrics | form-encoded POST + `Action` | XML | `AwsQueryController` |
| JSON 1.1 | SSM, EventBridge, CloudWatch Logs, Kinesis, KMS, Cognito, Secrets Manager, ACM | POST + `X-Amz-Target` | JSON | `AwsJson11Controller` |
| REST JSON | Lambda, API Gateway, SES V2 | REST paths | JSON | JAX-RS |
| REST XML | S3 | REST paths | XML | JAX-RS |
| TCP | ElastiCache, RDS | raw protocol | native | proxies |

### Important exceptions

- CloudWatch Metrics supports both Query and JSON 1.1; handlers must remain aligned
- SQS and SNS may expose multiple compatibility paths; do not let them drift
- Cognito well-known endpoints are OIDC REST JSON endpoints, not AWS management APIs
- Data-plane protocols may use raw TCP sockets
- Management APIs should be validated with AWS SDK clients, not only handcrafted HTTP requests

---

### Partition literals

Floci serves every AWS partition, not only the commercial one, so a literal that bakes
`aws` into a code path is a bug in a GovCloud, China, ISO or EUSC deployment even when it
prints correctly in `us-east-1`. `make partition-check` (CI: Partition Literals) inventories
`src/main/java` for `arn:aws:` prefixes, a DNS suffix of any partition (`amazonaws.com`,
`amazonaws.com.cn`, `c2s.ic.gov`, ...: `dns-suffix`), Route 53 hosted-zone ids, a hand-rolled
regex for an ARN's partition segment (`arn:aws[a-z-]*:`, `arn:[^:]+:`, `arn:.*:`: `arn-regex`),
`Arn.of(...)` calls with a blank region and comparisons
with the literal `"aws"` against `tools/partition/baseline.tsv`, per file. It also inventories
ARNs handled by hand: `"arn:" + ...` concatenation (`arn-concat`, except a pattern built from
`PARTITION_REGEX`), `startsWith("arn:")` checks (`arn-probe`), `split(":")` on a value named
`*arn*`/`*Arn*`/`*ARN*` and `split(":", 6)` on any value (`arn-split`), a substring probe for a
segment such as `contains(":sns:")`, `indexOf(":role/")` or `endsWith(":root")` (`arn-contains`),
`lastIndexOf('/')`, `lastIndexOf(':')` or `split("/")` on an ARN-named value (`arn-slice`), an
`"arn:%s..."` format string, `append("arn:")`, `String.join(":", "arn", ...)` or a constant
`"arn:"` (`arn-format`), and `buildArn` or `Arn.of("iam"|"sts"|"cloudfront"|"organizations"|"route53", region, ...)`
or `new Arn(partition, service, "", ...)` (`global-arn-region`). The sites that predate a category
are recorded per file in the baseline, and a count only shrinks: a site in a file with no row
fails, growth in a file fails, and a drop fails until you
run `make partition-baseline` and commit the smaller baseline. Remove a site when you touch its
code; never regenerate the baseline to admit a new one.

- Mint ARNs through `AwsArnUtils.Arn.of(...)` / `RegionResolver.buildArn(...)`, recognise
  them with `AwsArnUtils.isArn` / `PARTITION_REGEX`, read their fields with
  `AwsArnUtils.parse(...)`, and derive hosts from the region's
  DNS suffix (`AwsRegions.dnsSuffixFor`). A parameter that takes a name or an ARN, where AWS
  answers a malformed ARN with its own error, tells the two apart with
  `AwsArnUtils.looksLikeArn` (any value starting `arn:`); `isArn` would treat that value as a name.
- Each hand-rolled shape has a helper. An ARN of one service and resource type is
  `AwsArnUtils.isArnFor(value, service, resourceType)`, not a regex or `contains(":sns:")`. The
  resource's type and id are `Arn.resourceType()` and `Arn.resourceId()`, not `lastIndexOf('/')`
  or `split("/")`. Request input that must be an ARN goes through `AwsArnUtils.parseOrThrow`, and
  the Region of a value that may be a name or an ARN is `AwsArnUtils.regionIfArn`. A request
  routed to another Region takes it through `RequestContext.applyRegion`, which sets that Region's
  partition with it. IAM and STS principals go through `AwsArnShapes`:
  `roleName`, `isIamUser`, `isAccountRoot`, `assumedRoleToRoleArn`.
- A regionless ARN (IAM, STS, CloudFront, Organizations, an S3 bucket) never goes through
  `Arn.of(service, "", ...)`, which silently means `aws`: use `RegionResolver.buildGlobalArn`
  for the request's partition, or `Arn.global(partition, ...)` with the resource's own
  (`AwsRegions.partitionFor(region)` for a bucket or a stack's region).
- Never compare a partition with a literal: `"aws".equals(arn.partition())` is commercial-only
  logic that fails silently in every other partition. Compare with the partition the resource
  belongs to, `AwsRegions.partitionFor(region)` for a regional resource or the stored ARN's own
  partition for a global one, and accept any published partition with `AwsPartitions.find(...)`
  when only the shape matters. `"aws"` as an account (managed policies) or a command name is not
  a partition: end that line with `// partition-literal: <reason>`.
- A service principal is `ServicePrincipals.of("<service>")`, never a literal: it is
  `<service>.amazonaws.com` in every partition, and `ServicePrincipals.canonical` folds the
  legacy per-partition forms a policy may still use before matching.
- A literal that is genuinely partition-invariant (an XML namespace URI, an S3 canned-ACL
  grantee URI) goes in `tools/partition/allowlist.yaml` with a reason, or ends its line
  with `// partition-literal: <reason>`. Both are printed by `make partition-audit`. An allowlist
  pattern is matched against the line without its comments. A line that trips several categories
  can excuse one and leave the rest counted: `// partition-literal[arn-regex]: <reason>`. A
  validation pattern quoted verbatim from the AWS model is excused that way, with the model
  member as the reason.
- Tests are not scanned; only assert a partition-dependent value when the test is about
  partitions.

## XML / JSON Rules

- Use `XmlBuilder` for XML responses
- Use `XmlParser` for XML parsing; do not use regex
- Use `AwsNamespaces` constants
- JSON errors must follow AWS error structures
- Types returned directly from controllers must remain compatible with native-image reflection requirements

---

## Storage Rules

Supported storage modes:

- `memory`
- `persistent`
- `hybrid`
- `wal`

Rules:

- Always use `StorageFactory`
- Do not instantiate storage implementations directly inside services
- Respect lifecycle hooks for load and flush behavior

Important nuance:

Configuration interfaces may declare fallback defaults, but `application.yml` defines effective runtime behavior. Treat repository YAML as the source of truth unless a task explicitly changes configuration semantics.

When adding storage-related behavior:

1. Update `EmulatorConfig`
2. Update main `application.yml`
3. Update test `application.yml`
4. Wire through `StorageFactory`
5. Verify lifecycle integration

---

## Configuration Rules

Configuration lives under `floci.*`.

When adding config:

1. Add it to `EmulatorConfig`
2. Add it to main `application.yml`
3. Add it to test `application.yml` if needed
4. Update documentation if user-facing
5. Follow `FLOCI_*` environment variable conventions

Critical areas:

- `base-url`
- `hostname`
- region and account defaults
- port ranges
- persistence paths
- Docker networking

---

## Build & Run

    ./mvnw quarkus:dev
    ./mvnw test
    ./mvnw clean package
    ./mvnw clean package -DskipTests

`make help` lists the Makefile shortcuts. The native binary and image: `make native`
then `make native-image` (CI's flags, staged in `native/<arch>/`), `make native-host` for a
binary built on this machine with the installed GraalVM, `make native-up` to run the image,
`make compat SUITES="sdk-test-java compat-cdk"` for compatibility suites against it.

### Focused tests

    ./mvnw test -Dtest=SsmIntegrationTest
    ./mvnw test -Dtest=SsmIntegrationTest#putParameter

---

## Compatibility Project

Compatibility test suite: `./compatibility-tests/`

Guidelines:

- Prefer AWS SDK clients over raw HTTP for management-plane validation
- Use this suite when changes may affect real SDK behavior

---

## Testing Rules

### Conventions

- Unit tests: `*ServiceTest.java`
- Integration tests: `*IntegrationTest.java`
- Nightly checks: `*NightlyIntegrationTest.java`, for a check too heavy for every pull request's shards
  (multi-gigabyte images, long runs). It skips unless the JVM has `-Dnightly.checks.enabled=true`, which
  `.github/workflows/nightly-checks.yml` sets once a day and on a pull request that adds or changes one.
  Its images go in `.github/ci/prefetch-images.sh` keyed on its own class name, which only that
  workflow's list carries
- Plain test classes (no `@QuarkusTest`) run four at a time in CI, in a Surefire pass before the
  Quarkus classes. A plain class that opens a socket declares `@ResourceLock(ParallelLocks.PORTS)`:
  the default mode when it releases a port and binds or dials it later (`FreePorts`, a port expected
  to refuse), `mode = ResourceAccessMode.READ` otherwise. A READ class binds its listeners to the
  loopback address (`new ServerSocket(0, 50, InetAddress.getLoopbackAddress())`): on macOS another
  class can bind 127.0.0.1 on a wildcard listener's port and take its loopback connections. A plain
  class that starts a child process declares it in READ mode too: until the child execs it holds a
  copy of every socket the JVM has open, so a listener closed meanwhile keeps its port bound. A plain class that builds the
  `EmulatorConfig` mapping with a `SmallRyeConfigBuilder` declares
  `@ResourceLock(ParallelLocks.CONFIG_MAPPING)`. `ParallelLocksInventoryTest` enforces these. A class
  that shares other process-wide state takes a lock named in `ParallelLocks` (`TLS_CONFIG` for
  `TlsConfigSource`)
- Docker end-to-end checks: `*DockerNightlyIntegrationTest.java`, for an integration test that starts
  real containers (a k3s node, a database engine, a sidecar, a task) and takes more than a few seconds.
  It runs in the nightly workflow, and also on a pull request whose change it can reach: its service's
  `src/main` package, a service it imports, its image setting, a `core/common/docker` class its service uses,
  or a test helper it names.
  `.github/ci/select-nightly-checks.sh` picks them and its header lists the rules; a check that exercises
  another service without importing it goes in that script's `CONSUMERS`, and one that imports a service only
  to set itself up can go in its `SETUP_ONLY`. Keep a fast container smoke test of the same path in the shards
  when one exists
- Prefer package-private constructors for testability
- Integration tests may use ordered execution when stateful behavior requires it

### Expectations

- Test any behavior affecting AWS compatibility
- Do not rely only on manual HTTP testing
- Prefer SDK-based validation where possible

### When touching protocol behavior

If a change affects request parsing, response shape, error handling, persistence semantics, URL generation, or service enablement:

1. Add or update automated tests
2. Prefer SDK-based verification where possible
3. Check compatibility across alternate protocol paths
4. Document intentional deviations clearly

---

## Error Handling

- Services should throw `AwsException`
- Query and REST XML flows should use `AwsExceptionMapper`
- JSON 1.1 flows should return structured AWS error responses where required
- Controller return types must remain reflection-safe

---

## Service Implementation Pattern

When adding functionality:

1. Identify the AWS protocol
2. Reuse an existing service pattern
3. Keep controllers thin
4. Use `AwsException` for domain errors
5. Reuse shared utilities
6. Update config, storage, docs, and tests together
7. Validate behavior against AWS SDK expectations

---

## Adding a New AWS Service

1. Create a package under `services/<svc>/` with a Controller or protocol-specific handler,
   a Service, and `model/`
2. Add a `<Svc>ServiceConfig` interface and its accessor on `ServicesConfig` in `EmulatorConfig`
3. Add one `descriptor(...)` entry in `ResolvedServiceCatalog`. This is the registration point;
   `ServiceRegistry` only reads the catalog and has no registration API
4. Add `floci.services.<key>.enabled` to both `src/main/resources/application.yml` and
   `src/test/resources/application.yml`
5. JSON 1.1 only: inject the `<Svc>JsonHandler` in `AwsJson11Controller`
6. Obtain storage through `StorageFactory` and implement `Resettable`. A `Resettable` or
   `ContainerTeardown` also implements `AccountPurgeable`, which removes what the service keeps
   outside its storage for one account when Organizations permanently closes it, or gets a row with a
   reason in `src/test/resources/account-purge/exemptions.tsv`; `AccountPurgeInventoryTest` fails
   until one of the two exists
7. List any static `Random` or `SecureRandom` field under `--initialize-at-run-time` in
   `application.yml`, and read no configuration in a static initializer: most run while the
   native image is built
8. Check every timestamp member you emit for a `TimestampFormatTrait` before using the
   epoch-seconds idiom. It is the awsJson1.1 default, but a model can override it per
   member, and the mismatch is invisible to the AWS CLI because botocore coerces the
   value, while strict SDKs (Go, Java) reject the whole response. `javap -c` on the SDK
   model class shows the traits on each `SdkField`
9. Add `<Svc>ServiceTest` and `<Svc>IntegrationTest`
10. If the service mints ARNs or AWS hosts (`buildArn`, `Arn.of`, `new AwsArnUtils.Arn`, `dnsSuffixFor`, `AwsEndpoints`,
   or a `"arn:" + ...` concatenation),
   add a case to `PartitionCrossServiceSmokeIntegrationTest` and its `COVERED_PACKAGES`, or a row
   with a reason to `src/test/resources/partition/smoke-exemptions.tsv`;
   `PartitionSmokeInventoryTest` fails until one of the two exists
11. Document it: `docs/services/<svc>.md`, a `mkdocs.yml` nav entry, a Service Matrix row in
   `docs/services/index.md`, and a row in the README category table
12. Register the handler in `tools/docs/services.yaml`, then run `make docs-sync` and
    `make docs-check`
13. Add a `TestFixtures` client factory and a `<Svc>Test` in `compatibility-tests/sdk-test-java`

---

## Adding a CloudFormation Resource Type

**Every type is served by a per-service provisioner under
`services/cloudformation/provisioners/`.** `CfnResourceDispatcher` only routes a resource to
the registry and stubs what nothing serves; never add type-specific code to it.

1. Add the type to the existing `<Service>CfnProvisioner`, or create one:
   `@ApplicationScoped`, injecting only the service it wraps. CDI discovery via
   `CloudFormationResourceRegistry` handles registration: no manual wiring, but a
   missing `@ApplicationScoped` silently means the type is never provisioned.
2. `resourceTypes()` lists the `AWS::*` types; `provision(resource, props, ctx)`
   does the work, switching on `resource.getResourceType()` when it serves several.
3. Set **both** reference mechanisms. They are separate:
   - `resource.setPhysicalId(...)` backs `Ref`
   - `resource.getAttributes().put(...)` backs `Fn::GetAtt`, one entry per attribute
   Omitting an attribute does not fail; `Fn::GetAtt` resolves to the literal
   `"LogicalId.Attr"`. Source the attribute names from the type's registry schema in
   `local/aws/cfn-resource-schemas/us-east-1/` (`readOnlyProperties`), and validate
   `required` from the same file.
4. **`provision` serves create *and* update.** On `UpdateStack` it is re-invoked with
   the prior physical id and attributes already populated on the resource. Branch with
   `ctx.isUpdate()` / `ctx.priorPhysicalId()`, not by reading the id off the resource:
   `provision` assigns the new id as it runs, so a resource-derived check flips
   mid-method.
5. Override `delete(...)` when the type has a backing delete; tolerate already-deleted
   via `CfnDeletes.safeDelete`, passing the specific "already gone" error codes. Never
   a catch-all: a real failure such as `BucketNotEmpty` must propagate so the stack
   reports `DELETE_FAILED`. When the delete needs a create-time attribute rather than
   just the physical id, override `delete(StackResource, String)`.
6. **Register in `src/test/resources/cloudformation/supported-resource-types.tsv`**
   (`type<TAB>Owner`). `CfnResourceInventoryTest` diffs that file against the
   CDI-resolved registry, so it also catches a missing `@ApplicationScoped`.
7. **Add the provisioner to `CfnProvisionerFixture.inferredProvisioners()`** when it
   takes a single service, or a fixture test naming that service silently falls through
   to the stub arm.
8. Tests: focused unit test mocking one service (`SqsCfnProvisioner`'s test is the
   pattern) plus an integration test asserting the **exact `Fn::GetAtt` keys**. An
   unmapped type is stubbed as `CREATE_COMPLETE` with a fake ARN, so asserting status
   alone cannot detect a type that was never wired. Note the engine's constructor is
   package-private, so tests in `provisioners/` mock it.
9. Run `make docs-sync` and commit the result. The resource-type table in
   `docs/services/cloudformation.md` is **generated** from the step-6 inventory; hand
   edits fail `docs-check`. Labels, ordering and notes live in
   `tools/docs/cfn_resource_types.yaml`.
10. A schema `readOnlyProperties` entry you cannot set goes in
    `src/test/resources/cloudformation/getatt-attribute-gaps.tsv` with a reason;
    `CfnSchemaCoverageTest` requires every unset attribute to be fixed or recorded.
    A new type also needs its row in `schema-surface.tsv` (same directory): run
    `make cfn-schema-surface-sync`. A provisioner arm that decides drops (reads `ctx.changes(...).dropped()`)
    records, for each writable property it reads, what a drop does in `drop-policy.tsv` (same
    directory). A writable property the provisioner never reads goes in
    `src/main/resources/cloudformation/writable-property-gaps.tsv`, which Floci reads to name it in the
    resource's stack event. Never add or delete its row by hand: run `make cfn-property-gaps-sync`.
    It writes a new row as `accepted and ignored` and keeps a reason changed afterwards: when the
    provisioner refuses the property with a ValidationError, change the reason to one starting with
    "rejected", which leaves the property out of the stack event. Check that the property of each row
    it deletes is applied, as the scan counts any mention of the name in a read.

References: `SqsCfnProvisioner` (smallest), `Ec2LaunchTemplateCfnProvisioner`
(update-in-place and replacement), `LogsCfnProvisioner` (reconcile-vs-replace update).

---

## Sidecars

A dependency too heavy for the native image (a native runtime, a large engine, another language
ecosystem) ships as a sidecar: a stateless HTTP service in its own container that Floci starts
lazily over the Docker socket. Sidecars live in
[floci-io/floci-sidecars](https://github.com/floci-io/floci-sidecars), one directory per sidecar
on the shared `sidecar-core`, and are published as `floci/floci-sidecar-<name>:<semver>` on
Docker Hub. They implement that repository's `docs/contract.md` and carry no AWS vocabulary: the
sidecar answers a generic question, Floci maps its service semantics onto the answer.

Floci-side rules:

- Never add a `sidecars/` directory to this repository, never publish a `floci/floci:<tag>-<name>`
  suffix, and never default an image to `:latest` (`ImageCacheService` never re-pulls a cached tag).
- The consuming service owns two config knobs, `<name>-image` (an exact version) and `<name>-url`
  (skip container management), and a `<Name>SidecarManager` plus `<Name>SidecarClient` pair.
  The manager extends `FlociSidecarManager` (`core.common.docker`), giving only its `Sidecar` (name,
  port, the two variables) and reading its two knobs; the shared class starts the container, reads
  the contract JSON from `/health` and fails fast on a contract-major mismatch. The client posts
  through `FlociSidecarManager.post` and maps the answer onto the service's errors.
  `CedarSidecarManager` is the smallest example.
- The sidecar releases before the Floci PR that needs it, as a final or an `X.Y.Z-rc.N` tag; the
  Floci PR pins that tag. A PR that needs an unreleased sidecar cannot pass CI.
- Tests: the client's wire contract is covered by a JDK `HttpServer` fake; one Docker-gated
  `@QuarkusTest` runs the pinned image through the real manager under its own
  `floci.docker.resource-namespace`. A Floci test imports only Floci classes; the sidecar's own
  behaviour is tested in its repository.
- A sidecar that is a stock upstream image plus a script from the classpath needs no repository
  but still goes through a manager with the same two knobs.

## Code Style

### Checkstyle

- Java code must pass `./mvnw checkstyle:check` (CI: Checkstyle). The rules live in
  `tools/checkstyle/checkstyle.xml`. Code excluded in `tools/checkstyle/suppressions.xml`
  is not checked yet, but the rules below still apply to it.

### General

- Use constructor injection
- Prefer self-explanatory code over comments
- Avoid unnecessary comments
- Always use braces in conditionals
- Never leave a `catch` block empty. If an exception is intentionally tolerated, log it with enough context to diagnose it later.
  When swallowing really is correct and logging would be noise, name the variable
  `ignored` or `expected` and say in a comment why it is safe. A bare
  `catch (Exception e) {}` is never acceptable.
- Follow existing project patterns
- Use modern Java features only when they improve clarity

### Types and names

- **Do not use `var`. Write the explicit type.** Floci reproduces AWS wire
  contracts, so the concrete type at a call site is usually the thing under
  review: whether a value is a `LinkedHashMap` or a `Map`, an AWS model type or a
  JDK one, is exactly what a reviewer needs to see. This covers local
  declarations, enhanced-for (`for (Tag tag : tags)`), classic for-init, and
  try-with-resources. The one exception is a record deconstruction pattern
  (`case Node(var left, var right) ->`), where naming the component types is pure
  noise.
- **Import the classes you use. Do not write fully-qualified names inline.**
  `new ArrayList<>()`, never `new java.util.ArrayList<>()`. Qualify inline only for
  a genuine name clash inside one file: import the type used more often, qualify the
  other, and leave a short comment naming the clash. Checkstyle (`NoFqcn`) enforces
  this except in the files listed in `tools/checkstyle/suppressions.xml`.

### Imports

- No wildcard imports in `src/main`. Static wildcards stay fine in tests, where
  `Assertions.*`, `Mockito.*` and `Matchers.*` are the established idiom.
- Import order: non-`java`/`javax` imports, then `javax.*`, then `java.*`, then
  static imports. Alphabetize each group. Separate the non-JDK, JDK, and static
  sections with a blank line; no blank line is needed between `javax` and `java`.
  This follows IntelliJ's default layout and is enforced by Checkstyle.

### Conventions the codebase already follows

Written down so they stay true. New code should match them without thinking.
A handful of files predate them; a violation you find in the tree is a straggler,
not a precedent.

- 4-space indentation, K&R braces. Never indent with a tab.
- JBoss Logging, in a field named `LOG`, using the parameterized `...v()` form.
  No string concatenation in log calls.
- No `printStackTrace`, anywhere. No `System.out` or `System.err` in `src/main`; the
  one exception is the CLI entry point `io.floci.aws.tools.ami.AmiImageTool`,
  where stdout is the program's output. A few tests print a failure repro just before
  failing, which is the only good reason to print from a test: an assertion message
  usually says it better.
- `java.time` for everything Floci owns. `Calendar` and `SimpleDateFormat` appear
  nowhere and must not be introduced. A `Date` survives only at a third-party boundary
  that forces one: the BouncyCastle certificate builder, the JAX-RS
  `HttpHeaders.getDate()` override, and JDBC's `java.sql.Date` in the RDS Data mapper.
  Convert at that boundary with `Date.from(instant)` and keep `java.time` on Floci's
  side of it.
- Constructor injection in `src/main`. Field injection is fine in tests, and
  `Instance<T>` field injection is a legitimate CDI pattern.
- `Optional` as a return type, and never as a field: there are none, keep it that way.
  It reaches a parameter only where a Quarkus `@ConfigProperty Optional<T>` is threaded
  through; do not introduce it as a parameter for anything else.
- Switch expressions over switch statements. Pattern-matching `instanceof` over
  cast-after-check.
- `AwsException` for domain errors.
- `final` on service fields, but not on locals or parameters.

### Tests

These describe `src/test`. `compatibility-tests` is a separate module with the opposite
idiom, AssertJ and `@DisplayName` in nearly every file. Follow the module you are in.

- Name test methods either as a camelCase sentence (`putAndGetFromMemory`) or as
  `method_scenario_expectation`. Both are established. `testX` names are common in
  older tests and are not the pattern to copy.
- JUnit 5 assertions with Hamcrest and RestAssured matchers. AssertJ is a declared test
  dependency, used by the Lambda launcher tests; prefer the established matchers
  everywhere else.
- `@DisplayName` is not used here. The method name carries the intent.

---

## Documentation Style

- No em-dashes anywhere, in any content. Use colons, commas, or periods.

## Logging

- Use JBoss Logging
- Keep logs structured
- Avoid noisy logs in hot paths

---

## Pull Request Guidelines

- Keep changes focused
- Avoid unrelated refactors
- Preserve behavior unless the task explicitly requires change
- Update docs when necessary
- Explain missing tests when behavior changed but no automated coverage was added

Conventional commits:

- `feat:`
- `fix:`
- `perf:`
- `docs:`
- `chore:`

Do not add `Co-Authored-By` trailers for AI tools in commit messages. Keep attribution limited to human contributors.

---

## Release Awareness

- Changes merged into `main` do not automatically imply a stable release
- Releases are cut from `main` via the "Release Cut" workflow (`workflow_dispatch`
  on `.github/workflows/release-cut.yml`), which runs semantic-release: it bumps
  `pom.xml`, writes `CHANGELOG.md`, commits, tags, and creates the GitHub Release
- `release/x.y.x` branches are retired for now
- Tags still trigger the publishing workflows (`release.yml`)

Treat release workflows as critical infrastructure.

---

## Agent Workflow

### Before editing

1. Identify service and protocol
2. Locate an existing implementation to mirror
3. For infrastructure code, check floci-core first ([Shared Code](#shared-code-floci-core))
4. Check config impact
5. Check storage impact
6. Check documentation impact
7. Define the minimal useful test plan

### Before finishing

1. Run relevant tests
2. Validate protocol behavior
3. Ensure no custom endpoints were introduced
4. Verify config and docs updates

---

## Common Mistakes

- Creating non-AWS endpoints
- Bypassing `StorageFactory`
- Changing wire formats without tests
- Forgetting YAML updates
- Producing inconsistent URLs or ARNs
- Testing only with raw HTTP
- Introducing unnecessary new patterns
- Writing infrastructure code that floci-core already has
- Adding type-specific code to `CfnResourceDispatcher` instead of a per-service
  provisioner
- Setting a CloudFormation resource's physical id but not its `Fn::GetAtt`
  attributes (they are two separate mechanisms, and the miss is silent)
- Hand-editing the resource-type table in `docs/services/cloudformation.md`, which is
  generated, run `make docs-sync` instead
- Adding a CloudFormation provisioner without a row in
  `supported-resource-types.tsv` or an entry in `CfnProvisionerFixture`, either of
  which leaves a type quietly served by the stub arm

---

## Human Handoff

If behavior is unclear:

1. Prefer AWS behavior
2. Then existing Floci behavior
3. Then compatibility test expectations

If a task would require broad architectural changes, stop and surface the tradeoffs instead of refactoring across services blindly.
