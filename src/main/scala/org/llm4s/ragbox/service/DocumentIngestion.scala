package org.llm4s.ragbox.service

import cats.effect.{IO, Outcome}
import cats.syntax.all._
import org.llm4s.chunking.{ChunkMetadata, DocumentChunk}
import org.llm4s.error.ProcessingError
import org.llm4s.extract.TikaDocumentExtractor
import org.llm4s.rag.permissions._
import org.llm4s.rag.permissions.pg.PgSchemaManager
import org.llm4s.ragbox.config.{AppConfig, RuntimeSettings}
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.{CollectionConfigRegistry, DocumentEntry, DocumentRegistry}
import org.llm4s.ragbox.service.RagPipelines.blockingResult
import org.llm4s.ragbox.store.ChunkStore

import java.security.MessageDigest
import java.time.Instant
import javax.sql.DataSource
import scala.util.Using

/**
 * Writing documents: ingest, upsert, delete and prune, keeping the llm4s indexes, the chunk store
 * and the document registry in step.
 *
 * In permission mode (a [[SearchIndex]] is configured) every document lives in an llm4s
 * collection: queries filter on `collection_id`, so a vector written without one could never be
 * retrieved. llm4s refuses a plain ingest there rather than choosing a collection (its default one
 * is public), so ragbox makes that choice: ingests that name no collection go to
 * [[RAGService.DefaultCollection]].
 *
 * '''Chunking.''' Each document is chunked once, with the chunking its collection resolves to
 * (`CollectionConfigRegistry.getEffective`: a file-type override, the collection's config, or
 * the runtime settings), and those chunks are handed to llm4s (`RAG.ingestChunks`, or
 * `SearchIndex.moveDocument` in permission mode), which indexes them and returns the id it stored
 * each under. The chunk store keeps the same chunks under those ids, so a search result's id names
 * a chunk in the chunk store.
 *
 * '''Replacing a document.''' Nothing of the old version is deleted before the new one is embedded;
 * llm4s then replaces its vectors, rolling back if that fails. The vectors, the chunk store and the
 * registry are separate writes, so the registered hash is set to
 * [[DocumentIngestion.IncompleteHash]] before the first and to the new content's hash after the
 * last: an update that stops in between is indexed again by the next upsert, whatever its content.
 *
 * '''Access while a document is replaced.''' Search follows the vectors, the document endpoints the
 * registry, so in permission mode the registry never admits anyone the vectors would not: from
 * before the vectors change until the last write, the entry admits only who may read both the old
 * and the new version (see [[restrictWhileIncomplete]]). If the ingest fails, or the server stops
 * and restarts, the entry is made to describe the vectors again (see [[repairIncomplete]]).
 */
