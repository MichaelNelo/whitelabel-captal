locals {
  name_prefix                 = "${var.project_name}-${var.environment}"
  service_discovery_namespace = "${var.project_name}.local"

  # Where every service sends its traces: OpenObserve's name in Cloud Map where it runs, Jaeger's
  # otherwise, each fixed in its module. Written out here rather than read from the module, so the
  # services that send to it do not depend on the group that admits them.
  otlp_endpoint = (
    var.enable_openobserve
    ? "http://openobserve.${local.service_discovery_namespace}:5081"
    : "http://jaeger.${local.service_discovery_namespace}:4317"
  )

  # The credentials they send with it, as OTEL_EXPORTER_OTLP_HEADERS: OpenObserve takes basic auth,
  # Jaeger takes none.
  otlp_headers_secret_arn = var.enable_openobserve ? module.openobserve[0].otlp_headers_secret_arn : ""
}

# ECS tasks security group (created here for shared reference by app and rqlite modules)
resource "aws_security_group" "ecs_tasks" {
  name        = "${local.name_prefix}-ecs-tasks"
  description = "Security group for ECS tasks"
  vpc_id      = local.vpc_id

  ingress {
    description     = "Allow traffic from ALB"
    from_port       = var.container_port
    to_port         = var.container_port
    protocol        = "tcp"
    security_groups = [module.alb.security_group_id]
  }

  egress {
    description = "Allow all outbound traffic"
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }

  tags = {
    Name = "${local.name_prefix}-ecs-tasks-sg"
  }

  # Ingress beyond the load balancer's goes in separate `aws_vpc_security_group_ingress_rule`s, as
  # on rqlite's group: a group that names this one cannot be named inline here without a cycle, and
  # the authoritative inline list would revoke a separate rule on every apply.
  lifecycle {
    ignore_changes = [ingress]
  }
}

# S3 Backend for Terraform state
module "s3_backend" {
  source = "./modules/s3-backend"

  project_name = var.project_name
  environment  = var.environment
}

# The account's default VPC, rather than one of our own.
#
# Every ECS task here runs in a public subnet with an address of its own and is isolated by
# security group alone: ingress on the container port from the load balancer's group, and nothing
# else. That was already the topology -- `enable_nat_gateway` defaulted to false and no environment
# set it -- so the VPC module was building private subnets, route tables, an EIP and a NAT gateway
# that nothing used, at about USD 32 a month per availability zone.
#
# Default subnets are public: they route to the account's internet gateway and auto-assign public
# IPs, which is exactly what a task needs to reach ECR without a NAT. LocalStack provides the same
# shape (172.31.0.0/16 with one subnet per AZ), so local and deployed share this part rather than
# diverging.
#
# What is given up: the private-subnet option, which was the second layer behind the security
# groups. The groups are the only control now, so a rule with a CIDR source rather than a group
# source is exposed the moment it applies -- see `aws_security_group.ecs_tasks` above, which allows
# the load balancer's group and nothing wider.
data "aws_vpc" "default" {
  default = true
}

data "aws_subnets" "default" {
  filter {
    name   = "vpc-id"
    values = [data.aws_vpc.default.id]
  }

  # One per availability zone, which is what makes them the *default* subnets rather than anything
  # else that may have been created in this VPC by hand.
  filter {
    name   = "default-for-az"
    values = ["true"]
  }
}

locals {
  vpc_id              = data.aws_vpc.default.id
  vpc_cidr            = data.aws_vpc.default.cidr_block
  public_subnet_ids   = data.aws_subnets.default.ids
  workload_subnet_ids = data.aws_subnets.default.ids
}

# ECR — the API image every location runs, the backoffice's, and the relay's. rqlite's repository
# is its module's own.
module "ecr" {
  source = "./modules/ecr"

  environment = var.environment
}

