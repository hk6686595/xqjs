package com.xq.assist.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.GameSource
import com.xq.assist.capture.TemplateSet
import com.xq.assist.core.Board
import com.xq.assist.core.Fen
import com.xq.assist.core.Iccs
import com.xq.assist.core.Notation
import com.xq.assist.core.Pieces
import com.xq.assist.engine.AnalysisSettings
import com.xq.assist.engine.EngineHolder
import com.xq.assist.engine.EngineKind
import com.xq.assist.engine.NnueAssets
import com.xq.assist.engine.SettingsStore
import com.xq.assist.overlay.ForegroundWatch
import com.xq.assist.overlay.OverlayService
import com.xq.assist.service.ScreenCaptureService
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * 入口页：授权录屏 → 抓一帧 → 保存到应用目录并预览。
 *
 * 这是 M1 的验证界面，用来看清「游戏画面能否被 MediaProjection 抓到」
 * （如果抓到黑屏，说明游戏设置了 FLAG_SECURE，整个方案要重新评估）。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PROJECTION = 1001
        private const val REQ_NOTIFICATIONS = 1002
    }

    private lateinit var status: TextView
    private lateinit var preview: ImageView

    private var settings = AnalysisSettings()

    private lateinit var btnMovetime: Button
    private lateinit var btnThreads: Button
    private lateinit var btnHash: Button
    private lateinit var btnPlayerSide: Button
    private lateinit var btnForcedSide: Button
    private lateinit var btnDiagnostics: Button
    private lateinit var btnCellLabels: Button
    private lateinit var btnGameSource: Button
    private lateinit var btnEngineKind: Button
    private lateinit var btnAutoHide: Button
    private lateinit var btnForgetPackages: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SettingsStore.load(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                REQ_NOTIFICATIONS,
            )
        }

        status = TextView(this).apply {
            text = "先点「开始抓屏」并允许录屏，然后点「抓一帧」"
            textSize = 15f
            setTextColor(Color.parseColor("#3A352E"))
            setPadding(24, 16, 24, 16)
        }

        val btnStart = Button(this).apply {
            text = "开始抓屏"
            setOnClickListener { requestProjection() }
        }
        val btnGrab = Button(this).apply {
            text = "抓一帧"
            setOnClickListener { grabOnce() }
        }
        val btnStop = Button(this).apply {
            text = "停止抓屏"
            setOnClickListener {
                startService(
                    Intent(this@MainActivity, ScreenCaptureService::class.java).apply {
                        action = ScreenCaptureService.ACTION_STOP
                    },
                )
                if (!OverlayService.isShowing) EngineHolder.close()
                status.text = "已停止抓屏\n${settingsSummary()}"
            }
        }
        val btnRegression = Button(this).apply {
            text = "识别自测"
            setOnClickListener {
                startActivity(Intent(this@MainActivity, RegressionActivity::class.java))
            }
        }
        val btnDownload = Button(this).apply {
            text = "下载权重"
            setOnClickListener { downloadNnue() }
        }
        val btnEngine = Button(this).apply {
            text = "引擎自测"
            setOnClickListener { engineSelfTest() }
        }
        val btnSetup = Button(this).apply {
            text = "定标"
            setOnClickListener { openSetup() }
        }
        val btnOverlay = Button(this).apply {
            text = "悬浮提示"
            setOnClickListener { toggleOverlay() }
        }
        btnAutoHide = Button(this).apply {
            text = "自动收起"
            setOnClickListener { openUsageAccess() }
        }
        btnForgetPackages = Button(this).apply {
            text = "重新学习游戏包名"
            visibility = View.GONE
            setOnClickListener {
                SettingsStore.clearLearnedPackages(this@MainActivity)
                val now = ForegroundWatch.foregroundPackage(this@MainActivity)
                if (now != null && now != packageName) {
                    SettingsStore.saveLearnedPackage(
                        this@MainActivity, settings.gameSource, now,
                    )
                    status.text = "已重新学习：${settings.gameSource.label} → $now"
                } else {
                    status.text = "已清除。请回到游戏里点一次「分」，助手会自动记住游戏包名"
                }
            }
        }

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnStart)
            addView(btnGrab)
            addView(btnStop)
        }
        val buttons2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnRegression)
            addView(btnDownload)
            addView(btnEngine)
        }
        val buttons3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnSetup)
            addView(btnOverlay)
            addView(btnAutoHide)
        }

        btnMovetime = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(movetimeMs = AnalysisSettings.nextMovetime(it.movetimeMs)) }
            }
        }
        btnThreads = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(threads = AnalysisSettings.nextThreads(it.threads)) }
            }
        }
        btnHash = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(hashMb = AnalysisSettings.nextHash(it.hashMb)) }
            }
        }
        btnPlayerSide = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(playerSide = AnalysisSettings.cycleSide(it.playerSide)) }
            }
        }
        btnForcedSide = Button(this).apply {
            setOnClickListener {
                updateSettings {
                    it.copy(forcedSideToMove = AnalysisSettings.cycleSide(it.forcedSideToMove))
                }
            }
        }
        btnDiagnostics = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(saveDiagnosticFrame = !it.saveDiagnosticFrame) }
            }
        }
        btnCellLabels = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(showCellLabels = !it.showCellLabels) }
            }
        }
        btnGameSource = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(gameSource = GameSource.cycle(it.gameSource)) }
            }
        }
        btnEngineKind = Button(this).apply {
            setOnClickListener {
                updateSettings { it.copy(engineKind = EngineKind.cycle(it.engineKind)) }
            }
        }

        // 一行最多 3 个按钮：窄屏上横排 4~5 个会把最后一个挤出屏幕
        // （之前「标注」就是这么被挤掉的）。
        val settingsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnGameSource)
            addView(btnEngineKind)
        }
        val settingsRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnMovetime)
            addView(btnThreads)
            addView(btnHash)
        }
        val settingsRow3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnCellLabels)
            addView(btnPlayerSide)
            addView(btnForcedSide)
        }
        val settingsRow4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnDiagnostics)
            addView(btnForgetPackages)
        }

        preview = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor("#2B2926"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F3EADB"))
            addView(status)
            addView(buttons)
            addView(buttons2)
            addView(buttons3)
            addView(settingsRow)
            addView(settingsRow2)
            addView(settingsRow3)
            addView(settingsRow4)
            addView(
                preview,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                ),
            )
        }
        setContentView(root)
        renderSettings()
    }

    private fun updateSettings(transform: (AnalysisSettings) -> AnalysisSettings) {
        // 以磁盘上的最新值为基准，避免覆盖悬浮层圆片刚改过的其他设置。
        settings = transform(SettingsStore.load(this))
        SettingsStore.save(this, settings)
        renderSettings()
        status.text = settingsSummary()
        // 悬浮层开着时让「标注/轮走方」立即生效，不用等下一次分析。
        if (OverlayService.instance != null) {
            startService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH_SETTINGS
                },
            )
        }
    }

    private fun renderSettings() {
        btnMovetime.text = AnalysisSettings.movetimeLabel(settings.movetimeMs)
        btnThreads.text = AnalysisSettings.threadsLabel(settings.threads)
        btnHash.text = AnalysisSettings.hashLabel(settings.hashMb)
        btnPlayerSide.text = "我执 ${AnalysisSettings.sideLabel(settings.playerSide)}"
        btnForcedSide.text = "轮走 ${AnalysisSettings.sideLabel(settings.forcedSideToMove)}"
        btnCellLabels.text = "标注 ${if (settings.showCellLabels) "开" else "关"}"
        btnDiagnostics.text = "诊断帧 ${if (settings.saveDiagnosticFrame) "开" else "关"}"
        // 直接显示授权状态：未授权时按钮本身就是「去授权」，避免用户反复点
        // 却不知道还差一步系统设置。
        btnAutoHide.text = "自动收起 " + if (ForegroundWatch.hasUsageAccess(this)) "开" else "（去授权）"
        // 模板缺失的来源标出「缺模板」，避免用户切过去后一头雾水。
        // 模板与定标都是**按游戏分开**的，缺哪个就在按钮上标出来，
        // 免得用户切过去点「分」才发现要重新弄。
        val hasTemplates = TemplateSet.available(assets, settings.gameSource)
        val hasCalibration = CalibrationStore(this)
            .loadForGame(settings.gameSource).isNotEmpty()
        btnGameSource.text = "识别 " + settings.gameSource.label + when {
            !hasTemplates -> "（缺模板）"
            !hasCalibration -> "（缺定标）"
            else -> ""
        }
        // 引擎不可用时直接标在按钮上（皮卡鱼缺权重 / 佳佳在模拟器上没有
        // arm64 二进制），免得切过去点「分」才发现。
        btnEngineKind.text = "引擎 " + settings.engineKind.label + when {
            EngineHolder.isAvailable(this, settings.engineKind) -> ""
            settings.engineKind.needsNnue -> "（缺权重）"
            else -> "（本机不可用）"
        }
    }

    private fun settingsSummary(): String = buildString {
        append("识别 ${settings.gameSource.label} · ")
        append("思考 ${settings.movetimeMs}ms · ")
        append(AnalysisSettings.threadsLabel(settings.threads))
        append(" · Hash ${settings.hashMb}MB\n")
        append("我执 ${AnalysisSettings.sideLabel(settings.playerSide)} · ")
        append("轮走 ${AnalysisSettings.sideLabel(settings.forcedSideToMove)}")
    }

    override fun onResume() {
        super.onResume()
        // 悬浮层圆片也可能改「轮走方」，回来时重新读一遍。
        settings = SettingsStore.load(this)
        renderSettings()
        val svc = ScreenCaptureService.instance
        if (svc != null) {
            status.text = "抓屏进行中：${svc.captureWidth}x${svc.captureHeight}\n" +
                settingsSummary()
        }
    }

    private fun requestProjection() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    @Deprecated("用 startActivityForResult 以避开 AndroidX 依赖")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            status.text = "已取消录屏授权"
            return
        }

        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_DATA, data)
        }
        startForegroundService(intent)
        status.text = "抓屏已启动，正在等待首帧…"
        preview.postDelayed({ grabOnce() }, 700)
    }

    override fun onDestroy() {
        // 悬浮层/抓屏服务仍在运行时不能关闭引擎，否则它们正在做的分析会失败。
        if (isFinishing &&
            OverlayService.instance == null &&
            ScreenCaptureService.instance == null
        ) {
            EngineHolder.close()
        }
        super.onDestroy()
    }

    private fun downloadNnue() {
        status.text = "开始下载权重（约 48MB）…"
        Thread {
            try {
                val file = NnueAssets.download(this) { done, total ->
                    val mb = done / 1024 / 1024
                    val totalMb = if (total > 0) "${total / 1024 / 1024}" else "?"
                    runOnUiThread { status.text = "下载权重 $mb / $totalMb MB" }
                }
                runOnUiThread {
                    status.text = "权重已就绪：${file.absolutePath}\n点「引擎自测」验证"
                }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "下载失败：${t.message}" }
            }
        }.start()
    }

    private fun engineSelfTest() {
        // 可用性按引擎区分：象眼/佳佳不需要 NNUE 权重。
        if (!EngineHolder.isAvailable(this, settings.engineKind)) {
            status.text = when {
                settings.engineKind.needsNnue ->
                    "缺少 NNUE 权重，请先点「下载权重」（或把引擎切到佳佳/象眼）"
                else ->
                    "「${settings.engineKind.label}」在当前设备不可用" +
                        "（仅提供 arm64 版本，模拟器请用象眼）"
            }
            return
        }

        status.text = "引擎启动中（加载权重约 1–3 秒）…"
        Thread {
            try {
                val engine = EngineHolder.get(this, settings)
                engine.warmUp()
                val board = Board.initial()
                val result = engine.analyse(board, Pieces.RED, settings.movetimeMs)

                val move = result.bestMove
                val notation = if (move != null) Notation.notate(board, move) else "—"
                // 先取到局部变量：EngineOutcome 的字段是跨模块 public 属性，
                // Kotlin 不允许对它们做智能转换。
                val mate = result.mateIn
                val cp = result.scoreCp
                val score = when {
                    mate != null -> "杀 ${abs(mate)} 步"
                    cp != null -> String.format("%+.2f", cp / 100.0)
                    else -> "—"
                }

                runOnUiThread {
                    status.text = buildString {
                        append("引擎：${engine.label}\n")
                        append("最佳着法：${if (move == null) "—" else "${move.fromX},${move.fromY}->${move.toX},${move.toY}"}（$notation）\n")
                        append("评分：$score  深度：${result.depth ?: "—"}\n")
                        append("用时：${String.format("%.0f", result.elapsedMs)} ms")
                        result.error?.let { append("\n注意：$it") }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "引擎失败：${t.message}" }
            }
        }.start()
    }

    private fun openSetup() {
        if (ScreenCaptureService.instance == null) {
            status.text = "请先「开始抓屏」再定标"
            return
        }
        if (OverlayService.isShowing) {
            startService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_HIDE
                },
            )
        }
        startActivity(Intent(this, SetupActivity::class.java))
    }

    private fun toggleOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
            status.text = "请允许「显示在其他应用上层」权限，然后再次点「悬浮提示」"
            return
        }
        val action = if (OverlayService.isShowing) {
            OverlayService.ACTION_HIDE
        } else {
            OverlayService.ACTION_SHOW
        }
        startService(Intent(this, OverlayService::class.java).apply { this.action = action })
        if (action == OverlayService.ACTION_SHOW) {
            // 悬浮层会随「游戏是否在前台」自动收起/恢复，这个判断要靠
            // 「使用情况访问」权限。没授权时功能仍然可用，只是不会自动收起。
            status.text = if (ForegroundWatch.hasUsageAccess(this)) {
                "悬浮提示已开启：点屏幕右侧圆形「分」按钮分析（切出游戏会自动收起）"
            } else {
                "悬浮提示已开启：点「分」按钮分析\n" +
                    "未授权「使用情况访问」，切出游戏时不会自动收起（可点「自动收起」授权）"
            }
        } else {
            status.text = "悬浮提示已关闭"
        }
    }

    /** 引导用户授予「使用情况访问」权限，悬浮层才能感知游戏是否在前台。 */
    private fun openUsageAccess() {
        if (ForegroundWatch.hasUsageAccess(this)) {
            // 已授权时把当前识别结果直接显示出来：用户不用 adb 就能确认
            // 包名匹配是否正确（切换游戏后回来点一次即可对照）。
            val now = ForegroundWatch.foregroundPackage(this)
            val learned = SettingsStore.loadLearnedPackage(this, settings.gameSource)
            val matched = settings.gameSource.matchesPackage(now) ||
                (learned != null && now != null &&
                    (now == learned || now.startsWith("$learned.")))
            status.text = buildString {
                append("「使用情况访问」已授权\n")
                append("当前前台：${now ?: "读取不到"}\n")
                append("识别目标：${settings.gameSource.label}\n")
                append("  内置包名：${settings.gameSource.packageNames.joinToString(" / ")}")
                if (learned != null) append("\n  已学习：$learned") else append("\n  已学习：（还没记录）")
                append("\n")
                append(
                    when {
                        now == null -> "读取不到前台应用；请确认「使用情况访问」确实已打开"
                        matched -> "✓ 匹配：在游戏里会显示悬浮层"
                        else -> "✗ 不匹配：当前前台不是所选游戏，悬浮层会被收起"
                    },
                )
                if (!matched) append("\n\n如果当前确实在游戏里，请点下方按钮重新学习")
            }
            btnForgetPackages.visibility = View.VISIBLE
            return
        }
        btnForgetPackages.visibility = View.GONE
        // 优先带 package 定位到本应用那一项（部分 ROM 支持），
        // 不支持时再退回整个列表；应用能出现在列表里靠的是
        // AndroidManifest 里的 PACKAGE_USAGE_STATS 声明。
        val uri = Uri.parse("package:$packageName")
        val candidates = listOf(
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, uri),
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                status.text = "请在列表里找到「天天象棋助手」并打开「使用情况访问」，返回即生效"
                return
            } catch (t: Throwable) {
                // 试下一个
            }
        }
        status.text = "无法打开使用情况访问设置，请在系统设置里手动搜索「使用情况访问」"
    }

    private fun grabOnce() {
        val svc = ScreenCaptureService.instance
        if (svc == null) {
            status.text = "请先「开始抓屏」并允许录屏"
            return
        }
        status.text = "正在抓取画面…"
        Thread {
            val bmp: Bitmap? = svc.captureFrame()
            runOnUiThread {
                if (bmp == null) {
                    status.text = "抓帧失败：${svc.lastError ?: "未知原因"}"
                    return@runOnUiThread
                }
                preview.setImageBitmap(bmp)

                val dir = getExternalFilesDir(null) ?: filesDir
                val file = File(dir, "capture-${System.currentTimeMillis()}.png")
                try {
                    FileOutputStream(file).use {
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    status.text = "已抓取 ${bmp.width}×${bmp.height}\n$file"
                    Toast.makeText(this, "已保存截图", Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    status.text = "保存失败：${t.message}"
                }
            }
        }.start()
    }
}
