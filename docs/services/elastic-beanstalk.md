# Elastic Beanstalk

Floci implements the AWS Elastic Beanstalk management API as a Query-protocol service with stored application, application version, configuration template, and environment state.

**Protocol:** Query — `POST /` with `Action=` form parameter, credential scope `elasticbeanstalk`

The handler also accepts Elastic Beanstalk's documented `Operation=` parameter alias.

## Supported Operations (22 total)

| Operation | Notes |
|---|---|
| `CreateApplication` | Creates an application, with its `ResourceLifecycleConfig` if given |
| `DescribeApplications` | Lists all applications or filters by `ApplicationNames.member.N` |
| `UpdateApplication` | Updates application description |
| `DeleteApplication` | Deletes an application; `TerminateEnvByForce=true` terminates active environments first |
| `CreateApplicationVersion` | Stores version metadata and optional `SourceBundle.S3Bucket` / `SourceBundle.S3Key` |
| `DescribeApplicationVersions` | Lists versions, optionally filtered by application and version labels |
| `DeleteApplicationVersion` | Removes a stored application version |
| `UpdateApplicationVersion` | Changes a version's description |
| `UpdateApplicationResourceLifecycle` | Sets the rules that delete old versions, and the service role |
| `CreateConfigurationTemplate` | Saves a configuration from a platform, another template or an environment |
| `UpdateConfigurationTemplate` | Changes a template's description and option settings |
| `DeleteConfigurationTemplate` | Removes a template; environments made from it keep their copy |
| `ListTagsForResource` | Lists the tags of an application, version, template or environment by ARN |
| `UpdateTagsForResource` | Adds and removes tags in one request |
| `CreateStorageLocation` | Creates the account's S3 bucket for the Region, once |
| `CreateEnvironment` | Creates an environment in immediate `Ready` / `Green` state, from `TemplateName` if given |
| `DescribeEnvironments` | Lists environments by application, name, ID, version, and `IncludeDeleted` |
| `UpdateEnvironment` | Updates description, version label, platform fields, and option settings, and deploys a template named by `TemplateName` |
| `TerminateEnvironment` | Marks an environment as `Terminated` |
| `DescribeConfigurationSettings` | Returns the option settings stored for an environment or a template |
| `CheckDNSAvailability` | Checks CNAME availability against stored environments |
| `ListAvailableSolutionStacks` | Returns a small built-in platform list |

### Configuration templates

A template keeps a platform and the option settings it was given. An environment created with `TemplateName` takes a
copy of both, so later changes to the template leave it alone; settings in the request go over the template's. An
`UpdateEnvironment` with `TemplateName` puts the template's settings over the environment's and leaves its platform.

`DescribeConfigurationSettings` returns the settings that were stored, while AWS adds the platform's default for every
other option. Values are not checked: AWS refuses a key pair or a security group that does not exist, for example.
A `SolutionStackName` outside the list `ListAvailableSolutionStacks` returns is accepted, as that list is short.

### Version lifecycle

The rules of `ResourceLifecycleConfig` are applied each time a version is created, as the
[developer guide](https://docs.aws.amazon.com/elasticbeanstalk/latest/dg/applications-lifecycle.html) describes: the new
version is not counted, up to 100 of the oldest go at once, and a version an environment uses, or used until less than
ten weeks ago, stays. `DeleteSourceFromS3` deletes the source bundle too, as the service role when IAM enforcement is on;
a bundle that cannot be deleted is logged and stays.

### Storage bucket

`CreateStorageLocation` creates `elasticbeanstalk-<region>-<account>` with ACLs enabled. AWS also puts a bucket policy on
it that prevents its deletion, which Floci does not.

### Names

An application name and a version label may hold any characters, `:` included: botocore's model gives each a length of
1 to 100 and no pattern. A version belongs to its application and its label alone, so application `a::b`'s version `c`
and application `a`'s version `b::c` are two versions, and deleting application `a` leaves the other's. A version that
an older Floci stored under the key such names shared moves to its own key when Floci starts.

## IAM

With IAM enforcement on (`FLOCI_SERVICES_IAM_ENFORCEMENT_ENABLED`), each request is checked as the action AWS checks
for its operation, on the resources it names, from the generated tables: an application by its name, an application
version or a configuration template by its application's name and its own, and an environment by its application's
name and its own. An environment a request names by its name alone is checked under the ARN Floci stores for it,
which carries its application's name, and so is one it names by its `EnvironmentId` alone, its name left out
(`SourceEnvironmentId` for `SwapEnvironmentCNAMEs`); an id no environment of the caller's has is checked on any
environment. An `aws:ResourceTag` condition reads the tags Floci keeps on an application, an application version, a
configuration template or an environment, and `elasticbeanstalk:InApplication`, which the developer guide says "Specifies the application that
contains the resource that the action operates on", holds the ARN of the application an application version, a
configuration template or an environment is in, read from the resource's ARN. Where names holding a `/` let the ARN
be read more than one way (version `c/d` of application `a/b`, or `b/c/d` of `a`), it is the application Floci holds
the resource in or, for one not made yet, the one of those Floci holds; none where Floci holds neither. On an
`UpdateEnvironment`,
`elasticbeanstalk:FromApplicationVersion` holds the ARN of the application version its `VersionLabel` names and
`elasticbeanstalk:FromConfigurationTemplate` that of the configuration template its `TemplateName` names, as the
developer guide says "The FromApplicationVersion condition constrains the VersionLabel parameter", each in the
application the request names or, where it names the environment alone, the environment's application, read the
same way; on a
`CreateConfigurationTemplate` or a `CreateEnvironment`, `elasticbeanstalk:FromSolutionStack` holds the ARN of the
solution stack its `SolutionStackName` names. The other `From` keys, and these on the other actions the Service
Reference lists them on, are not read: no source names the member they are read from (see [IAM](iam.md)).

A request giving an `EnvironmentName` acts on that environment: an `EnvironmentId` of another environment beside it
is refused with `InvalidParameterValue`, as is a name of spaces, which names no environment rather than leaving the
environment to the id, and `DescribeConfigurationSettings` reads an environment's settings only under its own
`ApplicationName`.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_ELASTICBEANSTALK_ENABLED` | `true` | Enable or disable the service |

## Usage Example

```bash
aws elasticbeanstalk create-application \
  --application-name sample-app

aws elasticbeanstalk create-application-version \
  --application-name sample-app \
  --version-label v1 \
  --source-bundle S3Bucket=source-bucket,S3Key=app-v1.zip

aws elasticbeanstalk create-environment \
  --application-name sample-app \
  --environment-name sample-env \
  --version-label v1 \
  --solution-stack-name "64bit Amazon Linux 2023 v4.3.0 running Docker"

aws elasticbeanstalk describe-environments \
  --application-name sample-app
```
