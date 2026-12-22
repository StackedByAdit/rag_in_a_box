package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.config.{AuthConfig, AuthMode, BasicAuthConfig, DatabaseConfig, SecurityConfig}
import org.llm4s.ragbox.testkit.{FakeLLM, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.typelevel.ci.CIStringSyntax

import scala.util.Using

/**
 * Authorization (#13) through the full application stack over pgvector: admin-only endpoints,
 * filtered read paths, identity from the authenticated principal (header spoofing ignored,
 * trusted-proxy mode), and chat session ownership.
 */
class AuthorizationStackSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val ApiKey = "authz-api-key-0123456789"
  private val AdminPassword = "admin-password-123"

  private def security(trusted: Boolean = false): SecurityConfig = SecurityConfig(
    apiKey = Some(ApiKey),
    auth = AuthConfig(
      mode = AuthMode.Basic,
      basic = BasicAuthConfig("admin", Some(AdminPassword)),
      oauth = None,
      jwtSecret = "jwt-secret-for-authz-stack-spec-0123456789",
      jwtSecretExplicitlySet = true,
      jwtExpiration = 3600L,
      trustedProxyHeaders = trusted
    )
  )

  /** The app, plus JWTs for the users alice and bob (both role `user`). */
  private final case class Fixture(app: HttpApp[IO], db: DatabaseConfig, alice: String, bob: String) {
    def run(req: Request[IO]): IO[(Status, Json)] =
      app.run(req).flatMap(r => r.as[Json].handleError(_ => Json.Null).map(r.status -> _))
    def status(req: Request[IO]): IO[Status] = app.run(req).map(_.status)
  }

  private def withFixture[A](trusted: Boolean = false, permissions: Boolean = true, llm: Option[FakeLLM] = None)(test: Fixture => IO[A]): A =
    withContainers { pg =>
      val db = freshDatabase(pg)
      (for {
        ds <- pool(db)
        rag <- if (permissions) permissionService(db, llm = llm) else plainService(db, llm = llm)
        app <- RagboxApp.resource(testConfig(db, llm).copy(security = security(trusted)), ds, rag)
      } yield app).use { ragbox =>
        for {
          wsb <- WebSocketBuilder2[IO]
          http = ragbox.httpApp(wsb)
          _ <- List("alice", "bob").traverse_ { u =>
            http.run(asAdmin(post("/api/v1/users", Json.obj(
              "username" -> u.asJson, "password" -> s"$u-password".asJson, "role" -> "user".asJson))))
              .map(r => r.status shouldBe Status.Created)
          }
          alice <- login(http, "alice")
          bob <- login(http, "bob")
          result <- test(Fixture(http, db, alice, bob))
        } yield result
      }.unsafeRunSync()
    }

  private def login(app: HttpApp[IO], user: String): IO[String] =
    app.run(post("/api/v1/auth/login", Json.obj("username" -> user.asJson, "password" -> s"$user-password".asJson)))
      .flatMap(_.as[Json]).map(_.hcursor.get[String]("token").toOption.get)

  private def req(method: Method, path: String): Request[IO] = Request[IO](method, Uri.unsafeFromString(path))
  private def get(path: String): Request[IO] = req(Method.GET, path)
  private def post(path: String, body: Json): Request[IO] = req(Method.POST, path).withEntity(body)
  private def put(path: String, body: Json): Request[IO] = req(Method.PUT, path).withEntity(body)
  private def asAdmin(r: Request[IO]): Request[IO] = r.putHeaders(Header.Raw(ci"X-API-Key", ApiKey))
  private def as(token: String)(r: Request[IO]): Request[IO] =
    r.putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
  private def withUserHeaders(user: String, groups: String = "")(r: Request[IO]): Request[IO] =
    r.putHeaders(Header.Raw(ci"X-User-Id", user), Header.Raw(ci"X-Group-Ids", groups))

  /** `public` (anyone) and `secret` (alice only), each with one document about solar panels. */
  private def seed(f: Fixture): IO[Unit] =
    for {
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> "public".asJson))))
        .map(_ shouldBe Status.Created)
      _ <- f.status(asAdmin(post("/api/v1/collections", Json.obj(
        "path" -> "secret".asJson, "queryableBy" -> List("user:alice").asJson))))
        .map(_ shouldBe Status.Created)
      _ <- List("public", "secret").traverse_ { c =>
        f.status(asAdmin(put(s"/api/v1/documents/doc-$c", Json.obj(
          "content" -> s"Photovoltaic solar panels convert sunlight into electricity ($c).".asJson,
          "collection" -> c.asJson
        )))).map(_ shouldBe Status.Created)
      }
    } yield ()

  private def searchIds(f: Fixture, r: Request[IO] => Request[IO]): IO[Set[String]] =
    f.run(r(post("/api/v1/search", Json.obj("query" -> "solar panels sunlight electricity".asJson, "topK" -> 10.asJson))))
      .map { case (s, body) =>
        s shouldBe Status.Ok
        body.hcursor.downField("results").values.toList.flatten.flatMap(_.hcursor.get[String]("documentId").toOption).toSet
      }

  // ------------------------------------------------------------ admin-only endpoints

  "Admin endpoints" should "answer 403 to a non-admin user and work for an admin" in withFixture() { f =>
    val adminOnly: List[Request[IO]] = List(
      post("/api/v1/collections", Json.obj("path" -> "bobs".asJson)),
      put("/api/v1/collections/public/permissions", Json.obj("queryableBy" -> List("user:bob").asJson)),
      req(Method.DELETE, "/api/v1/collections/public"),
      post("/api/v1/principals/users", Json.obj("externalId" -> "x".asJson)),
      get("/api/v1/principals/users"),
      put("/api/v1/config/runtime", Json.obj("systemPrompt" -> "pwned".asJson)),
      get("/api/v1/config/runtime/history"),
      put("/api/v1/collections/public/config", Json.obj("strategy" -> "simple".asJson)),
      req(Method.DELETE, "/api/v1/collections/public/config"),
      post("/api/v1/experiments", Json.obj("name" -> "x".asJson)),
      get("/api/v1/experiments"),
      post("/api/v1/ingest/run", Json.obj()),
      post("/api/v1/ingest/directory", Json.obj("path" -> "/etc".asJson)),
      get("/api/v1/ingest/status"),
      req(Method.DELETE, "/api/v1/documents?all=true"),
      post("/api/v1/sync", Json.obj("keepDocumentIds" -> List.empty[String].asJson)),
      get("/api/v1/sync/status"),
      post("/api/v1/users", Json.obj("username" -> "eve".asJson, "password" -> "x".asJson)),
      get("/api/v1/users"),
      post("/api/v1/tokens", Json.obj("name" -> "x".asJson, "scopes" -> List("admin").asJson)),
      get("/api/v1/tokens"),
      get("/api/v1/visibility/stats"),
      get("/api/v1/visibility/chunks"),
      get("/api/v1/analytics/queries"),
      get("/api/v1/analytics/queries/summary"),
      get("/api/v1/analytics/suggestions")
    )
    for {
      _ <- seed(f)
      bob <- adminOnly.traverse(r => f.status(as(f.bob)(r)).map(r.method.name + " " + r.uri.renderString -> _))
      adminReads <- List("/api/v1/principals/users", "/api/v1/visibility/stats", "/api/v1/analytics/queries",
        "/api/v1/ingest/status", "/api/v1/config/runtime/history", "/api/v1/experiments", "/api/v1/users")
        .traverse(p => f.status(asAdmin(get(p))).map(p -> _))
      bobReadsRuntime <- f.status(as(f.bob)(get("/api/v1/config/runtime")))
    } yield {
      bob.filterNot(_._2 == Status.Forbidden) shouldBe empty
      adminReads.filterNot(_._2 == Status.Ok) shouldBe empty
      bobReadsRuntime shouldBe Status.Ok
    }
  }

  it should "deny access tokens without the admin scope outside their scopes" in withFixture() { f =>
    for {
      created <- f.run(asAdmin(post("/api/v1/tokens", Json.obj("name" -> "q".asJson, "scopes" -> List("query").asJson))))
      token = created._2.hcursor.get[String]("token").toOption.get
      config <- f.status(as(token)(get("/api/v1/config")))
      chunking <- f.status(as(token)(get("/api/v1/chunking/strategies")))
      collection <- f.status(as(token)(get("/api/v1/collections/public")))
      me <- f.status(as(token)(get("/api/v1/auth/me")))
    } yield {
      config shouldBe Status.Forbidden
      chunking shouldBe Status.Forbidden
      collection shouldBe Status.Forbidden
      me shouldBe Status.Ok
    }
  }

  // ------------------------------------------------------------ read filtering

  "Read paths" should "only show a user the collections and documents they may query" in withFixture() { f =>
    def collections(r: Request[IO] => Request[IO]) =
      f.run(r(get("/api/v1/collections"))).map(_._2.hcursor.get[List[String]]("collections").toOption.get.toSet)
    def documents(r: Request[IO] => Request[IO]) =
      f.run(r(get("/api/v1/documents"))).map(_._2.hcursor.downField("documents").values.toList.flatten
        .flatMap(_.hcursor.get[String]("id").toOption).toSet)
    for {
      _ <- seed(f)
      bobCollections <- collections(as(f.bob))
      aliceCollections <- collections(as(f.alice))
      adminCollections <- collections(asAdmin)
      bobDocs <- documents(as(f.bob))
      aliceDocs <- documents(as(f.alice))
      bobGetsSecretDoc <- f.status(as(f.bob)(get("/api/v1/documents/doc-secret")))
      bobGetsSecretCollection <- f.status(as(f.bob)(get("/api/v1/collections/secret")))
      aliceGetsSecretCollection <- f.status(as(f.alice)(get("/api/v1/collections/secret")))
      bobWritesSecret <- f.status(as(f.bob)(put("/api/v1/documents/doc-bob", Json.obj(
        "content" -> "bob was here".asJson, "collection" -> "secret".asJson))))
      bobDeletesSecret <- f.status(as(f.bob)(req(Method.DELETE, "/api/v1/documents/doc-secret")))
      bobAccessible <- f.run(as(f.bob)(get("/api/v1/collections/accessible")))
      bobSearch <- searchIds(f, as(f.bob))
      aliceSearch <- searchIds(f, as(f.alice))
    } yield {
      bobCollections should contain("public")
      bobCollections should not contain "secret"
      aliceCollections should contain("secret")
      adminCollections should contain allOf ("public", "secret")
      bobDocs shouldBe Set("doc-public")
      aliceDocs shouldBe Set("doc-public", "doc-secret")
      bobGetsSecretDoc shouldBe Status.NotFound
      bobGetsSecretCollection shouldBe Status.NotFound
      aliceGetsSecretCollection shouldBe Status.Ok
      bobWritesSecret shouldBe Status.Forbidden
      bobDeletesSecret shouldBe Status.Forbidden
      bobAccessible._2.hcursor.downField("collections").values.toList.flatten
        .flatMap(_.hcursor.get[String]("path").toOption) should not contain "secret"
      bobSearch shouldBe Set("doc-public")
      aliceSearch shouldBe Set("doc-public", "doc-secret")
    }
  }

  // ------------------------------------------------------------ document readers (readableBy)

  /**
   * Documents about solar panels: in `shared` (anyone may query it) `open` (no readers named),
   * `for-alice` and `for-hr`; in `closed/child`, which names bob but is below a collection only
   * alice may query, `under-closed` naming bob.
   */
  private def seedReaders(f: Fixture): IO[Unit] = {
    def collection(path: String, more: (String, Json)*) =
      f.status(asAdmin(post("/api/v1/collections", Json.obj(("path" -> path.asJson) +: more*)))).map(_ shouldBe Status.Created)
    def document(id: String, collection: String, readers: String*) =
      f.status(asAdmin(put(s"/api/v1/documents/$id", solar(collection, readers*)))).map(_ shouldBe Status.Created)
    collection("shared") *>
      collection("closed", "queryableBy" -> List("user:alice").asJson, "isLeaf" -> false.asJson) *>
      collection("closed/child", "queryableBy" -> List("user:bob").asJson) *>
      document("open", "shared") *>
      document("for-alice", "shared", "user:alice") *>
      document("for-hr", "shared", "group:hr") *>
      document("under-closed", "closed/child", "user:bob").void
  }

  private def solar(collection: String, readers: String*): Json = Json.obj(
    "content" -> "Photovoltaic solar panels convert sunlight into electricity.".asJson,
    "collection" -> collection.asJson,
    "readableBy" -> readers.asJson
  )

  private val seededIds = List("open", "for-alice", "for-hr", "under-closed")

  /** The ids `GET /documents` lists and its `total`. */
  private def listed(f: Fixture, r: Request[IO] => Request[IO], query: String = ""): IO[(Set[String], Int)] =
    f.run(r(get(s"/api/v1/documents$query"))).map { case (_, body) =>
      val ids = body.hcursor.downField("documents").values.toList.flatten.flatMap(_.hcursor.get[String]("id").toOption)
      (ids.toSet, body.hcursor.get[Int]("total").toOption.get)
    }

  private def tokenFor(f: Fixture, body: (String, Json)*): IO[String] =
    f.run(asAdmin(post("/api/v1/tokens", Json.obj(("name" -> "t".asJson) +: body*))))
      .map(_._2.hcursor.get[String]("token").toOption.get)

  "A document's readableBy" should "decide who can get and list it, exactly as it decides who finds it" in
    withFixture(trusted = true) { f =>
      for {
        _ <- seedReaders(f)
        token <- tokenFor(f, "scopes" -> List("documents:read", "query").asJson)
        callers = List[(String, Request[IO] => Request[IO], Set[String])](
          ("alice", as(f.alice), Set("open", "for-alice")),
          ("carol of hr", r => withUserHeaders("carol", "hr")(asAdmin(r)), Set("open", "for-hr")),
          ("bob", as(f.bob), Set("open")),
          ("admin", asAdmin, seededIds.toSet),
          ("token", as(token), seededIds.toSet)
        )
        results <- callers.traverse { case (name, r, expected) =>
          for {
            found <- searchIds(f, r)
            list <- listed(f, r)
            gets <- seededIds.traverse(id => f.status(r(get(s"/api/v1/documents/$id"))).map(id -> _))
          } yield (name, expected, found, list, gets)
        }
        unreadable <- f.run(as(f.bob)(get("/api/v1/documents/for-alice")))
        unknown <- f.run(as(f.bob)(get("/api/v1/documents/no-such")))
        bobSearches <- listed(f, as(f.bob), "?search=for-alice")
        bobPages <- listed(f, as(f.bob), "?collection=shared&pageSize=1")
      } yield {
        results.foreach { case (name, expected, found, list, gets) =>
          withClue(s"$name: ") {
            found shouldBe expected
            list shouldBe (expected, expected.size)
            gets.collect { case (id, Status.Ok) => id }.toSet shouldBe expected
            gets.map(_._2).toSet.subsetOf(Set(Status.Ok, Status.NotFound)) shouldBe true
          }
        }
        // Indistinguishable from an id that does not exist
        unreadable._1 shouldBe Status.NotFound
        unreadable._2.noSpaces.replace("for-alice", "no-such") shouldBe unknown._2.noSpaces
        bobSearches shouldBe (Set.empty, 0)
        bobPages shouldBe (Set("open"), 1)
      }
    }

  it should "keep everyone else from changing or deleting it" in withFixture() { f =>
    def delete(ids: String*) = req(Method.DELETE, "/api/v1/documents").withEntity(Json.obj("documentIds" -> ids.asJson))
    def dryRun(ids: String*) =
      req(Method.DELETE, "/api/v1/documents").withEntity(Json.obj("documentIds" -> ids.asJson, "dryRun" -> true.asJson))
    for {
      _ <- seedReaders(f)
      before <- f.run(asAdmin(get("/api/v1/documents/for-alice")))
      refused <- List(
        req(Method.DELETE, "/api/v1/documents/for-alice"),
        delete("open", "for-alice"),
        dryRun("for-alice"),
        put("/api/v1/documents/for-alice", solar("shared")),
        put("/api/v1/documents/for-alice", solar("shared", "user:alice")),
        put("/api/v1/documents/for-alice", solar("shared", "user:bob")),
        put("/api/v1/documents/for-alice", Json.obj("content" -> "bob was here".asJson)),
        // The same answer for a document in a collection bob may not query
        put("/api/v1/documents/under-closed", solar("shared", "user:bob")),
        req(Method.DELETE, "/api/v1/documents/under-closed")
      ).traverse(r => f.run(as(f.bob)(r)))
      after <- f.run(asAdmin(get("/api/v1/documents/for-alice")))
      all <- listed(f, asAdmin)
      aliceFinds <- searchIds(f, as(f.alice))
      bobFinds <- searchIds(f, as(f.bob))
    } yield {
      refused.map(_._1).toSet shouldBe Set(Status.Forbidden)
      refused.map(_._2.hcursor.get[String]("message").toOption.get).toSet shouldBe
        Set("Not allowed to use document 'for-alice'", "Not allowed to use document 'under-closed'")
      after shouldBe before
      all shouldBe (seededIds.toSet, seededIds.size)
      aliceFinds shouldBe Set("open", "for-alice")
      bobFinds shouldBe Set("open")
    }
  }

  it should "let readers, administrators and tokens change the document and its readers" in withFixture() { f =>
    def getAs(user: String, id: String) = f.status(as(user)(get(s"/api/v1/documents/$id")))
    for {
      _ <- seedReaders(f)
      token <- tokenFor(f, "scopes" -> List("documents:write").asJson, "collections" -> List("shared").asJson)
      aliceShares <- f.status(as(f.alice)(put("/api/v1/documents/for-alice", solar("shared", "user:alice", "user:bob"))))
      bobReads <- getAs(f.bob, "for-alice")
      bobLeaves <- f.status(as(f.bob)(put("/api/v1/documents/for-alice", solar("shared", "user:alice"))))
      bobReadsAgain <- getAs(f.bob, "for-alice")
      aliceDeletes <- f.status(as(f.alice)(req(Method.DELETE, "/api/v1/documents/for-alice")))
      bobDeletesOpen <- f.status(as(f.bob)(req(Method.DELETE, "/api/v1/documents/open")))
      tokenDeletes <- f.status(as(token)(req(Method.DELETE, "/api/v1/documents/for-hr")))
      tokenElsewhere <- f.status(as(token)(req(Method.DELETE, "/api/v1/documents/under-closed")))
      left <- listed(f, asAdmin)
    } yield {
      aliceShares shouldBe Status.Ok
      bobReads shouldBe Status.Ok
      bobLeaves shouldBe Status.Ok
      bobReadsAgain shouldBe Status.NotFound
      aliceDeletes shouldBe Status.NoContent
      bobDeletesOpen shouldBe Status.NoContent
      tokenDeletes shouldBe Status.NoContent
      tokenElsewhere shouldBe Status.Forbidden
      left shouldBe (Set("under-closed"), 1)
    }
  }

  it should "keep a removed reader out when the update stops after the vectors are written" in withFixture() { f =>
    def execute(sql: String) =
      connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql)))).void
    val path = "/api/v1/documents/shared-by-two"
    for {
      _ <- seedReaders(f)
      _ <- f.status(asAdmin(put(path, solar("shared", "user:alice", "user:bob")))).map(_ shouldBe Status.Created)
      bobBefore <- f.status(as(f.bob)(get(path)))
      _ <- execute("ALTER TABLE chunk_registry RENAME TO chunk_registry_gone")
      update <- f.status(asAdmin(put(path, solar("shared", "user:alice"))))
      _ <- execute("ALTER TABLE chunk_registry_gone RENAME TO chunk_registry")
      bobFinds <- searchIds(f, as(f.bob))
      bobGets <- f.status(as(f.bob)(get(path)))
      bobChanges <- f.status(as(f.bob)(put(path, solar("shared", "user:bob"))))
      bobDeletes <- f.status(as(f.bob)(req(Method.DELETE, path)))
      aliceGets <- f.status(as(f.alice)(get(path)))
      aliceRetries <- f.status(as(f.alice)(put(path, solar("shared", "user:alice"))))
    } yield {
      bobBefore shouldBe Status.Ok
      update shouldBe Status.InternalServerError
      bobFinds should not contain "shared-by-two"
      (bobGets, bobChanges, bobDeletes) shouldBe (Status.NotFound, Status.Forbidden, Status.Forbidden)
      (aliceGets, aliceRetries) shouldBe (Status.Ok, Status.Ok)
    }
  }

  // ------------------------------------------------------------ statistics and collection configs

  /** What `GET /stats` answers: documents, chunks, vectors, and each collection's documents and chunks. */
  private type Counts = (Int, Int, Int, Map[String, (Int, Int)])

  private def stats(f: Fixture, r: Request[IO] => Request[IO]): IO[Counts] =
    f.run(r(get("/api/v1/stats"))).map { case (status, body) =>
      status shouldBe Status.Ok
      val c = body.hcursor
      def int(key: String) = c.get[Int](key).toOption.get
      val collections = c.downField("collections").values.toList.flatten.map(_.hcursor)
        .map(x => x.get[String]("name").toOption.get -> (x.get[Int]("documentCount").toOption.get, x.get[Int]("chunkCount").toOption.get))
      (int("documentCount"), int("chunkCount"), int("vectorCount"), collections.toMap)
    }

  "Statistics" should "count only the documents the caller may read, in the collections they may use" in withFixture() { f =>
    val everything: Counts = (4, 4, 4, Map("shared" -> (3, 3), "closed/child" -> (1, 1)))
    def restricted(scope: String, collection: String) =
      tokenFor(f, "scopes" -> List(scope).asJson, "collections" -> List(collection).asJson)
    def syncStatus(token: String) = f.run(as(token)(get("/api/v1/sync/status"))).map { case (_, body) =>
      (body.hcursor.get[Int]("documentCount").toOption.get, body.hcursor.get[Int]("chunkCount").toOption.get)
    }
    for {
      _ <- seedReaders(f)
      bob <- stats(f, as(f.bob))
      alice <- stats(f, as(f.alice))
      admin <- stats(f, asAdmin)
      token <- tokenFor(f, "scopes" -> List("documents:read").asJson).flatMap(t => stats(f, as(t)))
      closedToken <- restricted("documents:read", "closed").flatMap(t => stats(f, as(t)))
      otherToken <- restricted("documents:read", "other").flatMap(t => stats(f, as(t)))
      closedSync <- restricted("sync:read", "closed").flatMap(syncStatus)
      anySync <- tokenFor(f, "scopes" -> List("sync:read").asJson).flatMap(syncStatus)
    } yield {
      bob shouldBe (1, 1, 1, Map("shared" -> (1, 1)))
      alice shouldBe (2, 2, 2, Map("shared" -> (2, 2)))
      admin shouldBe everything
      token shouldBe everything
      closedToken shouldBe (1, 1, 1, Map("closed/child" -> (1, 1)))
      otherToken shouldBe (0, 0, 0, Map.empty)
      closedSync shouldBe (1, 1)
      anySync shouldBe (4, 4)
    }
  }

  it should "be complete for users without permissions, and limited for a restricted token" in withFixture(permissions = false) { f =>
    for {
      _ <- List("a", "b").traverse_(c => f.status(asAdmin(put(s"/api/v1/documents/doc-$c", solar(c)))).map(_ shouldBe Status.Created))
      bob <- stats(f, as(f.bob))
      token <- tokenFor(f, "scopes" -> List("documents:read").asJson, "collections" -> List("a").asJson)
      limited <- stats(f, as(token))
      bobConfig <- f.status(as(f.bob)(get("/api/v1/collections/unknown/config")))
    } yield {
      bob shouldBe (2, 2, 2, Map("a" -> (1, 1), "b" -> (1, 1)))
      limited shouldBe (1, 1, 1, Map("a" -> (1, 1)))
      bobConfig shouldBe Status.Ok
    }
  }

  "Collection configs" should "not tell a user that a collection they may not query exists" in withFixture() { f =>
    def configs(r: Request[IO] => Request[IO]) = f.run(r(get("/api/v1/collections/configs"))).map(
      _._2.hcursor.downField("collections").values.toList.flatten.map(_.hcursor)
        .map(c => c.get[String]("collection").toOption.get -> c.get[Int]("documentCount").toOption.get).toMap)
    def config(name: String) = get(s"/api/v1/collections/$name/config")
    def preview(name: String) = post(s"/api/v1/collections/$name/config/preview", Json.obj("filename" -> "a.md".asJson))
    // configured only: chunking settings, but neither documents nor a collection
    val hidden = List("closed", "closed/child", "configured-only")
    for {
      _ <- seedReaders(f)
      _ <- ("shared" :: hidden).traverse_(c =>
        f.status(asAdmin(put(s"/api/v1/collections/$c/config", Json.obj("strategy" -> "markdown".asJson)))).map(_ shouldBe Status.Ok))
      bobConfigs <- configs(as(f.bob))
      adminConfigs <- configs(asAdmin)
      bobShared <- f.run(as(f.bob)(config("shared")))
      bobSharedPreview <- f.status(as(f.bob)(preview("shared")))
      unknown <- List(config("unknown"), preview("unknown")).traverse(r => f.run(as(f.bob)(r)))
      bobHidden <- hidden.traverse(c => List(config(c), preview(c)).traverse(r => f.run(as(f.bob)(r))).map(c -> _))
      adminHidden <- ("unknown" :: hidden).flatTraverse(c => List(config(c), preview(c)).traverse(r => f.status(asAdmin(r))))
    } yield {
      bobConfigs shouldBe Map("shared" -> 1)
      adminConfigs shouldBe Map("shared" -> 3, "closed/child" -> 1)
      bobShared._1 shouldBe Status.Ok
      bobShared._2.hcursor.get[Int]("documentCount") shouldBe Right(1)
      bobSharedPreview shouldBe Status.Ok
      unknown.map(_._1).toSet shouldBe Set(Status.NotFound)
      bobHidden.foreach { case (name, responses) =>
        responses.map { case (s, body) => s -> body.noSpaces.replace(name, "unknown") } shouldBe unknown.map { case (s, body) => s -> body.noSpaces }
      }
      adminHidden.toSet shouldBe Set(Status.Ok)
    }
  }

  // ------------------------------------------------------------ collection-restricted tokens (#118)

  /**
   * Search, query and chat, streamed or not, over collection `a` as `token`: each one's status and
   * body. `a` and `b` hold one document each. The chat session is the token's own, stored directly
   * so that it exists even where the token may not create one.
   */
  private def retrieveFromA(f: Fixture, token: String): IO[List[(String, Status, String)]] = {
    val question = "solar panels sunlight electricity"
    val query = Json.obj("question" -> question.asJson, "collection" -> "a".asJson)
    val message = Json.obj("content" -> question.asJson)
    for {
      _ <- List("a", "b").traverse_(c => f.status(asAdmin(put(s"/api/v1/documents/doc-$c", Json.obj(
        "content" -> s"Photovoltaic solar panels convert sunlight into electricity (only in $c).".asJson,
        "collection" -> c.asJson)))).map(_ shouldBe Status.Created))
      owner <- f.run(as(token)(get("/api/v1/auth/me"))).map(_._2.hcursor.get[String]("id").toOption.get)
      _ <- connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(
        s"INSERT INTO chat_sessions (id, title, collection_pattern, message_count, is_archived, owner_id) VALUES ('chat-a', 't', 'a', 0, FALSE, '$owner')"
      ))))
      answers <- List(
        post("/api/v1/search", Json.obj("query" -> question.asJson, "collection" -> "a".asJson)),
        post("/api/v1/query", query),
        post("/api/v1/query/stream", query),
        post("/api/v1/chat/sessions/chat-a/messages", message),
        post("/api/v1/chat/sessions/chat-a/messages/stream", message)
      ).traverse(r => f.app.run(as(token)(r)).flatMap(resp => resp.bodyText.compile.string.map((r.uri.renderString, resp.status, _))))
    } yield answers
  }

  private val queryA = Seq("scopes" -> List("query").asJson, "collections" -> List("a").asJson)

  "A collection-restricted token" should "be refused search, query and chat without permission mode" in {
    val llm = FakeLLM()
    withFixture(permissions = false, llm = Some(llm)) { f =>
      for {
        token <- tokenFor(f, queryA*)
        answers <- retrieveFromA(f, token)
        messages <- f.run(asAdmin(get("/api/v1/chat/sessions/chat-a")))
      } yield {
        answers.filterNot(_._2 == Status.Forbidden) shouldBe empty
        answers.foreach { case (_, _, body) =>
          val error = io.circe.parser.parse(body).toOption.get.hcursor
          error.get[String]("error") shouldBe Right("forbidden")
          error.get[String]("message").toOption.get should include("permission mode")
        }
        messages._2.hcursor.downField("messages").values.map(_.size) shouldBe Some(0)
        llm.requests shouldBe empty
      }
    }
  }

  it should "find only its collections' documents in permission mode" in
    withFixture(llm = Some(FakeLLM())) { f =>
      for {
        _ <- List("a", "b").traverse_(c =>
          f.status(asAdmin(post("/api/v1/collections", Json.obj("path" -> c.asJson)))).map(_ shouldBe Status.Created))
        token <- tokenFor(f, queryA*)
        answers <- retrieveFromA(f, token)
      } yield answers.foreach { case (path, status, body) =>
        withClue(s"$path: $body: ") {
          status shouldBe Status.Ok
          body should include("only in a")
          body should not include "only in b"
        }
      }
    }

  "An unrestricted token" should "still search, query and chat over everything without permission mode" in
    withFixture(permissions = false, llm = Some(FakeLLM())) { f =>
      for {
        token <- tokenFor(f, "scopes" -> List("query").asJson)
        answers <- retrieveFromA(f, token)
      } yield answers.foreach { case (path, status, body) =>
        withClue(s"$path: $body: ") {
          status shouldBe Status.Ok
          body should include("only in a")
          body should include("only in b")
        }
      }
    }

  // ------------------------------------------------------------ identity headers

  "Identity headers" should "be ignored unless trusted-proxy mode is on" in withFixture() { f =>
    for {
      _ <- seed(f)
      bobAsAlice <- searchIds(f, r => withUserHeaders("alice")(as(f.bob)(r)))
      bobMe <- f.run(withUserHeaders("alice")(as(f.bob)(get("/api/v1/auth/me"))))
      keyAsBob <- f.run(withUserHeaders("bob")(asAdmin(get("/api/v1/auth/me"))))
      keySearch <- searchIds(f, r => withUserHeaders("bob")(asAdmin(r)))
      bobAdminHeader <- f.status(as(f.bob)(get("/api/v1/users").putHeaders(Header.Raw(ci"X-Admin", "true"))))
    } yield {
      bobAsAlice shouldBe Set("doc-public")
      bobMe._2.hcursor.get[String]("id") shouldBe Right("user:bob")
      keyAsBob._2.hcursor.get[String]("authMethod") shouldBe Right("api-key")
      keyAsBob._2.hcursor.get[Boolean]("isAdmin") shouldBe Right(true)
      keySearch shouldBe Set("doc-public", "doc-secret")
      bobAdminHeader shouldBe Status.Forbidden
    }
  }

  it should "let an admin credential act for an end user in trusted-proxy mode" in withFixture(trusted = true) { f =>
    for {
      _ <- seed(f)
      proxiedBob <- f.run(withUserHeaders("bob")(asAdmin(get("/api/v1/auth/me"))))
      proxiedBobSearch <- searchIds(f, r => withUserHeaders("bob")(asAdmin(r)))
      proxiedAliceSearch <- searchIds(f, r => withUserHeaders("alice")(asAdmin(r)))
      proxiedBobAdmin <- f.status(withUserHeaders("bob")(asAdmin(get("/api/v1/users"))))
      // A non-admin credential can never assert another identity
      bobAsAlice <- searchIds(f, r => withUserHeaders("alice")(as(f.bob)(r)))
      noHeaders <- searchIds(f, asAdmin)
    } yield {
      proxiedBob._2.hcursor.get[String]("id") shouldBe Right("user:bob")
      proxiedBob._2.hcursor.get[Boolean]("isAdmin") shouldBe Right(false)
      proxiedBobSearch shouldBe Set("doc-public")
      proxiedAliceSearch shouldBe Set("doc-public", "doc-secret")
      proxiedBobAdmin shouldBe Status.Forbidden
      bobAsAlice shouldBe Set("doc-public")
      noHeaders shouldBe Set("doc-public", "doc-secret")
    }
  }

  // ------------------------------------------------------------ chat ownership

  "Chat sessions" should "be visible and usable only by their owner and administrators" in withFixture() { f =>
    def sessionIds(r: Request[IO] => Request[IO]): IO[Set[String]] =
      f.run(r(get("/api/v1/chat/sessions"))).map(_._2.hcursor.downField("sessions").values.toList.flatten
        .flatMap(_.hcursor.get[String]("id").toOption).toSet)
    for {
      created <- f.run(as(f.bob)(post("/api/v1/chat/sessions", Json.obj("title" -> "bob's chat".asJson))))
      bobSession = created._2.hcursor.downField("session").get[String]("id").toOption.get
      owner = created._2.hcursor.downField("session").get[String]("ownerId").toOption
      // A session from before owners existed (owner_id NULL)
      _ <- connect(f.db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(
        "INSERT INTO chat_sessions (id, title, collection_pattern, message_count, is_archived) VALUES ('chat-legacy', 'old', '*', 0, FALSE)"
      ))))
      bobList <- sessionIds(as(f.bob))
      aliceList <- sessionIds(as(f.alice))
      adminList <- sessionIds(asAdmin)
      aliceGet <- f.status(as(f.alice)(get(s"/api/v1/chat/sessions/$bobSession")))
      alicePut <- f.status(as(f.alice)(put(s"/api/v1/chat/sessions/$bobSession", Json.obj("title" -> "mine".asJson))))
      alicePost <- f.status(as(f.alice)(post(s"/api/v1/chat/sessions/$bobSession/messages", Json.obj("content" -> "hi".asJson))))
      aliceDelete <- f.status(as(f.alice)(req(Method.DELETE, s"/api/v1/chat/sessions/$bobSession")))
      bobLegacy <- f.status(as(f.bob)(get("/api/v1/chat/sessions/chat-legacy")))
      adminLegacy <- f.status(asAdmin(get("/api/v1/chat/sessions/chat-legacy")))
      bobGet <- f.status(as(f.bob)(get(s"/api/v1/chat/sessions/$bobSession")))
      bobEmpty <- f.status(as(f.bob)(post(s"/api/v1/chat/sessions/$bobSession/messages", Json.obj("content" -> "   ".asJson))))
      bobTooLong <- f.status(as(f.bob)(post(s"/api/v1/chat/sessions/$bobSession/messages", Json.obj("content" -> ("x" * 20000).asJson))))
      bobDelete <- f.status(as(f.bob)(req(Method.DELETE, s"/api/v1/chat/sessions/$bobSession")))
    } yield {
      owner shouldBe Some("user:bob")
      bobList shouldBe Set(bobSession)
      aliceList shouldBe empty
      adminList shouldBe Set(bobSession, "chat-legacy")
      aliceGet shouldBe Status.NotFound
      alicePut shouldBe Status.NotFound
      alicePost shouldBe Status.NotFound
      aliceDelete shouldBe Status.NotFound
      bobLegacy shouldBe Status.NotFound
      adminLegacy shouldBe Status.Ok
      bobGet shouldBe Status.Ok
      bobEmpty shouldBe Status.BadRequest
      bobTooLong shouldBe Status.BadRequest
      bobDelete shouldBe Status.Ok
    }
  }
}
