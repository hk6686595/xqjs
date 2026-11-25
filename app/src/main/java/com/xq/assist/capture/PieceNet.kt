package com.xq.assist.capture

import android.content.res.AssetManager
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

/**
 * 棋子兵种分类器（PC 端 piece_mlp.npz 的安卓端推理）。
 *
 * 784 → 256 → 128 → 7 的 MLP，输入 28×28 灰度（0..255），输出 7 类兵种。
 * 红黑阵营仍由字色决定，模型只负责「帅/仕/相/马/车/炮/兵」。
 *
 * 权重由 `tools/npz_to_bin.py` 从 PC 端模型转换而来，格式见该脚本。
 * 模型缺失或解析失败时返回 null，识别会自动回退到模板 NCC + 笔画 OCR。
 */
class PieceNet private constructor(
    private val inputSize: Int,
    private val hidden1: Int,
    private val hidden2: Int,
    private val classCount: Int,
    private val temperature: Float,
    private val mean: FloatArray,
    private val std: FloatArray,
    private val w1: FloatArray,
    private val b1: FloatArray,
    private val w2: FloatArray,
    private val b2: FloatArray,
    private val w3: FloatArray,
    private val b3: FloatArray,
    private val classes: IntArray,
) {

    data class Vote(
        val pieceType: Int,
        val confidence: Float,
        val second: Int,
    )

    private class Scratch(hidden1: Int, hidden2: Int, classCount: Int) {
        val hiddenA = FloatArray(hidden1)
        val hiddenB = FloatArray(hidden2)
        val logits = FloatArray(classCount)
    }

    private val scratch = ThreadLocal.withInitial {
        Scratch(hidden1, hidden2, classCount)
    }

    data class Probabilities(
        /** 与 [classes] 一一对应的概率。 */
        val probs: FloatArray,
        val best: Int,
        val second: Int,
    )

    fun predict(patch: FloatArray): Vote? {
        val p = predictProbabilities(patch) ?: return null
        return Vote(classes[p.best], p.probs[p.best], classes[p.second])
    }

    /**
     * 返回完整 7 类概率分布（按 [classes] 顺序）。
     *
     * 融合环节需要完整分布：把 NN 与另外两条证据的概率分布加权平均，
     * 比「各自 top1 的置信度相加」更稳——后者会让两条高度相关的证据
     * （NCC 与 OCR，字典同源）压过独立的 NN，象/马 这类近形字就会翻错。
     */
    fun predictProbabilities(patch: FloatArray): Probabilities? {
        if (patch.size != inputSize) return null
        val s = scratch.get()!!

        // x = (patch / 255 - mean) / std
        // a1 = relu(W1ᵀ x + b1)；W1 为行优先 [input][hidden1]
        val a1 = s.hiddenA
        System.arraycopy(b1, 0, a1, 0, hidden1)
        for (i in 0 until inputSize) {
            val x = (patch[i] / 255f - mean[i]) / std[i]
            if (x == 0f) continue
            val base = i * hidden1
            for (j in 0 until hidden1) {
                a1[j] += x * w1[base + j]
            }
        }
        for (j in 0 until hidden1) {
            if (a1[j] < 0f) a1[j] = 0f
        }

        // a2 = relu(W2ᵀ a1 + b2)；W2 为 [hidden1][hidden2]
        val a2 = s.hiddenB
        System.arraycopy(b2, 0, a2, 0, hidden2)
        for (j in 0 until hidden1) {
            val x = a1[j]
            if (x == 0f) continue
            val base = j * hidden2
            for (k in 0 until hidden2) {
                a2[k] += x * w2[base + k]
            }
        }
        for (k in 0 until hidden2) {
            if (a2[k] < 0f) a2[k] = 0f
        }

        // logits = (W3ᵀ a2 + b3) / temperature
        val logits = s.logits
        System.arraycopy(b3, 0, logits, 0, classCount)
        val invTemp = if (temperature > 0f) 1f / temperature else 1f
        for (k in 0 until hidden2) {
            val x = a2[k]
            if (x == 0f) continue
            val base = k * classCount
            for (c in 0 until classCount) {
                logits[c] += x * w3[base + c]
            }
        }
        var maxLogit = logits[0] * invTemp
        for (c in 1 until classCount) {
            val v = logits[c] * invTemp
            logits[c] = v
            if (v > maxLogit) maxLogit = v
        }
        logits[0] *= invTemp

        // softmax；同时取 top-2，避免排序分配
        var sum = 0f
        for (c in 0 until classCount) {
            val e = exp(logits[c] - maxLogit)
            logits[c] = e
            sum += e
        }
        if (sum <= 0f) return null

        // softmax 结果归一化到 0..1，并留一份给调用方（scratch 会被复用）。
        val probs = FloatArray(classCount)
        for (c in 0 until classCount) probs[c] = logits[c] / sum

        var best = 0
        var second = -1
        for (c in 1 until classCount) {
            when {
                probs[c] > probs[best] -> {
                    second = best
                    best = c
                }
                second < 0 || probs[c] > probs[second] -> second = c
            }
        }
        return Probabilities(
            probs = probs,
            best = best,
            second = if (second >= 0) second else best,
        )
    }

    /** 兵种码（1..7）在概率向量里的下标；模型缺该类时返回 -1。 */
    fun indexOfPieceType(pieceType: Int): Int = classes.indexOf(pieceType)

    companion object {
        private const val MAGIC = "XQMLP1\u0000\u0000"
        private const val ASSET = "piece_mlp.bin"

        /**
         * 从 assets 加载模型；缺失/损坏时返回 null。
         *
         * 模型约 1 MB，只在模板集加载时读一次。
         */
        fun load(assets: AssetManager): PieceNet? {
            return try {
                val bytes = assets.open(ASSET).use { it.readBytes() }
                parse(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN))
            } catch (_: Throwable) {
                null
            }
        }

        private fun parse(buffer: ByteBuffer): PieceNet? {
            val magic = ByteArray(8)
            buffer.get(magic)
            if (String(magic, Charsets.ISO_8859_1) != MAGIC) return null

            val inputSize = buffer.int
            val hidden1 = buffer.int
            val hidden2 = buffer.int
            val classCount = buffer.int
            if (inputSize <= 0 || hidden1 <= 0 || hidden2 <= 0 ||
                classCount <= 0 || classCount > 64
            ) {
                return null
            }
            val temperature = buffer.float

            fun floats(count: Int): FloatArray {
                // 逐个小端读取，避免依赖 asFloatBuffer() 的字节序继承行为。
                return FloatArray(count) { buffer.float }
            }

            val mean = floats(inputSize)
            val std = floats(inputSize)
            val w1 = floats(inputSize * hidden1)
            val b1 = floats(hidden1)
            val w2 = floats(hidden1 * hidden2)
            val b2 = floats(hidden2)
            val w3 = floats(hidden2 * classCount)
            val b3 = floats(classCount)
            val classes = IntArray(classCount) { buffer.get().toInt() and 0xFF }

            return PieceNet(
                inputSize = inputSize,
                hidden1 = hidden1,
                hidden2 = hidden2,
                classCount = classCount,
                temperature = temperature,
                mean = mean,
                std = std,
                w1 = w1,
                b1 = b1,
                w2 = w2,
                b2 = b2,
                w3 = w3,
                b3 = b3,
                classes = classes,
            )
        }
    }
}