# Every image pushed by the apply when its version changes, and named by digest from then on. The
# build makes each one first, as `captal-<name>:latest`: `mill <module>.image`. One call each, so
# a new version of one replaces only its own task definition.
module "rqlite_image" {
  source = "./modules/image"

  repository_url   = module.rqlite.ecr_repository_url
  tag              = var.rqlite_image_tag
  local_image      = "captal-rqlite:latest"
  aws_region       = var.aws_region
  aws_endpoint_url = var.aws_endpoint_url
}

module "api_image" {
  source = "./modules/image"

  repository_url   = module.ecr.api_repository_url
  tag              = var.image_tag
  local_image      = "captal-api:latest"
  aws_region       = var.aws_region
  aws_endpoint_url = var.aws_endpoint_url
}

module "mcp_image" {
  source = "./modules/image"

  repository_url   = module.ecr.mcp_repository_url
  tag              = var.mcp_image_tag
  local_image      = "captal-mcp:latest"
  aws_region       = var.aws_region
  aws_endpoint_url = var.aws_endpoint_url
}

module "cdc_image" {
  source = "./modules/image"

  repository_url   = module.ecr.cdc_repository_url
  tag              = var.cdc_image_tag
  local_image      = "captal-cdc:latest"
  aws_region       = var.aws_region
  aws_endpoint_url = var.aws_endpoint_url
}

# `cli_releases` was here: a public bucket holding versioned `captal` CLI artifacts for operators to
# download. The CLI was deleted and the backoffice replaced it, so there is nothing to publish.
#
# `modules/cdn` went with it -- a Lambda@Edge CDN that `modules/cloudfront` superseded, and that had
# already stopped being referenced from this file.

# ALB (initial setup without HTTPS)
module "alb" {
  source = "./modules/alb"

  project_name      = var.project_name
  environment       = var.environment
  vpc_id            = local.vpc_id
  public_subnet_ids = local.public_subnet_ids
  container_port    = var.container_port
  # The port it answers on from outside, where that is not the scheme's own: LocalStack's gateway.
  http_port = var.public_port != 0 ? var.public_port : 80
}

# The names the services reach each other by, `<name>.<namespace>`. Cloud Map's where there is one,
# which ECS registers each task in as it starts. Where it is off, a private zone of the same name,
# which `modules/local-discovery` keeps: the modules are given no namespace, and name their services
# by a `DiscoveryName` tag instead.
resource "aws_service_discovery_private_dns_namespace" "main" {
  count = var.enable_cloud_map ? 1 : 0

  name        = local.service_discovery_namespace
  description = "Service discovery namespace for ${var.project_name}"
  vpc         = local.vpc_id
}

resource "aws_route53_zone" "discovery" {
  count = var.enable_cloud_map ? 0 : 1

  name = local.service_discovery_namespace

  vpc {
    vpc_id = local.vpc_id
  }
}

locals {
  service_discovery_namespace_id = var.enable_cloud_map ? aws_service_discovery_private_dns_namespace.main[0].id : ""
}

module "local_discovery" {
  count  = var.enable_cloud_map ? 0 : 1
  source = "./modules/local-discovery"

  project_name       = var.project_name
  environment        = var.environment
  aws_region         = var.aws_region
  cluster_id         = module.ecs.cluster_id
  subnet_ids         = local.workload_subnet_ids
  security_group_id  = aws_security_group.ecs_tasks.id
  execution_role_arn = module.ecs.execution_role_arn
  zone_id            = aws_route53_zone.discovery[0].zone_id
  zone_name          = aws_route53_zone.discovery[0].name
}

# ECS Cluster + IAM roles + log groups. Per-location services and task definitions
# are created by the CLI (`captal locations push <slug>`); shared task is created
# by `captal shared push`.
module "ecs" {
  source = "./modules/ecs"

  project_name          = var.project_name
  environment           = var.environment
  vpc_id                = local.vpc_id
  alb_security_group_id = module.alb.security_group_id
  container_port        = var.container_port

