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
import com.xq.assist.capture.TemplateSet
import com.xq.assist.capture.TemplateDetector
import com.xq.assist.capture.BoardRecognizer
import com.xq.assist.core.Board
import com.xq.assist.core.Pieces

/**
 * 识别自测：把打包的实机截图喂给识别器，报告检出数量/类别分布/耗时/对齐质量。
 *
 * 每个「识别模板已就位」的游戏各测一遍（天天象棋 175 张、JJ 157 张），
 * 所以切到 JJ 出问题时，这里能直接看出是模板缺失、定标缺失，还是
 * 判空/木盘判据配错了。
 *
 * 识别走**真实定标**：模板识别按定标取样，没有定标就没有有意义的检出率，
 * 所以该分辨率下没有定标时会明确 SKIP，而不是用假网格凑一个数字。
 */
class RegressionActivity : Activity() {

    private companion object {
        /** 类别下标 -> 兵种，顺序必须与训练用 data.yaml / TemplateDetector.pieceOf 一致。 */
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
        // 每个已就位的模板集都跑一遍。以前写死只测天天象棋，JJ 那套
        // 157 张模板从来没有自检过 —— 切到 JJ 出问题时完全不知道是模板缺失、
        // 还是判空阈值/木盘判据配错了。
        var anyRan = false
        for (source in GameSource.entries) {
            if (!TemplateSet.available(assets, source)) {
                sb.append("${source.label}：跳过（assets/${source.templateDir}/ 为空）\n\n")
                continue
            }
            anyRan = true
            runSource(source, sb)
        }
        if (!anyRan) sb.append("FAIL 没有任何可用的识别模板\n")
        return sb.toString()
    }

    /**
     * 对一套模板跑自测。
     *
     * 识别一律走**真实定标**（该分辨率下已保存的那份）；没有定标就明确说
     * 「无定标」，不再用假网格凑一个数字 —— 模板识别按定标取样，假网格
     * 测出来的检出率与真实工况无关，只会误导。
     */
    private fun runSource(source: GameSource, sb: StringBuilder) {
        sb.append("=== ${source.label}（${source.templateDir}）===\n")
        val detector = TemplateDetector.forSource(applicationContext, source)
        if (detector == null) {
            sb.append("FAIL 模板加载失败\n\n")
            return
        }
        val loadStart = System.nanoTime()
        val loaded = detector.load()
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        if (!loaded) {
            sb.append("FAIL 模板加载失败：assets/${source.templateDir}/\n\n")
            return
        }
        sb.append("模板 ${detector.templateCount} 张 · 加载 ${loadMs}ms\n")
        if (detector.hasNet) sb.append("兵种 MLP：已加载\n")

        val bitmap = try {
            assets.open(SAMPLE).use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            null
        }
        if (bitmap == null) {
            sb.append("SKIP 缺少样例图 assets/$SAMPLE\n\n")
            detector.release()
            return
        }

        val calibrations = CalibrationStore(this)
            .candidatesFor(source, bitmap.width, bitmap.height)
        if (calibrations.isEmpty()) {
            sb.append("SKIP 该分辨率（${bitmap.width}×${bitmap.height}）下没有定标\n")
            sb.append("     先在「定标」页为该游戏标一次，才能测出真实识别率\n\n")
            bitmap.recycle()
            detector.release()
            return
        }
        val cal = calibrations.first()

        val started = System.nanoTime()
        val recognition = BoardRecognizer.recognize(
            bitmap, cal, detector,
            com.xq.assist.engine.AnalysisSettings.SIDE_AUTO,
            com.xq.assist.engine.AnalysisSettings.SIDE_AUTO,
            checkScene = false,
        )
        val detectMs = (System.nanoTime() - started) / 1_000_000
        val occupied = recognition.occupied()
        if (occupied.isEmpty()) {
            sb.append("FAIL 一个棋子都没识别出来\n")
            sb.append("     模板 ${detector.templateCount} 张、定标 1 份；" +
                "检查模板是否与该游戏画风一致\n\n")
            bitmap.recycle()
            detector.release()
            return
        }

        var scoreSum = 0f
        val counts = IntArray(14)
        for (cell in occupied) {
            val cls = detector.classIndex(cell.piece)
            if (cls in 0..13) counts[cls]++
            scoreSum += cell.confidence
        }
        sb.append("识别 ${occupied.size} 子 · ${detectMs}ms · ")
        sb.append(String.format("平均置信度 %.3f\n", scoreSum / occupied.size))

        // 类别分布：只列有检出的，一行放得下
        val parts = ArrayList<String>(14)
        for (cls in 0..13) {
            if (counts[cls] == 0) continue
            val side = if (cls < 7) Pieces.RED else Pieces.BLACK
            val name = Pieces.pieceName(Pieces.pieceOf(side, CLS_TYPE[cls % 7]))
            parts.add("$name×${counts[cls]}")
        }
        sb.append("分布 ").append(parts.joinToString(" · ")).append('\n')
        sb.append(String.format("对齐均值 %.3f\n", recognition.alignmentMean()))
        sb.append("翻转=${recognition.flipped} · ")
        sb.append("轮走=${if (recognition.sideToMove == Pieces.RED) "红" else "黑"}\n")
        if (recognition.issues.isNotEmpty()) {
            sb.append("issues：${recognition.issues.joinToString("；")}\n")
        }

        // 实时跟随专用判据：JJ 依赖木盘占比，这里顺带确认它真的生效了。
        // 这条曾经是坏的：probeFrame 把 diskRatio 恒置 0，导致 JJ 跟随永远判空。
        val probe = source.probeFrame(bitmap, cal)
        val occupiedOnScreen = (0 until Board.SIZE).count { source.probeOccupied(probe.cells[it]) }
        sb.append("跟随探测有子 $occupiedOnScreen 格")
        if (source.requireWarmDisk) {
            val withDisk = (0 until Board.SIZE).count { probe.cells[it]?.let { c ->
                c.pieceDarkRatio >= source.emptyDarkRatioMax * 0.6f && c.diskRatio >= source.minDiskRatio
            } == true }
            sb.append("（木盘判据命中 $withDisk 格）")
        }
        sb.append('\n')

        // 满盘开局应有 32 子；门槛放到 24，留出误检/漏检余量。
        val pass = occupied.size >= 24
        sb.append(if (pass) "PASS" else "FAIL")
        sb.append(" 判定门槛 24 子（满盘 32 子）\n\n")

        bitmap.recycle()
        detector.release()
    }
}
