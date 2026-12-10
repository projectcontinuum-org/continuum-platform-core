package org.projectcontinuum.core.cluster.manager.exception

/**
 * Raised when fetching tags from Docker Hub fails and no cached result is available.
 * Mapped to 502 (Bad Gateway) by [GlobalExceptionHandler] when it wraps a
 * [org.springframework.web.client.RestClientException], because it means the
 * upstream Docker Hub API is unreachable.
 */
class DockerHubFetchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
