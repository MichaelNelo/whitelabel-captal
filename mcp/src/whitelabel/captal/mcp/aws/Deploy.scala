package whitelabel.captal.mcp.aws

import java.net.URI

import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient
import software.amazon.awssdk.services.cloudwatchlogs.model.{
  CreateLogGroupRequest,
  ResourceAlreadyExistsException
}
import software.amazon.awssdk.services.ecs.EcsClient
import software.amazon.awssdk.services.ecs.model.{
  AssignPublicIp,
  AwsVpcConfiguration,
  ClusterNotFoundException,
  Compatibility,
  ContainerDefinition,
  CreateServiceRequest,
  DeleteServiceRequest,
  DeploymentConfiguration,
  DeregisterTaskDefinitionRequest,
  DescribeServicesRequest,
  DescribeTaskDefinitionRequest,
  KeyValuePair,
  LaunchType,
  ListTaskDefinitionsRequest,
  LoadBalancer,
  LogConfiguration,
  LogDriver,
  NetworkConfiguration,
  NetworkMode,
  PortMapping,
  RegisterTaskDefinitionRequest,
  Secret,
  ServiceNotFoundException,
  UpdateServiceRequest
}
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client
import software.amazon.awssdk.services.elasticloadbalancingv2.model.{
  Action,
  ActionTypeEnum,
  CreateRuleRequest,
  CreateTargetGroupRequest,
  DeleteRuleRequest,
  DeleteTargetGroupRequest,
  DescribeRulesRequest,
  DescribeTargetGroupsRequest,
  DescribeTargetHealthRequest,
  FixedResponseActionConfig,
  Matcher,
  ModifyRuleRequest,
  PathPatternConditionConfig,
  ProtocolEnum,
  Rule,
  RuleCondition,
  TargetGroupNotFoundException,
  TargetHealthStateEnum,
  TargetTypeEnum
}
import whitelabel.captal.cdc.feed.ChangeFeedQueue
import whitelabel.captal.platform.aws.Poll
import zio.*

/** Everything a location's service needs that is not a location: the cluster they share, the
  * subnets they run in, the listener they hang a rule off, the image they all run. Read once at
  * startup, so a deploy names only a slug.
  *
  * `dbUrl` is injected into every task definition: this server's own `DB_URL`, or `TASK_DB_URL`
  * when the tasks reach the database by another name than this server does — a server running on a
  * developer's machine, outside the network its tasks run in. The database sits outside what a
  * deploy creates and outside what a teardown destroys.
  *
  * `unifiProxyUrl` is forwarded the same way, as `UNIFI_PROXY_URL`: the HTTP proxy a location's API
  * reaches its venue's gateway through. `None` means the API calls the gateway directly.
  *
  * `redisLockAddresses`, as `REDIS_LOCK_ADDRESSES`: the Redis instances this server takes its locks
  * on, where a location's API takes the migrations' lock as it starts. Its tasks reach them by the
  * same names this server does.
  *
  * `cdcFeed`, where there is one, the change feed a location's API follows to tell a waiting page
  * its error recurred, on a queue of each task's own: `CDC_TOPIC_PREFIX` and `CDC_QUEUE_PREFIX`,
  * this server's own, which a location's task names its queue under after its slug, and
  * `CDC_DEAD_LETTER_ARN`, the locations' dead-letter queue, which this server reads as
  * `LOCATION_CDC_DEAD_LETTER_ARN`.
  *
  * `otlpEndpoint`, this server's own `OTEL_EXPORTER_OTLP_ENDPOINT`, where its traces go: a
  * location's API sends its own there, as the service `captal-api`, each span carrying the
  * location's slug as `captal.location`. `None` and the API keeps none. `otlpHeadersSecretArn`,
  * from `OTEL_EXPORTER_OTLP_HEADERS_SECRET_ARN`, is the secret holding the credentials that
  * endpoint takes: a location's task definition reads it as `OTEL_EXPORTER_OTLP_HEADERS`, as this
  * server's does. `None` where the endpoint takes none.
  *
  * `publicBaseUrl` is where the edge serves each location's copy of the bundle; a task is told its
  * own `manifest.json` under it, as `BUNDLE_MANIFEST_URL`. `None` tells it none, and the API judges
  * client error reports without one.
  *
  * `devEndpoints`, from `LOCATION_DEV_ENDPOINTS`, has every task mount the API's dev endpoints
  * (`SERVER_DEV_ENDPOINTS`): failures on demand, for the end-to-end features. Set by the local
  * configuration alone; anywhere else a task is told nothing, and its image keeps them off.
  */
