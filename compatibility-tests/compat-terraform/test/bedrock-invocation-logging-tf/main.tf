terraform {
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

variable "endpoint" {
  type    = string
  default = "http://localhost:4566"
}

provider "aws" {
  region     = "us-east-1"
  access_key = "941000000011"
  secret_key = "floci-compat-bedrock-invocation-logging"

  skip_credentials_validation = true
  skip_metadata_api_check     = true
  skip_requesting_account_id  = true
  skip_region_validation      = true

  endpoints {
    bedrock = var.endpoint
  }
}

resource "aws_bedrock_model_invocation_logging_configuration" "this" {
  logging_config {
    embedding_data_delivery_enabled = true
    image_data_delivery_enabled     = false
    text_data_delivery_enabled      = true
    video_data_delivery_enabled     = false

    cloudwatch_config {
      log_group_name = "/aws/bedrock/floci-compat-invocations"
      role_arn       = "arn:aws:iam::941000000011:role/floci-compat-bedrock-logging"

      large_data_delivery_s3_config {
        bucket_name = "floci-compat-bedrock-large-data"
        key_prefix  = "large/"
      }
    }

    s3_config {
      bucket_name = "floci-compat-bedrock-invocation-logs"
      key_prefix  = "invocations/"
    }
  }
}

output "id" {
  value = aws_bedrock_model_invocation_logging_configuration.this.id
}