  create_security_group = false
  ecs_security_group_id = aws_security_group.ecs_tasks.id
}

# RQLite cluster (service discovery via CloudMap DNS)
module "rqlite" {
  source = "./modules/rqlite"

  # Where Cloud Map is off, the names are kept from before rqlite's nodes start: each waits two
  # minutes for the others' addresses under its name, and gives up on the cluster after that.
  depends_on = [module.local_discovery]

  project_name                     = var.project_name
  environment                      = var.environment
  aws_region                       = var.aws_region
  vpc_id                           = local.vpc_id
  subnet_ids                       = local.workload_subnet_ids
  ecs_cluster_id                   = module.ecs.cluster_id
  service_discovery_namespace_id   = local.service_discovery_namespace_id
  service_discovery_namespace_name = local.service_discovery_namespace
  app_security_group_id            = aws_security_group.ecs_tasks.id
  desired_count                    = var.rqlite_desired_count
  container_cpu                    = var.rqlite_cpu
  container_memory                 = var.rqlite_memory
  image                            = module.rqlite_image.reference
  http_port                        = var.rqlite_http_port
  raft_port                        = var.rqlite_raft_port
  # The relay by its service discovery name, unless the configuration says otherwise.
  cdc_endpoint = coalesce(var.rqlite_cdc_endpoint, module.cdc.ingest_url)
  # rqlite takes the tables as a regular expression; the names need no escaping.
  cdc_table_filter = "^(${join("|", var.cdc_tables)})$"
  # Public subnets and no NAT, so a task without an address of its own cannot reach ECR. See the
  # `data "aws_vpc" "default"` block for why the private option is gone.
  assign_public_ip = true
}

# The change data capture relay between rqlite and the services that follow it. Internal: rqlite
# and the subscribers reach it by its service discovery name, and nothing on the load balancer.
module "cdc" {
  source = "./modules/cdc"

  project_name                     = var.project_name
  environment                      = var.environment
  aws_region                       = var.aws_region
  cluster_id                       = module.ecs.cluster_id
  vpc_id                           = local.vpc_id
  subnet_ids                       = local.workload_subnet_ids
  service_discovery_namespace_id   = local.service_discovery_namespace_id
  service_discovery_namespace_name = local.service_discovery_namespace
  execution_role_arn               = module.ecs.execution_role_arn
  rqlite_security_group_id         = module.rqlite.security_group_id
  tables                           = var.cdc_tables

  image            = module.cdc_image.reference
  http_port        = var.container_port
  container_cpu    = var.cdc_cpu
  container_memory = var.cdc_memory
  desired_count    = var.cdc_desired_count
  otlp_endpoint    = local.otlp_endpoint

  otlp_headers_secret_arn = local.otlp_headers_secret_arn
}

# ─── Following the change feed ──────────────────────────────────────────────
#
# Every task that follows a table has a queue of its own, `<prefix>-feed-<service>-<random id>`,
# which it creates and subscribes to the table's topic as it starts, and unsubscribes and deletes as
# it stops: tasks sharing a queue would split its messages, and a deploy runs the outgoing task beside
# the incoming one. The service is `mcp` for the backoffice and the slug for a location, which can
# never be `mcp`. A message a task cannot process goes to its kind's dead-letter queue, named outside
# the `feed` prefix so no task can delete it.

data "aws_caller_identity" "current" {}

locals {
  feed_queue_prefix = "${local.name_prefix}-feed"
  feed_queue_arn    = "arn:aws:sqs:${var.aws_region}:${data.aws_caller_identity.current.account_id}:${local.feed_queue_prefix}"
}

# One for every location: the locations are the backoffice's to create, not this configuration's.
resource "aws_sqs_queue" "location_feed_dead_letter" {
  name                      = "${local.name_prefix}-locations-dead-letter"
  message_retention_seconds = 1209600
}

