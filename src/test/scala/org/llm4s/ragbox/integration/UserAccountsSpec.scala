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
    pool(freshDatabase(pg)).use { ds =>
      LogCapture.of(classOf[AuthService]).use { logs =>
        (1 to Rounds).toList.traverse_ { round =>
          for {
            _ <- execute(ds, "TRUNCATE users CASCADE")
            before <- logs.messages.map(_.size)
            // Each with its own ADMIN_PASSWORD, so it shows which one created the admin
            started <- together((1 to 6).toList.map { i =>
              val config = auth.copy(basic = BasicAuthConfig("admin", Some(s"$AdminPassword-$i")))
              UserRegistry(ds).flatMap(AuthService(_, config)).attempt
            })
            users <- UserRegistry(ds).flatMap(_.list())
            logged <- logs.messages.map(_.drop(before))
          } yield withClue(s"round $round: ") {
            started.collect { case Left(e) => e } shouldBe empty
            users.map(u => (u.username, u.role)) shouldBe Seq(("admin", UserRole.Admin))
            // Only the server that created the admin says its password is the one to use
            logged.count(_.contains("password from ADMIN_PASSWORD")) shouldBe 1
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
}