final case class DeployTargets(
    cluster: String,
    vpcId: String,
    subnets: List[String],
    securityGroup: String,
    listenerArn: String,
    executionRoleArn: String,
    taskRoleArn: String,
    image: String,
    dbUrl: String,
    redisLockAddresses: String,
    region: String,
    /** The port the API listens on, and the port the target group forwards to. */
    containerPort: Int = 8080,
    unifiProxyUrl: Option[String] = None,
    publicBaseUrl: Option[String] = None,
    cdcFeed: Option[ChangeFeedQueue.Settings] = None,
    otlpEndpoint: Option[String] = None,
    otlpHeadersSecretArn: Option[String] = None,
    devEndpoints: Boolean = false,
    /** The HTTP listener CloudFront forwards the paths under `/guest/s/` to, where the access
      * points' dispatch rules go ([[DispatchRules]]): `ALB_DISPATCH_LISTENER_ARN`.
      */
    dispatchListenerArn: Option[String] = None):

  def targetGroupName(slug: String): String = DeployTargets.targetGroupName(slug)

  def serviceName(slug: String): String = s"captal-$slug"

  def logGroup(slug: String): String = s"/ecs/captal-$slug"

  /** What CloudFront forwards to the ALB, and what the API answers on. `api.ApiBase` bakes the slug
    * into every route's path at boot, so one service serves exactly one prefix.
    */
  def pathPattern(slug: String): String = s"/$slug/api/*"

  /** Set when the target group is created and only then: `ensureTargetGroup` never calls
    * `modifyTargetGroup`, so an existing group silently keeps whatever path it already has.
    */
  def healthCheckPath(slug: String): String = s"/$slug/api/health"

  /** The location's copy of the bundle's manifest, which `copyBundle` puts under its prefix. */
  def bundleManifestUrl(slug: String): Option[String] = publicBaseUrl.map(base =>
    s"${base.stripSuffix("/")}/$slug/manifest.json")
end DeployTargets

object DeployTargets:
  /** The configuration's own rule for the access points no rule dispatches, a `404` on
    * [[DispatchRules.GuestPath]]: the last priority a listener takes, so every rule the backoffice
    * numbers stays ahead of it.
    */
  val GuestFallbackPriority = 50000

  /** The next free priority on a listener using `used`: one past the highest in use below
    * [[GuestFallbackPriority]], or 10 when none is.
    */
  def nextPriority(used: Set[Int]): Int =
    val below = used.filter(_ < GuestFallbackPriority)
    if below.isEmpty then
      10
    else
      below.max + 1

  /** A location's task, as Fargate sizes it: a quarter of a vCPU and 512 MiB. */
  val TaskCpu = 256
  val TaskMemoryMiB = 512

  /** What the API's JVM is told its memory is: its task's, so it sizes its heap to fit it. Fargate
    * limits the container to that, which the JVM reads on its own; LocalStack limits nothing, and
    * the JVM would size itself to the whole machine — a quarter of it, for its heap. Passed as
    * `JDK_JAVA_OPTIONS`, which `java` adds to its command line, so the image's `JAVA_TOOL_OPTIONS`
    * stays as it is.
    */
  def jvmOptions(memoryMiB: Int): String = s"-XX:MaxRAM=${memoryMiB}m"

  /** `captal-<slug>` while that fits the 32 characters AWS allows a target group's name; past them,
    * the slug's first 16 characters and 8 of its hash, the same every time for the same slug. A
    * slug has no length of its own, so this is where the limit is met; a location whose name fits
    * keeps the one it always had.
    */
  def targetGroupName(slug: String): String =
    val whole = s"captal-$slug"
    if whole.length <= 32 then
      whole
    else
      val digest = java.security.MessageDigest.getInstance("SHA-256").digest(slug.getBytes("UTF-8"))
      s"captal-${slug.take(16)}-${digest.take(4).map(b => f"${b & 0xff}%02x").mkString}"

  private def required(name: String): ZIO[Any, Throwable, String] = System
    .env(name)
    .orDie
    .someOrFail(new IllegalStateException(s"$name is required to deploy a location"))

  /** `None` when `ECS_CLUSTER` is unset, so a server with no deploy configuration starts and simply
    * has no deploy tools. With it set, every other variable below is required and startup fails
    * without it.
    */
  val layer: ZLayer[Any, Throwable, Option[DeployTargets]] = ZLayer:
    System
      .env("ECS_CLUSTER")
      .orDie
      .flatMap:
        case None =>
          ZIO
            .logInfo(
              "ECS_CLUSTER is unset, so deploy_location, pause_location, resume_location and destroy_location are not registered. Content tools are unaffected.")
            .as(None)
        case Some(cluster) =>
          for
            vpcId    <- required("VPC_ID")
            subnets  <- required("SUBNET_IDS")
            group    <- required("SECURITY_GROUP_ID")
            listener <- required("ALB_LISTENER_ARN")
            execRole <- required("TASK_EXECUTION_ROLE_ARN")
            taskRole <- required("TASK_ROLE_ARN")
            image    <- required("API_IMAGE")
            dbUrl    <- System
              .env("TASK_DB_URL")
              .orDie
              .flatMap(_.map(_.trim).filter(_.nonEmpty).fold(required("DB_URL"))(ZIO.succeed(_)))
            locks  <- required("REDIS_LOCK_ADDRESSES")
            region <- System.env("AWS_REGION").orDie.map(_.getOrElse("us-east-1"))
            proxy  <- System.env("UNIFI_PROXY_URL").orDie.map(_.map(_.trim).filter(_.nonEmpty))
            base   <- System.env("PUBLIC_BASE_URL").orDie.map(_.map(_.trim).filter(_.nonEmpty))
            queue  <- ChangeFeedQueue.fromEnv
            letter <- System
              .env("LOCATION_CDC_DEAD_LETTER_ARN")
              .orDie
              .map(_.map(_.trim).filter(_.nonEmpty))
            otlp <- System
              .env("OTEL_EXPORTER_OTLP_ENDPOINT")
              .orDie
              .map(_.map(_.trim).filter(_.nonEmpty))
            otlpHeaders <- System
              .env("OTEL_EXPORTER_OTLP_HEADERS_SECRET_ARN")
              .orDie
              .map(_.map(_.trim).filter(_.nonEmpty))
            dev      <- System.env("LOCATION_DEV_ENDPOINTS").orDie.map(_.exists(_.trim == "true"))
            dispatch <- System
              .env("ALB_DISPATCH_LISTENER_ARN")
              .orDie
              .map(_.map(_.trim).filter(_.nonEmpty))
            _ <-
              ZIO.when(proxy.isEmpty)(
                ZIO.logWarning(
                  "UNIFI_PROXY_URL is unset: locations deployed from here call their UniFi gateway directly, which works only if the gateway is reachable from where the task runs."))
          yield Some(
            DeployTargets(
              cluster = cluster,
              vpcId = vpcId,
              // `SUBNET_IDS` is comma-separated, as a Terraform output carries it.
              subnets = subnets.split(",").map(_.trim).filter(_.nonEmpty).toList,
              securityGroup = group,
              listenerArn = listener,
              executionRoleArn = execRole,
              taskRoleArn = taskRole,
              image = image,
              dbUrl = dbUrl,
              redisLockAddresses = locks,
              region = region,
              unifiProxyUrl = proxy,
              publicBaseUrl = base,
              cdcFeed = queue.map(_.copy(deadLetterArn = letter)),
              otlpEndpoint = otlp,
              otlpHeadersSecretArn = otlpHeaders,
              devEndpoints = dev,
              dispatchListenerArn = dispatch
            ))