# On the role every location's API runs as: its own queue, any location's but never the backoffice's,
# and the `errors` topic, which it subscribes that queue to and publishes its marker on. A task could
# unsubscribe another's queue from the topic, since no condition key names the subscription; a marker
# or a forged message only makes the others check again against the database.
data "aws_iam_policy_document" "location_feed" {
  statement {
    sid    = "OwnQueue"
    effect = "Allow"
    actions = [
      "sqs:CreateQueue",
      "sqs:GetQueueAttributes",
      "sqs:SetQueueAttributes",
      "sqs:ReceiveMessage",
      "sqs:DeleteMessage",
      "sqs:DeleteQueue",
    ]
    resources = ["${local.feed_queue_arn}-*"]
  }

  statement {
    sid       = "NotTheBackofficesQueues"
    effect    = "Deny"
    actions   = ["sqs:*"]
    resources = ["${local.feed_queue_arn}-mcp-*"]
  }

  statement {
    sid       = "SubscribeOwnQueue"
    effect    = "Allow"
    actions   = ["sns:Subscribe"]
    resources = [module.cdc.topic_arns["errors"]]

    condition {
      test     = "StringEquals"
      variable = "sns:Protocol"
      values   = ["sqs"]
    }

    condition {
      test     = "StringLike"
      variable = "sns:Endpoint"
      values   = ["${local.feed_queue_arn}-*"]
    }
  }

  statement {
    sid       = "UnsubscribeAndMark"
    effect    = "Allow"
    actions   = ["sns:Unsubscribe", "sns:Publish"]
    resources = [module.cdc.topic_arns["errors"]]
  }
}

resource "aws_iam_role_policy" "location_feed" {
  name   = "${local.name_prefix}-location-feed"
  role   = module.ecs.task_role_name
  policy = data.aws_iam_policy_document.location_feed.json
}

# Jaeger, where every service's traces go — the backoffice's, the relay's and every location's API —
# unless OpenObserve runs in its place. Its UI is reached from the tailnet, through the Tailscale
# proxy.
module "jaeger" {
  source = "./modules/jaeger"
  count  = var.enable_openobserve ? 0 : 1

  project_name                   = var.project_name
  environment                    = var.environment
  aws_region                     = var.aws_region
  cluster_id                     = module.ecs.cluster_id
  vpc_id                         = local.vpc_id
  subnet_ids                     = local.workload_subnet_ids
  service_discovery_namespace_id = local.service_discovery_namespace_id
  execution_role_arn             = module.ecs.execution_role_arn
  sender_security_group_ids      = [aws_security_group.ecs_tasks.id, module.cdc.security_group_id]
  ui_security_group_ids          = var.enable_tailscale ? [module.tailscale_proxy[0].security_group_id] : []
}

# Jaeger was one instance before it had a count: what an environment applied then is its first, not
# something to destroy and create again.
moved {
  from = module.jaeger
  to   = module.jaeger[0]
}

# OpenObserve, where enabled: the traces, logs and metrics of every service, in S3, with the
# metadata that finds them on EFS. Its UI is reached as Jaeger's is.
module "openobserve" {
  source = "./modules/openobserve"
  count  = var.enable_openobserve ? 1 : 0

  project_name                   = var.project_name
  environment                    = var.environment
  aws_region                     = var.aws_region
  cluster_id                     = module.ecs.cluster_id
  vpc_id                         = local.vpc_id
  subnet_ids                     = local.workload_subnet_ids
  service_discovery_namespace_id = local.service_discovery_namespace_id
  execution_role_arn             = module.ecs.execution_role_arn
  execution_role_name            = module.ecs.execution_role_name
  sender_security_group_ids      = [aws_security_group.ecs_tasks.id, module.cdc.security_group_id]
  ui_security_group_ids          = var.enable_tailscale ? [module.tailscale_proxy[0].security_group_id] : []

