# AWS Amplify Gen 3

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/`

Amplify Gen 3 hosts web apps by environment. An app starts with the environments `production` and `preview`.
[AWS Amplify](amplify.md) has apps of its own: Floci tells the two apart by the service a request is signed for.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateApp` | Creates an app with its production and preview environments. |
| `ListApps` | Lists the apps of the Region, in pages. |
| `GetApp` | Returns an app. |
| `UpdateApp` | Changes the repository, build settings or backend settings of an app. |
| `DeleteApp` | Deletes an app and its environments. |
| `DeleteBackendFromApp` | Deletes the backend of an app, with the data of every branch. |
| `ResumeBackend` | Refuses the request, since Floci never pauses a backend. |
| `ListBranches` | Lists the branches of an environment, in pages. |
| `GetBranch` | Returns a branch, its URL and where its database answers. |
| `DeleteBranch` | Deletes a branch and its data. |
| `CreateEnvironment` | Creates a custom environment. |
| `ListEnvironments` | Lists the environments of an app, in pages. |
| `GetEnvironment` | Returns an environment. |
| `UpdateEnvironment` | Changes the settings of an environment, and returns it. |
| `DeleteEnvironment` | Deletes a custom environment. |
| `PutEnvironmentVariables` | Sets environment variables. |
| `ListEnvironmentVariables` | Lists environment variables, in pages. |
| `DeleteEnvironmentVariables` | Deletes environment variables. |
| `PutIdentityProviderConfig` | Sets the identity provider of an app. |
| `GetIdentityProviderConfig` | Returns the identity provider of an app, without its client secret. |
| `DeleteIdentityProviderConfig` | Deletes the identity provider of an app that no environment uses. |
| `RotateIdentityProviderSecret` | Replaces the client secret of the identity provider. |
| `EnableAccessControl` | Has the visitors of an environment sign in. |
| `UpdateAccessControl` | Changes which deployments need a sign-in and who is let in. |
| `DisableAccessControl` | Makes an environment public again. |
| `GetAccessControl` | Returns the access control of an environment. |
| `ListAccessControls` | Lists the access control of an app's environments, in pages. |
| `ListPlanViolations` | Lists what of the account does not fit a plan. |
| `CreateSourceUpload` | Creates an upload and the URL to put its zip to. |
| `ListSourceUploads` | Lists the uploads of the Region, in pages. |
| `GetSourceUpload` | Returns an upload, with the size of its zip. |
| `DeleteSourceUpload` | Deletes an upload and its zip. |
| `GetRestoreWindow` | Returns the times that the production branch can be restored to. |
| `RestoreBranch` | Copies the data of the production branch into a new branch. |
| `ListApiKeys` | Lists the publishable keys of a branch without their values, in pages. |
| `GetApiKey` | Returns a publishable key with its value. |
| `RevokeApiKey` | Revokes a publishable key for good. |
| `CreateDeployment` | Deploys an uploaded prebuilt app to an environment. |
| `ListDeploymentsForEnvironment` | Lists the deployments of an environment, the newest first. |
| `ListDeploymentsForApp` | Lists the deployments of an app, the newest first. |
| `GetDeployment` | Returns a deployment. |
| `DeleteDeployment` | Deletes a deployment and its site. |
| `AcceptForkPullRequestDeployment` | Accepts a commit of a pull request from a fork, and deploys it. |
| `ListAliases` | Lists the aliases of an environment and of its branches and pull requests, in pages. |
| `GetAlias` | Returns an alias, with its last rollout. |
| `UpdateAliasRouting` | Routes an alias to another deployment, at once or gradually. |
| `DeleteAlias` | Deletes an alias. The next deployment that succeeds gets a new one. |
| `CancelGradualRollout` | Returns all traffic to the deployment before a rollout. |
| `CreateDomainAssociation` | Connects a custom domain to an environment or a redirect. |
| `ListDomainAssociationsForApp` | Lists the domains of an app, in pages. |
| `ListDomainAssociationsForAccount` | Lists the domains of the Region, in pages. |
| `GetDomainAssociation` | Returns a domain with its status and the DNS records it needs. |
| `UpdateDomainAssociation` | Changes where a domain leads, and starts one that failed again. |
| `DeleteDomainAssociation` | Deletes a domain and its routing record. |
| `GetDomainConnectUrl` | Answers that no registrar is supported. |
| `ResetCache` | Checks the request. Floci caches no site, so nothing is left to remove. |
| `StartCacheRevalidation` | Checks the request. Floci caches no site, so nothing is left to revalidate. |
| `CreateNetworkConnector` | Creates a network connector to a VPC. |
| `ListNetworkConnectors` | Lists the network connectors of the Region, in pages. |
| `GetNetworkConnector` | Returns a network connector. |
| `UpdateNetworkConnector` | Changes the subnets, security groups or role of a network connector. |
| `DeleteNetworkConnector` | Deletes a network connector that no environment has. |
| `GetEnvironmentsForNetworkConnector` | Lists the environments that have a network connector, in pages. |
| `ListIntegrationTypes` | Lists the types of integrations with their variables. |
| `CreateIntegrationConfiguration` | Creates an integration. |
| `ListIntegrationConfigurations` | Lists the integrations of the Region, in pages. |
| `GetIntegrationConfiguration` | Returns an integration, without the values of its secrets. |
| `UpdateIntegrationConfiguration` | Changes the variables of an integration, or its Bedrock model. |
| `DeleteIntegrationConfiguration` | Deletes an integration that no environment is connected to. |
| `CreateIntegrationConnection` | Connects an integration to an environment. |
| `ListIntegrationConnections` | Lists the connections of the Region, in pages. |
| `GetIntegrationConnection` | Returns a connection. |
| `DeleteIntegrationConnection` | Disconnects an integration from an environment. |
| `StartAuthorizationFlow` | Returns the link that connects a GitHub or GitLab account. |
| `ListGitConnections` | Lists the connected accounts of the Region, in pages. |
| `DeleteGitConnection` | Forgets a connected account and its token. |
| `ListRepositories` | Lists the repositories a connection can access, in pages. |
| `ListGitBranches` | Lists the branches of a repository, in pages. |
| `GetFile` | Returns a file of up to 1 MiB from a branch. |
| `GetFolder` | Lists what is directly inside a folder of a branch. |
| `ListTagsForResource` | Lists the tags of an app, an environment, a deployment or a domain. |
| `TagResource` | Adds or replaces tags on an app, an environment, a deployment or a domain. |
| `UntagResource` | Removes tags from an app, an environment, a deployment or a domain. |
<!-- floci:actions:end -->

