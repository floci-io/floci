#!/usr/bin/env bats
# aws_bedrock_model_invocation_logging_configuration must apply, read back without drift, and destroy.
# Reproduces https://github.com/floci-io/floci/issues/11054.

bedrock_terraform() {
    "${IAC_BIN:-terraform}" -chdir="${BATS_FILE_TMPDIR}/bedrock-invocation-logging-tf" "$@"
}

setup_file() {
    load 'test_helper/common-setup'

    local fixture_source
    fixture_source="$(dirname "$BATS_TEST_FILENAME")/bedrock-invocation-logging-tf"
    mkdir -p "${BATS_FILE_TMPDIR}/bedrock-invocation-logging-tf"
    cp "$fixture_source/main.tf" "${BATS_FILE_TMPDIR}/bedrock-invocation-logging-tf/"

    run bedrock_terraform init -input=false -no-color
    assert_success
}

setup() {
    load 'test_helper/common-setup'
}

teardown_file() {
    load 'test_helper/common-setup'

    if [ -f "${BATS_FILE_TMPDIR}/bedrock-invocation-logging-tf/terraform.tfstate" ]; then
        if ! bedrock_terraform destroy -var="endpoint=${FLOCI_ENDPOINT}" \
            -input=false -auto-approve -no-color; then
            echo "# Bedrock invocation logging fixture cleanup failed; see the destroy output above." >&3
        fi
    fi
}

@test "Bedrock model invocation logging configuration: create, plan without drift, and destroy" {
    run bedrock_terraform apply -var="endpoint=${FLOCI_ENDPOINT}" -input=false -auto-approve -no-color
    assert_success
    assert_output --partial "1 added, 0 changed, 0 destroyed"

    run bedrock_terraform plan -var="endpoint=${FLOCI_ENDPOINT}" -input=false -no-color -detailed-exitcode
    assert_success

    run bedrock_terraform output -raw id
    assert_success
    assert_output "us-east-1"

    run bedrock_terraform destroy -var="endpoint=${FLOCI_ENDPOINT}" -input=false -auto-approve -no-color
    assert_success
    assert_output --partial "1 destroyed"
    run bedrock_terraform state list
    assert_success
    assert_output ''
}
