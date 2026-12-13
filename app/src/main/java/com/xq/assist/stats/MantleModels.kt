package com.xq.assist.stats

import kotlin.math.pow
import kotlin.random.Random

/**
 * MantleDB 文档构造、有界裁剪、错误分类与退避。
 *
 * 这里刻意只用 Map/List/基本类型，不碰 org.json 与 Android：JSON 序列化由
 * MantleDbClient 用 `JSONObject(Map)` 完成，本文件可直接跑 JVM 单测。
 *
 * MantleDB 免费档：每命名空间 100 个 entry、单 entry 64KB、1 万请求/天。
 * 因此设备一 entry、日志每设备一个有界 entry（recent 数组整体覆盖），
 * 而不是每条日志一个 path。
 */
object MantleModels {
    const val BASE_URL = "https://mantledb.sh/v2"

    /** 单 entry 目标上限：免费档 64KB，留足余量。 */
    const val MAX_ENTRY_BYTES = 56_000

    /** UUID 只含 hex 与连字符；做一次 path 段校验，异常时退化为哈希。 */
    fun sanitizeId(uuid: String): String {
        val cleaned = uuid.trim().lowercase()
        if (cleaned.matches(Regex("[a-z0-9_-]{1,64}"))) return cleaned
        return "id" + cleaned.hashCode().toString(16).replace("-", "m")
    }

    fun incrementMap(field: String, by: Long): Map<String, Any?> =
        linkedMapOf("key" to field, "by" to by)

    fun deviceMap(d: DeviceInfo, s: LocalStats, now: Long): Map<String, Any?> = linkedMapOf(
        "deviceId" to d.deviceId,
        "manufacturer" to d.manufacturer,
        "model" to d.model,
        "androidRelease" to d.androidRelease,
        "sdkInt" to d.sdkInt,
        "abi" to d.abi,
        "screen" to "${d.screenW}x${d.screenH}",
        "density" to d.density,
        "appVersion" to "${d.versionName}(${d.versionCode})",
        "firstSeen" to d.firstSeen,
        "lastSeen" to now,
        "launchCount" to s.sessionCount,
        "analyzeCount" to s.analyzeCount,
        "manualCount" to s.manualCount,
        "autoCount" to s.autoCount,
        "opponentCount" to s.opponentCount,
        "activeMs" to s.totalActiveMs,
        "lastLogTs" to s.lastLogTs,
    )

    /** 云端日志摘要：不含 issues 全文与逐格明细，控制单条体积。 */
    fun logSummary(r: ChessLogRow): Map<String, Any?> = linkedMapOf(
        "ts" to r.ts,
        "mode" to r.mode,
        "game" to r.gameSource,
        "engine" to r.engineKind,
        "fen" to r.fen,
        "move" to r.bestMove,
        "notation" to r.notation,
        "score" to r.scoreCp,
        "mate" to r.mateIn,
        "depth" to r.depth,
        "nodes" to r.nodes,
        "ms" to r.elapsedMs,
        "side" to r.sideToMove,
        "pov" to r.perspective,
        "flip" to r.flipped,
        "pieces" to r.pieceCount,
        "issues" to r.issuesCount,
        "conf" to r.confidence,
    )

    /** logs/<deviceId> entry 的整体内容；recent 为最近一批（覆盖式 merge）。 */
    fun logsPatchMap(rows: List<ChessLogRow>, now: Long): Map<String, Any?> =
        linkedMapOf(
            "updatedAt" to now,
            "recent" to rows.map { logSummary(it) },
        )

    /** 粗略估算一条摘要序列化后的 UTF-8 字节（含字段名/结构开销）。 */
    fun estimateRowBytes(r: ChessLogRow): Int {
        var n = 140
        listOfNotNull(
            r.fen, r.bestMove, r.notation, r.gameSource, r.engineKind,
            r.mode, r.issuesText,
        ).forEach { n += it.toByteArray(Charsets.UTF_8).size + 10 }
        return n
    }

    /**
     * 从最旧开始丢弃，直到整批估算不超过 [maxBytes]；返回保留的较新行。
     * 输入按 id 升序（旧→新）。正常摘要远小于上限，不会触发丢弃。
     */
    fun fitRows(rows: List<ChessLogRow>, maxBytes: Int = MAX_ENTRY_BYTES): List<ChessLogRow> {
        if (rows.isEmpty()) return emptyList()
        var kept = rows.sortedBy { it.id }
        while (kept.isNotEmpty()) {
            val total = kept.sumOf { estimateRowBytes(it) } + 64
            if (total <= maxBytes) break
            kept = kept.drop(1)
        }
        return kept
    }

    fun classify(httpCode: Int?, ioFailure: Boolean): SyncError = when {
        httpCode == 401 || httpCode == 403 -> SyncError.AUTH
        httpCode == 429 -> SyncError.RATE_LIMIT
        httpCode == 413 -> SyncError.TOO_LARGE
        httpCode != null && httpCode in 500..599 -> SyncError.RETRYABLE
        ioFailure -> SyncError.RETRYABLE
        httpCode != null && httpCode in 200..299 -> SyncError.OK
        httpCode != null && httpCode in 400..499 -> SyncError.FATAL
        else -> SyncError.RETRYABLE
    }

    /**
     * 自动重试等待毫秒；-1 表示不应自动重试（AUTH/FATAL）。
     * RATE_LIMIT 固定长退避；其余可重试错误指数退避并加上限与抖动。
     */
    fun backoffMs(
        attempt: Int,
        error: SyncError?,
        random: () -> Double = { Random.nextDouble() },
    ): Long = when (error) {
        SyncError.AUTH, SyncError.FATAL -> -1L
        SyncError.RATE_LIMIT -> 15L * 60_000L
        SyncError.TOO_LARGE -> 0L
        else -> {
            val exp = 30_000.0 * 2.0.pow(attempt.coerceAtMost(6).toDouble())
            val capped = minOf(exp.toLong(), 30L * 60_000L)
            capped + (random().coerceIn(0.0, 1.0) * 1000).toLong()
        }
    }
}

/**
 * 由事件/会话行聚合本机统计。抽成纯函数以便 JVM 单测；
 * StatsDbHelper.localStats() 查出轻量行后调用同一实现。
 */
object StatsAggregator {
    fun aggregate(
        events: List<EventRow>,
        sessions: List<SessionRow>,
        pendingLogs: Int,
        lastLogTs: Long,
    ): LocalStats {
        var analyze = 0
        var manual = 0
        var auto = 0
        var opponent = 0
        var lastEvent = 0L
        for (e in events) {
            if (e.ts > lastEvent) lastEvent = e.ts
            when (e.type) {
                "manual_analysis" -> { analyze++; manual++ }
                "auto_analysis" -> { analyze++; auto++ }
                "opponent_analysis" -> { analyze++; opponent++ }
            }
        }

        var activeMs = 0L
        for (s in sessions) {
            activeMs += s.durationMs ?: (s.endTs?.let { it - s.startTs } ?: 0L)
        }

        return LocalStats(
            analyzeCount = analyze,
            manualCount = manual,
            autoCount = auto,
            opponentCount = opponent,
            sessionCount = sessions.size,
            totalActiveMs = activeMs,
            pendingLogs = pendingLogs,
            lastEventTs = lastEvent,
            lastLogTs = lastLogTs,
        )
    }
}
