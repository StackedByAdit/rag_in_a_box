package org.llm4s.ragbox.testkit

import org.llm4s.ragbox.registry.DocumentEntry

/**
 * The document listing in memory, as `GET /api/v1/documents` did it before it was a SQL query:
 * what [[InMemoryDocumentRegistry]] does, and what the SQL is compared with.
 */
object DocumentListing {

  /** The entries `admits` lets through that match the filters, most recently updated first. */
  def list(
    entries: Seq[DocumentEntry],
    admits: DocumentEntry => Boolean,
    collection: Option[String],
    search: Option[String]
  ): Seq[DocumentEntry] = {
    val query = search.map(_.toLowerCase)
    entries
      .filter(admits)
      .filter(e => collection.forall(c => e.collection.orElse(e.metadata.get("collection")).contains(c)))
      .filter { e =>
        query.forall { q =>
          e.documentId.toLowerCase.contains(q) ||
          e.metadata.getOrElse("filename", e.documentId).toLowerCase.contains(q) ||
          e.metadata.get("title").exists(_.toLowerCase.contains(q))
        }
      }
      .sortBy(e => (-e.updatedAt.toEpochMilli, e.documentId))
  }
}
