package com.xq.assist.stats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MantleModelsTest {

    @Test
    fun deviceMapContainsCounts() {
        val d = DeviceInfo(
            "id1", "maker", "Model", "14", 34, "arm64-v8a",
            1080, 2400, 2.625f, 67, "0.12.0", 1L, 2L,
        )
        val s = LocalStats(
            analyzeCount = 5, manualCount = 4, autoCount = 1, opponentCount = 0,
            sessionCount = 2, totalActiveMs = 60_000L, lastLogTs = 9L,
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
    fun incrementMapShape() {
        val m = MantleModels.incrementMap("installs", 1L)
        assertEquals("installs", m["key"])
        assertEquals(1L, m["by"])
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
