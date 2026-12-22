package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.llm4s.rag.permissions.{CollectionConfig, CollectionPath}
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.config.{DatabaseConfig, RuntimeConfigManager, RuntimeSettings}
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.routes.{Access, CollectionConfigRoutes}
import org.llm4s.ragbox.service.RAGService
import org.llm4s.ragbox.testkit.{FakeLLM, LiveService, PgVectorFixture}
import org.llm4s.ragbox.testkit.TestAuth.asAdmin
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.util.Using

/**
 * Runtime settings and per-collection chunking take effect without a restart, and runtime
 * settings survive one (issue #19). Against a real pgvector database, with the fake embedder and LLM.
 */
class RuntimeConfigIntegrationSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

  /** A document long enough to make several chunks at the test chunk size (500). */
  private val longDocument: String =
    (1 to 40).map(i => s"Sentence number $i describes subject $i with a little detail.").mkString(" ")

  private def ingestAnimals(service: RAGService): IO[Unit] =
    Seq("zebra", "penguin", "lion", "otter", "eagle", "shark").foldLeft(IO.unit) { (acc, animal) =>
      acc *> service.ingestDocument(s"The $animal is an animal that lives in the wild.", animal, Map.empty).void
    }

  /** The configured prompt; llm4s appends its rule that text in `<context>` tags is data. */
  private def systemPromptOfLastAnswer(llm: FakeLLM): String =
    FakeLLM.configuredSystemPrompt(llm.requests.last._1)

  "A runtime topK change" should "apply to the next query, without a restart" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val (before, after, searched) = run(liveService(db, permissions = false, llm = Some(llm)).use { live =>
      for {
        _ <- ingestAnimals(live.service)
        before <- live.service.queryWithAnswer("animal wild", topK = None)
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(topK = Some(2)))
        after <- live.service.queryWithAnswer("animal wild", topK = None)
        searched <- live.service.search("animal wild", topK = None)
      } yield (before, after, searched)
    })
    before.contexts should have size 5 // the configuration file's topK
    after.contexts should have size 2
    searched.results should have size 2
  }

  it should "still yield to a topK passed with the call" in withContainers { pg =>
    val db = freshDatabase(pg)
    val results = run(liveService(db, permissions = false).use { live =>
      ingestAnimals(live.service) *>
        live.runtime.update(RuntimeConfigUpdateRequest(topK = Some(2))) *>
        live.service.search("animal wild", topK = Some(4))
    })
    results.results should have size 4
  }

  "A runtime system prompt change" should "be the system prompt of the next /query answer" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val (first, second) = run(liveService(db, permissions = false, llm = Some(llm)).use { live =>
      for {
        _ <- ingestAnimals(live.service)
        _ <- live.service.queryWithAnswer("zebra", topK = Some(1))
        first = systemPromptOfLastAnswer(llm)
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(systemPrompt = Some("Answer like a pirate.")))
        _ <- live.service.queryWithAnswer("zebra", topK = Some(1))
      } yield (first, systemPromptOfLastAnswer(llm))
    })
    first shouldBe "You are a helpful assistant."
    second shouldBe "Answer like a pirate."
  }

  it should "apply in permission mode too" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val prompt = run(liveService(db, permissions = true, llm = Some(llm)).use { live =>
      for {
        _ <- live.service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have stripes.")
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(systemPrompt = Some("Be brief.")))
        _ <- live.service.queryWithPermissionsAndAnswer(
          "zebras", org.llm4s.rag.permissions.UserAuthorization.Anonymous, "*", topK = Some(1)
        )
      } yield systemPromptOfLastAnswer(llm)
    })
    prompt shouldBe "Be brief."
  }

  "A runtime temperature and system prompt change" should "apply to the next chat answer" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    run(liveService(db, permissions = false, llm = Some(llm)).use { live =>
      for {
        _ <- ingestAnimals(live.service)
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(llmTemperature = Some(0.2), systemPrompt = Some("Chat prompt.")))
        _ <- live.service.chatAnswer("zebra?", Seq.empty, permissions = None, topK = Some(1))
      } yield ()
    })
    val (conversation, options) = llm.requests.last
    options.temperature shouldBe Some(0.2)
    FakeLLM.configuredSystemPrompt(conversation) shouldBe "Chat prompt."
  }

  "Runtime settings" should "survive a restart, and follow the configuration file again once set back to it" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(liveService(db, permissions = false).use { live =>
      live.runtime.update(RuntimeConfigUpdateRequest(topK = Some(3), systemPrompt = Some("Persisted."), chunkSize = Some(800)))
    })

    val (restored, lastModified, searched) = run(liveService(db, permissions = false).use { live =>
      for {
        current <- live.runtime.get
        _ <- ingestAnimals(live.service)
        searched <- live.service.search("animal wild", topK = None)
      } yield (current.config, current.lastModified, searched)
    })
    (restored.topK, restored.systemPrompt, restored.chunkSize) shouldBe (3, "Persisted.", 800)
    lastModified shouldBe defined
    searched.results should have size 3

    // Back to the configuration file's value: no stored row, so a file change would apply again
    run(liveService(db, permissions = false).use(_.runtime.update(RuntimeConfigUpdateRequest(topK = Some(5)))))
    val storedFields = run(connect(db).use { conn =>
      IO.blocking(Using.resource(conn.createStatement()) { stmt =>
        val rs = stmt.executeQuery("SELECT field FROM runtime_config ORDER BY field")
        Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toList
      })
    })
    storedFields shouldBe List("chunkSize", "systemPrompt")
  }

  it should "ignore a stored value that is no longer valid" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(liveService(db, permissions = false).use(_.runtime.update(RuntimeConfigUpdateRequest(rrfK = Some(10)))))
    run(connect(db).use { conn =>
      IO.blocking(Using.resource(conn.createStatement())(_.execute("UPDATE runtime_config SET value = 'lots' WHERE field = 'rrfK'")))
    })
    val restored = run(liveService(db, permissions = false).use(_.runtime.get))
    restored.config.rrfK shouldBe 60
  }

  "An update response" should "report every query setting as effective immediately, in permission mode too" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (plain, permission) = run(
      liveService(db, permissions = false).use(_.runtime.update(RuntimeConfigUpdateRequest(llmTemperature = Some(0.1), rrfK = Some(10))))
        .flatMap(p => liveService(freshDatabase(pg), permissions = true).use(_.runtime.update(RuntimeConfigUpdateRequest(rrfK = Some(10)))).map(p -> _))
    )
    (plain.changes ++ permission.changes).map(_.field).sorted shouldBe Seq("llmTemperature", "rrfK", "rrfK")
    (plain.changes ++ permission.changes).foreach { change =>
      change.effectiveImmediately shouldBe true
      change.note shouldBe None
    }
  }

  // ============================================================
  // Several servers on one database
  // ============================================================

  /** Two servers over `db`, neither checking for the other's changes unless the test does. */
  private def twoServers(db: DatabaseConfig, llm: Option[FakeLLM] = None): Resource[IO, (LiveService, LiveService)] =
    (liveService(db, permissions = false), liveService(db, permissions = false, llm = llm)).tupled

  private def sql(db: DatabaseConfig)(statement: String): IO[Unit] =
    connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(statement))).void)

  private def eventually(condition: IO[Boolean]): IO[Unit] =
    condition.flatMap(IO.unlessA(_)(IO.sleep(20.millis) *> eventually(condition)))

  "A running server" should "pick up settings changed through another one, without a restart" in withContainers { pg =>
    val db = freshDatabase(pg)
    val results = run((for {
      (a, b) <- twoServers(db)
      ds <- pool(db)
      _ <- RagboxApp.resource(testConfig(db), ds, b.service, runtimeConfigManager = Some(b.runtime))
    } yield (a, b)).use { case (a, b) =>
      for {
        _ <- ingestAnimals(b.service)
        _ <- a.runtime.update(RuntimeConfigUpdateRequest(topK = Some(2)))
        // The one test that waits for the real interval: that the application checks at all
        _ <- eventually(IO(b.runtime.current.topK == 2)).timeout(30.seconds)
        results <- b.service.search("animal wild", topK = None)
      } yield results.results
    })
    results should have size 2
  }

  "Settings read from the database" should "be what queries, answers and ingests then use" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val (answer, prompt, fusion, before, after, resetTo) = run(twoServers(db, Some(llm)).use { case (a, b) =>
      for {
        _ <- ingestAnimals(b.service)
        _ <- b.service.queryWithAnswer("animal wild", topK = None)
        _ <- b.service.ingestDocument(longDocument, "before", Map.empty)
        _ <- a.runtime.update(RuntimeConfigUpdateRequest(
          topK = Some(3), systemPrompt = Some("Answer like a pirate."), fusionStrategy = Some("vector_only"), chunkSize = Some(1500)
        ))
        _ <- b.runtime.refresh
        answer <- b.service.queryWithAnswer("animal wild", topK = None)
        _ <- b.service.ingestDocument(longDocument, "after", Map.empty)
        before <- chunkCount(b.service, "before")
        after <- chunkCount(b.service, "after")
        fusion = b.runtime.current.fusionStrategy
        // Set back to the configuration file's value, which removes the stored row
        _ <- a.runtime.update(RuntimeConfigUpdateRequest(topK = Some(5)))
        _ <- b.runtime.refresh
      } yield (answer, systemPromptOfLastAnswer(llm), fusion, before, after, b.runtime.current.topK)
    })
    answer.contexts should have size 3
    prompt shouldBe "Answer like a pirate."
    fusion shouldBe "vector_only"
    after should be < before
    resetTo shouldBe 5
  }

  it should "let a query in flight finish with the pipeline it started on" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val started, release = new java.util.concurrent.CountDownLatch(1)
    run(twoServers(db, Some(llm)).use { case (a, b) =>
      for {
        _ <- ingestAnimals(b.service)
        _ <- IO { llm.beforeAnswer = () => { started.countDown(); release.await() } }
        inFlight <- b.service.queryWithAnswer("zebra", topK = Some(1)).start
        _ <- IO.interruptible(started.await())
        _ <- IO { llm.beforeAnswer = () => () }
        _ <- (for {
          _ <- a.runtime.update(RuntimeConfigUpdateRequest(systemPrompt = Some("New prompt.")))
          _ <- b.runtime.refresh
          _ <- b.service.queryWithAnswer("zebra", topK = Some(1)) // retires the pipeline in use
        } yield ()).guarantee(IO(release.countDown()))
        first <- inFlight.joinWithNever
      } yield {
        first.answer shouldBe FakeLLM.Answer
        llm.requests.map(r => FakeLLM.configuredSystemPrompt(r._1)) shouldBe Seq("You are a helpful assistant.", "New prompt.")
      }
    })
  }

  it should "not be applied again while nothing changes" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(twoServers(db).use { case (a, b) =>
      for {
        _ <- a.runtime.update(RuntimeConfigUpdateRequest(topK = Some(3)))
        _ <- b.runtime.refresh
        (ownBefore, before) = (a.runtime.current, b.runtime.current)
        _ <- a.runtime.refresh *> b.runtime.refresh
      } yield {
        before.topK shouldBe 3
        a.runtime.current should be theSameInstanceAs ownBefore
        b.runtime.current should be theSameInstanceAs before
      }
    })
  }

  it should "skip unknown and invalid ones, using the configuration file's" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(twoServers(db).use { case (_, b) =>
      for {
        // As a newer version might store them. The size is over this version's limit, so the overlap no longer fits
        _ <- sql(db)("""INSERT INTO runtime_config (field, value) VALUES
          ('topK', '7'), ('rrfK', 'lots'), ('fusionStrategy', 'telepathy'), ('newSetting', 'x'),
          ('chunkSize', '20000'), ('chunkOverlap', '5000')""")
        _ <- b.runtime.refresh
        loaded = b.runtime.current
        _ <- b.service.ingestDocument(longDocument, "doc", Map.empty)
        found <- b.service.search("subject", topK = None)
        // A change here leaves the rows this version does not understand alone
        _ <- b.runtime.update(RuntimeConfigUpdateRequest(topK = Some(8)))
        kept <- connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
          val rs = stmt.executeQuery("SELECT value FROM runtime_config ORDER BY field")
          Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toSet
        }))
      } yield {
        loaded shouldBe RuntimeSettings.initial(testConfig(db)).copy(topK = 7)
        found.results should not be empty
        kept shouldBe Set("8", "lots", "telepathy", "x", "20000", "5000")
      }
    })
  }

  "Changes through two servers" should "all be kept, and leave both with the same settings" in withContainers { pg =>
    val db = freshDatabase(pg)
    val updates = List(
      RuntimeConfigUpdateRequest(topK = Some(17)),
      RuntimeConfigUpdateRequest(fusionStrategy = Some("weighted")),
      RuntimeConfigUpdateRequest(rrfK = Some(42)),
      RuntimeConfigUpdateRequest(systemPrompt = Some("Be terse.")),
      RuntimeConfigUpdateRequest(llmTemperature = Some(0.25)),
      RuntimeConfigUpdateRequest(chunkSize = Some(1234))
    ) ++ (1 to 6).map(k => RuntimeConfigUpdateRequest(chunkOverlap = Some(k)))
    run(twoServers(db).use { case (a, b) =>
      for {
        _ <- updates.zipWithIndex.parTraverse_ { case (u, i) => (if (i % 2 == 0) a else b).runtime.update(u) }
        _ <- a.runtime.refresh *> b.runtime.refresh
      } yield {
        val c = a.runtime.current
        c shouldBe b.runtime.current
        (c.topK, c.fusionStrategy, c.rrfK, c.systemPrompt, c.llmTemperature, c.chunkSize) shouldBe
          (17, "weighted", 42, "Be terse.", 0.25, 1234)
      }
    })
  }

  it should "be applied and validated over the stored settings, not the ones last read" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(twoServers(db).use { case (a, b) =>
      for {
        _ <- a.runtime.update(RuntimeConfigUpdateRequest(topK = Some(42), chunkSize = Some(200), chunkOverlap = Some(20)))
        // b still has topK 5: asking for 5 is a change all the same
        reset <- b.runtime.update(RuntimeConfigUpdateRequest(topK = Some(5)))
        // Fits b's old chunk size (500), not the stored one
        invalid <- b.runtime.update(RuntimeConfigUpdateRequest(chunkOverlap = Some(300))).attempt
        _ <- a.runtime.refresh
      } yield {
        reset.changes.map(c => c.oldValue -> c.newValue) shouldBe Seq("42" -> "5")
        reset.current.chunkSize shouldBe 200
        invalid.left.toOption.get shouldBe an[RuntimeConfigManager.InvalidSettings]
        a.runtime.current shouldBe b.runtime.current
        (a.runtime.current.topK, a.runtime.current.chunkOverlap) shouldBe (5, 20)
      }
    })
  }

  "A database failure during a check" should "keep the current settings and not stop later checks" in withContainers { pg =>
    val db = freshDatabase(pg)
    run(twoServers(db).use { case (a, b) =>
      b.runtime.refreshPeriodically(10.millis).surround {
        for {
          _ <- a.runtime.update(RuntimeConfigUpdateRequest(topK = Some(3)))
          _ <- eventually(IO(b.runtime.current.topK == 3))
          _ <- sql(db)("ALTER TABLE runtime_config RENAME TO unavailable")
          failed <- b.runtime.refresh.attempt
          _ <- IO.sleep(100.millis) // several failed checks
          during = b.runtime.current.topK
          _ <- sql(db)("ALTER TABLE unavailable RENAME TO runtime_config")
          _ <- a.runtime.update(RuntimeConfigUpdateRequest(topK = Some(4)))
          _ <- eventually(IO(b.runtime.current.topK == 4))
        } yield {
          failed.isLeft shouldBe true
          during shouldBe 3
        }
      }
    })
  }

  // ============================================================
  // Per-collection chunking
  // ============================================================

  private def chunkCount(service: RAGService, documentId: String): IO[Int] =
    service.getDocumentChunks(documentId).map(_.map(_.chunkCount).getOrElse(0))

  "A collection's chunking config" should "change the chunks of documents ingested into it" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (inSmall, inPlain) = run(liveService(db, permissions = false).use { live =>
      for {
        _ <- live.collectionConfigs.put(CollectionChunkingConfig("small", targetSize = Some(150), maxSize = Some(200), overlap = Some(0)))
        _ <- live.service.ingestDocument(longDocument, "in-small", Map("collection" -> "small"))
        _ <- live.service.ingestDocument(longDocument, "in-plain", Map("collection" -> "plain"))
        small <- chunkCount(live.service, "in-small")
        plain <- chunkCount(live.service, "in-plain")
      } yield (small, plain)
    })
    inPlain should be > 1
    inSmall should be > inPlain * 2
  }

  it should "apply in permission mode, and through the runtime chunk size elsewhere" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (inSmall, inDefault, afterRuntimeChange) = run(liveService(db, permissions = true).use { live =>
      for {
        _ <- live.collectionConfigs.put(CollectionChunkingConfig("small", targetSize = Some(150), maxSize = Some(200), overlap = Some(0)))
        _ <- IO.blocking(live.service.collections.get.create(CollectionConfig(CollectionPath.unsafe("small"))))
        _ <- live.service.ingestWithPermissions("small", "in-small", longDocument)
        _ <- live.service.ingestWithPermissions(RAGService.DefaultCollection, "in-default", longDocument)
        small <- chunkCount(live.service, "in-small")
        default <- chunkCount(live.service, "in-default")
        _ <- live.runtime.update(RuntimeConfigUpdateRequest(chunkSize = Some(1500)))
        _ <- live.service.ingestWithPermissions(RAGService.DefaultCollection, "after", longDocument)
        after <- chunkCount(live.service, "after")
      } yield (small, default, after)
    })
    inSmall should be > inDefault * 2
    afterRuntimeChange should be < inDefault
  }

  it should "match file-type overrides case-insensitively, saved through the API as '.MD'" in withContainers { pg =>
    val db = freshDatabase(pg)
    val markdown = "# Zebras\n\nZebras have stripes.\n\n## Habitat\n\nZebras live in Africa.\n"
    val (status, stored, effective, headings) = run(liveService(db, permissions = false).use { live =>
      val routes = CollectionConfigRoutes.routes(live.collectionConfigs, live.service.getDocumentRegistry, live.runtime, Access.of(live.service, _)).asAdmin.orNotFound
      val body = CollectionConfigUpdateRequest(strategy = Some("simple"), fileTypeStrategies = Some(Map(".MD" -> "markdown")))
      for {
        response <- routes.run(Request[IO](Method.PUT, uri"/api/v1/collections/docs/config").withEntity(body.asJson))
        stored <- live.collectionConfigs.get("docs")
        effective <- live.service.effectiveChunking(Some("docs"), Some("Guide.MD"))
        _ <- live.service.ingestDocument(markdown, "guide", Map("collection" -> "docs", "filename" -> "Guide.MD"))
        chunks <- live.service.getDocumentChunks("guide")
      } yield (response.status, stored, effective, chunks.toSeq.flatMap(_.chunks).flatMap(_.chunkMetadata.headings))
    })
    status shouldBe Status.Ok
    stored.map(_.fileTypeStrategies) shouldBe Some(Map(".md" -> "markdown"))
    (effective.strategy, effective.source) shouldBe ("markdown", "file-type")
    headings should contain("Zebras")
  }

  "Saving a collection config" should "validate it against the effective values" in withContainers { pg =>
    val db = freshDatabase(pg)
    val responses = run(liveService(db, permissions = false).use { live =>
      val routes = CollectionConfigRoutes.routes(live.collectionConfigs, live.service.getDocumentRegistry, live.runtime, Access.of(live.service, _)).asAdmin.orNotFound
      def put(body: CollectionConfigUpdateRequest): IO[(Status, String)] =
        routes.run(Request[IO](Method.PUT, uri"/api/v1/collections/c/config").withEntity(body.asJson))
          .flatMap(r => r.as[Json].map(j => r.status -> j.hcursor.get[String]("details").getOrElse("")))
      for {
        // maxSize below the runtime chunk size (500)
        maxBelowTarget <- put(CollectionConfigUpdateRequest(maxSize = Some(300)))
        // overlap not below a target size set to less than the runtime overlap... and the default 1000 the old check assumed
        overlapTooBig <- put(CollectionConfigUpdateRequest(overlap = Some(600)))
        conflicting <- put(CollectionConfigUpdateRequest(fileTypeStrategies = Some(Map(".md" -> "markdown", ".MD" -> "simple"))))
        fine <- put(CollectionConfigUpdateRequest(targetSize = Some(200), maxSize = Some(300), overlap = Some(20)))
      } yield (maxBelowTarget, overlapTooBig, conflicting, fine)
    })
    val (maxBelowTarget, overlapTooBig, conflicting, fine) = responses
    maxBelowTarget._1 shouldBe Status.BadRequest
    maxBelowTarget._2 should include("maxSize (300) must be at least targetSize (500)")
    overlapTooBig._1 shouldBe Status.BadRequest
    overlapTooBig._2 should include("overlap (600) must be less than targetSize (500)")
    conflicting._1 shouldBe Status.BadRequest
    fine._1 shouldBe Status.Ok
  }
}