final class DocumentIngestion(
  config: AppConfig,
  pipelines: RagPipelines,
  documentRegistry: DocumentRegistry,
  chunkStore: ChunkStore,
  dataSource: Option[DataSource],
  collectionConfigs: Option[CollectionConfigRegistry]
) {
  import RAGService.DefaultCollection

  /**
   * The chunking a document gets: its collection's file-type override or config when it has
   * one (and a collection config registry is attached), otherwise the runtime settings.
   */
  def effectiveChunking(collection: Option[String], filename: Option[String]): IO[EffectiveCollectionConfig] = {
    val current = pipelines.current
    val defaultMaxSize = RuntimeSettings.defaultMaxSize(current.chunkSize)
    (collection, collectionConfigs) match {
      case (Some(c), Some(registry)) =>
        registry.getEffective(c, filename, current.chunkingStrategy, current.chunkSize, defaultMaxSize, current.chunkOverlap)
      case _ =>
        IO.pure(CollectionConfigRegistry.resolveEffective(
          None, filename, current.chunkingStrategy, current.chunkSize, defaultMaxSize, current.chunkOverlap
        ))
    }
  }

  /**
   * Ingest a document with content and metadata. In permission mode it goes into its
   * `collection` metadata value, or the default collection when there is none.
   */
  def ingestDocument(content: String, documentId: String, metadata: Map[String, String]): IO[DocumentUploadResponse] =
    if (pipelines.hasPermissions)
      ingestWithPermissions(metadata.getOrElse("collection", DefaultCollection), documentId, content, metadata)
    else
      ingestAndRegister(documentId, content, DocumentIngestion.contentHash(content), metadata, sourceId = None).map { result =>
        DocumentUploadResponse(documentId, result.chunks, s"Successfully ingested ${result.chunks} chunks")
      }

  /**
   * Extract the text of an uploaded file (PDF, DOCX, HTML, plain text, ... - anything Apache Tika
   * reads) with llm4s's `TikaDocumentExtractor`, the extractor behind `RAG.ingestBytes`.
   *
   * ragbox extracts and then ingests the text itself rather than calling `RAG.ingestBytes`, so an
   * upload goes through the same path as any other document: chunked once into the chunk store,
   * registered with its content hash, and in permission mode put in its collection (llm4s has no
   * permission-aware `ingestBytes`).
   *
   * @return the text and the metadata worth keeping: the detected format and, when Tika found
   *         them, title and author
   */
  def extractText(content: Array[Byte], filename: String): IO[(String, Map[String, String])] =
    IO.blocking(TikaDocumentExtractor.extract(content, filename)).flatMap {
      case Left(error) =>
        IO.raiseError(InvalidRequestError(s"Could not extract text from '$filename': ${error.message}"))
      case Right(extracted) if extracted.text.trim.isEmpty =>
        IO.raiseError(InvalidRequestError(s"'$filename' contains no extractable text"))
      case Right(extracted) =>
        val kept = extracted.metadata.collect {
          case (key, value) if DocumentIngestion.ExtractedMetadataKeys.contains(key.toLowerCase) && value.trim.nonEmpty =>
            key.toLowerCase.replace("dc:", "") -> value.trim.take(500)
        }
        IO.pure((extracted.text, kept + ("format" -> extracted.format.name)))
    }

  /**
   * Delete a document by ID: its vectors, its visible chunks and its registry entry. In permission
   * mode llm4s's `RAG.deleteDocument` removes it from every collection.
   */
  def deleteDocument(documentId: String): IO[Unit] =
    deleteVectors(documentId) *> chunkStore.deleteByDocument(documentId) *> documentRegistry.remove(documentId)

  private def deleteVectors(documentId: String): IO[Unit] =
    pipelines.withCurrent(r => blockingResult(r.deleteDocument(documentId)))

  /**
   * Delete every document. In permission mode llm4s refuses `RAG.clear()` (it would bypass the
   * permission API), so each collection is cleared through the `SearchIndex`; the collections and
   * their permissions stay.
   */
  def clearAll: IO[Unit] = {
    val clearVectors: IO[Unit] = pipelines.searchIndex match {
      case Some(index) =>
        blockingResult(index.collections.list()).flatMap(_.toList.traverse_(c => blockingResult(index.clearCollection(c.path))))
      case None => pipelines.withCurrent(r => blockingResult(r.clear()))
    }
    clearVectors *> chunkStore.clear() *> documentRegistry.clear()
  }

  /**
   * Upsert a document (idempotent create/update): indexed when it is new or its content changed,
   * left alone when the content hash is unchanged.
   */
  def upsertDocument(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    providedHash: Option[String],
    sourceId: Option[String] = None
  ): IO[DocumentUpsertResponse] =
    upsertFrom(sourceId, documentId, content, metadata, providedHash)

  /**
   * Upsert a document on behalf of an ingestion source, recording the source as its owner.
   *
   * Change detection uses the persistent registry's content hash, so an unchanged document is
   * not re-embedded - also after a restart. The owner is what lets a source's sync remove only
   * its own documents (see [[listSourceDocumentIds]]).
   */
  def upsertSourceDocument(sourceId: String, documentId: String, content: String, metadata: Map[String, String]): IO[DocumentUpsertResponse] =
    upsertFrom(Some(sourceId), documentId, content, metadata, None)

  /** IDs of the documents an ingestion source owns. */
  def listSourceDocumentIds(sourceId: String): IO[Seq[String]] =
    documentRegistry.listIdsBySource(sourceId)

  private def upsertFrom(
    sourceId: Option[String],
    documentId: String,
    content: String,
    metadata: Map[String, String],
    providedHash: Option[String]
  ): IO[DocumentUpsertResponse] =
    if (pipelines.hasPermissions)
      upsertWithPermissions(
        collectionPath = metadata.getOrElse("collection", DefaultCollection),
        documentId = documentId,
        content = content,
        metadata = metadata,
        providedHash = providedHash,
        sourceId = sourceId
      )
    else upsertWithoutPermissions(documentId, content, metadata, providedHash, sourceId)

  private def upsertWithoutPermissions(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    providedHash: Option[String],
    sourceId: Option[String]
  ): IO[DocumentUpsertResponse] = {
    val contentHash = providedHash.getOrElse(DocumentIngestion.contentHash(content))
    documentRegistry.get(documentId).flatMap {
      case Some(existing) if existing.contentHash == contentHash =>
        claimForSource(existing, sourceId).as(unchanged(documentId, existing.chunkCount, contentHash))
      case existing =>
        ingestAndRegister(documentId, content, contentHash, metadata, sourceId)
          .map(_.copy(action = if (existing.isDefined) "updated" else "created"))
    }
  }

  private def unchanged(documentId: String, chunks: Int, contentHash: String): DocumentUpsertResponse =
    DocumentUpsertResponse(
      documentId = documentId,
      chunks = chunks,
      action = "unchanged",
      message = s"Document unchanged (hash: ${contentHash.take(8)}...)"
    )

  /**
   * An unchanged document a source lists becomes that source's, so the source's sync removes it
   * once it is gone - without re-embedding anything. Upserts not from a source change no owner.
   */
  private def claimForSource(existing: DocumentEntry, sourceId: Option[String]): IO[Unit] =
    sourceId match {
      case Some(_) if existing.sourceId != sourceId => documentRegistry.put(existing.copy(sourceId = sourceId))
      case _ => IO.unit
    }

  /**
   * Chunk a document once, with the chunking its collection and file name resolve to (see
   * [[effectiveChunking]]), on the blocking pool (the semantic chunker calls the embedding
   * provider).
   */
  private def chunkContent(
    documentId: String,
    content: String,
    metadata: Map[String, String],
    collection: Option[String]
  ): IO[Seq[DocumentChunk]] =
    for {
      effective <- effectiveChunking(collection, RAGService.sourceName(documentId, metadata))
      chunker <- pipelines.chunkerFor(effective.strategy)
      chunks <- IO.blocking {
        val chunks = chunker.chunk(content, RAGService.chunkingConfig(effective))
        metadata.get("filename").fold(chunks)(f => chunks.map(ch => ch.copy(metadata = ch.metadata.withSource(f))))
      }
    } yield chunks

  /**
   * Before a document's stores change: make sure its registered hash matches no content until
   * [[recordIngest]] sets the new one. Returns the entry as it was, if the document is registered.
   */
  private def markIncomplete(documentId: String): IO[Option[DocumentEntry]] =
    documentRegistry.get(documentId).flatTap(
      _.traverse_(entry => documentRegistry.put(entry.copy(contentHash = DocumentIngestion.IncompleteHash)))
    )

  /**
   * [[markIncomplete]] for permission mode: also narrow who may use the document to those whom both
   * the version `next` replaces and `next` admit, as its vectors are the one's or the other's until
   * `next` is registered. A new document is registered first, so that its id is protected.
   */
  private def restrictWhileIncomplete(next: DocumentEntry): IO[Unit] =
    documentRegistry.get(next.documentId).flatMap { existing =>
      documentRegistry.put(existing.fold(next)(old => old.copy(
        collection = if (old.collection == next.collection) old.collection else Some(DocumentIngestion.MovingCollection),
        readableBy = DocumentIngestion.readersOfBoth(old.readableBy, next.readableBy)
      )).copy(contentHash = DocumentIngestion.IncompleteHash))
    }

  /**
   * Ingest a document without permissions: chunk it once and hand exactly those chunks to llm4s
   * (`RAG.ingestChunks`), which embeds them and then replaces the document in both the vector
   * and the keyword store.
   */
  private def ingestAndRegister(
    documentId: String,
    content: String,
    contentHash: String,
    metadata: Map[String, String],
    sourceId: Option[String]
  ): IO[DocumentUpsertResponse] = {
    val collection = metadata.get("collection")
    for {
      chunks <- chunkContent(documentId, content, metadata, collection)
      indexed <- pipelines.withCurrent { r =>
        for {
          previous <- markIncomplete(documentId)
          result <- IO.blocking(r.ingestChunks(documentId, chunks, metadata))
          // When its rollback fails, llm4s returns a ProcessingError; after any other error (the
          // embedding call's) the old version is intact. If restoring the entry fails, the
          // document is only indexed again by the next upsert.
          _ <- result match {
            case Right(_) | Left(_: ProcessingError) => IO.unit
            case Left(_) => previous.traverse_(documentRegistry.put).attempt
          }
          indexed <- blockingResult(result)
        } yield indexed
      }
      chunkCount = indexed.size
      _ <- recordIngest(
        documentId = documentId,
        chunks = chunkInfos(documentId, collection, chunks, indexed.map(_.id)),
        contentHash = contentHash,
        chunkCount = chunkCount,
        metadata = metadata,
        collection = collection,
        readableBy = Set.empty,
        sourceId = sourceId
      )
    } yield DocumentUpsertResponse(
      documentId = documentId,
      chunks = chunkCount,
      action = "created",
      message = s"Successfully indexed $chunkCount chunks"
    )
  }

  /** After a successful ingest: store the document's indexed chunks and register the document. */
  private def recordIngest(
    documentId: String,
    chunks: Seq[ChunkInfo],
    contentHash: String,
    chunkCount: Int,
    metadata: Map[String, String],
    collection: Option[String],
    readableBy: Set[Int],
    sourceId: Option[String]
  ): IO[Unit] = {
    val now = Instant.now()
    chunkStore.store(documentId, chunks) *>
      documentRegistry.put(DocumentEntry(
        documentId = documentId,
        contentHash = contentHash,
        chunkCount = chunkCount,
        metadata = metadata,
        collection = collection,
        indexedAt = now,
        updatedAt = now,
        readableBy = readableBy,
        sourceId = sourceId
      ))
  }

  /** The chunks llm4s indexed, as the chunk store keeps them: each under the id llm4s gave it. */
  private def chunkInfos(documentId: String, collection: Option[String], chunks: Seq[DocumentChunk], ids: Seq[String]): Seq[ChunkInfo] =
    chunks.zip(ids).map { case (chunk, id) => toChunkInfo(id, documentId, chunk.index, collection, chunk) }

  /**
   * A chunk as the chunk store keeps it, under the id llm4s indexed it as. Chunks of documents
   * without a collection have no `collection` metadata (stored as NULL), which is what the
   * default-collection statistics query for.
   */
  private def toChunkInfo(id: String, documentId: String, index: Int, collection: Option[String], chunk: DocumentChunk): ChunkInfo =
    ChunkInfo(
      id = id,
      documentId = documentId,
      index = index,
      content = chunk.content,
      contentLength = chunk.length,
      metadata = collection.map("collection" -> _).toMap,
      chunkMetadata = ChunkMetadataInfo(
        headings = chunk.metadata.headings,
        isCodeBlock = chunk.metadata.isCodeBlock,
        language = chunk.metadata.language,
        startOffset = chunk.metadata.startOffset,
        endOffset = chunk.metadata.endOffset
      )
    )

  /**
   * Delete the documents not in `keepDocumentIds` (garbage collection after a sync). A document
   * that fails to delete is skipped.
   *
   * @return how many were deleted
   */
  def pruneDocuments(keepDocumentIds: Set[String]): IO[Int] =
    documentRegistry.findOrphans(keepDocumentIds).flatMap { toDelete =>
      toDelete.toList.traverse(id => deleteDocument(id).attempt.map(_.isRight)).map(_.count(identity))
    }

  /**
   * Ingest a document with permission controls.
   *
   * @param collectionPath collection for the document; [[RAGService.DefaultCollection]] for
   *                       documents that name none
   * @param readableBy     principals who can read it (empty: inherit from the collection)
   */
  def ingestWithPermissions(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty
  ): IO[DocumentUploadResponse] =
    ingestIntoCollection(collectionPath, documentId, content, metadata, readableBy, DocumentIngestion.contentHash(content), None)

  /**
   * Ingest into a collection: chunk the document once (with its collection's chunking, see
   * [[chunkContent]]), embed the chunks, and hand them to llm4s's `SearchIndex.moveDocument`, which
   * in one transaction writes them and deletes the document's old chunks from every collection.
   * `RAG.ingestChunksWithPermissions` would keep the copies in other collections.
   *
   * Written in this order: the registry entry, incomplete and restricted; the vectors; the chunk
   * store; the final registry entry.
   */
  private def ingestIntoCollection(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String],
    readableBy: Set[PrincipalId],
    contentHash: String,
    sourceId: Option[String]
  ): IO[DocumentUploadResponse] =
    for {
      path <- DocumentIngestion.parsePath(collectionPath)
      chunks <- chunkContent(documentId, content, metadata, Some(path.value))
      embeddings <- pipelines.embed(chunks.map(_.content))
      embedded = chunks.zip(embeddings).map { case (chunk, embedding) =>
        ChunkWithEmbedding(
          content = chunk.content,
          embedding = embedding,
          chunkIndex = chunk.index,
          metadata = ChunkMetadata.toRecordMetadata(chunk.metadata)
        )
      }
      index <- IO.fromOption(pipelines.searchIndex)(new IllegalStateException("Ingesting into a collection needs a SearchIndex"))
      // The registry records documents in the default collection with no collection, which is
      // how it has always represented "default" (see PgDocumentRegistry.listIdsByCollection).
      registeredCollection = Option.when(path.value != DefaultCollection)(path.value)
      registeredMetadata = metadata ++ registeredCollection.map("collection" -> _)
      readers = readableBy.map(_.value)
      now = Instant.now()
      chunkCount <- (for {
        _ <- restrictWhileIncomplete(DocumentEntry(
          documentId, contentHash, chunkCount = 0, registeredMetadata, registeredCollection, now, now, readers, sourceId
        ))
        ids <- blockingResult(index.moveDocument(path, documentId, embedded, metadata, readableBy))
        _ <- recordIngest(
          documentId = documentId,
          chunks = chunkInfos(documentId, registeredCollection, chunks, ids),
          contentHash = contentHash,
          chunkCount = ids.size,
          metadata = registeredMetadata,
          collection = registeredCollection,
          readableBy = readers,
          sourceId = sourceId
        )
      } yield ids.size).guaranteeCase {
        case Outcome.Succeeded(_) => IO.unit
        // If this fails too, the entry stays restricted until the next upsert or restart
        case _ => repairIncomplete(Some(documentId)).attempt.void
      }
    } yield DocumentUploadResponse(
      documentId = documentId,
      chunks = chunkCount,
      message = s"Successfully indexed $chunkCount chunks in ${path.value}"
    )

  /**
   * Upsert a document with permission controls (idempotent create/update).
   *
   * The document is unchanged - and not re-indexed - only when its content hash, collection and
   * access list all match the registry. Otherwise it is re-ingested, which replaces it in
   * whichever collection holds it (see [[ingestIntoCollection]]).
   *
   * @param sourceId the ingestion source upserting the document, recorded as its owner
   */
  def upsertWithPermissions(
    collectionPath: String,
    documentId: String,
    content: String,
    metadata: Map[String, String] = Map.empty,
    readableBy: Set[PrincipalId] = Set.empty,
    providedHash: Option[String] = None,
    sourceId: Option[String] = None
  ): IO[DocumentUpsertResponse] = {
    val contentHash = providedHash.getOrElse(DocumentIngestion.contentHash(content))

    def ingest(action: String): IO[DocumentUpsertResponse] =
      // Register the caller's hash, so the next upsert with the same hash is unchanged
      ingestIntoCollection(collectionPath, documentId, content, metadata, readableBy, contentHash, sourceId)
        .map(result => DocumentUpsertResponse(result.documentId, result.chunks, action, result.message))

    (DocumentIngestion.parsePath(collectionPath), documentRegistry.get(documentId)).flatMapN {
      case (path, Some(existing))
          if existing.contentHash == contentHash &&
            existing.collection.getOrElse(DefaultCollection) == path.value &&
            existing.readableBy == readableBy.map(_.value) =>
        // Content, collection and access list unchanged - skip re-indexing
        claimForSource(existing, sourceId).as(unchanged(documentId, existing.chunkCount, contentHash))

      case (_, existing) =>
        ingest(if (existing.isDefined) "updated" else "created")
    }
  }

  /** Delete a document from a specific collection. */
  def deleteFromCollection(collectionPath: String, documentId: String): IO[Long] =
    for {
      path <- DocumentIngestion.parsePath(collectionPath)
      deleted <- pipelines.withCurrent(r => blockingResult(r.deleteFromCollection(path, documentId)))
      _ <- chunkStore.deleteByDocument(documentId)
      _ <- documentRegistry.remove(documentId)
    } yield deleted

  /**
   * Permission mode: make sure the default collection exists and move vectors that have no
   * collection into it.
   *
   * Uses llm4s's own `PgSchemaManager` definitions: the default collection is a public (empty
   * `queryable_by`) leaf named `default`. Vectors written before permission mode was enabled -
   * or by an ingest path that bypassed collections - have `collection_id = NULL`, which
   * permission-filtered queries can never return; migrating them makes them searchable again.
   *
   * @return the number of vectors migrated
   */
  def ensureDefaultCollection: IO[Long] =
    (pipelines.hasPermissions, dataSource) match {
      case (false, _) => IO.pure(0L)
      case (true, None) =>
        IO.raiseError(new IllegalStateException("Permission mode needs the application's connection pool"))
      case (true, Some(ds)) =>
        pipelines.searchIndex.traverse(index => blockingResult(index.collections.get(CollectionPath.unsafe(DefaultCollection)))).map(_.flatten).flatMap {
          // llm4s migrates into a leaf only; failing here would keep the server from starting
          case Some(existing) if !existing.isLeaf =>
            IO(DocumentIngestion.logger.warn(
              s"Collection '$DefaultCollection' has sub-collections, so it takes no documents: vectors without a " +
                "collection were not migrated, and ingests that name no collection will fail"
            )).as(0L)
          case _ =>
            ConnectionPool.withTransaction(ds) { conn =>
              for {
                defaultId <- PgSchemaManager.createDefaultCollection(conn)
                migrated <- PgSchemaManager.migrateExistingVectors(conn, config.database.tableName, defaultId)
              } yield migrated
            }.flatMap(result => IO.fromEither(result.left.map(e => new RuntimeException(e.message))))
        }
    }

  /**
   * Permission mode, at startup: give registry entries with no readers the ones their vectors have,
   * and repair the entries of interrupted ingests ([[repairIncomplete]]). Servers from before the
   * registry recorded readers left entries without them, and the document endpoints would take
   * those as readable by anyone in the collection.
   */
  def restoreReaders: IO[Int] =
    (fillEmptyReaders, repairIncomplete(None)).mapN(_ + _)

  /**
   * Make the registry entries of ingests that did not finish (of one document, or all) describe the
   * vectors that are there: their collection, readers and metadata, whether the ingest stopped
   * before or after writing them. The hash stays incomplete, so the next upsert indexes the
   * document again. An entry registered for a new document that got no vectors is removed. One
   * whose vectors do not all agree stays restricted.
   *
   * shortcut: another replica's ingest running at this moment is not detected, so its entry may
   * admit the old readers until it finishes; needs a lock per document if that ever matters
   */
  private def repairIncomplete(documentId: Option[String]): IO[Int] =
    dataSource.fold(IO.pure(0)) { ds =>
      ConnectionPool.withTransaction(ds) { conn =>
        val vectors = config.database.tableName
        val entries = "r.content_hash = ? AND (?::text IS NULL OR r.document_id = ?)"
        // What moveDocument adds to each chunk's metadata is left out: docId, chunkIndex and chunk.*
        val repair =
          s"""UPDATE document_registry r SET
             |  collection = NULLIF(v.path, '$DefaultCollection'),
             |  readable_by = v.readable_by,
             |  chunk_count = v.chunks,
             |  metadata = (SELECT COALESCE(jsonb_object_agg(m.key, m.value), '{}') FROM jsonb_each(v.metadata) m
             |              WHERE m.key NOT IN ('docId', 'chunkIndex') AND NOT starts_with(m.key, 'chunk.'))
             |             || CASE v.path WHEN '$DefaultCollection' THEN '{}' ELSE jsonb_build_object('collection', v.path) END
             |FROM document_registry i CROSS JOIN LATERAL (
             |  SELECT MIN(c.path) AS path, MIN(e.readable_by) AS readable_by, COUNT(*) AS chunks, (array_agg(e.metadata))[1] AS metadata
             |  FROM $vectors e JOIN llm4s_collections c ON c.id = e.collection_id
             |  WHERE e.metadata @> jsonb_build_object('docId', i.document_id)
             |  HAVING MIN(c.path) = MAX(c.path) AND MIN(e.readable_by) = MAX(e.readable_by)
             |) v
             |WHERE i.document_id = r.document_id AND i.content_hash = r.content_hash AND $entries""".stripMargin
        val removeUnindexed =
          s"""DELETE FROM document_registry r WHERE r.chunk_count = 0 AND $entries
             |  AND NOT EXISTS (SELECT 1 FROM $vectors e WHERE e.metadata @> jsonb_build_object('docId', r.document_id))""".stripMargin
        Seq(repair, removeUnindexed).map(sql => Using.resource(conn.prepareStatement(sql)) { stmt =>
          stmt.setString(1, DocumentIngestion.IncompleteHash)
          stmt.setString(2, documentId.orNull)
          stmt.setString(3, documentId.orNull)
          stmt.executeUpdate()
        }).sum
      }
    }

  private def fillEmptyReaders: IO[Int] =
    dataSource.fold(IO.pure(0)) { ds =>
      ConnectionPool.withConnection(ds) { conn =>
        Using.resource(conn.createStatement())(_.executeUpdate(
          s"""UPDATE document_registry r SET readable_by = v.readable_by
             |FROM ${config.database.tableName} v
             |WHERE r.document_id = v.metadata->>'docId' AND r.readable_by = '{}'
             |  AND cardinality(v.readable_by) > 0""".stripMargin
        ))
      }
    }
}

