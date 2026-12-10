package org.projectcontinuum.core.orchestration.registration

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/** Runs a task after a delay. Production: a single background thread; tests: an immediate or virtual-time fake. */
fun interface RetryScheduler {
  fun schedule(delay: Duration, task: () -> Unit)
}

/**
 * The static configuration of a [RetryingRegistration]: the definition, worker identity and time-to-live used for every
 * announcement. Grouping these related values keeps the constructor parameter list short and readable.
 */
data class RegistrationIdentity(
  val definition: BuiltinNodeDefinition,
  val workerId: String,
  val registeredAt: Instant,
  val ttlSeconds: Int,
)

/**
 * Registers one built-in node at start-up, retrying with the [policy]'s backoff until a send succeeds or the attempts
 * are used up. Each failed attempt is logged at WARN with the attempt count; the last one at ERROR, naming the node and
 * the number of attempts. Nothing is sent after a success. Every attempt reuses the same worker id and registration
 * time, so the registry sees one registration of this start. The periodic [BuiltinNodeRegistrationHeartbeat] keeps
 * announcing the node afterwards, so a node whose start-up attempts all failed still appears once a later heartbeat
 * gets through.
 */
class RetryingRegistration(
  private val identity: RegistrationIdentity,
  private val sender: RegistrationSender,
  private val scheduler: RetryScheduler,
  private val policy: RegistrationRetryPolicy = RegistrationRetryPolicy(),
  private val logger: Logger = LoggerFactory.getLogger(RetryingRegistration::class.java),
) {

  /** Schedules the first attempt and returns at once. */
  fun start() {
    scheduleAttempt(attemptNumber = 1)
  }

  /** Schedules the attempt with number [attemptNumber], waiting the policy's delay for that attempt first. */
  private fun scheduleAttempt(attemptNumber: Int) {
    scheduler.schedule(delay = policy.delayBeforeAttempt(attemptNumber = attemptNumber)) { attempt(attemptNumber = attemptNumber) }
  }

  /** One attempt: send, and on failure either give up (last attempt) or schedule the next one. */
  private fun attempt(attemptNumber: Int) {
    // Try to send the registration.
    val result = sender.send(
      definition = identity.definition,
      workerId = identity.workerId,
      registeredAt = identity.registeredAt,
      ttlSeconds = identity.ttlSeconds,
    )
    // Success: nothing more to do, no further attempt is scheduled.
    if (result == RegistrationSendResult.Sent) {
      logger.info("Published built-in node registration '{}' (worker '{}', attempt {})", identity.definition.nodeId, identity.workerId, attemptNumber)
      return
    }
    // Failure: keep the reason (and the exception, if any) for the log line.
    val reason = result.describe()
    val failure = (result as? RegistrationSendResult.Failed)?.exception
    // Last attempt used up: log at ERROR and stop retrying; the periodic heartbeat is the remaining way back.
    if (attemptNumber >= policy.maxAttempts) {
      logger.error(
        "Built-in node registration '{}' failed after {} attempts ({}); the node is missing from the palette until a " +
          "later periodic registration gets through",
        identity.definition.nodeId,
        attemptNumber,
        reason,
        failure,
      )
      return
    }
    // Attempts left: warn, tell how long the wait is, and schedule the next attempt.
    val nextDelay = policy.delayBeforeAttempt(attemptNumber = attemptNumber + 1)
    logger.warn(
      "Built-in node registration '{}' attempt {} of {} failed ({}); retrying in {} s",
      identity.definition.nodeId,
      attemptNumber,
      policy.maxAttempts,
      reason,
      nextDelay.toSeconds(),
    )
    scheduleAttempt(attemptNumber = attemptNumber + 1)
  }
}
