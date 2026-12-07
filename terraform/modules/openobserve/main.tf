# OpenObserve: receives the traces, logs and metrics every service sends over OTLP, keeps them in
# S3, and shows them.
#
# One task, single-node (`ZO_LOCAL_MODE`). The data goes to the bucket as Parquet; what it holds
# locally — the SQLite metadata (users, streams, dashboards, and the list of files in the bucket)
# and the write-ahead log of what has not reached the bucket yet — lives on EFS at `/data`, so a
# replaced task finds both. Without that metadata the bucket's files are unreachable: a task on an
# empty `/data` reports every stream as missing.
#
# Internal only, as Jaeger is: no target group, no listener rule. The services send to
# `openobserve.<namespace>`; the UI is reached through the Tailscale proxy. Ingestion takes basic
# auth with the root user, which the services read as `OTEL_EXPORTER_OTLP_HEADERS` from the secret
# this module writes, through their task definitions' `secrets`.

locals {
  name = "${var.project_name}-${var.environment}-openobserve"

  # What the services send, URL-encoded as `OTEL_EXPORTER_OTLP_HEADERS` takes it.
  otlp_headers = join(",", [
    "Authorization=Basic%20${base64encode("${var.root_user_email}:${random_password.root.result}")}",
    "organization=${var.organization}",
  ])

  # On by default in OpenObserve and of no use here: browser checks, profiling, and the usage and
  # telemetry reports to OpenObserve itself.
  quiet = [
    { name = "ZO_SYNTHETICS_ENABLED", value = "false" },
    { name = "ZO_FEATURE_PROFILING_ENABLED", value = "false" },
    { name = "ZO_USAGE_REPORTING_ENABLED", value = "false" },
    { name = "ZO_TELEMETRY", value = "false" },
  ]

  # Where the bucket is reached: AWS's own resolver, or LocalStack's name for itself.
  s3_endpoint_env = var.s3_endpoint_url == "" ? [] : [
    { name = "ZO_S3_SERVER_URL", value = var.s3_endpoint_url },
  ]
}

resource "aws_cloudwatch_log_group" "openobserve" {
  name              = "/ecs/${local.name}"
  retention_in_days = 14
}

# ─── The root user, and what the services send ──────────────────────────────

resource "random_password" "root" {
  length           = 32
  special          = true
  override_special = "!#%*-_"
  min_upper        = 1
  min_lower        = 1
  min_numeric      = 1
  min_special      = 1
}

resource "aws_secretsmanager_secret" "root_password" {
  name        = "${local.name}-root-password"
  description = "OpenObserve's root user password, for the UI"
}

resource "aws_secretsmanager_secret_version" "root_password" {
  secret_id     = aws_secretsmanager_secret.root_password.id
  secret_string = random_password.root.result
}

resource "aws_secretsmanager_secret" "otlp_headers" {
  name        = "${local.name}-otlp-headers"
  description = "OTEL_EXPORTER_OTLP_HEADERS for every service that sends to OpenObserve: the root user's basic auth and the organization"
}

resource "aws_secretsmanager_secret_version" "otlp_headers" {
  secret_id     = aws_secretsmanager_secret.otlp_headers.id
  secret_string = local.otlp_headers
}

# ECS reads both before a container starts, with the execution role every task shares: this task's
# own password, and the headers for the backoffice, the relay and every location's API.
data "aws_iam_policy_document" "read_secrets" {
  statement {
    sid     = "ReadOpenObserveSecrets"
    effect  = "Allow"
    actions = ["secretsmanager:GetSecretValue"]
    resources = [
      aws_secretsmanager_secret.root_password.arn,
      aws_secretsmanager_secret.otlp_headers.arn,
    ]
  }
}

resource "aws_iam_role_policy" "read_secrets" {
  name   = "${local.name}-read-secrets"
  role   = var.execution_role_name
  policy = data.aws_iam_policy_document.read_secrets.json
}

# ─── The bucket ─────────────────────────────────────────────────────────────

# No lifecycle rule: OpenObserve deletes what retention expires and drops it from its file list; an
# expiry of the bucket's own would leave that list naming files that are gone.
resource "aws_s3_bucket" "data" {
  bucket = "${local.name}-data"
}

