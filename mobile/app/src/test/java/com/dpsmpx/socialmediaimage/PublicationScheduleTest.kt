package com.dpsmpx.socialmediaimage

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

class PublicationScheduleTest {
    @Test fun clockTimeBecomesAnInstantInTheSelectedZone() {
        val now = Instant.parse("2026-12-12T12:00:00Z").toEpochMilli()
        val local = LocalDateTime.parse("2026-12-12T16:30")
        val zone = ZoneId.of("Europe/Moscow")
        assertEquals(Instant.parse("2026-12-12T13:30:00Z").toEpochMilli(), publicationReminderTime(local, zone, now))
        assertThrows(IllegalArgumentException::class.java) { publicationReminderTime(local.minusHours(2), zone, now) }
    }

    @Test fun daylightSavingGapIsRejectedAndOverlapUsesTheFirstFutureOccurrence() {
        val zone = ZoneId.of("Europe/Berlin")
        val gap = LocalDateTime.parse("2026-03-29T02:30")
        val overlap = LocalDateTime.parse("2026-10-25T02:30")
        assertThrows(IllegalArgumentException::class.java) { publicationReminderTime(gap, zone, 0) }
        assertEquals(Instant.parse("2026-10-25T00:30:00Z").toEpochMilli(), publicationReminderTime(overlap, zone, 0))
        val afterFirst = Instant.parse("2026-10-25T01:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-10-25T01:30:00Z").toEpochMilli(), publicationReminderTime(overlap, zone, afterFirst))
    }

    @Test fun earliestFutureUndeliveredReminderIsSelectedAfterEdits() {
        val pending = PublicationReminder("CI-0001", "telegram.ru", "Материал", 400, "UTC")
        val sooner = pending.copy(variant = "website.ru", at = 300)
        val expired = pending.copy(variant = "website.en", at = 100)
        val delivered = pending.copy(variant = "vk.ru", at = 200, notified = true)
        assertEquals(300L, nextPublicationAlarm(listOf(pending, expired, delivered, sooner), 100))
        assertEquals(400L, nextPublicationAlarm(listOf(pending, expired, delivered), 100))
        assertNull(nextPublicationAlarm(listOf(expired, delivered), 100))
    }
}
