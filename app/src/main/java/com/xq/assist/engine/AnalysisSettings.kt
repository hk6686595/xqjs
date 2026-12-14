package com.xq.assist.engine

import android.content.Context
import com.xq.assist.capture.GameSource
import com.xq.assist.core.Pieces

/**
 * 实时跟随方式。
 *
 * - [HIGHLIGHT]：像素增量 + 游戏最后一步高亮，100ms 级，省电；
 * - [RECOGNITION]：固定间隔整盘重认，变化/轮走都从识别结果来，稳定但更重。
 */
enum class TrackingMode(val key: String, val label: String) {
    HIGHLIGHT("highlight", "高亮跟随"),
    RECOGNITION("recognition", "实时识别"),
    ;

    companion object {
        fun fromKey(key: String?): TrackingMode =
            entries.firstOrNull { it.key == key } ?: HIGHLIGHT
    }
}

/**
 * 分析相关设置（持久化到与定标相同的 SharedPreferences）。
 *
 * 只放用户可以在主界面/悬浮层切换的少量选项，避免设置页膨胀。
 */
data class AnalysisSettings(
    val movetimeMs: Long = 1000L,
    /** 0 = 自动（按 CPU 核心数，1..4）。 */
    val threads: Int = 0,
    val hashMb: Int = 64,
    /** 我执：Pieces.RED / Pieces.BLACK / SIDE_AUTO。 */
    val playerSide: Int = SIDE_AUTO,
    /** 强制轮走方：Pieces.RED / Pieces.BLACK / SIDE_AUTO。 */
    val forcedSideToMove: Int = SIDE_AUTO,
    /** 是否保存整屏诊断 PNG（默认关闭，避免每次分析都写盘）。 */
    val saveDiagnosticFrame: Boolean = false,
    /** 是否在棋子右下角显示「棋名 + 置信度」。 */
    val showCellLabels: Boolean = true,
    /**
     * 实时标注：画面一变就用像素探针 + 整盘吻合度跟踪走子，走子后标注自动跟随。
     *
     * 需要常驻抓屏，耗电与发热都更高，游戏也更容易感知到持续录屏；
     * 默认关，由用户显式打开。
     */
    val liveLabels: Boolean = false,
    /**
     * 自动分析：实时跟随判定出「轮到我方」时，直接用跟踪到的局面求一手，
     * 不用再点「分」。高亮跟随依赖 [liveLabels]，实时识别模式独立生效。
     */
    val autoAnalyze: Boolean = false,
    /**
     * 对方回合也分析：轮到对方走时用引擎算对方最佳着法，提示显示为橙色。
     */
    val opponentHints: Boolean = false,
    /** AI 信息卡相对默认右上角位置的拖动偏移（像素）。 */
    val infoPanelX: Float = 0f,
    val infoPanelY: Float = 0f,
    /** 实时跟随方式。 */
    val trackingMode: TrackingMode = TrackingMode.HIGHLIGHT,
    /** 实时识别模式的识别间隔（毫秒）。 */
    val recognitionIntervalMs: Long = 1000L,
    /** 当前识别的游戏；决定加载哪一套棋子模板。 */
    val gameSource: GameSource = GameSource.TIAN_TIAN,
    /** 使用哪个引擎做分析。 */
    val engineKind: EngineKind = EngineKind.PIKAFISH,
) {
    fun effectiveThreads(): Int =
        if (threads > 0) threads.coerceIn(1, 8)
        else Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

    companion object {
        const val SIDE_AUTO = -1

        val MOVETIMES = longArrayOf(600L, 1000L, 2000L)
        val THREAD_OPTIONS = intArrayOf(0, 2, 4)
        val HASH_OPTIONS = intArrayOf(32, 64, 128)
        val RECOGNITION_INTERVALS = longArrayOf(800L, 1000L, 1500L)

        fun movetimeLabel(ms: Long): String = when (ms) {
            600L -> "快 0.6s"
            2000L -> "深 2s"
            else -> "标准 1s"
        }

        fun recognitionIntervalLabel(ms: Long): String = when (ms) {
            800L -> "0.8s"
            1500L -> "1.5s"
            else -> "1s"
        }

        fun threadsLabel(threads: Int): String =
            if (threads <= 0) "线程自动" else "线程 $threads"

        fun hashLabel(mb: Int): String = "Hash $mb"

        fun sideLabel(side: Int, autoLabel: String = "自动"): String = when (side) {
            Pieces.RED -> "红"
            Pieces.BLACK -> "黑"
            else -> autoLabel
        }

        fun nextMovetime(current: Long): Long {
            val values = MOVETIMES
            val index = values.indexOfFirst { it == current }
            return values[if (index < 0) 0 else (index + 1) % values.size]
        }

        fun nextThreads(current: Int): Int {
            val values = THREAD_OPTIONS
            val index = values.indexOfFirst { it == current }
            return values[if (index < 0) 0 else (index + 1) % values.size]
        }

        fun nextHash(current: Int): Int {
            val values = HASH_OPTIONS
            val index = values.indexOfFirst { it == current }
            return values[if (index < 0) 0 else (index + 1) % values.size]
        }

        fun cycleSide(current: Int): Int = when (current) {
            SIDE_AUTO -> Pieces.RED
            Pieces.RED -> Pieces.BLACK
            else -> SIDE_AUTO
        }
    }
}

object SettingsStore {

