package com.xq.assist.engine

import android.content.Context
import com.xq.assist.capture.GameSource
import com.xq.assist.core.Pieces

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
     * 实时标注：不点「分」时也持续做轻量帧差，走子后把对应标注跟过去。
     *
     * 需要常驻抓屏（约 0.1 秒检查一次新帧），耗电更高，也更可能被游戏感知，
     * 所以默认关闭。
     */
    val liveLabels: Boolean = false,
    /**
     * 自动分析：实时跟踪到「轮到玩家走」时，直接用跟踪到的局面跑引擎，
     * 不再整盘识别；局面出错时玩家点「分」退回识别兜底。
     *
     * 依赖 [liveLabels]（没有持续跟踪就没有可靠的局面）。
     */
    val autoAnalyze: Boolean = true,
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

        fun movetimeLabel(ms: Long): String = when (ms) {
            600L -> "快 0.6s"
            2000L -> "深 2s"
            else -> "标准 1s"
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
    private const val KEY_GAME_SOURCE = "game_source"
    private const val KEY_ENGINE_KIND = "engine_kind"

    /** 已学习到的前台包名，键是 GameSource.key。 */
    fun loadLearnedPackage(context: Context, source: GameSource): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString("learned_pkg_${source.key}", null)
    }

    /** 记录一次实测到的游戏包名（同一来源只保留最近一次）。 */
    fun saveLearnedPackage(context: Context, source: GameSource, pkg: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString("learned_pkg_${source.key}", null) == pkg) return
        prefs.edit().putString("learned_pkg_${source.key}", pkg).apply()
    }

    /** 清掉学习结果（包名判断出错时用来复位）。 */
    fun clearLearnedPackages(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        for (source in GameSource.entries) edit.remove("learned_pkg_${source.key}")
        edit.apply()
    }

    fun load(context: Context): AnalysisSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val defaults = AnalysisSettings()
        val movetime = prefs.getLong(KEY_MOVETIME, defaults.movetimeMs)
        val threads = prefs.getInt(KEY_THREADS, defaults.threads)
        val hash = prefs.getInt(KEY_HASH, defaults.hashMb)
        val playerSide = prefs.getInt(KEY_PLAYER_SIDE, defaults.playerSide)
        val forcedSide = prefs.getInt(KEY_FORCED_SIDE, defaults.forcedSideToMove)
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
