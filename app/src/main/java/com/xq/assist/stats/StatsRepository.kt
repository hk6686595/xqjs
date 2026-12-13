package com.xq.assist.stats

import android.content.Context
import android.os.Build
import java.util.concurrent.Executors

/**
 * 采集入口：OverlayService / UI 只调这里的 record* 方法。
 *
 * 全部投递到单线程 daemon executor 异步写库并整体 runCatching，
 * 调用方在主线程或引擎线程都安全，异常绝不外溢到识别/引擎/悬浮层主流程。
 * 会话 start/end 用同一单线程 FIFO 保证 end 任务能拿到 start 任务写入的 id。
 */
object StatsRepository {

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xq-stats-db").apply { isDaemon = true }
    }

    private val sessionLock = Any()

    @Volatile
    private var sessionStartTs: Long? = null

    @Volatile
    private var currentSessionId: Long? = null

    fun recordDeviceInfo(context: Context) {
        val app = context.applicationContext
        io.execute {
            runCatching {
                val id = StatsStore.deviceId(app)
                val now = System.currentTimeMillis()
                val info = buildDeviceInfo(app, id, now)
                val db = StatsDbHelper(app)
                try {
                    db.upsertDevice(info)
                } finally {
                    db.close()
                }
            }
        }
    }

    /**
     * 记录一次分析的使用计数。只写轻量事件（模式/游戏/引擎/耗时），
     * 不保存 FEN、着法、评分、局面等棋谱明细——象棋日志采集已按隐私精简移除。
     */
    fun recordAnalysis(
        context: Context,
        mode: String,
        gameSource: String,
        engineKind: String,
        side: Int,
        elapsedMs: Long,
        ts: Long = System.currentTimeMillis(),
    ) {
        val app = context.applicationContext
        io.execute {
            runCatching {
                val type = when (mode) {
                    "opponent" -> "opponent_analysis"
                    "auto" -> "auto_analysis"
                    else -> "manual_analysis"
                }
                val db = StatsDbHelper(app)
                try {
                    db.insertEvent(type, ts, gameSource, engineKind, side, mode, elapsedMs, null)
                } finally {
                    db.close()
                }
                SyncManager.maybeThrottledSync(app)
            }
        }
    }

    fun recordSessionStart(context: Context, source: String = "overlay") {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        synchronized(sessionLock) {
            // 重复 ACTION_SHOW 且悬浮层已存在时不重复开会话。
            if (sessionStartTs != null) return
            sessionStartTs = now
        }
        io.execute {
            runCatching {
                val db = StatsDbHelper(app)
                val id = try {
                    db.startSession(now, source, null)
                } finally {
                    db.close()
                }
                synchronized(sessionLock) { currentSessionId = id }
            }
        }
    }

    fun recordSessionEnd(context: Context, reason: String = "destroy") {
        val app = context.applicationContext
        val endTs = System.currentTimeMillis()
        val start: Long?
        synchronized(sessionLock) {
            start = sessionStartTs
            sessionStartTs = null
        }
        if (start == null) return

        io.execute {
            runCatching {
                // 在 io 线程读 id：FIFO 保证 start 任务已先执行并写入 currentSessionId。
                val id = synchronized(sessionLock) { currentSessionId }
                val duration = (endTs - start).coerceAtLeast(0L)
                val db = StatsDbHelper(app)
                try {
                    db.endSession(id, endTs, duration, reason)
                } finally {
                    db.close()
                }
                synchronized(sessionLock) { currentSessionId = null }
            }
        }
    }

    fun buildDeviceInfo(app: Context, id: String, now: Long): DeviceInfo {
        val dm = app.resources.displayMetrics
        val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
        // longVersionCode 为 API 28+，minSdk 29，可直接用。
        val versionCode = pkg.longVersionCode.toInt()
        return DeviceInfo(
            deviceId = id,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty(),
            screenW = dm.widthPixels,
            screenH = dm.heightPixels,
            density = dm.density,
            versionCode = versionCode,
            versionName = pkg.versionName.orEmpty(),
            firstSeen = now,
            lastSeen = now,
        )
    }
}
