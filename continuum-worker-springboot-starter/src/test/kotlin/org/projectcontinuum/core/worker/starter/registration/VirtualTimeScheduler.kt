package org.projectcontinuum.core.worker.starter.registration

import org.projectcontinuum.core.commons.registration.DelayedTaskScheduler
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/** A scheduler that never sleeps: tasks run when a test advances its virtual clock. */
class VirtualTimeScheduler : DelayedTaskScheduler {

  /** Tasks waiting for their due time. */
  private class Pending(val dueAt: Duration, val task: () -> Unit)

  private val pending = mutableListOf<Pending>()

  /** The current virtual time, advanced only by [advanceBy]. */
  var now: Duration = Duration.ZERO
    private set

  /** How many tasks are still waiting. */
  val pendingTaskCount: Int get() = pending.size

  /** Records the task with its due time (now + [delay]); it runs when [advanceBy] reaches that time. */
  override fun schedule(delay: Duration, task: () -> Unit) {
    pending.add(element = Pending(dueAt = now.plus(delay), task = task))
  }

  /** Runs every task that becomes due within [duration], in due order, including tasks scheduled meanwhile. */
  fun advanceBy(duration: Duration) {
    val target = now.plus(duration)
    while (true) {
      // Pick the earliest task due by the target time; stop when none is left.
      val next = pending.filter { it.dueAt <= target }.minByOrNull { it.dueAt } ?: break
      pending.remove(element = next)
      // Move the clock to the task's due time so it (and any task it schedules) sees the right "now".
      now = next.dueAt
      next.task()
    }
    now = target
  }

  /** A wall clock that follows this scheduler's virtual time, starting at [start]. */
  fun clock(start: Instant): Clock = object : Clock() {
    override fun getZone(): ZoneId = ZoneId.of("UTC")

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = start.plus(now)
  }
}
