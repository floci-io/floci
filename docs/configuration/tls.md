# TLS / HTTPS

Floci supports optional TLS, enabling `https://` for all REST/JSON/Query endpoints and `wss://` for WebSocket connections. Both HTTP and HTTPS are served simultaneously (LocalStack parity).

## Quick Start

```bash
docker run -e FLOCI_TLS_ENABLED=true -p 4566:4566 floci/floci:latest
```

Then point your SDK at `https://localhost:4566` and trust Floci's local CA in the processes that talk to it. Every certificate Floci issues (its HTTPS endpoint, every ACM certificate and every IoT device certificate) chains to that one CA. With TLS on, `GET /_floci/tls-cert` serves the same PEM as `application/x-pem-file`, at the path every Floci emulator uses (see [Control-Plane Endpoints](endpoints.md)):

```bash
curl -s http://localhost:4566/_floci/ca.pem -o floci-root-ca.pem

# AWS CLI and every AWS SDK
export AWS_CA_BUNDLE=$PWD/floci-root-ca.pem
aws --endpoint-url https://localhost:4566 sts get-caller-identity

# Node.js (appends to the built-in roots)
export NODE_EXTRA_CA_CERTS=$PWD/floci-root-ca.pem

# curl, Python, Go on Linux (replaces the default roots for that process only)
export SSL_CERT_FILE=$PWD/floci-root-ca.pem
```

Prefer these per-process variables, and scope them to the shell or the tool (a `.envrc`, a compose `environment:` block) that needs them. They cannot affect anything else on the machine.

The download above is plain HTTP and carries no proof of who sent it, which is fine on loopback and nowhere else. For a client on another host, or over a network you do not control, copy the file out of band instead: read `{persistent-path}/tls/floci-root-ca.crt` from Floci's volume, or `docker cp` it out of the container. Either way, compare the fingerprint before trusting it. Floci logs it at startup as `TLS: ... SHA256 fingerprint AB:CD:...`, and the file's fingerprint is:

```bash
openssl x509 -in floci-root-ca.pem -noout -fingerprint -sha256
```

Installing the CA into the operating system trust store (macOS `security add-trusted-cert`, Linux `update-ca-certificates`) also works and is what Safari, Chrome and Go on macOS need, but understand what it does: every process on the machine then trusts anything signed by the key in `{persistent-path}/tls/floci-root-ca.key`. Keep that file private, treat the CA as a dev-machine secret, and remove it from the store when you stop using Floci:

```bash
# macOS login keychain; remove later with: security delete-certificate -c "Floci Local CA"
security add-trusted-cert -r trustRoot -k ~/Library/Keychains/login.keychain-db floci-root-ca.pem
```

Disabling verification (`--no-verify-ssl`, `verify=False`, `NODE_TLS_REJECT_UNAUTHORIZED=0`) still works but is no longer needed.

## Configuration

| Environment Variable | Default | Description |
|---------------------|---------|-------------|
| `FLOCI_TLS_ENABLED` | `false` | Enable TLS/HTTPS on the server |
| `FLOCI_TLS_CERT_PATH` | *(unset)* | Path to PEM certificate file |
| `FLOCI_TLS_KEY_PATH` | *(unset)* | Path to PEM private key file |
| `FLOCI_TLS_EXTRA_CA_PATH` | *(unset)* | PEM file of extra CA certificates Floci's own outbound HTTPS clients trust, with TLS on or off. See [Trusting Your Own CAs for Outbound Calls](#trusting-your-own-cas-for-outbound-calls) |
| `FLOCI_TLS_SELF_SIGNED` | `true` | Auto-generate a server certificate signed by Floci's local CA when no cert/key paths provided |

