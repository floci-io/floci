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
- Lists are in the order of creation, with at most 100 entities a page.

## CloudFormation

`AWS::AmplifyUIBuilder::Component`, `Form` and `Theme` take every property of their resource schemas. `Ref` returns
`<AppId>|<EnvironmentName>|<Id>`.

- `Fn::GetAtt` has `Id`, and for a component or a theme also `CreatedAt` and `ModifiedAt`.
- An update replaces the entity with what the template has, its tags included, as AWS's resource handlers do.
- A new `AppId` or `EnvironmentName` replaces the resource.
- CloudFormation does not add its `aws:cloudformation:` tags.

## Not Implemented

- `StartCodegenJob`, `GetCodegenJob` and `ListCodegenJobs`.
- `ExchangeCodeForToken` and `RefreshToken`, which AWS marks as for internal use.
- The app and the environment are not looked up, so one that does not exist is accepted.
- The `clientToken` of a create or update is ignored.
- Service quotas.

## Configuration

| Variable | Default | Description |
| --- | --- | --- |
| `FLOCI_SERVICES_AMPLIFYUIBUILDER_ENABLED` | `true` | Enable or disable the service |
