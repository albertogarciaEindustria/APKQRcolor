package com.colorbits.core

import java.util.zip.CRC32
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Imagen RGB: pixels en formato 0x??RRGGBB. */
class RgbImage(val width: Int, val height: Int, val pixels: IntArray)

class FrameResult(
    val fileId: Long, val index: Int, val count: Int, val totalLen: Int, val capacity: Int,
    val bpc: Int, val cols: Int, val rows: Int,
    /** null si se pidió omitir (parte ya recibida). */
    val chunk: ByteArray?,
    val corrected: Int,
)

class DecodeOutcome(val frame: FrameResult?, val message: String)

/**
 * Decodificador ColorBits v1. No es thread-safe (reutiliza buffers): usar una instancia por hilo.
 */
class Decoder {
    private class Cand(var x: Double, var y: Double, var module: Double, var count: Int)
    private class Run(val black: Boolean, val start: Int, var len: Int)

    private var w = 0
    private var h = 0
    private var lum = ByteArray(0)
    private var thr = IntArray(0)
    private var bw = 0
    private lateinit var img: RgbImage

    fun decode(image: RgbImage, skip: ((Long, Int) -> Boolean)? = null): DecodeOutcome {
        img = image
        prepare()
        val cands = findFinders()
        if (cands.size < 4) return DecodeOutcome(null, "Marcas de esquina detectadas: ${cands.size}/4")
        val quads = selectQuads(cands)
        if (quads.isEmpty()) return DecodeOutcome(null, "No se forma el recuadro de 4 marcas")
        var last = "No se pudo leer la cabecera"
        for (q in quads) {
            for (mirror in 0..1) {
                val p = if (mirror == 0) q else arrayOf(q[0], q[3], q[2], q[1])
                val r = tryQuad(p, skip) ?: continue
                if (r.frame != null) return r
                last = r.message
            }
        }
        return DecodeOutcome(null, last)
    }

    // ------------------------------------------------------------ binarización
    private fun prepare() {
        w = img.width; h = img.height
        val size = w * h
        if (lum.size < size) lum = ByteArray(size)
        bw = (w + 7) shr 3
        val bh = (h + 7) shr 3
        val bsum = IntArray(bw * bh)
        val px = img.pixels
        for (y in 0 until h) {
            val rowOff = y * w
            val bRow = (y shr 3) * bw
            for (x in 0 until w) {
                val p = px[rowOff + x]
                val l = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8
                lum[rowOff + x] = l.toByte()
                bsum[bRow + (x shr 3)] += l
            }
        }
        val integ = LongArray((bw + 1) * (bh + 1))
        for (by in 0 until bh) {
            var rowSum = 0L
            val ch = min(8, h - by * 8)
            for (bx in 0 until bw) {
                val cw = min(8, w - bx * 8)
                rowSum += bsum[by * bw + bx] / (cw * ch)
                integ[(by + 1) * (bw + 1) + bx + 1] = integ[by * (bw + 1) + bx + 1] + rowSum
            }
        }
        val rad = max(2, max(bw, bh) / 16)
        if (thr.size < bw * bh) thr = IntArray(bw * bh)
        for (by in 0 until bh) {
            val y0 = max(0, by - rad); val y1 = min(bh - 1, by + rad)
            for (bx in 0 until bw) {
                val x0 = max(0, bx - rad); val x1 = min(bw - 1, bx + rad)
                val s = integ[(y1 + 1) * (bw + 1) + x1 + 1] - integ[y0 * (bw + 1) + x1 + 1] -
                        integ[(y1 + 1) * (bw + 1) + x0] + integ[y0 * (bw + 1) + x0]
                val mean = (s / ((y1 - y0 + 1) * (x1 - x0 + 1))).toInt()
                thr[by * bw + bx] = mean - max(8, mean / 10)
            }
        }
    }

    private fun black(x: Int, y: Int): Boolean =
        (lum[y * w + x].toInt() and 255) < thr[(y shr 3) * bw + (x shr 3)]

