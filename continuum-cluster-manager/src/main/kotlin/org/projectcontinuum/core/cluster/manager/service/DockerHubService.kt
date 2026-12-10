package org.projectcontinuum.core.cluster.manager.service

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.media.Schema
import org.projectcontinuum.core.cluster.manager.config.WorkbenchProperties
import org.projectcontinuum.core.cluster.manager.exception.DockerHubFetchException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import java.time.Duration
import java.time.Instant

@Service
class DockerHubService(
  private val restClient: RestClient,
  private val workbenchProperties: WorkbenchProperties,
) {

  private val logger = LoggerFactory.getLogger(DockerHubService::class.java)

  @Volatile
  private var cachedTags: CachedResult? = null

  companion object {
    private const val DOCKER_HUB_BASE = "https://hub.docker.com/v2/repositories"
    private val CACHE_TTL = Duration.ofMinutes(5)
  }

  fun getAvailableTags(): List<DockerHubTag> {
    // Return the cached result when it is still within its time-to-live.
    cachedTags?.let { cached ->
      if (Duration.between(cached.fetchedAt, Instant.now()) < CACHE_TTL) {
        logger.debug("Returning cached Docker Hub tags ({} tags)", cached.tags.size)
        return cached.tags
      }
    }

    return fetchAndCacheTags()
  }

  @Synchronized
  private fun fetchAndCacheTags(): List<DockerHubTag> {
    // Double-check the cache after acquiring the lock, to avoid a redundant fetch.
    cachedTags?.let { cached ->
      if (Duration.between(cached.fetchedAt, Instant.now()) < CACHE_TTL) {
        return cached.tags
      }
    }

    val repository = workbenchProperties.imageRepository
    val url = "$DOCKER_HUB_BASE/$repository/tags/?page_size=100&ordering=last_updated"

    logger.info("Fetching Docker Hub tags from: {}", url)

    try {
      // Fetch the tag list from the Docker Hub API.
      val response = restClient.get()
        .uri(url)
        .retrieve()
        .body(DockerHubTagsResponse::class.java)
        ?: throw DockerHubFetchException("Received null response from Docker Hub")

      val tags = response.results.map { result ->
        DockerHubTag(
          name = result.name,
          lastUpdated = result.lastUpdated,
          fullSize = result.fullSize,
        )
      }

      // Cache the freshly fetched tags.
      cachedTags = CachedResult(tags = tags, fetchedAt = Instant.now())
      logger.info("Cached {} Docker Hub tags for repository '{}'", tags.size, repository)
      return tags
    } catch (ex: RestClientException) {
      // Log the failure; return the stale cache if available, otherwise propagate a specific exception.
      logger.error("Failed to fetch Docker Hub tags for repository '{}'", repository, ex)
      cachedTags?.let { return it.tags }
      throw DockerHubFetchException(message = "Failed to fetch Docker Hub tags: ${ex.message}", cause = ex)
    }
  }

  // ── DTOs for Docker Hub response ──────────────────────────────────

  @JsonIgnoreProperties(ignoreUnknown = true)
  private data class DockerHubTagsResponse(
    val count: Int,
    val next: String?,
    val previous: String?,
    val results: List<DockerHubTagResult>,
  )

  @JsonIgnoreProperties(ignoreUnknown = true)
  private data class DockerHubTagResult(
    val name: String,
    @param:JsonProperty("last_updated") val lastUpdated: String?,
    @param:JsonProperty("full_size") val fullSize: Long?,
  )

  private data class CachedResult(
    val tags: List<DockerHubTag>,
    val fetchedAt: Instant,
  )
}

@Schema(name = "WorkbenchImageTag", description = "A tag of the workbench image repository on Docker Hub.")
data class DockerHubTag(
  @field:Schema(description = "Image tag.", example = "0.0.14")
  val name: String,
  @field:Schema(description = "When Docker Hub last updated the tag (ISO-8601, as Docker Hub returns it).", nullable = true, example = "2026-11-18T10:12:44.123456Z")
  val lastUpdated: String?,
  @field:Schema(description = "Compressed image size, in bytes.", nullable = true, example = "812345678")
  val fullSize: Long?,
)
