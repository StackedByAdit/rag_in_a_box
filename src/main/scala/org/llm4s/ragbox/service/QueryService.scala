package org.llm4s.ragbox.service

import cats.effect.IO
import cats.effect.std.{Dispatcher, Queue}
import cats.syntax.all._
import fs2.Stream
import org.llm4s.llmconnect.model.{CompletionOptions, Message, StreamedChunk}
import org.llm4s.rag.{RAG, RAGAnswerResult, RAGConfig, RAGQueryOptions, RAGSearchResult, RerankingStrategy}
import org.llm4s.rag.permissions.{CollectionPattern, UserAuthorization}
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.service.Llm4sPipeline.ChatTurn
import org.llm4s.ragbox.service.RagPipelines.blockingResult
import org.llm4s.types.Result
import org.llm4s.vectorstore.FusionStrategy

/**
 * Search, answers and chat replies through the llm4s pipelines, with each answer's metrics
 * (per-stage latency, token usage, cost) from what llm4s traced while answering.
 *
 * Every answer is llm4s's: `RAG.queryWithAnswer` (or `queryWithPermissionsAndAnswer` in permission
 * mode) with the request's completion options - the temperature - and, for chat, the session's
 * earlier messages as `history`. A streamed answer is the `...Streaming` form of the same call:
 * llm4s hands over the contexts before the model is called, then each piece of the answer as the
 * provider sends it. When nothing is retrieved, llm4s gives its fixed "nothing relevant" answer
 * without calling the model.
 */
final class QueryService(pipelines: RagPipelines) {
  import QueryService._

  /** Search for relevant chunks (no LLM answer generation). */
  def search(query: String, topK: Option[Int]): IO[SearchResponse] =
    pipelines.withCurrent { r =>
      blockingResult(r.query(query, Some(resolveTopK(topK)))).map(toSearchResponse(r.config))
    }

  /** [[search]], filtered to what `auth` may read in the collections `collectionPattern` matches. */
  def searchWithPermissions(query: String, auth: UserAuthorization, collectionPattern: String, topK: Option[Int]): IO[SearchResponse] =
    parsePattern(collectionPattern).flatMap { pattern =>
      pipelines.withCurrent { r =>
        blockingResult(r.queryWithPermissions(auth, pattern, query, Some(resolveTopK(topK)))).map(toSearchResponse(r.config))
      }
    }

  /**
   * Answer `question` on the pipeline `overrides` select over the runtime settings (an experiment
   * group's or a request's; built on first use, then reused).
   *
   * @param permissions the caller's authorization and collection pattern, in permission mode
   * @param history     a chat session's earlier messages, oldest first; the caller bounds how many
   */
  def answer(
    question: String,
    permissions: Option[(UserAuthorization, String)],
    history: Seq[ChatTurn],
    topK: Option[Int],
    overrides: RAGService.SettingsOverride
  ): IO[QueryResponse] =
    prepare(question, permissions, history, topK, overrides).flatMap(ask => run(ask, None))

  /**
   * [[answer]], streamed: the contexts the answer is generated from, then each piece of the answer
   * as the provider sends it, then the whole response. A failure ends the stream with the error,
   * after the events already emitted.
   *
   * llm4s calls back on the thread that runs the query, so the events cross to the stream through
   * a queue. The query runs interruptibly: when the consumer stops (a client that disconnected),
   * the model call is abandoned rather than generated to the end.
   */
  def answerStream(
    question: String,
    permissions: Option[(UserAuthorization, String)],
    history: Seq[ChatTurn],
    topK: Option[Int],
    overrides: RAGService.SettingsOverride
  ): Stream[IO, AnswerEvent] =
    for {
      ask <- Stream.eval(prepare(question, permissions, history, topK, overrides))
      dispatcher <- Stream.resource(Dispatcher.sequential[IO])
      queue <- Stream.eval(Queue.unbounded[IO, Option[Either[Throwable, AnswerEvent]]])
      emit = (event: AnswerEvent) => dispatcher.unsafeRunSync(queue.offer(Some(Right(event))))
      sink = Sink(
        onContexts = contexts => emit(AnswerEvent.Contexts(contexts)),
        onChunk = chunk => chunk.contentDelta.filter(_.nonEmpty).foreach(text => emit(AnswerEvent.Delta(text)))
      )
      produce = run(ask, Some(sink)).attempt
        .flatMap(result => queue.offer(Some(result.map(AnswerEvent.Completed(_)))) *> queue.offer(None))
      event <- Stream.fromQueueNoneTerminated(queue).rethrow.concurrently(Stream.eval(produce))
    } yield event

