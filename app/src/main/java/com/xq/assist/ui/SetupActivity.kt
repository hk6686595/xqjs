package com.xq.assist.ui

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.xq.assist.capture.Calibration
import com.xq.assist.capture.CalibrationRefiner
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.TemplateSet
import com.xq.assist.engine.SettingsStore
import com.xq.assist.service.ScreenCaptureService

/**
 * 定标页：抓一帧当前画面 → 点左上/右下两个交叉点 →（自动微调）→ 保存。
 *
 * 两点放好后仍可拖动角点微调，网格实时更新。自动微调只在「新点完两点」时
 * 触发；拖动不会触发，避免和手动调整互相覆盖。
 *
 * **保存始终可用**：微调可能跑十几秒，不能把保存按钮一起禁掉，否则用户会
 * 以为定标坏了。
 */
class SetupActivity : Activity() {

    private lateinit var view: CalibrationView
    private lateinit var status: TextView
    private lateinit var btnGrab: Button
    private lateinit var btnSave: Button
    private lateinit var btnRefine: Button
    private lateinit var btnReset: Button
    private lateinit var btnCancelRefine: Button

    private var templates: TemplateSet? = null
    private var refining = false
    private var refineStarted = 0L

    @Volatile
    private var refineCancelled = false

    @Volatile
    private var pickGeneration = 0

    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (!refining) return
            val seconds = ((SystemClock.elapsedRealtime() - refineStarted) / 1000).toInt()
            status.text = "正在自动微调定标… 已用 ${seconds}s（可先保存当前网格）"
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        view = CalibrationView(this)
        view.onCalibrationChanged = { cal, autoRefine ->
            pickGeneration++
            when {
                cal == null -> {
                    ui.removeCallbacks(tick)
                    status.text = "点棋盘【左上角】的交叉点"
                }
                autoRefine -> {
                    status.text = "已选两点，正在自动微调…"
                    refineAsync(cal, pickGeneration)
                }
                else -> {
                    // 手动拖动：停掉耗时提示，后台那次精修的结果会被丢弃
                    ui.removeCallbacks(tick)
                    status.text = "已手动调整；可直接保存，或点「自动微调」重新对齐"
                }
            }
        }

        status = TextView(this).apply {
            text = "正在抓取画面…"
            textSize = 14f
            setTextColor(Color.parseColor("#3A352E"))
            setPadding(24, 12, 24, 12)
        }

