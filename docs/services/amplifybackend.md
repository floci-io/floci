# AWS Amplify Backend

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/`

Amplify Backend is the API behind Amplify Studio for the backend environments of an Amplify Gen 1 app.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateBackend` | Creates a backend environment of an app. |
| `GetBackend` | Returns the name of an app and its backend environments. |
| `RemoveAllBackends` | Deletes the backend environments of an app, and the app when asked to. |
| `DeleteBackend` | Deletes a backend environment. |
| `CloneBackend` | Refused, as on AWS. |
| `CreateBackendConfig` | Creates the Amplify Studio config of an app. |
| `UpdateBackendConfig` | Changes the Cognito settings of the config, and returns it. |
| `RemoveBackendConfig` | Removes the config. |
| `CreateToken` | Creates a challenge code for Amplify Studio. |
| `GetToken` | Returns the challenge code of a session. |
| `DeleteToken` | Deletes the challenge code of a session. |
| `ListBackendJobs` | Lists the jobs of an environment, in pages. |
| `GetBackendJob` | Returns one job. |
| `UpdateBackendJob` | Changes the operation and status of a job. |
| `CreateBackendAuth` | Refused, as on AWS. |
| `UpdateBackendAuth` | Refused, as on AWS. |
| `DeleteBackendAuth` | Refused, as on AWS. |
| `ImportBackendAuth` | Refused, as on AWS. |
| `GetBackendAuth` | Finds no resource, as none can be created. |
| `CreateBackendStorage` | Refused, as on AWS. |
| `UpdateBackendStorage` | Refused, as on AWS. |
| `DeleteBackendStorage` | Refused, as on AWS. |
| `ImportBackendStorage` | Refused, as on AWS. |
| `GetBackendStorage` | Finds no resource, as none can be created. |
| `CreateBackendAPI` | Refused, as on AWS. |
| `UpdateBackendAPI` | Refused, as on AWS. |
| `DeleteBackendAPI` | Refused, as on AWS. |
| `GetBackendAPI` | Finds no resource, as none can be created. |
| `GetBackendAPIModels` | Finds no resource, as none can be created. |
| `GenerateBackendAPIModels` | Refused, as on AWS. |
| `ListS3Buckets` | Lists the S3 buckets of the account. |
<!-- floci:actions:end -->

## Usage

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
APP_ID=$(aws amplify create-app --name shop --query app.appId --output text)

aws amplifybackend create-backend --app-id "$APP_ID" --app-name shop --backend-environment-name dev
aws amplifybackend get-backend --app-id "$APP_ID"
```

## Behavior

- The environments are the backend environments of [AWS Amplify](amplify.md): each service lists and deletes those the
  other created. An environment's name has 2 to 10 lowercase letters.
- AWS refuses to clone an environment, to generate models, and to create, update, delete or import auth, storage and
  APIs through its API, with `400 ValidationException` and a text that names Amplify Studio or the Amplify CLI. Floci
  answers the same, whatever the request holds.
- An app that does not exist is refused with `400 ValidationException`, "Invalid appId passed.", and by `CreateBackend`
  with `404 NotFoundException`.
- `DeleteToken` succeeds for a session that does not exist, and `GetToken` answers an empty `ttl`, as on AWS.

AWS does not document these, so they are Floci's choice:

- A job is `COMPLETED` when the call that starts it answers. On AWS it is `PENDING` and `RUNNING` first.
- The names of a job's `operation`, such as `CREATE_BACKEND`, and the form of its times.
- A challenge code can be read for an hour.
- `CreateBackendConfig` answers the app's first environment, or `staging` when it has none.
- `UpdateBackendConfig` needs all four members of a `loginAuthConfig`.

## Not implemented

- An environment has no CloudFormation stack or deployment bucket.
- `GetBackend` leaves out `amplifyMetaConfig` and `amplifyFeatureFlags`, the files of an Amplify CLI project.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFYBACKEND_ENABLED` | `true` | Enable the AWS Amplify Backend service |
