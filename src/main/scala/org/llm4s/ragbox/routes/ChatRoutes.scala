package org.llm4s.ragbox.routes

import cats.effect.IO
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.llm4s.ragbox.auth.{PermissionContext, Principal, TokenScope}
import org.llm4s.ragbox.validation.InputValidation
import org.http4s.circe._
import org.http4s.circe.CirceEntityCodec._
import org.http4s.dsl.io._
import org.llm4s.ragbox.config.AppConfig
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.{ChatSessionRegistry, QueryLogRegistryBase, QueryLogging}
import org.llm4s.ragbox.service.{InvalidRequestError, Llm4sPipeline, RAGService}

/**
 * HTTP routes for chat session operations.
 *
 * Provides persistent conversation history with backend storage.
 */
object ChatRoutes {

  // Query parameter extractor for includeArchived
  object IncludeArchivedParam extends Params.Validating[Boolean]("includeArchived")

  /**
   * The session, if `principal` may see it: its owner, or any administrator. Sessions created
   * before owners existed have none and are visible to administrators only. Other principals
   * get None (404), so session ids are not confirmed to exist.
   */
  private def visibleSession(chatRegistry: ChatSessionRegistry, principal: Principal, id: String): IO[Option[ChatSession]] =
    chatRegistry.getSession(id).map(_.filter(s => principal.isAdmin || s.ownerId.contains(principal.id)))

  /** Session listings: administrators see every session, others only their own. */
  private def ownerFilter(principal: Principal): Option[String] =
    if (principal.isAdmin) None else Some(principal.id)