  # In a task, LocalStack is reached by the name its DNS resolves to itself, on its gateway port.
  s3_endpoint_url = var.aws_endpoint_url == "" ? "" : "http://localhost.localstack.cloud:${var.public_port}"
  persist_data    = var.openobserve_persist_data
}

# Redis, where the backoffice takes the lock that keeps a location to one operation at a time, and
# the backoffice and every location's API the migrations' lock.
module "redis_lock" {
  source = "./modules/redis-lock"

  project_name                     = var.project_name
  environment                      = var.environment
  aws_region                       = var.aws_region
  cluster_id                       = module.ecs.cluster_id
  vpc_id                           = local.vpc_id
  subnet_ids                       = local.workload_subnet_ids
  service_discovery_namespace_id   = local.service_discovery_namespace_id
  service_discovery_namespace_name = local.service_discovery_namespace
  execution_role_arn               = module.ecs.execution_role_arn
  caller_security_group_ids        = [aws_security_group.ecs_tasks.id]
  instances                        = var.redis_lock_instances
  port                             = var.redis_lock_port
}

# A stand-in for a venue's UniFi controller, which the end-to-end features point their locations at.
# Local only: see `enable_unifi_fake`.
module "unifi_fake" {
  source = "./modules/unifi-fake"
  count  = var.enable_unifi_fake ? 1 : 0

  project_name                     = var.project_name
  environment                      = var.environment
  aws_region                       = var.aws_region
  cluster_id                       = module.ecs.cluster_id
  vpc_id                           = local.vpc_id
  subnet_ids                       = local.workload_subnet_ids
  service_discovery_namespace_id   = local.service_discovery_namespace_id
  service_discovery_namespace_name = local.service_discovery_namespace
  execution_role_arn               = module.ecs.execution_role_arn
  caller_security_group_id         = aws_security_group.ecs_tasks.id
}

# Debug ingress: let the Tailscale proxy (acting as VPC subnet router) reach rqlite's HTTP API.
# Approved tailnet devices with --accept-routes can then query rqlite directly from a developer
# laptop. Lives in root (not in the rqlite module) because it bridges two sibling modules and the
# dependency only exists when Tailscale is part of the deployment.
resource "aws_vpc_security_group_ingress_rule" "rqlite_from_tailscale_proxy" {
  count = var.enable_tailscale ? 1 : 0

  security_group_id            = module.rqlite.security_group_id
  description                  = "rqlite HTTP from Tailscale proxy (subnet router for debug)"
  ip_protocol                  = "tcp"
  from_port                    = var.rqlite_http_port
  to_port                      = var.rqlite_http_port
  referenced_security_group_id = module.tailscale_proxy[0].security_group_id
}

# Global Accelerator — static IPv4 in front of the ALB so UniFi External Portal
# Server (which validates the field as IPv4 only) has something stable to point
# at. Wraps the ALB at TCP/80, where the backoffice's rule for each access point's
# MAC redirects its guests to their portal; HTTPS keeps going directly to CloudFront.
module "global_accelerator" {
  source = "./modules/global-accelerator"
  count  = var.enable_global_accelerator ? 1 : 0

  project_name = var.project_name
  environment  = var.environment
  aws_region   = var.aws_region
  alb_arn      = module.alb.alb_arn
}

# Secret container for the Tailscale auth key. The VALUE is set by the
# aws_secretsmanager_secret_version below, which reads from the
# tailscale_tailnet_key resource — full automation, no manual put-secret-value.
resource "aws_secretsmanager_secret" "tailscale_authkey" {
  count = var.enable_tailscale ? 1 : 0

  name        = "${local.name_prefix}/tailscale/authkey"
  description = "Tailscale auth key for the ${local.name_prefix} proxy daemon (reusable + ephemeral, minted by TF)"
}

