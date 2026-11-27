package com.colorbits.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.floor
import kotlin.math.pow

class DecoderTest {

    private val fixtures: File = File(javaClass.classLoader!!.getResource("fixtures")!!.toURI())

    private fun load(f: File): RgbImage {
        // javax.imageio no está en android.jar: se usa por reflexión (existe en el JDK de las pruebas)
        val bi = Class.forName("javax.imageio.ImageIO").getMethod("read", File::class.java).invoke(null, f)!!
        val w = bi.javaClass.getMethod("getWidth").invoke(bi) as Int
        val h = bi.javaClass.getMethod("getHeight").invoke(bi) as Int
        val px = IntArray(w * h)
        bi.javaClass.getMethod("getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(bi, 0, 0, w, h, px, 0, w)
        return RgbImage(w, h, px)
    }

    private fun frames(case: String) = File(fixtures, case).listFiles()!!.filter { it.name.endsWith(".png") }.sortedBy { it.name }

    private fun checkCase(case: String, transform: (RgbImage, Int) -> RgbImage = { i, _ -> i }) {
        val dir = File(fixtures, case)
        val meta = File(dir, "meta.txt").readLines(Charsets.UTF_8)
        val original = File(dir, "original.bin").readBytes()
        val asm = Assembler()
        val dec = Decoder()
        frames(case).forEachIndexed { n, f ->
            val out = dec.decode(transform(load(f), n))
            assertNotNull("$case ${f.name}: ${out.message}", out.frame)
            println("$case ${f.name}: ${out.message}")
            asm.add(out.frame!!)
        }
        assertTrue("$case incompleto: faltan ${asm.missing()}", asm.complete)
        val file = Container.open(asm.assemble(), meta[1])
        assertEquals(meta[0], file.name)
        assertArrayEquals(original, file.data)
    }

    @Test fun rsRoundTrip() {
        val rnd = Random(1)
        repeat(200) {
            val k = 20 + rnd.nextInt(200); val e = 2 * (1 + rnd.nextInt(30))
            if (k + e > 255) return@repeat
            val msg = IntArray(k) { rnd.nextInt(256) }
            val cw = msg + ReedSolomon.parity(msg, e)
            val nErr = rnd.nextInt(e / 2 + 1)
            val pos = (0 until cw.size).shuffled(rnd).take(nErr)
            for (p in pos) cw[p] = cw[p] xor (1 + rnd.nextInt(255))
            val res = ReedSolomon.decode(cw, e)
            assertNotNull(res)
            assertArrayEquals(msg, res!!.data)
            assertEquals(nErr, res.corrected)
        }
    }

    @Test fun cleanBpc3Multi() = checkCase("a_bpc3_multi")
    @Test fun cleanBpc6Gzip() = checkCase("b_bpc6_gzip")
    @Test fun cleanBpc8() = checkCase("c_bpc8")
    @Test fun cleanBpc1() = checkCase("d_bpc1")
    @Test fun cleanBpc2() = checkCase("e_bpc2")
    @Test fun cleanBpc4() = checkCase("f_bpc4")

    @Test fun rotated90() = checkCase("c_bpc8") { img, _ -> rotate90(img) }
    @Test fun rotated180() = checkCase("a_bpc3_multi") { img, _ -> rotate90(rotate90(img)) }
    @Test fun mirrored() = checkCase("e_bpc2") { img, _ -> mirror(img) }

    @Test fun cameraBpc3() = checkCase("a_bpc3_multi") { img, n -> camera(img, n, 1.35) }
    @Test fun cameraBpc1() = checkCase("d_bpc1") { img, n -> camera(img, n, 1.3) }
    @Test fun cameraBpc2() = checkCase("e_bpc2") { img, n -> camera(img, n, 1.4) }
    @Test fun cameraBpc4() = checkCase("f_bpc4") { img, n -> camera(img, n, 1.6) }

    // ---------------------------------------------------------------- simulación

    private fun rotate90(s: RgbImage): RgbImage {
        val o = IntArray(s.pixels.size)
        for (y in 0 until s.height) for (x in 0 until s.width) o[x * s.height + (s.height - 1 - y)] = s.pixels[y * s.width + x]
        return RgbImage(s.height, s.width, o)
    }

    private fun mirror(s: RgbImage): RgbImage {
        val o = IntArray(s.pixels.size)
        for (y in 0 until s.height) for (x in 0 until s.width) o[y * s.width + (s.width - 1 - x)] = s.pixels[y * s.width + x]
        return RgbImage(s.width, s.height, o)
    }

    /** Perspectiva + desenfoque + cruce de canales + gamma + viñeteo + ruido. */
    private fun camera(s: RgbImage, seed: Int, scale: Double): RgbImage {
        val ow = (s.width * scale).toInt(); val oh = (s.height * scale).toInt()
        val rnd = Random(seed * 31L + 7)
        fun j() = (rnd.nextDouble() - 0.5) * 0.06
        val dst = listOf(
            doubleArrayOf(ow * (0.10 + j()), oh * (0.08 + j())), doubleArrayOf(ow * (0.92 + j()), oh * (0.14 + j())),
            doubleArrayOf(ow * (0.86 + j()), oh * (0.93 + j())), doubleArrayOf(ow * (0.06 + j()), oh * (0.86 + j())))
        val src = listOf(doubleArrayOf(0.0, 0.0), doubleArrayOf(s.width.toDouble(), 0.0),
            doubleArrayOf(s.width.toDouble(), s.height.toDouble()), doubleArrayOf(0.0, s.height.toDouble()))
        val inv = Homography.fit(dst, src)!!
        val rr = DoubleArray(ow * oh); val gg = DoubleArray(ow * oh); val bb = DoubleArray(ow * oh)
        for (y in 0 until oh) for (x in 0 until ow) {
            val sx = inv.mapX(x + 0.5, y + 0.5) - 0.5; val sy = inv.mapY(x + 0.5, y + 0.5) - 0.5
            val i = y * ow + x
            if (sx < 0 || sy < 0 || sx >= s.width - 1 || sy >= s.height - 1) { rr[i] = 70.0; gg[i] = 60.0; bb[i] = 55.0; continue }
            val x0 = floor(sx).toInt(); val y0 = floor(sy).toInt(); val fx = sx - x0; val fy = sy - y0
            for (ch in 0..2) {
                val sh = 16 - ch * 8
                fun v(xx: Int, yy: Int) = ((s.pixels[yy * s.width + xx] shr sh) and 255).toDouble()
                val value = v(x0, y0) * (1 - fx) * (1 - fy) + v(x0 + 1, y0) * fx * (1 - fy) + v(x0, y0 + 1) * (1 - fx) * fy + v(x0 + 1, y0 + 1) * fx * fy
                when (ch) { 0 -> rr[i] = value; 1 -> gg[i] = value; else -> bb[i] = value }
            }
        }
        val out = IntArray(ow * oh)
        for (y in 0 until oh) for (x in 0 until ow) {
            var r = 0.0; var g = 0.0; var b = 0.0; var n = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = (x + dx).coerceIn(0, ow - 1); val yy = (y + dy).coerceIn(0, oh - 1); val k = yy * ow + xx
                val wgt = if (dx == 0 && dy == 0) 4 else if (dx == 0 || dy == 0) 2 else 1
                r += rr[k] * wgt; g += gg[k] * wgt; b += bb[k] * wgt; n += wgt
            }
            r /= n; g /= n; b /= n
            val cr = 0.82 * r + 0.13 * g + 0.05 * b
            val cg = 0.08 * r + 0.80 * g + 0.12 * b
            val cb = 0.04 * r + 0.14 * g + 0.82 * b
            val dxn = x.toDouble() / ow - 0.5; val dyn = y.toDouble() / oh - 0.5
            val vig = 1.0 - 0.6 * (dxn * dxn + dyn * dyn) + 0.08 * dxn
            fun f(v: Double) = ((255 * (v / 255).pow(0.9) * 0.85 + 22) * vig + rnd.nextGaussian() * 5).toInt().coerceIn(0, 255)
            out[y * ow + x] = (f(cr) shl 16) or (f(cg) shl 8) or f(cb)
        }
        return RgbImage(ow, oh, out)
    }
}
