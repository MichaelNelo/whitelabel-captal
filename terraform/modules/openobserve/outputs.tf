output "service_name" {
  description = "The ECS service, to find its task's private address for the UI"
  value       = aws_ecs_service.openobserve.name
}

output "otlp_headers_secret_arn" {
  description = "The secret every service reads as OTEL_EXPORTER_OTLP_HEADERS"
  value       = aws_secretsmanager_secret.otlp_headers.arn
}

output "root_password_secret_arn" {
  description = "The root user's password, for the UI"
  value       = aws_secretsmanager_secret.root_password.arn
}

output "bucket_name" {
  description = "Where the data is"
  value       = aws_s3_bucket.data.bucket
}

output "security_group_id" {
  description = "OpenObserve's security group"
  value       = aws_security_group.openobserve.id
}
