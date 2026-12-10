package org.projectcontinuum.core.worker.starter.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.node.ContinuumNodeModel
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.projectcontinuum.core.worker.starter.registration.fixture.node.DocumentedSampleNodeModel
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Scope
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Wires the real publisher, scheduler and properties through Spring with a one-second interval, to prove the
 * production wiring (constructor injection, the scheduler bean and its shutdown) works and not only the parts.
 */
class FeatureRegistrationPublisherWiringTest {

  private val sentRequests = CopyOnWriteArrayList<FeatureRegistrationRequest>()
  private val firstRoundSent = CountDownLatch(1)

  @Configuration
  class NodeConfiguration {
    @Bean
    @Scope("prototype")
    fun documentedSampleNode(): ContinuumNodeModel = DocumentedSampleNodeModel()
  }

  private fun runner(): ApplicationContextRunner {
    val recordingSender = FeatureRegistrationSender { request ->
      sentRequests.add(element = request)
      firstRoundSent.countDown()
      FeatureRegistrationSendResult.Sent
    }
    return ApplicationContextRunner()
      .withUserConfiguration(
        NodeConfiguration::class.java,
        FeatureRegistrationSchedulerConfig::class.java,
        RegistrationTimingProperties::class.java,
        NodeRegistrationSnapshots::class.java,
        FeatureRegistrationPublisher::class.java,
      )
      .withBean(FeatureRegistrationSender::class.java, { recordingSender })
      .withPropertyValues(
        "continuum.core.worker.registration.interval-seconds=1",
        "continuum.core.worker.registration.ttl-seconds=3",
        "continuum.core.worker.registration.jitter-percent=0",
        "continuum.core.worker.node-task-queue=WIRED_QUEUE",
      )
  }

  @Test
  fun `the published bean announces its node on the real scheduler and stops with the context`() {
    // Given the real publisher, scheduler and properties wired by Spring with a one-second interval; when the
    // application is ready; then the node is announced with the configured task queue and time to live, and after
    // the context closes (the scheduler bean is shut down) no further announcement arrives.
    var sentAfterClose = 0
    runner().run { context ->
      context.getBean(FeatureRegistrationPublisher::class.java).publishFeatureRegistrations()
      assertTrue(firstRoundSent.await(10, TimeUnit.SECONDS), "the first announcement must arrive")

      val first = sentRequests.first()
      assertEquals(DocumentedSampleNodeModel::class.java.name, first.getNodeId())
      assertEquals("WIRED_QUEUE", first.getTaskQueue())
      assertEquals(3, first.getTtlSeconds())
    }

    // The context is closed now: the scheduler bean has been shut down, so no further round may arrive.
    sentAfterClose = sentRequests.size
    Thread.sleep(1_500)
    assertEquals(sentAfterClose, sentRequests.size)
  }
}