object DocumentIngestion {

  private val logger = org.slf4j.LoggerFactory.getLogger(classOf[DocumentIngestion])

  /** Tika metadata kept on an uploaded document (lower-cased keys; `dc:` is dropped). */
  private val ExtractedMetadataKeys: Set[String] = Set("dc:title", "title", "dc:creator", "author")

  /**
   * The registered hash of a document whose stores are being changed, or were when an update was
   * interrupted. No content hashes to it, so the next upsert indexes the document again.
   */
  val IncompleteHash: String = "incomplete"

  /**
   * The registered collection of a document that is moving to another one, or was when the move was
   * interrupted: its vectors are in one of the two. Not a valid collection path, so neither a user
   * nor a collection-restricted token has access to it.
   */
  val MovingCollection: String = "(moving)"

  /** What llm4s stores for "nobody but an administrator" (`Visibility.Nobody`): no principal has id 0. */
  private val Nobody: Set[Int] = Set(0)

  /**
   * Readers that both access lists admit. An empty list admits everyone in the collection, so it
   * does not narrow the other; lists with no principal in common admit nobody.
   */
  private[service] def readersOfBoth(a: Set[Int], b: Set[Int]): Set[Int] =
    if (a.isEmpty) b
    else if (b.isEmpty) a
    else Some(a.intersect(b)).filter(_.nonEmpty).getOrElse(Nobody)

  /** SHA-256 of the content, for change detection. */
  def contentHash(content: String): String =
    MessageDigest.getInstance("SHA-256").digest(content.getBytes("UTF-8")).map("%02x".format(_)).mkString

  def parsePath(path: String): IO[CollectionPath] =
    IO.fromEither(
      CollectionPath.create(path).left.map(e => InvalidRequestError(s"Invalid collection path '$path': ${e.message}"))
    )
}
