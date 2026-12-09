#!/usr/bin/env bats
# Athena as the installed AWS CLI sends it: REST-JSON from 2.43.1, JSON 1.1 before.

setup() {
    load 'test_helper/common-setup'
    WORK_GROUP="$(unique_name athena-wg)"
}

teardown() {
    aws_cmd athena delete-work-group --work-group "$WORK_GROUP" --recursive-delete-option >/dev/null 2>&1 || true
}

work_group_arn() {
    json_get "$(aws_cmd sts get-caller-identity)" '.Account' \
        | xargs -I{} echo "arn:aws:athena:${AWS_DEFAULT_REGION}:{}:workgroup/${WORK_GROUP}"
}

@test "Athena: create, get, update and list a work group" {
    run aws_cmd athena create-work-group --name "$WORK_GROUP" --description "created by the CLI"
    assert_success

    run aws_cmd athena get-work-group --work-group "$WORK_GROUP"
    assert_success
    [ "$(json_get "$output" '.WorkGroup.Name')" = "$WORK_GROUP" ]
    [ "$(json_get "$output" '.WorkGroup.Description')" = "created by the CLI" ]

    run aws_cmd athena update-work-group --work-group "$WORK_GROUP" --description "updated by the CLI"
    assert_success
    run aws_cmd athena get-work-group --work-group "$WORK_GROUP"
    assert_success
    [ "$(json_get "$output" '.WorkGroup.Description')" = "updated by the CLI" ]

    run aws_cmd athena list-work-groups --max-results 50
    assert_success
    [ "$(json_get "$output" "[.WorkGroups[].Name] | index(\"$WORK_GROUP\") != null")" = "true" ]
}

@test "Athena: tag and untag a work group" {
    aws_cmd athena create-work-group --name "$WORK_GROUP" >/dev/null
    local arn
    arn="$(work_group_arn)"

    run aws_cmd athena tag-resource --resource-arn "$arn" \
        --tags Key=team,Value=data Key=stage,Value=dev Key=owner,Value=Alice
    assert_success

    run aws_cmd athena untag-resource --resource-arn "$arn" --tag-keys team stage
    assert_success

    run aws_cmd athena list-tags-for-resource --resource-arn "$arn"
    assert_success
    [ "$(json_get "$output" '[.Tags[].Key] | join(",")')" = "owner" ]
}

@test "Athena: named queries of a work group" {
    aws_cmd athena create-work-group --name "$WORK_GROUP" >/dev/null

    run aws_cmd athena create-named-query --name "q" --database default \
        --query-string "SELECT 1" --work-group "$WORK_GROUP"
    assert_success
    local id
    id="$(json_get "$output" '.NamedQueryId')"

    run aws_cmd athena list-named-queries --work-group "$WORK_GROUP"
    assert_success
    [ "$(json_get "$output" '.NamedQueryIds | join(",")')" = "$id" ]

    run aws_cmd athena get-named-query --named-query-id "$id"
    assert_success
    [ "$(json_get "$output" '.NamedQuery.WorkGroup')" = "$WORK_GROUP" ]

    run aws_cmd athena delete-work-group --work-group "$WORK_GROUP"
    assert_failure
    assert_output --partial "InvalidRequestException"

    run aws_cmd athena delete-work-group --work-group "$WORK_GROUP" --recursive-delete-option
    assert_success
}

@test "Athena: a work group that does not exist" {
    run aws_cmd athena get-work-group --work-group "$WORK_GROUP"
    assert_failure
    assert_output --partial "InvalidRequestException"
}
