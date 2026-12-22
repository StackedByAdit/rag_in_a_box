package org.llm4s.ragbox.integration

import cats.effect.{IO, Resource}
import cats.effect.unsafe.implicits.global
import org.llm4s.rag.permissions._
import org.llm4s.ragbox.config.DatabaseConfig
import org.llm4s.ragbox.registry.DocumentEntry
import org.llm4s.ragbox.service.RAGService
import org.llm4s.ragbox.testkit.{FakeEmbeddings, PgVectorFixture}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.util.Using

/**
 * An update that fails keeps the version that was indexed, and a retry always ends with the
 * stores and the registry agreeing (issue #76).
 */
class SafeUpsertSpec extends AnyFlatSpec with Matchers with PgVectorFixture {

  private val oldText = "Photovoltaic solar panels convert sunlight into electricity for rooftops."
  private val newText = "Offshore wind turbines harvest strong coastal breezes."
  private val longText = (1 to 400).map(i => s"Sentence number $i describes hydroelectric dam $i in detail.").mkString(" ")

  private final case class Fixture(service: RAGService, embeddings: FakeEmbeddings, db: DatabaseConfig, permissions: Boolean) {

    def upsert(text: String): String = service.upsertDocument("doc", text, Map("filename" -> "doc.txt"), None).unsafeRunSync().action

    def failingToEmbed[A](f: => A): A = {
      embeddings.failing = true
      try f
      finally embeddings.failing = false
    }

    /** What a search returns, over every collection in permission mode. */
    def found(query: String, pattern: String = "*"): Seq[String] =
      (if (permissions) service.searchWithPermissions(query, UserAuthorization.Anonymous, pattern, Some(50))
       else service.search(query, Some(50))).unsafeRunSync().results.map(_.content).distinct

    def entry: Option[DocumentEntry] = service.getDocumentEntries(Seq("doc")).unsafeRunSync().headOption

    def chunks: Seq[String] = service.getDocumentChunks("doc").unsafeRunSync().toSeq.flatMap(_.chunks.map(_.content))

    def vectorRows: Seq[String] = strings(s"SELECT content FROM ${db.tableName} WHERE metadata->>'docId' = 'doc'")

    def strings(sql: String): Seq[String] =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement()) { stmt =>
        val rs = stmt.executeQuery(sql)
        Iterator.continually(rs).takeWhile(_.next()).map(_.getString(1)).toVector
      })).unsafeRunSync()

    def execute(sql: String): Unit =
      connect(db).use(conn => IO.blocking(Using.resource(conn.createStatement())(_.execute(sql)))).void.unsafeRunSync()

    /** Search, vectors, chunk store and registry all hold exactly `text`. */
    def holdsOnly(text: String): Unit = {
      found(text) shouldBe Seq(text)
      vectorRows shouldBe Seq(text)
      chunks shouldBe Seq(text)
      entry.map(_.contentHash) shouldBe Some(org.llm4s.ragbox.service.DocumentIngestion.contentHash(text))
      ()
    }
  }

  private def createCollection(service: RAGService, path: String): Unit =
    service.collections.get.create(CollectionConfig(CollectionPath.unsafe(path))).fold(e => fail(e.message), _ => ())

  for ((mode, permissions) <- Seq("plain mode" -> false, "permission mode" -> true)) {

    def withFixture(db: DatabaseConfig)(test: Fixture => Any): Unit = {
      val embeddings = FakeEmbeddings()
      val service: Resource[IO, RAGService] =
        if (permissions) permissionService(db, embeddings) else plainService(db, embeddings)
      service.use(s => IO(test(Fixture(s, embeddings, db, permissions)))).void.unsafeRunSync()
    }

    s"An upsert in $mode" should "keep the old version when embedding the new one fails" in withContainers { pg =>
      withFixture(freshDatabase(pg)) { f =>
        f.upsert(oldText) shouldBe "created"
        val before = f.entry

        a[RuntimeException] should be thrownBy f.failingToEmbed(f.upsert(newText))

        f.holdsOnly(oldText)
        f.entry shouldBe before
        f.upsert(oldText) shouldBe "unchanged"
      }
    }

    it should "index the new version when it is retried after a failed embedding" in withContainers { pg =>
      withFixture(freshDatabase(pg)) { f =>
        f.upsert(oldText)
        a[RuntimeException] should be thrownBy f.failingToEmbed(f.upsert(newText))

        f.upsert(newText) shouldBe "updated"
        f.holdsOnly(newText)
      }
    }

    it should "repair a document whose update stopped after its vectors were written" in withContainers { pg =>
      for (retry <- Seq(oldText, newText)) withFixture(freshDatabase(pg)) { f =>
        f.upsert(oldText)

        // The vectors are written, then the chunk store fails, and with it the registry write
        f.execute("ALTER TABLE chunk_registry RENAME TO chunk_registry_gone")
        an[Exception] should be thrownBy f.upsert(newText)
        f.execute("ALTER TABLE chunk_registry_gone RENAME TO chunk_registry")
        f.vectorRows shouldBe Seq(newText)

        f.upsert(retry) shouldBe "updated"
        f.holdsOnly(retry)
      }
    }

    it should "keep the old version, and accept it again, when writing the vectors fails" in withContainers { pg =>
      withFixture(freshDatabase(pg)) { f =>
        f.upsert(oldText)

        f.execute(s"ALTER TABLE ${f.db.tableName} ADD CONSTRAINT no_wind CHECK (content NOT LIKE '%wind%')")
        a[RuntimeException] should be thrownBy f.upsert(newText)
        f.execute(s"ALTER TABLE ${f.db.tableName} DROP CONSTRAINT no_wind")

        f.found(oldText) shouldBe Seq(oldText)
        f.chunks shouldBe Seq(oldText)
        f.upsert(oldText) shouldBe "updated"
        f.holdsOnly(oldText)
      }
    }

    it should "leave no chunks of a longer old version" in withContainers { pg =>
      withFixture(freshDatabase(pg)) { f =>
        f.upsert(longText)
        f.vectorRows.size should be > 2
        f.found("hydroelectric dam") should not be empty

        f.upsert(newText) shouldBe "updated"
        f.holdsOnly(newText)
        f.found("hydroelectric dam") shouldBe Seq(newText)
        if (!permissions) f.strings("SELECT content FROM documents_keyword") shouldBe Seq(newText)
      }
    }
  }

  "A move to another collection" should "keep the document where it was when it fails, and leave one copy when it succeeds" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    permissionService(db, embeddings).use { service =>
      IO {
        val f = Fixture(service, embeddings, db, permissions = true)
        createCollection(service, "old")
        createCollection(service, "new")
        def moveTo(collection: String) = service.upsertWithPermissions(collection, "doc", oldText).unsafeRunSync().action
        moveTo("old") shouldBe "created"
        val before = f.entry

        a[RuntimeException] should be thrownBy f.failingToEmbed(moveTo("new"))
        f.found(oldText, "old") shouldBe Seq(oldText)
        f.found(oldText, "new") shouldBe empty
        f.entry shouldBe before

        a[RuntimeException] should be thrownBy moveTo("missing")
        f.found(oldText, "old") shouldBe Seq(oldText)

        moveTo("new") shouldBe "updated"
        f.found(oldText, "old") shouldBe empty
        f.found(oldText, "new") shouldBe Seq(oldText)
        f.holdsOnly(oldText)
        f.entry.flatMap(_.collection) shouldBe Some("new")

        // An ingest that is not an upsert replaces the document as well
        service.ingestWithPermissions("old", "doc", newText).unsafeRunSync()
        f.found(newText, "new") shouldBe empty
        f.holdsOnly(newText)
      }
    }.unsafeRunSync()
  }
}