    // ------------------------------------------------------------ marcas de esquina
    private fun findFinders(): List<Cand> {
        val cands = ArrayList<Cand>()
        val step = if (h > 2400) 2 else 1
        val sc = IntArray(5)
        var y = step - 1
        while (y < h) {
            sc.fill(0)
            var state = 0
            var x = 0
            while (x < w) {
                if (black(x, y)) {
                    if (state and 1 == 1) state++
                    sc[state]++
                } else {
                    if (state and 1 == 0) {
                        if (state == 4) {
                            if (crossOk(sc) && handleCenter(sc, y, x, cands)) {
                                sc.fill(0); state = 0
                            } else {
                                sc[0] = sc[2]; sc[1] = sc[3]; sc[2] = sc[4]; sc[3] = 1; sc[4] = 0; state = 3
                            }
                        } else {
                            state++; sc[state]++
                        }
                    } else sc[state]++
                }
                x++
            }
            if (state == 4 && crossOk(sc)) handleCenter(sc, y, w, cands)
            y += step
        }
        val good = cands.filter { it.count >= 2 }
        return if (good.size >= 4) good else cands
    }

    private fun crossOk(sc: IntArray): Boolean {
        var total = 0
        for (c in sc) { if (c == 0) return false; total += c }
        if (total < 7) return false
        val m = total / 7.0
        val v = m / 2.0
        return abs(m - sc[0]) < v && abs(m - sc[1]) < v && abs(3 * m - sc[2]) < 3 * v &&
                abs(m - sc[3]) < v && abs(m - sc[4]) < v
    }

    private fun centerFromEnd(sc: IntArray, end: Int) = end - sc[4] - sc[3] - sc[2] / 2.0

    private fun handleCenter(sc: IntArray, row: Int, end: Int, cands: MutableList<Cand>): Boolean {
        val total = sc.sum()
        val cx0 = centerFromEnd(sc, end)
        val cy = crossVertical(row, cx0.toInt(), sc[2], total)
        if (cy.isNaN()) return false
        val cx = crossHorizontal(cx0.toInt(), cy.toInt(), sc[2], total)
        if (cx.isNaN()) return false
        val module = total / 7.0
        for (c in cands) {
            if (abs(cy - c.y) <= module && abs(cx - c.x) <= module &&
                (abs(module - c.module) <= 1.0 || abs(module - c.module) <= c.module)) {
                val n = c.count
                c.x = (c.x * n + cx) / (n + 1); c.y = (c.y * n + cy) / (n + 1)
                c.module = (c.module * n + module) / (n + 1); c.count = n + 1
                return true
            }
        }
        cands.add(Cand(cx, cy, module, 1))
        return true
    }

    private fun crossVertical(startY: Int, x: Int, maxCount: Int, origTotal: Int): Double {
        if (x < 0 || x >= w) return Double.NaN
        val c = IntArray(5)
        var y = startY
        while (y >= 0 && black(x, y)) { c[2]++; y-- }
        if (y < 0) return Double.NaN
        while (y >= 0 && !black(x, y) && c[1] <= maxCount) { c[1]++; y-- }
        if (y < 0 || c[1] > maxCount) return Double.NaN
        while (y >= 0 && black(x, y) && c[0] <= maxCount) { c[0]++; y-- }
        if (c[0] > maxCount) return Double.NaN
        y = startY + 1
        while (y < h && black(x, y)) { c[2]++; y++ }
        if (y == h) return Double.NaN
        while (y < h && !black(x, y) && c[3] < maxCount) { c[3]++; y++ }
        if (y == h || c[3] >= maxCount) return Double.NaN
        while (y < h && black(x, y) && c[4] < maxCount) { c[4]++; y++ }
        if (c[4] >= maxCount) return Double.NaN
        val total = c.sum()
        if (5 * abs(total - origTotal) >= 2 * origTotal) return Double.NaN
        return if (crossOk(c)) centerFromEnd(c, y) else Double.NaN
    }

    private fun crossHorizontal(startX: Int, y: Int, maxCount: Int, origTotal: Int): Double {
        if (y < 0 || y >= h) return Double.NaN
        val c = IntArray(5)
        var x = startX
        while (x >= 0 && black(x, y)) { c[2]++; x-- }
        if (x < 0) return Double.NaN
        while (x >= 0 && !black(x, y) && c[1] <= maxCount) { c[1]++; x-- }
        if (x < 0 || c[1] > maxCount) return Double.NaN
        while (x >= 0 && black(x, y) && c[0] <= maxCount) { c[0]++; x-- }
        if (c[0] > maxCount) return Double.NaN
        x = startX + 1
        while (x < w && black(x, y)) { c[2]++; x++ }
        if (x == w) return Double.NaN
        while (x < w && !black(x, y) && c[3] < maxCount) { c[3]++; x++ }
        if (x == w || c[3] >= maxCount) return Double.NaN
        while (x < w && black(x, y) && c[4] < maxCount) { c[4]++; x++ }
        if (c[4] >= maxCount) return Double.NaN
        val total = c.sum()
        if (5 * abs(total - origTotal) >= origTotal) return Double.NaN
        return if (crossOk(c)) centerFromEnd(c, x) else Double.NaN
    }