## Usage

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
ROLE=arn:aws:iam::000000000000:role/site

aws amplifygen3 create-app --app-name shop --default-environments-configuration \
  "EnvironmentType=PRODUCTION,EnvironmentPermissionsConfig={ExecutionRoleArn=$ROLE}" \
  "EnvironmentType=PREVIEW,EnvironmentPermissionsConfig={ExecutionRoleArn=$ROLE}"
aws amplifygen3 get-environment --app-name shop --environment-name production
```

## Behavior

- `production` and `preview` cannot be deleted. Every other environment is a custom one.
- With a repository, `production` tracks the production branch and `preview` every other one. Pushes and pull requests
  are deployed once the provider [delivers them](#pushes-and-pull-requests). Disconnecting the repository stops every
  environment from tracking branches.
- The name of an app or environment has only letters, digits, hyphens and underscores.
- `production` delivers 5 percent of its access logs to CloudWatch Logs, and other environments none until they are set
  to. The log group `/aws/amplifygen3/<app>/<environment>/access-logs` keeps them for 7 days, and stays when the app is
  deleted.
- An update changes only the settings it names.
- The value of a `SENSITIVE` variable is not returned. The variables of an environment can have 4 KB together.
- An app with a `Backend` has a [database for each branch](#backend).
- The `Digest` of an upload is the SHA-256 of its zip in base64. The request to its URL carries it as
  `x-amz-checksum-sha256`, and another zip is refused. The URL lasts an hour, which is Floci's own choice.
- `CreateDeployment` deploys an upload in the background. The deployment has its own copy of the zip, so the upload can
  be deleted. An upload can have 10,000 files of 100 MB each.
- A `GitSource` builds a branch or tag of the repository the app is connected to. It is cloned in the build container.
  A private one needs its account [connected](#git-connections). A request without a `SourceConfig` is
  refused, since AWS does not document what it deploys.
- The files of a `PREBUILT_ARTIFACT` are deployed as they are. `SOURCE_CODE` is built first, which needs Docker: the
  `install` and `build` commands of the `deploy` block in `amplify.jsonc`, or those stored on the app, run in a
  `node:24` container for up to an hour, and the files of `output_directory` are deployed.
  `FLOCI_SERVICES_AMPLIFYGEN3_BUILD_IMAGE` sets another image, which needs Bash, and Git for a repository.
- A build has the environment's variables with the scope `BUILD` or `ALL`. Its log is written when it ends, to the
  stream of the deployment's ID in the log group `/aws/amplifygen3/<app>/build`.
- An output with a `deployment-manifest.json`, as the adapters of AWS write it, is an app with a server. One that
  cannot be applied fails the deployment with the reason, and so does a server of more than 512 MB.
- The uploads to one environment are deployed one at a time, and so are the deployments of each branch and each
  pull request.
  Of those that wait only the newest runs, and the older ones end as `CANCELLED`. The last 50 that succeeded are kept,
  and older ones become `EXPIRED`.
- A build that ends after a newer deployment has succeeded gets no traffic.
- An environment gets its alias with its first deployment that succeeds: `preview`, `production` or `env-<name>`. With
  `AUTO_ROUTE_TO_LATEST` the alias follows the latest one, and with `MANUAL` it stays on the first until
  `UpdateAliasRouting`.
- A gradual preset moves the traffic in stages at the times AWS documents. One rollout runs at a time, and the newest
  deployment that succeeded meanwhile is rolled out next. The `preview` environment has none.
- A deployment that an alias routes to does not expire and cannot be deleted.
- Floci has no plan to choose, so it refuses nothing for a plan's quota. `ListPlanViolations` compares the account with
  the plan it names.

### The deployed site

An environment is served at the host of its alias's `Url`, and each deployment at its `DomainName`. Both also have a
local name, which needs no DNS setup:

```bash
curl http://my-app.amplify.localhost.floci.io:4566/
curl -H "Host: my-app.amplify.app" http://localhost:4566/
```

- Production has the host `<app>.amplify.app`, with a suffix when another app has that name. Another environment has
  `<environment>-<suffix>--<app>.amplify.app`, and a deployment `<id>--<app>.amplify.app`.
- `/` and a path that ends in `/` serve `index.html`. Another path serves only the file of its name.
- The `routes` of an `amplify.jsonc` at the root of the zip redirect and rewrite, and those under `env.<name>` replace
  them. A route Amplify cannot apply fails the deployment with the reason. `spa_fallback` serves its page for a path
  without a file or an extension. `cache_key` has no effect. The file can have 1 MB, which is Floci's own limit.
- `amplify.jsonc`, `migrations/` and `email-templates/` are not served, which is Floci's own choice.
- With skew protection a page sets a cookie that names its deployment, and what the page asks for next comes from that
  one, until it expires. AWS does not document the cookie's name. Floci's is `amplify-deployment`.
- During a gradual rollout each page load is drawn by the weight of the current stage.
- The `routes` of a `deployment-manifest.json` choose between the files of the app and its server, after those of
  `amplify.jsonc`. Its middleware runs before them.
- A server needs Docker. It runs in a container of the build image, which its first visitor starts, with the
  environment's variables of the scope `RUNTIME` or `ALL`. It stops when nothing routes to its deployment any more, and
  its next visitor starts it again. A server that sends nothing for 60 seconds, or a middleware for 10, is given up, and
  the answer is a 500 with an empty body. An answer that has begun is cut off.
- Builds and servers get credentials of the role of their environment, which the AWS SDKs find by themselves. A
  deployment keeps the role and the permission mode it was made with.
    - In the mode `SCOPED`, a session policy limits a server to what its integrations need on their resources, and for
      an app with a backend to `amplifygen3:Connect` on the branches of the environment. A build gets the whole role.
      `GetDeployment` answers the policy as `SessionPolicy`. On AWS it also covers writing logs and refreshing the
      cache, whose actions AWS does not document, so Floci's leaves them out.
    - A session policy of more than 2,048 bytes fails the deployment with the code `BINDING_RESOLUTION_FAILED`, which is
      Floci's own choice.
    - With IAM enforcement on, `CreateDeployment` refuses a role that `amplifygen3.amazonaws.com` cannot assume with a
      `RoleNotAssumableException`, and a push fails its deployment with `ROLE_NOT_ASSUMABLE`. The `aws:SourceArn` is the
      ARN of the environment. With it off, a role that does not exist gives the placeholder credentials of the account.
- A server's output goes to the log group `/aws/amplifygen3/<app>/<environment>/runtime-logs.local`. AWS does not
  document its streams. Floci's are `<deployment ID>/<server>`.
- Images are served as they are, without the size and format a visitor asks for. For one of another host that the
  manifest allows, the visitor is redirected to it. Floci caches no page.
- The sample of visits that `SamplingRate` sets goes to the environment's log group as JSON lines, with the fields AWS
  documents. Those only a CDN has a value for, such as `edge_location`, are left out. The stream is the day of the
  visit, which is Floci's own choice.
- The sample for an S3 bucket, which has a rate of its own, is delivered once a minute and when Floci stops, as gzip
  files of the same lines, one for each hour of visits:
  `AWSLogs/<account>/amplifygen3/<region>/<yyyy>/<MM>/<dd>/<HH>/<app>_<environment>_<time>_<random>.log.gz`. AWS does not
  document the names of the files, so they are Floci's own. With IAM enforcement on, lines for a bucket whose policy
  does not let `delivery.logs.amazonaws.com` write them are dropped, and Floci logs a warning.
- With TLS enabled, `CreateDeployment` adds `*.amplify.localhost.floci.io` and `*.amplify.localhost` to Floci's server
  certificate.

### Custom domains

A domain serves an environment or redirects. Without a real DNS name, name it in the `Host` header:

```bash
aws amplifygen3 create-domain-association --app-name shop --domain-name www.shop.test \
  --dns-management-type MANUAL --routing "alias={AliasArn=$ALIAS_ARN}"
