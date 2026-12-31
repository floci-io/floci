# AWS Amplify

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/apps` (SigV4 service `amplify`)

Floci keeps Amplify Hosting's apps, branches, webhooks and backend environments, isolated by account and Region, and
runs the builds of connected apps and the deployments of manually deployed ones.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateApp` | Creates an app and derives its id, ARN and default domain. |
| `ListApps` | Lists the apps of the account and Region, in pages. |
| `GetApp` | Returns one app. |
| `UpdateApp` | Changes the settings the request sends and keeps the others. |
| `DeleteApp` | Deletes an app and its branches. |
| `GenerateAccessLogs` | Writes the visits to an app's sites to a CSV file and returns its presigned URL. |
| `CreateBranch` | Creates a branch of an app. |
| `ListBranches` | Lists the branches of an app, in pages. |
| `GetBranch` | Returns one branch. |
| `UpdateBranch` | Changes the settings the request sends and keeps the others. |
| `DeleteBranch` | Deletes a branch. |
| `CreateDomainAssociation` | Connects a custom domain to branches of an app. |
| `ListDomainAssociations` | Lists the custom domains of an app, in pages. |
| `GetDomainAssociation` | Returns one custom domain with its DNS records and status. |
| `UpdateDomainAssociation` | Changes the settings the request sends and keeps the others. |
| `DeleteDomainAssociation` | Disconnects a custom domain and removes its records from Route 53. |
| `CreateWebhook` | Creates a webhook for a branch of an app. |
| `ListWebhooks` | Lists the webhooks of an app, in pages. |
| `GetWebhook` | Returns one webhook. |
| `UpdateWebhook` | Changes the branch or the description of a webhook. |
| `DeleteWebhook` | Deletes a webhook. |
| `CreateBackendEnvironment` | Records a Gen 1 backend environment of an app. |
| `ListBackendEnvironments` | Lists the backend environments of an app, in pages, or the one named. |
| `GetBackendEnvironment` | Returns one backend environment. |
| `DeleteBackendEnvironment` | Deletes a backend environment. |
| `CreateDeployment` | Reserves a deployment and returns the presigned URLs to upload its files to. |
| `StartDeployment` | Deploys the uploaded files, or those of a source URL, as a job. |
| `ListJobs` | Lists the jobs of a branch, newest first, in pages. |
| `StartJob` | Builds a branch of a connected app from its repository and deploys the result. |
| `GetJob` | Returns one job with its steps, and the URLs of its log and artifact. |
| `DeleteJob` | Deletes a job and its files. |
| `StopJob` | Cancels a job that is not finished. |
| `ListArtifacts` | Lists the end-to-end test artifacts of a job, which a manual deployment has none of. |
| `GetArtifactUrl` | Refuses the id, since no job has a test artifact. |
| `ListTagsForResource` | Lists the tags of an app, a branch or a webhook. |
| `TagResource` | Adds or replaces tags on an app, a branch or a webhook. |
| `UntagResource` | Removes tags from an app, a branch or a webhook. |
<!-- floci:actions:end -->

## Behavior

- Requests are checked against the constraints of the AWS model, and a request that breaks one is refused with
  `ValidationException`.
- A member without a value is answered as `null`, as AWS does. A create reports the tags of the request, and a delete
  reports none.
- A branch name can hold only letters, numbers and `/_.-`. Without a `displayName`, the branch gets its name with every
  character a host label cannot hold replaced by `-`.
- `basicAuthCredentials` is answered as a digest, never as it was sent. The credentials themselves are not stored.
- `customHeaders` is answered as the JSON list of its rules, whether it was sent as YAML or JSON.
- An app's default domain is `<appId>.amplifyapp.com`. It is derived, so a request cannot set it.
- The reserved tag `floci:override-id` on `CreateApp` pins the app id, which has to match AWS's form
  (`d[a-z0-9]+`). An ID another account or Region has already is refused, since it is in the host of the app's
  sites. The tag is not kept.
