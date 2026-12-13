package whitelabel.captal.telemetry

import java.io.{BufferedInputStream, DataInputStream, IOException}
import java.net.{InetSocketAddress, Socket}
import java.nio.charset.StandardCharsets

import io.opentelemetry.api.common.{AttributeKey, Attributes}
import whitelabel.captal.telemetry.Polled.{Kind, Point, Reading}
import zio.*

/** Redis's own numbers, from `INFO` on each instance at `REDIS_LOCK_ADDRESSES`: its CPU, memory and
  * network, the commands and clients it served, and the keys it holds. Named as the OpenTelemetry
  * Collector's Redis receiver names them, so they read as any Redis's would.
  */
object RedisMetrics:
  private val Host = AttributeKey.stringKey("server.address")
  private val Port = AttributeKey.longKey("server.port")
  private val State = AttributeKey.stringKey("state")
  private val Db = AttributeKey.stringKey("db")

  /** `host:port` separated by commas, as `REDIS_LOCK_ADDRESSES` lists them; 6379 without a port. */
  def addressesOf(raw: String): List[(String, Int)] = raw
    .split(',')
    .toList
    .map(_.trim)
    .filter(_.nonEmpty)
    .map: address =>
      address.split(':') match
        case Array(host, port) if port.toIntOption.isDefined =>
          (host, port.toInt)
        case _ =>
          (address, 6379)

  /** `INFO`'s answer as its fields; section headers and blank lines dropped. */
  def infoOf(text: String): Map[String, String] =
    text
      .linesIterator
      .map(_.trim)
      .filter(line => line.nonEmpty && !line.startsWith("#"))
      .flatMap: line =>
        line.split(":", 2) match
          case Array(key, value) =>
            Some(key -> value)
          case _ =>
            None
      .toMap

  /** The fields of `info`, from the instance at `host`:`port`, as points. */
  def pointsOf(host: String, port: Int, info: Map[String, String]): List[Point] =
    val instance = Attributes.of(Host, host, Port, port.toLong)
    def point(name: String, kind: Kind, unit: String, field: String) = info
      .get(field)
      .flatMap(_.toDoubleOption)
      .map(Point(name, kind, unit, _, instance))
    val fields =
      List(
        point("redis.clients.connected", Kind.UpDown, "{client}", "connected_clients"),
        point("redis.memory.used", Kind.Gauge, "By", "used_memory"),
        point("redis.memory.rss", Kind.Gauge, "By", "used_memory_rss"),
        point("redis.memory.fragmentation_ratio", Kind.Gauge, "1", "mem_fragmentation_ratio"),
        point("redis.commands", Kind.Gauge, "{ops}/s", "instantaneous_ops_per_sec"),
        point("redis.commands.processed", Kind.Counter, "{command}", "total_commands_processed"),
        point(
          "redis.connections.received",
          Kind.Counter,
          "{connection}",
          "total_connections_received"),
        point("redis.connections.rejected", Kind.Counter, "{connection}", "rejected_connections"),
        point("redis.net.input", Kind.Counter, "By", "total_net_input_bytes"),
        point("redis.net.output", Kind.Counter, "By", "total_net_output_bytes"),
        point("redis.keyspace.hits", Kind.Counter, "{hit}", "keyspace_hits"),
        point("redis.keyspace.misses", Kind.Counter, "{miss}", "keyspace_misses"),
        point("redis.keys.expired", Kind.Counter, "{event}", "expired_keys"),
        point("redis.keys.evicted", Kind.Counter, "{key}", "evicted_keys"),
        point("redis.uptime", Kind.Counter, "s", "uptime_in_seconds")
      ).flatten
    val cpu = List("sys" -> "used_cpu_sys", "user" -> "used_cpu_user").flatMap: (state, field) =>
      info
        .get(field)
        .flatMap(_.toDoubleOption)
        .map(
          Point(
            "redis.cpu.time",
            Kind.Counter,
            "s",
            _,
            instance.toBuilder.put(State, state).build()))
    // `db0:keys=3,expires=3,avg_ttl=12000`: the keys each database holds, the locks among them.
    val keys = info
      .toList
      .collect {
        case (db, stats) if db.startsWith("db") && db.drop(2).toIntOption.isDefined =>
          db -> stats
      }
      .flatMap: (db, stats) =>
        stats
          .split(',')
          .collectFirst { case s"keys=$count" =>
            count
          }
          .flatMap(_.toDoubleOption)
          .map(
            Point("redis.db.keys", Kind.Gauge, "{key}", _, instance.toBuilder.put(Db, db).build()))
    fields ++ cpu ++ keys
  end pointsOf

  /** `INFO`, asked of the instance at `host`:`port` over Redis's protocol. */
  def info(host: String, port: Int): Task[String] = ZIO.attemptBlocking:
    val socket = Socket()
    try
      socket.connect(InetSocketAddress(host, port), 2000)
      socket.setSoTimeout(5000)
      val out = socket.getOutputStream
      out.write("*1\r\n$4\r\nINFO\r\n".getBytes(StandardCharsets.US_ASCII))
      out.flush()
      val in = DataInputStream(BufferedInputStream(socket.getInputStream))
      val header = line(in)
      if !header.startsWith("$") then
        throw IOException(s"INFO answered `$header`")
      val body = new Array[Byte](header.drop(1).toInt)
      in.readFully(body)
      String(body, StandardCharsets.UTF_8)
    finally
      socket.close()

  private def line(in: DataInputStream): String =
    val bytes =
      Iterator
        .continually(in.read())
        .takeWhile(byte => byte != '\n' && byte != -1)
        .map(_.toByte)
        .toArray
    String(bytes, StandardCharsets.US_ASCII).stripSuffix("\r")

  /** A round of reading every instance; one that does not answer is a problem, not a failure. */
  def reader(addresses: List[(String, Int)]): Task[Reading] = ZIO
    .foreachPar(addresses): (host, port) =>
      info(host, port).fold(
        error => Reading(Nil, List(s"$host:$port: ${error.getMessage}")),
        text => Reading(pointsOf(host, port, infoOf(text)), Nil))
    .map(reads => Reading(reads.flatMap(_.points), reads.flatMap(_.problems)))
end RedisMetrics
