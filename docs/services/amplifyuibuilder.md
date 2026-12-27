# AWS Amplify UI Builder

**Protocol:** REST JSON
**Endpoint:** `http://localhost:4566/`

UI Builder keeps the components, forms and themes of Amplify Studio for an environment of an Amplify app.

## Supported Actions

<!-- floci:actions:start -->
| Action | Description |
| --- | --- |
| `CreateComponent` | Creates a component in an environment of an app. |
| `ListComponents` | Lists summaries of the components of an environment, in pages. |
| `GetComponent` | Returns one component. |
| `UpdateComponent` | Replaces what a component holds. |
| `DeleteComponent` | Deletes a component. |
| `ExportComponents` | Returns the whole components of an environment, in pages. |
| `CreateForm` | Creates a form in an environment of an app. |
| `ListForms` | Lists summaries of the forms of an environment, in pages. |
| `GetForm` | Returns one form. |
| `UpdateForm` | Replaces what a form holds. |
| `DeleteForm` | Deletes a form. |
| `ExportForms` | Returns the whole forms of an environment, in pages. |
| `CreateTheme` | Creates a theme in an environment of an app. |
| `ListThemes` | Lists summaries of the themes of an environment, in pages. |
| `GetTheme` | Returns one theme. |
| `UpdateTheme` | Replaces what a theme holds. |
| `DeleteTheme` | Deletes a theme. |
| `ExportThemes` | Returns the whole themes of an environment, in pages. |
| `GetMetadata` | Returns the feature flags of an environment. |
| `PutMetadataFlag` | Changes one feature flag of an environment. |
| `StartCodegenJob` | Starts rendering the components, forms and themes of an environment as React code. |
| `ListCodegenJobs` | Lists summaries of the code generation jobs of an environment, in pages. |
| `GetCodegenJob` | Returns one code generation job, with the URL of its files once it is done. |
| `ExchangeCodeForToken` | Answers an access token and a refresh token for the code of a Figma login. |
| `RefreshToken` | Answers a new access token for a refresh token. |
| `ListTagsForResource` | Lists the tags of a component, form or theme. |
| `TagResource` | Adds or replaces tags on a component, form or theme. |
| `UntagResource` | Removes tags from a component, form or theme. |
<!-- floci:actions:end -->

## Usage

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
APP_ID=$(aws amplify create-app --name shop --query app.appId --output text)

aws amplifyuibuilder create-theme --app-id "$APP_ID" --environment-name staging \
  --theme-to-create '{"name":"Dark","values":[{"key":"font","value":{"value":"Inter"}}]}'
aws amplifyuibuilder list-themes --app-id "$APP_ID" --environment-name staging
```

## Behavior

- An answer is the entity itself, with an `ETag`. A create answers without `modifiedAt`, which every read has.
- A name is taken once per kind in an environment: a second create is refused with `409`, "Item name already exists".
- An update replaces the entity. A member it leaves out is gone, except for the name and the tags.
- As on AWS, a refusal names no error type, so an SDK reports the status as its code: `404` for an unknown ID and `400`
  for the ID of another app or environment. The tag operations do name one.
- A value outside an enum is answered with an `errors` document that names the member.
- A form's name cannot start in lower case. A theme's can.
- The feature flags are `true` until `PutMetadataFlag` changes them, and only the five that `GetMetadata` lists exist.
- A code generation job renders the components, forms and themes the environment has when it starts, with
  `autoGenerateForms` also a create and an update form for each data model. It runs the generator AWS publishes,
  [`@aws-amplify/codegen-ui-react`](https://github.com/aws-amplify/amplify-codegen-ui), in a Node container, which
  installs it from the npm registry. Without Docker or the registry the job ends `failed`.
- The `asset` of a job is a manifest: a JSON document whose `Output` has a `downloadUrl` for every rendered file. A
  schema that cannot be rendered has an `error` there and in the job's `statusMessage`, and the job still succeeds.
  The URLs of the manifest and of its files expire together, seven days after the job is done.
- Four jobs render at once; the others wait with the status `in_progress`.
- Lists are in the order of creation, with at most 100 entities a page.

### Figma tokens

AWS documents `ExchangeCodeForToken` and `RefreshToken` only as "for internal use", so this is how Floci reads them, not
recorded behavior. If you know what AWS does, please open an issue or a pull request.

- The only provider is `figma`, and the members are those of
  [Figma's OAuth token endpoints](https://developers.figma.com/docs/rest-api/oauth-apps/). Floci takes them as the
  login of Amplify Studio's Figma import.
- Floci never calls Figma. It accepts any code, and answers tokens it makes up, which Figma does not accept.
- `RefreshToken` takes the refresh tokens Floci gave the account in the region, any number of times, and refuses others
  with `400`.
- `expiresIn` is when the access token expires, in seconds since the epoch, as AWS's reference calls it a date and time.
  It is 90 days ahead, as long as Figma's tokens last. Floci itself does not expire the tokens.

## CloudFormation

`AWS::AmplifyUIBuilder::Component`, `Form` and `Theme` take every property of their resource schemas. `Ref` returns
`<AppId>|<EnvironmentName>|<Id>`.

- `Fn::GetAtt` has `Id`, and for a component or a theme also `CreatedAt` and `ModifiedAt`.
- An update replaces the entity with what the template has, its tags included, as AWS's resource handlers do.
- A new `AppId` or `EnvironmentName` replaces the resource.
- CloudFormation does not add its `aws:cloudformation:` tags.

## Not Implemented

- The app and the environment are not looked up, so one that does not exist is accepted.
- The `clientToken` of a create or update is ignored.
- Service quotas.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_ENABLED` | `true` | Enable or disable the service |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_CODEGEN_IMAGE` | `node:22-alpine` | Image the code generation jobs run in; it needs Node.js and npm |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_DOCKER_NETWORK` | _(none)_ | Docker network for the containers of code generation jobs |
