package com.xq.assist.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xq.assist.core.Pieces
import com.xq.assist.engine.AnalysisSettings
import com.xq.assist.engine.EngineHolder
import com.xq.assist.engine.SettingsStore
import com.xq.assist.engine.TrackingMode
import com.xq.assist.overlay.OverlayService
import com.xq.assist.stats.StatsDbHelper
import com.xq.assist.stats.StatsStore
import com.xq.assist.stats.SyncManager

/**
 * 分析参数与诊断。主界面只留常用入口，细节全在这里，
 * 每个选项用分段控件/开关表达当前值，而不是「点一下换一个文字」的按钮。
 */
class SettingsActivity : Activity() {

    private lateinit var movetime: Design.SegmentedControl
    private lateinit var threads: Design.SegmentedControl
    private lateinit var hash: Design.SegmentedControl
    private lateinit var playerSide: Design.SegmentedControl
    private lateinit var forcedSide: Design.SegmentedControl
    private lateinit var labelsSwitch: Design.SwitchRow
    private lateinit var liveSwitch: Design.SwitchRow
    private lateinit var autoSwitch: Design.SwitchRow
    private lateinit var diagnosticSwitch: Design.SwitchRow
    private lateinit var recognitionInterval: Design.SegmentedControl
    private lateinit var opponentSwitch: Design.SwitchRow
    private lateinit var note: TextView

    private lateinit var cloudSwitch: Design.SwitchRow
    private lateinit var cloudStatus: TextView
    private lateinit var cloudStats: TextView
    private lateinit var syncButton: TextView