curl -H "Host: www.shop.test" http://localhost:4566/
```

- Floci looks for the domain's records in the public hosted zones of its Route 53. Where it has none for the name, the
  records count as added after `FLOCI_SERVICES_ACM_VALIDATION_WAIT_SECONDS`, which is at once by default. A domain that
  waits for more than 72 hours fails, and an update starts it again.
- With `ROUTE_53` the records are written to the closest public hosted zone of the account. A record the zone already
  has for the domain is not replaced, and fails it. `DeleteDomainAssociation` removes only the routing record.
- With `NS_DELEGATION` the domain gets a hosted zone of its own. It stays when the domain is deleted, which is Floci's
  own choice, and serves the domain again when it is added again.
- A host name is of one domain of the account, also across [AWS Amplify](amplify.md). One that another account or Region
  has needs the TXT record `_amplify-challenge.<domain>`. AWS does not document its value. Floci only accepts the record
  in a public hosted zone of its Route 53, since a wait proves nothing.
- A domain that is active stays so when its alias is deleted, and answers with a 404 until an update routes it to
  another alias. AWS does not document that.
- CAA records have to allow Amazon. `example.com` and its subdomains fail, as ACM holds them back for a review.
- A redirect to a host alone keeps the path and query of the visitor. AWS does not document that.
- `GetDomainConnectUrl` answers `UNSUPPORTED`, since Floci works with no registrar.
- With TLS enabled, a domain under a local suffix is added to Floci's server certificate.

### Access control

Visitors of an environment with access control sign in first, with the identity provider of the app:

```bash
aws amplifygen3 put-identity-provider-config --app-name shop --identity-provider-name pool \
  --identity-provider-config "Oidc={IssuerUrl=https://cognito-idp.us-east-1.amazonaws.com/$POOL,ClientId=$ID,ClientSecret=$SECRET}"