    /** Combinaciones de 4 marcas convexas, ordenadas en sentido horario, de mayor a menor área. */
    private fun selectQuads(all: List<Cand>): List<Array<Cand>> {
        val c = all.sortedByDescending { it.count }.take(12)
        val res = ArrayList<Pair<Double, Array<Cand>>>()
        val n = c.size
        for (a in 0 until n) for (b in a + 1 until n) for (d in b + 1 until n) for (e in d + 1 until n) {
            val q = arrayOf(c[a], c[b], c[d], c[e])
            val mMin = q.minOf { it.module }; val mMax = q.maxOf { it.module }
            if (mMax > 2.5 * mMin) continue
            val cx = q.sumOf { it.x } / 4; val cy = q.sumOf { it.y } / 4
            q.sortBy { atan2(it.y - cy, it.x - cx) }
            var sign = 0; var ok = true; var area = 0.0
            val mAvg = q.sumOf { it.module } / 4
            for (i in 0 until 4) {
                val p0 = q[i]; val p1 = q[(i + 1) % 4]; val p2 = q[(i + 2) % 4]
                val cr = (p1.x - p0.x) * (p2.y - p1.y) - (p1.y - p0.y) * (p2.x - p1.x)
                val s = if (cr > 0) 1 else -1
                if (sign == 0) sign = s else if (s != sign) ok = false
                if (hypot(p1.x - p0.x, p1.y - p0.y) < 20 * mAvg) ok = false
                area += p0.x * p1.y - p1.x * p0.y
            }
            if (!ok) continue
            res.add(abs(area) / 2 to q)
        }
        return res.sortedByDescending { it.first }.take(3).map { it.second }
    }

    // ------------------------------------------------------------ líneas de sincronía
    /** Puntos de transición blanco/negro sobre la recta entre dos centros de marca. */
    private fun sideTransitions(a: Cand, b: Cand): List<DoubleArray>? {
        val dx = b.x - a.x; val dy = b.y - a.y
        val len = hypot(dx, dy)
        val ns = max(2, (len * 2).toInt())
        val module = (a.module + b.module) / 2
        val minRun = max(1, (0.7 * module).roundToInt())
        val runs = ArrayList<Run>()
        for (s in 0..ns) {
            val x = (a.x + dx * s / ns).toInt().coerceIn(0, w - 1)
            val y = (a.y + dy * s / ns).toInt().coerceIn(0, h - 1)
            val bl = black(x, y)
            if (runs.isNotEmpty() && runs.last().black == bl) runs.last().len++ else runs.add(Run(bl, s, 1))
        }
        while (true) {
            var mi = -1
            for (i in 1 until runs.size - 1) if (runs[i].len < minRun && (mi < 0 || runs[i].len < runs[mi].len)) mi = i
            if (mi < 0) break
            val merged = Run(runs[mi - 1].black, runs[mi - 1].start, runs[mi - 1].len + runs[mi].len + runs[mi + 1].len)
            runs.subList(mi - 1, mi + 2).clear()
            runs.add(mi - 1, merged)
        }
        if (runs.size < 3 || !runs.first().black || !runs.last().black) return null
        val out = ArrayList<DoubleArray>(runs.size)
        for (i in 1 until runs.size) {
            val t = (runs[i].start - 0.5) / ns
            out.add(doubleArrayOf(a.x + dx * t, a.y + dy * t))
        }
        return out
    }

