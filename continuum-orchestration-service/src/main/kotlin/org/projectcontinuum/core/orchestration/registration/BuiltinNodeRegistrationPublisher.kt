package org.projectcontinuum.core.orchestration.registration

import jakarta.annotation.PreDestroy
import org.projectcontinuum.core.commons.registration.ExecutorDelayedTaskScheduler
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * Registers the built-in nodes ([BuiltinNodes.all], today only the Loop) in the node registry when the orchestration
 * service has started and keeps them registered: one `FeatureRegistrationRequest` per node on the feature registration
 * topic, keyed by node id, exactly like a feature worker's `FeatureRegistrationPublisher`. The message bridge stores
 * it, so the node appears in the palette, node search, the node tree and the documentation endpoint.
 *
 * Every message carries a time to live and the registry hides a node whose message has expired, so after the start-up
 * registration a [BuiltinNodeRegistrationHeartbeat] announces the nodes again every interval
 * ([BuiltinRegistrationProperties]: 60 s by default, valid for 180 s), with the same worker id.
 *
 * The start-up sends run on a background thread ([RetryingRegistration], [RegistrationRetryPolicy]: 5 attempts over
 * about two minutes), so start-up never waits for Kafka or the schema registry, and workflows run meanwhile. One worker
 * id per start is shared by every attempt and every heartbeat. Shutting the service down stops pending retries and
 * the heartbeat.
 */
@Component
class BuiltinNodeRegistrationPublisher internal constructor(
  private val sender: RegistrationSender,
  private val scheduler: RetryScheduler,
  private val retryPolicy: RegistrationRetryPolicy,
  private val ttlSeconds: Int,
  private val heartbeat: BuiltinNodeRegistrationHeartbeat,
  private val shutdownAction: () -> Unit,
) {

  /** Production wiring: the real sender and one daemon thread named `builtin-node-registration`. */
  @org.springframework.beans.factory.annotation.Autowired
  constructor(streamBridge: StreamBridge, properties: BuiltinRegistrationProperties) : this(
    sender = BuiltinNodeRegistrationSender(streamBridge = streamBridge),
    executor = newRegistrationExecutor(),
    properties = properties,
  )

  /**
   * Wires the retries and the heartbeat onto one shared executor, so a single thread (and a single shutdown) serves
   * both. The time to live of the start-up messages is taken from the same timing the heartbeat uses.
   */
  private constructor(
    sender: RegistrationSender,
    executor: ScheduledExecutorService,
    properties: BuiltinRegistrationProperties,
  ) : this(
    sender = sender,
    scheduler = executorScheduler(executor = executor),
    retryPolicy = RegistrationRetryPolicy(),
    ttlSeconds = properties.timing.ttlSeconds,
    heartbeat = BuiltinNodeRegistrationHeartbeat(
      sender = sender,
      timing = properties.timing,
      scheduler = ExecutorDelayedTaskScheduler(executor = executor),
    ),
    shutdownAction = { executor.shutdownNow() },
  )

  private companion object {
    /** The single daemon thread that runs start-up sends and renewals, so it never blocks application start-up or JVM exit. */
    fun newRegistrationExecutor(): ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
      Thread(runnable, "builtin-node-registration").apply { isDaemon = true }
    }

    /** Adapts the executor to the [RetryScheduler] shape the retrying registration expects. */
    fun executorScheduler(executor: ScheduledExecutorService): RetryScheduler {
      val delayedTasks = ExecutorDelayedTaskScheduler(executor = executor)
      return RetryScheduler { delay, task -> delayedTasks.schedule(delay = delay, task = task) }
    }
  }

  /** Starts the start-up registration and the renewal once the application is ready; returns at once. */
  @EventListener(ApplicationReadyEvent::class)
  fun publishBuiltinNodeRegistrations() {
    // One worker id for this start, shared by the start-up attempts and every later renewal.
    publish(definitions = BuiltinNodes.all, workerId = "orchestration-${UUID.randomUUID()}", registeredAt = Instant.now())
  }

  /** Starts one retrying registration per definition and the periodic renewal, and returns at once. */
  internal fun publish(definitions: List<BuiltinNodeDefinition>, workerId: String, registeredAt: Instant) {
    // Start-up registration: every definition is sent with retries (Kafka or the schema registry may come up late).
    definitions.forEach { definition ->
      RetryingRegistration(
        identity = RegistrationIdentity(
          definition = definition,
          workerId = workerId,
          registeredAt = registeredAt,
          ttlSeconds = ttlSeconds,
        ),
        sender = sender,
        scheduler = scheduler,
        policy = retryPolicy,
      ).start()
    }
    // Renewal: from one interval on, announce again so the registry does not expire the nodes.
    heartbeat.start(definitions = definitions, workerId = workerId)
  }

  /** Stops pending retries and the periodic renewal when the service shuts down. */
  @PreDestroy
  fun stopRegistrations() {
    // Stop the heartbeat first so it schedules nothing more, then shut the shared executor down.
    heartbeat.stop()
    shutdownAction()
  }
}