- `oauthToken` and `accessToken` are neither stored nor returned. Builds sign in to the repository with the last one
  given, see [Builds](#builds).
- An update changes only what it sends. An empty `environmentVariables` map is no change; send a variable named
  with a single space (`{" ": ""}`) to remove them all. An empty description, service role or basic auth
  credentials leaves the stored value as it is.
- `productionBranch` appears once a branch has the `PRODUCTION` stage. It reports the job that last deployed it.
- An account can hold 25 apps in a Region, and an app 50 branches and 50 webhooks, the default AWS quotas. One more
  is refused with `LimitExceededException`.
- A path-style S3 request for a bucket named `apps`, `webhooks` or `artifacts` still reaches S3, because only requests
  signed for `amplify` reach Amplify.
- A webhook belongs to its app: the branch it names need not exist, and deleting that branch leaves the webhook. Its
  URL has the shape of the AWS one and calling it starts no build.
- A backend environment is a record: no CloudFormation stack is created, deleted or checked. Its name is 2 to 10
  lowercase letters. One created without a stack name or deployment artifacts gets names derived from the app and the
  environment.
- `wafConfiguration` reports the web ACL that WAF v2's `AssociateWebACL` put on the app, at once as
  `ASSOCIATION_SUCCESS`. The web ACL has to be of the `CLOUDFRONT` scope; a regional one is refused with
  `WAFInvalidParameterException`. Deleting the app ends the association.

### Deployments

- `CreateDeployment` returns a presigned S3 URL for a zip, or one for each file of its `fileMap`. `StartDeployment` is
  refused until the files are uploaded, and has to follow within 8 hours.
- `StartDeployment` also deploys without `CreateDeployment`, from a zip in S3 or at an HTTP URL, or from an S3 prefix
  that ends in `/` and has an `index.html`.
- The files are unpacked and stored for real. A job that cannot read them ends as `FAILED`, with the reason in its step.
- A source bucket has to belong to the calling account, and a source URL must not lead to a link-local or metadata
  address.
- Every `CreateDeployment` spends a job number, even one refused because the last job is not finished.
- `totalNumberOfJobs` stays `0` for a branch that is deployed this way, as AWS reports it.
- The files of all jobs are in the bucket `floci-<account>-<region>-amplify`.

### Builds

- `StartJob` clones the app's `repository` in a container, runs its build specification there and deploys the result. It
  needs Docker. An app without a repository is refused, as on AWS.
- `amplify.yml` at the root of the repository wins over the branch's `buildSpec`, and that over the app's. The backend
  phases run first, then the frontend's, all in one shell, so a `cd` applies to the later phases too. In a monorepo,
  `AMPLIFY_MONOREPO_APP_ROOT` names the application.
- The files to deploy are in the `baseDirectory`, or in `.amplify-hosting` when that folder does not exist.
- A build gets the environment variables of the app, the branch and the build specification, in that order, and AWS's
  own, such as `AWS_APP_ID`, `AWS_BRANCH` and `AWS_COMMIT_ID`. `_BUILD_TIMEOUT` is 5 to 120 minutes, and 30 by default.
- `RELEASE` builds the branch's latest commit, or the `commitId` of the request. `RETRY` builds the commit of an old job
  in a new job.
- The `cache` paths of the build specification are kept for the branch's next build, once a build and its tests succeed.
  They go with the job that made them. A path that is absolute or leads out of the project is left out.
- With `discard-paths: yes`, all files are deployed to the root of the site. Of two with one name the later stays.
- The `test` phases run after the build, in the same container and in a shell of their own, and a failed test stops the
  deployment. `postTest` runs after a failed `test` too. They are the step `TEST` of the job. Its `testArtifactsUrl` is
  a zip of the artifacts, its `testConfigUrl` the file `configFilePath` names, and `ListArtifacts` and `GetArtifactUrl`
  give each artifact. `USER_DISABLE_TESTS` set to `true` skips the tests. AWS's build image has a browser for Cypress
  and `node:22` has none, so install one or set another image. AWS does not document the name of the step.
- A `POST` to the URL of a webhook starts a build of its branch, a job of the type `WEB_HOOK`. The URL names AWS's host,
  so send that in the `Host` header, or use `webhooks.amplify.<region>.localhost.floci.io`. Nothing is signed: the token
  in the URL authorizes the call, and a wrong one is answered with `403`. AWS does not document the answer; Floci's is
  `202` with the `jobId`.
- The log of the build is at the `logUrl` of its `BUILD` step, also when the build failed.
- AWS publishes no copy of its build image, so builds run in `node:22`, which has the tools AWS asks of a custom one. It
  is Debian, not Amazon Linux: a command that uses `yum` or `dnf` fails. Set another image with
  `FLOCI_SERVICES_AMPLIFY_DEFAULT_BUILD_IMAGE`.
- A repository on your own machine is reachable at `host.docker.internal`.
- A repository at an HTTP URL that needs a login is cloned with the `accessToken` or `oauthToken` of `CreateApp` or
  `UpdateApp`. Floci keeps the token in memory only, so give it again with `UpdateApp` after a restart. Only Git gets
  it, for the repository's own host: it is in no log, and no build command sees it. An app that changes to another
  repository needs a token for that one. AWS keeps no token either, and installs a deploy key in the repository. Floci
  changes nothing there.

### The deployed site

A branch's site is served at `<branch>.<appId>.amplifyapp.com`, where `<branch>` is the branch's `displayName`, and at
`<branch>.<appId>.amplifyapp.localhost.floci.io`, which needs no DNS setup:

```bash
curl http://main.d1a2b3c4d5e6f7.amplifyapp.localhost.floci.io:4566/
curl -H "Host: main.d1a2b3c4d5e6f7.amplifyapp.com" http://localhost:4566/
```

- Two branches can get the same `displayName`, such as `feature/a` and `feature-a`. The older one then has the host.
- The files are those of the branch's last successful deployment. A branch without one is answered with `404`.
- `/` and a path that ends in `/` serve `index.html`. `/about` serves `about.html`, or redirects to `/about/` when that
  folder has an index. A missing path without an extension is redirected to the same path with a slash, as on AWS.
- `customRules` apply from the top down: redirects (`301`, `302`), rewrites (`200`), and `404` and `404-200`, which
  apply only to a path without a file. `<*>`, named placeholders, query parameters, regular expressions and a source
  with a domain work. A redirect passes the query on unless the rule has one of its own.
- `customHeaders` are added to the paths their pattern matches. A `customHttp.yml` at the root of the deployed files
  wins over them. `Cache-Control` is set only on a `200`.
- With IAM enforcement on, a deployment from S3 needs a policy on the bucket that lets `amplify.amazonaws.com` read it
  for the branch, as the Amplify Hosting User Guide gives it. Without one it is refused with `UnauthorizedException`.
- Basic auth is enforced. A branch's own credentials win over the app's.
- A missing path that ends in `.html` is answered with `404`. AWS redirects it, to a place that is not documented.
- `GenerateAccessLogs` writes the visits to the site to a CSV file, and returns a presigned URL for it that lasts an
  hour. Its columns are those of CloudFront's standard logs, the table AWS's guide has you load the file with, under a
  row with their names. `sc-bytes` counts the body only, and fields Floci has no value for are `-`.
- The latest 10,000 visits of an app are kept, in memory, so a restart empties its logs. A request can span two weeks at
  most, and covers the last two when it names no times.
- With TLS enabled, `CreateBranch` adds `*.<appId>.amplifyapp.localhost.floci.io` and `*.<appId>.amplifyapp.localhost`
  to Floci's server certificate, so `https://` works for a client that trusts [Floci's CA](../configuration/tls.md).

