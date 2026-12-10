package org.projectcontinuum.core.commons.registration

import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Runs a task once after a delay. Production code uses [ExecutorDelayedTaskScheduler] (a background thread); tests
 * replace it with a fake that advances virtual time, so nothing sleeps.
 */
fun interface DelayedTaskScheduler {

  /**
   * Runs [task] once, [delay] from now, on a thread of the scheduler's choosing.
   *
   * @param delay how long to wait before the task starts.
   * @param task the work to run; an exception it throws must be handled by the task itself.
   */
  fun schedule(delay: Duration, task: () -> Unit)
}

/**
 * A [DelayedTaskScheduler] over a [ScheduledExecutorService]. Once the executor is shut down, further tasks are
 * silently dropped, so a heartbeat that is stopped during shutdown cannot fail on a rejected task.
 */
class ExecutorDelayedTaskScheduler(
  private val executor: ScheduledExecutorService,
) : DelayedTaskScheduler {

  /** Hands the task to the executor after [delay]; does nothing once the executor has been shut down. */
  override fun schedule(delay: Duration, task: () -> Unit) {
    // After shutdown there is nothing left to run: drop the task instead of throwing into a stopping service.
    if (executor.isShutdown) {
      return
    }
    try {
      executor.schedule({ task() }, delay.toMillis(), TimeUnit.MILLISECONDS)
    } catch (_: RejectedExecutionException) {
      // The executor was shut down between the check and the call: the service is stopping, nothing to schedule.
    }
  }

  /** Stops the thread and drops every pending task. */
  fun shutdown() {
    executor.shutdownNow()
  }

  companion object {
    /** A scheduler that owns one daemon thread with the given name, so it never keeps the JVM alive. */
    fun withDaemonThread(threadName: String): ExecutorDelayedTaskScheduler {
      // One thread is enough: a heartbeat runs its beats one after the other. The thread is a daemon so a
      // forgotten scheduler cannot block JVM exit.
      val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, threadName).apply { isDaemon = true }
      }
      return ExecutorDelayedTaskScheduler(executor = executor)
    }
  }
}
