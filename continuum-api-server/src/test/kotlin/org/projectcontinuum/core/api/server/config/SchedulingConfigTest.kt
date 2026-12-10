package org.projectcontinuum.core.api.server.config

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.api.server.service.NodeOutputCachePruner
import org.springframework.boot.convert.ApplicationConversionService
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.core.env.MapPropertySource
import org.springframework.scheduling.config.ScheduledTaskHolder
import kotlin.test.assertTrue

/** `@Scheduled` methods run only when scheduling is enabled; the cache pruner must actually be scheduled. */
class SchedulingConfigTest {

  @Test
  fun `the node output cache pruner is registered as a scheduled task`() {
    AnnotationConfigApplicationContext().use { context ->
      context.environment.propertySources.addFirst(
        MapPropertySource(
          "test",
          mapOf("continuum.core.api-server.cache-directory-base-path" to "build/tmp/scheduling-config-test"),
        ),
      )
      // Spring Boot registers this conversion service at startup; it turns "PT24H" into the pruner's Duration
      context.beanFactory.conversionService = ApplicationConversionService.getSharedInstance()
      context.register(SchedulingConfig::class.java, NodeOutputCachePruner::class.java)
      context.refresh()

      val scheduledMethods = context.getBeansOfType(ScheduledTaskHolder::class.java).values
        .flatMap { holder -> holder.scheduledTasks }
        .map { task -> task.task.runnable.toString() }
      assertTrue(
        actual = scheduledMethods.any { method -> method.contains("NodeOutputCachePruner.scheduledPrune") },
        message = scheduledMethods.toString(),
      )
    }
  }
}