### Server-side rendered apps

An app with the platform `WEB_COMPUTE` that `StartJob` built can have a server, when its build output follows the
[Amplify Hosting deployment specification](https://docs.aws.amazon.com/amplify/hosting/userguide/ssr-deployment-specification.html).
The adapters for Nuxt, Astro, SvelteKit and other frameworks write it. A manual deployment stays static, as on AWS. A
changed platform takes effect with the next job.

- `deploy-manifest.json` is checked when the job deploys, and an invalid one fails its `DEPLOY` step with the reason.
- Its `routes` lead a path to the files in `static` or to the server in `compute/default`, after `customRules` have been
  applied. A `fallback` answers a `GET` that its target has nothing for, without the request's body. A file in `static`
  has only its own path: `/about` does not serve `about.html`. `cacheControl` yields to the site's `customHeaders`.
- The server runs in a container of `node:20`, `node:22` or `node:24`, whichever its `runtime` names, and has to listen
  on port 3000. The first visitor starts it, so that request is slower, and the next deployment stops it. It needs
  Docker.
- The server is asked under the site's own host name, with `X-Forwarded-For`, `X-Forwarded-Proto` and
  `X-Forwarded-Host`. Its answer is passed on as it comes, so a streamed page works.
- A server that has exited is started again by the next request. One that does not start or fails a request is answered
  with `500`, and one that takes longer than 15 minutes with `504`.
- The environment variables of the app are for its builds and do not reach the server, as on AWS. Have a build command
  write what it needs to a file the server reads. It does get a Region, credentials ([Roles](#roles)) and
  `AWS_ENDPOINT_URL`, so that an AWS SDK reaches Floci.
- What the server writes goes to the log group `/aws/amplify/<appId>`, in a stream whose name starts with the branch.

### Custom domains

A domain association leads hosts of a domain to branches, `www` or the domain itself (an empty prefix) as well as every
other subdomain (the prefix `*`). A host of its own wins over the wildcard. Send its name in the `Host` header:

```bash
aws amplify create-domain-association --app-id "$APP_ID" --domain-name example.org \
  --sub-domain-settings prefix=www,branchName=main
curl -H "Host: www.example.org" http://localhost:4566/
```

- The records are written to the account's public Route 53 hosted zone for the domain, if it has one, and removed with
  the subdomain. A record that is already there for the name is kept, also when the domain is deleted.
- The status is worked out when it is read: `PENDING_VERIFICATION` until the certificate's record is in Route 53,
  `AWAITING_APP_CNAME` until those of the subdomains are, then `AVAILABLE`. A host is served once it is verified.
- For a domain that no public zone in Floci's Route 53 has, `FLOCI_SERVICES_ACM_VALIDATION_WAIT_SECONDS` stands in for
  the records, as it does for ACM's certificates. Its default of `0` makes such a domain `AVAILABLE` at once, and `-1`
  leaves it to Route 53 alone.
- With TLS enabled, the hosts of a domain are added to Floci's server certificate when it is created or updated, and
  that of an automatic subdomain with its branch. This is only for names under a local suffix or one in
  `FLOCI_DNS_EXTRA_SUFFIXES`; see [TLS](../configuration/tls.md).
- A domain with a certificate Amplify manages can end as `FAILED`, with the reason in its `statusReason`. Delete it and
  create it again to start over.
    - The CAA records closest to the domain, in a public zone of Floci's Route 53, have to allow Amazon a certificate for
      the domain and its wildcard.
    - The certificate's record has to be found within 48 hours, as Amplify's team
      [gives the time](https://github.com/aws-amplify/amplify-hosting/issues/3593). Floci looks for it when the domain
      is read or visited, so a later record still counts if neither happened between the 48 hours and the record.
    - `example.com` and the names in it need a review by ACM first. AWS holds back other well-known names too, which
      Floci does not.
- With `enableAutoSubDomain`, a new branch that matches a pattern gets a subdomain.
- Deleting a branch removes its subdomains.
- A `CUSTOM` certificate has to be an issued one in ACM in `us-east-1` that covers every subdomain. ACM lists
  the domain under its `InUseBy`, and refuses to delete it meanwhile. Floci serves the hosts with its own certificate.
- An app has at most 5 domains, and a domain at most 50 subdomains. A host belongs to one app at a time.

### Roles

- A build gets credentials of the app's `iamServiceRoleArn`, and none without one. A server gets those of the
  `computeRoleArn` of its branch, or else of the app. The AWS SDKs find them by themselves.
- A server without a compute role, or whose role does not exist while IAM enforcement is off, gets the placeholder
  credentials of its account.
- A new compute role stops the running server, and the next visitor starts one with it.
- With IAM enforcement on, a role that `amplify.amazonaws.com` cannot assume is refused with a `BadRequestException`
  when it is added to an app or a branch. AWS documents that this is an error, but not which. One that stops trusting
  Amplify later fails the build, and leaves the server unstarted. The `aws:SourceArn` is the ARN of the branch, so a
  condition on that of the app alone matches none. A role of an app has to be assumable for one of its branches, or for
  `apps/<id>/branches/*`.

### CloudFormation

`AWS::Amplify::App`, `Branch`, `Domain` and `Webhook` take every property of their resource schemas. `Ref` returns the
ARN of each.

- `Fn::GetAtt` has `AppId`, `AppName`, `Arn` and `DefaultDomain` for an app, `Arn` for a branch, `Arn`, `WebhookId` and
  `WebhookUrl` for a webhook, and `Arn`, `Certificate`, `CertificateRecord`, `DomainStatus`, `StatusReason` and
  `UpdateStatus` for a domain. `UpdateStatus` is there once the domain has been updated.
- An update leaves a property that the template drops as it was, as AWS's resource handlers do. Tags follow the template.
- A new `AppId`, `BranchName` or `DomainName` replaces the resource.
- A stack does not wait for a domain to become `AVAILABLE`. On AWS an update of a domain waits for that.

## Not Implemented

- A `200` rule whose target is another host (a reverse proxy) is answered with `502`.
- Rewrite rules with a country condition.
- Next.js apps as they are built: AWS turns `.next` into a server itself, and Floci fails the job. An adapter that
  writes a `deploy-manifest.json` works.
- Image optimization: a path that a route leads to `ImageOptimization` is answered with `501`.
- For a server: the read-only file system outside `/tmp`, the limit of 5.72 MB on an answer, and skew protection.
- In a build: a repository that is cloned over SSH with a key.
- `totalNumberOfJobs` stays `0` for a connected app too.
- The screenshots and artifact of a job's `VERIFY` step.
- The MD5 hashes of a `fileMap` are not compared with the uploaded files.
- For a custom domain: the `autoSubDomainIAMRole` is kept but not used, and not refused when Amplify cannot assume it. AWS
  does not document what it has to allow. The caller does need `iam:PassRole` on it. The domain's `cloudfront.net` name
  leads nowhere.
- A web ACL on an app filters no request, and does not get the resource policy that Amplify adds to it on AWS.
- CloudFormation does not add its `aws:cloudformation:` tags to an app or a branch.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFY_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_AMPLIFY_DEFAULT_BUILD_IMAGE` | `node:22` | The image builds run in. It needs a shell, Bash and Git |
| `FLOCI_SERVICES_AMPLIFY_DOCKER_NETWORK` | _(none)_ | Docker network for the containers of builds and servers |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

APP_ID=$(aws amplify create-app --name my-app --query app.appId --output text)
aws amplify create-branch --app-id "$APP_ID" --branch-name main --stage PRODUCTION
aws amplify list-branches --app-id "$APP_ID"
```
