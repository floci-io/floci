resource "aws_rds_cluster" "named" {
  cluster_identifier  = "floci-rds-cluster-azs-named"
  engine              = "aurora-postgresql"
  engine_version      = "16.3"
  master_username     = "app"
  master_password     = "changeme123!"
  skip_final_snapshot = true
  availability_zones  = ["us-east-1b", "us-east-1c", "us-east-1a"]
}

resource "aws_rds_cluster" "defaulted" {
  cluster_identifier  = "floci-rds-cluster-azs-default"
  engine              = "aurora-postgresql"
  engine_version      = "16.3"
  master_username     = "app"
  master_password     = "changeme123!"
  skip_final_snapshot = true
}

output "named_zones" {
  value = join(",", sort(tolist(aws_rds_cluster.named.availability_zones)))
}

output "default_zones" {
  value = join(",", sort(tolist(aws_rds_cluster.defaulted.availability_zones)))
}
