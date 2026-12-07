package whitelabel.captal.e2e.steps

import com.jamesward.ziohttp.mcp.{CallToolResult, ToolContent}
import io.cucumber.scala.{EN, ScalaDsl}
import whitelabel.captal.e2e.backoffice.{Backoffice, Locations}
import whitelabel.captal.e2e.guest.Portal
import whitelabel.captal.e2e.scenario.{Run, World}
import whitelabel.captal.e2e.venue.Venue
import whitelabel.captal.mcp.tools.{DeployTools, UnifiTools}
import whitelabel.captal.platform.locks.{Acquired, DistributedLock, Redlock}
import whitelabel.captal.platform.operations.AccessPointLock
import zio.{UIO, ZIO}

/** Where the load balancer sends a phone UniFi sends to the external portal server, as the access
  * point's dispatch rule says: an access point with an address of its own sends its guests there,
  * one no location has is turned away, and one two locations are configured with sends its guests
  * to the one that took it, deployed. That every other access point sends its guests to its own
  * location's portal is what every feature's arrival checks ([[Locations.Deployed.portal]]).
  */
final class DispatchSteps extends ScalaDsl with EN:
  /** What the load balancer answered the scenario's last phone: its status and `Location`. */
  private var answered = Option.empty[(Int, Option[String])]

  /** The access point the scenario's last phone joined through. */
  private var through = Option.empty[String]

  /** What the backoffice answered the scenario's last deploy tried. */
  private var tried = Option.empty[CallToolResult]

  /** The token another change holds the access points' lock under, while it holds it. */
  private var otherChange = Option.empty[String]

  /** What the backoffice answered each of two deploys tried at once, by location. */
  private var raced = Map.empty[String, CallToolResult]

  /** The one of them that started, and its run. */
  private var deployed = Option.empty[(String, DeployTools.RunView)]

  Given("""a deployed location {string} whose access point sends its guests to {string}""") {
    (name: String, address: String) =>
      val location =
        Locations.once(s"dispatch-$name"):
          val created = Locations.create(name)
          Backoffice.tool[UnifiTools.UpdateAccessPointRequest, UnifiTools.StatusResponse](
            "update_access_point",
            UnifiTools.UpdateAccessPointRequest(
              created.slug,
              Venue.apFor(created.slug),
              redirectUrl = Some(address)))
          Locations.addAdvertiserVideo(created)
          Locations.deploy(created)
      World.use(name, location)
  }

  /** `taker` deployed, which takes its own access point; `waiter`, not deployed, configured with it
    * too, chosen on the page from the access points the system has.
    */
  Given(
    """a deployed location {string} and a location {string} configured with its access point""") {
    (taker: String, waiter: String) =>
      val took = Locations.once(s"dispatch-$taker")(Locations.deploy(Locations.create(taker)))
      val waiting =
        Locations.once(s"dispatch-$waiter"):
          val created = Locations.create(waiter)
          Locations.configureUnifi(
            created.slug,
            Venue.AccessMinutes,
            ap = Some(Venue.apFor(took.slug)))
          created
      World.use(taker, took)
      World.use(waiter, waiting)
  }

  When("""the operator tries to deploy {string}""") { (name: String) =>
    tried = Some(
      Backoffice.call(
        "deploy_location",
        Backoffice.args(DeployTools.DeployRequest(World.location(name).slug))))
  }

  Then("""the deploy is refused, since {string} took the access point""") { (taker: String) =>
    val result = tried.getOrElse(throw AssertionError("No deploy was tried yet"))
    val said =
      result
        .content
        .collect { case ToolContent.Text(text, _) =>
          text
        }
        .mkString
    val slug = World.location(taker).slug
    assert(
      result.isError.contains(true) && said.contains(Venue.apFor(slug)) && said.contains(slug),
      s"The deploy was not refused for the access point $slug took: $said"
    )
  }

  When("""the operator deploys {string}""") { (name: String) =>
    Locations.deploy(World.location(name))
  }

  When("""a phone joins through the access point of {string}""") { (name: String) =>
    val ap = Venue.apFor(World.location(name).slug)
    through = Some(ap)
    val query = s"id=02:aa:bb:cc:dd:ee&ap=$ap&ssid=E2E"
    // The rule is written once the deploy has ended: asked again until it answers.
    val deadline = System.nanoTime + 60_000_000_000L
    def ask(): (Int, Option[String]) =
      Venue.dispatch(query) match
        case (302, location) =>
          (302, location)
        case _ if System.nanoTime < deadline =>
          Thread.sleep(500)
          ask()
        case other =>
          other
    answered = Some(ask())
  }

  When("""a phone joins through the access point {string}, which no location has""") {
    (mac: String) =>
      answered = Some(Venue.dispatch(s"id=02:aa:bb:cc:dd:ee&ap=$mac&ssid=E2E"))
  }

  /** The address's host, path and own query, which is what LocalStack carries of it: it answers the
    * rule's `#{query}` as it is, where AWS puts the phone's query (see the dispatch plan).
    */
  Then("""the load balancer sends it to {string}""") { (address: String) =>
    val (status, location) = answered.getOrElse(throw AssertionError("No phone has joined yet"))
    val expected = java.net.URI.create(address)
    val sent = location.map(java.net.URI.create)
    assert(
      status == 302 &&
        sent.exists(to =>
          to.getHost == expected.getHost && to.getPath == expected.getPath &&
            Option(to.getQuery).exists(_.startsWith(expected.getQuery))),
      s"The load balancer answered $status${location.fold("")(l =>
          s" to $l")}, not a redirect to $address"
    )
  }

  Then("""the load balancer sends it to the portal of {string}""") { (name: String) =>
    sentToPortal(through.getOrElse(throw AssertionError("No phone has joined yet")), name)
  }

  Then("""the load balancer answers {int}""") { (status: Int) =>
    val (got, location) = answered.getOrElse(throw AssertionError("No phone has joined yet"))
    assert(got == status, s"The load balancer answered $got${location.fold("")(l => s" to $l")}")
  }

  Given("""a location {string} configured with an access point of its own""") { (name: String) =>
    World.use(name, Locations.create(name))
  }

  /** As another location's start holds it while its command reads the access points and its
    * transaction writes them: the backoffice's own lock, in the Redis it takes it in.
    */
  Given("""another change is taking access points""") { () =>
    val token = s"e2e-change-${java.util.UUID.randomUUID}"
    val acquired = onLocks(_.acquire(AccessPointLock.Resource, token, AccessPointLock.Ttl))
    assert(acquired.isInstanceOf[Acquired.Held], s"The access points' lock was not free: $acquired")
    otherChange = Some(token)
  }

  When("""the other change lets the access points go""") { () =>
    letGo()
  }

  Then("""the deploy is refused, since another change is taking access points""") { () =>
    val result = tried.getOrElse(throw AssertionError("No deploy was tried yet"))
    val said = textOf(result)
    assert(
      result.isError.contains(true) && said.contains("Another change is taking access points"),
      s"The deploy was not refused for the access points' lock: $said"
    )
  }

  Then("""{string} has started no run""") { (name: String) =>
    val run = Locations.latestRun(World.location(name).slug)
    assert(run.isEmpty, s"${World.location(name).slug} started a run: $run")
  }

  Given(
    """a location {string} and a location {string} configured with its access point, neither deployed""") {
    (first: String, second: String) =>
      val one = Locations.create(first)
      val other = Locations.create(second)
      Locations.configureUnifi(other.slug, Venue.AccessMinutes, ap = Some(Venue.apFor(one.slug)))
      World.use(first, one)
      World.use(second, other)
  }

  /** Both calls in flight together, each on a thread of its own, as two operators' would be. */
  When("""the operator deploys {string} and {string} at the same time""") {
    (first: String, second: String) =>
      raced =
        Run(
          ZIO.foreachPar(List(first, second))(name =>
            ZIO
              .attemptBlocking(
                Backoffice.call(
                  "deploy_location",
                  Backoffice.args(DeployTools.DeployRequest(World.location(name).slug))))
              .map(name -> _))).toMap
  }

  /** Refused either way: by the lock, when its start came while the other's held it, or by `core`,
    * naming the location that took the access point, when it came after.
    */
  Then("""one of them is deploying and the other was refused""") { () =>
    val (deploying, refused) = raced.partition((_, result) => !result.isError.contains(true))
    assert(
      deploying.size == 1 && refused.size == 1,
      s"Not one deploy and one refusal: ${raced.view.mapValues(textOf).toMap}")
    val (winner, started) = deploying.head
    val (loser, answer) = refused.head
    val said = textOf(answer)
    assert(
      said.contains("Another change is taking access points") ||
        said.contains(World.location(winner).slug),
      s"The deploy of $loser was refused for something else: $said"
    )
    deployed = Some(winner -> Backoffice.decode[DeployTools.RunView]("deploy_location", started))
  }

  Then(
    """once its deploy has run, a phone joining through the access point of {string} is sent to its portal""") {
    (owner: String) =>
      val (winner, started) = deployed.getOrElse(throw AssertionError("No deploy was started yet"))
      val finished = Backoffice.awaitRun(started)
      assert(finished.status == "succeeded", s"The deploy of $winner ended ${finished.status}")
      Portal.awaitServing(World.location(winner))
      sentToPortal(Venue.apFor(World.location(owner).slug), winner)
  }

  /** A lock held for a scenario that failed before letting it go would refuse the next feature's
    * deploys until it expired.
    */
  After { _ =>
    letGo()
  }

  private def letGo(): Unit =
    otherChange.foreach(token => onLocks(_.release(AccessPointLock.Resource, token)))
    otherChange = None

  /** `ask` of the backoffice's locks, through a connection of its own. */
  private def onLocks[A](ask: DistributedLock => UIO[A]): A = Run(
    ZIO.scoped(Redlock.layer.build.flatMap(locks => ask(locks.get))))

  private def textOf(result: CallToolResult): String =
    result
      .content
      .collect { case ToolContent.Text(text, _) =>
        text
      }
      .mkString

  /** Asked again until it does: the rules are written once the deploy has ended, and until then the
    * access point's rule still sends its guests where it did.
    */
  private def sentToPortal(ap: String, name: String): Unit =
    val location = World.location(name)
    val expected = java.net.URI.create(location.address)
    def portal(answer: (Int, Option[String])) =
      answer match
        case (302, Some(to)) =>
          val sent = java.net.URI.create(to)
          sent.getHost == expected.getHost && sent.getPath == expected.getPath
        case _ =>
          false
    val deadline = System.nanoTime + 60_000_000_000L
    def ask(): (Int, Option[String]) =
      val answer = Venue.dispatch(s"id=02:aa:bb:cc:dd:ee&ap=$ap&ssid=E2E")
      if portal(answer) || System.nanoTime > deadline then
        answer
      else
        Thread.sleep(500)
        ask()
    val (status, sent) = ask()
    assert(
      portal((status, sent)),
      s"The load balancer answered $status${sent.fold("")(l => s" to $l")}, not ${location
          .address}")
  end sentToPortal
end DispatchSteps