    private var settings = AnalysisSettings()
    private var syncing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SettingsStore.load(this)
        setContentView(build())
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
        }
        root.addView(buildToolbar())

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@SettingsActivity, 16f), 0,
                Design.dp(this@SettingsActivity, 16f), Design.dp(this@SettingsActivity, 24f))
        }

        content.addView(Design.card(this).also { card ->
            card.addView(Design.label(this, "搜索强度"))
            movetime = Design.SegmentedControl(this)
            card.addView(option("思考时间", movetime))
            threads = Design.SegmentedControl(this)
            card.addView(option("线程", threads))
            hash = Design.SegmentedControl(this)
            card.addView(option("置换表 Hash", hash))
            note = Design.subtitle(this, "").apply {
                setPadding(Design.dp(this@SettingsActivity, 2f),
                    Design.dp(this@SettingsActivity, 10f), 0, 0)
                setTextColor(Palette.INK_FAINT)
            }
            card.addView(note)
        })

        content.addView(Design.card(this).also { card ->
            card.addView(Design.label(this, "对局视角"))
            playerSide = Design.SegmentedControl(this)
            card.addView(option("我执", playerSide))
            forcedSide = Design.SegmentedControl(this)
            card.addView(option("强制轮走方", forcedSide))
        })

        content.addView(Design.card(this).also { card ->
            card.addView(Design.label(this, "实时识别"))
            recognitionInterval = Design.SegmentedControl(this)
            card.addView(option("识别间隔", recognitionInterval))
            card.addView(Design.subtitle(this,
                "每约 1s 整盘重认一次；提示出现后暂停识别，落子后再重认").apply {
                setPadding(Design.dp(this@SettingsActivity, 2f),
                    Design.dp(this@SettingsActivity, 8f), 0, 0)
                setTextColor(Palette.INK_FAINT)
            })
            opponentSwitch = Design.SwitchRow(this)
            card.addView(opponentSwitch)
        })

        content.addView(Design.card(this).also { card ->
            card.addView(Design.label(this, "显示与诊断"))
            labelsSwitch = Design.SwitchRow(this)
            card.addView(labelsSwitch)
            liveSwitch = Design.SwitchRow(this)
            card.addView(liveSwitch)
            autoSwitch = Design.SwitchRow(this)
            card.addView(autoSwitch)
            diagnosticSwitch = Design.SwitchRow(this)
            card.addView(diagnosticSwitch)
        })

        content.addView(buildCloudCard())

        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(content)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        Design.padForSystemBars(root)
        return root
    }

    private fun buildCloudCard(): View {
        val card = Design.card(this)
        card.addView(Design.label(this, "云端统计与同步"))

        cloudSwitch = Design.SwitchRow(this)
        card.addView(cloudSwitch)

        cloudStatus = Design.subtitle(this, "").apply {
            setPadding(Design.dp(this@SettingsActivity, 2f),
                Design.dp(this@SettingsActivity, 8f), 0, 0)
            setTextColor(Palette.INK_SOFT)
        }
        card.addView(cloudStatus)

        cloudStats = Design.subtitle(this, "").apply {
            setPadding(Design.dp(this@SettingsActivity, 2f),
                Design.dp(this@SettingsActivity, 6f), 0, 0)
            setTextColor(Palette.INK_FAINT)
        }
        card.addView(cloudStats)

        syncButton = Design.button(this, "立即同步", primary = false).apply {
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = Design.dp(this@SettingsActivity, 12f)
            layoutParams = lp
            setOnClickListener {
                if (!isEnabled) return@setOnClickListener
                SyncManager.syncNow(applicationContext)
                text = "同步中…"
                postDelayed({ loadCloudStats() }, 3000L)
            }
        }
        card.addView(syncButton)
        return card
    }

    private fun buildToolbar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@SettingsActivity, 8f),
                Design.dp(this@SettingsActivity, 8f),
                Design.dp(this@SettingsActivity, 16f),
                Design.dp(this@SettingsActivity, 4f))
        }
        bar.addView(Design.chip(this, "‹ 返回").apply {
            setOnClickListener { finish() }
        })
        bar.addView(Design.title(this, "分析参数", 18f).apply {
            setPadding(Design.dp(this@SettingsActivity, 12f), 0, 0, 0)
        })
        return bar
    }

    /** 「标题 + 分段控件」的固定排版，省得每处都写一遍内边距。 */
    private fun option(title: String, control: View): View {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Design.dp(this@SettingsActivity, 12f), 0, 0)
        }
        block.addView(Design.title(this, title, 14f).apply {
            setPadding(Design.dp(this@SettingsActivity, 2f), 0, 0,
                Design.dp(this@SettingsActivity, 7f))
        })
        block.addView(control, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        return block
    }

    private fun render() {
        settings = SettingsStore.load(this)

        movetime.submit(
            AnalysisSettings.MOVETIMES.map { AnalysisSettings.movetimeLabel(it) },
            AnalysisSettings.MOVETIMES.indexOf(settings.movetimeMs).coerceAtLeast(0),
        ) { index ->
            persist { it.copy(movetimeMs = AnalysisSettings.MOVETIMES[index]) }
        }

        threads.submit(
            AnalysisSettings.THREAD_OPTIONS.map { AnalysisSettings.threadsLabel(it) },
            AnalysisSettings.THREAD_OPTIONS.indexOf(settings.threads).coerceAtLeast(0),
        ) { index ->
            persist { it.copy(threads = AnalysisSettings.THREAD_OPTIONS[index]) }
        }

        hash.submit(
            AnalysisSettings.HASH_OPTIONS.map { "${it}MB" },
            AnalysisSettings.HASH_OPTIONS.indexOf(settings.hashMb).coerceAtLeast(0),
        ) { index ->
            persist { it.copy(hashMb = AnalysisSettings.HASH_OPTIONS[index]) }
        }

        note.text = "当前：${settings.movetimeMs}ms · " +
            "${settings.effectiveThreads()} 线程 · ${settings.hashMb}MB" +
            if (EngineHolder.isAvailable(this, settings.engineKind)) {
                " · ${settings.engineKind.label}"
            } else {
                " · ${settings.engineKind.label}不可用"
            }

        recognitionInterval.submit(
            AnalysisSettings.RECOGNITION_INTERVALS.map {
                AnalysisSettings.recognitionIntervalLabel(it)
            },
            AnalysisSettings.RECOGNITION_INTERVALS
                .indexOf(settings.recognitionIntervalMs).coerceAtLeast(0),
        ) { index ->
            persist {
                it.copy(
                    recognitionIntervalMs = AnalysisSettings.RECOGNITION_INTERVALS[index],
                )
            }
        }

        playerSide.submit(
            listOf("自动", "红", "黑"),
            sideIndex(settings.playerSide),
        ) { index -> persist { it.copy(playerSide = indexToSide(index)) } }

        forcedSide.submit(
            listOf("自动", "红", "黑"),
            sideIndex(settings.forcedSideToMove),
        ) { index -> persist { it.copy(forcedSideToMove = indexToSide(index)) } }

        syncing = true
        labelsSwitch.bind(
            "棋子标注",
            "在每颗棋子右下角显示棋名与置信度",
            settings.showCellLabels,
        ) { checked ->
            if (!syncing) persist { it.copy(showCellLabels = checked) }
        }
        opponentSwitch.bind(
            "对方回合也提示",
            "轮到对方走时用引擎算对方最佳着法，橙色显示",
            settings.opponentHints,
        ) { checked ->
            if (!syncing) persist { it.copy(opponentHints = checked) }
        }
        liveSwitch.bind(
            "实时标注",
            if (settings.trackingMode == TrackingMode.RECOGNITION) {
                "仅「高亮跟随」模式生效；实时识别用整盘重认与引擎提示"
            } else {
                "走子后自动把标注跟过去；需一直录屏，耗电/发热更高，" +
                    "也更容易被游戏检测到录屏或辅助"
            },
            settings.liveLabels,
        ) { checked ->
            if (!syncing) persist { it.copy(liveLabels = checked) }
        }
        autoSwitch.bind(
            "自动分析",
            if (settings.trackingMode == TrackingMode.RECOGNITION) {
                "轮到你走时自动用整盘识别局面求一手"
            } else {
                "对手走完、轮到你时直接用跟踪局面求一手；出错点「分」兜底（需先开实时标注）"
            },
            settings.autoAnalyze,
        ) { checked ->
            if (!syncing) persist { it.copy(autoAnalyze = checked) }
        }
        diagnosticSwitch.bind(
            "保存诊断帧",
            "每次分析存一张整屏 PNG，排查识别问题用",
            settings.saveDiagnosticFrame,
        ) { checked ->
            if (!syncing) persist { it.copy(saveDiagnosticFrame = checked) }
        }
        cloudSwitch.bind(
            "启用云端上报",
            "匿名上报机型、使用次数/时长与象棋日志到 MantleDB；首次开启需同意，可随时关闭",
            StatsStore.isCloudEnabled(this),
        ) { checked ->
            if (!syncing) onCloudToggle(checked)
        }
        syncing = false

        loadCloudStats()
    }

    private fun onCloudToggle(checked: Boolean) {
        if (!checked) {
            StatsStore.setCloudEnabled(this, false)
            render()
            return
        }

        if (!StatsStore.hasConsent(this)) {
            AlertDialog.Builder(this)
                .setTitle("云端统计与日志上报")
                .setMessage(
                    "开启后将匿名上报：机型与系统版本、使用次数与时长、" +
                        "象棋分析日志（FEN、着法、评分、深度、耗时、时间）到第三方 MantleDB 云存储。\n\n" +
                        "设备使用随机匿名 ID（不读 ANDROID_ID 等硬件标识），完整日志同时保存在本机，" +
                        "可随时在本页关闭。\n\n" +
                        "请注意：MantleDB 为匿名 JSON 存储，命名空间写密钥打包在应用内，" +
                        "存在被反编译提取、数据被他人读写或刷量的风险，请勿将其视为强隐私保障。",
                )
                .setPositiveButton("同意并开启") { _, _ ->
                    StatsStore.setConsent(this, true)
                    SyncManager.start(applicationContext)
                    SyncManager.syncNow(applicationContext)
                    render()
                }
                .setNegativeButton("取消") { _, _ ->
                    StatsStore.setCloudEnabled(this, false)
                    render()
                }
                .setOnCancelListener {
                    StatsStore.setCloudEnabled(this, false)
                    render()
                }
                .show()
            return
        }

        StatsStore.setCloudEnabled(this, true)
        SyncManager.start(applicationContext)
        SyncManager.syncNow(applicationContext)
        render()
    }

    private fun loadCloudStats() {
        val app = applicationContext
        Thread {
            val db = StatsDbHelper(app)
            val stats = try {
                db.localStats()
            } finally {
                db.close()
            }
            val enabled = StatsStore.isCloudEnabled(app)
            val consent = StatsStore.hasConsent(app)
            val ns = StatsStore.effectiveNamespace(app)
            val key = StatsStore.effectiveKey(app)
            val lastOk = StatsStore.lastSyncOkTs(app)
            val err = StatsStore.lastSyncError(app)
            val ready = enabled && consent && ns.isNotBlank() && key.isNotBlank()

            runOnUiThread {
                if (isFinishing) return@runOnUiThread

                val configLine = when {
                    !enabled -> "云端上报已关闭；本机仍记录使用情况与象棋日志"
                    !consent -> "尚未同意上报"
                    ns.isBlank() || key.isBlank() ->
                        "已开启，但未配置 MantleDB 命名空间/密钥（仅本机记录）"
                    else -> "命名空间：$ns"
                }
                val syncLine: String? = when {
                    !ready -> null
                    err != null -> "同步：$err"
                    lastOk > 0 -> "上次同步：${
                        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                            .format(java.util.Date(lastOk))
                    }"
                    else -> "同步：等待首次上报"
                }
                cloudStatus.text = listOfNotNull(configLine, syncLine).joinToString("\n")

                cloudStats.text =
                    "本机：分析 ${stats.analyzeCount} 次" +
                    "（手动 ${stats.manualCount}/自动 ${stats.autoCount}/对方 ${stats.opponentCount}）" +
                    " · 使用 ${formatDuration(stats.totalActiveMs)}" +
                    " · 待同步 ${stats.pendingLogs} 条"

                syncButton.isEnabled = ready
                syncButton.alpha = if (ready) 1f else 0.5f
                if (syncButton.text != "同步中…") syncButton.text = "立即同步"
            }
        }.start()
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return "0 分钟"
        val min = ms / 60_000
        return if (min < 60) "${min} 分钟" else "${min / 60} 小时 ${min % 60} 分"
    }

    private fun sideIndex(side: Int): Int = when (side) {
        Pieces.RED -> 1
        Pieces.BLACK -> 2
        else -> 0
    }

    private fun indexToSide(index: Int): Int = when (index) {
        1 -> Pieces.RED
        2 -> Pieces.BLACK
        else -> AnalysisSettings.SIDE_AUTO
    }

    private fun persist(transform: (AnalysisSettings) -> AnalysisSettings) {
        settings = transform(SettingsStore.load(this))
        SettingsStore.save(this, settings)
        // 悬浮层开着时让「标注/轮走方」立即生效。
        if (OverlayService.instance != null) {
            startService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH_SETTINGS
                },
            )
        }
        render()
    }
}