resource "aws_s3_bucket_public_access_block" "data" {
  bucket                  = aws_s3_bucket.data.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

# ─── /data on EFS ───────────────────────────────────────────────────────────
#
# Where `persist_data` is off — LocalStack, whose licence has no EFS — `/data` is the task's own
# disk instead, and a replaced task starts with nothing it had.

resource "aws_efs_file_system" "data" {
  count = var.persist_data ? 1 : 0

  creation_token = "${local.name}-data"
  encrypted      = true

  performance_mode = "generalPurpose"
  throughput_mode  = "bursting"

  tags = {
    Name = "${local.name}-data"
  }
}

resource "aws_security_group" "efs" {
  count = var.persist_data ? 1 : 0

  name        = "${local.name}-efs"
  description = "EFS mount targets for OpenObserve"
  vpc_id      = var.vpc_id

  ingress {
    description     = "NFS from OpenObserve"
    from_port       = 2049
    to_port         = 2049
    protocol        = "tcp"
    security_groups = [aws_security_group.openobserve.id]
  }

  tags = {
    Name = "${local.name}-efs"
  }
}

# Keyed by position, as rqlite's are: a subnet id is unknown at plan time when the subnets are
# managed here, and a key must be known.
resource "aws_efs_mount_target" "data" {
  for_each = var.persist_data ? { for index, id in var.subnet_ids : tostring(index) => id } : {}

  file_system_id  = aws_efs_file_system.data[0].id
  subnet_id       = each.value
  security_groups = [aws_security_group.efs[0].id]
}

resource "aws_efs_access_point" "data" {
  count = var.persist_data ? 1 : 0

  file_system_id = aws_efs_file_system.data[0].id

  posix_user {
    uid = 0
    gid = 0
  }

  root_directory {
    path = "/openobserve"

    creation_info {
      owner_uid   = 0
      owner_gid   = 0
      permissions = "0755"
    }
  }

  tags = {
    Name = "${local.name}-data"
  }
}

# ─── What the task may do ───────────────────────────────────────────────────

resource "aws_iam_role" "task" {
  name = "${local.name}-task"

  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Action    = "sts:AssumeRole"
      Effect    = "Allow"
      Principal = { Service = "ecs-tasks.amazonaws.com" }
    }]
  })
}

# The bucket it keeps its data in, and the file system it keeps its metadata on: Fargate mounts EFS
# with the task role.
resource "aws_iam_role_policy" "task" {
  name = "${local.name}-storage"
  role = aws_iam_role.task.id

  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat([
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"]
        Resource = "${aws_s3_bucket.data.arn}/*"
      },
      {
        Effect   = "Allow"
        Action   = "s3:ListBucket"
        Resource = aws_s3_bucket.data.arn
      },
      ], [for file_system in aws_efs_file_system.data : {
        Effect = "Allow"
        Action = [
          "elasticfilesystem:ClientMount",
          "elasticfilesystem:ClientWrite",
          "elasticfilesystem:ClientRootAccess",
        ]
        Resource = file_system.arn
    }])
  })
}

# ─── The service ────────────────────────────────────────────────────────────

