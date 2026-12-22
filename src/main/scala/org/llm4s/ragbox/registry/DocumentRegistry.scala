package org.llm4s.ragbox.registry

import cats.effect.IO
import cats.syntax.all._
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.ragbox.model.CollectionStats

import java.time.Instant

/**
 * Entry representing an indexed document in the registry.
 *
 * @param documentId Unique document identifier
 * @param contentHash Hash of the document content (the client's, or a SHA-256) for change detection;
 *                    `DocumentIngestion.IncompleteHash` while an update is unfinished
 * @param chunkCount Number of chunks created from the document
 * @param metadata Document metadata
 * @param collection Optional collection name for grouping documents;
 *                   `DocumentIngestion.MovingCollection` while a move is unfinished
 * @param indexedAt When the document was first indexed
 * @param updatedAt When the document was last updated
 * @param readableBy Principal ids (llm4s `PrincipalId.value`) the document's vectors were
 *                   restricted to when ingested in permission mode; empty means "inherit from
 *                   the collection", and only 0 (no principal's id) nobody but administrators, while
 *                   an update is unfinished. Decides who may see and change the document (see
 *                   [[readableTo]]), and part of the upsert change check, so an
 *                   access-list-only change is re-applied.
 * @param sourceId The configured ingestion source that owns the document, if any. A source's
 *                 sync removes only documents it owns, so sources never delete each other's
 *                 documents (or ones uploaded through the API).
 */
final case class DocumentEntry(
  documentId: String,
  contentHash: String,
  chunkCount: Int,
  metadata: Map[String, String],
  collection: Option[String],
  indexedAt: Instant,
  updatedAt: Instant,
  readableBy: Set[Int] = Set.empty,
  sourceId: Option[String] = None
) {

  /**
   * Whether the document's own access list admits `auth`; its collection must admit it too. This is
   * llm4s's search rule (`PgSearchIndex.permissionFilter`), in SQL
   * `readable_by = '{}' OR readable_by && ?` with `auth.asSeq`, and no condition for an administrator.
   */
  def readableTo(auth: UserAuthorization): Boolean =
    auth.isAdmin || readableBy.isEmpty || auth.asSeq.exists(readableBy.contains)
}

/**
 * A page of document entries and how many match in all.
 */
final case class DocumentEntryPage(entries: Seq[DocumentEntry], total: Int)

/**
 * Sync status information.
 *
 * @param lastSyncTime When the last sync was completed
 */
final case class SyncInfo(
  lastSyncTime: Option[Instant]
)

/**
 * Which collections a caller may see. A predicate on collection names ("default" for documents
 * with none) that is also data, so [[PgDocumentRegistry]] can apply the same rule in SQL.
 */
enum CollectionScope extends (String => Boolean) {
  case All
  /** `roots` and the collections below them (`a/b` is below `a`): an access token's restriction. */
  case Under(roots: Set[String])
  /** Just `names`: the collections a user may query, where a sub-collection has its own readers. */
  case Exactly(names: Set[String])

  def apply(collection: String): Boolean = this match {
    case All => true
    case Under(roots) => roots.exists(root => collection == root || collection.startsWith(root + "/"))
    case Exactly(names) => names.contains(collection)
  }
}

/**
 * Trait for document registry operations.
 *
 * The document registry tracks which documents have been ingested,
 * their content hashes for change detection, and sync status.
 */
trait DocumentRegistry {

  /**
   * Get a document entry by ID.
   */
  def get(documentId: String): IO[Option[DocumentEntry]]

  /**
   * Put or update a document entry.
   */
  def put(entry: DocumentEntry): IO[Unit]

  /**
   * Remove a document entry.
   */
  def remove(documentId: String): IO[Unit]

  /**
   * Check if a document exists in the registry.
   */
  def contains(documentId: String): IO[Boolean]

  /**
   * List all document IDs.
   */
  def listIds(): IO[Seq[String]]

  /**
   * List all document entries (full details).
   */
  def listEntries(): IO[Seq[DocumentEntry]]

