package org.projectcontinuum.core.credentials.exception

import org.projectcontinuum.core.credentials.util.JsonBodyCharsets
import org.slf4j.LoggerFactory
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.MissingRequestHeaderException
import org.springframework.web.bind.ServletRequestBindingException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/**
 * Every error of the credentials API is an RFC 9457 [ProblemDetail] (`application/problem+json`), the error contract of
 * all Continuum services. Each body also carries the message in the legacy `error` property (deprecated), because the
 * embedded UI and the workbench's credential picker read `error` from the former `{"error": "..."}` bodies.
 *
 * Exception messages are returned only for the service's own, expected exceptions; anything unexpected (including
 * encryption failures) gets a generic detail, never the exception's message.
 *
 * Not scoped by `basePackages` on purpose: Spring only applies a scoped advice when a controller method was resolved,
 * so 404 (unknown path), 405, 406 and 415 would fall back to Boot's default error body.
 */
@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {

  private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

  companion object {
    /** Deprecated: the same text as `detail`, kept for clients of the former `{"error": "..."}` bodies. */
    const val LEGACY_ERROR_PROPERTY = "error"

    /** Bean-validation failures, one `{field, message}` per violated constraint. */
    const val FIELD_ERRORS_PROPERTY = "fieldErrors"

    /** JSON pointer (RFC 6901) of the place in the request body a problem refers to, e.g. `/data/password`. */
    const val POINTER_PROPERTY = "pointer"

    /** Title of the problem for a request body that cannot be stored as sent (a NUL character in it). */
    const val INVALID_REQUEST_BODY_TITLE = "Invalid request body"

    fun problem(status: HttpStatus, detail: String): ProblemDetail = ProblemDetail.forStatusAndDetail(status, detail).also { it.setProperty(LEGACY_ERROR_PROPERTY, detail) }
  }

  @ExceptionHandler(CredentialNotFoundException::class)
  fun handleNotFound(ex: CredentialNotFoundException): ResponseEntity<ProblemDetail> = respond(problem(status = HttpStatus.NOT_FOUND, detail = ex.message ?: "Not found"))

  @ExceptionHandler(CredentialTypeNotFoundException::class)
  fun handleTypeNotFound(ex: CredentialTypeNotFoundException): ResponseEntity<ProblemDetail> = respond(problem(status = HttpStatus.NOT_FOUND, detail = ex.message ?: "Credential type not found"))

  @ExceptionHandler(CredentialAlreadyExistsException::class)
  fun handleConflict(ex: CredentialAlreadyExistsException): ResponseEntity<ProblemDetail> = respond(problem(status = HttpStatus.CONFLICT, detail = ex.message ?: "Credential already exists"))

  @ExceptionHandler(CredentialDataValidationException::class)
  fun handleDataValidation(ex: CredentialDataValidationException): ResponseEntity<ProblemDetail> = respond(problem(status = HttpStatus.BAD_REQUEST, detail = ex.message ?: "Credential data validation failed"))

  /**
   * A NUL character somewhere in a JSON request body: 400 titled "Invalid request body". `detail` (and the legacy
   * `error`) name the place, and `pointer` holds it as a JSON pointer. Neither contains the NUL or the value it was
   * in, since that value may be a secret.
   */
  @ExceptionHandler(NulCharacterInBodyException::class)
  fun handleNulInBody(ex: NulCharacterInBodyException): ResponseEntity<ProblemDetail> = respond(
    problem = invalidRequestBody(
      detail = ex.message ?: "The request body contains a NUL character",
      pointer = ex.location,
    ),
  )

  /**
   * A JSON body that its declared charset cannot decode, so the NUL check cannot read it: the same 400 "Invalid
   * request body" as a NUL, without `pointer` and without any part of the body (which may hold a secret).
   */
  @ExceptionHandler(UndecodableRequestBodyException::class)
  fun handleUndecodableBody(ex: UndecodableRequestBodyException): ResponseEntity<ProblemDetail> = respond(problem = invalidRequestBody(detail = ex.message ?: "The request body cannot be decoded", pointer = null))

  @ExceptionHandler(EncryptionException::class)
  fun handleEncryptionError(ex: EncryptionException): ResponseEntity<ProblemDetail> {
    log.error("Encryption error", ex)
    return respond(problem(status = HttpStatus.INTERNAL_SERVER_ERROR, detail = "Failed to process credential data"))
  }

  @ExceptionHandler(IllegalArgumentException::class)
  fun handleBadRequest(ex: IllegalArgumentException): ResponseEntity<ProblemDetail> = respond(problem(status = HttpStatus.BAD_REQUEST, detail = ex.message ?: "Bad request"))

  @ExceptionHandler(OptimisticLockingFailureException::class)
  fun handleOptimisticLock(ex: OptimisticLockingFailureException): ResponseEntity<ProblemDetail> {
    // The exception type selects this handler; its message is not surfaced, but it is logged at debug to help diagnose a retry loop.
    log.debug("Optimistic locking conflict on a credential update", ex)
    return respond(problem(status = HttpStatus.CONFLICT, detail = "Resource was modified concurrently, please retry"))
  }

  @ExceptionHandler(Exception::class)
  fun handleGenericError(ex: Exception): ResponseEntity<ProblemDetail> {
    log.error("Unexpected error", ex)
    return respond(problem(status = HttpStatus.INTERNAL_SERVER_ERROR, detail = "Internal server error"))
  }

  /**
   * Bean validation of a request body. `detail` (and `error`) keep the former joined text
   * (`"name: Name is required; data: Data must not be empty"`); `fieldErrors` lists each violation.
   */
  override fun handleMethodArgumentNotValid(
    ex: MethodArgumentNotValidException,
    headers: HttpHeaders,
    status: HttpStatusCode,
    request: WebRequest,
  ): ResponseEntity<Any>? {
    val fieldErrors = ex.bindingResult.fieldErrors.map { fieldError ->
      mapOf("field" to fieldError.field, "message" to (fieldError.defaultMessage ?: "is invalid"))
    }
    val joinedMessages = fieldErrors.joinToString("; ") { "${it["field"]}: ${it["message"]}" }
    val body = problem(status = HttpStatus.BAD_REQUEST, detail = joinedMessages).also {
      it.title = "Invalid request"
      it.setProperty(FIELD_ERRORS_PROPERTY, fieldErrors)
    }
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).headers(headers).body(body)
  }

  /** A missing required header is a 400 naming the header, as before. */
  override fun handleServletRequestBindingException(
    ex: ServletRequestBindingException,
    headers: HttpHeaders,
    status: HttpStatusCode,
    request: WebRequest,
  ): ResponseEntity<Any>? {
    val detail = if (ex is MissingRequestHeaderException) ex.message else ex.body.detail ?: "Bad request"
    return ResponseEntity.status(status).headers(headers).body(problem(status = HttpStatus.valueOf(status.value()), detail = detail))
  }

  /**
   * Spring answers 415 "Could not parse Content-Type" before any body check when the `charset` parameter names a
   * charset this JVM does not know (for example `charset=klingon`). That is a body the server cannot read, not an
   * unsupported media type, so a JSON body (`application/json` or a `+json` type) gets the same 400 as an
   * undecodable body. A non-JSON type with a bad charset (for example `text/plain;charset=klingon`) and every other
   * unsupported content type keep Spring's 415.
   */
  override fun handleHttpMediaTypeNotSupported(
    ex: HttpMediaTypeNotSupportedException,
    headers: HttpHeaders,
    status: HttpStatusCode,
    request: WebRequest,
  ): ResponseEntity<Any>? {
    // Only an unusable charset on a JSON type turns the 415 into a 400; the client's charset name is not echoed
    val contentType = request.getHeader(HttpHeaders.CONTENT_TYPE)
    if (JsonBodyCharsets.namesUnsupportedCharset(contentType = contentType)) {
      val detail = UndecodableRequestBodyException(charset = null).message ?: "Unsupported charset"
      return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(invalidRequestBody(detail = detail, pointer = null))
    }
    return super.handleHttpMediaTypeNotSupported(ex, headers, status, request)
  }

  /**
   * The 400 for a request body refused before it is bound: title "Invalid request body", `detail` and the legacy
   * `error`, plus `pointer` when there is one place to name.
   *
   * @param detail the message; it names at most the place in the body, never its content
   * @param pointer the printable JSON pointer of the offending string or key, or null when there is no single place
   */
  private fun invalidRequestBody(detail: String, pointer: String?): ProblemDetail = problem(status = HttpStatus.BAD_REQUEST, detail = detail).also {
    it.title = INVALID_REQUEST_BODY_TITLE
    if (pointer != null) {
      it.setProperty(POINTER_PROPERTY, pointer)
    }
  }

  /** Spring MVC's own errors (malformed body, bad parameter type, 405, 415, ...) also get the legacy `error` property. */
  override fun createResponseEntity(
    body: Any?,
    headers: HttpHeaders,
    statusCode: HttpStatusCode,
    request: WebRequest,
  ): ResponseEntity<Any> {
    if (body is ProblemDetail && body.properties?.containsKey(LEGACY_ERROR_PROPERTY) != true) {
      body.setProperty(LEGACY_ERROR_PROPERTY, body.detail ?: body.title ?: "Bad request")
    }
    return super.createResponseEntity(body, headers, statusCode, request)
  }

  private fun respond(problem: ProblemDetail): ResponseEntity<ProblemDetail> = ResponseEntity.status(problem.status).body(problem)
}
