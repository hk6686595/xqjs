package com.xq.assist.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xq.assist.capture.CalibrationStore
import com.xq.assist.capture.GameSource
import com.xq.assist.capture.YoloDetector
import com.xq.assist.capture.YoloRecognizer
import com.xq.assist.core.Pieces

/**
 * 识别自测：把打包的实机截图喂给 YOLO，报告检出数量/类别分布/耗时/归格质量。
 *
 * 截图放在 `assets/test/`，随包提供；这项自测**不依赖抓屏和定标**，
 * 用来回答「设备上跑的到底是哪一版权重、原生推理是否正常」——
 * 模型没换成功时先看这里，比在游戏里反复点「分」快得多。
 */
class RegressionActivity : Activity() {

    private companion object {
        /** 类别下标 -> 兵种，顺序必须与训练用 data.yaml / YoloDetector.pieceOf 一致。 */
        val CLS_TYPE = intArrayOf(
            Pieces.ROOK, Pieces.HORSE, Pieces.ELEPHANT, Pieces.ADVISOR,
            Pieces.KING, Pieces.CANNON, Pieces.PAWN,
        )

        /** 样例图：一张满盘开局，正常应检出 30 个以上。 */
        const val SAMPLE = "test/sample.jpg"
    }

    private lateinit var output: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        output = TextView(this).apply {
            text = "正在加载模型并跑自测…"
            textSize = 12f
            setTextColor(Palette.INK)
            setTextIsSelectable(true)
            gravity = Gravity.START
            setLineSpacing(Design.dp(this@RegressionActivity, 2f).toFloat(), 1f)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val card = Design.card(this).apply {
            addView(output)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Design.dp(this@RegressionActivity, 16f), 0,
                Design.dp(this@RegressionActivity, 16f), Design.dp(this@RegressionActivity, 24f))
            addView(card)
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Design.dp(this@RegressionActivity, 8f),
                Design.dp(this@RegressionActivity, 8f),
                Design.dp(this@RegressionActivity, 16f),
                Design.dp(this@RegressionActivity, 4f))
            addView(Design.chip(this@RegressionActivity, "‹ 返回").apply {
                setOnClickListener { finish() }
            })
            addView(Design.title(this@RegressionActivity, "识别自测", 18f).apply {
                setPadding(Design.dp(this@RegressionActivity, 12f), 0, 0, 0)
            })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Palette.BG)
            addView(toolbar)
            addView(ScrollView(this@RegressionActivity).apply {
                isFillViewport = true
                addView(content)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ))
        }
        Design.padForSystemBars(root)
        setContentView(root)

        Thread {
            val text = runAll()
            runOnUiThread { output.text = text }
        }.start()
    }

    private fun runAll(): String {
        val sb = StringBuilder()
        // 自测永远针对天天象棋那套模板（样例图就是它），与主界面当前选的
        // 「识别目标」无关——否则切到还没切模板的 JJ 时这里会误报缺模板。
        val source = GameSource.TIAN_TIAN
        val detector = YoloDetector.forSource(applicationContext, source)
        if (detector == null) {
            sb.append("FAIL 识别模板不可用（assets/${source.templateDir}/ 为空）\n")
            return sb.toString()
        }
        val loadStart = System.nanoTime()
        val loaded = detector.load()
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        if (!loaded) {
            sb.append("FAIL 模板加载失败：assets/${source.templateDir}/\n")
            return sb.toString()
        }
        sb.append("模型 ${source.label} · 版本戳 ${YoloDetector.modelStamp()}")
        sb.append(" · 加载 ${loadMs}ms\n")

        val bitmap = try {
            assets.open(SAMPLE).use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            null
        }
        if (bitmap == null) {
            sb.append("SKIP 缺少样例图 assets/$SAMPLE\n")
            detector.release()
            return sb.toString()
        }
        sb.append("样例 $SAMPLE ${bitmap.width}×${bitmap.height}\n\n")

        // ---- 1. 原始识别：不做吸附/归格，回答「模板本身认得准不准」----
        val started = System.nanoTime()
        val raw = detector.detectRaw(bitmap)
        val detectMs = (System.nanoTime() - started) / 1_000_000
        if (raw.isEmpty()) {
            sb.append("FAIL 一个棋子都没识别出来：check assets/${source.templateDir} 是否完整\n")
            bitmap.recycle()
            detector.release()
            return sb.toString()
        }
        var scoreSum = 0f
        val counts = IntArray(14)
        for (box in raw) {
            val cls = box[5].toInt()
            if (cls in 0..13) counts[cls]++
            scoreSum += box[4]
        }
        sb.append("原始识别 ${raw.size} 子 · ${detectMs}ms · ")
        sb.append(String.format("平均置信度 %.3f\n", scoreSum / raw.size))

        // 类别分布：只列有检出的，一行放得下
        val parts = ArrayList<String>(14)
        for (cls in 0..13) {
            if (counts[cls] == 0) continue
            val side = if (cls < 7) Pieces.RED else Pieces.BLACK
            val name = Pieces.pieceName(Pieces.pieceOf(side, CLS_TYPE[cls % 7]))
            parts.add("$name×${counts[cls]}")
        }
        sb.append("分布 ").append(parts.joinToString(" · ")).append("\n\n")

        // ---- 2. 归格：有该游戏的定标时，按真实流程再跑一次 ----
        val calibrations = CalibrationStore(this)
            .candidatesFor(source, bitmap.width, bitmap.height)
        if (calibrations.isEmpty()) {
            sb.append("归格 SKIP（该分辨率下没有定标）\n")
        } else {
            val cal = calibrations.first()
            val detections = detector.detect(bitmap, cal)
            val maxResid = detections.maxOfOrNull { it.residualPx } ?: 0f
            val recognizer = YoloRecognizer.recognize(
                bitmap, cal, detector,
                com.xq.assist.engine.AnalysisSettings.SIDE_AUTO,
                com.xq.assist.engine.AnalysisSettings.SIDE_AUTO,
                checkScene = false,
            )
            sb.append("归格 吸附 ${detections.size}/${raw.size} · ")
            sb.append(String.format("最大偏离 %.1fpx\n", maxResid))
            sb.append("识别 ${recognizer.occupied().size} 子 · ")
            sb.append("翻转=${recognizer.flipped} · ")
            sb.append("轮走=${if (recognizer.sideToMove == Pieces.RED) "红" else "黑"}\n")
            if (recognizer.issues.isNotEmpty()) {
                sb.append("issues：${recognizer.issues.joinToString("；")}\n")
            }
        }
        sb.append('\n')

        // ---- 3. 结论 ----
        // 满盘开局应有 32 子；模板识别的门槛放到 24，留出误检/漏检余量。
        val pass = raw.size >= 24
        sb.append(if (pass) "PASS" else "FAIL")
        sb.append(" 判定门槛 24 子（满盘 32 子）\n")

        bitmap.recycle()
        detector.release()
        return sb.toString()
    }
}