The HTTPS listener accepts TLS 1.3 and TLS 1.2 by default, matching
[AWS's TLS 1.2 minimum](https://aws.amazon.com/blogs/security/tls-1-2-required-for-aws-endpoints/).
TLS 1.0 and TLS 1.1 are not enabled by default. To require TLS 1.3 only, set
`QUARKUS_TLS_PROTOCOLS=TLSv1.3`. An explicit [Quarkus TLS registry protocol setting](https://quarkus.io/guides/tls-registry-reference#tls-protocol-versions)
(`quarkus.tls.protocols`) takes precedence; otherwise the listener inherits the legacy
`quarkus.http.ssl.protocols` setting, including `QUARKUS_HTTP_SSL_PROTOCOLS`. The selected
protocols are retained when the server certificate is reloaded.

With TLS enabled, the proxy that accepts HTTP and HTTPS on Floci's ports listens on `QUARKUS_HTTP_HOST` (`127.0.0.1` by default). As without TLS, any address outside loopback also needs `FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE=true`; see [Network Exposure](./environment-variables.md#network-exposure).

The proxy preserves the accepted client's socket address in an in-process connection registry
before forwarding bytes to a loopback backend. Internal consumers can resolve it using the
backend's exact remote and local address/port tuple. Unregistered connections retain their
observed peer. On an ordinary close, entries remain until buffered traffic has drained through
both pipes. Forwarding failures and proxy shutdown remove them immediately; delayed cleanup
cannot remove a newer connection using the same tuple. Forwarding
headers do not populate this registry. SNI pins hold only the selected route; the ELBv2
data plane resolves the accepted client from this same registry for forwarding and access logs.
A request's source address resolves through it too, so CloudTrail's `sourceIPAddress`, S3 server
access logs, a Lambda function URL event's `requestContext.http.sourceIp`, the client address a Lambda Web Function's
app gets in `X-Forwarded-For`, CloudFront's viewer address
(`X-Forwarded-For`, `CloudFront-Viewer-Address`, a signed URL's or cookie's `AWS:SourceIp`), the address of an IoT MQTT client
over WebSocket (`GetConnection`, the connected lifecycle event, a custom authorizer's `aws:SourceIp`) and the EKS private
endpoint's caller lookup see the client the proxy accepted rather
than loopback. IAM enforcement and S3 bucket policies read it as `aws:SourceIp`
([IAM](../services/iam.md)).

## Local CA and Server Certificate

When `FLOCI_TLS_ENABLED=true` and no custom certificate is provided, Floci keeps a local root CA at `{persistent-path}/tls/floci-root-ca.crt` (key `floci-root-ca.key`, owner-only) and issues its server certificate `floci-server.crt` from it at startup. The server certificate:

- Is persisted to `{persistent-path}/tls/` and reused across restarts
- Includes `localhost`, `127.0.0.1`, `0.0.0.0`, `*.localhost`, `localhost.floci.io`,
  `*.localhost.floci.io`, `*.execute-api.localhost.floci.io`,
  `*.execute-api.localhost.localstack.cloud`, `*.cloudfront.localhost.floci.io`,
  `*.cloudfront.localhost`, and `*.dkr.ecr.<region>.localhost.floci.io` for every advertised
  AWS region as Subject Alternative Names (SANs)
- Automatically includes custom hostnames from `FLOCI_HOSTNAME`, `FLOCI_BASE_URL` and `FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS` in the SANs
- Is regenerated when hostname configuration changes between restarts, or when it was not issued by the current CA

The CA key is created once and never rotates on its own. On the first start after upgrading from a version whose CA lacks X.509 key identifiers, Floci reissues the CA certificate with the same key and validity period, then reissues the server certificate. The CA certificate's fingerprint changes, so clients using a previously downloaded CA file must import the current `ca.pem` again. ACM and IoT certificates issued before the upgrade are not rewritten; reissue them if a strict client must verify them. If the CA files are missing, corrupt or do not match each other, Floci generates a new CA and key, logs a warning, and reissues the server certificate; clients then need the new `ca.pem`.

### Custom Hostname Support

If you set `FLOCI_HOSTNAME` or use a custom host in `FLOCI_BASE_URL`, the server certificate automatically includes those hostnames in its SANs. This is essential for Docker Compose setups where containers reference Floci by service name:

```yaml
services:
  floci:
    image: floci/floci:latest
    environment:
      FLOCI_TLS_ENABLED: "true"
      FLOCI_HOSTNAME: floci
    ports:
      - "4566:4566"

  app:
    environment:
      AWS_ENDPOINT_URL: "https://floci:4566"
      AWS_CA_BUNDLE: /floci/floci-root-ca.pem
```

The generated certificate will include `floci` in its SANs, so TLS validation succeeds when `app` connects to `https://floci:4566`. Fetch `ca.pem` from Floci into `app` (an entrypoint `curl`, or a shared volume mounted from `{persistent-path}/tls/`) so the bundle path above exists.

### Custom Domains Learned at Runtime

A wildcard SAN matches one label only, so `*.localhost.floci.io` covers `api.localhost.floci.io` but not `api.dev.localhost.floci.io`. For names like that, Floci can add an exact hostname to the server certificate while it runs: the certificate is reissued by the local CA with the same key and the new name, and the HTTPS listener switches to it at once. No restart, no new CA, nothing new for clients to trust. Learned names are recorded in `{persistent-path}/tls/floci-server.metadata.json`, so they survive restarts and a regeneration after a `FLOCI_HOSTNAME` change; `POST /_floci/state/reset` drops them. Deleting the resource does not, so with persistent storage the certificate grows with every new domain or Amplify app until a reset. A resource made while TLS was off is not added when TLS is turned on: update it, or create it again.

Only a name under a local suffix is accepted: `localhost`, `localhost.floci.io`, `localhost.localstack.cloud`, `FLOCI_HOSTNAME`, the `FLOCI_BASE_URL` host, and every `FLOCI_DNS_EXTRA_SUFFIXES` entry. Any other name is refused with a warning, so a Floci certificate can never cover a public name. This only applies to the generated certificate; a user-provided one is never changed.

Names are added by the custom domain operations: API Gateway `CreateDomainName`, IoT Core `CreateDomainConfiguration` with a `domainName`, Cognito `CreateUserPoolDomain` with a `CustomDomainConfig`, and Amplify `CreateDomainAssociation` and `UpdateDomainAssociation`. Amplify `CreateBranch` adds `*.<appId>.amplifyapp.localhost.floci.io` and `*.<appId>.amplifyapp.localhost`, which cover every branch of the app. Amplify Gen 3 `CreateDeployment` adds `*.amplify.localhost.floci.io` and `*.amplify.localhost`. EventBridge V2 `CreateEventSource` and `DescribeEventSource` add `*.c01.events-webhook.<region>.<host>`, which covers every webhook source of that Region. The AWS operation succeeds either way; a name outside the local suffixes, or a reissue that fails, is logged as a warning.

### Containers Floci Launches

Every container Floci launches, from Lambda functions and ECS or Batch tasks to the Docker backends behind RDS, ElastiCache, MWAA and Flink, and the Kubernetes Lambda pods, receives a CA bundle (normally `/etc/floci-ca-bundle.pem`): the public root CAs the Floci JVM trusts, followed by the Floci CA (or your certificate file when you provide one). `SSL_CERT_FILE`, `CURL_CA_BUNDLE`, `REQUESTS_CA_BUNDLE`, `NODE_EXTRA_CA_CERTS` and `AWS_CA_BUNDLE` point at it, so curl, Python, Node.js, Go, the AWS CLI and the AWS SDKs that read `AWS_CA_BUNDLE` reach both Floci and public HTTPS sites with no setup in the workload. A variable you set on the function or task definition wins over the injected one. The JVM ignores all of these variables, so a Java workload still needs its own trust store, as shown under SDK Configuration Examples. Floci writes one beside the bundle, `{persistent-path}/tls/floci-ca-bundle.p12` (PKCS12, no password), with the same certificates. Lambda functions on a Java runtime or from a container image (in Docker), ECS tasks, Batch jobs, Flink applications, and EMR steps, bootstrap actions and EMR Serverless job runs in the `docker` runner mode receive this store. Every JVM in them uses the path in the injected `JAVA_TOOL_OPTIONS`, saying so on its standard error (`Picked up JAVA_TOOL_OPTIONS: ...`). Floci's option gives only the store's path (`-Djavax.net.ssl.trustStore`) and comes ahead of the options the function, task or image sets, so a trust store a workload names itself replaces it, with that store's own type and password. The bundle is written to `{persistent-path}/tls/floci-ca-bundle.pem` at startup; when it is missing, or when an image has no `/etc` to copy it into, the container starts without the variables and Floci logs a warning. Floci trusts the same bundle when it fetches a JWT issuer's keys for an HTTP API authorizer or an AppSync OIDC provider, so an issuer it serves itself, a Cognito user pool for one, verifies over HTTPS.

For an ECS task with `readonlyRootFilesystem`, Floci puts the PEM bundle and, when needed, the Java trust store in a dedicated read-only Docker volume. Use the injected environment variables to locate them. ECS removes the named volume during task teardown.

A Lambda function on a managed runtime (Python, Node.js, Java, Ruby, .NET), launched in Docker, is given Floci's endpoint over HTTPS: `AWS_ENDPOINT_URL` and `FLOCI_ENDPOINT` name `https://<host>:<port>`, so the SDK calls Floci as it calls AWS, and a URL it presigns is `https://`, which a page served over HTTPS can use. That holds only when the function trusts Floci's CA and the server certificate names the host the function reaches Floci by (`localhost.floci.io`, `FLOCI_HOSTNAME`, or the Docker host). The endpoint stays `http://` when:

- the certificate does not name that host, such as an IP from `FLOCI_DOCKER_HOST_OVERRIDE`;
- the bundle could not be copied into the container, or a Java runtime's trust store could not;
- the function sets one of the variables above, or names its own trust store in `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS` or `_JAVA_OPTIONS`, or a configured Java runtime image names one there;
- the function uses a custom runtime (`provided.al2`, `provided.al2023`) or a container image, whose binary may read none of these variables;
- the function runs on the process launcher or on Kubernetes.

A function that sets `AWS_ENDPOINT_URL` itself keeps its own value, even when it names Floci over `http://`. Every other container Floci launches keeps the endpoint over `http://`.

## User-Provided Certificates

To use your own certificate (e.g., from a corporate CA or mkcert):

```bash
docker run \
  -e FLOCI_TLS_ENABLED=true \
  -e FLOCI_TLS_CERT_PATH=/certs/server.crt \
  -e FLOCI_TLS_KEY_PATH=/certs/server.key \
  -v ./certs:/certs:ro \
  -p 4566:4566 \
  floci/floci:latest
```

When custom certificate paths are provided, `FLOCI_TLS_SELF_SIGNED` is ignored and the HTTPS server uses your certificate; no server certificate is generated. `GET /_floci/ca.pem` then returns a PEM bundle: the certificates in your certificate file first (a private key kept in that file is never served), then Floci's local CA, which is created on first use and signs the certificates Floci itself issues (IoT device certificates). Put the CA or the full chain in your certificate file if clients fetch their trust anchor from Floci; a bare leaf only lets them pin that one certificate.

## Trusting Your Own CAs for Outbound Calls

Some calls go out from Floci itself: an EventBridge API destination delivering an event, SNS posting to an HTTPS subscription, an API Gateway HTTP or HTTP_PROXY integration calling its backend, a Step Functions HTTP Task calling its endpoint, or Floci fetching a JWT issuer's keys. When the endpoint's certificate is issued by a private or corporate CA, Floci refuses it by default, because Floci trusts only the root CAs built into its Java runtime. Floci does not read the operating system's trust store, so adding the CA there (`update-ca-trust`, `update-ca-certificates`) has no effect.

Point `FLOCI_TLS_EXTRA_CA_PATH` (config key `floci.tls.extra-ca-path`) at a PEM file holding those CA certificates:

```yaml
services:
  floci:
    image: floci/floci:latest
    ports: ["4566:4566"]
    environment:
      FLOCI_TLS_EXTRA_CA_PATH: /certs/corp-root-ca.pem
    volumes:
      - ./certs/corp-root-ca.pem:/certs/corp-root-ca.pem:ro
```

- It works whether or not `FLOCI_TLS_ENABLED` is set. Floci does not need to serve HTTPS itself.
- The CAs are added to what Floci already trusts: the JVM's root CAs, and Floci's own CA when TLS is enabled. Public endpoints keep working.
- Floci's own clients that use them: EventBridge API destination delivery, SNS HTTPS subscriptions (the subscription confirmation and notification delivery), API Gateway HTTP and HTTP_PROXY integrations (REST, HTTP and WebSocket APIs), Step Functions HTTP Tasks, and the JWT issuer fetch for HTTP API JWT authorizers and AppSync OIDC providers.
- Containers Floci launches do not receive these CAs. Their injected `SSL_CERT_FILE` points to the container bundle described in [Containers Floci Launches](#containers-floci-launches); a workload that calls such an endpoint itself configures its own CAs.
- The file may hold several certificates. A private key kept in it is ignored.
- A file that is missing, unreadable, or holds no certificate stops Floci at startup with a message naming the path, however the setting is given.

## WebSocket (wss://)

When TLS is enabled, WebSocket connections automatically use `wss://`:

```
wss://localhost:4566/ws/{apiId}/{stage}
```

No additional configuration is needed: Vert.x handles TLS at the transport layer transparently.

## MQTT over TLS (8883)

When TLS is enabled, the IoT MQTT broker also listens on port 8883 with the same certificate as the HTTPS endpoint, hostnames learned at runtime included. Devices connect with `ssl://` trusting `ca.pem`; see [IoT Core](../services/iot.md#mqtt-over-tls). Devices that take the hostname from `DescribeEndpoint` and add their own port need `FLOCI_SERVICES_IOT_ENDPOINT_ADDRESS`, see [Endpoint address](../services/iot.md#endpoint-address).

## SDK Configuration Examples

With `AWS_CA_BUNDLE` set as in Quick Start, no SDK needs code changes. The examples below trust the CA in code instead, for processes whose environment you do not control.

### AWS SDK for JavaScript v3

```typescript
import { STSClient } from '@aws-sdk/client-sts';
import { NodeHttpHandler } from '@smithy/node-http-handler';
import https from 'node:https';
import { readFileSync } from 'node:fs';

const client = new STSClient({
  endpoint: 'https://localhost:4566',
  region: 'us-east-1',
  credentials: { accessKeyId: 'test', secretAccessKey: 'test' },
  requestHandler: new NodeHttpHandler({
    httpsAgent: new https.Agent({ ca: readFileSync('floci-root-ca.pem') }),
  }),
});
```

Or set the environment variable globally:

```bash
NODE_EXTRA_CA_CERTS=$PWD/floci-root-ca.pem npx vitest run
```

### AWS SDK for Java v2

```java
SdkHttpClient httpClient = ApacheHttpClient.builder()
    .tlsTrustManagersProvider(() -> {
        try {
            var ca = CertificateFactory.getInstance("X.509")
                .generateCertificate(Files.newInputStream(Path.of("floci-root-ca.pem")));
            var trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            trust.setCertificateEntry("floci", ca);
            var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trust);
            return factory.getTrustManagers();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    })
    .build();

StsClient sts = StsClient.builder()
    .endpointOverride(URI.create("https://localhost:4566"))
    .httpClient(httpClient)
    .build();
```

### Python (boto3)

```python
import boto3

client = boto3.client(
    'sts',
    endpoint_url='https://localhost:4566',
    verify='floci-root-ca.pem',  # or export AWS_CA_BUNDLE
    region_name='us-east-1',
    aws_access_key_id='test',
    aws_secret_access_key='test',
)
```

## When Do I Need to Disable TLS Verification?

| Certificate type | Verification disabled? | Why |
|-----------------|----------------------|-----|
| Floci local CA (default) | **No**, once you trust `floci-root-ca.crt` (`GET /_floci/ca.pem`) | One CA covers the HTTPS endpoint and every certificate Floci issues |
| `mkcert` with local CA installed | **No** | `mkcert -install` adds its root CA to the OS trust store |
| Corporate/internal CA already trusted | **No** | Your OS or JVM already trusts the issuing CA |
| Public CA (Let's Encrypt, etc.) | **No** | Trusted by default in all runtimes |

In short: you only need to disable verification when the certificate's issuer is **not** in the client's trust chain. If you provide your own certificate via `FLOCI_TLS_CERT_PATH` and its CA is already trusted by your system, no extra client configuration is needed.

## Troubleshooting

**Certificate errors after changing `FLOCI_HOSTNAME`.**
Floci detects hostname configuration changes and regenerates the server certificate automatically. If you still see errors, delete the `{persistent-path}/tls/` directory and restart. That also creates a new CA, so re-download `ca.pem`.

**`UNABLE_TO_GET_ISSUER_CERT_LOCALLY` or `DEPTH_ZERO_SELF_SIGNED_CERT` in Node.js.**
The process does not trust the Floci CA yet. Set `NODE_EXTRA_CA_CERTS` to `ca.pem` or pass it as the agent's `ca` option as shown above.

**Java `SSLHandshakeException: PKIX path building failed`.**
Import `ca.pem` into the trust store the client uses (`keytool -importcert -file floci-root-ca.pem -alias floci -cacerts`, or a `TrustManager` built from it as shown above). For user-provided certificates from a trusted CA, this should not occur.

**`Go: x509: certificate signed by unknown authority` on macOS.**
Go on macOS ignores `SSL_CERT_FILE` and reads the keychain. Pin the CA in code with `x509.NewCertPool().AppendCertsFromPEM` (the AWS SDK for Go honours `AWS_CA_BUNDLE` regardless), or add it to the login keychain as shown in Quick Start.

**I regenerated `{persistent-path}/tls/`.**
That created a new CA. Re-download `/_floci/ca.pem` wherever you installed the old one.

**Certificate doesn't include my custom hostname.**
Ensure `FLOCI_HOSTNAME` or `FLOCI_BASE_URL` is set *before* Floci starts. The certificate is generated during startup. Check the logs for `TLS: detected custom hostnames: [...]`.