aws amplifygen3 enable-access-control --app-name shop --environment-name preview
```

- The issuer of a user pool on AWS names Floci's pool with that ID. Another provider needs an `https` issuer that
  answers within 3 seconds, with its endpoints at `https` URLs too.
- The callback URL is `https://auth.amplify.app/callback`. For a site opened by its local name it has that name's
  scheme, suffix and port, such as `http://auth.amplify.localhost.floci.io:4566/callback`. Add the one you use to the
  client of the provider.
- Floci asks the provider for the scope `openid`. For another, such as `openid email` for a rule on `email`, set `scope`
  in `AuthorizeRequestParams`. AWS does not document the scope it asks for.
- With IAM Identity Center the visitor enters the name of a user of the identity store. It has no passwords, so Floci
  checks none. The session lasts 8 hours, which is Floci's own choice.
- With `NON_ACTIVE_DEPLOYMENTS` a page that skew protection keeps on an older deployment needs a sign-in for its files.
- A change is in effect at once. `EnableAccessControl` answers `ENABLING`, a new rule `UPDATING`, and after
  `DisableAccessControl` nothing of the settings is left.
- Sessions are kept in memory, so after a restart visitors sign in again. AWS does not document the names of its
  cookies. Floci's are `amplify-session` and `amplify-visitor`.
- The client secret is kept with Floci's other data. No secret of it shows up in Secrets Manager.

### Network connectors and integrations

An integration gives the environments connected to it the details of an AWS resource as variables:

```bash
aws amplifygen3 create-integration-configuration --integration-name files --integration-type-id aws:s3:bucket \
  --resource-configuration "S3={BucketArn=arn:aws:s3:::my-files}"
aws amplifygen3 create-integration-connection --integration-arn $INTEGRATION_ARN --environment-arn $ENVIRONMENT_ARN
```

- The types are `aws:s3:bucket`, `aws:dsql:cluster`, `aws:bedrock:model` and `custom`. The resource of the first three
  has to exist in Floci, and Amplify sets their variables, which can only be renamed.
- A deployment gets the variables of its integrations when it is created. One of an integration goes before one of the
  environment with the same name, which is Floci's own choice.
- `custom` can only be connected to an environment with the role permission mode `FULL`. It stays connected when the
  mode is changed later, since AWS documents no refusal of that.
- An integration that is connected and a connector that is attached cannot be deleted. A deleted app or environment
  lets go of both.
- A network connector gets a network interface in each of its subnets, and is `ACTIVE` at once. The builds and servers
  of an environment still run in Floci's own network, so its connector has no effect on what they reach.
