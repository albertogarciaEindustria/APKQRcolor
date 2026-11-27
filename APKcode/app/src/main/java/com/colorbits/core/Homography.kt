package com.colorbits.core

import kotlin.math.abs
import kotlin.math.sqrt

/** Transformación proyectiva celda → píxel. */
class Homography(private val m: DoubleArray) {
    fun mapX(x: Double, y: Double): Double = (m[0] * x + m[1] * y + m[2]) / (m[6] * x + m[7] * y + m[8])
    fun mapY(x: Double, y: Double): Double = (m[3] * x + m[4] * y + m[5]) / (m[6] * x + m[7] * y + m[8])

    companion object {
        /** Ajuste por mínimos cuadrados (DLT normalizado). src = celdas, dst = píxeles. */
        fun fit(src: List<DoubleArray>, dst: List<DoubleArray>): Homography? {
            val n = src.size
            if (n < 4) return null
            val ns = normalizer(src)
            val nd = normalizer(dst)
            val ata = Array(8) { DoubleArray(8) }
            val atb = DoubleArray(8)
            val r1 = DoubleArray(8)
            val r2 = DoubleArray(8)
            for (i in 0 until n) {
                val sx = (src[i][0] - ns[0]) * ns[2]; val sy = (src[i][1] - ns[1]) * ns[2]
                val dx = (dst[i][0] - nd[0]) * nd[2]; val dy = (dst[i][1] - nd[1]) * nd[2]
                r1[0] = sx; r1[1] = sy; r1[2] = 1.0; r1[3] = 0.0; r1[4] = 0.0; r1[5] = 0.0; r1[6] = -sx * dx; r1[7] = -sy * dx
                r2[0] = 0.0; r2[1] = 0.0; r2[2] = 0.0; r2[3] = sx; r2[4] = sy; r2[5] = 1.0; r2[6] = -sx * dy; r2[7] = -sy * dy
                for (a in 0 until 8) {
                    atb[a] += r1[a] * dx + r2[a] * dy
                    for (b in 0 until 8) ata[a][b] += r1[a] * r1[b] + r2[a] * r2[b]
                }
            }
            val h = solve(ata, atb) ?: return null
            val hn = doubleArrayOf(h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7], 1.0)
            val ts = doubleArrayOf(ns[2], 0.0, -ns[2] * ns[0], 0.0, ns[2], -ns[2] * ns[1], 0.0, 0.0, 1.0)
            val tdInv = doubleArrayOf(1 / nd[2], 0.0, nd[0], 0.0, 1 / nd[2], nd[1], 0.0, 0.0, 1.0)
            return Homography(mul(tdInv, mul(hn, ts)))
        }

        private fun normalizer(p: List<DoubleArray>): DoubleArray {
            var mx = 0.0; var my = 0.0
            for (q in p) { mx += q[0]; my += q[1] }
            mx /= p.size; my /= p.size
            var d = 0.0
            for (q in p) d += sqrt((q[0] - mx) * (q[0] - mx) + (q[1] - my) * (q[1] - my))
            d /= p.size
            return doubleArrayOf(mx, my, if (d > 1e-9) sqrt(2.0) / d else 1.0)
        }

        private fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
            val r = DoubleArray(9)
            for (i in 0 until 3) for (j in 0 until 3) {
                var s = 0.0
                for (k in 0 until 3) s += a[i * 3 + k] * b[k * 3 + j]
                r[i * 3 + j] = s
            }
            return r
        }

        private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
            val n = b.size
            val m = Array(n) { i -> DoubleArray(n + 1).also { row -> System.arraycopy(a[i], 0, row, 0, n); row[n] = b[i] } }
            for (col in 0 until n) {
                var piv = col
                for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
                if (abs(m[piv][col]) < 1e-12) return null
                val t = m[piv]; m[piv] = m[col]; m[col] = t
                for (r in 0 until n) if (r != col) {
                    val f = m[r][col] / m[col][col]
                    if (f != 0.0) for (c in col..n) m[r][c] -= f * m[col][c]
                }
            }
            return DoubleArray(n) { m[it][n] / m[it][it] }
        }
    }
}
