package org.projectcontinuum.core.cluster.manager.config

import org.springframework.http.HttpRequest
import org.springframework.http.ProblemDetail
import org.springframework.stereotype.Component
import org.springframework.web.ErrorResponse
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.net.URI

/**
 * Fills the `instance` member of every `ProblemDetail` the MVC layer creates with the path of the failed request.
 *
 * The API documents `instance` as "the request path that failed" on its error bodies. Older Spring versions set it
 * for every `ErrorResponse`; Spring Framework 7.1 no longer does, so this configurer restores the contract in one
 * central place instead of every handler setting it.
 */
@Component
class ProblemDetailInstanceConfig : WebMvcConfigurer {

  /** Registers [ProblemDetailInstanceInterceptor] so it runs for every error response built by Spring MVC. */
  override fun addErrorResponseInterceptors(interceptors: MutableList<ErrorResponse.Interceptor>) {
    interceptors.add(ProblemDetailInstanceInterceptor())
  }
}

/**
 * Sets `ProblemDetail.instance` from the request path when no handler has chosen one already.
 *
 * Kept separate from [ProblemDetailInstanceConfig] so the rule can be unit-tested without starting MVC.
 */
class ProblemDetailInstanceInterceptor : ErrorResponse.Interceptor {

  /**
   * Required by the interface (it has no default for this variant). Without a request there is no path to report,
   * so the problem detail is left untouched.
   */
  override fun handleError(detail: ProblemDetail, errorResponse: ErrorResponse?) {
    // Nothing to do: the instance can only be derived from a request.
  }

  /**
   * Uses the request path (no query string, so no user input beyond the path leaks into the body) as the instance.
   * An instance set explicitly by the handler always wins.
   */
  override fun handleError(detail: ProblemDetail, errorResponse: ErrorResponse?, request: HttpRequest) {
    // Respect an instance chosen by the handler.
    if (detail.instance != null) return
    detail.instance = URI.create(request.uri.rawPath)
  }
}
