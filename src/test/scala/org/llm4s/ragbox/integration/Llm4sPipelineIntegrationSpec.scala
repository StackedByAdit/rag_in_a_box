package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import org.llm4s.llmconnect.model.{AssistantMessage, SystemMessage, UserMessage}
import org.llm4s.rag.RAGQueryOptions
import org.llm4s.ragbox.config.{AppConfig, DatabaseConfig}
import org.llm4s.ragbox.model.{QueryMetrics, QueryResponse}
import org.llm4s.ragbox.registry.{QueryLogRegistry, QueryLogging}
import org.llm4s.ragbox.service.AnswerEvent
import org.llm4s.ragbox.service.Llm4sPipeline.ChatTurn
import org.llm4s.ragbox.service.SuggestionService
import org.llm4s.ragbox.service.RAGService
import org.llm4s.ragbox.testkit.{FakeEmbeddings, FakeLLM, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._
import scala.util.Using

/**
 * The llm4s pipeline as ragbox wires it, against a real pgvector database (issue #21): one
 * chunking for index and chunk store, PostgreSQL keyword search, tracing-based query metrics,
 * chat history, reranking and query rewriting through the answer LLM.
 */
class Llm4sPipelineIntegrationSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private def run[A](io: IO[A]): A = io.timeout(120.seconds).unsafeRunSync()

  /** A document long enough to make several chunks at the test chunk size (500). */
  private val longDocument: String =
    (1 to 40).map(i => s"Sentence number $i describes subject $i with a little detail.").mkString(" ")

  private def keywordOnly(c: AppConfig): AppConfig =
    c.copy(rag = c.rag.copy(search = c.rag.search.copy(fusionStrategy = "keyword_only")))

  /** (id, content) of the vectors llm4s stored whose id starts with `prefix`, in chunk order. */
  private def indexedChunks(db: DatabaseConfig, prefix: String): Seq[(String, String)] =
    run(connect(db).use { conn =>
      IO.blocking {
        Using.resource(conn.prepareStatement(
          s"SELECT id, content FROM ${db.tableName} WHERE id LIKE ? ORDER BY (metadata->>'chunkIndex')::int"
        )) { stmt =>
          stmt.setString(1, prefix + "%")
          val rs = stmt.executeQuery()
          Iterator.continually(rs).takeWhile(_.next()).map(r => r.getString("id") -> r.getString("content")).toList
        }
      }
    })

  "Ingesting a document" should "keep exactly the indexed chunks in the chunk store, under llm4s's ids" in withContainers { pg =>
    val db = freshDatabase(pg)
    val chunks = run(plainService(db).use { service =>
      service.ingestDocument(longDocument, "doc-a", Map("filename" -> "a.txt")) *> service.getDocumentChunks("doc-a")
    }).getOrElse(fail("no chunks stored")).chunks

    val indexed = indexedChunks(db, "doc-a-chunk-")
    chunks.size should be > 1
    chunks.map(c => c.id -> c.content) shouldBe indexed
    chunks.map(_.id) shouldBe chunks.indices.map(i => s"doc-a-chunk-$i")
    // No collection is recorded as no collection (NULL), not ""
    chunks.foreach(_.metadata.get("collection") shouldBe None)
  }

  it should "write the chunk store in permission mode too, under the collection-qualified ids" in withContainers { pg =>
    val db = freshDatabase(pg)
    val chunks = run(permissionService(db).use { service =>
      service.ingestWithPermissions(RAGService.DefaultCollection, "doc-p", longDocument) *>
        service.getDocumentChunks("doc-p").map(_.map(_.chunks).getOrElse(Nil))
    })

    val indexed = indexedChunks(db, "coll-")
    chunks.size should be > 1
    chunks.map(c => c.id -> c.content) shouldBe indexed
    chunks.head.id should fullyMatch regex "coll-\\d+-doc-p-chunk-0"
    // Default-collection chunks are stored with a NULL collection, which the default-collection
    // statistics count
    val nullCollection = run(connect(db).use { conn =>
      IO.blocking(Using.resource(conn.createStatement()) { stmt =>
        val rs = stmt.executeQuery("SELECT COUNT(*) FROM chunk_registry WHERE collection IS NULL")
        rs.next()
        rs.getInt(1)
      })
    })
    nullCollection shouldBe chunks.size
  }

  "Keyword search" should "survive a restart, since BM25 is kept in PostgreSQL" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    run(plainService(db, embeddings, configure = keywordOnly).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        service.ingestDocument("Penguins live in the southern hemisphere.", "penguin", Map.empty)
    })

    val results = run(plainService(db, embeddings, configure = keywordOnly).use(_.search("stripes", Some(5))))
    results.results.flatMap(_.documentId) shouldBe Seq("zebra")
  }

  "An answered query" should "carry the latencies, tokens and cost llm4s traced" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val response = run(plainService(db, llm = Some(llm)).use { service =>
      service.ingestDocument(longDocument, "doc-m", Map.empty) *> service.queryWithAnswer("subject 7 detail", Some(3))
    })

    response.answer shouldBe FakeLLM.Answer
    val metrics = response.metrics.getOrElse(fail("no metrics"))
    metrics.embeddingLatencyMs shouldBe defined
    metrics.searchLatencyMs shouldBe defined
    metrics.llmLatencyMs shouldBe defined
    metrics.embeddingTokens.exists(_ > 0) shouldBe true
    metrics.promptTokens shouldBe Some(100)
    metrics.completionTokens shouldBe Some(10)
    metrics.chunksRetrieved shouldBe response.contexts.size
  }

  "The answer temperature" should "be the runtime llm.temperature, or the query's own" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    run(plainService(db, llm = Some(llm)).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        service.queryWithAnswer("zebra stripes", Some(2)) *>
        service.queryWithAnswer("zebra stripes", Some(2), RAGService.SettingsOverride(llmTemperature = Some(1.3)))
    })
    llm.requests.map(_._2.temperature) shouldBe Seq(Some(testConfig(db, Some(llm)).llm.temperature), Some(1.3))
  }

  it should "apply in permission mode too" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    run(permissionService(db, llm = Some(llm)).use { service =>
      service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.") *>
        service.queryWithPermissionsAndAnswer("zebra stripes", org.llm4s.rag.permissions.UserAuthorization.Anonymous, "*", Some(2),
          RAGService.SettingsOverride(llmTemperature = Some(0.9)))
    })
    llm.requests.map(_._2.temperature) shouldBe Seq(Some(0.9))
  }

  "A streamed answer" should "give the contexts, then the answer piece by piece, then the whole response" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val events = run(plainService(db, llm = Some(llm)).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        service.streamAnswer("zebra stripes", None, Nil, Some(2), RAGService.SettingsOverride.Empty).compile.toVector
    })

    llm.streamedCount shouldBe 1
    events.head match {
      case AnswerEvent.Contexts(contexts) => contexts.flatMap(_.documentId) shouldBe Seq("zebra")
      case other => fail(s"expected the contexts first, got $other")
    }
    val deltas = events.collect { case AnswerEvent.Delta(text) => text }
    deltas shouldBe FakeLLM.pieces(FakeLLM.Answer)
    deltas.size should be > 1
    events.last match {
      case AnswerEvent.Completed(response) =>
        response.answer shouldBe FakeLLM.Answer
        response.contexts.flatMap(_.documentId) shouldBe Seq("zebra")
        response.usage.map(_.totalTokens) shouldBe Some(110)
        response.metrics.flatMap(_.promptTokens) shouldBe Some(100)
        response.metrics.flatMap(_.llmLatencyMs) shouldBe defined
      case other => fail(s"expected the whole response last, got $other")
    }
    events.size shouldBe deltas.size + 2
  }

  it should "stream in permission mode, with the chat history, and with a similarity threshold" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val anonymous = org.llm4s.rag.permissions.UserAuthorization.Anonymous
    val history = Seq(ChatTurn("user", "What do zebras look like?"), ChatTurn("assistant", "They are striped."))
    val (chat, thresholded) = run(permissionService(db, llm = Some(llm)).use { service =>
      for {
        _ <- service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.")
        chat <- service.streamAnswer("Why are they striped?", Some(anonymous -> "*"), history, Some(2), RAGService.SettingsOverride.Empty).compile.toVector
        thresholded <- service.streamAnswer("zebra stripes", Some(anonymous -> "*"), Nil, Some(2),
          RAGService.SettingsOverride(similarityThreshold = Some(1.0))).compile.toVector
      } yield (chat, thresholded)
    })

    llm.streamedCount shouldBe 1
    chat.collect { case AnswerEvent.Delta(text) => text }.mkString shouldBe FakeLLM.Answer
    llm.requests.head._1.messages.map(_.getClass) shouldBe Seq(
      classOf[SystemMessage], classOf[UserMessage], classOf[AssistantMessage], classOf[UserMessage]
    )
    // Nothing reaches a threshold of 1.0: no contexts, and llm4s answers without calling the model
    thresholded.head shouldBe AnswerEvent.Contexts(Nil)
    thresholded.collect { case AnswerEvent.Delta(text) => text } shouldBe Seq(RAGQueryOptions.DefaultNoContextAnswer)
    llm.requests.size shouldBe 1
  }

  it should "end with the failure when the LLM fails" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val result = run(plainService(db, llm = Some(llm)).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        IO { llm.failing = Some("provider down") } *>
        service.streamAnswer("zebra stripes", None, Nil, Some(2), RAGService.SettingsOverride.Empty).attempt.compile.toVector
    })
    // The contexts were found before the model was called
    result.head.map(_.getClass) shouldBe Right(classOf[AnswerEvent.Contexts])
    result.last.left.map(_.getMessage).left.getOrElse("") should include("provider down")
  }

  "A chat answer" should "send the conversation history and llm.temperature to the LLM" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val history = Seq(ChatTurn("user", "What do zebras look like?"), ChatTurn("assistant", "They are striped."))
    val (response, temperature) = run(plainService(db, llm = Some(llm)).use { service =>
      for {
        _ <- service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty)
        answer <- service.chatAnswer("Why are they striped?", history, permissions = None, topK = Some(2))
      } yield (answer, testConfig(db, Some(llm)).llm.temperature)
    })

    response.answer shouldBe FakeLLM.Answer
    val (conversation, options) = llm.requests.last
    conversation.messages.map(_.getClass) shouldBe Seq(
      classOf[SystemMessage], classOf[UserMessage], classOf[AssistantMessage], classOf[UserMessage]
    )
    conversation.messages(1).content shouldBe "What do zebras look like?"
    conversation.messages(2).content shouldBe "They are striped."
    conversation.messages.last.content should include("Question: Why are they striped?")
    conversation.messages.last.content should include("[1]\n<context>\nZebras have black and white stripes.\n</context>")
    options.temperature shouldBe Some(temperature)
  }

  it should "work in permission mode, filtering retrieval by the user's access" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val response = run(permissionService(db, llm = Some(llm)).use { service =>
      for {
        _ <- service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.")
        answer <- service.chatAnswer(
          "zebras stripes",
          Seq.empty,
          permissions = Some(org.llm4s.rag.permissions.UserAuthorization.Anonymous -> "*"),
          topK = Some(2)
        )
      } yield answer
    })
    response.contexts.flatMap(_.documentId) shouldBe Seq("zebra")
  }

  "Permission mode" should "search by keyword, rewrite the query and rerank, as plain mode does" in withContainers { pg =>
    val anonymous = org.llm4s.rag.permissions.UserAuthorization.Anonymous
    // Keyword-only fusion: PostgreSQL full-text search over the permission index's own table
    val keywordHits = run(permissionService(freshDatabase(pg), configure = keywordOnly).use { service =>
      service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.") *>
        service.ingestWithPermissions(RAGService.DefaultCollection, "penguin", "Penguins live in the southern hemisphere.") *>
        service.searchWithPermissions("stripes", anonymous, "*", Some(5))
    })
    keywordHits.results.flatMap(_.documentId) shouldBe Seq("zebra")

    val llm = FakeLLM()
    val configure: AppConfig => AppConfig = c =>
      c.copy(rag = c.rag.copy(
        reranking = c.rag.reranking.copy(strategy = "llm", candidates = 10),
        queryTransform = c.rag.queryTransform.copy(strategy = "llm-rewrite")
      ))
    val response = run(permissionService(freshDatabase(pg), llm = Some(llm), configure = configure).use { service =>
      service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.") *>
        service.ingestWithPermissions(RAGService.DefaultCollection, "penguin", "Penguins live in the southern hemisphere.") *>
        service.queryWithPermissionsAndAnswer("zebra stripes", anonymous, "*", Some(2))
    })
    val prompts = llm.requests.map { case (conversation, _) => conversation.messages.map(_.content).mkString("\n") }
    prompts.head should include("query rewriting")
    prompts.find(_.contains("JSON array of scores")).getOrElse(fail("no rerank call")) should include("rewritten: zebra stripes")
    response.answer shouldBe FakeLLM.Answer
    // Rewrite, rerank and answer completions are all accounted for
    response.metrics.flatMap(_.promptTokens) shouldBe Some(100 * llm.requests.size)
  }

  "Reranking and query rewriting" should "run through the answer LLM when configured" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val configure: AppConfig => AppConfig = c =>
      c.copy(rag = c.rag.copy(
        reranking = c.rag.reranking.copy(strategy = "llm", candidates = 10),
        queryTransform = c.rag.queryTransform.copy(strategy = "llm-rewrite")
      ))
    val response = run(plainService(db, llm = Some(llm), configure = configure).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        service.ingestDocument("Penguins live in the southern hemisphere.", "penguin", Map.empty) *>
        service.queryWithAnswer("zebra stripes", Some(2))
    })

    val prompts = llm.requests.map { case (conversation, _) => conversation.messages.map(_.content).mkString("\n") }
    prompts.head should include("query rewriting")
    prompts.exists(_.contains("Respond with ONLY a JSON array of scores")) shouldBe true
    // The rerank prompt carries the rewritten query
    prompts.find(_.contains("JSON array of scores")).get should include("rewritten: zebra stripes")
    response.answer shouldBe FakeLLM.Answer
    // Rewrite, rerank and answer completions are all accounted for
    response.metrics.flatMap(_.promptTokens) shouldBe Some(100 * llm.requests.size)
  }

  "The config info" should "report hybrid search with no limitations, in permission mode too" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (permission, plain) = run(
      permissionService(db).use(_.getConfigInfo).flatMap(p => plainService(freshDatabase(pg)).use(_.getConfigInfo).map(p -> _))
    )
    Seq(permission, plain).foreach { info =>
      info.rag.searchMode shouldBe "hybrid"
      info.rag.fusionApplies shouldBe true
      info.rag.limitations shouldBe empty
    }
  }

  "The provider list" should "come from the llm4s provider registry" in withContainers { pg =>
    val db = freshDatabase(pg)
    val providers = run(plainService(db, llm = Some(FakeLLM())).use(_.getProviders))
    providers.llmProviders.map(_.name) shouldBe Seq("fake")
    providers.llmProviders.head.configured shouldBe true
    providers.embeddingProviders.map(_.name) shouldBe Seq("openai")
    providers.embeddingProviders.head.models shouldBe Seq(FakeEmbeddings.Model)
    providers.chunkingStrategies should contain allOf ("simple", "sentence", "markdown", "semantic")
  }

  "The query log" should "record traced tokens and cost, and judge latency without answer generation" in withContainers { pg =>
    val db = freshDatabase(pg)
    // Slow answers (3 s of LLM time) but fast retrieval: the latency suggestion must not fire
    def answered(cost: Double): QueryResponse =
      QueryResponse("a", Seq.empty, None, Some(QueryMetrics(
        embeddingLatencyMs = Some(20), searchLatencyMs = Some(30), llmLatencyMs = Some(3000), chunksRetrieved = 5,
        chunksUsed = 5, embeddingTokens = Some(4), promptTokens = Some(900), completionTokens = Some(50), costUsd = Some(cost)
      )))
    val (entry, summary, suggestions) = run(pool(db).use { ds =>
      for {
        registry <- QueryLogRegistry(ds)
        id <- QueryLogging.logAnswer(registry, "q1", None, None, totalLatencyMs = 3050, answered(0.01))
        _ <- QueryLogging.logAnswer(registry, "q2", None, None, totalLatencyMs = 3060, answered(0.02))
        entry <- registry.get(id)
        now = java.time.Instant.now()
        summary <- registry.getSummary(now.minusSeconds(3600), now.plusSeconds(60))
        suggestions <- SuggestionService(registry, testConfig(db)).generateSuggestions()
      } yield (entry, summary, suggestions)
    })

    val logged = entry.getOrElse(fail("query not logged"))
    logged.llmLatencyMs shouldBe Some(3000)
    logged.promptTokens shouldBe Some(900)
    logged.embeddingTokens shouldBe Some(4)
    logged.costUsd shouldBe Some(0.01)
    summary.p95LatencyMs should be > 3000
    summary.p95RetrievalLatencyMs.exists(_ <= 60) shouldBe true
    summary.totalCostUsd.map(c => math.round(c * 100)) shouldBe Some(3L)
    suggestions.suggestions.map(_.title) should not contain "High Retrieval Latency"
  }

  "Without an LLM" should "still search, and fail answers with a configuration error" in withContainers { pg =>
    val db = freshDatabase(pg)
    val (search, answer) = run(plainService(db).use { service =>
      for {
        _ <- service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty)
        found <- service.search("zebras", Some(1))
        answered <- service.queryWithAnswer("zebras", Some(1)).attempt
      } yield (found, answered)
    })
    search.results.flatMap(_.documentId) shouldBe Seq("zebra")
    answer.left.map(_.getMessage).left.getOrElse("") should include("LLM client required")
  }

  "Per-collection query metrics" should "count zero-result queries and compute real p95s in SQL" in withContainers { pg =>
    val db = freshDatabase(pg)
    def logged(registry: QueryLogRegistry, collection: Option[String], chunks: Int, totalMs: Int, llmMs: Option[Int], failed: Boolean = false) =
      registry.logQuery("q", collection, None, None, None, llmMs, totalMs, chunks, chunks, None, failed = failed)
    val metrics = run(pool(db).use { ds =>
      for {
        registry <- QueryLogRegistry(ds)
        _ <- (1 to 17).toList.traverse_(_ => logged(registry, Some("slow"), 5, 1100, Some(1000)))
        _ <- (1 to 3).toList.traverse_(_ => logged(registry, Some("slow"), 0, 3000, Some(1000)))
        _ <- (1 to 3).toList.traverse_(_ => logged(registry, Some("slow"), 0, 9000, None, failed = true))
        _ <- (1 to 4).toList.traverse_(_ => logged(registry, None, 3, 200, None))
        now = java.time.Instant.now()
        metrics <- registry.getCollectionMetrics(now.minusSeconds(3600), now.plusSeconds(60))
        viaSuggestions <- SuggestionService(registry, testConfig(db)).generateSuggestions(Some(now.minusSeconds(3600)), Some(now.plusSeconds(60)))
      } yield (metrics, viaSuggestions.suggestions.map(_.title))
    })
    val (byCollection, titles) = metrics
    byCollection.map(_.collection) shouldBe Seq("slow", "*")
    val slow = byCollection.head
    (slow.queryCount, slow.zeroResultQueries) shouldBe (20, 3) // failed queries are not counted
    slow.p95RetrievalLatencyMs shouldBe Some(2000)
    slow.p95LatencyMs shouldBe 3000
    slow.avgChunksRetrieved shouldBe 4.25
    byCollection(1).p95RetrievalLatencyMs shouldBe None
    titles should contain allOf ("High Latency for 'slow'", "High Zero-Result Rate for 'slow'")
  }

  "The health check" should "report the build's version (sbt-dynver, through BuildInfo)" in withContainers { pg =>
    val health = run(plainService(freshDatabase(pg)).use(_.healthCheck))
    health.version shouldBe org.llm4s.ragbox.BuildInfo.version
    health.version should not be empty
  }

  "A similarity threshold" should "keep chunks below it from the answer LLM and the response" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val vectorOnly: AppConfig => AppConfig = c => c.copy(rag = c.rag.copy(search = c.rag.search.copy(fusionStrategy = "vector_only")))
    val (all, filtered, none) = run(plainService(db, llm = Some(llm), configure = vectorOnly).use { service =>
      for {
        _ <- service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty)
        _ <- service.ingestDocument("Penguins live in the southern hemisphere.", "penguin", Map.empty)
        all <- service.queryWithAnswer("zebras have stripes", Some(2))
        // vector_only: score is the cosine similarity, on the threshold's scale; cut between the two chunks
        cut = all.contexts.map(_.score).sum / 2
        filtered <- service.queryWithAnswer("zebras have stripes", Some(2), RAGService.SettingsOverride(similarityThreshold = Some(cut)))
        none <- service.queryWithAnswer("zebras have stripes", Some(2), RAGService.SettingsOverride(similarityThreshold = Some(1.0)))
      } yield (all, filtered, none)
    })

    all.contexts.flatMap(_.documentId) shouldBe Seq("zebra", "penguin")
    all.contexts.map(_.score).distinct.size shouldBe 2
    filtered.contexts.flatMap(_.documentId) shouldBe Seq("zebra")
    none.contexts shouldBe empty
    filtered.answer shouldBe FakeLLM.Answer
    // Two chunks were retrieved; the one above the threshold was used
    filtered.metrics.map(m => m.chunksRetrieved -> m.chunksUsed) shouldBe Some(2 -> 1)
    filtered.metrics.flatMap(_.llmLatencyMs) shouldBe defined

    // What the LLM was sent: llm4s's prompt and the runtime temperature, with only the kept chunks
    val prompts = llm.requests.map { case (conversation, options) => (conversation.messages.last.content, options.temperature) }
    prompts.head._1 should include("Penguins")
    prompts(1)._1 should include("[1]\n<context>\nZebras have black and white stripes.\n</context>")
    prompts(1)._1 should not include "Penguins"
    prompts(1)._2 shouldBe Some(testConfig(db, Some(llm)).llm.temperature)
    // Nothing reached the threshold of 1.0: answered without a model call
    prompts.size shouldBe 2
    none.answer shouldBe RAGQueryOptions.DefaultNoContextAnswer
    none.usage shouldBe None
    none.metrics.flatMap(_.llmLatencyMs) shouldBe None
    none.metrics.map(m => m.chunksRetrieved -> m.chunksUsed) shouldBe Some(2 -> 0)
  }

  it should "apply in permission mode too" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val (all, filtered) = run(permissionService(db, llm = Some(llm)).use { service =>
      val anonymous = org.llm4s.rag.permissions.UserAuthorization.Anonymous
      for {
        _ <- service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.")
        _ <- service.ingestWithPermissions(RAGService.DefaultCollection, "penguin", "Penguins live in the southern hemisphere.")
        all <- service.queryWithPermissionsAndAnswer("zebras have stripes", anonymous, "*", Some(2))
        cut = all.contexts.map(_.score).sum / 2
        filtered <- service.queryWithPermissionsAndAnswer("zebras have stripes", anonymous, "*", Some(2),
          RAGService.SettingsOverride(similarityThreshold = Some(cut)))
      } yield (all, filtered)
    })
    all.contexts.flatMap(_.documentId).toSet shouldBe Set("zebra", "penguin")
    filtered.contexts.flatMap(_.documentId) shouldBe Seq("zebra")
  }

  it should "be a cosine, as vector_only scores are, and not llm4s's (1 + cos) / 2" in withContainers { pg =>
    val db = freshDatabase(pg)
    val vectorOnly = RAGService.SettingsOverride(fusionStrategy = Some("vector_only"))
    val (same, unrelated, aboveUnrelated, zero) = run(plainService(db, llm = Some(FakeLLM())).use { service =>
      for {
        _ <- service.ingestDocument("zebra", "zebra", Map.empty)
        same <- service.queryWithAnswer("zebra", Some(1), vectorOnly)
        unrelated <- service.queryWithAnswer("quantum", Some(1), vectorOnly)
        // An unrelated chunk is 0.5 on llm4s's scale, so an unconverted 0.2 would let it through
        aboveUnrelated <- service.queryWithAnswer("quantum", Some(1), vectorOnly.copy(similarityThreshold = Some(0.2)))
        zero <- service.queryWithAnswer("quantum", Some(1), vectorOnly.copy(similarityThreshold = Some(0.0)))
      } yield (same, unrelated, aboveUnrelated, zero)
    })
    same.contexts.map(_.score).head shouldBe 1.0 +- 1e-6
    unrelated.contexts.map(_.score).head should be < 0.2
    aboveUnrelated.contexts shouldBe empty
    zero.contexts should have size 1
  }

  it should "not apply to keyword_only fusion, which has no similarities, in either mode" in withContainers { pg =>
    val anonymous = org.llm4s.rag.permissions.UserAuthorization.Anonymous
    val overrides = RAGService.SettingsOverride(fusionStrategy = Some("keyword_only"), similarityThreshold = Some(0.9))
    val plain = run(plainService(freshDatabase(pg), llm = Some(FakeLLM())).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        service.queryWithAnswer("stripes", Some(2), overrides)
    })
    val permission = run(permissionService(freshDatabase(pg), llm = Some(FakeLLM())).use { service =>
      service.ingestWithPermissions(RAGService.DefaultCollection, "zebra", "Zebras have black and white stripes.") *>
        service.queryWithPermissionsAndAnswer("stripes", anonymous, "*", Some(2), overrides)
    })
    Seq(plain, permission).foreach(_.contexts.flatMap(_.documentId) shouldBe Seq("zebra"))
  }

  "An answer's citations" should "be the numbers of the contexts it cites" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    llm.answer = "Zebras are striped [1], and more [7]."
    val response = run(plainService(db, llm = Some(llm)).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        service.queryWithAnswer("zebra stripes", Some(2))
    })
    response.citations shouldBe Seq(1)
  }

  "A transient LLM failure" should "be retried" in withContainers { pg =>
    val db = freshDatabase(pg)
    val llm = FakeLLM()
    val response = run(plainService(db, llm = Some(llm)).use { service =>
      service.ingestDocument("Zebras have black and white stripes.", "zebra", Map.empty) *>
        IO(llm.transientFailures.set(1)) *>
        service.queryWithAnswer("zebra stripes", Some(2))
    })
    response.answer shouldBe FakeLLM.Answer
    llm.requests.size shouldBe 2
  }
}