  /** What one answer needs, resolved before the pipeline is leased. */
  private final case class Ask(
    question: String,
    permissions: Option[(UserAuthorization, CollectionPattern)],
    history: Seq[Message],
    topK: Int,
    overrides: RAGService.SettingsOverride,
    options: CompletionOptions
  )

  private def prepare(
    question: String,
    permissions: Option[(UserAuthorization, String)],
    history: Seq[ChatTurn],
    topK: Option[Int],
    overrides: RAGService.SettingsOverride
  ): IO[Ask] =
    for {
      pattern <- permissions.traverse { case (auth, p) => parsePattern(p).map(auth -> _) }
      current = pipelines.current
    } yield Ask(
      question = question,
      permissions = pattern,
      history = Llm4sPipeline.history(history),
      topK = topK.getOrElse(current.topK),
      overrides = overrides,
      options = CompletionOptions().withTemperature(overrides.llmTemperature.getOrElse(current.llmTemperature))
    )

  /** Where a streamed answer's contexts and pieces go (called on the thread running the query). */
  private final case class Sink(onContexts: Seq[ContextItem] => Unit, onChunk: StreamedChunk => Unit)

  /**
   * Run `ask` on its pipeline, on the blocking pool (interruptibly for a stream, see
   * [[answerStream]]), collecting what llm4s traced and timing it.
   */
  private def run(ask: Ask, sink: Option[Sink]): IO[QueryResponse] =
    pipelines.requireLlm *> pipelines.withOverrides(ask.overrides) { r =>
      def call() = {
        val started = System.nanoTime()
        val (result, collected) = pipelines.metricsTracing.collect(llm4sAnswer(r, ask, sink))
        (result, collected, System.nanoTime() - started)
      }
      (if (sink.isDefined) IO.interruptible(call()) else IO.blocking(call())).flatMap { case (result, collected, nanos) =>
        IO.fromEither(result.left.map(e => new RuntimeException(e.message))).map(toQueryResponse(r.config, _, collected, nanos))
      }
    }

  /** The answer as llm4s generates it: one call that retrieves, then answers from what was retrieved. */
  private def llm4sAnswer(r: RAG, ask: Ask, sink: Option[Sink]): Result[RAGAnswerResult] = {
    val query = RAGQueryOptions(
      topK = Some(ask.topK),
      minScore = ask.overrides.similarityThreshold.flatMap(minScore(r.config, _))
    )
    def onContexts(s: Sink)(contexts: Seq[RAGSearchResult]): Unit = s.onContexts(contexts.map(toContextItem(r.config, _)))
    (ask.permissions, sink) match {
      case (None, None) => r.queryWithAnswer(ask.question, query, ask.options, ask.history)
      case (None, Some(s)) => r.queryWithAnswerStreaming(ask.question, query, ask.options, ask.history)(onContexts(s), s.onChunk)
      case (Some((auth, pattern)), None) =>
        r.queryWithPermissionsAndAnswer(auth, pattern, ask.question, query, ask.options, ask.history)
      case (Some((auth, pattern)), Some(s)) =>
        r.queryWithPermissionsAndAnswerStreaming(auth, pattern, ask.question, query, ask.options, ask.history)(onContexts(s), s.onChunk)
    }
  }

  /** topK for a call: the caller's, or the runtime setting. */
  private def resolveTopK(topK: Option[Int]): Int = topK.getOrElse(pipelines.current.topK)

  private def toSearchResponse(config: RAGConfig)(results: Seq[RAGSearchResult]): SearchResponse =
    SearchResponse(results = results.map(toContextItem(config, _)), count = results.size)

  private def toQueryResponse(config: RAGConfig, result: RAGAnswerResult, collected: QueryMetricsTracing.Collected, nanos: Long): QueryResponse =
    QueryResponse(
      answer = result.answer,
      contexts = result.contexts.map(toContextItem(config, _)),
      usage = result.usage.map(u => UsageInfo(
        promptTokens = u.promptTokens,
        completionTokens = u.completionTokens,
        totalTokens = u.totalTokens
      )),
      metrics = Some(queryMetrics(
        collected, nanos, result.metrics.fold(result.contexts.size)(_.candidatesRetrieved), result.contexts.size
      )),
      citations = result.citations
    )