- With IAM enforcement on, a connector whose role `network-connectors.amplifygen3.amazonaws.com` cannot assume, or that
  does not give it the EC2 permissions of the Amplify User Guide, becomes `CREATE_FAILED` or `UPDATE_FAILED`, with the
  reason. One that failed to change stays as it was. Without enforcement, the role only has to be of the account.

## Git connections

A connection lets Amplify list and clone the private repositories of a GitHub or GitLab account. AWS has you approve its
app at the provider. Floci is no such app, so the link of `StartAuthorizationFlow` leads to a page of Floci's that takes
an access token, which can also be sent without a browser:

```bash
URL=$(aws amplifygen3 start-authorization-flow --provider GITHUB \
  --redirect-url https://us-east-1.console.aws.amazon.com/amplify/home \
  --query GitProviderAuthorizationUrl --output text)
curl --data-urlencode "token=$TOKEN" "$URL"
aws amplifygen3 list-repositories --provider GITHUB --owner my-user
```

- A GitHub token needs to read the contents and metadata of the repositories, and a GitLab one the scopes `read_api` and
  `read_repository`. For a GitHub organization, send its name as `organization` too.
- The link works once, for 10 minutes. The page then shows the webhook of the connection and links to the `RedirectUrl`,
  which has to be a page of the AWS console.
- Floci keeps the token in its own data and returns it nowhere. It only sends it to the provider, over HTTPS.
- Repositories, branches, files and folders are read from the provider each time. An access it refuses is a
  `GitConnectionDisconnectedException`.
- `CreateApp` and `UpdateApp` refuse a repository the connected account cannot read, and fail when its provider cannot
  be asked. Without a connection they accept any repository, where AWS asks for one, so that a public repository needs
  no token.

### Pushes and pull requests

Floci is no app at the provider, so it is told of pushes and pull requests by a webhook that you add to the repository.
The page that connects an account shows its URL, under `/_floci/amplifygen3/git-webhooks`, and its secret. A connection
that is made again keeps both. The provider has to reach Floci at that address, which can need a tunnel and
`FLOCI_BASE_URL`.

- On GitHub choose the content type `application/json` and the events for pushes and pull requests, and on GitLab push
  events and merge request events.
- A push is deployed to the environments that track its branch and have `PUSH`, and a pull request to those that track
  the branch it merges from and have `PULL_REQUEST`. `*` in a pattern stands for any text, and a branch that a pattern
  with `!` matches is left out.
- `[skip ci]`, `[ci skip]`, `[no ci]`, `[skip amplify]` or `[amplify skip]` in the commit message skips both, but no
  pull request from a fork. When the provider does not give the message, the delivery fails and can be sent again.
- A pull request from a fork needs `PULL_REQUEST` and `FORK_PULL_REQUEST`, whatever its branch. Each commit waits until
  `AcceptForkPullRequestDeployment` accepts it, and exactly that commit is built. An app with a backend deploys none.
- Each branch and each pull request gets an alias with a URL that follows its newest deployment. The alias of the
  environment follows the newest deployment of all, pull requests included, unless its routing mode is `MANUAL`.
  Names such as `branch-dev` and `pr-7` are Floci's own, since AWS does not document them.
- The URL of a pull request stops serving when it is closed or merged. That of a branch stays when the branch is
  deleted, until `DeleteAlias`.
- Floci writes nothing to the provider, so a pull request gets no comment and no check.

## CloudFormation

`AWS::AmplifyGen3::App` holds the settings and variables of its production and preview environments, and
`AWS::AmplifyGen3::Environment` is a custom one. `AWS::AmplifyGen3::DomainAssociation` is a custom domain.
`AWS::AmplifyGen3::NetworkConnector` and `AWS::AmplifyGen3::IntegrationConfiguration` are of the account, and
`AWS::AmplifyGen3::IntegrationConnection` connects an integration to an environment. `Ref` returns the ARN of each, and
the ID of a connection.

- `Fn::GetAtt` returns the attributes of the two environments by path, such as
  `ProductionEnvironment.EnvironmentArn`. The log group of the access logs is there while they are delivered.
- A new `AppName` or `EnvironmentName` replaces the resource. A changed `ProductionBranch`, or an app's `SourceConfig`
  that is added or dropped, needs a new `AppName` in the same update: a stack cannot replace an app that keeps its name.
- A stack does not wait until a domain is active. Another `AppName` or `DnsManagementType` needs a new `DomainName` in
  the same update.
- An update that drops the `Backend` of an app, the `SourceConfig` of an `Environment` or the environment variables
  removes them. Another setting that is dropped keeps its value.

## Backend

`UpdateApp` or `CreateApp` with a `Backend` gives the app a backend. Each of its branches is a PostgreSQL 17 database in
a container of its own, which needs Docker.

```bash
aws amplifygen3 update-app --app-name shop --backend '{}'
# After the first deployment to preview:
aws amplifygen3 get-branch --app-name shop --environment-name preview --branch-name source-upload
```