    private fun tryQuad(p: Array<Cand>, skip: ((Long, Int) -> Boolean)?): DecodeOutcome? {
        val trans = Array(4) { sideTransitions(p[it], p[(it + 1) % 4]) }
        val module = p.sumOf { it.module } / 4
        var lastMsg: DecodeOutcome? = null
        for (rot in 0 until 4) {
            val q = Array(4) { p[(it + rot) % 4] }
            val top = trans[rot]; val right = trans[(rot + 1) % 4]
            val bottom = trans[(rot + 2) % 4]; val left = trans[(rot + 3) % 4]
            val cs = listOfNotNull(top?.size?.plus(9), bottom?.size?.plus(9)).filter { it >= 51 && it % 2 == 1 }.distinct()
            val rs = listOfNotNull(right?.size?.plus(9), left?.size?.plus(9)).filter { it >= 51 && it % 2 == 1 }.distinct()
            for (c in cs) for (r in rs) {
                val src = ArrayList<DoubleArray>(); val dst = ArrayList<DoubleArray>()
                val corner = arrayOf(doubleArrayOf(3.5, 3.5), doubleArrayOf(c - 3.5, 3.5), doubleArrayOf(c - 3.5, r - 3.5), doubleArrayOf(3.5, r - 3.5))
                for (k in 0 until 4) { src.add(corner[k]); dst.add(doubleArrayOf(q[k].x, q[k].y)) }
                if (top != null && top.size + 9 == c) top.forEachIndexed { j, pt -> src.add(doubleArrayOf(5.0 + j, 3.5)); dst.add(pt) }
                if (right != null && right.size + 9 == r) right.forEachIndexed { j, pt -> src.add(doubleArrayOf(c - 3.5, 5.0 + j)); dst.add(pt) }
                if (bottom != null && bottom.size + 9 == c) bottom.forEachIndexed { j, pt -> src.add(doubleArrayOf(c - 5.0 - j, r - 3.5)); dst.add(pt) }
                if (left != null && left.size + 9 == r) left.forEachIndexed { j, pt -> src.add(doubleArrayOf(3.5, r - 5.0 - j)); dst.add(pt) }
                var hg = Homography.fit(src, dst) ?: continue
                // descartar puntos atípicos y reajustar
                val lim = max(1.0, 0.35 * module)
                val keepS = ArrayList<DoubleArray>(); val keepD = ArrayList<DoubleArray>()
                for (i in src.indices) {
                    val ex = hg.mapX(src[i][0], src[i][1]) - dst[i][0]
                    val ey = hg.mapY(src[i][0], src[i][1]) - dst[i][1]
                    if (i < 4 || hypot(ex, ey) <= lim) { keepS.add(src[i]); keepD.add(dst[i]) }
                }
                if (keepS.size < src.size) hg = Homography.fit(keepS, keepD) ?: hg
                val out = readFrame(hg, c, r, module, skip)
                if (out != null) {
                    if (out.frame != null) return out
                    lastMsg = out
                }
            }
        }
        return lastMsg
    }

    // ------------------------------------------------------------ lectura de celdas
    private val rgbTmp = IntArray(3)

    private fun sample(hg: Homography, cx: Int, cy: Int, rad: Int): IntArray {
        val fx = hg.mapX(cx + 0.5, cy + 0.5); val fy = hg.mapY(cx + 0.5, cy + 0.5)
        val ix = floor(fx).toInt(); val iy = floor(fy).toInt()
        var r = 0; var g = 0; var b = 0; var n = 0
        val px = img.pixels
        for (yy in iy - rad..iy + rad) {
            if (yy < 0 || yy >= h) continue
            for (xx in ix - rad..ix + rad) {
                if (xx < 0 || xx >= w) continue
                val p = px[yy * w + xx]
                r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255; n++
            }
        }
        if (n == 0) { rgbTmp[0] = 128; rgbTmp[1] = 128; rgbTmp[2] = 128 } else { rgbTmp[0] = r / n; rgbTmp[1] = g / n; rgbTmp[2] = b / n }
        return rgbTmp
    }

    private fun lumOf(c: IntArray) = (c[0] * 77 + c[1] * 150 + c[2] * 29) shr 8

