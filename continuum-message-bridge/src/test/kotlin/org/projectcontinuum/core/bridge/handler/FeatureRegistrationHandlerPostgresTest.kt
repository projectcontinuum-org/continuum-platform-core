package org.projectcontinuum.core.bridge.handler

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.bridge.registration.RegistrationExpiryPolicy
import org.projectcontinuum.core.bridge.registration.RegistrationExpiryProperties
import org.projectcontinuum.core.bridge.repository.NodeTreePostgresFixture
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/**
 * The handler, the expiry policy and the real sync service on a real PostgreSQL server: what a registration message
 * leaves in `expires_at`, including a replayed backlog.
 */
@Testcontainers(disabledWithoutDocker = true)
class FeatureRegistrationHandlerPostgresTest {

  private val now = Instant.parse("2026-06-01T12:00:00Z")
  private val nodeId = "org.example.node.SampleNodeModel"

  @BeforeEach
  fun setUp() {
    fixture.resetWithBridgeSchema()
  }

  /** Creates a handler whose clock is fixed at [processingTime], as if the message were processed at that moment. */
  private fun handlerAt(processingTime: Instant) = FeatureRegistrationHandler(
    nodeTreeSyncService = fixture.syncService,
    objectMapper = jacksonObjectMapper(),
    expiryPolicy = RegistrationExpiryPolicy(
      properties = RegistrationExpiryProperties(minTtlSeconds = 30, maxTtlSeconds = 3600),
    ),
    clock = Clock.fixed(processingTime, ZoneOffset.UTC),
  ).featureRegistrationHandler()

  /** Delivers one registration of the sample node (placed under categories `a` and `b`) to the handler. */
  private fun deliver(processingTime: Instant, ttlSeconds: Int?, recordTimestamp: Instant?) {
    val request = RegistrationMessages.request(nodeId = nodeId, ttlSeconds = ttlSeconds, categories = listOf("a", "b"))
    handlerAt(processingTime = processingTime)
      .accept(RegistrationMessages.message(request = request, recordTimestamp = recordTimestamp))
  }

  @Test
  fun `a message with a time to live stores its expiry on every placement`() {
    // Given a registration with a 180 s time to live for a node listed under two categories; when it is delivered;
    // then both stored rows carry the same expiry (record time + 180 s).
    deliver(processingTime = now, ttlSeconds = 180, recordTimestamp = now)

    assertEquals(listOf<Instant?>(now.plusSeconds(180), now.plusSeconds(180)), fixture.expiresAtOf(nodeId = nodeId))
  }

  @Test
  fun `a legacy message stores the node without an expiry and clears one set before`() {
    // Given a node that already has an expiry; when a legacy message without a time to live arrives later;
    // then every placement's expiry is cleared to null (the last message decides).
    deliver(processingTime = now, ttlSeconds = 180, recordTimestamp = now)

    deliver(processingTime = now.plusSeconds(60), ttlSeconds = null, recordTimestamp = now.plusSeconds(60))

    assertEquals(listOf<Instant?>(null, null), fixture.expiresAtOf(nodeId = nodeId))
  }

  @Test
  fun `an expired message is not stored and does not touch an existing expiry`() {
    // Given a stored node with a live expiry; when an old message whose time to live is already over is delivered;
    // then it is skipped and the existing expiry stays unchanged.
    deliver(processingTime = now, ttlSeconds = 180, recordTimestamp = now)

    deliver(processingTime = now.plusSeconds(1_000), ttlSeconds = 180, recordTimestamp = now.minusSeconds(500))

    assertEquals(listOf<Instant?>(now.plusSeconds(180), now.plusSeconds(180)), fixture.expiresAtOf(nodeId = nodeId))
  }

  @Test
  fun `an expired message for an unknown node creates no row`() {
    // Given an empty registry; when an already-expired message for a new node is delivered; then no row is created.
    deliver(processingTime = now, ttlSeconds = 180, recordTimestamp = now.minusSeconds(500))

    assertEquals(emptyList<Instant?>(), fixture.expiresAtOf(nodeId = nodeId))
  }

  @Test
  fun `replaying ten heartbeats leaves the expiry of the newest one still in its time to live`() {
    // Given ten heartbeats of one worker (one per minute) that are all replayed just after the last one;
    // when they are delivered in order; then the stored expiry is the newest heartbeat's (last + 180 s).
    val announcements = (0..9).map { beat -> now.plusSeconds(60L * beat) }
    val replayTime = announcements.last().plusSeconds(1)

    announcements.forEach { announcedAt ->
      deliver(processingTime = replayTime, ttlSeconds = 180, recordTimestamp = announcedAt)
    }

    val expectedExpiry = announcements.last().plusSeconds(180)
    assertEquals(listOf<Instant?>(expectedExpiry, expectedExpiry), fixture.expiresAtOf(nodeId = nodeId))
  }

  @Test
  fun `a replayed backlog of a stopped worker leaves no node with a future expiry`() {
    // Given ten heartbeats of a worker that stopped long ago, replayed 10 minutes after the last one;
    // when they are delivered; then every message is already expired, so no row is stored at all.
    val announcements = (0..9).map { beat -> now.plusSeconds(60L * beat) }
    val replayTime = announcements.last().plusSeconds(600)

    announcements.forEach { announcedAt ->
      deliver(processingTime = replayTime, ttlSeconds = 180, recordTimestamp = announcedAt)
    }

    assertEquals(emptyList<Instant?>(), fixture.expiresAtOf(nodeId = nodeId))
  }

  companion object {
    @Container
    @JvmField
    val postgreSql = PostgreSQLContainer<Nothing>("postgres:16-alpine")

    private lateinit var fixture: NodeTreePostgresFixture

    @BeforeAll
    @JvmStatic
    fun createFixture() {
      fixture = NodeTreePostgresFixture(postgreSql = postgreSql)
    }

    @AfterAll
    @JvmStatic
    fun closeFixture() {
      fixture.close()
    }
  }
}
