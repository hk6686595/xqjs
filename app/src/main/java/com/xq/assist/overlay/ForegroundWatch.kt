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
 * 数据来源是 `UsageStatsManager`，需要用户在系统设置里手动打开
 * 「使用情况访问」（详见 AndroidManifest 里的 PACKAGE_USAGE_STATS 声明）。
 */
object ForegroundWatch {

    private const val TAG = "XqForeground"

    /**
     * 回溯窗口。
     *
     * 取 5 分钟：`queryEvents` 只返回窗口内**发生过切换**的事件，窗口太短时
     * 用户一直停在同一个应用上就查不到东西。5 分钟够覆盖「切出去回个微信
     * 再切回来」，又不至于把很久以前的记录当成当前状态。
     */
    private const val LOOKBACK_MS = 5 * 60_000L

    /**
     * 是否已获得「使用情况访问」授权。
     *
     * 用 AppOps 查实际授予状态。**不要**用「最近有没有事件」判断：用户若
     * 几分钟没切换过应用，`queryEvents` 本来就是空的，那是正常现象。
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
     * **必须按「resumed 之后有没有 paused」判断，不能只取最后一个 resumed。**
     * 早期实现取「最后一条 resumed 事件」，但 resumed 也会由对话框、权限弹窗、
     * 其他应用的 Activity 触发，而且它不反映「该 Activity 后来又暂停了」。
     * 拿到的可能是个早已退出的包名——表现正是「切出游戏能收起（读到了别的
     * 应用），切回游戏却读不到游戏，于是永远不恢复」。
     *
     * 这里为每个包分别记「最近一次 resumed」「最近一次 paused」，
     * 取 resumed 晚于 paused 的包里最新的那个。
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

        val resumedAt = HashMap<String, Long>()
        val pausedAt = HashMap<String, Long>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED,
                UsageEvents.Event.MOVE_TO_FOREGROUND,
                -> {
                    if (event.timeStamp > (resumedAt[pkg] ?: 0L)) resumedAt[pkg] = event.timeStamp
                }

                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED,
                UsageEvents.Event.MOVE_TO_BACKGROUND,
                -> {
                    if (event.timeStamp > (pausedAt[pkg] ?: 0L)) pausedAt[pkg] = event.timeStamp
                }
            }
        }

        // 仍活在前台的：最后一次 resumed 晚于最后一次 paused。
        val live = resumedAt.entries
            .filter { (pkg, resumed) -> resumed > (pausedAt[pkg] ?: 0L) }
            .maxByOrNull { it.value }
        if (live != null) return live.key

        // 都判不出时退回「最近使用过的应用」。
        return try {
            usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - LOOKBACK_MS, now)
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
