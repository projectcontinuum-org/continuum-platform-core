package org.projectcontinuum.core.bridge.handler

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.bridge.registration.RegistrationExpiryPolicy
import org.projectcontinuum.core.bridge.registration.RegistrationExpiryProperties
import org.projectcontinuum.core.bridge.service.NodeTreeSyncService
import org.slf4j.LoggerFactory
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class FeatureRegistrationHandlerTest {

  private val now = Instant.parse("2026-06-01T12:00:00Z")
  private val syncService: NodeTreeSyncService = mock()
  private val logAppender = ListAppender<ILoggingEvent>().apply { start() }
  private val handlerLogger = LoggerFactory.getLogger(FeatureRegistrationHandler::class.java) as Logger

  private val handler = FeatureRegistrationHandler(
    nodeTreeSyncService = syncService,
    objectMapper = jacksonObjectMapper(),
    expiryPolicy = RegistrationExpiryPolicy(
      properties = RegistrationExpiryProperties(minTtlSeconds = 30, maxTtlSeconds = 3600),
    ),
    clock = Clock.fixed(now, ZoneOffset.UTC),
  )

  @BeforeEach
  fun attachAppender() {
    handlerLogger.addAppender(logAppender)
  }

  @AfterEach
  fun detachAppender() {
    handlerLogger.detachAppender(logAppender)
  }

  /** Hands the handler one message with the given time to live and record timestamp. */
  private fun accept(ttlSeconds: Int?, recordTimestamp: Instant?) {
    val request = RegistrationMessages.request(ttlSeconds = ttlSeconds)
    handler.featureRegistrationHandler().accept(RegistrationMessages.message(request = request, recordTimestamp = recordTimestamp))
  }

  /** Verifies that `sync` was called [expectedCalls] times and returns the expiry argument of each call. */
  private fun capturedExpiries(expectedCalls: Int): List<Instant?> {
    val expiries = argumentCaptor<Instant>()
    verify(mock = syncService, mode = times(numInvocations = expectedCalls)).sync(
      nodeId = any(),
      name = any(),
      taskQueue = any(),
      workerId = any(),
      featureId = any(),
      nodeManifest = any(),
      documentationMarkdown = any(),
      categories = any(),
      extensions = any(),
      registeredAt = any(),
      lastSeenAt = any(),
      expiresAt = expiries.capture(),
    )
    return expiries.allValues
  }

  @Test
  fun `a message with a time to live is stored with the computed expiry`() {
    // Given a registration with a 180 s time to live recorded 10 s ago; when the handler processes it;
    // then the sync service is called once with an expiry of 170 s from now.
    accept(ttlSeconds = 180, recordTimestamp = now.minusSeconds(10))

    assertEquals(listOf<Instant?>(now.plusSeconds(170)), capturedExpiries(expectedCalls = 1))
  }

  @Test
  fun `the node's own data and the processing time are passed on unchanged`() {
    // Given a registration for the sample node; when the handler processes it; then the node id, title, task queue,
    // worker, feature, documentation, categories and announcement time reach the sync service unchanged, and the
    // last-seen time is the handler's processing time.
    accept(ttlSeconds = 180, recordTimestamp = now)

    verify(mock = syncService).sync(
      nodeId = eq(value = "org.example.node.SampleNodeModel"),
      name = eq(value = "Sample"),
      taskQueue = eq(value = "QUEUE"),
      workerId = eq(value = "worker-1"),
      featureId = eq(value = "org.example"),
      nodeManifest = any(),
      documentationMarkdown = eq(value = "# Sample"),
      categories = eq(value = listOf("Analytics")),
      extensions = any(),
      registeredAt = eq(value = Instant.parse("2026-06-01T11:59:00Z")),
      lastSeenAt = eq(value = now),
      expiresAt = anyOrNull(),
    )
  }

  @Test
  fun `a legacy message without a time to live is stored with no expiry`() {
    // Given a message that carries no time to live; when the handler processes it; then the node is still synced,
    // with a null expiry.
    accept(ttlSeconds = null, recordTimestamp = now)

    assertNull(capturedExpiries(expectedCalls = 1).single())
  }

  @Test
  fun `a message whose time to live ended before it arrived is not stored`() {
    // Given a message recorded 10 minutes ago with a 3 minute time to live; when the handler processes it;
    // then the sync service is never called.
    accept(ttlSeconds = 180, recordTimestamp = now.minusSeconds(600))

    verify(mock = syncService, mode = never()).sync(
      nodeId = any(),
      name = any(),
      taskQueue = any(),
      workerId = any(),
      featureId = any(),
      nodeManifest = any(),
      documentationMarkdown = any(),
      categories = any(),
      extensions = any(),
      registeredAt = any(),
      lastSeenAt = any(),
      expiresAt = anyOrNull(),
    )
  }

  @Test
  fun `a time to live outside the allowed range is clamped and warned about`() {
    // Given a message asking for a 5 s time to live (below the 30 s minimum); when the handler processes it;
    // then 30 s is stored and exactly one warning names the requested 5 s.
    accept(ttlSeconds = 5, recordTimestamp = now)

    assertEquals(listOf<Instant?>(now.plusSeconds(30)), capturedExpiries(expectedCalls = 1))
    val warnings = logAppender.list.filter { event -> event.level == Level.WARN }
    assertEquals(1, warnings.size)
    assertTrue(warnings.single().formattedMessage.contains(other = "5 s"), warnings.single().formattedMessage)
  }

  @Test
  fun `a message without a record timestamp counts from the processing time and is warned about`() {
    // Given a message with a time to live but no Kafka record timestamp; when the handler processes it;
    // then the expiry counts from now and one warning mentions the missing record timestamp.
    accept(ttlSeconds = 180, recordTimestamp = null)

    assertEquals(listOf<Instant?>(now.plusSeconds(180)), capturedExpiries(expectedCalls = 1))
    val warnings = logAppender.list.filter { event -> event.level == Level.WARN }
    assertEquals(1, warnings.size)
    assertTrue(warnings.single().formattedMessage.contains(other = "record timestamp"), warnings.single().formattedMessage)
  }

  @Test
  fun `a legacy message without a record timestamp is not warned about`() {
    // Given a legacy message (no time to live) that also lacks a record timestamp; when the handler processes it;
    // then no warning is logged, because the timestamp would not be used anyway.
    accept(ttlSeconds = null, recordTimestamp = null)

    assertEquals(0, logAppender.list.count { event -> event.level == Level.WARN })
  }

  @Test
  fun `a normal message logs nothing above debug`() {
    // Given an ordinary heartbeat message; when the handler processes it; then nothing is logged at INFO or above
    // (every worker repeats its message every minute).
    accept(ttlSeconds = 180, recordTimestamp = now)

    assertEquals(0, logAppender.list.count { event -> event.level.isGreaterOrEqual(Level.INFO) })
  }

  @Test
  fun `an exception from the sync is logged as an error and not thrown`() {
    // Given a sync service that throws (the database is down); when the handler processes a message;
    // then the exception does not escape the consumer and exactly one error is logged.
    whenever(
      methodCall = syncService.sync(
        nodeId = any(),
        name = any(),
        taskQueue = any(),
        workerId = any(),
        featureId = any(),
        nodeManifest = any(),
        documentationMarkdown = any(),
        categories = any(),
        extensions = any(),
        registeredAt = any(),
        lastSeenAt = any(),
        expiresAt = anyOrNull(),
      ),
    ).doThrow(t = IllegalStateException("database down"))

    accept(ttlSeconds = 180, recordTimestamp = now)

    val errors = logAppender.list.filter { event -> event.level == Level.ERROR }
    assertEquals(1, errors.size)
  }
}
