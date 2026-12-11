package com.xq.assist.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.xq.assist.capture.Calibration
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.YoloDetector
import com.xq.assist.engine.SettingsStore
import com.xq.assist.overlay.OverlayService
import com.xq.assist.service.ScreenCaptureService

/**
 * 定标页：抓一帧当前画面 → 点左上/右下两个交叉点 →（自动微调）→ 保存。
 *
 * 页面结构与旧项目（模板匹配版）一致，但「自动微调」换了实现：旧版要跑
 * 80 组网格搜索（5–15 秒），这里只用 YOLO 检测一次（0.2–1 秒）把检测框
 * 中心拟合回真实网格。**保存始终可用**：微调失败时保留用户点的两点，
 * 不能把它一起禁掉，否则用户会以为定标坏了。
 *
 * 放大按钮保留：截图缩小到约 0.37 倍显示时，指尖 1px 对应原图 2.7px，
 * 对准交叉点需要它。
 */
class SetupActivity : Activity() {

    private lateinit var view: CalibrationView
    private lateinit var status: TextView
    private lateinit var stepChip: TextView
    private lateinit var btnGrab: TextView
    private lateinit var btnRefine: TextView
    private lateinit var btnZoom: TextView
    private lateinit var btnReset: TextView
    private lateinit var btnSave: TextView

    /** 自动微调进行中（YOLO 检测一次即可，通常 0.2–1 秒）。 */
    private var refining = false

    companion object {
        /** 悬浮层在游戏画面里抓好的截图路径。 */
        const val EXTRA_IMAGE_PATH = "capture_image_path"

        /** 由悬浮层打开：结束后要恢复悬浮层（否则要用户手动再开一次）。 */
        const val EXTRA_FROM_OVERLAY = "from_overlay"
    }

    private val fromOverlay: Boolean
        get() = intent.getBooleanExtra(EXTRA_FROM_OVERLAY, false)

