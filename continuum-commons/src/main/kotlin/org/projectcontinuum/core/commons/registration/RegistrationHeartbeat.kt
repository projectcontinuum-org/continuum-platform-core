package org.projectcontinuum.core.commons.registration

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Calls [beat] over and over, one wait of [RegistrationTiming.nextDelay] after the previous call has finished, until
 * [stop] is called. A registrant uses it to re-announce its nodes: the registry hides a node whose announcement has
 * expired, so the announcement has to be repeated for as long as the process lives.
 *
 * The loop never dies: any failure of a beat (even an unexpected one) is reported through [onBeatFailure] and the
 * next beat is still scheduled, because the next beat is what repairs a lost announcement. The next wait only starts
 * after a beat returns, so beats of one heartbeat never overlap.
 *
 * @property name what is being repeated, used in log messages.
 * @property randomFraction supplies the random share (0.0 to 1.0) for [RegistrationTiming.nextDelay].
 * @property onBeatFailure called with the failure of a beat; the default logs it at ERROR.
 */
class RegistrationHeartbeat(
  private val name: String,
  private val timing: RegistrationTiming,
  private val scheduler: DelayedTaskScheduler,
  private val beat: () -> Unit,
  private val randomFraction: () -> Double = { Math.random() },
  private val logger: Logger = LoggerFactory.getLogger(RegistrationHeartbeat::class.java),
  private val onBeatFailure: (Throwable) -> Unit = { failure ->
    logger.error("Registration beat '{}' failed; it is repeated at the next interval", name, failure)
  },
) {

  /** True once [start] has been called; makes a second [start] a no-op so only one beat chain ever exists. */
  private val started = AtomicBoolean(false)

  /** Set by [stop]; read on the scheduler thread, hence volatile. */
  @Volatile
  private var stopped = false

  /** Schedules the first beat after [initialDelay]. A second call does nothing. */
  fun start(initialDelay: Duration) {
    // Only the first caller wins, so two starts cannot create two overlapping beat chains.
    if (!started.compareAndSet(false, true)) {
      return
    }
    scheduleBeat(delay = initialDelay)
  }

  /** Prevents any further beat; a beat that is running finishes but is not followed by another. */
  fun stop() {
    stopped = true
  }

  /** Schedules one beat after [delay] unless the heartbeat has been stopped. */
  private fun scheduleBeat(delay: Duration) {
    // Checked before scheduling so a stopped heartbeat does not even queue a task.
    if (stopped) {
      return
    }
    scheduler.schedule(delay = delay) { runBeat() }
  }

  /** One beat: run the work, report a failure, then schedule the next beat. */
  private fun runBeat() {
    // Checked again on the scheduler thread: stop may have been called while the task was waiting.
    if (stopped) {
      return
    }
    // Run the work. Any Throwable is caught so one bad beat can never end the loop.
    // A beat may throw any error (including an Error like NoClassDefFoundError); catching
    // Throwable is deliberate so a failed beat is reported and the loop continues.
    @Suppress("TooGenericExceptionCaught")
    try {
      beat()
    } catch (failure: Throwable) {
      reportFailure(failure = failure)
    }
    // Schedule the next beat only now that this one has returned, so beats never overlap; the wait is shortened by
    // a random share of the interval (jitter) so replicas drift apart.
    scheduleBeat(delay = timing.nextDelay(randomFraction = randomFraction()))
  }

  /** Hands a beat failure to [onBeatFailure], shielding the loop from a handler that fails itself. */
  private fun reportFailure(failure: Throwable) {
    try {
      onBeatFailure(failure)
    } catch (_: Throwable) {
      // A failing failure handler must not stop the loop either.
    }
  }
}
