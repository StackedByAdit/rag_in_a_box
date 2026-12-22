package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import com.dimafeng.testcontainers.GenericContainer
import org.http4s._
import org.http4s.circe.CirceEntityCodec._
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.headers.Connection
import org.http4s.server.Server
import org.llm4s.ragbox.Main
import org.llm4s.ragbox.config.{AppConfig, DatabaseConfig}
import org.llm4s.ragbox.ingestion.{DatabaseSourceConfig, IngestionConfig}
import org.llm4s.ragbox.model.{IngestResponse, IngestionStatusResponse}
import org.llm4s.ragbox.testkit.PgVectorFixture
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import java.sql.{Connection => SqlConnection}
import scala.concurrent.duration._
import scala.util.Using

/**
 * The order the server starts and stops in, through `Main.server` itself on a free port. The
 * ingestion source's query waits for an advisory lock the test holds, so a run lasts exactly as
 * long as the test wants.
 */
class ServerLifecycleSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  /** The test's own session: holds the lock runs wait for, and watches the server's connections. */
  private final class Gate(conn: SqlConnection) {
    private def execute(sql: String): IO[Unit] =
      IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void

    private def count(where: String): IO[Int] = IO.blocking(Using.resource(conn.createStatement()) { st =>
      val rs = st.executeQuery(
        s"SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid() AND $where"
      )
      rs.next()
      rs.getInt(1)
    })

    val close: IO[Unit] = execute("SELECT pg_advisory_lock(42)")
    val open: IO[Unit] = execute("SELECT pg_advisory_unlock(42)")

    val awaitRun: IO[Unit] = eventually(count("application_name = 'gated-source' AND wait_event = 'advisory'"))(_ == 1).void

    /** Connections other than an ingestion run's: the application's pool. */
    val pooled: IO[Int] = count("application_name NOT IN ('gated-source', 'ragbox-ingestion-lock')")
  }

  private def eventually[A](io: IO[A])(done: A => Boolean): IO[A] =
    (io <* IO.sleep(20.millis)).iterateUntil(done).timeout(30.seconds)

  private def withGate[A](pg: GenericContainer)(test: (DatabaseConfig, Gate) => IO[A]): A = {
    val db = freshDatabase(pg)
    // Not a plain timeout: that would wait for a run blocked at the gate to be cancelled
    connect(db).map(new Gate(_)).use(gate => gate.close *> test(db, gate).timeoutAndForget(60.seconds)).unsafeRunSync()
  }

  private def config(db: DatabaseConfig, ingestion: IngestionConfig): AppConfig = {
    val base = testConfig(db)
    base.copy(server = base.server.copy(port = 0), ingestion = ingestion)
  }

  private def gatedIngestion(db: DatabaseConfig): IngestionConfig = IngestionConfig(
    enabled = true,
    sources = Seq(DatabaseSourceConfig(
      name = "gated",
      url = s"${db.connectionString}?ApplicationName=gated-source",
      user = db.effectiveUser,
      password = db.effectivePassword.reveal,
      query = "SELECT 'a' AS id, 'text' AS content FROM pg_advisory_lock(42)"
    ))
  )

  /** One request on its own connection: an idle one would hold up the server's shutdown. */
  private def call[A](server: Server, method: Method, path: String)(using EntityDecoder[IO, A]): IO[A] =
    EmberClientBuilder.default[IO].build.use(_.expect[A](
      Request[IO](method, server.baseUri.withPath(Uri.Path.unsafeFromString(path)))
        .putHeaders(Connection.close, Header.Raw(ci"X-API-Key", "test-api-key"))
    ))

  private def status(server: Server): IO[IngestionStatusResponse] =
    call[IngestionStatusResponse](server, Method.GET, "/api/v1/ingest/status")

  /** Until connections are refused. One made just as the port closes can get no answer: try again then. */
  private def awaitClosed(server: Server): IO[Unit] =
    eventually(call[String](server, Method.GET, "/health/live").attempt.timeoutTo(2.seconds, IO.pure(Right("no answer"))))(_.isLeft).void

  "Startup ingestion" should "not hold up the server or the schedule, whose runs are skipped meanwhile" in withContainers { pg =>
    val (during, later, done) = withGate(pg) { (db, gate) =>
      Main.server(config(db, gatedIngestion(db).copy(runOnStartup = true, schedule = Some("1s"))))
        .use { server =>
          for {
            _ <- gate.awaitRun
            during <- eventually(status(server))(_.nextScheduledRun.isDefined)
            // The slot came and went, and the schedule goes on
            later <- eventually(status(server))(_.nextScheduledRun != during.nextScheduledRun)
            _ <- gate.open
            done <- eventually(status(server))(_.lastRun.isDefined)
          } yield (during, later, done)
        }
    }
    during.running shouldBe true
    later.running shouldBe true
    later.lastRun shouldBe None
    done.lastResults.map(r => (r.sourceName, r.error)) shouldBe Seq(("gated", None))
  }

  it should "leave the server running when it fails" in withContainers { pg =>
    val db = freshDatabase(pg)
    val broken = gatedIngestion(db).copy(runOnStartup = true, sources = gatedIngestion(db).sources.map {
      case s: DatabaseSourceConfig => s.copy(query = "SELECT broken")
      case other => other
    })
    val done = Main.server(config(db, broken)).use(server => eventually(status(server))(_.lastRun.isDefined)).unsafeRunSync()
    done.lastResults.flatMap(_.error).mkString should include("broken")
  }

  "Stopping the server" should "answer the request in progress, then close the pool" in withContainers { pg =>
    val (response, pooledAfter) = withGate(pg) { (db, gate) =>
      Main.server(config(db, gatedIngestion(db))).allocated.flatMap { case (server, stop) =>
        for {
          request <- call[Seq[IngestResponse]](server, Method.POST, "/api/v1/ingest/run").start
          _ <- gate.awaitRun
          stopping <- stop.start
          _ <- awaitClosed(server)
          _ <- gate.open
          response <- request.joinWithNever
          // Nothing is left to wait for
          _ <- stopping.joinWithNever.timeout(4.seconds)
          pooledAfter <- eventually(gate.pooled)(_ == 0)
        } yield (response, pooledAfter)
      }
    }
    response.map(r => (r.sourceName, r.error)) shouldBe Seq(("gated", None))
    pooledAfter shouldBe 0
  }

  it should "end a scheduled ingestion run before closing the pool" in withContainers { pg =>
    val (during, after) = withGate(pg)((db, gate) => poolWhileStopping(config(db, gatedIngestion(db).copy(schedule = Some("1s"))), gate))
    during should be > 0
    after shouldBe 0
  }

  it should "end the startup ingestion before closing the pool" in withContainers { pg =>
    val (during, after) = withGate(pg)((db, gate) => poolWhileStopping(config(db, gatedIngestion(db).copy(runOnStartup = true)), gate))
    during should be > 0
    after shouldBe 0
  }

  /** Stop the server during an ingestion run: the pool's connections while the run is ending, and at the end. */
  private def poolWhileStopping(config: AppConfig, gate: Gate): IO[(Int, Int)] =
    Main.server(config).allocated.flatMap { case (server, stop) =>
      for {
        _ <- gate.awaitRun
        stopping <- stop.start
        _ <- awaitClosed(server)
        // The run cannot end yet; long enough for a pool that does not wait for it to close
        _ <- IO.sleep(500.millis)
        during <- gate.pooled
        _ <- gate.open
        _ <- stopping.joinWithNever.timeout(20.seconds)
        // PostgreSQL ends a closed connection's session a moment later
        after <- eventually(gate.pooled)(_ == 0)
      } yield (during, after)
    }
}
