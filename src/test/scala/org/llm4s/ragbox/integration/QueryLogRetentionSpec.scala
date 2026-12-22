package org.llm4s.ragbox.integration

import cats.effect.{IO, Ref}
import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.config.{DatabaseConfig, QueryLogConfig}
import org.llm4s.ragbox.registry.QueryLogRegistry
import org.llm4s.ragbox.testkit.{LogCapture, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.log4cats.slf4j.Slf4jLogger

import scala.concurrent.duration._
import scala.util.Using

/** Deleting old query log entries (issue #86). */
class QueryLogRetentionSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private def run[A](io: IO[A]): A = io.timeout(60.seconds).unsafeRunSync()

  private def execute(db: DatabaseConfig, sql: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql))).void)

  private def strings(db: DatabaseConfig, sql: String): IO[List[String]] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { s =>
      val rs = s.executeQuery(sql)
      Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
    }))

  private def questions(db: DatabaseConfig): IO[List[String]] =
    strings(db, "SELECT query_text FROM query_logs ORDER BY query_text")

  /** `count` entries `days` old. */
  private def insert(db: DatabaseConfig, text: String, days: Int, count: Int = 1, experiment: Option[String] = None): IO[Unit] =
    execute(db,
      s"""INSERT INTO query_logs (query_text, total_latency_ms, created_at, experiment_id)
         |SELECT '$text', 1, NOW() - INTERVAL '$days days', ${experiment.fold("NULL")(e => s"'$e'")}
         |FROM generate_series(1, $count)""".stripMargin)

  "QueryLogRegistry.deleteOlderThan" should "delete only older entries, over several batches" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (deleted, again, left) = run(pool(db).use { ds =>
      for {
        logs <- QueryLogRegistry(ds)
        _ <- insert(db, "old", 31, count = 25)
        _ <- insert(db, "recent", 29)
        deleted <- logs.deleteOlderThan(30, batchSize = 10)
        again <- logs.deleteOlderThan(30, batchSize = 10)
        left <- questions(db)
      } yield (deleted, again, left)
    })
    deleted shouldBe 25
    again shouldBe 0
    left shouldBe List("recent")
  }

  it should "delete each entry once when several replicas run it together" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (deleted, left) = run(pool(db).use { ds =>
      for {
        logs <- QueryLogRegistry(ds)
        _ <- insert(db, "old", 31, count = 2000)
        deleted <- List.fill(4)(logs.deleteOlderThan(30, batchSize = 50)).parSequence
        left <- questions(db)
      } yield (deleted, left)
    })
    deleted.sum shouldBe 2000
    left shouldBe empty
  }

  it should "keep an experiment's entries until it has been over for the retention age" in withContainers { pg =>
    val db = freshDatabase(pg)
    val left = run(pool(db).use { ds =>
      for {
        logs <- QueryLogRegistry(ds)
        _ <- execute(db,
          """INSERT INTO experiments (id, name, status, baseline_config, variant_config, ended_at) VALUES
            |('running', 'r', 'running', '{}', '{}', NULL),
            |('ended', 'e', 'completed', '{}', '{}', NOW() - INTERVAL '1 day'),
            |('long-over', 'l', 'archived', '{}', '{}', NOW() - INTERVAL '31 days'),
            |('draft', 'd', 'draft', '{}', '{}', NULL)""".stripMargin)
        _ <- List("running", "ended", "long-over", "draft", "free-form").traverse_(e => insert(db, e, 40, experiment = Some(e)))
        _ <- logs.deleteOlderThan(30)
        left <- questions(db)
      } yield left
    })
    left shouldBe List("ended", "running")
  }

  it should "clear chat messages' links to deleted entries, and keep the messages" in withContainers { pg =>
    val db = freshDatabase(pg)
    val messages = run(pool(db).use { ds =>
      for {
        logs <- QueryLogRegistry(ds)
        _ <- insert(db, "old", 31)
        _ <- insert(db, "recent", 1)
        _ <- execute(db, "INSERT INTO chat_sessions (id) VALUES ('s')")
        _ <- execute(db,
          """INSERT INTO chat_messages (id, session_id, role, content, query_log_id, message_index)
            |SELECT query_text, 's', 'assistant', 'answer', id::text, ROW_NUMBER() OVER () FROM query_logs""".stripMargin)
        _ <- logs.deleteOlderThan(30)
        messages <- strings(db, "SELECT id || ':' || (query_log_id IS NOT NULL) FROM chat_messages ORDER BY id")
      } yield messages
    })
    messages shouldBe List("old:false", "recent:true")
  }

  "The server" should "delete old entries soon after it starts, only when a retention age is set" in withContainers { pg =>
    def leftAfterStart(retentionDays: Option[Int]): List[String] = {
      val db = freshDatabase(pg)
      run((for {
        ds <- pool(db)
        rag <- permissionService(db)
        app <- RagboxApp.resource(testConfig(db).copy(queryLog = QueryLogConfig(retentionDays)), ds, rag)
        supervisor <- Supervisor[IO]
      } yield (app, supervisor)).use { case (app, supervisor) =>
        for {
          _ <- insert(db, "ancient", 4000)
          _ <- insert(db, "recent", 1)
          _ <- app.startBackgroundTasks(supervisor)
          _ <- IO.sleep(100.millis).whileM_(questions(db).map(_.contains("ancient"))).timeoutTo(3.seconds, IO.unit)
          left <- questions(db)
        } yield left
      })
    }
    leftAfterStart(Some(30)) shouldBe List("recent")
    leftAfterStart(None) shouldBe List("ancient", "recent")
  }

  "The daily deletion" should "carry on the next day after a failure, and log only failures and deletions" in {
    // The class of its own logger: no other test logs there
    val (runs, messages) = LogCapture.of(classOf[QueryLogRetentionSpec]).use { captured =>
      TestControl.executeEmbed(for {
        logger <- Slf4jLogger.fromClass[IO](classOf[QueryLogRetentionSpec])
        runs <- Ref.of[IO, List[FiniteDuration]](Nil)
        delete = IO.realTime.flatMap(now => runs.updateAndGet(_ :+ now)).flatMap(_.size match {
          case 1 => IO.raiseError(new RuntimeException("database down"))
          case 2 => IO.pure(7)
          case _ => IO.pure(0)
        })
        fiber <- RagboxApp.deleteDaily(delete, 30, logger).start
        _ <- IO.sleep(2.days + 1.hour)
        _ <- fiber.cancel
        ran <- runs.get
      } yield ran).product(captured.messages)
    }.unsafeRunSync()
    runs shouldBe List(0.days, 1.day, 2.days)
    messages shouldBe List(
      "Deleting old query log entries failed; trying again in a day",
      "Deleted 7 query log entries older than 30 day(s)"
    )
  }
}
