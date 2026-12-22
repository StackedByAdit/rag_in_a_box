package org.llm4s.ragbox.routes

import cats.effect.IO
import cats.syntax.all._
import io.circe.syntax._
import org.http4s._
import org.llm4s.ragbox.auth.Principal
import org.http4s.circe._
import org.http4s.circe.CirceEntityDecoder._
import org.http4s.dsl.io._
import org.llm4s.ragbox.config.{RuntimeConfigManager, RuntimeSettings}
import org.llm4s.ragbox.model._
import org.llm4s.ragbox.registry.{CollectionConfigRegistry, DocumentRegistry}

/**
 * HTTP routes for per-collection chunking configuration.
 *
 * Allows users to set different chunking strategies and parameters
 * for different collections, with optional file-type overrides.
 */
object CollectionConfigRoutes {

  // Changing collection configuration is admin-only. The preview (POST .../config/preview)
  // changes nothing and is open to any authenticated user, like GET .../config. Reads only cover
  // the collections `access` gives the caller, and count only the documents they may read.
  def routes(
    collectionConfigRegistry: CollectionConfigRegistry,
    documentRegistry: DocumentRegistry,
    runtimeConfigManager: RuntimeConfigManager,
    access: Principal => IO[Access]
  ): AuthedRoutes[Principal, IO] = Authz.adminOnlyWhen(req => Authz.mutating(req) && CollectionRoute.isConfig(req.pathInfo))(AuthedRoutes.of[Principal, IO] {

    // GET /api/v1/collections/{name}/config - Get collection chunking config. Nested collection
    // names may be written with raw or encoded slashes (see CollectionRoute).
    case GET -> "api" /: "v1" /: "collections" /: CollectionRoute.Config(collection) as principal =>
      access(principal).flatMap { allowed => ifVisible(allowed, collection)(for {
        maybeConfig <- collectionConfigRegistry.get(collection)
        docCount <- documentRegistry.readableCounts(allowed.auth).map(_.find(_.name == collection).fold(0)(_.documentCount))
        runtimeConfig <- runtimeConfigManager.get

        effectiveConfig <- collectionConfigRegistry.getEffective(
          collection = collection,
          filename = None,
          defaultStrategy = runtimeConfig.config.chunkingStrategy,
          defaultTargetSize = runtimeConfig.config.chunkSize,
          defaultMaxSize = RuntimeSettings.defaultMaxSize(runtimeConfig.config.chunkSize),
          defaultOverlap = runtimeConfig.config.chunkOverlap
        )

        response <- Ok(CollectionConfigResponse(
          collection = collection,
          hasCustomConfig = maybeConfig.isDefined,
          config = maybeConfig,
          effectiveConfig = effectiveConfig,
          documentCount = docCount
        ).asJson)
      } yield response) }

    // PUT /api/v1/collections/{name}/config - Set collection chunking config
    case (req @ PUT -> "api" /: "v1" /: "collections" /: CollectionRoute.Config(collection)) as principal =>
      for {
        request <- req.as[CollectionConfigUpdateRequest]
        runtimeConfig <- runtimeConfigManager.get

        // Validate the settings, as they will combine with the runtime defaults
        validationErrors = validateConfigRequest(request, runtimeConfig.config)
        response <- if (validationErrors.nonEmpty) {
          BadRequest(ErrorResponse(
            error = "validation_failed",
            message = "Configuration validation failed",
            details = Some(validationErrors.mkString("; "))
          ).asJson)
        } else {
          val config = CollectionChunkingConfig(
            collection = collection,
            strategy = request.strategy,
            targetSize = request.targetSize,
            maxSize = request.maxSize,
            overlap = request.overlap,
            fileTypeStrategies = normalizeFileTypes(request.fileTypeStrategies.getOrElse(Map.empty))
          )
          for {
            _ <- collectionConfigRegistry.put(config)
            saved <- collectionConfigRegistry.get(collection)
            result <- Ok(CollectionConfigUpdateResponse(
              collection = collection,
              config = saved.get,
              message = "Collection chunking configuration updated"
            ).asJson)
          } yield result
        }
      } yield response

    // DELETE /api/v1/collections/{name}/config - Remove custom config
    case DELETE -> "api" /: "v1" /: "collections" /: CollectionRoute.Config(collection) as principal =>
      for {
        deleted <- collectionConfigRegistry.delete(collection)
        response <- if (deleted) {
          Ok(CollectionConfigDeleteResponse(
            collection = collection,
            message = "Custom configuration removed. Collection will use default settings."
          ).asJson)
        } else {
          NotFound(ErrorResponse(
            error = "not_found",
            message = s"No custom configuration found for collection '$collection'"
          ).asJson)
        }
      } yield response

    // GET /api/v1/collections/configs - List the configs of the collections with documents
    case GET -> Root / "api" / "v1" / "collections" / "configs" as principal =>
      for {
        allowed <- access(principal)
        allConfigs <- collectionConfigRegistry.getAll()
        allCollections <- documentRegistry.listCollections().map(_.filter(allowed.collection))
        docCounts <- documentRegistry.readableCounts(allowed.auth).map(_.map(c => c.name -> c.documentCount).toMap)
        runtimeConfig <- runtimeConfigManager.get

        defaultEffective = EffectiveCollectionConfig(
          strategy = runtimeConfig.config.chunkingStrategy,
          targetSize = runtimeConfig.config.chunkSize,
          maxSize = RuntimeSettings.defaultMaxSize(runtimeConfig.config.chunkSize),
          overlap = runtimeConfig.config.chunkOverlap,
          source = "default"
        )

        // Build responses for all collections (with and without custom configs) from the
        // queries above - no query per collection
        configMap = allConfigs.map(c => c.collection -> c).toMap
        collectionResponses = allCollections.toList.map { coll =>
          CollectionConfigResponse(
            collection = coll,
            hasCustomConfig = configMap.contains(coll),
            config = configMap.get(coll),
            effectiveConfig = CollectionConfigRegistry.resolveEffective(
              maybeConfig = configMap.get(coll),
              filename = None,
              defaultStrategy = runtimeConfig.config.chunkingStrategy,
              defaultTargetSize = runtimeConfig.config.chunkSize,
              defaultMaxSize = RuntimeSettings.defaultMaxSize(runtimeConfig.config.chunkSize),
              defaultOverlap = runtimeConfig.config.chunkOverlap
            ),
            documentCount = docCounts.getOrElse(coll, 0)
          )
        }

        response <- Ok(AllCollectionConfigsResponse(
          collections = collectionResponses,
          defaultConfig = defaultEffective
        ).asJson)
      } yield response

    // POST /api/v1/collections/{name}/config/preview - Preview effective config for a file
    case (req @ POST -> "api" /: "v1" /: "collections" /: CollectionRoute.ConfigPreview(collection)) as principal =>
      access(principal).flatMap(ifVisible(_, collection)(for {
        request <- req.as[EffectiveConfigPreviewRequest]
        runtimeConfig <- runtimeConfigManager.get

        effective <- collectionConfigRegistry.getEffective(
          collection = collection,
          filename = request.filename,
          defaultStrategy = runtimeConfig.config.chunkingStrategy,
          defaultTargetSize = runtimeConfig.config.chunkSize,
          defaultMaxSize = RuntimeSettings.defaultMaxSize(runtimeConfig.config.chunkSize),
          defaultOverlap = runtimeConfig.config.chunkOverlap
        )

        resolutionPath = buildResolutionPath(collection, request.filename, effective)

        response <- Ok(EffectiveConfigPreviewResponse(
          collection = collection,
          filename = request.filename,
          effectiveConfig = effective,
          configResolutionPath = resolutionPath
        ).asJson)
      } yield response))
  })