    /** null = la cabecera no es válida con esta orientación. */
    private fun readFrame(hg: Homography, c: Int, r: Int, module: Double, skip: ((Long, Int) -> Boolean)?): DecodeOutcome? {
        val rad = (module * 0.22).toInt().coerceIn(0, 3)
        // Referencias blanco/negro con las líneas de sincronía
        var bs = 0.0; var bn = 0; var ws = 0.0; var wn = 0
        for (x in 8..c - 9) for (y in intArrayOf(3, r - 4)) {
            val l = lumOf(sample(hg, x, y, rad))
            if ((x - 8) % 2 == 0) { bs += l; bn++ } else { ws += l; wn++ }
        }
        val bAvg = bs / bn; val wAvg = ws / wn
        val range = wAvg - bAvg
        if (range < 15) return null
        val th = (bAvg + wAvg) / 2
        val accT = DoubleArray(Layout.HEADER_BITS); val accB = DoubleArray(Layout.HEADER_BITS)
        Layout.topHeader(c, r).forEachIndexed { k, cell -> accT[k % Layout.HEADER_BITS] += (th - lumOf(sample(hg, cell % c, cell / c, rad))) / range }
        Layout.bottomHeader(c, r).forEachIndexed { k, cell -> accB[k % Layout.HEADER_BITS] += (th - lumOf(sample(hg, cell % c, cell / c, rad))) / range }
        val hdr = parseHeader(DoubleArray(Layout.HEADER_BITS) { accT[it] + accB[it] }, c, r)
            ?: parseHeader(accT, c, r) ?: parseHeader(accB, c, r) ?: return null

        val bpc = hdr[0]; val ecc = hdr[1]
        val fileId = hdr[2].toLong() and 0xFFFFFFFFL
        val idx = hdr[3]; val count = hdr[4]; val total = hdr[5]; val cap = hdr[6]
        if (skip != null && skip(fileId, idx)) {
            return DecodeOutcome(FrameResult(fileId, idx, count, total, cap, bpc, c, r, null, 0), "Parte ${idx + 1}/$count (ya recibida)")
        }
        val geo = Layout.geometry(c, r, bpc, ecc)

        // Calibración de color (franjas izquierda/derecha, mitad superior/inferior)
        val pal = Layout.palette(bpc)
        val pn = pal.size
        val sums = Array(4) { DoubleArray(pn * 3) }
        val cnts = Array(4) { IntArray(pn) }
        var yTopSum = 0.0; var yTopN = 0; var yBotSum = 0.0; var yBotN = 0
        for (band in 0..1) {
            val cells = if (band == 0) Layout.leftCalib(c, r) else Layout.rightCalib(c, r)
            cells.forEachIndexed { k, cell ->
                val y = cell / c
                val half = if (y < r / 2) 0 else 1
                if (band == 0) { if (half == 0) { yTopSum += y + 0.5; yTopN++ } else { yBotSum += y + 0.5; yBotN++ } }
                val s = sample(hg, cell % c, y, rad)
                val si = band * 2 + half
                val col = k % pn
                val acc: DoubleArray = sums[si]
                acc[col * 3] = acc[col * 3] + s[0].toDouble()
                acc[col * 3 + 1] = acc[col * 3 + 1] + s[1].toDouble()
                acc[col * 3 + 2] = acc[col * 3 + 2] + s[2].toDouble()
                cnts[si][col]++
            }
        }
        val cent = Array(4) { DoubleArray(pn * 3) }
        for (col in 0 until pn) for (si in 0 until 4) {
            val band = si / 2
            var n = cnts[si][col].toDouble()
            var r0 = sums[si][col * 3]; var g0 = sums[si][col * 3 + 1]; var b0 = sums[si][col * 3 + 2]
            if (n == 0.0) { // usar la otra mitad de la misma franja
                val o = band * 2 + (1 - si % 2)
                n = cnts[o][col].toDouble(); r0 = sums[o][col * 3]; g0 = sums[o][col * 3 + 1]; b0 = sums[o][col * 3 + 2]
            }
            if (n == 0.0) { n = 1.0; r0 = pal[col][0].toDouble(); g0 = pal[col][1].toDouble(); b0 = pal[col][2].toDouble() }
            cent[si][col * 3] = r0 / n; cent[si][col * 3 + 1] = g0 / n; cent[si][col * 3 + 2] = b0 / n
        }
        val yTop = if (yTopN > 0) yTopSum / yTopN else r / 4.0
        val yBot = if (yBotN > 0) yBotSum / yBotN else 3 * r / 4.0

        // Lectura de datos
        val stream = ByteArray(geo.d)
        val totalBits = geo.d * 8
        val leftRow = DoubleArray(pn * 3); val rightRow = DoubleArray(pn * 3); val ref = DoubleArray(pn * 3)
        var cellI = 0
        for (y in 8..r - 9) {
            val v = (((y + 0.5) - yTop) / (yBot - yTop)).coerceIn(0.0, 1.0)
            for (i in 0 until pn * 3) {
                leftRow[i] = cent[0][i] * (1 - v) + cent[1][i] * v
                rightRow[i] = cent[2][i] * (1 - v) + cent[3][i] * v
            }
            for (x in 8..c - 9) {
                val u = (((x + 0.5) - 4.0) / (c - 8.0)).coerceIn(0.0, 1.0)
                for (i in 0 until pn * 3) ref[i] = leftRow[i] * (1 - u) + rightRow[i] * u
                val s = sample(hg, x, y, rad)
                val sr = s[0].toDouble(); val sg = s[1].toDouble(); val sb = s[2].toDouble()
                var best = 0; var bestD = Double.MAX_VALUE
                for (col in 0 until pn) {
                    val dr = sr - ref[col * 3]; val dg = sg - ref[col * 3 + 1]; val db = sb - ref[col * 3 + 2]
                    val d = dr * dr + dg * dg + db * db
                    if (d < bestD) { bestD = d; best = col }
                }
                for (j in 0 until bpc) {
                    val bit = cellI * bpc + j
                    if (bit < totalBits && (best shr (bpc - 1 - j)) and 1 == 1) {
                        stream[bit shr 3] = (stream[bit shr 3].toInt() or (0x80 ushr (bit and 7))).toByte()
                    }
                }
                cellI++
            }
        }

        // Desintercalado + Reed-Solomon
        val blocks = geo.blocks
        val cws = Array(blocks.size) { IntArray(blocks[it].n) }
        val maxN = blocks.maxOf { it.n }
        var p = 0
        for (j in 0 until maxN) for (i in blocks.indices) if (j < blocks[i].n) cws[i][j] = stream[p++].toInt() and 255
        val payload = ByteArray(geo.k)
        var off = 0; var corrected = 0
        for (i in blocks.indices) {
            val res = ReedSolomon.decode(cws[i], blocks[i].e)
                ?: return DecodeOutcome(null, "Parte ${idx + 1}/$count: demasiados errores de color (bloque ${i + 1}/${blocks.size})")
            corrected += res.corrected
            for (b in res.data) payload[off++] = b.toByte()
        }
        val chunkLen = min(cap, total - idx * cap)
        if (chunkLen <= 0) return DecodeOutcome(null, "Cabecera incoherente")
        val chunk = payload.copyOfRange(4, 4 + chunkLen)
        val crc = CRC32().apply { update(chunk) }.value
        val want = ((payload[0].toLong() and 255) shl 24) or ((payload[1].toLong() and 255) shl 16) or
                ((payload[2].toLong() and 255) shl 8) or (payload[3].toLong() and 255)
        if (crc != want) return DecodeOutcome(null, "Parte ${idx + 1}/$count: CRC incorrecto")
        return DecodeOutcome(FrameResult(fileId, idx, count, total, cap, bpc, c, r, chunk, corrected),
            "Parte ${idx + 1}/$count leída ($corrected bytes corregidos)")
    }

