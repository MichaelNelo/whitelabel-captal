package whitelabel.captal.telemetry

import scala.jdk.CollectionConverters.*

import io.opentelemetry.api.common.{AttributeKey, Attributes}
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.data.MetricData
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import whitelabel.captal.telemetry.Polled.{Kind, Point, Reading}
import zio.*
import zio.test.*

/** rqlite's and Redis's numbers, read as they answer them, recorded by the daemon that polls them.
  */
object DependencyMetricsSpec extends ZIOSpecDefault:

  // What rqlite 10.6.1 answers, cut down to a few fields of each kind.
  private val Nodes =
    """{"nodes": [
      |  {"id": "a1", "api_addr": "http://10.0.1.5:4001", "addr": "10.0.1.5:4002", "voter": true, "reachable": true, "leader": true},
      |  {"id": "b2", "api_addr": "http://10.0.2.6:4001", "addr": "10.0.2.6:4002", "voter": true, "reachable": false, "leader": false}
      |]}""".stripMargin

  private val Vars =
    """{"cmdline": ["rqlited", "-node-id", "a1"],
      | "memstats": {"HeapAlloc": 1048576, "Sys": 8388608, "NumGC": 4, "BySize": [{"Size": 8}]},
      | "http": {"executions": 12, "queries": 30, "addr": "0.0.0.0:4001"},
      | "store": {"fsm_apply_duration_us": 250, "leader_changes_observed": 1},
      | "snapshot": {"persist_size": 4096, "persist_duration_ms": 7},
      | "db.wal": {"compact_frames_ratio": 0.5}}""".stripMargin

  private val Status =
    """{"store": {"dir_size": 65536, "sqlite3": {"db_size": 8192},
      |  "raft": {"state": "Leader", "commit_index": 42, "applied_index": 41}}}""".stripMargin

  // What Redis 7.4 answers to INFO, cut down, with its line endings.
  private val Info = List(
    "# Server",
    "uptime_in_seconds:120",
    "# Clients",
    "connected_clients:3",
    "# Memory",
    "used_memory:986984",
    "used_memory_rss:7667712",
    "mem_fragmentation_ratio:8.10",
    "# Stats",
    "total_commands_processed:500",
    "instantaneous_ops_per_sec:2",
    "total_net_input_bytes:14000",
    "total_net_output_bytes:28000",
    "# CPU",
    "used_cpu_sys:0.053617",
    "used_cpu_user:0.017967",
    "# Keyspace",
    "db0:keys=3,expires=3,avg_ttl=12000"
  ).mkString("\r\n")

  private def named(points: List[Point], name: String) = points.filter(_.name == name)

  private def metric(metrics: Iterable[MetricData], name: String) = metrics.find(_.getName == name)

  def spec =
    suite("Dependency metrics")(
      suite("rqlite")(
        test("the database's JDBC URL names the node to ask"):
          assertTrue(
            RqliteMetrics.baseOf("jdbc:rqlite:http://rqlite.captal.local:4001?level=strong") ==
              Some("http://rqlite.captal.local:4001"),
            RqliteMetrics.baseOf("jdbc:sqlite:file.db").isEmpty
          )
        ,
        test("/nodes reads into every node, what the asked node sees of it"):
          assertTrue(
            RqliteMetrics.nodesOf(Nodes) ==
              Right(
                List(
                  RqliteMetrics.Node("a1", "http://10.0.1.5:4001", reachable = true, leader = true),
                  RqliteMetrics.Node(
                    "b2",
                    "http://10.0.2.6:4001",
                    reachable = false,
                    leader = false)
                )))
        ,
        test(
          "/debug/vars reads every map's numbers but the command line, and the Go heap and system"):
          assertTrue(
            RqliteMetrics.varsOf(Vars) ==
              Right(
                Map(
                  "http.executions"               -> 12.0,
                  "http.queries"                  -> 30.0,
                  "store.fsm_apply_duration_us"   -> 250.0,
                  "store.leader_changes_observed" -> 1.0,
                  "snapshot.persist_size"         -> 4096.0,
                  "snapshot.persist_duration_ms"  -> 7.0,
                  "db.wal.compact_frames_ratio"   -> 0.5,
                  "memstats.heap_alloc"           -> 1048576.0,
                  "memstats.sys"                  -> 8388608.0
                )))
        ,
        test("/status reads into the Raft indexes and the database's sizes"):
          assertTrue(
            RqliteMetrics.statusOf(Status) ==
              Right(
                Map(
                  "raft.commit_index"  -> 42.0,
                  "raft.applied_index" -> 41.0,
                  "db.size"            -> 8192.0,
                  "dir.size"           -> 65536.0)))
        ,
        test("a counter is typed and measured as rqlite's own export would"):
          assertTrue(
            RqliteMetrics.kindOf("store.fsm_apply_duration_us") == (Kind.Gauge, "us"),
            RqliteMetrics.kindOf("snapshot.persist_duration_ms") == (Kind.Gauge, "ms"),
            RqliteMetrics.kindOf("snapshot.persist_size") == (Kind.Gauge, "By"),
            RqliteMetrics.kindOf("db.wal.compact_frames_ratio") == (Kind.Gauge, "1"),
            RqliteMetrics.kindOf("uploader.last_upload_bytes") == (Kind.Gauge, "By"),
            RqliteMetrics.kindOf("uploader.total_upload_bytes") == (Kind.Counter, "By"),
            RqliteMetrics.kindOf("http.executions") == (Kind.Counter, "")
          )
        ,
        test("a node's points carry its id and address, under rqlite's names"):
          val node = RqliteMetrics.Node(
            "a1",
            "http://10.0.1.5:4001",
            reachable = true,
            leader = true)
          val points =
            RqliteMetrics.presenceOf(node) ++
              RqliteMetrics.pointsOf(node, Map("http.executions" -> 12.0))
          val attributes = points.map(_.attributes).distinct
          assertTrue(
            named(points, "rqlite.node.leader").map(_.value) == List(1.0),
            named(points, "rqlite.http.executions").map(_.kind) == List(Kind.Counter),
            attributes.size == 1,
            attributes.head.get(AttributeKey.stringKey("rqlite.node.id")) == "a1",
            attributes.head.get(AttributeKey.stringKey("server.address")) == "10.0.1.5"
          )
      ),
      suite("Redis")(
        test("the lock's addresses read with Redis's port where none is given"):
          assertTrue(
            RedisMetrics.addressesOf(" redis-0.captal.local:6380, 10.0.3.7 ") ==
              List(("redis-0.captal.local", 6380), ("10.0.3.7", 6379)))
        ,
        test("INFO reads into the Collector's names, the CPU by state and the keys by database"):
          val points = RedisMetrics.pointsOf("10.0.3.7", 6379, RedisMetrics.infoOf(Info))
          val state = AttributeKey.stringKey("state")
          assertTrue(
            named(points, "redis.memory.used").map(_.value) == List(986984.0),
            named(points, "redis.clients.connected").map(_.kind) == List(Kind.UpDown),
            named(points, "redis.net.output").map(_.value) == List(28000.0),
            named(points, "redis.cpu.time").map(_.attributes.get(state)).toSet ==
              Set("sys", "user"),
            named(points, "redis.db.keys").map(_.value) == List(3.0),
            named(points, "redis.uptime").map(_.unit) == List("s")
          )
      ),
      test("each round is recorded, a name that appears later included, the latest value standing"):
        val reader = InMemoryMetricReader.create()
        val meter = SdkMeterProvider.builder().registerMetricReader(reader).build().get("test")
        val first = Reading(List(Point("x.count", Kind.Counter, "", 5, Attributes.empty())), Nil)
        val second = Reading(
          List(
            Point("x.count", Kind.Counter, "", 8, Attributes.empty()),
            Point("x.size", Kind.Gauge, "By", 64, Attributes.empty())),
          Nil)
        // A round records just after its reading returns: collect until it has.
        def collectedOnce(name: String) = ZIO
          .succeed(reader.collectAllMetrics().asScala)
          .repeatUntil(metrics => metric(metrics, name).isDefined)
        ZIO.scoped:
          for
            rounds <- Queue.unbounded[Reading]
            _      <- rounds.offerAll(List(first, second))
            _      <- Polled.every(meter, 1.minute, "test")(rounds.take)
            before <- collectedOnce("x.count")
            _      <- TestClock.adjust(1.minute)
            after  <- collectedOnce("x.size")
          yield assertTrue(
            metric(before, "x.count").exists(
              _.getDoubleSumData.getPoints.asScala.head.getValue == 5),
            metric(before, "x.size").isEmpty,
            metric(after, "x.count").exists(
              _.getDoubleSumData.getPoints.asScala.head.getValue == 8),
            metric(after, "x.size").exists(
              _.getDoubleGaugeData.getPoints.asScala.head.getValue == 64)
          )
    )
end DependencyMetricsSpec