  /**
   * Run `operation` if `access` admits `collection`. The 404 is the same whether or not the
   * collection exists, in llm4s or as a chunking config only.
   */
  private def ifVisible(access: Access, collection: String)(operation: => IO[Response[IO]]): IO[Response[IO]] =
    if (access.collection(collection)) operation
    else NotFound(ErrorResponse.notFound(s"Collection not found: $collection").asJson)

  private val validStrategies = Set("simple", "sentence", "markdown", "semantic")

  /**
   * File-type override keys as they are matched: extensions are compared lower-cased, so `.MD`
   * is stored (and matches) as `.md`.
   */
  private def normalizeFileTypes(strategies: Map[String, String]): Map[String, String] =
    strategies.map { case (ext, strategy) => ext.trim.toLowerCase -> strategy }

  /**
   * Validate a config as it will be used: each size the request leaves out comes from the
   * runtime settings (`maxSize` from the effective target size), and the effective values must
   * fit together - overlap below the target size, max size at least the target size.
   */
  private def validateConfigRequest(request: CollectionConfigUpdateRequest, defaults: RuntimeConfig): Seq[String] = {
    val errors = scala.collection.mutable.ArrayBuffer.empty[String]
    val targetSize = request.targetSize.getOrElse(defaults.chunkSize)
    val maxSize = request.maxSize.getOrElse(RuntimeSettings.defaultMaxSize(targetSize))
    val overlap = request.overlap.getOrElse(defaults.chunkOverlap)

    request.strategy.foreach { s =>
      if (!validStrategies.contains(s)) {
        errors += s"Invalid strategy '$s'. Valid values: ${validStrategies.mkString(", ")}"
      }
    }

    request.targetSize.foreach { size =>
      if (size < 100) errors += "targetSize must be at least 100"
      if (size > 10000) errors += "targetSize must be at most 10000"
    }

    request.maxSize.foreach { size =>
      if (size < 100) errors += "maxSize must be at least 100"
      if (size > 20000) errors += "maxSize must be at most 20000"
    }

    if (overlap < 0) errors += "overlap must be non-negative"
    else if (overlap >= targetSize)
      errors += s"overlap ($overlap) must be less than targetSize ($targetSize)"

    if (maxSize < targetSize)
      errors += s"maxSize ($maxSize) must be at least targetSize ($targetSize)"

    request.fileTypeStrategies.foreach { strategies =>
      strategies.groupBy(_._1.trim.toLowerCase).foreach { case (ext, entries) =>
        if (entries.values.toSet.size > 1)
          errors += s"File extension '$ext' is given more than once with different strategies (extensions are case-insensitive)"
      }
      strategies.foreach { case (ext, strategy) =>
        if (!ext.startsWith(".")) {
          errors += s"File extension '$ext' must start with a dot (e.g., '.md')"
        }
        if (!validStrategies.contains(strategy)) {
          errors += s"Invalid strategy '$strategy' for extension '$ext'. Valid values: ${validStrategies.mkString(", ")}"
        }
      }
    }

    errors.toSeq
  }

  private def buildResolutionPath(
    collection: String,
    filename: Option[String],
    effective: EffectiveCollectionConfig
  ): Seq[String] = {
    val path = scala.collection.mutable.ArrayBuffer.empty[String]

    effective.source match {
      case "file-type" =>
        path += s"Checked file extension: ${effective.appliedFileTypeOverride.getOrElse("unknown")}"
        path += s"Found file-type override in collection '$collection' config"
        path += s"Using strategy: ${effective.strategy}"

      case "collection" =>
        filename.foreach { f =>
          val ext = f.lastIndexOf('.') match {
            case i if i > 0 => Some(f.substring(i).toLowerCase)
            case _ => None
          }
          ext.foreach(e => path += s"Checked file extension: $e (no override found)")
        }
        path += s"Using collection '$collection' config"

      case "default" =>
        filename.foreach { f =>
          val ext = f.lastIndexOf('.') match {
            case i if i > 0 => Some(f.substring(i).toLowerCase)
            case _ => None
          }
          ext.foreach(e => path += s"Checked file extension: $e (no override found)")
        }
        path += s"No custom config for collection '$collection'"
        path += "Using default runtime configuration"
    }

    path.toSeq
  }
}