    private val imagePath: String?
        get() = intent.getStringExtra(EXTRA_IMAGE_PATH)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = CalibrationView(this)
        view.onCalibrationChanged = { cal, _ ->
            renderSaveState(cal != null)
            setStep(
                if (cal == null) "①" else "②",
                if (cal == null) {
                    "依次点击棋盘【左上角】【右下角】的交叉点"
                } else {
                    "网格已就绪，点「保存定标」"
                },
            )
        }
        view.onZoomChanged = { zoom ->
            btnZoom.text = if (zoom > 1.01f) "复位" else "放大"
        }
        setContentView(build())
    }

    // ------------------------------------------------------------------ 布局

    private fun build(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@SetupActivity, 8f),
                Design.dp(this@SetupActivity, 8f),
                Design.dp(this@SetupActivity, 16f),
                Design.dp(this@SetupActivity, 4f))
        }
        header.addView(Design.chip(this, "‹ 返回").apply {
            setOnClickListener { finish() }
        })
        header.addView(Design.title(this, "校准棋盘", 18f).apply {
            setPadding(Design.dp(this@SetupActivity, 12f), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        stepChip = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Palette.ACCENT_DEEP)
            background = Design.rounded(this@SetupActivity, Palette.ACCENT_WASH, 999f)
            setPadding(Design.dp(this@SetupActivity, 11f), Design.dp(this@SetupActivity, 5f),
                Design.dp(this@SetupActivity, 11f), Design.dp(this@SetupActivity, 5f))
        }
        header.addView(stepChip)
        root.addView(header)

        status = TextView(this).apply {
            text = "正在抓取画面…"
            textSize = 12.5f
            setTextColor(Palette.INK_SOFT)
            setPadding(Design.dp(this@SetupActivity, 20f), 0,
                Design.dp(this@SetupActivity, 20f), Design.dp(this@SetupActivity, 10f))
        }
        root.addView(status)

        // 棋盘画面占据主要空间，操作全部沉到底部。
        val frameHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@SetupActivity, 12f), 0,
                Design.dp(this@SetupActivity, 12f), 0)
            addView(view, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ))
        }
        view.setBackgroundColor(Palette.CANVAS)
        root.addView(frameHost, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
        ))

        val actions = buildActions()
        root.addView(actions)
        // 底部操作条贴着导航栏，内边距要补到它身上，而不是留一条背景色带。
        Design.padForSystemBars(root, padBottom = false)
        Design.padBottomInset(actions)
        return root
    }

    private fun buildActions(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.SURFACE)
            setPadding(Design.dp(this@SetupActivity, 16f),
                Design.dp(this@SetupActivity, 12f),
                Design.dp(this@SetupActivity, 16f),
                Design.dp(this@SetupActivity, 12f))
        }

        // 次级操作分两行、每行两个，主操作单独一行占满宽度。
        //
        // 四个挤一行时每格只有约四分之一屏宽，「重新抓取」「自动微调」这种
        // 四字标签放不下（先被挤出屏幕、等分后变成文字截断，都是用户实测）。
        // 两行之后每格宽度翻倍，字号和文案都不用动。
        val secondaryBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        btnGrab = Design.chip(this, "重新抓取").apply { setOnClickListener { capture() } }
        // 从游戏内悬浮层进来时，截图已经抓好并带着游戏画面；这里再抓只会
        // 抓到定标页自己，干脆去掉这个入口。
        if (fromOverlay) btnGrab.visibility = View.GONE
        btnRefine = Design.chip(this, "自动微调").apply { setOnClickListener { refine() } }
        btnZoom = Design.chip(this, "放大").apply {
            setOnClickListener {
                val zoomed = view.currentZoom() > 1.01f
                view.setZoom(if (zoomed) 1f else 2.5f)
                if (!zoomed) {
                    setStep("②", "已放大：拖动空白处平移，双指也可缩放")
                }
            }
        }
        btnReset = Design.chip(this, "重选").apply {
            setOnClickListener {
                view.resetPicks()
                setStep("①", "依次点击棋盘【左上角】【右下角】的交叉点")
            }
        }
        secondaryBar.addView(
            chipRow(listOf(btnGrab, btnRefine)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = Design.dp(this@SetupActivity, 8f) },
        )
        secondaryBar.addView(
            chipRow(listOf(btnZoom, btnReset)),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        panel.addView(secondaryBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = Design.dp(this@SetupActivity, 10f) })

        btnSave = Design.button(this, "保存定标").apply { setOnClickListener { save() } }
        panel.addView(btnSave, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        renderSaveState(false)
        // 还没有画面/定标时不能自动微调
        disable(btnRefine, true)
        return panel
    }

    /**
     * 一行等分的胶囊按钮。
     *
     * 用 weight 均分而不是按文字长度排：宽度不够时按权重压缩，最坏是
     * 文字截断，不会整块跑到屏幕外（原来 WRAP_CONTENT 横排就会）。
     */
    private fun chipRow(chips: List<TextView>): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            for ((index, chip) in chips.withIndex()) {
                chip.isSingleLine = true
                addView(chip, LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ).apply {
                    // 最后一项不留右边距，否则右侧多出一条空隙、看起来没对齐
                    if (index < chips.lastIndex) {
                        marginEnd = Design.dp(this@SetupActivity, 8f)
                    }
                })
            }
        }

    /** 未选出两个点前，主按钮压暗但仍可点（点了会提示，而不是「按不动」）。 */
    private fun renderSaveState(ready: Boolean) {
        btnSave.isEnabled = true
        btnSave.alpha = if (ready) 1f else 0.45f
    }

    private fun setStep(marker: String, text: String) {
        stepChip.text = marker
        status.text = text
    }

    override fun onResume() {
        super.onResume()
        if (view.bitmap == null) {
            val path = imagePath
            if (path != null) loadCapturedImage(path) else capture()
        }
    }

    /**
     * 载入悬浮层在**游戏画面**里抓好的截图。
     *
     * 不能在定标页里现场抓：定标页自己就在屏幕上，抓到的只会是助手界面。
     */
    private fun loadCapturedImage(path: String) {
        setStep("…", "正在载入游戏画面…")
        Thread {
            val bmp = BitmapFactory.decodeFile(path)
            runOnUiThread {
                if (bmp == null) {
                    setStep("!", "载入画面失败，请回游戏重新点「标」")
                    return@runOnUiThread
                }
                // 用过的临时帧删掉，避免在应用目录里越攒越多。
                runCatching { java.io.File(path).delete() }
                applyBitmap(bmp)
            }
        }.start()
    }

    private fun capture() {
        val service = ScreenCaptureService.instance
        if (service == null) {
            setStep("!", "请先回主界面「开始抓屏」并允许录屏")
            return
        }
        setStep("…", "正在抓取画面…")
        Thread {
            val bmp = service.captureFrame()
            runOnUiThread {
                if (bmp == null) {
                    setStep("!", "抓帧失败：${service.lastError ?: "未知原因"}")
                    return@runOnUiThread
                }
                applyBitmap(bmp)
            }
        }.start()
    }

    /** 把截图铺到定标视图上，并带出该游戏已有的定标方便微调。 */
    private fun applyBitmap(bmp: Bitmap) {
        view.bitmap = bmp
        disable(btnRefine, false)
        // 该游戏此前定过标就先铺上去，方便在原位置微调，
        // 而不是每次都从两个空点开始重标。
        val source = SettingsStore.load(this).gameSource
        val existing = CalibrationStore(this).loadForGame(source).firstOrNull()
        if (existing != null) {
            view.applyCalibration(existing)
            renderSaveState(true)
            setStep("②", "已载入「${source.label}」的旧定标，可微调或重新点两点")
        } else {
            renderSaveState(false)
            setStep("①", "依次点击棋盘【左上角】【右下角】的交叉点")
        }
    }

    /**
     * 自动微调：用模板识别的对齐质量搜索把定标校正到真实网格。
     *
     * 模板方案与 YOLO 的本质差异：YOLO 的检测框自带棋子位置，可以「框心 ->
     * 交叉点」做最小二乘；模板方案是**按定标取样**，网格错了就认不准，
     * 所以只能用 [CalibrationRefiner] 在网格附近搜索，直到局面合法且对齐
     * 平均置信度达标。这条路与旧项目（模板匹配版）完全一致。
     *
     * 锚点不足/未达标时**必须放弃**：拟合出的网格可能整体偏一格（棋子还在，
     * 但都标错行），那种结果比手动点偏更糟。
     */
    private fun refine() {
        if (refining) return
        val bitmap = view.bitmap ?: return
        val start = view.calibration
        if (start == null) {
            setStep("!", "先点棋盘左上角与右下角两个交叉点，再自动微调")
            return
        }
        refining = true
        disable(btnGrab, true)
        disable(btnRefine, true)
        disable(btnReset, true)
        // 保存不禁用：用户随时可以把当前网格定下来
        setStep("…", "正在自动微调（模板对齐搜索，可能需要几秒）…")

        Thread {
            var refined: Calibration? = null
            var error: String? = null
            try {
                val source = SettingsStore.load(this).gameSource
                val detector = YoloDetector.forSource(applicationContext, source)
                if (detector == null) {
                    error = "识别模板未就绪"
                } else {
                    detector.load()
                    val result = detector.refineCalibration(bitmap, start)
                    if (result.calibration != start) {
                        refined = result.calibration
                    } else if (result.reason != null) {
                        error = result.reason
                    }
                    detector.release()
                }
            } catch (t: Throwable) {
                error = t.message
            }

            runOnUiThread {
                refining = false
                disable(btnGrab, false)
                disable(btnRefine, false)
                disable(btnReset, false)
                val result = refined
                when {
                    result != null -> {
                        view.applyCalibration(result)
                        renderSaveState(true)
                        setStep("✓", "网格已对齐，点「保存定标」")
                    }
                    error != null -> setStep("!", "自动微调失败：$error；可保留两点直接保存")
                    else -> setStep("!", "检测框不足，无法自动对齐；保留你点的两点")
                }
            }
        }.start()
    }

    private fun disable(target: TextView, disabled: Boolean) {
        target.isEnabled = !disabled
        target.alpha = if (disabled) 0.4f else 1f
    }

    override fun onDestroy() {
        if (fromOverlay) {
            // 从游戏里点「标」进来的：退出定标页就回到游戏，顺手恢复悬浮层，
            // 不然用户还得回主界面再打开一次。
            startService(
                Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_SHOW
                },
            )
        }
        super.onDestroy()
    }

    private fun save() {
        val cal = view.calibration
        if (cal == null) {
            setStep("!", "请先点棋盘左上角与右下角两个交叉点")
            return
        }
        // 定标要绑定到当前选中的游戏：两套棋盘位置不同，各自记一份，
        // 切游戏就不用重新标了。同一游戏内不同页面（对局/测评/残局/关卡）
        // 可以各存一份，分析时会逐份识别、按质量自动择优。
        val source = SettingsStore.load(this).gameSource
        CalibrationStore(this).save(cal.withGame(source))
        Toast.makeText(this, "定标已保存（${source.label}）", Toast.LENGTH_SHORT).show()
        finish()
    }
}