    /** Devuelve [bpc, ecc, fileId, idx, count, totalLen, capacity] o null. */
    private fun parseHeader(acc: DoubleArray, c: Int, r: Int): IntArray? {
        val b = ByteArray(Layout.HEADER_BYTES)
        for (i in 0 until Layout.HEADER_BITS) if (acc[i] > 0) b[i shr 3] = (b[i shr 3].toInt() or (0x80 ushr (i and 7))).toByte()
        fun u8(i: Int) = b[i].toInt() and 255
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int) = (u8(i) shl 24) or (u8(i + 1) shl 16) or (u8(i + 2) shl 8) or u8(i + 3)
        if (u8(0) != 0x43 || u8(1) != 0x42 || u8(2) != 1) return null
        val crc = CRC32().apply { update(b, 0, 26) }.value
        if (crc != (u32(26).toLong() and 0xFFFFFFFFL)) return null
        val bpc = u8(3); val ecc = u8(4)
        if (bpc !in Layout.SUPPORTED_BPC || ecc > 90) return null
        if (u16(6) != c || u16(8) != r) return null
        val idx = u16(14); val count = u16(16); val total = u32(18); val cap = u32(22)
        if (count == 0 || idx >= count || total <= 0) return null
        if (Layout.geometry(c, r, bpc, ecc).capacity != cap) return null
        return intArrayOf(bpc, ecc, u32(10), idx, count, total, cap)
    }
}
