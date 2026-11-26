package com.xq.assist.overlay

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import android.util.Log

/**
 * 判断「目标游戏是否在前台」，用于自动收起/恢复悬浮层。
 *
 * 数据来源是 `UsageStatsManager`，它需要用户在系统设置里手动打开
 * 「使用情况访问」（详见 AndroidManifest 里的 PACKAGE_USAGE_STATS 声明）。
 */
object ForegroundWatch {

    private const val TAG = "XqForeground"

    /**
     * 回溯窗口。
     *
     * 取 60s 而不是几秒：`queryEvents` 只返回窗口内**发生过切换**的事件，
     * 如果用户一直停在同一个应用上，窗口越短越查不到东西。60s 仍足够新，
     * 又能在「一直没切换」时保住最近一次切前台应用。
     */
    private const val LOOKBACK_MS = 60_000L

    /**
     * 是否已获得「使用情况访问」授权。
     *
     * 用 AppOps 查实际授予状态。**不要**用「最近有没有事件」来判断：
     * 用户若一分钟内没切换过应用，`queryEvents` 会是空的，那是正常现象，
     * 不能据此说「没授权」（早期版本就是这么误判的）。
     */
    fun hasUsageAccess(context: Context): Boolean {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        return try {
            val mode = if (android.os.Build.VERSION.SDK_INT >= 29) {
                ops.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                )
            } else {
                @Suppress("DEPRECATION")
                ops.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName,
                )
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            Log.w(TAG, "checkOp failed", t)
            false
        }
    }

    /**
     * 当前前台应用的包名；拿不到任何信息时返回 null。
     *
     * 返回 null 与「前台是别的应用」必须区分：前者要回退成「保持现状」，
     * 后者才能真的收起悬浮层。
     */
    fun foregroundPackage(context: Context): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val events = try {
            usm.queryEvents(now - LOOKBACK_MS, now)
        } catch (t: Throwable) {
            Log.w(TAG, "queryEvents failed", t)
            return null
        } ?: return null

        var lastPackage: String? = null
        var lastTime = 0L
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val resumed = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            if (resumed && event.timeStamp >= lastTime) {
                lastTime = event.timeStamp
                lastPackage = event.packageName
            }
        }
        if (lastPackage != null) return lastPackage

        // 60s 内一次切换都没有（用户一直停在同一个应用上）：改用「最近使用
        // 过的应用」兜底。queryUsageStats 会返回各包的最后使用时间。
        return try {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - LOOKBACK_MS * 60, now)
                ?.maxByOrNull { it.lastTimeUsed }
                ?.packageName
        } catch (t: Throwable) {
            Log.w(TAG, "queryUsageStats failed", t)
            null
        }
    }

    /** 本应用是否在前台（用户正看着设置界面）。 */
    fun isSelfForeground(context: Context): Boolean =
        foregroundPackage(context) == context.packageName

    /**
     * 目标游戏是否在前台；无法判断时返回 null。
     *
     * [gamePackages] 用前缀匹配，这样 `cn.jj.chess` 能同时命中
     * `cn.jj.chess.nearme.gamecenter` 这类渠道包。
     */
    fun isGameForeground(context: Context, gamePackages: List<String>): Boolean? {
        if (gamePackages.isEmpty()) return null
        val pkg = foregroundPackage(context) ?: return null
        return gamePackages.any { pkg == it || pkg.startsWith("$it.") }
    }
}