        btnGrab = Button(this).apply {
            text = "重新抓取"
            setOnClickListener { capture() }
        }
        btnRefine = Button(this).apply {
            text = "自动微调"
            isEnabled = false
            setOnClickListener {
                val cal = view.calibration ?: return@setOnClickListener
                pickGeneration++
                refineAsync(cal, pickGeneration)
            }
        }
        btnReset = Button(this).apply {
            text = "重选"
            setOnClickListener {
                pickGeneration++
                ui.removeCallbacks(tick)
                view.resetPicks()
                status.text = "点棋盘【左上角】的交叉点"
            }
        }
        btnCancelRefine = Button(this).apply {
            text = "取消微调"
            isEnabled = false
            setOnClickListener {
                refineCancelled = true
                isEnabled = false
                status.text = "正在取消自动微调…（当前网格保持不变）"
            }
        }
        btnSave = Button(this).apply {
            text = "保存定标"
            setOnClickListener { save() }
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnGrab)
            addView(btnRefine)
            addView(btnReset)
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(btnCancelRefine)
            addView(btnSave)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#2B2926"))
            addView(status)
            addView(row)
            addView(row2)
            addView(
                view,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
        }
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        if (view.bitmap == null) capture()
    }

    override fun onDestroy() {
        refineCancelled = true
        pickGeneration++
        ui.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun capture() {
        val service = ScreenCaptureService.instance
        if (service == null) {
            status.text = "请先回主界面点「开始抓屏」并允许录屏"
            return
        }
        status.text = "正在抓取画面…"
        Thread {
            val bmp = service.captureFrame()
            runOnUiThread {
                if (bmp == null) {
                    status.text = "抓帧失败：${service.lastError ?: "未知原因"}"
                } else {
                    view.bitmap = bmp
                    btnRefine.isEnabled = false
                    status.text = "点棋盘【左上角】的交叉点"
                }
            }
        }.start()
    }

    /**
     * 后台自动精修；期间「保存」保持可用，只禁用抓取/微调/重选。
     *
     * 80 组全分辨率识别在手机上约 5–15 秒（PC 版 10–35 秒），所以必须放后台。
     */
    private fun refineAsync(start: Calibration, generation: Int) {
        if (refining) {
            status.text = "已有一次自动微调在进行，请稍候（或直接保存）"
            return
        }
        val bitmap = view.bitmap ?: return
        refining = true
        refineCancelled = false
        refineStarted = SystemClock.elapsedRealtime()
        btnGrab.isEnabled = false
        btnRefine.isEnabled = false
        btnReset.isEnabled = false
        btnCancelRefine.isEnabled = true
        // 保存不禁用：用户随时可以把当前网格定下来
        ui.post(tick)

        Thread {
            var result: CalibrationRefiner.Result? = null
            var error: String? = null
            try {
                val source = SettingsStore.load(this@SetupActivity).gameSource
                val tpl = templates ?: TemplateSet.load(assets, source).also { templates = it }
                result = CalibrationRefiner.refine(
                    image = bitmap,
                    start = start,
                    templates = tpl,
                    source = source,
                    maxSeconds = CalibrationRefiner.DEFAULT_MAX_SECONDS,
                    shouldCancel = {
                        refineCancelled || generation != pickGeneration
                    },
                )
            } catch (t: Throwable) {
                error = t.message
            }

            runOnUiThread {
                refining = false
                ui.removeCallbacks(tick)
                btnGrab.isEnabled = true
                btnRefine.isEnabled = true
                btnReset.isEnabled = true
                btnCancelRefine.isEnabled = false

                // 期间用户重选/拖动/保存过：丢弃这次结果，不要把界面改回去
                if (generation != pickGeneration) return@runOnUiThread

                val r = result
                if (r == null) {
                    status.text = "自动微调失败：${error ?: "未知原因"}；保留你点的两点，可直接保存"
                    return@runOnUiThread
                }
                // 先取到局部变量：r.reason 是跨模块的 public 属性，
                // Kotlin 不允许对它做智能转换（编译器会报 Smart cast impossible）。
                val reason = r.reason
                if (reason == null) {
                    view.applyCalibration(r.calibration)
                    status.text = "自动微调完成，网格已对齐；点「保存定标」"
                } else if (reason.startsWith("已取消")) {
                    status.text = "已取消自动微调；当前网格保持不变，可直接保存"
                } else {
                    // 精修未达标时**绝对不能**改网格：它会收敛到「整体错一行」
                    // 的候选（棋子还在、但都标错行，红帅/黑将随之消失），
                    // 应用后就会表现成「红方死局」。
                    status.text = "自动微调未达标（$reason），保留你点的两点；" +
                        "可直接保存，或重选两点再试"
                }
            }
        }.start()
    }

    private fun save() {
        val cal = view.calibration
        if (cal == null) {
            status.text = "请先点棋盘左上角与右下角两个交叉点"
            return
        }
        // 保存即定稿：作废还在跑的自动微调
        pickGeneration++
        ui.removeCallbacks(tick)
        // 定标要绑定到当前选中的游戏：两套棋盘位置不同，各自记一份，
        // 切游戏就不用重新标了。
        val source = SettingsStore.load(this).gameSource
        CalibrationStore(this).save(cal.withGame(source))
        status.text = "定标已保存（${source.label}）"
        finish()
    }
}