    private const val PREFS = "xq_assist"
    private const val KEY_MOVETIME = "analysis_movetime"
    private const val KEY_THREADS = "analysis_threads"
    private const val KEY_HASH = "analysis_hash"
    private const val KEY_PLAYER_SIDE = "player_side"
    private const val KEY_FORCED_SIDE = "forced_side_to_move"
    private const val KEY_DIAG_PNG = "save_diagnostic_png"
    private const val KEY_CELL_LABELS = "show_cell_labels"
    private const val KEY_LIVE_LABELS = "live_labels"
    private const val KEY_AUTO_ANALYZE = "auto_analyze"
    private const val KEY_OPPONENT_HINTS = "opponent_hints"
    private const val KEY_INFO_PANEL_X = "info_panel_x"
    private const val KEY_INFO_PANEL_Y = "info_panel_y"
    private const val KEY_TRACKING_MODE = "tracking_mode"
    private const val KEY_RECOGNITION_INTERVAL = "recognition_interval"
    private const val KEY_GAME_SOURCE = "game_source"
    private const val KEY_ENGINE_KIND = "engine_kind"

    fun load(context: Context): AnalysisSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaults = AnalysisSettings()
        val movetime = prefs.getLong(KEY_MOVETIME, defaults.movetimeMs)
        val threads = prefs.getInt(KEY_THREADS, defaults.threads)
        val hash = prefs.getInt(KEY_HASH, defaults.hashMb)
        val playerSide = prefs.getInt(KEY_PLAYER_SIDE, defaults.playerSide)
        val forcedSide = prefs.getInt(KEY_FORCED_SIDE, defaults.forcedSideToMove)
        val recognition = prefs.getLong(
            KEY_RECOGNITION_INTERVAL,
            defaults.recognitionIntervalMs,
        )
        return AnalysisSettings(
            movetimeMs = if (movetime in AnalysisSettings.MOVETIMES) {
                movetime
            } else {
                defaults.movetimeMs
            },
            threads = if (threads in AnalysisSettings.THREAD_OPTIONS) {
                threads
            } else {
                defaults.threads
            },
            hashMb = if (hash in AnalysisSettings.HASH_OPTIONS) {
                hash
            } else {
                defaults.hashMb
            },
            playerSide = validSide(playerSide, defaults.playerSide),
            forcedSideToMove = validSide(forcedSide, defaults.forcedSideToMove),
            saveDiagnosticFrame = prefs.getBoolean(KEY_DIAG_PNG, defaults.saveDiagnosticFrame),
            showCellLabels = prefs.getBoolean(KEY_CELL_LABELS, defaults.showCellLabels),
            liveLabels = prefs.getBoolean(KEY_LIVE_LABELS, defaults.liveLabels),
            autoAnalyze = prefs.getBoolean(KEY_AUTO_ANALYZE, defaults.autoAnalyze),
            opponentHints = prefs.getBoolean(KEY_OPPONENT_HINTS, defaults.opponentHints),
            infoPanelX = prefs.getFloat(KEY_INFO_PANEL_X, defaults.infoPanelX),
            infoPanelY = prefs.getFloat(KEY_INFO_PANEL_Y, defaults.infoPanelY),
            trackingMode = TrackingMode.fromKey(
                prefs.getString(KEY_TRACKING_MODE, defaults.trackingMode.key),
            ),
            recognitionIntervalMs = if (recognition in AnalysisSettings.RECOGNITION_INTERVALS) {
                recognition
            } else {
                defaults.recognitionIntervalMs
            },
            gameSource = GameSource.fromKey(
                prefs.getString(KEY_GAME_SOURCE, defaults.gameSource.key),
            ),
            engineKind = EngineKind.fromKey(
                prefs.getString(KEY_ENGINE_KIND, defaults.engineKind.key),
            ),
        )
    }

    fun save(context: Context, settings: AnalysisSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_MOVETIME, settings.movetimeMs)
            .putInt(KEY_THREADS, settings.threads)
            .putInt(KEY_HASH, settings.hashMb)
            .putInt(KEY_PLAYER_SIDE, settings.playerSide)
            .putInt(KEY_FORCED_SIDE, settings.forcedSideToMove)
            .putBoolean(KEY_DIAG_PNG, settings.saveDiagnosticFrame)
            .putBoolean(KEY_CELL_LABELS, settings.showCellLabels)
            .putBoolean(KEY_LIVE_LABELS, settings.liveLabels)
            .putBoolean(KEY_AUTO_ANALYZE, settings.autoAnalyze)
            .putBoolean(KEY_OPPONENT_HINTS, settings.opponentHints)
            .putFloat(KEY_INFO_PANEL_X, settings.infoPanelX)
            .putFloat(KEY_INFO_PANEL_Y, settings.infoPanelY)
            .putString(KEY_TRACKING_MODE, settings.trackingMode.key)
            .putLong(KEY_RECOGNITION_INTERVAL, settings.recognitionIntervalMs)
            .putString(KEY_GAME_SOURCE, settings.gameSource.key)
            .putString(KEY_ENGINE_KIND, settings.engineKind.key)
            .apply()
    }

    private fun validSide(value: Int, fallback: Int): Int =
        if (value == AnalysisSettings.SIDE_AUTO ||
            value == Pieces.RED ||
            value == Pieces.BLACK
        ) {
            value
        } else {
            fallback
        }
}
