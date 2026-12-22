package org.llm4s.ragbox.integration

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import io.circe.Json
import io.circe.syntax._
import org.http4s._
import org.http4s.circe._
import org.http4s.implicits._
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.auth.{PermissionContext, Principal}
import org.llm4s.ragbox.model.{DocumentInfo, DocumentListResponse}
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.routes.DocumentRoutes
import org.llm4s.ragbox.service.{DocumentIngestion, RAGService}
import org.llm4s.ragbox.testkit.{DocumentListing, PgVectorFixture, TestAuth}
import org.llm4s.ragbox.testkit.TestAuth.asPrincipal
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.Instant
import scala.util.Random

/**
 * `GET /api/v1/documents` over a real database: its SQL gives exactly what filtering the whole
 * registry in memory gives, for every kind of caller.
 */
class DocumentListingSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val Moving = DocumentIngestion.MovingCollection

  /** Look-alikes: `eng` / `engineering`, and names that are LIKE patterns matching others. */
  private val Collections = Seq(
    None, Some("default"), Some("eng"), Some("eng/api"), Some("engineering"), Some("hr"), Some(Moving),
    Some("a%"), Some("a%/x"), Some("abc/x"), Some("a_"), Some("a_/x"), Some("ab/x"), Some("a\\"), Some("a\\/x")
  )

  private val Words = Seq("Report", "report", "REPORT 100%", "100 percent", "a_b", "axb", "c:\\dir", "Été", "été", "notes")

  private def generate(count: Int, principals: Seq[Int]): Seq[DocumentEntry] = {
    val random = new Random(85)
    def pick[A](values: Seq[A]): A = values(random.nextInt(values.size))
    val start = Instant.parse("2026-01-01T00:00:00Z")
    (1 to count).map { i =>
      // Few distinct times, some in the same millisecond, so many documents tie and the id decides
      val updated = start.plusSeconds(random.nextInt(8).toLong).plusNanos(random.nextInt(4) * 1000L)
      DocumentEntry(
        documentId = s"${pick(Seq("doc-", "Doc", "doc_", "é", "zz/"))}$i",
        contentHash = s"hash-$i",
        chunkCount = i % 7,
        metadata = Seq("filename", "title", "other").filter(_ => random.nextBoolean()).map(_ -> s"${pick(Words)} $i").toMap ++
          Option.when(random.nextInt(4) == 0)("collection" -> pick(Seq("eng", "from-metadata"))),
        collection = pick(Collections),
        indexedAt = start,
        updatedAt = updated,
        readableBy = pick(Seq(Set.empty[Int], Set.empty[Int], Set(0)) ++ principals.map(Set(_)) :+ principals.toSet)
      )
    }
  }

  private def get(service: RAGService, caller: Principal, params: Map[String, String]): IO[(Status, Json)] =
    DocumentRoutes.routes(service).asPrincipal(caller).orNotFound
      .run(Request[IO](Method.GET, uri"/api/v1/documents".withQueryParams(params)))
      .flatMap(r => r.as[Json].map(r.status -> _))

  /** The response the listing gave when it filtered `entries` in memory. */
  private def expected(
    entries: Seq[DocumentEntry],
    admits: DocumentEntry => Boolean,
    collection: Option[String],
    search: Option[String],
    page: Int,
    pageSize: Int
  ): Json = {
    val all = DocumentListing.list(entries, admits, collection.map(_.trim).filter(_.nonEmpty), search.map(_.trim).filter(_.nonEmpty))
    val offset = (page - 1) * pageSize
    val shown = all.slice(offset, offset + pageSize)
    DocumentListResponse(
      documents = shown.map(e => DocumentInfo(
        id = e.documentId, filename = e.metadata.getOrElse("filename", e.documentId), chunkCount = e.chunkCount,
        metadata = e.metadata, createdAt = Some(e.indexedAt),
        collection = e.collection.orElse(e.metadata.get("collection")), updatedAt = Some(e.updatedAt)
      )),
      total = all.size, page = page, pageSize = pageSize, hasMore = offset + shown.size < all.size
    ).asJson
  }

  private val CollectionFilters = Seq(None, Some("eng"), Some(" eng "), Some("a%"), Some("default"), Some("from-metadata"), Some(Moving), Some(""))
  private val Searches =
    Seq(None, Some("report"), Some(" REPORT 1 "), Some("%"), Some("_"), Some("\\"), Some("a_b"), Some("É"), Some("doc-1"), Some("no such"), Some(" "))
  private val Pages = Seq((1, 50), (1, 7), (2, 7), (3, 40), (40, 50))

  /** Compare every combination of filter, search and page for `caller`, who may see what `admits` admits. */
  private def compare(service: RAGService, entries: Seq[DocumentEntry], caller: Principal, admits: DocumentEntry => Boolean): IO[Unit] =
    (for {
      collection <- CollectionFilters
      search <- Searches
      (page, pageSize) <- Pages
    } yield (collection, search, page, pageSize)).toList.traverse_ { case (collection, search, page, pageSize) =>
      val params = Map("page" -> page.toString, "pageSize" -> pageSize.toString) ++
        collection.map("collection" -> _) ++ search.map("search" -> _)
      get(service, caller, params).map { case (status, body) =>
        withClue(s"${caller.id} ${caller.collections} $params: ") {
          status shouldBe Status.Ok
          body shouldBe expected(entries, admits, collection, search, page, pageSize)
        }
      }
    }

  private def collectionOf(e: DocumentEntry): String = e.collection.getOrElse("default")

  /** The rule for access tokens, written out: the collections of the restriction and those below them. */
  private def tokenAdmits(restriction: Set[String])(e: DocumentEntry): Boolean =
    restriction.exists(a => collectionOf(e) == a || collectionOf(e).startsWith(a + "/"))

  private val tokens = Seq(
    Set("eng"), Set("eng/api"), Set("a%"), Set("a_"), Set("a\\"), Set("a"), Set("default", "hr"), Set.empty[String]
  )

  "GET /api/v1/documents in permission mode" should "list what filtering in memory did, for every caller" in withContainers { pg =>
    permissionService(freshDatabase(pg)).use { service =>
      val collections = service.collections.get
      val principals = service.principals.get
      val alice = TestAuth.user("alice", Set("staff"))
      val bob = TestAuth.user("bob")
      for {
        aliceAuth <- PermissionContext.authorization(alice, principals)
        bobAuth <- PermissionContext.authorization(bob, principals)
        ids = (aliceAuth.asSeq ++ bobAuth.asSeq).filter(_ > 0).distinct
        aliceId <- IO(principals.getOrCreate(ExternalPrincipal.User("alice")).toOption.get)
        // hr is alice's; engineering is not a collection anyone was given access to by being registered
        _ <- IO.blocking {
          Seq("eng" -> Set.empty[PrincipalId], "eng/api" -> Set(aliceId), "hr" -> Set(aliceId)).foreach { case (path, readers) =>
            collections.create(CollectionConfig(CollectionPath.unsafe(path), queryableBy = readers)).fold(e => fail(e.message), identity)
          }
        }
        entries = generate(400, ids)
        _ <- entries.toList.traverse_(service.getDocumentRegistry.put)
        users <- List(alice -> aliceAuth, bob -> bobAuth).traverse { case (user, auth) =>
          IO.blocking(collections.findAccessible(auth, CollectionPattern.All).toOption.get.map(_.path.value).toSet).map { accessible =>
            user -> ((e: DocumentEntry) =>
              accessible.contains(collectionOf(e)) && (e.readableBy.isEmpty || auth.asSeq.exists(e.readableBy.contains)))
          }
        }
        callers = List[(Principal, DocumentEntry => Boolean)](
          TestAuth.Admin -> (_ => true),
          TestAuth.token(Set("documents:read")) -> (_ => true)
        ) ++ users ++ tokens.map(t => TestAuth.token(Set("documents:read"), Some(t)) -> tokenAdmits(t))
        // The data tells the callers apart
        _ = users.map { case (_, admits) => entries.count(admits) }.foreach { n => n should (be > 20 and be < 200) }
        _ = entries.count(users(0)._2) should be > entries.count(users(1)._2)
        _ <- callers.traverse_ { case (caller, admits) => compare(service, entries, caller, admits) }
        // A document being moved is nobody's but an administrator's
        moving <- callers.traverse { case (caller, _) => get(service, caller, Map("collection" -> Moving)).map(_._2.hcursor.get[Int]("total")) }
      } yield {
        moving.take(2).foreach(_ shouldBe Right(entries.count(_.collection.contains(Moving))))
        moving.drop(2).distinct shouldBe List(Right(0))
      }
    }.unsafeRunSync()
  }

  "GET /api/v1/documents without permission mode" should "list everything to users, and to tokens their collections" in withContainers { pg =>
    plainService(freshDatabase(pg)).use { service =>
      val entries = generate(200, Seq(1, 2))
      for {
        _ <- entries.toList.traverse_(service.getDocumentRegistry.put)
        _ <- compare(service, entries, TestAuth.user("bob"), _ => true)
        _ <- compare(service, entries, TestAuth.token(Set("documents:read"), Some(Set("eng"))), tokenAdmits(Set("eng")))
      } yield ()
    }.unsafeRunSync()
  }

  "Paging through GET /api/v1/documents" should "show every document once, and nothing past the end" in withContainers { pg =>
    plainService(freshDatabase(pg)).use { service =>
      val entries = generate(100, Seq(1))
      for {
        _ <- entries.toList.traverse_(service.getDocumentRegistry.put)
        pages <- (1 to 15).toList.traverse(p => get(service, TestAuth.Admin, Map("page" -> p.toString, "pageSize" -> "7")))
        last <- get(service, TestAuth.Admin, Map("page" -> Int.MaxValue.toString, "pageSize" -> "500"))
        nul <- List("search", "collection").traverse(p => get(service, TestAuth.Admin, Map(p -> "a\u0000b")))
      } yield {
        pages.flatMap(_._2.hcursor.downField("documents").values.get).flatMap(_.hcursor.get[String]("id").toOption) should
          contain theSameElementsAs entries.map(_.documentId)
        (last +: nul).foreach { case (status, body) =>
          status shouldBe Status.Ok
          body.hcursor.downField("documents").values.map(_.size) shouldBe Some(0)
          body.hcursor.get[Boolean]("hasMore") shouldBe Right(false)
        }
        last._2.hcursor.get[Int]("total") shouldBe Right(100)
      }
    }.unsafeRunSync()
  }
}
