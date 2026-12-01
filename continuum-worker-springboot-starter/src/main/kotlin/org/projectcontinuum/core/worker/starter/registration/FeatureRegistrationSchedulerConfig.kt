package org.projectcontinuum.core.worker.starter.registration

import org.projectcontinuum.core.commons.registration.ExecutorDelayedTaskScheduler
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Provides the background thread that repeats the worker's node registration. It is a bean of its own so Spring stops
 * the thread when the application context closes, and so tests can hand the publisher a scheduler that runs on virtual
 * time.
 */
@Configuration
class FeatureRegistrationSchedulerConfig {

  /** The scheduler bean; Spring calls its `shutdown` when the context closes so the thread does not outlive it. */
  @Bean(name = [SCHEDULER_BEAN_NAME], destroyMethod = "shutdown")
  fun featureRegistrationScheduler(): ExecutorDelayedTaskScheduler =
    ExecutorDelayedTaskScheduler.withDaemonThread(threadName = THREAD_NAME)

  companion object {
    /** Bean name the publisher asks for with a qualifier, so no other scheduler bean can be picked by mistake. */
    const val SCHEDULER_BEAN_NAME = "featureRegistrationScheduler"

    /** Thread name, visible in thread dumps and logs. */
    const val THREAD_NAME = "feature-registration"
  }
}
