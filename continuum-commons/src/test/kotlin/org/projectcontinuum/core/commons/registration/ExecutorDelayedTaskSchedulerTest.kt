package org.projectcontinuum.core.commons.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ExecutorDelayedTaskSchedulerTest {

  @Test
  fun `a scheduled task runs on the named daemon thread`() {
    // Given a scheduler that owns a daemon thread named "registration-test"; when a task is scheduled with a tiny
    // delay; then it runs, on a thread with that name, and the thread is a daemon.
    val scheduler = ExecutorDelayedTaskScheduler.withDaemonThread(threadName = "registration-test")
    val ran = CountDownLatch(1)
    val threadSeen = AtomicReference<Thread>()

    try {
      scheduler.schedule(delay = Duration.ofMillis(1)) {
        threadSeen.set(Thread.currentThread())
        ran.countDown()
      }

      assertTrue(ran.await(5, TimeUnit.SECONDS))
      assertEquals("registration-test", threadSeen.get().name)
      assertTrue(threadSeen.get().isDaemon)
    } finally {
      scheduler.shutdown()
    }
  }

  @Test
  fun `a task scheduled after shutdown is dropped without an error`() {
    // Given a scheduler that has been shut down; when a task is scheduled afterwards; then no exception is thrown and
    // the task never runs.
    val scheduler = ExecutorDelayedTaskScheduler.withDaemonThread(threadName = "registration-test")
    val ran = CountDownLatch(1)

    scheduler.shutdown()
    scheduler.schedule(delay = Duration.ZERO) { ran.countDown() }

    assertFalse(ran.await(200, TimeUnit.MILLISECONDS))
  }
}
