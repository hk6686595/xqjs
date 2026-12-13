package com.xq.assist.stats

/**
 * 一次分析的采集记录。
 *
 * 全部用基本类型，stats 层不依赖识别/引擎的数据类，由 OverlayService 映射后传入，
 * 这样存储与同步逻辑可以脱离 Android 识别核心单独测试。
 */
data class AnalysisRecord(
    val ts: Long,
    /** manual / auto / opponent。 */
    val mode: String,
    val gameSource: String,
    val engineKind: String,
    val fen: String?,
    /** ICCS 着法串（如 h2e2）。 */
    val bestMove: String?,
    /** 中文记谱（如 炮二平五）。 */
    val notation: String?,
    val scoreCp: Int?,
    val mateIn: Int?,
    val depth: Int?,
    val nodes: Long?,
    val elapsedMs: Long,
    val sideToMove: Int,
    val perspective: Int,
    val flipped: Boolean,
    val pieceCount: Int,
    val issuesCount: Int,
    val issuesText: String?,
    val confidence: Float?,
)

data class DeviceInfo(
    val deviceId: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val abi: String,
    val screenW: Int,
    val screenH: Int,
    val density: Float,
    val versionCode: Int,
    val versionName: String,
    val firstSeen: Long,
    val lastSeen: Long,
)

data class ChessLogRow(
    val id: Long,
    val ts: Long,
    val mode: String,
    val gameSource: String,
    val engineKind: String,
    val fen: String?,
    val bestMove: String?,
    val notation: String?,
    val scoreCp: Int?,
    val mateIn: Int?,
    val depth: Int?,
    val nodes: Long?,
    val elapsedMs: Long,
    val sideToMove: Int,
    val perspective: Int,
    val flipped: Boolean,
    val pieceCount: Int,
    val issuesCount: Int,
    val issuesText: String?,
    val confidence: Float?,
    val uploaded: Boolean,
)

data class EventRow(
    val id: Long,
    val ts: Long,
    val type: String,
    val gameSource: String?,
    val engineKind: String?,
    val side: Int,
    val mode: String?,
    val durationMs: Long,
    val detailJson: String?,
)

data class SessionRow(
    val id: Long,
    val startTs: Long,
    val endTs: Long?,
    val durationMs: Long?,
    val source: String?,
    val gameSource: String?,
    val endReason: String?,
)

data class LocalStats(
    val analyzeCount: Int = 0,
    val manualCount: Int = 0,
    val autoCount: Int = 0,
    val opponentCount: Int = 0,
    val sessionCount: Int = 0,
    val totalActiveMs: Long = 0L,
    val pendingLogs: Int = 0,
    val lastEventTs: Long = 0L,
    val lastLogTs: Long = 0L,
)

/** 一次云端请求的归类结果；NOT_CONFIGURED/DISABLED 是本地状态而非网络错误。 */
enum class SyncError {
    OK,
    AUTH,
    RATE_LIMIT,
    TOO_LARGE,
    RETRYABLE,
    FATAL,
    NOT_CONFIGURED,
    DISABLED,
}
