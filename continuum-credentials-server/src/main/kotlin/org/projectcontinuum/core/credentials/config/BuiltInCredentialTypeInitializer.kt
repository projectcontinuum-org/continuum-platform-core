package org.projectcontinuum.core.credentials.config

import org.projectcontinuum.core.credentials.model.CredentialTypeCreateRequest
import org.projectcontinuum.core.credentials.service.CredentialTypeService
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.stereotype.Component

/**
 * Seeds built-in credential types on application startup.
 *
 * Each built-in type is created once; a repeat start-up finds it already present and skips it. The seeding is
 * best-effort: any failure (the type already exists, or a transient store error on a fresh start) is logged at
 * debug and tolerated so a seeding problem never stops the service from starting.
 */
@Component
class BuiltInCredentialTypeInitializer(
  private val credentialTypeService: CredentialTypeService,
) : ApplicationRunner {

  private val logger = LoggerFactory.getLogger(BuiltInCredentialTypeInitializer::class.java)

  companion object {
    val BUILT_IN_TYPES: List<CredentialTypeCreateRequest> = listOf(
      CredentialTypeCreateRequest(
        type = "GENERIC",
        schema = mapOf(
          "type" to "object",
          "title" to "Generic Credentials",
          "description" to "A generic set of key-value string pairs",
          "additionalProperties" to mapOf(
            "type" to "string",
          ),
        ),
        uiSchema = emptyMap(),
        version = "1.0.0",
      ),
    )
  }

  // Seeding is best-effort and must not fail start-up: a broad catch is intentional so that a transient store
  // error or an already-seeded type is tolerated. The exception is logged so its cause is not lost.
  @Suppress("TooGenericExceptionCaught")
  override fun run(args: ApplicationArguments) {
    for (request in BUILT_IN_TYPES) {
      try {
        credentialTypeService.createType(request)
        logger.info("Registered built-in credential type '{}' v{}", request.type, request.version)
      } catch (alreadyPresent: Exception) {
        // The type is already seeded, or the store is not yet ready; either way skip it and keep starting.
        logger.debug(
          "Built-in credential type '{}' v{} already exists or could not be seeded, skipping",
          request.type,
          request.version,
          alreadyPresent,
        )
      }
    }
  }
}