  /**
   * Chat sessions and messages. Every session belongs to the principal that created it; only
   * that principal and administrators can list, read, change, delete or post to it.
   */
  def routes(
    chatRegistry: ChatSessionRegistry,
    ragService: RAGService,
    queryLogRegistry: QueryLogRegistryBase,
    config: Option[AppConfig] = None
  ): AuthedRoutes[Principal, IO] =
    // Access tokens need the `query` scope for chat, and may only chat over their collections
    Authz.scopeForPaths(TokenScope.Query, "/api/v1/chat")(AuthedRoutes.of[Principal, IO] {

    // ============================================================
    // Session Endpoints
    // ============================================================

    // POST /api/v1/chat/sessions - Create new session
    case (req @ POST -> Root / "api" / "v1" / "chat" / "sessions") as principal =>
      for {
        body <- req.as[CreateChatSessionRequest]
        response <- Authz.requirePattern(principal, body.collectionPattern.getOrElse("*")) {
          chatRegistry.createSession(body, Some(principal.id)).flatMap(session =>
            Created(CreateChatSessionResponse(session, "Session created").asJson))
        }
      } yield response

    // GET /api/v1/chat/sessions?limit=&offset= - List sessions, most recently updated first.
    // `total` is the number of sessions, across all pages.
    case GET -> Root / "api" / "v1" / "chat" / "sessions" :? IncludeArchivedParam(includeArchived) +& Params.Limit(limit) +& Params.Offset(offset) as principal =>
      Params.withValid((Params.opt(includeArchived), Params.opt(limit), Params.opt(offset)).tupled) { case (includeArchived, limit, offset) =>
        val archived = includeArchived.getOrElse(false)
        for {
          sessions <- chatRegistry.listSessions(
            archived,
            Params.limit(limit, ChatSessionRegistry.DefaultSessionLimit, ChatSessionRegistry.MaxSessionLimit),
            Params.offset(offset),
            ownerFilter(principal)
          )
          total <- chatRegistry.countSessions(archived, ownerFilter(principal))
          response <- Ok(ChatSessionListResponse(sessions, total).asJson)
        } yield response
      }

    // GET /api/v1/chat/sessions/:id?limit=&offset= - Get session with its latest messages
    case GET -> Root / "api" / "v1" / "chat" / "sessions" / id :? Params.Limit(limit) +& Params.Offset(offset) as principal =>
      Params.withValid((Params.opt(limit), Params.opt(offset)).tupled) { case (limit, offset) =>
        visibleSession(chatRegistry, principal, id).flatMap {
          case Some(session) =>
            for {
              messages <- chatRegistry.getMessages(
                id,
                Params.limit(limit, ChatSessionRegistry.DefaultMessageLimit, ChatSessionRegistry.MaxMessageLimit),
                Params.offset(offset)
              )
              resp <- Ok(ChatSessionDetailResponse(session, messages).asJson)
            } yield resp
          case None =>
            NotFound(ErrorResponse.notFound(s"Session '$id' not found").asJson)
        }
      }

    // PUT /api/v1/chat/sessions/:id - Update session
    case (req @ PUT -> Root / "api" / "v1" / "chat" / "sessions" / id) as principal =>
      for {
        body <- req.as[UpdateChatSessionRequest]
        visible <- visibleSession(chatRegistry, principal, id)
        response <- visible match {
          case None => NotFound(ErrorResponse.notFound(s"Session '$id' not found").asJson)
          case Some(_) =>
            val update = chatRegistry.updateSession(id, body).flatMap {
              case Some(session) => Ok(session.asJson)
              case None => NotFound(ErrorResponse.notFound(s"Session '$id' not found").asJson)
            }
            body.collectionPattern.fold(update)(p => Authz.requirePattern(principal, p)(update))
        }
      } yield response

    // DELETE /api/v1/chat/sessions/:id - Delete session
    case DELETE -> Root / "api" / "v1" / "chat" / "sessions" / id as principal =>
      for {
        visible <- visibleSession(chatRegistry, principal, id)
        deleted <- visible.fold(IO.pure(false))(_ => chatRegistry.deleteSession(id))
        response <- if (deleted) {
          Ok(ChatOperationResponse(success = true, message = "Session deleted").asJson)
        } else {
          NotFound(ErrorResponse.notFound(s"Session '$id' not found").asJson)
        }
      } yield response

    // ============================================================
    // Message Endpoints
    // ============================================================

    // POST /api/v1/chat/sessions/:id/messages - Send message (non-streaming)
    case (req @ POST -> Root / "api" / "v1" / "chat" / "sessions" / sessionId / "messages") as principal =>
      receiveMessage(chatRegistry, queryLogRegistry, config, principal, sessionId, req) { exchange =>
        for {
          startTime <- IO.realTimeInstant
          queryResult <- ragService.chatAs(principal, exchange.question, exchange.history, exchange.session.collectionPattern).attempt
          endTime <- IO.realTimeInstant
          totalLatencyMs = (endTime.toEpochMilli - startTime.toEpochMilli).toInt

          resp <- queryResult match {
            case Right(queryResponse) =>
              exchange.storeAnswer(queryResponse, totalLatencyMs, None).flatMap(reply =>
                Ok(Json.obj(
                  "userMessage" -> exchange.userMessage.asJson,
                  "assistantMessage" -> reply.asJson
                )))
            case Left(e) =>
              exchange.storeFailure(e, totalLatencyMs, None).flatMap { case (errorMessage, reply) =>
                Ok(Json.obj(
                  "userMessage" -> exchange.userMessage.asJson,
                  "assistantMessage" -> reply.asJson,
                  "error" -> Json.fromString(errorMessage)
                ))
              }
          }
        } yield resp
      }

    // POST /api/v1/chat/sessions/:id/messages/stream - Send message, the reply streamed as
    // Server-Sent Events while the LLM generates it (see AnswerSse)
    case (req @ POST -> Root / "api" / "v1" / "chat" / "sessions" / sessionId / "messages" / "stream") as principal =>
      receiveMessage(chatRegistry, queryLogRegistry, config, principal, sessionId, req) { exchange =>
        // The query-log id the answer is logged under (the events' queryId)
        IO.randomUUID.map(_.toString).map { queryId =>
          AnswerSse.response(
            start = Json.obj(
              "queryId" -> Json.fromString(queryId),
              "userMessageId" -> Json.fromString(exchange.userMessage.id)
            ),
            queryId = queryId,
            events = ragService.chatStreamAs(principal, exchange.question, exchange.history, exchange.session.collectionPattern)
          )(
            onCompleted = exchange.storeAnswer(_, _, Some(queryId)).void,
            onFailed = exchange.storeFailure(_, _, Some(queryId)).void
          )
        }
      }

    // PUT /api/v1/chat/messages/:id/rate - Rate a message
    case (req @ PUT -> Root / "api" / "v1" / "chat" / "messages" / messageId / "rate") as principal =>
      for {
        body <- req.as[RateChatMessageRequest]
        // Validate rating
        response <- if (body.rating < 1 || body.rating > 5) {
          BadRequest(ErrorResponse.badRequest("Rating must be between 1 and 5").asJson)
        } else {
          for {
            // Get message to find queryLogId
            // Only messages in a session the principal may see
            message <- chatRegistry.getMessage(messageId)
            messageOpt <- message.flatTraverse(m => visibleSession(chatRegistry, principal, m.sessionId).map(_.as(m)))
            result <- messageOpt match {
              case None =>
                NotFound(ErrorResponse.notFound(s"Message '$messageId' not found").asJson)
              case Some(message) =>
                for {
                  // Update chat message rating
                  success <- chatRegistry.rateMessage(messageId, body.rating)

                  // Also update query_logs if linked
                  _ <- message.queryLogId match {
                    case Some(qid) =>
                      queryLogRegistry.addFeedback(qid, body.rating, None, None).attempt.void
                    case None =>
                      IO.unit
                  }

                  resp <- if (success) {
                    Ok(ChatOperationResponse(success = true, message = "Rating saved").asJson)
                  } else {
                    InternalServerError(ErrorResponse.internalError("Failed to save rating").asJson)
                  }
                } yield resp
            }
          } yield result
        }
      } yield response
  })

  /** Prefix of the assistant message stored when answering failed. */
  private[routes] val ErrorReplyPrefix: String = "Sorry, I encountered an error:"

