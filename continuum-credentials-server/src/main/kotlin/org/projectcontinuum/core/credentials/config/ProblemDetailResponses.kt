package org.projectcontinuum.core.credentials.config

import io.swagger.v3.oas.models.Operation
import io.swagger.v3.oas.models.examples.Example
import io.swagger.v3.oas.models.media.ArraySchema
import io.swagger.v3.oas.models.media.Content
import io.swagger.v3.oas.models.media.IntegerSchema
import io.swagger.v3.oas.models.media.MediaType
import io.swagger.v3.oas.models.media.ObjectSchema
import io.swagger.v3.oas.models.media.Schema
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.responses.ApiResponse
import io.swagger.v3.oas.models.responses.ApiResponses
import org.springframework.http.HttpStatus

/**
 * Builds the shared RFC 9457 `ProblemDetail` schema and the per-operation 400/406/500 error responses that every
 * credentials-server endpoint carries. Extracted from [OpenApiConfig] so the configuration class stays focused on
 * metadata, grouping and the security scheme.
 */
internal object ProblemDetailResponses {

  private const val COMPONENT_SCHEMAS_PREFIX = "#/components/schemas/"

  /**
   * Adds `400` (when the operation takes input), `406` and `500` error responses to [operation] in-place, each
   * referencing the shared `ProblemDetail` schema with an example body. Idempotent: skips a status code that is
   * already present so controller annotations can override the default.
   */
  fun addErrorResponses(operation: Operation) {
    val responses = operation.responses ?: ApiResponses().also { operation.responses = it }

    // 400: a malformed request (missing/unparsable parameter, or a body that is not valid JSON).
    if (takesInput(operation) && !responses.containsKey("400")) {
      responses.addApiResponse(
        "400",
        problemResponse(
          status = 400,
          description = "Malformed request: a missing or unparsable parameter, or a body that is not valid JSON.",
          exampleDetail = "Failed to read request",
        ),
      )
    }

    // 406: every operation declares the media type it produces, so an unsupported Accept is a real 406.
    if (!responses.containsKey("406")) {
      responses.addApiResponse(
        "406",
        problemResponse(
          status = 406,
          description = "The `Accept` header asks for a media type this operation does not produce.",
          exampleDetail = "Acceptable representations: [application/json].",
        ),
      )
    }

    // 500: the database or encryption failed, or an unexpected error occurred.
    if (!responses.containsKey("500")) {
      responses.addApiResponse(
        "500",
        problemResponse(
          status = 500,
          description = "The database or the encryption failed, or an unexpected error occurred.",
          exampleDetail = "Internal server error",
        ),
      )
    }
  }

  /**
   * True when the operation accepts input: it has parameters or a request body. (Security requirements are on every
   * credentials endpoint via the class-level annotation, so they are not a signal of a body or parameters here.)
   */
  private fun takesInput(operation: Operation): Boolean = !operation.parameters.isNullOrEmpty() || operation.requestBody != null

  /**
   * Builds a single [ApiResponse] with a `ProblemDetail` content example for the given [status], [description] and
   * [exampleDetail]. The example uses the credentials base path as its `instance`.
   */
  private fun problemResponse(status: Int, description: String, exampleDetail: String): ApiResponse {
    val example = mapOf(
      "type" to "about:blank",
      "title" to HttpStatus.valueOf(status).reasonPhrase,
      "status" to status,
      "detail" to exampleDetail,
      "instance" to "/api/v1/credentials",
      "error" to exampleDetail,
    )
    return ApiResponse()
      .description(description)
      .content(
        Content().addMediaType(
          OpenApiConfig.PROBLEM_JSON,
          MediaType()
            .schema(Schema<Any>().`$ref`(COMPONENT_SCHEMAS_PREFIX + OpenApiConfig.PROBLEM_DETAIL_SCHEMA))
            .addExamples("error", Example().value(example)),
        ),
      )
  }

  /**
   * The shared `ProblemDetail` schema referenced by every error response. Describes the RFC 9457 fields plus the
   * deprecated `error` property kept for legacy clients, the `fieldErrors` list for bean-validation failures, and the
   * `pointer` for a NUL-character body.
   */
  fun problemDetailSchema(): Schema<*> = ObjectSchema()
    .description("RFC 9457 problem detail, the error body of every Continuum service (`application/problem+json`).")
    .addProperty(
      "type",
      StringSchema().format("uri-reference").example("about:blank")
        .description("URI identifying the problem type; `about:blank` when only the status code matters."),
    )
    .addProperty("title", StringSchema().example("Not Found").description("Short summary of the problem type (the HTTP reason phrase by default)."))
    .addProperty("status", IntegerSchema().format("int32").example(404).description("HTTP status code of this response."))
    .addProperty("detail", StringSchema().example("Credential 'aws-prod' not found").description("Human-readable explanation of this occurrence."))
    .addProperty("instance", StringSchema().format("uri-reference").example("/api/v1/credentials/aws-prod").description("Path of the request that produced the problem."))
    .addProperty(
      "error",
      StringSchema().example("Credential 'aws-prod' not found").deprecated(true)
        .description("Deprecated: the same text as `detail`, for clients of the former `{\"error\": \"...\"}` bodies."),
    )
    .addProperty(
      "fieldErrors",
      ArraySchema()
        .items(
          ObjectSchema()
            .addProperty("field", StringSchema().example("name").description("Request field that failed validation."))
            .addProperty("message", StringSchema().example("Name is required").description("What is wrong with it."))
            .required(listOf("field", "message")),
        )
        .description("Only on 400 for an invalid request body: one entry per violated constraint."),
    )
    .addProperty(
      "pointer",
      StringSchema().example("/data/password")
        .description(
          "Only on 400 for a request body with a NUL character (`\\u0000`): JSON pointer (RFC 6901) of the first " +
            "string value or object key holding it. Control characters in it are written as `\\uXXXX`; the value " +
            "itself is never echoed.",
        ),
    )
    .required(listOf("type", "title", "status", "detail", "error"))
}
