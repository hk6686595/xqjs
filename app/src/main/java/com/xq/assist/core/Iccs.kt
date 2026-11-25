package com.xq.assist.core

/** ICCS/UCCI 走法串（移植自 xq/core/iccs.py）。 */
object Iccs {
    private const val FILES = "abcdefghi"

    fun toIccs(move: Move): String =
        buildString {
            append(FILES[move.fromX])
            append(9 - move.fromY)
            append(FILES[move.toX])
            append(9 - move.toY)
        }

    fun parse(text: String): Move? {
        if (text.length != 4) return null
        val f1 = FILES.indexOf(text[0])
        val f2 = FILES.indexOf(text[2])
        if (f1 < 0 || f2 < 0) return null
        if (!text[1].isDigit() || !text[3].isDigit()) return null
        val r1 = text[1] - '0'
        val r2 = text[3] - '0'
        if (r1 !in 0..9 || r2 !in 0..9) return null
        return Move.of(f1, 9 - r1, f2, 9 - r2)
    }
}
