package com.xq.assist.engine

/** UCI 文本行解析（对应 xq/engine/uci_protocol.py）。 */
object Uci {

    data class Info(
        val depth: Int? = null,
        val scoreCp: Int? = null,
        val mateIn: Int? = null,
        val nodes: Long? = null,
        val timeMs: Long? = null,
        val pv: String? = null,
        val multipv: Int = 1,
    )

    private val DEPTH = Regex("\\bdepth\\s+(\\d+)")
    private val SCORE_CP = Regex("\\bscore\\s+cp\\s+(-?\\d+)")
    private val SCORE_MATE = Regex("\\bscore\\s+mate\\s+(-?\\d+)")
    private val NODES = Regex("\\bnodes\\s+(\\d+)")
    private val TIME = Regex("\\btime\\s+(\\d+)")
    private val PV = Regex("\\bpv\\s+(.+)$")
    private val MULTIPV = Regex("\\bmultipv\\s+(\\d+)")

    fun parseIdName(line: String): String? {
        val s = line.trim()
        if (!s.startsWith("id name ")) return null
        return s.removePrefix("id name ").trim().ifEmpty { null }
    }

    fun parseBestMove(line: String): String? {
        val s = line.trim()
        if (s == "nobestmove") return null
        if (!s.startsWith("bestmove")) return null
        val parts = s.split(Regex("\\s+"))
        if (parts.size < 2) return null
        val token = parts[1]
        if (token == "0000" || token == "(none)") return null
        return if (token.length == 4) token else null
    }

    fun parseInfo(line: String): Info? {
        if (!line.startsWith("info")) return null
        if (line.startsWith("info string")) return null

        val depth = DEPTH.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val cp = SCORE_CP.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val mate = SCORE_MATE.find(line)?.groupValues?.get(1)?.toIntOrNull()
        val nodes = NODES.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val time = TIME.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val pv = PV.find(line)?.groupValues?.get(1)?.trim()
        val mpv = MULTIPV.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1

        if (depth == null && cp == null && mate == null &&
            nodes == null && time == null
        ) {
            return null
        }
        return Info(depth, cp, mate, nodes, time, pv, mpv)
    }

    /** 皮卡鱼对非法 FEN 会输出 CRITICAL ERROR 并退出进程。 */
    fun isCriticalError(line: String): Boolean = line.contains("CRITICAL ERROR")

    /** 网络权重缺失时引擎会打印这几行后自行退出。 */
    fun isMissingNetwork(line: String): Boolean =
        line.contains("network file") || line.contains("Network evaluation parameters")
}
