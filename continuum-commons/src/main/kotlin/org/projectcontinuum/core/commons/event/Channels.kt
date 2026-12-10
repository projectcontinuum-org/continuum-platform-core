package org.projectcontinuum.core.commons.event

/**
 * Channel names used by Spring Cloud Stream bridges between modules. Declared as an object so
 * the constants are accessed without a companion object indirection.
 */
object Channels {
  const val CONTINUUM_WORKFLOW_STATE_CHANGE_EVENT = "continuum-core-event-WorkflowExecutionSnapshot-output"
  const val CONTINUUM_FEATURE_REGISTRATION_OUTPUT = "continuum-core-event-FeatureRegistration-output"
}
