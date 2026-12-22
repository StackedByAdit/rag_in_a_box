package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.std.CountDownLatch
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.zaxxer.hikari.HikariDataSource
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.headers.Authorization
import org.http4s.server.websocket.WebSocketBuilder2
import org.llm4s.ragbox.RagboxApp
import org.llm4s.ragbox.auth._
import org.llm4s.ragbox.config.{AuthConfig, AuthMode, BasicAuthConfig, DatabaseConfig, SecurityConfig}
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.service.ConflictError
import org.llm4s.ragbox.testkit.{LogCapture, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import scala.util.Using

/** Password users on a real database: the first admin, passwords and their tokens, deletion. */
class UserAccountsSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val AdminPassword = "admin-password-123"
  private val Rounds = 30

  private val auth: AuthConfig = AuthConfig(
    mode = AuthMode.Basic,
    basic = BasicAuthConfig("admin", Some(AdminPassword)),
    oauth = None,
    jwtSecret = "jwt-secret-for-user-accounts-spec-0123456789",
    jwtSecretExplicitlySet = true,
    jwtExpiration = 3600L,
    passwordHashIterations = 1000 // fast hashing for tests
  )

  /** Run `test` against the full HTTP app built over a fresh database. */
  private def withApp[A](db: DatabaseConfig)(test: (HttpApp[IO], RagboxApp) => IO[A]): A =
    (for {
      ds <- pool(db)
      rag <- permissionService(db)
      app <- RagboxApp.resource(testConfig(db).copy(security = SecurityConfig(apiKey = None, auth = auth)), ds, rag)
    } yield app).use(app => WebSocketBuilder2[IO].flatMap(wsb => test(app.httpApp(wsb), app))).unsafeRunSync()

  private def request(method: Method, path: String, token: String, body: Json = Json.Null): Request[IO] = {
    val req = Request[IO](method, Uri.unsafeFromString(path))
      .putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))
    if (body.isNull) req else req.withEntity(body)
  }

  private def json(app: HttpApp[IO], req: Request[IO]): IO[(Status, Json)] =
    app.run(req).flatMap(r => r.as[Json].handleError(_ => Json.Null).map(r.status -> _))

  /** The status of an authenticated request with `token`. */
  private def me(app: HttpApp[IO], token: String): IO[Status] =
    app.run(request(Method.GET, "/api/v1/auth/me", token)).map(_.status)

  private def login(app: HttpApp[IO], user: String, password: String): IO[String] =
    json(app, Request[IO](Method.POST, Uri.unsafeFromString("/api/v1/auth/login"))
      .withEntity(Json.obj("username" -> user.asJson, "password" -> password.asJson)))
      .map { case (s, body) =>
        withClue(body.noSpaces)(s shouldBe Status.Ok)
        body.hcursor.get[String]("token").toOption.get
      }

  private def changePassword(app: HttpApp[IO], token: String, current: String, next: String): IO[Status] =
    app.run(request(Method.PUT, "/api/v1/auth/password", token,
      Json.obj("currentPassword" -> current.asJson, "newPassword" -> next.asJson))).map(_.status)

  private def execute(ds: HikariDataSource, sql: String): IO[Unit] =
    ConnectionPool.withConnection(ds)(conn => Using.resource(conn.createStatement())(_.execute(sql))).void

  /** Run `ios` at once, released together from a latch. */
  private def together[A](ios: List[IO[A]]): IO[List[A]] =
    CountDownLatch[IO](1).flatMap { start =>
      ios.traverse(io => (start.await *> io).start).flatMap(fibers => start.release *> fibers.traverse(_.joinWithNever))
    }

  // ---------------------------------------------------------------- first admin (#84)

  "Servers starting together on an empty database" should "all come up, with one admin" in withContainers { pg =>
    val username = "first-admin" // only this test's: suites running in parallel log to the same logger
    pool(freshDatabase(pg)).use { ds =>
      LogCapture.of(classOf[AuthService]).use { logs =>
        (1 to Rounds).toList.traverse_ { round =>
          for {
            _ <- execute(ds, "TRUNCATE users CASCADE")
            before <- logs.messages.map(_.size)
            // Each with its own ADMIN_PASSWORD, so it shows which one created the admin
            started <- together((1 to 6).toList.map { i =>
              val config = auth.copy(basic = BasicAuthConfig(username, Some(s"$AdminPassword-$i")))
              UserRegistry(ds).flatMap(AuthService(_, config)).attempt
            })
            users <- UserRegistry(ds).flatMap(_.list())
            logged <- logs.messages.map(_.drop(before))
          } yield withClue(s"round $round: ") {
            started.collect { case Left(e) => e } shouldBe empty
            users.map(u => (u.username, u.role)) shouldBe Seq((username, UserRole.Admin))
            // Only the server that created the admin says its password is the one to use
            logged.count(_.contains(s"'$username' (password from ADMIN_PASSWORD)")) shouldBe 1
          }
        }
      }
    }.unsafeRunSync()
  }

  "Creating the same user twice at once" should "succeed once and say the username exists otherwise" in withContainers { pg =>
    pool(freshDatabase(pg)).use { ds =>
      UserRegistry(ds).flatMap(AuthService(_, auth)).flatMap { service =>
        (1 to Rounds).toList.traverse_ { round =>
          together(List.fill(4)(service.createUser(s"user-$round", "a-long-password", UserRole.User))).map { results =>
            results.count(_.isRight) shouldBe 1
            results.collect { case Left(error) => error } shouldBe List.fill(3)("Username already exists")
          }
        }
      }
    }.unsafeRunSync()
  }

  // ---------------------------------------------------------------- last admin (#88)

  "Deleting the last administrator" should "be refused with 409" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      for {
        token <- login(http, "admin", AdminPassword)
        admin <- app.userRegistry.getByUsername("admin").map(_.get)
        bob <- app.authService.createUser("bob", "bob-password-123", UserRole.User).map(_.toOption.get)
        second <- app.authService.createUser("second", "second-password", UserRole.Admin).map(_.toOption.get)
        delete = (id: Int) => json(http, request(Method.DELETE, s"/api/v1/users/$id", token))
        otherAdmin <- delete(second.id)
        lastAdmin <- delete(admin.id)
        user <- delete(bob.id)
        unknown <- delete(99999)
        still <- me(http, token)
      } yield {
        otherAdmin._1 shouldBe Status.NoContent
        lastAdmin._1 shouldBe Status.Conflict
        lastAdmin._2.hcursor.get[String]("error") shouldBe Right("conflict")
        lastAdmin._2.hcursor.get[String]("message") shouldBe Right("The last administrator cannot be deleted")
        user._1 shouldBe Status.NoContent
        unknown._1 shouldBe Status.NotFound
        still shouldBe Status.Ok
      }
    }
  }

  it should "be refused when the administrators are all deleted at once" in withContainers { pg =>
    pool(freshDatabase(pg)).use { ds =>
      UserRegistry(ds).flatMap { registry =>
        (1 to Rounds).toList.traverse_ { round =>
          for {
            _ <- execute(ds, "TRUNCATE users CASCADE")
            admins <- (1 to (2 + round % 3)).toList.traverse(i => registry.create(s"admin-$i", "hash", UserRole.Admin))
            // Half the rounds in the opposite order, so the deletes also start from different rows
            results <- together((if (round % 2 == 0) admins else admins.reverse).map(a => registry.delete(a.id).attempt))
            left <- registry.list()
          } yield withClue(s"round $round: ") {
            left should have size 1
            results.count(_ == Right(true)) shouldBe admins.size - 1
            results.collect { case Left(e) => e } should matchPattern { case List(ConflictError(_)) => }
          }
        }
      }
    }.unsafeRunSync()
  }

  // ---------------------------------------------------------------- tokens and passwords (#83)

  "A JWT" should "stop working when its user changes their password" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, _) =>
      // Without pauses, so the old token, the change and the new token mostly share a second
      (1 to 5).toList.foldLeftM(AdminPassword) { (password, round) =>
        val next = s"new-password-$round"
        for {
          old <- login(http, "admin", password)
          other <- login(http, "admin", password)
          before <- me(http, other)
          changed <- changePassword(http, old, password, next)
          afterwards <- List(old, other).traverse(me(http, _))
          ws <- http.run(Request[IO](Method.GET, Uri.unsafeFromString(s"/ws?access_token=$other"))).map(_.status)
          fresh <- login(http, "admin", next).flatMap(me(http, _))
        } yield withClue(s"round $round: ") {
          before shouldBe Status.Ok
          changed shouldBe Status.Ok
          afterwards shouldBe List.fill(2)(Status.Unauthorized)
          ws shouldBe Status.Unauthorized
          fresh shouldBe Status.Ok
          next
        }
      }
    }
  }

  it should "stop working when an administrator resets the password, unlike an access token" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      for {
        admin <- login(http, "admin", AdminPassword)
        bob <- app.authService.createUser("bob", "bob-password-123", UserRole.User).map(_.toOption.get)
        old <- login(http, "bob", "bob-password-123")
        rat <- app.tokenRegistry.create("bob's", Set("query"), None, Some(bob.id), None).map(_._2)
        before <- me(http, old)
        reset <- json(http, request(Method.PUT, s"/api/v1/users/${bob.id}/password", admin, Json.obj("password" -> "bob-password-456".asJson)))
        after <- json(http, request(Method.GET, "/api/v1/auth/me", old))
        fresh <- login(http, "bob", "bob-password-456").flatMap(me(http, _))
        accessToken <- me(http, rat)
        adminStill <- me(http, admin)
      } yield {
        before shouldBe Status.Ok
        reset._1 shouldBe Status.Ok
        after._1 shouldBe Status.Unauthorized
        fresh shouldBe Status.Ok
        accessToken shouldBe Status.Ok
        adminStill shouldBe Status.Ok
      }
    }
  }

  /** A token as issued by servers before #83: without the claim about the password. */
  private def previousVersionToken(userId: Int, issuedAt: Instant): String = {
    val iat = issuedAt.getEpochSecond
    def b64(bytes: Array[Byte]) = Base64.getUrlEncoder.withoutPadding().encodeToString(bytes)
    val payload = Json.obj(
      "sub" -> userId.toString.asJson, "username" -> "admin".asJson, "role" -> "admin".asJson,
      "exp" -> (iat + 3600).asJson, "iat" -> iat.asJson,
      "iss" -> auth.jwtIssuer.asJson, "aud" -> auth.jwtAudience.asJson
    )
    val data = Seq("""{"alg":"HS256","typ":"JWT"}""", payload.noSpaces)
      .map(s => b64(s.getBytes(StandardCharsets.UTF_8))).mkString(".")
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(new SecretKeySpec(auth.jwtSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
    s"$data.${b64(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)))}"
  }

  it should "keep working after an upgrade until the user's next password change" in withContainers { pg =>
    withApp(freshDatabase(pg)) { (http, app) =>
      for {
        admin <- app.userRegistry.getByUsername("admin").map(_.get)
        old = previousVersionToken(admin.id, Instant.now().minusSeconds(60))
        upgraded <- me(http, old)
        token <- login(http, "admin", AdminPassword)
        _ <- changePassword(http, token, AdminPassword, "new-password-123")
        changed <- me(http, old)
        // Issued by a server of the previous version, still running during a rolling deploy
        rolling <- me(http, previousVersionToken(admin.id, Instant.now()))
      } yield {
        upgraded shouldBe Status.Ok
        changed shouldBe Status.Unauthorized
        rolling shouldBe Status.Ok
      }
    }
  }

  it should "keep working when a login only upgrades the password's hash" in withContainers { pg =>
    val db = freshDatabase(pg)
    withApp(db) { (http, app) =>
      for {
        admin <- app.userRegistry.getByUsername("admin").map(_.get)
        // As stored by a server configured with fewer iterations
        _ <- connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(
          _.execute(s"UPDATE users SET password_hash = '${PasswordHashing.hash(AdminPassword, 10)}'"))))
        token = app.authService.generateToken(admin)
        _ <- login(http, "admin", AdminPassword)
        upgraded <- app.userRegistry.getById(admin.id).map(_.get.passwordHash)
        still <- me(http, token)
      } yield {
        PasswordHashing.needsRehash(upgraded, auth.passwordHashIterations) shouldBe false
        still shouldBe Status.Ok
      }
    }
  }

  "A password reset" should "stand when the old password is used at the same moment" in withContainers { pg =>
    val db = freshDatabase(pg)
    pool(db).use { ds =>
      for {
        registry <- UserRegistry(ds)
        service <- AuthService(registry, auth)
        user <- service.createUser("bob", "old-password-123", UserRole.User).map(_.toOption.get)
        _ <- (1 to Rounds).toList.traverse_ { round =>
          for {
            // A weak hash, so that the login also upgrades it
            _ <- registry.updatePassword(user.id, PasswordHashing.hash("old-password-123", 900))
            logins <- together(List(
              service.resetPassword(user.id, "reset-password-123").as(None),
              service.changePassword(user.id, "old-password-123", "other-password-123").as(None),
              service.authenticate("bob", "old-password-123").map(Some(_))
            ))
            current <- registry.getById(user.id).map(_.get)
            reset <- service.authenticate("bob", "reset-password-123")
          } yield withClue(s"round $round: ") {
            reset shouldBe a[AuthResult.Success]
            logins.flatten.collect { case AuthResult.Success(_, token) => service.validateToken(token) }.foreach {
              case valid: TokenValidationResult.Valid => valid.isForCurrentPassword(current) shouldBe false
              case other => fail(s"unexpected: $other")
            }
          }
        }
      } yield ()
    }.unsafeRunSync()
  }

  "The old default admin password" should "be replaced by one of several servers starting together" in withContainers { pg =>
    val username = "old-admin" // only this test's: suites running in parallel log to the same logger
    pool(freshDatabase(pg)).use { ds =>
      LogCapture.of(classOf[AuthService]).use { logs =>
        for {
          registry <- UserRegistry(ds)
          _ <- registry.create(username, PasswordHashing.hash("admin", 1000), UserRole.Admin)
          services <- together((1 to 6).toList.map { i =>
            AuthService(registry, auth.copy(basic = BasicAuthConfig(username, Some(s"$AdminPassword-$i"))))
          })
          works <- (1 to 6).toList.traverse(i => services.head.authenticate(username, s"$AdminPassword-$i"))
          logged <- logs.messages
        } yield {
          works.count(_.isInstanceOf[AuthResult.Success]) shouldBe 1
          logged.count(m => m.contains(s"'$username'") && m.contains("has been reset to ADMIN_PASSWORD")) shouldBe 1
        }
      }
    }.unsafeRunSync()
  }
}
