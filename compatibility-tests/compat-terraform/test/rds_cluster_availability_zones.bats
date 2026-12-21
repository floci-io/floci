#!/usr/bin/env bats

setup_file() {
    load 'test_helper/common-setup'

    AZ_TF_DIR="$(cd "$(dirname "$BATS_TEST_FILENAME")/rds-cluster-availability-zones-tf" && pwd)"
    cd "$AZ_TF_DIR"

    echo "# === RDS Cluster Availability Zones Test ===" >&3
    echo "# Endpoint: $FLOCI_ENDPOINT" >&3
    echo "# Config: $AZ_TF_DIR" >&3

    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true

    echo "# --- terraform init ---" >&3
    run terraform init -input=false -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform init failed: $output" >&3
        return 1
    fi

    echo "# --- terraform apply ---" >&3
    run terraform apply -var="endpoint=${FLOCI_ENDPOINT}" -input=false -auto-approve -no-color
    if [ "$status" -ne 0 ]; then
        echo "# terraform apply failed: $output" >&3
        return 1
    fi
}

teardown_file() {
    load 'test_helper/common-setup'

    AZ_TF_DIR="$(cd "$(dirname "$BATS_TEST_FILENAME")/rds-cluster-availability-zones-tf" && pwd)"
    cd "$AZ_TF_DIR"

    terraform destroy -var="endpoint=${FLOCI_ENDPOINT}" -input=false -auto-approve -no-color || true
    rm -rf .terraform .terraform.lock.hcl terraform.tfstate* 2>/dev/null || true
}

setup() {
    load 'test_helper/common-setup'
    AZ_TF_DIR="$(cd "$(dirname "$BATS_TEST_FILENAME")/rds-cluster-availability-zones-tf" && pwd)"
}

@test "RDS cluster availability zones: the named zones are read back" {
    run terraform -chdir="$AZ_TF_DIR" output -raw named_zones
    assert_success
    assert_output "us-east-1a,us-east-1b,us-east-1c"

    run aws_cmd rds describe-db-clusters --db-cluster-identifier floci-rds-cluster-azs-named
    assert_success
    [ "$(json_get "$output" '.DBClusters[0].AvailabilityZones | sort | join(",")')" = "us-east-1a,us-east-1b,us-east-1c" ]
}

@test "RDS cluster availability zones: a cluster naming none reports three zones" {
    run terraform -chdir="$AZ_TF_DIR" output -raw default_zones
    assert_success
    assert_output "us-east-1a,us-east-1b,us-east-1c"
}

@test "RDS cluster availability zones: plan after apply reports no changes" {
    cd "$AZ_TF_DIR"
    run terraform plan -var="endpoint=${FLOCI_ENDPOINT}" -input=false -no-color -detailed-exitcode
    assert_success
    assert_output --partial "No changes"
}
