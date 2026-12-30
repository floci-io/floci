# Transcribe

**Protocol:** JSON 1.1
**Header:** `X-Amz-Target: Transcribe.<Action>`
**Endpoint prefix:** `transcribe`

Floci serves the control plane of Amazon Transcribe for applications that create, inspect, list and delete
transcription jobs, custom vocabularies, medical vocabularies and vocabulary filters. Jobs are `COMPLETED` at once.

No real audio transcription is performed. `StartTranscriptionJob` accepts the
media URI and returns a synthetic `TranscriptFileUri` in the response so AWS SDK
and CLI clients can exercise their Transcribe control-flow code locally.

## Supported Operations

| Operation | Notes |
|-----------|-------|
| `StartTranscriptionJob` | Creates an in-memory job and returns it as `COMPLETED` |
| `GetTranscriptionJob` | Returns a stored job by `TranscriptionJobName` |
| `ListTranscriptionJobs` | Lists jobs with optional `Status`, `JobNameContains`, and `MaxResults` filters |
| `DeleteTranscriptionJob` | Removes a stored job |
| `CreateVocabulary` | Creates a vocabulary from `Phrases` or a file in S3 |
| `GetVocabulary` | Returns a vocabulary with a `DownloadUri` for its table |
| `ListVocabularies` | Lists vocabularies, filtered by state and name, in pages of 5 by default |
| `UpdateVocabulary` | Replaces the terms of a vocabulary |
| `DeleteVocabulary` | Removes a vocabulary |
| `CreateMedicalVocabulary` | Creates a medical vocabulary from a table in S3 |
| `GetMedicalVocabulary` | Returns a medical vocabulary with a `DownloadUri` |
| `ListMedicalVocabularies` | Lists medical vocabularies |
| `UpdateMedicalVocabulary` | Replaces the table of a medical vocabulary |
| `DeleteMedicalVocabulary` | Removes a medical vocabulary |
| `CreateVocabularyFilter` | Creates a vocabulary filter from `Words` or a file in S3 |
| `GetVocabularyFilter` | Returns a vocabulary filter with a `DownloadUri` |
| `ListVocabularyFilters` | Lists vocabulary filters |
| `UpdateVocabularyFilter` | Replaces the words of a vocabulary filter |
| `DeleteVocabularyFilter` | Removes a vocabulary filter |
| `TagResource` | Adds or overwrites tags of a job, vocabulary, medical vocabulary or vocabulary filter |
| `UntagResource` | Removes tags by key |
| `ListTagsForResource` | Lists the tags of a job, vocabulary, medical vocabulary or vocabulary filter |

`StartTranscriptionJob` and the `Create` operations accept `Tags`. A job returns its tags in `TranscriptionJob.Tags`.

`LanguageCode` defaults to `en-US` and `MediaFormat` defaults to `mp4` when
they are omitted from `StartTranscriptionJob`.

With IAM enforcement on, each action is checked on the resources the AWS Service Authorization
Reference lists for it, read from the request: `GetTranscriptionJob` and `DeleteTranscriptionJob`
on `arn:aws:transcribe:<region>:<account>:transcription-job/<TranscriptionJobName>`, and the operations
that read, update or delete a vocabulary on `vocabulary/<VocabularyName>`, `medical-vocabulary/<VocabularyName>`
or `vocabulary-filter/<VocabularyFilterName>`. The reference lists no resource type for
`StartTranscriptionJob` and the `Create` operations, so they are checked on `*`, as are the list operations.
`aws:ResourceTag` conditions read the tags of all four types.

## Vocabularies and vocabulary filters

A create or an update is answered with the state `PENDING`, as on AWS, and the next read shows `READY` or `FAILED`.
Terms come from the request or from a UTF-8 file of at most 50 KB, named by an `s3://` or `https://` URI, in a bucket of
the caller's account and the Region of the request. AWS also reads another account's bucket when its policy allows it.

- A vocabulary file is a table with the columns `Phrase`, `SoundsLike`, `IPA` and `DisplayAs`, or a list of entries. A
  medical vocabulary takes only the table. A file that breaks the developer guide's rules makes the vocabulary
  `FAILED`, with the first broken rule in `FailureReason`.
- A vocabulary filter file has one word on each line. A filter has no state, so a file with an invalid entry is
  refused.
- `DownloadUri` works for 15 minutes. It returns the file as it was given, or a table made from `Phrases`.
- An account can have 100 of each kind in a Region.
- `DataAccessRoleArn` and `EncryptionConfiguration` are recorded and returned. The file is read without checking the
  caller's or the role's permissions in S3, and the KMS key encrypts nothing.
- The character sets of each language are not checked.
- Jobs do not use vocabularies or filters, nor check that the ones they name exist.

## Configuration

| Variable | Default | Description |
|---|---|---|
| `FLOCI_SERVICES_TRANSCRIBE_ENABLED` | `true` | Enable or disable the service |

## Examples

```bash
export AWS_ENDPOINT_URL=http://localhost:4566
export AWS_DEFAULT_REGION=us-east-1
export AWS_ACCESS_KEY_ID=test
export AWS_SECRET_ACCESS_KEY=test

aws transcribe start-transcription-job \
  --transcription-job-name floci-demo \
  --media MediaFileUri=s3://my-bucket/audio.mp3 \
  --language-code en-US \
  --media-format mp3

aws transcribe get-transcription-job \
  --transcription-job-name floci-demo

aws transcribe create-vocabulary \
  --vocabulary-name floci-vocab \
  --language-code en-US \
  --phrases Los-Angeles Eva-Maria

aws transcribe list-vocabularies \
  --name-contains floci
```

```python
import boto3

client = boto3.client(
    "transcribe",
    endpoint_url="http://localhost:4566",
    region_name="us-east-1",
)

client.start_transcription_job(
    TranscriptionJobName="floci-demo",
    Media={"MediaFileUri": "s3://my-bucket/audio.mp3"},
    LanguageCode="en-US",
    MediaFormat="mp3",
)

job = client.get_transcription_job(TranscriptionJobName="floci-demo")
print(job["TranscriptionJob"]["TranscriptionJobStatus"])  # COMPLETED
```

## Related Docs

- [Services overview](index.md)
- [AWS CLI & SDK setup](../getting-started/aws-setup.md)
- [Environment variables](../configuration/environment-variables.md)

## Out of Scope

- Real speech-to-text processing or audio file parsing.
- Writing transcript JSON objects to S3.
- Persistent job storage across restarts.
- Streaming, medical transcription jobs, call analytics, and other Transcribe APIs
  beyond the operations listed above.
