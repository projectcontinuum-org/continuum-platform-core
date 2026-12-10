package org.projectcontinuum.core.orchestration.workflow.partial

import io.temporal.failure.ApplicationFailure

/**
 * The failure a partial run ends with when its request is invalid. It is non-retryable (retrying the same request
 * cannot succeed) and carries a fixed [TYPE], so a caller can tell a rejected request from an execution failure.
 */
internal object InvalidPartialRequest {

  /** The `ApplicationFailure` type of every rejected partial request. */
  const val TYPE: String = "INVALID_PARTIAL_REQUEST"

  /**
   * Builds the failure for [violations]. The message is the violations joined with `; `; each one already names the
   * nodes it is about, so the caller sees exactly what to change.
   */
  fun failure(violations: List<String>): ApplicationFailure =
    ApplicationFailure.newNonRetryableFailure(violations.joinToString(separator = "; "), TYPE)
}