# Tailscale auth key minted via the provider. Reusable so each container restart
# can log in; ephemeral so the node auto-deletes from the tailnet when the task
# terminates; preauthorized to skip the manual approval step in admin. The
# OAuth client / API key behind the provider must be allowed to issue keys with
# tag:captal-proxy (configure in ACL → tagOwners).
resource "tailscale_tailnet_key" "captal_proxy" {
  count = var.enable_tailscale ? 1 : 0

  reusable      = true
  ephemeral     = true
  preauthorized = true
  tags          = ["tag:captal-proxy"]
  expiry        = var.tailscale_authkey_expiry_seconds
  description   = "${local.name_prefix} proxy daemon"
}

resource "aws_secretsmanager_secret_version" "tailscale_authkey" {
  count = var.enable_tailscale ? 1 : 0

  secret_id     = aws_secretsmanager_secret.tailscale_authkey[0].id
  secret_string = tailscale_tailnet_key.captal_proxy[0].key
}

# Tailscale proxy — HTTP CONNECT gateway that routes UniFi Controller traffic
# from API tasks → tailnet → subnet router VM → on-prem LAN → UCG.
module "tailscale_proxy" {
  source = "./modules/tailscale-proxy"
  count  = var.enable_tailscale ? 1 : 0

  project_name = var.project_name
  environment  = var.environment
  aws_region   = var.aws_region
  vpc_id       = local.vpc_id
  vpc_cidr     = local.vpc_cidr
  subnet_ids   = local.workload_subnet_ids
  # Public subnets and no NAT, so a task without an address of its own cannot reach ECR. See the
  # `data "aws_vpc" "default"` block for why the private option is gone.
  assign_public_ip                 = true
  ecs_cluster_id                   = module.ecs.cluster_id
  service_discovery_namespace_id   = local.service_discovery_namespace_id
  service_discovery_namespace_name = local.service_discovery_namespace
  app_security_group_id            = aws_security_group.ecs_tasks.id
  ts_authkey_secret_arn            = aws_secretsmanager_secret.tailscale_authkey[0].arn
  # Passing the version_id into the container env makes the task definition
  # change whenever TF mints a new key (expiry rotation), which triggers an
  # automatic ECS rolling deploy that picks up the fresh secret value.
  ts_authkey_secret_version_id = aws_secretsmanager_secret_version.tailscale_authkey[0].version_id
  desired_count                = var.tailscale_proxy_desired_count
  container_cpu                = var.tailscale_proxy_cpu
  container_memory             = var.tailscale_proxy_memory
}

# Route 53 zone, and the CloudFront domain pointed at the distribution: the one name every portal
# and the backoffice are reached at, each under a path of its own.
module "route53" {
  source = "./modules/route53"
  count  = var.enable_dns ? 1 : 0

  domain_name         = var.domain_name
  record_name         = var.cloudfront_domain
  cloudfront_dns_name = module.cloudfront.distribution_domain_name
  cloudfront_zone_id  = module.cloudfront.distribution_hosted_zone_id
}

# ACM certificates (regional for ALB + us-east-1 for CloudFront)
#
# Travels with the zone rather than having a flag of its own: the certificates are validated by
# DNS records written into it, so a certificate without the zone never leaves
# PENDING_VALIDATION and the apply waits for something that cannot happen.
module "acm" {
  source = "./modules/acm"
  count  = var.enable_dns ? 1 : 0

  providers = {
    aws.us_east_1 = aws.us_east_1
  }

  domain_name = var.domain_name
  zone_id     = module.route53[0].zone_id
}

# HTTPS Listener — default_action returns 403 (all traffic now goes through CloudFront)
#
# Counted with the certificate it presents. A listener on 443 with no `certificate_arn` is
# rejected by the API, so there is no degraded form of this to keep.
resource "aws_lb_listener" "https" {
  count = var.enable_dns ? 1 : 0

  load_balancer_arn = module.alb.alb_arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = module.acm[0].certificate_arn_validated

  default_action {
    type = "fixed-response"
    fixed_response {
      content_type = "text/plain"
      status_code  = "403"
    }
  }
}