  /**
   * A query's metrics from its trace events.
   *
   * The stage latencies are the ones llm4s measured (`RAGOperationCompleted.stageDurations`):
   * `embedding`, the query's embedding; search, everything else of retrieval (`rewrite`, `search`
   * and `rerank`); and `answer`, absent when nothing was retrieved, as llm4s then answers without
   * calling the model. Tokens and cost are totals over every model call of the query: the
   * answer's and, in retrieval, query rewriting's and LLM reranking's.
   */
  private def queryMetrics(collected: QueryMetricsTracing.Collected, nanos: Long, retrieved: Int, used: Int): QueryMetrics = {
    def millis(d: scala.concurrent.duration.FiniteDuration): Int = d.toMillis.toInt
    val stages = collected.stageDurations
    val completions = collected.completions
    val searchStages = Seq("rewrite", "search", "rerank").flatMap(stages.get)
    val llmCost = completions.flatMap { c =>
      for {
        usage <- c.usage
        registry <- pipelines.modelRegistry.toOption
        meta <- registry.lookup(c.model).toOption
        cost <- meta.pricing.estimateCost(usage.promptTokens, usage.completionTokens)
      } yield cost
    }
    val costs = llmCost ++ collected.embeddingCostUsd.toSeq
    QueryMetrics(
      embeddingLatencyMs = stages.get("embedding").map(millis),
      searchLatencyMs = Option.when(searchStages.nonEmpty)(millis(searchStages.reduce(_ + _))),
      llmLatencyMs = stages.get("answer").map(millis),
      chunksRetrieved = retrieved,
      chunksUsed = used,
      embeddingTokens = collected.embeddingTokens,
      promptTokens = Option.when(completions.exists(_.usage.isDefined))(completions.flatMap(_.usage).map(_.promptTokens).sum),
      completionTokens = Option.when(completions.exists(_.usage.isDefined))(completions.flatMap(_.usage).map(_.completionTokens).sum),
      costUsd = Option.when(costs.nonEmpty)(costs.sum)
    )
  }
}

object QueryService {

  /**
   * The llm4s minimum score for a `similarityThreshold`, on the pipeline configured as `config`.
   *
   * ragbox's API states vector similarity as the cosine (0 to 1); llm4s scores vectors
   * `(1 + cos) / 2`. This and [[toContextItem]] are the only places the two scales meet, so stored
   * experiments, query logs and API clients keep the cosine.
   *
   * None, no minimum, for a threshold of 0, which every chunk reaches, and for a keyword-only
   * pipeline, which has no similarities to compare (llm4s refuses a minimum score there). The
   * strategy may come from an experiment or the runtime settings, so it is not the caller's error.
   */
  def minScore(config: RAGConfig, similarityThreshold: Double): Option[Double] =
    Option.when(similarityThreshold > 0 && config.fusionStrategy != FusionStrategy.KeywordOnly)((1 + similarityThreshold) / 2)

  def parsePattern(pattern: String): IO[CollectionPattern] =
    IO.fromEither(
      CollectionPattern.parse(pattern).left.map(e => InvalidRequestError(s"Invalid collection pattern '$pattern': ${e.message}"))
    )

  /**
   * A result as the API shows it. Its `score` is what the fusion strategy or reranker gave it; for
   * vector-only search without reranking that is the vector similarity, shown as the cosine
   * (negative ones as 0), so it can be compared with a `similarityThreshold`.
   */
  def toContextItem(config: RAGConfig, result: RAGSearchResult): ContextItem = {
    val isSimilarity = config.fusionStrategy == FusionStrategy.VectorOnly && config.rerankingStrategy == RerankingStrategy.None
    ContextItem(
      content = result.content,
      score = if (isSimilarity) math.max(0.0, 2 * result.score - 1) else result.score,
      metadata = result.metadata,
      documentId = result.metadata.get("docId"),
      chunkIndex = result.metadata.get("chunkIndex").flatMap(s => scala.util.Try(s.toInt).toOption)
    )
  }
}

/** One event of a streamed answer, in order: [[AnswerEvent.Contexts]] once, [[AnswerEvent.Delta]]s, [[AnswerEvent.Completed]]. */
sealed trait AnswerEvent

object AnswerEvent {

  /** The contexts the answer is generated from, before the model is called. */
  final case class Contexts(contexts: Seq[ContextItem]) extends AnswerEvent

  /** The next piece of the answer's text. */
  final case class Delta(text: String) extends AnswerEvent

  /** The whole answer, with its contexts, usage and metrics; the last event. */
  final case class Completed(response: QueryResponse) extends AnswerEvent
}
