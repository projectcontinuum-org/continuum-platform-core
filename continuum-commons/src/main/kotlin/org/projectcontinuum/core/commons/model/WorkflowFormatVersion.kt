package org.projectcontinuum.core.commons.model

/**
 * The oldest workflow format version this platform still reads and runs (inclusive). Raise it when support for an
 * old layout is dropped. Never below 1: zero and negative values are not format versions.
 */
const val WORKFLOW_SUPPORTED_VERSION_MIN = 1

/**
 * The newest workflow format version this platform reads and runs (inclusive), and the version the platform itself
 * writes when it builds a workflow (the MCP builder, the KNIME scheduler). Raise it together with a layout change.
 */
const val WORKFLOW_SUPPORTED_VERSION_MAX = 1

/**
 * The format version of a workflow, [ContinuumWorkflowModel.version]: which layout the model and a `.cwf` file have.
 *
 * It is not an edit counter. It changes only when the platform changes the workflow layout, so a server can tell a
 * workflow written for a layout it does not know from one it can run, instead of misreading it. Every workflow must
 * carry it, and the api-server refuses one whose version is outside the supported range
 * [[WORKFLOW_SUPPORTED_VERSION_MIN], [WORKFLOW_SUPPORTED_VERSION_MAX]] before anything is saved or started.
 *
 * It is read strictly: only a JSON integer is a version ([WorkflowVersionDeserializer]), so the range check always
 * sees a whole number the client really wrote, never a decimal or a string that was rounded or parsed into one.
 */
object WorkflowFormatVersion {

  /**
   * Whether a workflow of format [version] can be run: it lies within `min..max`, both ends included.
   *
   * The range is a parameter, defaulting to the platform's range, so the rule can be tested with a range that
   * has versions strictly between its ends (the real range may be a single version).
   *
   * @param version the `version` the workflow carries
   * @param min the oldest supported version, inclusive
   * @param max the newest supported version, inclusive
   * @return true when [version] is a valid format version (at least 1) and within the range
   */
  fun isSupported(
    version: Int,
    min: Int = WORKFLOW_SUPPORTED_VERSION_MIN,
    max: Int = WORKFLOW_SUPPORTED_VERSION_MAX,
  ): Boolean = version >= 1 && version in min..max
}