end DeployTargets

/** The AWS calls a deploy makes, and nothing else.
  *
  * The order is log group, target group, listener rule, task definition, service. The rule has to
  * go in before the service: `createService` with a `loadBalancers` block fails with `400 no
  * associated load balancer` when the target group is not yet reachable through a listener.
  */
final case class InfraStore(
    ecs: EcsClient,
    elb: ElasticLoadBalancingV2Client,
    logs: CloudWatchLogsClient,
    targets: DeployTargets):

  /** Idempotent by catching `ResourceAlreadyExists` rather than describing first, which would race
    * with itself.
    */
  def ensureLogGroup(slug: String): ZIO[Any, String, String] =
    val name = targets.logGroup(slug)
    ZIO
      .attemptBlocking(
        logs.createLogGroup(CreateLogGroupRequest.builder().logGroupName(name).build()))
      .as(name)
      .catchSome { case _: ResourceAlreadyExistsException =>
        ZIO.succeed(name)
      }
      .mapError(e => s"Could not create log group $name: ${e.getMessage}")

  def ensureTargetGroup(slug: String): ZIO[Any, String, String] =
    val name = targets.targetGroupName(slug)
    val find = ZIO
      .attemptBlocking(
        elb
          .describeTargetGroups(DescribeTargetGroupsRequest.builder().names(name).build())
          .targetGroups()
          .get(0)
          .targetGroupArn())
      .asSome
      .catchSome { case _: TargetGroupNotFoundException =>
        ZIO.none
      }
    find
      .flatMap:
        case Some(arn) =>
          ZIO.succeed(arn)
        case None =>
          ZIO.attemptBlocking(
            elb
              .createTargetGroup(
                CreateTargetGroupRequest
                  .builder()
                  .name(name)
                  .protocol(ProtocolEnum.HTTP)
                  .port(targets.containerPort)
                  .vpcId(targets.vpcId)
                  // Fargate tasks have their own ENI, so the target is an address; `instance` would
                  // be rejected at registration time.
                  .targetType(TargetTypeEnum.IP)
                  .healthCheckPath(targets.healthCheckPath(slug))
                  .matcher(Matcher.builder().httpCode("200").build())
                  .build())
              .targetGroups()
              .get(0)
              .targetGroupArn())
      .mapError(e => s"Could not create target group $name: ${e.getMessage}")
  end ensureTargetGroup

  /** The location's rules, found by path pattern, which is what identifies them: the one that
    * forwards to its target group and, while it is paused, the one above it that answers instead.
    */
  private def rulesOf(pattern: String): List[Rule] =
    import scala.jdk.CollectionConverters.*
    elb
      .describeRules(DescribeRulesRequest.builder().listenerArn(targets.listenerArn).build())
      .rules()
      .asScala
      .toList
      .filter(_.conditions().asScala.exists(_.values().asScala.contains(pattern)))

  private def forwards(rule: Rule): Boolean =
    import scala.jdk.CollectionConverters.*
    rule.actions().asScala.exists(_.`type`() == ActionTypeEnum.FORWARD)

  // The SDK's setter is named `type`, a Scala keyword, so it has to be backticked.
  private def forwardTo(targetGroupArn: String): Action = Action
    .builder()
    .`type`(ActionTypeEnum.FORWARD)
    .targetGroupArn(targetGroupArn)
    .build()

  private def pathCondition(pattern: String): RuleCondition = RuleCondition
    .builder()
    .field("path-pattern")
    .pathPatternConfig(PathPatternConditionConfig.builder().values(pattern).build())
    .build()

  /** Upserts the rule that forwards the location's path to its target group, and drops any rule
    * above it that answers instead — a pause's. Upserted by path pattern, which is what identifies
    * a location's rules; the priority is an arbitrary slot. Re-deploying a location must not add a
    * second forward rule for the same path.
    *
    * A location paused before pausing kept the forward rule has a single rule, whose action the
    * pause replaced: that rule forwards again.
    */
  def ensureRule(slug: String, targetGroupArn: String): ZIO[Any, String, String] =
    val pattern = targets.pathPattern(slug)
    ZIO
      .attemptBlocking:
        val existing = elb
          .describeRules(DescribeRulesRequest.builder().listenerArn(targets.listenerArn).build())
          .rules()
        val forward = forwardTo(targetGroupArn)
        val condition = pathCondition(pattern)
        import scala.jdk.CollectionConverters.*
        val mine = rulesOf(pattern)
        mine.find(forwards).orElse(mine.headOption) match
          case Some(rule) =>
            elb.modifyRule(
              ModifyRuleRequest.builder().ruleArn(rule.ruleArn()).actions(forward).build())
            mine
              .filterNot(_.ruleArn() == rule.ruleArn())
              .foreach(other =>
                elb.deleteRule(DeleteRuleRequest.builder().ruleArn(other.ruleArn()).build()))
            rule.ruleArn()
          case None =>
            // The default rule carries no numeric priority.
            val used =
              existing.asScala.flatMap(r => scala.util.Try(r.priority().toInt).toOption).toSet
            val priority = DeployTargets.nextPriority(used)
            elb
              .createRule(
                CreateRuleRequest
                  .builder()
                  .listenerArn(targets.listenerArn)
                  .priority(priority)
                  .conditions(condition)
                  .actions(forward)
                  .build())
              .rules()
              .get(0)
              .ruleArn()
        end match
      .mapError(e => s"Could not upsert the ALB rule for $pattern: ${e.getMessage}")
  end ensureRule

  /** A new revision every deploy: a task definition is immutable once registered, and
    * `updateService` takes a revision rather than a diff.
    *
    * `LOCATION_SLUG` is what makes this per-location. The API reads it once at boot and bakes it
    * into its route paths, so one container serves exactly one portal. `JDK_JAVA_OPTIONS` tells its
    * JVM the task's memory ([[DeployTargets.jvmOptions]]).
    */
  def registerTaskDefinition(slug: String): ZIO[Any, String, String] = ZIO
    .attemptBlocking:
      val container = ContainerDefinition
        .builder()
        .name("api")
        .image(targets.image)
        .essential(true)
        .portMappings(PortMapping.builder().containerPort(targets.containerPort).build())
        .environment(
          (
            Seq(
              KeyValuePair.builder().name("LOCATION_SLUG").value(slug).build(),
              KeyValuePair
                .builder()
                .name("JDK_JAVA_OPTIONS")
                .value(DeployTargets.jvmOptions(DeployTargets.TaskMemoryMiB))
                .build(),
              KeyValuePair.builder().name("DB_URL").value(targets.dbUrl).build(),
              KeyValuePair
                .builder()
                .name("REDIS_LOCK_ADDRESSES")
                .value(targets.redisLockAddresses)
                .build()
            ) ++
              targets
                .unifiProxyUrl
                .map(url => KeyValuePair.builder().name("UNIFI_PROXY_URL").value(url).build()) ++
              targets
                .bundleManifestUrl(slug)
                .map(url =>
                  KeyValuePair.builder().name("BUNDLE_MANIFEST_URL").value(url).build()) ++
              targets
                .cdcFeed
                .toList
                .flatMap(feed =>
                  List(
                    "CDC_TOPIC_PREFIX"    -> Some(feed.topicPrefix),
                    "CDC_QUEUE_PREFIX"    -> Some(feed.queuePrefix),
                    "CDC_DEAD_LETTER_ARN" -> feed.deadLetterArn).collect {
                    case (name, Some(value)) =>
                      KeyValuePair.builder().name(name).value(value).build()
                  }) ++
              targets
                .otlpEndpoint
                .toList
                .flatMap(endpoint =>
                  List(
                    KeyValuePair
                      .builder()
                      .name("OTEL_EXPORTER_OTLP_ENDPOINT")
                      .value(endpoint)
                      .build(),
                    KeyValuePair.builder().name("OTEL_SERVICE_NAME").value("captal-api").build(),
                    KeyValuePair
                      .builder()
                      .name("OTEL_RESOURCE_ATTRIBUTES")
                      .value(s"captal.location=$slug")
                      .build()
                  )) ++
              Option.when(targets.devEndpoints)(
                KeyValuePair.builder().name("SERVER_DEV_ENDPOINTS").value("true").build())
          )*)
        // The credentials the OTLP endpoint takes, read by ECS from the secret as this server's are.
        .secrets(
          targets
            .otlpHeadersSecretArn
            .toList
            .map(arn =>
              Secret.builder().name("OTEL_EXPORTER_OTLP_HEADERS").valueFrom(arn).build())*)
        .logConfiguration(
          LogConfiguration
            .builder()
            .logDriver(LogDriver.AWSLOGS)
            .options(
              java
                .util
                .Map
                .of(
                  "awslogs-group",
                  targets.logGroup(slug),
                  "awslogs-region",
                  targets.region,
                  "awslogs-stream-prefix",
                  "api"))
            .build())
        .build()
      ecs
        .registerTaskDefinition(
          RegisterTaskDefinitionRequest
            .builder()
            .family(targets.serviceName(slug))
            .requiresCompatibilities(Compatibility.FARGATE)
            .networkMode(NetworkMode.AWSVPC)
            .cpu(DeployTargets.TaskCpu.toString)
            .memory(DeployTargets.TaskMemoryMiB.toString)
            .executionRoleArn(targets.executionRoleArn)
            // Required for ECS Exec, which is how an operator gets a shell into a running portal.
            .taskRoleArn(targets.taskRoleArn)
            .containerDefinitions(container)
            .build())
        .taskDefinition()
        .taskDefinitionArn()
    .mapError(e => s"Could not register the task definition for $slug: ${e.getMessage}")

  /** The latest active revision of the location's task definition family: what a deploy registered
    * last, for the steps after the one that registered it to find again rather than be handed.
    */
  def latestRevision(slug: String): ZIO[Any, String, String] = ZIO
    .attemptBlocking:
      ecs
        .describeTaskDefinition(
          DescribeTaskDefinitionRequest.builder().taskDefinition(targets.serviceName(slug)).build())
        .taskDefinition()
        .taskDefinitionArn()
    .mapError(e => s"Could not read the latest task definition of $slug: ${e.getMessage}")

  /** Create or update. An existing service is updated in place so a redeploy does not drop the
    * location's traffic; `updateService` has to carry `loadBalancers` too, or a service created
    * without a target group never acquires one.
    */
  def upsertService(
      slug: String,
      taskDefinitionArn: String,
      targetGroupArn: String): ZIO[Any, String, (String, Boolean)] =
    val name = targets.serviceName(slug)
    val network = NetworkConfiguration
      .builder()
      .awsvpcConfiguration(
        AwsVpcConfiguration
          .builder()
          .subnets(targets.subnets*)
          .securityGroups(targets.securityGroup)
          // Mirrors the topology Terraform builds, where `enable_nat_gateway` is false in every
          // environment: tasks sit in public subnets and are isolated by security group alone --
          // ingress on the container port from the load balancer's group and nothing else.
          //
          // A public subnet has no NAT, so a task with no address of its own has no route to ECR
          // and fails with `CannotPullContainerError` while every resource looks correct. If
          // `enable_nat_gateway` is ever turned on, this has to flip with it.
          .assignPublicIp(AssignPublicIp.ENABLED)
          .build())
      .build()
    val balancer = LoadBalancer
      .builder()
      .targetGroupArn(targetGroupArn)
      .containerName("api")
      .containerPort(targets.containerPort)
      .build()
    ZIO
      .attemptBlocking:
        import scala.jdk.CollectionConverters.*
        val existing = ecs
          .describeServices(
            DescribeServicesRequest.builder().cluster(targets.cluster).services(name).build())
          .services()
          .asScala
          // A deleted service lingers as INACTIVE and cannot be updated; it has to be created
          // again.
          .find(_.status() != "INACTIVE")
        existing match
          case Some(service) =>
            val arn = ecs
              .updateService(
                UpdateServiceRequest
                  .builder()
                  .cluster(targets.cluster)
                  .service(name)
                  .taskDefinition(taskDefinitionArn)
                  .desiredCount(1)
                  .networkConfiguration(network)
                  .loadBalancers(balancer)
                  .build())
              .service()
              .serviceArn()
            (arn, false)
          case None =>
            val arn = ecs
              .createService(
                CreateServiceRequest
                  .builder()
                  .cluster(targets.cluster)
                  .serviceName(name)
                  .taskDefinition(taskDefinitionArn)
                  .desiredCount(1)
                  .launchType(LaunchType.FARGATE)
                  .networkConfiguration(network)
                  .loadBalancers(balancer)
                  .enableExecuteCommand(true)
                  // The portal answers health checks only once it has resolved its location and
                  // connected to rqlite; without the grace period the target is killed before it
                  // ever reports healthy.
                  .healthCheckGracePeriodSeconds(180)
                  .deploymentConfiguration(
                    DeploymentConfiguration
                      .builder()
                      .minimumHealthyPercent(100)
                      .maximumPercent(200)
                      .build())
                  .build())
              .service()
              .serviceArn()
            (arn, true)
        end match
      .mapError(e => s"Could not create or update the service $name: ${e.getMessage}")
  end upsertService

  /** How many tasks the service is asked to run, or `None` when there is no live service. Zero is
    * what a pause leaves behind, so this is also how paused-ness is read back.
    */
  def desiredCount(slug: String): ZIO[Any, String, Option[Int]] = ZIO
    .attemptBlocking:
      import scala.jdk.CollectionConverters.*
      ecs
        .describeServices(
          DescribeServicesRequest
            .builder()
            .cluster(targets.cluster)
            .services(targets.serviceName(slug))
            .build())
        .services()
        .asScala
        .find(_.status() != "INACTIVE")
        .map(_.desiredCount().intValue)
    .mapError(e => s"Could not read the service for '$slug': ${e.getMessage}")

  /** Scales the service. The tasks stop or start; the service keeps its name, its target group and
    * its rule, so no ARN anywhere changes. This is what separates a pause from a destroy.
    */
  def scaleService(slug: String, count: Int): ZIO[Any, String, String] =
    val name = targets.serviceName(slug)
    ZIO
      .attemptBlocking:
        ecs
          .updateService(
            UpdateServiceRequest
              .builder()
              .cluster(targets.cluster)
              .service(name)
              .desiredCount(count)
              .build())
          .service()
          .serviceArn()
      .mapError(e => s"Could not scale $name to $count: ${e.getMessage}")

  /** Puts a rule above this location's forward rule that answers with a fixed response, so a paused
    * location answers rather than failing: forwarding to an empty target group would return a bare
    * 503 that the portal reads as broken.
    *
    * The forward rule stays, so the target group stays associated with the load balancer: ECS
    * refuses a new deployment — a release moving the location onto a new image — to a service whose
    * target group no rule forwards to. A location paused before pausing kept the forward rule has a
    * single rule, answering: it forwards again, and the answering rule goes above it.
    *
    * JSON rather than HTML, since these rules only ever match the API path.
    * [[InfraStore.PausedBody]] is the contract the portal reads.
    */
  def pauseRule(slug: String): ZIO[Any, String, String] =
    val pattern = targets.pathPattern(slug)
    ZIO
      .attemptBlocking:
        import scala.jdk.CollectionConverters.*
        val paused = Action
          .builder()
          .`type`(ActionTypeEnum.FIXED_RESPONSE)
          .fixedResponseConfig(
            FixedResponseActionConfig
              .builder()
              // 503 and not 200, so any cache or proxy in between treats this as "unavailable
              // now". No `Retry-After`: nothing here knows when the pause ends.
              .statusCode("503")
              .contentType("application/json")
              .messageBody(InfraStore.PausedBody)
              .build())
          .build()
        val mine = rulesOf(pattern)
        // The forward rule, or the single answering rule of a pause from before it was kept.
        val below = mine
          .find(forwards)
          .orElse(mine.headOption)
          .getOrElse(
            throw new IllegalStateException(
              s"No listener rule matches '$pattern', so there is nothing to pause. Deploy the location first."))
        val answering =
          mine.find(_.ruleArn() != below.ruleArn()) match
            case Some(rule) =>
              elb.modifyRule(
                ModifyRuleRequest.builder().ruleArn(rule.ruleArn()).actions(paused).build())
              rule.ruleArn()
            case None =>
              // Above means a lower number: the first free one below the forward rule's. Another
              // location's rules match other paths, so where they sit does not matter.
              val used =
                elb
                  .describeRules(
                    DescribeRulesRequest.builder().listenerArn(targets.listenerArn).build())
                  .rules()
                  .asScala
                  .flatMap(r => scala.util.Try(r.priority().toInt).toOption)
                  .toSet
              val priority = (below.priority().toInt - 1 to 1 by -1)
                .find(!used.contains(_))
                .getOrElse(
                  throw new IllegalStateException(
                    s"No free priority above the rule for '$pattern' to answer from."))
              elb
                .createRule(
                  CreateRuleRequest
                    .builder()
                    .listenerArn(targets.listenerArn)
                    .priority(priority)
                    .conditions(pathCondition(pattern))
                    .actions(paused)
                    .build())
                .rules()
                .get(0)
                .ruleArn()
        // Only once a rule above answers, so the path never forwards to an empty target group.
        if !forwards(below) then
          elb.modifyRule(
            ModifyRuleRequest
              .builder()
              .ruleArn(below.ruleArn())
              .actions(forwardTo(targetGroupArnOf(slug)))
              .build())
        answering
      .mapError(e => s"Could not pause the rule for '$slug': ${e.getMessage}")
  end pauseRule

  /** The location's target group, which a pause from before the forward rule was kept no longer
    * names in any rule.
    */
  private def targetGroupArnOf(slug: String): String = elb
    .describeTargetGroups(
      DescribeTargetGroupsRequest.builder().names(targets.targetGroupName(slug)).build())
    .targetGroups()
    .get(0)
    .targetGroupArn()

  /** How many tasks the service is actually running, or `None` when there is no live service.
    *
    * ECS's own count, usable where target health is not: a target group no rule forwards to reports
    * its targets `unused` and is never health-checked.
    */
  def runningCount(slug: String): ZIO[Any, String, Option[Int]] = ZIO
    .attemptBlocking:
      import scala.jdk.CollectionConverters.*
      ecs
        .describeServices(
          DescribeServicesRequest
            .builder()
            .cluster(targets.cluster)
            .services(targets.serviceName(slug))
            .build())
        .services()
        .asScala
        .find(_.status() != "INACTIVE")
        .map(_.runningCount().intValue)
    .mapError(e => s"Could not read the running count for '$slug': ${e.getMessage}")

  /** Waits until the running task count satisfies `settled`, and says whether it did within
    * `within`. No live service counts as zero.
    *
    * Returns rather than fails: what to do about a timeout belongs to the caller.
    */
  def awaitRunning(
      slug: String,
      settled: Int => Boolean,
      within: Duration): ZIO[Any, String, Boolean] = Poll
    .until(runningCount(slug).map(_.getOrElse(0)), within)(settled)
    .map(_.isDefined)

  /** The service's deployment of one task definition revision: how many of its tasks are running,
    * and its rollout state, `IN_PROGRESS`, `COMPLETED` or `FAILED`. `None` when the service has no
    * deployment of that revision.
    *
    * Per revision because during a redeploy the previous revision's task keeps running until the
    * new one is healthy, and a count over the whole service would report that one.
    */
  def deploymentOf(
      slug: String,
      taskDefinitionArn: String): ZIO[Any, String, Option[(Int, String)]] = ZIO
    .attemptBlocking:
      import scala.jdk.CollectionConverters.*
      ecs
        .describeServices(
          DescribeServicesRequest
            .builder()
            .cluster(targets.cluster)
            .services(targets.serviceName(slug))
            .build())
        .services()
        .asScala
        .find(_.status() != "INACTIVE")
        .toList
        .flatMap(_.deployments().asScala)
        .find(_.taskDefinition() == taskDefinitionArn)
        .map(deployment =>
          (
            deployment.runningCount().intValue,
            Option(deployment.rolloutStateAsString).getOrElse("")))
    .mapError(e => s"Could not read the deployments of '$slug': ${e.getMessage}")

  /** Waits for a task of `taskDefinitionArn` to be running, and says whether one was. */
  def awaitRevisionRunning(
      slug: String,
      taskDefinitionArn: String,
      within: Duration): ZIO[Any, String, Boolean] = Poll
    .until(deploymentOf(slug, taskDefinitionArn), within)(_.exists((running, _) => running >= 1))
    .map(_.isDefined)

  /** Waits for the deployment of `taskDefinitionArn` to stop rolling out, and answers the state it
    * ended in: `COMPLETED` once its task passed the load balancer's health checks and the previous
    * revision's tasks were stopped, which on a redeploy includes the target group's deregistration
    * delay. `None` when it was still rolling out at `within`.
    */
  def awaitRevisionSettled(
      slug: String,
      taskDefinitionArn: String,
      within: Duration): ZIO[Any, String, Option[String]] = Poll
    .until(deploymentOf(slug, taskDefinitionArn), within)(
      _.exists((_, state) => state == "COMPLETED" || state == "FAILED"))
    .map(_.flatten.map((_, state) => state))

  /** How many of this location's targets the load balancer considers healthy.
    *
    * Only ever more than zero once a rule forwards to the target group: AWS reports a target group
    * nothing routes to as `unused` with `Target.NotInUse` and does not health-check it. So this is
    * the check *after* the rule is in place, never the gate on putting it there.
    */
  def healthyTargets(slug: String): ZIO[Any, String, Int] = ZIO
    .attemptBlocking:
      import scala.jdk.CollectionConverters.*
      val arn = elb
        .describeTargetGroups(
          DescribeTargetGroupsRequest.builder().names(targets.targetGroupName(slug)).build())
        .targetGroups()
        .asScala
        .head
        .targetGroupArn()
      elb
        .describeTargetHealth(DescribeTargetHealthRequest.builder().targetGroupArn(arn).build())
        .targetHealthDescriptions()
        .asScala
        .count(_.targetHealth().state() == TargetHealthStateEnum.HEALTHY)
    .mapError(e => s"Could not read target health for '$slug': ${e.getMessage}")

  /** Waits for one healthy target, and says whether it got one: the confirmation that a request
    * would be answered by a container rather than by a 503 from the load balancer.
    */
  def awaitHealthyTarget(slug: String, within: Duration): ZIO[Any, String, Boolean] = Poll
    .until(healthyTargets(slug), within)(_ > 0)
    .map(_.isDefined)

  /** Whether this location's rule is answering with the paused body. Read from the rule's own
    * action, which is where the state lives: a pause writes nothing to the database.
    */
  def ruleIsPaused(slug: String): ZIO[Any, String, Boolean] =
    val pattern = targets.pathPattern(slug)
    ZIO
      .attemptBlocking:
        import scala.jdk.CollectionConverters.*
        elb
          .describeRules(DescribeRulesRequest.builder().listenerArn(targets.listenerArn).build())
          .rules()
          .asScala
          .filter(_.conditions().asScala.exists(_.values().asScala.contains(pattern)))
          .exists(_.actions().asScala.exists(_.`type`() == ActionTypeEnum.FIXED_RESPONSE))
      .mapError(e => s"Could not read the rule for '$slug': ${e.getMessage}")

  /** Everything a deploy made, removed in reverse order: service, rules, target group, task
    * definitions. A target group cannot go while a rule still forwards to it, and a registered
    * service holds it too. Every step tolerates its resource being absent, so a teardown can finish
    * what a failed one started.
    *
    * The log group is deliberately kept; `deleteLogGroup` is never called.
    *
    * Nothing in the database or in S3 is touched, so a destroyed location is one `deploy_location`
    * away from being back.
    */
  def destroy(slug: String): ZIO[Any, String, DestroyReport] =
    val serviceName = targets.serviceName(slug)
    val pattern = targets.pathPattern(slug)
    ZIO
      .attemptBlocking:
        import scala.jdk.CollectionConverters.*

        // The service first, forced so it goes with tasks still running.
        //
        // Looked up before it is deleted, rather than inferred from whether the delete threw:
        // `deleteService` succeeds again on a service already INACTIVE.
        val live =
          try
            ecs
              .describeServices(
                DescribeServicesRequest
                  .builder()
                  .cluster(targets.cluster)
                  .services(serviceName)
                  .build())
              .services()
              .asScala
              .exists(_.status() != "INACTIVE")
          catch
            case _: ClusterNotFoundException =>
              false
        val serviceGone =
          live && {
            try
              ecs.deleteService(
                DeleteServiceRequest
                  .builder()
                  .cluster(targets.cluster)
                  .service(serviceName)
                  .force(true)
                  .build())
              true
            catch
              case _: ServiceNotFoundException =>
                false
              case _: ClusterNotFoundException =>
                false
          }

        // Then the rule, which is what holds the target group.
        val ruleArns =
          elb
            .describeRules(DescribeRulesRequest.builder().listenerArn(targets.listenerArn).build())
            .rules()
            .asScala
            .filter(_.conditions().asScala.exists(_.values().asScala.contains(pattern)))
            .map(_.ruleArn())
            .toList
        ruleArns.foreach(arn => elb.deleteRule(DeleteRuleRequest.builder().ruleArn(arn).build()))

        val targetGroupGone =
          try
            val arn = elb
              .describeTargetGroups(
                DescribeTargetGroupsRequest.builder().names(targets.targetGroupName(slug)).build())
              .targetGroups()
              .asScala
              .head
              .targetGroupArn()
            elb.deleteTargetGroup(DeleteTargetGroupRequest.builder().targetGroupArn(arn).build())
            true
          catch
            case _: TargetGroupNotFoundException =>
              false

        // And the task definitions, which linger as ACTIVE revisions forever.
        //
        // `familyPrefix` is a prefix and not a name, so asking for `captal-cafe` also answers with
        // `captal-cafe-centro`. The family has to be re-checked here to keep a teardown inside its
        // own location.
        val family = targets.serviceName(slug)
        val revisions =
          ecs
            .listTaskDefinitions(ListTaskDefinitionsRequest.builder().familyPrefix(family).build())
            .taskDefinitionArns()
            .asScala
            .filter(arn => arn.split('/').last.split(':').head == family)
            .toList
        revisions.foreach(arn =>
          ecs.deregisterTaskDefinition(
            DeregisterTaskDefinitionRequest.builder().taskDefinition(arn).build()))

        DestroyReport(
          serviceDeleted = serviceGone,
          rulesDeleted = ruleArns.size,
          targetGroupDeleted = targetGroupGone,
          taskDefinitionsDeregistered = revisions.size,
          logGroup = targets.logGroup(slug)
        )
      .mapError(e => s"Could not tear '$slug' down: ${e.getMessage}")
  end destroy
