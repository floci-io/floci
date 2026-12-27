# AWS Amplify

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/apps` (SigV4 service `amplify`)

Floci keeps Amplify Hosting's apps, branches, webhooks and backend environments, isolated by account and Region, and
runs the deployments of manually deployed apps.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateApp` | Creates an app and derives its id, ARN and default domain. |
| `ListApps` | Lists the apps of the account and Region, in pages. |
| `GetApp` | Returns one app. |
| `UpdateApp` | Changes the settings the request sends and keeps the others. |
| `DeleteApp` | Deletes an app and its branches. |
| `CreateBranch` | Creates a branch of an app. |
| `ListBranches` | Lists the branches of an app, in pages. |
| `GetBranch` | Returns one branch. |
| `UpdateBranch` | Changes the settings the request sends and keeps the others. |
| `DeleteBranch` | Deletes a branch. |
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
  (`d[a-z0-9]+`). It is not kept as a tag.
- `oauthToken` and `accessToken` are accepted and dropped: they are neither stored nor returned.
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

## Not Implemented

- Serving the deployed site. The default domain does not resolve to content.
- Builds of a repository (`StartJob`).
- The screenshots and artifact of a job's `VERIFY` step.
- The bucket policy that lets Amplify read an S3 source is not checked.
- The MD5 hashes of a `fileMap` are not compared with the uploaded files.
- Domain associations and access logs.
- CloudFormation's `AWS::Amplify` resource types.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFY_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566

APP_ID=$(aws amplify create-app --name my-app --query app.appId --output text)
aws amplify create-branch --app-id "$APP_ID" --branch-name main --stage PRODUCTION
aws amplify list-branches --app-id "$APP_ID"
```
