package org.projectcontinuum.core.api.server.exception

import cz.jirutka.rsql.parser.RSQLParserException
import io.github.perplexhub.rsql.ConversionException
import io.github.perplexhub.rsql.RSQLException
import io.github.perplexhub.rsql.UnknownPropertyException
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.temporal.client.WorkflowNotFoundException
import io.temporal.client.schedules.ScheduleException
import org.projectcontinuum.core.api.server.util.JsonBodyCharsets
import org.projectcontinuum.core.commons.model.WorkflowVersionNotIntegerException
import org.projectcontinuum.core.commons.validation.WorkflowIssue
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.HttpMediaTypeNotSupportedException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.WebRequest
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler

/**
 * The single error contract of the API server: every error is an RFC 9457 [ProblemDetail]
 * (`application/problem+json`). [ResponseEntityExceptionHandler] covers Spring MVC's own errors (missing or
 * unparsable parameters, malformed bodies, 404 for unknown paths, 405, 415). Anything unexpected is a 500 with a
 * generic detail: exception messages and stack traces never reach the client.
 */
@RestControllerAdvice
class ApiExceptionHandler : ResponseEntityExceptionHandler() {

  companion object {
    private val LOGGER = LoggerFactory.getLogger(ApiExceptionHandler::class.java)
  }

