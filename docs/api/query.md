---
layout: page
title: Query API
parent: API Reference
nav_order: 4
---

# Query API
{: .no_toc }

Retrieve relevant chunks and generate answers with the configured LLM.
{: .fs-6 .fw-300 }

## Table of Contents
{: .no_toc .text-delta }

1. TOC
{:toc}

---

**Auth (all endpoints):** Authenticated; access tokens need the `query` scope. A
collection-restricted token must pass a `collection` pattern inside its restriction (the default
`*` is refused with `403`).

## Collection Patterns

| Pattern | Matches |
|---------|---------|
| `*` | All collections (default) |
| `exact/name` | That collection only |
| `parent/*` | Direct children of `parent` |
| `parent/**` | All descendants of `parent` |

## Who the Query Runs As

In permission mode (PostgreSQL search index available), results are filtered by the
authenticated caller's collection permissions and each document's `readableBy`
(see [Permissions](/guide/permissions)). `X-User-Id` / `X-Group-Ids` are only honoured from an
administrator credential with `AUTH_TRUSTED_PROXY_HEADERS=true`. Without permission mode every
caller sees every document, except that a collection-restricted token gets `403`, because its
results could not be limited to its collections.

---

## Query with Answer {#query}

```
POST /api/v1/query
```

### Request Body

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `question` | string | Yes | The question (at most 10,000 characters) |
| `collection` | string | No | Collection pattern (default `*`) |
| `topK` | integer | No | Chunks to retrieve, at least 1 (default: the runtime `topK`, initially `RAG_TOP_K` = 5) |
| `includeMetadata` | boolean | No | `false` returns contexts with an empty `metadata` (`documentId` and `chunkIndex` remain). Default `true` |
| `experimentId` | string | No | Route the query through this running [experiment](/api/experiments); otherwise the single running experiment (if any) applies |
| `overrides` | object | No | Per-request settings, see below |

`overrides` fields: `topK`, `fusionStrategy` (`rrf`, `weighted`, `vector_only`,
`keyword_only`), `systemPrompt`, `llmTemperature`, `similarityThreshold`. Precedence is experiment group config,
then `overrides`, then `topK`, then the runtime settings.

