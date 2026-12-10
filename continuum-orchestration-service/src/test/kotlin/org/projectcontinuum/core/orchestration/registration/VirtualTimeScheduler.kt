package org.projectcontinuum.core.orchestration.registration

import org.projectcontinuum.core.commons.registration.DelayedTaskScheduler
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * A [RetryScheduler] on virtual time for tests: [schedule] queues the task, [runAll] runs the queue in delay order
 * (tasks scheduled while running are run too) and records every delay. [shutDown] drops pending tasks, like the
 * production executor's `shutdownNow`.
 */
class VirtualTimeScheduler :
  RetryScheduler,
  DelayedTaskScheduler {

  private class Pending(val dueAtMillis: Long, val task: () -> Unit)

  private val pending = mutableListOf<Pending>()
  private var nowMillis = 0L
  private var shutDown = false

  /** Every delay passed to [schedule], in call order. */
  val requestedDelays = mutableListOf<Duration>()

  /** How many tasks are still waiting. */
  val pendingCount: Int get() = pending.size

  /** The virtual time elapsed since the scheduler was created. */
  val elapsed: Duration get() = Duration.ofMillis(nowMillis)

  /** Records the task with its due time; after [shutDown] new tasks are dropped, like a stopped executor does. */
  override fun schedule(delay: Duration, task: () -> Unit) {
    if (shutDown) return
    requestedDelays += delay
    pending += Pending(dueAtMillis = nowMillis + delay.toMillis(), task = task)
  }

  /** Runs every pending task in due order (including tasks they schedule) until none is left. */
  fun runAll() {
    while (pending.isNotEmpty() && !shutDown) {
      val next = pending.minBy { entry -> entry.dueAtMillis }
      pending.remove(element = next)
      nowMillis = next.dueAtMillis
      next.task()
    }
  }

  /** Runs only the tasks due within [duration] from now. */
  fun advanceBy(duration: Duration) {
    val until = nowMillis + duration.toMillis()
    while (!shutDown) {
      val next = pending.filter { entry -> entry.dueAtMillis <= until }.minByOrNull { entry -> entry.dueAtMillis } ?: break
      pending.remove(element = next)
      nowMillis = next.dueAtMillis
      next.task()
    }
    nowMillis = until
  }

  /** Drops every pending task and ignores later ones, like an executor after `shutdownNow`. */
  fun shutDown() {
    shutDown = true
    pending.clear()
  }

  /** A wall clock that follows this scheduler's virtual time, starting at [start]. */
  fun clock(start: Instant): Clock = object : Clock() {
    override fun getZone(): ZoneId = ZoneId.of("UTC")

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = start.plusMillis(nowMillis)
  }
}
