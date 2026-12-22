package org.llm4s.ragbox.registry

import cats.effect.IO
import io.circe.parser._
import io.circe.syntax._
import org.llm4s.rag.permissions.UserAuthorization
import org.llm4s.ragbox.db.ConnectionPool
import org.llm4s.ragbox.model.CollectionStats

import java.sql.{Connection, ResultSet, Timestamp}
import java.time.Instant
import javax.sql.DataSource

/**
 * PostgreSQL-backed document registry.
 *
 * Persists document tracking information to PostgreSQL for durability
 * across application restarts.
 */
class PgDocumentRegistry(dataSource: DataSource) extends DocumentRegistry {
  import PgDocumentRegistry.{EntryColumns, ReadableBy}

  override def get(documentId: String): IO[Option[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      s"""SELECT $EntryColumns
        |FROM document_registry WHERE document_id = ?""".stripMargin
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setString(1, documentId)
      val rs = stmt.executeQuery()
      if (rs.next()) Some(rowToEntry(rs)) else None
    } finally {
      stmt.close()
    }
  }

  override def put(entry: DocumentEntry): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      """INSERT INTO document_registry (document_id, content_hash, chunk_count, metadata, collection, indexed_at, updated_at, readable_by, source_id)
        |VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
        |ON CONFLICT (document_id) DO UPDATE SET
        |    content_hash = EXCLUDED.content_hash,
        |    chunk_count = EXCLUDED.chunk_count,
        |    metadata = EXCLUDED.metadata,
        |    collection = EXCLUDED.collection,
        |    updated_at = EXCLUDED.updated_at,
        |    readable_by = EXCLUDED.readable_by,
        |    source_id = EXCLUDED.source_id""".stripMargin
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setString(1, entry.documentId)
      stmt.setString(2, entry.contentHash)
      stmt.setInt(3, entry.chunkCount)
      stmt.setString(4, entry.metadata.asJson.noSpaces)
      stmt.setString(5, entry.collection.orNull)
      stmt.setTimestamp(6, Timestamp.from(entry.indexedAt))
      stmt.setTimestamp(7, Timestamp.from(entry.updatedAt))
      stmt.setArray(8, connection.createArrayOf("integer", entry.readableBy.toSeq.sorted.map(Int.box).toArray))
      stmt.setString(9, entry.sourceId.orNull)
      stmt.executeUpdate()
    } finally {
      stmt.close()
    }
  }

  override def remove(documentId: String): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "DELETE FROM document_registry WHERE document_id = ?"
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setString(1, documentId)
      stmt.executeUpdate()
    } finally {
      stmt.close()
    }
  }

  override def contains(documentId: String): IO[Boolean] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT 1 FROM document_registry WHERE document_id = ?"
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setString(1, documentId)
      val rs = stmt.executeQuery()
      rs.next()
    } finally {
      stmt.close()
    }
  }

  override def listIds(): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT document_id FROM document_registry ORDER BY indexed_at"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listEntries(): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      s"""SELECT $EntryColumns
        |FROM document_registry ORDER BY indexed_at""".stripMargin
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      while (rs.next()) {
        entries += rowToEntry(rs)
      }
      entries.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listEntriesSince(since: Instant): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql =
      s"""SELECT $EntryColumns
        |FROM document_registry WHERE updated_at > ? ORDER BY updated_at""".stripMargin
    val stmt = connection.prepareStatement(sql)
    try {
      stmt.setTimestamp(1, Timestamp.from(since))
      val rs = stmt.executeQuery()
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      while (rs.next()) {
        entries += rowToEntry(rs)
      }
      entries.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listEntriesPage(
    since: Option[Instant],
    collections: CollectionScope,
    offset: Int,
    limit: Int,
    source: Option[String]
  ): IO[DocumentEntryPage] = ConnectionPool.withConnection(dataSource) { connection =>
    page(
      connection,
      since.toList.map(s => Condition("updated_at > ?", Timestamp.from(s))) ++
        inScope(connection, collections) ++
        source.toList.map(Condition("source_id = ?", _)),
      if (since.isDefined) "updated_at, document_id" else "indexed_at, document_id",
      offset, limit
    )
  }

  override def listReadablePage(
    collections: CollectionScope,
    auth: UserAuthorization,
    collection: Option[String],
    search: Option[String],
    offset: Int,
    limit: Int
  ): IO[DocumentEntryPage] =
    // PostgreSQL text cannot hold NUL (it would refuse the parameter), so nothing matches it
    if ((collection ++ search).exists(_.contains('\u0000'))) IO.pure(DocumentEntryPage(Seq.empty, 0))
    else ConnectionPool.withConnection(dataSource) { connection =>
      page(
        connection,
        inScope(connection, collections) ++
          List(Condition(ReadableBy, auth.isAdmin, principalIds(connection, auth))) ++
          collection.toList.map(Condition("COALESCE(collection, metadata->>'collection') = ?", _)) ++
          // Both sides lower-cased by the database, so they always agree (in a database with the C locale,
          // for ASCII letters only). A missing filename shows as the id, which is searched anyway
          search.toList.map(q => Condition(
            Seq("document_id", "metadata->>'filename'", "metadata->>'title'")
              .map(field => s"strpos(lower($field), lower(?)) > 0").mkString("(", " OR ", ")"),
            q, q, q
          )),
        // "C": by code point, whatever the database's locale
        "date_trunc('milliseconds', updated_at) DESC, document_id COLLATE \"C\"",
        offset, limit
      )
    }

  /** A `WHERE` condition and the values of its parameters. */
  private final case class Condition(sql: String, values: Any*)

  /** [[CollectionScope]] in SQL. Names are compared as plain text, so `%`, `_` and `\` are nothing special. */
  private def inScope(connection: Connection, scope: CollectionScope): List[Condition] = {
    def array(names: Set[String]) = connection.createArrayOf("text", names.toArray[AnyRef])
    scope match {
      case CollectionScope.All => Nil
      case CollectionScope.Under(roots) => List(Condition(
        "EXISTS (SELECT 1 FROM unnest(?::text[]) AS a(c) " +
          "WHERE COALESCE(collection, 'default') = a.c OR left(COALESCE(collection, 'default'), length(a.c) + 1) = a.c || '/')",
        array(roots)
      ))
      case CollectionScope.Exactly(names) => List(Condition("COALESCE(collection, 'default') = ANY(?::text[])", array(names)))
    }
  }

  private def principalIds(connection: Connection, auth: UserAuthorization): java.sql.Array =
    connection.createArrayOf("integer", auth.asSeq.map(Int.box).toArray)

  /** The page of entries that meet `conditions`, and how many do in all, in one query. */
  private def page(connection: Connection, conditions: List[Condition], order: String, offset: Int, limit: Int): DocumentEntryPage = {
    val matching = "FROM document_registry" + (if (conditions.isEmpty) "" else conditions.map(_.sql).mkString(" WHERE ", " AND ", ""))
    val values = conditions.flatMap(_.values)
    def query[A](sql: String, values: Seq[Any])(read: ResultSet => A): A = {
      val stmt = connection.prepareStatement(sql)
      try {
        values.zipWithIndex.foreach { case (value, i) => stmt.setObject(i + 1, value) }
        read(stmt.executeQuery())
      } finally {
        stmt.close()
      }
    }
    // The count is a subquery rather than COUNT(*) OVER (), which would carry every matching row
    // through the sort whole
    val (entries, total) = query(
      s"SELECT $EntryColumns, (SELECT COUNT(*) $matching) AS total $matching ORDER BY $order OFFSET ? LIMIT ?",
      values ++ values ++ Seq(offset, limit)
    ) { rs =>
      val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
      var total = 0
      while (rs.next()) {
        entries += rowToEntry(rs)
        total = rs.getInt("total")
      }
      (entries.toSeq, total)
    }
    if (entries.nonEmpty || offset == 0) DocumentEntryPage(entries, total)
    // Past the last page there is no row to carry the total, so count separately
    else DocumentEntryPage(Seq.empty, query(s"SELECT COUNT(*) $matching", values)(rs => if (rs.next()) rs.getInt(1) else 0))
  }

  override def ingestionTimes(): IO[(Option[Instant], Option[Instant])] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery("SELECT MIN(indexed_at), MAX(updated_at) FROM document_registry")
      if (rs.next()) (Option(rs.getTimestamp(1)).map(_.toInstant), Option(rs.getTimestamp(2)).map(_.toInstant))
      else (None, None)
    } finally {
      stmt.close()
    }
  }

  override def getMultiple(documentIds: Seq[String]): IO[Seq[DocumentEntry]] = ConnectionPool.withConnection(dataSource) { connection =>
    if (documentIds.isEmpty) {
      Seq.empty
    } else {
      // Use ANY with array for efficient batch lookup
      val sql =
        s"""SELECT $EntryColumns
          |FROM document_registry WHERE document_id = ANY(?)""".stripMargin
      val stmt = connection.prepareStatement(sql)
      try {
        val array = connection.createArrayOf("text", documentIds.toArray)
        stmt.setArray(1, array)
        val rs = stmt.executeQuery()
        val entries = scala.collection.mutable.ArrayBuffer.empty[DocumentEntry]
        while (rs.next()) {
          entries += rowToEntry(rs)
        }
        entries.toSeq
      } finally {
        stmt.close()
      }
    }
  }

  override def listIdsByCollection(collection: String): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    // Handle "default" as the pseudo-collection for documents without explicit collection
    val (sql, useParam) = if (collection == "default") {
      ("SELECT document_id FROM document_registry WHERE collection IS NULL ORDER BY indexed_at", false)
    } else {
      ("SELECT document_id FROM document_registry WHERE collection = ? ORDER BY indexed_at", true)
    }
    val stmt = connection.prepareStatement(sql)
    try {
      if (useParam) stmt.setString(1, collection)
      val rs = stmt.executeQuery()
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listIdsBySource(sourceId: String): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.prepareStatement("SELECT document_id FROM document_registry WHERE source_id = ?")
    try {
      stmt.setString(1, sourceId)
      val rs = stmt.executeQuery()
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  override def listCollections(): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    // First get all distinct non-null collections
    val sql = "SELECT DISTINCT collection FROM document_registry WHERE collection IS NOT NULL ORDER BY collection"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      val collections = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        collections += rs.getString("collection")
      }
      // Also check if there are documents with no collection (legacy/default)
      val defaultCheckSql = "SELECT EXISTS(SELECT 1 FROM document_registry WHERE collection IS NULL)"
      val defaultCheck = connection.createStatement()
      try {
        val defaultRs = defaultCheck.executeQuery(defaultCheckSql)
        val hasDefault = defaultRs.next() && defaultRs.getBoolean(1)
        if (hasDefault) {
          // Prepend "default" for documents without explicit collection
          ("default" +: collections.toSeq)
        } else {
          collections.toSeq
        }
      } finally {
        defaultCheck.close()
      }
    } finally {
      stmt.close()
    }
  }

  override def count(): IO[Int] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT COUNT(*) FROM document_registry"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      if (rs.next()) rs.getInt(1) else 0
    } finally {
      stmt.close()
    }
  }

  override def countByCollection(collection: String): IO[Int] = ConnectionPool.withConnection(dataSource) { connection =>
    // Handle "default" as the pseudo-collection for documents without explicit collection
    val (sql, useParam) = if (collection == "default") {
      ("SELECT COUNT(*) FROM document_registry WHERE collection IS NULL", false)
    } else {
      ("SELECT COUNT(*) FROM document_registry WHERE collection = ?", true)
    }
    val stmt = connection.prepareStatement(sql)
    try {
      if (useParam) stmt.setString(1, collection)
      val rs = stmt.executeQuery()
      if (rs.next()) rs.getInt(1) else 0
    } finally {
      stmt.close()
    }
  }

  override def clear(): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.createStatement()
    try {
      stmt.execute("DELETE FROM document_registry")
    } finally {
      stmt.close()
    }
  }

  /** Computed in SQL, so the registry's ids are never all loaded into memory. */
  override def findOrphans(keepIds: Set[String]): IO[Seq[String]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.prepareStatement(
      "SELECT document_id FROM document_registry WHERE NOT (document_id = ANY(?)) ORDER BY indexed_at"
    )
    try {
      stmt.setArray(1, connection.createArrayOf("text", keepIds.toArray[AnyRef]))
      val rs = stmt.executeQuery()
      val ids = scala.collection.mutable.ArrayBuffer.empty[String]
      while (rs.next()) {
        ids += rs.getString("document_id")
      }
      ids.toSeq
    } finally {
      stmt.close()
    }
  }

  /** One `GROUP BY` instead of a count query per collection. */
  override def countsByCollection(): IO[Map[String, Int]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(
        "SELECT COALESCE(collection, 'default') AS coll, COUNT(*) FROM document_registry GROUP BY 1"
      )
      val counts = Map.newBuilder[String, Int]
      while (rs.next()) {
        counts += rs.getString(1) -> rs.getInt(2)
      }
      counts.result()
    } finally {
      stmt.close()
    }
  }

  override def readableCounts(auth: UserAuthorization): IO[Seq[CollectionStats]] = ConnectionPool.withConnection(dataSource) { connection =>
    val stmt = connection.prepareStatement(
      s"""SELECT COALESCE(collection, 'default'), COUNT(*) FILTER (WHERE readable),
        |       COALESCE(SUM(chunk_count) FILTER (WHERE readable), 0)
        |FROM (SELECT collection, chunk_count, $ReadableBy AS readable FROM document_registry) d
        |GROUP BY 1""".stripMargin
    )
    try {
      stmt.setBoolean(1, auth.isAdmin)
      stmt.setArray(2, principalIds(connection, auth))
      val rs = stmt.executeQuery()
      val counts = Seq.newBuilder[CollectionStats]
      while (rs.next()) {
        counts += CollectionStats(rs.getString(1), rs.getInt(2), rs.getInt(3))
      }
      counts.result()
    } finally {
      stmt.close()
    }
  }

  override def getSyncInfo(): IO[SyncInfo] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "SELECT last_sync_time FROM sync_status WHERE id = 1"
    val stmt = connection.createStatement()
    try {
      val rs = stmt.executeQuery(sql)
      if (rs.next()) {
        val ts = rs.getTimestamp("last_sync_time")
        SyncInfo(Option(ts).map(_.toInstant))
      } else {
        SyncInfo(None)
      }
    } finally {
      stmt.close()
    }
  }

  override def markSyncComplete(): IO[Unit] = ConnectionPool.withConnection(dataSource) { connection =>
    val sql = "UPDATE sync_status SET last_sync_time = NOW() WHERE id = 1"
    val stmt = connection.createStatement()
    try {
      stmt.executeUpdate(sql)
    } finally {
      stmt.close()
    }
  }

  override def close(): IO[Unit] = IO.unit

  private def rowToEntry(rs: ResultSet): DocumentEntry = {
    val metadataJson = rs.getString("metadata")
    val metadata: Map[String, String] = parse(metadataJson)
      .flatMap(_.as[Map[String, String]])
      .getOrElse(Map.empty)

    DocumentEntry(
      documentId = rs.getString("document_id"),
      contentHash = rs.getString("content_hash"),
      chunkCount = rs.getInt("chunk_count"),
      metadata = metadata,
      collection = Option(rs.getString("collection")),
      indexedAt = rs.getTimestamp("indexed_at").toInstant,
      updatedAt = rs.getTimestamp("updated_at").toInstant,
      readableBy = Option(rs.getArray("readable_by"))
        .map(_.getArray.asInstanceOf[Array[java.lang.Integer]].map(_.intValue).toSet)
        .getOrElse(Set.empty),
      sourceId = Option(rs.getString("source_id"))
    )
  }
}

object PgDocumentRegistry {

  /** Columns read into a [[DocumentEntry]] by `rowToEntry`. */
  private val EntryColumns =
    "document_id, content_hash, chunk_count, metadata, collection, indexed_at, updated_at, readable_by, source_id"

  /** [[DocumentEntry.readableTo]] in SQL; its parameters are `auth.isAdmin` and the ids of `auth`. */
  private val ReadableBy = "(? OR readable_by = '{}' OR readable_by && ?)"

  /**
   * A PostgreSQL document registry. The schema is managed by Flyway ([[org.llm4s.ragbox.db.Migrations]]); this does no I/O.
   */
  def apply(dataSource: DataSource): IO[PgDocumentRegistry] = IO.pure(new PgDocumentRegistry(dataSource))
}