- The first deployment that needs a branch creates it, empty. `production` has the branch `production`. In every other
  environment, uploads share `source-upload`, and each Git branch has one named after it, which its pull requests use
  too. `CreateDeployment` can name another branch of the same environment with `BranchArn`.
- A database that does not start fails the deployment with `INTERNAL_SERVICE_ERROR`, and the next one tries again.
- `GetBranch` returns where the database answers, and starts it if it is not running, as after a restart of Floci. The
  user `amplify_admin` owns the tables of the app. Floci does not check its password, and the connection has no TLS. The
  port is open on the loopback address only. Containers on the same Docker network can connect too, so keep no data in it
  that the code you build must not see.
- The roles `anon`, `authenticated` and `service_role` and the schemas `auth`, `amplify` and `extensions` exist from the
  start.
- `GetBranch` returns the database settings that deployments applied from the environment, with a maximum of 1 capacity
  unit until one sets it. They do not limit the container. Of the `backend` block of `amplify.jsonc`, Floci reads only
  `auth`.
- `DeleteBranch` deletes a branch, except that of `production`. `DeleteBackendFromApp` deletes those of every
  environment, and an app without a backend is left as it is. A new branch of the same name starts empty.
- The Docker volume of a deleted branch goes with in-memory storage or `prune-volumes-on-delete`. Otherwise it stays, and
  the log has the command that removes it. A directory under the
  [host persistent path](../configuration/storage.md) always stays.
- Floci never pauses a backend, so `ResumeBackend` answers with a `ConflictException`.
- An app with a backend cannot deploy pull requests from forks. Turn off `FORK_PULL_REQUEST` before you add one.
- The data survives a restart of Floci when its [storage](../configuration/storage.md) does.

### Restore production

`RestoreBranch` makes the branch `production-<seconds since the epoch>` in the production environment, and leaves
`production` and its deployments as they are. **The new branch has the data that `production` has when Floci copies it,
which starts right after the request, not the data of `RestoreToTime`**, because Floci keeps no backups.

```bash
BRANCH=arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/production/branch/production
aws amplifygen3 get-restore-window --branch-arn $BRANCH
aws amplifygen3 restore-branch --branch-arn $BRANCH --restore-to-time 2026-12-29T14:30:00Z
```

- The window starts at the first deployment to `production` that succeeded, or `BackupRetentionDays` ago (1 day unless a
  deployment set more) if that is later. It ends now. Without such a deployment there is none, and a restore is refused.
- `GetBranch` returns `CREATING` until the data is copied, then `READY`, or `FAILED_TO_CREATE`.
- A restore to the same second returns the same branch. After one that failed, delete its branch first.
- The new branch has the users, sign-in settings and database settings of `production`, but no publishable key.
- AWS does not document the messages of the refusals, so those are Floci's own.

### Publishable keys

The first deployment to a branch makes its publishable key, and later ones use the same. A deployment with
`"PublishableKeyAction": "CREATE_NEW"`, or the next one after the newest key was revoked, makes another.

```bash
aws amplifygen3 list-api-keys \
  --branch-arn arn:aws:amplifygen3:us-east-1:000000000000:app/shop/environment/preview/branch/source-upload
```

- `GetDeployment` returns the ID of the key it was built with, and the key itself among its `EnvironmentVariables`.
  `GetApiKey` returns any key of the branch.
- The build and the server get the key as `AMPLIFY_BACKEND_PUBLISHABLE_KEY`, the ARN of the branch as
  `AMPLIFY_BACKEND_BRANCH_ARN` and the URL of the backend as `AMPLIFY_BACKEND_URL` and `AMPLIFY_BACKEND_PUBLIC_URL`.
  Outside `preview` they also get `AMPLIFY_APP_URL`, the `amplify.app` address of the environment. The
  `AMPLIFY_DATABASE_*` variables are not set: on AWS an app logs in to that address with an AWS Sign-In access token,
  and Floci does not issue those.
- A variable of the environment with one of these names fails the deployment with `BINDING_RESOLUTION_FAILED`, unless its
  scope is `BACKEND`.
- A branch has up to 5 active keys. A deployment that needs a sixth fails with `PUBLISHABLE_KEY_LIMIT_EXCEEDED`.

### Data API

`GetBranch` returns the `Url` of the backend, such as `http://<id>.amplify-backend.localhost.floci.io:4566`. Under it,
`/rest/<table>` and `/rest/rpc/<function>` serve the `public` schema with PostgREST, in a container next to the database
that the first request starts.

```bash
API=$(aws amplifygen3 get-branch --app-name shop --environment-name preview --branch-name source-upload \
  --query Backend.Url --output text)
KEY=...  # AMPLIFY_BACKEND_PUBLISHABLE_KEY of the deployment
curl "$API/rest/products?select=id,name" -H "apikey: $KEY"
```

