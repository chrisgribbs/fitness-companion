package com.fitcompanion.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class AllDayTest {
    private val zone = ZoneId.of("Australia/Brisbane")
    private val today = LocalDate.of(2026, 12, 2)

    @Test fun countsWholeDayDistanceNotJustWorkouts() {
        val c = ChallengeDefinition("g", "Great Ocean Road", ChallengeMetric.DISTANCE, 240_000.0, true, true, today.minusDays(5))
        val workout = ActivityRecord("w", ActivityKind.WALK, Instant.parse("2026-12-01T06:00:00Z"), Instant.parse("2026-12-01T06:20:00Z"), 1060.0, null)
        val daily = (0..5).map { DailyMetric(today.minusDays(it.toLong()), distanceMeters = 5000.0) } +
            DailyMetric(today.minusDays(9), distanceMeters = 9000.0) // before the start: not counted
        val p = ChallengeEngine.progress(c, listOf(workout), today, zone, daily = daily)
        assertEquals(30_000.0, p.totalMeters, 0.1) // 6 days × 5 km; the workout is inside those totals, not added again
        val workoutsOnly = ChallengeEngine.progress(c.copy(countAllDay = false), listOf(workout), today, zone, daily = daily)
        assertEquals(1060.0, workoutsOnly.totalMeters, 0.1)
    }
}
