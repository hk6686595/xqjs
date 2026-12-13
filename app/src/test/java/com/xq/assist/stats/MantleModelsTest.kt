package com.xq.assist.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MantleModelsTest {

    private fun log(id: Long, fen: String? = "rnbakabnr/9/1c5c1c1c1c1/9/9/9/9/1C5C1C1C1C1/9/RNBAKABNR w") =
        ChessLogRow(
            id = id, ts = id * 100, mode = "manual", gameSource = "tiantian",
            engineKind = "pikafish", fen = fen, bestMove = "h2e2", notation = "炮二平五",
            scoreCp = 12, mateIn = null, depth = 10, nodes = 1000L, elapsedMs = 600L,
            sideToMove = 0, perspective = 0, flipped = false, pieceCount = 32,
            issuesCount = 0, issuesText = null, confidence = 0.98f, uploaded = false,
        )

    @Test
    fun deviceMapContainsCounts() {
        val d = DeviceInfo(
            "id1", "maker", "Model", "14", 34, "arm64-v8a",
            1080, 2400, 2.625f, 67, "0.12.0", 1L, 2L,
        )
        val s = LocalStats(
            analyzeCount = 5, manualCount = 4, autoCount = 1, opponentCount = 0,
            sessionCount = 2, totalActiveMs = 60_000L, pendingLogs = 3, lastLogTs = 9L,
        )
        val m = MantleModels.deviceMap(d, s, 123L)
        assertEquals("id1", m["deviceId"])
        assertEquals(5, m["analyzeCount"])
        assertEquals(1, m["autoCount"])
        assertEquals(60_000L, m["activeMs"])
        assertEquals("0.12.0(67)", m["appVersion"])
        assertEquals(123L, m["lastSeen"])
    }

    @Test
    fun logsPatchMapWrapsRecent() {
        val p = MantleModels.logsPatchMap(listOf(log(1), log(2)), 99L)
        assertEquals(99L, p["updatedAt"])
        @Suppress("UNCHECKED_CAST")
        val recent = p["recent"] as List<Map<String, Any?>>
        assertEquals(2, recent.size)
        assertEquals("manual", recent[0]["mode"])
        assertEquals("h2e2", recent[0]["move"])
        assertEquals("炮二平五", recent[0]["notation"])
    }

    @Test
    fun incrementMapShape() {
        val m = MantleModels.incrementMap("installs", 1L)
        assertEquals("installs", m["key"])
        assertEquals(1L, m["by"])
    }

    @Test
    fun fitRowsDropsOldestUnderBudget() {
        val bigFen = "x".repeat(2000)
        val rows = (1..40).map { log(it.toLong(), fen = bigFen) }
        val fit = MantleModels.fitRows(rows, maxBytes = 10_000)
        assertTrue(fit.size < rows.size)
        assertTrue(fit.all { it.id > rows.first().id })
        val total = fit.sumOf { MantleModels.estimateRowBytes(it) } + 64
        assertTrue(total <= 10_000)
    }

    @Test
    fun classifyCodes() {
        assertEquals(SyncError.AUTH, MantleModels.classify(401, false))
        assertEquals(SyncError.AUTH, MantleModels.classify(403, false))
        assertEquals(SyncError.RATE_LIMIT, MantleModels.classify(429, false))
        assertEquals(SyncError.TOO_LARGE, MantleModels.classify(413, false))
        assertEquals(SyncError.RETRYABLE, MantleModels.classify(500, false))
        assertEquals(SyncError.RETRYABLE, MantleModels.classify(null, true))
        assertEquals(SyncError.OK, MantleModels.classify(200, false))
        assertEquals(SyncError.FATAL, MantleModels.classify(404, false))
    }

    @Test
    fun backoffAuthRateLimitAndExp() {
        assertEquals(-1L, MantleModels.backoffMs(0, SyncError.AUTH) { 0.5 })
        assertEquals(-1L, MantleModels.backoffMs(0, SyncError.FATAL) { 0.5 })
        assertEquals(15L * 60_000, MantleModels.backoffMs(3, SyncError.RATE_LIMIT) { 0.5 })

        val retry = MantleModels.backoffMs(0, SyncError.RETRYABLE) { 0.0 }
        assertTrue(retry in 30_000L..31_000L)

        val capped = MantleModels.backoffMs(10, SyncError.RETRYABLE) { 1.0 }
        assertTrue(capped <= 30L * 60_000L + 1000L)
    }

    @Test
    fun sanitizeIdAcceptsUuid() {
        val u = "123e4567-e89b-12d3-a456-426614174000"
        assertEquals(u, MantleModels.sanitizeId(u))
    }
}