  @ExceptionHandler(WorkflowValidationException::class)
  fun handleInvalidWorkflow(e: WorkflowValidationException): ProblemDetail =
    ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.message ?: "Invalid workflow").also {
      it.title = "Invalid workflow"
      it.setProperty("errors", e.errors)
      it.setProperty("warnings", e.warnings)
    }

  /**
   * A JSON body with a NUL character, refused before binding because PostgreSQL cannot store it. The detail names
   * the place as a JSON pointer, never the raw NUL; `pointer` repeats it for clients.
   */
  @ExceptionHandler(NulCharacterInBodyException::class)
  fun handleNulInBody(e: NulCharacterInBodyException): ProblemDetail =
    invalidRequestBody(message = e.message ?: "The request body contains a NUL character", pointer = e.location)

  /**
   * A JSON body that its declared charset cannot decode, so the NUL check cannot read it: the same 400 as a NUL in
   * the body, without `pointer`, and without any part of the body.
   */
  @ExceptionHandler(UndecodableRequestBodyException::class)
  fun handleUndecodableBody(e: UndecodableRequestBodyException): ProblemDetail =
    invalidRequestBody(message = e.message ?: "The request body cannot be decoded", pointer = null)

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
    request: WebRequest
  ): ResponseEntity<Any>? {
    // Only an unusable charset on a JSON type turns the 415 into a 400; the client's charset name is not echoed
    val contentType = request.getHeader(HttpHeaders.CONTENT_TYPE)
    if (JsonBodyCharsets.namesUnsupportedCharset(contentType = contentType)) {
      val message = UndecodableRequestBodyException(charset = null).message ?: "Unsupported charset"
      return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(invalidRequestBody(message = message, pointer = null))
    }
    return super.handleHttpMediaTypeNotSupported(ex, headers, status, request)
  }

  /**
   * A request body Spring could not read as the expected JSON (malformed JSON, or JSON of the wrong shape, such as an
   * object where task-queues expects an array of strings, or a missing body). Only the endpoints that take a JSON
   * body (start, validate, partial start, schedule create, task-queues) read one, so only they can raise it.
   *
   * Every api-server endpoint that takes a body documents the 400 of an unreadable body as `WorkflowValidationProblem`,
   * which requires `errors` and `warnings` (the node availability endpoint declares the base `ProblemDetail` instead,
   * because most of its 400s are plain problems, but its unreadable bodies get the same fields). Spring's own problem
   * has neither, so a generated client that reads `errors` would fail on it. This keeps Spring's status, title and
   * fixed detail ("Failed to read request"), which never contains any
   * part of the body, and adds `errors` with one entry holding that detail and an empty `warnings`, so every refused
   * body has one shape.
   *
   * One body gets a more helpful detail: a workflow whose `version` is not a JSON integer (a decimal, a string, a
   * boolean, `null`, an array, an object or a number too large). Its detail is the fixed text of
   * [WorkflowVersionNotIntegerException], which names `version` and says it must be an integer and repeats nothing
   * the client sent, so it is as safe as Spring's own. A missing `version` and every other unreadable body keep the
   * generic detail.
   */
  override fun handleHttpMessageNotReadable(
    ex: HttpMessageNotReadableException,
    headers: HttpHeaders,
    status: HttpStatusCode,
    request: WebRequest
  ): ResponseEntity<Any>? {
    // Let Spring build its usual problem (status, title, fixed detail, instance)
    val response = super.handleHttpMessageNotReadable(ex, headers, status, request)
    val problem = response?.body as? ProblemDetail ?: return response
    // A version that is not a JSON integer says so; its text is fixed, so it is safe to show
    workflowVersionRefusal(ex = ex)?.let { refusal -> problem.detail = refusal.originalMessage }
    // Add the list fields of the documented refused-body shape; the detail is a constant text either way
    val message = problem.detail ?: "Failed to read request"
    problem.setProperty("errors", listOf(WorkflowIssue(message = message)))
    problem.setProperty("warnings", emptyList<WorkflowIssue>())
    return response
  }

  /**
   * The refusal of a non-integer workflow `version` behind an unreadable body, or null when the body failed for any
   * other reason. The reader's exception can sit behind wrappers (Jackson, then Spring), so the cause chain is
   * searched rather than only the first cause.
   */
  private fun workflowVersionRefusal(ex: Throwable): WorkflowVersionNotIntegerException? =
    generateSequence(seed = ex, nextFunction = { error -> error.cause })
      .filterIsInstance<WorkflowVersionNotIntegerException>()
      .firstOrNull()

  /**
   * The 400 for a request body that is refused before it is bound (title "Invalid request body").
   *
   * It also carries `errors` (one issue with the same message) and an empty `warnings`, so on the workflow endpoints
   * it has the shape of their documented 400 (`WorkflowValidationProblem`) and a client that lists `errors` shows it.
   * The task-queues endpoint documents the same shape.
   *
   * @param message the detail; it names at most the place in the body, never its content
   * @param pointer the printable JSON pointer of the offending string or key, or null when there is no single place
   */
  private fun invalidRequestBody(message: String, pointer: String?): ProblemDetail =
    ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, message).also {
      it.title = "Invalid request body"
      if (pointer != null) {
        it.setProperty("pointer", pointer)
      }
      it.setProperty("errors", listOf(WorkflowIssue(message = message)))
      it.setProperty("warnings", emptyList<WorkflowIssue>())
    }

  @ExceptionHandler(InvalidRequestException::class)
  fun handleInvalidRequest(e: InvalidRequestException): ProblemDetail =
    ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.message ?: "Invalid request")

  @ExceptionHandler(ResourceNotFoundException::class)
  fun handleNotFound(e: ResourceNotFoundException): ProblemDetail =
    ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.message ?: "Not found")

  /** Unknown workflow, or one the caller does not own: the same 404, so ids of other tenants cannot be probed. */
  @ExceptionHandler(WorkflowNotFoundException::class)
  fun handleWorkflowNotFound(e: WorkflowNotFoundException): ProblemDetail =
    ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Workflow not found")

  /** Unknown schedule, or one the caller does not own: the same 404. The owner is not echoed back. */
  @ExceptionHandler(WorkflowScheduleNotFoundException::class)
  fun handleScheduleNotFound(e: WorkflowScheduleNotFoundException): ProblemDetail =
    ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Schedule not found")

  /**
   * The Temporal SDK wraps every schedule failure (create, describe, pause, trigger, delete, ...) in a
   * [ScheduleException], so only its gRPC cause says whose fault it is. `INVALID_ARGUMENT` means Temporal rejected
   * what the client sent (an invalid cron expression or time zone): 400. Everything else (Temporal unreachable, a
   * timeout, a schedule that exists in the database but not in Temporal) is a 500, not a client error.
   * [org.projectcontinuum.core.api.server.service.WorkflowScheduleService] turns a missing Temporal schedule into a
   * [WorkflowScheduleNotFoundException] where that is a 404.
   */
  @ExceptionHandler(ScheduleException::class)
  fun handleScheduleFailure(e: ScheduleException): ProblemDetail {
    if (TemporalErrors.grpcStatusCode(e) == Status.Code.INVALID_ARGUMENT) {
      LOGGER.info("Temporal rejected a schedule: {}", e.message)
      return ProblemDetail.forStatusAndDetail(
        HttpStatus.BAD_REQUEST,
        "The schedule was rejected by Temporal; check cronExpression and timeZone"
      )
    }
    return handleUnexpected(e)
  }

  /**
   * A malformed RSQL `filter` or `sort`: unparsable syntax ([RSQLParserException]), an unknown field
   * ([UnknownPropertyException]) or a value of the wrong type ([ConversionException]), all [RSQLException]s.
   */
  @ExceptionHandler(RSQLParserException::class, RSQLException::class)
  fun handleInvalidRsql(e: RuntimeException): ProblemDetail {
    val reason = when (e) {
      is RSQLParserException -> "it is not valid RSQL syntax"
      is UnknownPropertyException -> "it names a field that cannot be filtered on"
      is ConversionException -> "a value has the wrong type for its field (dates are ISO-8601, e.g. 2026-11-01T00:00:00Z)"
      else -> "it cannot be applied"
    }
    return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Invalid filter: $reason").also {
      it.title = "Invalid filter"
    }
  }

  /**
   * A bare Temporal gRPC failure (not wrapped in a [ScheduleException]). `INVALID_ARGUMENT` means Temporal rejected
   * what the client sent: 400 with Temporal's reason. Every other Temporal status stays a 500.
   */
  @ExceptionHandler(StatusRuntimeException::class)
  fun handleTemporalStatus(e: StatusRuntimeException): ProblemDetail {
    if (e.status.code == Status.Code.INVALID_ARGUMENT) {
      val reason = e.status.description ?: "no reason given"
      return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Rejected by Temporal: $reason")
    }
    return handleUnexpected(e)
  }

  @ExceptionHandler(Exception::class)
  fun handleUnexpected(e: Exception): ProblemDetail {
    LOGGER.error("Unhandled exception", e)
    return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Internal server error")
  }
}