  /**
   * The session's latest messages as conversation history for the LLM, bounded by
   * `rag.chat.history-messages`. Only answered exchanges are kept - a question whose answer
   * failed is dropped with its error reply - so the history alternates user and assistant turns.
   */
  private def recentHistory(
    chatRegistry: ChatSessionRegistry,
    sessionId: String,
    config: Option[AppConfig]
  ): IO[Seq[Llm4sPipeline.ChatTurn]] = {
    val limit = config.fold(org.llm4s.ragbox.config.ChatSettings().historyMessages)(_.rag.chat.historyMessages)
    if (limit <= 0) IO.pure(Seq.empty)
    else chatRegistry.getMessages(sessionId, limit).map(messages => historyTurns(messages))
  }

  /** Answered (user, assistant) exchanges from `messages` (oldest first), as conversation turns. */
  private[routes] def historyTurns(messages: Seq[ChatMessageRecord]): Seq[Llm4sPipeline.ChatTurn] =
    messages
      .sliding(2)
      .collect {
        case Seq(question, answer)
            if question.role == "user" && answer.role == "assistant" && !answer.content.startsWith(ErrorReplyPrefix) =>
          Seq(Llm4sPipeline.ChatTurn("user", question.content), Llm4sPipeline.ChatTurn("assistant", answer.content))
      }
      .flatten
      .toSeq

  /**
   * Check and store a message sent to a session, then answer it with `respond`. The message
   * titles a session that has none.
   */
  private def receiveMessage(
    chatRegistry: ChatSessionRegistry,
    queryLogRegistry: QueryLogRegistryBase,
    config: Option[AppConfig],
    principal: Principal,
    sessionId: String,
    req: Request[IO]
  )(respond: Exchange => IO[Response[IO]]): IO[Response[IO]] =
    visibleSession(chatRegistry, principal, sessionId).flatMap {
      case None =>
        NotFound(ErrorResponse.notFound(s"Session '$sessionId' not found").asJson)
      case Some(session) if !principal.canAccessPattern(session.collectionPattern) =>
        Authz.requirePattern(principal, session.collectionPattern)(IO.never)
      case Some(session) =>
        req.as[SendChatMessageRequest].flatMap { body =>
          InputValidation.toResponse(InputValidation.validateQuery(body.content)).getOrElse(for {
            // Earlier messages, sent to the LLM as conversation history
            history <- recentHistory(chatRegistry, sessionId, config)
            userMessage <- chatRegistry.addMessage(sessionId = sessionId, role = "user", content = body.content)
            _ <- IO.whenA(session.messageCount == 0)(chatRegistry.updateSessionTitle(sessionId, body.content))
            response <- respond(new Exchange(chatRegistry, queryLogRegistry, principal, session, body.content, history, userMessage))
          } yield response)
        }
    }

  /** A stored user message, and how the reply to it is logged and stored. */
  private final class Exchange(
    chatRegistry: ChatSessionRegistry,
    queryLogRegistry: QueryLogRegistryBase,
    principal: Principal,
    val session: ChatSession,
    val question: String,
    val history: Seq[Llm4sPipeline.ChatTurn],
    val userMessage: ChatMessageRecord
  ) {
    private val collectionPattern = Some(session.collectionPattern)
    private val userId = Some(PermissionContext.userId(principal))

    /** Log the answer (under `queryId`, if given) and store it as the reply, linked to its query-log entry. */
    def storeAnswer(answer: QueryResponse, totalLatencyMs: Int, queryId: Option[String]): IO[ChatMessageRecord] =
      QueryLogging.logAnswer(queryLogRegistry, question, collectionPattern, userId, totalLatencyMs, answer, id = queryId)
        .flatMap(logId => chatRegistry.addMessage(
          sessionId = session.id,
          role = "assistant",
          content = answer.answer,
          contexts = Some(answer.contexts),
          usage = answer.usage,
          queryLogId = Some(logId)
        ))

    /**
     * Log the failure, like `/query` does (`failed = true`), so analytics error rates and
     * experiment results count chat failures too, and store it as the reply. A rejected request
     * (invalid input) is not a query and is not logged; logging never fails the request.
     *
     * @return what the client is told, and the stored reply
     */
    def storeFailure(error: Throwable, totalLatencyMs: Int, queryId: Option[String]): IO[(String, ChatMessageRecord)] =
      for {
        errorMessage <- ErrorHandling.clientMessage(error, "Query failed")
        logId <- error match {
          case _: InvalidRequestError => IO.pure(None)
          case e =>
            QueryLogging.logFailure(queryLogRegistry, question, collectionPattern, userId, totalLatencyMs, e, id = queryId)
              .attempt.map(_.toOption)
        }
        reply <- chatRegistry.addMessage(
          sessionId = session.id,
          role = "assistant",
          content = s"$ErrorReplyPrefix $errorMessage",
          queryLogId = logId
        )
      } yield (errorMessage, reply)
  }
}