end InfraStore

/** What a teardown removed. Counted rather than asserted: a teardown that follows a failed one
  * finds some of it already gone.
  */
final case class DestroyReport(
    serviceDeleted: Boolean,
    rulesDeleted: Int,
    targetGroupDeleted: Boolean,
    taskDefinitionsDeregistered: Int,
    logGroup: String)

object InfraStore:

  /** What the load balancer answers on a paused location's API path. A contract with the portal,
    * which reads it and goes to the maintenance page by itself; there is no schema between them.
    */
  val PausedBody: String = """{"status":"paused","reason":"maintenance"}"""

  /** Absent whenever [[DeployTargets]] is, so the deploy tools are never registered without the
    * configuration they need.
    */
  val layer: ZLayer[Option[DeployTargets], Throwable, Option[InfraStore]] = ZLayer.scoped:
    ZIO
      .service[Option[DeployTargets]]
      .flatMap:
        case None =>
          ZIO.none
        case Some(targets) =>
          for
            endpoint <- System.env("AWS_ENDPOINT_URL").orDie
            ecs <- ZIO.acquireRelease(ZIO.attempt(ecsClient(endpoint)))(c => ZIO.succeed(c.close()))
            elb <- ZIO.acquireRelease(ZIO.attempt(elbClient(endpoint)))(c => ZIO.succeed(c.close()))
            logs <-
              ZIO.acquireRelease(ZIO.attempt(logsClient(endpoint)))(c => ZIO.succeed(c.close()))
          yield Some(InfraStore(ecs, elb, logs, targets))

  // The same `AWS_ENDPOINT_URL` override the S3 client takes: LocalStack emulates ECS, ELBv2 and
  // Logs.
  private def ecsClient(endpoint: Option[String]) =
    endpoint.fold(EcsClient.create())(url =>
      EcsClient.builder().endpointOverride(URI.create(url)).build())

  private def elbClient(endpoint: Option[String]) =
    endpoint.fold(ElasticLoadBalancingV2Client.create())(url =>
      ElasticLoadBalancingV2Client.builder().endpointOverride(URI.create(url)).build())

  private def logsClient(endpoint: Option[String]) =
    endpoint.fold(CloudWatchLogsClient.create())(url =>
      CloudWatchLogsClient.builder().endpointOverride(URI.create(url)).build())
end InfraStore
