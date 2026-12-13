package com.xq.assist.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.GameSource
import com.xq.assist.core.Board
import com.xq.assist.core.Notation
import com.xq.assist.core.Pieces
import com.xq.assist.engine.AnalysisSettings
import com.xq.assist.engine.EngineHolder
import com.xq.assist.engine.EngineKind
import com.xq.assist.engine.NnueAssets
import com.xq.assist.engine.SettingsStore
import com.xq.assist.engine.TrackingMode
import com.xq.assist.overlay.ForegroundWatch
import com.xq.assist.overlay.OverlayService
import com.xq.assist.service.ScreenCaptureService
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * 入口页：授权录屏 → 抓一帧 → 预览，并作为各项功能的入口。
 *
 * 界面按「抓屏 / 悬浮提示 / 识别与引擎」三组卡片排布，分析参数与诊断项
 * 收进 [SettingsActivity]；这里只留常用的一层入口，避免一排按钮糊成一片。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PROJECTION = 1001
        private const val REQ_NOTIFICATIONS = 1002
    }

    private lateinit var status: TextView
    private lateinit var statusChip: TextView
    private lateinit var captureRowValue: TextView
    private lateinit var preview: ImageView
    private lateinit var previewEmpty: TextView
    private lateinit var captureToggle: TextView
    private lateinit var grabButton: TextView
    private lateinit var overlaySwitch: Design.SwitchRow
    private lateinit var calibrationValue: TextView
    private lateinit var autoHideValue: TextView
    private lateinit var gameSegment: Design.SegmentedControl
    private lateinit var trackingSegment: Design.SegmentedControl
    private lateinit var trackingNote: TextView
    private lateinit var gameNote: TextView
    private lateinit var engineSegment: Design.SegmentedControl
    private lateinit var engineNote: TextView
    private lateinit var nnueValue: TextView

    /** 程序改动 Switch 状态时会触发监听，用它挡掉回环。 */
    private var syncingSwitch = false

    private var settings = AnalysisSettings()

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

        setContentView(buildHeaderAndBody())
        renderSettings()
    }

    // ------------------------------------------------------------------ 布局

    private fun buildHeaderAndBody(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
        }
        root.addView(buildHeader())

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@MainActivity, 16f), 0,
                Design.dp(this@MainActivity, 16f), Design.dp(this@MainActivity, 24f))
        }
        content.addView(buildCaptureCard())
        content.addView(buildOverlayCard())
        content.addView(buildRecognitionCard())
        content.addView(buildFooter())

        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(content)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )
        Design.padForSystemBars(root)
        return root
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@MainActivity, 20f), Design.dp(this@MainActivity, 10f),
                Design.dp(this@MainActivity, 20f), Design.dp(this@MainActivity, 12f))
        }
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(Design.title(this, getString(com.xq.assist.R.string.app_name), 21f).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        statusChip = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(Design.dp(this@MainActivity, 11f), Design.dp(this@MainActivity, 5f),
                Design.dp(this@MainActivity, 11f), Design.dp(this@MainActivity, 5f))
        }
        titleRow.addView(statusChip)

        status = TextView(this).apply {
            text = "先完成抓屏，再到游戏里开启悬浮提示"
            textSize = 12.5f
            setTextColor(Palette.INK_SOFT)
            setLineSpacing(Design.dp(this@MainActivity, 3f).toFloat(), 1f)
            setPadding(0, Design.dp(this@MainActivity, 8f), 0, 0)
        }
        header.addView(titleRow)
        header.addView(status)
        return header
    }

    private fun buildCaptureCard(): View {
        val card = Design.card(this)
        card.addView(Design.label(this, "第 1 步 · 抓屏"))

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@MainActivity, 2f), Design.dp(this@MainActivity, 6f),
                0, Design.dp(this@MainActivity, 12f))
        }
        statusRow.addView(Design.title(this, "录屏通道").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        captureRowValue = TextView(this).apply {
            textSize = 13f
            setTextColor(Palette.INK_SOFT)
        }
        statusRow.addView(captureRowValue)
        card.addView(statusRow)

        captureToggle = Design.button(this, "开始抓屏").apply {
            setOnClickListener { toggleCapture() }
        }
        grabButton = Design.button(this, "抓一帧", primary = false).apply {
            setOnClickListener { grabOnce() }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(captureToggle, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(grabButton, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = Design.dp(this@MainActivity, 10f)
            })
        }
        card.addView(buttons)

        preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Palette.SUNKEN)
            visibility = View.GONE
        }
        previewEmpty = TextView(this).apply {
            text = "抓一帧后会在这里预览"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Palette.INK_FAINT)
        }
        val frame = FrameLayout(this).apply {
            background = Design.rounded(this@MainActivity, Palette.SUNKEN, 14f)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height,
                        Design.dp(this@MainActivity, 14f).toFloat(),
                    )
                }
            }
            addView(previewEmpty, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(preview, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Design.dp(this@MainActivity, 172f),
            ).apply { topMargin = Design.dp(this@MainActivity, 12f) }
        }
        card.addView(frame)
        return card
    }

    private fun buildOverlayCard(): View {
        val card = Design.card(this)
        card.addView(Design.label(this, "第 2 步 · 对局内提示"))

        overlaySwitch = Design.SwitchRow(this)
        overlaySwitch.bind("悬浮提示", "游戏里点右侧圆钮分析", false) { checked ->
            if (!syncingSwitch) setOverlayEnabled(checked)
        }
        card.addView(overlaySwitch)

        card.addView(Design.label(this, "跟随方式").apply {
            setPadding(0, Design.dp(this@MainActivity, 14f), 0, 0)
        })
        trackingSegment = Design.SegmentedControl(this)
        card.addView(trackingSegment, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        trackingNote = Design.subtitle(this, "").apply {
            setPadding(Design.dp(this@MainActivity, 2f), Design.dp(this@MainActivity, 8f), 0, 0)
        }
        card.addView(trackingNote)

        card.addView(Design.divider(this))

        val calibrationRow = Design.row(
            this, "校准棋盘", null, "进游戏点悬浮「标」抓帧；对局/测评/残局各标一份",
            onClick = { openSetup() },
        )
        calibrationValue = calibrationRow.valueView
        card.addView(calibrationRow)

        val autoHideRow = Design.row(
            this, "切出游戏自动收起", null, "需要「使用情况访问」权限",
            onClick = { openUsageAccess() },
        )
        autoHideValue = autoHideRow.valueView
        card.addView(autoHideRow)
        return card
    }

    private fun buildRecognitionCard(): View {
        val card = Design.card(this)
        card.addView(Design.label(this, "识别目标"))
        gameSegment = Design.SegmentedControl(this)
        card.addView(gameSegment, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = Design.dp(this@MainActivity, 4f) })
        gameNote = Design.subtitle(this, "").apply {
            setPadding(Design.dp(this@MainActivity, 2f), Design.dp(this@MainActivity, 8f), 0, 0)
        }
        card.addView(gameNote)

        card.addView(Design.divider(this))

        card.addView(Design.label(this, "引擎"))
        engineSegment = Design.SegmentedControl(this)
        card.addView(engineSegment, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = Design.dp(this@MainActivity, 4f) })
        engineNote = Design.subtitle(this, "").apply {
            setPadding(Design.dp(this@MainActivity, 2f), Design.dp(this@MainActivity, 8f), 0, 0)
        }
        card.addView(engineNote)

        card.addView(Design.divider(this))

        val nnueRow = Design.row(
            this, "皮卡鱼权重", null, "约 48 MB，只需下载一次",
            onClick = { downloadNnue() },
        )
        nnueValue = nnueRow.valueView
        card.addView(nnueRow)

        card.addView(Design.row(this, "识别自测", subtitle = "模型对实机截图跑一遍检测",
            onClick = {
                startActivity(Intent(this@MainActivity, RegressionActivity::class.java))
            }))
        card.addView(Design.row(this, "引擎自测", subtitle = "用开局局面求一手",
            onClick = { engineSelfTest() }))
        return card
    }

    private fun buildFooter(): View {
        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Design.dp(this@MainActivity, 16f), 0, 0)
        }
        footer.addView(Design.row(this, "分析参数与诊断",
            subtitle = "思考时间 · 线程 · 标注 · 诊断帧",
            onClick = {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }))
        footer.addView(Design.row(this, "使用说明",
            subtitle = "校准 · 悬浮控件 · 识别模式 · 常见问题",
            onClick = {
                startActivity(Intent(this@MainActivity, HelpActivity::class.java))
            }))
        footer.addView(Design.subtitle(this, "v$appVersionName · 画面仅在本机识别，不上传").apply {
            setPadding(Design.dp(this@MainActivity, 2f), Design.dp(this@MainActivity, 10f), 0, 0)
            setTextColor(Palette.INK_FAINT)
        })
        return footer
    }

    /** 从 Manifest 读取版本号，避免界面文案与 build.gradle 各写一份而漂移。 */
    private val appVersionName: String
        get() = try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0L),
                ).versionName ?: "?"
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
            }
        } catch (t: Throwable) {
            "?"
        }

    // ------------------------------------------------------------ 状态渲染

    private fun renderSettings() {
        // 以磁盘上的最新值为基准：悬浮层圆片也可能改过「轮走方」等设置。
        settings = SettingsStore.load(this)

        val capturing = ScreenCaptureService.instance != null
        captureToggle.text = if (capturing) "停止抓屏" else "开始抓屏"
        grabButton.isEnabled = capturing
        grabButton.alpha = if (capturing) 1f else 0.45f
        captureRowValue.text = ScreenCaptureService.instance?.let {
            "运行中 ${it.captureWidth}×${it.captureHeight}"
        } ?: "未启动"
        captureRowValue.setTextColor(if (capturing) Palette.ACCENT_DEEP else Palette.INK_SOFT)

        statusChip.text = when {
            OverlayService.isShowing -> "对局中"
            capturing -> "抓屏中"
            else -> "未就绪"
        }
        statusChip.setTextColor(
            if (capturing || OverlayService.isShowing) Palette.ACCENT_DEEP else Palette.INK_SOFT,
        )
        statusChip.background = Design.rounded(
            this,
            if (capturing || OverlayService.isShowing) Palette.ACCENT_WASH else Palette.SUNKEN,
            999f,
        )

        syncingSwitch = true
        val recognitionMode = settings.trackingMode == TrackingMode.RECOGNITION
        overlaySwitch.bind(
            "悬浮提示",
            when {
                OverlayService.isShowing && recognitionMode -> "已开启 · 点「识」立即重认"
                OverlayService.isShowing -> "已开启 · 点右侧圆钮分析"
                recognitionMode -> "游戏里点「识」立即重认"
                else -> "游戏里点右侧圆钮分析"
            },
            OverlayService.isShowing,
        ) { checked -> if (!syncingSwitch) setOverlayEnabled(checked) }
        syncingSwitch = false

        trackingSegment.submit(
            TrackingMode.entries.map { it.label },
            TrackingMode.entries.indexOf(settings.trackingMode),
        ) { index ->
            updateSettings { it.copy(trackingMode = TrackingMode.entries[index]) }
        }
        trackingNote.text = when (settings.trackingMode) {
            TrackingMode.RECOGNITION ->
                "约 ${AnalysisSettings.recognitionIntervalLabel(settings.recognitionIntervalMs)}" +
                    " 整盘重认；轮到我方自动提示，「敌」圆片可看对方最佳（橙色）"
            else ->
                "100ms 像素跟随 + 游戏最后一步高亮；点「分」分析、长按微调"
        }
        trackingNote.setTextColor(Palette.INK_FAINT)

        val calStore = CalibrationStore(this)
        // 顺手整理历史数据：同一页面上反复微调留下的近似重复会合并掉，
        // 每个游戏最多留 6 份。只在真的改动了才写盘。
        calStore.compact()
        val calibrations = calStore.loadForGame(settings.gameSource)
        calibrationValue.text = if (calibrations.isEmpty()) "未定标" else "${calibrations.size} 份"

        autoHideValue.text = if (ForegroundWatch.hasUsageAccess(this)) "已授权" else "去授权"
        autoHideValue.setTextColor(
            if (ForegroundWatch.hasUsageAccess(this)) Palette.INK_SOFT else Palette.WARN,
        )

        // 识别目标：缺模型/缺定标直接写在分段控件下方，切过去就知道还差什么。
        gameSegment.submit(
            GameSource.entries.map { it.label },
            GameSource.entries.indexOf(settings.gameSource),
        ) { index ->
            updateSettings { it.copy(gameSource = GameSource.entries[index]) }
        }
        val hasModel = modelAvailable(settings.gameSource)
        val hasCalibration = calibrations.isNotEmpty()
        gameNote.text = when {
            !hasModel -> "缺少该游戏的识别模板，无法识别；" +
                "请补 assets/${settings.gameSource.templateDir}"
            !hasCalibration -> "还没有这个游戏的定标，识别前需要先「校准棋盘」"
            else -> "识别模板与定标都已就绪"
        }
        gameNote.setTextColor(
            if (hasModel && hasCalibration) Palette.INK_FAINT else Palette.WARN,
        )

        engineSegment.submit(
            EngineKind.entries.map { it.label },
            EngineKind.entries.indexOf(settings.engineKind),
        ) { index ->
            updateSettings { it.copy(engineKind = EngineKind.entries[index]) }
        }
        val engineReady = EngineHolder.isAvailable(this, settings.engineKind)
        engineNote.text = when {
            engineReady -> "皮卡鱼棋力最强但启动慢；象眼零启动延迟"
            settings.engineKind.key == "eleeye" -> "象眼原生库不可用（ABI 不支持）"
            else -> "缺少 NNUE 权重，点下方「皮卡鱼权重」下载"
        }
        engineNote.setTextColor(if (engineReady) Palette.INK_FAINT else Palette.WARN)

        nnueValue.text = if (NnueAssets.isReady(this)) "已就绪" else "未下载"
        nnueValue.setTextColor(
            if (NnueAssets.isReady(this)) Palette.INK_SOFT else Palette.WARN,
        )
    }

    /** 该游戏的识别模板是否随包提供（只看 assets，不触发加载）。 */
    private fun modelAvailable(source: GameSource): Boolean {
        val names = try {
            assets.list(source.templateDir)?.toSet() ?: return false
        } catch (t: Throwable) {
            return false
        }
        return names.any { it.endsWith(".png", ignoreCase = true) }
    }

    private fun updateSettings(transform: (AnalysisSettings) -> AnalysisSettings) {
        // 以磁盘上的最新值为基准，避免覆盖悬浮层圆片刚改过的其他设置。
        settings = transform(SettingsStore.load(this))
        SettingsStore.save(this, settings)
        renderSettings()
        // 悬浮层开着时让「标注/轮走方」立即生效，不用等下一次分析。
        if (OverlayService.instance != null) {
            startService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_REFRESH_SETTINGS
                },
            )
        }
    }

    override fun onResume() {
        super.onResume()
        renderSettings()
        if (ScreenCaptureService.instance != null) {
            status.text = "抓屏进行中，回到游戏并开启「悬浮提示」即可分析"
        }
    }

    // ------------------------------------------------------------ 抓屏流程

    private fun toggleCapture() {
        val service = ScreenCaptureService.instance
        if (service == null) {
            requestProjection()
            return
        }
        startService(Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        })
        if (!OverlayService.isShowing) EngineHolder.close()
        status.text = "已停止抓屏"
        renderSettings()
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
        renderSettings()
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
                preview.visibility = View.VISIBLE
                previewEmpty.visibility = View.GONE

                val dir = getExternalFilesDir(null) ?: filesDir
                val file = File(dir, "capture-${System.currentTimeMillis()}.png")
                try {
                    FileOutputStream(file).use {
                        bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    status.text = "已抓取 ${bmp.width}×${bmp.height}，存到应用目录"
                    Toast.makeText(this, "已保存截图", Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    status.text = "保存失败：${t.message}"
                }
            }
        }.start()
    }

    // ------------------------------------------------------------ 权重/引擎

    private fun downloadNnue() {
        status.text = "开始下载权重（约 48MB）…"
        nnueValue.text = "下载中…"
        Thread {
            try {
                NnueAssets.download(this) { done, total ->
                    val mb = done / 1024 / 1024
                    val totalMb = if (total > 0) "${total / 1024 / 1024}" else "?"
                    runOnUiThread {
                        status.text = "下载权重 $mb / $totalMb MB"
                        nnueValue.text = "$mb MB"
                    }
                }
                runOnUiThread {
                    status.text = "权重已就绪，可以点「引擎自测」验证"
                    renderSettings()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    status.text = "下载失败：${t.message}"
                    renderSettings()
                }
            }
        }.start()
    }

    private fun engineSelfTest() {
        // 可用性按引擎区分：象眼不需要 NNUE 权重，皮卡鱼必须有。
        if (!EngineHolder.isAvailable(this, settings.engineKind)) {
            status.text = when {
                settings.engineKind.key == "eleeye" ->
                    "象眼原生库不可用（ABI 不支持）"
                else ->
                    "缺少 NNUE 权重，请先下载（或把引擎切到象眼）"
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
                        append("${engine.label} 自测通过：")
                        append("$notation · $score · ")
                        append("${String.format("%.0f", result.elapsedMs)}ms")
                        result.error?.let { append("\n注意：$it") }
                    }
                }
            } catch (t: Throwable) {
                runOnUiThread { status.text = "引擎失败：${t.message}" }
            }
        }.start()
    }

    // ------------------------------------------------------------ 定标/悬浮

    /**
     * 定标必须对着**游戏画面**取帧。
     *
     * 定标页自己就在屏幕上，如果在助手界面点进来现场抓帧，抓到的只会是助手
     * 自己（或桌面）。所以这里只负责把悬浮层打开、拉起游戏：进入游戏后，
     * 悬浮主按钮会显示「标」，点它才在游戏画面上抓帧并打开定标页。
     */
    private fun openSetup() {
        if (ScreenCaptureService.instance == null) {
            status.text = "请先「开始抓屏」再校准棋盘"
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            status.text = "请先允许「显示在其他应用上层」"
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }
        if (!OverlayService.isShowing) {
            startService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_SHOW
                },
            )
        }
        val launch = gameLaunchIntent()
        if (launch == null) {
            status.text = "没找到「${settings.gameSource.label}」的启动入口，请手动打开游戏"
            return
        }
        startActivity(launch)
        Toast.makeText(
            this,
            "在游戏里点悬浮「标」：依次点棋盘左上角、右下角的交叉点",
            Toast.LENGTH_LONG,
        ).show()
    }

    /** 当前识别目标的启动入口；渠道包不是主包名时再按包前缀兜底查一次。 */
    private fun gameLaunchIntent(): Intent? {
        for (pkg in settings.gameSource.packageNames) {
            packageManager.getLaunchIntentForPackage(pkg)?.let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return it
            }
        }
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = packageManager.queryIntentActivities(main, 0).firstOrNull {
            settings.gameSource.matchesPackage(it.activityInfo.packageName)
        } ?: return null
        return Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClassName(match.activityInfo.packageName, match.activityInfo.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun setOverlayEnabled(enabled: Boolean) {
        if (enabled && !Settings.canDrawOverlays(this)) {
            syncingSwitch = true
            overlaySwitch.bind(
                "悬浮提示", "游戏里点右侧圆钮分析", false,
            ) { checked -> if (!syncingSwitch) setOverlayEnabled(checked) }
            syncingSwitch = false
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
            status.text = "请允许「显示在其他应用上层」，然后再次打开悬浮提示"
            return
        }
        val action = if (enabled) OverlayService.ACTION_SHOW else OverlayService.ACTION_HIDE
        startService(Intent(this, OverlayService::class.java).apply { this.action = action })
        if (enabled) {
            // 悬浮层会随「游戏是否在前台」自动收起/恢复，这个判断要靠
            // 「使用情况访问」权限。没授权时功能仍然可用，只是不会自动收起。
            status.text = if (ForegroundWatch.hasUsageAccess(this)) {
                "悬浮提示已开启：回到游戏，点屏幕右侧圆钮分析"
            } else {
                "悬浮提示已开启；未授权「使用情况访问」，切出游戏时不会自动收起"
            }
        } else {
            status.text = "悬浮提示已关闭"
        }
        renderSettings()
    }

    /** 引导用户授予「使用情况访问」权限，悬浮层才能感知游戏是否在前台。 */
    private fun openUsageAccess() {
        if (ForegroundWatch.hasUsageAccess(this)) {
            status.text = "「使用情况访问」已授权，切出游戏时悬浮层会自动收起"
            return
        }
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
                status.text =
                    "请在列表里找到「${getString(com.xq.assist.R.string.app_name)}」并打开「使用情况访问」"
                return
            } catch (t: Throwable) {
                // 试下一个
            }
        }
        status.text = "无法打开使用情况访问设置，请在系统设置里手动搜索"
    }
}
