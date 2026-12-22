package org.llm4s.ragbox.ingestion

import org.llm4s.ragbox.testkit.TestAuth.*

import cats.effect.{Deferred, IO}
import cats.effect.unsafe.implicits.global
import org.http4s._
import org.http4s.implicits._
import org.llm4s.rag.loader.{DocumentLoader, LoadResult, SourceBackedLoader, WebCrawlerLoader}
import org.llm4s.rag.loader.s3.S3DocumentSource
import org.llm4s.ragbox.model.DocumentUpsertResponse
import org.llm4s.ragbox.routes.IngestionRoutes
import org.llm4s.ragbox.testkit.MockRAGService
import org.llm4s.security.Secret
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import scala.concurrent.duration._

class IngestionServiceSpec extends AnyFlatSpec with Matchers {

  /** A RAGService whose source upserts wait until `release` completes. */
  private class GatedRAGService(release: Deferred[IO, Unit]) extends MockRAGService() {
    override def upsertSourceDocument(
      sourceId: String,
      documentId: String,
      content: String,
      metadata: Map[String, String]
    ): IO[DocumentUpsertResponse] =
      release.get.as(DocumentUpsertResponse(documentId, 1, "created", "ok"))

    override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq.empty)
  }

  private def oneFileSource(): IngestionConfig = {
    val dir = Files.createTempDirectory("ragbox-ingest")
    Files.writeString(dir.resolve("doc.txt"), "some content")
    IngestionConfig(
      enabled = true,
      sources = Seq(DirectorySourceConfig(name = "docs", path = dir.toString, patterns = Set("*.txt")))
    )
  }

  private def waitUntilRunning(service: IngestionService): IO[Unit] =
    service.getStatus.flatMap(s => if (s.running) IO.unit else IO.sleep(10.millis) *> waitUntilRunning(service))

  "IngestionService" should "refuse an overlapping run, with 409 from the routes, and clear the flag after" in {
    val test = for {
      release <- Deferred[IO, Unit]
      service = IngestionService(new GatedRAGService(release), oneFileSource())
      routes = IngestionRoutes.routes(service).asAdmin.orNotFound
      first <- service.runAll().start
      _ <- waitUntilRunning(service).timeout(10.seconds)

      second <- service.runAll().attempt
      single <- service.runSource("docs").attempt
      runAllResp <- routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run"))
      runOneResp <- routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run/docs"))

      _ <- release.complete(())
      results <- first.joinWithNever
      after <- service.getStatus
      third <- service.runAll()
    } yield {
      second.left.toOption.get shouldBe a[IngestionAlreadyRunning]
      single.left.toOption.get shouldBe a[IngestionAlreadyRunning]
      runAllResp.status shouldBe Status.Conflict
      runOneResp.status shouldBe Status.Conflict
      results.map(_.documentsAdded) shouldBe Seq(1)
      after.running shouldBe false
      after.lastResults shouldBe results
      third.map(_.documentsAdded) shouldBe Seq(1)
    }
    test.unsafeRunSync()
  }

  it should "clear the running flag when a run is cancelled" in {
    val test = for {
      release <- Deferred[IO, Unit] // never completed
      service = IngestionService(new GatedRAGService(release), oneFileSource())
      run <- service.runAll().start
      _ <- waitUntilRunning(service).timeout(10.seconds)
      _ <- run.cancel
      after <- service.getStatus
    } yield after.running shouldBe false
    test.unsafeRunSync()
  }

  it should "clear the running flag when a source fails" in {
    val failing = IngestionConfig(
      enabled = true,
      sources = Seq(DatabaseSourceConfig(
        name = "db", url = "jdbc:postgresql://127.0.0.1:1/none", user = "u", password = "p", query = "SELECT 1"
      ))
    )
    val service = IngestionService(new MockRAGService(), failing)
    val results = service.runAll().unsafeRunSync()
    results.map(_.error.isDefined) shouldBe Seq(true)
    service.getStatus.unsafeRunSync().running shouldBe false
  }

  it should "publish start and finish events for each source run" in {
    val failing = IngestionConfig(
      enabled = true,
      sources = Seq(DatabaseSourceConfig(
        name = "db", url = "jdbc:postgresql://127.0.0.1:1/none", user = "u", password = "p", query = "SELECT 1"
      ))
    )
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val service = IngestionService(new MockRAGService(), failing, e => IO(events.add(e)).void)
    service.runAll().unsafeRunSync()

    import scala.jdk.CollectionConverters._
    events.asScala.toList.map(e => (e.source, e.status)) shouldBe List("db" -> "running", "db" -> "failed")
  }

  it should "publish start and failure events for a refused directory" in {
    import scala.jdk.CollectionConverters._
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val service = IngestionService(new MockRAGService(), oneFileSource(), e => IO(events.add(e)).void)
    val path = "docs/../other"
    val error = service.ingestDirectory(path).attempt.unsafeRunSync().left.toOption.get

    error shouldBe a[IngestionRequestRejected]
    events.asScala.toList shouldBe List(
      IngestionEvent.started(path),
      IngestionEvent(path, "failed", 1.0, Some(error.getMessage))
    )
  }

  it should "not fail ingestion when the event listener fails" in {
    val failing = IngestionConfig(
      enabled = true,
      sources = Seq(DatabaseSourceConfig(
        name = "db", url = "jdbc:postgresql://127.0.0.1:1/none", user = "u", password = "p", query = "SELECT 1"
      ))
    )
    val service = IngestionService(new MockRAGService(), failing, _ => IO.raiseError(new RuntimeException("boom")))
    service.runAll().unsafeRunSync().map(_.sourceName) shouldBe Seq("db")
  }

  it should "run nothing, and leave its flag clear, when the cluster-wide lock is held elsewhere" in {
    val requested = new java.util.concurrent.ConcurrentLinkedQueue[Seq[String]]()
    val heldElsewhere: IngestionLock = ids =>
      cats.effect.Resource.eval(IO(requested.add(ids)).as(Left(ids.last)))
    val events = new java.util.concurrent.ConcurrentLinkedQueue[IngestionEvent]()
    val config = oneFileSource()
    val service = IngestionService(new MockRAGService(), config, e => IO(events.add(e)).void, heldElsewhere)
    val routes = IngestionRoutes.routes(service).asAdmin.orNotFound

    val all = service.runAll().attempt.unsafeRunSync()
    val one = service.runSource("docs").attempt.unsafeRunSync()
    val dir = service.ingestDirectory(config.sources.head.asInstanceOf[DirectorySourceConfig].path).attempt.unsafeRunSync()
    val response = routes.run(Request[IO](Method.POST, uri"/api/v1/ingest/run")).unsafeRunSync()

    all shouldBe Left(IngestionAlreadyRunning.elsewhere("docs"))
    one shouldBe Left(IngestionAlreadyRunning.elsewhere("docs"))
    dir.left.toOption.get shouldBe a[IngestionAlreadyRunning]
    response.status shouldBe Status.Conflict
    response.as[String].unsafeRunSync() should include("already being ingested by another run")
    service.getStatus.unsafeRunSync().running shouldBe false
    events shouldBe empty

    import scala.jdk.CollectionConverters._
    requested.asScala.toList.take(2) shouldBe List(Seq("docs"), Seq("docs"))
    requested.asScala.toList(2).head should startWith("api:directory:")
  }

  "IngestionLock.key" should "be stable, in its own range, and differ between sources" in {
    IngestionLock.key("docs") shouldBe (0x72616769L << 32 | ("docs".hashCode.toLong & 0xffffffffL))
    (IngestionLock.key("docs") >>> 32) shouldBe 0x72616769L
    IngestionLock.key("docs") should not be IngestionLock.key("other")
    (IngestionLock.key("x") >>> 32) should not be (org.llm4s.ragbox.db.Migrations.LockKey >>> 32)
  }

  "s3Loader" should "keep the source's extensions and metadata when static credentials are configured" in {
    val config = S3SourceConfig(
      name = "bucket-docs",
      bucket = "my-bucket",
      prefix = "docs/",
      region = "eu-west-1",
      accessKeyId = Some(Secret("AKIAEXAMPLE")),
      secretAccessKey = Some(Secret("secret")),
      patterns = Set("*.md"),
      metadata = Map("team" -> "search")
    )

    IngestionService.s3Loader(config) match {
      case SourceBackedLoader(source: S3DocumentSource, _, _, _) =>
        source.bucket shouldBe "my-bucket"
        source.prefix shouldBe "docs/"
        source.region shouldBe "eu-west-1"
        source.extensions shouldBe Set("md")
        source.metadata shouldBe Map("team" -> "search", "source" -> "bucket-docs")
        source.credentials shouldBe defined
      case other => fail(s"Unexpected loader: $other")
    }

    IngestionService.s3Loader(config.copy(accessKeyId = None, secretAccessKey = None)) match {
      case SourceBackedLoader(source: S3DocumentSource, _, _, _) =>
        source.extensions shouldBe Set("md")
        source.credentials shouldBe None
      case other => fail(s"Unexpected loader: $other")
    }
  }

  "A source sync" should "keep a document its loader reports unchanged, and close the loader" in {
    @volatile var deleted = Seq.empty[String]
    @volatile var closed = false
    val service = new MockRAGService() {
      override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq("kept", "gone"))
      override def deleteDocument(documentId: String): IO[Unit] = IO { deleted = deleted :+ documentId }
    }
    val loader = new DocumentLoader {
      def load(): Iterator[LoadResult] = Iterator(LoadResult.Unchanged("s3://bucket/kept", "kept"))
      def description: String = "unchanged"
      override def close(): Unit = closed = true
    }
    val result = IngestionService(service, IngestionConfig())
      .syncSource("src", "src", "s3", loader, removeUnlisted = true, java.time.Instant.now()).unsafeRunSync()
    (result.documentsUnchanged, result.documentsDeleted) shouldBe (1, 1)
    deleted shouldBe Seq("gone")
    closed shouldBe true
  }

  /** The paths removed by a crawl, limited to `maxPages`, of a four-page site when `/gone` and `/c` are indexed. */
  private def removedByCrawl(maxPages: Int): Seq[String] = {
    val pages = Map(
      "/" -> ("text/html", """<p>home</p><a href="/a">a</a><a href="/b">b</a><a href="/c">c</a>"""),
      "/a" -> ("text/plain", "not a page the crawler takes: skipped"),
      "/b" -> ("text/html", "<p>page b</p>"),
      "/c" -> ("text/html", "<p>page c</p>")
    )
    val server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/", exchange => {
      pages.get(exchange.getRequestURI.getPath) match {
        case Some((contentType, body)) =>
          exchange.getResponseHeaders.add("Content-Type", contentType)
          exchange.sendResponseHeaders(200, body.length.toLong)
          exchange.getResponseBody.write(body.getBytes("UTF-8"))
        case None => exchange.sendResponseHeaders(404, -1)
      }
      exchange.close()
    })
    server.start()
    try {
      val site = s"http://127.0.0.1:${server.getAddress.getPort}"
      @volatile var deleted = Seq.empty[String]
      val service = new MockRAGService() {
        override def upsertSourceDocument(
          sourceId: String,
          documentId: String,
          content: String,
          metadata: Map[String, String]
        ): IO[DocumentUpsertResponse] = IO.pure(DocumentUpsertResponse(documentId, 1, "created", "ok"))
        override def listSourceDocumentIds(sourceId: String): IO[Seq[String]] = IO.pure(Seq(s"$site/gone", s"$site/c"))
        override def deleteDocument(documentId: String): IO[Unit] = IO { deleted = deleted :+ documentId }
      }
      val config = IngestionConfig(
        enabled = true,
        sources = Seq(WebCrawlerSourceConfig(name = "web", seedUrls = Seq(s"$site/"), maxPages = maxPages, delayMs = 0)),
        policy = IngestionPolicyConfig(url = UrlPolicyConfig(allowPrivateNetworks = true))
      )
      val result = IngestionService(service, config).runAll().unsafeRunSync().head
      result.error shouldBe None
      result.documentsFailed shouldBe 0
      result.documentsDeleted shouldBe deleted.size
      deleted.map(_.stripPrefix(site))
    } finally server.stop(0)
  }

  "A web source sync" should "remove nothing when the crawl reaches max-pages" in {
    // Stops before /c, which is still there; the skipped /a counts towards the limit
    removedByCrawl(maxPages = 3) shouldBe empty
    // The whole site, but nothing says there was no more
    removedByCrawl(maxPages = 4) shouldBe empty
  }

  it should "remove pages no longer on the site when the crawl ends below max-pages" in {
    removedByCrawl(maxPages = 5) shouldBe Seq("/gone")
  }

  it should "not let the crawler's queue fill up before max-pages is reached" in {
    val web = WebCrawlerSourceConfig(name = "web", seedUrls = Seq("https://example.com"), maxPages = 20000)
    IngestionService(new MockRAGService(), IngestionConfig()).crawler(web, web.seedUrls) match {
      case crawler: WebCrawlerLoader => crawler.config.maxQueueSize should be >= crawler.config.maxPages
      case other => fail(s"Unexpected loader: $other")
    }
  }
}