- A request with the publishable key runs as `anon`. One signed with AWS credentials for `amplifygen3` needs no key and
  runs as `service_role`, for credentials of the account of the backend. Floci verifies the signature only with
  [`FLOCI_AUTH_VALIDATE_SIGNATURES`](../configuration/multi-account.md), so without it anyone who reaches Floci can read
  and change every row. With [IAM enforcement](iam.md) the
  credentials also need `amplifygen3:Connect` on the ARN of the branch, or the answer is a 403 `FORBIDDEN`.
- A request with the publishable key and the token of a signed-in user runs as `authenticated`, and `auth.uid()` is the
  ID of the user.
- Row-level security is on for every new table in `public`, and `anon` and `authenticated` cannot call a new function,
  until a migration grants access.
- The errors, limits and statement timeouts are those of the Amplify User Guide. AWS documents the codes but few of the
  messages, so do not compare those. `THROTTLED` and `SERVICE_UNAVAILABLE` never occur.
- Browsers can call it from the sites and custom domains of the environment, and from the `trustedOrigins` of the
  [sign-in settings](#sign-in), such as a dev server.
- The URL follows `FLOCI_HOSTNAME`, and a deployment keeps the one it was built with. AWS does not document the form of
  its own.
- When Floci runs in Docker, publish it on the port it listens on, as with `4566:4566`. The URL has the published port,
  which browsers need, but builds and servers go to the container of Floci, where only its own port answers. With a
  random port, as Testcontainers maps one, they cannot call the backend.

### Sign-in

`/auth` signs the users of an app up and in with an email address and a password, for the client SDK
(`@aws-amplifygen3/backend-client-js`) and any other client. It runs [Better Auth](https://better-auth.com), which
Amplify's own runs on, at the version the client SDK names. One Node.js container serves all backends. The first request
starts it, and it installs Better Auth from the npm registry, which can take a minute.

```bash
curl -c jar -X POST "$API/auth/sign-up/email" -H "apikey: $KEY" -H 'content-type: application/json' \
  -d '{"email":"ann@example.com","password":"correct-horse","name":"Ann"}'
TOKEN=$(curl -s -b jar "$API/auth/token" -H "apikey: $KEY" | jq -r .token)
curl "$API/rest/notes" -H "apikey: $KEY" -H "Authorization: Bearer $TOKEN"
```

- The settings are the `auth` of `env.<name>.backend` in `amplify.jsonc`, or else of `backend`, or else those stored
  with `UpdateEnvironment`. Without any, the branch keeps those it has, and a new one has the defaults. They take effect
  when the deployment succeeds, and `GetBranch` returns them.
- Settings that Amplify does not take fail the deployment with `CONFIG_RETRIEVAL_FAILED`, as does a `${env:NAME}` that
  is no secret variable of the environment. A wildcard over a public suffix such as `https://*.co.uk` is not noticed.
- `plugins.passkey` and `plugins.twoFactor` work as on AWS. Without an `rpId`, `origins` or `trustedOrigins`, passkeys
  belong to the host of the backend. Browsers allow them over HTTPS and on `localhost` names only, so set
  `trustedOrigins` to the address of your dev server, such as `http://localhost:5173`.
- A user token lasts 15 minutes and is refused as soon as its session ends. AWS takes up to 30 seconds for that.
- The session cookie is `__Host-amplifygen3.session_token` when Floci serves HTTPS, and `amplifygen3.session_token`
  otherwise, since browsers keep the first over HTTPS only.
- `rateLimit` is not simulated, so nothing answers with `over_request_rate_limit`.
- The users are in the database of the branch. Its `auth."user"` can be read and referred to as on AWS.

#### Providers

`socialProviders` and `plugins.genericOAuth` sign users in with a provider, and `account.accountLinking` links their
accounts, as on AWS. Register `$API/auth/callback/<provider>` as the redirect URI.

```json
{"backend": {"auth": {
  "emailAndPassword": {"enabled": true},
  "socialProviders": {"cognito": {
    "clientId": "<client-id>", "clientSecret": "${env:POOL_SECRET}",
    "domain": "auth.example.com", "region": "us-east-1", "userPoolId": "<user-pool-id>"
  }}
}}}
```

- `cognito` with the ID of a user pool in Floci signs in at the page of that pool, and does not use `domain`. The client
  needs the scopes `openid`, `profile` and `email`. With `FLOCI_SERVICES_AMPLIFYGEN3_AUTH_URL` the server there has to
  reach Floci.
- Any other provider is the real one, so the container needs access to the internet, and the provider has to accept the
  URL of the backend as a redirect URI. Several accept `http` for `localhost` only.
- The secret is the value that the variable had when the deployment was created.

#### Managed sign-in page

`platform.hostedUi` serves a page to sign in, sign up and reset a password under `$API/auth/ui/`. Open the URL that
`auth.hostedSignInUrl` of the client SDK returns.

- It has each method that the settings turn on, in English, Spanish or Chinese.
- The page is one of Floci's own and does not look like that of AWS, which says not to rely on its wording and HTML.
- It offers passkeys only when the backend is served over HTTPS or on a `localhost` name, since browsers have none
  elsewhere.

#### Manage users

A request to `/auth/admin/*` that is signed with AWS credentials for `amplifygen3` creates, lists, changes, bans and
deletes users, as `createServerAdmin` of the client SDK does.

```bash
curl "$API/auth/admin/list-users?searchField=email&searchValue=ann" --user test:test \
  --aws-sigv4 "aws:amz:us-east-1:amplifygen3"
```

- The credentials have to be of the account of the backend. As with the [Data API](#data-api), the signature is only
  verified with `FLOCI_AUTH_VALIDATE_SIGNATURES`, and IAM enforcement checks `amplifygen3:Connect`.
- `createServerAdmin` takes a URL over HTTPS or one on a `localhost` name. Without TLS, set `FLOCI_HOSTNAME` to a name
  that ends in `.localhost`.
- A signed-in user with the role `admin` can also use the admin routes of Better Auth, such as `impersonate-user`.

#### Emails

Email verification, password resets, sign-in links and codes, email changes and account deletions send their emails
through Floci's [SES](ses.md). They are at `/_aws/ses`, and go to a mail server when SES has an SMTP relay.

```bash
curl -X POST "$API/auth/request-password-reset" -H "apikey: $KEY" -H 'content-type: application/json' \
  -d '{"email":"ann@example.com"}'
curl -s http://localhost:4566/_aws/ses | jq -r '.messages[-1].Body.text_part'
```

- Floci never connects to the server in `platform.customEmail.smtp`, so a wrong host or password is not noticed. The
  setting changes the sender and has the templates of the app used, as on AWS.
- The templates are the `email-templates/<flow>.html` and `<flow>.<locale>.html` in the root of the source. One that
  Amplify does not take fails the deployment with `CONFIG_RETRIEVAL_FAILED`.
- The built-in emails are those of the AWS CLI, which has them in English only. AWS sends them in Spanish and Chinese
  too.
- Emails to domains reserved for testing, such as `example.com`, are sent, and there is no daily limit.
- A second password reset or verification email to an address within a minute is held back, as on AWS.
- A change to an email address that has an account already sends no email. AWS sends the usual one.
- The pages a link opens when the app names none are plain ones of Floci.

### Migrations

Each deployment applies the `.sql` files of the migrations directory that its branch does not have yet, before it builds
the app. The directory is `migrations` in the root of the source, unless the `Backend` of the app names another.

- The files run in the order of their names, each in a transaction of its own, as `amplify_admin`. They can refer to
  `auth."user"` and `auth.uid()`.
- A file that fails ends the deployment with `MIGRATION_FAILED`, the error of PostgreSQL and its SQLSTATE, without the
  line. The files before it stay applied.
- A deployment is refused when a file is not named `<14-digit timestamp>_<description>.sql`, sorts before an applied
  one, or was changed or removed after it was applied. The table `amplify.migrations` has the applied ones.
- `GetDeployment` lists the applied and skipped files, and the build log has a `[migrate]` line for each applied one.
- The migrations of a `PREBUILT_ARTIFACT` are applied too, and are not served with the site.
- `create extension` works for the extensions the PostgreSQL image has and trusts, such as `pg_trgm` and `pgcrypto`.
  `vector`, `postgis`, `earthdistance`, `hypopg`, `hll`, `plv8` and `pltcl` need
  `FLOCI_SERVICES_AMPLIFYGEN3_DATABASE_IMAGE` with an image that has and trusts them.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFYGEN3_ENABLED` | `true` | Enable the service |
| `FLOCI_SERVICES_AMPLIFYGEN3_BUILD_IMAGE` | `node:24` | Docker image the builds and servers run in |
| `FLOCI_SERVICES_AMPLIFYGEN3_DATABASE_IMAGE` | `postgres:17-alpine` | PostgreSQL image of the databases of a backend |
| `FLOCI_SERVICES_AMPLIFYGEN3_DATA_API_IMAGE` | `postgrest/postgrest:v14.18` | PostgREST image of the Data API of a backend |
| `FLOCI_SERVICES_AMPLIFYGEN3_AUTH_IMAGE` | `node:24-alpine` | Image that runs the sign-in of backends; it needs Node.js and npm |
| `FLOCI_SERVICES_AMPLIFYGEN3_AUTH_URL` | _(none)_ | `http://` URL of a sign-in server that runs already. When set, Floci starts no container for it |
