package com.xq.assist.stats

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 定时 + 手动云端同步。
 *
 * - OverlayService 悬浮层开启时 [start] 一个进程级 daemon 定时线程（每 30 分钟）；
 * - 设置页「立即同步」/ 分析后节流走 [syncNow] / [maybeThrottledSync]；
 * - 仅在用户同意、开关打开且命名空间/密钥配置齐全时联网；
 * - 设备档案幂等覆盖、日志按 uploaded 批量补发、installs 仅首次计数。
 *
 * 失败只写 lastSyncError 并等下一轮，不打断识别/引擎；AUTH 不反复重试。
 */
object SyncManager {
    private const val PERIOD_MIN = 30L
    private const val THROTTLE_MS = 15L * 60_000L

    private val io: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "xq-stats-sync").apply { isDaemon = true }
        }

    @Volatile
    private var started = false

    @Volatile
    private var lastThrottledSync = 0L

    fun start(context: Context) {
        val app = context.applicationContext
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            io.scheduleAtFixedRate(
                { runCatching { syncOnce(app) } },
                PERIOD_MIN,
                PERIOD_MIN,
                TimeUnit.MINUTES,
            )
        }
    }

    fun syncNow(context: Context) {
        val app = context.applicationContext
        io.execute { runCatching { syncOnce(app) } }
    }

    /** 分析事件后的轻量节流触发：开关关或间隔不足时不提交任务。 */
    fun maybeThrottledSync(context: Context) {
        val app = context.applicationContext
        if (!StatsStore.isCloudEnabled(app)) return
        val now = System.currentTimeMillis()
        if (now - lastThrottledSync < THROTTLE_MS) return
        lastThrottledSync = now
        io.execute { runCatching { if (isReady(app)) syncOnce(app) } }
    }

    private fun isReady(app: Context): Boolean {
        if (!StatsStore.isCloudEnabled(app) || !StatsStore.hasConsent(app)) return false
        return StatsStore.effectiveNamespace(app).isNotBlank() &&
            StatsStore.effectiveKey(app).isNotBlank()
    }

    private fun syncOnce(app: Context) {
        if (!StatsStore.isCloudEnabled(app) || !StatsStore.hasConsent(app)) return

        val ns = StatsStore.effectiveNamespace(app)
        val key = StatsStore.effectiveKey(app)
        if (ns.isBlank() || key.isBlank()) {
            StatsStore.setLastError(
                app,
                "已开启云端上报，但未配置 MantleDB 命名空间/密钥（仅本机记录）",
            )
            return
        }

        val deviceId = StatsStore.deviceId(app)
        val now = System.currentTimeMillis()
        val db = StatsDbHelper(app)
        try {
            val device = db.getDevice() ?: run {
                val info = StatsRepository.buildDeviceInfo(app, deviceId, now)
                db.upsertDevice(info)
                info
            }
            val stats = db.localStats()
            val idSeg = MantleModels.sanitizeId(deviceId)

            // 1) 设备档案 + 累计统计（覆盖式，幂等可重试）。
            val dev = MantleDbClient.writeEntry(
                ns,
                "devices/$idSeg",
                MantleModels.deviceMap(device, stats, now),
                key,
            )
            if (dev is MantleResult.Failure) {
                handleFailure(app, dev, "设备档案")
                return
            }

            // 2) 未上传的象棋日志摘要（有界 recent 数组覆盖 logs/<id>）。
            if (StatsStore.isUploadLogs(app)) {
                val pending = db.pendingLogs(50)
                if (pending.isNotEmpty()) {
                    val fit = MantleModels.fitRows(pending)
                    if (fit.isNotEmpty()) {
                        val res = MantleDbClient.writeEntry(
                            ns,
                            "logs/$idSeg",
                            MantleModels.logsPatchMap(fit, now),
                            key,
                        )
                        when (res) {
                            is MantleResult.Ok -> db.markLogsUploaded(fit.map { it.id })
                            is MantleResult.Failure -> {
                                handleFailure(app, res, "日志")
                                return
                            }
                        }
                    }
                }
            }

            // 3) 装机计数：仅首次成功同步上报（increment 不去重，已知局限）。
            if (!StatsStore.installReported(app)) {
                val inc = MantleDbClient.increment(
                    ns,
                    "stats",
                    MantleModels.incrementMap("installs", 1L),
                    key,
                )
                if (inc is MantleResult.Ok) StatsStore.setInstallReported(app, true)
            }

            StatsStore.setLastSyncOk(app, now)
            StatsStore.setLastError(app, null)
        } catch (t: Throwable) {
            StatsStore.setLastError(app, t.message ?: t.javaClass.simpleName)
        } finally {
            db.close()
        }
    }

    private fun handleFailure(app: Context, f: MantleResult.Failure, what: String) {
        val detail = when (f.error) {
            SyncError.AUTH -> "密钥无效（401/403），请核对命名空间与 X-Mantle-Key"
            SyncError.RATE_LIMIT -> "MantleDB 限流（429），稍后自动重试"
            SyncError.TOO_LARGE -> "日志批次过大（413），将裁剪后重试"
            SyncError.NOT_CONFIGURED, SyncError.DISABLED -> f.message ?: "未就绪"
            else -> "网络或服务错误${f.code?.let { "（$it）" } ?: ""}：${f.message ?: "将在下一轮重试"}"
        }
        StatsStore.setLastError(app, "$what：$detail")
    }
}
