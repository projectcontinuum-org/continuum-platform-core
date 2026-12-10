package org.projectcontinuum.core.orchestration.registration

import org.projectcontinuum.core.commons.registration.DelayedTaskScheduler
import org.projectcontinuum.core.commons.registration.RegistrationHeartbeat
import org.projectcontinuum.core.commons.registration.RegistrationTiming
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration

/**
 * Keeps the built-in nodes announced in the node registry after the start-up registration: one announcement of every
 * definition per interval, all with the worker id of this start and the registration's time to live.
 *
 * The registry hides a node whose announcement has expired, so without this the Loop would vanish from the palette
 * [RegistrationTiming.ttlSeconds] seconds after the start-up message. The first beat comes one interval after
 * [start] because the start-up registration ([RetryingRegistration]) is the first announcement. A beat in which a
 * send fails is logged at WARN and the next beat, one interval later, tries again; a beat never throws into the loop
 * (the shared [RegistrationHeartbeat] would survive it anyway).
 */
class BuiltinNodeRegistrationHeartbeat(
  private val sender: RegistrationSender,
  private val timing: RegistrationTiming,
  private val scheduler: DelayedTaskScheduler,
  private val clock: Clock = Clock.systemUTC(),
  private val logger: Logger = LoggerFactory.getLogger(BuiltinNodeRegistrationHeartbeat::class.java),
) {

  /** The running heartbeat; null until [start]. Doubles as the "already started" marker. */
  @Volatile
  private var heartbeat: RegistrationHeartbeat? = null

  /** Schedules the periodic announcement of [definitions] under [workerId]. A second call does nothing. */
  @Synchronized
  fun start(definitions: List<BuiltinNodeDefinition>, workerId: String) {
    // Synchronized + null check: only one heartbeat per instance, even if start is called twice.
    if (heartbeat != null) {
      return
    }
    val newHeartbeat = RegistrationHeartbeat(
      name = "built-in node registration of '$workerId'",
      timing = timing,
      scheduler = scheduler,
      beat = { announce(definitions = definitions, workerId = workerId) },
      logger = logger,
    )
    heartbeat = newHeartbeat
    // First beat one interval from now: the start-up registration already announced the nodes just before this.
    newHeartbeat.start(initialDelay = Duration.ofSeconds(timing.intervalSeconds.toLong()))
  }

  /** Prevents any further announcement. */
  fun stop() {
    heartbeat?.stop()
  }

  /** One beat: announces every definition again with a fresh announcement time and the configured time to live. */
  private fun announce(definitions: List<BuiltinNodeDefinition>, workerId: String) {
    // One announcement time for the whole beat.
    val now = clock.instant()
    definitions.forEach { definition ->
      val result = sender.send(
        definition = definition,
        workerId = workerId,
        registeredAt = now,
        ttlSeconds = timing.ttlSeconds,
      )
      // A failed send is not retried within the beat: the next beat, one interval later, is the retry.
      if (result == RegistrationSendResult.Sent) {
        logger.debug("Renewed built-in node registration '{}' (worker '{}')", definition.nodeId, workerId)
      } else {
        logger.warn(
          "Renewing built-in node registration '{}' failed ({}); trying again in {} s",
          definition.nodeId,
          result.describe(),
          timing.intervalSeconds,
        )
      }
    }
  }
}
