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

  // ------------------------------------------------------------ access while an update is unfinished (#102)

  private val Moving = Some("(moving)")

  /**
   * An update of "doc" from `before` (None: a new document) to `after`, each a collection and its
   * readers, and the registry's (collection, readers) if it stops half-way.
   */
  private final case class Change(
    name: String,
    before: Option[(String, Set[String])],
    after: (String, Set[String]),
    unfinished: (Option[String], Set[String])
  )

  private val changes = Seq(
    Change("dropping a reader", Some("old" -> Set("alice", "bob")), "old" -> Set("alice"), Some("old") -> Set("alice")),
    Change("adding a reader", Some("old" -> Set("alice")), "old" -> Set("alice", "bob"), Some("old") -> Set("alice")),
    Change("opening to the collection", Some("old" -> Set("alice")), "old" -> Set(), Some("old") -> Set("alice")),
    Change("closing to one reader", Some("old" -> Set()), "old" -> Set("alice"), Some("old") -> Set("alice")),
    Change("replacing every reader", Some("old" -> Set("alice")), "old" -> Set("bob"), Some("old") -> Set("nobody")),
    Change("changing only the content", Some("old" -> Set("alice")), "old" -> Set("alice"), Some("old") -> Set("alice")),
    Change("moving", Some("old" -> Set()), "new" -> Set(), Moving -> Set()),
    Change("moving from the default collection", Some("default" -> Set()), "new" -> Set("bob"), Moving -> Set("bob")),
    Change("moving to the default collection", Some("old" -> Set("alice")), "default" -> Set(), Moving -> Set("alice")),
    Change("a new document", None, "new" -> Set("alice"), Some("new") -> Set("alice"))
  )

  for (change <- changes; vectorsWritten <- Seq(false, true))
    s"An update that stops ${if (vectorsWritten) "after" else "before"} its vectors are written" should
      s"leave the registry no wider than the old or the new access, and be repaired at startup: ${change.name}" in withContainers { pg =>
        val db = freshDatabase(pg)

        def withService(test: (Fixture, Set[String] => Set[PrincipalId]) => Unit): Unit = {
          val embeddings = FakeEmbeddings()
          permissionService(db, embeddings).use(service => IO {
            def ids(names: Set[String]): Set[PrincipalId] =
              names.map(n => service.principals.get.getOrCreate(ExternalPrincipal.User(n)).fold(e => fail(e.message), identity))
            test(Fixture(service, embeddings, db, permissions = true), ids)
          }).unsafeRunSync()
        }
        def upsert(f: Fixture, ids: Set[String] => Set[PrincipalId], to: (String, Set[String]), text: String): String =
          f.service.upsertWithPermissions(to._1, "doc", text, Map("title" -> text), ids(to._2)).unsafeRunSync().action
        def registered(collection: String): Option[String] = Option.when(collection != RAGService.DefaultCollection)(collection)

        withService { (f, ids) =>
          Seq("old", "new").foreach(createCollection(f.service, _))
          change.before.foreach(upsert(f, ids, _, oldText) shouldBe "created")
          val before = f.entry

          // From here on nothing changes an unfinished entry: as if the server had died
          f.execute(
            """CREATE FUNCTION stop() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'stopped'; END $$;
              |CREATE TRIGGER stop_registry BEFORE UPDATE OR DELETE ON document_registry
              |  FOR EACH ROW WHEN (OLD.content_hash = 'incomplete') EXECUTE FUNCTION stop()""".stripMargin)
          if (!vectorsWritten)
            f.execute(s"CREATE TRIGGER stop_vectors BEFORE INSERT ON ${db.tableName} FOR EACH ROW EXECUTE FUNCTION stop()")
          an[Exception] should be thrownBy upsert(f, ids, change.after, newText)
          f.execute("DROP FUNCTION stop() CASCADE")
          f.vectorRows shouldBe (if (vectorsWritten) Seq(newText) else change.before.toSeq.map(_ => oldText))

          val (collection, readers) = change.unfinished
          val unfinished = f.entry.get
          unfinished.contentHash shouldBe "incomplete"
          unfinished.collection shouldBe collection
          unfinished.readableBy shouldBe (if (readers == Set("nobody")) Set(0) else ids(readers).map(_.value))
          unfinished.sourceId shouldBe before.flatMap(_.sourceId)
        }

        // A restart makes the entry describe the vectors again
        withService { (f, ids) =>
          val indexed = if (vectorsWritten) Some(change.after -> newText) else change.before.map(_ -> oldText)
          f.entry.map(e => (e.collection, e.readableBy, e.metadata.get("title"), e.metadata.get("collection"), e.chunkCount)) shouldBe
            indexed.map { case ((c, r), text) => (registered(c), ids(r).map(_.value), Some(text), registered(c), 1) }

          upsert(f, ids, change.after, newText) shouldBe (if (indexed.isDefined) "updated" else "created")
          f.vectorRows shouldBe Seq(newText)
          f.chunks shouldBe Seq(newText)
          f.entry.map(e => (e.collection, e.readableBy)) shouldBe Some(registered(change.after._1) -> ids(change.after._2).map(_.value))
          upsert(f, ids, change.after, newText) shouldBe "unchanged"
        }
      }

  "A refused write" should "leave a document's access as it was, and register no document that is not indexed" in withContainers { pg =>
    val db = freshDatabase(pg)
    val embeddings = FakeEmbeddings()
    permissionService(db, embeddings).use { service =>
      IO {
        val f = Fixture(service, embeddings, db, permissions = true)
        createCollection(service, "old")
        val alice = service.principals.get.getOrCreate(ExternalPrincipal.User("alice")).toOption.get
        def put(id: String, collection: String) =
          service.upsertWithPermissions(collection, id, oldText, Map("title" -> "solar"), Set(alice)).unsafeRunSync().action
        put("doc", "old") shouldBe "created"
        val before = f.entry.get

        a[RuntimeException] should be thrownBy put("doc", "missing")
        f.entry shouldBe Some(before.copy(contentHash = "incomplete"))

        a[RuntimeException] should be thrownBy put("new-doc", "missing")
        service.getDocumentRegistry.listEntries().unsafeRunSync().map(_.documentId) shouldBe Seq("doc")
      }
    }.unsafeRunSync()
  }
}
