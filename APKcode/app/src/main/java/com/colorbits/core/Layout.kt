package com.colorbits.core

/** Distribución de celdas del formato ColorBits v1 (idéntica a HTML/index.html). */
object Layout {
    const val HEADER_BYTES = 30
    const val HEADER_BITS = 240
    val SUPPORTED_BPC = intArrayOf(1, 2, 3, 4, 6, 8)

    /** Celda codificada como y * C + x. */
    fun topHeader(c: Int, r: Int): IntArray {
        val ys = intArrayOf(0, 1, 2, 4, 5, 6, 7)
        return rowsOf(ys, 8, c - 9, c)
    }
    fun bottomHeader(c: Int, r: Int): IntArray {
        val ys = intArrayOf(r - 8, r - 7, r - 6, r - 5, r - 3, r - 2, r - 1)
        return rowsOf(ys, 8, c - 9, c)
    }
    private fun rowsOf(ys: IntArray, x0: Int, x1: Int, c: Int): IntArray {
        val out = IntArray(ys.size * (x1 - x0 + 1)); var k = 0
        for (y in ys) for (x in x0..x1) out[k++] = y * c + x
        return out
    }
    fun leftCalib(c: Int, r: Int) = colsOf(intArrayOf(0, 1, 2, 4, 5, 6, 7), r, c)
    fun rightCalib(c: Int, r: Int) = colsOf(intArrayOf(c - 8, c - 7, c - 6, c - 5, c - 3, c - 2, c - 1), r, c)
    private fun colsOf(xs: IntArray, r: Int, c: Int): IntArray {
        val out = IntArray(xs.size * (r - 16)); var k = 0
        for (y in 8..r - 9) for (x in xs) out[k++] = y * c + x
        return out
    }

    fun palette(bpc: Int): Array<IntArray> {
        val p = 1 shl bpc
        return Array(p) { v ->
            when (bpc) {
                1 -> if (v == 1) intArrayOf(0, 0, 0) else intArrayOf(255, 255, 255)
                2 -> arrayOf(intArrayOf(0, 0, 0), intArrayOf(0, 255, 255), intArrayOf(255, 0, 255), intArrayOf(255, 255, 0))[v]
                3 -> intArrayOf(((v shr 2) and 1) * 255, ((v shr 1) and 1) * 255, (v and 1) * 255)
                4 -> intArrayOf(((v shr 3) and 1) * 255, ((v shr 1) and 3) * 85, (v and 1) * 255)
                6 -> intArrayOf(((v shr 4) and 3) * 85, ((v shr 2) and 3) * 85, (v and 3) * 85)
                8 -> intArrayOf((((v shr 5) and 7) * 255 + 3) / 7, (((v shr 2) and 7) * 255 + 3) / 7, (v and 3) * 85)
                else -> throw IllegalArgumentException("bpc")
            }
        }
    }

    class Block(val n: Int, val e: Int) { val k get() = n - e }

    class Geometry(val n: Int, val d: Int, val blocks: List<Block>) {
        val k = blocks.sumOf { it.k }
        val capacity = k - 4
    }

    fun geometry(c: Int, r: Int, bpc: Int, ecc: Int): Geometry {
        val n = (c - 16) * (r - 16)
        val d = (n.toLong() * bpc / 8).toInt()
        val nb = (d + 254) / 255
        val base = d / nb
        val extra = d - base * nb
        val blocks = ArrayList<Block>(nb)
        for (i in 0 until nb) {
            val len = base + if (i >= nb - extra) 1 else 0
            var e = (len * ecc + 50) / 100
            if (e < 2) e = 2
            if (e % 2 == 1) e++
            blocks.add(Block(len, e))
        }
        return Geometry(n, d, blocks)
    }

    fun validDims(c: Int, r: Int) = c >= 51 && r >= 51 && c % 2 == 1 && r % 2 == 1
}
