package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MIN
import org.projectcontinuum.core.commons.model.WorkflowFormatVersion
import org.projectcontinuum.core.commons.validation.WorkflowIssue

/**
 * The check of a workflow's format version ([org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.version])
 * on every path that leads to a run.
 *
 * Any version from [WORKFLOW_SUPPORTED_VERSION_MIN] to [WORKFLOW_SUPPORTED_VERSION_MAX], both included, is accepted.
 * A newer version means the workflow was written for a layout this server does not know, so running it could misread
 * it; an older one is a layout this server no longer supports; zero and negative values are never a valid format
 * version. A refused version is an error of the workflow, so a start or a schedule creation answers 400 and a dry
 * run reports it in `errors`.
 */
object WorkflowFormatVersionRule {

  /**
   * The issue for an unsupported format [version], or null when the server supports it.
   *
   * The range is a parameter, defaulting to the platform's range, so tests can use a range wider than one version.
   *
   * @param version the `version` the submitted workflow carries
   * @param min the oldest accepted version, inclusive
   * @param max the newest accepted version, inclusive
   * @return an issue naming the sent version and the accepted range, or null for a supported version
   */
  fun issue(
    version: Int,
    min: Int = WORKFLOW_SUPPORTED_VERSION_MIN,
    max: Int = WORKFLOW_SUPPORTED_VERSION_MAX
  ): WorkflowIssue? {
    // A version inside the range (both ends included) passes without an issue
    if (WorkflowFormatVersion.isSupported(version = version, min = min, max = max)) {
      return null
    }
    // Anything else (older, newer, zero or negative) is refused, naming the range the server accepts
    return WorkflowIssue(
      message = "The workflow format version $version is not supported. This server accepts " +
        "${rangeText(min = min, max = max)}: set \"version\" to a supported value in the workflow."
    )
  }

  /**
   * The accepted range in words: "version 1" when it is a single version, "versions 1 to 3" otherwise (both included).
   */
  private fun rangeText(min: Int, max: Int): String =
    if (min == max) "version $min" else "versions $min to $max"
}
