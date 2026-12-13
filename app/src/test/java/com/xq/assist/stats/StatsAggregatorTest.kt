package com.xq.assist.stats

import org.junit.Assert.assertEquals
import org.junit.Test

class StatsAggregatorTest {

    @Test
    fun countsEventsAndSessions() {
        val events = listOf(
            EventRow(1, 100, "manual_analysis", null, null, 0, "manual", 600, null),
            EventRow(2, 200, "auto_analysis", null, null, 0, "auto", 500, null),
            EventRow(3, 300, "opponent_analysis", null, null, 1, "opponent", 400, null),
            EventRow(4, 400, "manual_analysis", null, null, 0, "manual", 700, null),
            EventRow(5, 500, "other_event", null, null, 0, null, 0, null),
        )
        val sessions = listOf(
            SessionRow(1, 0, 1000, 1000, "overlay", null, "destroy"),
            // end/duration 都为空：没有可计时长，按 0 处理而非崩溃。
            SessionRow(2, 2000, null, null, "overlay", null, null),
        )

        val s = StatsAggregator.aggregate(
            events, sessions, pendingLogs = 7, lastLogTs = 4321L,
        )

        assertEquals(4, s.analyzeCount)
        assertEquals(2, s.manualCount)
        assertEquals(1, s.autoCount)
        assertEquals(1, s.opponentCount)
        assertEquals(2, s.sessionCount)
        assertEquals(1000L, s.totalActiveMs)
        assertEquals(7, s.pendingLogs)
        assertEquals(500L, s.lastEventTs)
        assertEquals(4321L, s.lastLogTs)
    }
}
