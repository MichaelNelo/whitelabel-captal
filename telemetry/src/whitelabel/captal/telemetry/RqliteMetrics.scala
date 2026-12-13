package whitelabel.captal.telemetry

import java.io.IOException
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration as JDuration

import scala.util.Try

import io.circe.Json
import io.circe.parser.parse
import io.opentelemetry.api.common.{AttributeKey, Attributes}
import whitelabel.captal.telemetry.Polled.{Kind, Point, Reading}
import zio.*

/** rqlite's own numbers, which it serves to be read and sends nowhere: which nodes the cluster sees
  * and which leads (`/nodes?ver=2`), and, from each node that answers, its counters (`/debug/vars`)
  * and its Raft and database state (`/status`).
  *
  * The counters are named and typed as rqlite's own OTLP export names them, built and not yet
  * switched on as of 10.10 (`otlp/bridge.go`): `rqlite.<map>.<key>` for every number in each map
  * but the command line and the Go runtime's, a gauge when the key is a duration, a size, a ratio
  * or a `last_` value and a counter otherwise. So the day that export is turned on, the names stay.
  */
object RqliteMetrics:
  /** A node as `/nodes` lists it: its id, where its API is, and what the asked node sees of it. */
  final case class Node(id: String, api: String, reachable: Boolean, leader: Boolean)

  private val NodeId = AttributeKey.stringKey("rqlite.node.id")
  private val Address = AttributeKey.stringKey("server.address")

  /** Keys rqlite's export takes for bytes although their names do not say so. */
  private val Bytes = Set("db.precompact_wal_size", "snapshot.persist_size")

  /** `jdbc:rqlite:http://host:4001?…`, the database's URL, as the node it names:
    * `http://host:4001`.
    */
  def baseOf(jdbcUrl: String): Option[String] = Some(
    jdbcUrl.stripPrefix("jdbc:rqlite:").takeWhile(_ != '?').stripSuffix("/")).filter(
    _.startsWith("http"))

  /** `/nodes?ver=2` as its nodes. */
  def nodesOf(body: String): Either[String, List[Node]] =
    for
      json  <- parse(body).left.map(_.message)
      nodes <- json.hcursor.downField("nodes").as[List[Json]].left.map(_.message)
    yield nodes.flatMap: node =>
      val fields = node.hcursor
      for
        id  <- fields.get[String]("id").toOption
        api <- fields.get[String]("api_addr").toOption
      yield Node(
        id,
        api,
        fields.get[Boolean]("reachable").getOrElse(false),
        fields.get[Boolean]("leader").getOrElse(false))

  /** `/debug/vars` as `<map>.<key>` and its value: every number of every map but `cmdline` and
    * `memstats`, and from `memstats` the heap in use and what the process took from the system.
    */
  def varsOf(body: String): Either[String, Map[String, Double]] = parse(body)
    .left
    .map(_.message)
    .map: json =>
      val maps = json.asObject.toList.flatMap(_.toList)
      val counters = maps.flatMap:
        case (map, values) if map != "cmdline" && map != "memstats" =>
          numbers(values).map((key, value) => s"$map.$key" -> value)
        case _ =>
          Nil
      val memory = maps
        .collectFirst { case ("memstats", values) =>
          numbers(values)
        }
        .toList
        .flatten
        .collect {
          case ("HeapAlloc", value) =>
            "memstats.heap_alloc" -> value
          case ("Sys", value) =>
            "memstats.sys" -> value
        }
      (counters ++ memory).toMap

  private def numbers(values: Json): List[(String, Double)] = values
    .asObject
    .toList
    .flatMap(_.toList)
    .flatMap((key, value) => value.asNumber.map(number => key -> number.toDouble))

  /** `/status` as the Raft indexes and the database's sizes, each under its metric's name. */
  def statusOf(body: String): Either[String, Map[String, Double]] = parse(body)
    .left
    .map(_.message)
    .map: json =>
      val store = json.hcursor.downField("store")
      val raft = store.downField("raft")
      List(
        "raft.commit_index"  -> raft.get[Double]("commit_index").toOption,
        "raft.applied_index" -> raft.get[Double]("applied_index").toOption,
        "db.size"            -> store.downField("sqlite3").get[Double]("db_size").toOption,
        "dir.size"           -> store.get[Double]("dir_size").toOption
      ).collect { case (name, Some(value)) =>
          name -> value
        }
        .toMap

  /** How rqlite's export types and measures `name`, a `<map>.<key>`: a gauge for a duration, a
    * size, a ratio or a `last_` value; milliseconds for a duration (microseconds when the key says
    * `_us`), bytes for `_bytes` and the sizes it knows are bytes.
    */
  def kindOf(name: String): (Kind, String) =
    val key = name.substring(name.lastIndexOf('.') + 1)
    val duration = key.contains("duration")
    val gauge =
      duration || key.endsWith("_size") || key.endsWith("_ratio") || key.startsWith("last_") ||
        name.startsWith("memstats.") || name.startsWith("raft.") || name.endsWith(".size")
    val unit =
      if duration then
        if key.endsWith("_us") then
          "us"
        else
          "ms"
      else if key.endsWith("_ratio") then
        "1"
      else if key.endsWith("_bytes") || Bytes(name) || name.startsWith("memstats.") ||
        name.endsWith(".size") then
        "By"
      else
        ""
    (
      if gauge then
        Kind.Gauge
      else
        Kind.Counter
      ,
      unit)
  end kindOf

  private def attributesOf(node: Node) = Attributes.of(
    NodeId,
    node.id,
    Address,
    Try(URI.create(node.api).getHost).toOption.flatMap(Option(_)).getOrElse(node.api))

  /** Whether the cluster sees `node`, and whether it leads. */
  def presenceOf(node: Node): List[Point] =
    val attributes = attributesOf(node)
    List(
      Point(
        "rqlite.node.reachable",
        Kind.Gauge,
        "1",
        if node.reachable then
          1
        else
          0
        ,
        attributes),
      Point(
        "rqlite.node.leader",
        Kind.Gauge,
        "1",
        if node.leader then
          1
        else
          0
        ,
        attributes)
    )
  end presenceOf

  /** What `node` answered, as points under `rqlite.`. */
  def pointsOf(node: Node, values: Map[String, Double]): List[Point] =
    val attributes = attributesOf(node)
    values
      .toList
      .sortBy(_._1)
      .map: (name, value) =>
        val (kind, unit) = kindOf(name)
        Point(s"rqlite.$name", kind, unit, value, attributes)

  /** A round of reading the cluster through `base`, one of its nodes: every node's presence, and
    * the numbers of each that answers. A node that does not is a problem, not a failure.
    */
  def reader(base: String): Task[Reading] =
    val client = HttpClient.newBuilder().connectTimeout(JDuration.ofSeconds(2)).build()
    def get(url: String): Task[String] = ZIO.attemptBlocking:
      val response = client.send(
        HttpRequest.newBuilder(URI.create(url)).timeout(JDuration.ofSeconds(5)).GET().build(),
        HttpResponse.BodyHandlers.ofString())
      if response.statusCode == 200 then
        response.body
      else
        throw IOException(s"HTTP ${response.statusCode} from $url")
    def answered(node: Node): UIO[Reading] = get(s"${node.api}/debug/vars")
      .zipPar(get(s"${node.api}/status"))
      .flatMap: (vars, status) =>
        ZIO
          .fromEither(varsOf(vars).flatMap(counters => statusOf(status).map(counters ++ _)))
          .mapError(IOException(_))
      .fold(
        error => Reading(Nil, List(s"node ${node.id} at ${node.api}: ${error.getMessage}")),
        values => Reading(pointsOf(node, values), Nil))
    get(s"$base/nodes?ver=2")
      .flatMap(body => ZIO.fromEither(nodesOf(body)).mapError(IOException(_)))
      .flatMap: nodes =>
        ZIO
          .foreachPar(nodes): node =>
            if node.reachable then
              answered(node).map(read => read.copy(points = presenceOf(node) ++ read.points))
            else
              ZIO.succeed(
                Reading(presenceOf(node), List(s"node ${node.id} at ${node.api}: not reachable")))
          .map(reads => Reading(reads.flatMap(_.points), reads.flatMap(_.problems)))
  end reader
end RqliteMetrics