  /**
   * List document entries modified since a given time.
   */
  def listEntriesSince(since: Instant): IO[Seq[DocumentEntry]]

  /**
   * A page of entries for the sync API: those updated after `since` (ordered by update time)
   * or all (ordered by indexing time), restricted to `collections` ("default" is the documents
   * with no collection), and to the documents sync source `source` owns when given.
   *
   * The default filters [[listEntries]] in memory; database registries override it with a
   * paged query.
   */
  def listEntriesPage(
    since: Option[Instant],
    collections: CollectionScope,
    offset: Int,
    limit: Int,
    source: Option[String] = None
  ): IO[DocumentEntryPage] =
    since.fold(listEntries())(listEntriesSince).map { entries =>
      val visible = entries.filter(e =>
        collections(e.collection.getOrElse("default")) && source.forall(s => e.sourceId.contains(s)))
      DocumentEntryPage(visible.slice(offset, offset + limit), visible.size)
    }

  /**
   * A page of the documents in `collections` that `auth` may read ([[DocumentEntry.readableTo]]),
   * most recently updated first (to the millisecond, then by id).
   *
   * @param collection only documents shown under this collection: their own or, when they have
   *                   none, the one their metadata names
   * @param search only documents whose id, filename or title contains this text, ignoring case
   */
  def listReadablePage(
    collections: CollectionScope,
    auth: UserAuthorization,
    collection: Option[String],
    search: Option[String],
    offset: Int,
    limit: Int
  ): IO[DocumentEntryPage]

  /**
   * When the earliest current document was indexed and the latest one updated (None when there
   * are none). The default reads [[listEntries]]; database registries override it.
   */
  def ingestionTimes(): IO[(Option[Instant], Option[Instant])] =
    listEntries().map { entries =>
      (entries.map(_.indexedAt).minOption, entries.map(_.updatedAt).maxOption)
    }

  /**
   * Get multiple document entries by ID (batch lookup).
   */
  def getMultiple(documentIds: Seq[String]): IO[Seq[DocumentEntry]]

  /**
   * List document IDs in a specific collection.
   */
  def listIdsByCollection(collection: String): IO[Seq[String]]

  /**
   * List the IDs of documents owned by an ingestion source.
   */
  def listIdsBySource(sourceId: String): IO[Seq[String]]

  /**
   * List all unique collection names.
   */
  def listCollections(): IO[Seq[String]]

  /**
   * Get total document count.
   */
  def count(): IO[Int]

  /**
   * Get document count in a specific collection.
   */
  def countByCollection(collection: String): IO[Int]

  /**
   * Document count per collection, keyed like [[listCollections]] ("default" for documents with
   * no collection). Implementations backed by a database should override this with a single
   * query; the default issues one count per collection.
   */
  def countsByCollection(): IO[Map[String, Int]] =
    listCollections().flatMap { collections =>
      collections.toList.traverse(c => countByCollection(c).map(c -> _)).map(_.toMap)
    }

  /**
   * For every collection with documents ("default" for documents with none), how many of them
   * `auth` may read ([[DocumentEntry.readableTo]]) and those documents' chunks. Zeros when it may
   * read none. The default reads [[listEntries]]; database registries override it with a query.
   */
  def readableCounts(auth: UserAuthorization): IO[Seq[CollectionStats]] =
    listEntries().map(_.groupBy(_.collection.getOrElse("default")).toSeq.map { case (name, entries) =>
      val readable = entries.filter(_.readableTo(auth))
      CollectionStats(name, readable.size, readable.map(_.chunkCount).sum)
    })

  /**
   * Clear all document entries.
   */
  def clear(): IO[Unit]

  /**
   * Get documents not in the provided keep list.
   */
  def findOrphans(keepIds: Set[String]): IO[Seq[String]]

  /**
   * Get sync status.
   */
  def getSyncInfo(): IO[SyncInfo]

  /**
   * Mark sync as completed.
   */
  def markSyncComplete(): IO[Unit]

  /**
   * Close any resources.
   */
  def close(): IO[Unit]
}
