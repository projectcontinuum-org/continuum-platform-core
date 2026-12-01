package org.projectcontinuum.core.bridge.registration

import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue

class RegistrationExpiryPolicyTest {

  private val now = Instant.parse("2026-06-01T12:00:00Z")
  private val policy = RegistrationExpiryPolicy(
    properties = RegistrationExpiryProperties(minTtlSeconds = 30, maxTtlSeconds = 3600)
  )

  private fun decide(ttlSeconds: Int?, recordTimestamp: Instant? = now, at: Instant = now) =
    policy.decide(ttlSeconds = ttlSeconds, recordTimestamp = recordTimestamp, now = at)

  @Test
  fun `a time to live counts from the record timestamp`() {
    // Given a 180 s time to live and a record stamped exactly now; when the policy decides; then the expiry is
    // 180 s after the record time and nothing was clamped.
    val decision = decide(ttlSeconds = 180, recordTimestamp = now)

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(180), clampedFrom = null), decision)
  }

  @Test
  fun `a record a few seconds old expires that much earlier`() {
    // Given a record stamped 20 s ago; when the policy decides; then the expiry is counted from that older time,
    // so only 160 s of the 180 s remain.
    val decision = decide(ttlSeconds = 180, recordTimestamp = now.minusSeconds(20))

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(160), clampedFrom = null), decision)
  }

  @Test
  fun `a time to live below the minimum is raised to the minimum and reported`() {
    // Given a 5 s time to live (below the 30 s minimum); when the policy decides; then 30 s is used and the original
    // 5 s is reported as the clamped value.
    val decision = decide(ttlSeconds = 5)

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(30), clampedFrom = 5), decision)
  }

  @Test
  fun `a time to live above the maximum is cut to the maximum and reported`() {
    // Given a time to live of a whole day (above the one-hour maximum); when the policy decides; then one hour is
    // used and the original value is reported as clamped.
    val decision = decide(ttlSeconds = 86_400)

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(3600), clampedFrom = 86_400), decision)
  }

  @Test
  fun `a time to live of zero or less is raised to the minimum`() {
    // Given a time to live of zero and of a negative value; when the policy decides; then both are raised to the
    // minimum (a node must never get an already-over expiry just because the worker sent nonsense).
    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(30), clampedFrom = 0), decide(ttlSeconds = 0))
    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(30), clampedFrom = -7), decide(ttlSeconds = -7))
  }

  @Test
  fun `the minimum and the maximum themselves are not reported as clamped`() {
    // Given time-to-live values exactly at the range boundaries; when the policy decides; then they are used as they
    // are and nothing is reported as clamped.
    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(30), clampedFrom = null), decide(ttlSeconds = 30))
    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(3600), clampedFrom = null), decide(ttlSeconds = 3600))
  }

  @Test
  fun `a message without a time to live has no expiry`() {
    // Given a legacy message that carries no time to live; when the policy decides; then the decision is "no
    // expiry" (the node is stored but not listed).
    assertEquals(ExpiryDecision.NoExpiry, decide(ttlSeconds = null))
  }

  @Test
  fun `a message without a time to live has no expiry whatever its timestamp`() {
    // Given legacy messages with a missing and with a very old record timestamp; when the policy decides; then the
    // decision is still "no expiry": without a time to live the timestamp does not matter.
    assertEquals(ExpiryDecision.NoExpiry, decide(ttlSeconds = null, recordTimestamp = null))
    assertEquals(ExpiryDecision.NoExpiry, decide(ttlSeconds = null, recordTimestamp = now.minusSeconds(86_400)))
  }

  @Test
  fun `a record timestamp in the future counts from now`() {
    // Given a record stamped 10 minutes in the future (a producer clock that runs ahead); when the policy decides;
    // then the expiry is counted from now, so the node is not kept listed longer than its time to live.
    val decision = decide(ttlSeconds = 180, recordTimestamp = now.plusSeconds(600))

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(180), clampedFrom = null), decision)
  }

  @Test
  fun `a missing record timestamp counts from now`() {
    // Given a message with a time to live but no record timestamp; when the policy decides; then the expiry is
    // counted from the processing time.
    val decision = decide(ttlSeconds = 180, recordTimestamp = null)

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(180), clampedFrom = null), decision)
  }

  @Test
  fun `a message whose time to live ended before it arrived is already expired`() {
    // Given a record stamped 10 minutes ago with a 3 minute time to live (a replayed old message); when the policy
    // decides; then it is "already expired" and reports when it ended.
    val decision = decide(ttlSeconds = 180, recordTimestamp = now.minus(Duration.ofMinutes(10)))

    assertEquals(ExpiryDecision.AlreadyExpired(expiredAt = now.minusSeconds(420)), decision)
  }

  @Test
  fun `a message that expires exactly now is already expired`() {
    // Given a record whose time to live ends at this very instant; when the policy decides; then it counts as
    // expired (the expiry must be strictly in the future).
    val decision = decide(ttlSeconds = 180, recordTimestamp = now.minusSeconds(180))

    assertTrue(decision is ExpiryDecision.AlreadyExpired, "expected AlreadyExpired but was $decision")
  }

  @Test
  fun `a message that expires one second from now is kept`() {
    // Given a record whose time to live ends one second from now; when the policy decides; then it is kept with
    // that expiry.
    val decision = decide(ttlSeconds = 180, recordTimestamp = now.minusSeconds(179))

    assertEquals(ExpiryDecision.ExpiresAt(instant = now.plusSeconds(1), clampedFrom = null), decision)
  }

  @Test
  fun `a replayed backlog keeps only the announcements still inside their time to live`() {
    // Given ten announcements, one per minute, replayed one second after the last one;
    // when the policy decides for each; then only the last three (within 180 s) are live.
    // One node announced every 60 s for ten minutes (t0 ... t9); the bridge replays all of them one second after
    // the last announcement. With a time to live of 180 s only the announcements of the last three minutes count.
    val firstAnnouncement = now
    val announcements = (0..9).map { beat -> firstAnnouncement.plusSeconds(60L * beat) }
    val replayTime = announcements.last().plusSeconds(1)

    val decisions = announcements.map { announcedAt ->
      decide(ttlSeconds = 180, recordTimestamp = announcedAt, at = replayTime)
    }

    val live = decisions.mapIndexedNotNull { beat, decision -> beat.takeIf { decision is ExpiryDecision.ExpiresAt } }
    assertEquals(listOf(7, 8, 9), live)
    val expiredCount = decisions.count { it is ExpiryDecision.AlreadyExpired }
    assertEquals(7, expiredCount)
  }

  @Test
  fun `the newest announcement of a replayed backlog decides the final expiry`() {
    // Given the same replayed backlog of ten announcements; when the live decisions are applied in order; then the
    // last one wins, so the stored expiry is the newest announcement plus 180 s.
    val announcements = (0..9).map { beat -> now.plusSeconds(60L * beat) }
    val replayTime = announcements.last().plusSeconds(1)

    val lastLiveExpiry = announcements
      .map { announcedAt -> decide(ttlSeconds = 180, recordTimestamp = announcedAt, at = replayTime) }
      .filterIsInstance<ExpiryDecision.ExpiresAt>()
      .last()

    assertEquals(announcements.last().plusSeconds(180), lastLiveExpiry.instant)
  }
}
