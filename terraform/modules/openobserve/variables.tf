variable "project_name" {
  description = "Project name, the first part of every resource's name"
  type        = string
}

variable "environment" {
  description = "Environment name, the second part of every resource's name"
  type        = string
}

variable "aws_region" {
  description = "Region the bucket and the log group are in"
  type        = string
}

variable "cluster_id" {
  description = "ECS cluster the service runs in"
  type        = string
}

variable "vpc_id" {
  description = "VPC the security groups are in"
  type        = string
}

variable "subnet_ids" {
  description = "Subnets the task runs in, and the file system's mount targets: public, since the task carries its own address and pulls its image through the internet gateway."
  type        = list(string)
}

variable "service_discovery_namespace_id" {
  description = "Cloud Map namespace the service registers in, as `openobserve`. Empty where Cloud Map is off, and then its name is its `DiscoveryName` tag."
  type        = string
}

variable "execution_role_arn" {
  description = "Role ECS itself assumes to pull the image, write the logs and read the secrets: the one every task shares"
  type        = string
}

variable "execution_role_name" {
  description = "The same role, by name: the one allowed to read the root password and the services' OTLP headers"
  type        = string
}

variable "sender_security_group_ids" {
  description = "Groups of the tasks that send telemetry: the services and every location's API"
  type        = list(string)
}

variable "ui_security_group_ids" {
  description = "Groups allowed to reach the UI: the Tailscale proxy's, when there is one. Empty, and nothing is."
  type        = list(string)
  default     = []
}

variable "persist_data" {
  description = "`/data` on EFS, so a replaced task keeps the metadata that finds the bucket's data and what has not reached the bucket yet. Off where there is no EFS — LocalStack's licence has none — and then `/data` is the task's own disk."
  type        = bool
  default     = true
}

variable "s3_endpoint_url" {
  description = "Where the task reaches S3. Empty against AWS, which selects the real resolver; LocalStack's name for itself in the `local` environment."
  type        = string
  default     = ""
}

variable "image" {
  description = "OpenObserve's image, from its public registry. A version, never `latest`."
  type        = string
  default     = "public.ecr.aws/zinclabs/openobserve:v1.2.0"
}

variable "root_user_email" {
  description = "The root user's email, its login for the UI and the user the services ingest as"
  type        = string
  default     = "admin@captal.local"
}

variable "organization" {
  description = "The organization the services ingest into: OpenObserve's own default"
  type        = string
  default     = "default"
}

variable "http_port" {
  description = "The UI, its API, and OTLP over HTTP"
  type        = number
  default     = 5080
}

variable "grpc_port" {
  description = "OTLP over gRPC, the port the services send to"
  type        = number
  default     = 5081
}

variable "retention_days" {
  description = "Days a stream keeps its data unless its own settings say otherwise: OpenObserve's global retention, at least 3"
  type        = number
  default     = 14
}

variable "disk_cache_mib" {
  description = "The cache of the bucket's files on the task's own disk, in MiB"
  type        = number
  default     = 1024
}

variable "container_cpu" {
  description = "Fargate CPU units"
  type        = number
  default     = 1024
}

variable "container_memory" {
  description = "Fargate memory in MiB: a quarter of it for what has not reached the bucket yet"
  type        = number
  default     = 2048
}