`similarityThreshold` (0 to 1) drops retrieved chunks whose vector (cosine) similarity is below
it: they are neither sent to the LLM nor returned. It is compared with each chunk's vector
similarity, not with `score` (see [Scores](#scores)). Chunks found by keyword search only have no
similarity and are dropped too. `0` is no threshold, and with `keyword_only` fusion, which
computes no similarities, the threshold does not apply. `metrics.chunksRetrieved` counts the
chunks retrieved and `chunksUsed` those the answer was generated from.

The threshold is a cosine similarity. llm4s states its own minimum score as `(1 + cosine) / 2`;
ragbox converts between the two, so do not convert it yourself.

`llmTemperature` (0 to 2) is the temperature the answer is generated at; without it, the runtime
`llmTemperature` applies.

### Example

```bash
curl -X POST http://localhost:8080/api/v1/query \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $RAGBOX_TOKEN" \
  -d '{
    "question": "How do I configure authentication?",
    "collection": "docs/**",
    "topK": 5
  }'
```

### Response

```json
{
  "answer": "Set the AUTH_MODE environment variable [1]...",
  "contexts": [
    {
      "content": "Authentication can be configured using...",
      "score": 0.92,
      "metadata": { "filename": "auth-guide.md", "collection": "docs/guides" },
      "documentId": "doc-123",
      "chunkIndex": 0
    }
  ],
  "citations": [1],
  "usage": {
    "promptTokens": 450,
    "completionTokens": 120,
    "totalTokens": 570
  },
  "metrics": {
    "embeddingLatencyMs": 41,
    "searchLatencyMs": 12,
    "llmLatencyMs": 1830,
    "chunksRetrieved": 5,
    "chunksUsed": 5,
    "embeddingTokens": 9,
    "promptTokens": 450,
    "completionTokens": 120,
    "costUsd": 0.0023
  },
  "queryId": "5b0c2f4e-8a1d-4c7b-9e3f-0a1b2c3d4e5f"
}
```

`queryId` is the query's log id: pass it to [`POST /api/v1/feedback`](/api/analytics#feedback)
to rate the answer (only you, or an administrator, may).

`contexts` are the chunks the answer was generated from, in the order the LLM was given them.
llm4s leaves out duplicate chunks and chunks that do not fit its context token budget, so there can
be fewer than `topK`. `citations` lists the contexts the answer cites as `[n]`, numbered from 1:
`[1]` is `contexts[0]`. The default system prompt asks for such citations; with a custom prompt
that does not, the list is usually empty.

When nothing relevant is found, `contexts` is empty and `answer` is llm4s's fixed text ("I could
not find anything relevant to the question in the indexed documents."). The LLM is not called, so
`usage` and `metrics.llmLatencyMs` are `null`.

### Scores {#scores}

A context's `score` is what ranked it, and its scale depends on the settings:

| Settings | `score` |
|----------|---------|
| `vector_only`, no reranking | Vector (cosine) similarity, 0 to 1: the scale of `similarityThreshold` |
| `rrf` | Rank score, about 1/(k + rank) |
| `weighted` | llm4s's weighted sum of vector and keyword scores |
| `keyword_only` | Keyword (full-text) score |
| Any, with reranking | The reranker's relevance score |

`usage` is the answer completion's token usage. `metrics` comes from llm4s tracing: the
query's embedding, search and answer-generation latencies, tokens over every completion it
made (including query rewriting and LLM reranking, when enabled), and an estimated cost for
models whose pricing llm4s knows. Optional figures are `null` when unknown. Every query
(successful or failed) is recorded in the [query log](/api/analytics).

---

## Streaming Query {#stream}

```
POST /api/v1/query/stream
```

Same request body as [`/query`](#query). The response is `text/event-stream` with these
events, each `data` a JSON object:

| Event | Data |
|-------|------|
| `start` | `{"queryId", "timestamp"}` |
| `context` | `{"context": <context item>, "index", "timestamp"}`, one per chunk the answer is generated from, before the LLM is called |
| `chunk` | `{"chunk", "timestamp"}`, the next piece of the answer's text, as the LLM generates it |
| `answer` | `{"answer", "citations", "timestamp"}`, the whole answer, after its chunks, and the contexts it cites (from 1, so `1` is the context with `index` 0) |
| `usage` | `{"usage": {"promptTokens", "completionTokens", "totalTokens"}, "timestamp"}`, when known |
| `complete` | `{"queryId", "totalContexts", "timestamp"}`; `queryId` (as in `start`) is the query-log id for `POST /feedback` |
| `error` | `{"error": "query_failed", "message", "timestamp"}`, the last event of a query that failed, at any point after `start` |

```
event: start
data: {"queryId":"5b0c...","timestamp":"2026-01-15T10:30:00Z"}

event: context
data: {"context":{"content":"...","score":0.92,"metadata":{},"documentId":"doc-123","chunkIndex":0},"index":0,"timestamp":"..."}

event: chunk
data: {"chunk":"Set the","timestamp":"..."}

event: chunk
data: {"chunk":" AUTH_MODE environment variable...","timestamp":"..."}

event: answer
data: {"answer":"Set the AUTH_MODE environment variable...","citations":[],"timestamp":"..."}

event: complete
data: {"queryId":"5b0c...","totalContexts":1,"timestamp":"..."}
```

The answer is streamed as the LLM generates it (llm4s `RAG.queryWithAnswerStreaming`): append the
`chunk` events to show it as it arrives; the `answer` event then carries the whole text.
Validation and authorization failures are ordinary JSON error responses, not events.

---

## Search Only {#search}

Retrieve chunks without calling the LLM.

```
POST /api/v1/search
```

### Request Body

| Field | Type | Required | Description |
|-------|------|----------|-------------|
| `query` | string | Yes | The search query (at most 10,000 characters) |
| `collection` | string | No | Collection pattern (default `*`) |
| `topK` | integer | No | Chunks to return (default: runtime `topK`) |

### Example

```bash
curl -X POST http://localhost:8080/api/v1/search \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $RAGBOX_TOKEN" \
  -d '{"query": "authentication configuration", "topK": 10}'
```

### Response

```json
{
  "results": [
    {
      "content": "Authentication can be configured using...",
      "score": 0.92,
      "metadata": { "filename": "auth-guide.md", "collection": "docs/guides" },
      "documentId": "doc-123",
      "chunkIndex": 0
    }
  ],
  "count": 1
}
```

Searches are not recorded in the query log.

---

## Error Responses

| Status | `error` | When |
|--------|---------|------|
| 400 | `bad_request` | Empty or too long question/query, invalid body |
| 400 | `configuration_error` | `/query` when no LLM could be built (check `LLM_MODEL` and the provider API key; the server log says why) |
| 403 | `forbidden` | Token without the `query` scope, a pattern outside its collection restriction, or a collection-restricted token without permission mode |
| 500 | `internal_error` | Retrieval or the LLM failed |