# CloudFront — sirve assets (S3) + API (ALB) con SPA fallback
module "cloudfront" {
  source = "./modules/cloudfront"

  project_name      = var.project_name
  environment       = var.environment
  cloudfront_domain = var.cloudfront_domain
  alb_dns_name      = module.alb.alb_dns_name
  # Empty when there is no zone to validate against, which the module reads as "use CloudFront's
  # own certificate and its generated domain name, and claim no alias".
  certificate_arn = var.enable_dns ? module.acm[0].cloudfront_certificate_arn_validated : ""
}

# The MCP backoffice server, and the permissions that are part of deploying it.
#
# `modules/mcp-iam` was here and was all this server had: a policy granting four S3 and CloudFront
# actions, attached to the shared ECS task role. The server itself -- its image, its service, its
# seventeen environment variables, the hostname it answers on -- existed nowhere in this
# configuration.
module "mcp" {
  source = "./modules/mcp"

  project_name = var.project_name
  environment  = var.environment
  aws_region   = var.aws_region

  # The portals' own origin when there is a domain: CloudFront sends the server's paths to it.
  public_origin = (
    var.mcp_public_origin != "" ? var.mcp_public_origin :
    var.enable_dns ? "https://${var.cloudfront_domain}" : ""
  )
  public_port         = var.public_port
  assets_endpoint_url = var.assets_endpoint_url

  cluster_id          = module.ecs.cluster_id
  cluster_name        = module.ecs.cluster_name
  vpc_id              = local.vpc_id
  subnet_ids          = local.workload_subnet_ids
  security_group_id   = aws_security_group.ecs_tasks.id
  execution_role_arn  = module.ecs.execution_role_arn
  execution_role_name = module.ecs.execution_role_name

  image            = module.mcp_image.reference
  container_port   = var.container_port
  container_cpu    = var.mcp_cpu
  container_memory = var.mcp_memory
  desired_count    = var.mcp_desired_count

  alb_arn            = module.alb.alb_arn
  alb_dns_name       = module.alb.alb_dns_name
  http_listener_arn  = module.alb.http_listener_arn
  https_listener_arn = var.enable_dns ? aws_lb_listener.https[0].arn : ""

  db_url                        = module.rqlite.http_url
  feed_topic_arns               = [module.cdc.topic_arns["video_playbacks"], module.cdc.topic_arns["mcp_deploy_runs"]]
  location_feed_topic_arn       = module.cdc.topic_arns["errors"]
  feed_queue_prefix             = local.feed_queue_prefix
  cdc_topic_prefix              = module.cdc.topic_prefix
  location_feed_dead_letter_arn = aws_sqs_queue.location_feed_dead_letter.arn
  redis_lock_addresses          = module.redis_lock.addresses
  otlp_endpoint                 = local.otlp_endpoint
  otlp_headers_secret_arn       = local.otlp_headers_secret_arn
  location_dev_endpoints        = var.enable_location_faults
  assets_bucket_name            = module.cloudfront.assets_bucket_name
  assets_bucket_arn             = module.cloudfront.assets_bucket_arn
  cloudfront_distribution_id    = module.cloudfront.distribution_id
  cloudfront_distribution_arn   = module.cloudfront.distribution_arn
  public_base_url               = var.enable_dns ? "https://${var.cloudfront_domain}" : "https://${module.cloudfront.distribution_domain_name}${var.public_port == 0 ? "" : ":${var.public_port}"}"

  # What the deploy tools hand to a location: one image for all of them, the task role a location's
  # API runs as -- which is not the server's own -- and the proxy it reaches its venue's gateway
  # through.
  api_image              = module.api_image.reference
  location_task_role_arn = module.ecs.task_role_arn
  unifi_proxy_url        = var.enable_tailscale ? module.tailscale_proxy[0].proxy_url : ""

  create_test_user = var.mcp_create_test_user
}