resource "aws_security_group" "openobserve" {
  name        = local.name
  description = "OpenObserve: OTLP from the services, the UI from the Tailscale proxy"
  vpc_id      = var.vpc_id

  ingress {
    description     = "OTLP over gRPC from the services that send telemetry"
    from_port       = var.grpc_port
    to_port         = var.grpc_port
    protocol        = "tcp"
    security_groups = var.sender_security_group_ids
  }

  dynamic "ingress" {
    for_each = length(var.ui_security_group_ids) > 0 ? [1] : []
    content {
      description     = "The UI and its API, from the tailnet through the Tailscale proxy"
      from_port       = var.http_port
      to_port         = var.http_port
      protocol        = "tcp"
      security_groups = var.ui_security_group_ids
    }
  }

  # Pulling its image, writing to the bucket and mounting the file system.
  egress {
    description = "Allow all outbound traffic"
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  tags = {
    Name = "${local.name}-sg"
  }
}

resource "aws_ecs_task_definition" "openobserve" {
  family                   = local.name
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.container_cpu
  memory                   = var.container_memory
  execution_role_arn       = var.execution_role_arn
  task_role_arn            = aws_iam_role.task.arn

  dynamic "volume" {
    for_each = var.persist_data ? [1] : []

    content {
      name = "data"

      efs_volume_configuration {
        file_system_id     = aws_efs_file_system.data[0].id
        transit_encryption = "ENABLED"

        authorization_config {
          access_point_id = aws_efs_access_point.data[0].id
          iam             = "ENABLED"
        }
      }
    }
  }

  # No container health check: the image has neither a shell nor curl to run one with.
  container_definitions = jsonencode([{
    name      = "openobserve"
    image     = var.image
    essential = true

    portMappings = [
      { containerPort = var.http_port, protocol = "tcp" },
      { containerPort = var.grpc_port, protocol = "tcp" },
    ]

    mountPoints = var.persist_data ? [{
      sourceVolume  = "data"
      containerPath = "/data"
      readOnly      = false
    }] : []

    environment = concat([
      { name = "ZO_ROOT_USER_EMAIL", value = var.root_user_email },
      { name = "ZO_DATA_DIR", value = "/data" },
      { name = "ZO_HTTP_PORT", value = tostring(var.http_port) },
      { name = "ZO_GRPC_PORT", value = tostring(var.grpc_port) },

      # Single node, its data in the bucket. No keys: the task role's credentials, or the ones
      # LocalStack gives its tasks.
      { name = "ZO_LOCAL_MODE", value = "true" },
      { name = "ZO_LOCAL_MODE_STORAGE", value = "s3" },
      { name = "ZO_S3_BUCKET_NAME", value = aws_s3_bucket.data.bucket },
      { name = "ZO_S3_REGION_NAME", value = var.aws_region },

      # Within the task's memory: a quarter of it for what is not in the bucket yet, which
      # OpenObserve would otherwise size from the host's, and a cap on the disk cache, half the free
      # disk else.
      { name = "ZO_MEM_TABLE_MAX_SIZE", value = tostring(floor(var.container_memory / 4)) },
      { name = "ZO_DISK_CACHE_MAX_SIZE", value = tostring(var.disk_cache_mib) },
      { name = "ZO_COMPACT_DATA_RETENTION_DAYS", value = tostring(var.retention_days) },
    ], local.s3_endpoint_env, local.quiet)

    secrets = [{
      name      = "ZO_ROOT_USER_PASSWORD"
      valueFrom = aws_secretsmanager_secret.root_password.arn
    }]

    logConfiguration = {
      logDriver = "awslogs"
      options = {
        "awslogs-group"         = aws_cloudwatch_log_group.openobserve.name
        "awslogs-region"        = var.aws_region
        "awslogs-stream-prefix" = "openobserve"
      }
    }
  }])
}

# None where Cloud Map is off: then `modules/local-discovery` keeps the name, the service's
# `DiscoveryName` tag.
resource "aws_service_discovery_service" "openobserve" {
  count = var.service_discovery_namespace_id == "" ? 0 : 1
  name  = "openobserve"

  dns_config {
    namespace_id = var.service_discovery_namespace_id

    dns_records {
      ttl  = 10
      type = "A"
    }

    routing_policy = "MULTIVALUE"
  }
}

resource "aws_ecs_service" "openobserve" {
  name            = local.name
  cluster         = var.cluster_id
  task_definition = aws_ecs_task_definition.openobserve.arn
  desired_count   = 1
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = var.subnet_ids
    security_groups  = [aws_security_group.openobserve.id]
    assign_public_ip = true
  }

  dynamic "service_registries" {
    for_each = aws_service_discovery_service.openobserve[*].arn

    content {
      registry_arn = service_registries.value
    }
  }

  tags = {
    DiscoveryName = "openobserve"
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  # Stop-then-start: SQLite on `/data` takes one writer, never two tasks at once.
  deployment_minimum_healthy_percent = 0
  deployment_maximum_percent         = 100

  # A task started before the mount targets exist cannot mount the file system.
  depends_on = [aws_efs_mount_target.data]
}
